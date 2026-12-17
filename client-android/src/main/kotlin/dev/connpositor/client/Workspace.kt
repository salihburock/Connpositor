package dev.connpositor.client

import android.annotation.SuppressLint
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.zIndex
import androidx.compose.ui.platform.testTag
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.WindowAction
import dev.connpositor.protocol.WindowInfo
import dev.connpositor.protocol.WindowKind
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private val TITLE_HEIGHT = 30.dp

/** Corner radius of Plasma's panel and popups, in host pixels. */
private const val OVERLAY_RADIUS = 8f

/**
 * The host desktop, scaled to the tablet: every host window at its host position, drawn by the
 * renderer for its kind. Moving or resizing a window here moves/resizes the real host window.
 */
@Composable
fun Workspace(
    conn: HostConnection,
    maxDecoders: Int,
    touchMode: TouchMode,
    onTouchModeChange: (TouchMode) -> Unit,
    onDisconnect: () -> Unit,
    initialFocus: Int? = null,
) {
    val windows by conn.windows.collectAsState()
    val screen by conn.screen.collectAsState()
    val rtt by conn.rttMs.collectAsState()
    val desktops by conn.desktops.collectAsState()
    val wallpaper by conn.wallpaper.collectAsState()
    val decoderPixels by DecoderBudget.maxPixels.collectAsState()
    LaunchedEffect(conn) {
        DecoderBudget.reset()
        LowLatencySlots.reset()
    }
    val currentDesktops by rememberUpdatedState(desktops)
    // Neighbouring desktop (+1 right, -1 left), like KWin's own desktop navigation (no wrap-around).
    val switchDesktop: (Int) -> Unit = { step ->
        val d = currentDesktops
        val target = d.current + step
        if (d.current >= 0 && target in d.names.indices) conn.send(Message.SetDesktop(target))
    }
    var showStats by remember { mutableStateOf(false) }
    // A window shown full-screen on the tablet only; the host window keeps its geometry.
    var focused by remember(initialFocus) { mutableStateOf(initialFocus) }
    // ⛶ follows the laptop's active window, so a switch made there shows here too: Alt+Tab or
    // Meta+1 typed on this device, a click on the laptop, a dialog opening, a task on another desktop.
    var focusMode by remember(initialFocus) { mutableStateOf(initialFocus != null) }
    val activeWid = windows.values.firstOrNull { it.active && !it.minimized && !it.overlay && !it.virtual }?.wid
    val lastActive = remember { mutableStateOf(activeWid) }
    LaunchedEffect(activeWid) {
        // Typing follows the laptop's active window, as its keyboard does (also the one active when
        // this device connects): a Konsole opened with Ctrl+Alt+T, or the window that became active
        // when a terminal closed, gets the keys.
        if (activeWid != null) KeyboardFocus.wid = activeWid
        if (activeWid == lastActive.value) return@LaunchedEffect
        lastActive.value = activeWid
        if (focusMode && activeWid != null) focused = activeWid
    }
    // The focused window went away (closed, or left with a desktop switch) and no other became
    // active in the meantime: back to the whole desktop.
    LaunchedEffect(focusMode, focused == null) {
        if (focusMode && focused == null) {
            kotlinx.coroutines.delay(1500)
            if (focused == null) focusMode = false
        }
    }
    val currentTouchMode by rememberUpdatedState(touchMode)

    var launcherOpen by remember { mutableStateOf(false) }
    val prefsContext = androidx.compose.ui.platform.LocalContext.current
    var taskbar by remember { mutableStateOf(TaskbarMode.load(prefsContext)) }
    val penPrefs = remember { prefsContext.getSharedPreferences("connpositor", android.content.Context.MODE_PRIVATE) }
    var penTablet by remember { mutableStateOf(penPrefs.getBoolean("penTablet", true)) }
    RemoteWindowView.penAsTablet = penTablet
    val changeTaskbar: (TaskbarMode) -> Unit = { taskbar = it; it.save(prefsContext) }
    // With the laptop's panel as the taskbar, the bottom one is docked under the desktop (full width).
    val dockedPanel = if (taskbar == TaskbarMode.PLASMA) {
        windows.values.filter { it.layer == WindowInfo.LAYER_PANEL && !it.minimized }.maxByOrNull { it.frame.y }
    } else null

    // Sidebars with shortcut buttons or a game controller, in the space beside the desktop.
    val context = androidx.compose.ui.platform.LocalContext.current
    var sidebars by remember { mutableStateOf(SidebarConfig.load(context)) }
    val updateSidebars: (SidebarConfig) -> Unit = { sidebars = it; it.save(context) }
    var editorOpen by remember { mutableStateOf(false) }
    var clipboardOpen by remember { mutableStateOf(false) }
    var usbOpen by remember { mutableStateOf(false) }
    // USB devices plugged into this device, shared with the laptop while connected.
    val usbShares = remember(conn) { runCatching { UsbShares(context, conn) }.getOrNull() }
    DisposableEffect(usbShares) { onDispose { usbShares?.close() } }
    val currentSwitchDesktop by rememberUpdatedState(switchDesktop)
    val currentTouchModeChange by rememberUpdatedState(onTouchModeChange)
    val sidebarActions = remember(conn) {
        SidebarActions(
            conn, context,
            switchDesktop = { currentSwitchDesktop(it) },
            toggleTouchMode = {
                currentTouchModeChange(if (currentTouchMode == TouchMode.POINTER) TouchMode.DIRECT else TouchMode.POINTER)
            },
            openClipboard = { clipboardOpen = true },
        )
    }
    ClipboardBridge(conn)
    PhysicalGamepad.enabled = sidebars.forwardController
    // Leaving the controller preset must not leave a button or stick held on the laptop.
    LaunchedEffect(sidebars.preset.gamepad) { if (!sidebars.preset.gamepad) conn.gamepad.neutral() }

    // The app draws edge to edge, so Android does not resize it for the on-screen keyboard. Nothing
    // shrinks for it: the desktop slides up so the typing line shows above it, and a scrollbar
    // beside the desktop shows the rest (see KeyboardPan). The keyboard simply covers the taskbar.
    val imeBottom = KeyboardInsets.forTests ?: WindowInsets.ime.getBottom(LocalDensity.current)
    val keyboardUp = imeBottom > 0
    val rootView = androidx.compose.ui.platform.LocalView.current
    LaunchedEffect(keyboardUp) {
        if (!keyboardUp) {
            KeyboardPan.manual = null
            // A keyboard the ⌨ button brought is gone: with a hardware keyboard, no more text fields.
            if (SoftKeyboard.requested) SoftKeyboard.reset(rootView.findFocus())
        }
    }
    var areaBottom by remember { mutableFloatStateOf(0f) }
    // If Android keeps its navigation bar on screen anyway, the taskbar sits above it, not under it.
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).windowInsetsPadding(WindowInsets.navigationBars)) {
    // The window's height (the keyboard's inset counts from its bottom), whatever the padding above.
    val rootH = rootView.height.takeIf { it > 0 } ?: constraints.maxHeight
    Column(Modifier.fillMaxSize().background(Color.Black)) {
      BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        // Portrait: the desktop goes to the bottom (next to the keyboard and taskbar) and the space
        // it leaves above gets a trackpad, mouse buttons and the shortcut buttons. Not while typing.
        val deckContent = focused?.let { windows[it]?.client } ?: screen
        val deckH = if (keyboardUp) 0.dp else deckHeight(sidebars.mode, maxWidth, maxHeight - TITLE_HEIGHT, deckContent)
        val sideW = sidebarWidth(sidebars.mode, maxWidth, maxHeight - deckH - TITLE_HEIGHT, screen)
        Column(Modifier.fillMaxSize()) {
        if (deckH > 0.dp) ControlDeck(conn, sidebars.preset, sidebarActions, screen, Modifier.height(deckH))
        Row(Modifier.weight(1f).fillMaxWidth()) {
        if (sideW > 0.dp) SidebarColumn(conn, sidebars, Side.LEFT, sideW, sidebarActions, updateSidebars) { editorOpen = true }
        BoxWithConstraints(
            Modifier.weight(1f).fillMaxHeight().background(WALLPAPER)
                .onGloballyPositioned { areaBottom = it.positionInRoot().y + it.size.height }
                .desktopSwipe(onSwipe = { step -> switchDesktop(step) }),
        ) {
            val density = LocalDensity.current
            val areaW = with(density) { maxWidth.toPx() }
            val areaH = with(density) { maxHeight.toPx() } - with(density) { TITLE_HEIGHT.toPx() }
            val sw = screen.w.coerceAtLeast(1)
            val sh = screen.h.coerceAtLeast(1)
            val scale = minOf(areaW / sw, areaH / sh)
            val originX = (areaW - sw * scale) / 2
            val originY = with(density) { TITLE_HEIGHT.toPx() } + (areaH - sh * scale) / 2
            val titleH = with(density) { TITLE_HEIGHT.toPx() }
            val focusedInfo = focused?.let { windows[it] }
            // In focus mode the window is laid out as if the host client area filled the tablet.
            val focusFit = focusedInfo?.let { focusLayout(areaW, areaH, titleH, it.client) }

            // The keyboard covers the bottom of this area: the content moves up by `pan`.
            val overlap = if (keyboardUp) (areaBottom - (rootH - imeBottom)).coerceIn(0f, areaH + titleH) else 0f
            val visibleBottom = areaH + titleH - overlap
            val (pan, maxPan) = if (overlap <= 0f) 0f to 0f else {
                val s = focusFit?.scale ?: scale
                val oy = focusFit?.originY ?: originY
                val contentBottom = if (focusedInfo != null) oy + (focusedInfo.client.y + focusedInfo.client.h) * s else originY + sh * scale
                // Typing goes to the ⛶ window, else to the laptop's active window: its cursor line or its bottom.
                val target = focusedInfo ?: activeWid?.let { windows[it] }?.takeIf { !it.minimized }
                val typingY = target?.let { t ->
                    val row = if (t.kind == WindowKind.TERMINAL) TerminalCursor.row[t.wid] else null
                    oy + (t.client.y + (row ?: 1f) * t.client.h) * s
                }
                keyboardPan(typingY, contentBottom, visibleBottom, with(density) { 12.dp.toPx() }, KeyboardPan.manual)
            }

            // The laptop's wallpaper over the area of its screen, like Plasma's "scaled and cropped".
            wallpaper?.let { bmp ->
                androidx.compose.foundation.Image(
                    bmp.asImageBitmap(), contentDescription = null,
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    modifier = Modifier
                        .offset { IntOffset(originX.roundToInt(), (originY - pan).roundToInt()) }
                        .size(with(density) { (sw * scale).toDp() }, with(density) { (sh * scale).toDp() }),
                )
            }
            // Plasma's panel is drawn here unless Connpositor's taskbar replaces it, or it is docked below.
            val shown = windows.values.filter {
                when (taskbar) {
                    TaskbarMode.APP -> it.layer != WindowInfo.LAYER_PANEL
                    TaskbarMode.PLASMA -> it.wid != dockedPanel?.wid
                    TaskbarMode.BOTH -> true
                }
            }
            val visible = shown.filter { !it.minimized }.sortedBy { it.stack }
            // Only video windows that can actually be seen get a live decoder (top-most first, up to
            // the device's limit); covered ones and the rest show a placeholder. The docked panel has one.
            val live = liveVideoWindows(shown, screen, maxDecoders - if (dockedPanel != null) 1 else 0, decoderPixels)

            if (focused != null && focused !in windows) focused = activeWid.takeIf { focusMode }
            visible.forEachIndexed { z, w ->
                // Keyed by window id so each window keeps its own views when the stacking order changes.
                key(w.wid) {
                    val isFocused = w.wid == focused
                    // Popups (menus, the launcher, the tray's) show over a ⛶ window as well: those that
                    // open on it where they are on it, the others (the panel's) where they are on the
                    // scaled desktop.
                    val popupOver = focusedInfo != null && !isFocused && w.layer == WindowInfo.LAYER_POPUP
                    if (focused == null || isFocused || popupOver) {
                        val f = focusedInfo
                        val zoom = f != null && (isFocused || popupOver && f.frame.contains(w.frame.x + w.frame.w / 2, w.frame.y + w.frame.h / 2))
                        val fl = if (zoom) focusFit else null
                        val fScale = fl?.scale ?: scale
                        val fOriginX = fl?.originX ?: originX
                        val fOriginY = fl?.originY ?: originY
                        WindowFrame(
                            conn = conn,
                            info = w,
                            scale = fScale,
                            originX = fOriginX,
                            originY = fOriginY - pan,
                            z = if (isFocused) 1000f else if (popupOver) 1001f + z else z.toFloat(),
                            live = !w.needsDecoder() || w.wid in live || isFocused || popupOver,
                            touchMode = { currentTouchMode },
                            showStats = showStats,
                            focused = isFocused,
                            screen = screen,
                            onToggleFocus = {
                                focused = if (isFocused) null else w.wid
                                focusMode = focused != null
                            },
                        )
                    }
                }
            }
            // Where a window dragged to an edge will tile.
            SnapUi.preview?.let { r ->
                Box(
                    Modifier.zIndex(2000f).offset { IntOffset((originX + r.x * scale).roundToInt(), (originY - pan + r.y * scale).roundToInt()) }
                        .size(with(density) { (r.w * scale).toDp() }, with(density) { (r.h * scale).toDp() })
                        .clip(RoundedCornerShape(6.dp)).background(BreezeDark.accent.copy(alpha = 0.18f))
                        .border(2.dp, BreezeDark.accent, RoundedCornerShape(6.dp))
                        .testTag("snap-preview"),
                )
            }
            // The laptop's pointer while the trackpad moves it (the window pictures do not show it).
            if (deckH > 0.dp && VirtualPointer.x >= 0) {
                val (px, py) = if (focusFit != null) {
                    focusFit.originX + VirtualPointer.x * focusFit.scale to focusFit.originY + VirtualPointer.y * focusFit.scale
                } else originX + VirtualPointer.x * scale to originY + VirtualPointer.y * scale
                PointerArrow(Modifier.zIndex(3000f).offset { IntOffset(px.roundToInt(), (py - pan).roundToInt()) })
            }
            if (maxPan > 1f) {
                val contentRight = if (focusFit != null && focusedInfo != null) focusFit.originX + (focusedInfo.client.x + focusedInfo.client.w) * focusFit.scale
                else originX + sw * scale
                KeyboardScrollbar(pan, maxPan, visibleBottom, areaW, contentRight)
            }
        }
        if (sideW > 0.dp) SidebarColumn(conn, sidebars, Side.RIGHT, sideW, sidebarActions, updateSidebars) { editorOpen = true }
        }
        }
      }
        val menu = ConnpositorMenuState(
            taskbar = taskbar, onTaskbarChange = changeTaskbar,
            touchMode = touchMode, onTouchModeChange = onTouchModeChange,
            showStats = showStats, onToggleStats = { showStats = !showStats },
            onDisconnect = onDisconnect, onOpenSidebars = { editorOpen = true }, onOpenApps = { launcherOpen = true },
            penTablet = penTablet,
            onPenTabletChange = { on -> penTablet = on; penPrefs.edit().putBoolean("penTablet", on).apply() },
            onOpenUsb = { usbOpen = true },
        )
        if (taskbar == TaskbarMode.PLASMA) {
            PlasmaDock(conn, dockedPanel, { currentTouchMode }, showStats, menu)
        } else {
            Panel(
                conn = conn,
                windows = windows.values,
                desktops = desktops,
                rtt = rtt,
                menu = menu,
                onOpenLauncher = { conn.send(Message.LauncherMenu) },
                onOpenAppList = { launcherOpen = true },
            )
        }
    }
    if (launcherOpen) Launcher(conn, onClose = { launcherOpen = false })
    NotificationPopups(conn)
    TrayWidgetPopup(conn)
    TaskSwitcherOverlay(conn)
    if (editorOpen) SidebarEditor(conn, sidebars, updateSidebars, onClose = { editorOpen = false })
    if (clipboardOpen) ClipboardDialog(conn, onClose = { clipboardOpen = false })
    if (usbOpen && usbShares != null) UsbDialog(usbShares, onClose = { usbOpen = false })
    }
}

