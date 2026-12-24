from __future__ import annotations

import asyncio
import json
import logging
import os
import shutil
import time
from pathlib import Path
from typing import Awaitable, Callable, Optional

logger = logging.getLogger("pixelplay.mpv")


class FfplayPlayerController:
    """Fallback headless audio player using ffplay when mpv is not installed."""

    def __init__(
        self,
        on_track_ended: Optional[Callable[[], Awaitable[None]]] = None,
        on_state_changed: Optional[Callable[[bool, int, int, float], Awaitable[None]]] = None,
    ) -> None:
        self._on_track_ended = on_track_ended
        self._on_state_changed = on_state_changed
        self._proc: Optional[asyncio.subprocess.Process] = None
        self._watch_task: Optional[asyncio.Task] = None
        self._poll_task: Optional[asyncio.Task] = None
        self._stream_url: str = ""
        self._playing: bool = False
        self._position_ms: int = 0
        self._started_monotonic: float = 0.0
        self._base_position_ms: int = 0
        self._volume: float = 1.0
        self._suppress_eof: bool = False

    async def start(self) -> None:
        if self._poll_task is None:
            self._poll_task = asyncio.create_task(self._poll_position())

    async def shutdown(self) -> None:
        if self._poll_task:
            self._poll_task.cancel()
        await self.stop()

    async def _spawn(self, stream_url: str, start_ms: int) -> None:
        await self._kill_proc(suppress_eof=True)
        self._stream_url = stream_url
        self._base_position_ms = max(0, start_ms)
        self._position_ms = self._base_position_ms
        self._started_monotonic = time.monotonic()
        self._suppress_eof = False

        vol_int = max(0, min(100, int(self._volume * 100)))
        args = [
            "ffplay",
            "-nodisp",
            "-autoexit",
            "-loglevel",
            "quiet",
            "-volume",
            str(vol_int),
        ]
        if start_ms > 0:
            args.extend(["-ss", f"{start_ms / 1000.0:.2f}"])
        args.append(stream_url)

        self._proc = await asyncio.create_subprocess_exec(
            *args,
            stdout=asyncio.subprocess.DEVNULL,
            stderr=asyncio.subprocess.DEVNULL,
        )
        self._playing = True
        self._watch_task = asyncio.create_task(self._watch_exit(self._proc))

    async def _watch_exit(self, proc: asyncio.subprocess.Process) -> None:
        try:
            await proc.wait()
            if self._proc is proc:
                self._proc = None
                self._playing = False
                if not self._suppress_eof and self._on_track_ended:
                    await self._on_track_ended()
        except asyncio.CancelledError:
            pass

    async def _kill_proc(self, suppress_eof: bool) -> None:
        self._suppress_eof = suppress_eof
        proc = self._proc
        self._proc = None
        if proc and proc.returncode is None:
            try:
                proc.terminate()
                await asyncio.wait_for(proc.wait(), timeout=1.5)
            except Exception:
                proc.kill()

    async def _poll_position(self) -> None:
        try:
            while True:
                await asyncio.sleep(0.5)
                if not self._playing:
                    continue
                elapsed_ms = int((time.monotonic() - self._started_monotonic) * 1000)
                self._position_ms = self._base_position_ms + max(0, elapsed_ms)
                if self._on_state_changed:
                    await self._on_state_changed(True, self._position_ms, 0, self._volume)
        except asyncio.CancelledError:
            pass

    async def load_track(self, stream_url: str, position_ms: int, auto_play: bool) -> None:
        await self.start()
        self._stream_url = stream_url
        self._base_position_ms = max(0, position_ms)
        self._position_ms = self._base_position_ms
        if auto_play:
            await self._spawn(stream_url, position_ms)
        else:
            await self._kill_proc(suppress_eof=True)
            self._playing = False
        if self._on_state_changed:
            await self._on_state_changed(self._playing, self._position_ms, 0, self._volume)

    async def play(self) -> None:
        if self._playing or not self._stream_url:
            return
        await self._spawn(self._stream_url, self._position_ms)
        if self._on_state_changed:
            await self._on_state_changed(True, self._position_ms, 0, self._volume)

    async def pause(self) -> None:
        if not self._playing:
            return
        elapsed_ms = int((time.monotonic() - self._started_monotonic) * 1000)
        self._position_ms = self._base_position_ms + max(0, elapsed_ms)
        self._playing = False
        await self._kill_proc(suppress_eof=True)
        if self._on_state_changed:
            await self._on_state_changed(False, self._position_ms, 0, self._volume)

    async def seek(self, position_ms: int) -> None:
        self._position_ms = max(0, position_ms)
        self._base_position_ms = self._position_ms
        if self._playing and self._stream_url:
            await self._spawn(self._stream_url, self._position_ms)
        if self._on_state_changed:
            await self._on_state_changed(self._playing, self._position_ms, 0, self._volume)

    async def set_volume(self, volume: float) -> None:
        self._volume = max(0.0, min(1.0, float(volume)))
        # Also adjust PulseAudio sink volume when running headless with ffplay
        if shutil.which("pactl"):
            pct = max(0, min(100, int(self._volume * 100)))
            try:
                proc = await asyncio.create_subprocess_exec(
                    "pactl", "set-sink-volume", "@DEFAULT_SINK@", f"{pct}%",
                    stdout=asyncio.subprocess.DEVNULL,
                    stderr=asyncio.subprocess.DEVNULL,
                )
                await asyncio.wait_for(proc.wait(), timeout=2.0)
            except Exception:
                pass
        if self._on_state_changed:
            await self._on_state_changed(self._playing, self._position_ms, 0, self._volume)

    async def stop(self) -> None:
        self._playing = False
        self._position_ms = 0
        await self._kill_proc(suppress_eof=True)


