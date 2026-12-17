package dev.connpositor.protocol

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Framing: `u32 length` (big-endian, counts type + payload), `u8 type`, payload.
 * Payload fields are written with [DataOutputStream] conventions (big-endian);
 * strings are `u32 length` + UTF-8 bytes, lists are `u32 count` + items.
 */
object Wire {
    const val MAX_FRAME = 64 * 1024 * 1024

    fun encode(msg: Message): ByteArray {
        val bytes = ByteArrayOutputStream(64)
        val out = DataOutputStream(bytes)
        out.writeInt(0) // length placeholder
        out.writeByte(msg.type)
        writePayload(out, msg)
        out.flush()
        val frame = bytes.toByteArray()
        val len = frame.size - 4
        frame[0] = (len ushr 24).toByte()
        frame[1] = (len ushr 16).toByte()
        frame[2] = (len ushr 8).toByte()
        frame[3] = len.toByte()
        return frame
    }

    /** Decode a single frame produced by [encode]. */
    fun decode(frame: ByteArray): Message {
        val input = DataInputStream(frame.inputStream())
        val len = input.readInt()
        require(len == frame.size - 4) { "length mismatch" }
        return decodeBody(input.readUnsignedByte(), input)
    }

    private fun writePayload(o: DataOutputStream, msg: Message) {
        when (msg) {
            is Message.Hello -> {
                o.writeInt(msg.version); o.str(msg.hostName); o.rect(msg.screen); o.writeFloat(msg.scale)
            }
            is Message.WindowUpsert -> o.window(msg.info)
            is Message.WindowRemoved -> o.writeInt(msg.wid)
            is Message.VideoStarted -> {
                o.writeInt(msg.wid); o.writeByte(msg.codec.ordinal); o.writeInt(msg.width); o.writeInt(msg.height)
                o.writeInt(msg.contentWidth); o.writeInt(msg.contentHeight)
            }
            is Message.VideoFrame -> {
                o.writeInt(msg.wid); o.writeLong(msg.ptsUs); o.writeBoolean(msg.keyframe)
                o.writeInt(msg.width); o.writeInt(msg.height); o.bytes(msg.data)
            }
            is Message.VideoStopped -> { o.writeInt(msg.wid); o.str(msg.reason) }
            is Message.TermAttached -> {
                o.writeInt(msg.wid); o.writeInt(msg.cols); o.writeInt(msg.rows); o.termStyle(msg.style)
            }
            is Message.TermOutput -> { o.writeInt(msg.wid); o.bytes(msg.data) }
            is Message.TermClosed -> o.writeInt(msg.wid)
            is Message.FilesListing -> {
                o.writeInt(msg.wid); o.str(msg.path); o.writeInt(msg.entries.size)
                msg.entries.forEach { o.fileEntry(it) }
            }
            is Message.Thumbnail -> { o.str(msg.path); o.writeInt(msg.size); o.bytes(msg.data) }
            is Message.WebOpen -> { o.writeInt(msg.wid); o.str(msg.url) }
            is Message.Error -> o.str(msg.message)
            is Message.Pong -> o.writeLong(msg.timestampUs)
            is Message.Icon -> { o.str(msg.name); o.writeInt(msg.size); o.str(msg.mime); o.bytes(msg.data) }
            is Message.Font -> { o.str(msg.family); o.bytes(msg.data) }

            is Message.ClientHello -> {
                o.writeInt(msg.version); o.writeBoolean(msg.pair); o.str(msg.deviceName); o.writeInt(msg.widthPx); o.writeInt(msg.heightPx)
                o.writeFloat(msg.density); o.writeInt(msg.codecs.size); msg.codecs.forEach { o.writeByte(it.ordinal) }
                o.writeInt(msg.maxDecoders); o.writeInt(msg.minVideoWidth); o.writeInt(msg.minVideoHeight)
                o.writeInt(msg.maxVideoWidth); o.writeInt(msg.maxVideoHeight); o.writeInt(msg.maxVideoPixels); o.writeInt(msg.videoAlign)
                o.writeBoolean(msg.drawn)
            }
            is Message.Subscribe -> o.writeInt(msg.wid)
            is Message.Unsubscribe -> o.writeInt(msg.wid)
            is Message.WindowCommand -> { o.writeInt(msg.wid); o.writeByte(msg.action.ordinal); o.rect(msg.rect) }
            is Message.Pointer -> {
                o.writeInt(msg.wid); o.writeByte(msg.action.ordinal); o.writeFloat(msg.x); o.writeFloat(msg.y)
                o.writeInt(msg.button); o.writeFloat(msg.scrollX); o.writeFloat(msg.scrollY)
            }
            is Message.Key -> { o.writeInt(msg.wid); o.writeInt(msg.code); o.writeBoolean(msg.down) }
            is Message.Text -> { o.writeInt(msg.wid); o.str(msg.text) }
            is Message.TermInput -> { o.writeInt(msg.wid); o.bytes(msg.data) }
            is Message.TermResize -> { o.writeInt(msg.wid); o.writeInt(msg.cols); o.writeInt(msg.rows) }
            is Message.FilesNavigate -> { o.writeInt(msg.wid); o.str(msg.path) }
            is Message.FilesOpen -> { o.writeInt(msg.wid); o.str(msg.path) }
            is Message.ThumbRequest -> { o.str(msg.path); o.writeInt(msg.size) }
            is Message.RequestKeyframe -> o.writeInt(msg.wid)
            is Message.NewTerminal -> { o.writeInt(msg.cols); o.writeInt(msg.rows) }
            is Message.Ping -> o.writeLong(msg.timestampUs)
            is Message.Touch -> {
                o.writeInt(msg.wid); o.writeInt(msg.pointerId); o.writeByte(msg.action.ordinal)
                o.writeFloat(msg.x); o.writeFloat(msg.y)
            }
            is Message.IconRequest -> { o.str(msg.name); o.writeInt(msg.size) }
            is Message.FontRequest -> o.str(msg.family)
            is Message.Desktops -> { o.writeInt(msg.current); o.writeInt(msg.names.size); msg.names.forEach { o.str(it) } }
            is Message.SetDesktop -> o.writeInt(msg.index)
            is Message.Panel -> { o.writeInt(msg.launchers.size); msg.launchers.forEach { o.app(it) }; o.writeBoolean(msg.clockSeconds) }
            is Message.Apps -> {
                o.writeInt(msg.apps.size); msg.apps.forEach { o.app(it) }
                o.writeInt(msg.favorites.size); msg.favorites.forEach { o.str(it) }
            }
            is Message.AppsRequest -> {}
            is Message.Launch -> o.str(msg.appId)
            is Message.ShowDesktop -> {}
            is Message.LauncherMenu -> {}
            is Message.ClientLog -> o.str(msg.text)
            is Message.GlobalKey -> { o.writeInt(msg.code); o.writeBoolean(msg.down) }
            is Message.InvokeShortcut -> { o.str(msg.component); o.str(msg.name) }
            is Message.ClipboardRequest -> o.writeBoolean(msg.copyFirst)
            is Message.ClipboardSet -> {
                o.writeBoolean(msg.text != null); msg.text?.let { o.str(it) }; o.writeBoolean(msg.paste)
            }
            is Message.Tray -> {
                o.writeInt(msg.items.size)
                for (t in msg.items) {
                    o.str(t.key); o.str(t.title); o.str(t.tooltip); o.str(t.icon); o.writeByte(t.status)
                    o.writeBoolean(t.itemIsMenu); o.writeBoolean(t.hasMenu)
                }
            }
            is Message.TrayMenu -> {
                o.str(msg.key); o.writeInt(msg.parent); o.writeInt(msg.entries.size)
                for (e in msg.entries) {
                    o.writeInt(e.id); o.writeInt(e.parent); o.str(e.label); o.str(e.icon); o.writeByte(e.kind)
                    o.writeBoolean(e.checked); o.writeBoolean(e.enabled); o.writeBoolean(e.submenu)
                }
            }
            is Message.TrayActivate -> { o.str(msg.key); o.writeByte(msg.action) }
            is Message.TrayMenuRequest -> { o.str(msg.key); o.writeInt(msg.parent) }
            is Message.TrayMenuClick -> { o.str(msg.key); o.writeInt(msg.id) }
            is Message.ShellUpdate -> { o.str(msg.topic); o.str(msg.json) }
            is Message.AudioFormat -> { o.writeInt(msg.sampleRate); o.writeByte(msg.channels) }
            is Message.AudioData -> o.bytes(msg.data)
            is Message.AudioStream -> { o.writeBoolean(msg.on); o.writeBoolean(msg.exclusive) }
            is Message.ScreenPointer -> {
                o.writeByte(msg.action.ordinal); o.writeFloat(msg.x); o.writeFloat(msg.y); o.writeInt(msg.button)
                o.writeFloat(msg.scrollX); o.writeFloat(msg.scrollY)
            }
            is Message.ShellAction -> { o.str(msg.topic); o.str(msg.action); o.str(msg.json) }
            is Message.UsbShare -> { o.writeInt(msg.id); o.writeShort(msg.vendorId); o.writeShort(msg.productId); o.writeByte(msg.speed); o.str(msg.name) }
            is Message.UsbData -> { o.writeInt(msg.id); o.bytes(msg.data) }
            is Message.UsbClosed -> { o.writeInt(msg.id); o.str(msg.reason) }
            is Message.UsbStatus -> { o.writeInt(msg.id); o.str(msg.text) }
            is Message.Unknown -> throw IOException("cannot send a message of unknown type ${msg.type}")
            is Message.Pen -> {
                o.writeInt(msg.wid); o.writeFloat(msg.x); o.writeFloat(msg.y); o.writeFloat(msg.pressure)
                o.writeFloat(msg.tiltX); o.writeFloat(msg.tiltY); o.writeByte(msg.flags)
            }
            is Message.Gamepad -> {
                o.writeInt(msg.buttons)
                o.writeFloat(msg.lx); o.writeFloat(msg.ly); o.writeFloat(msg.rx); o.writeFloat(msg.ry)
                o.writeFloat(msg.lt); o.writeFloat(msg.rt)
            }
            is Message.ClipboardHistory -> { o.writeInt(msg.items.size); msg.items.forEach { o.str(it) }; o.writeBoolean(msg.copied) }
            is Message.Wallpaper -> o.bytes(msg.data)
            is Message.DrawFrame -> { o.writeInt(msg.wid); o.writeBoolean(msg.full); o.bytes(msg.data) }
            is Message.DrawFont -> { o.str(msg.path); o.bytes(msg.data) }
            is Message.DrawFontRequest -> o.str(msg.path)
            is Message.NotPaired -> o.str(msg.hostName)
            is Message.PairCommit -> { o.str(msg.hostName); o.bytes(msg.commitment) }
            is Message.PairNonce -> o.bytes(msg.nonce)
            is Message.PairReveal -> o.bytes(msg.nonce)
            is Message.PairConfirm -> o.writeBoolean(msg.accepted)
            is Message.PairResult -> { o.writeBoolean(msg.accepted); o.str(msg.message) }
        }
    }

