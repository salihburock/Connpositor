package dev.connpositor.protocol

/**
 * Every message on the wire. Host → client messages use type ids 1..63,
 * client → host messages 64..127. `wid` is the host-assigned window id.
 */
sealed interface Message {
    val type: Int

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

    /** Installed applications, for the launcher (answer to [AppsRequest]). */
    data class Apps(val apps: List<AppEntry>) : Message {
        override val type get() = 19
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
