package dev.connpositor.client

import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import com.github.takahirom.roborazzi.captureRoboImage
import dev.connpositor.protocol.AppEntry
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.TrayItemInfo
import dev.connpositor.protocol.TrayMenuEntry
import dev.connpositor.protocol.VideoCodec
import dev.connpositor.protocol.WindowInfo
import dev.connpositor.protocol.WindowKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files

/**
 * The natively drawn shell (taskbar, tray, launcher, tray widgets) fed with made-up data: no host,
 * no network, nothing from the user's desktop. Screenshots go to build/outputs/roborazzi/shell-*.png;
 * icons come from this computer's Breeze theme when it has one (else the text fallbacks show).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-xhdpi")
class ShellUiTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var conn: HostConnection
    private val out = "build/outputs/roborazzi"

    @Before
    fun setUp() {
        ShellUi.openWidget = null // app-wide state: no popup left open by another test
        NotificationState.seen.clear()
        NotificationState.popups.clear()
        NotificationState.initialised = false
        val dir = Files.createTempDirectory("connpositor-shell-ui").toFile()
        conn = HostConnection(
            ConnectParams("127.0.0.1", 1, null, name = "laptop"), Identity.loadOrCreate(dir, "shell-ui", "shell ui test"),
            "test", 2560, 1600, 2f, listOf(VideoCodec.HEVC), 4,
        )
        conn.assets.cacheDir = File(dir, "assets").apply { mkdirs() }
        conn.screen.value = Rect(0, 0, 2560, 1440)
        conn.receive(Message.Desktops(1, listOf("Main", "Work", "Games")))
        conn.receive(Message.Panel(listOf(app("org.kde.dolphin.desktop", "Dolphin", "system-file-manager"), app("firefox.desktop", "Firefox", "firefox")), false))
        window(1, "org.kde.dolphin", "org.kde.dolphin.desktop", "Home — Dolphin", "system-file-manager", active = true)
        window(2, "org.kde.konsole", "org.kde.konsole.desktop", "~ : bash — Konsole", "utilities-terminal")
        window(3, "org.kde.konsole", "org.kde.konsole.desktop", "build — Konsole", "utilities-terminal")
        conn.receive(
            Message.Tray(
                listOf(
                    TrayItemInfo(":1.5/StatusNotifierItem", "KDE Connect", "KDE Connect\n2 devices", "kdeconnect", TrayItemInfo.ACTIVE, false, true),
                    TrayItemInfo(":1.6/StatusNotifierItem", "Telegram", "Telegram\n3 unread", "telegram", TrayItemInfo.ATTENTION, false, true),
                    TrayItemInfo(":1.7/StatusNotifierItem", "Steam", "", "steam", TrayItemInfo.PASSIVE, false, true),
                ),
            ),
        )
        idle()
    }

    /** App-wide state goes back to how the app starts, for the tests that run after these. */
    @org.junit.After
    fun tearDown() {
        ShellUi.openWidget = null
        NotificationState.seen.clear()
        NotificationState.popups.clear()
        NotificationState.initialised = false
        BreezeDark.apply(mapOf("accent" to "#3DAEE9", "window" to "#202326"))
    }

    private fun app(id: String, name: String, icon: String, categories: List<String> = emptyList()) = AppEntry(id, name, "", icon, "", categories)

    private fun window(wid: Int, cls: String, appId: String, title: String, icon: String, active: Boolean = false) {
        val frame = Rect(100 * wid, 80 * wid, 1400, 900)
        conn.receive(Message.WindowUpsert(WindowInfo(wid, cls, title, WindowKind.VIDEO, frame, frame, minimized = false, active = active, opacity = 1f, stack = wid, icon = icon, appId = appId)))
    }

    /** Lets [ms] of the app's time pass, frame by frame (nothing here waits on real time: no network). */
    private fun idle(ms: Long = 200) {
        repeat((ms / 16).toInt().coerceAtLeast(1)) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.mainClock.advanceTimeBy(16)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Answers the app's icon requests from this computer's Breeze icons, as the host would. */
    private fun answerIcons() {
        for (m in conn.takeSent()) if (m is Message.IconRequest) {
            val file = iconFile(m.name) ?: continue
            val mime = if (file.name.endsWith(".svg")) "image/svg+xml" else "image/png"
            conn.receive(Message.Icon(m.name, m.size, mime, file.readBytes()))
        }
        idle()
    }

    private fun iconFile(name: String): File? {
        // CONNPOSITOR_NO_ICONS=1: as on a machine without Breeze (CI), only the text fallbacks show.
        if (System.getenv("CONNPOSITOR_NO_ICONS") != null) return null
        for (theme in listOf("breeze-dark", "breeze", "hicolor")) {
            val root = File("/usr/share/icons/$theme")
            if (!root.isDirectory) continue
            root.walkTopDown().maxDepth(4).firstOrNull { it.isFile && (it.name == "$name.svg" || it.name == "$name.png") }?.let { return it }
        }
        return null
    }

    private fun show(content: @Composable () -> Unit) {
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = BreezeDark.accent)) { content() }
        }
        idle()
        answerIcons()
        answerIcons()
    }

    private fun menuState() = ConnpositorMenuState(
        taskbar = TaskbarMode.APP, onTaskbarChange = {}, touchMode = TouchMode.POINTER, onTouchModeChange = {},
        showStats = false, onToggleStats = {}, onDisconnect = {}, onOpenSidebars = {}, onOpenApps = {},
    )

    @Composable
    private fun TaskbarAtBottom() {
        val windows by conn.windows.collectAsState()
        val desktops by conn.desktops.collectAsState()
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Panel(conn, windows.values, desktops, 12f, menuState(), onOpenLauncher = {}, onOpenAppList = {})
        }
    }

    @Test
    fun taskbarWithTrayIcons() {
        show { TaskbarAtBottom() }
        compose.onRoot().captureRoboImage("$out/shell-taskbar.png")
        conn.takeSent()
        // A tap on an active tray icon activates its application; a long press asks for its menu.
        compose.onAllNodesWithContentDescription("kdeconnect").onFirst().performClick()
        idle()
        val tap = conn.takeSent()
        assertTrue("tap sends TrayActivate: $tap", tap.any { it is Message.TrayActivate && it.key == ":1.5/StatusNotifierItem" && it.action == Message.TrayActivate.ACTIVATE })
        compose.onAllNodesWithContentDescription("kdeconnect").onFirst().performTouchInput { longClick() }
        idle()
        val press = conn.takeSent()
        assertTrue("long press asks for the menu: $press", press.any { it is Message.TrayMenuRequest && it.key == ":1.5/StatusNotifierItem" && it.parent == 0 })
        conn.receive(
            Message.TrayMenu(
                ":1.5/StatusNotifierItem", 0,
                listOf(
                    TrayMenuEntry(1, 0, "Send a file", "document-send", TrayMenuEntry.NORMAL, false, true, false),
                    TrayMenuEntry(2, 0, "", "", TrayMenuEntry.SEPARATOR, false, true, false),
                    TrayMenuEntry(3, 0, "Pause notifications", "", TrayMenuEntry.CHECK, true, true, false),
                    TrayMenuEntry(4, 0, "Devices", "", TrayMenuEntry.NORMAL, false, true, true),
                ),
            ),
        )
        idle()
        answerIcons()
        compose.onRoot().captureRoboImage("$out/shell-tray-menu.png")
    }

    @Test
    fun launcher() {
        conn.receive(
            Message.Apps(
                listOf(
                    app("org.kde.dolphin.desktop", "Dolphin", "system-file-manager", listOf("System")),
                    app("org.kde.konsole.desktop", "Konsole", "utilities-terminal", listOf("System")),
                    app("org.kde.kate.desktop", "Kate", "kate", listOf("Utilities", "Development")),
                    app("systemsettings.desktop", "System Settings", "systemsettings", listOf("System")),
                    app("org.kde.krita.desktop", "Krita", "krita", listOf("Graphics")),
                ),
                listOf("systemsettings.desktop", "org.kde.dolphin.desktop", "org.kde.krita.desktop"),
            ),
        )
        show { Launcher(conn, onClose = {}) }
        compose.onRoot().captureRoboImage("$out/shell-launcher.png")
    }

    // ------------------------------------------------------------ Plasma's tray widgets

    private fun shell(topic: String, json: String) {
        conn.receive(Message.ShellUpdate(topic, json))
        idle()
    }

    private fun widgetData() {
        shell("theme", """{"accent":"#926EE4","window":"#202326","header":"#292C30","separator":"#4C4E51","textInactive":"#A1A9B1"}""")
        shell(
            "audio",
            """{"defaultSink":"speakers","defaultSource":"mic","step":5,"maxVolume":150,
            "sinks":[{"index":51,"name":"speakers","description":"Built-in Audio Analog Stereo","icon":"audio-card","volume":64,"muted":false,"virtual":false,"ports":[]},
                     {"index":60,"name":"hdmi","description":"HDMI Output","icon":"video-display","volume":100,"muted":true,"virtual":false,"ports":[]}],
            "sources":[{"index":53,"name":"mic","description":"Built-in Microphone","icon":"audio-input-microphone","volume":40,"muted":false,"virtual":false,"ports":[]}],
            "streams":[{"kind":"play","index":70,"device":51,"label":"Firefox · Müzik — YouTube","icon":"firefox","volume":100,"muted":false,"corked":false,"virtual":false}]}""",
        )
        shell(
            "media",
            """{"active":"org.mpris.MediaPlayer2.elisa","players":[{"bus":"org.mpris.MediaPlayer2.elisa","identity":"Elisa","icon":"elisa","status":"Playing",
            "title":"Gül Bahçesi","artist":"Ayşe","album":"Bahar","art":"","length":215000000,"position":42000000,"positionAt":${System.currentTimeMillis()},"rate":1.0,
            "volume":0.8,"shuffle":false,"loop":"None","canPlay":true,"canPause":true,"canNext":true,"canPrevious":true,"canSeek":true,"canControl":true,"canRaise":true}]}""",
        )
        shell(
            "power",
            """{"onBattery":true,"battery":{"percent":61.0,"state":"discharging","remainingMs":5400000,"icon":"battery-060"},
            "peripherals":[{"name":"Logi MX","type":"mouse","percent":30.0,"icon":"input-mouse-battery"}],
            "profiles":{"choices":["power-saver","balanced","performance"],"active":"balanced","inhibitedReason":"","degradedReason":""},
            "blockSleep":false,"inhibitions":[{"app":"org.kde.kdeconnect.daemon","name":"KDE Connect","reason":"Phone is connected"}],
            "brightness":[{"id":"display0","label":"Built-in Screen","value":5500,"max":10000,"internal":true}]}""",
        )
    }

    private fun showShell() = show {
        Box(Modifier.fillMaxSize()) {
            TaskbarAtBottom()
            TrayWidgetPopup(conn)
        }
    }

    private fun sentActions(): List<Message.ShellAction> = conn.takeSent().filterIsInstance<Message.ShellAction>()

    private fun open(widget: String) {
        compose.onNodeWithTag("tray-$widget").performClick()
        idle()
        answerIcons()
        conn.takeSent()
    }

    @Test
    fun themeRecoloursTheApp() {
        shell("theme", """{"accent":"#926EE4","window":"#101010"}""")
        assertEquals(androidx.compose.ui.graphics.Color(0xFF926EE4), BreezeDark.accent)
        assertEquals(androidx.compose.ui.graphics.Color(0xFF101010), BreezeDark.window)
        shell("theme", """{"accent":"not a colour"}""") // a bad value keeps the current one
        assertEquals(androidx.compose.ui.graphics.Color(0xFF926EE4), BreezeDark.accent)
    }

    @Test
    fun audioWidget() {
        widgetData()
        showShell()
        open("audio")
        compose.onRoot().captureRoboImage("$out/shell-audio.png")
        compose.onNodeWithTag("mute-sink-51").performClick()
        idle()
        val a = sentActions().single()
        assertEquals("audio" to "setMute", a.topic to a.action)
        assertEquals(mapOf("kind" to "sink", "index" to 51.0, "muted" to true), dev.connpositor.protocol.Json.parse(a.json))
    }

    @Test
    fun mediaWidget() {
        widgetData()
        showShell()
        open("media")
        compose.onRoot().captureRoboImage("$out/shell-media.png")
        compose.onNodeWithTag("playPause").performClick()
        idle()
        val a = sentActions().single()
        assertEquals("media" to "playPause", a.topic to a.action)
        assertEquals(mapOf("bus" to "org.mpris.MediaPlayer2.elisa"), dev.connpositor.protocol.Json.parse(a.json))
    }

    @Test
    fun powerWidget() {
        widgetData()
        showShell()
        open("power")
        compose.onRoot().captureRoboImage("$out/shell-power.png")
        compose.onNodeWithTag("profile-performance").performClick()
        idle()
        compose.onNodeWithTag("blockSleep").performClick()
        idle()
        assertEquals(
            listOf("setProfile" to mapOf("profile" to "performance"), "blockSleep" to mapOf("on" to true)),
            sentActions().map { it.action to dev.connpositor.protocol.Json.parse(it.json) },
        )
    }

    @Test
    fun networkWidgetAsksBeforeCuttingThisDeviceOff() {
        widgetData()
        shell(
            "network",
            """{"icon":"network-wireless-60","busy":false,"connectivity":"full","wifiEnabled":true,"wifiHardware":true,
            "active":[{"path":"/org/freedesktop/NetworkManager/ActiveConnection/1","uuid":"u-1","name":"HomeNet","type":"802-11-wireless","state":"activated","vpn":false,"devices":["wlan0"],"carriesDevices":true,"primary":true}],
            "wifi":[{"ssid":"HomeNet","signal":59,"security":"wpa-psk","saved":"/org/freedesktop/NetworkManager/Settings/1","connected":true,"activating":false,"device":"/org/freedesktop/NetworkManager/Devices/1","ap":"/org/freedesktop/NetworkManager/AccessPoint/3","carriesDevices":true},
                    {"ssid":"Office","signal":81,"security":"wpa-psk","saved":"","connected":false,"activating":false,"device":"/org/freedesktop/NetworkManager/Devices/1","ap":"/org/freedesktop/NetworkManager/AccessPoint/5","carriesDevices":false},
                    {"ssid":"eduroam","signal":70,"security":"enterprise","saved":"","connected":false,"activating":false,"device":"/org/freedesktop/NetworkManager/Devices/1","ap":"/org/freedesktop/NetworkManager/AccessPoint/1","carriesDevices":false}],
            "vpns":[]}""",
        )
        showShell()
        open("network")
        compose.onRoot().captureRoboImage("$out/shell-network.png")
        conn.takeSent()
        // Wi-Fi off: asked first, nothing sent until confirmed.
        compose.onNodeWithTag("wifi-switch").performClick()
        idle()
        assertTrue(sentActions().none { it.action == "setWifi" })
        compose.onNodeWithTag("confirm").performClick()
        idle()
        assertEquals(listOf(mapOf("on" to false, "confirmed" to true)), sentActions().filter { it.action == "setWifi" }.map { dev.connpositor.protocol.Json.parse(it.json) })
        // A new WPA network: password inline, a warning (it switches the radio carrying this device), then connect.
        compose.onNodeWithTag("network-Office").performClick()
        idle()
        compose.onNodeWithTag("password-Office").performTextInput("çok gizli şifre")
        idle()
        compose.onNodeWithTag("connect-Office").performClick()
        idle()
        compose.onRoot().captureRoboImage("$out/shell-network-confirm.png")
        assertTrue(sentActions().none { it.action == "connect" })
        compose.onNodeWithTag("confirm").performClick()
        idle()
        val connect = sentActions().single { it.action == "connect" }
        assertEquals(
            mapOf("device" to "/org/freedesktop/NetworkManager/Devices/1", "ap" to "/org/freedesktop/NetworkManager/AccessPoint/5", "keyMgmt" to "wpa-psk", "password" to "çok gizli şifre", "confirmed" to true),
            dev.connpositor.protocol.Json.parse(connect.json),
        )
    }

    private fun notificationsJson(vararg items: String, dnd: Boolean = false) = """{"dnd":$dnd,"items":[${items.joinToString(",")}]}"""

    private fun notification(id: Int, summary: String, body: String, actions: String = "[]", urgency: Int = 1) =
        """{"id":$id,"app":"Telegram","icon":"telegram","desktopEntry":"org.telegram.desktop","summary":"$summary","body":"$body","image":"",
        "actions":$actions,"hasDefault":true,"urgency":$urgency,"time":${System.currentTimeMillis()},"closed":false}"""

    @Test
    fun notificationPopupsAndHistory() {
        widgetData()
        shell("notifications", notificationsJson(notification(1, "Old one", "from before connecting")))
        show {
            Box(Modifier.fillMaxSize()) {
                TaskbarAtBottom()
                NotificationPopups(conn)
                TrayWidgetPopup(conn)
            }
        }
        compose.onAllNodesWithTag("popup-notification-1").assertCountEquals(0) // history, not news
        shell(
            "notifications",
            notificationsJson(
                notification(2, "Ayşe", "Yarın 10:00'da görüşelim mi?", """[{"key":"mark-read","label":"Mark as read"}]"""),
                notification(1, "Old one", "from before connecting"),
            ),
        )
        idle()
        answerIcons()
        compose.onNodeWithTag("popup-notification-2").assertExists()
        compose.onRoot().captureRoboImage("$out/shell-notification-popup.png")
        idle(6000) // an ordinary notification's popup goes after 5 s
        compose.onAllNodesWithTag("popup-notification-2").assertCountEquals(0)
        shell(
            "notifications",
            notificationsJson(
                notification(3, "Battery low", "5% left", urgency = 2), notification(2, "Ayşe", "Yarın 10:00'da görüşelim mi?", """[{"key":"mark-read","label":"Mark as read"}]"""),
                notification(1, "Old one", "from before connecting"),
            ),
        )
        idle(6000) // a critical one stays
        compose.onNodeWithTag("popup-notification-3").assertExists()
        conn.takeSent()
        compose.onNodeWithTag("close-notification-3").performClick() // closes the popup only
        idle()
        compose.onAllNodesWithTag("popup-notification-3").assertCountEquals(0)
        assertEquals(emptyList<Message.ShellAction>(), sentActions())

        open("notifications")
        compose.onRoot().captureRoboImage("$out/shell-notifications.png")
        compose.onNodeWithTag("action-2-mark-read").performClick()
        idle()
        assertEquals(listOf(mapOf("id" to 2.0, "key" to "mark-read")), sentActions().map { dev.connpositor.protocol.Json.parse(it.json) })
        open("notifications")
        compose.onNodeWithTag("clear-notifications").performClick()
        idle()
        assertEquals(listOf("clear"), sentActions().map { it.action })
    }

    @Test
    fun bluetoothAndNightLight() {
        widgetData()
        shell("nightlight", """{"available":true,"enabled":true,"running":true,"inhibited":false,"currentTemperature":4500,"targetTemperature":4500}""")
        shell(
            "bluetooth",
            """{"available":true,"powered":true,"devices":[
            {"path":"/org/bluez/hci0/dev_AA","name":"Klavye","icon":"input-keyboard","connected":true,"paired":true,"battery":80,"input":true},
            {"path":"/org/bluez/hci0/dev_BB","name":"Kulaklık","icon":"audio-headphones","connected":false,"paired":true,"battery":null,"input":false}]}""",
        )
        showShell()
        open("bluetooth")
        compose.onRoot().captureRoboImage("$out/shell-bluetooth.png")
        compose.onNodeWithTag("bt-Klavye").performClick() // an input device: asked first
        idle()
        assertEquals(emptyList<Message.ShellAction>(), sentActions())
        compose.onNodeWithTag("confirm").performClick()
        idle()
        assertEquals(listOf("disconnect" to mapOf("path" to "/org/bluez/hci0/dev_AA", "confirmed" to true)), sentActions().map { it.action to dev.connpositor.protocol.Json.parse(it.json) })
        compose.onNodeWithTag("bt-Kulaklık").performClick()
        idle()
        assertEquals(listOf("connect"), sentActions().map { it.action })

        open("power")
        compose.onNodeWithTag("nightlight-suspend").performClick()
        idle()
        assertEquals(listOf("nightlight" to "suspend"), sentActions().map { it.topic to it.action })
    }

    @Test
    fun windowMenuAndSnapping() {
        conn.receive(Message.Panel(emptyList(), false))
        shell("windows", """{"1":{"keepAbove":false,"keepBelow":false,"fullScreen":false,"maximized":0,"noBorder":false,"attention":false,"modal":false,
            "transientFor":0,"skipTaskbar":false,"closeable":true,"minimizable":true,"maximizable":true,"resizeable":true,"fullScreenable":true,"onAllDesktops":false,"desktops":[1]}}""")
        show { Workspace(conn, 4, TouchMode.POINTER, {}, {}) }
        conn.takeSent()
        compose.onNodeWithTag("window-menu-1").performClick()
        idle()
        compose.onRoot().captureRoboImage("$out/shell-window-menu.png")
        compose.onNodeWithTag("menu-keep-above").performClick()
        idle()
        assertEquals(listOf("set" to mapOf("wid" to 1.0, "prop" to "keepAbove", "value" to true)), sentActions().map { it.action to dev.connpositor.protocol.Json.parse(it.json) })
        compose.onNodeWithTag("window-menu-1").performClick()
        idle()
        compose.onNodeWithTag("menu-tile").performClick()
        idle()
        compose.onNodeWithTag("tile-Right").performClick()
        idle()
        assertEquals(listOf("quickTile" to mapOf("wid" to 1.0, "mode" to "Right")), sentActions().map { it.action to dev.connpositor.protocol.Json.parse(it.json) })

        // Dragging the title bar to the left edge: an outline while dragging, a tile on release.
        compose.onNodeWithTag("titlebar-1").performTouchInput {
            down(center)
            repeat(30) { i -> moveTo(androidx.compose.ui.geometry.Offset(center.x - (center.x + 600f) * (i + 1) / 30f, center.y + 600f)) } // the middle of the edge: a half
        }
        idle()
        compose.onNodeWithTag("snap-preview").assertExists()
        compose.onRoot().captureRoboImage("$out/shell-snap.png")
        compose.onNodeWithTag("titlebar-1").performTouchInput { up() }
        idle()
        compose.onAllNodesWithTag("snap-preview").assertCountEquals(0)
        assertEquals(listOf("quickTile" to mapOf("wid" to 1.0, "mode" to "Left")), sentActions().map { it.action to dev.connpositor.protocol.Json.parse(it.json) })
    }

    @Test
    fun laptopSoundOnThisDevice() {
        widgetData()
        showShell()
        open("audio")
        compose.onNodeWithTag("audio-here").performClick()
        idle()
        assertEquals(listOf(Message.AudioStream(true, false)), conn.takeSent().filterIsInstance<Message.AudioStream>())
        compose.onNodeWithTag("audio-only-here").performClick()
        idle()
        assertEquals(listOf(Message.AudioStream(true, true)), conn.takeSent().filterIsInstance<Message.AudioStream>())
        compose.onRoot().captureRoboImage("$out/shell-audio-here.png")
        // The sound arriving: played without trouble.
        conn.receive(Message.AudioFormat(48000, 2))
        repeat(10) { conn.receive(Message.AudioData(ByteArray(3840))) }
        idle()
        compose.onNodeWithTag("audio-here").performClick()
        idle()
        assertEquals(listOf(Message.AudioStream(false, true)), conn.takeSent().filterIsInstance<Message.AudioStream>())
    }
}
