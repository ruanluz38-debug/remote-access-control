// Remote Access Control — servidor de sinalização (WebRTC) + pareamento + histórico
// A mídia (vídeo/áudio) vai direto do celular ao painel via WebRTC (DTLS-SRTP criptografado).
// Este servidor só troca mensagens de controle, e só depois do aceite do dono do celular.
'use strict';
const express = require('express');
const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { WebSocketServer } = require('ws');

const PORT = Number(process.env.PORT || 8080);
const ADMIN_PASSWORD = process.env.ADMIN_PASSWORD;
const DATA_FILE = process.env.DATA_FILE || path.join(__dirname, 'data.json');
const PANEL_ORIGIN = process.env.PANEL_ORIGIN || '*';
const REQUEST_TIMEOUT_MS = 60_000;
const SESSION_TTL_MS = 12 * 3600_000;

if (!ADMIN_PASSWORD || ADMIN_PASSWORD.length < 8) {
  console.error('Defina a variável ADMIN_PASSWORD (mínimo 8 caracteres).');
  process.exit(1);
}

// Servidores ICE: STUN público + TURN opcional (necessário em algumas redes 4G/5G)
const ICE_SERVERS = [{ urls: ['stun:stun.l.google.com:19302', 'stun:stun.cloudflare.com:3478'] }];
if (process.env.TURN_URL) {
  ICE_SERVERS.push({ urls: process.env.TURN_URL.split(','), username: process.env.TURN_USER, credential: process.env.TURN_PASS });
}

// ---------- Persistência ----------
let db = { devices: {}, history: [] };
try { db = JSON.parse(fs.readFileSync(DATA_FILE, 'utf8')); } catch { /* primeiro uso */ }
let saveTimer = null;
function save() {
  clearTimeout(saveTimer);
  saveTimer = setTimeout(() => fs.writeFile(DATA_FILE, JSON.stringify(db, null, 2), () => {}), 300);
}

const sha256 = (s) => crypto.createHash('sha256').update(String(s)).digest('hex');
const safeEq = (a, b) => crypto.timingSafeEqual(Buffer.from(sha256(a)), Buffer.from(sha256(b)));
function newPairCode() {
  const abc = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
  let code;
  do { code = Array.from(crypto.randomBytes(6), (b) => abc[b % abc.length]).join(''); }
  while (Object.values(db.devices).some((d) => d.pairCode === code));
  return code;
}
const streamOf = (kind) => (kind === 'mic' ? 'mic' : 'camera');

// ---------- Estado em memória ----------
const deviceSockets = new Map(); // deviceId -> ws
const panels = new Set();
const pending = new Map();       // requestId -> { deviceId, kind, panel, timer }
const live = new Map();          // deviceId -> { camera, mic }
const owners = new Map();        // `${deviceId}:${stream}` -> ws do painel que recebe a transmissão
const sessions = new Map();
const loginFails = new Map();

function send(ws, obj) { if (ws && ws.readyState === 1) ws.send(JSON.stringify(obj)); }
function toPanels(obj) { const s = JSON.stringify(obj); for (const p of panels) if (p.readyState === 1) p.send(s); }

function deviceList() {
  return Object.values(db.devices).filter((d) => d.paired).map((d) => ({
    id: d.id, name: d.name, online: deviceSockets.has(d.id), lastSeen: d.lastSeen,
    state: live.get(d.id) || { camera: null, mic: false },
    pending: [...pending.values()].filter((p) => p.deviceId === d.id).map((p) => p.kind),
  }));
}
const pushDevices = () => toPanels({ type: 'devices', devices: deviceList() });

function log(ev) {
  const dev = db.devices[ev.deviceId];
  const entry = { ts: Date.now(), deviceName: dev ? dev.name : '?', ...ev };
  db.history.unshift(entry);
  db.history.length = Math.min(db.history.length, 1000);
  save();
  toPanels({ type: 'history_entry', entry });
}

// ---------- HTTP ----------
const app = express();
app.set('trust proxy', 1);
app.use(express.json({ limit: '10kb' }));
app.use((req, res, next) => {
  res.set('Access-Control-Allow-Origin', PANEL_ORIGIN);
  res.set('Access-Control-Allow-Headers', 'Content-Type');
  res.set('Access-Control-Allow-Methods', 'GET,POST,OPTIONS');
  res.set('X-Content-Type-Options', 'nosniff');
  if (req.method === 'OPTIONS') return res.sendStatus(204);
  next();
});
app.get('/', (req, res) => res.type('text').send('Remote Access Control — servidor de sinalização ativo.'));
app.get('/health', (req, res) => res.json({ ok: true }));

