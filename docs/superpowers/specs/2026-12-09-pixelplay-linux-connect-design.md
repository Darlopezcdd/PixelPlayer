# PixelPlayer Linux Connect (Darlopc Mod) — Design Spec

**Date:** 2026-12-09
**Status:** Draft for review
**Scope:** Sub-project 1 of `v1.3.0` — Music-only LAN handoff from PixelPlayer (Android) to Fedora Linux + Hyprland/Caelestia Dynamic Island, with a cross-platform protocol ready for GNOME/KDE and Windows later.

> **Tracked follow-up sub-projects (separate specs/plans):**
> - Sub-project 2: Bluetooth AVRCP full metadata + artwork fix for vehicle head units.
> - Sub-project 3: Additional UI/app fluidity and performance optimizations.

---

## 1. Problem & Goals

### Problem
Streaming audio to a PC via Bluetooth mirrors *all* phone audio (videos, reels, calls, notifications), and requires manual Bluetooth switching.

### Goals
1. **Music-only handoff over Wi-Fi LAN:** Only PixelPlayer's music plays on the Fedora PC (original audio quality via local HTTP stream), while all other phone audio stays on the phone.
2. **Closed, private connection:** First-time pairing requires explicit approval on Fedora (`[Aceptar]` / `[Rechazar]`) with no auto-dismiss timeout. Once approved, a cryptographic token is stored on both sides so future connections happen with a single tap forever.
3. **Native Hyprland + Caelestia "Dynamic Island" UX:** A top-center drop pill inside `~/.config/quickshell/caelestia/` inheriting Caelestia's dynamic `Colours.palette`, animating smoothly with spring physics:
   - Pairing prompt (persistent until clicked).
   - Connected banner (`Conectado · <DeviceName> · <Battery%>`) that collapses into a tiny top-center drop pill (`compact`), expandable on hover with mini controls.
   - MPRIS2 integration so keyboard media keys and Caelestia's `Players.qml` stay in sync.
4. **Easter-Egg Android UX:** Zero settings clutter. If no Linux daemon is on the LAN, nothing appears. When detected on Wi-Fi, a subtle Material 3 bottom pill (`Fedora detectado · Conectar`) slides up and auto-dismisses after ~7 seconds if ignored.
5. **Cross-platform protocol:** Standard mDNS + WebSocket JSON + existing Ktor HTTP media server so future GNOME/KDE and Windows receivers reuse the exact same Android code untouched.

### Non-Goals (for this spec)
- Multi-room synchronized playback across multiple PCs simultaneously.
- Streaming over mobile data / outside the local Wi-Fi network.
- Modifying PixelPlayer's existing Deezload, OTA updater, or `applicationIdSuffix = ".debug"` release configuration.

---

## 2. System Architecture & Protocol

```
┌─────────────────────────────────────────┐          Wi-Fi LAN          ┌──────────────────────────────────────────┐
│         PixelPlayer (Android)           │                             │       Fedora + Hyprland + Caelestia      │
│                                         │                             │                                          │
│  LinuxConnectDiscovery (NsdManager) ◄───┼─── mDNS _pixelplay._tcp ────┼─── avahi-publish (port 47891)            │
│                                         │                             │                                          │
│  LinuxConnectSessionManager (OkHttp WS) ┼──── WS :47891 (JSON) ──────►│  pixelplay-connectd (Python systemd)     │
│   • Pairing / AuthToken (DataStore)     │◄─── playback_state / cmd ───┼─── • paired.json (tokens)                │
│   • Device name + Battery %             │                             │    • mpv headless (JSON IPC -> PipeWire) │
│                                         │                             │    • MPRIS2 (D-Bus)                      │
│  MediaFileHttpServerService (Ktor HTTP) ┼◄─── HTTP GET /song & /art ──┼───┘                                      │
│   (existing server + session token)     │                             │  Local WS 127.0.0.1:47892/ui             │
└─────────────────────────────────────────┘                             │        ▲                    │            │
                                                                        │        │ accept/reject/ctrl │ state JSON │
                                                                        │        │                    ▼            │
                                                                        │  Caelestia Quickshell Module             │
                                                                        │   • services/PixelPlayConnect.qml        │
                                                                        │   • modules/pixelplay/PixelPlayIsland.qml│
                                                                        └──────────────────────────────────────────┘
```

