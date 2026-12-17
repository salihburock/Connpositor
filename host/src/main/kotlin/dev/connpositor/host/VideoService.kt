package dev.connpositor.host

import dev.connpositor.protocol.Json
import dev.connpositor.protocol.obj
import dev.connpositor.protocol.str
import dev.connpositor.protocol.int
import dev.connpositor.protocol.bool
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.VideoCodec
import java.io.DataInputStream
import java.io.EOFException
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.thread

/** Per-window video streams: one `connpositor-wincast` process per subscribed window. */
class VideoService(private val hub: Hub) {
    private val log = Log("video")
    private val sessions = HashMap<Int, VideoSession>()
    /** The streams' share of their full bitrate, following the link to the devices. */
    private val link = LinkRate()

    /**
     * A video frame waited [delayMs] in a device's send queue ([LinkRate.DROPPED]: dropped there):
     * the streams' bitrates follow (see [LinkRate]).
     */
    fun frameDelay(delayMs: Long) {
        if (!link.frameDelay(delayMs)) return
        val f = link.factor
        log.info(if (delayMs >= LinkRate.CONGESTED_MS) "the link to the device is slow: video at ${(f * 100).toInt()} % of its bitrate"
        else "the link has recovered: video at ${(f * 100).toInt()} % of its bitrate")
        synchronized(this) { sessions.values.toList() }.forEach { it.applyRate(f) }
    }

    fun subscribe(hw: HostWindow, c: ClientConnection) {
        val session = synchronized(this) {
            sessions[hw.wid]?.takeIf { it.alive } ?: VideoSession(
                hub, hw, c.preferredCodec, c.decodes(VideoCodec.H264), c.hello,
            ).also {
                sessions[hw.wid] = it
                it.start()
            }
        }
        session.add(c)
    }

    fun unsubscribe(wid: Int, c: ClientConnection) {
        val session = synchronized(this) { sessions[wid] } ?: return
        if (session.remove(c)) stop(wid)
    }

    fun windowChanged(hw: HostWindow) {
        synchronized(this) { sessions[hw.wid] }?.updateCrop()
    }

    fun requestKeyframe(wid: Int) {
        synchronized(this) { sessions[wid] }?.command("key")
    }

    fun stop(wid: Int) {
        synchronized(this) { sessions.remove(wid) }?.stop()
    }

    fun stopAll() {
        val all = synchronized(this) { sessions.values.toList().also { sessions.clear() } }
        all.forEach { it.stop() }
    }

    private fun ended(session: VideoSession) {
        synchronized(this) { if (sessions[session.hw.wid] === session) sessions.remove(session.hw.wid) }
    }

