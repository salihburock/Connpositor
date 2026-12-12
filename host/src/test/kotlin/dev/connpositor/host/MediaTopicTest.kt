package dev.connpositor.host

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt64
import org.freedesktop.dbus.types.Variant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@Suppress("UNCHECKED_CAST")
class MediaTopicTest {
    private val bus = PrivateBus()

    @After
    fun tearDown() = bus.close()

    /** An MPRIS player (a music app) on the private bus; records the calls it gets. */
    class FakePlayer(var status: String = "Playing", var position: Long = 42_000_000L) : MprisPlayer, MprisRoot, Properties {
        val calls = LinkedBlockingQueue<String>()
        val props = HashMap<String, Any>()
        override fun getObjectPath() = MediaTopic.PATH
        override fun Play() { calls += "Play" }
        override fun Pause() { calls += "Pause" }
        override fun PlayPause() { calls += "PlayPause" }
        override fun Stop() { calls += "Stop" }
        override fun Next() { calls += "Next" }
        override fun Previous() { calls += "Previous" }
        override fun Seek(offset: Long) { calls += "Seek $offset" }
        override fun SetPosition(trackId: DBusPath, position: Long) { calls += "SetPosition ${trackId.path} $position" }
        override fun Raise() { calls += "Raise" }

        private fun player(): Map<String, Variant<*>> = mapOf(
            "PlaybackStatus" to Variant(status),
            "Position" to Variant(position),
            "Rate" to Variant(1.0),
            "Volume" to Variant((props["Volume"] as? Double) ?: 0.5),
            "Shuffle" to Variant((props["Shuffle"] as? Boolean) ?: false),
            "LoopStatus" to Variant((props["LoopStatus"] as? String) ?: "None"),
            "CanPlay" to Variant(true), "CanPause" to Variant(true), "CanGoNext" to Variant(true),
            "CanGoPrevious" to Variant(false), "CanSeek" to Variant(true), "CanControl" to Variant(true),
            "Metadata" to Variant(
                mapOf(
                    "mpris:trackid" to Variant(DBusPath("/org/fake/track/7")),
                    "mpris:length" to Variant(UInt64(215_000_000L)),
                    "xesam:title" to Variant("Gül Bahçesi"),
                    "xesam:artist" to Variant(listOf("Ayşe", "Ali"), "as"),
                    "xesam:album" to Variant("Bahar"),
                ),
                "a{sv}",
            ),
        )

        override fun <A : Any?> Get(iface: String, name: String): A = (if (iface == MediaTopic.ROOT) root() else player())[name]!!.value as A
        override fun <A : Any?> Set(iface: String, name: String, value: A) { calls += "Set $name=$value"; props[name] = value as Any }
        override fun GetAll(iface: String): Map<String, Variant<*>> = if (iface == MediaTopic.ROOT) root() else player()
        private fun root(): Map<String, Variant<*>> = mapOf("Identity" to Variant("Fake Music"), "DesktopEntry" to Variant("org.fake.music"), "CanRaise" to Variant(true))
    }

    private fun startPlayer(name: String, player: FakePlayer) {
        val c = bus.connect()
        c.exportObject(MediaTopic.PATH, player)
        c.requestBusName(name)
    }

    private fun topic(states: LinkedBlockingQueue<Map<String, Any?>>) =
        MediaTopic(connect = { bus.connect() }, artDir = Files.createTempDirectory("art"), pollMs = 100, iconFor = { "fake-music" })
            .also { t -> t.start { states += it } }

