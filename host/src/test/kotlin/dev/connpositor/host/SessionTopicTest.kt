package dev.connpositor.host

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class SessionTopicTest {
    private val bus = PrivateBus()
    private val calls = LinkedBlockingQueue<String>()

    @After
    fun tearDown() = bus.close()

    @Test
    fun onlyLockingNeedsNoConfirmation() {
        bus.connect().apply {
            exportObject(object : KdeShutdownIface {
                override fun getObjectPath() = "/Shutdown"
                override fun logout() { calls += "logout" }
                override fun logoutAndReboot() { calls += "reboot" }
                override fun logoutAndShutdown() { calls += "shutdown" }
            })
            requestBusName("org.kde.Shutdown")
        }
        bus.connect().apply {
            exportObject(object : ScreenSaverLockIface {
                override fun getObjectPath() = "/ScreenSaver"
                override fun Lock() { calls += "lock" }
            })
            requestBusName("org.freedesktop.ScreenSaver")
        }
        bus.connect().apply {
            exportObject(object : Login1Manager {
                override fun getObjectPath() = "/org/freedesktop/login1"
                override fun Suspend(interactive: Boolean) { calls += "suspend $interactive" }
                override fun CanSuspend() = "yes"
            })
            requestBusName("org.freedesktop.login1")
        }
        val t = SessionTopic(session = { bus.connect() }, system = { bus.connect() })
        var state: Map<String, Any?>? = null
        t.start { state = it }
        assertEquals(mapOf("canSleep" to true), state)
        for (a in listOf("logout", "reboot", "shutdown", "sleep")) t.action(a, emptyMap())
        assertNull("nothing without confirmation", calls.poll(300, TimeUnit.MILLISECONDS))
        t.action("lock", emptyMap())
        assertEquals("lock", calls.poll(3, TimeUnit.SECONDS))
        t.action("shutdown", mapOf("confirmed" to true))
        assertEquals("shutdown", calls.poll(3, TimeUnit.SECONDS))
        t.action("sleep", mapOf("confirmed" to true))
        assertEquals("suspend true", calls.poll(3, TimeUnit.SECONDS))
        t.action("format-disk", mapOf("confirmed" to true)) // unknown: nothing
        assertNull(calls.poll(300, TimeUnit.MILLISECONDS))
    }
}
