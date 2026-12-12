package dev.connpositor.client

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import dev.connpositor.protocol.Message
import java.lang.ref.WeakReference

/**
 * While a computer is shown, the keyboard shortcuts Android keeps for itself (Alt+Tab, the Meta key
 * and Meta+…) reach the app, and through it the laptop, instead of switching apps on the device.
 * Android 16 QPR2 and later do this for the window itself, with the CAPTURE_KEYBOARD permission
 * (granted at install). On older versions the user can turn on [KeyCaptureService] (an
 * accessibility service, the only thing that sees keys before Android does); without it Android
 * keeps handling those shortcuts.
 */
object KeyboardCapture {
    val supported: Boolean
        get() = Build.VERSION.SDK_INT >= 36 && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1

    /** The activity showing a computer (null when none is shown): [KeyCaptureService] hands it the shortcuts. */
    private var shown: WeakReference<Activity>? = null
    /** Key codes whose press [KeyCaptureService] took: their release is taken as well. */
    private val taken = HashSet<Int>()

    fun set(activity: Activity, on: Boolean) {
        shown = if (on) WeakReference(activity) else null
        if (!supported) return
        val window = activity.window
        val lp = window.attributes
        if (lp.hasKeyboardCapture() == on) return
        lp.setKeyboardCaptureEnabled(on)
        window.attributes = lp
    }

    /** Whether the fallback is needed and missing: Android takes Alt+Tab and Meta from this app. */
    val fallbackMissing: Boolean
        get() = !supported && KeyCaptureService.running == null

    /**
     * From [KeyCaptureService], before Android sees the key: true when it went to the app (a system
     * shortcut while a computer is shown and the app has focus) and Android must not handle it.
     */
    fun offer(event: KeyEvent): Boolean {
        if (supported) return false
        val activity = shown?.get()
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (activity == null || !activity.hasWindowFocus() || !reserved(event)) return false
                taken += event.keyCode
            }
            KeyEvent.ACTION_UP -> if (!taken.remove(event.keyCode)) return false
            else -> return false
        }
        KeyTrace.note("a11y", event)
        activity?.dispatchKeyEvent(event)
        return true
    }

    /** The shortcuts Android handles before apps: Alt+Tab, Alt+`, the Meta key and Meta+anything. */
    fun reserved(e: KeyEvent): Boolean =
        e.keyCode == KeyEvent.KEYCODE_META_LEFT || e.keyCode == KeyEvent.KEYCODE_META_RIGHT || e.isMetaPressed ||
            (e.isAltPressed && (e.keyCode == KeyEvent.KEYCODE_TAB || e.keyCode == KeyEvent.KEYCODE_GRAVE))
}

/**
 * "Connpositor keyboard shortcuts" in Android's accessibility settings, for Android before 16 QPR2:
 * passes Alt+Tab, the Meta key and Meta+… to the app while it shows a computer (see
 * [KeyboardCapture.offer]); every other key, and every key while the app is not in front, goes on to
 * Android untouched. It reads no screen content and receives no accessibility events.
 */
class KeyCaptureService : AccessibilityService() {
    override fun onServiceConnected() {
        running = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        running = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        running = null
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean = KeyboardCapture.offer(event)

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    companion object {
        @Volatile var running: KeyCaptureService? = null
            private set
    }
}

/**
 * Keys that are not text: navigation, editing and function keys, and keys held with Ctrl, Meta or
 * the left Alt (the right one is AltGr on many layouts and types characters). The remote views take
 * these before the input method does: some input methods use them for their own editing (moving the
 * cursor of a text they think the field holds) and never pass them on to the app.
 */
fun KeyEvent.skipsInputMethod(): Boolean =
    keyCode in NON_TEXT_KEYS || keyCode in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 ||
        isCtrlPressed || isMetaPressed || metaState and KeyEvent.META_ALT_LEFT_ON != 0

private val NON_TEXT_KEYS = setOf(
    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
    KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
    KeyEvent.KEYCODE_INSERT, KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_TAB,
)

/**
 * Diagnostics (temporary): which stage sees the keys that are not text, sent to the host's log.
 * Only key names and modifiers, never characters typed, and only the first few hundred.
 */
object KeyTrace {
    @Volatile var sink: ((String) -> Unit)? = null
    private var left = 400

    fun note(stage: String, e: KeyEvent, result: String = "") {
        val s = sink ?: return
        if (left <= 0) return
        val modifier = KeyEvent.isModifierKey(e.keyCode)
        if (!modifier && !e.skipsInputMethod()) return
        if (e.repeatCount > 0) return
        left--
        val action = if (e.action == KeyEvent.ACTION_DOWN) "down" else "up"
        s("key $stage $action ${KeyEvent.keyCodeToString(e.keyCode)} meta=0x${Integer.toHexString(e.metaState)} " +
            "src=0x${Integer.toHexString(e.source)} dev=${e.device?.name} $result".trim())
    }

    fun connect(conn: HostConnection?) {
        sink = conn?.let { c -> { line -> c.send(Message.ClientLog(line)) } }
    }
}

/**
 * Desktop shortcuts typed in a terminal view go to the laptop as key presses, as they do on the
 * laptop, where KWin and Plasma take them before the terminal sees them: Alt+Tab, Alt+`, the Meta key
 * and Meta+anything. Every other key stays terminal input. A shortcut starts with the key that makes
 * it one (the modifiers already held are pressed on the laptop first) and lasts until all its keys
 * are released.
 */
class DesktopShortcuts(private val send: (code: Int, down: Boolean) -> Unit) {
    /** evdev codes pressed on the laptop and not yet released, in press order. */
    private val held = LinkedHashSet<Int>()

