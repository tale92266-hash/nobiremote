'use strict';
/**
 * NobiRemote relay server — zero npm dependencies, Node.js built-ins only.
 *
 * The server is a dumb, blind relay: it only ever sees AES-GCM ciphertext
 * produced by the app. It never receives the pairing code or any plaintext.
 *
 * Identity model (all derived client-side from the pairing code):
 *   deviceId    = SHA-256("device:" + code)
 *   hostToken   = SHA-256("nobiremote-host-token:" + code)
 *   adminToken  = SHA-256("nobiremote-admin-token:" + code)
 * The Host registers SHA-256 hashes of both tokens (proving possession of the
 * host token). The server stores only hashes and compares in constant time.
 *
 * Channels and role permissions:
 *   admin -> send: cmd            poll: status, ack, notify
 *   host  -> send: status, ack, notify   poll: cmd
 *
 * Private single-pair lock: by default only ONE device (Sam's second phone,
 * controlled by his main phone) may be registered at a time
 * (MAX_DEVICES=1). The Host frees the slot via POST /v1/unregister, which
 * requires the host token, before a new pairing code registers.
 *
 * State is in-memory only (Render free filesystem is ephemeral anyway).
 */
const http = require('node:http');
const crypto = require('node:crypto');

const CHANNELS = new Set(['cmd', 'status', 'ack', 'notify']);
const SEND_PERMISSIONS = {
  admin: new Set(['cmd']),
  host: new Set(['status', 'ack', 'notify']),
};
const POLL_PERMISSIONS = {
  admin: new Set(['status', 'ack', 'notify']),
  host: new Set(['cmd']),
};
// Per-channel queue caps and message TTLs (ms).
const QUEUE_CAPS = { cmd: 50, status: 5, ack: 50, notify: 100 };
const MESSAGE_TTL_MS = {
  cmd: 5 * 60 * 1000,          // commands expire fast (app also checks timestamps)
  status: 24 * 60 * 60 * 1000, // retained latest status
  ack: 10 * 60 * 1000,
  notify: 24 * 60 * 60 * 1000,
};

const CONFIG = {
  port: Number(process.env.PORT || 10000),
  maxBodyBytes: 16 * 1024,
  maxPayloadChars: 12000,
  // Private single-pair lock: only Sam's two phones. Env-overridable.
  maxDevices: Number(process.env.MAX_DEVICES || 1),
  maxWaitSeconds: 25,
  trustProxy: process.env.TRUST_PROXY === '1',
  // Fixed-window rate limits (per minute). Env-overridable for tests.
  rateRegisterPerIp: Number(process.env.RATE_REGISTER_PER_IP || 20),
  rateSendPerDevice: Number(process.env.RATE_SEND_PER_DEVICE || 240),
  ratePollPerDevice: Number(process.env.RATE_POLL_PER_DEVICE || 240),
  ratePerIp: Number(process.env.RATE_PER_IP || 600),
  deviceIdleExpiryMs: 30 * 24 * 60 * 60 * 1000,
};

const HEX64 = /^[a-f0-9]{64}$/;
const BASE64ISH = /^[A-Za-z0-9+/=]+$/;

// Server epoch: changes on every restart so clients can reset their cursors
// when sequence numbers restart from 1.
const EPOCH = crypto.randomBytes(16).toString('hex');

// deviceId -> { hostTokenHash, adminTokenHash, createdAt, lastSeenAt,
//               channels: Map<channel, {seq, queue:[{seq,payload,ts}]}>,
//               waiters: Set<waiter> }
const devices = new Map();
// rate key -> { windowStart, count }
const rateBuckets = new Map();

function sha256Hex(input) {
  return crypto.createHash('sha256').update(input, 'utf8').digest('hex');
}

function constantTimeEqualHex(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  const ba = Buffer.from(a, 'utf8');
  const bb = Buffer.from(b, 'utf8');
  if (ba.length !== bb.length) {
    // Still do a comparison to avoid an obvious length timing signal.
    crypto.timingSafeEqual(ba, ba);
    return false;
  }
  return crypto.timingSafeEqual(ba, bb);
}

