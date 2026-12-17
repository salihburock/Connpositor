package dev.connpositor.client

import dev.connpositor.protocol.Message
import dev.connpositor.protocol.VideoCodec
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue

/** No key this device pressed stays held on the laptop, whichever view gets (or misses) the release. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35]) // SDK 36 sandboxes need Java 21
class KeyReleaseTest {
    private val conn = HostConnection(ConnectParams("127.0.0.1", 1, null), null, "test", 2400, 1080, 1.35f, listOf(VideoCodec.HEVC), 4)

    @Suppress("UNCHECKED_CAST")
    private fun sent(): List<Message> {
        val f = HostConnection::class.java.getDeclaredField("outbox").apply { isAccessible = true }
        val q = f.get(conn) as LinkedBlockingQueue<Message>
        return ArrayList(q).also { q.clear() }
    }

    @Test
    fun releaseTheViewMissedStillReachesTheLaptop() {
        conn.send(Message.Key(2, 125, true)) // Meta, then 1: the laptop switches desktop,
        conn.send(Message.Key(2, 2, true))   // the window's view goes away
        sent()
        conn.releaseKey(2) // the activity sees both releases, no view takes them
        conn.releaseKey(125)
        assertEquals(listOf(Message.GlobalKey(2, false), Message.GlobalKey(125, false)), sent())
    }

    @Test
    fun releaseAViewSentIsNotSentTwice() {
        conn.send(Message.Key(2, 30, true))
        conn.send(Message.Key(2, 30, false))
        sent()
        conn.releaseKey(30)
        conn.releaseKey(31) // never pressed
        assertEquals(emptyList<Message>(), sent())
    }

    @Test
    fun losingTheKeyboardReleasesEverythingHeld() {
        // Ctrl+T (Alt+Tab would stay on this device: the app's own switcher).
        conn.send(Message.GlobalKey(29, true))
        conn.send(Message.Key(2, 20, true))
        sent()
        conn.releaseAllKeys()
        assertEquals(setOf(Message.GlobalKey(29, false), Message.GlobalKey(20, false)), sent().toSet())
        conn.releaseAllKeys()
        assertEquals(emptyList<Message>(), sent())
    }
}
