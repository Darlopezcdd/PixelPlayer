package com.theveloper.pixelplay.data.ai.dj

import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Clean, musical, zero-gimmick DJ transition curves (Apple Music AutoMix / tasteful club resident style):
 *  1. Silky Beatmatched Bass Swap (6.5–8.5s): ONLY used when real BPMs match (±6%) and harmony fits.
 *     Gentle 150 Hz sub-bass swap + subtle vocal space so voices never clash or sound hollow.
 *  2. Warm Echo-Out Handover (3.2–4.2s): Used whenever BPMs or genres differ. Outgoing track glides
 *     into a warm low-passed echo tail while the incoming track enters CLEAN and ALONE on Beat 1.
 *  3. Clean Musical Crossfade (4.5–6s): For Modo Triste / ballads (zero filters, zero tempo warble).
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
     * Computes exact 2-bar (8-beat) Warm Echo-Out duration locked to Track A's BPM.
     */
    fun computeTwoBarEchoDurationMs(bpm: Float): Long {
        val safeBpm = bpm.coerceIn(70f, 175f)
        val beatMs = (60_000f / safeBpm).toLong().coerceIn(320L, 860L)
        return (beatMs * 8L).coerceIn(3_200L, 5_200L)
    }

    fun createSession(
        mixConfig: DjMixConfig,
        outgoingPlayer: ExoPlayer,
        incomingReplayGain: Float?,
        nowMs: Long
    ): TransitionSession {
        val allowTempoSync = mixConfig.bassSwapEnabled && isBeatmatchedBlend(mixConfig.mixStyle)
        val targetSpeed = if (allowTempoSync) {
            mixConfig.beatmatchSpeedRatio.coerceIn(0.94f, 1.06f)
        } else {
            1.0f
        }
        val outgoingEndSpeed = (1.0f / targetSpeed).coerceIn(0.94f, 1.06f)
        val bpm = mixConfig.outgoingBpm.coerceIn(70f, 175f)
        val beatMs = (60_000f / bpm).toLong().coerceIn(320L, 860L)
        val syncedEchoMs = computeSyncedEchoDelayMs(bpm)
        val outgoingStartVolume = (outgoingPlayer.volume * mixConfig.outgoingLoudnessGain).coerceIn(0.30f, 1f)
        val incomingTarget = ((incomingReplayGain ?: 1f) * mixConfig.incomingLoudnessGain).coerceIn(0.60f, 1f)

        val naturalDurationMs = when {
            !mixConfig.bassSwapEnabled || mixConfig.mixStyle == DjMixStyle.SMOOTH_FADE -> 5_000L
            isBeatmatchedBlend(mixConfig.mixStyle) -> (beatMs * 16L).coerceIn(5_500L, 8_800L) // Clean 4-bar blend
            else -> computeTwoBarEchoDurationMs(bpm) // Exact 2-bar (8-beat) Warm Echo-Out!
        }
        val requestedMs = mixConfig.transitionDurationMs.toLong().coerceIn(2_200L, 10_000L)
        val duration = minOf(naturalDurationMs, requestedMs)

        return TransitionSession(
            mixStyle = mixConfig.mixStyle,
            clubDspEnabled = mixConfig.bassSwapEnabled,
            targetSpeed = targetSpeed,
            outgoingEndSpeed = outgoingEndSpeed,
            beatMs = beatMs,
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

    fun computeDownbeatWaitMs(
        mixConfig: DjMixConfig,
        outgoingPlayer: ExoPlayer
    ): Long {
        if (!mixConfig.bassSwapEnabled || !outgoingPlayer.isPlaying) return 0L
        if (!isBeatmatchedBlend(mixConfig.mixStyle)) return 0L
        val bpm = mixConfig.outgoingBpm.coerceIn(70f, 175f)
        val beatMs = (60_000f / bpm).toLong().coerceIn(320L, 860L)
        val curPos = outgoingPlayer.currentPosition.coerceAtLeast(0L)
        val offsetInBeat = ((curPos - mixConfig.outgoingBeatPhaseMs) % beatMs + beatMs) % beatMs
        val waitMs = (beatMs - offsetInBeat) % beatMs
        return if (waitMs in 18L..(beatMs - 18L)) waitMs else 0L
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
            // Subtle sub-bass tuck on Deck B until the swap point (voices stay 100% natural)
            incomingFilter?.setMixerState(lowDb = -16f, midDb = -2.5f)
        } else {
            // Echo-out handover: incoming track enters completely clean and unfiltered!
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

        if (session.clubDspEnabled && abs(session.targetSpeed - 1.0f) > 0.005f && session.stepCount % 6 == 0) {
            val curInSpeed = session.targetSpeed + (1.0f - session.targetSpeed) * progress
            val curOutSpeed = 1.0f + (session.outgoingEndSpeed - 1.0f) * progress
            try {
                incomingPlayer.playbackParameters = PlaybackParameters(curInSpeed, 1.0f)
                outgoingPlayer.playbackParameters = PlaybackParameters(curOutSpeed, 1.0f)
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
            // Silky 4-Bar Outro-to-Intro Bass Swap (zero harshness, zero hollow vocals)
            val volIn = sin(progress * PI / 2.0).toFloat()
            val volOut = cos(progress * PI / 2.0).toFloat()
            incomingPlayer.volume = (volIn * incomingTarget).coerceIn(0f, 1f)
            outgoingPlayer.volume = (volOut * outgoingStartVolume).coerceIn(0f, 1f)

            val swapT = ((progress - 0.35f) / 0.28f).coerceIn(0f, 1f)
            val tailT = ((progress - 0.68f) / 0.32f).coerceIn(0f, 1f)

            outgoingFilter?.setMixerState(
                lowDb = -18f * swapT,
                midDb = -3.5f * tailT,
                colorFilter = 0.36f * tailT,
                echoWet = 0.26f * tailT,
                echoDelayMs = dottedEighthEchoMs,
                echoFeedback = 0.42f
            )
            incomingFilter?.setMixerState(
                lowDb = -16f * (1f - swapT),
                midDb = -2.5f * (1f - swapT)
            )
        } else {
            // Clean Warm Echo-Out Handover (NO messy overlap of two incompatible beats!)
            // 0..55%: Outgoing smoothly melts into a warm low-passed echo tail
            // 48..100%: Incoming drops in CLEAN and ALONE at full clarity
            val outVol = (1f - (progress / 0.85f).coerceIn(0f, 1f))
            val inVol = ((progress - 0.44f) / 0.38f).coerceIn(0f, 1f)
            outgoingPlayer.volume = (outVol * outVol * outgoingStartVolume).coerceIn(0f, 1f)
            incomingPlayer.volume = (inVol * incomingTarget).coerceIn(0f, 1f)

            val echoT = (progress / 0.65f).coerceIn(0f, 1f)
            outgoingFilter?.setMixerState(
                lowDb = -16f * echoT,
                colorFilter = 0.44f * echoT,
                echoWet = 0.46f * echoT,
                echoDelayMs = dottedEighthEchoMs,
                echoFeedback = 0.48f
            )
            incomingFilter?.resetFlat()
        }
    }
}
