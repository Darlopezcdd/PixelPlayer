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
 * Pro Club DJ channel-strip DSP processor (per deck — Pioneer DJM / VirtualDJ architecture):
 *  1. ALWAYS active in Media3's AudioProcessingPipeline once configured (fast pass-through when flat),
 *     so live EQ kills, Color FX sweeps, Mid/Side mashups, and Echo Out take effect IMMEDIATELY mid-track!
 *  2. 24 dB/oct Cascaded Low-End Isolator + 3-Band EQ (Low 210 Hz, Mid 1150 Hz, High 5000 Hz).
 *  3. Real-Time Mid/Side Stem Approximation:
 *       - [vocalFocus] (0..1): strips stereo Side instruments, cuts sub/kick, boosts center vocal presence.
 *       - [beatBedMode] (0..1): preserves 100% bass + 100% stereo Side groove while carving a Mid-only vocal pocket.
 *  4. Pioneer-style Color FX Resonant Filter (+1 = resonant HPF sweep 45Hz->4800Hz, -1 = LPF sweep 16kHz->240Hz).
 *  5. BPM-Synced Wide Stereo Dub Echo Out delay line.
 *  6. Smooth soft-clip saturation so stacked club decks never distort.
 */
@UnstableApi
class DjDeckFilterAudioProcessor : AudioProcessor {

    companion object {
        private const val LOW_SHELF_HZ = 210.0
        private const val SUB_KILL_HPF_HZ = 230.0
        private const val MID_PEAK_HZ = 1150.0
        private const val MID_PEAK_Q = 0.80
        private const val VOCAL_PRESENCE_HZ = 2300.0
        private const val HIGH_SHELF_HZ = 5000.0
        private const val SHELF_SLOPE = 0.88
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
        val active: Boolean,
        val low1: BiquadCoeff?,
        val low2: BiquadCoeff?, // Second stage for true 24 dB/oct club bass kill
        val mid: BiquadCoeff?,
        val high: BiquadCoeff?,
        val colorFx: BiquadCoeff?,
        val midChannelNotch: BiquadCoeff?, // Mid-only vocal pocket (beatBedMode) or presence boost (vocalFocus)
        val sideGain: Float,
        val midGain: Float,
        val echoWet: Float,
        val echoFeedback: Float,
        val echoDelaySamplesL: Int,
        val echoDelaySamplesR: Int
    )

    @Volatile private var lowGainDb: Float = 0f
    @Volatile private var midGainDb: Float = 0f
    @Volatile private var highGainDb: Float = 0f
    @Volatile private var colorFilterAmount: Float = 0f // -1f (LPF) .. 0f .. +1f (HPF)
    @Volatile private var vocalFocusAmount: Float = 0f // 0f .. 1f (Deck A vocal focus)
    @Volatile private var beatBedAmount: Float = 0f // 0f .. 1f (Deck B vocal-pocket beat bed)
    @Volatile private var echoWetMix: Float = 0f // 0f .. 0.80f
    @Volatile private var echoFeedback: Float = 0.50f // 0f .. 0.72f
    @Volatile private var echoDelayMs: Float = 375f

    @Volatile
    private var strip: ChannelStripSnapshot = ChannelStripSnapshot(
        active = false,
        low1 = null, low2 = null, mid = null, high = null, colorFx = null,
        midChannelNotch = null, sideGain = 1f, midGain = 1f,
        echoWet = 0f, echoFeedback = 0.50f, echoDelaySamplesL = 1, echoDelaySamplesR = 1
    )

    private var format: AudioFormat = AudioFormat.NOT_SET
    private var outputBuffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var inputEnded = false

    // Per-channel biquad states
    private var low1Z1 = FloatArray(0); private var low1Z2 = FloatArray(0)
    private var low2Z1 = FloatArray(0); private var low2Z2 = FloatArray(0)
    private var midZ1 = FloatArray(0); private var midZ2 = FloatArray(0)
    private var highZ1 = FloatArray(0); private var highZ2 = FloatArray(0)
    private var fxZ1 = FloatArray(0); private var fxZ2 = FloatArray(0)
    // Mid-only biquad state for stereo Mid/Side stem processing
    private var msMidZ1: Float = 0f; private var msMidZ2: Float = 0f

