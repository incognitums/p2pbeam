'use strict';

/**
 * Encrypted LAN Direct Fast-Path (TLS 1.3 + SHA-256 Cert Pinning + 256-bit Token)
 * with transparent automatic fallback to P2P HyperDHT mux tunnels.
 */

const { execFileSync } = require('node:child_process');
const crypto = require('node:crypto');
const http = require('node:http');
const https = require('node:https');
const net = require('node:net');
const os = require('node:os');
const tls = require('node:tls');

const TOKEN_HEADER = 'x-p2pbeam-lan-token';
const IDEMPOTENT_METHODS = new Set(['GET', 'HEAD', 'OPTIONS', 'PROPFIND']);

function normalizeRemoteIp(raw) {
  let s = String(raw || '').trim();
  if (!s) return '';
  if (s.startsWith('[') && s.endsWith(']')) s = s.slice(1, -1);
  if (s.toLowerCase().startsWith('::ffff:')) s = s.slice(7);
  const zoneIdx = s.indexOf('%');
  if (zoneIdx >= 0) s = s.slice(0, zoneIdx);
  return s;
}

function parseIpv4Octets(ip) {
  const s = normalizeRemoteIp(ip);
  const m = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(s);
  if (!m) return null;
  const octets = [Number(m[1]), Number(m[2]), Number(m[3]), Number(m[4])];
  if (octets.some((o) => !Number.isInteger(o) || o < 0 || o > 255)) return null;
  return octets;
}

function isPrivateLanIp(ip, { allowLoopback = false } = {}) {
  const o = parseIpv4Octets(ip);
  if (!o) return false;
  const [a, b] = o;
  if (a === 127) return Boolean(allowLoopback);
  if (a === 10) return true;
  if (a === 172 && b >= 16 && b <= 31) return true;
  if (a === 192 && b === 168) return true;
  if (a === 100 && b >= 64 && b <= 127) return true;
  return false;
}

function isAllowedLanRemoteAddress(raw) {
  const s = normalizeRemoteIp(raw).toLowerCase();
  if (!s) return false;
  if (s === '::1') return true;
  if (s.startsWith('fe80:') || s.startsWith('fc') || s.startsWith('fd')) return true;
  return isPrivateLanIp(s, { allowLoopback: true });
}

const USB_DESC_RE = /\b(rndis|usb\s*ethernet|usb\s*ncm|ncm|tether)\b|remote ndis|android/i;
const WINDOWS_USB_CACHE_TTL_MS = 5000;
let windowsUsbCache = { ts: 0, aliases: new Set(), ips: new Set() };

function parseWindowsIpconfigUsbAdapters(rawText) {
  const aliases = new Set();
  const ips = new Set();
  const lines = String(rawText || '').split(/\r?\n/);

  let currentAlias = '';
  let currentIsUsb = false;
  let currentIps = [];

  const flush = () => {
    if (currentIsUsb) {
      if (currentAlias) aliases.add(currentAlias);
      for (const ip of currentIps) ips.add(ip);
    }
    currentAlias = '';
    currentIsUsb = false;
    currentIps = [];
  };

  for (const rawLine of lines) {
    const trimmed = rawLine.trim();
    if (!trimmed) continue;
    // Adapter header line starts at column 0 and ends with ':'
    if (!/^\s/.test(rawLine) && rawLine.trimEnd().endsWith(':')) {
      flush();
      const header = rawLine.trimEnd().slice(0, -1).trim();
      const m = /^.+?(?:adapter|อะแดปเตอร์)\s+(.+)$/i.exec(header);
      currentAlias = m ? m[1].trim() : header;
      if (USB_DESC_RE.test(currentAlias)) {
        currentIsUsb = true;
      }
      continue;
    }

    if (USB_DESC_RE.test(trimmed)) {
      if (/(?:description|คำอธิบาย)/i.test(trimmed)) {
        currentIsUsb = true;
      }
    }

    if (/ipv4/i.test(trimmed)) {
      const colonIdx = trimmed.indexOf(':');
      if (colonIdx >= 0) {
        const val = trimmed.slice(colonIdx + 1).replace(/\([^)]*\)/g, '').trim();
        const octets = parseIpv4Octets(val);
        if (octets && isPrivateLanIp(val, { allowLoopback: false })) {
          currentIps.push(normalizeRemoteIp(val));
        }
      }
    }
  }
  flush();

  return { aliases, ips };
}

function getWindowsUsbTetheringInfo() {
  if (process.platform !== 'win32') {
    return { aliases: new Set(), ips: new Set() };
  }
  const now = Date.now();
  if (now - windowsUsbCache.ts < WINDOWS_USB_CACHE_TTL_MS) {
    return { aliases: windowsUsbCache.aliases, ips: windowsUsbCache.ips };
  }
  try {
    const out = execFileSync('ipconfig', ['/all'], {
      encoding: 'utf8',
      timeout: 1500,
      windowsHide: true,
    });
    const parsed = parseWindowsIpconfigUsbAdapters(out);
    windowsUsbCache = { ts: now, aliases: parsed.aliases, ips: parsed.ips };
  } catch {
    windowsUsbCache = { ts: now, aliases: new Set(), ips: new Set() };
  }
  return { aliases: windowsUsbCache.aliases, ips: windowsUsbCache.ips };
}

function isSameIpv4Subnet24(ipA, ipB) {
  const a = parseIpv4Octets(ipA);
  const b = parseIpv4Octets(ipB);
  if (!a || !b) return false;
  return a[0] === b[0] && a[1] === b[1] && a[2] === b[2];
}

function isUsbInterfaceName(name) {
  return /\b(rndis|usb|ncm|ecm|tether)\b|remote ndis|usb\s*ethernet|android/i.test(String(name || ''));
}

