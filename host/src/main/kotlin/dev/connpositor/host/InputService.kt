package dev.connpositor.host

import dev.connpositor.protocol.Message
import dev.connpositor.protocol.PointerAction
import dev.connpositor.protocol.TouchAction
import dev.connpositor.protocol.WindowKind
import java.io.OutputStream
import kotlin.concurrent.thread

/**
 * Injects pointer, keyboard and touch input for video windows through the uinput helper.
 * Client coordinates are fractions of the window's client area; before the first event of
 * a gesture the target window is activated (and therefore raised) so input lands on it.
 */
class InputService(private val hub: Hub) {
    private val log = Log("input")
    private var process: Process? = null
    private var out: OutputStream? = null
    private var screen = 0 to 0
    private val activeTouches = HashSet<Int>()

    @Synchronized
    fun setScreen(w: Int, h: Int) {
        if (hub.config.viewOnly || w <= 0 || h <= 0 || screen == (w to h)) return
        close()
        screen = w to h
        try {
            val p = ProcessBuilder(hub.config.inputHelper).redirectErrorStream(true).start()
            process = p
            out = p.outputStream
            thread(name = "input-helper", isDaemon = true) {
                p.inputStream.bufferedReader().forEachLine { log.debug(it) }
            }
            send("init $w $h")
            log.info("virtual input devices for ${w}x$h")
        } catch (e: Exception) {
            log.warn("cannot start ${hub.config.inputHelper}: ${e.message}")
        }
    }

    @Synchronized
    private fun send(line: String) {
        val o = out ?: return
        try {
            o.write("$line\n".toByteArray())
            o.flush()
        } catch (e: Exception) {
            log.warn("input helper write failed: ${e.message}")
            out = null
        }
    }

    private fun target(wid: Int): HostWindow? {
        // Only windows on the current desktop: activating another one would switch desktops.
        val hw = hub.shownWindow(wid) ?: return null
        if (hw.virtual || hw.kind == WindowKind.TERMINAL || hub.config.viewOnly) return null
        return hw
    }

    private fun toScreen(hw: HostWindow, x: Float, y: Float): Pair<Int, Int> {
        val c = hw.visibleClient()
        return (c.x + x.coerceIn(0f, 1f) * (c.w - 1)).toInt() to (c.y + y.coerceIn(0f, 1f) * (c.h - 1)).toInt()
    }

    /**
     * Activate (and raise) the window and wait until KWin reports it active. Returns false if it
     * did not become active: the caller must then drop the event, otherwise clicks and keystrokes
     * would land in whatever window currently has focus.
     */
    /**
     * An auto-hiding Plasma panel is slid away on the laptop while the tablet still shows it; a click
     * there would land on whatever is behind it. Touch the screen edge it hides at (as a mouse would),
     * wait until KWin shows it, then let the click through.
     */
    private fun revealPanel(hw: HostWindow): Boolean {
        if (hw.layer != dev.connpositor.protocol.WindowInfo.LAYER_PANEL || !hw.hiddenOnHost) return true
        val f = hw.frame
        val sw = hub.screenW
        val sh = hub.screenH
        val cx = (f.x + f.w / 2).coerceIn(0, (sw - 1).coerceAtLeast(0))
        val cy = (f.y + f.h / 2).coerceIn(0, (sh - 1).coerceAtLeast(0))
        val edge = when {
            f.y + f.h >= sh - 2 -> cx to sh - 1
            f.y <= 1 -> cx to 0
            f.x <= 1 -> 0 to cy
            else -> sw - 1 to cy
        }
        val deadline = System.currentTimeMillis() + 1000
        var nudge = 0
        while (hw.hiddenOnHost && System.currentTimeMillis() < deadline) {
            // Small moves along the edge keep KWin's edge trigger fed.
            send("move ${(edge.first + nudge).coerceIn(0, sw - 1)} ${edge.second}")
            nudge = if (nudge == 0) 1 else 0
            Thread.sleep(25)
        }
        if (hw.hiddenOnHost) {
            log.warn("panel ${hw.wid} did not show; click dropped")
            return false
        }
        Thread.sleep(150) // let it finish sliding in
        return true
    }

    private fun ensureActive(hw: HostWindow): Boolean {
        if (hw.active && !hw.minimized) return true
        if (hw.minimized) hub.kwin.unminimize(hw.key) else hub.kwin.activate(hw.key)
        val deadline = System.currentTimeMillis() + 500
        while (!(hw.active && !hw.minimized) && System.currentTimeMillis() < deadline) Thread.sleep(5)
        if (!hw.active) log.warn("window ${hw.wid} did not become active; input dropped")
        return hw.active && !hw.minimized
    }

