package dev.connpositor.client

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import dev.connpositor.protocol.FrameReader
import dev.connpositor.protocol.FrameWriter
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.PROTOCOL_VERSION
import dev.connpositor.protocol.VideoCodec
import dev.connpositor.protocol.WindowAction
import dev.connpositor.protocol.WindowKind
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * End-to-end check of the terminal channel against a running connpositor-host on localhost:
 * the screen rebuilt by Termux's emulator from TermAttached/TermOutput must match what tmux shows.
 * Run with CONNPOSITOR_IT=1.
 */
class TerminalPipelineIT {
    private val tmuxSocket = "connpositor"

    @Test
    fun virtualTerminalScreenMatchesTmux() {
        assumeTrue(System.getenv("CONNPOSITOR_IT") == "1")
        val conn = TestConnection()
        val win = conn.newTerminal(90, 24)
        val wid = win.info.wid
        val session = win.info.title.substringAfter("(").substringBefore(")")
        conn.send(Message.Subscribe(wid))
        conn.send(Message.TermResize(wid, 90, 24))
        val emu = conn.emulatorFor(wid)
        Thread.sleep(1500)

        val script = "clear; printf '\\033[31mred\\033[0m \\033[1;32mbold-green\\033[0m çğüşıö 你好\\n'; " +
            "seq 1 40 | tail -n 12; printf 'wide: %s\\n' \"\$(printf '%.0s=' \$(seq 1 120))\"; echo end-of-test\r"
        conn.send(Message.TermInput(wid, script.toByteArray()))
        conn.pumpUntil(emu) { screen -> screenText(screen).any { it.trim() == "end-of-test" } }
        Thread.sleep(700)
        conn.pump(emu, 500)

        val expected = tmuxCapture(session)
        val actual = screenText(emu)
        compareScreens(expected, actual)

        conn.send(Message.WindowCommand(wid, WindowAction.CLOSE))
        conn.close()
    }

    @Test
    fun fullScreenAppMatchesTmux() {
        assumeTrue(System.getenv("CONNPOSITOR_IT") == "1")
        val conn = TestConnection()
        val win = conn.newTerminal(100, 30)
        val wid = win.info.wid
        val session = win.info.title.substringAfter("(").substringBefore(")")
        conn.send(Message.Subscribe(wid))
        conn.send(Message.TermResize(wid, 100, 30))
        val emu = conn.emulatorFor(wid)
        Thread.sleep(1500)
        // An alternate-screen app with cursor addressing and colours.
        conn.send(Message.TermInput(wid, "TERM=tmux-256color top -b -n 1 | head -n 25 > /tmp/connpositor-top.txt; less -S /tmp/connpositor-top.txt\r".toByteArray()))
        conn.pumpUntil(emu) { e -> e.isAlternateBufferActive && screenText(e).any { it.contains("PID") } }
        Thread.sleep(800)
        conn.pump(emu, 500)
        compareScreens(tmuxCapture(session), screenText(emu))

        // Leave the alternate screen and check the main screen comes back.
        conn.send(Message.TermInput(wid, "q".toByteArray()))
        conn.pumpUntil(emu) { !it.isAlternateBufferActive }
        Thread.sleep(500)
        conn.pump(emu, 400)
        compareScreens(tmuxCapture(session), screenText(emu))

        conn.send(Message.WindowCommand(wid, WindowAction.CLOSE))
        conn.close()
    }

    private fun compareScreens(expected: List<String>, actual: List<String>) {
        val rows = maxOf(expected.size, actual.size)
        val mismatches = (0 until rows).filter { (expected.getOrElse(it) { "" }).trimEnd() != (actual.getOrElse(it) { "" }).trimEnd() }
        if (mismatches.isNotEmpty()) {
            for (r in mismatches.take(10)) {
                println("row $r tmux: |${expected.getOrElse(r) { "" }.trimEnd()}|")
                println("row $r emu : |${actual.getOrElse(r) { "" }.trimEnd()}|")
            }
        }
        assertEquals("rows differing between tmux and the client emulator", emptyList<Int>(), mismatches)
    }

    private fun tmuxCapture(session: String): List<String> {
        val p = ProcessBuilder("tmux", "-L", tmuxSocket, "capture-pane", "-p", "-t", "=$session:").start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        p.waitFor(3, TimeUnit.SECONDS)
        return out.split('\n').dropLastWhile { it.isEmpty() }
    }

    private fun screenText(emu: TerminalEmulator): List<String> {
        val screen = emu.screen
        return (0 until emu.mRows).map { row -> screen.getSelectedText(0, row, emu.mColumns, row) ?: "" }
    }

