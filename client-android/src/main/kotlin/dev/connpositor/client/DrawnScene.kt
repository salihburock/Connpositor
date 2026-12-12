package dev.connpositor.client

import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.fonts.Font
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater

/**
 * Drawn windows: the drawing calls a Qt application made (recorded by the Connpositor Qt plugin,
 * format in native/qt-platform/drawn.h), replayed with Android's own drawing, which the GPU renders
 * at whatever size the window is shown. Text is drawn as the application's own glyphs from the
 * same font files, so it stays sharp at any zoom.
 */

/** A host font file a drawn window uses; [font] is set once the file is on the device. */
class DrawnFontRef(val path: String, val index: Int, val size: Long, val mtime: Long, val axes: List<Pair<Int, Float>>) {
    val key: String get() = "$path|$index|$size|$mtime|" + axes.joinToString(",") { "${it.first}=${it.second}" }
    @Volatile var font: Font? = null
    @Volatile var failed = false

    /** Font variation settings for Font.Builder, e.g. `'wght' 700`. */
    fun variationSettings(): String = axes.joinToString(", ") { (tag, v) ->
        val t = String(charArrayOf((tag ushr 24 and 0xff).toChar(), (tag ushr 16 and 0xff).toChar(), (tag ushr 8 and 0xff).toChar(), (tag and 0xff).toChar()))
        "'$t' $v"
    }
}

/** Finds (and starts loading) the font for a FONT op. */
fun interface DrawnFontSource {
    fun font(path: String, index: Int, size: Long, mtime: Long, axes: List<Pair<Int, Float>>): DrawnFontRef
}

/** One drawing record, ready to replay on a Canvas. */
sealed interface DrawRec {
    /** A painter begins: back to the frame's clip plus [systemClip] (device pixels), identity matrix. */
    class Begin(val systemClip: Path?) : DrawRec
    /** The painter's clip: intersect [paths] (device pixels) with the system clip; empty = no clip. */
    class Clip(val paths: List<Path>) : DrawRec
    class Mat(val matrix: Matrix) : DrawRec
    class PathRec(val path: Path, val paint: Paint, val device: Boolean) : DrawRec
    class RectRec(val rect: RectF, val paint: Paint) : DrawRec
    class Image(val bitmap: android.graphics.Bitmap, val src: android.graphics.Rect, val dst: RectF, val paint: Paint) : DrawRec
    class Text(val font: DrawnFontRef, val glyphs: IntArray, val positions: FloatArray, val paint: Paint) : DrawRec
    class Points(val points: FloatArray, val paint: Paint, val device: Boolean) : DrawRec
}

class DrawnFrame(
    val width: Int,
    val height: Int,
    val dpr: Float,
    val alpha: Boolean,
    val full: Boolean,
    val region: Region,
    val clip: Path,
    val ops: List<DrawRec>,
    val fonts: List<DrawnFontRef>,
) {
    /** The part of [region] no later frame has painted over. */
    val visible = Region(region)
}

/**
 * Turns frames into [DrawnFrame]s. Keeps what frames define for later ones (images, fonts), so one
 * decoder per window, used from one thread.
 */
class DrawnDecoder(private val fonts: DrawnFontSource) {
    private val images = HashMap<Long, android.graphics.Bitmap>()
    private val fontIds = HashMap<Int, DrawnFontRef>()

    // Painter state, as the ops set it.
    private var matrix = Matrix()
    private var pen = PenSpec()
    private var brush = BrushSpec()
    private var originX = 0f
    private var originY = 0f
    private var opacity = 1f
    private var composition = 0
    private var hints = 0
    private var fillPaint: Paint? = null
    private var strokePaint: Paint? = null

    private class PenSpec(
        val style: Int = 1, val width: Float = 1f, val cosmetic: Boolean = false, val cap: Int = 1, val join: Int = 1,
        val miter: Float = 2f, val brush: BrushSpec = BrushSpec(), val dashes: FloatArray = FloatArray(0), val dashOffset: Float = 0f,
    )

    private class BrushSpec(
        val style: Int = 0,
        val argb: Int = 0xff000000.toInt(),
        val transform: Matrix? = null,
        val spread: Int = 0,
        val geometry: FloatArray = FloatArray(0),
        val stops: FloatArray = FloatArray(0),
        val colors: IntArray = IntArray(0),
        val texture: android.graphics.Bitmap? = null,
    )

