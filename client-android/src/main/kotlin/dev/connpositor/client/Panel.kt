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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.connpositor.protocol.AppEntry
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.TrayItemInfo
import dev.connpositor.protocol.TrayMenuEntry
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

/** Which taskbar the tablet shows. */
enum class TaskbarMode(val label: String) {
    /** Connpositor's own (below), drawn by the app; Plasma's panel is not shown. */
    APP("Connpositor's taskbar"),
    /** The laptop's Plasma panel, docked under the desktop at the full width. */
    PLASMA("The laptop's Plasma panel"),
    /** Connpositor's taskbar, and Plasma's panel where it is on the desktop. */
    BOTH("Both");

    fun save(context: android.content.Context) {
        context.getSharedPreferences("connpositor", android.content.Context.MODE_PRIVATE).edit().putString("taskbar", name).apply()
    }

    companion object {
        fun load(context: android.content.Context): TaskbarMode =
            context.getSharedPreferences("connpositor", android.content.Context.MODE_PRIVATE).getString("taskbar", null)
                ?.let { n -> entries.firstOrNull { it.name == n } } ?: BOTH
    }
}

/** Connpositor's own settings and actions, for its menu (in either taskbar). */
class ConnpositorMenuState(
    val taskbar: TaskbarMode,
    val onTaskbarChange: (TaskbarMode) -> Unit,
    val touchMode: TouchMode,
    val onTouchModeChange: (TouchMode) -> Unit,
    val showStats: Boolean,
    val onToggleStats: () -> Unit,
    val onDisconnect: () -> Unit,
    val onOpenSidebars: () -> Unit,
    val onOpenApps: () -> Unit,
    val penTablet: Boolean = true,
    val onPenTabletChange: (Boolean) -> Unit = {},
    val onOpenUsb: () -> Unit = {},
)

/**
 * Connpositor's menu: which taskbar to show, the sidebars; [full] (under Plasma's panel, where
 * Connpositor's taskbar and its buttons are not shown) adds those buttons' actions.
 */
