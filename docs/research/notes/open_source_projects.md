# Open-source prior art: per-window, app-aware, and semantic (non-pixel) remoting (Linux/Wayland + Android)

Target idea used to judge "closeness": a KDE Plasma 6 Wayland/KWin host detects each window's app type and sends structured data that an Android Kotlin tablet client re-renders natively. Terminals go as text/VT streams, file managers as lists plus icons and thumbnails, VS Code through code-server, browsers through the DOM, and unknown apps as per-window video. The client also controls windows remotely and sends touch input. Research date: 2026-12-07. Closeness ratings (High/Med/Low) are my own inferences.

## Per-window / seamless remoting on Linux (Xpra, Waypipe, Broadway, Qt WebGL, Qt Remote Objects, RDP RAIL, krdp, gnome-remote-desktop, xrdp, Sunshine/Apollo, Weylus, Deskreen, wayvnc, KWin per-window screencast)

### Takeaway
Xpra is the closest mature open-source system. It forwards each window separately, picks an encoder per window from a content-type hint ("text", "browser", "video"), has an HTML5 client, and has two current Android clients (one in Kotlin/Compose). It is still pixel-based, and its Wayland seamless server was "work-in-progress" as of 6.4 (Dec 2025). On the KWin side, the building block for a per-window video fallback already exists: `zkde_screencast.stream_window(window_uuid)` gives a PipeWire stream of a single window, and Sunshine already uses it. Every toolkit-level "draw-command" streamer (GTK Broadway, Qt WebGL) is deprecated or gone.

### Cited Findings

