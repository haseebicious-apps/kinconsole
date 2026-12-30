package io.github.haseebicious.kinconsole.parent.hotspot

import android.util.Log
import io.github.haseebicious.kinconsole.protocol.AuthChallenge
import io.github.haseebicious.kinconsole.protocol.AuthClientFrame
import io.github.haseebicious.kinconsole.protocol.AuthResult
import io.github.haseebicious.kinconsole.protocol.Envelope
import io.github.haseebicious.kinconsole.protocol.PairingCrypto
import io.github.haseebicious.kinconsole.protocol.ProtocolJson
import io.netty.bootstrap.ServerBootstrap
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInitializer
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.channel.nio.NioEventLoopGroup
import io.netty.channel.socket.SocketChannel
import io.netty.channel.socket.nio.NioServerSocketChannel
import io.netty.handler.codec.http.HttpObjectAggregator
import io.netty.handler.codec.http.HttpServerCodec
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler
import io.netty.handler.ssl.SslHandler
import kotlinx.serialization.encodeToString
import java.io.ByteArrayInputStream
import java.net.NetworkInterface
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Lightweight embedded Netty TLS WebSocket signaling server running ONLY in the Parent flavor
 * on 0.0.0.0:8443 using the household's QR-pinned self-signed ECDSA P-256 certificate.
 *
 * Powers 100% Offline Road-Trip Hotspot Direct Mode (zero cellular signal, zero STUN/TURN).
 */
