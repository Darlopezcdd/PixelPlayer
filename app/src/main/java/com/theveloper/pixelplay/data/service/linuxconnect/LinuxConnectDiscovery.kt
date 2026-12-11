package com.theveloper.pixelplay.data.service.linuxconnect

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.google.gson.JsonParser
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
 * Silent 3-tier LAN discovery for pixelplay-connectd (port 47891):
 * 1) Direct /health probe to last-known host IP (~15ms)
 * 2) UDP broadcast probe on 47891 (~150ms)
 * 3) Parallel TCP /health sweep on local /24 Wi-Fi subnet (~1s, works even when routers drop broadcast/mDNS)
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
        private const val PROBE_INTERVAL_MS = 15_000L
        private const val UDP_TIMEOUT_MS = 600
        private const val HTTP_TIMEOUT_MS = 280
        private const val SUBNET_CONCURRENCY = 32
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var discoveryJob: Job? = null

    fun start(
        onDeviceFound: (DiscoveredLinuxDevice) -> Unit,
        onDeviceLost: (String) -> Unit
    ) {
        if (discoveryJob?.isActive == true) return

        discoveryJob = scope.launch {
            while (isActive) {
                if (isWifiConnected()) {
                    val found = discoverOnce()
                    if (found != null) {
                        onDeviceFound(found)
                    }
                }
                delay(PROBE_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        discoveryJob?.cancel()
        discoveryJob = null
    }

    private suspend fun discoverOnce(): DiscoveredLinuxDevice? {
        // Tier 1: Last-known host IP (instant reconnect)
        val lastHost = runCatching {
            userPreferencesRepository.linuxConnectLastHostFlow.firstOrNull()
        }.getOrNull()
        if (!lastHost.isNullOrBlank()) {
            probeHttpHealth(lastHost, DISCOVERY_PORT, timeoutMs = 450)?.let { return it }
        }

        // Tier 2: UDP broadcast probe
        probeUdpBroadcast()?.let { return it }

        // Tier 3: Fast parallel /24 subnet /health sweep (router-proof)
        return probeLocalSubnet()
    }

    private fun probeUdpBroadcast(): DiscoveredLinuxDevice? {
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = UDP_TIMEOUT_MS
            }
            val payload = PROBE_PAYLOAD.toByteArray(Charsets.UTF_8)
            for (addr in resolveBroadcastAddresses()) {
                runCatching {
                    socket.send(DatagramPacket(payload, payload.size, addr, DISCOVERY_PORT))
                }
            }
            val buf = ByteArray(1024)
            val packet = DatagramPacket(buf, buf.size)
            socket.receive(packet)
            val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
            val hostAddr = packet.address?.hostAddress?.takeIf { it.isNotBlank() } ?: return null
            parseDiscoveryReply(text, hostAddr)
        } catch (_: SocketTimeoutException) {
            null
        } catch (err: Exception) {
            Timber.tag(TAG).d(err, "UDP probe failed")
            null
        } finally {
            runCatching { socket?.close() }
        }
    }

    private suspend fun probeLocalSubnet(): DiscoveredLinuxDevice? = coroutineScope {
        val localIp = resolveLocalIpv4() ?: return@coroutineScope null
        val parts = localIp.split(".")
        if (parts.size != 4) return@coroutineScope null
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
        val ownLastOctet = parts[3].toIntOrNull() ?: -1

        val semaphore = Semaphore(SUBNET_CONCURRENCY)
        val candidates = (1..254).filter { it != ownLastOctet }
        var winner: DiscoveredLinuxDevice? = null

        val jobs = candidates.map { octet ->
            async(Dispatchers.IO) {
                if (winner != null) return@async null
                semaphore.withPermit {
                    if (winner != null) return@withPermit null
                    val host = "$prefix.$octet"
                    val device = probeHttpHealth(host, DISCOVERY_PORT, timeoutMs = HTTP_TIMEOUT_MS)
                    if (device != null && winner == null) {
                        winner = device
                    }
                    device
                }
            }
        }
        jobs.awaitAll()
        winner
    }

    private fun probeHttpHealth(host: String, port: Int, timeoutMs: Int): DiscoveredLinuxDevice? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$host:$port/health").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
            }
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            parseDiscoveryReply(body, host)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    internal fun parseDiscoveryReply(raw: String, fallbackHost: String): DiscoveredLinuxDevice? {
        return runCatching {
            val obj = JsonParser.parseString(raw).asJsonObject
            val isPixelPlay = obj.get("service")?.asString == "pixelplay" ||
                (obj.get("ok")?.asBoolean == true && obj.get("v")?.asInt == 1)
            if (!isPixelPlay) return null
            val port = obj.get("port")?.asInt ?: DISCOVERY_PORT
            if (port <= 0) return null
            val hostId = obj.get("id")?.asString?.takeIf { it.isNotBlank() } ?: "$fallbackHost:$port"
            val hostName = obj.get("name")?.asString?.takeIf { it.isNotBlank() } ?: "Fedora"
            val os = obj.get("os")?.asString?.takeIf { it.isNotBlank() } ?: "fedora"
            DiscoveredLinuxDevice(
                hostId = hostId,
                hostName = hostName,
                host = fallbackHost,
                port = port,
                os = os
            )
        }.getOrNull()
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

    private fun isWifiConnected(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }
}
