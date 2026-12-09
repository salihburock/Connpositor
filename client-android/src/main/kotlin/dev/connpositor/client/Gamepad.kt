package dev.connpositor.client

import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.connpositor.protocol.GamepadButtons
import dev.connpositor.protocol.Message
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * The laptop's virtual game controller as seen from here. The on-screen controller and a physical
 * controller connected to this device both write into it; changes are sent as full states, at
 * most one per 8 ms. Main thread only.
 */
class GamepadState(private val conn: HostConnection) {
    private val main = Handler(Looper.getMainLooper())
    private var buttons = 0
    private var lx = 0f
    private var ly = 0f
    private var rx = 0f
    private var ry = 0f
    private var lt = 0f
    private var rt = 0f
    private var scheduled = false
    private var last: Message.Gamepad? = null

    fun button(bit: Int, pressed: Boolean) {
        buttons = if (pressed) buttons or bit else buttons and bit.inv()
        changed()
    }

    fun leftStick(x: Float, y: Float) { lx = x; ly = y; changed() }
    fun rightStick(x: Float, y: Float) { rx = x; ry = y; changed() }
    fun leftTrigger(v: Float) { lt = v; changed() }
    fun rightTrigger(v: Float) { rt = v; changed() }

    /** D-pad from a hat axis: replaces the four direction bits. */
    fun hat(x: Float, y: Float) {
        val dirs = GamepadButtons.UP or GamepadButtons.DOWN or GamepadButtons.LEFT or GamepadButtons.RIGHT
        var b = buttons and dirs.inv()
        if (x < -0.5f) b = b or GamepadButtons.LEFT
        if (x > 0.5f) b = b or GamepadButtons.RIGHT
        if (y < -0.5f) b = b or GamepadButtons.UP
        if (y > 0.5f) b = b or GamepadButtons.DOWN
        buttons = b
        changed()
    }

    /** Everything released (leaving the gamepad preset, disconnecting). */
    fun neutral() {
        buttons = 0; lx = 0f; ly = 0f; rx = 0f; ry = 0f; lt = 0f; rt = 0f
        changed()
    }

    private fun changed() {
        if (scheduled) return
        scheduled = true
        main.postDelayed(flush, 8)
    }

    private val flush = Runnable {
        scheduled = false
        val m = Message.Gamepad(buttons, lx, ly, rx, ry, lt, rt)
        // Nothing to say before the first real input (the laptop creates its controller on the first state).
        if (last == null && m == NEUTRAL) return@Runnable
        if (m != last) {
            last = m
            conn.send(m)
        }
    }

    private companion object {
        val NEUTRAL = Message.Gamepad(0, 0f, 0f, 0f, 0f, 0f, 0f)
    }
}

/** A game controller connected to this device (Bluetooth/USB), forwarded to [GamepadState]. */
object PhysicalGamepad {
    /** The sidebar setting "Forward a game controller". */
    @Volatile var enabled = true

    private val KEYS = mapOf(
        KeyEvent.KEYCODE_BUTTON_A to GamepadButtons.A, KeyEvent.KEYCODE_BUTTON_B to GamepadButtons.B,
        KeyEvent.KEYCODE_BUTTON_X to GamepadButtons.X, KeyEvent.KEYCODE_BUTTON_Y to GamepadButtons.Y,
        KeyEvent.KEYCODE_BUTTON_L1 to GamepadButtons.LB, KeyEvent.KEYCODE_BUTTON_R1 to GamepadButtons.RB,
        KeyEvent.KEYCODE_BUTTON_SELECT to GamepadButtons.VIEW, KeyEvent.KEYCODE_BUTTON_START to GamepadButtons.MENU,
        KeyEvent.KEYCODE_BUTTON_MODE to GamepadButtons.GUIDE, KeyEvent.KEYCODE_BUTTON_THUMBL to GamepadButtons.LS,
        KeyEvent.KEYCODE_BUTTON_THUMBR to GamepadButtons.RS,
        KeyEvent.KEYCODE_DPAD_UP to GamepadButtons.UP, KeyEvent.KEYCODE_DPAD_DOWN to GamepadButtons.DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT to GamepadButtons.LEFT, KeyEvent.KEYCODE_DPAD_RIGHT to GamepadButtons.RIGHT,
    )

    private fun fromController(device: InputDevice?): Boolean {
        val s = device?.sources ?: return false
        return s and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
            s and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK
    }

    /** Handles a controller's button; false for anything else (keyboards keep their arrow keys). */
    fun key(pad: GamepadState, e: KeyEvent): Boolean {
        if (!fromController(e.device)) return false
        val down = e.action == KeyEvent.ACTION_DOWN
        if (e.action != KeyEvent.ACTION_DOWN && e.action != KeyEvent.ACTION_UP) return true
        when (e.keyCode) {
            KeyEvent.KEYCODE_BUTTON_L2 -> pad.leftTrigger(if (down) 1f else 0f)
            KeyEvent.KEYCODE_BUTTON_R2 -> pad.rightTrigger(if (down) 1f else 0f)
            else -> {
                val bit = KEYS[e.keyCode] ?: return KeyEvent.isGamepadButton(e.keyCode)
                if (e.repeatCount == 0 || !down) pad.button(bit, down)
            }
        }
        return true
    }