function isUsbTetheringIp(ip, ifaceName = '') {
  const o = parseIpv4Octets(ip);
  if (!o) return false;
  const [a, b, c] = o;
  if (a === 192 && b === 168 && c === 42) return true;
  if (isUsbInterfaceName(ifaceName) && isPrivateLanIp(ip, { allowLoopback: false })) return true;
  if (process.platform === 'win32' && isPrivateLanIp(ip, { allowLoopback: false })) {
    const winUsb = getWindowsUsbTetheringInfo();
    const ifaceClean = String(ifaceName || '').trim();
    if (ifaceClean && winUsb.aliases.has(ifaceClean)) return true;
    const ipClean = normalizeRemoteIp(ip);
    if (winUsb.ips.has(ipClean)) return true;
    for (const usbIp of winUsb.ips) {
      if (isSameIpv4Subnet24(ipClean, usbIp)) return true;
    }
  }
  return false;
}

function classifyLanHost(ip, ifaceName = '') {
  return isUsbTetheringIp(ip, ifaceName) ? 'usb-direct' : 'lan-direct';
}

function rankLanIp(ip, ifaceName = '') {
  if (isUsbTetheringIp(ip, ifaceName)) return 0;
  const o = parseIpv4Octets(ip);
  if (!o) return 99;
  const [a, b, , d] = o;
  if (a === 192 && b === 168) return d === 1 ? 2 : 1;
  if (a === 10) return d === 1 ? 2 : 1;
  if (a === 172 && b >= 16 && b <= 31) return d === 1 ? 2 : 1;
  if (a === 100 && b >= 64 && b <= 127) return 3;
  if (a === 127) return 4;
  return 99;
}

function getLocalLanIPv4s(extraHosts = []) {
  const ranked = new Map();
  const add = (candidate, ifaceName = '') => {
    const clean = normalizeRemoteIp(candidate);
    if (!clean || !isPrivateLanIp(clean, { allowLoopback: false })) return;
    const rank = rankLanIp(clean, ifaceName);
    const prev = ranked.get(clean);
    if (prev === undefined || rank < prev) {
      ranked.set(clean, rank);
    }
  };

  try {
    const ifaces = os.networkInterfaces();
    for (const [ifaceName, entries] of Object.entries(ifaces)) {
      if (!Array.isArray(entries)) continue;
      for (const info of entries) {
        if (!info || info.internal) continue;
        if (info.family === 'IPv4' || info.family === 4) {
          add(info.address, ifaceName);
        }
      }
    }
  } catch {}

  if (Array.isArray(extraHosts)) {
    for (const h of extraHosts) add(h, '');
  }

  return Array.from(ranked.entries())
    .sort((a, b) => (a[1] - b[1]) || a[0].localeCompare(b[0]))
    .map(([ip]) => ip)
    .slice(0, 12);
}

function getLocalUsbIPv4s() {
  const seen = new Set();
  if (process.platform === 'win32') {
    const winUsb = getWindowsUsbTetheringInfo();
    for (const ip of winUsb.ips) {
      if (isPrivateLanIp(ip, { allowLoopback: false })) seen.add(ip);
    }
  }
  try {
    const ifaces = os.networkInterfaces();
    for (const [ifaceName, entries] of Object.entries(ifaces)) {
      if (!Array.isArray(entries)) continue;
      for (const info of entries) {
        if (!info || info.internal) continue;
        if (info.family === 'IPv4' || info.family === 4) {
          const clean = normalizeRemoteIp(info.address);
          if (clean && isUsbTetheringIp(clean, ifaceName)) {
            seen.add(clean);
          }
        }
      }
    }
  } catch {}
  return Array.from(seen).slice(0, 4);
}

function sanitizeLanDirectPayload(raw, { allowLoopback = false } = {}) {
  if (!raw || typeof raw !== 'object') return null;
  const port = Number(raw.port);
  if (!Number.isInteger(port) || port < 1 || port > 65535) return null;

  const token = String(raw.token || '').trim().toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(token)) return null;

  const certSha256 = String(raw.certSha256 || '').trim().toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(certSha256)) return null;

  const rawHosts = Array.isArray(raw.hosts) ? raw.hosts : [];
  const hosts = [];
  const seen = new Set();
  for (const h of rawHosts) {
    const clean = normalizeRemoteIp(h);
    if (!clean || seen.has(clean)) continue;
    if (!isPrivateLanIp(clean, { allowLoopback })) continue;
    seen.add(clean);
    hosts.push(clean);
    if (hosts.length >= 12) break;
  }
  if (hosts.length === 0) return null;

  hosts.sort((a, b) => rankLanIp(a) - rankLanIp(b));
  return { hosts, port, token, certSha256 };
}

function derLen(n) {
  if (n < 0x80) return Buffer.from([n]);
  const bytes = [];
  let v = n;
  while (v > 0) {
    bytes.unshift(v & 0xff);
    v >>= 8;
  }
  return Buffer.from([0x80 | bytes.length, ...bytes]);
}

function derTag(tag, content) {
  const b = Buffer.isBuffer(content) ? content : Buffer.concat(content);
  return Buffer.concat([Buffer.from([tag]), derLen(b.length), b]);
}

function derInt(buf) {
  let b = Buffer.isBuffer(buf) ? buf : Buffer.from(buf);
  let i = 0;
  while (i < b.length - 1 && b[i] === 0) i += 1;
  b = b.subarray(i);
  if (b[0] & 0x80) b = Buffer.concat([Buffer.from([0]), b]);
  return derTag(0x02, b);
}

