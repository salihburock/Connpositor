package dev.connpositor.client

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.connpositor.protocol.Message
import kotlin.math.abs

enum class Side { LEFT, RIGHT }

/** Narrowest sidebar worth showing (one column of buttons). */
val SIDEBAR_MIN = 64.dp

/** Widest sidebar; extra free space stays empty beside the desktop. */
val SIDEBAR_MAX = 300.dp

/** Sidebar width when the mode is ALWAYS and the desktop leaves no free space. */
val SIDEBAR_FORCED = 128.dp

/** Runs sidebar actions (see [Actions]) against a connection. */
class SidebarActions(
    private val conn: HostConnection,
    private val context: Context,
    private val switchDesktop: (Int) -> Unit,
    private val toggleTouchMode: () -> Unit,
    private val openClipboard: () -> Unit,
) {
    /** Finger down: key combos go down now (and stay down while the button is held). */
    fun press(spec: String) {
        if (spec.startsWith("keys:")) KeyNames.parse(spec.removePrefix("keys:"))?.forEach { conn.send(Message.GlobalKey(it, true)) }
    }

    /** Finger up: key combos are released; every other action happens now. */
    fun release(spec: String) {
        val arg = spec.substringAfter(':', "")
        when (spec.substringBefore(':', "")) {
            "keys" -> KeyNames.parse(arg)?.reversed()?.forEach { conn.send(Message.GlobalKey(it, false)) }
            "mod" -> KeyNames.modifier(arg)?.let { conn.toggleStickyModifier(it) }
            "kde" -> conn.send(Message.InvokeShortcut(arg.substringBefore('/'), arg.substringAfter('/')))
            "app" -> conn.send(Message.Launch(arg))
            "do" -> builtin(arg)
        }
    }

    private fun builtin(name: String) {
        when (name) {
            "copy" -> conn.send(Message.ClipboardRequest(copyFirst = true))
            "paste" -> paste()
            "clipboard" -> openClipboard()
            "desktop-prev" -> switchDesktop(-1)
            "desktop-next" -> switchDesktop(1)
            "show-desktop" -> conn.send(Message.ShowDesktop)
            "launcher" -> conn.send(Message.LauncherMenu)
            "touch-mode" -> toggleTouchMode()
        }
    }

    /**
     * Paste on the laptop. If this device's clipboard changed since the clipboards were last synced
     * (something was copied here), that text is sent first; otherwise the laptop pastes its own
     * clipboard (which may be newer, e.g. copied with the laptop's keyboard).
     */
    private fun paste() {
        val text = phoneClipboard(context)
        if (text != null && text != conn.lastSyncedClip) {
            conn.lastSyncedClip = text
            conn.send(Message.ClipboardSet(text, paste = true))
        } else {
            conn.send(Message.ClipboardSet(null, paste = true))
        }
    }
}

fun phoneClipboard(context: Context): String? = runCatching {
    val cm = context.getSystemService(ClipboardManager::class.java)
    cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
}.getOrNull()?.takeIf { it.isNotEmpty() }

