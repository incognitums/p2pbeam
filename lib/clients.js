'use strict';

/**
 * Live client telemetry, revocation, lockout unlock, and audit history helper
 * wrapping p2pgate's control socket and AuthGuard without modifying p2pgate.
 */

const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const bridge = require('./p2pgate-bridge');
const { readTrustedDevices, revokeDevice } = require('./devices');

const HEX_64_RE = /^[0-9a-f]{64}$/i;
const CONTROL_UNAVAILABLE_CODES = new Set([
  'CONTROL_UNAVAILABLE',
  'CONTROL_TOKEN_MISSING',
  'CONTROL_TOKEN_INVALID'
]);

function isHex64(value) {
  return typeof value === 'string' && HEX_64_RE.test(value);
}

function normalizeHexKey(keyHex) {
  const key = String(keyHex || '').trim().toLowerCase();
  if (!isHex64(key)) {
    throw new Error('public key must be 64 hex characters');
  }
  return key;
}

function defaultLockoutStatePath() {
  return path.join(os.homedir(), '.p2pgate', 'lockout-state.json');
}

function isControlUnavailableError(err) {
  return Boolean(err && CONTROL_UNAVAILABLE_CODES.has(err.code));
}

async function withAuthGuard(lockoutStatePath, fn) {
  const guard = new bridge.authGuard.AuthGuard({
    statePath: lockoutStatePath || defaultLockoutStatePath()
  });
  await guard.init();
  try {
    return await fn(guard);
  } finally {
    await guard.close();
  }
}

async function sendGateControl(request, { controlSocketPath, controlTokenPath, timeoutMs = 2000 } = {}) {
  const socketPath = controlSocketPath || bridge.control.defaultControlSocketPath();
  const tokenPath = controlTokenPath || bridge.control.defaultControlTokenPath();
  const token = await bridge.control.readControlToken(tokenPath);
  const payload = {
    v: bridge.control.CONTROL_VERSION,
    token,
    ...request
  };
  return bridge.control.sendControlCommand(socketPath, payload, { timeoutMs });
}

async function queryGateControlStatus({ controlSocketPath, controlTokenPath, timeoutMs = 2000 } = {}) {
  try {
    const response = await sendGateControl({ cmd: 'status' }, {
      controlSocketPath,
      controlTokenPath,
      timeoutMs
    });
    if (response && response.ok === true) {
      return { available: true, status: response };
    }
    return {
      available: false,
      errorCode: (response && response.error) || 'CONTROL_ERROR',
      errorMessage: (response && response.message) || 'invalid control response'
    };
  } catch (err) {
    return {
      available: false,
      errorCode: (err && err.code) || 'CONTROL_UNAVAILABLE',
      errorMessage: (err && err.message) || String(err)
    };
  }
}

async function listLockoutStatuses({ lockoutStatePath } = {}) {
  return withAuthGuard(lockoutStatePath, (guard) => guard.listStatuses());
}

async function kickAndRevokeClient(
  keyHex,
  {
    controlSocketPath,
    controlTokenPath,
    lockoutStatePath,
    trustedPath = null,
    reason = 'manual',
    removeFromTrusted = true
  } = {}
) {
  const key = normalizeHexKey(keyHex);
  let live = false;
  let closed = 0;
  let lockoutStatus = null;

  try {
    const response = await sendGateControl({ cmd: 'revoke', key }, {
      controlSocketPath,
      controlTokenPath,
      timeoutMs: 3000
    });
    if (response && response.ok === true) {
      live = true;
      closed = Number(response.closed) || 0;
      lockoutStatus = response.status || null;
    } else {
      throw new Error((response && (response.message || response.error)) || 'revoke failed');
    }
  } catch (err) {
    if (!isControlUnavailableError(err)) {
      throw err;
    }
    lockoutStatus = await withAuthGuard(lockoutStatePath, (guard) => guard.revoke(key, reason));
  }

  if (removeFromTrusted && trustedPath) {
    revokeDevice(trustedPath, key);
  }

  return {
    ok: true,
    key,
    live,
    closed,
    lockoutStatus,
    devices: trustedPath ? readTrustedDevices(trustedPath) : null
  };
}

async function unblockClient(keyHex, { lockoutStatePath } = {}) {
  const key = normalizeHexKey(keyHex);
  const existed = await withAuthGuard(lockoutStatePath, (guard) => guard.unlock(key));
  return { ok: true, key, existed };
}

async function unblockAllClients({ lockoutStatePath } = {}) {
  const count = await withAuthGuard(lockoutStatePath, (guard) => guard.unlockAll());
  return { ok: true, count };
}

