package dev.connpositor.protocol

/** 3: TLS with pinned certificates and pairing instead of a shared token. */
const val PROTOCOL_VERSION = 3
const val DEFAULT_PORT = 47700

/** DNS-SD service type the host announces (TXT: `fp` = first 16 hex digits of its fingerprint, `v` = protocol). */
const val DISCOVERY_SERVICE = "_connpositor._tcp"

/** Frame size limit before a client is authenticated (hello and pairing messages are small). */
const val PRE_AUTH_MAX_FRAME = 64 * 1024

/** How the client renders a window. */
enum class WindowKind {
    /** Per-window video stream (fallback for anything without a native renderer). */
    VIDEO,

    /** Terminal: VT byte stream rendered by a local terminal emulator. */
    TERMINAL,

    /** File manager: folder listings, icon names and thumbnails rendered natively. */
    FILES,

    /** Web UI (e.g. code-server) shown in a WebView. */
    WEB,
}

enum class VideoCodec { H264, HEVC, AV1 }

enum class WindowAction {
    ACTIVATE,
    CLOSE,
    MINIMIZE,
    UNMINIMIZE,
    TOGGLE_MAXIMIZE,

    /** Move/resize the host window; [Message.WindowCommand.rect] is the new frame geometry. */
    SET_GEOMETRY,

    /**
     * Terminal windows (Konsole): switch between video and native text. Konsole sessions without the
     * Connpositor plugin (started before it was installed) can only be shown as plain text.
     */
    TOGGLE_TEXT,
}

enum class PointerAction { DOWN, UP, MOVE, SCROLL }

enum class TouchAction { DOWN, MOVE, UP, CANCEL }

data class Rect(val x: Int, val y: Int, val w: Int, val h: Int) {
    companion object {
        val EMPTY = Rect(0, 0, 0, 0)
    }
}

data class WindowInfo(
    val wid: Int,
    /** Toolkit/app id, e.g. `org.kde.konsole`. */
    val appClass: String,
    val title: String,
    val kind: WindowKind,
    /** Host frame geometry, including the server-side decoration. */
    val frame: Rect,
    /** Host client-area geometry. */
    val client: Rect,
    val minimized: Boolean,
    val active: Boolean,
    val opacity: Float,
    /** Stacking position; higher values are on top. */
    val stack: Int,
    /** True for windows that only exist for the client (e.g. a terminal opened from the tablet). */
    val virtual: Boolean = false,
    /** Icon of the window's application: a freedesktop icon name or an absolute file path. */
    val icon: String = "",
    /** Desktop file id of the window's application (e.g. `org.kde.konsole.desktop`), or "". */
    val appId: String = "",
    /** [LAYER_NORMAL], [LAYER_PANEL] (Plasma panel) or [LAYER_POPUP] (menus, applet popups, notifications). */
    val layer: Int = LAYER_NORMAL,
) {
    /** Panels and popups: drawn without a title bar and get pointer input without being activated. */
    val overlay: Boolean get() = layer != LAYER_NORMAL

    companion object {
        const val LAYER_NORMAL = 0
        const val LAYER_PANEL = 1
        const val LAYER_POPUP = 2
    }
}

/** Look of a terminal, taken from the host's Konsole profile/colour scheme. */
data class TermStyle(
    val fontFamily: String,
    val fontSizePt: Float,
    /** ARGB. */
    val foreground: Int,
    /** ARGB. */
    val background: Int,
    /** 16 ARGB colours: 8 normal followed by 8 intense. */
    val palette: List<Int>,
    /** 0..1, background opacity. */
    val opacity: Float,
    val blur: Boolean,
) {
    init {
        require(palette.size == 16) { "palette must have 16 colours" }
    }
}

data class FileEntry(
    val name: String,
    val isDir: Boolean,
    val size: Long,
    /** Modification time, epoch milliseconds. */
    val mtime: Long,
    /** freedesktop icon name, e.g. `folder-documents`, `text-x-python`. */
    val iconName: String,
    val mime: String,
    /** True if the host can provide a thumbnail for this entry. */
    val thumbnailable: Boolean,
)

/** An installed application (a freedesktop `.desktop` entry). */
data class AppEntry(
    /** Desktop file id, e.g. `org.kde.dolphin.desktop`. */
    val id: String,
    val name: String,
    val genericName: String,
    /** Freedesktop icon name or absolute path. */
    val icon: String,
    /** Extra search words (keywords, categories). */
    val keywords: String,
)
