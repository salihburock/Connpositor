package dev.connpositor.host

import dev.connpositor.protocol.TrustedDevices
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.Tuple
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** What the tray icon and its menu show. */
data class TrayState(
    val hostName: String,
    /** Where devices connect to, "address:port". */
    val address: String,
    val connected: List<Device>,
    val paired: List<TrustedDevices.Device>,
    val viewOnly: Boolean,
    val pairing: Boolean,
    /** Null: not installed as a systemd user service, so the menu cannot offer it. */
    val startAtLogin: Boolean?,
) {
    data class Device(val fingerprint: String, val name: String)

    /** "POCO X3 connected", "2 devices connected", … */
    val summary: String
        get() = when (connected.size) {
            0 -> "No device connected"
            1 -> "${connected[0].name} connected"
            else -> "${connected.size} devices connected"
        }
}

/** What the menu does. */
interface TrayHost {
    fun state(): TrayState
    fun disconnect(fingerprint: String)
    fun forget(fingerprint: String)
    fun setViewOnly(on: Boolean)
    fun setPairing(on: Boolean)
    fun setStartAtLogin(on: Boolean)
    fun quit()
}

/** One menu entry. [key] identifies it across updates; an entry without [action] is only text. */
class TrayItem(
    val key: String,
    val label: String = "",
    val icon: String = "",
    val checked: Boolean? = null,
    val children: List<TrayItem> = emptyList(),
    val action: (() -> Unit)? = null,
) {
    val separator get() = label.isEmpty()
    val enabled get() = action != null || children.isNotEmpty()
}

fun trayMenu(s: TrayState, host: TrayHost): List<TrayItem> = buildList {
    add(TrayItem("host", "${s.hostName} · ${s.address}"))
    add(TrayItem("summary", s.summary))
    for (d in s.connected) {
        add(TrayItem("disconnect:${d.fingerprint}", "Disconnect ${d.name}", "network-disconnect") { host.disconnect(d.fingerprint) })
    }
    add(TrayItem("separator:settings"))
    add(TrayItem("view-only", "View only (ignore input from devices)", checked = s.viewOnly) { host.setViewOnly(!s.viewOnly) })
    add(TrayItem("pairing", "Let new devices pair", checked = s.pairing) { host.setPairing(!s.pairing) })
    add(
        TrayItem(
            "paired", "Paired devices", "smartphone",
            children = s.paired.map { d ->
                // A level deeper, so a device is not unpaired by a stray click.
                val forget = TrayItem("forget:${d.fingerprint}", "Unpair this device", "edit-delete") { host.forget(d.fingerprint) }
                TrayItem("paired:${d.fingerprint}", d.name.ifBlank { "Unnamed device" }, children = listOf(forget))
            }.ifEmpty { listOf(TrayItem("paired-none", "None yet: pair from the app")) },
        ),
    )
    add(TrayItem("separator:program"))
    if (s.startAtLogin != null) {
        add(TrayItem("start-at-login", "Start at login", checked = s.startAtLogin) { host.setStartAtLogin(!s.startAtLogin) })
    }
    add(TrayItem("quit", "Quit Connpositor", "application-exit") { host.quit() })
}

// ---------------------------------------------------------------- D-Bus: StatusNotifierItem

@DBusInterfaceName("org.kde.StatusNotifierWatcher")
interface StatusNotifierWatcherIface : DBusInterface {
    fun RegisterStatusNotifierItem(service: String)
}

@DBusInterfaceName("org.kde.StatusNotifierItem")
interface StatusNotifierItemIface : DBusInterface {
    fun ContextMenu(x: Int, y: Int)
    fun Activate(x: Int, y: Int)
    fun SecondaryActivate(x: Int, y: Int)
    fun Scroll(delta: Int, orientation: String)

    class NewIcon(path: String) : DBusSignal(path)
    class NewToolTip(path: String) : DBusSignal(path)
}

class TrayPixmap(@field:Position(0) val width: Int, @field:Position(1) val height: Int, @field:Position(2) val argb: ByteArray) : Struct()

class TrayToolTip(
    @field:Position(0) val icon: String,
    @field:Position(1) val pixmaps: List<TrayPixmap>,
    @field:Position(2) val title: String,
    @field:Position(3) val text: String,
) : Struct()

// ---------------------------------------------------------------- D-Bus: the menu (com.canonical.dbusmenu)

class MenuNode(
    @field:Position(0) val id: Int,
    @field:Position(1) val properties: Map<String, Variant<*>>,
    @field:Position(2) val children: List<Variant<*>>,
) : Struct()