    private inner class VideoSession(
        private val hub: Hub,
        val hw: HostWindow,
        /** Codec asked of NVENC; the stream may fall back to software H.264 ([codec]). */
        private val requested: VideoCodec,
        /** Whether the subscribing client can decode H.264 (needed for the software fallback). */
        private val allowFallback: Boolean,
        /**
         * The client's picture limits: smaller windows are padded by wincast, larger ones scaled
         * down, sizes padded to the decoder's alignment.
         */
        private val limits: Message.ClientHello,
    ) {
        private val subscribers = CopyOnWriteArraySet<ClientConnection>()
        private lateinit var process: Process
        @Volatile var alive = true
        @Volatile private var width = 0
        @Volatile private var height = 0

        /** Codec of the bitstream wincast is producing (from its `encoder` event). */
        @Volatile private var codec = requested

        /** Codec announced to subscribers with the last VideoStarted. */
        @Volatile private var announced: VideoCodec? = null

        /**
         * The window's part of the (possibly padded, possibly downscaled) picture, in picture pixels,
         * from wincast's `content` event.
         */
        @Volatile private var contentW = 0
        @Volatile private var contentH = 0
        @Volatile private var announcedContent = 0 to 0
        private var crop = IntArray(4) { -1 }

        fun start() {
            val m = hw.margins()
            crop = m
            val cfg = hub.config
            val l = limits
            val (sentW, sentH) = fitted(hw.client.w, hw.client.h)
            nominal = bitrateFor(sentW, sentH)
            rate = scaled(link.factor)
            val cmd = listOfNotNull(
                cfg.wincast, "--window", hw.key,
                "--codec", requested.name.lowercase(),
                "--bitrate", rate.toString(),
                "--fps", cfg.fps.toString(),
                "--crop", m.joinToString(","),
                if (allowFallback) null else "--no-fallback",
                if (l.minVideoWidth > 0 || l.minVideoHeight > 0) "--min-size=${l.minVideoWidth}x${l.minVideoHeight}" else null,
                if (l.maxVideoWidth > 0 && l.maxVideoHeight > 0) "--max-size=${l.maxVideoWidth}x${l.maxVideoHeight}" else null,
                if (l.maxVideoPixels > 0) "--max-pixels=${l.maxVideoPixels}" else null,
                if (l.videoAlign > 2) "--align=${l.videoAlign}" else null,
                // Panels and popups: keep only their visible part (no black transparent margin).
                if (hw.overlay) "--alpha" else null,
            )
            val scaled = if (sentW != hw.client.w || sentH != hw.client.h) " (sent as ${sentW}x$sentH)" else ""
            log.info("start wid=${hw.wid} '${hw.title}' ${requested.name} ${hw.client.w}x${hw.client.h}$scaled")
            process = ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.PIPE).start()
            thread(name = "wincast-${hw.wid}", isDaemon = true) { readLoop() }
            thread(name = "wincast-err-${hw.wid}", isDaemon = true) {
                process.errorStream.bufferedReader().forEachLine { log.debug("wincast ${hw.wid}: $it") }
            }
        }

        /** The size wincast sends a w x h window at, given the client's limits (as wincast computes it). */
        private fun fitted(w: Int, h: Int): Pair<Int, Int> {
            val l = limits
            var k = 1.0
            if (l.maxVideoWidth > 0 && w > l.maxVideoWidth) k = minOf(k, l.maxVideoWidth.toDouble() / w)
            if (l.maxVideoHeight > 0 && h > l.maxVideoHeight) k = minOf(k, l.maxVideoHeight.toDouble() / h)
            if (l.maxVideoPixels > 0 && w.toLong() * h > l.maxVideoPixels) {
                k = minOf(k, kotlin.math.sqrt(l.maxVideoPixels.toDouble() / (w.toLong() * h)))
            }
            return if (k >= 1.0) w to h else ((w * k).toInt() and 1.inv()) to ((h * k).toInt() and 1.inv())
        }

        private fun bitrateFor(w: Int, h: Int): Int {
            val megapixels = (w.toLong() * h).coerceAtLeast(1) / 1_000_000.0
            val perMp = when (requested) {
                VideoCodec.H264 -> 9000
                VideoCodec.HEVC -> 6500
                VideoCodec.AV1 -> 6000
            }
            return (megapixels * perMp).toInt().coerceIn(1500, hub.config.maxBitrateKbps)
        }

        /** The stream's full bitrate (kbps), and what it uses now. */
        private var nominal = 0
        @Volatile private var rate = 0

        private fun scaled(factor: Double) = (nominal * factor).toInt().coerceAtLeast(MIN_KBPS).coerceAtMost(nominal.coerceAtLeast(MIN_KBPS))

        /** The link changed: [factor] of the full bitrate (the encoder restarts, with a full frame). */
        fun applyRate(factor: Double) {
            val r = scaled(factor)
            if (r == rate) return
            rate = r
            command("bitrate $r")
        }

        fun add(c: ClientConnection) {
            subscribers += c
            if (width > 0) c.send(started())
            command("key")
        }

        /** Returns true when no subscriber is left. */
        fun remove(c: ClientConnection): Boolean {
            subscribers -= c
            return subscribers.isEmpty()
        }

        fun updateCrop() {
            val m = hw.margins()
            if (!m.contentEquals(crop)) {
                crop = m
                command("crop ${m.joinToString(" ")}")
            }
        }

