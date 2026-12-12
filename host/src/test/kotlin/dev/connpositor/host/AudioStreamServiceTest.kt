package dev.connpositor.host

import dev.connpositor.protocol.Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class AudioStreamServiceTest {
    /** A recorder stand-in: a process that writes [bytes] bytes of a counting pattern, then waits. */
    private fun fakeCapture(started: MutableList<String>) = { device: String ->
        started += device
        ProcessBuilder("sh", "-c", "head -c 19200 /dev/zero | tr '\\0' 'a'; sleep 30").start()
    }

    @Test
    fun soundReachesTheListeners() {
        val started = ArrayList<String>()
        val s = AudioStreamService(run = { if (it == listOf("pactl", "get-default-sink")) "speakers\n" else "" }, capture = fakeCapture(started))
        val got = LinkedBlockingQueue<Message>()
        s.set("phone", on = true, onlyThere = false) { got += it }
        assertEquals(Message.AudioFormat(48000, 2), got.poll(3, TimeUnit.SECONDS))
        val pieces = (1..5).map { got.poll(3, TimeUnit.SECONDS) as Message.AudioData }
        assertTrue(pieces.all { it.data.size == 3840 && it.data.all { b -> b == 'a'.code.toByte() } }) // 20 ms each
        assertEquals(listOf("speakers"), started) // the default output, named; the laptop keeps playing
        s.stop("phone")
        s.stopAll()
    }

    @Test
    fun onlyThereSilencesTheLaptopAndPutsItBack() {
        val ran = ArrayList<List<String>>()
        val sinks = """[{"index":51,"name":"speakers"},{"index":99,"name":"connpositor_audio"}]"""
        val inputs = """[{"index":70,"sink":51},{"index":71,"sink":99}]"""
        val run: (List<String>) -> String? = { cmd ->
            ran += cmd
            when {
                cmd == listOf("pactl", "get-default-sink") -> "speakers\n"
                cmd.getOrNull(1) == "load-module" -> "536870913\n"
                cmd.takeLast(1) == listOf("sinks") -> sinks
                cmd.takeLast(1) == listOf("sink-inputs") -> inputs
                else -> ""
            }
        }
        val started = ArrayList<String>()
        val s = AudioStreamService(run = run, capture = fakeCapture(started))
        s.set("phone", on = true, onlyThere = true) {}
        assertEquals(listOf("connpositor_audio"), started)
        assertTrue(ran.contains(listOf("pactl", "set-default-sink", "connpositor_audio")))
        assertTrue(ran.contains(listOf("pactl", "move-sink-input", "70", "connpositor_audio")))
        ran.clear()
        s.stop("phone") // the last listener: everything back
        assertEquals(listOf("pactl", "set-default-sink", "speakers"), ran.first())
        assertTrue(ran.contains(listOf("pactl", "move-sink-input", "71", "speakers"))) // what plays on the virtual output
        assertEquals(listOf("pactl", "unload-module", "536870913"), ran.last())
    }

    @Test
    fun leftoverVirtualOutputIsRemoved() {
        val ran = ArrayList<List<String>>()
        val s = AudioStreamService(run = { cmd ->
            ran += cmd
            if (cmd.getOrNull(1) == "list") "536870913\tmodule-null-sink\tsink_name=connpositor_audio sink_properties=device.description=Connpositor\n12\tmodule-x\t\n" else ""
        })
        s.cleanUp()
        assertEquals(listOf("pactl", "unload-module", "536870913"), ran.last())
    }

    @Test
    fun followsAChangeOfTheDefaultOutput() {
        var default = "speakers"
        val started = java.util.concurrent.CopyOnWriteArrayList<String>()
        val s = AudioStreamService(run = { if (it == listOf("pactl", "get-default-sink")) "$default\n" else "" }, capture = fakeCapture(started), checkMs = 100)
        s.set("phone", on = true, onlyThere = false) {}
        default = "headphones"
        val end = System.currentTimeMillis() + 3000
        while (started.size < 2 && System.currentTimeMillis() < end) Thread.sleep(50)
        assertEquals(listOf("speakers", "headphones"), started.toList())
        s.stopAll()
    }

    /** PipeWire's recorder on a temporary output connected to nothing: a tone played into it is heard. */
    @Test
    fun liveRecordingWorks() {
        val runtime = "/run/user/" + com.sun.security.auth.module.UnixSystem().uid
        fun cmd(vararg c: String): Process = ProcessBuilder(*c).redirectError(ProcessBuilder.Redirect.DISCARD).also { it.environment()["XDG_RUNTIME_DIR"] = runtime }.start()
        val module = runCatching { cmd("pactl", "load-module", "module-null-sink", "sink_name=connpositor_test_probe", "rate=48000", "channels=2").inputStream.readBytes().toString(Charsets.UTF_8).trim() }.getOrNull()
        if (module.isNullOrEmpty() || module.toIntOrNull() == null) return // no PipeWire here
        try {
            Thread.sleep(300)
            val got = LinkedBlockingQueue<Message>()
            val s = AudioStreamService(
                run = { if (it == listOf("pactl", "get-default-sink")) "connpositor_test_probe" else "" },
                capture = { sink ->
                    ProcessBuilder("pw-record", "--raw", "--target", sink, "-P", "{ stream.capture.sink = true }", "--format", "s16", "--rate", "48000", "--channels", "2", "--latency", "20ms", "-")
                        .redirectError(ProcessBuilder.Redirect.DISCARD).also { it.environment()["XDG_RUNTIME_DIR"] = runtime }.start()
                },
            )
            s.set("test", on = true, onlyThere = false) { got += it }
            Thread.sleep(300)
            val tone = ByteArray(48000 * 4) { i -> val v = (8000 * Math.sin(2 * Math.PI * 440 * (i / 4) / 48000)).toInt(); if (i % 2 == 0) v.toByte() else (v shr 8).toByte() }
            cmd("pacat", "--device=connpositor_test_probe", "--format=s16le", "--rate=48000", "--channels=2", "--raw").apply { outputStream.use { it.write(tone) }; waitFor(5, TimeUnit.SECONDS) }
            Thread.sleep(300)
            s.stopAll()
            val samples = got.filterIsInstance<Message.AudioData>().flatMap { m -> (0 until m.data.size / 2).map { i -> ((m.data[2 * i + 1].toInt() shl 8) or (m.data[2 * i].toInt() and 0xff)).toShort().toInt() } }
            val peak = samples.maxOfOrNull { kotlin.math.abs(it) } ?: 0
            println("CHECK live recording: ${samples.size} samples, peak $peak")
            assertTrue("the tone is heard (peak $peak)", peak > 2000)
        } finally {
            cmd("pactl", "unload-module", module).waitFor(5, TimeUnit.SECONDS)
        }
    }
}
