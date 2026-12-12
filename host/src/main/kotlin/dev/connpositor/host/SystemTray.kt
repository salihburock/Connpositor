package dev.connpositor.host

import dev.connpositor.protocol.Message
import dev.connpositor.protocol.TrayItemInfo
import dev.connpositor.protocol.TrayMenuEntry
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * The applications' tray icons on the host (StatusNotifierItems: Telegram, Steam, KDE Connect…),
 * for the tablet's own taskbar: their icons, tooltips and states as data, activation and menus
 * (DBusMenu) on request. Plasma's own tray parts (network, volume…) are not such items.
 *
 * Read every two seconds from the StatusNotifierWatcher (a handful of D-Bus calls); each change goes
 * to every device. Icons the applications give as pictures (not theme names) are written as PNGs to
 * a private runtime folder and named by their path, which the icon requests already serve.
 */
class SystemTray(private val hub: Hub) {
    private val log = Log("tray-items")
    @Volatile var items: List<TrayItemInfo> = emptyList()
        private set
    /** Menu object path per item key. */
    private val menus = ConcurrentHashMap<String, String>()
    @Volatile private var running = false

    /**
     * Connpositor's own tray icon, left out of what devices see: its menu acts on the connection
     * itself (unpair a device, quit the host), which from a device cuts that device off.
     */
    @Volatile var ownService: () -> String? = { null }
    private var poller: Thread? = null

