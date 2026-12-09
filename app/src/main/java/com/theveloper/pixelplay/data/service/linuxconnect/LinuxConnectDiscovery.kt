package com.theveloper.pixelplay.data.service.linuxconnect

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.google.gson.JsonParser
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Silent LAN discovery over UDP port 47891.
 * Avoids Android's NsdManager / system device-chooser dialogs completely so discovery
 * behaves like a seamless, invisible ecosystem Easter egg.
 */
@Singleton
class LinuxConnectDiscovery @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "LinuxConnectDiscovery"
        const val DISCOVERY_PORT = 47891
        private const val PROBE_PAYLOAD = "pixelplay_discover"
        private const val PROBE_INTERVAL_MS = 12_000L
        private const val SOCKET_TIMEOUT_MS = 1_500
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var discoveryJob: Job? = null

    fun start(
        onDeviceFound: (DiscoveredLinuxDevice) -> Unit,
        onDeviceLost: (String) -> Unit
    ) {
        if (discoveryJob?.isActive == true) return
        if (!isWifiConnected()) {
            Timber.tag(TAG).d("Skipping UDP discovery: not on Wi-Fi")
            return
        }

        discoveryJob = scope.launch {
            while (isActive) {
                if (isWifiConnected()) {
                    probeOnce(onDeviceFound)
                }
                delay(PROBE_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        discoveryJob?.cancel()
        discoveryJob = null
    }

    private fun probeOnce(onDeviceFound: (DiscoveredLinuxDevice) -> Unit) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = SOCKET_TIMEOUT_MS
            }
            val payload = PROBE_PAYLOAD.toByteArray(Charsets.UTF_8)
            val targets = resolveBroadcastAddresses()
            for (addr in targets) {
                runCatching {
                    socket.send(DatagramPacket(payload, payload.size, addr, DISCOVERY_PORT))
                }
            }

            val buf = ByteArray(1024)
            val deadline = System.currentTimeMillis() + SOCKET_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val hostAddr = packet.address?.hostAddress?.takeIf { it.isNotBlank() } ?: continue
                    val device = parseDiscoveryReply(text, hostAddr) ?: continue
                    onDeviceFound(device)
                    return
                } catch (_: SocketTimeoutException) {
                    break
                }
            }
        } catch (err: Exception) {
            Timber.tag(TAG).d(err, "UDP discovery probe finished with error")
        } finally {
            runCatching { socket?.close() }
        }
    }

    internal fun parseDiscoveryReply(raw: String, fallbackHost: String): DiscoveredLinuxDevice? {
        return runCatching {
            val obj = JsonParser.parseString(raw).asJsonObject
            if (obj.get("service")?.asString != "pixelplay") return null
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
