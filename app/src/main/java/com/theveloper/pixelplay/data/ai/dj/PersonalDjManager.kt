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
 * Orchestrates live Endless Personal AI DJ sessions:
 * - Curates non-repeating local-only setlists via Gemini (or offline harmonic fallback) for Fiesta / Triste / Flow.
 * - Remembers recently played songs (last 48 tracks) so "Nuevo Set" and Endless Auto-Refill stay fresh.
 * - Pre-analyzes upcoming local tracks via [DjAudioAnalyzer] (real PCM BPM, beat phase, drop cue-in & outro).
 * - Automatically refills the queue when <= 3 songs remain (Endless DJ) without interrupting playback.
 * - Executes live pro club transitions (Mashup Vocal/Base, Filter+Echo Out, 3-Band Bass Swap, Drop Cut)
 *   with beat-grid phase alignment on [DualPlayerEngine].
 */
@OptIn(UnstableApi::class)
@Singleton
class PersonalDjManager @Inject constructor(
    private val curator: PersonalDjCurator,
    private val audioAnalyzer: DjAudioAnalyzer,
    private val dualPlayerEngine: DualPlayerEngine,
    private val voiceHost: PersonalDjVoiceHost
) {
    companion object {
        private const val TAG = "PersonalDjManager"
        private const val MONITOR_POLL_MS = 450L
        private const val REFILL_THRESHOLD_TRACKS = 3
        private const val MAX_HISTORY_SIZE = 48
        private const val PREANALYZE_LOOKAHEAD = 5
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow<DjSessionState>(DjSessionState.Idle)
    val state: StateFlow<DjSessionState> = _state.asStateFlow()

    private var monitorJob: Job? = null
    private var preAnalyzeJob: Job? = null
    private var refillJob: Job? = null

    private var voiceEnabledPref: Boolean = true
    private var beatmatchEnabledPref: Boolean = true
    private var mixIntensityPref: DjMixIntensity = DjMixIntensity.CLUB_PRO
    private var lastMixedFromIndex: Int = -1

    // Session memory for endless non-repeating rotation
    private val recentSongIds = ArrayDeque<String>(MAX_HISTORY_SIZE + 8)
    private var librarySnapshot: List<Song> = emptyList()
    private var playSetlistCallback: ((List<Song>, Song, String) -> Unit)? = null
    private var appendSongsCallback: ((List<Song>) -> Unit)? = null

    fun startDjSession(
        mood: DjMood,
        allSongs: List<Song>,
        onPlaySetlist: (List<Song>, Song, String) -> Unit,
        onAppendSongs: (List<Song>) -> Unit = {}
    ) {
        monitorJob?.cancel()
        preAnalyzeJob?.cancel()
        refillJob?.cancel()
        lastMixedFromIndex = -1

        librarySnapshot = allSongs
        playSetlistCallback = onPlaySetlist
        appendSongsCallback = onAppendSongs

        _state.value = DjSessionState.Preparing(
            mood = mood,
            statusText = "Armando set ${mood.displayName} fresco con tu música local…"
        )

        scope.launch {
            val cachedFeatures = buildCachedFeaturesMap(allSongs)
            val result = curator.curateSetlist(
                allSongs = allSongs,
                mood = mood,
                excludeSongIds = recentSongIds.toSet(),
                waveNumber = 1,
                anchorBpm = null,
                intensity = mixIntensityPref,
                cachedFeatures = cachedFeatures
            )
            if (result.items.isEmpty()) {
                _state.value = DjSessionState.Error("No se encontraron canciones locales suficientes (mínimo 30s) para iniciar el DJ.")
                return@launch
            }

            val first = result.items.first()
            recordHistory(first.song.id)
            val songs = result.items.map { it.song }
            onPlaySetlist(songs, first.song, "DJ ${mood.displayName}")

            _state.value = DjSessionState.Live(
                mood = mood,
                setlist = result.items,
                currentIndex = 0,
                isMixingNow = false,
                activeMixStyle = null,
                lastDjComment = first.djComment,
                poweredByGemini = result.poweredByGemini,
                voiceEnabled = voiceEnabledPref,
                beatmatchEnabled = beatmatchEnabledPref,
                mixIntensity = mixIntensityPref,
                waveNumber = 1,
                isRefillingWave = false
            )

            if (voiceEnabledPref && !first.djComment.isNullOrBlank()) {
                voiceHost.speak(first.djComment)
            }

            schedulePreAnalysisAround(0)
            startMixMonitorLoop()
        }
    }

    /**
     * Rotates the entire set immediately for the active mood, skipping everything recently played.
     */
    fun refreshSet() {
        val current = _state.value as? DjSessionState.Live ?: return
        val playCb = playSetlistCallback ?: return
        val appendCb = appendSongsCallback ?: {}
        // Remember all items from current set up to currentIndex + 4 so refresh brings fresh tracks
        current.setlist.take((current.currentIndex + 6).coerceAtMost(current.setlist.size))
            .forEach { recordHistory(it.song.id) }
        startDjSession(
            mood = current.mood,
            allSongs = librarySnapshot,
            onPlaySetlist = playCb,
            onAppendSongs = appendCb
        )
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

    fun setMixIntensity(intensity: DjMixIntensity) {
        mixIntensityPref = intensity
        val cur = _state.value as? DjSessionState.Live ?: return
        // Re-tune upcoming unplayed transitions immediately to match the chosen intensity
        val updatedSetlist = cur.setlist.mapIndexed { idx, item ->
            if (idx <= cur.currentIndex) {
                item
            } else {
                val prevBpm = cur.setlist.getOrNull(idx - 1)?.estimatedBpm ?: item.estimatedBpm
                val (style, dur) = DjTrackAnalyzer.chooseDynamicMixStyle(
                    mood = cur.mood,
                    intensity = intensity,
                    outgoingBpm = prevBpm,
                    incomingBpm = item.estimatedBpm,
                    trackIndex = idx
                )
                item.copy(mixStyle = style, transitionDurationMs = dur)
            }
        }
        _state.value = cur.copy(mixIntensity = intensity, setlist = updatedSetlist)
    }

    fun stopDjSession() {
        monitorJob?.cancel()
        preAnalyzeJob?.cancel()
        refillJob?.cancel()
        monitorJob = null
        preAnalyzeJob = null
        refillJob = null
        lastMixedFromIndex = -1
        voiceHost.stop()
        _state.value = DjSessionState.Idle
    }

    private fun recordHistory(songId: String) {
        recentSongIds.remove(songId)
        recentSongIds.addLast(songId)
        while (recentSongIds.size > MAX_HISTORY_SIZE) {
            recentSongIds.removeFirst()
        }
    }

    private fun buildCachedFeaturesMap(songs: List<Song>): Map<String, DjAudioFeatures> {
        val map = HashMap<String, DjAudioFeatures>()
        for (s in songs) {
            audioAnalyzer.getCached(s.id)?.let { map[s.id] = it }
        }
        return map
    }

    /**
     * Quietly decodes real PCM BPM, beat phase, drop cue-in, and outro point for upcoming tracks
     * so each DJ mix lands beat-locked without ever blocking playback or spending API tokens.
     */
    private fun schedulePreAnalysisAround(centerIndex: Int) {
        preAnalyzeJob?.cancel()
        preAnalyzeJob = scope.launch {
            val liveSnapshot = _state.value as? DjSessionState.Live ?: return@launch
            val end = (centerIndex + PREANALYZE_LOOKAHEAD).coerceAtMost(liveSnapshot.setlist.lastIndex)
            for (idx in centerIndex..end) {
                val latest = _state.value as? DjSessionState.Live ?: break
                val item = latest.setlist.getOrNull(idx) ?: continue
                if (item.isAudioAnalyzed) continue

                val features = audioAnalyzer.analyzeSong(item.song) ?: continue
                val currentLive = _state.value as? DjSessionState.Live ?: break
                val targetItem = currentLive.setlist.getOrNull(idx) ?: continue
                if (targetItem.song.id != item.song.id) continue

                val smartCueIn = if (currentLive.mood == DjMood.SAD || (idx == 0 && currentLive.waveNumber == 1)) {
                    0L
                } else {
                    features.dropCueInMs.coerceIn(0L, (item.song.duration / 4L).coerceAtMost(22_000L))
                }
                val outroLead = (item.song.duration - features.outroStartMs).coerceIn(8_000L, 26_000L)

                // Recompute optimal mix style using real analyzed BPMs
                val prevBpm = currentLive.setlist.getOrNull(idx - 1)?.estimatedBpm ?: features.bpm
                val (style, durationMs) = DjTrackAnalyzer.chooseDynamicMixStyle(
                    mood = currentLive.mood,
                    intensity = currentLive.mixIntensity,
                    outgoingBpm = prevBpm,
                    incomingBpm = features.bpm,
                    trackIndex = idx
                )

                val updatedItem = targetItem.copy(
                    estimatedBpm = features.bpm,
                    beatPhaseMs = features.beatPhaseMs,
                    cueInMs = smartCueIn,
                    outroLeadMs = outroLead,
                    mixStyle = if (idx == currentLive.currentIndex) targetItem.mixStyle else style,
                    transitionDurationMs = if (idx == currentLive.currentIndex) targetItem.transitionDurationMs else durationMs,
                    isAudioAnalyzed = true
                )

                val newList = currentLive.setlist.toMutableList()
                newList[idx] = updatedItem
                _state.value = currentLive.copy(setlist = newList)
            }
        }
    }

    private fun triggerEndlessRefillIfNeeded(live: DjSessionState.Live) {
        if (live.isRefillingWave) return
        val remaining = live.setlist.lastIndex - live.currentIndex
        if (remaining > REFILL_THRESHOLD_TRACKS) return
        if (librarySnapshot.size < 4) return
        if (refillJob?.isActive == true) return

        val nextWave = live.waveNumber + 1
        _state.value = live.copy(isRefillingWave = true)

        refillJob = scope.launch {
            try {
                val exclude = HashSet<String>(recentSongIds)
                live.setlist.forEach { exclude.add(it.song.id) }
                val anchorBpm = live.setlist.lastOrNull()?.estimatedBpm
                val cachedFeatures = buildCachedFeaturesMap(librarySnapshot)

                val result = curator.curateSetlist(
                    allSongs = librarySnapshot,
                    mood = live.mood,
                    excludeSongIds = exclude,
                    waveNumber = nextWave,
                    anchorBpm = anchorBpm,
                    intensity = live.mixIntensity,
                    cachedFeatures = cachedFeatures
                )

                val latest = _state.value as? DjSessionState.Live ?: return@launch
                if (result.items.isNotEmpty()) {
                    // Avoid duplicate IDs right next to the current tail
                    val tailIds = latest.setlist.takeLast(8).map { it.song.id }.toSet()
                    val freshItems = result.items.filter { it.song.id !in tailIds }
                    if (freshItems.isNotEmpty()) {
                        appendSongsCallback?.invoke(freshItems.map { it.song })
                        _state.value = latest.copy(
                            setlist = latest.setlist + freshItems,
                            waveNumber = nextWave,
                            isRefillingWave = false,
                            poweredByGemini = latest.poweredByGemini || result.poweredByGemini
                        )
                        schedulePreAnalysisAround(latest.currentIndex)
                        return@launch
                    }
                }
                _state.value = latest.copy(isRefillingWave = false)
            } catch (err: Exception) {
                Timber.tag(TAG).w(err, "Endless DJ wave refill failed")
                val latest = _state.value as? DjSessionState.Live
                if (latest != null) _state.value = latest.copy(isRefillingWave = false)
            }
        }
    }

    private fun startMixMonitorLoop() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            while (isActive) {
                delay(MONITOR_POLL_MS)
                val live = _state.value as? DjSessionState.Live ?: break
                val player = dualPlayerEngine.masterPlayer
                val currentMediaId = player.currentMediaItem?.mediaId ?: continue

                // Check Endless DJ auto-refill proactively
                triggerEndlessRefillIfNeeded(live)

                val matchedIndex = live.setlist.indexOfFirst { it.song.id == currentMediaId }
                if (matchedIndex != -1 && matchedIndex != live.currentIndex && !live.isMixingNow) {
                    recordHistory(currentMediaId)
                    _state.value = live.copy(currentIndex = matchedIndex)
                    schedulePreAnalysisAround(matchedIndex)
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
                // Trigger slightly before detected outro silence OR based on transition length
                val desiredLeadMs = maxOf(
                    nextItem.transitionDurationMs.toLong() + 1_400L,
                    currentItem.outroLeadMs
                ).coerceAtMost((duration / 3L).coerceAtLeast(8_000L))

                if (remainingMs in 1_000L..desiredLeadMs) {
                    executeLiveDjMix(live, nextItem)
                }
            }
        }
    }

    private suspend fun executeLiveDjMix(live: DjSessionState.Live, nextItem: DjSetItem) {
        val currentItem = live.currentItem ?: return
        lastMixedFromIndex = live.currentIndex
        recordHistory(nextItem.song.id)

        _state.value = live.copy(
            isMixingNow = true,
            activeMixStyle = nextItem.mixStyle,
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
                bassSwapEnabled = live.beatmatchEnabled && nextItem.mixStyle != DjMixStyle.SMOOTH_FADE,
                outgoingBpm = currentItem.estimatedBpm,
                outgoingBeatPhaseMs = currentItem.beatPhaseMs,
                incomingBeatPhaseMs = nextItem.beatPhaseMs
            )
            dualPlayerEngine.performDjMixTransition(mixConfig)
            delay(nextItem.transitionDurationMs.toLong() + 700L)

            val latest = _state.value as? DjSessionState.Live ?: return
            val nextIdx = (live.currentIndex + 1).coerceAtMost(latest.setlist.lastIndex)
            _state.value = latest.copy(
                currentIndex = nextIdx,
                isMixingNow = false,
                activeMixStyle = null
            )
            schedulePreAnalysisAround(nextIdx)
            triggerEndlessRefillIfNeeded(_state.value as DjSessionState.Live)
        } catch (err: Exception) {
            Timber.tag(TAG).w(err, "DJ live mix failed")
            val latest = _state.value as? DjSessionState.Live ?: return
            _state.value = latest.copy(isMixingNow = false, activeMixStyle = null)
        }
    }
}
