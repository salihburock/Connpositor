package dev.connpositor.client

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import dev.connpositor.protocol.VideoCodec
import java.nio.ByteBuffer
import java.util.ArrayDeque

fun VideoCodec.mime(): String = when (this) {
    VideoCodec.H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
    VideoCodec.HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC
    VideoCodec.AV1 -> "video/av01"
}

/**
 * The one thread that creates, starts, stops and releases every decoder, in the order asked.
 * MediaCodec.release() takes a while and frees the hardware (and the output Surface) only when it
 * returns; with releases running on each decoder's own thread, the decoder that replaced one (another
 * window after a desktop switch, or the same window at a new size on the same Surface) was often
 * started before its predecessor was gone and failed ("Surface already connected", NO_MEMORY).
 */
object CodecThread {
    private val thread = HandlerThread("codec-lifecycle").apply { start() }
    val handler = Handler(thread.looper)
}

/**
 * Low-latency MediaCodec decoder rendering straight to a Surface. Frames are fed from the
 * network thread; the codec runs in async mode on its own handler thread, and is created and
 * released on [CodecThread].
 *
 * [onError] is called at most once; the decoder is unusable afterwards and should be replaced.
 * [requestedTuning] is how much low-latency configuration to apply (see [TUNING_FULL]; less if the
 * decoder is known to refuse it, see [DecoderQuirks]); a decoder that failed is retried with less.
 */
