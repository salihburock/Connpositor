#!/bin/sh
# Create a Konsole profile "Connpositor" that is a copy of your current default profile, except
# that its shell runs inside tmux on the Connpositor socket. Terminals opened with this profile
# are mirrored natively on the tablet (text, not video). It does NOT change your default profile;
# pick it per tab, or set it as default in Konsole → Settings → Manage Profiles.
set -eu
dir="${XDG_DATA_HOME:-$HOME/.local/share}/konsole"
mkdir -p "$dir"
default="$(sed -n 's/^DefaultProfile=//p' "${XDG_CONFIG_HOME:-$HOME/.config}/konsolerc" 2>/dev/null | head -n1)"
shell_cmd="$(command -v connpositor-shell || echo "$HOME/.local/bin/connpositor-shell")"
out="$dir/Connpositor.profile"
if [ -n "$default" ] && [ -f "$dir/$default" ]; then
    # Copy everything except [General] Name/Command, which we set below.
    awk '
        /^\[/ { section = $0 }
        section == "[General]" && /^(Name|Command)=/ { next }
        { print }
    ' "$dir/$default" > "$out"
else
    : > "$out"
fi
if grep -q '^\[General\]' "$out"; then
    sed -i "/^\[General\]/a Name=Connpositor\nCommand=$shell_cmd" "$out"
else
    printf '\n[General]\nName=Connpositor\nCommand=%s\n' "$shell_cmd" >> "$out"
fi
echo "wrote $out (based on '${default:-defaults}')"
