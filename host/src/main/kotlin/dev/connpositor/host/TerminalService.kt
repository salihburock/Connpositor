package dev.connpositor.host

import dev.connpositor.protocol.Message
import dev.connpositor.protocol.TermStyle
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit

/**
 * Native terminal windows. Two backends:
 *  - Konsole sessions of a Konsole process that runs the Connpositor plugin (any session, as is);
 *    the window's terminal key is `konsole:<pid>:<session id>`.
 *  - tmux sessions on the Connpositor socket: Konsole windows whose shell is a client of it, and
 *    terminals the tablet opened for itself ("virtual" windows); the key is the tmux session name.
 */
class TerminalService(private val hub: Hub) {
    private val log = Log("term")
    private val tmux = Tmux(hub.config.tmuxSocket)
    private val sessions = HashMap<Int, TermSession>()
    /** Konsole profile per wid, learned while mapping Konsole windows. */
    private val profiles = ConcurrentHashMap<Int, String>()
    private var nextTab = 1
    /** Ctrl+Alt+T and the other global shortcuts typed in a terminal view go to Plasma, as on the laptop. */
    private val shortcuts = TerminalShortcuts(GlobalShortcutLookup(hub.kwin)::isGlobal) { hub.input.combo(*it) }

    fun sessionExists(name: String): Boolean {
        konsoleKey(name)?.let { (pid, _) -> return KonsolePlugins.hasPlugin(pid) }
        konsoleTextKey(name)?.let { (pid, _) -> return isKonsole(pid) }
        return tmux.hasSession(name)
    }

    private fun isKonsole(pid: Int) = runCatching { Files.readString(Path.of("/proc/$pid/comm")).trim() == "konsole" }.getOrDefault(false)

    /**
     * The terminal shown by a Konsole window: its current session through the Konsole plugin, or
     * the tmux session its shell is attached to. Otherwise, with [allowText], the session's plain
     * text over Konsole's D-Bus API (`konsole-text:<pid>:<id>`); else null (the window stays video).
     */
    fun findSessionForKonsole(kw: KWinWindow, allowText: Boolean = false): String? {
        val plugin = KonsolePlugins.hasPlugin(kw.pid)
        val tmuxByPid by lazy {
            tmux.run("list-clients", "-F", "#{client_pid} #{session_name}")?.lines()?.mapNotNull { line ->
                val parts = line.trim().split(' ', limit = 2)
                parts.getOrNull(0)?.toIntOrNull()?.let { it to (parts.getOrNull(1) ?: return@mapNotNull null) }
            }?.toMap() ?: emptyMap()
        }
        if (!plugin && !allowText && tmuxByPid.isEmpty()) return null

        val service = "org.kde.konsole-${kw.pid}"
        val windows = qdbus(service)?.lines()?.filter { WINDOW_PATH.matches(it.trim()) } ?: return null
        data class Candidate(val key: String, val title: String, val profile: String)
        val candidates = windows.mapNotNull { win ->
            val current = qdbus(service, win.trim(), "org.kde.konsole.Window.currentSession")?.trim()?.toIntOrNull()
                ?: return@mapNotNull null
            val path = "/Sessions/$current"
            val key = if (plugin) {
                "konsole:${kw.pid}:$current"
            } else {
                val pid = qdbus(service, path, "org.kde.konsole.Session.processId")?.trim()?.toIntOrNull() ?: return@mapNotNull null
                tmuxByPid[pid] ?: if (allowText) "konsole-text:${kw.pid}:$current" else return@mapNotNull null
            }
            val title = qdbus(service, path, "org.kde.konsole.Session.title", "1")?.trim() ?: ""
            val profile = qdbus(service, path, "org.kde.konsole.Session.profile")?.trim() ?: ""
            Candidate(key, title, profile)
        }
        val match = candidates.singleOrNull()
            ?: candidates.firstOrNull { it.title.isNotEmpty() && kw.caption.startsWith(it.title) }
            ?: return null
        hub.windows().firstOrNull { it.key == kw.id }?.let { profiles[it.wid] = match.profile }
        return match.key
    }

