package dev.connpositor.host

import dev.connpositor.protocol.Json
import dev.connpositor.protocol.obj
import dev.connpositor.protocol.str
import dev.connpositor.protocol.int
import dev.connpositor.protocol.dbl
import dev.connpositor.protocol.bool
import dev.connpositor.protocol.Rect
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.messages.DBusSignal
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@DBusInterfaceName("dev.connpositor.Bridge")
interface BridgeIface : DBusInterface {
    fun event(json: String)
    fun nextCommand(): String
}

@DBusInterfaceName("org.kde.kwin.Scripting")
interface KWinScripting : DBusInterface {
    fun loadScript(filePath: String, pluginName: String): Int
    fun unloadScript(pluginName: String): Boolean
    fun isScriptLoaded(pluginName: String): Boolean
}

@DBusInterfaceName("org.kde.PlasmaShell")
interface PlasmaShellIface : DBusInterface {
    fun activateLauncherMenu()
}

/** Plasma's clipboard (Klipper, inside plasmashell): org.kde.klipper /klipper. */
@DBusInterfaceName("org.kde.klipper.klipper")
interface KlipperIface : DBusInterface {
    /** The history, newest first (full texts). */
    fun getClipboardHistoryMenu(): List<String>
    fun setClipboardContents(s: String)
}

/** One component of KDE's global shortcuts: org.kde.kglobalaccel /component/<name>. */
@DBusInterfaceName("org.kde.kglobalaccel.Component")
interface GlobalShortcutsIface : DBusInterface {
    fun invokeShortcut(shortcutName: String)
}

@DBusInterfaceName("org.kde.konsole.Session")
interface KonsoleSessionIface : DBusInterface {
    fun getAllDisplayedTextList(removeTrailingEmptyLines: Boolean): List<String>
    fun sendText(text: String)
    fun processId(): Int
}

@DBusInterfaceName("org.kde.kwin.Script")
interface KWinScript : DBusInterface {
    fun run()
}

/** Snapshot of one KWin window as reported by the bridge script. */
data class KWinWindow(
    val id: String,
    val cls: String,
    val desktopFile: String,
    val caption: String,
    val pid: Int,
    val frame: Rect,
    val client: Rect,
    val minimized: Boolean,
    val active: Boolean,
    val opacity: Float,
    val stack: Int,
    /** On the current virtual desktop and activity (scripts without the field: always). */
    val shown: Boolean = true,
    /** WindowInfo.LAYER_*: normal window, Plasma panel, or popup. */
    val layer: Int = 0,
    /** Hidden by KWin, e.g. an auto-hiding panel that is slid away. */
    val hidden: Boolean = false,
    /** Window operations state (keep above, fullscreen, what it allows…), see kwin-bridge.js info(). */
    val state: Map<String, Any?> = emptyMap(),
)

interface KWinListener {
    fun onScreen(width: Int, height: Int)
    fun onWindow(w: KWinWindow)
    fun onWindowRemoved(id: String)
    fun onStack(ids: List<String>)
    fun onDesktops(current: Int, names: List<String>)
}

/**
 * Talks to KWin: loads `kwin-bridge.js`, receives its events over D-Bus and
 * hands window commands to it through the long-polled `nextCommand` method.
 *
 * The script's polling loop ends for good when one call fails (KWin calls no callback on errors,
 * e.g. for a call that timed out while the laptop slept), and every window command and desktop
 * switch would then do nothing; a watchdog loads the script again when no call comes.
 */
