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
from typing import Dict, List, Optional


@dataclass(frozen=True)
class HostConfig:
    host_id: str
    host_name: str
    lan_port: int = 47891
    ui_port: int = 47892
    os_type: str = "linux"
    device_role: str = "desktop"  # "desktop" | "speaker"
    enable_mpris: bool = True


def _detect_default_os_type(device_role: str) -> str:
    if device_role == "speaker":
        return "linux-speaker"
    try:
        os_release = Path("/etc/os-release").read_text(encoding="utf-8").lower()
        if "id=fedora" in os_release:
            return "fedora"
        if "id=debian" in os_release:
            return "debian"
        if "id=ubuntu" in os_release:
            return "ubuntu"
        if "id=arch" in os_release:
            return "arch"
    except Exception:
        pass
    return "linux"


def _parse_bool_env(val: Optional[str]) -> Optional[bool]:
    if val is None or not val.strip():
        return None
    return val.strip().lower() in ("1", "true", "yes", "on")


class ConnectConfigStore:
    def __init__(
        self,
        config_dir: Optional[Path] = None,
        host_name_override: Optional[str] = None,
        os_type_override: Optional[str] = None,
        device_role_override: Optional[str] = None,
        enable_mpris_override: Optional[bool] = None,
    ) -> None:
        self.config_dir = config_dir or (Path.home() / ".config" / "pixelplay-connect")
        self.config_dir.mkdir(parents=True, exist_ok=True)
        self.config_path = self.config_dir / "config.json"
        self.paired_path = self.config_dir / "paired.json"
        self._host_config = self._load_or_create_host_config(
            host_name_override=host_name_override,
            os_type_override=os_type_override,
            device_role_override=device_role_override,
            enable_mpris_override=enable_mpris_override,
        )
        self._paired: Dict[str, Dict[str, object]] = self._load_paired()

    @property
    def host_config(self) -> HostConfig:
        return self._host_config

    def _load_or_create_host_config(
        self,
        host_name_override: Optional[str] = None,
        os_type_override: Optional[str] = None,
        device_role_override: Optional[str] = None,
        enable_mpris_override: Optional[bool] = None,
    ) -> HostConfig:
        raw: Dict[str, object] = {}
        if self.config_path.exists():
            try:
                parsed = json.loads(self.config_path.read_text(encoding="utf-8"))
                if isinstance(parsed, dict):
                    raw = parsed
            except Exception:
                raw = {}

        env_role = os.environ.get("PIXELPLAY_ROLE", "").strip().lower() or None
        device_role = (
            device_role_override
            or env_role
            or str(raw.get("deviceRole") or "desktop").strip().lower()
        )
        if device_role not in ("desktop", "speaker"):
            device_role = "desktop"

        env_os = os.environ.get("PIXELPLAY_OS", "").strip().lower() or None
        os_type = (
            os_type_override
            or env_os
            or (str(raw.get("osType")).strip().lower() if raw.get("osType") else None)
            or _detect_default_os_type(device_role)
        )

        env_name = os.environ.get("PIXELPLAY_HOST_NAME", "").strip() or None
        host_name = (
            host_name_override
            or env_name
            or (str(raw.get("hostName")).strip() if raw.get("hostName") else None)
            or self._default_host_name(os_type, device_role)
        )

        disable_mpris_env = _parse_bool_env(os.environ.get("PIXELPLAY_DISABLE_MPRIS"))
        if enable_mpris_override is not None:
            enable_mpris = enable_mpris_override
        elif disable_mpris_env is not None:
            enable_mpris = not disable_mpris_env
        elif "enableMpris" in raw:
            enable_mpris = bool(raw["enableMpris"])
        else:
            enable_mpris = device_role != "speaker"

        host_id = str(raw.get("hostId") or uuid.uuid4())
        lan_port = int(os.environ.get("PIXELPLAY_LAN_PORT") or raw.get("lanPort") or 47891)
        ui_port = int(os.environ.get("PIXELPLAY_UI_PORT") or raw.get("uiPort") or 47892)

        cfg = HostConfig(
            host_id=host_id,
            host_name=host_name,
            lan_port=lan_port,
            ui_port=ui_port,
            os_type=os_type,
            device_role=device_role,
            enable_mpris=enable_mpris,
        )
        if not self.config_path.exists():
            self.config_path.write_text(
                json.dumps(
                    {
                        "hostId": cfg.host_id,
                        "hostName": cfg.host_name,
                        "lanPort": cfg.lan_port,
                        "uiPort": cfg.ui_port,
                        "osType": cfg.os_type,
                        "deviceRole": cfg.device_role,
                        "enableMpris": cfg.enable_mpris,
                    },
                    indent=2,
                ),
                encoding="utf-8",
            )
        return cfg

    @staticmethod
    def _default_host_name(os_type: str = "linux", device_role: str = "desktop") -> str:
        hostname = socket.gethostname().strip()
        if device_role == "speaker":
            return hostname if hostname and hostname.lower() != "localhost" else "Wi-Fi Speaker"
        if os_type == "fedora":
            if not hostname or hostname.lower() in ("localhost", "fedora"):
                return "Fedora"
            return f"Fedora ({hostname})"
        if not hostname or hostname.lower() == "localhost":
            return os_type.capitalize()
        return hostname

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

    def list_paired_devices(self) -> List[Dict[str, object]]:
        return [
            {
                "deviceId": str(entry.get("deviceId", dev_id)),
                "deviceName": str(entry.get("deviceName", "Android")),
                "pairedAt": int(entry.get("pairedAt", 0)),
            }
            for dev_id, entry in self._paired.items()
        ]

    def revoke_paired_device(self, device_id: str) -> bool:
        if device_id in self._paired:
            del self._paired[device_id]
            self._save_paired()
            return True
        return False

    def verify_token(self, device_id: str, auth_token: str) -> bool:
        entry = self._paired.get(device_id)
        if not entry:
            return False
        stored = entry.get("token")
        if not isinstance(stored, str) or not auth_token:
            return False
        return hmac.compare_digest(stored, auth_token)
