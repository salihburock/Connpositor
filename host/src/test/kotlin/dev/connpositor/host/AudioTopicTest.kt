package dev.connpositor.host

import dev.connpositor.protocol.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("UNCHECKED_CAST")
class AudioTopicTest {
    // Shaped like `pactl -f json list …` on PipeWire (values made up).
    private val sinks = Json.parse(
        """[
        {"index":51,"name":"alsa_output.pci.analog-stereo","description":"Built-in Audio Analog Stereo","mute":false,
         "volume":{"front-left":{"value":32768,"value_percent":"50%"},"front-right":{"value":45875,"value_percent":"70%"}},
         "flags":["HARDWARE","HW_MUTE_CTRL"],"properties":{"device.icon_name":"audio-card-analog-pci"},
         "ports":[{"name":"analog-output-speaker","description":"Speakers","availability":"available"},
                  {"name":"analog-output-headphones","description":"Headphones","availability":"not available"}],
         "active_port":"analog-output-speaker"},
        {"index":60,"name":"mono_output","description":"Mono","mute":true,"volume":{"mono":{"value":65536}},
         "flags":[],"properties":{"node.virtual":"true"},"ports":[],"active_port":null}
        ]""",
    ) as List<Map<String, Any?>>
    private val sources = Json.parse(
        """[
        {"index":52,"name":"alsa_output.pci.analog-stereo.monitor","monitor_of_sink":"alsa_output.pci.analog-stereo","mute":false,"volume":{"mono":{"value":65536}},"properties":{},"ports":[]},
        {"index":53,"name":"alsa_input.pci.analog-stereo","description":"Built-in Microphone","monitor_of_sink":null,"mute":false,
         "volume":{"mono":{"value":19661}},"flags":["HARDWARE"],"properties":{},"ports":[{"name":"mic","description":"Microphone","availability":"available"}],"active_port":"mic"}
        ]""",
    ) as List<Map<String, Any?>>
    private val inputs = Json.parse(
        """[
        {"index":70,"sink":51,"corked":false,"mute":false,"volume":{"front-left":{"value":65536}},
         "properties":{"application.name":"Firefox","media.name":"Müzik — YouTube","application.icon_name":"firefox"}},
        {"index":71,"sink":51,"corked":false,"mute":false,"volume":{"mono":{"value":65536}},
         "properties":{"application.name":"plasmashell","application.id":"org.PulseAudio.libcanberra","media.role":"event"}}
        ]""",
    ) as List<Map<String, Any?>>

    @Test
    fun stateAsPlasmaPaShowsIt() {
        val s = AudioTopic.state(
            mapOf("default_sink_name" to "alsa_output.pci.analog-stereo", "default_source_name" to "alsa_input.pci.analog-stereo"),
            sinks, sources, inputs, emptyList(), mapOf("VolumeStep" to "3"),
        )
        assertEquals(3, s["step"])
        assertEquals(100, s["maxVolume"])
        val out = s["sinks"] as List<Map<String, Any?>>
        assertEquals(listOf(70, 100), out.map { it["volume"] }) // loudest channel
        assertEquals(listOf(false, true), out.map { it["virtual"] })
        assertEquals("audio-card-analog-pci", out[0]["icon"])
        assertEquals(listOf(true, false), (out[0]["ports"] as List<Map<String, Any?>>).map { it["available"] })
        assertEquals(listOf("alsa_input.pci.analog-stereo"), (s["sources"] as List<Map<String, Any?>>).map { it["name"] }) // monitors left out
        val streams = s["streams"] as List<Map<String, Any?>>
        assertEquals(1, streams.size) // event sounds left out
        assertEquals("Firefox · Müzik — YouTube", streams[0]["label"])
        assertEquals(51, streams[0]["device"])
        assertEquals(150, AudioTopic.state(emptyMap(), sinks, sources, inputs, emptyList(), mapOf("RaiseMaximumVolume" to "true"))["maxVolume"])
    }

    @Test
    fun actionsRunTheRightCommands() {
        val ran = ArrayList<List<String>>()
        val shortcuts = ArrayList<String>()
        val topic = AudioTopic(run = { ran += it; if (it.contains("list")) "[]" else if (it.contains("info")) "{}" else "" }, shortcut = { c, n -> shortcuts += "$c/$n" }, config = { emptyMap() })
        topic.start {}
        ran.clear()
        topic.action("setVolume", mapOf("kind" to "sink", "index" to 51.0, "volume" to 130.0)) // clamped to 100 (no raise)
        topic.action("setVolume", mapOf("kind" to "sink-input", "index" to 70.0, "volume" to 42.4))
        topic.action("setMute", mapOf("kind" to "source", "index" to 53.0, "muted" to true))
        topic.action("setDefault", mapOf("kind" to "sink", "name" to "mono_output"))
        topic.action("moveStream", mapOf("kind" to "sink-input", "index" to 70.0, "device" to 60.0))
        topic.action("setPort", mapOf("kind" to "sink", "index" to 51.0, "port" to "analog-output-headphones"))
        topic.action("setVolume", mapOf("kind" to "card", "index" to 1.0, "volume" to 10.0)) // unknown kind: nothing
        topic.action("setVolume", mapOf("kind" to "sink; rm -rf", "index" to 1.0, "volume" to 10.0)) // nothing
        topic.action("step", mapOf("up" to true, "small" to true))
        topic.action("muteAll", emptyMap())
        topic.stop()
        val commands = ran.filter { !it.contains("list") && !it.contains("info") }
        assertEquals(
            listOf(
                listOf("pactl", "set-sink-volume", "51", "100%"),
                listOf("pactl", "set-sink-input-volume", "70", "42%"),
                listOf("pactl", "set-source-mute", "53", "1"),
                listOf("pactl", "set-default-sink", "mono_output"),
                listOf("pactl", "move-sink-input", "70", "60"),
                listOf("pactl", "set-sink-port", "51", "analog-output-headphones"),
            ),
            commands,
        )
        assertEquals(listOf("kmix/increase_volume_small", "kmix/mute"), shortcuts)
    }

    /** Reads this computer's PipeWire (read-only) when pactl is there: the state builds and makes sense. */
    @Test
    fun liveReadOnly() {
        // The tests' XDG_RUNTIME_DIR is a private folder (build.gradle.kts); PipeWire's socket is in the real one.
        val runtime = "/run/user/" + com.sun.security.auth.module.UnixSystem().uid
        val readOnly: (List<String>) -> String? = { cmd ->
            require(cmd.getOrNull(1) == "-f" && cmd.getOrNull(3) in setOf("info", "list")) { "not a read: $cmd" }
            runCatching {
                val p = ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).also { it.environment()["XDG_RUNTIME_DIR"] = runtime }.start()
                p.inputStream.readBytes().toString(Charsets.UTF_8).also { p.waitFor() }
            }.getOrNull()?.takeIf { it.isNotBlank() }
        }
        if (readOnly(listOf("pactl", "-f", "json", "info")) == null) return
        var state: Map<String, Any?>? = null
        val topic = AudioTopic(run = readOnly, shortcut = { _, _ -> error("no actions here") })
        topic.start { state = it }
        topic.stop()
        val s = state ?: error("no state published")
        val sinks = s["sinks"] as List<Map<String, Any?>>
        assertTrue("some output device", sinks.isNotEmpty())
        assertTrue("volumes are percentages", sinks.all { (it["volume"] as Int) in 0..200 })
        println("CHECK live audio: ${sinks.size} outputs, ${(s["sources"] as List<*>).size} inputs, ${(s["streams"] as List<*>).size} streams, step ${s["step"]}, max ${s["maxVolume"]}")
    }
}