fun setPhoneClipboard(context: Context, text: String) {
    runCatching { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Laptop", text)) }
}

/** Puts what a sidebar "Copy" copied on the laptop onto this device's clipboard. */
@Composable
fun ClipboardBridge(conn: HostConnection) {
    val context = LocalContext.current
    LaunchedEffect(conn) {
        conn.clipboardCopied.collect { text ->
            conn.lastSyncedClip = text
            setPhoneClipboard(context, text)
            // Android 13+ shows its own clipboard confirmation.
            if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(context, "Copied from the laptop", Toast.LENGTH_SHORT).show()
        }
    }
}

/** One sidebar: a header (preset switcher on the left, settings on the right) and its controls. */
@Composable
fun SidebarColumn(
    conn: HostConnection,
    config: SidebarConfig,
    side: Side,
    width: Dp,
    actions: SidebarActions,
    onConfigChange: (SidebarConfig) -> Unit,
    onEdit: () -> Unit,
) {
    val preset = config.preset
    Column(Modifier.width(width).fillMaxHeight().background(Color(0xFF16181B))) {
        SidebarHeader(config, side, onConfigChange, onEdit)
        if (preset.gamepad) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (side == Side.LEFT) GamepadLeftHalf(conn.gamepad, width) else GamepadRightHalf(conn.gamepad, width)
            }
        } else {
            val buttons = if (side == Side.LEFT) preset.left else preset.right
            val columns = ((width - 8.dp) / 92.dp).toInt().coerceIn(1, 3)
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (row in buttons.chunked(columns)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (b in row) {
                            Box(Modifier.weight(1f)) {
                                if (b.action == "do:alt-tab") TaskSwitchButton(conn, b.label) else SideButtonView(conn, b, actions)
                            }
                        }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun SidebarHeader(config: SidebarConfig, side: Side, onConfigChange: (SidebarConfig) -> Unit, onEdit: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(36.dp).background(BreezeDark.window).padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (side == Side.LEFT) {
            val n = config.presets.size
            HeaderButton("◂") { onConfigChange(config.copy(current = (config.current - 1 + n) % n)) }
            var menu by remember { mutableStateOf(false) }
            Box(Modifier.weight(1f)) {
                Text(
                    config.preset.name, color = BreezeDark.text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).clickable { menu = true }.padding(vertical = 6.dp),
                )
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    config.presets.forEachIndexed { i, p ->
                        DropdownMenuItem(
                            text = { Text((if (i == config.current) "✓ " else "   ") + p.name) },
                            onClick = { menu = false; onConfigChange(config.copy(current = i)) },
                        )
                    }
                    DropdownMenuItem(text = { Text("Edit presets…") }, onClick = { menu = false; onEdit() })
                }
            }
            HeaderButton("▸") { onConfigChange(config.copy(current = (config.current + 1) % n)) }
        } else {
            Spacer(Modifier.weight(1f))
            HeaderButton("⚙", onEdit)
        }
    }
}

@Composable
private fun HeaderButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier.width(32.dp).fillMaxHeight().clip(RoundedCornerShape(6.dp)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = BreezeDark.dim, fontSize = 15.sp) }
}

