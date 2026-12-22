#!/usr/bin/env node
'use strict';

/**
 * test-console.js - verifies pairing encryption, QR generation, target allowlist,
 * trusted_devices management, client control/revoke/unblock/policy APIs, and
 * Server/Client Console HTTP APIs in isolated temp dirs on ephemeral ports (0)
 * so it never touches ~/.p2pbeam, ~/.p2pgate, or live ports.
 */

const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');

const bridge = require('./lib/p2pgate-bridge');
const {
  encodePair,
  decodePair,
  encryptPairBundle,
  encodeEncryptedPair,
  decryptPairBundle,
  isEncryptedPairInput,
  encodeCompactPair,
  renderPairQrSvg,
  renderPairQrTerminal
} = require('./lib/pairing');
const {
  validateTargetEntry,
  buildP2pGateTargetsMap,
  isTargetPortAllowed
} = require('./lib/targets');
const { readTrustedDevices, approveDevice, revokeDevice } = require('./lib/devices');
const { ensureServerState } = require('./lib/state');
const { isAllowedHost, isAllowedOrigin } = require('./lib/http-ui');
const { createServerConsole, serverConsoleOptionsFromArgs } = require('./console-server');
const { parseDurationMs, startQuickShare } = require('./lib/share');
const { createClientConsole, classifyClientAuthLog } = require('./console-client');
const {
  isUsbTetheringIp,
  parseWindowsIpconfigUsbAdapters,
  classifyLanHost,
  rankLanIp,
} = require('./lib/lan-direct');

const results = [];
function check(name, ok, detail) {
  results.push({ name, ok: Boolean(ok) });
  console.log(`  [${ok ? 'PASS' : 'FAIL'}] ${name}${detail ? ' - ' + detail : ''}`);
}

function requestJson(port, reqPath, { method = 'GET', token = null, headers = {}, body = null } = {}) {
  return new Promise((resolve, reject) => {
    const h = Object.assign({}, headers);
    if (token) h.authorization = 'Bearer ' + token;
    if (body !== null) h['content-type'] = 'application/json';
    const req = http.request({ host: '127.0.0.1', port, path: reqPath, method, headers: h }, (res) => {
      let raw = '';
      res.on('data', (c) => { raw += c.toString(); });
      res.on('end', () => {
        let json = null;
        try { json = JSON.parse(raw); } catch {}
        resolve({ status: res.statusCode, json, raw });
      });
    });
    req.on('error', reject);
    if (body !== null) req.write(JSON.stringify(body));
    req.end();
  });
}