    fun decodeBody(type: Int, i: DataInputStream): Message = when (type) {
        1 -> Message.Hello(i.readInt(), i.str(), i.rect(), i.readFloat())
        2 -> Message.WindowUpsert(i.window())
        3 -> Message.WindowRemoved(i.readInt())
        4 -> Message.VideoStarted(i.readInt(), VideoCodec.entries[i.readUnsignedByte()], i.readInt(), i.readInt(), i.readInt(), i.readInt())
        5 -> Message.VideoFrame(i.readInt(), i.readLong(), i.readBoolean(), i.readInt(), i.readInt(), i.bytes())
        6 -> Message.VideoStopped(i.readInt(), i.str())
        7 -> Message.TermAttached(i.readInt(), i.readInt(), i.readInt(), i.termStyle())
        8 -> Message.TermOutput(i.readInt(), i.bytes())
        9 -> Message.TermClosed(i.readInt())
        10 -> Message.FilesListing(i.readInt(), i.str(), List(i.count()) { i.fileEntry() })
        11 -> Message.Thumbnail(i.str(), i.readInt(), i.bytes())
        12 -> Message.WebOpen(i.readInt(), i.str())
        13 -> Message.Error(i.str())
        14 -> Message.Pong(i.readLong())
        15 -> Message.Icon(i.str(), i.readInt(), i.str(), i.bytes())
        16 -> Message.Font(i.str(), i.bytes())

        64 -> {
            val version = i.readInt()
            // Another version may lay the rest out differently: keep only the version, so the
            // host can tell that client what to update.
            if (version != PROTOCOL_VERSION) Message.ClientHello(version, false, "", 0, 0, 1f, emptyList(), 0)
            else Message.ClientHello(
                version, i.readBoolean(), i.str(), i.readInt(), i.readInt(), i.readFloat(),
                List(i.count()) { VideoCodec.entries[i.readUnsignedByte()] }, i.readInt(), i.readInt(), i.readInt(),
                i.intOr(0), i.intOr(0), i.intOr(0), i.intOr(2), i.available() > 0 && i.readBoolean(),
            )
        }
        22 -> Message.NotPaired(i.str())
        23 -> Message.PairCommit(i.str(), i.bytes())
        93 -> Message.PairNonce(i.bytes())
        24 -> Message.PairReveal(i.bytes())
        94 -> Message.PairConfirm(i.readBoolean())
        25 -> Message.PairResult(i.readBoolean(), i.str())
        65 -> Message.Subscribe(i.readInt())
        66 -> Message.Unsubscribe(i.readInt())
        67 -> Message.WindowCommand(i.readInt(), WindowAction.entries[i.readUnsignedByte()], i.rect())
        68 -> Message.Pointer(
            i.readInt(), PointerAction.entries[i.readUnsignedByte()], i.readFloat(), i.readFloat(),
            i.readInt(), i.readFloat(), i.readFloat(),
        )
        69 -> Message.Key(i.readInt(), i.readInt(), i.readBoolean())
        70 -> Message.Text(i.readInt(), i.str())
        71 -> Message.TermInput(i.readInt(), i.bytes())
        72 -> Message.TermResize(i.readInt(), i.readInt(), i.readInt())
        73 -> Message.FilesNavigate(i.readInt(), i.str())
        74 -> Message.FilesOpen(i.readInt(), i.str())
        75 -> Message.ThumbRequest(i.str(), i.readInt())
        76 -> Message.RequestKeyframe(i.readInt())
        77 -> Message.NewTerminal(i.readInt(), i.readInt())
        78 -> Message.Ping(i.readLong())
        79 -> Message.Touch(i.readInt(), i.readInt(), TouchAction.entries[i.readUnsignedByte()], i.readFloat(), i.readFloat())
        80 -> Message.IconRequest(i.str(), i.readInt())
        81 -> Message.FontRequest(i.str())
        17 -> Message.Desktops(i.readInt(), List(i.count()) { i.str() })
        82 -> Message.SetDesktop(i.readInt())
        18 -> Message.Panel(List(i.count()) { i.app() }, i.readBoolean())
        19 -> Message.Apps(List(i.count()) { i.app() }, List(i.count()) { i.str() })
        83 -> Message.AppsRequest
        84 -> Message.Launch(i.str())
        85 -> Message.ShowDesktop
        86 -> Message.LauncherMenu
        87 -> Message.ClientLog(i.str())
        88 -> Message.GlobalKey(i.readInt(), i.readBoolean())
        89 -> Message.InvokeShortcut(i.str(), i.str())
        90 -> Message.ClipboardRequest(i.readBoolean())
        91 -> Message.ClipboardSet(if (i.readBoolean()) i.str() else null, i.readBoolean())
        92 -> Message.Gamepad(i.readInt(), i.readFloat(), i.readFloat(), i.readFloat(), i.readFloat(), i.readFloat(), i.readFloat())
        21 -> Message.ClipboardHistory(List(i.count()) { i.str() }, i.readBoolean())
        20 -> Message.Wallpaper(i.bytes())
        26 -> Message.DrawFrame(i.readInt(), i.readBoolean(), i.bytes())
        27 -> Message.DrawFont(i.str(), i.bytes())
        95 -> Message.DrawFontRequest(i.str())
        28 -> Message.Tray(List(i.count()) {
            TrayItemInfo(i.str(), i.str(), i.str(), i.str(), i.readUnsignedByte(), i.readBoolean(), i.readBoolean())
        })
        29 -> Message.TrayMenu(i.str(), i.readInt(), List(i.count()) {
            TrayMenuEntry(i.readInt(), i.readInt(), i.str(), i.str(), i.readUnsignedByte(), i.readBoolean(), i.readBoolean(), i.readBoolean())
        })
        30 -> Message.ShellUpdate(i.str(), i.str())
        31 -> Message.AudioFormat(i.readInt(), i.readUnsignedByte())
        32 -> Message.AudioData(i.bytes())
        101 -> Message.AudioStream(i.readBoolean(), i.readBoolean())
        102 -> Message.ScreenPointer(PointerAction.entries[i.readUnsignedByte()], i.readFloat(), i.readFloat(), i.readInt(), i.readFloat(), i.readFloat())
        100 -> Message.ShellAction(i.str(), i.str(), i.str())
        103 -> Message.UsbShare(i.readInt(), i.readUnsignedShort(), i.readUnsignedShort(), i.readUnsignedByte(), i.str())
        104 -> Message.UsbData(i.readInt(), i.bytes())
        105 -> Message.UsbClosed(i.readInt(), i.str())
        106 -> Message.UsbStatus(i.readInt(), i.str())
        97 -> Message.TrayActivate(i.str(), i.readUnsignedByte())
        98 -> Message.TrayMenuRequest(i.str(), i.readInt())
        99 -> Message.TrayMenuClick(i.str(), i.readInt())
        96 -> Message.Pen(i.readInt(), i.readFloat(), i.readFloat(), i.readFloat(), i.readFloat(), i.readFloat(), i.readUnsignedByte())
        else -> Message.Unknown(type)
    }

