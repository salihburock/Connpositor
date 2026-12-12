package dev.connpositor.client

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

// ---------------------------------------------------------------- shell data helpers

@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any?>.obj(key: String): Map<String, Any?>? = this[key] as? Map<String, Any?>

@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any?>.objects(key: String): List<Map<String, Any?>> = (this[key] as? List<*>).orEmpty().filterIsInstance<Map<String, Any?>>()

internal fun Map<String, Any?>.str(key: String): String = this[key] as? String ?: ""
internal fun Map<String, Any?>.num(key: String): Double = (this[key] as? Number)?.toDouble() ?: 0.0
internal fun Map<String, Any?>.flag(key: String): Boolean = this[key] == true

/** Which of Plasma's tray widgets has its popup open (one at a time, as in Plasma's tray). */
object ShellUi {
    var openWidget by mutableStateOf<String?>(null)
}

/** Plasma's volume icon for a level (plasma-pa audioicon.cpp). */
internal fun volumeIcon(volume: Int, muted: Boolean): String = when {
    muted || volume <= 0 -> "audio-volume-muted"
    volume <= 25 -> "audio-volume-low"
    volume <= 75 -> "audio-volume-medium"
    else -> "audio-volume-high"
}

/** Sends at most one action per [intervalMs] while a slider moves, and the last value always. */
private class Throttle(private val intervalMs: Long = 80) {
    private var last = 0L
    fun maybe(send: () -> Unit) {
        val now = System.currentTimeMillis()
        if (now - last >= intervalMs) {
            last = now
            send()
        }
    }
}

// ---------------------------------------------------------------- taskbar icons

/**
 * Plasma's own tray widgets in Connpositor's taskbar: media (while a player has something), volume,
 * battery (when the laptop has one) and brightness. A tap opens the widget's popup; a long press does
 * what a middle click does in Plasma (mute everything, play/pause).
 */
@Composable
fun ShellTrayIcons(conn: HostConnection) {
    val shell by conn.shell.collectAsState()
    val media = shell["media"]
    val activePlayer = media?.objects("players")?.firstOrNull { it.str("bus") == media.str("active") }
    if (activePlayer != null && activePlayer.str("status") != "Stopped") {
        val playing = activePlayer.str("status") == "Playing"
        ShellTrayIcon(conn, "media", if (playing) "media-playback-playing" else "media-playback-paused", "▶") {
            conn.shellAction("media", "playPause", mapOf("bus" to activePlayer.str("bus")))
        }
    }
    shell["notifications"]?.let { nt ->
        val unread = nt.objects("items").any { (it["id"] as? Number)?.toLong() !in NotificationState.seen }
        ShellTrayIcon(conn, "notifications", notificationsIcon(nt.flag("dnd"), unread), "🔔") {
            conn.shellAction("notifications", "setDnd", mapOf("on" to !nt.flag("dnd")))
        }
    }
    shell["bluetooth"]?.let { bt ->
        if (bt.flag("available")) {
            val icon = when {
                !bt.flag("powered") -> "network-bluetooth-inactive"
                bt.objects("devices").any { it.flag("connected") } -> "network-bluetooth-activated"
                else -> "network-bluetooth"
            }
            ShellTrayIcon(conn, "bluetooth", icon, "ᛒ") {}
        }
    }
    shell["network"]?.let { net ->
        ShellTrayIcon(conn, "network", net.str("icon"), "📶") {}
    }
    shell["audio"]?.let { audio ->
        val sink = audio.objects("sinks").firstOrNull { it.str("name") == audio.str("defaultSink") }
        if (sink != null) {
            ShellTrayIcon(conn, "audio", volumeIcon(sink.num("volume").roundToInt(), sink.flag("muted")), "🔊") {
                conn.shellAction("audio", "muteAll")
            }
        }
    }
    shell["power"]?.let { power ->
        val battery = power.obj("battery")
        if (battery != null) ShellTrayIcon(conn, "power", battery.str("icon"), "${battery.num("percent").roundToInt()}%") {}
        if (power.objects("brightness").isNotEmpty() && battery == null) ShellTrayIcon(conn, "power", "brightness-high", "☀") {}
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ShellTrayIcon(conn: HostConnection, widget: String, icon: String, fallback: String, onLongPress: () -> Unit) {
    val open = ShellUi.openWidget == widget
    Box(
        Modifier.width(32.dp).fillMaxHeight().clip(RoundedCornerShape(4.dp))
            .background(if (open) BreezeDark.accent.copy(alpha = 0.25f) else Color.Transparent)
            .combinedClickable(onClick = { ShellUi.openWidget = if (open) null else widget }, onLongClick = onLongPress)
            .testTag("tray-$widget"),
        contentAlignment = Alignment.Center,
    ) { HostIcon(conn, icon, 22.dp, fallback = fallback) }
}

// ---------------------------------------------------------------- popup

/**
 * The open widget's popup, as Plasma shows a tray applet's full representation: above the panel at
 * the right, 8 dp from it and the screen edge, with a heading. Tapping outside or Back closes it;
 * the taskbar stays reachable, so tapping another tray icon switches to that widget, as in Plasma.
 */
@Composable
fun TrayWidgetPopup(conn: HostConnection) {
    val widget = ShellUi.openWidget ?: return
    val shell by conn.shell.collectAsState()
    val data = shell[widget]
    BackHandler { ShellUi.openWidget = null }
    Box(
        Modifier.fillMaxSize().padding(bottom = PANEL_HEIGHT).clickable(indication = null, interactionSource = null) { ShellUi.openWidget = null },
        contentAlignment = Alignment.BottomEnd,
    ) {
        Column(
            Modifier.padding(end = 8.dp, bottom = 8.dp).width(440.dp).heightIn(max = 520.dp)
                .clip(RoundedCornerShape(6.dp)).background(BreezeDark.window.copy(alpha = 0.97f))
                .border(1.dp, BreezeDark.border, RoundedCornerShape(6.dp))
                .clickable(indication = null, interactionSource = null) {}
                .testTag("popup-$widget"),
        ) {
            when {
                data == null -> PopupHeading(widget.replaceFirstChar { it.uppercase() }) {}
                widget == "audio" -> AudioPopup(conn, data)
                widget == "media" -> MediaPopup(conn, data)
                widget == "power" -> PowerPopup(conn, data)
                widget == "network" -> NetworkPopup(conn, data)
                widget == "notifications" -> NotificationsPopup(conn, data)
                widget == "bluetooth" -> BluetoothPopup(conn, data)
            }
        }
    }
}

/** PlasmoidHeading: the Header colour, a title and the widget's own buttons. */
@Composable
private fun PopupHeading(title: String, actions: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(BreezeDark.titleActive.copy(alpha = 0.75f)).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, color = BreezeDark.text, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        actions()
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(BreezeDark.border))
}

@Composable
private fun Tab(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(4.dp)).background(if (selected) BreezeDark.accent.copy(alpha = 0.3f) else Color.Transparent)
            .clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 5.dp),
    ) { Text(label, color = BreezeDark.text, fontSize = 13.sp) }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, color = BreezeDark.dim, fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 12.dp, top = 10.dp, bottom = 2.dp))
}

