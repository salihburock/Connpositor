package dev.connpositor.host

import dev.connpositor.protocol.Json
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * The audio widget (plasma-pa) for the tablet: output and input devices with their volume, mute,
 * ports and which is the default, and the applications playing or recording, read from PipeWire
 * through `pactl` (the same indices and names plasma-pa sees). `pactl subscribe` tells when to read
 * again. Actions set volumes and mutes, the default devices and ports, and move streams; the
 * stepped volume keys go through plasma-pa's own global shortcuts (Plasma's step and OSD).
 *
 * Topic "audio": { defaultSink, defaultSource, step, maxVolume, sinks: [Device], sources: [Device],
 * streams: [Stream] }; Device { index, name, description, icon, volume (percent), muted, virtual,
 * ports: [{ name, description, available }], activePort }; Stream { kind ("play"/"record"), index,
 * device (index), label, icon, volume, muted, corked, virtual }.
 */
class AudioTopic(
    private val run: (List<String>) -> String? = ::runCommand,
    private val shortcut: (component: String, name: String) -> Unit = { _, _ -> },
    private val config: () -> Map<String, String> = ::plasmaPaConfig,
) : ShellService.Topic {
    override val name = "audio"
    private val log = Log("audio")
    private lateinit var publish: (Map<String, Any?>) -> Unit
    @Volatile private var running = false
    private var subscriber: Process? = null
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "audio-refresh").apply { isDaemon = true } }
    private var pending: ScheduledFuture<*>? = null
    @Volatile var maxVolume = 100
        private set

    override fun start(publish: (Map<String, Any?>) -> Unit) {
        this.publish = publish
        running = true
        refresh()
        thread(name = "audio-subscribe", isDaemon = true) { subscribeLoop() }
    }

    override fun stop() {
        running = false
        subscriber?.destroy()
        timer.shutdownNow()
    }

    /** Re-reads everything once events stop arriving for a moment (a volume drag sends many). */
    @Synchronized
    private fun refreshSoon() {
        pending?.cancel(false)
        pending = timer.schedule({ refresh() }, 80, TimeUnit.MILLISECONDS)
    }

    private fun subscribeLoop() {
        while (running) {
            try {
                val p = ProcessBuilder("pactl", "-f", "json", "subscribe").redirectError(ProcessBuilder.Redirect.DISCARD).start()
                subscriber = p
                p.inputStream.bufferedReader().forEachLine { line ->
                    if (line.contains("\"on\"")) refreshSoon()
                }
            } catch (e: Exception) {
                log.debug("pactl subscribe: $e")
            }
            if (running) Thread.sleep(2000)
        }
    }

    fun refresh() {
        val state = runCatching { read() }.onFailure { log.debug("read: $it") }.getOrNull() ?: return
        publish(state)
    }

    private fun list(what: String): List<Map<String, Any?>> =
        (run(listOf("pactl", "-f", "json", "list", what))?.let { Json.parse(it) } as? List<*>).orEmpty().filterIsInstance<Map<String, Any?>>()

    @Suppress("UNCHECKED_CAST")
    private fun read(): Map<String, Any?> {
        val info = run(listOf("pactl", "-f", "json", "info"))?.let { Json.parse(it) } as? Map<String, Any?> ?: emptyMap()
        return state(info, list("sinks"), list("sources"), list("sink-inputs"), list("source-outputs"), config())
            .also { maxVolume = (it["maxVolume"] as Int) }
    }

    override fun action(action: String, args: Map<String, Any?>) {
        val kind = args["kind"] as? String ?: ""
        val index = (args["index"] as? Number)?.toInt()
        val idx = index?.toString()
        when (action) {
            "setVolume" -> if (idx != null && kind in KINDS) {
                val v = ((args["volume"] as? Number)?.toDouble() ?: return).roundToInt().coerceIn(0, maxVolume)
                run(listOf("pactl", "set-$kind-volume", idx, "$v%"))
            }
            "setMute" -> if (idx != null && kind in KINDS) {
                run(listOf("pactl", "set-$kind-mute", idx, if (args["muted"] == true) "1" else "0"))
            }
            "setDefault" -> if (kind == "sink" || kind == "source") {
                val target = args["name"] as? String ?: return
                run(listOf("pactl", "set-default-$kind", target))
            }
            "moveStream" -> if (idx != null && (kind == "sink-input" || kind == "source-output")) {
                val device = (args["device"] as? Number)?.toInt()?.toString() ?: args["device"] as? String ?: return
                run(listOf("pactl", "move-$kind", idx, device))
            }
            "setPort" -> if (idx != null && (kind == "sink" || kind == "source")) {
                val port = args["port"] as? String ?: return
                run(listOf("pactl", "set-$kind-port", idx, port))
            }
            // plasma-pa's own keys: its step, its global mute, its OSD.
            "step" -> shortcut(
                "kmix",
                (if (args["up"] == true) "increase_volume" else "decrease_volume") + if (args["small"] == true) "_small" else "",
            )
            "muteAll" -> shortcut("kmix", "mute")
            "micMute" -> shortcut("kmix", "mic_mute")
            else -> return
        }
        refreshSoon()
    }

    companion object {
        private val KINDS = setOf("sink", "source", "sink-input", "source-output")

        fun runCommand(cmd: List<String>): String? = runCatching {
            val p = ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
            if (!p.waitFor(3, TimeUnit.SECONDS)) {
                p.destroy()
                null
            } else out
        }.getOrNull()

        /** plasma-pa's settings: ~/.config/plasmaparc [General]. */
        fun plasmaPaConfig(): Map<String, String> =
            KonsoleStyle.ini(Path.of(System.getProperty("user.home"), ".config/plasmaparc"))["General"].orEmpty()

        @Suppress("UNCHECKED_CAST")
        private fun props(o: Map<String, Any?>) = o["properties"] as? Map<String, Any?> ?: emptyMap()

        /** The loudest channel, in percent (as plasma-pa shows a device's volume). */
        @Suppress("UNCHECKED_CAST")
        fun volumePercent(o: Map<String, Any?>): Int {
            val channels = (o["volume"] as? Map<String, Any?>)?.values.orEmpty()
            val max = channels.mapNotNull { ((it as? Map<String, Any?>)?.get("value") as? Number)?.toDouble() }.maxOrNull() ?: 0.0
            return (max * 100 / 65536).roundToInt()
        }

        @Suppress("UNCHECKED_CAST")
        private fun device(o: Map<String, Any?>, fallbackIcon: String): Map<String, Any?> {
            val p = props(o)
            val ports = (o["ports"] as? List<*>).orEmpty().filterIsInstance<Map<String, Any?>>().map {
                mapOf(
                    "name" to it["name"], "description" to (it["description"] ?: it["name"]),
                    "available" to (it["availability"] != "not available"),
                )
            }
            return mapOf(
                "index" to (o["index"] as? Number)?.toInt(),
                "name" to o["name"],
                "description" to (o["description"] ?: p["device.description"] ?: o["name"]),
                "icon" to ((p["device.icon_name"] as? String)?.takeIf { it.isNotBlank() } ?: fallbackIcon),
                "volume" to volumePercent(o),
                "muted" to (o["mute"] == true),
                "virtual" to (p["node.virtual"] == "true" || (o["flags"] as? List<*>)?.contains("HARDWARE") != true && ports.isEmpty()),
                "ports" to ports,
                "activePort" to o["active_port"],
            )
        }

        private fun stream(o: Map<String, Any?>, kind: String): Map<String, Any?> {
            val p = props(o)
            val app = (p["application.name"] as? String)?.takeIf { it.isNotBlank() }
            val media = (p["media.name"] as? String)?.takeIf { it.isNotBlank() }
            val label = listOfNotNull(app, media?.takeIf { it != app }).joinToString(" · ").ifBlank { p["node.name"] as? String ?: "" }
            return mapOf(
                "kind" to kind,
                "index" to (o["index"] as? Number)?.toInt(),
                "device" to ((o[if (kind == "play") "sink" else "source"]) as? Number)?.toInt(),
                "label" to label,
                "icon" to ((p["application.icon_name"] as? String)?.takeIf { it.isNotBlank() }
                    ?: (p["application.process.binary"] as? String)?.takeIf { it.isNotBlank() } ?: "audio-x-generic"),
                "volume" to volumePercent(o),
                "muted" to (o["mute"] == true),
                "corked" to (o["corked"] == true),
                "virtual" to (p["node.virtual"] == "true"),
            )
        }

        /** Event sounds (libcanberra) are not listed, as in plasma-pa. */
        private fun isEventSound(o: Map<String, Any?>): Boolean {
            val p = props(o)
            return p["application.id"] == "org.PulseAudio.libcanberra" || p["media.role"] == "event"
        }

        private fun isMonitor(o: Map<String, Any?>): Boolean {
            val of = o["monitor_of_sink"]
            return (of is String && of.isNotBlank() && of != "n/a") || (o["name"] as? String)?.endsWith(".monitor") == true ||
                props(o)["device.class"] == "monitor"
        }

        fun state(
            info: Map<String, Any?>,
            sinks: List<Map<String, Any?>>,
            sources: List<Map<String, Any?>>,
            sinkInputs: List<Map<String, Any?>>,
            sourceOutputs: List<Map<String, Any?>>,
            config: Map<String, String>,
        ): Map<String, Any?> {
            val raise = config["RaiseMaximumVolume"] == "true"
            return mapOf(
                "defaultSink" to info["default_sink_name"],
                "defaultSource" to info["default_source_name"],
                "step" to (config["VolumeStep"]?.toIntOrNull() ?: 5),
                "maxVolume" to if (raise) 150 else 100,
                "sinks" to sinks.map { device(it, "audio-card") },
                "sources" to sources.filterNot(::isMonitor).map { device(it, "audio-input-microphone") },
                "streams" to sinkInputs.filterNot(::isEventSound).map { stream(it, "play") } +
                    sourceOutputs.filterNot(::isEventSound).map { stream(it, "record") },
            )
        }
    }
}
