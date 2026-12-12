package dev.connpositor.host

import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface

@DBusInterfaceName("org.kde.Shutdown")
interface KdeShutdownIface : DBusInterface {
    fun logout()
    fun logoutAndReboot()
    fun logoutAndShutdown()
}

@DBusInterfaceName("org.freedesktop.ScreenSaver")
interface ScreenSaverLockIface : DBusInterface {
    fun Lock()
}

@DBusInterfaceName("org.freedesktop.login1.Manager")
interface Login1Manager : DBusInterface {
    fun Suspend(interactive: Boolean)
    fun CanSuspend(): String
}

/**
 * The session actions of Plasma's launcher (lock, log out, restart, shut down, sleep) for the
 * tablet. Plasma's own logout prompt draws only on the laptop's screen, so the tablet asks itself
 * and the host then calls the actions directly (as Plasma does once confirmed): everything but
 * locking needs "confirmed": true, as a remote device cannot undo them.
 *
 * Topic "session": { canSleep }.
 */
class SessionTopic(
    private val session: () -> DBusConnection = { DBusConnectionBuilder.forSessionBus().withShared(false).build() },
    private val system: () -> DBusConnection = { DBusConnectionBuilder.forSystemBus().withShared(false).build() },
) : ShellService.Topic {
    override val name = "session"
    private val log = Log("session")

    override fun start(publish: (Map<String, Any?>) -> Unit) {
        val canSleep = runCatching { system().use { it.getRemoteObject(LOGIN1, "/org/freedesktop/login1", Login1Manager::class.java).CanSuspend() } }.getOrDefault("na")
        publish(mapOf("canSleep" to (canSleep == "yes" || canSleep == "challenge")))
    }

    override fun readOnly(action: String) = false

    override fun action(action: String, args: Map<String, Any?>) {
        if (action != "lock" && args["confirmed"] != true) return log.warn("$action not done: not confirmed")
        log.info("$action (from a device)")
        when (action) {
            "lock" -> session().use { it.getRemoteObject("org.freedesktop.ScreenSaver", "/ScreenSaver", ScreenSaverLockIface::class.java).Lock() }
            "logout" -> session().use { it.getRemoteObject("org.kde.Shutdown", "/Shutdown", KdeShutdownIface::class.java).logout() }
            "reboot" -> session().use { it.getRemoteObject("org.kde.Shutdown", "/Shutdown", KdeShutdownIface::class.java).logoutAndReboot() }
            "shutdown" -> session().use { it.getRemoteObject("org.kde.Shutdown", "/Shutdown", KdeShutdownIface::class.java).logoutAndShutdown() }
            "sleep" -> system().use { it.getRemoteObject(LOGIN1, "/org/freedesktop/login1", Login1Manager::class.java).Suspend(true) }
        }
    }

    private companion object {
        const val LOGIN1 = "org.freedesktop.login1"
    }
}