    fun pointer(m: Message.Pointer) {
        val hw = target(m.wid) ?: return
        val (x, y) = toScreen(hw, m.x, m.y)
        when (m.action) {
            PointerAction.MOVE -> send("move $x $y")
            PointerAction.DOWN -> {
                // Panels and popups never become the active window; the click goes where they are.
                if (!hw.overlay && !ensureActive(hw)) return
                if (!revealPanel(hw)) return
                send("move $x $y")
                send("btn ${m.button.takeIf { it != 0 } ?: BTN_LEFT} 1")
            }
            PointerAction.UP -> {
                send("move $x $y")
                send("btn ${m.button.takeIf { it != 0 } ?: BTN_LEFT} 0")
            }
            PointerAction.SCROLL -> {
                send("move $x $y")
                send("wheel ${(m.scrollY * 120).toInt()} ${(m.scrollX * 120).toInt()}")
            }
        }
    }

    fun touch(m: Message.Touch) {
        val hw = target(m.wid) ?: return
        val (x, y) = toScreen(hw, m.x, m.y)
        val slot = m.pointerId.coerceIn(0, 9)
        when (m.action) {
            TouchAction.DOWN -> {
                if (synchronized(activeTouches) { activeTouches.isEmpty() } && !hw.overlay && !ensureActive(hw)) return
                if (synchronized(activeTouches) { activeTouches.isEmpty() } && !revealPanel(hw)) return
                synchronized(activeTouches) { activeTouches += slot }
                send("touch $slot down $x $y")
            }
            TouchAction.MOVE -> if (synchronized(activeTouches) { slot in activeTouches }) send("touch $slot move $x $y")
            TouchAction.UP, TouchAction.CANCEL -> {
                synchronized(activeTouches) { activeTouches -= slot }
                send("touch $slot up")
            }
        }
    }

    fun key(m: Message.Key) {
        val hw = target(m.wid) ?: return
        // Releases always go through so no key stays stuck; presses only reach the intended window.
        if (m.down && !ensureActive(hw)) return
        send("key ${m.code} ${if (m.down) 1 else 0}")
    }

    /**
     * A key for whatever has focus on the host, without activating a window first: the tablet's
     * sidebar shortcuts and sticky modifiers (the window the user last touched is the active one).
     */
    fun globalKey(code: Int, down: Boolean) {
        if (hub.config.viewOnly || code !in 1..248) return
        send("key $code ${if (down) 1 else 0}")
    }

    /** Press [codes] in order, then release them in reverse: a keyboard shortcut. */
    fun combo(vararg codes: Int) {
        if (hub.config.viewOnly) return
        codes.forEach { send("key $it 1") }
        codes.reversed().forEach { send("key $it 0") }
    }

    /** The virtual game controller's state (the helper creates the pad on first use). */
    fun gamepad(m: Message.Gamepad) {
        if (hub.config.viewOnly) return
        fun stick(v: Float) = (v.coerceIn(-1f, 1f) * 32767).toInt()
        fun trigger(v: Float) = (v.coerceIn(0f, 1f) * 255).toInt()
        send("pad ${m.buttons and 0x7fff} ${stick(m.lx)} ${stick(m.ly)} ${stick(m.rx)} ${stick(m.ry)} ${trigger(m.lt)} ${trigger(m.rt)}")
    }

    /**
     * Release every key, button and touch and remove the game controller: a tablet disconnected,
     * possibly in the middle of a drag or with a sidebar modifier held.
     */
    fun reset() {
        synchronized(activeTouches) { activeTouches.clear() }
        send("reset")
    }

