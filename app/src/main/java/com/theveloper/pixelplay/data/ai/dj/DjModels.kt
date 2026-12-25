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
        subtitle = "Tomorrowland / Club: Fake-Out Drops, Loop Rolls y Mashups",
        targetMinBpm = 100,
        targetMaxBpm = 142,
        defaultTransitionMs = 14_500,
        defaultMixStyle = DjMixStyle.ACAPELLA_DROP
    ),
    SAD(
        displayName = "Triste",
        emoji = "🌧️",
        subtitle = "Transiciones emotivas respetando letra e intro",
        targetMinBpm = 62,
        targetMaxBpm = 98,
        defaultTransitionMs = 9_500,
        defaultMixStyle = DjMixStyle.SMOOTH_FADE
    ),
    CHILL(
        displayName = "Flow",
        emoji = "✨",
        subtitle = "Groove progresivo armónico con Mashups y Reverb Wash",
        targetMinBpm = 88,
        targetMaxBpm = 122,
        defaultTransitionMs = 12_500,
        defaultMixStyle = DjMixStyle.MASHUP_BLEND
    )
}

enum class DjEnergyPhase(val wireName: String, val label: String, val emoji: String, val levelText: String) {
    WARM_UP("warm_up", "Warm-Up", "🌅", "6/10"),
    BUILD_UP("build_up", "Build-Up", "📈", "8/10"),
    PEAK_TIME("peak_time", "Peak Time", "💥", "10/10"),
    COOLDOWN("cooldown", "Respiro", "🌊", "5/10");

    companion object {
        fun fromWire(raw: String?): DjEnergyPhase {
            val clean = raw?.trim().orEmpty()
            return entries.firstOrNull { it.wireName.equals(clean, ignoreCase = true) }
                ?: when {
                    clean.contains("warm", ignoreCase = true) -> WARM_UP
                    clean.contains("build", ignoreCase = true) -> BUILD_UP
                    clean.contains("peak", ignoreCase = true) || clean.contains("climax", ignoreCase = true) -> PEAK_TIME
                    clean.contains("cool", ignoreCase = true) || clean.contains("respir", ignoreCase = true) -> COOLDOWN
                    else -> BUILD_UP
                }
        }

        fun forTrackPosition(index: Int, mood: DjMood): DjEnergyPhase {
            if (mood == DjMood.SAD) return COOLDOWN
            return when (index % 16) {
                in 0..2 -> WARM_UP
                in 3..6 -> BUILD_UP
                in 7..11 -> PEAK_TIME
                in 12..13 -> COOLDOWN
                else -> PEAK_TIME
            }
        }
    }
}

enum class DjGenreFamily(val label: String) {
    URBANO_REGGAETON("Urbano / Reggaetón"),
    ELECTRONIC_CLUB("Electrónica / Club"),
    TROPICAL_LATIN("Tropical / Salsa / Cumbia"),
    POP_DANCE("Pop / Dance"),
    HIPHOP_RAP("Hip-Hop / Trap"),
    ROCK_ALTERNATIVE("Rock / Alternativo"),
    REGIONAL_BANDA("Regional / Banda"),
    BALLAD_CHILL("Balada / Chill"),
    GENERAL("Mixto");

    fun isCompatibleWith(other: DjGenreFamily): Boolean {
        if (this == other || this == GENERAL || other == GENERAL) return true
        return when (this) {
            URBANO_REGGAETON -> other in setOf(POP_DANCE, HIPHOP_RAP, ELECTRONIC_CLUB, TROPICAL_LATIN)
            ELECTRONIC_CLUB -> other in setOf(POP_DANCE, URBANO_REGGAETON)
            POP_DANCE -> other in setOf(URBANO_REGGAETON, ELECTRONIC_CLUB, HIPHOP_RAP)
            HIPHOP_RAP -> other in setOf(URBANO_REGGAETON, POP_DANCE)
            TROPICAL_LATIN -> other in setOf(URBANO_REGGAETON, POP_DANCE)
            ROCK_ALTERNATIVE -> other in setOf(POP_DANCE)
            REGIONAL_BANDA -> other in setOf(TROPICAL_LATIN)
            BALLAD_CHILL -> other in setOf(POP_DANCE)
            GENERAL -> true
        }
    }
}