/**
 * Width of each sidebar: in AUTO the space the desktop leaves free beside it (a 16:9 desktop on a
 * 20:9 phone leaves ~240 dp per side), so the desktop keeps its size; in ALWAYS at least
 * [SIDEBAR_FORCED], shrinking the desktop if needed.
 */
private fun sidebarWidth(mode: SidebarMode, w: androidx.compose.ui.unit.Dp, h: androidx.compose.ui.unit.Dp, screen: Rect): androidx.compose.ui.unit.Dp {
    if (mode == SidebarMode.OFF) return 0.dp
    val sw = screen.w.coerceAtLeast(1)
    val sh = screen.h.coerceAtLeast(1)
    val scale = minOf(w.value / sw, h.value / sh)
    val free = ((w.value - sw * scale) / 2).dp
    return when (mode) {
        SidebarMode.AUTO -> if (free >= SIDEBAR_MIN) free.coerceAtMost(SIDEBAR_MAX) else 0.dp
        SidebarMode.ALWAYS -> free.coerceIn(SIDEBAR_FORCED, SIDEBAR_MAX)
        SidebarMode.OFF -> 0.dp
    }
}

/** Fingers needed for the desktop swipe (3 or 4, as on KWin's touchpad and touchscreen gestures). */
private const val DESKTOP_SWIPE_FINGERS = 3

