package com.theveloper.pixelplay.data.ai.dj

import androidx.compose.runtime.Immutable
import com.theveloper.pixelplay.data.model.Song

enum class DjMood(
    val displayName: String,
    val emoji: String,
    val subtitle: String,
    val targetMinBpm: Int,
    val targetMaxBpm: Int,
    val defaultTransitionMs: Int,
    val defaultMixStyle: DjMixStyle
) {
    PARTY(
        displayName = "Fiesta",
        emoji = "🔥",
        subtitle = "Mashups en vivo, Filter Sweep + Echo y Drop Cuts",
        targetMinBpm = 100,
        targetMaxBpm = 140,
        defaultTransitionMs = 12_500,
        defaultMixStyle = DjMixStyle.MASHUP_BLEND
    ),
    SAD(
        displayName = "Triste",
        emoji = "🌧️",
        subtitle = "Transiciones suaves respetando letra e intro",
        targetMinBpm = 62,
        targetMaxBpm = 98,
        defaultTransitionMs = 9_000,
        defaultMixStyle = DjMixStyle.SMOOTH_FADE
    ),
    CHILL(
        displayName = "Flow",
        emoji = "✨",
        subtitle = "Mezclas largas armónicas con 3-Band EQ y Echo",
        targetMinBpm = 88,
        targetMaxBpm = 122,
        defaultTransitionMs = 11_000,
        defaultMixStyle = DjMixStyle.BASS_SWAP
    )
}

enum class DjMixStyle(val wireName: String, val label: String) {
    MASHUP_BLEND("mashup_blend", "Mashup Vocal/Base"),
    FILTER_ECHO_OUT("filter_echo_out", "Filter + Echo Out"),
    BASS_SWAP("bass_swap", "3-Band Bass Swap"),
    DROP_CUT("drop_cut", "Drop Cut"),
    SMOOTH_FADE("smooth_fade", "Smooth Fade");

    companion object {
        fun fromWire(raw: String?): DjMixStyle {
            val clean = raw?.trim().orEmpty()
            return entries.firstOrNull { it.wireName.equals(clean, ignoreCase = true) }
                ?: when {
                    clean.contains("mash", ignoreCase = true) -> MASHUP_BLEND
                    clean.contains("echo", ignoreCase = true) || clean.contains("filter", ignoreCase = true) -> FILTER_ECHO_OUT
                    clean.contains("drop", ignoreCase = true) || clean.contains("cut", ignoreCase = true) -> DROP_CUT
                    clean.contains("smooth", ignoreCase = true) || clean.contains("fade", ignoreCase = true) -> SMOOTH_FADE
                    else -> BASS_SWAP
                }
        }
    }
}

enum class DjMixIntensity(val label: String) {
    CLUB_PRO("Club Pro"),
    LONG_MASHUPS("Mashups Pro"),
    GENTLE("Suave")
}

@Immutable
data class DjAudioFeatures(
    val songId: String,
    val bpm: Float,
    val beatPhaseMs: Long,
    val dropCueInMs: Long,
    val outroStartMs: Long,
    val averageEnergy: Float
)

@Immutable
data class DjTrackProfile(
    val songId: String,
    val estimatedBpm: Float,
    val energy: Float, // 0f..1f
    val sadnessScore: Float, // 0f..1f
    val suggestedCueInMs: Long,
    val suggestedOutroLeadMs: Long,
    val beatPhaseMs: Long = 0L,
    val isAudioAnalyzed: Boolean = false
)

@Immutable
data class DjSetItem(
    val song: Song,
    val estimatedBpm: Float,
    val cueInMs: Long,
    val transitionDurationMs: Int,
    val mixStyle: DjMixStyle,
    val djComment: String? = null,
    val beatPhaseMs: Long = 0L,
    val outroLeadMs: Long = 14_000L,
    val isAudioAnalyzed: Boolean = false
)

@Immutable
data class DjMixConfig(
    val transitionDurationMs: Int,
    val mixStyle: DjMixStyle,
    val incomingCueInMs: Long,
    val beatmatchSpeedRatio: Float = 1.0f,
    val bassSwapEnabled: Boolean = true,
    val outgoingBpm: Float = 120f,
    val outgoingBeatPhaseMs: Long = 0L,
    val incomingBeatPhaseMs: Long = 0L
)

sealed interface DjSessionState {
    data object Idle : DjSessionState

    data class Preparing(
        val mood: DjMood,
        val statusText: String
    ) : DjSessionState

    data class Live(
        val mood: DjMood,
        val setlist: List<DjSetItem>,
        val currentIndex: Int,
        val isMixingNow: Boolean = false,
        val activeMixStyle: DjMixStyle? = null,
        val lastDjComment: String? = null,
        val poweredByGemini: Boolean = false,
        val voiceEnabled: Boolean = true,
        val beatmatchEnabled: Boolean = true,
        val mixIntensity: DjMixIntensity = DjMixIntensity.CLUB_PRO,
        val waveNumber: Int = 1,
        val isRefillingWave: Boolean = false
    ) : DjSessionState {
        val currentItem: DjSetItem? get() = setlist.getOrNull(currentIndex)
        val nextItem: DjSetItem? get() = setlist.getOrNull(currentIndex + 1)
    }

    data class Error(val message: String) : DjSessionState
}
