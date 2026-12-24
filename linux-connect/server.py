from __future__ import annotations

import asyncio
import json
import logging
from dataclasses import dataclass
from typing import Any, Dict, Optional, Set

from aiohttp import WSMsgType, web

from config import ConnectConfigStore

logger = logging.getLogger("pixelplay.server")


@dataclass
class PendingPairing:
    device_id: str
    device_name: str
    battery_pct: int
    ws: web.WebSocketResponse
    decision: asyncio.Future


class _UdpDiscoveryProtocol(asyncio.DatagramProtocol):
    def __init__(self, reply_bytes: bytes) -> None:
        self._reply_bytes = reply_bytes
        self._transport: Optional[asyncio.DatagramTransport] = None

    def connection_made(self, transport: asyncio.BaseTransport) -> None:
        self._transport = transport  # type: ignore[assignment]

    def datagram_received(self, data: bytes, addr: tuple[str, int]) -> None:
        if b"pixelplay_discover" in data and self._transport is not None:
            try:
                self._transport.sendto(self._reply_bytes, addr)
            except Exception:
                pass


class PixelPlayConnectServer:
    def __init__(
        self,
        config_store: ConnectConfigStore,
        player: Any,
        mpris: Any,
        lan_host: str = "0.0.0.0",
        lan_port: Optional[int] = None,
        ui_host: str = "127.0.0.1",
        ui_port: Optional[int] = None,
    ) -> None:
        self._store = config_store
        self._player = player
        self._mpris = mpris
        self._lan_host = lan_host
        self._lan_port = config_store.host_config.lan_port if lan_port is None else lan_port
        self._ui_host = ui_host
        self._ui_port = config_store.host_config.ui_port if ui_port is None else ui_port

        self._lan_runner: Optional[web.AppRunner] = None
        self._ui_runner: Optional[web.AppRunner] = None
        self._udp_transport: Optional[asyncio.DatagramTransport] = None
        self.actual_lan_port: int = self._lan_port
        self.actual_ui_port: int = self._ui_port

        self._ui_clients: Set[web.WebSocketResponse] = set()
        self._active_ws: Optional[web.WebSocketResponse] = None
        self._active_device_id: Optional[str] = None
        self._pending_pairing: Optional[PendingPairing] = None

        self._ui_state: Dict[str, Any] = {
            "uiState": "idle",
            "hostId": config_store.host_config.host_id,
            "hostName": config_store.host_config.host_name,
            "os": config_store.host_config.os_type,
            "role": config_store.host_config.device_role,
            "deviceId": "",
            "deviceName": "",
            "batteryPct": -1,
            "trackTitle": "",
            "trackArtist": "",
            "artUrl": "",
            "isPlaying": False,
            "volume": 1.0,
            "pairedDevices": config_store.list_paired_devices(),
        }
        self._current_song_id: str = ""

    def _discovery_payload(self) -> Dict[str, Any]:
        return {
            "ok": True,
            "service": "pixelplay",
            "v": 1,
            "id": self._store.host_config.host_id,
            "name": self._store.host_config.host_name,
            "port": self.actual_lan_port,
            "os": self._store.host_config.os_type,
            "role": self._store.host_config.device_role,
        }

    async def start(self) -> None:
        lan_app = web.Application()
        lan_app.router.add_get("/ws", self._handle_lan_ws)

        async def _health(_: web.Request) -> web.Response:
            return web.json_response(self._discovery_payload())

        lan_app.router.add_get("/health", _health)
        self._lan_runner = web.AppRunner(lan_app)
        await self._lan_runner.setup()
        lan_site = web.TCPSite(self._lan_runner, self._lan_host, self._lan_port)
        await lan_site.start()
        if lan_site._server and lan_site._server.sockets:
            self.actual_lan_port = lan_site._server.sockets[0].getsockname()[1]

        ui_app = web.Application()
        ui_app.router.add_get("/ui", self._handle_ui_ws)
        ui_app.router.add_get("/ui/state", self._handle_ui_http_state)
        ui_app.router.add_post("/ui/action", self._handle_ui_http_action)
        self._ui_runner = web.AppRunner(ui_app)
        await self._ui_runner.setup()
        ui_site = web.TCPSite(self._ui_runner, self._ui_host, self._ui_port)
        await ui_site.start()
        if ui_site._server and ui_site._server.sockets:
            self.actual_ui_port = ui_site._server.sockets[0].getsockname()[1]

        # Silent UDP LAN discovery responder (zero Android system popups)
        if self._lan_port > 0:
            try:
                reply = json.dumps(self._discovery_payload()).encode("utf-8")
                loop = asyncio.get_running_loop()
                transport, _ = await loop.create_datagram_endpoint(
                    lambda: _UdpDiscoveryProtocol(reply),
                    local_addr=(self._lan_host, self.actual_lan_port),
                    allow_broadcast=True,
                )
                self._udp_transport = transport
            except Exception as exc:
                logger.warning("UDP discovery responder unavailable: %s", exc)

    async def stop(self) -> None:
        if self._pending_pairing and not self._pending_pairing.decision.done():
            self._pending_pairing.decision.set_result(False)
        for ws in list(self._ui_clients):
            await ws.close()
        if self._active_ws and not self._active_ws.closed:
            await self._active_ws.close()
        if self._udp_transport:
            self._udp_transport.close()
            self._udp_transport = None
        if self._lan_runner:
            await self._lan_runner.cleanup()
        if self._ui_runner:
            await self._ui_runner.cleanup()

    async def _broadcast_ui(self, updates: Dict[str, Any]) -> None:
        self._ui_state.update(updates)
        self._ui_state["pairedDevices"] = self._store.list_paired_devices()
        payload = json.dumps(self._ui_state)
        dead: list[web.WebSocketResponse] = []
        for client in list(self._ui_clients):
            try:
                await client.send_str(payload)
            except Exception:
                dead.append(client)
        for client in dead:
            self._ui_clients.discard(client)

    async def notify_playback_state(
        self, is_playing: bool, position_ms: int, duration_ms: int, volume: float
    ) -> None:
        await self._mpris.set_playback_status(is_playing, position_ms)
        if self._active_ws and not self._active_ws.closed:
            try:
                await self._active_ws.send_json(
                    {
                        "type": "playback_state",
                        "songId": self._current_song_id,
                        "isPlaying": is_playing,
                        "positionMs": position_ms,
                        "durationMs": duration_ms,
                        "volume": volume,
                    }
                )
            except Exception:
                pass
        if self._ui_state.get("uiState") in ("connected_banner", "compact"):
            if (
                self._ui_state.get("isPlaying") != is_playing
                or abs(float(self._ui_state.get("volume", 1.0)) - volume) > 0.01
            ):
                await self._broadcast_ui({"isPlaying": is_playing, "volume": volume})

    async def notify_track_ended(self) -> None:
        if self._active_ws and not self._active_ws.closed:
            try:
                await self._active_ws.send_json(
                    {"type": "track_ended", "songId": self._current_song_id}
                )
            except Exception:
                pass

    async def send_remote_action(self, action: str) -> None:
        if self._active_ws and not self._active_ws.closed:
            try:
                await self._active_ws.send_json({"type": "remote_action", "action": action})
            except Exception:
                pass

    async def _dispatch_ui_action(self, data: Dict[str, Any]) -> Dict[str, Any]:
        action = data.get("action")
        if action == "accept_pairing" and self._pending_pairing:
            if not self._pending_pairing.decision.done():
                self._pending_pairing.decision.set_result(True)
            return {"ok": True}
        if action == "reject_pairing" and self._pending_pairing:
            if not self._pending_pairing.decision.done():
                self._pending_pairing.decision.set_result(False)
            return {"ok": True}
        if action == "disconnect" and self._active_ws and not self._active_ws.closed:
            await self._active_ws.close()
            return {"ok": True}
        if action in ("toggle_play", "next", "previous", "play", "pause"):
            await self.send_remote_action(str(action))
            return {"ok": True}
        if action == "set_volume":
            try:
                vol = max(0.0, min(1.0, float(data.get("volume", 1.0))))
            except (TypeError, ValueError):
                return {"ok": False, "error": "invalid_volume"}
            await self._player.set_volume(vol)
            await self._broadcast_ui({"volume": vol})
            return {"ok": True, "volume": vol}
        if action == "revoke_device":
            target_id = str(data.get("deviceId") or "").strip()
            if not target_id:
                return {"ok": False, "error": "missing_device_id"}
            removed = self._store.revoke_paired_device(target_id)
            if self._active_device_id == target_id and self._active_ws and not self._active_ws.closed:
                await self._active_ws.close()
            await self._broadcast_ui({})
            return {"ok": True, "revoked": removed}
        if action == "collapse_compact":
            if self._ui_state.get("uiState") == "connected_banner":
                await self._broadcast_ui({"uiState": "compact"})
            return {"ok": True}
        return {"ok": False, "error": "unknown_action"}

    async def _handle_ui_http_state(self, _: web.Request) -> web.Response:
        self._ui_state["pairedDevices"] = self._store.list_paired_devices()
        return web.json_response(self._ui_state)

    async def _handle_ui_http_action(self, request: web.Request) -> web.Response:
        try:
            data = await request.json()
        except Exception:
            return web.json_response({"ok": False, "error": "invalid_json"}, status=400)
        if not isinstance(data, dict):
            return web.json_response({"ok": False, "error": "invalid_payload"}, status=400)
        result = await self._dispatch_ui_action(data)
        status = 200 if result.get("ok") else 400
        return web.json_response(result, status=status)

    async def _handle_ui_ws(self, request: web.Request) -> web.WebSocketResponse:
        ws = web.WebSocketResponse(heartbeat=30.0)
        await ws.prepare(request)
        self._ui_clients.add(ws)
        self._ui_state["pairedDevices"] = self._store.list_paired_devices()
        await ws.send_json(self._ui_state)
        try:
            async for msg in ws:
                if msg.type != WSMsgType.TEXT:
                    continue
                try:
                    data = json.loads(msg.data)
                except json.JSONDecodeError:
                    continue
                if isinstance(data, dict):
                    await self._dispatch_ui_action(data)
        finally:
            self._ui_clients.discard(ws)
        return ws

    async def _handle_lan_ws(self, request: web.Request) -> web.WebSocketResponse:
        ws = web.WebSocketResponse(heartbeat=20.0)
        await ws.prepare(request)
        authenticated = False

        try:
            async for msg in ws:
                if msg.type != WSMsgType.TEXT:
                    continue
                try:
                    data = json.loads(msg.data)
                except json.JSONDecodeError:
                    await ws.send_json({"type": "error", "code": "invalid_json"})
                    continue

                mtype = data.get("type")

                if not authenticated:
                    if self._active_ws is not None and self._active_ws is not ws:
                        await ws.send_json({"type": "busy"})
                        await ws.close()
                        break

                    if mtype == "hello":
                        device_id = str(data.get("deviceId") or "").strip()
                        device_name = str(data.get("deviceName") or "Android").strip()
                        battery_pct = int(data.get("batteryPct", -1))
                        auth_token = str(data.get("authToken") or "")

                        if device_id and self._store.verify_token(device_id, auth_token):
                            authenticated = True
                            self._active_ws = ws
                            self._active_device_id = device_id
                            await ws.send_json(
                                {
                                    "type": "auth_ok",
                                    "hostName": self._store.host_config.host_name,
                                }
                            )
                            await self._broadcast_ui(
                                {
                                    "uiState": "connected_banner",
                                    "deviceId": device_id,
                                    "deviceName": device_name,
                                    "batteryPct": battery_pct,
                                }
                            )
                        else:
                            await ws.send_json({"type": "auth_required"})
                        continue

                    if mtype == "pair_request":
                        device_id = str(data.get("deviceId") or "").strip()
                        device_name = str(data.get("deviceName") or "Android").strip()
                        battery_pct = int(data.get("batteryPct", -1))
                        if not device_id:
                            await ws.send_json({"type": "error", "code": "missing_device_id"})
                            await ws.close()
                            break
                        if self._pending_pairing is not None:
                            await ws.send_json({"type": "busy"})
                            await ws.close()
                            break

                        decision: asyncio.Future = asyncio.get_running_loop().create_future()
                        self._pending_pairing = PendingPairing(
                            device_id=device_id,
                            device_name=device_name,
                            battery_pct=battery_pct,
                            ws=ws,
                            decision=decision,
                        )
                        await self._broadcast_ui(
                            {
                                "uiState": "pairing",
                                "deviceId": device_id,
                                "deviceName": device_name,
                                "batteryPct": battery_pct,
                            }
                        )
                        try:
                            approved = await decision
                        finally:
                            self._pending_pairing = None

                        if approved:
                            token = self._store.add_paired_device(device_id, device_name)
                            authenticated = True
                            self._active_ws = ws
                            self._active_device_id = device_id
                            await ws.send_json(
                                {
                                    "type": "pair_accepted",
                                    "authToken": token,
                                    "hostName": self._store.host_config.host_name,
                                }
                            )
                            await self._broadcast_ui(
                                {
                                    "uiState": "connected_banner",
                                    "deviceId": device_id,
                                    "deviceName": device_name,
                                    "batteryPct": battery_pct,
                                }
                            )
                        else:
                            await ws.send_json({"type": "pair_rejected"})
                            await self._broadcast_ui({"uiState": "idle", "deviceId": ""})
                            await ws.close()
                            break
                        continue

                    # Any playback/other message before authentication is rejected
                    await ws.send_json({"type": "error", "code": "unauthenticated"})
                    await ws.close()
                    break

                # Authenticated commands
                if mtype == "load_track":
                    self._current_song_id = str(data.get("songId") or "")
                    stream_url = str(data.get("streamUrl") or "")
                    art_url = str(data.get("artUrl") or "")
                    title = str(data.get("title") or "")
                    artist = str(data.get("artist") or "")
                    album = str(data.get("album") or "")
                    duration_ms = int(data.get("durationMs") or 0)
                    position_ms = int(data.get("positionMs") or 0)
                    auto_play = bool(data.get("autoPlay", True))
                    if stream_url:
                        await self._player.load_track(stream_url, position_ms, auto_play)
                        await self._mpris.update_track(
                            {
                                "songId": self._current_song_id,
                                "title": title,
                                "artist": artist,
                                "album": album,
                                "artUrl": art_url,
                                "durationMs": duration_ms,
                            }
                        )
                        await self._mpris.set_playback_status(auto_play, position_ms)
                        await self._broadcast_ui(
                            {
                                "trackTitle": title,
                                "trackArtist": artist,
                                "artUrl": art_url,
                                "isPlaying": auto_play,
                            }
                        )
                elif mtype == "play":
                    await self._player.play()
                    await self._broadcast_ui({"isPlaying": True})
                elif mtype == "pause":
                    await self._player.pause()
                    await self._broadcast_ui({"isPlaying": False})
                elif mtype == "seek":
                    await self._player.seek(int(data.get("positionMs") or 0))
                elif mtype == "set_volume":
                    vol = max(0.0, min(1.0, float(data.get("volume", 1.0))))
                    await self._player.set_volume(vol)
                    await self._broadcast_ui({"volume": vol})
                elif mtype == "device_status":
                    updates: Dict[str, Any] = {}
                    if "deviceName" in data:
                        updates["deviceName"] = str(data["deviceName"])
                    if "batteryPct" in data:
                        updates["batteryPct"] = int(data["batteryPct"])
                    if updates:
                        await self._broadcast_ui(updates)
                elif mtype == "unpair":
                    if self._active_device_id:
                        self._store.revoke_paired_device(self._active_device_id)
                    await ws.close()
                    break
                elif mtype == "disconnect":
                    await ws.close()
                    break
        finally:
            if self._pending_pairing and self._pending_pairing.ws is ws:
                if not self._pending_pairing.decision.done():
                    self._pending_pairing.decision.set_result(False)
                self._pending_pairing = None
                await self._broadcast_ui({"uiState": "idle", "deviceId": ""})
            if self._active_ws is ws:
                self._active_ws = None
                self._active_device_id = None
                self._current_song_id = ""
                await self._player.stop()
                await self._mpris.clear()
                await self._broadcast_ui(
                    {
                        "uiState": "disconnected",
                        "deviceId": "",
                        "isPlaying": False,
                        "trackTitle": "",
                        "trackArtist": "",
                        "artUrl": "",
                    }
                )
        return ws