app.post('/api/login', (req, res) => {
  const ip = req.ip;
  const f = loginFails.get(ip);
  if (f && f.until > Date.now()) return res.status(429).json({ error: 'Muitas tentativas. Aguarde 5 minutos.' });
  if (!safeEq(req.body?.password || '', ADMIN_PASSWORD)) {
    const n = (f?.n || 0) + 1;
    loginFails.set(ip, { n, until: n >= 5 ? Date.now() + 5 * 60_000 : 0 });
    return res.status(401).json({ error: 'Senha incorreta.' });
  }
  loginFails.delete(ip);
  const token = crypto.randomBytes(32).toString('hex');
  sessions.set(token, Date.now() + SESSION_TTL_MS);
  res.json({ session: token });
});

const server = http.createServer(app);

// ---------- WebSockets ----------
const wssDevice = new WebSocketServer({ noServer: true, maxPayload: 256 * 1024 });
const wssPanel = new WebSocketServer({ noServer: true, maxPayload: 256 * 1024 });

server.on('upgrade', (req, socket, head) => {
  const url = new URL(req.url, 'http://x');
  if (url.pathname === '/ws/device') {
    wssDevice.handleUpgrade(req, socket, head, (ws) => onDevice(ws));
  } else if (url.pathname === '/ws/panel') {
    const exp = sessions.get(url.searchParams.get('s'));
    if (!exp || exp < Date.now()) { socket.write('HTTP/1.1 401 Unauthorized\r\n\r\n'); return socket.destroy(); }
    wssPanel.handleUpgrade(req, socket, head, (ws) => onPanel(ws));
  } else socket.destroy();
});

// Mantém conexões vivas atrás de proxies (Render etc.)
setInterval(() => {
  for (const ws of [...wssDevice.clients, ...wssPanel.clients]) {
    if (ws.isAlive === false) { ws.terminate(); continue; }
    ws.isAlive = false; ws.ping();
  }
}, 25_000);

function onDevice(ws) {
  let id = null;
  ws.isAlive = true; ws.on('pong', () => { ws.isAlive = true; });
  ws.on('message', (data, isBinary) => {
    if (isBinary) return;
    let msg; try { msg = JSON.parse(data); } catch { return; }

    if (msg.type === 'hello') {
      const name = String(msg.name || 'Celular').slice(0, 40);
      const known = msg.deviceId && db.devices[msg.deviceId];
      let issuedToken = null;
      if (known && known.tokenHash === sha256(msg.token || '')) {
        id = known.id; known.name = name;
      } else {
        id = crypto.randomUUID();
        issuedToken = crypto.randomBytes(32).toString('hex');
        db.devices[id] = { id, name, tokenHash: sha256(issuedToken), paired: false, pairCode: newPairCode(), createdAt: Date.now() };
      }
      const old = deviceSockets.get(id);
      if (old && old !== ws) old.close(4000, 'replaced');
      deviceSockets.set(id, ws);
      db.devices[id].lastSeen = Date.now();
      live.set(id, { camera: null, mic: false });
      save();
      send(ws, { type: 'welcome', deviceId: id, token: issuedToken, paired: db.devices[id].paired, pairCode: db.devices[id].pairCode, iceServers: ICE_SERVERS });
      pushDevices();
      return;
    }
    if (!id) return;

    if (msg.type === 'consent') {
      const p = pending.get(msg.requestId);
      if (!p || p.deviceId !== id) return;
      clearTimeout(p.timer); pending.delete(msg.requestId);
      if (msg.accepted) {
        if (p.panel.readyState === 1) owners.set(`${id}:${streamOf(p.kind)}`, p.panel);
        else send(ws, { type: 'stop', kind: streamOf(p.kind) });
      }
      log({ deviceId: id, event: msg.accepted ? 'aceito' : 'recusado', kind: p.kind });
      pushDevices();
    } else if (msg.type === 'signal') {
      // Encaminha oferta/candidatos WebRTC apenas ao painel autorizado para esta transmissão
      const owner = owners.get(`${id}:${msg.stream}`);
      send(owner, { type: 'signal', deviceId: id, stream: msg.stream, data: msg.data });
    } else if (msg.type === 'state') {
      const st = { camera: ['front', 'back'].includes(msg.camera) ? msg.camera : null, mic: !!msg.mic };
      live.set(id, st);
      if (!st.camera) owners.delete(`${id}:camera`);
      if (!st.mic) owners.delete(`${id}:mic`);
      pushDevices();
    } else if (msg.type === 'stopped') {
      log({ deviceId: id, event: 'interrompido', kind: msg.kind, by: msg.by === 'panel' ? 'painel' : 'celular' });
    }
  });
  ws.on('close', () => {
    if (!id || deviceSockets.get(id) !== ws) return;
    deviceSockets.delete(id); live.delete(id);
    owners.delete(`${id}:camera`); owners.delete(`${id}:mic`);
    if (db.devices[id]) { db.devices[id].lastSeen = Date.now(); save(); }
    for (const [rid, p] of pending) if (p.deviceId === id) { clearTimeout(p.timer); pending.delete(rid); }
    pushDevices();
  });
}

