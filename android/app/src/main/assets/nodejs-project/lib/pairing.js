'use strict';

/**
 * Pairing credential encoding/decoding:
 *  - B2.<base64url>      : compact binary pairing string (fits QR v4 33x33)
 *  - BEAM1.<base64url>   : compact JSON pairing string (fits in QR <= 523 bytes)
 *  - BEAM1E.<base64url>  : scrypt + AES-256-GCM encrypted pairing string
 *  - .p2pbeam JSON bundle : encrypted pairing file for safe transfer
 */

const crypto = require('node:crypto');
const bridge = require('./p2pgate-bridge');

const TARGET_RE = /^[A-Za-z0-9_-]{1,32}$/;
const SECRET_RE = /^[0-9a-f]{64}$/i;
const PAIR_VERSION = 1;
const PAIR_PREFIX = 'BEAM1.';
const COMPACT_PREFIX = 'B2.';
const ENCRYPTED_PREFIX = 'BEAM1E.';
const SCRYPT_OPTS = { N: 16384, r: 8, p: 1, maxmem: 32 * 1024 * 1024 };
const PIN_ALPHABET = '23456789ABCDEFGHJKLMNPQRSTUVWXYZ';

const COMPACT_FLAG_PASSWORD = 0x01;
const COMPACT_FLAG_PIN5BIT = 0x02;
const COMPACT_FLAG_DEFAULT_FILES = 0x04;
const COMPACT_FLAG_NAME = 0x08;
const COMPACT_FLAG_IROH = 0x10;
const COMPACT_FLAG_IROH_ID = 0x20;
const COMPACT_FLAG_IROH_ADDR = 0x40;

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

function packPin5Bit(str) {
  const out = [];
  let acc = 0;
  let bits = 0;
  for (let i = 0; i < str.length; i++) {
    const idx = PIN_ALPHABET.indexOf(str[i]);
    if (idx < 0) return null;
    acc = (acc << 5) | idx;
    bits += 5;
    while (bits >= 8) {
      bits -= 8;
      out.push((acc >> bits) & 0xff);
      acc &= (1 << bits) - 1;
    }
  }
  if (bits > 0) {
    out.push((acc << (8 - bits)) & 0xff);
  }
  return Buffer.from(out);
}

function unpackPin5Bit(buf, offset, charLen) {
  let out = '';
  let acc = 0;
  let bits = 0;
  let pos = offset;
  while (out.length < charLen) {
    while (bits < 5) {
      if (pos >= buf.length) throw new Error('pairing string is corrupt');
      acc = (acc << 8) | buf[pos++];
      bits += 8;
    }
    bits -= 5;
    out += PIN_ALPHABET[(acc >> bits) & 0x1f];
    acc &= (1 << bits) - 1;
  }
  return { value: out, nextOffset: pos };
}

function truncateUtf8(str, maxBytes) {
  let s = String(str || '');
  let buf = Buffer.from(s, 'utf8');
  while (buf.length > maxBytes && s.length > 0) {
    s = s.slice(0, -1);
    buf = Buffer.from(s, 'utf8');
  }
  return buf;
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
    n: payload.name || undefined,
    tr: payload.transport && payload.transport !== 'hyperdht' ? String(payload.transport) : undefined,
    ie: payload.irohEndpointId ? String(payload.irohEndpointId) : undefined,
    ia: payload.irohDirectAddr ? String(payload.irohDirectAddr) : undefined
  };

  return PAIR_PREFIX + Buffer.from(JSON.stringify(body), 'utf8').toString('base64url');
}

