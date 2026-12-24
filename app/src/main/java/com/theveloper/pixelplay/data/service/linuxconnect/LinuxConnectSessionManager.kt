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
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

    private val _liveDevices = MutableStateFlow<List<DiscoveredLinuxDevice>>(emptyList())
    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    val pairedHostIds: StateFlow<Set<String>> = userPreferencesRepository.linuxConnectPairedTokensFlow
        .map { it.keys }
        .stateIn(scope, SharingStarted.Eagerly, emptySet())

    /**
     * Merged list of live-discovered Wi-Fi speakers/PCs + saved LAN/Tailscale hosts.
     * Online hosts appear first; previously saved offline hosts remain visible for quick manual reconnect/unpair.
     */
    val availableDevices: StateFlow<List<DiscoveredLinuxDevice>> = combine(
        _liveDevices,
        userPreferencesRepository.linuxConnectSavedHostsFlow,
        _state
    ) { live, saved, currentState ->
        val byId = linkedMapOf<String, DiscoveredLinuxDevice>()
        live.forEach { byId[it.hostId] = it.copy(isOnline = true) }
        if (currentState is LinuxConnectState.Connected) {
            byId[currentState.device.hostId] = currentState.device.copy(isOnline = true)
        }
        saved.forEach { s ->
            if (s.hostId !in byId) {
                byId[s.hostId] = s.toDiscovered(isOnline = false)
            }
        }
        byId.values.sortedWith(
            compareByDescending<DiscoveredLinuxDevice> { it.isOnline }
                .thenBy { it.hostName.lowercase() }
        )
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val _remoteEvents = MutableSharedFlow<LinuxRemoteEvent>(extraBufferCapacity = 16)
    val remoteEvents: SharedFlow<LinuxRemoteEvent> = _remoteEvents.asSharedFlow()

    @Volatile
    private var activeWebSocket: WebSocket? = null
    @Volatile
    private var activeDevice: DiscoveredLinuxDevice? = null
    @Volatile
    private var dismissedForSession = false
    @Volatile
    private var pendingHandoffPositionMs: Long? = null
    private var autoDismissJob: Job? = null
    private var batteryPollJob: Job? = null

    val isConnected: Boolean
        get() = _state.value is LinuxConnectState.Connected

    fun consumePendingHandoffPositionMs(): Long? {
        val pos = pendingHandoffPositionMs
        pendingHandoffPositionMs = null
        return pos
    }

    fun startDiscovery() {
        discovery.start { devices ->
            onDevicesDiscovered(devices)
        }
    }

    fun stopDiscovery() {
        if (!isConnected) {
            discovery.stop()
        }
    }

    fun refreshDevices() {
        scope.launch {
            _isRefreshing.value = true
            try {
                val found = discovery.discoverAll()
                onDevicesDiscovered(found)
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    internal fun onDevicesDiscovered(devices: List<DiscoveredLinuxDevice>) {
        _liveDevices.value = devices
        val primary = devices.firstOrNull() ?: return
        val current = _state.value
        if (current is LinuxConnectState.Connected || current is LinuxConnectState.PairingPending) {
            return
        }
        if (dismissedForSession) {
            _state.value = LinuxConnectState.DeviceDetected(device = primary, bannerVisible = false)
            return
        }
        _state.value = LinuxConnectState.DeviceDetected(device = primary, bannerVisible = true)
        scheduleAutoDismiss(primary)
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

    /**
     * Connects to [device]. If already connected to another receiver, performs a seamless
     * one-tap handoff preserving the current playback position without waking phone speakers.
     */
    fun connect(device: DiscoveredLinuxDevice) {
        autoDismissJob?.cancel()
        val prevState = _state.value
        val previousWs = activeWebSocket

        if (prevState is LinuxConnectState.Connected) {
            if (prevState.device.hostId == device.hostId) return
            pendingHandoffPositionMs = prevState.positionMs
        } else {
            pendingHandoffPositionMs = null
        }

        // Detach previous socket silently so its close callback does not tear down the new handoff
        activeWebSocket = null
        batteryPollJob?.cancel()
        previousWs?.send(LinuxConnectProtocol.serializeSimpleCommand("disconnect"))
        previousWs?.close(1000, "handoff")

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

            val socketRef = arrayOfNulls<WebSocket>(1)
            val ws = httpClient.newWebSocket(
                request,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (activeWebSocket !== webSocket) {
                            webSocket.close(1000, "stale")
                            return
                        }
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
                        if (activeWebSocket !== webSocket) return
                        val msg = LinuxConnectProtocol.parseServerMessage(text) ?: return
                        handleServerMessage(webSocket, device, deviceId, deviceName, msg)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                        if (activeWebSocket === webSocket) {
                            handleSocketClosed(device)
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        Timber.tag(TAG).w(t, "WebSocket failure for %s:%d", device.host, device.port)
                        if (activeWebSocket === webSocket) {
                            handleSocketClosed(device)
                        }
                    }
                }
            )
            socketRef[0] = ws
            activeWebSocket = ws
        }
    }

    suspend fun addManualHost(rawHost: String, port: Int = LinuxConnectDiscovery.DISCOVERY_PORT): Result<DiscoveredLinuxDevice> {
        return withContext(Dispatchers.IO) {
            val cleaned = rawHost.trim()
                .removePrefix("http://")
                .removePrefix("https://")
                .substringBefore("/")
            val hostPart = cleaned.substringBefore(":").trim()
            val parsedPort = cleaned.substringAfter(":", "").toIntOrNull() ?: port
            if (hostPart.isBlank() || parsedPort !in 1..65535) {
                return@withContext Result.failure(IllegalArgumentException("Dirección IP o puerto inválido"))
            }
            val probed = discovery.probeHost(hostPart, parsedPort, timeoutMs = 2_000)
                ?: return@withContext Result.failure(
                    IllegalStateException("No se encontró un receptor PixelPlay en $hostPart:$parsedPort")
                )
            userPreferencesRepository.upsertLinuxConnectSavedHost(
                SavedLinuxHost(
                    hostId = probed.hostId,
                    hostName = probed.hostName,
                    host = probed.host,
                    port = probed.port,
                    os = probed.os,
                    role = probed.role
                )
            )
            val updated = _liveDevices.value.filterNot { it.hostId == probed.hostId } + probed
            _liveDevices.value = updated
            Result.success(probed)
        }
    }

    fun unpairHost(hostId: String) {
        val current = _state.value
        if (current is LinuxConnectState.Connected && current.device.hostId == hostId) {
            batteryPollJob?.cancel()
            activeWebSocket?.send(LinuxConnectProtocol.serializeUnpair())
            activeWebSocket?.close(1000, "unpair")
            activeWebSocket = null
            _remoteEvents.tryEmit(LinuxRemoteEvent.Disconnected(current.positionMs))
            _state.value = LinuxConnectState.Idle
        }
        scope.launch {
            userPreferencesRepository.removeLinuxConnectPairedToken(hostId)
            userPreferencesRepository.removeLinuxConnectSavedHost(hostId)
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
                val resolvedDevice = device.copy(hostName = msg.hostName, isOnline = true)
                scope.launch {
                    userPreferencesRepository.saveLinuxConnectLastHost(resolvedDevice.host)
                    userPreferencesRepository.upsertLinuxConnectSavedHost(
                        SavedLinuxHost(
                            hostId = resolvedDevice.hostId,
                            hostName = resolvedDevice.hostName,
                            host = resolvedDevice.host,
                            port = resolvedDevice.port,
                            os = resolvedDevice.os,
                            role = resolvedDevice.role
                        )
                    )
                }
                _state.value = LinuxConnectState.Connected(device = resolvedDevice)
                startBatteryPolling(deviceName)
            }
            is LinuxServerMessage.AuthRequired -> {
                ws.send(
                    LinuxConnectProtocol.serializePairRequest(
                        deviceId = deviceId,
                        deviceName = deviceName,
                        batteryPct = readBatteryPct()
                    )
                )
            }
            is LinuxServerMessage.PairAccepted -> {
                val resolvedDevice = device.copy(hostName = msg.hostName, isOnline = true)
                scope.launch {
                    userPreferencesRepository.saveLinuxConnectPairedToken(resolvedDevice.hostId, msg.authToken)
                    userPreferencesRepository.saveLinuxConnectLastHost(resolvedDevice.host)
                    userPreferencesRepository.upsertLinuxConnectSavedHost(
                        SavedLinuxHost(
                            hostId = resolvedDevice.hostId,
                            hostName = resolvedDevice.hostName,
                            host = resolvedDevice.host,
                            port = resolvedDevice.port,
                            os = resolvedDevice.os,
                            role = resolvedDevice.role
                        )
                    )
                }
                _state.value = LinuxConnectState.Connected(device = resolvedDevice)
                startBatteryPolling(deviceName)
            }
            is LinuxServerMessage.PairRejected -> {
                activeWebSocket?.close(1000, "rejected")
                activeWebSocket = null
                pendingHandoffPositionMs = null
                _state.value = LinuxConnectState.Error(device, "Conexión rechazada en ${device.hostName}")
            }
            is LinuxServerMessage.Busy -> {
                activeWebSocket?.close(1000, "busy")
                activeWebSocket = null
                pendingHandoffPositionMs = null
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
                Timber.tag(TAG).w("PixelPlay Connect server error: %s", msg.code)
            }
        }
    }

    private fun handleSocketClosed(device: DiscoveredLinuxDevice) {
        batteryPollJob?.cancel()
        pendingHandoffPositionMs = null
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
        pendingHandoffPositionMs = null
        val prev = _state.value
        val ws = activeWebSocket
        activeWebSocket = null
        ws?.send(LinuxConnectProtocol.serializeSimpleCommand("disconnect"))
        ws?.close(1000, "user_disconnect")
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
