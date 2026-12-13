#!/usr/bin/env node
'use strict';

/**
 * p2pbeam Client Console (lindesk / Termux / Client PC)
 * Loopback-only (127.0.0.1:18888) UI for pairing via BEAM1 / .p2pbeam / QR
 * and exposing http://127.0.0.1:<port>/mcp for agy / IDEs.
 */

const fs = require('node:fs');
const crypto = require('node:crypto');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const { spawn } = require('node:child_process');

const bridge = require('./lib/p2pgate-bridge');
const { resolveP2pGateCommand, resolveP2pGateTransport, buildGateTransportArgs } = bridge;
const { startQuickShare } = require('./lib/share');
const {
  decodePair,
  decryptPairBundle,
  isEncryptedPairInput
} = require('./lib/pairing');
const { probeTcpPort } = require('./lib/targets');
const {
  findFreeLoopbackPort,
  mountWebDav,
  unmountWebDav,
  unmountWebDavAsync,
  getRcloneMountSyncStatus,
  canMountLocally,
  getAirDriveCapabilities,
  unlockWindowsWebClientLimit,
  installWindowsRclone,
  installTransientSocketGuards
} = require('./lib/airdrive');
const {
  probeLanDirect,
  createSmartLoopbackRouter
} = require('./lib/lan-direct');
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
  readJson,
  appendLog,
  readRecentLogs
} = require('./lib/state');

function parseArgs(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (!a.startsWith('--')) continue;
    const k = a.slice(2);
    const next = argv[i + 1];
    if (!next || next.startsWith('--')) out[k] = true;
    else { out[k] = next; i++; }
  }
  return out;
}

async function ensureClientKey(keyPath) {
  if (await bridge.keygen.clientKeyExists(keyPath)) {
    const info = await bridge.keygen.inspectClientKey(keyPath);
    return info.publicKeyHex || info.publicKey || null;
  }
  const generated = await bridge.keygen.generateClientKey(keyPath);
  return generated.publicKeyHex || generated.publicKey || null;
}

function probeLocalHealth(localPort, timeoutMs = 20000) {
  return new Promise((resolve) => {
    const req = http.get(
      { host: '127.0.0.1', port: localPort, path: '/health', timeout: timeoutMs, headers: { connection: 'close' } },
      (res) => {
        res.resume();
        resolve(res.statusCode >= 200 && res.statusCode < 500);
      }
    );
    req.on('timeout', () => { req.destroy(); resolve(false); });
    req.on('error', () => resolve(false));
  });
}

function parseIrohRouteLine(line) {
  const text = String(line || '').trim();
  const m = text.match(/\[iroh\]\s+client\s+(?:(upgraded)\s+)?route=(DIRECT|RELAY)\b(?:\s+remote=(\S+))?(?:\s+rtt=([0-9.]+)ms)?/i);
  if (!m) return null;
  const rttNum = m[4] !== undefined ? Number(m[4]) : null;
  return {
    kind: m[2].toUpperCase(),
    remote: m[3] || null,
    rttMs: Number.isFinite(rttNum) ? rttNum : null,
    upgraded: Boolean(m[1]),
    updatedAt: new Date().toISOString()
  };
}

function classifyClientAuthLog(line) {
  const text = String(line || '');
  const low = text.toLowerCase();
  if (text.includes('เซิร์ฟเวอร์กำลังยืนยันตัวตนรายการอื่นอยู่')) return null;

  if (text.includes('ถูกปิดกั้นถาวร') || low.includes('p2pgate unlock') || (low.includes('locked_out') && !text.includes('ชั่วคราว'))) {
    return {
      code: 'REVOKED',
      title: 'Access Revoked / Blocked',
      message: 'This device was revoked or blocked by the server. Ask the server admin to Unblock it.'
    };
  }
  if (text.includes('ถูกปิดกั้นชั่วคราว')) {
    return {
      code: 'LOCKED_TEMP',
      title: 'Temporarily Locked',
      message: 'Too many failed attempts. Wait or ask the server admin to Unblock this device.'
    };
  }
  if (text.includes('ไม่ได้รับอนุญาตบนเซิร์ฟเวอร์')) {
    return {
      code: 'NOT_APPROVED',
      title: 'Device Not Approved',
      message: 'Server is in Strict Approved-Only mode. Copy your Device Key and approve it on the server.'
    };
  }
  if (text.includes('หมดอายุ')) {
    return {
      code: 'EXPIRED',
      title: 'Device Access Expired',
      message: 'This device approval expired on the server. Renew or re-approve it.'
    };
  }

  const isExplicitCredentialOrPolicyFailure =
    low.includes('pin/รหัสผ่านไม่ถูกต้อง') ||
    low.includes('pin อาจถูกเปลี่ยนใหม่') ||
    text.includes('เซิร์ฟเวอร์ปฏิเสธการเชื่อมต่อ') ||
    text.includes('ยังไม่ได้ตั้ง connection password') ||
    text.includes('ยังไม่ได้ตั้งรหัสผ่านสำรอง') ||
    text.includes('ไม่สามารถยืนยันแบบ two-step') ||
    low.includes('ประเภทของ pin/รหัสผ่านไม่ตรง') ||
    text.includes('target นี้ไม่อนุญาต') ||
    text.includes('เซิร์ฟเวอร์ไม่มี target ชื่อนี้') ||
    text.includes('การยืนยันฝั่งเซิร์ฟเวอร์ไม่ถูกต้อง') ||
    low.includes('status_declined');
  if (!isExplicitCredentialOrPolicyFailure) return null;

  return {
    code: 'AUTH_FAILED',
    title: 'Authentication Failed',
    message: 'Server declined authentication (password may have rotated). Re-pair with a fresh QR code.'
  };
}

