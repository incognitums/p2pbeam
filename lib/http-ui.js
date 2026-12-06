'use strict';

/**
 * Shared loopback-only HTTP security & JSON helpers for Server/Client Console UIs.
 * Threat model: any local process or browser tab can reach 127.0.0.1, so we
 * enforce Host header (anti-DNS-rebinding), Origin header (anti-CSRF), and a
 * per-start Bearer token delivered via URL fragment (#t=...).
 */

const crypto = require('node:crypto');
const { timingSafeEqual } = require('node:crypto');

function safeEqual(a, b) {
  const left = Buffer.from(String(a || ''), 'utf8');
  const right = Buffer.from(String(b || ''), 'utf8');
  if (left.length !== right.length) return false;
  return timingSafeEqual(left, right);
}

function createToken() {
  return crypto.randomBytes(24).toString('hex');
}

function parseHostHeader(rawHost) {
  const host = String(rawHost || '').trim().toLowerCase();
  if (!host || host.length > 253 || /[\s\\/@?#]/.test(host) || host.includes('..')) return null;
  if (!/^(?:\[[0-9a-f:]+\](?::\d{1,5})?|[a-z0-9._-]+(?::\d{1,5})?)$/.test(host)) return null;
  try {
    const u = new URL(`http://${host}`);
    if (!u.hostname) return null;
    if (u.port) {
      const p = Number(u.port);
      if (!Number.isInteger(p) || p < 1 || p > 65535) return null;
    }
    return { host, hostname: u.hostname.toLowerCase(), port: u.port || '' };
  } catch {
    return null;
  }
}

function isAllowedHost(req, port, opts = {}) {
  const host = String(req.headers.host || '').trim().toLowerCase();
  if (!opts.allowRemote) {
    return host === `127.0.0.1:${port}` || host === `localhost:${port}`;
  }
  const parsed = parseHostHeader(host);
  if (!parsed) return false;
  if (Array.isArray(opts.allowedHosts) && opts.allowedHosts.length > 0) {
    const allowed = opts.allowedHosts
      .map((h) => String(h || '').trim().toLowerCase())
      .filter(Boolean);
    if (allowed.length > 0) {
      return allowed.some((entry) => entry === parsed.host || entry === parsed.hostname);
    }
  }
  return true;
}

function isAllowedOrigin(req, port, opts = {}) {
  const origin = req.headers.origin;
  if (!origin) return true;
  if (!opts.allowRemote) {
    const low = String(origin).toLowerCase();
    return low === `http://127.0.0.1:${port}` || low === `http://localhost:${port}`;
  }
  const reqHost = String(req.headers.host || '').trim().toLowerCase();
  if (!reqHost) return false;
  try {
    const u = new URL(String(origin));
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return false;
    if (u.username || u.password) return false;
    return u.host.toLowerCase() === reqHost;
  } catch {
    return false;
  }
}

function extractBearer(req) {
  const auth = req.headers.authorization;
  if (typeof auth === 'string' && auth.startsWith('Bearer ')) {
    return auth.slice(7).trim();
  }
  return '';
}

function readJsonBody(req, maxBytes = 64 * 1024) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > maxBytes) {
        reject(new Error('request body too large'));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      const raw = Buffer.concat(chunks).toString('utf8').trim();
      if (!raw) { resolve({}); return; }
      try {
        resolve(JSON.parse(raw));
      } catch {
        reject(new Error('invalid JSON body'));
      }
    });
    req.on('error', reject);
  });
}

function sendJson(res, status, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(status, {
    'content-type': 'application/json; charset=utf-8',
    'cache-control': 'no-store',
    'x-content-type-options': 'nosniff'
  });
  res.end(body);
}

function sendHtml(res, html) {
  res.writeHead(200, {
    'content-type': 'text/html; charset=utf-8',
    'cache-control': 'no-store',
    'x-content-type-options': 'nosniff',
    'x-frame-options': 'DENY'
  });
  res.end(html);
}

function guardApiRequest(req, res, port, token, opts = {}) {
  if (!isAllowedHost(req, port, opts)) {
    sendJson(res, 403, { ok: false, error: 'FORBIDDEN_HOST' });
    return false;
  }
  if (!isAllowedOrigin(req, port, opts)) {
    sendJson(res, 403, { ok: false, error: 'FORBIDDEN_ORIGIN' });
    return false;
  }
  if (!safeEqual(extractBearer(req), token)) {
    sendJson(res, 401, { ok: false, error: 'UNAUTHORIZED' });
    return false;
  }
  return true;
}

module.exports = {
  safeEqual,
  createToken,
  isAllowedHost,
  isAllowedOrigin,
  extractBearer,
  readJsonBody,
  sendJson,
  sendHtml,
  guardApiRequest
};
