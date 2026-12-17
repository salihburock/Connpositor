package dev.connpositor.host

import dev.connpositor.protocol.Message
import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.WindowAction
import dev.connpositor.protocol.WindowInfo
import dev.connpositor.protocol.WindowKind
import java.util.concurrent.CopyOnWriteArraySet

/** Host-side state of a window shown to clients. */
class HostWindow(
    val wid: Int,
    /** KWin internal id, or `virtual:<n>` for client-only windows. */
    val key: String,
    val virtual: Boolean,
) {
    @Volatile var kw: KWinWindow? = null
    @Volatile var kind: WindowKind = WindowKind.VIDEO
    @Volatile var appClass = ""
    @Volatile var title = ""
    @Volatile var frame = Rect.EMPTY
    @Volatile var client = Rect.EMPTY
    @Volatile var minimized = false
    @Volatile var active = false
    @Volatile var opacity = 1f
    @Volatile var stack = 0
    /** Application icon and desktop file id (for the tablet's task manager). */
    @Volatile var icon = ""
    @Volatile var appId = ""
    /** WindowInfo.LAYER_*: panels and popups are overlays (no decoration, input without activation). */
    @Volatile var layer = 0
    val overlay get() = layer != 0
    /** Hidden on the host (an auto-hiding panel slid away); input then has to reveal it first. */
    @Volatile var hiddenOnHost = false

    /** Visible part of an overlay within its client area (transparent margin trimmed by wincast). */
    @Volatile var inset: Rect? = null

    /** The client area as the tablet shows it: overlays without their transparent margin. */
    fun visibleClient(): Rect {
        val i = inset ?: return client
        if (!overlay || i.w <= 0 || i.h <= 0) return client
        return Rect(client.x + i.x, client.y + i.y, i.w, i.h)
    }

    /** On the current virtual desktop/activity; clients only see shown windows. */
    @Volatile var shown = true

    /** tmux session backing a TERMINAL window. */
    @Volatile var termSession: String? = null

    /** Last time a Konsole window was checked for a native terminal, and its caption then. */
    @Volatile var lastTermProbe = 0L
    @Volatile var lastProbeCaption: String? = null

    /** How a Konsole window is shown, as chosen on the tablet (TOGGLE_TEXT). */
    @Volatile var termMode = TermMode.AUTO

    /** The Qt plugin window this window is drawn from (`pid:id`), when its kind is DRAWN. */
    @Volatile var drawnKey: String? = null

    fun info(): WindowInfo {
        val visible = visibleClient()
        val shownFrame = if (overlay && inset != null) visible else frame
        return WindowInfo(wid, appClass, title, kind, shownFrame, visible, minimized, active, opacity, stack, virtual, icon, appId, layer)
    }

    /** Decoration margins (top, left, right, bottom) between frame and client geometry. */
    fun margins(): IntArray = intArrayOf(
        (client.y - frame.y).coerceAtLeast(0),
        (client.x - frame.x).coerceAtLeast(0),
        (frame.x + frame.w - client.x - client.w).coerceAtLeast(0),
        (frame.y + frame.h - client.y - client.h).coerceAtLeast(0),
    )
}

enum class TermMode {
    /** Native when the session can be mirrored with colours (Konsole plugin or tmux), else video. */
    AUTO,

    /** Always video. */
    VIDEO,

    /** Native; without the plugin or tmux that means plain text read over Konsole's D-Bus API. */
    TEXT,
}

/** Central state: windows from KWin, connected clients and the per-kind services. */
class Hub(initial: Config) : KWinListener {
    private val log = Log("hub")

    /** The settings; the tray menu changes some of them while running. */
    @Volatile var config: Config = initial
        private set

    /** Called when something the tray shows changed: connected devices or a setting. */
    @Volatile var onStatusChanged: () -> Unit = {}

    val kwin = KWinBridge(this)
    val clients = CopyOnWriteArraySet<ClientConnection>()

    /** Devices disconnected from the tray (key fingerprint -> when), see [refuseAfterDisconnect]. */
    private val disconnected = java.util.concurrent.ConcurrentHashMap<String, Long>()
    val video = VideoService(this)
    val terms = TerminalService(this)
    val files = FilesService(this)
    val drawn = DrawnService(this)
    val input = InputService(this)
    /** The applications' tray icons, for the tablet's taskbar. */
    val systemTray = SystemTray(this)
    /** The shell parts the tablet draws natively (tray widgets, media, notifications…). */
    val shell = ShellService(this)
    /** The laptop's sound, for devices that play it. */
    val audioStream = AudioStreamService()
    /** USB devices plugged into the devices, attached here. */
    val usb = UsbService(initial.usbHelper)
    /** KWin's window operations state, for the tablet's window menus. */
    val windowState = WindowsTopic(this)

