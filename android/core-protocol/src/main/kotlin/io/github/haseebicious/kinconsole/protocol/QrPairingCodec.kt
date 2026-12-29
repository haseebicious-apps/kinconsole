package io.github.haseebicious.kinconsole.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater

@Serializable
data class PairingQrPayload(
    val v: Int = ProtocolConstants.VERSION,
    @SerialName("broker_wss") val brokerWss: String = "",
    @SerialName("household_id") val householdId: String,
    @SerialName("enrollment_token") val enrollmentToken: String,
    @SerialName("parent_pubkey") val parentPubkey: String,
    @SerialName("hotspot_cert_sha256") val hotspotCertSha256: String,
    @SerialName("hotspot_port") val hotspotPort: Int = 8443,
    @SerialName("local_host") val localHost: String? = null,
)

object QrPairingCodec {
    const val PREFIX = "KC1:"
    private const val MAX_DECOMPRESSED_BYTES = 16 * 1024

    fun encode(payload: PairingQrPayload): String {
        val jsonBytes = ProtocolJson.encodeToString(payload).toByteArray(Charsets.UTF_8)
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        val output = ByteArrayOutputStream()
        try {
            deflater.setInput(jsonBytes)
            deflater.finish()
            val buf = ByteArray(512)
            while (!deflater.finished()) {
                val count = deflater.deflate(buf)
                if (count > 0) output.write(buf, 0, count)
            }
        } finally {
            deflater.end()
        }
        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(output.toByteArray())
        return PREFIX + b64
    }

    fun decode(raw: String): PairingQrPayload {
        val trimmed = raw.trim()
        require(trimmed.startsWith(PREFIX)) { "Invalid KinConsole QR prefix (expected $PREFIX)" }
        val encodedBody = trimmed.removePrefix(PREFIX)
        require(encodedBody.isNotEmpty()) { "Empty QR payload" }

        val compressed = try {
            Base64.getUrlDecoder().decode(encodedBody)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Corrupted Base64URL QR payload", e)
        }

        val inflater = Inflater()
        val out = ByteArrayOutputStream()
        try {
            inflater.setInput(compressed)
            val buf = ByteArray(512)
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        throw IllegalArgumentException("Truncated or corrupted deflate stream")
                    }
                    break
                }
                if (out.size() + count > MAX_DECOMPRESSED_BYTES) {
                    throw IllegalArgumentException("QR payload exceeds maximum allowed size")
                }
                out.write(buf, 0, count)
            }
        } catch (e: Exception) {
            throw IllegalArgumentException("Failed to decompress QR payload", e)
        } finally {
            inflater.end()
        }

        val payload = try {
            ProtocolJson.decodeFromString<PairingQrPayload>(out.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid JSON in QR payload", e)
        }

        require(payload.v == ProtocolConstants.VERSION) { "Unsupported pairing version: ${payload.v}" }
        require(payload.brokerWss.isEmpty() || payload.brokerWss.startsWith("wss://")) { "Broker URL must use wss://" }
        require(payload.householdId.isNotBlank()) { "household_id must not be blank" }
        require(payload.hotspotCertSha256.length == 64) { "hotspot_cert_sha256 must be 64 hex chars" }
        require(payload.hotspotPort in 1..65535) { "hotspot_port out of range" }
        if (!payload.localHost.isNullOrBlank()) {
            require(PinnedTlsVerifier.isRfc1918PrivateIpv4(payload.localHost)) {
                "local_host must be an RFC 1918 private IPv4 address"
            }
        }
        return payload
    }
}