    /** Forget images and fonts (the host started over: a new subscription). */
    fun reset() {
        images.clear()
        fontIds.clear()
    }

    @Throws(IOException::class)
    fun decode(data: ByteArray): DrawnFrame {
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        try {
            return decode(b)
        } catch (e: RuntimeException) {
            throw IOException("bad frame at byte ${b.position()}: $e", e)
        }
    }

    private fun decode(b: ByteBuffer): DrawnFrame {
        val version = b.u8()
        if (version != 1) throw IOException("frame version $version")
        val width = b.int
        val height = b.int
        val dpr = b.float
        val flags = b.u8()
        val region = Region()
        val clip = Path()
        repeat(b.count(16)) {
            val x = b.int; val y = b.int; val w = b.int; val h = b.int
            region.op(x, y, x + w, y + h, Region.Op.UNION)
            clip.addRect(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat(), Path.Direction.CW)
        }
        val ops = ArrayList<DrawRec>()
        val usedFonts = LinkedHashSet<DrawnFontRef>()
        while (true) {
            when (val op = b.u8()) {
                OP_END -> break
                OP_PAINTER_BEGIN -> {
                    val n = b.count(16)
                    var path: Path? = null
                    if (n > 0) {
                        path = Path()
                        repeat(n) {
                            val x = b.int.toFloat(); val y = b.int.toFloat(); val w = b.int.toFloat(); val h = b.int.toFloat()
                            path.addRect(x, y, x + w, y + h, Path.Direction.CW)
                        }
                    }
                    matrix = Matrix()
                    pen = PenSpec(); brush = BrushSpec(); originX = 0f; originY = 0f
                    opacity = 1f; composition = 0; hints = 0
                    fillPaint = null; strokePaint = null
                    ops += DrawRec.Begin(path)
                }
                OP_MATRIX -> {
                    matrix = b.matrix()
                    ops += DrawRec.Mat(matrix)
                }
                OP_CLIP -> {
                    val enabled = b.u8() != 0
                    val paths = ArrayList<Path>()
                    repeat(b.count(38)) {
                        val kind = b.u8()
                        val clipOp = b.u8()
                        val m = b.matrix()
                        val p = when (kind) {
                            0 -> Path().apply {
                                val x = b.float; val y = b.float; val w = b.float; val h = b.float
                                addRect(x, y, x + w, y + h, Path.Direction.CW)
                            }
                            1 -> b.path()
                            else -> Path().apply {
                                repeat(b.count(16)) {
                                    val x = b.int.toFloat(); val y = b.int.toFloat(); val w = b.int.toFloat(); val h = b.int.toFloat()
                                    addRect(x, y, x + w, y + h, Path.Direction.CW)
                                }
                            }
                        }
                        if (clipOp == 0) paths.clear() // NoClip
                        else paths += p.also { it.transform(m) }
                    }
                    ops += DrawRec.Clip(if (enabled) paths else emptyList())
                }
                OP_PEN -> {
                    val style = b.u8(); val w = b.float; val cosmetic = b.u8() != 0; val cap = b.u8(); val join = b.u8(); val miter = b.float
                    val pb = b.brush()
                    val dashes = FloatArray(b.count(4)) { b.float }
                    pen = PenSpec(style, w, cosmetic, cap, join, miter, pb, dashes, b.float)
                    strokePaint = null
                }
                OP_BRUSH -> { brush = b.brush(); fillPaint = null }
                OP_BRUSH_ORIGIN -> { originX = b.float; originY = b.float; fillPaint = null; strokePaint = null }
                OP_OPACITY -> { opacity = b.float; fillPaint = null; strokePaint = null }
                OP_COMPOSITION -> { composition = b.u8(); fillPaint = null; strokePaint = null }
                OP_HINTS -> { hints = b.u8(); fillPaint = null; strokePaint = null }
                OP_FILL_PATH -> fill(ops, b.path())
                OP_STROKE_PATH -> stroke(ops, b.path())
                OP_DRAW_PATH -> {
                    val p = b.path()
                    fill(ops, p)
                    stroke(ops, p)
                }
                OP_FILL_RECT -> {
                    val x = b.float; val y = b.float; val w = b.float; val h = b.float
                    fillPaint()?.let { ops += DrawRec.RectRec(RectF(x, y, x + w, y + h), it) }
                }
                OP_IMAGE -> {
                    val key = b.long
                    val dst = b.rectF()
                    val src = b.rectF()
                    val bmp = images[key] ?: continue
                    val paint = Paint().apply {
                        isFilterBitmap = true
                        alpha = (opacity * 255).toInt().coerceIn(0, 255)
                        blendMode(composition)?.let { blendMode = it }
                    }
                    val s = android.graphics.Rect(src.left.toInt(), src.top.toInt(), kotlin.math.ceil(src.right).toInt(), kotlin.math.ceil(src.bottom).toInt())
                    ops += DrawRec.Image(bmp, s, dst, paint)
                }
                OP_TILED -> {
                    val key = b.long
                    val dst = b.rectF()
                    val ox = b.float; val oy = b.float; val tw = b.float; val th = b.float
                    val bmp = images[key] ?: continue
                    val shader = BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
                    shader.setLocalMatrix(Matrix().apply {
                        setScale(tw / bmp.width.coerceAtLeast(1), th / bmp.height.coerceAtLeast(1))
                        postTranslate(dst.left - ox, dst.top - oy)
                    })
                    val paint = Paint().apply {
                        this.shader = shader
                        isFilterBitmap = true
                        alpha = (opacity * 255).toInt().coerceIn(0, 255)
                        blendMode(composition)?.let { blendMode = it }
                    }
                    ops += DrawRec.RectRec(dst, paint)
                }
                OP_TEXT -> {
                    val font = fontIds[b.int]
                    val size = b.float
                    val synth = b.u8()
                    val stretch = b.float
                    val n = b.count(12)
                    val glyphs = IntArray(n) { b.int }
                    val positions = FloatArray(2 * n) { b.float }
                    if (font == null || pen.style == 0) continue
                    usedFonts += font
                    val paint = Paint(strokeBase() ?: continue).apply {
                        style = Paint.Style.FILL
                        pathEffect = null
                        textSize = size
                        isFakeBoldText = synth and 2 != 0
                        textSkewX = if (synth and 1 != 0) -0.25f else 0f
                        textScaleX = if (stretch > 0) stretch else 1f
                        isAntiAlias = true
                        isSubpixelText = true
                        isLinearText = true
                    }
                    ops += DrawRec.Text(font, glyphs, positions, paint)
                }
                OP_FONT -> {
                    val id = b.int
                    val path = String(b.bytes(), Charsets.UTF_8)
                    val index = b.int
                    val size = b.long
                    val mtime = b.long
                    val axes = List(b.count(8)) { b.int to b.float }
                    fontIds[id] = fonts.font(path, index, size, mtime, axes)
                }
                OP_IMAGE_DEF -> {
                    val key = b.long
                    val w = b.int
                    val h = b.int
                    val packed = b.bytes()
                    images[key] = image(w, h, packed)
                }
                OP_IMAGE_FREE -> images.remove(b.long)
                OP_POINTS -> {
                    val pts = FloatArray(2 * b.count(8)) { b.float }
                    val paint = strokePaint() ?: continue
                    if (deviceStroke()) {
                        matrix.mapPoints(pts)
                        for (i in pts.indices) pts[i] += 0.5f
                        ops += DrawRec.Points(pts, Paint(paint).apply { strokeWidth = devicePenWidth() }, true)
                    } else {
                        ops += DrawRec.Points(pts, paint, false)
                    }
                }
                else -> throw IOException("unknown op $op")
            }
        }
        return DrawnFrame(width, height, dpr, flags and 1 != 0, flags and 2 != 0, region, clip, ops, usedFonts.toList())
    }

