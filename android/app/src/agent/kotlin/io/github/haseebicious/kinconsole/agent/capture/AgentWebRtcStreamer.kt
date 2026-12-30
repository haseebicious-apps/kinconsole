package io.github.haseebicious.kinconsole.agent.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import io.github.haseebicious.kinconsole.protocol.DisplayScaleMath
import io.github.haseebicious.kinconsole.protocol.WebRtcSignalPayload
import io.github.haseebicious.kinconsole.shared.network.TurnCredentialsDto
import io.github.haseebicious.kinconsole.shared.webrtc.WebRtcCore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * On-demand Agent WebRTC streamer:
 *  - Zero background encoding: starts VirtualDisplay + MediaCodec ONLY when an offer arrives.
 *  - Zero-copy GPU path: passes SurfaceTextureHelper's android.view.Surface across Shizuku AIDL
 *    with exact aspect-ratio-preserving 16-aligned dimensions synced across rotations.
 *  - Proper Unified Plan Answerer flow: setRemoteDescription(offer) FIRST, attach local video track
 *    to the matched transceiver (SEND_ONLY), apply Dual-Codec H.265 -> H.264 preferences, then createAnswer().
 *  - Signals VideoSource.capturerObserver.onCapturerStarted(true) so libwebrtc actively encodes frames.
 *  - Strict 15-second viewer heartbeat idle watchdog tears down everything automatically.
 */