class VideoDecoder(
    private val codec: VideoCodec,
    private val width: Int,
    private val height: Int,
    private val surface: Surface,
    private val requestedTuning: Int = TUNING_FULL,
    onError: (String) -> Unit,
) {
    private val thread = HandlerThread("decoder-${codec.name}").apply { start() }
    private val handler = Handler(thread.looper)
    private val pending = ArrayDeque<Pair<ByteArray, Long>>()
    private val freeInputs = ArrayDeque<Int>()
    @Volatile private var mc: MediaCodec? = null
    @Volatile private var released = false
    @Volatile private var failed = false
    private val reportError = onError

    /** The decoder could not even be started (e.g. the hardware is out of decoder memory). */
    @Volatile var startFailed = false
        private set

    /** The decoder does not take pictures of this size at all (not a memory problem). */
    @Volatile var sizeUnsupported = false
        private set

    /** MediaCodec's error code when starting failed (1100 = insufficient resources), else 0. */
    @Volatile var startErrorCode = 0
        private set

    /** How much low-latency configuration this decoder was started with. */
    @Volatile private var tuning = requestedTuning
    val tuningLevel: Int get() = tuning
    @Volatile private var counted = false

    private fun onError(message: String) {
        if (failed || released) return
        failed = true
        reportError(message)
    }

    /** Frames are only fed after the first keyframe (handler thread only). */
    private var gotKeyframe = false
    @Volatile var framesDecoded = 0L
        private set
    @Volatile var lastDecodeMs = 0f
        private set
    private val submitTimes = HashMap<Long, Long>()

    /**
     * Create and start the codec on [CodecThread] (after any decoder released before it is gone).
     * [onStarted] runs there once the codec is running; failures go to onError.
     */
    fun start(onStarted: () -> Unit) {
        CodecThread.handler.post {
            if (released) return@post
            if (startNow()) onStarted()
        }
    }

    private fun startNow(): Boolean {
        val mime = codec.mime()
        val name = pickDecoder(mime) ?: run {
            onError("no decoder for $mime")
            return false
        }
        tuning = maxOf(requestedTuning, DecoderQuirks.minTuning(name))
        val caps = runCatching { decoders(mime).first { it.name == name }.getCapabilitiesForType(mime).videoCapabilities }.getOrNull()
        if (caps != null && !caps.isSizeSupported(width, height)) {
            startFailed = true
            sizeUnsupported = true
            onError("decoder $name does not take ${width}x$height")
            return false
        }
        var c: MediaCodec? = null
        return try {
            c = MediaCodec.createByCodecName(name)
            val fmt = MediaFormat.createVideoFormat(mime, width, height)
            // Keyframes of large windows can exceed the default input buffer size.
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, (width * height).coerceAtLeast(1 shl 20))
            applyLowLatency(fmt, name, tuning)
            c.setCallback(callback, handler)
            c.configure(fmt, surface, null, 0)
            mc = c
            c.start()
            DecoderBudget.started(width.toLong() * height)
            LowLatencySlots.started(tuning)
            counted = true
            Log.i(HostConnection.TAG, "decoder $name ${width}x$height started, tuning $tuning")
            true
        } catch (e: Exception) {
            mc = null
            runCatching { c?.release() }
            startFailed = true
            startErrorCode = (e as? MediaCodec.CodecException)?.errorCode ?: 0
            // Refused while no other low-latency decoder runs: not for lack of resources but the
            // settings themselves (see DecoderQuirks).
            if (tuning < TUNING_NONE && startErrorCode != INSUFFICIENT_RESOURCE && LowLatencySlots.running == 0) {
                DecoderQuirks.refused(name, tuning)
            }
            val code = (e as? MediaCodec.CodecException)?.let { " (code ${it.errorCode}${if (it.isTransient) ", transient" else ""})" } ?: ""
            onError("$name ${width}x$height tuning $tuning: start failed: ${e.javaClass.simpleName} ${e.message}$code")
            false
        }
    }

    /** Queue one access unit (thread-safe). */
    fun submit(data: ByteArray, ptsUs: Long, keyframe: Boolean) {
        if (released || failed) return
        handler.post {
            if (released || failed) return@post
            // A fresh decoder fed predicted frames without their keyframe shows garbage (or errors)
            // until the next keyframe; the view requests one right after starting the decoder.
            if (!gotKeyframe) {
                if (!keyframe) return@post
                gotKeyframe = true
            }
            // Parameter sets travel in-band with keyframes; hand them over as codec config first.
            if (keyframe && codec != VideoCodec.AV1) {
                val config = NalUnits.parameterSets(data, codec)
                if (config != null) pending.add(config to -1L)
            }
            pending.add(data to ptsUs)
            // Do not let latency build up: if the decoder falls behind, drop to the newest keyframe.
            if (pending.size > 8) trimToLatestKeyframe()
            drain()
        }
    }

    private fun trimToLatestKeyframe() {
        val list = pending.toList()
        val idx = list.indexOfLast { it.second == -1L }
        if (idx > 0) {
            repeat(idx) { pending.removeFirst() }
        }
    }

    private fun drain() {
        val c = mc ?: return
        if (released || failed) return
        while (pending.isNotEmpty() && freeInputs.isNotEmpty()) {
            val (data, pts) = pending.removeFirst()
            val index = freeInputs.removeFirst()
            try {
                val buf: ByteBuffer = c.getInputBuffer(index) ?: continue
                buf.clear()
                if (data.size > buf.capacity()) {
                    Log.w(HostConnection.TAG, "frame ${data.size} > input buffer ${buf.capacity()}, dropped")
                    freeInputs.addFirst(index)
                    continue
                }
                buf.put(data)
                val flags = if (pts == -1L) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
                val presentation = if (pts == -1L) 0 else pts
                if (pts != -1L) submitTimes[presentation] = System.nanoTime()
                c.queueInputBuffer(index, 0, data.size, presentation, flags)
            } catch (e: Exception) {
                onError("queue failed: ${e.message}")
                return
            }
        }
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            freeInputs.add(index)
            drain()
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                submitTimes.remove(info.presentationTimeUs)?.let { lastDecodeMs = (System.nanoTime() - it) / 1e6f }
                if (submitTimes.size > 64) submitTimes.clear()
                codec.releaseOutputBuffer(index, info.size > 0)
                framesDecoded++
            } catch (_: Exception) {
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            onError("${width}x$height tuning $tuning: decoder error ${e.errorCode}${if (e.isTransient) " (transient)" else ""}: ${e.diagnosticInfo}")
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
    }

    /** Stop and free the codec on [CodecThread]; decoders started after this wait until it is gone. */
    fun release() {
        if (released) return
        released = true
        CodecThread.handler.post {
            val c = mc
            mc = null
            runCatching { c?.stop() }
            runCatching { c?.release() }
            if (counted) {
                DecoderBudget.released(width.toLong() * height)
                LowLatencySlots.released(tuning)
            }
            thread.quitSafely()
        }
    }

    companion object {
        /** Low-latency keys and the maximum operating rate. */
        const val TUNING_FULL = 0

        /** Low-latency keys only (a maximum operating rate can make Qualcomm refuse large sessions). */
        const val TUNING_NO_RATE = 1

        /** The decoder's defaults. */
        const val TUNING_NONE = 2

        /** MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE */
        const val INSUFFICIENT_RESOURCE = 1100

        private fun decoders(mime: String): List<MediaCodecInfo> =
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
                !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }

        /** Prefer hardware decoders; fall back to any decoder for the mime type. */
        fun pickDecoder(mime: String): String? {
            val infos = decoders(mime)
            val hw = infos.firstOrNull { isHardware(it) }
            return (hw ?: infos.firstOrNull())?.name
        }

        fun hasHardwareDecoder(mime: String): Boolean = decoders(mime).any { isHardware(it) }

        /**
         * The smallest picture the decoders for [codecs] take (Qualcomm's refuse e.g. a 2560x60
         * Plasma panel); the host pads smaller windows up to it.
         */
        fun minimumSize(codecs: List<VideoCodec>): Pair<Int, Int> {
            var w = 0
            var h = 0
            for (c in codecs) {
                val mime = c.mime()
                val name = pickDecoder(mime) ?: continue
                val caps = runCatching { decoders(mime).first { it.name == name }.getCapabilitiesForType(mime).videoCapabilities }.getOrNull() ?: continue
                w = maxOf(w, caps.supportedWidths.lower, caps.widthAlignment)
                h = maxOf(h, caps.supportedHeights.lower, caps.heightAlignment)
                // Some decoders have a larger minimum for very wide pictures; ask for a size that works.
                while (h < 1024 && !caps.isSizeSupported(caps.supportedWidths.clamp(2560), h.coerceAtLeast(2))) h += 16
            }
            return w to h
        }

        /** The largest pictures the decoders for some codecs take, and the size alignment they need. */
        data class SizeLimits(val maxWidth: Int, val maxHeight: Int, val maxPixels: Int, val align: Int)

        /** Common landscape picture sizes, to find the largest area a decoder takes. */
        private val AREA_PROBES = listOf(
            4096 to 2304, 3840 to 2160, 2560 to 1600, 2560 to 1440, 2048 to 1152,
            1920 to 1200, 1920 to 1080, 1600 to 900, 1280 to 720,
        )

        /**
         * What the decoders for [codecs] accept at most (the host scales larger windows down; e.g. many
         * budget tablets decode at most 1920x1088) and the alignment their sizes need (the host pads to
         * it). The most restrictive codec wins, since the host may use any of them.
         */
        fun sizeLimits(codecs: List<VideoCodec>): SizeLimits {
            var w = Int.MAX_VALUE
            var h = Int.MAX_VALUE
            var px = Long.MAX_VALUE
            var align = 2
            for (c in codecs) {
                val mime = c.mime()
                val name = pickDecoder(mime) ?: continue
                val caps = runCatching { decoders(mime).first { it.name == name }.getCapabilitiesForType(mime).videoCapabilities }.getOrNull() ?: continue
                w = minOf(w, caps.supportedWidths.upper)
                h = minOf(h, caps.supportedHeights.upper)
                val area = AREA_PROBES.filter { (pw, ph) -> runCatching { caps.isSizeSupported(pw, ph) }.getOrDefault(false) }
                    .maxOfOrNull { (pw, ph) -> pw.toLong() * ph } ?: (1280L * 720)
                px = minOf(px, area)
                align = maxOf(align, caps.widthAlignment, caps.heightAlignment)
            }
            return SizeLimits(
                if (w == Int.MAX_VALUE) 0 else w,
                if (h == Int.MAX_VALUE) 0 else h,
                if (px == Long.MAX_VALUE) 0 else px.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                align.coerceIn(2, 64),
            )
        }

        fun isHardware(info: MediaCodecInfo): Boolean =
            if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
            else !info.name.startsWith("OMX.google.") && !info.name.startsWith("c2.android.")

        /**
         * Codecs offered to the host: those with a hardware decoder (e.g. a phone may only have
         * software AV1, which costs battery and frames), plus H.264 in any case, which is also what
         * the host's software-encoder fallback produces.
         */
        fun supported(): List<VideoCodec> = VideoCodec.entries.filter { c ->
            if (c == VideoCodec.H264) pickDecoder(c.mime()) != null else hasHardwareDecoder(c.mime())
        }

        /**
         * Low-latency settings. KEY_PRIORITY is deliberately left at its default (not realtime):
         * Qualcomm's driver admits realtime sessions only while their summed load fits the video
         * hardware, so the second or third large window failed with "Codec refused to reconfigure"
         * as soon as its first frame arrived (seen on a Snapdragon 732G). Moonlight warns about the
         * same combination of realtime priority and maximum operating rate.
         */
        fun applyLowLatency(fmt: MediaFormat, decoderName: String, tuning: Int = TUNING_FULL) {
            if (tuning >= TUNING_NONE) return
            if (Build.VERSION.SDK_INT >= 30) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            val n = decoderName.lowercase()
            // Vendor keys as used by Moonlight; unknown keys are ignored by other decoders.
            when {
                n.contains("qcom") || n.contains("qti") -> {
                    fmt.setInteger("vendor.qti-ext-dec-picture-order.enable", 1)
                    fmt.setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
                    // Run the decoder clock at full speed (best effort, not admission-controlled).
                    if (tuning == TUNING_FULL) fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                }
                n.contains("mtk") || n.contains("mediatek") -> fmt.setInteger("vdec-lowlatency", 1)
                n.contains("exynos") || n.contains("sec.") -> fmt.setInteger("vendor.rtc-ext-dec-low-latency.enable", 1)
                n.contains("hisi") -> {
                    fmt.setInteger("vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req", 1)
                    fmt.setInteger("vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-rdy", -1)
                }
            }
        }
    }
}

