package dev.connpositor.host

import dev.connpositor.protocol.DEFAULT_PORT
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.TrustedDevices
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Properties

/**
 * Host settings, read from `~/.config/connpositor/host.conf` (Java properties format)
 * and overridable on the command line (`--key=value`).
 */
data class Config(
    val bind: String = "0.0.0.0",
    val port: Int = DEFAULT_PORT,
    val wincast: String = home(".local/bin/connpositor-wincast"),
    val inputHelper: String = home(".local/bin/connpositor-input"),
    /** Attaches USB devices shared by a phone or tablet (USB/IP), see UsbService. */
    val usbHelper: String = home(".local/bin/connpositor-usbip"),
    /** tmux socket name (`tmux -L`) used for mirrored and tablet-only terminals. */
    val tmuxSocket: String = "connpositor",
    /** If set, VS Code windows open this URL (code-server / `code serve-web`) instead of video. */
    val codeServerUrl: String = "",
    /** Disable all input injection (view-only). */
    val viewOnly: Boolean = false,
    val maxBitrateKbps: Int = 40_000,
    val fps: Int = 60,
    /** Image shown behind the windows on the tablet; empty = the Plasma desktop's image wallpaper. */
    val wallpaper: String = "",
    /** Accept pairing requests from new devices (each one still needs a click on this computer). */
    val pairing: Boolean = true,
    /** Announce this computer on the local network (mDNS / DNS-SD through Avahi). */
    val discovery: Boolean = true,
    /**
     * Show Dolphin windows as Connpositor's own file grid (listings and thumbnails) instead of
     * Dolphin itself (drawn with the Qt plugin, or video).
     */
    val dolphinListing: Boolean = false,
    /** Show an icon with a menu in the system tray. */
    val tray: Boolean = true,
) {
    companion object {
        private val log = Log("config")
        val dir: Path = Path.of(System.getenv("XDG_CONFIG_HOME") ?: home(".config"), "connpositor")
        private val file: Path = dir.resolve("host.conf")

        fun home(rel: String): String = Path.of(System.getProperty("user.home"), rel).toString()

        fun load(args: Array<String>): Config {
            val props = Properties()
            if (Files.exists(file)) Files.newBufferedReader(file).use { props.load(it) }
            if (props.remove("token") != null) {
                // Protocol 2's shared token: devices pair with their own certificates now.
                save(props)
                log.info("removed the old pairing token from $file (devices pair with a code now)")
            }
            for (arg in args) {
                if (!arg.startsWith("--") || !arg.contains('=')) continue
                val (k, v) = arg.removePrefix("--").split('=', limit = 2)
                props.setProperty(k, v)
            }
            val d = Config()
            return Config(
                bind = props.getProperty("bind", d.bind),
                port = props.getProperty("port")?.toIntOrNull() ?: d.port,
                wincast = props.getProperty("wincast", d.wincast),
                inputHelper = props.getProperty("input", d.inputHelper),
                usbHelper = props.getProperty("usbip", d.usbHelper),
                tmuxSocket = props.getProperty("tmux-socket", d.tmuxSocket),
                codeServerUrl = props.getProperty("code-server-url", d.codeServerUrl),
                viewOnly = props.getProperty("view-only")?.toBoolean() ?: d.viewOnly,
                maxBitrateKbps = props.getProperty("max-bitrate")?.toIntOrNull() ?: d.maxBitrateKbps,
                fps = props.getProperty("fps")?.toIntOrNull() ?: d.fps,
                wallpaper = props.getProperty("wallpaper", d.wallpaper),
                pairing = props.getProperty("pairing")?.toBoolean() ?: d.pairing,
                discovery = props.getProperty("discovery")?.toBoolean() ?: d.discovery,
                dolphinListing = props.getProperty("dolphin-listing")?.toBoolean() ?: d.dolphinListing,
                tray = props.getProperty("tray")?.toBoolean() ?: d.tray,
            )
        }

        /** Changes one setting in `host.conf` (from the tray menu); comments and other lines stay as they are. */
        @Synchronized
        fun store(key: String, value: String) {
            val old = if (Files.exists(file)) Files.readAllLines(file) else listOf("#Connpositor host settings")
            Files.createDirectories(dir)
            val tmp = dir.resolve("host.conf.tmp")
            Files.deleteIfExists(tmp)
            Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            Files.write(tmp, withSetting(old, key, value))
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }

        /** [lines] with `key=value` in place of the setting's line (its last one counts), or added at the end. */
        internal fun withSetting(lines: List<String>, key: String, value: String): List<String> {
            val at = lines.indices.filter { Regex("\\s*${Regex.escape(key)}\\s*([=:\\s].*)?").matches(lines[it]) }
            if (at.isEmpty()) return lines + "$key=$value"
            return lines.mapIndexedNotNull { i, line -> if (i == at.last()) "$key=$value" else line.takeIf { i !in at } }
        }

        /** This computer's TLS identity (`host.key` / `host.crt`, created on first start). */
        fun identity(): Identity = Identity.loadOrCreate(dir.toFile(), "host", "Connpositor host")

        /** Devices allowed to connect (`devices.conf`). */
        fun trustedDevices(): TrustedDevices = TrustedDevices(dir.resolve("devices.conf").toFile())

        private fun save(props: Properties) {
            Files.createDirectories(dir)
            Files.newBufferedWriter(file).use { props.store(it, "Connpositor host settings") }
            runCatching { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")) }
        }
    }
}
