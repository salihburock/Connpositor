package dev.connpositor.host

import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@DBusInterfaceName("org.kde.KWin.NightLight")
interface NightLightIface : DBusInterface {
    fun inhibit(): UInt32
    fun uninhibit(cookie: UInt32)
}

/**
 * Night light (KWin) for the tablet: whether it is on, running now, suspended, and the colour
 * temperature. KWin has no method to switch it on or off: like Plasma's settings, the host writes
 * kwinrc [NightColor] Active and tells KWin (kwriteconfig6 --notify). Suspending holds this host's
 * own inhibition, which ends with its D-Bus connection.
 *
 * Topic "nightlight": { available, enabled, running, inhibited, currentTemperature, targetTemperature }.
 */
class NightLightTopic(
    private val connect: () -> DBusConnection = { DBusConnectionBuilder.forSessionBus().withShared(false).build() },
    private val run: (List<String>) -> String? = AudioTopic::runCommand,
    private val pollMs: Long = 5000,
) : ShellService.Topic {
    override val name = "nightlight"
    private var bus: DBusConnection? = null
    private var cookie: UInt32? = null
    private lateinit var publish: (Map<String, Any?>) -> Unit
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "nightlight").apply { isDaemon = true } }

    override fun start(publish: (Map<String, Any?>) -> Unit) {
        this.publish = publish
        timer.scheduleWithFixedDelay({ refresh() }, 0, pollMs, TimeUnit.MILLISECONDS)
    }

    override fun stop() {
        timer.shutdownNow()
        runCatching { bus?.close() }
    }

    private fun conn() = bus ?: connect().also { c ->
        bus = c
        runCatching { c.addSigHandler(Properties.PropertiesChanged::class.java) { s -> if (s.interfaceName == IFACE) timer.execute { refresh() } } }
    }

    private fun refresh() {
        runCatching {
            val p = conn().getRemoteObject(SERVICE, PATH, Properties::class.java).GetAll(IFACE).mapValues { (it.value as? Variant<*>)?.value ?: it.value }
            if (p["available"] != true) return publish(mapOf("available" to false))
            publish(
                mapOf(
                    "available" to true, "enabled" to (p["enabled"] == true), "running" to (p["running"] == true),
                    "inhibited" to (p["inhibited"] == true || cookie != null),
                    "currentTemperature" to (p["currentTemperature"] as? Number)?.toInt(),
                    "targetTemperature" to (p["targetTemperature"] as? Number)?.toInt(),
                ),
            )
        }.onFailure { runCatching { bus?.close() }; bus = null }
    }

    override fun action(action: String, args: Map<String, Any?>) {
        val on = args["on"] == true
        when (action) {
            "enable" -> run(listOf("kwriteconfig6", "--file", "kwinrc", "--group", "NightColor", "--key", "Active", "--notify", on.toString()))
            "suspend" -> synchronized(this) {
                val n = conn().getRemoteObject(SERVICE, PATH, NightLightIface::class.java)
                if (on && cookie == null) cookie = n.inhibit()
                if (!on) cookie?.let { n.uninhibit(it); cookie = null }
            }
            else -> return
        }
        timer.schedule({ refresh() }, 300, TimeUnit.MILLISECONDS)
    }

    private companion object {
        const val SERVICE = "org.kde.KWin"
        const val PATH = "/org/kde/KWin/NightLight"
        const val IFACE = "org.kde.KWin.NightLight"
    }
}
