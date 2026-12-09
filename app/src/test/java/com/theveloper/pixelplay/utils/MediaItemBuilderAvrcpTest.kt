package com.theveloper.pixelplay.utils

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.theveloper.pixelplay.data.model.Song
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

@OptIn(UnstableApi::class)
class MediaItemBuilderAvrcpTest {

    @Test
    fun `buildMediaMetadataForSong populates full AVRCP metadata fields for car head units`() {
        val song = Song(
            id = "42",
            title = "Midnight City",
            artist = "M83",
            artistId = 1L,
            album = "Hurry Up, We're Dreaming",
            albumId = 2L,
            albumArtist = "M83",
            path = "/storage/emulated/0/Music/midnight.flac",
            contentUriString = "content://media/external/audio/media/42",
            albumArtUriString = null,
            duration = 243_000L,
            genre = "Electronic",
            trackNumber = 2,
            year = 2011,
            mimeType = "audio/flac",
            bitrate = 1000,
            sampleRate = 44100
        )

        val metadata = MediaItemBuilder.buildMediaMetadataForSong(song = song, exposedArtworkUri = null)

        assertEquals("Midnight City", metadata.title?.toString())
        assertEquals("Midnight City", metadata.displayTitle?.toString())
        assertEquals("M83", metadata.artist?.toString())
        assertEquals("M83", metadata.subtitle?.toString())
        assertEquals("Hurry Up, We're Dreaming", metadata.albumTitle?.toString())
        assertEquals("M83", metadata.albumArtist?.toString())
        assertEquals("Electronic", metadata.genre?.toString())
        assertEquals(2, metadata.trackNumber)
        assertEquals(2011, metadata.recordingYear)
        assertEquals(243_000L, metadata.durationMs)
    }

    @Test
    fun `buildMediaMetadataForSong omits zero trackNumber year and duration and falls back albumArtist to displayArtist`() {
        val song = Song(
            id = "99",
            title = "Unknown Track",
            artist = "Solo Artist",
            artistId = 5L,
            album = "Single",
            albumId = 6L,
            albumArtist = null,
            path = "/storage/emulated/0/Music/single.mp3",
            contentUriString = "content://media/external/audio/media/99",
            albumArtUriString = null,
            duration = 0L,
            genre = "   ",
            trackNumber = 0,
            year = 0,
            mimeType = "audio/mpeg",
            bitrate = 320,
            sampleRate = 44100
        )

        val metadata = MediaItemBuilder.buildMediaMetadataForSong(song = song, exposedArtworkUri = null)

        assertEquals("Solo Artist", metadata.albumArtist?.toString())
        assertNull(metadata.genre)
        assertNull(metadata.trackNumber)
        assertNull(metadata.recordingYear)
        assertNull(metadata.durationMs)
    }
}
