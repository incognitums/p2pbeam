'use strict';

/**
 * Single-process quick P2P file share over p2pgate + HyperDHT (no Web Console).
 * Designed for quick terminal sharing (`p2pbeam share [dir]`) on Linux/Windows/Termux.
 */

const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawn } = require('node:child_process');

const bridge = require('./p2pgate-bridge');
const { encodePair, encodeCompactPair, encodeEncryptedPair, renderPairQrSvg, renderPairQrTerminal } = require('./pairing');
const { createFileShareServer } = require('./fileshare');
const { createLanDirectServer } = require('./lan-direct');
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
  const onTransfer = typeof options.onTransfer === 'function' ? options.onTransfer : null;
  let transferCount = 0;
  const recentTransfers = [];

  let currentShareDir = shareDir;
  let currentAccessMode = accessMode;
  let lanDirect = null;

  const fileShare = await createFileShareServer({
    port: fsPort,
    shareDir,
    inboxDir: shareDir,
    inboxEnabled: accessMode !== 'readonly',
    accessMode,
    maxFileBytes: maxFileMb * 1024 * 1024,
    dailyQuotaBytes: dailyQuotaMb * 1024 * 1024,
    allowLoopbackLanDirect: Boolean(options.allowLoopbackLanDirect),
    getLanDirect: () => (lanDirect ? lanDirect.getAnnouncement({ includeLoopback: Boolean(options.allowLoopbackLanDirect) }) : null),
    onTransfer: (ev) => {
      transferCount += 1;
      recentTransfers.push({
        ts: new Date().toISOString(),
        action: ev.action || 'transfer',
        path: ev.path || '',
        size: Number(ev.size || 0)
      });
      if (recentTransfers.length > 20) recentTransfers.shift();
      onLog('fileshare', `${ev.action} ${ev.path} (${ev.size} B)`);
      if (onTransfer) {
        try { onTransfer(ev); } catch {}
      }
    }
  });

  function reconfigure(next = {}) {
    if (closed) throw new Error('share session already closed');
    let targetDir = currentShareDir;
    if (next.dir !== undefined && next.dir !== null && String(next.dir).trim() !== '') {
      const resolved = path.resolve(String(next.dir).trim());
      let nextSt;
      try {
        nextSt = fs.statSync(resolved);
      } catch {
        throw new Error(`share directory not found: ${resolved}`);
      }
      if (!nextSt.isDirectory()) {
        throw new Error(`share path is not a directory: ${resolved}`);
      }
      targetDir = resolved;
    }
    let nextMode = currentAccessMode;
    if (next.accessMode !== undefined && next.accessMode !== null && String(next.accessMode).trim() !== '') {
      const cand = String(next.accessMode).trim().toLowerCase();
      if (!ACCESS_MODES.has(cand)) {
        throw new Error(`invalid access mode "${cand}" (expected readonly, upload, or full)`);
      }
      nextMode = cand;
    }
    const updated = fileShare.reconfigure({
      shareDir: targetDir,
      inboxDir: targetDir,
      accessMode: nextMode
    });
    currentShareDir = updated.shareDir;
    currentAccessMode = updated.accessMode;
    onLog('sys', `updated share -> ${currentShareDir} (${currentAccessMode}, gen=${updated.shareGeneration})`);
    return updated;
  }

  let tempDir = null;
  let stateDir = null;
  let gate = null;
  let ttlTimer = null;
  let closed = false;
  let currentTtlMs = ttlMs;
  let currentExpiresAt = ttlMs !== null ? new Date(Date.now() + ttlMs).toISOString() : null;

  function resetTtl(nextTtl) {
    if (ttlTimer) {
      clearTimeout(ttlTimer);
      ttlTimer = null;
    }
    if (closed || nextTtl === null || nextTtl === undefined || nextTtl === '' || nextTtl === 0 || nextTtl === '0') {
      currentTtlMs = null;
      currentExpiresAt = null;
      return { ttlMs: null, expiresAt: null };
    }
    const parsed = typeof nextTtl === 'number' ? nextTtl : parseDurationMs(nextTtl);
    if (!Number.isFinite(parsed) || parsed <= 0) {
      throw new Error(`invalid ttl: ${nextTtl}`);
    }
    currentTtlMs = parsed;
    currentExpiresAt = new Date(Date.now() + parsed).toISOString();
    ttlTimer = setTimeout(() => {
      onLog('sys', `TTL expired (${parsed}ms), shutting down share`);
      void cleanup('ttl');
    }, parsed);
    return { ttlMs: currentTtlMs, expiresAt: currentExpiresAt };
  }

  async function cleanup(reason = 'manual') {
    if (closed) return;
    closed = true;
    if (ttlTimer) {
      clearTimeout(ttlTimer);
      ttlTimer = null;
    }
    if (lanDirect) {
      try { await lanDirect.close(); } catch {}
      lanDirect = null;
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
      const tempRoot = options.tempBaseDir ? path.resolve(String(options.tempBaseDir)) : os.tmpdir();
      if (options.tempBaseDir) {
        fs.mkdirSync(tempRoot, { recursive: true, mode: 0o700 });
      }
      tempDir = fs.mkdtempSync(path.join(tempRoot, 'p2pbeam-share-'));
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

    const transport = bridge.resolveP2pGateTransport(options.transport);
    let irohEndpointId = null;
    let irohDirectAddr = null;

    if (options.startGate !== false) {
      if (transport === 'iroh') {
        const shareGateCfgPath = path.join(stateDir, 'share-gate.json');
        fs.writeFileSync(shareGateCfgPath, JSON.stringify(gateCfg, null, 2) + '\n', { mode: 0o600 });
        enforcePosixMode(shareGateCfgPath, 0o600);
        const cmd = bridge.resolveP2pGateCommand(options.p2pgateBin, { transport });
        const tArgs = bridge.buildGateTransportArgs({ transport });
        const child = spawn(cmd.bin, cmd.prefix.concat(['server', '--config', shareGateCfgPath], tArgs), {
          cwd: __dirname,
          stdio: ['ignore', 'pipe', 'pipe'],
          windowsHide: true
        });
        let stderrBuf = '';
        child.stderr.on('data', (c) => {
          const text = String(c);
          stderrBuf += text;
          for (const line of text.split(/\r?\n/).filter(Boolean)) {
            onLog('p2p', line);
          }
        });
        const startupInfo = await new Promise((resolve, reject) => {
          let stdoutBuf = '';
          let settled = false;
          const timer = setTimeout(() => {
            if (!settled) {
              settled = true;
              reject(new Error('timed out waiting for p2pgate-rs iroh server startup'));
            }
          }, 12000);
          child.stdout.on('data', (c) => {
            stdoutBuf += String(c);
            const lines = stdoutBuf.split(/\r?\n/);
            stdoutBuf = lines.pop();
            for (const line of lines) {
              const trimmed = line.trim();
              if (!trimmed) continue;
              onLog('p2p', trimmed);
              if (!settled && trimmed.startsWith('{')) {
                try {
                  const parsed = JSON.parse(trimmed);
                  if (parsed && parsed.ok) {
                    settled = true;
                    clearTimeout(timer);
                    resolve(parsed);
                  }
                } catch {}
              }
            }
          });
          child.on('error', (err) => {
            if (!settled) {
              settled = true;
              clearTimeout(timer);
              reject(err);
            }
          });
          child.on('exit', (code) => {
            if (!settled) {
              settled = true;
              clearTimeout(timer);
              reject(new Error(`p2pgate-rs iroh server exited early (code=${code}): ${stderrBuf.trim()}`));
            }
          });
        });
        irohEndpointId = startupInfo.irohEndpointId || null;
        irohDirectAddr = startupInfo.irohDirectAddr || null;
        gate = {
          child,
          pid: child.pid,
          transport: 'iroh',
          irohEndpointId,
          irohDirectAddr,
          close: async () => {
            try { child.kill(); } catch {}
          }
        };
      } else {
        gate = await bridge.server.startServer(gateCfg, {
          controlSocket: false,
          showSessionPin: false,
          interactive: false,
          auditLog: false,
          lockoutStatePath,
          log: (line) => onLog('p2p', line)
        });
      }
    }

    const payload = {
      masterSecret: gateCfg.masterSecret,
      password: connectionPassword || undefined,
      target: 'files',
      localPort: clientPort,
      targets: [{ name: 'files', localPort: clientPort }],
      name: hostName,
      transport: transport !== 'hyperdht' ? transport : undefined,
      irohEndpointId: irohEndpointId || undefined,
      irohDirectAddr: irohDirectAddr || undefined
    };
    const compact = options.compact !== false;
    const compactPayload = transport === 'iroh'
      ? {
          masterSecret: gateCfg.masterSecret,
          password: connectionPassword || undefined,
          target: 'files',
          localPort: clientPort,
          targets: [{ name: 'files', localPort: clientPort }],
          name: hostName,
          transport: 'iroh'
        }
      : payload;
    const legacyPairString = encodePair(payload);
    const pairString = compact ? encodeCompactPair(compactPayload) : legacyPairString;
    const encryptedString = options.passphrase && String(options.passphrase).trim().length > 0
      ? encodeEncryptedPair(pairString, String(options.passphrase))
      : null;
    const startedAt = new Date().toISOString();
    const displayPair = encryptedString || pairString;
    const qrMatrix = bridge.qr.qrMatrix(displayPair);
    const qrRows = qrMatrix ? qrMatrix.map((row) => row.map((v) => (v ? '1' : '0')).join('')) : null;
    const qrSvg = renderPairQrSvg(displayPair, { margin: 2 });
    const qrTerminal = renderPairQrTerminal(displayPair, {
      margin: 1,
      ansi: options.ansi !== undefined ? Boolean(options.ansi) : !process.env.NO_COLOR
    });

    if (options.enableLanDirect !== false) {
      try {
        lanDirect = await createLanDirectServer({
          targetPort: fileShare.port,
          extraHosts: options.lanHosts || [],
          allowLoopback: Boolean(options.allowLoopbackLanDirect)
        });
      } catch (err) {
        onLog('lan', `LAN Direct disabled: ${(err && err.message) || err}`);
      }
    }

    resetTtl(ttlMs);

    return {
      get shareDir() { return currentShareDir; },
      get accessMode() { return currentAccessMode; },
      get shareGeneration() { return fileShare.shareGeneration; },
      get shareLabel() { return fileShare.shareLabel; },
      hostName,
      transport,
      irohEndpointId,
      irohDirectAddr,
      ephemeral,
      stateDir,
      startedAt,
      fileSharePort: fileShare.port,
      clientPort,
      get ttlMs() { return currentTtlMs; },
      get expiresAt() { return currentExpiresAt; },
      resetTtl,
      compact,
      pairString,
      legacyPairString,
      encryptedString,
      displayPair,
      qrRows,
      qrSize: qrRows ? qrRows.length : 0,
      qrSvg,
      qrTerminal,
      getStats: () => ({
        transferCount,
        recentTransfers: recentTransfers.slice(-20)
      }),
      setLanHosts: (hosts) => { if (lanDirect) lanDirect.setExtraHosts(hosts); },
      getLanDirectInfo: () => (lanDirect ? lanDirect.getAnnouncement({ includeLoopback: Boolean(options.allowLoopbackLanDirect) }) : null),
      reconfigure,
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
