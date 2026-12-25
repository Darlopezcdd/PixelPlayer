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
        // Unanalyzed songs must safely use clean FILTER_ECHO_OUT instead of forcing messy beat overlaps
        assertTrue(wave1.all { it.mixStyle == DjMixStyle.FILTER_ECHO_OUT || it.mixStyle == DjMixStyle.BASS_SWAP })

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

    @Test
    fun `DjDeckFilterAudioProcessor stays active when configured and separates Mid-Side vocal vs beat bed`() {
        val sampleRate = 48_000
        val frames = 4096

        // Confirm Media3 never excludes the processor when track starts flat
        val flatProc = DjDeckFilterAudioProcessor()
        flatProc.configure(AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
        flatProc.resetFlat()
        assertTrue(flatProc.isActive(), "DJ processor must remain active once configured so live FX work mid-track")

        // Helper measuring Mid and Side RMS after stereo DSP processing
        fun measureMidSide(configure: (DjDeckFilterAudioProcessor) -> Unit): Pair<Double, Double> {
            val proc = DjDeckFilterAudioProcessor()
            proc.configure(AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
            configure(proc)
            proc.flush()

            val buf = ByteBuffer.allocateDirect(frames * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
            for (i in 0 until frames) {
                // Center 1250 Hz (vocal in Mid) + Side 1250 Hz (stereo synth out-of-phase)
                val midSig = 0.35 * sin(2.0 * PI * 1250.0 * i / sampleRate)
                val sideSig = 0.35 * sin(2.0 * PI * 1250.0 * i / sampleRate + 0.5)
                buf.putFloat((midSig + sideSig).toFloat())
                buf.putFloat((midSig - sideSig).toFloat())
            }
            buf.flip()
            proc.queueInput(buf)
            val out = proc.getOutput().order(ByteOrder.nativeOrder())
            var midSq = 0.0
            var sideSq = 0.0
            var n = 0
            while (out.remaining() >= 8) {
                val l = out.float.toDouble()
                val r = out.float.toDouble()
                val m = (l + r) * 0.5
                val s = (l - r) * 0.5
                midSq += m * m
                sideSq += s * s
                n++
            }
            return sqrt(midSq / n.coerceAtLeast(1)) to sqrt(sideSq / n.coerceAtLeast(1))
        }

        val (flatMid, flatSide) = measureMidSide { it.resetFlat() }
        val (vocalMid, vocalSide) = measureMidSide { it.setMixerState(vocalFocus = 1.0f) }
        val (beatMid, beatSide) = measureMidSide { it.setMixerState(beatBed = 1.0f) }

        assertTrue(vocalSide < flatSide * 0.45, "Vocal focus should suppress stereo Side ($vocalSide vs $flatSide)")
        assertTrue(vocalMid > flatMid * 0.85, "Vocal focus should preserve center Mid ($vocalMid vs $flatMid)")
        assertTrue(beatMid < flatMid * 0.45, "BeatBed should carve Mid vocal pocket ($beatMid vs $flatMid)")
        assertTrue(beatSide > flatSide * 0.95, "BeatBed should preserve wide stereo Side ($beatSide vs $flatSide)")
    }

    @Test
    fun `CamelotWheel and Goertzel Chromagram detect A-minor 8A and guard harmonic mashups`() {
        assertEquals(1.0f, CamelotWheel.compatibilityScore("8A", "8A"), 0.001f)
        assertTrue(CamelotWheel.isHarmonicMatch("8A", "9A"))
        assertTrue(CamelotWheel.isHarmonicMatch("8A", "8B"))
        assertFalse(CamelotWheel.isHarmonicMatch("8A", "2A"))

        // Harsh key clash must NEVER blend beats — should switch to clean Warm Echo-Out
        val (clashStyle, _) = DjTrackAnalyzer.chooseDynamicMixStyle(
            mood = DjMood.PARTY,
            intensity = DjMixIntensity.CLUB_PRO,
            outgoingBpm = 124f,
            incomingBpm = 124f,
            trackIndex = 0,
            outgoingKey = "8A",
            incomingKey = "2A",
            bothAnalyzed = true
        )
        assertEquals(DjMixStyle.FILTER_ECHO_OUT, clashStyle)

        // Matching analyzed BPMs & harmonic keys -> silky Bass Swap blend
        val (harmonicStyle, _) = DjTrackAnalyzer.chooseDynamicMixStyle(
            mood = DjMood.PARTY,
            intensity = DjMixIntensity.CLUB_PRO,
            outgoingBpm = 96f,
            incomingBpm = 98f,
            trackIndex = 0,
            outgoingKey = "8A",
            incomingKey = "9A",
            bothAnalyzed = true
        )
        assertEquals(DjMixStyle.BASS_SWAP, harmonicStyle)

        // Large BPM gap (96 vs 128) -> NEVER stack beats, use clean Warm Echo-Out
        val (mismatchStyle, _) = DjTrackAnalyzer.chooseDynamicMixStyle(
            mood = DjMood.PARTY,
            intensity = DjMixIntensity.CLUB_PRO,
            outgoingBpm = 96f,
            incomingBpm = 128f,
            trackIndex = 0,
            outgoingKey = "8A",
            incomingKey = "8A",
            bothAnalyzed = true
        )
        assertEquals(DjMixStyle.FILTER_ECHO_OUT, mismatchStyle)

        // Synthesize A minor triad (A3=220Hz, C4=261.63Hz, E4=329.63Hz) -> should detect 8A
        val sr = 11_025
        val pcm = FloatArray(sr * 2) { i ->
            val t = i.toDouble() / sr
            (0.45 * sin(2.0 * PI * 220.0 * t) +
                0.35 * sin(2.0 * PI * 261.6256 * t) +
                0.35 * sin(2.0 * PI * 329.6276 * t)).toFloat()
        }
        val chroma = DjAudioAnalyzer.computeChromaFromMonoPcm(pcm, sr)
        val detectedKey = DjAudioAnalyzer.detectCamelotKeyFromChroma(chroma)
        assertTrue(
            detectedKey == "8A" || detectedKey == "8B",
            "Expected A-minor/C-major (8A/8B) from A-C-E triad, got $detectedKey"
        )

        // Loudness auto-gain sanity
        assertTrue(DjAudioAnalyzer.computeAutoGainLinear(-19.0f) > 1.1f)
        assertTrue(DjAudioAnalyzer.computeAutoGainLinear(-7.0f) < 0.85f)
    }

    @Test
    fun `DjDeckFilterAudioProcessor Loop Roll, Riser synth, and Reverb Wash run cleanly without clipping`() {
        val sampleRate = 48_000
        val proc = DjDeckFilterAudioProcessor()
        proc.configure(AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))

        // Prime capture buffer with 160ms tone while flat
        val primeFrames = 7_680
        val primeBuf = ByteBuffer.allocateDirect(primeFrames * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        for (i in 0 until primeFrames) {
            val s = (0.4 * sin(2.0 * PI * 440.0 * i / sampleRate)).toFloat()
            primeBuf.putFloat(s); primeBuf.putFloat(s)
        }
        primeBuf.flip()
        proc.queueInput(primeBuf)
        proc.getOutput()

        // Now engage Loop Roll 1/4 beat (120ms) + Riser + Reverb Wash while feeding silence -> must keep outputting looped energy + riser!
        proc.setMixerState(loopRollMs = 120f, reverbWash = 0.45f, riserIntensity = 0.85f)
        val silentIn = ByteBuffer.allocateDirect(4096 * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        repeat(4096 * 2) { silentIn.putFloat(0f) }
        silentIn.flip()
        proc.queueInput(silentIn)
        val out = proc.getOutput().order(ByteOrder.nativeOrder())

        var peak = 0f
        while (out.hasRemaining()) {
            val v = out.float
            assertFalse(v.isNaN())
            assertTrue(v in -1.01f..1.01f)
            peak = maxOf(peak, abs(v))
        }
        assertTrue(peak > 0.12f, "Loop Roll + Riser should produce strong audible energy even on silent input (peak=$peak)")
    }

    @Test
    fun `PersonalDjManager adapts transition duration and style cleanly when user seeks forward near track end`() {
        // Plenty of time left -> preserves full Mashup
        val full = PersonalDjManager.adaptTransitionToRemainingTime(
            plannedStyle = DjMixStyle.MASHUP_BLEND,
            plannedDurationMs = 15_000,
            remainingMs = 45_000L,
            manualTrigger = false
        )
        assertEquals(DjMixStyle.MASHUP_BLEND to 15_000, full)

        // User scrubbed to 7s remaining -> switches long mashup to tighter Filter+Echo fitting remaining time
        val midSeek = PersonalDjManager.adaptTransitionToRemainingTime(
            plannedStyle = DjMixStyle.MASHUP_BLEND,
            plannedDurationMs = 15_000,
            remainingMs = 7_000L,
            manualTrigger = false
        )
        assertTrue(midSeek != null && midSeek.first == DjMixStyle.FILTER_ECHO_OUT && midSeek.second <= 6_500)

        // User scrubbed to 4s remaining -> compresses to crisp Fake-Out Drop fitting remaining time
        val tightSeek = PersonalDjManager.adaptTransitionToRemainingTime(
            plannedStyle = DjMixStyle.ACAPELLA_DROP,
            plannedDurationMs = 15_500,
            remainingMs = 4_000L,
            manualTrigger = false
        )
        assertTrue(tightSeek != null && tightSeek.first == DjMixStyle.FAKEOUT_DROP && tightSeek.second in 2_200..3_500)

        // User scrubbed to 1.2s remaining (auto) -> skips starting a hopeless mix so song finishes cleanly
        val tooLate = PersonalDjManager.adaptTransitionToRemainingTime(
            plannedStyle = DjMixStyle.MASHUP_BLEND,
            plannedDurationMs = 15_000,
            remainingMs = 1_200L,
            manualTrigger = false
        )
        assertEquals(null, tooLate)

        // Sad mode stays Smooth Fade even when compressed
        val sadSeek = PersonalDjManager.adaptTransitionToRemainingTime(
            plannedStyle = DjMixStyle.SMOOTH_FADE,
            plannedDurationMs = 9_500,
            remainingMs = 4_200L,
            manualTrigger = false
        )
        assertTrue(sadSeek != null && sadSeek.first == DjMixStyle.SMOOTH_FADE && sadSeek.second <= 3_700)
    }

    @Test
    fun `Warm Echo-Out syncs delay time and 2-bar duration to Track A BPM`() {
        // 96 BPM (reggaeton, <= 118 BPM) -> 3/4 beat = 468.75ms, 2 bars = 5000ms
        assertEquals(468.75f, DjMixAutomation.computeSyncedEchoDelayMs(96f), 0.5f)
        assertEquals(5_000L, DjMixAutomation.computeTwoBarEchoDurationMs(96f))

        // 126 BPM (house, > 118 BPM) -> 1/2 beat = 238.1ms, 2 bars = 3808ms
        assertEquals(238.1f, DjMixAutomation.computeSyncedEchoDelayMs(126f), 0.5f)
        val twoBar126 = DjMixAutomation.computeTwoBarEchoDurationMs(126f)
        assertTrue(twoBar126 in 3_750L..3_900L, "Expected ~3808ms for 2 bars @ 126 BPM, got $twoBar126")
    }

    @Test
    fun `Intro VAD ignores stereo sustained piano pad and accurately detects centered syllable-modulated vocal`() {
        val hopMs = DjAudioAnalyzer.ENVELOPE_HOP_MS // 20ms -> 50 Hz
        val totalFrames = 600 // 12 seconds
        val midVocal = FloatArray(totalFrames)
        val sideEnv = FloatArray(totalFrames)

        // 0..6.0s (frames 0..299): wide stereo sustained piano/synth pad (high Side, flat Mid) -> NOT vocal!
        for (i in 0 until 300) {
            midVocal[i] = 0.22f
            sideEnv[i] = 0.35f
        }
        // 6.0..12.0s (frames 300..599): centered syllable-modulated singing (5 Hz syllable envelope, strong Mid > Side)
        for (i in 300 until totalFrames) {
            val tSec = i * hopMs / 1000.0
            midVocal[i] = (0.45 + 0.35 * sin(2.0 * PI * 5.0 * tSec)).toFloat().coerceAtLeast(0.05f)
            sideEnv[i] = 0.14f
        }

        val detectedStartMs = DjAudioAnalyzer.detectIntroVocalStartMs(midVocal, sideEnv, hopMs = hopMs)
        assertTrue(
            detectedStartMs in 5_400L..6_600L,
            "Expected vocal start near 6000ms (ignoring stereo piano intro), got $detectedStartMs ms"
        )

        // Track B starting to sing immediately (1.0s) must NEVER trigger Bass Swap overlap -> forces clean Echo-Out
        val (style, _) = DjTrackAnalyzer.chooseDynamicMixStyle(
            mood = DjMood.PARTY,
            intensity = DjMixIntensity.CLUB_PRO,
            outgoingBpm = 96f,
            incomingBpm = 96f,
            trackIndex = 0,
            outgoingKey = "8A",
            incomingKey = "8A",
            bothAnalyzed = true,
            incomingIntroVocalMs = 1_000L
        )
        assertEquals(DjMixStyle.FILTER_ECHO_OUT, style)
    }

    @Test
    fun `Hot Cue 1 snaps to first real kick without ever cutting into intro vocals`() {
        val hopMs = DjAudioAnalyzer.ENVELOPE_HOP_MS // 20ms
        val env = FloatArray(600) { i ->
            val tMs = i * hopMs
            when {
                tMs < 1_000 -> 0.01f // dead silence
                tMs < 4_000 -> 0.18f // soft ambient pad
                else -> 0.90f        // drums / kick drop at 4000ms!
            }
        }
        // Vocals start at 8000ms -> Hot Cue #1 should jump right to ~4000ms (first kick on 120 BPM beat grid!)
        val cueWithRoom = DjAudioAnalyzer.findSmartCueInMs(
            introEnvelope = env,
            bpm = 120f, // 500ms beat
            beatPhaseMs = 0L,
            songDurationMs = 200_000L,
            introVocalStartMs = 8_000L,
            hopMs = hopMs
        )
        assertEquals(4_000L, cueWithRoom)

        // Vocals start at 1200ms -> must NEVER jump past singing!
        val cueEarlyVocal = DjAudioAnalyzer.findSmartCueInMs(
            introEnvelope = env,
            bpm = 120f,
            beatPhaseMs = 0L,
            songDurationMs = 200_000L,
            introVocalStartMs = 1_200L,
            hopMs = hopMs
        )
        assertTrue(cueEarlyVocal <= 1_200L, "Must never cue past vocal start ($cueEarlyVocal > 1200)")
    }

    @Test
    fun `Auto-Sync PLL computes signed beat phase error and nudges decks into lock`() {
        // 120 BPM -> beatMs = 500ms. Deck A beat at 1000ms, Deck B is 40ms ahead (1040ms) -> err = +40ms -> slow B (< 1.0)
        val errAhead = DjMixAutomation.computeWrappedPhaseErrorMs(
            posAMs = 1_000L,
            phaseAMs = 0L,
            posBMs = 1_040L,
            phaseBMs = 0L,
            beatMs = 500L,
            currentInSpeed = 1.0f
        )
        assertEquals(40f, errAhead, 0.5f)
        assertTrue(DjMixAutomation.computePllNudgeFactor(errAhead) < 1.0f)

        // Deck B is 35ms behind -> err = -35ms -> speed up B (> 1.0)
        val errBehind = DjMixAutomation.computeWrappedPhaseErrorMs(
            posAMs = 1_000L,
            phaseAMs = 0L,
            posBMs = 965L,
            phaseBMs = 0L,
            beatMs = 500L,
            currentInSpeed = 1.0f
        )
        assertEquals(-35f, errBehind, 0.5f)
        assertTrue(DjMixAutomation.computePllNudgeFactor(errBehind) > 1.0f)

        // Locked within ±10ms -> neutral 1.0f (zero pitch wobble!)
        assertEquals(1.0f, DjMixAutomation.computePllNudgeFactor(8f), 0.0001f)
    }

    @Test
    fun `Genre Family Block Sequencing keeps coherent Reggaeton and Electronic blocks instead of random jumps`() {
        val mixedLibrary = (1..6).map { makeSong("reg$it", "Perreo $it", "Reggaeton") } +
            (1..6).map { makeSong("rock$it", "Guitar Anthem $it", "Rock") } +
            (1..6).map { makeSong("regb$it", "Corrido $it", "Banda") }

        val set = DjTrackAnalyzer.buildOfflineDjSetlist(
            allSongs = mixedLibrary,
            mood = DjMood.PARTY,
            maxTracks = 10,
            anchorFamily = DjGenreFamily.URBANO_REGGAETON,
            random = Random(7)
        )
        assertEquals(10, set.size)
        // First 5 tracks MUST stay coherently in URBANO_REGGAETON (no jarring Rock/Banda jump!)
        assertTrue(
            set.take(5).all { it.genreFamily == DjGenreFamily.URBANO_REGGAETON },
            "Expected coherent Reggaeton opening block, got ${set.take(5).map { it.genreFamily }}"
        )
    }
}
