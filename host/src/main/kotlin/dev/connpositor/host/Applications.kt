package dev.connpositor.host

import dev.connpositor.protocol.AppEntry
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/** Installed applications (freedesktop `.desktop` entries), as the Plasma launcher sees them. */
object Applications {
    private val log = Log("apps")
    private val home = System.getProperty("user.home")

    class Entry(
        val id: String,
        val path: Path,
        val name: String,
        val genericName: String,
        val icon: String,
        val keywords: String,
        val wmClass: String,
        /** Shown in menus (not NoDisplay/Hidden/OnlyShowIn other desktops). */
        val visible: Boolean,
        /** Plasma launcher submenus ([launcherCategories]). */
        val categories: List<String> = emptyList(),
    ) {
        fun toApp() = AppEntry(id, name, genericName, icon, keywords, categories)
    }

    @Volatile private var index: Map<String, Entry> = emptyMap()
    @Volatile private var builtAt = 0L

    /** Application directories, most important first (user entries override system ones). */
    private fun dirs(): List<Path> {
        val dataHome = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.local/share"
        val dataDirs = (System.getenv("XDG_DATA_DIRS")?.takeIf { it.isNotBlank() } ?: "/usr/local/share:/usr/share")
            .split(':').filter { it.isNotBlank() }
        val extra = listOf("$home/.local/share/flatpak/exports/share", "/var/lib/flatpak/exports/share")
        return (listOf(dataHome) + dataDirs + extra).distinct().map { Path.of(it, "applications") }.filter { it.isDirectory() }
    }

    @Synchronized
    fun all(): Map<String, Entry> {
        if (System.currentTimeMillis() - builtAt < 30_000 && index.isNotEmpty()) return index
        val out = LinkedHashMap<String, Entry>()
        for (dir in dirs()) {
            runCatching {
                Files.walk(dir, 3).use { paths ->
                    paths.filter { it.isRegularFile() && it.name.endsWith(".desktop") }.forEach { p ->
                        val id = dir.relativize(p).toString().replace('/', '-')
                        if (id !in out) parse(id, p)?.let { out[id] = it }
                    }
                }
            }
        }
        index = out
        builtAt = System.currentTimeMillis()
        return out
    }

    /** Apps for the launcher, sorted by name. */
    fun launcherList(): List<AppEntry> = all().values.filter { it.visible }.sortedBy { it.name.lowercase() }.map { it.toApp() }

    fun get(id: String): Entry? = all()[id] ?: all()["$id.desktop"]

    /** The application a window belongs to: KWin's desktop file name, else its WM class. */
    fun forWindow(cls: String, desktopFile: String): Entry? {
        val apps = all()
        if (desktopFile.isNotBlank()) {
            (apps["$desktopFile.desktop"] ?: apps[desktopFile])?.let { return it }
        }
        if (cls.isBlank()) return null
        apps["$cls.desktop"]?.let { return it }
        return apps.values.firstOrNull { it.wmClass.equals(cls, ignoreCase = true) }
            ?: apps.values.firstOrNull { it.id.removeSuffix(".desktop").equals(cls, ignoreCase = true) }
    }

    private fun parse(id: String, path: Path): Entry? {
        val group = HashMap<String, String>()
        var inEntry = false
        for (raw in runCatching { Files.readAllLines(path) }.getOrNull() ?: return null) {
            val line = raw.trim()
            if (line.startsWith("[")) {
                if (inEntry) break // only [Desktop Entry]; actions follow it
                inEntry = line == "[Desktop Entry]"
                continue
            }
            if (!inEntry || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq > 0) group.putIfAbsent(line.substring(0, eq).trim(), line.substring(eq + 1).trim())
        }
        if (group["Type"] != "Application") return null
        val name = localized(group, "Name") ?: return null
        val only = group["OnlyShowIn"]?.split(';')?.filter { it.isNotBlank() }
        val not = group["NotShowIn"]?.split(';')?.filter { it.isNotBlank() } ?: emptyList()
        val visible = group["NoDisplay"] != "true" && group["Hidden"] != "true" &&
            (only == null || "KDE" in only) && "KDE" !in not
        return Entry(
            id = id,
            path = path,
            name = name,
            genericName = localized(group, "GenericName") ?: "",
            icon = group["Icon"] ?: "",
            keywords = listOfNotNull(localized(group, "Keywords"), group["Categories"]).joinToString(";"),
            wmClass = group["StartupWMClass"] ?: "",
            visible = visible,
            categories = launcherCategories(group["Categories"].orEmpty().split(';').filter { it.isNotBlank() }.toSet()),
        )
    }

