package dev.connpositor.client

import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.connpositor.protocol.AnyCertificate
import dev.connpositor.protocol.FrameReader
import dev.connpositor.protocol.FrameWriter
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.PairingCode
import dev.connpositor.protocol.PinnedCertificate
import dev.connpositor.protocol.Tls
import dev.connpositor.protocol.PROTOCOL_VERSION
import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.VideoCodec
import dev.connpositor.protocol.WindowInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Where to connect. [pinned]: the key of a paired computer (anything else is refused in the TLS
 * handshake). [pair]: pair on this connection (the host's key is then checked by the code the
 * user compares, and pinned afterwards).
 */
data class ConnectParams(
    val host: String,
    val port: Int,
    val pinned: String?,
    val pair: Boolean = pinned == null,
    val name: String = host,
)

/** Why a connection ended for good (what the connect screen offers to do about it). */
enum class FailReason { OTHER, NOT_PAIRED, KEY_CHANGED, PAIRING }

sealed interface ConnState {
    data object Idle : ConnState
    data class Connecting(val params: ConnectParams) : ConnState
    /**
     * Pairing with [hostName]: [code] once both nonces are exchanged; [hostAccepted] once the
     * person at the computer decided; [confirmed] once the user here said the codes match.
     */
    data class Pairing(val hostName: String, val code: String?, val hostAccepted: Boolean, val confirmed: Boolean) : ConnState
    data class Connected(val hostName: String) : ConnState
    /**
     * [lost]: the connection had been up (network dropped, laptop asleep, host restarted), so it is
     * worth reconnecting automatically. [fatal]: the host refused us (not paired, other protocol
     * version, a different key); retrying will not help.
     */
    data class Failed(
        val message: String,
        val lost: Boolean = false,
        val fatal: Boolean = false,
        val reason: FailReason = FailReason.OTHER,
    ) : ConnState
}

/** Receives content for one window. Called on the connection's reader thread unless noted. */
interface WindowSink {
    fun onVideoStarted(m: Message.VideoStarted) {}
    fun onVideoFrame(m: Message.VideoFrame) {}
    fun onVideoStopped(m: Message.VideoStopped) {}
    fun onTermAttached(m: Message.TermAttached) {}
    fun onTermOutput(m: Message.TermOutput) {}
    fun onTermClosed(m: Message.TermClosed) {}
    fun onFilesListing(m: Message.FilesListing) {}
    fun onWebOpen(m: Message.WebOpen) {}
    fun onDrawFrame(m: Message.DrawFrame) {}
}

