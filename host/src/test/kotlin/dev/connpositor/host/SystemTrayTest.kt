package dev.connpositor.host

import org.junit.Assert.assertEquals
import org.junit.Test
import javax.imageio.ImageIO

class SystemTrayTest {
    @Test
    fun keysAndLabels() {
        assertEquals(":1.57" to "/org/ayatana/NotificationItem/telegram", SystemTray.split(":1.57/org/ayatana/NotificationItem/telegram"))
        assertEquals("org.kde.StatusNotifierItem-12-1" to "/StatusNotifierItem", SystemTray.split("org.kde.StatusNotifierItem-12-1"))
        assertEquals("Open", SystemTray.mnemonicless("_Open"))
        assertEquals("Save_as", SystemTray.mnemonicless("Save__as"))
        assertEquals("Quit", SystemTray.mnemonicless("Qu_it"))
    }

    @Test
    fun tooltipAsPlainText() {
        val tip = arrayOf("telegram", emptyList<Any>(), "Telegram", "3 unread<br/>from <b>Ali</b> &amp; Ayşe")
        assertEquals("Telegram\n3 unread\nfrom Ali & Ayşe", SystemTray.tooltip(tip))
        assertEquals("", SystemTray.tooltip(null))
    }

    @Test
    fun argbPicturesBecomePngs() {
        // 2x1: opaque red, half-transparent blue (ARGB, network byte order).
        val data = byteArrayOf(0xff.toByte(), 0xff.toByte(), 0, 0, 0x80.toByte(), 0, 0, 0xff.toByte())
        val img = ImageIO.read(SystemTray.argbPng(2, 1, data).inputStream())
        assertEquals(0xffff0000.toInt(), img.getRGB(0, 0))
        assertEquals(0x800000ff.toInt(), img.getRGB(1, 0))
    }

    @Test
    fun connpositorsOwnTrayIconIsNotShownToDevices() {
        val registered = listOf(":1.57/StatusNotifierItem", ":1.90/StatusNotifierItem", "org.kde.StatusNotifierItem-12-1")
        assertEquals(listOf(":1.57/StatusNotifierItem", "org.kde.StatusNotifierItem-12-1"), SystemTray.visible(registered, ":1.90"))
        assertEquals(registered, SystemTray.visible(registered, null))
    }
}
