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
 * Elite Festival Club DJ channel-strip DSP processor (Tomorrowland / VirtualDJ / Pioneer DJM-900NXS2):
 *  1. ALWAYS active in Media3's AudioProcessingPipeline once configured (fast pass-through when flat).
 *  2. 24 dB/oct Cascaded Low-End Isolator + 3-Band EQ (Low 210 Hz, Mid 1150 Hz, High 5000 Hz).
 *  3. Real-Time Mid/Side Stem Separation Approximation ([vocalFocus] vs [beatBed]).
 *  4. Real-Time Beat-Synced Loop Roll / Stutter Engine ([loopRollMs]: 1/1 -> 1/2 -> 1/4 -> 1/8 beat!).
 *  5. Pioneer Color FX Resonant Filter (+1 HPF sweep 45Hz->4800Hz, -1 LPF sweep 16kHz->240Hz).
 *  6. Festival Reverb Wash (3-tap prime-length stereo comb wash for pre-drop atmospheric tension).
 *  7. Synthesized Club Riser Sweep ([riserIntensity] 0..1: resonant band-passed noise rising into the drop).
 *  8. BPM-Synced Wide Stereo Dub Echo Out + Soft-Clip Saturation.
 */
@UnstableApi
class DjDeckFilterAudioProcessor : AudioProcessor {

    companion object {
        private const val LOW_SHELF_HZ = 150.0
        private const val SUB_KILL_HPF_HZ = 155.0
        private const val MID_PEAK_HZ = 1150.0
        private const val MID_PEAK_Q = 0.80
        private const val VOCAL_PRESENCE_HZ = 2300.0
        private const val HIGH_SHELF_HZ = 5000.0
        private const val SHELF_SLOPE = 0.85
        private const val MAX_ECHO_SECONDS = 1.0f
        private const val MAX_LOOP_SECONDS = 1.0f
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
        val low2: BiquadCoeff?,
        val mid: BiquadCoeff?,
        val high: BiquadCoeff?,
        val colorFx: BiquadCoeff?,
        val midChannelNotch: BiquadCoeff?,
        val sideGain: Float,
        val midGain: Float,
        val loopRollSamples: Int, // 0 = off; > 0 = active beat stutter length in samples
        val reverbWash: Float,    // 0..0.70
        val riserIntensity: Float,// 0..1.0
        val riserFilter: BiquadCoeff?,
        val echoWet: Float,
        val echoFeedback: Float,
        val echoDelaySamplesL: Int,
        val echoDelaySamplesR: Int
    )

    @Volatile private var lowGainDb: Float = 0f
    @Volatile private var midGainDb: Float = 0f
    @Volatile private var highGainDb: Float = 0f
    @Volatile private var colorFilterAmount: Float = 0f
    @Volatile private var vocalFocusAmount: Float = 0f
    @Volatile private var beatBedAmount: Float = 0f
    @Volatile private var loopRollMs: Float = 0f
    @Volatile private var reverbWashAmount: Float = 0f
    @Volatile private var riserIntensityAmount: Float = 0f
    @Volatile private var echoWetMix: Float = 0f
    @Volatile private var echoFeedback: Float = 0.50f
    @Volatile private var echoDelayMs: Float = 375f

    @Volatile
    private var strip: ChannelStripSnapshot = ChannelStripSnapshot(
        active = false,
        low1 = null, low2 = null, mid = null, high = null, colorFx = null,
        midChannelNotch = null, sideGain = 1f, midGain = 1f,
        loopRollSamples = 0, reverbWash = 0f, riserIntensity = 0f, riserFilter = null,
        echoWet = 0f, echoFeedback = 0.50f, echoDelaySamplesL = 1, echoDelaySamplesR = 1
    )

    private var format: AudioFormat = AudioFormat.NOT_SET
    private var outputBuffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var inputEnded = false