def create_best_player_controller(
    on_track_ended: Optional[Callable[[], Awaitable[None]]] = None,
    on_state_changed: Optional[Callable[[bool, int, int, float], Awaitable[None]]] = None,
):
    if shutil.which("mpv"):
        return MpvPlayerController(on_track_ended=on_track_ended, on_state_changed=on_state_changed)
    if shutil.which("ffplay"):
        logger.info("mpv not found; using ffplay fallback audio backend")
        return FfplayPlayerController(on_track_ended=on_track_ended, on_state_changed=on_state_changed)
    raise RuntimeError("Neither mpv nor ffplay is installed")


class MpvPlayerController:
    def __init__(
        self,
        socket_path: str = "/tmp/pixelplay-mpv.sock",
        on_track_ended: Optional[Callable[[], Awaitable[None]]] = None,
        on_state_changed: Optional[Callable[[bool, int, int, float], Awaitable[None]]] = None,
    ) -> None:
        self.socket_path = socket_path
        self._on_track_ended = on_track_ended
        self._on_state_changed = on_state_changed
        self._proc: Optional[asyncio.subprocess.Process] = None
        self._reader: Optional[asyncio.StreamReader] = None
        self._writer: Optional[asyncio.StreamWriter] = None
        self._event_task: Optional[asyncio.Task] = None
        self._poll_task: Optional[asyncio.Task] = None
        self._req_id = 0
        self._pending: dict[int, asyncio.Future] = {}
        self._playing = False
        self._position_ms = 0
        self._duration_ms = 0
        self._volume = 1.0
        self._ignore_next_eof = False

    async def start(self) -> None:
        if self._proc is not None and self._proc.returncode is None:
            return
        sock = Path(self.socket_path)
        if sock.exists():
            try:
                sock.unlink()
            except OSError:
                pass
        mpv_args = [
            "mpv",
            "--no-video",
            "--audio-display=no",
            "--idle=yes",
            "--really-quiet",
            "--force-window=no",
            f"--input-ipc-server={self.socket_path}",
        ]
        audio_out = os.environ.get("PIXELPLAY_AUDIO_OUT", "").strip()
        if audio_out:
            mpv_args.append(f"--ao={audio_out}")

        self._proc = await asyncio.create_subprocess_exec(
            *mpv_args,
            stdout=asyncio.subprocess.DEVNULL,
            stderr=asyncio.subprocess.DEVNULL,
        )
        for _ in range(50):
            if os.path.exists(self.socket_path):
                break
            await asyncio.sleep(0.05)
        self._reader, self._writer = await asyncio.open_unix_connection(self.socket_path)
        self._event_task = asyncio.create_task(self._read_events())
        self._poll_task = asyncio.create_task(self._poll_position())

    async def shutdown(self) -> None:
        if self._poll_task:
            self._poll_task.cancel()
        if self._event_task:
            self._event_task.cancel()
        if self._writer:
            try:
                await self._send_command(["quit"])
            except Exception:
                pass
            self._writer.close()
        if self._proc and self._proc.returncode is None:
            try:
                self._proc.terminate()
                await asyncio.wait_for(self._proc.wait(), timeout=2.0)
            except Exception:
                self._proc.kill()
        self._proc = None
        self._reader = None
        self._writer = None

    async def _send_command(self, cmd: list) -> object:
        if self._writer is None:
            await self.start()
        assert self._writer is not None
        self._req_id += 1
        req_id = self._req_id
        fut: asyncio.Future = asyncio.get_running_loop().create_future()
        self._pending[req_id] = fut
        payload = json.dumps({"command": cmd, "request_id": req_id}) + "\n"
        self._writer.write(payload.encode("utf-8"))
        await self._writer.drain()
        try:
            return await asyncio.wait_for(fut, timeout=3.0)
        finally:
            self._pending.pop(req_id, None)

    async def _read_events(self) -> None:
        assert self._reader is not None
        try:
            while True:
                line = await self._reader.readline()
                if not line:
                    break
                try:
                    msg = json.loads(line.decode("utf-8", errors="replace"))
                except json.JSONDecodeError:
                    continue
                if "request_id" in msg and msg["request_id"] in self._pending:
                    fut = self._pending[msg["request_id"]]
                    if not fut.done():
                        fut.set_result(msg.get("data"))
                    continue
                event = msg.get("event")
                if event == "end-file":
                    reason = msg.get("reason")
                    if reason == "eof" and not self._ignore_next_eof:
                        self._playing = False
                        if self._on_track_ended:
                            asyncio.create_task(self._on_track_ended())
                    self._ignore_next_eof = False
        except asyncio.CancelledError:
            pass
        except Exception as exc:
            logger.warning("mpv IPC reader stopped: %s", exc)

    async def _poll_position(self) -> None:
        try:
            while True:
                await asyncio.sleep(0.4)
                if not self._playing or self._writer is None:
                    continue
                try:
                    pos_s = await self._send_command(["get_property", "time-pos"])
                    dur_s = await self._send_command(["get_property", "duration"])
                    if isinstance(pos_s, (int, float)):
                        self._position_ms = max(0, int(pos_s * 1000))
                    if isinstance(dur_s, (int, float)):
                        self._duration_ms = max(0, int(dur_s * 1000))
                    if self._on_state_changed:
                        await self._on_state_changed(
                            self._playing, self._position_ms, self._duration_ms, self._volume
                        )
                except Exception:
                    pass
        except asyncio.CancelledError:
            pass

    async def load_track(self, stream_url: str, position_ms: int, auto_play: bool) -> None:
        await self.start()
        self._ignore_next_eof = True
        start_sec = max(0.0, position_ms / 1000.0)
        await self._send_command(["set_property", "pause", not auto_play])
        await self._send_command(["loadfile", stream_url, "replace", f"start={start_sec:.2f}"])
        self._ignore_next_eof = False
        self._playing = auto_play
        self._position_ms = position_ms
        if self._on_state_changed:
            await self._on_state_changed(
                self._playing, self._position_ms, self._duration_ms, self._volume
            )

    async def play(self) -> None:
        await self.start()
        await self._send_command(["set_property", "pause", False])
        self._playing = True
        if self._on_state_changed:
            await self._on_state_changed(
                self._playing, self._position_ms, self._duration_ms, self._volume
            )

    async def pause(self) -> None:
        if self._writer is None:
            return
        await self._send_command(["set_property", "pause", True])
        self._playing = False
        if self._on_state_changed:
            await self._on_state_changed(
                self._playing, self._position_ms, self._duration_ms, self._volume
            )

    async def seek(self, position_ms: int) -> None:
        if self._writer is None:
            return
        await self._send_command(["seek", max(0.0, position_ms / 1000.0), "absolute"])
        self._position_ms = max(0, position_ms)
        if self._on_state_changed:
            await self._on_state_changed(
                self._playing, self._position_ms, self._duration_ms, self._volume
            )

    async def set_volume(self, volume: float) -> None:
        self._volume = max(0.0, min(1.0, float(volume)))
        if self._writer is not None:
            await self._send_command(["set_property", "volume", int(self._volume * 100)])
        if self._on_state_changed:
            await self._on_state_changed(
                self._playing, self._position_ms, self._duration_ms, self._volume
            )

    async def stop(self) -> None:
        self._playing = False
        self._position_ms = 0
        if self._writer is not None:
            try:
                self._ignore_next_eof = True
                await self._send_command(["stop"])
            except Exception:
                pass
