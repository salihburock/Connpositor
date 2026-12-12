package dev.connpositor.host

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.interfaces.ObjectManager
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.Variant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@Suppress("UNCHECKED_CAST")
class BluetoothTopicTest {
    @Test
    fun devicesAndGuardedActions() = PrivateBus().use { bus ->
        val calls = LinkedBlockingQueue<String>()
        val kbd = "/org/bluez/hci0/dev_AA"
        val phones = "/org/bluez/hci0/dev_BB"
        bus.connect().apply {
            exportObject(object : ObjectManager {
                override fun getObjectPath() = "/"
                override fun GetManagedObjects(): Map<DBusPath, Map<String, Map<String, Variant<*>>>> = mapOf(
                    DBusPath("/org/bluez/hci0") to mapOf("org.bluez.Adapter1" to mapOf("Powered" to Variant(true))),
                    DBusPath(kbd) to mapOf(
                        "org.bluez.Device1" to mapOf("Alias" to Variant("Klavye"), "Icon" to Variant("input-keyboard"), "Connected" to Variant(true), "Paired" to Variant(true), "UUIDs" to Variant(listOf("00001124-0000-1000-8000-00805f9b34fb"), "as")),
                        "org.bluez.Battery1" to mapOf("Percentage" to Variant(80.toByte())),
                    ),
                    DBusPath(phones) to mapOf("org.bluez.Device1" to mapOf("Alias" to Variant("Kulaklık"), "Icon" to Variant("audio-headphones"), "Connected" to Variant(false), "Paired" to Variant(true))),
                    DBusPath("/org/bluez/hci0/dev_CC") to mapOf("org.bluez.Device1" to mapOf("Alias" to Variant("Stranger"), "Connected" to Variant(false), "Paired" to Variant(false))),
                )
            })
            exportObject(object : Properties {
                override fun getObjectPath() = "/org/bluez/hci0"
                override fun <A : Any?> Get(iface: String, name: String): A = Variant(true) as A
                override fun <A : Any?> Set(iface: String, name: String, value: A) { calls += "set $name=$value" }
                override fun GetAll(iface: String): Map<String, Variant<*>> = emptyMap()
            })
            for (p in listOf(kbd, phones)) exportObject(object : BluezDevice {
                override fun getObjectPath() = p
                override fun Connect() { calls += "connect ${p.takeLast(2)}" }
                override fun Disconnect() { calls += "disconnect ${p.takeLast(2)}" }
            })
            requestBusName("org.bluez")
        }
        val ran = ArrayList<List<String>>()
        val states = LinkedBlockingQueue<Map<String, Any?>>()
        val t = BluetoothTopic(system = { bus.connect() }, run = { ran += it; "" }, pollMs = 60_000)
        t.start { states += it }
        val s = states.poll(5, TimeUnit.SECONDS)!!
        assertEquals(true, s["powered"])
        val devices = s["devices"] as List<Map<String, Any?>>
        assertEquals(listOf("Klavye", "Kulaklık"), devices.map { it["name"] }) // connected first; unpaired left out
        assertEquals(80, devices[0]["battery"])
        assertEquals(listOf(true, false), devices.map { it["input"] })

        t.action("setEnabled", mapOf("on" to false)) // a keyboard is connected: refused
        t.action("disconnect", mapOf("path" to kbd))
        t.action("connect", mapOf("path" to "/org/bluez/hci0/dev_ZZ")) // unknown device
        assertNull(calls.poll(400, TimeUnit.MILLISECONDS))
        t.action("connect", mapOf("path" to phones))
        assertEquals("connect BB", calls.poll(3, TimeUnit.SECONDS))
        t.action("setEnabled", mapOf("on" to false, "confirmed" to true))
        assertEquals("set Powered=false", calls.poll(3, TimeUnit.SECONDS))
        t.action("setEnabled", mapOf("on" to true))
        assertEquals("set Powered=true", calls.poll(3, TimeUnit.SECONDS))
        assertEquals(listOf(listOf("rfkill", "unblock", "bluetooth")), ran)
        t.stop()
    }

    @Test
    fun liveReadOnly() {
        val states = LinkedBlockingQueue<Map<String, Any?>>()
        val t = BluetoothTopic(run = { error("no actions") }, pollMs = 60_000)
        t.start { states += it }
        val s = states.poll(8, TimeUnit.SECONDS)
        t.stop()
        val devices = (s?.get("devices") as List<Map<String, Any?>>?).orEmpty()
        println("CHECK live bluetooth: available ${s?.get("available")}, powered ${s?.get("powered")}, ${devices.size} paired/connected, ${devices.count { it["connected"] == true }} connected")
    }
}
