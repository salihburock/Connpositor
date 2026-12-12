package dev.connpositor.host

import dev.connpositor.protocol.Json
import dev.connpositor.protocol.obj
import dev.connpositor.protocol.str
import dev.connpositor.protocol.int
import dev.connpositor.protocol.dbl
import dev.connpositor.protocol.bool
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.WindowInfo
import java.io.EOFException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.thread
import kotlin.math.abs

/** A top-level window of a Qt application running the Connpositor Qt plugin, as the plugin reports it. */
data class QtWindow(
    val id: Int,
    val title: String,
    val w: Int,
    val h: Int,
    val dpr: Double,
    /** normal, dialog, tool, popup, tooltip, splash. */
    val type: String,
    val visible: Boolean,
    /** Part of it is drawn on the GPU (QOpenGLWidget, QQuickWidget): it cannot be recorded. */
    val gpu: Boolean,
) {
    val popup get() = type == "popup" || type == "tooltip"
}

/**
 * DRAWN windows: Qt applications whose platform plugin (native/qt-platform) records what they draw.
 * Each such process listens on `$XDG_RUNTIME_DIR/connpositor/qt-<pid>.sock`; this service connects
 * when KWin shows a window of that process, matches the plugin's windows to KWin's, and relays the
 * recorded frames of subscribed windows to the devices showing them.
 */
class DrawnService(private val hub: Hub) {
    private val log = Log("drawn")
    private val apps = ConcurrentHashMap<Int, QtApp>()
    /** Processes whose socket could not be used (not to retry on every KWin event). */
    private val failed = ConcurrentHashMap<Int, Long>()
    private val sessions = ConcurrentHashMap<Int, DrawnSession>()
    /** The host is stopping: no new connections. */
    @Volatile private var stopped = false

