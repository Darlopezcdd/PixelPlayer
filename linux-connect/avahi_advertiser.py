from __future__ import annotations

import asyncio
import logging
import shutil
from typing import Optional

from config import HostConfig

logger = logging.getLogger("pixelplay.avahi")


class AvahiAdvertiser:
    def __init__(self, host_config: HostConfig) -> None:
        self._cfg = host_config
        self._proc: Optional[asyncio.subprocess.Process] = None

    async def start(self) -> None:
        exe = shutil.which("avahi-publish-service") or shutil.which("avahi-publish")
        if not exe:
            logger.warning("avahi-publish not found; mDNS discovery disabled")
            return
        args = [exe]
        if exe.endswith("avahi-publish"):
            args.append("-s")
        args.extend(
            [
                self._cfg.host_name,
                "_pixelplay._tcp",
                str(self._cfg.lan_port),
                "v=1",
                f"id={self._cfg.host_id}",
                f"os={self._cfg.os_type}",
                f"role={self._cfg.device_role}",
                f"name={self._cfg.host_name}",
            ]
        )
        self._proc = await asyncio.create_subprocess_exec(
            *args,
            stdout=asyncio.subprocess.DEVNULL,
            stderr=asyncio.subprocess.DEVNULL,
        )
        logger.info("Advertising _pixelplay._tcp on port %s as '%s'", self._cfg.lan_port, self._cfg.host_name)

    async def stop(self) -> None:
        if self._proc and self._proc.returncode is None:
            self._proc.terminate()
            try:
                await asyncio.wait_for(self._proc.wait(), timeout=2.0)
            except Exception:
                self._proc.kill()
        self._proc = None