    private val iconDir: Path by lazy {
        val base = System.getenv("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() } ?: System.getProperty("java.io.tmpdir")
        Path.of(base, "connpositor-tray").also { dir ->
            if (!Files.isDirectory(dir)) Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        }
    }

    fun start() {
        if (running) return
        running = true
        poller = thread(name = "tray-items", isDaemon = true) {
            while (running) {
                runCatching { poll() }.onFailure { log.debug("poll: $it") }
                try {
                    Thread.sleep(POLL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    fun stop() {
        running = false
        poller?.interrupt()
    }

    private fun props(service: String, path: String) = hub.kwin.remote(service, path, Properties::class.java)

    private fun poll() {
        val registered = runCatching {
            unwrap(props(WATCHER, WATCHER_PATH).Get<Any>(WATCHER, "RegisteredStatusNotifierItems")) as? List<*>
        }.getOrNull()?.filterIsInstance<String>() ?: emptyList()
        val next = visible(registered, ownService()).mapNotNull { key -> runCatching { read(key) }.onFailure { log.debug("$key: $it") }.getOrNull() }
        if (next != items) {
            items = next
            hub.clients.forEach { it.send(Message.Tray(next)) }
        }
    }

    private fun read(key: String): TrayItemInfo {
        val (service, path) = split(key)
        val all = props(service, path).GetAll(ITEM)
        fun str(k: String) = (unwrap(all[k]) as? String).orEmpty()
        val status = when (str("Status")) {
            "Passive" -> TrayItemInfo.PASSIVE
            "NeedsAttention" -> TrayItemInfo.ATTENTION
            else -> TrayItemInfo.ACTIVE
        }
        val themePath = str("IconThemePath")
        val attention = status == TrayItemInfo.ATTENTION
        val icon = (if (attention) icon(str("AttentionIconName"), themePath, unwrap(all["AttentionIconPixmap"])) else null)
            ?: icon(str("IconName"), themePath, unwrap(all["IconPixmap"]))
            ?: "application-x-executable"
        val menu = (unwrap(all["Menu"]) as? DBusPath)?.path?.takeIf { it.isNotBlank() && it != "/" }
        if (menu != null) menus[key] = menu else menus.remove(key)
        return TrayItemInfo(
            key = key,
            title = str("Title").ifBlank { str("Id") },
            tooltip = tooltip(unwrap(all["ToolTip"])),
            icon = icon,
            status = status,
            itemIsMenu = unwrap(all["ItemIsMenu"]) == true,
            hasMenu = menu != null,
        )
    }

    /** A theme icon name (looked for in the item's own icon folder first), else its picture as a PNG file. */
    private fun icon(name: String, themePath: String, pixmaps: Any?): String? {
        if (name.isNotBlank()) {
            if (name.startsWith("/") && Path.of(name).isRegularFile()) return name
            if (themePath.isNotBlank()) findIn(Path.of(themePath), name)?.let { return it.toString() }
            if (IconTheme.exists(name)) return name
        }
        return pixmapFile(pixmaps)
    }

    private fun findIn(root: Path, name: String): Path? = runCatching {
        if (!Files.isDirectory(root)) return null
        Files.walk(root, 6).use { s ->
            s.filter { it.isRegularFile() && (it.name == "$name.svg" || it.name == "$name.png") }
                .toList().maxByOrNull { if (it.name.endsWith(".svg")) Long.MAX_VALUE else Files.size(it) }
        }
    }.getOrNull()

    /** The best of an item's ARGB pictures (a(iiay), network byte order) as a PNG file. */
    private fun pixmapFile(pixmaps: Any?): String? {
        val list = (pixmaps as? List<*>)?.mapNotNull { parts(it) }?.mapNotNull { p ->
            val w = (p.getOrNull(0) as? Number)?.toInt() ?: return@mapNotNull null
            val h = (p.getOrNull(1) as? Number)?.toInt() ?: return@mapNotNull null
            val data = p.getOrNull(2) as? ByteArray ?: return@mapNotNull null
            if (w <= 0 || h <= 0 || data.size < w * h * 4) null else Triple(w, h, data)
        } ?: return null
        val (w, h, data) = list.filter { it.first <= 128 }.maxByOrNull { it.first } ?: list.maxByOrNull { it.first } ?: return null
        return savePng(argbPng(w, h, data))
    }

    private fun savePng(png: ByteArray): String? = runCatching {
        val hash = MessageDigest.getInstance("SHA-1").digest(png).take(10).joinToString("") { "%02x".format(it) }
        val file = iconDir.resolve("$hash.png")
        if (!Files.exists(file)) Files.write(file, png)
        file.toString()
    }.getOrNull()

    // ------------------------------------------------------------ actions and menus

    fun activate(key: String, action: Int) {
        if (hub.config.viewOnly || items.none { it.key == key }) return
        val (service, path) = split(key)
        // Where Plasma's tray is: the bottom right of the screen (applications open menus there).
        val x = (hub.screenW - 40).coerceAtLeast(0)
        val y = (hub.screenH - 20).coerceAtLeast(0)
        runCatching {
            val item = hub.kwin.remote(service, path, StatusNotifierItemIface::class.java)
            when (action) {
                Message.TrayActivate.SECONDARY -> item.SecondaryActivate(x, y)
                Message.TrayActivate.CONTEXT -> item.ContextMenu(x, y)
                else -> item.Activate(x, y)
            }
        }.onFailure { log.debug("activate $key: $it") }
    }

    /** The entries under [parent] (0: the whole menu), after telling the application it opens. */
    fun menu(key: String, parent: Int): List<TrayMenuEntry> {
        val menuPath = menus[key] ?: return emptyList()
        val (service, _) = split(key)
        return runCatching {
            val m = hub.kwin.remote(service, menuPath, DBusMenuIface::class.java)
            runCatching { m.AboutToShow(parent) }
            val out = ArrayList<TrayMenuEntry>()
            flatten(m.GetLayout(parent, -1, emptyList()).second, parent, out, top = true)
            out
        }.onFailure { log.debug("menu $key: $it") }.getOrDefault(emptyList())
    }

    fun click(key: String, id: Int) {
        if (hub.config.viewOnly) return
        val menuPath = menus[key] ?: return
        val (service, _) = split(key)
        runCatching {
            hub.kwin.remote(service, menuPath, DBusMenuIface::class.java)
                .Event(id, "clicked", Variant(0), UInt32(System.currentTimeMillis() / 1000 and 0xffffffffL))
        }.onFailure { log.debug("click $key $id: $it") }
    }

    /** A DBusMenu node and its children as flat entries ([top]: the node asked for itself is not one). */
    private fun flatten(node: Any?, parent: Int, out: MutableList<TrayMenuEntry>, top: Boolean = false) {
        val p = parts(node) ?: return
        val id = (p.getOrNull(0) as? Number)?.toInt() ?: return
        @Suppress("UNCHECKED_CAST")
        val props = (p.getOrNull(1) as? Map<String, *>).orEmpty()
        val children = (p.getOrNull(2) as? List<*>).orEmpty()
        if (!top) {
            fun prop(k: String) = unwrap(props[k])
            if (prop("visible") == false) return
            val kind = when {
                prop("type") == "separator" -> TrayMenuEntry.SEPARATOR
                prop("toggle-type") == "checkmark" -> TrayMenuEntry.CHECK
                prop("toggle-type") == "radio" -> TrayMenuEntry.RADIO
                else -> TrayMenuEntry.NORMAL
            }
            val icon = (prop("icon-name") as? String)?.takeIf { it.isNotBlank() }
                ?: (prop("icon-data") as? ByteArray)?.takeIf { it.isNotEmpty() }?.let { savePng(it) }
                ?: ""
            out += TrayMenuEntry(
                id = id,
                parent = parent,
                label = mnemonicless((prop("label") as? String).orEmpty()),
                icon = icon,
                kind = kind,
                checked = (prop("toggle-state") as? Number)?.toInt() == 1,
                enabled = prop("enabled") != false,
                submenu = prop("children-display") == "submenu" || children.isNotEmpty(),
            )
        }
        for (c in children) flatten(c, if (top) parent else id, out)
    }

    companion object {
        private const val WATCHER = "org.kde.StatusNotifierWatcher"
        private const val WATCHER_PATH = "/StatusNotifierWatcher"
        private const val ITEM = "org.kde.StatusNotifierItem"
        private const val POLL_MS = 2000L

        /** The tray items devices see: all but Connpositor's own ([own]: its bus name). */
        fun visible(registered: List<String>, own: String?): List<String> = registered.filter { own == null || split(it).first != own }

        /** "service/path" as the watcher lists items; a bare service has the default path. */
        fun split(key: String): Pair<String, String> {
            val slash = key.indexOf('/')
            return if (slash < 0) key to "/StatusNotifierItem" else key.substring(0, slash) to key.substring(slash)
        }

        /** "_Open" → "Open", "Save __as" → "Save _as" (DBusMenu's access-key marks). */
        fun mnemonicless(label: String): String {
            val sb = StringBuilder()
            var i = 0
            while (i < label.length) {
                val c = label[i]
                if (c == '_') {
                    if (i + 1 < label.length && label[i + 1] == '_') {
                        sb.append('_')
                        i += 2
                        continue
                    }
                    i++
                    continue
                }
                sb.append(c)
                i++
            }
            return sb.toString()
        }

        /** Tooltip (icon, pictures, title, text with possible markup) as plain lines. */
        fun tooltip(v: Any?): String {
            val p = parts(v) ?: return ""
            val title = (p.getOrNull(2) as? String).orEmpty()
            val text = (p.getOrNull(3) as? String).orEmpty().replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
                .replace(Regex("<[^>]+>"), "").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            return listOf(title, text).filter { it.isNotBlank() }.joinToString("\n").trim()
        }

        /** ARGB32 pixels in network byte order (as StatusNotifierItem gives them) as a PNG. */
        fun argbPng(w: Int, h: Int, data: ByteArray): ByteArray {
            val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
            for (i in 0 until w * h) {
                val o = i * 4
                val argb = (data[o].toInt() and 0xff shl 24) or (data[o + 1].toInt() and 0xff shl 16) or
                    (data[o + 2].toInt() and 0xff shl 8) or (data[o + 3].toInt() and 0xff)
                img.setRGB(i % w, i / w, argb)
            }
            return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
        }

        private fun unwrap(v: Any?): Any? = if (v is Variant<*>) unwrap(v.value) else v

        /** The fields of a D-Bus struct however it was decoded (typed struct, generic one, array). */
        private fun parts(v: Any?): List<Any?>? = when (val u = unwrap(v)) {
            is MenuNode -> listOf(u.id, u.properties, u.children)
            is Struct -> u.parameters.toList()
            is Array<*> -> u.toList()
            is List<*> -> u
            else -> null
        }
    }
}
