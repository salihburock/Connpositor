package dev.connpositor.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The video bitrate following a slow, then recovered, link (with a clock under the test's control). */
class LinkRateTest {
    private var now = 1_000_000L
    private val link = LinkRate { now }

    @Test
    fun framesThatWaitLowerTheBitrateAtMostEveryOneAndAHalfSeconds() {
        assertFalse(link.frameDelay(20)) // prompt: nothing to do
        assertTrue(link.frameDelay(450))
        assertEquals(0.6, link.factor, 1e-9)
        // More late frames right after: the encoder has not had time to react yet.
        now += 500
        assertFalse(link.frameDelay(900))
        assertEquals(0.6, link.factor, 1e-9)
        now += 1000
        assertTrue(link.frameDelay(LinkRate.DROPPED))
        assertEquals(0.36, link.factor, 1e-9)
        // Never below the floor.
        repeat(20) { now += 1500; link.frameDelay(LinkRate.DROPPED) }
        assertEquals(LinkRate.MIN_FACTOR, link.factor, 1e-9)
    }

    @Test
    fun aClearLinkRaisesItAgainSlowly() {
        link.frameDelay(500) // 0.6
        now += 4000
        assertFalse(link.frameDelay(10)) // not yet 5 s since the congestion
        now += 1000
        assertTrue(link.frameDelay(10))
        assertEquals(0.75, link.factor, 1e-9)
        now += 1000
        assertFalse(link.frameDelay(10)) // 5 s between steps
        now += 4000
        assertTrue(link.frameDelay(10))
        assertEquals(0.9375, link.factor, 1e-9)
        now += 5000
        assertTrue(link.frameDelay(10))
        assertEquals(1.0, link.factor, 1e-9)
        now += 5000
        assertFalse(link.frameDelay(10)) // already full
    }

    @Test
    fun inBetweenDelaysChangeNothing() {
        link.frameDelay(500)
        now += 10_000
        assertFalse(link.frameDelay(120)) // neither late nor prompt
        assertEquals(0.6, link.factor, 1e-9)
    }
}
