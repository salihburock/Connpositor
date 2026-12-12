package dev.connpositor.host

import dev.connpositor.protocol.Rect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Losing or closing the connections to the Qt plugin (the test's XDG directories: build.gradle.kts). */
class DrawnStopTest {
    private val hub = Hub(Config())
    private val programs = ArrayList<Process>()
    private val plugins = ArrayList<FakePlugin>()

    /** A running program whose Qt plugin accepts connections and says nothing. */
    private inner class FakePlugin(val pid: Int) : AutoCloseable {
        val accepted = AtomicInteger()
        val open = CopyOnWriteArrayList<SocketChannel>()
        private val path = hub.drawn.socketPath(pid).also { Files.createDirectories(it.parent); Files.deleteIfExists(it) }
        private val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(path))

        init {
            thread(isDaemon = true) {
                runCatching { while (true) server.accept().also { open += it; accepted.incrementAndGet() } }
            }
        }

        override fun close() {
            server.close()
            open.forEach { it.close() }
            Files.deleteIfExists(path)
        }
    }

    @Before
    fun startPrograms() {
        repeat(3) { n ->
            val p = ProcessBuilder("sleep", "60").start().also { programs += it }
            plugins += FakePlugin(p.pid().toInt())
            hub.onWindow(window(n))
        }
        assertTrue("connected to every plugin", eventually { plugins.all { it.accepted.get() == 1 } })
    }

    @After
    fun cleanUp() {
        plugins.forEach { it.close() }
        programs.forEach { it.destroyForcibly() }
    }

    private fun window(n: Int) = KWinWindow(
        id = "w$n", cls = "test", desktopFile = "", caption = "Window $n", pid = plugins[n].pid,
        frame = Rect(0, 0, 100, 100), client = Rect(0, 0, 100, 100), minimized = false, active = false, opacity = 1f, stack = n,
    )

    private fun eventually(condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < deadline) if (condition()) return true else Thread.sleep(10)
        return condition()
    }

    @Test
    fun stoppingDoesNotReconnect() {
        val stop = thread(isDaemon = true) { hub.drawn.stopAll() }
        stop.join(3000)
        assertFalse("still stopping", stop.isAlive)
        hub.onWindow(window(0)) // KWin still reports windows while the host stops
        Thread.sleep(200)
        assertEquals(listOf(1, 1, 1), plugins.map { it.accepted.get() })
    }

    @Test
    fun aPluginThatHangsUpIsNotCalledInALoop() {
        plugins[0].open.single().close()
        Thread.sleep(300)
        hub.onWindow(window(0))
        Thread.sleep(200)
        assertEquals("not again at once", 1, plugins[0].accepted.get())
    }
}
