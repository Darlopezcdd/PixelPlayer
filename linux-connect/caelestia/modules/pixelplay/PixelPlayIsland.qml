import QtQuick
import QtQuick.Layouts
import Quickshell
import Quickshell.Wayland
import qs.services

Variants {
    model: Quickshell.screens

    delegate: PanelWindow {
        id: win

        required property ShellScreen modelData
        screen: modelData

        readonly property string st: PixelPlayConnect.uiState
        readonly property bool isVisibleState: st !== "idle"
        property bool hovered: false
        readonly property bool expandedCompact: st === "compact" && hovered

        visible: isVisibleState || pill.opacity > 0.01
        color: "transparent"
        exclusionMode: ExclusionMode.Ignore
        WlrLayershell.layer: WlrLayer.Overlay
        WlrLayershell.namespace: "pixelplay-island"

        anchors {
            top: true
        }

        margins {
            top: 0
        }

        implicitWidth: Math.max(pill.width + 24, 180)
        implicitHeight: Math.max(pill.height + 6, 32)

        mask: Region {
            item: pill
        }

        function batteryIcon(pct) {
            if (pct < 0) return "";
            if (pct >= 80) return "󰁹";
            if (pct >= 50) return "󰁿";
            if (pct >= 20) return "󰁼";
            return "󰁺";
        }

        Rectangle {
            id: pill
            anchors.horizontalCenter: parent.horizontalCenter
            y: win.isVisibleState ? 0 : -height - 6
            opacity: win.isVisibleState ? 1.0 : 0.0

            width: {
                if (win.st === "pairing") return Math.max(330, pairingRow.implicitWidth + 32);
                if (win.st === "connected_banner") return Math.max(240, bannerRow.implicitWidth + 28);
                if (win.expandedCompact) return Math.max(300, expandedCol.implicitWidth + 28);
                if (win.st === "compact") return Math.max(132, compactRow.implicitWidth + 20);
                if (win.st === "disconnected") return Math.max(140, discRow.implicitWidth + 22);
                return 110;
            }

            height: {
                if (win.st === "pairing") return pairingRow.implicitHeight + 20;
                if (win.st === "connected_banner") return 34;
                if (win.expandedCompact) return expandedCol.implicitHeight + 20;
                if (win.st === "compact") return 24;
                if (win.st === "disconnected") return 28;
                return 20;
            }

            topLeftRadius: 0
            topRightRadius: 0
            bottomLeftRadius: 16
            bottomRightRadius: 16
            color: Colours.palette.m3surface
            border.width: 0
            clip: true

            Behavior on width {
                NumberAnimation { duration: 280; easing.type: Easing.OutBack; easing.overshoot: 0.7 }
            }
            Behavior on height {
                NumberAnimation { duration: 260; easing.type: Easing.OutBack; easing.overshoot: 0.7 }
            }
            Behavior on y {
                NumberAnimation { duration: 320; easing.type: Easing.OutBack; easing.overshoot: 0.9 }
            }
            Behavior on opacity {
                NumberAnimation { duration: 200; easing.type: Easing.OutCubic }
            }

            HoverHandler {
                onHoveredChanged: win.hovered = hovered
            }

            // 1) PAIRING PROMPT (Persistent until Accept or Reject clicked)
            ColumnLayout {
                id: pairingRow
                anchors.centerIn: parent
                spacing: 8
                visible: win.st === "pairing"

                RowLayout {
                    spacing: 8
                    Layout.alignment: Qt.AlignHCenter

                    Rectangle {
                        width: 8
                        height: 8
                        radius: 4
                        color: Colours.palette.m3primary
                    }

                    Text {
                        text: (PixelPlayConnect.deviceName || "PixelPlayer") + " quiere conectarse"
                        color: Colours.palette.m3onSurface
                        font.pixelSize: 12
                        font.weight: Font.DemiBold
                    }

                    Text {
                        visible: PixelPlayConnect.batteryPct >= 0
                        text: PixelPlayConnect.batteryPct + "%"
                        color: Colours.palette.m3onSurfaceVariant
                        font.pixelSize: 11
                    }
                }

                RowLayout {
                    spacing: 10
                    Layout.alignment: Qt.AlignHCenter

                    Rectangle {
                        implicitWidth: acceptTxt.implicitWidth + 24
                        implicitHeight: 26
                        radius: 13
                        color: acceptArea.containsMouse
                            ? Qt.lighter(Colours.palette.m3primary, 1.1)
                            : Colours.palette.m3primary

                        Text {
                            id: acceptTxt
                            anchors.centerIn: parent
                            text: "Aceptar"
                            color: Colours.palette.m3onPrimary
                            font.pixelSize: 11
                            font.weight: Font.Bold
                        }

                        MouseArea {
                            id: acceptArea
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onClicked: PixelPlayConnect.acceptPairing()
                        }
                    }

                    Rectangle {
                        implicitWidth: rejectTxt.implicitWidth + 24
                        implicitHeight: 26
                        radius: 13
                        color: rejectArea.containsMouse
                            ? Qt.alpha(Colours.palette.m3error, 0.25)
                            : Colours.palette.m3surfaceContainerHighest

                        Text {
                            id: rejectTxt
                            anchors.centerIn: parent
                            text: "Rechazar"
                            color: Colours.palette.m3error
                            font.pixelSize: 11
                            font.weight: Font.DemiBold
                        }

                        MouseArea {
                            id: rejectArea
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onClicked: PixelPlayConnect.rejectPairing()
                        }
                    }
                }
            }

            // 2) CONNECTED BANNER (3.5s -> collapses to compact)
            RowLayout {
                id: bannerRow
                anchors.centerIn: parent
                spacing: 8
                visible: win.st === "connected_banner"

                Rectangle {
                    width: 8
                    height: 8
                    radius: 4
                    color: "#4ADE80"
                }

                Text {
                    text: "Conectado"
                    color: Colours.palette.m3primary
                    font.pixelSize: 12
                    font.weight: Font.Bold
                }

                Text {
                    text: "·  " + (PixelPlayConnect.deviceName || "Android")
                    color: Colours.palette.m3onSurface
                    font.pixelSize: 12
                    font.weight: Font.Medium
                }

                Text {
                    visible: PixelPlayConnect.batteryPct >= 0
                    text: win.batteryIcon(PixelPlayConnect.batteryPct) + " " + PixelPlayConnect.batteryPct + "%"
                    color: Colours.palette.m3onSurfaceVariant
                    font.pixelSize: 11
                    font.weight: Font.Medium
                }
            }

            // 3) COMPACT DROP (mini top-center pill)
            RowLayout {
                id: compactRow
                anchors.centerIn: parent
                spacing: 6
                visible: win.st === "compact" && !win.expandedCompact

                Rectangle {
                    width: 6
                    height: 6
                    radius: 3
                    color: PixelPlayConnect.isPlaying ? "#4ADE80" : Colours.palette.m3outline
                }

                Text {
                    text: PixelPlayConnect.deviceName || "PixelPlayer"
                    color: Colours.palette.m3onSurface
                    font.pixelSize: 11
                    font.weight: Font.Medium
                    elide: Text.ElideRight
                    Layout.maximumWidth: 96
                }

                Text {
                    visible: PixelPlayConnect.batteryPct >= 0
                    text: PixelPlayConnect.batteryPct + "%"
                    color: Colours.palette.m3onSurfaceVariant
                    font.pixelSize: 10
                }
            }

            // 4) COMPACT EXPANDED ON HOVER (mini controls + album art + disconnect)
            ColumnLayout {
                id: expandedCol
                anchors.centerIn: parent
                spacing: 8
                visible: win.expandedCompact

                RowLayout {
                    spacing: 10

                    Rectangle {
                        width: 34
                        height: 34
                        radius: 8
                        color: Colours.palette.m3surfaceContainerHighest
                        clip: true

                        Image {
                            anchors.fill: parent
                            source: PixelPlayConnect.artUrl
                            fillMode: Image.PreserveAspectCrop
                            visible: PixelPlayConnect.artUrl !== ""
                        }

                        Text {
                            anchors.centerIn: parent
                            visible: PixelPlayConnect.artUrl === ""
                            text: "♪"
                            color: Colours.palette.m3primary
                            font.pixelSize: 16
                        }
                    }

                    ColumnLayout {
                        spacing: 1
                        Layout.maximumWidth: 160

                        Text {
                            text: PixelPlayConnect.trackTitle || (PixelPlayConnect.deviceName + " conectado")
                            color: Colours.palette.m3onSurface
                            font.pixelSize: 12
                            font.weight: Font.DemiBold
                            elide: Text.ElideRight
                            Layout.fillWidth: true
                        }

                        Text {
                            text: (PixelPlayConnect.trackArtist || PixelPlayConnect.deviceName) +
                                  (PixelPlayConnect.batteryPct >= 0 ? " · " + PixelPlayConnect.batteryPct + "%" : "")
                            color: Colours.palette.m3onSurfaceVariant
                            font.pixelSize: 10
                            elide: Text.ElideRight
                            Layout.fillWidth: true
                        }
                    }

                    RowLayout {
                        spacing: 6

                        Text {
                            text: "⏮"
                            color: Colours.palette.m3onSurface
                            font.pixelSize: 13
                            MouseArea {
                                anchors.fill: parent
                                cursorShape: Qt.PointingHandCursor
                                onClicked: PixelPlayConnect.previousTrack()
                            }
                        }

                        Text {
                            text: PixelPlayConnect.isPlaying ? "⏸" : "▶"
                            color: Colours.palette.m3primary
                            font.pixelSize: 14
                            MouseArea {
                                anchors.fill: parent
                                cursorShape: Qt.PointingHandCursor
                                onClicked: PixelPlayConnect.togglePlay()
                            }
                        }

                        Text {
                            text: "⏭"
                            color: Colours.palette.m3onSurface
                            font.pixelSize: 13
                            MouseArea {
                                anchors.fill: parent
                                cursorShape: Qt.PointingHandCursor
                                onClicked: PixelPlayConnect.nextTrack()
                            }
                        }

                        Text {
                            text: "✕"
                            color: Colours.palette.m3error
                            font.pixelSize: 12
                            MouseArea {
                                anchors.fill: parent
                                cursorShape: Qt.PointingHandCursor
                                onClicked: PixelPlayConnect.disconnectDevice()
                            }
                        }
                    }
                }
            }

            // 5) DISCONNECTED BANNER (1.5s -> idle)
            RowLayout {
                id: discRow
                anchors.centerIn: parent
                spacing: 6
                visible: win.st === "disconnected"

                Rectangle {
                    width: 7
                    height: 7
                    radius: 3.5
                    color: Colours.palette.m3error
                }

                Text {
                    text: "Desconectado"
                    color: Colours.palette.m3onSurfaceVariant
                    font.pixelSize: 11
                    font.weight: Font.Medium
                }
            }
        }
    }
}
