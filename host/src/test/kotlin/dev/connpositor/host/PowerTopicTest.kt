package dev.connpositor.host

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.UInt64
import org.freedesktop.dbus.types.Variant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@Suppress("UNCHECKED_CAST")
class PowerTopicTest {
    private val bus = PrivateBus()
    private val calls = LinkedBlockingQueue<String>()

    @After
    fun tearDown() = bus.close()

    private open class Props(private val path: String, private val props: () -> Map<String, Variant<*>>) : Properties {
        override fun getObjectPath() = path
        override fun <A : Any?> Get(iface: String, name: String): A = props()[name]!! as A // the typed variant, as real services send it
        override fun <A : Any?> Set(iface: String, name: String, value: A) {}
        override fun GetAll(iface: String): Map<String, Variant<*>> = props()
    }

    private inner class UPowerRoot : Props("/org/freedesktop/UPower", { mapOf("OnBattery" to Variant(true)) }), UPowerIface {
        override fun EnumerateDevices() = listOf(DBusPath("/org/freedesktop/UPower/devices/battery_BAT0"), DBusPath("/org/freedesktop/UPower/devices/mouse_1"))
    }

    var brightness = 5500

    private inner class Profile : Props("/org/kde/Solid/PowerManagement/Actions/PowerProfile", { emptyMap() }), PowerProfileIface {
        override fun currentProfile() = "balanced"
        override fun profileChoices() = listOf("power-saver", "balanced", "performance")
        override fun setProfile(profile: String) { calls += "setProfile $profile" }
        override fun performanceInhibitedReason() = ""
        override fun performanceDegradedReason() = "lap-detected"
    }

    private inner class PowerManagement : Props("/org/kde/Solid/PowerManagement", { emptyMap() }), PowerManagementIface {
        override fun smoothedBatteryRemainingTime() = UInt64(5_400_000L)
    }

    private inner class Brightness : Props("/org/kde/ScreenBrightness", { mapOf("DisplaysDBusNames" to Variant(listOf("display0"), "as")) }), ScreenBrightnessIface {
        override fun AdjustBrightnessStep(action: UInt32, flags: UInt32) { calls += "step ${action.toLong()} flags ${flags.toLong()}" }
    }

    private inner class Display : Props(
        "/org/kde/ScreenBrightness/display0",
        { mapOf("Label" to Variant("Built-in Screen"), "Brightness" to Variant(brightness), "MaxBrightness" to Variant(10000), "IsInternal" to Variant(true)) },
    ), ScreenBrightnessDisplayIface {
        override fun SetBrightness(value: Int, flags: UInt32) { calls += "set $value flags ${flags.toLong()}"; brightness = value }
    }

    private inner class PmInhibit : PowerInhibitIface {
        override fun getObjectPath() = "/org/freedesktop/PowerManagement/Inhibit"
        override fun Inhibit(application: String, reason: String): UInt32 { calls += "pm inhibit $application"; return UInt32(11) }
        override fun UnInhibit(cookie: UInt32) { calls += "pm uninhibit ${cookie.toLong()}" }
    }

    private inner class SsInhibit : ScreenSaverInhibitIface {
        override fun getObjectPath() = "/ScreenSaver"
        override fun Inhibit(application: String, reason: String): UInt32 { calls += "ss inhibit $application"; return UInt32(22) }
        override fun UnInhibit(cookie: UInt32) { calls += "ss uninhibit ${cookie.toLong()}" }
    }

    private fun fakeServices() {
        bus.connect().apply {
            exportObject(UPowerRoot())
            exportObject(Props("/org/freedesktop/UPower/devices/DisplayDevice") { mapOf("IsPresent" to Variant(true), "Percentage" to Variant(61.0), "State" to Variant(UInt32(2))) })
            exportObject(Props("/org/freedesktop/UPower/devices/battery_BAT0") { mapOf("Type" to Variant(UInt32(2)), "PowerSupply" to Variant(true), "Percentage" to Variant(61.0)) })
            exportObject(Props("/org/freedesktop/UPower/devices/mouse_1") { mapOf("Type" to Variant(UInt32(5)), "PowerSupply" to Variant(false), "Percentage" to Variant(30.0), "Vendor" to Variant("Logi"), "Model" to Variant("MX")) })
            requestBusName("org.freedesktop.UPower")
        }
        bus.connect().apply {
            exportObject(Profile())
            exportObject(PowerManagement())
            exportObject(
                Props("/org/kde/Solid/PowerManagement/PolicyAgent") {
                    mapOf("RequestedInhibitions" to Variant(listOf(Inhibition("idle", "org.kde.kdeconnect.daemon", "Phone is connected", "block", UInt32(3))), "a(ssssu)"))
                },
            )
            requestBusName("org.kde.Solid.PowerManagement")
        }
        bus.connect().apply { exportObject(Brightness()); exportObject(Display()); requestBusName("org.kde.ScreenBrightness") }
        bus.connect().apply { exportObject(PmInhibit()); requestBusName("org.freedesktop.PowerManagement") }
        bus.connect().apply { exportObject(SsInhibit()); requestBusName("org.freedesktop.ScreenSaver") }
    }