    /** Sticks, triggers and hat of a controller; false for other motion (touch, mouse). */
    fun motion(pad: GamepadState, e: MotionEvent): Boolean {
        if (!e.isFromSource(InputDevice.SOURCE_JOYSTICK) || e.actionMasked != MotionEvent.ACTION_MOVE) return false
        fun axis(a: Int): Float {
            val v = e.getAxisValue(a)
            val flat = e.device?.getMotionRange(a, e.source)?.flat ?: 0f
            return if (abs(v) <= flat.coerceAtLeast(0.06f)) 0f else v
        }
        pad.leftStick(axis(MotionEvent.AXIS_X), axis(MotionEvent.AXIS_Y))
        // Xbox and most other controllers report the right stick as Z / RZ on Android.
        pad.rightStick(axis(MotionEvent.AXIS_Z), axis(MotionEvent.AXIS_RZ))
        pad.leftTrigger(maxOf(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE)))
        pad.rightTrigger(maxOf(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS)))
        pad.hat(e.getAxisValue(MotionEvent.AXIS_HAT_X), e.getAxisValue(MotionEvent.AXIS_HAT_Y))
        return true
    }
}

// ---------------------------------------------------------------- on-screen controller

private val PadFace = Color(0xFF2A2E32)
private val PadFacePressed = Color(0xFF3DAEE9)
private val PadLabel = Color(0xFFFCFCFC)

/** Left half: LT/LB, left stick, D-pad, View. Fills a sidebar. */
@Composable
fun GamepadLeftHalf(pad: GamepadState, width: Dp) {
    val stick = (width * 0.78f).coerceAtMost(150.dp)
    Column(
        Modifier.fillMaxSize().padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceEvenly,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PadButton("LT", Modifier.width(width * 0.4f).height(36.dp), RoundedCornerShape(10.dp)) { pad.leftTrigger(if (it) 1f else 0f) }
            PadButton("LB", Modifier.width(width * 0.4f).height(36.dp), RoundedCornerShape(10.dp)) { pad.button(GamepadButtons.LB, it) }
        }
        Stick(stick) { x, y -> pad.leftStick(x, y) }
        DPad((width * 0.7f).coerceAtMost(140.dp), pad)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PadButton("⧉", Modifier.size(40.dp), CircleShape) { pad.button(GamepadButtons.VIEW, it) }
            PadButton("L3", Modifier.size(40.dp), CircleShape) { pad.button(GamepadButtons.LS, it) }
        }
    }
}

/** Right half: RB/RT, A/B/X/Y, right stick, Menu and Guide. */
@Composable
fun GamepadRightHalf(pad: GamepadState, width: Dp) {
    val stick = (width * 0.78f).coerceAtMost(150.dp)
    Column(
        Modifier.fillMaxSize().padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceEvenly,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PadButton("RB", Modifier.width(width * 0.4f).height(36.dp), RoundedCornerShape(10.dp)) { pad.button(GamepadButtons.RB, it) }
            PadButton("RT", Modifier.width(width * 0.4f).height(36.dp), RoundedCornerShape(10.dp)) { pad.rightTrigger(if (it) 1f else 0f) }
        }
        FaceButtons((width * 0.78f).coerceAtMost(150.dp), pad)
        Stick(stick) { x, y -> pad.rightStick(x, y) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PadButton("R3", Modifier.size(40.dp), CircleShape) { pad.button(GamepadButtons.RS, it) }
            PadButton("Ⓧ", Modifier.size(40.dp), CircleShape) { pad.button(GamepadButtons.GUIDE, it) }
            PadButton("≡", Modifier.size(40.dp), CircleShape) { pad.button(GamepadButtons.MENU, it) }
        }
    }
}

/** A button that reports press and release (any finger; several buttons can be held at once). */
@Composable
private fun PadButton(
    label: String,
    modifier: Modifier,
    shape: androidx.compose.ui.graphics.Shape,
    color: Color = PadFace,
    onChange: (Boolean) -> Unit,
) {
    var pressed by remember { mutableStateOf(false) }
    Box(
        modifier
            .clip(shape)
            .background(if (pressed) PadFacePressed else color)
            .border(1.dp, Color(0x33FFFFFF), shape)
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown().consume()
                    pressed = true
                    onChange(true)
                    do {
                        val e = awaitPointerEvent()
                        e.changes.forEach { it.consume() }
                    } while (e.changes.any { it.pressed })
                    pressed = false
                    onChange(false)
                }
            },
        contentAlignment = Alignment.Center,
    ) { Text(label, color = PadLabel, fontSize = 14.sp) }
}

