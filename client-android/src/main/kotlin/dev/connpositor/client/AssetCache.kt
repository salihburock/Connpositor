package dev.connpositor.client

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.mutableStateMapOf
import com.caverock.androidsvg.SVG
import dev.connpositor.protocol.Message
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Icons, thumbnails and fonts fetched from the host on demand. Results land in Compose-observable
 * maps on the main thread; requests are de-duplicated.
 */
class AssetCache(private val conn: HostConnection) {
    private val main = Handler(Looper.getMainLooper())
    private val requested = ConcurrentHashMap.newKeySet<String>()
    private val fontWaiters = ConcurrentHashMap<String, MutableList<(Typeface?) -> Unit>>()
    private val fonts = ConcurrentHashMap<String, Typeface>()

    /** `name@px` → bitmap (null while loading or when missing). */
    val icons = mutableStateMapOf<String, Bitmap?>()

    /** `path@px` → bitmap. */
    val thumbnails = mutableStateMapOf<String, Bitmap?>()

    var cacheDir: File? = null

    fun icon(name: String, px: Int): Bitmap? {
        val key = "$name@$px"
        if (requested.add("icon:$key")) conn.send(Message.IconRequest(name, px))
        return icons[key]
    }

    fun thumbnail(path: String, px: Int): Bitmap? {
        val key = "$path@$px"
        if (requested.add("thumb:$key")) conn.send(Message.ThumbRequest(path, px))
        return thumbnails[key]
    }

    /** Asynchronously get the host's font for [family]; [callback] runs on the main thread. */
    fun font(family: String, callback: (Typeface?) -> Unit) {
        fonts[family]?.let { tf -> main.post { callback(tf) }; return }
        val file = fontFile(family)
        if (file != null && file.length() > 0) {
            val tf = runCatching { Typeface.createFromFile(file) }.getOrNull()
            if (tf != null) {
                fonts[family] = tf
                main.post { callback(tf) }
                return
            }
        }
        fontWaiters.getOrPut(family) { mutableListOf() }.add(callback)
        if (requested.add("font:$family")) conn.send(Message.FontRequest(family))
    }

    private fun fontFile(family: String): File? =
        cacheDir?.let { File(it, "fonts/" + family.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".ttf") }

    fun onIcon(m: Message.Icon) {
        val px = m.size
        val bmp = runCatching {
            when {
                m.data.isEmpty() -> null
                m.mime == "image/svg+xml" -> {
                    val svg = SVG.getFromString(String(m.data, Charsets.UTF_8))
                    // Some icons only have width/height; give them a viewBox so they scale.
                    if (svg.documentViewBox == null && svg.documentWidth > 0 && svg.documentHeight > 0) {
                        svg.setDocumentViewBox(0f, 0f, svg.documentWidth, svg.documentHeight)
                    }
                    svg.setDocumentWidth(px.toFloat())
                    svg.setDocumentHeight(px.toFloat())
                    Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888).also { svg.renderToCanvas(Canvas(it)) }
                }
                else -> BitmapFactory.decodeByteArray(m.data, 0, m.data.size)
            }
        }.onFailure { Log.w(HostConnection.TAG, "icon ${m.name}: $it") }.getOrNull()
        main.post { icons["${m.name}@$px"] = bmp }
    }

    fun onThumbnail(m: Message.Thumbnail) {
        val bmp = if (m.data.isEmpty()) null else runCatching { BitmapFactory.decodeByteArray(m.data, 0, m.data.size) }.getOrNull()
        main.post { thumbnails["${m.path}@${m.size}"] = bmp }
    }

    fun onFont(m: Message.Font) {
        var tf: Typeface? = null
        if (m.data.isNotEmpty()) {
            val file = fontFile(m.family)
            if (file != null) {
                file.parentFile?.mkdirs()
                file.writeBytes(m.data)
                tf = runCatching { Typeface.createFromFile(file) }.getOrNull()
            }
        }
        tf?.let { fonts[m.family] = it }
        val waiters = fontWaiters.remove(m.family) ?: return
        main.post { waiters.forEach { it(tf) } }
    }
}
