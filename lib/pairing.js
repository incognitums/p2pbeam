'use strict';

/**
 * Pairing credential encoding/decoding:
 *  - BEAM1.<base64url>   : compact plaintext pairing string (fits in QR <= 523 bytes)
 *  - BEAM1E.<base64url>  : scrypt + AES-256-GCM encrypted pairing string
 *  - .p2pbeam JSON bundle : encrypted pairing file for safe transfer
 */

const crypto = require('node:crypto');
const bridge = require('./p2pgate-bridge');

const TARGET_RE = /^[A-Za-z0-9_-]{1,32}$/;
const SECRET_RE = /^[0-9a-f]{64}$/i;
const PAIR_VERSION = 1;
const PAIR_PREFIX = 'BEAM1.';
const ENCRYPTED_PREFIX = 'BEAM1E.';
const SCRYPT_OPTS = { N: 16384, r: 8, p: 1, maxmem: 32 * 1024 * 1024 };

function normalizeTargets(payload) {
  const list = [];
  const seen = new Set();

  if (Array.isArray(payload.targets)) {
    for (const item of payload.targets) {
      if (!item || typeof item !== 'object') continue;
      const name = String(item.name || '').trim();
      const localPort = Number(item.localPort);
      if (!TARGET_RE.test(name)) throw new Error(`invalid target name: ${name}`);
      if (!Number.isInteger(localPort) || localPort < 1024 || localPort > 65535) {
        throw new Error(`invalid local port for target ${name}: ${item.localPort}`);
      }
      if (!seen.has(name)) {
        seen.add(name);
        list.push({ name, localPort });
      }
    }
  }

  const primaryName = String(payload.target || (list[0] && list[0].name) || 'mcp').trim();
  const primaryPort = Number(payload.localPort || (list[0] && list[0].localPort) || 18790);

  if (!TARGET_RE.test(primaryName)) throw new Error('target name must match ' + TARGET_RE);
  if (!Number.isInteger(primaryPort) || primaryPort < 1024 || primaryPort > 65535) {
    throw new Error('invalid local port: ' + primaryPort);
  }

  if (!seen.has(primaryName)) {
    list.unshift({ name: primaryName, localPort: primaryPort });
  }

  return { primaryName, primaryPort, list };
}

function encodePair(payload) {
  const secret = String((payload && payload.masterSecret) || '');
  if (!SECRET_RE.test(secret)) throw new Error('masterSecret must be 64 hex characters');

  const { primaryName, primaryPort, list } = normalizeTargets(payload || {});
  const extraTargets = list
    .filter((t) => t.name !== primaryName)
    .map((t) => [t.name, t.localPort]);

  const body = {
    v: PAIR_VERSION,
    s: secret.toLowerCase(),
    p: payload.password || undefined,
    t: primaryName,
    lp: primaryPort,
    ts: extraTargets.length > 0 ? extraTargets : undefined,
    n: payload.name || undefined
  };

  return PAIR_PREFIX + Buffer.from(JSON.stringify(body), 'utf8').toString('base64url');
}

function decodePair(text) {
  const raw = String(text || '').trim();
  if (!raw.startsWith(PAIR_PREFIX)) {
    throw new Error('not a pairing string (expected ' + PAIR_PREFIX + '…)');
  }

  let body;
  try {
    body = JSON.parse(Buffer.from(raw.slice(PAIR_PREFIX.length), 'base64url').toString('utf8'));
  } catch {
    throw new Error('pairing string is corrupt');
  }

  if (!body || body.v !== PAIR_VERSION) {
    throw new Error(`unsupported pairing version ${body && body.v}`);
  }
  if (!SECRET_RE.test(String(body.s || ''))) {
    throw new Error('pairing string has an invalid masterSecret');
  }
  if (!TARGET_RE.test(String(body.t || ''))) {
    throw new Error('pairing string has an invalid target name');
  }

  const localPort = Number(body.lp);
  if (!Number.isInteger(localPort) || localPort < 1024 || localPort > 65535) {
    throw new Error('pairing string has an invalid local port');
  }

  const targets = [{ name: body.t, localPort }];
  const seen = new Set([body.t]);

  if (Array.isArray(body.ts)) {
    for (const pair of body.ts) {
      if (!Array.isArray(pair) || pair.length < 2) {
        throw new Error('pairing string has an invalid target entry');
      }
      const tName = String(pair[0] || '');
      const tPort = Number(pair[1]);
      if (!TARGET_RE.test(tName)) throw new Error('pairing string has an invalid target name');
      if (!Number.isInteger(tPort) || tPort < 1024 || tPort > 65535) {
        throw new Error('pairing string has an invalid local port');
      }
      if (!seen.has(tName)) {
        seen.add(tName);
        targets.push({ name: tName, localPort: tPort });
      }
    }
  }

  return {
    masterSecret: body.s.toLowerCase(),
    password: body.p || null,
    target: body.t,
    localPort,
    targets,
    name: body.n || null
  };
}

