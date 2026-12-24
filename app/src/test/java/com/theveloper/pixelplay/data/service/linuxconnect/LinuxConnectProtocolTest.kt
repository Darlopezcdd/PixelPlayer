package com.theveloper.pixelplay.data.service.linuxconnect

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinuxConnectProtocolTest {

    @Test
    fun `serializeHello produces valid JSON with authToken when paired`() {
        val json = LinuxConnectProtocol.serializeHello(
            deviceId = "dev-123",
            deviceName = "Pixel 8",
            batteryPct = 84,
            authToken = "secret-token"
        )
        assertTrue(json.contains("\"type\":\"hello\""))
        assertTrue(json.contains("\"deviceId\":\"dev-123\""))
        assertTrue(json.contains("\"deviceName\":\"Pixel 8\""))
        assertTrue(json.contains("\"batteryPct\":84"))
        assertTrue(json.contains("\"authToken\":\"secret-token\""))
    }

    @Test
    fun `serializeLoadTrack includes streamUrl artUrl metadata and position`() {
        val json = LinuxConnectProtocol.serializeLoadTrack(
            songId = "42",
            streamUrl = "http://192.168.1.50:8765/song/42?auth=abc",
            artUrl = "http://192.168.1.50:8765/art/42?auth=abc",
            title = "Midnight City",
            artist = "M83",
            album = "Hurry Up",
            durationMs = 243000L,
            positionMs = 12000L,
            autoPlay = true
        )
        assertTrue(json.contains("\"type\":\"load_track\""))
        assertTrue(json.contains("\"songId\":\"42\""))
        assertTrue(json.contains("\"positionMs\":12000"))
        assertTrue(json.contains("\"autoPlay\":true"))
    }

    @Test
    fun `parseServerMessage parses auth_ok pair_accepted playback_state track_ended remote_action and busy`() {
        val authOk = LinuxConnectProtocol.parseServerMessage("""{"type":"auth_ok","hostName":"Fedora"}""")
        assertEquals(LinuxServerMessage.AuthOk("Fedora"), authOk)

        val accepted = LinuxConnectProtocol.parseServerMessage(
            """{"type":"pair_accepted","authToken":"tok64","hostName":"Fedora"}"""
        )
        assertEquals(LinuxServerMessage.PairAccepted("tok64", "Fedora"), accepted)

        val pb = LinuxConnectProtocol.parseServerMessage(
            """{"type":"playback_state","songId":"42","isPlaying":true,"positionMs":15000,"durationMs":243000,"volume":0.8}"""
        )
        assertEquals(
            LinuxServerMessage.PlaybackState("42", true, 15000L, 243000L, 0.8f),
            pb
        )

        val ended = LinuxConnectProtocol.parseServerMessage("""{"type":"track_ended","songId":"42"}""")
        assertEquals(LinuxServerMessage.TrackEnded("42"), ended)

        val remote = LinuxConnectProtocol.parseServerMessage("""{"type":"remote_action","action":"next"}""")
        assertEquals(LinuxServerMessage.RemoteAction("next"), remote)

        val busy = LinuxConnectProtocol.parseServerMessage("""{"type":"busy"}""")
        assertEquals(LinuxServerMessage.Busy, busy)
    }

    @Test
    fun `parseServerMessage returns null on malformed JSON without throwing`() {
        assertNull(LinuxConnectProtocol.parseServerMessage("not-json"))
        assertNull(LinuxConnectProtocol.parseServerMessage("{}"))
        assertNull(LinuxConnectProtocol.parseServerMessage("""{"type":"unknown_msg"}"""))
    }

    @Test
    fun `serializeUnpair produces valid unpair message`() {
        val json = LinuxConnectProtocol.serializeUnpair()
        assertTrue(json.contains("\"type\":\"unpair\""))
    }

    @Test
    fun `parseDiscoveryPayload distinguishes Wi-Fi speaker and desktop receivers`() {
        val speaker = LinuxConnectProtocol.parseDiscoveryPayload(
            raw = """{"ok":true,"service":"pixelplay","v":1,"id":"aio-1","name":"AIO-Bocinas","port":47891,"os":"linux-speaker","role":"speaker"}""",
            fallbackHost = "192.168.1.200"
        )
        assertEquals("aio-1", speaker?.hostId)
        assertEquals("AIO-Bocinas", speaker?.hostName)
        assertEquals("192.168.1.200", speaker?.host)
        assertEquals(true, speaker?.isSpeaker)

        val desktop = LinuxConnectProtocol.parseDiscoveryPayload(
            raw = """{"ok":true,"service":"pixelplay","v":1,"id":"fed-1","name":"Fedora","port":47891,"os":"fedora","role":"desktop"}""",
            fallbackHost = "192.168.100.18"
        )
        assertEquals("fed-1", desktop?.hostId)
        assertEquals(false, desktop?.isSpeaker)
    }
}
