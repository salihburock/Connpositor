package dev.connpositor.client

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.VideoCodec
import dev.connpositor.protocol.WindowInfo
import dev.connpositor.protocol.WindowKind
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.file.Files

/** Typing follows the laptop's active window (a Konsole opened with Ctrl+Alt+T, the next window after closing one). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-xhdpi")
class FocusFollowTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun idle() = repeat(20) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeBy(16)
    }

    @Test
    fun keysGoWhereTheLaptopsFocusIs() {
        val conn = HostConnection(
            ConnectParams("127.0.0.1", 1, null, name = "laptop"), Identity.loadOrCreate(Files.createTempDirectory("focus").toFile(), "t", "t"),
            "test", 2560, 1600, 2f, listOf(VideoCodec.HEVC), 4,
        )
        conn.screen.value = Rect(0, 0, 2560, 1440)
        fun window(wid: Int, active: Boolean) = conn.receive(
            Message.WindowUpsert(WindowInfo(wid, "org.kde.konsole", "Konsole $wid", WindowKind.VIDEO, Rect(100 * wid, 100, 900, 700), Rect(100 * wid, 130, 900, 670), false, active, 1f, wid)),
        )
        KeyboardFocus.wid = null
        window(1, active = true)
        compose.setContent { Workspace(conn, 4, TouchMode.POINTER, {}, {}) }
        idle()
        // The window view that has Android's focus (the one keys go to).
        fun views(v: android.view.View): List<RemoteWindowView> = (v as? RemoteWindowView)?.let { listOf(it) }
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).flatMap { views(g.getChildAt(it)) } } ?: emptyList()
        fun focusedWid(): Int? = views(compose.activity.window.decorView).firstOrNull { it.isFocused }?.let { v ->
            RemoteWindowView::class.java.getDeclaredField("wid").apply { isAccessible = true }.getInt(v)
        }
        assertEquals(1, focusedWid())
        // Ctrl+Alt+T on the laptop: a new Konsole, active there.
        window(1, active = false)
        window(2, active = true)
        idle()
        assertEquals(2, KeyboardFocus.wid)
        assertEquals(2, focusedWid())
        // That Konsole closes: the laptop activates the first one again.
        conn.receive(Message.WindowRemoved(2))
        window(1, active = true)
        idle()
        assertEquals(1, focusedWid())
    }
}
