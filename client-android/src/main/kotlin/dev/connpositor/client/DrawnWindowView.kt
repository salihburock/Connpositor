package dev.connpositor.client

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.TextView
import androidx.annotation.RequiresApi
import dev.connpositor.protocol.Message
import java.io.IOException

/**
 * A host window drawn here from its application's own drawing calls (WindowKind.DRAWN): the same
 * interface as on the laptop, rendered by this device's GPU at this device's resolution.
 */
@RequiresApi(31)
@SuppressLint("ViewConstructor")
class DrawnWindowView(
    context: Context,
    conn: HostConnection,
    wid: Int,
    touchMode: () -> TouchMode,
) : RemoteWindowView(context, conn, wid, touchMode), WindowSink {
    private val main = Handler(Looper.getMainLooper())
    private val scene = DrawnScene()
    /** Used on the connection's reader thread only. */
    private val decoder = DrawnDecoder(conn.assets::drawnFont)

    /** After a frame could not be used: nothing until the host repaints the whole window. */
    @Volatile private var awaitingFull = false
    @Volatile var frames = 0
        private set
    @Volatile var bytes = 0L
        private set

    private val surface = object : View(context) {
        override fun onDraw(canvas: Canvas) {
            scene.draw(canvas, width.toFloat(), height.toFloat())
        }
    }

    private val status = TextView(context).apply {
        setTextColor(0xFF9AA0A6.toInt())
        textSize = 12f
        gravity = Gravity.CENTER
        text = "Waiting for the window…"
        setBackgroundColor(0xFF1B1E20.toInt())
    }

    private val fontLoaded: () -> Unit = { main.post { surface.invalidate() } }

    init {
        addView(surface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(status, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        conn.assets.addFontListener(fontLoaded)
        conn.addSink(wid, this)
    }

    fun detach() {
        conn.removeSink(wid, this)
        conn.assets.removeFontListener(fontLoaded)
    }

    fun stats(): String = "drawn: $frames frames, ${bytes / 1024} KiB, ${scene.frameCount} kept"

    override fun onDrawFrame(m: Message.DrawFrame) {
        if (awaitingFull && !m.full) return
        val frame = try {
            decoder.decode(m.data)
        } catch (e: IOException) {
            awaitingFull = true
            conn.send(Message.ClientLog("wid=$wid drawn frame unusable: ${e.message}"))
            conn.send(Message.RequestKeyframe(wid))
            return
        }
        awaitingFull = false
        frames++
        bytes += m.data.size
        main.post {
            if (!scene.add(frame)) conn.send(Message.RequestKeyframe(wid))
            status.visibility = GONE
            surface.invalidate()
        }
    }
}
