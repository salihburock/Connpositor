package dev.connpositor.client

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.WindowAction
import dev.connpositor.protocol.WindowInfo

/**
 * Alt+Tab drawn by the app, so it shows at once (KWin's own switcher is a new window on the laptop,
 * which takes a second to reach the device as video). It behaves like KWin's: Alt+Tab and
 * Alt+Shift+Tab walk the windows of the current desktop, most recently used first; Alt+` only the
 * active application's; arrows move too, Esc cancels, releasing Alt (or Enter, or a tap) switches.
 *
 * Alt itself is held back until the next key: Alt+Tab never reaches the laptop (and its apps do not
 * see a lone Alt, which opens Firefox's menu bar), any other key sends the held Alt first, so Alt+F4
 * and the rest work as before. A lone Alt press and release still reaches the laptop.
 */
class TaskSwitcher(
    private val windows: () -> Collection<WindowInfo>,
    /** Whether the laptop has [code] pressed by this device (sent and not released). */
    private val downOnLaptop: (Int) -> Boolean,
) {
    var open by mutableStateOf(false)
        private set
    var items by mutableStateOf<List<WindowInfo>>(emptyList())
        private set
    var selected by mutableIntStateOf(0)
        private set

    /** The Alt press held back (null: none). */
    private var heldAlt: Message? = null
    private var altCode = 0
    /** Alt was used to switch: its release goes nowhere. */
    private var used = false
    /** Keys pressed on this device now (whatever happened to them). */
    private val deviceDown = HashSet<Int>()
    /** Window ids, most recently active first. */
    private val mru = ArrayList<Int>()

    /** The window list changed: keeps the most-recently-used order (the active window first). */
    fun windowsChanged(all: Collection<WindowInfo>) {
        val ids = all.mapTo(HashSet()) { it.wid }
        mru.retainAll(ids)
        all.firstOrNull { it.active }?.let { mru.remove(it.wid); mru.add(0, it.wid) }
        all.filter { it.wid !in mru }.sortedByDescending { it.stack }.forEach { mru.add(it.wid) }
    }

    /** What to send for [m]: nothing (held back or used here), [m], or the held Alt and then [m]. */
    fun process(m: Message): List<Message> {
        val (code, down) = when (m) {
            is Message.Key -> m.code to m.down
            is Message.GlobalKey -> m.code to m.down
            // Input that could combine with Alt (Alt+click, Alt+drag, typing): Alt goes first.
            // Movement alone (a hovering mouse or touchpad) does not.
            is Message.Pointer -> return if (m.action == dev.connpositor.protocol.PointerAction.MOVE || open) listOf(m) else flushed(m)
            is Message.ScreenPointer -> return if (m.action == dev.connpositor.protocol.PointerAction.MOVE || open) listOf(m) else flushed(m)
            is Message.Touch -> return if (m.action != dev.connpositor.protocol.TouchAction.DOWN || open) listOf(m) else flushed(m)
            is Message.Pen -> return if (m.flags and (Message.Pen.TIP or Message.Pen.BUTTON1 or Message.Pen.BUTTON2) == 0 || open) listOf(m) else flushed(m)
            is Message.Text, is Message.TermInput -> return if (open) listOf(m) else flushed(m)
            else -> return listOf(m)
        }
        if (down) deviceDown += code else deviceDown -= code
        if (open) return switching(m, code, down)
        if (heldAlt != null) return holding(m, code, down)
        if (down && code in ALTS && CTRLS.none(downOnLaptop) && METAS.none(downOnLaptop)) {
            heldAlt = m
            altCode = code
            used = false
            return emptyList()
        }
        // A release whose press never reached the laptop (an Alt used here, sent twice).
        if (!down && code in ALTS + SWITCH_KEYS && !downOnLaptop(code)) return emptyList()
        return listOf(m)
    }

    /** Alt is held back. */
    private fun holding(m: Message, code: Int, down: Boolean): List<Message> = when {
        code in ALTS && down -> emptyList() // auto-repeat, or the same Alt from another path
        code in ALTS && !down -> {
            val alt = heldAlt!!
            heldAlt = null
            // Alone: the laptop gets the press and release; after switching: nothing.
            if (used || code != altCode) emptyList() else listOf(alt, m)
        }
        down && (code == TAB || code == GRAVE) -> {
            start(sameApp = code == GRAVE, backwards = SHIFTS.any { it in deviceDown })
            emptyList()
        }
        code in SHIFTS -> listOf(m) // Alt+Shift+Tab: Shift alone is harmless on the laptop
        !down && (code == TAB || code == GRAVE || code == ESC || code == ENTER || code in ARROWS) && !downOnLaptop(code) -> emptyList()
        else -> flushed(m)
    }

    private fun switching(m: Message, code: Int, down: Boolean): List<Message> {
        if (!down) {
            if (code in ALTS) {
                // Releasing Alt switches.
                val out = commit()
                heldAlt = null
                return out
            }
            // Releases of keys pressed before the switcher opened still go to the laptop.
            return if (downOnLaptop(code)) listOf(m) else emptyList()
        }
        when (code) {
            TAB, GRAVE -> step(if (SHIFTS.any { it in deviceDown }) -1 else 1)
            LEFT, UP -> step(-1)
            RIGHT, DOWN -> step(1)
            ESC -> { open = false; used = true }
            ENTER -> return commit()
        }
        return emptyList()
    }

    private fun start(sameApp: Boolean, backwards: Boolean) {
        val all = windows().filter { !it.overlay && !it.virtual }.associateBy { it.wid }
        windowsChanged(all.values)
        var list = mru.mapNotNull { all[it] }
        if (sameApp) {
            val app = list.firstOrNull()?.let { it.appId.ifEmpty { it.appClass } }
            list = list.filter { it.appId.ifEmpty { it.appClass } == app }
        }
        if (list.isEmpty()) {
            used = true
            return
        }
        items = list
        selected = if (list.size == 1) 0 else if (backwards) list.size - 1 else 1
        open = true
        used = true
    }

    private fun step(by: Int) {
        if (items.isNotEmpty()) selected = Math.floorMod(selected + by, items.size)
    }

    /** Switches to the selected window (the switcher closes; Alt stays held back until released). */
    private fun commit(): List<Message> {
        if (!open) return emptyList()
        open = false
        val w = items.getOrNull(selected) ?: return emptyList()
        if (w.active && !w.minimized) return emptyList()
        return listOf(Message.WindowCommand(w.wid, if (w.minimized) WindowAction.UNMINIMIZE else WindowAction.ACTIVATE))
    }

    /** Whether the release of [code] matters here: the switcher is open, or Alt is held back. */
    fun wants(code: Int): Boolean = (open || heldAlt != null) && code in deviceDown

    /** A tap on item [index] of the open switcher: what to send. */
    fun pick(index: Int): List<Message> {
        if (!open) return emptyList()
        selected = index.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        return commit()
    }

    /** The held Alt goes to the laptop now, then [m]. */
    private fun flushed(m: Message): List<Message> {
        val alt = heldAlt ?: return listOf(m)
        heldAlt = null
        return listOf(alt, m)
    }

    /** The keyboard went away (the app lost focus): nothing stays open or held. */
    fun reset() {
        open = false
        heldAlt = null
        deviceDown.clear()
    }

    companion object {
        const val TAB = 15
        const val GRAVE = 41
        const val ESC = 1
        const val ENTER = 28
        const val UP = 103
        const val LEFT = 105
        const val RIGHT = 106
        const val DOWN = 108
        val ARROWS = setOf(UP, LEFT, RIGHT, DOWN)
        val ALTS = setOf(56, 100)
        val SHIFTS = setOf(42, 54)
        val CTRLS = setOf(29, 97)
        val METAS = setOf(125, 126)
        private val SWITCH_KEYS = setOf(TAB, GRAVE)
    }
}

