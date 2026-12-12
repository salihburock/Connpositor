package dev.connpositor.client

import dev.connpositor.protocol.AppEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class LauncherSearchTest {
    private val apps = listOf(
        AppEntry("org.kde.konsole.desktop", "Konsole", "Terminal", "utilities-terminal", "shell;prompt;System;TerminalEmulator"),
        AppEntry("org.kde.kate.desktop", "Kate", "Advanced Text Editor", "kate", "Utility;TextEditor"),
        AppEntry("code.desktop", "Visual Studio Code", "Text Editor", "vscode", "Development;IDE"),
        AppEntry("org.kde.dolphin.desktop", "Dolphin", "File Manager", "system-file-manager", "files;System"),
    )

    private fun names(q: String) = searchApps(apps, q).map { it.name }

    @Test
    fun namesStartingWithTheQueryComeFirst() {
        assertEquals(listOf("Kate", "Konsole"), names("k").take(2))
        assertEquals(listOf("Kate", "Visual Studio Code"), names("text editor"))
        assertEquals(listOf("Konsole"), names("terminal"))
        assertEquals(listOf("Dolphin", "Konsole"), names("system"))
        assertEquals(emptyList<String>(), names("  "))
    }
}