function securityHeaders() {
  return {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'X-Content-Type-Options': 'nosniff',
    'X-Frame-Options': 'DENY',
    'Referrer-Policy': 'no-referrer',
    'Content-Security-Policy': "default-src 'none'; frame-ancestors 'none'",
    'Cross-Origin-Resource-Policy': 'same-origin',
    'Strict-Transport-Security': 'max-age=31536000; includeSubDomains',
    // Deliberately no CORS headers: browsers are not a supported client.
  };
}

function sendJson(res, status, obj) {
  if (res.writableEnded) return;
  const body = JSON.stringify(obj);
  res.writeHead(status, securityHeaders());
  res.end(body);
}

function fail(res, status) {
  // Generic errors: never reveal which check failed.
  sendJson(res, status, { ok: false, error: 'request_failed' });
}

function clientIp(req) {
  const socketIp = (req.socket && req.socket.remoteAddress) || 'unknown';
  if (CONFIG.trustProxy) {
    const xff = req.headers['x-forwarded-for'];
    if (typeof xff === 'string' && xff.length > 0 && xff.length < 200) {
      // On Render every request arrives through Render's proxy, which sets
      // X-Forwarded-For; the first hop is the original client. Combined with
      // the socket address so a spoofed header alone cannot fully rotate the
      // rate-limit identity, and per-device limits bound abuse regardless.
      const first = xff.split(',')[0].trim();
      if (first) return socketIp + '|' + first;
    }
  }
  return socketIp;
}

function rateLimited(key, limitPerMinute) {
  const now = Date.now();
  // Bound memory: an attacker rotating rate-limit keys cannot grow this map
  // without limit; oldest buckets are evicted first.
  if (!rateBuckets.has(key) && rateBuckets.size >= 20000) {
    for (const oldest of rateBuckets.keys()) {
      rateBuckets.delete(oldest);
      if (rateBuckets.size < 19000) break;
    }
  }
  let bucket = rateBuckets.get(key);
  if (!bucket || now - bucket.windowStart >= 60000) {
    bucket = { windowStart: now, count: 0 };
    rateBuckets.set(key, bucket);
  }
  bucket.count += 1;
  return bucket.count > limitPerMinute;
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    let tooBig = false;
    req.on('data', (chunk) => {
      total += chunk.length;
      if (total > CONFIG.maxBodyBytes) {
        tooBig = true;
        chunks.length = 0;
        return; // keep draining but discard; respond 413 at end
      }
      if (!tooBig) chunks.push(chunk);
    });
    req.on('end', () => {
      if (tooBig) reject(Object.assign(new Error('too_big'), { status: 413 }));
      else resolve(Buffer.concat(chunks).toString('utf8'));
    });
    req.on('error', () => reject(Object.assign(new Error('read_error'), { status: 400 })));
  });
}

/** Strict schema: exact key allowlist, no extras, correct primitive types. */
function validateObject(value, spec) {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) return false;
  const keys = Object.keys(value);
  const allowed = Object.keys(spec);
  if (keys.length !== allowed.length) return false;
  for (const key of keys) {
    if (!Object.prototype.hasOwnProperty.call(spec, key)) return false;
    const type = spec[key];
    const v = value[key];
    if (type === 'string' && typeof v !== 'string') return false;
    if (type === 'number' && (typeof v !== 'number' || !Number.isFinite(v))) return false;
  }
  return true;
}

async function parseJsonBody(req, res) {
  const contentType = String(req.headers['content-type'] || '').toLowerCase();
  if (!contentType.startsWith('application/json')) {
    fail(res, 400);
    return null;
  }
  let raw;
  try {
    raw = await readBody(req);
  } catch (e) {
    fail(res, e.status || 400);
    return null;
  }
  try {
    return JSON.parse(raw);
  } catch (e) {
    fail(res, 400);
    return null;
  }
}

function bearerToken(req) {
  const header = req.headers['authorization'];
  if (typeof header !== 'string' || header.length > 200) return null;
  const match = /^Bearer ([A-Za-z0-9+/=_-]+)$/.exec(header);
  return match ? match[1] : null;
}

