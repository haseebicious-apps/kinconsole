package io.github.haseebicious.kinconsole.protocol

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Security
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Date
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

data class DeviceIdentityKeyPair(
    val deviceId: String,
    val publicKeyBytes: ByteArray,
    val privateKeyBytes: ByteArray,
) {
    val publicKeyBase64: String
        get() = Base64.getEncoder().encodeToString(publicKeyBytes)

    val privateKeyBase64: String
        get() = Base64.getEncoder().encodeToString(privateKeyBytes)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DeviceIdentityKeyPair) return false
        return deviceId == other.deviceId &&
            publicKeyBytes.contentEquals(other.publicKeyBytes) &&
            privateKeyBytes.contentEquals(other.privateKeyBytes)
    }

    override fun hashCode(): Int {
        var result = deviceId.hashCode()
        result = 31 * result + publicKeyBytes.contentHashCode()
        result = 31 * result + privateKeyBytes.contentHashCode()
        return result
    }
}

data class HotspotTlsIdentity(
    val certificate: X509Certificate,
    val privateKey: PrivateKey,
    val certSha256Hex: String,
    val pkcs12Bytes: ByteArray,
)

object PairingCrypto {
    const val MAX_CLOCK_SKEW_MS = 60_000L
    private val secureRandom = SecureRandom()
    private val bcProvider = BouncyCastleProvider()

    init {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(bcProvider)
        }
    }

    fun generateEd25519KeyPair(): DeviceIdentityKeyPair {
        val gen = Ed25519KeyPairGenerator()
        gen.init(Ed25519KeyGenerationParameters(secureRandom))
        val pair = gen.generateKeyPair()
        val pub = (pair.public as Ed25519PublicKeyParameters).encoded
        val priv = (pair.private as Ed25519PrivateKeyParameters).encoded
        return DeviceIdentityKeyPair(
            deviceId = deviceIdFromPublicKey(pub),
            publicKeyBytes = pub,
            privateKeyBytes = priv,
        )
    }

    fun fromStoredKeys(publicKeyBase64: String, privateKeyBase64: String): DeviceIdentityKeyPair {
        val pub = Base64.getDecoder().decode(publicKeyBase64)
        val priv = Base64.getDecoder().decode(privateKeyBase64)
        require(pub.size == 32) { "Ed25519 public key must be 32 bytes" }
        require(priv.size == 32) { "Ed25519 private key must be 32 bytes" }
        return DeviceIdentityKeyPair(
            deviceId = deviceIdFromPublicKey(pub),
            publicKeyBytes = pub,
            privateKeyBytes = priv,
        )
    }

    /** First 16 lowercase hex chars of SHA-256(raw 32-byte Ed25519 public key). */
    fun deviceIdFromPublicKey(publicKeyBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(publicKeyBytes)
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /**
     * Exact canonical challenge bytes matching Go server `auth.CanonicalChallengeBytes`:
     *   deviceIdUtf8 || nonceBytes || bigEndianInt64(timestampMs)
     */
    fun canonicalChallengeBytes(deviceId: String, nonceBytes: ByteArray, timestampMs: Long): ByteArray {
        val idBytes = deviceId.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(idBytes.size + nonceBytes.size + 8).order(ByteOrder.BIG_ENDIAN)
        buf.put(idBytes)
        buf.put(nonceBytes)
        buf.putLong(timestampMs)
        return buf.array()
    }

    fun signChallenge(
        privateKeyBytes: ByteArray,
        deviceId: String,
        nonceBytes: ByteArray,
        timestampMs: Long,
    ): String {
        val msg = canonicalChallengeBytes(deviceId, nonceBytes, timestampMs)
        val signer = Ed25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(privateKeyBytes, 0))
        signer.update(msg, 0, msg.size)
        return Base64.getEncoder().encodeToString(signer.generateSignature())
    }

    fun verifyChallenge(
        publicKeyBase64: String,
        deviceId: String,
        nonceBytes: ByteArray,
        timestampMs: Long,
        signatureBase64: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (abs(nowMs - timestampMs) > MAX_CLOCK_SKEW_MS) {
            return false
        }
        val pub = runCatching { Base64.getDecoder().decode(publicKeyBase64) }.getOrNull() ?: return false
        if (pub.size != 32) return false
        if (deviceIdFromPublicKey(pub) != deviceId) return false

        val sig = runCatching { Base64.getDecoder().decode(signatureBase64) }.getOrNull() ?: return false
        if (sig.size != 64) return false

        val msg = canonicalChallengeBytes(deviceId, nonceBytes, timestampMs)
        val verifier = Ed25519Signer()
        verifier.init(false, Ed25519PublicKeyParameters(pub, 0))
        verifier.update(msg, 0, msg.size)
        return verifier.verifySignature(sig)
    }

    fun randomNonce(length: Int = 32): ByteArray = ByteArray(length).also { secureRandom.nextBytes(it) }

    /**
     * Generates a 10-year self-signed ECDSA P-256 X.509 certificate for Parent Offline Hotspot Direct Mode.
     */
    fun generateHotspotTlsIdentity(
        householdId: String,
        keystorePassword: CharArray = "kinconsole".toCharArray(),
    ): HotspotTlsIdentity {
        val kpg = KeyPairGenerator.getInstance("EC", bcProvider)
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        val kp = kpg.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 60_000L)
        val notAfter = Date(now + 10L * 365L * 24L * 3600L * 1000L)
        val serial = BigInteger(128, secureRandom).abs()
        val subject = X500Name("CN=KinConsole-Hotspot-$householdId,O=KinConsole")

        val certBuilder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            kp.public,
        )
        val contentSigner = JcaContentSignerBuilder("SHA256withECDSA")
            .setProvider(bcProvider)
            .build(kp.private)

        val cert = JcaX509CertificateConverter()
            .setProvider(bcProvider)
            .getCertificate(certBuilder.build(contentSigner))

        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setKeyEntry("hotspot", kp.private, keystorePassword, arrayOf(cert))
        val out = ByteArrayOutputStream()
        ks.store(out, keystorePassword)

        return HotspotTlsIdentity(
            certificate = cert,
            privateKey = kp.private,
            certSha256Hex = PinnedTlsVerifier.certSha256Hex(cert),
            pkcs12Bytes = out.toByteArray(),
        )
    }

    /** Creates an offline/local 10-minute HMAC-SHA256 enrollment token matching Go's format. */
    fun createEnrollmentToken(
        secret: ByteArray,
        householdId: String,
        ttlSec: Long = 600L,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): String {
        val nonceHex = randomNonce(12).joinToString("") { "%02x".format(it) }
        val exp = nowSec + ttlSec
        val body = "$exp.$nonceHex.$householdId"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        val sigHex = mac.doFinal(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return "$body.$sigHex"
    }

    fun verifyEnrollmentToken(
        secret: ByteArray,
        token: String,
        expectedHouseholdId: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Boolean {
        val parts = token.split('.')
        if (parts.size != 4) return false
        val exp = parts[0].toLongOrNull() ?: return false
        if (nowSec > exp) return false
        if (parts[2] != expectedHouseholdId) return false
        val body = "${parts[0]}.${parts[1]}.${parts[2]}"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        val expected = mac.doFinal(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return MessageDigest.isEqual(expected.toByteArray(), parts[3].toByteArray())
    }
}
