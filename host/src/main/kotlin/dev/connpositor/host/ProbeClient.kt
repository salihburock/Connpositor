package dev.connpositor.host

import dev.connpositor.protocol.AnyCertificate
import dev.connpositor.protocol.FrameReader
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.PairingCode
import dev.connpositor.protocol.PinnedCertificate
import dev.connpositor.protocol.Tls
import dev.connpositor.protocol.FrameWriter
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.PROTOCOL_VERSION
import dev.connpositor.protocol.VideoCodec
import dev.connpositor.protocol.WindowInfo
import dev.connpositor.protocol.WindowKind
import java.io.File
import java.io.FileOutputStream
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Command-line client for exercising a running host without a tablet.
 *
 *   probe-client [host] [port] [--video=<title substring>] [--term] [--files=<title substring>]
 *                [--mirror=<title>] [--text=<title> [--expect=<text>] [--type]] [--click=<title>]
 *                [--out=<dir>] [--codec=h264|hevc|av1] [--max-video=WxH]
 *                [--drawn=<title substring, #wid or @popup> [--seconds=3]] [--pair | --stranger]
 *
 * The probe has its own key (`probe.key` next to the host's). It runs as the same user as the
 * host, so it adds itself to the paired devices; `--pair` goes through real pairing instead
 * (prints the code and confirms it; accept the notification), `--stranger` connects with a
 * throwaway key and no pairing (the host must refuse it).
 */
fun main(args: Array<String>) {
    val positional = args.filter { !it.startsWith("--") }
    val opts = args.filter { it.startsWith("--") }.associate {
        val kv = it.removePrefix("--").split('=', limit = 2)
        kv[0] to kv.getOrElse(1) { "true" }
    }
    val host = positional.getOrElse(0) { "127.0.0.1" }
    val port = positional.getOrElse(1) { "47700" }.toInt()
    val outDir = File(opts["out"] ?: ".").apply { mkdirs() }
    val codec = VideoCodec.valueOf((opts["codec"] ?: "hevc").uppercase())
    val pair = opts.containsKey("pair")
    val identity = if (opts.containsKey("stranger")) Identity.generate("stranger")
    else Identity.loadOrCreate(Config.dir.toFile(), "probe", "connpositor-probe")
    if (!pair && !opts.containsKey("stranger") && !Config.trustedDevices().contains(identity.fingerprint)) {
        Config.trustedDevices().add(identity.fingerprint, "connpositor-probe (this computer)")
    }
    // On this computer the host's own certificate is at hand: pin it like a paired device would.
    val hostCert = Config.dir.resolve("host.crt").toFile()
    val trust = if (hostCert.isFile && host in setOf("127.0.0.1", "localhost", "::1") && !pair) {
        PinnedCertificate(Identity.load(Config.dir.resolve("host.key").toFile(), hostCert).fingerprint)
    } else AnyCertificate()

    val raw = Socket(host, port).apply { tcpNoDelay = true }
    val socket = Tls.clientSocket(Tls.context(identity, trust), raw, host, port)
    socket.startHandshake()
    println("tls: ${socket.session.protocol}, host key ${Identity.shortFingerprint(Identity.fingerprint(Tls.peerCertificate(socket)))}")
    val writer = FrameWriter(socket.getOutputStream())
    val reader = FrameReader(socket.getInputStream())
    val inbox = LinkedBlockingQueue<Message>()
    val windows = ConcurrentHashMap<Int, WindowInfo>()
    thread(isDaemon = true) {
        try {
            while (true) {
                val m = reader.read() ?: break
                if (m is Message.WindowUpsert) windows[m.info.wid] = m.info
                if (m is Message.WindowRemoved) windows.remove(m.wid)
                inbox.add(m)
            }
        } catch (_: Exception) {
        }
        inbox.add(Message.Error("disconnected"))
    }

    fun expect(timeoutMs: Long, pred: (Message) -> Boolean): Message? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return null
            val m = inbox.poll(left, TimeUnit.MILLISECONDS) ?: return null
            if (pred(m)) return m
        }
    }

    // --max-video=WxH acts like a tablet whose decoder stops at that size (the host scales down).
    val (maxW, maxH) = opts["max-video"]?.split('x')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 2 }
        ?.let { it[0] to it[1] } ?: (0 to 0)
    writer.write(
        Message.ClientHello(
            PROTOCOL_VERSION, pair, "probe", 2560, 1600, 1f, listOf(codec), 8,
            maxVideoWidth = maxW, maxVideoHeight = maxH, videoAlign = if (maxW > 0) 16 else 2,
            drawn = opts.containsKey("drawn"),
        ),
    )
    if (pair) {
        val commit = expect(5000) { it is Message.PairCommit || it is Message.PairResult }
        if (commit !is Message.PairCommit) { println("pairing refused: $commit"); exitProcess(1) }
        val nonce = PairingCode.nonce()
        writer.write(Message.PairNonce(nonce))
        val reveal = expect(5000) { it is Message.PairReveal } as? Message.PairReveal
        if (reveal == null || !PairingCode.verify(commit.commitment, reveal.nonce)) { println("pairing: bad reveal"); exitProcess(1) }
        val code = PairingCode.code(Tls.peerCertificate(socket).publicKey.encoded, identity.publicKeyBytes, nonce, reveal.nonce)
        println("pairing with ${commit.hostName}: code ${PairingCode.display(code)} — accept on the computer if it shows the same")
        val result = expect(PairingService.TIMEOUT_MS + 5000) { it is Message.PairResult } as? Message.PairResult
        println("pairing result: $result")
        if (result?.accepted != true) exitProcess(1)
        writer.write(Message.PairConfirm(true))
    }
    val hello = expect(5000) { it is Message.Hello || it is Message.Error || it is Message.NotPaired }
    println("hello: $hello")
    if (hello !is Message.Hello) exitProcess(1)
    Thread.sleep(500)
    println("windows: ${windows.size}")
    windows.values.sortedBy { it.stack }.forEach { println("  #${it.wid} ${it.kind} ${it.appClass} '${it.title}' ${it.client}") }

    // A drawn window (Qt plugin): its recorded frames for 3 s, the first one saved for inspection.
    opts["drawn"]?.let { needle ->
        val byId = needle.removePrefix("#").toIntOrNull()?.takeIf { needle.startsWith("#") }
        // "@popup": the top-most open menu or tooltip.
        val w = if (needle == "@popup") windows.values.filter { it.layer == WindowInfo.LAYER_POPUP }.maxByOrNull { it.stack }
            else windows.values.firstOrNull { if (byId != null) it.wid == byId else it.title.contains(needle) }
        if (w == null) {
            println("no window matching '$needle'")
        } else {
            println("== drawn #${w.wid} '${w.title}' (kind ${w.kind})")
            writer.write(Message.Subscribe(w.wid))
            var frames = 0
            var full = 0
            var bytes = 0L
            val end = System.currentTimeMillis() + (opts["seconds"]?.toLongOrNull() ?: 3) * 1000
            while (System.currentTimeMillis() < end) {
                val m = expect(end - System.currentTimeMillis()) { it is Message.DrawFrame && it.wid == w.wid } as? Message.DrawFrame ?: break
                File(outDir, "drawn-${w.wid}-$frames.bin").writeBytes(m.data)
                val b = java.nio.ByteBuffer.wrap(m.data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                println("  frame $frames: ${b.getInt(1)}x${b.getInt(5)}${if (m.full) " full" else ""}, ${m.data.size} bytes")
                frames++
                if (m.full) full++
                bytes += m.data.size
            }
            println("drawn frames: $frames ($full full), ${bytes / 1024} KiB")
            writer.write(Message.Unsubscribe(w.wid))
        }
    }

    opts["video"]?.let { needle ->
        // "#12" picks window 12; anything else is a title substring.
        val byId = needle.removePrefix("#").toIntOrNull()?.takeIf { needle.startsWith("#") }
        val w = windows.values.firstOrNull { if (byId != null) it.wid == byId else it.title.contains(needle) }
            ?: run { println("no window matching '$needle'"); null }
        if (w != null) {
            println("== video #${w.wid} '${w.title}' (kind ${w.kind})")
            writer.write(Message.Subscribe(w.wid))
            val file = File(outDir, "probe-${w.wid}.${codec.name.lowercase()}")
            FileOutputStream(file).use { fos ->
                var frames = 0
                var keys = 0
                var bytes = 0L
                val end = System.currentTimeMillis() + 3000
                while (System.currentTimeMillis() < end) {
                    when (val m = expect(end - System.currentTimeMillis()) { it is Message.VideoFrame || it is Message.VideoStarted || it is Message.VideoStopped }) {
                        is Message.VideoStarted -> println("started: ${m.codec} ${m.width}x${m.height} (window part ${m.contentWidth}x${m.contentHeight})")
                        is Message.VideoFrame -> { frames++; if (m.keyframe) keys++; bytes += m.data.size; fos.write(m.data) }
                        is Message.VideoStopped -> println("stopped: ${m.reason}")
                        else -> {}
                    }
                }
                println("frames=$frames keyframes=$keys bytes=$bytes -> $file")
            }
            writer.write(Message.Unsubscribe(w.wid))
        }
    }

    if (opts.containsKey("clipboard")) {
        // Reads Plasma's clipboard history; prints sizes only (the clipboard may hold secrets).
        writer.write(Message.ClipboardRequest(copyFirst = false))
        val h = expect(5000) { it is Message.ClipboardHistory } as? Message.ClipboardHistory
        if (h == null) println("clipboard: no answer") else
            println("clipboard: ${h.items.size} items, lengths ${h.items.take(5).map { it.length }}, copied=${h.copied}")
    }

    if (opts.containsKey("gamepad")) {
        // The host's virtual Xbox 360 controller: press A + push the left stick, then let go.
        writer.write(Message.Gamepad(dev.connpositor.protocol.GamepadButtons.A, -1f, 0f, 0f, 0f, 0f, 1f))
        Thread.sleep(600)
        writer.write(Message.Gamepad(0, 0f, 0f, 0f, 0f, 0f, 0f))
        Thread.sleep(400)
        println("gamepad: sent")
    }

    if (opts.containsKey("term")) {
        println("== virtual terminal")
        writer.write(Message.NewTerminal(100, 30))
        val added = expect(5000) { it is Message.WindowUpsert && it.info.virtual && it.info.kind == WindowKind.TERMINAL } as? Message.WindowUpsert
        if (added == null) println("no virtual terminal window") else {
            val wid = added.info.wid
            println("window #$wid '${added.info.title}'")
            writer.write(Message.Subscribe(wid))
            writer.write(Message.TermResize(wid, 100, 30))
            val att = expect(5000) { it is Message.TermAttached } as? Message.TermAttached
            println("attached: ${att?.cols}x${att?.rows} font=${att?.style?.fontFamily} ${att?.style?.fontSizePt} opacity=${att?.style?.opacity}")
            Thread.sleep(800)
            writer.write(Message.TermInput(wid, "echo connpositor-\$((40+2))\r".toByteArray()))
            val sb = StringBuilder()
            val end = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < end && !sb.contains("connpositor-42")) {
                val m = expect(end - System.currentTimeMillis()) { it is Message.TermOutput } as? Message.TermOutput ?: break
                sb.append(String(m.data))
            }
            println("terminal echo ok: ${sb.contains("connpositor-42")}")
            writer.write(Message.FontRequest(att?.style?.fontFamily ?: "monospace"))
            val font = expect(5000) { it is Message.Font } as? Message.Font
            println("font: ${font?.family} ${font?.data?.size} bytes")
            writer.write(Message.WindowCommand(wid, dev.connpositor.protocol.WindowAction.CLOSE))
            val removed = expect(5000) { it is Message.WindowRemoved && it.wid == wid }
            println("closed: ${removed != null}")
        }
    }

    opts["click"]?.let { needle ->
        val w = windows.values.firstOrNull { it.kind == WindowKind.VIDEO && it.title.contains(needle) }
        if (w == null) println("no video window matching '$needle'") else {
            println("== click #${w.wid} '${w.title}' at its centre")
            writer.write(Message.Pointer(w.wid, dev.connpositor.protocol.PointerAction.MOVE, 0.5f, 0.5f))
            writer.write(Message.Pointer(w.wid, dev.connpositor.protocol.PointerAction.DOWN, 0.5f, 0.5f, 0x110))
            writer.write(Message.Pointer(w.wid, dev.connpositor.protocol.PointerAction.UP, 0.5f, 0.5f, 0x110))
            val active = expect(3000) { it is Message.WindowUpsert && it.info.wid == w.wid && it.info.active }
            println("window became active: ${active != null}")
        }
    }

    opts["mirror"]?.let { needle ->
        val w = windows.values.firstOrNull { it.kind == WindowKind.TERMINAL && it.title.contains(needle) }
        if (w == null) println("no terminal window matching '$needle'") else {
            println("== mirror #${w.wid} '${w.title}'")
            writer.write(Message.Subscribe(w.wid))
            val att = expect(5000) { it is Message.TermAttached } as? Message.TermAttached
            println("attached: ${att?.cols}x${att?.rows}")
            val snap = expect(3000) { it is Message.TermOutput } as? Message.TermOutput
            println("snapshot: ${snap?.data?.size} bytes")
            writer.write(Message.TermInput(w.wid, "echo mirror-\$((6*7))\r".toByteArray()))
            val sb = StringBuilder()
            val end = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < end && !sb.contains("mirror-42")) {
                val m = expect(end - System.currentTimeMillis()) { it is Message.TermOutput } as? Message.TermOutput ?: break
                sb.append(String(m.data))
            }
            println("mirror echo ok: ${sb.contains("mirror-42")}")
            writer.write(Message.Unsubscribe(w.wid))
        }
    }

    opts["files"]?.let { needle ->
        val w = windows.values.firstOrNull { it.kind == WindowKind.FILES && it.title.contains(needle) }
            ?: windows.values.firstOrNull { it.kind == WindowKind.FILES }
        if (w == null) println("no files window") else {
            println("== files #${w.wid} '${w.title}'")
            writer.write(Message.Subscribe(w.wid))
            val listing = expect(5000) { it is Message.FilesListing } as? Message.FilesListing
            println("listing ${listing?.path}: ${listing?.entries?.size} entries")
            listing?.entries?.take(8)?.forEach { println("  ${if (it.isDir) "d" else "-"} ${it.name}  ${it.mime}  icon=${it.iconName}") }
            val icon = listing?.entries?.firstOrNull()?.iconName ?: "folder"
            writer.write(Message.IconRequest(icon, 64))
            val im = expect(3000) { it is Message.Icon } as? Message.Icon
            println("icon $icon: ${im?.mime} ${im?.data?.size} bytes")
            listing?.entries?.firstOrNull { it.thumbnailable }?.let { e ->
                val path = listing.path.trimEnd('/') + "/" + e.name
                writer.write(Message.ThumbRequest(path, 256))
                val th = expect(8000) { it is Message.Thumbnail } as? Message.Thumbnail
                println("thumbnail ${e.name}: ${th?.data?.size} bytes")
            }
        }
    }

    // The panel: pinned launchers, installed apps, window icons.
    if (opts["panel"] == "true") {
        val panel = expect(3000) { it is Message.Panel } as? Message.Panel
        println("panel launchers: ${panel?.launchers?.map { "${it.id}(${it.icon})" }} clockSeconds=${panel?.clockSeconds}")
        writer.write(Message.AppsRequest)
        val apps = expect(5000) { it is Message.Apps } as? Message.Apps
        println("apps: ${apps?.apps?.size} e.g. ${apps?.apps?.take(5)?.map { it.name }}")
        windows.values.sortedBy { it.stack }.forEach { println("  #${it.wid} ${it.appClass} icon=${it.icon} app=${it.appId}") }
        val missing = windows.values.map { it.icon }.distinct().filter { name ->
            writer.write(Message.IconRequest(name, 48))
            val icon = expect(3000) { it is Message.Icon && it.name == name } as? Message.Icon
            icon == null || icon.data.isEmpty()
        }
        println("window icons without a file: $missing")
    }

    // Tap a window at a relative position like the tablet does in mouse mode (--tap=<wid>,<fx>,<fy>);
    // reports popups that open within two seconds.
    opts["tap"]?.split(',')?.takeIf { it.size == 3 }?.let { (w, fx, fy) ->
        val wid = w.toInt()
        val x = fx.toFloat()
        val y = fy.toFloat()
        val pause = opts["tap-pause"]?.toLongOrNull() ?: 0L
        if (opts["tap-hover"] == "true") {
            // Arrive like a real mouse: a few small moves onto the spot first.
            for (d in listOf(0.004f, 0.002f, 0.001f)) {
                writer.write(Message.Pointer(wid, dev.connpositor.protocol.PointerAction.MOVE, x - d, y))
                Thread.sleep(30)
            }
        }
        writer.write(Message.Pointer(wid, dev.connpositor.protocol.PointerAction.MOVE, x, y))
        Thread.sleep(pause)
        val button = opts["tap-button"]?.toIntOrNull() ?: 0x110
        writer.write(Message.Pointer(wid, dev.connpositor.protocol.PointerAction.DOWN, x, y, button))
        Thread.sleep(pause)
        writer.write(Message.Pointer(wid, dev.connpositor.protocol.PointerAction.UP, x, y, button))
        val popup = (expect(2000) { it is Message.WindowUpsert && it.info.layer == WindowInfo.LAYER_POPUP } as? Message.WindowUpsert)?.info
        println("tap #$wid at $x,$y -> popup: ${popup?.let { "#${it.wid} ${it.frame}" }}")
    }

    // Plasma's own launcher: opens on the host, must arrive as a popup window that streams; closed again.
    if (opts["launcher-menu"] == "true") {
        windows.values.filter { it.overlay }.forEach { println("  overlay #${it.wid} layer=${it.layer} ${it.appClass} ${it.frame}") }
        writer.write(Message.LauncherMenu)
        val popup = (expect(5000) { it is Message.WindowUpsert && it.info.layer == WindowInfo.LAYER_POPUP } as? Message.WindowUpsert)?.info
        println("launcher popup: ${popup?.let { "#${it.wid} ${it.appClass} ${it.frame}" }}")
        if (popup != null) {
            writer.write(Message.Subscribe(popup.wid))
            val started = expect(5000) { it is Message.VideoStarted && it.wid == popup.wid } as? Message.VideoStarted
            var frames = 0
            val end = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < end) {
                expect(end - System.currentTimeMillis()) { it is Message.VideoFrame && it.wid == popup.wid } ?: break
                frames++
            }
            println("popup stream: ${started?.width}x${started?.height} ${started?.codec}, frames in 1.5 s: $frames")
            writer.write(Message.Unsubscribe(popup.wid))
            writer.write(Message.LauncherMenu)
            val gone = expect(5000) { it is Message.WindowRemoved && it.wid == popup.wid }
            println("launcher closed: ${gone != null}")
        }
    }

    // Switch a Konsole window between video and text (TOGGLE_TEXT), watch it, and switch back.
    // With --type it also types a command into that terminal: only on a throwaway Konsole.
    opts["text"]?.let { needle ->
        val w = windows.values.firstOrNull { it.kind == WindowKind.VIDEO && it.title.contains(needle) }
        if (w == null) println("no video window matching '$needle'") else {
            println("== text #${w.wid} '${w.title}'")
            writer.write(Message.WindowCommand(w.wid, dev.connpositor.protocol.WindowAction.TOGGLE_TEXT))
            val upd = expect(5000) { it is Message.WindowUpsert && it.info.wid == w.wid && it.info.kind == WindowKind.TERMINAL }
            println("now terminal: ${upd != null}")
            writer.write(Message.Subscribe(w.wid))
            val att = expect(5000) { it is Message.TermAttached && it.wid == w.wid } as? Message.TermAttached
            println("attached: ${att?.cols}x${att?.rows}")
            val snap = expect(3000) { it is Message.TermOutput && it.wid == w.wid } as? Message.TermOutput
            println("snapshot: ${snap?.data?.size} bytes")
            // Live updates for two seconds (e.g. a terminal printing a counter).
            var updates = 0
            val seen = StringBuilder()
            val watchEnd = System.currentTimeMillis() + 2000
            while (System.currentTimeMillis() < watchEnd) {
                val m = expect(watchEnd - System.currentTimeMillis()) { it is Message.TermOutput && it.wid == w.wid } as? Message.TermOutput ?: break
                updates++
                seen.append(String(m.data))
            }
            println("updates in 2 s: $updates" + (opts["expect"]?.let { ", contains '$it': ${seen.contains(it)}" } ?: ""))
            if (opts["type"] == "true") {
                writer.write(Message.TermInput(w.wid, "echo text-\$((6*7))\r".toByteArray()))
                val sb = StringBuilder()
                val end = System.currentTimeMillis() + 4000
                while (System.currentTimeMillis() < end && !sb.contains("text-42")) {
                    val m = expect(end - System.currentTimeMillis()) { it is Message.TermOutput && it.wid == w.wid } as? Message.TermOutput ?: break
                    sb.append(String(m.data))
                }
                println("text echo ok: ${sb.contains("text-42")}")
            }
            writer.write(Message.WindowCommand(w.wid, dev.connpositor.protocol.WindowAction.TOGGLE_TEXT))
            val back = expect(5000) { it is Message.WindowUpsert && it.info.wid == w.wid && it.info.kind == WindowKind.VIDEO }
            println("back to video: ${back != null}")
            writer.write(Message.Unsubscribe(w.wid))
        }
    }

    writer.write(Message.Ping(System.nanoTime() / 1000))
    val pong = expect(2000) { it is Message.Pong } as? Message.Pong
    pong?.let { println("rtt ${(System.nanoTime() / 1000 - it.timestampUs) / 1000.0} ms") }
    socket.close()
}
