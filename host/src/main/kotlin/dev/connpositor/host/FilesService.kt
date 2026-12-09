package dev.connpositor.host

import dev.connpositor.protocol.FileEntry
import dev.connpositor.protocol.Message
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.concurrent.thread

/**
 * File-manager windows (Dolphin): folder listings, icons and thumbnails are sent as data and
 * drawn natively by the client. The folder follows the Dolphin window's title where possible.
 */
class FilesService(private val hub: Hub) {
    private val log = Log("files")
    private val home: Path = Path.of(System.getProperty("user.home"))
    private val paths = ConcurrentHashMap<Int, Path>()
    private val subscribers = ConcurrentHashMap<Int, CopyOnWriteArraySet<ClientConnection>>()
    private val watcher: WatchService = FileSystems.getDefault().newWatchService()
    private val watchKeys = ConcurrentHashMap<Int, WatchKey>()
    /** Background work for client requests (listings, icons, thumbnails, app lists, launches). */
    val workers = Executors.newFixedThreadPool(3) { Thread(it, "files").apply { isDaemon = true } }
    private val pendingRefresh = ConcurrentHashMap.newKeySet<Int>()

    init {
        thread(name = "files-watch", isDaemon = true) { watchLoop() }
    }

    fun subscribe(hw: HostWindow, c: ClientConnection) {
        subscribers.getOrPut(hw.wid) { CopyOnWriteArraySet() } += c
        val path = paths.getOrPut(hw.wid) { pathFromCaption(hw, null) ?: home }
        workers.execute { sendListing(hw.wid, path, listOf(c)) }
        watch(hw.wid, path)
    }

    fun unsubscribe(wid: Int, c: ClientConnection) {
        val set = subscribers[wid] ?: return
        set -= c
        if (set.isEmpty()) stop(wid)
    }

    fun stop(wid: Int) {
        subscribers.remove(wid)
        watchKeys.remove(wid)?.cancel()
    }

    fun navigate(wid: Int, path: String) {
        val p = runCatching { Path.of(path).normalize() }.getOrNull() ?: return
        if (!Files.isDirectory(p)) return
        paths[wid] = p
        watch(wid, p)
        workers.execute { sendListing(wid, p, subscribers[wid]?.toList() ?: emptyList()) }
    }

    /** The Dolphin window title changed: follow it if we can tell which folder it shows. */
    fun captionChanged(hw: HostWindow) {
        val current = paths[hw.wid]
        val next = pathFromCaption(hw, current) ?: return
        if (next != current && subscribers[hw.wid]?.isNotEmpty() == true) navigate(hw.wid, next.toString())
        else paths[hw.wid] = next
    }

    /**
     * Dolphin titles are "<folder> — Dolphin", or the full path if "show full path in title bar"
     * is enabled. With only a name, look for it next to the folder we already show.
     */
    private fun pathFromCaption(hw: HostWindow, current: Path?): Path? {
        val title = hw.title.substringBeforeLast(" — ").trim()
        if (title.isEmpty()) return null
        if (title.startsWith("/")) return Path.of(title).takeIf { Files.isDirectory(it) }
        if (title.startsWith("~")) return home.resolve(title.removePrefix("~").removePrefix("/")).takeIf { Files.isDirectory(it) }
        if (title == "Home" || title == home.fileName.toString() && current == null) return home
        val base = current ?: home
        if (base.fileName?.toString() == title) return base
        val candidates = listOfNotNull(base.resolve(title), base.parent, base.parent?.resolve(title), home.resolve(title))
        return candidates.firstOrNull { it.fileName?.toString() == title && Files.isDirectory(it) }
    }

    fun open(path: String) {
        if (hub.config.viewOnly) return
        runCatching { ProcessBuilder("xdg-open", path).redirectErrorStream(true).start() }
            .onFailure { log.warn("xdg-open failed: ${it.message}") }
    }

    private fun sendListing(wid: Int, dir: Path, targets: List<ClientConnection>) {
        if (targets.isEmpty()) return
        val entries = try {
            Files.newDirectoryStream(dir).use { stream ->
                stream.mapNotNull { p -> entryFor(p) }
            }
        } catch (e: Exception) {
            log.warn("cannot list $dir: ${e.message}")
            emptyList()
        }.sortedWith(compareBy<FileEntry>({ !it.isDir }, { it.name.lowercase() }))
        val msg = Message.FilesListing(wid, dir.toString(), entries)
        targets.forEach { it.send(msg) }
    }

    private fun entryFor(p: Path): FileEntry? {
        val name = p.fileName?.toString() ?: return null
        if (name.startsWith(".")) return null
        val attrs = runCatching { Files.readAttributes(p, BasicFileAttributes::class.java) }.getOrNull() ?: return null
        val isDir = attrs.isDirectory
        val mime = if (isDir) "inode/directory" else MimeDb.forName(name)
        val icon = if (isDir) {
            UserDirs.icons[p.toString()] ?: "folder"
        } else {
            MimeDb.iconCandidates(mime).firstOrNull { IconTheme.exists(it) } ?: "unknown"
        }
        val thumbnailable = !isDir && (mime.startsWith("image/") || mime.startsWith("video/") || mime == "application/pdf")
        return FileEntry(name, isDir, if (isDir) 0 else attrs.size(), attrs.lastModifiedTime().toMillis(), icon, mime, thumbnailable)
    }

