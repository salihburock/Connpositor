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

/**
 * Looks icons up as KDE does (freedesktop icon theme spec): the configured theme (Breeze), the
 * themes it inherits and hicolor, in each theme the directories its index.theme lists (the one
 * whose size fits best), then icons lying directly in the icon folders and in /usr/share/pixmaps.
 */
object IconTheme {
    private val home = System.getProperty("user.home")
    private val baseDirs: List<String> by lazy {
        val dataHome = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.local/share"
        val dataDirs = (System.getenv("XDG_DATA_DIRS")?.takeIf { it.isNotBlank() } ?: "/usr/local/share:/usr/share").split(':').filter { it.isNotBlank() }
        val flatpak = listOf("$home/.local/share/flatpak/exports/share", "/var/lib/flatpak/exports/share")
        (listOf("$home/.icons", "$dataHome/icons") + (dataDirs + flatpak).map { "$it/icons" } + "/usr/share/pixmaps").distinct()
    }
    private val themes: List<String> by lazy { themeChain() }
    private val cache = ConcurrentHashMap<String, Path>()
    private val missing = ConcurrentHashMap.newKeySet<String>()

    /** One directory of a theme, as its index.theme describes it. */
    private class ThemeDir(val path: String, val size: Int, val min: Int, val max: Int, val scalable: Boolean, val scale: Int) {
        /** How far this directory's icons are from [want] pixels (0: fits). */
        fun distance(want: Int): Int = when {
            scalable -> if (want in min..max) 0 else minOf(kotlin.math.abs(want - min), kotlin.math.abs(want - max))
            else -> kotlin.math.abs(size * scale - want)
        }
    }

    /**
     * The directories of [theme] in every icon folder that has it. The first index.theme found
     * describes them all (a user's ~/.local/share/icons/hicolor usually has none of its own).
     */
    private val dirs = ConcurrentHashMap<String, List<Pair<Path, ThemeDir>>>()

    private fun themeDirs(theme: String): List<Pair<Path, ThemeDir>> = dirs.getOrPut(theme) {
        val index = baseDirs.map { Path.of(it, theme, "index.theme") }.firstOrNull { Files.isRegularFile(it) }
            ?: return@getOrPut emptyList()
        val ini = KonsoleStyle.ini(index)
        val main = ini["Icon Theme"] ?: return@getOrPut emptyList()
        val names = (main["Directories"].orEmpty() + "," + main["ScaledDirectories"].orEmpty()).split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val described = names.mapNotNull { d ->
            val g = ini[d] ?: return@mapNotNull null
            val size = g["Size"]?.toIntOrNull() ?: return@mapNotNull null
            val type = g["Type"] ?: "Threshold"
            val threshold = g["Threshold"]?.toIntOrNull() ?: 2
            ThemeDir(
                path = d,
                size = size,
                min = if (type == "Scalable") g["MinSize"]?.toIntOrNull() ?: size else size - threshold,
                max = if (type == "Scalable") g["MaxSize"]?.toIntOrNull() ?: size else size + threshold,
                scalable = type == "Scalable",
                scale = g["Scale"]?.toIntOrNull() ?: 1,
            )
        }
        baseDirs.map { Path.of(it, theme) }.filter { Files.isDirectory(it) }.flatMap { root -> described.map { root to it } }
    }

    fun exists(name: String) = find(name, 48) != null

    fun find(name: String, size: Int): Path? {
        // Desktop entries may name an icon file directly.
        if (name.startsWith("/")) return Path.of(name).takeIf { Files.isRegularFile(it) }
        if (name.isBlank() || name.contains('/')) return null
        // Some entries name the file ("mplab_ide.png"); the theme lookup wants the bare name.
        Regex("""\.(png|svg|xpm)$""").find(name)?.let { return find(name.removeRange(it.range), size) }
        val key = "$name@$size"
        cache[key]?.let { return it }
        if (key in missing) return null
        for (theme in themes) {
            var best: Path? = null
            var bestDistance = Int.MAX_VALUE
            for ((root, d) in themeDirs(theme)) {
                val distance = d.distance(size)
                if (distance >= bestDistance) continue
                for (ext in listOf("svg", "png")) {
                    val p = root.resolve("${d.path}/$name.$ext")
                    if (Files.isRegularFile(p)) {
                        best = p
                        bestDistance = distance
                        break
                    }
                }
            }
            if (best != null) return best.also { cache[key] = it }
        }
        // Icons outside any theme: directly in an icon folder, or in pixmaps.
        for (base in baseDirs) for (ext in listOf("svg", "png")) {
            val p = Path.of(base, "$name.$ext")
            if (Files.isRegularFile(p)) return p.also { cache[key] = it }
        }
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
