# Feasibility tests (2026-12-08)

Host: OMEN 16 (RTX 4070 Laptop, driver 620.73.04), Plasma 6.8.3 / KWin 6.8.3 Wayland, PipeWire 1.6.11,
FFmpeg (libavcodec 63), tmux 3.8. All tests were run against throwaway Konsole windows.

## 1. KWin window id ↔ per-window capture — PASS

- `workspace.stackingOrder[i].internalId.toString()` (KWin script) returns `{uuid}`.
- `zkde_screencast_unstable_v1.stream_window(uuid)` accepts it **with or without braces**.
- KWin advertises protocol **version 6**: the stream sends the `serial` event (PipeWire object serial);
  connecting with `target.object=<serial>` works.
- KWin only offers the interface to executables that have a `.desktop` file with
  `X-KDE-Wayland-Interfaces=zkde_screencast_unstable_v1` and a matching `Exec=` path
  (`native/wincast/install-desktop.sh` does this; `kbuildsycoca6` afterwards).
- Negotiated format without modifiers: **SHM (memfd), BGRx**, `maxFramerate` honoured (60/1).

## 2. Resize / minimize during a stream — PASS

- Resizing (`frameGeometry = {...}` from a KWin script) makes the stream go
  `paused → new format → streaming` with the new size. Odd sizes (1201×777) are delivered as-is;
  wincast encodes `w & ~1 × h & ~1`.
- Minimized windows **keep streaming** (frames continue while minimized).
- Frames are delivered only when the window repaints (a `top -d 0.5` window gave ~3 fps; a static
  window gives ~0 fps), so idle windows cost nothing.

## 3. Damage metadata — usable only as "something changed"

- `SPA_META_VideoDamage` is present but **always the full window** (`[0,0,w,h]`), even when only one
  terminal line changes. Region-level damage cannot be used to skip work; rely on the video
  encoder (static areas are nearly free in H.264/HEVC/AV1 P-frames).

## 4. Title bar

- The window stream is the **frame** geometry: it includes KWin's server-side decoration
  (28 px Breeze title bar here). `clientGeometry - frameGeometry` gives the margins;
  wincast takes `--crop t,l,r,b` / `crop t l r b` on stdin. Verified visually: the cropped frame starts
  at Konsole's menu bar.

## 5. Encode path (wincast → NVENC) — PASS

| codec | output | encode time/frame | bitrate (mostly static clock window) |
|---|---|---|---|
| h264_nvenc | 1600×972 yuv420p | ~4.1 ms | ~485 kbps |
| hevc_nvenc | 1600×972 yuv420p | ~3.6 ms | ~52 kbps |
| av1_nvenc  | 1600×972 yuv420p | ~3.8 ms | ~66 kbps |

Encode time includes the CPU → GPU upload of the SHM frame. GStreamer's `nvcodec` plugin on this
system only registers JPEG encoders (no `nvh264enc`), so wincast uses libavcodec directly.

## 6. Terminal channel (tmux control mode) — PASS

- `tmux -C attach` delivers `%output %<pane> <octal-escaped bytes>`; UTF-8 (çğ) and SGR colours
  arrive intact.
- `capture-pane -p -e -S -N` returns the current screen with SGR escapes (initial snapshot).
- `refresh-client -C 120,40` resizes the control client (→ `%layout-change`). tmux uses one size per
  window, so the tablet size and the Konsole size cannot differ for the same tmux window.
- `send-keys -l` / `send-keys Enter` inject input.
- Konsole's own D-Bus (`/Sessions/N`) does expose `getAllDisplayedText`, `sendText`, `processId`,
  `profile` — plain text only (no colours), useful as a fallback for non-tmux Konsole sessions.

## 7. Input injection — PASS

- `/dev/uinput` is `root:input 660` and the user is in `input` → a uinput helper works without sudo.
- Absolute pointer: `move 1235 568` → KWin cursor at exactly (1235, 568) on the 2560×1440 logical
  workspace (KWin maps an ABS_X/ABS_Y pointer device to the whole workspace).
- Touchscreen: KWin lists "Connpositor touchscreen" with `touch=true`; `libinput debug-events` shows proper
  10-slot multi-touch (two-finger down/move/up). Keyboard device has `keyboard=true`.
