package dev.connpositor.host

import dev.connpositor.protocol.AnyCertificate
import dev.connpositor.protocol.FrameReader
import dev.connpositor.protocol.FrameWriter
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.PRE_AUTH_MAX_FRAME
import dev.connpositor.protocol.PROTOCOL_VERSION
import dev.connpositor.protocol.Tls
import dev.connpositor.protocol.VideoCodec
import dev.connpositor.protocol.Wire
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread

class Server(private val hub: Hub) : AutoCloseable {
    private val log = Log("server")
    private lateinit var socket: ServerSocket
    /** Accepts any client certificate in the handshake; [ClientConnection] decides by fingerprint. */
    private val tls: SSLContext = Tls.context(hub.identity, AnyCertificate())
    /** Connections not yet authenticated (handshake, hello, pairing): bounded against floods. */
    private val unauthenticated = AtomicInteger()

    fun start() {
        val cfg = hub.config
        socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(cfg.bind, cfg.port))
        log.info("listening on ${cfg.bind}:${cfg.port} (TLS, key ${Identity.shortFingerprint(hub.identity.fingerprint)})")
        thread(name = "accept", isDaemon = true) {
            while (!socket.isClosed) {
                val s = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                if (unauthenticated.incrementAndGet() > MAX_UNAUTHENTICATED) {
                    unauthenticated.decrementAndGet()
                    runCatching { s.close() }
                    continue
                }
                thread(name = "client-${s.remoteSocketAddress}", isDaemon = true) {
                    ClientConnection(s, hub, tls, unauthenticated).run()
                }
            }
        }
    }

    override fun close() {
        runCatching { socket.close() }
        for (c in hub.clients) c.close()
    }

    companion object {
        const val MAX_UNAUTHENTICATED = 16
    }
}