/**
 * Three or more fingers moving sideways anywhere in the workspace switch the host's virtual desktop:
 * fingers to the left = next desktop (to the right), as in KWin. Recognised here rather than by KWin
 * because KWin's touchscreen gesture needs the fingers within 5 cm of each other *on the laptop's
 * screen*, which a phone showing the desktop 3x smaller never satisfies. The gesture is claimed in the
 * initial pass, so the windows underneath get a cancel instead of the touches.
 */
private fun Modifier.desktopSwipe(onSwipe: (Int) -> Unit): Modifier = pointerInput(Unit) {
    val threshold = 56.dp.toPx()
    awaitEachGesture {
        var tracking = false
        var fired = false
        var startX = 0f
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val pressed = event.changes.filter { it.pressed }
            if (pressed.isEmpty()) break
            if (pressed.size >= DESKTOP_SWIPE_FINGERS) {
                val x = pressed.map { it.position.x }.average().toFloat()
                if (!tracking) {
                    tracking = true
                    startX = x
                }
                if (!fired && kotlin.math.abs(x - startX) > threshold) {
                    fired = true
                    onSwipe(if (x < startX) 1 else -1)
                }
            }
            // Once claimed, the gesture stays ours until every finger is lifted.
            if (tracking) event.changes.forEach { it.consume() }
        }
    }
}

