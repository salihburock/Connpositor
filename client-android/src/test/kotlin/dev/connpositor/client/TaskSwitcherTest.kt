package dev.connpositor.client

import android.os.Looper
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.PointerAction
import dev.connpositor.protocol.Rect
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

/** The app's own Alt+Tab, fed key messages as the views and the accessibility capture send them. */
class TaskSwitcherTest {
    private val windows = linkedMapOf<Int, WindowInfo>()
    private val laptopDown = HashSet<Int>()
    private val sent = mutableListOf<Message>()
    private val s = TaskSwitcher({ windows.values }, { it in laptopDown })

    private val alt = 56; private val tab = 15; private val shift = 42; private val ctrl = 29
    private val esc = 1; private val f4 = 62; private val t = 20; private val grave = 41

    private fun window(wid: Int, app: String, active: Boolean = false, minimized: Boolean = false, stack: Int = wid) {
        if (active) windows.replaceAll { _, w -> w.copy(active = false) }
        windows[wid] = WindowInfo(wid, app, "$app $wid", WindowKind.VIDEO, Rect(0, 0, 100, 100), Rect(0, 0, 100, 100), minimized, active, 1f, stack, appId = "$app.desktop")
        s.windowsChanged(windows.values)
    }

    /** Sends like HostConnection: through the switcher, keeping track of what the laptop holds. */
    private fun send(m: Message) {
        for (x in s.process(m)) {
            when (x) {
                is Message.Key -> if (x.down) laptopDown += x.code else laptopDown -= x.code
                is Message.GlobalKey -> if (x.down) laptopDown += x.code else laptopDown -= x.code
                else -> {}
            }
            sent += x
        }
    }
    private fun key(code: Int, down: Boolean) = send(Message.Key(1, code, down))
    private fun tap(code: Int) { key(code, true); key(code, false) }
    private fun take() = sent.toList().also { sent.clear() }

    private fun setUpThree() {
        window(1, "dolphin"); window(2, "konsole"); window(3, "firefox")
        window(3, "firefox", active = true); window(2, "konsole", active = true); window(1, "dolphin", active = true)
        // Most recently used: 1, 2, 3
    }

    @Test
    fun altTabSwitchesToThePreviousWindowWithoutTheLaptopSeeingAltOrTab() {
        setUpThree()
        key(alt, true); tap(tab)
        assertTrue(s.open)
        assertEquals(listOf(1, 2, 3), s.items.map { it.wid })
        assertEquals(1, s.selected)
        assertTrue(take().isEmpty())
        key(alt, false)
        assertFalse(s.open)
        assertEquals(listOf(Message.WindowCommand(2, WindowAction.ACTIVATE)), take())
        assertTrue(laptopDown.isEmpty())
    }

    @Test
    fun tabWalksAndWrapsShiftGoesBackEscCancels() {
        setUpThree()
        key(alt, true); tap(tab); tap(tab)
        assertEquals(2, s.selected)
        tap(tab)
        assertEquals(0, s.selected) // wrapped
        key(shift, true); tap(tab); key(shift, false)
        assertEquals(2, s.selected)
        tap(esc)
        assertFalse(s.open)
        key(alt, false)
        // Nothing reached the laptop (Shift pressed in the switcher stays here too); nothing activated.
        assertTrue(take().isEmpty())
    }

    @Test
    fun altShiftTabStartsAtTheLastWindow() {
        setUpThree()
        key(alt, true); key(shift, true); tap(tab)
        assertEquals(2, s.selected)
        key(shift, false); key(alt, false)
        assertEquals(Message.WindowCommand(3, WindowAction.ACTIVATE), take().last())
    }

    @Test
    fun aMinimizedWindowIsRestored() {
        setUpThree()
        window(2, "konsole", minimized = true)
        key(alt, true); tap(tab); key(alt, false)
        assertEquals(listOf(Message.WindowCommand(2, WindowAction.UNMINIMIZE)), take())
    }

    @Test
    fun altGraveWalksTheActiveApplicationsWindows() {
        setUpThree()
        window(4, "dolphin"); window(4, "dolphin", active = true)
        key(alt, true); tap(grave)
        assertEquals(listOf(4, 1), s.items.map { it.wid })
        key(alt, false)
        assertEquals(listOf(Message.WindowCommand(1, WindowAction.ACTIVATE)), take())
    }