    /** This computer's TLS identity, the devices paired with it, and new pairings. */
    val identity = Config.identity()
    val trusted = Config.trustedDevices()
    val pairing = PairingService({ config.pairing }, ::hostName, identity, trusted, NotificationPrompt(kwin))

    private val byKey = LinkedHashMap<String, HostWindow>()
    private val byWid = HashMap<Int, HostWindow>()
    private var nextWid = 1
    private var nextVirtual = 1

    @Volatile var screenW = 0
        private set
    @Volatile var screenH = 0
        private set

    /** KWin's virtual desktops and the current one (index into [desktopNames]). */
    @Volatile var desktopNames: List<String> = emptyList()
        private set
    @Volatile var currentDesktop = -1
        private set

    fun start() {
        kwin.start()
        systemTray.start()
        runCatching { audioStream.cleanUp() }
        // Plasma's own tray widgets, drawn natively by the devices (see docs/native-shell.md).
        shell.register(AudioTopic(shortcut = ::invokeShortcut))
        shell.register(MediaTopic())
        shell.register(PowerTopic())
        shell.register(ThemeTopic())
        shell.register(SessionTopic())
        shell.register(windowState)
        shell.register(NightLightTopic())
        shell.register(BluetoothTopic())
        shell.register(NotificationsTopic(raiseApp = ::raiseApp, shortcut = ::invokeShortcut))
        shell.register(NetworkTopic(clientInterfaces = { clients.mapNotNull { it.localInterface }.toSet() }))
        shell.start()
    }

    fun stop() {
        systemTray.stop()
        audioStream.stopAll()
        shell.stop()
        pairing.close()
        video.stopAll()
        terms.stopAll()
        drawn.stopAll()
        input.close()
        kwin.close()
    }

    fun window(wid: Int): HostWindow? = synchronized(this) { byWid[wid] }
    fun windows(): List<HostWindow> = synchronized(this) { byWid.values.sortedBy { it.stack } }

    /** A window clients can currently see (on the current desktop/activity). */
    fun shownWindow(wid: Int): HostWindow? = window(wid)?.takeIf { it.shown }

    fun broadcast(msg: Message) {
        for (c in clients) c.send(msg)
    }

    // ------------------------------------------------------------ KWin events

    override fun onScreen(width: Int, height: Int) {
        screenW = width
        screenH = height
        log.info("screen ${width}x$height")
        input.setScreen(width, height)
    }

    override fun onDesktops(current: Int, names: List<String>) {
        if (current == currentDesktop && names == desktopNames) return
        currentDesktop = current
        desktopNames = names
        log.info("desktop ${current + 1} of ${names.size}")
        broadcast(Message.Desktops(current, names))
    }

    /** A client asked for another virtual desktop (the laptop switches too). */
    fun setDesktop(index: Int) {
        if (config.viewOnly || index !in desktopNames.indices || index == currentDesktop) return
        kwin.setDesktop(index)
    }

    override fun onWindow(w: KWinWindow) {
        val (hw, created) = synchronized(this) {
            val existing = byKey[w.id]
            if (existing != null) existing to false
            else HostWindow(nextWid++, w.id, virtual = false).also { byKey[w.id] = it; byWid[it.wid] = it } to true
        }
        // KWin events and tablet commands (TOGGLE_TEXT) may update the same window concurrently.
        synchronized(hw) { update(hw, w, created) }
        windowState.changed()
    }

