package dev.connpositor.protocol

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.math.BigInteger
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Properties
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/*
 * Security model (see docs/security.md):
 * - Every device (host, phone, probe) has its own EC P-256 key and a self-signed certificate.
 * - Every connection is TLS (1.3 preferred) with certificates on both sides.
 * - Trust is decided only by the SHA-256 fingerprint of the peer's public key as seen in the TLS
 *   handshake, never by a name or id the peer claims.
 * - Pairing proves there is no one in the middle: both screens show a 6-digit code derived from
 *   both public keys and a nonce from each side, the host's nonce committed to before the client
 *   sends its own, so an attacker in the middle gets one guess in a million.
 */

/** A device's key pair and self-signed certificate. */
class Identity(val privateKey: PrivateKey, val certificate: X509Certificate) {
    /** SHA-256 of the DER SubjectPublicKeyInfo, lowercase hex (64 characters). */
    val fingerprint: String = fingerprint(certificate)

    /** DER SubjectPublicKeyInfo (what the pairing code is computed over). */
    val publicKeyBytes: ByteArray get() = certificate.publicKey.encoded

    companion object {
        /** Loads `<name>.key` / `<name>.crt` from [dir], creating them (mode 600) the first time. */
        fun loadOrCreate(dir: File, name: String, commonName: String): Identity {
            val keyFile = File(dir, "$name.key")
            val certFile = File(dir, "$name.crt")
            if (keyFile.isFile && certFile.isFile) {
                runCatching { return load(keyFile, certFile) }
            }
            val id = generate(commonName)
            dir.mkdirs()
            writePrivate(keyFile, pem("PRIVATE KEY", id.privateKey.encoded))
            writePrivate(certFile, pem("CERTIFICATE", id.certificate.encoded))
            return id
        }

        fun load(keyFile: File, certFile: File): Identity {
            val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(unpem(keyFile.readText())))
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(unpem(certFile.readText()).inputStream()) as X509Certificate
            return Identity(key, cert)
        }

        fun generate(commonName: String): Identity {
            val gen = KeyPairGenerator.getInstance("EC")
            gen.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
            val pair = gen.generateKeyPair()
            val sigAlg = Der.seq(Der.oid("1.2.840.10045.4.3.2")) // ecdsa-with-SHA256
            val name = Der.seq(Der.set(Der.seq(Der.oid("2.5.4.3"), Der.utf8(commonName.take(64)))))
            val now = ZonedDateTime.now(ZoneOffset.UTC).withNano(0)
            val tbs = Der.seq(
                Der.explicit(0, Der.int(BigInteger.valueOf(2))), // X.509 v3
                Der.int(BigInteger(1, ByteArray(16).also { SecureRandom().nextBytes(it) })),
                sigAlg,
                name,
                // No meaningful expiry (RFC 5280 4.1.2.5): trust is pinned, not time-based.
                Der.seq(Der.time(now.minusDays(1)), Der.time(ZonedDateTime.of(9999, 12, 31, 23, 59, 59, 0, ZoneOffset.UTC))),
                name,
                pair.public.encoded,
            )
            val sig = Signature.getInstance("SHA256withECDSA").run {
                initSign(pair.private)
                update(tbs)
                sign()
            }
            val der = Der.seq(tbs, sigAlg, Der.bitString(sig))
            val cert = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
            return Identity(pair.private, cert)
        }

        fun fingerprint(cert: X509Certificate): String = sha256(cert.publicKey.encoded).hex()

        /** First 16 hex digits in groups of four, for people to compare or recognise. */
        fun shortFingerprint(fp: String): String = fp.take(16).chunked(4).joinToString(" ")

        private fun pem(type: String, der: ByteArray): String =
            "-----BEGIN $type-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) +
                "\n-----END $type-----\n"

        private fun unpem(text: String): ByteArray =
            Base64.getMimeDecoder().decode(text.lines().filterNot { it.startsWith("-----") }.joinToString(""))

        private fun writePrivate(file: File, text: String) {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText("")
            runCatching { Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-------")) }
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }
}

/** TLS contexts and sockets for Connpositor connections (no CA, no hostname checks: pinning). */
object Tls {
    private val PROTOCOLS = listOf("TLSv1.3", "TLSv1.2")

    fun context(identity: Identity, trust: X509ExtendedTrustManager): SSLContext =
        SSLContext.getInstance("TLS").apply { init(arrayOf(IdentityKeyManager(identity)), arrayOf(trust), SecureRandom()) }