/**
 * How many pixels the device's video decoders hold at once. Opening decoders succeeds long before
 * the hardware is full (a Snapdragon 732G opened 12 at 1080p, yet a fourth 1440p stream failed with
 * NO_MEMORY), so the budget is learned: when a decoder cannot start while others run, what was
 * running becomes the limit, and the workspace pauses the lowest windows to stay under it.
 */
object DecoderBudget {
    private val active = java.util.concurrent.atomic.AtomicLong()
    val maxPixels = kotlinx.coroutines.flow.MutableStateFlow(Long.MAX_VALUE)

    fun started(pixels: Long) {
        active.addAndGet(pixels)
    }

    fun released(pixels: Long) {
        active.addAndGet(-pixels)
    }

    /** A decoder of [pixels] could not start: lower the budget to what is running now. */
    fun startFailed(pixels: Long) {
        val running = active.get()
        if (running <= 0) return
        val limit = running.coerceAtLeast(pixels / 2)
        if (limit < maxPixels.value) {
            maxPixels.value = limit
            Log.i(HostConnection.TAG, "decoder budget now ${limit / 1000} kpixels")
        }
    }

    fun reset() {
        maxPixels.value = Long.MAX_VALUE
    }
}

/**
 * How many low-latency decoders the hardware admits at once. Qualcomm's refuses another low-latency
 * session with "insufficient resources" (1100) while two are running (a 1440p window and the panel
 * on a Snapdragon 732G), yet starts the same picture in normal mode at once. Learned from the first
 * refusal: windows beyond it start untuned right away instead of failing twice first.
 */