@Composable
private fun WindowFrame(
    conn: HostConnection,
    info: WindowInfo,
    scale: Float,
    originX: Float,
    originY: Float,
    z: Float,
    live: Boolean,
    touchMode: () -> TouchMode,
    showStats: Boolean,
    focused: Boolean,
    onToggleFocus: () -> Unit,
    screen: Rect = Rect(0, 0, 0, 0),
) {
    val density = LocalDensity.current
    val titlePx = with(density) { TITLE_HEIGHT.toPx() }
    // Local drag/resize deltas (host pixels) so the frame follows the finger before KWin confirms.
    var dragDx by remember { mutableFloatStateOf(0f) }
    var dragDy by remember { mutableFloatStateOf(0f) }
    var resizeDw by remember { mutableFloatStateOf(0f) }
    var resizeDh by remember { mutableFloatStateOf(0f) }
    val currentInfo by rememberUpdatedState(info)
    val currentScale by rememberUpdatedState(scale)

    val client = info.client
    // Panels and popups have no title bar on the laptop either.
    val overlay = info.overlay
    val x = originX + (client.x + dragDx) * scale
    val y = originY + (client.y + dragDy) * scale
    // Ordinary windows keep a usable minimum; panels and popups are drawn at their exact size, or
    // their picture would be stretched (a 46 px panel is only ~31 px high on a phone).
    val w = ((client.w + resizeDw) * scale).coerceAtLeast(if (overlay) 1f else 80f)
    val h = ((client.h + resizeDh) * scale).coerceAtLeast(if (overlay) 1f else 40f)
    val titleY = if (overlay) y else (y - titlePx).coerceAtLeast(0f)

    fun sendGeometry() {
        val i = currentInfo
        val f = i.frame
        conn.send(
            Message.WindowCommand(
                i.wid, WindowAction.SET_GEOMETRY,
                Rect(
                    (f.x + dragDx).roundToInt(), (f.y + dragDy).roundToInt(),
                    (f.w + resizeDw).roundToInt().coerceAtLeast(120), (f.h + resizeDh).roundToInt().coerceAtLeast(80),
                ),
            ),
        )
    }

    // When the host reports the new geometry, drop the local deltas.
    LaunchedEffect(info.frame) {
        dragDx = 0f; dragDy = 0f; resizeDw = 0f; resizeDh = 0f
    }

    val activate = { if (!currentInfo.active) conn.send(Message.WindowCommand(currentInfo.wid, WindowAction.ACTIVATE)) }
    var windowMenu by remember { mutableStateOf(false) }
    val shellState by conn.shell.collectAsState()
    val currentShell by rememberUpdatedState(shellState)
    val currentScreen by rememberUpdatedState(screen)
    /** KWin's state of this window ("windows" topic). */
    fun currentState(): Map<String, Any?> = currentShell["windows"]?.obj(currentInfo.wid.toString()) ?: emptyMap()

    Box(Modifier.zIndex(z).offset { IntOffset(x.roundToInt(), titleY.roundToInt()) }) {
        Column(
            Modifier
                .width(with(density) { w.toDp() })
                .then(
                    if (overlay) Modifier
                    else Modifier.border(1.dp, if (info.active) BreezeDark.accent.copy(alpha = 0.6f) else BreezeDark.border),
                ),
        ) {
            // ---------------------------------------------------------------- title bar
            if (!overlay) Row(
                Modifier
                    .fillMaxWidth()
                    .height(with(density) { (y - titleY).coerceAtLeast(titlePx * 0.6f).toDp() })
                    .background(if (info.active) BreezeDark.titleActive else BreezeDark.titleInactive)
                    .testTag("titlebar-${info.wid}")
                    .pointerInput(info.wid, focused) {
                        if (focused) return@pointerInput
                        // Dragging to a screen edge tiles the window, with KWin's zones (and an outline
                        // of where it goes); elsewhere the window moves there.
                        var zone: String? = null
                        val edge = maxOf(20f, 40.dp.toPx() / currentScale)
                        detectDragGestures(
                            onDragStart = { activate() },
                            onDragEnd = {
                                SnapUi.preview = null
                                val z = zone
                                zone = null
                                when {
                                    z == "Maximize" -> {
                                        if (currentState().num("maximized").toInt() != 3) conn.send(Message.WindowCommand(currentInfo.wid, WindowAction.TOGGLE_MAXIMIZE))
                                        dragDx = 0f; dragDy = 0f
                                    }
                                    z != null -> {
                                        conn.shellAction("windows", "quickTile", mapOf("wid" to currentInfo.wid, "mode" to z))
                                        dragDx = 0f; dragDy = 0f
                                    }
                                    else -> sendGeometry()
                                }
                            },
                            onDragCancel = { SnapUi.preview = null; zone = null },
                        ) { change, amount ->
                            change.consume()
                            dragDx += amount.x / currentScale
                            dragDy += amount.y / currentScale
                            val f = currentInfo.frame
                            val px = f.x + dragDx + change.position.x / currentScale
                            val py = f.y + dragDy
                            zone = snapZone(px, py, currentScreen, edge).takeIf { currentState().flag("resizeable") || it == "Maximize" }
                            SnapUi.preview = zone?.let { snapRect(it, currentScreen) }
                        }
                    }
                    .pointerInput(info.wid) {
                        detectTapGestures(
                            onTap = { activate() },
                            onDoubleTap = { conn.send(Message.WindowCommand(currentInfo.wid, WindowAction.TOGGLE_MAXIMIZE)) },
                            // KWin's window operations menu (right click on a title bar).
                            onLongPress = { windowMenu = true },
                        )
                    }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Breeze's menu button (the window's icon): KWin's window operations menu.
                Box {
                    Box(
                        Modifier.size(24.dp).clip(RoundedCornerShape(4.dp)).clickable { windowMenu = true }.testTag("window-menu-${info.wid}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (info.icon.isNotEmpty()) HostIcon(conn, info.icon, 18.dp, fallback = kindBadge(info.kind))
                        else Text(kindBadge(info.kind), color = BreezeDark.accent, fontSize = 11.sp)
                    }
                    WindowMenu(conn, info, windowMenu) { windowMenu = false }
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    info.title, color = if (info.active) BreezeDark.text else BreezeDark.dim, fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                if (info.appClass.equals("org.kde.konsole", ignoreCase = true) || info.appClass.equals("konsole", ignoreCase = true)) {
                    // Terminal shown as text ↔ as video (Konsoles without the plugin: plain text only).
                    TitleButton(if (info.kind == WindowKind.TERMINAL) "▶" else "Aa") {
                        conn.send(Message.WindowCommand(info.wid, WindowAction.TOGGLE_TEXT))
                    }
                }
                TitleButton("⛶", onToggleFocus)
                TitleButton("–") { conn.send(Message.WindowCommand(info.wid, WindowAction.MINIMIZE)) }
                TitleButton("□") { conn.send(Message.WindowCommand(info.wid, WindowAction.TOGGLE_MAXIMIZE)) }
                TitleButton("✕") { conn.send(Message.WindowCommand(info.wid, WindowAction.CLOSE)) }
            }
            // ---------------------------------------------------------------- content
            Box(
                Modifier
                    .width(with(density) { w.toDp() })
                    .height(with(density) { h.toDp() })
                    // Plasma's panel and popups have rounded corners (outside them is transparent).
                    .then(if (overlay) Modifier.clip(RoundedCornerShape(with(density) { (OVERLAY_RADIUS * scale).toDp() })) else Modifier)
                    .pointerInput(info.wid) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            if (currentInfo.kind != WindowKind.VIDEO) activate()
                        }
                    },
            ) {
                WindowContent(conn, info, live, touchMode, scale, showStats)
                // Resize handle (bottom-right corner).
                if (!focused && !overlay) Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .size(28.dp)
                        .pointerInput(info.wid) {
                            detectDragGestures(onDragEnd = { sendGeometry() }) { change, amount ->
                                change.consume()
                                resizeDw += amount.x / currentScale
                                resizeDh += amount.y / currentScale
                            }
                        },
                    contentAlignment = Alignment.BottomEnd,
                ) { Text("◢", color = BreezeDark.dim.copy(alpha = 0.7f), fontSize = 14.sp) }
            }
        }
    }
}

