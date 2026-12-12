package dev.connpositor.client

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.fonts.Font
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs

/**
 * Drawn windows end to end on the device side: a frame the Qt plugin recorded from a real KWrite
 * window (test resources `drawn/`, with the pixels Qt drew for it) is decoded and drawn with
 * Android's Canvas, and compared pixel by pixel. Renderings land in build/outputs/drawn/.
 *
 * More captures (e.g. from `CONNPOSITOR_QPA_DUMP`) can be checked locally with
 * `-Dconnpositor.drawnFrames=dir` (pairs of `<name>.bin` and `<name>.png`).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class DrawnSceneTest {
    private val out = File("build/outputs/drawn").apply { mkdirs() }

    /** Fonts straight from this computer's files (the frames name the laptop's font paths). */
    private val fonts = DrawnFontSource { path, index, size, mtime, axes ->
        DrawnFontRef(path, index, size, mtime, axes).apply {
            font = runCatching { Font.Builder(File(path)).setTtcIndex(index).build() }.getOrNull()
            failed = font == null
        }
    }

    private class Result(val differing: Double, val meanDiff: Double, val fontsMissing: Boolean)

    private fun render(name: String, frame: ByteArray, reference: Bitmap, scale: Float = 1f): Result {
        val decoder = DrawnDecoder(fonts)
        val f = decoder.decode(frame)
        val scene = DrawnScene()
        assertTrue(scene.add(f))
        assertEquals(reference.width, scene.width)
        assertEquals(reference.height, scene.height)
        val w = (scene.width * scale).toInt()
        val h = (scene.height * scale).toInt()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bmp).also { it.drawColor(Color.BLACK) }.let { scene.draw(it, w.toFloat(), h.toFloat()) }
        File(out, "$name@${scale}x.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        if (scale != 1f) return Result(0.0, 0.0, f.fonts.any { it.font == null })

        // Both over black, channel by channel.
        val diff = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        var differing = 0
        var total = 0L
        for (y in 0 until h) for (x in 0 until w) {
            val a = overBlack(bmp.getPixel(x, y))
            val b = overBlack(reference.getPixel(x, y))
            val d = maxOf(abs(Color.red(a) - Color.red(b)), abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)))
            total += d
            if (d > 64) differing++
            diff.setPixel(x, y, if (d > 64) Color.RED else Color.argb(255, d, d, d))
        }
        File(out, "$name-diff.png").outputStream().use { diff.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return Result(differing.toDouble() / (w * h), total.toDouble() / (w * h), f.fonts.any { it.font == null })
    }

    private fun overBlack(c: Int): Int {
        val a = Color.alpha(c) / 255f
        return Color.rgb((Color.red(c) * a).toInt(), (Color.green(c) * a).toInt(), (Color.blue(c) * a).toInt())
    }

    private fun check(name: String, frame: ByteArray, png: ByteArray) {
        val reference = BitmapFactory.decodeByteArray(png, 0, png.size)
        val r = render(name, frame, reference)
        println("drawn $name: ${"%.2f".format(r.differing * 100)}% pixels differ, mean difference ${"%.2f".format(r.meanDiff)}")
        // The frame's fonts are this computer's files (Noto Sans, JetBrains Mono): elsewhere the
        // text cannot match, so only check that it draws.
        assumeTrue("fonts of the capture are not installed here", !r.fontsMissing)
        // Glyph edges are anti-aliased a little differently by Skia and by Qt; the layout must match.
        assertTrue("$name: ${r.differing * 100}% of the pixels differ", r.differing < 0.02)
        assertTrue("$name: mean difference ${r.meanDiff}", r.meanDiff < 4.0)
        render(name, frame, reference, scale = 2.5f)
    }

    @Test
    fun kwriteWindowLooksLikeOnTheLaptop() {
        val frame = javaClass.getResourceAsStream("/drawn/kwrite.bin")!!.readBytes()
        val png = javaClass.getResourceAsStream("/drawn/kwrite.png")!!.readBytes()
        check("kwrite", frame, png)
    }

    @Test
    fun moreCaptures() {
        val dir = System.getProperty("connpositor.drawnFrames")?.let(::File)
        assumeTrue(dir != null && dir.isDirectory)
        for (bin in dir!!.listFiles { f -> f.name.endsWith(".bin") }!!.sorted()) {
            val png = File(bin.path.removeSuffix(".bin") + ".png")
            if (png.exists()) check(bin.name.removeSuffix(".bin"), bin.readBytes(), png.readBytes())
        }
    }

    @Test
    fun corruptFramesAreRejected() {
        val frame = javaClass.getResourceAsStream("/drawn/kwrite.bin")!!.readBytes()
        val decoder = DrawnDecoder(fonts)
        for (cut in listOf(5, 30, frame.size / 2, frame.size - 1)) {
            val r = runCatching { decoder.decode(frame.copyOf(cut)) }
            assertTrue("a frame cut at $cut must fail cleanly", r.exceptionOrNull() is java.io.IOException)
        }
    }
}