@Composable
private fun shellSliderColors() = SliderDefaults.colors(
    thumbColor = BreezeDark.text, activeTrackColor = BreezeDark.accent, inactiveTrackColor = BreezeDark.border,
)

/** A slider that shows the dragged value at once and sends it, throttled, while it moves. */
@Composable
private fun LiveSlider(value: Float, max: Float, modifier: Modifier = Modifier, tag: String = "", onSend: (Float) -> Unit) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val throttle = remember { Throttle() }
    Slider(
        value = (dragging ?: value).coerceIn(0f, max),
        valueRange = 0f..max.coerceAtLeast(1f),
        onValueChange = { v -> dragging = v; throttle.maybe { onSend(v) } },
        onValueChangeFinished = { dragging?.let(onSend); dragging = null },
        colors = shellSliderColors(),
        modifier = modifier.height(32.dp).then(if (tag.isNotEmpty()) Modifier.testTag(tag) else Modifier),
    )
}

@Composable
private fun IconButtonText(conn: HostConnection, icon: String, fallback: String, tag: String = "", onClick: () -> Unit) {
    Box(
        Modifier.size(32.dp).clip(RoundedCornerShape(4.dp)).clickable(onClick = onClick)
            .then(if (tag.isNotEmpty()) Modifier.testTag(tag) else Modifier),
        contentAlignment = Alignment.Center,
    ) { HostIcon(conn, icon, 20.dp, fallback = fallback) }
}

// ---------------------------------------------------------------- audio

