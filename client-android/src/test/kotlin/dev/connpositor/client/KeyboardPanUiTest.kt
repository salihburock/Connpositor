package dev.connpositor.client

import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.VideoCodec
import dev.connpositor.protocol.WindowInfo
import dev.connpositor.protocol.WindowKind
import org.junit.After
import org.junit.Assert.assertEquals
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

/** A landscape phone (393 dp high) with the on-screen keyboard up: the desktop slides, never shrinks. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w873dp-h393dp-land-xxhdpi")
class KeyboardPanUiTest {
    @get:Rule
    val compose = createComposeRule()
    private lateinit var conn: HostConnection
    private val keyboardDp = 180

    private fun idle(ms: Long = 400) {
        repeat((ms / 16).toInt()) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.mainClock.advanceTimeBy(16)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Before
    fun setUp() {
        KeyboardInsets.forTests = 0
        KeyboardPan.manual = null
        conn = HostConnection(
            ConnectParams("127.0.0.1", 1, null, name = "laptop"), Identity.loadOrCreate(Files.createTempDirectory("kbd").toFile(), "t", "t"),
            "test", 2400, 1080, 2.75f, listOf(VideoCodec.HEVC), 4,
        )
        conn.screen.value = Rect(0, 0, 2560, 1440)
        conn.receive(Message.Desktops(0, listOf("Main")))
        // A chat-like window in the lower half of the laptop's screen, active there.
        conn.receive(Message.WindowUpsert(WindowInfo(1, "org.kde.konsole", "Konsole", WindowKind.VIDEO, Rect(300, 600, 1600, 800), Rect(300, 630, 1600, 770), false, true, 1f, 1)))
        compose.setContent {
            Box(Modifier.fillMaxSize()) {
                Workspace(conn, 4, TouchMode.POINTER, {}, {})
                // Where the on-screen keyboard would be, for the screenshot.
                if ((KeyboardInsets.forTests ?: 0) > 0) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(keyboardDp.dp).background(Color(0xFF3A3F44)))
            }
        }
        idle()
    }

    @After
    fun tearDown() {
        KeyboardInsets.forTests = null
        KeyboardPan.manual = null
    }

    private fun titleBar() = compose.onNodeWithTag("titlebar-1").fetchSemanticsNode().boundsInRoot

    @Test
    fun theDesktopSlidesUpInsteadOfShrinking() {
        val before = titleBar()
        compose.onNodeWithTag("keyboard-scroll").assertDoesNotExist()

        val keyboardPx = (keyboardDp * 3) // xxhdpi
        KeyboardInsets.forTests = keyboardPx
        idle()
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val up = titleBar()
        // Same size, moved up.
        assertEquals(before.width, up.width, 1f)
        assertTrue("moved up: $before -> $up", up.top < before.top - 10)
        // The window's bottom (its typing area) sits just above the keyboard.
        val scale = up.width / 1600f // the title bar spans the frame (1600 × 800 laptop px)
        val windowBottom = up.top + 800f * scale
        val keyboardTop = root.bottom - keyboardPx
        assertTrue("window bottom $windowBottom above keyboard $keyboardTop", windowBottom <= keyboardTop + 2)
        compose.onNodeWithTag("keyboard-scroll").assertExists()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/keyboard-landscape.png")

        // Dragging the scrollbar to the top shows the desktop as it was.
        compose.onNodeWithTag("keyboard-scroll").performTouchInput {
            down(Offset(centerX, bottom - 5f)); moveBy(Offset(0f, -40f)); moveTo(Offset(centerX, -2000f)); up()
        }
        idle()
        assertEquals(0f, KeyboardPan.manual!!, 0.001f)
        assertEquals(before.top, titleBar().top, 1f)

        // A double tap follows the typing line again.
        compose.onNodeWithTag("keyboard-scroll").performTouchInput { click(center) }
        idle(100)
        compose.onNodeWithTag("keyboard-scroll").performTouchInput { click(center) }
        idle()
        assertEquals(null, KeyboardPan.manual)
        assertEquals(up.top, titleBar().top, 1f)

        // Keyboard gone: back in place, no scrollbar.
        KeyboardInsets.forTests = 0
        idle()
        assertEquals(before.top, titleBar().top, 1f)
        compose.onNodeWithTag("keyboard-scroll").assertDoesNotExist()
    }
}
