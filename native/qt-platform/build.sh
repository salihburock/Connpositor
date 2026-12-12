#!/bin/sh
# Build the Connpositor Qt platform plugin for the installed Qt and install it into ~/.local (no sudo):
#   lib/qt6/plugins/platforms/libqconnpositor.so    front plugin for "wayland" (public Qt API)
#   lib/connpositor/libconnpositor-qt-recorder.so   Qt's Wayland backend + drawing capture (private API)
#   lib/connpositor/qt-recorder.version             the Qt version the recorder was built for
#
# Qt applications find the front plugin through QT_PLUGIN_PATH (install-host.sh sets it for your
# Plasma session). The recorder uses Qt's private API, so it only loads into the exact Qt version it
# was built for; after a Qt update the front plugin uses Qt's stock Wayland plugin until this script
# runs again (connpositor-host runs it by itself when it notices the update).
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
prefix="${PREFIX:-$HOME/.local}"
build="${XDG_CACHE_HOME:-$HOME/.cache}/connpositor/qt-platform-build"
mkdir -p "$(dirname "$build")"

qt="$( (qmake6 -query QT_VERSION || qtpaths6 --qt-query QT_VERSION || /usr/lib/qt6/bin/qtpaths --qt-query QT_VERSION) 2>/dev/null | head -n1)"
if [ -z "$qt" ]; then
    echo "Qt 6 development tools (qmake6) are not installed" >&2
    exit 1
fi

cmake -S "$here" -B "$build" -DCMAKE_BUILD_TYPE=RelWithDebInfo -DQT_NO_PRIVATE_MODULE_WARNING=ON >"$build.log" 2>&1 || {
    echo "configuring the Qt plugin failed (are Qt's private headers installed?), see $build.log" >&2
    exit 1
}
cmake --build "$build" -j"$(nproc)" >>"$build.log" 2>&1 || {
    echo "building the Qt plugin failed, see $build.log" >&2
    exit 1
}

# install(1) replaces the files (new inode): running applications keep the copy they loaded.
install -Dm755 "$build/libconnpositor-qt-recorder.so" "$prefix/lib/connpositor/libconnpositor-qt-recorder.so"
install -Dm755 "$build/libqconnpositor.so" "$prefix/lib/qt6/plugins/platforms/libqconnpositor.so"
echo "$qt" > "$prefix/lib/connpositor/qt-recorder.version"
echo "installed the Connpositor Qt plugin for Qt $qt"