    private fun next(states: LinkedBlockingQueue<Map<String, Any?>>, cond: (Map<String, Any?>) -> Boolean): Map<String, Any?> {
        val end = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < end) {
            val s = states.poll(200, TimeUnit.MILLISECONDS) ?: continue
            if (cond(s)) return s
        }
        error("no matching state")
    }

    @Test
    fun readsPlayersAndControlsThem() {
        val fake = FakePlayer()
        startPlayer("org.mpris.MediaPlayer2.fakemusic", fake)
        val states = LinkedBlockingQueue<Map<String, Any?>>()
        val t = topic(states)
        val s = next(states) { (it["players"] as List<*>).isNotEmpty() }
        val p = (s["players"] as List<Map<String, Any?>>).single()
        assertEquals("org.mpris.MediaPlayer2.fakemusic", s["active"])
        assertEquals("Fake Music", p["identity"])
        assertEquals("fake-music", p["icon"])
        assertEquals("Gül Bahçesi", p["title"])
        assertEquals("Ayşe, Ali", p["artist"])
        assertEquals(215_000_000L, p["length"])
        assertEquals(42_000_000L, p["position"])
        assertEquals(false, p["canPrevious"])

        t.action("playPause", mapOf("bus" to "org.mpris.MediaPlayer2.fakemusic"))
        assertEquals("PlayPause", fake.calls.poll(3, TimeUnit.SECONDS))
        t.action("seek", mapOf("bus" to "org.mpris.MediaPlayer2.fakemusic", "position" to 90_000_000.0))
        assertEquals("SetPosition /org/fake/track/7 90000000", fake.calls.poll(3, TimeUnit.SECONDS))
        t.action("setVolume", mapOf("bus" to "org.mpris.MediaPlayer2.fakemusic", "volume" to 1.7)) // clamped
        assertEquals("Set Volume=1.0", fake.calls.poll(3, TimeUnit.SECONDS))
        t.action("setLoop", mapOf("bus" to "org.mpris.MediaPlayer2.fakemusic", "loop" to "Playlist"))
        assertEquals("Set LoopStatus=Playlist", fake.calls.poll(3, TimeUnit.SECONDS))
        t.action("setLoop", mapOf("bus" to "org.mpris.MediaPlayer2.fakemusic", "loop" to "Everything")) // not a loop status
        t.action("next", mapOf("bus" to "org.freedesktop.NetworkManager")) // not a player: ignored
        t.action("next", mapOf("bus" to "org.mpris.MediaPlayer2.fakemusic"))
        assertEquals("Next", fake.calls.poll(3, TimeUnit.SECONDS))
        t.stop()
    }

    @Test
    fun positionIsResentOnlyWhenItJumps() {
        val fake = FakePlayer(status = "Paused", position = 10_000_000L)
        startPlayer("org.mpris.MediaPlayer2.fakemusic", fake)
        val states = LinkedBlockingQueue<Map<String, Any?>>()
        val t = topic(states)
        val first = next(states) { (it["players"] as List<*>).isNotEmpty() }
        val p1 = (first["players"] as List<Map<String, Any?>>).single()
        Thread.sleep(400) // several reads while paused: nothing changes, nothing is published
        states.clear()
        fake.position = 75_000_000L // a seek on the laptop
        val moved = next(states) { ((it["players"] as List<Map<String, Any?>>).single()["position"]) == 75_000_000L }
        val p2 = (moved["players"] as List<Map<String, Any?>>).single()
        assertTrue(p2["positionAt"] as Long >= p1["positionAt"] as Long)
        t.stop()
    }

    @Test
    fun thePlayingPlayerIsActive() {
        startPlayer("org.mpris.MediaPlayer2.aaa", FakePlayer(status = "Paused"))
        startPlayer("org.mpris.MediaPlayer2.bbb", FakePlayer(status = "Playing"))
        val states = LinkedBlockingQueue<Map<String, Any?>>()
        val t = topic(states)
        val s = next(states) { (it["players"] as List<*>).size == 2 }
        assertEquals("org.mpris.MediaPlayer2.bbb", s["active"])
        t.stop()
    }
}

class MediaTopicLiveTest {
    /** This session's real players, read only (no actions, no album art fetched). */
    @org.junit.Test
    fun liveReadOnly() {
        val address = System.getenv("DBUS_SESSION_BUS_ADDRESS") ?: return
        val states = LinkedBlockingQueue<Map<String, Any?>>()
        val t = MediaTopic(connect = { org.freedesktop.dbus.connections.impl.DBusConnectionBuilder.forAddress(address).withShared(false).build() }, fetchArt = false, pollMs = 60_000)
        t.start { states += it }
        val s = states.poll(10, TimeUnit.SECONDS) ?: error("no state")
        t.stop()
        @Suppress("UNCHECKED_CAST")
        val players = s["players"] as List<Map<String, Any?>>
        println("CHECK live media: ${players.size} players, statuses ${players.map { it["status"] }}, active set: ${s["active"] != null}, lengths ok: ${players.all { (it["length"] as Long) >= 0 }}")
    }
}