/** An analog stick: drag anywhere in the circle; it springs back when let go. */
@Composable
private fun Stick(size: Dp, onMove: (Float, Float) -> Unit) {
    var knob by remember { mutableStateOf(Offset.Zero) }
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(Color(0xFF1B1E21))
            .border(2.dp, Color(0xFF3B4045), CircleShape)
            .pointerInput(Unit) {
                val radius = this.size.width / 2f
                val center = Offset(radius, this.size.height / 2f)
                fun report(p: Offset) {
                    var v = (p - center) / radius
                    val len = hypot(v.x, v.y)
                    if (len > 1f) v /= len
                    knob = v
                    onMove(v.x, v.y)
                }
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    report(down.position)
                    while (true) {
                        val e = awaitPointerEvent()
                        val c = e.changes.firstOrNull { it.id == down.id } ?: break
                        c.consume()
                        if (!c.pressed) break
                        report(c.position)
                    }
                    knob = Offset.Zero
                    onMove(0f, 0f)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val knobSize = size * 0.42f
        val travel = (size - knobSize) / 2
        Box(
            Modifier
                .offset { IntOffset((knob.x * travel.toPx()).roundToInt(), (knob.y * travel.toPx()).roundToInt()) }
                .size(knobSize)
                .clip(CircleShape)
                .background(if (knob == Offset.Zero) Color(0xFF3B4045) else PadFacePressed),
        )
    }
}

/** D-pad: one finger rolls between directions (diagonals press two). */
@Composable
private fun DPad(size: Dp, pad: GamepadState) {
    var dirs by remember { mutableStateOf(0) }
    Box(
        Modifier
            .size(size)
            .pointerInput(Unit) {
                val c = Offset(this.size.width / 2f, this.size.height / 2f)
                val dead = this.size.width * 0.12f
                fun at(p: Offset): Int {
                    val d = p - c
                    var b = 0
                    if (d.x < -dead && abs(d.x) > abs(d.y) * 0.4f) b = b or GamepadButtons.LEFT
                    if (d.x > dead && abs(d.x) > abs(d.y) * 0.4f) b = b or GamepadButtons.RIGHT
                    if (d.y < -dead && abs(d.y) > abs(d.x) * 0.4f) b = b or GamepadButtons.UP
                    if (d.y > dead && abs(d.y) > abs(d.x) * 0.4f) b = b or GamepadButtons.DOWN
                    return b
                }
                fun set(b: Int) {
                    if (b == dirs) return
                    for (bit in listOf(GamepadButtons.UP, GamepadButtons.DOWN, GamepadButtons.LEFT, GamepadButtons.RIGHT)) {
                        if ((b and bit) != (dirs and bit)) pad.button(bit, b and bit != 0)
                    }
                    dirs = b
                }
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    set(at(down.position))
                    while (true) {
                        val e = awaitPointerEvent()
                        val ch = e.changes.firstOrNull { it.id == down.id } ?: break
                        ch.consume()
                        if (!ch.pressed) break
                        set(at(ch.position))
                    }
                    set(0)
                }
            },
    ) {
        val arm = size / 3
        @Composable
        fun cell(x: Int, y: Int, bit: Int, label: String) = Box(
            Modifier
                .offset(arm * x, arm * y)
                .size(arm)
                .clip(RoundedCornerShape(6.dp))
                .background(if (dirs and bit != 0) PadFacePressed else PadFace),
            contentAlignment = Alignment.Center,
        ) { Text(label, color = PadLabel, fontSize = 14.sp) }
        cell(1, 0, GamepadButtons.UP, "▲")
        cell(0, 1, GamepadButtons.LEFT, "◀")
        cell(2, 1, GamepadButtons.RIGHT, "▶")
        cell(1, 2, GamepadButtons.DOWN, "▼")
        Box(Modifier.offset(arm, arm).size(arm).background(PadFace))
    }
}

/** A, B, X, Y in the Xbox diamond and colours. */
@Composable
private fun FaceButtons(size: Dp, pad: GamepadState) {
    val b = size / 3
    Box(Modifier.size(size)) {
        @Composable
        fun face(x: Int, y: Int, label: String, color: Color, bit: Int) = Box(Modifier.offset(b * x, b * y)) {
            PadButton(label, Modifier.size(b), CircleShape, color = color) { pad.button(bit, it) }
        }
        face(1, 0, "Y", Color(0xFF8A7A1E), GamepadButtons.Y)
        face(0, 1, "X", Color(0xFF1E5A8A), GamepadButtons.X)
        face(2, 1, "B", Color(0xFF8A2A24), GamepadButtons.B)
        face(1, 2, "A", Color(0xFF2E7A2E), GamepadButtons.A)
    }
}
