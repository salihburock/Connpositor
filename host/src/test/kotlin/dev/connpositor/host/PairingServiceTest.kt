package dev.connpositor.host

import dev.connpositor.protocol.AnyCertificate
import dev.connpositor.protocol.FrameReader
import dev.connpositor.protocol.FrameWriter
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.Message
import dev.connpositor.protocol.PROTOCOL_VERSION
import dev.connpositor.protocol.PairingCode
import dev.connpositor.protocol.PinnedCertificate
import dev.connpositor.protocol.Tls
import dev.connpositor.protocol.TrustedDevices
import dev.connpositor.protocol.VideoCodec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The pairing exchange end to end over real TLS, with a scripted "person at the computer". */
class PairingServiceTest {
    private val dir: File = Files.createTempDirectory("connpositor-pairing").toFile()
    private val hostId = Identity.generate("host")
    private val trusted = TrustedDevices(File(dir, "devices.conf"))

    /** What the person at the computer does: answer (or not) after seeing the code. */
    private class ScriptedPrompt(val answer: Boolean?, val delayMs: Long = 0) : PairingPrompt {
        val shownCode = CompletableFuture<String>()
        val withdrawn = CountDownLatch(1)
        override fun ask(deviceName: String, address: String, code: String, onDecision: (Boolean) -> Unit): AutoCloseable {
            shownCode.complete(code)
            if (answer != null) thread(isDaemon = true) {
                Thread.sleep(delayMs)
                onDecision(answer)
            }
            return AutoCloseable { withdrawn.countDown() }
        }
    }

    private class Outcome(val hostResult: Boolean, val clientCode: String?, val result: Message.PairResult?, val clientId: Identity)

