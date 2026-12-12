package dev.connpositor.client

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.PointerAction
import dev.connpositor.protocol.Rect
import kotlin.math.hypot

/** The laptop's pointer as this device's trackpad moves it (laptop pixels; shown on the desktop view). */
object VirtualPointer {
    var x by mutableFloatStateOf(-1f)
    var y by mutableFloatStateOf(-1f)
}

/**
 * A laptop touchpad's rules, without Android: one finger moves the pointer (faster moves go
 * further), a tap clicks, a two-finger tap right-clicks, two fingers scroll, and tap-then-press
 * holds the button while dragging. [send] gets the laptop mouse's messages (screen fractions).
 */
class Trackpad(private val screen: () -> Rect, private val send: (Message.ScreenPointer) -> Unit) {
    /** Laptop pixels per dp of finger movement at slow speed (see [fitTo]). */
    var gain = 4f

    /** A slow swipe across the whole trackpad ([widthDp] wide) goes three quarters across the screen. */
    fun fitTo(widthDp: Float) {
        if (widthDp > 0) gain = 0.75f * screen().w / widthDp
    }
    private var lastTapUp = 0L
    private var lastTapAt = Offset.Zero

    private fun pos(): Pair<Float, Float> {
        val s = screen()
        if (VirtualPointer.x < 0) {
            VirtualPointer.x = s.x + s.w / 2f
            VirtualPointer.y = s.y + s.h / 2f
        }
        return VirtualPointer.x to VirtualPointer.y
    }

    private fun message(action: PointerAction, button: Int = 0, sx: Float = 0f, sy: Float = 0f): Message.ScreenPointer {
        val s = screen()
        val (x, y) = pos()
        return Message.ScreenPointer(action, (x - s.x) / s.w.coerceAtLeast(1), (y - s.y) / s.h.coerceAtLeast(1), button, sx, sy)
    }

    /** One finger moved by [dx], [dy] dp in [ms]: faster moves go further (up to 3.5 times). */
    fun move(dx: Float, dy: Float, ms: Long) {
        val speed = hypot(dx, dy) / ms.coerceAtLeast(1)
        val accel = 1f + (speed * 1.5f).coerceAtMost(2.5f)
        val s = screen()
        val (x, y) = pos()
        VirtualPointer.x = (x + dx * gain * accel).coerceIn(s.x.toFloat(), (s.x + s.w - 1).toFloat())
        VirtualPointer.y = (y + dy * gain * accel).coerceIn(s.y.toFloat(), (s.y + s.h - 1).toFloat())
        send(message(PointerAction.MOVE))
    }

    fun click(button: Int) {
        send(message(PointerAction.DOWN, button))
        send(message(PointerAction.UP, button))
    }

    fun press(button: Int) = send(message(PointerAction.DOWN, button))
    fun release(button: Int) = send(message(PointerAction.UP, button))

    /** Two fingers moved by [dx], [dy] dp: scrolling, a notch per [notchDp]. */
    fun scroll(dx: Float, dy: Float, notchDp: Float = 24f) = send(message(PointerAction.SCROLL, 0, -dx / notchDp, dy / notchDp))

    /** Whether a finger going down at [at] (time [now]) is the second half of tap-and-drag. */
    fun dragStarts(now: Long, at: Offset, slop: Float): Boolean =
        now - lastTapUp < DOUBLE_TAP_MS && (at - lastTapAt).getDistance() < slop * 4

    fun tapped(now: Long, at: Offset) {
        lastTapUp = now
        lastTapAt = at
    }

    companion object {
        const val BTN_LEFT = 0x110
        const val BTN_RIGHT = 0x111
        const val BTN_MIDDLE = 0x112
        const val TAP_MS = 250L
        const val DOUBLE_TAP_MS = 300L
    }
}

/**
 * Height of the control deck in portrait ([w] × [h] available): the space left when [content] (the
 * laptop's screen, or the ⛶ window) fills the width, so the two together fill the height.
 */