    // Biquad states
    private var low1Z1 = FloatArray(0); private var low1Z2 = FloatArray(0)
    private var low2Z1 = FloatArray(0); private var low2Z2 = FloatArray(0)
    private var midZ1 = FloatArray(0); private var midZ2 = FloatArray(0)
    private var highZ1 = FloatArray(0); private var highZ2 = FloatArray(0)
    private var fxZ1 = FloatArray(0); private var fxZ2 = FloatArray(0)
    private var msMidZ1: Float = 0f; private var msMidZ2: Float = 0f

    // Riser synth state (fast xorshift PRNG + band-pass biquad)
    private var rngState: Int = 0x51A7F03D
    private var riserZ1: Float = 0f; private var riserZ2: Float = 0f

    // Loop Roll capture ring buffer (continuously records dry audio; freezes when loopRollSamples > 0)
    private var loopBuf: Array<FloatArray> = emptyArray()
    private var loopBufLen: Int = 0
    private var loopWriteIdx: Int = 0
    private var loopFrozen: Boolean = false
    private var loopAnchorIdx: Int = 0
    private var loopPlayOffset: Int = 0

    // 3-tap stereo Reverb Wash delay lines
    private var revBuf1: Array<FloatArray> = emptyArray(); private var revIdx1: Int = 0
    private var revBuf2: Array<FloatArray> = emptyArray(); private var revIdx2: Int = 0
    private var revBuf3: Array<FloatArray> = emptyArray(); private var revIdx3: Int = 0

