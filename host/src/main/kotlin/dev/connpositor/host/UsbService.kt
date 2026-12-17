package dev.connpositor.host

import dev.connpositor.protocol.Message
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * USB devices plugged into a phone or tablet, attached to this computer as its own (USB/IP): a
 * USB-serial adapter shows up as /dev/ttyUSB0 here, a board with native USB as /dev/ttyACM0, so
 * flashing tools and serial monitors work as with the device plugged in here.
 *
 * For each shared device the kernel's virtual host controller (vhci-hcd) gets a connection to this
 * process (made by the `connpositor-usbip` helper, which needs no root after
 * scripts/usbip-setup.sh); this relays that connection's USB/IP stream to the device and back.
 * Closing it unplugs the device here.
 */
class UsbService(
    private val helper: String,
    /** Where the kernel shows the virtual controller's devices (a fake in tests). */
    private val vhci: File = File("/sys/devices/platform/vhci_hcd.0"),
) {
    private val log = Log("usb")
    private val links = ConcurrentHashMap<Pair<Any, Int>, Link>()

    private inner class Link(val owner: Any, val id: Int, val name: String, val send: (Message) -> Unit) {
        @Volatile var socket: Socket? = null
        @Volatile var closing = false
        /** To the kernel: written on a thread of its own, so a slow kernel never holds up the client. */
        val toKernel = LinkedBlockingQueue<ByteArray>()

        fun close(reason: String?) {
            if (closing) return
            closing = true
            links.remove(owner to id, this)
            runCatching { socket?.close() }
            toKernel.add(ByteArray(0))
            if (reason != null) send(Message.UsbClosed(id, reason))
        }
    }

    /** [owner] (a client connection) shares a device: attach it here. */
    fun share(owner: Any, m: Message.UsbShare, send: (Message) -> Unit) {
        links.remove(owner to m.id)?.close(null)
        val link = Link(owner, m.id, m.name.ifBlank { "%04x:%04x".format(m.vendorId, m.productId) }, send)
        links[owner to m.id] = link
        thread(name = "usb-attach-${m.id}", isDaemon = true) {
            try {
                attach(link, m)
            } catch (e: Exception) {
                log.warn("'${link.name}' could not be attached: ${e.message}")
                link.close(e.message ?: "could not attach")
            }
        }
    }

    private fun attach(link: Link, m: Message.UsbShare) {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 200
            val p = try {
                ProcessBuilder(helper, "attach", server.localPort.toString(), m.speed.toString(), (0x10000 or (m.id and 0xFFFF)).toString())
                    .redirectErrorStream(true).start()
            } catch (e: java.io.IOException) {
                throw IllegalStateException("connpositor-usbip is not installed on the computer")
            }
            var socket: Socket? = null
            val deadline = System.nanoTime() + 5_000_000_000
            while (socket == null) {
                try {
                    socket = server.accept()
                } catch (e: java.net.SocketTimeoutException) {
                    // The helper gave up (USB/IP not set up, ...): its message says why.
                    if (!p.isAlive || System.nanoTime() > deadline) {
                        if (p.isAlive) p.destroy()
                        val why = runCatching { p.inputStream.bufferedReader().readText().trim() }.getOrDefault("")
                        throw IllegalStateException(why.ifEmpty { "the USB/IP helper did not connect" })
                    }
                }
            }
            socket.tcpNoDelay = true
            link.socket = socket
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroy()
                throw IllegalStateException("the USB/IP helper did not finish")
            }
            val out = p.inputStream.bufferedReader().readText().trim()
            if (p.exitValue() != 0) throw IllegalStateException(out.ifEmpty { "attach failed" })
            out.lines().last().trim().toInt()
        }
        if (link.closing) return
        val socket = link.socket!!
        log.info("'${link.name}' attached on virtual USB port $port")
        thread(name = "usb-out-${link.id}", isDaemon = true) {
            try {
                val o = socket.getOutputStream()
                while (!link.closing) {
                    val b = link.toKernel.take()
                    if (b.isEmpty()) break
                    o.write(b)
                }
            } catch (_: Exception) {
            }
        }
        thread(name = "usb-status-${link.id}", isDaemon = true) { reportDevice(link, port) }
        try {
            val i = socket.getInputStream()
            val buf = ByteArray(64 * 1024)
            while (!link.closing) {
                val n = i.read(buf)
                if (n < 0) break
                link.send(Message.UsbData(link.id, buf.copyOf(n)))
            }
        } catch (_: Exception) {
        }
        if (!link.closing) {
            log.info("'${link.name}' was detached on this computer")
            link.close("detached on the computer")
        }
    }

    /** Tells the device what its USB device became here (its serial ports), once the drivers bound. */
    private fun reportDevice(link: Link, port: Int) {
        var last = ""
        repeat(40) {
            if (link.closing) return
            Thread.sleep(250)
            val text = describe(port)
            if (text != null && text != last) {
                last = text
                link.send(Message.UsbStatus(link.id, text))
                if (text.startsWith("/dev/")) {
                    log.info("'${link.name}' is $text")
                    return
                }
            }
        }
    }

    /** The device files of the device on virtual [port] ("/dev/ttyUSB0"), or a note while it has none. */
    internal fun describe(port: Int): String? {
        val dir = deviceDir(port) ?: return null
        // .../1-1:1.0/tty/ttyACM0 (cdc_acm), .../1-1:1.0/ttyUSB0/tty/ttyUSB0 (usb-serial drivers).
        // Symlinks are not followed: "driver" would lead to other devices of the same driver.
        val ttys = java.nio.file.Files.walk(dir.toPath(), 4).use { paths ->
            paths.filter { it.parent?.fileName?.toString() == "tty" }.map { it.fileName.toString() }.toList()
        }.distinct().sorted()
        if (ttys.isNotEmpty()) return ttys.joinToString(", ") { "/dev/$it" }
        return "attached as USB device ${dir.name}"
    }

    /** sysfs directory of the device on virtual [port]: high-speed ports come first, then SuperSpeed. */
    private fun deviceDir(port: Int): File? {
        val buses = vhci.listFiles { f -> f.name.matches(Regex("usb\\d+")) }?.sortedBy { it.name.removePrefix("usb").toInt() } ?: return null
        val superSpeed = buses.filter { (File(it, "speed").takeIf(File::exists)?.readText()?.trim()?.toIntOrNull() ?: 480) >= 5000 }
        val highSpeed = buses - superSpeed.toSet()
        val perHub = 8
        val (bus, rh) = if (port < perHub || superSpeed.isEmpty()) highSpeed.firstOrNull() to port % perHub else superSpeed.first() to port - perHub
        bus ?: return null
        return File(bus, "${bus.name.removePrefix("usb")}-${rh + 1}").takeIf { it.isDirectory }
    }

    fun data(owner: Any, m: Message.UsbData) {
        links[owner to m.id]?.toKernel?.add(m.data)
    }

    /** The device stopped sharing [id] (unplugged, or switched off there). */
    fun closed(owner: Any, id: Int) {
        links[owner to id]?.let {
            log.info("'${it.name}' is no longer shared")
            it.close(null)
        }
    }

    fun clientGone(owner: Any) {
        for (l in links.values.filter { it.owner == owner }) l.close(null)
    }
}
