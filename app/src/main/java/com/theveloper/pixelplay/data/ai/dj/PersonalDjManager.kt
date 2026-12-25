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
 * Orchestrates live Endless & Adaptive Personal AI DJ sessions:
 * - Adaptive Continuation: if a local song is already playing when you enable the DJ, keeps it
 *   playing uninterrupted as Track #1, analyzes its real BPM + Camelot Key, and seamlessly replaces
 *   only the upcoming queue after it so the DJ mixes directly out of your playing track.
 * - Seek & Skip Resilience: seeking forward dynamically compresses/adapts the upcoming mix to fit
 *   remaining time; seeking backward re-arms the mix trigger; manual Next/Prev cleanly cancels any
 *   in-flight mix and syncs the DJ to the new track.
 * - Endless DJ Auto-Refill when <= 3 songs remain, with 48-track history rotation.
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
        private const val MONITOR_POLL_MS = 400L
        private const val REFILL_THRESHOLD_TRACKS = 3
        private const val MAX_HISTORY_SIZE = 48
        private const val PREANALYZE_LOOKAHEAD = 2
        private const val PREANALYZE_BREATHER_MS = 450L
        private const val MIN_ADAPTIVE_MIX_MS = 2_200L
        private const val CLUB_FAST_PACING_MS = 92_000L

        /**
         * Pure helper that dynamically adapts a planned DJ transition to the actual remaining time
         * in the current track (e.g. when the user scrubs forward near the end of the song).
         * Returns `null` if too little audio remains (< 1.8s) to start a clean mix.
         */
        internal fun adaptTransitionToRemainingTime(
            plannedStyle: DjMixStyle,
            plannedDurationMs: Int,
            remainingMs: Long,
            manualTrigger: Boolean
        ): Pair<DjMixStyle, Int>? {
            if (remainingMs <= 0L) return plannedStyle to plannedDurationMs
            if (remainingMs < 1_800L && !manualTrigger) return null

            val maxSafeMs = (remainingMs - 550L).coerceAtLeast(MIN_ADAPTIVE_MIX_MS)
            if (plannedDurationMs.toLong() <= maxSafeMs) {
                return plannedStyle to plannedDurationMs
            }

            val adaptedDuration = maxSafeMs.toInt().coerceIn(MIN_ADAPTIVE_MIX_MS.toInt(), plannedDurationMs)
            val adaptedStyle = when {
                plannedStyle == DjMixStyle.SMOOTH_FADE -> DjMixStyle.SMOOTH_FADE
                adaptedDuration < 5_800 -> DjMixStyle.FAKEOUT_DROP
                adaptedDuration < 9_500 && (plannedStyle == DjMixStyle.MASHUP_BLEND || plannedStyle == DjMixStyle.ACAPELLA_DROP) ->
                    DjMixStyle.FILTER_ECHO_OUT
                else -> plannedStyle
            }
            return adaptedStyle to adaptedDuration
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow<DjSessionState>(DjSessionState.Idle)
    val state: StateFlow<DjSessionState> = _state.asStateFlow()

    private var monitorJob: Job? = null
    private var preAnalyzeJob: Job? = null
    private var refillJob: Job? = null
    private var activeMixJob: Job? = null

    private var beatmatchEnabledPref: Boolean = true
    private var clubFastPacingPref: Boolean = false
    private var mixIntensityPref: DjMixIntensity = DjMixIntensity.CLUB_PRO
    private var lastMixedFromIndex: Int = -1

    // Track user seeks so scrubbing forward/backward adapts naturally without double-triggering
    private var lastObservedMediaId: String? = null
    private var lastObservedPosMs: Long = 0L
    private var trackPlayAnchorPosMs: Long = 0L

    private val recentSongIds = ArrayDeque<String>(MAX_HISTORY_SIZE + 8)
    private var librarySnapshot: List<Song> = emptyList()
    private var playSetlistCallback: ((List<Song>, Song, String) -> Unit)? = null
    private var replaceUpcomingCallback: ((List<Song>) -> Unit)? = null
    private var appendSongsCallback: ((List<Song>) -> Unit)? = null

    fun startDjSession(
        mood: DjMood,
        allSongs: List<Song>,
        currentlyPlayingSong: Song? = null,
        forceFreshStart: Boolean = false,
        onPlaySetlist: (List<Song>, Song, String) -> Unit,
        onReplaceUpcomingQueue: ((List<Song>) -> Unit)? = null,
        onAppendSongs: (List<Song>) -> Unit = {}
    ) {
        monitorJob?.cancel()
        preAnalyzeJob?.cancel()
        refillJob?.cancel()
        activeMixJob?.cancel()
        voiceHost.stop()
        lastMixedFromIndex = -1
        lastObservedMediaId = null
        lastObservedPosMs = 0L
        trackPlayAnchorPosMs = 0L

        librarySnapshot = allSongs
        playSetlistCallback = onPlaySetlist
        replaceUpcomingCallback = onReplaceUpcomingQueue
        appendSongsCallback = onAppendSongs

        dualPlayerEngine.setDjSessionActive(true)

        val shouldAdaptCurrentTrack = !forceFreshStart &&
            currentlyPlayingSong != null &&
            DjTrackAnalyzer.isLocalSong(currentlyPlayingSong) &&
            onReplaceUpcomingQueue != null

        _state.value = DjSessionState.Preparing(
            mood = mood,
            statusText = if (shouldAdaptCurrentTrack) {
                "Adaptando el DJ a «${currentlyPlayingSong?.title}» sin cortar la música…"
            } else {
                "Armando set armónico ${mood.displayName} con tu música local…"
            }
        )

        scope.launch {
            val cachedFeatures = buildCachedFeaturesMap(allSongs)

            if (shouldAdaptCurrentTrack && currentlyPlayingSong != null) {
                // Analyze the currently playing track first so upcoming mixes lock to its real BPM & Key!
                val anchorFeatures = audioAnalyzer.analyzeSong(currentlyPlayingSong)
                val anchorProfile = DjTrackAnalyzer.profileSong(currentlyPlayingSong, anchorFeatures)
                val exclude = HashSet<String>(recentSongIds).apply { add(currentlyPlayingSong.id) }

                val upcomingResult = curator.curateSetlist(
                    allSongs = allSongs,
                    mood = mood,
                    excludeSongIds = exclude,
                    waveNumber = 1,
                    anchorBpm = anchorProfile.estimatedBpm,
                    anchorKey = anchorProfile.camelotKey,
                    anchorFamily = anchorProfile.genreFamily,
                    intensity = mixIntensityPref,
                    cachedFeatures = cachedFeatures + (anchorFeatures?.let { mapOf(currentlyPlayingSong.id to it) } ?: emptyMap())
                )

                if (upcomingResult.items.isEmpty()) {
                    dualPlayerEngine.setDjSessionActive(false)
                    _state.value = DjSessionState.Error("No se encontraron canciones locales suficientes para continuar el mix.")
                    return@launch
                }

                val currentItem = DjSetItem(
                    song = currentlyPlayingSong,
                    estimatedBpm = anchorProfile.estimatedBpm,
                    cueInMs = 0L,
                    peakDropMs = anchorProfile.suggestedPeakDropMs,
                    transitionDurationMs = mood.defaultTransitionMs,
                    mixStyle = mood.defaultMixStyle,
                    energyPhase = DjEnergyPhase.WARM_UP,
                    stemPlan = "Adaptado en vivo a tu canción actual",
                    beatPhaseMs = anchorProfile.beatPhaseMs,
                    outroLeadMs = anchorProfile.suggestedOutroLeadMs,
                    introVocalStartMs = anchorProfile.introVocalStartMs,
                    outroVocalEndMs = anchorProfile.outroVocalEndMs,
                    camelotKey = anchorProfile.camelotKey,
                    loudnessDb = anchorProfile.loudnessDb,
                    genreFamily = anchorProfile.genreFamily,
                    isAudioAnalyzed = anchorProfile.isAudioAnalyzed
                )

                val fullSetlist = listOf(currentItem) + upcomingResult.items.filter { it.song.id != currentlyPlayingSong.id }
                recordHistory(currentlyPlayingSong.id)
                // Seamlessly replace ONLY the queue after the playing track — zero audio cut!
                onReplaceUpcomingQueue?.invoke(fullSetlist.drop(1).map { it.song })

                val startPos = dualPlayerEngine.masterPlayer.currentPosition.coerceAtLeast(0L)
                lastObservedMediaId = currentlyPlayingSong.id
                lastObservedPosMs = startPos
                trackPlayAnchorPosMs = startPos

                _state.value = DjSessionState.Live(
                    mood = mood,
                    setlist = fullSetlist,
                    currentIndex = 0,
                    isMixingNow = false,
                    activeMixStyle = null,
                    activeLiveFx = null,
                    lastDjComment = null,
                    poweredByGemini = upcomingResult.poweredByGemini,
                    voiceEnabled = false,
                    beatmatchEnabled = beatmatchEnabledPref,
                    clubFastPacingEnabled = clubFastPacingPref,
                    mixIntensity = mixIntensityPref,
                    waveNumber = 1,
                    isRefillingWave = false
                )

                schedulePreAnalysisAround(1)
                startMixMonitorLoop()
                return@launch
            }

            // Fresh start when nothing local is playing or user tapped "Nuevo"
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

            lastObservedMediaId = first.song.id
            lastObservedPosMs = 0L
            trackPlayAnchorPosMs = 0L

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
            currentlyPlayingSong = null,
            forceFreshStart = true,
            onPlaySetlist = playCb,
            onReplaceUpcomingQueue = replaceUpcomingCallback,
            onAppendSongs = appendCb
        )
    }

    fun mixNow() {
        val current = _state.value as? DjSessionState.Live ?: return
        if (current.isMixingNow || dualPlayerEngine.isTransitionRunning()) return
        val next = current.nextItem ?: return
        activeMixJob?.cancel()
        activeMixJob = scope.launch {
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
        activeMixJob?.cancel()
        monitorJob = null
        preAnalyzeJob = null
        refillJob = null
        activeMixJob = null
        lastMixedFromIndex = -1
        lastObservedMediaId = null
        voiceHost.stop()
        dualPlayerEngine.cancelNext()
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
            val start = centerIndex.coerceIn(0, liveSnapshot.setlist.lastIndex)
            val end = (start + PREANALYZE_LOOKAHEAD).coerceAtMost(liveSnapshot.setlist.lastIndex)
            for (idx in start..end) {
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
                    features.dropCueInMs.coerceIn(0L, 12_000L)
                }
                val outroLead = if (features.outroVocalEndMs > 0L) {
                    (item.song.duration - minOf(features.outroStartMs, features.outroVocalEndMs))
                        .coerceIn(8_000L, 16_000L)
                } else {
                    (item.song.duration - features.outroStartMs).coerceIn(8_000L, 16_000L)
                }

                val prev = currentLive.setlist.getOrNull(idx - 1)
                val updatedFamily = DjTrackAnalyzer.classifyGenreFamily(item.song, features)
                val (style, durationMs) = DjTrackAnalyzer.chooseDynamicMixStyle(
                    mood = currentLive.mood,
                    intensity = currentLive.mixIntensity,
                    outgoingBpm = prev?.estimatedBpm ?: features.bpm,
                    incomingBpm = features.bpm,
                    trackIndex = idx,
                    outgoingKey = prev?.camelotKey,
                    incomingKey = features.camelotKey,
                    bothAnalyzed = (prev?.isAudioAnalyzed == true),
                    incomingIntroVocalMs = features.introVocalStartMs,
                    outgoingFamily = prev?.genreFamily ?: updatedFamily,
                    incomingFamily = updatedFamily
                )

                val updatedItem = targetItem.copy(
                    estimatedBpm = features.bpm,
                    beatPhaseMs = features.beatPhaseMs,
                    cueInMs = smartCueIn,
                    peakDropMs = features.peakDropMs,
                    outroLeadMs = outroLead,
                    introVocalStartMs = features.introVocalStartMs,
                    outroVocalEndMs = features.outroVocalEndMs,
                    camelotKey = features.camelotKey,
                    loudnessDb = features.loudnessDb,
                    genreFamily = updatedFamily,
                    mixStyle = if (idx == currentLive.currentIndex) targetItem.mixStyle else style,
                    stemPlan = if (idx == currentLive.currentIndex) targetItem.stemPlan else "${updatedFamily.label} · ${DjTrackAnalyzer.defaultStemPlanFor(style)}",
                    transitionDurationMs = if (idx == currentLive.currentIndex) targetItem.transitionDurationMs else durationMs,
                    isAudioAnalyzed = true
                )

                val newList = currentLive.setlist.toMutableList()
                newList[idx] = updatedItem
                _state.value = currentLive.copy(setlist = newList)
                // Give UI & audio threads a breather between background song analyses
                delay(PREANALYZE_BREATHER_MS)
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
                    anchorFamily = tail?.genreFamily,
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
                val position = player.currentPosition.coerceAtLeast(0L)
                val duration = player.duration

                // If a mix flag got out of sync after a user seek/skip cancelled the engine, clear it immediately
                if (live.isMixingNow && !dualPlayerEngine.isTransitionRunning()) {
                    _state.value = live.copy(isMixingNow = false, activeMixStyle = null)
                    continue
                }

                triggerEndlessRefillIfNeeded(live)

                // Handle manual track skips (Next/Prev) cleanly
                val matchedIndex = live.setlist.indexOfFirst { it.song.id == currentMediaId }
                if (matchedIndex != -1 && matchedIndex != live.currentIndex && !live.isMixingNow) {
                    recordHistory(currentMediaId)
                    lastMixedFromIndex = -1
                    lastObservedMediaId = currentMediaId
                    lastObservedPosMs = position
                    trackPlayAnchorPosMs = position
                    _state.value = live.copy(currentIndex = matchedIndex, activeLiveFx = null)
                    dualPlayerEngine.setLiveFxPad(null)
                    schedulePreAnalysisAround(matchedIndex)
                    continue
                }

                // Detect manual user seek forward / backward on the same track
                if (currentMediaId == lastObservedMediaId && !live.isMixingNow) {
                    if (position < lastObservedPosMs - 3_000L) {
                        // User rewound: re-arm mix trigger and reset fast-pacing anchor
                        lastMixedFromIndex = -1
                        trackPlayAnchorPosMs = position
                    } else if (position > lastObservedPosMs + 4_000L) {
                        // User scrubbed forward: re-anchor fast-pacing so it only triggers if near outro
                        trackPlayAnchorPosMs = position
                        lastMixedFromIndex = -1
                    }
                } else if (currentMediaId != lastObservedMediaId) {
                    lastObservedMediaId = currentMediaId
                    trackPlayAnchorPosMs = position
                }
                lastObservedPosMs = position

                if (live.isMixingNow || !player.isPlaying) continue
                val currentItem = live.currentItem ?: continue
                val nextItem = live.nextItem ?: continue
                if (lastMixedFromIndex == live.currentIndex) continue
                if (duration <= 0L || position < 3_000L) continue

                val remainingMs = duration - position
                val desiredLeadMs = maxOf(
                    nextItem.transitionDurationMs.toLong() + 1_600L,
                    currentItem.outroLeadMs
                ).coerceAtMost((duration / 3L).coerceAtLeast(8_000L))

                val continuousPlayedMs = (position - trackPlayAnchorPosMs).coerceAtLeast(0L)
                val clubFastTrigger = live.clubFastPacingEnabled &&
                    live.mood == DjMood.PARTY &&
                    duration > 125_000L &&
                    continuousPlayedMs >= CLUB_FAST_PACING_MS

                if (remainingMs in 1_800L..desiredLeadMs || clubFastTrigger) {
                    activeMixJob?.cancel()
                    activeMixJob = scope.launch {
                        executeLiveDjMix(live, nextItem, manualTrigger = false)
                    }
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
        val player = dualPlayerEngine.masterPlayer
        val duration = player.duration
        val position = player.currentPosition.coerceAtLeast(0L)
        val remainingMs = if (duration > 0L) (duration - position).coerceAtLeast(0L) else Long.MAX_VALUE

        // Re-evaluate best musical transition using latest real analyzed BPMs, Camelot keys, family & VAD
        val (resolvedStyle, resolvedDurMs) = DjTrackAnalyzer.chooseDynamicMixStyle(
            mood = live.mood,
            intensity = live.mixIntensity,
            outgoingBpm = currentItem.estimatedBpm,
            incomingBpm = nextItem.estimatedBpm,
            trackIndex = live.currentIndex + 1,
            outgoingKey = currentItem.camelotKey,
            incomingKey = nextItem.camelotKey,
            bothAnalyzed = currentItem.isAudioAnalyzed && nextItem.isAudioAnalyzed,
            incomingIntroVocalMs = nextItem.introVocalStartMs,
            outgoingFamily = currentItem.genreFamily,
            incomingFamily = nextItem.genreFamily
        )

        // Cap blend duration to the real vocal-free window so Track A & Track B voices NEVER collide
        val vocalFreeDurMs = if (resolvedStyle == DjMixStyle.BASS_SWAP && nextItem.isAudioAnalyzed) {
            minOf(resolvedDurMs.toLong(), nextItem.introVocalStartMs.coerceAtLeast(5_500L)).toInt()
        } else {
            resolvedDurMs
        }

        val adapted = adaptTransitionToRemainingTime(
            plannedStyle = resolvedStyle,
            plannedDurationMs = vocalFreeDurMs,
            remainingMs = remainingMs,
            manualTrigger = manualTrigger
        ) ?: return

        val (effectiveStyle, effectiveDurationMs) = adapted
        lastMixedFromIndex = live.currentIndex
        recordHistory(nextItem.song.id)

        if (live.activeLiveFx != null) {
            dualPlayerEngine.setLiveFxPad(null)
        }

        // Start incoming track right on its detected First-Beat Hot Cue #1 (0..12s, NEVER past singing!)
        val effectiveCueInMs = if (live.mood == DjMood.SAD) {
            0L
        } else {
            nextItem.cueInMs.coerceIn(0L, 12_000L)
        }

        _state.value = live.copy(
            isMixingNow = true,
            activeMixStyle = effectiveStyle,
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
                mixStyle = effectiveStyle,
                incomingCueInMs = effectiveCueInMs,
                beatmatchSpeedRatio = speedRatio,
                bassSwapEnabled = live.beatmatchEnabled && effectiveStyle != DjMixStyle.SMOOTH_FADE,
                outgoingBpm = currentItem.estimatedBpm,
                incomingBpm = nextItem.estimatedBpm,
                outgoingBeatPhaseMs = currentItem.beatPhaseMs,
                incomingBeatPhaseMs = nextItem.beatPhaseMs,
                outgoingLoudnessGain = DjAudioAnalyzer.computeAutoGainLinear(currentItem.loudnessDb),
                incomingLoudnessGain = DjAudioAnalyzer.computeAutoGainLinear(nextItem.loudnessDb),
                harmonicCompatible = CamelotWheel.isHarmonicMatch(currentItem.camelotKey, nextItem.camelotKey)
            )
            dualPlayerEngine.performDjMixTransition(mixConfig)

            // Wait dynamically until the transition finishes OR is cancelled by a user seek/skip
            val maxWaitMs = effectiveDurationMs.toLong() + 4_000L
            var waited = 0L
            delay(150L)
            while (dualPlayerEngine.isTransitionRunning() && waited < maxWaitMs) {
                delay(120L)
                waited += 120L
            }

            val latest = _state.value as? DjSessionState.Live ?: return
            val actualMediaId = dualPlayerEngine.masterPlayer.currentMediaItem?.mediaId
            val resolvedIndex = latest.setlist.indexOfFirst { it.song.id == actualMediaId }
                .takeIf { it != -1 }
                ?: latest.currentIndex

            val newPos = dualPlayerEngine.masterPlayer.currentPosition.coerceAtLeast(0L)
            lastObservedMediaId = actualMediaId
            lastObservedPosMs = newPos
            trackPlayAnchorPosMs = newPos
            if (resolvedIndex == latest.currentIndex) {
                // Transition was cancelled by a user seek — re-arm so outro can mix later!
                lastMixedFromIndex = -1
            } else {
                // Sustain RMS Auto-Gain smoothly on the newly active deck so car volume stays even
                latest.setlist.getOrNull(resolvedIndex)?.let { activeItem ->
                    val sustainedVol = DjAudioAnalyzer.computeAutoGainLinear(activeItem.loudnessDb).coerceIn(0.60f, 1.0f)
                    runCatching { dualPlayerEngine.masterPlayer.volume = sustainedVol }
                }
            }

            _state.value = latest.copy(
                currentIndex = resolvedIndex,
                isMixingNow = false,
                activeMixStyle = null
            )
            schedulePreAnalysisAround(resolvedIndex)
            triggerEndlessRefillIfNeeded(_state.value as DjSessionState.Live)
        } catch (err: Exception) {
            Timber.tag(TAG).w(err, "DJ live mix failed")
            val latest = _state.value as? DjSessionState.Live ?: return
            lastMixedFromIndex = -1
            _state.value = latest.copy(isMixingNow = false, activeMixStyle = null)
        }
    }
}