function derOid(nums) {
  const out = [nums[0] * 40 + nums[1]];
  for (let i = 2; i < nums.length; i++) {
    let v = nums[i];
    const tmp = [v & 0x7f];
    while ((v >>= 7) > 0) tmp.unshift((v & 0x7f) | 0x80);
    out.push(...tmp);
  }
  return derTag(0x06, Buffer.from(out));
}

function derBitString(buf) {
  return derTag(0x03, Buffer.concat([Buffer.from([0]), buf]));
}

function derUtcTime(date) {
  const p = (n) => String(n).padStart(2, '0');
  const s =
    p(date.getUTCFullYear() % 100) +
    p(date.getUTCMonth() + 1) +
    p(date.getUTCDate()) +
    p(date.getUTCHours()) +
    p(date.getUTCMinutes()) +
    p(date.getUTCSeconds()) +
    'Z';
  return derTag(0x17, Buffer.from(s, 'ascii'));
}

function generateSelfSignedLanCert() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const spki = publicKey.export({ type: 'spki', format: 'der' });
  const keyPem = privateKey.export({ type: 'pkcs8', format: 'pem' });
  const sigAlg = derTag(0x30, [derOid([1, 2, 840, 10045, 4, 3, 2])]); // ecdsa-with-SHA256
  const cn = derTag(0x30, [
    derTag(0x31, [
      derTag(0x30, [
        derOid([2, 5, 4, 3]),
        derTag(0x0c, Buffer.from('p2pbeam-lan', 'utf8')),
      ]),
    ]),
  ]);
  const serial = derInt(crypto.randomBytes(16));
  const now = new Date(Date.now() - 60 * 1000);
  const exp = new Date(Date.now() + 7 * 24 * 3600 * 1000);
  const validity = derTag(0x30, [derUtcTime(now), derUtcTime(exp)]);
  const tbs = derTag(0x30, [
    derTag(0xa0, [derInt(Buffer.from([2]))]),
    serial,
    sigAlg,
    cn,
    validity,
    cn,
    spki,
  ]);
  const sig = crypto.sign('sha256', tbs, privateKey);
  const certDer = derTag(0x30, [tbs, sigAlg, derBitString(sig)]);
  const b64 = certDer.toString('base64').match(/.{1,64}/g).join('\n');
  const certPem = `-----BEGIN CERTIFICATE-----\n${b64}\n-----END CERTIFICATE-----\n`;
  const certSha256 = crypto.createHash('sha256').update(certDer).digest('hex').toLowerCase();
  return { keyPem, certPem, certSha256 };
}

function timingSafeHexMatch(actual, expected) {
  const a = Buffer.from(String(actual || '').trim().toLowerCase(), 'utf8');
  const b = Buffer.from(String(expected || '').trim().toLowerCase(), 'utf8');
  if (a.length !== b.length || a.length === 0) return false;
  return crypto.timingSafeEqual(a, b);
}

function verifyPinnedCert(expectedSha256, cert) {
  const fp = cert && cert.fingerprint256
    ? String(cert.fingerprint256).replace(/:/g, '').trim().toLowerCase()
    : '';
  if (!fp || fp !== expectedSha256) {
    return new Error('CERT_PIN_MISMATCH');
  }
  return undefined;
}

class PinnedHttpsAgent extends https.Agent {
  constructor(certSha256, opts = {}) {
    super({ keepAlive: true, maxSockets: 32, rejectUnauthorized: false, ...opts });
    this._expectedSha256 = String(certSha256 || '').trim().toLowerCase();
    this._connectTimeoutMs = Number(opts.connectTimeoutMs) > 0 ? Number(opts.connectTimeoutMs) : 5000;
  }

  createConnection(options, cb) {
    const host = options.host || options.hostname || '127.0.0.1';
    const port = Number(options.port);
    const sock = tls.connect({
      host,
      port,
      rejectUnauthorized: false,
      ALPNProtocols: ['http/1.1'],
    });
    let done = false;
    let connectTimer = setTimeout(() => {
      onErr(new Error('LAN_CONNECT_TIMEOUT'));
    }, this._connectTimeoutMs);
    if (typeof connectTimer.unref === 'function') connectTimer.unref();

    const clearTimer = () => {
      if (connectTimer) {
        clearTimeout(connectTimer);
        connectTimer = null;
      }
    };
    const onErr = (err) => {
      if (done) return;
      done = true;
      clearTimer();
      sock.removeListener('secureConnect', onSecure);
      try { sock.destroy(); } catch {}
      if (cb) cb(err);
    };
    const onSecure = () => {
      if (done) return;
      done = true;
      clearTimer();
      const err = verifyPinnedCert(this._expectedSha256, sock.getPeerCertificate(false));
      if (err) {
        try { sock.destroy(); } catch {}
        if (cb) cb(err);
        return;
      }
      try { sock.setKeepAlive(true, 10000); } catch {}
      sock.removeListener('error', onErr);
      if (cb) cb(null, sock);
    };
    sock.once('secureConnect', onSecure);
    sock.on('error', onErr);
  }
}

function createPinnedHttpsAgent(certSha256, opts = {}) {
  return new PinnedHttpsAgent(certSha256, opts);
}

function cloneRequestHeaders(headers, { stripToken = false, injectToken = null } = {}) {
  const out = {};
  for (const [k, v] of Object.entries(headers || {})) {
    if (v === undefined) continue;
    const lk = k.toLowerCase();
    if (stripToken && lk === TOKEN_HEADER) continue;
    if (
      lk === 'connection' ||
      lk === 'keep-alive' ||
      lk === 'proxy-connection' ||
      lk === 'te' ||
      lk === 'trailer' ||
      lk === 'upgrade'
    ) continue;
    out[k] = v;
  }
  if (injectToken) {
    out[TOKEN_HEADER] = injectToken;
  }
  return out;
}

