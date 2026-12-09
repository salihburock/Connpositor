#!/bin/sh
# Register an executable with KWin so it may bind zkde_screencast_unstable_v1.
# KWin matches the client's executable path against Exec= of installed .desktop files.
set -eu
exe="$1"
dir="${XDG_DATA_HOME:-$HOME/.local/share}/applications"
mkdir -p "$dir"
cat > "$dir/dev.connpositor.wincast.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=Connpositor window capture
Comment=Per-window capture helper for Connpositor
Exec=$exe
NoDisplay=true
X-KDE-Wayland-Interfaces=zkde_screencast_unstable_v1
EOF
command -v kbuildsycoca6 >/dev/null && kbuildsycoca6 >/dev/null 2>&1 || true
echo "installed $dir/dev.connpositor.wincast.desktop"
