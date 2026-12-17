package dev.connpositor.protocol

/**
 * Every message on the wire. Host → client messages use type ids 1..63,
 * client → host messages 64..127. `wid` is the host-assigned window id.
 */
sealed interface Message {
    val type: Int

    /** A message of a type this side does not know (a newer peer's): skipped. */
    data class Unknown(override val type: Int) : Message

    // ------------------------------------------------------------ host -> client

    data class Hello(val version: Int, val hostName: String, val screen: Rect, val scale: Float) : Message {
        override val type get() = 1
    }

    /** A window appeared or any of its properties changed. */
    data class WindowUpsert(val info: WindowInfo) : Message {
        override val type get() = 2
    }

    data class WindowRemoved(val wid: Int) : Message {
        override val type get() = 3
    }

    /** A video stream started or changed size; the next frame is a keyframe. */
    data class VideoStarted(
        val wid: Int,
        val codec: VideoCodec,
        /** Coded picture size. */
        val width: Int,
        val height: Int,
        /**
         * The window's part of the picture (top-left). Smaller than the picture when the window is
         * smaller than the client's decoder accepts (e.g. a 60 px high panel): the rest is padding.
         */
        val contentWidth: Int = width,
        val contentHeight: Int = height,
    ) : Message {
        override val type get() = 4
    }

    /** One encoded access unit (Annex B for H.264/HEVC, OBU stream for AV1). */
    class VideoFrame(
        val wid: Int,
        val ptsUs: Long,
        val keyframe: Boolean,
        val width: Int,
        val height: Int,
        val data: ByteArray,
    ) : Message {
        override val type get() = 5
        override fun equals(other: Any?) = other is VideoFrame && wid == other.wid && ptsUs == other.ptsUs &&
            keyframe == other.keyframe && width == other.width && height == other.height && data.contentEquals(other.data)
        override fun hashCode() = 31 * wid + ptsUs.hashCode()
    }

    data class VideoStopped(val wid: Int, val reason: String) : Message {
        override val type get() = 6
    }

    data class TermAttached(val wid: Int, val cols: Int, val rows: Int, val style: TermStyle) : Message {
        override val type get() = 7
    }

    /** Raw VT bytes for the terminal (first one after [TermAttached] is the screen snapshot). */
    class TermOutput(val wid: Int, val data: ByteArray) : Message {
        override val type get() = 8
        override fun equals(other: Any?) = other is TermOutput && wid == other.wid && data.contentEquals(other.data)
        override fun hashCode() = 31 * wid + data.contentHashCode()
    }

    data class TermClosed(val wid: Int) : Message {
        override val type get() = 9
    }

    data class FilesListing(val wid: Int, val path: String, val entries: List<FileEntry>) : Message {
        override val type get() = 10
    }

    /** Thumbnail bytes (PNG/JPEG) for a [ThumbRequest]; empty data means "none available". */
    class Thumbnail(val path: String, val size: Int, val data: ByteArray) : Message {
        override val type get() = 11
        override fun equals(other: Any?) = other is Thumbnail && path == other.path && size == other.size &&
            data.contentEquals(other.data)
        override fun hashCode() = path.hashCode()
    }

    data class WebOpen(val wid: Int, val url: String) : Message {
        override val type get() = 12
    }

    data class Error(val message: String) : Message {
        override val type get() = 13
    }

    data class Pong(val timestampUs: Long) : Message {
        override val type get() = 14
    }

    /** Icon for an [IconRequest]: SVG (`image/svg+xml`) or PNG data; empty data means not found. */
    class Icon(val name: String, val size: Int, val mime: String, val data: ByteArray) : Message {
        override val type get() = 15
        override fun equals(other: Any?) = other is Icon && name == other.name && size == other.size &&
            mime == other.mime && data.contentEquals(other.data)
        override fun hashCode() = name.hashCode() * 31 + size
    }

    /** Font file (TTF/OTF) for a [FontRequest]; empty data means not found. */
    class Font(val family: String, val data: ByteArray) : Message {
        override val type get() = 16
        override fun equals(other: Any?) = other is Font && family == other.family && data.contentEquals(other.data)
        override fun hashCode() = family.hashCode()
    }