const SAFE_PROXY_RESPONSE_HEADERS = new Set([
  'content-type',
  'content-length',
  'content-disposition',
  'content-range',
  'accept-ranges',
  'etag',
  'last-modified',
  'cache-control',
  'dav',
  'allow',
  'lock-token',
  'ms-author-via',
  'x-content-type-options',
  'x-frame-options',
  'content-encoding',
  'vary',
  'date',
  'expires',
]);

function sanitizeProxyResponseHeaders(rawHeaders) {
  const safe = Object.create(null);
  if (!rawHeaders || typeof rawHeaders !== 'object') return safe;
  for (const [hk, hv] of Object.entries(rawHeaders)) {
    const low = String(hk || '').toLowerCase();
    if (!SAFE_PROXY_RESPONSE_HEADERS.has(low) || hv === undefined) continue;
    if (Array.isArray(hv)) {
      safe[low] = hv.map((v) => String(v).replace(/[\r\n]/g, ''));
    } else {
      safe[low] = String(hv).replace(/[\r\n]/g, '');
    }
  }
  return safe;
}

function sanitizeForwardPath(rawUrl) {
  const cleaned = String(rawUrl || '/').replace(/[\r\n]/g, '').trim();
  if (!cleaned.startsWith('/') || cleaned.startsWith('//')) return null;
  let parsed;
  try {
    parsed = new URL(cleaned, 'http://127.0.0.1');
  } catch {
    return null;
  }
  if (parsed.origin !== 'http://127.0.0.1') return null;
  const rawPath = parsed.pathname || '/';
  const isAllowed =
    rawPath === '/' ||
    rawPath === '/health' ||
    rawPath === '/healthz' ||
    rawPath === '/dav' ||
    rawPath.startsWith('/dav/') ||
    rawPath.startsWith('/api/');
  if (!isAllowed) return null;

  const segments = rawPath.split('/').filter(Boolean);
  const encodedSegments = [];
  for (const seg of segments) {
    let decoded;
    try {
      decoded = decodeURIComponent(seg);
    } catch {
      return null;
    }
    if (!decoded || decoded === '.' || decoded === '..' || decoded.includes('/') || decoded.includes('\\')) {
      return null;
    }
    encodedSegments.push(encodeURIComponent(decoded));
  }
  let safePath = '/' + encodedSegments.join('/');
  if (rawPath.length > 1 && rawPath.endsWith('/') && !safePath.endsWith('/')) {
    safePath += '/';
  }
  const qs = new URLSearchParams(parsed.search).toString();
  return qs ? `${safePath}?${qs}` : safePath;
}

function forwardHttpRequest(req, res, targetOpts, { bufferedBody = null, onUpstreamError, onProxyError, timeoutMs = 0 } = {}) {
  let finished = false;
  let handledError = false;
  const methodUpper = String((req && req.method) || 'GET').toUpperCase();
  const isBodyless =
    (methodUpper === 'GET' || methodUpper === 'HEAD' || methodUpper === 'OPTIONS') &&
    !(req && req.headers && (req.headers['content-length'] || req.headers['transfer-encoding']));
  const safeHost = normalizeRemoteIp(targetOpts && targetOpts.hostname);
  const safePort = Number(targetOpts && targetOpts.port);
  const safePath = sanitizeForwardPath(req && req.url);
  if (
    !isAllowedLanRemoteAddress(safeHost) ||
    !Number.isInteger(safePort) ||
    safePort < 1 ||
    safePort > 65535
  ) {
    if (!res.headersSent) {
      res.writeHead(403, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ ok: false, error: 'FORBIDDEN_UPSTREAM_TARGET' }));
    }
    return;
  }
  if (!safePath) {
    if (!res.headersSent) {
      res.writeHead(400, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ ok: false, error: 'INVALID_REQUEST_PATH' }));
    }
    return;
  }
  const upReq = targetOpts.transport.request(
    {
      hostname: safeHost,
      port: safePort,
      path: safePath,
      method: req.method || 'GET',
      headers: targetOpts.headers,
      agent: targetOpts.agent,
    },
    (upRes) => {
      if (finished) {
        upRes.resume();
        return;
      }
      res.writeHead(upRes.statusCode || 502, sanitizeProxyResponseHeaders(upRes.headers));
      upRes.pipe(res);
      upRes.on('error', (err) => {
        if (finished && err && (err.code === 'ECONNRESET' || err.message === 'aborted')) {
          return;
        }
        if (typeof onProxyError === 'function') {
          try { onProxyError(err, 'upstream-res'); } catch {}
        }
        if (!res.writableEnded) res.destroy();
      });
    }
  );

  const idleTimeout = Number(timeoutMs) > 0 ? Number(timeoutMs) : 0;
  upReq.setTimeout(idleTimeout);
  if (idleTimeout > 0) {
    upReq.on('timeout', () => {
      upReq.destroy(new Error('UPSTREAM_TIMEOUT'));
    });
  }
  upReq.on('error', (err) => {
    if (handledError) return;
    handledError = true;
    if (bufferedBody === null && !isBodyless) req.unpipe(upReq);
    if (finished && err && (err.code === 'ECONNRESET' || err.message === 'aborted')) {
      return;
    }
    if (typeof onUpstreamError === 'function' && !res.headersSent && !finished) {
      onUpstreamError(err);
      return;
    }
    if (typeof onProxyError === 'function') {
      try { onProxyError(err, 'upstream-req'); } catch {}
    }
    if (!res.headersSent) {
      res.writeHead(502, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ ok: false, error: 'UPSTREAM_ERROR', detail: err && err.message }));
    } else if (!res.writableEnded) {
      res.destroy();
    }
  });

  res.on('close', () => {
    finished = true;
    if (!res.writableFinished && !upReq.destroyed) upReq.destroy();
  });

  if (bufferedBody !== null) {
    upReq.end(bufferedBody);
  } else if (isBodyless) {
    if (typeof req.resume === 'function') req.resume();
    upReq.end();
  } else {
    req.pipe(upReq);
  }
}