    private fun update(hw: HostWindow, w: KWinWindow, created: Boolean) {
        val oldCaption = hw.kw?.caption
        val wasShown = hw.shown
        if (hw.kw == null || hw.kw?.cls != w.cls || hw.kw?.desktopFile != w.desktopFile) {
            val app = Applications.forWindow(w.cls, w.desktopFile)
            hw.appId = app?.id ?: ""
            hw.icon = app?.icon?.takeIf { it.isNotBlank() } ?: w.cls.lowercase()
        }
        hw.kw = w
        hw.layer = w.layer
        hw.hiddenOnHost = w.hidden
        hw.appClass = w.cls
        hw.title = w.caption
        hw.frame = w.frame
        hw.client = w.client
        hw.minimized = w.minimized
        hw.active = w.active
        hw.opacity = w.opacity
        hw.stack = w.stack
        hw.shown = w.shown

        val oldSession = hw.termSession
        val oldDrawn = hw.drawnKey
        val kind = classify(hw, created)
        // A Konsole window switched tabs: same kind, other terminal (or another Qt window drawn).
        val sessionChanged = !created && kind == hw.kind &&
            (kind == WindowKind.TERMINAL && hw.termSession != oldSession || kind == WindowKind.DRAWN && hw.drawnKey != oldDrawn)
        val kindChanged = kind != hw.kind || sessionChanged
        if (kindChanged) {
            if (!created) {
                log.info("window ${hw.wid} '${hw.title}' " + if (sessionChanged) "now shows ${hw.termSession ?: hw.drawnKey}" else "kind ${hw.kind} -> $kind")
                stopContent(hw)
            }
            hw.kind = kind
        }
        if (created) {
            val what = when (hw.layer) { 1 -> " panel"; 2 -> " popup"; else -> "" }
            log.info("window ${hw.wid} '${hw.title}' (${hw.appClass})$what as ${hw.kind}" + if (hw.shown) "" else " (other desktop)")
        } else if (wasShown != hw.shown) {
            log.info("window ${hw.wid} ${if (hw.shown) "now on the current desktop" else "left the current desktop"}")
        }
        if (hw.shown) {
            broadcast(Message.WindowUpsert(hw.info()))
        } else {
            if (!created && wasShown) hideFromClients(hw)
            return
        }

        video.windowChanged(hw)
        if (hw.kind == WindowKind.FILES && oldCaption != w.caption) files.captionChanged(hw)
        if (!created && kindChanged) for (c in clients) if (hw.wid in c.subscriptions) subscribe(c, hw.wid)
    }

    /** The window went to another desktop/activity: end every client's view of it. */
    private fun hideFromClients(hw: HostWindow) {
        for (c in clients) if (hw.wid in c.subscriptions) unsubscribe(c, hw.wid)
        broadcast(Message.WindowRemoved(hw.wid))
    }

    override fun onWindowRemoved(id: String) {
        val hw = synchronized(this) {
            byKey.remove(id)?.also { byWid.remove(it.wid) }
        } ?: return
        log.info("window ${hw.wid} removed")
        drawn.release(hw)
        stopContent(hw)
        broadcast(Message.WindowRemoved(hw.wid))
        windowState.changed()
    }

    override fun onStack(ids: List<String>) {
        val changed = synchronized(this) {
            ids.mapIndexedNotNull { i, id ->
                byKey[id]?.takeIf { it.stack != i }?.also { it.stack = i }
            }
        }
        for (hw in changed) if (hw.shown) broadcast(Message.WindowUpsert(hw.info()))
    }

    /** The Qt plugin in process [pid] reported window changes: look at that process's windows again. */
    fun reclassify(pid: Int) {
        for (hw in windows()) {
            val kw = hw.kw ?: continue
            if (kw.pid == pid && !hw.virtual) synchronized(hw) { update(hw, kw, created = false) }
        }
    }

    private fun classify(hw: HostWindow, created: Boolean): WindowKind {
        val w = hw.kw ?: return hw.kind
        val cls = w.cls.lowercase()
        // Qt applications with the Connpositor plugin are drawn by the device itself.
        hw.drawnKey = drawn.match(hw, w)
        val native = if (hw.drawnKey != null) WindowKind.DRAWN else WindowKind.VIDEO
        if (w.layer != 0) return native
        return when {
            cls == "org.kde.konsole" || cls == "konsole" -> {
                val now = System.currentTimeMillis()
                val current = hw.termSession
                val valid = current != null && terms.sessionExists(current)
                // Look again when the window was not native yet (every few seconds: a Konsole may
                // have started its shell in tmux by now), when its terminal went away, or when the
                // caption changed (the caption follows the current tab).
                val probe = created || !valid && now - hw.lastTermProbe > 3000 ||
                    hw.lastProbeCaption != w.caption && now - hw.lastTermProbe > 500
                if (probe) {
                    hw.lastTermProbe = now
                    hw.lastProbeCaption = w.caption
                    hw.termSession = terms.findSessionForKonsole(w, allowText = hw.termMode == TermMode.TEXT)
                } else if (!valid) {
                    hw.termSession = null
                }
                if (hw.termSession != null && hw.termMode != TermMode.VIDEO) WindowKind.TERMINAL else native
            }
            config.dolphinListing && (cls == "org.kde.dolphin" || cls == "dolphin") -> WindowKind.FILES
            config.codeServerUrl.isNotBlank() && (cls in VSCODE_CLASSES || w.desktopFile.lowercase() in VSCODE_CLASSES) ->
                WindowKind.WEB
            else -> native
        }
    }