- Click through the protocol (`connpositor-probe --click=…`): the host activates/raises the target window,
  waits for KWin to confirm it is active, then clicks. Input is **dropped** if the window does not become
  active within 500 ms, so it can never land in another window (or a lock screen).

## 8. Decoder count (phone) — PASS

The app's **Test decoders** button (or `--ez probe true` via adb) reports
`MediaCodecInfo.CodecCapabilities.getMaxSupportedInstances()` and then actually opens N concurrent
1080p low-latency decoders per codec (up to 12) until one fails; the result becomes the live-video window limit.

POCO X3 NFC (M2007J20CG, Snapdragon 732G / SM7150, Android 17), 2026-12-08:

| codec | decoder | hardware | `FEATURE_LowLatency` | advertised instances | opened at 1080p |
|---|---|---|---|---|---|
| H.264 | `c2.qti.avc.decoder` | yes | no | 16 | 12 (probe cap) |
| HEVC | `c2.qti.hevc.decoder` | yes | no | 16 | 12 (probe cap) |
| AV1 | `c2.android.av1-dav1d.decoder` | **no** (software) | yes | 32 | 12 (probe cap) |

- Opening decoders is not the limit (12 concurrent 1080p decoders open fine); decode throughput is,
  which is why only *visible* windows stream (see 11).
- Qualcomm decoders do not advertise `FEATURE_LowLatency`; the client sets the vendor keys
  (`vendor.qti-ext-dec-low-latency.enable`, `…-picture-order.enable`), as Moonlight does.
- AV1 is software-only here, so the client now offers the host only codecs with a hardware decoder
  (plus H.264 always), and the decoder limit ignores software-only codecs.

The Android emulator could not be used: a running VirtualBox VM (`VBoxHeadless`, vboxdrv) blocks KVM
(`KVM: entry failed, hardware error 0x0`). An AVD `connpositor_tablet` (Pixel Tablet, 2560×1600, API 34)
is ready for when VirtualBox is not running.

## 9. Terminal fidelity on the client — PASS

JVM integration tests (`client-android/src/test/.../TerminalPipelineIT.kt`) drive Termux's real
`TerminalEmulator` from the host's TermAttached/TermOutput messages and compare it row by row with
`tmux capture-pane`: plain shell output with SGR colours, Turkish and CJK (double-width) characters,
long-line wrapping, and a full-screen app (`less`) entering and leaving the alternate screen all match.

