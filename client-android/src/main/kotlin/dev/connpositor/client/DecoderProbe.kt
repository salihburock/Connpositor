package dev.connpositor.client

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import dev.connpositor.protocol.VideoCodec

/**
 * Feasibility test: how many decoders of each codec can run at the same time (with the low-latency
 * settings each takes).
 * Reports what the codec advertises and what actually opens.
 */
object DecoderProbe {
    data class Result(
        val codec: VideoCodec,
        val decoder: String?,
        val hardware: Boolean,
        val lowLatencyFeature: Boolean,
        val advertisedInstances: Int,
        val maxSize: String,
        val opened1080p: Int,
        val error: String?,
    ) {
        fun summary(): String =
            if (decoder == null) "${codec.name}: no decoder"
            else "${codec.name}: $decoder (${if (hardware) "hw" else "sw"}, lowLatency=$lowLatencyFeature, " +
                "max $maxSize), advertised=$advertisedInstances, opened 1080p×$opened1080p" +
                (error?.let { " — stopped: $it" } ?: "")
    }

    fun run(limit: Int = 12): List<Result> {
        DecoderQuirks.reset() // learnt again below, for this firmware
        return VideoCodec.entries.map { probe(it, limit) }
    }

    /**
     * Concurrent decoders we can count on: the smallest opened count among the codecs offered to
     * the host (a software-only AV1 decoder must not lower the limit for hardware HEVC).
     */
    fun usableInstances(results: List<Result>): Int {
        val offered = VideoDecoder.supported()
        return results.filter { it.decoder != null && it.codec in offered }
            .minOfOrNull { it.opened1080p }?.coerceAtLeast(1) ?: 1
    }

    private fun probe(codec: VideoCodec, limit: Int): Result {
        val mime = codec.mime()
        val name = VideoDecoder.pickDecoder(mime)
            ?: return Result(codec, null, false, false, 0, "-", 0, null)
        val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.first { it.name == name }
        val caps = info.getCapabilitiesForType(mime)
        val lowLatency = Build.VERSION.SDK_INT >= 30 &&
            caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
        val video = caps.videoCapabilities
        val maxSize = video?.let { "${it.supportedWidths.upper}x${it.supportedHeights.upper}" } ?: "?"

        val opened = ArrayList<Pair<MediaCodec, Surface>>()
        val textures = ArrayList<SurfaceTexture>()
        var error: String? = null
        try {
            while (opened.size < limit) {
                val tex = SurfaceTexture(opened.size + 1).also { textures += it }
                tex.setDefaultBufferSize(1920, 1080)
                val surface = Surface(tex)
                // As windows start them: with the low-latency settings this decoder takes. The first
                // one alone finds out which those are (DecoderQuirks), so a decoder that refuses them
                // is not counted as unusable.
                var c: MediaCodec? = null
                while (c == null) {
                    val tuning = DecoderQuirks.minTuning(name)
                    var created: MediaCodec? = null
                    try {
                        created = MediaCodec.createByCodecName(name)
                        val fmt = MediaFormat.createVideoFormat(mime, 1920, 1080)
                        VideoDecoder.applyLowLatency(fmt, name, tuning)
                        created.configure(fmt, surface, null, 0)
                        created.start()
                        c = created
                    } catch (e: Exception) {
                        runCatching { created?.release() }
                        if (opened.isEmpty() && tuning < VideoDecoder.TUNING_NONE) {
                            DecoderQuirks.refused(name, tuning)
                            continue
                        }
                        error = e.message ?: e::class.simpleName
                        break
                    }
                }
                if (c == null) {
                    surface.release()
                    break
                }
                opened += c to surface
            }
        } finally {
            for ((c, s) in opened) {
                runCatching { c.stop() }
                runCatching { c.release() }
                s.release()
            }
            textures.forEach { it.release() }
        }
        return Result(
            codec, name, VideoDecoder.isHardware(info), lowLatency, caps.maxSupportedInstances, maxSize,
            opened.size, error,
        )
    }
}