@Composable
private fun ColumnScope.AudioPopup(conn: HostConnection, a: Map<String, Any?>) {
    var tab by remember { mutableStateOf(0) }
    var showVirtual by remember { mutableStateOf(false) }
    PopupHeading("Audio Volume") {
        Tab("Devices", tab == 0) { tab = 0 }
        Tab("Applications", tab == 1) { tab = 1 }
    }
    val max = a.num("maxVolume").toFloat().coerceAtLeast(100f)
    // The laptop's sound on this device (and the laptop silent meanwhile, if wanted).
    val here by conn.audio.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    fun playHere(on: Boolean, onlyHere: Boolean) {
        conn.playAudio(on, onlyHere)
        context.getSharedPreferences("connpositor", android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("audioHere", on).putBoolean("audioOnlyHere", onlyHere).apply()
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        HostIcon(conn, "audio-speakers", 22.dp, fallback = "🔊")
        Spacer(Modifier.width(8.dp))
        Text("Play the laptop's sound here", color = BreezeDark.text, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Switch(checked = here.first, onCheckedChange = { playHere(it, here.second) }, colors = SwitchDefaults.colors(checkedTrackColor = BreezeDark.accent), modifier = Modifier.testTag("audio-here"))
    }
    if (here.first) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.width(30.dp))
        Text("Only here (the laptop stays silent)", color = BreezeDark.dim, fontSize = 12.sp, modifier = Modifier.weight(1f))
        Switch(checked = here.second, onCheckedChange = { playHere(true, it) }, colors = SwitchDefaults.colors(checkedTrackColor = BreezeDark.accent), modifier = Modifier.testTag("audio-only-here"))
    }
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = 8.dp)) {
        if (tab == 0) {
            for ((kind, title, list, default) in listOf(
                Quad("sink", "Output Devices", a.objects("sinks"), a.str("defaultSink")),
                Quad("source", "Input Devices", a.objects("sources"), a.str("defaultSource")),
            )) {
                val shown = list.filter { showVirtual || !it.flag("virtual") || it.str("name") == default }
                if (shown.isEmpty()) continue
                SectionTitle(title)
                for (d in shown) DeviceRow(conn, kind, d, d.str("name") == default, maxOf(max, d.num("volume").toFloat()))
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Show virtual devices", color = BreezeDark.dim, fontSize = 12.sp, modifier = Modifier.weight(1f))
                Switch(checked = showVirtual, onCheckedChange = { showVirtual = it }, colors = SwitchDefaults.colors(checkedTrackColor = BreezeDark.accent))
            }
        } else {
            val streams = a.objects("streams").filter { !it.flag("virtual") }
            if (streams.isEmpty()) Text("No applications playing or recording audio", color = BreezeDark.dim, fontSize = 13.sp, modifier = Modifier.padding(16.dp))
            for ((kind, title) in listOf("play" to "Playback Streams", "record" to "Recording Streams")) {
                val list = streams.filter { it.str("kind") == kind }
                if (list.isEmpty()) continue
                SectionTitle(title)
                for (s in list) StreamRow(conn, s, max)
            }
        }
    }
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

@Composable
private fun DeviceRow(conn: HostConnection, kind: String, d: Map<String, Any?>, isDefault: Boolean, max: Float) {
    val index = d.num("index").toInt()
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp)) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).clickable { conn.shellAction("audio", "setDefault", mapOf("kind" to kind, "name" to d.str("name"))) }
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(if (isDefault) "◉" else "○", color = if (isDefault) BreezeDark.accent else BreezeDark.dim, fontSize = 14.sp, modifier = Modifier.width(22.dp))
            HostIcon(conn, d.str("icon"), 22.dp, fallback = "♪")
            Spacer(Modifier.width(8.dp))
            Text(d.str("description"), color = BreezeDark.text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButtonText(conn, volumeIcon(d.num("volume").roundToInt(), d.flag("muted")), if (d.flag("muted")) "🔇" else "🔊", tag = "mute-$kind-$index") {
                conn.shellAction("audio", "setMute", mapOf("kind" to kind, "index" to index, "muted" to !d.flag("muted")))
            }
            LiveSlider(d.num("volume").toFloat(), max, Modifier.weight(1f), tag = "volume-$kind-$index") { v ->
                conn.shellAction("audio", "setVolume", mapOf("kind" to kind, "index" to index, "volume" to v.roundToInt()))
            }
            Text("${d.num("volume").roundToInt()}%", color = BreezeDark.dim, fontSize = 12.sp, modifier = Modifier.width(44.dp).padding(start = 6.dp))
        }
    }
}