    /**
     * Host side: TLS over an accepted connection whose first bytes ([consumed]) were already read
     * (to tell a TLS client from an outdated plaintext one). The client must present a certificate;
     * whether it is trusted is decided afterwards from its fingerprint.
     */
    fun serverSocket(ctx: SSLContext, raw: Socket, consumed: InputStream?): SSLSocket {
        val s = ctx.socketFactory.createSocket(raw, consumed, true) as SSLSocket
        s.useClientMode = false
        s.needClientAuth = true
        s.enabledProtocols = PROTOCOLS.filter { it in s.supportedProtocols }.toTypedArray()
        return s
    }

    fun clientSocket(ctx: SSLContext, raw: Socket, host: String, port: Int): SSLSocket {
        val s = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        s.useClientMode = true
        s.enabledProtocols = PROTOCOLS.filter { it in s.supportedProtocols }.toTypedArray()
        return s
    }

    fun peerCertificate(s: SSLSocket): X509Certificate = s.session.peerCertificates[0] as X509Certificate

    /** True if [first] can start a TLS record carrying a handshake (a ClientHello). */
    fun looksLikeTls(first: Int): Boolean = first == 0x16
}

/** Accepts any certificate in the handshake; the caller decides by fingerprint afterwards. */
class AnyCertificate : X509ExtendedTrustManager() {
    private fun check(chain: Array<out X509Certificate>?) {
        if (chain.isNullOrEmpty()) throw CertificateException("no certificate")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Accepts only the peer whose public-key fingerprint is [expected] (a paired device). */
class PinnedCertificate(private val expected: String) : X509ExtendedTrustManager() {
    /** The fingerprint that was presented instead, if the handshake failed on a mismatch. */
    @Volatile var mismatch: String? = null
        private set

    private fun check(chain: Array<out X509Certificate>?) {
        if (chain.isNullOrEmpty()) throw CertificateException("no certificate")
        val fp = Identity.fingerprint(chain[0])
        if (!MessageDigest.isEqual(fp.toByteArray(), expected.toByteArray())) {
            mismatch = fp
            throw CertificateException("certificate does not match the paired device")
        }
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Presents [identity] as both client and server certificate (EC only). */
private class IdentityKeyManager(private val identity: Identity) : X509ExtendedKeyManager() {
    private val alias = "connpositor"
    private fun ec(keyType: String?) = keyType == null || keyType.startsWith("EC")

    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = if (ec(keyType)) arrayOf(alias) else null
    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = if (ec(keyType)) arrayOf(alias) else null
    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
        if (keyType == null || keyType.any { ec(it) }) alias else null
    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = if (ec(keyType)) alias else null
    override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) =
        chooseClientAlias(keyType, issuers, null)
    override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) =
        chooseServerAlias(keyType, issuers, null)
    override fun getCertificateChain(alias: String?) = if (alias == this.alias) arrayOf(identity.certificate) else null
    override fun getPrivateKey(alias: String?) = if (alias == this.alias) identity.privateKey else null
}

/**
 * Pairing code (numeric comparison, as in Bluetooth Secure Simple Pairing): the host commits to
 * its nonce, the client sends its nonce, the host reveals its nonce, and both show
 * code(hostKey, clientKey, clientNonce, hostNonce). A device in the middle sees two different key
 * pairs and must commit before learning the other side's nonce, so it cannot make the two codes
 * equal except by a one-in-a-million guess.
 */
object PairingCode {
    const val NONCE_BYTES = 32

    fun nonce(): ByteArray = ByteArray(NONCE_BYTES).also { SecureRandom().nextBytes(it) }

    fun commitment(nonce: ByteArray): ByteArray = sha256("connpositor-pair-commit-v1".toByteArray() + nonce)

    fun verify(commitment: ByteArray, nonce: ByteArray): Boolean =
        nonce.size == NONCE_BYTES && MessageDigest.isEqual(commitment, commitment(nonce))

    /** Six digits, e.g. "042917". */
    fun code(hostKey: ByteArray, clientKey: ByteArray, clientNonce: ByteArray, hostNonce: ByteArray): String {
        val h = sha256(
            "connpositor-pair-code-v1".toByteArray() + lengthPrefixed(hostKey) + lengthPrefixed(clientKey) +
                lengthPrefixed(clientNonce) + lengthPrefixed(hostNonce),
        )
        val n = ((h[0].toLong() and 0xff) shl 24) or ((h[1].toLong() and 0xff) shl 16) or
            ((h[2].toLong() and 0xff) shl 8) or (h[3].toLong() and 0xff)
        return (n % 1_000_000).toString().padStart(6, '0')
    }

    /** "042917" -> "042 917". */
    fun display(code: String): String = code.take(3) + " " + code.drop(3)

    private fun lengthPrefixed(b: ByteArray): ByteArray =
        byteArrayOf((b.size ushr 24).toByte(), (b.size ushr 16).toByte(), (b.size ushr 8).toByte(), b.size.toByte()) + b
}

/**
 * Devices a host trusts (`~/.config/connpositor/devices.conf`): fingerprint -> "pairedAtMillis name".
 * Re-read when the file changes, so `connpositor-host unpair` takes effect on the running host.
 */
class TrustedDevices(private val file: File) {
    data class Device(val fingerprint: String, val name: String, val pairedAt: Long)

    private var loadedStamp = Long.MIN_VALUE
    private var devices: Map<String, Device> = emptyMap()

    @Synchronized
    fun all(): List<Device> {
        reloadIfChanged()
        return devices.values.sortedBy { it.pairedAt }
    }

    fun contains(fingerprint: String): Boolean = all().any { it.fingerprint == fingerprint }

    fun find(fingerprint: String): Device? = all().firstOrNull { it.fingerprint == fingerprint }

    @Synchronized
    fun add(fingerprint: String, name: String) {
        reloadIfChanged()
        devices = devices + (fingerprint to Device(fingerprint, name.replace('\n', ' ').take(100), System.currentTimeMillis()))
        save()
    }

    @Synchronized
    fun remove(fingerprints: Collection<String>): Int {
        reloadIfChanged()
        val before = devices.size
        devices = devices - fingerprints.toSet()
        save()
        return before - devices.size
    }

    private fun stamp(): Long = if (file.isFile) file.lastModified() xor file.length() else -1

    private fun reloadIfChanged() {
        val s = stamp()
        if (s == loadedStamp) return
        loadedStamp = s
        val props = Properties()
        if (file.isFile) runCatching { file.reader().use { props.load(it) } }
        devices = props.stringPropertyNames()
            .filter { it.matches(Regex("[0-9a-f]{64}")) }
            .associateWith { fp ->
                val v = props.getProperty(fp)
                Device(fp, v.substringAfter(' ', ""), v.substringBefore(' ').toLongOrNull() ?: 0)
            }
    }

    private fun save() {
        val props = Properties()
        devices.values.forEach { props.setProperty(it.fingerprint, "${it.pairedAt} ${it.name}") }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText("")
        runCatching { Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-------")) }
        tmp.writer().use { props.store(it, "Devices paired with this Connpositor host (fingerprint = paired-at name)") }
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
        loadedStamp = stamp()
    }
}

internal fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

internal fun ByteArray.hex(): String {
    val digits = "0123456789abcdef"
    val sb = StringBuilder(size * 2)
    for (b in this) {
        sb.append(digits[(b.toInt() shr 4) and 0xf]).append(digits[b.toInt() and 0xf])
    }
    return sb.toString()
}

/** The little DER needed for a self-signed certificate. */
internal object Der {
    fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        val n = content.size
        when {
            n < 0x80 -> out.write(n)
            n < 0x100 -> { out.write(0x81); out.write(n) }
            n < 0x10000 -> { out.write(0x82); out.write(n shr 8); out.write(n and 0xff) }
            else -> { out.write(0x83); out.write(n shr 16); out.write((n shr 8) and 0xff); out.write(n and 0xff) }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun concat(parts: Array<out ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    fun seq(vararg parts: ByteArray) = tlv(0x30, concat(parts))
    fun set(vararg parts: ByteArray) = tlv(0x31, concat(parts))
    fun int(v: BigInteger) = tlv(0x02, v.toByteArray())
    fun utf8(s: String) = tlv(0x0c, s.toByteArray(Charsets.UTF_8))
    fun bitString(b: ByteArray) = tlv(0x03, byteArrayOf(0) + b)
    fun explicit(n: Int, content: ByteArray) = tlv(0xa0 + n, content)

    fun oid(dotted: String): ByteArray {
        val arcs = dotted.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        out.write((arcs[0] * 40 + arcs[1]).toInt())
        for (arc in arcs.drop(2)) {
            val groups = ArrayList<Int>()
            var v = arc
            do {
                groups += (v and 0x7f).toInt()
                v = v shr 7
            } while (v > 0)
            for (i in groups.indices.reversed()) out.write(groups[i] or if (i > 0) 0x80 else 0)
        }
        return tlv(0x06, out.toByteArray())
    }

    /** UTCTime before 2050, GeneralizedTime from then on (RFC 5280 4.1.2.5). */
    fun time(t: ZonedDateTime): ByteArray =
        if (t.year < 2050) tlv(0x17, DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").format(t).toByteArray())
        else tlv(0x18, DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'").format(t).toByteArray())
}