    /** The host's virtual desktops (in KWin's order) and which one is shown; sent on every change. */
    data class Desktops(val current: Int, val names: List<String>) : Message {
        override val type get() = 17
    }

    /** What the host's Plasma panel shows: the task manager's pinned launchers, clock settings. */
    data class Panel(val launchers: List<AppEntry>, val clockSeconds: Boolean) : Message {
        override val type get() = 18
    }

    /** The desktop wallpaper as an image (JPEG/PNG), sized for the client; shown behind the windows. */
    class Wallpaper(val data: ByteArray) : Message {
        override val type get() = 20
        override fun equals(other: Any?) = other is Wallpaper && data.contentEquals(other.data)
        override fun hashCode() = data.contentHashCode()
    }

    /**
     * Installed applications, for the launcher (answer to [AppsRequest]), and the ids of the
     * launcher's favorites in their order.
     */
    data class Apps(val apps: List<AppEntry>, val favorites: List<String> = emptyList()) : Message {
        override val type get() = 19
    }

    /** The host's system tray: every item, sent on connect and whenever one changes. */
    data class Tray(val items: List<TrayItemInfo>) : Message {
        override val type get() = 28
    }

    /** The entries of a tray item's menu under [parent] (0: the whole menu), answer to [TrayMenuRequest]. */
    data class TrayMenu(val key: String, val parent: Int, val entries: List<TrayMenuEntry>) : Message {
        override val type get() = 29
    }

    /**
     * The state of one part of the desktop shell drawn by the client (a tray widget, the media
     * player, notifications...), as a JSON object; the [topic] names the part and its schema.
     * Sent on connect and whenever it changes. A client ignores topics it does not know.
     */
    data class ShellUpdate(val topic: String, val json: String) : Message {
        override val type get() = 30
    }

    /** The laptop's sound starts for this device: PCM, 16-bit little-endian, interleaved. */
    data class AudioFormat(val sampleRate: Int, val channels: Int) : Message {
        override val type get() = 31
    }

    /** A piece of the laptop's sound (see [AudioFormat]), about 20 ms. */
    class AudioData(val data: ByteArray) : Message {
        override val type get() = 32
        override fun equals(other: Any?) = other is AudioData && data.contentEquals(other.data)
        override fun hashCode() = data.contentHashCode()
    }

    // ------------------------------------------------------------ client -> host

    data class ClientHello(
        val version: Int,
        /**
         * Pair with the host on this connection (the user picked an unpaired computer). Without it,
         * a host that does not know this device's certificate answers [NotPaired].
         */
        val pair: Boolean,
        val deviceName: String,
        val widthPx: Int,
        val heightPx: Int,
        val density: Float,
        val codecs: List<VideoCodec>,
        val maxDecoders: Int,
        /** Smallest picture the client's decoders accept; smaller windows are padded by the host. */
        val minVideoWidth: Int = 0,
        val minVideoHeight: Int = 0,
        /**
         * Largest picture the client's decoders accept (0 = no limit); larger windows are scaled down
         * by the host, keeping their aspect ratio. E.g. tablets whose decoders stop at 1920x1088.
         */
        val maxVideoWidth: Int = 0,
        val maxVideoHeight: Int = 0,
        val maxVideoPixels: Int = 0,
        /** Picture sizes must be multiples of this (some decoders want 16); the host pads to it. */
        val videoAlign: Int = 2,
        /** The client can draw DRAWN windows (glyph drawing needs Android 12); otherwise it gets video for them. */
        val drawn: Boolean = false,
    ) : Message {
        override val type get() = 64
    }

    /** Start sending content (video, terminal, listing…) for a window. */
    data class Subscribe(val wid: Int) : Message {
        override val type get() = 65
    }

    data class Unsubscribe(val wid: Int) : Message {
        override val type get() = 66
    }

    data class WindowCommand(val wid: Int, val action: WindowAction, val rect: Rect = Rect.EMPTY) : Message {
        override val type get() = 67
    }