    @Test
    fun otherAltCombinationsStillReachTheLaptopInOrder() {
        setUpThree()
        // A lone Alt: press and release, as typed.
        key(alt, true); key(alt, false)
        assertEquals(listOf(Message.Key(1, alt, true), Message.Key(1, alt, false)), take())
        // Alt+F4.
        key(alt, true); key(f4, true); key(f4, false); key(alt, false)
        assertEquals(listOf(alt to true, f4 to true, f4 to false, alt to false), take().map { (it as Message.Key).code to it.down })
        // Ctrl+Alt+T: Ctrl, Alt, T in that order.
        key(ctrl, true); key(alt, true); key(t, true); key(t, false); key(alt, false); key(ctrl, false)
        assertEquals(listOf(ctrl to true, alt to true, t to true, t to false, alt to false, ctrl to false), take().map { (it as Message.Key).code to it.down })
        // Ctrl+Alt+Tab is not the switcher: the laptop gets it.
        key(ctrl, true); key(alt, true); tap(tab); key(alt, false); key(ctrl, false)
        assertFalse(s.open)
        assertEquals(listOf(ctrl to true, alt to true, tab to true, tab to false, alt to false, ctrl to false), take().map { (it as Message.Key).code to it.down })
    }

    @Test
    fun altClickSendsAltFirstButHoveringDoesNot() {
        setUpThree()
        key(alt, true)
        send(Message.Pointer(1, PointerAction.MOVE, 0.5f, 0.5f))
        assertEquals(1, take().size) // just the move; Alt still held back
        send(Message.Pointer(1, PointerAction.DOWN, 0.5f, 0.5f))
        assertEquals(listOf(true, false), take().map { it is Message.Key })
        key(alt, false)
        assertEquals(listOf(Message.Key(1, alt, false)), take())
    }

    @Test
    fun theAccessibilityCapturesDuplicateAltEventsAreAbsorbed() {
        setUpThree()
        key(alt, true) // the view
        send(Message.GlobalKey(alt, true)); send(Message.GlobalKey(tab, true)); send(Message.GlobalKey(tab, false)) // the capture
        assertTrue(s.open)
        send(Message.GlobalKey(alt, false)) // the capture lets go of Alt …
        key(alt, false) // … and so does the view
        assertEquals(listOf(Message.WindowCommand(2, WindowAction.ACTIVATE)), take())
    }

    @Test
    fun recentlyUsedOrderFollowsActivation() {
        setUpThree()
        window(3, "firefox", active = true)
        key(alt, true); tap(tab)
        assertEquals(listOf(3, 1, 2), s.items.map { it.wid })
        key(alt, false)
        // A closed window leaves the list.
        windows.remove(1); s.windowsChanged(windows.values)
        key(alt, true); tap(tab)
        assertEquals(listOf(3, 2), s.items.map { it.wid })
    }
}

/** The switcher on screen: shown at once on Alt+Tab, a tap picks a window. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-xhdpi")
class TaskSwitcherUiTest {
    @get:Rule
    val compose = createComposeRule()

    private fun idle() = repeat(20) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeBy(16)
    }

    @Test
    fun altTabShowsTheSwitcherAndATapPicks() {
        val conn = HostConnection(
            ConnectParams("127.0.0.1", 1, null, name = "laptop"), Identity.loadOrCreate(Files.createTempDirectory("switcher").toFile(), "t", "t"),
            "test", 2560, 1600, 2f, listOf(VideoCodec.HEVC), 4,
        )
        conn.screen.value = Rect(0, 0, 2560, 1440)
        for ((wid, app) in listOf(1 to "Dolphin", 2 to "Konsole", 3 to "Firefox")) {
            conn.receive(Message.WindowUpsert(WindowInfo(wid, app.lowercase(), "$app — window $wid", WindowKind.VIDEO, Rect(100 * wid, 100 * wid, 1200, 800), Rect(100 * wid, 100 * wid + 30, 1200, 770), false, wid == 1, 1f, wid, icon = app.lowercase())))
        }
        compose.setContent { Workspace(conn, 4, TouchMode.POINTER, {}, {}) }
        idle()
        conn.takeSent()
        conn.send(Message.GlobalKey(56, true))
        conn.send(Message.GlobalKey(15, true))
        conn.send(Message.GlobalKey(15, false))
        idle()
        compose.onNodeWithTag("task-switcher").assertExists()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/task-switcher.png")
        assertTrue(conn.takeSent().none { it is Message.GlobalKey || it is Message.Key })
        compose.onNodeWithTag("switcher-item-1").performClick()
        idle()
        compose.onNodeWithTag("task-switcher").assertDoesNotExist()
        conn.send(Message.GlobalKey(56, false))
        // Window 1 is already the active one: nothing to do; picking window 3 activates it.
        assertTrue(conn.takeSent().none { it is Message.WindowCommand || it is Message.GlobalKey })
        conn.send(Message.GlobalKey(56, true)); conn.send(Message.GlobalKey(15, true)); conn.send(Message.GlobalKey(15, false))
        idle()
        compose.onNodeWithTag("switcher-item-3").performClick()
        idle()
        assertEquals(listOf(Message.WindowCommand(3, WindowAction.ACTIVATE)), conn.takeSent().filterIsInstance<Message.WindowCommand>())
    }
}
