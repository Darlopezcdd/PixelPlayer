package com.theveloper.pixelplay.data.ai.dj

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.theveloper.pixelplay.data.model.Song
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-local Pro DJ PCM audio analyzer (VirtualDJ / Mixed In Key style, 0 API tokens).
 *
 * Uses Android's built-in [MediaExtractor] + [MediaCodec] on [Dispatchers.IO] to compute:
 *  1. Exact BPM via bass-weighted onset-flux autocorrelation with sub-frame parabolic interpolation.
 *  2. Fractional-lag Beat-Grid Phase (`beatPhaseMs`) for kick-to-kick beat alignment.
 *  3. Musical Camelot Key (`1A`..`12B`) via 12-bin Goertzel Chromagram + Krumhansl-Schmuckler profiles.
 *  4. Integrated RMS Loudness (`loudnessDb`) for seamless Club Auto-Gain matching.
 *  5. Beat-snapped Drop/Groove Cue-In (`dropCueInMs`) and True Outro Start (`outroStartMs`).
 *
 * Cached in memory and persisted to `cacheDir/dj_audio_features_v2.json`.
 */
@Singleton
class DjAudioAnalyzer @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "DjAudioAnalyzer"
        private const val CACHE_FILENAME = "dj_audio_features_v3.json"
        private const val MAX_CACHE_ENTRIES = 600
        internal const val ENVELOPE_HOP_MS = 20 // 50 Hz onset envelope
        private const val CORE_WINDOW_SEC = 24
        private const val INTRO_WINDOW_SEC = 26
        private const val OUTRO_WINDOW_SEC = 24
        private const val TARGET_CLUB_LOUDNESS_DB = -13.5f

        // Krumhansl-Schmuckler tonal key profiles (Major & Minor, starting at C=0)
        private val KS_MAJOR = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
        private val KS_MINOR = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

        /**
         * Computes a safe linear auto-gain multiplier so tracks of different mastering loudness
         * blend smoothly at equal club volume without sudden jumps or clipping.
         */
        fun computeAutoGainLinear(loudnessDb: Float): Float {
            if (!loudnessDb.isFinite() || loudnessDb < -45f || loudnessDb > 0f) return 1.0f
            val diffDb = (TARGET_CLUB_LOUDNESS_DB - loudnessDb).coerceIn(-5.5f, 4.5f)
            return 10.0.pow(diffDb / 20.0).toFloat().coerceIn(0.55f, 1.35f)
        }

        /**
         * Estimates musical Camelot Key ("1A".."12B") from a 12-bin Pitch Class Profile (C..B)
         * using Pearson correlation against Krumhansl-Schmuckler tonal templates.
         */
        internal fun detectCamelotKeyFromChroma(chroma12: DoubleArray): String? {
            if (chroma12.size != 12) return null
            val sum = chroma12.sum()
            if (sum <= 1e-6 || !sum.isFinite()) return null

            val norm = DoubleArray(12) { chroma12[it] / sum }
            val meanX = norm.average()

            fun pearson(profile: DoubleArray, shift: Int): Double {
                val meanY = profile.average()
                var num = 0.0
                var denX = 0.0
                var denY = 0.0
                for (i in 0 until 12) {
                    val x = norm[(i + shift) % 12] - meanX
                    val y = profile[i] - meanY
                    num += x * y
                    denX += x * x
                    denY += y * y
                }
                val denom = sqrt(denX * denY)
                return if (denom > 1e-12) num / denom else -1.0
            }

            var bestScore = -2.0
            var bestPitchClass = 0
            var bestIsMajor = true

            for (pc in 0 until 12) {
                val maj = pearson(KS_MAJOR, pc)
                if (maj > bestScore) {
                    bestScore = maj
                    bestPitchClass = pc
                    bestIsMajor = true
                }
                val minScore = pearson(KS_MINOR, pc)
                if (minScore > bestScore) {
                    bestScore = minScore
                    bestPitchClass = pc
                    bestIsMajor = false
                }
            }
            return CamelotWheel.fromPitchClass(bestPitchClass, bestIsMajor)
        }

        /**
         * Computes a 12-bin Chromagram (C..B) across octaves 3..5 (130 Hz .. 988 Hz) from mono PCM
         * samples using fast Goertzel tone resonators.
         */
        internal fun computeChromaFromMonoPcm(samples: FloatArray, sampleRate: Int): DoubleArray {
            val chroma = DoubleArray(12)
            if (samples.size < 512 || sampleRate < 8000) return chroma

            // Use a representative 2048-sample Hann-windowed frame (or strided frames)
            val frameLen = 2048.coerceAtMost(samples.size)
            val stride = (samples.size / 6).coerceAtLeast(frameLen)

            // Precompute frequencies for pitch classes 0..11 across octaves 3, 4, 5
            // C3 = 130.8128 Hz (MIDI 48)
            val freqs = Array(12) { pc ->
                DoubleArray(3) { oct ->
                    val midi = 48 + oct * 12 + pc
                    440.0 * 2.0.pow((midi - 69) / 12.0)
                }
            }

            var start = 0
            var framesProcessed = 0
            while (start + frameLen <= samples.size && framesProcessed < 8) {
                for (pc in 0 until 12) {
                    var pcMag = 0.0
                    for (oct in 0 until 3) {
                        val f = freqs[pc][oct]
                        if (f >= sampleRate * 0.42) continue
                        val omega = 2.0 * PI * f / sampleRate
                        val coeff = 2.0 * cos(omega)
                        var s1 = 0.0
                        var s2 = 0.0
                        for (i in 0 until frameLen) {
                            val win = 0.5 * (1.0 - cos(2.0 * PI * i / (frameLen - 1)))
                            val s0 = samples[start + i] * win + coeff * s1 - s2
                            s2 = s1
                            s1 = s0
                        }
                        val power = s1 * s1 + s2 * s2 - coeff * s1 * s2
                        if (power > 0.0) pcMag += sqrt(power)
                    }
                    chroma[pc] += pcMag
                }
                start += stride
                framesProcessed++
            }
            return chroma
        }

        /**
         * Estimates BPM and fractional-lag downbeat phase from a 50 Hz (20 ms hop) energy envelope.
         */
        internal fun estimateBpmFromEnvelope(
            energyEnvelope: FloatArray,
            hopMs: Int = ENVELOPE_HOP_MS,
            minBpm: Float = 72f,
            maxBpm: Float = 172f
        ): Pair<Float, Long> {
            if (energyEnvelope.size < 80) return 118f to 0L

            val onset = FloatArray(energyEnvelope.size)
            var sumOnset = 0f
            for (i in 1 until energyEnvelope.size) {
                val diff = energyEnvelope[i] - energyEnvelope[i - 1]
                val v = if (diff > 0f) diff else 0f
                onset[i] = v
                sumOnset += v
            }
            val meanOnset = sumOnset / onset.size.coerceAtLeast(1)
            if (meanOnset <= 1e-6f) return 118f to 0L

            for (i in onset.indices) {
                onset[i] = (onset[i] - meanOnset * 0.5f).coerceAtLeast(0f)
            }

            val framesPerSec = 1000f / hopMs.toFloat()
            val minLag = ((60f / maxBpm) * framesPerSec).roundToInt().coerceAtLeast(10)
            val maxLag = ((60f / minBpm) * framesPerSec).roundToInt().coerceAtMost(onset.size / 3)
            if (maxLag <= minLag) return 118f to 0L

            var bestLag = minLag
            var bestScore = -1.0

            val lagScores = DoubleArray(maxLag + 1)
            for (lag in minLag..maxLag) {
                var corr = 0.0
                val limit = onset.size - lag
                for (i in 0 until limit) {
                    corr += onset[i].toDouble() * onset[i + lag].toDouble()
                }
                val doubleLag = lag * 2
                if (doubleLag < onset.size - 10) {
                    var corr2 = 0.0
                    val limit2 = onset.size - doubleLag
                    for (i in 0 until limit2) {
                        corr2 += onset[i].toDouble() * onset[i + doubleLag].toDouble()
                    }
                    corr = corr / limit + 0.45 * (corr2 / limit2)
                } else {
                    corr /= limit.coerceAtLeast(1)
                }

                val candidateBpm = 60.0 * framesPerSec / lag
                val prior = 1.0 - 0.14 * abs(candidateBpm - 116.0) / 60.0
                val score = corr * prior.coerceIn(0.75, 1.05)
                lagScores[lag] = score
                if (score > bestScore) {
                    bestScore = score
                    bestLag = lag
                }
            }

            val refinedLag = if (bestLag in (minLag + 1) until maxLag) {
                val y1 = lagScores[bestLag - 1]
                val y2 = lagScores[bestLag]
                val y3 = lagScores[bestLag + 1]
                val denom = (y1 - 2.0 * y2 + y3)
                if (abs(denom) > 1e-12) {
                    val delta = (0.5 * (y1 - y3) / denom).coerceIn(-0.5, 0.5)
                    bestLag + delta
                } else {
                    bestLag.toDouble()
                }
            } else {
                bestLag.toDouble()
            }

            val bpm = ((60.0 * framesPerSec) / refinedLag).toFloat().coerceIn(minBpm, maxBpm)

            // Fractional-lag beat-phase detector (zero drift across the full analysis window)
            val beatFrames = refinedLag.roundToInt().coerceAtLeast(1)
            var bestPhase = 0
            var bestPhaseEnergy = -1.0
            for (phase in 0 until beatFrames) {
                var acc = 0.0
                var k = 0
                var hits = 0
                while (true) {
                    val idx = (phase + k * refinedLag).roundToInt()
                    if (idx >= onset.size) break
                    acc += onset[idx].toDouble()
                    hits++
                    k++
                }
                val avg = if (hits > 0) acc / hits else 0.0
                if (avg > bestPhaseEnergy) {
                    bestPhaseEnergy = avg
                    bestPhase = phase
                }
            }

            val phaseMs = (bestPhase * hopMs).toLong()
            return bpm to phaseMs
        }

        internal fun findSmartCueInMs(
            introEnvelope: FloatArray,
            bpm: Float,
            beatPhaseMs: Long,
            songDurationMs: Long,
            hopMs: Int = ENVELOPE_HOP_MS
        ): Long {
            if (introEnvelope.size < 20 || songDurationMs < 60_000L) return 0L
            val maxEnergy = introEnvelope.maxOrNull() ?: return 0L
            if (maxEnergy <= 1e-5f) return 0L

            val window = (600 / hopMs).coerceAtLeast(4)
            val threshold = maxEnergy * 0.44f
            var grooveFrame = 0
            for (i in 0 until (introEnvelope.size - window)) {
                var sum = 0f
                for (j in 0 until window) sum += introEnvelope[i + j]
                if (sum / window >= threshold) {
                    grooveFrame = i
                    break
                }
            }

            val rawCueMs = (grooveFrame * hopMs).toLong()
            val maxAllowedCue = min(22_000L, (songDurationMs * 22L) / 100L)
            val boundedMs = rawCueMs.coerceIn(0L, maxAllowedCue)
            if (boundedMs < 1_500L) return 0L

            val beatMs = (60_000.0 / bpm.coerceIn(60f, 180f)).toLong().coerceAtLeast(250L)
            val beatsFromPhase = ((boundedMs - beatPhaseMs).toDouble() / beatMs).roundToInt().coerceAtLeast(0)
            return (beatPhaseMs + beatsFromPhase * beatMs).coerceIn(0L, maxAllowedCue)
        }

        /**
         * Finds the loudest post-intro chorus / drop peak inside the core analysis window,
         * snapped cleanly to the beat grid so Fake-Out Drops & Acapella Drops slam right on Beat 1!
         */
        internal fun findPeakDropMs(
            coreEnvelope: FloatArray,
            coreWindowStartMs: Long,
            bpm: Float,
            beatPhaseMs: Long,
            songDurationMs: Long,
            hopMs: Int = ENVELOPE_HOP_MS
        ): Long {
            val fallback = (songDurationMs * 28L / 100L).coerceIn(14_000L, 52_000L)
            if (coreEnvelope.size < 40 || songDurationMs < 60_000L) return fallback
            val window = (1_200 / hopMs).coerceAtLeast(10) // 1.2s energy window
            var bestIdx = 0
            var bestEnergy = -1f
            var acc = 0f
            for (i in 0 until coreEnvelope.size) {
                acc += coreEnvelope[i]
                if (i >= window) acc -= coreEnvelope[i - window]
                if (i >= window && acc > bestEnergy) {
                    bestEnergy = acc
                    bestIdx = i - window
                }
            }
            val rawMs = coreWindowStartMs + (bestIdx * hopMs).toLong()
            val beatMs = (60_000.0 / bpm.coerceIn(60f, 180f)).toLong().coerceAtLeast(250L)
            val beats = ((rawMs - beatPhaseMs).toDouble() / beatMs).roundToInt().coerceAtLeast(1)
            return (beatPhaseMs + beats * beatMs).coerceIn(10_000L, (songDurationMs * 55L / 100L).coerceAtLeast(15_000L))
        }

        internal fun findOutroStartMs(
            outroEnvelope: FloatArray,
            outroWindowStartMs: Long,
            songDurationMs: Long,
            hopMs: Int = ENVELOPE_HOP_MS
        ): Long {
            val defaultOutro = (songDurationMs - 16_000L).coerceAtLeast(songDurationMs / 2L)
            if (outroEnvelope.size < 25 || songDurationMs < 60_000L) return defaultOutro
            val peak = outroEnvelope.maxOrNull() ?: return defaultOutro
            if (peak <= 1e-5f) return defaultOutro

            val silenceThreshold = peak * 0.24f
            var lastEnergeticIdx = outroEnvelope.lastIndex
            while (lastEnergeticIdx > 10 && outroEnvelope[lastEnergeticIdx] < silenceThreshold) {
                lastEnergeticIdx--
            }
            val musicalEndMs = outroWindowStartMs + (lastEnergeticIdx * hopMs).toLong()
            val targetOutro = musicalEndMs - 15_000L
            return targetOutro.coerceIn(
                (songDurationMs * 60L) / 100L,
                (songDurationMs - 6_000L).coerceAtLeast(10_000L)
            )
        }
    }

    private data class DecodedWindow(
        val envelope: FloatArray,
        val loudnessDb: Float,
        val camelotKey: String?
    )

    private val gson = Gson()
    private val memoryCache = ConcurrentHashMap<String, DjAudioFeatures>()
    @Volatile
    private var diskLoaded = false

    fun getCached(songId: String): DjAudioFeatures? {
        ensureDiskCacheLoaded()
        return memoryCache[songId]
    }

    suspend fun analyzeSong(song: Song): DjAudioFeatures? = withContext(Dispatchers.IO) {
        ensureDiskCacheLoaded()
        memoryCache[song.id]?.let { return@withContext it }

        if (!DjTrackAnalyzer.isLocalSong(song)) return@withContext null

        val features = runCatching { extractAudioFeatures(song) }
            .onFailure { Timber.tag(TAG).d(it, "PCM analysis skipped for ${song.title}") }
            .getOrNull()

        if (features != null) {
            memoryCache[song.id] = features
            persistDiskCache()
        }
        features
    }

    private fun extractAudioFeatures(song: Song): DjAudioFeatures? {
        val durationMs = song.duration.coerceAtLeast(30_000L)
        val coreStartUs = ((durationMs * 0.28).toLong().coerceIn(8_000L, 65_000L)) * 1_000L
        val core = decodeWindow(song, startUs = coreStartUs, durationSec = CORE_WINDOW_SEC, detectKey = true)
            ?: return null

        val (bpm, corePhaseMs) = estimateBpmFromEnvelope(core.envelope)
        val beatMs = (60_000.0 / bpm).toLong().coerceAtLeast(250L)
        val globalPhaseMs = ((coreStartUs / 1_000L) + corePhaseMs) % beatMs

        val intro = decodeWindow(song, startUs = 0L, durationSec = INTRO_WINDOW_SEC, detectKey = false)
        val cueInMs = if (intro != null) {
            findSmartCueInMs(intro.envelope, bpm, globalPhaseMs, durationMs)
        } else {
            if (durationMs > 120_000L) 6_000L else 0L
        }

        val outroWinStartMs = (durationMs - OUTRO_WINDOW_SEC * 1000L).coerceAtLeast(0L)
        val outro = decodeWindow(song, startUs = outroWinStartMs * 1_000L, durationSec = OUTRO_WINDOW_SEC, detectKey = false)
        val outroStartMs = if (outro != null) {
            findOutroStartMs(outro.envelope, outroWinStartMs, durationMs)
        } else {
            (durationMs - 15_000L).coerceAtLeast(durationMs / 2L)
        }

        val avgEnergy = if (core.envelope.isNotEmpty()) {
            (core.envelope.average().toFloat() * 2.8f).coerceIn(0.1f, 0.99f)
        } else {
            0.6f
        }

        val coreStartMs = coreStartUs / 1_000L
        val peakDropMs = findPeakDropMs(core.envelope, coreStartMs, bpm, globalPhaseMs, durationMs)

        return DjAudioFeatures(
            songId = song.id,
            bpm = bpm,
            beatPhaseMs = globalPhaseMs,
            dropCueInMs = cueInMs,
            peakDropMs = peakDropMs,
            outroStartMs = outroStartMs,
            averageEnergy = avgEnergy,
            camelotKey = core.camelotKey,
            loudnessDb = core.loudnessDb
        )
    }

    private fun decodeWindow(
        song: Song,
        startUs: Long,
        durationSec: Int,
        detectKey: Boolean
    ): DecodedWindow? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            val uri = Uri.parse(song.contentUriString)
            if (uri.scheme == "content" || uri.scheme == "file") {
                extractor.setDataSource(context, uri, null)
            } else if (song.path.isNotBlank() && File(song.path).exists()) {
                extractor.setDataSource(song.path)
            } else {
                return null
            }

            var audioTrackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val tf = extractor.getTrackFormat(i)
                val mime = tf.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    format = tf
                    break
                }
            }
            if (audioTrackIndex < 0 || format == null) return null

            extractor.selectTrack(audioTrackIndex)
            if (startUs > 0L) {
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }

            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val endUs = startUs + durationSec * 1_000_000L
            val targetFrames = (durationSec * 1000) / ENVELOPE_HOP_MS
            val envelope = ArrayList<Float>(targetFrames + 16)

            // Collect compact downsampled mono PCM (~11 kHz) for fast Goertzel Chromagram key detection
            val keyBufferLimit = 36_000
            val keySamples = if (detectKey) FloatArray(keyBufferLimit) else FloatArray(0)
            var keyWritePos = 0
            var decimateStride = (sampleRate / 11_025).coerceAtLeast(1)
            var decimateCounter = 0

            var samplesPerHop = (sampleRate * ENVELOPE_HOP_MS / 1000).coerceAtLeast(128)
            var hopSumSq = 0.0
            var hopCount = 0
            var fullSumSq = 0.0
            var fullCount = 0L

            var lpState = 0f
            var lpAlpha = (2.0 * PI * 220.0 / sampleRate.coerceAtLeast(8000)).toFloat().coerceIn(0.01f, 0.5f)

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var iterations = 0

            while (!outputDone && iterations < 4000) {
                iterations++
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(5_000L)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex) ?: continue
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        val sampleTime = extractor.sampleTime
                        if (sampleSize < 0 || sampleTime > endUs) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, sampleSize, sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, 5_000L)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            samplesPerHop = (sampleRate * ENVELOPE_HOP_MS / 1000).coerceAtLeast(128)
                            decimateStride = (sampleRate / 11_025).coerceAtLeast(1)
                            lpAlpha = (2.0 * PI * 220.0 / sampleRate.coerceAtLeast(8000)).toFloat().coerceIn(0.01f, 0.5f)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                    }
                    outIndex >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val shortBuf = outBuf.order(ByteOrder.nativeOrder()).asShortBuffer()
                            val totalShorts = shortBuf.remaining()
                            var idx = 0
                            while (idx + channelCount <= totalShorts) {
                                var mono = 0f
                                for (c in 0 until channelCount) {
                                    mono += shortBuf.get(idx + c) / 32768f
                                }
                                mono /= channelCount
                                fullSumSq += mono * mono
                                fullCount++

                                if (detectKey && keyWritePos < keyBufferLimit) {
                                    if (decimateCounter % decimateStride == 0) {
                                        keySamples[keyWritePos++] = mono
                                    }
                                    decimateCounter++
                                }

                                lpState += lpAlpha * (mono - lpState)
                                val weighted = lpState * 0.75f + mono * 0.25f
                                hopSumSq += weighted * weighted
                                hopCount++
                                if (hopCount >= samplesPerHop) {
                                    envelope.add(sqrt(hopSumSq / hopCount).toFloat())
                                    hopSumSq = 0.0
                                    hopCount = 0
                                }
                                idx += channelCount
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                        if (envelope.size >= targetFrames) {
                            outputDone = true
                        }
                    }
                }
            }

            if (envelope.size < 80) return null

            val rms = sqrt(fullSumSq / fullCount.coerceAtLeast(1L)).coerceAtLeast(1e-6)
            val loudnessDb = (20.0 * log10(rms)).toFloat().coerceIn(-40f, -1f)

            val camelotKey = if (detectKey && keyWritePos >= 4096) {
                val effectiveSr = (sampleRate / decimateStride).coerceAtLeast(8000)
                val trimmed = if (keyWritePos == keySamples.size) keySamples else keySamples.copyOf(keyWritePos)
                val chroma = computeChromaFromMonoPcm(trimmed, effectiveSr)
                detectCamelotKeyFromChroma(chroma)
            } else {
                null
            }

            return DecodedWindow(
                envelope = envelope.toFloatArray(),
                loudnessDb = loudnessDb,
                camelotKey = camelotKey
            )
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun ensureDiskCacheLoaded() {
        if (diskLoaded) return
        synchronized(this) {
            if (diskLoaded) return
            val file = File(context.cacheDir, CACHE_FILENAME)
            if (file.exists()) {
                runCatching {
                    val type = object : TypeToken<Map<String, DjAudioFeatures>>() {}.type
                    val map: Map<String, DjAudioFeatures>? = gson.fromJson(file.readText(), type)
                    map?.let { memoryCache.putAll(it) }
                }.onFailure {
                    Timber.tag(TAG).d(it, "Could not load DJ audio cache v2")
                }
            }
            diskLoaded = true
        }
    }

    private fun persistDiskCache() {
        synchronized(this) {
            runCatching {
                val snapshot = if (memoryCache.size > MAX_CACHE_ENTRIES) {
                    memoryCache.entries.take(MAX_CACHE_ENTRIES).associate { it.key to it.value }
                } else {
                    HashMap(memoryCache)
                }
                File(context.cacheDir, CACHE_FILENAME).writeText(gson.toJson(snapshot))
            }
        }
    }
}