    // Per-channel circular delay buffers for BPM-synced Wide Stereo Echo Out
    private var echoBuf: Array<FloatArray> = emptyArray()
    private var echoWriteIdx: Int = 0
    private var echoBufLen: Int = 0

    fun setBassGainDb(gainDb: Float) {
        lowGainDb = gainDb.coerceIn(-30f, 6f)
        rebuildSnapshot()
    }

    fun setEqGainsDb(lowDb: Float, midDb: Float = 0f, highDb: Float = 0f) {
        lowGainDb = lowDb.coerceIn(-30f, 6f)
        midGainDb = midDb.coerceIn(-24f, 6f)
        highGainDb = highDb.coerceIn(-24f, 6f)
        rebuildSnapshot()
    }

    fun setColorFilter(amount: Float) {
        colorFilterAmount = amount.coerceIn(-1f, 1f)
        rebuildSnapshot()
    }

    fun setEchoOut(wetMix: Float, delayMs: Float = 375f, feedback: Float = 0.52f) {
        echoWetMix = wetMix.coerceIn(0f, 0.80f)
        echoDelayMs = delayMs.coerceIn(120f, 820f)
        echoFeedback = feedback.coerceIn(0f, 0.72f)
        rebuildSnapshot()
    }

    fun setMixerState(
        lowDb: Float = 0f,
        midDb: Float = 0f,
        highDb: Float = 0f,
        colorFilter: Float = 0f,
        vocalFocus: Float = 0f,
        beatBed: Float = 0f,
        echoWet: Float = 0f,
        echoDelayMs: Float = 375f,
        echoFeedback: Float = 0.52f
    ) {
        lowGainDb = lowDb.coerceIn(-30f, 6f)
        midGainDb = midDb.coerceIn(-24f, 6f)
        highGainDb = highDb.coerceIn(-24f, 6f)
        colorFilterAmount = colorFilter.coerceIn(-1f, 1f)
        vocalFocusAmount = vocalFocus.coerceIn(0f, 1f)
        beatBedAmount = beatBed.coerceIn(0f, 1f)
        echoWetMix = echoWet.coerceIn(0f, 0.80f)
        this.echoDelayMs = echoDelayMs.coerceIn(120f, 820f)
        this.echoFeedback = echoFeedback.coerceIn(0f, 0.72f)
        rebuildSnapshot()
    }

    fun resetFlat() {
        lowGainDb = 0f
        midGainDb = 0f
        highGainDb = 0f
        colorFilterAmount = 0f
        vocalFocusAmount = 0f
        beatBedAmount = 0f
        echoWetMix = 0f
        echoFeedback = 0.50f
        rebuildSnapshot()
        clearEchoBuffers()
    }

