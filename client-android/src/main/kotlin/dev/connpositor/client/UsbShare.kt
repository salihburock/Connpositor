package dev.connpositor.client

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.UsbBackend
import dev.connpositor.protocol.UsbIpDevice
import java.nio.ByteBuffer
import kotlin.concurrent.thread

private const val TAG = "connpositor-usb"

/**
 * A USB device through Android's USB host API, for [UsbIpDevice]: control transfers run as they
 * come, bulk and interrupt ones are queued (several at once, as the laptop's drivers keep reads
 * waiting) and finished by one thread that reaps them all.
 */
class AndroidUsbBackend(private val device: UsbDevice, private val connection: UsbDeviceConnection) : UsbBackend {
    @Volatile private var closed = false
    private var configuration = device.getConfiguration(0).id
    /** Interface number → its current alternate setting. */
    private val interfaces = HashMap<Int, UsbInterface>()
    private val endpoints = HashMap<Int, UsbEndpoint>()
    private val reaper: Thread

    init {
        claim()
        reaper = thread(name = "usb-reaper", isDaemon = true) {
            while (!closed) {
                val r = try { connection.requestWait() } catch (e: Exception) { null } ?: if (closed) break else continue
                @Suppress("UNCHECKED_CAST")
                (r.clientData as? (UsbRequest) -> Unit)?.invoke(r)
                r.close()
            }
        }
    }

    /** Claims every interface of the current configuration (taking it from Android's own driver, if any). */
    @Synchronized
    private fun claim() {
        interfaces.clear()
        endpoints.clear()
        val cfg = (0 until device.configurationCount).map(device::getConfiguration).firstOrNull { it.id == configuration } ?: return
        for (i in 0 until cfg.interfaceCount) {
            val intf = cfg.getInterface(i)
            if (intf.alternateSetting != 0) continue
            connection.claimInterface(intf, true)
            use(intf)
        }
    }

    private fun use(intf: UsbInterface) {
        interfaces[intf.id]?.let { old -> for (e in 0 until old.endpointCount) endpoints.remove(old.getEndpoint(e).address) }
        interfaces[intf.id] = intf
        for (e in 0 until intf.endpointCount) intf.getEndpoint(e).let { endpoints[it.address] = it }
    }

    override fun control(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray, length: Int): Int {
        if (closed) return -UsbIpDevice.ENODEV
        val n = connection.controlTransfer(requestType, request, value, index, data, length, 5000)
        return if (n < 0) -UsbIpDevice.EPIPE else n
    }

    override fun submit(endpoint: Int, data: ByteArray, done: (Int) -> Unit): (() -> Unit)? {
        if (closed) return null
        val ep = synchronized(this) { endpoints[endpoint] } ?: return null
        val out = ep.direction == UsbConstants.USB_DIR_OUT
        val request = UsbRequest()
        if (!request.initialize(connection, ep)) {
            request.close()
            return null
        }
        val buffer = ByteBuffer.wrap(data)
        request.clientData = { _: UsbRequest ->
            val n = buffer.position()
            // Android gives no status: an OUT transfer that moved nothing failed (stalled).
            done(if (out && n == 0 && data.isNotEmpty()) -UsbIpDevice.EPIPE else n)
        }
        if (!request.queue(buffer)) {
            request.close()
            done(-UsbIpDevice.EPIPE)
            return {}
        }
        return { request.cancel() }
    }

    @Synchronized
    override fun setConfiguration(value: Int): Boolean {
        if (value == configuration) return true
        val cfg = (0 until device.configurationCount).map(device::getConfiguration).firstOrNull { it.id == value } ?: return false
        interfaces.values.forEach { connection.releaseInterface(it) }
        if (!connection.setConfiguration(cfg)) return false
        configuration = value
        claim()
        return true
    }

    @Synchronized
    override fun setInterface(interfaceNumber: Int, alternate: Int): Boolean {
        val cfg = (0 until device.configurationCount).map(device::getConfiguration).firstOrNull { it.id == configuration } ?: return false
        val intf = (0 until cfg.interfaceCount).map(cfg::getInterface).firstOrNull { it.id == interfaceNumber && it.alternateSetting == alternate } ?: return false
        if (!connection.setInterface(intf)) return false
        use(intf)
        return true
    }

    fun close() {
        closed = true
        runCatching { interfaces.values.forEach { connection.releaseInterface(it) } }
        connection.close()
    }