object LowLatencySlots {
    private val active = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var limit = Int.MAX_VALUE

    fun started(tuning: Int) {
        if (tuning < VideoDecoder.TUNING_NONE) active.incrementAndGet()
    }

    fun released(tuning: Int) {
        if (tuning < VideoDecoder.TUNING_NONE) active.decrementAndGet()
    }

    /** Low-latency decoders running now. */
    val running: Int get() = active.get()

    /** A low-latency decoder was refused for lack of resources while [active] others ran. */
    fun refused() {
        val running = active.get()
        if (running in 1 until limit) {
            limit = running
            Log.i(HostConnection.TAG, "low-latency decoders limited to $running at once")
        }
    }

    /** Tuning for a new decoder: low latency while a slot is free. */
    fun initialTuning(): Int = if (active.get() >= limit) VideoDecoder.TUNING_NONE else VideoDecoder.TUNING_FULL

    fun reset() {
        limit = Int.MAX_VALUE
    }
}

/**
 * Low-latency settings a decoder refuses outright, remembered per decoder and firmware. HiSilicon's
 * HEVC decoder (a Huawei tablet) fails to start (0x80001001) with any of them, even as the only
 * decoder, so every new window failed twice before it got a plain decoder and took about two
 * seconds to show. Learned from a start that fails while no other low-latency decoder runs (so not
 * for lack of resources); later decoders start with what works.
 */