class AgentWebRtcStreamer(
    private val context: Context,
    private val captureController: ShizukuCaptureController,
    private val scope: CoroutineScope,
    private val sendSignal: (peerId: String, payload: WebRtcSignalPayload) -> Unit,
) {
    @Volatile private var activeSessionId: String? = null
    @Volatile private var activePeerId: String? = null
    private var peerConnection: PeerConnection? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var captureSurface: Surface? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var watchdogJob: Job? = null
    private var rotationListener: DisplayManager.DisplayListener? = null
    private var lastRotation: Int = -1
    private var currentMaxShortEdge: Int = 720
    private val lastHeartbeatMs = AtomicLong(0L)
    private val remoteDescReady = AtomicBoolean(false)
    private val pendingIce = ConcurrentLinkedQueue<IceCandidate>()

    fun hasActiveStream(): Boolean = activeSessionId != null && peerConnection != null

    fun handleIncomingSignal(
        peerId: String,
        signal: WebRtcSignalPayload,
        turnCreds: TurnCredentialsDto?,
        hotspotDirectOnly: Boolean,
    ) {
        when (signal.kind) {
            "offer" -> startSession(peerId, signal, turnCreds, hotspotDirectOnly)
            "ice" -> {
                if (signal.sessionId == activeSessionId && !signal.candidate.isNullOrBlank()) {
                    val cand = IceCandidate(signal.sdpMid ?: "0", signal.sdpMLineIndex ?: 0, signal.candidate)
                    if (remoteDescReady.get()) {
                        peerConnection?.addIceCandidate(cand)
                    } else {
                        pendingIce.add(cand)
                    }
                }
            }
            "heartbeat" -> {
                if (signal.sessionId == activeSessionId) {
                    lastHeartbeatMs.set(System.currentTimeMillis())
                }
            }
            "stop" -> {
                if (signal.sessionId == activeSessionId || signal.sessionId.isBlank()) {
                    Log.i(TAG, "Received stop signal for session ${signal.sessionId}")
                    stopSession()
                }
            }
        }
    }

    private fun startSession(
        peerId: String,
        offer: WebRtcSignalPayload,
        turnCreds: TurnCredentialsDto?,
        hotspotDirectOnly: Boolean,
    ) {
        stopSession()
        val offerSdp = offer.sdp ?: return
        activeSessionId = offer.sessionId
        activePeerId = peerId
        lastHeartbeatMs.set(System.currentTimeMillis())
        remoteDescReady.set(false)
        pendingIce.clear()
        Log.i(TAG, "Starting WebRTC session ${offer.sessionId} for peer $peerId (codec=${offer.preferredCodec}, maxH=${offer.maxHeight}, fps=${offer.maxFps})")

        scope.launch(Dispatchers.Default) {
            val factory = WebRtcCore.getPeerConnectionFactory(context)
            val iceServers = WebRtcCore.buildIceServers(turnCreds, hotspotDirectOnly)
            val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            }

            val pc = factory.createPeerConnection(
                rtcConfig,
                object : PeerConnection.Observer {
                    override fun onIceCandidate(candidate: IceCandidate) {
                        sendSignal(
                            peerId,
                            WebRtcSignalPayload(
                                sessionId = offer.sessionId,
                                kind = "ice",
                                candidate = candidate.sdp,
                                sdpMid = candidate.sdpMid,
                                sdpMLineIndex = candidate.sdpMLineIndex,
                            ),
                        )
                    }

                    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                        Log.i(TAG, "Agent ICE connection state: $state")
                        if (state == PeerConnection.IceConnectionState.FAILED ||
                            state == PeerConnection.IceConnectionState.CLOSED
                        ) {
                            stopSession()
                        }
                    }

                    override fun onSignalingChange(s: PeerConnection.SignalingState?) = Unit
                    override fun onIceConnectionReceivingChange(b: Boolean) = Unit
                    override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) = Unit
                    override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) = Unit
                    override fun onAddStream(s: MediaStream?) = Unit
                    override fun onRemoveStream(s: MediaStream?) = Unit
                    override fun onDataChannel(dc: DataChannel?) = Unit
                    override fun onRenegotiationNeeded() = Unit
                    override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) = Unit
                },
            ) ?: run {
                emitError(peerId, offer.sessionId, "Failed to create PeerConnection")
                return@launch
            }
            peerConnection = pc

            // Compute exact aspect-ratio-preserving capture dimensions (portrait or landscape)
            val maxShortEdge = offer.maxHeight.coerceIn(360, 1080)
            currentMaxShortEdge = maxShortEdge
            val maxFps = offer.maxFps.coerceIn(5, 25)
            val maxBitrateKbps = offer.maxBitrateKbps.coerceIn(250, 1500)

            val (captureW, captureH, dpi, rotation) = computeRealDisplayCaptureSize(maxShortEdge)
            lastRotation = rotation

            // Zero-copy GPU Surface bridged from WebRTC SurfaceTextureHelper -> Shizuku uid 2000 VirtualDisplay
            val sth = SurfaceTextureHelper.create("kc-webrtc-capture", WebRtcCore.getEglBase().eglBaseContext)
            surfaceTextureHelper = sth
            val vSource = factory.createVideoSource(true)
            videoSource = vSource
            vSource.adaptOutputFormat(captureW, captureH, maxFps)
            sth.setTextureSize(captureW, captureH)

            // CRITICAL: Signal capturer started & listen BEFORE starting VirtualDisplay so frame #1 is never missed
            val frameCounter = AtomicLong(0L)
            vSource.capturerObserver.onCapturerStarted(true)
            sth.startListening { frame: VideoFrame ->
                val count = frameCounter.incrementAndGet()
                if (count == 1L || count % 60L == 0L) {
                    Log.i(TAG, "Captured frame #$count (${frame.rotatedWidth}x${frame.rotatedHeight})")
                }
                vSource.capturerObserver.onFrameCaptured(frame)
            }

            val surface = Surface(sth.surfaceTexture)
            captureSurface = surface

            val mirrorResult = captureController.startMirror(surface, captureW, captureH, dpi)
            if (mirrorResult.isFailure) {
                val msg = mirrorResult.exceptionOrNull()?.message ?: "Shizuku inactive — restart kirizuku on tablet"
                emitError(peerId, offer.sessionId, msg)
                stopSession()
                return@launch
            }

            registerRotationSync(sth)

            val track = factory.createVideoTrack("kc-screen-video", vSource).apply {
                setEnabled(true)
            }
            videoTrack = track

            // CRITICAL Unified Plan Answerer sequence:
            // 1. Apply remote OFFER first so PeerConnection creates the matching m-line transceiver.
            // 2. Attach our local video track + stream ID to that transceiver with SEND_ONLY + codec prefs.
            // 3. Create & send ANSWER.
            pc.setRemoteDescription(
                SimpleSdpObserver(
                    onSuccess = {
                        val videoTransceiver = pc.transceivers.firstOrNull {
                            it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO
                        }
                        if (videoTransceiver != null) {
                            videoTransceiver.sender.setTrack(track, false)
                            videoTransceiver.sender.streams = listOf("kc-stream")
                            videoTransceiver.direction = RtpTransceiver.RtpTransceiverDirection.SEND_ONLY
                            WebRtcCore.applyCodecPreferences(factory, videoTransceiver, offer.preferredCodec, isReceiver = false)
                        } else {
                            pc.addTrack(track, listOf("kc-stream"))
                        }

                        remoteDescReady.set(true)
                        while (true) {
                            val cand = pendingIce.poll() ?: break
                            pc.addIceCandidate(cand)
                        }

                        pc.createAnswer(
                            SimpleSdpObserver(
                                onCreateSuccess = { answerSdp ->
                                    pc.setLocalDescription(
                                        SimpleSdpObserver(
                                            onSuccess = {
                                                videoTransceiver?.let { applyEncodingLimits(it, maxBitrateKbps, maxFps) }
                                                Log.i(TAG, "Sending WebRTC ANSWER for session ${offer.sessionId}")
                                                sendSignal(
                                                    peerId,
                                                    WebRtcSignalPayload(
                                                        sessionId = offer.sessionId,
                                                        kind = "answer",
                                                        sdp = answerSdp.description,
                                                        preferredCodec = offer.preferredCodec,
                                                        maxHeight = maxShortEdge,
                                                        maxFps = maxFps,
                                                        maxBitrateKbps = maxBitrateKbps,
                                                    ),
                                                )
                                                startWatchdog()
                                            },
                                            onFailure = { err ->
                                                Log.e(TAG, "setLocalDescription failed: $err")
                                                emitError(peerId, offer.sessionId, "setLocalDescription: $err")
                                                stopSession()
                                            },
                                        ),
                                        answerSdp,
                                    )
                                },
                                onFailure = { err ->
                                    Log.e(TAG, "createAnswer failed: $err")
                                    emitError(peerId, offer.sessionId, "createAnswer: $err")
                                    stopSession()
                                },
                            ),
                            MediaConstraints(),
                        )
                    },
                    onFailure = { err ->
                        Log.e(TAG, "setRemoteDescription failed: $err")
                        emitError(peerId, offer.sessionId, "setRemoteDescription: $err")
                        stopSession()
                    },
                ),
                SessionDescription(SessionDescription.Type.OFFER, offerSdp),
            )
        }
    }

    private data class CaptureGeom(val width: Int, val height: Int, val dpi: Int, val rotation: Int)

    private fun computeRealDisplayCaptureSize(maxShortEdge: Int): CaptureGeom {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (display ?: wm.defaultDisplay)?.getRealMetrics(metrics)
        val rawW = if (metrics.widthPixels > 0) metrics.widthPixels else 1280
        val rawH = if (metrics.heightPixels > 0) metrics.heightPixels else 720
        val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else 240
        val aligned = DisplayScaleMath.computeAlignedSize(rawW, rawH, maxShortEdge)
        return CaptureGeom(aligned.width, aligned.height, dpi, display?.rotation ?: 0)
    }

    private fun registerRotationSync(sth: SurfaceTextureHelper) {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        rotationListener?.let { dm.unregisterDisplayListener(it) }
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                val geom = computeRealDisplayCaptureSize(currentMaxShortEdge)
                if (geom.rotation != lastRotation) {
                    lastRotation = geom.rotation
                    runCatching { sth.setTextureSize(geom.width, geom.height) }
                }
            }
        }
        rotationListener = listener
        dm.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
    }

    private fun applyEncodingLimits(transceiver: RtpTransceiver, maxBitrateKbps: Int, maxFps: Int) {
        runCatching {
            val sender = transceiver.sender
            val params = sender.parameters
            params.encodings?.forEach { enc ->
                enc.maxBitrateBps = maxBitrateKbps * 1000
                enc.maxFramerate = maxFps
            }
            sender.parameters = params
        }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch(Dispatchers.Default) {
            while (isActive && hasActiveStream()) {
                delay(3_000L)
                val silentMs = System.currentTimeMillis() - lastHeartbeatMs.get()
                if (silentMs >= WATCHDOG_TIMEOUT_MS) {
                    Log.i(TAG, "Viewer heartbeat timeout (${silentMs}ms) — tearing down on-demand stream")
                    stopSession()
                    break
                }
            }
        }
    }

    private fun emitError(peerId: String, sessionId: String, message: String) {
        sendSignal(
            peerId,
            WebRtcSignalPayload(
                sessionId = sessionId,
                kind = "error",
                error = message,
            ),
        )
    }

    @Synchronized
    fun stopSession() {
        val hadSession = activeSessionId != null
        watchdogJob?.cancel()
        watchdogJob = null
        activeSessionId = null
        activePeerId = null
        remoteDescReady.set(false)
        pendingIce.clear()

        runCatching {
            rotationListener?.let {
                (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(it)
            }
            rotationListener = null
        }
        runCatching { captureController.stopMirror() }
        runCatching { surfaceTextureHelper?.stopListening() }
        runCatching { videoSource?.capturerObserver?.onCapturerStopped() }
        runCatching { captureSurface?.release() }
        captureSurface = null
        runCatching { videoTrack?.dispose() }
        videoTrack = null
        runCatching { videoSource?.dispose() }
        videoSource = null
        runCatching { surfaceTextureHelper?.dispose() }
        surfaceTextureHelper = null
        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        peerConnection = null
        if (hadSession) {
            Log.i(TAG, "WebRTC session stopped and VirtualDisplay released")
        }
    }

    companion object {
        private const val TAG = "AgentWebRtcStreamer"
        private const val WATCHDOG_TIMEOUT_MS = 15_000L
    }
}

private class SimpleSdpObserver(
    private val onSuccess: () -> Unit = {},
    private val onCreateSuccess: (SessionDescription) -> Unit = {},
    private val onFailure: (String) -> Unit = {},
) : SdpObserver {
    override fun onCreateSuccess(sdp: SessionDescription) = onCreateSuccess.invoke(sdp)
    override fun onSetSuccess() = onSuccess.invoke()
    override fun onCreateFailure(err: String?) = onFailure.invoke(err ?: "unknown")
    override fun onSetFailure(err: String?) = onFailure.invoke(err ?: "unknown")
}