    @Test
    fun readsStateAndActs() {
        fakeServices()
        val states = LinkedBlockingQueue<Map<String, Any?>>()
        val topic = PowerTopic(system = { bus.connect() }, session = { bus.connect() }, pollMs = 200, appName = { if (it == "org.kde.kdeconnect.daemon") "KDE Connect" else null })
        topic.start { states += it }
        val s = states.poll(5, TimeUnit.SECONDS) ?: error("no state")
        assertEquals(true, s["onBattery"])
        val b = s["battery"] as Map<String, Any?>
        assertEquals(61.0, b["percent"])
        assertEquals("discharging", b["state"])
        assertEquals(5_400_000L, b["remainingMs"])
        assertEquals("battery-060", b["icon"])
        assertEquals(listOf("Logi MX"), (s["peripherals"] as List<Map<String, Any?>>).map { it["name"] })
        assertEquals("balanced", (s["profiles"] as Map<String, Any?>)["active"])
        assertEquals("lap-detected", (s["profiles"] as Map<String, Any?>)["degradedReason"])
        assertEquals(listOf(mapOf("app" to "org.kde.kdeconnect.daemon", "name" to "KDE Connect", "reason" to "Phone is connected")), s["inhibitions"])
        assertEquals(listOf(mapOf("id" to "display0", "label" to "Built-in Screen", "value" to 5500, "max" to 10000, "internal" to true)), s["brightness"])
        assertEquals(false, s["blockSleep"])

        topic.action("setBrightness", mapOf("id" to "display0", "value" to 7000.0))
        assertEquals("set 7000 flags 1", calls.poll(3, TimeUnit.SECONDS)) // no OSD on the laptop
        topic.action("setBrightness", mapOf("id" to "display0", "value" to 0.0))
        assertEquals("set 100 flags 1", calls.poll(3, TimeUnit.SECONDS)) // never fully dark
        topic.action("setBrightness", mapOf("id" to "../evil", "value" to 1.0)) // not a display: nothing
        topic.action("stepBrightness", mapOf("up" to false, "small" to true))
        assertEquals("step 3 flags 1", calls.poll(3, TimeUnit.SECONDS))
        topic.action("setProfile", mapOf("profile" to "turbo")) // not a choice: nothing
        topic.action("setProfile", mapOf("profile" to "performance"))
        assertEquals("setProfile performance", calls.poll(3, TimeUnit.SECONDS))
        topic.action("blockSleep", mapOf("on" to true))
        assertEquals(setOf("pm inhibit connpositor-host", "ss inhibit connpositor-host"), setOf(calls.poll(3, TimeUnit.SECONDS), calls.poll(3, TimeUnit.SECONDS)))
        val blocked = generateSequence { states.poll(3, TimeUnit.SECONDS) }.first { it["blockSleep"] == true }
        assertEquals(true, blocked["blockSleep"])
        topic.stop() // releases the block
        assertEquals(setOf("pm uninhibit 11", "ss uninhibit 22"), setOf(calls.poll(3, TimeUnit.SECONDS), calls.poll(3, TimeUnit.SECONDS)))
        assertNull(calls.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun batteryIconsAsPlasmaShowsThem() {
        assertEquals("battery-100-charging", PowerTopic.batteryIcon(97.0, true, "balanced"))
        assertEquals("battery-010", PowerTopic.batteryIcon(6.0, false, null))
        assertEquals("battery-000", PowerTopic.batteryIcon(5.0, false, null))
        assertEquals("battery-040-profile-powersave", PowerTopic.batteryIcon(40.0, false, "power-saver"))
    }
}

class PowerTopicLiveTest {
    /** This laptop's real battery, profiles and brightness, read only (no actions). */
    @org.junit.Test
    fun liveReadOnly() {
        if (System.getenv("DBUS_SESSION_BUS_ADDRESS") == null) return
        val states = LinkedBlockingQueue<Map<String, Any?>>()
        val t = PowerTopic(pollMs = 60_000)
        t.start { states += it }
        val s = states.poll(10, TimeUnit.SECONDS) ?: error("no state")
        t.stop()
        @Suppress("UNCHECKED_CAST")
        val b = s["battery"] as Map<String, Any?>?
        println("CHECK live power: battery ${b?.get("percent")}% ${b?.get("state")} icon ${b?.get("icon")}, profiles ${(s["profiles"] as Map<*, *>?)?.get("choices")}, displays ${(s["brightness"] as List<*>).size}, inhibitions ${(s["inhibitions"] as List<*>).size}, blockSleep ${s["blockSleep"]}")
    }
}
