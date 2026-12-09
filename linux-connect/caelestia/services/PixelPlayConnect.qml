pragma Singleton

import QtQuick
import Quickshell
import Quickshell.Io

Singleton {
    id: root

    property string uiState: "idle" // idle | pairing | connected_banner | compact | disconnected
    property string hostName: "Fedora"
    property string deviceName: ""
    property int batteryPct: -1
    property string trackTitle: ""
    property string trackArtist: ""
    property string artUrl: ""
    property bool isPlaying: false
    property real volume: 1.0

    readonly property string pythonBin: Quickshell.env("HOME") + "/.local/share/pixelplay-connect/.venv/bin/python3"
    readonly property string bridgeScript: Quickshell.env("HOME") + "/.local/share/pixelplay-connect/ui_bridge.py"

    function sendAction(actionName) {
        if (!bridge.running)
            return;
        bridge.write(JSON.stringify({ action: actionName }) + "\n");
    }

    function acceptPairing() {
        sendAction("accept_pairing");
    }

    function rejectPairing() {
        sendAction("reject_pairing");
    }

    function togglePlay() {
        sendAction("toggle_play");
    }

    function nextTrack() {
        sendAction("next");
    }

    function previousTrack() {
        sendAction("previous");
    }

    function disconnectDevice() {
        sendAction("disconnect");
    }

    function applySnapshot(rawLine) {
        try {
            const msg = JSON.parse(rawLine);
            if (msg.hostName !== undefined) root.hostName = String(msg.hostName);
            if (msg.deviceName !== undefined) root.deviceName = String(msg.deviceName);
            if (msg.batteryPct !== undefined) root.batteryPct = Number(msg.batteryPct);
            if (msg.trackTitle !== undefined) root.trackTitle = String(msg.trackTitle);
            if (msg.trackArtist !== undefined) root.trackArtist = String(msg.trackArtist);
            if (msg.artUrl !== undefined) root.artUrl = String(msg.artUrl);
            if (msg.isPlaying !== undefined) root.isPlaying = Boolean(msg.isPlaying);
            if (msg.volume !== undefined) root.volume = Number(msg.volume);

            if (msg.uiState !== undefined) {
                const nextState = String(msg.uiState);
                root.uiState = nextState;
                if (nextState === "connected_banner") {
                    bannerCollapseTimer.restart();
                    disconnectHideTimer.stop();
                } else if (nextState === "disconnected") {
                    bannerCollapseTimer.stop();
                    disconnectHideTimer.restart();
                } else if (nextState === "pairing") {
                    // Never auto-dismiss pairing prompt; wait until user clicks Accept or Reject
                    bannerCollapseTimer.stop();
                    disconnectHideTimer.stop();
                } else {
                    bannerCollapseTimer.stop();
                    disconnectHideTimer.stop();
                }
            }
        } catch (e) {
            // Ignore malformed JSON lines
        }
    }

    Timer {
        id: bannerCollapseTimer
        interval: 3500
        repeat: false
        onTriggered: {
            if (root.uiState === "connected_banner") {
                root.uiState = "compact";
                root.sendAction("collapse_compact");
            }
        }
    }

    Timer {
        id: disconnectHideTimer
        interval: 1500
        repeat: false
        onTriggered: {
            if (root.uiState === "disconnected") {
                root.uiState = "idle";
            }
        }
    }

    Timer {
        id: restartTimer
        interval: 3000
        repeat: false
        onTriggered: {
            if (!bridge.running) {
                bridge.running = true;
            }
        }
    }

    Process {
        id: bridge
        running: true
        stdinEnabled: true
        command: [root.pythonBin, root.bridgeScript]

        stdout: SplitParser {
            onRead: data => root.applySnapshot(data)
        }

        onExited: {
            restartTimer.restart();
        }
    }
}
