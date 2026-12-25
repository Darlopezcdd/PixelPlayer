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

    private val URBANO_KEYWORDS = setOf(
        "reggaeton", "reggaetón", "perreo", "dembow", "urbano", "latin urban", "trap latino",
        "bad bunny", "ozuna", "j balvin", "daddy yankee", "karol g", "feid", "rauw", "maluma",
        "anuel", "wisin", "yandel", "don omar", "nicky jam", "arcangel", "arcángel", "myke towers",
        "sech", "chencho", "plan b", "tego", "farruko", "jhayco", "jhay cortez", "mora", "quevedo",
        "tainy", "eladio", "ryan castro", "blessd", "cris mj", "floyymenor", "natti natasha", "becky g"
    )

    private val ELECTRONIC_KEYWORDS = setOf(
        "house", "tech house", "tech-house", "techno", "edm", "guaracha", "electro", "electronic",
        "club", "afro house", "afro-house", "deep house", "progressive", "trance", "dubstep",
        "drum and bass", "dnb", "dance", "remix", "tiesto", "tiësto", "david guetta", "calvin harris",
        "martin garrix", "alesso", "avicii", "skrillex", "fisher", "fred again", "peggy gou",
        "bizarrap", "marshmello", "diplo", "alan walker", "kygo", "afrojack", "hardwell", "armin"
    )

    private val TROPICAL_KEYWORDS = setOf(
        "salsa", "cumbia", "merengue", "bachata", "vallenato", "tropical", "chicha",
        "romeo santos", "aventura", "marc anthony", "grupo niche", "hector lavoe", "willie colon",
        "gilberto santa rosa", "elvis crespo", "carlos vives", "los angeles azules", "sonora"
    )

    private val POP_DANCE_KEYWORDS = setOf(
        "pop", "disco", "funk", "synthpop", "dance pop", "dua lipa", "the weeknd", "bruno mars",
        "rihanna", "shakira", "lady gaga", "katy perry", "taylor swift", "michael jackson",
        "daft punk", "maroon 5", "coldplay", "doja cat", "ariana grande", "justin bieber"
    )

    private val HIPHOP_KEYWORDS = setOf(
        "hip hop", "hip-hop", "rap", "trap", "r&b", "rnb", "drill", "boom bap",
        "drake", "kendrick", "travis scott", "eminem", "kanye", "50 cent", "snoop", "2pac",
        "future", "metro boomin", "post malone", "playboi", "lil baby", "nicki minaj", "cardi b"
    )

    private val ROCK_KEYWORDS = setOf(
        "rock", "punk", "metal", "grunge", "hard rock", "alt rock", "alternative",
        "soda stereo", "enanitos verdes", "heroes del silencio", "mana", "maná", "caifanes",
        "queen", "ac/dc", "nirvana", "metallica", "linkin park", "guns n", "red hot", "green day"
    )

    private val REGIONAL_KEYWORDS = setOf(
        "corrido", "banda", "norteño", "norteno", "ranchera", "mariachi", "sierreño", "regional",
        "peso pluma", "natanael", "junior h", "fuerza regida", "carin leon", "grupo frontera",
        "christian nodal", "vicente fernandez", "calibre 50", "julion"
    )

    private val PARTY_KEYWORDS = URBANO_KEYWORDS + ELECTRONIC_KEYWORDS + TROPICAL_KEYWORDS + POP_DANCE_KEYWORDS + HIPHOP_KEYWORDS

    private val SAD_KEYWORDS = setOf(
        "sad", "triste", "ballad", "balada", "acoustic", "acustico", "acústico", "piano",
        "lofi", "lo-fi", "ambient", "slow", "cry", "llor", "dolor", "amor", "desamor",
        "nostalgia", "indie", "folk", "bolero", "romantic", "romántica", "melanchol",
        "heartbreak", "lonely", "soledad", "noche", "rain", "lluvia"
    )

    fun classifyGenreFamily(song: Song, audioFeatures: DjAudioFeatures? = null): DjGenreFamily {
        val text = "${song.genre.orEmpty()} ${song.displayArtist} ${song.title} ${song.album}".lowercase(Locale.US)
        val counts = listOf(
            DjGenreFamily.URBANO_REGGAETON to URBANO_KEYWORDS.count { text.contains(it) },
            DjGenreFamily.ELECTRONIC_CLUB to ELECTRONIC_KEYWORDS.count { text.contains(it) },
            DjGenreFamily.TROPICAL_LATIN to TROPICAL_KEYWORDS.count { text.contains(it) },
            DjGenreFamily.HIPHOP_RAP to HIPHOP_KEYWORDS.count { text.contains(it) },
            DjGenreFamily.ROCK_ALTERNATIVE to ROCK_KEYWORDS.count { text.contains(it) },
            DjGenreFamily.REGIONAL_BANDA to REGIONAL_KEYWORDS.count { text.contains(it) },
            DjGenreFamily.POP_DANCE to POP_DANCE_KEYWORDS.count { text.contains(it) },
            DjGenreFamily.BALLAD_CHILL to SAD_KEYWORDS.count { text.contains(it) }
        )
        val best = counts.maxByOrNull { it.second }
        if (best != null && best.second > 0) return best.first

        // Fallback to real analyzed BPM + energy when tags are missing
        val bpm = audioFeatures?.bpm
        if (bpm != null) {
            return when {
                bpm <= 82f && audioFeatures.averageEnergy < 0.45f -> DjGenreFamily.BALLAD_CHILL
                bpm in 86f..104f -> DjGenreFamily.URBANO_REGGAETON
                bpm in 118f..134f && audioFeatures.averageEnergy >= 0.58f -> DjGenreFamily.ELECTRONIC_CLUB
                bpm in 105f..117f -> DjGenreFamily.POP_DANCE
                else -> DjGenreFamily.GENERAL
            }
        }
        return DjGenreFamily.GENERAL
    }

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
        val family = classifyGenreFamily(song, audioFeatures)
        val partyHits = PARTY_KEYWORDS.count { text.contains(it) }
        val sadHits = SAD_KEYWORDS.count { text.contains(it) }

        val heuristicBpm = when (family) {
            DjGenreFamily.ELECTRONIC_CLUB -> 126f
            DjGenreFamily.URBANO_REGGAETON -> 96f
            DjGenreFamily.TROPICAL_LATIN -> 108f
            DjGenreFamily.HIPHOP_RAP -> 134f
            DjGenreFamily.POP_DANCE -> 118f
            DjGenreFamily.ROCK_ALTERNATIVE -> 122f
            DjGenreFamily.REGIONAL_BANDA -> 112f
            DjGenreFamily.BALLAD_CHILL -> 78f + (abs(song.id.hashCode()) % 16)
            DjGenreFamily.GENERAL -> 96f + (abs(song.id.hashCode()) % 24)
        }

        val heuristicEnergy = when {
            family == DjGenreFamily.BALLAD_CHILL || sadHits >= 2 -> 0.24f
            family == DjGenreFamily.ELECTRONIC_CLUB || family == DjGenreFamily.URBANO_REGGAETON -> 0.86f
            family == DjGenreFamily.TROPICAL_LATIN || family == DjGenreFamily.POP_DANCE || family == DjGenreFamily.HIPHOP_RAP -> 0.78f
            partyHits >= 2 -> 0.88f
            sadHits == 1 && partyHits == 0 -> 0.34f
            else -> 0.56f + ((abs(song.id.hashCode()) % 18) - 9) / 100f
        }.coerceIn(0.1f, 0.98f)

        val energy = if (audioFeatures != null) {
            (audioFeatures.averageEnergy * 0.65f + heuristicEnergy * 0.35f).coerceIn(0.1f, 0.98f)
        } else {
            heuristicEnergy
        }

        val sadness = when {
            family == DjGenreFamily.BALLAD_CHILL || sadHits >= 2 -> 0.90f
            sadHits == 1 -> 0.70f
            family in setOf(DjGenreFamily.URBANO_REGGAETON, DjGenreFamily.ELECTRONIC_CLUB, DjGenreFamily.TROPICAL_LATIN) -> 0.14f
            else -> (1f - energy).coerceIn(0.1f, 0.8f)
        }

        val introSkipMs = audioFeatures?.dropCueInMs?.coerceIn(0L, 12_000L) ?: 0L
        val peakDropMs = audioFeatures?.peakDropMs?.takeIf { it > 0L }
            ?: (song.duration * 26L / 100L).coerceIn(12_000L, 48_000L)
        val outroLeadMs = if (audioFeatures != null) {
            (song.duration - audioFeatures.outroStartMs).coerceIn(8_000L, 16_000L)
        } else {
            if (song.duration > 90_000L) 12_500L else 6_500L
        }

        return DjTrackProfile(
            songId = song.id,
            estimatedBpm = audioFeatures?.bpm ?: heuristicBpm,
            energy = energy,
            sadnessScore = sadness,
            suggestedCueInMs = introSkipMs,
            suggestedPeakDropMs = peakDropMs,
            suggestedOutroLeadMs = outroLeadMs,
            introVocalStartMs = audioFeatures?.introVocalStartMs ?: 0L,
            outroVocalEndMs = audioFeatures?.outroVocalEndMs ?: (song.duration - outroLeadMs).coerceAtLeast(0L),
            beatPhaseMs = audioFeatures?.beatPhaseMs ?: 0L,
            camelotKey = audioFeatures?.camelotKey,
            loudnessDb = audioFeatures?.loudnessDb ?: -13.5f,
            genreFamily = family,
            isAudioAnalyzed = audioFeatures != null
        )
    }

    fun scoreForMood(profile: DjTrackProfile, mood: DjMood): Float {
        return when (mood) {
            DjMood.PARTY -> {
                val familyBonus = when (profile.genreFamily) {
                    DjGenreFamily.URBANO_REGGAETON, DjGenreFamily.ELECTRONIC_CLUB -> 0.18f
                    DjGenreFamily.TROPICAL_LATIN, DjGenreFamily.POP_DANCE, DjGenreFamily.HIPHOP_RAP -> 0.10f
                    DjGenreFamily.BALLAD_CHILL -> -0.35f
                    else -> 0f
                }
                ((profile.energy * 0.72f) + ((1f - profile.sadnessScore) * 0.28f) + familyBonus).coerceIn(0.05f, 1.2f)
            }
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
        return best.coerceIn(0.92f, 1.08f)
    }

    fun defaultStemPlanFor(style: DjMixStyle): String = when (style) {
        DjMixStyle.BASS_SWAP, DjMixStyle.MASHUP_BLEND, DjMixStyle.ACAPELLA_DROP ->
            "Auto-Sync PLL + Bass Swap al Golpe 1 (compás 5)"
        DjMixStyle.FILTER_ECHO_OUT, DjMixStyle.FAKEOUT_DROP, DjMixStyle.LOOP_PITCH_DROP ->
            "Cue Drop al 100% en Golpe 1 + Echo Tail al BPM"
        DjMixStyle.SMOOTH_FADE -> "Fundido suave respetando letra e intro"
    }

    fun chooseDynamicMixStyle(
        mood: DjMood,
        intensity: DjMixIntensity,
        outgoingBpm: Float,
        incomingBpm: Float,
        @Suppress("UNUSED_PARAMETER") trackIndex: Int,
        outgoingKey: String? = null,
        incomingKey: String? = null,
        bothAnalyzed: Boolean = true,
        incomingIntroVocalMs: Long = 8_000L,
        outgoingFamily: DjGenreFamily = DjGenreFamily.GENERAL,
        incomingFamily: DjGenreFamily = DjGenreFamily.GENERAL
    ): Pair<DjMixStyle, Int> {
        if (mood == DjMood.SAD || intensity == DjMixIntensity.GENTLE) {
            return DjMixStyle.SMOOTH_FADE to 5_000
        }

        // Real Open-Format DJ decision (Digital DJ Tips / VirtualDJ rules):
        // 1. Beatmatched Bass Swap ONLY when real BPMs are within ±7%, keys don't clash,
        //    genre families are compatible, AND incoming track has >= 3.0s instrumental groove before singing.
        // 2. Otherwise -> Crisp Cue-Drop on Beat 1 + BPM-synced Echo Tail (ZERO energy drop!).
        val ratio = computeBeatmatchRatio(outgoingBpm, incomingBpm)
        val tempoClose = abs(ratio - 1.0f) <= 0.07f &&
            (abs(outgoingBpm - incomingBpm) <= 9f || abs(outgoingBpm * 2f - incomingBpm) <= 12f || abs(outgoingBpm - incomingBpm * 2f) <= 12f)
        val harmonicScore = CamelotWheel.compatibilityScore(outgoingKey, incomingKey)
        val harmonicOk = outgoingKey == null || incomingKey == null || harmonicScore >= 0.65f
        val familyOk = outgoingFamily.isCompatibleWith(incomingFamily)
        val hasInstrumentalGroove = incomingIntroVocalMs >= 3_000L

        return if (bothAnalyzed && tempoClose && harmonicOk && familyOk && hasInstrumentalGroove) {
            val beatMs = (60_000f / outgoingBpm.coerceIn(70f, 175f)).toLong()
            val fourBarsMs = (beatMs * 16L).coerceIn(6_000L, 10_000L)
            val safeBlendMs = minOf(fourBarsMs, incomingIntroVocalMs.coerceAtLeast(5_500L)).toInt()
            DjMixStyle.BASS_SWAP to safeBlendMs
        } else {
            val twoBarMs = DjMixAutomation.computeTwoBarEchoDurationMs(outgoingBpm).toInt()
            DjMixStyle.FILTER_ECHO_OUT to twoBarMs
        }
    }

    fun buildOfflineDjSetlist(
        allSongs: List<Song>,
        mood: DjMood,
        maxTracks: Int = 16,
        excludeSongIds: Set<String> = emptySet(),
        anchorBpm: Float? = null,
        anchorKey: String? = null,
        anchorFamily: DjGenreFamily? = null,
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
            val jitter = random.nextFloat() * 0.14f
            val raw = scoreForMood(profile, mood) + jitter
            Triple(song, profile, if (raw.isFinite()) raw else 0f)
        }.sortedByDescending { it.third }

        // Keep top mood-fitting tracks (ZERO random mismatched genre padding!)
        val candidateLimit = (maxTracks * 3).coerceAtMost(scored.size).coerceAtLeast(maxTracks)
        val remaining = scored.take(candidateLimit).toMutableList()

        // Coherent DJ Block Sequencing:
        // Group 4-5 consecutive tracks of the SAME genre family + close BPM + Camelot harmony!
        val ordered = ArrayList<Triple<Song, DjTrackProfile, Float>>(minOf(maxTracks, remaining.size))
        if (remaining.isNotEmpty()) {
            val preferredStartFamily = anchorFamily ?: run {
                // Pick the richest mood-appropriate genre family in the candidate pool so the set opens coherently
                remaining
                    .filter { it.second.genreFamily != DjGenreFamily.GENERAL }
                    .groupingBy { it.second.genreFamily }
                    .eachCount()
                    .maxByOrNull { it.value }
                    ?.key
            }

            val firstIdx = if (anchorBpm != null) {
                remaining.indices.minByOrNull { idx ->
                    val p = remaining[idx].second
                    val bpmCost = abs(p.estimatedBpm - anchorBpm) / 16f
                    val keyPenalty = 1f - CamelotWheel.compatibilityScore(anchorKey, p.camelotKey)
                    val familyPenalty = when {
                        preferredStartFamily == null || p.genreFamily == preferredStartFamily -> 0f
                        preferredStartFamily.isCompatibleWith(p.genreFamily) -> 1.2f
                        else -> 3.8f
                    }
                    bpmCost + keyPenalty * 1.4f + familyPenalty
                } ?: 0
            } else {
                val familyPool = if (preferredStartFamily != null) {
                    remaining.indices.filter { remaining[it].second.genreFamily == preferredStartFamily }
                } else emptyList()
                val searchIndices = if (familyPool.isNotEmpty()) familyPool else remaining.indices.toList()
                when (mood) {
                    DjMood.PARTY -> searchIndices.minByOrNull { abs(remaining[it].second.energy - 0.72f) } ?: 0
                    DjMood.SAD -> searchIndices.maxByOrNull { remaining[it].second.sadnessScore } ?: 0
                    DjMood.CHILL -> searchIndices.minByOrNull { abs(remaining[it].second.energy - 0.52f) } ?: 0
                }
            }

            var current = remaining.removeAt(firstIdx)
            ordered.add(current)
            var currentBlockCount = 1

            while (remaining.isNotEmpty() && ordered.size < maxTracks) {
                val targetPhase = DjEnergyPhase.forTrackPosition(ordered.size, mood)
                val targetEnergy = when (targetPhase) {
                    DjEnergyPhase.WARM_UP -> 0.65f
                    DjEnergyPhase.BUILD_UP -> 0.80f
                    DjEnergyPhase.PEAK_TIME -> 0.94f
                    DjEnergyPhase.COOLDOWN -> 0.54f
                }
                val curBpm = current.second.estimatedBpm
                val curKey = current.second.camelotKey
                val curFamily = current.second.genreFamily
                val curArtist = current.first.displayArtist
                val wantsBlockShift = currentBlockCount >= 5

                val nextIdx = remaining.indices.minByOrNull { idx ->
                    val cand = remaining[idx]
                    val candFamily = cand.second.genreFamily
                    val familyCost = when {
                        candFamily == curFamily -> if (wantsBlockShift) 0.45f else 0f
                        curFamily.isCompatibleWith(candFamily) -> if (wantsBlockShift) 0.35f else 1.45f
                        else -> 4.2f // Strongly refuse jarring unrelated genre jumps!
                    }
                    val bpmCost = abs(cand.second.estimatedBpm - curBpm) / 14f
                    val keyPenalty = (1f - CamelotWheel.compatibilityScore(curKey, cand.second.camelotKey)) * 1.5f
                    val energyCost = abs(cand.second.energy - targetEnergy) * 0.9f
                    val sameArtistPenalty = if (cand.first.displayArtist.equals(curArtist, ignoreCase = true)) 1.8f else 0f
                    familyCost + bpmCost + keyPenalty + energyCost + sameArtistPenalty
                } ?: 0

                val next = remaining.removeAt(nextIdx)
                currentBlockCount = if (next.second.genreFamily == curFamily) currentBlockCount + 1 else 1
                current = next
                ordered.add(current)
            }
        }

        return ordered.mapIndexed { idx, (song, profile, _) ->
            val prevProfile = if (idx == 0) null else ordered[idx - 1].second
            val prevBpm = prevProfile?.estimatedBpm ?: anchorBpm ?: profile.estimatedBpm
            val prevKey = prevProfile?.camelotKey ?: anchorKey
            val prevFamily = prevProfile?.genreFamily ?: anchorFamily ?: profile.genreFamily
            val (mixStyle, transitionMs) = chooseDynamicMixStyle(
                mood = mood,
                intensity = intensity,
                outgoingBpm = prevBpm,
                incomingBpm = profile.estimatedBpm,
                trackIndex = idx,
                outgoingKey = prevKey,
                incomingKey = profile.camelotKey,
                bothAnalyzed = (prevProfile?.isAudioAnalyzed == true) && profile.isAudioAnalyzed,
                incomingIntroVocalMs = profile.introVocalStartMs,
                outgoingFamily = prevFamily,
                incomingFamily = profile.genreFamily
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
                stemPlan = "${profile.genreFamily.label} · ${defaultStemPlanFor(mixStyle)}",
                wowFactor = "${phase.emoji} ${phase.label} · ${CamelotWheel.relationLabel(prevKey, profile.camelotKey)}",
                djComment = null,
                beatPhaseMs = profile.beatPhaseMs,
                outroLeadMs = profile.suggestedOutroLeadMs,
                introVocalStartMs = profile.introVocalStartMs,
                outroVocalEndMs = profile.outroVocalEndMs,
                camelotKey = profile.camelotKey,
                loudnessDb = profile.loudnessDb,
                genreFamily = profile.genreFamily,
                isAudioAnalyzed = profile.isAudioAnalyzed
            )
        }
    }
}
