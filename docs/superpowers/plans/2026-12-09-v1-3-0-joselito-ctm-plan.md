# PixelPlayer v1.3.0 (`1.3.0 - JOSELITO CTM`) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Deliver `1.3.0 - JOSELITO CTM` (`versionCode = 12`) with (1) complete Bluetooth AVRCP metadata + artwork for vehicle head units, (2) targeted fluidity/responsiveness improvements, and (3) PixelPlayer Linux Connect (Fedora `pixelplay-connectd` daemon + native Caelestia Dynamic Island + Android Easter-Egg bottom pill & music-only LAN handoff).

**Architecture:** Three cleanly isolated tracks: (A) enrich `MediaItemBuilder` + `MusicService` artwork URI grants on track transitions for Bluetooth AVRCP; (B) trigger immediate incremental library sync after Deezload downloads and tighten hot-path allocations; (C) add a self-contained `linux-connect/` Python daemon (`aiohttp` + `mpv` IPC + MPRIS2 + `avahi-publish`), a native Caelestia Quickshell Dynamic Island module (`modules/pixelplay/`), and an isolated Android `data/service/linuxconnect/` package reusing the existing `MediaFileHttpServerService`.

**Tech Stack:** Kotlin, Jetpack Compose (Material 3), Media3, Hilt, DataStore, OkHttp 5 WebSocket, Ktor CIO (`MediaFileHttpServerService`), Android `NsdManager`; Python 3 (`aiohttp`, `dbus-next`, `pytest`), `mpv`, `avahi-publish`, `systemd --user`, Quickshell QML (`Caelestia`).

