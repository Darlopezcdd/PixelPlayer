package com.theveloper.pixelplay.data.service.linuxconnect

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser

object LinuxConnectProtocol {
    const val PROTOCOL_VERSION = 1
    private val gson = Gson()

    fun serializeHello(
        deviceId: String,
        deviceName: String,
        batteryPct: Int,
        authToken: String?
    ): String {
        val obj = JsonObject().apply {
            addProperty("type", "hello")
            addProperty("protocolVersion", PROTOCOL_VERSION)
            addProperty("deviceId", deviceId)
            addProperty("deviceName", deviceName)
            addProperty("batteryPct", batteryPct)
            if (!authToken.isNullOrBlank()) {
                addProperty("authToken", authToken)
            }
        }
        return gson.toJson(obj)
    }

    fun serializePairRequest(
        deviceId: String,
        deviceName: String,
        batteryPct: Int
    ): String {
        val obj = JsonObject().apply {
            addProperty("type", "pair_request")
            addProperty("deviceId", deviceId)
            addProperty("deviceName", deviceName)
            addProperty("batteryPct", batteryPct)
        }
        return gson.toJson(obj)
    }

    fun serializeLoadTrack(
        songId: String,
        streamUrl: String,
        artUrl: String?,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        positionMs: Long,
        autoPlay: Boolean
    ): String {
        val obj = JsonObject().apply {
            addProperty("type", "load_track")
            addProperty("songId", songId)
            addProperty("streamUrl", streamUrl)
            addProperty("artUrl", artUrl.orEmpty())
            addProperty("title", title)
            addProperty("artist", artist)
            addProperty("album", album)
            addProperty("durationMs", durationMs)
            addProperty("positionMs", positionMs)
            addProperty("autoPlay", autoPlay)
        }
        return gson.toJson(obj)
    }

    fun serializeSimpleCommand(type: String): String {
        val obj = JsonObject().apply { addProperty("type", type) }
        return gson.toJson(obj)
    }

    fun serializeUnpair(): String = serializeSimpleCommand("unpair")

    fun parseDiscoveryPayload(
        raw: String,
        fallbackHost: String,
        defaultPort: Int = 47891
    ): DiscoveredLinuxDevice? {
        return runCatching {
            val element = JsonParser.parseString(raw)
            if (!element.isJsonObject) return null
            val obj = element.asJsonObject
            val isPixelPlay = obj.get("service")?.takeIf { !it.isJsonNull }?.asString == "pixelplay" ||
                (obj.get("ok")?.takeIf { !it.isJsonNull }?.asBoolean == true &&
                    obj.get("v")?.takeIf { !it.isJsonNull }?.asInt == PROTOCOL_VERSION)
            if (!isPixelPlay) return null
            val port = obj.get("port")?.takeIf { !it.isJsonNull }?.asInt ?: defaultPort
            if (port <= 0) return null
            val hostId = obj.get("id")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
                ?: "$fallbackHost:$port"
            val hostName = obj.get("name")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
                ?: "PixelPlay Receiver"
            val os = obj.get("os")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
                ?: "linux"
            val role = obj.get("role")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
                ?: if (os.contains("speaker", ignoreCase = true) || os.contains("aio", ignoreCase = true)) {
                    "speaker"
                } else {
                    "desktop"
                }
            DiscoveredLinuxDevice(
                hostId = hostId,
                hostName = hostName,
                host = fallbackHost,
                port = port,
                os = os,
                role = role,
                isOnline = true
            )
        }.getOrNull()
    }

    fun serializeSeek(positionMs: Long): String {
        val obj = JsonObject().apply {
            addProperty("type", "seek")
            addProperty("positionMs", positionMs.coerceAtLeast(0L))
        }
        return gson.toJson(obj)
    }

    fun serializeVolume(volume: Float): String {
        val obj = JsonObject().apply {
            addProperty("type", "set_volume")
            addProperty("volume", volume.coerceIn(0f, 1f))
        }
        return gson.toJson(obj)
    }

    fun serializeDeviceStatus(deviceName: String, batteryPct: Int): String {
        val obj = JsonObject().apply {
            addProperty("type", "device_status")
            addProperty("deviceName", deviceName)
            addProperty("batteryPct", batteryPct)
        }
        return gson.toJson(obj)
    }

    fun parseServerMessage(raw: String): LinuxServerMessage? {
        return runCatching {
            val element = JsonParser.parseString(raw)
            if (!element.isJsonObject) return null
            val obj = element.asJsonObject
            val type = obj.get("type")?.takeIf { !it.isJsonNull }?.asString ?: return null
            when (type) {
                "auth_ok" -> LinuxServerMessage.AuthOk(
                    hostName = obj.get("hostName")?.asString ?: "Fedora"
                )
                "auth_required" -> LinuxServerMessage.AuthRequired
                "pair_accepted" -> {
                    val token = obj.get("authToken")?.asString?.takeIf { it.isNotBlank() }
                        ?: return null
                    LinuxServerMessage.PairAccepted(
                        authToken = token,
                        hostName = obj.get("hostName")?.asString ?: "Fedora"
                    )
                }
                "pair_rejected" -> LinuxServerMessage.PairRejected
                "busy" -> LinuxServerMessage.Busy
                "playback_state" -> LinuxServerMessage.PlaybackState(
                    songId = obj.get("songId")?.asString ?: "",
                    isPlaying = obj.get("isPlaying")?.asBoolean ?: false,
                    positionMs = obj.get("positionMs")?.asLong ?: 0L,
                    durationMs = obj.get("durationMs")?.asLong ?: 0L,
                    volume = obj.get("volume")?.asFloat ?: 1f
                )
                "track_ended" -> LinuxServerMessage.TrackEnded(
                    songId = obj.get("songId")?.asString ?: ""
                )
                "remote_action" -> LinuxServerMessage.RemoteAction(
                    action = obj.get("action")?.asString ?: return null
                )
                "error" -> LinuxServerMessage.Error(
                    code = obj.get("code")?.asString ?: "unknown"
                )
                else -> null
            }
        }.getOrNull()
    }
}
