'use strict';

/**
 * Single-process quick P2P file share over p2pgate + HyperDHT (no Web Console).
 * Designed for quick terminal sharing (`p2pbeam share [dir]`) on Linux/Windows/Termux.
 */

const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const bridge = require('./p2pgate-bridge');
const { encodePair, encodeCompactPair, encodeEncryptedPair, renderPairQrTerminal } = require('./pairing');
const { createFileShareServer } = require('./fileshare');
const { defaultStateDir, ensureServerState } = require('./state');

const ACCESS_MODES = new Set(['readonly', 'upload', 'full']);

function parseDurationMs(raw) {
  const s = String(raw || '').trim().toLowerCase();
  const m = /^(\d+)\s*(ms|s|m|h|d)?$/.exec(s);
  if (!m) {
    throw new Error(`invalid duration "${raw}" (expected e.g. 30s, 15m, 2h, 1d)`);
  }
  const n = Number(m[1]);
  if (!Number.isFinite(n) || n <= 0) {
    throw new Error(`duration must be greater than zero: "${raw}"`);
  }
  const unit = m[2] || 's';
  const mult = unit === 'ms' ? 1
    : unit === 's' ? 1000
    : unit === 'm' ? 60 * 1000
    : unit === 'h' ? 3600 * 1000
    : 86400 * 1000;
  return n * mult;
}

function enforcePosixMode(filePath, mode) {
  if (process.platform === 'win32') return;
  try {
    if (fs.existsSync(filePath)) fs.chmodSync(filePath, mode);
  } catch {}
}