    /**
     * The top-level submenus of Plasma's launcher an application with these freedesktop categories
     * is in, as /etc/xdg/menus/plasma-applications.menu sorts them ("Lost & Found" for the rest).
     */
    fun launcherCategories(c: Set<String>): List<String> {
        val out = ArrayList<String>()
        if ("Development" in c) out += "Development"
        if ("Education" in c) out += "Education"
        if ("Education" !in c && (c.any { it in SCIENCE })) out += "Science & Math"
        if ("Game" in c) out += "Games"
        if ("Graphics" in c) out += "Graphics"
        if ("Network" in c) out += "Internet"
        if ("AudioVideo" in c || "Audio" in c || "Video" in c) out += "Multimedia"
        if ("Office" in c) out += "Office"
        if ("System" in c || "Settings" in c) out += "System"
        if ("Utility" in c || "TextEditor" in c || "Accessibility" in c) out += "Utilities"
        if ("Documentation" in c) out += "Help"
        return out.ifEmpty { listOf("Lost & Found") }
    }

    private val SCIENCE = setOf("Science", "Math", "Astronomy", "Biology", "Chemistry", "Geology", "MedicalSoftware", "Physics")

    /** `Key[lang]` for the session language if present, else `Key`. */
    private fun localized(group: Map<String, String>, key: String): String? {
        val lang = (System.getenv("LANGUAGE")?.split(':')?.firstOrNull()?.takeIf { it.isNotBlank() } ?: System.getenv("LANG") ?: "")
            .substringBefore('.').substringBefore('@')
        if (lang.isNotEmpty()) {
            group["$key[$lang]"]?.let { return it }
            group["$key[${lang.substringBefore('_')}]"]?.let { return it }
        }
        return group[key]
    }

    /**
     * Start an installed application through KDE's launcher (its own systemd scope, startup
     * notification), so it is independent of connpositor-host.
     */
    fun launch(id: String): Boolean {
        val entry = get(id) ?: return false
        log.info("launch ${entry.id}")
        return runCatching {
            val p = ProcessBuilder("kstart", "--application", entry.id.removeSuffix(".desktop"))
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            p.waitFor(10, TimeUnit.SECONDS)
            true
        }.getOrElse {
            log.warn("cannot launch ${entry.id}: ${it.message}")
            false
        }
    }
}

/** What the Plasma panel shows (pinned launchers of its task manager, clock settings). */
object PlasmaPanel {
    private val home = System.getProperty("user.home")

    data class Info(val launchers: List<AppEntry>, val clockSeconds: Boolean)

    /**
     * The favorites of Plasma's application launcher (Kickoff), in their order: kept by the activity
     * manager per launcher instance; the one in the bottom panel if there are several.
     */
    fun launcherFavorites(): List<String> {
        val stats = KonsoleStyle.ini(Path.of(home, ".config/kactivitymanagerd-statsrc"))
        val groups = stats.filterKeys { FAVORITES.matches(it) }
        if (groups.isEmpty()) return emptyList()
        val config = KonsoleStyle.ini(Path.of(home, ".config/plasma-org.kde.plasma.desktop-appletsrc"))
        val panels = config.filter { (k, v) -> CONTAINMENT.matches(k) && v["plugin"] == "org.kde.panel" }
        val order = panels.entries.sortedBy { if (it.value["location"] == "4") 0 else 1 }.map { it.key }
        val kickoffs = order.flatMap { prefix ->
            config.filter { (k, v) -> k.startsWith("$prefix][Applets][") && k.count { it == ']' } == 3 && v["plugin"] in LAUNCHERS }
                .keys.map { it.substringAfterLast('[') }
        }
        val group = kickoffs.firstNotNullOfOrNull { id -> groups.entries.firstOrNull { FAVORITES.matchEntire(it.key)?.groupValues?.get(1) == id } }
            ?: groups.entries.first()
        return group.value["ordering"].orEmpty().split(',').mapNotNull { resolve(it.trim())?.id }.distinct()
    }

    fun read(): Info {
        val config = KonsoleStyle.ini(Path.of(home, ".config/plasma-org.kde.plasma.desktop-appletsrc"))
        // The panel at the bottom (location 4) of screen 0, else any panel.
        val panels = config.filter { (k, v) -> CONTAINMENT.matches(k) && v["plugin"] == "org.kde.panel" }
        val panel = panels.entries.firstOrNull { it.value["location"] == "4" } ?: panels.entries.firstOrNull()
            ?: return Info(emptyList(), false)
        val prefix = panel.key
        val applets = config.filter { (k, _) -> k.startsWith("$prefix][Applets][") && k.count { it == ']' } == 3 }
        val tasks = applets.entries.firstOrNull { it.value["plugin"] in TASK_MANAGERS }?.key
        val clock = applets.entries.firstOrNull { it.value["plugin"] == "org.kde.plasma.digitalclock" }?.key
        val launchers = tasks?.let { config["$it][Configuration][General"]?.get("launchers") }
            ?.split(',')?.mapNotNull { resolve(it.trim()) } ?: emptyList()
        val seconds = clock?.let { config["$it][Configuration][Appearance"]?.get("showSeconds") }
        return Info(launchers, seconds == "Always" || seconds == "2" || seconds == "true")
    }

