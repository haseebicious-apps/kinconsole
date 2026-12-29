package io.github.haseebicious.kinconsole.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PairingCryptoTest {

    @Test
    fun ed25519ChallengeSignVerifyAndSkewRejection() {
        val kp = PairingCrypto.generateEd25519KeyPair()
        assertEquals(16, kp.deviceId.length)
        assertEquals(32, kp.publicKeyBytes.size)

        val nonce = PairingCrypto.randomNonce(32)
        val now = 1766500000000L
        val sig = PairingCrypto.signChallenge(kp.privateKeyBytes, kp.deviceId, nonce, now)

        assertTrue(PairingCrypto.verifyChallenge(kp.publicKeyBase64, kp.deviceId, nonce, now, sig, now + 5_000L))
        assertTrue(PairingCrypto.verifyChallenge(kp.publicKeyBase64, kp.deviceId, nonce, now, sig, now - 59_000L))

        // Reject expired timestamp (>60s skew)
        assertFalse(PairingCrypto.verifyChallenge(kp.publicKeyBase64, kp.deviceId, nonce, now, sig, now + 61_000L))
        assertFalse(PairingCrypto.verifyChallenge(kp.publicKeyBase64, kp.deviceId, nonce, now, sig, now - 61_000L))

        // Reject wrong nonce or device ID
        assertFalse(PairingCrypto.verifyChallenge(kp.publicKeyBase64, kp.deviceId, PairingCrypto.randomNonce(32), now, sig, now))
        assertFalse(PairingCrypto.verifyChallenge(kp.publicKeyBase64, "0000000000000000", nonce, now, sig, now))
    }

    @Test
    fun qrPairingRoundTripAndCorruptionRejection() {
        val parentKp = PairingCrypto.generateEd25519KeyPair()
        val hotspotTls = PairingCrypto.generateHotspotTlsIdentity("home-42")
        val payload = PairingQrPayload(
            v = 1,
            brokerWss = "wss://kc.example.com/ws",
            householdId = "home-42",
            enrollmentToken = "1766500600.aabbccddeeff.home-42.deadbeef",
            parentPubkey = parentKp.publicKeyBase64,
            hotspotCertSha256 = hotspotTls.certSha256Hex,
            hotspotPort = 8443,
        )

        val encoded = QrPairingCodec.encode(payload)
        assertTrue(encoded.startsWith("KC1:"))
        val decoded = QrPairingCodec.decode(encoded)
        assertEquals(payload, decoded)

        // Reject wrong prefix
        assertThrowsIllegalArg { QrPairingCodec.decode("BAD:" + encoded.removePrefix("KC1:")) }
        // Reject corrupted deflate payload
        assertThrowsIllegalArg { QrPairingCodec.decode("KC1:not_valid_deflate_payload_12345") }
        // Reject truncated stream
        assertThrowsIllegalArg { QrPairingCodec.decode(encoded.dropLast(8)) }

        // Local-only QR pairing (empty cloud brokerWss + RFC 1918 local_host) succeeds
        val localOnly = payload.copy(brokerWss = "", localHost = "192.168.1.42")
        assertEquals(localOnly, QrPairingCodec.decode(QrPairingCodec.encode(localOnly)))

        // Reject public IP in local_host
        val badLocal = payload.copy(brokerWss = "", localHost = "8.8.8.8")
        assertThrowsIllegalArg { QrPairingCodec.decode(QrPairingCodec.encode(badLocal)) }
    }

    private fun assertThrowsIllegalArg(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
