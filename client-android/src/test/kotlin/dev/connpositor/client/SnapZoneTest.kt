package dev.connpositor.client

import dev.connpositor.protocol.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** KWin's quick tiling zones (window.cpp checkQuickTilingMaximizationZones), on a 2560×1440 screen. */
class SnapZoneTest {
    private val screen = Rect(0, 0, 2560, 1440)

    @Test
    fun zonesAsKWinHasThem() {
        assertEquals("Left", snapZone(5f, 700f, screen, 20f))
        assertEquals("Right", snapZone(2555f, 700f, screen, 20f))
        assertEquals("TopLeft", snapZone(5f, 300f, screen, 20f)) // top quarter of the edge
        assertEquals("BottomRight", snapZone(2555f, 1200f, screen, 20f))
        assertEquals("Maximize", snapZone(1280f, 5f, screen, 20f))
        assertNull(snapZone(1280f, 700f, screen, 20f))
        assertNull(snapZone(30f, 700f, screen, 20f)) // outside a 20 px edge
        assertEquals("Left", snapZone(30f, 700f, screen, 40f)) // a finger gets a wider one
    }

    @Test
    fun tileAreas() {
        assertEquals(Rect(0, 0, 1280, 1440), snapRect("Left", screen))
        assertEquals(Rect(1280, 720, 1280, 720), snapRect("BottomRight", screen))
        assertEquals(screen, snapRect("Maximize", screen))
    }
}
