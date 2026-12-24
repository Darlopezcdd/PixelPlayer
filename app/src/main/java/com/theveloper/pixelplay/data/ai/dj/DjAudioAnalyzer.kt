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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-local PCM audio analyzer for the Personal AI DJ.
 *
 * Uses Android's built-in [MediaExtractor] + [MediaCodec] to decode short windows of local audio
 * files on-device (0 API tokens, 0 external binaries) and compute:
 *  - True BPM via onset-flux autocorrelation (70..176 BPM, with octave disambiguation).
 *  - Downbeat / beat-grid phase offset (`beatPhaseMs`) for kick-to-kick beat alignment.
 *  - Smart Cue-In point (`dropCueInMs`) snapped to the beat grid after silent/ambient intros.
 *  - Real Outro trigger point (`outroStartMs`) before trailing silence/fade-out.
 *
 * Results are cached in memory and persisted to `cacheDir/dj_audio_features_v1.json`.
 */
@Singleton
class DjAudioAnalyzer @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "DjAudioAnalyzer"
        private const val CACHE_FILENAME = "dj_audio_features_v1.json"
        private const val MAX_CACHE_ENTRIES = 600
        internal const val ENVELOPE_HOP_MS = 20 // 50 Hz onset envelope
        private const val CORE_WINDOW_SEC = 26
        private const val INTRO_WINDOW_SEC = 28
        private const val OUTRO_WINDOW_SEC = 26

        /**
         * Estimates BPM from a 50 Hz (20 ms hop) energy/onset envelope using half-wave rectified
         * spectral-energy flux + lag autocorrelation with musical tempo prior.
         */
        internal fun estimateBpmFromEnvelope(
            energyEnvelope: FloatArray,
            hopMs: Int = ENVELOPE_HOP_MS,
            minBpm: Float = 72f,
            maxBpm: Float = 172f
        ): Pair<Float, Long> {
            if (energyEnvelope.size < 80) return 118f to 0L

            // Onset strength signal (half-wave rectified positive energy delta)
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

            // Remove DC bias for clean autocorrelation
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
                // Also reinforce 2x lag (half-bar / bar periodicity) for rock-solid tempo lock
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

                // Gentle perceptual tempo prior centered near 116 BPM to resolve half/double ambiguity
                val candidateBpm = 60.0 * framesPerSec / lag
                val prior = 1.0 - 0.14 * abs(candidateBpm - 116.0) / 60.0
                val score = corr * prior.coerceIn(0.75, 1.05)
                lagScores[lag] = score
                if (score > bestScore) {
                    bestScore = score
                    bestLag = lag
                }
            }

            // Parabolic interpolation around bestLag for sub-frame BPM accuracy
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

            // Find strongest beat phase within [0, beatPeriodFrames) using fractional lag to avoid drift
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

        /**
         * Finds the smart Cue-In point (in ms) from the intro energy envelope, skipping dead
         * silence or quiet ambient intros and snapping to the detected beat grid.
         */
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

            // Smoothed 0.6s moving average to find where the beat/groove genuinely enters
            val window = (600 / hopMs).coerceAtLeast(4)
            val threshold = maxEnergy * 0.42f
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
            // Don't skip too far into short tracks; cap at min(22s, 22% of duration)
            val maxAllowedCue = min(22_000L, (songDurationMs * 22L) / 100L)
            val boundedMs = rawCueMs.coerceIn(0L, maxAllowedCue)
            if (boundedMs < 1_500L) return 0L

            // Snap cleanly to the nearest beat on the track's beat grid
            val beatMs = (60_000.0 / bpm.coerceIn(60f, 180f)).toLong().coerceAtLeast(250L)
            val beatsFromPhase = ((boundedMs - beatPhaseMs).toDouble() / beatMs).roundToInt().coerceAtLeast(0)
            return (beatPhaseMs + beatsFromPhase * beatMs).coerceIn(0L, maxAllowedCue)
        }

        /**
         * Finds where the song's energy begins dropping near the end so the DJ starts mixing
         * BEFORE trailing silence or long fade-outs.
         */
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

            // Scan backwards from the end to find last frame with real musical energy (> 22% peak)
            val silenceThreshold = peak * 0.22f
            var lastEnergeticIdx = outroEnvelope.lastIndex
            while (lastEnergeticIdx > 10 && outroEnvelope[lastEnergeticIdx] < silenceThreshold) {
                lastEnergeticIdx--
            }
            val musicalEndMs = outroWindowStartMs + (lastEnergeticIdx * hopMs).toLong()
            // Start transition ~14s before actual musical end
            val targetOutro = musicalEndMs - 14_000L
            return targetOutro.coerceIn(
                (songDurationMs * 60L) / 100L,
                (songDurationMs - 6_000L).coerceAtLeast(10_000L)
            )
        }
    }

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
        val coreStartUs = ((durationMs * 0.25).toLong().coerceIn(8_000L, 60_000L)) * 1_000L
        val coreEnv = decodeLowBandEnvelope(song, startUs = coreStartUs, durationSec = CORE_WINDOW_SEC)
            ?: return null

        val (bpm, corePhaseMs) = estimateBpmFromEnvelope(coreEnv)
        val beatMs = (60_000.0 / bpm).toLong().coerceAtLeast(250L)
        val globalPhaseMs = ((coreStartUs / 1_000L) + corePhaseMs) % beatMs

        // Intro window for true groove/drop Cue-In
        val introEnv = decodeLowBandEnvelope(song, startUs = 0L, durationSec = INTRO_WINDOW_SEC)
        val cueInMs = if (introEnv != null) {
            findSmartCueInMs(introEnv, bpm, globalPhaseMs, durationMs)
        } else {
            if (durationMs > 120_000L) 6_000L else 0L
        }

        // Outro window for true musical ending
        val outroWinStartMs = (durationMs - OUTRO_WINDOW_SEC * 1000L).coerceAtLeast(0L)
        val outroEnv = decodeLowBandEnvelope(song, startUs = outroWinStartMs * 1_000L, durationSec = OUTRO_WINDOW_SEC)
        val outroStartMs = if (outroEnv != null) {
            findOutroStartMs(outroEnv, outroWinStartMs, durationMs)
        } else {
            (durationMs - 15_000L).coerceAtLeast(durationMs / 2L)
        }

        val avgEnergy = if (coreEnv.isNotEmpty()) {
            (coreEnv.average().toFloat() * 2.8f).coerceIn(0.1f, 0.99f)
        } else {
            0.6f
        }

        return DjAudioFeatures(
            songId = song.id,
            bpm = bpm,
            beatPhaseMs = globalPhaseMs,
            dropCueInMs = cueInMs,
            outroStartMs = outroStartMs,
            averageEnergy = avgEnergy
        )
    }

    /**
     * Decodes a window of a local track with [MediaExtractor] + [MediaCodec] and computes a
     * 50 Hz (20 ms hop) bass-weighted RMS energy envelope without storing raw PCM in RAM.
     */
    private fun decodeLowBandEnvelope(song: Song, startUs: Long, durationSec: Int): FloatArray? {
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

            var samplesPerHop = (sampleRate * ENVELOPE_HOP_MS / 1000).coerceAtLeast(128)
            var hopSumSq = 0.0
            var hopCount = 0
            // Simple 1-pole low-pass (~220 Hz) to emphasize kick drum & bassline hits
            var lpState = 0f
            var lpAlpha = (2.0 * Math.PI * 220.0 / sampleRate.coerceAtLeast(8000)).toFloat().coerceIn(0.01f, 0.5f)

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
                            lpAlpha = (2.0 * Math.PI * 220.0 / sampleRate.coerceAtLeast(8000)).toFloat().coerceIn(0.01f, 0.5f)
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
                                // Combine low-pass kick emphasis (75%) + full-band energy (25%)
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

            return if (envelope.size >= 80) envelope.toFloatArray() else null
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
                    Timber.tag(TAG).d(it, "Could not load DJ audio cache")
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
