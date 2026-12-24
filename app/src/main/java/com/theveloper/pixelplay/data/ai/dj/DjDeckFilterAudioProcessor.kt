package com.theveloper.pixelplay.data.ai.dj

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Pro Club DJ channel-strip DSP processor (per deck):
 *  1. 3-Band Isolator EQ: Low shelf (190 Hz), Mid vocal pocket (1100 Hz), High shelf (4800 Hz).
 *  2. Pioneer-style Color FX Resonant Filter:
 *       - colorFilter > 0f -> Resonant High-Pass sweep (40 Hz -> 4200 Hz)
 *       - colorFilter < 0f -> Resonant Low-Pass sweep (16000 Hz -> 260 Hz)
 *  3. BPM-synced Stereo Echo Out delay line (dotted-eighth / half-beat feedback wash).
 *  4. Smooth soft-clip saturation so stacked club decks never distort.
 *
 * When all parameters are neutral (flat), [isActive] returns false for zero CPU overhead.
 */
@UnstableApi
class DjDeckFilterAudioProcessor : AudioProcessor {

    companion object {
        private const val LOW_SHELF_HZ = 190.0
        private const val MID_PEAK_HZ = 1100.0
        private const val MID_PEAK_Q = 0.85
        private const val HIGH_SHELF_HZ = 4800.0
        private const val SHELF_SLOPE = 0.85
        private const val MAX_ECHO_SECONDS = 1.0f
        private val NATIVE_ORDER: ByteOrder = ByteOrder.nativeOrder()
    }

    private data class BiquadCoeff(
        val b0: Float,
        val b1: Float,
        val b2: Float,
        val a1: Float,
        val a2: Float
    )

    private data class ChannelStripSnapshot(
        val low: BiquadCoeff?,
        val mid: BiquadCoeff?,
        val high: BiquadCoeff?,
        val colorFx: BiquadCoeff?,
        val echoWet: Float,
        val echoFeedback: Float,
        val echoDelaySamples: Int
    )

    @Volatile private var lowGainDb: Float = 0f
    @Volatile private var midGainDb: Float = 0f
    @Volatile private var highGainDb: Float = 0f
    @Volatile private var colorFilterAmount: Float = 0f // -1f (LPF) .. 0f (off) .. +1f (HPF)
    @Volatile private var echoWetMix: Float = 0f // 0f .. 0.78f
    @Volatile private var echoFeedback: Float = 0.45f // 0f .. 0.70f
    @Volatile private var echoDelayMs: Float = 375f // dotted-eighth @ 120 BPM

    @Volatile
    private var strip: ChannelStripSnapshot = ChannelStripSnapshot(null, null, null, null, 0f, 0.45f, 0)

    private var format: AudioFormat = AudioFormat.NOT_SET
    private var outputBuffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var inputEnded = false

    // Per-channel biquad states (4 stages)
    private var lowZ1 = FloatArray(0); private var lowZ2 = FloatArray(0)
    private var midZ1 = FloatArray(0); private var midZ2 = FloatArray(0)
    private var highZ1 = FloatArray(0); private var highZ2 = FloatArray(0)
    private var fxZ1 = FloatArray(0); private var fxZ2 = FloatArray(0)

    // Per-channel circular delay buffers for BPM Echo Out
    private var echoBuf: Array<FloatArray> = emptyArray()
    private var echoWriteIdx: Int = 0
    private var echoBufLen: Int = 0

    fun setBassGainDb(gainDb: Float) {
        lowGainDb = gainDb.coerceIn(-24f, 6f)
        rebuildSnapshot()
    }

    fun setEqGainsDb(lowDb: Float, midDb: Float = 0f, highDb: Float = 0f) {
        lowGainDb = lowDb.coerceIn(-24f, 6f)
        midGainDb = midDb.coerceIn(-24f, 6f)
        highGainDb = highDb.coerceIn(-24f, 6f)
        rebuildSnapshot()
    }

    /**
     * Pioneer-style Color FX knob:
     *  - `0f`: bypassed
     *  - `+0.01f .. +1f`: Resonant High-Pass sweep (40 Hz -> 4200 Hz)
     *  - `-1f .. -0.01f`: Resonant Low-Pass sweep (16000 Hz -> 260 Hz)
     */
    fun setColorFilter(amount: Float) {
        colorFilterAmount = amount.coerceIn(-1f, 1f)
        rebuildSnapshot()
    }

    fun setEchoOut(wetMix: Float, delayMs: Float = 375f, feedback: Float = 0.48f) {
        echoWetMix = wetMix.coerceIn(0f, 0.78f)
        echoDelayMs = delayMs.coerceIn(120f, 800f)
        echoFeedback = feedback.coerceIn(0f, 0.68f)
        rebuildSnapshot()
    }

