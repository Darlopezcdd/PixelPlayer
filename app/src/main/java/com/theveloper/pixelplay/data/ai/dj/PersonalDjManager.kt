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
 * Orchestrates live Endless Personal AI DJ sessions (VirtualDJ-grade):
 * - Disables hardware audio offload while DJ mode is active so 100% of real-time DSP effects
 *   (24 dB/oct Bass Kill, Mid/Side Vocal/Beat Mashups, Color FX Sweeps, BPM Dub Echo) are audible.
 * - Curates harmonic Camelot + BPM local-only sets via Gemini (or offline harmonic fallback).
 * - Pre-analyzes upcoming local tracks on-device via [DjAudioAnalyzer] (real BPM, beat-grid phase,
 *   Camelot Key, integrated loudness for auto-gain, smart drop cue-in & outro).
 * - Endless DJ Auto-Refill when <= 3 songs remain, plus live FX Performance Pads on the active deck.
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
        private const val PREANALYZE_LOOKAHEAD = 6
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow<DjSessionState>(DjSessionState.Idle)
    val state: StateFlow<DjSessionState> = _state.asStateFlow()

    private var monitorJob: Job? = null
    private var preAnalyzeJob: Job? = null
    private var refillJob: Job? = null

    private var beatmatchEnabledPref: Boolean = true
    private var clubFastPacingPref: Boolean = true
    private var mixIntensityPref: DjMixIntensity = DjMixIntensity.CLUB_PRO
    private var lastMixedFromIndex: Int = -1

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
        voiceHost.stop()
        lastMixedFromIndex = -1

        librarySnapshot = allSongs
        playSetlistCallback = onPlaySetlist
        appendSongsCallback = onAppendSongs

        // CRITICAL: disable hardware audio offload BEFORE starting the DJ queue so every
        // sample routes through DjDeckFilterAudioProcessor for live club mixing!
        dualPlayerEngine.setDjSessionActive(true)

        _state.value = DjSessionState.Preparing(
            mood = mood,
            statusText = "Armando set armónico ${mood.displayName} con tu música local…"
        )

        scope.launch {
            val cachedFeatures = buildCachedFeaturesMap(allSongs)
            val result = curator.curateSetlist(
                allSongs = allSongs,
                mood = mood,
                excludeSongIds = recentSongIds.toSet(),
                waveNumber = 1,
                anchorBpm = null,
                anchorKey = null,
                intensity = mixIntensityPref,
                cachedFeatures = cachedFeatures
            )
            if (result.items.isEmpty()) {
                dualPlayerEngine.setDjSessionActive(false)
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
                activeLiveFx = null,
                lastDjComment = null,
                poweredByGemini = result.poweredByGemini,
                voiceEnabled = false,
                beatmatchEnabled = beatmatchEnabledPref,
                clubFastPacingEnabled = clubFastPacingPref,
                mixIntensity = mixIntensityPref,
                waveNumber = 1,
                isRefillingWave = false
            )

            schedulePreAnalysisAround(0)
            startMixMonitorLoop()
        }
    }

    fun refreshSet() {
        val current = _state.value as? DjSessionState.Live ?: return
        val playCb = playSetlistCallback ?: return
        val appendCb = appendSongsCallback ?: {}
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
            executeLiveDjMix(current, next, manualTrigger = true)
        }
    }

    fun toggleLiveFxPad(pad: DjLiveFxPad) {
        val cur = _state.value as? DjSessionState.Live ?: return
        if (cur.isMixingNow) return
        val nextPad = if (cur.activeLiveFx == pad) null else pad
        val bpm = cur.currentItem?.estimatedBpm ?: 120f
        dualPlayerEngine.setLiveFxPad(nextPad, bpm)
        _state.value = cur.copy(activeLiveFx = nextPad)
    }

    fun setVoiceEnabled(@Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        voiceHost.stop()
    }

    fun setBeatmatchEnabled(enabled: Boolean) {
        beatmatchEnabledPref = enabled
        val cur = _state.value as? DjSessionState.Live ?: return
        _state.value = cur.copy(beatmatchEnabled = enabled)
    }

    fun setClubFastPacingEnabled(enabled: Boolean) {
        clubFastPacingPref = enabled
        val cur = _state.value as? DjSessionState.Live ?: return
        _state.value = cur.copy(clubFastPacingEnabled = enabled)
    }

    fun setMixIntensity(intensity: DjMixIntensity) {
        mixIntensityPref = intensity
        val cur = _state.value as? DjSessionState.Live ?: return
        val updatedSetlist = cur.setlist.mapIndexed { idx, item ->
            if (idx <= cur.currentIndex) {
                item
            } else {
                val prev = cur.setlist.getOrNull(idx - 1)
                val (style, dur) = DjTrackAnalyzer.chooseDynamicMixStyle(
                    mood = cur.mood,
                    intensity = intensity,
                    outgoingBpm = prev?.estimatedBpm ?: item.estimatedBpm,
                    incomingBpm = item.estimatedBpm,
                    trackIndex = idx,
                    outgoingKey = prev?.camelotKey,
                    incomingKey = item.camelotKey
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
        dualPlayerEngine.setDjSessionActive(false)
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
                    features.dropCueInMs.coerceIn(0L, (item.song.duration / 4L).coerceAtMost(24_000L))
                }
                val outroLead = (item.song.duration - features.outroStartMs).coerceIn(8_000L, 26_000L)

                val prev = currentLive.setlist.getOrNull(idx - 1)
                val (style, durationMs) = DjTrackAnalyzer.chooseDynamicMixStyle(
                    mood = currentLive.mood,
                    intensity = currentLive.mixIntensity,
                    outgoingBpm = prev?.estimatedBpm ?: features.bpm,
                    incomingBpm = features.bpm,
                    trackIndex = idx,
                    outgoingKey = prev?.camelotKey,
                    incomingKey = features.camelotKey
                )

                val updatedItem = targetItem.copy(
                    estimatedBpm = features.bpm,
                    beatPhaseMs = features.beatPhaseMs,
                    cueInMs = smartCueIn,
                    peakDropMs = features.peakDropMs,
                    outroLeadMs = outroLead,
                    camelotKey = features.camelotKey,
                    loudnessDb = features.loudnessDb,
                    mixStyle = if (idx == currentLive.currentIndex) targetItem.mixStyle else style,
                    stemPlan = if (idx == currentLive.currentIndex) targetItem.stemPlan else (targetItem.stemPlan ?: DjTrackAnalyzer.defaultStemPlanFor(style)),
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
                val tail = live.setlist.lastOrNull()
                val cachedFeatures = buildCachedFeaturesMap(librarySnapshot)

                val result = curator.curateSetlist(
                    allSongs = librarySnapshot,
                    mood = live.mood,
                    excludeSongIds = exclude,
                    waveNumber = nextWave,
                    anchorBpm = tail?.estimatedBpm,
                    anchorKey = tail?.camelotKey,
                    intensity = live.mixIntensity,
                    cachedFeatures = cachedFeatures
                )

                val latest = _state.value as? DjSessionState.Live ?: return@launch
                if (result.items.isNotEmpty()) {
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

                triggerEndlessRefillIfNeeded(live)

                val matchedIndex = live.setlist.indexOfFirst { it.song.id == currentMediaId }
                if (matchedIndex != -1 && matchedIndex != live.currentIndex && !live.isMixingNow) {
                    recordHistory(currentMediaId)
                    _state.value = live.copy(currentIndex = matchedIndex, activeLiveFx = null)
                    dualPlayerEngine.setLiveFxPad(null)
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
                val desiredLeadMs = maxOf(
                    nextItem.transitionDurationMs.toLong() + 1_600L,
                    currentItem.outroLeadMs
                ).coerceAtMost((duration / 3L).coerceAtLeast(8_000L))

                // Club Fast Pacing (Set Club 90s): in Fiesta mode, fire the next festival mix
                // right after ~95s of peak playback instead of waiting 3.5 minutes per song!
                val playedInTrackMs = (position - currentItem.cueInMs).coerceAtLeast(0L)
                val clubFastTrigger = live.clubFastPacingEnabled &&
                    live.mood == DjMood.PARTY &&
                    duration > 125_000L &&
                    playedInTrackMs >= 92_000L

                if (remainingMs in 1_000L..desiredLeadMs || clubFastTrigger) {
                    executeLiveDjMix(live, nextItem, manualTrigger = false)
                }
            }
        }
    }

    private suspend fun executeLiveDjMix(
        live: DjSessionState.Live,
        nextItem: DjSetItem,
        manualTrigger: Boolean
    ) {
        val currentItem = live.currentItem ?: return
        lastMixedFromIndex = live.currentIndex
        recordHistory(nextItem.song.id)

        // Clear any live performance pad before the automated club transition takes over
        if (live.activeLiveFx != null) {
            dualPlayerEngine.setLiveFxPad(null)
        }

        // Smart Drop Cue-In:
        // - For FAKEOUT_DROP and ACAPELLA_DROP, cue directly onto the detected Peak Drop/Chorus!
        // - On manual "Mezclar ya" in Fiesta/Flow, never drop into a silent 0:00 intro!
        val effectiveCueInMs = when {
            live.mood == DjMood.SAD -> nextItem.cueInMs
            nextItem.mixStyle == DjMixStyle.FAKEOUT_DROP || nextItem.mixStyle == DjMixStyle.ACAPELLA_DROP -> {
                val dropTarget = nextItem.peakDropMs.takeIf { it > 4_000L }
                    ?: (nextItem.song.duration * 26L / 100L).coerceIn(14_000L, 48_000L)
                // Back up slightly before the peak drop for the build-up bars so Drop lands on the Slam!
                val preDropLeadMs = if (nextItem.mixStyle == DjMixStyle.FAKEOUT_DROP) 4_500L else 3_500L
                (dropTarget - preDropLeadMs).coerceIn(4_000L, (nextItem.song.duration / 2L).coerceAtLeast(8_000L))
            }
            nextItem.cueInMs >= 3_500L -> nextItem.cueInMs
            manualTrigger && nextItem.song.duration > 70_000L -> {
                (nextItem.song.duration * 18L / 100L).coerceIn(12_000L, 28_000L)
            }
            else -> nextItem.cueInMs
        }

        // Compute exact bar-locked duration so our UI spinner stays perfectly aligned with the deck swap
        val bpm = currentItem.estimatedBpm.coerceIn(70f, 175f)
        val barMs = ((60_000f / bpm) * 4f).toLong().coerceIn(1_280L, 3_440L)
        val effectiveDurationMs = if (live.beatmatchEnabled && nextItem.mixStyle != DjMixStyle.SMOOTH_FADE) {
            (nextItem.mixStyle.defaultBars * barMs).coerceIn(3_600L, 19_000L).toInt()
        } else {
            nextItem.transitionDurationMs
        }

        _state.value = live.copy(
            isMixingNow = true,
            activeMixStyle = nextItem.mixStyle,
            activeLiveFx = null
        )

        try {
            val nextMediaItem = MediaItemBuilder.build(nextItem.song)
            dualPlayerEngine.prepareNext(nextMediaItem, startPositionMs = effectiveCueInMs)

            val speedRatio = if (live.beatmatchEnabled) {
                DjTrackAnalyzer.computeBeatmatchRatio(
                    outgoingBpm = currentItem.estimatedBpm,
                    incomingBpm = nextItem.estimatedBpm
                )
            } else {
                1.0f
            }

            val mixConfig = DjMixConfig(
                transitionDurationMs = effectiveDurationMs,
                mixStyle = nextItem.mixStyle,
                incomingCueInMs = effectiveCueInMs,
                beatmatchSpeedRatio = speedRatio,
                bassSwapEnabled = live.beatmatchEnabled && nextItem.mixStyle != DjMixStyle.SMOOTH_FADE,
                outgoingBpm = currentItem.estimatedBpm,
                incomingBpm = nextItem.estimatedBpm,
                outgoingBeatPhaseMs = currentItem.beatPhaseMs,
                incomingBeatPhaseMs = nextItem.beatPhaseMs,
                outgoingLoudnessGain = DjAudioAnalyzer.computeAutoGainLinear(currentItem.loudnessDb),
                incomingLoudnessGain = DjAudioAnalyzer.computeAutoGainLinear(nextItem.loudnessDb),
                harmonicCompatible = CamelotWheel.isHarmonicMatch(currentItem.camelotKey, nextItem.camelotKey)
            )
            dualPlayerEngine.performDjMixTransition(mixConfig)
            delay(effectiveDurationMs.toLong() + 900L)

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
