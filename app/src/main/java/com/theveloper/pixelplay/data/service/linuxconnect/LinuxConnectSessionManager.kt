package com.theveloper.pixelplay.data.service.linuxconnect

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import com.theveloper.pixelplay.data.model.Song
import com.theveloper.pixelplay.data.preferences.UserPreferencesRepository
import com.theveloper.pixelplay.data.service.http.CastSessionSecurity
import com.theveloper.pixelplay.data.service.http.MediaFileHttpServerService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LinuxConnectSessionManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val discovery: LinuxConnectDiscovery,
    private val userPreferencesRepository: UserPreferencesRepository
) {
    companion object {
        private const val TAG = "LinuxConnectSession"
        const val BANNER_AUTO_DISMISS_MS = 7_000L
        private const val BATTERY_POLL_INTERVAL_MS = 90_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    private val _state = MutableStateFlow<LinuxConnectState>(LinuxConnectState.Idle)
    val state: StateFlow<LinuxConnectState> = _state.asStateFlow()

    private val _remoteEvents = MutableSharedFlow<LinuxRemoteEvent>(extraBufferCapacity = 16)
    val remoteEvents: SharedFlow<LinuxRemoteEvent> = _remoteEvents.asSharedFlow()

    @Volatile
    private var activeWebSocket: WebSocket? = null
    @Volatile
    private var activeDevice: DiscoveredLinuxDevice? = null
    @Volatile
    private var dismissedForSession = false
    private var autoDismissJob: Job? = null
    private var batteryPollJob: Job? = null

    val isConnected: Boolean
        get() = _state.value is LinuxConnectState.Connected

    fun startDiscovery() {
        discovery.start(
            onDeviceFound = { device -> onDeviceDiscovered(device) },
            onDeviceLost = { _ -> }
        )
    }

    fun stopDiscovery() {
        if (!isConnected) {
            discovery.stop()
        }
    }

    internal fun onDeviceDiscovered(device: DiscoveredLinuxDevice) {
        val current = _state.value
        if (current is LinuxConnectState.Connected || current is LinuxConnectState.PairingPending) {
            return
        }
        if (dismissedForSession) {
            _state.value = LinuxConnectState.DeviceDetected(device = device, bannerVisible = false)
            return
        }
        _state.value = LinuxConnectState.DeviceDetected(device = device, bannerVisible = true)
        scheduleAutoDismiss(device)
    }

    private fun scheduleAutoDismiss(device: DiscoveredLinuxDevice) {
        autoDismissJob?.cancel()
        autoDismissJob = scope.launch {
            delay(BANNER_AUTO_DISMISS_MS)
            val current = _state.value
            if (current is LinuxConnectState.DeviceDetected && current.device.hostId == device.hostId) {
                dismissedForSession = true
                _state.value = current.copy(bannerVisible = false)
            }
        }
    }

    fun dismissBannerForSession() {
        autoDismissJob?.cancel()
        dismissedForSession = true
        val current = _state.value
        if (current is LinuxConnectState.DeviceDetected) {
            _state.value = current.copy(bannerVisible = false)
        }
    }

    fun connect(device: DiscoveredLinuxDevice) {
        autoDismissJob?.cancel()
        activeDevice = device
        _state.value = LinuxConnectState.PairingPending(device)

        scope.launch {
            val deviceId = userPreferencesRepository.getOrCreateLinuxConnectDeviceId()
            val savedToken = userPreferencesRepository.linuxConnectPairedTokensFlow.first()[device.hostId]
            val deviceName = resolveDeviceName()
            val batteryPct = readBatteryPct()

            ensureMediaHttpServerStarted(device.host)

            val request = Request.Builder()
                .url("ws://${device.host}:${device.port}/ws")
                .build()

            activeWebSocket?.close(1000, "reconnecting")
            activeWebSocket = httpClient.newWebSocket(
                request,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (!savedToken.isNullOrBlank()) {
                            webSocket.send(
                                LinuxConnectProtocol.serializeHello(
                                    deviceId = deviceId,
                                    deviceName = deviceName,
                                    batteryPct = batteryPct,
                                    authToken = savedToken
                                )
                            )
                        } else {
                            webSocket.send(
                                LinuxConnectProtocol.serializePairRequest(
                                    deviceId = deviceId,
                                    deviceName = deviceName,
                                    batteryPct = batteryPct
                                )
                            )
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val msg = LinuxConnectProtocol.parseServerMessage(text) ?: return
                        handleServerMessage(webSocket, device, deviceId, deviceName, msg)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                        handleSocketClosed(device)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        Timber.tag(TAG).w(t, "WebSocket failure for %s:%d", device.host, device.port)
                        handleSocketClosed(device)
                    }
                }
            )
        }
    }

    private fun handleServerMessage(
        ws: WebSocket,
        device: DiscoveredLinuxDevice,
        deviceId: String,
        deviceName: String,
        msg: LinuxServerMessage
    ) {
        when (msg) {
            is LinuxServerMessage.AuthOk -> {
                scope.launch {
                    userPreferencesRepository.saveLinuxConnectLastHost(device.host)
                }
                _state.value = LinuxConnectState.Connected(
                    device = device.copy(hostName = msg.hostName)
                )
                startBatteryPolling(deviceName)
            }
            is LinuxServerMessage.AuthRequired -> {
                // Saved token was revoked or missing -> request fresh pairing
                ws.send(
                    LinuxConnectProtocol.serializePairRequest(
                        deviceId = deviceId,
                        deviceName = deviceName,
                        batteryPct = readBatteryPct()
                    )
                )
            }
            is LinuxServerMessage.PairAccepted -> {
                scope.launch {
                    userPreferencesRepository.saveLinuxConnectPairedToken(device.hostId, msg.authToken)
                    userPreferencesRepository.saveLinuxConnectLastHost(device.host)
                }
                _state.value = LinuxConnectState.Connected(
                    device = device.copy(hostName = msg.hostName)
                )
                startBatteryPolling(deviceName)
            }
            is LinuxServerMessage.PairRejected -> {
                activeWebSocket?.close(1000, "rejected")
                activeWebSocket = null
                _state.value = LinuxConnectState.Error(device, "Conexión rechazada en ${device.hostName}")
            }
            is LinuxServerMessage.Busy -> {
                activeWebSocket?.close(1000, "busy")
                activeWebSocket = null
                _state.value = LinuxConnectState.Error(device, "${device.hostName} está ocupado con otro dispositivo")
            }
            is LinuxServerMessage.PlaybackState -> {
                val cur = _state.value
                if (cur is LinuxConnectState.Connected) {
                    _state.value = cur.copy(
                        isPlaying = msg.isPlaying,
                        positionMs = msg.positionMs,
                        durationMs = msg.durationMs,
                        volume = msg.volume
                    )
                }
            }
            is LinuxServerMessage.TrackEnded -> {
                _remoteEvents.tryEmit(LinuxRemoteEvent.TrackEnded(msg.songId))
            }
            is LinuxServerMessage.RemoteAction -> {
                when (msg.action) {
                    "next" -> _remoteEvents.tryEmit(LinuxRemoteEvent.Next)
                    "previous" -> _remoteEvents.tryEmit(LinuxRemoteEvent.Previous)
                    "toggle_play" -> _remoteEvents.tryEmit(LinuxRemoteEvent.TogglePlay)
                    "play" -> _remoteEvents.tryEmit(LinuxRemoteEvent.Play)
                    "pause" -> _remoteEvents.tryEmit(LinuxRemoteEvent.Pause)
                }
            }
            is LinuxServerMessage.Error -> {
                Timber.tag(TAG).w("Linux Connect server error: %s", msg.code)
            }
        }
    }

    private fun handleSocketClosed(device: DiscoveredLinuxDevice) {
        batteryPollJob?.cancel()
        val prev = _state.value
        activeWebSocket = null
        if (prev is LinuxConnectState.Connected) {
            _remoteEvents.tryEmit(LinuxRemoteEvent.Disconnected(prev.positionMs))
        }
        if (prev is LinuxConnectState.Connected || prev is LinuxConnectState.PairingPending) {
            _state.value = LinuxConnectState.DeviceDetected(device = device, bannerVisible = false)
        }
    }

    fun disconnect() {
        batteryPollJob?.cancel()
        val prev = _state.value
        activeWebSocket?.send(LinuxConnectProtocol.serializeSimpleCommand("disconnect"))
        activeWebSocket?.close(1000, "user_disconnect")
        activeWebSocket = null
        if (prev is LinuxConnectState.Connected) {
            _remoteEvents.tryEmit(LinuxRemoteEvent.Disconnected(prev.positionMs))
            _state.value = LinuxConnectState.DeviceDetected(device = prev.device, bannerVisible = false)
        } else {
            _state.value = LinuxConnectState.Idle
        }
    }

    fun sendTrack(song: Song, positionMs: Long, autoPlay: Boolean) {
        val ws = activeWebSocket ?: return
        val device = activeDevice ?: return
        scope.launch {
            val baseUrl = awaitMediaHttpServerAddress(device.host) ?: return@launch
            val policy = MediaFileHttpServerService.configureCastSessionAccess(
                allowedSongIds = listOf(song.id),
                castDeviceIpHint = device.host
            )
            val authParam = policy.authToken?.let { "?${CastSessionSecurity.AUTH_QUERY_PARAMETER}=$it" }.orEmpty()
            val streamUrl = "$baseUrl/song/${song.id}$authParam"
            val artUrl = "$baseUrl/art/${song.id}$authParam"

            ws.send(
                LinuxConnectProtocol.serializeLoadTrack(
                    songId = song.id,
                    streamUrl = streamUrl,
                    artUrl = artUrl,
                    title = song.title,
                    artist = song.displayArtist,
                    album = song.album,
                    durationMs = song.duration,
                    positionMs = positionMs,
                    autoPlay = autoPlay
                )
            )
        }
    }

    fun sendPlay() {
        activeWebSocket?.send(LinuxConnectProtocol.serializeSimpleCommand("play"))
    }

    fun sendPause() {
        activeWebSocket?.send(LinuxConnectProtocol.serializeSimpleCommand("pause"))
    }

    fun sendSeek(positionMs: Long) {
        activeWebSocket?.send(LinuxConnectProtocol.serializeSeek(positionMs))
    }

    fun sendVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        activeWebSocket?.send(LinuxConnectProtocol.serializeVolume(clamped))
        val cur = _state.value
        if (cur is LinuxConnectState.Connected) {
            _state.value = cur.copy(volume = clamped)
        }
    }

    private fun startBatteryPolling(deviceName: String) {
        batteryPollJob?.cancel()
        batteryPollJob = scope.launch {
            var lastSent = -1
            while (activeWebSocket != null) {
                val pct = readBatteryPct()
                if (pct >= 0 && pct != lastSent) {
                    lastSent = pct
                    activeWebSocket?.send(LinuxConnectProtocol.serializeDeviceStatus(deviceName, pct))
                }
                delay(BATTERY_POLL_INTERVAL_MS)
            }
        }
    }

    private fun ensureMediaHttpServerStarted(targetHost: String) {
        if (MediaFileHttpServerService.isServerRunning && !MediaFileHttpServerService.serverAddress.isNullOrBlank()) {
            return
        }
        runCatching {
            val intent = Intent(context, MediaFileHttpServerService::class.java).apply {
                action = MediaFileHttpServerService.ACTION_START_SERVER
                putExtra(MediaFileHttpServerService.EXTRA_CAST_DEVICE_IP, targetHost)
            }
            context.startService(intent)
        }.onFailure { err ->
            Timber.tag(TAG).w(err, "Failed to start MediaFileHttpServerService")
        }
    }

    private suspend fun awaitMediaHttpServerAddress(targetHost: String): String? {
        ensureMediaHttpServerStarted(targetHost)
        repeat(30) {
            val addr = MediaFileHttpServerService.serverAddress
            if (MediaFileHttpServerService.isServerRunning && !addr.isNullOrBlank()) {
                return addr
            }
            delay(100)
        }
        return MediaFileHttpServerService.serverAddress
    }

    private fun resolveDeviceName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        return when {
            model.isBlank() -> "Android"
            manufacturer.isNotBlank() && !model.startsWith(manufacturer, ignoreCase = true) ->
                "${manufacturer.replaceFirstChar { it.uppercase() }} $model"
            else -> model
        }
    }

    private fun readBatteryPct(): Int {
        return runCatching {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } ?: -1
        }.getOrDefault(-1)
    }
}