        fun command(line: String) {
            if (!alive) return
            try {
                synchronized(this) {
                    process.outputStream.write("$line\n".toByteArray())
                    process.outputStream.flush()
                }
            } catch (e: Exception) {
                log.debug("command '$line' failed: ${e.message}")
            }
        }

        private fun readLoop() {
            val input = DataInputStream(process.inputStream.buffered(256 * 1024))
            try {
                while (true) {
                    val type = input.readUnsignedByte()
                    val len = input.readInt()
                    if (len < 0 || len > 64 * 1024 * 1024) throw IllegalStateException("bad record length $len")
                    when (type.toChar()) {
                        'J' -> {
                            val body = ByteArray(len).also { input.readFully(it) }
                            onEvent(String(body, Charsets.UTF_8))
                        }
                        'V' -> {
                            val pts = input.readLong()
                            val flags = input.readUnsignedByte()
                            val w = input.readUnsignedShort()
                            val h = input.readUnsignedShort()
                            val data = ByteArray(len - 13).also { input.readFully(it) }
                            val c = codec
                            val content = contentW to contentH
                            if (w != width || h != height || c != announced || content != announcedContent) {
                                width = w
                                height = h
                                announced = c
                                announcedContent = content
                                val padded = if (contentW in 1 until w || contentH in 1 until h) " (window ${contentW}x$contentH)" else ""
                                log.info("wid=${hw.wid} stream ${w}x$h ${c.name}$padded")
                                val started = started()
                                subscribers.forEach { it.send(started) }
                            }
                            val frame = Message.VideoFrame(hw.wid, pts, flags and 1 != 0, w, h, data)
                            subscribers.forEach { it.send(frame) }
                        }
                        else -> throw IllegalStateException("unknown record type $type")
                    }
                }
            } catch (_: EOFException) {
            } catch (e: Exception) {
                if (alive) log.warn("wid=${hw.wid} stream error: ${e.message}")
            }
            alive = false
            val reason = "capture ended"
            subscribers.forEach { it.send(Message.VideoStopped(hw.wid, reason)) }
            ended(this)
        }

        private fun started(): Message.VideoStarted {
            val cw = if (contentW in 1..width) contentW else width
            val ch = if (contentH in 1..height) contentH else height
            return Message.VideoStarted(hw.wid, codec, width, height, cw, ch)
        }

        private fun onEvent(json: String) {
            val e = runCatching { Json.parse(json).obj() }.getOrNull() ?: return
            when (e.str("event")) {
                "content" -> {
                    // width/height: window pixels; stream_*: the same part in the (downscaled) picture.
                    val winW = e.int("width")
                    val winH = e.int("height")
                    contentW = e.int("stream_width").takeIf { it > 0 } ?: winW
                    contentH = e.int("stream_height").takeIf { it > 0 } ?: winH
                    if (hw.overlay) {
                        val inset = Rect(e.int("x"), e.int("y"), winW, winH)
                        if (inset != hw.inset) {
                            hw.inset = inset
                            hub.insetChanged(hw)
                        }
                    }
                }
                "encoder" -> {
                    val c = VideoCodec.entries.firstOrNull { it.name.equals(e.str("codec"), ignoreCase = true) }
                    if (c != null) codec = c
                    if (e.bool("fallback")) {
                        log.warn("wid=${hw.wid}: NVENC unavailable (${e.str("reason")}); using software H.264")
                    } else {
                        log.debug("wid=${hw.wid} encoder ${e.str("name")}")
                    }
                }
                "failed", "error" -> log.warn("wid=${hw.wid}: ${e.str("error")}")
                "stats" -> log.debug("wid=${hw.wid} fps=${e["fps"]} kbps=${e["kbps"]} enc=${e["encode_ms"]}ms")
                "ready" -> log.debug("wid=${hw.wid} pipewire node ${e["node"]}")
            }
        }

        fun stop() {
            if (!alive) return
            command("quit")
            alive = false
            thread(isDaemon = true) {
                if (!process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly()
            }
            log.info("stop wid=${hw.wid}")
        }
    }

    private companion object {
        /** No stream goes below this, however slow the link. */
        const val MIN_KBPS = 1500
    }
}
