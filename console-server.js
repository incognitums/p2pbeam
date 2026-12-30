#!/usr/bin/env node
'use strict';

/**
 * p2pbeam Server Console (Windows / Host side)
 * Loopback-only (127.0.0.1:18889) web console wrapping p2pgate + p2pbeam.
 */

const fs = require('node:fs');
const crypto = require('node:crypto');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const { spawn } = require('node:child_process');

const bridge = require('./lib/p2pgate-bridge');
const {
  encodePair,
  encodeCompactPair,
  decodePair,
  encryptPairBundle,
  encodeEncryptedPair,
  renderPairQrSvg,
  renderPairQrTerminal
} = require('./lib/pairing');
const {
  mountWebDav,
  unmountWebDav,
  unmountWebDavAsync,
  getRcloneMountSyncStatus,
  findFreeLoopbackPort,
  canMountLocally,
  getAirDriveCapabilities,
  unlockWindowsWebClientLimit,
  installWindowsRclone,
  installTransientSocketGuards
} = require('./lib/airdrive');
const {
  createLanDirectServer,
  probeLanDirect,
  createSmartLoopbackRouter,
  sanitizeProxyResponseHeaders,
  sanitizeForwardPath,
  isUsbTetheringIp,
  getLocalUsbIPv4s
} = require('./lib/lan-direct');
const {
  validateTargetEntry,
  buildP2pGateTargetsMap,
  probeTargetStatus
} = require('./lib/targets');
const { readTrustedDevices, approveDevice, revokeDevice } = require('./lib/devices');
const {
  buildClientSnapshot,
  kickAndRevokeClient,
  unblockClient,
  unblockAllClients,
  defaultLockoutStatePath
} = require('./lib/clients');
const { createFileShareServer } = require('./lib/fileshare');
const { createClientConsole } = require('./console-client');
const {
  createToken,
  readJsonBody,
  sendJson,
  sendHtml,
  guardApiRequest,
  isAllowedHost
} = require('./lib/http-ui');
const {
  defaultStateDir,
  writeJsonPrivate,
  appendLog,
  readRecentLogs,
  ensureServerState,
  rotateConnectionPassword,
  resetServerIdentity
} = require('./lib/state');

const MAX_LOG_LINES = 150;

function parseArgs(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (!a.startsWith('--')) continue;
    const raw = a.slice(2);
    const eq = raw.indexOf('=');
    if (eq >= 0) {
      out[raw.slice(0, eq)] = raw.slice(eq + 1);
      continue;
    }
    const next = argv[i + 1];
    if (!next || next.startsWith('--')) out[raw] = true;
    else { out[raw] = next; i++; }
  }
  return out;
}

function parseBoolFlag(val, fallback = false) {
  if (val === true || val === false) return val;
  if (val === undefined || val === null || val === '') return fallback;
  const low = String(val).trim().toLowerCase();
  if (low === '1' || low === 'true' || low === 'yes' || low === 'on') return true;
  if (low === '0' || low === 'false' || low === 'no' || low === 'off') return false;
  return fallback;
}

function isLoopbackHost(host) {
  const h = String(host || '').trim().toLowerCase();
  return !h || h === '127.0.0.1' || h === 'localhost' || h === '::1';
}

function parseAllowedHostsList(raw) {
  if (Array.isArray(raw)) {
    return raw.map((x) => String(x || '').trim()).filter(Boolean);
  }
  if (typeof raw === 'string') {
    return raw.split(',').map((x) => x.trim()).filter(Boolean);
  }
  return [];
}

function getPreferredLanHost(bindHost) {
  const h = String(bindHost || '').trim();
  if (!isLoopbackHost(h) && h !== '0.0.0.0' && h !== '::') return h;
  try {
    const nets = os.networkInterfaces();
    for (const entries of Object.values(nets)) {
      if (!Array.isArray(entries)) continue;
      for (const iface of entries) {
        if (iface && iface.family === 'IPv4' && !iface.internal && iface.address) {
          return iface.address;
        }
      }
    }
  } catch {}
  return '127.0.0.1';
}

function resolveConsoleToken({ token, allowRemote, stateDir }) {
  if (token !== undefined && token !== null && String(token).trim() !== '') {
    const t = String(token).trim();
    if (allowRemote && t.length < 8) {
      throw new Error('non-loopback console requires a token of at least 8 characters');
    }
    return t;
  }
  if (!allowRemote) {
    return createToken();
  }
  const tokenPath = path.join(stateDir, 'console-admin.token');
  try {
    if (fs.existsSync(tokenPath)) {
      const existing = fs.readFileSync(tokenPath, 'utf8').trim();
      if (existing.length >= 8) {
        if (process.platform !== 'win32') {
          try { fs.chmodSync(tokenPath, 0o600); } catch {}
        }
        return existing;
      }
    }
  } catch {}
  const generated = createToken();
  fs.mkdirSync(stateDir, { recursive: true });
  fs.writeFileSync(tokenPath, `${generated}\n`, { encoding: 'utf8', mode: 0o600 });
  if (process.platform !== 'win32') {
    try { fs.chmodSync(tokenPath, 0o600); } catch {}
  }
  return generated;
}

function ensurePosixPerms({ stateDir, state, controlSocketPath, controlTokenPath, lockoutStatePath }) {
  if (process.platform === 'win32') return;
  try { fs.chmodSync(stateDir, 0o700); } catch {}
  const dirs = new Set();
  if (state && state.trustedPath) dirs.add(path.dirname(state.trustedPath));
  if (controlSocketPath) {
    const sockDir = path.dirname(controlSocketPath);
    if (sockDir.startsWith(stateDir) || path.basename(sockDir) === '.p2pgate') {
      dirs.add(sockDir);
    }
  }
  for (const dir of dirs) {
    try {
      if (fs.existsSync(dir)) fs.chmodSync(dir, 0o700);
    } catch {}
  }
  const files = [
    path.join(stateDir, 'console-admin.token'),
    path.join(stateDir, 'console.runtime.json'),
    state && state.consoleCfgPath,
    state && state.gateCfgPath,
    state && state.trustedPath,
    controlTokenPath,
    lockoutStatePath
  ].filter(Boolean);
  for (const file of files) {
    try {
      if (fs.existsSync(file)) fs.chmodSync(file, 0o600);
    } catch {}
  }
}

function serverConsoleOptionsFromArgs(args = {}) {
  return {
    host: args.host !== undefined && args.host !== true ? String(args.host) : undefined,
    port: args.port !== undefined && args.port !== true ? Number(args.port) : undefined,
    token: args.token !== undefined && args.token !== true ? String(args.token) : undefined,
    stateDir: args['state-dir'] !== undefined && args['state-dir'] !== true ? String(args['state-dir']) : undefined,
    p2pgateBin: args.p2pgate !== undefined && args.p2pgate !== true ? String(args.p2pgate) : undefined,
    transport: args.transport !== undefined && args.transport !== true ? String(args.transport) : undefined,
    hostName: args.name !== undefined && args.name !== true ? String(args.name) : undefined,
    autoStart: args['auto-start'] !== undefined ? parseBoolFlag(args['auto-start'], true) : undefined,
    shareDir: args['share-dir'] !== undefined && args['share-dir'] !== true ? String(args['share-dir']) : undefined,
    accessMode: args['access-mode'] !== undefined && args['access-mode'] !== true ? String(args['access-mode']) : undefined,
    maxFileMb: args['max-file-mb'] !== undefined && args['max-file-mb'] !== true ? Number(args['max-file-mb']) : undefined,
    dailyQuotaMb: args['daily-quota-mb'] !== undefined && args['daily-quota-mb'] !== true ? Number(args['daily-quota-mb']) : undefined,
    fileSharePort: args['fileshare-port'] !== undefined && args['fileshare-port'] !== true ? Number(args['fileshare-port']) : undefined,
    filesOnly: args['files-only'] !== undefined ? parseBoolFlag(args['files-only'], true) : undefined,
    printPairing: args['print-pairing'] !== undefined ? parseBoolFlag(args['print-pairing'], true) : undefined,
    allowedHosts: args['allowed-hosts'] !== undefined && args['allowed-hosts'] !== true ? String(args['allowed-hosts']) : undefined
  };
}

function formatConsoleBanner(c, write = (s) => process.stdout.write(s + '\n')) {
  const modeLabel = c.allowRemote ? `LAN / Headless (${c.host}:${c.port})` : 'loopback only';
  write(`p2pbeam Server Console (${modeLabel})`);
  write(`  Name : ${c.hostName}`);
  write(`  UI   : ${c.url}`);
  if (c.allowRemote) {
    write(`  Token: ${c.token}`);
  }
  write(`  State: ${c.stateDir}`);
  if (c.printPairing) {
    const p = typeof c.getPairing === 'function' ? c.getPairing() : c.pairing;
    if (p && p.pairString) {
      write('');
      write('  Pairing Code (scan with p2pbeam app):');
      write(`  ${p.pairString}`);
      if (p.qrTerminal) {
        write('');
        write(p.qrTerminal);
      }
    }
  }
}

