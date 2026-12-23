package io.github.haseebicious.kinconsole.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.cert.CertificateException

class PinnedTlsVerifierTest {

    @Test
    fun acceptsMatchingFingerprintOnRfc1918AndRejectsMismatchOrPublicIp() {
        val tls1 = PairingCrypto.generateHotspotTlsIdentity("home-1")
        val tls2 = PairingCrypto.generateHotspotTlsIdentity("home-2")

        // Valid RFC 1918 private IPs with matching cert fingerprint
        assertTrue(PinnedTlsVerifier.verifyPeer("192.168.43.1", tls1.certificate, tls1.certSha256Hex))
        assertTrue(PinnedTlsVerifier.verifyPeer("10.0.0.1", tls1.certificate, tls1.certSha256Hex))
        assertTrue(PinnedTlsVerifier.verifyPeer("172.16.12.1", tls1.certificate, tls1.certSha256Hex))
        assertTrue(PinnedTlsVerifier.verifyPeer("172.31.255.1", tls1.certificate, tls1.certSha256Hex))

        // Reject mismatched fingerprint on RFC 1918 IP
        assertFalse(PinnedTlsVerifier.verifyPeer("192.168.43.1", tls2.certificate, tls1.certSha256Hex))

        // Reject public IPs even with matching fingerprint
        assertFalse(PinnedTlsVerifier.verifyPeer("8.8.8.8", tls1.certificate, tls1.certSha256Hex))
        assertFalse(PinnedTlsVerifier.verifyPeer("1.1.1.1", tls1.certificate, tls1.certSha256Hex))
        assertFalse(PinnedTlsVerifier.verifyPeer("172.32.0.1", tls1.certificate, tls1.certSha256Hex))
        assertFalse(PinnedTlsVerifier.verifyPeer("192.169.1.1", tls1.certificate, tls1.certSha256Hex))
        assertFalse(PinnedTlsVerifier.verifyPeer("kc.example.com", tls1.certificate, tls1.certSha256Hex))

        // TrustManager throws CertificateException on mismatch
        val tm = PinnedTlsVerifier.TrustManager(tls1.certSha256Hex)
        tm.checkServerTrusted(arrayOf(tls1.certificate), "ECDHE_ECDSA")
        try {
            tm.checkServerTrusted(arrayOf(tls2.certificate), "ECDHE_ECDSA")
            fail("Expected CertificateException for mismatched pinned cert")
        } catch (_: CertificateException) {
            // expected
        }
    }
}
