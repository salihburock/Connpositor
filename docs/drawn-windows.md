# Drawn windows: Qt applications drawn by the device

A window of a Qt application can reach the device as the drawing calls the application makes,
instead of as video. The device replays them with Android's own drawing, so the window looks
exactly as on the laptop (the same widgets, the Breeze style, the same fonts) while being rendered
by the device's GPU at the device's resolution.

## How it works

```
Qt application ──QPainter──▶ Qt raster engine ──pixels──▶ Wayland ──▶ KWin (the laptop's screen, unchanged)
                     │
                     └──▶ recorder (same calls) ──Unix socket──▶ connpositor-host ──TLS──▶ device: Canvas → GPU
```

1. **The plugin.** Qt applications choose their display backend ("platform plugin") when they start.
   `~/.local/lib/qt6/plugins/platforms/libqconnpositor.so` is found before Qt's own Wayland plugin
   (through `QT_PLUGIN_PATH`) and loads the recorder, `~/.local/lib/connpositor/libconnpositor-qt-recorder.so`.
   The recorder *is* Qt's Wayland backend: it subclasses it and changes one thing, the painting
   engine of window buffers, which is Qt's raster engine plus recording. The laptop's pixels are
   exactly what they would be without it.
2. **Recording only when watched.** Each Qt process listens on
   `$XDG_RUNTIME_DIR/connpositor/qt-<pid>.sock` (only the same user may connect). It records
   nothing until connpositor-host subscribes to one of its windows. Then it repaints that window
   once, completely, and from then on sends each repaint: the region that changed and the drawing
   calls that fill it.
3. **What is sent.** Paths, rectangles and lines with their pens and brushes (colours, gradients,
   textures), clips, transforms, opacity and composition modes; text as glyph ids and positions in
   the application's own font files; images once each (compressed), referred to by key afterwards.
   The format is described in `native/qt-platform/drawn.h`.
4. **The host** matches the plugin's windows to KWin's (process id, title, size; menus and tooltips
   by size), shows matching windows as `DRAWN`, relays the frames, and serves the font files
   (only files under the font directories).
5. **The device** decodes each frame into Android drawing records (`DrawnScene.kt`) and keeps
   the frames whose region is still visible, so the window can be drawn again at any size. Text is
   drawn with `Canvas.drawGlyphs` (Android 12+) from the same font files, fetched once and cached.
   Devices before Android 12 get these windows as video.

If the link falls behind, frames are dropped and the plugin repaints the window in full once the
link has caught up, as with video keyframes.

## Measured

- A whole Dolphin window (760×550, with icons): 29–41 KB; KWrite (640×480): 22 KB. Afterwards only
  changes: a blinking text cursor is about 5 KB per blink.
- Replayed by the device's drawing code (Robolectric, desktop Skia) and compared with the pixels Qt
  drew: 0.12 % (KWrite) and 0.18 % (Dolphin) of the pixels differ noticeably, at glyph edges where
  Skia and Qt anti-alias slightly differently; mean difference 0.65/255
  (`client-android/src/test/.../DrawnSceneTest.kt`).
- End to end through KWin and connpositor-host: a KWrite window was matched and switched to DRAWN
  within milliseconds of its process being contacted (`docs/feasibility-tests.md`, test 17).

## What it covers

| | |
|---|---|
| **Drawn** | Qt Widgets applications: Dolphin, Kate, KWrite, Okular, with their dialogs, menus and tooltips |
| **Video instead** | Windows with parts drawn on the GPU (Qt Quick pages, e.g. System Settings and Discover; OpenGL widgets such as KCalc's display): the plugin notices and the host shows them as video |
| | Applications started before the plugin was installed (they load it at their next start) |
| | Non-Qt applications (Chrome, Firefox, Electron, GTK): their drawing never leaves the application |
| **Not used at all** | The Plasma shell, the lock screen and session services, by name; any process with `CONNPOSITOR_QPA=0` or listed in `CONNPOSITOR_QPA_DENY`; everything when `~/.config/connpositor/qt-plugin-disabled` exists |

Qt Quick could be drawn too, from its scene graph or its software renderer; that is future work.

## Safety

- **Version lock.** The recorder uses Qt's private API, so it is only loaded into the exact Qt version
  it was built for. After a Qt update the front plugin hands every application to Qt's own Wayland
  plugin until the recorder is rebuilt; connpositor-host rebuilds it by itself (checked at start
  and hourly). The front plugin uses only Qt's plugin interface, so it loads into any Qt 6.
- **Never in the way.** Qt does not try another plugin when one fails, so the front plugin never fails
  where Qt's own would work: when it declines, it loads Qt's own Wayland plugin itself.
- **Undo.** Delete `~/.config/plasma-workspace/env/connpositor.sh` and log in again (or keep it and
  create `~/.config/connpositor/qt-plugin-disabled`).
