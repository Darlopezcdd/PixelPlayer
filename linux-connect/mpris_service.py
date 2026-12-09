from __future__ import annotations

import asyncio
import logging
from typing import Awaitable, Callable, Dict, Optional

logger = logging.getLogger("pixelplay.mpris")

try:
    from dbus_next.aio import MessageBus
    from dbus_next.service import ServiceInterface, dbus_property, method
    from dbus_next import PropertyAccess, Variant

    DBUS_AVAILABLE = True
except Exception:
    DBUS_AVAILABLE = False


class MprisBridge:
    """Exposes org.mpris.MediaPlayer2.pixelplay on session D-Bus when available."""

    def __init__(
        self,
        on_remote_action: Optional[Callable[[str], Awaitable[None]]] = None,
    ) -> None:
        self._on_remote_action = on_remote_action
        self._bus = None
        self._player_iface = None
        self._track: Dict[str, object] = {}
        self._status = "Stopped"
        self._position_us = 0

    async def start(self) -> None:
        if not DBUS_AVAILABLE:
            logger.info("dbus-next unavailable; running without MPRIS2")
            return
        try:
            self._bus = await MessageBus().connect()
            root_iface = _MediaPlayer2Interface()
            self._player_iface = _MediaPlayer2PlayerInterface(self)
            self._bus.export("/org/mpris/MediaPlayer2", root_iface)
            self._bus.export("/org/mpris/MediaPlayer2", self._player_iface)
            await self._bus.request_name("org.mpris.MediaPlayer2.pixelplay")
            logger.info("Registered MPRIS2 service org.mpris.MediaPlayer2.pixelplay")
        except Exception as exc:
            logger.warning("Failed to start MPRIS2 bridge: %s", exc)
            self._bus = None
            self._player_iface = None

    async def stop(self) -> None:
        if self._bus is not None:
            try:
                self._bus.disconnect()
            except Exception:
                pass
            self._bus = None
            self._player_iface = None

    async def update_track(self, track: Dict[str, object]) -> None:
        self._track = dict(track)
        if self._player_iface is not None:
            self._player_iface.emit_properties_changed({"Metadata": self._player_iface.Metadata})

    async def set_playback_status(self, is_playing: bool, position_ms: int) -> None:
        self._status = "Playing" if is_playing else "Paused"
        self._position_us = max(0, int(position_ms) * 1000)
        if self._player_iface is not None:
            self._player_iface.emit_properties_changed(
                {"PlaybackStatus": self._player_iface.PlaybackStatus}
            )

    async def clear(self) -> None:
        self._track = {}
        self._status = "Stopped"
        self._position_us = 0
        if self._player_iface is not None:
            self._player_iface.emit_properties_changed(
                {
                    "PlaybackStatus": self._player_iface.PlaybackStatus,
                    "Metadata": self._player_iface.Metadata,
                }
            )

    def _dispatch_action(self, action: str) -> None:
        if self._on_remote_action:
            asyncio.create_task(self._on_remote_action(action))


if DBUS_AVAILABLE:

    class _MediaPlayer2Interface(ServiceInterface):
        def __init__(self) -> None:
            super().__init__("org.mpris.MediaPlayer2")

        @dbus_property(access=PropertyAccess.READ)
        def CanQuit(self) -> "b":
            return False

        @dbus_property(access=PropertyAccess.READ)
        def CanRaise(self) -> "b":
            return False

        @dbus_property(access=PropertyAccess.READ)
        def HasTrackList(self) -> "b":
            return False

        @dbus_property(access=PropertyAccess.READ)
        def Identity(self) -> "s":
            return "PixelPlayer Connect"

        @dbus_property(access=PropertyAccess.READ)
        def SupportedUriSchemes(self) -> "as":
            return ["http", "https"]

        @dbus_property(access=PropertyAccess.READ)
        def SupportedMimeTypes(self) -> "as":
            return ["audio/mpeg", "audio/flac", "audio/mp4", "audio/ogg"]

    class _MediaPlayer2PlayerInterface(ServiceInterface):
        def __init__(self, bridge: MprisBridge) -> None:
            super().__init__("org.mpris.MediaPlayer2.Player")
            self._bridge = bridge

        @method()
        def Next(self) -> None:
            self._bridge._dispatch_action("next")

        @method()
        def Previous(self) -> None:
            self._bridge._dispatch_action("previous")

        @method()
        def PlayPause(self) -> None:
            self._bridge._dispatch_action("toggle_play")

        @method()
        def Play(self) -> None:
            self._bridge._dispatch_action("play")

        @method()
        def Pause(self) -> None:
            self._bridge._dispatch_action("pause")

        @method()
        def Stop(self) -> None:
            self._bridge._dispatch_action("pause")

        @dbus_property(access=PropertyAccess.READ)
        def PlaybackStatus(self) -> "s":
            return self._bridge._status

        @dbus_property(access=PropertyAccess.READ)
        def Metadata(self) -> "a{sv}":
            t = self._bridge._track
            if not t:
                return {}
            song_id = str(t.get("songId", "0"))
            meta = {
                "mpris:trackid": Variant("o", f"/com/theveloper/pixelplay/track/{abs(hash(song_id))}"),
                "xesam:title": Variant("s", str(t.get("title", ""))),
                "xesam:artist": Variant("as", [str(t.get("artist", ""))]),
                "xesam:album": Variant("s", str(t.get("album", ""))),
                "mpris:length": Variant("x", max(0, int(t.get("durationMs", 0)) * 1000)),
            }
            art_url = t.get("artUrl")
            if isinstance(art_url, str) and art_url:
                meta["mpris:artUrl"] = Variant("s", art_url)
            return meta

        @dbus_property(access=PropertyAccess.READ)
        def Position(self) -> "x":
            return self._bridge._position_us

        @dbus_property(access=PropertyAccess.READ)
        def CanGoNext(self) -> "b":
            return True

        @dbus_property(access=PropertyAccess.READ)
        def CanGoPrevious(self) -> "b":
            return True

        @dbus_property(access=PropertyAccess.READ)
        def CanPlay(self) -> "b":
            return True

        @dbus_property(access=PropertyAccess.READ)
        def CanPause(self) -> "b":
            return True

        @dbus_property(access=PropertyAccess.READ)
        def CanControl(self) -> "b":
            return True
