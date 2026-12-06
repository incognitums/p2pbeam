'use strict';

/**
 * Isolated state store for p2pbeam (~/.p2pbeam or --state-dir).
 * Keeps its own p2pgate server/client configs & trusted_devices so testing
 * or running alongside existing Tailscale/winhelm services never conflicts.
 */

const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const bridge = require('./p2pgate-bridge');
const { normalizeTargetList, buildP2pGateTargetsMap } = require('./targets');

function defaultStateDir() {
  return path.join(os.homedir(), '.p2pbeam');
}

function writeJsonPrivate(filePath, data) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true, mode: 0o700 });
  const tmp = `${filePath}.tmp-${process.pid}`;
  fs.writeFileSync(tmp, JSON.stringify(data, null, 2) + '\n', { mode: 0o600 });
  fs.renameSync(tmp, filePath);
}

function readJson(filePath, fallback = null) {
  try {
    return JSON.parse(fs.readFileSync(filePath, 'utf8'));
  } catch {
    return fallback;
  }
}

const MAX_LOG_FILE_BYTES = 512 * 1024;

function appendLog(stateDir, scope, msg) {
  try {
    const dir = path.resolve(stateDir || defaultStateDir());
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
    const logPath = path.join(dir, 'p2pbeam.log');
    try {
      const st = fs.statSync(logPath);
      if (st.size > MAX_LOG_FILE_BYTES) {
        const bak = path.join(dir, 'p2pbeam.log.1');
        try { fs.unlinkSync(bak); } catch {}
        fs.renameSync(logPath, bak);
      }
    } catch {}
    const ts = new Date().toISOString();
    const lines = String(msg || '').split(/\r?\n/).filter(Boolean);
    if (!lines.length) return;
    const block = lines.map((l) => `[${ts}] [${scope}] ${l}\n`).join('');
    fs.appendFileSync(logPath, block, { encoding: 'utf8', mode: 0o600 });
  } catch {
    // Best-effort diagnostics log.
  }
}

function readRecentLogs(stateDir, limit = 120) {
  try {
    const logPath = path.join(path.resolve(stateDir || defaultStateDir()), 'p2pbeam.log');
    if (!fs.existsSync(logPath)) return [];
    const lines = fs.readFileSync(logPath, 'utf8').split(/\r?\n/).filter(Boolean);
    return lines.slice(-limit);
  } catch {
    return [];
  }
}

async function ensureServerState(stateDir = defaultStateDir()) {
  const dir = path.resolve(stateDir);
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 });

  const consoleCfgPath = path.join(dir, 'console.json');
  const gateCfgPath = path.join(dir, 'p2pgate-server.json');
  const trustedPath = path.join(dir, 'trusted_devices');
  const mcpCfgPath = path.join(dir, 'config.json');

  let consoleCfg = readJson(consoleCfgPath, null);
  let gateCfg = readJson(gateCfgPath, null);

  if (!gateCfg || typeof gateCfg.masterSecret !== 'string') {
    const generated = await bridge.quickstart.createServerPasswordConfig({
      targetPort: 18790,
      localPort: 18790
    });
    gateCfg = generated.config;
    gateCfg.trustedDevicesFile = trustedPath;
    gateCfg.auditLog = {
      enabled: true,
      path: path.join(dir, 'p2pgate-audit.jsonl'),
      maxBytes: 1048576
    };
    if (!consoleCfg) {
      consoleCfg = {
        consolePort: 18889,
        connectionPassword: generated.password,
        targets: normalizeTargetList()
      };
    } else if (!consoleCfg.connectionPassword) {
      consoleCfg.connectionPassword = generated.password;
    }
  }

  if (!consoleCfg) {
    consoleCfg = {
      consolePort: 18889,
      connectionPassword: null,
      targets: normalizeTargetList()
    };
  }

  consoleCfg.targets = normalizeTargetList(consoleCfg.targets);
  if (!fs.existsSync(trustedPath)) {
    fs.writeFileSync(trustedPath, '# p2pbeam trusted_devices\n', { mode: 0o600 });
  }

  // Sync enabled targets into p2pgate-server.json
  const targetsMap = buildP2pGateTargetsMap(consoleCfg.targets);
  const enabledNames = Object.keys(targetsMap);
  gateCfg.targets = targetsMap;
  gateCfg.defaultTarget = enabledNames[0] || 'winhelm';
  gateCfg.trustedDevicesFile = trustedPath;
  gateCfg.verificationMode = gateCfg.verificationMode || 'hybrid';

  writeJsonPrivate(consoleCfgPath, consoleCfg);
  writeJsonPrivate(gateCfgPath, gateCfg);

  const auditLogPath = (gateCfg.auditLog && gateCfg.auditLog.path) || path.join(dir, 'p2pgate-audit.jsonl');

  return {
    stateDir: dir,
    consoleCfgPath,
    gateCfgPath,
    trustedPath,
    mcpCfgPath,
    auditLogPath,
    consoleCfg,
    gateCfg
  };
}

async function rotateConnectionPassword(stateDir = defaultStateDir()) {
  const state = await ensureServerState(stateDir);
  const password = bridge.quickstart.generateConnectionPassword();
  const verifier = await bridge.cryptoUtils.deriveScramVerifier(password);

  state.consoleCfg.connectionPassword = password;
  if (state.gateCfg.authMode !== 'registry') {
    state.gateCfg.authMode = 'password';
  }
  state.gateCfg.authPin = {
    enabled: true,
    unattended: bridge.cryptoUtils.serializeScramVerifier(verifier)
  };

  writeJsonPrivate(state.consoleCfgPath, state.consoleCfg);
  writeJsonPrivate(state.gateCfgPath, state.gateCfg);
  return { password, state };
}

function readWinHelmToken() {
  const candidates = [
    process.env.WINHELM_AUTH_TOKEN,
    path.join(os.homedir(), '.winhelm', 'auth-token')
  ].filter(Boolean);
  for (const c of candidates) {
    if (c === process.env.WINHELM_AUTH_TOKEN) return String(c).trim();
    try {
      const t = fs.readFileSync(c, 'utf8').trim();
      if (t) return t;
    } catch {
      // Ignore.
    }
  }
  return null;
}

module.exports = {
  defaultStateDir,
  writeJsonPrivate,
  readJson,
  appendLog,
  readRecentLogs,
  ensureServerState,
  rotateConnectionPassword,
  readWinHelmToken
};
