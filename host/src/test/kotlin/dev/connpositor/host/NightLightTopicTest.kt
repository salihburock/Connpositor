package dev.connpositor.host

import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@Suppress("UNCHECKED_CAST")
class NightLightTopicTest {
    @Test
    fun stateAndActions() = PrivateBus().use { bus ->
        val calls = LinkedBlockingQueue<String>()
        var inhibited = false
        bus.connect().apply {
            exportObject(object : NightLightIface, Properties {
                override fun getObjectPath() = "/org/kde/KWin/NightLight"
                override fun inhibit(): UInt32 { calls += "inhibit"; inhibited = true; return UInt32(5) }
                override fun uninhibit(cookie: UInt32) { calls += "uninhibit ${cookie.toLong()}"; inhibited = false }
                override fun <A : Any?> Get(iface: String, name: String): A = GetAll(iface)[name] as A
                override fun <A : Any?> Set(iface: String, name: String, value: A) {}
                override fun GetAll(iface: String): Map<String, Variant<*>> = mapOf(
                    "available" to Variant(true), "enabled" to Variant(true), "running" to Variant(true), "inhibited" to Variant(inhibited),
                    "currentTemperature" to Variant(UInt32(4500)), "targetTemperature" to Variant(UInt32(4500)),
                )
            })
            requestBusName("org.kde.KWin")
        }
        val ran = LinkedBlockingQueue<List<String>>()
        val states = LinkedBlockingQueue<Map<String, Any?>>()
        val t = NightLightTopic(connect = { bus.connect() }, run = { ran += it; "" }, pollMs = 60_000)
        t.start { states += it }
        val s = states.poll(5, TimeUnit.SECONDS)!!
        assertEquals(mapOf("available" to true, "enabled" to true, "running" to true, "inhibited" to false, "currentTemperature" to 4500, "targetTemperature" to 4500), s)
        t.action("enable", mapOf("on" to false))
        assertEquals(listOf("kwriteconfig6", "--file", "kwinrc", "--group", "NightColor", "--key", "Active", "--notify", "false"), ran.poll(3, TimeUnit.SECONDS))
        t.action("suspend", mapOf("on" to true))
        assertEquals("inhibit", calls.poll(3, TimeUnit.SECONDS))
        t.action("suspend", mapOf("on" to true)) // already suspended: no second cookie
        t.action("suspend", mapOf("on" to false))
        assertEquals("uninhibit 5", calls.poll(3, TimeUnit.SECONDS))
        t.stop()
    }

    @Test
    fun liveReadOnly() {
        val states = LinkedBlockingQueue<Map<String, Any?>>()
        val t = NightLightTopic(run = { error("no actions") }, pollMs = 60_000)
        t.start { states += it }
        println("CHECK live night light: ${states.poll(5, TimeUnit.SECONDS)}")
        t.stop()
    }
}
