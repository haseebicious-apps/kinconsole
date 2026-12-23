// WebRTC receiver manager for KinConsole PC Second-Screen Dashboard.
// Negotiates H.265 (HEVC) preferred with seamless H.264 fallback (e.g. Firefox),
// tracks live ICE candidate type (host / srflx / relay), codec, FPS & bitrate,
// and emits 5s viewer heartbeats to satisfy the agent's 15s idle watchdog.

export class LiveStreamSession {
  constructor({ deviceId, videoEl, hudEl, sendSignal, iceServers, preferredCodec = 'H265', maxHeight = 720, maxFps = 15, maxBitrateKbps = 650, onError }) {
    this.deviceId = deviceId;
    this.videoEl = videoEl;
    this.hudEl = hudEl;
    this.sendSignal = sendSignal;
    this.iceServers = iceServers || [];
    this.preferredCodec = preferredCodec;
    this.maxHeight = maxHeight;
    this.maxFps = maxFps;
    this.maxBitrateKbps = maxBitrateKbps;
    this.onError = onError || (() => {});
    this.sessionId = crypto.randomUUID ? crypto.randomUUID() : `sess-${Date.now()}-${Math.random().toString(16).slice(2)}`;
    this.pc = null;
    this.heartbeatTimer = null;
    this.statsTimer = null;
    this.prevBytes = 0;
    this.prevTs = 0;
    this.closed = false;
  }

  async start() {
    this.pc = new RTCPeerConnection({ iceServers: this.iceServers });

    const transceiver = this.pc.addTransceiver('video', { direction: 'recvonly' });
    this.applyCodecPreferences(transceiver);

    this.pc.ontrack = (ev) => {
      if (ev.streams && ev.streams[0]) {
        this.videoEl.srcObject = ev.streams[0];
      } else {
        const ms = new MediaStream([ev.track]);
        this.videoEl.srcObject = ms;
      }
      this.videoEl.play().catch(() => {});
    };

    this.pc.onicecandidate = (ev) => {
      if (ev.candidate && !this.closed) {
        this.sendSignal(this.deviceId, {
          session_id: this.sessionId,
          kind: 'ice',
          candidate: ev.candidate.candidate,
          sdp_mid: ev.candidate.sdpMid,
          sdp_mline_index: ev.candidate.sdpMLineIndex,
        });
      }
    };

    this.pc.onconnectionstatechange = () => {
      if (!this.pc) return;
      if (this.pc.connectionState === 'failed' || this.pc.connectionState === 'disconnected') {
        this.updateHud(`State: ${this.pc.connectionState}`);
      }
    };

    const offer = await this.pc.createOffer();
    await this.pc.setLocalDescription(offer);

    this.sendSignal(this.deviceId, {
      session_id: this.sessionId,
      kind: 'offer',
      sdp: offer.sdp,
      preferred_codec: this.preferredCodec,
      max_height: this.maxHeight,
      max_fps: this.maxFps,
      max_bitrate_kbps: this.maxBitrateKbps,
    });

    // Heartbeat every 5s (agent watchdog closes after 15s silence)
    this.heartbeatTimer = setInterval(() => {
      if (!this.closed) {
        this.sendSignal(this.deviceId, {
          session_id: this.sessionId,
          kind: 'heartbeat',
        });
      }
    }, 5000);

    this.statsTimer = setInterval(() => this.pollStats(), 2000);
    this.updateHud('Negotiating…');
  }

  applyCodecPreferences(transceiver) {
    if (typeof RTCRtpReceiver === 'undefined' || !RTCRtpReceiver.getCapabilities || !transceiver.setCodecPreferences) {
      return;
    }
    const caps = RTCRtpReceiver.getCapabilities('video');
    if (!caps || !caps.codecs) return;

    const h265 = caps.codecs.filter((c) => c.mimeType.toLowerCase() === 'video/h265');
    const h264 = caps.codecs.filter((c) => c.mimeType.toLowerCase() === 'video/h264');
    const rest = caps.codecs.filter((c) => {
      const m = c.mimeType.toLowerCase();
      return m !== 'video/h265' && m !== 'video/h264';
    });

    const ordered = this.preferredCodec === 'H265'
      ? [...h265, ...h264, ...rest]
      : [...h264, ...h265, ...rest];

    if (ordered.length > 0) {
      try {
        transceiver.setCodecPreferences(ordered);
      } catch (_) {
        // Browser may restrict RTX/FEC ordering; safe fallback to default SDP
      }
    }
  }

