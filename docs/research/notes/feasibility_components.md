# Feasibility, pitfalls and reusable building blocks: app-aware semantic remote desktop (KDE Plasma 6 Wayland host, Kotlin Android tablet client)

Research date: 2026-12-07 (Plasma 6.8 era). Every finding below is followed by its source. Items with no source were moved to Gaps or marked as inferences.

## 1. KWin / Wayland host APIs: window enumeration, per-window capture, input injection

### Takeaway
Window enumeration and control are practical through a KWin script. In Plasma 6 the script gets `workspace.stackingOrder`, per-window `resourceClass`, `frameGeometry`, `opacity`, `minimized`, `internalId` (UUID), `pid`, `closeWindow()`, plus add, remove and activate signals. It can call out over D-Bus with `callDBus`, but no documented way exists for it to *register* a D-Bus service. Per-window capture works through `zkde_screencast_unstable_v1.stream_window(window_uuid)`, which gives a PipeWire stream with `SPA_META_VideoDamage` (up to 16 rects) and opt-in dmabuf. That interface is restricted to privileged clients that have a `.desktop` file, and damage tracking is reported to break when frames are dropped. For input there are three options: uinput (inputtino, which is what Sunshine uses), libei/EIS through KWin or the RemoteDesktop portal, and `org_kde_kwin_fake_input`. Reportedly the restrictions on `org_kde_kwin_fake_input` were relaxed in KWin 6.8.