async function main() {
  const SECRET = 'b'.repeat(64);
  const KEY1 = 'c'.repeat(64);
  const KEY2 = 'd'.repeat(64);

  // 1. Multi-target pairing + encryption + QR
  const pairStr = encodePair({
    masterSecret: SECRET,
    password: 'pw-test-1234',
    target: 'winhelm',
    localPort: 18890,
    targets: [
      { name: 'winhelm', localPort: 18890 },
      { name: 'browse', localPort: 18892 }
    ],
    name: 'test-host'
  });
  const decoded = decodePair(pairStr);
  check('multi-target BEAM1 round-trip',
    decoded.targets.length === 2 && decoded.targets[1].name === 'browse' && decoded.targets[1].localPort === 18892);

  const encStr = encodeEncryptedPair(pairStr, 'strong-passphrase');
  check('encrypted BEAM1E detection & decrypt',
    isEncryptedPairInput(encStr) && decryptPairBundle(encStr, 'strong-passphrase').masterSecret === SECRET);

  const bundle = encryptPairBundle(pairStr, 'strong-passphrase');
  check('wrong passphrase is rejected', (() => {
    try { decryptPairBundle(bundle, 'wrong-pass'); return false; } catch { return true; }
  })());

  const svg = renderPairQrSvg(pairStr);
  check('QR SVG generated for BEAM1', typeof svg === 'string' && svg.startsWith('<svg') && svg.includes('</svg>'),
    `${pairStr.length} bytes`);

  // 2. Target allowlist
  check('non-loopback target host is rejected', (() => {
    try { validateTargetEntry({ name: 'bad', host: '0.0.0.0', port: 18790 }); return false; } catch { return true; }
  })());
  const map = buildP2pGateTargetsMap([
    { name: 'files', host: '127.0.0.1', port: 18894, enabled: true },
    { name: 'extra', host: '127.0.0.1', port: 18900, enabled: false }
  ]);
  check('buildP2pGateTargetsMap only includes enabled targets',
    Object.keys(map).join(',') === 'files' && isTargetPortAllowed([{ name: 'files', port: 18894, enabled: true }], 18894));

  // 3. Trusted devices & legacy File-Only migration
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'p2pbeam_console_test_'));
  const migDir = path.join(tmpDir, 'mig-state');
  fs.mkdirSync(migDir, { recursive: true });
  fs.writeFileSync(path.join(migDir, 'console.json'), JSON.stringify({
    consolePort: 18889,
    connectionPassword: 'keep-me-password',
    bridges: [{ name: 'old' }],
    targets: [
      { name: 'winhelm', port: 18790, enabled: true },
      { name: 'p2pbeam', port: 8787, enabled: true }
    ],
    fileShare: { port: 18894, shareDir: tmpDir }
  }));
  const mig = await ensureServerState(migDir);
  check('ensureServerState migrates legacy MCP/bridge configs cleanly to File-Only',
    mig.consoleCfg.targets.length === 1 &&
    mig.consoleCfg.targets[0].name === 'files' &&
    mig.consoleCfg.bridges === undefined &&
    mig.gateCfg.defaultTarget === 'files' &&
    Object.keys(mig.gateCfg.targets).join(',') === 'files');
  try {
    const trustFile = path.join(tmpDir, 'trusted_devices');
    approveDevice(trustFile, { key: KEY1, mode: 'trusted', permanent: true, label: 'lindesk' });
    let devs = readTrustedDevices(trustFile);
    check('approveDevice writes trusted_devices entry', devs.length === 1 && devs[0].key === KEY1 && devs[0].profile === 'trusted');
    devs = revokeDevice(trustFile, KEY1);
    check('revokeDevice removes entry', devs.length === 0);

    // 4. Server Console HTTP API (ephemeral port 0 + isolated mock control socket & lockout state)
    const serverState = path.join(tmpDir, 'srv-state');
    const lockoutStatePath = path.join(serverState, 'lockout-state.json');
    const controlTokenPath = path.join(serverState, 'control.token');
    const controlSocketPath = process.platform === 'win32'
      ? `\\\\.\\pipe\\p2pbeam-test-${process.pid}-${Date.now()}`
      : path.join(serverState, 'control.sock');
    fs.mkdirSync(serverState, { recursive: true });

    const mockGuard = new bridge.authGuard.AuthGuard({ statePath: lockoutStatePath });
    await mockGuard.init();
    const { token: mockCtrlToken } = await bridge.control.createControlToken(controlTokenPath);
    let mockControl = await bridge.control.startControlServer({
      socketPath: controlSocketPath,
      token: mockCtrlToken,
      handler: async (req) => {
        if (req.cmd === 'status') {
          return {
            ok: true,
            mode: 'server',
            authMode: 'password',
            verificationMode: 'hybrid',
            activeConnections: 2,
            activeKeys: [KEY1, KEY2],
            blockedCount: 1,
            uptimeMs: 5000,
            traffic: {
              totalIn: 1536,
              totalOut: 6144,
              active: [
                { id: 1, peer: KEY1, target: 'files', kind: 'tcp', startedAt: '2026-12-05T00:00:00.000Z', in: 1024, out: 2048 },
                { id: 2, peer: KEY2, target: 'mux', kind: 'mux', channels: 3, startedAt: '2026-12-05T00:01:00.000Z', in: 512, out: 4096 }
              ]
            }
          };
        }
        if (req.cmd === 'revoke') {
          const status = await mockGuard.revoke(req.key, 'manual');
          return { ok: true, key: req.key, closed: 2, status };
        }
        return { ok: false, error: 'UNKNOWN_COMMAND', message: 'unsupported' };
      }
    });

    const auditPath = path.join(serverState, 'p2pgate-audit.jsonl');
    fs.writeFileSync(auditPath, [
      JSON.stringify({ ts: '2026-12-05T00:00:00.000Z', event: 'session.pin.rotate', source: 'server', generation: 0 }),
      JSON.stringify({ ts: '2026-12-05T00:00:10.000Z', event: 'auth.success', source: 'server', key: KEY1, mode: 'pwd', target: 'files' }),
      JSON.stringify({ ts: '2026-12-05T00:00:20.000Z', event: 'auth.success', source: 'server', key: KEY1, mode: 'pwd', target: 'mux' }),
      JSON.stringify({ ts: '2026-12-05T00:01:10.000Z', event: 'auth.declined', source: 'server', key: KEY2, reason: 'LOCKED_OUT' })
    ].join('\n') + '\n');

    const srv = await createServerConsole({
      port: 0,
      stateDir: serverState,
      controlSocketPath,
      controlTokenPath,
      lockoutStatePath
    });
    try {
      const unauth = await requestJson(srv.port, '/api/status');
      check('server console rejects unauthenticated API call (401)', unauth.status === 401);

      const badOrigin = await requestJson(srv.port, '/api/status', {
        token: srv.token,
        headers: { origin: 'https://evil.example' }
      });
      check('server console rejects cross-origin API call (403)', badOrigin.status === 403);

      const st = await requestJson(srv.port, '/api/status', { token: srv.token });
      check('server console /api/status returns File-Only state without lite',
        st.status === 200 && st.json.ok && st.json.filesOnly === true && st.json.lite === undefined && Array.isArray(st.json.targets) && st.json.targets.length === 1 && st.json.targets[0].name === 'files' && st.json.clientsSummary && st.json.clientsSummary.connectedClients === 2);

      const gen = await requestJson(srv.port, '/api/pairing/generate', {
        method: 'POST',
        token: srv.token,
        body: { passphrase: 'bundle-password' }
      });
      check('server console /api/pairing/generate returns BEAM1 + QR + encryptedBundle',
        gen.status === 200 && gen.json.pairString.startsWith('BEAM1.') && gen.json.qrSvg.startsWith('<svg') && gen.json.encryptedBundle.format === 'p2pbeam-pair');

      const cls0 = await requestJson(srv.port, '/api/clients', { token: srv.token });
      const guest2 = cls0.json && Array.isArray(cls0.json.connected)
        ? cls0.json.connected.find((c) => c.key === KEY2)
        : null;
      check('server console /api/clients returns live streams & filtered audit history',
        cls0.status === 200 && cls0.json.controlAvailable === true && cls0.json.connected.length === 2 &&
        Boolean(guest2) && guest2.trusted === false && guest2.channels === 3 &&
        cls0.json.history.length === 3 && cls0.json.history[0].event === 'auth.declined' &&
        !cls0.json.history.some((h) => h.event === 'session.pin.rotate'));

      const recent1 = cls0.json && Array.isArray(cls0.json.recentClients)
        ? cls0.json.recentClients.find((c) => c.key === KEY1)
        : null;
      check('server console /api/clients deduplicates recentClients per unique key',
        Array.isArray(cls0.json.recentClients) && cls0.json.recentClients.length === 2 &&
        Boolean(recent1) && recent1.eventCount === 2 && recent1.successCount === 2 &&
        recent1.targets.includes('files') && recent1.targets.includes('mux'));

      const polErr = await requestJson(srv.port, '/api/security/policy', {
        method: 'POST',
        token: srv.token,
        body: { accessPolicy: 'approved-only' }
      });
      check('server console blocks approved-only policy with 0 trusted devices', polErr.status === 400);

      const appDev = await requestJson(srv.port, '/api/devices/approve', {
        method: 'POST',
        token: srv.token,
        body: { key: KEY1, mode: 'trusted', label: 'lindesk-test' }
      });
      check('server console /api/devices/approve persists device',
        appDev.status === 200 && appDev.json.devices.length === 1 && appDev.json.restartRecommended === false);

      const polStrict = await requestJson(srv.port, '/api/security/policy', {
        method: 'POST',
        token: srv.token,
        body: { accessPolicy: 'approved-only' }
      });
      const polPwd = await requestJson(srv.port, '/api/security/policy', {
        method: 'POST',
        token: srv.token,
        body: { accessPolicy: 'password' }
      });
      check('server console /api/security/policy toggles approved-only <-> password with hybrid verificationMode',
        polStrict.status === 200 && polStrict.json.authMode === 'registry' && polStrict.json.verificationMode === 'hybrid' &&
        polPwd.status === 200 && polPwd.json.authMode === 'password' && polPwd.json.verificationMode === 'hybrid');

      const revLive = await requestJson(srv.port, '/api/clients/revoke', {
        method: 'POST',
        token: srv.token,
        body: { key: KEY2 }
      });
      const cls1 = await requestJson(srv.port, '/api/clients', { token: srv.token });
      check('server console /api/clients/revoke kicks live stream and records blocklist',
        revLive.status === 200 && revLive.json.live === true && revLive.json.closed === 2 &&
        cls1.status === 200 && cls1.json.blocked.some((b) => b.key === KEY2 && b.revoked === true));

      const unblk = await requestJson(srv.port, '/api/clients/unblock', {
        method: 'POST',
        token: srv.token,
        body: { key: KEY2 }
      });
      const cls2 = await requestJson(srv.port, '/api/clients', { token: srv.token });
      check('server console /api/clients/unblock clears blocklist entry',
        unblk.status === 200 && unblk.json.existed === true && cls2.status === 200 && cls2.json.blocked.length === 0);

      await mockControl.close();
      mockControl = null;

      const revOffline = await requestJson(srv.port, '/api/devices/revoke', {
        method: 'POST',
        token: srv.token,
        body: { key: KEY1 }
      });
      const reApprove = await requestJson(srv.port, '/api/devices/approve', {
        method: 'POST',
        token: srv.token,
        body: { key: KEY1, mode: 'trusted', label: 'lindesk-restored' }
      });
      check('offline /api/devices/revoke persists ban and /api/devices/approve auto-unblocks',
        revOffline.status === 200 && revOffline.json.live === false && revOffline.json.banned === true && revOffline.json.devices.length === 0 &&
        reApprove.status === 200 && reApprove.json.unblocked === true && reApprove.json.devices.length === 1);

      const stBeforeReset = await requestJson(srv.port, '/api/status', { token: srv.token });
      const pairBeforeReset = await requestJson(srv.port, '/api/pairing/generate', { method: 'POST', token: srv.token, body: { compact: true } });
      const resetRes = await requestJson(srv.port, '/api/security/reset-master', {
        method: 'POST',
        token: srv.token,
        body: { clearTrusted: true, restartGate: false }
      });
      const stAfterReset = await requestJson(srv.port, '/api/status', { token: srv.token });
      const secBefore = decodePair(pairBeforeReset.json.pairString).masterSecret;
      const secAfter = decodePair(resetRes.json.pairing.pairString).masterSecret;
      check('server console /api/security/reset-master rotates masterSecret, password and clears trusted devices',
        stBeforeReset.status === 200 && Boolean(stBeforeReset.json.masterKeyHint) &&
        resetRes.status === 200 && resetRes.json.clearedTrusted === true &&
        resetRes.json.masterKeyHint !== stBeforeReset.json.masterKeyHint &&
        stAfterReset.json.masterKeyHint === resetRes.json.masterKeyHint &&
        stAfterReset.json.devices.length === 0 &&
        secBefore !== secAfter);
    } finally {
      await srv.close();
      if (mockControl) await mockControl.close();
      await mockGuard.close();
    }

    // 5. Client Console HTTP API (ephemeral port 0)
    const clientState = path.join(tmpDir, 'cli-state');
    const cliUi = await createClientConsole({ port: 0, stateDir: clientState });
    try {
      const unauth = await requestJson(cliUi.port, '/api/status');
      check('client console rejects unauthenticated API call (401)', unauth.status === 401);

      const st = await requestJson(cliUi.port, '/api/status', { token: cliUi.token });
      check('client console /api/status returns 64-hex publicKeyHex & null authError',
        st.status === 200 && st.json.ok && /^[0-9a-f]{64}$/.test(st.json.publicKeyHex) && st.json.authError === null);

      check('classifyClientAuthLog maps revoked/locked/unapproved/expired/normal logs',
        classifyClientAuthLog('authentication failed: ถูกปิดกั้นถาวร กรุณาใช้ p2pgate unlock --list / --all')?.code === 'REVOKED' &&
        classifyClientAuthLog('authentication failed: ถูกปิดกั้นชั่วคราว กรุณาลองใหม่ในอีกประมาณ 15 นาที')?.code === 'LOCKED_TEMP' &&
        classifyClientAuthLog('authentication failed: คีย์ของเครื่องนี้ไม่ได้รับอนุญาตบนเซิร์ฟเวอร์')?.code === 'NOT_APPROVED' &&
        classifyClientAuthLog('authentication failed: สิทธิ์ของคีย์นี้หมดอายุแล้ว')?.code === 'EXPIRED' &&
        classifyClientAuthLog('authentication failed: เซิร์ฟเวอร์ปฏิเสธการเชื่อมต่อ')?.code === 'AUTH_FAILED' &&
        classifyClientAuthLog('authentication failed: PIN/รหัสผ่านไม่ถูกต้อง หรือเซิร์ฟเวอร์ยังไม่ได้ตั้งรหัสผ่านสำรอง')?.code === 'AUTH_FAILED' &&
        classifyClientAuthLog('authentication failed: PIN อาจถูกเปลี่ยนใหม่แล้ว กรุณาดู Session PIN ล่าสุดบนหน้าจอ Server') ?.code === 'AUTH_FAILED' &&
        classifyClientAuthLog('authentication failed: เซิร์ฟเวอร์กำลังยืนยันตัวตนรายการอื่นอยู่ กรุณาลองใหม่') === null &&
        classifyClientAuthLog('authentication failed: การเชื่อมต่อขาดระหว่างรอการยืนยันตัวตน (ลองใหม่ได้)') === null &&
        classifyClientAuthLog('authentication failed: ไม่ได้รับสถานะจากเซิร์ฟเวอร์') === null &&
        classifyClientAuthLog('authentication failed: ไม่ได้รับข้อความท้าทายจากเซิร์ฟเวอร์') === null &&
        classifyClientAuthLog('authentication failed: ไม่ได้รับผลการยืนยันตัวตนจากเซิร์ฟเวอร์') === null &&
        classifyClientAuthLog('authentication failed: ไม่สามารถส่งข้อมูลยืนยันตัวตนได้') === null &&
        classifyClientAuthLog('authentication failed: สถานะจากเซิร์ฟเวอร์ไม่ถูกต้อง') === null &&
        classifyClientAuthLog('stream closed') === null &&
        classifyClientAuthLog('server busy (slot=123); retrying') === null &&
        classifyClientAuthLog('TARGET files -> 127.0.0.1:18894') === null);

      const prev = await requestJson(cliUi.port, '/api/preview', {
        method: 'POST',
        token: cliUi.token,
        body: { input: pairStr }
      });
      check('client console /api/preview returns hostName and targets without secret',
        prev.status === 200 && prev.json.ok && prev.json.hostName === 'test-host' && prev.json.targets.length === 2 && !prev.json.masterSecret);

      const cliShareDir = path.join(tmpDir, 'cli-share');
      fs.mkdirSync(cliShareDir, { recursive: true });
      fs.writeFileSync(path.join(cliShareDir, 'photo.jpg'), 'jpeg-bytes', 'utf8');
      const shIdle = await requestJson(cliUi.port, '/api/share/status', { token: cliUi.token });
      check('client console /api/share/status starts inactive', shIdle.status === 200 && shIdle.json.active === false);

      const shStart = await requestJson(cliUi.port, '/api/share/start', {
        method: 'POST',
        token: cliUi.token,
        body: { dir: cliShareDir, accessMode: 'readonly', hostName: 'ANDROID-TEST', startGate: false }
      });
      const shObj = shStart.json && shStart.json.share;
      const stWithShare = await requestJson(cliUi.port, '/api/status', { token: cliUi.token });
      const shList = shObj ? await requestJson(shObj.fileSharePort, '/api/list') : { status: 0, json: {} };
      check('client console /api/share/start exposes B2 QR rows, SVG & file share server',
        shStart.status === 200 && shStart.json.active === true && Boolean(shObj) &&
        shObj.displayPair.startsWith('B2.') && Array.isArray(shObj.qrRows) && shObj.qrRows.length >= 29 && shObj.qrRows[0].length === shObj.qrRows.length &&
        typeof shObj.qrSvg === 'string' && shObj.qrSvg.startsWith('<svg') && shObj.hostName === 'ANDROID-TEST' &&
        stWithShare.status === 200 && stWithShare.json.shareActive === true && stWithShare.json.shareSummary.hostName === 'ANDROID-TEST' &&
        shList.status === 200 && shList.json.entries.some((e) => e.name === 'photo.jpg'));

      const cliShareDir2 = path.join(tmpDir, 'cli-share-2');
      fs.mkdirSync(cliShareDir2, { recursive: true });
      fs.writeFileSync(path.join(cliShareDir2, 'album.jpg'), 'jpeg-2', 'utf8');
      const shSwap = await requestJson(cliUi.port, '/api/share/update', {
        method: 'POST',
        token: cliUi.token,
        body: { dir: cliShareDir2, accessMode: 'upload' }
      });
      const swObj = shSwap.json && shSwap.json.share;
      const swList = await requestJson(shObj.fileSharePort, '/api/list');
      check('client console /api/share/update hot-swaps folder & mode while preserving B2 QR',
        shSwap.status === 200 && shSwap.json.hotSwapped === true && Boolean(swObj) &&
        swObj.displayPair === shObj.displayPair && swObj.fileSharePort === shObj.fileSharePort &&
        swObj.shareGeneration === 2 && swObj.accessMode === 'upload' && swObj.shareLabel === 'cli-share-2' &&
        swList.status === 200 && swList.json.entries.some((e) => e.name === 'album.jpg'));

      const shRot = await requestJson(cliUi.port, '/api/share/start', {
        method: 'POST',
        token: cliUi.token,
        body: { dir: cliShareDir2, accessMode: 'readonly', hostName: 'ANDROID-ROT', rotate: true, startGate: false }
      });
      const rotObj = shRot.json && shRot.json.share;
      check('client console /api/share/start rotate=true generates fresh B2 QR code',
        shRot.status === 200 && shRot.json.hotSwapped === false && Boolean(rotObj) &&
        rotObj.displayPair !== shObj.displayPair);

      const shStop = await requestJson(cliUi.port, '/api/share/stop', { method: 'POST', token: cliUi.token, body: {} });
      let shClosed = false;
      try { await requestJson(rotObj.fileSharePort, '/api/list'); } catch { shClosed = true; }
      check('client console /api/share/stop shuts down share cleanly',
        shStop.status === 200 && shStop.json.active === false && shClosed);

      const ttlStart = await requestJson(cliUi.port, '/api/share/start', {
        method: 'POST',
        token: cliUi.token,
        body: { dir: cliShareDir2, accessMode: 'readonly', hostName: 'ANDROID-TTL', ttl: '1m', startGate: false }
      });
      const ttl1Obj = ttlStart.json && ttlStart.json.share;
      const exp1Ms = ttl1Obj && ttl1Obj.expiresAt ? Date.parse(ttl1Obj.expiresAt) : 0;
      const ttlUpdate = await requestJson(cliUi.port, '/api/share/update', {
        method: 'POST',
        token: cliUi.token,
        body: { ttl: '5m' }
      });
      const ttl2Obj = ttlUpdate.json && ttlUpdate.json.share;
      const exp2Ms = ttl2Obj && ttl2Obj.expiresAt ? Date.parse(ttl2Obj.expiresAt) : 0;
      const ttlClear = await requestJson(cliUi.port, '/api/share/update', {
        method: 'POST',
        token: cliUi.token,
        body: { ttl: '' }
      });
      const ttl3Obj = ttlClear.json && ttlClear.json.share;
      await requestJson(cliUi.port, '/api/share/stop', { method: 'POST', token: cliUi.token, body: {} });

      const reuse1 = await requestJson(cliUi.port, '/api/share/start', {
        method: 'POST',
        token: cliUi.token,
        body: { dir: cliShareDir2, accessMode: 'readonly', hostName: 'ANDROID-REUSE', freshCode: false, startGate: false }
      });
      const pairReuse1 = reuse1.json && reuse1.json.share && reuse1.json.share.displayPair;
      await requestJson(cliUi.port, '/api/share/stop', { method: 'POST', token: cliUi.token, body: {} });
      const reuse2 = await requestJson(cliUi.port, '/api/share/start', {
        method: 'POST',
        token: cliUi.token,
        body: { dir: cliShareDir2, accessMode: 'readonly', hostName: 'ANDROID-REUSE', freshCode: false, startGate: false }
      });
      const pairReuse2 = reuse2.json && reuse2.json.share && reuse2.json.share.displayPair;
      const reuseRot = await requestJson(cliUi.port, '/api/share/start', {
        method: 'POST',
        token: cliUi.token,
        body: { dir: cliShareDir2, accessMode: 'readonly', hostName: 'ANDROID-REUSE', freshCode: false, rotate: true, startGate: false }
      });
      const pairReuseRot = reuseRot.json && reuseRot.json.share && reuseRot.json.share.displayPair;
      await requestJson(cliUi.port, '/api/share/stop', { method: 'POST', token: cliUi.token, body: {} });

      check('client console /api/share/start & update manage ttlMs/expiresAt and freshCode reuse vs rotate',
        ttlStart.status === 200 && Boolean(ttl1Obj) && ttl1Obj.ephemeral === true && ttl1Obj.ttlMs === 60000 && Number.isFinite(exp1Ms) &&
        ttlUpdate.status === 200 && Boolean(ttl2Obj) && ttl2Obj.ttlMs === 300000 && exp2Ms > exp1Ms &&
        ttlClear.status === 200 && Boolean(ttl3Obj) && ttl3Obj.ttlMs === null && ttl3Obj.expiresAt === null &&
        Boolean(pairReuse1) && reuse1.json.share.ephemeral === false &&
        pairReuse2 === pairReuse1 && Boolean(pairReuseRot) && pairReuseRot !== pairReuse1);

      const adNoTunnel = await requestJson(cliUi.port, '/api/airdrive/mount', {
        method: 'POST',
        token: cliUi.token,
        body: { dryRun: true }
      });
      const adUnmountIdle = await requestJson(cliUi.port, '/api/airdrive/unmount', {
        method: 'POST',
        token: cliUi.token,
        body: {}
      });
      check('client console /api/airdrive/mount returns 409 when idle and unmount succeeds cleanly',
        adNoTunnel.status === 409 && adNoTunnel.json.error === 'NO_ACTIVE_TUNNEL' &&
        adUnmountIdle.status === 200 && adUnmountIdle.json.ok === true);

      // Background Air-Drive auto-announcement + allow toggle while tunnel connected
      const peerPayloads = [];
      const mockHostFs = http.createServer((req, res) => {
        let raw = '';
        req.on('data', (c) => { raw += c.toString(); });
        req.on('end', () => {
          if (req.url === '/api/peer-share') {
            try { peerPayloads.push(JSON.parse(raw)); } catch {}
            res.writeHead(200, { 'content-type': 'application/json' });
            res.end(JSON.stringify({ ok: true }));
            return;
          }
          res.writeHead(200, { 'content-type': 'application/json' });
          res.end(JSON.stringify({ ok: true }));
        });
      });
      await new Promise((r) => mockHostFs.listen(0, '127.0.0.1', r));
      const mockFsPort = mockHostFs.address().port;
      const origStartCli2 = bridge.client.startClient;
      let startClientCalls = 0;
      const net2 = require('node:net');
      bridge.client.startClient = async (cfg) => {
        startClientCalls += 1;
        const fwd = net2.createServer((sock) => {
          const up = net2.connect(mockFsPort, '127.0.0.1');
          sock.pipe(up);
          up.pipe(sock);
          sock.on('error', () => up.destroy());
          up.on('error', () => sock.destroy());
        });
        await new Promise((r) => fwd.listen(cfg.localPort, '127.0.0.1', r));
        return {
          muxActive: true,
          activeConnections: 0,
          async close() {
            await new Promise((r) => fwd.close(r));
          }
        };
      };
      try {
        const freeTunnelPort = await require('./lib/airdrive').findFreeLoopbackPort();
        const mockPair = encodeCompactPair({
          masterSecret: SECRET,
          password: 'mock-bg-password',
          target: 'files',
          localPort: freeTunnelPort,
          targets: [{ name: 'files', localPort: freeTunnelPort }],
          name: 'MOCK-HOST'
        });
        await requestJson(cliUi.port, '/api/connect', {
          method: 'POST',
          token: cliUi.token,
          body: { input: mockPair }
        });
        await requestJson(cliUi.port, '/api/share/start', {
          method: 'POST',
          token: cliUi.token,
          body: { dir: cliShareDir2, accessMode: 'readonly', hostName: 'PHONE-BG', allowPcAirDrive: true, startGate: false }
        });
        await new Promise((r) => setTimeout(r, 250));
        const payloadsBeforeReconnect = peerPayloads.length;
        const reconRes = await requestJson(cliUi.port, '/api/connect', {
          method: 'POST',
          token: cliUi.token,
          body: { input: mockPair }
        });
        await new Promise((r) => setTimeout(r, 150));
        const reconnectInactive = peerPayloads.slice(payloadsBeforeReconnect).some((x) => x.active === false);
        check('client console reuses active tunnel on same-host reconnect without dropping Air-Drive',
          reconRes.status === 200 && reconRes.json.ok === true &&
          startClientCalls === 1 && !reconnectInactive);

        await requestJson(cliUi.port, '/api/share/pc-airdrive', {
          method: 'POST',
          token: cliUi.token,
          body: { allow: false }
        });
        await requestJson(cliUi.port, '/api/share/pc-airdrive', {
          method: 'POST',
          token: cliUi.token,
          body: { allow: true }
        });
        await requestJson(cliUi.port, '/api/share/stop', { method: 'POST', token: cliUi.token, body: {} });
        await new Promise((r) => setTimeout(r, 150));

        const actSeq = peerPayloads.map((x) => x.active);
        check('client console announces /api/peer-share automatically in background and respects pc-airdrive toggle',
          actSeq.length >= 4 &&
          actSeq[0] === true &&
          actSeq.includes(false) &&
          actSeq[actSeq.length - 1] === false &&
          Boolean(peerPayloads[0] && peerPayloads[0].pairCode),
          'seq=' + JSON.stringify(actSeq));
      } finally {
        bridge.client.startClient = origStartCli2;
        await new Promise((r) => mockHostFs.close(r));
      }

      const oldPk = cliUi.publicKeyHex;
      const idReset = await requestJson(cliUi.port, '/api/identity/reset', {
        method: 'POST',
        token: cliUi.token,
        body: { stopShare: true }
      });
      const stAfterId = await requestJson(cliUi.port, '/api/status', { token: cliUi.token });
      check('client console /api/identity/reset creates fresh 64-hex keypair and disconnects tunnels',
        idReset.status === 200 &&
        /^[0-9a-f]{64}$/.test(idReset.json.publicKeyHex) &&
        idReset.json.publicKeyHex !== oldPk &&
        cliUi.publicKeyHex === idReset.json.publicKeyHex &&
        stAfterId.status === 200 && stAfterId.json.publicKeyHex === idReset.json.publicKeyHex &&
        stAfterId.json.tunnels.length === 0);
    } finally {
      await cliUi.close();
    }

    // 7. Phase 5B: Headless / LAN Host & Origin guards + CLI arg parsing + DS224 headless console
    check('http-ui loopback rejects LAN host by default',
      isAllowedHost({ headers: { host: '192.168.1.50:18889' } }, 18889) === false);
    check('http-ui allowRemote accepts LAN host & honors allowedHosts',
      isAllowedHost({ headers: { host: '192.168.1.50:18889' } }, 18889, { allowRemote: true }) === true &&
      isAllowedHost({ headers: { host: 'ds224.local:18889' } }, 18889, { allowRemote: true, allowedHosts: ['ds224.local'] }) === true &&
      isAllowedHost({ headers: { host: 'evil.example:18889' } }, 18889, { allowRemote: true, allowedHosts: ['ds224.local'] }) === false &&
      isAllowedHost({ headers: { host: 'bad/host:18889' } }, 18889, { allowRemote: true }) === false);
    check('http-ui allowRemote enforces strict same-origin CSRF',
      isAllowedOrigin({ headers: { host: '192.168.1.50:18889', origin: 'http://192.168.1.50:18889' } }, 18889, { allowRemote: true }) === true &&
      isAllowedOrigin({ headers: { host: 'nas.example.com', origin: 'https://nas.example.com' } }, 18889, { allowRemote: true }) === true &&
      isAllowedOrigin({ headers: { host: '192.168.1.50:18889', origin: 'http://evil.com' } }, 18889, { allowRemote: true }) === false);

    const parsedOpts = serverConsoleOptionsFromArgs({
      host: '0.0.0.0',
      port: '19000',
      name: 'DS224',
      'auto-start': true,
      'files-only': true,
      'print-pairing': true,
      'access-mode': 'readonly',
      'allowed-hosts': 'ds224.local,192.168.1.10'
    });
    check('serverConsoleOptionsFromArgs maps headless flags accurately',
      parsedOpts.host === '0.0.0.0' && parsedOpts.port === 19000 && parsedOpts.hostName === 'DS224' &&
      parsedOpts.autoStart === true && parsedOpts.filesOnly === true && parsedOpts.printPairing === true &&
      parsedOpts.accessMode === 'readonly');

    const headlessState = path.join(tmpDir, 'headless-state');
    const headlessShare = path.join(tmpDir, 'headless-share');
    fs.mkdirSync(headlessShare, { recursive: true });

    let shortRejected = false;
    try {
      await createServerConsole({
        host: '0.0.0.0',
        port: 0,
        token: 'short',
        stateDir: headlessState,
        autoStart: false
      });
    } catch (err) {
      shortRejected = /at least 8 characters/i.test(err.message);
    }
    check('non-loopback server console rejects tokens shorter than 8 characters', shortRejected);

    const headless = await createServerConsole({
      host: '127.0.0.1',
      allowRemote: true,
      port: 0,
      stateDir: headlessState,
      hostName: 'DS224-TEST',
      autoStart: true,
      autoStartGate: false,
      filesOnly: true,
      printPairing: true,
      shareDir: headlessShare,
      accessMode: 'upload',
      fileSharePort: 0,
      controlSocketPath: path.join(tmpDir, 'headless-missing.sock'),
      controlTokenPath: path.join(tmpDir, 'headless-missing.tok'),
      lockoutStatePath: path.join(tmpDir, 'headless-lockout.json')
    });
    try {
      const persistedTokPath = path.join(headlessState, 'console-admin.token');
      const persistedTok = fs.existsSync(persistedTokPath) ? fs.readFileSync(persistedTokPath, 'utf8').trim() : '';
      check('headless remote console persists 48-hex console-admin.token',
        /^[0-9a-f]{48}$/.test(persistedTok) && persistedTok === headless.token);

      const hz = await requestJson(headless.port, '/healthz', { headers: { host: '192.168.1.50:' + headless.port } });
      check('unauthenticated GET /healthz returns server & fileshare state',
        hz.status === 200 && hz.json && hz.json.ok === true && hz.json.host === 'DS224-TEST' && hz.json.fileShareRunning === true);

      const lanStatus = await requestJson(headless.port, '/api/status', {
        token: headless.token,
        headers: {
          host: '192.168.1.50:' + headless.port,
          origin: 'http://192.168.1.50:' + headless.port
        }
      });
      const enabledNames = (lanStatus.json && lanStatus.json.targets || []).filter((t) => t.enabled).map((t) => t.name);
      check('LAN /api/status allows matching Host/Origin and filesOnly limits enabled targets',
        lanStatus.status === 200 && lanStatus.json.hostname === 'DS224-TEST' &&
        lanStatus.json.allowRemote === true && lanStatus.json.filesOnly === true &&
        enabledNames.length === 1 && enabledNames[0] === 'files');

      const csrfBlocked = await requestJson(headless.port, '/api/status', {
        token: headless.token,
        headers: {
          host: '192.168.1.50:' + headless.port,
          origin: 'https://attacker.example'
        }
      });
      check('LAN /api/status blocks mismatched cross-origin requests with 403',
        csrfBlocked.status === 403 && csrfBlocked.json && csrfBlocked.json.error === 'FORBIDDEN_ORIGIN');

      const lanPair = await requestJson(headless.port, '/api/pairing/generate', {
        method: 'POST',
        token: headless.token,
        headers: {
          host: '192.168.1.50:' + headless.port,
          origin: 'http://192.168.1.50:' + headless.port
        },
        body: {}
      });
      const lanDecoded = lanPair.json && lanPair.json.pairString ? decodePair(lanPair.json.pairString) : null;
      // 7b. Compact B2 pairing & ANSI terminal QR size reduction
    const b2 = encodeCompactPair({
      masterSecret: SECRET,
      password: '79G64WAS3N4R9RXA',
      target: 'files',
      localPort: 18894,
      targets: [{ name: 'files', localPort: 18894 }],
      name: 'DS224-QUICK'
    });
    const b2Dec = decodePair(b2);
    const b2Matrix = bridge.qr.qrMatrix(b2);
    const b1 = encodePair({
      masterSecret: SECRET,
      password: '79G64WAS3N4R9RXA',
      target: 'files',
      localPort: 18894,
      targets: [{ name: 'files', localPort: 18894 }],
      name: 'DS224-QUICK'
    });
    const b1Matrix = bridge.qr.qrMatrix(b1);
    const ansiQr = renderPairQrTerminal(b2, { margin: 2, ansi: true });
    const plainQr = renderPairQrTerminal(b2, { margin: 2, ansi: false });
    const multiB2 = encodeCompactPair({
      masterSecret: SECRET,
      password: 'custom-Utf8-pw!',
      target: 'custom',
      localPort: 18900,
      targets: [{ name: 'custom', localPort: 18900 }, { name: 'files', localPort: 18894 }],
      name: 'NAS-บ้าน'
    });
    const multiB2Dec = decodePair(multiB2);
    check('compact B2 round-trips default files:18894, custom UTF-8 password & multi-target',
      b2.startsWith('B2.') && b2.length <= 78 &&
      b2Dec.masterSecret === SECRET && b2Dec.password === '79G64WAS3N4R9RXA' &&
      b2Dec.target === 'files' && b2Dec.localPort === 18894 && b2Dec.name === 'DS224-QUICK' &&
      multiB2Dec.password === 'custom-Utf8-pw!' && multiB2Dec.targets.length === 2 && multiB2Dec.name === 'NAS-บ้าน');
    check('compact B2 shrinks QR from 53x53 down to 33x33 and renders ANSI black-on-white card',
      b2Matrix.length === 33 && b1Matrix.length === 53 &&
      ansiQr.includes('\x1b[30;107m') && ansiQr.includes('\x1b[0m') &&
      plainQr.split('\n')[0].startsWith('██'));

    check('headless pairing uses custom hostName (DS224-TEST) and includes files target + terminal QR',
        lanPair.status === 200 && lanDecoded && lanDecoded.name === 'DS224-TEST' &&
        lanDecoded.targets.some((t) => t.name === 'files') &&
        Boolean(headless.pairing && headless.pairing.qrTerminal));
    } finally {
      await headless.close();
    }

    // 8. Quick Terminal Share (lib/share.js)
    const badDurations = ['0', '-5s', 'abc'].filter((raw) => {
      try { parseDurationMs(raw); return false; } catch { return true; }
    });
    check('parseDurationMs parses 30s/15m/2h/1d and rejects invalid values',
      parseDurationMs('30s') === 30000 &&
      parseDurationMs('15m') === 900000 &&
      parseDurationMs('2h') === 7200000 &&
      parseDurationMs('1d') === 86400000 &&
      badDurations.length === 3);

    fs.writeFileSync(path.join(headlessShare, 'sample.txt'), 'quick-share-ok\n', 'utf8');
    const q1 = await startQuickShare({
      dir: headlessShare,
      hostName: 'QUICK-TEST',
      startGate: false
    });
    const q1StateDir = q1.stateDir;
    try {
      const q1Decoded = decodePair(q1.pairString);
      const q1List = await requestJson(q1.fileSharePort, '/api/list');
      const q1Upload = await requestJson(q1.fileSharePort, '/api/upload?name=blocked.txt', {
        method: 'POST',
        body: 'nope'
      });
      check('startQuickShare ephemeral mode defaults to readonly, serves list, refuses upload, and renders QR',
        q1.ephemeral === true &&
        q1.accessMode === 'readonly' &&
        q1Decoded.name === 'QUICK-TEST' &&
        q1Decoded.targets.some((t) => t.name === 'files') &&
        /[█▄▀]/.test(q1.qrTerminal) &&
        q1List.status === 200 && q1List.json.entries.some((e) => e.name === 'sample.txt') &&
        q1Upload.status === 403);
    } finally {
      await q1.close();
    }
    check('startQuickShare ephemeral close removes temporary state dir',
      !fs.existsSync(q1StateDir));

    const quickPersistState = path.join(tmpDir, 'quick-persist');
    let closedReason = null;
    let resolveClosed;
    const closedDone = new Promise((r) => { resolveClosed = r; });
    const q2 = await startQuickShare({
      dir: headlessShare,
      stateDir: quickPersistState,
      accessMode: 'upload',
      passphrase: 'secret-pass',
      ttl: '150ms',
      startGate: false,
      onClose: (reason) => {
        closedReason = reason;
        resolveClosed();
      }
    });
    const q2Decrypted = decryptPairBundle(q2.encryptedString, 'secret-pass');
    await Promise.race([closedDone, new Promise((r) => setTimeout(r, 3000))]);
    let postTtlClosed = false;
    try {
      await requestJson(q2.fileSharePort, '/api/list');
    } catch {
      postTtlClosed = true;
    }
    check('startQuickShare persistent + passphrase + ttl emits BEAM1E and auto-closes cleanly',
      q2.ephemeral === false &&
      isEncryptedPairInput(q2.encryptedString) &&
      q2Decrypted.targets[0].name === 'files' &&
      closedReason === 'ttl' &&
      postTtlClosed);

    // 9. Opt-in Peer Air-Drive in Server Console (/api/peer-share -> /api/clients -> /peer-view/<ticket>/ -> mount dryRun -> close)
    const net = require('node:net');
    const peerDir = path.join(tmpDir, 'peer-phone-share');
    fs.mkdirSync(peerDir, { recursive: true });
    fs.writeFileSync(path.join(peerDir, 'phone-note.txt'), 'hello-from-phone', 'utf8');
    const pcShareDir = path.join(tmpDir, 'pc-srv-share');
    fs.mkdirSync(pcShareDir, { recursive: true });
    const srvAirState = path.join(tmpDir, 'srv-air-state');
    const peerQuick = await startQuickShare({
      dir: peerDir,
      hostName: 'PHONE-PIXEL',
      accessMode: 'readonly',
      startGate: false
    });
    const srvAir = await createServerConsole({
      port: 0,
      host: '127.0.0.1',
      stateDir: srvAirState,
      autoStart: false
    });
    const origStartClient = bridge.client.startClient;
    bridge.client.startClient = async (cfg) => {
      const fwd = net.createServer((sock) => {
        const up = net.connect(peerQuick.fileSharePort, '127.0.0.1');
        sock.pipe(up);
        up.pipe(sock);
        sock.on('error', () => up.destroy());
        up.on('error', () => sock.destroy());
      });
      await new Promise((r) => fwd.listen(cfg.localPort, '127.0.0.1', r));
      return {
        muxActive: true,
        activeConnections: 0,
        async close() {
          await new Promise((r) => fwd.close(r));
        }
      };
    };
    try {
      const fsStartRes = await requestJson(srvAir.port, '/api/fileshare/start', {
        method: 'POST',
        token: srvAir.token,
        body: { shareDir: pcShareDir, accessMode: 'readonly', port: 0 }
      });
      const phoneKey = 'b'.repeat(64);
      const annRes2 = await requestJson(fsStartRes.json.port, '/api/peer-share', {
        method: 'POST',
        body: {
          active: true,
          publicKeyHex: phoneKey,
          pairCode: peerQuick.pairString,
          shareLabel: 'Downloads/p2pbeam',
          accessMode: 'upload',
          hostName: 'PHONE-PIXEL'
        }
      });
      const clsSnap = await requestJson(srvAir.port, '/api/clients', { token: srvAir.token });
      const openPeer = await requestJson(srvAir.port, '/api/clients/peer/open', {
        method: 'POST',
        token: srvAir.token,
        body: { key: phoneKey }
      });
      const pvHtml = openPeer.json && openPeer.json.webUrl
        ? await requestJson(srvAir.port, openPeer.json.webUrl)
        : { status: 0, raw: '' };
      const pvList = openPeer.json && openPeer.json.webUrl
        ? await requestJson(srvAir.port, openPeer.json.webUrl + 'api/list')
        : { status: 0, json: {} };
      const mountDry = await requestJson(srvAir.port, '/api/clients/peer/mount', {
        method: 'POST',
        token: srvAir.token,
        body: { key: phoneKey, target: 'Z:', dryRun: true }
      });
      const mountDryCustom = await requestJson(srvAir.port, '/api/clients/peer/mount', {
        method: 'POST',
        token: srvAir.token,
        body: { key: phoneKey, target: 'M:', dryRun: true }
      });
      const mountDryBad = process.platform === 'win32'
        ? await requestJson(srvAir.port, '/api/clients/peer/mount', {
            method: 'POST',
            token: srvAir.token,
            body: { key: phoneKey, target: 'BAD!', dryRun: true }
          })
        : { status: 400, json: { ok: false } };
      const closePeer = await requestJson(srvAir.port, '/api/clients/peer/close', {
        method: 'POST',
        token: srvAir.token,
        body: { key: phoneKey }
      });
      const pvAfterClose = openPeer.json && openPeer.json.webUrl
        ? await requestJson(srvAir.port, openPeer.json.webUrl)
        : { status: 0 };

      const peerEntry = clsSnap.json && Array.isArray(clsSnap.json.peerShares)
        ? clsSnap.json.peerShares.find((p) => p.key === phoneKey)
        : null;
      check('server console opt-in peer Air-Drive opens Web View proxy, dry-run mounts, and closes cleanly',
        fsStartRes.status === 200 && annRes2.status === 200 &&
        clsSnap.status === 200 && Boolean(peerEntry) && peerEntry.shareLabel === 'Downloads/p2pbeam' &&
        typeof peerEntry.mountCmd === 'string' && !peerEntry.mountCmd.endsWith(' Z:') &&
        openPeer.status === 200 && /^\/peer-view\/[0-9a-f]{24}\/$/.test(openPeer.json.webUrl) &&
        pvHtml.status === 200 && String(pvHtml.raw || '').includes('Shared Files') &&
        pvList.status === 200 && pvList.json && Array.isArray(pvList.json.entries) &&
        pvList.json.entries.some((e) => e.name === 'phone-note.txt') &&
        mountDry.status === 200 && mountDry.json.dryRun === true && mountDry.json.target &&
        (process.platform !== 'win32' || (mountDryCustom.status === 200 && mountDryCustom.json.target === 'M:' && mountDryBad.status === 400)) &&
        closePeer.status === 200 && pvAfterClose.status === 404);
    } finally {
      bridge.client.startClient = origStartClient;
      await srvAir.close();
      await peerQuick.close();
    }

    const airdrive = require('./lib/airdrive');
    const loopSrv = http.createServer((req2, res2) => {
      res2.writeHead(200, { 'content-type': 'application/json' });
      res2.end(JSON.stringify({ ok: true, pong: true }));
    });
    await new Promise((r) => loopSrv.listen(0, '127.0.0.1', r));
    const loopPort = loopSrv.address().port;
    try {
      const cmdPromise = airdrive.runCmdAsync(
        process.execPath,
        ['-e', 'setTimeout(() => process.stdout.write("async-ok"), 250)'],
        { timeoutMs: 5000 }
      );
      const pingWhileRunning = await requestJson(loopPort, '/ping');
      const cmdRes = await cmdPromise;
      check('airdrive runCmdAsync keeps event loop unblocked and exports async helpers',
        typeof airdrive.ensureWindowsWebClientRunning === 'function' &&
        typeof airdrive.unmountWebDavAsync === 'function' &&
        typeof airdrive.installTransientSocketGuards === 'function' &&
        pingWhileRunning.status === 200 && pingWhileRunning.json && pingWhileRunning.json.pong === true &&
        cmdRes.status === 0 && !cmdRes.timedOut && cmdRes.stdout === 'async-ok');

      const winLetters = airdrive.listWindowsDriveLetters('win32');
      const linuxLetters = airdrive.listWindowsDriveLetters('linux');
      const customMount = await airdrive.mountWebDav({ localPort: 18899, target: 'M:', dryRun: true, platform: 'win32' });
      const badMount = await airdrive.mountWebDav({ localPort: 18899, target: 'BAD!', dryRun: true, platform: 'win32' });
      let busyRejectOk = true;
      if (process.platform === 'win32') {
        const busyLetter = (winLetters.find((d) => !d.free) || { letter: 'C:' }).letter;
        const busyMount = await airdrive.mountWebDav({ localPort: 18899, target: busyLetter, platform: 'win32' });
        busyRejectOk = busyMount.ok === false && /already in use/i.test(busyMount.error || '');
      }
      check('airdrive lists Windows drive letters and validates custom drive targets in dryRun',
        Array.isArray(winLetters) && winLetters.length === 23 &&
        winLetters[0].letter === 'Z:' && winLetters[winLetters.length - 1].letter === 'D:' &&
        winLetters.every((d) => typeof d.free === 'boolean') &&
        linuxLetters === null &&
        customMount.ok === true && customMount.target === 'M:' &&
        badMount.ok === false && busyRejectOk);

      const sampleDavUrl = `http://127.0.0.1:${18894}/dav/`;
      const netArgs = airdrive.buildWindowsRcloneMountArgs({ target: 'Z:', davUrl: sampleDavUrl, mountMode: 'network' });
      const localArgs = airdrive.buildWindowsRcloneMountArgs({ target: 'Z:', davUrl: sampleDavUrl, mountMode: 'local' });
      const localDry = await airdrive.mountWebDav({ localPort: 18899, target: 'M:', mountMode: 'local', dryRun: true, platform: 'win32' });
      const badModeDry = await airdrive.mountWebDav({ localPort: 18899, target: 'M:', mountMode: 'usb', dryRun: true, platform: 'win32' });
      check('airdrive supports network vs local mountMode for Windows rclone mount and rejects invalid modes',
        netArgs.includes('--network-mode') &&
        !localArgs.includes('--network-mode') &&
        !netArgs.includes('--rc') &&
        localDry.ok === true && localDry.mountMode === 'local' &&
        badModeDry.ok === false && /Invalid mountMode/i.test(badModeDry.error || ''));

      const rcArgs = airdrive.buildWindowsRcloneMountArgs({ target: 'Z:', davUrl: sampleDavUrl, mountMode: 'network', rcPort: 55721 });
      const rcSrv = http.createServer((req, res) => {
        res.setHeader('content-type', 'application/json');
        if (req.url === '/vfs/stats') {
          res.end(JSON.stringify({
            diskCache: { uploadsInProgress: 2, uploadsQueued: 5, erroredFiles: 1, bytesUsed: 10485760 }
          }));
          return;
        }
        if (req.url === '/core/stats') {
          res.end(JSON.stringify({ speed: 6291456, transferring: [{ name: 'a.mp3' }, { name: 'b.mp3' }] }));
          return;
        }
        res.statusCode = 404;
        res.end('{}');
      });
      await new Promise((r) => rcSrv.listen(0, '127.0.0.1', r));
      try {
        const rcPort = rcSrv.address().port;
        const syncSnap = await airdrive.getRcloneMountSyncStatus({ method: 'rclone', rcPort });
        const nullSnap = await airdrive.getRcloneMountSyncStatus({ method: 'windows-net-use', rcPort });
        check('airdrive passes --rc flags and parses rclone VFS/core sync status',
          rcArgs.includes('--rc') &&
          rcArgs.includes('--rc-no-auth') &&
          rcArgs.includes('--rc-addr=127.0.0.1:55721') &&
          syncSnap &&
          syncSnap.uploadsInProgress === 2 &&
          syncSnap.uploadsQueued === 5 &&
          syncSnap.pendingFiles === 7 &&
          syncSnap.erroredFiles === 1 &&
          syncSnap.cacheBytesUsed === 10485760 &&
          syncSnap.speedBytesPerSec === 6291456 &&
          syncSnap.activeTransfers === 2 &&
          nullSnap === null);
      } finally {
        await new Promise((r) => rcSrv.close(r));
      }
    } finally {
      await new Promise((r) => loopSrv.close(r));
    }

    // 10. Air-Drive capabilities detection & 1-click unlock/rclone dry-run APIs
    const regDefault = airdrive.parseWebClientRegQuery(
      '    FileSizeLimitInBytes    REG_DWORD    0x2faf080\r\n    SendReceiveTimeoutInSec    REG_DWORD    0x3c\r\n'
    );
    const regUnlocked = airdrive.parseWebClientRegQuery(
      '    FileSizeLimitInBytes    REG_DWORD    0xffffffff\r\n    SendReceiveTimeoutInSec    REG_DWORD    0xe10\r\n'
    );
    check('parseWebClientRegQuery parses default 50MB, unlocked 4GB (0xffffffff), and timeouts',
      regDefault.fileSizeLimitBytes === 50000000 &&
      regDefault.sendReceiveTimeoutSec === 60 &&
      regUnlocked.fileSizeLimitBytes === 4294967295 &&
      regUnlocked.sendReceiveTimeoutSec === 3600);

    const capsNow = await airdrive.getAirDriveCapabilities({ forceRefresh: true });
    check('getAirDriveCapabilities returns valid structured status',
      Boolean(capsNow) &&
      capsNow.platform === process.platform &&
      typeof capsNow.canMountLocally === 'boolean' &&
      typeof capsNow.winfspInstalled === 'boolean' &&
      typeof capsNow.rcloneReady === 'boolean' &&
      typeof capsNow.unlimited === 'boolean' &&
      typeof capsNow.summaryLabel === 'string' &&
      capsNow.summaryLabel.length > 0);

    const capSrvLocal = await createServerConsole({
      port: 0,
      host: '127.0.0.1',
      stateDir: path.join(tmpDir, 'cap-srv-local'),
      autoStart: false
    });
    const capSrvRemote = await createServerConsole({
      port: 0,
      host: '127.0.0.1',
      allowRemote: true,
      stateDir: path.join(tmpDir, 'cap-srv-remote'),
      autoStart: false
    });
    const capCli = await createClientConsole({
      port: 0,
      stateDir: path.join(tmpDir, 'cap-cli'),
      publicKeyPath: path.join(tmpDir, 'cap-cli-key.json'),
      configPath: path.join(tmpDir, 'cap-cli-cfg.json')
    });
    try {
      const localClients = await requestJson(capSrvLocal.port, '/api/clients', { token: capSrvLocal.token });
      const localUnlockDry = await requestJson(capSrvLocal.port, '/api/airdrive/unlock-limit', {
        method: 'POST',
        token: capSrvLocal.token,
        body: { dryRun: true }
      });
      const localRcloneDry = await requestJson(capSrvLocal.port, '/api/airdrive/install-rclone', {
        method: 'POST',
        token: capSrvLocal.token,
        body: { dryRun: true }
      });
      const remoteUnlockBlocked = await requestJson(capSrvRemote.port, '/api/airdrive/unlock-limit', {
        method: 'POST',
        token: capSrvRemote.token,
        headers: { host: '127.0.0.1:' + capSrvRemote.port },
        body: { dryRun: true }
      });
      const remoteRcloneBlocked = await requestJson(capSrvRemote.port, '/api/airdrive/install-rclone', {
        method: 'POST',
        token: capSrvRemote.token,
        headers: { host: '127.0.0.1:' + capSrvRemote.port },
        body: { dryRun: true }
      });
      const cliSt = await requestJson(capCli.port, '/api/status', { token: capCli.token });
      const cliUnlockDry = await requestJson(capCli.port, '/api/airdrive/unlock-limit', {
        method: 'POST',
        token: capCli.token,
        body: { dryRun: true }
      });
      const cliRcloneDry = await requestJson(capCli.port, '/api/airdrive/install-rclone', {
        method: 'POST',
        token: capCli.token,
        body: { dryRun: true }
      });

      const isWin = process.platform === 'win32';
      check('Server & Client Consoles expose airDrive capabilities, support dryRun unlock/rclone, and block remote unlock',
        localClients.status === 200 &&
        Boolean(localClients.json && localClients.json.airDrive) &&
        (isWin ? Boolean(localClients.json.airDrive.capabilities && localClients.json.airDrive.capabilities.platform === 'win32') : true) &&
        (isWin
          ? (localUnlockDry.status === 200 && localUnlockDry.json.dryRun === true && localUnlockDry.json.targetLimitBytes === 4294967295 &&
             localRcloneDry.status === 200 && localRcloneDry.json.dryRun === true && Boolean(localRcloneDry.json.targetPath))
          : (localUnlockDry.status === 500 && /Windows/i.test(localUnlockDry.json.error || '') &&
             localRcloneDry.status === 500 && /Windows/i.test(localRcloneDry.json.error || ''))) &&
        remoteUnlockBlocked.status === 403 && remoteUnlockBlocked.json.error === 'LOCAL_ONLY' &&
        remoteRcloneBlocked.status === 403 && remoteRcloneBlocked.json.error === 'LOCAL_ONLY' &&
        cliSt.status === 200 && Object.prototype.hasOwnProperty.call(cliSt.json, 'airDrive') &&
        (isWin
          ? (cliUnlockDry.status === 200 && cliUnlockDry.json.dryRun === true &&
             cliRcloneDry.status === 200 && cliRcloneDry.json.dryRun === true)
          : (cliUnlockDry.status === 400 && /Windows/i.test(cliUnlockDry.json.error || '') &&
             cliRcloneDry.status === 400 && /Windows/i.test(cliRcloneDry.json.error || ''))));
    } finally {
      await capCli.close();
      await capSrvRemote.close();
      await capSrvLocal.close();
    }

    // 11. Encrypted LAN Direct Fast-Path (TLS 1.3 + SHA-256 pinning + Phone->PC & PC->Phone auto-upgrade/fallback)
    const lanDirect = require('./lib/lan-direct');
    const net2 = require('node:net');
    const httpMod = require('node:http');
    const httpsMod = require('node:https');

    check('lan-direct IP validation allows RFC1918/CGNAT and rejects public WAN & loopback by default',
      lanDirect.isPrivateLanIp('192.168.10.123') === true &&
      lanDirect.isPrivateLanIp('10.1.2.3') === true &&
      lanDirect.isPrivateLanIp('172.16.5.4') === true &&
      lanDirect.isPrivateLanIp('100.81.177.10') === true &&
      lanDirect.isPrivateLanIp('8.8.8.8') === false &&
      lanDirect.isPrivateLanIp('169.254.1.1') === false &&
      lanDirect.isPrivateLanIp('127.0.0.1') === false &&
      lanDirect.isPrivateLanIp('127.0.0.1', { allowLoopback: true }) === true &&
      lanDirect.isAllowedLanRemoteAddress('::ffff:192.168.10.183') === true &&
      lanDirect.isAllowedLanRemoteAddress('8.8.4.4') === false);

    const dummyHealthSrv = httpMod.createServer((req, res) => {
      if (req.url === '/health') {
        res.writeHead(200, { 'content-type': 'application/json' });
        res.end(JSON.stringify({ ok: true, ping: 'pong' }));
        return;
      }
      res.writeHead(404);
      res.end();
    });
    await new Promise((r) => dummyHealthSrv.listen(0, '127.0.0.1', r));
    const lanUnitSrv = await lanDirect.createLanDirectServer({
      targetPort: dummyHealthSrv.address().port,
      bindHost: '127.0.0.1',
      allowLoopback: true
    });
    try {
      const ann = lanUnitSrv.getAnnouncement({ includeLoopback: true });
      const okProbe = await lanDirect.probeLanDirect(ann, { timeoutMs: 1500, allowLoopback: true });
      const badPinProbe = await lanDirect.probeLanDirect(
        { ...ann, certSha256: 'f'.repeat(64) },
        { timeoutMs: 1500, allowLoopback: true }
      );
      const badTokStatus = await new Promise((resolve) => {
        const req = httpsMod.request(
          {
            hostname: '127.0.0.1',
            port: ann.port,
            path: '/health',
            method: 'GET',
            rejectUnauthorized: false,
            headers: { [lanDirect.TOKEN_HEADER]: '0'.repeat(64), connection: 'close' }
          },
          (res) => { res.resume(); resolve(res.statusCode); }
        );
        req.on('error', () => resolve(0));
        req.end();
      });
      check('lan-direct TLS server validates SHA-256 cert pin and 256-bit token',
        Boolean(ann) &&
        okProbe.ok === true && lanDirect.isPrivateLanIp(okProbe.host, { allowLoopback: true }) &&
        badPinProbe.ok === false &&
        badTokStatus === 403);
    } finally {
      await lanUnitSrv.close();
      await new Promise((r) => dummyHealthSrv.close(r));
    }

    // 11b. Phone -> PC Air-Drive LAN Direct + unreachable fallback to P2P
    const lanShareDir = path.join(tmpDir, 'lan-share-src');
    fs.mkdirSync(lanShareDir, { recursive: true });
    fs.writeFileSync(path.join(lanShareDir, 'fast-lan.bin'), 'lan-direct-speed-ok', 'utf8');
    const lanQuick = await startQuickShare({
      dir: lanShareDir,
      hostName: 'PHONE-LAN',
      accessMode: 'readonly',
      startGate: false,
      allowLoopbackLanDirect: true
    });
    const srvLanTest = await createServerConsole({
      port: 0,
      host: '127.0.0.1',
      stateDir: path.join(tmpDir, 'srv-lan-test'),
      autoStart: false,
      allowLoopbackLanDirect: true
    });
    const savedStartClient = bridge.client.startClient;
    let p2pFallbackCalls = 0;
    const mockP2pClosers = [];
    bridge.client.startClient = async (cfg) => {
      p2pFallbackCalls += 1;
      const socks = new Set();
      const fwd = net2.createServer((sock) => {
        socks.add(sock);
        const up = net2.connect(lanQuick.fileSharePort, '127.0.0.1');
        socks.add(up);
        sock.pipe(up);
        up.pipe(sock);
        sock.on('close', () => socks.delete(sock));
        up.on('close', () => socks.delete(up));
        sock.on('error', () => up.destroy());
        up.on('error', () => sock.destroy());
      });
      await new Promise((r) => fwd.listen(cfg.localPort, '127.0.0.1', r));
      const closeFwd = async () => {
        for (const s of socks) {
          try { s.destroy(); } catch {}
        }
        socks.clear();
        await new Promise((r) => fwd.close(r));
      };
      mockP2pClosers.push(closeFwd);
      return {
        muxActive: true,
        activeConnections: 0,
        close: closeFwd
      };
    };
    try {
      const fsS = await requestJson(srvLanTest.port, '/api/fileshare/start', {
        method: 'POST',
        token: srvLanTest.token,
        body: { shareDir: lanShareDir, accessMode: 'readonly', port: 0 }
      });
      const lanPeerKey = 'c'.repeat(64);
      const phoneLanSrv1 = await lanDirect.createLanDirectServer({
        targetPort: lanQuick.fileSharePort,
        bindHost: '127.0.0.1',
        allowLoopback: true
      });
      const phoneLanSrv2 = await lanDirect.createLanDirectServer({
        targetPort: lanQuick.fileSharePort,
        bindHost: '127.0.0.1',
        allowLoopback: true
      });
      const phoneLanSrv3 = await lanDirect.createLanDirectServer({
        targetPort: lanQuick.fileSharePort,
        bindHost: '127.0.0.1',
        allowLoopback: true
      });
      try {
        const lanAnn = phoneLanSrv1.getAnnouncement({ includeLoopback: true });
        await requestJson(fsS.json.port, '/api/peer-share', {
          method: 'POST',
          body: {
            active: true,
            publicKeyHex: lanPeerKey,
            pairCode: lanQuick.pairString,
            shareLabel: 'SD Card',
            accessMode: 'readonly',
            hostName: 'PHONE-LAN',
            lanDirect: lanAnn
          }
        });
        const openLan = await requestJson(srvLanTest.port, '/api/clients/peer/open', {
          method: 'POST',
          token: srvLanTest.token,
          body: { key: lanPeerKey }
        });
        const listOverLan = openLan.json && openLan.json.webUrl
          ? await requestJson(srvLanTest.port, openLan.json.webUrl + 'api/list')
          : { status: 0, json: {} };

        // Drop LAN Direct while mounted session stays open -> lazy P2P failover on same localPort
        await phoneLanSrv1.close();
        const listAfterLanDrop = openLan.json && openLan.json.webUrl
          ? await requestJson(srvLanTest.port, openLan.json.webUrl + 'api/list')
          : { status: 0, json: {} };
        const clsAfterDrop = await requestJson(srvLanTest.port, '/api/clients', { token: srvLanTest.token });
        const peerAfterDrop = clsAfterDrop.json && Array.isArray(clsAfterDrop.json.peerShares)
          ? clsAfterDrop.json.peerShares.find((p) => p.key === lanPeerKey)
          : null;

        // Drop stale P2P mock socket while already in P2P mode -> transparent auto-reconnect on next request
        if (mockP2pClosers[0]) {
          await mockP2pClosers[0]();
        }
        const listAfterP2pReconnect = openLan.json && openLan.json.webUrl
          ? await requestJson(srvLanTest.port, openLan.json.webUrl + 'api/list')
          : { status: 0, json: {} };
        const p2pReconnectCalls = p2pFallbackCalls;

        // Re-announce fresh LAN Direct server -> in-place hot-swap back to lan-direct on same localPort
        await requestJson(fsS.json.port, '/api/peer-share', {
          method: 'POST',
          body: {
            active: true,
            publicKeyHex: lanPeerKey,
            pairCode: lanQuick.pairString,
            shareLabel: 'SD Card',
            accessMode: 'readonly',
            hostName: 'PHONE-LAN',
            lanDirect: phoneLanSrv2.getAnnouncement({ includeLoopback: true })
          }
        });
        let peerAfterHotSwap = null;
        for (let i = 0; i < 20; i++) {
          const clsSnap = await requestJson(srvLanTest.port, '/api/clients', { token: srvLanTest.token });
          const p = clsSnap.json && Array.isArray(clsSnap.json.peerShares)
            ? clsSnap.json.peerShares.find((x) => x.key === lanPeerKey)
            : null;
          if (p && p.transport === 'lan-direct') {
            peerAfterHotSwap = p;
            break;
          }
          await new Promise((r) => setTimeout(r, 75));
        }
        const listAfterHotSwap = openLan.json && openLan.json.webUrl
          ? await requestJson(srvLanTest.port, openLan.json.webUrl + 'api/list')
          : { status: 0, json: {} };

        // Proactive LAN port change while staying in lan-direct (same token test with new server port)
        const lanAnn3 = phoneLanSrv3.getAnnouncement({ includeLoopback: true });
        await requestJson(fsS.json.port, '/api/peer-share', {
          method: 'POST',
          body: {
            active: true,
            publicKeyHex: lanPeerKey,
            pairCode: lanQuick.pairString,
            shareLabel: 'SD Card',
            accessMode: 'readonly',
            hostName: 'PHONE-LAN',
            lanDirect: lanAnn3
          }
        });
        await phoneLanSrv2.close();
        let listAfterPortChange = { status: 0, json: {} };
        for (let i = 0; i < 15; i++) {
          listAfterPortChange = await requestJson(srvLanTest.port, openLan.json.webUrl + 'api/list');
          if (listAfterPortChange.status === 200) break;
          await new Promise((r) => setTimeout(r, 75));
        }

        const badPort = await airdrive.findFreeLoopbackPort();
        const p2pPeerKey = 'd'.repeat(64);
        await requestJson(fsS.json.port, '/api/peer-share', {
          method: 'POST',
          body: {
            active: true,
            publicKeyHex: p2pPeerKey,
            pairCode: lanQuick.pairString,
            shareLabel: 'RemotePhone',
            accessMode: 'readonly',
            hostName: 'PHONE-WAN',
            lanDirect: { hosts: ['127.0.0.1'], port: badPort, token: 'a'.repeat(64), certSha256: 'b'.repeat(64) }
          }
        });
        const openFallback = await requestJson(srvLanTest.port, '/api/clients/peer/open', {
          method: 'POST',
          token: srvLanTest.token,
          body: { key: p2pPeerKey }
        });
        const listOverFallback = openFallback.json && openFallback.json.webUrl
          ? await requestJson(srvLanTest.port, openFallback.json.webUrl + 'api/list')
          : { status: 0, json: {} };

        check('Phone->PC Air-Drive uses TLS LAN Direct, fails over lazily to P2P, and hot-swaps back on same localPort',
          openLan.status === 200 && openLan.json.transport === 'lan-direct' && lanDirect.isPrivateLanIp(openLan.json.lanHost, { allowLoopback: true }) &&
          listOverLan.status === 200 && listOverLan.json.entries.some((e) => e.name === 'fast-lan.bin') &&
          listAfterLanDrop.status === 200 && listAfterLanDrop.json.entries.some((e) => e.name === 'fast-lan.bin') &&
          Boolean(peerAfterDrop) && peerAfterDrop.transport === 'p2p' && peerAfterDrop.localPort === openLan.json.localPort &&
          listAfterP2pReconnect.status === 200 && listAfterP2pReconnect.json.entries.some((e) => e.name === 'fast-lan.bin') &&
          p2pReconnectCalls === 2 &&
          Boolean(peerAfterHotSwap) && peerAfterHotSwap.transport === 'lan-direct' && peerAfterHotSwap.localPort === openLan.json.localPort &&
          listAfterHotSwap.status === 200 && listAfterHotSwap.json.entries.some((e) => e.name === 'fast-lan.bin') &&
          listAfterPortChange.status === 200 && listAfterPortChange.json.entries.some((e) => e.name === 'fast-lan.bin') &&
          openFallback.status === 200 && openFallback.json.transport === 'p2p' && p2pFallbackCalls === 3 &&
          listOverFallback.status === 200 && listOverFallback.json.entries.some((e) => e.name === 'fast-lan.bin'));
      } finally {
        await phoneLanSrv1.close().catch(() => {});
        await phoneLanSrv2.close().catch(() => {});
        await phoneLanSrv3.close().catch(() => {});
      }
    } finally {
      bridge.client.startClient = savedStartClient;
      await srvLanTest.close();
      await lanQuick.close();
    }

    // 11c. PC -> Client Console SmartLoopbackRouter upgrades to LAN Direct and auto-falls back to P2P
    const { createFileShareServer } = require('./lib/fileshare');
    const pcSrcDir = path.join(tmpDir, 'pc-lan-src');
    fs.mkdirSync(pcSrcDir, { recursive: true });
    fs.writeFileSync(path.join(pcSrcDir, 'from-pc.txt'), 'pc-lan-direct-ok', 'utf8');
    const backupP2pFs = await createFileShareServer({
      port: 0,
      shareDir: pcSrcDir,
      inboxDir: pcSrcDir,
      inboxEnabled: false,
      accessMode: 'readonly'
    });
    const srvPcHost = await createServerConsole({
      port: 0,
      host: '127.0.0.1',
      stateDir: path.join(tmpDir, 'srv-pc-host'),
      autoStart: false,
      allowLoopbackLanDirect: true
    });
    const cliSmart = await createClientConsole({
      port: 0,
      stateDir: path.join(tmpDir, 'cli-smart'),
      allowLoopbackLanDirect: true
    });
    const savedStartClient2 = bridge.client.startClient;
    let routeUpstreamPort = 0;
    bridge.client.startClient = async (cfg) => {
      const fwd = net2.createServer((sock) => {
        const up = net2.connect(routeUpstreamPort, '127.0.0.1');
        sock.pipe(up);
        up.pipe(sock);
        sock.on('error', () => up.destroy());
        up.on('error', () => sock.destroy());
      });
      await new Promise((r) => fwd.listen(cfg.localPort, '127.0.0.1', r));
      return {
        muxActive: true,
        activeConnections: 0,
        async close() { await new Promise((r) => fwd.close(r)); }
      };
    };
    try {
      const fsPcStart = await requestJson(srvPcHost.port, '/api/fileshare/start', {
        method: 'POST',
        token: srvPcHost.token,
        body: { shareDir: pcSrcDir, accessMode: 'readonly', port: 0 }
      });
      routeUpstreamPort = fsPcStart.json.port;
      const freeCliPort = await airdrive.findFreeLoopbackPort();
      const smartPair = encodeCompactPair({
        masterSecret: SECRET,
        password: 'smart-lan-password',
        target: 'files',
        localPort: freeCliPort,
        targets: [{ name: 'files', localPort: freeCliPort }],
        name: 'PC-LAN-HOST'
      });
      await requestJson(cliSmart.port, '/api/connect', {
        method: 'POST',
        token: cliSmart.token,
        body: { input: smartPair }
      });
      let upgraded = false;
      for (let i = 0; i < 20; i++) {
        const st = await requestJson(cliSmart.port, '/api/status', { token: cliSmart.token });
        if (st.json && Array.isArray(st.json.tunnels) && st.json.tunnels[0] && st.json.tunnels[0].transport === 'lan-direct') {
          upgraded = true;
          break;
        }
        await new Promise((r) => setTimeout(r, 80));
      }
      const viaLan = await requestJson(freeCliPort, '/api/list');
      // Now kill LAN server while switching backup P2P target -> SmartRouter should fall back transparently to P2P
      routeUpstreamPort = backupP2pFs.port;
      await requestJson(srvPcHost.port, '/api/fileshare/stop', {
        method: 'POST',
        token: srvPcHost.token,
        body: {}
      });
      const viaFallback = await requestJson(freeCliPort, '/api/list');
      const stAfterFallback = await requestJson(cliSmart.port, '/api/status', { token: cliSmart.token });

      check('PC->Client SmartLoopbackRouter upgrades to LAN Direct and falls back transparently to P2P',
        upgraded === true &&
        viaLan.status === 200 && viaLan.json.entries.some((e) => e.name === 'from-pc.txt') &&
        viaFallback.status === 200 && viaFallback.json.entries.some((e) => e.name === 'from-pc.txt') &&
        stAfterFallback.status === 200 && stAfterFallback.json.tunnels[0].transport === 'p2p');
    } finally {
      bridge.client.startClient = savedStartClient2;
      await cliSmart.close();
      await srvPcHost.close();
      await backupP2pFs.close();
    }

    // 11d. SmartLoopbackRouter without ensureP2pPort preserves p2pPort across single upstream error
    let upstreamHitCount = 0;
    const flakyP2pUpstream = httpMod.createServer((req, res) => {
      upstreamHitCount += 1;
      if (upstreamHitCount === 1) {
        req.socket.destroy();
        return;
      }
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ ok: true, attempt: upstreamHitCount }));
    });
    await new Promise((r) => flakyP2pUpstream.listen(0, '127.0.0.1', r));
    const staticRouter = await lanDirect.createSmartLoopbackRouter({
      p2pPort: flakyP2pUpstream.address().port,
      localPort: 0
    });
    try {
      const firstFail = await requestJson(staticRouter.localPort, '/health');
      const secondOk = await requestJson(staticRouter.localPort, '/health');
      check('SmartLoopbackRouter without ensureP2pPort keeps p2pPort after upstream error',
        firstFail.status === 502 &&
        staticRouter.p2pPort === flakyP2pUpstream.address().port &&
        secondOk.status === 200 && secondOk.json && secondOk.json.ok === true);
    } finally {
      await staticRouter.close();
      await new Promise((r) => flakyP2pUpstream.close(r));
    }

    // 11e. Concurrent connect / triggerAutoRecovery must serialize without EADDRINUSE or router leak
    const cliRace = await createClientConsole({
      port: 0,
      stateDir: path.join(tmpDir, 'cli-race'),
      enableLanDirect: false,
      allowLoopbackLanDirect: false
    });
    const savedStartClient3 = bridge.client.startClient;
    let lastRaceLogCb = null;
    bridge.client.startClient = async (cfg, opts = {}) => {
      lastRaceLogCb = typeof opts.log === 'function' ? opts.log : null;
      await new Promise((r) => setTimeout(r, 40));
      const dummy = net2.createServer((sock) => sock.destroy());
      await new Promise((r) => dummy.listen(cfg.localPort, '127.0.0.1', r));
      return {
        muxActive: true,
        activeConnections: 0,
        async close() { await new Promise((r) => dummy.close(r)); }
      };
    };
    try {
      const racePort = await airdrive.findFreeLoopbackPort();
      const racePair = encodeCompactPair({
        masterSecret: SECRET,
        password: 'race-password',
        target: 'files',
        localPort: racePort,
        targets: [{ name: 'files', localPort: racePort }],
        name: 'RACE-HOST'
      });

      const [r1, r2] = await Promise.all([
        requestJson(cliRace.port, '/api/connect', {
          method: 'POST',
          token: cliRace.token,
          body: { input: racePair }
        }),
        requestJson(cliRace.port, '/api/connect', {
          method: 'POST',
          token: cliRace.token,
          body: { input: racePair }
        })
      ]);

      if (typeof lastRaceLogCb === 'function') {
        lastRaceLogCb('tunnel failed after trying slots 1, 2: connection timed out');
        lastRaceLogCb('tunnel failed after trying slots 1, 2: connection timed out');
      }
      const r3 = await requestJson(cliRace.port, '/api/connect', {
        method: 'POST',
        token: cliRace.token,
        body: { input: racePair }
      });
      await new Promise((r) => setTimeout(r, 120));

      await requestJson(cliRace.port, '/api/disconnect', {
        method: 'POST',
        token: cliRace.token,
        body: {}
      });

      let portFreeAfterDisconnect = false;
      const probeSrv = net2.createServer();
      try {
        await new Promise((resolve, reject) => {
          probeSrv.once('error', reject);
          probeSrv.listen(racePort, '127.0.0.1', resolve);
        });
        portFreeAfterDisconnect = true;
      } catch {
        portFreeAfterDisconnect = false;
      } finally {
        try { await new Promise((r) => probeSrv.close(r)); } catch {}
      }

      const r4 = await requestJson(cliRace.port, '/api/connect', {
        method: 'POST',
        token: cliRace.token,
        body: { input: racePair }
      });

      check('Concurrent connect and auto-recovery serialize cleanly without EADDRINUSE or leaked router',
        r1.status === 200 &&
        r2.status === 200 &&
        r3.status === 200 &&
        portFreeAfterDisconnect === true &&
        r4.status === 200 &&
        Boolean(r4.json && Array.isArray(r4.json.tunnels) && r4.json.tunnels[0] && r4.json.tunnels[0].localPort === racePort));
    } finally {
      bridge.client.startClient = savedStartClient3;
      await cliRace.close();
    }

    // 12. Server Console embedded Connect-to-Peer (/api/peer-client/*)
    const peerCliSrvDir = path.join(tmpDir, 'srv-peer-cli');
    const peerCliSrv = await createServerConsole({
      port: 0,
      stateDir: peerCliSrvDir,
      autoStart: false,
      allowRemote: false
    });
    const peerCliRemoteSrv = await createServerConsole({
      port: 0,
      stateDir: path.join(tmpDir, 'srv-peer-cli-remote'),
      autoStart: false,
      allowRemote: true
    });
    try {
      const stRes = await requestJson(peerCliSrv.port, '/api/peer-client/status', { token: peerCliSrv.token });
      const prevRes = await requestJson(peerCliSrv.port, '/api/peer-client/preview', {
        method: 'POST',
        token: peerCliSrv.token,
        body: { input: pairStr }
      });
      const resetRes = await requestJson(peerCliSrv.port, '/api/peer-client/identity/reset', {
        method: 'POST',
        token: peerCliSrv.token,
        body: { stopShare: false }
      });
      const remoteMountRes = await requestJson(peerCliRemoteSrv.port, '/api/peer-client/airdrive/mount', {
        method: 'POST',
        token: peerCliRemoteSrv.token,
        headers: { origin: `http://127.0.0.1:${peerCliRemoteSrv.port}` },
        body: {}
      });
      check('Server Console /api/peer-client/* proxies status, preview, key reset, and enforces LOCAL_ONLY on Air-Drive',
        stRes.status === 200 &&
        Boolean(stRes.json && stRes.json.ok && /^[0-9a-f]{64}$/i.test(stRes.json.publicKeyHex)) &&
        prevRes.status === 200 &&
        Boolean(prevRes.json && prevRes.json.ok && prevRes.json.hostName === 'test-host' && prevRes.json.targets.length === 2) &&
        resetRes.status === 200 &&
        Boolean(resetRes.json && resetRes.json.ok && resetRes.json.publicKeyHex !== stRes.json.publicKeyHex) &&
        remoteMountRes.status === 403 &&
        remoteMountRes.json &&
        remoteMountRes.json.error === 'LOCAL_ONLY');

      // 12b. Connect fallback when target.localPort is already occupied (EADDRINUSE)
      const blockerSrv = http.createServer((req, res) => res.end('ok'));
      await new Promise((resolve) => blockerSrv.listen(0, '127.0.0.1', resolve));
      const busyPort = blockerSrv.address().port;
      const busyPair = encodePair({
        masterSecret: SECRET,
        password: 'pw',
        target: 'files',
        localPort: busyPort,
        name: 'busy-host'
      });
      const savedStartClientBusy = bridge.client.startClient;
      bridge.client.startClient = async (cfg) => {
        const up = http.createServer((req, res) => res.end('ok'));
        await new Promise((resolve) => up.listen(cfg.localPort, '127.0.0.1', resolve));
        return {
          muxActive: true,
          activeConnections: 0,
          close: async () => { try { await new Promise((r) => up.close(r)); } catch {} }
        };
      };
      try {
        const connRes = await requestJson(peerCliSrv.port, '/api/peer-client/connect', {
          method: 'POST',
          token: peerCliSrv.token,
          body: { input: busyPair }
        });
        const assignedPort = connRes.json && connRes.json.tunnels && connRes.json.tunnels[0] && connRes.json.tunnels[0].localPort;
        check('Connect falls back to free loopback port when target.localPort is already in use (EADDRINUSE)',
          connRes.status === 200 &&
          Boolean(connRes.json && connRes.json.ok && assignedPort && assignedPort !== busyPort));
        await requestJson(peerCliSrv.port, '/api/peer-client/disconnect', {
          method: 'POST',
          token: peerCliSrv.token,
          body: {}
        });
        const clearLogsRes = await requestJson(peerCliSrv.port, '/api/peer-client/logs/clear', {
          method: 'POST',
          token: peerCliSrv.token,
          body: {}
        });
        const afterClearSt = await requestJson(peerCliSrv.port, '/api/peer-client/status', { token: peerCliSrv.token });
        check('POST /api/peer-client/logs/clear empties buffered peer client logs',
          clearLogsRes.status === 200 &&
          Boolean(clearLogsRes.json && clearLogsRes.json.ok && Array.isArray(clearLogsRes.json.logs) && clearLogsRes.json.logs.length === 0) &&
          afterClearSt.status === 200 &&
          Boolean(afterClearSt.json && Array.isArray(afterClearSt.json.logs) && afterClearSt.json.logs.length === 0));
      } finally {
        bridge.client.startClient = savedStartClientBusy;
        await new Promise((resolve) => blockerSrv.close(resolve));
      }

      // 12c. Iroh DIRECT / RELAY route parsing & UI badge exposure
      const { parseIrohRouteLine } = require('./console-client.js');
      const relayParsed = parseIrohRouteLine('[iroh] client route=RELAY remote=https://use1-1.relay.n0.iroh-canary.iroh.link./ rtt=41.6ms');
      const directUpgradedParsed = parseIrohRouteLine('[iroh] client upgraded route=DIRECT remote=192.168.1.55:51820 rtt=2.3ms');
      check('parseIrohRouteLine extracts DIRECT/RELAY kind, remote, rttMs, and upgraded flag',
        Boolean(relayParsed && relayParsed.kind === 'RELAY' && relayParsed.rttMs === 41.6 && !relayParsed.upgraded) &&
        Boolean(directUpgradedParsed && directUpgradedParsed.kind === 'DIRECT' && directUpgradedParsed.remote === '192.168.1.55:51820' && directUpgradedParsed.rttMs === 2.3 && directUpgradedParsed.upgraded));

      const fakeIrohScript = path.join(tmpDir, 'fake-p2pgate-rs-route.js');
      fs.writeFileSync(fakeIrohScript, [
        "'use strict';",
        "const http = require('node:http');",
        "const args = process.argv.slice(2);",
        "const portIdx = args.indexOf('--port');",
        "const port = portIdx >= 0 ? Number(args[portIdx + 1]) : 0;",
        "const srv = http.createServer((req, res) => { res.writeHead(200); res.end('ok'); });",
        "srv.listen(port, '127.0.0.1', () => {",
        "  process.stderr.write('[iroh] client route=RELAY remote=https://relay.example/ rtt=38.4ms\\n');",
        "  process.stdout.write(JSON.stringify({ ok: true, localPort: srv.address().port }) + '\\n');",
        "  setTimeout(() => {",
        "    process.stderr.write('[iroh] client upgraded route=DIRECT remote=127.0.0.1:54321 rtt=1.4ms\\n');",
        "  }, 260);",
        "});",
        "process.on('SIGTERM', () => { srv.close(() => process.exit(0)); });"
      ].join('\n'), 'utf8');

      const irohSrvDir = path.join(tmpDir, 'srv-iroh-route');
      const irohSrv = await createServerConsole({
        port: 0,
        stateDir: irohSrvDir,
        autoStart: false,
        allowRemote: false,
        p2pgateBin: `"${process.execPath}" "${fakeIrohScript}"`
      });
      try {
        const irohPair = encodePair({
          masterSecret: SECRET,
          password: 'pw',
          target: 'files',
          localPort: 18894,
          name: 'iroh-peer',
          transport: 'iroh',
          irohEndpointId: 'c'.repeat(64)
        });
        const irohConn = await requestJson(irohSrv.port, '/api/peer-client/connect', {
          method: 'POST',
          token: irohSrv.token,
          body: { input: irohPair }
        });
        const stInitial = await requestJson(irohSrv.port, '/api/peer-client/status', { token: irohSrv.token });
        await new Promise((r) => setTimeout(r, 340));
        const stUpgraded = await requestJson(irohSrv.port, '/api/peer-client/status', { token: irohSrv.token });
        await requestJson(irohSrv.port, '/api/peer-client/disconnect', {
          method: 'POST',
          token: irohSrv.token,
          body: {}
        });
        const stAfterDisc = await requestJson(irohSrv.port, '/api/peer-client/status', { token: irohSrv.token });
        const clientUiHtml = fs.readFileSync(path.join(__dirname, 'ui', 'client-console.html'), 'utf8');
        const serverUiHtml = fs.readFileSync(path.join(__dirname, 'ui', 'server-console.html'), 'utf8');
        check('Client & Server Consoles expose live irohRoute (RELAY -> DIRECT) and reset on disconnect',
          irohConn.status === 200 &&
          Boolean(stInitial.json && stInitial.json.irohRoute && stInitial.json.irohRoute.kind === 'RELAY') &&
          Boolean(stUpgraded.json && stUpgraded.json.irohRoute && stUpgraded.json.irohRoute.kind === 'DIRECT' && stUpgraded.json.irohRoute.rttMs === 1.4) &&
          Boolean(stAfterDisc.json && stAfterDisc.json.irohRoute === null) &&
          clientUiHtml.includes('🚀 Iroh DIRECT') && clientUiHtml.includes('☁️ Iroh RELAY') &&
          serverUiHtml.includes('🚀 Iroh DIRECT') && serverUiHtml.includes('☁️ Iroh RELAY'));
      } finally {
        await irohSrv.close();
      }
    } finally {
      await peerCliSrv.close();
      await peerCliRemoteSrv.close();
    }
  } finally {
    try { fs.rmSync(tmpDir, { recursive: true, force: true }); } catch {}
  }

  // USB Direct detection & priority ranking
  check('USB tethering IP & interface detection',
    isUsbTetheringIp('192.168.42.129') === true &&
    isUsbTetheringIp('192.168.1.50', 'Remote NDIS based Internet Sharing Device') === true &&
    isUsbTetheringIp('192.168.1.50', 'Wi-Fi') === false &&
    classifyLanHost('192.168.42.129') === 'usb-direct' &&
    classifyLanHost('192.168.1.50', 'Wi-Fi') === 'lan-direct');
  check('USB tethering ranks ahead of Wi-Fi',
    rankLanIp('192.168.42.129') < rankLanIp('192.168.1.50') &&
    rankLanIp('192.168.137.1', 'USB Ethernet') < rankLanIp('192.168.1.50', 'Wi-Fi'));
  {
    const sampleIpconfig = [
      'Windows IP Configuration',
      '',
      'Ethernet adapter Ethernet 3:',
      '   Description . . . . . . . . . . . : Remote NDIS based Internet Sharing Device',
      '   IPv4 Address. . . . . . . . . . . : 10.95.149.193(Preferred)',
      '   Subnet Mask . . . . . . . . . . . : 255.255.255.0',
      '',
      'Wireless LAN adapter Wi-Fi:',
      '   Description . . . . . . . . . . . : Intel(R) Wi-Fi 6E AX211 160MHz',
      '   IPv4 Address. . . . . . . . . . . : 192.168.1.50(Preferred)',
      '',
      'Ethernet adapter VirtualBox Host-Only Network:',
      '   Description . . . . . . . . . . . : VirtualBox Host-Only Ethernet Adapter',
      '   IPv4 Address. . . . . . . . . . . : 192.168.56.1(Preferred)',
    ].join('\r\n');
    const parsedUsb = parseWindowsIpconfigUsbAdapters(sampleIpconfig);
    check('parseWindowsIpconfigUsbAdapters detects Remote NDIS Ethernet 3 without false positives',
      parsedUsb.aliases.has('Ethernet 3') &&
      parsedUsb.ips.has('10.95.149.193') &&
      !parsedUsb.aliases.has('Wi-Fi') &&
      !parsedUsb.ips.has('192.168.1.50') &&
      !parsedUsb.ips.has('192.168.56.1'));
  }

  // LAN Direct WebSocket Upgrade Proxy (/api/pc-audio/ws)
  {
    const net = require('node:net');
    const tls = require('node:tls');
    const lanDirectMod = require('./lib/lan-direct');
    const wsUpstream = net.createServer((sock) => {
      sock.once('data', (chunk) => {
        const text = chunk.toString('utf8');
        if (text.startsWith('GET /api/pc-audio/ws HTTP/1.1')) {
          sock.write(
            'HTTP/1.1 101 Switching Protocols\r\n' +
            'Upgrade: websocket\r\n' +
            'Connection: Upgrade\r\n' +
            'Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n'
          );
          sock.write('LAN_WS_OK');
          sock.on('data', (echo) => sock.write(echo));
        } else {
          sock.end('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n');
        }
      });
    });
    await new Promise((r) => wsUpstream.listen(0, '127.0.0.1', r));
    const wsUpstreamPort = wsUpstream.address().port;

    const lanSrv = await lanDirectMod.createLanDirectServer({
      targetPort: wsUpstreamPort,
      bindHost: '127.0.0.1',
      allowLoopback: true
    });
    const lanBridge = await lanDirectMod.createLanDirectLocalBridge({
      host: '127.0.0.1',
      port: lanSrv.port,
      token: lanSrv.token,
      certSha256: lanSrv.certSha256,
      localPort: 0
    });
    try {
      const okRes = await new Promise((resolve, reject) => {
        const s = net.connect(lanBridge.localPort, '127.0.0.1', () => {
          s.write(
            'GET /api/pc-audio/ws HTTP/1.1\r\n' +
            `Host: 127.0.0.1:${lanBridge.localPort}\r\n` +
            'Upgrade: websocket\r\n' +
            'Connection: Upgrade\r\n' +
            'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n' +
            'Sec-WebSocket-Version: 13\r\n\r\n'
          );
        });
        let data = '';
        let sentPing = false;
        const timer = setTimeout(() => { s.destroy(); resolve(data); }, 2000);
        s.on('data', (d) => {
          data += d.toString('utf8');
          if (!sentPing && data.includes('LAN_WS_OK')) {
            sentPing = true;
            s.write('ECHO_BACK');
          }
          if (data.includes('ECHO_BACK')) {
            clearTimeout(timer);
            s.destroy();
            resolve(data);
          }
        });
        s.on('error', (e) => { clearTimeout(timer); reject(e); });
      });
      check('LAN Direct bridge->TLS server proxies /api/pc-audio/ws HTTP 101 bidirectionally',
        okRes.includes('HTTP/1.1 101 Switching Protocols') &&
        okRes.includes('LAN_WS_OK') &&
        okRes.includes('ECHO_BACK'));

      const badPathRes = await new Promise((resolve) => {
        const s = net.connect(lanBridge.localPort, '127.0.0.1', () => {
          s.write(
            'GET /other-ws HTTP/1.1\r\n' +
            `Host: 127.0.0.1:${lanBridge.localPort}\r\n` +
            'Upgrade: websocket\r\nConnection: Upgrade\r\n\r\n'
          );
        });
        let data = '';
        s.on('data', (d) => { data += d.toString('utf8'); });
        s.on('end', () => resolve(data));
        s.on('close', () => resolve(data));
      });
      check('LAN Direct bridge rejects non-/api/pc-audio/ws upgrade with 404',
        badPathRes.startsWith('HTTP/1.1 404'));

      const badTokRes = await new Promise((resolve) => {
        const s = tls.connect({ host: '127.0.0.1', port: lanSrv.port, rejectUnauthorized: false }, () => {
          s.write(
            'GET /api/pc-audio/ws HTTP/1.1\r\n' +
            `Host: 127.0.0.1:${lanSrv.port}\r\n` +
            'x-p2pbeam-lan-token: deadbeef\r\n' +
            'Upgrade: websocket\r\nConnection: Upgrade\r\n' +
            'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n' +
            'Sec-WebSocket-Version: 13\r\n\r\n'
          );
        });
        let data = '';
        s.on('data', (d) => { data += d.toString('utf8'); });
        s.on('end', () => resolve(data));
        s.on('close', () => resolve(data));
      });
      check('LAN Direct TLS server rejects invalid token on /api/pc-audio/ws with 403',
        badTokRes.startsWith('HTTP/1.1 403'));
    } finally {
      await lanBridge.close();
      await lanSrv.close();
      await new Promise((r) => wsUpstream.close(r));
    }
  }

  const failed = results.filter((r) => !r.ok);
  console.log(`\n${results.length - failed.length}/${results.length} checks passed`);
  if (failed.length) {
    console.log('failed: ' + failed.map((f) => f.name).join(' | '));
    process.exitCode = 1;
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
