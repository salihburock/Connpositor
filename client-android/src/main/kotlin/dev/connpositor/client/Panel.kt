package dev.connpositor.client

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.connpositor.protocol.AppEntry
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.WindowAction
import dev.connpositor.protocol.WindowInfo
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

val PANEL_HEIGHT = 44.dp

/** One task-manager entry: an application with its windows, and its pinned launcher if any. */
internal data class TaskGroup(val key: String, val icon: String, val name: String, val launcher: AppEntry?, val windows: List<WindowInfo>)

/**
 * Plasma's icons-only task manager: pinned launchers first (in the panel's order) with their running
 * windows, then other running applications in the order they appeared; windows grouped by app.
 */
internal fun taskGroups(windows: Collection<WindowInfo>, launchers: List<AppEntry>): List<TaskGroup> {
    fun keyOf(w: WindowInfo) = w.appId.ifEmpty { w.appClass.ifEmpty { "window-${w.wid}" } }
    // The Plasma panel and popups (menus, notifications) are not tasks.
    val byKey = windows.filter { !it.overlay }.sortedBy { it.wid }.groupBy(::keyOf)
    val out = ArrayList<TaskGroup>()
    for (l in launchers) {
        out += TaskGroup(l.id, l.icon, l.name, l, byKey[l.id] ?: emptyList())
    }
    for ((key, ws) in byKey) {
        if (launchers.any { it.id == key }) continue
        val first = ws.first()
        out += TaskGroup(key, first.icon.ifEmpty { first.appClass.lowercase() }, first.title, null, ws)
    }
    return out
}

/**
 * The bottom panel, laid out like the host's Plasma panel: application launcher, pager, task
 * manager, then (where Plasma has its system tray) Connpositor's own controls, the clock and
 * "show desktop".
 */
