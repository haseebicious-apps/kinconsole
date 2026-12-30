package io.github.haseebicious.kinconsole.parent.webrtc

import android.content.Context
import android.util.Log
import io.github.haseebicious.kinconsole.protocol.WebRtcSignalPayload
import io.github.haseebicious.kinconsole.shared.network.TurnCredentialsDto
import io.github.haseebicious.kinconsole.shared.webrtc.WebRtcCore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

data class ViewerStreamStats(
    val codec: String = "—",
    val resolution: String = "connecting",
    val fps: Int = 0,
    val bitrateKbps: Int = 0,
    val iceRoute: String = "—",
    val error: String? = null,
)

/**
 * Parent-side WebRTC live screen receiver:
 *  - Negotiates H.265 preferred / H.264 fallback via RtpTransceiver.setCodecPreferences.
 *  - Buffers remote ICE candidates until setRemoteDescription(answer) succeeds.
 *  - Detects 12-second answer timeout with an actionable error instead of hanging.
 *  - Polls live RTCStatsReport for HUD pill (codec / resolution / FPS / kbps / ICE route).
 *  - Sends 5s heartbeats so the Agent's 15s idle watchdog stays alive while viewing.
 */
class ParentWebRtcViewer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val sendSignal: (targetDeviceId: String, payload: WebRtcSignalPayload) -> Unit,
) {
    private val _stats = MutableStateFlow(ViewerStreamStats())
    val stats: StateFlow<ViewerStreamStats> = _stats

    @Volatile private var activeDeviceId: String? = null
    @Volatile private var activeSessionId: String? = null
    private var peerConnection: PeerConnection? = null
    private var remoteTrack: VideoTrack? = null
    private var sink: VideoSink? = null
    private var heartbeatJob: Job? = null
    private var statsJob: Job? = null
    private var answerTimeoutJob: Job? = null
    private var prevBytes = 0L
    private var prevTimestampUs = 0.0
    private val remoteDescReady = AtomicBoolean(false)
    private val pendingIce = ConcurrentLinkedQueue<IceCandidate>()

    @Synchronized
    fun attachSink(videoSink: VideoSink?) {
        sink?.let { old -> runCatching { remoteTrack?.removeSink(old) } }
        sink = videoSink
        videoSink?.let { s ->
            remoteTrack?.let { t ->
                runCatching { t.addSink(s) }
                Log.i(TAG, "Attached VideoSink to active remote track ${t.id()}")
            }
        }
    }

    @Synchronized
    private fun bindRemoteTrack(track: VideoTrack) {
        if (remoteTrack === track) return
        sink?.let { old -> runCatching { remoteTrack?.removeSink(old) } }
        remoteTrack = track
        track.setEnabled(true)
        sink?.let { s ->
            runCatching { track.addSink(s) }
            Log.i(TAG, "Bound remote VideoTrack ${track.id()} to active VideoSink")
        }
    }

    fun startWatching(
        deviceId: String,
        turnCreds: TurnCredentialsDto?,
        hotspotDirectOnly: Boolean,
        preferredCodec: String = "H265",
        maxHeight: Int = 720,
        maxFps: Int = 15,
        maxBitrateKbps: Int = 650,
    ) {
        stopWatching(notifyAgent = true)
        val sessionId = UUID.randomUUID().toString()
        activeDeviceId = deviceId
        activeSessionId = sessionId
        remoteDescReady.set(false)
        pendingIce.clear()
        _stats.value = ViewerStreamStats(resolution = "negotiating…")

        val factory = WebRtcCore.getPeerConnectionFactory(context)
        val iceServers = WebRtcCore.buildIceServers(turnCreds, hotspotDirectOnly)
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }

        val pc = factory.createPeerConnection(
            rtcConfig,
            object : PeerConnection.Observer {
                override fun onIceCandidate(candidate: IceCandidate) {
                    sendSignal(
                        deviceId,
                        WebRtcSignalPayload(
                            sessionId = sessionId,
                            kind = "ice",
                            candidate = candidate.sdp,
                            sdpMid = candidate.sdpMid,
                            sdpMLineIndex = candidate.sdpMLineIndex,
                        ),
                    )
                }

                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                    val track = receiver?.track() as? VideoTrack ?: return
                    bindRemoteTrack(track)
                }

                override fun onTrack(transceiver: RtpTransceiver?) {
                    val track = transceiver?.receiver?.track() as? VideoTrack ?: return
                    bindRemoteTrack(track)
                }

                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                    Log.i(TAG, "Parent ICE connection state: $state")
                    if (state == PeerConnection.IceConnectionState.FAILED) {
                        _stats.value = _stats.value.copy(error = "WebRTC ICE connection failed — check network or TURN server")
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
            },
        ) ?: return
        peerConnection = pc

        val transceiver = pc.addTransceiver(
            org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
        )
        WebRtcCore.applyCodecPreferences(factory, transceiver, preferredCodec, isReceiver = true)
        (transceiver.receiver.track() as? VideoTrack)?.let { bindRemoteTrack(it) }

        pc.createOffer(
            object : SdpObserver {
                override fun onCreateSuccess(offer: SessionDescription) {
                    pc.setLocalDescription(
                        object : SdpObserver {
                            override fun onSetSuccess() {
                                sendSignal(
                                    deviceId,
                                    WebRtcSignalPayload(
                                        sessionId = sessionId,
                                        kind = "offer",
                                        sdp = offer.description,
                                        preferredCodec = preferredCodec,
                                        maxHeight = maxHeight,
                                        maxFps = maxFps,
                                        maxBitrateKbps = maxBitrateKbps,
                                    ),
                                )
                                startLoops(deviceId, sessionId)
                            }
                            override fun onCreateSuccess(p0: SessionDescription?) = Unit
                            override fun onCreateFailure(p0: String?) = Unit
                            override fun onSetFailure(err: String?) {
                                _stats.value = _stats.value.copy(error = err)
                            }
                        },
                        offer,
                    )
                }
                override fun onSetSuccess() = Unit
                override fun onCreateFailure(err: String?) {
                    _stats.value = _stats.value.copy(error = err)
                }
                override fun onSetFailure(p0: String?) = Unit
            },
            MediaConstraints(),
        )
    }

    fun handleIncomingSignal(fromDeviceId: String, payload: WebRtcSignalPayload) {
        if (fromDeviceId != activeDeviceId || payload.sessionId != activeSessionId) return
        val pc = peerConnection ?: return
        when (payload.kind) {
            "answer" -> {
                answerTimeoutJob?.cancel()
                val sdp = payload.sdp ?: return
                pc.setRemoteDescription(
                    object : SdpObserver {
                        override fun onCreateSuccess(p0: SessionDescription?) = Unit
                        override fun onSetSuccess() {
                            Log.i(TAG, "Parent setRemoteDescription(ANSWER) succeeded")
                            pc.transceivers.firstOrNull {
                                it.mediaType == org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO
                            }?.receiver?.track()?.let { t ->
                                if (t is VideoTrack) bindRemoteTrack(t)
                            }
                            remoteDescReady.set(true)
                            while (true) {
                                val cand = pendingIce.poll() ?: break
                                pc.addIceCandidate(cand)
                            }
                        }
                        override fun onCreateFailure(p0: String?) = Unit
                        override fun onSetFailure(err: String?) {
                            _stats.value = _stats.value.copy(error = err)
                        }
                    },
                    SessionDescription(SessionDescription.Type.ANSWER, sdp),
                )
            }
            "ice" -> {
                val candStr = payload.candidate ?: return
                val cand = IceCandidate(payload.sdpMid ?: "0", payload.sdpMLineIndex ?: 0, candStr)
                if (remoteDescReady.get()) {
                    pc.addIceCandidate(cand)
                } else {
                    pendingIce.add(cand)
                }
            }
            "error" -> {
                answerTimeoutJob?.cancel()
                _stats.value = _stats.value.copy(error = payload.error ?: "Agent stream error")
                stopWatching(notifyAgent = false)
            }
            "stop" -> stopWatching(notifyAgent = false)
        }
    }

    private fun startLoops(deviceId: String, sessionId: String) {
        answerTimeoutJob?.cancel()
        answerTimeoutJob = scope.launch(Dispatchers.Default) {
            delay(12_000L)
            if (activeSessionId == sessionId && !remoteDescReady.get()) {
                _stats.value = _stats.value.copy(
                    error = "No response from tablet after 12s — verify tablet is online and kirizuku is running",
                )
            }
        }
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch(Dispatchers.Default) {
            while (isActive && activeSessionId == sessionId) {
                delay(5_000L)
                sendSignal(deviceId, WebRtcSignalPayload(sessionId = sessionId, kind = "heartbeat"))
            }
        }
        statsJob?.cancel()
        statsJob = scope.launch(Dispatchers.Default) {
            while (isActive && activeSessionId == sessionId) {
                delay(2_000L)
                pollStats()
            }
        }
    }

    private fun pollStats() {
        val pc = peerConnection ?: return
        pc.getStats { report ->
            val codecs = mutableMapOf<String, String>()
            val candidateTypes = mutableMapOf<String, String>()
            var nominatedLocalId: String? = null

            report.statsMap.values.forEach { stat ->
                when (stat.type) {
                    "codec" -> {
                        val mime = stat.members["mimeType"]?.toString() ?: ""
                        codecs[stat.id] = mime.substringAfter('/').uppercase()
                    }
                    "local-candidate", "remote-candidate" -> {
                        candidateTypes[stat.id] = stat.members["candidateType"]?.toString() ?: "p2p"
                    }
                    "candidate-pair" -> {
                        val state = stat.members["state"]?.toString()
                        val nom = stat.members["nominated"] == true
                        if (state == "succeeded" && nom) {
                            nominatedLocalId = stat.members["localCandidateId"]?.toString()
                        }
                    }
                }
            }

            var codec = _stats.value.codec
            var width = 0
            var height = 0
            var fps = 0
            var kbps = _stats.value.bitrateKbps
            val iceRoute = nominatedLocalId?.let { candidateTypes[it] } ?: "host"

            report.statsMap.values.forEach { stat ->
                if (stat.type == "inbound-rtp" && stat.members["kind"]?.toString() == "video") {
                    width = (stat.members["frameWidth"] as? Number)?.toInt() ?: 0
                    height = (stat.members["frameHeight"] as? Number)?.toInt() ?: 0
                    fps = (stat.members["framesPerSecond"] as? Number)?.toInt() ?: 0
                    val codecId = stat.members["codecId"]?.toString()
                    if (codecId != null && codecs.containsKey(codecId)) {
                        codec = codecs[codecId] ?: codec
                    }
                    val bytes = (stat.members["bytesReceived"] as? Number)?.toLong() ?: 0L
                    if (prevTimestampUs > 0 && stat.timestampUs > prevTimestampUs) {
                        val dtSec = (stat.timestampUs - prevTimestampUs) / 1_000_000.0
                        kbps = (((bytes - prevBytes) * 8.0) / (dtSec * 1000.0)).toInt().coerceAtLeast(0)
                    }
                    prevBytes = bytes
                    prevTimestampUs = stat.timestampUs
                }
            }

            val res = if (width > 0 && height > 0) "${width}×${height}" else _stats.value.resolution
            _stats.value = _stats.value.copy(
                codec = codec,
                resolution = res,
                fps = fps,
                bitrateKbps = kbps,
                iceRoute = iceRoute,
                error = if (width > 0) null else _stats.value.error,
            )
        }
    }

    @Synchronized
    fun stopWatching(notifyAgent: Boolean) {
        val dev = activeDeviceId
        val sess = activeSessionId
        answerTimeoutJob?.cancel()
        heartbeatJob?.cancel()
        statsJob?.cancel()
        activeDeviceId = null
        activeSessionId = null
        remoteDescReady.set(false)
        pendingIce.clear()
        prevBytes = 0L
        prevTimestampUs = 0.0

        if (notifyAgent && dev != null && sess != null) {
            sendSignal(dev, WebRtcSignalPayload(sessionId = sess, kind = "stop"))
        }
        sink?.let { s -> runCatching { remoteTrack?.removeSink(s) } }
        remoteTrack = null
        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        peerConnection = null
    }

    companion object {
        private const val TAG = "ParentWebRtcViewer"
    }
}