    private fun resolve(url: String): AppEntry? {
        val id = when {
            url.startsWith("applications:") -> url.removePrefix("applications:")
            url == "preferred://filemanager" -> defaultApp("inode/directory")
            url == "preferred://browser" -> defaultApp("x-scheme-handler/https")
            url.startsWith("file://") && url.endsWith(".desktop") -> Path.of(url.removePrefix("file://")).fileName.toString()
            else -> null
        } ?: return null
        return Applications.get(id)?.toApp()
    }

    private fun defaultApp(mime: String): String? = runCatching {
        val p = ProcessBuilder("xdg-mime", "query", "default", mime).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8).trim()
        p.waitFor(3, TimeUnit.SECONDS)
        out.takeIf { it.endsWith(".desktop") }
    }.getOrNull()

    private val CONTAINMENT = Regex("^Containments\\]\\[\\d+$")
    private val FAVORITES = Regex("""^Favorites-org\.kde\.plasma\.kickoff\.favorites\.instance-(\d+)-global$""")
    private val LAUNCHERS = setOf("org.kde.plasma.kickoff", "org.kde.plasma.kicker", "org.kde.plasma.kickerdash")
    private val TASK_MANAGERS = setOf("org.kde.plasma.icontasks", "org.kde.plasma.taskmanager")
}

/** The desktop wallpaper as an image for the tablet. */
object Wallpaper {
    private val log = Log("wallpaper")
    private val home = System.getProperty("user.home")
    private var cached: Triple<String, Long, Int>? = null
    private var cachedBytes: ByteArray? = null

    /**
     * The configured image, else the Plasma desktop's image wallpaper on the first screen. With an
     * animated (e.g. shader) wallpaper plugin active, the image plugin's setting is still kept and used.
     */
    fun path(configured: String): Path? {
        if (configured.isNotBlank()) return Path.of(configured.removePrefix("file://")).takeIf { Files.isRegularFile(it) }
        val config = KonsoleStyle.ini(Path.of(home, ".config/plasma-org.kde.plasma.desktop-appletsrc"))
        val desktops = config.filter { (k, v) ->
            Regex("^Containments\\]\\[\\d+$").matches(k) && v["plugin"] != "org.kde.panel" && v["lastScreen"] == "0"
        }.keys
        val activity = runCatching {
            val p = ProcessBuilder("qdbus6", "org.kde.ActivityManager", "/ActivityManager/Activities", "CurrentActivity")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            p.inputStream.readBytes().toString(Charsets.UTF_8).trim().also { p.waitFor(2, TimeUnit.SECONDS) }
        }.getOrDefault("")
        val chosen = desktops.firstOrNull { config[it]?.get("activityId") == activity } ?: desktops.firstOrNull() ?: return null
        val image = config["$chosen][Wallpaper][org.kde.image][General"]?.get("Image") ?: return null
        return Path.of(java.net.URLDecoder.decode(image.removePrefix("file://"), Charsets.UTF_8)).takeIf { Files.isRegularFile(it) }
    }

    /** JPEG of the wallpaper covering [width] pixels (aspect kept), cached per file and size. */
    @Synchronized
    fun jpeg(configured: String, width: Int): ByteArray? {
        val file = path(configured) ?: return null
        val key = Triple(file.toString(), Files.getLastModifiedTime(file).toMillis(), width)
        if (key == cached) return cachedBytes
        val bytes = runCatching {
            val src = javax.imageio.ImageIO.read(file.toFile()) ?: return null
            val w = width.coerceIn(320, src.width)
            val h = (src.height.toLong() * w / src.width).toInt().coerceAtLeast(1)
            val out = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
            val g = out.createGraphics()
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.drawImage(src, 0, 0, w, h, null)
            g.dispose()
            val buf = java.io.ByteArrayOutputStream()
            val writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next()
            val param = writer.defaultWriteParam.apply {
                compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT
                compressionQuality = 0.9f
            }
            javax.imageio.ImageIO.createImageOutputStream(buf).use { ios ->
                writer.output = ios
                writer.write(null, javax.imageio.IIOImage(out, null, null), param)
            }
            writer.dispose()
            buf.toByteArray()
        }.onFailure { log.warn("cannot read $file: ${it.message}") }.getOrNull() ?: return null
        log.info("${file.fileName} -> ${width}px wide, ${bytes.size / 1024} KB")
        cached = key
        cachedBytes = bytes
        return bytes
    }
}