/** One connected client: TLS, pairing or trust check, read loop, and a writer thread with video backpressure. */
class ClientConnection(
    /** The TCP socket under TLS: closed directly, so a stuck TLS write can never block closing. */
    private val raw: Socket,
    private val hub: Hub,
    private val tls: SSLContext,
    private val unauthenticated: AtomicInteger,
) {
    val address: String = raw.inetAddress.hostAddress

    /** The laptop's network interface this device's connection comes in on (e.g. "wlan0"). */
    val localInterface: String? by lazy { runCatching { java.net.NetworkInterface.getByInetAddress(raw.localAddress)?.name }.getOrNull() }
    private val log = Log("client $address")
    private lateinit var writer: FrameWriter
    /** What waits to be sent, with when it was queued (video frames that wait mean a slow link). */
    private class Out(val msg: Message, val at: Long)
    private val queue = LinkedBlockingQueue<Out>()
    private val queuedVideoBytes = AtomicLong()
    private val awaitingKeyframe = ConcurrentHashMap.newKeySet<Int>()
    private val queuedDrawBytes = AtomicLong()
    /** Drawn windows whose frames were dropped: nothing more until a full repaint arrives. */
    private val awaitingFullDraw = ConcurrentHashMap.newKeySet<Int>()
    private val lastKeyRequest = ConcurrentHashMap<Int, Long>()
    private val counted = AtomicBoolean(true)
    @Volatile private var open = true

    /** SHA-256 of the device's public key, as presented in the TLS handshake. */
    var fingerprint = ""
        private set
    @Volatile private var lastTrustCheck = 0L

    val subscriptions: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    lateinit var hello: Message.ClientHello
        private set

    /** Preferred codec among those the client decodes (HEVC first: best quality per bit for text). */
    fun decodes(codec: VideoCodec): Boolean = codec in hello.codecs

    val preferredCodec: VideoCodec
        get() = listOf(VideoCodec.HEVC, VideoCodec.H264, VideoCodec.AV1).firstOrNull { it in hello.codecs } ?: VideoCodec.H264

    fun send(msg: Message) {
        if (!open) return
        if (msg is Message.VideoFrame) {
            if (msg.wid in awaitingKeyframe) {
                if (!msg.keyframe) return
                awaitingKeyframe -= msg.wid
            }
            if (queuedVideoBytes.get() > MAX_QUEUED_VIDEO && !msg.keyframe) {
                // The link cannot keep up: drop until the next keyframe instead of building latency.
                awaitingKeyframe += msg.wid
                hub.video.frameDelay(LinkRate.DROPPED)
                val now = System.currentTimeMillis()
                if (now - (lastKeyRequest[msg.wid] ?: 0) > 1000) {
                    lastKeyRequest[msg.wid] = now
                    hub.video.requestKeyframe(msg.wid)
                }
                return
            }
            queuedVideoBytes.addAndGet(msg.data.size.toLong())
        }
        if (msg is Message.DrawFrame) {
            // Frames build on each other: once one is dropped, the next usable one is a full repaint.
            if (msg.wid in awaitingFullDraw) {
                if (!msg.full) return
                awaitingFullDraw -= msg.wid
            }
            if (queuedDrawBytes.get() > MAX_QUEUED_DRAW && !msg.full) {
                awaitingFullDraw += msg.wid
                val now = System.currentTimeMillis()
                if (now - (lastKeyRequest[msg.wid] ?: 0) > 1000) {
                    lastKeyRequest[msg.wid] = now
                    hub.drawn.requestFull(msg.wid)
                }
                return
            }
            queuedDrawBytes.addAndGet(msg.data.size.toLong())
        }
        queue.add(Out(msg, System.nanoTime()))
    }

    fun run() {
        try {
            raw.tcpNoDelay = true
            // A small kernel buffer: when the link slows down, frames wait in our queue, where they
            // are seen (and dropped, and the bitrate lowered), not unseen in the kernel's.
            raw.sendBufferSize = SEND_BUFFER
            raw.soTimeout = 10_000
            val first = raw.getInputStream().read()
            if (first < 0) return
            if (!Tls.looksLikeTls(first)) {
                refuseOutdatedApp()
                return
            }
            val socket = Tls.serverSocket(tls, raw, byteArrayOf(first.toByte()).inputStream())
            socket.startHandshake()
            val peer = Tls.peerCertificate(socket)
            fingerprint = Identity.fingerprint(peer)
            writer = FrameWriter(socket.outputStream)
            val reader = FrameReader(socket.inputStream, PRE_AUTH_MAX_FRAME)
            val hello = reader.read()
            if (hello !is Message.ClientHello) {
                log.warn("expected ClientHello, got ${hello?.let { it::class.simpleName }}")
                return
            }
            if (hello.version != PROTOCOL_VERSION) {
                log.warn("rejected client: protocol ${hello.version}, host speaks $PROTOCOL_VERSION")
                val newer = if (hello.version < PROTOCOL_VERSION) "the app is older" else "connpositor-host is older"
                writer.write(Message.Error("The app and connpositor-host do not match ($newer; protocol ${hello.version} vs $PROTOCOL_VERSION). Install both from the same release."))
                return
            }
            // Trust comes only from the key proven in the handshake, never from anything the
            // device says about itself.
            if (hello.pair) {
                if (!hub.pairing.pair(hello.deviceName, address, fingerprint, peer.publicKey.encoded, reader, writer, raw)) {
                    Thread.sleep(300) // let the refusal reach the device before closing
                    return
                }
            } else if (!hub.trusted.contains(fingerprint)) {
                log.warn("refused '${hello.deviceName}': not paired (key ${Identity.shortFingerprint(fingerprint)})")
                writer.write(Message.NotPaired(hub.hostName()))
                Thread.sleep(300)
                return
            } else if (hub.refuseAfterDisconnect(fingerprint)) {
                writer.write(Message.Error("Disconnected on ${hub.hostName()}. Connect again when you need it."))
                Thread.sleep(300)
                return
            }
            if (counted.compareAndSet(true, false)) unauthenticated.decrementAndGet()
            reader.maxFrame = Wire.MAX_FRAME
            this.hello = hello
            raw.soTimeout = 0
            log.info("connected: ${hello.deviceName} ${hello.widthPx}x${hello.heightPx} codecs=${hello.codecs} maxDecoders=${hello.maxDecoders}${if (hello.drawn) " draws" else ""} (${socket.session.protocol})")
            thread(name = "writer-${hello.deviceName}", isDaemon = true) { writeLoop() }
            hub.clientConnected(this)
            while (open) {
                val msg = reader.read() ?: break
                try {
                    handle(msg)
                } catch (e: Exception) {
                    log.warn("error handling ${msg::class.simpleName}: $e")
                }
            }
        } catch (e: Exception) {
            if (open) log.info("connection ended: ${e.message}")
        } finally {
            if (counted.compareAndSet(true, false)) unauthenticated.decrementAndGet()
            close()
            if (::hello.isInitialized) {
                hub.clientGone(this)
                log.info("disconnected")
            }
        }
    }

    /**
     * A protocol-2 app talks plaintext: answer in its own framing so it shows "update the app"
     * instead of a connection error.
     */
    private fun refuseOutdatedApp() {
        log.warn("refused an app from before encryption (protocol 2 or older)")
        runCatching {
            FrameWriter(raw.getOutputStream()).write(
                Message.Error("This app is older than connpositor-host on the computer and cannot connect securely. Install the app from the same release."),
            )
            raw.shutdownOutput()
            // Read what it sent, so closing does not reset the connection before our answer arrives.
            raw.soTimeout = 2000
            val sink = ByteArray(4096)
            while (raw.getInputStream().read(sink) >= 0) Unit
        }
    }

    /** Drops the session when the device is unpaired on this computer (`connpositor-host unpair`). */
    private fun checkStillTrusted() {
        val now = System.currentTimeMillis()
        if (now - lastTrustCheck < 2000) return
        lastTrustCheck = now
        if (!hub.trusted.contains(fingerprint)) unpaired()
    }

    /** The device is no longer trusted: tell it and end the session. */
    fun unpaired() {
        if (!open) return
        log.info("'${hello.deviceName}' was unpaired on this computer; disconnecting")
        // Not on the caller's thread: the write waits while the link is stuck.
        thread(isDaemon = true) { runCatching { writer.write(Message.NotPaired(hub.hostName())) } }.join(1000)
        close()
    }

    private fun writeLoop() {
        try {
            while (open) {
                val out = queue.poll(1, TimeUnit.SECONDS) ?: continue
                val msg = out.msg
                if (msg is Message.VideoFrame) {
                    queuedVideoBytes.addAndGet(-msg.data.size.toLong())
                    hub.video.frameDelay((System.nanoTime() - out.at) / 1_000_000)
                }
                if (msg is Message.DrawFrame) queuedDrawBytes.addAndGet(-msg.data.size.toLong())
                writer.write(msg, flush = queue.isEmpty())
            }
        } catch (e: Exception) {
            if (open) log.info("write failed: ${e.message}")
            close()
        }
    }

    private fun handle(msg: Message) {
        when (msg) {
            is Message.Subscribe -> hub.subscribe(this, msg.wid)
            is Message.Unsubscribe -> hub.unsubscribe(this, msg.wid)
            is Message.WindowCommand -> hub.windowCommand(msg)
            is Message.RequestKeyframe ->
                if (hub.window(msg.wid)?.kind == dev.connpositor.protocol.WindowKind.DRAWN && hello.drawn) hub.drawn.requestFull(msg.wid)
                else hub.video.requestKeyframe(msg.wid)
            is Message.DrawFontRequest -> hub.files.workers.execute { hub.drawn.font(this, msg.path) }
            is Message.Pointer -> hub.input.pointer(msg)
            is Message.Touch -> hub.input.touch(msg)
            is Message.Pen -> hub.input.pen(msg)
            is Message.ScreenPointer -> hub.input.screenPointer(msg)
            // Attaching a USB device is input like any other: not in view-only mode.
            is Message.UsbShare -> if (hub.config.viewOnly) send(Message.UsbClosed(msg.id, "the computer is view-only")) else hub.usb.share(this, msg) { send(it) }
            is Message.UsbData -> hub.usb.data(this, msg)
            is Message.UsbClosed -> hub.usb.closed(this, msg.id)
            is Message.TrayActivate -> hub.files.workers.execute { hub.systemTray.activate(msg.key, msg.action) }
            is Message.TrayMenuRequest -> hub.files.workers.execute {
                send(Message.TrayMenu(msg.key, msg.parent, hub.systemTray.menu(msg.key, msg.parent)))
            }
            is Message.TrayMenuClick -> hub.files.workers.execute { hub.systemTray.click(msg.key, msg.id) }
            is Message.ShellAction -> hub.shell.action(msg.topic, msg.action, msg.json)
            is Message.AudioStream -> hub.files.workers.execute {
                // Silencing the laptop changes its audio setup: not in view-only mode.
                hub.audioStream.set(this, msg.on, msg.exclusive && !hub.config.viewOnly) { send(it) }
            }
            is Message.Unknown -> log.debug("skipped a message of unknown type ${msg.type} (a newer app)")
            is Message.Key -> hub.input.key(msg)
            is Message.Text -> hub.input.text(msg)
            is Message.TermInput -> hub.terms.input(msg.wid, msg.data)
            is Message.TermResize -> hub.terms.resize(msg.wid, msg.cols, msg.rows)
            is Message.NewTerminal -> hub.terms.newVirtual(this, msg.cols, msg.rows)
            is Message.FilesNavigate -> hub.files.navigate(msg.wid, msg.path)
            is Message.FilesOpen -> hub.files.open(msg.path)
            is Message.ThumbRequest -> hub.files.thumbnail(this, msg.path, msg.size)
            is Message.IconRequest -> hub.files.icon(this, msg.name, msg.size)
            is Message.FontRequest -> hub.terms.font(this, msg.family)
            is Message.Ping -> {
                send(Message.Pong(msg.timestampUs))
                checkStillTrusted()
            }
            is Message.SetDesktop -> hub.setDesktop(msg.index)
            is Message.AppsRequest -> hub.files.workers.execute {
                send(Message.Apps(Applications.launcherList(), runCatching { PlasmaPanel.launcherFavorites() }.getOrDefault(emptyList())))
            }
            is Message.Launch -> hub.files.workers.execute { hub.launch(msg.appId) }
            is Message.ShowDesktop -> hub.toggleShowDesktop()
            is Message.LauncherMenu -> hub.files.workers.execute { hub.launcherMenu() }
            is Message.ClientLog -> log.info("tablet: ${msg.text.take(400).replace('\n', ' ')}")
            is Message.GlobalKey -> hub.input.globalKey(msg.code, msg.down)
            is Message.Gamepad -> hub.input.gamepad(msg)
            is Message.InvokeShortcut -> hub.files.workers.execute { hub.invokeShortcut(msg.component, msg.name) }
            // One at a time and in order: a paste after a set must see the new clipboard.
            is Message.ClipboardRequest -> hub.clipboardQueue.execute { hub.clipboardRequest(this, msg.copyFirst) }
            is Message.ClipboardSet -> hub.clipboardQueue.execute { hub.clipboardSet(msg.text, msg.paste) }
            else -> log.warn("unexpected ${msg::class.simpleName}")
        }
    }

    fun close() {
        if (!open) return
        open = false
        runCatching { raw.close() }
    }

    companion object {
        /** Roughly 300 ms of a 30 Mbps stream. */
        const val MAX_QUEUED_VIDEO = 1_200_000L
        const val SEND_BUFFER = 256 * 1024

        /** Drawn frames are small, except for new images; beyond this the link is behind. */
        const val MAX_QUEUED_DRAW = 6_000_000L
    }
}
