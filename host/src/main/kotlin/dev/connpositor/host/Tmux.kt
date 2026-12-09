package dev.connpositor.host

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Runs plain tmux commands against one server socket. */
class Tmux(val socket: String) {
    fun run(vararg args: String, timeoutMs: Long = 3000): String? {
        val p = ProcessBuilder(listOf("tmux", "-L", socket) + args).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            p.destroyForcibly()
            return null
        }
        return if (p.exitValue() == 0) out else null
    }

    fun hasSession(name: String) = run("has-session", "-t", "=$name") != null
}

/**
 * A tmux control-mode client (`tmux -C attach`). Parses `%output` notifications and
 * `%begin`/`%end` command replies; replies are matched to commands in send order.
 */
class TmuxControl(
    tmux: Tmux,
    session: String,
    private val onOutput: (paneId: String, data: ByteArray) -> Unit,
    private val onNotification: (line: String) -> Unit,
    private val onExit: () -> Unit,
) {
    private val log = Log("tmux-cc")
    private val process: Process = ProcessBuilder("tmux", "-L", tmux.socket, "-C", "attach-session", "-t", "=$session")
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()
    private val pending = ConcurrentLinkedQueue<CompletableFuture<List<String>>>()
    @Volatile var alive = true
        private set

    init {
        thread(name = "tmux-cc-$session", isDaemon = true) { readLoop(process.inputStream) }
    }

    /** Send a command; the future completes with its output lines (or exceptionally on %error). */
    fun command(cmd: String): CompletableFuture<List<String>> {
        val f = CompletableFuture<List<String>>()
        synchronized(this) {
            if (!alive) {
                f.completeExceptionally(IllegalStateException("control client closed"))
                return f
            }
            pending.add(f)
            try {
                process.outputStream.write((cmd.replace("\n", " ") + "\n").toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
            } catch (e: Exception) {
                pending.remove(f)
                f.completeExceptionally(e)
            }
        }
        return f
    }

    fun close() {
        if (!alive) return
        runCatching { command("detach-client") }
        alive = false
        thread(isDaemon = true) {
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }

    private fun readLoop(input: InputStream) {
        val stream = input.buffered(64 * 1024)
        var block: MutableList<String>? = null
        var blockIsOurs = false
        val line = ByteArrayOutputStream(4096)
        try {
            while (true) {
                val b = stream.read()
                if (b < 0) break
                if (b != '\n'.code) {
                    line.write(b)
                    continue
                }
                val raw = line.toByteArray()
                line.reset()
                // tmux escapes control bytes and backslash in %output; everything else is raw UTF-8.
                val text = String(raw, Charsets.ISO_8859_1)
                when {
                    block != null && (text.startsWith("%end ") || text.startsWith("%error ")) -> {
                        if (blockIsOurs) {
                            val f = pending.poll()
                            val lines = block.map { String(it.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8) }
                            if (text.startsWith("%end ")) f?.complete(lines)
                            else f?.completeExceptionally(IllegalStateException(lines.joinToString("\n")))
                        }
                        block = null
                    }
                    block != null -> block.add(text)
                    text.startsWith("%begin ") -> {
                        block = ArrayList()
                        // Third field is 1 for commands sent by this client.
                        blockIsOurs = text.split(' ').getOrNull(3) == "1"
                    }
                    text.startsWith("%output ") -> {
                        val sp = text.indexOf(' ', 8)
                        if (sp > 0) onOutput(text.substring(8, sp), unescape(raw, sp + 1))
                    }
                    text.startsWith("%exit") -> break
                    text.startsWith("%") -> onNotification(String(raw, Charsets.UTF_8))
                }
            }
        } catch (e: Exception) {
            if (alive) log.warn("read error: ${e.message}")
        }
        alive = false
        while (true) pending.poll()?.completeExceptionally(IllegalStateException("control client exited")) ?: break
        onExit()
    }

    companion object {
        private const val ZERO = '0'.code
        private fun isOctal(b: Byte) = b >= '0'.code.toByte() && b <= '7'.code.toByte()

        /** Decode tmux's `\ooo` octal escapes starting at [from]. */
        fun unescape(raw: ByteArray, from: Int): ByteArray {
            val out = ByteArrayOutputStream(raw.size - from)
            var i = from
            while (i < raw.size) {
                val b = raw[i].toInt() and 0xff
                if (b == '\\'.code && i + 3 < raw.size && isOctal(raw[i + 1]) && isOctal(raw[i + 2]) && isOctal(raw[i + 3])) {
                    val v = ((raw[i + 1] - ZERO) shl 6) or ((raw[i + 2] - ZERO) shl 3) or (raw[i + 3] - ZERO)
                    out.write(v and 0xff)
                    i += 4
                } else {
                    out.write(b)
                    i++
                }
            }
            return out.toByteArray()
        }
    }
}
