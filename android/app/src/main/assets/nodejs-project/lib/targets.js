'use strict';

/**
 * Target catalog and loopback port allowlist for p2pbeam.
 * Only 127.0.0.1 targets on explicit allowlisted ports are permitted.
 */

const net = require('node:net');
const http = require('node:http');
const { TARGET_RE } = require('./pairing');

const DEFAULT_PRESET_TARGETS = [
  {
    name: 'winhelm',
    label: 'WinHelm MCP',
    host: '127.0.0.1',
    port: 18790,
    clientPort: 18890,
    enabled: true,
    healthPath: '/health',
    authHint: 'Bearer token (~/.winhelm/auth-token)'
  },
  {
    name: 'lnwjud',
    label: 'LnwJud MCP Bridge',
    host: '127.0.0.1',
    port: 64465,
    clientPort: 18891,
    enabled: false,
    healthPath: null,
    authHint: 'None'
  },
  {
    name: 'browse',
    label: 'Browse MCP Bridge',
    host: '127.0.0.1',
    port: 19989,
    clientPort: 18892,
    enabled: false,
    healthPath: null,
    authHint: 'None'
  },
  {
    name: 'p2pbeam',
    label: 'p2pbeam Lite (6 tools)',
    host: '127.0.0.1',
    port: 8787,
    clientPort: 18893,
    enabled: false,
    healthPath: '/healthz',
    authHint: 'Optional token'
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

function probeHttpHealth(port, healthPath = '/healthz', timeoutMs = 1500) {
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
    req.on('error', (err) => {
      resolve({ ok: false, reason: err.code || err.message });
    });
  });
}

async function probeTargetStatus(target) {
  const tcpUp = await probeTcpPort(target.port);
  if (!tcpUp) return { ...target, reachable: false, health: null };
  if (!target.healthPath) return { ...target, reachable: true, health: null };
  const health = await probeHttpHealth(target.port, target.healthPath);
  return { ...target, reachable: true, health };
}

function readJsonSafe(filePath) {
  try {
    const fs = require('node:fs');
    return JSON.parse(fs.readFileSync(filePath, 'utf8'));
  } catch {
    return null;
  }
}

async function autoDetectTargets(currentTargets = []) {
  const os = require('node:os');
  const path = require('node:path');
  const list = normalizeTargetList(currentTargets);
  const byName = new Map(list.map((t) => [t.name, { ...t }]));
  const detected = [];

  // 1. Check WinHelm config / health on candidate ports
  const winhelmCfg = readJsonSafe(path.join(os.homedir(), '.winhelm', 'config.json'));
  const winhelmCandidates = [
    winhelmCfg && Number(winhelmCfg.port || winhelmCfg.listenPort),
    byName.get('winhelm') && byName.get('winhelm').port,
    18790
  ].filter((p, i, a) => Number.isInteger(p) && p >= 1024 && p <= 65535 && a.indexOf(p) === i);

  for (const p of winhelmCandidates) {
    const h = await probeHttpHealth(p, '/health', 900);
    if (h.ok && String(h.body || '').includes('winhelm')) {
      const existing = byName.get('winhelm') || {
        name: 'winhelm', label: 'WinHelm MCP', host: '127.0.0.1',
        port: p, clientPort: 18890, enabled: true, healthPath: '/health', authHint: 'Bearer token (~/.winhelm/auth-token)'
      };
      existing.port = p;
      byName.set('winhelm', existing);
      detected.push({ name: 'winhelm', port: p, source: 'health' });
      break;
    }
  }

  // 2. Check winhelm-console-gateway localBridges (lnwjud, browse, etc.) if present
  const gwCfg = readJsonSafe(path.join('D:\\mcp\\winhelm-console-gateway', 'config.json'));
  if (gwCfg && Array.isArray(gwCfg.localBridges)) {
    for (const b of gwCfg.localBridges) {
      if (!b || b.enabled === false || !TARGET_RE.test(String(b.name || ''))) continue;
      const bPort = Number(b.listenPort);
      if (!Number.isInteger(bPort) || bPort < 1024 || bPort > 65535) continue;
      if (await probeTcpPort(bPort, 500)) {
        const existing = byName.get(b.name) || {
          name: b.name, label: b.name + ' MCP Bridge', host: '127.0.0.1',
          port: bPort, clientPort: bPort === 64465 ? 18891 : bPort === 19989 ? 18892 : bPort,
          enabled: false, healthPath: null, authHint: 'None'
        };
        existing.port = bPort;
        byName.set(b.name, existing);
        detected.push({ name: b.name, port: bPort, source: 'localBridges' });
      }
    }
  }

  // 3. Check p2pbeam lite server
  const liteCfg = readJsonSafe(path.join(os.homedir(), '.p2pbeam', 'config.json'));
  const litePort = (liteCfg && Number(liteCfg.port)) || (byName.get('p2pbeam') && byName.get('p2pbeam').port) || 8787;
  const liteHealth = await probeHttpHealth(litePort, '/healthz', 800);
  if (liteHealth.ok) {
    const existing = byName.get('p2pbeam') || {
      name: 'p2pbeam', label: 'p2pbeam Lite (6 tools)', host: '127.0.0.1',
      port: litePort, clientPort: 18893, enabled: false, healthPath: '/healthz', authHint: 'Optional token'
    };
    existing.port = litePort;
    byName.set('p2pbeam', existing);
    detected.push({ name: 'p2pbeam', port: litePort, source: 'healthz' });
  }

  // 4. Fallback TCP probe for any remaining configured targets
  for (const item of byName.values()) {
    if (detected.some((d) => d.name === item.name)) continue;
    if (await probeTcpPort(item.port, 500)) {
      detected.push({ name: item.name, port: item.port, source: 'tcp' });
    }
  }

  return { targets: normalizeTargetList(Array.from(byName.values())), detected };
}

module.exports = {
  DEFAULT_PRESET_TARGETS,
  validateTargetEntry,
  normalizeTargetList,
  buildP2pGateTargetsMap,
  isTargetPortAllowed,
  probeTcpPort,
  probeHttpHealth,
  probeTargetStatus,
  autoDetectTargets
};
