package dev.connpositor.host

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * KWin's window operations for the tablet's window menu and title bars: per window, whether it is
 * kept above or below, fullscreen, maximized, without border, asking for attention, a dialog of
 * which window, on which desktops, and what it allows (close, minimize, maximize, resize).
 *
 * Topic "windows": { "<wid>": { keepAbove, keepBelow, fullScreen, maximized (0 none, 1 vertical,
 * 2 horizontal, 3 full), noBorder, attention, modal, transientFor (wid or 0), skipTaskbar,
 * closeable, minimizable, maximizable, resizeable, fullScreenable, onAllDesktops, desktops } }.
 */
class WindowsTopic(private val hub: Hub) : ShellService.Topic {
    override val name = "windows"
    @Volatile private var publish: ((Map<String, Any?>) -> Unit)? = null
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "windows-topic").apply { isDaemon = true } }
    private var pending: ScheduledFuture<*>? = null

    override fun start(publish: (Map<String, Any?>) -> Unit) {
        this.publish = publish
        changed()
    }

    override fun stop() {
        timer.shutdownNow()
    }

    /** A window changed: publish once things settle (a drag sends many changes). */
    @Synchronized
    fun changed() {
        if (publish == null) return
        pending?.cancel(false)
        pending = timer.schedule({ runCatching { publish?.invoke(snapshot()) } }, 50, TimeUnit.MILLISECONDS)
    }

    fun snapshot(): Map<String, Any?> {
        val windows = hub.windows().filter { !it.virtual && it.kw != null }
        val byKey = windows.associateBy { it.key }
        return windows.associate { hw ->
            val st = hw.kw!!.state
            hw.wid.toString() to (st + ("transientFor" to (byKey[st["transientFor"] as? String]?.wid ?: 0)))
        }
    }

    override fun action(action: String, args: Map<String, Any?>) {
        val wid = (args["wid"] as? Number)?.toInt() ?: return
        val hw = hub.window(wid)?.takeIf { !it.virtual && it.kw != null } ?: return
        when (action) {
            "set" -> hub.kwin.setWindowState(hw.key, args["prop"] as? String ?: return, args["value"] == true)
            "toDesktop" -> hub.kwin.moveToDesktop(hw.key, (args["index"] as? Number)?.toInt() ?: return)
            "quickTile" -> hub.kwin.quickTile(hw.key, args["mode"] as? String ?: return)
        }
    }
}
