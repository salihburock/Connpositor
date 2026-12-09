package dev.connpositor.client

import org.junit.Assert.assertEquals
import org.junit.Test

class TermStreamFilterTest {
    private fun run(vararg chunks: String): String {
        val f = TermStreamFilter()
        return chunks.joinToString("") { String(f.filter(it.toByteArray(Charsets.ISO_8859_1)), Charsets.ISO_8859_1) }
    }

    @Test
    fun stripsScreenTitle() {
        assertEquals("a\u001b]2;t\u001b\\b", run("a\u001bkless\u001b\\\u001b]2;t\u001b\\b"))
    }

    @Test
    fun stripsAcrossChunks() {
        assertEquals("xy", run("x\u001b", "kti", "tle\u001b", "\\y"))
    }

    @Test
    fun keepsOtherEscapes() {
        val s = "\u001b[31mred\u001b[0m\u001b[?1049h\u001b=\u001b>"
        assertEquals(s, run(s))
    }

    @Test
    fun belTerminatesString() {
        assertEquals("ab", run("a\u001b_apc\u0007b"))
    }

    @Test
    fun escEscIsKept() {
        assertEquals("\u001b\u001b[A", run("\u001b\u001b[A"))
    }
}
