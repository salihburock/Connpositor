package dev.connpositor.host

import dev.connpositor.protocol.TermStyle
import java.nio.file.Files
import java.nio.file.Path

/** Reads Konsole profiles and colour schemes (INI files) into a [TermStyle]. */
object KonsoleStyle {
    private val home = System.getProperty("user.home")
    private val dataDirs = listOf("$home/.local/share/konsole", "/usr/share/konsole")

    fun load(profileName: String? = null): TermStyle {
        val profile = (profileName?.takeIf { it.isNotBlank() } ?: defaultProfile())
            ?.let { findFile(if (it.endsWith(".profile")) it else "$it.profile") }
            ?.let { ini(it) } ?: emptyMap()

        val schemeName = profile["Appearance"]?.get("ColorScheme") ?: "Breeze"
        val scheme = findFile("$schemeName.colorscheme")?.let { ini(it) } ?: emptyMap()

        val (family, size) = (profile["Appearance"]?.get("Font") ?: systemFixedFont())
            .split(',').let { (it.getOrNull(0) ?: "monospace") to (it.getOrNull(1)?.toFloatOrNull() ?: 10f) }

        fun color(section: String, fallback: Int) = scheme[section]?.get("Color")?.let(::rgb) ?: fallback

        val normal = List(8) { color("Color$it", DEFAULT_PALETTE[it]) }
        val intense = List(8) { color("Color${it}Intense", DEFAULT_PALETTE[it + 8]) }
        return TermStyle(
            fontFamily = family,
            fontSizePt = size,
            foreground = color("Foreground", 0xFFFCFCFC.toInt()),
            background = color("Background", 0xFF232627.toInt()),
            palette = normal + intense,
            opacity = scheme["General"]?.get("Opacity")?.toFloatOrNull() ?: 1f,
            blur = scheme["General"]?.get("Blur")?.toBoolean() ?: false,
        )
    }

    /** The colour scheme of [profileName] (or the default profile), with its intense and faint variants. */
    fun colors(profileName: String? = null): KonsoleColors {
        val profile = (profileName?.takeIf { it.isNotBlank() } ?: defaultProfile())
            ?.let { findFile(if (it.endsWith(".profile")) it else "$it.profile") }
            ?.let { ini(it) } ?: emptyMap()
        val schemeName = profile["Appearance"]?.get("ColorScheme") ?: "Breeze"
        return KonsoleColors.from(findFile("$schemeName.colorscheme")?.let { ini(it) } ?: emptyMap())
    }

    private fun defaultProfile(): String? =
        ini(Path.of(home, ".config/konsolerc"))["Desktop Entry"]?.get("DefaultProfile")

    private fun systemFixedFont(): String =
        ini(Path.of(home, ".config/kdeglobals"))["General"]?.get("fixed") ?: "Hack,10"

    private fun findFile(name: String): Path? =
        dataDirs.map { Path.of(it, name) }.firstOrNull { Files.isRegularFile(it) }

    internal fun rgb(v: String): Int? {
        val p = v.split(',').mapNotNull { it.trim().toIntOrNull() }
        if (p.size < 3) return null
        return (0xFF shl 24) or (p[0].coerceIn(0, 255) shl 16) or (p[1].coerceIn(0, 255) shl 8) or p[2].coerceIn(0, 255)
    }

    fun ini(path: Path): Map<String, Map<String, String>> {
        if (!Files.isRegularFile(path)) return emptyMap()
        val out = LinkedHashMap<String, MutableMap<String, String>>()
        var section = ""
        for (raw in Files.readAllLines(path)) {
            val line = raw.trim()
            when {
                line.isEmpty() || line.startsWith("#") || line.startsWith(";") -> {}
                line.startsWith("[") && line.endsWith("]") -> section = line.substring(1, line.length - 1)
                '=' in line -> {
                    val (k, v) = line.split('=', limit = 2)
                    out.getOrPut(section) { LinkedHashMap() }[k.trim()] = v.trim()
                }
            }
        }
        return out
    }

    /** Breeze defaults (normal 0-7, intense 0-7). */
    internal val DEFAULT_PALETTE = listOf(
        0xFF232627, 0xFFED1515, 0xFF11D116, 0xFFF67400, 0xFF1D99F3, 0xFF9B59B6, 0xFF1ABC9C, 0xFFFCFCFC,
        0xFF7F8C8D, 0xFFC0392B, 0xFF1CDC9A, 0xFFFDBC4B, 0xFF3DAEE9, 0xFF8E44AD, 0xFF16A085, 0xFFFFFFFF,
    ).map { it.toInt() }
}
