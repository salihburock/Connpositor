package dev.connpositor.host

import dev.connpositor.protocol.Json
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The script inside KWin asks for commands in a loop that ends for good when one call fails (after
 * the laptop slept, say); the host must notice and load it again, or no window command or desktop
 * switch does anything any more. Runs against a fake KWin on a private bus.
 */
class KWinBridgeWatchdogTest {
    /** KWin's scripting service: script number n asks for commands [polls] (n-1) times, then stops. */
    private class FakeKWin(val conn: DBusConnection, val polls: List<Int>) : KWinScripting {
        val loaded = CopyOnWriteArrayList<String>()
        /** (script number, reply) for each command call. */
        val received = LinkedBlockingQueue<Pair<Int, String>>()
        @Volatile var current: String? = null

        override fun getObjectPath() = "/Scripting"
        override fun isScriptLoaded(pluginName: String) = current == pluginName
        override fun unloadScript(pluginName: String): Boolean = (current == pluginName).also { current = null }
        override fun loadScript(filePath: String, pluginName: String): Int {
            loaded += File(filePath).readText()
            current = pluginName
            val n = loaded.size
            conn.exportObject("/Scripting/Script$n", Script(n))
            return n
        }

        inner class Script(private val n: Int) : KWinScript {
            override fun getObjectPath() = "/Scripting/Script$n"
            override fun run() {
                thread(isDaemon = true, name = "fake-script-$n") {
                    val bridge = conn.getRemoteObject(KWinBridge.BUS, KWinBridge.PATH, BridgeIface::class.java)
                    var left = polls.getOrElse(n - 1) { Int.MAX_VALUE }
                    while (left-- > 0) received.add(n to (runCatching { bridge.nextCommand() }.getOrNull() ?: return@thread))
                }
            }
        }
    }

    private class Listener : KWinListener {
        val captions = LinkedBlockingQueue<String>()
        override fun onScreen(width: Int, height: Int) {}
        override fun onWindow(w: KWinWindow) { captions.add(w.caption) }
        override fun onWindowRemoved(id: String) {}
        override fun onStack(ids: List<String>) {}
        override fun onDesktops(current: Int, names: List<String>) {}
    }

    private fun upsert(load: Int, seq: Int, caption: String) = Json.write(
        mapOf(
            "type" to "upsert", "load" to load, "seq" to seq, "id" to "w1", "cls" to "app", "caption" to caption,
            "frame" to mapOf("x" to 0, "y" to 0, "w" to 10, "h" to 10), "client" to mapOf("x" to 0, "y" to 0, "w" to 10, "h" to 10),
        ),
    )

    @Test
    fun aScriptThatStoppedAskingIsLoadedAgain() {
        PrivateBus().use { bus ->
            val kwinConn = bus.connect()
            kwinConn.requestBusName("org.kde.KWin")
            // The first script stops after one call, like the real one after a call that failed.
            val kwin = FakeKWin(kwinConn, listOf(1))
            kwinConn.exportObject("/Scripting", kwin)
            val listener = Listener()
            val bridge = KWinBridge(listener, connect = { bus.connect() }, stallMs = 1500)
            try {
                bridge.start()
                bridge.refresh()
                assertEquals(1 to """[{"op":"refresh","id":""}]""", kwin.received.poll(5, TimeUnit.SECONDS))

                // The button pressed afterwards reaches KWin through the reloaded script.
                bridge.minimize("w1")
                assertEquals(2 to """[{"op":"minimize","id":"w1"}]""", kwin.received.poll(10, TimeUnit.SECONDS))
                assertEquals(2, kwin.loaded.size)
                assertTrue(kwin.loaded[0].contains("const LOAD = 1;"))
                assertTrue(kwin.loaded[1].contains("const LOAD = 2;"))

                // The reloaded script counts its events from 1 again: they are new, not old ones.
                val events = kwinConn.getRemoteObject(KWinBridge.BUS, KWinBridge.PATH, BridgeIface::class.java)
                events.event(upsert(1, 50, "before"))
                events.event(upsert(2, 1, "after the reload"))
                events.event(upsert(1, 51, "late event of the old script"))
                assertEquals("before", listener.captions.poll(5, TimeUnit.SECONDS))
                assertEquals("after the reload", listener.captions.poll(5, TimeUnit.SECONDS))
                assertEquals(null, listener.captions.poll(1, TimeUnit.SECONDS))

                // A script that keeps asking is left alone.
                Thread.sleep(3000)
                assertEquals(2, kwin.loaded.size)
            } finally {
                bridge.close()
            }
        }
    }
}
