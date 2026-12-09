from __future__ import annotations

import hmac
import json
import os
import secrets
import socket
import time
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, Optional


@dataclass(frozen=True)
class HostConfig:
    host_id: str
    host_name: str
    lan_port: int = 47891
    ui_port: int = 47892


class ConnectConfigStore:
    def __init__(self, config_dir: Optional[Path] = None) -> None:
        self.config_dir = config_dir or (Path.home() / ".config" / "pixelplay-connect")
        self.config_dir.mkdir(parents=True, exist_ok=True)
        self.config_path = self.config_dir / "config.json"
        self.paired_path = self.config_dir / "paired.json"
        self._host_config = self._load_or_create_host_config()
        self._paired: Dict[str, Dict[str, object]] = self._load_paired()

    @property
    def host_config(self) -> HostConfig:
        return self._host_config

    def _load_or_create_host_config(self) -> HostConfig:
        if self.config_path.exists():
            try:
                raw = json.loads(self.config_path.read_text(encoding="utf-8"))
                return HostConfig(
                    host_id=str(raw["hostId"]),
                    host_name=str(raw.get("hostName") or self._default_host_name()),
                    lan_port=int(raw.get("lanPort", 47891)),
                    ui_port=int(raw.get("uiPort", 47892)),
                )
            except Exception:
                pass
        cfg = HostConfig(
            host_id=str(uuid.uuid4()),
            host_name=self._default_host_name(),
            lan_port=47891,
            ui_port=47892,
        )
        self.config_path.write_text(
            json.dumps(
                {
                    "hostId": cfg.host_id,
                    "hostName": cfg.host_name,
                    "lanPort": cfg.lan_port,
                    "uiPort": cfg.ui_port,
                },
                indent=2,
            ),
            encoding="utf-8",
        )
        return cfg

    @staticmethod
    def _default_host_name() -> str:
        hostname = socket.gethostname().strip()
        if not hostname or hostname.lower() in ("localhost", "fedora"):
            return "Fedora"
        return f"Fedora ({hostname})"

    def _load_paired(self) -> Dict[str, Dict[str, object]]:
        if not self.paired_path.exists():
            return {}
        try:
            data = json.loads(self.paired_path.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                return data
        except Exception:
            pass
        return {}

    def _save_paired(self) -> None:
        tmp_path = self.paired_path.with_suffix(".tmp")
        fd = os.open(tmp_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                json.dump(self._paired, fh, indent=2)
        finally:
            try:
                os.chmod(tmp_path, 0o600)
            except OSError:
                pass
        os.replace(tmp_path, self.paired_path)
        os.chmod(self.paired_path, 0o600)

    def add_paired_device(self, device_id: str, device_name: str) -> str:
        token = secrets.token_hex(32)
        self._paired[device_id] = {
            "deviceId": device_id,
            "deviceName": device_name,
            "token": token,
            "pairedAt": int(time.time()),
        }
        self._save_paired()
        return token

    def verify_token(self, device_id: str, auth_token: str) -> bool:
        entry = self._paired.get(device_id)
        if not entry:
            return False
        stored = entry.get("token")
        if not isinstance(stored, str) or not auth_token:
            return False
        return hmac.compare_digest(stored, auth_token)
