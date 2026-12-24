import asyncio
import json
import os
import stat
from pathlib import Path
from typing import Any, Dict, List, Optional

import aiohttp
import pytest
import pytest_asyncio

from config import ConnectConfigStore
from server import PixelPlayConnectServer


class FakePlayerController:
    def __init__(self) -> None:
        self.loaded: List[Dict[str, Any]] = []
        self.playing: bool = False
        self.position_ms: int = 0
        self.duration_ms: int = 0
        self.volume: float = 1.0
        self.stopped_count: int = 0

    async def load_track(self, stream_url: str, position_ms: int, auto_play: bool) -> None:
        self.loaded.append(
            {"stream_url": stream_url, "position_ms": position_ms, "auto_play": auto_play}
        )
        self.position_ms = position_ms
        self.playing = auto_play

    async def play(self) -> None:
        self.playing = True

    async def pause(self) -> None:
        self.playing = False

    async def seek(self, position_ms: int) -> None:
        self.position_ms = position_ms

    async def set_volume(self, volume: float) -> None:
        self.volume = max(0.0, min(1.0, volume))

    async def stop(self) -> None:
        self.playing = False
        self.stopped_count += 1


class FakeMprisBridge:
    def __init__(self) -> None:
        self.metadata_updates: List[Dict[str, Any]] = []
        self.cleared_count: int = 0

    async def update_track(self, track: Dict[str, Any]) -> None:
        self.metadata_updates.append(track)

    async def set_playback_status(self, is_playing: bool, position_ms: int) -> None:
        pass

    async def clear(self) -> None:
        self.cleared_count += 1


@pytest_asyncio.fixture
async def connect_env(tmp_path: Path):
    store = ConnectConfigStore(config_dir=tmp_path)
    player = FakePlayerController()
    mpris = FakeMprisBridge()
    srv = PixelPlayConnectServer(
        config_store=store,
        player=player,
        mpris=mpris,
        lan_host="127.0.0.1",
        lan_port=0,
        ui_host="127.0.0.1",
        ui_port=0,
    )
    await srv.start()
    yield srv, store, player, mpris
    await srv.stop()


@pytest.mark.asyncio
async def test_unauthenticated_playback_command_rejected(connect_env):
    srv, _, player, _ = connect_env
    async with aiohttp.ClientSession() as session:
        async with session.ws_connect(f"http://127.0.0.1:{srv.actual_lan_port}/ws") as ws:
            await ws.send_json({"type": "play"})
            msg = await ws.receive_json(timeout=2)
            assert msg["type"] == "error"
            assert msg["code"] == "unauthenticated"
            close_msg = await ws.receive(timeout=2)
            assert close_msg.type in (aiohttp.WSMsgType.CLOSE, aiohttp.WSMsgType.CLOSED)
    assert not player.playing


@pytest.mark.asyncio
async def test_pairing_accept_persists_token_and_allows_reconnect(connect_env):
    srv, store, _, _ = connect_env
    async with aiohttp.ClientSession() as session:
        async with session.ws_connect(f"http://127.0.0.1:{srv.actual_ui_port}/ui") as ui_ws:
            initial = await ui_ws.receive_json(timeout=2)
            assert initial["uiState"] == "idle"

            async with session.ws_connect(f"http://127.0.0.1:{srv.actual_lan_port}/ws") as phone_ws:
                await phone_ws.send_json(
                    {
                        "type": "pair_request",
                        "deviceId": "phone-1",
                        "deviceName": "Pixel 8",
                        "batteryPct": 84,
                    }
                )
                ui_pairing = await ui_ws.receive_json(timeout=2)
                assert ui_pairing["uiState"] == "pairing"
                assert ui_pairing["deviceName"] == "Pixel 8"
                assert ui_pairing["batteryPct"] == 84

                await ui_ws.send_json({"action": "accept_pairing"})
                accepted = await phone_ws.receive_json(timeout=2)
                assert accepted["type"] == "pair_accepted"
                token = accepted["authToken"]
                assert len(token) == 64

                ui_connected = await ui_ws.receive_json(timeout=2)
                assert ui_connected["uiState"] == "connected_banner"
                assert ui_connected["deviceName"] == "Pixel 8"

            # Verify paired.json permissions are 0600
            mode = stat.S_IMODE(os.stat(store.paired_path).st_mode)
            assert mode == 0o600

            # Drain disconnect UI event before reconnect
            ui_disc = await ui_ws.receive_json(timeout=2)
            assert ui_disc["uiState"] == "disconnected"

            # Reconnect with saved token: should authenticate immediately without pairing
            async with session.ws_connect(f"http://127.0.0.1:{srv.actual_lan_port}/ws") as phone_ws2:
                await phone_ws2.send_json(
                    {
                        "type": "hello",
                        "protocolVersion": 1,
                        "deviceId": "phone-1",
                        "deviceName": "Pixel 8",
                        "batteryPct": 80,
                        "authToken": token,
                    }
                )
                auth_ok = await phone_ws2.receive_json(timeout=2)
                assert auth_ok["type"] == "auth_ok"
                ui_reconnected = await ui_ws.receive_json(timeout=2)
                assert ui_reconnected["uiState"] == "connected_banner"
                assert ui_reconnected["batteryPct"] == 80


