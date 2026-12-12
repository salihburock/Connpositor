package dev.connpositor.host

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.Variant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

@DBusInterfaceName("org.freedesktop.NetworkManager")
interface NmManager : DBusInterface {
    fun ActivateConnection(connection: DBusPath, device: DBusPath, specificObject: DBusPath): DBusPath
    fun AddAndActivateConnection(settings: Map<String, Map<String, Variant<*>>>, device: DBusPath, specificObject: DBusPath): Two<DBusPath, DBusPath>
    fun DeactivateConnection(active: DBusPath)
}

@DBusInterfaceName("org.freedesktop.NetworkManager.Device.Wireless")
interface NmWireless : DBusInterface {
    fun RequestScan(options: Map<String, Variant<*>>)
}

@DBusInterfaceName("org.freedesktop.NetworkManager.Settings")
interface NmSettings : DBusInterface {
    fun ListConnections(): List<DBusPath>
}

@DBusInterfaceName("org.freedesktop.NetworkManager.Settings.Connection")
interface NmConnection : DBusInterface {
    fun GetSettings(): Map<String, Map<String, Variant<*>>>
}

/**
 * The network widget (plasma-nm) for the tablet: the state and icon as Plasma's tray shows them,
 * the Wi-Fi networks (one row per name, the strongest access point, saved or not), active
 * connections and VPNs, from NetworkManager on the system bus.
 *
 * The tablet is often connected through this laptop's Wi-Fi: anything that can cut that link
 * (Wi-Fi off, disconnecting or switching the network that carries a device's connection) is done
 * only when the action says the user confirmed it ("confirmed": true); the state marks what carries
 * devices' connections ("carriesDevices"), so the tablet knows when to ask.
 *
 * Topic "network": { icon, busy, connectivity, wifiEnabled, wifiHardware, active: [{ path, uuid,
 * name, type, state, vpn, devices, carriesDevices }], wifi: [{ ssid, signal, security, saved,
 * connected, activating, device, ap, carriesDevices }], vpns: [{ path, name, active }] }.
 */