/** TLS connection to a Connpositor host. */
class HostConnection(
    val params: ConnectParams,
    /** This device's key (null: a throwaway one, for tests that never connect). */
    private val identity: Identity?,
    private val deviceName: String,
    private val widthPx: Int,
    private val heightPx: Int,
    private val density: Float,
    private val codecs: List<VideoCodec>,
    private val maxDecoders: Int,
) {
    private val main = Handler(Looper.getMainLooper())
    private val outbox = LinkedBlockingQueue<Message>()
    private val sinks = ConcurrentHashMap<Int, CopyOnWriteArrayList<WindowSink>>()
    /** The TCP socket under TLS: closed directly, so a stuck TLS write can never block closing. */
    @Volatile private var socket: Socket? = null
    @Volatile private var closed = false

    /** The host's key as presented in the handshake (saved as the pin after pairing). */
    @Volatile var hostFingerprint: String? = null
        private set

    // Pairing exchange (see PairingCode): our nonce, the host's commitment, and both decisions.
    private val clientNonce = PairingCode.nonce()
    @Volatile private var commitment: ByteArray? = null
    @Volatile private var hostKey: ByteArray? = null
    @Volatile private var pairingHostName = params.name
    @Volatile private var pairingCode: String? = null
    @Volatile private var hostAccepted = false
    @Volatile private var confirmed = false

    /** Pings only once the session is up (the host reads nothing else while pairing). */
    @Volatile private var sessionUp = false

    val state = MutableStateFlow<ConnState>(ConnState.Connecting(params))
    private val _windows = MutableStateFlow<Map<Int, WindowInfo>>(emptyMap())
    val windows: StateFlow<Map<Int, WindowInfo>> = _windows
    val screen = MutableStateFlow(Rect(0, 0, 1920, 1080))
    /** The host's virtual desktops and the current one. */
    val desktops = MutableStateFlow(Message.Desktops(-1, emptyList()))
    /** The host's Plasma panel (pinned launchers, clock settings). */
    val panel = MutableStateFlow<Message.Panel?>(null)
    /** The host's desktop wallpaper (drawn behind the windows). */
    val wallpaper = MutableStateFlow<android.graphics.Bitmap?>(null)
    /** Installed applications of the host (loaded when the launcher opens). */
    val apps = MutableStateFlow<List<dev.connpositor.protocol.AppEntry>>(emptyList())
    /** Ids of the favorites of the host's launcher (Kickoff), in their order. */
    val favorites = MutableStateFlow<List<String>>(emptyList())
    /** The shell parts drawn here (tray widgets, media, notifications…): topic → its JSON object. */
    val shell = MutableStateFlow<Map<String, Map<String, Any?>>>(emptyMap())

    /** An action on a shell part (see [shell]); [args] becomes its JSON object. */
    fun shellAction(topic: String, action: String, args: Map<String, Any?> = emptyMap()) {
        send(Message.ShellAction(topic, action, dev.connpositor.protocol.Json.write(args)))
    }

    /** The applications' tray icons on the host. */
    val tray = MutableStateFlow<List<dev.connpositor.protocol.TrayItemInfo>>(emptyList())
    /** The latest menu entries per (tray item, parent entry), as the host sent them. */
    val trayMenus = MutableStateFlow<Map<Pair<String, Int>, List<dev.connpositor.protocol.TrayMenuEntry>>>(emptyMap())
    val rttMs = MutableStateFlow(0f)
    val assets = AssetCache(this)

    /** The laptop's virtual game controller (on-screen and physical controllers feed it). */
    val gamepad by lazy { GamepadState(this) }

    /** The laptop's clipboard history, newest first, as last fetched. */
    val clipboard = MutableStateFlow<List<String>>(emptyList())

    /** Text the laptop copied for a sidebar "Copy" (to put on this device's clipboard). */
    val clipboardCopied = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 4)

    /** The text last exchanged between the two clipboards (decides what "Paste" pastes). */
    @Volatile var lastSyncedClip: String? = null

    /**
     * Sticky modifiers from the sidebar (evdev codes), held on the laptop's virtual keyboard until
     * the next key, click or typed text has gone out.
     */
    val stickyModifiers = MutableStateFlow<Set<Int>>(emptySet())

    fun start() {
        thread(name = "connpositor-net", isDaemon = true) { run() }
    }

    /** Tests: handles [m] as if the host had sent it (no network needed). */
    @androidx.annotation.VisibleForTesting
    internal fun receive(m: Message) = dispatch(m)

    /** Tests: the messages queued for the host since the last call (taken off the queue). */
    @androidx.annotation.VisibleForTesting
    internal fun takeSent(): List<Message> = buildList { while (true) add(outbox.poll() ?: break) }

    /** Gets the host's USB messages (see UsbShares), on the connection's thread. */
    @Volatile var usbListener: ((Message) -> Unit)? = null

    /** Runs [block] on the main thread. */
    fun post(block: () -> Unit) {
        main.post(block)
    }

    fun send(msg: Message) {
        if (closed) return
        // Alt+Tab is handled here (TaskSwitcher); it may hold a key back or send two messages.
        for (m in switcher.process(msg)) sendNow(m)
    }

    /** The app's own Alt+Tab (see [TaskSwitcher]); shown by [TaskSwitcherOverlay]. */
    val switcher: TaskSwitcher by lazy { TaskSwitcher({ _windows.value.values }, { it in pressedKeys }) }

    private fun sendNow(msg: Message) {
        val sticky = stickyModifiers.value
        // Native terminals get bytes, not keys: Ctrl/Alt become control characters / ESC prefixes.
        val m = if (sticky.isNotEmpty() && msg is Message.TermInput) withModifiers(msg, sticky) else msg
        when (m) {
            is Message.Key -> if (m.down) pressedKeys.add(m.code) else pressedKeys.remove(m.code)
            is Message.GlobalKey -> if (m.down) pressedKeys.add(m.code) else pressedKeys.remove(m.code)
            else -> {}
        }
        outbox.add(m)
        if (sticky.isNotEmpty() && endsChord(m)) releaseStickyModifiers()
    }

    /** Keys this device pressed on the laptop and has not released yet (evdev codes). */
    private val pressedKeys: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Releases [code] on the laptop if this device pressed it there: for a key release that no view
     * took because the view that got the press went away in between (Meta+1 switched the laptop to
     * another desktop, the window closed). Otherwise the key would stay held on the laptop, and its
     * auto-repeat would fire the shortcut again and again.
     */
    fun releaseKey(code: Int) {
        // Alt's release from a video window comes this way (no view takes a bare modifier's
        // release): the switcher must see it, to switch, or the laptop to get a held-back Alt.
        if (switcher.wants(code)) return send(Message.GlobalKey(code, false))
        if (pressedKeys.remove(code)) outbox.add(Message.GlobalKey(code, false))
    }

    /** Releases every key this device holds on the laptop (the app lost the keyboard). */
    fun releaseAllKeys() {
        switcher.reset()
        pressedKeys.toList().forEach { releaseKey(it) }
    }

    fun toggleStickyModifier(code: Int) {
        val s = stickyModifiers.value
        if (code in s) {
            outbox.add(Message.GlobalKey(code, false))
            stickyModifiers.value = s - code
        } else {
            outbox.add(Message.GlobalKey(code, true))
            stickyModifiers.value = s + code
        }
    }

    fun releaseStickyModifiers() {
        val s = stickyModifiers.value
        if (s.isEmpty()) return
        stickyModifiers.value = emptySet()
        s.forEach { outbox.add(Message.GlobalKey(it, false)) }
    }

    private fun endsChord(m: Message): Boolean = when (m) {
        is Message.Key -> !m.down && m.code !in KeyNames.MODIFIERS
        is Message.GlobalKey -> !m.down && m.code !in KeyNames.MODIFIERS
        is Message.Text, is Message.TermInput -> true
        is Message.Pointer -> m.action == dev.connpositor.protocol.PointerAction.UP
        else -> false
    }

    private fun withModifiers(m: Message.TermInput, sticky: Set<Int>): Message.TermInput {
        var data = m.data
        if (KeyNames.CTRL in sticky && data.size == 1) {
            val c = data[0].toInt().toChar()
            val ctrl = when (c) {
                in 'a'..'z' -> c - 'a' + 1
                in 'A'..'Z' -> c - 'A' + 1
                '@', ' ' -> 0
                '[' -> 27; '\\' -> 28; ']' -> 29; '^' -> 30; '_' -> 31; '?' -> 127
                else -> -1
            }
            if (ctrl >= 0) data = byteArrayOf(ctrl.toByte())
        }
        if (KeyNames.ALT in sticky) data = byteArrayOf(27) + data
        return Message.TermInput(m.wid, data)
    }

    fun addSink(wid: Int, sink: WindowSink) {
        sinks.getOrPut(wid) { CopyOnWriteArrayList() }.add(sink)
    }

    fun removeSink(wid: Int, sink: WindowSink) {
        sinks[wid]?.remove(sink)
    }

    /** Whether the laptop's sound plays here (and only here); asked for again on every reconnect. */
    val audio = MutableStateFlow(false to false)
    @Volatile private var audioPlayer: AudioPlayer? = null

    fun playAudio(on: Boolean, onlyHere: Boolean) {
        audio.value = on to onlyHere
        send(Message.AudioStream(on, onlyHere))
        if (!on) {
            audioPlayer?.release()
            audioPlayer = null
        }
    }

    fun close() {
        audioPlayer?.release()
        audioPlayer = null
        closed = true
        runCatching { socket?.close() }
        outbox.add(Message.Ping(0)) // wake the writer
    }

    /** The user compared the codes: [accepted] = they match. */
    fun confirmPairing(accepted: Boolean) {
        if (!accepted) {
            outbox.add(Message.PairConfirm(false))
            fail("Pairing cancelled", fatal = true, reason = FailReason.PAIRING)
            return
        }
        confirmed = true
        // Sent once the computer has accepted too (the host waits for exactly one answer).
        if (hostAccepted) outbox.add(Message.PairConfirm(true))
        publishPairing()
    }

    private fun publishPairing() {
        state.value = ConnState.Pairing(pairingHostName, pairingCode, hostAccepted, confirmed)
    }

    private fun run() {
        val pin = params.pinned?.let { PinnedCertificate(it) }
        try {
            val raw = Socket()
            socket = raw
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(params.host, params.port), 5000)
            // The host answers our pings (every 2 s), so 15 s of silence means the link is dead (a
            // sleeping laptop or a lost Wi-Fi never closes the socket by itself). Not much shorter:
            // an overloaded device can stall for seconds (an emulator froze for 21 s). While
            // pairing, the host waits for a person: no pings then, and a longer timeout.
            raw.soTimeout = if (params.pair) 150_000 else 15_000
            val id = identity ?: Identity.generate("Connpositor test")
            val s = Tls.clientSocket(Tls.context(id, pin ?: AnyCertificate()), raw, params.host, params.port)
            try {
                s.startHandshake()
            } catch (e: javax.net.ssl.SSLException) {
                if (pin?.mismatch != null) {
                    fail(
                        "${params.name} presented a different key than when you paired. If connpositor-host was reinstalled " +
                            "there (or its ~/.config/connpositor was deleted), forget it here and pair again. Otherwise someone " +
                            "may be intercepting the connection.",
                        fatal = true, reason = FailReason.KEY_CHANGED,
                    )
                } else if (!closed) {
                    fail("Secure connection to ${params.host}:${params.port} failed (${e.message}). Is connpositor-host on the computer from the same release as this app?")
                }
                return
            }
            val hostCert = Tls.peerCertificate(s)
            hostKey = hostCert.publicKey.encoded
            hostFingerprint = Identity.fingerprint(hostCert)
            val writer = FrameWriter(s.getOutputStream())
            val reader = FrameReader(s.getInputStream())
            writer.write(
                Message.ClientHello(
                    PROTOCOL_VERSION, params.pair, deviceName, widthPx, heightPx, density, codecs, maxDecoders,
                    minW, minH, limits.maxWidth, limits.maxHeight, limits.maxPixels, limits.align,
                    // Drawn windows need Canvas.drawGlyphs (Android 12); older devices get them as video.
                    drawn = android.os.Build.VERSION.SDK_INT >= 31,
                ),
            )
            thread(name = "connpositor-writer", isDaemon = true) {
                try {
                    var lastPing = 0L
                    while (!closed) {
                        // A ping at least every 2 s, also while input keeps the queue busy.
                        val now = System.nanoTime() / 1000
                        if (sessionUp && now - lastPing >= 2_000_000) {
                            lastPing = now
                            writer.write(Message.Ping(now), flush = outbox.isEmpty())
                        }
                        val m = outbox.poll(500, TimeUnit.MILLISECONDS) ?: continue
                        if (closed) break
                        writer.write(m, flush = outbox.isEmpty())
                    }
                } catch (e: Exception) {
                    if (!closed) {
                        Log.w(TAG, "write failed", e)
                        fail("Connection lost (${e.message ?: e.javaClass.simpleName})")
                    }
                }
            }
            while (!closed) {
                val m = reader.read() ?: break
                dispatch(m)
            }
            if (!closed) fail("Host closed the connection")
        } catch (e: java.net.SocketTimeoutException) {
            if (!closed) fail(if (state.value is ConnState.Pairing) "Pairing timed out" else "No answer from the host for 15 s")
        } catch (e: java.net.ConnectException) {
            if (!closed) fail("Cannot reach ${params.host}:${params.port} — is connpositor-host running, and are both on the same network? (${e.message})")
        } catch (e: java.net.UnknownHostException) {
            if (!closed) fail("Unknown host '${params.host}'")
        } catch (e: Exception) {
            if (!closed) fail(e.message ?: e.toString())
        }
    }

    private val minW get() = VideoDecoder.minimumSize(codecs).first
    private val minH get() = VideoDecoder.minimumSize(codecs).second
    private val limits by lazy { VideoDecoder.sizeLimits(codecs) }

    private fun fail(message: String, fatal: Boolean = false, reason: FailReason = FailReason.OTHER) {
        Log.w(TAG, "connection failed: $message")
        val current = state.value
        if (current !is ConnState.Failed) {
            state.value = ConnState.Failed(message, lost = current is ConnState.Connected, fatal = fatal, reason = reason)
        }
        closed = true
        runCatching { socket?.close() }
    }

    private fun dispatch(m: Message) {
        when (m) {
            is Message.Hello -> {
                // While pairing, only a host that went through the whole exchange may start the
                // session: a fake one that skips it must not get its key pinned.
                if (params.pair && !(confirmed && hostAccepted)) {
                    fail("The computer did not complete pairing", fatal = true, reason = FailReason.PAIRING)
                    return
                }
                screen.value = m.screen
                socket?.soTimeout = 15_000
                sessionUp = true
                state.value = ConnState.Connected(m.hostName)
                if (audio.value.first) send(Message.AudioStream(true, audio.value.second))
                val l = limits
                send(Message.ClientLog("decoder limits: ${codecs.joinToString { it.name }} min ${minW}x$minH, max ${l.maxWidth}x${l.maxHeight} / ${l.maxPixels / 1000} kpx, align ${l.align}"))
            }
            is Message.NotPaired -> fail(
                "${m.hostName} does not know this device (it was unpaired there, or this app was reinstalled). Pair again.",
                fatal = true, reason = FailReason.NOT_PAIRED,
            )
            is Message.PairCommit -> {
                if (!params.pair || commitment != null) return
                commitment = m.commitment
                pairingHostName = m.hostName.ifBlank { params.name }
                publishPairing()
                outbox.add(Message.PairNonce(clientNonce))
            }
            is Message.PairReveal -> {
                val c = commitment
                val key = hostKey
                if (c == null || key == null || !PairingCode.verify(c, m.nonce)) {
                    fail("The computer broke the pairing protocol", fatal = true, reason = FailReason.PAIRING)
                    return
                }
                val id = identity ?: return
                pairingCode = PairingCode.display(PairingCode.code(key, id.publicKeyBytes, clientNonce, m.nonce))
                publishPairing()
            }
            is Message.PairResult -> {
                if (!m.accepted) {
                    fail(m.message.ifBlank { "Pairing was refused" }, fatal = true, reason = FailReason.PAIRING)
                    return
                }
                if (pairingCode == null) return // an "accept" before any code is meaningless
                hostAccepted = true
                if (confirmed) outbox.add(Message.PairConfirm(true))
                publishPairing()
            }
            is Message.WindowUpsert -> {
                val info = m.info
                main.post {
                    _windows.value = _windows.value + (info.wid to info)
                    switcher.windowsChanged(_windows.value.values)
                }
            }
            is Message.WindowRemoved -> main.post {
                _windows.value = _windows.value - m.wid
                switcher.windowsChanged(_windows.value.values)
            }
            is Message.Error -> {
                Log.w(TAG, "host error: ${m.message}")
                if (state.value !is ConnState.Connected) fail(m.message, fatal = true)
            }
            is Message.Pong -> rttMs.value = (System.nanoTime() / 1000 - m.timestampUs) / 1000f
            is Message.VideoStarted -> sinks[m.wid]?.forEach { it.onVideoStarted(m) }
            is Message.VideoFrame -> sinks[m.wid]?.forEach { it.onVideoFrame(m) }
            is Message.VideoStopped -> sinks[m.wid]?.forEach { it.onVideoStopped(m) }
            is Message.TermAttached -> sinks[m.wid]?.forEach { it.onTermAttached(m) }
            is Message.TermOutput -> sinks[m.wid]?.forEach { it.onTermOutput(m) }
            is Message.TermClosed -> sinks[m.wid]?.forEach { it.onTermClosed(m) }
            is Message.FilesListing -> sinks[m.wid]?.forEach { it.onFilesListing(m) }
            is Message.WebOpen -> sinks[m.wid]?.forEach { it.onWebOpen(m) }
            is Message.DrawFrame -> sinks[m.wid]?.forEach { it.onDrawFrame(m) }
            is Message.DrawFont -> assets.onDrawFont(m)
            is Message.Icon -> assets.onIcon(m)
            is Message.Thumbnail -> assets.onThumbnail(m)
            is Message.Font -> assets.onFont(m)
            is Message.Desktops -> desktops.value = m
            is Message.UsbData, is Message.UsbStatus, is Message.UsbClosed -> usbListener?.invoke(m)
            is Message.Panel -> panel.value = m
            is Message.Tray -> tray.value = m.items
            is Message.AudioFormat -> {
                audioPlayer?.release()
                audioPlayer = if (audio.value.first) runCatching { AudioPlayer(m.sampleRate, m.channels) }.getOrNull() else null
            }
            is Message.AudioData -> audioPlayer?.write(m.data)
            is Message.ShellUpdate -> runCatching { dev.connpositor.protocol.Json.parse(m.json) as? Map<*, *> }.getOrNull()?.let { obj ->
                @Suppress("UNCHECKED_CAST")
                shell.value = shell.value + (m.topic to (obj as Map<String, Any?>))
                if (m.topic == "theme") main.post { BreezeDark.apply(obj) }
            }
            is Message.Unknown -> Log.d(TAG, "skipped a message of unknown type ${m.type} (a newer host)")
            is Message.TrayMenu -> trayMenus.value = trayMenus.value + ((m.key to m.parent) to m.entries)
            is Message.Apps -> {
                apps.value = m.apps
                favorites.value = m.favorites
            }
            is Message.ClipboardHistory -> {
                clipboard.value = m.items
                if (m.copied) m.items.firstOrNull()?.let { clipboardCopied.tryEmit(it) }
            }
            is Message.Wallpaper -> wallpaper.value = runCatching {
                android.graphics.BitmapFactory.decodeByteArray(m.data, 0, m.data.size)
            }.getOrNull()
            else -> Log.d(TAG, "ignored ${m::class.simpleName}")
        }
    }

    companion object {
        const val TAG = "Connpositor"
    }
}
