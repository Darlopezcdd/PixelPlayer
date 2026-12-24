#!/usr/bin/env bash
set -euo pipefail

SPEAKER_NAME="${1:-Wi-Fi Speaker}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
INSTALL_DIR="$HOME/.local/share/pixelplay-connect"
CONFIG_DIR="$HOME/.config/pixelplay-connect"
SYSTEMD_DIR="$HOME/.config/systemd/user"

if ! command -v mpv >/dev/null 2>&1 && ! command -v ffplay >/dev/null 2>&1; then
    echo "ERROR: 'mpv' or 'ffplay' is required. Install one first (e.g. sudo apt install -y mpv)." >&2
    exit 1
fi

echo "[1/3] Installing pixelplay-connectd (Wi-Fi Speaker mode: '$SPEAKER_NAME') into $INSTALL_DIR ..."
mkdir -p "$INSTALL_DIR" "$CONFIG_DIR" "$SYSTEMD_DIR"
cp "$SCRIPT_DIR"/*.py "$SCRIPT_DIR/requirements.txt" "$INSTALL_DIR/"

if [ ! -d "$INSTALL_DIR/.venv" ]; then
    python3 -m venv "$INSTALL_DIR/.venv"
fi
"$INSTALL_DIR/.venv/bin/pip" install -q aiohttp

echo "[2/3] Writing speaker configuration ($CONFIG_DIR/speaker.env) ..."
cat > "$CONFIG_DIR/speaker.env" <<EOF
PIXELPLAY_HOST_NAME=$SPEAKER_NAME
PIXELPLAY_ROLE=speaker
PIXELPLAY_OS=linux-speaker
PIXELPLAY_DISABLE_MPRIS=1
PIXELPLAY_AUDIO_OUT=pulse
EOF

echo "[3/3] Installing systemd --user service (Nice=10, MemoryMax=128M) ..."
cp "$SCRIPT_DIR/pixelplay-connectd-speaker.service" "$SYSTEMD_DIR/pixelplay-connectd.service"
systemctl --user daemon-reload
systemctl --user enable --now pixelplay-connectd.service

echo "Done! Verify with:"
echo "  curl -s http://127.0.0.1:47891/health"
echo "  curl -s http://127.0.0.1:47892/ui/state"