@Composable
private fun StreamRow(conn: HostConnection, s: Map<String, Any?>, max: Float) {
    val kind = if (s.str("kind") == "play") "sink-input" else "source-output"
    val index = s.num("index").toInt()
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        HostIcon(conn, s.str("icon"), 22.dp, fallback = "♪")
        Spacer(Modifier.width(6.dp))
        Column(Modifier.weight(1f)) {
            Text(s.str("label"), color = BreezeDark.text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButtonText(conn, volumeIcon(s.num("volume").roundToInt(), s.flag("muted")), if (s.flag("muted")) "🔇" else "🔊") {
                    conn.shellAction("audio", "setMute", mapOf("kind" to kind, "index" to index, "muted" to !s.flag("muted")))
                }
                LiveSlider(s.num("volume").toFloat(), maxOf(max, s.num("volume").toFloat()), Modifier.weight(1f)) { v ->
                    conn.shellAction("audio", "setVolume", mapOf("kind" to kind, "index" to index, "volume" to v.roundToInt()))
                }
                Text("${s.num("volume").roundToInt()}%", color = BreezeDark.dim, fontSize = 12.sp, modifier = Modifier.width(44.dp).padding(start = 6.dp))
            }
        }
    }
}

// ---------------------------------------------------------------- media

@Composable
private fun ColumnScope.MediaPopup(conn: HostConnection, m: Map<String, Any?>) {
    val players = m.objects("players")
    var chosen by remember { mutableStateOf<String?>(null) }
    val bus = chosen?.takeIf { c -> players.any { it.str("bus") == c } } ?: m.str("active")
    val p = players.firstOrNull { it.str("bus") == bus } ?: players.firstOrNull()
    PopupHeading("Media Player") {
        if (players.size > 1) for (pl in players) Tab(pl.str("identity"), pl.str("bus") == p?.str("bus")) { chosen = pl.str("bus") }
    }
    if (p == null) {
        Text("No media playing", color = BreezeDark.dim, fontSize = 13.sp, modifier = Modifier.padding(24.dp))
        return
    }
    val b = p.str("bus")
    fun act(action: String, extra: Map<String, Any?> = emptyMap()) = conn.shellAction("media", action, mapOf("bus" to b) + extra)
    Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(200.dp).clip(RoundedCornerShape(6.dp)).background(BreezeDark.view), contentAlignment = Alignment.Center) {
            if (p.str("art").isNotEmpty()) HostIcon(conn, p.str("art"), 200.dp, fallback = "♪") else HostIcon(conn, p.str("icon"), 96.dp, fallback = "♪")
        }
        Spacer(Modifier.height(10.dp))
        Text(p.str("title").ifEmpty { p.str("identity") }, color = BreezeDark.text, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(listOf(p.str("artist"), p.str("album")).filter { it.isNotEmpty() }.joinToString(" — "), color = BreezeDark.dim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        // The position moves on here between the host's updates (it resends it only on a jump).
        val length = p.num("length").toLong()
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(p.str("status")) {
            while (p.str("status") == "Playing") {
                now = System.currentTimeMillis()
                delay(500)
            }
        }
        val playing = p.str("status") == "Playing"
        val position = (p.num("position").toLong() + if (playing) ((now - p.num("positionAt").toLong()) * 1000 * p.num("rate")).toLong() else 0L).coerceIn(0L, length.coerceAtLeast(0L))
        if (length > 0) {
            LiveSlider(position.toFloat(), length.toFloat(), Modifier.fillMaxWidth(), tag = "seek") { v -> if (p.flag("canSeek")) act("seek", mapOf("position" to v.toLong())) }
            Row(Modifier.fillMaxWidth()) {
                Text(time(position), color = BreezeDark.dim, fontSize = 11.sp, modifier = Modifier.weight(1f))
                Text("-" + time(length - position), color = BreezeDark.dim, fontSize = 11.sp)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            p["shuffle"]?.let { sh -> IconButtonText(conn, "media-playlist-shuffle", if (sh == true) "⤮•" else "⤮") { act("setShuffle", mapOf("on" to (sh != true))) } }
            IconButtonText(conn, "media-skip-backward", "⏮", tag = "previous") { if (p.flag("canPrevious")) act("previous") }
            Box(Modifier.size(48.dp).clip(RoundedCornerShape(24.dp)).background(BreezeDark.accent.copy(alpha = 0.3f)).clickable { act("playPause") }.testTag("playPause"), contentAlignment = Alignment.Center) {
                HostIcon(conn, if (playing) "media-playback-pause" else "media-playback-start", 26.dp, fallback = if (playing) "⏸" else "▶")
            }
            IconButtonText(conn, "media-skip-forward", "⏭", tag = "next") { if (p.flag("canNext")) act("next") }
            p["loop"]?.let { lp ->
                val next = when (lp) { "None" -> "Playlist"; "Playlist" -> "Track"; else -> "None" }
                IconButtonText(conn, if (lp == "Track") "media-repeat-single" else "media-repeat-all", if (lp == "None") "↻" else "↻•") { act("setLoop", mapOf("loop" to next)) }
            }
        }
        if (p.flag("canRaise")) {
            Text("Show ${p.str("identity")}", color = BreezeDark.accent, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp).clickable { act("raise"); ShellUi.openWidget = null })
        }
    }
}