function readSmallRequestBody(req, maxBytes = 64 * 1024) {
  return new Promise((resolve) => {
    const cl = Number(req.headers && req.headers['content-length']);
    if ((Number.isFinite(cl) && cl === 0) || (!req.headers['transfer-encoding'] && !Number.isFinite(cl) && (req.method === 'GET' || req.method === 'HEAD' || req.method === 'OPTIONS'))) {
      req.resume();
      resolve(Buffer.alloc(0));
      return;
    }
    const chunks = [];
    let size = 0;
    let over = false;
    req.on('data', (c) => {
      if (over) return;
      size += c.length;
      if (size > maxBytes) {
        over = true;
        resolve(null);
        return;
      }
      chunks.push(c);
    });
    req.on('end', () => {
      if (!over) resolve(Buffer.concat(chunks));
    });
    req.on('error', () => resolve(null));
  });
}

async function createLanDirectServer({
  targetPort,
  extraHosts = [],
  bindHost = '0.0.0.0',
  allowLoopback = false,
} = {}) {
  const portNum = Number(targetPort);
  if (!Number.isInteger(portNum) || portNum < 1 || portNum > 65535) {
    throw new Error(`Invalid targetPort for LAN Direct server: ${targetPort}`);
  }

  const { keyPem, certPem, certSha256 } = generateSelfSignedLanCert();
  const token = crypto.randomBytes(32).toString('hex');
  const upstreamAgent = new http.Agent({ keepAlive: true, maxSockets: 32 });
  const sockets = new Set();
  let extraHostsList = Array.isArray(extraHosts) ? extraHosts.slice() : [];

  const server = https.createServer({ key: keyPem, cert: certPem }, (req, res) => {
    if (!isAllowedLanRemoteAddress(req.socket && req.socket.remoteAddress)) {
      res.writeHead(403, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ ok: false, error: 'FORBIDDEN_REMOTE_IP' }));
      return;
    }

    const gotTok = req.headers[TOKEN_HEADER];
    if (!timingSafeHexMatch(gotTok, token)) {
      res.writeHead(403, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ ok: false, error: 'FORBIDDEN_LAN_TOKEN' }));
      return;
    }

    forwardHttpRequest(req, res, {
      transport: http,
      hostname: '127.0.0.1',
      port: portNum,
      agent: upstreamAgent,
      headers: cloneRequestHeaders(req.headers, { stripToken: true }),
    });
  });

  server.requestTimeout = 0;
  server.timeout = 0;
  server.keepAliveTimeout = 60000;
  server.on('upgrade', (req, socket, head) => {
    let reqPath = '/';
    try {
      reqPath = new URL(req.url || '/', 'https://127.0.0.1').pathname;
    } catch {
      reqPath = '/';
    }
    if (reqPath !== '/api/pc-audio/ws') {
      try { socket.end('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n'); } catch {}
      try { socket.destroy(); } catch {}
      return;
    }
    if (!isAllowedLanRemoteAddress(req.socket && req.socket.remoteAddress)) {
      try { socket.end('HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n'); } catch {}
      try { socket.destroy(); } catch {}
      return;
    }
    const gotTok = req.headers[TOKEN_HEADER];
    if (!timingSafeHexMatch(gotTok, token)) {
      try { socket.end('HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n'); } catch {}
      try { socket.destroy(); } catch {}
      return;
    }

    const upstream = net.connect(portNum, '127.0.0.1');
    let closed = false;
    const cleanup = () => {
      if (closed) return;
      closed = true;
      try { upstream.destroy(); } catch {}
      try { socket.destroy(); } catch {}
    };
    upstream.on('error', () => {
      if (!closed && !socket.destroyed && socket.writable) {
        try { socket.end('HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n'); } catch {}
      }
      cleanup();
    });
    socket.on('error', cleanup);
    socket.on('close', cleanup);
    upstream.on('close', cleanup);
    upstream.on('connect', () => {
      const wsKey = req.headers['sec-websocket-key'] || '';
      const wsVersion = req.headers['sec-websocket-version'] || '13';
      const lines = [
        `GET ${req.url || '/api/pc-audio/ws'} HTTP/1.1`,
        `Host: 127.0.0.1:${portNum}`,
        'Upgrade: websocket',
        'Connection: Upgrade',
        `Sec-WebSocket-Key: ${wsKey}`,
        `Sec-WebSocket-Version: ${wsVersion}`,
      ];
      if (req.headers['sec-websocket-protocol']) {
        lines.push(`Sec-WebSocket-Protocol: ${req.headers['sec-websocket-protocol']}`);
      }
      if (req.headers['sec-websocket-extensions']) {
        lines.push(`Sec-WebSocket-Extensions: ${req.headers['sec-websocket-extensions']}`);
      }
      upstream.write(lines.join('\r\n') + '\r\n\r\n');
      if (head && head.length) upstream.write(head);
      socket.pipe(upstream);
      upstream.pipe(socket);
    });
  });
  server.on('connection', (sock) => {
    sockets.add(sock);
    sock.on('close', () => sockets.delete(sock));
  });

  await new Promise((resolve, reject) => {
    const onErr = (err) => reject(err);
    server.once('error', onErr);
    server.listen(0, bindHost, () => {
      server.removeListener('error', onErr);
      resolve();
    });
  });

  const boundPort = server.address().port;

  function setExtraHosts(list) {
    extraHostsList = Array.isArray(list) ? list.slice() : [];
  }

  function getAnnouncement({ includeLoopback = allowLoopback } = {}) {
    const hosts = getLocalLanIPv4s(extraHostsList);
    if (includeLoopback && !hosts.includes('127.0.0.1')) {
      hosts.unshift('127.0.0.1');
    }
    if (hosts.length === 0) return null;
    return {
      hosts: hosts.slice(0, 12),
      port: boundPort,
      token,
      certSha256,
    };
  }

  async function close() {
    for (const sock of sockets) {
      try { sock.destroy(); } catch {}
    }
    sockets.clear();
    try { upstreamAgent.destroy(); } catch {}
    await new Promise((resolve) => server.close(() => resolve()));
  }

  return {
    server,
    port: boundPort,
    token,
    certSha256,
    setExtraHosts,
    getAnnouncement,
    close,
  };
}

