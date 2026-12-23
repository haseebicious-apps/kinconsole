import { LiveStreamSession } from './webrtc.js';

const state = {
  authenticated: false,
  householdId: '',
  clientId: 'web-client',
  devices: new Map(),
  events: [],
  sessions: new Map(), // deviceId -> LiveStreamSession
  ws: null,
  reconnectTimer: null,
};

const els = {
  loginOverlay: document.getElementById('login-overlay'),
  loginForm: document.getElementById('login-form'),
  passInput: document.getElementById('passphrase-input'),
  loginError: document.getElementById('login-error'),
  wsStatus: document.getElementById('ws-status'),
  householdBadge: document.getElementById('household-badge'),
  tamperBanner: document.getElementById('tamper-banner'),
  deviceGrid: document.getElementById('device-grid'),
  alertTarget: document.getElementById('alert-target'),
  alertTier: document.getElementById('alert-tier'),
  alertDuration: document.getElementById('alert-duration'),
  alertTitle: document.getElementById('alert-title'),
  alertBody: document.getElementById('alert-body'),
  alertTts: document.getElementById('alert-tts'),
  alertAck: document.getElementById('alert-ack'),
  alertStatus: document.getElementById('alert-status'),
  eventList: document.getElementById('event-list'),
  globalHeight: document.getElementById('global-height'),
  globalFps: document.getElementById('global-fps'),
  globalCodec: document.getElementById('global-codec'),
  snapshotModal: document.getElementById('snapshot-modal'),
  snapshotTitle: document.getElementById('snapshot-title'),
  snapshotImg: document.getElementById('snapshot-img'),
  snapshotMeta: document.getElementById('snapshot-meta'),
  snapshotDownload: document.getElementById('snapshot-download'),
  enrollModal: document.getElementById('enroll-modal'),
  enrollOutput: document.getElementById('enroll-output'),
};

