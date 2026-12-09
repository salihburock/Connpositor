package dev.connpositor.client

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Linux evdev key codes by name, for key combos written as "Ctrl+Shift+T" (case-insensitive;
 * the "+" key itself is "Plus"). Codes are physical keys, as on a US keyboard.
 */
object KeyNames {
    const val CTRL = 29
    const val SHIFT = 42
    const val ALT = 56
    const val META = 125
    const val TAB = 15

    val MODIFIERS = setOf(CTRL, SHIFT, ALT, META, 97, 54, 100, 126)

    private val codes: Map<String, Int> = HashMap<String, Int>().apply {
        "QWERTYUIOP".forEachIndexed { i, c -> put(c.toString(), 16 + i) }
        "ASDFGHJKL".forEachIndexed { i, c -> put(c.toString(), 30 + i) }
        "ZXCVBNM".forEachIndexed { i, c -> put(c.toString(), 44 + i) }
        for (d in 1..9) put(d.toString(), 1 + d)
        put("0", 11)
        for (f in 1..10) put("F$f", 58 + f)
        put("F11", 87); put("F12", 88)
        for (f in 13..24) put("F$f", 183 + (f - 13))
        val named = mapOf(
            "ESC" to 1, "ESCAPE" to 1, "MINUS" to 12, "-" to 12, "EQUAL" to 13, "=" to 13, "PLUS" to 13,
            "BACKSPACE" to 14, "⌫" to 14, "TAB" to 15, "[" to 26, "]" to 27, "ENTER" to 28, "RETURN" to 28,
            "CTRL" to CTRL, "CONTROL" to CTRL, ";" to 39, "'" to 40, "`" to 41, "GRAVE" to 41,
            "SHIFT" to SHIFT, "\\" to 43, "BACKSLASH" to 43, "," to 51, "COMMA" to 51, "." to 52, "PERIOD" to 52,
            "/" to 53, "SLASH" to 53, "ALT" to ALT, "SPACE" to 57, "CAPSLOCK" to 58, "PRINT" to 99,
            "PRTSC" to 99, "ALTGR" to 100, "HOME" to 102, "UP" to 103, "↑" to 103, "PGUP" to 104,
            "PAGEUP" to 104, "LEFT" to 105, "←" to 105, "RIGHT" to 106, "→" to 106, "END" to 107,
            "DOWN" to 108, "↓" to 108, "PGDN" to 109, "PAGEDOWN" to 109, "INSERT" to 110, "INS" to 110,
            "DELETE" to 111, "DEL" to 111, "MUTE" to 113, "VOLUMEDOWN" to 114, "VOLUMEUP" to 115,
            "PAUSE" to 119, "META" to META, "SUPER" to META, "WIN" to META, "MENU" to 127,
            "NEXTSONG" to 163, "NEXT" to 163, "PLAYPAUSE" to 164, "PREVIOUSSONG" to 165, "PREVIOUS" to 165,
            "STOP" to 166, "BRIGHTNESSDOWN" to 224, "BRIGHTNESSUP" to 225,
        )
        putAll(named)
    }

    /** The keys of [combo] ("Ctrl+Shift+T"), in press order, or null if a name is unknown. */
    fun parse(combo: String): IntArray? {
        // An empty part ("Ctrl+", "Ctrl++T") is an unfinished combo, not Ctrl alone.
        val parts = combo.split('+').map { it.trim() }
        if (parts.any { it.isEmpty() }) return null
        return parts.map { codes[it.uppercase()] ?: return null }.toIntArray()
    }

    fun modifier(name: String): Int? = when (name.trim().lowercase()) {
        "ctrl", "control" -> CTRL
        "shift" -> SHIFT
        "alt" -> ALT
        "meta", "super", "win" -> META
        else -> null
    }
}

/** A sidebar button: what it shows and what it does (an action spec, see [Actions]). */
data class SideButton(val label: String, val action: String)

/**
 * A preset: the buttons of both sidebars. A gamepad preset shows an Xbox-style controller instead,
 * its left half in the left sidebar and its right half in the right one.
 */
data class SidebarPreset(
    val name: String,
    val left: List<SideButton>,
    val right: List<SideButton>,
    val gamepad: Boolean = false,
)

enum class SidebarMode {
    /** Only in space the desktop does not use (e.g. beside a 16:9 desktop on a 20:9 phone). */
    AUTO,

