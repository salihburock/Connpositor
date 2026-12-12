# The native Plasma shell on the tablet

Goal: the tablet should feel like the laptop's Plasma on a touchscreen. Applications stay video
(or drawn Qt windows); everything that is Plasma's own — taskbar, tray widgets, launcher, search,
notifications, window menus, Overview, desktop switching — is drawn natively by the app from data
the host sends, so it opens instantly and works with touch.

This file digests the research done for Plasma 6.8 (source read from the Plasma/6.8 branches, live
values read-only from the developer's laptop). Line references are `repo/path`.

## How data travels

- **Shell topics** (protocol 7): the host keeps each part's state as a JSON object and publishes it
  on change (`Message.ShellUpdate(topic, json)`); the app sends `Message.ShellAction(topic, action,
  json)`. Unknown topics, actions and message types are ignored by either side, so new parts need no
  protocol version. Host side: `ShellService` with one `ShellService.Topic` per part.
- **Icons** travel by name (icon theme) or by absolute host path (pictures written by the host:
  tray pixmaps, album art) through the existing icon requests.
- **Tests**: each topic is tested against fakes (pactl runner, private `dbus-daemon` with fake
  services: `PrivateBus`), plus a read-only live check. App UI: `ShellUiTest` renders composables fed
  with injected messages (no host) and taps them; screenshots in `build/outputs/roborazzi/shell-*`.

## Topics (host) — status and sources

| Topic | Source | State | Actions |
|---|---|---|---|
| `audio` (done) | `pactl -f json` + `pactl subscribe` (pipewire-pulse) | devices, ports, default, streams, step, max 100/150 | setVolume/Mute/Default/Port, moveStream, step/muteAll via kglobalaccel `kmix` |
| `media` (done) | MPRIS on the session bus, polled 1 s | players, track, art (host file), position (resent on jumps) | playPause, next, previous, seek (SetPosition), volume, shuffle, loop, raise |
| `power` (done) | UPower (system), PowerDevil + `org.kde.ScreenBrightness` (session) | battery+icon, peripherals, profiles, inhibitions, displays | setProfile, blockSleep (host cookies), setBrightness (no OSD, never 0), stepBrightness |
| `network` (done) | NetworkManager (system bus) | icon per plasma-nm rules, Wi-Fi list one row per SSID, active connections | Wi-Fi on/off, scan, activate, add+activate with password, deactivate — **confirm** anything that may cut the tablet's own link |
| `bluetooth` | BlueZ ObjectManager (system bus), rfkill | adapters, paired devices, battery | enable, connect, disconnect — confirm for HID devices |
| `nightlight` | `org.kde.KWin.NightLight` (read), kwinrc `[NightColor] Active` (write, `--notify`) | available/enabled/running/temps | enable, suspend (inhibit cookie) |
| `dnd` | `org.freedesktop.Notifications` property `Inhibited`; `plasmanotifyrc [DoNotDisturb] Until` | on/until | toggle via kglobalaccel `plasmashell` "toggle do not disturb", timed via config |
| `notifications` (done) | `RegisterWatcher` on `org.kde.NotificationManager` + export `/NotificationWatcher` `org.kde.NotificationWatcher.Notify(u s u s s s as a{sv} i)`/`CloseNotification(u)`; signals NotificationClosed/ActionInvoked | own history since start (Plasma's is not readable) | `InvokeAction(u,s)` ("default" = body), `CloseNotification` only on explicit clear; raise the app's window ourselves (no activation token) |
| `session` (done) | `org.kde.Shutdown` (logout, logoutAndReboot, logoutAndShutdown), `ScreenSaver.Lock`, login1 `Suspend` | can-do flags | lock, logout, reboot, shutdown, sleep — confirmed on the tablet; never LogoutPrompt (draws on the laptop only) |
| `nightlight` (done), `bluetooth` (done) | see above | | |
| `windows` (done) | the KWin script's per-window `state` | keepAbove/Below, fullScreen, maximized, noBorder, attention, modal, transientFor, capabilities, desktops | set (whitelisted props), toDesktop, quickTile |
| `kdeconnect` | `org.kde.kdeconnect` devices + plugins | devices, battery | ring, ping, share, send clipboard |
| `theme` (done) | `kdeglobals` colour sets, fonts, `kdedefaults` | colours, fonts, accent | — |

Not reachable from outside plasmashell: notification history, Flatpak (portal) notifications,
inline replies, job controls, Plasma's in-memory task order. Broadcast-only feeds start empty:
Unity LauncherEntry badges/progress, notifications.

## Look (the developer's laptop; the `theme` topic sends the live values)

- BreezeDark with accent **#926EE4**, selection #6C53A6. Window #202326 / alt #292C30, View #141618,
  Header #292C30 (inactive #202326), text #FCFCFC, inactive text #A1A9B1, negative #DA4453,
  neutral #F67400, positive #27AE60, separator #4C4E51, menu background #1C1F22.
- Shell surfaces (panel, popups, tooltips): Window colour at 85 % with blur; popups 4 px padding,
  ~6 px corner radius, 8 px from the panel; PlasmoidHeading header #292C30 at 75 %.
- Font Google Sans Flex 500, 11 pt (menus, titles 10 pt). Kirigami units: gridUnit 18, spacing
  4/6/8, corner radius 5, icons 16/22/32/48/64. Display scale 1: 1 Plasma px ≈ 1 dp.
- Panel: bottom, 44 px, floating 8 px gap, auto-hide; task items 44×36 with 22 px icons and a 3 px
  indicator line on top (active: accent 45 %/90 %); tray icons scaled to fit (32 px).
- Menus: items 29 px, radius 5, hover accent 30 % fill + 1 px #A283E8 outline.
- Title bars (Breeze): 28 px, buttons 20 px, left `MSE` right `HIAX`, active #292C30, inactive
  #202326, close hover red; window radius 5.
- Popup sizes: system tray 440×442, clock 572×463, Kickoff 725×562.
- OSD: 1800 ms, centred at 2/3 height, min width 270. Notifications: bottom-right, width 324,
  36 px from edges, 18 px apart, 5 s.
- Motion: 50/100/200/400 ms; popups slide 200 ms OutCubic; menus fade in 150 ms; desktop switch is
  a spring (stiffness 300, damping ratio 1.1) with a 45 px gap.

## Window management (KWin 6.8, via the host's KWin script)

- Window menu: Desktops ▸, Activities ▸, Screen ▸, Maximize, Minimize, Keep Above, More ▸ (Move,
  Resize, Keep Below, Fullscreen, No Titlebar and Frame, Hide from Screenshots), Close. Writable
  properties: `keepAbove`, `keepBelow`, `fullScreen`, `noBorder`, `excludeFromCapture`, `desktops`,
  `onAllDesktops`, `setMaximize(v,h)`. **Shade no longer exists in 6.8.**
- Quick tiling zones: 20 px from left/right edge, corners in the top/bottom 25 %, maximize within
  5 px of the top; `workspace.slotWindowQuickTile*`; custom tiles via `workspace.tilingForScreen()`.
- Overview (Meta+W) / grid (Meta+G) / present windows: tap activates, drag down closes, type filters,
  desktop strip accepts drops. Thumbnails: `org.kde.KWin.ScreenShot2.CaptureWindow(s uuid, a{sv},
  h pipe)` (no caller check in 6.8) or the screencast protocol `native/wincast` already uses.
- Task switcher: KWin exposes no state; keep an MRU list from `workspace.windowActivated`.
- More state to report: maximizeMode, fullScreen, keepAbove/Below, noBorder, demandsAttention,
  transientFor/modal, skipTaskbar/Pager/Switcher, closeable/minimizable/maximizable/resizeable,
  min/max size.
- Touch gestures in KWin: 3 fingers left/right switch desktop, up Overview, down grid; touch edges
  44 px activation.

## Shell parts best done through a helper

LibTaskManager, KRunner and KServiceGroup are installed with headers. A small Qt helper (no windows)
speaking JSON over stdio would give: the exact task grouping/sorting, KRunner search results
(`KRunner::ResultsModel`, no D-Bus query API exists), and the XDG application menu tree. Kickoff
favorites are KActivities links (`org.kde.ActivityManager.ResourcesLinking.LinkResourceToActivity/
UnlinkResourceFromActivity`, agent `org.kde.plasma.favorites.applications`, activity `:global`).
Live applet config (pinned launchers): `org.kde.PlasmaShell.evaluateScript`.

## App side (done so far)

`TrayWidgets.kt`: taskbar icons (media, volume, battery/brightness, network, notifications) and
their popups (audio devices/apps, media with art and seek, power/profiles/sleep block/brightness,
network list with confirmations); `Notifications.kt`: popups (5 s, critical stay, none in DND) and
the history popup; `BreezeDark` follows the `theme` topic. All in `ShellUiTest`.

Window management so far: the window menu (long-press a title bar or tap its icon) mirrors KWin's;
dragging a title bar to a screen edge shows an outline and tiles with KWin's zones (`snapZone`).
The KWin script itself is tested in Node (`KWinBridgeScriptTest`, `kwin-bridge-harness.js`).

## Order of work

1. Tray widgets: audio, media, power/brightness, network (read first, then guarded actions),
   night light, DND, bluetooth; quick-settings tile row; OSD for changes made on the tablet.
2. Notifications: watcher, popups, history, actions, DND.
3. Window management: more state, native window menu, snap zones + layouts, Breeze title bars,
   desktop slide spring, Overview with thumbnails, MRU switcher.
4. Taskbar parity: group taps, long-press menu (pin/unpin, jump list, recent files), badges and
   progress (Unity), audio and MPRIS in tooltips.
5. Helper: KRunner search, task model, app tree; Kickoff favorites editing, recent/frequent.
6. Calendar popup, keyboard layout, device notifier, clipboard, desktop icons.

## Safety (remote use)

Confirm on the tablet before anything that can cut the tablet off or cannot be undone remotely:
Wi-Fi off / airplane / disconnecting or switching the active network / hotspot / VPN changes;
sleep, shut down, restart, log out; releasing sleep blocks; turning Bluetooth off or disconnecting
input devices; quitting players; showing Wi-Fi passwords.
