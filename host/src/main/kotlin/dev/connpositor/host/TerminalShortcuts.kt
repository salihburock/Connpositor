package dev.connpositor.host

import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.interfaces.DBusInterface
import java.util.concurrent.ConcurrentHashMap

/**
 * Global shortcuts typed in a terminal view. On the laptop, Plasma takes Ctrl+Alt+T, Alt+F2,
 * Ctrl+F1 and the like before the terminal sees them. The tablet's terminal views turn every key
 * into terminal input, so the host recognises the input of one such key combination and, if the
 * laptop has it as a global shortcut, presses it there instead of typing it into the terminal.
 * Every other combination stays terminal input. Meta and Alt+Tab never get here: the app sends them
 * as key presses itself.
 */
class TerminalShortcuts(private val isGlobal: (qtKey: Int) -> Boolean, private val press: (IntArray) -> Unit) {
    /** True when [data] was a global shortcut of the laptop, now pressed there. */
    fun handle(data: ByteArray): Boolean {
        val combo = decode(data) ?: return false
        if (!isGlobal(combo.qtKey)) return false
        press(combo.evdev)
        return true
    }

    /** A key combination: Qt's code for it (how KDE stores shortcuts) and the evdev keys to press, modifiers first. */
    class Combo(val qtKey: Int, val evdev: IntArray) {
        override fun toString() = "Combo(0x${qtKey.toString(16)}, ${evdev.toList()})"
    }

    companion object {
        const val QT_SHIFT = 0x02000000
        const val QT_CTRL = 0x04000000
        const val QT_ALT = 0x08000000
        const val QT_META = 0x10000000

        private const val ESC = '\u001b'
        private val CSI = Regex("""\u001b\[(\d+)(?:;(\d+))?([~A-DFHPQRS])""")
        private val SS3 = Regex("""\u001bO([P-S])""")

        private const val KEY_LEFTCTRL = 29
        private const val KEY_LEFTALT = 56
        private const val KEY_LEFTSHIFT = 42
        private const val KEY_LEFTMETA = 125

        /** (Qt key, evdev code) of the keys terminals send as CSI/SS3 sequences, by the sequence's final character. */
        private val BY_FINAL = mapOf(
            'A' to (0x01000013 to 103), 'B' to (0x01000015 to 108), 'C' to (0x01000014 to 106), 'D' to (0x01000012 to 105),
            'H' to (0x01000010 to 102), 'F' to (0x01000011 to 107),
            'P' to (0x01000030 to 59), 'Q' to (0x01000031 to 60), 'R' to (0x01000032 to 61), 'S' to (0x01000033 to 62),
        )

        /** The same for `ESC [ n ~` sequences, by n. */
        private val BY_NUMBER = mapOf(
            1 to (0x01000010 to 102), 7 to (0x01000010 to 102), 4 to (0x01000011 to 107), 8 to (0x01000011 to 107),
            2 to (0x01000006 to 110), 3 to (0x01000007 to 111), 5 to (0x01000016 to 104), 6 to (0x01000017 to 109),
            15 to (0x01000034 to 63), 17 to (0x01000035 to 64), 18 to (0x01000036 to 65), 19 to (0x01000037 to 66),
            20 to (0x01000038 to 67), 21 to (0x01000039 to 68), 23 to (0x0100003a to 87), 24 to (0x0100003b to 88),
        )

        private fun isFunctionKey(qtKey: Int) = qtKey in 0x01000030..0x0100003b

        /**
         * The key combination [data] encodes, if it is one that could be a global shortcut: Alt or
         * Ctrl+Alt with a letter, Alt with a digit or Space, function keys, and modified special keys
         * (arrows, Home, Delete...). Plain keys and Ctrl+letter are always terminal input.
         */
        fun decode(data: ByteArray): Combo? {
            if (data.size < 2 || data.size > 12 || data[0] != ESC.code.toByte()) return null
            val s = String(data, Charsets.UTF_8)
            if (s.length == 2) return altKey(s[1])
            SS3.matchEntire(s)?.let { m ->
                val (qt, code) = BY_FINAL.getValue(m.groupValues[1][0])
                return Combo(qt, intArrayOf(code))
            }
            val m = CSI.matchEntire(s) ?: return null
            val n = m.groupValues[1].toInt()
            val mods = m.groupValues[2].ifEmpty { "1" }.toInt() - 1
            if (mods !in 0..15) return null
            val final = m.groupValues[3][0]
            val (qt, code) = (if (final == '~') BY_NUMBER[n] else BY_FINAL[final].takeIf { n == 1 }) ?: return null
            if (mods == 0 && !isFunctionKey(qt)) return null
            var qtMods = 0
            val keys = ArrayList<Int>()
            if (mods and 4 != 0) { qtMods = qtMods or QT_CTRL; keys += KEY_LEFTCTRL }
            if (mods and 2 != 0) { qtMods = qtMods or QT_ALT; keys += KEY_LEFTALT }
            if (mods and 1 != 0) { qtMods = qtMods or QT_SHIFT; keys += KEY_LEFTSHIFT }
            if (mods and 8 != 0) { qtMods = qtMods or QT_META; keys += KEY_LEFTMETA }
            keys += code
            return Combo(qtMods or qt, keys.toIntArray())
        }

        /** ESC followed by one character: Alt with that key, or Ctrl+Alt with a letter. */
        private fun altKey(c: Char): Combo? = when (c) {
            // Ctrl+letter is a control character; 0x08, 0x09, 0x0a and 0x0d are as well Backspace,
            // Tab and Enter (Alt+Backspace...), so those few stay terminal input.
            in '\u0001'..'\u001a' -> if (c.code in intArrayOf(8, 9, 10, 13)) null else {
                val letter = 'a' + (c.code - 1)
                Combo(QT_CTRL or QT_ALT or letter.uppercaseChar().code, intArrayOf(KEY_LEFTCTRL, KEY_LEFTALT, UsKeymap.lookup(letter)!!.first))
            }
            in 'a'..'z', in '0'..'9', ' ' -> Combo(QT_ALT or c.uppercaseChar().code, intArrayOf(KEY_LEFTALT, UsKeymap.lookup(c)!!.first))
            in 'A'..'Z' -> Combo(QT_ALT or QT_SHIFT or c.code, intArrayOf(KEY_LEFTALT, KEY_LEFTSHIFT, UsKeymap.lookup(c)!!.first))
            else -> null
        }
    }
}