Found and fixed on the way: zsh inside tmux sets the window title with the screen-style
`ESC k <title> ESC \`, which Termux's emulator does not parse and printed as text, shifting the screen.
`TermStreamFilter` strips `ESC k … ST` and APC strings before the emulator sees them.

## 10. Client UI rendering — PASS (no device)

`ScreenshotIT` renders the real Compose workspace, terminal view and file browser with Robolectric's
native graphics, connected to the live host, and writes PNGs to `client-android/build/outputs/roborazzi/`:
mirrored Konsole terminal (host font file, palette, opacity), a tablet-only terminal, the Dolphin view with
Breeze SVG icons, and the overall workspace (host stacking, translucent terminal over the window behind it).
Video windows are black there (no MediaCodec on the JVM).

## 11. Host encoder capacity — limited by GPU memory, not NVENC sessions

14 concurrent `hevc_nvenc` encoders (one process each, like wincast): **7 opened, 7 failed** with
`CUDA_ERROR_OUT_OF_MEMORY` in `cuCtxCreate`. LM Studio's `llama-server` held 6.2 GB of the 8 GB, and every
encoder process needs its own CUDA context (~200 MB). With 16 windows over 5 virtual desktops the first
client would have asked for 12 streams. Changes:

- The host only shows clients the windows on the **current virtual desktop and activity** (3 of 16 here)
  and follows desktop switches; input and window commands for other desktops' windows are dropped (they
  would switch the laptop's desktop).
- The client only streams windows that are **actually visible**: covered by opaque windows above them =
  no stream (with maximized windows, 1 of 3).
- **wincast falls back to software H.264 (libx264)** when NVENC cannot open and reports the codec it really
  uses; the host announces it per window, and the client picks the decoder from that. Tested by hiding the
  GPU (`CUDA_VISIBLE_DEVICES=-1`): H.264 High, BT.709 limited range, 35/35 frames decoded without errors.
  A failed open is retried after 2 s, not on every captured frame.
- Possible next step: one encoder process for all windows, sharing one CUDA context.

Also found: wincast's PipeWire teardown stalled once (stream stopped while still connecting; rare, not
reproducible under gdb in 6 tries). It now terminates itself 3 s after shutdown starts; the host already
force-killed it after 2 s.

## 12. First phone session — black windows, found and fixed

POCO X3 NFC over a shared Wi-Fi network: the workspace, native terminals and some video windows worked, but most video
windows (Chrome in particular) stayed at "Waiting for video…" although the host was streaming them
(a host-side capture of the same Chrome window decoded fine). The phone's log showed why:

```
QC2V4l2Driver: [hevcD_440] failed to streamon for port:OUT
QC2Comp: [hevcD_440][RUNNING] Codec refused to reconfigure !
MediaCodec: Codec reported err 0x80000000/UNKNOWN_ERROR
```

- The client configured decoders with `KEY_PRIORITY = 0` (realtime) **and** `KEY_OPERATING_RATE =
  Short.MAX_VALUE`. Qualcomm's driver admits realtime sessions only while their summed load fits the
  video hardware, so the second or third 1440p window failed as soon as its first frame arrived
  (Moonlight's source warns about exactly this combination). Decoders are now best-effort priority with
  the operating-rate boost on Qualcomm only. Opening decoders (test 8) never exercised this: the check
  happens when the first frame is decoded.
- After an error the view released its decoder and never made a new one. It now retries with a growing
  delay (the second attempt without the low-latency keys) and asks for a keyframe.
- A keyframe request did nothing for a window that was not repainting (KWin sends frames only on
  damage), so a static page could never start. wincast now keeps the latest captured buffer and, if no
  new frame carries the requested keyframe within 40 ms, encodes the held frame again; after the last
  frame of a burst it also sends two refinement frames (100 ms apart), because the low-latency rate
  control gives a single frame too few bits to be sharp. Static Dolphin window: keyframe on each
  request, 13 KB keyframe + 3 KB + 2.5 KB refinements; bitstream decodes cleanly.
- KWin's desktop-switch popup (no app id, no title) was treated as a window: every desktop switch
  started a one-second stream and a decoder on the phone. Such windows are no longer tracked.
- With realtime priority gone, the next limit is decoder memory: three 1440p HEVC decoders ran, the
  fourth (a 416×377 dialog) failed to start with `NO_MEMORY` ("failed to set format on port:IN"). The
  12 from test 8 only counted *opened* decoders. The client now learns a pixel budget from the first
  start failure (what was running) and pauses the lowest visible windows to stay under it; the
  top-most window always streams. Windows nudged off their maximized position make every window below
  show a strip, which is how one desktop needed four streams.
- The Plasma panel (2560×60) never decoded: the Qualcomm decoders refuse pictures that small
  ("failed to set format on port:IN"), and that refusal was then mistaken for decoder memory running out,
  shrinking the budget to one window. The client now reports its decoders' minimum picture size;
  wincast pads smaller windows with black (`--min-size`, panel sent as 2560×96) and reports the window's
  part, which the client crops back out. Size refusals no longer count as memory failures.
- Clicks on the panel landed on the desktop behind it (a right-click opened the *desktop* menu): the
  panel is set to auto-hide, so on the laptop it was slid away (`hidden` in KWin) while its capture
  still showed it. Input to a hidden panel now first touches the screen edge it hides at, waits for
  KWin to show it, then clicks — the real calendar opens and closes from the tablet.
- Floating panels and popups have a transparent margin and rounded corners, which arrived black.
  With `--alpha` wincast captures BGRA and trims fully transparent borders (panel: 2546×46 at 6,8
  inside its 2560×60 window); the host shows overlays at their visible part and maps input to it.
  The workspace's minimum frame size (80×40 px on the tablet) then stretched the trimmed panel
  (46 px × 0.68 = 31 px) vertically; overlays are now drawn at their exact scaled size.
- "Decoder unavailable, retrying…" kept appearing when switching between desktops/windows (each switch
  stops one 1440p stream and starts another within milliseconds). Decoders were released
  asynchronously on their own threads while the replacement was created at once on the UI thread, so
  it could start while the old one still held the hardware or the Surface; each such start failure also
  lowered the decoder budget for the rest of the connection, and every new window went through two
  tuned failures before dropping the tuning. Now one `CodecThread` creates and releases all decoders in
  order (a Surface is freed only after its decoder), the budget is lowered only on a second consecutive
  start failure, and retries drop the tuning in stages (operating rate first, then the low-latency
  keys). The client sends decoder failures and recoveries to the host log (`tablet:` lines) so they can
  be read without adb.

## 14. Unknown devices (tablet rehearsal)

Before trying an unknown, borrowed tablet:

- **Decoder size limits.** Budget tablets (Helio P22T, Unisoc T6xx) decode at most ~1920×1088, and the
  client retried a refused 2560×1440 window forever. The client now reports its decoders' maximum size,
  maximum area (the largest of common sizes `isSizeSupported` accepts) and size alignment
  (`ClientHello`, protocol version 2); wincast `--max-size/--max-pixels` scales larger windows down and
  `--align` pads. Scaling is done with swscale straight to YUV 4:2:0 (one pass, 4 slice threads):
  2560×1412 → 1920×1058 costs ~3–4 ms per frame (single-threaded RGB→RGB was 13–36 ms). Probe acting
  as a 1080p tablet (`--max-video=1920x1088`): Chrome 2560×1440 sent as 1920×1080 in a 1920×1088
  picture, the trimmed panel as 1920×34 in 1920×48; both decode; average colour within 1 level of the
  unscaled stream.
- **Emulator** (`connpositor_tablet`: 2560×1600 @ 320 dpi, Android 14, `c2.goldfish.*` decoders,
  software rendering): connect screen and workspace lay out correctly; at 2560×1600 the 2560×1440
  desktop is shown 1:1 above the native panel; HEVC decoders for the panel (2546×96), a 1280×1412 and
  a 2560×1440 window start first time. The emulator is heavy: with three 1440p streams the laptop's load
  average reached ~84 and the guest froze for 21 s (which the new 15 s read timeout correctly treated as
  a lost link; the app reconnected 2 s later). Use the probe for host-side checks and keep emulator runs
  short.
- **Connection loss.** Nothing noticed a dead link (no read timeout; TCP to a sleeping laptop never
  closes). The client now pings every 2 s even while sending input, times out after 15 s of silence and
  reconnects automatically (attempt counter, Cancel); refusals (token, version) are not retried. An
  older app's hello (without the new fields) still decodes, so the host can tell it to update instead
  of dropping it.
- **16 KB memory pages** (some Android 15+ devices): lint flagged Termux's `libtermux.so` as not
  16 KB aligned. It is only loaded by `TerminalSession` (local shells), which the client never uses, so it
  is left out of the APK. Lint otherwise reports no errors or API-level issues (minSdk 29).

## 13. Konsole sessions without tmux — Konsole plugin

Already-running Konsole sessions cannot be re-parented into tmux (reptyr needs ptrace, which Yama's
ptrace_scope=1 forbids), and Konsole's D-Bus API only exports plain text. A Konsole plugin
(`native/konsole-plugin`, loaded by Konsole at startup) has the real state:

- Built against the source of the installed Konsole (26.08.3, download.kde.org, SHA-256 checked) with
  Konsole's own CMake configuration for the generated headers, linked with `--no-undefined` against the
  installed `libkonsoleprivate.so.26.08.3`. Its soname carries the full version, so a Konsole update just
  stops loading a stale plugin; Konsole itself also only loads plugins whose metadata matches "26.08".
- It serves `$XDG_RUNTIME_DIR/connpositor/konsole-<pid>.sock` (0700). Output is generated from Konsole's
  screen state (`Screen::getImage`, history line count, dropped lines), not copied from the pty, so it is
  always consistent with what Konsole shows. Extended characters (combining sequences, emoji with
  variation selectors) are resolved through the session's displayed text, because Konsole's
  `ExtendedCharTable` is not exported. Input goes to `Emulation::sendString` (raw bytes to the pty).
- Hidden Konsole (`QT_QPA_PLATFORM=offscreen`), replayed with pyte and with Termux's emulator
  (`KonsolePluginIT`): screen identical to Konsole's own text after a prompt, SGR colours (palette, 256,
  true colour — bold colours arrive as Konsole stores them, i.e. intense), `seq 1 300` (scrollback in
  order, no duplicates), CJK/Turkish/combining text, the alternate screen in and out, DECCKM and
  bracketed-paste modes, `clear`, a 20 000-line flood (screen exact, scrollback tail contiguous, 33 KB
  sent), resize to 80×20, and re-attach.
- Real window through the host (`connpositor-probe --mirror`): classified as TERMINAL on creation,
  attached at 281×69, a command typed from the client ran in that Konsole and its output came back.
- Konsoles started before the plugin: optional plain-text mode over D-Bus (`getAllDisplayedTextList`,
  polled every 200 ms; size from the session's pty via `stty -F`). Reading works; Konsole 26 refuses
  `sendText` unless "security sensitive DBus API" is enabled in its settings, so typing then falls back
  to the virtual keyboard (window gets activated). Tested on a throwaway Konsole printing a counter:
  attached at 281×69, 6 updates in 2 s, back to video on the second toggle.

## Licensing note

`termux/termux-app` is GPLv3-only as a repository; its `terminal-emulator` / `terminal-view` modules
contain Apache-2.0 code from Android-Terminal-Emulator. Using those modules makes the Android client
GPLv3 in practice.

## 15. Sidebars, clipboard and game controller

- **Layout.** On the 20:9 phone (1778×800 dp) a 2560×1440 desktop leaves ~236 dp free per side; the
  sidebars take exactly that, so the desktop keeps its size (rendered with Robolectric at the phone's
  size: `SidebarScreenshotTest`). The three-finger desktop swipe only listens on the desktop between
  them, so thumbs on the on-screen controller never switch desktops. On a 16:10 tablet there is no free
  space and the sidebars stay hidden unless set to "Always".
- **Shortcuts** go to whatever has focus on the laptop (`GlobalKey`, no window activation) or by name
  through kglobalaccel (`InvokeShortcut` → `org.kde.kglobalaccel /component/<c> invokeShortcut`), which
  does not depend on key bindings or keyboard layout. Names checked on this laptop: kwin Overview,
  Expose, Grid View, Window Close/Maximize/Minimize, Walk Through Windows; mediacontrol; kmix;
  org_kde_spectacle_desktop; org_kde_krunner_desktop `_launch`.
- **Clipboard** through Klipper's D-Bus API (`org.kde.klipper /klipper`): the probe read 30 history
  entries (sizes only; contents never printed). Copy sends Ctrl+C (Ctrl+Shift+C to terminals), waits
  250 ms and returns the history; Paste sets the clipboard first only if the device's clipboard changed
  since the last sync. Clipboard operations run on one queue, in order.
- **Game controller.** `connpositor-input` creates an Xbox 360 pad on the first `pad` command (USB
  045e:028e, xpad's buttons and axes: sticks ±32767, triggers 0–255, D-pad as HAT0): the kernel gives it
  `eventN` and `jsN`; button, stick, trigger and hat values read back exactly with python-evdev. The
  host now sends `reset` when a client leaves (it never did: a drag or held key could stay stuck), which
  also removes the pad — verified, the device disappears on disconnect.
- **Low-latency decoder slots (found through the new `tablet:` log lines).** On the phone, with a
  1440p window and the panel decoding, a 730×570 popup's decoder failed twice with
  `ERROR_INSUFFICIENT_RESOURCE` (1100) — with full tuning and without the operating rate — and started
  at once without the low-latency keys. Qualcomm admits only so many low-latency sessions; it is not
  decoder memory, yet it had lowered the memory budget. Now the first such refusal sets a low-latency
  slot limit (`LowLatencySlots`): later windows beyond it start as plain decoders directly, and the
  memory budget only drops when a plain decoder fails.
- **Controller on the phone (user test).** The Gamepad preset drove the virtual pad: A, B, X, Y and
  Menu presses, all four D-pad directions, the left stick across its range and the right trigger
  0–255 arrived as the expected evdev events; the pad disappeared when the phone disconnected.

## 16. Pairing and encryption (protocol 3)

Design and threat model: [`security.md`](security.md). What was checked:

- **TLS between the two Java stacks.** JDK 17 (host) and the same code under Robolectric: TLS 1.3
  with certificates on both sides; the certificates are self-signed EC P-256 built by our own small
  DER encoder (`Identity.generate`), and they verify against their own key. Python's OpenSSL also
  accepted the probe's certificate as a client certificate (unpair test below), so the format is not
  only understood by Java.
- **Pinning.** A client pinned to the host's key completes the handshake; pinned to another key, the
  handshake fails and reports the key that was presented (`PinnedCertificate.mismatch`), which the app
  turns into "presented a different key than when you paired".
- **Pairing exchange** (`PairingServiceTest`, real TLS on loopback with a scripted person at the
  computer): both accept → both show the same code and the device is trusted; rejected on the
  computer, cancelled on the device, pairing switched off → not trusted, and the notification is
  withdrawn; a device that disconnects mid-pairing ends the request at once; a device that "confirms"
  before the computer accepted is not trusted.
- **Live host.** The probe (own key) streams a window over TLS 1.3 (HEVC, round trip 4 ms); a stranger
  with an unknown key gets `NotPaired`; a protocol-2 app speaking plaintext gets a readable "install
  the app from the same release" error in its own framing; `connpositor-host unpair` on a connected
  device disconnects it 0.8 s later; Avahi announces `_connpositor._tcp` with `fp`/`v` TXT records on
  every interface; the Plasma notification with Accept/Reject is shown and withdrawn when the device
  goes away.
- **First version's flaw, found in that last test:** the device used to confirm the code before the
  computer answered, so a device that then vanished left the notification open for the full two
  minutes (and accepting it would have trusted a device that had given up). Now the device confirms
  only after the computer accepted, so the host waits for one answer and notices at once.
- The integration tests (terminal pipeline, Konsole plugin, live UI screenshots) pass against the TLS
  host with their own self-paired key.

## 17. Drawn windows (Qt plugin, protocol 4)

Design: [`drawn-windows.md`](drawn-windows.md). What was checked:

- **Recording in real applications**, in a hidden headless compositor (weston) with isolated
  configuration: KWrite, Kate, Okular, Dolphin and System Settings start normally with the plugin;
  the desktop-portal and secret-service processes started alongside it keep Qt's stock plugin (deny
  list). Subscribing gives one full frame first: Dolphin 29–41 KB, KWrite 22 KB, Kate 34 KB, Okular
  24 KB; every frame decodes to its last byte.
- **What Qt leaves out.** The first version repainted only the top-level widget, and Qt skipped opaque
  child widgets that were not dirty themselves (the first frame missed Dolphin's file view); it now
  marks every widget. Windows with GPU-composited parts (KCalc's display, System Settings' Qt Quick
  pages) report it, and the host keeps them on video.
- **Fidelity.** The captured frames replayed by the app's renderer (Robolectric, native graphics)
  against the pixels Qt drew: KWrite 0.12 %, Dolphin 0.18 % of the pixels differ by more than 64/255
  in some channel (glyph edges), mean difference 0.65/255. Found on the way: desktop Skia stores
  bitmaps as BGRA, phones as RGBA; the decoder now checks which.
- **End to end on the real desktop.** A KWrite window started with `connpositor-qt` was matched to its
  KWin window by title and size and shown as DRAWN 4 ms after the host connected to its process; the
  probe received 7 frames in 3 s (one full, then the blinking cursor), 55 KiB in total, through TLS.
- **Safety.** The front plugin loads the recorder only into the Qt version it was built for and
  otherwise hands over to Qt's own Wayland plugin; the plugin socket accepts only the same user
  (`SO_PEERCRED`); the host serves font files only from the font directories.

