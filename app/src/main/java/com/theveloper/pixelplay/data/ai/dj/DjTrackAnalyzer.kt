package com.theveloper.pixelplay.data.ai.dj

import com.theveloper.pixelplay.data.model.Song
import java.util.Locale
import kotlin.math.abs

/**
 * Pure-local track profiler & harmonic/BPM sequencer for the Personal AI DJ.
 * Works strictly with local library songs (no external streaming catalogs).
 */
object DjTrackAnalyzer {

    private val PARTY_KEYWORDS = setOf(
        "reggaeton", "perreo", "dance", "edm", "house", "techno", "electro", "club",
        "party", "fiesta", "cumbia", "salsa", "merengue", "dembow", "trap", "hip hop",
        "hip-hop", "rap", "pop", "disco", "funk", "remix", "mix", "latin", "urbano",
        "electronic", "dubstep", "drum", "bass", "guaracha", "corrido", "banda", "rock"
    )

    private val SAD_KEYWORDS = setOf(
        "sad", "triste", "ballad", "balada", "acoustic", "acustico", "acústico", "piano",
        "lofi", "lo-fi", "ambient", "slow", "cry", "llor", "dolor", "amor", "desamor",
        "nostalgia", "indie", "folk", "bolero", "romantic", "romántica", "melanchol",
        "heartbreak", "lonely", "soledad", "noche", "rain", "lluvia"
    )

    fun isLocalSong(song: Song): Boolean {
        if (song.telegramFileId != null) return false
        if (song.neteaseId != null) return false
        if (!song.gdriveFileId.isNullOrBlank()) return false
        if (!song.qqMusicMid.isNullOrBlank()) return false
        if (!song.navidromeId.isNullOrBlank()) return false
        if (!song.jellyfinId.isNullOrBlank()) return false
        val uri = song.contentUriString.lowercase(Locale.US)
        if (uri.startsWith("http://") || uri.startsWith("https://") || uri.startsWith("telegram://")) {
            return false
        }
        return song.duration >= 30_000L
    }

    fun profileSong(song: Song): DjTrackProfile {
        val text = "${song.genre.orEmpty()} ${song.title} ${song.album} ${song.displayArtist}".lowercase(Locale.US)
        val partyHits = PARTY_KEYWORDS.count { text.contains(it) }
        val sadHits = SAD_KEYWORDS.count { text.contains(it) }

        val bpm = when {
            text.contains("house") || text.contains("techno") || text.contains("edm") || text.contains("guaracha") -> 126f
            text.contains("reggaeton") || text.contains("perreo") || text.contains("dembow") || text.contains("urbano") -> 96f
            text.contains("cumbia") || text.contains("salsa") -> 108f
            text.contains("trap") || text.contains("hip hop") || text.contains("rap") -> 136f
            text.contains("pop") || text.contains("disco") || text.contains("funk") -> 118f
            text.contains("rock") -> 122f
            sadHits > partyHits -> 78f + (abs(song.id.hashCode()) % 18)
            partyHits > 0 -> 110f + (abs(song.id.hashCode()) % 20)
            else -> 94f + (abs(song.id.hashCode()) % 26)
        }

        val energy = when {
            partyHits >= 2 -> 0.90f
            partyHits == 1 && sadHits == 0 -> 0.78f
            sadHits >= 2 -> 0.22f
            sadHits == 1 && partyHits == 0 -> 0.34f
            else -> 0.55f + ((abs(song.id.hashCode()) % 20) - 10) / 100f
        }.coerceIn(0.1f, 0.98f)

        val sadness = when {
            sadHits >= 2 -> 0.92f
            sadHits == 1 -> 0.72f
            partyHits >= 1 -> 0.15f
            else -> (1f - energy).coerceIn(0.1f, 0.8f)
        }

        val introSkipMs = if (song.duration > 120_000L) 6_000L else 0L
        val outroLeadMs = if (song.duration > 90_000L) 12_000L else 6_000L

        return DjTrackProfile(
            songId = song.id,
            estimatedBpm = bpm,
            energy = energy,
            sadnessScore = sadness,
            suggestedCueInMs = introSkipMs,
            suggestedOutroLeadMs = outroLeadMs
        )
    }

