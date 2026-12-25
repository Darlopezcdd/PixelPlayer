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
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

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

    private fun measureToneRms(
        freqHz: Double,
        sampleRate: Int = 48_000,
        frames: Int = 4096,
        configure: (DjDeckFilterAudioProcessor) -> Unit
    ): Double {
        val filter = DjDeckFilterAudioProcessor()
        filter.configure(AudioFormat(sampleRate, 1, C.ENCODING_PCM_FLOAT))
        configure(filter)
        filter.flush()

        val input = ByteBuffer.allocateDirect(frames * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) {
            input.putFloat((0.45 * sin(2.0 * PI * freqHz * i / sampleRate)).toFloat())
        }
        input.flip()
        filter.queueInput(input)
        val out = filter.getOutput().order(ByteOrder.nativeOrder())
        var sum = 0.0
        var n = 0
        while (out.hasRemaining()) {
            val s = out.float.toDouble()
            assertFalse(s.isNaN())
            assertTrue(s in -1.01..1.01)
            sum += s * s
            n++
        }
        return sqrt(sum / n.coerceAtLeast(1))
    }

    @Test
    fun `DjDeckFilterAudioProcessor cuts low bass at 70Hz while keeping 4kHz highs intact`() {
        val bassFlat = measureToneRms(70.0) { it.resetFlat() }
        val bassCut = measureToneRms(70.0) { it.setBassGainDb(-18f) }
        assertTrue(bassCut < bassFlat * 0.35, "Expected -18dB bass cut ($bassCut) << flat ($bassFlat)")

        val highFlat = measureToneRms(4000.0) { it.resetFlat() }
        val highWithBassCut = measureToneRms(4000.0) { it.setBassGainDb(-18f) }
        assertTrue(highWithBassCut > highFlat * 0.85, "Highs ($highWithBassCut) should stay intact vs ($highFlat)")
    }

    @Test
    fun `DjDeckFilterAudioProcessor vocal pocket mid cut and Color FX HPF sweep work cleanly`() {
        val midFlat = measureToneRms(1100.0) { it.resetFlat() }
        val midPocket = measureToneRms(1100.0) { it.setEqGainsDb(lowDb = 0f, midDb = -12f, highDb = 0f) }
        assertTrue(midPocket < midFlat * 0.45, "Mid vocal pocket ($midPocket) should attenuate 1.1kHz vs ($midFlat)")

        val lowWithHpf = measureToneRms(120.0) { it.setColorFilter(0.8f) }
        val highWithHpf = measureToneRms(5000.0) { it.setColorFilter(0.8f) }
        assertTrue(lowWithHpf < highWithHpf * 0.25, "HPF sweep should strongly cut 120Hz ($lowWithHpf) vs 5kHz ($highWithHpf)")
    }

    @Test
    fun `DjDeckFilterAudioProcessor BPM Echo Out produces delayed tail without NaNs`() {
        val sampleRate = 48_000
        val filter = DjDeckFilterAudioProcessor()
        filter.configure(AudioFormat(sampleRate, 1, C.ENCODING_PCM_FLOAT))
        filter.setEchoOut(wetMix = 0.6f, delayMs = 200f, feedback = 0.5f) // 200ms = 9600 samples

        // Feed impulse in first block, then silence in second block (12000 frames covers 250ms)
        val blockFrames = 12_000
        val impulse = ByteBuffer.allocateDirect(blockFrames * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        for (i in 0 until blockFrames) {
            impulse.putFloat(if (i < 64) 0.8f else 0f)
        }
        impulse.flip()
        filter.queueInput(impulse)
        val out = filter.getOutput().order(ByteOrder.nativeOrder())

        var tailPeak = 0f
        var idx = 0
        while (out.hasRemaining()) {
            val s = out.float
            assertFalse(s.isNaN())
            if (idx in 9_500..9_750) {
                tailPeak = maxOf(tailPeak, abs(s))
            }
            idx++
        }
        assertTrue(tailPeak > 0.15f, "Expected audible echo repeat around 200ms (peak=$tailPeak)")
    }

    @Test
    fun `DjAudioAnalyzer detects accurate BPM and beat phase from synthetic 124 BPM kick envelope`() {
        val hopMs = DjAudioAnalyzer.ENVELOPE_HOP_MS // 20ms -> 50 Hz
        val targetBpm = 124.0
        val beatPeriodMs = 60_000.0 / targetBpm // ~483.87 ms
        val phaseOffsetMs = 120.0
        val totalFrames = 1_200 // 24 seconds
        val env = FloatArray(totalFrames)

        for (i in 0 until totalFrames) {
            val tMs = i * hopMs.toDouble()
            val posInBeat = ((tMs - phaseOffsetMs) % beatPeriodMs + beatPeriodMs) % beatPeriodMs
            // Sharp kick attack decaying exponentially over 60ms
            env[i] = (0.1 + 0.9 * exp(-posInBeat / 35.0)).toFloat()
        }

        val (detectedBpm, detectedPhaseMs) = DjAudioAnalyzer.estimateBpmFromEnvelope(env, hopMs = hopMs)
        assertTrue(
            abs(detectedBpm - targetBpm) <= 2.0,
            "Expected BPM near $targetBpm, got $detectedBpm"
        )
        // Phase should align within ~60ms of the synthetic kick offset
        val phaseErr = minOf(
            abs(detectedPhaseMs - phaseOffsetMs),
            abs(detectedPhaseMs + beatPeriodMs - phaseOffsetMs),
            abs(detectedPhaseMs - beatPeriodMs - phaseOffsetMs)
        )
        assertTrue(phaseErr <= 65.0, "Expected beat phase near $phaseOffsetMs ms, got $detectedPhaseMs ms (err=$phaseErr)")
    }

    @Test
    fun `DjTrackAnalyzer excludes recent history for Endless DJ rotation and preserves local-only rule`() {
        val library = (1..24).map { i ->
            makeSong(
                id = i.toString(),
                title = "Fiesta Track $i",
                genre = if (i % 2 == 0) "Reggaeton" else "House"
            )
        } + makeSong("999", "Remote Stream", "Pop", isRemote = true)

        val wave1 = DjTrackAnalyzer.buildOfflineDjSetlist(
            allSongs = library,
            mood = DjMood.PARTY,
            maxTracks = 10,
            intensity = DjMixIntensity.LONG_MASHUPS,
            random = Random(42)
        )
        assertEquals(10, wave1.size)
        assertTrue(wave1.none { it.song.id == "999" })
        assertTrue(wave1.any { it.mixStyle == DjMixStyle.MASHUP_BLEND })

        val wave1Ids = wave1.map { it.song.id }.toSet()
        val wave2 = DjTrackAnalyzer.buildOfflineDjSetlist(
            allSongs = library,
            mood = DjMood.PARTY,
            maxTracks = 10,
            excludeSongIds = wave1Ids,
            anchorBpm = wave1.last().estimatedBpm,
            intensity = DjMixIntensity.CLUB_PRO,
            random = Random(99)
        )
        assertEquals(10, wave2.size)
        assertTrue(wave2.none { it.song.id in wave1Ids }, "Wave 2 must not repeat Wave 1 songs when fresh songs exist")
    }

    @Test
    fun `PersonalDjCurator selectRotatedCandidates never violates TimSort contract on large libraries`() {
        val bigLibrary = (1..600).map { i ->
            makeSong(
                id = i.toString(),
                title = "Track $i",
                genre = if (i % 3 == 0) "Reggaeton" else if (i % 3 == 1) "Balada" else "Pop"
            )
        }
        val profiled = bigLibrary.associateBy({ it.id }, { DjTrackAnalyzer.profileSong(it) })
        repeat(10) { seed ->
            val selected = PersonalDjCurator.selectRotatedCandidates(
                pool = bigLibrary,
                profiled = profiled,
                mood = DjMood.PARTY,
                rng = Random(seed)
            )
            assertEquals(65, selected.size)
            assertEquals(65, selected.map { it.id }.toSet().size)
        }
    }
}
