package dev.connpositor.client

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.connpositor.protocol.FileEntry
import dev.connpositor.protocol.Message
import kotlin.math.roundToInt

/** Native file-manager view of a host Dolphin window: Breeze icons, host thumbnails, host folders. */
@Composable
fun FilesWindow(conn: HostConnection, wid: Int, scale: Float) {
    var listing by remember { mutableStateOf<Message.FilesListing?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    // The first folder the host shows is the user's home (or the Dolphin window's folder).
    var home by remember { mutableStateOf<String?>(null) }
    DisposableEffect(wid) {
        val sink = object : WindowSink {
            override fun onFilesListing(m: Message.FilesListing) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (home == null) home = m.path
                    listing = m
                    selected = null
                }
            }
        }
        conn.addSink(wid, sink)
        onDispose { conn.removeSink(wid, sink) }
    }
    // Follow the host window's scale so the view keeps Dolphin's proportions.
    val iconDp: Dp = (64 * scale.coerceIn(0.6f, 1.4f)).dp
    val iconPx = with(LocalDensity.current) { iconDp.toPx() }.roundToInt().coerceIn(32, 256)
    val l = listing

    Column(Modifier.fillMaxSize().background(BreezeDark.view)) {
        Row(
            Modifier.fillMaxWidth().background(BreezeDark.window).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ToolButton("↑") {
                val parent = l?.path?.trimEnd('/')?.substringBeforeLast('/')?.ifEmpty { "/" }
                if (parent != null) conn.send(Message.FilesNavigate(wid, parent))
            }
            ToolButton("⌂") { home?.let { conn.send(Message.FilesNavigate(wid, it)) } }
            Spacer(Modifier.width(8.dp))
            Breadcrumbs(l?.path ?: "…") { conn.send(Message.FilesNavigate(wid, it)) }
        }
        if (l == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Loading…", color = BreezeDark.text) }
            return@Column
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(iconDp + 40.dp),
            modifier = Modifier.fillMaxSize().padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(l.entries, key = { it.name }) { e ->
                val path = l.path.trimEnd('/') + "/" + e.name
                FileTile(
                    conn, e, path, iconDp, iconPx, selected == e.name,
                    onClick = {
                        if (e.isDir) conn.send(Message.FilesNavigate(wid, path)) else selected = e.name
                    },
                    onOpen = { if (e.isDir) conn.send(Message.FilesNavigate(wid, path)) else conn.send(Message.FilesOpen(wid, path)) },
                )
            }
        }
    }
}

@Composable
private fun FileTile(
    conn: HostConnection,
    e: FileEntry,
    path: String,
    iconDp: Dp,
    iconPx: Int,
    selected: Boolean,
    onClick: () -> Unit,
    onOpen: () -> Unit,
) {
    val thumb = if (e.thumbnailable) conn.assets.thumbnail(path, if (iconPx <= 128) 128 else 256) else null
    val icon = if (thumb == null) conn.assets.icon(e.iconName, iconPx) else null
    Column(
        Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(if (selected) BreezeDark.selection else Color.Transparent)
            .combinedClickable(onClick = onClick, onDoubleClick = onOpen, onLongClick = onOpen)
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(iconDp), contentAlignment = Alignment.Center) {
            val bmp = thumb ?: icon
            if (bmp != null) Image(bmp.asImageBitmap(), contentDescription = e.name, modifier = Modifier.size(iconDp))
        }
        Spacer(Modifier.height(2.dp))
        Text(
            e.name, color = BreezeDark.text, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center, lineHeight = 14.sp,
        )
    }
}

@Composable
private fun Breadcrumbs(path: String, onNavigate: (String) -> Unit) {
    val parts = path.trim('/').split('/').filter { it.isNotEmpty() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("/", color = BreezeDark.dim, fontSize = 14.sp, modifier = Modifier.combinedClickable(onClick = { onNavigate("/") }))
        parts.forEachIndexed { i, p ->
            val target = "/" + parts.take(i + 1).joinToString("/")
            Text(
                p, color = if (i == parts.lastIndex) BreezeDark.text else BreezeDark.dim, fontSize = 14.sp,
                modifier = Modifier.padding(horizontal = 4.dp).combinedClickable(onClick = { onNavigate(target) }),
            )
            if (i < parts.lastIndex) Text("›", color = BreezeDark.dim, fontSize = 14.sp)
        }
    }
}

@Composable
private fun ToolButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier.size(32.dp).clip(RoundedCornerShape(4.dp)).combinedClickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = BreezeDark.text, fontSize = 16.sp) }
}

/** Breeze Dark palette used for client-drawn chrome. */
/**
 * The laptop's colours (BreezeDark until the host sends its own through the "theme" shell topic):
 * Compose state, so a change of scheme or accent on the laptop recolours the app at once.
 */
object BreezeDark {
    var window by mutableStateOf(Color(0xFF202326))
    var windowAlt by mutableStateOf(Color(0xFF292C30))
    var view by mutableStateOf(Color(0xFF141618))
    var text by mutableStateOf(Color(0xFFFCFCFC))
    var dim by mutableStateOf(Color(0xFFA1A9B1))
    var selection by mutableStateOf(Color(0xFF3DAEE9).copy(alpha = 0.35f))
    var accent by mutableStateOf(Color(0xFF3DAEE9))
    var titleActive by mutableStateOf(Color(0xFF292C30))
    var titleInactive by mutableStateOf(Color(0xFF202326))
    var border by mutableStateOf(Color(0xFF4C4E51))
    var menu by mutableStateOf(Color(0xFF1C1F22))
    var negative by mutableStateOf(Color(0xFFDA4453))
    var neutral by mutableStateOf(Color(0xFFF67400))
    var positive by mutableStateOf(Color(0xFF27AE60))

    /** Takes the "theme" topic's colours ("#RRGGBB"); missing or bad values keep the current ones. */
    fun apply(theme: Map<String, Any?>) {
        fun c(key: String): Color? = (theme[key] as? String)?.let { runCatching { Color(android.graphics.Color.parseColor(it)) }.getOrNull() }
        c("window")?.let { window = it }
        c("windowAlt")?.let { windowAlt = it }
        c("view")?.let { view = it }
        c("text")?.let { text = it }
        c("textInactive")?.let { dim = it }
        c("accent")?.let { accent = it }
        c("selection")?.let { selection = it.copy(alpha = 0.35f) }
        c("header")?.let { titleActive = it }
        c("headerInactive")?.let { titleInactive = it }
        c("separator")?.let { border = it }
        c("menu")?.let { menu = it }
        c("negative")?.let { negative = it }
        c("neutral")?.let { neutral = it }
        c("positive")?.let { positive = it }
    }
}
