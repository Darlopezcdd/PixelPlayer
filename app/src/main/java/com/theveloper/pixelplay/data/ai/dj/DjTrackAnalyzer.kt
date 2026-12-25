package com.theveloper.pixelplay.data.ai.dj

import com.theveloper.pixelplay.data.model.Song
import java.util.Locale
import kotlin.math.abs
import kotlin.random.Random

/**
 * Pure-local track profiler & harmonic Camelot + BPM sequencer for the Personal AI DJ.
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

        val introSkipMs = audioFeatures?.dropCueInMs ?: if (song.duration > 120_000L) 10_000L else 0L
        val outroLeadMs = if (audioFeatures != null) {
            (song.duration - audioFeatures.outroStartMs).coerceIn(8_000L, 26_000L)
        } else {
            if (song.duration > 90_000L) 16_000L else 8_000L
        }

        return DjTrackProfile(
            songId = song.id,
            estimatedBpm = audioFeatures?.bpm ?: heuristicBpm,
            energy = energy,
            sadnessScore = sadness,
            suggestedCueInMs = introSkipMs,
            suggestedOutroLeadMs = outroLeadMs,
            beatPhaseMs = audioFeatures?.beatPhaseMs ?: 0L,
            camelotKey = audioFeatures?.camelotKey,
            loudnessDb = audioFeatures?.loudnessDb ?: -13.5f,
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
     * Selects a pro club DJ transition style & bar-aware duration based on mood, intensity,
     * BPM proximity, and Camelot harmonic compatibility.
     */
    fun chooseDynamicMixStyle(
        mood: DjMood,
        intensity: DjMixIntensity,
        outgoingBpm: Float,
        incomingBpm: Float,
        trackIndex: Int,
        outgoingKey: String? = null,
        incomingKey: String? = null
    ): Pair<DjMixStyle, Int> {
        if (mood == DjMood.SAD || intensity == DjMixIntensity.GENTLE) {
            return if (trackIndex % 3 == 0) {
                DjMixStyle.FILTER_ECHO_OUT to 9_500
            } else {
                DjMixStyle.SMOOTH_FADE to 9_000
            }
        }

        val bpmDelta = abs(outgoingBpm - incomingBpm)
        val tempoClose = bpmDelta <= 11f || abs(outgoingBpm * 2f - incomingBpm) <= 13f
        val harmonicScore = CamelotWheel.compatibilityScore(outgoingKey, incomingKey)
        val harmonicClash = outgoingKey != null && incomingKey != null && harmonicScore < 0.45f

        // Never force a long melodic mashup across a harsh key clash — use Pioneer Filter+Echo or Drop Cut!
        if (harmonicClash) {
            return if (mood == DjMood.PARTY && trackIndex % 2 == 0) {
                DjMixStyle.DROP_CUT to 5_000
            } else {
                DjMixStyle.FILTER_ECHO_OUT to 10_000
            }
        }

        return when (intensity) {
            DjMixIntensity.LONG_MASHUPS -> when {
                tempoClose && trackIndex % 4 != 3 -> DjMixStyle.MASHUP_BLEND to 16_000
                trackIndex % 4 == 3 -> DjMixStyle.FILTER_ECHO_OUT to 11_000
                else -> DjMixStyle.MASHUP_BLEND to 14_500
            }
            DjMixIntensity.CLUB_PRO -> when (mood) {
                DjMood.PARTY -> when (trackIndex % 4) {
                    0 -> if (tempoClose) DjMixStyle.MASHUP_BLEND to 15_000 else DjMixStyle.FILTER_ECHO_OUT to 10_000
                    1 -> DjMixStyle.FILTER_ECHO_OUT to 10_000
                    2 -> DjMixStyle.BASS_SWAP to 11_000
                    else -> if (bpmDelta > 13f) DjMixStyle.DROP_CUT to 5_000 else DjMixStyle.MASHUP_BLEND to 14_500
                }
                DjMood.CHILL -> when (trackIndex % 3) {
                    0 -> if (tempoClose) DjMixStyle.MASHUP_BLEND to 14_000 else DjMixStyle.BASS_SWAP to 11_000
                    1 -> DjMixStyle.BASS_SWAP to 11_000
                    else -> DjMixStyle.FILTER_ECHO_OUT to 10_500
                }
                DjMood.SAD -> DjMixStyle.SMOOTH_FADE to 9_000
            }
            DjMixIntensity.GENTLE -> DjMixStyle.SMOOTH_FADE to 9_000
        }
    }

    /**
     * Builds an offline Camelot-harmonic + BPM-sequenced DJ setlist strictly from local songs,
     * excluding recently played songs whenever the library has enough fresh tracks.
     */
    fun buildOfflineDjSetlist(
        allSongs: List<Song>,
        mood: DjMood,
        maxTracks: Int = 16,
        excludeSongIds: Set<String> = emptySet(),
        anchorBpm: Float? = null,
        anchorKey: String? = null,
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
            val jitter = random.nextFloat() * 0.24f
            val raw = scoreForMood(profile, mood) + jitter
            Triple(song, profile, if (raw.isFinite()) raw else 0f)
        }.sortedByDescending { it.third }

        val primaryCount = (maxTracks * 2).coerceAtMost(scored.size)
        val topSlice = scored.take(primaryCount).shuffled(random)
        val topIds = topSlice.take((maxTracks * 0.75f).toInt().coerceAtLeast(1)).mapTo(HashSet()) { it.first.id }
        val extraSlice = scored.filter { it.first.id !in topIds }.shuffled(random)
            .take((maxTracks / 3).coerceAtLeast(2))

        val picked = (topSlice.take((maxTracks * 0.75f).toInt().coerceAtLeast(1)) + extraSlice)
            .distinctBy { it.first.id }
            .take(maxTracks)
            .let { list ->
                if (list.size < maxTracks) {
                    (list + topSlice).distinctBy { it.first.id }.take(maxTracks)
                } else list
            }

        // Greedy Harmonic (Camelot Key) + BPM chain for seamless VirtualDJ-grade flow
        val ordered = if (picked.size > 2) {
            val remaining = picked.toMutableList()
            val chain = ArrayList<Triple<Song, DjTrackProfile, Float>>(picked.size)
            val firstIdx = if (anchorBpm != null) {
                remaining.indices.minByOrNull { idx ->
                    val p = remaining[idx].second
                    val bpmCost = abs(p.estimatedBpm - anchorBpm) / 25f
                    val keyPenalty = 1f - CamelotWheel.compatibilityScore(anchorKey, p.camelotKey)
                    bpmCost + keyPenalty * 1.6f
                } ?: 0
            } else {
                when (mood) {
                    DjMood.PARTY -> remaining.indices.minByOrNull { remaining[it].second.estimatedBpm } ?: 0
                    DjMood.SAD -> remaining.indices.maxByOrNull { remaining[it].second.sadnessScore } ?: 0
                    DjMood.CHILL -> remaining.indices.minByOrNull { remaining[it].second.energy } ?: 0
                }
            }
            var current = remaining.removeAt(firstIdx)
            chain.add(current)

            while (remaining.isNotEmpty()) {
                val curBpm = current.second.estimatedBpm
                val curKey = current.second.camelotKey
                val curArtist = current.first.displayArtist
                val nextIdx = remaining.indices.minByOrNull { idx ->
                    val candidate = remaining[idx]
                    val bpmCost = abs(candidate.second.estimatedBpm - curBpm) / 20f
                    val keyPenalty = (1f - CamelotWheel.compatibilityScore(curKey, candidate.second.camelotKey)) * 1.8f
                    val sameArtistPenalty = if (candidate.first.displayArtist == curArtist) 0.9f else 0f
                    bpmCost + keyPenalty + sameArtistPenalty
                } ?: 0
                current = remaining.removeAt(nextIdx)
                chain.add(current)
            }
            chain
        } else {
            picked
        }

        return ordered.mapIndexed { idx, (song, profile, _) ->
            val prevProfile = if (idx == 0) null else ordered[idx - 1].second
            val prevBpm = prevProfile?.estimatedBpm ?: anchorBpm ?: profile.estimatedBpm
            val prevKey = prevProfile?.camelotKey ?: anchorKey
            val (mixStyle, transitionMs) = chooseDynamicMixStyle(
                mood = mood,
                intensity = intensity,
                outgoingBpm = prevBpm,
                incomingBpm = profile.estimatedBpm,
                trackIndex = idx,
                outgoingKey = prevKey,
                incomingKey = profile.camelotKey
            )
            val cueIn = when (mood) {
                DjMood.PARTY -> if (idx == 0 && anchorBpm == null) 0L else profile.suggestedCueInMs
                DjMood.SAD -> 0L
                DjMood.CHILL -> if (idx == 0 && anchorBpm == null) 0L else (profile.suggestedCueInMs / 2L)
            }
            DjSetItem(
                song = song,
                estimatedBpm = profile.estimatedBpm,
                cueInMs = cueIn,
                transitionDurationMs = transitionMs,
                mixStyle = mixStyle,
                djComment = null,
                beatPhaseMs = profile.beatPhaseMs,
                outroLeadMs = profile.suggestedOutroLeadMs,
                camelotKey = profile.camelotKey,
                loudnessDb = profile.loudnessDb,
                isAudioAnalyzed = profile.isAudioAnalyzed
            )
        }
    }
}