    /** Always; the desktop shrinks if there is no free space. */
    ALWAYS,
    OFF,
}

/**
 * Action specs, stored as text so they can be typed in the editor:
 *
 *  - `keys:Ctrl+Shift+T` — a key combo, held while the button is held (to whatever has focus)
 *  - `mod:Ctrl` — a sticky modifier: stays down until the next key, click or a second tap
 *  - `kde:kwin/Overview` — a KDE global shortcut (component/name, as in System Settings)
 *  - `app:org.kde.dolphin.desktop` — start an application on the laptop
 *  - `do:<builtin>` — see [BUILTINS]
 */
object Actions {
    val BUILTINS = linkedMapOf(
        "alt-tab" to "Window switcher (tap: last window; hold and slide: pick)",
        "copy" to "Copy on the laptop and to this device",
        "paste" to "Paste (this device's clipboard if it changed, else the laptop's)",
        "clipboard" to "Clipboard history of the laptop",
        "desktop-prev" to "Previous virtual desktop",
        "desktop-next" to "Next virtual desktop",
        "show-desktop" to "Show the desktop",
        "launcher" to "Plasma's application launcher",
        "touch-mode" to "Switch touch mode (mouse / direct)",
    )

    /** A short description of [spec], or null if it is not valid. */
    fun describe(spec: String): String? {
        val kind = spec.substringBefore(':', "")
        val arg = spec.substringAfter(':', "")
        if (arg.isBlank()) return null
        return when (kind) {
            "keys" -> KeyNames.parse(arg)?.let { "keys $arg" }
            "mod" -> KeyNames.modifier(arg)?.let { "sticky $arg" }
            "kde" -> arg.takeIf { it.contains('/') && it.substringBefore('/').matches(Regex("[A-Za-z0-9_]+")) }
                ?.let { "KDE shortcut ${it.substringAfter('/')}" }
            "app" -> "start $arg"
            "do" -> BUILTINS[arg]
            else -> null
        }
    }

    /** Ready-made buttons for the editor's "Add" menu: group to buttons. */
    val CATALOG: List<Pair<String, List<SideButton>>> = listOf(
        "Windows & desktops" to listOf(
            SideButton("⇄ Switch", "do:alt-tab"),
            SideButton("Overview", "kde:kwin/Overview"),
            SideButton("Windows", "kde:kwin/Expose"),
            SideButton("Grid", "kde:kwin/Grid View"),
            SideButton("Desktop", "do:show-desktop"),
            SideButton("◂ Desk", "do:desktop-prev"),
            SideButton("Desk ▸", "do:desktop-next"),
            SideButton("Launcher", "do:launcher"),
            SideButton("Run", "kde:org_kde_krunner_desktop/_launch"),
            SideButton("Close", "kde:kwin/Window Close"),
            SideButton("Maximize", "kde:kwin/Window Maximize"),
            SideButton("Minimize", "kde:kwin/Window Minimize"),
            SideButton("Touch mode", "do:touch-mode"),
        ),
        "Clipboard" to listOf(
            SideButton("Copy", "do:copy"),
            SideButton("Paste", "do:paste"),
            SideButton("Cut", "keys:Ctrl+X"),
            SideButton("Clipboard", "do:clipboard"),
        ),
        "Modifiers (sticky)" to listOf(
            SideButton("Ctrl", "mod:Ctrl"), SideButton("Shift", "mod:Shift"),
            SideButton("Alt", "mod:Alt"), SideButton("Meta", "mod:Meta"),
        ),
        "Editing" to listOf(
            SideButton("Undo", "keys:Ctrl+Z"), SideButton("Redo", "keys:Ctrl+Shift+Z"),
            SideButton("Select all", "keys:Ctrl+A"), SideButton("Find", "keys:Ctrl+F"),
            SideButton("Save", "keys:Ctrl+S"), SideButton("New tab", "keys:Ctrl+T"),
            SideButton("Close tab", "keys:Ctrl+W"), SideButton("Reload", "keys:F5"),
            SideButton("Esc", "keys:Esc"), SideButton("Enter", "keys:Enter"), SideButton("Tab", "keys:Tab"),
            SideButton("⌫", "keys:Backspace"), SideButton("Del", "keys:Delete"),
            SideButton("↑", "keys:Up"), SideButton("↓", "keys:Down"),
            SideButton("←", "keys:Left"), SideButton("→", "keys:Right"),
            SideButton("Home", "keys:Home"), SideButton("End", "keys:End"),
            SideButton("PgUp", "keys:PgUp"), SideButton("PgDn", "keys:PgDn"),
        ),
        "Terminal" to listOf(
            SideButton("^C", "keys:Ctrl+C"), SideButton("^D", "keys:Ctrl+D"), SideButton("^R", "keys:Ctrl+R"),
            SideButton("^L", "keys:Ctrl+L"), SideButton("^Z", "keys:Ctrl+Z"),
            SideButton("New tab", "keys:Ctrl+Shift+T"), SideButton("Next tab", "keys:Shift+Right"),
            SideButton("Prev tab", "keys:Shift+Left"),
        ),
        "Media" to listOf(
            SideButton("⏯", "kde:mediacontrol/playpausemedia"), SideButton("⏮", "kde:mediacontrol/previousmedia"),
            SideButton("⏭", "kde:mediacontrol/nextmedia"), SideButton("⏹", "kde:mediacontrol/stopmedia"),
            SideButton("Vol −", "kde:kmix/decrease_volume"), SideButton("Vol +", "kde:kmix/increase_volume"),
            SideButton("Mute", "kde:kmix/mute"),
            SideButton("Screenshot", "kde:org_kde_spectacle_desktop/RectangularRegionScreenShot"),
        ),
    )

