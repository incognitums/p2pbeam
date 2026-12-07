'use strict';

/**
 * File Share target configuration and loopback port verification for p2pbeam.
 * Only 127.0.0.1 targets on explicit allowlisted ports (1024..65535) are permitted.
 */

const net = require('node:net');
const http = require('node:http');
const { TARGET_RE } = require('./pairing');

const DEFAULT_PRESET_TARGETS = [
  {
    name: 'files',
    label: 'p2pbeam File Share',
    host: '127.0.0.1',
    port: 18894,
    clientPort: 18894,
    enabled: true,
    healthPath: '/health',
    authHint: 'Direct P2P File Share'
  }
];

function validateTargetEntry(entry) {
  if (!entry || typeof entry !== 'object') {
    throw new Error('target entry must be an object');
  }
  const name = String(entry.name || '').trim();
  if (!TARGET_RE.test(name)) {
    throw new Error(`invalid target name "${name}"`);
  }
  const host = entry.host === undefined ? '127.0.0.1' : String(entry.host).trim();
  if (host !== '127.0.0.1') {
    throw new Error(`target "${name}" host must be 127.0.0.1 (got "${host}")`);
  }
  const port = Number(entry.port);
  if (!Number.isInteger(port) || port < 1024 || port > 65535) {
    throw new Error(`target "${name}" port must be 1024..65535 (got "${entry.port}")`);
  }
  const clientPort = entry.clientPort === undefined ? port : Number(entry.clientPort);
  if (!Number.isInteger(clientPort) || clientPort < 1024 || clientPort > 65535) {
    throw new Error(`target "${name}" clientPort must be 1024..65535 (got "${entry.clientPort}")`);
  }

  return {
    name,
    label: String(entry.label || name).trim(),
    host: '127.0.0.1',
    port,
    clientPort,
    enabled: entry.enabled !== false,
    healthPath: entry.healthPath ? String(entry.healthPath) : null,
    authHint: entry.authHint ? String(entry.authHint) : ''
  };
}

function normalizeTargetList(list) {
  const source = Array.isArray(list) ? list : DEFAULT_PRESET_TARGETS;
  const out = [];
  const seen = new Set();
  for (const raw of source) {
    const item = validateTargetEntry(raw);
    if (seen.has(item.name)) continue;
    seen.add(item.name);
    out.push(item);
  }
  return out;
}

function buildP2pGateTargetsMap(targetList) {
  const normalized = normalizeTargetList(targetList);
  const targets = {};
  for (const item of normalized) {
    if (!item.enabled) continue;
    targets[item.name] = { host: '127.0.0.1', port: item.port, allow: null };
  }
  return targets;
}

function isTargetPortAllowed(targetList, port) {
  const num = Number(port);
  if (!Number.isInteger(num)) return false;
  return normalizeTargetList(targetList).some((t) => t.enabled && t.port === num);
}

function probeTcpPort(port, timeoutMs = 600) {
  return new Promise((resolve) => {
    const sock = net.connect({ host: '127.0.0.1', port: Number(port) }, () => {
      sock.destroy();
      resolve(true);
    });
    sock.setTimeout(timeoutMs, () => {
      sock.destroy();
      resolve(false);
    });
    sock.on('error', () => resolve(false));
  });
}

function probeHttpHealth(port, healthPath = '/health', timeoutMs = 1500) {
  return new Promise((resolve) => {
    const req = http.get({ host: '127.0.0.1', port: Number(port), path: healthPath, timeout: timeoutMs }, (res) => {
      let body = '';
      res.on('data', (c) => { body += c.toString(); });
      res.on('end', () => resolve({ ok: res.statusCode === 200, status: res.statusCode, body }));
    });
    req.on('timeout', () => {
      req.destroy();
      resolve({ ok: false, reason: 'timeout' });
    });
    req.on('error', (err) => resolve({ ok: false, reason: err.code || err.message }));
  });
}

async function probeTargetStatus(target) {
  const tcpUp = await probeTcpPort(target.port);
  let httpOk = null;
  if (tcpUp && target.healthPath) {
    const res = await probeHttpHealth(target.port, target.healthPath);
    httpOk = res.ok;
  }
  return {
    ...target,
    tcpUp,
    httpOk,
    reachable: tcpUp
  };
}

module.exports = {
  DEFAULT_PRESET_TARGETS,
  validateTargetEntry,
  normalizeTargetList,
  buildP2pGateTargetsMap,
  isTargetPortAllowed,
  probeTcpPort,
  probeHttpHealth,
  probeTargetStatus
};
