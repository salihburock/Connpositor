package dev.connpositor.host

import dev.connpositor.protocol.TrustedDevices
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The tray menu, and its D-Bus side on a private bus (never the desktop's own). */
class TrayTest {
    private val phone = TrayState.Device("aa11", "My_Phone")
    private val idle = TrayState(
        hostName = "laptop", address = "192.0.2.5:47700", connected = emptyList(),
        paired = listOf(TrustedDevices.Device("aa11", "My_Phone", 1), TrustedDevices.Device("bb22", "Tablet", 2)),
        viewOnly = false, pairing = true, startAtLogin = false,
    )

    private inner class FakeHost(@Volatile var now: TrayState = idle) : TrayHost {
        val calls = LinkedBlockingQueue<String>()
        override fun state() = now
        override fun disconnect(fingerprint: String) { calls += "disconnect $fingerprint" }
        override fun forget(fingerprint: String) { calls += "forget $fingerprint" }
        override fun setViewOnly(on: Boolean) { now = now.copy(viewOnly = on); calls += "view-only $on" }
        override fun setPairing(on: Boolean) { now = now.copy(pairing = on); calls += "pairing $on" }
        override fun setStartAtLogin(on: Boolean) { calls += "login $on" }
        override fun quit() { calls += "quit" }
        fun next(): String? = calls.poll(5, TimeUnit.SECONDS)
    }

    private fun List<TrayItem>.item(key: String) = first { it.key == key }

    // ------------------------------------------------------------ the menu

    @Test
    fun menuFollowsTheState() {
        val host = FakeHost()
        val menu = trayMenu(idle, host)
        assertEquals("No device connected", menu.item("summary").label)
        assertFalse(menu.item("summary").enabled)
        assertFalse(menu.any { it.key.startsWith("disconnect:") })
        assertEquals(listOf("My_Phone", "Tablet"), menu.item("paired").children.map { it.label })
        assertEquals(true, menu.item("pairing").checked)

        val busy = trayMenu(idle.copy(connected = listOf(phone), viewOnly = true, startAtLogin = null), host)
        assertEquals("My_Phone connected", busy.item("summary").label)
        assertEquals(true, busy.item("view-only").checked)
        assertFalse("no service installed: nothing to offer", busy.any { it.key == "start-at-login" })
        busy.item("disconnect:aa11").action!!()
        assertEquals("disconnect aa11", host.next())
        busy.item("view-only").action!!()
        assertEquals("view-only false", host.next())
        busy.item("paired").children[1].children.single().action!!()
        assertEquals("forget bb22", host.next())
    }

    @Test
    fun storingASettingKeepsTheRestOfTheFile() {
        val file = listOf("# mine", "port = 47701", "view-only=false", "view-only-note=x", "#pairing=false")
        assertEquals(
            listOf("# mine", "port = 47701", "view-only=true", "view-only-note=x", "#pairing=false"),
            Config.withSetting(file, "view-only", "true"),
        )
        assertEquals(file + "pairing=false", Config.withSetting(file, "pairing", "false"))
        assertEquals(listOf("a=1", "port=5"), Config.withSetting(listOf("port: 1", "a=1", "port 2"), "port", "5"))
    }

    // ------------------------------------------------------------ D-Bus

    private var daemon: Process? = null
    private val open = ArrayList<AutoCloseable>()

    private fun privateBus(): String {
        val p = runCatching { ProcessBuilder("dbus-daemon", "--session", "--nofork", "--print-address").start() }.getOrNull()
        assumeTrue("needs dbus-daemon", p != null)
        daemon = p
        return p!!.inputStream.bufferedReader().readLine()
    }

    private fun connection(address: String): DBusConnection =
        DBusConnectionBuilder.forAddress(address).withShared(false).build().also { open += AutoCloseable { it.close() } }

    @After
    fun cleanUp() {
        open.asReversed().forEach { runCatching { it.close() } }
        daemon?.destroy()
    }

    /** Plasma's side: remembers who registered. */
    class Watcher : StatusNotifierWatcherIface {
        val registered = LinkedBlockingQueue<String>()
        override fun getObjectPath() = "/StatusNotifierWatcher"
        override fun RegisterStatusNotifierItem(service: String) { registered += service }
        fun next(): String? = registered.poll(5, TimeUnit.SECONDS)
    }

    private class Entry(val id: Int, val properties: Map<*, *>) {
        operator fun get(name: String): Any? = (properties[name] as Variant<*>?)?.value
        val label get() = this["label"] as String?
    }

    /** All entries of a layout; inside a variant, dbus-java hands a struct over as an array. */
    private fun entries(id: Any?, properties: Any?, children: Any?): List<Entry> =
        listOf(Entry(id as Int, properties as Map<*, *>)) + (children as List<*>).flatMap {
            val (i, p, c) = (it as Variant<*>).value as Array<*>
            entries(i, p, c)
        }

    private fun entries(menu: DBusMenuIface): List<Entry> =
        menu.GetLayout(0, -1, emptyList()).second.let { entries(it.id, it.properties, it.children) }

    @Test
    fun traysOfOtherProgramsCanUseIt() {
        val address = privateBus()
        val host = FakeHost(idle.copy(connected = listOf(phone)))
        val tray = Tray(host) { DBusConnectionBuilder.forAddress(address).withShared(false).build() }.also { open += it }
        tray.start() // before any system tray exists

        val plasma = connection(address)
        val watcher = Watcher()
        plasma.exportObject(watcher.objectPath, watcher)
        plasma.requestBusName(Tray.WATCHER)
        val service = watcher.next() ?: throw AssertionError("not registered with a tray that started later")

        fun busctl(vararg args: String): String {
            val p = ProcessBuilder(listOf("busctl", "--address=$address", "--json=short", "--") + args).redirectErrorStream(true).start()
            return p.inputStream.readBytes().toString(Charsets.UTF_8).trim().also { p.waitFor() }
        }
        val menu = plasma.getRemoteObject(service, Tray.MENU_PATH, DBusMenuIface::class.java)
        val revision = menu.GetLayout(0, 0, emptyList()).first
        val all = entries(menu)
        assertEquals("one id per entry", all.size, all.map { it.id }.toSet().size)
        assertTrue("_ is escaped", all.any { it.label == "Disconnect My__Phone" })
        assertEquals(0, menu.GetLayout(0, 0, emptyList()).second.children.size)

        // Clicks do what the entry said, and the menu follows.
        val updated = LinkedBlockingQueue<UInt32>()
        plasma.addSigHandler(DBusMenuIface.LayoutUpdated::class.java) { updated += it.revision }
        fun click(id: Int) = menu.Event(id, "clicked", Variant(""), UInt32(0))
        val viewOnly = all.first { it.label?.startsWith("View only") == true }
        assertEquals(0, viewOnly["toggle-state"])
        click(viewOnly.id)
        assertEquals("view-only true", host.next())
        assertTrue(updated.poll(5, TimeUnit.SECONDS)!!.toLong() > revision.toLong())
        assertEquals(1, entries(menu).first { it.id == viewOnly.id }["toggle-state"])

        // The phone is gone: its old entry does nothing, even though the menu on screen still has it.
        val disconnect = all.first { it.label == "Disconnect My__Phone" }
        host.now = host.now.copy(connected = emptyList())
        tray.refresh()
        assertTrue(updated.poll(5, TimeUnit.SECONDS) != null)
        click(disconnect.id)
        val quit = entries(menu).first { it.label == "Quit Connpositor" }
        assertFalse(quit.id == disconnect.id)
        click(quit.id)
        assertEquals("quit", host.next())

        // A restarted Plasma gets the icon again.
        plasma.releaseBusName(Tray.WATCHER)
        plasma.requestBusName(Tray.WATCHER)
        assertEquals(service, watcher.next())

        // The exact types on the wire, read by another D-Bus implementation.
        assumeTrue("needs busctl", runCatching { ProcessBuilder("busctl", "--version").start().waitFor() == 0 }.getOrDefault(false))
        fun get(path: String, iface: String, name: String) = busctl("get-property", service, path, iface, name)
        val item = "org.kde.StatusNotifierItem"
        assertEquals("""{"type":"o","data":"${Tray.MENU_PATH}"}""", get(Tray.ITEM_PATH, item, "Menu"))
        assertEquals("""{"type":"b","data":true}""", get(Tray.ITEM_PATH, item, "ItemIsMenu"))
        assertEquals("""{"type":"s","data":"connpositor-tray"}""", get(Tray.ITEM_PATH, item, "IconName"))
        val tip = get(Tray.ITEM_PATH, item, "ToolTip")
        assertTrue(tip, tip.startsWith("""{"type":"(sa(iiay)ss)","data":["",[],"Connpositor","No device connected, view only\n192.0.2.5:47700"]"""))
        assertTrue(get(Tray.MENU_PATH, "com.canonical.dbusmenu", "Version").startsWith("""{"type":"u","data":3"""))
        val raw = busctl("call", service, Tray.MENU_PATH, "com.canonical.dbusmenu", "GetLayout", "iias", "0", "-1", "0")
        assertTrue(raw, raw.startsWith("""{"type":"u(ia{sv}av)","data":["""))
        val group = busctl("call", service, Tray.MENU_PATH, "com.canonical.dbusmenu", "GetGroupProperties", "aias", "1", "${quit.id}", "0")
        assertTrue(group, group.startsWith("""{"type":"a(ia{sv})",""") && "Quit Connpositor" in group)
        val shown = busctl("call", service, Tray.MENU_PATH, "com.canonical.dbusmenu", "AboutToShow", "i", "0")
        assertEquals("""{"type":"b","data":[false]}""", shown)
        val events = busctl("call", service, Tray.MENU_PATH, "com.canonical.dbusmenu", "EventGroup", "a(isvu)", "1", "9999", "clicked", "s", "", "0")
        assertEquals("""{"type":"ai","data":[[9999]]}""", events)
    }
}
