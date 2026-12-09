package dev.connpositor.host

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** freedesktop shared-mime-info lookups by file name (`/usr/share/mime/globs2`). */
object MimeDb {
    private val byExt = HashMap<String, String>()
    private val byName = HashMap<String, String>()
    private val genericIcons = HashMap<String, String>()

    init {
        val dirs = listOf(Path.of(System.getProperty("user.home"), ".local/share/mime"), Path.of("/usr/share/mime"))
        // Lower-priority directories first so the user's entries win.
        for (dir in dirs.reversed()) {
            val globs = dir.resolve("globs2")
            if (Files.isRegularFile(globs)) {
                // weight:mime:glob[:flags], sorted by descending weight; keep the first (heaviest) match.
                for (line in Files.readAllLines(globs)) {
                    if (line.startsWith("#")) continue
                    val parts = line.split(':')
                    if (parts.size < 3) continue
                    val mime = parts[1]
                    val glob = parts[2]
                    if (glob.startsWith("*.") && glob.indexOfAny(charArrayOf('*', '?', '[')) == 0 &&
                        glob.substring(2).none { it in "*?[" }
                    ) {
                        byExt.putIfAbsent(glob.substring(2).lowercase(), mime)
                    } else if (glob.none { it in "*?[" }) {
                        byName.putIfAbsent(glob, mime)
                    }
                }
            }
            val generic = dir.resolve("generic-icons")
            if (Files.isRegularFile(generic)) {
                for (line in Files.readAllLines(generic)) {
                    val (mime, icon) = line.split(':', limit = 2).takeIf { it.size == 2 } ?: continue
                    genericIcons[mime] = icon
                }
            }
        }
    }

    fun forName(name: String): String {
        byName[name]?.let { return it }
        // Longest extension first: foo.tar.gz -> tar.gz before gz.
        var dot = name.indexOf('.', 1)
        while (dot in 1 until name.length - 1) {
            byExt[name.substring(dot + 1).lowercase()]?.let { return it }
            dot = name.indexOf('.', dot + 1)
        }
        return "application/octet-stream"
    }

    /** Candidate icon names for a mime type, most specific first. */
    fun iconCandidates(mime: String): List<String> {
        val major = mime.substringBefore('/')
        return listOfNotNull(
            mime.replace('/', '-'),
            genericIcons[mime],
            "$major-x-generic",
            if (major == "text") "text-plain" else null,
            "unknown",
        ).distinct()
    }
}

/** Looks icons up in the current icon theme (Breeze), returning SVG/PNG bytes. */
object IconTheme {
    private val home = System.getProperty("user.home")
    private val baseDirs = listOf("$home/.local/share/icons", "$home/.icons", "/usr/share/icons", "/usr/share/pixmaps")
    private val themes: List<String> by lazy { themeChain() }
    private val cache = ConcurrentHashMap<String, Path>()
    private val missing = ConcurrentHashMap.newKeySet<String>()
    private val categories = listOf("places", "mimetypes", "apps", "devices", "actions", "status", "categories", "emblems")

    fun exists(name: String) = find(name, 48) != null

    fun find(name: String, size: Int): Path? {
        // Desktop entries may name an icon file directly.
        if (name.startsWith("/")) return Path.of(name).takeIf { Files.isRegularFile(it) }
        val key = "$name@$size"
        cache[key]?.let { return it }
        if (key in missing) return null
        val sizes = (listOf(size) + listOf(64, 48, 96, 128, 32, 256, 22, 16)).distinct()
        for (theme in themes) {
            for (base in baseDirs) {
                val root = Path.of(base, theme)
                if (!Files.isDirectory(root)) continue
                for (cat in categories) {
                    for (s in sizes) {
                        for (layout in listOf("$cat/$s", "${s}x$s/$cat", "$cat/${s}@2x")) {
                            for (ext in listOf("svg", "png")) {
                                val p = root.resolve("$layout/$name.$ext")
                                if (Files.isRegularFile(p)) return p.also { cache[key] = it }
                            }
                        }
                    }
                    for (ext in listOf("svg", "png")) {
                        val p = root.resolve("scalable/$cat/$name.$ext")
                        if (Files.isRegularFile(p)) return p.also { cache[key] = it }
                    }
                }
            }
        }
        val pix = Path.of("/usr/share/pixmaps/$name.png")
        if (Files.isRegularFile(pix)) return pix.also { cache[key] = it }
        missing += key
        return null
    }

    private fun themeChain(): List<String> {
        val kdeglobals = KonsoleStyle.ini(Path.of(home, ".config/kdeglobals"))
        val configured = kdeglobals["Icons"]?.get("Theme")
        val dark = isDarkScheme(kdeglobals)
        val first = configured ?: if (dark) "breeze-dark" else "breeze"
        val chain = mutableListOf(first)
        var current = first
        repeat(5) {
            val index = baseDirs.map { Path.of(it, current, "index.theme") }.firstOrNull { Files.isRegularFile(it) }
            val inherits = index?.let { KonsoleStyle.ini(it)["Icon Theme"]?.get("Inherits") }
                ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() && it !in chain } ?: emptyList()
            if (inherits.isEmpty()) return@repeat
            chain += inherits
            current = inherits.first()
        }
        if ("breeze" !in chain) chain += "breeze"
        if ("hicolor" !in chain) chain += "hicolor"
        return chain
    }

    private fun isDarkScheme(kdeglobals: Map<String, Map<String, String>>): Boolean {
        val bg = kdeglobals["Colors:Window"]?.get("BackgroundNormal") ?: return true
        val p = bg.split(',').mapNotNull { it.trim().toIntOrNull() }
        if (p.size < 3) return true
        return 0.299 * p[0] + 0.587 * p[1] + 0.114 * p[2] < 128
    }
}

/** XDG user directories (Documents, Downloads, …) for folder icons. */
object UserDirs {
    private val home = System.getProperty("user.home")
    val icons: Map<String, String> by lazy {
        val out = HashMap<String, String>()
        out[home] = "user-home"
        val file = Path.of(home, ".config/user-dirs.dirs")
        if (Files.isRegularFile(file)) {
            for (line in Files.readAllLines(file)) {
                val m = Regex("^XDG_(\\w+)_DIR=\"(.*)\"").find(line.trim()) ?: continue
                val path = m.groupValues[2].replace("\$HOME", home)
                out[path] = when (m.groupValues[1]) {
                    "DESKTOP" -> "user-desktop"
                    "DOWNLOAD" -> "folder-download"
                    "DOCUMENTS" -> "folder-documents"
                    "MUSIC" -> "folder-music"
                    "PICTURES" -> "folder-pictures"
                    "VIDEOS" -> "folder-videos"
                    "TEMPLATES" -> "folder-templates"
                    "PUBLICSHARE" -> "folder-public"
                    else -> "folder"
                }
            }
        }
        out
    }
}
