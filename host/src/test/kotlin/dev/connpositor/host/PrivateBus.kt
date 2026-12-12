package dev.connpositor.host

import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.junit.Assume.assumeTrue

/**
 * A D-Bus daemon of the test's own (never the user's session or system bus), with connections to
 * it; services faked on it stand in for Plasma, PipeWire, NetworkManager… [close] stops everything.
 */
class PrivateBus : AutoCloseable {
    private val daemon: Process
    val address: String
    private val open = ArrayList<AutoCloseable>()

    init {
        val p = runCatching { ProcessBuilder("dbus-daemon", "--session", "--nofork", "--print-address").start() }.getOrNull()
        assumeTrue("needs dbus-daemon", p != null)
        daemon = p!!
        address = daemon.inputStream.bufferedReader().readLine()
    }

    fun connect(): DBusConnection = DBusConnectionBuilder.forAddress(address).withShared(false).build().also { open += AutoCloseable { it.close() } }

    override fun close() {
        open.asReversed().forEach { runCatching { it.close() } }
        daemon.destroy()
    }
}
