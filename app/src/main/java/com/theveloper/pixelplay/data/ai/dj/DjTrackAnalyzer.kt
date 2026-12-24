package com.theveloper.pixelplay.data.ai.dj

import com.theveloper.pixelplay.data.model.Song
import java.util.Locale
import kotlin.math.abs
import kotlin.random.Random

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

    fun profileSong(song: Song, audioFeatures: DjAudioFeatures? = null): DjTrackProfile {
        val text = "${song.genre.orEmpty()} ${song.title} ${song.album} ${song.displayArtist}".lowercase(Locale.US)
        val partyHits = PARTY_KEYWORDS.count { text.contains(it) }
        val sadHits = SAD_KEYWORDS.count { text.contains(it) }

        val heuristicBpm = when {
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

        val heuristicEnergy = when {
            partyHits >= 2 -> 0.90f
            partyHits == 1 && sadHits == 0 -> 0.78f
            sadHits >= 2 -> 0.22f
            sadHits == 1 && partyHits == 0 -> 0.34f
            else -> 0.55f + ((abs(song.id.hashCode()) % 20) - 10) / 100f
        }.coerceIn(0.1f, 0.98f)

        val energy = if (audioFeatures != null) {
            (audioFeatures.averageEnergy * 0.65f + heuristicEnergy * 0.35f).coerceIn(0.1f, 0.98f)
        } else {
            heuristicEnergy
        }

        val sadness = when {
            sadHits >= 2 -> 0.92f
            sadHits == 1 -> 0.72f
            partyHits >= 1 -> 0.15f
            else -> (1f - energy).coerceIn(0.1f, 0.8f)
        }

        val introSkipMs = audioFeatures?.dropCueInMs ?: if (song.duration > 120_000L) 6_000L else 0L
        val outroLeadMs = if (audioFeatures != null) {
            (song.duration - audioFeatures.outroStartMs).coerceIn(8_000L, 26_000L)
        } else {
            if (song.duration > 90_000L) 15_000L else 8_000L
        }

        return DjTrackProfile(
            songId = song.id,
            estimatedBpm = audioFeatures?.bpm ?: heuristicBpm,
            energy = energy,
            sadnessScore = sadness,
            suggestedCueInMs = introSkipMs,
            suggestedOutroLeadMs = outroLeadMs,
            beatPhaseMs = audioFeatures?.beatPhaseMs ?: 0L,
            isAudioAnalyzed = audioFeatures != null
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
     * Selects a dynamic DJ transition style & duration based on mood, intensity, and BPM proximity.
     */
    fun chooseDynamicMixStyle(
        mood: DjMood,
        intensity: DjMixIntensity,
        outgoingBpm: Float,
        incomingBpm: Float,
        trackIndex: Int
    ): Pair<DjMixStyle, Int> {
        if (mood == DjMood.SAD || intensity == DjMixIntensity.GENTLE) {
            return if (trackIndex % 3 == 0) {
                DjMixStyle.FILTER_ECHO_OUT to 9_500
            } else {
                DjMixStyle.SMOOTH_FADE to 9_000
            }
        }

        val bpmDelta = abs(outgoingBpm - incomingBpm)
        val canLongMashup = bpmDelta <= 10f || abs(outgoingBpm * 2f - incomingBpm) <= 12f

        return when (intensity) {
            DjMixIntensity.LONG_MASHUPS -> when {
                canLongMashup && trackIndex % 3 != 2 -> DjMixStyle.MASHUP_BLEND to 16_000
                trackIndex % 4 == 3 -> DjMixStyle.FILTER_ECHO_OUT to 11_000
                else -> DjMixStyle.MASHUP_BLEND to 14_000
            }
            DjMixIntensity.CLUB_PRO -> when (mood) {
                DjMood.PARTY -> when (trackIndex % 4) {
                    0 -> if (canLongMashup) DjMixStyle.MASHUP_BLEND to 14_500 else DjMixStyle.BASS_SWAP to 10_500
                    1 -> DjMixStyle.FILTER_ECHO_OUT to 10_000
                    2 -> DjMixStyle.BASS_SWAP to 11_000
                    else -> if (bpmDelta > 14f) DjMixStyle.DROP_CUT to 5_200 else DjMixStyle.MASHUP_BLEND to 13_500
                }
                DjMood.CHILL -> when (trackIndex % 3) {
                    0 -> DjMixStyle.MASHUP_BLEND to 13_000
                    1 -> DjMixStyle.BASS_SWAP to 10_500
                    else -> DjMixStyle.FILTER_ECHO_OUT to 10_000
                }
                DjMood.SAD -> DjMixStyle.SMOOTH_FADE to 9_000
            }
            DjMixIntensity.GENTLE -> DjMixStyle.SMOOTH_FADE to 9_000
        }
    }

    /**
     * Builds an offline beatmatched/energy-sequenced DJ setlist strictly from local songs,
     * excluding recently played songs whenever the library has enough fresh tracks.
     */
    fun buildOfflineDjSetlist(
        allSongs: List<Song>,
        mood: DjMood,
        maxTracks: Int = 16,
        excludeSongIds: Set<String> = emptySet(),
        anchorBpm: Float? = null,
        intensity: DjMixIntensity = DjMixIntensity.CLUB_PRO,
        cachedFeatures: Map<String, DjAudioFeatures> = emptyMap(),
        random: Random = Random.Default
    ): List<DjSetItem> {
        val localSongs = allSongs.filter(::isLocalSong)
        if (localSongs.isEmpty()) return emptyList()

        val freshPool = localSongs.filter { it.id !in excludeSongIds }
        val workingPool = if (freshPool.size >= minOf(6, localSongs.size)) freshPool else localSongs

        val scored = workingPool.map { song ->
            val profile = profileSong(song, cachedFeatures[song.id])
            // Add gentle random jitter so consecutive sessions always feel fresh
            val jitter = random.nextFloat() * 0.24f
            Triple(song, profile, scoreForMood(profile, mood) + jitter)
        }.sortedByDescending { it.third }

        // Blend 70% top mood picks + 30% fresh catalog exploration
        val primaryCount = (maxTracks * 2).coerceAtMost(scored.size)
        val topSlice = scored.take(primaryCount).shuffled(random)
        val extraSlice = if (scored.size > primaryCount) {
            scored.drop(primaryCount).shuffled(random).take((maxTracks / 3).coerceAtLeast(2))
        } else {
            emptyList()
        }

        val picked = (topSlice.take((maxTracks * 0.75f).toInt().coerceAtLeast(1)) + extraSlice)
            .distinctBy { it.first.id }
            .take(maxTracks)
            .let { list ->
                if (list.size < maxTracks) {
                    (list + topSlice).distinctBy { it.first.id }.take(maxTracks)
                } else list
            }

        // Smooth harmonic/BPM wave progression (or nearest-neighbor chain starting from anchorBpm)
        val ordered = if (anchorBpm != null && picked.size > 2) {
            val remaining = picked.toMutableList()
            val chain = ArrayList<Triple<Song, DjTrackProfile, Float>>(picked.size)
            var currentBpm: Float = anchorBpm
            while (remaining.isNotEmpty()) {
                val nextIdx = remaining.indices.minByOrNull { idx ->
                    abs(remaining[idx].second.estimatedBpm - currentBpm)
                } ?: 0
                val chosen = remaining.removeAt(nextIdx)
                chain.add(chosen)
                currentBpm = chosen.second.estimatedBpm
            }
            chain
        } else {
            when (mood) {
                DjMood.PARTY -> picked.sortedBy { it.second.estimatedBpm }
                DjMood.SAD -> picked.sortedByDescending { it.second.sadnessScore }
                DjMood.CHILL -> picked.sortedBy { it.second.energy }
            }
        }

        return ordered.mapIndexed { idx, (song, profile, _) ->
            val prevBpm = if (idx == 0) (anchorBpm ?: profile.estimatedBpm) else ordered[idx - 1].second.estimatedBpm
            val (mixStyle, transitionMs) = chooseDynamicMixStyle(
                mood = mood,
                intensity = intensity,
                outgoingBpm = prevBpm,
                incomingBpm = profile.estimatedBpm,
                trackIndex = idx
            )
            val cueIn = when (mood) {
                DjMood.PARTY -> if (idx == 0 && anchorBpm == null) 0L else profile.suggestedCueInMs
                DjMood.SAD -> 0L // Preserve emotional intros
                DjMood.CHILL -> if (idx == 0 && anchorBpm == null) 0L else (profile.suggestedCueInMs / 2L)
            }
            val comment = when (idx) {
                0 -> when (mood) {
                    DjMood.PARTY -> if (anchorBpm != null) "¡Nueva tanda sin parar! Entra ${song.title} de ${song.displayArtist}." else "¡Arrancamos la fiesta con ${song.title} de ${song.displayArtist}!"
                    DjMood.SAD -> "Bajamos las luces... suena ${song.title} de ${song.displayArtist}."
                    DjMood.CHILL -> "Fluyendo sin cortes con ${song.title} de ${song.displayArtist}."
                }
                else -> if (idx % 4 == 0) {
                    when (mixStyle) {
                        DjMixStyle.MASHUP_BLEND -> "¡Mashup en vivo! Montando ${song.title} encima del ritmo."
                        DjMixStyle.FILTER_ECHO_OUT -> "Subimos el filtro y entra ${song.title} de ${song.displayArtist}."
                        DjMixStyle.DROP_CUT -> "¡Al drop directo con ${song.title}!"
                        else -> "Seguimos mezclando ahora con ${song.title}."
                    }
                } else null
            }
            DjSetItem(
                song = song,
                estimatedBpm = profile.estimatedBpm,
                cueInMs = cueIn,
                transitionDurationMs = transitionMs,
                mixStyle = mixStyle,
                djComment = comment,
                beatPhaseMs = profile.beatPhaseMs,
                outroLeadMs = profile.suggestedOutroLeadMs,
                isAudioAnalyzed = profile.isAudioAnalyzed
            )
        }
    }
}
