#!/bin/sh
# Print KWin's normal windows as JSON lines (one-shot, via a temporary KWin script).
set -eu
marker="CONNPOSITOR_$$_$(date +%s%N)"
script="$(mktemp --suffix=.js)"
trap 'rm -f "$script"' EXIT
cat > "$script" <<EOF
for (const w of workspace.stackingOrder) {
    if (!w.normalWindow) continue;
    const g = w.frameGeometry;
    print("$marker" + JSON.stringify({
        id: w.internalId.toString(), cls: w.resourceClass, pid: w.pid,
        caption: w.caption, minimized: w.minimized, active: w === workspace.activeWindow,
        x: g.x, y: g.y, w: g.width, h: g.height, opacity: w.opacity
    }));
}
EOF
name="connpositor_list_$$"
id=$(qdbus6 org.kde.KWin /Scripting org.kde.kwin.Scripting.loadScript "$script" "$name")
qdbus6 org.kde.KWin "/Scripting/Script$id" org.kde.kwin.Script.run >/dev/null
sleep 0.3
qdbus6 org.kde.KWin /Scripting org.kde.kwin.Scripting.unloadScript "$name" >/dev/null
journalctl --user --since "-10s" -o cat --no-pager | grep -F "$marker" | sed "s/.*$marker//"
