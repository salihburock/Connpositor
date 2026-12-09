package dev.connpositor.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import kotlin.concurrent.thread

class SecurityTest {
    private val host = Identity.generate("test host")
    private val client = Identity.generate("test client")

    @Test
    fun identityPersistsPrivately() {
        val dir = Files.createTempDirectory("connpositor-id").toFile()
        val a = Identity.loadOrCreate(dir, "host", "laptop")
        val b = Identity.loadOrCreate(dir, "host", "laptop")
        assertEquals(a.fingerprint, b.fingerprint)
        assertEquals(64, a.fingerprint.length)
        val perms = Files.getPosixFilePermissions(File(dir, "host.key").toPath())
        assertEquals(PosixFilePermissions.fromString("rw-------"), perms)
        a.certificate.verify(a.certificate.publicKey) // properly self-signed
        dir.deleteRecursively()
    }

    /** Runs a host-side TLS accept (as the Connpositor host does) and returns the client's fingerprint. */
    private fun serve(server: ServerSocket): CompletableFuture<String> {
        val seen = CompletableFuture<String>()
        thread(isDaemon = true) {
            try {
                server.accept().use { raw ->
                    val first = raw.getInputStream().read()
                    assertTrue(Tls.looksLikeTls(first))
                    val tls = Tls.serverSocket(Tls.context(host, AnyCertificate()), raw, byteArrayOf(first.toByte()).inputStream())
                    tls.startHandshake()
                    val fp = Identity.fingerprint(Tls.peerCertificate(tls))
                    FrameWriter(tls.outputStream).write(Message.Hello(PROTOCOL_VERSION, "laptop", Rect(0, 0, 1, 1), 1f))
                    seen.complete(fp)
                    FrameReader(tls.inputStream).read()
                }
            } catch (e: Exception) {
                seen.completeExceptionally(e)
            }
        }
        return seen
    }

    @Test
    fun pinnedHandshakeAuthenticatesBothSides() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val seen = serve(server)
            val raw = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            val tls = Tls.clientSocket(Tls.context(client, PinnedCertificate(host.fingerprint)), raw, "127.0.0.1", server.localPort)
            tls.startHandshake()
            assertEquals(host.fingerprint, Identity.fingerprint(Tls.peerCertificate(tls)))
            assertTrue(tls.session.protocol, tls.session.protocol == "TLSv1.3")
            val hello = FrameReader(tls.inputStream).read() as Message.Hello
            assertEquals("laptop", hello.hostName)
            assertEquals(client.fingerprint, seen.get(5, TimeUnit.SECONDS))
            tls.close()
        }
    }

    @Test
    fun wrongHostIsRefusedByThePin() {
        val impostor = Identity.generate("impostor")
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            serve(server)
            val pin = PinnedCertificate(impostor.fingerprint)
            val raw = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            val tls = Tls.clientSocket(Tls.context(client, pin), raw, "127.0.0.1", server.localPort)
            val e = runCatching { tls.startHandshake() }.exceptionOrNull()
            assertTrue("$e", e is SSLHandshakeException)
            assertEquals(host.fingerprint, pin.mismatch)
            raw.close()
        }
    }

    @Test
    fun pairingCodeMatchesOnlyForTheSameKeysAndNonces() {
        val nc = PairingCode.nonce()
        val nh = PairingCode.nonce()
        val code = PairingCode.code(host.publicKeyBytes, client.publicKeyBytes, nc, nh)
        assertTrue(code.matches(Regex("\\d{6}")))
        assertEquals(code, PairingCode.code(host.publicKeyBytes, client.publicKeyBytes, nc, nh))
        val mitm = Identity.generate("mitm")
        assertNotEquals(code, PairingCode.code(mitm.publicKeyBytes, client.publicKeyBytes, nc, nh))
        assertNotEquals(code, PairingCode.code(host.publicKeyBytes, client.publicKeyBytes, PairingCode.nonce(), nh))
        assertEquals("042 917", PairingCode.display("042917"))
    }

    @Test
    fun commitmentBindsTheNonce() {
        val n = PairingCode.nonce()
        val c = PairingCode.commitment(n)
        assertTrue(PairingCode.verify(c, n))
        assertFalse(PairingCode.verify(c, PairingCode.nonce()))
        assertFalse(PairingCode.verify(c, n.copyOf(16)))
    }

    @Test
    fun trustedDevicesSeeChangesMadeByAnotherProcess() {
        val dir = Files.createTempDirectory("connpositor-trust").toFile()
        val file = File(dir, "devices.conf")
        val running = TrustedDevices(file)
        val cli = TrustedDevices(file)
        running.add(client.fingerprint, "POCO X3 NFC")
        assertTrue(cli.contains(client.fingerprint))
        assertEquals("POCO X3 NFC", cli.find(client.fingerprint)?.name)
        Thread.sleep(20) // a different mtime/size for the change detection
        assertEquals(1, cli.remove(listOf(client.fingerprint)))
        assertFalse(running.contains(client.fingerprint))
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file.toPath()))
        dir.deleteRecursively()
    }
}
