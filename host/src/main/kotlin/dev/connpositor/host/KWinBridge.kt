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
 */
class KWinBridge(private val listener: KWinListener) : BridgeIface, AutoCloseable {
    private val log = Log("kwin")
    private val commands = LinkedBlockingQueue<Map<String, Any?>>()
    private val events = Executors.newSingleThreadExecutor { Thread(it, "kwin-events").apply { isDaemon = true } }
    private val lastSeq = HashMap<String, Int>()
    private lateinit var conn: DBusConnection
    private var scriptFile: Path? = null
    @Volatile private var closing = false

    override fun getObjectPath() = PATH

    /** A proxy for another service's object on the session bus (e.g. a Konsole session). */
    fun <T : DBusInterface> remote(bus: String, path: String, iface: Class<T>): T = conn.getRemoteObject(bus, path, iface)

    /** Subscribes to a D-Bus signal on the session bus; close the result to unsubscribe. */
    fun <T : DBusSignal> onSignal(type: Class<T>, handler: (T) -> Unit): AutoCloseable =
        conn.addSigHandler(type) { handler(it) }

    fun start() {
        conn = DBusConnectionBuilder.forSessionBus()
            .withShared(false)
            .receivingThreadConfig().withMethodCallThreadCount(4).connectionConfig()
            .build()
        try {
            conn.requestBusName(BUS)
        } catch (e: org.freedesktop.dbus.exceptions.DBusException) {
            conn.close()
            // Checked before touching KWin, so the running instance keeps its bridge script.
            throw StartupException("another connpositor-host is already running (D-Bus name $BUS is taken)")
        }
        conn.exportObject(PATH, this)

        val script = Files.createTempFile("connpositor-kwin-bridge", ".js")
        javaClass.getResourceAsStream("/dev/connpositor/host/kwin-bridge.js")!!.use { Files.copy(it, script, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
        scriptFile = script

        val scripting = conn.getRemoteObject("org.kde.KWin", "/Scripting", KWinScripting::class.java)
        if (scripting.isScriptLoaded(PLUGIN)) scripting.unloadScript(PLUGIN)
        val id = scripting.loadScript(script.toString(), PLUGIN)
        conn.getRemoteObject("org.kde.KWin", "/Scripting/Script$id", KWinScript::class.java).run()
        log.info("bridge script loaded (id $id)")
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
        if (closing) return ""
        val first = (try { commands.poll(15, TimeUnit.SECONDS) } catch (_: InterruptedException) { null }) ?: return ""
        if (closing) return ""
        val batch = mutableListOf(first)
        commands.drainTo(batch)
        return Json.write(batch)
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
        val seq = e.int("seq")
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