    fun subscribe(hw: HostWindow, c: ClientConnection) {
        val name = hw.termSession ?: return
        val session = synchronized(this) {
            sessions[hw.wid]?.takeIf { it.alive && it.key == name } ?: run {
                sessions.remove(hw.wid)?.close()
                val created = konsoleKey(name)?.let { (pid, id) -> KonsoleTermSession(hw, name, pid, id) }
                    ?: konsoleTextKey(name)?.let { (pid, id) -> KonsoleTextTermSession(hw, name, pid, id) }
                    ?: TmuxTermSession(hw, name)
                created.also { sessions[hw.wid] = it }
            }
        }
        session.add(c)
    }

    fun unsubscribe(wid: Int, c: ClientConnection) {
        val s = synchronized(this) { sessions[wid] } ?: return
        if (s.remove(c)) stop(wid)
    }

    fun stop(wid: Int) {
        synchronized(this) { sessions.remove(wid) }?.close()
    }

    fun stopAll() {
        val all = synchronized(this) { sessions.values.toList().also { sessions.clear() } }
        all.forEach { it.close() }
    }

    fun input(wid: Int, data: ByteArray) {
        val hw = hub.window(wid) ?: return
        if (hub.config.viewOnly && !hw.virtual) return
        if (!hub.config.viewOnly && shortcuts.handle(data)) return
        synchronized(this) { sessions[wid] }?.input(data)
    }

    fun resize(wid: Int, cols: Int, rows: Int) {
        val hw = hub.window(wid) ?: return
        // Mirrored Konsole terminals keep the size of the Konsole window; only client-owned ones resize.
        if (!hw.virtual) return
        synchronized(this) { sessions[wid] }?.resize(cols, rows)
    }

    fun newVirtual(c: ClientConnection, cols: Int, rows: Int) {
        var name: String
        do {
            name = "tab-${nextTab++}"
        } while (tmux.hasSession(name))
        val conf = Config.dir.resolve("tmux.conf")
        val args = mutableListOf<String>()
        if (Files.isRegularFile(conf)) args += listOf("-f", conf.toString())
        args += listOf("new-session", "-d", "-s", name, "-x", cols.coerceIn(20, 500).toString(), "-y", rows.coerceIn(5, 300).toString(), "-c", System.getProperty("user.home"))
        if (tmux.run(*args.toTypedArray()) == null) {
            c.send(Message.Error("could not start tmux session"))
            return
        }
        log.info("new virtual terminal $name ${cols}x$rows")
        hub.addVirtualTerminal(name, cols, rows)
    }

    fun closeVirtual(hw: HostWindow) {
        val name = hw.termSession ?: return
        tmux.run("kill-session", "-t", "=$name")
        if (synchronized(this) { sessions[hw.wid] } == null) hub.removeVirtual(hw)
    }

    fun font(c: ClientConnection, family: String) {
        val path = runCatching {
            val p = ProcessBuilder("fc-match", "-f", "%{file}", family).start()
            val out = p.inputStream.readBytes().toString(Charsets.UTF_8).trim()
            p.waitFor(2, TimeUnit.SECONDS)
            out
        }.getOrDefault("")
        val file = Path.of(path.ifEmpty { "/nonexistent" })
        val data = if (Files.isRegularFile(file) && Files.size(file) < 40_000_000) Files.readAllBytes(file) else ByteArray(0)
        log.info("font '$family' -> $path (${data.size} bytes)")
        c.send(Message.Font(family, data))
    }

    private fun style(hw: HostWindow, profile: String? = null): TermStyle =
        KonsoleStyle.load(profile?.takeIf { it.isNotBlank() } ?: profiles[hw.wid])

    /** A terminal shown to one or more clients. */
    private abstract inner class TermSession(val hw: HostWindow, val key: String) {
        protected val subscribers = CopyOnWriteArraySet<ClientConnection>()
        protected val ready = CopyOnWriteArraySet<ClientConnection>()
        abstract val alive: Boolean

        /** Send TermAttached and a full snapshot to [c], then live output. */
        abstract fun add(c: ClientConnection)
        abstract fun input(data: ByteArray)
        open fun resize(c: Int, r: Int) {}
        abstract fun close()

        /** Returns true when no subscriber is left. */
        fun remove(c: ClientConnection): Boolean {
            subscribers -= c
            ready -= c
            return subscribers.isEmpty()
        }

        protected fun ended(what: String) {
            log.info("$what closed")
            for (c in subscribers) c.send(Message.TermClosed(hw.wid))
            synchronized(this@TerminalService) { if (sessions[hw.wid] === this) sessions.remove(hw.wid) }
        }
    }