    private class TestConnection {
        private val socket = dev.connpositor.protocol.Tls.clientSocket(
            dev.connpositor.protocol.Tls.context(LocalHost.identity, dev.connpositor.protocol.PinnedCertificate(LocalHost.hostFingerprint)),
            Socket("127.0.0.1", 47700), "127.0.0.1", 47700,
        )
        private val writer = FrameWriter(socket.getOutputStream())
        private val inbox = LinkedBlockingQueue<Message>()

        init {
            writer.write(Message.ClientHello(PROTOCOL_VERSION, false, "jvm-test", 2560, 1600, 2f, listOf(VideoCodec.HEVC), 4))
            val reader = FrameReader(socket.getInputStream())
            thread(isDaemon = true) {
                try {
                    while (true) inbox.add(reader.read() ?: break)
                } catch (_: Exception) {
                }
            }
        }

        fun send(m: Message) = writer.write(m)

        /** Open a client-owned terminal and wait for *its* window (not one left over from earlier runs). */
        fun newTerminal(cols: Int, rows: Int): Message.WindowUpsert {
            await { it is Message.Hello }
            Thread.sleep(300)
            val existing = HashSet<Int>()
            while (true) {
                val m = inbox.poll() ?: break
                if (m is Message.WindowUpsert) existing += m.info.wid
            }
            send(Message.NewTerminal(cols, rows))
            return await { it is Message.WindowUpsert && it.info.virtual && it.info.kind == WindowKind.TERMINAL && it.info.wid !in existing } as Message.WindowUpsert
        }

        fun await(timeoutMs: Long = 5000, pred: (Message) -> Boolean): Message {
            val end = System.currentTimeMillis() + timeoutMs
            while (true) {
                val m = inbox.poll(end - System.currentTimeMillis(), TimeUnit.MILLISECONDS) ?: error("timeout")
                if (pred(m)) return m
            }
        }

        /** Build an emulator from TermAttached and feed it the snapshot. */
        fun emulatorFor(wid: Int): TerminalEmulator {
            var attached = await { it is Message.TermAttached && it.wid == wid } as Message.TermAttached
            // Client-owned terminals get resized by TermResize; use the last attach.
            Thread.sleep(500)
            while (true) {
                val m = inbox.peek() ?: break
                if (m is Message.TermAttached && m.wid == wid) { attached = m; inbox.poll() } else break
            }
            val emu = TerminalEmulator(NullOutput, attached.cols, attached.rows, 10, 20, 2000, NullClient)
            pending = emu
            pendingWid = wid
            return emu
        }

        private val filter = TermStreamFilter()
        private var pending: TerminalEmulator? = null
        private var pendingWid = -1

        fun pump(emu: TerminalEmulator, ms: Long) {
            val end = System.currentTimeMillis() + ms
            while (System.currentTimeMillis() < end) {
                val m = inbox.poll(20, TimeUnit.MILLISECONDS) ?: continue
                feed(emu, m)
            }
        }

        fun pumpUntil(emu: TerminalEmulator, timeoutMs: Long = 8000, cond: (TerminalEmulator) -> Boolean) {
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end && !cond(emu)) {
                val m = inbox.poll(50, TimeUnit.MILLISECONDS) ?: continue
                feed(emu, m)
            }
            if (!cond(emu)) error("condition not reached")
        }

        private fun feed(emu: TerminalEmulator, m: Message) {
            when {
                m is Message.TermOutput && m.wid == pendingWid -> filter.filter(m.data).let { emu.append(it, it.size) }
                m is Message.TermAttached && m.wid == pendingWid && (m.cols != emu.mColumns || m.rows != emu.mRows) ->
                    emu.resize(m.cols, m.rows, 10, 20)
            }
        }

        fun close() = socket.close()
    }

    private object NullOutput : TerminalOutput() {
        override fun write(data: ByteArray?, offset: Int, count: Int) {}
        override fun titleChanged(oldTitle: String?, newTitle: String?) {}
        override fun onCopyTextToClipboard(text: String?) {}
        override fun onPasteTextFromClipboard() {}
        override fun onBell() {}
        override fun onColorsChanged() {}
    }

    private object NullClient : TerminalSessionClient {
        override fun onTextChanged(s: TerminalSession) {}
        override fun onTitleChanged(s: TerminalSession) {}
        override fun onSessionFinished(s: TerminalSession) {}
        override fun onCopyTextToClipboard(s: TerminalSession, text: String?) {}
        override fun onPasteTextFromClipboard(s: TerminalSession?) {}
        override fun onBell(s: TerminalSession) {}
        override fun onColorsChanged(s: TerminalSession) {}
        override fun onTerminalCursorStateChange(state: Boolean) {}
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String?, message: String?) {}
        override fun logWarn(tag: String?, message: String?) {}
        override fun logInfo(tag: String?, message: String?) {}
        override fun logDebug(tag: String?, message: String?) {}
        override fun logVerbose(tag: String?, message: String?) {}
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
        override fun logStackTrace(tag: String?, e: Exception?) {}
    }
}
