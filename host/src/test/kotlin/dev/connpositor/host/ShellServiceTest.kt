package dev.connpositor.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ShellServiceTest {
    private class FakeTopic : ShellService.Topic {
        override val name = "fake"
        lateinit var publish: (Map<String, Any?>) -> Unit
        val actions = LinkedBlockingQueue<Pair<String, Map<String, Any?>>>()

        override fun start(publish: (Map<String, Any?>) -> Unit) {
            this.publish = publish
            publish(mapOf("level" to 1))
        }

        override fun action(action: String, args: Map<String, Any?>) {
            actions += action to args
        }

        override fun readOnly(action: String) = action == "open"
    }

    @Test
    fun publishesStateAndRunsActions() {
        val shell = ShellService(Hub(Config()))
        val topic = FakeTopic()
        shell.register(topic)
        shell.start()
        assertEquals("""{"level":1}""", shell.state("fake"))
        topic.publish(mapOf("level" to 2, "name" to "Hoparlör"))
        assertEquals("""{"level":2,"name":"Hoparlör"}""", shell.state("fake"))

        shell.action("fake", "set", """{"level":55}""")
        assertEquals("set" to mapOf("level" to 55.0), topic.actions.poll(2, TimeUnit.SECONDS))
        shell.action("nobody", "set", "{}") // an unknown topic is ignored
        shell.action("fake", "broken", "{not json") // bad arguments become an empty object
        assertEquals("broken" to emptyMap<String, Any?>(), topic.actions.poll(2, TimeUnit.SECONDS))
        shell.stop()
    }

    @Test
    fun viewOnlyAllowsOnlyReadingActions() {
        val shell = ShellService(Hub(Config(viewOnly = true)))
        val topic = FakeTopic()
        shell.register(topic)
        shell.start()
        shell.action("fake", "set", """{"level":55}""")
        shell.action("fake", "open", "{}")
        assertEquals("open", topic.actions.poll(2, TimeUnit.SECONDS)?.first)
        assertNull(topic.actions.poll(300, TimeUnit.MILLISECONDS))
        shell.stop()
    }
}
