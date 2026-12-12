package dev.connpositor.client

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * While the on-screen keyboard is up the desktop keeps its size and slides up instead: by default
 * just enough to show the typing line (a terminal's cursor row, else the bottom of the active
 * window) above the keyboard; the scrollbar beside it moves it anywhere in between.
 */
object KeyboardPan {
    /** Where the scrollbar put the desktop (0 = not moved, 1 = its bottom above the keyboard); null: follow the typing line. */
    var manual by mutableStateOf<Float?>(null)
}

/** The keyboard's height in tests (Robolectric shows no on-screen keyboard); null: the real one. */
object KeyboardInsets {
    var forTests by mutableStateOf<Int?>(null)
}

/** Where each terminal's cursor is, as a fraction of its rows (the bottom of its typing line). */
object TerminalCursor {
    val row = androidx.compose.runtime.mutableStateMapOf<Int, Float>()
}

/**
 * How far (px) the content moves up while the keyboard covers everything below [visibleBottom],
 * and the most it may move (enough to show the content's bottom, [contentBottom]): the slider's
 * [manual] fraction of that, or enough to show [typingY] [margin] above the keyboard.
 */
internal fun keyboardPan(typingY: Float?, contentBottom: Float, visibleBottom: Float, margin: Float, manual: Float?): Pair<Float, Float> {
    val max = (contentBottom - visibleBottom).coerceAtLeast(0f)
    val pan = manual?.let { it.coerceIn(0f, 1f) * max } ?: ((typingY ?: 0f) + margin - visibleBottom).coerceIn(0f, max)
    return pan to max
}

/**
 * The scrollbar for [KeyboardPan], from the top of the area to the keyboard: in the empty space
 * right of the content ([contentRight]) when there is room, else along the area's right edge.
 * Dragging moves the desktop; a double tap goes back to following the typing line.
 */
@Composable
internal fun KeyboardScrollbar(pan: Float, maxPan: Float, visibleBottom: Float, areaW: Float, contentRight: Float) {
    val density = LocalDensity.current
    val minW = with(density) { 28.dp.toPx() }
    val maxW = with(density) { 48.dp.toPx() }
    val inset = with(density) { 6.dp.toPx() }
    val room = areaW - contentRight
    val w = if (room >= minW) room.coerceAtMost(maxW) else minW
    val x = if (room >= minW) contentRight + (room - w) / 2 else areaW - w
    val trackH = (visibleBottom - 2 * inset).coerceAtLeast(1f)
    val thumbH = (trackH * visibleBottom / (visibleBottom + maxPan)).coerceIn(with(density) { 40.dp.toPx() }.coerceAtMost(trackH), trackH)
    val travel = (trackH - thumbH).coerceAtLeast(1f)
    val fraction = if (maxPan > 0f) (pan / maxPan).coerceIn(0f, 1f) else 0f
    val currentFraction by rememberUpdatedState(fraction)
    val currentTravel by rememberUpdatedState(travel)
    val currentThumb by rememberUpdatedState(thumbH)
    Box(
        Modifier.zIndex(2500f).offset { IntOffset(x.roundToInt(), inset.roundToInt()) }
            .size(with(density) { w.toDp() }, with(density) { trackH.toDp() })
            .clip(RoundedCornerShape(50)).background(Color(0xCC1C1F22))
            .pointerInput(Unit) {
                var lastTap = 0L
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    if (down.uptimeMillis - lastTap < 300) {
                        KeyboardPan.manual = null
                        lastTap = 0L
                    } else {
                        val start = currentFraction
                        var moved = false
                        while (true) {
                            val c = awaitPointerEvent().changes.firstOrNull() ?: break
                            if (!c.pressed) {
                                if (!moved) {
                                    // A tap: the thumb's middle goes there.
                                    lastTap = c.uptimeMillis
                                    KeyboardPan.manual = ((c.position.y - currentThumb / 2) / currentTravel).coerceIn(0f, 1f)
                                }
                                break
                            }
                            val dy = c.position.y - down.position.y
                            if (abs(dy) > viewConfiguration.touchSlop) moved = true
                            if (moved) KeyboardPan.manual = (start + dy / currentTravel).coerceIn(0f, 1f)
                            c.consume()
                        }
                    }
                }
            }
            .testTag("keyboard-scroll"),
    ) {
        Box(
            Modifier.offset { IntOffset(0, (travel * fraction).roundToInt()) }
                .size(with(density) { w.toDp() }, with(density) { thumbH.toDp() })
                .padding(5.dp).clip(RoundedCornerShape(50)).background(BreezeDark.accent.copy(alpha = 0.9f)),
        )
    }
}
