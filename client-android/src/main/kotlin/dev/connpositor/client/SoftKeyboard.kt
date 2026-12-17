package dev.connpositor.client

import android.content.Context
import android.content.res.Configuration
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.InputMethodManager

/**
 * Android's on-screen keyboard, kept away while a hardware keyboard is attached: the window views
 * then do not present themselves as text fields, so Android shows neither its keyboard nor its
 * suggestion bar (which brings the navigation buttons over the app's taskbar). Keys still reach the
 * views, which handle every key themselves. The ⌨ button asks for the keyboard anyway.
 */
object SoftKeyboard {
    /** The ⌨ button asked for the on-screen keyboard (until it closes). */
    @Volatile var requested = false

    fun hardware(context: Context): Boolean {
        val c = context.resources.configuration
        // Attached unless Android says it is folded away (HARDKEYBOARDHIDDEN_YES).
        return c.keyboard != Configuration.KEYBOARD_NOKEYS && c.hardKeyboardHidden != Configuration.HARDKEYBOARDHIDDEN_YES
    }

    /** Whether a window view presents itself as a text field (which lets Android show its keyboard). */
    fun editor(context: Context) = requested || !hardware(context)

    /** The ⌨ button: the on-screen keyboard for [view], hardware keyboard or not. */
    fun show(view: View) {
        requested = true
        val imm = view.context.getSystemService(InputMethodManager::class.java)
        view.requestFocus()
        imm.restartInput(view)
        imm.showSoftInput(view, 0)
    }

    /** A tap that would bring the keyboard up: only without a hardware keyboard. */
    fun showIfNeeded(view: View) {
        if (hardware(view.context)) return
        view.context.getSystemService(InputMethodManager::class.java).showSoftInput(view, 0)
    }

    /** The keyboard closed, or a hardware keyboard came: [view] stops being a text field again. */
    fun reset(view: View?) {
        if (!requested && view == null) return
        requested = false
        view ?: return
        val imm = view.context.getSystemService(InputMethodManager::class.java)
        if (hardware(view.context)) imm.hideSoftInputFromWindow(view.windowToken, 0)
        imm.restartInput(view)
    }

    /**
     * Whether [e] is handled by the view itself, before the input method: every key while a
     * hardware keyboard is attached and the on-screen keyboard was not asked for. The input method
     * must not see them: without a text field it still took the keys and typed them a second time
     * through Android's fallback connection (every letter twice, seen on a HONOR tablet). System
     * keys (back, volume, …) stay Android's.
     */
    fun bypassesInputMethod(context: Context, e: KeyEvent): Boolean =
        !e.isSystem && e.keyCode != KeyEvent.KEYCODE_BACK && !editor(context)

    /**
     * A key that types text (no Ctrl, Alt or Meta): sent to the laptop as a press and release at
     * once. A keyboard whose release arrives late (Bluetooth under Wi-Fi load: seconds, seen) would
     * otherwise leave it held there and the laptop would repeat it ("wwwww"); Android's own repeats
     * are dropped anyway ([KeyRepeats]).
     */
    fun typesText(e: KeyEvent): Boolean =
        !e.isCtrlPressed && !e.isAltPressed && !e.isMetaPressed && e.getUnicodeChar(e.metaState) != 0
}