class KWinBridge(
    private val listener: KWinListener,
    private val connect: () -> DBusConnection = {
        DBusConnectionBuilder.forSessionBus()
            .withShared(false)
            .receivingThreadConfig().withMethodCallThreadCount(4).connectionConfig()
            .build()
    },
    /** How long the script may go without asking for commands (it asks again within milliseconds). */
    private val stallMs: Long = 20_000,
) : BridgeIface, AutoCloseable {
    private val log = Log("kwin")
    private val commands = LinkedBlockingQueue<Map<String, Any?>>()
    private val events = Executors.newSingleThreadExecutor { Thread(it, "kwin-events").apply { isDaemon = true } }
    /** Per window, the (load, seq) of the newest event applied, as load shl 32 or seq. */
    private val lastSeq = HashMap<String, Long>()
    private lateinit var conn: DBusConnection
    private var scriptFile: Path? = null
    @Volatile private var closing = false

    private val watchdog = Executors.newSingleThreadScheduledExecutor { Thread(it, "kwin-watchdog").apply { isDaemon = true } }
    /** nextCommand calls in progress, and when one last started or ended (System.nanoTime). */
    private val polling = AtomicInteger()
    @Volatile private var lastPoll = System.nanoTime()
    private var loads = 0
    private var lastLoad = 0L

    override fun getObjectPath() = PATH

    /** A proxy for another service's object on the session bus (e.g. a Konsole session). */
    fun <T : DBusInterface> remote(bus: String, path: String, iface: Class<T>): T = conn.getRemoteObject(bus, path, iface)

    /** Subscribes to a D-Bus signal on the session bus; close the result to unsubscribe. */
    fun <T : DBusSignal> onSignal(type: Class<T>, handler: (T) -> Unit): AutoCloseable =
        conn.addSigHandler(type) { handler(it) }

    fun start() {
        conn = connect()
        try {
            conn.requestBusName(BUS)
        } catch (e: org.freedesktop.dbus.exceptions.DBusException) {
            conn.close()
            // Checked before touching KWin, so the running instance keeps its bridge script.
            throw StartupException("another connpositor-host is already running (D-Bus name $BUS is taken)")
        }
        conn.exportObject(PATH, this)
        loadScript()
        watchdog.scheduleWithFixedDelay({ runCatching { checkScript() } }, 1, 1, TimeUnit.SECONDS)
    }

    @Synchronized
    private fun loadScript() {
        val n = ++loads
        // Tried at most every 10 s, and the new script gets its time to start asking.
        lastLoad = System.nanoTime()
        lastPoll = lastLoad
        val text = javaClass.getResourceAsStream("/dev/connpositor/host/kwin-bridge.js")!!.use { it.readBytes().toString(Charsets.UTF_8) }
        check("const LOAD = 0;" in text)
        val script = scriptFile ?: Files.createTempFile("connpositor-kwin-bridge", ".js").also { scriptFile = it }
        Files.writeString(script, text.replace("const LOAD = 0;", "const LOAD = $n;"))

        val scripting = conn.getRemoteObject("org.kde.KWin", "/Scripting", KWinScripting::class.java)
        if (scripting.isScriptLoaded(PLUGIN)) scripting.unloadScript(PLUGIN)
        val id = scripting.loadScript(script.toString(), PLUGIN)
        conn.getRemoteObject("org.kde.KWin", "/Scripting/Script$id", KWinScript::class.java).run()
        log.info("bridge script loaded (id $id)")
    }

    /** Loads the script again when its polling loop ended (soon when a command is waiting for it). */
    private fun checkScript() {
        if (closing || polling.get() > 0) return
        val now = System.nanoTime()
        val idleMs = (now - lastPoll) / 1_000_000
        val limit = if (commands.isEmpty()) stallMs else minOf(stallMs, 3_000)
        if (idleMs < limit || (now - lastLoad) / 1_000_000 < minOf(stallMs, 10_000)) return
        log.warn("the KWin script stopped asking for commands ${idleMs / 1000} s ago (a call failed, e.g. while the laptop slept): loading it again")
        try {
            loadScript()
        } catch (e: Exception) {
            log.warn("could not load the KWin script again: ${e.message}")
        }
    }

    // ------------------------------------------------------------ commands to KWin

    fun activate(id: String) = command("activate", id)
    fun close(id: String) = command("close", id)
    fun minimize(id: String) = command("minimize", id)
    fun unminimize(id: String) = command("unminimize", id)
    fun toggleMaximize(id: String) = command("maximize", id)
    fun refresh() = command("refresh", "")

    /** Plasma's "show desktop": minimise everything, or bring it back. */
    fun toggleShowDesktop() {
        commands.add(mapOf("op" to "showdesktop"))
    }

    /** Switch KWin to virtual desktop [index] (0-based, KWin's order). */
    fun setDesktop(index: Int) {
        commands.add(mapOf("op" to "desktop", "index" to index))
    }

    fun setGeometry(id: String, r: Rect) {
        // Drop queued geometry commands for the same window: only the latest matters.
        commands.removeIf { it["op"] == "geometry" && it["id"] == id }
        commands.add(mapOf("op" to "geometry", "id" to id, "x" to r.x, "y" to r.y, "w" to r.w, "h" to r.h))
    }

    /** A window operation of KWin's menu: [prop] is keepAbove, keepBelow, fullScreen, noBorder or onAllDesktops. */
    fun setWindowState(id: String, prop: String, value: Boolean) {
        commands.add(mapOf("op" to "set", "id" to id, "prop" to prop, "value" to value))
    }

    fun moveToDesktop(id: String, index: Int) {
        commands.add(mapOf("op" to "todesktop", "id" to id, "index" to index))
    }

    /** KWin's quick tiling: Left, Right, Top, Bottom, TopLeft, TopRight, BottomLeft or BottomRight. */
    fun quickTile(id: String, mode: String) {
        commands.add(mapOf("op" to "quicktile", "id" to id, "mode" to mode))
    }

    private fun command(op: String, id: String) {
        commands.add(mapOf("op" to op, "id" to id))
    }

    // ------------------------------------------------------------ D-Bus methods called by the script

    override fun nextCommand(): String {
        polling.incrementAndGet()
        lastPoll = System.nanoTime()
        try {
            if (closing) return ""
            val first = (try { commands.poll(15, TimeUnit.SECONDS) } catch (_: InterruptedException) { null }) ?: return ""
            if (closing) return ""
            val batch = mutableListOf(first)
            commands.drainTo(batch)
            return Json.write(batch)
        } finally {
            lastPoll = System.nanoTime()
            polling.decrementAndGet()
        }
    }

    override fun event(json: String) {
        events.execute {
            try {
                handle(Json.parse(json).obj())
            } catch (e: Exception) {
                log.warn("bad event: ${e.message}: $json")
            }
        }
    }

    private fun handle(e: Map<String, Any?>) {
        val seq = (e.int("load").toLong() shl 32) or e.int("seq").toLong()
        when (e.str("type")) {
            "screen" -> listener.onScreen(e.int("w"), e.int("h"))
            "upsert" -> {
                val id = e.str("id")
                if (seq < (lastSeq[id] ?: 0)) return
                lastSeq[id] = seq
                listener.onWindow(
                    KWinWindow(
                        id = id,
                        cls = e.str("cls"),
                        desktopFile = e.str("desktopFile"),
                        caption = e.str("caption"),
                        pid = e.int("pid"),
                        frame = e["frame"].obj().rect(),
                        client = e["client"].obj().rect(),
                        minimized = e.bool("minimized"),
                        active = e.bool("active"),
                        opacity = e.dbl("opacity").toFloat(),
                        stack = e.int("stack"),
                        shown = e["shown"] as? Boolean ?: true,
                        layer = e.int("layer"),
                        hidden = e.bool("hidden"),
                        state = e["state"].obj(),
                    ),
                )
            }
            "removed" -> {
                val id = e.str("id")
                lastSeq[id] = seq
                listener.onWindowRemoved(id)
            }
            "stack" -> listener.onStack((e["ids"] as? List<*>)?.map { it.toString() } ?: emptyList())
            "desktops" -> listener.onDesktops(e.int("current"), (e["names"] as? List<*>)?.map { it?.toString() ?: "" } ?: emptyList())
        }
    }

    private fun Map<String, Any?>.rect() = Rect(int("x"), int("y"), int("w"), int("h"))

    override fun close() {
        // Release a pending long-poll so its reply goes out before the connection closes.
        closing = true
        watchdog.shutdownNow()
        commands.add(mapOf("op" to "noop"))
        Thread.sleep(100)
        try {
            conn.getRemoteObject("org.kde.KWin", "/Scripting", KWinScripting::class.java).unloadScript(PLUGIN)
        } catch (e: Exception) {
            log.warn("unload failed: ${e.message}")
        }
        scriptFile?.let { Files.deleteIfExists(it) }
        runCatching { conn.close() }
        events.shutdownNow()
    }

    companion object {
        const val BUS = "dev.connpositor.Host"
        const val PATH = "/Bridge"
        const val PLUGIN = "connpositor-bridge"
    }
}