class MenuItemProperties(@field:Position(0) val id: Int, @field:Position(1) val properties: Map<String, Variant<*>>) : Struct()

class MenuEvent(
    @field:Position(0) val id: Int,
    @field:Position(1) val event: String,
    @field:Position(2) val data: Variant<*>,
    @field:Position(3) val timestamp: UInt32,
) : Struct()

/** Two return values. */
class Two<A, B>(@field:Position(0) val first: A, @field:Position(1) val second: B) : Tuple()

@DBusInterfaceName("com.canonical.dbusmenu")
interface DBusMenuIface : DBusInterface {
    fun GetLayout(parentId: Int, recursionDepth: Int, propertyNames: List<String>): Two<UInt32, MenuNode>
    fun GetGroupProperties(ids: List<Int>, propertyNames: List<String>): List<MenuItemProperties>
    fun GetProperty(id: Int, name: String): Variant<*>
    fun Event(id: Int, eventId: String, data: Variant<*>, timestamp: UInt32)
    fun EventGroup(events: List<MenuEvent>): List<Int>
    fun AboutToShow(id: Int): Boolean
    fun AboutToShowGroup(ids: List<Int>): Two<List<Int>, List<Int>>

    class LayoutUpdated(path: String, val revision: UInt32, val parent: Int) : DBusSignal(path, revision, parent)
}

/**
 * The Connpositor icon in the system tray: a StatusNotifierItem whose menu Plasma draws itself
 * (com.canonical.dbusmenu), so it looks like every other tray menu. It has its own D-Bus connection:
 * without a tray, or when anything here fails, the host works as before.
 */