    companion object {
        /** Linux's speed for [device] (see [UsbIpDevice.speed]). */
        fun speed(device: UsbDevice, connection: UsbDeviceConnection): Int {
            val sizes = (0 until device.interfaceCount).flatMap { i ->
                val intf = device.getInterface(i)
                (0 until intf.endpointCount).map { intf.getEndpoint(it).maxPacketSize }
            }
            val ep0 = connection.rawDescriptors?.getOrNull(7)?.toInt()?.and(0xFF) ?: 64
            return UsbIpDevice.speed(sizes, ep0)
        }
    }
}

/** One device shared with the laptop. */
private class Shared(val id: Int, val key: String, val backend: AndroidUsbBackend, val usbip: UsbIpDevice)

/**
 * The USB devices plugged into this device (directly or through a hub) and which of them the laptop
 * has as its own: each shared one shows up there as a serial port (/dev/ttyUSB0, /dev/ttyACM0) or
 * whatever it is. Devices marked "automatically" (by vendor and product, so every adapter of one
 * kind) are shared when they are plugged in and when Connpositor connects.
 */
class UsbShares(private val context: Context, private val conn: HostConnection) {
    private val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val prefs = context.getSharedPreferences("connpositor", Context.MODE_PRIVATE)
    /** By device name; read on the connection's thread too (data), changed on the main thread. */
    private val shared = java.util.concurrent.ConcurrentHashMap<String, Shared>()
    private var nextId = 1
    /** Plugged-in devices by Android's name for them (/dev/bus/usb/...), for the dialog. */
    val devices = mutableStateOf<List<UsbDevice>>(emptyList())
    /** What the laptop says of each device (its /dev name), or why sharing ended; by device name. */
    val status = mutableStateMapOf<String, String>()
    val sharing = mutableStateMapOf<String, Boolean>()
    val auto = mutableStateOf(prefs.getStringSet(AUTO, emptySet())!!.toSet())
    @Volatile private var closed = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val device = intent.device() ?: return
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> { refresh(); if (kind(device) in auto.value) share(device) }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> { unshare(device.deviceName, tell = true, reason = "unplugged"); refresh() }
                PERMISSION -> if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) share(device)
                    else status[device.deviceName] = "not allowed on this device"
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(PERMISSION)
        }
        // Only this app's own permission requests (and the system's attach/detach) reach it.
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        // Data straight from the connection's thread (the main thread may be busy drawing).
        conn.usbListener = { m -> if (m is Message.UsbData) data(m) else conn.post { fromHost(m) } }
        refresh()
        for (d in devices.value) if (kind(d) in auto.value) share(d)
        current = this
    }

    fun refresh() {
        devices.value = usb.deviceList.values.sortedBy { it.deviceName }
    }

    /** Shares [device] with the laptop (asking Android's permission first if needed). */
    fun share(device: UsbDevice) {
        if (closed || shared.containsKey(device.deviceName)) return
        if (!usb.hasPermission(device)) {
            val intent = Intent(PERMISSION).setPackage(context.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            usb.requestPermission(device, PendingIntent.getBroadcast(context, device.deviceId, intent, flags))
            status[device.deviceName] = "waiting for permission…"
            return
        }
        val connection = usb.openDevice(device)
        if (connection == null) {
            status[device.deviceName] = "could not open it"
            return
        }
        val id = nextId++
        val backend = try {
            AndroidUsbBackend(device, connection)
        } catch (e: Exception) {
            Log.w(TAG, "claiming ${device.deviceName} failed", e)
            connection.close()
            status[device.deviceName] = "could not claim it"
            return
        }
        val usbip = UsbIpDevice(backend) { bytes -> conn.send(Message.UsbData(id, bytes)) }
        shared[device.deviceName] = Shared(id, device.deviceName, backend, usbip)
        sharing[device.deviceName] = true
        status[device.deviceName] = "attaching…"
        conn.send(Message.UsbShare(id, device.vendorId, device.productId, AndroidUsbBackend.speed(device, connection), name(device)))
    }

    fun unshare(key: String, tell: Boolean, reason: String? = null) {
        val s = shared.remove(key) ?: return
        sharing[key] = false
        if (reason != null) status[key] = reason else status.remove(key)
        if (tell) conn.send(Message.UsbClosed(s.id))
        s.usbip.close()
        s.backend.close()
    }

    fun setAuto(device: UsbDevice, on: Boolean) {
        val k = kind(device)
        auto.value = if (on) auto.value + k else auto.value - k
        prefs.edit().putStringSet(AUTO, auto.value).apply()
        if (on) share(device)
    }

    private fun data(m: Message.UsbData) {
        val s = shared.values.firstOrNull { it.id == m.id } ?: return
        try {
            s.usbip.feed(m.data)
        } catch (e: Exception) {
            Log.w(TAG, "USB/IP stream of ${s.key} broken", e)
            conn.post { unshare(s.key, tell = true, reason = "error: ${e.message}") }
        }
    }

    private fun fromHost(m: Message) {
        val s = shared.values.firstOrNull { it.id == idOf(m) } ?: return
        when (m) {
            is Message.UsbStatus -> status[s.key] = m.text
            is Message.UsbClosed -> unshare(s.key, tell = false, reason = m.reason.ifBlank { "stopped by the computer" })
            else -> {}
        }
    }

    private fun idOf(m: Message) = when (m) {
        is Message.UsbStatus -> m.id
        is Message.UsbClosed -> m.id
        else -> -1
    }

    /** The connection ended: the laptop unplugs them all by itself. */
    fun close() {
        closed = true
        if (current === this) current = null
        conn.usbListener = null
        runCatching { context.unregisterReceiver(receiver) }
        for (k in shared.keys.toList()) unshare(k, tell = false)
    }

    companion object {
        private const val AUTO = "usbAutoShare"
        private const val PERMISSION = "dev.connpositor.USB_PERMISSION"
        /** The shares of the connection shown now (for [UsbAttachActivity]). */
        @Volatile var current: UsbShares? = null

        fun kind(d: UsbDevice) = "%04x:%04x".format(d.vendorId, d.productId)

        fun name(d: UsbDevice): String {
            val product = runCatching { d.productName }.getOrNull()?.trim().orEmpty()
            val maker = runCatching { d.manufacturerName }.getOrNull()?.trim().orEmpty()
            return listOf(maker, product).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { kind(d) }
        }

        @Suppress("DEPRECATION")
        private fun Intent.device(): UsbDevice? =
            if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java) else getParcelableExtra(UsbManager.EXTRA_DEVICE)
    }
}

