package dev.connpositor.client

import android.os.Looper
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.VideoCodec
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The workspace with sidebars on a 20:9 phone (2400x1080 px at 1.35 = ~1778x800 dp) showing a 16:9
 * laptop desktop, without a host: the sidebars must sit in the free space beside the desktop.
 * Screenshots go to build/outputs/roborazzi/sidebar-*.png.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1778dp-h800dp-land-hdpi")
class SidebarScreenshotTest {
    @get:Rule
    val compose = createComposeRule()
    private val out = "build/outputs/roborazzi"

    private fun show(preset: String) {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        SidebarConfig(current = Actions.PRESETS.indexOfFirst { it.name == preset }).save(context)
        val conn = HostConnection(ConnectParams("127.0.0.1", 1, null), null, "test", 2400, 1080, 1.35f, listOf(VideoCodec.HEVC), 4)
        conn.screen.value = Rect(0, 0, 2560, 1440)
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = BreezeDark.accent)) {
                Workspace(conn, 4, TouchMode.POINTER, {}, {})
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
    }

    @Test
    fun desktopPresetFillsTheFreeSpace() {
        show("Desktop")
        compose.onNodeWithText("Overview").assertExists()
        compose.onNodeWithText("Clipboard").assertExists()
        compose.onRoot().captureRoboImage("$out/sidebar-desktop.png")
    }

    @Test
    fun gamepadPreset() {
        show("Gamepad")
        compose.onNodeWithText("A").assertExists()
        compose.onNodeWithText("LB").assertExists()
        compose.onRoot().captureRoboImage("$out/sidebar-gamepad.png")
    }

    @Test
    fun editingPreset() {
        show("Editing")
        compose.onRoot().captureRoboImage("$out/sidebar-editing.png")
    }

    @OptIn(ExperimentalRoborazziApi::class)
    @Test
    fun editorOpens() {
        show("Desktop")
        compose.onNodeWithText("⚙").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Restore default presets").assertExists()
        captureScreenRoboImage("$out/sidebar-editor.png")
        assertTrue(true)
    }
}