    fun setMixerState(
        lowDb: Float = 0f,
        midDb: Float = 0f,
        highDb: Float = 0f,
        colorFilter: Float = 0f,
        echoWet: Float = 0f,
        echoDelayMs: Float = 375f,
        echoFeedback: Float = 0.48f
    ) {
        lowGainDb = lowDb.coerceIn(-24f, 6f)
        midGainDb = midDb.coerceIn(-24f, 6f)
        highGainDb = highDb.coerceIn(-24f, 6f)
        colorFilterAmount = colorFilter.coerceIn(-1f, 1f)
        echoWetMix = echoWet.coerceIn(0f, 0.78f)
        this.echoDelayMs = echoDelayMs.coerceIn(120f, 800f)
        this.echoFeedback = echoFeedback.coerceIn(0f, 0.68f)
        rebuildSnapshot()
    }

    fun resetFlat() {
        lowGainDb = 0f
        midGainDb = 0f
        highGainDb = 0f
        colorFilterAmount = 0f
        echoWetMix = 0f
        echoFeedback = 0.45f
        rebuildSnapshot()
        clearEchoBuffers()
    }

    private fun rebuildSnapshot() {
        val sr = format.sampleRate
        if (sr <= 0) {
            strip = ChannelStripSnapshot(null, null, null, null, 0f, echoFeedback, 0)
            return
        }
        val low = if (abs(lowGainDb) >= 0.1f) computeLowShelf(LOW_SHELF_HZ, sr.toDouble(), lowGainDb.toDouble()) else null
        val mid = if (abs(midGainDb) >= 0.1f) computePeakingEq(MID_PEAK_HZ, sr.toDouble(), midGainDb.toDouble(), MID_PEAK_Q) else null
        val high = if (abs(highGainDb) >= 0.1f) computeHighShelf(HIGH_SHELF_HZ, sr.toDouble(), highGainDb.toDouble()) else null
        val fx = when {
            colorFilterAmount > 0.02f -> {
                // Logarithmic HPF sweep: 40 Hz -> 4200 Hz
                val cutoff = (40.0 * (4200.0 / 40.0).pow(colorFilterAmount.toDouble())).coerceAtMost(sr * 0.42)
                computeHighPass(cutoff, sr.toDouble(), q = 1.45)
            }
            colorFilterAmount < -0.02f -> {
                // Logarithmic LPF sweep: 16000 Hz -> 260 Hz
                val amt = abs(colorFilterAmount).toDouble()
                val maxFreq = (sr * 0.42).coerceAtMost(16000.0)
                val cutoff = (maxFreq * (260.0 / maxFreq).pow(amt)).coerceAtLeast(220.0)
                computeLowPass(cutoff, sr.toDouble(), q = 1.35)
            }
            else -> null
        }
        val maxDelay = (echoBufLen - 1).coerceAtLeast(1)
        val delaySamples = ((echoDelayMs / 1000f) * sr).toInt().coerceIn(1, maxDelay)
        strip = ChannelStripSnapshot(
            low = low,
            mid = mid,
            high = high,
            colorFx = fx,
            echoWet = echoWetMix,
            echoFeedback = echoFeedback,
            echoDelaySamples = delaySamples
        )
    }

    override fun configure(inputAudioFormat: AudioFormat): AudioFormat {
        val supported = (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) &&
            inputAudioFormat.channelCount > 0 &&
            inputAudioFormat.sampleRate > 0

        if (!supported) {
            format = AudioFormat.NOT_SET
            strip = ChannelStripSnapshot(null, null, null, null, 0f, 0.45f, 0)
            return AudioFormat.NOT_SET
        }

        format = inputAudioFormat
        val ch = inputAudioFormat.channelCount
        lowZ1 = FloatArray(ch); lowZ2 = FloatArray(ch)
        midZ1 = FloatArray(ch); midZ2 = FloatArray(ch)
        highZ1 = FloatArray(ch); highZ2 = FloatArray(ch)
        fxZ1 = FloatArray(ch); fxZ2 = FloatArray(ch)

        echoBufLen = (inputAudioFormat.sampleRate * MAX_ECHO_SECONDS).toInt().coerceAtLeast(1024)
        echoBuf = Array(ch) { FloatArray(echoBufLen) }
        echoWriteIdx = 0

        rebuildSnapshot()
        return inputAudioFormat
    }