@pytest.mark.asyncio
async def test_pairing_reject_closes_connection_and_resets_ui(connect_env):
    srv, _, _, _ = connect_env
    async with aiohttp.ClientSession() as session:
        async with session.ws_connect(f"http://127.0.0.1:{srv.actual_ui_port}/ui") as ui_ws:
            _ = await ui_ws.receive_json(timeout=2)
            async with session.ws_connect(f"http://127.0.0.1:{srv.actual_lan_port}/ws") as phone_ws:
                await phone_ws.send_json(
                    {
                        "type": "pair_request",
                        "deviceId": "stranger-1",
                        "deviceName": "Unknown Phone",
                        "batteryPct": 50,
                    }
                )
                ui_pairing = await ui_ws.receive_json(timeout=2)
                assert ui_pairing["uiState"] == "pairing"

                await ui_ws.send_json({"action": "reject_pairing"})
                rejected = await phone_ws.receive_json(timeout=2)
                assert rejected["type"] == "pair_rejected"

                ui_idle = await ui_ws.receive_json(timeout=2)
                assert ui_idle["uiState"] == "idle"


@pytest.mark.asyncio
async def test_second_phone_gets_busy_while_connected(connect_env):
    srv, store, _, _ = connect_env
    token_a = store.add_paired_device("phone-a", "Phone A")
    token_b = store.add_paired_device("phone-b", "Phone B")

    async with aiohttp.ClientSession() as session:
        async with session.ws_connect(f"http://127.0.0.1:{srv.actual_lan_port}/ws") as ws_a:
            await ws_a.send_json(
                {
                    "type": "hello",
                    "protocolVersion": 1,
                    "deviceId": "phone-a",
                    "deviceName": "Phone A",
                    "batteryPct": 90,
                    "authToken": token_a,
                }
            )
            assert (await ws_a.receive_json(timeout=2))["type"] == "auth_ok"

            async with session.ws_connect(f"http://127.0.0.1:{srv.actual_lan_port}/ws") as ws_b:
                await ws_b.send_json(
                    {
                        "type": "hello",
                        "protocolVersion": 1,
                        "deviceId": "phone-b",
                        "deviceName": "Phone B",
                        "batteryPct": 60,
                        "authToken": token_b,
                    }
                )
                busy_msg = await ws_b.receive_json(timeout=2)
                assert busy_msg["type"] == "busy"


@pytest.mark.asyncio
async def test_disconnect_stops_mpv_and_emits_disconnected_ui(connect_env):
    srv, store, player, mpris = connect_env
    token = store.add_paired_device("phone-1", "Pixel 8")

    async with aiohttp.ClientSession() as session:
        async with session.ws_connect(f"http://127.0.0.1:{srv.actual_ui_port}/ui") as ui_ws:
            _ = await ui_ws.receive_json(timeout=2)
            async with session.ws_connect(f"http://127.0.0.1:{srv.actual_lan_port}/ws") as phone_ws:
                await phone_ws.send_json(
                    {
                        "type": "hello",
                        "protocolVersion": 1,
                        "deviceId": "phone-1",
                        "deviceName": "Pixel 8",
                        "batteryPct": 77,
                        "authToken": token,
                    }
                )
                assert (await phone_ws.receive_json(timeout=2))["type"] == "auth_ok"
                _ = await ui_ws.receive_json(timeout=2)  # connected_banner

                await phone_ws.send_json(
                    {
                        "type": "load_track",
                        "songId": "10",
                        "streamUrl": "http://192.168.1.50:8765/song/10?auth=abc",
                        "artUrl": "http://192.168.1.50:8765/art/10?auth=abc",
                        "title": "Test Song",
                        "artist": "Test Artist",
                        "album": "Test Album",
                        "durationMs": 180000,
                        "positionMs": 5000,
                        "autoPlay": True,
                    }
                )
                _ = await ui_ws.receive_json(timeout=2)  # track metadata update

            # Closing phone_ws simulates Wi-Fi drop or app kill
            ui_disc = await ui_ws.receive_json(timeout=2)
            assert ui_disc["uiState"] == "disconnected"
            assert player.stopped_count >= 1
            assert mpris.cleared_count >= 1


