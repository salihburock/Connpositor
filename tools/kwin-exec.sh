#!/bin/sh
# Run a JavaScript snippet inside KWin (one-shot). Usage: kwin-exec.sh 'js code'
# The snippet can use print(); output lines are returned on stdout.
set -eu
marker="CONNPOSITOR_$$_$(date +%s%N)"
script="$(mktemp --suffix=.js)"
trap 'rm -f "$script"' EXIT
printf 'function out(s) { print("%s" + s); }\n%s\n' "$marker" "$1" > "$script"
name="connpositor_exec_$$"
id=$(qdbus6 org.kde.KWin /Scripting org.kde.kwin.Scripting.loadScript "$script" "$name")
qdbus6 org.kde.KWin "/Scripting/Script$id" org.kde.kwin.Script.run >/dev/null
sleep 0.3
qdbus6 org.kde.KWin /Scripting org.kde.kwin.Scripting.unloadScript "$name" >/dev/null
journalctl --user --since "-10s" -o cat --no-pager | grep -F "$marker" | sed "s/.*$marker//"