    // ------------------------------------------------------------ paints

    private fun fill(ops: MutableList<DrawRec>, path: Path) {
        val paint = fillPaint() ?: return
        ops += DrawRec.PathRec(path, paint, false)
    }

    private fun stroke(ops: MutableList<DrawRec>, path: Path) {
        val paint = strokePaint() ?: return
        if (deviceStroke()) {
            // Thin aliased (or cosmetic) lines: drawn in device pixels, on Qt's pixel grid.
            val p = Path(path)
            p.transform(matrix)
            if (hints and HINT_ANTIALIAS == 0) p.offset(0.5f, 0.5f)
            val w = devicePenWidth()
            val dp = Paint(paint).apply {
                strokeWidth = w
                if (pen.dashes.isNotEmpty()) pathEffect = dashEffect(w)
            }
            ops += DrawRec.PathRec(p, dp, true)
        } else {
            ops += DrawRec.PathRec(path, paint, false)
        }
    }

    /** Cosmetic pens keep their width in device pixels whatever the matrix; thin aliased lines follow Qt's pixel grid. */
    private fun deviceStroke(): Boolean {
        if (pen.cosmetic || pen.width == 0f) return true
        return hints and HINT_ANTIALIAS == 0 && pen.width * matrixScale() <= 1.5f
    }