    val PRESETS: List<SidebarPreset> = listOf(
        SidebarPreset(
            "Desktop",
            left = listOf(
                SideButton("⇄ Switch", "do:alt-tab"), SideButton("Overview", "kde:kwin/Overview"),
                SideButton("Windows", "kde:kwin/Expose"), SideButton("Desktop", "do:show-desktop"),
                SideButton("◂ Desk", "do:desktop-prev"), SideButton("Desk ▸", "do:desktop-next"),
                SideButton("Launcher", "do:launcher"), SideButton("Run", "kde:org_kde_krunner_desktop/_launch"),
                SideButton("Maximize", "kde:kwin/Window Maximize"), SideButton("Close", "kde:kwin/Window Close"),
            ),
            right = listOf(
                SideButton("Copy", "do:copy"), SideButton("Paste", "do:paste"),
                SideButton("Cut", "keys:Ctrl+X"), SideButton("Clipboard", "do:clipboard"),
                SideButton("Undo", "keys:Ctrl+Z"), SideButton("Redo", "keys:Ctrl+Shift+Z"),
                SideButton("Esc", "keys:Esc"), SideButton("Enter", "keys:Enter"),
                SideButton("Ctrl", "mod:Ctrl"), SideButton("Shift", "mod:Shift"),
                SideButton("Alt", "mod:Alt"), SideButton("Meta", "mod:Meta"),
            ),
        ),
        SidebarPreset(
            "Editing",
            left = listOf(
                SideButton("Ctrl", "mod:Ctrl"), SideButton("Shift", "mod:Shift"),
                SideButton("Alt", "mod:Alt"), SideButton("Select all", "keys:Ctrl+A"),
                SideButton("Undo", "keys:Ctrl+Z"), SideButton("Redo", "keys:Ctrl+Shift+Z"),
                SideButton("Find", "keys:Ctrl+F"), SideButton("Save", "keys:Ctrl+S"),
                SideButton("Copy", "do:copy"), SideButton("Paste", "do:paste"),
            ),
            // Two columns: PgUp ↑ / ← → / PgDn ↓ forms an arrow cluster.
            right = listOf(
                SideButton("PgUp", "keys:PgUp"), SideButton("↑", "keys:Up"),
                SideButton("←", "keys:Left"), SideButton("→", "keys:Right"),
                SideButton("PgDn", "keys:PgDn"), SideButton("↓", "keys:Down"),
                SideButton("Home", "keys:Home"), SideButton("End", "keys:End"),
                SideButton("⌫", "keys:Backspace"), SideButton("Del", "keys:Delete"),
                SideButton("Tab", "keys:Tab"), SideButton("Enter", "keys:Enter"),
            ),
        ),
        SidebarPreset(
            "Terminal",
            left = listOf(
                SideButton("Esc", "keys:Esc"), SideButton("Tab", "keys:Tab"),
                SideButton("^C", "keys:Ctrl+C"), SideButton("^D", "keys:Ctrl+D"),
                SideButton("^R", "keys:Ctrl+R"), SideButton("^L", "keys:Ctrl+L"),
                SideButton("^Z", "keys:Ctrl+Z"), SideButton("Paste", "do:paste"),
                SideButton("Ctrl", "mod:Ctrl"), SideButton("Alt", "mod:Alt"),
            ),
            right = listOf(
                SideButton("PgUp", "keys:PgUp"), SideButton("↑", "keys:Up"),
                SideButton("←", "keys:Left"), SideButton("→", "keys:Right"),
                SideButton("PgDn", "keys:PgDn"), SideButton("↓", "keys:Down"),
                SideButton("Home", "keys:Home"), SideButton("End", "keys:End"),
                SideButton("New tab", "keys:Ctrl+Shift+T"), SideButton("Next tab", "keys:Shift+Right"),
                SideButton("Copy", "do:copy"), SideButton("Enter", "keys:Enter"),
            ),
        ),
        SidebarPreset(
            "Media",
            left = listOf(
                SideButton("⏯ Play", "kde:mediacontrol/playpausemedia"), SideButton("⏹ Stop", "kde:mediacontrol/stopmedia"),
                SideButton("⏮ Prev", "kde:mediacontrol/previousmedia"), SideButton("⏭ Next", "kde:mediacontrol/nextmedia"),
            ),
            right = listOf(
                SideButton("Vol −", "kde:kmix/decrease_volume"), SideButton("Vol +", "kde:kmix/increase_volume"),
                SideButton("Mute", "kde:kmix/mute"),
                SideButton("Screenshot", "kde:org_kde_spectacle_desktop/RectangularRegionScreenShot"),
            ),
        ),
        SidebarPreset("Gamepad", emptyList(), emptyList(), gamepad = true),
    )
}

