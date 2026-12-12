package dev.connpositor.host

import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import javax.imageio.ImageIO

/** What Plasma calls on a registered watcher (plasma-workspace libnotificationmanager/server_p.cpp). */
@DBusInterfaceName("org.kde.NotificationWatcher")
interface NotificationWatcherIface : DBusInterface {
    fun Notify(id: UInt32, appName: String, replacesId: UInt32, appIcon: String, summary: String, body: String, actions: List<String>, hints: Map<String, Variant<*>>, timeout: Int)
    fun CloseNotification(id: UInt32)
}

@DBusInterfaceName("org.kde.NotificationManager")
interface NotificationManagerIface : DBusInterface {
    fun RegisterWatcher()
    fun UnRegisterWatcher()
    fun InvokeAction(id: UInt32, actionKey: String)
}

@DBusInterfaceName("org.freedesktop.Notifications")
interface FreedesktopNotificationsIface : DBusInterface {
    fun CloseNotification(id: UInt32)

    class NotificationClosed(path: String, val id: UInt32, val reason: UInt32) : DBusSignal(path, id, reason)
}

/**
 * Notifications for the tablet: the host registers with Plasma's notification server as a watcher
 * (as KDE Connect does) and keeps its own history from then on (Plasma's is not readable from
 * outside). Each notification as the tablet draws it: application, summary, body as plain text,
 * picture, actions; and Do Not Disturb.
 *
 * Tapping one on the tablet runs its action in Plasma and raises the application's window (Plasma
 * gives watchers' actions no activation token). Dismissing it on the tablet only removes it from
 * this history; "close" removes it from Plasma's too. Bodies are never logged.
 *
 * Topic "notifications": { dnd, items: [{ id, app, icon, summary, body, image, actions: [{ key,
 * label }], hasDefault, urgency, time, closed }] } (newest first).
 */