/** Returns 'host' | 'admin' | null for a token against a device record. */
function roleForToken(device, token) {
  if (!device || !token) return null;
  const presentedHash = sha256Hex(token);
  const isHost = constantTimeEqualHex(presentedHash, device.hostTokenHash);
  const isAdmin = constantTimeEqualHex(presentedHash, device.adminTokenHash);
  if (isHost) return 'host';
  if (isAdmin) return 'admin';
  return null;
}

function newDevice(hostTokenHash, adminTokenHash) {
  const channels = new Map();
  for (const channel of CHANNELS) channels.set(channel, { seq: 0, queue: [] });
  return {
    hostTokenHash,
    adminTokenHash,
    createdAt: Date.now(),
    lastSeenAt: Date.now(),
    channels,
    waiters: new Set(),
  };
}

function pruneQueue(channel, state) {
  const now = Date.now();
  const ttl = MESSAGE_TTL_MS[channel];
  while (state.queue.length > 0 && now - state.queue[0].ts > ttl) state.queue.shift();
  const cap = QUEUE_CAPS[channel];
  while (state.queue.length > cap) state.queue.shift();
}

function collectMessages(device, channelNames, sinceMap) {
  const messages = [];
  const cursors = {};
  for (const channel of channelNames) {
    const state = device.channels.get(channel);
    pruneQueue(channel, state);
    const since = sinceMap.get(channel) || 0;
    for (const msg of state.queue) {
      if (msg.seq > since) {
        messages.push({ channel, seq: msg.seq, payload: msg.payload, ts: msg.ts });
      }
    }
    cursors[channel] = state.seq;
  }
  messages.sort((a, b) => a.ts - b.ts || a.seq - b.seq);
  return { messages, cursors };
}

function wakeWaiters(device, channel) {
  for (const waiter of Array.from(device.waiters)) {
    if (!waiter.channels.includes(channel)) continue;
    const { messages, cursors } = collectMessages(device, waiter.channels, waiter.sinceMap);
    if (messages.length === 0) continue;
    device.waiters.delete(waiter);
    clearTimeout(waiter.timer);
    sendJson(waiter.res, 200, { ok: true, epoch: EPOCH, messages, cursors });
  }
}

// ---- Route handlers ----

async function handleRegister(req, res) {
  if (rateLimited('register:' + clientIp(req), CONFIG.rateRegisterPerIp)) {
    return fail(res, 429);
  }
  const body = await parseJsonBody(req, res);
  if (body === null) return;
  if (!validateObject(body, {
    deviceId: 'string', hostTokenHash: 'string', adminTokenHash: 'string',
  })) return fail(res, 400);
  const { deviceId, hostTokenHash, adminTokenHash } = body;
  if (!HEX64.test(deviceId) || !HEX64.test(hostTokenHash) || !HEX64.test(adminTokenHash)) {
    return fail(res, 400);
  }
  if (hostTokenHash === adminTokenHash) return fail(res, 400);

  // Registration always requires proving possession of the host token, and
  // the presented token must hash to the hostTokenHash being registered.
  // This stops deviceId squatting and unauthorised overwrite.
  const token = bearerToken(req);
  if (!token || !constantTimeEqualHex(sha256Hex(token), hostTokenHash)) {
    return fail(res, 401);
  }

  const existing = devices.get(deviceId);
  if (existing) {
    // Overwrite only with the currently registered host token.
    if (roleForToken(existing, token) !== 'host') return fail(res, 403);
    existing.hostTokenHash = hostTokenHash;
    existing.adminTokenHash = adminTokenHash;
    existing.lastSeenAt = Date.now();
    return sendJson(res, 200, { ok: true, epoch: EPOCH, updated: true });
  }
  if (devices.size >= CONFIG.maxDevices) return fail(res, 503);
  devices.set(deviceId, newDevice(hostTokenHash, adminTokenHash));
  return sendJson(res, 200, { ok: true, epoch: EPOCH, updated: false });
}