function readAuditHistory(auditPath, { limit = 60, includeSystem = false } = {}) {
  if (!auditPath || !fs.existsSync(auditPath)) return [];

  let st;
  try {
    st = fs.statSync(auditPath);
  } catch {
    return [];
  }
  if (!st.isFile() || st.size === 0) return [];

  const maxBytes = 256 * 1024;
  const start = Math.max(0, st.size - maxBytes);
  const len = st.size - start;
  const buf = Buffer.alloc(len);

  const fd = fs.openSync(auditPath, 'r');
  try {
    fs.readSync(fd, buf, 0, len, start);
  } finally {
    fs.closeSync(fd);
  }

  let text = buf.toString('utf8').replace(/^\uFEFF/, '');
  if (start > 0) {
    const nl = text.indexOf('\n');
    text = nl >= 0 ? text.slice(nl + 1) : '';
  }

  const parsed = [];
  for (const line of text.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed) continue;
    let e;
    try {
      e = JSON.parse(trimmed);
    } catch {
      continue;
    }
    if (!e || typeof e !== 'object') continue;
    if (!includeSystem && e.event === 'session.pin.rotate') continue;

    parsed.push({
      ts: e.ts || null,
      event: e.event || '',
      key: isHex64(e.key) ? e.key.toLowerCase() : null,
      mode: e.mode || null,
      target: e.target || null,
      reason: e.reason || null,
      closed: Number.isFinite(e.closed) ? e.closed : null,
      source: e.source || null
    });
  }

  return parsed.slice(-Math.max(1, limit)).reverse();
}

function earliestIsoTimestamp(streams) {
  let bestMs = Infinity;
  let bestIso = null;
  for (const s of streams) {
    if (!s || !s.startedAt) continue;
    const ms = Date.parse(s.startedAt);
    if (Number.isFinite(ms) && ms < bestMs) {
      bestMs = ms;
      bestIso = new Date(ms).toISOString();
    }
  }
  return bestIso;
}

