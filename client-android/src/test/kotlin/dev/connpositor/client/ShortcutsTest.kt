package dev.connpositor.client

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35]) // SDK 36 sandboxes need Java 21
class ShortcutsTest {
    @Test
    fun keyCombosParseToEvdevCodesInPressOrder() {
        assertArrayEquals(intArrayOf(29, 42, 20), KeyNames.parse("Ctrl+Shift+T"))
        assertArrayEquals(intArrayOf(56, 15), KeyNames.parse("alt + tab"))
        assertArrayEquals(intArrayOf(125, 17), KeyNames.parse("Meta+W"))
        assertArrayEquals(intArrayOf(194), KeyNames.parse("F24"))
        assertArrayEquals(intArrayOf(29, 13), KeyNames.parse("Ctrl+Plus"))
        assertArrayEquals(intArrayOf(103), KeyNames.parse("↑"))
        assertNull(KeyNames.parse("Ctrl+Nope"))
        assertNull(KeyNames.parse("Ctrl+"))
    }

    @Test
    fun actionSpecsAreValidated() {
        assertNotNull(Actions.describe("keys:Ctrl+C"))
        assertNotNull(Actions.describe("mod:Shift"))
        assertNotNull(Actions.describe("kde:kwin/Walk Through Windows"))
        assertNotNull(Actions.describe("app:org.kde.dolphin.desktop"))
        assertNotNull(Actions.describe("do:paste"))
        assertNull(Actions.describe("keys:Ctrl+"))
        assertNull(Actions.describe("mod:Hyper"))
        assertNull(Actions.describe("kde:kwin"))           // no shortcut name
        assertNull(Actions.describe("kde:../evil/Overview")) // not a component name
        assertNull(Actions.describe("do:format-disk"))
        assertNull(Actions.describe("Ctrl+C"))
    }

    @Test
    fun everyBuiltInButtonDoesSomething() {
        val all = Actions.PRESETS.flatMap { it.left + it.right } + Actions.CATALOG.flatMap { it.second }
        val broken = all.filter { Actions.describe(it.action) == null }
        assertEquals(emptyList<SideButton>(), broken)
        assertEquals(1, Actions.PRESETS.count { it.gamepad })
    }

    @Test
    fun configSurvivesSaveAndLoad() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val custom = SidebarPreset("Mine", listOf(SideButton("Ççğ", "keys:Ctrl+Shift+T")), listOf(SideButton("Dolphin", "app:org.kde.dolphin.desktop")))
        val config = SidebarConfig(SidebarMode.ALWAYS, Actions.PRESETS + custom, current = Actions.PRESETS.size, forwardController = false)
        config.save(context)
        assertEquals(config, SidebarConfig.load(context))
    }
}
