package dev.connpositor.client

import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.PointerAction
import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.VideoCodec
import dev.connpositor.protocol.WindowInfo
import dev.connpositor.protocol.WindowKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.file.Files

/** The trackpad's rules without a screen: pointer movement, clicks, scrolling, gestures, sizing. */
class TrackpadTest {
    private val screen = Rect(0, 0, 2560, 1440)
    private val sent = mutableListOf<Message.ScreenPointer>()
    private val pad = Trackpad({ screen }) { sent += it }

    @Before fun reset() { VirtualPointer.x = -1f; VirtualPointer.y = -1f }
    @After fun tearDown() = reset()

    @Test
    fun startsInTheMiddleAndMovesFasterWhenSwipedFaster() {
        pad.gain = 4f
        pad.move(10f, 0f, 100) // slow: 0.1 dp/ms
        assertEquals(1280f + 10 * 4f * 1.15f, VirtualPointer.x, 0.01f)
        assertEquals(720f, VirtualPointer.y, 0.01f)
        val slow = VirtualPointer.x - 1280f
        VirtualPointer.x = 1280f
        pad.move(10f, 0f, 2) // fast: 5 dp/ms, acceleration capped at 3.5x
        assertEquals(10 * 4f * 3.5f, VirtualPointer.x - 1280f, 0.01f)
        assertTrue(VirtualPointer.x - 1280f > slow * 3)
        // Messages carry screen fractions.
        assertEquals(PointerAction.MOVE, sent.last().action)
        assertEquals(VirtualPointer.x / 2560, sent.last().x, 0.0001f)
    }

    @Test
    fun aSlowSwipeAcrossCoversThreeQuartersOfTheScreen() {
        VirtualPointer.x = 0f
        VirtualPointer.y = 720f
        pad.fitTo(380f)
        pad.move(380f, 0f, 1_000_000) // very slow: no acceleration
        assertEquals(0.75f * 2560, VirtualPointer.x, 2f)
    }

    @Test
    fun staysOnTheScreen() {
        pad.move(-100000f, 100000f, 1)
        assertEquals(0f, VirtualPointer.x, 0f)
        assertEquals(1439f, VirtualPointer.y, 0f)
    }

    @Test
    fun clicksAndScrollsWhereThePointerIs() {
        pad.click(Trackpad.BTN_RIGHT)
        assertEquals(listOf(PointerAction.DOWN, PointerAction.UP), sent.map { it.action })
        assertTrue(sent.all { it.button == Trackpad.BTN_RIGHT && it.x == 0.5f && it.y == 0.5f })
        sent.clear()
        // Two fingers down 48 dp: content follows the fingers (natural scrolling), two notches up.
        pad.scroll(0f, 48f)
        assertEquals(2f, sent.single().scrollY, 0.001f)
        sent.clear()
        // Fingers to the right: the content moves right, i.e. scroll left.
        pad.scroll(24f, 0f)
        assertEquals(-1f, sent.single().scrollX, 0.001f)
    }

    @Test
    fun tapThenPressDrags() {
        pad.tapped(1000, Offset(100f, 100f))
        assertTrue(pad.dragStarts(1200, Offset(110f, 105f), slop = 8f))
        assertTrue(!pad.dragStarts(1400, Offset(110f, 105f), slop = 8f)) // too late
        assertTrue(!pad.dragStarts(1200, Offset(300f, 100f), slop = 8f)) // too far
    }

    @Test
    fun threeFingerSwipesAreKWinsTouchpadGestures() {
        assertEquals("kde:kwin/Overview", threeFingerAction(5f, -100f, 48f))
        assertEquals("do:show-desktop", threeFingerAction(0f, 100f, 48f))
        assertEquals("do:desktop-next", threeFingerAction(-100f, 10f, 48f))
        assertEquals("do:desktop-prev", threeFingerAction(100f, -10f, 48f))
        assertNull(threeFingerAction(20f, 20f, 48f))
    }

    @Test
    fun deckTakesWhatTheContentLeaves() {
        val desktop = Rect(0, 0, 2560, 1440)
        // Portrait phone, 393 × 800 dp: a 16:9 desktop is 221 dp high, the deck gets the rest.
        assertEquals(800f - 393f * 1440 / 2560, deckHeight(SidebarMode.AUTO, 393.dp, 800.dp, desktop).value, 0.01f)
        // A ⛶ window that is taller leaves less, and none if under the minimum.
        assertEquals(800f - 393f, deckHeight(SidebarMode.AUTO, 393.dp, 800.dp, Rect(0, 0, 1000, 1000)).value, 0.01f)
        assertEquals(0f, deckHeight(SidebarMode.AUTO, 393.dp, 800.dp, Rect(0, 0, 1000, 1700)).value, 0f)
        // "Always": at least 220 dp; "off" and landscape: none.
        assertEquals(220f, deckHeight(SidebarMode.ALWAYS, 393.dp, 800.dp, Rect(0, 0, 1000, 1700)).value, 0f)
        assertEquals(0f, deckHeight(SidebarMode.OFF, 393.dp, 800.dp, desktop).value, 0f)
        assertEquals(0f, deckHeight(SidebarMode.AUTO, 873.dp, 393.dp, desktop).value, 0f)
    }
}

