package dev.connpositor.host

import dev.connpositor.protocol.Message
import dev.connpositor.protocol.UsbBackend
import dev.connpositor.protocol.UsbIpDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The whole path against this computer's kernel: a simulated USB serial board (CDC ACM) runs in
 * [UsbIpDevice] as on a phone, UsbService attaches it through connpositor-usbip and vhci-hcd, and it
 * must show up as /dev/ttyACM*, echo what is written to it, and go away when sharing stops.
 *
 * Plugs a (fake) device into the computer: runs only with CONNPOSITOR_USBIP_E2E=1, after
 * scripts/usbip-setup.sh.
 */
class UsbIpKernelTest {
    /** A CDC ACM device that answers each line written to it in upper case. */
    private class FakeAcm : UsbBackend {
        private val device = bytes(18, 1, 0x00, 0x02, 2, 0, 0, 64, 0x09, 0x12, 0x01, 0x00, 0x00, 0x01, 1, 2, 0, 1)
        private val config = bytes(
            9, 2, 67, 0, 2, 1, 0, 0x80, 50,
            9, 4, 0, 0, 1, 2, 2, 1, 0,
            5, 0x24, 0, 0x10, 1,
            5, 0x24, 1, 0, 1,
            4, 0x24, 2, 2,
            5, 0x24, 6, 0, 1,
            7, 5, 0x83, 3, 8, 0, 16,
            9, 4, 1, 0, 2, 0x0A, 0, 0, 0,
            7, 5, 0x02, 2, 64, 0, 0,
            7, 5, 0x81, 2, 64, 0, 0,
        )
        private val pendingReads = LinkedBlockingQueue<Pair<ByteArray, (Int) -> Unit>>()
        private val echo = LinkedBlockingQueue<Byte>()
        private var lineCoding = bytes(0x00, 0xC2, 0x01, 0x00, 0, 0, 8)

        private fun string(s: String) = byteArrayOf((2 + 2 * s.length).toByte(), 3) + s.flatMap { listOf(it.code.toByte(), 0) }

        override fun control(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray, length: Int): Int {
            fun give(b: ByteArray): Int { val n = minOf(length, b.size); b.copyInto(data, 0, 0, n); return n }
            return when {
                requestType == 0x80 && request == 6 -> when (value shr 8) {
                    1 -> give(device)
                    2 -> give(config)
                    3 -> when (value and 0xFF) {
                        0 -> give(bytes(4, 3, 0x09, 0x04))
                        1 -> give(string("Connpositor"))
                        2 -> give(string("Test ACM"))
                        else -> -UsbIpDevice.EPIPE
                    }
                    else -> -UsbIpDevice.EPIPE
                }
                requestType == 0x80 && request == 0 -> give(bytes(0, 0)) // GET_STATUS
                requestType == 0x21 && request == 0x20 -> { lineCoding = data.copyOf(7); length }
                requestType == 0xA1 && request == 0x21 -> give(lineCoding)
                requestType == 0x21 && request == 0x22 -> 0
                else -> -UsbIpDevice.EPIPE
            }
        }

        override fun submit(endpoint: Int, data: ByteArray, done: (Int) -> Unit): (() -> Unit)? {
            when (endpoint) {
                0x02 -> {
                    for (b in data) echo.add(b.toInt().toChar().uppercaseChar().code.toByte())
                    done(data.size)
                    flush()
                    return {}
                }
                0x81 -> {
                    val r = data to done
                    pendingReads.add(r)
                    flush()
                    return { if (pendingReads.remove(r)) done(-UsbIpDevice.ECONNRESET) }
                }
                0x83 -> return { done(-UsbIpDevice.ECONNRESET) } // no notifications
                else -> return null
            }
        }

        @Synchronized
        private fun flush() {
            while (echo.isNotEmpty()) {
                val (buf, done) = pendingReads.poll() ?: return
                var n = 0
                while (n < buf.size) buf[n++] = echo.poll() ?: break.also { n-- }
                done(n)
            }
        }

        override fun setConfiguration(value: Int) = true
        override fun setInterface(interfaceNumber: Int, alternate: Int) = true

        companion object {
            fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
        }
    }

    @Test
    fun aSharedSerialBoardWorksAsTtyAcm() {
        assumeTrue(System.getenv("CONNPOSITOR_USBIP_E2E") == "1")
        val helper = File(System.getProperty("user.home"), ".local/bin/connpositor-usbip")
        assumeTrue(helper.canExecute() && File("/sys/devices/platform/vhci_hcd.0/attach").canWrite())

        val usb = UsbService(helper.path)
        val owner = Any()
        val status = LinkedBlockingQueue<Message>()
        lateinit var device: UsbIpDevice
        device = UsbIpDevice(FakeAcm()) { usb.data(owner, Message.UsbData(9, it)) }
        usb.share(owner, Message.UsbShare(9, 0x1209, 0x0001, UsbIpDevice.SPEED_FULL, "Test ACM")) { m ->
            when (m) {
                is Message.UsbData -> device.feed(m.data)
                else -> status.add(m)
            }
        }
        var tty: String? = null
        val deadline = System.nanoTime() + 15_000_000_000
        while (tty == null && System.nanoTime() < deadline) {
            when (val m = status.poll(1, TimeUnit.SECONDS)) {
                is Message.UsbStatus -> if (m.text.startsWith("/dev/tty")) tty = m.text
                is Message.UsbClosed -> error("attach failed: ${m.reason}")
                else -> {}
            }
        }
        println("attached as $tty")
        assertEquals(true, tty?.startsWith("/dev/ttyACM"))
        try {
            assertEquals(0, ProcessBuilder("stty", "-F", tty, "raw", "-echo", "115200").inheritIO().start().waitFor())
            RandomAccessFile(tty, "rw").use { f ->
                f.write("hello connpositor\n".toByteArray())
                val buf = ByteArray(18)
                var n = 0
                while (n < buf.size) n += f.read(buf, n, buf.size - n).also { require(it > 0) }
                assertEquals("HELLO CONNPOSITOR\n", String(buf))
            }
        } finally {
            usb.closed(owner, 9)
            device.close()
        }
        // Sharing stopped: the board is unplugged here.
        Thread.sleep(1500)
        assertFalse(File(tty!!).exists())
    }
}