    private fun devicePenWidth(): Float =
        if (pen.cosmetic || pen.width == 0f) pen.width.coerceAtLeast(1f) else (pen.width * matrixScale()).coerceAtLeast(1f)

    private fun matrixScale(): Float {
        val v = FloatArray(9).also { matrix.getValues(it) }
        return kotlin.math.sqrt(kotlin.math.abs(v[Matrix.MSCALE_X] * v[Matrix.MSCALE_Y] - v[Matrix.MSKEW_X] * v[Matrix.MSKEW_Y]))
    }

    private fun dashEffect(width: Float): DashPathEffect? {
        val d = pen.dashes
        if (d.size < 2) return null
        val w = width.coerceAtLeast(1f)
        val intervals = FloatArray(if (d.size % 2 == 0) d.size else d.size * 2) { d[it % d.size] * w }
        return DashPathEffect(intervals, pen.dashOffset * w)
    }

    private fun basePaint(spec: BrushSpec, bounds: Boolean): Paint? {
        if (spec.style == 0) return null
        return Paint().apply {
            isAntiAlias = hints and HINT_ANTIALIAS != 0
            isFilterBitmap = true
            blendMode(composition)?.let { blendMode = it }
            applyBrush(this, spec)
        }
    }

    private fun fillPaint(): Paint? {
        fillPaint?.let { return it }
        val p = basePaint(brush, true)?.apply { style = Paint.Style.FILL } ?: return null
        fillPaint = p
        return p
    }

    private fun strokeBase(): Paint? = basePaint(pen.brush, false)

    private fun strokePaint(): Paint? {
        strokePaint?.let { return it }
        if (pen.style == 0) return null
        val p = strokeBase()?.apply {
            style = Paint.Style.STROKE
            strokeWidth = pen.width
            strokeCap = when (pen.cap) { 1 -> Paint.Cap.SQUARE; 2 -> Paint.Cap.ROUND; else -> Paint.Cap.BUTT }
            strokeJoin = when (pen.join) { 1 -> Paint.Join.BEVEL; 2 -> Paint.Join.ROUND; else -> Paint.Join.MITER }
            strokeMiter = pen.miter
            if (pen.dashes.isNotEmpty()) pathEffect = dashEffect(pen.width)
        } ?: return null
        strokePaint = p
        return p
    }

    private fun applyBrush(paint: Paint, spec: BrushSpec) {
        val alpha = opacity.coerceIn(0f, 1f)
        val local = Matrix(spec.transform ?: Matrix()).apply { postTranslate(originX, originY) }
        when (spec.style) {
            STYLE_LINEAR -> if (spec.geometry.size >= 4 && spec.colors.isNotEmpty()) {
                val g = spec.geometry
                paint.shader = LinearGradient(g[0], g[1], g[2], g[3], spec.colors.withSingleStop(), spec.stops.withSingleStop(), tile(spec.spread))
                    .also { it.setLocalMatrix(local) }
                paint.alpha = (alpha * 255).toInt()
            }
            STYLE_RADIAL -> if (spec.geometry.size >= 6 && spec.colors.isNotEmpty()) {
                val g = spec.geometry
                val r = g[2].coerceAtLeast(0.01f)
                paint.shader = (
                    if (Build.VERSION.SDK_INT >= 31) RadialGradient(g[3], g[4], g[5], g[0], g[1], r, spec.colors.withSingleStop().toLongColors(), spec.stops.withSingleStop(), tile(spec.spread))
                    else RadialGradient(g[0], g[1], r, spec.colors.withSingleStop(), spec.stops.withSingleStop(), tile(spec.spread))
                    ).also { it.setLocalMatrix(local) }
                paint.alpha = (alpha * 255).toInt()
            }
            STYLE_CONICAL -> if (spec.geometry.size >= 3 && spec.colors.isNotEmpty()) {
                val g = spec.geometry
                // Qt: counter-clockwise from the angle; Android: clockwise from 3 o'clock.
                local.preScale(1f, -1f, g[0], g[1])
                local.preRotate(g[2], g[0], g[1])
                paint.shader = SweepGradient(g[0], g[1], spec.colors.withSingleStop(), spec.stops.withSingleStop()).also { it.setLocalMatrix(local) }
                paint.alpha = (alpha * 255).toInt()
            }
            STYLE_TEXTURE -> {
                val t = spec.texture
                if (t != null) {
                    paint.shader = BitmapShader(t, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).also { it.setLocalMatrix(local) }
                    paint.alpha = (alpha * 255).toInt()
                } else {
                    paint.color = spec.argb.withOpacity(alpha)
                }
            }
            else -> {
                // Solid, and the hatch patterns approximated by their density.
                val density = when (spec.style) {
                    2 -> 0.94f; 3 -> 0.88f; 4 -> 0.63f; 5 -> 0.5f; 6 -> 0.37f; 7 -> 0.12f; 8 -> 0.06f
                    in 9..14 -> 0.3f
                    else -> 1f
                }
                paint.color = spec.argb.withOpacity(alpha * density)
            }
        }
    }