object DecoderQuirks {
    private const val PREFS = "decoder-quirks"
    private var prefs: android.content.SharedPreferences? = null
    private val minTuning = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Firmware updates may fix a decoder: what was learned holds for this build of Android only. */
    private fun key(decoder: String) = "$decoder@${Build.FINGERPRINT}"

    fun init(context: android.content.Context) {
        val p = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        prefs = p
        val suffix = "@${Build.FINGERPRINT}"
        for ((k, v) in p.all) if (k.endsWith(suffix) && v is Int) minTuning[k.removeSuffix(suffix)] = v
    }

    fun minTuning(decoder: String): Int = minTuning[decoder] ?: VideoDecoder.TUNING_FULL

    /** [decoder] could not start with [tuning], on its own: start it with less from now on. */
    fun refused(decoder: String, tuning: Int) {
        val next = (tuning + 1).coerceAtMost(VideoDecoder.TUNING_NONE)
        if (next <= minTuning(decoder)) return
        minTuning[decoder] = next
        prefs?.edit()?.putInt(key(decoder), next)?.apply()
        Log.i(HostConnection.TAG, "decoder $decoder refuses tuning $tuning; starting it with tuning $next from now on")
    }

    /** Forget what was learned (a new decoder test). */
    fun reset() {
        minTuning.clear()
        prefs?.edit()?.clear()?.apply()
    }
}

/** Annex B helpers. */
object NalUnits {
    /** Extract VPS/SPS/PPS (HEVC) or SPS/PPS (H.264) NAL units, with start codes, or null. */
    fun parameterSets(data: ByteArray, codec: VideoCodec): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        forEachNal(data) { start, end, headerIndex ->
            val type = when (codec) {
                VideoCodec.H264 -> data[headerIndex].toInt() and 0x1f
                VideoCodec.HEVC -> (data[headerIndex].toInt() shr 1) and 0x3f
                VideoCodec.AV1 -> -1
            }
            val isConfig = when (codec) {
                VideoCodec.H264 -> type == 7 || type == 8
                VideoCodec.HEVC -> type in 32..34
                VideoCodec.AV1 -> false
            }
            if (isConfig) out.write(data, start, end - start)
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    /** Calls [block] with (startIncludingStartCode, endExclusive, nalHeaderIndex) for each NAL unit. */
    inline fun forEachNal(data: ByteArray, block: (Int, Int, Int) -> Unit) {
        var i = 0
        var nalStart = -1
        var header = -1
        while (i + 3 <= data.size) {
            val sc3 = data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1
            val sc4 = i + 4 <= data.size && data[i].toInt() == 0 && data[i + 1].toInt() == 0 &&
                data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1
            if (sc3 || sc4) {
                if (nalStart >= 0) block(nalStart, i, header)
                nalStart = i
                header = i + if (sc4) 4 else 3
                i = header
            } else {
                i++
            }
        }
        if (nalStart >= 0 && header < data.size) block(nalStart, data.size, header)
    }
}