function probeLanDirect(lanDirect, { timeoutMs = 1500, allowLoopback = false } = {}) {
  const clean = sanitizeLanDirectPayload(lanDirect, { allowLoopback });
  if (!clean) {
    return Promise.resolve({ ok: false, error: 'INVALID_LAN_DIRECT' });
  }

  return new Promise((resolve) => {
    let settled = false;
    let remaining = clean.hosts.length;
    const reqs = [];
    const agents = [];
    const startedAt = Date.now();

    const cleanupProbe = () => {
      for (const r of reqs) {
        try { r.destroy(); } catch {}
      }
      for (const a of agents) {
        try { a.destroy(); } catch {}
      }
    };

    const finishOk = (host) => {
      if (settled) return;
      settled = true;
      cleanupProbe();
      resolve({
        ok: true,
        host,
        port: clean.port,
        token: clean.token,
        certSha256: clean.certSha256,
        rttMs: Math.max(0, Date.now() - startedAt),
      });
    };

    const failOne = () => {
      remaining -= 1;
      if (!settled && remaining <= 0) {
        settled = true;
        cleanupProbe();
        resolve({ ok: false, error: 'LAN_UNREACHABLE' });
      }
    };

    for (const host of clean.hosts) {
      const probeAgent = createPinnedHttpsAgent(clean.certSha256, { keepAlive: false, maxSockets: 1 });
      agents.push(probeAgent);
      const req = https.request(
        {
          hostname: host,
          port: clean.port,
          path: '/health',
          method: 'GET',
          agent: probeAgent,
          timeout: timeoutMs,
          headers: {
            [TOKEN_HEADER]: clean.token,
            connection: 'close',
          },
        },
        (res) => {
          const chunks = [];
          let total = 0;
          res.on('data', (c) => {
            total += c.length;
            if (total <= 16384) chunks.push(c);
          });
          res.on('end', () => {
            if (settled) return;
            if (res.statusCode === 200) {
              try {
                const body = JSON.parse(Buffer.concat(chunks).toString('utf8'));
                if (body && body.ok === true) {
                  finishOk(host);
                  return;
                }
              } catch {}
            }
            failOne();
          });
          res.on('error', () => failOne());
        }
      );

      req.on('timeout', () => {
        try { req.destroy(); } catch {}
      });
      req.on('error', () => failOne());
      reqs.push(req);
      req.end();
    }
  });
}

async function createLanDirectLocalBridge({
  host,
  port,
  token,
  certSha256,
  localPort = 0,
} = {}) {
  const agent = createPinnedHttpsAgent(certSha256);
  const sockets = new Set();

  const server = http.createServer((req, res) => {
    forwardHttpRequest(req, res, {
      transport: https,
      hostname: host,
      port: Number(port),
      agent,
      headers: cloneRequestHeaders(req.headers, { injectToken: token }),
    });
  });

  server.requestTimeout = 0;
  server.timeout = 0;
  server.on('upgrade', (req, socket, head) => {
    proxyClientWsUpgrade(req, socket, head, { host, port: Number(port), token, certSha256 });
  });
  server.on('connection', (sock) => {
    sockets.add(sock);
    sock.on('close', () => sockets.delete(sock));
  });

  await new Promise((resolve, reject) => {
    const onErr = (err) => reject(err);
    server.once('error', onErr);
    server.listen(Number(localPort || 0), '127.0.0.1', () => {
      server.removeListener('error', onErr);
      resolve();
    });
  });

  const boundPort = server.address().port;

  async function close() {
    for (const sock of sockets) {
      try { sock.destroy(); } catch {}
    }
    sockets.clear();
    try { agent.destroy(); } catch {}
    await new Promise((resolve) => server.close(() => resolve()));
  }

  return {
    server,
    localPort: boundPort,
    host,
    remotePort: Number(port),
    transport: 'lan-direct',
    muxActive: false,
    activeConnections: 0,
    close,
  };
}

