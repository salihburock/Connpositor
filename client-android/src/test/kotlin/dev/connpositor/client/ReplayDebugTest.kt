package dev.connpositor.client

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/** Replays a captured tmux control-mode transcript (CONNPOSITOR_REPLAY=<file>) and prints the screen. */
class ReplayDebugTest {
    @Test
    fun replay() {
        val path = System.getenv("CONNPOSITOR_REPLAY") ?: ""
        assumeTrue(path.isNotEmpty() && File(path).exists())
        val emu = TerminalEmulator(Out, 100, 30, 10, 20, 2000, Client)
        val filter = TermStreamFilter()
        for (line in File(path).readBytes().toString(Charsets.ISO_8859_1).split('\n')) {
            if (!line.startsWith("%output ")) continue
            val payload = line.substring(line.indexOf(' ', 8) + 1).toByteArray(Charsets.ISO_8859_1)
            val bytes = filter.filter(unescape(payload))
            emu.append(bytes, bytes.size)
            if (String(bytes, Charsets.ISO_8859_1).contains("\u001b[?1049")) {
                println(">> after 1049 seq: cursor row=${emu.cursorRow} col=${emu.cursorCol} alt=${emu.isAlternateBufferActive}")
            }
        }
        println("final cursor row=${emu.cursorRow} col=${emu.cursorCol}")
        for (r in 0 until emu.mRows) println("%2d|%s|".format(r, emu.screen.getSelectedText(0, r, emu.mColumns, r).trimEnd()))
    }

    private fun unescape(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < raw.size) {
            if (raw[i] == '\\'.code.toByte() && i + 3 < raw.size) {
                out.write(((raw[i + 1] - 48) shl 6) or ((raw[i + 2] - 48) shl 3) or (raw[i + 3] - 48)); i += 4
            } else out.write(raw[i++].toInt())
        }
        return out.toByteArray()
    }

    private object Out : TerminalOutput() {
        override fun write(data: ByteArray?, offset: Int, count: Int) {}
        override fun titleChanged(oldTitle: String?, newTitle: String?) {}
        override fun onCopyTextToClipboard(text: String?) {}
        override fun onPasteTextFromClipboard() {}
        override fun onBell() {}
        override fun onColorsChanged() {}
    }

    private object Client : TerminalSessionClient {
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