@Composable
private fun WindowContent(
    conn: HostConnection,
    info: WindowInfo,
    live: Boolean,
    touchMode: () -> TouchMode,
    scale: Float,
    showStats: Boolean,
) {
    // Ask the host for this window's content while it is shown here.
    DisposableEffect(info.wid, info.kind, live) {
        if (live) conn.send(Message.Subscribe(info.wid))
        onDispose { if (live) conn.send(Message.Unsubscribe(info.wid)) }
    }
    if (!live) {
        // Taps stay here: passed on, they reached the window below, which on the laptop is under
        // this one (a tap on a paused panel clicked the panel there, unseen). A window is raised
        // (and streams again); a panel or popup just takes the tap.
        Box(
            Modifier.fillMaxSize().background(BreezeDark.view).pointerInput(info.wid, info.overlay) {
                detectTapGestures { if (!info.overlay) conn.send(Message.WindowCommand(info.wid, WindowAction.ACTIVATE)) }
            },
            contentAlignment = Alignment.Center,
        ) {
            Text(if (info.overlay) "Paused (decoder limit)" else "Paused (decoder limit): tap to raise", color = BreezeDark.dim, fontSize = 12.sp, maxLines = 1)
        }
        return
    }
    when (info.kind) {
        WindowKind.VIDEO -> VideoContent(conn, info, touchMode, showStats)
        // Drawing glyphs needs Android 12: older devices get drawn windows as video from the host.
        WindowKind.DRAWN -> if (android.os.Build.VERSION.SDK_INT >= 31) DrawnContent(conn, info, touchMode, showStats)
            else VideoContent(conn, info, touchMode, showStats)
        WindowKind.TERMINAL -> AndroidView(
            factory = { ctx -> RemoteTerminalView(ctx, conn, info.wid, clientOwned = info.virtual) },
            update = { v -> v.takeKeyboardFocus(info.wid) },
            modifier = Modifier.fillMaxSize(),
            onRelease = { it.detach() },
        )
        WindowKind.FILES -> FilesWindow(conn, info.wid, scale)
        WindowKind.WEB -> WebWindow(conn, info.wid)
    }
}

