package dev.connpositor.client

import dev.connpositor.protocol.AppEntry
import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.WindowInfo
import dev.connpositor.protocol.WindowKind
import org.junit.Assert.assertEquals
import org.junit.Test

class TaskGroupsTest {
    private fun win(wid: Int, cls: String, appId: String) =
        WindowInfo(wid, cls, "w$wid", WindowKind.VIDEO, Rect.EMPTY, Rect.EMPTY, false, false, 1f, wid, icon = cls, appId = appId)

    private fun app(id: String) = AppEntry(id, id.removeSuffix(".desktop"), "", "icon-$id", "")

    @Test
    fun pinnedLaunchersFirstThenRunningAppsGroupedInOrder() {
        val launchers = listOf(app("org.kde.dolphin.desktop"), app("google-chrome.desktop"), app("org.kde.konsole.desktop"))
        val windows = listOf(
            win(5, "org.kde.konsole", "org.kde.konsole.desktop"),
            win(3, "vlc", "vlc.desktop"),
            win(7, "org.kde.konsole", "org.kde.konsole.desktop"),
            win(9, "mystery", ""),
            win(11, "plasmashell", "").copy(layer = WindowInfo.LAYER_PANEL),
            win(12, "plasmashell", "").copy(layer = WindowInfo.LAYER_POPUP),
        )
        val groups = taskGroups(windows, launchers)
        assertEquals(
            listOf("org.kde.dolphin.desktop", "google-chrome.desktop", "org.kde.konsole.desktop", "vlc.desktop", "mystery"),
            groups.map { it.key },
        )
        assertEquals(listOf(5, 7), groups[2].windows.map { it.wid })
        assertEquals(emptyList<Int>(), groups[0].windows.map { it.wid })
        assertEquals("icon-org.kde.dolphin.desktop", groups[0].icon)
    }
}