    private fun ByteBuffer.brush(): BrushSpec {
        val style = u8()
        val argb = int
        val t = matrix()
        val transform = if (t.isIdentity) null else t
        return when (style) {
            STYLE_LINEAR, STYLE_RADIAL, STYLE_CONICAL -> {
                val spread = u8()
                val geometry = FloatArray(when (style) { STYLE_LINEAR -> 4; STYLE_RADIAL -> 6; else -> 3 }) { float }
                val n = count(8)
                val stops = FloatArray(n)
                val colors = IntArray(n)
                for (i in 0 until n) { stops[i] = float; colors[i] = int }
                BrushSpec(style, argb, transform, spread, geometry, stops, colors)
            }
            STYLE_TEXTURE -> BrushSpec(style, argb, transform, texture = images[long])
            else -> BrushSpec(style, argb, transform)
        }
    }

    // ------------------------------------------------------------ reading

    private fun ByteBuffer.u8(): Int = get().toInt() and 0xff

    /** A count of items of at least [minBytes] each: more than the rest of the frame holds is corrupt. */
    private fun ByteBuffer.count(minBytes: Int): Int {
        val n = int
        if (n < 0 || n.toLong() * minBytes > remaining()) throw IOException("bad count $n")
        return n
    }

    private fun ByteBuffer.bytes(): ByteArray = ByteArray(count(1)).also { get(it) }
    private fun ByteBuffer.rectF(): RectF { val x = float; val y = float; val w = float; val h = float; return RectF(x, y, x + w, y + h) }

    private fun ByteBuffer.matrix(): Matrix {
        val m11 = float; val m12 = float; val m13 = float
        val m21 = float; val m22 = float; val m23 = float
        val m31 = float; val m32 = float; val m33 = float
        return Matrix().apply { setValues(floatArrayOf(m11, m21, m31, m12, m22, m32, m13, m23, m33)) }
    }

    private fun ByteBuffer.path(): Path {
        val rule = u8()
        val n = count(9)
        val p = Path()
        p.fillType = if (rule == 0) Path.FillType.EVEN_ODD else Path.FillType.WINDING
        var startX = 0f
        var startY = 0f
        var lastX = 0f
        var lastY = 0f
        var segments = 0
        var i = 0
        fun closeIfReturned() {
            if (segments > 1 && lastX == startX && lastY == startY) p.close()
        }
        while (i < n) {
            val type = u8(); val x = float; val y = float
            when (type) {
                0 -> {
                    closeIfReturned()
                    p.moveTo(x, y); startX = x; startY = y; lastX = x; lastY = y; segments = 0
                }
                1 -> { p.lineTo(x, y); lastX = x; lastY = y; segments++ }
                2 -> {
                    // CurveTo is the first control point; two CurveToData follow (second control, end).
                    if (i + 2 >= n) throw IOException("truncated curve")
                    u8(); val x2 = float; val y2 = float
                    u8(); val x3 = float; val y3 = float
                    i += 2
                    p.cubicTo(x, y, x2, y2, x3, y3); lastX = x3; lastY = y3; segments++
                }
                else -> { p.lineTo(x, y); lastX = x; lastY = y; segments++ }
            }
            i++
        }
        closeIfReturned()
        return p
    }

