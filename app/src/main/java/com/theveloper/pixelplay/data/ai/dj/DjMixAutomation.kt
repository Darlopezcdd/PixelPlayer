package com.theveloper.pixelplay.data.ai.dj

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure non-suspend DJ transition automation curves.
 *
 * Kept intentionally outside [DualPlayerEngine.performDjMixTransition]'s suspend state machine so
 * Kotlin/R8 compiles the coroutine with minimal registers and ART bytecode verification always succeeds.
 */
@UnstableApi
object DjMixAutomation {

    data class TransitionSession(
        val mixStyle: DjMixStyle,
        val clubDspEnabled: Boolean,
        val targetSpeed: Float,
        val outgoingEndSpeed: Float,
        val beatMs: Long,
        val dottedEighthEchoMs: Float,
        val outgoingStartVolume: Float,
        val incomingTarget: Float,
        val durationMs: Long,
        val startedAtMs: Long,
        var stepCount: Int = 0
    )

    fun createSession(
        mixConfig: DjMixConfig,
        outgoingPlayer: ExoPlayer,
        incomingReplayGain: Float?,
        nowMs: Long
    ): TransitionSession {
        val targetSpeed = mixConfig.beatmatchSpeedRatio.coerceIn(0.93f, 1.07f)
        val outgoingEndSpeed = (1.0f / targetSpeed).coerceIn(0.93f, 1.07f)
        val bpm = mixConfig.outgoingBpm.coerceIn(70f, 175f)
        val beatMs = (60_000f / bpm).toLong().coerceIn(320L, 860L)
        val dottedEighthEchoMs = (beatMs * 0.75f).coerceIn(200f, 680f)
        val outgoingStartVolume = (outgoingPlayer.volume * mixConfig.outgoingLoudnessGain).coerceIn(0.25f, 1f)
        val incomingTarget = ((incomingReplayGain ?: 1f) * mixConfig.incomingLoudnessGain).coerceIn(0.55f, 1f)
        val barLockedDurationMs = (mixConfig.mixStyle.defaultBars * beatMs * 4L).coerceIn(2_200L, 19_000L)
        val requestedMs = mixConfig.transitionDurationMs.toLong().coerceIn(2_200L, 19_000L)
        val duration = if (mixConfig.bassSwapEnabled && mixConfig.mixStyle != DjMixStyle.SMOOTH_FADE) {
            minOf(barLockedDurationMs, requestedMs)
        } else {
            requestedMs
        }
        return TransitionSession(
            mixStyle = mixConfig.mixStyle,
            clubDspEnabled = mixConfig.bassSwapEnabled,
            targetSpeed = targetSpeed,
            outgoingEndSpeed = outgoingEndSpeed,
            beatMs = beatMs,
            dottedEighthEchoMs = dottedEighthEchoMs,
            outgoingStartVolume = outgoingStartVolume,
            incomingTarget = incomingTarget,
            durationMs = duration,
            startedAtMs = nowMs
        )
    }

    fun computeDownbeatWaitMs(
        mixConfig: DjMixConfig,
        outgoingPlayer: ExoPlayer
    ): Long {
        if (!mixConfig.bassSwapEnabled || !outgoingPlayer.isPlaying) return 0L
        val bpm = mixConfig.outgoingBpm.coerceIn(70f, 175f)
        val beatMs = (60_000f / bpm).toLong().coerceIn(320L, 860L)
        val curPos = outgoingPlayer.currentPosition.coerceAtLeast(0L)
        val offsetInBeat = ((curPos - mixConfig.outgoingBeatPhaseMs) % beatMs + beatMs) % beatMs
        val waitMs = (beatMs - offsetInBeat) % beatMs
        return if (waitMs in 18L..(beatMs - 18L)) waitMs else 0L
    }

    /**
     * Advances one 30ms animation frame of the DJ transition. Returns true when finished.
     */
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

        if (session.clubDspEnabled && kotlin.math.abs(session.targetSpeed - 1.0f) > 0.005f && session.stepCount % 6 == 0) {
            val curInSpeed = session.targetSpeed + (1.0f - session.targetSpeed) * progress
            val curOutSpeed = 1.0f + (session.outgoingEndSpeed - 1.0f) * progress
            try {
                incomingPlayer.playbackParameters = androidx.media3.common.PlaybackParameters(curInSpeed, 1.0f)
                outgoingPlayer.playbackParameters = androidx.media3.common.PlaybackParameters(curOutSpeed, 1.0f)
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
            player.playbackParameters = androidx.media3.common.PlaybackParameters(1.0f, 1.0f)
        } catch (_: Exception) {
        }
    }