/** What KDE's global shortcut service knows about one shortcut (only its existence is used here). */
class GlobalShortcutInfo(
    @field:Position(0) val uniqueName: String,
    @field:Position(1) val friendlyName: String,
    @field:Position(2) val componentUniqueName: String,
    @field:Position(3) val componentFriendlyName: String,
    @field:Position(4) val contextUniqueName: String,
    @field:Position(5) val contextFriendlyName: String,
    @field:Position(6) val keys: List<Int>,
    @field:Position(7) val defaultKeys: List<Int>,
) : Struct()

@DBusInterfaceName("org.kde.KGlobalAccel")
interface KGlobalAccelIface : DBusInterface {
    fun getGlobalShortcutsByKey(key: Int): List<GlobalShortcutInfo>
}

/** Whether a key combination is one of the laptop's global shortcuts (asked once a minute at most per combination). */
class GlobalShortcutLookup(private val kwin: KWinBridge) {
    private val log = Log("shortcuts")
    private val known = ConcurrentHashMap<Int, Pair<Boolean, Long>>()

    fun isGlobal(qtKey: Int): Boolean {
        val now = System.currentTimeMillis()
        known[qtKey]?.let { (global, at) -> if (now - at < CACHE_MS) return global }
        val global = runCatching {
            kwin.remote("org.kde.kglobalaccel", "/kglobalaccel", KGlobalAccelIface::class.java).getGlobalShortcutsByKey(qtKey).isNotEmpty()
        }.getOrElse {
            log.debug("cannot ask kglobalaccel: $it")
            false
        }
        known[qtKey] = global to now
        return global
    }

    private companion object {
        const val CACHE_MS = 60_000L
    }
}