    override fun isActive(): Boolean {
        if (format == AudioFormat.NOT_SET) return false
        return abs(lowGainDb) >= 0.1f ||
            abs(midGainDb) >= 0.1f ||
            abs(highGainDb) >= 0.1f ||
            abs(colorFilterAmount) > 0.02f ||
            echoWetMix > 0.005f
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val s = strip
        val anyActive = s.low != null || s.mid != null || s.high != null || s.colorFx != null || s.echoWet > 0.005f
        if (!anyActive) {
            val out = ensureOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }

        val out = ensureOutputBuffer(remaining)
        val channels = format.channelCount
        val inBuf = inputBuffer.order(NATIVE_ORDER)
        val hasEcho = s.echoWet > 0.005f && echoBufLen > 1 && echoBuf.size == channels
        val delaySamples = s.echoDelaySamples

        if (format.encoding == C.ENCODING_PCM_FLOAT) {
            val frames = remaining / (channels * Float.SIZE_BYTES)
            for (f in 0 until frames) {
                val readIdx = if (hasEcho) (echoWriteIdx - delaySamples + echoBufLen) % echoBufLen else 0
                for (ch in 0 until channels) {
                    var y = processStages(inBuf.float, ch, s)
                    if (hasEcho) {
                        val delayed = echoBuf[ch][readIdx]
                        val dry = 1f - s.echoWet * 0.45f
                        val mixed = y * dry + delayed * s.echoWet
                        echoBuf[ch][echoWriteIdx] = (y + delayed * s.echoFeedback).coerceIn(-1.2f, 1.2f)
                        y = mixed
                    }
                    out.putFloat(softClip(y))
                }
                if (hasEcho) {
                    echoWriteIdx = (echoWriteIdx + 1) % echoBufLen
                }
            }
        } else {
            val frames = remaining / (channels * Short.SIZE_BYTES)
            for (f in 0 until frames) {
                val readIdx = if (hasEcho) (echoWriteIdx - delaySamples + echoBufLen) % echoBufLen else 0
                for (ch in 0 until channels) {
                    var y = processStages(inBuf.short / 32768f, ch, s)
                    if (hasEcho) {
                        val delayed = echoBuf[ch][readIdx]
                        val dry = 1f - s.echoWet * 0.45f
                        val mixed = y * dry + delayed * s.echoWet
                        echoBuf[ch][echoWriteIdx] = (y + delayed * s.echoFeedback).coerceIn(-1.2f, 1.2f)
                        y = mixed
                    }
                    val clipped = softClip(y)
                    val pcm = (clipped * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    out.putShort(pcm)
                }
                if (hasEcho) {
                    echoWriteIdx = (echoWriteIdx + 1) % echoBufLen
                }
            }
        }

        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    private fun processStages(sample: Float, ch: Int, s: ChannelStripSnapshot): Float {
        var x = sample
        s.low?.let { c ->
            val y = c.b0 * x + lowZ1[ch]
            lowZ1[ch] = c.b1 * x - c.a1 * y + lowZ2[ch]
            lowZ2[ch] = c.b2 * x - c.a2 * y
            x = y
        }
        s.mid?.let { c ->
            val y = c.b0 * x + midZ1[ch]
            midZ1[ch] = c.b1 * x - c.a1 * y + midZ2[ch]
            midZ2[ch] = c.b2 * x - c.a2 * y
            x = y
        }
        s.high?.let { c ->
            val y = c.b0 * x + highZ1[ch]
            highZ1[ch] = c.b1 * x - c.a1 * y + highZ2[ch]
            highZ2[ch] = c.b2 * x - c.a2 * y
            x = y
        }
        s.colorFx?.let { c ->
            val y = c.b0 * x + fxZ1[ch]
            fxZ1[ch] = c.b1 * x - c.a1 * y + fxZ2[ch]
            fxZ2[ch] = c.b2 * x - c.a2 * y
            x = y
        }
        return x
    }

    private fun softClip(x: Float): Float {
        if (x > -0.92f && x < 0.92f) return x
        return tanh(x.toDouble()).toFloat()
    }

    override fun queueEndOfStream() {
        inputEnded = true
    }

    override fun getOutput(): ByteBuffer {
        val out = outputBuffer
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        return out
    }

    override fun isEnded(): Boolean = inputEnded && outputBuffer === AudioProcessor.EMPTY_BUFFER

    override fun flush() {
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        inputEnded = false
        lowZ1.fill(0f); lowZ2.fill(0f)
        midZ1.fill(0f); midZ2.fill(0f)
        highZ1.fill(0f); highZ2.fill(0f)
        fxZ1.fill(0f); fxZ2.fill(0f)
        clearEchoBuffers()
    }

    override fun reset() {
        flush()
        format = AudioFormat.NOT_SET
        strip = ChannelStripSnapshot(null, null, null, null, 0f, 0.45f, 0)
        lowZ1 = FloatArray(0); lowZ2 = FloatArray(0)
        midZ1 = FloatArray(0); midZ2 = FloatArray(0)
        highZ1 = FloatArray(0); highZ2 = FloatArray(0)
        fxZ1 = FloatArray(0); fxZ2 = FloatArray(0)
        echoBuf = emptyArray()
        echoBufLen = 0
        echoWriteIdx = 0
    }

    private fun clearEchoBuffers() {
        for (buf in echoBuf) buf.fill(0f)
        echoWriteIdx = 0
    }

    private fun ensureOutputBuffer(sizeBytes: Int): ByteBuffer {
        if (outputBuffer.capacity() < sizeBytes) {
            outputBuffer = ByteBuffer.allocateDirect(sizeBytes).order(NATIVE_ORDER)
        } else {
            outputBuffer.clear()
        }
        return outputBuffer
    }

    private fun computeLowShelf(freqHz: Double, sampleRateHz: Double, gainDb: Double): BiquadCoeff {
        val a = 10.0.pow(gainDb / 40.0)
        val omega = 2.0 * PI * freqHz / sampleRateHz
        val sinW = sin(omega)
        val cosW = cos(omega)
        val alpha = sinW / 2.0 * sqrt((a + 1.0 / a) * (1.0 / SHELF_SLOPE - 1.0) + 2.0)
        val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha

        val b0 = a * ((a + 1.0) - (a - 1.0) * cosW + twoSqrtAAlpha)
        val b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW)
        val b2 = a * ((a + 1.0) - (a - 1.0) * cosW - twoSqrtAAlpha)
        val a0 = (a + 1.0) + (a - 1.0) * cosW + twoSqrtAAlpha
        val a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW)
        val a2 = (a + 1.0) + (a - 1.0) * cosW - twoSqrtAAlpha
        return normalize(b0, b1, b2, a0, a1, a2)
    }