    /** Pointer input; [x]/[y] are relative to the window's client area, 0..1. */
    data class Pointer(
        val wid: Int,
        val action: PointerAction,
        val x: Float,
        val y: Float,
        /** Linux button code (BTN_LEFT = 0x110 …), 0 for moves. */
        val button: Int = 0,
        val scrollX: Float = 0f,
        val scrollY: Float = 0f,
    ) : Message {
        override val type get() = 68
    }

    /** Key press/release using Linux evdev key codes. */
    data class Key(val wid: Int, val code: Int, val down: Boolean) : Message {
        override val type get() = 69
    }

    /** Text typed into a video window (host turns it into key events). */
    data class Text(val wid: Int, val text: String) : Message {
        override val type get() = 70
    }

    /** Bytes typed into a terminal (UTF-8 text and escape sequences). */
    class TermInput(val wid: Int, val data: ByteArray) : Message {
        override val type get() = 71
        override fun equals(other: Any?) = other is TermInput && wid == other.wid && data.contentEquals(other.data)
        override fun hashCode() = 31 * wid + data.contentHashCode()
    }

    data class TermResize(val wid: Int, val cols: Int, val rows: Int) : Message {
        override val type get() = 72
    }

    data class FilesNavigate(val wid: Int, val path: String) : Message {
        override val type get() = 73
    }

    /** Open a file with its default application on the host. */
    data class FilesOpen(val wid: Int, val path: String) : Message {
        override val type get() = 74
    }

    data class ThumbRequest(val path: String, val size: Int) : Message {
        override val type get() = 75
    }

    data class RequestKeyframe(val wid: Int) : Message {
        override val type get() = 76
    }

    /** Open a new terminal that only exists on the client. */
    data class NewTerminal(val cols: Int, val rows: Int) : Message {
        override val type get() = 77
    }

    data class Ping(val timestampUs: Long) : Message {
        override val type get() = 78
    }

    /** Multi-touch input; [x]/[y] are relative to the window's client area, 0..1. */
    data class Touch(val wid: Int, val pointerId: Int, val action: TouchAction, val x: Float, val y: Float) : Message {
        override val type get() = 79
    }

    /** Ask for a freedesktop icon by name (e.g. `folder-documents`) at a nominal pixel size. */
    data class IconRequest(val name: String, val size: Int) : Message {
        override val type get() = 80
    }

    /** Ask for the host's font file for a family (e.g. the terminal font). */
    data class FontRequest(val family: String) : Message {
        override val type get() = 81
    }

    /** Switch the host to virtual desktop [index] (0-based, as in [Desktops]). */
    data class SetDesktop(val index: Int) : Message {
        override val type get() = 82
    }

    /** Ask for the installed applications ([Apps]). */
    data object AppsRequest : Message {
        override val type get() = 83
    }

    /** Start an installed application on the host, by desktop file id. */
    data class Launch(val appId: String) : Message {
        override val type get() = 84
    }

    /** Toggle Plasma's "show desktop" (minimise everything / restore). */
    data object ShowDesktop : Message {
        override val type get() = 85
    }

    /** Open (or close) Plasma's own application launcher (Kickoff) on the host. */
    data object LauncherMenu : Message {
        override val type get() = 86
    }

    /** A line for the host's log (decoder failures and the like, readable without adb). */
    data class ClientLog(val text: String) : Message {
        override val type get() = 87
    }

    /**
     * A key on the host's virtual keyboard, to whatever has focus there (no window is activated
     * first): sidebar shortcuts and modifiers. Linux evdev code.
     */
    data class GlobalKey(val code: Int, val down: Boolean) : Message {
        override val type get() = 88
    }

    /** Trigger a KDE global shortcut by name, e.g. ("kwin", "Overview"), independent of key bindings. */
    data class InvokeShortcut(val component: String, val name: String) : Message {
        override val type get() = 89
    }

    /**
     * Ask for the host's clipboard history ([ClipboardHistory]); with [copyFirst] the host first
     * sends the copy shortcut to the active window (Ctrl+C, Ctrl+Shift+C in terminals).
     */
    data class ClipboardRequest(val copyFirst: Boolean) : Message {
        override val type get() = 90
    }

