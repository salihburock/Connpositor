package dev.connpositor.host

import dev.connpositor.protocol.DISCOVERY_SERVICE
import dev.connpositor.protocol.PROTOCOL_VERSION
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.types.UInt16
import org.freedesktop.dbus.types.UInt32

@DBusInterfaceName("org.freedesktop.Avahi.Server")
interface AvahiServer : DBusInterface {
    fun EntryGroupNew(): DBusPath
}

@DBusInterfaceName("org.freedesktop.Avahi.EntryGroup")
interface AvahiEntryGroup : DBusInterface {
    fun AddService(
        iface: Int, protocol: Int, flags: UInt32, name: String, type: String, domain: String, host: String,
        port: UInt16, txt: List<ByteArray>,
    )

    fun Commit()
    fun Free()
}

/**
 * Announces this computer as `_connpositor._tcp` through Avahi (as Sunshine does), so devices on
 * the same network list it without typing an address. Without avahi-daemon the host still works;
 * devices then add it by address.
 */
class Discovery(private val name: String, private val port: Int, private val fingerprint: String) : AutoCloseable {
    private val log = Log("discovery")
    private var conn: DBusConnection? = null
    private var group: AvahiEntryGroup? = null

    fun start() {
        try {
            val c = DBusConnectionBuilder.forSystemBus().withShared(false).build()
            conn = c
            val server = c.getRemoteObject("org.freedesktop.Avahi", "/", AvahiServer::class.java)
            val path = server.EntryGroupNew()
            val g = c.getRemoteObject("org.freedesktop.Avahi", path.path, AvahiEntryGroup::class.java)
            val txt = listOf("fp=${fingerprint.take(16)}", "v=$PROTOCOL_VERSION").map { it.toByteArray() }
            var published: String? = null
            for (candidate in listOf(name, "$name (Connpositor)", "$name (${fingerprint.take(4)})")) {
                try {
                    // IPv4 only: the host listens on IPv4, and an IPv6-only answer would leave the
                    // device with an address it cannot connect to.
                    g.AddService(-1, AVAHI_PROTO_INET, UInt32(0), candidate, DISCOVERY_SERVICE, "", "", UInt16(port), txt)
                    published = candidate
                    break
                } catch (e: Exception) {
                    if ("Collision" !in e.toString()) throw e
                }
            }
            if (published == null) {
                log.warn("could not announce on the network: the name '$name' is taken")
                return
            }
            g.Commit()
            group = g
            log.info("announced on the local network as '$published' ($DISCOVERY_SERVICE)")
        } catch (e: Exception) {
            log.info("not announced on the local network (avahi-daemon not running?): devices add this computer by address. ${e.message ?: e}")
            close()
        }
    }

    override fun close() {
        runCatching { group?.Free() }
        group = null
        runCatching { conn?.close() }
        conn = null
    }

    companion object {
        private const val AVAHI_PROTO_INET = 0
    }
}
