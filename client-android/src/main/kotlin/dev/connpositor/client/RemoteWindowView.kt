package dev.connpositor.client

import android.annotation.SuppressLint
import android.content.Context
import android.text.InputType
import android.view.GestureDetector
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.PointerAction
import dev.connpositor.protocol.TouchAction
import kotlin.math.hypot

/**
 * A host window shown on the tablet, whatever draws it (video, drawn): touch, mouse, stylus and
 * keyboard input go back to the host window as pointer, touch and key events.
 */
@SuppressLint("ViewConstructor")
abstract class RemoteWindowView(
    context: Context,
    protected val conn: HostConnection,
    protected val wid: Int,
    private val touchMode: () -> TouchMode,
) : FrameLayout(context) {
    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    // ------------------------------------------------------------ pointer & touch input

    private fun fx(x: Float) = (x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
    private fun fy(y: Float) = (y / height.coerceAtLeast(1)).coerceIn(0f, 1f)

    private fun pointer(action: PointerAction, x: Float, y: Float, button: Int = 0, sx: Float = 0f, sy: Float = 0f) {
        conn.send(Message.Pointer(wid, action, fx(x), fy(y), button, sx, sy))
    }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var twoFinger = false
    private var lastScrollY = 0f
    private var lastScrollX = 0f
    private var longPressed = false

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (twoFinger) return false
            pointer(PointerAction.DOWN, e.x, e.y, BTN_LEFT)
            pointer(PointerAction.UP, e.x, e.y, BTN_LEFT)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            pointer(PointerAction.DOWN, e.x, e.y, BTN_LEFT)
            pointer(PointerAction.UP, e.x, e.y, BTN_LEFT)
            return false
        }

        override fun onLongPress(e: MotionEvent) {
            if (dragging || twoFinger) return
            longPressed = true
            pointer(PointerAction.DOWN, e.x, e.y, BTN_RIGHT)
            pointer(PointerAction.UP, e.x, e.y, BTN_RIGHT)
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        requestFocus()
        if (penAsTablet && isPen(event)) return penEvent(event)
        // Mice, trackpads and styluses arrive as touch events while a button is pressed.
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) || event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
            return mouseEvent(event)
        }
        return if (touchMode() == TouchMode.DIRECT) directTouch(event) else pointerTouch(event)
    }

    private fun pointerTouch(event: MotionEvent): Boolean {
        gestures.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragging = false
                twoFinger = false
                longPressed = false
                pointer(PointerAction.MOVE, event.x, event.y)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (dragging) {
                    pointer(PointerAction.UP, event.x, event.y, BTN_LEFT)
                    dragging = false
                }
                twoFinger = true
                lastScrollX = avgX(event)
                lastScrollY = avgY(event)
            }
            MotionEvent.ACTION_MOVE -> {
                if (twoFinger && event.pointerCount >= 2) {
                    val x = avgX(event)
                    val y = avgY(event)
                    val step = 40f * resources.displayMetrics.density
                    val dy = (y - lastScrollY) / step
                    val dx = (x - lastScrollX) / step
                    if (kotlin.math.abs(dy) >= 0.1f || kotlin.math.abs(dx) >= 0.1f) {
                        pointer(PointerAction.SCROLL, x, y, 0, -dx, dy)
                        lastScrollX = x
                        lastScrollY = y
                    }
                } else if (!twoFinger && !longPressed) {
                    if (!dragging && hypot(event.x - downX, event.y - downY) > touchSlop) {
                        dragging = true
                        pointer(PointerAction.DOWN, downX, downY, BTN_LEFT)
                    }
                    if (dragging) pointer(PointerAction.MOVE, event.x, event.y)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) pointer(PointerAction.UP, event.x, event.y, BTN_LEFT)
                dragging = false
            }
        }
        return true
    }

    private fun avgX(e: MotionEvent) = (0 until e.pointerCount).map { e.getX(it) }.average().toFloat()
    private fun avgY(e: MotionEvent) = (0 until e.pointerCount).map { e.getY(it) }.average().toFloat()

    private fun directTouch(event: MotionEvent): Boolean {
        val idx = event.actionIndex
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN ->
                touch(event.getPointerId(idx), TouchAction.DOWN, event.getX(idx), event.getY(idx))
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP ->
                touch(event.getPointerId(idx), TouchAction.UP, event.getX(idx), event.getY(idx))
            MotionEvent.ACTION_CANCEL ->
                for (i in 0 until event.pointerCount) touch(event.getPointerId(i), TouchAction.CANCEL, 0f, 0f)
            MotionEvent.ACTION_MOVE ->
                for (i in 0 until event.pointerCount) touch(event.getPointerId(i), TouchAction.MOVE, event.getX(i), event.getY(i))
        }
        return true
    }

    private fun touch(id: Int, action: TouchAction, x: Float, y: Float) {
        conn.send(Message.Touch(wid, id, action, fx(x), fy(y)))
    }

    private var mouseButtons = 0

    private fun mouseEvent(event: MotionEvent): Boolean {
        val buttons = if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> MotionEvent.BUTTON_PRIMARY or
                    (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY).let { if (it != 0) MotionEvent.BUTTON_SECONDARY else 0 }
                else -> 0
            }
        } else event.buttonState
        val changed = buttons xor mouseButtons
        pointer(PointerAction.MOVE, event.x, event.y)
        for ((androidBtn, linuxBtn) in BUTTONS) {
            if (changed and androidBtn != 0) {
                pointer(if (buttons and androidBtn != 0) PointerAction.DOWN else PointerAction.UP, event.x, event.y, linuxBtn)
            }
        }
        mouseButtons = buttons
        return true
    }

    // ------------------------------------------------------------ pen (drawing tablet)

    private fun isPen(e: MotionEvent) =
        e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER

    /** "The pen left", sent a moment late: Android ends the hover just before the tip touches. */
    private val penLeft = Runnable { conn.send(Message.Pen(wid, 0f, 0f, 0f, 0f, 0f, 0)) }

    /**
     * A pen event as drawing-tablet samples (the batched ones between frames too, for smooth
     * strokes): position, pressure, tilt, side buttons, tip or eraser.
     */
    private fun penEvent(e: MotionEvent): Boolean {
        removeCallbacks(penLeft)
        val a = e.actionMasked
        if (a == MotionEvent.ACTION_HOVER_EXIT || a == MotionEvent.ACTION_CANCEL) {
            if (a == MotionEvent.ACTION_CANCEL) penLeft.run() else postDelayed(penLeft, 150)
            return true
        }
        var flags = Message.Pen.IN
        if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) flags = flags or Message.Pen.TIP
        if (e.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0) flags = flags or Message.Pen.BUTTON1
        if (e.buttonState and MotionEvent.BUTTON_STYLUS_SECONDARY != 0) flags = flags or Message.Pen.BUTTON2
        if (e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER) flags = flags or Message.Pen.ERASER
        for (h in 0 until e.historySize) {
            penSample(
                e.getHistoricalX(0, h), e.getHistoricalY(0, h), e.getHistoricalPressure(0, h),
                e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, 0, h), e.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, 0, h), flags,
            )
        }
        penSample(e.x, e.y, e.pressure, e.getAxisValue(MotionEvent.AXIS_TILT), e.getAxisValue(MotionEvent.AXIS_ORIENTATION), flags)
        PenTrace.event(e, flags, conn)
        return true
    }

    /**
     * Android gives the tilt from the vertical and the direction the pen points (0 up, pi/2 right);
     * tablets give tilt towards x and y (positive: the pen's top leans right / towards the user),
     * converted as browsers do for pointer events.
     */
    private fun penSample(x: Float, y: Float, pressure: Float, tilt: Float, orientation: Float, flags: Int) {
        val t = tilt.toDouble().coerceIn(0.0, Math.PI / 2)
        val r = kotlin.math.sin(t)
        val z = kotlin.math.cos(t)
        val tx = Math.toDegrees(kotlin.math.atan2(kotlin.math.sin(-orientation.toDouble()) * r, z)).toFloat()
        val ty = Math.toDegrees(kotlin.math.atan2(kotlin.math.cos(-orientation.toDouble()) * r, z)).toFloat()
        conn.send(Message.Pen(wid, fx(x), fy(y), pressure, tx, ty, flags))
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) return super.onGenericMotionEvent(event)
        if (penAsTablet && isPen(event)) when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_HOVER_EXIT,
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE,
            -> return penEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE -> pointer(PointerAction.MOVE, event.x, event.y)
            MotionEvent.ACTION_SCROLL -> pointer(
                PointerAction.SCROLL, event.x, event.y, 0,
                event.getAxisValue(MotionEvent.AXIS_HSCROLL), event.getAxisValue(MotionEvent.AXIS_VSCROLL),
            )
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> mouseEvent(event)
            else -> return super.onGenericMotionEvent(event)
        }
        return true
    }

    // ------------------------------------------------------------ keyboard

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (gainFocus) KeyboardFocus.wid = wid
    }

    fun showKeyboard() = SoftKeyboard.show(this)

    override fun onCheckIsTextEditor() = SoftKeyboard.editor(context)

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                conn.send(Message.Text(wid, text.toString()))
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength.coerceAtLeast(1)) { tapKey(14) }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                KeyMap.evdev(event)?.let { conn.send(Message.Key(wid, it, event.action == KeyEvent.ACTION_DOWN)) }
                return true
            }
        }
    }

    private fun tapKey(code: Int) {
        conn.send(Message.Key(wid, code, true))
        conn.send(Message.Key(wid, code, false))
    }

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (KeyRepeats.drop(event)) return true
        KeyTrace.note("preime", event)
        // Keys that are not text skip the input method (see skipsInputMethod), and so does every
        // key of a hardware keyboard (SoftKeyboard.bypassesInputMethod).
        if ((event.skipsInputMethod() || SoftKeyboard.bypassesInputMethod(context, event)) && KeyMap.evdev(event) != null) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> onKeyDown(event.keyCode, event)
                KeyEvent.ACTION_UP -> onKeyUp(event.keyCode, event)
            }
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }

    /** Text keys already pressed and released on the laptop (see [SoftKeyboard.typesText]). */
    private val tapped = HashSet<Int>()

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyDown(keyCode, event)
        val code = KeyMap.evdev(event) ?: return super.onKeyDown(keyCode, event)
        conn.send(Message.Key(wid, code, true))
        if (SoftKeyboard.typesText(event)) {
            conn.send(Message.Key(wid, code, false))
            tapped += keyCode
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyUp(keyCode, event)
        if (tapped.remove(keyCode)) return true
        val code = KeyMap.evdev(event) ?: return super.onKeyUp(keyCode, event)
        conn.send(Message.Key(wid, code, false))
        return true
    }

    companion object {
        /** The pen is a drawing tablet on the laptop (pressure, tilt); off: it is a mouse. */
        @Volatile var penAsTablet = true

        const val BTN_LEFT = 0x110
        const val BTN_RIGHT = 0x111
        const val BTN_MIDDLE = 0x112
        private val BUTTONS = listOf(
            MotionEvent.BUTTON_PRIMARY to BTN_LEFT,
            MotionEvent.BUTTON_SECONDARY to BTN_RIGHT,
            MotionEvent.BUTTON_TERTIARY to BTN_MIDDLE,
        )
    }
}
