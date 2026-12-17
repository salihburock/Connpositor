package dev.connpositor.client

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.GestureDetector
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.termux.terminal.KeyHandler
import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TextStyle
import com.termux.view.TerminalRenderer
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.TermStyle
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A terminal drawn natively from the host's VT byte stream (tmux control mode).
 * Mirrored Konsole terminals keep the host's grid and scale the font to fit; client-only
 * terminals pick their grid from the view size and the host profile's font size.
 */
@SuppressLint("ViewConstructor")
class RemoteTerminalView(
    context: Context,
    private val conn: HostConnection,
    private val wid: Int,
    private val clientOwned: Boolean,
) : View(context), WindowSink {
    private val main = Handler(Looper.getMainLooper())
    private var emulator: TerminalEmulator? = null
    private var renderer: TerminalRenderer? = null
    private var typeface: Typeface = Typeface.MONOSPACE
    private var style: TermStyle? = null
    private var cols = 80
    private var rows = 24
    private var textSize = 0
    /** The view size the text was last fitted to (see [onDraw]). */
    private var fittedW = 0
    private var fittedH = 0
    private var topRow = 0
    private var closed = false
    private val backlog = ArrayList<ByteArray>()
    private val filter = TermStreamFilter()
    private val shortcuts = DesktopShortcuts { code, down -> conn.send(Message.GlobalKey(code, down)) }
    private val closedPaint = Paint().apply { color = Color.LTGRAY; textSize = 36f; isAntiAlias = true }

    private val output = object : TerminalOutput() {
        override fun write(data: ByteArray, offset: Int, count: Int) {
            conn.send(Message.TermInput(wid, data.copyOfRange(offset, offset + count)))
        }

        override fun titleChanged(oldTitle: String?, newTitle: String?) {}
        override fun onCopyTextToClipboard(text: String?) {
            text ?: return
            val cm = context.getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("terminal", text))
        }

        override fun onPasteTextFromClipboard() = pasteClipboard()
        override fun onBell() {}
        override fun onColorsChanged() = invalidate()
    }

    private val sessionClient = object : TerminalSessionClient {
        override fun onTextChanged(s: TerminalSession) {}
        override fun onTitleChanged(s: TerminalSession) {}
        override fun onSessionFinished(s: TerminalSession) {}
        override fun onCopyTextToClipboard(s: TerminalSession, text: String?) {}
        override fun onPasteTextFromClipboard(s: TerminalSession?) {}
        override fun onBell(s: TerminalSession) {}
        override fun onColorsChanged(s: TerminalSession) {}
        override fun onTerminalCursorStateChange(state: Boolean) {}
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String?, message: String?) {}
        override fun logWarn(tag: String?, message: String?) {}
        override fun logInfo(tag: String?, message: String?) {}
        override fun logDebug(tag: String?, message: String?) {}
        override fun logVerbose(tag: String?, message: String?) {}
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
        override fun logStackTrace(tag: String?, e: Exception?) {}
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        // Own layer so the translucent background blends with what is behind the window.
        setLayerType(LAYER_TYPE_HARDWARE, null)
        conn.addSink(wid, this)
    }

    fun detach() = conn.removeSink(wid, this)

    // ------------------------------------------------------------ host messages (network thread)

    override fun onTermAttached(m: Message.TermAttached) {
        main.post {
            closed = false
            val fontChanged = style?.fontFamily != m.style.fontFamily
            style = m.style
            if (!clientOwned) {
                cols = m.cols
                rows = m.rows
            }
            applyPalette()
            if (fontChanged) {
                conn.assets.font(m.style.fontFamily) { tf ->
                    if (tf != null) typeface = tf
                    textSize = 0
                    layoutGrid()
                }
            } else {
                layoutGrid()
            }
        }
    }

    override fun onTermOutput(m: Message.TermOutput) {
        main.post {
            val data = filter.filter(m.data)
            val emu = emulator
            if (emu == null) backlog += data
            else {
                emu.append(data, data.size)
                if (topRow != 0 && !emu.isAlternateBufferActive) topRow = 0
                TerminalCursor.row[wid] = (emu.cursorRow + 1f) / emu.mRows.coerceAtLeast(1)
                invalidate()
            }
        }
    }

    override fun onTermClosed(m: Message.TermClosed) {
        main.post {
            closed = true
            invalidate()
        }
    }

    // ------------------------------------------------------------ layout

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (clientOwned) textSize = 0
        layoutGrid()
    }

    /** Choose the text size (and for client-owned terminals the grid), then (re)build the emulator. */
    private fun layoutGrid() {
        val st = style ?: return
        if (width <= 0 || height <= 0) return
        if (clientOwned) {
            if (textSize == 0) {
                textSize = (st.fontSizePt * 1.2f * resources.displayMetrics.density).roundToInt().coerceAtLeast(8)
                renderer = TerminalRenderer(textSize, typeface)
            }
            val r = renderer!!
            val newCols = (width / r.fontWidth).toInt().coerceAtLeast(10)
            val newRows = (height / r.fontLineSpacing).coerceAtLeast(3)
            if (newCols != cols || newRows != rows || emulator == null) {
                cols = newCols
                rows = newRows
                conn.send(Message.TermResize(wid, cols, rows))
            }
        } else {
            // Largest text size whose grid fits the view.
            var lo = 4
            var hi = 96
            while (lo < hi) {
                val mid = (lo + hi + 1) / 2
                val r = TerminalRenderer(mid, typeface)
                if (r.fontWidth * cols <= width && r.fontLineSpacing * rows <= height) lo = mid else hi = mid - 1
            }
            if (lo != textSize) {
                textSize = lo
                renderer = TerminalRenderer(lo, typeface)
            }
        }
        val r = renderer ?: return
        fittedW = width
        fittedH = height
        val emu = emulator
        if (emu == null) {
            emulator = TerminalEmulator(output, cols, rows, r.fontWidth.roundToInt(), r.fontLineSpacing, 10_000, sessionClient)
            applyPalette()
            backlog.forEach { emulator!!.append(it, it.size) }
            backlog.clear()
        } else if (emu.mColumns != cols || emu.mRows != rows) {
            emu.resize(cols, rows, r.fontWidth.roundToInt(), r.fontLineSpacing)
        }
        invalidate()
    }

    private fun applyPalette() {
        val st = style ?: return
        val alpha = (st.opacity.coerceIn(0f, 1f) * 255).roundToInt()
        val bg = (alpha shl 24) or (st.background and 0xFFFFFF)
        // Default scheme too, so a terminal reset keeps the host's colours.
        val defaults = TerminalColors.COLOR_SCHEME.mDefaultColors
        for (i in 0 until 16) defaults[i] = st.palette[i]
        defaults[TextStyle.COLOR_INDEX_FOREGROUND] = st.foreground
        defaults[TextStyle.COLOR_INDEX_BACKGROUND] = bg
        defaults[TextStyle.COLOR_INDEX_CURSOR] = st.foreground
        emulator?.mColors?.let { c ->
            for (i in 0 until 16) c.mCurrentColors[i] = st.palette[i]
            c.mCurrentColors[TextStyle.COLOR_INDEX_FOREGROUND] = st.foreground
            c.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND] = bg
            c.mCurrentColors[TextStyle.COLOR_INDEX_CURSOR] = st.foreground
        }
        invalidate()
    }

    // ------------------------------------------------------------ drawing

    override fun onDraw(canvas: Canvas) {
        // Fitted to another size (a size change that came without onSizeChanged, seen after turning
        // the phone): fit again before drawing, so the text never stays at a stale size.
        if (style != null && (width != fittedW || height != fittedH)) {
            if (clientOwned) textSize = 0
            layoutGrid()
        }
        val st = style
        val emu = emulator
        val r = renderer
        if (st != null) {
            val alpha = (st.opacity.coerceIn(0f, 1f) * 255).roundToInt()
            canvas.drawColor((alpha shl 24) or (st.background and 0xFFFFFF), android.graphics.PorterDuff.Mode.SRC)
        }
        if (emu != null && r != null) r.render(emu, canvas, topRow, -1, -1, -1, -1)
        if (closed) canvas.drawText("[session closed]", 24f, height - 24f, closedPaint)
    }

    // ------------------------------------------------------------ input

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            requestFocus()
            SoftKeyboard.showIfNeeded(this@RemoteTerminalView)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            scrollLines(dy / (renderer?.fontLineSpacing ?: 20))
            return true
        }

        override fun onLongPress(e: MotionEvent) = pasteClipboard()
    })

    private var scrollRemainder = 0f

    private fun scrollLines(lines: Float) {
        val emu = emulator ?: return
        scrollRemainder += lines
        val n = scrollRemainder.toInt()
        if (n == 0) return
        scrollRemainder -= n
        if (emu.isMouseTrackingActive || emu.isAlternateBufferActive) {
            // Let full-screen apps (vim, less, htop) handle the wheel.
            val button = if (n < 0) TerminalEmulator.MOUSE_WHEELUP_BUTTON else TerminalEmulator.MOUSE_WHEELDOWN_BUTTON
            repeat(abs(n)) { emu.sendMouseEvent(button, 1, 1, true) }
            return
        }
        topRow = (topRow + n).coerceIn(-emu.screen.activeTranscriptRows, 0)
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean = gestures.onTouchEvent(event) || super.onTouchEvent(event)

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_CLASS_POINTER) && event.action == MotionEvent.ACTION_SCROLL) {
            scrollLines(-event.getAxisValue(MotionEvent.AXIS_VSCROLL) * 3)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    private fun pasteClipboard() {
        val cm = context.getSystemService(ClipboardManager::class.java)
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString() ?: return
        emulator?.paste(text)
    }

    private fun sendText(text: CharSequence) {
        val s = text.toString().replace('\n', '\r')
        if (s.isNotEmpty()) conn.send(Message.TermInput(wid, s.toByteArray(Charsets.UTF_8)))
    }

    override fun onCheckIsTextEditor() = SoftKeyboard.editor(context)

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // No suggestions/autocorrect: IMEs otherwise rewrite what was already sent to the shell.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                sendText(text)
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength.coerceAtLeast(1)) { conn.send(Message.TermInput(wid, byteArrayOf(0x7f))) }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> onKeyDown(event.keyCode, event)
                    KeyEvent.ACTION_UP -> onKeyUp(event.keyCode, event)
                }
                return true
            }
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        shortcuts.handle(event) || super.onKeyUp(keyCode, event)

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (KeyRepeats.drop(event)) return true
        KeyTrace.note("preime", event)
        // Keys that are not text skip the input method (see skipsInputMethod), and so does every
        // key of a hardware keyboard (SoftKeyboard.bypassesInputMethod); a key this view leaves
        // alone (a press that is no terminal input) still goes the usual way.
        if ((event.skipsInputMethod() || SoftKeyboard.bypassesInputMethod(context, event)) && emulator != null) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (onKeyDown(event.keyCode, event)) return true
                KeyEvent.ACTION_UP -> {
                    onKeyUp(event.keyCode, event)
                    return true
                }
            }
        }
        return super.dispatchKeyEventPreIme(event)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (gainFocus) KeyboardFocus.wid = wid
        if (!gainFocus) shortcuts.releaseAll()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) shortcuts.releaseAll()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyDown(keyCode, event)
        if (shortcuts.handle(event)) return true
        val emu = emulator ?: return super.onKeyDown(keyCode, event)
        var mods = 0
        if (event.isCtrlPressed) mods = mods or KeyHandler.KEYMOD_CTRL
        if (event.isAltPressed) mods = mods or KeyHandler.KEYMOD_ALT
        if (event.isShiftPressed) mods = mods or KeyHandler.KEYMOD_SHIFT
        if (event.isNumLockOn) mods = mods or KeyHandler.KEYMOD_NUM_LOCK
        val code = KeyHandler.getCode(keyCode, mods, emu.isCursorKeysApplicationMode, emu.isKeypadApplicationMode)
        if (code != null) {
            conn.send(Message.TermInput(wid, code.toByteArray(Charsets.UTF_8)))
            return true
        }
        val meta = event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv()
        var ch = event.getUnicodeChar(meta)
        if (ch == 0) return super.onKeyDown(keyCode, event)
        if (event.isCtrlPressed) {
            ch = when (ch) {
                in 'a'.code..'z'.code -> ch - 'a'.code + 1
                in 'A'.code..'Z'.code -> ch - 'A'.code + 1
                ' '.code, '2'.code, '@'.code -> 0
                '['.code, '3'.code -> 27
                '\\'.code, '4'.code -> 28
                ']'.code, '5'.code -> 29
                '^'.code, '6'.code -> 30
                '_'.code, '7'.code, '/'.code -> 31
                else -> ch
            }
        }
        val bytes = String(Character.toChars(ch)).toByteArray(Charsets.UTF_8)
        conn.send(Message.TermInput(wid, if (event.isAltPressed) byteArrayOf(27) + bytes else bytes))
        return true
    }
}