    // ------------------------------------------------------------ field helpers

    /** The next int, or [default] at the end of the body (fields added in later versions). */
    private fun DataInputStream.intOr(default: Int): Int = if (available() >= 4) readInt() else default

    private fun DataOutputStream.str(s: String) = bytes(s.toByteArray(Charsets.UTF_8))
    private fun DataOutputStream.bytes(b: ByteArray) { writeInt(b.size); write(b) }
    private fun DataOutputStream.rect(r: Rect) { writeInt(r.x); writeInt(r.y); writeInt(r.w); writeInt(r.h) }

    private fun DataOutputStream.window(w: WindowInfo) {
        writeInt(w.wid); str(w.appClass); str(w.title); writeByte(w.kind.ordinal)
        rect(w.frame); rect(w.client); writeBoolean(w.minimized); writeBoolean(w.active)
        writeFloat(w.opacity); writeInt(w.stack); writeBoolean(w.virtual); str(w.icon); str(w.appId); writeByte(w.layer)
    }

    private fun DataOutputStream.app(a: AppEntry) {
        str(a.id); str(a.name); str(a.genericName); str(a.icon); str(a.keywords)
        writeInt(a.categories.size); a.categories.forEach { str(it) }
    }

    private fun DataInputStream.app() =
        AppEntry(id = str(), name = str(), genericName = str(), icon = str(), keywords = str(), categories = List(count()) { str() })

