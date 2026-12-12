package dev.connpositor.host

/**
 * A Konsole colour scheme as Konsole uses it: the default foreground and background and the eight
 * colours, each normal, intense (bold text) and faint. Konsole picks the variant when the text is
 * written (bold → intense, faint → faint) and paints the cells' colours as they are.
 */
class KonsoleColors(
    /** [normal, intense, faint] of the default foreground. */
    val foreground: IntArray,
    val background: IntArray,
    /** Per colour 0-7: [normal, intense, faint]. */
    val colors: List<IntArray>,
) {
    companion object {
        fun from(scheme: Map<String, Map<String, String>>): KonsoleColors {
            fun color(section: String) = scheme[section]?.get("Color")?.let(KonsoleStyle::rgb)
            fun triple(name: String, normal: Int, intense: Int): IntArray {
                val n = color(name) ?: normal
                return intArrayOf(n, color("${name}Intense") ?: intense, color("${name}Faint") ?: n)
            }
            val p = KonsoleStyle.DEFAULT_PALETTE
            return KonsoleColors(
                triple("Foreground", 0xFFFCFCFC.toInt(), 0xFFFFFFFF.toInt()),
                triple("Background", 0xFF232627.toInt(), 0xFF000000.toInt()),
                List(8) { triple("Color$it", p[it], p[it + 8]) },
            )
        }

        val BREEZE = from(emptyMap())
    }
}

/**
 * Makes the Konsole plugin's colour codes show on the device what they show in Konsole. The plugin
 * writes each cell's colours as Konsole stores them, which are final (already swapped for reverse
 * video, already the intense colour for bold and the faint one for faint text), plus the bold,
 * faint and reverse flags; a default colour is left out. A terminal emulator applies the flags
 * again: it swaps reversed colours back, dims faint text twice, and draws bold text in the default
 * foreground where Konsole uses the scheme's intense foreground (blue in Breeze as configured here).
 * So each code gets explicit colours from the scheme and loses the reverse and faint flags; the
 * normal default foreground and background stay implicit (the background may be translucent).
 */
object KonsoleSgr {
    private const val ESC: Byte = 0x1b

    fun resolve(data: ByteArray, colors: KonsoleColors): ByteArray {
        val out = java.io.ByteArrayOutputStream(data.size + data.size / 8)
        var i = 0
        while (i < data.size) {
            // A code the plugin wrote: ESC [ 0 (;digits)* m
            if (data[i] == ESC && i + 2 < data.size && data[i + 1] == '['.code.toByte() && data[i + 2] == '0'.code.toByte()) {
                var j = i + 2
                while (j < data.size && (data[j] in '0'.code.toByte()..'9'.code.toByte() || data[j] == ';'.code.toByte())) j++
                if (j < data.size && data[j] == 'm'.code.toByte()) {
                    val params = String(data, i + 2, j - i - 2, Charsets.US_ASCII).split(';').map { it.toIntOrNull() ?: 0 }
                    out.write(sgr(params, colors).toByteArray(Charsets.US_ASCII))
                    i = j + 1
                    continue
                }
            }
            out.write(data[i].toInt())
            i++
        }
        return out.toByteArray()
    }

    private sealed interface Col
    private data class Sys(val index: Int, val bright: Boolean) : Col
    private data class Indexed(val index: Int) : Col
    private data class Rgb(val rgb: Int) : Col

    /** One plugin code ([params] start with 0), with the colours Konsole shows. */
    internal fun sgr(params: List<Int>, colors: KonsoleColors): String {
        var bold = false
        var faint = false
        var reverse = false
        val keep = mutableListOf<Int>()
        var fg: Col? = null
        var bg: Col? = null
        var k = 0
        fun extended(): Col? {
            val kind = params.getOrNull(k + 1)
            return when {
                kind == 5 && k + 2 < params.size -> Indexed(params[k + 2]).also { k += 2 }
                kind == 2 && k + 4 < params.size -> Rgb(
                    (0xFF shl 24) or (params[k + 2].coerceIn(0, 255) shl 16) or (params[k + 3].coerceIn(0, 255) shl 8) or params[k + 4].coerceIn(0, 255),
                ).also { k += 4 }
                else -> null
            }
        }
        while (k < params.size) {
            when (val p = params[k]) {
                0 -> {}
                1 -> bold = true
                2 -> faint = true
                7 -> reverse = true
                in 30..37 -> fg = Sys(p - 30, false)
                in 90..97 -> fg = Sys(p - 90, true)
                in 40..47 -> bg = Sys(p - 40, false)
                in 100..107 -> bg = Sys(p - 100, true)
                38 -> fg = extended()
                48 -> bg = extended()
                else -> keep += p
            }
            k++
        }
        // Konsole's variant of the foreground: bold → intense, faint → faint (not both at once).
        val variant = if (bold && !faint) 1 else if (faint && !bold) 2 else 0
        val sb = StringBuilder("\u001b[0")
        if (bold) sb.append(";1")
        for (p in keep) sb.append(';').append(p)
        fun rgb(prefix: Int, c: Int) {
            sb.append(';').append(prefix).append(";2;").append((c shr 16) and 0xFF).append(';').append((c shr 8) and 0xFF).append(';').append(c and 0xFF)
        }
        when (val c = fg) {
            // A default foreground in a reversed cell is the default background.
            null -> if (reverse) rgb(38, colors.background[variant]) else if (variant != 0) rgb(38, colors.foreground[variant])
            // The plugin writes 90-97 for Konsole's intense variant, 30-37 for the normal and faint ones.
            is Sys -> rgb(38, colors.colors[c.index][if (c.bright) 1 else if (variant == 2) 2 else 0])
            is Indexed -> if (c.index < 16) rgb(38, colors.colors[c.index % 8][c.index / 8]) else sb.append(";38;5;").append(c.index)
            is Rgb -> rgb(38, c.rgb)
        }
        when (val c = bg) {
            null -> if (reverse) rgb(48, colors.foreground[0])
            is Sys -> rgb(48, colors.colors[c.index][if (c.bright) 1 else 0])
            is Indexed -> if (c.index < 16) rgb(48, colors.colors[c.index % 8][c.index / 8]) else sb.append(";48;5;").append(c.index)
            is Rgb -> rgb(48, c.rgb)
        }
        return sb.append('m').toString()
    }
}
