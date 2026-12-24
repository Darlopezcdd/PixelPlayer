package com.theveloper.pixelplay.data.ai.dj

import com.google.gson.JsonParser
import com.theveloper.pixelplay.data.ai.AiHandler
import com.theveloper.pixelplay.data.ai.AiResponseCleaner
import com.theveloper.pixelplay.data.ai.AiSystemPromptType
import com.theveloper.pixelplay.data.model.Song
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

data class CuratedDjSetResult(
    val items: List<DjSetItem>,
    val poweredByGemini: Boolean
)

/**
 * Uses PixelPlayer's configured Gemini AI provider (via [AiHandler]) as the DJ Brain & MC:
 * receives ONLY local songs metadata, orders them for harmonic/BPM/energy flow, chooses
 * transition styles (bass_swap / mashup_blend / smooth_fade) and writes short Spanish DJ intros.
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
    }

    suspend fun curateSetlist(
        allSongs: List<Song>,
        mood: DjMood
    ): CuratedDjSetResult {
        val localSongs = allSongs.filter(DjTrackAnalyzer::isLocalSong)
        if (localSongs.isEmpty()) {
            return CuratedDjSetResult(emptyList(), poweredByGemini = false)
        }

        val profiled = localSongs.associateBy({ it.id }, { DjTrackAnalyzer.profileSong(it) })
        val topCandidates = localSongs
            .sortedByDescending { song ->
                val prof = profiled[song.id]!!
                DjTrackAnalyzer.scoreForMood(prof, mood)
            }
            .take(MAX_CATALOG_CANDIDATES)

        val catalogLines = topCandidates.joinToString("\n") { s ->
            val p = profiled[s.id]!!
            val durSec = (s.duration / 1000L).coerceAtLeast(30L)
            """{"id":"${s.id}","t":"${s.title.replace("\"", "'")}","a":"${s.displayArtist.replace("\"", "'")}","g":"${s.genre.orEmpty().replace("\"", "'")}","bpm":${p.estimatedBpm.toInt()},"dur":$durSec}"""
        }

        val moodInstructions = when (mood) {
            DjMood.PARTY -> "MODO FIESTA: prioriza ritmo alto, baile, reggaeton, pop, electronica, hits movidos. Usa transiciones 'bass_swap' o 'mashup_blend' de 7 a 11 segundos, con cueInSec entre 4 y 12s para saltar intros lentos en tracks posteriores."
            DjMood.SAD -> "MODO TRISTE: prioriza baladas, nostalgia, desamor, canciones lentas/emotivas. Usa transiciones 'smooth_fade' de 7 a 10 segundos con cueInSec=0 para respetar la letra e intros."
            DjMood.CHILL -> "MODO FLOW: progresion organica de energia media, vibra continua y armonica. Combina 'mashup_blend' y 'bass_swap' de 6 a 9 segundos."
        }

        val prompt = """
            Eres el DJ personal de PixelPlayer (estilo DJ Livi pero con mezclas reales de club).
            Reglas estrictas:
            1. SOLO puedes usar canciones del catalogo LOCAL proporcionado abajo (mismo "id" exacto).
            2. Selecciona hasta $TARGET_SET_SIZE canciones ordenadas por progresion natural de BPM y ambiente.
            3. $moodInstructions
            4. Agrega "djComment" corto (1 frase energética o emotiva en español, máximo 14 palabras) SOLO en la primera canción y cada 3-4 canciones (null en las demás).
            5. Responde ÚNICAMENTE con un JSON válido (sin markdown ni texto extra) con esta estructura:
            {"tracks":[{"id":"...","bpm":120,"cueInSec":0,"transitionSec":9,"mixStyle":"bass_swap","djComment":"..."}]}

            CATALOGO LOCAL:
            $catalogLines
        """.trimIndent()

        val aiResponse = runCatching {
            aiHandler.generateContent(
                prompt = prompt,
                type = AiSystemPromptType.PLAYLIST,
                temperature = 0.65f,
                context = "Personal AI DJ mode=${mood.name}"
            )
        }.onFailure { err ->
            Timber.tag(TAG).w(err, "Gemini DJ curation failed; falling back to local offline DJ engine")
        }.getOrNull()

        if (!aiResponse.isNullOrBlank()) {
            val parsed = parseAiSetlistJson(
                rawJson = aiResponse,
                songById = localSongs.associateBy { it.id },
                profiles = profiled,
                mood = mood
            )
            if (parsed.size >= 2) {
                return CuratedDjSetResult(items = parsed, poweredByGemini = true)
            }
        }

        return CuratedDjSetResult(
            items = DjTrackAnalyzer.buildOfflineDjSetlist(localSongs, mood, maxTracks = TARGET_SET_SIZE),
            poweredByGemini = false
        )
    }

    internal fun parseAiSetlistJson(
        rawJson: String,
        songById: Map<String, Song>,
        profiles: Map<String, DjTrackProfile>,
        mood: DjMood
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

                    val bpm = obj.get("bpm")?.takeIf { !it.isJsonNull }?.asFloat
                        ?.takeIf { it in 55f..190f } ?: profile.estimatedBpm
                    val maxCueInMs = (song.duration / 4L).coerceAtMost(20_000L)
                    val cueInMs = ((obj.get("cueInSec")?.takeIf { !it.isJsonNull }?.asLong ?: 0L) * 1000L)
                        .coerceIn(0L, maxCueInMs)
                    val transitionMs = ((obj.get("transitionSec")?.takeIf { !it.isJsonNull }?.asInt ?: (mood.defaultTransitionMs / 1000)) * 1000)
                        .coerceIn(4_000, 12_000)
                    val mixStyle = DjMixStyle.fromWire(obj.get("mixStyle")?.takeIf { !it.isJsonNull }?.asString)
                    val comment = obj.get("djComment")?.takeIf { !it.isJsonNull }?.asString?.trim()
                        ?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }

                    add(
                        DjSetItem(
                            song = song,
                            estimatedBpm = bpm,
                            cueInMs = if (isEmpty()) 0L else cueInMs,
                            transitionDurationMs = transitionMs,
                            mixStyle = mixStyle,
                            djComment = comment
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }
}
