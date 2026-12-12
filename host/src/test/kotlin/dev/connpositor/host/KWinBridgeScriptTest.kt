package dev.connpositor.host

import dev.connpositor.protocol.Json
import dev.connpositor.protocol.obj
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** The KWin script, run in Node with a made-up workspace: what it reports and what commands do. */
@Suppress("UNCHECKED_CAST")
class KWinBridgeScriptTest {
    private fun run(commands: String): Map<String, Any?> {
        assumeTrue("needs node", runCatching { ProcessBuilder("node", "--version").start().waitFor() == 0 }.getOrDefault(false))
        val script = File("src/main/resources/dev/connpositor/host/kwin-bridge.js").absolutePath
        val harness = File("src/test/resources/kwin-bridge-harness.js").absolutePath
        val p = ProcessBuilder("node", harness, script, commands).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        p.waitFor(20, TimeUnit.SECONDS)
        return Json.parse(out.trim().lines().last()).obj()
    }

    @Test
    fun reportsWindowOperationsState() {
        val r = run("")
        val events = r["events"] as List<Map<String, Any?>>
        val dialog = events.last { it["id"] == "w2" }
        assertEquals("Save As", dialog["caption"]) // dialogs are reported too
        val st = dialog["state"].obj()
        assertEquals(true, st["keepAbove"])
        assertEquals(true, st["modal"])
        assertEquals("w1", st["transientFor"])
        assertEquals(listOf(0.0), st["desktops"])
        assertEquals(true, events.last { it["id"] == "w1" }["state"].obj()["closeable"])
    }

    @Test
    fun windowOperationCommands() {
        val r = run(
            """[{"op":"set","id":"w1","prop":"keepAbove","value":true},{"op":"set","id":"w1","prop":"evil","value":true},
            {"op":"todesktop","id":"w1","index":1},{"op":"todesktop","id":"w1","index":9},
            {"op":"quicktile","id":"w1","mode":"Left"},{"op":"quicktile","id":"w1","mode":"Everywhere"}]""",
        )
        val main = r["main"].obj()
        assertEquals(true, main["keepAbove"])
        assertEquals(null, main["evil"]) // only KWin's window operations can be set
        assertEquals(listOf("d2"), main["desktops"])
        assertEquals(listOf("Left:w1"), r["tiled"])
    }
}
