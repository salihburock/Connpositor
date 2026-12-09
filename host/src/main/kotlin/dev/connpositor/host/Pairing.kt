package dev.connpositor.host

import dev.connpositor.protocol.FrameReader
import dev.connpositor.protocol.FrameWriter
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.PairingCode
import dev.connpositor.protocol.TrustedDevices
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Asks the person at this computer whether a device may pair. */
fun interface PairingPrompt {
    /**
     * Shows the request; [onDecision] is called once with the answer (a dismissed request is a
     * no). Closing the result withdraws the request.
     */
    fun ask(deviceName: String, address: String, code: String, onDecision: (Boolean) -> Unit): AutoCloseable
}

/**
 * Pairing on the host side: one request at a time, each needing a click on this computer and a
 * matching code on the device (see [PairingCode] for why the code cannot be faked).
 */
class PairingService(
    private val enabled: () -> Boolean,
    private val hostName: () -> String,
    private val identity: Identity,
    private val trusted: TrustedDevices,
    private val prompt: PairingPrompt,
) {
    private val log = Log("pairing")
    private val busy = AtomicBoolean(false)
    @Volatile private var lastRequest = 0L
    /** The request currently shown on this computer (withdrawn when the host stops). */
    @Volatile private var shown: AutoCloseable? = null

    /** Withdraws an open request (the host is shutting down; nobody would act on the answer). */
    fun close() {
        shown?.let { runCatching { it.close() } }
        shown = null
    }

    /**
     * Runs the exchange on a connection whose hello asked to pair. True once both people accepted
     * and the device's key is trusted; the caller then continues with the normal session.
     */
    fun pair(
        deviceName: String,
        address: String,
        clientFingerprint: String,
        clientKey: ByteArray,
        reader: FrameReader,
        writer: FrameWriter,
        socket: Socket,
    ): Boolean {
        if (!enabled()) {
            writer.write(Message.PairResult(false, "This computer does not accept new devices (pairing=false in ~/.config/connpositor/host.conf)."))
            return false
        }
        if (!busy.compareAndSet(false, true)) {
            writer.write(Message.PairResult(false, "Another device is pairing with this computer right now. Try again in a minute."))
            return false
        }
        try {
            val now = System.currentTimeMillis()
            if (now - lastRequest < MIN_INTERVAL_MS) {
                writer.write(Message.PairResult(false, "Too many pairing requests. Wait a few seconds and try again."))
                return false
            }
            lastRequest = now
            val name = deviceName.ifBlank { "Unnamed device" }.take(60)

            val hostNonce = PairingCode.nonce()
            writer.write(Message.PairCommit(hostName(), PairingCode.commitment(hostNonce)))
            socket.soTimeout = 15_000
            val clientNonce = (reader.read() as? Message.PairNonce)?.nonce
            if (clientNonce == null || clientNonce.size != PairingCode.NONCE_BYTES) {
                log.warn("'$name' ($address) broke off pairing")
                return false
            }
            writer.write(Message.PairReveal(hostNonce))
            val code = PairingCode.display(PairingCode.code(identity.publicKeyBytes, clientKey, clientNonce, hostNonce))
            log.info("pairing request from '$name' ($address, key ${Identity.shortFingerprint(clientFingerprint)}), code $code")

            val here = CompletableFuture<Boolean>()
            val request = try {
                prompt.ask(name, address, code) { here.complete(it) }.also { shown = it }
            } catch (e: Exception) {
                log.error("cannot show the pairing request: $e")
                writer.write(Message.PairResult(false, "This computer could not show the pairing request (no notification service?)."))
                return false
            }
            try {
                // The device confirms only after it has seen the answer from here (PairResult), so
                // this thread just waits for that one message: a cancel, a closed connection or the
                // timeout ends the request (and withdraws the notification) at once.
                here.thenAccept { ok ->
                    runCatching { writer.write(Message.PairResult(ok, if (ok) "Accepted on ${hostName()}" else "Rejected on ${hostName()}")) }
                    if (!ok) thread(isDaemon = true) {
                        Thread.sleep(500) // the device closes on a rejection; make sure of it
                        runCatching { socket.close() }
                    }
                }
                socket.soTimeout = TIMEOUT_MS.toInt()
                val confirm = try {
                    reader.read() as? Message.PairConfirm
                } catch (_: SocketTimeoutException) {
                    runCatching { writer.write(Message.PairResult(false, "Pairing timed out.")) }
                    null
                } catch (_: java.io.IOException) {
                    null
                }
                if (confirm?.accepted != true) {
                    log.info("'$name' did not pair (cancelled, rejected, disconnected or timed out)")
                    return false
                }
                if (here.getNow(false) != true) {
                    log.warn("'$name' confirmed before this computer accepted; not paired")
                    return false
                }
                trusted.add(clientFingerprint, name)
                log.info("paired with '$name' (key ${Identity.shortFingerprint(clientFingerprint)})")
                return true
            } finally {
                runCatching { request.close() }
                shown = null
            }
        } finally {
            busy.set(false)
        }
    }

    companion object {
        const val TIMEOUT_MS = 120_000L
        const val MIN_INTERVAL_MS = 2_000L
    }
}

@DBusInterfaceName("org.freedesktop.Notifications")
interface NotificationsIface : DBusInterface {
    fun Notify(
        appName: String, replacesId: UInt32, appIcon: String, summary: String, body: String,
        actions: List<String>, hints: Map<String, Variant<*>>, expireTimeout: Int,
    ): UInt32

    fun CloseNotification(id: UInt32)

    class ActionInvoked(path: String, val id: UInt32, val actionKey: String) : DBusSignal(path, id, actionKey)
    class NotificationClosed(path: String, val id: UInt32, val reason: UInt32) : DBusSignal(path, id, reason)
}

/** The request as a Plasma notification with Accept / Reject buttons (stays until answered). */
class NotificationPrompt(private val kwin: KWinBridge) : PairingPrompt {
    override fun ask(deviceName: String, address: String, code: String, onDecision: (Boolean) -> Unit): AutoCloseable {
        val bus = kwin.remote("org.freedesktop.Notifications", "/org/freedesktop/Notifications", NotificationsIface::class.java)
        val id = java.util.concurrent.atomic.AtomicReference<UInt32?>(null)
        val decided = AtomicBoolean(false)
        fun decide(ok: Boolean) {
            if (decided.compareAndSet(false, true)) onDecision(ok)
        }
        // Subscribed before Notify, so a very quick click is not missed.
        val actions = kwin.onSignal(NotificationsIface.ActionInvoked::class.java) { s ->
            if (s.id == id.get()) when (s.actionKey) {
                "accept" -> decide(true)
                "reject" -> decide(false)
            }
        }
        val closed = kwin.onSignal(NotificationsIface.NotificationClosed::class.java) { s ->
            // 3 = closed by us (CloseNotification); anything else is the user dismissing it.
            if (s.id == id.get() && s.reason.toInt() != 3) decide(false)
        }
        try {
            id.set(bus.Notify(
                "Connpositor", UInt32(0), "smartphone",
                "Pair “${escape(deviceName)}” with this computer?",
                "The device at $address wants to show and control this desktop. " +
                    "Accept only if it shows the code <b>$code</b>.",
                listOf("accept", "Accept", "reject", "Reject"),
                mapOf("urgency" to Variant(2.toByte())),
                0,
            ))
        } catch (e: Exception) {
            actions.close()
            closed.close()
            throw e
        }
        return AutoCloseable {
            actions.close()
            closed.close()
            id.get()?.let { runCatching { bus.CloseNotification(it) } }
        }
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