    /** Runs host-side [PairingService.pair] against a client that confirms with [clientAnswer]. */
    private fun run(prompt: PairingPrompt, clientAnswer: Boolean, enabled: Boolean = true): Outcome {
        val service = PairingService({ enabled }, { "laptop" }, hostId, trusted, prompt)
        val clientId = Identity.generate("phone")
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val hostSide = CompletableFuture<Boolean>()
            thread(isDaemon = true) {
                try {
                    server.accept().use { raw ->
                        val tls = Tls.serverSocket(Tls.context(hostId, AnyCertificate()), raw, null)
                        tls.startHandshake()
                        val peer = Tls.peerCertificate(tls)
                        val reader = FrameReader(tls.inputStream)
                        val hello = reader.read() as Message.ClientHello
                        hostSide.complete(
                            service.pair(hello.deviceName, "127.0.0.1", Identity.fingerprint(peer), peer.publicKey.encoded, reader, FrameWriter(tls.outputStream), raw),
                        )
                        Thread.sleep(200)
                    }
                } catch (e: Exception) {
                    hostSide.completeExceptionally(e)
                }
            }
            val raw = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            // Pairing: the client does not know the host yet; the code is what protects it.
            val tls = Tls.clientSocket(Tls.context(clientId, AnyCertificate()), raw, "127.0.0.1", server.localPort)
            tls.startHandshake()
            val hostKey = Tls.peerCertificate(tls).publicKey.encoded
            val writer = FrameWriter(tls.outputStream)
            val reader = FrameReader(tls.inputStream)
            writer.write(Message.ClientHello(PROTOCOL_VERSION, true, "Test phone", 1, 1, 1f, listOf(VideoCodec.H264), 1))
            var code: String? = null
            var result: Message.PairResult? = null
            when (val first = reader.read()) {
                is Message.PairResult -> result = first
                is Message.PairCommit -> {
                    val nonce = PairingCode.nonce()
                    writer.write(Message.PairNonce(nonce))
                    val reveal = reader.read() as Message.PairReveal
                    assertTrue(PairingCode.verify(first.commitment, reveal.nonce))
                    code = PairingCode.display(PairingCode.code(hostKey, clientId.publicKeyBytes, nonce, reveal.nonce))
                    if (clientAnswer) {
                        // As the app does: confirm once the computer has accepted.
                        result = reader.read() as? Message.PairResult
                        if (result?.accepted == true) writer.write(Message.PairConfirm(true))
                    } else {
                        writer.write(Message.PairConfirm(false))
                    }
                }
                else -> error("unexpected $first")
            }
            val hostResult = hostSide.get(10, TimeUnit.SECONDS)
            raw.close()
            return Outcome(hostResult, code, result, clientId)
        }
    }

    @After
    fun cleanup() {
        dir.deleteRecursively()
    }

    @Test
    fun bothAcceptAndSeeTheSameCode() {
        val prompt = ScriptedPrompt(answer = true, delayMs = 300)
        val o = run(prompt, clientAnswer = true)
        assertTrue(o.hostResult)
        assertEquals(true, o.result?.accepted)
        assertEquals(prompt.shownCode.get(1, TimeUnit.SECONDS), o.clientCode)
        assertTrue(trusted.contains(o.clientId.fingerprint))
        assertTrue("notification withdrawn", prompt.withdrawn.await(1, TimeUnit.SECONDS))
    }

    @Test
    fun rejectedOnTheComputer() {
        val o = run(ScriptedPrompt(answer = false), clientAnswer = true)
        assertFalse(o.hostResult)
        assertEquals(false, o.result?.accepted)
        assertFalse(trusted.contains(o.clientId.fingerprint))
    }

    @Test
    fun cancelledOnTheDevice() {
        val prompt = ScriptedPrompt(answer = null) // nobody answers on the computer
        val o = run(prompt, clientAnswer = false)
        assertFalse(o.hostResult)
        assertFalse(trusted.contains(o.clientId.fingerprint))
        assertTrue("notification withdrawn", prompt.withdrawn.await(1, TimeUnit.SECONDS))
    }

    @Test
    fun deviceThatGoesAwayWithdrawsTheRequest() {
        // Nobody answers on the computer and the device disconnects: the request must not linger.
        val prompt = ScriptedPrompt(answer = null)
        val service = PairingService({ true }, { "laptop" }, hostId, trusted, prompt)
        val clientId = Identity.generate("phone")
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val hostSide = CompletableFuture<Boolean>()
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { raw ->
                        val tls = Tls.serverSocket(Tls.context(hostId, AnyCertificate()), raw, null)
                        tls.startHandshake()
                        val peer = Tls.peerCertificate(tls)
                        val reader = FrameReader(tls.inputStream)
                        reader.read()
                        hostSide.complete(service.pair("phone", "127.0.0.1", Identity.fingerprint(peer), peer.publicKey.encoded, reader, FrameWriter(tls.outputStream), raw))
                    }
                }.onFailure { hostSide.completeExceptionally(it) }
            }
            val raw = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            val tls = Tls.clientSocket(Tls.context(clientId, AnyCertificate()), raw, "127.0.0.1", server.localPort)
            tls.startHandshake()
            val writer = FrameWriter(tls.outputStream)
            val reader = FrameReader(tls.inputStream)
            writer.write(Message.ClientHello(PROTOCOL_VERSION, true, "phone", 1, 1, 1f, listOf(VideoCodec.H264), 1))
            reader.read() as Message.PairCommit
            writer.write(Message.PairNonce(PairingCode.nonce()))
            reader.read() as Message.PairReveal
            prompt.shownCode.get(2, TimeUnit.SECONDS)
            raw.close()
            assertFalse(hostSide.get(3, TimeUnit.SECONDS))
            assertTrue("notification withdrawn", prompt.withdrawn.await(1, TimeUnit.SECONDS))
        }
    }

    @Test
    fun earlyConfirmationIsNotEnough() {
        // A device that "confirms" before the computer accepted must not get trusted.
        val prompt = ScriptedPrompt(answer = true, delayMs = 1500)
        val service = PairingService({ true }, { "laptop" }, hostId, trusted, prompt)
        val clientId = Identity.generate("phone")
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val hostSide = CompletableFuture<Boolean>()
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { raw ->
                        val tls = Tls.serverSocket(Tls.context(hostId, AnyCertificate()), raw, null)
                        tls.startHandshake()
                        val peer = Tls.peerCertificate(tls)
                        val reader = FrameReader(tls.inputStream)
                        reader.read()
                        hostSide.complete(service.pair("phone", "127.0.0.1", Identity.fingerprint(peer), peer.publicKey.encoded, reader, FrameWriter(tls.outputStream), raw))
                    }
                }.onFailure { hostSide.completeExceptionally(it) }
            }
            val raw = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            val tls = Tls.clientSocket(Tls.context(clientId, AnyCertificate()), raw, "127.0.0.1", server.localPort)
            tls.startHandshake()
            val writer = FrameWriter(tls.outputStream)
            val reader = FrameReader(tls.inputStream)
            writer.write(Message.ClientHello(PROTOCOL_VERSION, true, "phone", 1, 1, 1f, listOf(VideoCodec.H264), 1))
            reader.read() as Message.PairCommit
            writer.write(Message.PairNonce(PairingCode.nonce()))
            reader.read() as Message.PairReveal
            writer.write(Message.PairConfirm(true))
            assertFalse(hostSide.get(3, TimeUnit.SECONDS))
            assertFalse(trusted.contains(clientId.fingerprint))
            raw.close()
        }
    }

    @Test
    fun refusedWhenPairingIsOff() {
        val o = run(ScriptedPrompt(answer = true), clientAnswer = true, enabled = false)
        assertFalse(o.hostResult)
        assertEquals(false, o.result?.accepted)
        assertTrue(o.result!!.message.contains("pairing=false"))
    }

    @Test
    fun pinnedConnectionAfterPairing() {
        val o = run(ScriptedPrompt(answer = true), clientAnswer = true)
        // Afterwards the device pins the host's key: another key is refused in the handshake.
        val pin = PinnedCertificate(hostId.fingerprint)
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val impostor = Identity.generate("impostor")
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { raw ->
                        Tls.serverSocket(Tls.context(impostor, AnyCertificate()), raw, null).startHandshake()
                    }
                }
            }
            val raw = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            val tls = Tls.clientSocket(Tls.context(o.clientId, pin), raw, "127.0.0.1", server.localPort)
            assertTrue(runCatching { tls.startHandshake() }.isFailure)
            assertEquals(impostor.fingerprint, pin.mismatch)
            raw.close()
        }
    }
}