class NotificationsTopic(
    private val connect: () -> DBusConnection = { DBusConnectionBuilder.forSessionBus().withShared(false).build() },
    private val imageDir: Path = MediaTopic.defaultArtDir().resolveSibling("connpositor-notifications"),
    /** Raises the window of the application with this desktop entry (or name). */
    private val raiseApp: (desktopEntry: String, appName: String) -> Unit = { _, _ -> },
    private val shortcut: (component: String, name: String) -> Unit = { _, _ -> },
    private val iconFor: (desktopEntry: String) -> String? = { Applications.get(it)?.icon?.takeIf { i -> i.isNotBlank() } },
) : ShellService.Topic {
    override val name = "notifications"
    private val log = Log("notifications")
    private var bus: DBusConnection? = null
    private lateinit var publish: (Map<String, Any?>) -> Unit
    private val items = ArrayList<Map<String, Any?>>()
    @Volatile private var dnd = false

    override fun start(publish: (Map<String, Any?>) -> Unit) {
        this.publish = publish
        runCatching { register() }.onFailure { log.warn("cannot watch notifications: $it") }
        send()
    }

    override fun stop() {
        runCatching { bus?.getRemoteObject(SERVER, PATH, NotificationManagerIface::class.java)?.UnRegisterWatcher() }
        runCatching { bus?.close() }
    }

    private fun register() {
        val c = connect()
        bus = c
        c.exportObject("/NotificationWatcher", Watcher())
        c.addSigHandler(FreedesktopNotificationsIface.NotificationClosed::class.java) { s -> closed(s.id.toLong(), s.reason.toInt()) }
        c.addSigHandler(Properties.PropertiesChanged::class.java) { s ->
            if (s.interfaceName == SERVER) s.propertiesChanged["Inhibited"]?.let { dnd = it.value == true; send() }
        }
        // A new notification server (plasmashell restarted) does not know this watcher: register again.
        c.addSigHandler(DBus.NameOwnerChanged::class.java) { s ->
            if (s.name == SERVER && s.newOwner.isNotEmpty()) runCatching { c.getRemoteObject(SERVER, PATH, NotificationManagerIface::class.java).RegisterWatcher() }
        }
        c.getRemoteObject(SERVER, PATH, NotificationManagerIface::class.java).RegisterWatcher()
        dnd = runCatching { unwrap(c.getRemoteObject(SERVER, PATH, Properties::class.java).Get<Any>(SERVER, "Inhibited")) == true }.getOrDefault(false)
    }

    private inner class Watcher : NotificationWatcherIface {
        override fun getObjectPath() = "/NotificationWatcher"

        override fun Notify(id: UInt32, appName: String, replacesId: UInt32, appIcon: String, summary: String, body: String, actions: List<String>, hints: Map<String, Variant<*>>, timeout: Int) {
            runCatching { added(id.toLong(), appName, replacesId.toLong(), appIcon, summary, body, actions, hints) }
                .onFailure { log.debug("notification $id: ${it.javaClass.simpleName}") }
        }

        override fun CloseNotification(id: UInt32) = closed(id.toLong(), 3)
    }

    @Synchronized
    private fun added(id: Long, appName: String, replaces: Long, appIcon: String, summary: String, body: String, actions: List<String>, hints: Map<String, Variant<*>>) {
        val h = hints.mapValues { unwrap(it.value) }
        val desktop = (h["desktop-entry"] as? String).orEmpty()
        val pairs = actions.chunked(2).filter { it.size == 2 }
        val entry = linkedMapOf(
            "id" to id,
            "app" to ((h["x-kde-display-appname"] as? String)?.takeIf { it.isNotBlank() } ?: appName),
            "icon" to (appIcon.takeIf { it.isNotBlank() } ?: desktop.takeIf { it.isNotBlank() }?.let { iconFor(it) ?: it } ?: "preferences-desktop-notification"),
            "desktopEntry" to desktop,
            "summary" to summary,
            "body" to plain(body),
            "image" to image(h),
            "actions" to pairs.filter { it[0] != "default" && it[0] != "inline-reply" }.map { mapOf("key" to it[0], "label" to it[1]) },
            "hasDefault" to pairs.any { it[0] == "default" },
            "urgency" to ((h["urgency"] as? Number)?.toInt() ?: 1),
            "time" to System.currentTimeMillis(),
            "closed" to false,
        )
        if (replaces > 0) items.removeAll { it["id"] == replaces }
        items.removeAll { it["id"] == id }
        // Transient notifications (volume changes and the like) are not kept.
        if (h["transient"] == true) return send(listOf(entry))
        items.add(0, entry)
        while (items.size > MAX) items.removeAt(items.size - 1)
        send()
    }

    @Synchronized
    private fun closed(id: Long, reason: Int) {
        val i = items.indexOfFirst { it["id"] == id }
        if (i < 0) return
        // Revoked by the application: gone, as in Plasma's history. Expired or dismissed: kept, marked.
        if (reason == 3) items.removeAt(i) else items[i] = items[i] + ("closed" to true)
        send()
    }

    @Synchronized
    private fun send(extra: List<Map<String, Any?>> = emptyList()) {
        if (::publish.isInitialized) publish(mapOf("dnd" to dnd, "items" to extra + items))
    }

    override fun readOnly(action: String) = action == "dismiss" || action == "clear"

    override fun action(action: String, args: Map<String, Any?>) {
        val id = (args["id"] as? Number)?.toLong()
        when (action) {
            "invoke" -> {
                val key = args["key"] as? String ?: "default"
                val n = synchronized(this) { items.firstOrNull { it["id"] == id } } ?: return
                bus?.getRemoteObject(SERVER, PATH, NotificationManagerIface::class.java)?.InvokeAction(UInt32(id!!), key)
                raiseApp(n["desktopEntry"] as String, n["app"] as String)
            }
            "dismiss" -> synchronized(this) { items.removeAll { it["id"] == id }; send() }
            "clear" -> synchronized(this) { items.clear(); send() }
            "close" -> {
                if (id == null) return
                runCatching { bus?.getRemoteObject(SERVER, PATH, FreedesktopNotificationsIface::class.java)?.CloseNotification(UInt32(id)) }
                synchronized(this) { items.removeAll { it["id"] == id }; send() }
            }
            "setDnd" -> if ((args["on"] == true) != dnd) shortcut("plasmashell", "toggle do not disturb")
        }
    }

    /** The notification's picture: a file it names, or its pixels written as a PNG. */
    private fun image(h: Map<String, Any?>): String {
        (h["image-path"] as? String ?: h["image_path"] as? String)?.let { p ->
            val path = if (p.startsWith("file://")) runCatching { Path.of(java.net.URI(p)) }.getOrNull() else Path.of(p)
            if (path != null && path.isAbsolute && Files.isRegularFile(path)) return path.toString()
        }
        val data = h["image-data"] ?: h["image_data"] ?: h["icon_data"] ?: return ""
        return runCatching { savePng(imageDataPng(parts(data) ?: return "")) }.onFailure { log.debug("image: $it") }.getOrNull() ?: ""
    }

    private fun savePng(png: ByteArray): String {
        if (!Files.isDirectory(imageDir)) Files.createDirectories(imageDir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        val hash = MessageDigest.getInstance("SHA-1").digest(png).take(10).joinToString("") { "%02x".format(it) }
        val file = imageDir.resolve("$hash.png")
        if (!Files.exists(file)) Files.write(file, png)
        return file.toString()
    }

    companion object {
        private const val SERVER = "org.freedesktop.Notifications"
        private const val PATH = "/org/freedesktop/Notifications"
        private const val MAX = 100

        private fun unwrap(v: Any?): Any? = if (v is Variant<*>) unwrap(v.value) else v

        private fun parts(v: Any?): List<Any?>? = when (val u = unwrap(v)) {
            is Struct -> u.parameters.toList()
            is Array<*> -> u.toList()
            is List<*> -> u
            else -> null
        }

        /** Notification body markup (a subset of HTML) as plain text. */
        fun plain(body: String): String = body
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("</p>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), "")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'").replace("&nbsp;", " ").replace("&amp;", "&")
            .trim()

        /** The image-data hint (width, height, rowstride, has alpha, bits per sample, channels, bytes) as a PNG. */
        fun imageDataPng(p: List<Any?>): ByteArray {
            val w = (p[0] as Number).toInt()
            val h = (p[1] as Number).toInt()
            val stride = (p[2] as Number).toInt()
            val alpha = p[3] == true
            val channels = (p[5] as Number).toInt()
            val data = when (val d = p[6]) {
                is ByteArray -> d
                is Array<*> -> ByteArray(d.size) { (d[it] as Number).toByte() }
                is List<*> -> ByteArray(d.size) { (d[it] as Number).toByte() }
                else -> error("no pixels")
            }
            require(w in 1..4096 && h in 1..4096 && channels in 3..4 && stride >= w * channels && data.size >= stride * (h - 1) + w * channels)
            val img = BufferedImage(w, h, if (alpha) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB)
            for (y in 0 until h) for (x in 0 until w) {
                val o = y * stride + x * channels
                val r = data[o].toInt() and 0xff
                val g = data[o + 1].toInt() and 0xff
                val b = data[o + 2].toInt() and 0xff
                val a = if (alpha && channels == 4) data[o + 3].toInt() and 0xff else 0xff
                img.setRGB(x, y, (a shl 24) or (r shl 16) or (g shl 8) or b)
            }
            return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
        }
    }
}
