package io.github.haseebicious.kinconsole.parent

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import io.github.haseebicious.kinconsole.parent.hotspot.HotspotHostService
import io.github.haseebicious.kinconsole.parent.hotspot.HotspotTlsServer
import io.github.haseebicious.kinconsole.parent.webrtc.ParentWebRtcViewer
import io.github.haseebicious.kinconsole.protocol.AlertAckPayload
import io.github.haseebicious.kinconsole.protocol.AlertPayload
import io.github.haseebicious.kinconsole.protocol.CommandPayload
import io.github.haseebicious.kinconsole.protocol.DeviceIdentityKeyPair
import io.github.haseebicious.kinconsole.protocol.Envelope
import io.github.haseebicious.kinconsole.protocol.PairingCrypto
import io.github.haseebicious.kinconsole.protocol.PairingQrPayload
import io.github.haseebicious.kinconsole.protocol.ProtocolConstants
import io.github.haseebicious.kinconsole.protocol.QrPairingCodec
import io.github.haseebicious.kinconsole.protocol.SnapshotRequestPayload
import io.github.haseebicious.kinconsole.protocol.SnapshotResponsePayload
import io.github.haseebicious.kinconsole.protocol.TamperAlertPayload
import io.github.haseebicious.kinconsole.protocol.TelemetryPayload
import io.github.haseebicious.kinconsole.protocol.WebRtcSignalPayload
import io.github.haseebicious.kinconsole.shared.network.ConnectionMode
import io.github.haseebicious.kinconsole.shared.network.SignalingClient
import io.github.haseebicious.kinconsole.shared.storage.IdentityRepository
import io.github.haseebicious.kinconsole.shared.storage.PairingConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Base64
import java.util.UUID

data class ChildDeviceState(
    val deviceId: String,
    val deviceName: String,
    val pubkeyB64: String = "",
    val online: Boolean = false,
    val transportPath: String = "cloud", // "cloud" | "hotspot_direct"
    val telemetry: TelemetryPayload? = null,
    val lastSeenMs: Long = 0L,
)

data class ConsoleEventItem(
    val id: String,
    val ts: Long,
    val deviceId: String,
    val type: String,
    val summary: String,
    val isTamper: Boolean = false,
)

data class ParentUiState(
    val parentDeviceId: String = "",
    val config: PairingConfig = PairingConfig(),
    val cloudMode: ConnectionMode = ConnectionMode.DISCONNECTED,
    val hotspotServerRunning: Boolean = false,
    val hotspotCertSha256: String = "",
    val devices: Map<String, ChildDeviceState> = emptyMap(),
    val activeTamperAlert: String? = null,
    val lastAckBanner: String? = null,
    val lastSnapshotInfo: String? = null,
    val pairingQrString: String = "",
    val events: List<ConsoleEventItem> = emptyList(),
)

/**
 * Central state & signaling coordinator for the Parent Android App.
 * Runs Cloud Broker WebSocket AND optional local Road-Trip Hotspot Direct TLS WS server seamlessly.
 */