    private fun runtimeDir(): Path =
        Path.of(System.getenv("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() } ?: System.getProperty("java.io.tmpdir"))

    fun socketPath(pid: Int): Path = runtimeDir().resolve("connpositor").resolve("qt-$pid.sock")

    private fun app(pid: Int): QtApp? {
        if (pid <= 0 || stopped) return null
        apps[pid]?.takeIf { it.alive }?.let { return it }
        val path = socketPath(pid)
        if (!Files.exists(path)) return null
        if (!Files.exists(Path.of("/proc/$pid"))) {
            runCatching { Files.deleteIfExists(path) } // left behind by a process that was killed
            return null
        }
        val lastFail = failed[pid]
        if (lastFail != null && System.currentTimeMillis() - lastFail < 5000) return null
        return synchronized(this) {
            if (stopped) return null
            apps[pid]?.takeIf { it.alive } ?: try {
                QtApp(pid, path).also {
                    apps[pid] = it
                    log.info("connected to the Qt plugin in process $pid")
                }
            } catch (e: Exception) {
                failed[pid] = System.currentTimeMillis()
                log.warn("cannot connect to the Qt plugin in process $pid: ${e.message}")
                null
            }
        }
    }

    /**
     * The plugin window that KWin window [w] shows, as `pid:id`, or null when the window cannot be
     * drawn (no plugin, GPU-drawn content, no match yet). A window keeps its match while the plugin
     * still has it, so a resize in progress (sizes briefly differ) does not switch it to video.
     */
    fun match(hw: HostWindow, w: dev.connpositor.host.KWinWindow): String? {
        if (w.layer == WindowInfo.LAYER_PANEL) return null
        val app = app(w.pid) ?: return null
        val current = hw.drawnKey?.takeIf { it.substringBefore(':') == w.pid.toString() }?.substringAfter(':')?.toIntOrNull()
        val taken = app.assigned.filter { it.value != hw.wid }.keys
        val best = pick(app.windows.values, taken, current, w.layer, w.caption, w.client.w, w.client.h) ?: run {
            app.assigned.entries.removeIf { it.value == hw.wid }
            return null
        }
        app.assigned.entries.removeIf { it.value == hw.wid }
        app.assigned[best.id] = hw.wid
        return "${w.pid}:${best.id}"
    }

    /** KWin closed [hw]: its plugin window may be matched to another one. */
    fun release(hw: HostWindow) {
        val key = hw.drawnKey ?: return
        apps[key.substringBefore(':').toIntOrNull() ?: return]?.assigned?.entries?.removeIf { it.value == hw.wid }
    }

    fun subscribe(hw: HostWindow, c: ClientConnection) {
        val key = hw.drawnKey ?: return
        val pid = key.substringBefore(':').toInt()
        val id = key.substringAfter(':').toInt()
        val app = app(pid) ?: return
        val session = sessions.compute(hw.wid) { _, s ->
            if (s != null && s.app === app && s.qtId == id) s else {
                s?.let { it.app.send('U', it.qtId) }
                DrawnSession(hw.wid, app, id)
            }
        }!!
        session.subscribers += c
        // A new device needs everything: the plugin repaints the whole window and sends its images again.
        app.send('S', id)
        log.info("wid=${hw.wid} '${hw.title}' drawn by process $pid (window $id)")
    }

    fun unsubscribe(wid: Int, c: ClientConnection) {
        val s = sessions[wid] ?: return
        s.subscribers -= c
        if (s.subscribers.isEmpty()) stop(wid)
    }

    fun stop(wid: Int) {
        val s = sessions.remove(wid) ?: return
        s.app.send('U', s.qtId)
    }

    /** A device lost frames (or lagged behind): repaint the whole window. */
    fun requestFull(wid: Int) {
        val s = sessions[wid] ?: return
        s.app.send('K', s.qtId)
    }

    private fun frame(app: QtApp, qtId: Int, full: Boolean, data: ByteArray) {
        val s = sessions.values.firstOrNull { it.app === app && it.qtId == qtId } ?: return
        val msg = Message.DrawFrame(s.wid, full, data)
        for (c in s.subscribers) c.send(msg)
    }

    private fun windowsChanged(app: QtApp) {
        hub.reclassify(app.pid)
    }

    private fun appGone(app: QtApp) {
        apps.remove(app.pid, app)
        for ((wid, s) in sessions) if (s.app === app) sessions.remove(wid)
        if (stopped) return
        // Looking at its windows again would connect again at once, and forever if the plugin keeps hanging up.
        failed[app.pid] = System.currentTimeMillis()
        hub.reclassify(app.pid)
    }

    /** A font file a drawn window uses; only font files are served. */
    fun font(c: ClientConnection, path: String) {
        val data = runCatching {
            val file = Path.of(path).toRealPath()
            val allowed = fontDirs().any { file.startsWith(it) } &&
                file.fileName.toString().substringAfterLast('.').lowercase() in FONT_EXTENSIONS &&
                Files.isRegularFile(file) && Files.size(file) < MAX_FONT
            if (allowed) Files.readAllBytes(file) else null
        }.getOrNull()
        if (data == null) log.warn("font not served: $path")
        c.send(Message.DrawFont(path, data ?: ByteArray(0)))
    }

    private fun fontDirs(): List<Path> = listOf(
        "/usr/share/fonts", "/usr/local/share/fonts", "/usr/lib/X11/fonts",
        Config.home(".local/share/fonts"), Config.home(".fonts"),
    ).mapNotNull { runCatching { Path.of(it).toRealPath() }.getOrNull() }

    fun stopAll() {
        synchronized(this) { stopped = true }
        for (wid in sessions.keys.toList()) stop(wid)
        for (a in apps.values) a.close()
        apps.clear()
    }

    private class DrawnSession(val wid: Int, val app: QtApp, val qtId: Int) {
        val subscribers = CopyOnWriteArraySet<ClientConnection>()
    }

    /** One connection to a plugin (protocol in native/qt-platform/server.cpp). */
    private inner class QtApp(val pid: Int, path: Path) {
        private val channel: SocketChannel = SocketChannel.open(StandardProtocolFamily.UNIX).apply {
            connect(UnixDomainSocketAddress.of(path))
        }
        val windows = ConcurrentHashMap<Int, QtWindow>()
        /** Plugin window id → host wid it is shown as. */
        val assigned = ConcurrentHashMap<Int, Int>()
        @Volatile var alive = true
            private set
        @Volatile var name = ""

        init {
            thread(name = "qt-plugin-$pid", isDaemon = true) { readLoop() }
        }

        fun send(type: Char, id: Int) {
            if (!alive) return
            val buf = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(5).put(type.code.toByte()).putInt(id).flip()
            try {
                synchronized(channel) { while (buf.hasRemaining()) channel.write(buf) }
            } catch (e: Exception) {
                shutdown("write failed: ${e.message}")
            }
        }

        private fun readFully(buf: ByteBuffer) {
            while (buf.hasRemaining()) if (channel.read(buf) < 0) throw EOFException()
            buf.flip()
        }

        private fun readLoop() {
            try {
                val header = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
                while (alive) {
                    header.clear()
                    readFully(header)
                    val len = header.getInt()
                    val type = header.get().toInt().toChar()
                    if (len < 1 || len > 256 * 1024 * 1024) throw IllegalStateException("bad frame length $len")
                    val body = ByteBuffer.allocate(len - 1).order(ByteOrder.LITTLE_ENDIAN)
                    readFully(body)
                    when (type) {
                        'H' -> {
                            val o = Json.parse(String(body.array(), Charsets.UTF_8)).obj()
                            name = o.str("app")
                            log.info("process $pid is '$name' (Qt ${o.str("qt")})")
                        }
                        'W' -> {
                            val o = Json.parse(String(body.array(), Charsets.UTF_8)).obj()
                            val w = QtWindow(
                                o.int("id"), o.str("title"), o.int("w"), o.int("h"), o.dbl("dpr"), o.str("type"),
                                o.bool("visible"), o.bool("gpu"),
                            )
                            val old = windows.put(w.id, w)
                            if (w.gpu && old?.gpu != true) log.info("$name window ${w.id} draws on the GPU: shown as video")
                            windowsChanged(this)
                        }
                        'X' -> {
                            val id = body.getInt()
                            windows.remove(id)
                            assigned.remove(id)
                            windowsChanged(this)
                        }
                        'F' -> {
                            val id = body.getInt()
                            val full = body.get().toInt() != 0
                            val data = ByteArray(body.remaining()).also { body.get(it) }
                            frame(this, id, full, data)
                        }
                    }
                }
            } catch (_: EOFException) {
                shutdown("closed")
            } catch (e: Exception) {
                shutdown("read failed: ${e.message}")
            }
        }

        fun close() = shutdown("host stopping")

        private fun shutdown(why: String) {
            if (!alive) return
            alive = false
            log.info("Qt plugin in process $pid: $why")
            runCatching { channel.close() }
            appGone(this)
        }
    }

    companion object {
        /**
         * Which plugin window a KWin window (its [layer], [caption] and client size) shows, among
         * [windows] of its process; [taken] are matched to other KWin windows already, [current] is
         * this one's previous match (kept while the plugin still has it, sizes may lag in a resize).
         */
        fun pick(windows: Collection<QtWindow>, taken: Set<Int>, current: Int?, layer: Int, caption: String, w: Int, h: Int): QtWindow? {
            val candidates = windows.filter { it.visible && !it.gpu && it.popup == (layer == WindowInfo.LAYER_POPUP) && it.id !in taken }
            candidates.firstOrNull { it.id == current }?.let { return it }
            val sized = candidates.filter { abs(it.w - w) <= 2 && abs(it.h - h) <= 2 }
            return sized.firstOrNull { it.title.isNotEmpty() && caption.startsWith(it.title) }
                ?: sized.singleOrNull { it.title.isEmpty() || layer == WindowInfo.LAYER_POPUP }
                ?: sized.singleOrNull()
        }

        private val FONT_EXTENSIONS = setOf("ttf", "otf", "ttc", "otc", "pfb", "pfa", "woff", "woff2")
        private const val MAX_FONT = 64L * 1024 * 1024
    }
}

/**
 * The Qt plugin's recorder only loads into the Qt version it was built for (it uses Qt's private
 * API); after a Qt update applications fall back to Qt's own Wayland plugin. This rebuilds it from
 * the sources install-host.sh keeps, at start and then hourly.
 */
object QtPluginBuild {
    private val log = Log("qt-plugin")

    fun watch() {
        thread(name = "qt-plugin-build", isDaemon = true) {
            while (true) {
                runCatching { check() }.onFailure { log.warn("checking the Qt plugin failed: ${it.message}") }
                Thread.sleep(3600_000)
            }
        }
    }

    private fun check() {
        val versionFile = Path.of(Config.home(".local/lib/connpositor/qt-recorder.version"))
        if (!Files.exists(versionFile)) return
        val built = Files.readString(versionFile).trim()
        val current = listOf(
            listOf("qmake6", "-query", "QT_VERSION"),
            listOf("qtpaths6", "--qt-query", "QT_VERSION"),
            listOf("/usr/lib/qt6/bin/qtpaths", "--qt-query", "QT_VERSION"),
        ).firstNotNullOfOrNull { cmd ->
            runCatching {
                val q = ProcessBuilder(cmd).redirectErrorStream(true).start()
                val out = q.inputStream.readBytes().toString(Charsets.UTF_8).trim()
                q.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
                out.takeIf { q.exitValue() == 0 && it.isNotEmpty() }
            }.getOrNull()
        } ?: return
        if (current.isEmpty() || current == built || !current.matches(Regex("[0-9.]+"))) return
        val script = Path.of(Config.home(".local/share/connpositor/qt-platform/build.sh"))
        if (!Files.isExecutable(script)) {
            log.warn("Qt is $current but the Qt plugin was built for $built; run tools/install-host.sh again")
            return
        }
        log.info("Qt was updated ($built -> $current): rebuilding the Qt plugin")
        val b = ProcessBuilder(script.toString()).redirectErrorStream(true).start()
        val output = b.inputStream.readBytes().toString(Charsets.UTF_8).trim()
        if (b.waitFor(20, java.util.concurrent.TimeUnit.MINUTES) && b.exitValue() == 0) {
            log.info("Qt plugin rebuilt for Qt $current; applications started from now on use it")
        } else {
            log.warn("rebuilding the Qt plugin failed: ${output.takeLast(400)}")
        }
    }
}
