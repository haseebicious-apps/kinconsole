package io.github.haseebicious.kinconsole.agent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.haseebicious.kinconsole.agent.capture.AgentWebRtcStreamer
import io.github.haseebicious.kinconsole.agent.capture.ShizukuCaptureController
import io.github.haseebicious.kinconsole.agent.overlay.AlertOverlayManager
import io.github.haseebicious.kinconsole.agent.policy.TamperRetryWorker
import io.github.haseebicious.kinconsole.agent.policy.TrackAFamilyLinkPolicyController
import io.github.haseebicious.kinconsole.agent.ui.AgentSetupActivity
import io.github.haseebicious.kinconsole.protocol.AlertPayload
import io.github.haseebicious.kinconsole.protocol.CommandPayload
import io.github.haseebicious.kinconsole.protocol.DeviceIdentityKeyPair
import io.github.haseebicious.kinconsole.protocol.Envelope
import io.github.haseebicious.kinconsole.protocol.HotspotGatewayParser
import io.github.haseebicious.kinconsole.protocol.NetworkRouteInfo
import io.github.haseebicious.kinconsole.protocol.ProtocolConstants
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.Inet4Address
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Foreground Service (connectedDevice|dataSync) maintaining KinConsole Agent's
 * hybrid Cloud Broker + Offline Hotspot Direct Mode signaling link, telemetry loop,
 * on-demand WebRTC streamer, overlay alerts, and soft controls.
 */