    /** Put [text] on the host's clipboard (null: keep it); with [paste] then paste into the active window. */
    data class ClipboardSet(val text: String?, val paste: Boolean) : Message {
        override val type get() = 91
    }

    /** A tap on a tray item: [ACTIVATE] (left click), [SECONDARY] (middle click) or [CONTEXT] (its own menu). */
    data class TrayActivate(val key: String, val action: Int) : Message {
        override val type get() = 97

        companion object {
            const val ACTIVATE = 0
            const val SECONDARY = 1
            const val CONTEXT = 2
        }
    }

    /** Asks for a tray item's menu, or one of its submenus ([parent] = the submenu's entry id). */
    data class TrayMenuRequest(val key: String, val parent: Int) : Message {
        override val type get() = 98
    }

    /** A tap on a tray menu entry. */
    data class TrayMenuClick(val key: String, val id: Int) : Message {
        override val type get() = 99
    }

    /** An action on a shell part ([ShellUpdate.topic]) with JSON arguments; a host ignores unknown ones. */
    data class ShellAction(val topic: String, val action: String, val json: String = "{}") : Message {
        override val type get() = 100
    }

    /** Play the laptop's sound on this device ([on]); [exclusive]: only here, the laptop's speakers silent meanwhile. */
    data class AudioStream(val on: Boolean, val exclusive: Boolean) : Message {
        override val type get() = 101
    }

    /**
     * The laptop's own mouse, moved like a touchpad does: position as fractions of the laptop's
     * screen (not of a window), button presses and scrolling where the pointer is. A click goes to
     * whatever is under the pointer there, as with a real mouse.
     */
    data class ScreenPointer(
        val action: PointerAction,
        val x: Float, val y: Float,
        val button: Int = 0,
        val scrollX: Float = 0f, val scrollY: Float = 0f,
    ) : Message {
        override val type get() = 102
    }

    /**
     * A USB device plugged into this device, shared with the laptop ([id] chosen here, unique per
     * connection): the laptop attaches it as its own (USB/IP) and the two exchange [UsbData].
     * [speed] is Linux's USB speed (1 low, 2 full, 3 high, 5 super).
     */
    data class UsbShare(val id: Int, val vendorId: Int, val productId: Int, val speed: Int, val name: String) : Message {
        override val type get() = 103
    }

    /** Bytes of the USB/IP stream of shared device [id], in either direction. */
    class UsbData(val id: Int, val data: ByteArray) : Message {
        override val type get() = 104
        override fun equals(other: Any?) = other is UsbData && id == other.id && data.contentEquals(other.data)
        override fun hashCode() = id * 31 + data.contentHashCode()
    }

    /** The sharing of [id] ended (unplugged, stopped, or the laptop could not attach it: [reason]). Either direction. */
    data class UsbClosed(val id: Int, val reason: String = "") : Message {
        override val type get() = 105
    }

    /** What the laptop made of shared device [id], e.g. "/dev/ttyUSB0" (host to device). */
    data class UsbStatus(val id: Int, val text: String) : Message {
        override val type get() = 106
    }

    /**
     * One sample of a pen (stylus) over [wid], for a drawing tablet on the host: position as fractions
     * of the window's client area, tip [pressure] 0..1, tilt in degrees (-64..63, positive towards
     * the right / the bottom), [flags] the PEN_* bits. A sample without [IN] means the pen left.
     */
    data class Pen(
        val wid: Int,
        val x: Float, val y: Float,
        val pressure: Float,
        val tiltX: Float, val tiltY: Float,
        val flags: Int,
    ) : Message {
        override val type get() = 96

        companion object {
            /** The pen is over the screen (hovering or touching). */
            const val IN = 1
            /** The tip touches the screen. */
            const val TIP = 2
            /** The pen's (first) side button. */
            const val BUTTON1 = 4
            const val BUTTON2 = 8
            /** The eraser end, not the tip. */
            const val ERASER = 16
        }
    }