function proxyClientWsUpgrade(req, socket, head, { host, port, token, certSha256 }) {
  let reqPath = '/';
  try {
    reqPath = new URL(req.url || '/', 'http://127.0.0.1').pathname;
  } catch {
    reqPath = '/';
  }
  if (reqPath !== '/api/pc-audio/ws') {
    try { socket.end('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n'); } catch {}
    try { socket.destroy(); } catch {}
    return;
  }

  const expectedSha = String(certSha256 || '').trim().toLowerCase();
  const upstream = tls.connect({
    host,
    port: Number(port),
    rejectUnauthorized: false,
    ALPNProtocols: ['http/1.1'],
  });
  let closed = false;
  const cleanup = () => {
    if (closed) return;
    closed = true;
    try { upstream.destroy(); } catch {}
    try { socket.destroy(); } catch {}
  };
  upstream.on('error', () => {
    if (!closed && !socket.destroyed && socket.writable) {
      try { socket.end('HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n'); } catch {}
    }
    cleanup();
  });
  socket.on('error', cleanup);
  socket.on('close', cleanup);
  upstream.on('close', cleanup);

  upstream.once('secureConnect', () => {
    const pinErr = verifyPinnedCert(expectedSha, upstream.getPeerCertificate(false));
    if (pinErr) {
      if (!closed && !socket.destroyed && socket.writable) {
        try { socket.end('HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n'); } catch {}
      }
      cleanup();
      return;
    }
    const wsKey = req.headers['sec-websocket-key'] || '';
    const wsVersion = req.headers['sec-websocket-version'] || '13';
    const lines = [
      `GET ${req.url || '/api/pc-audio/ws'} HTTP/1.1`,
      `Host: ${host}:${port}`,
      `${TOKEN_HEADER}: ${token}`,
      'Upgrade: websocket',
      'Connection: Upgrade',
      `Sec-WebSocket-Key: ${wsKey}`,
      `Sec-WebSocket-Version: ${wsVersion}`,
    ];
    if (req.headers['sec-websocket-protocol']) {
      lines.push(`Sec-WebSocket-Protocol: ${req.headers['sec-websocket-protocol']}`);
    }
    if (req.headers['sec-websocket-extensions']) {
      lines.push(`Sec-WebSocket-Extensions: ${req.headers['sec-websocket-extensions']}`);
    }
    upstream.write(lines.join('\r\n') + '\r\n\r\n');
    if (head && head.length) upstream.write(head);
    socket.pipe(upstream);
    upstream.pipe(socket);
  });
}