private fun time(us: Long): String {
    val s = (us / 1_000_000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

// ---------------------------------------------------------------- power

@Composable
private fun ColumnScope.PowerPopup(conn: HostConnection, pw: Map<String, Any?>) {
    PopupHeading("Power and Battery") {}
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = 10.dp)) {
        pw.obj("battery")?.let { b ->
            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                HostIcon(conn, b.str("icon"), 32.dp, fallback = "🔋")
                Spacer(Modifier.width(10.dp))
                Column {
                    Text("Battery ${b.num("percent").roundToInt()}%", color = BreezeDark.text, fontSize = 14.sp)
                    val remaining = b.num("remainingMs").toLong()
                    val state = when (b.str("state")) {
                        "charging" -> "Charging"; "discharging" -> "Discharging"; "full" -> "Fully charged"; "pending" -> "Plugged in, not charging"; else -> ""
                    }
                    val rest = if (remaining > 0 && b.str("state") in setOf("charging", "discharging")) {
                        val m = remaining / 60_000
                        " · %d:%02d %s".format(m / 60, m % 60, if (b.str("state") == "charging") "until full" else "remaining")
                    } else ""
                    Text(state + rest, color = BreezeDark.dim, fontSize = 12.sp)
                }
            }
        }
        pw.objects("peripherals").forEach { d ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                HostIcon(conn, d.str("icon"), 22.dp, fallback = "🔋")
                Spacer(Modifier.width(10.dp))
                Text(d.str("name"), color = BreezeDark.text, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Text("${d.num("percent").roundToInt()}%", color = BreezeDark.dim, fontSize = 12.sp)
            }
        }
        pw.obj("profiles")?.let { pr ->
            SectionTitle("Power Profile")
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (choice in (pr["choices"] as? List<*>).orEmpty().map { it.toString() }) {
                    val label = when (choice) { "power-saver" -> "Power Save"; "balanced" -> "Balanced"; "performance" -> "Performance"; else -> choice }
                    val active = pr.str("active") == choice
                    Box(
                        Modifier.weight(1f).clip(RoundedCornerShape(5.dp))
                            .background(if (active) BreezeDark.accent.copy(alpha = 0.45f) else BreezeDark.windowAlt)
                            .clickable { conn.shellAction("power", "setProfile", mapOf("profile" to choice)) }.padding(vertical = 8.dp)
                            .testTag("profile-$choice"),
                        contentAlignment = Alignment.Center,
                    ) { Text(label, color = BreezeDark.text, fontSize = 12.sp) }
                }
            }
            val note = pr.str("degradedReason").ifEmpty { pr.str("inhibitedReason") }
            if (note.isNotEmpty()) Text("Performance is limited ($note)", color = BreezeDark.neutral, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Block sleep and screen locking", color = BreezeDark.text, fontSize = 13.sp)
                Text("Keeps the laptop awake while you work from here", color = BreezeDark.dim, fontSize = 11.sp)
            }
            Switch(
                checked = pw.flag("blockSleep"),
                onCheckedChange = { conn.shellAction("power", "blockSleep", mapOf("on" to it)) },
                colors = SwitchDefaults.colors(checkedTrackColor = BreezeDark.accent),
                modifier = Modifier.testTag("blockSleep"),
            )
        }
        pw.objects("inhibitions").forEach { i ->
            Text("${i.str("name").ifEmpty { i.str("app") }} is blocking sleep: ${i.str("reason")}", color = BreezeDark.dim, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 12.dp))
        }
        NightLightRow(conn)
        pw.objects("brightness").forEach { d ->
            SectionTitle(d.str("label").ifEmpty { "Display Brightness" })
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                HostIcon(conn, "brightness-high", 22.dp, fallback = "☀")
                Spacer(Modifier.width(6.dp))
                val max = d.num("max").toFloat()
                LiveSlider(d.num("value").toFloat(), max, Modifier.weight(1f), tag = "brightness-${d.str("id")}") { v ->
                    conn.shellAction("power", "setBrightness", mapOf("id" to d.str("id"), "value" to v.roundToInt()))
                }
                Text("${if (max > 0) (d.num("value") * 100 / max).roundToInt() else 0}%", color = BreezeDark.dim, fontSize = 12.sp, modifier = Modifier.width(44.dp).padding(start = 6.dp))
            }
        }
    }
}

// ---------------------------------------------------------------- network

/** A question before something that would cut this device's own link to the laptop. */
private class Confirm(val title: String, val text: String, val button: String, val run: () -> Unit)