    /** Type text through the virtual keyboard, assuming the host's first layout is US. */
    /**
     * Type terminal input bytes (UTF-8 text, control characters, common escape sequences) into a
     * native terminal window through the virtual keyboard, after making it active. Used for Konsole
     * sessions shown as plain text whose Konsole refuses input over D-Bus. Characters without a key
     * on the US layout are dropped.
     */
    fun typeIntoWindow(hw: HostWindow, data: ByteArray) {
        if (hw.virtual || hub.config.viewOnly || hub.shownWindow(hw.wid) == null) return
        if (!ensureActive(hw)) return
        fun tap(code: Int, vararg mods: Int) {
            mods.forEach { send("key $it 1") }
            send("key $code 1")
            send("key $code 0")
            mods.reversed().forEach { send("key $it 0") }
        }
        val text = String(data, Charsets.UTF_8)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            val seq = ESCAPES.entries.firstOrNull { text.startsWith(it.key, i) }
            when {
                seq != null -> {
                    tap(seq.value)
                    i += seq.key.length
                    continue
                }
                ch == '\r' || ch == '\n' -> tap(KEY_ENTER)
                ch == '\t' -> tap(KEY_TAB)
                ch == '\u007f' || ch == '\b' -> tap(KEY_BACKSPACE)
                ch == '\u001b' -> tap(KEY_ESC)
                ch.code in 1..26 -> UsKeymap.lookup('a' + (ch.code - 1))?.let { tap(it.first, KEY_LEFTCTRL) }
                else -> UsKeymap.lookup(ch)?.let { (code, shift) -> if (shift) tap(code, KEY_LEFTSHIFT) else tap(code) }
                    ?: log.debug("no key for '$ch'")
            }
            i++
        }
    }

    fun text(m: Message.Text) {
        val hw = target(m.wid) ?: return
        if (!ensureActive(hw)) return
        for (ch in m.text) {
            val (code, shift) = UsKeymap.lookup(ch) ?: run {
                log.debug("no key for '${ch}'")
                null
            } ?: continue
            if (shift) send("key $KEY_LEFTSHIFT 1")
            send("key $code 1")
            send("key $code 0")
            if (shift) send("key $KEY_LEFTSHIFT 0")
        }
    }

    @Synchronized
    fun close() {
        runCatching { out?.close() }
        process?.let { p -> if (!p.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) p.destroy() }
        process = null
        out = null
        screen = 0 to 0
    }

    companion object {
        const val BTN_LEFT = 0x110
        const val KEY_LEFTSHIFT = 42
        const val KEY_LEFTCTRL = 29
        const val KEY_ENTER = 28
        const val KEY_TAB = 15
        const val KEY_BACKSPACE = 14
        const val KEY_ESC = 1

        /** Escape sequences a terminal client sends for special keys (normal and application mode). */
        private val ESCAPES = linkedMapOf(
            "\u001b[A" to 103, "\u001bOA" to 103, "\u001b[B" to 108, "\u001bOB" to 108,
            "\u001b[C" to 106, "\u001bOC" to 106, "\u001b[D" to 105, "\u001bOD" to 105,
            "\u001b[H" to 102, "\u001bOH" to 102, "\u001b[1~" to 102, "\u001b[F" to 107, "\u001bOF" to 107, "\u001b[4~" to 107,
            "\u001b[2~" to 110, "\u001b[3~" to 111, "\u001b[5~" to 104, "\u001b[6~" to 109,
        )
    }
}

/** Character → (evdev key code, needs shift) for a US QWERTY layout. */
object UsKeymap {
    private val map = HashMap<Char, Pair<Int, Boolean>>()

    init {
        val rows = listOf(
            "1234567890" to intArrayOf(2, 3, 4, 5, 6, 7, 8, 9, 10, 11),
            "qwertyuiop" to intArrayOf(16, 17, 18, 19, 20, 21, 22, 23, 24, 25),
            "asdfghjkl" to intArrayOf(30, 31, 32, 33, 34, 35, 36, 37, 38),
            "zxcvbnm" to intArrayOf(44, 45, 46, 47, 48, 49, 50),
        )
        for ((chars, codes) in rows) chars.forEachIndexed { i, c ->
            map[c] = codes[i] to false
            if (c.isLetter()) map[c.uppercaseChar()] = codes[i] to true
        }
        "!@#$%^&*()".forEachIndexed { i, c -> map[c] = rows[0].second[i] to true }
        val plain = mapOf(
            ' ' to 57, '\n' to 28, '\t' to 15, '-' to 12, '=' to 13, '[' to 26, ']' to 27, '\\' to 43,
            ';' to 39, '\'' to 40, '`' to 41, ',' to 51, '.' to 52, '/' to 53, '\b' to 14,
        )
        plain.forEach { (c, k) -> map[c] = k to false }
        val shifted = mapOf(
            '_' to 12, '+' to 13, '{' to 26, '}' to 27, '|' to 43, ':' to 39, '"' to 40, '~' to 41,
            '<' to 51, '>' to 52, '?' to 53,
        )
        shifted.forEach { (c, k) -> map[c] = k to true }
    }

    fun lookup(c: Char) = map[c]
}