    // ------------------------------------------------------------ virtual windows

    fun addVirtualTerminal(session: String, cols: Int, rows: Int): HostWindow {
        val hw = synchronized(this) {
            HostWindow(nextWid++, "virtual:${nextVirtual++}", virtual = true).also {
                byKey[it.key] = it
                byWid[it.wid] = it
            }
        }
        hw.kind = WindowKind.TERMINAL
        hw.appClass = "connpositor.terminal"
        hw.icon = "utilities-terminal"
        hw.title = "Terminal ($session)"
        hw.termSession = session
        // Approximate geometry in host pixels so clients can place it like other windows.
        val w = (cols * 9).coerceAtMost(maxOf(screenW, 800))
        val h = (rows * 19).coerceAtMost(maxOf(screenH, 600))
        hw.frame = Rect((screenW - w) / 2, (screenH - h) / 2, w, h)
        hw.client = hw.frame
        hw.active = true
        hw.stack = (windows().maxOfOrNull { it.stack } ?: 0) + 1
        broadcast(Message.WindowUpsert(hw.info()))
        return hw
    }

    fun removeVirtual(hw: HostWindow) {
        synchronized(this) {
            byKey.remove(hw.key)
            byWid.remove(hw.wid)
        }
        stopContent(hw)
        broadcast(Message.WindowRemoved(hw.wid))
    }

    // ------------------------------------------------------------ clients

    fun clientConnected(c: ClientConnection) {
        clients += c
        disconnected -= c.fingerprint
        c.send(Message.Hello(dev.connpositor.protocol.PROTOCOL_VERSION, hostName(), Rect(0, 0, screenW, screenH), 1f))
        for (hw in windows()) if (hw.shown) c.send(Message.WindowUpsert(hw.info()))
        if (desktopNames.isNotEmpty()) c.send(Message.Desktops(currentDesktop, desktopNames))
        runCatching { PlasmaPanel.read() }.onSuccess { c.send(Message.Panel(it.launchers, it.clockSeconds)) }
            .onFailure { log.warn("cannot read the Plasma panel: ${it.message}") }
        c.send(Message.Tray(systemTray.items))
        shell.clientConnected(c)
        files.workers.execute {
            val width = maxOf(c.hello.widthPx, c.hello.heightPx).coerceAtMost(maxOf(screenW, 1920))
            Wallpaper.jpeg(config.wallpaper, width)?.let { c.send(Message.Wallpaper(it)) }
        }
        onStatusChanged()
    }

    // ------------------------------------------------------------ from the tray menu

    fun setViewOnly(on: Boolean) {
        if (config.viewOnly == on) return
        config = config.copy(viewOnly = on)
        // Nothing may stay pressed; without view-only from the start, the virtual devices are missing.
        if (on) input.reset() else input.setScreen(screenW, screenH)
        changedSetting("view-only", on)
    }

    fun setPairing(on: Boolean) {
        if (config.pairing == on) return
        config = config.copy(pairing = on)
        changedSetting("pairing", on)
    }

    private fun changedSetting(key: String, on: Boolean) {
        log.info("$key is now ${if (on) "on" else "off"}")
        runCatching { Config.store(key, on.toString()) }.onFailure { log.warn("cannot save $key to host.conf: $it") }
        onStatusChanged()
    }

    /** Ends a device's session; it stays paired and can connect again from the app. */
    fun disconnect(fingerprint: String) {
        val sessions = clients.filter { it.fingerprint == fingerprint }
        if (sessions.isEmpty()) return
        disconnected[fingerprint] = System.currentTimeMillis()
        log.info("disconnecting '${sessions[0].hello.deviceName}' (from the tray menu)")
        sessions.forEach { it.close() }
    }

    /**
     * The app reconnects by itself within a second of losing a session. After [disconnect] that one
     * attempt is refused (which makes the app stop and say why); the next one, by hand, is let in.
     */
    fun refuseAfterDisconnect(fingerprint: String): Boolean {
        val at = disconnected.remove(fingerprint) ?: return false
        return System.currentTimeMillis() - at < RECONNECT_WINDOW_MS
    }

