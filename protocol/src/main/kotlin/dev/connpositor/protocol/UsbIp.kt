package dev.connpositor.protocol

import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * A USB device as the device it is plugged into can drive it (Android's USB host API, or a fake in
 * tests). Transfers run on the backend's own threads; [submit] reports its end through `done`.
 */
interface UsbBackend {
    /** A control transfer on endpoint 0, run to its end: bytes transferred (IN: into [data]), or -errno. */
    fun control(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray, length: Int): Int

    /**
     * Starts a bulk or interrupt transfer on [endpoint] (its address, 0x80 set for IN): OUT sends
     * [data], IN fills it (up to its size). `done` gets the byte count, or -errno. Returns a way to
     * cancel it, or null when the device has no such endpoint.
     */
    fun submit(endpoint: Int, data: ByteArray, done: (Int) -> Unit): (() -> Unit)?

    fun setConfiguration(value: Int): Boolean
    fun setInterface(interfaceNumber: Int, alternate: Int): Boolean
}

/**
 * The device side of USB/IP (Linux's usbip-host protocol, as `drivers/usb/usbip` speaks it): the
 * laptop's kernel (vhci-hcd) sends a USB request block for each transfer its driver makes, and gets
 * each one's result back. This end runs them on a [UsbBackend].
 *
 * [feed] takes the laptop's stream in pieces of any size; [send] gets each reply whole.
 */
class UsbIpDevice(private val backend: UsbBackend, private val send: (ByteArray) -> Unit) {
    private var buffered = ByteArray(0)
    /** Requests started and not yet answered: seqnum → how to cancel. */
    private val pending = ConcurrentHashMap<Int, () -> Unit>()
    /** Control transfers run one after the other, as on a real endpoint 0. */
    private val control = Executors.newSingleThreadExecutor { Thread(it, "usbip-control").apply { isDaemon = true } }
    @Volatile var closed = false
        private set

    /** Bytes from the laptop. */
    @Synchronized
    fun feed(bytes: ByteArray) {
        if (closed) return
        buffered = if (buffered.isEmpty()) bytes else buffered + bytes
        var at = 0
        while (true) {
            val used = parse(buffered, at)
            if (used == 0) break
            at += used
        }
        buffered = if (at == buffered.size) ByteArray(0) else buffered.copyOfRange(at, buffered.size)
    }

    fun close() {
        closed = true
        for (cancel in pending.values) runCatching { cancel() }
        pending.clear()
        control.shutdownNow()
    }

    /** Handles one request at [at] if it is all there: the bytes it took, or 0. */
    private fun parse(b: ByteArray, at: Int): Int {
        if (b.size - at < HEADER) return 0
        val h = ByteBuffer.wrap(b, at, HEADER)
        val command = h.int
        val seq = h.int
        h.int // devid
        val dirIn = h.int == DIR_IN
        val ep = h.int
        when (command) {
            CMD_SUBMIT -> {
                h.int // transfer flags
                val length = h.int
                h.int // start frame
                val packets = h.int.let { if (it == -1) 0 else it }
                h.int // interval
                val setup = ByteArray(8).also { h.get(it) }
                if (length < 0 || length > MAX_TRANSFER || packets < 0 || packets > 1024) throw IllegalStateException("bad USB/IP request")
                val outLength = if (dirIn) 0 else length
                val total = HEADER + outLength + packets * ISO_DESCRIPTOR
                if (b.size - at < total) return 0
                val out = b.copyOfRange(at + HEADER, at + HEADER + outLength)
                if (packets > 0) reply(seq, -EINVAL, ByteArray(0), packets) // isochronous: not supported
                else submit(seq, ep, dirIn, length, setup, out)
                return total
            }
            CMD_UNLINK -> {
                val target = h.int
                val cancel = pending.remove(target)
                cancel?.let { runCatching { it() } }
                // Cancelled here: only this answer (no RET_SUBMIT). Already answered: status 0.
                write(header(RET_UNLINK, seq).putInt(if (cancel != null) -ECONNRESET else 0).array())
                return HEADER
            }
            else -> throw IllegalStateException("unknown USB/IP command $command")
        }
    }

