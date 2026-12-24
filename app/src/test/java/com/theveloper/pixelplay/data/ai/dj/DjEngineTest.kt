package com.theveloper.pixelplay.data.ai.dj

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import com.theveloper.pixelplay.data.model.Song
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

@OptIn(UnstableApi::class)
class DjEngineTest {

    private fun makeSong(
        id: String,
        title: String,
        genre: String,
        isRemote: Boolean = false
    ) = Song(
        id = id,
        title = title,
        artist = "Artist $id",
        artistId = id.toLongOrNull() ?: 1L,
        album = "Album",
        albumId = 1L,
        path = "/storage/emulated/0/Music/$id.mp3",
        contentUriString = if (isRemote) "https://example.com/$id.mp3" else "content://media/external/audio/media/$id",
        albumArtUriString = null,
        duration = 200_000L,
        genre = genre,
        mimeType = "audio/mpeg",
        bitrate = 320,
        sampleRate = 44100
    )

    @Test
    fun `DjDeckFilterAudioProcessor cuts low bass at 70Hz while keeping 4kHz highs intact`() {
        val sampleRate = 48_000
        val frames = 2048

        fun measureRms(freqHz: Double, bassCutDb: Float): Double {
            val filter = DjDeckFilterAudioProcessor()
            filter.configure(AudioFormat(sampleRate, 1, C.ENCODING_PCM_FLOAT))
            filter.setBassGainDb(bassCutDb)
            filter.flush()

            val input = ByteBuffer.allocateDirect(frames * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
            for (i in 0 until frames) {
                input.putFloat((0.5 * sin(2.0 * PI * freqHz * i / sampleRate)).toFloat())
            }
            input.flip()
            filter.queueInput(input)
            val out = filter.getOutput().order(ByteOrder.nativeOrder())
            var sum = 0.0
            var n = 0
            while (out.hasRemaining()) {
                val s = out.float.toDouble()
                assertFalse(s.isNaN())
                sum += s * s
                n++
            }
            return sqrt(sum / n.coerceAtLeast(1))
        }

        val bassFlat = measureRms(70.0, 0f)
        val bassCut = measureRms(70.0, -18f)
        assertTrue(bassCut < bassFlat * 0.35, "Expected -18dB bass cut ($bassCut) << flat ($bassFlat)")

        val highFlat = measureRms(4000.0, 0f)
        val highWithBassCut = measureRms(4000.0, -18f)
        assertTrue(highWithBassCut > highFlat * 0.85, "Highs ($highWithBassCut) should stay intact vs ($highFlat)")
    }

    @Test
    fun `DjTrackAnalyzer filters strictly local songs and computes clamped beatmatch ratios`() {
        val localParty = makeSong("1", "Fiesta Total", "Reggaeton")
        val localSad = makeSong("2", "Noche Triste", "Balada")
        val remoteSong = makeSong("3", "Online Song", "Pop", isRemote = true)

        assertTrue(DjTrackAnalyzer.isLocalSong(localParty))
        assertFalse(DjTrackAnalyzer.isLocalSong(remoteSong))

        val partySet = DjTrackAnalyzer.buildOfflineDjSetlist(listOf(localParty, localSad, remoteSong), DjMood.PARTY)
        assertEquals(2, partySet.size)
        assertTrue(partySet.none { it.song.id == "3" })

        val ratio = DjTrackAnalyzer.computeBeatmatchRatio(124f, 120f)
        assertEquals(124f / 120f, ratio, 0.001f)

        val clamped = DjTrackAnalyzer.computeBeatmatchRatio(150f, 95f)
        assertTrue(clamped in 0.93f..1.07f)
    }
}
