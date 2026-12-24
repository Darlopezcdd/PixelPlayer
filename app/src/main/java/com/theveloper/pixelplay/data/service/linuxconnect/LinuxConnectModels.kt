package com.theveloper.pixelplay.data.service.linuxconnect

import androidx.compose.runtime.Immutable

@Immutable
data class DiscoveredLinuxDevice(
    val hostId: String,
    val hostName: String,
    val host: String,
    val port: Int,
    val os: String = "linux",
    val role: String = "desktop", // "desktop" | "speaker"
    val isOnline: Boolean = true
) {
    val isSpeaker: Boolean
        get() = role.equals("speaker", ignoreCase = true) ||
            os.contains("speaker", ignoreCase = true) ||
            os.contains("aio", ignoreCase = true)
}

@Immutable
data class SavedLinuxHost(
    val hostId: String,
    val hostName: String,
    val host: String,
    val port: Int = 47891,
    val os: String = "linux",
    val role: String = "desktop"
) {
    fun toDiscovered(isOnline: Boolean = false): DiscoveredLinuxDevice = DiscoveredLinuxDevice(
        hostId = hostId,
        hostName = hostName,
        host = host,
        port = port,
        os = os,
        role = role,
        isOnline = isOnline
    )
}

sealed interface LinuxConnectState {
    data object Idle : LinuxConnectState

    data class DeviceDetected(
        val device: DiscoveredLinuxDevice,
        val bannerVisible: Boolean = true
    ) : LinuxConnectState

    data class PairingPending(
        val device: DiscoveredLinuxDevice
    ) : LinuxConnectState

    data class Connected(
        val device: DiscoveredLinuxDevice,
        val isPlaying: Boolean = false,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val volume: Float = 1f
    ) : LinuxConnectState

    data class Error(
        val device: DiscoveredLinuxDevice?,
        val message: String
    ) : LinuxConnectState
}

sealed interface LinuxServerMessage {
    data class AuthOk(val hostName: String) : LinuxServerMessage
    data object AuthRequired : LinuxServerMessage
    data class PairAccepted(val authToken: String, val hostName: String) : LinuxServerMessage
    data object PairRejected : LinuxServerMessage
    data object Busy : LinuxServerMessage
    data class PlaybackState(
        val songId: String,
        val isPlaying: Boolean,
        val positionMs: Long,
        val durationMs: Long,
        val volume: Float
    ) : LinuxServerMessage
    data class TrackEnded(val songId: String) : LinuxServerMessage
    data class RemoteAction(val action: String) : LinuxServerMessage
    data class Error(val code: String) : LinuxServerMessage
}

sealed interface LinuxRemoteEvent {
    data class TrackEnded(val songId: String) : LinuxRemoteEvent
    data object Next : LinuxRemoteEvent
    data object Previous : LinuxRemoteEvent
    data object TogglePlay : LinuxRemoteEvent
    data object Play : LinuxRemoteEvent
    data object Pause : LinuxRemoteEvent
    data class Disconnected(val lastPositionMs: Long) : LinuxRemoteEvent
}
