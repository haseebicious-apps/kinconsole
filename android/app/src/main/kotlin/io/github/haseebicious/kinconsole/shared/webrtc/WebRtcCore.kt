package io.github.haseebicious.kinconsole.shared.webrtc

import android.content.Context
import io.github.haseebicious.kinconsole.protocol.CodecPreferences
import io.github.haseebicious.kinconsole.protocol.VideoCodecDescriptor
import io.github.haseebicious.kinconsole.shared.network.TurnCredentialsDto
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpCapabilities
import org.webrtc.RtpTransceiver
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoEncoder
import org.webrtc.VideoEncoderFactory
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared WebRTC factory & Dual-Codec (Option 1: H.265 preferred, H.264 fallback) helper.
 */
object WebRtcCore {
    private val initialized = AtomicBoolean(false)
    @Volatile private var eglBase: EglBase? = null
    @Volatile private var factory: PeerConnectionFactory? = null

    @Synchronized
    fun getEglBase(): EglBase {
        return eglBase ?: EglBase.create().also { eglBase = it }
    }

    @Synchronized
    fun getPeerConnectionFactory(context: Context): PeerConnectionFactory {
        factory?.let { return it }
        if (initialized.compareAndSet(false, true)) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions(),
            )
        }
        val sharedContext = getEglBase().eglBaseContext
        val encoderFactory = PrioritizedHardwareEncoderFactory(
            DefaultVideoEncoderFactory(sharedContext, true, true),
        )
        val decoderFactory = DefaultVideoDecoderFactory(sharedContext)
        return PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
            .also { factory = it }
    }

    /**
     * Reorders video codec capabilities on an RtpTransceiver so H.265 (HEVC) is negotiated
     * first on supported peers (Android, Chrome 136+, Edge, Safari 18+), with clean H.264
     * fallback for Firefox / H.264-only decoders.
     */
    fun applyCodecPreferences(
        factory: PeerConnectionFactory,
        transceiver: RtpTransceiver,
        preferredCodec: String = "H265",
        isReceiver: Boolean = false,
    ) {
        val caps = if (isReceiver) {
            factory.getRtpReceiverCapabilities(org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
        } else {
            factory.getRtpSenderCapabilities(org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
        } ?: return
        val codecs = caps.codecs ?: return
        if (codecs.isEmpty()) return

        val ordered = orderRtpCodecs(codecs, preferredCodec)
        runCatching { transceiver.setCodecPreferences(ordered) }
    }

    fun orderRtpCodecs(
        codecs: List<RtpCapabilities.CodecCapability>,
        preferredCodec: String = "H265",
    ): List<RtpCapabilities.CodecCapability> {
        val descriptors = codecs.mapIndexed { idx, c ->
            val shortName = c.mimeType.substringAfter('/').uppercase()
            VideoCodecDescriptor(
                name = shortName,
                params = (c.parameters ?: emptyMap()) + ("_idx" to idx.toString()),
            )
        }
        val prioritized = CodecPreferences.prioritize(descriptors, preferredCodec)
        return prioritized.mapNotNull { desc ->
            val idx = desc.params["_idx"]?.toIntOrNull()
            if (idx != null && idx in codecs.indices) codecs[idx] else null
        }
    }

    fun buildIceServers(turnCreds: TurnCredentialsDto?, hotspotDirectOnly: Boolean): List<PeerConnection.IceServer> {
        if (hotspotDirectOnly || turnCreds == null) {
            return emptyList() // Pure local host candidates — zero STUN/TURN, zero cellular data
        }
        return turnCreds.iceServers.mapNotNull { dto ->
            if (dto.urls.isEmpty()) return@mapNotNull null
            val builder = PeerConnection.IceServer.builder(dto.urls)
            if (!dto.username.isNullOrBlank()) builder.setUsername(dto.username)
            if (!dto.credential.isNullOrBlank()) builder.setPassword(dto.credential)
            builder.createIceServer()
        }
    }
}

/**
 * Wraps WebRTC's DefaultVideoEncoderFactory so hardware H.265 is advertised before H.264.
 */
private class PrioritizedHardwareEncoderFactory(
    private val delegate: VideoEncoderFactory,
) : VideoEncoderFactory {
    override fun createEncoder(info: VideoCodecInfo): VideoEncoder? = delegate.createEncoder(info)

    override fun getSupportedCodecs(): Array<VideoCodecInfo> {
        val raw = delegate.supportedCodecs.toList()
        val descriptors = raw.mapIndexed { idx, info ->
            VideoCodecDescriptor(info.name, info.params + ("_idx" to idx.toString()))
        }
        val sorted = CodecPreferences.prioritize(descriptors, "H265")
        return sorted.mapNotNull { d ->
            d.params["_idx"]?.toIntOrNull()?.let { raw[it] }
        }.toTypedArray()
    }
}