    /** A Konsole session mirrored through the Konsole plugin. */
    private inner class KonsoleTermSession(hw: HostWindow, key: String, pid: Int, private val id: Int) :
        TermSession(hw, key), KonsoleSessionListener {
        private val conn = KonsolePlugins.connection(pid)
        @Volatile private var open = conn != null
        /** The session's colour scheme, to show colours as Konsole does (see [KonsoleSgr]). */
        @Volatile private var colors = KonsoleColors.BREEZE
        override val alive get() = open && conn?.alive == true

        override fun add(c: ClientConnection) {
            subscribers += c
            ready -= c
            // Each attach makes the plugin send a fresh snapshot; earlier subscribers simply repaint.
            if (conn != null) conn.attach(id, this) else c.send(Message.TermClosed(hw.wid))
        }

        override fun attached(cols: Int, rows: Int, title: String, profile: String) {
            val st = style(hw, profile)
            colors = runCatching { KonsoleStyle.colors(profile.takeIf { it.isNotBlank() } ?: profiles[hw.wid]) }.getOrDefault(KonsoleColors.BREEZE)
            for (c in subscribers) {
                c.send(Message.TermAttached(hw.wid, cols, rows, st))
                ready += c
            }
        }

        override fun output(data: ByteArray) {
            val msg = Message.TermOutput(hw.wid, KonsoleSgr.resolve(data, colors))
            for (c in ready) c.send(msg)
        }

        override fun closed() {
            if (!open) return
            open = false
            ended("Konsole session $key")
        }

        override fun input(data: ByteArray) {
            conn?.input(id, data)
        }

        override fun close() {
            open = false
            conn?.detach(id, this)
        }
    }

