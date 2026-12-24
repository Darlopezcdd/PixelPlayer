package com.theveloper.pixelplay.data.service.player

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
import kotlin.math.tanh

data class DspEqConfig(
    val enabled: Boolean = false,
    val bandGainsDb: FloatArray = FloatArray(DspEqualizerAudioProcessor.BAND_FREQUENCIES_HZ.size),
    val preampDb: Float = 0f,
    val limiterEnabled: Boolean = true,
    val bitPerfectBypass: Boolean = false
) {
    fun isEffectivelyActive(): Boolean = enabled && !bitPerfectBypass

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DspEqConfig) return false
        return enabled == other.enabled &&
            bandGainsDb.contentEquals(other.bandGainsDb) &&
            preampDb == other.preampDb &&
            limiterEnabled == other.limiterEnabled &&
            bitPerfectBypass == other.bitPerfectBypass
    }

    override fun hashCode(): Int {
        var result = enabled.hashCode()
        result = 31 * result + bandGainsDb.contentHashCode()
        result = 31 * result + preampDb.hashCode()
        result = 31 * result + limiterEnabled.hashCode()
        result = 31 * result + bitPerfectBypass.hashCode()
        return result
    }
}

/**
 * 10-band floating-point software DSP Equalizer + Preamp + Soft-Knee Limiter for Media3.
 *
 * Processes 16-bit and 32-bit float PCM directly in ExoPlayer's AudioProcessor chain so Bluetooth,
 * wired headphones, and speakers receive clean, distortion-free 10-band EQ independent of OEM
 * Android AudioFX bugs.
 */