    private fun computeHighShelf(freqHz: Double, sampleRateHz: Double, gainDb: Double): BiquadCoeff {
        val a = 10.0.pow(gainDb / 40.0)
        val omega = 2.0 * PI * freqHz / sampleRateHz
        val sinW = sin(omega)
        val cosW = cos(omega)
        val alpha = sinW / 2.0 * sqrt((a + 1.0 / a) * (1.0 / SHELF_SLOPE - 1.0) + 2.0)
        val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha

        val b0 = a * ((a + 1.0) + (a - 1.0) * cosW + twoSqrtAAlpha)
        val b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW)
        val b2 = a * ((a + 1.0) + (a - 1.0) * cosW - twoSqrtAAlpha)
        val a0 = (a + 1.0) - (a - 1.0) * cosW + twoSqrtAAlpha
        val a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW)
        val a2 = (a + 1.0) - (a - 1.0) * cosW - twoSqrtAAlpha
        return normalize(b0, b1, b2, a0, a1, a2)
    }

    private fun computePeakingEq(freqHz: Double, sampleRateHz: Double, gainDb: Double, q: Double): BiquadCoeff {
        val a = 10.0.pow(gainDb / 40.0)
        val omega = 2.0 * PI * freqHz / sampleRateHz
        val sinW = sin(omega)
        val cosW = cos(omega)
        val alpha = sinW / (2.0 * q)

        val b0 = 1.0 + alpha * a
        val b1 = -2.0 * cosW
        val b2 = 1.0 - alpha * a
        val a0 = 1.0 + alpha / a
        val a1 = -2.0 * cosW
        val a2 = 1.0 - alpha / a
        return normalize(b0, b1, b2, a0, a1, a2)
    }

    private fun computeHighPass(freqHz: Double, sampleRateHz: Double, q: Double): BiquadCoeff {
        val omega = 2.0 * PI * freqHz / sampleRateHz
        val sinW = sin(omega)
        val cosW = cos(omega)
        val alpha = sinW / (2.0 * q)

        val b0 = (1.0 + cosW) / 2.0
        val b1 = -(1.0 + cosW)
        val b2 = (1.0 + cosW) / 2.0
        val a0 = 1.0 + alpha
        val a1 = -2.0 * cosW
        val a2 = 1.0 - alpha
        return normalize(b0, b1, b2, a0, a1, a2)
    }

    private fun computeLowPass(freqHz: Double, sampleRateHz: Double, q: Double): BiquadCoeff {
        val omega = 2.0 * PI * freqHz / sampleRateHz
        val sinW = sin(omega)
        val cosW = cos(omega)
        val alpha = sinW / (2.0 * q)

        val b0 = (1.0 - cosW) / 2.0
        val b1 = 1.0 - cosW
        val b2 = (1.0 - cosW) / 2.0
        val a0 = 1.0 + alpha
        val a1 = -2.0 * cosW
        val a2 = 1.0 - alpha
        return normalize(b0, b1, b2, a0, a1, a2)
    }

    private fun normalize(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double): BiquadCoeff {
        return BiquadCoeff(
            b0 = (b0 / a0).toFloat(),
            b1 = (b1 / a0).toFloat(),
            b2 = (b2 / a0).toFloat(),
            a1 = (a1 / a0).toFloat(),
            a2 = (a2 / a0).toFloat()
        )
    }
}
