package dev.connpositor.client

import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.TrustedDevices
import java.io.File

/**
 * The host running on this computer, for integration tests. They run as the same user as the host
 * (who could edit its trust list anyway), so they pair themselves the way connpositor-probe does.
 */
object LocalHost {
    /** CONNPOSITOR_IT_CONFIG / CONNPOSITOR_IT_PORT: a test host with its own config (default: yours). */
    private val dir = System.getenv("CONNPOSITOR_IT_CONFIG")?.takeIf { it.isNotBlank() }?.let(::File)
        ?: File(System.getProperty("user.home"), ".config/connpositor")
    private val port = System.getenv("CONNPOSITOR_IT_PORT")?.toIntOrNull() ?: 47700

    val identity: Identity by lazy {
        Identity.loadOrCreate(dir, "jvm-test", "connpositor tests").also {
            val trusted = TrustedDevices(File(dir, "devices.conf"))
            if (!trusted.contains(it.fingerprint)) trusted.add(it.fingerprint, "connpositor tests (this computer)")
        }
    }

    val hostFingerprint: String get() = Identity.load(File(dir, "host.key"), File(dir, "host.crt")).fingerprint

    fun params() = ConnectParams("127.0.0.1", port, hostFingerprint, name = "this computer")
}
