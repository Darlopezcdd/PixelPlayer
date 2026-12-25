package com.theveloper.pixelplay.data.ai.dj

import androidx.compose.runtime.Immutable
import com.theveloper.pixelplay.data.model.Song
import kotlin.math.abs
import kotlin.math.min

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
        subtitle = "Mashups armónicos Mid/Side, Filter+Echo y Drop Cuts",
        targetMinBpm = 100,
        targetMaxBpm = 140,
        defaultTransitionMs = 14_000,
        defaultMixStyle = DjMixStyle.MASHUP_BLEND
    ),
    SAD(
        displayName = "Triste",
        emoji = "🌧️",
        subtitle = "Transiciones suaves respetando letra e intro",
        targetMinBpm = 62,
        targetMaxBpm = 98,
        defaultTransitionMs = 9_500,
        defaultMixStyle = DjMixStyle.SMOOTH_FADE
    ),
    CHILL(
        displayName = "Flow",
        emoji = "✨",
        subtitle = "Mezclas armónicas por compases con 3-Band EQ",
        targetMinBpm = 88,
        targetMaxBpm = 122,
        defaultTransitionMs = 12_000,
        defaultMixStyle = DjMixStyle.BASS_SWAP
    )
}

enum class DjMixStyle(val wireName: String, val label: String, val defaultBars: Int) {
    MASHUP_BLEND("mashup_blend", "Mashup Vocal/Base", 8),
    FILTER_ECHO_OUT("filter_echo_out", "Filter + Echo Out", 4),
    BASS_SWAP("bass_swap", "3-Band Bass Swap", 4),
    DROP_CUT("drop_cut", "Drop Cut", 2),
    SMOOTH_FADE("smooth_fade", "Smooth Fade", 4);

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

enum class DjLiveFxPad(val label: String, val emoji: String) {
    BASS_KILL("Bass Kill", "🎛️"),
    FILTER_SWEEP("Filter FX", "🌀"),
    ECHO_WASH("Echo Dub", "🔊"),
    VOCAL_FOCUS("Acapella", "🎤")
}

/**
 * Camelot Wheel harmonic mixing utility (standard in VirtualDJ, Rekordbox, Mixed In Key).
 * Format: "1A".."12A" (Minor) and "1B".."12B" (Major).
 */
object CamelotWheel {
    private val REGEX = Regex("^([1-9]|1[0-2])([AB])$")

    // Mapping pitch class (0=C, 1=C#, ..., 11=B) to Camelot Major (B) and Minor (A)
    private val MAJOR_TO_CAMELOT = arrayOf(
        "8B", "3B", "10B", "5B", "12B", "7B", "2B", "9B", "4B", "11B", "6B", "1B"
    )
    private val MINOR_TO_CAMELOT = arrayOf(
        "5A", "12A", "7A", "2A", "9A", "4A", "11A", "6A", "1A", "8A", "3A", "10A"
    )

    fun fromPitchClass(pitchClass: Int, isMajor: Boolean): String {
        val pc = ((pitchClass % 12) + 12) % 12
        return if (isMajor) MAJOR_TO_CAMELOT[pc] else MINOR_TO_CAMELOT[pc]
    }

    fun parse(code: String?): Pair<Int, Char>? {
        val match = code?.trim()?.uppercase()?.let { REGEX.matchEntire(it) } ?: return null
        return match.groupValues[1].toInt() to match.groupValues[2][0]
    }

    /**
     * Returns harmonic compatibility score in [0f..1f]:
     *  - 1.00f: Exact same key (e.g. 8A -> 8A)
     *  - 0.94f: Adjacent wheel step ±1 (e.g. 8A -> 9A / 7A) or Relative Major/Minor (8A <-> 8B)
     *  - 0.78f: Energy boost +2 (e.g. 8A -> 10A) or diagonal ±1 A<->B
     *  - 0.45f: Neutral / distant
     *  - 0.15f: Harmonic clash (tritone / semitone clash) — avoid long mashups, use Filter+Echo/Drop Cut!
     */
    fun compatibilityScore(keyA: String?, keyB: String?): Float {
        val a = parse(keyA) ?: return 0.72f
        val b = parse(keyB) ?: return 0.72f
        val rawDist = abs(a.first - b.first)
        val wheelDist = min(rawDist, 12 - rawDist)
        val sameMode = a.second == b.second

        return when {
            wheelDist == 0 && sameMode -> 1.00f
            wheelDist == 0 && !sameMode -> 0.94f // Relative Major/Minor
            wheelDist == 1 && sameMode -> 0.94f  // Perfect 5th / 4th smooth move
            wheelDist == 2 && sameMode -> 0.78f  // Energy boost (+2)
            wheelDist == 1 && !sameMode -> 0.74f // Mood shift diagonal
            wheelDist == 3 && sameMode -> 0.50f
            else -> 0.18f                        // Clash — better with Filter+Echo or Drop Cut
        }
    }

    fun isHarmonicMatch(keyA: String?, keyB: String?): Boolean = compatibilityScore(keyA, keyB) >= 0.74f
}

@Immutable
data class DjAudioFeatures(
    val songId: String,
    val bpm: Float,
    val beatPhaseMs: Long,
    val dropCueInMs: Long,
    val outroStartMs: Long,
    val averageEnergy: Float,
    val camelotKey: String? = null,
    val loudnessDb: Float = -13.5f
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
    val camelotKey: String? = null,
    val loudnessDb: Float = -13.5f,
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
    val camelotKey: String? = null,
    val loudnessDb: Float = -13.5f,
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
    val incomingBpm: Float = 120f,
    val outgoingBeatPhaseMs: Long = 0L,
    val incomingBeatPhaseMs: Long = 0L,
    val outgoingLoudnessGain: Float = 1.0f,
    val incomingLoudnessGain: Float = 1.0f,
    val harmonicCompatible: Boolean = true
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
        val activeLiveFx: DjLiveFxPad? = null,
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
