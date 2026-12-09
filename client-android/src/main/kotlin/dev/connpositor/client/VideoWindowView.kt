package dev.connpositor.client

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.GestureDetector
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.PointerAction
import dev.connpositor.protocol.TouchAction
import kotlin.math.hypot

enum class TouchMode {
    /** Touch acts like a mouse: tap = click, long-press = right click, drag = drag, two fingers = scroll. */
    POINTER,

    /** Touch is forwarded as multi-touch to the host's virtual touchscreen (KWin gestures, touch apps). */
    DIRECT,
}

/** A host window shown as a per-window video stream, with input sent back to the host. */
@SuppressLint("ViewConstructor")
class VideoWindowView(
    context: Context,
    private val conn: HostConnection,
    private val wid: Int,
    private val touchMode: () -> TouchMode,
) : FrameLayout(context), WindowSink, TextureView.SurfaceTextureListener {
    private val main = Handler(Looper.getMainLooper())
    // TextureView (not SurfaceView) so overlapping windows respect the workspace's z-order.
    private val textureView = TextureView(context)
    private var surface: Surface? = null
    @Volatile private var decoder: VideoDecoder? = null
    private var started: Message.VideoStarted? = null
    @Volatile var stats = ""
        private set

    /** Shown until the first frame is on screen, and with the reason when the stream stops. */
    private val status = android.widget.TextView(context).apply {
        setTextColor(0xFF9AA0A6.toInt())
        textSize = 12f
        gravity = android.view.Gravity.CENTER
        text = "Waiting for video…"
    }

    init {
        // Opaque until the first frame arrives (an empty TextureView is transparent).
        setBackgroundColor(android.graphics.Color.BLACK)
        addView(textureView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(status, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        textureView.surfaceTextureListener = this
        isFocusable = true
        isFocusableInTouchMode = true
        conn.addSink(wid, this)
    }

    /** Consecutive decoder failures since the last frame that reached the screen. */
    private var failures = 0

    /** Each failure retries with less low-latency tuning (VideoDecoder.TUNING_*). */
    private var tuning = VideoDecoder.TUNING_FULL
    private var frameShown = false

    /** Failures reported to the host's log since the last frame (to log the recovery once). */
    private var reportedFailures = 0
    private val retry = Runnable { restartDecoder() }

    fun detach() {
        main.removeCallbacks(retry)
        conn.removeSink(wid, this)
        decoder?.release()
        decoder = null
    }

    // ------------------------------------------------------------ video

    override fun onVideoStarted(m: Message.VideoStarted) {
        main.post {
            val restart = started?.let { it.width != m.width || it.height != m.height || it.codec != m.codec } ?: true
            started = m
            textureView.surfaceTexture?.setDefaultBufferSize(m.width, m.height)
            applyCrop()
            if (restart || decoder == null) restartDecoder()
        }
    }

    /** Show only the window's part of a padded picture (it sits at the top-left). */
    private fun applyCrop() {
        val s = started ?: return
        val m = android.graphics.Matrix()
        if (s.contentWidth in 1 until s.width || s.contentHeight in 1 until s.height) {
            m.setScale(s.width.toFloat() / s.contentWidth.coerceAtLeast(1), s.height.toFloat() / s.contentHeight.coerceAtLeast(1), 0f, 0f)
        }
        textureView.setTransform(m)
    }

    override fun onVideoFrame(m: Message.VideoFrame) {
        val d = decoder
        if (d == null) return
        d.submit(m.data, m.ptsUs, m.keyframe)
    }

    override fun onVideoStopped(m: Message.VideoStopped) {
        main.post {
            main.removeCallbacks(retry)
            decoder?.release()
            decoder = null
            status.text = "Video stopped: ${m.reason}"
            status.visibility = VISIBLE
        }
    }

    private fun restartDecoder() {
        main.removeCallbacks(retry)
        decoder?.release()
        decoder = null
        val s = started ?: return
        val target = surface ?: return
        // A fresh start (not a retry) gets low latency while the hardware has a slot for it.
        if (failures == 0) tuning = LowLatencySlots.initialTuning()
        lateinit var d: VideoDecoder
        d = VideoDecoder(s.codec, s.width, s.height, target, tuning) { err ->
            android.util.Log.w(HostConnection.TAG, "wid=$wid $err")
            conn.send(Message.ClientLog("wid=$wid $err"))
            main.post { decoderFailed(d) }
        }
        decoder = d
        d.start { conn.send(Message.RequestKeyframe(wid)) }
    }

    /**
     * A decoder died (hardware refused the stream, out of decoder memory, …): replace it after a
     * short, growing delay instead of leaving the window black. The replacement asks the host for a
     * keyframe, which the host re-encodes from the last captured frame even if the window is static.
     */
    private fun decoderFailed(d: VideoDecoder) {
        if (decoder !== d) return
        d.release()
        decoder = null
        val refusedLowLatency = d.startFailed && d.startErrorCode == INSUFFICIENT_RESOURCE &&
            d.tuningLevel < VideoDecoder.TUNING_NONE
        if (refusedLowLatency) LowLatencySlots.refused()
        // Even a plain decoder could not start: out of decoder memory. Let the workspace pause lower
        // windows (this one may be among them). Refused *low-latency* sessions are not memory.
        if (d.startFailed && !d.sizeUnsupported && d.tuningLevel == VideoDecoder.TUNING_NONE) started?.let {
            val before = DecoderBudget.maxPixels.value
            DecoderBudget.startFailed(it.width.toLong() * it.height)
            val after = DecoderBudget.maxPixels.value
            if (after < before) conn.send(Message.ClientLog("decoder budget lowered to ${after / 1000} kpixels"))
        }
        failures++
        // Retry with less tuning; a refused low-latency session goes straight to a plain decoder.
        tuning = if (refusedLowLatency) VideoDecoder.TUNING_NONE else (tuning + 1).coerceAtMost(VideoDecoder.TUNING_NONE)
        reportedFailures++
        if (!frameShown) {
            status.text = if (failures == 1) "Starting decoder…" else "Decoder unavailable, retrying…"
            status.visibility = VISIBLE
        }
        val delayMs = (250L shl (failures - 1).coerceAtMost(4)).coerceAtMost(4000L)
        main.postDelayed(retry, delayMs)
    }

    fun decodeStats(): String {
        val d = decoder ?: return "no decoder"
        val s = started
        return "${s?.codec} ${s?.width}x${s?.height} decoded=${d.framesDecoded} decode=${"%.1f".format(d.lastDecodeMs)}ms"
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        started?.let { texture.setDefaultBufferSize(it.width, it.height) }
        surface = Surface(texture)
        restartDecoder()
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {}

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        main.removeCallbacks(retry)
        decoder?.release()
        decoder = null
        // Free the Surface only once its decoder is gone (the release runs on CodecThread).
        val s = surface
        surface = null
        CodecThread.handler.post {
            main.post {
                s?.release()
                texture.release()
            }
        }
        return false
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        frameShown = true
        if (reportedFailures > 0) {
            conn.send(Message.ClientLog("wid=$wid shows video after $reportedFailures decoder failure(s), tuning $tuning"))
            reportedFailures = 0
        }
        failures = 0
        if (status.visibility != GONE) status.visibility = GONE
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

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) return super.onGenericMotionEvent(event)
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

    fun showKeyboard() {
        requestFocus()
        context.getSystemService(InputMethodManager::class.java).showSoftInput(this, 0)
    }

    override fun onCheckIsTextEditor() = true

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

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyDown(keyCode, event)
        val code = KeyMap.evdev(event) ?: return super.onKeyDown(keyCode, event)
        conn.send(Message.Key(wid, code, true))
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyUp(keyCode, event)
        val code = KeyMap.evdev(event) ?: return super.onKeyUp(keyCode, event)
        conn.send(Message.Key(wid, code, false))
        return true
    }

    companion object {
        /** MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE */
        private const val INSUFFICIENT_RESOURCE = 1100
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