@Composable
fun ConnpositorMenu(conn: HostConnection, m: ConnpositorMenuState, full: Boolean) {
    var open by remember { mutableStateOf(false) }
    Box {
        PanelButton(onClick = { open = true }) { HostIcon(conn, "application-menu", 22.dp, fallback = "☰") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.background(BreezeDark.titleActive)) {
            Text("Taskbar", color = BreezeDark.dim, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
            for (t in TaskbarMode.entries) MenuEntry((if (t == m.taskbar) "● " else "○ ") + t.label) { open = false; m.onTaskbarChange(t) }
            MenuEntry(if (m.penTablet) "Pen: drawing tablet (pressure). Switch to mouse" else "Pen: mouse. Switch to drawing tablet") {
                open = false
                m.onPenTabletChange(!m.penTablet)
            }
            MenuEntry("Sidebars and game controller…") { open = false; m.onOpenSidebars() }
            MenuEntry("USB devices…") { open = false; m.onOpenUsb() }
            if (full) {
                MenuEntry("Applications…") { open = false; m.onOpenApps() }
                MenuEntry(if (m.touchMode == TouchMode.POINTER) "Touch works like a touchpad: switch to direct" else "Touch is direct: switch to touchpad") {
                    open = false
                    m.onTouchModeChange(if (m.touchMode == TouchMode.POINTER) TouchMode.DIRECT else TouchMode.POINTER)
                }
                MenuEntry("New terminal") { open = false; conn.send(Message.NewTerminal(100, 30)) }
                MenuEntry(if (m.showStats) "Hide video statistics" else "Show video statistics") { open = false; m.onToggleStats() }
                MenuEntry("Disconnect") { open = false; m.onDisconnect() }
            }
        }
    }
}

@Composable
private fun MenuEntry(text: String, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(text, color = BreezeDark.text, fontSize = 13.sp) }, onClick = onClick)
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
    rtt: Float,
    menu: ConnpositorMenuState,
    onOpenLauncher: () -> Unit,
    onOpenAppList: () -> Unit,
) {
    val panel by conn.panel.collectAsState()
    val groups = taskGroups(windows, panel?.launchers ?: emptyList())
    Row(
        Modifier.fillMaxWidth().height(PANEL_HEIGHT).background(BreezeDark.window).padding(horizontal = 4.dp).testTag("taskbar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        // Tap: the application launcher drawn here (opens at once). Long-press: Plasma's own
        // launcher (Kickoff), which opens on the laptop and shows up here as a popup.
        PanelButton(onClick = onOpenAppList, onLongClick = onOpenLauncher) { HostIcon(conn, "start-here-kde", 28.dp, fallback = "◆") }
        Pager(desktops) { conn.send(Message.SetDesktop(it)) }
        Row(
            Modifier.weight(1f).fillMaxHeight().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            for (g in groups) TaskButton(conn, g)
        }
        // Plasma's system tray: the applications' icons (passive ones behind the expander), then
        // Connpositor's own controls.
        SystemTrayIcons(conn)
        ShellTrayIcons(conn)
        PanelButton(onClick = { menu.onTouchModeChange(if (menu.touchMode == TouchMode.POINTER) TouchMode.DIRECT else TouchMode.POINTER) }) {
            HostIcon(conn, if (menu.touchMode == TouchMode.POINTER) "input-mouse" else "input-touchscreen", 22.dp, fallback = "☝")
        }
        PanelButton(onClick = { conn.send(Message.NewTerminal(100, 30)) }) { HostIcon(conn, "utilities-terminal", 22.dp, fallback = "›_") }
        Box(Modifier.clip(RoundedCornerShape(4.dp)).clickable(onClick = menu.onToggleStats).padding(horizontal = 4.dp)) {
            Text(if (menu.showStats) "%.0f ms ●".format(rtt) else "%.0f ms".format(rtt), color = BreezeDark.dim, fontSize = 10.sp)
        }
        PanelButton(onClick = menu.onDisconnect) { HostIcon(conn, "network-disconnect", 22.dp, fallback = "⏏") }
        ConnpositorMenu(conn, menu, full = false)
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
        // Named like the icon, so it can be found (screen readers, tests) before the icon arrives.
        Box(
            Modifier.size(size).then(if (name.isNotEmpty()) Modifier.semantics { contentDescription = name } else Modifier),
            contentAlignment = Alignment.Center,
        ) {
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

/** Plasma's session actions as the launcher offers them, with what they mean for a remote device ("session" topic). */
private enum class SessionAction(val label: String, val icon: String, val action: String, val warning: String) {
    LOCK("Lock", "system-lock-screen", "lock", "Lock the laptop's screen? Unlock it from here by typing the password."),
    LOGOUT("Log Out", "system-log-out", "logout", "Log out of the laptop? Connpositor stops with the session, so this device disconnects."),
    SLEEP("Sleep", "system-suspend", "sleep", "Put the laptop to sleep? This device disconnects, and the laptop has to be woken on the laptop itself."),
    RESTART("Restart", "system-reboot", "reboot", "Restart the laptop? This device disconnects until Connpositor runs again after the login."),
    SHUTDOWN("Shut Down", "system-shutdown", "shutdown", "Shut down the laptop? It can only be turned on again on the laptop itself."),
}

private const val FAVORITES = "Favorites"
private const val ALL_APPS = "All Applications"

/** Icons of Plasma's launcher categories (its .directory files). */
private fun categoryIcon(c: String) = when (c) {
    FAVORITES -> "favorite"
    ALL_APPS -> "applications-all"
    "Development" -> "applications-development"
    "Education" -> "applications-education"
    "Games" -> "applications-games"
    "Graphics" -> "applications-graphics"
    "Help" -> "system-help"
    "Internet" -> "applications-internet"
    "Multimedia" -> "applications-multimedia"
    "Office" -> "applications-office"
    "Science & Math" -> "applications-science"
    "System" -> "applications-system"
    "Utilities" -> "applications-utilities"
    else -> "applications-other"
}

/** Apps whose name, description, keywords or id match [query], names starting with it first. */
internal fun searchApps(apps: List<AppEntry>, query: String): List<AppEntry> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return emptyList()
    return apps.filter { a -> listOf(a.name, a.genericName, a.keywords, a.id).any { it.lowercase().contains(q) } }
        .sortedWith(compareBy({ !it.name.lowercase().startsWith(q) }, { !it.name.lowercase().contains(q) }, { it.name.lowercase() }))
}

/**
 * Plasma's application launcher (Kickoff), drawn here so it opens at once: favorites, all
 * applications and the launcher's categories, search, and the session actions (each asked first:
 * on a remote device, sleep or shut down cannot be undone from here). Tapping an app starts it on
 * the laptop.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Launcher(conn: HostConnection, onClose: () -> Unit) {
    val apps by conn.apps.collectAsState()
    val favoriteIds by conn.favorites.collectAsState()
    val state by conn.state.collectAsState()
    var query by remember { mutableStateOf("") }
    var section by remember { mutableStateOf(FAVORITES) }
    var confirm by remember { mutableStateOf<SessionAction?>(null) }
    val focus = remember { FocusRequester() }
    val hasKeyboard = androidx.compose.ui.platform.LocalConfiguration.current.keyboard != android.content.res.Configuration.KEYBOARD_NOKEYS
    LaunchedEffect(Unit) {
        conn.send(Message.AppsRequest)
        // With a keyboard, typing searches at once (as in Kickoff); without one the on-screen
        // keyboard would cover the list, so it waits for a tap on the field.
        if (hasKeyboard) runCatching { focus.requestFocus() }
    }
    BackHandler(onBack = onClose)
    val byId = remember(apps) { apps.associateBy { it.id } }
    val favorites = favoriteIds.mapNotNull { byId[it] }
    val categories = remember(apps) { apps.flatMap { it.categories }.distinct().sorted() }
    fun launch(a: AppEntry) {
        conn.send(Message.Launch(a.id))
        onClose()
    }
    val results = searchApps(apps, query)

    Box(
        Modifier.fillMaxSize().background(Color(0x66000000)).clickable(onClick = onClose)
            .onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyDown && e.key == Key.Escape) { onClose(); true } else false
            },
        contentAlignment = Alignment.BottomStart,
    ) {
        Column(
            Modifier.padding(6.dp).widthIn(max = 760.dp).fillMaxWidth().fillMaxHeight(0.85f).heightIn(max = 620.dp)
                .clip(RoundedCornerShape(8.dp)).background(BreezeDark.window).border(1.dp, BreezeDark.border, RoundedCornerShape(8.dp))
                .clickable(enabled = false) {},
        ) {
            // Header: who/where, and the search field.
            Row(Modifier.fillMaxWidth().background(BreezeDark.view).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                HostIcon(conn, "user-identity", 32.dp, fallback = "●")
                Spacer(Modifier.width(8.dp))
                Text((state as? ConnState.Connected)?.hostName ?: "", color = BreezeDark.text, fontSize = 15.sp, maxLines = 1, modifier = Modifier.widthIn(max = 200.dp))
                Spacer(Modifier.width(16.dp))
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = TextStyle(color = BreezeDark.text, fontSize = 15.sp),
                    cursorBrush = SolidColor(BreezeDark.accent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { results.firstOrNull()?.let(::launch) }),
                    modifier = Modifier.weight(1f).clip(RoundedCornerShape(6.dp)).background(BreezeDark.window)
                        .border(1.dp, BreezeDark.accent.copy(alpha = 0.6f), RoundedCornerShape(6.dp)).padding(9.dp).focusRequester(focus),
                    decorationBox = { inner ->
                        if (query.isEmpty()) Text("Search…", color = BreezeDark.dim, fontSize = 15.sp)
                        inner()
                    },
                )
            }
            Row(Modifier.weight(1f).fillMaxWidth()) {
                if (query.isNotBlank()) {
                    AppList(conn, results, highlightFirst = true, onLaunch = ::launch, empty = "No applications match “${query.trim()}”")
                } else {
                    // Categories, as in Kickoff's sidebar.
                    Column(Modifier.width(210.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
                        for (c in listOf(FAVORITES, ALL_APPS) + categories) {
                            val selected = c == section
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 1.dp).clip(RoundedCornerShape(4.dp))
                                    .background(if (selected) BreezeDark.accent.copy(alpha = 0.25f) else Color.Transparent)
                                    .clickable { section = c }.padding(horizontal = 8.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                HostIcon(conn, categoryIcon(c), 22.dp, fallback = "▪")
                                Spacer(Modifier.width(8.dp))
                                Text(c, color = BreezeDark.text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    Box(Modifier.width(1.dp).fillMaxHeight().background(BreezeDark.border))
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        when {
                            apps.isEmpty() -> Text("Loading applications…", color = BreezeDark.dim, fontSize = 13.sp, modifier = Modifier.padding(12.dp))
                            section == FAVORITES -> AppGrid(conn, favorites, ::launch)
                            section == ALL_APPS -> AppList(conn, apps, letters = true, onLaunch = ::launch)
                            else -> AppList(conn, apps.filter { section in it.categories }, onLaunch = ::launch)
                        }
                    }
                }
            }
            // Footer: the session actions, as at the bottom of Kickoff.
            Row(
                Modifier.fillMaxWidth().background(BreezeDark.view).padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Applications", color = BreezeDark.dim, fontSize = 12.sp)
                Spacer(Modifier.weight(1f))
                for (a in SessionAction.entries) {
                    Row(
                        Modifier.clip(RoundedCornerShape(4.dp)).clickable { confirm = a }.padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        HostIcon(conn, a.icon, 18.dp, fallback = "⏻")
                        Spacer(Modifier.width(4.dp))
                        Text(a.label, color = BreezeDark.text, fontSize = 12.sp, maxLines = 1)
                    }
                }
            }
        }
        confirm?.let { a ->
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { confirm = null },
                containerColor = BreezeDark.window,
                title = { Text(a.label, color = BreezeDark.text) },
                text = { Text(a.warning, color = BreezeDark.text) },
                confirmButton = {
                    androidx.compose.material3.TextButton(onClick = {
                        confirm = null
                        conn.shellAction("session", a.action, mapOf("confirmed" to true))
                        onClose()
                    }) { Text(a.label) }
                },
                dismissButton = { androidx.compose.material3.TextButton(onClick = { confirm = null }) { Text("Cancel") } },
            )
        }
    }
}

/** Kickoff's favorites: a grid of big icons. */
@Composable
private fun AppGrid(conn: HostConnection, apps: List<AppEntry>, onLaunch: (AppEntry) -> Unit) {
    if (apps.isEmpty()) {
        Text("No favorites (add them in the launcher on the laptop).", color = BreezeDark.dim, fontSize = 13.sp, modifier = Modifier.padding(12.dp))
        return
    }
    LazyVerticalGrid(columns = GridCells.Adaptive(104.dp), modifier = Modifier.fillMaxSize().padding(6.dp)) {
        items(apps, key = { it.id }) { a ->
            Column(
                Modifier.padding(2.dp).clip(RoundedCornerShape(6.dp)).clickable { onLaunch(a) }.padding(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                HostIcon(conn, a.icon, 48.dp, fallback = a.name.take(2))
                Spacer(Modifier.height(6.dp))
                Text(a.name, color = BreezeDark.text, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, lineHeight = 14.sp)
            }
        }
    }
}

/** Kickoff's application lists: icon, name and description; with [letters], under initial letters. */
@Composable
private fun AppList(
    conn: HostConnection,
    apps: List<AppEntry>,
    onLaunch: (AppEntry) -> Unit,
    letters: Boolean = false,
    highlightFirst: Boolean = false,
    empty: String = "",
) {
    if (apps.isEmpty()) {
        if (empty.isNotEmpty()) Text(empty, color = BreezeDark.dim, fontSize = 13.sp, modifier = Modifier.padding(12.dp))
        return
    }
    val sorted = if (letters || !highlightFirst) apps.sortedBy { it.name.lowercase() } else apps
    LazyColumn(Modifier.fillMaxSize().padding(vertical = 4.dp)) {
        var last = ""
        sorted.forEachIndexed { i, a ->
            val letter = a.name.take(1).uppercase().let { if (it.firstOrNull()?.isLetter() == true) it else "#" }
            if (letters && letter != last) {
                last = letter
                item(key = "letter-$letter") {
                    Text(letter, color = BreezeDark.accent, fontSize = 12.sp, modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 2.dp))
                }
            }
            item(key = a.id) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 4.dp).clip(RoundedCornerShape(4.dp))
                        .background(if (highlightFirst && i == 0) BreezeDark.accent.copy(alpha = 0.25f) else Color.Transparent)
                        .clickable { onLaunch(a) }.padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HostIcon(conn, a.icon, 32.dp, fallback = a.name.take(2))
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(a.name, color = BreezeDark.text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (a.genericName.isNotBlank() && a.genericName != a.name) {
                            Text(a.genericName, color = BreezeDark.dim, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

/**
 * The applications' tray icons, as in Plasma's system tray: tap activates the application (or
 * opens the menu of an item that is only a menu), long-press opens its menu. Items the application
 * marks passive are behind the expander, as Plasma keeps them.
 */
@Composable
private fun SystemTrayIcons(conn: HostConnection) {
    val items by conn.tray.collectAsState()
    val shown = items.filter { it.status != TrayItemInfo.PASSIVE }
    val hidden = items.filter { it.status == TrayItemInfo.PASSIVE }
    if (hidden.isNotEmpty()) {
        var open by remember { mutableStateOf(false) }
        Box {
            PanelButton(width = 24.dp, onClick = { open = true }) { Text("▴", color = BreezeDark.dim, fontSize = 14.sp) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.background(BreezeDark.titleActive)) {
                for (t in hidden) {
                    var menuOpen by remember(t.key) { mutableStateOf(false) }
                    Box {
                        DropdownMenuItem(
                            text = { Text(t.title, color = BreezeDark.text, fontSize = 13.sp, maxLines = 1) },
                            leadingIcon = { HostIcon(conn, t.icon, 20.dp, fallback = t.title.take(1)) },
                            onClick = {
                                if (t.itemIsMenu && t.hasMenu) menuOpen = true
                                else { open = false; conn.send(Message.TrayActivate(t.key, Message.TrayActivate.ACTIVATE)) }
                            },
                        )
                        if (t.hasMenu) TrayMenu(conn, t, menuOpen) { menuOpen = false; open = false }
                    }
                }
            }
        }
    }
    for (t in shown) TrayIcon(conn, t)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TrayIcon(conn: HostConnection, t: TrayItemInfo) {
    var menuOpen by remember(t.key) { mutableStateOf(false) }
    Box {
        Box(
            Modifier.width(32.dp).fillMaxHeight().clip(RoundedCornerShape(4.dp))
                .background(if (t.status == TrayItemInfo.ATTENTION) BreezeDark.accent.copy(alpha = 0.25f) else Color.Transparent)
                .combinedClickable(
                    onClick = {
                        if (t.itemIsMenu && t.hasMenu) menuOpen = true
                        else conn.send(Message.TrayActivate(t.key, Message.TrayActivate.ACTIVATE))
                    },
                    onLongClick = {
                        if (t.hasMenu) menuOpen = true
                        else conn.send(Message.TrayActivate(t.key, Message.TrayActivate.CONTEXT))
                    },
                ),
            contentAlignment = Alignment.Center,
        ) { HostIcon(conn, t.icon, 22.dp, fallback = t.title.take(1)) }
        if (t.hasMenu) TrayMenu(conn, t, menuOpen) { menuOpen = false }
    }
}

/**
 * A tray item's menu (the application's own, DBusMenu), drawn here: one level at a time, a
 * submenu replacing it with a way back. Entries come from the host when the menu opens (the
 * application may fill them only then); a tap clicks the entry there.
 */
@Composable
private fun TrayMenu(conn: HostConnection, t: TrayItemInfo, expanded: Boolean, onClose: () -> Unit) {
    val menus by conn.trayMenus.collectAsState()
    var path by remember(t.key) { mutableStateOf(listOf(0)) }
    val level = path.last()
    LaunchedEffect(expanded, level) {
        if (expanded) conn.send(Message.TrayMenuRequest(t.key, level))
        else path = listOf(0)
    }
    DropdownMenu(expanded = expanded, onDismissRequest = onClose, modifier = Modifier.background(BreezeDark.titleActive).widthIn(min = 200.dp)) {
        if (level == 0 && t.tooltip.isNotBlank()) {
            Text(t.tooltip, color = BreezeDark.dim, fontSize = 11.sp, maxLines = 4, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp).widthIn(max = 320.dp))
        }
        if (level != 0) {
            DropdownMenuItem(text = { Text("‹ Back", color = BreezeDark.dim, fontSize = 13.sp) }, onClick = { path = path.dropLast(1) })
        }
        // The whole menu arrives with the top level; a submenu's own answer replaces its part.
        val entries = (menus[t.key to level] ?: menus[t.key to 0]?.let { all -> all.filter { it.parent == level } })
            ?.filter { it.parent == level }
        when {
            entries == null -> Text("…", color = BreezeDark.dim, fontSize = 13.sp, modifier = Modifier.padding(12.dp))
            entries.isEmpty() -> Text("(empty)", color = BreezeDark.dim, fontSize = 13.sp, modifier = Modifier.padding(12.dp))
            else -> for (e in entries) {
                if (e.kind == TrayMenuEntry.SEPARATOR) {
                    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).height(1.dp).background(BreezeDark.border))
                    continue
                }
                val mark = when (e.kind) {
                    TrayMenuEntry.CHECK -> if (e.checked) "☑ " else "☐ "
                    TrayMenuEntry.RADIO -> if (e.checked) "◉ " else "○ "
                    else -> ""
                }
                DropdownMenuItem(
                    text = {
                        Text(
                            mark + e.label + if (e.submenu) "  ›" else "",
                            color = if (e.enabled) BreezeDark.text else BreezeDark.dim, fontSize = 13.sp, maxLines = 1,
                        )
                    },
                    leadingIcon = if (e.icon.isNotEmpty()) ({ HostIcon(conn, e.icon, 18.dp) }) else null,
                    enabled = e.enabled,
                    onClick = {
                        if (e.submenu) path = path + e.id
                        else {
                            conn.send(Message.TrayMenuClick(t.key, e.id))
                            onClose()
                        }
                    },
                )
            }
        }
    }
}
