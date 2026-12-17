# Connpositor

An app-aware remote desktop for KDE Plasma (Wayland) and an Android tablet. Instead of streaming the
whole screen, the host looks at each window and sends what the tablet needs to draw it natively:

| Host window | Sent as | Drawn on the tablet by |
|---|---|---|
| Konsole (with the Connpositor Konsole plugin, or running inside Connpositor's tmux) | the session's screen as VT output: colours, cursor, scrollback | Termux's terminal emulator, with the Konsole profile's font file, colours and opacity |
| Konsole started before the plugin was installed | video, or on request (title-bar **Aa**) its plain text | video decoder / Termux |
| Qt applications: Dolphin, Kate, KWrite, Okular, … (with the Connpositor Qt plugin) | what the application draws: shapes, text as glyphs of the same font files, images once | Android's own drawing, on the device's GPU at the device's resolution: the same interface as on the laptop, sharp at any zoom ([details](docs/drawn-windows.md)) |
| VS Code (optional) | URL of a code-server / `code serve-web` instance | WebView |
| everything else | per-window video (KWin per-window capture → NVENC H.264/HEVC/AV1) | MediaCodec (low-latency) |

Window position, size, stacking, minimise/maximise/close are mirrored both ways (move a window on the
tablet and the real window moves). Input goes back as pointer/keyboard/multi-touch through uinput
(KWin sees a real touchscreen, so its touch gestures work). The tablet shows the windows of the laptop's
current virtual desktop and activity, and only windows that are actually visible are streamed.

Connections are encrypted (TLS 1.3) and devices pair like Bluetooth: both screens show a 6-digit
code, you compare them and accept on both. See [Security](#security).

> **Status: early.** Built and tested on one laptop (Plasma 6.8, KWin 6.8, NVIDIA RTX 4070) and one
> phone (POCO X3 NFC), with an emulated tablet. Expect rough edges; reports are welcome.

The prior-art research behind the design is in [`docs/research/prior-art-report.md`](docs/research/prior-art-report.md);
measured feasibility results are in [`docs/feasibility-tests.md`](docs/feasibility-tests.md).

## What you need

- **Computer:** KDE Plasma 6 on Wayland.
  - An **NVIDIA GPU** is strongly recommended. Video is encoded with NVENC; on other GPUs every window
    falls back to software H.264, which is heavy on the CPU. VAAPI (Intel/AMD) is not implemented yet.
- **Device:** an Android 10+ phone or tablet on the same network as the computer. A VPN such as
  WireGuard or Headscale also works.

## Install on the computer

**1. Build dependencies.**
- **Arch:** `base-devel jdk17-openjdk ffmpeg pipewire wayland tmux qt6-tools cmake extra-cmake-modules`.
  Konsole, KF6 and Qt6 are already installed with Plasma.
- **Other distributions:** the development packages for the pkg-config modules `wayland-client`,
  `libpipewire-0.3`, `libavcodec`, `libavutil` and `libswscale`, plus `wayland-scanner`, a JDK 17+,
  `tmux`, `qdbus6`, and for the optional plugins `cmake`, `extra-cmake-modules`, the Qt 6 private
  headers (QtGui, QtWaylandClient) and the Qt6/KF6 development files Konsole is built with. Tested
  package lists for other distributions are welcome.
- **ffmpeg:** your build must include NVENC to use the GPU. The packages on Arch and in RPM Fusion do.

**2. Let your user create virtual input devices.** The virtual pointer, keyboard, touchscreen and
game controller go through `/dev/uinput`, which most distributions leave root-only. If
`test -w /dev/uinput && echo ok` prints nothing, add this rule once. It is the same one Steam
installs: only the user logged in at the screen gets access, and no group change is needed.

```sh
echo 'KERNEL=="uinput", SUBSYSTEM=="misc", TAG+="uaccess", OPTIONS+="static_node=uinput"' |
    sudo tee /etc/udev/rules.d/60-connpositor-uinput.rules
sudo udevadm control --reload && sudo udevadm trigger --name-match=uinput
```

**3. Build, install and start.** Everything goes into `~/.local`; no sudo is needed.

```sh
git clone https://github.com/salihburock/Connpositor && cd Connpositor
tools/install-host.sh
systemctl --user enable --now connpositor-host    # now and at every login
journalctl --user -u connpositor-host -f    # shows the address and pairing requests
```

**4. Optional: USB devices plugged into the phone or tablet.** USB-serial adapters, boards and other
USB devices plugged into the device (with an OTG adapter or a hub) can be attached to the computer as
its own: a Pico shows up as `/dev/ttyACM0`, a USB-serial adapter as `/dev/ttyUSB0`, so flashing tools
and serial monitors work unchanged. This uses Linux's USB/IP (`vhci-hcd`); run once:

```sh
sudo scripts/usbip-setup.sh    # loads vhci-hcd at boot, lets your user attach devices, keeps ModemManager away
```

Then, on the device, open ☰ → **USB devices…** and switch a device on (or tick "share devices like this
automatically"). While shared, the device is the computer's and the phone cannot use it. A board that
restarts into its bootloader comes back as a new USB device and must be shared too.

While it runs, Connpositor has an icon in the **system tray** (filled while a device is connected). Its
menu shows the address to connect to and the connected device, and can:
- disconnect a device, or unpair one for good;
- switch to view only, so devices see the desktop but cannot control it;
- stop new devices from pairing;
- start Connpositor at login, or quit it. Start it again from the application launcher.

`install-host.sh` also builds two plugins, if `cmake` is present:
- **The Konsole plugin.** It downloads the source of your installed Konsole version from
  download.kde.org, checks its SHA-256 and builds only the plugin.
- **The Qt plugin**, which lets the device draw Qt applications itself ([drawn windows](docs/drawn-windows.md)).
  It is built against your Qt version; connpositor-host rebuilds it by itself after a Qt update.
- It adds `~/.config/plasma-workspace/env/connpositor.sh`, which puts `~/.local/lib/qt6/plugins` on
  `QT_PLUGIN_PATH` from your next login, so applications started after that load the plugins.
  Delete that file to undo; `touch ~/.config/connpositor/qt-plugin-disabled` turns off just the Qt
  plugin. Before your next login, start an application with it like this: `connpositor-qt dolphin`.

**4. Firewall.** If you run one, allow TCP 47700, and UDP 5353 (mDNS) so devices can find the
computer:
- firewalld: `sudo firewall-cmd --permanent --add-port=47700/tcp --add-service=mdns && sudo firewall-cmd --reload`
- ufw: `sudo ufw allow 47700/tcp && sudo ufw allow 5353/udp`

Discovery needs `avahi-daemon` running. Without it, add the computer by address in the app.

### Options

Settings go in `~/.config/connpositor/host.conf` (`key=value`) or on the command line (`--key=value`).
The tray menu changes `pairing` and `view-only` there too:

| Option | Default | Meaning |
|---|---|---|
| `port` | `47700` | TCP port |
| `bind` | `0.0.0.0` | address to listen on (`127.0.0.1` + `adb reverse` for USB only) |
| `pairing` | `true` | accept pairing requests from new devices |
| `discovery` | `true` | announce the computer on the local network |
| `view-only` | `false` | never inject input or move windows |
| `tray` | `true` | show the icon in the system tray |
| `max-bitrate` / `fps` | `40000` / `60` | per-window video limits (kbps, frames per second) |
| `code-server-url` | (none) | show VS Code windows as this code-server / `code serve-web` URL |
| `wallpaper` | Plasma's | image behind the windows on the device |
| `dolphin-listing` | `false` | show Dolphin as Connpositor's own file grid instead of Dolphin itself |
| `verbose` | `false` | debug logging |

KWin allows per-window capture only to programs whose `.desktop` file declares
`X-KDE-Wayland-Interfaces=zkde_screencast_unstable_v1`. The install script registers
`connpositor-wincast` this way.

### Native terminals

**Konsole plugin (recommended).** Every session of a Konsole process that loaded the plugin is shown
natively on the tablet — the screen as Konsole shows it (16/256/true colours, wide characters,
alternate screen, scrollback) — and typing on the tablet goes straight into that session; the Konsole
window on the laptop is never focused or changed. Konsole loads plugins only at startup, so this covers
Konsole windows started after your next login (or now: `QT_PLUGIN_PATH=~/.local/lib/qt6/plugins konsole`).
The plugin is tied to the exact Konsole version: after a Konsole update, run
`native/konsole-plugin/build.sh` again (until then Konsole just does not load the old one).

**Konsoles that were already open.** They show as video by default. The **Aa** button in the window's
title bar on the tablet switches one to plain text read through Konsole's D-Bus API (no colours or
cursor — Konsole does not export them); **▶** switches back. Konsole only accepts *typing* over D-Bus
with *Settings → Configure Konsole → General → "Enable the security sensitive parts of the DBus API"*
(per running Konsole; it lets any program of yours type into and run commands in your terminals).
Without it, text typed on the tablet goes through the virtual keyboard, which activates the window on
the laptop like video windows do (US layout).

**tmux (optional).** Konsole windows whose shell runs in tmux on the `connpositor` socket are mirrored
too. `tools/setup-konsole-profile.sh` creates a **Connpositor** Konsole profile (a copy of your default
profile whose command is `connpositor-shell`); the bundled `tmux.conf` hides the status bar and prefix key.

### Qt applications (drawn windows)

Windows of Qt applications that loaded the Connpositor Qt plugin are drawn by the device itself,
from the drawing calls the application makes. On the laptop nothing changes: the plugin is Qt's own
Wayland backend and only records while a device is showing the window. The device gets the same
interface (menus, toolbars, Breeze), rendered by its GPU at its own resolution, so text stays sharp
when you zoom in. A whole Dolphin or KWrite window is 20–40 KB once; after that only what changes is
sent (a blinking text cursor: about 5 KB per blink), and no video encoder is involved. How it works
and what it covers: [docs/drawn-windows.md](docs/drawn-windows.md).

Applications load the plugin when they start, so this covers applications started after your next
login (or now: `connpositor-qt <application>`). Windows that draw part of themselves on the GPU
(Qt Quick pages such as System Settings, OpenGL widgets) stay video, as do non-Qt applications.

**Dolphin** is shown as itself this way. The older file grid (folder listings and thumbnails drawn
by the app) is still there with `dolphin-listing=true`; it follows the Dolphin window by its title.

## Install the app and pair

Build the app (it needs the Android SDK; `ANDROID_HOME` or `local.properties`) and install it,
over USB or by copying the APK to the device. Android asks once to allow installs from that app.

```sh
./gradlew :client-android:assembleDebug
adb install -r client-android/build/outputs/apk/debug/client-android-debug.apk
```

The app and `connpositor-host` must come from the same release, because they check each other's
protocol version.

**Pairing:**
1. Open **Connpositor**. Computers running the host on the same network are listed under **On this
   network**; otherwise type the address the host printed when it started.
2. Tap **Pair**. The device shows a 6-digit code, and a notification on the computer shows the device's
   name and a code.
3. If the codes are the same, click **Accept** on the computer and tap **Same code** on the device. If
   they differ, cancel: something else is answering in the computer's place.

From then on the computer is under **Your computers**; tap **Connect**. Each side recognises the other
by its key, so a changed address does not matter, but a different key is refused.

**Managing devices:**
- On the computer: `connpositor-host devices` lists paired devices, and
  `connpositor-host unpair NAME` removes one. A connected device is disconnected at once.
- In the app: **Forget** removes a computer.

**Test decoders** on the connect screen measures how many low-latency decoders the device can run at
once, and stores that as the limit for live-video windows.

A new device needs nothing else:
- **Decoder limits:** the app tells the host what its video decoders accept (largest and smallest
  picture, size alignment). The host scales windows down or pads them to fit, so a tablet whose
  decoder stops at 1080p still gets every window. Scaling costs about 3–4 ms of CPU per frame on the
  computer.
- **Reconnecting:** if the connection drops (Wi-Fi, computer asleep, host restarted), the app
  reconnects by itself for five minutes.
- **Refusals:** an unpaired device, a different key or a version mismatch is shown on the connect
  screen instead of being retried.
- **Decoder failures** on the device are written to the host's log
  (`journalctl --user -u connpositor-host | grep tablet:`).

**For adb-driven testing:**
- `adb shell am start -n dev.connpositor.client/.MainActivity --es host <ip> [--ei port 47700] [--ez pair true] [--ez probe true]`
  connects to a paired computer, or starts pairing with an unknown one.
- Over USB, `adb reverse tcp:47700 tcp:47700` lets the device reach a host bound to `127.0.0.1`.

## Security

Anyone who connects can see and control your desktop, so:
- **Encryption:** every connection is TLS 1.3.
- **Keys:** each device has its own key, and only devices you paired are accepted.
- **Pairing:** the code is a commitment-based numeric comparison, as in Bluetooth pairing. A device
  in the middle gets one guess in a million, where KDE Connect's code once allowed brute force and
  Sunshine's PIN can be tested offline.

The design, its threat model and a comparison with KDE Connect and Sunshine/Moonlight are in
[`docs/security.md`](docs/security.md). One limit: web UIs that VS Code windows open
(`code-server-url`) are reached directly by the device and are not covered.

Using it:
- KDE's own panel and popups are shown too, live, at their real positions and without a title bar:
  the Plasma panel (its tray, calendar, launcher, widgets all work by tapping them), applet popups
  (Kickoff, calendar, tray), notifications and the menus of every app. Taps go straight to them
  (they never become the "active" window, so they are not activated first).
- Bottom panel: a native copy of your Plasma panel — application launcher (tap: Plasma's own Kickoff
  opens; long-press: a searchable list of the host's installed apps; tap one to start it there), pager (tap a desktop; a three-finger sideways swipe
  anywhere also switches), icons-only task manager (the panel's pinned launchers, running apps grouped
  with their icons; tap = activate/minimise, a group or a long-press lists its windows, "new window",
  close), clock and show desktop. Plasma's system tray is not mirrored; its place holds Connpositor's
  own controls (touch mode, new tablet terminal, latency, disconnect).
- Sidebars: on screens wider than the laptop's (a 20:9 phone beside a 16:9 desktop) the free space on
  both sides holds shortcut buttons, never covering the desktop. ◂ ▸ flips between presets — Desktop
  (window switcher: tap = last window, hold and slide = pick; Overview, desktops, launcher, KRunner),
  Editing, Terminal, Media and Gamepad — and ⚙ edits them: buttons are key combos held while pressed
  (`keys:Ctrl+Shift+T`), sticky modifiers (`mod:Ctrl`, released after the next key or click; Ctrl/Alt also
  work for native terminals), KDE shortcuts by name (`kde:kwin/Overview`), app launchers or built-ins.
  Copy/Paste/Clipboard use Plasma's clipboard: Copy also puts the text on the device, Paste sends the
  device's clipboard if it changed since the last sync (else pastes the laptop's), and Clipboard lists
  Plasma's history. Terminals get Ctrl+Shift+C/V. The Gamepad preset is an Xbox-style controller split
  over both sidebars; the laptop sees a virtual Xbox 360 controller (`connpositor-input`), which a
  controller paired with the device also drives. Sidebars: in free space only (default) / always / off.
- Title bar: drag to move the real window, ⛶ focus (fill the tablet, host window unchanged), – minimise,
  □ maximise, ✕ close; bottom-right corner resizes. Minimised windows sit in the taskbar. Konsole
  windows also get **Aa** (show as text) / **▶** (show as video).
- Video windows: *Touch: mouse* — tap = click, long-press = right click, drag = drag, two fingers = scroll;
  *Touch: direct* — real multi-touch to KWin (gestures, touch-aware apps). Mouse/trackpad/stylus and
  hardware keys pass straight through; ⌨ opens the on-screen keyboard. On Android 16 QPR2 and later
  that includes the shortcuts Android otherwise keeps (Alt+Tab, the Meta key, Meta+1, …): while a
  computer is shown they go to the laptop; on older Android they still switch apps on the device.
- Terminals: tap for the keyboard, drag to scroll back, long-press pastes. **＋ Terminal** opens a
  terminal that exists only for the tablet (survives disconnects; reconnect to get it back).

## Testing

```sh
./gradlew :protocol:test :host:test                        # wire format, TLS + pinning, pairing exchange
CONNPOSITOR_IT=1 ./gradlew :client-android:testDebugUnitTest
#   unit tests + integration tests against a running host on 127.0.0.1: the screen rebuilt by the
#   client's emulator must match tmux's own screen exactly (shell output, colours, wide chars,
#   full-screen apps entering/leaving the alternate screen)
#   KonsolePluginIT starts a hidden Konsole (offscreen) with the installed plugin and checks that
#   Termux's emulator, fed the plugin's output, shows what Konsole shows (colours, scrollback, unicode,
#   alternate screen, input modes)
#   ScreenshotIT also renders the real client UI against the live host (Robolectric native graphics)
#   into client-android/build/outputs/roborazzi/*.png
connpositor-probe 127.0.0.1 47700 --video=<title> --term --mirror=<title> --files=Dolphin --click=<title>
connpositor-probe 127.0.0.1 47700 --text=<title> [--expect=<text>] [--type]
#   end-to-end checks of every channel without a tablet (--mirror and --type type a command into
#   that terminal: use them on a throwaway window). The probe has its own key and adds itself to
#   the paired devices (it runs as you); --pair goes through real pairing, --stranger must be refused
```

## Status

Working and tested on the host (Plasma 6.8.3, KWin 6.8.3, RTX 4070):

- per-window capture + NVENC (H.264/HEVC/AV1), title-bar crop, resize/minimise handling; software H.264
  fallback when NVENC cannot open (e.g. another program holds the GPU memory); a keyframe on request
  even for windows that are not repainting (static web pages), sharpened by two follow-up frames;
- windows filtered to the current virtual desktop/activity; only visible windows stream; KWin's own
  popups (desktop-switch OSD) are not shown;
- KWin bridge (window list/geometry/stacking events, move/resize/activate/minimise/maximise/close);
- terminal channel: Konsole sessions through the Konsole plugin (any session, follows tab switches),
  tmux-backed Konsoles and tablet-only terminals, plain-text mode for Konsoles without the plugin;
- drawn windows: Qt applications (Dolphin, Kate, KWrite, Okular) recorded by the Qt plugin and drawn
  on the device; checked pixel by pixel against Qt's own rendering (0.1–0.2 % of pixels differ, at glyph
  edges), and end to end through KWin and the host (`docs/feasibility-tests.md`, test 17);
