package dev.connpositor.host

import dev.connpositor.host.HostKeymap.Stroke
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class HostKeymapTest {
    @Test
    fun parsesXkbcliOutput() {
        // `xkbcli how-to-type --layout us,tr 304` (İ) and an AltGr character, abridged.
        val out = """
            keysym: Iabovedot (0x02a9)

            === Direct access ===

            KEYCODE  KEY NAME  LAYOUT   LAYOUT NAME          LEVEL#  MODIFIERS
            48       AC11      2        Turkish              2       [ Shift ]
            31       AD08      2        Turkish              4       [ Shift LevelThree ]
            31       AD08      3        Some Layout          2       [ Lock ]

            === Compose ===
            51       AB08      1        English (US)         1       [ ]
        """.trimIndent()
        assertEquals(
            listOf(Stroke(1, 40, shift = true, altGr = false), Stroke(1, 23, shift = true, altGr = true)),
            HostKeymap.parse(out),
        )
    }

    /** Against the real libxkbcommon: the Turkish letters of a US + Turkish setup like the laptop's. */
    @Test
    fun turkishLettersWithUsActive() {
        assumeTrue(java.io.File("/usr/bin/xkbcli").canExecute())
        val keymap = HostKeymap { error("not used") }
        val layouts = listOf("us" to "", "tr" to "")
        fun best(c: Char) = keymap.strokes(c.code, layouts, active = 0).first()
        assertEquals(Stroke(1, 23, shift = false, altGr = false), best('ı')) // Turkish I key
        assertEquals(Stroke(1, 40, shift = true, altGr = false), best('İ')) // Shift + the key right of Ş
        assertEquals(Stroke(1, 39, shift = false, altGr = false), best('ş'))
        assertEquals(Stroke(0, 3, shift = true, altGr = false), best('@')) // the active US layout first
        assertEquals(Stroke(0, 23, shift = false, altGr = false), best('i'))
        assertEquals(Stroke(1, 40, shift = false, altGr = false), keymap.strokes('i'.code, layouts, active = 1).first())
    }
}
