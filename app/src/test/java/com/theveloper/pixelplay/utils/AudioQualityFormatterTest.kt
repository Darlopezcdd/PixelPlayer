package com.theveloper.pixelplay.utils

import com.theveloper.pixelplay.data.model.Song
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AudioQualityFormatterTest {

    private fun songWith(
        mimeType: String? = null,
        path: String = "/Music/track",
        bitrate: Int? = null,
        sampleRate: Int? = null
    ) = Song(
        id = "1",
        title = "Test",
        artist = "Artist",
        artistId = 1L,
        album = "Album",
        albumId = 1L,
        path = path,
        contentUriString = "content://media/1",
        albumArtUriString = null,
        duration = 180_000L,
        mimeType = mimeType,
        bitrate = bitrate,
        sampleRate = sampleRate
    )

    @Test
    fun `formats Hi-Res FLAC with sample rate`() {
        val badge = AudioQualityFormatter.formatBadge(
            songWith(mimeType = "audio/flac", path = "/Music/a.flac", bitrate = 2_800_000, sampleRate = 96_000)
        )
        assertEquals("FLAC · 96 kHz", badge)
    }

    @Test
    fun `formats CD quality FLAC with 44_1 kHz`() {
        val badge = AudioQualityFormatter.formatBadge(
            songWith(mimeType = "audio/flac", path = "/Music/a.flac", sampleRate = 44_100)
        )
        assertEquals("FLAC · 44.1 kHz", badge)
    }

    @Test
    fun `formats MP3 with normalized kbps bitrate`() {
        assertEquals(
            "MP3 · 320 kbps",
            AudioQualityFormatter.formatBadge(
                songWith(mimeType = "audio/mpeg", path = "/Music/a.mp3", bitrate = 320_000)
            )
        )
        assertEquals(
            "MP3 · 320 kbps",
            AudioQualityFormatter.formatBadge(
                songWith(mimeType = "audio/mpeg", path = "/Music/a.mp3", bitrate = 320)
            )
        )
    }

    @Test
    fun `returns null when neither codec nor bitrate is known`() {
        assertNull(AudioQualityFormatter.formatBadge(songWith()))
    }
}