class NetworkTopic(
    private val system: () -> DBusConnection = { DBusConnectionBuilder.forSystemBus().withShared(false).build() },
    /** Interfaces (e.g. "wlan0") that carry a connected device's connection. */
    private val clientInterfaces: () -> Set<String> = { emptySet() },
    private val pollMs: Long = 4000,
) : ShellService.Topic {
    override val name = "network"
    private val log = Log("network")
    private var bus: DBusConnection? = null
    private lateinit var publish: (Map<String, Any?>) -> Unit
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "network").apply { isDaemon = true } }
    private var pending: ScheduledFuture<*>? = null
    @Volatile private var saved: Pair<Long, List<Saved>> = 0L to emptyList()
    /** What the last state said (paths the tablet may name in actions). */
    @Volatile private var last: State? = null

    private class Saved(val path: String, val id: String, val uuid: String, val type: String, val ssid: String?)

    private class State(val carryingDevices: Set<String>, val carryingActive: Set<String>, val activeByDevice: Map<String, String>, val wifiDevices: List<String>)

    override fun start(publish: (Map<String, Any?>) -> Unit) {
        this.publish = publish
        timer.scheduleWithFixedDelay({ refresh() }, 0, pollMs, TimeUnit.MILLISECONDS)
    }

    override fun stop() {
        timer.shutdownNow()
        runCatching { bus?.close() }
    }

    private fun conn(): DBusConnection = bus ?: system().also { c ->
        bus = c
        runCatching { c.addSigHandler(Properties.PropertiesChanged::class.java, NM) { wake() } }
    }

    @Synchronized
    private fun wake() {
        pending?.cancel(false)
        pending = timer.schedule({ refresh() }, 250, TimeUnit.MILLISECONDS)
    }

    private fun refresh() {
        runCatching { publish(read()) }.onFailure {
            log.debug("read: $it")
            runCatching { bus?.close() }
            bus = null
        }
    }

    private fun props(path: String, iface: String): Map<String, Any?> =
        conn().getRemoteObject(NM, path, Properties::class.java).GetAll(iface).mapValues { unwrap(it.value) }

    private fun savedConnections(): List<Saved> {
        val (at, list) = saved
        if (System.currentTimeMillis() - at < 30_000 && list.isNotEmpty()) return list
        val c = conn()
        val fresh = c.getRemoteObject(NM, "/org/freedesktop/NetworkManager/Settings", NmSettings::class.java).ListConnections().mapNotNull { p ->
            runCatching {
                val s = c.getRemoteObject(NM, p.path, NmConnection::class.java).GetSettings()
                val con = s["connection"].orEmpty().mapValues { unwrap(it.value) }
                val ssid = s["802-11-wireless"]?.get("ssid")?.let { ssid(unwrap(it)) }
                Saved(p.path, con["id"] as? String ?: "", con["uuid"] as? String ?: "", con["type"] as? String ?: "", ssid)
            }.getOrNull()
        }
        saved = System.currentTimeMillis() to fresh
        return fresh
    }

    fun read(): Map<String, Any?> {
        val m = props(MANAGER, NM)
        val carrying = clientInterfaces()
        val savedList = savedConnections()
        // Active connections.
        val activePaths = paths(m["ActiveConnections"])
        val primary = pathOf(m["PrimaryConnection"])
        val activating = pathOf(m["ActivatingConnection"])?.takeIf { it != "/" }
        val devicesIface = HashMap<String, String>()
        val active = activePaths.mapNotNull { p ->
            runCatching {
                val a = props(p, "$NM.Connection.Active")
                val devs = paths(a["Devices"]).map { d -> devicesIface.getOrPut(d) { props(d, "$NM.Device")["Interface"] as? String ?: "" } }
                mapOf(
                    "path" to p, "uuid" to a["Uuid"], "name" to a["Id"], "type" to a["Type"],
                    "state" to activeState((a["State"] as? Number)?.toInt() ?: 0), "vpn" to (a["Vpn"] == true),
                    "devices" to devs, "carriesDevices" to devs.any { it in carrying },
                    "specific" to pathOf(a["SpecificObject"]), "deviceIds" to paths(a["Devices"]),
                    "primary" to (p == primary),
                )
            }.getOrNull()
        }
        // Wi-Fi networks: one per name, the strongest access point.
        val devices = paths(m["Devices"])
        val wifiDevices = devices.filter { d -> runCatching { (props(d, "$NM.Device")["DeviceType"] as? Number)?.toInt() == 2 }.getOrDefault(false) }
        val activeBySpecific = active.associateBy { it["specific"] as? String }
        val activeByDevice = active.flatMap { a -> (a["deviceIds"] as List<*>).map { it.toString() to a["path"].toString() } }.toMap()
        val networks = LinkedHashMap<String, MutableMap<String, Any?>>()
        for (d in wifiDevices) {
            val iface = devicesIface.getOrPut(d) { props(d, "$NM.Device")["Interface"] as? String ?: "" }
            val w = props(d, "$NM.Device.Wireless")
            for (ap in paths(w["AccessPoints"])) {
                val a = runCatching { props(ap, "$NM.AccessPoint") }.getOrNull() ?: continue
                val ssid = ssid(a["Ssid"]) ?: continue
                if (ssid.isEmpty()) continue
                val strength = ((a["Strength"] as? Number)?.toInt() ?: 0) and 0xff
                val activeHere = activeBySpecific[ap]
                val prev = networks[ssid]
                if (prev != null && (prev["signal"] as Int) >= strength && activeHere == null) continue
                val savedConn = savedList.firstOrNull { it.type == "802-11-wireless" && it.ssid == ssid }
                networks[ssid] = linkedMapOf(
                    "ssid" to ssid, "signal" to strength,
                    "security" to security(num(a["Flags"]), num(a["WpaFlags"]), num(a["RsnFlags"])),
                    "saved" to (savedConn?.path ?: ""),
                    "connected" to (activeHere?.get("state") == "activated"),
                    "activating" to (activeHere?.get("state") == "activating"),
                    "device" to d, "ap" to ap,
                    "carriesDevices" to (activeHere != null && iface in carrying),
                )
            }
        }
        val wifi = networks.values.sortedWith(compareBy({ !(it["connected"] as Boolean) }, { (it["saved"] as String).isEmpty() }, { -(it["signal"] as Int) }))
        val vpns = savedList.filter { it.type == "vpn" || it.type == "wireguard" }.map { s ->
            mapOf("path" to s.path, "name" to s.id, "active" to active.any { it["uuid"] == s.uuid })
        }
        last = State(
            carryingDevices = devicesIface.filterValues { it in carrying }.keys,
            carryingActive = active.filter { it["carriesDevices"] == true }.map { it["path"].toString() }.toSet(),
            activeByDevice = activeByDevice,
            wifiDevices = wifiDevices,
        )
        val connectivity = (m["Connectivity"] as? Number)?.toInt() ?: 0
        val wifiOn = m["WirelessEnabled"] == true
        return linkedMapOf(
            "icon" to icon(active, wifi, primary, activating, connectivity, wifiOn, m["WirelessHardwareEnabled"] == true),
            "busy" to (activating != null),
            "connectivity" to when (connectivity) { 1 -> "none"; 2 -> "portal"; 3 -> "limited"; 4 -> "full"; else -> "unknown" },
            "wifiEnabled" to wifiOn,
            "wifiHardware" to (m["WirelessHardwareEnabled"] == true),
            "active" to active.map { it - "specific" - "deviceIds" },
            "wifi" to wifi,
            "vpns" to vpns,
        )
    }

    // ------------------------------------------------------------ actions

    override fun action(action: String, args: Map<String, Any?>) {
        val c = conn()
        val s = last ?: run { read(); last } ?: return
        val confirmed = args["confirmed"] == true
        val manager = c.getRemoteObject(NM, MANAGER, NmManager::class.java)
        fun path(key: String): DBusPath? = (args[key] as? String)?.takeIf { it.startsWith("/org/freedesktop/NetworkManager/") && !it.contains("..") }?.let(::DBusPath)
        when (action) {
            "setWifi" -> {
                val on = args["on"] == true
                // Turning Wi-Fi off drops every device connected through it.
                if (!on && s.carryingDevices.any { it in s.wifiDevices } && !confirmed) return refuse(action)
                c.getRemoteObject(NM, MANAGER, Properties::class.java).Set(NM, "WirelessEnabled", on)
            }
            "scan" -> for (d in s.wifiDevices) runCatching { c.getRemoteObject(NM, d, NmWireless::class.java).RequestScan(emptyMap()) }
            "activate" -> {
                val connection = path("connection") ?: return
                val device = path("device") ?: DBusPath("/")
                // Switching the network of the interface that carries devices drops them while it switches.
                if (device.path in s.carryingDevices && !confirmed) return refuse(action)
                manager.ActivateConnection(connection, device, path("ap") ?: DBusPath("/"))
            }
            "connect" -> {
                val device = path("device") ?: return
                val ap = path("ap") ?: return
                if (device.path in s.carryingDevices && !confirmed) return refuse(action)
                val password = args["password"] as? String
                val keyMgmt = args["keyMgmt"] as? String
                val settings = HashMap<String, Map<String, Variant<*>>>()
                if (keyMgmt != null && keyMgmt in setOf("wpa-psk", "sae")) {
                    if (password == null || password.length !in 8..64) return
                    settings["802-11-wireless-security"] = mapOf("key-mgmt" to Variant(keyMgmt), "psk" to Variant(password))
                }
                manager.AddAndActivateConnection(settings, device, ap)
                saved = 0L to emptyList()
            }
            "deactivate" -> {
                val active = path("active") ?: return
                if (active.path in s.carryingActive && !confirmed) return refuse(action)
                manager.DeactivateConnection(active)
            }
            else -> return
        }
        wake()
    }

    private fun refuse(action: String) = log.warn("$action not done: it would disconnect a device and was not confirmed")

    companion object {
        private const val NM = "org.freedesktop.NetworkManager"
        private const val MANAGER = "/org/freedesktop/NetworkManager"

        private fun unwrap(v: Any?): Any? = if (v is Variant<*>) unwrap(v.value) else v
        private fun num(v: Any?): Long = (unwrap(v) as? Number)?.toLong() ?: 0L

        /** An object path, however it was decoded (NetworkManager's come as plain strings inside variants). */
        private fun pathOf(v: Any?): String? = when (val u = unwrap(v)) {
            is DBusPath -> u.path
            is String -> u
            else -> null
        }

        private fun paths(v: Any?): List<String> = when (val u = unwrap(v)) {
            is List<*> -> u.mapNotNull { (it as? DBusPath)?.path ?: it as? String }
            is Array<*> -> u.mapNotNull { (it as? DBusPath)?.path ?: it as? String }
            else -> emptyList()
        }

        /** An SSID (bytes) as text. */
        fun ssid(v: Any?): String? = when (val u = unwrap(v)) {
            is ByteArray -> String(u, Charsets.UTF_8)
            is List<*> -> String(u.mapNotNull { (it as? Number)?.toByte() }.toByteArray(), Charsets.UTF_8)
            else -> null
        }

        fun activeState(s: Int) = when (s) { 1 -> "activating"; 2 -> "activated"; 3 -> "deactivating"; 4 -> "deactivated"; else -> "unknown" }

        /** From the access point's flags (nm-dbus-interface.h): what connecting needs. */
        fun security(flags: Long, wpa: Long, rsn: Long): String {
            val all = wpa or rsn
            return when {
                all and 0x200L != 0L -> "enterprise"
                all and 0x400L != 0L && all and 0x100L == 0L -> "sae"
                all and 0x100L != 0L -> "wpa-psk"
                all and 0x800L != 0L -> "owe"
                flags and 0x1L != 0L && all == 0L -> "wep"
                else -> "open"
            }
        }

        /** plasma-nm's tray icon (libs/connectionicon.cpp), for the common cases. */
        fun icon(active: List<Map<String, Any?>>, wifi: List<Map<String, Any?>>, primary: String?, activating: String?, connectivity: Int, wifiOn: Boolean, wifiHardware: Boolean): String {
            val main = active.firstOrNull { it["path"] == activating } ?: active.firstOrNull { it["path"] == primary }
                ?: active.firstOrNull { it["vpn"] != true && it["state"] == "activated" }
            val vpn = active.any { it["vpn"] == true && it["state"] == "activated" || it["type"] == "wireguard" }
            val suffix = when {
                vpn -> "-locked"
                connectivity == 2 || connectivity == 3 -> "-limited"
                else -> ""
            }
            return when (main?.get("type")) {
                "802-11-wireless" -> {
                    val strength = wifi.firstOrNull { it["connected"] == true || it["activating"] == true }?.get("signal") as? Int ?: 0
                    val bucket = when {
                        strength == 0 -> 0; strength < 20 -> 20; strength < 40 -> 40; strength < 60 -> 60; strength < 80 -> 80; else -> 100
                    }
                    "network-wireless-$bucket$suffix"
                }
                "802-3-ethernet" -> "network-wired-activated$suffix"
                null -> when {
                    wifiHardware && wifiOn -> "network-wireless-disconnected"
                    else -> "network-unavailable"
                }
                else -> "network-wired-activated$suffix"
            }
        }
    }
}
