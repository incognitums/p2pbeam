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
  encryptPairBundle,
  encodeEncryptedPair,
  renderPairQrSvg,
  renderPairQrTerminal
} = require('./lib/pairing');
const {
  DEFAULT_PRESET_TARGETS,
  normalizeTargetList,
  validateTargetEntry,
  buildP2pGateTargetsMap,
  probeTargetStatus,
  autoDetectTargets
} = require('./lib/targets');
const { readTrustedDevices, approveDevice, revokeDevice } = require('./lib/devices');
const {
  buildClientSnapshot,
  kickAndRevokeClient,
  unblockClient,
  unblockAllClients,
  defaultLockoutStatePath
} = require('./lib/clients');
const { createBridgeManager } = require('./lib/bridges');
const { createFileShareServer } = require('./lib/fileshare');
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
  readWinHelmToken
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
    state && state.mcpCfgPath,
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
    workspaceRoot: args.root !== undefined && args.root !== true ? String(args.root) : undefined,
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
        spawn('taskkill', ['/PID', String(child.pid), '/T', '/F'], { stdio: 'ignore', windowsHide: true });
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

  const gateProc = new ManagedProcess('p2pgate', (stream, line) => appendLog(stateDir, `gate:${stream}`, line));
  const liteProc = new ManagedProcess('p2pbeam-lite', (stream, line) => appendLog(stateDir, `lite:${stream}`, line));
  let fileShareHandle = null;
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
  if (filesOnly) {
    for (const t of state.consoleCfg.targets) {
      if (t.name !== 'files') t.enabled = false;
    }
  }
  const bridgeManager = Array.isArray(state.consoleCfg.bridges) && state.consoleCfg.bridges.length > 0
    ? createBridgeManager(state.consoleCfg.bridges, (msg) => gateProc.pushLog('bridge', msg))
    : null;
  const htmlPath = path.join(__dirname, 'ui', 'server-console.html');

  function syncGateConfig() {
    if (filesOnly) {
      for (const t of state.consoleCfg.targets) {
        if (t.name !== 'files') t.enabled = false;
      }
    }
    const targetsMap = buildP2pGateTargetsMap(state.consoleCfg.targets);
    const enabledNames = Object.keys(targetsMap);
    state.gateCfg.targets = targetsMap;
    state.gateCfg.defaultTarget = enabledNames[0] || 'winhelm';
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
      onTransfer: (ev) => gateProc.pushLog('fileshare', `${ev.action} ${ev.path} (${ev.size} B)`)
    });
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
      name: hostName
    };

    const pairString = encodePair(payload);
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
      qrSvg,
      qrTerminal,
      encryptedBundle,
      encryptedString,
      targets: payload.targets,
      name: hostName
    };
  }

  async function startGate() {
    syncGateConfig();
    if (Object.keys(state.gateCfg.targets).length === 0) {
      throw new Error('enable at least one target before starting p2pgate');
    }
    if (bridgeManager) await bridgeManager.startAll();
    const cmd = bridge.resolveP2pGateCommand(options.p2pgateBin);
    return gateProc.start(cmd.bin, cmd.prefix.concat(['server', '--config', state.gateCfgPath]), {
      cwd: __dirname
    });
  }

  function getLiteConfig() {
    const liteTarget = state.consoleCfg.targets.find((t) => t.name === 'p2pbeam') || { port: 8787 };
    let existing = {};
    try { existing = JSON.parse(fs.readFileSync(state.mcpCfgPath, 'utf8')); } catch {}
    return {
      root: existing.root || options.workspaceRoot || path.join(os.homedir(), 'work'),
      host: '127.0.0.1',
      port: liteTarget.port,
      token: existing.token !== undefined ? existing.token : null,
      auditPath: existing.auditPath || path.join(stateDir, 'mcp-audit.jsonl'),
      jobs: existing.jobs || {
        'node-version': { cmd: 'node', args: ['-v'], timeoutMs: 15000 }
      }
    };
  }

  function startLite() {
    const cfg = getLiteConfig();
    writeJsonPrivate(state.mcpCfgPath, cfg);
    fs.mkdirSync(cfg.root, { recursive: true });
    return liteProc.start(process.execPath, [path.join(__dirname, 'server.js'), '--config', state.mcpCfgPath], {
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

    if (!pathname.startsWith('/api/')) {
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
        sendJson(res, 200, {
          ok: true,
          hostname: hostName,
          bindHost: host,
          allowRemote,
          filesOnly,
          stateDir,
          gate: gateProc.status(),
          lite: liteProc.status(),
          liteRoot: getLiteConfig().root,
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
          hasWinHelmToken: Boolean(readWinHelmToken())
        });
        return;
      }

      if (req.method === 'GET' && pathname === '/api/logs') {
        sendJson(res, 200, {
          ok: true,
          gate: gateProc.logs,
          lite: liteProc.logs,
          persisted: readRecentLogs(stateDir, 120)
        });
        return;
      }

      if (req.method === 'GET' && pathname === '/api/clients') {
        sendJson(res, 200, await getClientsSnapshot());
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

      if (req.method === 'POST' && pathname === '/api/open-ticket') {
        const code = issueOpenTicket();
        const reqHost = String(req.headers.host || `${getPreferredLanHost(host)}:${port}`);
        sendJson(res, 200, { ok: true, openUrl: `http://${reqHost}/open?code=${code}` });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/winhelm-token') {
        const t = readWinHelmToken();
        if (!t) {
          sendJson(res, 404, { ok: false, error: 'WinHelm auth-token not found (~/.winhelm/auth-token)' });
          return;
        }
        sendJson(res, 200, { ok: true, token: t });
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

      if (req.method === 'POST' && pathname === '/api/lite/start') {
        const started = startLite();
        sendJson(res, 200, { ok: true, started, lite: liteProc.status() });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/lite/stop') {
        const stopped = liteProc.stop();
        sendJson(res, 200, { ok: true, stopped, lite: liteProc.status() });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/lite/workspace') {
        const body = await readJsonBody(req);
        const raw = String(body.root || '').trim();
        if (!raw) {
          sendJson(res, 400, { ok: false, error: 'workspace path is required' });
          return;
        }
        const resolved = path.resolve(raw);
        if (resolved === path.parse(resolved).root) {
          sendJson(res, 400, { ok: false, error: 'refusing filesystem root as workspace' });
          return;
        }
        fs.mkdirSync(resolved, { recursive: true });
        const cfg = getLiteConfig();
        cfg.root = resolved;
        writeJsonPrivate(state.mcpCfgPath, cfg);

        let restarted = false;
        if (liteProc.running) {
          liteProc.stop();
          await new Promise((r) => setTimeout(r, 500));
          startLite();
          restarted = true;
        }
        sendJson(res, 200, { ok: true, root: resolved, restarted });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/fileshare/start') {
        const body = await readJsonBody(req);
        const result = await startFileShare(body);
        sendJson(res, 200, { ok: true, ...result });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/fileshare/stop') {
        if (fileShareHandle) {
          await fileShareHandle.close();
          fileShareHandle = null;
        }
        sendJson(res, 200, { ok: true, running: false });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/targets/toggle') {
        const body = await readJsonBody(req);
        const name = String(body.name || '').trim();
        const found = state.consoleCfg.targets.find((t) => t.name === name);
        if (!found) {
          sendJson(res, 404, { ok: false, error: `target "${name}" not found` });
          return;
        }
        found.enabled = Boolean(body.enabled);
        syncGateConfig();
        sendJson(res, 200, { ok: true, targets: state.consoleCfg.targets, restartRecommended: gateProc.running });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/targets/auto-detect') {
        const body = await readJsonBody(req);
        const onlyName = body && body.name ? String(body.name).trim() : null;
        const result = await autoDetectTargets(state.consoleCfg.targets);
        if (onlyName) {
          const match = result.targets.find((t) => t.name === onlyName);
          if (match) {
            const idx = state.consoleCfg.targets.findIndex((t) => t.name === onlyName);
            if (idx >= 0) state.consoleCfg.targets[idx] = match;
            else state.consoleCfg.targets.push(match);
          }
          result.detected = result.detected.filter((d) => d.name === onlyName);
        } else {
          state.consoleCfg.targets = result.targets;
        }
        syncGateConfig();
        sendJson(res, 200, {
          ok: true,
          detected: result.detected,
          targets: state.consoleCfg.targets,
          restartRecommended: gateProc.running
        });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/targets/delete') {
        const body = await readJsonBody(req);
        const name = String(body.name || '').trim();
        state.consoleCfg.targets = state.consoleCfg.targets.filter((t) => t.name !== name);
        syncGateConfig();
        sendJson(res, 200, { ok: true, targets: state.consoleCfg.targets, restartRecommended: gateProc.running });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/targets/reset') {
        state.consoleCfg.targets = normalizeTargetList(DEFAULT_PRESET_TARGETS.map((t) => ({ ...t })));
        syncGateConfig();
        sendJson(res, 200, { ok: true, targets: state.consoleCfg.targets, restartRecommended: gateProc.running });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/targets/upsert') {
        const body = await readJsonBody(req);
        const entry = validateTargetEntry({
          name: body.name,
          label: body.label || body.name,
          host: '127.0.0.1',
          port: Number(body.port),
          clientPort: Number(body.clientPort || body.port),
          enabled: body.enabled !== false,
          healthPath: body.healthPath || null,
          authHint: body.authHint || ''
        });
        const idx = state.consoleCfg.targets.findIndex((t) => t.name === entry.name);
        if (idx >= 0) state.consoleCfg.targets[idx] = entry;
        else state.consoleCfg.targets.push(entry);
        state.consoleCfg.targets = normalizeTargetList(state.consoleCfg.targets);
        syncGateConfig();
        sendJson(res, 200, { ok: true, targets: state.consoleCfg.targets, restartRecommended: gateProc.running });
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
          passphrase: body.passphrase
        });
        if (!bundle) {
          sendJson(res, 400, { ok: false, error: 'no enabled targets selected' });
          return;
        }

        sendJson(res, 200, {
          ok: true,
          pairString: bundle.pairString,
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
    gateProc.stop();
    liteProc.stop();
    if (fileShareHandle) {
      await fileShareHandle.close();
      fileShareHandle = null;
    }
    if (bridgeManager) await bridgeManager.stopAll();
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
    pairing: initialPairing,
    getPairing,
    close: closeAll
  };
}

if (require.main === module) {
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
