package dev.connpositor.host

import dev.connpositor.protocol.Json
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.obj
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * The parts of the desktop shell that the tablet draws natively (tray widgets such as audio,
 * network and battery, the media player, notifications…). Each part is a [Topic]: it keeps its
 * state as a JSON object, publishes it whenever it changes, and handles the tablet's actions.
 * Devices get every topic's state on connect and each change after; they ignore topics they do not
 * know, so new parts need no new protocol version.
 */
class ShellService(private val hub: Hub) {
    private val log = Log("shell")

    /** One part of the shell. [start] begins watching its source and calls [publish] with its state. */
    interface Topic {
        val name: String

        fun start(publish: (Map<String, Any?>) -> Unit)

        fun stop() {}

        /** An action from a device; [args] is its JSON object. Called on the shell's worker thread. */
        fun action(action: String, args: Map<String, Any?>) {}

        /** Whether an action only reads or opens something (allowed in view-only mode). */
        fun readOnly(action: String): Boolean = false
    }

    private val topics = LinkedHashMap<String, Topic>()
    /** The JSON last published per topic (also what a device gets on connect). */
    private val last = ConcurrentHashMap<String, String>()
    /** Actions run here, in order, so a slow backend (a D-Bus call, a CLI tool) holds up no reader. */
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "shell-actions").apply { isDaemon = true } }

    fun register(topic: Topic) {
        topics[topic.name] = topic
    }

    fun start() {
        for (t in topics.values) {
            runCatching { t.start { data -> publish(t.name, data) } }.onFailure { log.warn("${t.name}: cannot start: $it") }
        }
    }

    fun stop() {
        for (t in topics.values) runCatching { t.stop() }
        worker.shutdownNow()
    }

    /** Sends [data] as [topic]'s state to every device, unless it is what they already have. */
    fun publish(topic: String, data: Map<String, Any?>) {
        val json = Json.write(data)
        if (last.put(topic, json) == json) return
        val m = Message.ShellUpdate(topic, json)
        hub.clients.forEach { it.send(m) }
    }

    fun clientConnected(c: ClientConnection) {
        for ((topic, json) in last) c.send(Message.ShellUpdate(topic, json))
    }

    fun action(topic: String, action: String, json: String) {
        val t = topics[topic] ?: return log.debug("action for unknown topic $topic")
        if (hub.config.viewOnly && !t.readOnly(action)) return
        val args = runCatching { Json.parse(json).obj() }.getOrElse { emptyMap() }
        worker.execute {
            runCatching { t.action(action, args) }.onFailure { log.warn("$topic.$action: $it") }
        }
    }

    /** The JSON last published for [topic] (tests). */
    fun state(topic: String): String? = last[topic]
}
