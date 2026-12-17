#!/bin/sh
# Build and install the Connpositor host into ~/.local (no root needed).
#   bin/connpositor-host, bin/connpositor-wincast, bin/connpositor-input, bin/connpositor-usbip,
#   bin/connpositor-shell
set -eu
root="$(cd "$(dirname "$0")/.." && pwd)"
prefix="${PREFIX:-$HOME/.local}"

make -C "$root/native/wincast" install PREFIX="$prefix"
make -C "$root/native/input" install PREFIX="$prefix"
make -C "$root/native/usbip" install PREFIX="$prefix"

"$root/gradlew" -p "$root" --quiet :host:installDist
rm -rf "$prefix/share/connpositor/host"
mkdir -p "$prefix/share/connpositor"
cp -r "$root/host/build/install/connpositor-host" "$prefix/share/connpositor/host"
ln -sf "$prefix/share/connpositor/host/bin/connpositor-host" "$prefix/bin/connpositor-host"
ln -sf "$prefix/share/connpositor/host/bin/connpositor-probe" "$prefix/bin/connpositor-probe"
install -Dm755 "$root/tools/connpositor-shell" "$prefix/bin/connpositor-shell"

# Tray and application icons, the launcher entry and the systemd user service (not enabled here: see
# README, or "Start at login" in the tray menu).
for icon in "$root"/config/icons/*.svg; do
    install -Dm644 "$icon" "$prefix/share/icons/hicolor/scalable/apps/$(basename "$icon")"
done
install -Dm644 "$root/config/connpositor.desktop" "$prefix/share/applications/connpositor.desktop"
units="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
[ -f "$units/connpositor-host.service" ] ||
    install -Dm644 "$root/config/connpositor-host.service" "$units/connpositor-host.service"
systemctl --user daemon-reload 2>/dev/null || true

conf="${XDG_CONFIG_HOME:-$HOME/.config}/connpositor"
mkdir -p "$conf"
[ -f "$conf/tmux.conf" ] || cp "$root/config/tmux.conf" "$conf/tmux.conf"

install -Dm755 "$root/tools/connpositor-qt" "$prefix/bin/connpositor-qt"
plugins=0

# Konsole plugin: every Konsole session becomes a native terminal on the tablet (no tmux needed).
if command -v konsole >/dev/null 2>&1 && command -v cmake >/dev/null 2>&1; then
    if "$root/native/konsole-plugin/build.sh"; then
        plugins=1
    else
        echo "warning: the Konsole plugin was not built; Konsole windows stay video unless their shell runs in tmux" >&2
    fi
fi

# Qt platform plugin: windows of Qt applications (Dolphin, Kate, Okular, ...) are drawn by the device
# itself, looking exactly as on the laptop. Its sources are kept so connpositor-host can rebuild it
# after a Qt update (until then Qt's own Wayland plugin is used).
if command -v cmake >/dev/null 2>&1 && { command -v qmake6 || command -v qtpaths6; } >/dev/null 2>&1; then
    rm -rf "$prefix/share/connpositor/qt-platform"
    mkdir -p "$prefix/share/connpositor/qt-platform"
    cp "$root/native/qt-platform/"*.cpp "$root/native/qt-platform/"*.h "$root/native/qt-platform/"*.json \
        "$root/native/qt-platform/CMakeLists.txt" "$root/native/qt-platform/build.sh" "$prefix/share/connpositor/qt-platform/"
    if PREFIX="$prefix" "$prefix/share/connpositor/qt-platform/build.sh"; then
        plugins=1
    else
        echo "warning: the Qt plugin was not built; Qt applications are shown as video" >&2
    fi
fi

if [ "$plugins" = 1 ]; then
    # Konsole and Qt find the plugins through QT_PLUGIN_PATH; Plasma sources these scripts at login.
    envdir="${XDG_CONFIG_HOME:-$HOME/.config}/plasma-workspace/env"
    mkdir -p "$envdir"
    cat > "$envdir/connpositor.sh" <<'EOF'
# Added by Connpositor (tools/install-host.sh): lets Qt applications load the Connpositor plugins
# from ~/.local/lib/qt6/plugins, so a device can show Konsole sessions natively and draw Qt windows
# itself. Delete this file (and log in again) to undo; to keep it but turn the Qt plugin off, create
# ~/.config/connpositor/qt-plugin-disabled.
case ":${QT_PLUGIN_PATH:-}:" in
    *":$HOME/.local/lib/qt6/plugins:"*) ;;
    *) export QT_PLUGIN_PATH="$HOME/.local/lib/qt6/plugins${QT_PLUGIN_PATH:+:$QT_PLUGIN_PATH}" ;;
esac
EOF
    echo "Plugins installed; applications started after your next login load them."
    echo "  (now: connpositor-qt dolphin, connpositor-qt konsole)"
fi

echo "Installed. Start Connpositor from the application launcher, or: systemctl --user enable --now connpositor-host"