async function buildClientSnapshot({
  trustedPath,
  auditPath,
  lockoutStatePath,
  controlSocketPath,
  controlTokenPath,
  gateCfg = {}
} = {}) {
  const [ctrl, lockoutRaw] = await Promise.all([
    queryGateControlStatus({ controlSocketPath, controlTokenPath }),
    listLockoutStatuses({ lockoutStatePath }).catch(() => [])
  ]);

  const devicesRaw = trustedPath ? readTrustedDevices(trustedPath) : [];
  const historyAll = auditPath ? readAuditHistory(auditPath, { limit: 200 }) : [];
  const historyRaw = historyAll.slice(0, 50);

  const trustedByKey = new Map();
  for (const d of devicesRaw) {
    if (!d.error && d.key) trustedByKey.set(d.key, d);
  }

  const lockoutByKey = new Map();
  for (const b of lockoutRaw) {
    if (b && b.key) lockoutByKey.set(b.key, b);
  }

  const lastSeenByKey = new Map();
  for (const h of historyAll) {
    if (h.key && !lastSeenByKey.has(h.key)) lastSeenByKey.set(h.key, h);
  }

  const st = ctrl.available ? ctrl.status : null;
  const activeStreams = Array.isArray(st && st.traffic && st.traffic.active) ? st.traffic.active : [];
  const liveKeys = new Set();

  if (st && Array.isArray(st.activeKeys)) {
    for (const k of st.activeKeys) {
      if (isHex64(k)) liveKeys.add(k.toLowerCase());
    }
  }
  for (const s of activeStreams) {
    if (s && isHex64(s.peer)) liveKeys.add(s.peer.toLowerCase());
  }

  const connected = [];
  for (const key of liveKeys) {
    const streams = activeStreams.filter((s) => s && typeof s.peer === 'string' && s.peer.toLowerCase() === key);
    let channels = 0;
    let bytesIn = 0;
    let bytesOut = 0;
    const targetSet = new Set();
    for (const s of streams) {
      channels += Number(s.channels) || 0;
      bytesIn += Number(s.in) || 0;
      bytesOut += Number(s.out) || 0;
      if (s.target) targetSet.add(String(s.target));
    }
    const trustedEntry = trustedByKey.get(key) || null;
    connected.push({
      key,
      label: trustedEntry ? trustedEntry.label : '',
      trusted: Boolean(trustedEntry),
      profile: trustedEntry ? trustedEntry.profile : 'guest',
      trustedActive: trustedEntry ? Boolean(trustedEntry.active) : false,
      streamCount: streams.length,
      channels,
      targets: [...targetSet],
      bytesIn,
      bytesOut,
      connectedSince: earliestIsoTimestamp(streams),
      streams
    });
  }

  connected.sort((a, b) => {
    const diff = (b.bytesIn + b.bytesOut) - (a.bytesIn + a.bytesOut);
    return diff !== 0 ? diff : a.key.localeCompare(b.key);
  });

  // Deduplicate recent audit keys + live keys into 1 summary row per unique device.
  const recentMap = new Map();
  function ensureRecent(key) {
    let rec = recentMap.get(key);
    if (!rec) {
      rec = {
        key,
        eventCount: 0,
        successCount: 0,
        declinedCount: 0,
        lastSeenAt: null,
        firstSeenAt: null,
        lastEvent: null,
        lastReason: null,
        targets: new Set()
      };
      recentMap.set(key, rec);
    }
    return rec;
  }

  for (const h of historyAll) {
    if (!h.key) continue;
    const rec = ensureRecent(h.key);
    rec.eventCount += 1;
    if (h.event === 'auth.success') rec.successCount += 1;
    if (h.event === 'auth.declined') rec.declinedCount += 1;
    if (!rec.lastSeenAt && h.ts) rec.lastSeenAt = h.ts;
    if (h.ts) rec.firstSeenAt = h.ts;
    if (!rec.lastEvent && h.event) rec.lastEvent = h.event;
    if (!rec.lastReason && h.reason) rec.lastReason = h.reason;
    if (h.target) rec.targets.add(String(h.target));
  }

  for (const c of connected) {
    const rec = ensureRecent(c.key);
    for (const t of c.targets) rec.targets.add(t);
    if (!rec.lastSeenAt && c.connectedSince) rec.lastSeenAt = c.connectedSince;
  }

  const recentClients = [];
  for (const rec of recentMap.values()) {
    const trustedEntry = trustedByKey.get(rec.key) || null;
    const lock = lockoutByKey.get(rec.key) || null;
    recentClients.push({
      key: rec.key,
      label: trustedEntry ? trustedEntry.label : '',
      trusted: Boolean(trustedEntry),
      profile: trustedEntry ? trustedEntry.profile : 'guest',
      online: liveKeys.has(rec.key),
      locked: Boolean(lock && lock.locked),
      revoked: Boolean(lock && lock.revoked),
      eventCount: rec.eventCount,
      successCount: rec.successCount,
      declinedCount: rec.declinedCount,
      lastSeenAt: rec.lastSeenAt,
      firstSeenAt: rec.firstSeenAt,
      lastEvent: rec.lastEvent,
      lastReason: rec.lastReason,
      targets: [...rec.targets]
    });
  }

  recentClients.sort((a, b) => {
    if (a.online !== b.online) return a.online ? -1 : 1;
    const ta = Date.parse(a.lastSeenAt || '') || 0;
    const tb = Date.parse(b.lastSeenAt || '') || 0;
    if (tb !== ta) return tb - ta;
    return a.key.localeCompare(b.key);
  });

  const devices = devicesRaw.map((d) => {
    if (d.error || !d.key) return d;
    const lock = lockoutByKey.get(d.key);
    const lastSeen = lastSeenByKey.get(d.key);
    return {
      ...d,
      online: liveKeys.has(d.key),
      locked: Boolean(lock && lock.locked),
      revoked: Boolean(lock && lock.revoked),
      lastSeenAt: lastSeen ? lastSeen.ts : null
    };
  });

  const blocked = lockoutRaw.map((b) => ({
    ...b,
    label: trustedByKey.has(b.key) ? trustedByKey.get(b.key).label : '',
    lastSeenAt: lastSeenByKey.has(b.key) ? lastSeenByKey.get(b.key).ts : null
  }));

  const history = historyRaw.map((h) => ({
    ...h,
    label: h.key && trustedByKey.has(h.key) ? trustedByKey.get(h.key).label : ''
  }));

  const configuredAuthMode = gateCfg && gateCfg.authMode === 'registry' ? 'registry' : 'password';
  const configuredVerificationMode = (gateCfg && gateCfg.verificationMode) || 'hybrid';
  const accessPolicy = configuredAuthMode === 'registry' ? 'approved-only' : 'password';
  const liveAuthMode = st && st.authMode ? st.authMode : null;
  const liveVerificationMode = st && st.verificationMode ? st.verificationMode : null;
  const liveAccessPolicy = liveAuthMode
    ? (liveAuthMode === 'registry' ? 'approved-only' : 'password')
    : null;

  const security = {
    configuredAuthMode,
    configuredVerificationMode,
    accessPolicy,
    liveAuthMode,
    liveVerificationMode,
    liveAccessPolicy,
    restartPending: Boolean(liveAuthMode && liveAuthMode !== configuredAuthMode)
  };

  const summary = {
    activeConnections: st ? Number(st.activeConnections) || 0 : 0,
    connectedClients: connected.length,
    trustedCount: devices.length,
    activeTrustedCount: devices.filter((d) => !d.error && d.active).length,
    blockedCount: blocked.filter((b) => b.locked || b.revoked).length,
    unapprovedRecentCount: recentClients.filter((c) => !c.trusted && !c.revoked && !c.locked).length,
    totalBlockedAttempts: st ? Number(st.blockedCount) || 0 : 0,
    totalIn: st && st.traffic ? Number(st.traffic.totalIn) || 0 : 0,
    totalOut: st && st.traffic ? Number(st.traffic.totalOut) || 0 : 0,
    uptimeMs: st ? Number(st.uptimeMs) || 0 : 0
  };

  return {
    ok: true,
    controlAvailable: ctrl.available,
    controlError: ctrl.available ? null : (ctrl.errorMessage || ctrl.errorCode || 'unavailable'),
    security,
    summary,
    connected,
    recentClients,
    devices,
    blocked,
    history
  };
}

module.exports = {
  isHex64,
  defaultLockoutStatePath,
  isControlUnavailableError,
  queryGateControlStatus,
  listLockoutStatuses,
  kickAndRevokeClient,
  unblockClient,
  unblockAllClients,
  readAuditHistory,
  buildClientSnapshot
};
