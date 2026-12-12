package dev.connpositor.host

import dev.connpositor.protocol.Json
import dev.connpositor.protocol.obj
import dev.connpositor.protocol.str
import dev.connpositor.protocol.int
import java.io.EOFException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Konsole processes that run the Connpositor plugin (native/konsole-plugin). Each such process
 * listens on `$XDG_RUNTIME_DIR/connpositor/konsole-<pid>.sock`; any of its sessions can be mirrored
 * (screen, colours, scrollback) and typed into, with or without tmux.
 */
object KonsolePlugins {
    private val log = Log("konsole")
    private val connections = ConcurrentHashMap<Int, KonsolePluginConnection>()

    private fun runtimeDir(): Path =
        Path.of(System.getenv("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() } ?: System.getProperty("java.io.tmpdir"))

    fun socketPath(pid: Int): Path = runtimeDir().resolve("connpositor").resolve("konsole-$pid.sock")

    /** Whether Konsole process [pid] runs the plugin (its socket exists and the process is a Konsole). */
    fun hasPlugin(pid: Int): Boolean {
        if (pid <= 0 || !Files.exists(socketPath(pid))) return false
        val comm = runCatching { Files.readString(Path.of("/proc/$pid/comm")).trim() }.getOrNull()
        if (comm != "konsole") {
            // Left behind by a Konsole that was killed; the plugin removes it on a normal exit.
            runCatching { Files.deleteIfExists(socketPath(pid)) }
            return false
        }
        return true
    }

    fun connection(pid: Int): KonsolePluginConnection? {
        connections[pid]?.takeIf { it.alive }?.let { return it }
        if (!hasPlugin(pid)) return null
        return synchronized(this) {
            connections[pid]?.takeIf { it.alive } ?: try {
                KonsolePluginConnection(pid, socketPath(pid)).also {
                    connections[pid] = it
                    log.info("connected to the plugin in Konsole $pid")
                }
            } catch (e: Exception) {
                log.warn("cannot connect to the plugin in Konsole $pid: ${e.message}")
                null
            }
        }
    }
}

/** Receives one attached session's output. Called on the connection's reader thread. */
interface KonsoleSessionListener {
    /** The session was attached or resized; the next [output] is a full snapshot. */
    fun attached(cols: Int, rows: Int, title: String, profile: String)
    fun output(data: ByteArray)
    fun closed()
}

data class KonsolePluginSession(val id: Int, val shellPid: Int, val title: String, val profile: String, val cols: Int, val rows: Int)

/** One connection to a Konsole plugin (protocol in native/konsole-plugin/connpositorplugin.cpp). */
class KonsolePluginConnection(val pid: Int, path: Path) {
    private val log = Log("konsole $pid")
    private val channel: SocketChannel = SocketChannel.open(StandardProtocolFamily.UNIX).apply {
        connect(UnixDomainSocketAddress.of(path))
    }
    private val listeners = ConcurrentHashMap<Int, KonsoleSessionListener>()
    @Volatile private var pendingList: CompletableFuture<String>? = null
    @Volatile var alive = true
        private set

    init {
        thread(name = "konsole-plugin-$pid", isDaemon = true) { readLoop() }
    }

    fun list(timeoutMs: Long = 1500): List<KonsolePluginSession>? {
        val f = CompletableFuture<String>()
        synchronized(this) {
            pendingList = f
            if (!send('l', ByteArray(0))) return null
        }
        val json = runCatching { f.get(timeoutMs, TimeUnit.MILLISECONDS) }.getOrNull() ?: return null
        return runCatching {
            ((Json.parse(json).obj()["sessions"] as? List<*>) ?: emptyList<Any?>()).map { it.obj() }.map {
                KonsolePluginSession(
                    it.int("id"), it.int("pid"), it.str("title"), it.str("profile"), it.int("cols"), it.int("rows"),
                )
            }
        }.getOrNull()
    }

    /** Attach (again): the plugin answers with `attached` and a full snapshot. */
    fun attach(id: Int, listener: KonsoleSessionListener) {
        listeners[id] = listener
        send('a', idBytes(id))
    }

    fun detach(id: Int, listener: KonsoleSessionListener) {
        if (listeners.remove(id, listener)) send('d', idBytes(id))
    }

    fun input(id: Int, data: ByteArray) {
        send('i', idBytes(id) + data)
    }

    private fun idBytes(id: Int) = ByteBuffer.allocate(4).putInt(id).array()

    private fun send(type: Char, body: ByteArray): Boolean {
        if (!alive) return false
        val buf = ByteBuffer.allocate(5 + body.size)
        buf.putInt(body.size + 1).put(type.code.toByte()).put(body).flip()
        return try {
            synchronized(channel) { while (buf.hasRemaining()) channel.write(buf) }
            true
        } catch (e: Exception) {
            shutdown("write failed: ${e.message}")
            false
        }
    }

    private fun readFully(buf: ByteBuffer) {
        while (buf.hasRemaining()) if (channel.read(buf) < 0) throw EOFException()
        buf.flip()
    }

    private fun readLoop() {
        try {
            val header = ByteBuffer.allocate(5)
            while (alive) {
                header.clear()
                readFully(header)
                val len = header.getInt()
                val type = header.get().toInt().toChar()
                if (len < 1 || len > 64 * 1024 * 1024) throw IllegalStateException("bad frame length $len")
                val body = ByteBuffer.allocate(len - 1)
                readFully(body)
                val bytes = body.array()
                when (type) {
                    'L' -> pendingList?.complete(String(bytes, Charsets.UTF_8))
                    'A' -> {
                        val id = ByteBuffer.wrap(bytes, 0, 4).getInt()
                        val o = runCatching { Json.parse(String(bytes, 4, bytes.size - 4, Charsets.UTF_8)).obj() }.getOrNull()
                        if (o != null) listeners[id]?.attached(o.int("cols"), o.int("rows"), o.str("title"), o.str("profile"))
                    }
                    'O' -> {
                        val id = ByteBuffer.wrap(bytes, 0, 4).getInt()
                        listeners[id]?.output(bytes.copyOfRange(4, bytes.size))
                    }
                    'X' -> {
                        val id = ByteBuffer.wrap(bytes, 0, 4).getInt()
                        listeners.remove(id)?.closed()
                    }
                }
            }
        } catch (_: EOFException) {
            shutdown("Konsole closed the connection")
        } catch (e: Exception) {
            shutdown("read failed: ${e.message}")
        }
    }

    private fun shutdown(why: String) {
        if (!alive) return
        alive = false
        log.info(why)
        runCatching { channel.close() }
        pendingList?.completeExceptionally(IllegalStateException(why))
        val all = listeners.values.toList()
        listeners.clear()
        all.forEach { it.closed() }
    }
}