    private fun rebuildSnapshot() {
        val sr = format.sampleRate
        if (sr <= 0) {
            strip = ChannelStripSnapshot(
                active = false, low1 = null, low2 = null, mid = null, high = null,
                colorFx = null, midChannelNotch = null, sideGain = 1f, midGain = 1f,
                echoWet = 0f, echoFeedback = echoFeedback, echoDelaySamplesL = 1, echoDelaySamplesR = 1
            )
            return
        }

        val effectiveLowDb = (lowGainDb - vocalFocusAmount * 14f).coerceIn(-30f, 6f)
        val low1 = if (abs(effectiveLowDb) >= 0.1f) {
            computeLowShelf(LOW_SHELF_HZ, sr.toDouble(), effectiveLowDb.coerceIn(-18f, 6f).toDouble())
        } else null
        // Second cascaded stage when cutting bass heavily -> true 24 dB/oct club kill!
        val low2 = if (effectiveLowDb <= -14f) {
            val extraCut = ((effectiveLowDb + 14f) / -16f).coerceIn(0f, 1f)
            val cutoff = (90.0 + extraCut * (SUB_KILL_HPF_HZ - 90.0))
            computeHighPass(cutoff, sr.toDouble(), q = 0.78)
        } else null

        val mid = if (abs(midGainDb) >= 0.1f) {
            computePeakingEq(MID_PEAK_HZ, sr.toDouble(), midGainDb.toDouble(), MID_PEAK_Q)
        } else null
        val high = if (abs(highGainDb) >= 0.1f) {
            computeHighShelf(HIGH_SHELF_HZ, sr.toDouble(), highGainDb.toDouble())
        } else null

        val fx = when {
            colorFilterAmount > 0.02f -> {
                // Resonant Pioneer Color FX HPF sweep: 45 Hz -> 4800 Hz (Q = 1.9 for punchy sweep!)
                val cutoff = (45.0 * (4800.0 / 45.0).pow(colorFilterAmount.toDouble())).coerceAtMost(sr * 0.42)
                computeHighPass(cutoff, sr.toDouble(), q = 1.90)
            }
            colorFilterAmount < -0.02f -> {
                // Resonant LPF sweep: 16000 Hz -> 240 Hz
                val amt = abs(colorFilterAmount).toDouble()
                val maxFreq = (sr * 0.42).coerceAtMost(16000.0)
                val cutoff = (maxFreq * (240.0 / maxFreq).pow(amt)).coerceAtLeast(210.0)
                computeLowPass(cutoff, sr.toDouble(), q = 1.55)
            }
            else -> null
        }

        // Mid/Side live stem approximation:
        // - vocalFocus: attenuates Side (wide instruments) down to 0.28x and boosts center vocal clarity
        // - beatBed: keeps Side 1.12x wide + carves a -12 dB vocal notch in Mid channel ONLY
        val sideGain = when {
            vocalFocusAmount > 0.02f -> (1f - 0.72f * vocalFocusAmount).coerceIn(0.25f, 1f)
            beatBedAmount > 0.02f -> (1f + 0.12f * beatBedAmount).coerceIn(1f, 1.15f)
            else -> 1f
        }
        val midGain = when {
            vocalFocusAmount > 0.02f -> (1f + 0.18f * vocalFocusAmount).coerceIn(1f, 1.22f)
            else -> 1f
        }
        val midChannelNotch = when {
            beatBedAmount > 0.02f -> computePeakingEq(
                freqHz = 1250.0,
                sampleRateHz = sr.toDouble(),
                gainDb = (-12.5 * beatBedAmount),
                q = 0.65
            )
            vocalFocusAmount > 0.02f -> computePeakingEq(
                freqHz = VOCAL_PRESENCE_HZ,
                sampleRateHz = sr.toDouble(),
                gainDb = (2.8 * vocalFocusAmount),
                q = 1.1
            )
            else -> null
        }

        val maxDelay = (echoBufLen - 1).coerceAtLeast(1)
        val delaySamplesL = ((echoDelayMs / 1000f) * sr).toInt().coerceIn(1, maxDelay)
        // Slight stereo width offset on R channel for spacious club dub echo
        val delaySamplesR = (((echoDelayMs * 0.94f) / 1000f) * sr).toInt().coerceIn(1, maxDelay)

        val anyActive = low1 != null || low2 != null || mid != null || high != null ||
            fx != null || midChannelNotch != null || abs(sideGain - 1f) > 0.01f || echoWetMix > 0.005f

        strip = ChannelStripSnapshot(
            active = anyActive,
            low1 = low1,
            low2 = low2,
            mid = mid,
            high = high,
            colorFx = fx,
            midChannelNotch = midChannelNotch,
            sideGain = sideGain,
            midGain = midGain,
            echoWet = echoWetMix,
            echoFeedback = echoFeedback,
            echoDelaySamplesL = delaySamplesL,
            echoDelaySamplesR = delaySamplesR
        )
    }

    override fun configure(inputAudioFormat: AudioFormat): AudioFormat {
        val supported = (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) &&
            inputAudioFormat.channelCount > 0 &&
            inputAudioFormat.sampleRate > 0

        if (!supported) {
            format = AudioFormat.NOT_SET
            rebuildSnapshot()
            return AudioFormat.NOT_SET
        }

        format = inputAudioFormat
        val ch = inputAudioFormat.channelCount
        low1Z1 = FloatArray(ch); low1Z2 = FloatArray(ch)
        low2Z1 = FloatArray(ch); low2Z2 = FloatArray(ch)
        midZ1 = FloatArray(ch); midZ2 = FloatArray(ch)
        highZ1 = FloatArray(ch); highZ2 = FloatArray(ch)
        fxZ1 = FloatArray(ch); fxZ2 = FloatArray(ch)
        msMidZ1 = 0f; msMidZ2 = 0f

        echoBufLen = (inputAudioFormat.sampleRate * MAX_ECHO_SECONDS).toInt().coerceAtLeast(1024)
        echoBuf = Array(ch) { FloatArray(echoBufLen) }
        echoWriteIdx = 0

        rebuildSnapshot()
        return inputAudioFormat
    }

