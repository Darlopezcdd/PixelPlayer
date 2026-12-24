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
        subtitle = "Mezclas rápidas con Beatmatch y Bass Swap",
        targetMinBpm = 104,
        targetMaxBpm = 138,
        defaultTransitionMs = 9_000,
        defaultMixStyle = DjMixStyle.BASS_SWAP
    ),
    SAD(
        displayName = "Triste",
        emoji = "🌧️",
        subtitle = "Transiciones suaves respetando letra e intro",
        targetMinBpm = 62,
        targetMaxBpm = 98,
        defaultTransitionMs = 8_500,
        defaultMixStyle = DjMixStyle.SMOOTH_FADE
    ),
    CHILL(
        displayName = "Flow",
        emoji = "✨",
        subtitle = "Energía progresiva y mezclas armónicas",
        targetMinBpm = 88,
        targetMaxBpm = 118,
        defaultTransitionMs = 7_500,
        defaultMixStyle = DjMixStyle.MASHUP_BLEND
    )
}

enum class DjMixStyle(val wireName: String, val label: String) {
    BASS_SWAP("bass_swap", "Bass Swap"),
    MASHUP_BLEND("mashup_blend", "Mashup Blend"),
    SMOOTH_FADE("smooth_fade", "Smooth Fade");

    companion object {
        fun fromWire(raw: String?): DjMixStyle {
            return entries.firstOrNull { it.wireName.equals(raw?.trim(), ignoreCase = true) }
                ?: BASS_SWAP
        }
    }
}

@Immutable
data class DjTrackProfile(
    val songId: String,
    val estimatedBpm: Float,
    val energy: Float, // 0f..1f
    val sadnessScore: Float, // 0f..1f
    val suggestedCueInMs: Long,
    val suggestedOutroLeadMs: Long
)

@Immutable
data class DjSetItem(
    val song: Song,
    val estimatedBpm: Float,
    val cueInMs: Long,
    val transitionDurationMs: Int,
    val mixStyle: DjMixStyle,
    val djComment: String? = null
)

@Immutable
data class DjMixConfig(
    val transitionDurationMs: Int,
    val mixStyle: DjMixStyle,
    val incomingCueInMs: Long,
    val beatmatchSpeedRatio: Float = 1.0f,
    val bassSwapEnabled: Boolean = true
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
        val lastDjComment: String? = null,
        val poweredByGemini: Boolean = false,
        val voiceEnabled: Boolean = true,
        val beatmatchEnabled: Boolean = true
    ) : DjSessionState {
        val currentItem: DjSetItem? get() = setlist.getOrNull(currentIndex)
        val nextItem: DjSetItem? get() = setlist.getOrNull(currentIndex + 1)
    }

    data class Error(val message: String) : DjSessionState
}