    /** True when [event] went to the laptop and must not reach the terminal. */
    fun handle(event: KeyEvent): Boolean {
        val code = KeyMap.evdev(event) ?: return false
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (held.isEmpty()) {
                    if (!starts(event)) return false
                    for (m in modifiers(event.metaState)) if (m != code && held.add(m)) send(m, true)
                }
                if (held.add(code)) send(code, true) // auto-repeat: the laptop repeats by itself
                true
            }
            KeyEvent.ACTION_UP -> held.remove(code).also { if (it) send(code, false) }
            else -> false
        }
    }

    /** Releases what is still pressed: focus moved away in the middle of a shortcut. */
    fun releaseAll() {
        held.toList().asReversed().forEach { send(it, false) } // not LinkedHashSet.reversed(): Java 21 only
        held.clear()
    }

    private fun starts(e: KeyEvent): Boolean =
        e.keyCode == KeyEvent.KEYCODE_META_LEFT || e.keyCode == KeyEvent.KEYCODE_META_RIGHT || e.isMetaPressed ||
            (e.isAltPressed && (e.keyCode == KeyEvent.KEYCODE_TAB || e.keyCode == KeyEvent.KEYCODE_GRAVE))

    private class Modifier(val any: Int, val right: Int, val leftCode: Int, val rightCode: Int)

    companion object {
        private val MODIFIERS = listOf(
            Modifier(KeyEvent.META_CTRL_ON, KeyEvent.META_CTRL_RIGHT_ON, 29, 97),
            Modifier(KeyEvent.META_SHIFT_ON, KeyEvent.META_SHIFT_RIGHT_ON, 42, 54),
            Modifier(KeyEvent.META_ALT_ON, KeyEvent.META_ALT_RIGHT_ON, 56, 100),
            Modifier(KeyEvent.META_META_ON, KeyEvent.META_META_RIGHT_ON, 125, 126),
        )

        /** evdev codes of the modifiers held in [metaState]. */
        fun modifiers(metaState: Int): List<Int> =
            MODIFIERS.filter { metaState and it.any != 0 }.map { if (metaState and it.right != 0) it.rightCode else it.leftCode }
    }
}

/**
 * Diagnostics (temporary): what the pen reports, for the first few strokes, in the host's log:
 * pressure range, tilt, batched samples and the device, to tell whether it senses pressure.
 */
object PenTrace {
    private var strokes = 0
    private var samples = 0
    private var batched = 0
    private var minPressure = 1f
    private var maxPressure = 0f
    private var maxTilt = 0f

    fun event(e: MotionEvent, flags: Int, conn: HostConnection) {
        if (strokes >= 4) return
        if (flags and Message.Pen.TIP != 0) {
            samples += 1 + e.historySize
            batched += e.historySize
            for (h in 0..e.historySize) {
                val p = if (h < e.historySize) e.getHistoricalPressure(0, h) else e.pressure
                minPressure = minOf(minPressure, p)
                maxPressure = maxOf(maxPressure, p)
            }
            maxTilt = maxOf(maxTilt, Math.toDegrees(e.getAxisValue(MotionEvent.AXIS_TILT).toDouble()).toFloat())
        }
        if (e.actionMasked == MotionEvent.ACTION_UP && samples > 0) {
            strokes++
            val range = e.device?.getMotionRange(MotionEvent.AXIS_PRESSURE)
            conn.send(Message.ClientLog(
                "pen stroke $strokes: $samples samples ($batched batched), pressure %.3f..%.3f, tilt up to %.0f°, %s, device '%s' pressure axis %s".format(
                    minPressure, maxPressure, maxTilt,
                    if (flags and Message.Pen.ERASER != 0) "eraser" else "tip", e.device?.name,
                    range?.let { "%.2f..%.2f res %.4f".format(it.min, it.max, it.resolution) } ?: "none",
                ),
            ))
            samples = 0; batched = 0; minPressure = 1f; maxPressure = 0f; maxTilt = 0f
        }
    }
}

/**
 * Android's automatic repeats of keys that type text are dropped. A held letter repeats on purpose
 * almost never, but a release that arrives late (a Bluetooth keyboard next to a busy Wi-Fi link,
 * or keys passing through [KeyCaptureService]) made Android repeat the last letter until the next
 * key: "somehowwwwwww". Backspace, Delete, arrows and other keys that type nothing still repeat.
 *
 * Each such repeat is reported once to the host's log with how long the key was really held (the
 * keyboard's own timestamps) and how late its release reached the app, to tell the two causes apart.
 */
object KeyRepeats {
    private val repeated = HashMap<Int, Int>()

    fun drop(e: KeyEvent): Boolean {
        val text = !e.isCtrlPressed && !e.isAltPressed && !e.isMetaPressed && e.getUnicodeChar(e.metaState) != 0
        if (!text) return false
        when (e.action) {
            KeyEvent.ACTION_DOWN -> if (e.repeatCount > 0) {
                repeated[e.keyCode] = (repeated[e.keyCode] ?: 0) + 1
                return true
            }
            KeyEvent.ACTION_UP -> repeated.remove(e.keyCode)?.let { n ->
                val held = e.eventTime - e.downTime
                val late = android.os.SystemClock.uptimeMillis() - e.eventTime
                KeyTrace.sink?.invoke("key repeat dropped: $n repeat(s), held $held ms by the keyboard's clock, release reached the app $late ms after it happened")
            }
        }
        return false
    }
}
