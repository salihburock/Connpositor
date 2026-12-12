package dev.connpositor.host

import dev.connpositor.protocol.WindowInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Matching KWin's windows to the windows the Qt plugin of the same process reports. */
class DrawnMatchTest {
    private fun qt(id: Int, title: String, w: Int, h: Int, type: String = "normal", visible: Boolean = true, gpu: Boolean = false) =
        QtWindow(id, title, w, h, 1.0, type, visible, gpu)

    private val dolphin = listOf(
        qt(1, "Home — Dolphin", 1200, 800),
        qt(2, "share — Dolphin", 900, 600),
        qt(3, "", 220, 340, type = "popup"),
        qt(4, "", 180, 40, type = "tooltip", visible = false),
    )

    @Test
    fun byTitleAndSize() {
        assertEquals(2, DrawnService.pick(dolphin, emptySet(), null, 0, "share — Dolphin", 900, 600)?.id)
        // KWin adds " <2>" to a repeated caption.
        assertEquals(1, DrawnService.pick(dolphin, emptySet(), null, 0, "Home — Dolphin <2>", 1200, 800)?.id)
    }

    @Test
    fun popupsBySize() {
        assertEquals(3, DrawnService.pick(dolphin, emptySet(), null, WindowInfo.LAYER_POPUP, "", 221, 340)?.id)
        // A hidden tooltip is not shown; a normal window is never a popup.
        assertNull(DrawnService.pick(dolphin, emptySet(), null, WindowInfo.LAYER_POPUP, "", 180, 40))
        assertNull(DrawnService.pick(dolphin, emptySet(), null, WindowInfo.LAYER_POPUP, "", 900, 600))
    }

    @Test
    fun keepsItsMatchWhileResizing() {
        assertEquals(1, DrawnService.pick(dolphin, emptySet(), 1, 0, "Home — Dolphin", 1300, 820)?.id)
        assertNull(DrawnService.pick(dolphin, emptySet(), null, 0, "Home — Dolphin", 1300, 820))
    }

    @Test
    fun takenAndGpuWindowsAreNotMatched() {
        assertNull(DrawnService.pick(dolphin, setOf(2), null, 0, "share — Dolphin", 900, 600))
        val gl = listOf(qt(5, "KCalc", 640, 480, gpu = true))
        assertNull(DrawnService.pick(gl, emptySet(), null, 0, "KCalc", 640, 480))
    }

    @Test
    fun ambiguousSizesNeedTheTitle() {
        val two = listOf(qt(1, "a.txt — KWrite", 800, 600), qt(2, "b.txt — KWrite", 800, 600))
        assertEquals(2, DrawnService.pick(two, emptySet(), null, 0, "b.txt — KWrite", 800, 600)?.id)
        assertNull(DrawnService.pick(two, emptySet(), null, 0, "c.txt — KWrite", 800, 600))
    }
}