/** The switcher's picture, over everything: the windows' icons and titles, the selected one marked. */
@Composable
fun TaskSwitcherOverlay(conn: HostConnection) {
    val s = conn.switcher
    if (!s.open) return
    val items = s.items
    val scroll = rememberScrollState()
    val itemPx = with(LocalDensity.current) { 112.dp.toPx() }
    LaunchedEffect(s.selected) { scroll.animateScrollTo(((s.selected - 1) * itemPx).toInt().coerceAtLeast(0)) }
    Box(Modifier.fillMaxSize().zIndex(5000f).testTag("task-switcher"), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 920.dp).padding(24.dp).clip(RoundedCornerShape(8.dp))
                .background(BreezeDark.window.copy(alpha = 0.96f)).border(1.dp, BreezeDark.border, RoundedCornerShape(8.dp))
                .padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.horizontalScroll(scroll), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items.forEachIndexed { i, w ->
                    val sel = i == s.selected
                    Column(
                        Modifier.size(104.dp, 104.dp).clip(RoundedCornerShape(6.dp))
                            .background(if (sel) BreezeDark.accent.copy(alpha = 0.25f) else BreezeDark.window)
                            .border(if (sel) 2.dp else 0.dp, if (sel) BreezeDark.accent else BreezeDark.window, RoundedCornerShape(6.dp))
                            .clickable { s.pick(i).forEach(conn::send) }
                            .padding(8.dp).testTag("switcher-item-${w.wid}"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                            HostIcon(conn, w.icon, 48.dp, fallback = w.title.take(1))
                        }
                        Text(
                            w.title, color = if (w.minimized) BreezeDark.dim else BreezeDark.text, fontSize = 11.sp, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, lineHeight = 13.sp,
                        )
                    }
                }
            }
            items.getOrNull(s.selected)?.let {
                Text(
                    it.title, color = BreezeDark.text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 10.dp).testTag("switcher-title"),
                )
            }
        }
    }
}
