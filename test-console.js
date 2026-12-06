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
const { createStdioBridge, createHttpProxyBridge } = require('./lib/bridges');
const { isAllowedHost, isAllowedOrigin } = require('./lib/http-ui');
const { createServerConsole, serverConsoleOptionsFromArgs } = require('./console-server');
const { parseDurationMs, startQuickShare } = require('./lib/share');
const { createClientConsole, classifyClientAuthLog } = require('./console-client');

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
    { name: 'winhelm', host: '127.0.0.1', port: 18790, enabled: true },
    { name: 'browse', host: '127.0.0.1', port: 19989, enabled: false }
  ]);
  check('buildP2pGateTargetsMap only includes enabled targets',
    Object.keys(map).join(',') === 'winhelm' && isTargetPortAllowed([{ name: 'winhelm', port: 18790, enabled: true }], 18790));

  // 3. Trusted devices
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'p2pbeam_console_test_'));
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
      check('server console /api/status returns targets, devices & clientsSummary',
        st.status === 200 && st.json.ok && Array.isArray(st.json.targets) && st.json.clientsSummary && st.json.clientsSummary.connectedClients === 2);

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
        classifyClientAuthLog('TARGET files -> 127.0.0.1:18894') === null);

      const prev = await requestJson(cliUi.port, '/api/preview', {
        method: 'POST',
        token: cliUi.token,
        body: { input: pairStr }
      });
      check('client console /api/preview returns hostName and targets without secret',
        prev.status === 200 && prev.json.ok && prev.json.hostName === 'test-host' && prev.json.targets.length === 2 && !prev.json.masterSecret);
    } finally {
      await cliUi.close();
    }

    // 6. Local MCP Bridges (stdio -> HTTP MCP, and http-proxy with Host rewrite)
    const stdioBridge = createStdioBridge({
      name: 'echo-stdio',
      type: 'stdio',
      listenPort: 0,
      command: process.execPath,
      args: ['-e', 'process.stdin.on("data",d=>{for(const l of d.toString().split(/\\r?\\n/)){if(!l)continue;const m=JSON.parse(l);process.stdout.write(JSON.stringify({jsonrpc:"2.0",id:m.id,result:{echo:m.method}}) + "\\n")}})']
    });
    const stdioInfo = await stdioBridge.start();
    try {
      const mcpRes = await requestJson(stdioInfo.port, '/mcp', {
        method: 'POST',
        body: { jsonrpc: '2.0', id: 7, method: 'tools/list' }
      });
      check('stdio bridge converts JSON-RPC stdio to POST /mcp',
        mcpRes.status === 200 && mcpRes.json.result && mcpRes.json.result.echo === 'tools/list');
    } finally {
      await stdioBridge.stop();
    }

    const upstream = http.createServer((req, res) => {
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ host: req.headers.host }));
    });
    await new Promise((r) => upstream.listen(0, '127.0.0.1', r));
    const upPort = upstream.address().port;
    const proxyBridge = createHttpProxyBridge({ name: 'test-proxy', listenPort: 0, targetPort: upPort, rewriteHost: true });
    const proxyInfo = await proxyBridge.start();
    try {
      const pxRes = await requestJson(proxyInfo.port, '/health', { headers: { host: 'evil.example:9999' } });
      check('http-proxy bridge rewrites Host to 127.0.0.1:<port>',
        pxRes.status === 200 && pxRes.json.host === `127.0.0.1:${upPort}`);
    } finally {
      await proxyBridge.stop();
      await new Promise((r) => upstream.close(r));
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
      target: 'winhelm',
      localPort: 18890,
      targets: [{ name: 'winhelm', localPort: 18890 }, { name: 'files', localPort: 18894 }],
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
  } finally {
    try { fs.rmSync(tmpDir, { recursive: true, force: true }); } catch {}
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
