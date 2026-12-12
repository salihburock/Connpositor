package dev.connpositor.client

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import dev.connpositor.protocol.Message

enum class TouchMode {
    /** Touch acts like a mouse: tap = click, long-press = right click, drag = drag, two fingers = scroll. */
    POINTER,

    /** Touch is forwarded as multi-touch to the host's virtual touchscreen (KWin gestures, touch apps). */
    DIRECT,
}

/** A host window shown as a per-window video stream, with input sent back to the host. */
@SuppressLint("ViewConstructor")
class VideoWindowView(
    context: Context,
    conn: HostConnection,
    wid: Int,
    touchMode: () -> TouchMode,
) : RemoteWindowView(context, conn, wid, touchMode), WindowSink, TextureView.SurfaceTextureListener {
    private val main = Handler(Looper.getMainLooper())
    // TextureView (not SurfaceView) so overlapping windows respect the workspace's z-order.
    private val textureView = TextureView(context)
    private var surface: Surface? = null
    @Volatile private var decoder: VideoDecoder? = null
    private var started: Message.VideoStarted? = null
    @Volatile var stats = ""
        private set

    /** Shown until the first frame is on screen, and with the reason when the stream stops. */
    private val status = android.widget.TextView(context).apply {
        setTextColor(0xFF9AA0A6.toInt())
        textSize = 12f
        gravity = android.view.Gravity.CENTER
        text = "Waiting for video…"
    }

    init {
        // Opaque until the first frame arrives (an empty TextureView is transparent).
        setBackgroundColor(android.graphics.Color.BLACK)
        addView(textureView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(status, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        textureView.surfaceTextureListener = this
        conn.addSink(wid, this)
    }

    /** Consecutive decoder failures since the last frame that reached the screen. */
    private var failures = 0

    /** Each failure retries with less low-latency tuning (VideoDecoder.TUNING_*). */
    private var tuning = VideoDecoder.TUNING_FULL
    private var frameShown = false

    /** Failures reported to the host's log since the last frame (to log the recovery once). */
    private var reportedFailures = 0
    private val retry = Runnable { restartDecoder() }

    fun detach() {
        main.removeCallbacks(retry)
        conn.removeSink(wid, this)
        decoder?.release()
        decoder = null
    }

    // ------------------------------------------------------------ video

    override fun onVideoStarted(m: Message.VideoStarted) {
        main.post {
            val restart = started?.let { it.width != m.width || it.height != m.height || it.codec != m.codec } ?: true
            started = m
            textureView.surfaceTexture?.setDefaultBufferSize(m.width, m.height)
            applyCrop()
            if (restart || decoder == null) restartDecoder()
        }
    }

    /** Show only the window's part of a padded picture (it sits at the top-left). */
    private fun applyCrop() {
        val s = started ?: return
        val m = android.graphics.Matrix()
        if (s.contentWidth in 1 until s.width || s.contentHeight in 1 until s.height) {
            m.setScale(s.width.toFloat() / s.contentWidth.coerceAtLeast(1), s.height.toFloat() / s.contentHeight.coerceAtLeast(1), 0f, 0f)
        }
        textureView.setTransform(m)
    }

    override fun onVideoFrame(m: Message.VideoFrame) {
        val d = decoder
        if (d == null) return
        d.submit(m.data, m.ptsUs, m.keyframe)
    }

    override fun onVideoStopped(m: Message.VideoStopped) {
        main.post {
            main.removeCallbacks(retry)
            decoder?.release()
            decoder = null
            status.text = "Video stopped: ${m.reason}"
            status.visibility = VISIBLE
        }
    }

    private fun restartDecoder() {
        main.removeCallbacks(retry)
        decoder?.release()
        decoder = null
        val s = started ?: return
        val target = surface ?: return
        // A fresh start (not a retry) gets low latency while the hardware has a slot for it.
        if (failures == 0) tuning = LowLatencySlots.initialTuning()
        lateinit var d: VideoDecoder
        d = VideoDecoder(s.codec, s.width, s.height, target, tuning) { err ->
            android.util.Log.w(HostConnection.TAG, "wid=$wid $err")
            conn.send(Message.ClientLog("wid=$wid $err"))
            main.post { decoderFailed(d) }
        }
        decoder = d
        d.start { conn.send(Message.RequestKeyframe(wid)) }
    }

    /**
     * A decoder died (hardware refused the stream, out of decoder memory, …): replace it after a
     * short, growing delay instead of leaving the window black. The replacement asks the host for a
     * keyframe, which the host re-encodes from the last captured frame even if the window is static.
     */
    private fun decoderFailed(d: VideoDecoder) {
        if (decoder !== d) return
        d.release()
        decoder = null
        val refusedLowLatency = d.startFailed && d.startErrorCode == VideoDecoder.INSUFFICIENT_RESOURCE &&
            d.tuningLevel < VideoDecoder.TUNING_NONE
        if (refusedLowLatency) LowLatencySlots.refused()
        // Even a plain decoder could not start: out of decoder memory. Let the workspace pause lower
        // windows (this one may be among them). Refused *low-latency* sessions are not memory.
        if (d.startFailed && !d.sizeUnsupported && d.tuningLevel == VideoDecoder.TUNING_NONE) started?.let {
            val before = DecoderBudget.maxPixels.value
            DecoderBudget.startFailed(it.width.toLong() * it.height)
            val after = DecoderBudget.maxPixels.value
            if (after < before) conn.send(Message.ClientLog("decoder budget lowered to ${after / 1000} kpixels"))
        }
        failures++
        // Retry with less tuning; a refused low-latency session goes straight to a plain decoder.
        tuning = if (refusedLowLatency) VideoDecoder.TUNING_NONE else (d.tuningLevel + 1).coerceAtMost(VideoDecoder.TUNING_NONE)
        reportedFailures++
        if (!frameShown) {
            status.text = if (failures == 1) "Starting decoder…" else "Decoder unavailable, retrying…"
            status.visibility = VISIBLE
        }
        // Low-latency settings refused at start: the plain decoder can start at once.
        val delayMs = if (d.startFailed && d.tuningLevel < VideoDecoder.TUNING_NONE) 0L
        else (250L shl (failures - 1).coerceAtMost(4)).coerceAtMost(4000L)
        main.postDelayed(retry, delayMs)
    }

    fun decodeStats(): String {
        val d = decoder ?: return "no decoder"
        val s = started
        return "${s?.codec} ${s?.width}x${s?.height} decoded=${d.framesDecoded} decode=${"%.1f".format(d.lastDecodeMs)}ms"
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        started?.let { texture.setDefaultBufferSize(it.width, it.height) }
        surface = Surface(texture)
        restartDecoder()
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {}

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        main.removeCallbacks(retry)
        decoder?.release()
        decoder = null
        // Free the Surface only once its decoder is gone (the release runs on CodecThread).
        val s = surface
        surface = null
        CodecThread.handler.post {
            main.post {
                s?.release()
                texture.release()
            }
        }
        return false
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        frameShown = true
        if (reportedFailures > 0) {
            conn.send(Message.ClientLog("wid=$wid shows video after $reportedFailures decoder failure(s), tuning $tuning"))
            reportedFailures = 0
        }
        failures = 0
        if (status.visibility != GONE) status.visibility = GONE
    }
}
