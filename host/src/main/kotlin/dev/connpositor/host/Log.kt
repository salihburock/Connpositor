package dev.connpositor.host

import java.time.LocalTime
import java.time.format.DateTimeFormatter

class Log(private val tag: String) {
    fun info(msg: String) = print("I", msg)
    fun warn(msg: String) = print("W", msg)
    fun error(msg: String) = print("E", msg)
    fun debug(msg: String) {
        if (verbose) print("D", msg)
    }

    private fun print(level: String, msg: String) {
        System.err.println("${LocalTime.now().format(TIME)} $level/$tag: $msg")
    }

    companion object {
        @Volatile
        var verbose = false
        private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    }
}
