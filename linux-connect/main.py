from __future__ import annotations

import asyncio
import logging
import signal
from typing import Dict

from avahi_advertiser import AvahiAdvertiser
from config import ConnectConfigStore
from mpris_service import MprisBridge
from mpv_controller import create_best_player_controller
from server import PixelPlayConnectServer

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
logger = logging.getLogger("pixelplay.main")


class NullMprisBridge:
    async def start(self) -> None:
        logger.info("Running in headless mode (MPRIS2 disabled)")

    async def stop(self) -> None:
        pass

    async def update_track(self, track: Dict[str, object]) -> None:
        pass

    async def set_playback_status(self, is_playing: bool, position_ms: int) -> None:
        pass

    async def clear(self) -> None:
        pass


async def run() -> None:
    store = ConnectConfigStore()

    server_ref: list[PixelPlayConnectServer] = []

    async def on_track_ended() -> None:
        if server_ref:
            await server_ref[0].notify_track_ended()

    async def on_state_changed(
        is_playing: bool, position_ms: int, duration_ms: int, volume: float
    ) -> None:
        if server_ref:
            await server_ref[0].notify_playback_state(is_playing, position_ms, duration_ms, volume)

    async def on_remote_action(action: str) -> None:
        if server_ref:
            await server_ref[0].send_remote_action(action)

    player = create_best_player_controller(
        on_track_ended=on_track_ended,
        on_state_changed=on_state_changed,
    )
    mpris = (
        MprisBridge(on_remote_action=on_remote_action)
        if store.host_config.enable_mpris
        else NullMprisBridge()
    )
    server = PixelPlayConnectServer(config_store=store, player=player, mpris=mpris)
    server_ref.append(server)
    avahi = AvahiAdvertiser(store.host_config)

    await mpris.start()
    await server.start()
    await avahi.start()

    logger.info(
        "pixelplay-connectd ready: host='%s' role='%s' os='%s' lan=:%d ui=127.0.0.1:%d",
        store.host_config.host_name,
        store.host_config.device_role,
        store.host_config.os_type,
        server.actual_lan_port,
        server.actual_ui_port,
    )

    stop_event = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, stop_event.set)
        except NotImplementedError:
            pass

    await stop_event.wait()
    logger.info("Shutting down pixelplay-connectd...")
    await avahi.stop()
    await server.stop()
    await mpris.stop()
    await player.shutdown()


if __name__ == "__main__":
    asyncio.run(run())
