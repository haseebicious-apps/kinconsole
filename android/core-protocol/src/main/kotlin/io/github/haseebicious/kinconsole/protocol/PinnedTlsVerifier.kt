package io.github.haseebicious.kinconsole.protocol

import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * Strict TLS pinning and RFC 1918 enforcement for Offline Hotspot Direct Mode.
 * Accepts ONLY peers presenting the exact QR-pinned SHA-256 certificate fingerprint
 * AND reachable strictly on an RFC 1918 private IPv4 address.
 */
object PinnedTlsVerifier {

    fun certSha256Hex(cert: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Returns true ONLY for strict dotted-quad IPv4 literals in:
     *   - 10.0.0.0/8
     *   - 172.16.0.0/12
     *   - 192.168.0.0/16
     */
    fun isRfc1918PrivateIpv4(host: String): Boolean {
        val parts = host.trim().split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || (part.length > 1 && part.startsWith('0'))) return false
            val v = part.toIntOrNull() ?: return false
            if (v !in 0..255) return false
            octets[i] = v
        }
        return when {
            octets[0] == 10 -> true
            octets[0] == 172 && octets[1] in 16..31 -> true
            octets[0] == 192 && octets[1] == 168 -> true
            else -> false
        }
    }

    fun verifyPeer(hostname: String, peerCert: X509Certificate, expectedSha256Hex: String): Boolean {
        if (!isRfc1918PrivateIpv4(hostname)) return false
        val normalizedExpected = expectedSha256Hex.trim().lowercase().replace(":", "")
        if (normalizedExpected.length != 64) return false
        val actual = certSha256Hex(peerCert)
        return MessageDigest.isEqual(
            actual.toByteArray(Charsets.UTF_8),
            normalizedExpected.toByteArray(Charsets.UTF_8),
        )
    }

    class TrustManager(expectedSha256Hex: String) : X509TrustManager {
        private val normalizedExpected = expectedSha256Hex.trim().lowercase().replace(":", "")

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("Client certificates not used")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            if (chain.isNullOrEmpty()) {
                throw CertificateException("Empty server certificate chain")
            }
            val leaf = chain[0]
            val actual = certSha256Hex(leaf)
            val match = MessageDigest.isEqual(
                actual.toByteArray(Charsets.UTF_8),
                normalizedExpected.toByteArray(Charsets.UTF_8),
            )
            if (!match) {
                throw CertificateException("Pinned hotspot certificate fingerprint mismatch")
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    class HotspotHostnameVerifier(private val expectedSha256Hex: String) : HostnameVerifier {
        override fun verify(hostname: String?, session: SSLSession?): Boolean {
            if (hostname.isNullOrBlank() || session == null) return false
            val certs = runCatching { session.peerCertificates }.getOrNull() ?: return false
            val leaf = certs.firstOrNull() as? X509Certificate ?: return false
            return verifyPeer(hostname, leaf, expectedSha256Hex)
        }
    }

    fun createPinnedSocketFactory(expectedSha256Hex: String): Pair<SSLSocketFactory, X509TrustManager> {
        val tm = TrustManager(expectedSha256Hex)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(tm), SecureRandom())
        return ctx.socketFactory to tm
    }
}
