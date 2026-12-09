@file:Suppress("DEPRECATION")

package com.theveloper.pixelplay.data.service.linuxconnect

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.net.Inet4Address
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LinuxConnectDiscovery @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "LinuxConnectDiscovery"
        const val SERVICE_TYPE = "_pixelplay._tcp."
    }

    private val nsdManager: NsdManager? by lazy {
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }

    @Volatile
    private var isDiscovering = false
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    fun start(
        onDeviceFound: (DiscoveredLinuxDevice) -> Unit,
        onDeviceLost: (String) -> Unit
    ) {
        if (isDiscovering) return
        if (!isWifiConnected()) {
            Timber.tag(TAG).d("Skipping mDNS discovery: not on Wi-Fi")
            return
        }
        val manager = nsdManager ?: return

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                isDiscovering = true
                Timber.tag(TAG).d("mDNS discovery started for %s", regType)
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_pixelplay._tcp")) return
                runCatching {
                    manager.resolveService(
                        serviceInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                                Timber.tag(TAG).w("mDNS resolve failed code=%d name=%s", errorCode, info.serviceName)
                            }

                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                val hostAddr = resolved.host?.let { addr ->
                                    if (addr is Inet4Address) addr.hostAddress else addr.hostAddress
                                }?.takeIf { it.isNotBlank() } ?: return
                                val port = resolved.port
                                if (port <= 0) return

                                val attrs = resolved.attributes
                                val hostId = attrs["id"]?.decodeToString()?.takeIf { it.isNotBlank() }
                                    ?: "$hostAddr:$port"
                                val hostName = attrs["name"]?.decodeToString()?.takeIf { it.isNotBlank() }
                                    ?: resolved.serviceName.ifBlank { "Fedora" }
                                val os = attrs["os"]?.decodeToString()?.takeIf { it.isNotBlank() }
                                    ?: "fedora"

                                onDeviceFound(
                                    DiscoveredLinuxDevice(
                                        hostId = hostId,
                                        hostName = hostName,
                                        host = hostAddr,
                                        port = port,
                                        os = os
                                    )
                                )
                            }
                        }
                    )
                }.onFailure { err ->
                    Timber.tag(TAG).w(err, "resolveService threw")
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                onDeviceLost(serviceInfo.serviceName)
            }

            override fun onDiscoveryStopped(serviceType: String) {
                isDiscovering = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                isDiscovering = false
                Timber.tag(TAG).w("Start discovery failed code=%d", errorCode)
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                isDiscovering = false
            }
        }

        discoveryListener = listener
        runCatching {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { err ->
            isDiscovering = false
            Timber.tag(TAG).w(err, "Failed to start mDNS discovery")
        }
    }

    fun stop() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        if (!isDiscovering) return
        isDiscovering = false
        runCatching {
            nsdManager?.stopServiceDiscovery(listener)
        }.onFailure { err ->
            Timber.tag(TAG).d(err, "stopServiceDiscovery ignored")
        }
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