@pytest.mark.asyncio
async def test_headless_speaker_health_and_ui_http_endpoints(tmp_path: Path):
    store = ConnectConfigStore(
        config_dir=tmp_path,
        host_name_override="AIO-Bocinas",
        os_type_override="linux-speaker",
        device_role_override="speaker",
        enable_mpris_override=False,
    )
    assert store.host_config.device_role == "speaker"
    assert store.host_config.os_type == "linux-speaker"
    assert store.host_config.enable_mpris is False

    player = FakePlayerController()
    mpris = FakeMprisBridge()
    srv = PixelPlayConnectServer(
        config_store=store,
        player=player,
        mpris=mpris,
        lan_host="127.0.0.1",
        lan_port=0,
        ui_host="127.0.0.1",
        ui_port=0,
    )
    await srv.start()
    try:
        async with aiohttp.ClientSession() as session:
            async with session.get(f"http://127.0.0.1:{srv.actual_lan_port}/health") as resp:
                assert resp.status == 200
                health = await resp.json()
                assert health["ok"] is True
                assert health["name"] == "AIO-Bocinas"
                assert health["role"] == "speaker"
                assert health["os"] == "linux-speaker"

            async with session.get(f"http://127.0.0.1:{srv.actual_ui_port}/ui/state") as resp:
                assert resp.status == 200
                state = await resp.json()
                assert state["uiState"] == "idle"
                assert state["role"] == "speaker"
                assert state["pairedDevices"] == []
    finally:
        await srv.stop()


@pytest.mark.asyncio
async def test_ui_set_volume_and_revoke_device_disconnects_phone(connect_env):
    srv, store, player, _ = connect_env
    token = store.add_paired_device("phone-x", "Pixel 9")

    async with aiohttp.ClientSession() as session:
        async with session.ws_connect(f"http://127.0.0.1:{srv.actual_lan_port}/ws") as phone_ws:
            await phone_ws.send_json(
                {
                    "type": "hello",
                    "protocolVersion": 1,
                    "deviceId": "phone-x",
                    "deviceName": "Pixel 9",
                    "batteryPct": 88,
                    "authToken": token,
                }
            )
            assert (await phone_ws.receive_json(timeout=2))["type"] == "auth_ok"

            # Set volume via local HTTP UI action
            async with session.post(
                f"http://127.0.0.1:{srv.actual_ui_port}/ui/action",
                json={"action": "set_volume", "volume": 0.45},
            ) as resp:
                assert resp.status == 200
            assert abs(player.volume - 0.45) < 0.01

            # Revoke paired device via local HTTP UI action
            async with session.post(
                f"http://127.0.0.1:{srv.actual_ui_port}/ui/action",
                json={"action": "revoke_device", "deviceId": "phone-x"},
            ) as resp:
                assert resp.status == 200
            assert not store.verify_token("phone-x", token)
            close_msg = await phone_ws.receive(timeout=2)
            assert close_msg.type in (aiohttp.WSMsgType.CLOSE, aiohttp.WSMsgType.CLOSED)


@pytest.mark.asyncio
async def test_lan_unpair_revokes_token_and_disconnects(connect_env):
    srv, store, _, _ = connect_env
    token = store.add_paired_device("phone-z", "Pixel 9")

    async with aiohttp.ClientSession() as session:
        async with session.ws_connect(f"http://127.0.0.1:{srv.actual_lan_port}/ws") as phone_ws:
            await phone_ws.send_json(
                {
                    "type": "hello",
                    "protocolVersion": 1,
                    "deviceId": "phone-z",
                    "deviceName": "Pixel 9",
                    "batteryPct": 75,
                    "authToken": token,
                }
            )
            assert (await phone_ws.receive_json(timeout=2))["type"] == "auth_ok"

            await phone_ws.send_json({"type": "unpair"})
            close_msg = await phone_ws.receive(timeout=2)
            assert close_msg.type in (aiohttp.WSMsgType.CLOSE, aiohttp.WSMsgType.CLOSED)

    assert not store.verify_token("phone-z", token)