@Composable
private fun ColumnScope.NetworkPopup(conn: HostConnection, n: Map<String, Any?>) {
    var confirm by remember { mutableStateOf<Confirm?>(null) }
    var expanded by remember { mutableStateOf<String?>(null) }
    // Plasma scans while its network list is open (every 10 s).
    LaunchedEffect(Unit) {
        while (true) {
            conn.shellAction("network", "scan")
            delay(10_000)
        }
    }
    val wifi = n.objects("wifi")
    val carriesWifi = wifi.any { it.flag("carriesDevices") } || n.objects("active").any { it.flag("carriesDevices") && it.str("type") == "802-11-wireless" }
    fun act(action: String, args: Map<String, Any?>, risky: Confirm?) {
        if (risky == null) conn.shellAction("network", action, args)
        else confirm = Confirm(risky.title, risky.text, risky.button) { conn.shellAction("network", action, args + ("confirmed" to true)) }
    }
    PopupHeading("Networks") {
        Text("Wi-Fi", color = BreezeDark.dim, fontSize = 12.sp)
        Switch(
            checked = n.flag("wifiEnabled"),
            onCheckedChange = { on ->
                act(
                    "setWifi", mapOf("on" to on),
                    if (!on && carriesWifi) Confirm(
                        "Turn off Wi-Fi?",
                        "This device is connected to the laptop through its Wi-Fi. Turning it off disconnects this device, and Wi-Fi can then only be turned on again on the laptop itself.",
                        "Turn Off",
                    ) {} else null,
                )
            },
            enabled = n.flag("wifiHardware"),
            colors = SwitchDefaults.colors(checkedTrackColor = BreezeDark.accent),
            modifier = Modifier.testTag("wifi-switch"),
        )
    }
    if (n.str("connectivity") in setOf("portal", "limited")) {
        Text(if (n.str("connectivity") == "portal") "You need to log in to this network (open a browser on the laptop)" else "Limited connectivity", color = BreezeDark.neutral, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
    }
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
        n.objects("active").filter { it.str("type") == "802-3-ethernet" }.forEach { a ->
            NetworkRow(conn, "network-wired-activated", a.str("name"), "Connected", "", false, expanded == "wired:" + a.str("path"), { expanded = "wired:" + a.str("path") }) {}
        }
        if (n.flag("wifiEnabled")) {
            if (wifi.isEmpty()) Text("Looking for networks…", color = BreezeDark.dim, fontSize = 13.sp, modifier = Modifier.padding(16.dp))
            for (w in wifi) {
                val key = "wifi:" + w.str("ssid")
                val signal = w.num("signal").toInt()
                val bucket = when { signal == 0 -> 0; signal < 20 -> 20; signal < 40 -> 40; signal < 60 -> 60; signal < 80 -> 80; else -> 100 }
                val secured = w.str("security") != "open"
                val status = when {
                    w.flag("connected") -> "Connected"
                    w.flag("activating") -> "Connecting…"
                    w.str("saved").isNotEmpty() -> "Saved"
                    else -> when (w.str("security")) { "open" -> "Open"; "enterprise" -> "Enterprise (802.1X)"; "wep" -> "WEP"; else -> "Secured" }
                }
                NetworkRow(conn, "network-wireless-$bucket" + if (secured) "-locked" else "", w.str("ssid"), status, "$signal%", w.flag("connected"), expanded == key, { expanded = if (expanded == key) null else key }) {
                    WifiActions(w, n, ::act)
                }
            }
        }
        val vpns = n.objects("vpns")
        if (vpns.isNotEmpty()) {
            SectionTitle("VPN")
            for (v in vpns) {
                val key = "vpn:" + v.str("path")
                NetworkRow(conn, "network-vpn", v.str("name"), if (v.flag("active")) "Connected" else "", "", v.flag("active"), expanded == key, { expanded = if (expanded == key) null else key }) {
                    val active = n.objects("active").firstOrNull { a -> a.str("name") == v.str("name") && a.flag("vpn") }
                    PopupButton(if (active != null) "Disconnect" else "Connect") {
                        if (active != null) act("deactivate", mapOf("active" to active.str("path")), null)
                        else act("activate", mapOf("connection" to v.str("path")), Confirm("Connect to ${v.str("name")}?", "A VPN changes the laptop's routes; this device may lose its connection to the laptop.", "Connect") {})
                    }
                }
            }
        }
    }
    confirm?.let { c ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirm = null },
            containerColor = BreezeDark.window,
            title = { Text(c.title, color = BreezeDark.text) },
            text = { Text(c.text, color = BreezeDark.text) },
            confirmButton = { androidx.compose.material3.TextButton(onClick = { confirm = null; c.run() }, modifier = Modifier.testTag("confirm")) { Text(c.button) } },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun WifiActions(w: Map<String, Any?>, n: Map<String, Any?>, act: (String, Map<String, Any?>, Confirm?) -> Unit) {
    val ssid = w.str("ssid")
    val connected = w.flag("connected") || w.flag("activating")
    // Switching networks on the radio that carries this device's connection drops it.
    val carrying = n.objects("active").any { it.flag("carriesDevices") && it.str("type") == "802-11-wireless" }
    val switchWarning = if (carrying) Confirm(
        "Connect to $ssid?",
        "This device is connected to the laptop through its current Wi-Fi network. Switching to \"$ssid\" disconnects this device; it can reconnect only if both end up on the same network.",
        "Switch",
    ) {} else null
    if (connected) {
        val active = n.objects("active").firstOrNull { it.str("type") == "802-11-wireless" && it.str("name") == ssid }
            ?: n.objects("active").firstOrNull { it.str("type") == "802-11-wireless" }
        PopupButton("Disconnect", tag = "disconnect-$ssid") {
            act(
                "deactivate", mapOf("active" to (active?.str("path") ?: "")),
                if (w.flag("carriesDevices") || active?.flag("carriesDevices") == true) Confirm(
                    "Disconnect from $ssid?",
                    "This device is connected to the laptop through this network. Disconnecting it cuts this device off; the laptop then has to be reconnected on the laptop itself.",
                    "Disconnect",
                ) {} else null,
            )
        }
        return
    }
    when {
        w.str("saved").isNotEmpty() -> PopupButton("Connect", tag = "connect-$ssid") {
            act("activate", mapOf("connection" to w.str("saved"), "device" to w.str("device"), "ap" to w.str("ap")), switchWarning)
        }
        w.str("security") == "open" || w.str("security") == "owe" -> PopupButton("Connect", tag = "connect-$ssid") {
            act("connect", mapOf("device" to w.str("device"), "ap" to w.str("ap")), switchWarning)
        }
        w.str("security") == "wpa-psk" || w.str("security") == "sae" -> {
            var password by remember { mutableStateOf("") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.foundation.text.BasicTextField(
                    value = password, onValueChange = { password = it }, singleLine = true,
                    textStyle = androidx.compose.ui.text.TextStyle(color = BreezeDark.text, fontSize = 14.sp),
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(BreezeDark.accent),
                    modifier = Modifier.weight(1f).clip(RoundedCornerShape(5.dp)).background(BreezeDark.view).border(1.dp, BreezeDark.border, RoundedCornerShape(5.dp)).padding(8.dp).testTag("password-$ssid"),
                    decorationBox = { inner -> if (password.isEmpty()) Text("Password", color = BreezeDark.dim, fontSize = 14.sp); inner() },
                )
                Spacer(Modifier.width(8.dp))
                PopupButton("Connect", enabled = password.length in 8..64, tag = "connect-$ssid") {
                    act("connect", mapOf("device" to w.str("device"), "ap" to w.str("ap"), "keyMgmt" to w.str("security"), "password" to password), switchWarning)
                }
            }
        }
        else -> Text("Connect to this network on the laptop (it needs settings this device cannot enter).", color = BreezeDark.dim, fontSize = 12.sp)
    }
}

@Composable
private fun NetworkRow(conn: HostConnection, icon: String, name: String, status: String, detail: String, highlighted: Boolean, open: Boolean, onClick: () -> Unit, actions: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 1.dp).clip(RoundedCornerShape(5.dp))
            .background(if (open) BreezeDark.accent.copy(alpha = 0.18f) else if (highlighted) BreezeDark.windowAlt else Color.Transparent)
            .clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 6.dp)
            .testTag("network-$name"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HostIcon(conn, icon, 26.dp, fallback = "📶")
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(name, color = BreezeDark.text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (status.isNotEmpty()) Text(status, color = if (highlighted) BreezeDark.accent else BreezeDark.dim, fontSize = 11.sp)
            }
            if (detail.isNotEmpty()) Text(detail, color = BreezeDark.dim, fontSize = 11.sp)
        }
        if (open) {
            Spacer(Modifier.height(6.dp))
            actions()
        }
    }
}