    // ------------------------------------------------------------ icons & thumbnails

    fun icon(c: ClientConnection, name: String, size: Int) {
        workers.execute {
            val path = IconTheme.find(name, size)
            val data = path?.let { runCatching { Files.readAllBytes(it) }.getOrNull() } ?: ByteArray(0)
            val mime = if (path?.toString()?.endsWith(".svg") == true) "image/svg+xml" else "image/png"
            c.send(Message.Icon(name, size, mime, data))
        }
    }

    fun thumbnail(c: ClientConnection, path: String, size: Int) {
        workers.execute {
            val data = runCatching { thumbnailBytes(Path.of(path), size) }.getOrNull() ?: ByteArray(0)
            c.send(Message.Thumbnail(path, size, data))
        }
    }

    private fun thumbnailBytes(file: Path, size: Int): ByteArray? {
        if (!Files.isRegularFile(file)) return null
        // 1. The freedesktop thumbnail cache that Dolphin/KIO already filled.
        val md5 = MessageDigest.getInstance("MD5").digest(fileUri(file).toByteArray())
            .joinToString("") { "%02x".format(it) }
        val cacheRoot = Path.of(System.getenv("XDG_CACHE_HOME") ?: "${home}/.cache", "thumbnails")
        val dirs = when {
            size <= 128 -> listOf("normal", "large", "x-large")
            size <= 256 -> listOf("large", "x-large", "normal")
            size <= 512 -> listOf("x-large", "xx-large", "large")
            else -> listOf("xx-large", "x-large", "large")
        }
        val mtime = Files.getLastModifiedTime(file).toMillis()
        for (d in dirs) {
            val t = cacheRoot.resolve("$d/$md5.png")
            if (Files.isRegularFile(t) && Files.getLastModifiedTime(t).toMillis() >= mtime) return Files.readAllBytes(t)
        }
        val mime = MimeDb.forName(file.fileName.toString())
        // 2. Images we can scale ourselves.
        if (mime.startsWith("image/")) {
            ImageIO.read(file.toFile())?.let { return png(scale(it, size)) }
        }
        // 3. Videos: grab a frame with ffmpeg.
        if (mime.startsWith("video/")) {
            val p = ProcessBuilder(
                "ffmpeg", "-v", "error", "-ss", "3", "-i", file.toString(), "-frames:v", "1",
                "-vf", "scale=$size:$size:force_original_aspect_ratio=decrease", "-f", "image2pipe", "-c:v", "png", "-",
            ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            val out = p.inputStream.readBytes()
            if (p.waitFor(5, TimeUnit.SECONDS) && out.isNotEmpty()) return out
            p.destroyForcibly()
        }
        return null
    }

    private fun scale(img: BufferedImage, size: Int): BufferedImage {
        val ratio = minOf(size.toDouble() / img.width, size.toDouble() / img.height, 1.0)
        val w = (img.width * ratio).toInt().coerceAtLeast(1)
        val h = (img.height * ratio).toInt().coerceAtLeast(1)
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(img, 0, 0, w, h, null)
        g.dispose()
        return out
    }

    private fun png(img: BufferedImage): ByteArray = ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()

    // ------------------------------------------------------------ folder watching

    private fun watch(wid: Int, dir: Path) {
        watchKeys.remove(wid)?.cancel()
        runCatching {
            watchKeys[wid] = dir.register(
                watcher, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_DELETE,
                StandardWatchEventKinds.ENTRY_MODIFY,
            )
        }
    }

    private fun watchLoop() {
        while (true) {
            val key = try {
                watcher.take()
            } catch (_: InterruptedException) {
                return
            }
            key.pollEvents()
            key.reset()
            for ((wid, k) in watchKeys) {
                if (k != key || !pendingRefresh.add(wid)) continue
                // Coalesce bursts (e.g. a download writing a file) into one listing.
                workers.execute {
                    Thread.sleep(300)
                    pendingRefresh.remove(wid)
                    val p = paths[wid] ?: return@execute
                    sendListing(wid, p, subscribers[wid]?.toList() ?: emptyList())
                }
            }
        }
    }

    companion object {
        private const val ALLOWED = "-_.~!$&'()*+,;=:@/"

        /** `file://` URI with GLib-style escaping, as used for thumbnail cache names. */
        fun fileUri(p: Path): String {
            val sb = StringBuilder("file://")
            for (b in p.toAbsolutePath().toString().toByteArray(Charsets.UTF_8)) {
                val c = (b.toInt() and 0xff)
                if (c < 0x80 && (c.toChar().isLetterOrDigit() || c.toChar() in ALLOWED)) sb.append(c.toChar())
                else sb.append('%').append("%02X".format(c))
            }
            return sb.toString()
        }
    }
}
