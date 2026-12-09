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
import androidx.compose.ui.zIndex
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
    val currentTouchMode by rememberUpdatedState(touchMode)

    var launcherOpen by remember { mutableStateOf(false) }

    // Sidebars with shortcut buttons or a game controller, in the space beside the desktop.
    val context = androidx.compose.ui.platform.LocalContext.current
    var sidebars by remember { mutableStateOf(SidebarConfig.load(context)) }
    val updateSidebars: (SidebarConfig) -> Unit = { sidebars = it; it.save(context) }
    var editorOpen by remember { mutableStateOf(false) }
    var clipboardOpen by remember { mutableStateOf(false) }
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

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().background(Color.Black)) {
      BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        val sideW = sidebarWidth(sidebars.mode, maxWidth, maxHeight - TITLE_HEIGHT, screen)
        Row(Modifier.fillMaxSize()) {
        if (sideW > 0.dp) SidebarColumn(conn, sidebars, Side.LEFT, sideW, sidebarActions, updateSidebars) { editorOpen = true }
        BoxWithConstraints(
            Modifier.weight(1f).fillMaxHeight().background(WALLPAPER)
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

            // The laptop's wallpaper over the area of its screen, like Plasma's "scaled and cropped".
            wallpaper?.let { bmp ->
                androidx.compose.foundation.Image(
                    bmp.asImageBitmap(), contentDescription = null,
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    modifier = Modifier
                        .offset { IntOffset(originX.roundToInt(), originY.roundToInt()) }
                        .size(with(density) { (sw * scale).toDp() }, with(density) { (sh * scale).toDp() }),
                )
            }
            val visible = windows.values.filter { !it.minimized }.sortedBy { it.stack }
            // Only video windows that can actually be seen get a live decoder (top-most first, up to
            // the device's limit); covered ones and the rest show a placeholder.
            val live = liveVideoWindows(windows.values, screen, maxDecoders, decoderPixels)

            if (focused != null && focused !in windows) focused = null
            visible.forEachIndexed { z, w ->
                // Keyed by window id so each window keeps its own views when the stacking order changes.
                key(w.wid) {
                    val isFocused = w.wid == focused
                    if (focused == null || isFocused) {
                        // In focus mode the window is laid out as if the host client area filled the tablet.
                        val fScale = if (isFocused) minOf(areaW / w.client.w.coerceAtLeast(1), areaH / w.client.h.coerceAtLeast(1)) else scale
                        val fOriginX = if (isFocused) (areaW - w.client.w * fScale) / 2 - w.client.x * fScale else originX
                        val fOriginY = if (isFocused) with(density) { TITLE_HEIGHT.toPx() } + (areaH - w.client.h * fScale) / 2 - w.client.y * fScale else originY
                        WindowFrame(
                            conn = conn,
                            info = w,
                            scale = fScale,
                            originX = fOriginX,
                            originY = fOriginY,
                            z = if (isFocused) 1000f else z.toFloat(),
                            live = w.kind != WindowKind.VIDEO || w.wid in live || isFocused,
                            touchMode = { currentTouchMode },
                            showStats = showStats,
                            focused = isFocused,
                            onToggleFocus = { focused = if (isFocused) null else w.wid },
                        )
                    }
                }
            }
        }
        if (sideW > 0.dp) SidebarColumn(conn, sidebars, Side.RIGHT, sideW, sidebarActions, updateSidebars) { editorOpen = true }
        }
      }
        Panel(
            conn = conn,
            windows = windows.values,
            desktops = desktops,
            touchMode = touchMode,
            onTouchModeChange = onTouchModeChange,
            rtt = rtt,
            showStats = showStats,
            onToggleStats = { showStats = !showStats },
            onDisconnect = onDisconnect,
            onOpenLauncher = { conn.send(Message.LauncherMenu) },
            onOpenAppList = { launcherOpen = true },
        )
    }
    if (launcherOpen) Launcher(conn, onClose = { launcherOpen = false })
    if (editorOpen) SidebarEditor(conn, sidebars, updateSidebars, onClose = { editorOpen = false })
    if (clipboardOpen) ClipboardDialog(conn, onClose = { clipboardOpen = false })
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
                    .pointerInput(info.wid, focused) {
                        if (focused) return@pointerInput
                        detectDragGestures(
                            onDragStart = { activate() },
                            onDragEnd = { sendGeometry() },
                        ) { change, amount ->
                            change.consume()
                            dragDx += amount.x / currentScale
                            dragDy += amount.y / currentScale
                        }
                    }
                    .pointerInput(info.wid) {
                        detectTapGestures(
                            onTap = { activate() },
                            onDoubleTap = { conn.send(Message.WindowCommand(currentInfo.wid, WindowAction.TOGGLE_MAXIMIZE)) },
                        )
                    }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(kindBadge(info.kind), color = BreezeDark.accent, fontSize = 11.sp)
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
        Box(Modifier.fillMaxSize().background(BreezeDark.view), contentAlignment = Alignment.Center) {
            Text("Paused (decoder limit) — raise to stream", color = BreezeDark.dim, fontSize = 12.sp)
        }
        return
    }
    when (info.kind) {
        WindowKind.VIDEO -> {
            var stats by remember { mutableStateOf("") }
            var view by remember { mutableStateOf<VideoWindowView?>(null) }
            AndroidView(
                factory = { ctx -> VideoWindowView(ctx, conn, info.wid, touchMode).also { view = it } },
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
            if (!info.overlay) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
                Text(
                    "⌨", color = BreezeDark.dim, fontSize = 16.sp,
                    modifier = Modifier.padding(4.dp).clip(RoundedCornerShape(4.dp)).background(Color(0x66000000))
                        .clickable { view?.showKeyboard() }.padding(horizontal = 6.dp),
                )
            }
        }
        WindowKind.TERMINAL -> AndroidView(
            factory = { ctx -> RemoteTerminalView(ctx, conn, info.wid, clientOwned = info.virtual) },
            modifier = Modifier.fillMaxSize(),
            onRelease = { it.detach() },
        )
        WindowKind.FILES -> FilesWindow(conn, info.wid, scale)
        WindowKind.WEB -> WebWindow(conn, info.wid)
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
}

private val WALLPAPER = Brush.linearGradient(listOf(Color(0xFF1B2838), Color(0xFF0F1A24), Color(0xFF152B36)))
