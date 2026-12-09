#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
INSTALL_DIR="$HOME/.local/share/pixelplay-connect"
SYSTEMD_DIR="$HOME/.config/systemd/user"
CAELESTIA_DIR="$HOME/.config/quickshell/caelestia"

echo "[1/4] Installing pixelplay-connectd into $INSTALL_DIR ..."
mkdir -p "$INSTALL_DIR" "$SYSTEMD_DIR"
cp "$SCRIPT_DIR"/*.py "$SCRIPT_DIR/requirements.txt" "$INSTALL_DIR/"
chmod +x "$INSTALL_DIR/ui_bridge.py"

if [ ! -d "$INSTALL_DIR/.venv" ]; then
    python3 -m venv "$INSTALL_DIR/.venv"
fi
"$INSTALL_DIR/.venv/bin/pip" install -q -r "$INSTALL_DIR/requirements.txt"

echo "[2/4] Installing systemd --user service ..."
cp "$SCRIPT_DIR/pixelplay-connectd.service" "$SYSTEMD_DIR/pixelplay-connectd.service"
systemctl --user daemon-reload
systemctl --user enable --now pixelplay-connectd.service

echo "[3/4] Installing Caelestia Dynamic Island module (if Caelestia exists) ..."
if [ -d "$CAELESTIA_DIR" ] && [ -d "$SCRIPT_DIR/caelestia" ]; then
    mkdir -p "$CAELESTIA_DIR/services" "$CAELESTIA_DIR/modules/pixelplay"
    cp "$SCRIPT_DIR/caelestia/services/PixelPlayConnect.qml" "$CAELESTIA_DIR/services/PixelPlayConnect.qml"
    cp "$SCRIPT_DIR/caelestia/modules/pixelplay/PixelPlayIsland.qml" "$CAELESTIA_DIR/modules/pixelplay/PixelPlayIsland.qml"
    echo "Installed Caelestia QML files."
fi

echo "[4/4] Checking firewalld for port 47891/tcp and mdns ..."
if command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
    echo "Run the following once with sudo if your phone cannot reach Fedora over Wi-Fi:"
    echo "  sudo firewall-cmd --permanent --add-port=47891/tcp --add-service=mdns && sudo firewall-cmd --reload"
fi

echo "Done! Check status with: systemctl --user status pixelplay-connectd"
