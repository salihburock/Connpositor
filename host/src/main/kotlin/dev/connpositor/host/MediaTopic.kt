package dev.connpositor.host

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.Variant
import java.awt.Image
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import kotlin.math.abs

@DBusInterfaceName("org.mpris.MediaPlayer2.Player")
interface MprisPlayer : DBusInterface {
    fun Play()
    fun Pause()
    fun PlayPause()
    fun Stop()
    fun Next()
    fun Previous()
    fun Seek(offset: Long)
    fun SetPosition(trackId: DBusPath, position: Long)
}

@DBusInterfaceName("org.mpris.MediaPlayer2")
interface MprisRoot : DBusInterface {
    fun Raise()
}

/**
 * The media player widget (Plasma's media controller) for the tablet: every MPRIS player on the
 * session bus with its track, album art, position and controls, and which one the widget would show
 * (the first one playing, kept while it plays). Players a browser extension mirrors are left out
 * once (Plasma Browser Integration names its page's player by the browser's process id).
 *
 * Read once a second. The position is sent again only when it jumps (a seek, a new track, a pause);
 * the tablet moves it forward by itself in between. Album art is fetched once, scaled to 512 px and
 * named by its file path, which the icon requests serve.
 *
 * Topic "media": { active, players: [{ bus, identity, icon, status, title, artist, album, art,
 * length, position, positionAt, rate, volume, shuffle, loop, canPlay, canPause, canNext, canPrevious,
 * canSeek, canControl, canRaise }] } (times in microseconds; positionAt in epoch milliseconds).
 */
