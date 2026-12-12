package dev.connpositor.host

import dev.connpositor.protocol.Message
import dev.connpositor.protocol.PointerAction
import org.junit.Test
import org.junit.Assert.assertEquals

/** The trackpad's messages become the input helper's absolute mouse commands on the laptop's screen. */
class ScreenPointerTest {
    @Test
    fun fractionsBecomeScreenPixels() {
        assertEquals(listOf("move 0 0"), screenPointerCommands(Message.ScreenPointer(PointerAction.MOVE, 0f, 0f), 2560, 1600))
        assertEquals(listOf("move 2559 1599"), screenPointerCommands(Message.ScreenPointer(PointerAction.MOVE, 1f, 1f), 2560, 1600))
        assertEquals(listOf("move 1280 400"), screenPointerCommands(Message.ScreenPointer(PointerAction.MOVE, 0.5f, 0.25f), 2561, 1601))
        // Outside the screen: clamped to its edge.
        assertEquals(listOf("move 2559 0"), screenPointerCommands(Message.ScreenPointer(PointerAction.MOVE, 3f, -1f), 2560, 1600))
    }

    @Test
    fun buttonsAndWheel() {
        val right = 0x111
        assertEquals(listOf("move 10 10", "btn 273 1"), screenPointerCommands(Message.ScreenPointer(PointerAction.DOWN, 10f / 99, 10f / 99, right), 100, 100))
        assertEquals(listOf("move 10 10", "btn 273 0"), screenPointerCommands(Message.ScreenPointer(PointerAction.UP, 10f / 99, 10f / 99, right), 100, 100))
        // Not a mouse button (e.g. a key code): a left click instead.
        assertEquals("btn 272 1", screenPointerCommands(Message.ScreenPointer(PointerAction.DOWN, 0f, 0f, 30), 100, 100).last())
        // Half a notch down and two to the left.
        assertEquals("wheel -60 -240", screenPointerCommands(Message.ScreenPointer(PointerAction.SCROLL, 0f, 0f, 0, -2f, -0.5f), 100, 100).last())
    }
}
