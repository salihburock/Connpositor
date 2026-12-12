package dev.connpositor.host

import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.types.UInt32
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** One keyboard layout as KDE lists it: (short name, variant, display name). */
class KeyboardLayoutInfo(
    @field:Position(0) val layout: String,
    @field:Position(1) val variant: String,
    @field:Position(2) val name: String,
) : Struct()

@DBusInterfaceName("org.kde.KeyboardLayouts")
interface KeyboardLayoutsIface : DBusInterface {
    fun getLayoutsList(): List<KeyboardLayoutInfo>
    fun getLayout(): UInt32
    fun setLayout(index: UInt32): Boolean
}

/**
 * Which keys type a character on the laptop, over all of its keyboard layouts (KDE's list, e.g.
 * English (US) and Turkish). Text from the tablet's input method arrives as characters; a character
 * of a layout other than the active one (ı, ş, İ with a US layout active) is typed by switching to
 * that layout for a moment, as KDE's layout switcher would. The keymaps themselves are
 * libxkbcommon's, asked through `xkbcli how-to-type`.
 */
class HostKeymap(private val layouts: () -> KeyboardLayoutsIface) {
    private val log = Log("keymap")

    /** One way to type a character: evdev key code with Shift and/or AltGr, in layout [layout] (0-based). */
    data class Stroke(val layout: Int, val code: Int, val shift: Boolean, val altGr: Boolean)

    private val strokes = ConcurrentHashMap<String, List<Stroke>>()
    @Volatile private var xkbcliMissing = false

    /** KDE's layouts (layout, variant), or null when KDE does not say (then only US is assumed). */
    fun layoutList(): List<Pair<String, String>>? =
        runCatching { layouts().getLayoutsList().map { it.layout to it.variant } }.getOrNull()?.takeIf { it.isNotEmpty() }

    fun activeLayout(): Int = runCatching { layouts().getLayout().toInt() }.getOrDefault(0)

    fun setLayout(index: Int): Boolean = runCatching { layouts().setLayout(UInt32(index.toLong())) }.getOrDefault(false)

    /** The ways to type [codePoint] with [list] as the layouts, best first for [active]; empty if none. */
    fun strokes(codePoint: Int, list: List<Pair<String, String>>, active: Int): List<Stroke> {
        // US characters while a US layout is active need no lookup (most of what is typed).
        if (list.getOrNull(active) == ("us" to "")) usStroke(codePoint)?.let { return listOf(it.copy(layout = active)) }
        val all = lookup(codePoint, list)
        return all.sortedWith(compareBy<Stroke>({ it.layout != active }, { it.layout }, { (if (it.shift) 1 else 0) + (if (it.altGr) 1 else 0) }))
    }

    private fun lookup(codePoint: Int, list: List<Pair<String, String>>): List<Stroke> {
        if (xkbcliMissing) return listOfNotNull(usStroke(codePoint).takeIf { list.firstOrNull()?.first == "us" })
        val key = list.joinToString(",") { "${it.first}(${it.second})" } + "/" + options() + "/" + codePoint
        return strokes.getOrPut(key) { runXkbcli(codePoint, list) }
    }

    private fun usStroke(codePoint: Int): Stroke? {
        if (codePoint > 0xffff) return null
        val (code, shift) = UsKeymap.lookup(codePoint.toChar()) ?: return null
        return Stroke(0, code, shift, false)
    }

    /** XKB options from KDE's keyboard settings (they decide e.g. which key is AltGr). */
    private fun options(): String = runCatching {
        val layout = KonsoleStyle.ini(Path.of(System.getProperty("user.home"), ".config/kxkbrc"))["Layout"]
        layout?.get("Options").orEmpty()
    }.getOrDefault("")

    private fun model(): String = runCatching {
        KonsoleStyle.ini(Path.of(System.getProperty("user.home"), ".config/kxkbrc"))["Layout"]?.get("Model")
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "pc105"

    private fun runXkbcli(codePoint: Int, list: List<Pair<String, String>>): List<Stroke> {
        val args = mutableListOf(
            "xkbcli", "how-to-type", "--disable-compose", "--model", model(),
            "--layout", list.joinToString(",") { it.first }, "--variant", list.joinToString(",") { it.second },
        )
        options().takeIf { it.isNotBlank() }?.let { args += listOf("--options", it) }
        args += codePoint.toString()
        return try {
            val p = ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
            if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroy()
            parse(out)
        } catch (e: java.io.IOException) {
            log.warn("xkbcli is not available ($e): only characters of a US layout can be typed")
            xkbcliMissing = true
            emptyList()
        }
    }

    companion object {
        private val ROW = Regex("""^\s*(\d+)\s+\S+\s+(\d+)\s+.*?\s+\d+\s+\[([^\]]*)]\s*$""")

        /**
         * The "Direct access" rows of `xkbcli how-to-type` output: XKB keycode (evdev + 8), layout
         * (1-based) and modifiers. Only Shift and AltGr (LevelThree) combinations are kept.
         */
        fun parse(output: String): List<Stroke> {
            val out = ArrayList<Stroke>()
            var direct = false
            for (line in output.lineSequence()) {
                if (line.startsWith("===")) {
                    direct = line.contains("Direct access")
                    continue
                }
                if (!direct) continue
                val m = ROW.matchEntire(line) ?: continue
                val mods = m.groupValues[3].trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
                if (!(mods - setOf("Shift", "LevelThree")).isEmpty()) continue
                val code = m.groupValues[1].toInt() - 8
                if (code <= 0) continue
                out += Stroke(m.groupValues[2].toInt() - 1, code, "Shift" in mods, "LevelThree" in mods)
            }
            return out
        }
    }
}