class Tray(private val host: TrayHost, private val connect: () -> DBusConnection = ::sessionBus) : AutoCloseable {
    private val log = Log("tray")
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "tray").apply { isDaemon = true } }
    @Volatile private var conn: DBusConnection? = null

    /** This tray icon's D-Bus name (devices are not shown it: see SystemTray.ownService). */
    val busName: String? get() = runCatching { conn?.uniqueName }.getOrNull()

    /** Entry ids by [TrayItem.key], never reused: a click on an outdated menu cannot hit another entry. */
    private val ids = HashMap<String, Int>()
    private var items: Map<Int, TrayItem> = emptyMap()
    private var root = TrayItem("root", "root")
    private var state: TrayState? = null
    private var revision = 0L

    fun start() = later {
        try {
            rebuild()
            val c = connect()
            conn = c
            c.exportObject(ITEM_PATH, Item())
            c.exportObject(MENU_PATH, Menu())
            // Plasma may start after us, or restart: register with every new watcher.
            c.addSigHandler(DBus.NameOwnerChanged::class.java) { s ->
                if (s.name == WATCHER && s.newOwner.isNotEmpty()) later { register(c) }
            }
            register(c)
        } catch (e: Exception) {
            log.warn("no tray icon: ${e.message ?: e}")
        }
    }

    private fun register(c: DBusConnection) {
        try {
            c.getRemoteObject(WATCHER, "/StatusNotifierWatcher", StatusNotifierWatcherIface::class.java)
                .RegisterStatusNotifierItem(c.uniqueName)
            log.info("icon in the system tray")
        } catch (e: Exception) {
            log.info("no system tray yet (${e.message ?: e})")
        }
    }

    /** Something the menu shows may have changed. */
    fun refresh() = later { if (conn != null && rebuild()) announce() }

    private fun later(task: () -> Unit) {
        try {
            worker.execute { runCatching(task).onFailure { log.warn("$it") } }
        } catch (_: RejectedExecutionException) {
            // closing
        }
    }

    private fun announce() {
        val c = conn ?: return
        c.sendMessage(DBusMenuIface.LayoutUpdated(MENU_PATH, synchronized(this) { UInt32(revision) }, 0))
        c.sendMessage(StatusNotifierItemIface.NewIcon(ITEM_PATH))
        c.sendMessage(StatusNotifierItemIface.NewToolTip(ITEM_PATH))
    }

    /** Builds the menu for the current state; true if it changed. */
    private fun rebuild(): Boolean {
        val now = host.state()
        synchronized(this) {
            if (now == state) return false
            state = now
            root = TrayItem("root", "root", children = trayMenu(now, host))
            val all = LinkedHashMap<Int, TrayItem>()
            all[0] = root
            fun add(item: TrayItem) {
                all[idOf(item)] = item
                item.children.forEach(::add)
            }
            root.children.forEach(::add)
            items = all
            revision++
            return true
        }
    }

    private fun idOf(item: TrayItem): Int = if (item.key == "root") 0 else ids.getOrPut(item.key) { ids.size + 1 }

    override fun close() {
        worker.shutdownNow()
        runCatching { conn?.close() }
        conn = null
    }

    private inner class Item : StatusNotifierItemIface, Properties {
        override fun getObjectPath() = ITEM_PATH

        // Plasma opens the menu itself (ItemIsMenu); other trays may call these, with nothing to do.
        override fun ContextMenu(x: Int, y: Int) {}
        override fun Activate(x: Int, y: Int) {}
        override fun SecondaryActivate(x: Int, y: Int) {}
        override fun Scroll(delta: Int, orientation: String) {}

        private fun properties(): Map<String, Variant<*>> {
            val s = synchronized(this@Tray) { state } ?: host.state()
            val icon = if (s.connected.isEmpty()) "connpositor-tray" else "connpositor-tray-connected"
            val text = s.summary + (if (s.viewOnly) ", view only" else "") + "\n" + s.address
            return mapOf(
                "Category" to Variant("ApplicationStatus"),
                "Id" to Variant("connpositor"),
                "Title" to Variant("Connpositor"),
                "Status" to Variant("Active"),
                "WindowId" to Variant(0),
                "IconName" to Variant(icon),
                "ToolTip" to Variant(TrayToolTip("", emptyList(), "Connpositor", text), "(sa(iiay)ss)"),
                "ItemIsMenu" to Variant(true),
                "Menu" to Variant(DBusPath(MENU_PATH)),
            )
        }

        @Suppress("UNCHECKED_CAST")
        override fun <A : Any?> Get(iface: String, name: String): A =
            (properties()[name] ?: throw org.freedesktop.dbus.errors.UnknownProperty("no property $name")) as A

        override fun <A : Any?> Set(iface: String, name: String, value: A) =
            throw org.freedesktop.dbus.errors.PropertyReadOnly("$name is read-only")

        override fun GetAll(iface: String): Map<String, Variant<*>> =
            if (iface == "org.kde.StatusNotifierItem") properties() else emptyMap()
    }

    private inner class Menu : DBusMenuIface, Properties {
        override fun getObjectPath() = MENU_PATH

        private fun properties(item: TrayItem, names: List<String> = emptyList()): Map<String, Variant<*>> = buildMap<String, Variant<*>> {
            if (item.separator) put("type", Variant("separator"))
            else put("label", Variant(item.label.replace("_", "__"))) // a single _ marks an access key
            if (!item.enabled && !item.separator) put("enabled", Variant(false))
            if (item.icon.isNotEmpty()) put("icon-name", Variant(item.icon))
            if (item.checked != null) {
                put("toggle-type", Variant("checkmark"))
                put("toggle-state", Variant(if (item.checked) 1 else 0))
            }
            if (item.children.isNotEmpty()) put("children-display", Variant("submenu"))
        }.filterKeys { names.isEmpty() || it in names }

        private fun node(item: TrayItem, depth: Int, names: List<String>): MenuNode = MenuNode(
            idOf(item),
            properties(item, names),
            if (depth == 0) emptyList() else item.children.map { Variant(node(it, depth - 1, names), "(ia{sv}av)") },
        )

        override fun GetLayout(parentId: Int, recursionDepth: Int, propertyNames: List<String>): Two<UInt32, MenuNode> =
            synchronized(this@Tray) {
                val item = items[parentId] ?: throw IllegalArgumentException("no menu entry $parentId")
                Two(UInt32(revision), node(item, recursionDepth, propertyNames))
            }

        override fun GetGroupProperties(ids: List<Int>, propertyNames: List<String>): List<MenuItemProperties> =
            synchronized(this@Tray) {
                ids.ifEmpty { items.keys.toList() }.mapNotNull { id -> items[id]?.let { MenuItemProperties(id, properties(it, propertyNames)) } }
            }

        override fun GetProperty(id: Int, name: String): Variant<*> =
            synchronized(this@Tray) { items[id]?.let { properties(it)[name] } }
                ?: throw IllegalArgumentException("no property $name on menu entry $id")

        override fun Event(id: Int, eventId: String, data: Variant<*>, timestamp: UInt32) {
            if (eventId != "clicked") return
            val action = synchronized(this@Tray) { items[id] }?.action ?: return
            later {
                action()
                if (rebuild()) announce()
            }
        }

        override fun EventGroup(events: List<MenuEvent>): List<Int> {
            val unknown = synchronized(this@Tray) { events.map { it.id }.filter { it !in items } }
            events.forEach { Event(it.id, it.event, it.data, it.timestamp) }
            return unknown
        }

        /** The menu is about to open: pick up what changes without telling us (address, files). */
        override fun AboutToShow(id: Int): Boolean = rebuild()

        override fun AboutToShowGroup(ids: List<Int>): Two<List<Int>, List<Int>> =
            Two(if (rebuild()) ids else emptyList(), emptyList())

        private fun menuProperties(): Map<String, Variant<*>> = mapOf(
            "Version" to Variant(UInt32(3)),
            "TextDirection" to Variant("ltr"),
            "Status" to Variant("normal"),
            "IconThemePath" to Variant(emptyList<String>(), "as"),
        )

        @Suppress("UNCHECKED_CAST")
        override fun <A : Any?> Get(iface: String, name: String): A =
            (menuProperties()[name] ?: throw org.freedesktop.dbus.errors.UnknownProperty("no property $name")) as A

        override fun <A : Any?> Set(iface: String, name: String, value: A) =
            throw org.freedesktop.dbus.errors.PropertyReadOnly("$name is read-only")

        override fun GetAll(iface: String): Map<String, Variant<*>> =
            if (iface == "com.canonical.dbusmenu") menuProperties() else emptyMap()
    }

    companion object {
        const val WATCHER = "org.kde.StatusNotifierWatcher"
        const val ITEM_PATH = "/StatusNotifierItem"
        const val MENU_PATH = "/MenuBar"

        private fun sessionBus(): DBusConnection = DBusConnectionBuilder.forSessionBus().withShared(false).build()
    }
}

