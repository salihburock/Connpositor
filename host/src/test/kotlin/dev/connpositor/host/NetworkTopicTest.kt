package dev.connpositor.host

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@Suppress("UNCHECKED_CAST")
class NetworkTopicTest {
    private val bus = PrivateBus()
    private val calls = LinkedBlockingQueue<String>()

    @After
    fun tearDown() = bus.close()

    private open class Obj(private val path: String, private val byIface: Map<String, Map<String, Variant<*>>>) : Properties {
        override fun getObjectPath() = path
        override fun <A : Any?> Get(iface: String, name: String): A = byIface[iface]!![name]!! as A
        override fun <A : Any?> Set(iface: String, name: String, value: A) {}
        override fun GetAll(iface: String): Map<String, Variant<*>> = byIface[iface].orEmpty()
    }

    private fun p(s: String) = DBusPath("/org/freedesktop/NetworkManager/$s")
    private fun paths(vararg s: String) = Variant(s.map { p(it) }, "ao")
    private fun ap(name: String, ssid: String, strength: Int, rsn: Long, flags: Long = if (rsn != 0L) 1 else 0) = Obj(
        "/org/freedesktop/NetworkManager/AccessPoint/$name",
        mapOf(
            "org.freedesktop.NetworkManager.AccessPoint" to mapOf(
                "Ssid" to Variant(ssid.toByteArray(), "ay"), "Strength" to Variant(strength.toByte()),
                "Flags" to Variant(UInt32(flags)), "WpaFlags" to Variant(UInt32(0)), "RsnFlags" to Variant(UInt32(rsn)),
            ),
        ),
    )

    private inner class Manager : Obj(
        "/org/freedesktop/NetworkManager",
        mapOf(
            "org.freedesktop.NetworkManager" to mapOf(
                "WirelessEnabled" to Variant(true), "WirelessHardwareEnabled" to Variant(true), "Connectivity" to Variant(UInt32(4)),
                "PrimaryConnection" to Variant(p("ActiveConnection/1")), "ActivatingConnection" to Variant(DBusPath("/")),
                "ActiveConnections" to paths("ActiveConnection/1"), "Devices" to paths("Devices/1"),
            ),
        ),
    ), NmManager {
        override fun <A : Any?> Set(iface: String, name: String, value: A) { calls += "set $name=$value" }
        override fun ActivateConnection(connection: DBusPath, device: DBusPath, specificObject: DBusPath): DBusPath {
            calls += "activate ${connection.path} ${device.path}"
            return p("ActiveConnection/2")
        }
        override fun AddAndActivateConnection(settings: Map<String, Map<String, Variant<*>>>, device: DBusPath, specificObject: DBusPath): Two<DBusPath, DBusPath> {
            calls += "connect ${specificObject.path.substringAfterLast('/')} " + settings.mapValues { s -> s.value.mapValues { (it.value as Any?).let { v -> if (v is Variant<*>) v.value else v } } }
            return Two(p("Settings/9"), p("ActiveConnection/3"))
        }
        override fun DeactivateConnection(active: DBusPath) { calls += "deactivate ${active.path}" }
    }

    private inner class Wifi : Obj(
        "/org/freedesktop/NetworkManager/Devices/1",
        mapOf(
            "org.freedesktop.NetworkManager.Device" to mapOf("Interface" to Variant("wlan0"), "DeviceType" to Variant(UInt32(2))),
            "org.freedesktop.NetworkManager.Device.Wireless" to mapOf("AccessPoints" to paths("AccessPoint/1", "AccessPoint/2", "AccessPoint/3", "AccessPoint/4")),
        ),
    ), NmWireless {
        override fun RequestScan(options: Map<String, Variant<*>>) { calls += "scan" }
    }

    private inner class Settings : Obj("/org/freedesktop/NetworkManager/Settings", emptyMap()), NmSettings {
        override fun ListConnections() = listOf(p("Settings/1"), p("Settings/2"))
    }

    private class Connection(path: String, private val s: Map<String, Map<String, Variant<*>>>) : Obj(path, emptyMap()), NmConnection {
        override fun GetSettings() = s
    }

    private fun fakeNm() = bus.connect().apply {
        exportObject(Manager())
        exportObject(Wifi())
        exportObject(ap("1", "eduroam", 70, 0x200))
        exportObject(ap("2", "HomeNet", 55, 0x100))
        exportObject(ap("3", "HomeNet", 80, 0x100))
        exportObject(ap("4", "Kafe", 40, 0))
        exportObject(
            Obj(
                "/org/freedesktop/NetworkManager/ActiveConnection/1",
                mapOf(
                    "org.freedesktop.NetworkManager.Connection.Active" to mapOf(
                        "Id" to Variant("HomeNet"), "Uuid" to Variant("u-1"), "Type" to Variant("802-11-wireless"), "State" to Variant(UInt32(2)),
                        "Vpn" to Variant(false), "Devices" to paths("Devices/1"), "SpecificObject" to Variant(p("AccessPoint/3").path, "o"),
                    ),
                ),
            ),
        )
        exportObject(Settings())
        exportObject(
            Connection(
                "/org/freedesktop/NetworkManager/Settings/1",
                mapOf(
                    "connection" to mapOf("id" to Variant("HomeNet"), "uuid" to Variant("u-1"), "type" to Variant("802-11-wireless")),
                    "802-11-wireless" to mapOf("ssid" to Variant("HomeNet".toByteArray(), "ay")),
                ),
            ),
        )
        exportObject(Connection("/org/freedesktop/NetworkManager/Settings/2", mapOf("connection" to mapOf("id" to Variant("Work VPN"), "uuid" to Variant("u-2"), "type" to Variant("vpn")))))
        requestBusName("org.freedesktop.NetworkManager")
    }