async function startQuickShare(options = {}) {
  const shareDir = path.resolve(options.dir || process.cwd());
  let st;
  try {
    st = fs.statSync(shareDir);
  } catch {
    throw new Error(`share directory not found: ${shareDir}`);
  }
  if (!st.isDirectory()) {
    throw new Error(`share path is not a directory: ${shareDir}`);
  }

  const accessMode = options.accessMode !== undefined ? String(options.accessMode).trim().toLowerCase() : 'readonly';
  if (!ACCESS_MODES.has(accessMode)) {
    throw new Error(`invalid access mode "${accessMode}" (expected readonly, upload, or full)`);
  }

  const hostName = String(options.hostName || process.env.P2PBEAM_HOST_NAME || '').trim() || os.hostname();
  const ephemeral = options.ephemeral !== undefined
    ? Boolean(options.ephemeral)
    : (!options.persist && !options.stateDir);
  const ttlMs = options.ttl !== undefined && options.ttl !== null && options.ttl !== ''
    ? (typeof options.ttl === 'number' ? options.ttl : parseDurationMs(options.ttl))
    : null;
  if (ttlMs !== null && (!Number.isFinite(ttlMs) || ttlMs <= 0)) {
    throw new Error(`invalid ttl: ${options.ttl}`);
  }

  const maxFileMb = options.maxFileMb !== undefined ? Math.max(0, Number(options.maxFileMb)) : 4096;
  const dailyQuotaMb = options.dailyQuotaMb !== undefined ? Math.max(0, Number(options.dailyQuotaMb)) : 20480;
  const fsPort = options.port !== undefined ? Number(options.port) : 0;
  const clientPort = options.clientPort !== undefined ? Number(options.clientPort) : 18894;
  const onLog = typeof options.onLog === 'function' ? options.onLog : () => {};
  const onClose = typeof options.onClose === 'function' ? options.onClose : () => {};

  const fileShare = await createFileShareServer({
    port: fsPort,
    shareDir,
    inboxDir: shareDir,
    inboxEnabled: accessMode !== 'readonly',
    accessMode,
    maxFileBytes: maxFileMb * 1024 * 1024,
    dailyQuotaBytes: dailyQuotaMb * 1024 * 1024,
    onTransfer: (ev) => onLog('fileshare', `${ev.action} ${ev.path} (${ev.size} B)`)
  });

  let tempDir = null;
  let stateDir = null;
  let gate = null;
  let ttlTimer = null;
  let closed = false;

  async function cleanup(reason = 'manual') {
    if (closed) return;
    closed = true;
    if (ttlTimer) {
      clearTimeout(ttlTimer);
      ttlTimer = null;
    }
    if (gate) {
      try { await gate.close(); } catch {}
      gate = null;
    }
    try { await fileShare.close(); } catch {}
    if (tempDir) {
      try { fs.rmSync(tempDir, { recursive: true, force: true }); } catch {}
    }
    try { onClose(reason); } catch {}
  }

  try {
    let gateCfg;
    let connectionPassword;
    let lockoutStatePath;

    if (ephemeral) {
      tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'p2pbeam-share-'));
      enforcePosixMode(tempDir, 0o700);
      const trustedPath = path.join(tempDir, 'trusted_devices');
      fs.writeFileSync(trustedPath, '# p2pbeam ephemeral share\n', { mode: 0o600 });
      enforcePosixMode(trustedPath, 0o600);

      const generated = await bridge.quickstart.createServerPasswordConfig({
        targetPort: fileShare.port,
        localPort: clientPort
      });
      gateCfg = generated.config;
      connectionPassword = options.password
        ? String(options.password)
        : bridge.quickstart.generateConnectionPassword(16);
      const verifier = await bridge.cryptoUtils.deriveScramVerifier(connectionPassword);
      gateCfg.authPin = {
        enabled: true,
        unattended: bridge.cryptoUtils.serializeScramVerifier(verifier)
      };
      gateCfg.authMode = 'password';
      gateCfg.verificationMode = 'hybrid';
      gateCfg.trustedDevicesFile = trustedPath;
      gateCfg.auditLog = { enabled: false };
      gateCfg.targets = {
        files: { host: '127.0.0.1', port: fileShare.port }
      };
      gateCfg.defaultTarget = 'files';
      gateCfg.targetPort = fileShare.port;
      lockoutStatePath = path.join(tempDir, 'lockout-state.json');
      stateDir = tempDir;
    } else {
      const targetStateDir = path.resolve(options.stateDir || process.env.P2PBEAM_STATE_DIR || defaultStateDir());
      const state = await ensureServerState(targetStateDir);
      stateDir = state.stateDir;
      enforcePosixMode(stateDir, 0o700);
      enforcePosixMode(state.trustedPath, 0o600);
      enforcePosixMode(state.gateCfgPath, 0o600);

      gateCfg = JSON.parse(JSON.stringify(state.gateCfg));
      connectionPassword = options.password ? String(options.password) : (state.consoleCfg.connectionPassword || undefined);
      if (options.password || !connectionPassword || !gateCfg.authPin || !gateCfg.authPin.unattended) {
        if (!connectionPassword) {
          connectionPassword = bridge.quickstart.generateConnectionPassword();
        }
        const verifier = await bridge.cryptoUtils.deriveScramVerifier(connectionPassword);
        gateCfg.authMode = options.password ? 'password' : (gateCfg.authMode === 'registry' ? 'registry' : 'password');
        gateCfg.authPin = {
          enabled: true,
          unattended: bridge.cryptoUtils.serializeScramVerifier(verifier)
        };
      }
      gateCfg.verificationMode = gateCfg.verificationMode || 'hybrid';
      gateCfg.trustedDevicesFile = state.trustedPath;
      gateCfg.targets = {
        files: { host: '127.0.0.1', port: fileShare.port }
      };
      gateCfg.defaultTarget = 'files';
      gateCfg.targetPort = fileShare.port;
      lockoutStatePath = path.join(stateDir, 'share-lockout-state.json');
    }

    if (options.startGate !== false) {
      gate = await bridge.server.startServer(gateCfg, {
        controlSocket: false,
        showSessionPin: false,
        interactive: false,
        auditLog: false,
        lockoutStatePath,
        log: (line) => onLog('p2p', line)
      });
    }

    const payload = {
      masterSecret: gateCfg.masterSecret,
      password: connectionPassword || undefined,
      target: 'files',
      localPort: clientPort,
      targets: [{ name: 'files', localPort: clientPort }],
      name: hostName
    };
    const compact = options.compact !== false;
    const legacyPairString = encodePair(payload);
    const pairString = compact ? encodeCompactPair(payload) : legacyPairString;
    const encryptedString = options.passphrase && String(options.passphrase).trim().length > 0
      ? encodeEncryptedPair(pairString, String(options.passphrase))
      : null;
    const displayPair = encryptedString || pairString;
    const qrTerminal = renderPairQrTerminal(displayPair, {
      margin: 2,
      ansi: options.ansi !== undefined ? Boolean(options.ansi) : !process.env.NO_COLOR
    });

    if (ttlMs !== null) {
      ttlTimer = setTimeout(() => {
        onLog('sys', `TTL expired (${ttlMs}ms), shutting down share`);
        void cleanup('ttl');
      }, ttlMs);
    }

    return {
      shareDir,
      accessMode,
      hostName,
      ephemeral,
      stateDir,
      fileSharePort: fileShare.port,
      clientPort,
      ttlMs,
      compact,
      pairString,
      legacyPairString,
      encryptedString,
      displayPair,
      qrTerminal,
      gate,
      fileShare,
      close: cleanup
    };
  } catch (err) {
    await cleanup('error');
    throw err;
  }
}

module.exports = {
  ACCESS_MODES,
  parseDurationMs,
  startQuickShare
};
