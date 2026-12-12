package dev.connpositor.host

import dev.connpositor.protocol.Json
import dev.connpositor.protocol.Message
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * The laptop's sound, played on devices that ask for it: what the default output plays, recorded
 * from that output by PipeWire's own recorder (pw-record with stream.capture.sink; recording a
 * "monitor" through the Pulse layer gave silence on PipeWire) and sent as 16-bit 48 kHz stereo PCM
 * in 20 ms pieces (1.5 Mbit/s, no codec delay). The output is named explicitly (the default one,
 * followed when it changes): an unknown target makes pw-record fall back to the microphone.
 *
 * "Only on this device": the laptop's speakers go silent meanwhile. A virtual output
 * (null sink "connpositor_audio") becomes the default and the playing streams move to it; that is
 * what is recorded. Stopping puts the previous default and the streams back and removes the virtual
 * output; one left behind by a crash is removed when the host starts.
 */
class AudioStreamService(
    private val run: (List<String>) -> String? = AudioTopic::runCommand,
    private val capture: (sink: String) -> Process = { sink ->
        ProcessBuilder(
            "pw-record", "--raw", "--target", sink, "-P", "{ stream.capture.sink = true }",
            "--format", "s16", "--rate", "$RATE", "--channels", "$CHANNELS", "--latency", "20ms", "-",
        ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    },
    private val checkMs: Long = 3000,
) {
    /** Follows a change of the default output while streaming (the laptop switched to headphones). */
    private val watcher = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "audio-stream-watch").apply { isDaemon = true } }
        .also { it.scheduleWithFixedDelay({ runCatching { follow() } }, checkMs, checkMs, java.util.concurrent.TimeUnit.MILLISECONDS) }

    @Synchronized
    private fun follow() {
        if (listeners.isEmpty() || exclusive != null) return
        val sink = defaultSink() ?: return
        if (sink != device) startCapture(sink)
    }

    private fun defaultSink(): String? = run(listOf("pactl", "get-default-sink"))?.trim()?.takeIf { it.isNotEmpty() && !it.contains(' ') }

    private val log = Log("audio-stream")
    /** Devices listening: id → (send, only there). */
    private val listeners = ConcurrentHashMap<Any, Pair<(Message) -> Unit, Boolean>>()
    private var process: Process? = null
    private var device: String? = null
    /** While only devices play: the virtual output's module and the default output before it. */
    private var exclusive: Pair<String, String>? = null

    /** Removes a virtual output a previous run left behind (the host stopped while it was in use). */
    fun cleanUp() {
        val modules = run(listOf("pactl", "list", "short", "modules")).orEmpty()
        for (line in modules.lines()) {
            if (line.contains("module-null-sink") && line.contains("sink_name=$SINK")) {
                line.split('\t', ' ').firstOrNull()?.toIntOrNull()?.let {
                    log.info("removing the virtual audio output left by a previous run")
                    run(listOf("pactl", "unload-module", it.toString()))
                }
            }
        }
    }

    @Synchronized
    fun set(id: Any, on: Boolean, onlyThere: Boolean, send: (Message) -> Unit) {
        if (on) listeners[id] = send to onlyThere else listeners.remove(id)
        update()
        if (on) send(Message.AudioFormat(RATE, CHANNELS))
    }

    @Synchronized
    fun stop(id: Any) {
        if (listeners.remove(id) != null) update()
    }

    @Synchronized
    fun stopAll() {
        listeners.clear()
        update()
    }

    /** Records from what the listeners need now (nothing, the default output, the virtual one). */
    private fun update() {
        val wantExclusive = listeners.values.any { it.second }
        if (listeners.isEmpty()) {
            stopCapture()
            restore()
            return
        }
        if (wantExclusive && exclusive == null) makeExclusive()
        if (!wantExclusive && exclusive != null) restore()
        val want = if (exclusive != null) SINK else defaultSink() ?: return log.warn("no default audio output to record")
        if (want != device || process?.isAlive != true) startCapture(want)
    }

    private fun startCapture(source: String) {
        stopCapture()
        val p = runCatching { capture(source) }.onFailure { log.warn("cannot record the laptop's sound: $it") }.getOrNull() ?: return
        process = p
        device = source
        log.info("playing the laptop's sound on ${listeners.size} device(s)" + if (exclusive != null) " (laptop silent)" else "")
        thread(name = "audio-stream", isDaemon = true) { pump(p.inputStream, p) }
    }

    private fun pump(input: InputStream, p: Process) {
        val chunk = ByteArray(RATE * CHANNELS * 2 / 50) // 20 ms
        try {
            while (true) {
                var n = 0
                while (n < chunk.size) {
                    val r = input.read(chunk, n, chunk.size - n)
                    if (r < 0) return
                    n += r
                }
                if (process !== p) return
                val m = Message.AudioData(chunk.copyOf())
                for ((send, _) in listeners.values) runCatching { send(m) }
            }
        } catch (_: java.io.IOException) {
        }
    }

    private fun stopCapture() {
        process?.let { runCatching { it.destroy() } }
        process = null
        device = null
    }

    /** Makes the virtual output the default and moves what plays there: the laptop goes silent. */
    private fun makeExclusive() {
        val previous = run(listOf("pactl", "get-default-sink"))?.trim().orEmpty()
        if (previous.isEmpty() || previous == SINK) return
        val module = run(listOf("pactl", "load-module", "module-null-sink", "sink_name=$SINK", "sink_properties=device.description=Connpositor", "rate=$RATE", "channels=$CHANNELS"))
            ?.trim()?.takeIf { it.toIntOrNull() != null } ?: return log.warn("cannot create the virtual audio output")
        exclusive = module to previous
        run(listOf("pactl", "set-default-sink", SINK))
        for (index in streams()) run(listOf("pactl", "move-sink-input", index, SINK))
    }

    /** Puts the previous default output and the streams back, and removes the virtual output. */
    private fun restore() {
        val (module, previous) = exclusive ?: return
        exclusive = null
        stopCapture()
        run(listOf("pactl", "set-default-sink", previous))
        for (index in streams(on = SINK)) run(listOf("pactl", "move-sink-input", index, previous))
        run(listOf("pactl", "unload-module", module))
        log.info("the laptop plays its sound again")
    }

    /** Indices of the playing streams (on the sink named [on], else all). */
    private fun streams(on: String? = null): List<String> {
        val sinks = (run(listOf("pactl", "-f", "json", "list", "sinks"))?.let { runCatching { Json.parse(it) }.getOrNull() } as? List<*>).orEmpty()
            .filterIsInstance<Map<String, Any?>>()
        val target = on?.let { name -> sinks.firstOrNull { it["name"] == name }?.get("index") as? Number }?.toInt()
        val inputs = (run(listOf("pactl", "-f", "json", "list", "sink-inputs"))?.let { runCatching { Json.parse(it) }.getOrNull() } as? List<*>).orEmpty()
            .filterIsInstance<Map<String, Any?>>()
        return inputs.filter { target == null || (it["sink"] as? Number)?.toInt() == target }.mapNotNull { (it["index"] as? Number)?.toInt()?.toString() }
    }

    companion object {
        const val RATE = 48000
        const val CHANNELS = 2
        const val SINK = "connpositor_audio"
    }
}