/** Sidebar settings and presets of this device (phone and tablet differ), in shared preferences. */
data class SidebarConfig(
    val mode: SidebarMode = SidebarMode.AUTO,
    val presets: List<SidebarPreset> = Actions.PRESETS,
    val current: Int = 0,
    /** Forward a game controller connected to this device to the laptop's virtual controller. */
    val forwardController: Boolean = true,
) {
    val preset: SidebarPreset get() = presets.getOrElse(current) { presets.first() }

    fun save(context: Context) {
        val json = JSONObject()
            .put("mode", mode.name)
            .put("current", current)
            .put("forwardController", forwardController)
            .put("presets", JSONArray(presets.map { it.toJson() }))
        context.getSharedPreferences("connpositor", Context.MODE_PRIVATE).edit().putString(KEY, json.toString()).apply()
    }

    companion object {
        private const val KEY = "sidebars"

        fun load(context: Context): SidebarConfig {
            val text = context.getSharedPreferences("connpositor", Context.MODE_PRIVATE).getString(KEY, null)
                ?: return SidebarConfig()
            return runCatching {
                val json = JSONObject(text)
                val presets = json.getJSONArray("presets").let { a -> List(a.length()) { a.getJSONObject(it).toPreset() } }
                    .ifEmpty { Actions.PRESETS }
                SidebarConfig(
                    mode = runCatching { SidebarMode.valueOf(json.getString("mode")) }.getOrDefault(SidebarMode.AUTO),
                    presets = presets,
                    current = json.optInt("current", 0).coerceIn(0, presets.size - 1),
                    forwardController = json.optBoolean("forwardController", true),
                )
            }.getOrElse { SidebarConfig() }
        }

        private fun SidebarPreset.toJson() = JSONObject()
            .put("name", name).put("gamepad", gamepad)
            .put("left", JSONArray(left.map { it.toJson() }))
            .put("right", JSONArray(right.map { it.toJson() }))

        private fun SideButton.toJson() = JSONObject().put("label", label).put("action", action)

        private fun JSONObject.toPreset() = SidebarPreset(
            name = getString("name"),
            left = buttons(optJSONArray("left")),
            right = buttons(optJSONArray("right")),
            gamepad = optBoolean("gamepad", false),
        )

        private fun buttons(a: JSONArray?): List<SideButton> =
            if (a == null) emptyList() else List(a.length()) { a.getJSONObject(it).let { o -> SideButton(o.getString("label"), o.getString("action")) } }
    }
}
