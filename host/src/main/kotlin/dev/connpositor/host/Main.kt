package dev.connpositor.host

import dev.connpositor.protocol.Identity
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch

/** A startup problem with a message meant for the user (no stack trace). */
class StartupException(message: String) : Exception(message)

fun main(args: Array<String>) {
    when (args.firstOrNull()) {
        "devices" -> return listDevices()
        "unpair" -> return unpair(args.drop(1))
    }
    if ("--help" in args || "-h" in args) {
        println(
            """
            connpositor-host [--key=value ...]     run the host
            connpositor-host devices               list the devices paired with this computer
            connpositor-host unpair NAME|KEY|--all remove paired devices (they are disconnected at once)

            Devices pair from the app: pick this computer, check that both screens show the same
            code, and accept the notification here. Everything is encrypted (TLS) and each device is
            recognised by its key, not by its name or address.

              --bind=0.0.0.0            address to listen on
              --port=47700              TCP port
              --code-server-url=URL     show VS Code windows as this web UI instead of video
              --view-only=true          never inject input or move windows
              --max-bitrate=40000       per-window bitrate cap (kbps)
              --fps=60                  capture frame-rate cap
              --pairing=false           refuse pairing requests from new devices
              --discovery=false         do not announce this computer on the network (mDNS)
              --tray=false              no icon in the system tray
              --verbose=true            debug logging

            Settings persist in ~/.config/connpositor/host.conf; this computer's key is host.key /
            host.crt and the paired devices are in devices.conf, all in the same folder.
            """.trimIndent(),
        )
        return
    }
    if (args.any { it == "--verbose=true" || it == "--verbose" }) Log.verbose = true
    val log = Log("main")
    val config = Config.load(args)
    val hub = Hub(config)
    val server = Server(hub)
    val discovery = Discovery(hub.hostName(), config.port, hub.identity.fingerprint)

    try {
        hub.start()
        server.start()
    } catch (e: StartupException) {
        log.error(e.message ?: "cannot start")
        kotlin.system.exitProcess(1)
    } catch (e: java.net.BindException) {
        log.error("cannot listen on ${config.bind}:${config.port}: ${e.message}")
        hub.stop()
        kotlin.system.exitProcess(1)
    }

    val addresses = NetworkInterface.networkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>()
        .joinToString(", ") { it.hostAddress }
    val where = if (config.bind == "0.0.0.0") "[$addresses]" else config.bind
    if (config.discovery) discovery.start()
    QtPluginBuild.watch()
    val paired = hub.trusted.all().size
    log.info(
        "ready — devices connect to $where:${config.port}; $paired paired" +
            if (config.pairing) ", new ones pair from the app (accept the notification here)" else ", pairing new devices is off",
    )

    val tray = Tray(HubTray(hub) { kotlin.system.exitProcess(0) })
    if (config.tray) {
        hub.onStatusChanged = tray::refresh
        tray.start()
        hub.systemTray.ownService = { tray.busName }
    }

    val done = CountDownLatch(1)
    Runtime.getRuntime().addShutdownHook(Thread {
        log.info("shutting down")
        tray.close()
        discovery.close()
        server.close()
        hub.stop()
        done.countDown()
    })
    done.await()
}

private fun listDevices() {
    val devices = Config.trustedDevices().all()
    if (devices.isEmpty()) {
        println("No paired devices. Pair one from the Connpositor app.")
        return
    }
    val fmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(java.time.ZoneId.systemDefault())
    for (d in devices) {
        println("${d.name.padEnd(28)}  key ${Identity.shortFingerprint(d.fingerprint)}  paired ${fmt.format(java.time.Instant.ofEpochMilli(d.pairedAt))}")
    }
}

private fun unpair(which: List<String>) {
    val trusted = Config.trustedDevices()
    val all = trusted.all()
    val selected = when {
        which.isEmpty() -> {
            System.err.println("usage: connpositor-host unpair NAME|KEY|--all   (see: connpositor-host devices)")
            kotlin.system.exitProcess(2)
        }
        which == listOf("--all") -> all
        else -> {
            val q = which.joinToString(" ")
            val key = q.replace(" ", "").lowercase()
            all.filter { it.name.equals(q, ignoreCase = true) || (key.length >= 4 && it.fingerprint.startsWith(key)) }
        }
    }
    if (selected.isEmpty()) {
        System.err.println("No paired device matches '${which.joinToString(" ")}' (see: connpositor-host devices)")
        kotlin.system.exitProcess(1)
    }
    trusted.remove(selected.map { it.fingerprint })
    selected.forEach { println("unpaired ${it.name} (key ${Identity.shortFingerprint(it.fingerprint)})") }
}