class ManagedProcess {
  constructor(name, onLine = null) {
    this.name = name;
    this.onLine = onLine;
    this.child = null;
    this.pid = null;
    this.startedAt = null;
    this.lastExit = null;
    this.logs = [];
  }

  pushLog(stream, chunk) {
    const lines = String(chunk).split(/\r?\n/).filter((l) => l.length > 0);
    for (const line of lines) {
      this.logs.push(`[${new Date().toISOString()}] [${stream}] ${line}`);
      if (this.logs.length > MAX_LOG_LINES) this.logs.shift();
      if (typeof this.onLine === 'function') this.onLine(stream, line);
    }
  }

  get running() {
    return this.child !== null && this.child.exitCode === null && !this.child.killed;
  }

  start(bin, args, opts = {}) {
    if (this.running) return false;
    const child = spawn(bin, args, {
      cwd: opts.cwd || process.cwd(),
      env: opts.env || process.env,
      stdio: ['ignore', 'pipe', 'pipe'],
      windowsHide: true
    });
    this.child = child;
    this.pid = child.pid;
    this.startedAt = new Date().toISOString();
    this.lastExit = null;
    child.stdout.on('data', (c) => this.pushLog('out', c));
    child.stderr.on('data', (c) => this.pushLog('err', c));
    child.on('exit', (code, signal) => {
      this.lastExit = { code, signal, at: new Date().toISOString() };
      this.pushLog('sys', `exited code=${code} signal=${signal}`);
      if (this.child === child) {
        this.child = null;
        this.pid = null;
      }
    });
    child.on('error', (err) => {
      this.pushLog('err', `spawn error: ${err.message}`);
    });
    return true;
  }

  stop() {
    if (!this.running || !this.child) return false;
    const child = this.child;
    if (process.platform === 'win32' && child.pid) {
      try {
        const taskkillBin = path.join(process.env.SystemRoot || 'C:\\Windows', 'System32', 'taskkill.exe');
        spawn(taskkillBin, ['/PID', String(child.pid), '/T', '/F'], { stdio: 'ignore', windowsHide: true });
      } catch {
        try { child.kill('SIGTERM'); } catch {}
      }
    } else {
      try { child.kill('SIGTERM'); } catch {}
    }
    return true;
  }

  status() {
    return {
      running: this.running,
      pid: this.pid,
      startedAt: this.startedAt,
      lastExit: this.lastExit
    };
  }
}

