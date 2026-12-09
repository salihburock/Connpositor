package dev.connpositor.client

import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.WindowInfo
import dev.connpositor.protocol.WindowKind
import org.junit.Assert.assertEquals
import org.junit.Test

class OcclusionTest {
    private val screen = Rect(0, 0, 2560, 1440)

    private fun win(wid: Int, stack: Int, frame: Rect, kind: WindowKind = WindowKind.VIDEO, minimized: Boolean = false, opacity: Float = 1f) =
        WindowInfo(wid, "app", "w$wid", kind, frame, frame, minimized, false, opacity, stack)

    @Test
    fun subtractCoversAllCases() {
        val a = Rect(0, 0, 100, 100)
        assertEquals(listOf(a), subtract(a, Rect(200, 200, 10, 10)))
        assertEquals(emptyList<Rect>(), subtract(a, Rect(-10, -10, 200, 200)))
        // A hole in the middle leaves four pieces whose area adds up.
        val pieces = subtract(a, Rect(25, 25, 50, 50))
        assertEquals(4, pieces.size)
        assertEquals(100L * 100 - 50 * 50, pieces.sumOf { it.w.toLong() * it.h })
    }

    @Test
    fun maximizedWindowsHideEverythingBelow() {
        val full = Rect(0, 0, 2560, 1440)
        val ws = listOf(win(1, 0, full), win(2, 1, full), win(3, 2, full))
        assertEquals(setOf(3), liveVideoWindows(ws, screen, 12))
    }

    @Test
    fun partlyVisibleWindowsStayLiveUpToTheLimit() {
        val ws = listOf(
            win(1, 0, Rect(0, 0, 1280, 1440)),
            win(2, 1, Rect(1280, 0, 1280, 1440)),
            win(3, 2, Rect(600, 300, 1000, 600)),
        )
        assertEquals(setOf(3, 2, 1), liveVideoWindows(ws, screen, 12))
        assertEquals(setOf(3, 2), liveVideoWindows(ws, screen, 2))
    }

    @Test
    fun slivers_translucentTerminals_andMinimizedWindows() {
        val full = Rect(0, 0, 2560, 1440)
        // A window peeking out by 10 px is not worth a decoder.
        assertEquals(setOf(2), liveVideoWindows(listOf(win(1, 0, Rect(0, 0, 2570, 1440)), win(2, 1, full)), Rect(0, 0, 0, 0), 12))
        // Whatever is behind a native terminal can show through it.
        assertEquals(setOf(1), liveVideoWindows(listOf(win(1, 0, full), win(2, 1, full, WindowKind.TERMINAL)), screen, 12))
        // Minimized windows neither stream nor cover anything.
        assertEquals(setOf(1), liveVideoWindows(listOf(win(1, 0, full), win(2, 1, full, minimized = true)), screen, 12))
        // Off-screen parts do not count as visible.
        assertEquals(emptySet<Int>(), liveVideoWindows(listOf(win(1, 0, Rect(2600, 0, 800, 600))), screen, 12))
    }

    @Test
    fun pixelBudgetPausesLowerWindowsButKeepsTheTopOne() {
        // Windows nudged off maximized: each shows a strip, so all are visible.
        val ws = listOf(
            win(1, 0, Rect(0, 0, 2560, 1440)),
            win(2, 1, Rect(193, 0, 2560, 1440)),
            win(3, 2, Rect(-5, 106, 2560, 1440)),
            win(4, 3, Rect(1265, 516, 416, 405)),
        )
        val full = 2560L * 1440
        assertEquals(setOf(4, 3, 2, 1), liveVideoWindows(ws, screen, 12))
        // Room for three full-size streams: the small dialog on top fits, the bottom window waits.
        assertEquals(setOf(4, 3, 2), liveVideoWindows(ws, screen, 12, 3 * full))
        // Even a budget below one window keeps the top-most one live.
        assertEquals(setOf(4), liveVideoWindows(ws, screen, 12, 1000))
    }
}
