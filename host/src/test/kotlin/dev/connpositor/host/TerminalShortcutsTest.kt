package dev.connpositor.host

import dev.connpositor.host.TerminalShortcuts.Companion.QT_ALT
import dev.connpositor.host.TerminalShortcuts.Companion.QT_CTRL
import dev.connpositor.host.TerminalShortcuts.Companion.QT_SHIFT
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalShortcutsTest {
    private fun decode(s: String) = TerminalShortcuts.decode(s.toByteArray())

    private fun assertCombo(s: String, qtKey: Int, vararg evdev: Int) {
        val c = decode(s) ?: error("no combination for ${s.map { it.code }}")
        assertEquals("Qt key for ${s.map { it.code }}", qtKey, c.qtKey)
        assertArrayEquals(evdev, c.evdev)
    }

    // What the app's terminal view (Termux's KeyHandler) sends for these keys.
    @Test
    fun combinationsThatCanBeGlobalShortcuts() {
        assertCombo("\u001b\u0014", QT_CTRL or QT_ALT or 'T'.code, 29, 56, 20) // Ctrl+Alt+T
        assertCombo("\u001b\u000c", QT_CTRL or QT_ALT or 'L'.code, 29, 56, 38) // Ctrl+Alt+L
        assertCombo("\u001bb", QT_ALT or 'B'.code, 56, 48) // Alt+B
        assertCombo("\u001bB", QT_ALT or QT_SHIFT or 'B'.code, 56, 42, 48) // Alt+Shift+B
        assertCombo("\u001b ", QT_ALT or ' '.code, 56, 57) // Alt+Space
        assertCombo("\u001b1", QT_ALT or '1'.code, 56, 2) // Alt+1
        assertCombo("\u001b[1;3Q", QT_ALT or 0x01000031, 56, 60) // Alt+F2
        assertCombo("\u001b[1;5P", QT_CTRL or 0x01000030, 29, 59) // Ctrl+F1
        assertCombo("\u001b[3;7~", QT_CTRL or QT_ALT or 0x01000007, 29, 56, 111) // Ctrl+Alt+Delete
        assertCombo("\u001b[24;2~", QT_SHIFT or 0x0100003b, 42, 88) // Shift+F12
        assertCombo("\u001b[1;7D", QT_CTRL or QT_ALT or 0x01000012, 29, 56, 105) // Ctrl+Alt+Left
        assertCombo("\u001bOP", 0x01000030, 59) // F1
        assertCombo("\u001b[15~", 0x01000034, 63) // F5
    }

    @Test
    fun ordinaryTerminalInputIsNot() {
        for (s in listOf(
            "a", "\u0003", "\r", "\u001b", "\u001b\u001b", "hello", // keys, Ctrl+C, Enter, Esc
            "\u001b[A", "\u001bOA", "\u001b[3~", "\u001b[H", // plain arrows, Delete, Home
            "\u001b\r", "\u001b\u007f", "\u001b\u0008", "\u001b\t", // Alt+Enter, Alt+Backspace (both kinds), Alt+Tab
            "\u001b[200~", "\u001b[1;5", "\u001b.", "\u001bé", // paste start, cut short, Alt+., Alt+é
        )) assertNull("for ${s.map { it.code }}", decode(s))
    }

    @Test
    fun onlyGlobalShortcutsArePressed() {
        val pressed = ArrayList<List<Int>>()
        val shortcuts = TerminalShortcuts({ it == (QT_CTRL or QT_ALT or 'T'.code) }) { pressed += it.toList() }
        assertTrue(shortcuts.handle("\u001b\u0014".toByteArray()))
        assertFalse("Alt+B is not a global shortcut here: the terminal gets it", shortcuts.handle("\u001bb".toByteArray()))
        assertFalse(shortcuts.handle("ls\r".toByteArray()))
        assertEquals(listOf(listOf(29, 56, 20)), pressed)
    }
}