async function createServerConsole(options = {}) {
  const stateDir = path.resolve(options.stateDir || process.env.P2PBEAM_STATE_DIR || defaultStateDir());
  const host = String(options.host || process.env.P2PBEAM_CONSOLE_HOST || '127.0.0.1').trim() || '127.0.0.1';
  const allowRemote = options.allowRemote !== undefined ? Boolean(options.allowRemote) : !isLoopbackHost(host);
  const allowedHosts = parseAllowedHostsList(
    options.allowedHosts !== undefined ? options.allowedHosts : process.env.P2PBEAM_ALLOWED_HOSTS
  );
  const hostName = String(options.hostName || process.env.P2PBEAM_HOST_NAME || '').trim() || os.hostname();
  const autoStart = options.autoStart !== undefined
    ? Boolean(options.autoStart)
    : parseBoolFlag(process.env.P2PBEAM_AUTO_START, false);
  const autoStartGate = options.autoStartGate !== undefined ? Boolean(options.autoStartGate) : true;
  const filesOnly = options.filesOnly !== undefined
    ? Boolean(options.filesOnly)
    : parseBoolFlag(process.env.P2PBEAM_FILES_ONLY, false);
  const printPairing = options.printPairing !== undefined
    ? Boolean(options.printPairing)
    : parseBoolFlag(process.env.P2PBEAM_PRINT_PAIRING, false);
  const enableLanDirect = options.enableLanDirect !== undefined ? Boolean(options.enableLanDirect) : true;
  const allowLoopbackLanDirect = Boolean(options.allowLoopbackLanDirect);

  const explicitToken = options.token !== undefined
    ? options.token
    : (process.env.P2PBEAM_CONSOLE_TOKEN !== undefined && process.env.P2PBEAM_CONSOLE_TOKEN !== ''
        ? process.env.P2PBEAM_CONSOLE_TOKEN
        : undefined);
  const token = resolveConsoleToken({ token: explicitToken, allowRemote, stateDir });

  let state = await ensureServerState(stateDir);
  let port = options.port !== undefined
    ? Number(options.port)
    : (process.env.P2PBEAM_CONSOLE_PORT
        ? Number(process.env.P2PBEAM_CONSOLE_PORT)
        : Number(state.consoleCfg.consolePort || 18889));
  const openTickets = new Set();

  function issueOpenTicket() {
    const code = crypto.randomBytes(8).toString('base64url');
    openTickets.add(code);
    return code;
  }
  const initialTicket = issueOpenTicket();

  const controlSocketPath = options.controlSocketPath || process.env.P2PGATE_CONTROL_SOCKET || bridge.control.defaultControlSocketPath();
  const controlTokenPath = options.controlTokenPath || process.env.P2PGATE_CONTROL_TOKEN || bridge.control.defaultControlTokenPath();
  const lockoutStatePath = options.lockoutStatePath || process.env.P2PGATE_LOCKOUT_STATE || defaultLockoutStatePath();

  function getClientsSnapshot() {
    return buildClientSnapshot({
      trustedPath: state.trustedPath,
      auditPath: state.auditLogPath,
      lockoutStatePath,
      controlSocketPath,
      controlTokenPath,
      gateCfg: state.gateCfg
    });
  }

  const transport = bridge.resolveP2pGateTransport(options.transport);
  let gateStartupInfo = null;
  const gateProc = new ManagedProcess('p2pgate', (stream, line) => {
    appendLog(stateDir, `gate:${stream}`, line);
    if (stream === 'out' && String(line || '').trim().startsWith('{')) {
      try {
        const parsed = JSON.parse(String(line).trim());
        if (parsed && parsed.ok && parsed.transport) {
          gateStartupInfo = parsed;
        }
      } catch {}
    }
  });
  let fileShareHandle = null;
  let fileShareLanDirect = null;
  let peerClientPromise = null;
  let peerClientInstance = null;

  async function ensurePeerClient() {
    if (peerClientInstance) return peerClientInstance;
    if (!peerClientPromise) {
      peerClientPromise = createClientConsole({
        port: 0,
        stateDir: path.join(stateDir, 'peer-client'),
        transport,
        p2pgateBin: options.p2pgateBin,
        enableLanDirect,
        allowLoopbackLanDirect
      }).then((inst) => {
        peerClientInstance = inst;
        return inst;
      }).catch((err) => {
        peerClientPromise = null;
        throw err;
      });
    }
    return peerClientPromise;
  }

  function readRawBodyLimited(req, maxBytes = 256 * 1024) {
    return new Promise((resolve, reject) => {
      const chunks = [];
      let total = 0;
      req.on('data', (chunk) => {
        total += chunk.length;
        if (total > maxBytes) {
          req.destroy();
          reject(new Error('REQUEST_BODY_TOO_LARGE'));
          return;
        }
        chunks.push(chunk);
      });
      req.on('end', () => resolve(Buffer.concat(chunks)));
      req.on('error', reject);
    });
  }

  async function forwardPeerClientApi(req, res, targetPath, { requireLocal = false } = {}) {
    if (requireLocal && allowRemote) {
      sendJson(res, 403, { ok: false, error: 'LOCAL_ONLY' });
      return;
    }
    const pc = await ensurePeerClient();
    const bodyBuf = req.method === 'GET' || req.method === 'HEAD'
      ? null
      : await readRawBodyLimited(req, 256 * 1024);
    const headers = {
      authorization: 'Bearer ' + pc.token,
      connection: 'close'
    };
    if (bodyBuf && bodyBuf.length > 0) {
      headers['content-type'] = req.headers['content-type'] || 'application/json';
      headers['content-length'] = String(bodyBuf.length);
    }
    await new Promise((resolve) => {
      const proxyReq = http.request({
        hostname: '127.0.0.1',
        port: pc.port,
        path: targetPath,
        method: req.method,
        headers
      }, (proxyRes) => {
        const resChunks = [];
        proxyRes.on('data', (c) => resChunks.push(c));
        proxyRes.on('end', () => {
          const payload = Buffer.concat(resChunks);
          res.writeHead(proxyRes.statusCode || 502, {
            'content-type': proxyRes.headers['content-type'] || 'application/json; charset=utf-8',
            'cache-control': 'no-store'
          });
          res.end(payload);
          resolve();
        });
      });
      proxyReq.on('error', (err) => {
        if (!res.headersSent) {
          sendJson(res, 502, { ok: false, error: 'PEER_CLIENT_UNREACHABLE: ' + err.message });
        }
        resolve();
      });
      if (bodyBuf && bodyBuf.length > 0) {
        proxyReq.write(bodyBuf);
      }
      proxyReq.end();
    });
  }

  async function stopFileShareLanDirect() {
    if (fileShareLanDirect) {
      try { await fileShareLanDirect.close(); } catch {}
      fileShareLanDirect = null;
    }
  }

  const PEER_SHARE_TTL_MS = 180_000;
  const peerShares = new Map();
  const peerSessions = new Map();
  const peerViewTickets = new Map();
  const peerConnectPromises = new Map();
  const peerClientKeyPath = path.join(stateDir, 'server_peer_client_key.json');

  async function ensureServerPeerClientKey() {
    if (await bridge.keygen.clientKeyExists(peerClientKeyPath)) {
      const info = await bridge.keygen.inspectClientKey(peerClientKeyPath);
      return info.publicKeyHex || info.publicKey || null;
    }
    const gen = await bridge.keygen.generateClientKey(peerClientKeyPath);
    return gen.publicKeyHex || gen.publicKey || null;
  }

  function probePeerHttpHealth(localPort, timeoutMs = 4000) {
    return new Promise((resolve) => {
      const r = http.get({
        hostname: '127.0.0.1',
        port: localPort,
        path: '/health',
        timeout: timeoutMs,
        headers: { connection: 'close' }
      }, (res) => {
        res.resume();
        resolve(res.statusCode >= 200 && res.statusCode < 300);
      });
      r.on('error', () => resolve(false));
      r.on('timeout', () => { r.destroy(); resolve(false); });
    });
  }

  async function closePeerSession(rawKey) {
    const key = String(rawKey || '').trim().toLowerCase();
    const ps = peerSessions.get(key);
    if (!ps) return;
    peerSessions.delete(key);
    ps.closed = true;
    if (ps.viewTicket) peerViewTickets.delete(ps.viewTicket);
    if (ps.mount) {
      await unmountWebDavAsync(ps.mount);
      ps.mount = null;
    }
    if (ps.router) {
      try { await ps.router.close(); } catch {}
    }
    if (ps.p2pSession) {
      try { await ps.p2pSession.close(); } catch {}
    }
    if (ps.session && ps.session !== ps.p2pSession && ps.session !== ps.router) {
      try { await ps.session.close(); } catch {}
    }
  }

  async function closeAllPeerSessions() {
    const keys = Array.from(peerSessions.keys());
    for (const k of keys) {
      await closePeerSession(k);
    }
    peerShares.clear();
  }

  function pruneExpiredPeerShares() {
    const now = Date.now();
    for (const [k, ps] of peerShares.entries()) {
      if (now - ps.updatedAt > PEER_SHARE_TTL_MS) {
        peerShares.delete(k);
        closePeerSession(k).catch(() => {});
      }
    }
  }

  function formatPeerShareEntry(key) {
    const norm = String(key || '').trim().toLowerCase();
    const ps = peerShares.get(norm);
    if (!ps) return null;
    const active = peerSessions.get(norm);
    const advertisedLanHosts = (ps.lanDirect && Array.isArray(ps.lanDirect.hosts)) ? ps.lanDirect.hosts : [];
    const advertisedUsbHost = advertisedLanHosts.find((h) => isUsbTetheringIp(h)) || null;
    const activeLanHost = active ? (active.lanHost || null) : null;
    const isUsb = Boolean((activeLanHost && isUsbTetheringIp(activeLanHost)) || (!active && advertisedUsbHost));
    return {
      key: norm,
      available: true,
      shareLabel: ps.shareLabel || 'Phone Share',
      accessMode: ps.accessMode || 'readonly',
      hostName: ps.hostName || 'Peer',
      updatedAt: ps.updatedAt,
      tunnelActive: Boolean(active),
      localPort: active ? active.localPort : null,
      webUrl: active ? `/peer-view/${active.viewTicket}/` : null,
      directUrl: active ? `http://127.0.0.1:${active.localPort}/` : null,
      davUrl: active ? `http://127.0.0.1:${active.localPort}/dav/` : null,
      lanAvailable: advertisedLanHosts.length > 0,
      transport: active ? (active.transport || 'p2p') : null,
      lanHost: activeLanHost || advertisedUsbHost,
      usbDirect: isUsb,
      mounted: Boolean(active && active.mount),
      mountTarget: active && active.mount ? active.mount.target : null,
      mountMethod: active && active.mount ? active.mount.method : null,
      mountMode: active && active.mount ? (active.mount.mountMode || 'network') : null,
      mountCmd: `p2pbeam mount ${ps.pairCode}`
    };
  }

  async function attachMountSync(ps) {
    if (!ps || !ps.mounted) return ps;
    const active = peerSessions.get(ps.key);
    ps.mountSync = active && active.mount ? await getRcloneMountSyncStatus(active.mount) : null;
    return ps;
  }

  async function getEnrichedClientsSnapshot() {
    pruneExpiredPeerShares();
    const snap = await getClientsSnapshot();
    const seen = new Set();
    if (Array.isArray(snap.connected)) {
      for (const c of snap.connected) {
        const k = String(c.key || '').trim().toLowerCase();
        seen.add(k);
        const info = await attachMountSync(formatPeerShareEntry(k));
        if (info) c.peerShare = info;
      }
    }
    snap.peerShares = await Promise.all(
      Array.from(peerShares.keys()).map((k) => attachMountSync(formatPeerShareEntry(k)))
    );
    snap.peerShares = snap.peerShares.filter(Boolean);
    const capabilities = (canMountLocally() && !allowRemote)
      ? await getAirDriveCapabilities()
      : null;
    snap.airDrive = {
      canMountLocally: canMountLocally(),
      allowRemote,
      capabilities
    };
    return snap;
  }

  async function remountActivePeerDrives() {
    const remounted = [];
    for (const [key, ps] of peerSessions.entries()) {
      if (!ps || !ps.mount) continue;
      const oldTarget = ps.mount.target;
      const oldMountMode = ps.mount.mountMode || 'network';
      await unmountWebDavAsync(ps.mount);
      ps.mount = null;
      const mRes = await mountWebDav({
        localPort: ps.localPort,
        target: oldTarget,
        mountMode: oldMountMode,
        openExplorer: false,
        onExit: ({ child, target }) => {
          if (ps.mount && ps.mount.child === child) {
            ps.mount = null;
            appendLog(stateDir, 'airdrive', `mount exited on ${target} for peer key=${key.slice(0, 12)}`);
          }
        }
      });
      if (mRes.ok) {
        ps.mount = mRes;
        remounted.push({ key, target: mRes.target, method: mRes.method });
      }
    }
    return remounted;
  }

  function hasLanEndpointChanged(ps, lanAnn) {
    if (!ps || ps.transport !== 'lan-direct' || !lanAnn) return false;
    if (ps.lanToken && lanAnn.token && lanAnn.token !== ps.lanToken) return true;
    if (ps.lanPort && Number(lanAnn.port) > 0 && Number(lanAnn.port) !== ps.lanPort) return true;
    if (ps.lanHost && Array.isArray(lanAnn.hosts) && lanAnn.hosts.length > 0 && !lanAnn.hosts.includes(ps.lanHost)) {
      return true;
    }
    return false;
  }

  async function tryHotSwapPeerLan(ps, lanAnn, { clearOnFail = false } = {}) {
    if (!enableLanDirect || !ps || ps.closed || !ps.router || !lanAnn) return false;
    const probe = await probeLanDirect(lanAnn, {
      timeoutMs: 1500,
      allowLoopback: allowLoopbackLanDirect
    });
    if (!probe.ok) {
      if (clearOnFail && !ps.closed && ps.transport === 'lan-direct' && ps.router) {
        ps.router.clearLanDirect(new Error('LAN_ENDPOINT_UNREACHABLE'));
      }
      return false;
    }
    if (ps.closed || peerSessions.get(ps.key) !== ps) return false;
    ps.router.setLanDirect(probe);
    ps.transport = 'lan-direct';
    ps.lanHost = probe.host;
    ps.lanPort = probe.port;
    ps.lanToken = probe.token;
    appendLog(
      stateDir,
      'airdrive',
      `hot-swapped peer session key=${ps.key.slice(0, 12)} to LAN Direct host=${probe.host}:${probe.port}`
    );
    return true;
  }

  async function ensurePeerSession(rawKey) {
    const key = String(rawKey || '').trim().toLowerCase();
    pruneExpiredPeerShares();
    const ann = peerShares.get(key);
    if (!ann) {
      const err = new Error('PEER_SHARE_UNAVAILABLE');
      err.statusCode = 404;
      throw err;
    }
    if (peerConnectPromises.has(key)) {
      return peerConnectPromises.get(key);
    }
    const task = (async () => {
      const existing = peerSessions.get(key);
      if (existing && existing.pairCode === ann.pairCode) {
        const lanChanged = hasLanEndpointChanged(existing, ann.lanDirect);
        if (lanChanged && existing.router) {
          await tryHotSwapPeerLan(existing, ann.lanDirect, { clearOnFail: true });
        }
        if (await probePeerHttpHealth(existing.localPort, 3000)) {
          return existing;
        }
      }
      if (existing) {
        await closePeerSession(key);
      }

      const viewTicket = crypto.randomBytes(12).toString('hex');
      const entry = {
        key,
        pairCode: ann.pairCode,
        lanToken: null,
        lanPort: null,
        localPort: 0,
        p2pPort: null,
        p2pSession: null,
        router: null,
        session: null,
        viewTicket,
        mount: null,
        transport: 'p2p',
        lanHost: null,
        closed: false,
        createdAt: Date.now()
      };

      const resetPeerP2pSession = () => {
        const old = entry.p2pSession;
        entry.p2pSession = null;
        entry.p2pPort = null;
        if (entry.router) entry.router.setP2pPort(null);
        if (old) {
          Promise.resolve().then(() => old.close()).catch(() => {});
        }
      };

      const ensurePeerP2pPort = async () => {
        if (entry.closed) throw new Error('PEER_SESSION_CLOSED');
        if (entry.p2pPort && entry.p2pSession) return entry.p2pPort;
        const pair = decodePair(entry.pairCode);
        const p2pPort = await findFreeLoopbackPort();
        await ensureServerPeerClientKey();
        const cfg = bridge.quickstart.createClientPasswordConfig({
          masterSecret: pair.masterSecret,
          clientKeyPath: peerClientKeyPath,
          localPort: p2pPort
        });
        cfg.target = pair.target || 'files';

        const p2pSess = await bridge.client.startClient(cfg, {
          target: cfg.target,
          credential: pair.password || undefined,
          mux: true,
          log: (line) => {
            const text = String(line || '');
            if (/^(AUTH |TUNNEL |ERROR |REJECT|DENIED|REVOKED|LOCKED)/i.test(text)) {
              appendLog(stateDir, `peer:${key.slice(0, 8)}`, text);
            }
          }
        });

        let ready = false;
        for (let i = 0; i < 12; i++) {
          if (entry.closed) break;
          if (await probePeerHttpHealth(p2pPort, 4000)) {
            ready = true;
            break;
          }
          await new Promise((r) => setTimeout(r, 300));
        }
        if (!ready || entry.closed) {
          try { await p2pSess.close(); } catch {}
          throw new Error(entry.closed ? 'PEER_SESSION_CLOSED' : 'PEER_TUNNEL_TIMEOUT');
        }
        entry.p2pSession = p2pSess;
        entry.p2pPort = p2pPort;
        return p2pPort;
      };

      const lanProbe = (enableLanDirect && ann.lanDirect)
        ? await probeLanDirect(ann.lanDirect, {
            timeoutMs: 1500,
            allowLoopback: allowLoopbackLanDirect
          })
        : { ok: false };

      let initialP2pPort = null;
      if (!lanProbe.ok) {
        initialP2pPort = await ensurePeerP2pPort();
      }

      const router = await createSmartLoopbackRouter({
        p2pPort: initialP2pPort,
        ensureP2pPort: ensurePeerP2pPort,
        onFallback: () => {
          entry.transport = 'p2p';
          entry.lanHost = null;
          entry.lanPort = null;
          entry.lanToken = null;
          appendLog(stateDir, 'airdrive', `peer ${key.slice(0, 12)} LAN Direct dropped -> falling back to P2P`);
        },
        onP2pError: (err) => {
          resetPeerP2pSession();
          appendLog(stateDir, 'airdrive', `peer ${key.slice(0, 12)} P2P upstream error (${(err && err.message) || err}) -> resetting P2P tunnel`);
        }
      });

      entry.router = router;
      entry.session = router;
      entry.localPort = router.localPort;
      if (lanProbe.ok) {
        router.setLanDirect(lanProbe);
        entry.transport = 'lan-direct';
        entry.lanHost = lanProbe.host;
        entry.lanPort = lanProbe.port;
        entry.lanToken = lanProbe.token;
      }

      peerSessions.set(key, entry);
      peerViewTickets.set(viewTicket, key);
      appendLog(
        stateDir,
        'airdrive',
        entry.transport === 'lan-direct'
          ? `opened peer session key=${key.slice(0, 12)} port=${entry.localPort} transport=lan-direct host=${entry.lanHost}`
          : `opened peer session key=${key.slice(0, 12)} port=${entry.localPort}`
      );
      return entry;
    })();
    peerConnectPromises.set(key, task);
    try {
      return await task;
    } finally {
      peerConnectPromises.delete(key);
    }
  }
  if (!state.consoleCfg.fileShare) {
    state.consoleCfg.fileShare = {
      port: 18894,
      shareDir: path.join(os.homedir(), 'beam-share'),
      inboxDir: path.join(os.homedir(), 'beam-share'),
      inboxEnabled: false,
      accessMode: 'upload',
      maxFileMb: 4096,
      dailyQuotaMb: 20480
    };
  }
  const overrideShareDir = options.shareDir || process.env.P2PBEAM_SHARE_DIR;
  const overrideAccessMode = options.accessMode || process.env.P2PBEAM_ACCESS_MODE;
  const overrideMaxFileMb = options.maxFileMb !== undefined ? options.maxFileMb : process.env.P2PBEAM_MAX_FILE_MB;
  const overrideDailyQuotaMb = options.dailyQuotaMb !== undefined ? options.dailyQuotaMb : process.env.P2PBEAM_DAILY_QUOTA_MB;
  const overrideFsPort = options.fileSharePort !== undefined ? options.fileSharePort : process.env.P2PBEAM_FILESHARE_PORT;
  if (overrideShareDir) {
    const resolvedShare = path.resolve(String(overrideShareDir));
    state.consoleCfg.fileShare.shareDir = resolvedShare;
    state.consoleCfg.fileShare.inboxDir = resolvedShare;
  }
  if (overrideAccessMode === 'readonly' || overrideAccessMode === 'upload' || overrideAccessMode === 'full') {
    state.consoleCfg.fileShare.accessMode = overrideAccessMode;
    state.consoleCfg.fileShare.inboxEnabled = overrideAccessMode !== 'readonly';
  }
  if (overrideMaxFileMb !== undefined && overrideMaxFileMb !== '') {
    state.consoleCfg.fileShare.maxFileMb = Math.max(0, Number(overrideMaxFileMb));
  }
  if (overrideDailyQuotaMb !== undefined && overrideDailyQuotaMb !== '') {
    state.consoleCfg.fileShare.dailyQuotaMb = Math.max(0, Number(overrideDailyQuotaMb));
  }
  if (overrideFsPort !== undefined && overrideFsPort !== '') {
    state.consoleCfg.fileShare.port = Number(overrideFsPort);
  }
  const htmlPath = path.join(__dirname, 'ui', 'server-console.html');

  function syncGateConfig() {
    const fTarget = state.consoleCfg.targets.find((t) => t.name === 'files') || validateTargetEntry({
      name: 'files',
      label: 'p2pbeam File Share',
      host: '127.0.0.1',
      port: Number(state.consoleCfg.fileShare.port || 18894),
      clientPort: Number(state.consoleCfg.fileShare.port || 18894),
      enabled: true,
      healthPath: '/health',
      authHint: 'Direct P2P File Share'
    });
    fTarget.enabled = true;
    state.consoleCfg.targets = [fTarget];
    const targetsMap = buildP2pGateTargetsMap(state.consoleCfg.targets);
    state.gateCfg.targets = targetsMap;
    state.gateCfg.defaultTarget = 'files';
    state.gateCfg.targetPort = fTarget.port;
    writeJsonPrivate(state.consoleCfgPath, state.consoleCfg);
    writeJsonPrivate(state.gateCfgPath, state.gateCfg);
  }
  syncGateConfig();
  ensurePosixPerms({ stateDir, state, controlSocketPath, controlTokenPath, lockoutStatePath });

  async function startFileShare(overrides = {}) {
    const nextShareDir = overrides.shareDir ? path.resolve(String(overrides.shareDir)) : state.consoleCfg.fileShare.shareDir;
    const curMode = state.consoleCfg.fileShare.accessMode || (state.consoleCfg.fileShare.inboxEnabled ? 'upload' : 'readonly');
    const nextAccessMode = (overrides.accessMode === 'readonly' || overrides.accessMode === 'upload' || overrides.accessMode === 'full')
      ? overrides.accessMode
      : (overrides.inboxEnabled !== undefined
          ? (overrides.inboxEnabled ? (curMode === 'full' ? 'full' : 'upload') : 'readonly')
          : curMode);
    const fsCfg = Object.assign({}, state.consoleCfg.fileShare, {
      shareDir: nextShareDir,
      inboxDir: overrides.inboxDir ? path.resolve(String(overrides.inboxDir)) : nextShareDir,
      accessMode: nextAccessMode,
      inboxEnabled: nextAccessMode !== 'readonly',
      maxFileMb: overrides.maxFileMb !== undefined ? Math.max(0, Number(overrides.maxFileMb)) : state.consoleCfg.fileShare.maxFileMb,
      dailyQuotaMb: overrides.dailyQuotaMb !== undefined ? Math.max(0, Number(overrides.dailyQuotaMb)) : state.consoleCfg.fileShare.dailyQuotaMb,
      port: overrides.port !== undefined && overrides.port !== '' ? Number(overrides.port) : state.consoleCfg.fileShare.port
    });
    state.consoleCfg.fileShare = fsCfg;
    await stopFileShareLanDirect();
    if (fileShareHandle) {
      await fileShareHandle.close();
      fileShareHandle = null;
    }
    fileShareHandle = await createFileShareServer({
      port: fsCfg.port,
      shareDir: fsCfg.shareDir,
      inboxDir: fsCfg.inboxDir,
      inboxEnabled: fsCfg.inboxEnabled,
      accessMode: fsCfg.accessMode,
      maxFileBytes: (fsCfg.maxFileMb !== undefined ? Number(fsCfg.maxFileMb) : 4096) * 1024 * 1024,
      dailyQuotaBytes: (fsCfg.dailyQuotaMb !== undefined ? Number(fsCfg.dailyQuotaMb) : 20480) * 1024 * 1024,
      allowLoopbackLanDirect,
      getLanDirect: () => (fileShareLanDirect ? fileShareLanDirect.getAnnouncement({ includeLoopback: allowLoopbackLanDirect }) : null),
      resolveDeviceLabel: (deviceKey, fallbackName) => {
        const k = String(deviceKey || '').trim().toLowerCase();
        if (k) {
          const entry = readTrustedDevices(state.trustedPath).find(
            (d) => !d.error && String(d.key || '').trim().toLowerCase() === k && String(d.label || '').trim()
          );
          if (entry) return String(entry.label).trim();
        }
        return String(fallbackName || '').trim();
      },
      onTransfer: (ev) => gateProc.pushLog('fileshare', `${ev.action} ${ev.path} (${ev.size} B)`),
      onPeerShare: async (ev) => {
        const key = String(ev.publicKeyHex || '').trim().toLowerCase();
        if (!ev.active) {
          peerShares.delete(key);
          await closePeerSession(key);
          appendLog(stateDir, 'airdrive', `peer share stopped key=${key.slice(0, 12)}`);
          return;
        }
        decodePair(ev.pairCode);
        const existingSession = peerSessions.get(key);
        const lanChanged = hasLanEndpointChanged(existingSession, ev.lanDirect);
        if (existingSession && existingSession.pairCode !== ev.pairCode) {
          await closePeerSession(key);
        } else if (existingSession && enableLanDirect && ev.lanDirect && (lanChanged || existingSession.transport !== 'lan-direct')) {
          tryHotSwapPeerLan(existingSession, ev.lanDirect, { clearOnFail: lanChanged }).catch(() => {});
        } else if (existingSession && existingSession.transport === 'lan-direct' && !ev.lanDirect && existingSession.router) {
          existingSession.router.clearLanDirect(new Error('LAN_DIRECT_WITHDRAWN'));
        }
        peerShares.set(key, {
          key,
          pairCode: ev.pairCode,
          shareLabel: ev.shareLabel || 'Phone Share',
          accessMode: ev.accessMode || 'readonly',
          hostName: ev.hostName || 'Peer',
          lanDirect: ev.lanDirect || null,
          updatedAt: Date.now()
        });
      }
    });
    if (enableLanDirect) {
      try {
        fileShareLanDirect = await createLanDirectServer({
          targetPort: fileShareHandle.port,
          allowLoopback: allowLoopbackLanDirect
        });
        appendLog(stateDir, 'lan', `File Share LAN Direct TLS listening on :${fileShareLanDirect.port}`);
      } catch (err) {
        appendLog(stateDir, 'lan', `LAN Direct disabled: ${(err && err.message) || err}`);
      }
    }
    const fEntry = validateTargetEntry({
      name: 'files',
      label: 'p2pbeam File Share',
      host: '127.0.0.1',
      port: fileShareHandle.port,
      clientPort: fileShareHandle.port,
      enabled: true,
      healthPath: '/health',
      authHint: 'Two-way File Share'
    });
    const idx = state.consoleCfg.targets.findIndex((t) => t.name === 'files');
    if (idx >= 0) state.consoleCfg.targets[idx] = fEntry;
    else state.consoleCfg.targets.push(fEntry);
    syncGateConfig();
    return { running: true, port: fileShareHandle.port, restartRecommended: gateProc.running };
  }

  function generatePairingBundle(opts = {}) {
    const enabledTargets = state.consoleCfg.targets.filter((t) => t.enabled);
    const selectedNames = Array.isArray(opts.targets) && opts.targets.length > 0
      ? opts.targets.map(String)
      : enabledTargets.map((t) => t.name);
    const chosen = enabledTargets.filter((t) => selectedNames.includes(t.name));
    if (chosen.length === 0) return null;

    const payload = {
      masterSecret: state.gateCfg.masterSecret,
      password: opts.includePassword === false ? undefined : (state.consoleCfg.connectionPassword || undefined),
      target: chosen[0].name,
      localPort: chosen[0].clientPort,
      targets: chosen.map((t) => ({ name: t.name, localPort: t.clientPort })),
      name: hostName,
      transport: transport !== 'hyperdht' ? transport : undefined,
      irohEndpointId: (gateStartupInfo && gateStartupInfo.irohEndpointId) || undefined,
      irohDirectAddr: (gateStartupInfo && gateStartupInfo.irohDirectAddr) || undefined
    };

    const compactString = encodeCompactPair(payload);
    const legacyPairString = encodePair(payload);
    const pairString = (opts.compact && transport === 'hyperdht') ? compactString : legacyPairString;
    const qrSvg = renderPairQrSvg(pairString, { margin: 2 });
    const qrTerminal = opts.includeTerminalQr ? renderPairQrTerminal(pairString) : undefined;
    let encryptedBundle = null;
    let encryptedString = null;

    if (opts.passphrase && String(opts.passphrase).trim().length > 0) {
      encryptedBundle = encryptPairBundle(pairString, String(opts.passphrase));
      encryptedString = encodeEncryptedPair(pairString, String(opts.passphrase));
    }

    return {
      pairString,
      compactString,
      qrSvg,
      qrTerminal,
      encryptedBundle,
      encryptedString,
      targets: payload.targets,
      name: hostName
    };
  }

  async function startGate() {
    if (!fileShareHandle) {
      await startFileShare();
    }
    syncGateConfig();
    gateStartupInfo = null;
    const cmd = bridge.resolveP2pGateCommand(options.p2pgateBin, { transport });
    const transportArgs = bridge.buildGateTransportArgs({ transport });
    return gateProc.start(cmd.bin, cmd.prefix.concat(['server', '--config', state.gateCfgPath], transportArgs), {
      cwd: __dirname
    });
  }

  const httpGuardOpts = { allowRemote, allowedHosts };

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url || '/', `http://127.0.0.1:${port}`);
    const pathname = url.pathname;

    if (req.method === 'GET' && pathname === '/healthz') {
      sendJson(res, 200, {
        ok: true,
        service: 'p2pbeam-console',
        host: hostName,
        port,
        gateRunning: gateProc.running,
        fileShareRunning: Boolean(fileShareHandle)
      });
      return;
    }

    if (req.method === 'GET' && pathname === '/') {
      if (!isAllowedHost(req, port, httpGuardOpts)) {
        res.writeHead(403, { 'content-type': 'text/plain' });
        res.end('Forbidden Host');
        return;
      }
      sendHtml(res, fs.readFileSync(htmlPath, 'utf8'));
      return;
    }

    if (req.method === 'GET' && pathname === '/open') {
      if (!isAllowedHost(req, port, httpGuardOpts)) {
        res.writeHead(403, { 'content-type': 'text/plain' });
        res.end('Forbidden Host');
        return;
      }
      const code = url.searchParams.get('code') || '';
      if (!openTickets.has(code)) {
        sendHtml(res, '<!doctype html><meta charset="utf-8"><body style="font-family:system-ui;background:#0b1220;color:#e8eefc;padding:2rem"><h2>Launch ticket expired</h2><p>Re-open from the p2pbeam Tray icon.</p></body>');
        return;
      }
      openTickets.delete(code);
      sendHtml(res, `<!doctype html><meta charset="utf-8"><script>sessionStorage.setItem('p2pbeam.server.token',${JSON.stringify(token)});location.replace('/');</script>`);
      return;
    }

    const pvMatch = pathname.match(/^\/peer-view\/([0-9a-f]{24})(\/.*)?$/);
    if (pvMatch) {
      if (!isAllowedHost(req, port, httpGuardOpts)) {
        res.writeHead(403, { 'content-type': 'text/plain' });
        res.end('Forbidden Host');
        return;
      }
      const ticket = pvMatch[1];
      const key = peerViewTickets.get(ticket);
      const ps = key ? peerSessions.get(key) : null;
      if (!ps) {
        res.writeHead(404, { 'content-type': 'text/html; charset=utf-8' });
        res.end('<!doctype html><meta charset="utf-8"><body style="font-family:system-ui;background:#0b1220;color:#e8eefc;padding:2rem"><h2>Peer Web View closed</h2><p>The connected device stopped sharing or disconnected.</p></body>');
        return;
      }
      if (!pvMatch[2]) {
        res.writeHead(302, { Location: `/peer-view/${ticket}/${url.search || ''}` });
        res.end();
        return;
      }
      const subPath = pvMatch[2];
      if (!['GET', 'HEAD', 'POST'].includes(req.method)) {
        res.writeHead(405, { 'content-type': 'text/plain' });
        res.end('Method Not Allowed');
        return;
      }
      const allowedSub = subPath === '/' || subPath === '/health' || /^\/api\/(list|download|download-zip|upload|mkdir|rename|delete|logs)$/.test(subPath);
      if (!allowedSub) {
        res.writeHead(404, { 'content-type': 'text/plain' });
        res.end('Not Found');
        return;
      }
      const forwardHeaders = {};
      for (const [hk, hv] of Object.entries(req.headers)) {
        const low = hk.toLowerCase();
        if (['host', 'connection', 'keep-alive', 'transfer-encoding', 'upgrade', 'cookie', 'authorization', 'x-p2pbeam-token', 'origin', 'referer'].includes(low)) {
          continue;
        }
        forwardHeaders[hk] = hv;
      }
      const safeProxyPath = sanitizeForwardPath(subPath + (url.search || ''));
      if (!safeProxyPath) {
        sendJson(res, 400, { ok: false, error: 'INVALID_REQUEST_PATH' });
        return;
      }
      forwardHeaders.host = `127.0.0.1:${ps.localPort}`;
      const proxyReq = http.request({
        hostname: '127.0.0.1',
        port: ps.localPort,
        path: safeProxyPath,
        method: req.method,
        headers: forwardHeaders
      }, (proxyRes) => {
        const outHeaders = sanitizeProxyResponseHeaders(proxyRes.headers);
        res.writeHead(proxyRes.statusCode || 502, outHeaders);
        proxyRes.pipe(res);
      });
      proxyReq.on('error', (err) => {
        if (!res.headersSent) {
          res.writeHead(502, { 'content-type': 'text/plain' });
          res.end('Peer tunnel unreachable: ' + err.message);
        } else {
          res.destroy();
        }
      });
      req.on('aborted', () => proxyReq.destroy());
      req.pipe(proxyReq);
      return;
    }

    if (!pathname.startsWith('/api/')) {
      if (req.method === 'GET' && pathname === '/api/peer-client/status') {
        await forwardPeerClientApi(req, res, '/api/status');
        return;
      }

      if (req.method === 'POST' && pathname === '/api/peer-client/preview') {
        await forwardPeerClientApi(req, res, '/api/preview');
        return;
      }

      if (req.method === 'POST' && pathname === '/api/peer-client/connect') {
        await forwardPeerClientApi(req, res, '/api/connect');
        return;
      }

      if (req.method === 'POST' && pathname === '/api/peer-client/disconnect') {
        await forwardPeerClientApi(req, res, '/api/disconnect');
        return;
      }

      if (req.method === 'POST' && pathname === '/api/peer-client/identity/reset') {
        await forwardPeerClientApi(req, res, '/api/identity/reset');
        return;
      }

      if (req.method === 'POST' && pathname === '/api/peer-client/airdrive/mount') {
        await forwardPeerClientApi(req, res, '/api/airdrive/mount', { requireLocal: true });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/peer-client/airdrive/unmount') {
        await forwardPeerClientApi(req, res, '/api/airdrive/unmount', { requireLocal: true });
        return;
      }

      sendJson(res, 404, { ok: false, error: 'NOT_FOUND' });
      return;
    }

    if (!guardApiRequest(req, res, port, token, httpGuardOpts)) return;

    try {
      if (req.method === 'GET' && pathname === '/api/status') {
        const [targets, clientsSnap] = await Promise.all([
          Promise.all(state.consoleCfg.targets.map((t) => probeTargetStatus(t))),
          getClientsSnapshot().catch(() => null)
        ]);
        const devices = clientsSnap ? clientsSnap.devices : readTrustedDevices(state.trustedPath);
        const usbHosts = getLocalUsbIPv4s();
        sendJson(res, 200, {
          ok: true,
          hostname: hostName,
          bindHost: host,
          allowRemote,
          filesOnly: true,
          stateDir,
          transport,
          usbDirect: {
            available: usbHosts.length > 0,
            hosts: usbHosts
          },
          iroh: gateStartupInfo ? {
            endpointId: gateStartupInfo.irohEndpointId || null,
            directAddr: gateStartupInfo.irohDirectAddr || null
          } : null,
          gate: gateProc.status(),
          fileShare: {
            running: Boolean(fileShareHandle),
            ...state.consoleCfg.fileShare
          },
          targets,
          devices,
          clientsSummary: clientsSnap ? { ...clientsSnap.summary, controlAvailable: clientsSnap.controlAvailable } : null,
          security: clientsSnap ? clientsSnap.security : {
            configuredAuthMode: state.gateCfg.authMode === 'registry' ? 'registry' : 'password',
            configuredVerificationMode: state.gateCfg.verificationMode || 'hybrid',
            accessPolicy: state.gateCfg.authMode === 'registry' ? 'approved-only' : 'password',
            liveAuthMode: null,
            liveVerificationMode: null,
            liveAccessPolicy: null,
            restartPending: false
          },
          hasConnectionPassword: Boolean(state.consoleCfg.connectionPassword),
          masterKeyHint: state.gateCfg && state.gateCfg.masterSecret
            ? `${String(state.gateCfg.masterSecret).slice(0, 8)}…${String(state.gateCfg.masterSecret).slice(-6)}`
            : null
        });
        return;
      }

      if (req.method === 'GET' && pathname === '/api/logs') {
        sendJson(res, 200, {
          ok: true,
          gate: gateProc.logs,
          persisted: readRecentLogs(stateDir, 120)
        });
        return;
      }

      if (req.method === 'GET' && pathname === '/api/clients') {
        sendJson(res, 200, await getEnrichedClientsSnapshot());
        return;
      }

      if (req.method === 'POST' && pathname === '/api/clients/peer/open') {
        const body = await readJsonBody(req);
        const key = String(body.key || '').trim().toLowerCase();
        const ps = await ensurePeerSession(key);
        sendJson(res, 200, {
          ok: true,
          key,
          webUrl: `/peer-view/${ps.viewTicket}/`,
          directUrl: `http://127.0.0.1:${ps.localPort}/`,
          davUrl: `http://127.0.0.1:${ps.localPort}/dav/`,
          localPort: ps.localPort,
          transport: ps.transport || 'p2p',
          lanHost: ps.lanHost || null
        });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/clients/peer/mount') {
        const body = await readJsonBody(req);
        const key = String(body.key || '').trim().toLowerCase();
        const ps = await ensurePeerSession(key);
        if (ps.mount && !body.dryRun) {
          sendJson(res, 200, {
            ok: true,
            alreadyMounted: true,
            key,
            target: ps.mount.target,
            method: ps.mount.method,
            mountMode: ps.mount.mountMode || 'network',
            transport: ps.transport || 'p2p',
            lanHost: ps.lanHost || null,
            davUrl: ps.mount.davUrl,
            webUrl: `/peer-view/${ps.viewTicket}/`
          });
          return;
        }
        const mRes = await mountWebDav({
          localPort: ps.localPort,
          target: body.target || undefined,
          mountMode: body.mountMode || undefined,
          openExplorer: body.openExplorer !== false,
          dryRun: Boolean(body.dryRun),
          onExit: ({ child, target }) => {
            if (ps.mount && ps.mount.child === child) {
              ps.mount = null;
              appendLog(stateDir, 'airdrive', `mount exited unexpectedly on ${target} for peer key=${key.slice(0, 12)}`);
            }
          }
        });
        if (!mRes.ok) {
          sendJson(res, 400, {
            ok: false,
            error: mRes.error || 'MOUNT_FAILED',
            hint: mRes.hint || null,
            davUrl: mRes.davUrl || `http://127.0.0.1:${ps.localPort}/dav/`
          });
          return;
        }
        if (!body.dryRun) {
          ps.mount = mRes;
          appendLog(stateDir, 'airdrive', `mounted peer key=${key.slice(0, 12)} on ${mRes.target} (${mRes.mountMode || 'network'})`);
        }
        sendJson(res, 200, {
          ok: true,
          key,
          target: mRes.target,
          method: mRes.method,
          mountMode: mRes.mountMode || 'network',
          transport: ps.transport || 'p2p',
          lanHost: ps.lanHost || null,
          davUrl: mRes.davUrl,
          webUrl: `/peer-view/${ps.viewTicket}/`,
          dryRun: Boolean(body.dryRun)
        });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/clients/peer/unmount') {
        const body = await readJsonBody(req);
        const key = String(body.key || '').trim().toLowerCase();
        const ps = peerSessions.get(key);
        if (ps && ps.mount) {
          await unmountWebDavAsync(ps.mount);
          ps.mount = null;
          appendLog(stateDir, 'airdrive', `unmounted peer key=${key.slice(0, 12)}`);
        }
        if (body.closeTunnel === true) {
          await closePeerSession(key);
        }
        sendJson(res, 200, { ok: true, key });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/clients/peer/close') {
        const body = await readJsonBody(req);
        const key = String(body.key || '').trim().toLowerCase();
        await closePeerSession(key);
        sendJson(res, 200, { ok: true, key });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/airdrive/unlock-limit') {
        if (allowRemote) {
          sendJson(res, 403, { ok: false, error: 'LOCAL_ONLY' });
          return;
        }
        const body = await readJsonBody(req);
        const dryRun = Boolean(body.dryRun);
        const r = await unlockWindowsWebClientLimit({ dryRun });
        if (!r.ok) {
          sendJson(res, r.cancelled ? 400 : 500, r);
          return;
        }
        const remounted = dryRun ? [] : await remountActivePeerDrives();
        if (!dryRun) {
          appendLog(stateDir, 'airdrive', 'unlocked Windows WebClient limit to 4 GB');
        }
        sendJson(res, 200, { ...r, remounted });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/airdrive/install-rclone') {
        if (allowRemote) {
          sendJson(res, 403, { ok: false, error: 'LOCAL_ONLY' });
          return;
        }
        const body = await readJsonBody(req);
        const dryRun = Boolean(body.dryRun);
        const r = await installWindowsRclone({ dryRun });
        if (!r.ok) {
          sendJson(res, 500, r);
          return;
        }
        const remounted = (!dryRun && r.status && r.status.rcloneReady)
          ? await remountActivePeerDrives()
          : [];
        if (!dryRun) {
          appendLog(stateDir, 'airdrive', `installed managed rclone at ${r.rclonePath}`);
        }
        sendJson(res, 200, { ...r, remounted });
        return;
      }

      if (req.method === 'GET' && pathname === '/api/clipboard') {
        if (!fileShareHandle || typeof fileShareHandle.getClipboard !== 'function') {
          sendJson(res, 200, { ok: true, latest: null, items: [] });
          return;
        }
        const device = url.searchParams.get('device') || '';
        sendJson(res, 200, { ok: true, ...fileShareHandle.getClipboard(device) });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/clipboard') {
        if (!fileShareHandle || typeof fileShareHandle.setClipboard !== 'function') {
          sendJson(res, 503, { ok: false, error: 'FILE_SHARE_STOPPED' });
          return;
        }
        const body = await readJsonBody(req);
        const text = typeof body.text === 'string' ? body.text : '';
        if (!text.trim()) {
          sendJson(res, 400, { ok: false, error: 'EMPTY_TEXT' });
          return;
        }
        if (text.length > 65536) {
          sendJson(res, 413, { ok: false, error: 'TEXT_TOO_LARGE' });
          return;
        }
        const sender = typeof body.sender === 'string' && body.sender.trim()
          ? body.sender.trim().slice(0, 64)
          : os.hostname();
        const target = typeof body.target === 'string' ? body.target : '';
        const resClip = fileShareHandle.setClipboard(text, sender, target);
        sendJson(res, 200, { ok: true, ...resClip });
        return;
      }

      if (req.method === 'DELETE' && pathname === '/api/clipboard') {
        if (!fileShareHandle || typeof fileShareHandle.clearClipboard !== 'function') {
          sendJson(res, 200, { ok: true, latest: null, items: [] });
          return;
        }
        const id = url.searchParams.get('id') || '';
        const out = id ? fileShareHandle.deleteClipboardItem(id) : fileShareHandle.clearClipboard();
        sendJson(res, 200, { ok: true, ...out });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/clipboard/delete') {
        if (!fileShareHandle || typeof fileShareHandle.deleteClipboardItem !== 'function') {
          sendJson(res, 503, { ok: false, error: 'FILE_SHARE_STOPPED' });
          return;
        }
        const body = await readJsonBody(req);
        const out = fileShareHandle.deleteClipboardItem(body && body.id);
        sendJson(res, 200, { ok: true, ...out });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/clipboard/clear') {
        if (!fileShareHandle || typeof fileShareHandle.clearClipboard !== 'function') {
          sendJson(res, 503, { ok: false, error: 'FILE_SHARE_STOPPED' });
          return;
        }
        const out = fileShareHandle.clearClipboard();
        sendJson(res, 200, { ok: true, ...out });
        return;
      }

      if (req.method === 'GET' && pathname === '/api/keyboard/targets') {
        if (!fileShareHandle || typeof fileShareHandle.getKeyboardTargets !== 'function') {
          sendJson(res, 200, { ok: true, activeDevices: [] });
          return;
        }
        sendJson(res, 200, { ok: true, ...fileShareHandle.getKeyboardTargets() });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/keyboard/presence') {
        if (!fileShareHandle || typeof fileShareHandle.setKeyboardPresence !== 'function') {
          sendJson(res, 503, { ok: false, error: 'FILE_SHARE_STOPPED' });
          return;
        }
        const body = await readJsonBody(req);
        try {
          const out = fileShareHandle.setKeyboardPresence(body && body.device, Boolean(body && body.enabled));
          sendJson(res, 200, { ok: true, ...out });
        } catch (err) {
          sendJson(res, err.statusCode || 400, { ok: false, error: err.message });
        }
        return;
      }

      if (req.method === 'POST' && pathname === '/api/keyboard/send') {
        if (!fileShareHandle || typeof fileShareHandle.pushKeyboardEvent !== 'function') {
          sendJson(res, 503, { ok: false, error: 'FILE_SHARE_STOPPED' });
          return;
        }
        const body = await readJsonBody(req);
        try {
          const out = fileShareHandle.pushKeyboardEvent(body);
          sendJson(res, 200, { ok: true, ...out });
        } catch (err) {
          sendJson(res, err.statusCode || 400, { ok: false, error: err.message });
        }
        return;
      }

      if (req.method === 'POST' && pathname === '/api/clients/revoke') {
        const body = await readJsonBody(req);
        const r = await kickAndRevokeClient(body.key, {
          controlSocketPath,
          controlTokenPath,
          lockoutStatePath,
          trustedPath: state.trustedPath,
          reason: body.reason || 'manual',
          removeFromTrusted: body.removeFromTrusted !== false
        });
        peerShares.delete(r.key);
        await closePeerSession(r.key);
        appendLog(stateDir, 'security', `revoked client=${r.key} live=${r.live} closed=${r.closed}`);
        sendJson(res, 200, {
          ok: true,
          key: r.key,
          live: r.live,
          closed: r.closed,
          lockoutStatus: r.lockoutStatus,
          devices: r.devices,
          restartRecommended: false
        });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/clients/unblock') {
        const body = await readJsonBody(req);
        if (body.all === true) {
          const r = await unblockAllClients({ lockoutStatePath });
          appendLog(stateDir, 'security', `unblocked all clients count=${r.count}`);
          sendJson(res, 200, { ok: true, all: true, count: r.count, restartRecommended: false });
          return;
        }
        const r = await unblockClient(body.key, { lockoutStatePath });
        appendLog(stateDir, 'security', `unblocked client=${r.key} existed=${r.existed}`);
        sendJson(res, 200, { ok: true, key: r.key, existed: r.existed, restartRecommended: false });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/security/policy') {
        const body = await readJsonBody(req);
        const accessPolicy = String(body.accessPolicy || '').trim();
        if (accessPolicy !== 'password' && accessPolicy !== 'approved-only') {
          sendJson(res, 400, { ok: false, error: 'accessPolicy must be password or approved-only' });
          return;
        }
        if (accessPolicy === 'approved-only') {
          const activeDevices = readTrustedDevices(state.trustedPath).filter((d) => !d.error && d.active);
          if (activeDevices.length === 0) {
            sendJson(res, 400, { ok: false, error: 'Approve at least one active device before enabling Approved-Only mode' });
            return;
          }
        }
        state.gateCfg.authMode = accessPolicy === 'approved-only' ? 'registry' : 'password';
        state.gateCfg.verificationMode = 'hybrid';
        syncGateConfig();
        appendLog(stateDir, 'security', `updated accessPolicy=${accessPolicy} authMode=${state.gateCfg.authMode}`);

        if (body.applyNow && gateProc.running) {
          gateProc.stop();
          await new Promise((r) => setTimeout(r, 600));
          await startGate();
          sendJson(res, 200, {
            ok: true,
            accessPolicy,
            authMode: state.gateCfg.authMode,
            verificationMode: state.gateCfg.verificationMode,
            restarted: true,
            restartRecommended: false
          });
          return;
        }

        sendJson(res, 200, {
          ok: true,
          accessPolicy,
          authMode: state.gateCfg.authMode,
          verificationMode: state.gateCfg.verificationMode,
          restarted: false,
          restartRecommended: gateProc.running
        });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/security/reset-master') {
        const body = await readJsonBody(req);
        const clearTrusted = body.clearTrusted !== false;
        const clearBlocklist = body.clearBlocklist === true;
        const shouldRestart = body.restartGate !== false;

        await closeAllPeerSessions();
        const wasRunning = gateProc.running;
        if (wasRunning) gateProc.stop();

        const r = await resetServerIdentity(stateDir, { clearTrusted });
        state = r.state;
        syncGateConfig();

        if (clearBlocklist) {
          await unblockAllClients({ lockoutStatePath });
        }

        const restarted = Boolean(wasRunning && shouldRestart);
        if (restarted) {
          await new Promise((resWait) => setTimeout(resWait, 400));
          await startGate();
        }

        appendLog(
          stateDir,
          'security',
          `reset master identity key=${r.masterKeyHint} clearTrusted=${r.clearedTrusted} clearBlocklist=${clearBlocklist} restarted=${restarted}`
        );

        sendJson(res, 200, {
          ok: true,
          masterKeyHint: r.masterKeyHint,
          clearedTrusted: r.clearedTrusted,
          restarted,
          restartRecommended: wasRunning && !restarted,
          pairing: generatePairingBundle({ compact: true })
        });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/open-ticket') {
        const code = issueOpenTicket();
        const reqHost = String(req.headers.host || `${getPreferredLanHost(host)}:${port}`);
        sendJson(res, 200, { ok: true, openUrl: `http://${reqHost}/open?code=${code}` });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/gate/start') {
        const started = await startGate();
        sendJson(res, 200, { ok: true, started, gate: gateProc.status() });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/gate/stop') {
        const stopped = gateProc.stop();
        sendJson(res, 200, { ok: true, stopped, gate: gateProc.status() });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/gate/restart') {
        gateProc.stop();
        await new Promise((r) => setTimeout(r, 600));
        const started = await startGate();
        sendJson(res, 200, { ok: true, started, gate: gateProc.status() });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/fileshare/start') {
        const body = await readJsonBody(req);
        const result = await startFileShare(body);
        sendJson(res, 200, { ok: true, ...result });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/fileshare/stop') {
        await stopFileShareLanDirect();
        if (fileShareHandle) {
          await fileShareHandle.close();
          fileShareHandle = null;
        }
        sendJson(res, 200, { ok: true, running: false });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/pairing/rotate-password') {
        const rotated = await rotateConnectionPassword(stateDir);
        state = rotated.state;
        sendJson(res, 200, { ok: true, restartRecommended: gateProc.running });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/pairing/generate') {
        const body = await readJsonBody(req);
        let rotated = false;
        if (body.rotate) {
          const r = await rotateConnectionPassword(stateDir);
          state = r.state;
          rotated = true;
          if (gateProc.running) {
            gateProc.stop();
            await new Promise((resolve) => setTimeout(resolve, 400));
            await startGate();
          }
        }
        const bundle = generatePairingBundle({
          targets: body.targets,
          includePassword: body.includePassword,
          passphrase: body.passphrase,
          compact: Boolean(body.compact)
        });
        if (!bundle) {
          sendJson(res, 400, { ok: false, error: 'no enabled targets selected' });
          return;
        }

        sendJson(res, 200, {
          ok: true,
          pairString: bundle.pairString,
          compactString: bundle.compactString,
          qrSvg: bundle.qrSvg,
          encryptedBundle: bundle.encryptedBundle,
          encryptedString: bundle.encryptedString,
          targets: bundle.targets,
          name: bundle.name
        });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/devices/approve') {
        const body = await readJsonBody(req);
        const devices = approveDevice(state.trustedPath, {
          key: body.key,
          mode: body.mode || 'trusted',
          expires: body.expires || null,
          permanent: body.mode !== 'scram' && !body.expires,
          label: body.label || ''
        });
        let unblocked = false;
        if (body.unblock !== false) {
          const ub = await unblockClient(String(body.key || '').trim().toLowerCase(), { lockoutStatePath }).catch(() => ({ existed: false }));
          unblocked = Boolean(ub && ub.existed);
        }
        sendJson(res, 200, { ok: true, devices, unblocked, restartRecommended: false });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/devices/revoke') {
        const body = await readJsonBody(req);
        if (body.ban === false) {
          const devices = revokeDevice(state.trustedPath, body.key);
          sendJson(res, 200, { ok: true, devices, live: false, closed: 0, banned: false, restartRecommended: false });
          return;
        }
        const r = await kickAndRevokeClient(body.key, {
          controlSocketPath,
          controlTokenPath,
          lockoutStatePath,
          trustedPath: state.trustedPath,
          reason: 'manual',
          removeFromTrusted: true
        });
        appendLog(stateDir, 'security', `revoked trusted device=${r.key} live=${r.live} closed=${r.closed}`);
        sendJson(res, 200, {
          ok: true,
          key: r.key,
          devices: r.devices,
          live: r.live,
          closed: r.closed,
          banned: true,
          restartRecommended: false
        });
        return;
      }

      if (req.method === 'GET' && pathname === '/api/peer-client/status') {
        await forwardPeerClientApi(req, res, '/api/status');
        return;
      }

      if (req.method === 'POST' && pathname === '/api/peer-client/preview') {
        await forwardPeerClientApi(req, res, '/api/preview');
        return;
      }

      if (req.method === 'POST' && pathname === '/api/peer-client/connect') {
        await forwardPeerClientApi(req, res, '/api/connect');
        return;
      }

      if (req.method === 'POST' && pathname === '/api/peer-client/disconnect') {
        await forwardPeerClientApi(req, res, '/api/disconnect');
        return;
      }

      if (req.method === 'POST' && pathname === '/api/peer-client/identity/reset') {
        await forwardPeerClientApi(req, res, '/api/identity/reset');
        return;
      }

      if (req.method === 'POST' && pathname === '/api/peer-client/airdrive/mount') {
        await forwardPeerClientApi(req, res, '/api/airdrive/mount', { requireLocal: true });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/peer-client/airdrive/unmount') {
        await forwardPeerClientApi(req, res, '/api/airdrive/unmount', { requireLocal: true });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/peer-client/logs/clear') {
        await forwardPeerClientApi(req, res, '/api/logs/clear');
        return;
      }

      sendJson(res, 404, { ok: false, error: 'NOT_FOUND' });
    } catch (err) {
      sendJson(res, 400, { ok: false, error: err.message || String(err) });
    }
  });

  await new Promise((resolve, reject) => {
    const onErr = (err) => reject(err);
    server.once('error', onErr);
    server.listen(port, host, () => {
      server.removeListener('error', onErr);
      resolve();
    });
  });
  const actualPort = server.address().port;
  port = actualPort;
  const runtimePath = path.join(stateDir, 'console.runtime.json');
  writeJsonPrivate(runtimePath, { pid: process.pid, host, allowRemote, port: actualPort, token });

  async function closeAll() {
    if (peerClientInstance) {
      try { await peerClientInstance.close(); } catch {}
      peerClientInstance = null;
    } else if (peerClientPromise) {
      try {
        const inst = await peerClientPromise;
        await inst.close();
      } catch {}
    }
    peerClientPromise = null;
    await closeAllPeerSessions();
    gateProc.stop();
    await stopFileShareLanDirect();
    if (fileShareHandle) {
      await fileShareHandle.close();
      fileShareHandle = null;
    }
    try { fs.unlinkSync(runtimePath); } catch {}
    await new Promise((resolve) => server.close(resolve));
  }

  if (autoStart) {
    try {
      await startFileShare();
      if (autoStartGate) {
        await startGate();
      }
      ensurePosixPerms({ stateDir, state, controlSocketPath, controlTokenPath, lockoutStatePath });
    } catch (err) {
      await closeAll();
      throw err;
    }
  }

  const displayHost = allowRemote ? getPreferredLanHost(host) : '127.0.0.1';
  const getPairing = () => generatePairingBundle({ includeTerminalQr: true });
  const initialPairing = getPairing();

  return {
    server,
    host,
    allowRemote,
    hostName,
    printPairing,
    filesOnly,
    port: actualPort,
    token,
    url: `http://${displayHost}:${actualPort}/#t=${token}`,
    openUrl: `http://${displayHost}:${actualPort}/open?code=${initialTicket}`,
    stateDir,
    transport,
    getGateInfo: () => gateStartupInfo,
    pairing: initialPairing,
    getPairing,
    close: closeAll
  };
}

if (require.main === module) {
  installTransientSocketGuards({ label: 'console-server' });
  const args = parseArgs(process.argv.slice(2));
  createServerConsole(serverConsoleOptionsFromArgs(args)).then((c) => {
    formatConsoleBanner(c);
    let closing = false;
    const shutdown = async () => {
      if (closing) return;
      closing = true;
      await c.close();
      process.exit(0);
    };
    process.on('SIGINT', shutdown);
    process.on('SIGTERM', shutdown);
  }).catch((err) => {
    process.stderr.write(`Failed to start server console: ${err.message}\n`);
    process.exit(1);
  });
}

module.exports = {
  createServerConsole,
  serverConsoleOptionsFromArgs,
  formatConsoleBanner
};
