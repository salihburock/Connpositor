package dev.connpositor.client

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TextStyle
import com.termux.view.TerminalRenderer
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The colours the host sends for a Konsole session (explicit 24-bit colours, see the host's
 * KonsoleSgr) are drawn as exactly those colours, bold or not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalColorsTest {
    @Test
    fun explicitColoursAreDrawnAsSent() {
        val out = object : TerminalOutput() {
            override fun write(data: ByteArray, offset: Int, count: Int) {}
            override fun titleChanged(oldTitle: String?, newTitle: String?) {}
            override fun onCopyTextToClipboard(text: String?) {}
            override fun onPasteTextFromClipboard() {}
            override fun onBell() {}
            override fun onColorsChanged() {}
        }
        val client = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TerminalSessionClient::class.java)) { _, _, _ -> null } as TerminalSessionClient
        val emu = TerminalEmulator(out, 80, 10, 10, 20, 100, client)
        // Bold default text in Breeze as configured on the laptop, then normal 24-bit text.
        val lines = listOf("\u001b[0;1;38;2;61;174;233m" to 0xFF3DAEE9.toInt(), "\u001b[0;38;2;177;185;249m" to 0xFFB1B9F9.toInt())
        for ((i, line) in lines.withIndex()) {
            val bytes = ("\u001b[${i + 1};1H" + line.first + "XXXXXXXXXX").toByteArray()
            emu.append(bytes, bytes.size)
            assertEquals(line.second, TextStyle.decodeForeColor(emu.screen.getStyleAt(i, 0)))
        }
        val r = TerminalRenderer(30, Typeface.MONOSPACE)
        val bmp = Bitmap.createBitmap(800, 200, Bitmap.Config.ARGB_8888)
        Canvas(bmp).apply { drawColor(Color.BLACK) }.let { r.render(emu, it, 0, -1, -1, -1, -1) }
        for ((i, line) in lines.withIndex()) {
            val counts = HashMap<Int, Int>()
            for (y in i * r.fontLineSpacing until (i + 1) * r.fontLineSpacing) for (x in 0 until 300) {
                val px = bmp.getPixel(x, y)
                if (px != Color.BLACK) counts.merge(px, 1, Int::plus)
            }
            assertEquals(Integer.toHexString(line.second), Integer.toHexString(counts.maxBy { it.value }.key))
        }
    }
}
