package com.theveloper.pixelplay.data.ai.dj

import com.google.gson.JsonParser
import com.theveloper.pixelplay.data.ai.AiHandler
import com.theveloper.pixelplay.data.ai.AiSystemPromptType
import com.theveloper.pixelplay.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

data class CuratedDjSetResult(
    val items: List<DjSetItem>,
    val poweredByGemini: Boolean
)

/**
 * Uses PixelPlayer's configured AI provider (via [AiHandler]) as the Harmonic DJ Curator:
 * receives a rotated, non-repeating slice of ONLY local songs metadata (including real PCM BPM
 * and Camelot Key when analyzed), orders them for harmonic Camelot + BPM club flow, and chooses
 * pro transitions (`mashup_blend`, `filter_echo_out`, `bass_swap`, `drop_cut`, `smooth_fade`).
 *
 * Gracefully falls back to [DjTrackAnalyzer.buildOfflineDjSetlist] when offline or no API key is set.
 */
@Singleton
class PersonalDjCurator @Inject constructor(
    private val aiHandler: AiHandler
) {
    companion object {
        private const val TAG = "PersonalDjCurator"
        private const val MAX_CATALOG_CANDIDATES = 65
        private const val TARGET_SET_SIZE = 16

        /**
         * Selects a rotated, non-repeating candidate slice without violating TimSort's
         * comparison contract (all jittered scores are precomputed & finite before sorting).
         */
        internal fun selectRotatedCandidates(
            pool: List<Song>,
            profiled: Map<String, DjTrackProfile>,
            mood: DjMood,
            rng: Random,
            maxCandidates: Int = MAX_CATALOG_CANDIDATES
        ): List<Song> {
            val scoredPool = pool
                .map { song ->
                    val prof = profiled[song.id] ?: DjTrackAnalyzer.profileSong(song)
                    val rawScore = DjTrackAnalyzer.scoreForMood(prof, mood) + rng.nextFloat() * 0.25f
                    val safeScore = if (rawScore.isFinite()) rawScore else 0f
                    song to safeScore
                }
                .sortedByDescending { it.second }
                .map { it.first }

            val primaryLimit = (maxCandidates * 0.65f).toInt().coerceAtLeast(20)
            val topMoodPicks = scoredPool.take(primaryLimit * 2).shuffled(rng).take(primaryLimit)
            val topIds = topMoodPicks.mapTo(HashSet(topMoodPicks.size)) { it.id }
            val discoveryPicks = scoredPool.filter { it.id !in topIds }.shuffled(rng)
                .take((maxCandidates - topMoodPicks.size).coerceAtLeast(0))
            return (topMoodPicks + discoveryPicks).take(maxCandidates)
        }
    }

    suspend fun curateSetlist(
        allSongs: List<Song>,
        mood: DjMood,
        excludeSongIds: Set<String> = emptySet(),
        waveNumber: Int = 1,
        anchorBpm: Float? = null,
        anchorKey: String? = null,
        intensity: DjMixIntensity = DjMixIntensity.CLUB_PRO,
        cachedFeatures: Map<String, DjAudioFeatures> = emptyMap()
    ): CuratedDjSetResult = withContext(Dispatchers.Default) {
        val localSongs = allSongs.filter(DjTrackAnalyzer::isLocalSong)
        if (localSongs.isEmpty()) {
            return@withContext CuratedDjSetResult(emptyList(), poweredByGemini = false)
        }

        val freshSongs = localSongs.filter { it.id !in excludeSongIds }
        val pool = if (freshSongs.size >= minOf(8, localSongs.size)) freshSongs else localSongs

        val profiled = pool.associateBy(
            { it.id },
            { DjTrackAnalyzer.profileSong(it, cachedFeatures[it.id]) }
        )

        val rng = Random(System.currentTimeMillis() xor waveNumber.toLong() xor mood.ordinal.toLong())
        val candidates = selectRotatedCandidates(
            pool = pool,
            profiled = profiled,
            mood = mood,
            rng = rng,
            maxCandidates = MAX_CATALOG_CANDIDATES
        )

        val catalogLines = candidates.joinToString("\n") { s ->
            val p = profiled[s.id]!!
            val durSec = (s.duration / 1000L).coerceAtLeast(30L)
            val keyField = p.camelotKey?.let { ""","k":"$it"""" }.orEmpty()
            """{"id":"${s.id}","t":"${s.title.replace("\"", "'")}","a":"${s.displayArtist.replace("\"", "'")}","g":"${s.genre.orEmpty().replace("\"", "'")}","bpm":${p.estimatedBpm.toInt()}$keyField,"dur":$durSec}"""
        }

        val intensityGuide = when (intensity) {
            DjMixIntensity.LONG_MASHUPS ->
                "ESTILO MASHUPS PRO: prioriza transiciones largas 'mashup_blend' (14-18s, Mid/Side voz sobre base) cuando BPM esté a ±11 y clave Camelot 'k' sea compatible (misma, ±1 o A<->B); si chocan en clave usa 'filter_echo_out'."
            DjMixIntensity.CLUB_PRO ->
                "ESTILO CLUB PRO (VirtualDJ/Pioneer): alterna 'mashup_blend' (14-16s, si BPM y clave Camelot 'k' combinan), 'filter_echo_out' (9-12s), 'bass_swap' (10-12s) y 'drop_cut' (5s) para subidas de energía."
            DjMixIntensity.GENTLE ->
                "ESTILO SUAVE: usa 'smooth_fade' (8-10s) y 'filter_echo_out' suave, respetando las letras."
        }

        val moodInstructions = when (mood) {
            DjMood.PARTY -> "MODO FIESTA: reggaeton, electrónica, dance, perreo, hits bailables, subiendo la energía por olas. Usa cueInSec entre 6 y 16s para entrar directo al ritmo."
            DjMood.SAD -> "MODO TRISTE: baladas, nostalgia, desamor, canciones lentas y emotivas. Usa cueInSec=0 siempre."
            DjMood.CHILL -> "MODO FLOW: progresión orgánica y armónica de energía media-alta, sin cortes bruscos."
        }

        val continuityHint = if (anchorBpm != null) {
            val keyHint = anchorKey?.let { " y clave Camelot cerca de $it" }.orEmpty()
            "TANDA #$waveNumber de set infinito: engancha cerca de ${anchorBpm.toInt()} BPM$keyHint y varía artistas."
        } else {
            "Sesión fresca (#${rng.nextInt(1000, 9999)}): ordena por rueda Camelot ('k') + BPM progresivo y NO repitas el mismo artista seguido."
        }

        val prompt = """
            Eres un DJ profesional de discoteca (VirtualDJ + Pioneer DJM) curando un set armónico en PixelPlayer.
            Reglas estrictas:
            1. SOLO usa canciones del catalogo LOCAL de abajo (mismo "id" exacto).
            2. Selecciona hasta $TARGET_SET_SIZE canciones ordenadas por compatibilidad armónica (Camelot 'k') y BPM progresivo.
            3. $moodInstructions
            4. $intensityGuide
            5. $continuityHint
            6. Valores válidos de "mixStyle": "mashup_blend", "filter_echo_out", "bass_swap", "drop_cut", "smooth_fade".
            7. Responde ÚNICAMENTE con JSON válido (sin markdown ni texto extra):
            {"tracks":[{"id":"...","bpm":120,"cueInSec":8,"transitionSec":15,"mixStyle":"mashup_blend"}]}

            CATALOGO LOCAL:
            $catalogLines
        """.trimIndent()

        val aiResponse = runCatching {
            aiHandler.generateContent(
                prompt = prompt,
                type = AiSystemPromptType.PLAYLIST,
                temperature = 0.85f,
                context = "Personal AI DJ mode=${mood.name} wave=$waveNumber intensity=${intensity.name}"
            )
        }.onFailure { err ->
            Timber.tag(TAG).w(err, "Gemini DJ curation failed; falling back to local offline DJ engine")
        }.getOrNull()

        if (!aiResponse.isNullOrBlank()) {
            val parsed = parseAiSetlistJson(
                rawJson = aiResponse,
                songById = pool.associateBy { it.id },
                profiles = profiled,
                mood = mood,
                isContinuationWave = anchorBpm != null
            )
            if (parsed.size >= 2) {
                return@withContext CuratedDjSetResult(items = parsed, poweredByGemini = true)
            }
        }

        return@withContext CuratedDjSetResult(
            items = DjTrackAnalyzer.buildOfflineDjSetlist(
                allSongs = localSongs,
                mood = mood,
                maxTracks = TARGET_SET_SIZE,
                excludeSongIds = excludeSongIds,
                anchorBpm = anchorBpm,
                anchorKey = anchorKey,
                intensity = intensity,
                cachedFeatures = cachedFeatures,
                random = rng
            ),
            poweredByGemini = false
        )
    }

    internal fun parseAiSetlistJson(
        rawJson: String,
        songById: Map<String, Song>,
        profiles: Map<String, DjTrackProfile>,
        mood: DjMood,
        isContinuationWave: Boolean = false
    ): List<DjSetItem> {
        val cleaned = rawJson.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
            .let { s ->
                val start = s.indexOf('{')
                val end = s.lastIndexOf('}')
                if (start >= 0 && end > start) s.substring(start, end + 1) else s
            }
        return runCatching {
            val root = JsonParser.parseString(cleaned).asJsonObject
            val arr = root.getAsJsonArray("tracks") ?: return emptyList()
            val seenIds = hashSetOf<String>()
            buildList {
                for (el in arr) {
                    if (!el.isJsonObject) continue
                    val obj = el.asJsonObject
                    val id = obj.get("id")?.takeIf { !it.isJsonNull }?.asString?.trim() ?: continue
                    if (!seenIds.add(id)) continue
                    val song = songById[id] ?: continue
                    val profile = profiles[id] ?: DjTrackAnalyzer.profileSong(song)

                    val bpm = if (profile.isAudioAnalyzed) {
                        profile.estimatedBpm
                    } else {
                        obj.get("bpm")?.takeIf { !it.isJsonNull }?.asFloat
                            ?.takeIf { it in 55f..190f } ?: profile.estimatedBpm
                    }
                    val maxCueInMs = (song.duration / 4L).coerceAtMost(22_000L)
                    val cueInMs = if (profile.isAudioAnalyzed && mood != DjMood.SAD) {
                        profile.suggestedCueInMs.coerceIn(0L, maxCueInMs)
                    } else {
                        ((obj.get("cueInSec")?.takeIf { !it.isJsonNull }?.asLong ?: 0L) * 1000L)
                            .coerceIn(0L, maxCueInMs)
                    }
                    val mixStyle = DjMixStyle.fromWire(obj.get("mixStyle")?.takeIf { !it.isJsonNull }?.asString)
                    val defaultDur = when (mixStyle) {
                        DjMixStyle.MASHUP_BLEND -> 15_500
                        DjMixStyle.DROP_CUT -> 5_000
                        else -> mood.defaultTransitionMs
                    }
                    val transitionMs = ((obj.get("transitionSec")?.takeIf { !it.isJsonNull }?.asInt?.times(1000))
                        ?: defaultDur).coerceIn(4_200, 18_500)

                    add(
                        DjSetItem(
                            song = song,
                            estimatedBpm = bpm,
                            cueInMs = if (isEmpty() && !isContinuationWave) 0L else cueInMs,
                            transitionDurationMs = transitionMs,
                            mixStyle = mixStyle,
                            djComment = null,
                            beatPhaseMs = profile.beatPhaseMs,
                            outroLeadMs = profile.suggestedOutroLeadMs,
                            camelotKey = profile.camelotKey,
                            loudnessDb = profile.loudnessDb,
                            isAudioAnalyzed = profile.isAudioAnalyzed
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }
}