@Composable
private fun PopupButton(label: String, enabled: Boolean = true, tag: String = "", onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(5.dp)).background(if (enabled) BreezeDark.accent.copy(alpha = 0.35f) else BreezeDark.windowAlt)
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 14.dp, vertical = 7.dp)
            .then(if (tag.isNotEmpty()) Modifier.testTag(tag) else Modifier),
    ) { Text(label, color = if (enabled) BreezeDark.text else BreezeDark.dim, fontSize = 13.sp) }
}

/** Night light (KWin), as in Plasma's brightness widget: on/off, and suspending it for now. */
@Composable
private fun NightLightRow(conn: HostConnection) {
    val shell by conn.shell.collectAsState()
    val nl = shell["nightlight"] ?: return
    if (!nl.flag("available")) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        HostIcon(conn, if (nl.flag("running")) "redshift-status-on" else "redshift-status-off", 22.dp, fallback = "🌙")
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text("Night Light", color = BreezeDark.text, fontSize = 13.sp)
            val status = when {
                !nl.flag("enabled") -> "Off"
                nl.flag("inhibited") -> "Suspended"
                nl.flag("running") -> "On · ${nl.num("currentTemperature").roundToInt()} K"
                else -> "On (not active now)"
            }
            Text(status, color = BreezeDark.dim, fontSize = 11.sp)
        }
        if (nl.flag("enabled")) {
            Text(
                if (nl.flag("inhibited")) "Resume" else "Suspend", color = BreezeDark.accent, fontSize = 12.sp,
                modifier = Modifier.clip(RoundedCornerShape(4.dp)).clickable { conn.shellAction("nightlight", "suspend", mapOf("on" to !nl.flag("inhibited"))) }
                    .padding(8.dp).testTag("nightlight-suspend"),
            )
        }
        Switch(
            checked = nl.flag("enabled"), onCheckedChange = { conn.shellAction("nightlight", "enable", mapOf("on" to it)) },
            colors = SwitchDefaults.colors(checkedTrackColor = BreezeDark.accent), modifier = Modifier.testTag("nightlight-switch"),
        )
    }
}