function encodeCompactPair(payload) {
  const secret = String((payload && payload.masterSecret) || '');
  if (!SECRET_RE.test(secret)) throw new Error('masterSecret must be 64 hex characters');

  const { primaryName, primaryPort, list } = normalizeTargets(payload || {});
  const secretBuf = Buffer.from(secret, 'hex');
  const parts = [null, secretBuf];
  let flags = 0;

  if (payload && payload.password) {
    const pwStr = String(payload.password);
    flags |= COMPACT_FLAG_PASSWORD;
    const packed = pwStr.length <= 255 ? packPin5Bit(pwStr) : null;
    if (packed) {
      flags |= COMPACT_FLAG_PIN5BIT;
      parts.push(Buffer.from([pwStr.length]), packed);
    } else {
      const pwBuf = Buffer.from(pwStr, 'utf8');
      if (pwBuf.length > 255) throw new Error('password too long for compact pairing');
      parts.push(Buffer.from([pwBuf.length]), pwBuf);
    }
  }

  const isDefaultFiles = list.length === 1 && primaryName === 'files' && primaryPort === 18894;
  if (isDefaultFiles) {
    flags |= COMPACT_FLAG_DEFAULT_FILES;
  } else {
    if (list.length > 255) throw new Error('too many targets for compact pairing');
    parts.push(Buffer.from([list.length]));
    for (const item of list) {
      const nameBuf = Buffer.from(item.name, 'utf8');
      const portBuf = Buffer.allocUnsafe(2);
      portBuf.writeUInt16BE(item.localPort, 0);
      parts.push(Buffer.from([nameBuf.length]), nameBuf, portBuf);
    }
  }

  if (payload && payload.name) {
    const hostBuf = truncateUtf8(payload.name, 32);
    if (hostBuf.length > 0) {
      flags |= COMPACT_FLAG_NAME;
      parts.push(Buffer.from([hostBuf.length]), hostBuf);
    }
  }

  if (payload && String(payload.transport || '').trim().toLowerCase() === 'iroh') {
    flags |= COMPACT_FLAG_IROH;
    const ie = payload.irohEndpointId ? String(payload.irohEndpointId).trim().toLowerCase() : '';
    if (ie) {
      if (!SECRET_RE.test(ie)) {
        throw new Error('iroh compact pairing requires 64-hex irohEndpointId');
      }
      flags |= COMPACT_FLAG_IROH_ID;
      parts.push(Buffer.from(ie, 'hex'));
    }
    const ia = String(payload.irohDirectAddr || '').trim();
    if (ia) {
      const addrBuf = Buffer.from(ia, 'utf8');
      if (addrBuf.length > 255) throw new Error('irohDirectAddr too long for compact pairing');
      flags |= COMPACT_FLAG_IROH_ADDR;
      parts.push(Buffer.from([addrBuf.length]), addrBuf);
    }
  }

  parts[0] = Buffer.from([flags]);
  return COMPACT_PREFIX + Buffer.concat(parts).toString('base64url');
}