    /** Unpairs a device and ends its session. */
    fun forget(fingerprint: String) {
        val name = trusted.all().firstOrNull { it.fingerprint == fingerprint }?.name ?: fingerprint.take(8)
        log.info("unpaired '$name' (from the tray menu)")
        trusted.remove(listOf(fingerprint))
        clients.filter { it.fingerprint == fingerprint }.forEach { it.unpaired() }
        onStatusChanged()
    }

    /** wincast trimmed an overlay's transparent margin differently: tell the clients its new extent. */
    fun insetChanged(hw: HostWindow) {
        if (hw.shown) broadcast(Message.WindowUpsert(hw.info()))
    }

    fun launch(appId: String) {
        if (config.viewOnly) return
        Applications.launch(appId)
    }

    /** Plasma's own launcher (Kickoff) opens on the host; its popup then streams like any window. */
    fun launcherMenu() {
        if (config.viewOnly) return
        runCatching { kwin.remote("org.kde.plasmashell", "/PlasmaShell", PlasmaShellIface::class.java).activateLauncherMenu() }
            .onFailure { log.warn("cannot open the launcher menu: ${it.message}") }
    }

    fun toggleShowDesktop() {
        if (!config.viewOnly) kwin.toggleShowDesktop()
    }

    /** A KDE global shortcut by component and name, e.g. ("kwin", "Overview"). */
    /** Raises the newest window of an application (by its desktop entry, else its name), e.g. after a notification tap. */
    fun raiseApp(desktopEntry: String, appName: String) {
        val id = desktopEntry.removeSuffix(".desktop")
        val hw = windows().filter { w ->
            !w.overlay && (id.isNotEmpty() && w.appId.removeSuffix(".desktop").equals(id, ignoreCase = true) ||
                appName.isNotEmpty() && w.appClass.equals(appName, ignoreCase = true))
        }.maxByOrNull { it.stack } ?: return
        if (hw.minimized) kwin.unminimize(hw.key) else kwin.activate(hw.key)
    }

    fun invokeShortcut(component: String, name: String) {
        if (config.viewOnly || !component.matches(Regex("[A-Za-z0-9_]+")) || name.isBlank()) return
        runCatching { kwin.remote("org.kde.kglobalaccel", "/component/$component", GlobalShortcutsIface::class.java).invokeShortcut(name) }
            .onFailure { log.warn("cannot invoke shortcut $component/$name: ${it.message}") }
    }

    private fun klipper() = kwin.remote("org.kde.klipper", "/klipper", KlipperIface::class.java)