async function handleUnregister(req, res) {
  if (rateLimited('unregister:' + clientIp(req), CONFIG.rateRegisterPerIp)) {
    return fail(res, 429);
  }
  const body = await parseJsonBody(req, res);
  if (body === null) return;
  if (!validateObject(body, { deviceId: 'string' })) return fail(res, 400);
  const { deviceId } = body;
  if (!HEX64.test(deviceId)) return fail(res, 400);

  // Only the Host (second phone) may remove its own registration. Unknown
  // device, wrong token and admin token are indistinguishable: generic 401.
  const device = devices.get(deviceId);
  if (roleForToken(device, bearerToken(req)) !== 'host') return fail(res, 401);

  devices.delete(deviceId);
  // End any long-polls still waiting on this device; the pairing is gone.
  for (const waiter of Array.from(device.waiters)) {
    device.waiters.delete(waiter);
    clearTimeout(waiter.timer);
    fail(waiter.res, 401);
  }
  return sendJson(res, 200, { ok: true });
}

async function handleSend(req, res) {
  if (rateLimited('ip:' + clientIp(req), CONFIG.ratePerIp)) return fail(res, 429);
  const body = await parseJsonBody(req, res);
  if (body === null) return;
  if (!validateObject(body, { deviceId: 'string', channel: 'string', payload: 'string' })) {
    return fail(res, 400);
  }
  const { deviceId, channel, payload } = body;
  if (!HEX64.test(deviceId) || !CHANNELS.has(channel)) return fail(res, 400);
  if (payload.length === 0 || payload.length > CONFIG.maxPayloadChars
      || !BASE64ISH.test(payload)) return fail(res, 400);
  if (rateLimited('send:' + deviceId, CONFIG.rateSendPerDevice)) return fail(res, 429);

  const device = devices.get(deviceId);
  const role = roleForToken(device, bearerToken(req));
  if (!role) return fail(res, 401);
  if (!SEND_PERMISSIONS[role].has(channel)) return fail(res, 403);

  device.lastSeenAt = Date.now();
  const state = device.channels.get(channel);
  state.seq += 1;
  const msg = { seq: state.seq, payload, ts: Date.now() };
  state.queue.push(msg);
  pruneQueue(channel, state);
  wakeWaiters(device, channel);
  return sendJson(res, 200, { ok: true, seq: msg.seq });
}

function handlePoll(req, res, url) {
  if (rateLimited('ip:' + clientIp(req), CONFIG.ratePerIp)) return fail(res, 429);

  const deviceId = url.searchParams.get('deviceId') || '';
  const channelsParam = url.searchParams.get('channels') || '';
  const sinceParam = url.searchParams.get('since') || '';
  const waitParam = url.searchParams.get('wait') || '0';
  // No unexpected query parameters.
  for (const key of url.searchParams.keys()) {
    if (!['deviceId', 'channels', 'since', 'wait'].includes(key)) return fail(res, 400);
  }
  if (!HEX64.test(deviceId)) return fail(res, 400);
  const channelNames = channelsParam.split(',').filter(Boolean);
  if (channelNames.length === 0 || channelNames.length > CHANNELS.size) return fail(res, 400);
  for (const channel of channelNames) {
    if (!CHANNELS.has(channel)) return fail(res, 400);
  }
  if (new Set(channelNames).size !== channelNames.length) return fail(res, 400);

  const sinceMap = new Map();
  if (sinceParam) {
    for (const pair of sinceParam.split(',')) {
      const idx = pair.lastIndexOf(':');
      if (idx <= 0) return fail(res, 400);
      const channel = pair.slice(0, idx);
      const seqText = pair.slice(idx + 1);
      if (!CHANNELS.has(channel) || !/^\d{1,12}$/.test(seqText)) return fail(res, 400);
      sinceMap.set(channel, Number(seqText));
    }
  }
  if (!/^\d{1,3}$/.test(waitParam)) return fail(res, 400);
  const waitSeconds = Math.min(Number(waitParam), CONFIG.maxWaitSeconds);

  if (rateLimited('poll:' + deviceId, CONFIG.ratePollPerDevice)) return fail(res, 429);

  const device = devices.get(deviceId);
  const role = roleForToken(device, bearerToken(req));
  if (!role) return fail(res, 401);
  for (const channel of channelNames) {
    if (!POLL_PERMISSIONS[role].has(channel)) return fail(res, 403);
  }

  device.lastSeenAt = Date.now();
  const { messages, cursors } = collectMessages(device, channelNames, sinceMap);
  if (messages.length > 0 || waitSeconds === 0) {
    return sendJson(res, 200, { ok: true, epoch: EPOCH, messages, cursors });
  }

  // Bound concurrent long-polls per device.
  if (device.waiters.size >= 10) return fail(res, 429);

  // Long-poll: hold until a message arrives or the wait expires.
  const waiter = { channels: channelNames, sinceMap, res, timer: null };
  waiter.timer = setTimeout(() => {
    device.waiters.delete(waiter);
    const result = collectMessages(device, channelNames, sinceMap);
    sendJson(res, 200, { ok: true, epoch: EPOCH, messages: result.messages, cursors: result.cursors });
  }, waitSeconds * 1000);
  if (waiter.timer.unref) waiter.timer.unref();
  device.waiters.add(waiter);
  req.on('close', () => {
    device.waiters.delete(waiter);
    clearTimeout(waiter.timer);
  });
  return undefined;
}