**Spec:** [2026-12-09-pixelplay-linux-connect-design.md](file:///home/ddlopezc/Documentos/pixel%20player%20by%20darlopc/PixelPlayer/docs/superpowers/specs/2026-12-09-pixelplay-linux-connect-design.md)

## Global Constraints

- Preserve all existing **Deezload** (`DeezloadBotService`, `SearchScreen` inline, SAF folder picker) and **OTA Updater** (`AppUpdateManager`, `OtaUpdateComponents`) functionality untouched.
- **NEVER** remove `applicationIdSuffix = ".debug"` from `buildTypes.release` in `app/build.gradle.kts`.
- **NEVER** commit `vz-pixelplay.jks`, `keystore.properties`, or `local.properties`.
- Keep version name format `1.3.0 - JOSELITO CTM` (`APP_VERSION_CODE=12`) in `gradle.properties`.
- Android Linux Connect UI is an invisible **Easter Egg**: zero settings clutter; bottom pill auto-dismisses after ~7 seconds if ignored; invisible when no Linux daemon is on LAN.
- Caelestia pairing Dynamic Island prompt has **no auto-dismiss timeout** (stays visible until Accept or Reject is clicked).

## Review Focus

1. **Bluetooth AVRCP cover art permissions on track change:** `com.android.bluetooth` / `com.google.android.bluetooth` must be granted `FLAG_GRANT_READ_URI_PERMISSION` on every `onMediaItemTransition`, not only on initial `onConnect`, and `MediaMetadata` must populate `displayTitle`, `subtitle`, `albumArtist`, `genre`, `trackNumber`, `recordingYear`, and `durationMs` (pinned in Task 1 test).
2. **Unauthenticated playback command rejection:** `pixelplay-connectd` must reject any `load_track`/`play`/`pause`/`seek`/`set_volume` frame arriving before `auth_ok` or `pair_accepted` and close the socket (pinned in Task 3 test).
3. **Second device contention (`busy`):** If a second phone attempts to connect while another phone has an active authenticated session, `pixelplay-connectd` must return `{"type": "busy"}` without interrupting playback (pinned in Task 3 test).
4. **Auto-dismiss vs pairing persistence:** Android bottom pill must auto-dismiss after 7s and stay dismissed for the session; tapping `Conectar` must cancel the auto-dismiss timer and enter `PairingPending` (pinned in Task 5 test).
5. **Network drop during Linux Connect playback:** WebSocket failure/close while `Connected` must transition Android to `Idle` and keep local ExoPlayer paused at the last known position (never blaring phone speakers) while Fedora stops `mpv` and retracts the island (pinned in Tasks 3 & 5 tests).

---

### Task 1: Fix Bluetooth AVRCP Full Metadata & Vehicle Artwork

**Files:**
- Modify: `app/src/main/java/com/theveloper/pixelplay/utils/MediaItemBuilder.kt:100-127,271-306`
- Modify: `app/src/main/java/com/theveloper/pixelplay/data/service/MusicService.kt:2956-2984` (and `onMediaItemTransition` listener)
- Test: `app/src/test/java/com/theveloper/pixelplay/utils/MediaItemBuilderAvrcpTest.kt`

**Interfaces:**
- Produces: `MediaItemBuilder.build(song: Song)` and `MediaItemBuilder.buildForExternalController(context: Context, song: Song)` populating complete AVRCP fields (`title`, `displayTitle`, `artist`, `subtitle`, `albumTitle`, `albumArtist`, `genre`, `trackNumber`, `recordingYear`, `durationMs`, `artworkUri`), plus `MusicService.grantArtworkUriPermissionsForBluetoothAndExternal(mediaItem: MediaItem)` invoked on every track transition.

- [ ] **Step 1: Write the failing unit test `MediaItemBuilderAvrcpTest.kt`**

```kotlin
class MediaItemBuilderAvrcpTest {
    @Test
    fun `build populates full AVRCP metadata fields for car head units`() {
        val song = Song(
            id = "42",
            title = "Midnight City",
            artist = "M83",
            artistId = 1L,
            album = "Hurry Up, We're Dreaming",
            albumId = 2L,
            albumArtist = "M83",
            path = "/storage/emulated/0/Music/midnight.flac",
            contentUriString = "content://media/external/audio/media/42",
            albumArtUriString = "content://media/external/audio/albumart/2",
            duration = 243_000L,
            genre = "Electronic",
            trackNumber = 2,
            year = 2011
        )

        val metadata = MediaItemBuilder.build(song).mediaMetadata

        assertEquals("Midnight City", metadata.title?.toString())
        assertEquals("Midnight City", metadata.displayTitle?.toString())
        assertEquals("M83", metadata.artist?.toString())
        assertEquals("M83", metadata.subtitle?.toString())
        assertEquals("Hurry Up, We're Dreaming", metadata.albumTitle?.toString())
        assertEquals("M83", metadata.albumArtist?.toString())
        assertEquals("Electronic", metadata.genre?.toString())
        assertEquals(2, metadata.trackNumber)
        assertEquals(2011, metadata.recordingYear)
        assertEquals(243_000L, metadata.durationMs)
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests "com.theveloper.pixelplay.utils.MediaItemBuilderAvrcpTest"`
Expected: FAIL because `displayTitle`, `subtitle`, `albumArtist`, `genre`, `trackNumber`, `recordingYear`, `durationMs` are null.

- [ ] **Step 3: Enrich `buildMediaMetadataForSong` in `MediaItemBuilder.kt` and Bluetooth URI grants in `MusicService.kt`**

- In `MediaItemBuilder.buildMediaMetadataForSong(song, exposedArtworkUri)`:
  - Set `displayTitle = song.title`, `subtitle = song.displayArtist`, `albumArtist = song.albumArtist?.takeIf { it.isNotBlank() } ?: song.displayArtist`.
  - Set `genre` when `!song.genre.isNullOrBlank()`.
  - Set `trackNumber` when `song.trackNumber > 0`, `recordingYear` when `song.year > 0`, `durationMs` when `song.duration > 0L`.
- In `MusicService.kt`:
  - Define `BLUETOOTH_AVRCP_PACKAGES = listOf("com.android.bluetooth", "com.google.android.bluetooth", "com.android.systemui")`.
  - When a `MediaItem` transitions (`onMediaItemTransition`) or metadata updates, resolve `SharedArtworkContentProvider` / `FileProvider` `content://` URI for the current item on `Dispatchers.IO` and grant `FLAG_GRANT_READ_URI_PERMISSION` to `BLUETOOTH_AVRCP_PACKAGES` and all currently connected external `MediaSession` controllers.
  - Also ensure `MediaItemBuilder.externalControllerArtworkUri(this, rawUri)` is used when exposing `artworkUri` to external controllers and when resolving artwork in `grantArtworkUriPermissions`.

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :app:testDebugUnitTest --tests "com.theveloper.pixelplay.utils.MediaItemBuilderAvrcpTest"`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/theveloper/pixelplay/utils/MediaItemBuilder.kt \
        app/src/main/java/com/theveloper/pixelplay/data/service/MusicService.kt \
        app/src/test/java/com/theveloper/pixelplay/utils/MediaItemBuilderAvrcpTest.kt
git commit -m "fix(bluetooth): populate full AVRCP metadata fields and grant artwork URI permissions on track change"
```

---

### Task 2: Fluidity & Responsiveness Wins (Immediate Deezload Sync + Fast Scroll/Render Polish)

**Files:**
- Modify: `app/src/main/java/com/theveloper/pixelplay/data/telegram/DeezloadBotService.kt` (trigger `syncManager.incrementalSync()` after `MediaScannerConnection.scanFile` completes)
- Modify: `app/src/main/java/com/theveloper/pixelplay/data/service/MusicService.kt` (ensure Bluetooth permission grants run off main thread via `Dispatchers.IO`)
- Test: existing unit test suite (`AlbumGroupingUtilsTest`, `DeezloadDownloadPathHelperTest`, `AppUpdateManagerTest`)

**Interfaces:**
- Consumes: `SyncManager.incrementalSync()` injected into `DeezloadBotService`.
- Produces: Newly downloaded Deezload tracks appear immediately in the library without waiting for delayed MediaStore observers.

- [ ] **Step 1: Inject `SyncManager` into `DeezloadBotService` and invoke `syncManager.incrementalSync()` inside the `MediaScannerConnection.scanFile` callback (and SAF save path)**

- [ ] **Step 2: Audit hot-path recomposition/IO in `SearchScreen.kt` and `HomeScreen.kt` for any remaining main-thread work or unstable lambdas and apply targeted fixes if found**

- [ ] **Step 3: Run verification tests**

Run: `./gradlew :app:compileDebugKotlin :app:testDebugUnitTest --tests "com.theveloper.pixelplay.data.worker.AlbumGroupingUtilsTest" --tests "com.theveloper.pixelplay.data.telegram.DeezloadDownloadPathHelperTest" --tests "com.theveloper.pixelplay.data.update.AppUpdateManagerTest"`
Expected: PASS

- [ ] **Step 4: Commit**

```bash
git add app/src/main/java/com/theveloper/pixelplay/data/telegram/DeezloadBotService.kt
git commit -m "perf(deezload,ux): trigger immediate incremental library sync after downloads"
```

---

### Task 3: Fedora Daemon `pixelplay-connectd` (`linux-connect/`)

**Files:**
- Create: `linux-connect/config.py`
- Create: `linux-connect/mpv_controller.py`
- Create: `linux-connect/mpris_service.py`
- Create: `linux-connect/avahi_advertiser.py`
- Create: `linux-connect/server.py`
- Create: `linux-connect/main.py`
- Create: `linux-connect/requirements.txt`
- Create: `linux-connect/pixelplay-connectd.service`
- Create: `linux-connect/install-fedora.sh`
- Test: `linux-connect/tests/test_server.py`

**Interfaces:**
- Produces:
  - LAN WebSocket `ws://0.0.0.0:47891/ws` implementing protocol v1 (`hello`, `auth_ok`, `auth_required`, `pair_request`, `pair_accepted`, `pair_rejected`, `busy`, `load_track`, `play`, `pause`, `seek`, `set_volume`, `device_status`, `disconnect`, `playback_state`, `track_ended`, `remote_action`).
  - Local UI WebSocket `ws://127.0.0.1:47892/ui` pushing JSON UI snapshots (`uiState`: `idle|pairing|connected_banner|compact|disconnected`, `deviceName`, `batteryPct`, `trackTitle`, `trackArtist`, `artUrl`, `isPlaying`, `volume`) and accepting `{ "action": "accept_pairing" | "reject_pairing" | "toggle_play" | "next" | "previous" | "disconnect" }`.
  - MPRIS2 service `org.mpris.MediaPlayer2.pixelplay` on session D-Bus.
  - mDNS `_pixelplay._tcp` on port `47891` with TXT `v=1`, `id=<hostId>`, `os=fedora`, `name=<hostName>`.

- [ ] **Step 1: Write failing tests in `linux-connect/tests/test_server.py`**

Cover:
1. `test_unauthenticated_playback_command_rejected`: sending `load_track` or `play` before auth returns error and closes socket.
2. `test_pairing_accept_persists_token_and_allows_reconnect`: `pair_request` pushes `pairing` to UI client → UI sends `accept_pairing` → phone gets `pair_accepted` with 64-hex `authToken` → `paired.json` has `0600` mode → second connection with `hello` + `authToken` gets `auth_ok` immediately.
3. `test_pairing_reject_closes_connection_and_resets_ui`: UI sends `reject_pairing` → phone gets `pair_rejected` and UI returns to `idle`.
4. `test_second_phone_gets_busy_while_connected`: while phone A is authenticated, phone B sending `hello` receives `{"type": "busy"}` without stopping phone A.
5. `test_disconnect_stops_mpv_and_emits_disconnected_ui`: closing phone WS stops playback and broadcasts `disconnected` to UI.

- [ ] **Step 2: Run pytest to verify failure**

Run: `cd linux-connect && pytest tests/test_server.py -v`
Expected: FAIL (modules not created yet).

- [ ] **Step 3: Implement `config.py`, `mpv_controller.py`, `mpris_service.py`, `avahi_advertiser.py`, `server.py`, `main.py`, `pixelplay-connectd.service`, `install-fedora.sh`**

- Use `hmac.compare_digest` for token verification and `os.chmod(paired_path, 0o600)`.
- `mpv_controller.py` uses `mpv --no-video --idle=yes --audio-display=no --input-ipc-server=<sock>` and watches `end-file` events to emit `track_ended`.
- `server.py` accepts pluggable `PlayerController` and `MprisBridge` interfaces so tests run fast with in-memory fakes.

- [ ] **Step 4: Run pytest to verify all 5 tests pass**

Run: `cd linux-connect && .venv/bin/pytest tests/test_server.py -v`
Expected: 5 passed.

- [ ] **Step 5: Commit**

```bash
git add linux-connect/
git commit -m "feat(linux-connect): add Fedora pixelplay-connectd daemon with closed pairing, mpv IPC, and MPRIS2"
```

---

### Task 4: Native Caelestia Dynamic Island Module (`~/.config/quickshell/caelestia/`)

**Files:**
- Create: `linux-connect/caelestia/services/PixelPlayConnect.qml`
- Create: `linux-connect/caelestia/modules/pixelplay/PixelPlayIsland.qml`
- Install to: `~/.config/quickshell/caelestia/services/PixelPlayConnect.qml`
- Install to: `~/.config/quickshell/caelestia/modules/pixelplay/PixelPlayIsland.qml`
- Modify: `~/.config/quickshell/caelestia/shell.qml` (import `"modules/pixelplay"` and add `PixelPlayIsland {}`)

**Interfaces:**
- Consumes: `ws://127.0.0.1:47892/ui` from `pixelplay-connectd` and `Colours.palette` from Caelestia's `qs.services`.
- Produces: Top-center spring-animated Dynamic Island with the 5 spec states (`idle`, persistent `pairing` with `[Aceptar]`/`[Rechazar]`, 3.5s `connected_banner` with device name + battery %, `compact` drop expandable on hover with mini controls, 1.5s `disconnected`).

- [ ] **Step 1: Verify available QML WebSocket module in Quickshell on Fedora**

Run: `qs -h` / check `QtWebSockets` availability; if `QtWebSockets` is available use `WebSocket`, otherwise use a tiny `Process` Python stdin/stdout JSON bridge (`linux-connect/ui_bridge.py`) so Quickshell never crashes on missing Qt plugins.

- [ ] **Step 2: Create `PixelPlayConnect.qml` and `PixelPlayIsland.qml` in `linux-connect/caelestia/`**

- Use `PanelWindow` with `anchors.top: true`, centered horizontally, `WlrLayer.Overlay`, transparent background, `implicitWidth`/`implicitHeight` animated via `NumberAnimation` / `SpringAnimation` (`OutBack` / M3 expressive curves).
- Style with `Colours.palette.m3surfaceContainerHigh`, `m3onSurface`, `m3primary`, `m3error`.
- Ensure `pairing` has **no** timer; `connected_banner` auto-transitions to `compact` after `3500ms`; `disconnected` auto-transitions to `idle` after `1500ms`.

- [ ] **Step 3: Install into `~/.config/quickshell/caelestia/` and verify Quickshell reloads cleanly with zero QML errors**

Run: `linux-connect/install-fedora.sh` and check `journalctl --user -u pixelplay-connectd -n 20` + live test simulating `pairing` → `connected_banner` → `compact` on Hyprland.

- [ ] **Step 4: Commit repo copy**

```bash
git add linux-connect/caelestia/ linux-connect/install-fedora.sh
git commit -m "feat(caelestia): add native Dynamic Island QML module for PixelPlayer Linux Connect"
```

---

### Task 5: Android Linux Connect Core (`data/service/linuxconnect/`)

**Files:**
- Create: `app/src/main/java/com/theveloper/pixelplay/data/service/linuxconnect/LinuxConnectModels.kt`
- Create: `app/src/main/java/com/theveloper/pixelplay/data/service/linuxconnect/LinuxConnectProtocol.kt`
- Create: `app/src/main/java/com/theveloper/pixelplay/data/service/linuxconnect/LinuxConnectDiscovery.kt`
- Create: `app/src/main/java/com/theveloper/pixelplay/data/service/linuxconnect/LinuxConnectSessionManager.kt`
- Modify: `app/src/main/java/com/theveloper/pixelplay/data/preferences/UserPreferencesRepository.kt` (add `LINUX_CONNECT_PAIRED_TOKENS` and `LINUX_CONNECT_DEVICE_ID`)
- Test: `app/src/test/java/com/theveloper/pixelplay/data/service/linuxconnect/LinuxConnectProtocolTest.kt`
- Test: `app/src/test/java/com/theveloper/pixelplay/data/service/linuxconnect/LinuxConnectSessionManagerTest.kt`

**Interfaces:**
- Produces:
  - `LinuxConnectSessionManager.state: StateFlow<LinuxConnectState>`
  - `connect(device: DiscoveredLinuxDevice)`, `disconnect()`, `dismissBannerForSession()`
  - `sendTrack(song: Song, positionMs: Long, autoPlay: Boolean)`, `sendPlay()`, `sendPause()`, `sendSeek(positionMs: Long)`, `sendVolume(volume: Float)`
  - `remoteEvents: SharedFlow<LinuxRemoteEvent>` (`TrackEnded`, `Next`, `Previous`, `TogglePlay`, `Disconnected`).

- [ ] **Step 1: Write failing tests `LinuxConnectProtocolTest.kt` and `LinuxConnectSessionManagerTest.kt`**

Cover:
- Round-trip serialization of `hello`, `pair_request`, `load_track`, `playback_state`, `track_ended`, `remote_action`, `busy`.
- Malformed JSON returns `null` without throwing.
- Pairing flow saves token; subsequent connect sends saved token; auto-dismiss transitions banner after 7s and cancels timer when `connect()` is tapped; WebSocket drop emits `Disconnected` and resets to `Idle`.

- [ ] **Step 2: Run unit tests to verify failure**

Run: `./gradlew :app:testDebugUnitTest --tests "com.theveloper.pixelplay.data.service.linuxconnect.*"`
Expected: FAIL (classes not created).

- [ ] **Step 3: Implement models, protocol, discovery (`NsdManager`), DataStore token persistence, and `LinuxConnectSessionManager`**

- Reuse `MediaFileHttpServerService` (starting it when needed and updating `CastSessionSecurity` allowlist with the connected Fedora IP + active song ID so `/song/{id}?auth=...` and `/art/{id}?auth=...` stream securely in original quality).
- Read device name (`Build.MODEL`) and battery percentage (`BatteryManager.BATTERY_PROPERTY_CAPACITY`).

- [ ] **Step 4: Run unit tests to verify pass**

Run: `./gradlew :app:testDebugUnitTest --tests "com.theveloper.pixelplay.data.service.linuxconnect.*"`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/theveloper/pixelplay/data/service/linuxconnect/ \
        app/src/main/java/com/theveloper/pixelplay/data/preferences/UserPreferencesRepository.kt \
        app/src/test/java/com/theveloper/pixelplay/data/service/linuxconnect/
git commit -m "feat(android): add PixelPlayer Linux Connect discovery, protocol, and session manager"
```

---

### Task 6: Android Music-Only Handoff & Easter-Egg Bottom Pill UI

**Files:**
- Create: `app/src/main/java/com/theveloper/pixelplay/presentation/components/LinuxConnectOverlay.kt`
- Modify: `app/src/main/java/com/theveloper/pixelplay/presentation/viewmodel/PlayerViewModel.kt` (inject `LinuxConnectSessionManager`, wire music-only handoff for play/pause/seek/next/previous/track-change and `remoteEvents`)
- Modify: `app/src/main/java/com/theveloper/pixelplay/MainActivity.kt` (mount `LinuxConnectOverlay` at root scaffold and start/stop discovery with lifecycle)

**Interfaces:**
- Consumes: `LinuxConnectSessionManager` from Task 5.
- Produces: Bottom Material 3 Easter-Egg pill (`Fedora detectado · Conectar`, auto-hides after 7s), `Acepta en Fedora…` pending pill, subtle connected trigger with Volume/Disconnect sheet, and seamless music-only handoff.

- [ ] **Step 1: Implement `LinuxConnectOverlay.kt`**

- Slide-up `AnimatedVisibility` bottom pill (`Fedora detectado · Conectar`) with 7-second `LaunchedEffect` auto-dismiss.
- `PairingPending` state pill (`Acepta en Fedora…`).
- Subtle connected badge + bottom sheet with Fedora volume slider and `Desconectar` button.

- [ ] **Step 2: Wire handoff in `PlayerViewModel.kt` and mount overlay in `MainActivity.kt`**

- On transition to `Connected`: pause local ExoPlayer, keep queue, call `linuxConnectSessionManager.sendTrack(currentSong, currentPositionMs, autoPlay = true)`.
- While `Connected`: route `playPause`, `next`, `previous`, `seekTo`, and track selection to Fedora; on `TrackEnded` advance queue and send next track; on `Disconnected` keep local player paused at last known position.

- [ ] **Step 3: Compile and run unit tests**

Run: `./gradlew :app:compileDebugKotlin :app:testDebugUnitTest --tests "com.theveloper.pixelplay.data.service.linuxconnect.*" --tests "com.theveloper.pixelplay.utils.MediaItemBuilderAvrcpTest"`
Expected: BUILD SUCCESSFUL, all tests PASS.

- [ ] **Step 4: Commit**

```bash
git add app/src/main/java/com/theveloper/pixelplay/presentation/components/LinuxConnectOverlay.kt \
        app/src/main/java/com/theveloper/pixelplay/presentation/viewmodel/PlayerViewModel.kt \
        app/src/main/java/com/theveloper/pixelplay/MainActivity.kt
git commit -m "feat(android): wire Linux Connect music-only handoff and Easter-Egg bottom pill"
```

---

### Task 7: Bump Version to `1.3.0 - JOSELITO CTM` (`versionCode = 12`) & Full Verification

**Files:**
- Modify: `gradle.properties` (`APP_VERSION_NAME=1.3.0 - JOSELITO CTM`, `APP_VERSION_CODE=12`)

- [ ] **Step 1: Update `gradle.properties`**

Set:
```properties
APP_VERSION_NAME=1.3.0 - JOSELITO CTM
APP_VERSION_CODE=12
```

- [ ] **Step 2: Run full verification suite**

Run:
```bash
./gradlew :app:compileDebugKotlin :app:testDebugUnitTest \
  --tests "com.theveloper.pixelplay.utils.MediaItemBuilderAvrcpTest" \
  --tests "com.theveloper.pixelplay.data.service.linuxconnect.*" \
  --tests "com.theveloper.pixelplay.data.worker.AlbumGroupingUtilsTest" \
  --tests "com.theveloper.pixelplay.data.update.AppUpdateManagerTest" \
  --tests "com.theveloper.pixelplay.data.telegram.DeezloadDownloadPathHelperTest"
```
and `cd linux-connect && .venv/bin/pytest tests/test_server.py -v`.
Expected: All Android & Python tests PASS; `git status` clean of secrets (`local.properties`, `keystore.properties`, `*.jks`).

- [ ] **Step 3: Commit version bump**

```bash
git add gradle.properties
git commit -m "chore(release): bump version to 1.3.0 - JOSELITO CTM (versionCode 12)"
```