    private fun DataOutputStream.termStyle(s: TermStyle) {
        str(s.fontFamily); writeFloat(s.fontSizePt); writeInt(s.foreground); writeInt(s.background)
        s.palette.forEach { writeInt(it) }
        writeFloat(s.opacity); writeBoolean(s.blur)
    }

    private fun DataOutputStream.fileEntry(e: FileEntry) {
        str(e.name); writeBoolean(e.isDir); writeLong(e.size); writeLong(e.mtime)
        str(e.iconName); str(e.mime); writeBoolean(e.thumbnailable)
    }

    private fun DataInputStream.count(): Int {
        val n = readInt()
        // Every item takes at least one byte, so a count beyond what is left is a lie (and would
        // make us allocate it before failing).
        if (n < 0 || n > available()) throw IOException("bad count $n")
        return n
    }

    private fun DataInputStream.bytes(): ByteArray = ByteArray(count()).also { readFully(it) }
    private fun DataInputStream.str(): String = String(bytes(), Charsets.UTF_8)
    private fun DataInputStream.rect() = Rect(readInt(), readInt(), readInt(), readInt())

    private fun DataInputStream.window() = WindowInfo(
        wid = readInt(), appClass = str(), title = str(), kind = WindowKind.entries[readUnsignedByte()],
        frame = rect(), client = rect(), minimized = readBoolean(), active = readBoolean(),
        opacity = readFloat(), stack = readInt(), virtual = readBoolean(), icon = str(), appId = str(), layer = readUnsignedByte(),
    )

