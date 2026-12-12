package dev.connpositor.host

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

@DBusInterfaceName("org.freedesktop.UPower")
interface UPowerIface : DBusInterface {
    fun EnumerateDevices(): List<DBusPath>
}

@DBusInterfaceName("org.kde.Solid.PowerManagement.Actions.PowerProfile")
interface PowerProfileIface : DBusInterface {
    fun currentProfile(): String
    fun profileChoices(): List<String>
    fun setProfile(profile: String)
    fun performanceInhibitedReason(): String
    fun performanceDegradedReason(): String
}

@DBusInterfaceName("org.kde.Solid.PowerManagement")
interface PowerManagementIface : DBusInterface {
    fun smoothedBatteryRemainingTime(): org.freedesktop.dbus.types.UInt64
}

@DBusInterfaceName("org.kde.ScreenBrightness")
interface ScreenBrightnessIface : DBusInterface {
    fun AdjustBrightnessStep(action: UInt32, flags: UInt32)
}

@DBusInterfaceName("org.kde.ScreenBrightness.Display")
interface ScreenBrightnessDisplayIface : DBusInterface {
    fun SetBrightness(value: Int, flags: UInt32)
}

@DBusInterfaceName("org.freedesktop.PowerManagement.Inhibit")
interface PowerInhibitIface : DBusInterface {
    fun Inhibit(application: String, reason: String): UInt32
    fun UnInhibit(cookie: UInt32)
}

@DBusInterfaceName("org.freedesktop.ScreenSaver")
interface ScreenSaverInhibitIface : DBusInterface {
    fun Inhibit(application: String, reason: String): UInt32
    fun UnInhibit(cookie: UInt32)
}

/** An entry of PowerDevil's PolicyAgent.RequestedInhibitions: (what, application, reason, mode, flags). */
class Inhibition(
    @field:org.freedesktop.dbus.annotations.Position(0) val what: String,
    @field:org.freedesktop.dbus.annotations.Position(1) val app: String,
    @field:org.freedesktop.dbus.annotations.Position(2) val reason: String,
    @field:org.freedesktop.dbus.annotations.Position(3) val mode: String,
    @field:org.freedesktop.dbus.annotations.Position(4) val flags: UInt32,
) : Struct()

/**
 * Battery, power profiles, sleep blocking and screen brightness (Plasma's battery and brightness
 * widgets) for the tablet. Batteries from UPower (system bus); remaining time, power profiles,
 * the applications blocking sleep and brightness from PowerDevil (session bus). Read again when one
 * of them signals a change, and every few seconds in any case.
 *
 * "Block sleep" holds this host's own inhibitions (PowerManagement and ScreenSaver), which end with
 * its D-Bus connection: if the host stops, the laptop may sleep again.
 *
 * Topic "power": { onBattery, battery: { percent, state, remainingMs, icon } | null,
 * peripherals: [{ name, type, percent, icon }], profiles: { choices, active, inhibitedReason,
 * degradedReason } | null, blockSleep, inhibitions: [{ app, reason }], brightness: [{ id, label,
 * value, max }] }.
 */