@UnstableApi
class DspEqualizerAudioProcessor(
    initialConfig: DspEqConfig = DspEqConfig()
) : AudioProcessor {

    companion object {
        val BAND_FREQUENCIES_HZ = floatArrayOf(
            31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f
        )
        private const val PEAKING_Q = 1.414f
        private const val LIMITER_CEILING = 0.966f // ~ -0.3 dBFS
        private const val LIMITER_THRESHOLD = 0.82f
        private val NATIVE_ORDER: ByteOrder = ByteOrder.nativeOrder()
    }

    private class BiquadCoeff(
        val b0: Float,
        val b1: Float,
        val b2: Float,
        val a1: Float,
        val a2: Float,
        val isBypass: Boolean
    )

    private class FilterBank(
        val config: DspEqConfig,
        val preampLinear: Float,
        val coeffs: Array<BiquadCoeff>,
        val sampleRate: Int
    )

    @Volatile
    private var desiredConfig: DspEqConfig = initialConfig

    @Volatile
    private var activeBank: FilterBank? = null

    private var format: AudioFormat = AudioFormat.NOT_SET
    private var outputBuffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var inputEnded = false

    // Direct Form II Transposed state per [channel][band]
    private var z1: Array<FloatArray> = emptyArray()
    private var z2: Array<FloatArray> = emptyArray()

    fun updateConfig(config: DspEqConfig) {
        desiredConfig = config.copy(
            bandGainsDb = FloatArray(BAND_FREQUENCIES_HZ.size) { idx ->
                config.bandGainsDb.getOrElse(idx) { 0f }.coerceIn(-15f, 15f)
            },
            preampDb = config.preampDb.coerceIn(-12f, 12f)
        )
        val sr = format.sampleRate
        if (sr > 0) {
            activeBank = buildBank(desiredConfig, sr)
        }
    }

    override fun configure(inputAudioFormat: AudioFormat): AudioFormat {
        val supported = (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) &&
            inputAudioFormat.channelCount > 0 &&
            inputAudioFormat.sampleRate > 0

        if (!supported) {
            format = AudioFormat.NOT_SET
            activeBank = null
            return AudioFormat.NOT_SET
        }

        format = inputAudioFormat
        z1 = Array(inputAudioFormat.channelCount) { FloatArray(BAND_FREQUENCIES_HZ.size) }
        z2 = Array(inputAudioFormat.channelCount) { FloatArray(BAND_FREQUENCIES_HZ.size) }
        activeBank = buildBank(desiredConfig, inputAudioFormat.sampleRate)
        return inputAudioFormat
    }

    override fun isActive(): Boolean {
        return format != AudioFormat.NOT_SET && desiredConfig.isEffectivelyActive()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val currentFormat = format
        val bank = activeBank ?: buildBank(desiredConfig, currentFormat.sampleRate).also { activeBank = it }

        if (!bank.config.isEffectivelyActive()) {
            // Transparent copy if active state flipped mid-buffer
            val out = ensureOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }

        val out = ensureOutputBuffer(remaining)
        val channels = currentFormat.channelCount
        val coeffs = bank.coeffs
        val preamp = bank.preampLinear
        val useLimiter = bank.config.limiterEnabled

        if (currentFormat.encoding == C.ENCODING_PCM_FLOAT) {
            val inBuf = inputBuffer.order(NATIVE_ORDER)
            val frames = remaining / (channels * Float.SIZE_BYTES)
            for (frame in 0 until frames) {
                for (ch in 0 until channels) {
                    val processed = processSample(inBuf.float, ch, preamp, coeffs, useLimiter)
                    out.putFloat(processed)
                }
            }
        } else {
            val inBuf = inputBuffer.order(NATIVE_ORDER)
            val frames = remaining / (channels * Short.SIZE_BYTES)
            for (frame in 0 until frames) {
                for (ch in 0 until channels) {
                    val normalized = inBuf.short / 32768f
                    val processed = processSample(normalized, ch, preamp, coeffs, useLimiter)
                    val pcm16 = (processed * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    out.putShort(pcm16)
                }
            }
        }

        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    private fun processSample(
        input: Float,
        channel: Int,
        preamp: Float,
        coeffs: Array<BiquadCoeff>,
        useLimiter: Boolean
    ): Float {
        var x = input * preamp
        val chZ1 = z1[channel]
        val chZ2 = z2[channel]

        for (b in coeffs.indices) {
            val c = coeffs[b]
            if (c.isBypass) continue
            val y = c.b0 * x + chZ1[b]
            chZ1[b] = c.b1 * x - c.a1 * y + chZ2[b]
            chZ2[b] = c.b2 * x - c.a2 * y
            x = y
        }

        if (useLimiter) {
            x = applySoftLimiter(x)
        }
        return x
    }

    private fun applySoftLimiter(sample: Float): Float {
        val absVal = abs(sample)
        if (absVal <= LIMITER_THRESHOLD) return sample
        val headroom = LIMITER_CEILING - LIMITER_THRESHOLD
        val excess = (absVal - LIMITER_THRESHOLD) / headroom
        val limited = LIMITER_THRESHOLD + headroom * tanh(excess.toDouble()).toFloat()
        return if (sample >= 0f) limited else -limited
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
        for (ch in z1.indices) {
            z1[ch].fill(0f)
            z2[ch].fill(0f)
        }
    }

    override fun reset() {
        flush()
        format = AudioFormat.NOT_SET
        activeBank = null
        z1 = emptyArray()
        z2 = emptyArray()
    }

    private fun ensureOutputBuffer(sizeBytes: Int): ByteBuffer {
        if (outputBuffer.capacity() < sizeBytes) {
            outputBuffer = ByteBuffer.allocateDirect(sizeBytes).order(NATIVE_ORDER)
        } else {
            outputBuffer.clear()
        }
        return outputBuffer
    }

    private fun buildBank(config: DspEqConfig, sampleRate: Int): FilterBank {
        val preampLinear = 10.0.pow(config.preampDb / 20.0).toFloat()
        val nyquist = sampleRate * 0.48f
        val coeffs = Array(BAND_FREQUENCIES_HZ.size) { idx ->
            val gainDb = config.bandGainsDb.getOrElse(idx) { 0f }
            val freq = BAND_FREQUENCIES_HZ[idx]
            if (abs(gainDb) < 0.05f || freq >= nyquist) {
                BiquadCoeff(1f, 0f, 0f, 0f, 0f, isBypass = true)
            } else {
                computePeakingBiquad(freq.toDouble(), sampleRate.toDouble(), gainDb.toDouble(), PEAKING_Q.toDouble())
            }
        }
        return FilterBank(config, preampLinear, coeffs, sampleRate)
    }

    private fun computePeakingBiquad(
        freqHz: Double,
        sampleRateHz: Double,
        gainDb: Double,
        q: Double
    ): BiquadCoeff {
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

        return BiquadCoeff(
            b0 = (b0 / a0).toFloat(),
            b1 = (b1 / a0).toFloat(),
            b2 = (b2 / a0).toFloat(),
            a1 = (a1 / a0).toFloat(),
            a2 = (a2 / a0).toFloat(),
            isBypass = false
        )
    }
}
