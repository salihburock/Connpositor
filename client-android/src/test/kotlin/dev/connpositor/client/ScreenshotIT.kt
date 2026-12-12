package dev.connpositor.client

import android.os.Looper
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.VideoCodec
import dev.connpositor.protocol.WindowAction
import dev.connpositor.protocol.WindowKind
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Renders the real client UI (Compose workspace, terminal view, file browser) on the JVM, connected
 * to a running connpositor-host on 127.0.0.1, and saves screenshots to build/outputs/roborazzi/.
 * Video windows stay black here (no MediaCodec on the JVM). Run with CONNPOSITOR_IT=1.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-xhdpi")
class ScreenshotIT {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var conn: HostConnection
    private val out = "build/outputs/roborazzi"

    @Before
    fun connect() {
        assumeTrue(System.getenv("CONNPOSITOR_IT") == "1")
        conn = HostConnection(LocalHost.params(), LocalHost.identity, "robolectric", 2560, 1600, 2f, listOf(VideoCodec.HEVC), 4)
        conn.assets.cacheDir = File("build/tmp/connpositor-assets").apply { mkdirs() }
        conn.start()
        settleUntil(10_000) { conn.state.value is ConnState.Connected && conn.windows.value.isNotEmpty() }
    }

    @After
    fun disconnect() {
        if (::conn.isInitialized) conn.close()
    }

    private fun settle(ms: Long) = settleUntil(ms) { false }

    /** Let network threads deliver while the main looper and Compose keep running. */
    private fun settleUntil(ms: Long, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.mainClock.advanceTimeBy(50)
            if (cond()) return
            Thread.sleep(50)
        }
    }

    private fun show(focus: Int?) {
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = BreezeDark.accent)) {
                Workspace(conn, 4, TouchMode.POINTER, {}, {}, initialFocus = focus)
            }
        }
    }

    @Test
    fun workspace() {
        show(null)
        settle(4000)
        compose.onRoot().captureRoboImage("$out/workspace.png")
    }

    @Test
    fun mirroredKonsoleTerminal() {
        val w = conn.windows.value.values.firstOrNull { it.kind == WindowKind.TERMINAL && !it.virtual }
        assumeTrue("no mirrored Konsole terminal open", w != null)
        show(w!!.wid)
        settle(5000)
        compose.onRoot().captureRoboImage("$out/terminal-mirrored.png")
    }

    @Test
    fun dolphinFiles() {
        val w = conn.windows.value.values.firstOrNull { it.kind == WindowKind.FILES }
        assumeTrue("no Dolphin window open", w != null)
        show(w!!.wid)
        settle(6000)
        compose.onRoot().captureRoboImage("$out/files.png")
    }

    @Test
    fun drawnWindow() {
        val w = conn.windows.value.values.filter { it.kind == WindowKind.DRAWN && !it.overlay }.maxByOrNull { it.stack }
        assumeTrue("no drawn (Qt plugin) window open", w != null)
        show(w!!.wid)
        settle(6000)
        compose.onRoot().captureRoboImage("$out/drawn.png")
    }

    @Test
    fun clientOwnedTerminal() {
        val before = conn.windows.value.keys
        conn.send(Message.NewTerminal(100, 30))
        settleUntil(5000) { conn.windows.value.values.any { it.virtual && it.wid !in before } }
        val w = conn.windows.value.values.first { it.virtual && it.wid !in before }
        show(w.wid)
        settle(2500)
        conn.send(
            Message.TermInput(
                w.wid,
                ("clear; printf '\\033[1;34mConnpositor\\033[0m native terminal — çğüşıö 你好\\n'; " +
                    "ls --color=always /usr/share | head -n 30 | column -c 140; git -C ~/gits/Connpositor status --short | head\r").toByteArray(),
            ),
        )
        settle(3000)
        compose.onRoot().captureRoboImage("$out/terminal-client-owned.png")
        conn.send(Message.WindowCommand(w.wid, WindowAction.CLOSE))
        settle(500)
    }
}