async function createClientConsole(options = {}) {
  const stateDir = path.resolve(options.stateDir || defaultStateDir());
  fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 });

  let port = options.port !== undefined ? Number(options.port) : 18888;
  const token = options.token || createToken();
  const pin = String(crypto.randomInt(100000, 1000000));
  let openCode = crypto.randomBytes(6).toString('base64url');
  let pinFailures = 0;
  const keyPath = path.join(stateDir, 'client_key.json');
  const lastPairPath = path.join(stateDir, 'client-pair.json');
  const htmlPath = path.join(__dirname, 'ui', 'client-console.html');

  let publicKeyHex = await ensureClientKey(keyPath);

  let activeTunnels = [];
  let logs = [];
  let state = 'idle';
  let lastError = null;
  let authError = null;
  let hostName = null;
  let lastSpec = null;
  let irohRoute = null;
  let recoveryTimer = null;
  let recovering = false;
  let recoveryAttempts = 0;
  let lastAutoRecoveryAt = 0;
  let tunnelOpChain = Promise.resolve();
  function withTunnelLock(fn) {
    const next = tunnelOpChain.then(fn, fn);
    tunnelOpChain = next.catch(() => {});
    return next;
  }
  let activeShare = null;
  let shareLogs = [];
  const defaultTransport = resolveP2pGateTransport(options.transport);
  const p2pgateBinOverride = options.p2pgateBin;
  const enableLanDirect = options.enableLanDirect !== undefined ? Boolean(options.enableLanDirect) : true;
  const allowLoopbackLanDirect = Boolean(options.allowLoopbackLanDirect);
  let lanHostsHint = [];
  let allowPcAirDrive = true;
  let lastAnnouncedPeerShareActive = false;
  let peerShareTimer = null;
  let peerShareRetryTimer = null;
  const airDriveMounts = new Map();

  function unmountAllAirDrives() {
    for (const h of airDriveMounts.values()) {
      unmountWebDav(h);
    }
    airDriveMounts.clear();
  }

  async function remountActiveAirDrives() {
    const remounted = [];
    for (const [localPort, cur] of Array.from(airDriveMounts.entries())) {
      const oldTarget = cur && cur.target;
      await unmountWebDavAsync(cur);
      airDriveMounts.delete(localPort);
      const mRes = await mountWebDav({
        localPort,
        target: oldTarget || undefined,
        openExplorer: false,
        onExit: ({ child, target }) => {
          const curEntry = airDriveMounts.get(localPort);
          if (curEntry && curEntry.child === child) {
            airDriveMounts.delete(localPort);
            pushLog(`Air-Drive mount exited on ${target}`);
          }
        }
      });
      if (mRes.ok) {
        airDriveMounts.set(localPort, mRes);
        remounted.push({ localPort, target: mRes.target, method: mRes.method });
      }
    }
    return remounted;
  }

  function stopPeerShareTimers() {
    if (peerShareRetryTimer) {
      clearTimeout(peerShareRetryTimer);
      peerShareRetryTimer = null;
    }
    if (peerShareTimer) {
      clearInterval(peerShareTimer);
      peerShareTimer = null;
    }
  }

  function postPeerShareToConnectedHost(active, timeoutMs = 2000) {
    return new Promise((resolve) => {
      const filesTunnel = activeTunnels.find((t) => t.name === 'files') || activeTunnels[0];
      if (!filesTunnel || !/^[0-9a-f]{64}$/i.test(publicKeyHex || '')) {
        resolve(false);
        return;
      }
      const payload = { active: Boolean(active), publicKeyHex };
      if (active) {
        if (!activeShare || !(activeShare.displayPair || activeShare.pairString)) {
          resolve(false);
          return;
        }
        payload.pairCode = activeShare.displayPair || activeShare.pairString;
        payload.shareLabel = activeShare.shareLabel || path.basename(activeShare.shareDir || '') || 'p2pbeam';
        payload.accessMode = activeShare.accessMode || 'readonly';
        payload.hostName = activeShare.hostName || os.hostname();
        if (enableLanDirect && typeof activeShare.getLanDirectInfo === 'function') {
          const lanDirect = activeShare.getLanDirectInfo();
          if (lanDirect) payload.lanDirect = lanDirect;
        }
      }
      const raw = Buffer.from(JSON.stringify(payload), 'utf8');
      const req = http.request({
        hostname: '127.0.0.1',
        port: filesTunnel.p2pPort || filesTunnel.localPort,
        path: '/api/peer-share',
        method: 'POST',
        timeout: timeoutMs,
        headers: {
          'content-type': 'application/json',
          'content-length': raw.length,
          connection: 'close'
        }
      }, (resp) => {
        resp.resume();
        const ok = resp.statusCode >= 200 && resp.statusCode < 300;
        if (ok) lastAnnouncedPeerShareActive = Boolean(active);
        resolve(ok);
      });
      req.on('error', () => resolve(false));
      req.on('timeout', () => { req.destroy(); resolve(false); });
      req.end(raw);
    });
  }

  async function syncPeerShareNow({ forceOff = false } = {}) {
    if (peerShareRetryTimer) {
      clearTimeout(peerShareRetryTimer);
      peerShareRetryTimer = null;
    }
    const shouldBeActive = !forceOff && Boolean(activeShare) && allowPcAirDrive && activeTunnels.length > 0;
    if (!shouldBeActive) {
      stopPeerShareTimers();
      if (lastAnnouncedPeerShareActive && activeTunnels.length > 0) {
        lastAnnouncedPeerShareActive = false;
        await postPeerShareToConnectedHost(false, 1500);
      }
      return false;
    }
    if (!peerShareTimer) {
      peerShareTimer = setInterval(() => {
        if (activeShare && allowPcAirDrive && activeTunnels.length > 0) {
          postPeerShareToConnectedHost(true, 2500).catch(() => {});
        } else {
          stopPeerShareTimers();
        }
      }, 20_000);
      if (peerShareTimer.unref) peerShareTimer.unref();
    }
    const ok = await postPeerShareToConnectedHost(true, 3000);
    if (!ok && activeShare && allowPcAirDrive && activeTunnels.length > 0) {
      peerShareRetryTimer = setTimeout(() => {
        peerShareRetryTimer = null;
        if (activeShare && allowPcAirDrive && activeTunnels.length > 0) {
          postPeerShareToConnectedHost(true, 3000).catch(() => {});
        }
      }, 2500);
      if (peerShareRetryTimer.unref) peerShareRetryTimer.unref();
    }
    return ok;
  }

  function pushLog(msg) {
    const line = `[${new Date().toISOString()}] ${msg}`;
    logs.push(line);
    if (logs.length > 150) logs.shift();
    appendLog(stateDir, 'client', msg);
  }

  function pushShareLog(msg) {
    const line = `[${new Date().toISOString()}] ${msg}`;
    shareLogs.push(line);
    if (shareLogs.length > 80) shareLogs.shift();
  }

  function formatShareStatus() {
    if (!activeShare) return null;
    const stats = activeShare.getStats ? activeShare.getStats() : { transferCount: 0, recentTransfers: [] };
    return {
      shareDir: activeShare.shareDir,
      accessMode: activeShare.accessMode,
      shareGeneration: activeShare.shareGeneration || 1,
      shareLabel: activeShare.shareLabel || path.basename(activeShare.shareDir || '') || 'p2pbeam',
      webdavUrl: `http://127.0.0.1:${activeShare.clientPort || 18894}/dav/`,
      hostName: activeShare.hostName,
      fileSharePort: activeShare.fileSharePort,
      clientPort: activeShare.clientPort,
      startedAt: activeShare.startedAt,
      ephemeral: Boolean(activeShare.ephemeral),
      ttlMs: activeShare.ttlMs || null,
      expiresAt: activeShare.expiresAt || null,
      pairString: activeShare.pairString,
      legacyPairString: activeShare.legacyPairString,
      displayPair: activeShare.displayPair,
      qrRows: activeShare.qrRows,
      qrSize: activeShare.qrSize,
      qrSvg: activeShare.qrSvg,
      transferCount: stats.transferCount,
      recentTransfers: stats.recentTransfers,
      logs: shareLogs.slice(-30)
    };
  }

  async function stopActiveShare() {
    stopPeerShareTimers();
    const cur = activeShare;
    activeShare = null;
    if (lastAnnouncedPeerShareActive && activeTunnels.length > 0) {
      lastAnnouncedPeerShareActive = false;
      await postPeerShareToConnectedHost(false, 1500);
    }
    if (!cur) return;
    try { await cur.close('manual'); } catch {}
    pushShareLog('[share] stopped');
    pushLog('stopped local file share');
  }

  function stopRecoveryMonitor() {
    if (recoveryTimer) {
      clearInterval(recoveryTimer);
      recoveryTimer = null;
    }
  }

  function startRecoveryMonitor() {
    stopRecoveryMonitor();
    recoveryTimer = setInterval(async () => {
      if (authError || state === 'declined') return;
      if (recovering || state !== 'connected' || !lastSpec || activeTunnels.length === 0) return;
      const snapshot = activeTunnels;
      let deadListener = false;
      for (const t of snapshot) {
        if (t.session && t.session.muxActive === true) {
          t.everMuxActive = true;
        }
        const probePort = t.p2pPort || t.localPort;
        const up = await probeTcpPort(probePort, 600);
        if (!up) {
          deadListener = true;
          break;
        }
        if (
          t.everMuxActive &&
          t.session &&
          t.session.muxActive === false &&
          (t.session.activeConnections || 0) === 0 &&
          !t.probingDrop
        ) {
          t.probingDrop = true;
          t.everMuxActive = false;
          pushLog(`mux carrier closed on ${t.name}; probing tunnel status`);
          void probeLocalHealth(probePort, 20000).catch(() => {}).finally(() => {
            t.probingDrop = false;
          });
        }
      }
      if (!deadListener) {
        recoveryAttempts = 0;
        return;
      }
      if (recovering || authError || state !== 'connected' || !lastSpec || activeTunnels !== snapshot) return;
      recovering = true;
      recoveryAttempts += 1;
      state = 'recovering';
      pushLog(`local listener down; auto-recovery attempt ${recoveryAttempts}/5`);
      try {
        await connectFromPair(lastSpec.pair, lastSpec.credential, {
          keepSpec: true,
          forceReconnect: true,
          transport: lastSpec.transport,
          remote: lastSpec.remote,
          remoteAddr: lastSpec.remoteAddr
        });
        recoveryAttempts = 0;
        pushLog('auto-recovery succeeded');
      } catch (err) {
        lastError = `auto-recovery failed (${recoveryAttempts}/5): ${err.message}`;
        pushLog(lastError);
        if (recoveryAttempts >= 5) {
          state = 'error';
          stopRecoveryMonitor();
        }
      } finally {
        recovering = false;
      }
    }, 3000);
    if (recoveryTimer.unref) recoveryTimer.unref();
  }

  async function triggerAutoRecovery(reason) {
    if (recovering || authError || state !== 'connected' || !lastSpec || activeTunnels.length === 0) return;
    const now = Date.now();
    if (now - lastAutoRecoveryAt < 15_000) return;
    lastAutoRecoveryAt = now;
    recovering = true;
    state = 'recovering';
    pushLog(`stale tunnel detected (${reason}); auto-reconnecting`);
    try {
      await connectFromPair(lastSpec.pair, lastSpec.credential, {
        keepSpec: true,
        forceReconnect: true,
        transport: lastSpec.transport,
        remote: lastSpec.remote,
        remoteAddr: lastSpec.remoteAddr
      });
      recoveryAttempts = 0;
      pushLog('stale tunnel auto-reconnect succeeded');
    } catch (err) {
      lastError = `auto-reconnect failed: ${err.message}`;
      pushLog(lastError);
    } finally {
      recovering = false;
    }
  }

  async function disconnectAllUnlocked(clearSpec = true, opts = {}) {
    stopPeerShareTimers();
    if (opts.announcePeerShareOff !== false && lastAnnouncedPeerShareActive && activeTunnels.length > 0) {
      lastAnnouncedPeerShareActive = false;
      await postPeerShareToConnectedHost(false, 1200);
    } else if (opts.announcePeerShareOff !== false) {
      lastAnnouncedPeerShareActive = false;
    }
    unmountAllAirDrives();
    stopRecoveryMonitor();
    authError = null;
    irohRoute = null;
    if (clearSpec) lastSpec = null;
    const list = activeTunnels;
    activeTunnels = [];
    for (const t of list) {
      t.closed = true;
      if (t.lanRetryTimer) {
        clearTimeout(t.lanRetryTimer);
        t.lanRetryTimer = null;
      }
      if (t.router) {
        try { await t.router.close(); } catch {}
      }
      try { await t.session.close(); } catch {}
    }
    state = 'idle';
    hostName = null;
    if (clearSpec) pushLog('disconnected all tunnels');
  }

  function disconnectAll(clearSpec = true, opts = {}) {
    return withTunnelLock(() => disconnectAllUnlocked(clearSpec, opts));
  }

  function startIrohClientSession(cfg, sessionOpts = {}) {
    return new Promise((resolve, reject) => {
      const targetName = sessionOpts.target || cfg.target || 'files';
      const irohCfgPath = path.join(stateDir, `iroh-client.${targetName}.${cfg.localPort}.json`);
      writeJsonPrivate(irohCfgPath, cfg);

      const p2p = resolveP2pGateCommand(p2pgateBinOverride, { transport: 'iroh' });
      const transportArgs = buildGateTransportArgs({
        transport: 'iroh',
        remote: sessionOpts.remote,
        remoteAddr: sessionOpts.remoteAddr
      });
      const childArgs = p2p.prefix.concat(
        ['client', '--config', irohCfgPath, '--target', targetName, '--port', String(cfg.localPort), '--mux'],
        transportArgs,
        ['--pin-stdin']
      );

      const logFn = typeof sessionOpts.log === 'function' ? sessionOpts.log : () => {};
      const child = spawn(p2p.bin, childArgs, {
        cwd: __dirname,
        stdio: ['pipe', 'pipe', 'pipe'],
        windowsHide: true
      });

      let settled = false;
      let stdoutBuf = '';
      let stderrBuf = '';
      let stderrLineBuf = '';
      const session = {
        muxActive: false,
        activeConnections: 0,
        transport: 'iroh',
        pid: child.pid,
        close: async () => {
          if (child.exitCode === null && !child.killed) {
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
          }
          try { if (fs.existsSync(irohCfgPath)) fs.unlinkSync(irohCfgPath); } catch {}
        }
      };

      const startupTimer = setTimeout(() => {
        if (!settled) {
          settled = true;
          void session.close();
          reject(new Error(`iroh QUIC client startup timed out${stderrBuf.trim() ? ': ' + stderrBuf.trim() : ''}`));
        }
      }, 15_000);
      if (startupTimer.unref) startupTimer.unref();

      child.stdout.on('data', (chunk) => {
        stdoutBuf += String(chunk);
        const lines = stdoutBuf.split(/\r?\n/);
        stdoutBuf = lines.pop();
        for (const line of lines) {
          const trimmed = line.trim();
          if (!trimmed) continue;
          logFn(trimmed);
          if (!settled && trimmed.startsWith('{')) {
            try {
              const parsed = JSON.parse(trimmed);
              if (parsed && parsed.ok) {
                settled = true;
                clearTimeout(startupTimer);
                session.muxActive = true;
                logFn(`TUNNEL READY (iroh QUIC -> 127.0.0.1:${parsed.localPort || cfg.localPort})`);
                resolve(session);
              }
            } catch {}
          }
        }
      });

      child.stderr.on('data', (chunk) => {
        const text = String(chunk);
        stderrBuf += text;
        stderrLineBuf += text;
        const lines = stderrLineBuf.split(/\r?\n/);
        stderrLineBuf = lines.pop();
        for (const line of lines) {
          const trimmed = line.trim();
          if (!trimmed) continue;
          const parsedRoute = parseIrohRouteLine(trimmed);
          if (parsedRoute) {
            irohRoute = parsedRoute;
          }
          logFn(trimmed);
        }
      });

      child.on('error', (err) => {
        session.muxActive = false;
        if (!settled) {
          settled = true;
          clearTimeout(startupTimer);
          void session.close();
          reject(err);
        }
      });

      child.on('exit', (code) => {
        session.muxActive = false;
        if (!settled) {
          settled = true;
          clearTimeout(startupTimer);
          void session.close();
          const detail = stderrBuf.trim() || `exited with code ${code}`;
          reject(new Error(detail));
        }
      });

      if (sessionOpts.credential) {
        try { child.stdin.write(String(sessionOpts.credential) + '\n'); } catch {}
      }
      try { child.stdin.end(); } catch {}
    });
  }

  async function connectFromPairUnlocked(pair, overridePassword, opts = {}) {
    const effectiveTransport = resolveP2pGateTransport(
      opts.transport !== undefined
        ? opts.transport
        : (pair.transport !== undefined ? pair.transport : defaultTransport)
    );
    const effectiveRemote = (opts.remote && String(opts.remote).trim())
      || pair.irohEndpointId
      || undefined;
    const effectiveRemoteAddr = (opts.remoteAddr && String(opts.remoteAddr).trim())
      || pair.irohDirectAddr
      || undefined;

    const sameHost = Boolean(
      lastSpec &&
      lastSpec.pair &&
      lastSpec.pair.masterSecret === pair.masterSecret &&
      (lastSpec.transport || 'hyperdht') === effectiveTransport
    );
    if (sameHost && state === 'connected' && activeTunnels.length > 0 && !opts.forceReconnect) {
      let allHealthy = true;
      for (const t of activeTunnels) {
        if (!(await probeTcpPort(t.localPort, 600))) {
          allHealthy = false;
          break;
        }
      }
      if (allHealthy) {
        if (pair.name) hostName = pair.name;
        if (activeShare) syncPeerShareNow().catch(() => {});
        pushLog(`reused active tunnel for ${hostName || 'peer'} (${effectiveTransport})`);
        return;
      }
    }
    await disconnectAllUnlocked(!opts.keepSpec, { announcePeerShareOff: !sameHost });
    state = 'connecting';
    lastError = null;
    authError = null;
    irohRoute = null;
    hostName = pair.name || null;

    const credential = overridePassword || pair.password || undefined;
    lastSpec = {
      pair,
      credential,
      transport: effectiveTransport,
      remote: effectiveRemote,
      remoteAddr: effectiveRemoteAddr
    };
    const started = [];

    try {
      const fetchP2pHealth = (p2pPort) => new Promise((resolve) => {
        const req = http.get(
          { hostname: '127.0.0.1', port: p2pPort, path: '/health', timeout: 2500, headers: { connection: 'close' } },
          (res) => {
            const chunks = [];
            res.on('data', (c) => chunks.push(c));
            res.on('end', () => {
              if (res.statusCode !== 200) { resolve(null); return; }
              try { resolve(JSON.parse(Buffer.concat(chunks).toString('utf8'))); } catch { resolve(null); }
            });
            res.on('error', () => resolve(null));
          }
        );
        req.on('error', () => resolve(null));
        req.on('timeout', () => { req.destroy(); resolve(null); });
      });

      const tryUpgradeTunnelLanDirect = async (tunnelEntry, allowRetry = true) => {
        if (!enableLanDirect || !tunnelEntry || tunnelEntry.closed || !tunnelEntry.router) return false;
        const health = await fetchP2pHealth(tunnelEntry.p2pPort);
        if (tunnelEntry.closed) return false;
        if (health && health.lanDirect) {
          const probe = await probeLanDirect(health.lanDirect, {
            timeoutMs: 1500,
            allowLoopback: allowLoopbackLanDirect
          });
          if (probe.ok && !tunnelEntry.closed) {
            tunnelEntry.router.setLanDirect(probe);
            tunnelEntry.transport = 'lan-direct';
            tunnelEntry.lanHost = probe.host;
            pushLog(`upgraded ${tunnelEntry.name} to LAN Direct (${probe.host}:${probe.port}, ${probe.rttMs}ms)`);
            return true;
          }
        } else if (allowRetry && !tunnelEntry.closed) {
          tunnelEntry.lanRetryTimer = setTimeout(() => {
            tunnelEntry.lanRetryTimer = null;
            tryUpgradeTunnelLanDirect(tunnelEntry, false).catch(() => {});
          }, 1500);
          if (tunnelEntry.lanRetryTimer.unref) tunnelEntry.lanRetryTimer.unref();
        }
        return false;
      };

      for (const target of pair.targets) {
        const p2pPort = await findFreeLoopbackPort();
        const cfg = bridge.quickstart.createClientPasswordConfig({
          masterSecret: pair.masterSecret,
          clientKeyPath: keyPath,
          localPort: p2pPort
        });
        cfg.target = target.name;

        let tunnelEntry = null;
        const baseTransportLabel = effectiveTransport === 'iroh' ? 'iroh' : 'p2p';
        const onSessionLog = (line) => {
          pushLog(`[${target.name}] ${line}`);
          const text = String(line || '');
          if (/\b(TARGET |COMPRESS |MUX |TUNNEL )/.test(text) && !/not available|failed|error/i.test(text)) {
            authError = null;
            if (state === 'declined') state = 'connected';
            if (tunnelEntry) {
              tunnelEntry.consecutiveDialFailures = 0;
              if (enableLanDirect && tunnelEntry.transport !== 'lan-direct' && !tunnelEntry.lanRetryTimer && !tunnelEntry.closed) {
                tunnelEntry.lanRetryTimer = setTimeout(() => {
                  tunnelEntry.lanRetryTimer = null;
                  tryUpgradeTunnelLanDirect(tunnelEntry, false).catch(() => {});
                }, 1500);
                if (tunnelEntry.lanRetryTimer.unref) tunnelEntry.lanRetryTimer.unref();
              }
            }
          }
          if (text.includes('tunnel failed after trying slots') && tunnelEntry && !tunnelEntry.closed) {
            tunnelEntry.consecutiveDialFailures = (tunnelEntry.consecutiveDialFailures || 0) + 1;
            if (tunnelEntry.consecutiveDialFailures >= 2) {
              void triggerAutoRecovery(`repeated dial failure on ${target.name}`);
            }
          }
          const detected = classifyClientAuthLog(text);
          if (detected) {
            authError = { ...detected, raw: text, at: new Date().toISOString() };
            lastError = detected.message;
            if (['REVOKED', 'NOT_APPROVED', 'EXPIRED', 'LOCKED_TEMP'].includes(detected.code)) {
              state = 'declined';
              stopRecoveryMonitor();
            }
          }
        };

        pushLog(`starting mux tunnel target=${target.name} transport=${effectiveTransport} -> 127.0.0.1:${target.localPort}`);
        const session = effectiveTransport === 'iroh'
          ? await startIrohClientSession(cfg, {
              target: target.name,
              credential,
              remote: effectiveRemote,
              remoteAddr: effectiveRemoteAddr,
              log: onSessionLog
            })
          : await bridge.client.startClient(cfg, {
              target: target.name,
              credential,
              mux: true,
              log: onSessionLog
            });

        let listenPort = target.localPort;
        let router;
        try {
          try {
            router = await createSmartLoopbackRouter({
              p2pPort,
              localPort: listenPort,
              onProxyError: (err, stage) => {
                pushLog(`proxy error on ${target.name} (${stage}): ${(err && (err.code || err.message)) || 'unknown'}`);
              },
              onFallback: () => {
                if (tunnelEntry) {
                  tunnelEntry.transport = baseTransportLabel;
                  tunnelEntry.lanHost = null;
                }
                pushLog(`LAN Direct dropped on ${target.name}; fell back to ${baseTransportLabel}`);
                if (tunnelEntry && enableLanDirect && !tunnelEntry.closed && !tunnelEntry.lanRetryTimer) {
                  tunnelEntry.lanRetryTimer = setTimeout(() => {
                    tunnelEntry.lanRetryTimer = null;
                    tryUpgradeTunnelLanDirect(tunnelEntry, false).catch(() => {});
                  }, 10_000);
                  if (tunnelEntry.lanRetryTimer.unref) tunnelEntry.lanRetryTimer.unref();
                }
              }
            });
          } catch (bindErr) {
            if (!bindErr || bindErr.code !== 'EADDRINUSE') throw bindErr;
            const freePort = await findFreeLoopbackPort();
            pushLog(`port ${listenPort} is already in use; binding ${target.name} to 127.0.0.1:${freePort}`);
            listenPort = freePort;
            router = await createSmartLoopbackRouter({
              p2pPort,
              localPort: listenPort,
              onProxyError: (err, stage) => {
                pushLog(`proxy error on ${target.name} (${stage}): ${(err && (err.code || err.message)) || 'unknown'}`);
              },
              onFallback: () => {
                if (tunnelEntry) {
                  tunnelEntry.transport = baseTransportLabel;
                  tunnelEntry.lanHost = null;
                }
                pushLog(`LAN Direct dropped on ${target.name}; fell back to ${baseTransportLabel}`);
                if (tunnelEntry && enableLanDirect && !tunnelEntry.closed && !tunnelEntry.lanRetryTimer) {
                  tunnelEntry.lanRetryTimer = setTimeout(() => {
                    tunnelEntry.lanRetryTimer = null;
                    tryUpgradeTunnelLanDirect(tunnelEntry, false).catch(() => {});
                  }, 10_000);
                  if (tunnelEntry.lanRetryTimer.unref) tunnelEntry.lanRetryTimer.unref();
                }
              }
            });
          }
        } catch (routerErr) {
          try { await session.close(); } catch {}
          throw routerErr;
        }

        tunnelEntry = {
          name: target.name,
          localPort: listenPort,
          p2pPort,
          router,
          transport: baseTransportLabel,
          lanHost: null,
          closed: false,
          lanRetryTimer: null,
          url: `http://127.0.0.1:${listenPort}`,
          session,
          everMuxActive: false,
          probingDrop: false,
          consecutiveDialFailures: 0
        };
        started.push(tunnelEntry);
      }

      activeTunnels = started;
      state = 'connected';
      startRecoveryMonitor();
      for (const t of activeTunnels) {
        tryUpgradeTunnelLanDirect(t, true).catch(() => {});
      }
      syncPeerShareNow().catch(() => {});
      writeJsonPrivate(lastPairPath, {
        name: pair.name || null,
        targets: pair.targets,
        connectedAt: new Date().toISOString()
      });
    } catch (err) {
      const cleanup = [...started, ...activeTunnels.filter((t) => !started.includes(t))];
      for (const t of cleanup) {
        t.closed = true;
        if (t.lanRetryTimer) {
          clearTimeout(t.lanRetryTimer);
          t.lanRetryTimer = null;
        }
        if (t.router) {
          try { await t.router.close(); } catch {}
        }
        try { await t.session.close(); } catch {}
      }
      activeTunnels = [];
      state = 'error';
      lastError = err.message || String(err);
      pushLog(`connect failed: ${lastError}`);
      throw err;
    }
  }

  function connectFromPair(pair, overridePassword, opts = {}) {
    return withTunnelLock(() => connectFromPairUnlocked(pair, overridePassword, opts));
  }

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url || '/', `http://127.0.0.1:${port}`);
    const pathname = url.pathname;

    if (req.method === 'GET' && pathname === '/') {
      if (!isAllowedHost(req, port)) {
        res.writeHead(403, { 'content-type': 'text/plain' });
        res.end('Forbidden Host');
        return;
      }
      sendHtml(res, fs.readFileSync(htmlPath, 'utf8'));
      return;
    }

    if (req.method === 'GET' && pathname === '/open') {
      if (!isAllowedHost(req, port)) {
        res.writeHead(403, { 'content-type': 'text/plain' });
        res.end('Forbidden Host');
        return;
      }
      const code = url.searchParams.get('code') || '';
      if (!openCode || code !== openCode) {
        sendHtml(res, '<!doctype html><meta charset="utf-8"><body style="font-family:system-ui;background:#0b1220;color:#e8eefc;padding:2rem"><h2>Code expired</h2><p>Go to <a href="/" style="color:#60a5fa">/</a> and enter the 6-digit PIN shown in your terminal.</p></body>');
        return;
      }
      openCode = null;
      sendHtml(res, `<!doctype html><meta charset="utf-8"><script>sessionStorage.setItem('p2pbeam.client.token',${JSON.stringify(token)});location.replace('/');</script>`);
      return;
    }

    if (req.method === 'POST' && pathname === '/api/login') {
      if (!isAllowedHost(req, port)) {
        sendJson(res, 403, { ok: false, error: 'FORBIDDEN_HOST' });
        return;
      }
      if (pinFailures >= 5) {
        sendJson(res, 429, { ok: false, error: 'too many wrong PIN attempts; restart client-ui' });
        return;
      }
      const body = await readJsonBody(req);
      const input = String(body.pin || '').trim();
      if (input === pin || input === token) {
        pinFailures = 0;
        sendJson(res, 200, { ok: true, token });
      } else {
        pinFailures += 1;
        sendJson(res, 401, { ok: false, error: `invalid PIN (${5 - pinFailures} tries left)` });
      }
      return;
    }

    if (!pathname.startsWith('/api/')) {
      sendJson(res, 404, { ok: false, error: 'NOT_FOUND' });
      return;
    }

    if (!guardApiRequest(req, res, port, token)) return;

    try {
      if (req.method === 'GET' && pathname === '/api/status') {
        const tunnels = await Promise.all(activeTunnels.map(async (t) => {
          const m = airDriveMounts.get(t.localPort);
          return {
            name: t.name,
            localPort: t.localPort,
            url: t.url,
            transport: t.transport || 'p2p',
            lanHost: t.lanHost || null,
            muxActive: t.session.muxActive,
            activeConnections: t.session.activeConnections,
            listening: await probeTcpPort(t.localPort),
            mount: m
              ? {
                  mounted: true,
                  target: m.target,
                  method: m.method,
                  mountMode: m.mountMode || 'network',
                  syncStatus: await getRcloneMountSyncStatus(m)
                }
              : { mounted: false, target: null, method: null, mountMode: null, syncStatus: null }
          };
        }));

        sendJson(res, 200, {
          ok: true,
          state,
          hostName,
          publicKeyHex,
          defaultTransport,
          activeTransport: lastSpec ? lastSpec.transport : null,
          irohRoute,
          lastError,
          authError,
          canMount: canMountLocally(),
          airDrive: canMountLocally() ? await getAirDriveCapabilities() : null,
          allowPcAirDrive,
          tunnels,
          lastSaved: readJson(lastPairPath, null),
          shareActive: Boolean(activeShare),
          shareSummary: activeShare ? {
            shareDir: activeShare.shareDir,
            accessMode: activeShare.accessMode,
            hostName: activeShare.hostName,
            displayPair: activeShare.displayPair,
            expiresAt: activeShare.expiresAt || null,
            transferCount: activeShare.getStats ? activeShare.getStats().transferCount : 0
          } : null,
          logs
        });
        return;
      }

      if (req.method === 'GET' && pathname === '/api/logs') {
        sendJson(res, 200, {
          ok: true,
          logs,
          persisted: readRecentLogs(stateDir, 120)
        });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/logs/clear') {
        logs = [];
        sendJson(res, 200, { ok: true, logs });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/preview') {
        const body = await readJsonBody(req, 128 * 1024);
        const input = String(body.input || '').trim();
        if (!input) {
          sendJson(res, 400, { ok: false, error: 'pairing string or bundle is required' });
          return;
        }
        const encrypted = isEncryptedPairInput(input);
        if (encrypted && !body.passphrase) {
          sendJson(res, 200, { ok: true, encrypted: true, needsPassphrase: true });
          return;
        }
        const pair = encrypted ? decryptPairBundle(input, body.passphrase) : decodePair(input);
        const previewTransport = resolveP2pGateTransport(pair.transport || defaultTransport);
        sendJson(res, 200, {
          ok: true,
          encrypted,
          needsPassphrase: false,
          hostName: pair.name || 'Unnamed Server',
          targets: pair.targets,
          hasPassword: Boolean(pair.password),
          transport: previewTransport,
          irohEndpointId: pair.irohEndpointId || null,
          irohDirectAddr: pair.irohDirectAddr || null
        });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/connect') {
        const body = await readJsonBody(req, 128 * 1024);
        const input = body.input;
        if (!input) {
          sendJson(res, 400, { ok: false, error: 'pairing string or bundle is required' });
          return;
        }
        const pair = isEncryptedPairInput(input)
          ? decryptPairBundle(input, body.passphrase)
          : decodePair(input);

        await connectFromPair(pair, body.password || null, {
          transport: body.transport !== undefined && body.transport !== '' ? body.transport : undefined,
          remote: body.remote !== undefined && body.remote !== '' ? body.remote : undefined,
          remoteAddr: body.remoteAddr !== undefined && body.remoteAddr !== '' ? body.remoteAddr : undefined
        });
        sendJson(res, 200, {
          ok: true,
          state,
          transport: lastSpec ? lastSpec.transport : defaultTransport,
          tunnels: activeTunnels.map((t) => ({
            name: t.name,
            localPort: t.localPort,
            url: t.url,
            transport: t.transport || 'p2p'
          }))
        });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/disconnect') {
        await disconnectAll();
        sendJson(res, 200, { ok: true, state });
        return;
      }

      if (req.method === 'GET' && pathname === '/api/share/status') {
        sendJson(res, 200, { ok: true, active: Boolean(activeShare), allowPcAirDrive, share: formatShareStatus() });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/share/pc-airdrive') {
        const body = await readJsonBody(req);
        allowPcAirDrive = body.allow !== false;
        await syncPeerShareNow({ forceOff: !allowPcAirDrive });
        sendJson(res, 200, { ok: true, allowPcAirDrive });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/share/update') {
        const body = await readJsonBody(req);
        if (!activeShare) {
          sendJson(res, 409, { ok: false, error: 'NO_ACTIVE_SHARE' });
          return;
        }
        if (body.allowPcAirDrive !== undefined) {
          allowPcAirDrive = Boolean(body.allowPcAirDrive);
        }
        if (Array.isArray(body.lanHosts)) {
          lanHostsHint = body.lanHosts;
          if (activeShare.setLanHosts) activeShare.setLanHosts(lanHostsHint);
        }
        activeShare.reconfigure({
          dir: body.dir !== undefined ? String(body.dir).trim() : undefined,
          accessMode: body.accessMode !== undefined ? String(body.accessMode).trim() : undefined
        });
        if (body.ttl !== undefined && activeShare.resetTtl) {
          activeShare.resetTtl(body.ttl);
        }
        syncPeerShareNow().catch(() => {});
        sendJson(res, 200, { ok: true, active: true, hotSwapped: true, allowPcAirDrive, share: formatShareStatus() });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/share/start') {
        const body = await readJsonBody(req);
        const dir = String(body.dir || '').trim();
        if (!dir) {
          sendJson(res, 400, { ok: false, error: 'dir is required' });
          return;
        }
        if (body.allowPcAirDrive !== undefined) {
          allowPcAirDrive = Boolean(body.allowPcAirDrive);
        }
        if (Array.isArray(body.lanHosts)) {
          lanHostsHint = body.lanHosts;
          if (activeShare && activeShare.setLanHosts) activeShare.setLanHosts(lanHostsHint);
        }
        if (activeShare && body.reuseTunnel === true && body.rotate !== true) {
          activeShare.reconfigure({ dir, accessMode: body.accessMode || activeShare.accessMode });
          syncPeerShareNow().catch(() => {});
          sendJson(res, 200, { ok: true, active: true, hotSwapped: true, allowPcAirDrive, share: formatShareStatus() });
          return;
        }
        await stopActiveShare();
        shareLogs = [];
        const freshCode = body.freshCode !== false;
        const phoneShareStateDir = path.join(stateDir, 'phone-share-state');
        if (body.rotate === true) {
          try { fs.rmSync(phoneShareStateDir, { recursive: true, force: true }); } catch {}
        }
        let startedRef = null;
        startedRef = await startQuickShare({
          dir,
          accessMode: body.accessMode || 'readonly',
          transport: body.transport || defaultTransport,
          p2pgateBin: p2pgateBinOverride,
          hostName: (body.hostName && String(body.hostName).trim()) || os.hostname(),
          ephemeral: freshCode,
          stateDir: freshCode ? undefined : phoneShareStateDir,
          persist: !freshCode,
          compact: true,
          tempBaseDir: path.join(stateDir, 'tmp'),
          ttl: body.ttl || undefined,
          maxFileMb: body.maxFileMb,
          dailyQuotaMb: body.dailyQuotaMb,
          startGate: body.startGate !== false,
          lanHosts: lanHostsHint,
          enableLanDirect,
          allowLoopbackLanDirect,
          onLog: (scope, msg) => {
            pushShareLog(`[${scope}] ${msg}`);
            pushLog(`[share:${scope}] ${msg}`);
          },
          onClose: (reason) => {
            if (reason === 'ttl') {
              pushLog('local file share auto-stopped (TTL expired)');
              pushShareLog('[share] auto-stopped (timer expired)');
            }
            if (activeShare === startedRef) {
              activeShare = null;
              syncPeerShareNow({ forceOff: true }).catch(() => {});
            }
          }
        });
        activeShare = startedRef;
        syncPeerShareNow().catch(() => {});
        sendJson(res, 200, { ok: true, active: true, hotSwapped: false, allowPcAirDrive, share: formatShareStatus() });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/share/stop') {
        await stopActiveShare();
        sendJson(res, 200, { ok: true, active: false });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/identity/reset') {
        const body = await readJsonBody(req);
        await disconnectAll(true);
        if (body.stopShare !== false) {
          await stopActiveShare();
        }
        try { if (fs.existsSync(keyPath)) fs.unlinkSync(keyPath); } catch {}
        try { if (fs.existsSync(lastPairPath)) fs.unlinkSync(lastPairPath); } catch {}
        const gen = await bridge.keygen.generateClientKey(keyPath);
        publicKeyHex = gen.publicKeyHex || gen.publicKey || '';
        pushLog('reset client identity keypair -> ' + publicKeyHex.slice(0, 12));
        sendJson(res, 200, { ok: true, publicKeyHex });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/airdrive/mount') {
        const body = await readJsonBody(req);
        const reqPort = body.localPort ? Number(body.localPort) : null;
        const tunnel = reqPort
          ? activeTunnels.find((t) => t.localPort === reqPort)
          : activeTunnels[0];
        if (!tunnel) {
          sendJson(res, 409, { ok: false, error: 'NO_ACTIVE_TUNNEL' });
          return;
        }
        const existing = airDriveMounts.get(tunnel.localPort);
        if (existing && !body.dryRun) {
          sendJson(res, 200, {
            ok: true,
            alreadyMounted: true,
            localPort: tunnel.localPort,
            target: existing.target,
            method: existing.method,
            mountMode: existing.mountMode || 'network',
            davUrl: existing.davUrl
          });
          return;
        }
        const mRes = await mountWebDav({
          localPort: tunnel.localPort,
          target: body.target || undefined,
          mountMode: body.mountMode || undefined,
          openExplorer: body.openExplorer !== false,
          dryRun: Boolean(body.dryRun),
          onExit: ({ child, target }) => {
            const curEntry = airDriveMounts.get(tunnel.localPort);
            if (curEntry && curEntry.child === child) {
              airDriveMounts.delete(tunnel.localPort);
              pushLog(`Air-Drive mount exited unexpectedly on ${target}`);
            }
          }
        });
        if (!mRes.ok) {
          sendJson(res, 400, {
            ok: false,
            error: mRes.error || 'MOUNT_FAILED',
            hint: mRes.hint || null,
            davUrl: mRes.davUrl || `http://127.0.0.1:${tunnel.localPort}/dav/`
          });
          return;
        }
        if (!body.dryRun) {
          airDriveMounts.set(tunnel.localPort, mRes);
          pushLog(`Air-Drive mounted (${mRes.method}, ${mRes.mountMode || 'network'}) on ${mRes.target} -> ${mRes.davUrl}`);
        }
        sendJson(res, 200, {
          ok: true,
          localPort: tunnel.localPort,
          target: mRes.target,
          method: mRes.method,
          mountMode: mRes.mountMode || 'network',
          davUrl: mRes.davUrl,
          dryRun: Boolean(body.dryRun)
        });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/airdrive/unmount') {
        const body = await readJsonBody(req);
        const reqPort = body.localPort ? Number(body.localPort) : null;
        if (reqPort) {
          const cur = airDriveMounts.get(reqPort);
          if (cur) {
            await unmountWebDavAsync(cur);
            airDriveMounts.delete(reqPort);
            pushLog(`Air-Drive unmounted on ${cur.target}`);
          }
        } else {
          const entries = Array.from(airDriveMounts.values());
          airDriveMounts.clear();
          for (const cur of entries) {
            await unmountWebDavAsync(cur);
          }
        }
        sendJson(res, 200, { ok: true });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/airdrive/unlock-limit') {
        const body = await readJsonBody(req);
        const dryRun = Boolean(body.dryRun);
        const r = await unlockWindowsWebClientLimit({ dryRun });
        if (!r.ok) {
          sendJson(res, (r.cancelled || process.platform !== 'win32') ? 400 : 500, r);
          return;
        }
        const remounted = dryRun ? [] : await remountActiveAirDrives();
        if (!dryRun) {
          pushLog('Unlocked Windows WebClient limit to 4 GB');
        }
        sendJson(res, 200, { ...r, remounted });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/airdrive/install-rclone') {
        const body = await readJsonBody(req);
        const dryRun = Boolean(body.dryRun);
        const r = await installWindowsRclone({ dryRun });
        if (!r.ok) {
          sendJson(res, process.platform !== 'win32' ? 400 : 500, r);
          return;
        }
        const remounted = (!dryRun && r.status && r.status.rcloneReady)
          ? await remountActiveAirDrives()
          : [];
        if (!dryRun) {
          pushLog(`Installed managed rclone at ${r.rclonePath}`);
        }
        sendJson(res, 200, { ...r, remounted });
        return;
      }

      sendJson(res, 404, { ok: false, error: 'NOT_FOUND' });
    } catch (err) {
      sendJson(res, 400, { ok: false, error: err.message || String(err) });
    }
  });

  await new Promise((resolve) => server.listen(port, '127.0.0.1', resolve));
  const actualPort = server.address().port;
  port = actualPort;

  return {
    server,
    port: actualPort,
    token,
    pin,
    url: `http://127.0.0.1:${actualPort}/#t=${token}`,
    openUrl: `http://127.0.0.1:${actualPort}/open?code=${openCode}`,
    get publicKeyHex() { return publicKeyHex; },
    async close() {
      stopPeerShareTimers();
      await stopActiveShare();
      await disconnectAll();
      await new Promise((resolve) => server.close(resolve));
    }
  };
}

if (require.main === module) {
  installTransientSocketGuards({ label: 'console-client' });
  const args = parseArgs(process.argv.slice(2));
  createClientConsole({
    port: args.port ? Number(args.port) : undefined,
    stateDir: args['state-dir'] || undefined
  }).then((c) => {
    process.stdout.write(`p2pbeam Client Console (loopback only)\n`);
    process.stdout.write(`UI        : ${c.url}\n`);
    process.stdout.write(`PublicKey : ${c.publicKeyHex}\n`);
    process.on('SIGINT', async () => {
      await c.close();
      process.exit(0);
    });
  }).catch((err) => {
    process.stderr.write(`Failed to start client console: ${err.message}\n`);
    process.exit(1);
  });
}

module.exports = { createClientConsole, classifyClientAuthLog, parseIrohRouteLine };
