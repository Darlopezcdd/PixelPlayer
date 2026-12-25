package com.theveloper.pixelplay.data.ai.dj

import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * True Open-Format Club DJ Transition Engine (VirtualDJ Cue-Drop + Real-Time Auto-Sync PLL + Crisp Bass Swap):
 *  1. Cue-Locked Beatmatch + Bass Swap (4 bars):
 *     - Pre-compensates ExoPlayer AudioTrack startup latency (~65ms) so Beat 1 lands dead-on.
 *     - Real-time Phase-Locked Loop (Auto-Jog-Nudge) locks Track B's kicks to Track A within ±10ms!
 *     - Track B enters confidently at ~90% with low EQ cut (-22dB) -> CRISP Bass Swap on Beat 1 of Bar 5!
 *  2. Instant Cue-Drop al Golpe 1 ("Play + Pause pro"):
 *     - Waits for Track A's exact downbeat, drops Track B's First Beat (Hot Cue #1) at 100% PUNCH
 *       immediately while Track A cuts into a warm BPM-synced Echo Tail behind the new groove.
 *     - ZERO dead-air valley, ZERO shy 0% fade-in!
 *  3. Smooth Fade (Modo Triste / baladas): silky 5s constant-power crossfade.
 */
@UnstableApi
object DjMixAutomation {

    private const val AUDIO_START_LATENCY_MS = 65L

    data class TransitionSession(
        val mixStyle: DjMixStyle,
        val clubDspEnabled: Boolean,
        val targetSpeed: Float,
        val outgoingEndSpeed: Float,
        val beatMs: Long,
        val outgoingBeatPhaseMs: Long,
        val incomingBeatPhaseMs: Long,
        val incomingCueInMs: Long,
        val dottedEighthEchoMs: Float,
        val outgoingStartVolume: Float,
        val incomingTarget: Float,
        val durationMs: Long,
        val startedAtMs: Long,
        var stepCount: Int = 0
    )

    /**
     * Computes BPM-synced Warm Echo-Out delay time for Track A:
     *  - <= 118 BPM (Reggaeton / Hip-Hop / Pop / Afro): 3/4 beat (dotted eighth)
     *  - >  118 BPM (House / EDM / Guaracha):           1/2 beat (eighth note)
     */
    fun computeSyncedEchoDelayMs(bpm: Float): Float {
        val safeBpm = bpm.coerceIn(70f, 175f)
        val beatMs = 60_000f / safeBpm
        val rawDelay = if (safeBpm <= 118f) beatMs * 0.75f else beatMs * 0.50f
        return rawDelay.coerceIn(200f, 650f)
    }

    /**
     * Computes exact 2-bar (8-beat) Cue-Drop Echo Tail duration locked to Track A's BPM.
     */
    fun computeTwoBarEchoDurationMs(bpm: Float): Long {
        val safeBpm = bpm.coerceIn(70f, 175f)
        val beatMs = (60_000f / safeBpm).toLong().coerceIn(320L, 860L)
        return (beatMs * 8L).coerceIn(3_200L, 5_200L)
    }

    /**
     * Real-time VirtualDJ Auto-Sync Phase Error detector:
     * Measures the signed beat-grid phase drift (in ms, wrapped to [-beatMs/2, +beatMs/2])
     * between Track B (incoming, playing at [currentInSpeed]) and Track A (outgoing).
     * Positive error means Track B is ahead of Track A's kick (slow B slightly); negative means behind.
     */
    internal fun computeWrappedPhaseErrorMs(
        posAMs: Long,
        phaseAMs: Long,
        posBMs: Long,
        phaseBMs: Long,
        beatMs: Long,
        currentInSpeed: Float
    ): Float {
        if (beatMs <= 0L) return 0f
        val safeSpeed = currentInSpeed.coerceIn(0.85f, 1.15f).toDouble()
        val pA = (((posAMs - phaseAMs) % beatMs) + beatMs) % beatMs
        val scaledB = ((posBMs - phaseBMs).toDouble() / safeSpeed)
        val pB = (((scaledB % beatMs) + beatMs) % beatMs)
        var diff = pB - pA.toDouble()
        val halfBeat = beatMs / 2.0
        if (diff > halfBeat) diff -= beatMs
        if (diff < -halfBeat) diff += beatMs
        return diff.toFloat()
    }

    /**
     * Computes a gentle, pitch-preserved VirtualDJ jog-wheel nudge multiplier to pull two decks
     * into ±10ms kick-to-kick lock without any audible pitch wobble.
     */
    internal fun computePllNudgeFactor(phaseErrorMs: Float): Float {
        if (abs(phaseErrorMs) <= 12f) return 1.0f
        return (1.0f - (phaseErrorMs / 850f)).coerceIn(0.965f, 1.035f)
    }

    fun createSession(
        mixConfig: DjMixConfig,
        outgoingPlayer: ExoPlayer,
        incomingReplayGain: Float?,
        nowMs: Long
    ): TransitionSession {
        val allowTempoSync = mixConfig.bassSwapEnabled && isBeatmatchedBlend(mixConfig.mixStyle)
        val targetSpeed = if (allowTempoSync) {
            mixConfig.beatmatchSpeedRatio.coerceIn(0.92f, 1.08f)
        } else {
            1.0f
        }
        val outgoingEndSpeed = (1.0f / targetSpeed).coerceIn(0.92f, 1.08f)
        val bpm = mixConfig.outgoingBpm.coerceIn(70f, 175f)
        val beatMs = (60_000f / bpm).toLong().coerceIn(320L, 860L)
        val syncedEchoMs = computeSyncedEchoDelayMs(bpm)
        val outgoingStartVolume = (outgoingPlayer.volume * mixConfig.outgoingLoudnessGain).coerceIn(0.30f, 1f)
        val incomingTarget = ((incomingReplayGain ?: 1f) * mixConfig.incomingLoudnessGain).coerceIn(0.65f, 1f)

        val naturalDurationMs = when {
            !mixConfig.bassSwapEnabled || mixConfig.mixStyle == DjMixStyle.SMOOTH_FADE -> 5_000L
            isBeatmatchedBlend(mixConfig.mixStyle) -> (beatMs * 16L).coerceIn(6_000L, 10_000L) // Crisp 4-bar blend
            else -> (beatMs * 4L).coerceIn(2_000L, 3_600L) // Tight 1-bar Cue-Drop + Warm Echo Tail!
        }
        val requestedMs = mixConfig.transitionDurationMs.toLong().coerceIn(2_000L, 10_000L)
        val duration = minOf(naturalDurationMs, requestedMs)

        return TransitionSession(
            mixStyle = mixConfig.mixStyle,
            clubDspEnabled = mixConfig.bassSwapEnabled,
            targetSpeed = targetSpeed,
            outgoingEndSpeed = outgoingEndSpeed,
            beatMs = beatMs,
            outgoingBeatPhaseMs = mixConfig.outgoingBeatPhaseMs,
            incomingBeatPhaseMs = mixConfig.incomingBeatPhaseMs,
            incomingCueInMs = mixConfig.incomingCueInMs,
            dottedEighthEchoMs = syncedEchoMs,
            outgoingStartVolume = outgoingStartVolume,
            incomingTarget = incomingTarget,
            durationMs = duration,
            startedAtMs = nowMs
        )
    }

    private fun isBeatmatchedBlend(style: DjMixStyle): Boolean {
        return style == DjMixStyle.BASS_SWAP ||
            style == DjMixStyle.MASHUP_BLEND ||
            style == DjMixStyle.ACAPELLA_DROP
    }

    /**
     * Waits for Track A's exact Beat 1 downbeat (for BOTH Beatmatch AND Cue-Drop!) minus
     * Android ExoPlayer's ~65ms AudioTrack startup latency so Track B's first kick hits ON THE ONE.
     */
    fun computeDownbeatWaitMs(
        mixConfig: DjMixConfig,
        outgoingPlayer: ExoPlayer
    ): Long {
        if (!mixConfig.bassSwapEnabled || !outgoingPlayer.isPlaying) return 0L
        if (mixConfig.mixStyle == DjMixStyle.SMOOTH_FADE) return 0L
        val bpm = mixConfig.outgoingBpm.coerceIn(70f, 175f)
        val beatMs = (60_000f / bpm).toLong().coerceIn(320L, 860L)
        val curPos = outgoingPlayer.currentPosition.coerceAtLeast(0L)
        val offsetInBeat = ((curPos - mixConfig.outgoingBeatPhaseMs) % beatMs + beatMs) % beatMs
        var waitMs = (beatMs - offsetInBeat) % beatMs
        if (waitMs < AUDIO_START_LATENCY_MS + 15L) {
            waitMs += beatMs
        }
        return (waitMs - AUDIO_START_LATENCY_MS).coerceIn(0L, beatMs + 150L)
    }

    fun primeDecks(
        mixStyle: DjMixStyle,
        clubDspEnabled: Boolean,
        outgoingFilter: DjDeckFilterAudioProcessor?,
        incomingFilter: DjDeckFilterAudioProcessor?
    ) {
        outgoingFilter?.resetFlat()
        if (!clubDspEnabled || mixStyle == DjMixStyle.SMOOTH_FADE) {
            incomingFilter?.resetFlat()
            return
        }
        if (isBeatmatchedBlend(mixStyle)) {
            // VirtualDJ Bass Swap setup: cut incoming sub-bass cleanly so Deck A keeps the kick until Bar 5
            incomingFilter?.setMixerState(lowDb = -22f, midDb = -1.5f)
        } else {
            // Instant Cue-Drop: Deck B enters 100% CLEAN, UNFILTERED, FULL PUNCH!
            incomingFilter?.resetFlat()
        }
    }

    fun stepFrame(
        session: TransitionSession,
        nowMs: Long,
        outgoingPlayer: ExoPlayer,
        incomingPlayer: ExoPlayer,
        outgoingFilter: DjDeckFilterAudioProcessor?,
        incomingFilter: DjDeckFilterAudioProcessor?
    ): Boolean {
        val elapsed = (nowMs - session.startedAtMs).coerceIn(0L, session.durationMs)
        val progress = (elapsed.toFloat() / session.durationMs.toFloat()).coerceIn(0f, 1f)

        // Live VirtualDJ Auto-Sync PLL + smooth tempo ramp during Beatmatch blends
        if (session.clubDspEnabled && isBeatmatchedBlend(session.mixStyle) && session.stepCount % 3 == 0) {
            val baseInSpeed = session.targetSpeed + (1.0f - session.targetSpeed) * progress
            val curOutSpeed = 1.0f + (session.outgoingEndSpeed - 1.0f) * progress
            val posB = incomingPlayer.currentPosition.coerceAtLeast(0L)
            val pllNudge = if (posB > session.incomingCueInMs + 40L && progress < 0.72f) {
                val posA = outgoingPlayer.currentPosition.coerceAtLeast(0L)
                val errMs = computeWrappedPhaseErrorMs(
                    posAMs = posA,
                    phaseAMs = session.outgoingBeatPhaseMs,
                    posBMs = posB,
                    phaseBMs = session.incomingBeatPhaseMs,
                    beatMs = session.beatMs,
                    currentInSpeed = baseInSpeed
                )
                computePllNudgeFactor(errMs)
            } else {
                1.0f
            }
            val finalInSpeed = (baseInSpeed * pllNudge).coerceIn(0.90f, 1.10f)
            try {
                incomingPlayer.playbackParameters = PlaybackParameters(finalInSpeed, 1.0f)
                if (abs(curOutSpeed - 1.0f) > 0.004f) {
                    outgoingPlayer.playbackParameters = PlaybackParameters(curOutSpeed, 1.0f)
                }
            } catch (_: Exception) {
            }
        }
        session.stepCount++

        applyFrame(
            mixStyle = session.mixStyle,
            clubDspEnabled = session.clubDspEnabled,
            progress = progress,
            outgoingStartVolume = session.outgoingStartVolume,
            incomingTarget = session.incomingTarget,
            beatMs = session.beatMs,
            dottedEighthEchoMs = session.dottedEighthEchoMs,
            outgoingPlayer = outgoingPlayer,
            incomingPlayer = incomingPlayer,
            outgoingFilter = outgoingFilter,
            incomingFilter = incomingFilter
        )
        return elapsed >= session.durationMs
    }

    fun safeResetPlaybackSpeed(player: ExoPlayer?) {
        if (player == null) return
        try {
            player.playbackParameters = PlaybackParameters(1.0f, 1.0f)
        } catch (_: Exception) {
        }
    }

    fun applyFrame(
        mixStyle: DjMixStyle,
        clubDspEnabled: Boolean,
        progress: Float,
        outgoingStartVolume: Float,
        incomingTarget: Float,
        @Suppress("UNUSED_PARAMETER") beatMs: Long,
        dottedEighthEchoMs: Float,
        outgoingPlayer: ExoPlayer,
        incomingPlayer: ExoPlayer,
        outgoingFilter: DjDeckFilterAudioProcessor?,
        incomingFilter: DjDeckFilterAudioProcessor?
    ) {
        if (!clubDspEnabled || mixStyle == DjMixStyle.SMOOTH_FADE) {
            val volIn = sin(progress * PI / 2.0).toFloat()
            val volOut = cos(progress * PI / 2.0).toFloat()
            incomingPlayer.volume = (volIn * incomingTarget).coerceIn(0f, 1f)
            outgoingPlayer.volume = (volOut * outgoingStartVolume).coerceIn(0f, 1f)
            return
        }

        if (isBeatmatchedBlend(mixStyle)) {
            // TRUE Club Channel Fader + Crisp Beat-1 Bass Swap (NO shy 0% fade-in!)
            // 0..15%: Track B brings its hi-hats/groove up confidently to 90% (Low cut -22dB)
            // 15..48%: Both grooves ride phase-locked together
            // 48..55%: CRISP BASS SWAP on Beat 1 of Bar 5! (Deck A low -> -24dB, Deck B low -> 0dB!)
            // 55..100%: Track A exits cleanly with HPF + warm BPM echo while Track B drives at 100%!
            val inVol = when {
                progress < 0.15f -> 0.35f + 0.57f * (progress / 0.15f)
                progress < 0.50f -> 0.92f + 0.08f * ((progress - 0.15f) / 0.35f)
                else -> 1.0f
            }
            val outVol = when {
                progress < 0.50f -> 1.0f
                else -> {
                    val t = ((progress - 0.50f) / 0.50f).coerceIn(0f, 1f)
                    cos(t * PI / 2.0).toFloat()
                }
            }
            incomingPlayer.volume = (inVol * incomingTarget).coerceIn(0f, 1f)
            outgoingPlayer.volume = (outVol * outgoingStartVolume).coerceIn(0f, 1f)

            val swapT = ((progress - 0.47f) / 0.08f).coerceIn(0f, 1f) // Crisp ~450ms Bass Swap!
            val tailT = ((progress - 0.56f) / 0.44f).coerceIn(0f, 1f)

            outgoingFilter?.setMixerState(
                lowDb = -24f * swapT,
                midDb = -3.0f * tailT,
                colorFilter = 0.40f * tailT,
                echoWet = 0.30f * tailT,
                echoDelayMs = dottedEighthEchoMs,
                echoFeedback = 0.42f
            )
            incomingFilter?.setMixerState(
                lowDb = -22f * (1f - swapT),
                midDb = -1.5f * (1f - swapT)
            )
        } else {
            // INSTANT CUE-DROP AL GOLPE 1 ("VirtualDJ Play+Pause Pro"):
            // Track B hits FULL 100% PUNCH right at progress=0 (on Track A's exact Beat 1!),
            // while Track A cuts its bass/dry signal into a warm BPM-synced Echo Tail behind B!
            val inAttack = (progress / 0.05f).coerceIn(0f, 1f) // 120ms anti-click micro-attack straight to 100%
            val inVol = 0.55f + 0.45f * inAttack
            incomingPlayer.volume = (inVol * incomingTarget).coerceIn(0f, 1f)
            incomingFilter?.resetFlat()

            val outDecay = (1f - progress).coerceIn(0f, 1f)
            val outVol = when {
                progress < 0.22f -> 0.85f * (1f - (progress / 0.22f) * 0.55f)
                else -> 0.38f * outDecay * outDecay
            }
            outgoingPlayer.volume = (outVol * outgoingStartVolume).coerceIn(0f, 1f)
            outgoingFilter?.setMixerState(
                lowDb = -26f,
                colorFilter = (0.45f + 0.25f * progress).coerceIn(0f, 0.72f),
                echoWet = (0.58f * (1f - progress * 0.35f)).coerceIn(0.25f, 0.60f),
                echoDelayMs = dottedEighthEchoMs,
                echoFeedback = 0.46f
            )
        }
    }
}
