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
            anchorFamily: DjGenreFamily? = null,
            maxCandidates: Int = MAX_CATALOG_CANDIDATES
        ): List<Song> {
            val scoredPool = pool
                .map { song ->
                    val prof = profiled[song.id] ?: DjTrackAnalyzer.profileSong(song)
                    val familyBoost = when {
                        anchorFamily == null -> 0f
                        prof.genreFamily == anchorFamily -> 0.45f
                        anchorFamily.isCompatibleWith(prof.genreFamily) -> 0.15f
                        else -> -0.35f
                    }
                    val rawScore = DjTrackAnalyzer.scoreForMood(prof, mood) + familyBoost + rng.nextFloat() * 0.12f
                    val safeScore = if (rawScore.isFinite()) rawScore else 0f
                    song to safeScore
                }
                .sortedByDescending { it.second }
                .map { it.first }

            // Strictly pick from the top mood & genre-coherent tier (NO random mismatched genre filler!)
            val topPool = scoredPool.take((maxCandidates * 2).coerceAtMost(scoredPool.size))
            return topPool.shuffled(rng).take(maxCandidates)
        }
    }

    suspend fun curateSetlist(
        allSongs: List<Song>,
        mood: DjMood,
        excludeSongIds: Set<String> = emptySet(),
        waveNumber: Int = 1,
        anchorBpm: Float? = null,
        anchorKey: String? = null,
        anchorFamily: DjGenreFamily? = null,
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
            anchorFamily = anchorFamily,
            maxCandidates = MAX_CATALOG_CANDIDATES
        )

        val catalogLines = candidates.joinToString("\n") { s ->
            val p = profiled[s.id]!!
            val durSec = (s.duration / 1000L).coerceAtLeast(30L)
            val keyField = p.camelotKey?.let { ""","k":"$it"""" }.orEmpty()
            """{"id":"${s.id}","t":"${s.title.replace("\"", "'")}","a":"${s.displayArtist.replace("\"", "'")}","fam":"${p.genreFamily.name}","g":"${s.genre.orEmpty().replace("\"", "'")}","bpm":${p.estimatedBpm.toInt()}$keyField,"dur":$durSec}"""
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

        val familyHint = anchorFamily?.let { " Empieza obligatoriamente con la misma familia '${it.name}' (${it.label})." }.orEmpty()
        val prompt = """
            ROL: Eres un DJ open-format residente profesional de club (estilo VirtualDJ / Pioneer CDJ).
            REGLAS ESTRICTAS DE COHESIÓN (PROHIBIDO PONER CANCIONES QUE NO PEGAN):
            1. SOLO usa canciones del CATÁLOGO LOCAL de abajo (mismo "id" exacto). Selecciona hasta $TARGET_SET_SIZE canciones.
            2. BLOQUES DE GÉNERO REALES: arma tandas seguidas de 4 a 5 canciones de la MISMA familia ("fam") y el MISMO estilo/vibra real (por ejemplo: 4-5 Reggaetón/Urbano seguidos -> puente limpio -> 4-5 Electrónica/Pop Dance). NUNCA saltes al azar entre géneros opuestos (ej. Reggaetón a Rock o Balada).$familyHint
            3. BPM Y ARMONÍA: dentro de cada bloque mantén el BPM pegado (±6 BPM) y clave Camelot ('k') compatible.
            4. $moodInstructions
            5. $continuityHint
            6. Valores válidos de "mixStyle": "bass_swap" (cuando BPM y familia empatan, 7-9s), "filter_echo_out" (Cue Drop al Golpe 1 cuando cambia género/BPM, 4s), "smooth_fade" (baladas/triste, 5s).
            7. Responde ÚNICAMENTE con JSON válido (sin markdown ni texto extra):
            {"tracks":[{"id":"...","bpm":96,"cueInSec":0,"transitionSec":8,"mixStyle":"bass_swap","energyPhase":"build_up"}]}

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
                anchorFamily = anchorFamily,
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
                    val cueInMs = if (profile.isAudioAnalyzed) {
                        profile.suggestedCueInMs.coerceIn(0L, 12_000L)
                    } else {
                        0L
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
                            genreFamily = profile.genreFamily,
                            isAudioAnalyzed = profile.isAudioAnalyzed
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }
}