@Composable
private fun VideoContent(conn: HostConnection, info: WindowInfo, touchMode: () -> TouchMode, showStats: Boolean) {
    var stats by remember { mutableStateOf("") }
    var view by remember { mutableStateOf<VideoWindowView?>(null) }
    AndroidView(
        factory = { ctx -> VideoWindowView(ctx, conn, info.wid, touchMode).also { view = it } },
        update = { v -> if (!info.overlay) v.takeKeyboardFocus(info.wid) },
        modifier = Modifier.fillMaxSize(),
        onRelease = { it.detach() },
    )
    if (showStats) {
        LaunchedEffect(info.wid) {
            while (true) {
                stats = view?.decodeStats() ?: ""
                delay(500)
            }
        }
        Text(stats, color = Color.Yellow, fontSize = 10.sp, modifier = Modifier.background(Color(0x99000000)).padding(4.dp))
    }
    if (!info.overlay) KeyboardButton { view?.showKeyboard() }
}

/** A Qt application's window drawn here from its own drawing calls (same look as on the laptop). */
@androidx.annotation.RequiresApi(31)
@Composable
private fun DrawnContent(conn: HostConnection, info: WindowInfo, touchMode: () -> TouchMode, showStats: Boolean) {
    var stats by remember { mutableStateOf("") }
    var view by remember { mutableStateOf<DrawnWindowView?>(null) }
    AndroidView(
        factory = { ctx -> DrawnWindowView(ctx, conn, info.wid, touchMode).also { view = it } },
        update = { v -> if (!info.overlay) v.takeKeyboardFocus(info.wid) },
        modifier = Modifier.fillMaxSize(),
        onRelease = { it.detach() },
    )
    if (showStats) {
        LaunchedEffect(info.wid) {
            while (true) {
                stats = view?.stats() ?: ""
                delay(500)
            }
        }
        Text(stats, color = Color.Yellow, fontSize = 10.sp, modifier = Modifier.background(Color(0x99000000)).padding(4.dp))
    }
    if (!info.overlay) KeyboardButton { view?.showKeyboard() }
}