### 2.1 Discovery (mDNS)
- Service type: `_pixelplay._tcp.`
- Default port: `47891`
- TXT records:
  - `v=1` (protocol version)
  - `id=<stable-host-uuid>` (persisted in `~/.config/pixelplay-connect/config.json`)
  - `os=fedora` (or `linux` / `windows` for future receivers)
  - `name=<hostname-or-label>` (e.g., `Fedora`)

### 2.2 Closed Connection & Pairing Flow
1. Android opens WebSocket to `ws://<host>:<port>/ws`.
2. **Case A — Already paired:**
   - Android sends:
     ```json
     {
       "type": "hello",
       "protocolVersion": 1,
       "deviceId": "<uuid>",
       "deviceName": "Pixel 8",
       "batteryPct": 84,
       "authToken": "<saved-64-hex-token>"
     }
     ```
   - Daemon verifies `(deviceId, authToken)` in `~/.config/pixelplay-connect/paired.json` using constant-time comparison (`hmac.compare_digest`).
   - Valid → responds `{"type": "auth_ok", "hostName": "Fedora"}` and pushes `connected_banner` to Caelestia UI.
   - Invalid/revoked → responds `{"type": "auth_required"}` so Android falls back to Case B.
3. **Case B — First-time pairing:**
   - Android sends `hello` without `authToken` (or receives `auth_required`), then sends:
     ```json
     {
       "type": "pair_request",
       "deviceId": "<uuid>",
       "deviceName": "Pixel 8",
       "batteryPct": 84
     }
     ```
   - Daemon pushes `pairing` state to Caelestia UI and **waits indefinitely** (no timeout) while the WebSocket stays open.
   - User clicks **`[Aceptar]`** in Caelestia → daemon generates a 32-byte random hex token (`secrets.token_hex(32)`), saves `{ deviceId, deviceName, token, pairedAt }` to `paired.json` (mode `0600`), sends:
     ```json
     { "type": "pair_accepted", "authToken": "<token>", "hostName": "Fedora" }
     ```
     and transitions Caelestia UI to `connected_banner`.
   - User clicks **`[Rechazar]`** → daemon sends `{"type": "pair_rejected"}`, transitions Caelestia UI back to `idle`, and closes the socket.

### 2.3 Control & Telemetry Messages (Authenticated Session Only)
Any playback message received before authentication is rejected and closes the connection.

**Android → Daemon:**
- `load_track`:
  ```json
  {
    "type": "load_track",
    "songId": "12345",
    "streamUrl": "http://192.168.1.50:8765/song/12345?token=...",
    "artUrl": "http://192.168.1.50:8765/art/12345?token=...",
    "title": "Song Title",
    "artist": "Artist Name",
    "album": "Album Name",
    "durationMs": 214000,
    "positionMs": 42000,
    "autoPlay": true
  }
  ```
- `play`, `pause`, `seek` (`{"positionMs": 60000}`), `set_volume` (`{"volume": 0.8}`), `device_status` (`{"deviceName": "Pixel 8", "batteryPct": 83}`), `disconnect`.

**Daemon → Android:**
- `playback_state` (throttled ~1 Hz while playing, and immediately on state change):
  ```json
  {
    "type": "playback_state",
    "songId": "12345",
    "isPlaying": true,
    "positionMs": 43200,
    "durationMs": 214000,
    "volume": 0.8
  }
  ```
- `track_ended` (`{"type": "track_ended", "songId": "12345"}`) → triggers Android to advance queue and send next `load_track`.
- `remote_action` (`{"type": "remote_action", "action": "next" | "previous" | "toggle_play"}`) → sent when the user presses media keys, MPRIS2 controls, or Caelestia hover buttons.

---

## 3. Fedora Backend (`linux-connect/`) & Caelestia Module

### 3.1 `pixelplay-connectd` (in `linux-connect/` inside repo)
Small, cleanly separated Python modules inside `linux-connect/`:
- `config.py`: manages `~/.config/pixelplay-connect/config.json` (stable `hostId`, `hostName`, ports) and `paired.json` (`0600` permissions).
- `mpv_controller.py`: spawns headless `mpv --no-video --idle=yes --input-ipc-server=/tmp/pixelplay-mpv.sock` and communicates over Unix socket JSON IPC (`loadfile`, `pause`, `seek`, `volume`, `end-file` event detection).
- `mpris_service.py`: registers `org.mpris.MediaPlayer2.pixelplay` on session D-Bus via `dbus-next`, exposing metadata (`xesam:title`, `xesam:artist`, `xesam:album`, `mpris:artUrl`, `mpris:length`), playback status, and forwarding `Next`/`Previous`/`PlayPause`/`Seek` back to the active Android session.
- `server.py`: `aiohttp` server running:
  - LAN WebSocket on `0.0.0.0:47891/ws` (Android client; enforces single active controller at a time).
  - Local-only UI WebSocket on `127.0.0.1:47892/ui` (Caelestia QML client).
