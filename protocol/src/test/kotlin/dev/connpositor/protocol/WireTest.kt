package dev.connpositor.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class WireTest {
    private val style = TermStyle("Hack", 10.5f, 0xFFFCFCFC.toInt(), 0xFF232627.toInt(), List(16) { it * 0x111111 }, 0.9f, true)
    private val window = WindowInfo(
        7, "org.kde.konsole", "~ — Konsole ✓", WindowKind.TERMINAL,
        Rect(10, 20, 800, 600), Rect(10, 48, 800, 572), false, true, 0.95f, 3, virtual = false,
    )

    private val samples: List<Message> = listOf(
        Message.Hello(PROTOCOL_VERSION, "laptop", Rect(0, 0, 2560, 1600), 1.25f),
        Message.WindowUpsert(window),
        Message.WindowRemoved(7),
        Message.VideoStarted(7, VideoCodec.HEVC, 2560, 96, 2560, 60),
        Message.VideoFrame(7, 123456789L, true, 1600, 972, byteArrayOf(0, 0, 0, 1, 0x40)),
        Message.VideoStopped(7, "closed"),
        Message.TermAttached(7, 120, 40, style),
        Message.TermOutput(7, "\u001b[32mçğ\r\n".toByteArray()),
        Message.TermClosed(7),
        Message.FilesListing(
            9, "/home/user",
            listOf(FileEntry("Documents", true, 0, 1700000000000, "folder-documents", "inode/directory", false)),
        ),
        Message.Thumbnail("/home/user/a.png", 256, byteArrayOf(1, 2, 3)),
        Message.WebOpen(11, "http://127.0.0.1:8000/"),
        Message.Error("nope"),
        Message.Pong(42),
        Message.ClientHello(PROTOCOL_VERSION, true, "Pixel", 2992, 1344, 2.6f, listOf(VideoCodec.H264, VideoCodec.AV1), 4, 96, 96, 1920, 1088, 2088960, 16, drawn = true),
        Message.Subscribe(7),
        Message.Unsubscribe(7),
        Message.WindowCommand(7, WindowAction.SET_GEOMETRY, Rect(1, 2, 3, 4)),
        Message.Pointer(7, PointerAction.SCROLL, 0.5f, 0.25f, 0x110, 0f, -1.5f),
        Message.Key(7, 30, true),
        Message.Text(7, "héllo"),
        Message.TermInput(7, byteArrayOf(0x1b, '['.code.toByte(), 'A'.code.toByte())),
        Message.TermResize(7, 100, 30),
        Message.FilesNavigate(9, "/tmp"),
        Message.FilesOpen(9, "/tmp/x.pdf"),
        Message.ThumbRequest("/tmp/x.pdf", 128),
        Message.RequestKeyframe(7),
        Message.NewTerminal(80, 24),
        Message.Ping(99),
        Message.Touch(7, 2, TouchAction.MOVE, 0.1f, 0.9f),
        Message.Icon("folder", 64, "image/svg+xml", "<svg/>".toByteArray()),
        Message.IconRequest("folder", 64),
        Message.Font("Hack", byteArrayOf(0, 1, 0, 0)),
        Message.FontRequest("Hack"),
        Message.Desktops(1, listOf("Desktop 1", "Masaüstü 2", "")),
        Message.SetDesktop(3),
        Message.Panel(listOf(AppEntry("org.kde.dolphin.desktop", "Dolphin", "File Manager", "system-file-manager", "files;")), true),
        Message.Apps(
            listOf(
                AppEntry("a.desktop", "A", "", "/opt/a.png", ""),
                AppEntry("org.kde.kate.desktop", "Kate", "Text Editor", "kate", "editor", listOf("Development", "Utilities")),
            ),
            listOf("org.kde.kate.desktop", "systemsettings.desktop"),
        ),
        Message.AppsRequest,
        Message.Launch("org.kde.konsole.desktop"),
        Message.ShowDesktop,
        Message.LauncherMenu,
        Message.ClientLog("wid=7 decoder start failed: NO_MEMORY"),
        Message.GlobalKey(56, true),
        Message.InvokeShortcut("kwin", "Walk Through Windows"),
        Message.ClipboardRequest(true),
        Message.ClipboardSet("çğü\nline 2", paste = true),
        Message.Gamepad(GamepadButtons.A or GamepadButtons.UP, -1f, 0.5f, 0f, 0f, 1f, 0.25f),
        Message.Tray(listOf(TrayItemInfo(":1.57/StatusNotifierItem", "Telegram", "Telegram\n3 unread", "/run/user/1000/t.png", TrayItemInfo.ATTENTION, false, true))),
        Message.TrayMenu(":1.57/StatusNotifierItem", 0, listOf(
            TrayMenuEntry(1, 0, "Open", "", TrayMenuEntry.NORMAL, false, true, false),
            TrayMenuEntry(2, 0, "", "", TrayMenuEntry.SEPARATOR, false, true, false),
            TrayMenuEntry(3, 0, "Mute", "audio-volume-muted", TrayMenuEntry.CHECK, true, false, true),
        )),
        Message.TrayActivate(":1.57/StatusNotifierItem", Message.TrayActivate.CONTEXT),
        Message.TrayMenuRequest(":1.57/StatusNotifierItem", 3),
        Message.TrayMenuClick(":1.57/StatusNotifierItem", 1),
        Message.ShellUpdate("audio", """{"volume":42,"muted":false,"name":"Speakers – Ayşe's"}"""),
        Message.ShellAction("audio", "setVolume", """{"volume":55}"""),
        Message.AudioFormat(48000, 2),
        Message.AudioData(ByteArray(3840) { (it % 251).toByte() }),
        Message.AudioStream(on = true, exclusive = false),
        Message.ScreenPointer(PointerAction.SCROLL, 0.25f, 0.75f, 0, 0.5f, -2f),
        Message.UsbShare(3, 0x1a86, 0xffff, 2, "USB Serial – CH340"),
        Message.UsbData(3, byteArrayOf(0, 0, 0, 1, -1)),
        Message.UsbClosed(3, "unplugged"),
        Message.UsbStatus(3, "/dev/ttyUSB0"),
        Message.Pen(7, 0.25f, 0.5f, 0.75f, -12f, 30f, Message.Pen.IN or Message.Pen.TIP or Message.Pen.BUTTON1),
        Message.ClipboardHistory(listOf("newest", "", "older"), copied = true),
        Message.Wallpaper(byteArrayOf(-1, -40, -1)),
        Message.DrawFrame(7, true, byteArrayOf(1, 0, 0, 0, 2)),
        Message.DrawFont("/usr/share/fonts/noto/NotoSans-Regular.ttf", byteArrayOf(0, 1, 0, 0)),
        Message.DrawFontRequest("/usr/share/fonts/noto/NotoSans-Regular.ttf"),
        Message.NotPaired("laptop"),
        Message.PairCommit("laptop", ByteArray(32) { it.toByte() }),
        Message.PairNonce(ByteArray(32) { (it * 3).toByte() }),
        Message.PairReveal(ByteArray(32) { (255 - it).toByte() }),
        Message.PairConfirm(true),
        Message.PairResult(false, "Rejected on the laptop"),
    )

    @Test
    fun clipboardSetWithoutText() {
        // "Just paste what the host has": no text travels.
        val m = Message.ClipboardSet(null, paste = true)
        assertEquals(m, Wire.decode(Wire.encode(m)))
    }

    @Test
    fun everyMessageRoundTrips() {
        for (msg in samples) assertEquals(msg, Wire.decode(Wire.encode(msg)))
    }

    @Test
    fun panelWindowKeepsItsLayer() {
        val panel = Message.WindowUpsert(
            WindowInfo(9, "plasmashell", "", WindowKind.VIDEO, Rect(0, 1380, 2560, 60), Rect(0, 1380, 2560, 60), false, false, 1f, 18, layer = WindowInfo.LAYER_PANEL),
        )
        assertEquals(panel, Wire.decode(Wire.encode(panel)))
    }

    @Test
    fun otherVersionsHelloStillDecodes() {
        // Another version's hello may be laid out differently (version 2 had a token string where
        // `pair` is now): the host must still read the version to tell the user what to update.
        val v2 = java.io.ByteArrayOutputStream().also { b ->
            java.io.DataOutputStream(b).run {
                writeInt(0); writeByte(64); writeInt(2)
                val token = "abcd-efgh".toByteArray(); writeInt(token.size); write(token)
                val name = "Old tablet".toByteArray(); writeInt(name.size); write(name)
                writeInt(1920); writeInt(1200)
            }
        }.toByteArray()
        val len = v2.size - 4
        v2[0] = (len ushr 24).toByte(); v2[1] = (len ushr 16).toByte(); v2[2] = (len ushr 8).toByte(); v2[3] = len.toByte()
        val hello = Wire.decode(v2) as Message.ClientHello
        assertEquals(2, hello.version)
    }

    @Test
    fun lyingCountIsRejectedBeforeAllocating() {
        // A tiny frame claiming a 60 MB string must fail fast (pre-authentication input).
        val frame = byteArrayOf(0, 0, 0, 5, 87, 0x03, 0x90.toByte(), 0, 0)
        val e = runCatching { Wire.decode(frame) }.exceptionOrNull()
        assertTrue(e is java.io.IOException)
    }

    @Test
    fun everyTypeIdIsCovered() {
        assertEquals(samples.size, samples.map { it.type }.toSet().size)
    }

    /** A newer peer's message type is skipped, and the stream goes on with the next message. */
    @Test
    fun unknownMessageTypesAreSkipped() {
        val unknown = byteArrayOf(0, 0, 0, 4, 250.toByte(), 1, 2, 3) // length 4: type 250 + 3 bytes
        val next = Wire.encode(Message.Ping(42))
        val reader = FrameReader(ByteArrayInputStream(unknown + next))
        assertEquals(Message.Unknown(250), reader.read())
        assertEquals(Message.Ping(42), reader.read())
        assertNull(reader.read())
    }

    @Test
    fun jsonRoundTrip() {
        val value = mapOf(
            "name" to "Hoparlör \"Ayşe\"\n\t\\ ı İ 🎵",
            "volume" to 42.5, "muted" to false, "none" to null,
            "streams" to listOf(mapOf("app" to "Firefox", "level" to 0.0), emptyMap<String, Any?>()),
        )
        assertEquals(value, Json.parse(Json.write(value)))
        assertEquals(mapOf("a" to listOf(1.0, -2.5, 3e2)), Json.parse(""" { "a" : [ 1 , -2.5 , 3e2 ] } """))
    }

    @Test
    fun streamReaderAndWriter() {
        val bytes = ByteArrayOutputStream()
        val writer = FrameWriter(bytes)
        samples.forEach { writer.write(it, flush = false) }
        writer.flush()
        val reader = FrameReader(ByteArrayInputStream(bytes.toByteArray()))
        for (msg in samples) assertEquals(msg, reader.read())
        assertNull(reader.read())
    }
}