// ---------------------------------------------------------------- bluetooth

@Composable
private fun ColumnScope.BluetoothPopup(conn: HostConnection, b: Map<String, Any?>) {
    var confirm by remember { mutableStateOf<Confirm?>(null) }
    val devices = b.objects("devices")
    val inputConnected = devices.any { it.flag("input") && it.flag("connected") }
    PopupHeading("Bluetooth") {
        Switch(
            checked = b.flag("powered"),
            onCheckedChange = { on ->
                val args = mapOf("on" to on)
                if (!on && inputConnected) confirm = Confirm(
                    "Turn off Bluetooth?", "A keyboard or mouse is connected to the laptop over Bluetooth; it stops working until Bluetooth is turned on again.", "Turn Off",
                ) { conn.shellAction("bluetooth", "setEnabled", args + ("confirmed" to true)) }
                else conn.shellAction("bluetooth", "setEnabled", args)
            },
            colors = SwitchDefaults.colors(checkedTrackColor = BreezeDark.accent),
            modifier = Modifier.testTag("bluetooth-switch"),
        )
    }
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
        if (!b.flag("powered")) Text("Bluetooth is disabled", color = BreezeDark.dim, fontSize = 13.sp, modifier = Modifier.padding(16.dp))
        else if (devices.isEmpty()) Text("No paired devices (pair them on the laptop)", color = BreezeDark.dim, fontSize = 13.sp, modifier = Modifier.padding(16.dp))
        else for (d in devices) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                HostIcon(conn, d.str("icon"), 26.dp, fallback = "ᛒ")
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(d.str("name"), color = BreezeDark.text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val battery = (d["battery"] as? Number)?.toInt()
                    Text(
                        listOfNotNull(if (d.flag("connected")) "Connected" else "Paired", battery?.let { "$it% battery" }).joinToString(" · "),
                        color = if (d.flag("connected")) BreezeDark.accent else BreezeDark.dim, fontSize = 11.sp,
                    )
                }
                PopupButton(if (d.flag("connected")) "Disconnect" else "Connect", tag = "bt-${d.str("name")}") {
                    val path = mapOf("path" to d.str("path"))
                    when {
                        !d.flag("connected") -> conn.shellAction("bluetooth", "connect", path)
                        d.flag("input") -> confirm = Confirm(
                            "Disconnect ${d.str("name")}?", "It is an input device of the laptop; it stops working there until it is connected again.", "Disconnect",
                        ) { conn.shellAction("bluetooth", "disconnect", path + ("confirmed" to true)) }
                        else -> conn.shellAction("bluetooth", "disconnect", path)
                    }
                }
            }
        }
    }
    confirm?.let { c ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirm = null },
            containerColor = BreezeDark.window,
            title = { Text(c.title, color = BreezeDark.text) },
            text = { Text(c.text, color = BreezeDark.text) },
            confirmButton = { androidx.compose.material3.TextButton(onClick = { confirm = null; c.run() }, modifier = Modifier.testTag("confirm")) { Text(c.button) } },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}
