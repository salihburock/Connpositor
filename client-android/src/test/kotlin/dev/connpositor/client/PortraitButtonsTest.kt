package dev.connpositor.client

import android.os.Looper
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.VideoCodec
import dev.connpositor.protocol.WindowAction
import dev.connpositor.protocol.WindowInfo
import dev.connpositor.protocol.WindowKind
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.file.Files

/** The phone in portrait (393 × 873 dp): the title-bar and workspace buttons answer taps. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w393dp-h873dp-port-xxhdpi")
class PortraitButtonsTest {
    @get:Rule
    val compose = createComposeRule()

    private fun idle() = repeat(20) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeBy(16)
    }

    @Test
    fun minimizeAndWorkspaceButtonsWork() {
        val conn = HostConnection(
            ConnectParams("127.0.0.1", 1, null, name = "laptop"), Identity.loadOrCreate(Files.createTempDirectory("portrait").toFile(), "t", "t"),
            "test", 1080, 2400, 2.75f, listOf(VideoCodec.HEVC), 4,
        )
        conn.screen.value = Rect(0, 0, 2560, 1440)
        conn.receive(Message.Desktops(0, listOf("Main", "Work", "Games")))
        conn.receive(Message.WindowUpsert(WindowInfo(1, "chrome", "Chrome", WindowKind.VIDEO, Rect(200, 150, 1800, 1100), Rect(200, 180, 1800, 1070), false, true, 1f, 1)))
        compose.setContent { Workspace(conn, 4, TouchMode.POINTER, {}, {}) }
        idle()
        // The on-screen keyboard opens and closes first (as on the phone before the buttons died).
        KeyboardInsets.forTests = 900
        idle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/portrait-keyboard.png")
        KeyboardInsets.forTests = 0
        idle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/portrait-buttons.png")
        conn.takeSent()
        compose.onAllNodesWithText("–").onFirst().performClick()
        idle()
        val afterMinimize = conn.takeSent()
        compose.onAllNodesWithText("2").onFirst().performClick()
        idle()
        val afterDesktop = conn.takeSent()
        assertTrue("minimize: $afterMinimize", afterMinimize.contains(Message.WindowCommand(1, WindowAction.MINIMIZE)))
        assertTrue("workspace 2: $afterDesktop", afterDesktop.contains(Message.SetDesktop(1)))
        KeyboardInsets.forTests = null
    }
}
