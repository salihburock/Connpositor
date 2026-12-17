package dev.connpositor.client

import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.termux.view.TerminalRenderer
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.TermStyle
import dev.connpositor.protocol.VideoCodec
import dev.connpositor.protocol.WindowInfo
import dev.connpositor.protocol.WindowKind
import org.junit.Assert.assertTrue
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.file.Files

/** A mirrored Konsole whose window (and grid) changes size keeps filling its window on the phone. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w393dp-h873dp-port-xxhdpi")
class TerminalResizeTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun idle() = repeat(10) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.waitForIdle()
    }

    private fun views(v: View): List<View> = listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { views(g.getChildAt(it)) } } ?: emptyList())

    private val style = TermStyle("monospace", 10f, -1, 0xFF202020.toInt(), List(16) { -1 }, 1f, false)

    private fun konsole(client: Rect) = Message.WindowUpsert(
        WindowInfo(2, "konsole", "Konsole", WindowKind.TERMINAL, Rect(client.x, client.y - 30, client.w, client.h + 30), client, false, true, 1f, 2),
    )

    /** How much of the view the grid covers, width and height (the larger must be ~1). */
    private fun fill(cols: Int, rows: Int): Pair<Float, Float> {
        val v = views(compose.activity.window.decorView).filterIsInstance<RemoteTerminalView>().single()
        val r = RemoteTerminalView::class.java.getDeclaredField("renderer").apply { isAccessible = true }.get(v) as TerminalRenderer
        return r.fontWidth * cols / v.width to r.fontLineSpacing.toFloat() * rows / v.height
    }

    private fun run(attachFirst: Boolean) {
        val conn = HostConnection(
            ConnectParams("127.0.0.1", 1, null, name = "laptop"), Identity.loadOrCreate(Files.createTempDirectory("resize").toFile(), "t", "t"),
            "test", 1080, 2400, 2.75f, listOf(VideoCodec.HEVC), 4,
        )
        conn.screen.value = Rect(0, 0, 2560, 1440)
        conn.receive(konsole(Rect(640, 300, 900, 800)))
        compose.setContent { Workspace(conn, 4, TouchMode.POINTER, {}, {}) }
        idle()
        conn.receive(Message.TermAttached(2, 100, 45, style))
        idle()
        conn.receive(Message.Font("monospace", ByteArray(0)))
        idle()
        val (w0, h0) = fill(100, 45)
        assertTrue("before: $w0 x $h0", maxOf(w0, h0) > 0.93f && w0 <= 1.001f && h0 <= 1.001f)
        // Konsole grows: the window and the grid change, in either order.
        if (attachFirst) {
            conn.receive(Message.TermAttached(2, 139, 67, style)); idle()
            conn.receive(konsole(Rect(640, 30, 1280, 1410))); idle()
        } else {
            conn.receive(konsole(Rect(640, 30, 1280, 1410))); idle()
            conn.receive(Message.TermAttached(2, 139, 67, style)); idle()
        }
        val (w, h) = fill(139, 67)
        assertTrue("after: $w x $h", maxOf(w, h) > 0.93f && w <= 1.001f && h <= 1.001f)
    }

    @Test
    fun rotatingKeepsTheTextFillingTheWindow() {
        val conn = HostConnection(
            ConnectParams("127.0.0.1", 1, null, name = "laptop"), Identity.loadOrCreate(Files.createTempDirectory("rotate").toFile(), "t", "t"),
            "test", 1080, 2400, 2.75f, listOf(VideoCodec.HEVC), 4,
        )
        conn.screen.value = Rect(0, 0, 2560, 1440)
        conn.receive(konsole(Rect(640, 30, 1280, 1410)))
        // The phone turned: the app's window changes shape (the activity handles rotation itself).
        var size by androidx.compose.runtime.mutableStateOf(androidx.compose.ui.unit.DpSize(393.dp, 840.dp))
        compose.setContent {
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.requiredSize(size)) { Workspace(conn, 4, TouchMode.POINTER, {}, {}) }
        }
        idle()
        conn.receive(Message.TermAttached(2, 139, 67, style)); idle()
        conn.receive(Message.Font("monospace", ByteArray(0))); idle()
        val v0 = views(compose.activity.window.decorView).filterIsInstance<RemoteTerminalView>().single()
        val sizes = mutableListOf("start ${v0.width}x${v0.height}")
        for ((name, s) in listOf("land" to androidx.compose.ui.unit.DpSize(840.dp, 393.dp), "port" to androidx.compose.ui.unit.DpSize(393.dp, 840.dp)).let { it + it }) {
            size = s
            idle()
            // A re-subscription (the view made again) gets a fresh TermAttached from the host.
            for (m in conn.takeSent()) if (m is Message.Subscribe && m.wid == 2) { conn.receive(Message.TermAttached(2, 139, 67, style)); idle() }
            val v = views(compose.activity.window.decorView).filterIsInstance<RemoteTerminalView>().single()
            sizes += "$name ${v.width}x${v.height} parent ${(v.parent as View).width}x${(v.parent as View).height}" + if (v !== v0) " (new view)" else ""
            val (w, h) = fill(139, 67)
            assertTrue("$sizes -> fill $w x $h", maxOf(w, h) > 0.93f && w <= 1.001f && h <= 1.001f)
        }
        println(sizes)
    }

    @Test fun gridThenWindow() = run(attachFirst = true)

    @Test fun windowThenGrid() = run(attachFirst = false)
}