async function apiFetch(url, options = {}) {
  const res = await fetch(url, {
    credentials: 'same-origin',
    headers: { 'Content-Type': 'application/json', ...(options.headers || {}) },
    ...options,
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.message || data.error || `HTTP ${res.status}`);
  return data;
}

async function init() {
  bindUI();
  const me = await apiFetch('/api/v1/auth/me').catch(() => ({ authenticated: false }));
  if (!me.authenticated) {
    els.loginOverlay.classList.remove('hidden');
    return;
  }
  onAuthenticated(me.household_id);
}

function bindUI() {
  els.loginForm.addEventListener('submit', async (e) => {
    e.preventDefault();
    els.loginError.classList.add('hidden');
    try {
      const res = await apiFetch('/api/v1/auth/login', {
        method: 'POST',
        body: JSON.stringify({ passphrase: els.passInput.value }),
      });
      els.passInput.value = '';
      els.loginOverlay.classList.add('hidden');
      onAuthenticated(res.household_id);
    } catch (err) {
      els.loginError.textContent = err.message;
      els.loginError.classList.remove('hidden');
    }
  });

  document.getElementById('btn-logout').addEventListener('click', async () => {
    stopAllStreams();
    if (state.ws) state.ws.close();
    await apiFetch('/api/v1/auth/logout', { method: 'POST' }).catch(() => {});
    location.reload();
  });

  document.getElementById('btn-refresh').addEventListener('click', () => {
    loadDevices();
    loadEvents();
  });

  document.getElementById('btn-enroll').addEventListener('click', async () => {
    try {
      const res = await apiFetch('/api/v1/enrollments', { method: 'POST' });
      els.enrollOutput.textContent = JSON.stringify(res, null, 2);
      els.enrollModal.classList.remove('hidden');
    } catch (err) {
      alert(err.message);
    }
  });

  document.getElementById('btn-close-enroll').addEventListener('click', () => els.enrollModal.classList.add('hidden'));
  document.getElementById('btn-close-snapshot').addEventListener('click', () => els.snapshotModal.classList.add('hidden'));
  document.getElementById('btn-events').addEventListener('click', () => loadEvents());

  document.querySelectorAll('.chip').forEach((chip) => {
    chip.addEventListener('click', () => {
      els.alertTitle.value = chip.dataset.title || '';
      els.alertBody.value = chip.dataset.body || '';
      els.alertDuration.value = chip.dataset.sec || '60';
      els.alertTier.value = chip.dataset.tier || 'soft_banner';
    });
  });

  document.getElementById('btn-send-alert').addEventListener('click', sendAlertFromComposer);
  window.addEventListener('beforeunload', stopAllStreams);
}

function onAuthenticated(householdId) {
  state.authenticated = true;
  state.householdId = householdId || '';
  els.householdBadge.textContent = `Household: ${state.householdId}`;
  loadDevices();
  loadEvents();
  connectWebSocket();
}

function connectWebSocket() {
  if (state.ws) state.ws.close();
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const ws = new WebSocket(`${proto}//${location.host}/ws`);
  state.ws = ws;

  ws.onopen = () => {
    els.wsStatus.textContent = 'Connected';
    els.wsStatus.className = 'pill pill-green';
  };

  ws.onclose = () => {
    els.wsStatus.textContent = 'Reconnecting…';
    els.wsStatus.className = 'pill pill-amber';
    clearTimeout(state.reconnectTimer);
    state.reconnectTimer = setTimeout(connectWebSocket, 3000);
  };

  ws.onmessage = (ev) => {
    let msg;
    try { msg = JSON.parse(ev.data); } catch { return; }

    if (msg.type === 'auth_ok') {
      state.clientId = msg.device_id || state.clientId;
      return;
    }

    handleEnvelope(msg);
  };
}

function sendEnvelope(to, type, payload) {
  if (!state.ws || state.ws.readyState !== WebSocket.OPEN) return;
  const env = {
    v: 1,
    id: crypto.randomUUID ? crypto.randomUUID() : `env-${Date.now()}-${Math.random().toString(16).slice(2)}`,
    ts: Date.now(),
    from: state.clientId,
    to,
    type,
    payload,
  };
  state.ws.send(JSON.stringify(env));
}

function handleEnvelope(env) {
  if (env.type === 'telemetry') {
    const dev = state.devices.get(env.from);
    if (dev) {
      dev.online = true;
      dev.last_telemetry = env.payload;
      dev.last_seen_at = env.ts;
      renderDeviceGrid();
    } else {
      loadDevices();
    }
  } else if (env.type === 'webrtc_signal') {
    const sess = state.sessions.get(env.from);
    if (sess) sess.handleSignal(env.payload);
  } else if (env.type === 'tamper_alert') {
    const devName = state.devices.get(env.from)?.device_name || env.from;
    showTamperBanner(`TAMPER ALERT on ${devName}: ${env.payload.reason} — ${env.payload.detail}`);
    loadEvents();
  } else if (env.type === 'alert_ack') {
    const devName = state.devices.get(env.from)?.device_name || env.from;
    els.alertStatus.textContent = `ACK received from ${devName} (${env.payload.dismissed_by})`;
    loadEvents();
  }
}

function showTamperBanner(text) {
  els.tamperBanner.innerHTML = '';
  const span = document.createElement('span');
  span.textContent = text;
  const btn = document.createElement('button');
  btn.className = 'btn btn-ghost';
  btn.textContent = 'Dismiss';
  btn.onclick = () => els.tamperBanner.classList.add('hidden');
  els.tamperBanner.append(span, btn);
  els.tamperBanner.classList.remove('hidden');
}

async function loadDevices() {
  try {
    const res = await apiFetch('/api/v1/devices');
    state.devices.clear();
    for (const d of res.devices || []) {
      state.devices.set(d.device_id, d);
    }
    renderDeviceGrid();
    renderTargetSelect();
  } catch (err) {
    console.error('loadDevices:', err);
  }
}

async function loadEvents() {
  try {
    const res = await apiFetch('/api/v1/events');
    state.events = res.events || [];
    renderEvents();
  } catch (err) {
    console.error('loadEvents:', err);
  }
}

function renderTargetSelect() {
  const prev = els.alertTarget.value;
  els.alertTarget.innerHTML = '';
  const allOpt = document.createElement('option');
  allOpt.value = 'broadcast';
  allOpt.textContent = 'All Child Tablets (Broadcast)';
  els.alertTarget.appendChild(allOpt);
  for (const d of state.devices.values()) {
    if (d.role !== 'agent') continue;
    const opt = document.createElement('option');
    opt.value = d.device_id;
    opt.textContent = `${d.device_name} (${d.online ? 'Online' : 'Offline'})`;
    els.alertTarget.appendChild(opt);
  }
  if (prev) els.alertTarget.value = prev;
}

function renderDeviceGrid() {
  const agents = [...state.devices.values()].filter((d) => d.role === 'agent');
  if (agents.length === 0) {
    els.deviceGrid.innerHTML = '<div class="empty-state">No child tablets enrolled yet. Scan the Pairing QR Code from KinConsole Agent.</div>';
    return;
  }

  // Keep active video elements mounted when telemetry updates
  const existingIds = new Set([...els.deviceGrid.querySelectorAll('.device-card')].map((el) => el.dataset.deviceId));
  const targetIds = new Set(agents.map((a) => a.device_id));
  if (existingIds.size !== targetIds.size || [...targetIds].some((id) => !existingIds.has(id))) {
    els.deviceGrid.innerHTML = '';
    for (const d of agents) {
      els.deviceGrid.appendChild(buildDeviceCard(d));
    }
  }
  for (const d of agents) {
    updateDeviceCard(d);
  }
}

function buildDeviceCard(d) {
  const card = document.createElement('div');
  card.className = 'card device-card';
  card.dataset.deviceId = d.device_id;
  card.innerHTML = `
    <div class="device-head">
      <div>
        <div class="device-title"></div>
        <div class="device-sub"></div>
      </div>
      <div class="badges"></div>
    </div>
    <div class="video-stage">
      <video autoplay playsinline muted></video>
      <div class="video-placeholder">On-demand stream idle — click Watch Live to start</div>
      <div class="hud-pill hidden"></div>
    </div>
    <div class="actions-row">
      <button class="btn btn-primary btn-watch">Watch Live</button>
      <button class="btn btn-snapshot">Snapshot</button>
      <button class="btn btn-pause">Pause Media</button>
      <button class="btn btn-danger btn-lock">Lock Screen</button>
    </div>
    <div class="volume-row">
      <span>Media Vol</span>
      <input type="range" min="0" max="100" value="40" class="vol-slider" />
      <button class="btn btn-set-vol">Set</button>
    </div>
  `;

  card.querySelector('.btn-watch').addEventListener('click', () => toggleStream(d.device_id, card));
  card.querySelector('.btn-snapshot').addEventListener('click', () => captureSnapshot(d.device_id));
  card.querySelector('.btn-pause').addEventListener('click', () => sendCommand(d.device_id, 'pause_media', {}));
  card.querySelector('.btn-lock').addEventListener('click', () => {
    if (confirm(`Lock ${d.device_name} now?`)) sendCommand(d.device_id, 'lock_screen', {});
  });
  card.querySelector('.btn-set-vol').addEventListener('click', () => {
    const pct = card.querySelector('.vol-slider').value;
    sendCommand(d.device_id, 'set_volume', { percent: String(pct) });
  });
  return card;
}

function updateDeviceCard(d) {
  const card = els.deviceGrid.querySelector(`.device-card[data-device-id="${d.device_id}"]`);
  if (!card) return;
  const t = d.last_telemetry;
  card.querySelector('.device-title').textContent = d.device_name;
  card.querySelector('.device-sub').textContent = t
    ? `App: ${t.foreground_pkg || '—'} · Battery: ${t.battery_pct}%${t.is_charging ? ' ⚡' : ''} · Screen: ${t.screen_on ? 'On' : 'Off'}`
    : `ID: ${d.device_id}`;

  const badges = card.querySelector('.badges');
  badges.innerHTML = '';
  badges.appendChild(pill(d.online ? 'Online' : 'Offline', d.online ? 'green' : 'muted'));
  if (t) {
    badges.appendChild(pill(t.network_mode === 'hotspot_direct' ? 'Hotspot Direct' : 'Cloud', 'blue'));
    const shiz = t.shizuku_state || 'stopped';
    badges.appendChild(pill(`Shizuku: ${shiz}`, shiz === 'running' ? 'green' : 'amber'));
    if (!t.device_admin_active) badges.appendChild(pill('Admin Off', 'red'));
  }

  const active = state.sessions.has(d.device_id);
  const watchBtn = card.querySelector('.btn-watch');
  watchBtn.textContent = active ? 'Stop Stream' : 'Watch Live';
  watchBtn.className = active ? 'btn btn-danger btn-watch' : 'btn btn-primary btn-watch';
  card.querySelector('.video-placeholder').classList.toggle('hidden', active);
}

async function toggleStream(deviceId, card) {
  if (state.sessions.has(deviceId)) {
    state.sessions.get(deviceId).stop(true);
    state.sessions.delete(deviceId);
    updateDeviceCard(state.devices.get(deviceId));
    return;
  }

  let iceServers = [];
  try {
    const turn = await apiFetch('/api/v1/turn-credentials');
    iceServers = turn.ice_servers || [];
  } catch (err) {
    console.warn('TURN credentials unavailable, falling back to host/STUN:', err);
  }

  const sess = new LiveStreamSession({
    deviceId,
    videoEl: card.querySelector('video'),
    hudEl: card.querySelector('.hud-pill'),
    sendSignal: (to, payload) => sendEnvelope(to, 'webrtc_signal', payload),
    iceServers,
    preferredCodec: els.globalCodec.value,
    maxHeight: Number(els.globalHeight.value),
    maxFps: Number(els.globalFps.value),
    maxBitrateKbps: 700,
    onError: (msg) => alert(`Live View (${deviceId}): ${msg}`),
  });
  state.sessions.set(deviceId, sess);
  updateDeviceCard(state.devices.get(deviceId));
  await sess.start();
}

function stopAllStreams() {
  for (const sess of state.sessions.values()) {
    sess.stop(true);
  }
  state.sessions.clear();
}

async function captureSnapshot(deviceId) {
  try {
    const resp = await apiFetch(`/api/v1/devices/${deviceId}/snapshot`, {
      method: 'POST',
      body: JSON.stringify({ max_width: 960, quality: 75 }),
    });
    if (resp.error) throw new Error(resp.error);
    const dataUrl = `data:${resp.mime || 'image/webp'};base64,${resp.base64_data}`;
    const devName = state.devices.get(deviceId)?.device_name || deviceId;
    els.snapshotTitle.textContent = `Snapshot — ${devName}`;
    els.snapshotImg.src = dataUrl;
    els.snapshotDownload.href = dataUrl;
    els.snapshotDownload.download = `${devName.replace(/\s+/g, '_')}_${Date.now()}.webp`;
    els.snapshotMeta.textContent = `${resp.width}×${resp.height} · ${new Date(resp.captured_ts).toLocaleTimeString()}`;
    els.snapshotModal.classList.remove('hidden');
  } catch (err) {
    alert(`Snapshot failed: ${err.message}`);
  }
}

async function sendCommand(deviceId, action, args) {
  try {
    await apiFetch(`/api/v1/devices/${deviceId}/command`, {
      method: 'POST',
      body: JSON.stringify({ action, args }),
    });
    els.alertStatus.textContent = `Sent command "${action}"`;
  } catch (err) {
    alert(`Command failed: ${err.message}`);
  }
}

async function sendAlertFromComposer() {
  const target = els.alertTarget.value;
  if (!target) return;
  const payload = {
    alert_id: crypto.randomUUID ? crypto.randomUUID() : `al-${Date.now()}`,
    tier: els.alertTier.value,
    title: els.alertTitle.value.trim() || 'Family Check-In',
    body: els.alertBody.value.trim() || 'Please check in with Mom or Dad.',
    duration_sec: Number(els.alertDuration.value) || 60,
    tts_text: els.alertTts.checked ? `${els.alertTitle.value}. ${els.alertBody.value}`.trim() : '',
    require_ack: els.alertAck.checked,
    sound_profile: els.alertTier.value === 'hard_modal' ? 'urgent' : 'chime',
  };
  try {
    await apiFetch(`/api/v1/devices/${target}/alert`, {
      method: 'POST',
      body: JSON.stringify(payload),
    });
    els.alertStatus.textContent = `Alert dispatched (${payload.tier}) — awaiting ACK…`;
  } catch (err) {
    els.alertStatus.textContent = `Failed: ${err.message}`;
  }
}

function renderEvents() {
  els.eventList.innerHTML = '';
  for (const ev of state.events.slice(0, 60)) {
    const li = document.createElement('li');
    li.className = `event-item ${ev.type === 'tamper_alert' ? 'tamper' : ''}`;
    const time = new Date(ev.ts).toLocaleTimeString();
    li.innerHTML = `<div class="event-meta">${time} · ${ev.type} · ${ev.device_id}</div><div></div>`;
    li.lastChild.textContent = ev.summary;
    els.eventList.appendChild(li);
  }
}

function pill(text, tone) {
  const s = document.createElement('span');
  s.className = `pill pill-${tone}`;
  s.textContent = text;
  return s;
}

init();