    private fun topic(carrying: Set<String>): Pair<NetworkTopic, Map<String, Any?>> {
        val states = LinkedBlockingQueue<Map<String, Any?>>()
        val t = NetworkTopic(system = { bus.connect() }, clientInterfaces = { carrying }, pollMs = 60_000)
        t.start { states += it }
        return t to (states.poll(5, TimeUnit.SECONDS) ?: error("no state"))
    }

    @Test
    fun stateAsPlasmaShowsIt() {
        fakeNm()
        val (t, s) = topic(setOf("wlan0"))
        assertEquals("network-wireless-100", s["icon"])
        assertEquals("full", s["connectivity"])
        val wifi = s["wifi"] as List<Map<String, Any?>>
        assertEquals(listOf("HomeNet", "eduroam", "Kafe"), wifi.map { it["ssid"] }) // connected first; one row per name
        val home = wifi[0]
        assertEquals(80, home["signal"]) // the strongest of its two access points
        assertEquals(true, home["connected"])
        assertEquals(true, home["carriesDevices"])
        assertEquals("/org/freedesktop/NetworkManager/Settings/1", home["saved"])
        assertEquals(listOf("enterprise", "open"), wifi.drop(1).map { it["security"] })
        assertEquals(listOf("Work VPN"), (s["vpns"] as List<Map<String, Any?>>).map { it["name"] })
        t.stop()
    }

    @Test
    fun nothingCutsTheTabletOffWithoutConfirmation() {
        fakeNm()
        val (t, _) = topic(setOf("wlan0"))
        t.action("setWifi", mapOf("on" to false))
        t.action("deactivate", mapOf("active" to "/org/freedesktop/NetworkManager/ActiveConnection/1"))
        t.action("connect", mapOf("device" to "/org/freedesktop/NetworkManager/Devices/1", "ap" to "/org/freedesktop/NetworkManager/AccessPoint/4"))
        t.action("activate", mapOf("connection" to "/org/freedesktop/NetworkManager/Settings/1", "device" to "/org/freedesktop/NetworkManager/Devices/1"))
        assertNull("refused without confirmation", calls.poll(500, TimeUnit.MILLISECONDS))

        t.action("setWifi", mapOf("on" to false, "confirmed" to true))
        assertEquals("set WirelessEnabled=false", calls.poll(3, TimeUnit.SECONDS))
        t.action("deactivate", mapOf("active" to "/org/freedesktop/NetworkManager/ActiveConnection/1", "confirmed" to true))
        assertEquals("deactivate /org/freedesktop/NetworkManager/ActiveConnection/1", calls.poll(3, TimeUnit.SECONDS))
        t.stop()
    }

    @Test
    fun connectingAndScanning() {
        fakeNm()
        val (t, _) = topic(emptySet()) // the devices come in another way: no confirmation needed
        t.action("scan", emptyMap())
        assertEquals("scan", calls.poll(3, TimeUnit.SECONDS))
        t.action("connect", mapOf("device" to "/org/freedesktop/NetworkManager/Devices/1", "ap" to "/org/freedesktop/NetworkManager/AccessPoint/2", "keyMgmt" to "wpa-psk", "password" to "short"))
        assertNull("a WPA password has 8 to 64 characters", calls.poll(300, TimeUnit.MILLISECONDS))
        t.action("connect", mapOf("device" to "/org/freedesktop/NetworkManager/Devices/1", "ap" to "/org/freedesktop/NetworkManager/AccessPoint/2", "keyMgmt" to "wpa-psk", "password" to "çok gizli şifre"))
        assertEquals("connect 2 {802-11-wireless-security={key-mgmt=wpa-psk, psk=çok gizli şifre}}", calls.poll(3, TimeUnit.SECONDS))
        t.action("connect", mapOf("device" to "/org/freedesktop/NetworkManager/Devices/1", "ap" to "/org/freedesktop/NetworkManager/AccessPoint/4"))
        assertEquals("connect 4 {}", calls.poll(3, TimeUnit.SECONDS))
        t.action("activate", mapOf("connection" to "/etc/passwd")) // not a NetworkManager path
        t.action("activate", mapOf("connection" to "/org/freedesktop/NetworkManager/../../x"))
        assertNull(calls.poll(300, TimeUnit.MILLISECONDS))
        t.action("activate", mapOf("connection" to "/org/freedesktop/NetworkManager/Settings/2"))
        assertEquals("activate /org/freedesktop/NetworkManager/Settings/2 /", calls.poll(3, TimeUnit.SECONDS))
        t.stop()
    }
}

class NetworkTopicLiveTest {
    /** This laptop's NetworkManager, read only. */
    @Test
    fun liveReadOnly() {
        val states = LinkedBlockingQueue<Map<String, Any?>>()
        val t = NetworkTopic(pollMs = 60_000)
        t.start { states += it }
        val s = states.poll(10, TimeUnit.SECONDS) ?: return
        t.stop()
        @Suppress("UNCHECKED_CAST")
        val wifi = s["wifi"] as List<Map<String, Any?>>
        println("CHECK live network: icon ${s["icon"]}, connectivity ${s["connectivity"]}, wifi on ${s["wifiEnabled"]}, ${wifi.size} networks (${wifi.count { it["connected"] == true }} connected, ${wifi.count { (it["saved"] as String).isNotEmpty() }} saved), ${(s["active"] as List<*>).size} active, ${(s["vpns"] as List<*>).size} vpns")
    }
}