    private fun submit(seq: Int, ep: Int, dirIn: Boolean, length: Int, setup: ByteArray, out: ByteArray) {
        if (ep == 0) {
            pending[seq] = {}
            control.execute {
                if (!pending.containsKey(seq)) return@execute // unlinked before it ran
                val data = if (dirIn) ByteArray(length) else out
                val r = runControl(setup, data, length)
                if (pending.remove(seq) != null) reply(seq, if (r < 0) r else 0, if (dirIn && r > 0) data.copyOf(r) else ByteArray(0), 0, if (dirIn) 0 else r.coerceAtLeast(0))
            }
            return
        }
        val data = if (dirIn) ByteArray(length) else out
        val address = ep or if (dirIn) 0x80 else 0
        // Registered first: the transfer may end, or be unlinked, before submit returns.
        val transfer = Transfer()
        pending[seq] = { transfer.unlinked = true; transfer.cancel?.invoke() }
        val cancel = backend.submit(address, data) { r ->
            if (pending.remove(seq) != null) {
                reply(seq, if (r < 0) r else 0, if (dirIn && r > 0) data.copyOf(r) else ByteArray(0), 0, if (dirIn) 0 else r.coerceAtLeast(0))
            }
        }
        transfer.cancel = cancel
        if (cancel == null) {
            if (pending.remove(seq) != null) reply(seq, -EPIPE, ByteArray(0), 0)
        } else if (transfer.unlinked) runCatching { cancel() }
    }

    private class Transfer {
        @Volatile var cancel: (() -> Unit)? = null
        @Volatile var unlinked = false
    }

    private fun runControl(setup: ByteArray, data: ByteArray, length: Int): Int {
        val s = ByteBuffer.wrap(setup).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val type = s.get().toInt() and 0xFF
        val request = s.get().toInt() and 0xFF
        val value = s.short.toInt() and 0xFFFF
        val index = s.short.toInt() and 0xFFFF
        // The ones the USB stack must know about, not just the device.
        if (type == 0x00 && request == SET_CONFIGURATION) return if (backend.setConfiguration(value and 0xFF)) 0 else -EPIPE
        if (type == 0x01 && request == SET_INTERFACE) return if (backend.setInterface(index and 0xFF, value and 0xFF)) 0 else -EPIPE
        return backend.control(type, request, value, index, data, length)
    }

    /** RET_SUBMIT for [seq]: [status] 0 or -errno, IN [data], [outLength] bytes sent for OUT. */
    private fun reply(seq: Int, status: Int, data: ByteArray, packets: Int, outLength: Int = 0) {
        if (closed) return
        val h = header(RET_SUBMIT, seq)
            .putInt(status)
            .putInt(if (data.isNotEmpty()) data.size else outLength)
            .putInt(0) // start frame
            .putInt(packets)
            .putInt(if (packets > 0) packets else 0) // error count
        val out = ByteArray(HEADER + data.size + packets * ISO_DESCRIPTOR)
        System.arraycopy(h.array(), 0, out, 0, HEADER)
        System.arraycopy(data, 0, out, HEADER, data.size)
        // Isochronous packets, each failed.
        val iso = ByteBuffer.wrap(out, HEADER + data.size, packets * ISO_DESCRIPTOR)
        repeat(packets) { iso.putInt(0).putInt(0).putInt(0).putInt(-EINVAL) }
        write(out)
    }

    private fun header(command: Int, seq: Int): ByteBuffer =
        ByteBuffer.allocate(HEADER).putInt(command).putInt(seq).putInt(0).putInt(0).putInt(0)

    private fun write(bytes: ByteArray) {
        if (closed) return
        synchronized(send) { send(bytes) }
    }

    companion object {
        const val HEADER = 48
        const val ISO_DESCRIPTOR = 16
        const val CMD_SUBMIT = 1
        const val CMD_UNLINK = 2
        const val RET_SUBMIT = 3
        const val RET_UNLINK = 4
        const val DIR_IN = 1
        const val SET_CONFIGURATION = 9
        const val SET_INTERFACE = 11
        const val EPIPE = 32
        const val EINVAL = 22
        const val ECONNRESET = 104
        const val ENODEV = 19
        /** Larger than any transfer a serial, DFU or debug-probe driver makes. */
        const val MAX_TRANSFER = 16 * 1024 * 1024

        /**
         * Linux's speed for a device from its descriptors (Android does not say): 512-byte bulk
         * packets are high speed only; SuperSpeed devices on a phone's USB 2 port run at high speed.
         */
        fun speed(maxPacketSizes: List<Int>, ep0MaxPacket: Int): Int = when {
            maxPacketSizes.any { it >= 512 } || ep0MaxPacket >= 512 -> SPEED_HIGH
            ep0MaxPacket == 8 && maxPacketSizes.all { it <= 8 } -> SPEED_LOW
            else -> SPEED_FULL
        }

        const val SPEED_LOW = 1
        const val SPEED_FULL = 2
        const val SPEED_HIGH = 3
    }
}
