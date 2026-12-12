package dev.connpositor.client

import dev.connpositor.protocol.Rect
import org.junit.Assert.assertEquals
import org.junit.Test

/** ⛶ layout, and how far the content slides up for the on-screen keyboard. */
class FocusLayoutTest {
    private val eps = 0.5f

    @Test
    fun aFocusedWindowFitsWholeAndCentred() {
        val client = Rect(100, 200, 1600, 1000)
        val l = focusLayout(1080f, 1800f, 60f, client)
        assertEquals(1080f / 1600, l.scale, 0.0001f)
        assertEquals(0f, l.originX + 100 * l.scale, eps)
        assertEquals(60f + (1800f - 1000 * l.scale) / 2, l.originY + 200 * l.scale, eps)
    }

    @Test
    fun theTypingLineGoesJustAboveTheKeyboard() {
        // Content 0..1000 px, the keyboard covers everything below 600: up to 400 px of travel.
        val (pan, max) = keyboardPan(typingY = 800f, contentBottom = 1000f, visibleBottom = 600f, margin = 20f, manual = null)
        assertEquals(400f, max, 0f)
        assertEquals(220f, pan, 0f) // 800 + 20 - 600
        // Already visible: nothing moves.
        assertEquals(0f, keyboardPan(300f, 1000f, 600f, 20f, null).first, 0f)
        // Never further than shows the content's bottom.
        assertEquals(400f, keyboardPan(999f, 1000f, 600f, 50f, null).first, 0f)
        // No content below the keyboard: no travel at all.
        assertEquals(0f to 0f, keyboardPan(500f, 550f, 600f, 20f, null))
    }

    @Test
    fun theScrollbarOverridesFollowing() {
        assertEquals(0f, keyboardPan(800f, 1000f, 600f, 20f, manual = 0f).first, 0f)
        assertEquals(100f, keyboardPan(800f, 1000f, 600f, 20f, manual = 0.25f).first, 0f)
        assertEquals(400f, keyboardPan(800f, 1000f, 600f, 20f, manual = 7f).first, 0f)
    }
}
