package io.github.haseebicious.kinconsole.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolEnvelopeTest {

    @Test
    fun roundTripsAllNineMessageTypes() {
        val seenTypes = mutableSetOf<String>()

        // 1. telemetry
        val telemetry = TelemetryPayload(
            batteryPct = 82,
            isCharging = true,
            screenOn = true,
            foregroundPkg = "com.mojang.minecraftpe",
            networkMode = "cloud",
            shizukuState = "running",
            deviceAdminActive = true,
            overlayGranted = true,
            uptimeSec = 3642L,
        )
        val e1 = Envelope.decode(Envelope.create("agent1", "broadcast", ProtocolConstants.TYPE_TELEMETRY, telemetry).encode())
        assertEquals(telemetry, e1.decodePayload<TelemetryPayload>())
        seenTypes += e1.type

        // 2. command
        val cmd = CommandPayload(action = "set_volume", args = mapOf("percent" to "35"))
        val e2 = Envelope.decode(Envelope.create("parent1", "agent1", ProtocolConstants.TYPE_COMMAND, cmd).encode())
        assertEquals(cmd, e2.decodePayload<CommandPayload>())
        seenTypes += e2.type

        // 3. alert
        val alert = AlertPayload(
            alertId = "al-100",
            tier = "hard_modal",
            title = "Dinner in 5 min",
            body = "Please save your game and come downstairs.",
            durationSec = 300,
            ttsText = "Dinner in 5 minutes",
            requireAck = true,
            soundProfile = "urgent",
        )
        val e3 = Envelope.decode(Envelope.create("parent1", "agent1", ProtocolConstants.TYPE_ALERT, alert).encode())
        assertEquals(alert, e3.decodePayload<AlertPayload>())
        seenTypes += e3.type

        // 4. alert_ack
        val ack = AlertAckPayload(alertId = "al-100", ackTs = 1766500123456L, dismissedBy = "child_button")
        val e4 = Envelope.decode(Envelope.create("agent1", "parent1", ProtocolConstants.TYPE_ALERT_ACK, ack).encode())
        assertEquals(ack, e4.decodePayload<AlertAckPayload>())
        seenTypes += e4.type

        // 5. webrtc_signal
        val sig = WebRtcSignalPayload(
            sessionId = "sess-42",
            kind = "offer",
            sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\n",
            preferredCodec = "H265",
            maxHeight = 720,
            maxFps = 15,
            maxBitrateKbps = 700,
        )
        val e5 = Envelope.decode(Envelope.create("parent1", "agent1", ProtocolConstants.TYPE_WEBRTC_SIGNAL, sig).encode())
        assertEquals(sig, e5.decodePayload<WebRtcSignalPayload>())
        seenTypes += e5.type

        // 6. snapshot_request
        val snapReq = SnapshotRequestPayload(requestId = "req-7", maxWidth = 960, quality = 70)
        val e6 = Envelope.decode(Envelope.create("parent1", "agent1", ProtocolConstants.TYPE_SNAPSHOT_REQUEST, snapReq).encode())
        assertEquals(snapReq, e6.decodePayload<SnapshotRequestPayload>())
        seenTypes += e6.type

        // 7. snapshot_response
        val snapResp = SnapshotResponsePayload(
            requestId = "req-7",
            mime = "image/webp",
            width = 960,
            height = 600,
            base64Data = "UklGRh4AAABXRUJQVlA4TBEAAAAvAAAAAAfQ//73v/+BiOh/AAA=",
            capturedTs = 1766500200000L,
        )
        val e7 = Envelope.decode(Envelope.create("agent1", "parent1", ProtocolConstants.TYPE_SNAPSHOT_RESPONSE, snapResp).encode())
        assertEquals(snapResp, e7.decodePayload<SnapshotResponsePayload>())
        seenTypes += e7.type

        // 8. tamper_alert
        val tamper = TamperAlertPayload(
            reason = "device_admin_disable_requested",
            detail = "Child attempted to deactivate Device Admin",
            ts = 1766500300000L,
        )
        val e8 = Envelope.decode(Envelope.create("agent1", "broadcast", ProtocolConstants.TYPE_TAMPER_ALERT, tamper).encode())
        assertEquals(tamper, e8.decodePayload<TamperAlertPayload>())
        seenTypes += e8.type

        // 9. ai_hook
        val hook = AiHookPayload(
            hookName = "bedtime_check",
            correlationId = "corr-99",
            params = mapOf("grace_minutes" to "5"),
        )
        val e9 = Envelope.decode(Envelope.create("web-ai", "agent1", ProtocolConstants.TYPE_AI_HOOK, hook).encode())
        assertEquals(hook, e9.decodePayload<AiHookPayload>())
        seenTypes += e9.type

        assertEquals(ProtocolConstants.ALL_TYPES, seenTypes)
        assertTrue(e1.v == 1)
    }
}