enum class DjMixStyle(val wireName: String, val label: String, val defaultBars: Int) {
    ACAPELLA_DROP("acapella_drop", "🎤 Beatmatch + Bass Swap", 8),
    FAKEOUT_DROP("fakeout_drop", "⚡ Cue Drop al Golpe 1", 4),
    LOOP_PITCH_DROP("loop_pitch_drop", "⚡ Cue Drop al Golpe 1", 4),
    MASHUP_BLEND("mashup_blend", "🎛️ Beatmatch + Bass Swap", 8),
    FILTER_ECHO_OUT("filter_echo_out", "⚡ Cue Drop + Echo Tail", 4),
    BASS_SWAP("bass_swap", "🎛️ Beatmatch + Bass Swap", 4),
    SMOOTH_FADE("smooth_fade", "🌊 Transición Suave", 4);

    companion object {
        fun fromWire(raw: String?): DjMixStyle {
            val clean = raw?.trim().orEmpty()
            return entries.firstOrNull { it.wireName.equals(clean, ignoreCase = true) }
                ?: when {
                    clean.contains("acapella", ignoreCase = true) -> ACAPELLA_DROP
                    clean.contains("fake", ignoreCase = true) -> FAKEOUT_DROP
                    clean.contains("loop", ignoreCase = true) || clean.contains("roll", ignoreCase = true) -> LOOP_PITCH_DROP
                    clean.contains("mash", ignoreCase = true) -> MASHUP_BLEND
                    clean.contains("echo", ignoreCase = true) || clean.contains("filter", ignoreCase = true) || clean.contains("reverb", ignoreCase = true) -> FILTER_ECHO_OUT
                    clean.contains("drop", ignoreCase = true) || clean.contains("cut", ignoreCase = true) -> FAKEOUT_DROP
                    clean.contains("smooth", ignoreCase = true) || clean.contains("fade", ignoreCase = true) -> SMOOTH_FADE
                    else -> BASS_SWAP
                }
        }
    }
}

enum class DjMixIntensity(val label: String) {
    CLUB_PRO("Festival Pro"),
    LONG_MASHUPS("Mashups Locos"),
    GENTLE("Suave")
}

enum class DjLiveFxPad(val label: String, val emoji: String) {
    BASS_KILL("Bass Kill", "🎛️"),
    LOOP_ROLL("Loop 1/4", "🔁"),
    FILTER_SWEEP("Filter+Rev", "🌀"),
    ECHO_WASH("Echo Dub", "🔊"),
    VOCAL_FOCUS("Acapella", "🎤")
}

/**
 * Camelot Wheel harmonic mixing utility (VirtualDJ / Rekordbox / Mixed In Key standard).
 * Format: "1A".."12A" (Minor) and "1B".."12B" (Major).
 */
object CamelotWheel {
    private val REGEX = Regex("^([1-9]|1[0-2])([AB])$")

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

    fun compatibilityScore(keyA: String?, keyB: String?): Float {
        val a = parse(keyA) ?: return 0.72f
        val b = parse(keyB) ?: return 0.72f
        val rawDist = abs(a.first - b.first)
        val wheelDist = min(rawDist, 12 - rawDist)
        val sameMode = a.second == b.second

        return when {
            wheelDist == 0 && sameMode -> 1.00f
            wheelDist == 0 && !sameMode -> 0.94f // Relative Major/Minor (8A <-> 8B)
            wheelDist == 1 && sameMode -> 0.94f  // Perfect 5th / 4th (8A -> 9A / 7A)
            wheelDist == 2 && sameMode -> 0.80f  // Energy Boost (+2, e.g. 8A -> 10A)
            wheelDist == 1 && !sameMode -> 0.74f
            wheelDist == 3 && sameMode -> 0.50f
            else -> 0.18f                        // Clash -> use Fake-Out Drop / Loop Roll / Filter+Echo
        }
    }

