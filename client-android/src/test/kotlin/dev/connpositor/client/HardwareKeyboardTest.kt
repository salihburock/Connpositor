package dev.connpositor.client

import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.VideoCodec
import dev.connpositor.protocol.WindowInfo
import dev.connpositor.protocol.WindowKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.file.Files

/** A tablet with its keyboard attached (Robolectric: a QWERTY keyboard, exposed). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-xhdpi-keysexposed-qwerty")
class HardwareKeyboardTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var conn: HostConnection

    private fun idle() = repeat(10) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeBy(16)
    }

    private fun setUp() {
        SoftKeyboard.requested = false
        conn = HostConnection(
            ConnectParams("127.0.0.1", 1, null, name = "laptop"), Identity.loadOrCreate(Files.createTempDirectory("hwkbd").toFile(), "t", "t"),
            "test", 2560, 1600, 2f, listOf(VideoCodec.HEVC), 4,
        )
        conn.screen.value = Rect(0, 0, 2560, 1440)
        conn.receive(Message.WindowUpsert(WindowInfo(1, "chrome", "Chrome", WindowKind.VIDEO, Rect(100, 100, 1200, 800), Rect(100, 130, 1200, 770), false, true, 1f, 1)))
        compose.setContent { Workspace(conn, 4, TouchMode.POINTER, {}, {}) }
        idle()
        conn.takeSent()
    }

    @After fun tearDown() { SoftKeyboard.requested = false }

    private fun views(v: View): List<View> = listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { views(g.getChildAt(it)) } } ?: emptyList())
    private fun window() = views(compose.activity.window.decorView).filterIsInstance<RemoteWindowView>().single()

    private fun key(view: View, action: Int, code: Int, meta: Int = 0) {
        val now = SystemClock.uptimeMillis()
        val e = KeyEvent(now, now, action, code, 0, meta, 1, 0, 0, android.view.InputDevice.SOURCE_KEYBOARD)
        if (!view.dispatchKeyEventPreIme(e)) view.dispatchKeyEvent(e)
    }

    @Test
    fun withTheKeyboardAttachedTheViewsAreNoTextFieldsUnlessAsked() {
        setUp()
        assertTrue(SoftKeyboard.hardware(compose.activity))
        val v = window()
        assertFalse("no text field: Android shows no keyboard or bar", v.onCheckIsTextEditor())
        v.showKeyboard() // the ⌨ button
        assertTrue(v.onCheckIsTextEditor())
        SoftKeyboard.reset(v) // the keyboard closed
        assertFalse(v.onCheckIsTextEditor())
    }

    @Test
    fun lettersAreTappedSoALateReleaseCannotRepeatThem() {
        setUp()
        val v = window()
        key(v, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_W)
        // Pressed and released on the laptop at once …
        assertEquals(listOf(true, false), conn.takeSent().filterIsInstance<Message.Key>().map { it.down })
        // … so the keyboard's release (seconds later, say) sends nothing more.
        key(v, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_W)
        assertTrue(conn.takeSent().filterIsInstance<Message.Key>().isEmpty())
        // Keys that are held on purpose still are: Backspace, Shift (with a capital letter tapped).
        key(v, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)
        assertEquals(listOf(true), conn.takeSent().filterIsInstance<Message.Key>().map { it.down })
        key(v, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL)
        assertEquals(listOf(false), conn.takeSent().filterIsInstance<Message.Key>().map { it.down })
        val shift = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        key(v, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, shift)
        key(v, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, shift)
        key(v, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, shift)
        key(v, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT)
        val keys = conn.takeSent().filterIsInstance<Message.Key>().map { it.code to it.down }
        assertEquals(listOf(42 to true, 30 to true, 30 to false), keys.take(3))
    }
}

/**
 * With the keyboard attached every key is taken before the input method, so an input method that
 * would also type it (every letter twice, seen on a HONOR tablet) never gets the chance.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-xhdpi-keysexposed-qwerty")
class KeysBeforeInputMethodTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun idle() = repeat(10) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeBy(16)
    }

    private fun views(v: View): List<View> = listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { views(g.getChildAt(it)) } } ?: emptyList())

    private fun ev(action: Int, code: Int, meta: Int = 0): KeyEvent {
        val now = SystemClock.uptimeMillis()
        return KeyEvent(now, now, action, code, 0, meta, 1, 0, 0, android.view.InputDevice.SOURCE_KEYBOARD)
    }

    @Test
    fun eachLetterOnceInKonsoleAndInAVideoWindow() {
        SoftKeyboard.requested = false
        val conn = HostConnection(
            ConnectParams("127.0.0.1", 1, null, name = "laptop"), Identity.loadOrCreate(Files.createTempDirectory("preime").toFile(), "t", "t"),
            "test", 2560, 1600, 2f, listOf(VideoCodec.HEVC), 4,
        )
        conn.screen.value = Rect(0, 0, 2560, 1440)
        conn.receive(Message.WindowUpsert(WindowInfo(1, "chrome", "Chrome", WindowKind.VIDEO, Rect(100, 100, 1000, 700), Rect(100, 130, 1000, 670), false, true, 1f, 1)))
        conn.receive(Message.WindowUpsert(WindowInfo(2, "konsole", "Konsole", WindowKind.TERMINAL, Rect(1200, 100, 1000, 700), Rect(1200, 130, 1000, 670), false, false, 1f, 2)))
        compose.setContent { Workspace(conn, 4, TouchMode.POINTER, {}, {}) }
        idle()
        conn.receive(Message.TermAttached(2, 80, 24, dev.connpositor.protocol.TermStyle("monospace", 10f, -1, 0xFF202020.toInt(), List(16) { -1 }, 1f, false)))
        idle()
        conn.receive(Message.Font("monospace", ByteArray(0))) // as the host answers; empty: the default font
        idle()
        conn.takeSent()
        val all = views(compose.activity.window.decorView)

        val terminal = all.filterIsInstance<RemoteTerminalView>().single()
        for (code in listOf(KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_O, KeyEvent.KEYCODE_W)) {
            assertTrue("taken before the input method", terminal.dispatchKeyEventPreIme(ev(KeyEvent.ACTION_DOWN, code)))
            assertTrue(terminal.dispatchKeyEventPreIme(ev(KeyEvent.ACTION_UP, code)))
        }
        assertEquals("now", conn.takeSent().filterIsInstance<Message.TermInput>().joinToString("") { String(it.data) })

        val video = all.filterIsInstance<RemoteWindowView>().single()
        assertTrue(video.dispatchKeyEventPreIme(ev(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_N)))
        assertTrue(video.dispatchKeyEventPreIme(ev(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_N)))
        assertEquals(listOf(true, false), conn.takeSent().filterIsInstance<Message.Key>().map { it.down })

        // Android's own keys stay Android's: back, volume.
        for (code in listOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_VOLUME_UP)) {
            assertFalse(terminal.dispatchKeyEventPreIme(ev(KeyEvent.ACTION_DOWN, code)))
            assertFalse(video.dispatchKeyEventPreIme(ev(KeyEvent.ACTION_DOWN, code)))
        }
        // The on-screen keyboard asked for (⌨): letters go to it again.
        SoftKeyboard.requested = true
        assertFalse(terminal.dispatchKeyEventPreIme(ev(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_N)))
        SoftKeyboard.requested = false
    }
}

/** Without a hardware keyboard nothing changes: the views are text fields for the on-screen keyboard. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-xhdpi-nokeys")
class NoHardwareKeyboardTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun theViewsStayTextFields() {
        SoftKeyboard.requested = false
        assertFalse(SoftKeyboard.hardware(compose.activity))
        assertTrue(SoftKeyboard.editor(compose.activity))
    }
}