/** The deck in the app on a portrait phone (the POCO X3's 393 × 873 dp), fed with made-up windows. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w393dp-h873dp-port-xxhdpi")
class ControlDeckUiTest {
    @get:Rule
    val compose = createComposeRule()
    private lateinit var conn: HostConnection

    private fun idle(ms: Long = 400) {
        repeat((ms / 16).toInt()) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.mainClock.advanceTimeBy(16)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Before
    fun setUp() {
        VirtualPointer.x = -1f
        VirtualPointer.y = -1f
        conn = HostConnection(
            ConnectParams("127.0.0.1", 1, null, name = "laptop"), Identity.loadOrCreate(Files.createTempDirectory("deck").toFile(), "t", "t"),
            "test", 1080, 2400, 2.75f, listOf(VideoCodec.HEVC), 4,
        )
        conn.screen.value = Rect(0, 0, 2560, 1440)
        conn.receive(Message.Desktops(0, listOf("Main", "Work")))
        conn.receive(
            Message.WindowUpsert(WindowInfo(1, "org.kde.konsole", "Konsole", WindowKind.VIDEO, Rect(200, 150, 1600, 1000), Rect(200, 180, 1600, 970), false, true, 1f, 1)),
        )
        compose.setContent { Workspace(conn, 4, TouchMode.POINTER, {}, {}) }
        idle()
        conn.takeSent()
    }

    @After
    fun tearDown() {
        VirtualPointer.x = -1f
        VirtualPointer.y = -1f
    }

    private fun pointers() = conn.takeSent().filterIsInstance<Message.ScreenPointer>()

    @Test
    fun trackpadMovesClicksAndScrollsTheLaptopsMouse() {
        val pad = compose.onNodeWithTag("trackpad")
        // One finger across: the pointer moves right, shown on the desktop.
        pad.performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(30f, 0f), delayMillis = 16) }
            up()
        }
        idle()
        val moves = pointers()
        assertTrue(moves.isNotEmpty() && moves.all { it.action == PointerAction.MOVE })
        assertTrue(moves.last().x > 0.55f)
        assertEquals(0.5f, moves.last().y, 0.001f)
        compose.onNodeWithTag("virtual-pointer").assertExists()
        // The arrow is on the desktop (below the deck), where the pointer is.
        val arrow = compose.onNodeWithTag("virtual-pointer").fetchSemanticsNode().boundsInRoot
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val deck = compose.onNodeWithTag("trackpad").fetchSemanticsNode().boundsInRoot
        assertTrue("$arrow in $root below $deck", arrow.left < root.right - 10 && arrow.top > deck.bottom && arrow.bottom < root.bottom)
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/deck-portrait.png")

        // A tap: a left click there.
        pad.performTouchInput { down(center); advanceEventTime(60); up() }
        idle()
        assertEquals(listOf(PointerAction.DOWN to Trackpad.BTN_LEFT, PointerAction.UP to Trackpad.BTN_LEFT), pointers().map { it.action to it.button })

        // A two-finger tap: a right click.
        idle(500)
        pad.performTouchInput {
            down(0, center); down(1, center + Offset(60f, 0f)); advanceEventTime(60); up(0); up(1)
        }
        idle()
        assertEquals(listOf(PointerAction.DOWN to Trackpad.BTN_RIGHT, PointerAction.UP to Trackpad.BTN_RIGHT), pointers().map { it.action to it.button })

        // Two fingers moving down: scrolling up (natural), nothing clicked.
        pad.performTouchInput {
            down(0, center); down(1, center + Offset(60f, 0f))
            repeat(6) { moveBy(0, Offset(0f, 20f), 0); moveBy(1, Offset(0f, 20f), 16) }
            up(0); up(1)
        }
        idle()
        val scrolls = pointers()
        assertTrue(scrolls.isNotEmpty() && scrolls.all { it.action == PointerAction.SCROLL })
        assertTrue(scrolls.sumOf { it.scrollY.toDouble() } > 0)
    }

    @Test
    fun threeFingersUpOpenTheOverview() {
        compose.onNodeWithTag("trackpad").performTouchInput {
            down(0, center - Offset(80f, 0f)); down(1, center); down(2, center + Offset(80f, 0f))
            repeat(8) { moveBy(0, Offset(0f, -30f), 0); moveBy(1, Offset(0f, -30f), 0); moveBy(2, Offset(0f, -30f), 16) }
            up(0); up(1); up(2)
        }
        idle()
        val sent = conn.takeSent()
        assertTrue(sent.toString(), sent.contains(Message.InvokeShortcut("kwin", "Overview")))
        assertTrue(sent.none { it is Message.ScreenPointer })
    }

    @Test
    fun mouseButtonsHoldWhileHeld() {
        compose.onNodeWithTag("mouse-Left").performTouchInput { down(center) }
        idle()
        assertEquals(listOf(PointerAction.DOWN), pointers().map { it.action })
        compose.onNodeWithTag("mouse-Left").performTouchInput { up() }
        idle()
        assertEquals(listOf(PointerAction.UP), pointers().map { it.action })
    }
}