@Composable
private fun KeyboardButton(onClick: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
        Text(
            "⌨", color = BreezeDark.dim, fontSize = 16.sp,
            modifier = Modifier.padding(4.dp).clip(RoundedCornerShape(4.dp)).background(Color(0x66000000))
                .clickable(onClick = onClick).padding(horizontal = 6.dp),
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebWindow(conn: HostConnection, wid: Int) {
    var url by remember { mutableStateOf<String?>(null) }
    DisposableEffect(wid) {
        val sink = object : WindowSink {
            override fun onWebOpen(m: Message.WebOpen) {
                android.os.Handler(android.os.Looper.getMainLooper()).post { url = m.url }
            }
        }
        conn.addSink(wid, sink)
        onDispose { conn.removeSink(wid, sink) }
    }
    val u = url
    if (u == null) {
        Box(Modifier.fillMaxSize().background(BreezeDark.view))
        return
    }
    AndroidView(
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                webViewClient = WebViewClient()
                loadUrl(u)
            }
        },
        update = { if (it.url != u) it.loadUrl(u) },
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun TitleButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier.size(26.dp).clip(RoundedCornerShape(13.dp)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = BreezeDark.text, fontSize = 13.sp) }
}

private fun kindBadge(kind: WindowKind) = when (kind) {
    WindowKind.VIDEO -> "▶"
    WindowKind.TERMINAL -> "›_"
    WindowKind.FILES -> "▦"
    WindowKind.WEB -> "◍"
    WindowKind.DRAWN -> "✎"
}

/**
 * The laptop's Plasma panel as the taskbar: docked under the desktop at the full width (so also in
 * ⛶), its popups (the launcher, the tray's) showing over the desktop as on the laptop. Connpositor's
 * own controls are in the menu at its end.
 */
@Composable
private fun PlasmaDock(conn: HostConnection, info: WindowInfo?, touchMode: () -> TouchMode, showStats: Boolean, menu: ConnpositorMenuState) {
    Row(Modifier.fillMaxWidth().background(BreezeDark.window), verticalAlignment = Alignment.CenterVertically) {
        BoxWithConstraints(Modifier.weight(1f)) {
            if (info == null) {
                Box(Modifier.fillMaxWidth().height(PANEL_HEIGHT), contentAlignment = Alignment.CenterStart) {
                    Text("  No Plasma panel on the laptop's current desktop", color = BreezeDark.dim, fontSize = 12.sp)
                }
            } else {
                val density = LocalDensity.current
                val scale = constraints.maxWidth.toFloat() / info.client.w.coerceAtLeast(1)
                Box(
                    Modifier.fillMaxWidth().height(with(density) { (info.client.h * scale).toDp() })
                        .clip(RoundedCornerShape(with(density) { (OVERLAY_RADIUS * scale).toDp() })),
                ) {
                    key(info.wid) { WindowContent(conn, info, live = true, touchMode = touchMode, scale = scale, showStats = showStats) }
                }
            }
        }
        ConnpositorMenu(conn, menu, full = true)
    }
}

private fun Rect.contains(px: Int, py: Int) = px in x until x + w && py in y until y + h

/** Shown as video here: video windows, and drawn ones on devices that cannot draw them. */
private fun WindowInfo.needsDecoder() =
    kind == WindowKind.VIDEO || kind == WindowKind.DRAWN && android.os.Build.VERSION.SDK_INT < 31

private val WALLPAPER = Brush.linearGradient(listOf(Color(0xFF1B2838), Color(0xFF0F1A24), Color(0xFF152B36)))

/** Where a dragged window would tile (KWin's quick tiling zones), shown as an outline over the desktop. */
object SnapUi {
    var preview by mutableStateOf<Rect?>(null)
}

/**
 * KWin's quick tiling zone at host point ([x], [y]) (window.cpp checkQuickTilingMaximizationZones):
 * the left or right edge (corners in its top or bottom quarter), maximizing at the top; [edge] is
 * the zone's width in host pixels (KWin's 20, wider for a finger).
 */
internal fun snapZone(x: Float, y: Float, screen: Rect, edge: Float): String? {
    if (screen.w <= 0 || screen.h <= 0) return null
    val corner = screen.h * 0.25f
    val side = when {
        x <= screen.x + edge -> "Left"
        x >= screen.x + screen.w - edge -> "Right"
        else -> null
    }
    if (side != null) return when {
        y <= screen.y + corner -> "Top$side"
        y >= screen.y + screen.h - corner -> "Bottom$side"
        else -> side
    }
    return if (y <= screen.y + edge / 2) "Maximize" else null
}

/** The screen area a quick tiling zone gives the window (host coordinates). */
internal fun snapRect(zone: String, s: Rect): Rect {
    val hw = s.w / 2
    val hh = s.h / 2
    return when (zone) {
        "Left" -> Rect(s.x, s.y, hw, s.h)
        "Right" -> Rect(s.x + hw, s.y, s.w - hw, s.h)
        "TopLeft" -> Rect(s.x, s.y, hw, hh)
        "TopRight" -> Rect(s.x + hw, s.y, s.w - hw, hh)
        "BottomLeft" -> Rect(s.x, s.y + hh, hw, s.h - hh)
        "BottomRight" -> Rect(s.x + hw, s.y + hh, s.w - hw, s.h - hh)
        else -> s
    }
}

/**
 * KWin's window operations menu (useractions.cpp) for a window: desktops, tiling, maximize,
 * minimize, keep above, and under More the rest; entries only where the window allows them.
 */
