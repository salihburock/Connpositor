package dev.connpositor.client

import android.view.KeyEvent

/** Android key codes → Linux evdev codes, for key events without a hardware scan code. */
object KeyMap {
    private val map = HashMap<Int, Int>()

    init {
        val letters = "QWERTYUIOP" to 16
        letters.first.forEachIndexed { i, c -> map[KeyEvent.KEYCODE_A + (c - 'A')] = letters.second + i }
        "ASDFGHJKL".forEachIndexed { i, c -> map[KeyEvent.KEYCODE_A + (c - 'A')] = 30 + i }
        "ZXCVBNM".forEachIndexed { i, c -> map[KeyEvent.KEYCODE_A + (c - 'A')] = 44 + i }
        for (d in 1..9) map[KeyEvent.KEYCODE_0 + d] = 1 + d
        map[KeyEvent.KEYCODE_0] = 11
        val pairs = listOf(
            KeyEvent.KEYCODE_ESCAPE to 1, KeyEvent.KEYCODE_MINUS to 12, KeyEvent.KEYCODE_EQUALS to 13,
            KeyEvent.KEYCODE_DEL to 14, KeyEvent.KEYCODE_TAB to 15, KeyEvent.KEYCODE_LEFT_BRACKET to 26,
            KeyEvent.KEYCODE_RIGHT_BRACKET to 27, KeyEvent.KEYCODE_ENTER to 28, KeyEvent.KEYCODE_CTRL_LEFT to 29,
            KeyEvent.KEYCODE_SEMICOLON to 39, KeyEvent.KEYCODE_APOSTROPHE to 40, KeyEvent.KEYCODE_GRAVE to 41,
            KeyEvent.KEYCODE_SHIFT_LEFT to 42, KeyEvent.KEYCODE_BACKSLASH to 43, KeyEvent.KEYCODE_COMMA to 51,
            KeyEvent.KEYCODE_PERIOD to 52, KeyEvent.KEYCODE_SLASH to 53, KeyEvent.KEYCODE_SHIFT_RIGHT to 54,
            KeyEvent.KEYCODE_ALT_LEFT to 56, KeyEvent.KEYCODE_SPACE to 57, KeyEvent.KEYCODE_CAPS_LOCK to 58,
            KeyEvent.KEYCODE_F1 to 59, KeyEvent.KEYCODE_F2 to 60, KeyEvent.KEYCODE_F3 to 61, KeyEvent.KEYCODE_F4 to 62,
            KeyEvent.KEYCODE_F5 to 63, KeyEvent.KEYCODE_F6 to 64, KeyEvent.KEYCODE_F7 to 65, KeyEvent.KEYCODE_F8 to 66,
            KeyEvent.KEYCODE_F9 to 67, KeyEvent.KEYCODE_F10 to 68, KeyEvent.KEYCODE_F11 to 87, KeyEvent.KEYCODE_F12 to 88,
            KeyEvent.KEYCODE_CTRL_RIGHT to 97, KeyEvent.KEYCODE_ALT_RIGHT to 100, KeyEvent.KEYCODE_MOVE_HOME to 102,
            KeyEvent.KEYCODE_DPAD_UP to 103, KeyEvent.KEYCODE_PAGE_UP to 104, KeyEvent.KEYCODE_DPAD_LEFT to 105,
            KeyEvent.KEYCODE_DPAD_RIGHT to 106, KeyEvent.KEYCODE_MOVE_END to 107, KeyEvent.KEYCODE_DPAD_DOWN to 108,
            KeyEvent.KEYCODE_PAGE_DOWN to 109, KeyEvent.KEYCODE_INSERT to 110, KeyEvent.KEYCODE_FORWARD_DEL to 111,
            KeyEvent.KEYCODE_META_LEFT to 125, KeyEvent.KEYCODE_META_RIGHT to 126,
        )
        pairs.forEach { (k, v) -> map[k] = v }
    }

    /** evdev code for [event]: its hardware scan code when present, else a mapped key code. */
    fun evdev(event: KeyEvent): Int? {
        val scan = event.scanCode
        if (scan in 1..0x2ff && event.deviceId > 0 && !event.isVirtualKeyboard()) return scan
        return map[event.keyCode]
    }

    private fun KeyEvent.isVirtualKeyboard() = device?.isVirtual == true
}
