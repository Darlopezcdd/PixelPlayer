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
 * Elite Festival & Open-Format AI DJ Architect (Tomorrowland / Boiler Room persona).
 * Curates strictly local songs using the 6 Golden Rules:
 *  1. Energy Curve (Warm-Up -> Build-Up -> Peak Time -> Cooldown)
 *  2. Camelot Wheel Harmony (same key, ±1, A<->B, +2 Energy Boost)
 *  3. Beatmatching + Half/Double-time + Loop Roll BPM bridges
 *  4. 8/16/32-beat Phrasing & Peak Drop cueing
 *  5. Live Festival Mashups (Acapella sobre Drop, Fake-Out Drop, Loop Roll + Drop, Mid/Side Mashup)
 *  6. Strict Bass Swap & Club FX (HPF, Reverb Wash, Dub Echo Out)
 */
@Singleton
class PersonalDjCurator @Inject constructor(
    private val aiHandler: AiHandler
) {
    companion object {
        private const val TAG = "PersonalDjCurator"
        private const val MAX_CATALOG_CANDIDATES = 65
        private const val TARGET_SET_SIZE = 16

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
                "MODO MASHUPS LOCOS: prioriza 'acapella_drop' (vocal A sobre drop inesperado B), 'mashup_blend' (Mid/Side 8 compases) y 'fakeout_drop' (engaño de festival). Sorprende mezclando géneros compatibles en clave Camelot 'k'."
            DjMixIntensity.CLUB_PRO ->
                "MODO FESTIVAL PRO (Tomorrowland / Boiler Room): diseña una curva de energía real (warm_up -> build_up -> peak_time -> cooldown -> peak_time). Combina 'acapella_drop', 'fakeout_drop', 'loop_pitch_drop', 'mashup_blend', 'filter_echo_out' y 'bass_swap'. NUNCA pongas transiciones aburridas seguidas."
            DjMixIntensity.GENTLE ->
                "MODO SUAVE: usa 'smooth_fade' y 'filter_echo_out' suave, respetando intros y letras."
        }

        val moodInstructions = when (mood) {
            DjMood.PARTY -> "MODO FIESTA OPEN-FORMAT: Reggaetón, Electrónica, Tech-House, Hip-Hop, Pop, Afro-House, Clásicos bailables. Construye clímax explosivos, Fake-Out Drops y Acapellas sobre Drops."
            DjMood.SAD -> "MODO TRISTE: baladas, nostalgia, desamor, energía emocional. Usa cueInSec=0 siempre."
            DjMood.CHILL -> "MODO FLOW: groove hipnótico y elegante de energía progresiva con mashups armónicos."
        }

        val continuityHint = if (anchorBpm != null) {
            val keyHint = anchorKey?.let { " y clave Camelot cerca de $it" }.orEmpty()
            "TANDA #$waveNumber de set infinito: engancha desde ${anchorBpm.toInt()} BPM$keyHint y sorprende con nuevos artistas."
        } else {
            "Sesión fresca (#${rng.nextInt(1000, 9999)}): NO dispares los bangers máximos en la canción 1; haz Warm-Up -> Build-Up -> Peak Time -> Respiro -> Peak Time. Nunca repitas artista seguido."
        }

        val prompt = """
            ROL: Eres un DJ Profesional de élite (Tomorrowland / Boiler Room / open-format), Productor Musical y Arquitecto de Mezclas con IA en PixelPlayer.
            REGLAS DE ORO:
            1. SOLO usa canciones del CATÁLOGO LOCAL de abajo (mismo "id" exacto). Selecciona hasta $TARGET_SET_SIZE canciones.
            2. CURVA DE ENERGÍA: etiqueta cada track con "energyPhase": "warm_up", "build_up", "peak_time" o "cooldown".
            3. ARMONÍA CAMELOT ('k'): prioriza misma clave, ±1, relativa A<->B o +2 Energy Boost. Si chocan en tono o BPM, usa "fakeout_drop" o "loop_pitch_drop".
            4. $moodInstructions
            5. $intensityGuide
            6. $continuityHint
            7. Valores válidos de "mixStyle": "acapella_drop", "fakeout_drop", "loop_pitch_drop", "mashup_blend", "filter_echo_out", "bass_swap", "smooth_fade".
            8. Incluye "stemPlan" corto (ej: "Vocal A + Drop B") y "wowFactor" (máx 10 palabras en español explicando por qué rompe la pista).
            9. Responde ÚNICAMENTE con JSON válido (sin markdown ni texto extra):
            {"tracks":[{"id":"...","bpm":124,"cueInSec":10,"transitionSec":15,"mixStyle":"acapella_drop","energyPhase":"peak_time","stemPlan":"Vocal A + Drop B","wowFactor":"Vocal clásica sobre drop explosivo en armonía"}]}

            CATÁLOGO LOCAL:
            $catalogLines
        """.trimIndent()

        val aiResponse = runCatching {
            aiHandler.generateContent(
                prompt = prompt,
                type = AiSystemPromptType.PLAYLIST,
                temperature = 0.88f,
                context = "Elite Festival AI DJ mode=${mood.name} wave=$waveNumber intensity=${intensity.name}"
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
                    val maxCueInMs = (song.duration / 4L).coerceAtMost(24_000L)
                    val cueInMs = if (profile.isAudioAnalyzed && mood != DjMood.SAD) {
                        profile.suggestedCueInMs.coerceIn(0L, maxCueInMs)
                    } else {
                        ((obj.get("cueInSec")?.takeIf { !it.isJsonNull }?.asLong ?: 0L) * 1000L)
                            .coerceIn(0L, maxCueInMs)
                    }
                    val mixStyle = DjMixStyle.fromWire(obj.get("mixStyle")?.takeIf { !it.isJsonNull }?.asString)
                    val energyPhase = obj.get("energyPhase")?.takeIf { !it.isJsonNull }?.asString
                        ?.let { DjEnergyPhase.fromWire(it) }
                        ?: DjEnergyPhase.forTrackPosition(size, mood)
                    val stemPlan = obj.get("stemPlan")?.takeIf { !it.isJsonNull }?.asString?.trim()
                        ?.takeIf { it.isNotBlank() }
                        ?: DjTrackAnalyzer.defaultStemPlanFor(mixStyle)
                    val wowFactor = obj.get("wowFactor")?.takeIf { !it.isJsonNull }?.asString?.trim()
                        ?.takeIf { it.isNotBlank() }

                    val defaultDur = when (mixStyle) {
                        DjMixStyle.ACAPELLA_DROP, DjMixStyle.MASHUP_BLEND -> 15_500
                        DjMixStyle.FAKEOUT_DROP, DjMixStyle.LOOP_PITCH_DROP -> 8_000
                        else -> mood.defaultTransitionMs
                    }
                    val transitionMs = ((obj.get("transitionSec")?.takeIf { !it.isJsonNull }?.asInt?.times(1000))
                        ?: defaultDur).coerceIn(4_500, 18_500)

                    add(
                        DjSetItem(
                            song = song,
                            estimatedBpm = bpm,
                            cueInMs = if (isEmpty() && !isContinuationWave) 0L else cueInMs,
                            peakDropMs = profile.suggestedPeakDropMs,
                            transitionDurationMs = transitionMs,
                            mixStyle = mixStyle,
                            energyPhase = energyPhase,
                            stemPlan = stemPlan,
                            wowFactor = wowFactor,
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
