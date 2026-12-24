package com.theveloper.pixelplay.data.service.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

@OptIn(UnstableApi::class)
class DspEqualizerAudioProcessorTest {

    @Test
    fun `disabled or bitPerfectBypass processor is inactive`() {
        val dsp = DspEqualizerAudioProcessor()
        dsp.updateConfig(DspEqConfig(enabled = false))
        dsp.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        assertFalse(dsp.isActive())

        dsp.updateConfig(DspEqConfig(enabled = true, preampDb = 6f, bitPerfectBypass = true))
        dsp.configure(AudioFormat(96_000, 2, C.ENCODING_PCM_FLOAT))
        assertFalse(dsp.isActive())
    }

    @Test
    fun `soft limiter prevents clipping and NaN even with max preamp and bass boost`() {
        val dsp = DspEqualizerAudioProcessor()
        dsp.updateConfig(
            DspEqConfig(
                enabled = true,
                bandGainsDb = FloatArray(10) { if (it <= 2) 12f else 0f },
                preampDb = 12f,
                limiterEnabled = true
            )
        )
        val format = AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)
        dsp.configure(format)
        dsp.flush()
        assertTrue(dsp.isActive())

        val frameCount = 1024
        val input = ByteBuffer.allocateDirect(frameCount * 2 * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
        for (i in 0 until frameCount) {
            val sample = (0.85 * sin(2.0 * PI * 62.0 * i / 48_000.0)).toFloat()
            input.putFloat(sample)
            input.putFloat(sample)
        }
        input.flip()

        dsp.queueInput(input)
        val out = dsp.getOutput().order(ByteOrder.nativeOrder())
        assertEquals(frameCount * 2 * Float.SIZE_BYTES, out.remaining())

        var maxAbs = 0f
        while (out.hasRemaining()) {
            val s = out.float
            assertFalse(s.isNaN(), "DSP produced NaN")
            assertFalse(s.isInfinite(), "DSP produced Infinity")
            if (abs(s) > maxAbs) maxAbs = abs(s)
        }
        assertTrue(maxAbs <= 0.995f, "Limiter failed to cap peak: $maxAbs")
        assertTrue(maxAbs > 0.5f, "Output unexpectedly attenuated to silence: $maxAbs")
    }

    @Test
    fun `boosting 1kHz band increases RMS energy of a 1kHz sine wave`() {
        val sampleRate = 48_000
        val frameCount = 2048

        fun runRms(gain1kDb: Float): Double {
            val dsp = DspEqualizerAudioProcessor()
            val gains = FloatArray(10)
            gains[5] = gain1kDb // 1000 Hz band
            dsp.updateConfig(
                DspEqConfig(
                    enabled = true,
                    bandGainsDb = gains,
                    preampDb = 0f,
                    limiterEnabled = false
                )
            )
            dsp.configure(AudioFormat(sampleRate, 1, C.ENCODING_PCM_FLOAT))
            dsp.flush()

            val input = ByteBuffer.allocateDirect(frameCount * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
            for (i in 0 until frameCount) {
                val sample = (0.2 * sin(2.0 * PI * 1000.0 * i / sampleRate)).toFloat()
                input.putFloat(sample)
            }
            input.flip()
            dsp.queueInput(input)
            val out = dsp.getOutput().order(ByteOrder.nativeOrder())
            var sumSq = 0.0
            var count = 0
            while (out.hasRemaining()) {
                val s = out.float.toDouble()
                sumSq += s * s
                count++
            }
            return sqrt(sumSq / count.coerceAtLeast(1))
        }

        val flatRms = runRms(0f)
        val boostedRms = runRms(6f)
        assertTrue(boostedRms > flatRms * 1.5, "Expected +6dB 1kHz boost ($boostedRms) > 1.5x flat ($flatRms)")
    }
}
