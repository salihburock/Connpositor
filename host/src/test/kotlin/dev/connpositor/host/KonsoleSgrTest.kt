package dev.connpositor.host

import org.junit.Assert.assertEquals
import org.junit.Test

/** The Konsole plugin's colour codes, made to show on the device what Konsole shows. */
class KonsoleSgrTest {
    // A scheme like Breeze as configured on the laptop: bold default text is blue.
    private val colors = KonsoleColors.from(
        mapOf(
            "Foreground" to mapOf("Color" to "252,252,252"),
            "ForegroundIntense" to mapOf("Color" to "61,174,233"),
            "ForegroundFaint" to mapOf("Color" to "239,240,241"),
            "Background" to mapOf("Color" to "35,38,39"),
            "Color4" to mapOf("Color" to "29,153,243"),
            "Color4Intense" to mapOf("Color" to "61,174,233"),
            "Color4Faint" to mapOf("Color" to "27,102,143"),
            "Color7" to mapOf("Color" to "252,252,252"),
            "Color7Faint" to mapOf("Color" to "99,104,109"),
        ),
    )

    private fun r(s: String) = String(KonsoleSgr.resolve(s.toByteArray(), colors))

    @Test
    fun boldDefaultTextGetsTheIntenseForeground() {
        assertEquals("\u001b[0;1;38;2;61;174;233mBold", r("\u001b[0;1mBold"))
    }

    @Test
    fun faintTextUsesTheFaintColourWithoutDimmingAgain() {
        assertEquals("\u001b[0;38;2;99;104;109mdim", r("\u001b[0;2;37mdim"))
        assertEquals("\u001b[0;38;2;239;240;241mdim", r("\u001b[0;2mdim"))
        // Bold and faint together: neither variant (as in Konsole).
        assertEquals("\u001b[0;1;38;2;29;153;243mx", r("\u001b[0;1;2;34mx"))
    }

    @Test
    fun systemColoursComeFromTheScheme() {
        assertEquals("\u001b[0;1;38;2;61;174;233mx", r("\u001b[0;1;94mx"))
        assertEquals("\u001b[0;38;2;29;153;243;48;2;61;174;233mx", r("\u001b[0;34;104mx"))
        assertEquals("\u001b[0;38;2;61;174;233mx", r("\u001b[0;38;5;12mx"))
    }

    @Test
    fun reversedCellsAreNotSwappedTwice() {
        // Default colours, reversed: background-coloured text on the foreground colour.
        assertEquals("\u001b[0;38;2;35;38;39;48;2;252;252;252mx", r("\u001b[0;7mx"))
        // ESC[7;34m in the program: Konsole stored text = default background, cell = blue.
        assertEquals("\u001b[0;38;2;35;38;39;48;2;29;153;243mx", r("\u001b[0;7;44mx"))
    }

    @Test
    fun everythingElsePassesThrough() {
        assertEquals("\u001b[0m", r("\u001b[0m"))
        assertEquals("\u001b[0;3;4;38;2;248;248;242m", r("\u001b[0;3;4;38;2;248;248;242m"))
        assertEquals("\u001b[0;38;5;200m", r("\u001b[0;38;5;200m"))
        val other = "\u001b[2J\u001b[?25h\u001b[12G\u001b[3;1Hçığ ⏺ text\u001b]0;t\u0007"
        assertEquals(other, r(other))
        // A code cut off at the end of a chunk is left alone.
        assertEquals("ab\u001b[0;1", r("ab\u001b[0;1"))
    }

    @Test
    fun missingSchemeEntriesFallBackToBreeze() {
        val breeze = KonsoleColors.BREEZE
        assertEquals(0xFFFCFCFC.toInt(), breeze.foreground[0])
        assertEquals(0xFF1D99F3.toInt(), breeze.colors[4][0])
        assertEquals(0xFF3DAEE9.toInt(), breeze.colors[4][1])
        assertEquals(breeze.colors[4][0], breeze.colors[4][2]) // no faint entry: the normal colour
    }
}
