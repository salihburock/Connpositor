package dev.connpositor.client

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35]) // SDK 36 sandboxes need Java 21
class DesktopShortcutsTest {
    private val sent = mutableListOf<String>()
    private val shortcuts = DesktopShortcuts { code, down -> sent += "$code${if (down) "↓" else "↑"}" }

    private fun down(key: Int, meta: Int = 0, repeat: Int = 0) =
        shortcuts.handle(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, key, repeat, meta))

    private fun up(key: Int, meta: Int = 0) = shortcuts.handle(KeyEvent(0, 0, KeyEvent.ACTION_UP, key, 0, meta))

    private val alt = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
    private val shift = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
    private val meta = KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON

    @Test
    fun altTabGoesToTheLaptopWithAltHeldThroughout() {
        assertFalse(down(KeyEvent.KEYCODE_ALT_LEFT, alt)) // Alt alone: still the terminal's (Alt+b, …)
        assertTrue(down(KeyEvent.KEYCODE_TAB, alt))
        assertTrue(down(KeyEvent.KEYCODE_TAB, alt, repeat = 1))
        assertTrue(up(KeyEvent.KEYCODE_TAB, alt))
        assertTrue(down(KeyEvent.KEYCODE_TAB, alt))
        assertTrue(up(KeyEvent.KEYCODE_TAB, alt))
        assertTrue(up(KeyEvent.KEYCODE_ALT_LEFT))
        assertEquals(listOf("56↓", "15↓", "15↑", "15↓", "15↑", "56↑"), sent)
    }

    @Test
    fun shiftAltTabPressesBothModifiers() {
        down(KeyEvent.KEYCODE_SHIFT_LEFT, shift)
        down(KeyEvent.KEYCODE_ALT_LEFT, shift or alt)
        assertTrue(down(KeyEvent.KEYCODE_TAB, shift or alt))
        up(KeyEvent.KEYCODE_TAB, shift or alt)
        assertTrue(up(KeyEvent.KEYCODE_SHIFT_LEFT, alt))
        assertTrue(up(KeyEvent.KEYCODE_ALT_LEFT))
        assertEquals(listOf("42↓", "56↓", "15↓", "15↑", "42↑", "56↑"), sent)
    }

    @Test
    fun metaAloneAndMetaNumber() {
        assertTrue(down(KeyEvent.KEYCODE_META_LEFT, meta))
        assertTrue(up(KeyEvent.KEYCODE_META_LEFT))
        assertTrue(down(KeyEvent.KEYCODE_META_LEFT, meta))
        assertTrue(down(KeyEvent.KEYCODE_1, meta))
        assertTrue(up(KeyEvent.KEYCODE_1, meta))
        assertTrue(up(KeyEvent.KEYCODE_META_LEFT))
        assertEquals(listOf("125↓", "125↑", "125↓", "2↓", "2↑", "125↑"), sent)
    }

    @Test
    fun ordinaryKeysStayInTheTerminal() {
        assertFalse(down(KeyEvent.KEYCODE_B, alt))
        assertFalse(up(KeyEvent.KEYCODE_B, alt))
        assertFalse(down(KeyEvent.KEYCODE_TAB))
        assertFalse(up(KeyEvent.KEYCODE_TAB))
        assertFalse(down(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON))
        assertEquals(emptyList<String>(), sent)
    }

    @Test
    fun focusLossReleasesWhatIsHeld() {
        down(KeyEvent.KEYCODE_META_LEFT, meta)
        down(KeyEvent.KEYCODE_1, meta)
        shortcuts.releaseAll()
        assertEquals(listOf("125↓", "2↓", "2↑", "125↑"), sent)
        sent.clear()
        assertFalse(down(KeyEvent.KEYCODE_A)) // nothing left held: typing is the terminal's again
        assertEquals(emptyList<String>(), sent)
    }
}
