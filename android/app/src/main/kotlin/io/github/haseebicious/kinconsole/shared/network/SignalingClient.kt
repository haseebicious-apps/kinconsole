package io.github.haseebicious.kinconsole.shared.network

import io.github.haseebicious.kinconsole.protocol.AuthChallenge
import io.github.haseebicious.kinconsole.protocol.AuthClientFrame
import io.github.haseebicious.kinconsole.protocol.AuthResult
import io.github.haseebicious.kinconsole.protocol.DeviceIdentityKeyPair
import io.github.haseebicious.kinconsole.protocol.Envelope
import io.github.haseebicious.kinconsole.protocol.PairingCrypto
import io.github.haseebicious.kinconsole.protocol.PinnedTlsVerifier
import io.github.haseebicious.kinconsole.protocol.ProtocolJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class ConnectionMode {
    DISCONNECTED,
    CLOUD,
    HOTSPOT_DIRECT,
}

@Serializable
data class TurnIceServerDto(
    val urls: List<String> = emptyList(),
    val username: String? = null,
    val credential: String? = null,
)

@Serializable
data class TurnCredentialsDto(
    val username: String = "",
    val credential: String = "",
    @SerialName("ttl_sec") val ttlSec: Long = 0,
    @SerialName("expires_at") val expiresAt: Long = 0,
    @SerialName("ice_servers") val iceServers: List<TurnIceServerDto> = emptyList(),
)

@Serializable
data class EnrollmentIssueDto(
    @SerialName("household_id") val householdId: String,
    @SerialName("enrollment_token") val enrollmentToken: String,
    @SerialName("expires_at") val expiresAt: Long,
)

@Serializable
data class CloudDeviceDto(
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String = "",
    val role: String = "",
    @SerialName("pubkey_b64") val pubkeyB64: String = "",
    val online: Boolean = false,
    @SerialName("last_seen_at") val lastSeenAt: Long = 0L,
    @SerialName("last_telemetry") val lastTelemetry: io.github.haseebicious.kinconsole.protocol.TelemetryPayload? = null,
)

@Serializable
data class CloudDevicesResponseDto(
    @SerialName("household_id") val householdId: String = "",
    val devices: List<CloudDeviceDto> = emptyList(),
)