/**
 * Opened by Android when a USB device is plugged in (manifest filter): if the user ticks "always",
 * Android remembers the permission for that kind of device, so it is not asked again. Shows
 * nothing and closes at once; the device itself is handled by [UsbShares].
 */
class UsbAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UsbShares.current?.refresh()
        finish()
    }
}

/** The USB devices plugged into this device and which the computer has. */
@Composable
fun UsbDialog(shares: UsbShares, onClose: () -> Unit) {
    DisposableEffect(Unit) { shares.refresh(); onDispose {} }
    val devices = shares.devices.value
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth(0.9f).heightIn(max = 560.dp), color = BreezeDark.window, shape = RoundedCornerShape(12.dp)) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("USB devices", color = BreezeDark.text, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { shares.refresh() }) { Text("Refresh") }
                    TextButton(onClick = onClose) { Text("Close") }
                }
                Text(
                    "Shared devices work on the computer as if plugged in there (serial adapters as /dev/ttyUSB…, boards as /dev/ttyACM…).",
                    color = BreezeDark.dim, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp),
                )
                if (devices.isEmpty()) {
                    Text("Nothing plugged in (use a USB OTG adapter or hub).", color = BreezeDark.dim, fontSize = 13.sp, modifier = Modifier.padding(8.dp))
                }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(devices, key = { it.deviceName }) { d ->
                        val on = shares.sharing[d.deviceName] == true
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (on) BreezeDark.selection else Color(0xFF2A2E32))
                                .padding(8.dp).testTag("usb-${d.deviceName}"),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(UsbShares.name(d), color = BreezeDark.text, fontSize = 14.sp)
                                    Text(
                                        UsbShares.kind(d) + (shares.status[d.deviceName]?.let { "  ·  $it" } ?: ""),
                                        color = BreezeDark.dim, fontSize = 12.sp,
                                    )
                                }
                                Switch(checked = on, onCheckedChange = { if (it) shares.share(d) else shares.unshare(d.deviceName, tell = true) })
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = UsbShares.kind(d) in shares.auto.value, onCheckedChange = { shares.setAuto(d, it) })
                                Text("Share devices like this automatically", color = BreezeDark.dim, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}
