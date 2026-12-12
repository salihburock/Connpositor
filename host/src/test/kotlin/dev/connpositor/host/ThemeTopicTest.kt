package dev.connpositor.host

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class ThemeTopicTest {
    @Test
    fun layersLikeKde() {
        val home = Files.createTempDirectory("theme-home")
        val schemes = Files.createTempDirectory("schemes")
        Files.createDirectories(home.resolve(".config/kdedefaults"))
        Files.writeString(home.resolve(".config/kdedefaults/kdeglobals"), "[General]\nColorScheme=Test\nfont=Google Sans Flex,11,-1,5,500,0,0,0,0,0,0,0,0,0,0,1\n")
        Files.writeString(
            schemes.resolve("Test.colors"),
            "[Colors:Window]\nBackgroundNormal=32,35,38\nForegroundNormal=252,252,252\nDecorationFocus=61,174,233\n" +
                "[Colors:View]\nBackgroundNormal=20,22,24\n[Colors:Header]\nBackgroundNormal=41,44,48\n[Colors:Header][Inactive]\nBackgroundNormal=32,35,38\n",
        )
        // The user's own accent wins over the scheme's.
        Files.writeString(home.resolve(".config/kdeglobals"), "[Colors:Window]\nDecorationFocus=146,110,228\n[KDE]\nframeContrast=0.2\n")
        val t = ThemeTopic(home = home, schemeDirs = listOf(schemes)).read()
        assertEquals("#926EE4", t["accent"])
        assertEquals("#202326", t["window"])
        assertEquals("#292C30", t["header"])
        assertEquals("#202326", t["headerInactive"])
        assertEquals("#4C4E51", t["separator"]) // window mixed 20 % towards the text, as Breeze draws frames
        assertEquals("#1C1F22", t["menu"]) // window mixed 30 % towards view
        assertEquals("Google Sans Flex", t["font"])
        assertEquals(11.0, t["fontSize"])
    }

    @Test
    fun liveReadOnly() {
        val t = ThemeTopic().read()
        println("CHECK live theme: accent ${t["accent"]} window ${t["window"]} header ${t["header"]} font ${t["font"]} ${t["fontSize"]}")
    }
}
