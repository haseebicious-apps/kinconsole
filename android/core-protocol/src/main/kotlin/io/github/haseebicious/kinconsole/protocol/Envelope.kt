package io.github.haseebicious.kinconsole.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import java.util.UUID

object ProtocolConstants {
    const val VERSION = 1

    const val TYPE_TELEMETRY = "telemetry"
    const val TYPE_COMMAND = "command"
    const val TYPE_ALERT = "alert"
    const val TYPE_ALERT_ACK = "alert_ack"
    const val TYPE_WEBRTC_SIGNAL = "webrtc_signal"
    const val TYPE_SNAPSHOT_REQUEST = "snapshot_request"
    const val TYPE_SNAPSHOT_RESPONSE = "snapshot_response"
    const val TYPE_TAMPER_ALERT = "tamper_alert"
    const val TYPE_AI_HOOK = "ai_hook"

    const val ROLE_PARENT = "parent"
    const val ROLE_AGENT = "agent"
    const val ROLE_WEB = "web"

    val ALL_TYPES = setOf(
        TYPE_TELEMETRY,
        TYPE_COMMAND,
        TYPE_ALERT,
        TYPE_ALERT_ACK,
        TYPE_WEBRTC_SIGNAL,
        TYPE_SNAPSHOT_REQUEST,
        TYPE_SNAPSHOT_RESPONSE,
        TYPE_TAMPER_ALERT,
        TYPE_AI_HOOK,
    )
}

val ProtocolJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

@Serializable
data class Envelope(
    val v: Int = ProtocolConstants.VERSION,
    val id: String = UUID.randomUUID().toString(),
    val ts: Long = System.currentTimeMillis(),
    val from: String,
    val to: String,
    val type: String,
    val payload: JsonElement,
) {
    fun encode(): String = ProtocolJson.encodeToString(this)

    inline fun <reified T> decodePayload(): T = ProtocolJson.decodeFromJsonElement(payload)

    companion object {
        fun decode(raw: String): Envelope = ProtocolJson.decodeFromString(raw)

        inline fun <reified T> create(
            from: String,
            to: String,
            type: String,
            payload: T,
            id: String = UUID.randomUUID().toString(),
            ts: Long = System.currentTimeMillis(),
        ): Envelope = Envelope(
            v = ProtocolConstants.VERSION,
            id = id,
            ts = ts,
            from = from,
            to = to,
            type = type,
            payload = ProtocolJson.encodeToJsonElement(payload),
        )
    }
}

// Handshake frames (pre-envelope WebSocket authentication)

@Serializable
data class AuthChallenge(
    val type: String = "auth_challenge",
    val nonce: String,
    val ts: Long,
)

@Serializable
data class AuthClientFrame(
    val type: String, // "auth_response" | "enroll_request"
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String? = null,
    val role: String,
    @SerialName("household_id") val householdId: String,
    val pubkey: String,
    val ts: Long,
    val sig: String,
    @SerialName("enrollment_token") val enrollmentToken: String? = null,
)

@Serializable
data class AuthResult(
    val type: String, // "auth_ok" | "auth_error"
    @SerialName("device_id") val deviceId: String? = null,
    @SerialName("household_id") val householdId: String? = null,
    val role: String? = null,
    @SerialName("server_ts") val serverTs: Long? = null,
    val code: String? = null,
    val message: String? = null,
)

// 1. telemetry
@Serializable
data class TelemetryPayload(
    @SerialName("battery_pct") val batteryPct: Int,
    @SerialName("is_charging") val isCharging: Boolean,
    @SerialName("screen_on") val screenOn: Boolean,
    @SerialName("foreground_pkg") val foregroundPkg: String,
    @SerialName("network_mode") val networkMode: String, // "cloud" | "hotspot_direct"
    @SerialName("shizuku_state") val shizukuState: String, // "running" | "stopped" | "denied"
    @SerialName("device_admin_active") val deviceAdminActive: Boolean,
    @SerialName("overlay_granted") val overlayGranted: Boolean,
    @SerialName("uptime_sec") val uptimeSec: Long,
)

// 2. webrtc_signal
@Serializable
data class WebRtcSignalPayload(
    @SerialName("session_id") val sessionId: String,
    val kind: String, // "offer" | "answer" | "ice" | "stop" | "heartbeat" | "error"
    val sdp: String? = null,
    val candidate: String? = null,
    @SerialName("sdp_mid") val sdpMid: String? = null,
    @SerialName("sdp_mline_index") val sdpMLineIndex: Int? = null,
    @SerialName("preferred_codec") val preferredCodec: String = "H265",
    @SerialName("max_height") val maxHeight: Int = 720,
    @SerialName("max_fps") val maxFps: Int = 15,
    @SerialName("max_bitrate_kbps") val maxBitrateKbps: Int = 700,
    val error: String? = null,
)

// 3. alert
@Serializable
data class AlertPayload(
    @SerialName("alert_id") val alertId: String = UUID.randomUUID().toString(),
    val tier: String, // "soft_banner" | "hard_modal"
    val title: String,
    val body: String,
    @SerialName("duration_sec") val durationSec: Int = 60,
    @SerialName("tts_text") val ttsText: String? = null,
    @SerialName("require_ack") val requireAck: Boolean = true,
    @SerialName("sound_profile") val soundProfile: String = "chime", // "chime" | "urgent" | "silent"
)

// 4. alert_ack
@Serializable
data class AlertAckPayload(
    @SerialName("alert_id") val alertId: String,
    @SerialName("ack_ts") val ackTs: Long,
    @SerialName("dismissed_by") val dismissedBy: String, // "child_button" | "timeout" | "parent_clear" | "pin"
)

// 5. command
@Serializable
data class CommandPayload(
    val action: String, // "dismiss_alert|set_volume|pause_media|lock_screen|show_settings_ui|ping|restart_ws"
    val args: Map<String, String> = emptyMap(),
)

// 6. snapshot_request
@Serializable
data class SnapshotRequestPayload(
    @SerialName("request_id") val requestId: String = UUID.randomUUID().toString(),
    @SerialName("max_width") val maxWidth: Int = 960,
    val quality: Int = 75,
)

// 7. snapshot_response
@Serializable
data class SnapshotResponsePayload(
    @SerialName("request_id") val requestId: String,
    val mime: String = "image/webp",
    val width: Int = 0,
    val height: Int = 0,
    @SerialName("base64_data") val base64Data: String = "",
    @SerialName("captured_ts") val capturedTs: Long = System.currentTimeMillis(),
    val error: String? = null,
)

// 8. tamper_alert
@Serializable
data class TamperAlertPayload(
    val reason: String, // "device_admin_disable_requested" | "shizuku_lost" | "overlay_revoked"
    val detail: String,
    val ts: Long = System.currentTimeMillis(),
)

// 9. ai_hook
@Serializable
data class AiHookPayload(
    @SerialName("hook_name") val hookName: String,
    @SerialName("correlation_id") val correlationId: String = UUID.randomUUID().toString(),
    val params: Map<String, String> = emptyMap(),
)