    private fun image(w: Int, h: Int, packed: ByteArray): android.graphics.Bitmap {
        if (w <= 0 || h <= 0 || w.toLong() * h > 64L * 1024 * 1024) throw IOException("bad image ${w}x$h")
        // qCompress: big-endian uncompressed length, then a zlib stream.
        val raw = ByteArray(w * h * 4)
        val inflater = Inflater()
        try {
            inflater.setInput(packed, 4, packed.size - 4)
            var off = 0
            while (off < raw.size && !inflater.finished()) {
                val n = inflater.inflate(raw, off, raw.size - off)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                off += n
            }
        } finally {
            inflater.end()
        }
        if (NATIVE_BGRA) {
            for (i in raw.indices step 4) {
                val r = raw[i]
                raw[i] = raw[i + 2]
                raw[i + 2] = r
            }
        }
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(raw))
        return bmp
    }

    companion object {
        const val OP_END = 0
        const val OP_PAINTER_BEGIN = 1
        const val OP_MATRIX = 2
        const val OP_CLIP = 3
        const val OP_PEN = 4
        const val OP_BRUSH = 5
        const val OP_BRUSH_ORIGIN = 6
        const val OP_OPACITY = 7
        const val OP_COMPOSITION = 8
        const val OP_HINTS = 9
        const val OP_FILL_PATH = 10
        const val OP_STROKE_PATH = 11
        const val OP_DRAW_PATH = 12
        const val OP_FILL_RECT = 13
        const val OP_IMAGE = 14
        const val OP_TILED = 15
        const val OP_TEXT = 16
        const val OP_FONT = 17
        const val OP_IMAGE_DEF = 18
        const val OP_IMAGE_FREE = 19
        const val OP_POINTS = 20

        private const val HINT_ANTIALIAS = 1

        /**
         * ARGB_8888 bitmaps keep their pixels as RGBA in memory on Android devices, but as BGRA in
         * desktop Skia (Robolectric): frames carry RGBA, swapped here when needed.
         */
        private val NATIVE_BGRA: Boolean by lazy {
            val probe = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
            probe.setPixel(0, 0, 0xFFFF0000.toInt()) // opaque red
            val b = ByteBuffer.allocate(4)
            probe.copyPixelsToBuffer(b)
            probe.recycle()
            b.get(0).toInt() and 0xff == 0 && b.get(2).toInt() and 0xff == 0xff
        }
        private const val STYLE_LINEAR = 15
        private const val STYLE_RADIAL = 16
        private const val STYLE_CONICAL = 17
        private const val STYLE_TEXTURE = 24

        private fun tile(spread: Int) = when (spread) { 1 -> Shader.TileMode.MIRROR; 2 -> Shader.TileMode.REPEAT; else -> Shader.TileMode.CLAMP }

        private fun Int.withOpacity(opacity: Float): Int {
            val a = ((this ushr 24) * opacity).toInt().coerceIn(0, 255)
            return (a shl 24) or (this and 0xffffff)
        }

        /** Android gradients need two stops at least. */
        private fun IntArray.withSingleStop(): IntArray = if (size == 1) intArrayOf(this[0], this[0]) else this
        private fun FloatArray.withSingleStop(): FloatArray = if (size == 1) floatArrayOf(0f, 1f) else this
        private fun IntArray.toLongColors(): LongArray = LongArray(size) { android.graphics.Color.pack(this[it]) }

        /** QPainter::CompositionMode → BlendMode (null: source-over, Android's default). */
        fun blendMode(mode: Int): BlendMode? = when (mode) {
            0 -> null
            1 -> BlendMode.DST_OVER
            2 -> BlendMode.CLEAR
            3 -> BlendMode.SRC
            4 -> BlendMode.DST
            5 -> BlendMode.SRC_IN
            6 -> BlendMode.DST_IN
            7 -> BlendMode.SRC_OUT
            8 -> BlendMode.DST_OUT
            9 -> BlendMode.SRC_ATOP
            10 -> BlendMode.DST_ATOP
            11 -> BlendMode.XOR
            12 -> BlendMode.PLUS
            13 -> BlendMode.MULTIPLY
            14 -> BlendMode.SCREEN
            15 -> BlendMode.OVERLAY
            16 -> BlendMode.DARKEN
            17 -> BlendMode.LIGHTEN
            18 -> BlendMode.COLOR_DODGE
            19 -> BlendMode.COLOR_BURN
            20 -> BlendMode.HARD_LIGHT
            21 -> BlendMode.SOFT_LIGHT
            22 -> BlendMode.DIFFERENCE
            23 -> BlendMode.EXCLUSION
            else -> null
        }
    }
}