const ROUTES = new Map([
  ['GET /healthz', (req, res) => sendJson(res, 200, { ok: true })],
  ['POST /v1/register', handleRegister],
  ['POST /v1/unregister', handleUnregister],
  ['POST /v1/send', handleSend],
  ['GET /v1/poll', handlePoll],
]);
const KNOWN_PATHS = new Set([
  '/healthz', '/v1/register', '/v1/unregister', '/v1/send', '/v1/poll',
]);

function createServer() {
  const server = http.createServer((req, res) => {
    // Never log payloads, tokens, device ids or headers.
    try {
      // Reject traversal-looking raw paths before URL normalisation.
      const rawPath = String(req.url || '').split('?')[0];
      if (rawPath.includes('..') || rawPath.includes('\\')) return fail(res, 404);
      const url = new URL(req.url, 'http://localhost');
      const path = url.pathname;
      if (!KNOWN_PATHS.has(path)) return fail(res, 404);
      const handler = ROUTES.get(req.method + ' ' + path);
      if (!handler) {
        res.setHeader('Allow', path === '/v1/poll' || path === '/healthz' ? 'GET' : 'POST');
        return fail(res, 405);
      }
      const result = handler(req, res, url);
      if (result && typeof result.catch === 'function') {
        result.catch(() => fail(res, 500));
      }
      return undefined;
    } catch (e) {
      return fail(res, 400);
    }
  });
  // Slowloris / abuse hardening.
  server.headersTimeout = 10000;
  server.requestTimeout = 40000; // must exceed max long-poll wait (25s)
  server.keepAliveTimeout = 5000;
  server.maxHeadersCount = 50;
  server.timeout = 45000;
  return server;
}

// Periodic cleanup: expired messages, idle devices, stale rate buckets.
const cleanupTimer = setInterval(() => {
  const now = Date.now();
  for (const [deviceId, device] of devices) {
    if (now - device.lastSeenAt > CONFIG.deviceIdleExpiryMs && device.waiters.size === 0) {
      devices.delete(deviceId);
      continue;
    }
    for (const [channel, state] of device.channels) pruneQueue(channel, state);
  }
  for (const [key, bucket] of rateBuckets) {
    if (now - bucket.windowStart > 120000) rateBuckets.delete(key);
  }
}, 60000);
if (cleanupTimer.unref) cleanupTimer.unref();

if (require.main === module) {
  const server = createServer();
  server.listen(CONFIG.port, () => {
    // Startup line only; no request data is ever logged.
    console.log('NobiRemote relay listening on port ' + CONFIG.port);
  });
}

module.exports = { createServer, CONFIG, _devices: devices, _rateBuckets: rateBuckets, EPOCH };
