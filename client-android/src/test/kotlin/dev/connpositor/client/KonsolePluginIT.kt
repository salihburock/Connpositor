package dev.connpositor.client

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TextStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.StandardProtocolFamily
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The Konsole plugin's output, replayed by Termux's emulator exactly as the app does, must show
 * what Konsole shows. Starts its own hidden Konsole (QT_QPA_PLATFORM=offscreen) with the installed
 * plugin (native/konsole-plugin/build.sh). Run with CONNPOSITOR_IT=1.
 */
class KonsolePluginIT {
    private val home = System.getProperty("user.home")
    private val pluginDir = File(home, ".local/lib/qt6/plugins")
    private val runtime = System.getenv("XDG_RUNTIME_DIR") ?: "/tmp"

    @Test
    fun konsoleSessionRendersLikeKonsole() {
        assumeTrue(System.getenv("CONNPOSITOR_IT") == "1")
        assumeTrue("plugin not installed", File(pluginDir, "konsoleplugins/konsole_connpositorplugin.so").isFile)
        val work = createTempDirectory()
        val konsole = ProcessBuilder(
            "konsole", "--separate", "--nofork", "--workdir", work.path, "-e", "/bin/bash", "--norc", "--noprofile",
        ).apply {
            environment()["QT_QPA_PLATFORM"] = "offscreen"
            environment()["QT_PLUGIN_PATH"] = pluginDir.path
            environment()["HISTFILE"] = "/dev/null"
            environment()["PS1"] = "test$ "
            redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
            redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
        }.start()
        // Compiled against Android's Java API: JDK-only calls go through reflection.
        val pid = Process::class.java.getMethod("pid").invoke(konsole) as Long
        val socketFile = File(runtime, "connpositor/konsole-$pid.sock")
        try {
            val deadline = System.currentTimeMillis() + 10_000
            while (!socketFile.exists() && System.currentTimeMillis() < deadline) Thread.sleep(100)
            assertTrue("plugin socket ${socketFile.path}", socketFile.exists())
            Thread.sleep(800) // the shell's first prompt

            val plugin = PluginClient(socketFile)
            val sessionId = plugin.request('l', ByteArray(0)).let { (_, body) ->
                Regex("\"id\":(\\d+)").find(String(body))!!.groupValues[1].toInt()
            }
            plugin.send('a', idBytes(sessionId))
            val (_, attached) = plugin.next { it == 'A' }
            val meta = String(attached, 4, attached.size - 4)
            val cols = Regex("\"cols\":(\\d+)").find(meta)!!.groupValues[1].toInt()
            val rows = Regex("\"rows\":(\\d+)").find(meta)!!.groupValues[1].toInt()
            val emu = TerminalEmulator(NullOutput, cols, rows, 10, 20, 5000, NullClient)
            val filter = TermStreamFilter()
            fun pump(ms: Long) {
                val end = System.currentTimeMillis() + ms
                while (System.currentTimeMillis() < end) {
                    val f = plugin.poll(end - System.currentTimeMillis()) ?: break
                    if (f.first == 'O') {
                        val data = filter.filter(f.second.copyOfRange(4, f.second.size))
                        emu.append(data, data.size)
                    }
                }
            }
            fun type(s: String) = plugin.send('i', idBytes(sessionId) + s.toByteArray())
            fun check(label: String) {
                pump(900)
                val expected = konsoleScreen(pid, sessionId, rows)
                val actual = (0 until rows).map { emu.screen.getSelectedText(0, it, cols, it) ?: "" }
                val bad = (0 until rows).filter { expected.getOrElse(it) { "" }.trimEnd() != actual[it].trimEnd() }
                for (r in bad.take(8)) {
                    println("$label row $r konsole: |${expected.getOrElse(r) { "" }.trimEnd()}|")
                    println("$label row $r termux : |${actual[r].trimEnd()}|")
                }
                assertEquals("$label: rows differing from Konsole", emptyList<Int>(), bad)
            }

            check("prompt")
            type("printf '\\033[31mRED\\033[0m plain \\033[1;32mBOLD\\033[0m \\033[38;2;255;128;0mRGB\\033[0m\\n'\r")
            check("colours")
            val row = (0 until rows).first { r ->
                val t = emu.screen.getSelectedText(0, r, cols, r) ?: ""
                t.startsWith("RED plain")
            }
            val red = emu.screen.getStyleAt(row, 0)
            assertEquals("RED is palette red", 1, TextStyle.decodeForeColor(red))
            val rgb = emu.screen.getStyleAt(row, "RED plain BOLD ".length)
            assertEquals("RGB keeps its true colour", 0xFFFF8000.toInt(), TextStyle.decodeForeColor(rgb))

            type("seq 1 500\r")
            check("scrolled output")
            val history = (1..emu.screen.activeTranscriptRows).map { emu.screen.getSelectedText(0, -it, cols, -it)?.trim() ?: "" }.reversed()
            val numbers = history.mapNotNull { it.toIntOrNull() }
            assertTrue("scrollback holds the scrolled lines in order", numbers.size > 400 && numbers == numbers.sorted())

            type("echo 'çğüşıö 你好 wide é'\r")
            check("unicode")
            type("printf '\\033[?1049h\\033[HALT'; sleep 1; printf '\\033[?1049l'\r")
            pump(600)
            assertTrue("alternate screen active", emu.isAlternateBufferActive)
            Thread.sleep(800)
            check("after the alternate screen")
            assertTrue("back on the main screen", !emu.isAlternateBufferActive)

            type("printf '\\033[?1h'\r")
            pump(600)
            assertTrue("application cursor keys reached the client", emu.isCursorKeysApplicationMode)
            type("printf '\\033[?1l'; clear\r")
            check("clear")
            plugin.close()
        } finally {
            konsole.destroy()
            if (!konsole.waitFor(5, TimeUnit.SECONDS)) konsole.destroyForcibly()
            socketFile.delete()
            work.deleteRecursively()
        }
    }