- files channel (listing, MIME/icon lookup in Breeze, thumbnails from the shared cache, live folder watch);
- input: absolute pointer, buttons, wheel, keyboard, 10-finger touchscreen (verified with libinput),
  virtual Xbox 360 controller; input is only injected once the target window is confirmed active;
- security: TLS 1.3 with pinned keys on both sides, pairing by code comparison, refusal of unpaired
  and outdated clients, unpairing that disconnects at once (`docs/feasibility-tests.md`, test 16).

On a real device (POCO X3 NFC): the decoder probe and a first session (`docs/feasibility-tests.md`,
tests 8 and 12); windows that stayed black there are fixed (decoder priority, recovery, static-window
keyframes). A tablet emulator (2560×1600, non-Qualcomm decoders) and a probe acting as a
1080p-only tablet were used to rehearse unknown devices (test 14). Known gaps: VAAPI encoding for
Intel/AMD GPUs, prebuilt packages, automatic clipboard sync (it is on request, through the sidebar),
audio, code-server auto-launch, Qt Quick applications as drawn windows (System Settings, Discover:
video for now), colours for Konsoles started before the plugin was installed.

## License

GPL-3.0-or-later ([`LICENSE`](LICENSE)). The Android client uses Termux's
`terminal-emulator`/`terminal-view` libraries (GPLv3), and the Konsole plugin links Konsole's
libraries (GPL-2.0-or-later), so the project as a whole is GPLv3.