### Cited Findings
**KWin scripting API (Plasma 6)**
- The official API page documents the KWin scripting API "as of KWin 6.0". Global functions include `callDBus(service, path, interface, method, args..., callback)`, which makes async D-Bus calls with the reply going to an optional callback, plus `registerShortcut(title, text, keySequence, callback)` and `print()`. — [KWin Scripting API, develop.kde.org](https://develop.kde.org/docs/plasma/kwin/api/)
- The `workspace` global (`KWin::WorkspaceWrapper`) has signals `windowAdded(Window*)`, `windowRemoved(Window*)` and `windowActivated(Window*)`, a read-only `stackingOrder` list, and methods such as `getClient()`, `windowAt()` and `raiseWindow()`. — [develop.kde.org](https://develop.kde.org/docs/plasma/kwin/api/)
- `KWin::Window` properties: `resourceClass` (signal `windowClassChanged`), `frameGeometry` (read/write QRectF, signal `frameGeometryChanged`), `opacity` (read/write, `opacityChanged`), `minimized` (read/write, `minimizedChanged`), `internalId` (QUuid, "a UUID to uniquely identify this Window"), `pid`, `caption` (`captionChanged`), `stackingOrder` (`stackingOrderChanged`), `closeable`, and the method `closeWindow()`. — [develop.kde.org](https://develop.kde.org/docs/plasma/kwin/api/)
- In Plasma 6 the method is `workspace.windowList()`. The older `clientList()` in tutorials is outdated. — [develop-kde-org issue #157](https://invent.kde.org/documentation/develop-kde-org/-/issues/157); [KDE Discuss](https://discuss.kde.org/t/is-there-a-reason-why-there-is-no-complete-kwin-api-for-c/11760)
- Bug report from KWin 6.0.3: `workspace` and `registerShortcut` were undefined in the interactive console. This may be specific to the console. — [KDE bug 485718](https://bugs.kde.org/show_bug.cgi?id=485718)
- KWin's own D-Bus interface has `queryWindowInfo` (interactive: the user clicks a window) and `getWindowInfo(uuid)`, which was added for the window-rules dialog. Neither is a "list all windows" call. — [KWin dbusinterface.h (LXR)](https://lxr.kde.org/source/plasma/kwin/src/dbusinterface.h); [Phabricator D17433](https://phabricator.kde.org/D17433)
- kdotool (an xdotool clone for Plasma 6) works by generating a temporary KWin script and running it inside KWin, because "KWin Scripting API … can do more things that are not possible with the KWin DBus API". — [kdotool GitHub](https://github.com/jinliu/kdotool); [KDE Discuss](https://discuss.kde.org/t/why-utilise-kdotool-versus-qdbus/42937)
- Regression report: `kdotool windowmove` silently did nothing on Plasma 6.6. An upstream fix exists. — [KDE Discuss](https://discuss.kde.org/t/kdotool-windowmove-not-working-in-plasma-6-6-fedora-43/44465)

**Per-window capture: `zkde_screencast_unstable_v1`**
- The protocol is at version 6. Its requests are `stream_output(output, pointer)`, `stream_window(window_uuid: string, pointer)`, `stream_virtual_output` (v2), `stream_region(x,y,w,h,scale,pointer)` (v3), and `stream_virtual_output_with_description` (v4). Pointer modes are hidden=1, embedded=2 and metadata=4 ("Send metadata about where the cursor is through PipeWire"). The stream events are `created(node)` (deprecated in v6), `serial(hi,lo)` (v6, the PipeWire object serial, "preferred over the node id which is prone to id reuse"), `failed(error)` and `closed`. The protocol text warns that "Regular clients must not use this protocol." — [wayland.app: KDE screencast](https://wayland.app/protocols/kde-zkde-screencast-unstable-v1)
- KWin only offers this interface to applications that have a matching `.desktop` entry. — [kwin-screen-capture (Codeberg)](https://codeberg.org/marvin1099/kwin-screen-capture)
- Sunshine has a KWin grabber that "bypasses xdg-desktop-portal entirely". The path is KWin → `zkde_screencast` → PipeWire node → Sunshine. — [Sunshine kwingrab.cpp docs](https://docs.lizardbyte.dev/projects/sunshine/latest/kwingrab_8cpp.html)
- KWin's screencast stream advertises `SPA_META_VideoDamage` alongside cursor and header metadata, with a damage region count of 16. — [KWin screencaststream.cpp (LXR)](https://lxr.kde.org/source/plasma/kwin/src/plugins/screencast/screencaststream.cpp)
- Pitfall: with damage tracking enabled, damage events can go missing after dropped frames, which leaves a corrupted image. The discontinuity flag is apparently never set on KDE or GNOME. — [KDE bug 510561](https://bugs.kde.org/show_bug.cgi?id=510561)
- KWin uses dmabuf only when the client explicitly asks for the DmaBuf data type during negotiation. — [KWin MR 942](https://invent.kde.org/plasma/kwin/-/merge_requests/942)
- PipeWire explicit-sync support (syncobj timeline points) was added to KWin screencasting. — [KWin MR 6204](https://invent.kde.org/plasma/kwin/-/merge_requests/6204)
- Related bugs: virtual-monitor screencast could only be negotiated at 1920x1080 ([KDE bug 512620](https://bugs.kde.org/show_bug.cgi?id=512620)); corrupted screenshare on multi-GPU systems ([KDE bug 495788](https://bugs.kde.org/show_bug.cgi?id=495788)); OBS NVENC encoding error with an NVIDIA GTX 1060 under Wayland/PipeWire ([KDE bug 488560](https://bugs.kde.org/show_bug.cgi?id=488560)).
- Design history: KWin creates the PipeWire feeds, and xdg-desktop-portal-kde only orchestrates permission and delivery. — [Phabricator D28882](https://phabricator.kde.org/D28882); [KDE task T12863](https://phabricator.kde.org/T12863)
- Open feature request (filed against 6.4.80) to screencast multiple windows even from apps that don't support it themselves. — [KDE bug 506024](https://bugs.kde.org/show_bug.cgi?id=506024)

**xdg-desktop-portal ScreenCast (the portable alternative)**
- Portal interface v6. Source types are MONITOR=1, WINDOW=2 and VIRTUAL=4. `multiple=true` lets `Start()` return more than one stream. `persist_mode` 0/1/2 and single-use `restore_token` arrived in v4. Each stream carries the properties `id`, `position`, `size` (in compositor coordinates, which may differ from pixel size), `source_type`, `mapping_id` (v5, links a stream to a libei absolute region) and `pipewire-serial` (v6). Cursor modes are Hidden, Embedded and Metadata. `OpenPipeWireRemote()` returns an fd. The spec page itself says nothing about damage or dmabuf. Persistent remote-desktop sessions must use the RemoteDesktop interface. — [ScreenCast portal docs](https://flatpak.github.io/xdg-desktop-portal/docs/doc-org.freedesktop.portal.ScreenCast.html)
- WebRTC's Linux capturer reads damage regions from buffer metadata, with the same 16-region limit. — [WebRTC shared_screencast_stream.cc](https://webrtc.googlesource.com/src/+/47fddff466/modules/desktop_capture/linux/wayland/shared_screencast_stream.cc)

**Input injection**
- inputtino is a virtual input library built on uinput, evdev and uhid. Wolf, Sunshine and Moonshine use it. — [inputtino (GitHub fork)](https://github.com/zalo/inputtino)
- Sunshine's uinput devices were not picked up inside a headless Wayland container. A pending Sunshine PR adds a wlroots `zwlr_virtual_pointer_v1` backend because uinput misbehaves with nested compositors. — [LinuxContainers forum](https://discuss.linuxcontainers.org/t/headless-wayland-container-streaming-via-sunshine-sway-libinput-not-finding-input-devices/18852); [Sunshine PR 4972 mirror](https://gh.r-mj.com/LizardByte/Sunshine/pull/4972)
- libei 1.0 was released. The compositor can distinguish emulated events, which allows access control, but Wayland clients cannot tell them from real input. — [Phoronix: libei 1.0](https://phoronix.com/news/libei-1.0-Emulated-Input)
- KWin creates a separate EIS context for each portal request, so device types are limited to what the portal approved. The portal talks to KWin over a D-Bus interface that hands out cookies. — [KWin input.cpp](https://invent.kde.org/plasma/kwin/-/blob/master/src/input.cpp)
- A KDE developer advised using the RemoteDesktop portal rather than `org_kde_kwin_fake_input` directly, and users found that fake_input was not advertised as a global. — [KWin mailing list 2021](https://mail.kde.org/pipermail/kwin/2021-February/005215.html)
- kwin-type uses `org_kde_kwin_fake_input` and `org_kde_kwin_keystate` and "works with KWin 6.8 and newer, where restrictions on fake-input were relaxed". Phoronix is the only source for this. — [Phoronix: KWin-Type](https://phoronix.com/news/KDE-KWin-Type)
- kwin-mcp drives GUI automation through KWin's EIS interface (over D-Bus) and virtual sessions. — [KDE Discuss: kwin-mcp](https://discuss.kde.org/t/kwin-mcp-mcp-server-for-gui-automation-using-kwins-eis-interface-and-virtual-sessions/44678)
- Plasma 6.1 simplified remote desktop connections. Remote-desktop permission persistence had bugs, both since resolved. — [heise: Plasma 6.1](https://heise.de/-9771475); [KDE bug 499869](https://bugs.kde.org/show_bug.cgi?id=499869); [KDE bug 490988](https://bugs.kde.org/show_bug.cgi?id=490988)

### Inferences
- Recommended architecture: a KWin JS script that pushes window state (UUID, class, geometry, stacking, opacity) to the host daemon via `callDBus` on every relevant signal, and handles commands from the daemon. The script has no documented way to *receive* D-Bus calls, so commands need another path. Options: the daemon loads or reloads small scripts per command, as kdotool does, or the script polls. A C++ KWin plugin or effect avoids this limitation but ties the build to KWin's unstable internal ABI. That last point is inference; I found no source confirming the ABI policy.
- The script's `internalId` UUID looks like the natural key for `stream_window(window_uuid)`, so enumeration and capture can share one ID. This is inferred because both use a window UUID, but the protocol page does not specify the format.
- Because `.desktop`-gated access is required, the daemon must ship a `.desktop` file declaring the KWin privileged interface, as Sunshine's KWin grabber does. The exact key name was not verified.
- Since damage can be lost on dropped frames, use damage only as an encoder hint (ROI or skip-frame) and send periodic full IDR or refresh frames, not damage-only patches.
- uinput (inputtino) is the most robust injection path on a real-seat KWin session, needs no portal prompt, and only needs `/dev/uinput` access through a udev rule. libei via the RemoteDesktop portal is the "proper" path but needs a user prompt or persistence. Absolute pointer positioning for per-window remoting maps better onto libei regions (`mapping_id`) than onto uinput.

### Gaps
- I could not confirm whether KWin per-window streams resize the PipeWire buffer when the window resizes, or how window decorations and shadows are handled.
- I could not confirm whether xdg-desktop-portal-kde has shipped `RemoteDesktop.ConnectToEIS`. Sources only show it as planned around Plasma 6.1–6.2 ([KDE Discuss](https://discuss.kde.org/t/more-easily-access-kde-connects-remote-input/11590)).
- The exact scope of the KWin 6.8 fake_input relaxation is not confirmed by a primary KDE source.
- I found no source on whether Sunshine or inputtino has a libei backend.

## 2. Terminal: tmux control mode, Konsole D-Bus and formats, Termux libraries, font rendering

### Takeaway
tmux control mode (`-CC`) is a well-specified text protocol: %begin/%end command replies, octal-escaped `%output %pane data`, `pause-after` flow control, `refresh-client -C` sizing and `-B` subscriptions. iTerm2 is its reference client. No mature JVM or Kotlin client exists, but Go and Rust parsers do and are easy to port. Konsole has D-Bus methods to read displayed text (`getAllDisplayedText` and others, MR 941) and to read or set profiles. Its colour schemes are INI files. The Termux terminal libraries derive from Apache-2.0 code, but the termux-app repo as a whole is GPLv3, so check the license of each module before reuse.

### Cited Findings
- tmux control mode: `-C` keeps the terminal in canonical mode (meant for testing). `-CC` disables canonical mode, emits a DCS on entry and `%exit` plus ST on exit, and an empty line detaches. Command replies are wrapped in `%begin`/`%end` or `%error`, each line carrying a timestamp, command number and flags. — [tmux wiki: Control Mode](https://github.com/tmux/tmux/wiki/Control-Mode)
- `%output %<pane-id> <data>`: characters below ASCII 32 and backslash are sent as 3-digit octal escapes. The data may not be valid UTF-8 and contains raw escape sequences. tmux's own copy and choose mode output is not sent. — [tmux wiki](https://github.com/tmux/tmux/wiki/Control-Mode)
- Flow control: `refresh-client -f pause-after=N` produces `%pause` and `%continue`, `%extended-output <pane> <ms-behind> : <data>` replaces `%output`, and the client resumes with `refresh-client -A '%ID:continue'`. After a pause the client may need `capture-pane` to resync. — [tmux wiki](https://github.com/tmux/tmux/wiki/Control-Mode)
- Control clients do not affect window size unless they set one with `refresh-client -C`. `refresh-client -B name:type:format` subscriptions emit `%subscription-changed` at most about once per second. Notifications include `%window-add`, `%window-close`, `%window-renamed`, `%window-pane-changed`, `%session-changed` and `%sessions-changed`. `%layout-change` was not in the fetched summary, so check it in tmux(1). Use IDs ($, @, %) rather than names. — [tmux wiki](https://github.com/tmux/tmux/wiki/Control-Mode)
- iTerm2: `tmux -CC` maps tmux windows to native windows and tabs. Windows are never larger than the smallest attached client, and all windows in a session share rows and columns, so gray areas appear. A tab cannot mix tmux and non-tmux panes. Tabs with splits may show empty areas because iTerm2's dividers aren't exactly one cell wide. — [iTerm2 tmux integration](https://iterm2.com/documentation-tmux-integration.html)
- Other control-mode clients: Go (gotmucks, a persistent `tmux -C` client), Rust (tmuxctl, with reply correlation, pane-output decoding and layout-tree parsing, pre-1.0; rmux-proto) and Zig (Ghostty's tmux.zig parser). The only JVM option found, libtmux-java, is alpha, and its control-mode support is unclear. — [gotmucks](https://pkg.go.dev/github.com/counterflow/gotmucks); [tmuxctl](https://docs.rs/crate/tmuxctl/0.1.0); [rmux-proto](https://docs.rs/rmux-proto/0.6.1/src/rmux_proto/control.rs.html); [Ghostty tmux.zig mirror](https://git.uoc.run.place/Applied-Software/ghostty/src/commit/53468541f79f200afd148825dc68cfd29356247b/src/terminal/tmux.zig); [libtmux-java](https://central.sonatype.com/artifact/io.github.libtmux/libtmux/0.1.2)
- Konsole D-Bus: MR 941 adds `Session::getAllDisplayedText`, `getAllDisplayedTextList`, `getDisplayedText` and `getDisplayedTextList`, with options to trim trailing empty lines or pick a line range. It was opened in December 2023; merge status and release version were not shown. — [Konsole MR 941](https://invent.kde.org/utilities/konsole/-/merge_requests/941); [KDE bug 238032](https://bugs.kde.org/show_bug.cgi?id=238032)
- Konsole has a `profile()` D-Bus method (the current session's profile name) and `setProfile`. `setProfile` was reported not working in one 5.27 setup. `runCommand` and `sendText` exist on `/Sessions/N`. — [Konsole commit 05f5663](https://commits.kde.org/konsole/05f5663a90106ee8ddcff024c9b30b2b8f1e0f4f); [KDE bug 480083](https://bugs.kde.org/show_bug.cgi?id=480083); [KDE blog: konsole layout automation part 2](https://blogs.kde.org/2025/04/02/konsole-layout-automation-part-2); [Konsole scripting docs](https://docs.kde.org/stable_kf6/en/konsole/konsole/scripting.html)
- Konsole `.colorscheme` files are INI-style, with sections `[Background]`, `[BackgroundIntense]`, `[Foreground]`, `[ForegroundIntense]` and `[Color0]`…`[Color7]` plus Intense (and Faint) variants, each holding an RGB triplet. `[General]` holds Description, `Opacity` (0 = fully transparent to 1 = opaque) and Wallpaper. Blur is a separate boolean in the ColorScheme class, default false. — [Konsole ColorScheme.h (LXR)](https://lxr.kde.org/source/utilities/konsole/src/colorscheme/ColorScheme.h); [ColorScheme.cpp (LXR)](https://lxr.kde.org/source/utilities/konsole/src/colorscheme/ColorScheme.cpp); [KDE Discuss explanation](https://discuss.kde.org/t/konsole-colorscheme-explanation-of-how-the-definitions-are-used/16971); [Tinct Konsole plugin docs](https://jmylchreest.github.io/tinct/docs/plugins/output/terminals/konsole)
- qmlkonsole (Plasma Mobile) carries its own copy of `ColorScheme.cpp`, so a reusable parser implementation exists. — [qmlkonsole ColorScheme.cpp (LXR)](https://lxr.kde.org/source/plasma-mobile/qmlkonsole/lib/ColorScheme.cpp)
- Termux licensing: termux-app's LICENSE.md says "Terminal Emulator for Android code is used which is released under Apache 2.0 license". The repo as a whole is GPLv3, and secondary sources tell readers to "check terminal-view and terminal-emulator libraries" separately. Third-party apps (for example Podroid) consume `com.github.termux:terminal-view:0.118.1` via JitPack. — [termux-app LICENSE.md](https://raw.githubusercontent.com/termux/termux-app/master/LICENSE.md); [DEV Community](https://dev.to/vorg/terminal-emulator-application-for-android-539h); [Podroid CREDITS](https://raw.githubusercontent.com/ExTV/Podroid/main/CREDITS.md)
- Android IME pitfalls for terminals: Gboard autocorrect and prediction corrupt terminal input. Termux's documented workaround is `enforce-char-based-input=true`. Android docs warn that soft keyboards are not guaranteed to generate KeyEvents. Newer Gboard versions mishandle batch edits and drop characters. — [termux-app issue 1539](https://github.com/termux/termux-app/issues/1539); [xterm.dart issue 176](https://www.github.com/TerminalStudio/xterm.dart/issues/176); [Android InputConnection](https://developer.android.com/reference/android/view/inputmethod/InputConnection.html); [Mozilla bug 1837931](https://bugzilla.mozilla.org/show_bug.cgi?id=1837931)

### Inferences
- For Konsole, the most reliable way to get a byte stream is to run the shell inside tmux (or a thin PTY tee wrapper) via the Konsole profile command, and attach the daemon as a tmux `-CC` client. `getAllDisplayedText` is only good for plain-text snapshots: no attributes or colours, and polling-based.
- Snapshot on (re)attach: use `capture-pane -p -e -J -S -<n>` (with escapes) to seed the Android TerminalEmulator, then stream `%output`. The flags are from general tmux knowledge, not from a cited page. Another option is a headless libvterm or other emulator on the host to produce exact state.
- iTerm2's size constraint applies directly here: if a tablet with a different cell grid attaches, tmux resizes for every client. Use `refresh-client -C` per client and consider `window-size latest`/`manual` (unverified option names).
- Converting Konsole `.colorscheme` + `.profile` (font family and size) to Termux `TerminalEmulator` colours is straightforward: 16 ANSI colours, fg/bg, intense variants, and `Opacity` mapped to window alpha.
- Licensing: if the terminal-view and terminal-emulator modules are pure Apache-2.0, reuse in a closed or permissive app is fine. If Termux's later changes are GPLv3, the client app must be GPLv3. Verify the per-file headers before deciding.

### Gaps
- The per-module LICENSE of `terminal-emulator` and `terminal-view` in the current termux-app master was not confirmed.
- Whether Konsole MR 941 merged and which release ships it is unconfirmed. Check `qdbus $KONSOLE_DBUS_SERVICE $KONSOLE_DBUS_SESSION` on the host.
- No source was found comparing FreeType (Konsole/Qt) and Android Skia glyph rendering: hinting, subpixel AA and line-height differences. Expect that pixel-identical output is not achievable. That is an inference, not sourced.
- No source on libvterm or headless-terminal libraries was gathered in this pass.
- The format of Konsole `.profile` files (font, colorscheme reference, command) was not sourced.

## 3. Dolphin / KDE file data: D-Bus, AT-SPI, thumbnails, Breeze icons

### Takeaway
Dolphin exposes little over D-Bus. AT-SPI can expose its item views, but it has had serious performance problems with Orca, reportedly fixed by the 25.04 accessibility rework. The more robust approach is for the daemon to list folders itself with KIO or plain filesystem calls, reuse the freedesktop thumbnail cache (MD5 of URI, size-class directories, spec 0.9.0), and ship Breeze icons (LGPL-3, attribution requested) converted to Android vectors. Mapping "what folder is this Dolphin window showing" remains the hard part.

### Cited Findings
- Qt's AT-SPI bridge exposes applications when the `IsEnabled` and `ScreenReaderEnabled` D-Bus properties are true, or when `QT_LINUX_ACCESSIBILITY_ALWAYS_ON` is set. — [Qt6 atspiadaptor.cpp (codebrowser)](https://codebrowser.dev/qt6/qtbase/src/gui/accessible/linux/atspiadaptor.cpp.html); [Qt accessibility docs](https://doc.qt.io/qt-6.2/accessible.html)
- Dolphin with Orca lagged badly during arrow-key navigation ("atspi_error: The process appears to be hung"). A developer reworked Dolphin's accessibility for 25.04, and together with Orca 48 performance changes, navigation became "instant" in testing. — [KDE bug 482161](https://bugs.kde.org/show_bug.cgi?id=482161); [kfm-devel post](https://mail.kde.org/pipermail/kfm-devel/2024-March/049402.html)
- Other Qt AT-SPI bugs: QTableView with accessibility causes UI freezes (a regression from 5.15 to 6.2), wrong focus events, and a QDockWidget with the wrong role and position, first seen in Dolphin. — [QTBUG-100997](https://bugreports-test.qt.io/browse/QTBUG-100997); [QTBUG-118800](https://bugreports.qt.io/browse/QTBUG-118800); [QTBUG-138206](https://bugreports.qt.io/browse/QTBUG-138206)
- The freedesktop Thumbnail Managing Standard is at 0.9.0 (December 2020), which added the x-large and xx-large sizes. Filenames are MD5 hashes (since 0.4). Thumbnails sit directly in size directories. A failures directory exists (since 0.2), as do read-only shared repositories (since 0.7.0) and an optional `Thumb::Mimetype` (since 0.5). — [Thumbnail spec](http://specifications.freedesktop.org/thumbnail/latest/)
- Breeze icons may be "freely shared, modified and copied under the GNU LGPL version 3", and KDE asks for the attribution "Breeze icons copyright KDE and licenced under the GNU LGPL version 3 or later". — [develop.kde.org: Breeze Icons](https://develop.kde.org/frameworks/breeze-icons/)
- SVG to Android VectorDrawable conversion is available through Vector Asset Studio and CLI tools (Svg2Vector, svg-to-compose). — [Vector Asset Studio](https://developer.android.com/studio/write/vector-asset-studio); [Svg2Vector](https://github.com/J-Swift/Svg2Vector); [svg-to-compose](https://github.com/rafaeltonholo/svg-to-compose/blob/main/README.md)

### Inferences
- The current Dolphin URL can likely be recovered via the window caption (Dolphin shows the folder name or path in its title, reachable from KWin `caption`) or via AT-SPI (location bar text). Both are heuristic. Neither was verified in a source.
- Thumbnails: compute MD5 of the `file://` URI and look up `~/.cache/thumbnails/{normal,large,x-large,xx-large}/<md5>.png`. On a miss, trigger KIO thumbnail generation (the KDE ThumbnailJob API, not sourced here) or let Dolphin populate it. Breeze SVGs contain CSS colour classes (`ColorScheme-Text`), which VectorDrawable does not support, so a recolour pass is needed. That last point is general knowledge, not sourced.

### Gaps
- No primary source confirmed exactly which Dolphin D-Bus methods exist in 25.x/26.x (for example `org.freedesktop.FileManager1` ShowFolders/ShowItems, and the absence of a "get current URL" method).
- No measurements of AT-SPI tree traversal cost for large folders were found.
- Exact thumbnail size pixel values (128/256/512/1024) and required PNG keys (`Thumb::URI`, `Thumb::MTime`) were not in the fetched text, only the index.

## 4. Chromium: CDP screencast, DOM streaming, Wayland per-window capture

### Takeaway
CDP `Page.startScreencast` is experimental and sends JPEG or PNG frames with ack-based flow control. It suits low-rate previews, not 60 fps. Since Chrome 136, remote debugging no longer works against the default profile directory, which blocks attaching CDP to the user's normal Chrome. Per-window KWin video is therefore the realistic default for Chrome, with CDP only for a separate debug profile.

### Cited Findings
- `Page.startScreencast` (experimental) takes `format` (jpeg or png), `quality` (0–100), `maxWidth`, `maxHeight`, `everyNthFrame` and `maxFramesInFlight` (default 3, the number of frames sent before an ack is required). `Page.screencastFrame` delivers base64 `data`, `metadata` (offsetTop, pageScaleFactor, deviceWidth/Height, scrollOffsetX/Y, timestamp) and `sessionId`. The client must answer with `Page.screencastFrameAck(sessionId)`. — [devtools-protocol Page.pdl](https://raw.githubusercontent.com/ChromeDevTools/devtools-protocol/master/pdl/domains/Page.pdl)
- From Chrome 136, `--remote-debugging-port` and `--remote-debugging-pipe` are not honoured against the default data directory and require a non-default `--user-data-dir`, to block cookie theft. Chrome for Testing keeps the old behaviour. — [Chrome blog: remote debugging changes](https://developer.chrome.com/blog/remote-debugging-port)
- PuppeteerSharp and similar tools broke after 136. Using an empty `--user-data-dir` fixed it. — [chromium-dev thread](https://groups.google.com/a/chromium.org/g/chromium-dev/c/Hk-7w9j0j3I)

### Inferences
- Since CDP cannot attach to the user's real profile, "semantic Chrome" would mean running a second Chrome profile, losing logins, cookies and extensions, or writing an extension that streams DOM or tab state through native messaging. The extension route is not sourced.
- DOM mutation streaming (rrweb-style) has fidelity limits: canvas, WebGL, video, cross-origin iframes, closed shadow roots and fonts. Treat it as research-grade. This comes from general knowledge, with no source gathered.

### Gaps
- I did not verify whether Chrome running native Wayland (Ozone) vs XWayland changes how KWin per-window capture behaves, or whether there are popup and menu sub-surface issues.
- No source gathered on `DOMSnapshot.captureSnapshot` performance or on rrweb fidelity.

## 5. VS Code: serve-web vs code-server vs tunnels, state sharing, licensing

### Takeaway
All three options give a browser UI that a WebView can embed. None of them mirrors the desktop VS Code instance's open editors or state. The Microsoft VS Code Server license limits use to one user, forbids hosting as a service, and requires a VS Code license. code-server (Coder) uses Open VSX because Microsoft's marketplace terms bar non-Microsoft builds. For a single-user personal setup, `code serve-web` or `code tunnel` is fine.

### Cited Findings
- The VS Code Server is single-user, and "hosting it as a service isn't allowed under the VS Code Server license". `code tunnel` connects without SSH. Settings Sync secrets are stored on the server, in memory if no keyring is available. — [VS Code Server docs](https://code.visualstudio.com/docs/remote/vscode-server)
- The VS Code Server license: "may not be used without a license for Microsoft Visual Studio Code", and its use is tied to developing and testing applications. — [VS Code Server license](https://code.visualstudio.com/license/server)
- code-server defaults to Open VSX, because Microsoft prohibits non-Microsoft VS Code builds from using its marketplace. — [code-server FAQ](https://coder.com/docs/code-server/latest/FAQ)
- Tunnels let vscode.dev "bring your own compute". — [VS Code for the Web](https://code.visualstudio.com/docs/remote/vscode-web)

### Inferences
- With a separate server instance, the tablet's VS Code view is a second session. It shares files on disk and can share settings through Settings Sync, but not open tabs, undo history, the debugger or terminal state with the desktop window. The "no shared state" view is inferred from the separate-instance architecture, and no source states it explicitly.
- The KWin window for desktop VS Code could still be shown as per-window video as a fallback "mirror" mode.

### Gaps
- No primary doc fetched for `code serve-web` flags (`--host`, `--port`, `--connection-token`, `--without-connection-token`).
- Third-party claims about commercial restrictions on serve-web ([dev.to](https://dev.to/newbe36524/vscode-vs-code-server-choosing-browser-based-code-editing-solutions-1bdm)) are unverified.

## 6. Android client: MediaCodec low latency, multi-decoder limits, surfaces, WebView

### Takeaway
Use `KEY_LOW_LATENCY` (Android 11+) plus vendor keys in fallback order, as Moonlight does. On MediaTek the key is `vdec-lowlatency`. On Exynos it is `vendor.rtc-ext-dec-low-latency.enable`. On Qualcomm it is `vendor.qti-ext-dec-low-latency.enable` plus picture-order. The number of concurrent decoders is device-specific. `getMaxSupportedInstances()` is only a hint taken from `media_codecs.xml`, and some devices report 1. Probe at runtime and design for a single composite stream as a fallback.

### Cited Findings
- Android 11 added low-latency decoding: the decoder returns frames as soon as possible and stays awake. Vendors implement it via Codec2 or OMX parameters. — [AOSP: low-latency media](https://source.android.com/docs/core/media/low-latency-media)
- Moonlight's `setDecoderLowLatencyOptions()` tries options in increasing risk order and keeps the first format that `configure()` accepts:
  - `low-latency=1` (all decoders)
  - `vdec-lowlatency=1` (MediaTek and Amlogic; skipped on old Xiaomi)
  - `KEY_OPERATING_RATE=Short.MAX_VALUE` (Qualcomm only, not Adreno 620) or `KEY_PRIORITY=0` (others)
  - `vendor.qti-ext-dec-picture-order.enable` and `vendor.qti-ext-dec-low-latency.enable` (Qualcomm)
  - `vendor.hisi-ext-low-latency-video-dec.*` (Kirin)
  - `vendor.rtc-ext-dec-low-latency.enable` (`omx.exynos` / `c2.exynos`)
  - `vendor.low-latency.enable` (Amlogic)

  — [Moonlight MediaCodecHelper.java](https://raw.githubusercontent.com/moonlight-stream/moonlight-android/master/app/src/main/java/com/limelight/binding/video/MediaCodecHelper.java)
- Moonlight pitfalls: the operating rate caused crashes on some Xiaomi and Redmi devices and is disabled on non-Qualcomm hardware. `omx.mtk` is blacklisted for adaptive playback because of 1080p HEVC crashes. Exynos 4 can't direct-submit. Exynos is "the only HEVC decoder that works reliably" in its whitelist. — [Moonlight MediaCodecHelper.java](https://raw.githubusercontent.com/moonlight-stream/moonlight-android/master/app/src/main/java/com/limelight/binding/video/MediaCodecHelper.java)
- `CodecCapabilities.getMaxSupportedInstances()` returns the maximum number of concurrent instances, populated from the vendor's `/etc/media_codecs.xml` (CTS enforces that it is published). It is a hint, not a guarantee. One developer saw 1 on a set-top box and 6–32 on other devices. A probe that creates decoders until failure is a common approach. — [AOSP: OEM dependencies for media resource manager](https://source.android.com/docs/core/media/oem); [CSDN post](https://blog.csdn.net/epubcn/article/details/87932050); [gist: probing instances](https://Gist.github.com/wangchauyan/8c8fe2697d9131fd683e3fe9aa59dd4b)

### Inferences
- Galaxy Tab S6 Lite uses an Exynos 9611 and Lenovo Idea Tab uses a Dimensity SoC. These SoC identifications come from general knowledge, not a source. Expect `c2.exynos.*` and `c2.mtk.*` decoders, so apply the Exynos and MediaTek keys respectively.
- Several concurrent HEVC or H.264 decoders may hit the resource manager's limits, and on low-end tablets the decoders also compete for memory bandwidth. A hybrid design reduces decoder count: one decoder per visible video window, capped at N with N probed at startup, and a host-side compositor fallback that packs several windows into one stream.
- SurfaceView (direct HWC overlay) has lower latency and power than TextureView. In Compose, use `AndroidExternalSurface`/`AndroidView(SurfaceView)`. Not sourced: the Android performance doc URL returned 404.

### Gaps
- No device-specific `media_codecs.xml` values for Exynos 9611 or Dimensity tablets were found.
- No source on WebView-in-Compose input or IME issues for embedding code-server.
- The Android SurfaceView vs TextureView doc could not be fetched (404).

## 7. Transport: QUIC / WebRTC options for a Kotlin client and Linux daemon

### Takeaway
Good options: libdatachannel (C++17, with Android support and a native wrapper), Rust sans-IO WebRTC (str0m, webrtc-rs `rtc`), and Cloudflare quiche for raw QUIC (Android builds through cargo-ndk). msquic on Android is unproven according to the sources found. For a LAN or Tailscale tablet use case, a single QUIC connection with unreliable datagrams for video and reliable streams for semantic and terminal data is simplest. WebRTC adds NAT traversal plus congestion control and jitter handling for video.

### Cited Findings
- libdatachannel is a C++17 library for WebRTC data channels, media transport and WebSockets, with C bindings. It supports Linux, Android, FreeBSD, macOS, iOS and Windows, and lists an Android/iOS/macOS wrapper called datachannel-native, plus Rust and Node bindings. — [libdatachannel README](https://github.com/achingbrain/libdatachannel/blob/master/README.md)
- quiche (Cloudflare) is a QUIC and HTTP/3 implementation in Rust with a low-level API where the app supplies I/O. Android builds use cargo-ndk (NDK 19+, 21 recommended) and BoringSSL. Android's own DNS resolver uses quiche for DoH3. — [quiche build.rs](https://docs.rs/crate/quiche/latest/source/src/build.rs); [AOSP quiche](https://android.googlesource.com/platform/external/rust/crates/quiche/)
- str0m is a sans-I/O WebRTC implementation (no internal threads or I/O), MIT/Apache-2.0. Peer-to-peer use has had less testing. — [str0m docs](https://docs.rs/crate/str0m/0.23.1)
- webrtc-rs `rtc` is a pure-Rust sans-I/O WebRTC implementation with DataChannel support (`rtc-datachannel`) and Pion-ported examples. — [rtc README](https://docs.rs/crate/rtc/0.20.0/source/README.md)
- Swift wrappers for msquic failed to build for Android in Swift Package Index logs, which is weak evidence about msquic itself. — [SPI build log](https://swiftpackageindex.com/builds/768974AF-79AB-4A5B-8653-AEA94402D014)

### Inferences
- One Rust core (quiche, or str0m for WebRTC) compiled for both the Linux daemon and Android (via JNI/UniFFI) avoids having two protocol stacks. Android's built-in Cronet/HttpEngine provides HTTP/3, not raw QUIC datagrams. That is general knowledge and should be verified.
- Separate reliable channels per semantic stream (terminal bytes, window metadata, file listings) avoid head-of-line blocking behind video.

### Gaps
- No direct comparison or benchmark of these stacks on Android was found.
- I did not check Kotlin-native QUIC options (for example kwik is Java) or the Android `HttpEngine` QUIC capabilities.

## 8. Pitfalls from similar projects (Xpra, Projector, Broadway, NX, iTerm2 tmux)

### Takeaway
Prior "semantic" remoting systems hit the same walls. Projector (Swing draw-command streaming) was suspended as a standalone product and folded into Gateway. Broadway is "an experiment" that is not actively developed. Xpra warns that clipboard sync under Wayland is limited and fragile. iTerm2's tmux integration is bounded by tmux's single-size-per-session model. The recurring problems are size and scale negotiation, clipboard, IME and focus.

### Cited Findings
- JetBrains Projector worked by intercepting Swing/AWT drawing commands, serializing them over WebSocket, and replaying them in the client. Standalone development was suspended, its use is no longer recommended, and it lives on only inside JetBrains Gateway. The client repo appears archived (last push January 2024 according to a third-party index). — [projector-client README](https://github.com/JetBrains/projector-client); [lp.jetbrains.com/projector](https://lp.jetbrains.com/projector/); [InfoQ](https://www.infoq.com/news/2021/04/jetbrains-projector-java-swing); [awesome.ecosyste.ms](https://awesome.ecosyste.ms/projects/github.com%2FJetBrains%2Fprojector-client)
- GTK Broadway renders GTK 4 apps to a browser over HTML5 and WebSockets via `gtk4-broadwayd`. It is described as "an experiment" and "not the most actively developed backend" that may lag behind newer GTK features. — [GTK4 Broadway docs](https://docs.gtk.org/gtk4/broadway.html)
- Xpra clipboard: Wayland heavily limits clipboard access, and running Xpra's clipboard sync alongside other sync tools (synergy, VM tools) causes conflicts. — [Xpra Clipboard.md (fork)](https://github.com/DiGuoZhiMeng/xpra-1/blob/master/docs/Features/Clipboard.md)
- Xpra HiDPI: a Java app's scaling under Xpra changed when the app started honouring GNOME's Wayland scale factor (ticket #2438, fixed). — [xpra trac #2438](https://www.xpra.org/trac/ticket/2438)
- XWayland apps look blurry on HiDPI and fractional scaling, and X11 windows are not restacked on emulated mouse clicks. — [OpenJDK Wakefield wiki](https://wiki.openjdk.org/x/bwClBQ); [xserver issue 1318](https://gitlab.freedesktop.org/xorg/xserver/-/issues/1318)
- iTerm2/tmux: all windows share one size per session, tmux's minimum-size behaviour leaves gray areas, and divider widths don't map to cells. — [iTerm2 tmux integration](https://iterm2.com/documentation-tmux-integration.html)
- Android soft-keyboard input is not KeyEvent-based, and autocorrect corrupts terminal input. — [Android InputConnection](https://developer.android.com/reference/android/view/inputmethod/InputConnection.html); [termux-app issue 1539](https://github.com/termux/termux-app/issues/1539)
- The portal ScreenCast `size` is in compositor (logical) coordinates and "may differ from the stream's pixel size", which is a HiDPI mapping pitfall. — [ScreenCast portal docs](https://flatpak.github.io/xdg-desktop-portal/docs/doc-org.freedesktop.portal.ScreenCast.html)

### Inferences
- Window sync: KWin `frameGeometry` is in logical coordinates while captured buffers are in physical pixels. Keep both, and send the scale with every geometry update.
- Input focus: when the tablet interacts with one remoted window, the daemon must activate it in KWin (`workspace.activeWindow = w`, not sourced here) before injecting keyboard events. Otherwise keys go to whatever has host focus. Pointer events via uinput are relative and screen-global, so absolute per-window positioning needs a translation from window-local to global coordinates, plus a check that the window is not occluded (stacking order) on the host.
- Clipboard on Wayland: a background daemon cannot read the clipboard without focus, so use KDE Klipper's D-Bus or a data-control protocol. Not sourced; verify.
- Semantic renderers (terminal, file list) avoid video's HiDPI blur but add fidelity drift: font metrics, transparency and blur, and theme. That drift is what Projector and Broadway struggled to maintain long-term.

### Gaps
- No Xpra-specific source on seamless-mode window sync or focus under Wayland, or on Xpra's Android client.
- No NX (NoMachine/X2Go) pitfall documentation was gathered.
- No Klipper or `ext-data-control` clipboard source was gathered.