class SignalingClient(
    private val identity: DeviceIdentityKeyPair,
    private val role: String,
    private val householdId: String,
    private val deviceName: String,
    private val enrollmentTokenProvider: () -> String?,
    private val onAuthenticated: (ConnectionMode) -> Unit,
    private val onEnrolled: () -> Unit,
    private val onEnvelope: (Envelope) -> Unit,
    private val onDisconnected: (String) -> Unit,
) {
    private var webSocket: WebSocket? = null
    private var activeClient: OkHttpClient? = null
    private val authenticated = AtomicBoolean(false)
    private val manuallyClosed = AtomicBoolean(false)
    @Volatile var currentMode: ConnectionMode = ConnectionMode.DISCONNECTED
        private set

    fun connectCloud(wssUrl: String) {
        disconnect()
        require(wssUrl.startsWith("wss://")) { "Cloud broker URL must use wss://" }
        val client = OkHttpClient.Builder()
            .pingInterval(25, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        openSocket(client, wssUrl, ConnectionMode.CLOUD)
    }

    fun connectHotspotDirect(gatewayIpv4: String, port: Int, pinnedCertSha256: String) {
        disconnect()
        require(PinnedTlsVerifier.isRfc1918PrivateIpv4(gatewayIpv4)) {
            "Hotspot Direct Mode strictly requires an RFC 1918 IPv4 address"
        }
        val (sslFactory, trustManager) = PinnedTlsVerifier.createPinnedSocketFactory(pinnedCertSha256)
        val client = OkHttpClient.Builder()
            .sslSocketFactory(sslFactory, trustManager)
            .hostnameVerifier(PinnedTlsVerifier.HotspotHostnameVerifier(pinnedCertSha256))
            .pingInterval(25, TimeUnit.SECONDS)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        openSocket(client, "wss://$gatewayIpv4:$port/ws", ConnectionMode.HOTSPOT_DIRECT)
    }

    private fun openSocket(client: OkHttpClient, url: String, mode: ConnectionMode) {
        manuallyClosed.set(false)
        activeClient = client
        authenticated.set(false)
        val req = Request.Builder().url(url).build()
        webSocket = client.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (manuallyClosed.get()) return
                    handleIncomingText(webSocket, text, mode)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    if (manuallyClosed.get()) return
                    authenticated.set(false)
                    currentMode = ConnectionMode.DISCONNECTED
                    onDisconnected("Closing ($code): $reason")
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (manuallyClosed.get()) return
                    authenticated.set(false)
                    currentMode = ConnectionMode.DISCONNECTED
                    onDisconnected("Closed ($code): $reason")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (manuallyClosed.get()) return
                    authenticated.set(false)
                    currentMode = ConnectionMode.DISCONNECTED
                    onDisconnected(t.message ?: t.javaClass.simpleName)
                }
            },
        )
    }

    private fun handleIncomingText(ws: WebSocket, text: String, mode: ConnectionMode) {
        val obj = runCatching { ProtocolJson.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        val msgType = obj["type"]?.jsonPrimitive?.content ?: return

        when (msgType) {
            "auth_challenge" -> {
                val challenge = ProtocolJson.decodeFromString<AuthChallenge>(text)
                val nonceBytes = Base64.getDecoder().decode(challenge.nonce)
                val ts = System.currentTimeMillis()
                val sig = PairingCrypto.signChallenge(identity.privateKeyBytes, identity.deviceId, nonceBytes, ts)
                val enrollToken = enrollmentTokenProvider()?.takeIf { it.isNotBlank() }
                val frame = AuthClientFrame(
                    type = if (enrollToken != null) "enroll_request" else "auth_response",
                    deviceId = identity.deviceId,
                    deviceName = deviceName,
                    role = role,
                    householdId = householdId,
                    pubkey = identity.publicKeyBase64,
                    ts = ts,
                    sig = sig,
                    enrollmentToken = enrollToken,
                )
                ws.send(ProtocolJson.encodeToString(frame))
            }

            "auth_ok" -> {
                val res = ProtocolJson.decodeFromString<AuthResult>(text)
                if (res.type == "auth_ok") {
                    authenticated.set(true)
                    currentMode = mode
                    if (!enrollmentTokenProvider().isNullOrBlank()) {
                        onEnrolled()
                    }
                    onAuthenticated(mode)
                }
            }

            "auth_error" -> {
                val res = ProtocolJson.decodeFromString<AuthResult>(text)
                manuallyClosed.set(true)
                authenticated.set(false)
                currentMode = ConnectionMode.DISCONNECTED
                ws.close(1008, res.code ?: "auth_error")
                val detail = res.message?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
                onDisconnected("Auth error (${res.code ?: "unknown"})$detail")
            }

            else -> {
                if (obj.containsKey("v") && obj.containsKey("payload")) {
                    runCatching { Envelope.decode(text) }.onSuccess(onEnvelope)
                }
            }
        }
    }

    fun send(envelope: Envelope): Boolean {
        if (!authenticated.get()) return false
        return webSocket?.send(envelope.encode()) ?: false
    }

    fun isConnected(): Boolean = authenticated.get()

    fun disconnect() {
        manuallyClosed.set(true)
        authenticated.set(false)
        currentMode = ConnectionMode.DISCONNECTED
        webSocket?.close(1000, "disconnect")
        webSocket = null
        activeClient?.dispatcher?.executorService?.shutdown()
        activeClient = null
    }

    suspend fun probeBrokerReachable(wssUrl: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val healthUrl = wssToHttpsBase(wssUrl) + "/healthz"
            val client = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()
            client.newCall(Request.Builder().url(healthUrl).get().build()).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun fetchTurnCredentials(wssUrl: String): TurnCredentialsDto? = withContext(Dispatchers.IO) {
        runCatching {
            val base = wssToHttpsBase(wssUrl)
            val path = "/api/v1/turn-credentials"
            val req = signedRestRequest("GET", base, path, null)
            val client = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string() ?: return@use null
                ProtocolJson.decodeFromString<TurnCredentialsDto>(body)
            }
        }.getOrNull()
    }

    suspend fun requestCloudEnrollmentToken(wssUrl: String): EnrollmentIssueDto? = withContext(Dispatchers.IO) {
        runCatching {
            val base = wssToHttpsBase(wssUrl)
            val path = "/api/v1/enrollments"
            val req = signedRestRequest("POST", base, path, "{}")
            val client = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string() ?: return@use null
                ProtocolJson.decodeFromString<EnrollmentIssueDto>(body)
            }
        }.getOrNull()
    }

    suspend fun fetchDevices(wssUrl: String): List<CloudDeviceDto> = withContext(Dispatchers.IO) {
        runCatching {
            val base = wssToHttpsBase(wssUrl)
            val path = "/api/v1/devices"
            val req = signedRestRequest("GET", base, path, null)
            val client = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val body = resp.body?.string() ?: return@use emptyList()
                ProtocolJson.decodeFromString<CloudDevicesResponseDto>(body).devices
            }
        }.getOrDefault(emptyList())
    }

    suspend fun revokeDeviceOnBroker(wssUrl: String, deviceId: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val base = wssToHttpsBase(wssUrl)
            val path = "/api/v1/devices/$deviceId"
            val req = signedRestRequest("DELETE", base, path, null)
            val client = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()
            client.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    private fun signedRestRequest(method: String, httpsBase: String, path: String, jsonBody: String?): Request {
        val ts = System.currentTimeMillis()
        val nonce = "$method:$path".toByteArray(Charsets.UTF_8)
        val sig = PairingCrypto.signChallenge(identity.privateKeyBytes, identity.deviceId, nonce, ts)
        val builder = Request.Builder()
            .url(httpsBase + path)
            .header("X-KC-Device-Id", identity.deviceId)
            .header("X-KC-Timestamp", ts.toString())
            .header("X-KC-Signature", sig)
        when (method) {
            "POST" -> builder.post((jsonBody ?: "{}").toRequestBody())
            "DELETE" -> builder.delete()
            else -> builder.get()
        }
        return builder.build()
    }

    companion object {
        fun wssToHttpsBase(wssUrl: String): String {
            val withoutWs = wssUrl.removeSuffix("/ws").removeSuffix("/")
            return withoutWs.replaceFirst("wss://", "https://")
        }
    }
}
