package dev.connpositor.host

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.ObjectManager
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.Variant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

@DBusInterfaceName("org.bluez.Device1")
interface BluezDevice : DBusInterface {
    fun Connect()
    fun Disconnect()
}

/**
 * The Bluetooth widget (bluedevil) for the tablet: whether Bluetooth is on, and the paired or
 * connected devices with their battery, from BlueZ on the system bus. Turning Bluetooth off or
 * disconnecting an input device (keyboard, mouse) needs "confirmed": true — the person may be
 * typing on it.
 *
 * Topic "bluetooth": { available, powered, devices: [{ path, name, icon, connected, paired,
 * battery, input }] }.
 */
class BluetoothTopic(
    private val system: () -> DBusConnection = { DBusConnectionBuilder.forSystemBus().withShared(false).build() },
    private val run: (List<String>) -> String? = AudioTopic::runCommand,
    private val pollMs: Long = 5000,
) : ShellService.Topic {
    override val name = "bluetooth"
    private val log = Log("bluetooth")
    private var bus: DBusConnection? = null
    private lateinit var publish: (Map<String, Any?>) -> Unit
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "bluetooth").apply { isDaemon = true } }
    private var pending: ScheduledFuture<*>? = null
    @Volatile private var adapters: List<String> = emptyList()
    @Volatile private var inputDevices: Set<String> = emptySet()
    @Volatile private var known: Set<String> = emptySet()

    override fun start(publish: (Map<String, Any?>) -> Unit) {
        this.publish = publish
        timer.scheduleWithFixedDelay({ refresh() }, 0, pollMs, TimeUnit.MILLISECONDS)
    }

    override fun stop() {
        timer.shutdownNow()
        runCatching { bus?.close() }
    }

    private fun conn() = bus ?: system().also { c ->
        bus = c
        runCatching { c.addSigHandler(Properties.PropertiesChanged::class.java, BLUEZ) { wake() } }
    }

    @Synchronized
    private fun wake() {
        pending?.cancel(false)
        pending = timer.schedule({ refresh() }, 200, TimeUnit.MILLISECONDS)
    }

    private fun refresh() {
        runCatching { publish(read()) }.onFailure {
            log.debug("read: $it")
            runCatching { bus?.close() }
            bus = null
            publish(mapOf("available" to false))
        }
    }

    fun read(): Map<String, Any?> {
        val objects = conn().getRemoteObject(BLUEZ, "/", ObjectManager::class.java).GetManagedObjects()
        fun props(m: Map<String, Map<String, Variant<*>>>, iface: String) = m[iface]?.mapValues { unwrap(it.value) }
        val adapterPaths = objects.filter { it.value.containsKey("org.bluez.Adapter1") }.keys.map { it.path }.sorted()
        adapters = adapterPaths
        val powered = adapterPaths.any { p -> props(objects[DBusPath(p)]!!, "org.bluez.Adapter1")?.get("Powered") == true }
        val devices = objects.mapNotNull { (path, ifaces) ->
            val d = props(ifaces, "org.bluez.Device1") ?: return@mapNotNull null
            val connected = d["Connected"] == true
            val paired = d["Paired"] == true || d["Bonded"] == true
            if (!connected && !paired) return@mapNotNull null
            val icon = d["Icon"] as? String ?: "bluetooth"
            val uuids = (d["UUIDs"] as? List<*>).orEmpty().map { it.toString().lowercase() }
            mapOf(
                "path" to path.path,
                "name" to (d["Alias"] as? String ?: d["Name"] as? String ?: "Bluetooth device"),
                "icon" to icon,
                "connected" to connected,
                "paired" to paired,
                "battery" to (props(ifaces, "org.bluez.Battery1")?.get("Percentage") as? Number)?.toInt(),
                "input" to (icon.startsWith("input-") || uuids.any { it.startsWith("00001124-") }),
            )
        }.sortedWith(compareBy({ it["connected"] != true }, { it["name"].toString().lowercase() }))
        inputDevices = devices.filter { it["input"] == true && it["connected"] == true }.map { it["path"].toString() }.toSet()
        known = devices.map { it["path"].toString() }.toSet()
        return mapOf("available" to adapterPaths.isNotEmpty(), "powered" to powered, "devices" to devices)
    }

    override fun action(action: String, args: Map<String, Any?>) {
        val confirmed = args["confirmed"] == true
        val path = args["path"] as? String
        when (action) {
            "setEnabled" -> {
                val on = args["on"] == true
                if (!on && inputDevices.isNotEmpty() && !confirmed) return log.warn("Bluetooth not turned off: an input device is connected and it was not confirmed")
                if (on) run(listOf("rfkill", "unblock", "bluetooth"))
                for (a in adapters) conn().getRemoteObject(BLUEZ, a, Properties::class.java).Set("org.bluez.Adapter1", "Powered", on)
            }
            "connect" -> if (path != null && path in known) conn().getRemoteObject(BLUEZ, path, BluezDevice::class.java).Connect()
            "disconnect" -> if (path != null && path in known) {
                if (path in inputDevices && !confirmed) return log.warn("input device not disconnected: not confirmed")
                conn().getRemoteObject(BLUEZ, path, BluezDevice::class.java).Disconnect()
            }
            else -> return
        }
        wake()
    }

    private companion object {
        const val BLUEZ = "org.bluez"

        fun unwrap(v: Any?): Any? = if (v is Variant<*>) unwrap(v.value) else v
    }
}