    fun scoreForMood(profile: DjTrackProfile, mood: DjMood): Float {
        return when (mood) {
            DjMood.PARTY -> (profile.energy * 0.75f) + ((1f - profile.sadnessScore) * 0.25f)
            DjMood.SAD -> (profile.sadnessScore * 0.75f) + ((1f - profile.energy) * 0.25f)
            DjMood.CHILL -> {
                val distFromMid = abs(profile.energy - 0.55f)
                (1f - distFromMid * 1.4f).coerceIn(0.1f, 1f)
            }
        }
    }

    /**
     * Computes a safe tempo-matching playback speed ratio so [incomingBpm] matches [outgoingBpm]
     * without distorting vocals (clamped to +-7%, and handles half/double-time BPM automatically).
     */
    fun computeBeatmatchRatio(outgoingBpm: Float, incomingBpm: Float): Float {
        if (outgoingBpm <= 0f || incomingBpm <= 0f) return 1.0f
        val candidates = listOf(
            outgoingBpm / incomingBpm,
            (outgoingBpm * 2f) / incomingBpm,
            outgoingBpm / (incomingBpm * 2f)
        )
        val best = candidates.minByOrNull { abs(it - 1.0f) } ?: 1.0f
        return best.coerceIn(0.93f, 1.07f)
    }

    /**
     * Builds an offline beatmatched/energy-sequenced DJ setlist strictly from local songs.
     */
    fun buildOfflineDjSetlist(
        allSongs: List<Song>,
        mood: DjMood,
        maxTracks: Int = 18
    ): List<DjSetItem> {
        val localSongs = allSongs.filter(::isLocalSong)
        if (localSongs.isEmpty()) return emptyList()

        val scored = localSongs
            .map { song ->
                val profile = profileSong(song)
                Triple(song, profile, scoreForMood(profile, mood))
            }
            .sortedByDescending { it.third }
            .take((maxTracks * 2).coerceAtLeast(maxTracks))
            .shuffled()
            .take(maxTracks)

        // Smooth BPM progression so consecutive tracks beatmatch cleanly
        val ordered = when (mood) {
            DjMood.PARTY -> scored.sortedBy { it.second.estimatedBpm }
            DjMood.SAD -> scored.sortedByDescending { it.second.sadnessScore }
            DjMood.CHILL -> scored.sortedBy { it.second.energy }
        }

        return ordered.mapIndexed { idx, (song, profile, _) ->
            val cueIn = when (mood) {
                DjMood.PARTY -> if (idx == 0) 0L else profile.suggestedCueInMs
                DjMood.SAD -> 0L // Preserve emotional intros
                DjMood.CHILL -> if (idx == 0) 0L else (profile.suggestedCueInMs / 2L)
            }
            val comment = when (idx) {
                0 -> when (mood) {
                    DjMood.PARTY -> "¡Arrancamos la fiesta con ${song.title} de ${song.displayArtist}!"
                    DjMood.SAD -> "Bajamos las luces... empezamos con ${song.title} de ${song.displayArtist}."
                    DjMood.CHILL -> "Fluyendo suave con tu música local: ${song.title} de ${song.displayArtist}."
                }
                else -> if (idx % 4 == 0) {
                    when (mood) {
                        DjMood.PARTY -> "¡No paramos! Mezclando ahora con ${song.title}."
                        DjMood.SAD -> "Seguimos en el mood con ${song.title} de ${song.displayArtist}."
                        DjMood.CHILL -> "Cambio de ritmo suave: entra ${song.title}."
                    }
                } else null
            }
            DjSetItem(
                song = song,
                estimatedBpm = profile.estimatedBpm,
                cueInMs = cueIn,
                transitionDurationMs = mood.defaultTransitionMs,
                mixStyle = mood.defaultMixStyle,
                djComment = comment
            )
        }
    }
}