    fun primeDecks(
        mixStyle: DjMixStyle,
        clubDspEnabled: Boolean,
        outgoingFilter: DjDeckFilterAudioProcessor?,
        incomingFilter: DjDeckFilterAudioProcessor?
    ) {
        if (!clubDspEnabled) {
            outgoingFilter?.resetFlat()
            incomingFilter?.resetFlat()
            return
        }
        when (mixStyle) {
            DjMixStyle.ACAPELLA_DROP -> {
                outgoingFilter?.setMixerState(lowDb = -26f, vocalFocus = 0.85f)
                incomingFilter?.setMixerState(lowDb = -24f, colorFilter = -0.55f, beatBed = 0.95f)
            }
            DjMixStyle.FAKEOUT_DROP -> {
                outgoingFilter?.resetFlat()
                incomingFilter?.setMixerState(lowDb = -24f, colorFilter = -0.45f)
            }
            DjMixStyle.LOOP_PITCH_DROP -> {
                outgoingFilter?.resetFlat()
                incomingFilter?.setMixerState(lowDb = -22f, colorFilter = -0.35f)
            }
            DjMixStyle.MASHUP_BLEND -> {
                outgoingFilter?.resetFlat()
                incomingFilter?.setMixerState(lowDb = -28f, highDb = -2f, colorFilter = -0.45f, beatBed = 0.85f)
            }
            DjMixStyle.FILTER_ECHO_OUT -> {
                outgoingFilter?.resetFlat()
                incomingFilter?.setMixerState(lowDb = -18f, midDb = -3f)
            }
            DjMixStyle.BASS_SWAP -> {
                outgoingFilter?.resetFlat()
                incomingFilter?.setMixerState(lowDb = -26f, midDb = -5f)
            }
            DjMixStyle.SMOOTH_FADE -> {
                outgoingFilter?.resetFlat()
                incomingFilter?.resetFlat()
            }
        }
    }

    fun applyFrame(
        mixStyle: DjMixStyle,
        clubDspEnabled: Boolean,
        progress: Float,
        outgoingStartVolume: Float,
        incomingTarget: Float,
        beatMs: Long,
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

        when (mixStyle) {
            DjMixStyle.ACAPELLA_DROP -> applyAcapellaDrop(
                progress, outgoingStartVolume, incomingTarget, dottedEighthEchoMs,
                outgoingPlayer, incomingPlayer, outgoingFilter, incomingFilter
            )
            DjMixStyle.FAKEOUT_DROP -> applyFakeoutDrop(
                progress, outgoingStartVolume, incomingTarget, dottedEighthEchoMs,
                outgoingPlayer, incomingPlayer, outgoingFilter, incomingFilter
            )
            DjMixStyle.LOOP_PITCH_DROP -> applyLoopPitchDrop(
                progress, outgoingStartVolume, incomingTarget, beatMs, dottedEighthEchoMs,
                outgoingPlayer, incomingPlayer, outgoingFilter, incomingFilter
            )
            DjMixStyle.MASHUP_BLEND -> applyMashupBlend(
                progress, outgoingStartVolume, incomingTarget, dottedEighthEchoMs,
                outgoingPlayer, incomingPlayer, outgoingFilter, incomingFilter
            )
            DjMixStyle.FILTER_ECHO_OUT -> applyFilterEchoOut(
                progress, outgoingStartVolume, incomingTarget, dottedEighthEchoMs,
                outgoingPlayer, incomingPlayer, outgoingFilter, incomingFilter
            )
            DjMixStyle.BASS_SWAP -> applyBassSwap(
                progress, outgoingStartVolume, incomingTarget,
                outgoingPlayer, incomingPlayer, outgoingFilter, incomingFilter
            )
            DjMixStyle.SMOOTH_FADE -> Unit
        }
    }

    private fun applyAcapellaDrop(
        progress: Float,
        outgoingStartVolume: Float,
        incomingTarget: Float,
        echoMs: Float,
        outgoingPlayer: ExoPlayer,
        incomingPlayer: ExoPlayer,
        outgoingFilter: DjDeckFilterAudioProcessor?,
        incomingFilter: DjDeckFilterAudioProcessor?
    ) {
        val riseT = (progress / 0.24f).coerceIn(0f, 1f)
        val exitT = ((progress - 0.76f) / 0.24f).coerceIn(0f, 1f)
        if (progress < 0.24f) {
            outgoingPlayer.volume = outgoingStartVolume
            incomingPlayer.volume = (0.55f * riseT * incomingTarget).coerceIn(0f, 1f)
            outgoingFilter?.setMixerState(
                lowDb = -30f,
                vocalFocus = 1.0f,
                reverbWash = 0.28f * riseT,
                riserIntensity = 0.85f * riseT
            )
            incomingFilter?.setMixerState(
                lowDb = -24f,
                colorFilter = -0.55f * (1f - riseT),
                beatBed = 1.0f
            )
        } else {
            outgoingPlayer.volume = ((1f - exitT) * 0.92f * outgoingStartVolume).coerceIn(0f, 1f)
            incomingPlayer.volume = incomingTarget.coerceIn(0f, 1f)
            outgoingFilter?.setMixerState(
                lowDb = -30f,
                vocalFocus = 1.0f,
                colorFilter = 0.84f * exitT,
                reverbWash = 0.55f * exitT,
                echoWet = 0.68f * exitT,
                echoDelayMs = echoMs,
                echoFeedback = 0.60f
            )
            incomingFilter?.setMixerState(lowDb = 0f, beatBed = 1.0f - exitT)
        }
    }