@Composable
fun Panel(
    conn: HostConnection,
    windows: Collection<WindowInfo>,
    desktops: Message.Desktops,
    touchMode: TouchMode,
    onTouchModeChange: (TouchMode) -> Unit,
    rtt: Float,
    showStats: Boolean,
    onToggleStats: () -> Unit,
    onDisconnect: () -> Unit,
    onOpenLauncher: () -> Unit,
    onOpenAppList: () -> Unit,
) {
    val panel by conn.panel.collectAsState()
    val groups = taskGroups(windows, panel?.launchers ?: emptyList())
    Row(
        Modifier.fillMaxWidth().height(PANEL_HEIGHT).background(BreezeDark.window).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        // Tap: Plasma's own launcher (Kickoff) opens on the laptop and shows up here as a popup.
        // Long-press: the searchable app list drawn by the app.
        PanelButton(onClick = onOpenLauncher, onLongClick = onOpenAppList) { HostIcon(conn, "start-here-kde", 28.dp, fallback = "◆") }
        Pager(desktops) { conn.send(Message.SetDesktop(it)) }
        Row(
            Modifier.weight(1f).fillMaxHeight().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            for (g in groups) TaskButton(conn, g)
        }
        // Where Plasma has its system tray: Connpositor's own controls.
        PanelButton(onClick = { onTouchModeChange(if (touchMode == TouchMode.POINTER) TouchMode.DIRECT else TouchMode.POINTER) }) {
            HostIcon(conn, if (touchMode == TouchMode.POINTER) "input-mouse" else "input-touchscreen", 22.dp, fallback = "☝")
        }
        PanelButton(onClick = { conn.send(Message.NewTerminal(100, 30)) }) { HostIcon(conn, "utilities-terminal", 22.dp, fallback = "›_") }
        Box(Modifier.clip(RoundedCornerShape(4.dp)).clickable(onClick = onToggleStats).padding(horizontal = 4.dp)) {
            Text(if (showStats) "%.0f ms ●".format(rtt) else "%.0f ms".format(rtt), color = BreezeDark.dim, fontSize = 10.sp)
        }
        PanelButton(onClick = onDisconnect) { HostIcon(conn, "network-disconnect", 22.dp, fallback = "⏏") }
        Clock(panel?.clockSeconds ?: false)
        PanelButton(onClick = { conn.send(Message.ShowDesktop) }) { HostIcon(conn, "user-desktop", 22.dp, fallback = "▭") }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PanelButton(width: Dp = 36.dp, onClick: () -> Unit, onLongClick: (() -> Unit)? = null, content: @Composable BoxScope.() -> Unit) {
    Box(
        Modifier.width(width).fillMaxHeight().clip(RoundedCornerShape(4.dp)).combinedClickable(onClick = onClick, onLongClick = onLongClick),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/** An icon from the host's icon theme (as on the laptop), with a text fallback while it loads. */
@Composable
fun HostIcon(conn: HostConnection, name: String, size: Dp, fallback: String = "") {
    val px = with(LocalDensity.current) { size.roundToPx() }.coerceAtLeast(16)
    val bmp = if (name.isNotEmpty()) conn.assets.icon(name, px) else null
    if (bmp != null) {
        Image(bmp.asImageBitmap(), contentDescription = name, modifier = Modifier.size(size))
    } else {
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            Text(fallback, color = BreezeDark.dim, fontSize = 12.sp, maxLines = 1)
        }
    }
}

@Composable
private fun Pager(desktops: Message.Desktops, onSelect: (Int) -> Unit) {
    if (desktops.names.size <= 1) return
    Row(Modifier.padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        desktops.names.forEachIndexed { i, _ ->
            val current = i == desktops.current
            Box(
                Modifier.size(width = 26.dp, height = 18.dp).clip(RoundedCornerShape(2.dp))
                    .background(if (current) BreezeDark.accent.copy(alpha = 0.45f) else BreezeDark.view)
                    .border(1.dp, if (current) BreezeDark.accent else BreezeDark.border, RoundedCornerShape(2.dp))
                    .clickable { onSelect(i) },
                contentAlignment = Alignment.Center,
            ) { Text("${i + 1}", color = if (current) BreezeDark.text else BreezeDark.dim, fontSize = 10.sp) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TaskButton(conn: HostConnection, g: TaskGroup) {
    var menu by remember { mutableStateOf(false) }
    val active = g.windows.any { it.active && !it.minimized }
    val running = g.windows.isNotEmpty()
    fun open(w: WindowInfo) {
        conn.send(Message.WindowCommand(w.wid, if (w.minimized) WindowAction.UNMINIMIZE else WindowAction.ACTIVATE))
    }
    Box(
        Modifier.width(44.dp).fillMaxHeight().clip(RoundedCornerShape(4.dp))
            .background(if (active) BreezeDark.accent.copy(alpha = 0.18f) else Color.Transparent)
            .combinedClickable(
                onClick = {
                    when {
                        !running -> g.launcher?.let { conn.send(Message.Launch(it.id)) }
                        g.windows.size == 1 -> {
                            val w = g.windows.first()
                            // Like Plasma: clicking the active task minimises it.
                            if (w.active && !w.minimized) conn.send(Message.WindowCommand(w.wid, WindowAction.MINIMIZE)) else open(w)
                        }
                        else -> menu = true
                    }
                },
                onLongClick = { menu = true },
            ),
        contentAlignment = Alignment.Center,
    ) {
        HostIcon(conn, g.icon, 28.dp, fallback = g.name.take(2))
        if (running) {
            // Plasma's indicator line; one segment per window (up to three).
            Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 2.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                repeat(g.windows.size.coerceAtMost(3)) {
                    Box(
                        Modifier.size(width = if (g.windows.size == 1) 24.dp else 8.dp, height = 2.dp)
                            .background(if (active) BreezeDark.accent else BreezeDark.dim),
                    )
                }
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, modifier = Modifier.background(BreezeDark.titleActive)) {
            for (w in g.windows) {
                DropdownMenuItem(
                    text = {
                        Text(
                            (if (w.minimized) "▁ " else "") + w.title, color = if (w.active) BreezeDark.accent else BreezeDark.text,
                            fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 320.dp),
                        )
                    },
                    onClick = { menu = false; open(w) },
                )
            }
            g.launcher?.let { l ->
                DropdownMenuItem(
                    text = { Text(if (running) "New ${l.name} window" else "Start ${l.name}", color = BreezeDark.dim, fontSize = 13.sp) },
                    onClick = { menu = false; conn.send(Message.Launch(l.id)) },
                )
            }
            for (w in g.windows) {
                DropdownMenuItem(
                    text = { Text("Close: ${w.title}", color = BreezeDark.dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 320.dp)) },
                    onClick = { menu = false; conn.send(Message.WindowCommand(w.wid, WindowAction.CLOSE)) },
                )
            }
        }
    }
}

@Composable
private fun Clock(seconds: Boolean) {
    var now by remember { mutableStateOf(Date()) }
    LaunchedEffect(seconds) {
        while (true) {
            now = Date()
            delay(if (seconds) 1000L - System.currentTimeMillis() % 1000 else 60_000L - System.currentTimeMillis() % 60_000)
        }
    }
    val time = DateFormat.getTimeInstance(if (seconds) DateFormat.MEDIUM else DateFormat.SHORT).format(now)
    val date = DateFormat.getDateInstance(DateFormat.SHORT).format(now)
    Column(Modifier.padding(horizontal = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(time, color = BreezeDark.text, fontSize = 12.sp, maxLines = 1)
        Text(date, color = BreezeDark.text, fontSize = 10.sp, maxLines = 1)
    }
}

/** Plasma's application launcher: installed apps of the host, searchable; tapping one starts it there. */
@Composable
fun Launcher(conn: HostConnection, onClose: () -> Unit) {
    val apps by conn.apps.collectAsState()
    val panel by conn.panel.collectAsState()
    var query by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { conn.send(Message.AppsRequest) }
    BackHandler(onBack = onClose)
    Box(Modifier.fillMaxSize().background(Color(0x66000000)).clickable(onClick = onClose), contentAlignment = Alignment.BottomStart) {
        Column(
            Modifier.padding(6.dp).widthIn(max = 520.dp).fillMaxWidth().fillMaxHeight(0.85f)
                .clip(RoundedCornerShape(8.dp)).background(BreezeDark.window).border(1.dp, BreezeDark.border, RoundedCornerShape(8.dp))
                .clickable(enabled = false) {}.padding(8.dp),
        ) {
            BasicTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                textStyle = TextStyle(color = BreezeDark.text, fontSize = 15.sp),
                cursorBrush = SolidColor(BreezeDark.accent),
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(BreezeDark.view)
                    .border(1.dp, BreezeDark.accent.copy(alpha = 0.6f), RoundedCornerShape(6.dp)).padding(10.dp).focusRequester(focus),
                decorationBox = { inner ->
                    if (query.isEmpty()) Text("Search…", color = BreezeDark.dim, fontSize = 15.sp)
                    inner()
                },
            )
            Spacer(Modifier.height(8.dp))
            val q = query.trim().lowercase()
            val shown = if (q.isEmpty()) {
                // Pinned apps first, then everything.
                val pinned = panel?.launchers ?: emptyList()
                pinned + apps.filter { a -> pinned.none { it.id == a.id } }
            } else {
                apps.filter { a -> listOf(a.name, a.genericName, a.keywords, a.id).any { it.lowercase().contains(q) } }
                    .sortedBy { if (it.name.lowercase().startsWith(q)) 0 else 1 }
            }
            if (apps.isEmpty()) Text("Loading applications…", color = BreezeDark.dim, fontSize = 13.sp)
            LazyVerticalGrid(columns = GridCells.Adaptive(88.dp), modifier = Modifier.fillMaxSize()) {
                items(shown, key = { it.id }) { a ->
                    Column(
                        Modifier.padding(2.dp).clip(RoundedCornerShape(6.dp)).clickable {
                            conn.send(Message.Launch(a.id))
                            onClose()
                        }.padding(6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        HostIcon(conn, a.icon, 40.dp, fallback = a.name.take(2))
                        Spacer(Modifier.height(4.dp))
                        Text(
                            a.name, color = BreezeDark.text, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center, lineHeight = 13.sp,
                        )
                    }
                }
            }
        }
    }
}