async function createSmartLoopbackRouter({
  p2pPort = null,
  ensureP2pPort = null,
  localPort = 0,
  onFallback,
  onP2pError,
  onProxyError,
  upstreamTimeoutMs = 15000,
  p2pTimeoutMs = 30000,
} = {}) {
  let p2pPortNum = Number.isInteger(Number(p2pPort)) && Number(p2pPort) > 0 ? Number(p2pPort) : null;
  const p2pAgent = new http.Agent({ keepAlive: false, maxSockets: 64 });
  const sockets = new Set();
  let lanConfig = null;
  let p2pInitPromise = null;
  let closed = false;

  function setP2pPort(port) {
    const num = Number(port);
    p2pPortNum = Number.isInteger(num) && num > 0 && num <= 65535 ? num : null;
  }

  async function resolveP2pPort() {
    if (p2pPortNum) return p2pPortNum;
    if (closed) throw new Error('ROUTER_CLOSED');
    if (typeof ensureP2pPort !== 'function') {
      throw new Error('P2P_PORT_UNAVAILABLE');
    }
    if (!p2pInitPromise) {
      p2pInitPromise = Promise.resolve()
        .then(() => ensureP2pPort())
        .then((port) => {
          const num = Number(port);
          if (!Number.isInteger(num) || num < 1 || num > 65535) {
            throw new Error('INVALID_P2P_PORT');
          }
          p2pPortNum = num;
          return num;
        })
        .finally(() => {
          p2pInitPromise = null;
        });
    }
    return p2pInitPromise;
  }

  function clearLanDirect(reasonErr) {
    if (!lanConfig) return false;
    const oldAgent = lanConfig.agent;
    lanConfig = null;
    try { if (oldAgent) oldAgent.destroy(); } catch {}
    if (reasonErr && typeof onFallback === 'function') {
      try { onFallback(reasonErr); } catch {}
    }
    return true;
  }

  function setLanDirect({ host, port, token, certSha256 }) {
    clearLanDirect();
    lanConfig = {
      host,
      port: Number(port),
      token,
      certSha256,
      agent: createPinnedHttpsAgent(certSha256),
    };
  }

  function getTransport() {
    return lanConfig
      ? { transport: 'lan-direct', host: lanConfig.host, port: lanConfig.port }
      : { transport: 'p2p', host: '127.0.0.1', port: p2pPortNum };
  }

  function forwardViaP2p(req, res, bufferedBody = null, retriedP2p = false) {
    const sendToPort = (port) => {
      if (closed || res.headersSent || res.writableEnded) return;
      forwardHttpRequest(
        req,
        res,
        {
          transport: http,
          hostname: '127.0.0.1',
          port,
          agent: p2pAgent,
          headers: cloneRequestHeaders(req.headers),
        },
        {
          bufferedBody,
          onProxyError,
          timeoutMs: Number(p2pTimeoutMs) > 0 ? Number(p2pTimeoutMs) : 0,
          onUpstreamError: (err) => {
            if (typeof ensureP2pPort === 'function') {
              p2pPortNum = null;
            }
            if (typeof onP2pError === 'function') {
              try { onP2pError(err); } catch {}
            }
            if (
              !retriedP2p &&
              bufferedBody !== null &&
              typeof ensureP2pPort === 'function' &&
              !closed &&
              !res.headersSent &&
              !res.writableEnded
            ) {
              forwardViaP2p(req, res, bufferedBody, true);
              return;
            }
            if (!res.headersSent && !res.writableEnded) {
              res.writeHead(502, { 'content-type': 'application/json' });
              res.end(JSON.stringify({ ok: false, error: 'P2P_UPSTREAM_FAILED', detail: err && err.message }));
            }
          },
        }
      );
    };
    if (p2pPortNum) {
      sendToPort(p2pPortNum);
      return;
    }
    void resolveP2pPort()
      .then((port) => sendToPort(port))
      .catch((err) => {
        if (!res.headersSent && !res.writableEnded) {
          res.writeHead(502, { 'content-type': 'application/json' });
          res.end(JSON.stringify({ ok: false, error: 'P2P_UNAVAILABLE', detail: err && err.message }));
        }
      });
  }

  const server = http.createServer((req, res) => {
    const activeLan = lanConfig;
    const method = String(req.method || 'GET').toUpperCase();
    const canRetryIdempotent = IDEMPOTENT_METHODS.has(method);
    if (!activeLan) {
      if (canRetryIdempotent && typeof ensureP2pPort === 'function') {
        void readSmallRequestBody(req)
          .then((bodyBuf) => {
            if (!res.writableEnded) forwardViaP2p(req, res, bodyBuf, false);
          })
          .catch(() => {
            if (!res.writableEnded) forwardViaP2p(req, res, null, false);
          });
      } else {
        forwardViaP2p(req, res, null, false);
      }
      return;
    }

    const sendViaLan = (bufferedBody) => {
      forwardHttpRequest(
        req,
        res,
        {
          transport: https,
          hostname: activeLan.host,
          port: activeLan.port,
          agent: activeLan.agent,
          headers: cloneRequestHeaders(req.headers, { injectToken: activeLan.token }),
        },
        {
          bufferedBody,
          onProxyError,
          timeoutMs: upstreamTimeoutMs,
          onUpstreamError: (err) => {
            clearLanDirect(err);
            if (canRetryIdempotent && bufferedBody !== null && !res.headersSent && !res.writableEnded) {
              forwardViaP2p(req, res, bufferedBody);
              return;
            }
            if (!p2pPortNum && typeof ensureP2pPort === 'function') {
              resolveP2pPort().catch(() => {});
            }
            if (!res.headersSent && !res.writableEnded) {
              res.writeHead(502, { 'content-type': 'application/json' });
              res.end(JSON.stringify({ ok: false, error: 'LAN_UPSTREAM_FAILED', detail: err && err.message }));
            }
          },
        }
      );
    };

    if (canRetryIdempotent) {
      void readSmallRequestBody(req)
        .then((bodyBuf) => {
          if (!res.writableEnded) sendViaLan(bodyBuf);
        })
        .catch(() => {
          if (!res.writableEnded) sendViaLan(null);
        });
    } else {
      sendViaLan(null);
    }
  });

  server.requestTimeout = 0;
  server.timeout = 0;
  server.on('upgrade', (req, socket, head) => {
    const activeLan = lanConfig;
    if (activeLan) {
      proxyClientWsUpgrade(req, socket, head, activeLan);
      return;
    }
    let reqPath = '/';
    try {
      reqPath = new URL(req.url || '/', 'http://127.0.0.1').pathname;
    } catch {
      reqPath = '/';
    }
    if (reqPath !== '/api/pc-audio/ws') {
      try { socket.end('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n'); } catch {}
      try { socket.destroy(); } catch {}
      return;
    }
    const forwardTcp = (port) => {
      const upstream = net.connect(port, '127.0.0.1');
      let closedFlag = false;
      const cleanup = () => {
        if (closedFlag) return;
        closedFlag = true;
        try { upstream.destroy(); } catch {}
        try { socket.destroy(); } catch {}
      };
      upstream.on('error', cleanup);
      socket.on('error', cleanup);
      socket.on('close', cleanup);
      upstream.on('close', cleanup);
      upstream.on('connect', () => {
        const wsKey = req.headers['sec-websocket-key'] || '';
        const wsVersion = req.headers['sec-websocket-version'] || '13';
        const lines = [
          `GET ${req.url || '/api/pc-audio/ws'} HTTP/1.1`,
          `Host: 127.0.0.1:${port}`,
          'Upgrade: websocket',
          'Connection: Upgrade',
          `Sec-WebSocket-Key: ${wsKey}`,
          `Sec-WebSocket-Version: ${wsVersion}`,
        ];
        upstream.write(lines.join('\r\n') + '\r\n\r\n');
        if (head && head.length) upstream.write(head);
        socket.pipe(upstream);
        upstream.pipe(socket);
      });
    };
    if (p2pPortNum) {
      forwardTcp(p2pPortNum);
    } else {
      resolveP2pPort().then(forwardTcp).catch(() => {
        try { socket.end('HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n'); } catch {}
        try { socket.destroy(); } catch {}
      });
    }
  });
  server.on('connection', (sock) => {
    sockets.add(sock);
    sock.on('close', () => sockets.delete(sock));
  });

  await new Promise((resolve, reject) => {
    const onErr = (err) => reject(err);
    server.once('error', onErr);
    server.listen(Number(localPort || 0), '127.0.0.1', () => {
      server.removeListener('error', onErr);
      resolve();
    });
  });

  const boundPort = server.address().port;

  async function close() {
    closed = true;
    clearLanDirect();
    for (const sock of sockets) {
      try { sock.destroy(); } catch {}
    }
    sockets.clear();
    try { p2pAgent.destroy(); } catch {}
    await new Promise((resolve) => server.close(() => resolve()));
  }

  return {
    server,
    localPort: boundPort,
    get p2pPort() { return p2pPortNum; },
    setP2pPort,
    setLanDirect,
    clearLanDirect,
    getTransport,
    close,
  };
}

module.exports = {
  TOKEN_HEADER,
  normalizeRemoteIp,
  isPrivateLanIp,
  isAllowedLanRemoteAddress,
  isUsbInterfaceName,
  parseWindowsIpconfigUsbAdapters,
  getWindowsUsbTetheringInfo,
  isUsbTetheringIp,
  classifyLanHost,
  rankLanIp,
  getLocalLanIPv4s,
  getLocalUsbIPv4s,
  sanitizeLanDirectPayload,
  generateSelfSignedLanCert,
  createPinnedHttpsAgent,
  createLanDirectServer,
  probeLanDirect,
  sanitizeProxyResponseHeaders,
  sanitizeForwardPath,
  createLanDirectLocalBridge,
  createSmartLoopbackRouter,
};
