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
import dev.connpositor.protocol.TermStyle
import dev.connpositor.protocol.VideoCodec
import dev.connpositor.protocol.WindowAction
import dev.connpositor.protocol.WindowInfo
import dev.connpositor.protocol.WindowKind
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

/**
 * Alt+Tab typed on a hardware keyboard, through the app's real views as Android delivers it: Alt
 * before the input method (preIme), Tab through the accessibility capture (dispatched to the
 * activity), from a video window and from a native Konsole view.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-xhdpi")
class SwitcherKeysTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var conn: HostConnection

    private fun idle() = repeat(20) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeBy(16)
    }

    private fun setUp(activeWid: Int) {
        conn = HostConnection(
            ConnectParams("127.0.0.1", 1, null, name = "laptop"), Identity.loadOrCreate(Files.createTempDirectory("keys").toFile(), "t", "t"),
            "test", 2560, 1600, 2f, listOf(VideoCodec.HEVC), 4,
        )
        conn.screen.value = Rect(0, 0, 2560, 1440)
        fun window(wid: Int, kind: WindowKind, app: String) = conn.receive(
            Message.WindowUpsert(WindowInfo(wid, app, app, kind, Rect(200 * wid, 100, 1200, 800), Rect(200 * wid, 130, 1200, 770), false, wid == activeWid, 1f, if (wid == activeWid) 9 else wid)),
        )
        window(1, WindowKind.VIDEO, "chrome")
        window(2, WindowKind.TERMINAL, "konsole")
        KeyboardFocus.wid = null
        compose.setContent { Workspace(conn, 4, TouchMode.POINTER, {}, {}) }
        idle()
        conn.receive(Message.TermAttached(2, 80, 24, TermStyle("monospace", 10f, -1, 0xFF202020.toInt(), List(16) { -1 }, 1f, false)))
        idle()
        conn.takeSent()
    }

    private fun views(v: View): List<View> = listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { views(g.getChildAt(it)) } } ?: emptyList())
    private fun focused(): View = views(compose.activity.window.decorView).first { it.isFocused && (it is RemoteWindowView || it is RemoteTerminalView) }

    private val alt = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON

    /** A key as a hardware keyboard delivers it: preIme on the focused view, else the activity (as MainActivity). */
    private fun key(action: Int, code: Int, meta: Int, viaCapture: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        val e = KeyEvent(now, now, action, code, 0, meta, 1, 0, 0, android.view.InputDevice.SOURCE_KEYBOARD)
        if (viaCapture || !focused().dispatchKeyEventPreIme(e)) compose.activity.dispatchKeyEvent(e)
        // As MainActivity: a release no view took is released on the laptop (KeyMap: by key code here).
        if (action == KeyEvent.ACTION_UP) KeyMap.evdev(e)?.let { conn.releaseKey(it) }
        idle()
    }

    private fun altTab(altFirstUp: Boolean) {
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, alt)
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB, alt, viaCapture = true)
        assertTrue("the switcher opens", conn.switcher.open)
        if (altFirstUp) {
            key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ALT_LEFT, 0)
            key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_TAB, 0, viaCapture = true)
        } else {
            key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_TAB, alt, viaCapture = true)
            key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ALT_LEFT, 0)
        }
    }

    private fun check(from: Int, to: Int, altFirstUp: Boolean) {
        setUp(activeWid = from)
        assertEquals(from, (focused() as? RemoteWindowView)?.let { 1 } ?: 2)
        altTab(altFirstUp)
        val sent = conn.takeSent()
        assertFalse("the switcher closed when Alt was released; sent: $sent", conn.switcher.open)
        assertEquals(listOf(Message.WindowCommand(to, WindowAction.ACTIVATE)), sent.filterIsInstance<Message.WindowCommand>())
        assertTrue("no Alt or Tab reached the laptop: $sent", sent.none { (it as? Message.Key)?.code in setOf(56, 15) || (it as? Message.GlobalKey)?.code in setOf(56, 15) })
    }

    @Test fun fromAVideoWindowToKonsole() = check(from = 1, to = 2, altFirstUp = false)
    @Test fun fromAVideoWindowToKonsoleAltReleasedFirst() = check(from = 1, to = 2, altFirstUp = true)
    @Test fun fromKonsoleToAVideoWindow() = check(from = 2, to = 1, altFirstUp = false)
    @Test fun fromKonsoleToAVideoWindowAltReleasedFirst() = check(from = 2, to = 1, altFirstUp = true)
}