class PowerTopic(
    private val system: () -> DBusConnection = { DBusConnectionBuilder.forSystemBus().withShared(false).build() },
    private val session: () -> DBusConnection = { DBusConnectionBuilder.forSessionBus().withShared(false).build() },
    private val pollMs: Long = 3000,
    /** An application's name from its id (its desktop entry), as Plasma names who blocks sleep. */
    private val appName: (String) -> String? = { Applications.get(it)?.name },
) : ShellService.Topic {
    override val name = "power"
    private val log = Log("power")
    private var sys: DBusConnection? = null
    private var ses: DBusConnection? = null
    private lateinit var publish: (Map<String, Any?>) -> Unit
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "power").apply { isDaemon = true } }
    private var pending: ScheduledFuture<*>? = null
    /** This host's inhibition cookies while it blocks sleep. */
    private var cookies: Pair<UInt32?, UInt32?>? = null
    private var displays: List<String> = emptyList()

    override fun start(publish: (Map<String, Any?>) -> Unit) {
        this.publish = publish
        timer.scheduleWithFixedDelay({ refresh() }, 0, pollMs, TimeUnit.MILLISECONDS)
    }

    override fun stop() {
        runCatching { setBlockSleep(false) }
        timer.shutdownNow()
        runCatching { sys?.close() }
        runCatching { ses?.close() }
    }

    @Synchronized
    private fun wake() {
        pending?.cancel(false)
        pending = timer.schedule({ refresh() }, 100, TimeUnit.MILLISECONDS)
    }

    private fun systemBus(): DBusConnection = sys ?: system().also { c ->
        sys = c
        runCatching { c.addSigHandler(Properties.PropertiesChanged::class.java, "org.freedesktop.UPower") { wake() } }
    }

    private fun sessionBus(): DBusConnection = ses ?: session().also { c ->
        ses = c
        runCatching { c.addSigHandler(Properties.PropertiesChanged::class.java, "org.kde.ScreenBrightness") { wake() } }
        runCatching { c.addSigHandler(Properties.PropertiesChanged::class.java, "org.kde.Solid.PowerManagement") { wake() } }
    }

    private fun refresh() {
        val state = runCatching { read() }.onFailure { log.debug("read: $it") }.getOrNull() ?: return
        publish(state)
    }

    private fun read(): Map<String, Any?> {
        val battery = runCatching { batteries() }.onFailure { log.debug("upower: $it"); runCatching { sys?.close() }; sys = null }.getOrNull()
        val s = runCatching { sessionBus() }.getOrNull()
        val profiles = s?.let { c ->
            runCatching {
                val p = c.getRemoteObject(POWERDEVIL, "/org/kde/Solid/PowerManagement/Actions/PowerProfile", PowerProfileIface::class.java)
                mapOf(
                    "choices" to p.profileChoices(), "active" to p.currentProfile(),
                    "inhibitedReason" to runCatching { p.performanceInhibitedReason() }.getOrDefault(""),
                    "degradedReason" to runCatching { p.performanceDegradedReason() }.getOrDefault(""),
                )
            }.getOrNull()
        }
        val remaining = s?.let { c ->
            runCatching { c.getRemoteObject(POWERDEVIL, "/org/kde/Solid/PowerManagement", PowerManagementIface::class.java).smoothedBatteryRemainingTime().toLong() }.getOrNull()
        }
        @Suppress("UNCHECKED_CAST")
        val inhibitions = s?.let { c ->
            runCatching {
                val v = c.getRemoteObject(POWERDEVIL, "/org/kde/Solid/PowerManagement/PolicyAgent", Properties::class.java)
                    .Get<Any>("org.kde.Solid.PowerManagement.PolicyAgent", "RequestedInhibitions")
                val list = when (val u = unwrap(v)) {
                    is List<*> -> u
                    is Array<*> -> u.toList()
                    else -> emptyList()
                }
                list.mapNotNull { e ->
                    val f = when (e) {
                        is Inhibition -> listOf(e.what, e.app, e.reason)
                        is Struct -> e.parameters.toList()
                        is Array<*> -> e.toList()
                        else -> null
                    } ?: return@mapNotNull null
                    val app = f.getOrNull(1)?.toString().orEmpty()
                    mapOf("app" to app, "name" to (appName(app) ?: app), "reason" to f.getOrNull(2)?.toString().orEmpty())
                }.filter { it["app"] != "connpositor-host" }
            }.onFailure { log.debug("inhibitions: $it") }.getOrDefault(emptyList())
        } ?: emptyList()
        val brightness = s?.let { c ->
            runCatching {
                val names = unwrap(c.getRemoteObject(BRIGHTNESS, "/org/kde/ScreenBrightness", Properties::class.java).Get<Any>(BRIGHTNESS, "DisplaysDBusNames")) as? List<*>
                val ids = names.orEmpty().map { it.toString() }
                displays = ids
                ids.map { id ->
                    val all = c.getRemoteObject(BRIGHTNESS, "/org/kde/ScreenBrightness/$id", Properties::class.java).GetAll("$BRIGHTNESS.Display")
                    mapOf(
                        "id" to id, "label" to (unwrap(all["Label"]) as? String ?: id),
                        "value" to ((unwrap(all["Brightness"]) as? Number)?.toInt() ?: 0),
                        "max" to ((unwrap(all["MaxBrightness"]) as? Number)?.toInt() ?: 0),
                        "internal" to (unwrap(all["IsInternal"]) == true),
                    )
                }
            }.getOrDefault(emptyList())
        } ?: emptyList()
        val bat = battery?.first
        return mapOf(
            "onBattery" to (battery?.third ?: false),
            "battery" to bat?.let { b ->
                b + mapOf(
                    "remainingMs" to (remaining ?: 0L),
                    "icon" to batteryIcon((b["percent"] as Number).toDouble(), b["state"] == "charging", profiles?.get("active") as? String),
                )
            },
            "peripherals" to (battery?.second ?: emptyList()),
            "profiles" to profiles,
            "blockSleep" to (cookies != null),
            "inhibitions" to inhibitions,
            "brightness" to brightness,
        )
    }

    /** (laptop battery or null, other devices' batteries, on battery). */
    private fun batteries(): Triple<Map<String, Any?>?, List<Map<String, Any?>>, Boolean> {
        val c = systemBus()
        val onBattery = unwrap(c.getRemoteObject(UPOWER, "/org/freedesktop/UPower", Properties::class.java).Get<Any>(UPOWER, "OnBattery")) == true
        val display = c.getRemoteObject(UPOWER, "/org/freedesktop/UPower/devices/DisplayDevice", Properties::class.java).GetAll("$UPOWER.Device")
        val present = unwrap(display["IsPresent"]) == true
        val battery = if (!present) null else mapOf(
            "percent" to ((unwrap(display["Percentage"]) as? Number)?.toDouble() ?: 0.0),
            "state" to stateName((unwrap(display["State"]) as? Number)?.toInt() ?: 0),
        )
        val peripherals = c.getRemoteObject(UPOWER, "/org/freedesktop/UPower", UPowerIface::class.java).EnumerateDevices().mapNotNull { path ->
            runCatching {
                val d = c.getRemoteObject(UPOWER, path.path, Properties::class.java).GetAll("$UPOWER.Device")
                val type = (unwrap(d["Type"]) as? Number)?.toInt() ?: 0
                // Line power and the laptop's own batteries are not peripherals.
                if (type == 1 || unwrap(d["PowerSupply"]) == true) return@runCatching null
                mapOf(
                    "name" to listOf(unwrap(d["Vendor"]), unwrap(d["Model"])).mapNotNull { (it as? String)?.takeIf { s -> s.isNotBlank() } }.joinToString(" ").ifBlank { typeName(type) },
                    "type" to typeName(type),
                    "percent" to ((unwrap(d["Percentage"]) as? Number)?.toDouble() ?: 0.0),
                    "icon" to peripheralIcon(type),
                )
            }.getOrNull()
        }
        return Triple(battery, peripherals, onBattery)
    }

    // ------------------------------------------------------------ actions

    override fun action(action: String, args: Map<String, Any?>) {
        val s = sessionBus()
        when (action) {
            "setProfile" -> {
                val profile = args["profile"] as? String ?: return
                val p = s.getRemoteObject(POWERDEVIL, "/org/kde/Solid/PowerManagement/Actions/PowerProfile", PowerProfileIface::class.java)
                if (profile in p.profileChoices()) p.setProfile(profile)
            }
            "blockSleep" -> setBlockSleep(args["on"] == true)
            "setBrightness" -> {
                val id = args["id"] as? String ?: return
                if (id !in displays || !id.matches(Regex("[A-Za-z0-9_]+"))) return
                val value = (args["value"] as? Number)?.toInt() ?: return
                val max = (unwrap(s.getRemoteObject(BRIGHTNESS, "/org/kde/ScreenBrightness/$id", Properties::class.java).Get<Any>("$BRIGHTNESS.Display", "MaxBrightness")) as? Number)?.toInt() ?: return
                // Never fully dark from here: the laptop's screen is what is streamed.
                s.getRemoteObject(BRIGHTNESS, "/org/kde/ScreenBrightness/$id", ScreenBrightnessDisplayIface::class.java)
                    .SetBrightness(value.coerceIn((max / 100).coerceAtLeast(1), max), UInt32(SUPPRESS_OSD))
            }
            "stepBrightness" -> {
                val step = when {
                    args["up"] == true && args["small"] == true -> 2L
                    args["up"] == true -> 0L
                    args["small"] == true -> 3L
                    else -> 1L
                }
                s.getRemoteObject(BRIGHTNESS, "/org/kde/ScreenBrightness", ScreenBrightnessIface::class.java).AdjustBrightnessStep(UInt32(step), UInt32(SUPPRESS_OSD))
            }
            else -> return
        }
        wake()
    }

    @Synchronized
    private fun setBlockSleep(on: Boolean) {
        val s = sessionBus()
        if (on && cookies == null) {
            val pm = runCatching { s.getRemoteObject("org.freedesktop.PowerManagement", "/org/freedesktop/PowerManagement/Inhibit", PowerInhibitIface::class.java).Inhibit(APP, REASON) }.getOrNull()
            val ss = runCatching { s.getRemoteObject("org.freedesktop.ScreenSaver", "/ScreenSaver", ScreenSaverInhibitIface::class.java).Inhibit(APP, REASON) }.getOrNull()
            cookies = pm to ss
            log.info("sleep and screen locking blocked (from a device)")
        } else if (!on) {
            val c = cookies ?: return
            c.first?.let { runCatching { s.getRemoteObject("org.freedesktop.PowerManagement", "/org/freedesktop/PowerManagement/Inhibit", PowerInhibitIface::class.java).UnInhibit(it) } }
            c.second?.let { runCatching { s.getRemoteObject("org.freedesktop.ScreenSaver", "/ScreenSaver", ScreenSaverInhibitIface::class.java).UnInhibit(it) } }
            cookies = null
            log.info("sleep and screen locking allowed again")
        }
    }

    companion object {
        private const val UPOWER = "org.freedesktop.UPower"
        private const val POWERDEVIL = "org.kde.Solid.PowerManagement"
        private const val BRIGHTNESS = "org.kde.ScreenBrightness"
        private const val SUPPRESS_OSD = 1L
        private const val APP = "connpositor-host"
        private const val REASON = "Blocked from a Connpositor device"

        private fun unwrap(v: Any?): Any? = if (v is Variant<*>) unwrap(v.value) else v

        fun stateName(state: Int) = when (state) {
            1 -> "charging"
            2 -> "discharging"
            3 -> "empty"
            4 -> "full"
            5, 6 -> "pending"
            else -> "unknown"
        }

        private fun typeName(type: Int) = when (type) {
            2 -> "battery"; 3 -> "ups"; 4 -> "monitor"; 5 -> "mouse"; 6 -> "keyboard"; 7 -> "pda"; 8 -> "phone"
            12 -> "tablet"; 13 -> "computer"; 14 -> "gaming-input"; 15 -> "pen"; 17 -> "headset"; 18 -> "speakers"; 19 -> "headphones"
            else -> "device"
        }

        private fun peripheralIcon(type: Int) = when (type) {
            5 -> "input-mouse-battery"; 6 -> "input-keyboard-battery"; 8 -> "phone-battery"; 12 -> "tablet-battery"
            14 -> "input-gaming-battery"; 15 -> "input-tablet-battery"; 17, 19 -> "audio-headset-battery"; 18 -> "audio-speakers-battery"
            else -> "battery-good"
        }

        /** As Plasma's BatteryIcon.qml: the level in tens, "-charging", the power profile. */
        fun batteryIcon(percent: Double, charging: Boolean, profile: String?): String {
            val level = when {
                percent >= 95 -> "100"; percent >= 85 -> "090"; percent >= 75 -> "080"; percent >= 65 -> "070"
                percent >= 55 -> "060"; percent >= 45 -> "050"; percent >= 35 -> "040"; percent >= 25 -> "030"
                percent >= 15 -> "020"; percent > 5 -> "010"; else -> "000"
            }
            val suffix = when (profile) {
                "power-saver" -> "-profile-powersave"
                "performance" -> "-profile-performance"
                else -> ""
            }
            return "battery-$level" + (if (charging) "-charging" else "") + suffix
        }
    }
}