    private fun applyFakeoutDrop(
        progress: Float,
        outgoingStartVolume: Float,
        incomingTarget: Float,
        echoMs: Float,
        outgoingPlayer: ExoPlayer,
        incomingPlayer: ExoPlayer,
        outgoingFilter: DjDeckFilterAudioProcessor?,
        incomingFilter: DjDeckFilterAudioProcessor?
    ) {
        when {
            progress < 0.64f -> {
                val buildT = (progress / 0.64f).coerceIn(0f, 1f)
                outgoingPlayer.volume = outgoingStartVolume
                incomingPlayer.volume = (0.14f * buildT * incomingTarget).coerceIn(0f, 1f)
                outgoingFilter?.setMixerState(
                    lowDb = -26f * buildT,
                    colorFilter = 0.88f * buildT,
                    reverbWash = 0.62f * buildT,
                    riserIntensity = buildT,
                    echoWet = 0.45f * buildT,
                    echoDelayMs = echoMs,
                    echoFeedback = 0.58f
                )
                incomingFilter?.setMixerState(lowDb = -24f, colorFilter = -0.45f)
            }
            progress < 0.70f -> {
                outgoingPlayer.volume = (0.28f * outgoingStartVolume).coerceIn(0f, 1f)
                incomingPlayer.volume = (0.12f * incomingTarget).coerceIn(0f, 1f)
                outgoingFilter?.setMixerState(
                    lowDb = -30f,
                    colorFilter = 0.92f,
                    reverbWash = 0.68f,
                    riserIntensity = 0.35f,
                    echoWet = 0.74f,
                    echoDelayMs = echoMs,
                    echoFeedback = 0.64f
                )
                incomingFilter?.resetFlat()
            }
            else -> {
                val tailT = ((progress - 0.70f) / 0.30f).coerceIn(0f, 1f)
                incomingPlayer.volume = incomingTarget.coerceIn(0f, 1f)
                outgoingPlayer.volume = ((1f - tailT) * 0.34f * outgoingStartVolume).coerceIn(0f, 1f)
                outgoingFilter?.setMixerState(
                    lowDb = -30f,
                    midDb = -14f,
                    colorFilter = 0.95f,
                    reverbWash = 0.60f * (1f - tailT * 0.5f),
                    echoWet = 0.70f * (1f - tailT * 0.4f),
                    echoDelayMs = echoMs,
                    echoFeedback = 0.62f
                )
                incomingFilter?.resetFlat()
            }
        }
    }

    private fun applyLoopPitchDrop(
        progress: Float,
        outgoingStartVolume: Float,
        incomingTarget: Float,
        beatMs: Long,
        echoMs: Float,
        outgoingPlayer: ExoPlayer,
        incomingPlayer: ExoPlayer,
        outgoingFilter: DjDeckFilterAudioProcessor?,
        incomingFilter: DjDeckFilterAudioProcessor?
    ) {
        val beatFloatMs = beatMs.toFloat()
        if (progress < 0.66f) {
            val buildT = (progress / 0.66f).coerceIn(0f, 1f)
            val rollMs = when {
                progress < 0.26f -> (beatFloatMs * 0.50f).coerceIn(130f, 440f)
                progress < 0.48f -> (beatFloatMs * 0.25f).coerceIn(70f, 220f)
                else -> (beatFloatMs * 0.125f).coerceIn(40f, 115f)
            }
            outgoingPlayer.volume = outgoingStartVolume
            incomingPlayer.volume = (0.18f * buildT * incomingTarget).coerceIn(0f, 1f)
            outgoingFilter?.setMixerState(
                lowDb = -22f * buildT,
                colorFilter = 0.80f * buildT,
                loopRollMs = rollMs,
                reverbWash = 0.42f * buildT,
                riserIntensity = 0.95f * buildT
            )
            incomingFilter?.setMixerState(lowDb = -22f, colorFilter = -0.35f * (1f - buildT))
        } else {
            val tailT = ((progress - 0.66f) / 0.34f).coerceIn(0f, 1f)
            incomingPlayer.volume = incomingTarget.coerceIn(0f, 1f)
            outgoingPlayer.volume = ((1f - tailT) * 0.38f * outgoingStartVolume).coerceIn(0f, 1f)
            outgoingFilter?.setMixerState(
                lowDb = -30f,
                midDb = -10f,
                colorFilter = 0.92f,
                loopRollMs = 0f,
                reverbWash = 0.55f,
                echoWet = 0.72f,
                echoDelayMs = echoMs,
                echoFeedback = 0.62f
            )
            incomingFilter?.resetFlat()
        }
    }

