package com.theveloper.pixelplay.data.ai.dj

import com.theveloper.pixelplay.data.model.Song
import java.util.Locale
import kotlin.math.abs
import kotlin.random.Random

/**
 * Pure-local track profiler & harmonic Camelot + Energy-Arc sequencer for the Elite Festival DJ.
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
        val peakDropMs = audioFeatures?.peakDropMs?.takeIf { it > 0L }
            ?: (song.duration * 26L / 100L).coerceIn(12_000L, 48_000L)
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
            suggestedPeakDropMs = peakDropMs,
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

    fun defaultStemPlanFor(style: DjMixStyle): String = when (style) {
        DjMixStyle.ACAPELLA_DROP -> "Solo Vocal Track A + Drop/Base Track B"
        DjMixStyle.FAKEOUT_DROP -> "Build-Up + Riser Track A → Drop Sorpresa Track B"
        DjMixStyle.LOOP_PITCH_DROP -> "Loop Roll 1/2→1/4→1/8 Track A → Drop Track B"
        DjMixStyle.MASHUP_BLEND -> "Mid/Side Vocal A sobre Base Estéreo B"
        DjMixStyle.FILTER_ECHO_OUT -> "HPF + Reverb Wash + Echo Out A → Base B"
        DjMixStyle.BASS_SWAP -> "3-Band Isolator + Bass Swap en Compás 3"
        DjMixStyle.SMOOTH_FADE -> "Respiro emocional / transición limpia"
    }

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
        val tempoClose = bpmDelta <= 12f || abs(outgoingBpm * 2f - incomingBpm) <= 14f
        val harmonicScore = CamelotWheel.compatibilityScore(outgoingKey, incomingKey)
        val harmonicClash = outgoingKey != null && incomingKey != null && harmonicScore < 0.45f

        // On harsh key clash or huge BPM jump: unleash Fake-Out Drop or Loop Roll!
        if (harmonicClash || bpmDelta > 18f) {
            return when (trackIndex % 3) {
                0 -> DjMixStyle.FAKEOUT_DROP to 8_000
                1 -> DjMixStyle.LOOP_PITCH_DROP to 7_500
                else -> DjMixStyle.FILTER_ECHO_OUT to 9_500
            }
        }

        return when (intensity) {
            DjMixIntensity.LONG_MASHUPS -> when (trackIndex % 5) {
                0 -> DjMixStyle.ACAPELLA_DROP to 16_000
                1 -> DjMixStyle.MASHUP_BLEND to 16_000
                2 -> DjMixStyle.LOOP_PITCH_DROP to 8_000
                3 -> DjMixStyle.ACAPELLA_DROP to 15_500
                else -> DjMixStyle.FAKEOUT_DROP to 8_500
            }
            DjMixIntensity.CLUB_PRO -> when (mood) {
                DjMood.PARTY -> when (trackIndex % 6) {
                    0 -> if (tempoClose) DjMixStyle.ACAPELLA_DROP to 15_500 else DjMixStyle.FAKEOUT_DROP to 8_000
                    1 -> DjMixStyle.LOOP_PITCH_DROP to 8_000
                    2 -> if (tempoClose) DjMixStyle.MASHUP_BLEND to 15_000 else DjMixStyle.FILTER_ECHO_OUT to 10_000
                    3 -> DjMixStyle.FAKEOUT_DROP to 8_000
                    4 -> DjMixStyle.BASS_SWAP to 10_500
                    else -> DjMixStyle.FILTER_ECHO_OUT to 10_000
                }
                DjMood.CHILL -> when (trackIndex % 4) {
                    0 -> DjMixStyle.MASHUP_BLEND to 14_500
                    1 -> DjMixStyle.FILTER_ECHO_OUT to 10_500
                    2 -> DjMixStyle.ACAPELLA_DROP to 14_500
                    else -> DjMixStyle.BASS_SWAP to 10_500
                }
                DjMood.SAD -> DjMixStyle.SMOOTH_FADE to 9_000
            }
            DjMixIntensity.GENTLE -> DjMixStyle.SMOOTH_FADE to 9_000
        }
    }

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

        // Harmonic Camelot + Energy-Curve sequencing (Warm-Up -> Build-Up -> Peak Time -> Cooldown -> Peak)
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
                // Warm-up opener: moderate energy (~0.62) instead of blowing peak banger at Track 1!
                when (mood) {
                    DjMood.PARTY -> remaining.indices.minByOrNull { abs(remaining[it].second.energy - 0.65f) } ?: 0
                    DjMood.SAD -> remaining.indices.maxByOrNull { remaining[it].second.sadnessScore } ?: 0
                    DjMood.CHILL -> remaining.indices.minByOrNull { abs(remaining[it].second.energy - 0.50f) } ?: 0
                }
            }
            var current = remaining.removeAt(firstIdx)
            chain.add(current)

            while (remaining.isNotEmpty()) {
                val targetPhase = DjEnergyPhase.forTrackPosition(chain.size, mood)
                val targetEnergy = when (targetPhase) {
                    DjEnergyPhase.WARM_UP -> 0.62f
                    DjEnergyPhase.BUILD_UP -> 0.78f
                    DjEnergyPhase.PEAK_TIME -> 0.94f
                    DjEnergyPhase.COOLDOWN -> 0.52f
                }
                val curBpm = current.second.estimatedBpm
                val curKey = current.second.camelotKey
                val curArtist = current.first.displayArtist
                val nextIdx = remaining.indices.minByOrNull { idx ->
                    val candidate = remaining[idx]
                    val bpmCost = abs(candidate.second.estimatedBpm - curBpm) / 22f
                    val keyPenalty = (1f - CamelotWheel.compatibilityScore(curKey, candidate.second.camelotKey)) * 1.8f
                    val energyCost = abs(candidate.second.energy - targetEnergy) * 1.1f
                    val sameArtistPenalty = if (candidate.first.displayArtist == curArtist) 1.0f else 0f
                    bpmCost + keyPenalty + energyCost + sameArtistPenalty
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
            val phase = DjEnergyPhase.forTrackPosition(idx, mood)
            val cueIn = when (mood) {
                DjMood.SAD -> 0L
                else -> if (idx == 0 && anchorBpm == null) 0L else profile.suggestedCueInMs
            }
            DjSetItem(
                song = song,
                estimatedBpm = profile.estimatedBpm,
                cueInMs = cueIn,
                peakDropMs = profile.suggestedPeakDropMs,
                transitionDurationMs = transitionMs,
                mixStyle = mixStyle,
                energyPhase = phase,
                stemPlan = defaultStemPlanFor(mixStyle),
                wowFactor = "${phase.emoji} ${phase.label} · ${CamelotWheel.relationLabel(prevKey, profile.camelotKey)}",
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
