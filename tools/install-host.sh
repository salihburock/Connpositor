#!/bin/sh
# Build and install the Connpositor host into ~/.local (no root needed).
#   bin/connpositor-host, bin/connpositor-wincast, bin/connpositor-input, bin/connpositor-shell
set -eu
root="$(cd "$(dirname "$0")/.." && pwd)"
prefix="${PREFIX:-$HOME/.local}"

make -C "$root/native/wincast" install PREFIX="$prefix"
make -C "$root/native/input" install PREFIX="$prefix"

"$root/gradlew" -p "$root" --quiet :host:installDist
rm -rf "$prefix/share/connpositor/host"
mkdir -p "$prefix/share/connpositor"
cp -r "$root/host/build/install/connpositor-host" "$prefix/share/connpositor/host"
ln -sf "$prefix/share/connpositor/host/bin/connpositor-host" "$prefix/bin/connpositor-host"
ln -sf "$prefix/share/connpositor/host/bin/connpositor-probe" "$prefix/bin/connpositor-probe"
install -Dm755 "$root/tools/connpositor-shell" "$prefix/bin/connpositor-shell"

conf="${XDG_CONFIG_HOME:-$HOME/.config}/connpositor"
mkdir -p "$conf"
[ -f "$conf/tmux.conf" ] || cp "$root/config/tmux.conf" "$conf/tmux.conf"

# Konsole plugin: every Konsole session becomes a native terminal on the tablet (no tmux needed).
if command -v konsole >/dev/null 2>&1 && command -v cmake >/dev/null 2>&1; then
    if "$root/native/konsole-plugin/build.sh"; then
        # Konsole finds plugins through QT_PLUGIN_PATH; Plasma sources these scripts at login.
        envdir="${XDG_CONFIG_HOME:-$HOME/.config}/plasma-workspace/env"
        mkdir -p "$envdir"
        cat > "$envdir/connpositor.sh" <<'EOF'
# Added by Connpositor (tools/install-host.sh): lets Konsole load the Connpositor plugin from
# ~/.local/lib/qt6/plugins so the tablet can show Konsole sessions natively. Delete to undo.
case ":${QT_PLUGIN_PATH:-}:" in
    *":$HOME/.local/lib/qt6/plugins:"*) ;;
    *) export QT_PLUGIN_PATH="$HOME/.local/lib/qt6/plugins${QT_PLUGIN_PATH:+:$QT_PLUGIN_PATH}" ;;
esac
EOF
        echo "Konsole plugin installed; Konsole windows started after your next login load it."
        echo "  (now: QT_PLUGIN_PATH=$HOME/.local/lib/qt6/plugins konsole)"
    else
        echo "warning: the Konsole plugin was not built; Konsole windows stay video unless their shell runs in tmux" >&2
    fi
fi

echo "Installed. Start with: connpositor-host   (or: systemctl --user enable --now connpositor-host)"
