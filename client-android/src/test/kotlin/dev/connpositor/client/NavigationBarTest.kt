package dev.connpositor.client

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.VideoCodec
import dev.connpositor.protocol.WindowInfo
import dev.connpositor.protocol.WindowKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.file.Files

/** Android's navigation bar staying on screen (seen on a HONOR tablet): the taskbar goes above it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-xhdpi")
class NavigationBarTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun idle() = repeat(10) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeBy(16)
    }

    private fun views(v: View): List<View> = listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { views(g.getChildAt(it)) } } ?: emptyList())

    private fun navigationBar(px: Int, visible: Boolean) {
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, if (visible) px else 0))
            .setInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, px))
            .setVisible(WindowInsetsCompat.Type.navigationBars(), visible)
            .build()
        val root = views(compose.activity.window.decorView).first { it is AbstractComposeView }
        ViewCompat.dispatchApplyWindowInsets(root, insets)
        idle()
    }

    @Test
    fun theTaskbarMovesAboveAStayingNavigationBar() {
        WindowCompat.setDecorFitsSystemWindows(compose.activity.window, false)
        val conn = HostConnection(
            ConnectParams("127.0.0.1", 1, null, name = "laptop"), Identity.loadOrCreate(Files.createTempDirectory("nav").toFile(), "t", "t"),
            "test", 2560, 1600, 2f, listOf(VideoCodec.HEVC), 4,
        )
        conn.screen.value = Rect(0, 0, 2560, 1440)
        conn.receive(Message.WindowUpsert(WindowInfo(1, "chrome", "Chrome", WindowKind.VIDEO, Rect(100, 100, 1200, 800), Rect(100, 130, 1200, 770), false, true, 1f, 1)))
        compose.setContent { Workspace(conn, 4, TouchMode.POINTER, {}, {}) }
        idle()
        val bottom = compose.onRoot().fetchSemanticsNode().boundsInRoot.bottom
        assertEquals(bottom, compose.onNodeWithTag("taskbar").fetchSemanticsNode().boundsInRoot.bottom, 1f)

        navigationBar(96, visible = true)
        val raised = compose.onNodeWithTag("taskbar").fetchSemanticsNode().boundsInRoot.bottom
        assertEquals("taskbar above the 96 px bar", bottom - 96, raised, 1f)

        // Hidden again (or only swiped in for a moment, which does not count as visible): back down.
        navigationBar(96, visible = false)
        assertTrue(compose.onNodeWithTag("taskbar").fetchSemanticsNode().boundsInRoot.bottom >= bottom - 1)
    }
}