@Composable
private fun WindowMenu(conn: HostConnection, info: WindowInfo, expanded: Boolean, onClose: () -> Unit) {
    val shell by conn.shell.collectAsState()
    val desktops by conn.desktops.collectAsState()
    val st = shell["windows"]?.obj(info.wid.toString()) ?: emptyMap()
    var page by remember { mutableStateOf("") }
    LaunchedEffect(expanded) { if (!expanded) page = "" }
    fun set(prop: String) = conn.shellAction("windows", "set", mapOf("wid" to info.wid, "prop" to prop, "value" to !st.flag(prop)))
    androidx.compose.material3.DropdownMenu(expanded = expanded, onDismissRequest = onClose, modifier = Modifier.background(BreezeDark.menu)) {
        @Composable
        fun entry(label: String, checked: Boolean? = null, enabled: Boolean = true, tag: String = "", action: () -> Unit) {
            androidx.compose.material3.DropdownMenuItem(
                text = { Text((if (checked == true) "✓  " else if (checked == false) "    " else "") + label, color = if (enabled) BreezeDark.text else BreezeDark.dim, fontSize = 13.sp) },
                enabled = enabled,
                onClick = action,
                modifier = if (tag.isNotEmpty()) Modifier.testTag(tag) else Modifier,
            )
        }
        when (page) {
            "desktops" -> {
                entry("‹ Back") { page = "" }
                entry("All Desktops", checked = st.flag("onAllDesktops")) { set("onAllDesktops"); onClose() }
                val on = (st["desktops"] as? List<*>).orEmpty().map { (it as Number).toInt() }
                desktops.names.forEachIndexed { i, name ->
                    entry("${i + 1}  ${name.ifEmpty { "Desktop ${i + 1}" }}", checked = !st.flag("onAllDesktops") && i in on, tag = "to-desktop-$i") {
                        conn.shellAction("windows", "toDesktop", mapOf("wid" to info.wid, "index" to i))
                        onClose()
                    }
                }
            }
            "tile" -> {
                entry("‹ Back") { page = "" }
                for ((mode, label) in listOf(
                    "Left" to "Left half", "Right" to "Right half", "Top" to "Top half", "Bottom" to "Bottom half",
                    "TopLeft" to "Top left quarter", "TopRight" to "Top right quarter", "BottomLeft" to "Bottom left quarter", "BottomRight" to "Bottom right quarter",
                )) entry(label, tag = "tile-$mode") {
                    conn.shellAction("windows", "quickTile", mapOf("wid" to info.wid, "mode" to mode))
                    onClose()
                }
            }
            "more" -> {
                entry("‹ Back") { page = "" }
                entry("Keep Below Others", checked = st.flag("keepBelow")) { set("keepBelow"); onClose() }
                if (st["fullScreenable"] != false) entry("Fullscreen", checked = st.flag("fullScreen")) { set("fullScreen"); onClose() }
                entry("No Titlebar and Frame", checked = st.flag("noBorder")) { set("noBorder"); onClose() }
            }
            else -> {
                if (desktops.names.size > 1) entry("Move to Desktop  ›", tag = "menu-desktops") { page = "desktops" }
                if (st["resizeable"] != false) entry("Tile  ›", tag = "menu-tile") { page = "tile" }
                if (st["maximizable"] != false) entry(if (st.num("maximized").toInt() == 3) "Restore" else "Maximize") {
                    conn.send(Message.WindowCommand(info.wid, WindowAction.TOGGLE_MAXIMIZE)); onClose()
                }
                if (st["minimizable"] != false) entry("Minimize") { conn.send(Message.WindowCommand(info.wid, WindowAction.MINIMIZE)); onClose() }
                entry("Keep Above Others", checked = st.flag("keepAbove"), tag = "menu-keep-above") { set("keepAbove"); onClose() }
                entry("More Actions  ›") { page = "more" }
                if (st["closeable"] != false) entry("Close") { conn.send(Message.WindowCommand(info.wid, WindowAction.CLOSE)); onClose() }
            }
        }
    }
}

/**
 * Which window gets this device's keys: the laptop's active window (when it changes), or the one
 * last touched here. Views ask for Android's focus when they are it.
 */
object KeyboardFocus {
    var wid by mutableStateOf<Int?>(null)
}

/** Takes Android's focus if this window ([wid]) gets the keys (once attached: a new view cannot before). */
internal fun android.view.View.takeKeyboardFocus(wid: Int) {
    if (KeyboardFocus.wid != wid || isFocused) return
    post { if (KeyboardFocus.wid == wid && !isFocused) requestFocus() }
}

/** How a ⛶ window is laid out: its scale and where its client area's origin goes. */
internal class FocusLayout(val scale: Float, val originX: Float, val originY: Float)

/** A ⛶ window fills [areaW] × [areaH] (below a title bar of [top]), whole and centred. */
internal fun focusLayout(areaW: Float, areaH: Float, top: Float, client: Rect): FocusLayout {
    val cw = client.w.coerceAtLeast(1)
    val ch = client.h.coerceAtLeast(1)
    val fit = minOf(areaW / cw, areaH / ch)
    return FocusLayout(fit, (areaW - cw * fit) / 2 - client.x * fit, top + (areaH - ch * fit) / 2 - client.y * fit)
}