/** The tray menu of the running host. */
class HubTray(private val hub: Hub, private val onQuit: () -> Unit) : TrayHost {
    override fun state(): TrayState {
        val config = hub.config
        val address = if (config.bind == "0.0.0.0") localAddress() else config.bind
        return TrayState(
            hostName = hub.hostName(),
            address = if (address != null) "$address:${config.port}" else "no network",
            connected = hub.clients.map { TrayState.Device(it.fingerprint, it.hello.deviceName.ifBlank { it.address }) }
                .distinctBy { it.fingerprint }.sortedBy { it.name },
            paired = hub.trusted.all(),
            viewOnly = config.viewOnly,
            pairing = config.pairing,
            startAtLogin = LoginService.enabled(),
        )
    }

    override fun disconnect(fingerprint: String) = hub.disconnect(fingerprint)
    override fun forget(fingerprint: String) = hub.forget(fingerprint)
    override fun setViewOnly(on: Boolean) = hub.setViewOnly(on)
    override fun setPairing(on: Boolean) = hub.setPairing(on)
    override fun setStartAtLogin(on: Boolean) = LoginService.enable(on)
    override fun quit() = onQuit()

    /** This computer's address on the network it reaches others through (nothing is sent). */
    private fun localAddress(): String? = runCatching {
        DatagramSocket().use { s ->
            s.connect(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1)), 9) // a documentation address
            s.localAddress.takeUnless { it.isAnyLocalAddress }?.hostAddress
        }
    }.getOrNull()
}

/** The host as a systemd user service (config/connpositor-host.service) that starts with the desktop. */
object LoginService {
    private const val UNIT = "connpositor-host.service"
    private val log = Log("tray")
    private val userUnits: Path get() = Config.dir.resolveSibling("systemd/user")

    /** Null if the service is not installed. */
    fun enabled(): Boolean? {
        val installed = listOf(userUnits, Path.of("/etc/systemd/user"), Path.of("/usr/lib/systemd/user")).any { Files.exists(it.resolve(UNIT)) }
        if (!installed) return null
        return Files.exists(userUnits.resolve("graphical-session.target.wants").resolve(UNIT), LinkOption.NOFOLLOW_LINKS)
    }

    fun enable(on: Boolean) {
        val p = ProcessBuilder("systemctl", "--user", if (on) "enable" else "disable", UNIT).redirectErrorStream(true).start()
        val output = p.inputStream.readBytes().toString(Charsets.UTF_8).trim()
        if (p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0) log.info("start at login is now ${if (on) "on" else "off"}")
        else log.warn("cannot ${if (on) "enable" else "disable"} $UNIT: ${output.takeLast(300)}")
    }
}