    /**
     * A Konsole session of a Konsole process without the plugin (started before it was installed):
     * its text, polled over Konsole's D-Bus API. No colours and no cursor (Konsole does not export
     * them), but readable and typeable without touching the Konsole window.
     */
    private inner class KonsoleTextTermSession(hw: HostWindow, key: String, pid: Int, id: Int) : TermSession(hw, key) {
        private val session: KonsoleSessionIface? = runCatching {
            hub.kwin.remote("org.kde.konsole-$pid", "/Sessions/$id", KonsoleSessionIface::class.java)
        }.getOrNull()
        @Volatile private var open = session != null
        override val alive get() = open
        private val newcomers = CopyOnWriteArraySet<ClientConnection>()
        private var cols = 0
        private var rows = 0
        private var shown: List<String> = emptyList()
        private var sizeCheckedAt = 0L
        private var tty: String? = null
        private val poller = java.util.concurrent.Executors.newSingleThreadScheduledExecutor {
            Thread(it, "konsole-text-${hw.wid}").apply { isDaemon = true }
        }

        init {
            poller.scheduleWithFixedDelay({ runCatching { poll() }.onFailure { failed(it) } }, 0, POLL_MS, TimeUnit.MILLISECONDS)
        }

        override fun add(c: ClientConnection) {
            subscribers += c
            ready -= c
            newcomers += c
        }

        private fun failed(e: Throwable) {
            if (!open) return
            log.info("Konsole session $key unavailable: ${e.message}")
            open = false
            poller.shutdown()
            ended("Konsole session $key")
        }

        /** Rows and columns of the session's terminal, read from its pty (stty works on any tty we own). */
        private fun ttySize(): Pair<Int, Int>? {
            val s = session ?: return null
            if (tty == null) {
                tty = runCatching { Files.readSymbolicLink(Path.of("/proc/${s.processId()}/fd/0")).toString() }
                    .getOrNull()?.takeIf { it.startsWith("/dev/pts/") }
            }
            val dev = tty ?: return null
            val p = ProcessBuilder("stty", "-F", dev, "size").redirectErrorStream(true).start()
            val out = p.inputStream.readBytes().toString(Charsets.UTF_8).trim().split(' ')
            p.waitFor(2, TimeUnit.SECONDS)
            val r = out.getOrNull(0)?.toIntOrNull() ?: return null
            val c = out.getOrNull(1)?.toIntOrNull() ?: return null
            return r to c
        }

        private fun poll() {
            val s = session ?: return
            if (subscribers.isEmpty()) return
            var lines = s.getAllDisplayedTextList(false)
            val now = System.currentTimeMillis()
            var resized = false
            if (cols == 0 || now - sizeCheckedAt > 2000) {
                sizeCheckedAt = now
                val (r, c) = ttySize() ?: (lines.size to maxOf(80, lines.maxOfOrNull { it.length } ?: 80))
                if (r != rows || c != cols) {
                    rows = r
                    cols = c
                    resized = true
                }
            }
            // The view can be taller than the terminal; its top lines are then scrollback.
            if (lines.size > rows) lines = lines.takeLast(rows)
            lines = lines.map { it.trimEnd() } + List((rows - lines.size).coerceAtLeast(0)) { "" }

            val fresh = if (resized) subscribers.toList() else newcomers.toList()
            if (fresh.isNotEmpty()) {
                newcomers.removeAll(fresh.toSet())
                val st = style(hw)
                val snapshot = buildString {
                    append("\u001b[?25l\u001b[0m\u001b[H\u001b[2J\u001b[3J")
                    append(lines.joinToString("\r\n"))
                }.toByteArray(Charsets.UTF_8)
                for (c in fresh) {
                    if (c !in subscribers) continue
                    c.send(Message.TermAttached(hw.wid, cols, rows, st))
                    c.send(Message.TermOutput(hw.wid, snapshot))
                    ready += c
                }
            }
            if (lines != shown && !resized) {
                val out = StringBuilder()
                for (r in lines.indices) {
                    if (lines[r] == shown.getOrNull(r)) continue
                    out.append("\u001b[").append(r + 1).append(";1H").append(lines[r]).append("\u001b[K")
                }
                if (out.isNotEmpty()) {
                    val msg = Message.TermOutput(hw.wid, out.toString().toByteArray(Charsets.UTF_8))
                    for (c in ready) if (c !in fresh) c.send(msg)
                }
            }
            shown = lines
        }

        /** Konsole refused input over D-Bus ("security sensitive DBus API" is off in its settings). */
        @Volatile private var dbusInputDenied = false

        override fun input(data: ByteArray) {
            val s = session ?: return
            if (!dbusInputDenied) {
                val error = runCatching { s.sendText(String(data, Charsets.UTF_8)) }.exceptionOrNull()
                if (error != null) {
                    if (error.message?.contains("Security sensitive", ignoreCase = true) != true) return failed(error)
                    dbusInputDenied = true
                    log.info(
                        "Konsole refuses D-Bus input for $key; typing through the keyboard instead (enable " +
                            "\"security sensitive DBus API\" in Konsole's settings to type without focusing the window)",
                    )
                }
            }
            if (dbusInputDenied) hub.input.typeIntoWindow(hw, data)
            // Show the echo without waiting for the next poll.
            if (!poller.isShutdown) runCatching { poller.schedule({ runCatching { poll() } }, 40, TimeUnit.MILLISECONDS) }
        }

        override fun close() {
            open = false
            poller.shutdownNow()
        }
    }

