package dev.connpositor.client

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** Plasma's notifications tray icon: off in Do Not Disturb, "active" while there are unread ones. */
internal fun notificationsIcon(dnd: Boolean, unread: Boolean) = when {
    dnd -> "notifications-disabled"
    unread -> "notification-active"
    else -> "notification-inactive"
}

/** Ids the user has seen (opened the list, or the popup went by); app-wide, like ShellUi. */
object NotificationState {
    val seen = HashSet<Long>()
    var initialised by mutableStateOf(false)
    val popups = mutableStateListOf<Long>()
    var lastOpened by mutableStateOf(0L)
}

private fun Map<String, Any?>.id() = (this["id"] as? Number)?.toLong() ?: -1L

/**
 * New notifications as popups, as Plasma shows them: bottom right above the panel, 324 dp wide, the
 * newest on top, gone after 5 s (critical ones stay); none during Do Not Disturb (but critical
 * ones). Tapping one runs its default action on the laptop (and raises the application there).
 */
@Composable
fun NotificationPopups(conn: HostConnection) {
    val shell by conn.shell.collectAsState()
    val n = shell["notifications"] ?: return
    val items = n.objects("items")
    LaunchedEffect(items.map { it.id() }) {
        // What was there when the device connected is history, not news.
        if (!NotificationState.initialised) {
            items.forEach { NotificationState.seen += it.id() }
            NotificationState.initialised = true
            return@LaunchedEffect
        }
        for (it in items.reversed()) {
            val id = it.id()
            if (id in NotificationState.seen) continue
            NotificationState.seen += id
            if (n.flag("dnd") && it.num("urgency").toInt() < 2) continue
            NotificationState.popups.add(0, id)
        }
        NotificationState.popups.retainAll { p -> items.any { it.id() == p } }
    }
    if (ShellUi.openWidget == "notifications") return
    val shown = NotificationState.popups.mapNotNull { p -> items.firstOrNull { it.id() == p } }.take(3)
    if (shown.isEmpty()) return
    Box(Modifier.fillMaxSize().padding(end = 12.dp, bottom = PANEL_HEIGHT + 12.dp), contentAlignment = Alignment.BottomEnd) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (item in shown.reversed()) {
                val id = item.id()
                LaunchedEffect(id) {
                    if (item.num("urgency").toInt() < 2) {
                        delay(5000)
                        NotificationState.popups.remove(id)
                    }
                }
                Box(
                    Modifier.width(324.dp).clip(RoundedCornerShape(6.dp)).background(BreezeDark.window.copy(alpha = 0.97f))
                        .border(1.dp, if (item.num("urgency").toInt() >= 2) BreezeDark.negative else BreezeDark.border, RoundedCornerShape(6.dp))
                        .testTag("popup-notification-$id"),
                ) {
                    NotificationCard(conn, item, onClose = { NotificationState.popups.remove(id) }, onInvoked = { NotificationState.popups.remove(id) })
                }
            }
        }
    }
}

/** One notification: application, time, summary, body, picture, actions. */
@Composable
internal fun NotificationCard(conn: HostConnection, item: Map<String, Any?>, onClose: () -> Unit, onInvoked: () -> Unit) {
    val id = item.id()
    Column(
        Modifier.fillMaxWidth().clickable(enabled = item.flag("hasDefault")) {
            conn.shellAction("notifications", "invoke", mapOf("id" to id))
            onInvoked()
        }.padding(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HostIcon(conn, item.str("icon"), 16.dp, fallback = "•")
            Spacer(Modifier.width(6.dp))
            Text(item.str("app"), color = BreezeDark.dim, fontSize = 12.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(ago(item.num("time").toLong()), color = BreezeDark.dim, fontSize = 11.sp)
            Box(Modifier.size(24.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onClose).testTag("close-notification-$id"), contentAlignment = Alignment.Center) {
                Text("✕", color = BreezeDark.dim, fontSize = 12.sp)
            }
        }
        Row(Modifier.padding(top = 4.dp)) {
            Column(Modifier.weight(1f)) {
                Text(item.str("summary"), color = BreezeDark.text, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (item.str("body").isNotEmpty()) Text(item.str("body"), color = BreezeDark.text.copy(alpha = 0.85f), fontSize = 13.sp, maxLines = 8, overflow = TextOverflow.Ellipsis)
            }
            if (item.str("image").isNotEmpty()) {
                Spacer(Modifier.width(8.dp))
                HostIcon(conn, item.str("image"), 48.dp)
            }
        }
        val actions = item.objects("actions")
        if (actions.isNotEmpty()) Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (a in actions) {
                Box(
                    Modifier.clip(RoundedCornerShape(5.dp)).background(BreezeDark.windowAlt).border(1.dp, BreezeDark.border, RoundedCornerShape(5.dp))
                        .clickable {
                            conn.shellAction("notifications", "invoke", mapOf("id" to id, "key" to a.str("key")))
                            onInvoked()
                        }.padding(horizontal = 10.dp, vertical = 6.dp).testTag("action-$id-${a.str("key")}"),
                ) { Text(a.str("label"), color = BreezeDark.text, fontSize = 12.sp) }
            }
        }
    }
}

private fun ago(time: Long): String {
    val s = (System.currentTimeMillis() - time) / 1000
    return when {
        s < 60 -> "Just now"
        s < 3600 -> "${s / 60} min ago"
        s < 86_400 -> "${s / 3600} h ago"
        else -> "${s / 86_400} d ago"
    }
}

/** The notifications tray popup: Do Not Disturb, the history, Clear All. */
@Composable
internal fun ColumnScope.NotificationsPopup(conn: HostConnection, n: Map<String, Any?>) {
    val items = n.objects("items")
    LaunchedEffect(items.size) {
        items.forEach { NotificationState.seen += it.id() }
        NotificationState.lastOpened = System.currentTimeMillis()
    }
    Row(
        Modifier.fillMaxWidth().background(BreezeDark.titleActive.copy(alpha = 0.75f)).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Notifications", color = BreezeDark.text, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        Text("Do not disturb", color = BreezeDark.dim, fontSize = 12.sp)
        Switch(
            checked = n.flag("dnd"), onCheckedChange = { conn.shellAction("notifications", "setDnd", mapOf("on" to it)) },
            colors = SwitchDefaults.colors(checkedTrackColor = BreezeDark.accent), modifier = Modifier.testTag("dnd"),
        )
    }
    Box(Modifier.fillMaxWidth().padding(0.dp).background(BreezeDark.border).size(1.dp))
    if (items.isEmpty()) {
        Text("No unread notifications", color = BreezeDark.dim, fontSize = 13.sp, modifier = Modifier.padding(24.dp))
        return
    }
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
        for (item in items) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 3.dp).clip(RoundedCornerShape(5.dp)).background(BreezeDark.windowAlt.copy(alpha = 0.6f))) {
                NotificationCard(
                    conn, item,
                    onClose = { conn.shellAction("notifications", "dismiss", mapOf("id" to item.id())) },
                    onInvoked = { ShellUi.openWidget = null },
                )
            }
        }
    }
    Text(
        "Clear All Notifications", color = BreezeDark.accent, fontSize = 13.sp,
        modifier = Modifier.padding(12.dp).clickable { conn.shellAction("notifications", "clear") }.testTag("clear-notifications"),
    )
}