    /**
     * CRITICAL: Must remain true whenever configured so Media3's AudioProcessingPipeline
     * never excludes this processor when a track starts flat — enabling instant real-time
     * DJ transitions & live FX pads mid-track! (Zero-math pass-through when flat.)
     */
    override fun isActive(): Boolean = format != AudioFormat.NOT_SET

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val s = strip
        if (!s.active) {
            val out = ensureOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }

        val out = ensureOutputBuffer(remaining)
        val channels = format.channelCount
        val inBuf = inputBuffer.order(NATIVE_ORDER)
        val hasEcho = s.echoWet > 0.005f && echoBufLen > 1 && echoBuf.size == channels
        val useMidSide = channels == 2 && (s.midChannelNotch != null || abs(s.sideGain - 1f) > 0.01f)

        if (format.encoding == C.ENCODING_PCM_FLOAT) {
            val frames = remaining / (channels * Float.SIZE_BYTES)
            if (useMidSide) {
                for (f in 0 until frames) {
                    val l0 = inBuf.float
                    val r0 = inBuf.float
                    var m = (l0 + r0) * 0.5f * s.midGain
                    val side = (l0 - r0) * 0.5f * s.sideGain
                    s.midChannelNotch?.let { c ->
                        val ym = c.b0 * m + msMidZ1
                        msMidZ1 = c.b1 * m - c.a1 * ym + msMidZ2
                        msMidZ2 = c.b2 * m - c.a2 * ym
                        m = ym
                    }
                    var l = processStages(m + side, 0, s)
                    var r = processStages(m - side, 1, s)
                    if (hasEcho) {
                        val readL = (echoWriteIdx - s.echoDelaySamplesL + echoBufLen) % echoBufLen
                        val readR = (echoWriteIdx - s.echoDelaySamplesR + echoBufLen) % echoBufLen
                        val dL = echoBuf[0][readL]
                        val dR = echoBuf[1][readR]
                        val dry = 1f - s.echoWet * 0.42f
                        echoBuf[0][echoWriteIdx] = (l + dR * s.echoFeedback).coerceIn(-1.2f, 1.2f)
                        echoBuf[1][echoWriteIdx] = (r + dL * s.echoFeedback).coerceIn(-1.2f, 1.2f)
                        l = l * dry + dL * s.echoWet
                        r = r * dry + dR * s.echoWet
                        echoWriteIdx = (echoWriteIdx + 1) % echoBufLen
                    }
                    out.putFloat(softClip(l))
                    out.putFloat(softClip(r))
                }
            } else {
                for (f in 0 until frames) {
                    val readL = if (hasEcho) (echoWriteIdx - s.echoDelaySamplesL + echoBufLen) % echoBufLen else 0
                    val readR = if (hasEcho) (echoWriteIdx - s.echoDelaySamplesR + echoBufLen) % echoBufLen else 0
                    for (ch in 0 until channels) {
                        var y = processStages(inBuf.float, ch, s)
                        if (hasEcho) {
                            val delayed = echoBuf[ch][if (ch == 1) readR else readL]
                            val dry = 1f - s.echoWet * 0.42f
                            echoBuf[ch][echoWriteIdx] = (y + delayed * s.echoFeedback).coerceIn(-1.2f, 1.2f)
                            y = y * dry + delayed * s.echoWet
                        }
                        out.putFloat(softClip(y))
                    }
                    if (hasEcho) echoWriteIdx = (echoWriteIdx + 1) % echoBufLen
                }
            }
        } else {
            val frames = remaining / (channels * Short.SIZE_BYTES)
            if (useMidSide) {
                for (f in 0 until frames) {
                    val l0 = inBuf.short / 32768f
                    val r0 = inBuf.short / 32768f
                    var m = (l0 + r0) * 0.5f * s.midGain
                    val side = (l0 - r0) * 0.5f * s.sideGain
                    s.midChannelNotch?.let { c ->
                        val ym = c.b0 * m + msMidZ1
                        msMidZ1 = c.b1 * m - c.a1 * ym + msMidZ2
                        msMidZ2 = c.b2 * m - c.a2 * ym
                        m = ym
                    }
                    var l = processStages(m + side, 0, s)
                    var r = processStages(m - side, 1, s)
                    if (hasEcho) {
                        val readL = (echoWriteIdx - s.echoDelaySamplesL + echoBufLen) % echoBufLen
                        val readR = (echoWriteIdx - s.echoDelaySamplesR + echoBufLen) % echoBufLen
                        val dL = echoBuf[0][readL]
                        val dR = echoBuf[1][readR]
                        val dry = 1f - s.echoWet * 0.42f
                        echoBuf[0][echoWriteIdx] = (l + dR * s.echoFeedback).coerceIn(-1.2f, 1.2f)
                        echoBuf[1][echoWriteIdx] = (r + dL * s.echoFeedback).coerceIn(-1.2f, 1.2f)
                        l = l * dry + dL * s.echoWet
                        r = r * dry + dR * s.echoWet
                        echoWriteIdx = (echoWriteIdx + 1) % echoBufLen
                    }
                    out.putShort(floatToPcm16(softClip(l)))
                    out.putShort(floatToPcm16(softClip(r)))
                }
            } else {
                for (f in 0 until frames) {
                    val readL = if (hasEcho) (echoWriteIdx - s.echoDelaySamplesL + echoBufLen) % echoBufLen else 0
                    val readR = if (hasEcho) (echoWriteIdx - s.echoDelaySamplesR + echoBufLen) % echoBufLen else 0
                    for (ch in 0 until channels) {
                        var y = processStages(inBuf.short / 32768f, ch, s)
                        if (hasEcho) {
                            val delayed = echoBuf[ch][if (ch == 1) readR else readL]
                            val dry = 1f - s.echoWet * 0.42f
                            echoBuf[ch][echoWriteIdx] = (y + delayed * s.echoFeedback).coerceIn(-1.2f, 1.2f)
                            y = y * dry + delayed * s.echoWet
                        }
                        out.putShort(floatToPcm16(softClip(y)))
                    }
                    if (hasEcho) echoWriteIdx = (echoWriteIdx + 1) % echoBufLen
                }
            }
        }

        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    private fun processStages(sample: Float, ch: Int, s: ChannelStripSnapshot): Float {
        var x = sample
        s.low1?.let { c ->
            val y = c.b0 * x + low1Z1[ch]
            low1Z1[ch] = c.b1 * x - c.a1 * y + low1Z2[ch]
            low1Z2[ch] = c.b2 * x - c.a2 * y
            x = y
        }
        s.low2?.let { c ->
            val y = c.b0 * x + low2Z1[ch]
            low2Z1[ch] = c.b1 * x - c.a1 * y + low2Z2[ch]
            low2Z2[ch] = c.b2 * x - c.a2 * y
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
        if (x > -0.90f && x < 0.90f) return x
        return tanh(x.toDouble()).toFloat()
    }

    private fun floatToPcm16(x: Float): Short {
        return (x * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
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

    @Suppress("OVERRIDE_DEPRECATION")
    override fun flush() {
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        inputEnded = false
        low1Z1.fill(0f); low1Z2.fill(0f)
        low2Z1.fill(0f); low2Z2.fill(0f)
        midZ1.fill(0f); midZ2.fill(0f)
        highZ1.fill(0f); highZ2.fill(0f)
        fxZ1.fill(0f); fxZ2.fill(0f)
        msMidZ1 = 0f; msMidZ2 = 0f
        clearEchoBuffers()
    }

    override fun reset() {
        flush()
        format = AudioFormat.NOT_SET
        rebuildSnapshot()
        low1Z1 = FloatArray(0); low1Z2 = FloatArray(0)
        low2Z1 = FloatArray(0); low2Z2 = FloatArray(0)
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