    /** A tmux session, through a tmux control-mode client. */
    private inner class TmuxTermSession(hw: HostWindow, private val session: String) : TermSession(hw, session) {
        @Volatile private var paneId: String? = null
        @Volatile private var cols = 0
        @Volatile private var rows = 0
        @Volatile private var requestedSize: Pair<Int, Int>? = null
        private val control = TmuxControl(tmux, session, ::onOutput, ::onNotification, ::onExit)
        override val alive get() = control.alive

        override fun add(c: ClientConnection) {
            subscribers += c
            snapshot(listOf(c))
        }

        /** Send TermAttached + a full-screen snapshot, then live output, to [targets]. */
        private fun snapshot(targets: List<ClientConnection>) {
            targets.forEach { ready -= it }
            control.command(
                "display-message -p -t '=$session:' " +
                    "'#{pane_id} #{pane_width} #{pane_height} #{cursor_x} #{cursor_y} #{cursor_flag}'",
            ).thenCompose { info ->
                val f = info.firstOrNull()?.split(' ') ?: emptyList()
                paneId = f.getOrNull(0)
                cols = f.getOrNull(1)?.toIntOrNull() ?: 80
                rows = f.getOrNull(2)?.toIntOrNull() ?: 24
                val cx = f.getOrNull(3)?.toIntOrNull() ?: 0
                val cy = f.getOrNull(4)?.toIntOrNull() ?: 0
                val cursorOn = f.getOrNull(5) != "0"
                control.command("capture-pane -p -e -t $paneId").thenApply { lines -> Triple(lines, cx to cy, cursorOn) }
            }.thenAccept { (lines, cursor, cursorOn) ->
                val st = style(hw)
                val screen = buildString {
                    append("\u001b[0m\u001b[H\u001b[2J")
                    append(lines.take(rows).joinToString("\r\n"))
                    append("\u001b[0m\u001b[${cursor.second + 1};${cursor.first + 1}H")
                    append(if (cursorOn) "\u001b[?25h" else "\u001b[?25l")
                }.toByteArray(Charsets.UTF_8)
                for (c in targets) {
                    if (c !in subscribers) continue
                    c.send(Message.TermAttached(hw.wid, cols, rows, st))
                    c.send(Message.TermOutput(hw.wid, screen))
                    ready += c
                }
            }.exceptionally { e ->
                log.warn("snapshot of $session failed: ${e.message}")
                null
            }
        }

        private fun onOutput(pane: String, data: ByteArray) {
            if (pane != paneId) return
            val msg = Message.TermOutput(hw.wid, data)
            for (c in ready) c.send(msg)
        }

        private fun onNotification(line: String) {
            if (line.startsWith("%layout-change") || line.startsWith("%window-pane-changed") ||
                line.startsWith("%session-window-changed")
            ) {
                // The pane changed size or another pane became active: resync everyone.
                snapshot(subscribers.toList())
            }
        }

        private fun onExit() {
            ended("session $session")
            if (hw.virtual && !tmux.hasSession(session)) hub.removeVirtual(hw)
        }

        override fun input(data: ByteArray) {
            val pane = paneId ?: return
            // send-keys -H takes hex bytes; keep each command short.
            for (chunk in data.toList().chunked(256)) {
                control.command("send-keys -t $pane -H " + chunk.joinToString(" ") { "%02x".format(it) })
            }
        }

        override fun resize(c: Int, r: Int) {
            val size = c.coerceIn(10, 500) to r.coerceIn(3, 300)
            if (size == requestedSize) return
            requestedSize = size
            control.command("refresh-client -C ${size.first},${size.second}")
        }

        override fun close() {
            control.close()
        }
    }

    companion object {
        private val WINDOW_PATH = Regex("^/Windows/\\d+$")
        private val KONSOLE_KEY = Regex("^konsole:(\\d+):(\\d+)$")
        private val KONSOLE_TEXT_KEY = Regex("^konsole-text:(\\d+):(\\d+)$")

        /** How often a plain-text Konsole session is read. */
        private const val POLL_MS = 200L

        /** (Konsole pid, session id) of a `konsole:<pid>:<id>` terminal key. */
        fun konsoleKey(name: String): Pair<Int, Int>? =
            KONSOLE_KEY.matchEntire(name)?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }

        /** (Konsole pid, session id) of a `konsole-text:<pid>:<id>` terminal key. */
        fun konsoleTextKey(name: String): Pair<Int, Int>? =
            KONSOLE_TEXT_KEY.matchEntire(name)?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }

        fun qdbus(vararg args: String): String? = runCatching {
            val p = ProcessBuilder(listOf("qdbus6") + args).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
            if (!p.waitFor(2, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                null
            } else if (p.exitValue() == 0) out else null
        }.getOrNull()
    }
}