class HotspotTlsServer(
    private val port: Int,
    private val householdId: String,
    private val pkcs12Bytes: ByteArray,
    private val enrollSecret: ByteArray,
    private val knownPubkeysProvider: () -> Map<String, String>,
    private val onAgentEnrolled: (deviceId: String, deviceName: String, pubkeyB64: String) -> Unit,
    private val onAgentConnected: (deviceId: String) -> Unit,
    private val onAgentDisconnected: (deviceId: String) -> Unit,
    private val onEnvelopeFromAgent: (Envelope) -> Unit,
) {
    private var bossGroup: NioEventLoopGroup? = null
    private var workerGroup: NioEventLoopGroup? = null
    private var serverChannel: Channel? = null

    private val authenticatedChannels = ConcurrentHashMap<String, Channel>()
    private val usedEnrollmentTokens = ConcurrentHashMap.newKeySet<String>()

    @Synchronized
    fun start(): Boolean {
        if (serverChannel?.isActive == true) return true
        return runCatching {
            val sslContext = buildSslContext(pkcs12Bytes)
            val boss = NioEventLoopGroup(1)
            val worker = NioEventLoopGroup(2)
            bossGroup = boss
            workerGroup = worker

            val bootstrap = ServerBootstrap()
                .group(boss, worker)
                .channel(NioServerSocketChannel::class.java)
                .childHandler(
                    object : ChannelInitializer<SocketChannel>() {
                        override fun initChannel(ch: SocketChannel) {
                            val engine = sslContext.createSSLEngine().apply { useClientMode = false }
                            ch.pipeline().addLast(SslHandler(engine))
                            ch.pipeline().addLast(HttpServerCodec())
                            ch.pipeline().addLast(HttpObjectAggregator(65536))
                            ch.pipeline().addLast(WebSocketServerProtocolHandler("/ws", null, true, 512 * 1024))
                            ch.pipeline().addLast(AgentSocketHandler())
                        }
                    },
                )

            serverChannel = bootstrap.bind("0.0.0.0", port).sync().channel()
            Log.i(TAG, "Hotspot Direct TLS WS server listening on 0.0.0.0:$port")
            true
        }.onFailure {
            Log.e(TAG, "Failed to start HotspotTlsServer: ${it.message}", it)
            stop()
        }.getOrDefault(false)
    }

    fun sendToAgent(deviceId: String, envelope: Envelope): Boolean {
        val raw = envelope.encode()
        if (deviceId == "broadcast") {
            var count = 0
            authenticatedChannels.values.forEach { ch ->
                if (ch.isActive) {
                    ch.writeAndFlush(TextWebSocketFrame(raw))
                    count++
                }
            }
            return count > 0
        }
        val ch = authenticatedChannels[deviceId] ?: return false
        if (!ch.isActive) return false
        ch.writeAndFlush(TextWebSocketFrame(raw))
        return true
    }

    fun connectedAgentIds(): Set<String> = authenticatedChannels.keys.toSet()

    @Synchronized
    fun stop() {
        runCatching { serverChannel?.close()?.syncUninterruptibly() }
        serverChannel = null
        authenticatedChannels.clear()
        runCatching { workerGroup?.shutdownGracefully() }
        runCatching { bossGroup?.shutdownGracefully() }
        workerGroup = null
        bossGroup = null
    }

    private inner class AgentSocketHandler : SimpleChannelInboundHandler<TextWebSocketFrame>() {
        private var challengeNonce: ByteArray? = null
        private var authenticatedDeviceId: String? = null

        override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
            if (evt is WebSocketServerProtocolHandler.HandshakeComplete) {
                val nonce = PairingCrypto.randomNonce(32)
                challengeNonce = nonce
                val frame = AuthChallenge(
                    nonce = Base64.getEncoder().encodeToString(nonce),
                    ts = System.currentTimeMillis(),
                )
                ctx.writeAndFlush(TextWebSocketFrame(ProtocolJson.encodeToString(frame)))
            }
            super.userEventTriggered(ctx, evt)
        }

        override fun channelRead0(ctx: ChannelHandlerContext, msg: TextWebSocketFrame) {
            val text = msg.text()
            val devId = authenticatedDeviceId
            if (devId == null) {
                handleHandshake(ctx, text)
            } else {
                runCatching { Envelope.decode(text) }.onSuccess { env ->
                    onEnvelopeFromAgent(env.copy(from = devId))
                }
            }
        }

        private fun handleHandshake(ctx: ChannelHandlerContext, text: String) {
            val nonce = challengeNonce
            challengeNonce = null // single-use
            if (nonce == null) {
                ctx.close()
                return
            }
            val frame = runCatching { ProtocolJson.decodeFromString<AuthClientFrame>(text) }.getOrNull()
            if (frame == null) {
                ctx.writeAndFlush(TextWebSocketFrame(ProtocolJson.encodeToString(AuthResult(type = "auth_error", code = "bad_handshake"))))
                ctx.close()
                return
            }

            if (frame.type == "enroll_request") {
                val token = frame.enrollmentToken.orEmpty()
                val tokenValid = PairingCrypto.verifyEnrollmentToken(enrollSecret, token, householdId) &&
                    usedEnrollmentTokens.add(token)
                val sigValid = PairingCrypto.verifyChallenge(frame.pubkey, frame.deviceId, nonce, frame.ts, frame.sig)
                if (!tokenValid || !sigValid) {
                    ctx.writeAndFlush(TextWebSocketFrame(ProtocolJson.encodeToString(AuthResult(type = "auth_error", code = "invalid_token"))))
                    ctx.close()
                    return
                }
                onAgentEnrolled(frame.deviceId, frame.deviceName ?: "Tablet", frame.pubkey)
                completeAuth(ctx, frame.deviceId, frame.role)
                return
            }

            if (frame.type == "auth_response") {
                val knownPub = knownPubkeysProvider()[frame.deviceId]
                val valid = knownPub != null &&
                    PairingCrypto.verifyChallenge(knownPub, frame.deviceId, nonce, frame.ts, frame.sig)
                if (!valid) {
                    ctx.writeAndFlush(TextWebSocketFrame(ProtocolJson.encodeToString(AuthResult(type = "auth_error", code = "invalid_signature"))))
                    ctx.close()
                    return
                }
                completeAuth(ctx, frame.deviceId, frame.role)
                return
            }

            ctx.close()
        }

        private fun completeAuth(ctx: ChannelHandlerContext, deviceId: String, role: String) {
            authenticatedDeviceId = deviceId
            authenticatedChannels[deviceId] = ctx.channel()
            ctx.writeAndFlush(
                TextWebSocketFrame(
                    ProtocolJson.encodeToString(
                        AuthResult(
                            type = "auth_ok",
                            deviceId = deviceId,
                            householdId = householdId,
                            role = role,
                            serverTs = System.currentTimeMillis(),
                        ),
                    ),
                ),
            )
            onAgentConnected(deviceId)
        }

        override fun channelInactive(ctx: ChannelHandlerContext) {
            authenticatedDeviceId?.let { id ->
                authenticatedChannels.remove(id, ctx.channel())
                onAgentDisconnected(id)
            }
            super.channelInactive(ctx)
        }
    }

    private fun buildSslContext(p12: ByteArray): SSLContext {
        val pass = "kinconsole".toCharArray()
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(ByteArrayInputStream(p12), pass)
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, pass)
        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, null)
        }
    }

    companion object {
        private const val TAG = "HotspotTlsServer"

        /** Checks whether Android Wi-Fi hotspot tether interface (ap0 / swlan0 / wlan*) is currently active. */
        fun isAndroidHotspotInterfaceActive(): Boolean {
            return runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                ifaces.any { iface ->
                    iface.isUp && !iface.isLoopback &&
                        (iface.name.startsWith("ap") || iface.name.startsWith("swlan") || iface.name.startsWith("softap"))
                }
            }.getOrDefault(false)
        }

        /** Finds this Parent phone's local RFC 1918 Wi-Fi or Hotspot IPv4 address for direct local pairing. */
        fun findLocalRfc1918Ipv4(): String? {
            return runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                val candidates = mutableListOf<Pair<Int, String>>()
                for (iface in ifaces) {
                    if (!iface.isUp || iface.isLoopback) continue
                    val name = iface.name.lowercase()
                    // Exclude cellular carrier CGNAT / VPN / dummy interfaces (rmnet*, ccmni*, pdp*, tun*, v4-*)
                    if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp") ||
                        name.startsWith("tun") || name.startsWith("v4-") || name.startsWith("dummy")
                    ) {
                        continue
                    }
                    val priority = when {
                        name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") -> 1
                        name.startsWith("wlan") -> 2
                        name.startsWith("eth") || name.startsWith("rndis") -> 3
                        else -> 4
                    }
                    for (addr in iface.inetAddresses.toList()) {
                        val host = addr.hostAddress ?: continue
                        if (io.github.haseebicious.kinconsole.protocol.PinnedTlsVerifier.isRfc1918PrivateIpv4(host)) {
                            candidates += priority to host
                        }
                    }
                }
                candidates.minByOrNull { it.first }?.second
            }.getOrNull()
        }
    }
}