internal fun deckHeight(mode: SidebarMode, w: Dp, h: Dp, content: Rect): Dp {
    if (mode == SidebarMode.OFF || w >= h) return 0.dp
    val cw = content.w.coerceAtLeast(1)
    val ch = content.h.coerceAtLeast(1)
    val free = h - w * (ch.toFloat() / cw)
    return when (mode) {
        SidebarMode.AUTO -> if (free >= DECK_MIN) free.coerceAtMost(h * 0.75f) else 0.dp
        SidebarMode.ALWAYS -> free.coerceIn(DECK_FORCED, h * 0.75f)
        SidebarMode.OFF -> 0.dp
    }
}

private val DECK_MIN = 170.dp
private val DECK_FORCED = 220.dp

/**
 * The portrait phone's control deck, in the space above the desktop: a trackpad for the laptop's
 * mouse, its three buttons, and the current preset's shortcut buttons.
 */
@Composable
fun ControlDeck(conn: HostConnection, preset: SidebarPreset, actions: SidebarActions, screen: Rect, modifier: Modifier = Modifier) {
    val currentScreen = remember { mutableStateOf(screen) }
    currentScreen.value = screen
    val pad = remember(conn) { Trackpad({ currentScreen.value }) { conn.send(it) } }
    Column(modifier.fillMaxWidth().background(BreezeDark.window).padding(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(
            Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(BreezeDark.windowAlt)
                .border(1.dp, BreezeDark.border, RoundedCornerShape(10.dp)).trackpad(pad) { actions.release(it) }.testTag("trackpad"),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "Tap: click · two fingers: scroll, tap for right-click\nthree fingers: ↑ Overview · ↓ desktop · ←→ switch desktop",
                color = BreezeDark.dim.copy(alpha = 0.6f), fontSize = 11.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
        Row(Modifier.fillMaxWidth().height(46.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((label, button) in listOf("Left" to Trackpad.BTN_LEFT, "Middle" to Trackpad.BTN_MIDDLE, "Right" to Trackpad.BTN_RIGHT)) {
                Box(
                    Modifier.weight(if (button == Trackpad.BTN_MIDDLE) 0.6f else 1f).fillMaxHeight().clip(RoundedCornerShape(8.dp))
                        .background(BreezeDark.windowAlt).border(1.dp, BreezeDark.border, RoundedCornerShape(8.dp))
                        .pointerInput(button) {
                            awaitEachGesture {
                                awaitFirstDown()
                                pad.press(button)
                                do {
                                    val e = awaitPointerEvent()
                                } while (e.changes.any { it.pressed })
                                pad.release(button)
                            }
                        }.testTag("mouse-$label"),
                    contentAlignment = Alignment.Center,
                ) { Text(label, color = BreezeDark.text, fontSize = 13.sp) }
            }
        }
        val buttons = if (preset.gamepad) emptyList() else preset.left + preset.right
        if (buttons.isNotEmpty()) Row(
            Modifier.fillMaxWidth().height(42.dp).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (b in buttons) {
                Box(
                    Modifier.widthIn(min = 52.dp).fillMaxHeight().clip(RoundedCornerShape(8.dp)).background(BreezeDark.windowAlt)
                        .border(1.dp, BreezeDark.border, RoundedCornerShape(8.dp))
                        .pointerInput(b.action) {
                            awaitEachGesture {
                                awaitFirstDown()
                                actions.press(b.action)
                                do {
                                    val e = awaitPointerEvent()
                                } while (e.changes.any { it.pressed })
                                actions.release(b.action)
                            }
                        }.padding(horizontal = 12.dp).testTag("deck-${b.label}"),
                    contentAlignment = Alignment.Center,
                ) { Text(b.label, color = BreezeDark.text, fontSize = 13.sp, maxLines = 1) }
            }
        }
    }
}

/** What a three-finger swipe on the trackpad does, as on Plasma's touchpad (an action spec, see [Actions]). */
internal fun threeFingerAction(dx: Float, dy: Float, threshold: Float): String? {
    if (maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) < threshold) return null
    return if (kotlin.math.abs(dy) > kotlin.math.abs(dx)) {
        if (dy < 0) "kde:kwin/Overview" else "do:show-desktop"
    } else {
        // Fingers to the left bring the desktop on the right, as in KWin.
        if (dx < 0) "do:desktop-next" else "do:desktop-prev"
    }
}

/**
 * A laptop touchpad on this area (see [Trackpad]); three-finger swipes run [gesture] with an action
 * spec from [threeFingerAction].
 */
private fun Modifier.trackpad(pad: Trackpad, gesture: (String) -> Unit): Modifier = pointerInput(pad) {
    val slop = viewConfiguration.touchSlop
    val swipe = 48.dp.toPx()
    awaitEachGesture {
        pad.fitTo(size.width / density)
        val first = awaitFirstDown()
        val start = first.uptimeMillis
        val dragging = pad.dragStarts(start, first.position, slop)
        if (dragging) pad.press(Trackpad.BTN_LEFT)
        var maxFingers = 1
        var moved = false
        var last = first.position
        var lastTime = start
        var lastTwo: Offset? = null
        var threeStart: Offset? = null
        var threeNow = Offset.Zero
        while (true) {
            val e = awaitPointerEvent()
            val down = e.changes.filter { it.pressed }
            if (down.isEmpty()) {
                val up = e.changes.first()
                if (dragging) pad.release(Trackpad.BTN_LEFT)
                if (maxFingers >= 3) {
                    threeStart?.let { s0 -> threeFingerAction(threeNow.x - s0.x, threeNow.y - s0.y, swipe)?.let(gesture) }
                } else if (!dragging && !moved && up.uptimeMillis - start < Trackpad.TAP_MS) {
                    pad.click(if (maxFingers >= 2) Trackpad.BTN_RIGHT else Trackpad.BTN_LEFT)
                    if (maxFingers == 1) pad.tapped(up.uptimeMillis, up.position)
                }
                break
            }
            maxFingers = maxOf(maxFingers, down.size)
            val center = Offset(down.map { it.position.x }.average().toFloat(), down.map { it.position.y }.average().toFloat())
            when {
                maxFingers >= 3 -> {
                    // A swipe, decided when the fingers lift; no pointer movement meanwhile.
                    if (down.size >= 3 && threeStart == null) threeStart = center
                    if (down.size >= 3) threeNow = center
                }
                down.size == 2 -> {
                    lastTwo?.let { prev ->
                        val d = center - prev
                        if (moved || d.getDistance() > 1f) {
                            moved = true
                            pad.scroll(d.x / density, d.y / density)
                        }
                    }
                    lastTwo = center
                }
                maxFingers == 1 -> {
                    val p = down.first()
                    val d = p.position - last
                    if (!moved && (p.position - first.position).getDistance() > slop) moved = true
                    if (moved) pad.move(d.x / density, d.y / density, p.uptimeMillis - lastTime)
                    last = p.position
                    lastTime = p.uptimeMillis
                }
                // One finger left of a two-finger touch (the other lifted first): nothing moves.
                else -> {}
            }
            e.changes.forEach { it.consume() }
        }
    }
}

/** A mouse pointer arrow, its tip at the top-left corner. */
@Composable
fun PointerArrow(modifier: Modifier = Modifier) {
    androidx.compose.foundation.Canvas(modifier.size(14.dp, 20.dp).testTag("virtual-pointer")) {
        val u = size.width / 14f
        val path = androidx.compose.ui.graphics.Path().apply {
            moveTo(0f, 0f); lineTo(0f, 17f * u); lineTo(4.5f * u, 13f * u); lineTo(7.5f * u, 19.5f * u)
            lineTo(10f * u, 18.5f * u); lineTo(7.2f * u, 12.2f * u); lineTo(13f * u, 12.2f * u); close()
        }
        drawPath(path, androidx.compose.ui.graphics.Color.White)
        drawPath(path, androidx.compose.ui.graphics.Color.Black, style = androidx.compose.ui.graphics.drawscope.Stroke(1.2f * u))
    }
}