    private fun applyMashupBlend(
        progress: Float,
        outgoingStartVolume: Float,
        incomingTarget: Float,
        echoMs: Float,
        outgoingPlayer: ExoPlayer,
        incomingPlayer: ExoPlayer,
        outgoingFilter: DjDeckFilterAudioProcessor?,
        incomingFilter: DjDeckFilterAudioProcessor?
    ) {
        val volIn = (progress / 0.26f).coerceIn(0f, 1f)
        val volOut = if (progress < 0.74f) 1f else (1f - (progress - 0.74f) / 0.26f).coerceIn(0f, 1f)
        incomingPlayer.volume = (volIn * incomingTarget).coerceIn(0f, 1f)
        outgoingPlayer.volume = (volOut * outgoingStartVolume).coerceIn(0f, 1f)

        val lpfOpenT = (progress / 0.28f).coerceIn(0f, 1f)
        val bassSwapT = ((progress - 0.25f) / 0.11f).coerceIn(0f, 1f)
        val exitSweepT = ((progress - 0.74f) / 0.26f).coerceIn(0f, 1f)

        outgoingFilter?.setMixerState(
            lowDb = -30f * bassSwapT,
            highDb = -3f * bassSwapT,
            vocalFocus = 0.92f * bassSwapT,
            colorFilter = 0.86f * exitSweepT,
            reverbWash = 0.45f * exitSweepT,
            echoWet = 0.66f * exitSweepT,
            echoDelayMs = echoMs,
            echoFeedback = 0.58f
        )
        incomingFilter?.setMixerState(
            lowDb = -28f * (1f - bassSwapT),
            highDb = -2f * (1f - lpfOpenT),
            colorFilter = -0.45f * (1f - lpfOpenT),
            beatBed = 1.0f - exitSweepT
        )
    }

    private fun applyFilterEchoOut(
        progress: Float,
        outgoingStartVolume: Float,
        incomingTarget: Float,
        echoMs: Float,
        outgoingPlayer: ExoPlayer,
        incomingPlayer: ExoPlayer,
        outgoingFilter: DjDeckFilterAudioProcessor?,
        incomingFilter: DjDeckFilterAudioProcessor?
    ) {
        val volIn = ((progress - 0.10f) / 0.40f).coerceIn(0f, 1f)
        val volOut = (1f - ((progress - 0.24f) / 0.76f).coerceIn(0f, 1f))
        incomingPlayer.volume = (volIn * incomingTarget).coerceIn(0f, 1f)
        outgoingPlayer.volume = (volOut * outgoingStartVolume).coerceIn(0f, 1f)

        val sweepT = ((progress - 0.08f) / 0.88f).coerceIn(0f, 1f)
        val bassInT = ((progress - 0.20f) / 0.18f).coerceIn(0f, 1f)
        outgoingFilter?.setMixerState(
            lowDb = -28f * sweepT,
            midDb = -6f * sweepT,
            colorFilter = 0.92f * sweepT,
            reverbWash = 0.52f * sweepT,
            echoWet = (0.72f * sweepT).coerceAtMost(0.72f),
            echoDelayMs = echoMs,
            echoFeedback = 0.60f
        )
        incomingFilter?.setMixerState(
            lowDb = -18f * (1f - bassInT),
            midDb = -3f * (1f - bassInT)
        )
    }

    private fun applyBassSwap(
        progress: Float,
        outgoingStartVolume: Float,
        incomingTarget: Float,
        outgoingPlayer: ExoPlayer,
        incomingPlayer: ExoPlayer,
        outgoingFilter: DjDeckFilterAudioProcessor?,
        incomingFilter: DjDeckFilterAudioProcessor?
    ) {
        val volIn = sin(progress * PI / 2.0).toFloat()
        val volOut = cos(progress * PI / 2.0).toFloat()
        incomingPlayer.volume = (volIn * incomingTarget).coerceIn(0f, 1f)
        outgoingPlayer.volume = (volOut * outgoingStartVolume).coerceIn(0f, 1f)

        val swapT = ((progress - 0.44f) / 0.12f).coerceIn(0f, 1f)
        val midCrossT = ((progress - 0.25f) / 0.50f).coerceIn(0f, 1f)
        outgoingFilter?.setMixerState(
            lowDb = -30f * swapT,
            midDb = -10f * midCrossT,
            highDb = -4f * swapT
        )
        incomingFilter?.setMixerState(
            lowDb = -26f * (1f - swapT),
            midDb = -8f * (1f - midCrossT)
        )
    }
}
