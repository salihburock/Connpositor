package dev.connpositor.host

import dev.connpositor.protocol.Message
import dev.connpositor.protocol.PointerAction
import dev.connpositor.protocol.TouchAction
import dev.connpositor.protocol.WindowKind
import java.io.OutputStream
import kotlin.concurrent.thread
import kotlin.math.roundToInt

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
    private val keymap = HostKeymap { hub.kwin.remote("org.kde.keyboard", "/Layouts", KeyboardLayoutsIface::class.java) }
    /** Held while typing text, which may switch the keyboard layout for a moment: keys wait for it. */
    private val typing = Any()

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

    /** Windows that did not become active when asked, and when: they are not waited for again soon. */
    private val unfocusable = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    /**
     * Whether a click, touch or pen stroke at screen point ([x], [y]) may go to [hw]: it is (made)
     * the active window, or it does not take activation (some games and toolkits handle focus
     * themselves) but nothing covers that point on the laptop, so the input lands on it as a real
     * tap there would. Panels and popups never become active; input goes where they are.
     */
    private fun reaches(hw: HostWindow, x: Int, y: Int): Boolean {
        if (hw.overlay) return true
        val now = System.currentTimeMillis()
        val refused = unfocusable[hw.wid]?.let { now - it < UNFOCUSABLE_MS } == true
        if (!refused) {
            if (ensureActive(hw, quiet = true)) {
                unfocusable.remove(hw.wid)
                return true
            }
            unfocusable[hw.wid] = now
        }
        val covered = hub.windows().any { o ->
            o !== hw && o.shown && !o.minimized && o.stack > hw.stack &&
                x in o.frame.x until o.frame.x + o.frame.w && y in o.frame.y until o.frame.y + o.frame.h
        }
        when {
            covered -> log.warn("window ${hw.wid} did not become active and another one covers it there; input dropped")
            !refused -> log.info("window ${hw.wid} does not take activation; input goes to it where nothing covers it")
        }
        return !covered
    }

    private fun ensureActive(hw: HostWindow, quiet: Boolean = false): Boolean {
        if (hw.active && !hw.minimized) return true
        if (hw.minimized) hub.kwin.unminimize(hw.key) else hub.kwin.activate(hw.key)
        val deadline = System.currentTimeMillis() + 500
        while (!(hw.active && !hw.minimized) && System.currentTimeMillis() < deadline) Thread.sleep(5)
        if (!hw.active && !quiet) log.warn("window ${hw.wid} did not become active; input dropped")
        return hw.active && !hw.minimized
    }

    fun pointer(m: Message.Pointer) {
        val hw = target(m.wid) ?: return
        val (x, y) = toScreen(hw, m.x, m.y)
        when (m.action) {
            PointerAction.MOVE -> send("move $x $y")
            PointerAction.DOWN -> {
                // Panels and popups never become the active window; the click goes where they are.
                if (!reaches(hw, x, y)) return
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
                if (synchronized(activeTouches) { activeTouches.isEmpty() } && !reaches(hw, x, y)) return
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

    /** Whether the pen's tip is down, and whether the stroke it started is being dropped. */
    private var penTip = false
    private var penDropped = false

    /**
     * A pen sample, for the helper's drawing tablet (pressure and tilt reach drawing applications;
     * KWin turns the pen into pointer input for the others). A stroke activates its window first,
     * as a click does; a stroke on a window that did not become active is dropped whole.
     */
    fun pen(m: Message.Pen) {
        if (hub.config.viewOnly) return
        if (m.flags and Message.Pen.IN == 0) {
            penTip = false
            penDropped = false
            send("pen out")
            return
        }
        val hw = target(m.wid) ?: return
        val tip = m.flags and Message.Pen.TIP != 0
        val (x, y) = toScreen(hw, m.x, m.y)
        if (tip && !penTip) penDropped = !reaches(hw, x, y) || !revealPanel(hw)
        penTip = tip
        if (!tip) penDropped = false
        if (penDropped) return
        val pressure = if (tip) (m.pressure.coerceIn(0f, 1f) * 4095).roundToInt().coerceAtLeast(1) else 0
        val tx = m.tiltX.roundToInt().coerceIn(-64, 63)
        val ty = m.tiltY.roundToInt().coerceIn(-64, 63)
        send("pen $x $y $pressure $tx $ty ${m.flags and 0x1f}")
    }

    /**
     * The laptop's mouse moved like a touchpad (the device's trackpad): anywhere on the screen, with
     * no window activated first; a click goes to whatever is under the pointer, as with a real mouse.
     */
    fun screenPointer(m: Message.ScreenPointer) {
        if (hub.config.viewOnly) return
        screenPointerCommands(m, hub.screenW, hub.screenH).forEach(::send)
    }

    fun key(m: Message.Key) {
        val hw = target(m.wid) ?: return
        // Releases always go through so no key stays stuck; presses only reach the intended window.
        // Panels and popups never become the active window: keys typed while the tablet last
        // touched one go where the laptop's focus is (the window a taskbar click activated, the
        // launcher's search field), as on the laptop.
        if (m.down && !hw.overlay && !ensureActive(hw)) return
        synchronized(typing) { send("key ${m.code} ${if (m.down) 1 else 0}") }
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

    /**
     * Type terminal input bytes (UTF-8 text, control characters, common escape sequences) into a
     * native terminal window through the virtual keyboard, after making it active. Used for Konsole
     * sessions shown as plain text whose Konsole refuses input over D-Bus. Characters no layout of
     * the laptop has are dropped.
     */
    fun typeIntoWindow(hw: HostWindow, data: ByteArray) {
        if (hw.virtual || hub.config.viewOnly || hub.shownWindow(hw.wid) == null) return
        if (!ensureActive(hw)) return
        val text = String(data, Charsets.UTF_8)
        val taps = ArrayList<Tap>()
        val layouts = Layouts.now(keymap)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            val seq = ESCAPES.entries.firstOrNull { text.startsWith(it.key, i) }
            when {
                seq != null -> {
                    taps += Tap(seq.value)
                    i += seq.key.length
                    continue
                }
                ch == '\u001b' -> taps += Tap(KEY_ESC)
                ch.code in 1..26 && ch !in "\t\n\r\b" -> UsKeymap.lookup('a' + (ch.code - 1))?.let { taps += Tap(it.first, KEY_LEFTCTRL) }
                else -> charTap(text.codePointAt(i), layouts)?.let { taps += it }
            }
            i += Character.charCount(text.codePointAt(i))
        }
        play(taps, layouts.active)
    }

    fun text(m: Message.Text) {
        val hw = target(m.wid) ?: return
        if (!hw.overlay && !ensureActive(hw)) return // see key()
        val layouts = Layouts.now(keymap)
        play(m.text.codePoints().toArray().toList().mapNotNull { charTap(it, layouts) }, layouts.active)
    }

    /** A key press for typing: [code] with [mods] held, in keyboard layout [layout] (null: any). */
    private class Tap(val code: Int, vararg val mods: Int, val layout: Int? = null)

    /** The laptop's keyboard layouts and the active one, at the start of some typing. */
    private class Layouts(val list: List<Pair<String, String>>, val active: Int) {
        companion object {
            fun now(keymap: HostKeymap): Layouts {
                val list = keymap.layoutList() ?: listOf("us" to "")
                return Layouts(list, if (list.size > 1) keymap.activeLayout().coerceIn(0, list.size - 1) else 0)
            }
        }
    }

    /** How to type one character: a key of its own (Enter, Tab...) or as a layout of the laptop has it. */
    private fun charTap(cp: Int, layouts: Layouts): Tap? = when (cp) {
        '\r'.code, '\n'.code -> Tap(KEY_ENTER)
        '\t'.code -> Tap(KEY_TAB)
        0x7f, '\b'.code -> Tap(KEY_BACKSPACE)
        else -> keymap.strokes(cp, layouts.list, layouts.active).firstOrNull()?.let { s ->
            val mods = listOfNotNull(KEY_LEFTSHIFT.takeIf { s.shift }, KEY_RIGHTALT.takeIf { s.altGr }).toIntArray()
            Tap(s.code, *mods, layout = s.layout)
        } ?: run {
            log.debug("no key for U+${Integer.toHexString(cp)}")
            null
        }
    }

    /**
     * Press [taps] in order. A character of another layout than [active] is typed by switching to
     * that layout and back afterwards; the switch back waits until KWin has handled the keys (the
     * helper gives no acknowledgement), as it would otherwise read them with the wrong layout.
     */
    private fun play(taps: List<Tap>, active: Int) = synchronized(typing) {
        var current = active
        for (t in taps) {
            val want = t.layout ?: current
            if (want != current) {
                if (current != active) Thread.sleep(LAYOUT_SETTLE_MS)
                if (!keymap.setLayout(want)) continue
                current = want
            }
            t.mods.forEach { send("key $it 1") }
            send("key ${t.code} 1")
            send("key ${t.code} 0")
            t.mods.reversed().forEach { send("key $it 0") }
        }
        if (current != active) {
            Thread.sleep(LAYOUT_SETTLE_MS)
            keymap.setLayout(active)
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
        const val KEY_RIGHTALT = 100
        /** How long a window that refused activation is not asked again (each ask waits 500 ms). */
        const val UNFOCUSABLE_MS = 10_000L
        /** How long KWin gets for keys typed in a borrowed layout before the layout is switched back. */
        const val LAYOUT_SETTLE_MS = 60L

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

/** The input helper's commands for [m] on a screen of [sw] × [sh] pixels (see [InputService.screenPointer]). */
internal fun screenPointerCommands(m: Message.ScreenPointer, sw: Int, sh: Int): List<String> {
    val x = (m.x.coerceIn(0f, 1f) * (sw.coerceAtLeast(1) - 1)).roundToInt()
    val y = (m.y.coerceIn(0f, 1f) * (sh.coerceAtLeast(1) - 1)).roundToInt()
    // Only mouse buttons (left … task); anything else is a left click.
    val button = m.button.takeIf { it in 0x110..0x117 } ?: 0x110
    return listOf("move $x $y") + when (m.action) {
        PointerAction.DOWN -> listOf("btn $button 1")
        PointerAction.UP -> listOf("btn $button 0")
        PointerAction.SCROLL -> listOf("wheel ${(m.scrollY * 120).roundToInt()} ${(m.scrollX * 120).roundToInt()}")
        PointerAction.MOVE -> emptyList()
    }
}