**Xpra (per-window, seamless; pixel-based with per-window encoding)**
- Recent releases: v7.0 (16 Nov) and v7.0.1 (01 Dec), with v6.5.6 (06 Nov) and v5.1.7 (08 Nov) maintenance releases. The page shows no year, but the sequence suggests these are 2026 releases. v7.0 "added tuning of encoders based on window content type" — [Xpra GitHub releases](https://github.com/Xpra-org/xpra/releases)
- Wayland: v6.5.2 added a separate `xpra-server-wayland` DEB package. v6.5.4 fixed Wayland backend issues, including stalled screen updates and duplicated windows on clients — [Xpra GitHub releases](https://github.com/Xpra-org/xpra/releases)
- The Xpra 6.4 announcement (4 Dec 2025) describes "a work-in-progress wayland seamless server, which should reach the point where it is actually usable…". In it, the author expects the server to become usable beyond terminal apps "in the near future" — [shifter-users mailing list, Xpra 6.4 ANNOUNCE](https://lists.devloop.org.uk/pipermail/shifter-users/2025-December/003054.html)
- The native Wayland server backend has been tracked since 2013 (ticket #387). Older workaround: run Xwayland on Weston as the virtual framebuffer — [Xpra trac #387](https://www.xpra.org/trac/ticket/387)
- Client list (official docs):
  - xpra-html5: MPL-2.0, "production, widely deployed"
  - kotlin-xpra: Android, Kotlin + Jetpack Compose, GPLv3, "single fullscreen window, touch input"
  - xpra-client (lukaszsobala): Android Java/Kotlin, GPLv3, a fork updated for current Android and Xpra servers
  - Defunct Android clients: the xpra.org vault client (2015), Xpra-client-android (2016) and jksiezni's xpra-client (2021)
  - Other clients: rust-xpra, go-xpra, c-xpra, vispra (TypeScript/SolidJS, MIT)
  - Reference client: GPLv2
  
  — [Xpra docs: Clients.md](https://raw.githubusercontent.com/Xpra-org/xpra/master/docs/Usage/Clients.md)
- Encoding choice is per window and automatic. It weighs "the window's characteristics, network performance, user preferences, client and server capabilities". "Xpra automatically detects when switching to a video codec makes sense". The `scroll` pseudo-encoding sends updates as motion vectors. Lossy regions are "refreshed losslessly once they stop changing" — [Xpra docs: Encodings.md](https://raw.githubusercontent.com/Xpra-org/xpra/master/docs/Usage/Encodings.md)
- Content-type mechanism:
  - The `_XPRA_CONTENT_TYPE` window property can be set by hand (e.g. `video`).
  - The content guesser matches window title/class against regex definition files.
  - An xterm is classified as "text" and Firefox as "browser".
  - The "text" hint disables video encoders for that window.
  - Video *regions* inside a window are detected separately.
  
  — [Xpra trac #1952 "use content-type hint for better encoding selection"](https://www.xpra.org/trac/ticket/1952); [xpra 2.4 content_guesser.py (mirror)](https://genomics-lab.fleming.gr/fleming/reczko/protein/utils/xpra-2.4/xpra/server/window/content_guesser.py); [Xpra trac #2100](https://www.xpra.org/trac/ticket/2100)

**Waypipe (Wayland protocol proxy, "ssh -X for Wayland")**
- "a proxy for Wayland clients, with the aim of supporting behavior like ssh -X". Transfers are compressed (none/lz4/zstd, lz4 by default). `--video` compresses DMABUF formats with a lossy codec (H.264, VP9, AV1). Man page for 0.11.3 dated 2026-10-22 — [Arch man page waypipe(1)](https://man.archlinux.org/man/waypipe.1)
- Current version is 0.11.3. The Rust build is current, and the old C build ships as `waypipe-c` — [LFS waypipe](https://www.linuxfromscratch.org/slfs/view/dev/general/waypipe.html); rewritten in Rust as of 0.10.x (2025) — [openSUSE waypipe.changes](https://src.opensuse.org/pool/waypipe/raw/branch/factory/waypipe.changes)
- Debian accepted 0.11.2 into unstable on 2026-09-23 — [Debian tracker](https://tracker.debian.org/waypipe)

**GTK Broadway (GTK draws to an HTML5 page)**
- Deprecated in GTK 4.17.4 (Feb 2025) together with the X11 backend; both are slated for removal in GTK 5 — [GTK blog, winter 2025](https://blog.gtk.org/2025/02/01/whats-new-in-gtk-winter-2025-edition/); [Phoronix](https://phoronix.com/news/GTK-X11-Now-Deprecated)
- The docs call it "an experiment and is not the most actively developed backend" — [GTK4 Broadway docs](https://docs.gtk.org/gtk4/broadway.html)

**Qt Quick WebGL streaming QPA**
- Documented through Qt 5.15 as a platform plugin for "single-user remote access by streaming Qt Quick user interfaces over the network" — [Qt 5.15 WebGL docs](https://doc.qt.io/qt-5.15/webgl.html)
- Not shipped in Qt 6. QTBUG-95550 "Port WebGL support to Qt6" is open. A 2022 mailing-list post offered a community Qt 6 port — [QTBUG-95550](https://bugreports-test.qt.io/browse/QTBUG-95550); [Qt development list 2022](https://lists.qt-project.org/pipermail/development/2022-June/042712.html); [Qt forum](https://forum.qt.io/topic/130312/error-trying-to-build-qtwebglplugin-in-qt-6-2-0)

**Qt Remote Objects**
- IPC that mirrors QObject properties, signals and slots. "Every Replica receives updates to the Source, either property changes or emitted signals". Updates are pushed. LGPLv3/GPLv2/commercial — [Qt 6 QtRO docs](https://doc.qt.io/qt-6/qtremoteobjects-index.html)

**RDP RAIL (per-window RDP): Weston/WSLg, FreeRDP, xrdp**
- WSLg extended Weston's FreeRDP-based RDP backend with RAIL/VAIL so it can "remote individual windows instead of the whole desktop" — [Microsoft WSLg architecture blog](https://devblogs.microsoft.com/commandline/wslg-architecture)
- RAIL flow: the server sends window create, damaged pixel regions, position/size changes and destroy; input flows back. The window contents are still pixels — [XDC2020 slides, X11 and Wayland apps in WSL](https://lpc.events/event/9/contributions/611/attachments/702/1298/XDC2020_-_X11_and_Wayland_applications_in_WSL.pdf)
- A Weston MR rebases RDP-RAIL from Microsoft's fork; I could not confirm that it was merged — [Weston MR 1667](https://gitlab.freedesktop.org/wayland/weston/-/merge_requests/1667)
- RAIL is specified in [MS-RDPERP] — [MS-RDPERP overview](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdperp/485e6f6d-2401-4a9c-9330-46454f0c5aba)
- FreeRDP: RemoteApp is supported on the client side since 1.0. A server RAIL API header exists, but I found no complete server that publishes seamless Linux windows — [FreeRDP wiki RemoteApp](https://github.com/FreeRDP/FreeRDP/wiki/RemoteApp); [FreeRDP server rail.h](https://git.stg.centos.org/source-git/freerdp/blob/2f12106ddafa22dd581148d88ff07b86aa0fcaf1/f/include/freerdp/server/rail.h)
- xrdp: users report only basic RemoteApp support, possibly incomplete — [xrdp discussion #3071](https://www.github.com/neutrinolabs/xrdp/discussions/3071)

**krdp (KDE) and gnome-remote-desktop**
- KRdp "exposes a running Plasma session to be controlled by other machines through the RDP protocol". It shipped in Plasma 6.1 (June 2024) with a System Settings KCM — [Arjen Hiemstra, KRdp in Plasma 6.1](https://planet.kde.org/arjen-hiemstra-2024-06-25-krdp-in-plasma-6-1); [KDE/krdp](https://github.com/KDE/krdp)
- openSUSE packages krdp6 6.5.3 — [OBS krdp6](https://build.opensuse.org/package/show/openSUSE:Factory/krdp6)
- A request for xrdp-style remote login sessions on Plasma Wayland is open as a bug — [KDE bug 481912](https://bugs.kde.org/show_bug.cgi?id=481912)
- gnome-remote-desktop supports three modes: remote assistance, single-user headless, and headless remote login through GDM. I found no RAIL/RemoteApp support — [GNOME/gnome-remote-desktop](https://github.com/GNOME/gnome-remote-desktop); [RHEL 10 docs](https://docs.redhat.com/en/documentation/red_hat_enterprise_linux/10/html/administering_rhel_by_using_the_gnome_desktop_environment/remotely-accessing-the-desktop)

**KWin per-window screencast (zkde_screencast)**
- Requests are `stream_output`, `stream_virtual_output`, `stream_region` and `stream_window(stream, window_uuid, pointer_mode)`. The protocol is at version 6 — [wayland.app zkde_screencast](https://wayland.app/protocols/kde-zkde-screencast-unstable-v1); [plasma-wayland-protocols XML](https://lxr.kde.org/source/libraries/plasma-wayland-protocols/src/protocols/zkde-screencast-unstable-v1.xml)
- Original design rationale: KWin sets up the PipeWire feeds itself, which gives it tighter control over outputs and windows — [Phabricator D28882](https://phabricator.kde.org/D28882)
- KWin's window stream re-renders on damage — [KWin screencastmanager.cpp](https://lxr.kde.org/source/plasma/kwin/src/plugins/screencast/screencastmanager.cpp)
- Sunshine's `kwingrab` talks to KWin over this protocol to get a PipeWire node and bypasses xdg-desktop-portal — [Sunshine docs kwingrab.cpp](https://docs.lizardbyte.dev/projects/sunshine/latest/kwingrab_8cpp.html)
- Compatibility hazard: KWin 6.7.0 added a new event (serial) to the stream interface, and clients built against the old XML (krfb virtual monitor) abort with "has no event 3" — [KDE bug 521662](https://bugs.kde.org/show_bug.cgi?id=521662)
- The portal path (xdg-desktop-portal-kde) supports window sources, but window-stream restore and restore tokens have a history of bugs, e.g. "Feature to restore window streams doesn't work" (resolved) — [KDE bug 486387](https://bugs.kde.org/show_bug.cgi?id=486387); [KDE bug 485697](https://bugs.kde.org/show_bug.cgi?id=485697); [KDE bug 504931](https://bugs.kde.org/show_bug.cgi?id=504931)

**Sunshine forks with virtual displays / per-app (Apollo, Artemis)**
- Apollo (ClassicOldSong): GPLv3, a Sunshine fork that hosts for Artemis ("Moonlight Noir")
  - Its SudoVDA virtual display is "created upon stream starts" and removed when the app quits.
  - "Currently Virtual Display support is Windows only, Linux support is planned".
  - "Artemis currently supports Android only".
  
  — [ClassicOldSong/Apollo](https://github.com/ClassicOldSong/Apollo)
- Artemis Android client (moonlight-android fork) — [ClassicOldSong/moonlight-android](https://github.com/ClassicOldSong/moonlight-android)
- Derivatives: Hermes (Apollo-derived Linux host with virtual displays), Helios, Vibepollo — [MrOz59/Hermes wiki](https://github.com/MrOz59/Hermes/wiki); [unjordi/Helios](https://github.com/unjordi/Helios); [logabell/Vibepollo](https://github.com/logabell/Vibepollo)

**Weylus, Deskreen, wayvnc**
- Weylus: uses a tablet's browser as a graphic tablet or touch screen. It can capture "a specific window and draw only to it", but only on Linux/X11 with EWMH. Wayland support (PipeWire + portal) is "experimental", with no input mapping for windows. Latest upstream release v0.11.4 ("31 Oct", year not shown) — [H-M-H/Weylus](https://github.com/H-M-H/Weylus); [Weylus releases](https://github.com/H-M-H/Weylus/releases)
- The Weylus Community Edition fork released 2026.5.21 on 20 May 2026 — [WeylusCommunityEdition releases](https://github.com/electronstudio/WeylusCommunityEdition/releases)
- Deskreen: Electron + WebRTC screen streaming to a browser, AGPL-3.0, topic tag "share-app-window"; the Community Edition "has limited features" — [pavlobu/deskreen](https://github.com/pavlobu/deskreen)
- wayvnc: VNC server for wlroots-based compositors. 0.10.1 reached Debian testing in July 2026 and upstream 0.10.2 exists — [Debian tracker wayvnc](https://tracker.debian.org/pkg/wayvnc); [LinuxLinks wayvnc](https://www.linuxlinks.com/wayvnc-vnc-server-wlroots-based-wayland-compositors/)
- TigerVNC 1.16 added `w0vncserver` for sharing Wayland sessions. Its users report that KDE 6.7.2 portal restore tokens are not UUIDs — [Phoronix TigerVNC 1.16](https://phoronix.com/news/tigervnc-1.16); [tigervnc-users thread](https://groups.google.com/g/tigervnc-users/c/cdv-YPjQvkU)

### Inferences
- **Xpra (High):** It already does per-window forwarding, content-type-driven encoder choice and touch input from an Android Kotlin client. It is the best reference for the "pixel fallback" half. However, it is pixel-only for every app, and on a live KWin session it would need the Wayland backend (WIP) or shadowing. It is not a model for semantic channels.
- **KWin `stream_window` (High, as a building block):** This is the natural way to implement per-window video fallback on Plasma without portal prompts. Sunshine's kwingrab is open reference code. The 6.7 protocol-version break means a client must bind the version it was compiled for.
- **RDP RAIL (Medium):** Its window lifecycle (create/move/resize/destroy) closely matches the window-management channel the target needs. Content is still pixels, and no maintained Linux server exposes RAIL for a live KWin session.
- **Low:** Broadway and Qt WebGL show that toolkit-level "draw-command" remoting gets deprecated for lack of maintenance. Qt Remote Objects is relevant only if the host's own helper apps are Qt.
- **Apollo/Artemis (Medium-Low):** It is the closest "Android client + per-app launch + virtual display" stack, but it is Windows-centric and streams the whole display as video.

### Gaps
- NX/x2go and plain X11 forwarding were not researched this round, so their 2026 status and Wayland support are unverified. (x2go is known to be X11-only, but I have no citation.)
- I could not confirm whether Weston's RDP-RAIL MR was merged upstream.
- I could not fetch the Waypipe upstream GitLab page (blocked by Anubis), so its exact wire mechanism (Wayland message proxying plus shm buffer diffs) is not quoted from a primary source.
- I could not verify the year of Weylus v0.11.4, and I have no Deskreen release date.
- I did not verify whether xdg-desktop-portal-kde exposes window UUIDs that match `stream_window` input, or how a third-party app obtains `window_uuid` (likely via KWin scripting/D-Bus or the plasma-window-management protocol).

## Terminal-native remoting (mosh, Eternal Terminal, tmux control mode/iTerm2, WezTerm mux, kitty remote control, Zellij web, Termux terminal-view, Blink)

### Takeaway
Several projects already send terminal state rather than pixels. The most useful models:
- **WezTerm's mux protocol** sends `termwiz` `Line`s with per-cell attributes, plus a palette PDU and dirty-line polling.
- **tmux control mode** (`-CC`) gives a text protocol that iTerm2 maps to native windows, tabs and splits.
- **kitty remote control** offers JSON `ls` and `get-text`.

Android-side options: **Termux's terminal-view/terminal-emulator** libraries are designed for reuse in third-party apps. I found no Android app that implements tmux control mode with native panes (iOS has Muxly).

### Cited Findings
- **tmux control mode:** "a control mode client is just like a normal tmux client except that instead of drawing the terminal, tmux communicates using text". Notifications are prefixed with `%`, and flow control is documented — [tmux wiki Control Mode](https://github.com/tmux/tmux/wiki/Control-Mode)
- **iTerm2 `tmux -CC`:** tmux windows become native iTerm2 windows and tabs, splits map to `split-window`, and resizes map to `resize-pane`. Limitations: a tmux tab can't contain non-tmux splits, and "empty areas" appear because tmux sizes are cell-quantized — [iTerm2 tmux integration docs](https://iterm2.com/documentation-tmux-integration.html)
- **Historical difficulty:** a 2017 tmux-users post (by the person who built EternalTerminal's control-mode support) said control mode "only works with iTerm and OS/X" and that without a spec a cross-platform client was hard to build — [tmux-users "Control Mode Specification"](https://groups.google.com/g/tmux-users/c/e3Nrs0VJsDE/m/hylQclWZBAAJ)
- **Reusable control-mode parsers (2026):** Rust `tmuxctl` (pre-1.0; claims no other reusable Rust client existed) — [docs.rs tmuxctl](https://docs.rs/crate/tmuxctl/0.1.0); Go `gotmucks` — [pkg.go.dev gotmucks](https://pkg.go.dev/github.com/counterflow/gotmucks)
- **Mobile tmux clients:**
  - Muxly (iOS/iPadOS): built on control mode; pane picker on iPhone, layout-following on iPad; requires tmux ≥ 3.2 — [App Store Muxly](https://apps.apple.com/app/id6759075283)
  - MuxPod (Android): Flutter, Apache-2.0, uses the `xterm` Dart package with "Adaptive polling — 50ms–500ms". It appears to poll and not to use control mode — [MuxPod README](https://raw.githubusercontent.com/moezakura/mux-pod/main/README.md)
- **WezTerm multiplexer:**
  - Unix, SSH and TLS domains. SSH domains spawn a remote `wezterm` mux daemon, and the client attaches remote tabs and panes to its native UI with local scrollback, clipboard and mouse. It also does predictive local echo — [WezTerm multiplexing docs](https://wezterm.org/multiplexing.html)
  - Wire protocol PDUs: `GetLines`/`GetLinesResponse` (carrying `SerializedLines` = `Vec<(StableRowIndex, Line)>` + hyperlinks + images), `GetPaneRenderChanges`, `SetPalette`, `GetImageCell` (image bytes fetched by hash). The server sends attributed cell lines, not pixels — [wezterm codec/src/lib.rs](https://raw.githubusercontent.com/wezterm/wezterm/main/codec/src/lib.rs)
- **kitty remote control:** `kitten @ ls` outputs "a tree of data in JSON format" (OS windows → tabs → windows with id, title, cwd, pid, cmdline). `send-text` and `focus-window --match` drive windows, and `--listen-on unix:/…` allows control from outside processes — [kitty remote control docs](https://sw.kovidgoyal.net/kitty/remote-control/)
- **Zellij web client:**
  - 0.43.0 added a built-in web server (`zellij web`) with bookmarkable session URLs — [Zellij 0.43.0 news](https://zellij.dev/news/web-client-multiple-pane-actions/); [Zellij web-client docs](https://zellij.dev/documentation/web-client)
  - 0.44.0 added `zellij attach https://…` terminal-to-terminal over HTTPS and read-only share tokens — [Zellij 0.44.0 news](https://zellij.dev/news/remote-sessions-windows-cli/)
  - 0.45.0 (Aug 2026) added a mobile-friendly web UI and PWA install, plus Kitty graphics and nested sessions — [Zellij 0.45.0 news](https://zellij.dev/news/nested-sessions-kitty-graphics-new-ui/); [AlternativeTo, Aug 2026](https://alternativeto.net/news/2026/8/zellij-0-45-adds-nested-session-handling-kitty-graphics-protocol-mobile-web-ui-and-more/)
- **Termux libraries:** third-party apps can add the `terminal-view` module (which pulls in `terminal-emulator`) from JitPack (example version 0.118.0). The wiki notes how to exclude duplicate JNI libraries — [Termux Libraries wiki (mirror)](https://github.yoyoweb123.workers.dev/termux/termux-app/wiki/Termux-Libraries). Termux's terminal code is based on jackpal's Android Terminal Emulator — [termux-app README](https://raw.githubusercontent.com/termux/termux-app/master/README.md)
- **mosh:**
  - Latest stable is 1.4.0 (Oct 2022) — [Wikipedia Mosh](https://wikipedia.com/wiki/Mosh_(software))
  - Upstream commits continued in 2026: getrandom support (Jan 2026) and hyperlink support (Feb 2026) — [Debian tracker mosh](https://tracker.debian.org/pkg/src:mosh)
- **Eternal Terminal:** 7.0.0 appears to be current per a June 2026 article — [pistack.xyz 2026-06-16](https://www.pistack.xyz/posts/2026-06-16-remote-shell-mosh-eternal-terminal-ssh-tmux/)
- **Blink Shell:** "Blink Mobile Shell for iOS (Mosh based)", GPL-3.0, iOS/iPadOS only — [blinksh/blink](https://github.com/blinksh/blink)

### Inferences
- **WezTerm mux (High for the terminal channel):** it is the closest existing "server sends cell grid + attributes + palette, client renders natively with its own fonts" design. It is the best reference for a terminal channel when the host terminal is WezTerm. For Konsole, the host would need its own VT capture, e.g. running sessions inside tmux and using control mode.
- **tmux `-CC` (High):** it is the most portable host-side hook. It is terminal-agnostic, gives pane/window structure and raw output (`%output`), and maps cleanly to native panes, as iTerm2 proves. A Kotlin client could feed `%output` bytes into Termux's `TerminalEmulator` and render with `TerminalView`. That combination does not appear to exist as an Android app today (I found no evidence of one).
- **Medium:** mosh's state-synchronization approach (SSP: server-side screen state, diffs to the client) is conceptually relevant for lossy mobile links. kitty's JSON `ls` plus `get-text` is a ready-made way to enumerate and read kitty windows.
- **Medium-Low:** Zellij's web client is the closest "multiplexer with a first-party mobile client", but its client is a browser renderer, not native Android.
- Matching Konsole's font, colors and transparency natively would require reading Konsole profile/colorscheme files separately. None of these projects transmit the host terminal's visual theme except WezTerm's `SetPalette`.

### Gaps
- I could not verify the license of the Termux `terminal-view`/`terminal-emulator` modules (often stated as Apache-2.0 because of jackpal heritage, but no primary quote obtained). The main app's GPLv3 status was also not re-verified from a primary source this round.
- I did not obtain the `get-text --ansi` details from kitty docs (page truncated).
- Konsole has no documented remote-control or VT-export protocol in my sources (not researched; D-Bus `runCommand`/`sendText` exist to my knowledge, but this is uncited).
- I found no Android tmux control-mode client with native panes; this may exist but did not surface.

## Editor/IDE remoting (VS Code server/serve-web, code-server, Zed remote, JetBrains Gateway/Projector)

### Takeaway
Two editor architectures fit the target idea:
- **Draw-command streaming** (JetBrains Projector): AWT/Swing drawing commands serialized over WebSocket and executed by the client. It was suspended as a standalone product and archived in March 2024; the approach survives inside Gateway.
- **Semantic thin-UI/headless-server split** (Zed remote, VS Code Remote/code-server): the UI runs locally and talks RPC to a headless server.

For an Android tablet, code-server or `code serve-web` in a WebView remains the pragmatic channel.

### Cited Findings
- **Projector:**
  - Uses "a custom implementation of the AWT graphics engine" that "intercepts drawing commands". "The commands are serialized and sent via WebSockets to clients, which then execute them locally". Input events flow back.
  - Its protocol is specialized for vector fonts, so it renders "neatly fonts and user interface even on slow connections". There were reports of running Android Studio on a phone.
  
  — [InfoQ, Apr 2021](https://www.infoq.com/news/2021/04/jetbrains-projector-java-swing)
- Projector status: "The development of JetBrains Projector as its own standalone product has been suspended". It remains part of JetBrains Gateway. projector-server was archived on Mar 26, 2024, and is licensed GPLv2+CPE — [JetBrains/projector-server](https://github.com/JetBrains/projector-server); [JetBrains/projector-client](https://github.com/JetBrains/projector-client)
- I found no official explanation of *why* it was suspended — [same sources; no rationale given]
- **Zed remote development:**
  - The local machine runs the Zed UI and the remote runs a headless server. Source code, language servers, tasks and terminals live remotely. One SSH control master per project carries the Zed protocol. The server version must exactly match the client version — [Zed docs remote development](https://zed.dev/docs/remote-development)
  - `remote_server` speaks RPC over stdio, and proxy entities mirror local interfaces — [DeepWiki zed remote editing](https://deepwiki.com/zed-industries/zed/11.2-remote-editing)
- **VS Code:** `code serve-web` launches a local web client and was introduced in VS Code 1.82 (Aug 2023) — [Coder docs, web IDEs](https://coder.com/docs/@v2.22.0/admin/templates/extending-templates/web-ides)
- **code-server:** active in 2026. A Docker tag 4.114.1 was published 2026-04-06 — [ecosyste.ms code-server versions](https://packages.ecosyste.ms/api/v1/registries/hub.docker.com/packages/codercom%2Fcode-server/versions/4.114.1-trixie/codemeta). TrueNAS lists 4.126.0 (updated 2026-06-25; not confirmed from a primary source) — [TrueNAS catalog](https://apps.truenas.com/catalog/code-server_community/)

### Inferences
- **Projector (High conceptually):** it is the strongest historical precedent for "send app-level drawing/semantic commands, client re-renders natively". It worked because one toolkit (Swing) was hooked. Its suspension suggests the maintenance cost of tracking a toolkit's full drawing API. JetBrains moved to Gateway's thin client, i.e. a semantic UI split.
- **Zed (Medium):** it shows the modern split. Zed's remote protocol is tied to Zed's own UI and version-locked, so it cannot be reused for an Android client.
- **code-server / `serve-web` (High practical fit):** the "VS Code via code-server" channel in the target is well supported. The client only needs an Android WebView plus window-to-URL mapping on the host.

### Gaps
- Zed's buffer-sync wire format (CRDT ops vs. full buffers) is not documented in the sources obtained.
- I could not confirm the exact latest code-server version or release date from GitHub releases.
- The reason Projector was suspended is not publicly documented in the sources found.

## Browser/DOM mirroring (rrweb, CDP screencast, Browsh, Carbonyl)

### Takeaway
rrweb is the mature open-source DOM-mirroring library. It records a DOM snapshot plus MutationObserver diffs and replays them without running page JS. That is the same mechanism a live "browser via DOM" channel would need, but it requires injecting a recorder into each page (e.g. via an extension or CDP). Browsh and Carbonyl are browser-to-terminal renderers whose maintenance looks weak.

### Cited Findings
- **rrweb design:** because no JS runs during replay, "we instead need to record all changes scripts make"; mutations are processed in batches — [rrweb observer.md](https://raw.githubusercontent.com/rrweb-io/rrweb/HEAD/docs/observer.md)
- **rrweb 2.0.0** added cross-origin iframe recording, constructable stylesheet replay and `destroy()`. The recommended packages are `@rrweb/record` and `@rrweb/replay` — [rrweb 2.0.0 release notes](https://newreleases.io/project/github/rrweb-io/rrweb/release/rrweb@2.0.0); [rrweb 2.0.1 README](https://cdn.jsdelivr.net/npm/rrweb@2.0.1/README.md)
- **rrweb activity in 2026 (indirect):** Amplitude's Session Replay SDK upgraded to rrweb 2.1.5 in an Oct 30, 2026 release — [Amplitude SDK release notes](https://amplitude.com/docs/sdks/session-replay/session-replay-standalone-sdk-release-notes)
- **CDP:** exposed over WebSocket via `--remote-debugging-port`, with many OSS clients (chrome-remote-interface, Go `cdp`) — [CDP docs](https://developer.chrome.com/devtools/docs/debugger-protocol); [chrome-remote-interface](https://github.com/cyrus-and/chrome-remote-interface)
- **Carbonyl:** "does not receive regular updates" (undated note); a community fork, Carboxyl, exists — [personal wiki note](https://publish.obsidian.md/xybre/permalink/5430dbca-e92f-4a0a-ac37-3123dcfea743); [LinuxLinks Carboxyl](https://www.linuxlinks.com/carboxyl-community-maintained-fork-carbonyl/)
- **Browsh:** described as slower and more resource-hungry than Carbonyl; I found no 2026 status — [x-cmd Carbonyl page](https://x-cmd.com/install/carbonyl)

### Inferences
- **rrweb (High as a library for the browser channel):** the host would attach to the browser (e.g. a Chromium/Firefox WebExtension, or CDP `Runtime.evaluate` to inject `@rrweb/record`) and stream events. The Android client would replay them in a WebView with `@rrweb/replay` in live mode. Input would go back through CDP `Input.dispatch*`. Cross-origin iframes, canvas/WebGL and video elements need pixel fallback.
- **Simpler fallback:** CDP `Page.startScreencast` gives per-tab JPEG/PNG frames without a desktop capture. I could not quote its docs this round.
- **Low:** Browsh and Carbonyl convert pages to terminal cells. They are interesting proofs that a "browser → alternate renderer" pipeline works, but they are not useful for a tablet that can render real HTML.

### Gaps
- I could not fetch the CDP `Page.startScreencast` documentation (redirect), so the parameters and experimental status are unquoted.
- I did not confirm rrweb's latest upstream release or date from GitHub directly.
- I found no OSS project that live-mirrors a *desktop* browser's DOM to a remote native client (as opposed to session replay or co-browsing SaaS); this was not specifically searched.

## Accessibility-tree based remoting (AT-SPI/UIA → remote native UI)

### Takeaway
The only concrete precedent found is the academic **Sinter** (Stony Brook, ASSETS 2016). It scrapes the remote app's accessibility tree into an XML intermediate representation and re-renders it as native widgets on the client, sending input back. GNOME's **Newton** a11y architecture explicitly envisions accessible remote-desktop sessions and pushing a11y tree updates over VNC/RDP. No maintained OSS project does this on Linux today.

### Cited Findings
- **Sinter** (Billah, Ashok, Porter, Ramakrishnan; ASSETS 2016):
  - A scraper on the remote host mines the UI model via accessibility APIs and converts it to a "generic XML" IR. A client proxy renders native UI elements, so "a blind Mac user… can now access a remote Windows application with VoiceOver". Incremental UI changes are sent, and input returns.
  - Limitations: the IR covers "a majority of standard UI element types", there are two conversions per OS, and the user study was preliminary (21 participants, SUS ≈78).
  - No public code URL is given.
  
  — [PMC5536099](https://pmc.ncbi.nlm.nih.gov/articles/PMC5536099)
- **GNOME Newton:** a Wayland-native, push-based a11y architecture (lead also leads AccessKit). It describes enabling accessible remote-desktop sessions even without AT on the remote, and the idea of "extending VNC or RDP with the ability to push accessibility tree updates". GNOME Shell's own UI still uses AT-SPI — [GNOME a11y blog](https://blogs.gnome.org/a11y/); [GNOME a11y blog, Oct 2023](https://blogs.gnome.org/a11y/2023/10/); [at-spi2-core new-protocol doc](https://gnome.pages.gitlab.gnome.org/at-spi2-core/devel-docs/new-protocol.html); [LWN](https://lwn.net/Articles/971541)

### Inferences
- **Sinter (High conceptually):** it is the closest prior art for a *generic* (non-app-specific) semantic channel. A Plasma host could read AT-SPI trees (Qt/KDE apps expose them) for apps like Dolphin and re-render list/tree widgets natively in Compose.
- **Expected limits:** a11y trees omit visual detail (icons, thumbnails, exact layout), and Sinter's IR handled only standard widget types. For Dolphin specifically, a direct KIO/filesystem channel (file lists + icon names + thumbnails) is likely more robust than AT-SPI.

### Gaps
- I could not determine whether Sinter's code is public.
- I found no OSS project rendering AT-SPI trees remotely on Linux. A dedicated GitHub search ("atspi remote", "accesskit remote") was not completed.

## Projects combining multiple app-specific semantic channels plus pixel fallback

### Takeaway
I found no open-source project that combines several app-type-specific semantic channels (terminal text, file lists, DOM, editor) with per-window video fallback and remote window management. The nearest partial combinations:
- Xpra: per-window content-type hints choose pixel encoders only.
- RDP: glyph caching and semantic window events, but no app-level semantics.
- Hybrid "text where possible, pixels elsewhere" terminal desktops (zydra.sh, texttop, term.everything).

The target idea appears novel as a combination.

### Cited Findings
- **zydra.sh** (HN, Nov 2026): a desktop environment that "renders natively over SSH". It uses the Kitty graphics protocol with fallbacks to Sixel, iTerm2 and pure text. Terminal text is sent as text (selectable) and overlaid on aligned graphics, with cell-grid diffs instead of full frames. A web app version exists for mobile — [HN item 50589784 summary (zeli.app)](https://zeli.app/story/50589784.md); [DEV post "SSH is a GUI framework"](https://dev.to/teledream/ssh-is-a-gui-framework-3nn6)
- **texttop:** renders an X desktop to ASCII and streams it over SSH for poor connections — [iddoberger/texttop](https://github.com/iddoberger/texttop); **term.everything:** runs any Wayland GUI app inside a terminal — [mmulet/term.everything](https://github.com/mmulet/term.everything); [HN Show](https://hn.svelte.dev/item/45181535)
- RDP sends "compressed semantic information about a desktop component rather than every pixel" and handles glyphs separately (mailing-list opinion) — [gentoo-user archive](https://archives.gentoo.org/gentoo-user/message/b1cd326152ca97ac4f23428535d79435)
- Xpra's per-window content-type → encoder selection is the closest "app-type detection drives the transport" mechanism found — [Xpra trac #1952](https://www.xpra.org/trac/ticket/1952); [Xpra releases (v7.0 content-type encoder tuning)](https://github.com/Xpra-org/xpra/releases)

### Inferences
- The target is effectively a composition of existing open-source parts, with only the host orchestration and the Android native renderers being new:

  | Need | Existing open-source part |
  |---|---|
  | Window enumeration, classification and control | KWin (zkde_screencast, plus KWin scripting/window-management protocols) |
  | Video fallback | PipeWire per-window streams (Sunshine's kwingrab code) |
  | Terminals | tmux control mode or WezTerm mux + Termux `TerminalView` |
  | Browser | rrweb |
  | Editor | code-server |
  | Generic semantic fallback | AT-SPI (Sinter-style) |
  | Encoding policy | Xpra-style content-type hints |
  | Window lifecycle protocol | RDP RAIL message shapes |

- Lessons from history:
  - Toolkit-level semantic remoting (Projector, Broadway, Qt WebGL) was abandoned once the maintenance burden outgrew usage.
  - App-protocol-level remoting (tmux `-CC`, WezTerm mux, VS Code server, Zed remote) survives because the app owns its protocol.
  - The target's per-app-channel design aligns with the surviving pattern.

### Gaps
- Reddit (r/linux, r/kde), lobste.rs and KDE invent were not searched specifically for multi-channel semantic remoting projects; a hobby project could exist there.
- The zydra.sh details come from the author's post and an aggregator, not project docs. I also did not confirm whether it is open source.