class MediaTopic(
    private val connect: () -> DBusConnection = { DBusConnectionBuilder.forSessionBus().withShared(false).build() },
    private val artDir: Path = defaultArtDir(),
    private val pollMs: Long = 1000,
    private val iconFor: (desktopEntry: String) -> String? = { Applications.get(it)?.icon?.takeIf { i -> i.isNotBlank() } },
    private val fetchArt: Boolean = true,
) : ShellService.Topic {
    override val name = "media"
    private val log = Log("media")
    @Volatile private var running = false
    private var bus: DBusConnection? = null
    private lateinit var publish: (Map<String, Any?>) -> Unit
    /** Per player: the position last sent and when, to tell a seek from playing on. */
    private val sent = ConcurrentHashMap<String, Triple<Long, Long, String>>()
    private val trackIds = ConcurrentHashMap<String, DBusPath>()
    private val art = ConcurrentHashMap<String, String>()
    private val fetching = ConcurrentHashMap.newKeySet<String>()
    private val fetcher = Executors.newSingleThreadExecutor { r -> Thread(r, "media-art").apply { isDaemon = true } }
    @Volatile private var active: String? = null

    override fun start(publish: (Map<String, Any?>) -> Unit) {
        this.publish = publish
        running = true
        thread(name = "media", isDaemon = true) {
            while (running) {
                runCatching { poll() }.onFailure {
                    log.debug("poll: $it")
                    runCatching { bus?.close() }
                    bus = null
                }
                try {
                    Thread.sleep(pollMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    override fun stop() {
        running = false
        runCatching { bus?.close() }
        fetcher.shutdownNow()
    }

    private fun conn(): DBusConnection = bus ?: connect().also { bus = it }

    @Suppress("UNCHECKED_CAST")
    fun poll() {
        val c = conn()
        val dbus = c.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java)
        val names = dbus.ListNames().filter { it.startsWith(PREFIX) }.sorted()
        val raw = names.mapNotNull { name ->
            runCatching {
                val props = c.getRemoteObject(name, PATH, Properties::class.java)
                val player = props.GetAll(PLAYER)
                val root = runCatching { props.GetAll(ROOT) }.getOrDefault(emptyMap())
                Triple(name, player, root)
            }.getOrNull()
        }
        // A browser's own player is hidden where its extension's player stands for the page.
        val mirroredPids = raw.mapNotNull { (_, p, _) -> (unwrap(p["Metadata"]) as? Map<String, Any?>)?.let { num(it["kde:pid"]) } }.toSet()
        val players = raw.filter { (name, p, _) ->
            if (mirroredPids.isEmpty()) return@filter true
            val md = unwrap(p["Metadata"]) as? Map<String, Any?>
            if (md?.containsKey("kde:pid") == true) return@filter true
            val pid = runCatching { dbus.GetConnectionUnixProcessID(name).toLong() }.getOrNull()
            pid == null || pid !in mirroredPids
        }.map { (name, p, root) -> player(name, p, root) }
        val playing = players.filter { it["status"] == "Playing" }.map { it["bus"] as String }
        val current = active
        active = when {
            current != null && current in playing -> current
            playing.isNotEmpty() -> playing.first()
            current != null && players.any { it["bus"] == current } -> current
            else -> players.firstOrNull()?.get("bus") as String?
        }
        sent.keys.retainAll(names.toSet())
        publish(mapOf("active" to active, "players" to players))
    }

    @Suppress("UNCHECKED_CAST")
    private fun player(name: String, p: Map<String, Variant<*>>, root: Map<String, Variant<*>>): Map<String, Any?> {
        val md = unwrap(p["Metadata"]) as? Map<String, Any?> ?: emptyMap()
        val status = unwrap(p["PlaybackStatus"]) as? String ?: "Stopped"
        val rate = (unwrap(p["Rate"]) as? Number)?.toDouble() ?: 1.0
        val track = when (val t = unwrap(md["mpris:trackid"])) {
            is DBusPath -> t
            is String -> runCatching { DBusPath(t) }.getOrNull()
            else -> null
        }
        if (track != null) trackIds[name] = track else trackIds.remove(name)
        val title = unwrap(md["xesam:title"]) as? String ?: ""
        val trackKey = (track?.path ?: "") + "|" + title + "|" + status
        // Position: keep what was sent while it still holds (the tablet extrapolates), else resend.
        val now = System.currentTimeMillis()
        val actual = num(unwrap(p["Position"])) ?: 0L
        val prev = sent[name]
        val predicted = prev?.let { (pos, at, key) -> if (key.endsWith("|Playing")) pos + ((now - at) * 1000 * rate).toLong() else pos }
        val (position, positionAt) = if (prev != null && prev.third == trackKey && predicted != null && abs(actual - predicted) < 1_500_000) {
            prev.first to prev.second
        } else {
            sent[name] = Triple(actual, now, trackKey)
            actual to now
        }
        val desktop = unwrap(root["DesktopEntry"]) as? String
        val artUrl = unwrap(md["mpris:artUrl"]) as? String
        return linkedMapOf(
            "bus" to name,
            "identity" to (unwrap(root["Identity"]) as? String ?: name.removePrefix(PREFIX)),
            "icon" to (desktop?.let(iconFor) ?: desktop ?: name.removePrefix(PREFIX).substringBefore('.')),
            "status" to status,
            "title" to title,
            "artist" to ((unwrap(md["xesam:artist"]) as? List<*>)?.joinToString(", ") ?: unwrap(md["xesam:artist"]) as? String ?: ""),
            "album" to (unwrap(md["xesam:album"]) as? String ?: ""),
            "art" to (artUrl?.let { artPath(it) } ?: ""),
            "length" to (num(unwrap(md["mpris:length"])) ?: 0L),
            "position" to position,
            "positionAt" to positionAt,
            "rate" to rate,
            "volume" to (unwrap(p["Volume"]) as? Number)?.toDouble(),
            "shuffle" to unwrap(p["Shuffle"]) as? Boolean,
            "loop" to unwrap(p["LoopStatus"]) as? String,
            "canPlay" to (unwrap(p["CanPlay"]) == true),
            "canPause" to (unwrap(p["CanPause"]) == true),
            "canNext" to (unwrap(p["CanGoNext"]) == true),
            "canPrevious" to (unwrap(p["CanGoPrevious"]) == true),
            "canSeek" to (unwrap(p["CanSeek"]) == true),
            "canControl" to (unwrap(p["CanControl"]) != false),
            "canRaise" to (unwrap(root["CanRaise"]) == true),
        )
    }

    // ------------------------------------------------------------ album art

    /** The art's local copy, or "" while it is fetched (the next read has it). */
    private fun artPath(url: String): String {
        art[url]?.let { return it }
        if (!fetchArt) return ""
        if (fetching.add(url)) fetcher.execute {
            try {
                val bytes = artBytes(url)
                if (bytes != null) save(bytes)?.let { art[url] = it }
            } catch (e: Exception) {
                log.debug("art $url: $e")
            } finally {
                fetching.remove(url)
            }
        }
        return ""
    }

    private fun artBytes(url: String): ByteArray? = when {
        url.startsWith("file:") -> Path.of(URI(url)).let { if (Files.isRegularFile(it) && Files.size(it) < MAX_ART) Files.readAllBytes(it) else null }
        url.startsWith("data:") -> url.substringAfter(',', "").takeIf { url.substringBefore(',').endsWith(";base64") }?.let { Base64.getDecoder().decode(it) }
        url.startsWith("http://") || url.startsWith("https://") -> {
            val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NORMAL).build()
            val r = client.send(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(8)).build(), HttpResponse.BodyHandlers.ofByteArray())
            r.body().takeIf { r.statusCode() == 200 && it.size < MAX_ART }
        }
        else -> null
    }

    /** Scaled to at most 512 px when Java can read it (else as it is: the app reads WebP too). */
    private fun save(bytes: ByteArray): String? {
        if (!Files.isDirectory(artDir)) Files.createDirectories(artDir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        val img = runCatching { ImageIO.read(bytes.inputStream()) }.getOrNull()
        val out = if (img != null && (img.width > ART_PX || img.height > ART_PX)) {
            val s = ART_PX.toDouble() / maxOf(img.width, img.height)
            val w = (img.width * s).toInt().coerceAtLeast(1)
            val h = (img.height * s).toInt().coerceAtLeast(1)
            val scaled = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            scaled.createGraphics().apply { drawImage(img.getScaledInstance(w, h, Image.SCALE_SMOOTH), 0, 0, null); dispose() }
            ByteArrayOutputStream().also { ImageIO.write(scaled, "jpg", it) }.toByteArray()
        } else bytes
        val hash = MessageDigest.getInstance("SHA-1").digest(out).take(10).joinToString("") { "%02x".format(it) }
        val file = artDir.resolve("$hash.art")
        if (!Files.exists(file)) Files.write(file, out)
        return file.toString()
    }

    // ------------------------------------------------------------ actions

    override fun readOnly(action: String) = false

    override fun action(action: String, args: Map<String, Any?>) {
        val name = args["bus"] as? String ?: active ?: return
        if (!name.startsWith(PREFIX)) return
        val c = conn()
        val player = c.getRemoteObject(name, PATH, MprisPlayer::class.java)
        val props = c.getRemoteObject(name, PATH, Properties::class.java)
        when (action) {
            "playPause" -> player.PlayPause()
            "play" -> player.Play()
            "pause" -> player.Pause()
            "stop" -> player.Stop()
            "next" -> player.Next()
            "previous" -> player.Previous()
            "seek" -> {
                val to = (args["position"] as? Number)?.toLong() ?: return
                val track = trackIds[name]
                if (track != null && track.path != NO_TRACK) player.SetPosition(track, to.coerceAtLeast(0))
                else player.Seek(to - (num(unwrap(props.Get<Any>(PLAYER, "Position"))) ?: 0L))
            }
            "setVolume" -> props.Set(PLAYER, "Volume", ((args["volume"] as? Number)?.toDouble() ?: return).coerceIn(0.0, 1.0))
            "setShuffle" -> props.Set(PLAYER, "Shuffle", args["on"] == true)
            "setLoop" -> (args["loop"] as? String)?.takeIf { it in setOf("None", "Track", "Playlist") }?.let { props.Set(PLAYER, "LoopStatus", it) }
            "raise" -> c.getRemoteObject(name, PATH, MprisRoot::class.java).Raise()
            "select" -> active = name
            else -> return
        }
        runCatching { poll() }
    }

    companion object {
        const val PREFIX = "org.mpris.MediaPlayer2."
        const val PATH = "/org/mpris/MediaPlayer2"
        const val PLAYER = "org.mpris.MediaPlayer2.Player"
        const val ROOT = "org.mpris.MediaPlayer2"
        private const val NO_TRACK = "/org/mpris/MediaPlayer2/TrackList/NoTrack"
        private const val ART_PX = 512
        private const val MAX_ART = 8L * 1024 * 1024

        fun defaultArtDir(): Path {
            val base = System.getenv("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() } ?: System.getProperty("java.io.tmpdir")
            return Path.of(base, "connpositor-art")
        }

        private fun unwrap(v: Any?): Any? = if (v is Variant<*>) unwrap(v.value) else v

        private fun num(v: Any?): Long? = (unwrap(v) as? Number)?.toLong()
    }
}