- `avahi_advertiser.py`: manages `avahi-publish-service` child process advertising `_pixelplay._tcp` on port `47891`.
- `install-fedora.sh`: one-command setup script that creates `.venv`, installs dependencies (`aiohttp`, `dbus-next`), installs the `systemd --user` unit (`pixelplay-connectd.service`), opens `47891/tcp` + `mdns` in `firewalld`, and installs the Caelestia QML files cleanly.

### 3.2 Caelestia Dynamic Island (`~/.config/quickshell/caelestia/`)
- `services/PixelPlayConnect.qml`: singleton using Quickshell `Process` or `WebSocket` (checking Quickshell's available QML WebSocket module; fallback to lightweight helper bridge if needed) connected to `ws://127.0.0.1:47892/ui` with auto-reconnect. Exposes reactive properties: `uiState`, `deviceName`, `batteryPct`, `trackTitle`, `trackArtist`, `artUrl`, `isPlaying`, `volume`, plus methods `acceptPairing()`, `rejectPairing()`, `togglePlay()`, `nextTrack()`, `previousTrack()`, `disconnectDevice()`.
- `modules/pixelplay/PixelPlayIsland.qml`: registered via 1 line (`PixelPlayIsland {}`) in `shell.qml`.
  - Uses `PanelWindow` anchored `top: true`, centered horizontally, `WlrLayer.Overlay`, transparent window background, clickable mask sized to the pill.
  - Styled with Caelestia's `Colours.palette` (`m3surfaceContainerHigh`, `m3onSurface`, `m3primary`, `m3error`) and smooth `Behavior` / `SpringAnimation` on `implicitWidth`, `implicitHeight`, `opacity`, and `y` offset.
  - **5 visual states:**
    1. `idle`: collapsed & invisible (`height = 0`, `visible = false`), zero input capture.
    2. `pairing`: drops smoothly from top-center showing phone icon, `<deviceName>`, `"quiere conectarse"`, and `[Aceptar]` / `[Rechazar]` buttons. **Stays visible until clicked.**
    3. `connected_banner`: minimal pill showing green dot + `Conectado` + `<deviceName>` + battery icon & `<batteryPct>%`. Automatically transitions to `compact` after 3.5 seconds.
    4. `compact`: tiny top-center drop pill showing subtle animated playing dot/bars + short device name + `<batteryPct>%`. On mouse hover (`HoverHandler`), smoothly expands into a mini card showing album art, title/artist, `⏮ ⏯ ⏭` controls, and a small disconnect button; collapses back to `compact` when mouse leaves.
    5. `disconnected`: brief `Desconectado` pill for 1.5 seconds, then retracts upward to `idle`.

---

## 4. Android Implementation (`PixelPlayer`)

### 4.1 New Isolated Package `data/service/linuxconnect/`
- `LinuxConnectProtocol.kt`: `@Serializable` / JSON data classes and serializer/parser for all wire messages (unit-tested in isolation).
- `LinuxConnectModels.kt`: immutable state models (`DiscoveredLinuxDevice`, `LinuxConnectState`: `Idle`, `DeviceDetected`, `PairingPending`, `Connected`, `Error`).
- `LinuxConnectDiscovery.kt`: wraps Android `NsdManager` for `_pixelplay._tcp`. Active only while Wi-Fi is connected and the app is foregrounded (or a session is active). Deduplicates discovered hosts by `hostId`.
- `LinuxConnectSessionManager.kt` (`@Singleton` Hilt):
  - Holds `StateFlow<LinuxConnectState>`.
  - Persists paired host tokens in `UserPreferencesRepository` (JSON map in DataStore under `LINUX_CONNECT_PAIRED_TOKENS`).
  - Reads phone name (`Build.MODEL`) and battery level (`BatteryManager.BATTERY_PROPERTY_CAPACITY`), pushing `device_status` on connect and whenever battery changes.
  - Starts/reuses [`MediaFileHttpServerService`](file:///home/ddlopezc/Documentos/pixel%20player%20by%20darlopc/PixelPlayer/app/src/main/java/com/theveloper/pixelplay/data/service/http/MediaFileHttpServerService.kt) to obtain LAN-accessible tokenized URLs for audio and album art.
  - Manages OkHttp `WebSocket` lifecycle, heartbeats, and clean teardown on disconnect or Wi-Fi loss.

### 4.2 Playback Handoff Integration
- Integrated cleanly at the player control boundary (alongside the existing Cast path in `PlayerViewModel` / `MusicService`):
  - **On connect:** pauses local ExoPlayer output, keeps current queue intact, sends `load_track` for the active song at its current `positionMs`.
  - **While connected:** `playPause`, `seekTo`, `next`, `previous`, and track selection route to `LinuxConnectSessionManager` instead of starting local phone playback. Incoming `playback_state` updates progress/play state in UI; incoming `track_ended` advances the queue and sends the next `load_track`; incoming `remote_action` executes next/previous/toggle on the queue.
  - **On disconnect / network drop:** sends `disconnect` (best effort), pauses local ExoPlayer at the last known `positionMs` so phone speakers never blare unexpectedly, and restores local control.

### 4.3 Easter-Egg Android UI (`presentation/components/LinuxConnectOverlay.kt`)
- Mounted once at the top-level app scaffold (no settings toggle needed):
  - **When a Fedora/Linux device is detected (`DeviceDetected`) and not dismissed in this session:**
    - A sleek Material 3 pill slides up from the bottom: **`[PC/Linux icon] Fedora detectado · Conectar`**.
    - Auto-dismisses smoothly after **7 seconds** if untouched (marks `dismissedForSession = true` so it doesn't nag again until app restart or reconnect).
  - **When tapped (`PairingPending`):** shows subtle `"Acepta en Fedora…"` pill until accepted or rejected.
  - **When connected (`Connected`):** bottom banner disappears; a minimal subtle connected chip/trigger lets the user open a small bottom sheet with a Fedora volume slider and **`Desconectar`** button.

---

## 5. Error Handling & Edge Cases

- **Wi-Fi drops mid-playback:** WebSocket `onFailure`/`onClosed` transitions Android to `Idle` (local player stays paused at last known position) and daemon stops `mpv` and shows `disconnected` briefly in Caelestia.
- **Song file cannot be streamed / HTTP error:** `mpv` reports load failure → daemon sends `error` to Android, which surfaces a brief toast and does not hang the queue.
- **Second phone tries to connect while already connected:** Daemon rejects with `busy` so a friend can't hijack an active session without disconnecting first.
- **Caelestia restarts (`qs` reload):** `PixelPlayConnect.qml` reconnects to `ws://127.0.0.1:47892/ui` and daemon immediately replays the current state snapshot (`idle` / `pairing` / `compact`).
- **App closed / swiped away while connected:** Daemon detects WebSocket close, stops `mpv`, clears MPRIS2, and retracts the Caelestia island cleanly.

---

## 6. Testing & Verification Plan

1. **Android Unit Tests (`./gradlew :app:testDebugUnitTest`):**
   - `LinuxConnectProtocolTest`: serialization/deserialization of all message types and rejection of malformed frames.
   - `LinuxConnectSessionManagerTest`: pairing flow (`pair_request` → `pair_accepted` saves token), returning paired reconnect (`hello` with token → `auth_ok`), rejection handling, and auto-dismiss state transitions.
2. **Fedora Daemon Tests (`pytest` in `linux-connect/`):**
   - Pairing token generation, `paired.json` persistence, constant-time validation, rejection of unauthenticated playback commands, and state broadcast to UI clients.
3. **Live End-to-End Verification (Fedora + Hyprland/Caelestia + Android phone):**
   - First-time pairing via Caelestia Dynamic Island (`[Aceptar]` stays visible until clicked).
   - Connected banner displays device name + battery % → collapses to tiny top-center drop → hover expands with controls.
   - Play/pause/seek/next/previous from phone AND from keyboard/Caelestia stay in sync; YouTube video played on phone stays on phone while music continues on Fedora.
   - Reconnect test: second connection connects immediately with zero pairing prompt.