class AgentTransportService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var repo: IdentityRepository
    private lateinit var policyController: TrackAFamilyLinkPolicyController
    private lateinit var captureController: ShizukuCaptureController
    private lateinit var overlayManager: AlertOverlayManager
    private lateinit var webrtcStreamer: AgentWebRtcStreamer
    private lateinit var connectivityManager: ConnectivityManager
    private var nsdManager: NsdManager? = null
    private var nsdDiscoveryListener: NsdManager.DiscoveryListener? = null
    @Volatile private var discoveredDirectHost: String? = null

    private var identity: DeviceIdentityKeyPair? = null
    private var config: PairingConfig = PairingConfig()
    private var signalingClient: SignalingClient? = null

    private var reconnectJob: Job? = null
    private var telemetryJob: Job? = null
    private var cloudProbeJob: Job? = null

    private val consecutiveCloudFailures = AtomicInteger(0)
    private var backoffIndex = 0
    private var lastOverlayGranted = true
    private val serviceStartMs = SystemClock.elapsedRealtime()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (signalingClient?.isConnected() != true) {
                backoffIndex = 0
                scheduleReconnect(immediate = true)
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            sendTelemetryNow()
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        repo = IdentityRepository(this)
        policyController = TrackAFamilyLinkPolicyController(this)
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        nsdManager = getSystemService(Context.NSD_SERVICE) as? NsdManager

        captureController = ShizukuCaptureController(this) {
            emitTamperAlert(
                TamperAlertPayload(
                    reason = "shizuku_lost",
                    detail = "Shizuku / kirizuku binder stopped or revoked.",
                    ts = System.currentTimeMillis(),
                ),
            )
            sendTelemetryNow()
        }
        captureController.startMonitoring()

        overlayManager = AlertOverlayManager(
            context = this,
            verifyPin = { pin -> runBlocking { repo.verifyParentPin(pin) } },
            onAck = { ack ->
                val id = identity ?: return@AlertOverlayManager
                signalingClient?.send(
                    Envelope.create(
                        from = id.deviceId,
                        to = "broadcast",
                        type = ProtocolConstants.TYPE_ALERT_ACK,
                        payload = ack,
                    ),
                )
            },
        )
        lastOverlayGranted = overlayManager.canDrawOverlays()

        webrtcStreamer = AgentWebRtcStreamer(
            context = this,
            captureController = captureController,
            scope = scope,
            sendSignal = { peerId, payload ->
                val id = identity ?: return@AgentWebRtcStreamer
                signalingClient?.send(
                    Envelope.create(
                        from = id.deviceId,
                        to = peerId,
                        type = ProtocolConstants.TYPE_WEBRTC_SIGNAL,
                        payload = payload,
                    ),
                )
            },
        )

        ensureNotificationChannel()
        startForegroundCompat(buildNotification("Starting KinConsole Agent…"))

        runCatching { connectivityManager.registerDefaultNetworkCallback(networkCallback) }
        runCatching {
            ContextCompat.registerReceiver(
                this,
                screenReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }

        scope.launch {
            identity = repo.getOrCreateIdentity()
            config = repo.configFlow.first()
            startTelemetryLoop()
            if (config.isConfigured) {
                startLanDiscovery()
                connectNext()
            } else {
                updateNotification("Waiting for QR pairing")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RECONNECT -> {
                scope.launch {
                    config = repo.configFlow.first()
                    backoffIndex = 0
                    consecutiveCloudFailures.set(0)
                    if (config.isConfigured) startLanDiscovery()
                    connectNext()
                }
            }
            ACTION_TAMPER_DISPATCH -> {
                val reason = intent.getStringExtra("reason") ?: return START_STICKY
                val detail = intent.getStringExtra("detail") ?: ""
                val ts = intent.getLongExtra("ts", System.currentTimeMillis())
                emitTamperAlert(TamperAlertPayload(reason, detail, ts))
            }
            ACTION_TEST_OVERLAY -> {
                overlayManager.showAlert(
                    AlertPayload(
                        alertId = "local-test",
                        tier = "soft_banner",
                        title = "KinConsole Overlay Test",
                        body = "Floating banners and voice announcements are working!",
                        durationSec = 10,
                        ttsText = "KinConsole overlay test successful",
                        requireAck = false,
                        soundProfile = "chime",
                    ),
                )
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        activeInstance = null
        stopLanDiscovery()
        runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
        runCatching { unregisterReceiver(screenReceiver) }
        webrtcStreamer.stopSession()
        overlayManager.shutdown()
        captureController.stopMonitoring()
        signalingClient?.disconnect()
        scope.cancel()
        super.onDestroy()
    }

    private fun connectNext() {
        val id = identity ?: return
        val cfg = config
        if (!cfg.isConfigured) return

        signalingClient?.disconnect()
        val client = SignalingClient(
            identity = id,
            role = ProtocolConstants.ROLE_AGENT,
            householdId = cfg.householdId,
            deviceName = cfg.deviceName,
            enrollmentTokenProvider = { cfg.pendingEnrollmentToken.takeIf { it.isNotBlank() && !cfg.enrolled } },
            onAuthenticated = { mode ->
                _connectionMode.value = mode
                backoffIndex = 0
                if (mode == ConnectionMode.CLOUD) {
                    consecutiveCloudFailures.set(0)
                    cloudProbeJob?.cancel()
                    _connectionDetail.value = "Connected (Cloud)"
                    updateNotification("Connected (Cloud)")
                } else {
                    _connectionDetail.value = "Connected (Direct Pinned TLS)"
                    updateNotification("Connected (Hotspot Direct)")
                    startCloudReachabilityProbe()
                }
                sendTelemetryNow()
            },
            onEnrolled = {
                scope.launch {
                    repo.markEnrolled()
                    config = repo.configFlow.first()
                }
            },
            onEnvelope = { env -> handleEnvelope(env) },
            onDisconnected = { reason ->
                _connectionMode.value = ConnectionMode.DISCONNECTED
                _connectionDetail.value = "Reconnecting ($reason)"
                Log.w(TAG, "Transport disconnected: $reason")
                if (signalingClient?.currentMode != ConnectionMode.HOTSPOT_DIRECT) {
                    consecutiveCloudFailures.incrementAndGet()
                }
                updateNotification("Reconnecting…")
                scheduleReconnect(immediate = false)
            },
        )
        signalingClient = client

        val shouldTryLocalDirect = (consecutiveCloudFailures.get() >= 2 || !cfg.hasRealCloudBroker) &&
            cfg.hotspotCertSha256.length == 64 &&
            isOnWifi()

        if (shouldTryLocalDirect) {
            val directTarget = findDirectParentHost(cfg)
            if (directTarget != null) {
                Log.i(TAG, "Connecting in Direct Pinned-TLS Mode via $directTarget:${cfg.hotspotPort}")
                _connectionDetail.value = "Connecting Direct ($directTarget:${cfg.hotspotPort})…"
                updateNotification("Connecting Direct ($directTarget)…")
                client.connectHotspotDirect(directTarget, cfg.hotspotPort, cfg.hotspotCertSha256)
                return
            }
        }

        if (cfg.hasRealCloudBroker) {
            _connectionDetail.value = "Connecting Cloud…"
            updateNotification("Connecting Cloud…")
            client.connectCloud(cfg.brokerWss)
        } else {
            _connectionDetail.value = "Waiting for Wi-Fi / Parent Direct Host…"
            updateNotification("Waiting for Parent Local/Hotspot Host…")
            scheduleReconnect(immediate = false)
        }
    }

    private fun scheduleReconnect(immediate: Boolean) {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            if (!immediate) {
                val baseSec = BACKOFF_SECONDS[backoffIndex.coerceAtMost(BACKOFF_SECONDS.lastIndex)]
                backoffIndex = (backoffIndex + 1).coerceAtMost(BACKOFF_SECONDS.lastIndex)
                val jitterMs = Random.nextLong(0, 1000)
                delay(baseSec * 1000L + jitterMs)
            }
            config = repo.configFlow.first()
            if (config.isConfigured) connectNext()
        }
    }

    /**
     * While in Hotspot Direct Mode, probe OCI Cloud Broker every 60s;
     * switch back seamlessly when internet returns without breaking an active live stream.
     */
    private fun startCloudReachabilityProbe() {
        cloudProbeJob?.cancel()
        if (!config.hasRealCloudBroker) return
        val brokerUrl = config.brokerWss
        cloudProbeJob = scope.launch {
            while (isActive && _connectionMode.value == ConnectionMode.HOTSPOT_DIRECT) {
                delay(60_000L)
                val reachable = signalingClient?.probeBrokerReachable(brokerUrl) == true
                if (reachable && !webrtcStreamer.hasActiveStream()) {
                    Log.i(TAG, "Cloud broker reachable again — switching back to Cloud mode")
                    consecutiveCloudFailures.set(0)
                    backoffIndex = 0
                    connectNext()
                    break
                }
            }
        }
    }

    private fun isOnWifi(): Boolean {
        val active = connectivityManager.activeNetwork ?: return false
        val caps = connectivityManager.getNetworkCapabilities(active) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun findDirectParentHost(cfg: PairingConfig): String? {
        // Cycle cleanly across all distinct RFC 1918 local targets:
        // 1. mDNS-discovered Parent LAN IP (survives Home Wi-Fi DHCP IP changes automatically!)
        // 2. Saved QR Parent LAN IP (same-subnet Home Wi-Fi)
        // 3. Active Wi-Fi default IPv4 gateway (Offline Phone Hotspot where Parent is .1)
        val candidates = buildList {
            discoveredDirectHost?.takeIf {
                io.github.haseebicious.kinconsole.protocol.PinnedTlsVerifier.isRfc1918PrivateIpv4(it)
            }?.let { add(it) }
            cfg.localDirectHost.takeIf {
                it.isNotBlank() && io.github.haseebicious.kinconsole.protocol.PinnedTlsVerifier.isRfc1918PrivateIpv4(it)
            }?.let { add(it) }
            findHotspotGatewayIpv4()?.let { add(it) }
        }.distinct()
        if (candidates.isEmpty()) return null
        return candidates[backoffIndex % candidates.size]
    }

    private fun startLanDiscovery() {
        val mgr = nsdManager ?: return
        if (nsdDiscoveryListener != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.i(TAG, "mDNS discovery started for $regType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_kinconsole")) return
                resolveLanService(mgr, serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) {
                nsdDiscoveryListener = null
            }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS startDiscovery failed (code=$errorCode)")
                nsdDiscoveryListener = null
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                nsdDiscoveryListener = null
            }
        }
        nsdDiscoveryListener = listener
        runCatching {
            mgr.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            Log.w(TAG, "mDNS discoverServices error: ${it.message}")
            nsdDiscoveryListener = null
        }
    }

    private fun resolveLanService(mgr: NsdManager, serviceInfo: NsdServiceInfo) {
        val onResolved: (NsdServiceInfo) -> Unit = { resolved ->
            val cfg = config
            val hhAttr = resolved.attributes["hh"]?.toString(Charsets.UTF_8)
            val fpAttr = resolved.attributes["fp"]?.toString(Charsets.UTF_8)
            val householdMatches = hhAttr.isNullOrBlank() || hhAttr == cfg.householdId
            val fpMatches = fpAttr.isNullOrBlank() || cfg.hotspotCertSha256.startsWith(fpAttr, ignoreCase = true)
            if (householdMatches && fpMatches) {
                val ipv4 = extractRfc1918Ipv4(resolved)
                if (ipv4 != null && ipv4 != discoveredDirectHost) {
                    discoveredDirectHost = ipv4
                    Log.i(TAG, "Discovered Parent Direct Host via mDNS: $ipv4:${resolved.port}")
                    if (signalingClient?.isConnected() != true) {
                        backoffIndex = 0
                        scheduleReconnect(immediate = true)
                    }
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            var callbackRef: NsdManager.ServiceInfoCallback? = null
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit
                override fun onServiceUpdated(info: NsdServiceInfo) {
                    onResolved(info)
                    callbackRef?.let { runCatching { mgr.unregisterServiceInfoCallback(it) } }
                }
                override fun onServiceLost() = Unit
                override fun onServiceInfoCallbackUnregistered() = Unit
            }
            callbackRef = cb
            runCatching { mgr.registerServiceInfoCallback(serviceInfo, mainExecutor, cb) }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                mgr.resolveService(
                    serviceInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(info: NsdServiceInfo) = onResolved(info)
                    },
                )
            }
        }
    }

    private fun extractRfc1918Ipv4(info: NsdServiceInfo): String? {
        val addrs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(info.host)
        }
        return addrs.filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .firstOrNull { io.github.haseebicious.kinconsole.protocol.PinnedTlsVerifier.isRfc1918PrivateIpv4(it) }
    }

    private fun stopLanDiscovery() {
        val listener = nsdDiscoveryListener ?: return
        nsdDiscoveryListener = null
        runCatching { nsdManager?.stopServiceDiscovery(listener) }
    }

    private fun findHotspotGatewayIpv4(): String? {
        val active = connectivityManager.activeNetwork ?: return null
        val lp = connectivityManager.getLinkProperties(active) ?: return null
        val routeInfos = lp.routes.map { r ->
            val gw = r.gateway
            NetworkRouteInfo(
                isDefaultRoute = r.isDefaultRoute,
                destinationPrefixLength = r.destination.prefixLength,
                gatewayHostAddress = gw?.hostAddress,
                isIpv4Gateway = gw is Inet4Address,
            )
        }
        return HotspotGatewayParser.findRfc1918DefaultIpv4Gateway(routeInfos)
    }

    private fun handleEnvelope(env: Envelope) {
        when (env.type) {
            ProtocolConstants.TYPE_ALERT -> {
                val alert = runCatching { env.decodePayload<AlertPayload>() }.getOrNull() ?: return
                overlayManager.showAlert(alert)
            }

            ProtocolConstants.TYPE_COMMAND -> {
                val cmd = runCatching { env.decodePayload<CommandPayload>() }.getOrNull() ?: return
                handleCommand(cmd)
            }

            ProtocolConstants.TYPE_WEBRTC_SIGNAL -> {
                val sig = runCatching { env.decodePayload<WebRtcSignalPayload>() }.getOrNull() ?: return
                scope.launch {
                    val hotspotOnly = _connectionMode.value == ConnectionMode.HOTSPOT_DIRECT
                    val turnCreds = if (!hotspotOnly && sig.kind == "offer" && config.brokerWss.startsWith("wss://")) {
                        signalingClient?.fetchTurnCredentials(config.brokerWss)
                    } else {
                        null
                    }
                    webrtcStreamer.handleIncomingSignal(env.from, sig, turnCreds, hotspotOnly)
                }
            }

            ProtocolConstants.TYPE_SNAPSHOT_REQUEST -> {
                val req = runCatching { env.decodePayload<SnapshotRequestPayload>() }.getOrNull() ?: return
                scope.launch {
                    val id = identity ?: return@launch
                    val res = captureController.captureSingleFrame(req.maxWidth, req.quality)
                    val payload = if (res.isSuccess) {
                        val bytes = res.getOrThrow()
                        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                        val snapW = if (opts.outWidth > 0) opts.outWidth else req.maxWidth
                        val snapH = if (opts.outHeight > 0) opts.outHeight else (req.maxWidth * 10) / 16
                        SnapshotResponsePayload(
                            requestId = req.requestId,
                            mime = "image/webp",
                            width = snapW,
                            height = snapH,
                            base64Data = Base64.getEncoder().encodeToString(bytes),
                            capturedTs = System.currentTimeMillis(),
                        )
                    } else {
                        SnapshotResponsePayload(
                            requestId = req.requestId,
                            error = res.exceptionOrNull()?.message ?: "Shizuku inactive — restart kirizuku on tablet",
                        )
                    }
                    signalingClient?.send(
                        Envelope.create(
                            from = id.deviceId,
                            to = env.from,
                            type = ProtocolConstants.TYPE_SNAPSHOT_RESPONSE,
                            payload = payload,
                        ),
                    )
                }
            }

            ProtocolConstants.TYPE_AI_HOOK -> {
                // Reserved typed AI hook — acknowledge via telemetry refresh
                sendTelemetryNow()
            }
        }
    }

    private fun handleCommand(cmd: CommandPayload) {
        when (cmd.action) {
            "dismiss_alert" -> overlayManager.dismissFromParent(cmd.args["alert_id"])
            "set_volume" -> {
                val pct = cmd.args["percent"]?.toIntOrNull()?.coerceIn(0, 100) ?: return
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val target = (maxVol * pct) / 100
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            }
            "pause_media" -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
                scope.launch { captureController.injectMediaPauseKey() }
            }
            "lock_screen" -> {
                policyController.lockScreenNow()
            }
            "show_settings_ui" -> {
                val intent = Intent(this, AgentSetupActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                val pi = PendingIntent.getActivity(
                    this,
                    42,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val notif = NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_manage)
                    .setContentTitle("KinConsole Setup Requested")
                    .setContentText("Tap to open KinConsole Agent setup")
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build()
                nm.notify(NOTIF_ID_SETTINGS, notif)
                runCatching { startActivity(intent) }
            }
            "ping" -> sendTelemetryNow()
            "restart_ws" -> scheduleReconnect(immediate = true)
        }
    }

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        telemetryJob = scope.launch {
            while (isActive) {
                sendTelemetryNow()
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                val intervalMs = if (pm.isInteractive) 60_000L else 300_000L
                delay(intervalMs)
            }
        }
    }

    private fun sendTelemetryNow() {
        val id = identity ?: return
        val overlayNow = Settings.canDrawOverlays(this)
        if (lastOverlayGranted && !overlayNow) {
            emitTamperAlert(
                TamperAlertPayload(
                    reason = "overlay_revoked",
                    detail = "SYSTEM_ALERT_WINDOW permission was revoked on tablet.",
                    ts = System.currentTimeMillis(),
                ),
            )
        }
        lastOverlayGranted = overlayNow

        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val batteryPct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
        val isCharging = bm.isCharging
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val shizState = captureController.refreshState().wireValue
        val fgPkg = captureController.queryForegroundPackage()

        val payload = TelemetryPayload(
            batteryPct = batteryPct,
            isCharging = isCharging,
            screenOn = pm.isInteractive,
            foregroundPkg = fgPkg,
            networkMode = if (_connectionMode.value == ConnectionMode.HOTSPOT_DIRECT) "hotspot_direct" else "cloud",
            shizukuState = shizState,
            deviceAdminActive = policyController.isAdminActive(),
            overlayGranted = overlayNow,
            uptimeSec = (SystemClock.elapsedRealtime() - serviceStartMs) / 1000L,
        )
        signalingClient?.send(
            Envelope.create(
                from = id.deviceId,
                to = "broadcast",
                type = ProtocolConstants.TYPE_TELEMETRY,
                payload = payload,
            ),
        )
    }

    fun emitTamperAlert(payload: TamperAlertPayload): Boolean {
        val id = identity ?: return false
        val sent = signalingClient?.send(
            Envelope.create(
                from = id.deviceId,
                to = "broadcast",
                type = ProtocolConstants.TYPE_TAMPER_ALERT,
                payload = payload,
            ),
        ) ?: false
        if (!sent) {
            TamperRetryWorker.enqueue(this, payload)
        }
        return sent
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "KinConsole Agent Service",
            NotificationManager.IMPORTANCE_LOW,
        )
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(statusText: String): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, AgentSetupActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("KinConsole Agent")
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun updateNotification(statusText: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID_FG, buildNotification(statusText))
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                startForeground(
                    NOTIF_ID_FG,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            }.onFailure {
                // Safe fallback if OEM restricts connectedDevice FGS type
                startForeground(NOTIF_ID_FG, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }
        } else {
            startForeground(NOTIF_ID_FG, notification)
        }
    }

    companion object {
        private const val TAG = "AgentTransportService"
        private const val NSD_SERVICE_TYPE = "_kinconsole._tcp."
        private const val CHANNEL_ID = "kinconsole_agent_transport"
        private const val NOTIF_ID_FG = 101
        private const val NOTIF_ID_SETTINGS = 102
        const val ACTION_RECONNECT = "io.github.haseebicious.kinconsole.agent.RECONNECT"
        const val ACTION_TAMPER_DISPATCH = "io.github.haseebicious.kinconsole.agent.TAMPER_DISPATCH"
        const val ACTION_TEST_OVERLAY = "io.github.haseebicious.kinconsole.agent.TEST_OVERLAY"
        private val BACKOFF_SECONDS = longArrayOf(2, 5, 15, 30, 60)

        @Volatile private var activeInstance: AgentTransportService? = null
        private val _connectionMode = MutableStateFlow(ConnectionMode.DISCONNECTED)
        val connectionMode: StateFlow<ConnectionMode> = _connectionMode
        private val _connectionDetail = MutableStateFlow("Not paired yet")
        val connectionDetail: StateFlow<String> = _connectionDetail

        fun showTestOverlay(context: Context) {
            val intent = Intent(context, AgentTransportService::class.java).apply {
                action = ACTION_TEST_OVERLAY
            }
            context.startForegroundService(intent)
        }

        fun start(context: Context, reconnect: Boolean = false) {
            val intent = Intent(context, AgentTransportService::class.java).apply {
                if (reconnect) action = ACTION_RECONNECT
            }
            context.startForegroundService(intent)
        }

        fun dispatchTamperAlertImmediately(context: Context, payload: TamperAlertPayload): Boolean {
            val inst = activeInstance
            if (inst != null) {
                return inst.emitTamperAlert(payload)
            }
            runCatching {
                val intent = Intent(context, AgentTransportService::class.java).apply {
                    action = ACTION_TAMPER_DISPATCH
                    putExtra("reason", payload.reason)
                    putExtra("detail", payload.detail)
                    putExtra("ts", payload.ts)
                }
                context.startForegroundService(intent)
            }
            return false
        }
    }
}