    fun isHarmonicMatch(keyA: String?, keyB: String?): Boolean = compatibilityScore(keyA, keyB) >= 0.74f

    fun relationLabel(keyA: String?, keyB: String?): String {
        val a = parse(keyA) ?: return "Armonía automática"
        val b = parse(keyB) ?: return "Armonía automática"
        val rawDist = abs(a.first - b.first)
        val wheelDist = min(rawDist, 12 - rawDist)
        val sameMode = a.second == b.second
        return when {
            wheelDist == 0 && sameMode -> "✨ Misma clave ($keyA)"
            wheelDist == 0 && !sameMode -> "🔄 Relativa ($keyA ↔ $keyB)"
            wheelDist == 1 && sameMode -> "✨ Armónico ($keyA → $keyB)"
            wheelDist == 2 && sameMode -> "🚀 Energy Boost +2 ($keyA → $keyB)"
            wheelDist == 1 -> "✨ Cambio modal ($keyA → $keyB)"
            else -> "🤯 Corte sorpresa ($keyA → $keyB)"
        }
    }
}

@Immutable
data class DjAudioFeatures(
    val songId: String,
    val bpm: Float,
    val beatPhaseMs: Long,
    val dropCueInMs: Long,
    val peakDropMs: Long = 0L,
    val outroStartMs: Long,
    val introVocalStartMs: Long = 8_000L,
    val outroVocalEndMs: Long = 0L,
    val averageEnergy: Float,
    val camelotKey: String? = null,
    val loudnessDb: Float = -13.5f
)

@Immutable
data class DjTrackProfile(
    val songId: String,
    val estimatedBpm: Float,
    val energy: Float,
    val sadnessScore: Float,
    val suggestedCueInMs: Long,
    val suggestedPeakDropMs: Long = 0L,
    val suggestedOutroLeadMs: Long,
    val introVocalStartMs: Long = 8_000L,
    val outroVocalEndMs: Long = 0L,
    val beatPhaseMs: Long = 0L,
    val camelotKey: String? = null,
    val loudnessDb: Float = -13.5f,
    val genreFamily: DjGenreFamily = DjGenreFamily.GENERAL,
    val isAudioAnalyzed: Boolean = false
)

@Immutable
data class DjSetItem(
    val song: Song,
    val estimatedBpm: Float,
    val cueInMs: Long,
    val peakDropMs: Long = 0L,
    val transitionDurationMs: Int,
    val mixStyle: DjMixStyle,
    val energyPhase: DjEnergyPhase = DjEnergyPhase.BUILD_UP,
    val stemPlan: String? = null,
    val wowFactor: String? = null,
    val djComment: String? = null,
    val beatPhaseMs: Long = 0L,
    val outroLeadMs: Long = 10_000L,
    val introVocalStartMs: Long = 8_000L,
    val outroVocalEndMs: Long = 0L,
    val camelotKey: String? = null,
    val loudnessDb: Float = -13.5f,
    val genreFamily: DjGenreFamily = DjGenreFamily.GENERAL,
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
        val voiceEnabled: Boolean = false,
        val beatmatchEnabled: Boolean = true,
        val clubFastPacingEnabled: Boolean = true,
        val mixIntensity: DjMixIntensity = DjMixIntensity.CLUB_PRO,
        val waveNumber: Int = 1,
        val isRefillingWave: Boolean = false
    ) : DjSessionState {
        val currentItem: DjSetItem? get() = setlist.getOrNull(currentIndex)
        val nextItem: DjSetItem? get() = setlist.getOrNull(currentIndex + 1)
    }

    data class Error(val message: String) : DjSessionState
}