    /**
     * Full state of the host's virtual game controller (an Xbox 360 pad, created on first use).
     * Sticks -1..1 with up/left negative, triggers 0..1, [buttons] = [GamepadButtons] bits.
     */
    data class Gamepad(
        val buttons: Int,
        val lx: Float, val ly: Float,
        val rx: Float, val ry: Float,
        val lt: Float, val rt: Float,
    ) : Message {
        override val type get() = 92
    }

    /**
     * What a DRAWN window's application drew: a region of the window and the drawing calls that
     * fill it (format: native/qt-platform/drawn.h). [full]: the region is the whole window, so
     * everything received before can be dropped.
     */
    class DrawFrame(val wid: Int, val full: Boolean, val data: ByteArray) : Message {
        override val type get() = 26
        override fun equals(other: Any?) = other is DrawFrame && wid == other.wid && full == other.full && data.contentEquals(other.data)
        override fun hashCode() = 31 * wid + data.contentHashCode()
    }

    /** A font file used by drawn windows ([DrawFontRequest]); empty data means not available. */
    class DrawFont(val path: String, val data: ByteArray) : Message {
        override val type get() = 27
        override fun equals(other: Any?) = other is DrawFont && path == other.path && data.contentEquals(other.data)
        override fun hashCode() = path.hashCode()
    }

    /** Ask for a font file a drawn window uses, by its path on the host. */
    data class DrawFontRequest(val path: String) : Message {
        override val type get() = 95
    }

    /** The host's clipboard history, newest first; [copied]: answers a request with copyFirst. */
    data class ClipboardHistory(val items: List<String>, val copied: Boolean) : Message {
        override val type get() = 21
    }

    // ------------------------------------------------------------ pairing (see PairingCode)

    /** The host does not trust this device's certificate (never paired, or unpaired on the host). */
    data class NotPaired(val hostName: String) : Message {
        override val type get() = 22
    }

    /** Host -> client: SHA-256 commitment to the host's pairing nonce. */
    class PairCommit(val hostName: String, val commitment: ByteArray) : Message {
        override val type get() = 23
        override fun equals(other: Any?) = other is PairCommit && hostName == other.hostName && commitment.contentEquals(other.commitment)
        override fun hashCode() = commitment.contentHashCode()
    }

    /** Client -> host: the client's pairing nonce (sent only after [PairCommit]). */
    class PairNonce(val nonce: ByteArray) : Message {
        override val type get() = 93
        override fun equals(other: Any?) = other is PairNonce && nonce.contentEquals(other.nonce)
        override fun hashCode() = nonce.contentHashCode()
    }

    /** Host -> client: the nonce committed to; both sides can now show the code. */
    class PairReveal(val nonce: ByteArray) : Message {
        override val type get() = 24
        override fun equals(other: Any?) = other is PairReveal && nonce.contentEquals(other.nonce)
        override fun hashCode() = nonce.contentHashCode()
    }

    /**
     * Client -> host: the user confirmed (or rejected) that both screens show the same code. A
     * confirmation is sent only after a [PairResult] accepting it; a rejection at any time.
     */
    data class PairConfirm(val accepted: Boolean) : Message {
        override val type get() = 94
    }

    /** Host -> client: the decision on the host's side ([message] explains a refusal). */
    data class PairResult(val accepted: Boolean, val message: String) : Message {
        override val type get() = 25
    }
}

/** Bits of [Message.Gamepad.buttons] (as the host's input helper reads them). */
object GamepadButtons {
    const val A = 1 shl 0
    const val B = 1 shl 1
    const val X = 1 shl 2
    const val Y = 1 shl 3
    const val LB = 1 shl 4
    const val RB = 1 shl 5
    const val VIEW = 1 shl 6
    const val MENU = 1 shl 7
    const val GUIDE = 1 shl 8
    const val LS = 1 shl 9
    const val RS = 1 shl 10
    const val UP = 1 shl 11
    const val DOWN = 1 shl 12
    const val LEFT = 1 shl 13
    const val RIGHT = 1 shl 14
}
