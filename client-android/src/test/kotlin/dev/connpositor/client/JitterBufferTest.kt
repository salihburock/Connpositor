package dev.connpositor.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JitterBufferTest {
    private val bytesPerMs = 192 // 48 kHz stereo 16-bit
    private fun piece(ms: Int, tag: Int) = ByteArray(ms * bytesPerMs) { tag.toByte() }

    @Test
    fun aBurstAfterAStallIsTrimmedToStayCurrent() {
        val b = JitterBuffer(bytesPerMs, maxMs = 200, targetMs = 60)
        repeat(5) { b.add(piece(20, it)) } // 100 ms: kept
        assertEquals(100, b.queuedMs())
        repeat(6) { b.add(piece(20, 10 + it)) } // 220 ms > 200: the oldest go until 60 ms
        assertEquals(60, b.queuedMs())
        assertEquals(8, b.dropped)
        assertEquals(13, b.take(0)!![0].toInt()) // the newest pieces remain
    }

    @Test
    fun emptyWaitsThenGivesNothing() {
        assertNull(JitterBuffer(bytesPerMs).take(10))
    }
}