  async handleSignal(payload) {
    if (this.closed || !this.pc) return;
    if (payload.session_id && payload.session_id !== this.sessionId) return;

    if (payload.kind === 'answer' && payload.sdp) {
      await this.pc.setRemoteDescription(new RTCSessionDescription({ type: 'answer', sdp: payload.sdp }));
    } else if (payload.kind === 'ice' && payload.candidate) {
      await this.pc.addIceCandidate(new RTCIceCandidate({
        candidate: payload.candidate,
        sdpMid: payload.sdp_mid || '0',
        sdpMLineIndex: payload.sdp_mline_index ?? 0,
      }));
    } else if (payload.kind === 'error') {
      this.updateHud(`Error: ${payload.error || 'stream failed'}`);
      this.onError(payload.error || 'Stream error');
      this.stop(false);
    } else if (payload.kind === 'stop') {
      this.stop(false);
    }
  }

  async pollStats() {
    if (!this.pc || this.closed) return;
    try {
      const stats = await this.pc.getStats();
      let codecName = '?';
      let fps = 0;
      let width = 0;
      let height = 0;
      let kbps = 0;
      let iceRoute = '?';

      const codecs = new Map();
      const candidates = new Map();
      let selectedPair = null;

      stats.forEach((r) => {
        if (r.type === 'codec') codecs.set(r.id, r);
        if (r.type === 'local-candidate' || r.type === 'remote-candidate') candidates.set(r.id, r);
        if (r.type === 'candidate-pair' && r.state === 'succeeded' && (r.nominated || r.selected)) {
          selectedPair = r;
        }
      });

      if (selectedPair) {
        const local = candidates.get(selectedPair.localCandidateId);
        const remote = candidates.get(selectedPair.remoteCandidateId);
        iceRoute = local?.candidateType || remote?.candidateType || 'p2p';
      }

      stats.forEach((r) => {
        if (r.type === 'inbound-rtp' && r.kind === 'video') {
          fps = Math.round(r.framesPerSecond || 0);
          width = r.frameWidth || 0;
          height = r.frameHeight || 0;
          if (r.codecId && codecs.has(r.codecId)) {
            codecName = (codecs.get(r.codecId).mimeType || '').replace('video/', '').toUpperCase();
          }
          if (this.prevTs > 0 && r.timestamp > this.prevTs) {
            const dt = (r.timestamp - this.prevTs) / 1000;
            kbps = Math.round(((r.bytesReceived - this.prevBytes) * 8) / (dt * 1000));
          }
          this.prevBytes = r.bytesReceived || 0;
          this.prevTs = r.timestamp || 0;
        }
      });

      const res = width && height ? `${width}×${height}` : 'connecting';
      this.updateHud(`${codecName} · ${res} · ${fps}fps · ${kbps}kbps · ICE:${iceRoute}`);
    } catch (_) {
      // ignore transient stats error
    }
  }

  updateHud(text) {
    if (this.hudEl) {
      this.hudEl.textContent = text;
      this.hudEl.classList.remove('hidden');
    }
  }

  stop(notifyPeer = true) {
    if (this.closed) return;
    this.closed = true;
    clearInterval(this.heartbeatTimer);
    clearInterval(this.statsTimer);
    if (notifyPeer) {
      this.sendSignal(this.deviceId, { session_id: this.sessionId, kind: 'stop' });
    }
    if (this.pc) {
      this.pc.close();
      this.pc = null;
    }
    if (this.videoEl) {
      this.videoEl.srcObject = null;
    }
    if (this.hudEl) {
      this.hudEl.classList.add('hidden');
    }
  }
}