    /** Clipboard operations, one at a time and in order. */
    val clipboardQueue: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "clipboard").apply { isDaemon = true } }

    /** The window with focus on the host (where shortcuts and pastes land). */
    private fun focusedWindow(): HostWindow? = synchronized(this) { byWid.values.firstOrNull { it.active && !it.virtual } }

    /** Copy/paste keys for the focused window: terminals use Ctrl+Shift+C/V (Ctrl+C interrupts). */
    private fun clipboardKeys(copy: Boolean): IntArray {
        val hw = focusedWindow()
        val terminal = hw != null &&
            (hw.kind == WindowKind.TERMINAL || TERMINAL_CLASSES.any { hw.appClass.contains(it, ignoreCase = true) })
        val letter = if (copy) KEY_C else KEY_V
        return if (terminal) intArrayOf(KEY_LEFTCTRL, KEY_LEFTSHIFT, letter) else intArrayOf(KEY_LEFTCTRL, letter)
    }

    /**
     * Send [c] the clipboard history (Plasma's Klipper), newest first; with [copyFirst], copy the
     * focused window's selection first.
     */
    fun clipboardRequest(c: ClientConnection, copyFirst: Boolean) {
        if (copyFirst && !config.viewOnly) {
            input.combo(*clipboardKeys(copy = true))
            Thread.sleep(250) // the application hands the selection to the clipboard asynchronously
        }
        val items = runCatching { klipper().getClipboardHistoryMenu() }
            .onFailure { log.warn("cannot read the clipboard: ${it.message}") }
            .getOrDefault(emptyList())
        c.send(Message.ClipboardHistory(items.take(CLIPBOARD_ITEMS).map { it.take(CLIPBOARD_ITEM_CHARS) }, copied = copyFirst))
    }

    /** Put [text] on the clipboard (null: keep it) and, with [paste], paste into the focused window. */
    fun clipboardSet(text: String?, paste: Boolean) {
        if (config.viewOnly) return
        if (text != null) {
            runCatching { klipper().setClipboardContents(text) }
                .onFailure { log.warn("cannot set the clipboard: ${it.message}") }
        }
        if (paste) {
            if (text != null) Thread.sleep(60)
            input.combo(*clipboardKeys(copy = false))
        }
    }

    fun clientGone(c: ClientConnection) {
        clients -= c
        audioStream.stop(c)
        usb.clientGone(c)
        for (wid in c.subscriptions.toList()) unsubscribe(c, wid)
        // Nothing may stay pressed: a drag, a held sidebar modifier, the game controller.
        input.reset()
        onStatusChanged()
    }

    fun subscribe(c: ClientConnection, wid: Int) {
        val hw = shownWindow(wid) ?: return
        c.subscriptions += wid
        when (hw.kind) {
            WindowKind.VIDEO -> video.subscribe(hw, c)
            WindowKind.TERMINAL -> terms.subscribe(hw, c)
            WindowKind.FILES -> files.subscribe(hw, c)
            WindowKind.WEB -> c.send(Message.WebOpen(wid, config.codeServerUrl))
            // Clients that cannot draw (Android before 12) get the same window as video.
            WindowKind.DRAWN -> if (c.hello.drawn) drawn.subscribe(hw, c) else video.subscribe(hw, c)
        }
    }

    fun unsubscribe(c: ClientConnection, wid: Int) {
        c.subscriptions -= wid
        video.unsubscribe(wid, c)
        terms.unsubscribe(wid, c)
        files.unsubscribe(wid, c)
        drawn.unsubscribe(wid, c)
    }

    private fun stopContent(hw: HostWindow) {
        video.stop(hw.wid)
        terms.stop(hw.wid)
        files.stop(hw.wid)
        drawn.stop(hw.wid)
    }

    fun windowCommand(msg: Message.WindowCommand) {
        // Commands for a window that just left the desktop would pull the laptop to its desktop.
        val hw = shownWindow(msg.wid) ?: return
        if (hw.virtual) {
            when (msg.action) {
                WindowAction.CLOSE -> terms.closeVirtual(hw)
                WindowAction.SET_GEOMETRY -> {
                    hw.frame = msg.rect
                    hw.client = msg.rect
                    broadcast(Message.WindowUpsert(hw.info()))
                }
                else -> {}
            }
            return
        }
        if (msg.action == WindowAction.TOGGLE_TEXT) {
            val kw = hw.kw ?: return
            synchronized(hw) {
                hw.termMode = if (hw.kind == WindowKind.TERMINAL) TermMode.VIDEO else TermMode.TEXT
                hw.lastTermProbe = 0
                hw.lastProbeCaption = null
                log.info("window ${hw.wid} '${hw.title}': show as ${hw.termMode.name.lowercase()}")
                update(hw, kw, created = false)
            }
            return
        }
        if (config.viewOnly) return
        when (msg.action) {
            WindowAction.ACTIVATE -> kwin.activate(hw.key)
            WindowAction.CLOSE -> kwin.close(hw.key)
            WindowAction.MINIMIZE -> kwin.minimize(hw.key)
            WindowAction.UNMINIMIZE -> kwin.unminimize(hw.key)
            WindowAction.TOGGLE_MAXIMIZE -> kwin.toggleMaximize(hw.key)
            WindowAction.SET_GEOMETRY -> kwin.setGeometry(hw.key, msg.rect)
            WindowAction.TOGGLE_TEXT -> {} // handled above
        }
    }

    fun hostName(): String =
        runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrDefault("host")

    companion object {
        val VSCODE_CLASSES = setOf("code", "code-oss", "com.microsoft.vscode", "vscodium", "code-url-handler")

        /** Window classes that copy/paste with Ctrl+Shift+C/V. */
        val TERMINAL_CLASSES = listOf(
            "konsole", "yakuake", "kitty", "alacritty", "foot", "wezterm", "xterm", "terminator", "tilix",
            "gnome-terminal", "ptyxis", "ghostty", "connpositor.terminal",
        )
        private const val RECONNECT_WINDOW_MS = 30_000L
        private const val CLIPBOARD_ITEMS = 30
        private const val CLIPBOARD_ITEM_CHARS = 256 * 1024
        private const val KEY_LEFTCTRL = 29
        private const val KEY_LEFTSHIFT = 42
        private const val KEY_C = 46
        private const val KEY_V = 47
    }
}
