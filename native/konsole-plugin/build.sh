#!/bin/sh
# Build the Connpositor Konsole plugin for the installed Konsole and install it into
# ~/.local/lib/qt6/plugins/konsoleplugins (no sudo).
#
# The plugin uses Konsole's internal classes, so it must be compiled against the source of exactly
# the installed version: this script downloads that release from download.kde.org (checking the
# published SHA-256), configures it once to get Konsole's generated headers, and builds only the
# plugin. Re-run it after a Konsole update; until then Konsole simply does not load the old plugin
# (it links to libkonsoleprivate.so.<version>).
#
# Konsole finds the plugin through QT_PLUGIN_PATH; install-host.sh sets that for your Plasma
# session (effective from the next login). Only Konsole windows started afterwards load it.
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
ver="$(konsole --version 2>/dev/null | awk '{print $2}')"
if [ -z "$ver" ]; then
    echo "konsole is not installed" >&2
    exit 1
fi
cache="${XDG_CACHE_HOME:-$HOME/.cache}/connpositor/konsole-$ver"
src="$cache/konsole-$ver"
mkdir -p "$cache"

if [ ! -f "$src/CMakeLists.txt" ]; then
    url="https://download.kde.org/stable/release-service/$ver/src/konsole-$ver.tar.xz"
    echo "downloading Konsole $ver source"
    curl -sSfL --max-time 300 -o "$cache/konsole-$ver.tar.xz" "$url"
    expected="$(curl -sSfL --max-time 60 "$url.sha256" | awk '{print $1}')"
    actual="$(sha256sum "$cache/konsole-$ver.tar.xz" | awk '{print $1}')"
    if [ -z "$expected" ] || [ "$expected" != "$actual" ]; then
        echo "checksum mismatch for konsole-$ver.tar.xz (expected '$expected', got '$actual')" >&2
        rm -f "$cache/konsole-$ver.tar.xz"
        exit 1
    fi
    tar -C "$cache" -xf "$cache/konsole-$ver.tar.xz"
fi

if [ ! -f "$cache/build/src/config-konsole.h" ]; then
    echo "configuring Konsole $ver (generated headers only)"
    cmake -S "$src" -B "$cache/build" -DBUILD_TESTING=OFF -DCMAKE_INSTALL_PREFIX=/usr >"$cache/configure.log" 2>&1 || {
        echo "configuring Konsole failed, see $cache/configure.log" >&2
        exit 1
    }
fi

cmake -S "$here" -B "$cache/plugin-build" -DCMAKE_BUILD_TYPE=RelWithDebInfo \
    -DKONSOLE_SOURCE_DIR="$src" -DKONSOLE_BUILD_DIR="$cache/build" -DKONSOLE_VERSION="$ver" >"$cache/plugin-configure.log" 2>&1 || {
    echo "configuring the plugin failed, see $cache/plugin-configure.log" >&2
    exit 1
}
cmake --build "$cache/plugin-build" -j"$(nproc)"

dest="$HOME/.local/lib/qt6/plugins/konsoleplugins"
install -Dm755 "$cache/plugin-build/konsole_connpositorplugin.so" "$dest/konsole_connpositorplugin.so"
echo "installed $dest/konsole_connpositorplugin.so (Konsole $ver)"
