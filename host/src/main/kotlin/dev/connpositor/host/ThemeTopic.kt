package dev.connpositor.host

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The laptop's colours and fonts, so the shell drawn on the tablet looks like the laptop's (accent
 * colour, BreezeDark or another scheme). Read as KDE layers them: ~/.config/kdeglobals over the
 * look-and-feel defaults (~/.config/kdedefaults/kdeglobals) over the colour scheme's own file.
 * Checked again every few seconds; published only when something changed.
 *
 * Topic "theme": { window, windowAlt, view, viewAlt, header, headerInactive, button, tooltip, text,
 * textInactive, accent, selection, selectionText, link, negative, neutral, positive, separator,
 * menu, font, fontSize, fixedFont } (colours as "#RRGGBB").
 */
class ThemeTopic(
    private val home: Path = Path.of(System.getProperty("user.home")),
    private val schemeDirs: List<Path> = listOf(Path.of(System.getProperty("user.home"), ".local/share/color-schemes"), Path.of("/usr/share/color-schemes")),
    private val pollMs: Long = 5000,
) : ShellService.Topic {
    override val name = "theme"
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "theme").apply { isDaemon = true } }

    override fun start(publish: (Map<String, Any?>) -> Unit) {
        timer.scheduleWithFixedDelay({ runCatching { publish(read()) } }, 0, pollMs, TimeUnit.MILLISECONDS)
    }

    override fun stop() {
        timer.shutdownNow()
    }

    fun read(): Map<String, Any?> {
        val user = ini(home.resolve(".config/kdeglobals"))
        val defaults = ini(home.resolve(".config/kdedefaults/kdeglobals"))
        val schemeName = user["General"]?.get("ColorScheme") ?: defaults["General"]?.get("ColorScheme") ?: "BreezeDark"
        val scheme = schemeDirs.map { it.resolve("$schemeName.colors") }.firstOrNull { Files.isRegularFile(it) }?.let(::ini) ?: emptyMap()
        fun get(group: String, key: String): String? = user[group]?.get(key) ?: defaults[group]?.get(key) ?: scheme[group]?.get(key)
        fun color(group: String, key: String, fallback: Rgb): Rgb = get(group, key)?.let(::rgb) ?: fallback

        val window = color("Colors:Window", "BackgroundNormal", Rgb(0x20, 0x23, 0x26))
        val view = color("Colors:View", "BackgroundNormal", Rgb(0x14, 0x16, 0x18))
        val text = color("Colors:Window", "ForegroundNormal", Rgb(0xFC, 0xFC, 0xFC))
        val frameContrast = get("KDE", "frameContrast")?.toDoubleOrNull() ?: 0.2
        val font = (get("General", "font") ?: "Noto Sans,10").split(',')
        return linkedMapOf(
            "window" to window.hex(),
            "windowAlt" to color("Colors:Window", "BackgroundAlternate", window).hex(),
            "view" to view.hex(),
            "viewAlt" to color("Colors:View", "BackgroundAlternate", view).hex(),
            "header" to color("Colors:Header", "BackgroundNormal", window).hex(),
            "headerInactive" to (get("Colors:Header][Inactive", "BackgroundNormal")?.let(::rgb) ?: window).hex(),
            "button" to color("Colors:Button", "BackgroundNormal", window).hex(),
            "tooltip" to color("Colors:Tooltip", "BackgroundNormal", window).hex(),
            "text" to text.hex(),
            "textInactive" to color("Colors:Window", "ForegroundInactive", Rgb(0xA1, 0xA9, 0xB1)).hex(),
            "accent" to color("Colors:Window", "DecorationFocus", Rgb(0x3D, 0xAE, 0xE9)).hex(),
            "selection" to color("Colors:Selection", "BackgroundNormal", Rgb(0x3D, 0xAE, 0xE9)).hex(),
            "selectionText" to color("Colors:Selection", "ForegroundNormal", Rgb(0xFF, 0xFF, 0xFF)).hex(),
            "link" to color("Colors:Window", "ForegroundLink", Rgb(0x1D, 0x99, 0xF3)).hex(),
            "negative" to color("Colors:Window", "ForegroundNegative", Rgb(0xDA, 0x44, 0x53)).hex(),
            "neutral" to color("Colors:Window", "ForegroundNeutral", Rgb(0xF6, 0x74, 0x00)).hex(),
            "positive" to color("Colors:Window", "ForegroundPositive", Rgb(0x27, 0xAE, 0x60)).hex(),
            // As Breeze derives them: frames mix the background towards the text; menus mix window and view.
            "separator" to window.mix(text, frameContrast).hex(),
            "menu" to window.mix(view, 0.3).hex(),
            "font" to font.getOrElse(0) { "Noto Sans" },
            "fontSize" to (font.getOrNull(1)?.toDoubleOrNull() ?: 10.0),
            "fixedFont" to ((get("General", "fixed") ?: "monospace").split(',').getOrElse(0) { "monospace" }),
        )
    }

    data class Rgb(val r: Int, val g: Int, val b: Int) {
        fun hex() = "#%02X%02X%02X".format(r, g, b)
        fun mix(o: Rgb, t: Double) = Rgb(
            Math.round(r + (o.r - r) * t).toInt(), Math.round(g + (o.g - g) * t).toInt(), Math.round(b + (o.b - b) * t).toInt(),
        )
    }

    companion object {
        /** "r,g,b" (KDE colour values), else null. */
        fun rgb(v: String): Rgb? {
            val p = v.split(',').mapNotNull { it.trim().toIntOrNull() }
            return if (p.size >= 3) Rgb(p[0].coerceIn(0, 255), p[1].coerceIn(0, 255), p[2].coerceIn(0, 255)) else null
        }

        private fun ini(p: Path): Map<String, Map<String, String>> = if (Files.isRegularFile(p)) KonsoleStyle.ini(p) else emptyMap()
    }
}
