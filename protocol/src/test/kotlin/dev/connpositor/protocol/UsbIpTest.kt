package dev.connpositor.protocol

import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class UsbIpTest {
    /** A serial adapter: a device descriptor, bulk OUT 0x02 recorded, bulk IN 0x81 answered by the test. */
    private class FakeSerial : UsbBackend {
        val written = LinkedBlockingQueue<ByteArray>()
        val reads = LinkedBlockingQueue<Pair<ByteArray, (Int) -> Unit>>()
        var cancelled = 0
        var configuration = 0
        override fun control(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray, length: Int): Int {
            if (requestType == 0x80 && request == 6 && value == 0x0100) {
                val desc = byteArrayOf(18, 1, 0x10, 1, 0, 0, 0, 8, 0x86.toByte(), 0x1a, 0x23, 0x75, 0, 2, 0, 2, 0, 1)
                val n = minOf(length, desc.size)
                desc.copyInto(data, 0, 0, n)
                return n
            }
            return -UsbIpDevice.EPIPE
        }
        override fun submit(endpoint: Int, data: ByteArray, done: (Int) -> Unit): (() -> Unit)? = when (endpoint) {
            0x02 -> { written.add(data.copyOf()); done(data.size); {} }
            0x81 -> { reads.add(data to done); { cancelled++; done(-UsbIpDevice.ECONNRESET) } }
            else -> null
        }
        override fun setConfiguration(value: Int): Boolean { configuration = value; return true }
        override fun setInterface(interfaceNumber: Int, alternate: Int) = true
    }

    private val replies = LinkedBlockingQueue<ByteArray>()
    private val fake = FakeSerial()
    private val dev = UsbIpDevice(fake) { replies.add(it) }

    private fun submit(seq: Int, ep: Int, dirIn: Boolean, length: Int, setup: ByteArray = ByteArray(8), out: ByteArray = ByteArray(0)): ByteArray =
        ByteBuffer.allocate(48 + out.size)
            .putInt(1).putInt(seq).putInt(0x10002).putInt(if (dirIn) 1 else 0).putInt(ep)
            .putInt(0).putInt(length).putInt(0).putInt(0).putInt(0).put(setup).put(out).array()

    private fun unlink(seq: Int, target: Int): ByteArray =
        ByteBuffer.allocate(48).putInt(2).putInt(seq).putInt(0x10002).putInt(0).putInt(0).putInt(target).array()

    private fun next(): ByteBuffer = ByteBuffer.wrap(replies.poll(2, TimeUnit.SECONDS) ?: error("no reply"))

    @Test
    fun controlInSplitAcrossPieces() {
        val setup = byteArrayOf(0x80.toByte(), 6, 0, 1, 0, 0, 18, 0)
        val req = submit(7, 0, true, 18, setup)
        // The stream arrives in arbitrary pieces.
        dev.feed(req.copyOfRange(0, 5))
        dev.feed(req.copyOfRange(5, 40))
        dev.feed(req.copyOfRange(40, 48))
        val r = next()
        assertEquals(3, r.getInt(0)) // RET_SUBMIT
        assertEquals(7, r.getInt(4))
        assertEquals(0, r.getInt(20)) // status
        assertEquals(18, r.getInt(24)) // actual length
        assertEquals(48 + 18, r.capacity())
        assertEquals(0x1a, r.get(48 + 9).toInt()) // idVendor high byte
    }

    @Test
    fun setConfigurationGoesToTheBackend() {
        dev.feed(submit(1, 0, false, 0, byteArrayOf(0, 9, 1, 0, 0, 0, 0, 0)))
        val r = next()
        assertEquals(0, r.getInt(20))
        assertEquals(1, fake.configuration)
    }

    @Test
    fun bulkOutAndInWithTwoRequestsInOnePiece() {
        val payload = "AT\r\n".toByteArray()
        dev.feed(submit(2, 2, false, payload.size, out = payload) + submit(3, 1, true, 64))
        val w = next()
        assertEquals(2, w.getInt(4))
        assertEquals(payload.size, w.getInt(24))
        assertArrayEquals(payload, fake.written.poll(1, TimeUnit.SECONDS))
        // The read waits for the device.
        assertNull(replies.poll(100, TimeUnit.MILLISECONDS))
        val (buf, done) = fake.reads.poll(1, TimeUnit.SECONDS)!!
        "OK\r\n".toByteArray().copyInto(buf)
        done(4)
        val r = next()
        assertEquals(3, r.getInt(4))
        assertEquals(4, r.getInt(24))
        assertEquals(48 + 4, r.capacity())
        assertEquals('O'.code.toByte(), r.get(48))
    }

    @Test
    fun unlinkCancelsAPendingReadAndAnswersOnce() {
        dev.feed(submit(4, 1, true, 64))
        fake.reads.poll(1, TimeUnit.SECONDS)!!
        dev.feed(unlink(5, 4))
        val r = next()
        assertEquals(4, r.getInt(0)) // RET_UNLINK
        assertEquals(5, r.getInt(4))
        assertEquals(-UsbIpDevice.ECONNRESET, r.getInt(20))
        assertEquals(1, fake.cancelled)
        // No RET_SUBMIT for the cancelled read.
        assertNull(replies.poll(200, TimeUnit.MILLISECONDS))
        // Unlinking something already answered: status 0.
        dev.feed(unlink(6, 99))
        assertEquals(0, next().getInt(20))
    }

    @Test
    fun unknownEndpointStalls() {
        dev.feed(submit(8, 5, true, 8))
        assertEquals(-UsbIpDevice.EPIPE, next().getInt(20))
    }

    @Test
    fun speedFromDescriptors() {
        assertEquals(UsbIpDevice.SPEED_HIGH, UsbIpDevice.speed(listOf(512, 512, 8), 64))
        assertEquals(UsbIpDevice.SPEED_FULL, UsbIpDevice.speed(listOf(32, 32, 8), 8)) // CH340
        assertEquals(UsbIpDevice.SPEED_FULL, UsbIpDevice.speed(listOf(64, 64), 64)) // CP2102, FT232R
        assertTrue(UsbIpDevice.speed(listOf(8), 8) == UsbIpDevice.SPEED_LOW)
    }
}