/**
 * The window as the frames so far paint it. Frames are kept while some of their region is still
 * visible (later frames paint over earlier ones), so the window can be drawn again at any size.
 */
class DrawnScene {
    private val frames = ArrayList<DrawnFrame>()
    var width = 0
        private set
    var height = 0
        private set
    val empty get() = frames.isEmpty()
    val frameCount get() = frames.size

    /** Adds a frame; returns false if the scene got too fragmented and wants a full repaint. */
    fun add(f: DrawnFrame): Boolean {
        if (f.full || f.width != width || f.height != height) frames.clear()
        width = f.width
        height = f.height
        val iterator = frames.iterator()
        while (iterator.hasNext()) {
            val old = iterator.next()
            old.visible.op(f.region, Region.Op.DIFFERENCE)
            if (old.visible.isEmpty) iterator.remove()
        }
        frames += f
        return frames.size <= MAX_FRAMES
    }

    fun clear() {
        frames.clear()
        width = 0
        height = 0
    }

    /** Fonts that are still loading (draw again when they arrive). */
    fun waitingForFonts(): Boolean = frames.any { f -> f.fonts.any { it.font == null && !it.failed } }

    /** Draws the window scaled to [w] x [h]. */
    @RequiresApi(31)
    fun draw(canvas: Canvas, w: Float, h: Float) {
        if (frames.isEmpty() || width <= 0 || height <= 0) return
        val outer = canvas.save()
        canvas.scale(w / width, h / height)
        // A layer of its own: frames clear their region to transparent first (translucent windows).
        canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        for (f in frames) render(canvas, f)
        canvas.restoreToCount(outer)
    }

    @RequiresApi(31)
    private fun render(canvas: Canvas, f: DrawnFrame) {
        val base = canvas.save()
        canvas.clipPath(f.clip)
        if (f.alpha) canvas.drawColor(0, PorterDuff.Mode.CLEAR)
        val frameLevel = canvas.saveCount
        var systemLevel = frameLevel
        var clipLevel = frameLevel
        var matrix: Matrix? = null
        canvas.save()
        for (op in f.ops) {
            when (op) {
                is DrawRec.Begin -> {
                    canvas.restoreToCount(frameLevel)
                    canvas.save()
                    op.systemClip?.let { canvas.clipPath(it) }
                    systemLevel = canvas.saveCount
                    clipLevel = systemLevel
                    matrix = null
                    canvas.save()
                }
                is DrawRec.Clip -> {
                    canvas.restoreToCount(systemLevel)
                    canvas.save()
                    for (p in op.paths) canvas.clipPath(p)
                    clipLevel = canvas.saveCount
                    canvas.save()
                    matrix?.let { canvas.concat(it) }
                }
                is DrawRec.Mat -> {
                    matrix = op.matrix
                    canvas.restoreToCount(clipLevel)
                    canvas.save()
                    canvas.concat(op.matrix)
                }
                is DrawRec.PathRec -> if (op.device) {
                    canvas.restoreToCount(clipLevel)
                    canvas.drawPath(op.path, op.paint)
                    canvas.save()
                    matrix?.let { canvas.concat(it) }
                } else {
                    canvas.drawPath(op.path, op.paint)
                }
                is DrawRec.RectRec -> canvas.drawRect(op.rect, op.paint)
                is DrawRec.Image -> canvas.drawBitmap(op.bitmap, op.src, op.dst, op.paint)
                is DrawRec.Text -> op.font.font?.let { font ->
                    canvas.drawGlyphs(op.glyphs, 0, op.positions, 0, op.glyphs.size, font, op.paint)
                }
                is DrawRec.Points -> if (op.device) {
                    canvas.restoreToCount(clipLevel)
                    canvas.drawPoints(op.points, op.paint)
                    canvas.save()
                    matrix?.let { canvas.concat(it) }
                } else {
                    canvas.drawPoints(op.points, op.paint)
                }
            }
        }
        canvas.restoreToCount(base)
    }

    companion object {
        /** More partial frames than this still visible: ask for a full repaint instead. */
        const val MAX_FRAMES = 400
    }
}
