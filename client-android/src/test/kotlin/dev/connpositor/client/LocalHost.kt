package dev.connpositor.client

import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.TrustedDevices
import java.io.File

/**
 * The host running on this computer, for integration tests. They run as the same user as the host
 * (who could edit its trust list anyway), so they pair themselves the way connpositor-probe does.
 */
object LocalHost {
    private val dir = File(System.getProperty("user.home"), ".config/connpositor")

    val identity: Identity by lazy {
        Identity.loadOrCreate(dir, "jvm-test", "connpositor tests").also {
            val trusted = TrustedDevices(File(dir, "devices.conf"))
            if (!trusted.contains(it.fingerprint)) trusted.add(it.fingerprint, "connpositor tests (this computer)")
        }
    }

    val hostFingerprint: String get() = Identity.load(File(dir, "host.key"), File(dir, "host.crt")).fingerprint

    fun params() = ConnectParams("127.0.0.1", 47700, hostFingerprint, name = "this computer")
}
