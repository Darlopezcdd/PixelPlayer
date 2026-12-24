package com.theveloper.pixelplay.data.service.linuxconnect

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.theveloper.pixelplay.data.preferences.UserPreferencesRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import timber.log.Timber
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Silent multi-host 3-tier LAN & Tailscale discovery for PixelPlay Connect receivers (port 47891):
 * 1) Direct /health probes to all saved/manual hosts (works over Tailscale & cross-subnet)
 * 2) Multi-reply UDP broadcast probe on 47891
 * 3) Parallel TCP /health sweep on local /24 Wi-Fi subnet (finds all receivers even when routers drop broadcast/mDNS)
 *
 * Uses zero NsdManager calls so Android never shows a system "Choose device" dialog.
 */
@Singleton
class LinuxConnectDiscovery @Inject constructor(
    @ApplicationContext private val context: Context,
    private val userPreferencesRepository: UserPreferencesRepository
) {
    companion object {
        private const val TAG = "LinuxConnectDiscovery"
        const val DISCOVERY_PORT = 47891
        private const val PROBE_PAYLOAD = "pixelplay_discover"
        private const val PROBE_INTERVAL_MS = 18_000L
        private const val UDP_WINDOW_MS = 650L
        private const val HTTP_TIMEOUT_MS = 280
        private const val SAVED_HOST_TIMEOUT_MS = 650
        private const val SUBNET_CONCURRENCY = 32
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var discoveryJob: Job? = null

    fun start(
        onDevicesUpdated: (List<DiscoveredLinuxDevice>) -> Unit
    ) {
        if (discoveryJob?.isActive == true) return

        discoveryJob = scope.launch {
            while (isActive) {
                if (hasActiveNetwork()) {
                    val found = discoverAll()
                    onDevicesUpdated(found)
                }
                delay(PROBE_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        discoveryJob?.cancel()
        discoveryJob = null
    }

    suspend fun discoverAll(): List<DiscoveredLinuxDevice> = coroutineScope {
        val merged = linkedMapOf<String, DiscoveredLinuxDevice>()

        // Tier 1: Direct /health probes to all saved/manual hosts (LAN + Tailscale)
        val savedHosts = runCatching {
            userPreferencesRepository.linuxConnectSavedHostsFlow.firstOrNull().orEmpty()
        }.getOrDefault(emptyList())
        val lastHost = runCatching {
            userPreferencesRepository.linuxConnectLastHostFlow.firstOrNull()
        }.getOrNull()

        val directTargets = buildList {
            savedHosts.forEach { add(it.host to it.port) }
            if (!lastHost.isNullOrBlank() && savedHosts.none { it.host == lastHost }) {
                add(lastHost to DISCOVERY_PORT)
            }
        }

        if (directTargets.isNotEmpty()) {
            val savedResults = directTargets.map { (host, port) ->
                async(Dispatchers.IO) {
                    probeHost(host, port, timeoutMs = SAVED_HOST_TIMEOUT_MS)
                }
            }.awaitAll().filterNotNull()
            savedResults.forEach { merged[it.hostId] = it }
        }

        if (isWifiOrEthernetConnected()) {
            // Tier 2: Multi-reply UDP broadcast probe
            val udpResults = probeUdpBroadcastAll()
            udpResults.forEach { merged[it.hostId] = it }

            // Tier 3: Full parallel /24 subnet /health sweep (finds Fedora + AIO + any Wi-Fi speaker)
            val alreadyCheckedIps = merged.values.mapTo(hashSetOf()) { it.host }
            val subnetResults = probeLocalSubnetAll(skipHosts = alreadyCheckedIps)
            subnetResults.forEach { merged[it.hostId] = it }
        }

        merged.values.toList()
    }

    fun probeHost(
        host: String,
        port: Int = DISCOVERY_PORT,
        timeoutMs: Int = 1_500
    ): DiscoveredLinuxDevice? {
        val trimmed = host.trim()
        if (trimmed.isBlank() || port <= 0) return null
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$trimmed:$port/health").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
            }
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            LinuxConnectProtocol.parseDiscoveryPayload(body, fallbackHost = trimmed, defaultPort = port)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun probeUdpBroadcastAll(): List<DiscoveredLinuxDevice> {
        val found = linkedMapOf<String, DiscoveredLinuxDevice>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 250
            }
            val payload = PROBE_PAYLOAD.toByteArray(Charsets.UTF_8)
            for (addr in resolveBroadcastAddresses()) {
                runCatching {
                    socket.send(DatagramPacket(payload, payload.size, addr, DISCOVERY_PORT))
                }
            }
            val buf = ByteArray(1024)
            val deadline = System.currentTimeMillis() + UDP_WINDOW_MS
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val hostAddr = packet.address?.hostAddress?.takeIf { it.isNotBlank() } ?: continue
                    val device = LinuxConnectProtocol.parseDiscoveryPayload(text, fallbackHost = hostAddr)
                        ?: continue
                    found[device.hostId] = device
                } catch (_: SocketTimeoutException) {
                    // keep listening until deadline expires
                }
            }
        } catch (err: Exception) {
            Timber.tag(TAG).d(err, "UDP probe failed")
        } finally {
            runCatching { socket?.close() }
        }
        return found.values.toList()
    }

    private suspend fun probeLocalSubnetAll(skipHosts: Set<String>): List<DiscoveredLinuxDevice> = coroutineScope {
        val localIp = resolveLocalIpv4() ?: return@coroutineScope emptyList()
        val parts = localIp.split(".")
        if (parts.size != 4) return@coroutineScope emptyList()
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
        val ownLastOctet = parts[3].toIntOrNull() ?: -1

        val semaphore = Semaphore(SUBNET_CONCURRENCY)
        val candidates = (1..254)
            .filter { it != ownLastOctet }
            .map { "$prefix.$it" }
            .filter { it !in skipHosts }

        candidates.map { host ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    probeHost(host, DISCOVERY_PORT, timeoutMs = HTTP_TIMEOUT_MS)
                }
            }
        }.awaitAll().filterNotNull()
    }

    private fun resolveLocalIpv4(): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        return@runCatching addr.hostAddress
                    }
                }
            }
            null
        }.getOrNull()
    }

    private fun resolveBroadcastAddresses(): List<InetAddress> {
        val result = linkedSetOf<InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ifAddr in iface.interfaceAddresses) {
                    val bcast = ifAddr.broadcast
                    if (bcast is Inet4Address) {
                        result.add(bcast)
                    }
                }
            }
        }
        runCatching { result.add(InetAddress.getByName("255.255.255.255")) }
        return result.toList()
    }

    private fun isWifiOrEthernetConnected(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun hasActiveNetwork(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }
}
