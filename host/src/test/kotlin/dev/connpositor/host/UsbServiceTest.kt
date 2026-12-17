package dev.connpositor.host

import dev.connpositor.protocol.Message
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class UsbServiceTest {
    @get:Rule val tmp = TemporaryFolder()

    private val sent = LinkedBlockingQueue<Message>()
    private val owner = Any()

    private fun helper(body: String): String {
        val f = tmp.newFile("connpositor-usbip")
        f.writeText("#!/bin/sh\n$body\n")
        f.setExecutable(true)
        return f.path
    }

    private fun next(): Message = sent.poll(10, TimeUnit.SECONDS) ?: error("nothing sent")

    @Test
    fun relaysBetweenTheKernelsConnectionAndTheDevice() {
        // Stands in for the kernel: keeps the connection the helper made, and echoes what it gets.
        val echo = """
import os, socket, sys
s = socket.create_connection(("127.0.0.1", int(sys.argv[1])))
if os.fork():
    print(3)
    sys.exit(0)
os.close(1); os.close(2)
while True:
    b = s.recv(65536)
    if not b: break
    s.sendall(b)
""".trimIndent()
        val script = tmp.newFile("echo.py").apply { writeText(echo) }
        val usb = UsbService(helper("exec python3 ${script.path} \"$2\""), tmp.newFolder("novhci"))
        usb.share(owner, Message.UsbShare(5, 0x1a86, 0x7523, 2, "CH340")) { sent.add(it) }
        // Attached once the helper's connection is through: data goes both ways.
        val payload = ByteArray(100_000) { (it % 251).toByte() }
        var back = ByteArray(0)
        val deadline = System.nanoTime() + 10_000_000_000
        Thread.sleep(500)
        usb.data(owner, Message.UsbData(5, payload))
        while (back.size < payload.size && System.nanoTime() < deadline) {
            val m = next()
            if (m is Message.UsbData) { assertEquals(5, m.id); back += m.data }
        }
        assertArrayEquals(payload, back)
        usb.closed(owner, 5)
        // Stopped by the device: nothing to tell it.
        assertTrue(sent.poll(500, TimeUnit.MILLISECONDS) == null)
    }

    @Test
    fun aHelperThatFailsSaysWhy() {
        val usb = UsbService(helper("echo 'USB/IP is not set up on this computer'; exit 2"), tmp.newFolder("novhci"))
        usb.share(owner, Message.UsbShare(1, 1, 2, 2, "board")) { sent.add(it) }
        val m = next() as Message.UsbClosed
        assertEquals(1, m.id)
        assertTrue(m.reason, m.reason.contains("not set up"))
    }

    @Test
    fun missingHelper() {
        val usb = UsbService("/nonexistent/connpositor-usbip", tmp.newFolder("novhci"))
        usb.share(owner, Message.UsbShare(2, 1, 2, 2, "board")) { sent.add(it) }
        assertTrue((next() as Message.UsbClosed).reason.contains("not installed"))
    }

    @Test
    fun serialPortsOfTheAttachedDevice() {
        val vhci = tmp.newFolder("vhci_hcd.0")
        File(vhci, "usb3").mkdirs(); File(vhci, "usb3/speed").writeText("480\n")
        File(vhci, "usb4").mkdirs(); File(vhci, "usb4/speed").writeText("5000\n")
        val usb = UsbService("/bin/false", vhci)
        // Port 1 (second high-speed port): an FTDI adapter; port 2: a native-USB board (CDC ACM).
        File(vhci, "usb3/3-2/3-2:1.0/ttyUSB0/tty/ttyUSB0").mkdirs()
        File(vhci, "usb3/3-3/3-3:1.0/tty/ttyACM1").mkdirs()
        File(vhci, "usb3/3-4/3-4:1.0").mkdirs()
        assertEquals("/dev/ttyUSB0", usb.describe(1))
        assertEquals("/dev/ttyACM1", usb.describe(2))
        assertEquals("attached as USB device 3-4", usb.describe(3))
        assertEquals(null, usb.describe(0))
    }
}