@Composable
private fun SideButtonView(conn: HostConnection, b: SideButton, actions: SidebarActions) {
    var pressed by remember { mutableStateOf(false) }
    val sticky by conn.stickyModifiers.collectAsState()
    val latched = b.action.startsWith("mod:") && KeyNames.modifier(b.action.removePrefix("mod:")) in sticky
    val valid = Actions.describe(b.action) != null
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .height(46.dp)
            .clip(shape)
            .background(
                when {
                    pressed -> BreezeDark.accent
                    latched -> BreezeDark.accent.copy(alpha = 0.55f)
                    else -> Color(0xFF2A2E32)
                },
            )
            .border(1.dp, if (valid) Color(0x22FFFFFF) else Color(0x88DA4453), shape)
            .pointerInput(b.action) {
                awaitEachGesture {
                    awaitFirstDown().consume()
                    pressed = true
                    actions.press(b.action)
                    do {
                        val e = awaitPointerEvent()
                        e.changes.forEach { it.consume() }
                    } while (e.changes.any { it.pressed })
                    pressed = false
                    actions.release(b.action)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            b.label, color = if (valid) BreezeDark.text else BreezeDark.dim, fontSize = 13.sp,
            maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}

/**
 * Alt+Tab for a touchscreen: a tap switches to the previous window; holding keeps KWin's window
 * switcher open, and sliding the finger steps through it (right/down: next, left/up: back).
 * Releasing picks the selected window.
 */
@Composable
private fun TaskSwitchButton(conn: HostConnection, label: String) {
    var pressed by remember { mutableStateOf(false) }
    var steps by remember { mutableIntStateOf(0) }
    val stepPx = with(LocalDensity.current) { 36.dp.toPx() }
    val shape = RoundedCornerShape(8.dp)
    fun tap(vararg codes: Int) {
        codes.forEach { conn.send(Message.GlobalKey(it, true)) }
        codes.reversed().forEach { conn.send(Message.GlobalKey(it, false)) }
    }
    Box(
        Modifier
            .fillMaxWidth()
            .height(46.dp)
            .clip(shape)
            .background(if (pressed) BreezeDark.accent else Color(0xFF2A2E32))
            .border(1.dp, Color(0x22FFFFFF), shape)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    pressed = true
                    steps = 0
                    conn.send(Message.GlobalKey(KeyNames.ALT, true))
                    tap(KeyNames.TAB)
                    var travel = 0f
                    var last = down.position
                    while (true) {
                        val e = awaitPointerEvent()
                        val c = e.changes.firstOrNull { it.id == down.id } ?: break
                        c.consume()
                        if (!c.pressed) break
                        val d = c.position - last
                        last = c.position
                        travel += if (abs(d.x) >= abs(d.y)) d.x else d.y
                        while (travel >= stepPx) { travel -= stepPx; tap(KeyNames.TAB); steps++ }
                        while (travel <= -stepPx) { travel += stepPx; tap(KeyNames.SHIFT, KeyNames.TAB); steps-- }
                    }
                    conn.send(Message.GlobalKey(KeyNames.ALT, false))
                    pressed = false
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(if (pressed && steps != 0) "$label ${if (steps > 0) "+" else ""}$steps" else label, color = BreezeDark.text, fontSize = 13.sp)
    }
}

// ---------------------------------------------------------------- clipboard history

/** Plasma's clipboard history on the laptop: send an entry to this device, or paste it there. */
@Composable
fun ClipboardDialog(conn: HostConnection, onClose: () -> Unit) {
    val context = LocalContext.current
    val items by conn.clipboard.collectAsState()
    LaunchedEffect(Unit) { conn.send(Message.ClipboardRequest(copyFirst = false)) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth(0.7f).fillMaxHeight(0.9f), color = BreezeDark.window, shape = RoundedCornerShape(12.dp)) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Laptop clipboard", color = BreezeDark.text, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        val text = phoneClipboard(context)
                        if (text != null) {
                            conn.lastSyncedClip = text
                            conn.send(Message.ClipboardSet(text, paste = false))
                            conn.send(Message.ClipboardRequest(copyFirst = false))
                        } else {
                            Toast.makeText(context, "This device's clipboard is empty", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("Send this device's clipboard") }
                    TextButton(onClick = onClose) { Text("Close") }
                }
                if (items.isEmpty()) {
                    Text("Empty (or Plasma's clipboard history is off).", color = BreezeDark.dim, fontSize = 13.sp, modifier = Modifier.padding(8.dp))
                }
                LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    itemsIndexed(items) { i, text ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                .background(if (i == 0) BreezeDark.selection else Color(0xFF2A2E32)).padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text.take(600), color = BreezeDark.text, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                                maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = {
                                setPhoneClipboard(context, text)
                                conn.lastSyncedClip = text
                                conn.send(Message.ClipboardSet(text, paste = false))
                            }) { Text("Copy") }
                            TextButton(onClick = {
                                conn.lastSyncedClip = text
                                conn.send(Message.ClipboardSet(text, paste = true))
                                onClose()
                            }) { Text("Paste") }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- editor

/** Edit presets and their buttons, and the sidebar settings. Changes apply (and are saved) at once. */
@Composable
fun SidebarEditor(conn: HostConnection, config: SidebarConfig, onChange: (SidebarConfig) -> Unit, onClose: () -> Unit) {
    var editing by remember { mutableIntStateOf(config.current) }
    val index = editing.coerceIn(0, config.presets.size - 1)
    val preset = config.presets[index]
    fun update(p: SidebarPreset) = onChange(config.copy(presets = config.presets.toMutableList().also { it[index] = p }))

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth(0.96f).fillMaxHeight(0.94f), color = BreezeDark.window, shape = RoundedCornerShape(12.dp)) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Sidebars", color = BreezeDark.text, fontSize = 18.sp)
                    Spacer(Modifier.width(16.dp))
                    for (m in SidebarMode.entries) {
                        val label = when (m) { SidebarMode.AUTO -> "In free space"; SidebarMode.ALWAYS -> "Always"; SidebarMode.OFF -> "Off" }
                        Chip(label, selected = config.mode == m) { onChange(config.copy(mode = m)) }
                    }
                    Spacer(Modifier.width(16.dp))
                    Switch(checked = config.forwardController, onCheckedChange = { onChange(config.copy(forwardController = it)) })
                    Text(" Forward a game controller", color = BreezeDark.dim, fontSize = 13.sp)
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onClose) { Text("Done") }
                }
                // Presets
                Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                    config.presets.forEachIndexed { i, p -> Chip(p.name, selected = i == index) { editing = i } }
                    Chip("+ New", selected = false) {
                        val p = SidebarPreset("Preset ${config.presets.size + 1}", emptyList(), emptyList())
                        onChange(config.copy(presets = config.presets + p))
                        editing = config.presets.size
                    }
                    TextButton(onClick = { onChange(SidebarConfig(mode = config.mode, forwardController = config.forwardController)); editing = 0 }) {
                        Text("Restore default presets", color = BreezeDark.dim)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(preset.name, { update(preset.copy(name = it)) }, label = { Text("Name") }, singleLine = true, modifier = Modifier.width(220.dp))
                    Checkbox(checked = preset.gamepad, onCheckedChange = { update(preset.copy(gamepad = it)) })
                    Text("Game controller (left half / right half)", color = BreezeDark.text, fontSize = 13.sp)
                    Spacer(Modifier.weight(1f))
                    TextButton(enabled = config.current != index, onClick = { onChange(config.copy(current = index)) }) {
                        Text(if (config.current == index) "In use" else "Use")
                    }
                    TextButton(enabled = config.presets.size > 1, onClick = {
                        val rest = config.presets.filterIndexed { i, _ -> i != index }
                        onChange(config.copy(presets = rest, current = config.current.let { if (it >= index && it > 0) it - 1 else it }.coerceIn(0, rest.size - 1)))
                        editing = (index - 1).coerceAtLeast(0)
                    }) { Text("Delete preset") }
                }
                if (preset.gamepad) {
                    Text(
                        "This preset shows an Xbox-style controller: the laptop gets a virtual Xbox 360 controller " +
                            "(games and Steam see it as one).",
                        color = BreezeDark.dim, fontSize = 13.sp,
                    )
                } else {
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        ButtonList("Left sidebar", preset.left, conn, Modifier.weight(1f)) { update(preset.copy(left = it)) }
                        ButtonList("Right sidebar", preset.right, conn, Modifier.weight(1f)) { update(preset.copy(right = it)) }
                    }
                    Text(
                        "Actions: keys:Ctrl+Shift+T (held while pressed) · mod:Ctrl (sticky) · kde:kwin/Overview · " +
                            "app:org.kde.dolphin.desktop · do:" + Actions.BUILTINS.keys.joinToString("|"),
                        color = BreezeDark.dim, fontSize = 11.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        label, color = if (selected) BreezeDark.text else BreezeDark.dim, fontSize = 13.sp,
        modifier = Modifier.padding(end = 6.dp).clip(RoundedCornerShape(14.dp))
            .background(if (selected) BreezeDark.selection else Color(0xFF2A2E32))
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

@Composable
private fun ButtonList(title: String, buttons: List<SideButton>, conn: HostConnection, modifier: Modifier, onChange: (List<SideButton>) -> Unit) {
    val panel by conn.panel.collectAsState()
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = BreezeDark.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
            var menu by remember { mutableStateOf(false) }
            Box {
                TextButton(onClick = { menu = true }) { Text("+ Add") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Custom key combo…") }, onClick = { menu = false; onChange(buttons + SideButton("Keys", "keys:Ctrl+")) })
                    val apps = panel?.launchers.orEmpty().map { SideButton(it.name, "app:${it.id}") }
                    for ((group, items) in Actions.CATALOG + listOf("Pinned apps" to apps)) {
                        if (items.isEmpty()) continue
                        Text(group, color = BreezeDark.accent, fontSize = 12.sp, modifier = Modifier.padding(start = 12.dp, top = 8.dp))
                        for (b in items) {
                            DropdownMenuItem(text = { Text(b.label) }, onClick = { menu = false; onChange(buttons + b) })
                        }
                    }
                }
            }
        }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            itemsIndexed(buttons) { i, b ->
                val description = Actions.describe(b.action)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        b.label, { v -> onChange(buttons.toMutableList().also { it[i] = b.copy(label = v) }) },
                        singleLine = true, modifier = Modifier.weight(0.35f),
                    )
                    Spacer(Modifier.width(4.dp))
                    OutlinedTextField(
                        b.action, { v -> onChange(buttons.toMutableList().also { it[i] = b.copy(action = v.trim()) }) },
                        singleLine = true, isError = description == null, modifier = Modifier.weight(0.65f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        supportingText = { Text(description ?: "not a valid action", fontSize = 10.sp, maxLines = 1) },
                    )
                    HeaderButton("↑") { if (i > 0) onChange(buttons.toMutableList().also { it.add(i - 1, it.removeAt(i)) }) }
                    HeaderButton("↓") { if (i < buttons.size - 1) onChange(buttons.toMutableList().also { it.add(i + 1, it.removeAt(i)) }) }
                    HeaderButton("✕") { onChange(buttons.toMutableList().also { it.removeAt(i) }) }
                }
            }
        }
    }
}
