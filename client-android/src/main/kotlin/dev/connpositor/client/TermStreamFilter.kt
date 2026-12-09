package dev.connpositor.client

import java.io.ByteArrayOutputStream

/**
 * Removes escape strings Termux's emulator does not parse but programs inside tmux emit:
 * screen-style titles (`ESC k … ESC \`) and APC strings (`ESC _ … ESC \`). Without this the
 * title text is printed into the grid (zsh sets the title like this when TERM is tmux/screen).
 * Stateful, so sequences split across network chunks are handled.
 */
class TermStreamFilter {
    private enum class State { NORMAL, ESC, STRING, STRING_ESC }

    private var state = State.NORMAL

    fun filter(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size)
        for (byte in data) {
            val b = byte.toInt() and 0xff
            when (state) {
                State.NORMAL -> if (b == ESC) state = State.ESC else out.write(b)
                State.ESC -> when (b) {
                    'k'.code, '_'.code -> state = State.STRING
                    else -> {
                        out.write(ESC)
                        if (b == ESC) state = State.ESC else { out.write(b); state = State.NORMAL }
                    }
                }
                State.STRING -> when (b) {
                    ESC -> state = State.STRING_ESC
                    BEL -> state = State.NORMAL
                }
                State.STRING_ESC -> state = if (b == '\\'.code) State.NORMAL else State.STRING
            }
        }
        // A lone trailing ESC stays pending until the next chunk decides what it starts.
        return out.toByteArray()
    }

    companion object {
        private const val ESC = 0x1b
        private const val BEL = 0x07
    }
}