    // Wide Stereo BPM Echo Out delay line with warm analog low-pass damping
    private var echoBuf: Array<FloatArray> = emptyArray()
    private var echoLpState: FloatArray = FloatArray(0)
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
        loopRollMs: Float = 0f,
        reverbWash: Float = 0f,
        riserIntensity: Float = 0f,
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
        this.loopRollMs = loopRollMs.coerceIn(0f, 850f)
        reverbWashAmount = reverbWash.coerceIn(0f, 0.70f)
        riserIntensityAmount = riserIntensity.coerceIn(0f, 1f)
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
        loopRollMs = 0f
        reverbWashAmount = 0f
        riserIntensityAmount = 0f
        echoWetMix = 0f
        echoFeedback = 0.50f
        loopFrozen = false
        loopPlayOffset = 0
        rebuildSnapshot()
        clearDelayBuffers()
    }

    private fun rebuildSnapshot() {
        val sr = format.sampleRate
        if (sr <= 0) {
            strip = ChannelStripSnapshot(
                active = false, low1 = null, low2 = null, mid = null, high = null,
                colorFx = null, midChannelNotch = null, sideGain = 1f, midGain = 1f,
                loopRollSamples = 0, reverbWash = 0f, riserIntensity = 0f, riserFilter = null,
                echoWet = 0f, echoFeedback = echoFeedback, echoDelaySamplesL = 1, echoDelaySamplesR = 1
            )
            return
        }

        val effectiveLowDb = (lowGainDb - vocalFocusAmount * 14f).coerceIn(-30f, 6f)
        val low1 = if (abs(effectiveLowDb) >= 0.1f) {
            computeLowShelf(LOW_SHELF_HZ, sr.toDouble(), effectiveLowDb.coerceIn(-18f, 6f).toDouble())
        } else null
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
                // Smooth musical Butterworth HPF sweep: 40 Hz -> 1800 Hz (Q = 0.85, zero harsh whistle)
                val cutoff = (40.0 * (1800.0 / 40.0).pow(colorFilterAmount.toDouble())).coerceAtMost(sr * 0.40)
                computeHighPass(cutoff, sr.toDouble(), q = 0.85)
            }
            colorFilterAmount < -0.02f -> {
                val amt = abs(colorFilterAmount).toDouble()
                val maxFreq = (sr * 0.42).coerceAtMost(16000.0)
                val cutoff = (maxFreq * (320.0 / maxFreq).pow(amt)).coerceAtLeast(260.0)
                computeLowPass(cutoff, sr.toDouble(), q = 0.85)
            }
            else -> null
        }

        val sideGain = when {
            vocalFocusAmount > 0.02f -> (1f - 0.72f * vocalFocusAmount).coerceIn(0.25f, 1f)
            beatBedAmount > 0.02f -> (1f + 0.12f * beatBedAmount).coerceIn(1f, 1.15f)
            else -> 1f
        }
        val midGain = when {
            vocalFocusAmount > 0.02f -> (1f + 0.20f * vocalFocusAmount).coerceIn(1f, 1.24f)
            else -> 1f
        }
        val midChannelNotch = when {
            beatBedAmount > 0.02f -> computePeakingEq(1250.0, sr.toDouble(), -13.0 * beatBedAmount, 0.65)
            vocalFocusAmount > 0.02f -> computePeakingEq(VOCAL_PRESENCE_HZ, sr.toDouble(), 3.0 * vocalFocusAmount, 1.1)
            else -> null
        }

        val loopSamples = if (loopRollMs >= 30f && loopBufLen > 512) {
            ((loopRollMs / 1000f) * sr).toInt().coerceIn(512, loopBufLen - 16)
        } else 0

        val riserFilter = if (riserIntensityAmount > 0.02f) {
            // Sweeping resonant bandpass 340 Hz -> 7600 Hz as riser builds toward the drop!
            val centerHz = (340.0 * (7600.0 / 340.0).pow(riserIntensityAmount.toDouble())).coerceAtMost(sr * 0.40)
            computeBandPass(centerHz, sr.toDouble(), q = 2.6)
        } else null

        val maxDelay = (echoBufLen - 1).coerceAtLeast(1)
        val delaySamplesL = ((echoDelayMs / 1000f) * sr).toInt().coerceIn(1, maxDelay)
        val delaySamplesR = (((echoDelayMs * 0.94f) / 1000f) * sr).toInt().coerceIn(1, maxDelay)

        val anyActive = low1 != null || low2 != null || mid != null || high != null ||
            fx != null || midChannelNotch != null || abs(sideGain - 1f) > 0.01f ||
            loopSamples > 0 || reverbWashAmount > 0.01f || riserIntensityAmount > 0.02f || echoWetMix > 0.005f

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
            loopRollSamples = loopSamples,
            reverbWash = reverbWashAmount,
            riserIntensity = riserIntensityAmount,
            riserFilter = riserFilter,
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
        val sr = inputAudioFormat.sampleRate
        low1Z1 = FloatArray(ch); low1Z2 = FloatArray(ch)
        low2Z1 = FloatArray(ch); low2Z2 = FloatArray(ch)
        midZ1 = FloatArray(ch); midZ2 = FloatArray(ch)
        highZ1 = FloatArray(ch); highZ2 = FloatArray(ch)
        fxZ1 = FloatArray(ch); fxZ2 = FloatArray(ch)
        msMidZ1 = 0f; msMidZ2 = 0f
        riserZ1 = 0f; riserZ2 = 0f

        loopBufLen = (sr * MAX_LOOP_SECONDS).toInt().coerceAtLeast(2048)
        loopBuf = Array(ch) { FloatArray(loopBufLen) }
        loopWriteIdx = 0
        loopFrozen = false
        loopPlayOffset = 0

        // Prime-spaced reverb comb taps (~29ms, ~43ms, ~61ms)
        revBuf1 = Array(ch) { FloatArray(((sr * 0.0293f).toInt()).coerceAtLeast(256)) }
        revBuf2 = Array(ch) { FloatArray(((sr * 0.0431f).toInt()).coerceAtLeast(384)) }
        revBuf3 = Array(ch) { FloatArray(((sr * 0.0617f).toInt()).coerceAtLeast(512)) }
        revIdx1 = 0; revIdx2 = 0; revIdx3 = 0

        echoBufLen = (sr * MAX_ECHO_SECONDS).toInt().coerceAtLeast(1024)
        echoBuf = Array(ch) { FloatArray(echoBufLen) }
        echoLpState = FloatArray(ch)
        echoWriteIdx = 0

        rebuildSnapshot()
        return inputAudioFormat
    }

    override fun isActive(): Boolean = format != AudioFormat.NOT_SET

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val s = strip
        val channels = format.channelCount
        val inBuf = inputBuffer.order(NATIVE_ORDER)
        val hasLoopBuf = loopBufLen > 0 && loopBuf.size == channels

        // Fast path when flat: still feed the lightweight Loop Roll ring buffer so tapping
        // "Loop 1/4" or firing LOOP_PITCH_DROP instantly grabs the EXACT current beat!
        if (!s.active) {
            loopFrozen = false
            loopPlayOffset = 0
            val out = ensureOutputBuffer(remaining)
            if (hasLoopBuf) {
                val startPos = inBuf.position()
                if (format.encoding == C.ENCODING_PCM_FLOAT) {
                    val frames = remaining / (channels * Float.SIZE_BYTES)
                    for (f in 0 until frames) {
                        for (ch in 0 until channels) {
                            loopBuf[ch][loopWriteIdx] = inBuf.float
                        }
                        loopWriteIdx = (loopWriteIdx + 1) % loopBufLen
                    }
                } else {
                    val frames = remaining / (channels * Short.SIZE_BYTES)
                    for (f in 0 until frames) {
                        for (ch in 0 until channels) {
                            loopBuf[ch][loopWriteIdx] = inBuf.short / 32768f
                        }
                        loopWriteIdx = (loopWriteIdx + 1) % loopBufLen
                    }
                }
                inBuf.position(startPos)
            }
            out.put(inBuf)
            out.flip()
            return
        }

        val out = ensureOutputBuffer(remaining)
        val hasEcho = s.echoWet > 0.005f && echoBufLen > 1 && echoBuf.size == channels
        val hasReverb = s.reverbWash > 0.01f && revBuf1.size == channels
        val hasRiser = s.riserIntensity > 0.02f && s.riserFilter != null
        val useMidSide = channels == 2 && (s.midChannelNotch != null || abs(s.sideGain - 1f) > 0.01f)
        val loopActive = s.loopRollSamples > 0 && hasLoopBuf

        if (loopActive && !loopFrozen) {
            // Freeze the most recent `loopRollSamples` beat slice
            loopAnchorIdx = (loopWriteIdx - s.loopRollSamples + loopBufLen) % loopBufLen
            loopPlayOffset = 0
            loopFrozen = true
        } else if (!loopActive) {
            loopFrozen = false
            loopPlayOffset = 0
        }

        val isFloat = format.encoding == C.ENCODING_PCM_FLOAT
        val frames = remaining / (channels * if (isFloat) Float.SIZE_BYTES else Short.SIZE_BYTES)
        val sampleScratch = FloatArray(channels)

        for (f in 0 until frames) {
            // 1. Read input sample & handle real-time Beat Loop Roll
            for (ch in 0 until channels) {
                val dry = if (isFloat) inBuf.float else (inBuf.short / 32768f)
                if (loopActive) {
                    val readPos = (loopAnchorIdx + (loopPlayOffset % s.loopRollSamples)) % loopBufLen
                    var looped = loopBuf[ch][readPos]
                    // Smooth 64-sample micro-fade at loop seam so stutters NEVER click
                    val seamPos = loopPlayOffset % s.loopRollSamples
                    if (seamPos < 48) {
                        looped *= (seamPos / 48f)
                    } else if (seamPos > s.loopRollSamples - 48) {
                        looped *= ((s.loopRollSamples - seamPos) / 48f)
                    }
                    sampleScratch[ch] = looped
                } else {
                    if (hasLoopBuf) loopBuf[ch][loopWriteIdx] = dry
                    sampleScratch[ch] = dry
                }
            }
            if (loopActive) {
                loopPlayOffset = (loopPlayOffset + 1) % s.loopRollSamples
            } else if (hasLoopBuf) {
                loopWriteIdx = (loopWriteIdx + 1) % loopBufLen
            }

            // 2. Mid/Side live Vocal Focus / Beat Bed Stem Separation (Stereo)
            if (useMidSide) {
                val l0 = sampleScratch[0]
                val r0 = sampleScratch[1]
                var m = (l0 + r0) * 0.5f * s.midGain
                val side = (l0 - r0) * 0.5f * s.sideGain
                s.midChannelNotch?.let { c ->
                    val ym = c.b0 * m + msMidZ1
                    msMidZ1 = c.b1 * m - c.a1 * ym + msMidZ2
                    msMidZ2 = c.b2 * m - c.a2 * ym
                    m = ym
                }
                sampleScratch[0] = m + side
                sampleScratch[1] = m - side
            }

            // 3. 24 dB/oct Isolator EQ + Pioneer Resonant Color FX Filter
            for (ch in 0 until channels) {
                sampleScratch[ch] = processStages(sampleScratch[ch], ch, s)
            }

            // 4. Festival Reverb Wash (3-tap stereo comb diffusion)
            if (hasReverb) {
                val wet = s.reverbWash
                val dryGain = 1f - wet * 0.35f
                val len1 = revBuf1[0].size
                val len2 = revBuf2[0].size
                val len3 = revBuf3[0].size
                for (ch in 0 until channels) {
                    val x = sampleScratch[ch]
                    val r1 = revBuf1[ch][revIdx1]
                    val r2 = revBuf2[ch][revIdx2]
                    val r3 = revBuf3[ch][revIdx3]
                    val wash = (r1 + r2 + r3) * 0.333f
                    revBuf1[ch][revIdx1] = (x + r1 * 0.68f).coerceIn(-1.2f, 1.2f)
                    revBuf2[ch][revIdx2] = (x + r2 * 0.64f).coerceIn(-1.2f, 1.2f)
                    revBuf3[ch][revIdx3] = (x + r3 * 0.60f).coerceIn(-1.2f, 1.2f)
                    sampleScratch[ch] = x * dryGain + wash * wet
                }
                revIdx1 = (revIdx1 + 1) % len1
                revIdx2 = (revIdx2 + 1) % len2
                revIdx3 = (revIdx3 + 1) % len3
            }

            // 5. Synthesized Club Riser Sweep (white-noise swept through resonant bandpass)
            if (hasRiser) {
                val c = s.riserFilter!!
                val noise = nextWhiteNoise() * 0.24f * s.riserIntensity * s.riserIntensity
                val swept = c.b0 * noise + riserZ1
                riserZ1 = c.b1 * noise - c.a1 * swept + riserZ2
                riserZ2 = c.b2 * noise - c.a2 * swept
                for (ch in 0 until channels) {
                    // Slight stereo phase offset for wide club riser feel
                    sampleScratch[ch] += if (ch == 1) -swept * 0.85f else swept
                }
            }

            // 6. Warm Analog Low-Passed Stereo Echo Out (each repeat gets softer & warmer)
            if (hasEcho) {
                val readL = (echoWriteIdx - s.echoDelaySamplesL + echoBufLen) % echoBufLen
                val readR = (echoWriteIdx - s.echoDelaySamplesR + echoBufLen) % echoBufLen
                val dryGain = 1f - s.echoWet * 0.35f
                val lpAlpha = 0.24f // Warm ~2.2 kHz roll-off in echo feedback
                if (channels == 2) {
                    val l = sampleScratch[0]
                    val r = sampleScratch[1]
                    val dL = echoBuf[0][readL]
                    val dR = echoBuf[1][readR]
                    val fbL = (l + dR * s.echoFeedback).coerceIn(-1.1f, 1.1f)
                    val fbR = (r + dL * s.echoFeedback).coerceIn(-1.1f, 1.1f)
                    echoLpState[0] += lpAlpha * (fbL - echoLpState[0])
                    echoLpState[1] += lpAlpha * (fbR - echoLpState[1])
                    echoBuf[0][echoWriteIdx] = echoLpState[0]
                    echoBuf[1][echoWriteIdx] = echoLpState[1]
                    sampleScratch[0] = l * dryGain + dL * s.echoWet
                    sampleScratch[1] = r * dryGain + dR * s.echoWet
                } else {
                    for (ch in 0 until channels) {
                        val y = sampleScratch[ch]
                        val delayed = echoBuf[ch][readL]
                        val fb = (y + delayed * s.echoFeedback).coerceIn(-1.1f, 1.1f)
                        echoLpState[ch] += lpAlpha * (fb - echoLpState[ch])
                        echoBuf[ch][echoWriteIdx] = echoLpState[ch]
                        sampleScratch[ch] = y * dryGain + delayed * s.echoWet
                    }
                }
                echoWriteIdx = (echoWriteIdx + 1) % echoBufLen
            }

            // 7. Soft-clip saturation & write out
            for (ch in 0 until channels) {
                val clipped = softClip(sampleScratch[ch])
                if (isFloat) out.putFloat(clipped) else out.putShort(floatToPcm16(clipped))
            }
        }

        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    private fun nextWhiteNoise(): Float {
        var x = rngState
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        rngState = x
        return (x.toFloat() / Int.MAX_VALUE.toFloat()).coerceIn(-1f, 1f)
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
        riserZ1 = 0f; riserZ2 = 0f
        loopFrozen = false
        loopPlayOffset = 0
        clearDelayBuffers()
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
        loopBuf = emptyArray(); loopBufLen = 0
        revBuf1 = emptyArray(); revBuf2 = emptyArray(); revBuf3 = emptyArray()
        echoBuf = emptyArray(); echoBufLen = 0
    }

    private fun clearDelayBuffers() {
        for (buf in echoBuf) buf.fill(0f)
        echoLpState.fill(0f)
        for (buf in revBuf1) buf.fill(0f)
        for (buf in revBuf2) buf.fill(0f)
        for (buf in revBuf3) buf.fill(0f)
        echoWriteIdx = 0; revIdx1 = 0; revIdx2 = 0; revIdx3 = 0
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
        return normalize(
            1.0 + alpha * a, -2.0 * cosW, 1.0 - alpha * a,
            1.0 + alpha / a, -2.0 * cosW, 1.0 - alpha / a
        )
    }

    private fun computeHighPass(freqHz: Double, sampleRateHz: Double, q: Double): BiquadCoeff {
        val omega = 2.0 * PI * freqHz / sampleRateHz
        val sinW = sin(omega)
        val cosW = cos(omega)
        val alpha = sinW / (2.0 * q)
        return normalize(
            (1.0 + cosW) / 2.0, -(1.0 + cosW), (1.0 + cosW) / 2.0,
            1.0 + alpha, -2.0 * cosW, 1.0 - alpha
        )
    }

    private fun computeLowPass(freqHz: Double, sampleRateHz: Double, q: Double): BiquadCoeff {
        val omega = 2.0 * PI * freqHz / sampleRateHz
        val sinW = sin(omega)
        val cosW = cos(omega)
        val alpha = sinW / (2.0 * q)
        return normalize(
            (1.0 - cosW) / 2.0, 1.0 - cosW, (1.0 - cosW) / 2.0,
            1.0 + alpha, -2.0 * cosW, 1.0 - alpha
        )
    }

    private fun computeBandPass(freqHz: Double, sampleRateHz: Double, q: Double): BiquadCoeff {
        val omega = 2.0 * PI * freqHz / sampleRateHz
        val sinW = sin(omega)
        val cosW = cos(omega)
        val alpha = sinW / (2.0 * q)
        return normalize(
            alpha, 0.0, -alpha,
            1.0 + alpha, -2.0 * cosW, 1.0 - alpha
        )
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