function decodeCompactPair(raw) {
  let buf;
  try {
    buf = Buffer.from(raw.slice(COMPACT_PREFIX.length), 'base64url');
  } catch {
    throw new Error('pairing string is corrupt');
  }
  if (buf.length < 33) throw new Error('pairing string is corrupt');

  const flags = buf[0];
  let offset = 1;
  const masterSecret = buf.subarray(offset, offset + 32).toString('hex');
  offset += 32;
  if (!SECRET_RE.test(masterSecret)) throw new Error('pairing string has an invalid masterSecret');

  let password = null;
  if (flags & COMPACT_FLAG_PASSWORD) {
    if (offset >= buf.length) throw new Error('pairing string is corrupt');
    const pwLen = buf[offset++];
    if (flags & COMPACT_FLAG_PIN5BIT) {
      const decoded = unpackPin5Bit(buf, offset, pwLen);
      password = decoded.value;
      offset = decoded.nextOffset;
    } else {
      if (offset + pwLen > buf.length) throw new Error('pairing string is corrupt');
      password = buf.subarray(offset, offset + pwLen).toString('utf8');
      offset += pwLen;
    }
  }

  const targets = [];
  const seen = new Set();
  if (flags & COMPACT_FLAG_DEFAULT_FILES) {
    targets.push({ name: 'files', localPort: 18894 });
  } else {
    if (offset >= buf.length) throw new Error('pairing string is corrupt');
    const count = buf[offset++];
    if (count === 0) throw new Error('pairing string has no targets');
    for (let i = 0; i < count; i++) {
      if (offset >= buf.length) throw new Error('pairing string is corrupt');
      const nLen = buf[offset++];
      if (offset + nLen + 2 > buf.length) throw new Error('pairing string is corrupt');
      const tName = buf.subarray(offset, offset + nLen).toString('utf8');
      offset += nLen;
      const tPort = buf.readUInt16BE(offset);
      offset += 2;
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

  let name = null;
  if (flags & COMPACT_FLAG_NAME) {
    if (offset >= buf.length) throw new Error('pairing string is corrupt');
    const hLen = buf[offset++];
    if (offset + hLen > buf.length) throw new Error('pairing string is corrupt');
    name = buf.subarray(offset, offset + hLen).toString('utf8') || null;
    offset += hLen;
  }

  let transport = 'hyperdht';
  let irohEndpointId = null;
  let irohDirectAddr = null;
  if (flags & COMPACT_FLAG_IROH) {
    transport = 'iroh';
    if (flags & COMPACT_FLAG_IROH_ID) {
      if (offset + 32 > buf.length) throw new Error('pairing string is corrupt');
      irohEndpointId = buf.subarray(offset, offset + 32).toString('hex');
      offset += 32;
    }
    if (flags & COMPACT_FLAG_IROH_ADDR) {
      if (offset >= buf.length) throw new Error('pairing string is corrupt');
      const aLen = buf[offset++];
      if (offset + aLen > buf.length) throw new Error('pairing string is corrupt');
      irohDirectAddr = buf.subarray(offset, offset + aLen).toString('utf8') || null;
      offset += aLen;
    }
  }

  if (offset !== buf.length) throw new Error('pairing string is corrupt');

  return {
    masterSecret,
    password,
    target: targets[0].name,
    localPort: targets[0].localPort,
    targets,
    name,
    transport,
    irohEndpointId,
    irohDirectAddr
  };
}

function decodePair(text) {
  const raw = String(text || '').trim();
  if (raw.startsWith(COMPACT_PREFIX)) {
    return decodeCompactPair(raw);
  }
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
    name: body.n || null,
    transport: body.tr || null,
    irohEndpointId: body.ie || null,
    irohDirectAddr: body.ia || null
  };
}

function encryptPairBundle(payload, passphrase) {
  const pass = String(passphrase || '');
  if (pass.length < 6) {
    throw new Error('passphrase must be at least 6 characters');
  }

  const plainPair = typeof payload === 'string' && (payload.startsWith(PAIR_PREFIX) || payload.startsWith(COMPACT_PREFIX))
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

function renderPairQrTerminal(pairText, opts = 1) {
  const matrix = bridge.qr.qrMatrix(String(pairText || ''));
  if (!matrix) return null;
  const optsObj = opts && typeof opts === 'object' ? opts : null;
  const margin = typeof opts === 'number'
    ? opts
    : (optsObj && optsObj.margin !== undefined ? Number(optsObj.margin) : 1);
  const ansi = optsObj && optsObj.ansi !== undefined
    ? Boolean(optsObj.ansi)
    : !process.env.NO_COLOR;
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
      if (ansi) {
        if (top && bot) row += '█';
        else if (top && !bot) row += '▀';
        else if (!top && bot) row += '▄';
        else row += ' ';
      } else {
        if (!top && !bot) row += '█';
        else if (top && !bot) row += '▄';
        else if (!top && bot) row += '▀';
        else row += ' ';
      }
    }
    lines.push(ansi ? `\x1b[30;107m${row}\x1b[0m` : row);
  }
  return lines.join('\n');
}

module.exports = {
  TARGET_RE,
  SECRET_RE,
  PAIR_VERSION,
  PAIR_PREFIX,
  COMPACT_PREFIX,
  ENCRYPTED_PREFIX,
  encodePair,
  encodeCompactPair,
  decodePair,
  encryptPairBundle,
  encodeEncryptedPair,
  decryptPairBundle,
  isEncryptedPairInput,
  renderPairQrSvg,
  renderPairQrTerminal
};
