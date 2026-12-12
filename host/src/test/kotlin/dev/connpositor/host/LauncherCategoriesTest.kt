package dev.connpositor.host

import org.junit.Assert.assertEquals
import org.junit.Test

class LauncherCategoriesTest {
    private fun of(categories: String) = Applications.launcherCategories(categories.split(';').filter { it.isNotBlank() }.toSet())

    // As plasma-applications.menu files them.
    @Test
    fun submenusOfPlasmasLauncher() {
        assertEquals(listOf("Utilities"), of("Qt;KDE;Utility;TextEditor;")) // Kate
        assertEquals(listOf("Development", "Utilities"), of("Utility;TextEditor;Development;IDE;")) // VS Code
        assertEquals(listOf("Internet"), of("Network;WebBrowser;")) // a browser
        assertEquals(listOf("System"), of("Qt;KDE;System;TerminalEmulator;")) // Konsole
        assertEquals(listOf("System"), of("Qt;KDE;Settings;")) // System Settings
        assertEquals(listOf("Graphics", "Office"), of("Qt;KDE;Graphics;Office;Viewer;")) // Okular
        assertEquals(listOf("Multimedia"), of("Audio;Player;")) // Audio implies AudioVideo
        assertEquals(listOf("Science & Math"), of("Science;Math;")) // MATLAB-like
        assertEquals(listOf("Education"), of("Education;Science;Math;")) // Education apps stay there
        assertEquals(listOf("Games"), of("Game;")) // Steam
        assertEquals(listOf("Lost & Found"), of("Qt;"))
    }
}