function encryptPairBundle(payload, passphrase) {
  const pass = String(passphrase || '');
  if (pass.length < 6) {
    throw new Error('passphrase must be at least 6 characters');
  }

  const plainPair = typeof payload === 'string' && payload.startsWith(PAIR_PREFIX)
    ? payload
    : encodePair(payload);

  const salt = crypto.randomBytes(16);
  const iv = crypto.randomBytes(12);
  const key = crypto.scryptSync(pass, salt, 32, SCRYPT_OPTS);

  const cipher = crypto.createCipheriv('aes-256-gcm', key, iv);
  const ciphertext = Buffer.concat([cipher.update(plainPair, 'utf8'), cipher.final()]);
  const tag = cipher.getAuthTag();

  return {
    format: 'p2pbeam-pair',
    v: PAIR_VERSION,
    alg: 'scrypt-aes-256-gcm',
    salt: salt.toString('base64url'),
    iv: iv.toString('base64url'),
    tag: tag.toString('base64url'),
    data: ciphertext.toString('base64url')
  };
}

function encodeEncryptedPair(payload, passphrase) {
  const bundle = encryptPairBundle(payload, passphrase);
  return ENCRYPTED_PREFIX + Buffer.from(JSON.stringify(bundle), 'utf8').toString('base64url');
}

function isEncryptedPairInput(input) {
  if (!input) return false;
  if (typeof input === 'object') return input.format === 'p2pbeam-pair';
  const trimmed = String(input).trim();
  if (trimmed.startsWith(ENCRYPTED_PREFIX)) return true;
  if (trimmed.startsWith('{')) {
    try {
      return JSON.parse(trimmed).format === 'p2pbeam-pair';
    } catch {
      return false;
    }
  }
  return false;
}

function decryptPairBundle(input, passphrase) {
  const pass = String(passphrase || '');
  if (!pass) throw new Error('passphrase is required to decrypt pairing bundle');

  let bundle = input;
  if (typeof input === 'string') {
    const trimmed = input.trim();
    if (trimmed.startsWith(ENCRYPTED_PREFIX)) {
      bundle = JSON.parse(Buffer.from(trimmed.slice(ENCRYPTED_PREFIX.length), 'base64url').toString('utf8'));
    } else {
      bundle = JSON.parse(trimmed);
    }
  }

  if (!bundle || bundle.format !== 'p2pbeam-pair' || bundle.v !== PAIR_VERSION) {
    throw new Error('unsupported encrypted pairing bundle');
  }
  if (bundle.alg !== 'scrypt-aes-256-gcm') {
    throw new Error(`unsupported pairing cipher: ${bundle.alg}`);
  }

  const salt = Buffer.from(String(bundle.salt || ''), 'base64url');
  const iv = Buffer.from(String(bundle.iv || ''), 'base64url');
  const tag = Buffer.from(String(bundle.tag || ''), 'base64url');
  const data = Buffer.from(String(bundle.data || ''), 'base64url');

  const key = crypto.scryptSync(pass, salt, 32, SCRYPT_OPTS);
  const decipher = crypto.createDecipheriv('aes-256-gcm', key, iv);
  decipher.setAuthTag(tag);

  let plainPair;
  try {
    plainPair = Buffer.concat([decipher.update(data), decipher.final()]).toString('utf8');
  } catch {
    throw new Error('wrong passphrase or corrupt pairing bundle');
  }

  return decodePair(plainPair);
}

function renderPairQrSvg(pairText, options) {
  return bridge.qr.qrSvg(String(pairText || ''), options || { margin: 2 });
}

function renderPairQrTerminal(pairText, margin = 1) {
  const matrix = bridge.qr.qrMatrix(String(pairText || ''));
  if (!matrix) return null;
  const size = matrix.length;
  const total = size + margin * 2;
  const at = (x, y) => {
    const mx = x - margin;
    const my = y - margin;
    if (mx < 0 || my < 0 || mx >= size || my >= size) return 0;
    return matrix[my][mx] ? 1 : 0;
  };
  const lines = [];
  for (let y = 0; y < total; y += 2) {
    let row = '';
    for (let x = 0; x < total; x++) {
      const top = at(x, y);
      const bot = y + 1 < total ? at(x, y + 1) : 0;
      if (top && bot) row += '█';
      else if (top && !bot) row += '▀';
      else if (!top && bot) row += '▄';
      else row += ' ';
    }
    lines.push(row);
  }
  return lines.join('\n');
}

module.exports = {
  TARGET_RE,
  SECRET_RE,
  PAIR_VERSION,
  PAIR_PREFIX,
  ENCRYPTED_PREFIX,
  encodePair,
  decodePair,
  encryptPairBundle,
  encodeEncryptedPair,
  decryptPairBundle,
  isEncryptedPairInput,
  renderPairQrSvg,
  renderPairQrTerminal
};
