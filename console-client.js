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
const path = require('node:path');

const bridge = require('./lib/p2pgate-bridge');
const {
  decodePair,
  decryptPairBundle,
  isEncryptedPairInput
} = require('./lib/pairing');
const { probeTcpPort } = require('./lib/targets');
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

function classifyClientAuthLog(line) {
  const text = String(line || '');
  const low = text.toLowerCase();
  const isFailure = low.includes('authentication failed:') ||
    text.includes('ถูกปิดกั้น') ||
    text.includes('ไม่ได้รับอนุญาตบนเซิร์ฟเวอร์') ||
    text.includes('หมดอายุ') ||
    text.includes('ปฏิเสธการเชื่อมต่อ') ||
    low.includes('status_declined') ||
    low.includes('locked_out');
  if (!isFailure) return null;

  if (text.includes('ถูกปิดกั้นถาวร') || low.includes('p2pgate unlock') || low.includes('locked_out')) {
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

  const publicKeyHex = await ensureClientKey(keyPath);

  let activeTunnels = [];
  let logs = [];
  let state = 'idle';
  let lastError = null;
  let authError = null;
  let hostName = null;
  let lastSpec = null;
  let recoveryTimer = null;
  let recovering = false;
  let recoveryAttempts = 0;

  function pushLog(msg) {
    const line = `[${new Date().toISOString()}] ${msg}`;
    logs.push(line);
    if (logs.length > 150) logs.shift();
    appendLog(stateDir, 'client', msg);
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
      let deadListener = false;
      for (const t of activeTunnels) {
        if (t.session && t.session.muxActive === true) {
          t.everMuxActive = true;
        }
        const up = await probeTcpPort(t.localPort, 600);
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
          probeLocalHealth(t.localPort, 20000).finally(() => {
            t.probingDrop = false;
          });
        }
      }
      if (!deadListener) {
        recoveryAttempts = 0;
        return;
      }
      if (authError || state === 'declined') return;
      recovering = true;
      recoveryAttempts += 1;
      state = 'recovering';
      pushLog(`local listener down; auto-recovery attempt ${recoveryAttempts}/5`);
      try {
        await connectFromPair(lastSpec.pair, lastSpec.credential, { keepSpec: true });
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

  async function disconnectAll(clearSpec = true) {
    stopRecoveryMonitor();
    authError = null;
    if (clearSpec) lastSpec = null;
    const list = activeTunnels;
    activeTunnels = [];
    for (const t of list) {
      try { await t.session.close(); } catch {}
    }
    state = 'idle';
    hostName = null;
    if (clearSpec) pushLog('disconnected all tunnels');
  }

  async function connectFromPair(pair, overridePassword, opts = {}) {
    await disconnectAll(!opts.keepSpec);
    state = 'connecting';
    lastError = null;
    authError = null;
    hostName = pair.name || null;

    const credential = overridePassword || pair.password || undefined;
    lastSpec = { pair, credential };
    const started = [];

    try {
      for (const target of pair.targets) {
        const cfg = bridge.quickstart.createClientPasswordConfig({
          masterSecret: pair.masterSecret,
          clientKeyPath: keyPath,
          localPort: target.localPort
        });
        cfg.target = target.name;

        pushLog(`starting mux tunnel target=${target.name} -> 127.0.0.1:${target.localPort}`);
        const session = await bridge.client.startClient(cfg, {
          target: target.name,
          credential,
          mux: true,
          log: (line) => {
            pushLog(`[${target.name}] ${line}`);
            const text = String(line || '');
            if (/\b(TARGET |COMPRESS |MUX |TUNNEL )/.test(text) && !/not available|failed|error/i.test(text)) {
              authError = null;
              if (state === 'declined') state = 'connected';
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
          }
        });

        started.push({
          name: target.name,
          localPort: target.localPort,
          mcpUrl: `http://127.0.0.1:${target.localPort}/mcp`,
          session,
          everMuxActive: false,
          probingDrop: false
        });
      }

      activeTunnels = started;
      state = 'connected';
      startRecoveryMonitor();
      writeJsonPrivate(lastPairPath, {
        name: pair.name || null,
        targets: pair.targets,
        connectedAt: new Date().toISOString()
      });
    } catch (err) {
      for (const t of started) {
        try { await t.session.close(); } catch {}
      }
      activeTunnels = [];
      state = 'error';
      lastError = err.message || String(err);
      pushLog(`connect failed: ${lastError}`);
      throw err;
    }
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
        const tunnels = await Promise.all(activeTunnels.map(async (t) => ({
          name: t.name,
          localPort: t.localPort,
          mcpUrl: t.mcpUrl,
          muxActive: t.session.muxActive,
          activeConnections: t.session.activeConnections,
          listening: await probeTcpPort(t.localPort)
        })));

        sendJson(res, 200, {
          ok: true,
          state,
          hostName,
          publicKeyHex,
          lastError,
          authError,
          tunnels,
          lastSaved: readJson(lastPairPath, null),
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
        sendJson(res, 200, {
          ok: true,
          encrypted,
          needsPassphrase: false,
          hostName: pair.name || 'Unnamed Server',
          targets: pair.targets,
          hasPassword: Boolean(pair.password)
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

        await connectFromPair(pair, body.password || null);
        sendJson(res, 200, {
          ok: true,
          state,
          tunnels: activeTunnels.map((t) => ({
            name: t.name,
            localPort: t.localPort,
            mcpUrl: t.mcpUrl
          }))
        });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/disconnect') {
        await disconnectAll();
        sendJson(res, 200, { ok: true, state });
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
    publicKeyHex,
    async close() {
      await disconnectAll();
      await new Promise((resolve) => server.close(resolve));
    }
  };
}

if (require.main === module) {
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

module.exports = { createClientConsole, classifyClientAuthLog };
