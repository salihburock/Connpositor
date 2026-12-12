package dev.connpositor.host

import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

@Suppress("UNCHECKED_CAST")
class NotificationsTopicTest {
    private val bus = PrivateBus()
    private val calls = LinkedBlockingQueue<String>()

    @After
    fun tearDown() = bus.close()

    /** Plasma's notification server: records watchers and calls. */
    private inner class Server : NotificationManagerIface, FreedesktopNotificationsIface, Properties {
        override fun getObjectPath() = "/org/freedesktop/Notifications"
        override fun RegisterWatcher() { calls += "register" }
        override fun UnRegisterWatcher() { calls += "unregister" }
        override fun InvokeAction(id: UInt32, actionKey: String) { calls += "invoke ${id.toLong()} $actionKey" }
        override fun CloseNotification(id: UInt32) { calls += "close ${id.toLong()}" }
        override fun <A : Any?> Get(iface: String, name: String): A = Variant(false) as A
        override fun <A : Any?> Set(iface: String, name: String, value: A) {}
        override fun GetAll(iface: String): Map<String, Variant<*>> = mapOf("Inhibited" to Variant(false))
    }

    private lateinit var watcherConn: DBusConnection
    private val states = LinkedBlockingQueue<Map<String, Any?>>()

    private fun start(raised: MutableList<String> = ArrayList(), shortcuts: MutableList<String> = ArrayList()): NotificationsTopic {
        val server = bus.connect()
        server.exportObject(Server())
        server.requestBusName("org.freedesktop.Notifications")
        val t = NotificationsTopic(
            connect = { bus.connect().also { watcherConn = it } },
            imageDir = Files.createTempDirectory("notif"),
            raiseApp = { d, a -> raised += "$d/$a" },
            shortcut = { c, n -> shortcuts += "$c/$n" },
            iconFor = { if (it == "org.telegram.desktop") "telegram" else null },
        )
        t.start { states += it }
        assertEquals("register", calls.poll(3, TimeUnit.SECONDS))
        return t
    }

    /** Plasma calling the watcher, as server_p.cpp does. */
    private fun notify(id: Long, summary: String, body: String = "", actions: List<String> = emptyList(), hints: Map<String, Variant<*>> = emptyMap(), replaces: Long = 0) {
        bus.connect().getRemoteObject(watcherConn.uniqueName, "/NotificationWatcher", NotificationWatcherIface::class.java)
            .Notify(UInt32(id), "Telegram Desktop", UInt32(replaces), "", summary, body, actions, hints, -1)
    }

    private fun latest(cond: (List<Map<String, Any?>>) -> Boolean): List<Map<String, Any?>> {
        val end = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < end) {
            val s = states.poll(200, TimeUnit.MILLISECONDS) ?: continue
            val items = s["items"] as List<Map<String, Any?>>
            if (cond(items)) return items
        }
        error("no matching state")
    }

    @Test
    fun historyAsTheTabletShowsIt() {
        val t = start()
        // 2x1 RGBA picture: red, transparent blue.
        val pixels = byteArrayOf(255.toByte(), 0, 0, 255.toByte(), 0, 0, 255.toByte(), 0)
        notify(
            7, "Ayşe", "Merhaba <b>dünya</b><br/>&amp; yarın görüşürüz",
            actions = listOf("default", "Open", "mark-read", "Mark as read"),
            hints = mapOf(
                "desktop-entry" to Variant("org.telegram.desktop"), "urgency" to Variant(2.toByte()),
                "image-data" to Variant(arrayOf<Any>(2, 1, 8, true, 8, 4, pixels), "(iiibiiay)"),
            ),
        )
        val items = latest { it.isNotEmpty() }
        val n = items.single()
        assertEquals("Ayşe", n["summary"])
        assertEquals("Merhaba dünya\n& yarın görüşürüz", n["body"])
        assertEquals("telegram", n["icon"])
        assertEquals(true, n["hasDefault"])
        assertEquals(listOf(mapOf("key" to "mark-read", "label" to "Mark as read")), n["actions"])
        assertEquals(2, n["urgency"])
        val img = ImageIO.read(java.io.File(n["image"] as String))
        assertEquals(0xFFFF0000.toInt(), img.getRGB(0, 0))
        assertEquals(0, img.getRGB(1, 0) ushr 24) // transparent

        notify(8, "Ayşe", "ikinci mesaj", replaces = 7) // replaces 7
        assertEquals(listOf(8L), latest { it.firstOrNull()?.get("id") == 8L }.map { it["id"] })
        notify(9, "Volume", hints = mapOf("transient" to Variant(true))) // shown, not kept
        latest { it.any { n2 -> n2["id"] == 9L } }
        notify(10, "Build finished")
        assertEquals(listOf(10L, 8L), latest { it.firstOrNull()?.get("id") == 10L }.map { it["id"] })

        // The application revokes 10 (Plasma calls the watcher's CloseNotification): gone.
        bus.connect().getRemoteObject(watcherConn.uniqueName, "/NotificationWatcher", NotificationWatcherIface::class.java).CloseNotification(UInt32(10))
        assertEquals(listOf(8L), latest { it.size == 1 }.map { it["id"] })
        t.stop()
    }

    @Test
    fun tappingRunsTheActionAndRaisesTheApp() {
        val raised = ArrayList<String>()
        val shortcuts = ArrayList<String>()
        val t = start(raised, shortcuts)
        notify(7, "Ayşe", actions = listOf("default", "Open"), hints = mapOf("desktop-entry" to Variant("org.telegram.desktop")))
        latest { it.isNotEmpty() }
        t.action("invoke", mapOf("id" to 7.0))
        assertEquals("invoke 7 default", calls.poll(3, TimeUnit.SECONDS))
        assertEquals(listOf("org.telegram.desktop/Telegram Desktop"), raised)
        t.action("dismiss", mapOf("id" to 7.0)) // only here: Plasma keeps it
        assertTrue(latest { it.isEmpty() }.isEmpty())
        assertNull(calls.poll(300, TimeUnit.MILLISECONDS))
        t.action("setDnd", mapOf("on" to true))
        t.action("setDnd", mapOf("on" to false)) // already off: nothing
        assertEquals(listOf("plasmashell/toggle do not disturb"), shortcuts)
        t.stop()
    }

    @Test
    fun liveRegistersReadOnly() {
        // Registering as a watcher on the real session only adds a listener; nothing is shown or acted on.
        val address = System.getenv("DBUS_SESSION_BUS_ADDRESS") ?: return
        val live = LinkedBlockingQueue<Map<String, Any?>>()
        val t = NotificationsTopic(connect = { org.freedesktop.dbus.connections.impl.DBusConnectionBuilder.forAddress(address).withShared(false).build() })
        t.start { live += it }
        val s = live.poll(5, TimeUnit.SECONDS)
        t.stop()
        println("CHECK live notifications: registered, dnd ${s?.get("dnd")}, ${(s?.get("items") as List<*>?)?.size} kept so far")
    }
}
