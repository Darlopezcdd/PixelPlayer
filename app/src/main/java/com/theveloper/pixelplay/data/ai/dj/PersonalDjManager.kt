package com.theveloper.pixelplay.data.ai.dj

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.theveloper.pixelplay.data.model.Song
import com.theveloper.pixelplay.data.service.player.DualPlayerEngine
import com.theveloper.pixelplay.utils.MediaItemBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Orchestrates live Personal AI DJ sessions:
 * - Curates a local-only setlist via Gemini (or offline harmonic fallback) for Fiesta / Triste / Flow.
 * - Monitors active deck position and automatically fires beatmatched Bass-Swap transitions
 *   on [DualPlayerEngine] at the optimal outro point (or immediately on [mixNow]).
 */
@OptIn(UnstableApi::class)
@Singleton
class PersonalDjManager @Inject constructor(
    private val curator: PersonalDjCurator,
    private val dualPlayerEngine: DualPlayerEngine,
    private val voiceHost: PersonalDjVoiceHost
) {
    companion object {
        private const val TAG = "PersonalDjManager"
        private const val MONITOR_POLL_MS = 500L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow<DjSessionState>(DjSessionState.Idle)
    val state: StateFlow<DjSessionState> = _state.asStateFlow()

    private var monitorJob: Job? = null
    private var voiceEnabledPref: Boolean = true
    private var beatmatchEnabledPref: Boolean = true
    private var lastMixedFromIndex: Int = -1

    fun startDjSession(
        mood: DjMood,
        allSongs: List<Song>,
        onPlaySetlist: (List<Song>, Song, String) -> Unit
    ) {
        monitorJob?.cancel()
        lastMixedFromIndex = -1
        _state.value = DjSessionState.Preparing(
            mood = mood,
            statusText = "Analizando tu música local y armando set ${mood.displayName}…"
        )

        scope.launch {
            val result = curator.curateSetlist(allSongs, mood)
            if (result.items.isEmpty()) {
                _state.value = DjSessionState.Error("No se encontraron canciones locales suficientes (mínimo 30s) para iniciar el DJ.")
                return@launch
            }

            val first = result.items.first()
            val songs = result.items.map { it.song }
            onPlaySetlist(songs, first.song, "DJ ${mood.displayName}")

            _state.value = DjSessionState.Live(
                mood = mood,
                setlist = result.items,
                currentIndex = 0,
                isMixingNow = false,
                lastDjComment = first.djComment,
                poweredByGemini = result.poweredByGemini,
                voiceEnabled = voiceEnabledPref,
                beatmatchEnabled = beatmatchEnabledPref
            )

            if (voiceEnabledPref && !first.djComment.isNullOrBlank()) {
                voiceHost.speak(first.djComment)
            }

            startMixMonitorLoop()
        }
    }

    fun mixNow() {
        val current = _state.value as? DjSessionState.Live ?: return
        if (current.isMixingNow) return
        val next = current.nextItem ?: return
        scope.launch {
            executeLiveDjMix(current, next)
        }
    }

    fun setVoiceEnabled(enabled: Boolean) {
        voiceEnabledPref = enabled
        if (!enabled) voiceHost.stop()
        val cur = _state.value as? DjSessionState.Live ?: return
        _state.value = cur.copy(voiceEnabled = enabled)
    }

    fun setBeatmatchEnabled(enabled: Boolean) {
        beatmatchEnabledPref = enabled
        val cur = _state.value as? DjSessionState.Live ?: return
        _state.value = cur.copy(beatmatchEnabled = enabled)
    }

    fun stopDjSession() {
        monitorJob?.cancel()
        monitorJob = null
        lastMixedFromIndex = -1
        voiceHost.stop()
        _state.value = DjSessionState.Idle
    }

    private fun startMixMonitorLoop() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            while (isActive) {
                delay(MONITOR_POLL_MS)
                val live = _state.value as? DjSessionState.Live ?: break
                val player = dualPlayerEngine.masterPlayer
                val currentMediaId = player.currentMediaItem?.mediaId ?: continue

                val matchedIndex = live.setlist.indexOfFirst { it.song.id == currentMediaId }
                if (matchedIndex != -1 && matchedIndex != live.currentIndex && !live.isMixingNow) {
                    _state.value = live.copy(currentIndex = matchedIndex)
                    continue
                }

                if (live.isMixingNow || !player.isPlaying) continue
                val currentItem = live.currentItem ?: continue
                val nextItem = live.nextItem ?: continue
                if (lastMixedFromIndex == live.currentIndex) continue

                val duration = player.duration
                val position = player.currentPosition
                if (duration <= 0L || position < 5_000L) continue

                val remainingMs = duration - position
                val triggerLeadMs = currentItem.transitionDurationMs.toLong() + 1_200L
                if (remainingMs in 1_000L..triggerLeadMs) {
                    executeLiveDjMix(live, nextItem)
                }
            }
        }
    }

    private suspend fun executeLiveDjMix(live: DjSessionState.Live, nextItem: DjSetItem) {
        val currentItem = live.currentItem ?: return
        lastMixedFromIndex = live.currentIndex
        _state.value = live.copy(
            isMixingNow = true,
            lastDjComment = nextItem.djComment ?: live.lastDjComment
        )

        if (live.voiceEnabled && !nextItem.djComment.isNullOrBlank()) {
            voiceHost.speak(nextItem.djComment)
        }

        try {
            val nextMediaItem = MediaItemBuilder.build(nextItem.song)
            dualPlayerEngine.prepareNext(nextMediaItem, startPositionMs = nextItem.cueInMs)

            val speedRatio = if (live.beatmatchEnabled) {
                DjTrackAnalyzer.computeBeatmatchRatio(
                    outgoingBpm = currentItem.estimatedBpm,
                    incomingBpm = nextItem.estimatedBpm
                )
            } else {
                1.0f
            }

            val mixConfig = DjMixConfig(
                transitionDurationMs = nextItem.transitionDurationMs,
                mixStyle = nextItem.mixStyle,
                incomingCueInMs = nextItem.cueInMs,
                beatmatchSpeedRatio = speedRatio,
                bassSwapEnabled = live.beatmatchEnabled && nextItem.mixStyle != DjMixStyle.SMOOTH_FADE
            )
            dualPlayerEngine.performDjMixTransition(mixConfig)
            delay(nextItem.transitionDurationMs.toLong() + 400L)

            val latest = _state.value as? DjSessionState.Live ?: return
            val nextIdx = (live.currentIndex + 1).coerceAtMost(latest.setlist.lastIndex)
            _state.value = latest.copy(
                currentIndex = nextIdx,
                isMixingNow = false
            )
        } catch (err: Exception) {
            Timber.tag(TAG).w(err, "DJ live mix failed")
            val latest = _state.value as? DjSessionState.Live ?: return
            _state.value = latest.copy(isMixingNow = false)
        }
    }
}