    private fun DataInputStream.termStyle() = TermStyle(
        fontFamily = str(), fontSizePt = readFloat(), foreground = readInt(), background = readInt(),
        palette = List(16) { readInt() }, opacity = readFloat(), blur = readBoolean(),
    )

    private fun DataInputStream.fileEntry() = FileEntry(
        name = str(), isDir = readBoolean(), size = readLong(), mtime = readLong(),
        iconName = str(), mime = str(), thumbnailable = readBoolean(),
    )
}

/** Reads frames from a stream; not thread-safe (use from one reader thread). */
class FrameReader(stream: InputStream, @Volatile var maxFrame: Int = Wire.MAX_FRAME) {
    private val input = DataInputStream(stream.buffered(64 * 1024))

    /** Returns the next message, or null at a clean end of stream. */
    fun read(): Message? {
        val len = try {
            input.readInt()
        } catch (_: EOFException) {
            return null
        }
        if (len < 1 || len > maxFrame) throw IOException("bad frame length $len")
        val body = ByteArray(len)
        input.readFully(body)
        val data = DataInputStream(body.inputStream())
        return Wire.decodeBody(data.readUnsignedByte(), data)
    }
}

/** Writes frames to a stream; thread-safe. */
class FrameWriter(stream: OutputStream) {
    private val out = stream.buffered(64 * 1024)

    fun write(msg: Message, flush: Boolean = true) {
        val frame = Wire.encode(msg)
        synchronized(this) {
            out.write(frame)
            if (flush) out.flush()
        }
    }

    fun flush() = synchronized(this) { out.flush() }
}