    private fun createTempDirectory(): File = kotlin.io.path.createTempDirectory("konsole-plugin-it").toFile()

    private fun idBytes(id: Int) = ByteBuffer.allocate(4).putInt(id).array()

    /** Konsole's own text of the screen (the bottom [rows] lines of its view). */
    private fun konsoleScreen(pid: Long, session: Int, rows: Int): List<String> {
        val p = ProcessBuilder(
            "qdbus6", "org.kde.konsole-$pid", "/Sessions/$session", "org.kde.konsole.Session.getAllDisplayedTextList", "false",
        ).redirectError(ProcessBuilder.Redirect.to(File("/dev/null"))).start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        p.waitFor(3, TimeUnit.SECONDS)
        val lines = out.split('\n').let { if (it.lastOrNull() == "") it.dropLast(1) else it }
        return if (lines.size > rows) lines.takeLast(rows) else lines
    }

    /** Minimal client for the plugin's framing (see native/konsole-plugin/connpositorplugin.cpp). */
    private class PluginClient(file: File) {
        private val ch: SocketChannel = run {
            // Unix domain sockets (JDK 16+) are not in Android's API: open them reflectively.
            val unix = java.lang.Enum.valueOf(StandardProtocolFamily::class.java, "UNIX")
            val channel = SocketChannel::class.java.getMethod("open", java.net.ProtocolFamily::class.java).invoke(null, unix) as SocketChannel
            val address = Class.forName("java.net.UnixDomainSocketAddress").getMethod("of", String::class.java)
                .invoke(null, file.path) as java.net.SocketAddress
            channel.connect(address)
            channel
        }
        private val inbox = LinkedBlockingQueue<Pair<Char, ByteArray>>()

        init {
            thread(isDaemon = true) {
                try {
                    while (true) {
                        val header = read(5)
                        val len = header.getInt()
                        val type = header.get().toInt().toChar()
                        inbox.add(type to read(len - 1).array())
                    }
                } catch (_: Exception) {
                }
            }
        }

        private fun read(n: Int): ByteBuffer {
            val b = ByteBuffer.allocate(n)
            while (b.hasRemaining()) if (ch.read(b) < 0) throw java.io.EOFException()
            b.flip()
            return b
        }

        fun send(type: Char, body: ByteArray) {
            val b = ByteBuffer.allocate(5 + body.size).putInt(body.size + 1).put(type.code.toByte()).put(body)
            b.flip()
            synchronized(ch) { while (b.hasRemaining()) ch.write(b) }
        }

        fun poll(ms: Long): Pair<Char, ByteArray>? = inbox.poll(ms.coerceAtLeast(0), TimeUnit.MILLISECONDS)

        fun next(pred: (Char) -> Boolean): Pair<Char, ByteArray> {
            val end = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < end) {
                val f = poll(end - System.currentTimeMillis()) ?: break
                if (pred(f.first)) return f
            }
            throw AssertionError("no frame from the plugin")
        }

        fun request(type: Char, body: ByteArray): Pair<Char, ByteArray> {
            send(type, body)
            return next { it == type.uppercaseChar() }
        }

        fun close() = ch.close()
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