class ParentConsoleController(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val repo = IdentityRepository(context)

    private val _uiState = MutableStateFlow(ParentUiState())
    val uiState: StateFlow<ParentUiState> = _uiState

    private var identity: DeviceIdentityKeyPair? = null
    private var cloudClient: SignalingClient? = null
    private var hotspotServer: HotspotTlsServer? = null

    val viewer = ParentWebRtcViewer(
        context = context,
        scope = scope,
        sendSignal = { targetId, sig ->
            sendEnvelope(targetId, ProtocolConstants.TYPE_WEBRTC_SIGNAL, sig)
        },
    )

    fun initialize() {
        scope.launch {
            val id = repo.getOrCreateIdentity()
            identity = id
            val cfg = repo.configFlow.first()
            val (_, sha) = repo.getOrCreateHotspotTlsPkcs12(cfg.householdId.ifBlank { "home" })
            _uiState.update {
                it.copy(
                    parentDeviceId = id.deviceId,
                    config = cfg,
                    hotspotCertSha256 = sha,
                )
            }
            if (cfg.brokerWss.startsWith("wss://") && cfg.householdId.isNotBlank()) {
                connectCloud(cfg)
            }
            if (HotspotTlsServer.isAndroidHotspotInterfaceActive()) {
                setHotspotHostEnabled(true)
            }
            regeneratePairingQr()
        }
    }

    fun saveCloudBrokerConfig(brokerWss: String, householdId: String, enrollmentToken: String, deviceName: String) {
        scope.launch {
            repo.saveParentBrokerConfig(brokerWss, householdId, enrollmentToken, deviceName)
            val updated = repo.configFlow.first()
            _uiState.update { it.copy(config = updated) }
            connectCloud(updated)
            regeneratePairingQr()
        }
    }

    fun connectCloud(cfg: PairingConfig) {
        val id = identity ?: return
        cloudClient?.disconnect()
        if (!cfg.brokerWss.startsWith("wss://") || cfg.householdId.isBlank()) return

        val client = SignalingClient(
            identity = id,
            role = ProtocolConstants.ROLE_PARENT,
            householdId = cfg.householdId,
            deviceName = cfg.deviceName,
            enrollmentTokenProvider = { cfg.pendingEnrollmentToken.takeIf { it.isNotBlank() && !cfg.enrolled } },
            onAuthenticated = { mode ->
                _uiState.update { it.copy(cloudMode = mode) }
            },
            onEnrolled = {
                scope.launch {
                    repo.markEnrolled()
                    val fresh = repo.configFlow.first()
                    _uiState.update { it.copy(config = fresh) }
                }
            },
            onEnvelope = { env -> handleIncomingEnvelope(env, viaHotspot = false) },
            onDisconnected = {
                _uiState.update { it.copy(cloudMode = ConnectionMode.DISCONNECTED) }
            },
        )
        cloudClient = client
        client.connectCloud(cfg.brokerWss)
    }

    fun setHotspotHostEnabled(enabled: Boolean) {
        scope.launch {
            if (!enabled) {
                hotspotServer?.stop()
                hotspotServer = null
                HotspotHostService.stop(context)
                _uiState.update { it.copy(hotspotServerRunning = false) }
                return@launch
            }
            val cfg = repo.configFlow.first()
            val hh = cfg.householdId.ifBlank { "home-default" }
            val (p12, sha) = repo.getOrCreateHotspotTlsPkcs12(hh)
            val secret = repo.getOrCreateHotspotEnrollSecret()

            hotspotServer?.stop()
            val srv = HotspotTlsServer(
                port = cfg.hotspotPort,
                householdId = hh,
                pkcs12Bytes = p12,
                enrollSecret = secret,
                knownPubkeysProvider = {
                    _uiState.value.devices.mapValues { it.value.pubkeyB64 }.filterValues { it.isNotBlank() }
                },
                onAgentEnrolled = { devId, devName, pub ->
                    _uiState.update { st ->
                        val next = st.devices.toMutableMap()
                        next[devId] = ChildDeviceState(
                            deviceId = devId,
                            deviceName = devName,
                            pubkeyB64 = pub,
                            online = true,
                            transportPath = "hotspot_direct",
                            lastSeenMs = System.currentTimeMillis(),
                        )
                        st.copy(devices = next)
                    }
                    appendEvent(devId, "enrollment", "Enrolled $devName via Hotspot Direct Mode")
                },
                onAgentConnected = { devId ->
                    _uiState.update { st ->
                        val next = st.devices.toMutableMap()
                        val cur = next[devId] ?: ChildDeviceState(devId, "Tablet ${devId.take(6)}")
                        next[devId] = cur.copy(online = true, transportPath = "hotspot_direct", lastSeenMs = System.currentTimeMillis())
                        st.copy(devices = next)
                    }
                },
                onAgentDisconnected = { devId ->
                    _uiState.update { st ->
                        val next = st.devices.toMutableMap()
                        next[devId]?.let { next[devId] = it.copy(online = false) }
                        st.copy(devices = next)
                    }
                },
                onEnvelopeFromAgent = { env -> handleIncomingEnvelope(env, viaHotspot = true) },
            )
            val started = srv.start()
            if (started) {
                hotspotServer = srv
                HotspotHostService.start(context)
            }
            _uiState.update { it.copy(hotspotServerRunning = started, hotspotCertSha256 = sha) }
        }
    }

    fun regeneratePairingQr() {
        scope.launch {
            val id = identity ?: repo.getOrCreateIdentity().also { identity = it }
            val cfg = repo.configFlow.first()
            val hh = cfg.householdId.ifBlank { "home-default" }
            val (_, sha) = repo.getOrCreateHotspotTlsPkcs12(hh)
            val localSecret = repo.getOrCreateHotspotEnrollSecret()

            // Prefer Cloud Broker single-use enrollment token if online, else offline Hotspot HMAC token
            val cloudToken = if (cfg.brokerWss.startsWith("wss://")) {
                cloudClient?.requestCloudEnrollmentToken(cfg.brokerWss)?.enrollmentToken
            } else {
                null
            }
            val token = cloudToken ?: PairingCrypto.createEnrollmentToken(localSecret, hh, ttlSec = 600)
            val brokerUrl = cfg.brokerWss.ifBlank { "wss://kc.example.com/ws" }

            val qrPayload = PairingQrPayload(
                v = ProtocolConstants.VERSION,
                brokerWss = brokerUrl,
                householdId = hh,
                enrollmentToken = token,
                parentPubkey = id.publicKeyBase64,
                hotspotCertSha256 = sha,
                hotspotPort = cfg.hotspotPort,
            )
            val encoded = QrPairingCodec.encode(qrPayload)
            _uiState.update { it.copy(pairingQrString = encoded, hotspotCertSha256 = sha) }
        }
    }

    fun startLiveView(deviceId: String, maxHeight: Int = 720, maxFps: Int = 15, preferredCodec: String = "H265") {
        scope.launch {
            val device = _uiState.value.devices[deviceId]
            val hotspotOnly = device?.transportPath == "hotspot_direct" ||
                hotspotServer?.connectedAgentIds()?.contains(deviceId) == true
            val turnCreds = if (!hotspotOnly && _uiState.value.config.brokerWss.startsWith("wss://")) {
                cloudClient?.fetchTurnCredentials(_uiState.value.config.brokerWss)
            } else {
                null
            }
            viewer.startWatching(
                deviceId = deviceId,
                turnCreds = turnCreds,
                hotspotDirectOnly = hotspotOnly,
                preferredCodec = preferredCodec,
                maxHeight = maxHeight,
                maxFps = maxFps,
                maxBitrateKbps = when (maxHeight) {
                    540 -> 450
                    900 -> 950
                    else -> 650
                },
            )
        }
    }

    fun stopLiveView() {
        viewer.stopWatching(notifyAgent = true)
    }

    fun sendAlert(targetDeviceId: String, alert: AlertPayload) {
        sendEnvelope(targetDeviceId, ProtocolConstants.TYPE_ALERT, alert)
        appendEvent(targetDeviceId, ProtocolConstants.TYPE_ALERT, "Sent ${alert.tier}: ${alert.title}")
    }

    fun sendCommand(targetDeviceId: String, action: String, args: Map<String, String> = emptyMap()) {
        sendEnvelope(targetDeviceId, ProtocolConstants.TYPE_COMMAND, CommandPayload(action, args))
        appendEvent(targetDeviceId, ProtocolConstants.TYPE_COMMAND, "Command $action")
    }

    fun requestSnapshot(targetDeviceId: String) {
        val req = SnapshotRequestPayload(requestId = UUID.randomUUID().toString(), maxWidth = 960, quality = 75)
        sendEnvelope(targetDeviceId, ProtocolConstants.TYPE_SNAPSHOT_REQUEST, req)
        _uiState.update { it.copy(lastSnapshotInfo = "Requested snapshot from $targetDeviceId…") }
    }

    fun revokeLocalDevice(deviceId: String) {
        _uiState.update { st ->
            val next = st.devices.toMutableMap()
            next.remove(deviceId)
            st.copy(devices = next)
        }
        appendEvent(deviceId, "revoked", "Removed device $deviceId from parent console")
    }

    fun dismissTamperBanner() {
        _uiState.update { it.copy(activeTamperAlert = null) }
    }

    private inline fun <reified T> sendEnvelope(targetId: String, type: String, payload: T) {
        val id = identity ?: return
        val env = Envelope.create(from = id.deviceId, to = targetId, type = type, payload = payload)
        val sentHotspot = hotspotServer?.sendToAgent(targetId, env) == true
        if (!sentHotspot) {
            cloudClient?.send(env)
        }
    }

    private fun handleIncomingEnvelope(env: Envelope, viaHotspot: Boolean) {
        when (env.type) {
            ProtocolConstants.TYPE_TELEMETRY -> {
                val t = runCatching { env.decodePayload<TelemetryPayload>() }.getOrNull() ?: return
                _uiState.update { st ->
                    val next = st.devices.toMutableMap()
                    val existing = next[env.from] ?: ChildDeviceState(env.from, "Tablet ${env.from.take(6)}")
                    next[env.from] = existing.copy(
                        online = true,
                        transportPath = if (viaHotspot) "hotspot_direct" else t.networkMode,
                        telemetry = t,
                        lastSeenMs = env.ts,
                    )
                    st.copy(devices = next)
                }
            }

            ProtocolConstants.TYPE_WEBRTC_SIGNAL -> {
                val sig = runCatching { env.decodePayload<WebRtcSignalPayload>() }.getOrNull() ?: return
                viewer.handleIncomingSignal(env.from, sig)
            }

            ProtocolConstants.TYPE_ALERT_ACK -> {
                val ack = runCatching { env.decodePayload<AlertAckPayload>() }.getOrNull() ?: return
                val devName = _uiState.value.devices[env.from]?.deviceName ?: env.from
                val msg = "ACK received from $devName (${ack.dismissedBy})"
                _uiState.update { it.copy(lastAckBanner = msg) }
                appendEvent(env.from, ProtocolConstants.TYPE_ALERT_ACK, msg)
            }

            ProtocolConstants.TYPE_TAMPER_ALERT -> {
                val tamper = runCatching { env.decodePayload<TamperAlertPayload>() }.getOrNull() ?: return
                val devName = _uiState.value.devices[env.from]?.deviceName ?: env.from
                val banner = "TAMPER ALERT ($devName): ${tamper.reason} — ${tamper.detail}"
                _uiState.update { it.copy(activeTamperAlert = banner) }
                appendEvent(env.from, ProtocolConstants.TYPE_TAMPER_ALERT, banner, isTamper = true)
            }

            ProtocolConstants.TYPE_SNAPSHOT_RESPONSE -> {
                val resp = runCatching { env.decodePayload<SnapshotResponsePayload>() }.getOrNull() ?: return
                if (!resp.error.isNullOrBlank()) {
                    _uiState.update { it.copy(lastSnapshotInfo = "Snapshot error: ${resp.error}") }
                } else if (resp.base64Data.isNotBlank()) {
                    val savedPath = saveWebpToGallery(env.from, resp.base64Data)
                    _uiState.update { it.copy(lastSnapshotInfo = savedPath ?: "Snapshot received (${resp.width}×${resp.height})") }
                }
            }
        }
    }

    private fun saveWebpToGallery(deviceId: String, base64Data: String): String? {
        return runCatching {
            val bytes = Base64.getDecoder().decode(base64Data)
            val filename = "KinConsole_${deviceId.take(6)}_${System.currentTimeMillis()}.webp"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/webp")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/KinConsole")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null
            context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            "Saved snapshot to Pictures/KinConsole/$filename"
        }.getOrNull()
    }

    private fun appendEvent(deviceId: String, type: String, summary: String, isTamper: Boolean = false) {
        val item = ConsoleEventItem(
            id = UUID.randomUUID().toString(),
            ts = System.currentTimeMillis(),
            deviceId = deviceId,
            type = type,
            summary = summary,
            isTamper = isTamper,
        )
        _uiState.update { it.copy(events = (listOf(item) + it.events).take(100)) }
    }
}
