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

/**
 * Per-deck DJ mixer low-shelf bass filter for real-time Bass Swap transitions.
 *
 * When [bassGainDb] is 0 dB, the processor is completely inactive (zero CPU overhead).
 * During a DJ Bass Swap, the outgoing deck cuts low frequencies (-20 dB below 190 Hz)
 * while the incoming deck brings its bass smoothly from -20 dB up to 0 dB.
 */
@UnstableApi
class DjDeckFilterAudioProcessor : AudioProcessor {

    companion object {
        private const val BASS_SHELF_HZ = 190.0
        private const val SHELF_SLOPE = 0.85
        private val NATIVE_ORDER: ByteOrder = ByteOrder.nativeOrder()
    }

    private data class ShelfCoeff(
        val b0: Float,
        val b1: Float,
        val b2: Float,
        val a1: Float,
        val a2: Float
    )

    @Volatile
    private var bassGainDb: Float = 0f

    @Volatile
    private var coeff: ShelfCoeff? = null

    private var format: AudioFormat = AudioFormat.NOT_SET
    private var outputBuffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var inputEnded = false

    private var z1: FloatArray = FloatArray(0)
    private var z2: FloatArray = FloatArray(0)

    fun setBassGainDb(gainDb: Float) {
        val clamped = gainDb.coerceIn(-24f, 0f)
        bassGainDb = clamped
        val sr = format.sampleRate
        coeff = if (sr > 0 && abs(clamped) >= 0.1f) {
            computeLowShelf(BASS_SHELF_HZ, sr.toDouble(), clamped.toDouble())
        } else {
            null
        }
    }

    fun resetFlat() {
        setBassGainDb(0f)
    }

    override fun configure(inputAudioFormat: AudioFormat): AudioFormat {
        val supported = (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) &&
            inputAudioFormat.channelCount > 0 &&
            inputAudioFormat.sampleRate > 0

        if (!supported) {
            format = AudioFormat.NOT_SET
            coeff = null
            return AudioFormat.NOT_SET
        }

        format = inputAudioFormat
        z1 = FloatArray(inputAudioFormat.channelCount)
        z2 = FloatArray(inputAudioFormat.channelCount)
        setBassGainDb(bassGainDb)
        return inputAudioFormat
    }

    override fun isActive(): Boolean = format != AudioFormat.NOT_SET && abs(bassGainDb) >= 0.1f

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val c = coeff
        if (c == null) {
            val out = ensureOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }

        val out = ensureOutputBuffer(remaining)
        val channels = format.channelCount
        val inBuf = inputBuffer.order(NATIVE_ORDER)

        if (format.encoding == C.ENCODING_PCM_FLOAT) {
            val frames = remaining / (channels * Float.SIZE_BYTES)
            for (f in 0 until frames) {
                for (ch in 0 until channels) {
                    val x = inBuf.float
                    val y = c.b0 * x + z1[ch]
                    z1[ch] = c.b1 * x - c.a1 * y + z2[ch]
                    z2[ch] = c.b2 * x - c.a2 * y
                    out.putFloat(y.coerceIn(-1f, 1f))
                }
            }
        } else {
            val frames = remaining / (channels * Short.SIZE_BYTES)
            for (f in 0 until frames) {
                for (ch in 0 until channels) {
                    val x = inBuf.short / 32768f
                    val y = c.b0 * x + z1[ch]
                    z1[ch] = c.b1 * x - c.a1 * y + z2[ch]
                    z2[ch] = c.b2 * x - c.a2 * y
                    val pcm = (y * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    out.putShort(pcm)
                }
            }
        }

        inputBuffer.position(inputBuffer.limit())
        out.flip()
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
        z1.fill(0f)
        z2.fill(0f)
    }

    override fun reset() {
        flush()
        format = AudioFormat.NOT_SET
        coeff = null
        z1 = FloatArray(0)
        z2 = FloatArray(0)
    }

    private fun ensureOutputBuffer(sizeBytes: Int): ByteBuffer {
        if (outputBuffer.capacity() < sizeBytes) {
            outputBuffer = ByteBuffer.allocateDirect(sizeBytes).order(NATIVE_ORDER)
        } else {
            outputBuffer.clear()
        }
        return outputBuffer
    }

    private fun computeLowShelf(freqHz: Double, sampleRateHz: Double, gainDb: Double): ShelfCoeff {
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

        return ShelfCoeff(
            b0 = (b0 / a0).toFloat(),
            b1 = (b1 / a0).toFloat(),
            b2 = (b2 / a0).toFloat(),
            a1 = (a1 / a0).toFloat(),
            a2 = (a2 / a0).toFloat()
        )
    }
}