function onPanel(ws) {
  panels.add(ws);
  ws.isAlive = true; ws.on('pong', () => { ws.isAlive = true; });
  send(ws, { type: 'init', iceServers: ICE_SERVERS });
  send(ws, { type: 'devices', devices: deviceList() });
  send(ws, { type: 'history', history: db.history.slice(0, 300) });
  ws.on('close', () => {
    panels.delete(ws);
    // Painel saiu: encerra as transmissões que ele recebia
    for (const [key, owner] of owners) if (owner === ws) {
      const [devId, stream] = key.split(':');
      owners.delete(key);
      send(deviceSockets.get(devId), { type: 'stop', kind: stream });
    }
  });
  ws.on('message', (data, isBinary) => {
    if (isBinary) return;
    let msg; try { msg = JSON.parse(data); } catch { return; }
    const err = (m) => send(ws, { type: 'error', message: m });
    const dev = db.devices[msg.deviceId];

    switch (msg.type) {
      case 'pair': {
        const code = String(msg.code || '').trim().toUpperCase();
        const d = Object.values(db.devices).find((x) => !x.paired && x.pairCode === code);
        if (!d) return err('Código de pareamento inválido.');
        d.paired = true; d.pairCode = null; save();
        send(deviceSockets.get(d.id), { type: 'paired' });
        log({ deviceId: d.id, event: 'pareado' });
        pushDevices();
        break;
      }
      case 'request': {
        if (!['front', 'back', 'mic'].includes(msg.kind)) return;
        if (!dev?.paired) return err('Dispositivo não pareado.');
        const sock = deviceSockets.get(dev.id);
        if (!sock) return err('Dispositivo offline.');
        if ([...pending.values()].some((p) => p.deviceId === dev.id)) return err('Já existe uma solicitação aguardando resposta.');
        const requestId = crypto.randomUUID();
        const timer = setTimeout(() => {
          pending.delete(requestId);
          send(deviceSockets.get(dev.id), { type: 'cancel', requestId });
          log({ deviceId: dev.id, event: 'expirado', kind: msg.kind });
          pushDevices();
        }, REQUEST_TIMEOUT_MS);
        pending.set(requestId, { deviceId: dev.id, kind: msg.kind, panel: ws, timer });
        send(sock, { type: 'request', requestId, kind: msg.kind });
        log({ deviceId: dev.id, event: 'solicitado', kind: msg.kind });
        pushDevices();
        break;
      }
      case 'signal': {
        if (!dev || owners.get(`${dev.id}:${msg.stream}`) !== ws) return;
        send(deviceSockets.get(dev.id), { type: 'signal', stream: msg.stream, data: msg.data });
        break;
      }
      case 'stop': {
        if (!dev || !['camera', 'mic'].includes(msg.kind)) return;
        send(deviceSockets.get(dev.id), { type: 'stop', kind: msg.kind });
        break;
      }
      case 'revoke': {
        if (!dev) return;
        const sock = deviceSockets.get(dev.id);
        send(sock, { type: 'revoked' });
        log({ deviceId: dev.id, event: 'revogado' });
        delete db.devices[dev.id];
        live.delete(dev.id); deviceSockets.delete(dev.id);
        owners.delete(`${dev.id}:camera`); owners.delete(`${dev.id}:mic`);
        if (sock) setTimeout(() => sock.close(4003, 'revoked'), 200);
        save(); pushDevices();
        break;
      }
    }
  });
}

setInterval(() => { const now = Date.now(); for (const [t, e] of sessions) if (e < now) sessions.delete(t); }, 600_000);
server.listen(PORT, () => console.log(`Sinalização Remote Access Control na porta ${PORT}`));
