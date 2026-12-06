'use strict';

/**
 * Local MCP Bridges (loopback-only 127.0.0.1):
 *  - http-proxy : auto-resolves a local process's listening port (Windows/Linux)
 *                 and proxies HTTP with `Host: 127.0.0.1:<port>` rewrite.
 *  - stdio      : wraps a server-allowlisted stdio MCP executable into HTTP POST /mcp.
 *
 * Guardrails:
 *  - Binds 127.0.0.1 only.
 *  - Reuses an already-listening port instead of failing with EADDRINUSE.
 *  - stdio commands come strictly from server-side config, never client requests.
 */

const http = require('node:http');
const path = require('node:path');
const { execFile, spawn } = require('node:child_process');
const { probeTcpPort } = require('./targets');

function resolveExeListeningPort(exePath) {
  const target = String(exePath || '').trim();
  if (!target) return Promise.resolve(null);

  if (process.platform === 'win32') {
    const escaped = target.replace(/'/g, "''");
    const isFull = escaped.includes('\\') || escaped.includes('/');
    const filter = isFull
      ? `$_.ExecutablePath -and $_.ExecutablePath.Equals('${escaped}', 'OrdinalIgnoreCase')`
      : `$_.Name -and $_.Name.Equals('${escaped}', 'OrdinalIgnoreCase')`;
    const ps = [
      `$pids = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object { ${filter} } | Select-Object -ExpandProperty ProcessId)`,
      `if (-not $pids -or $pids.Count -eq 0) { exit 0 }`,
      `$c = Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue | Where-Object { $pids -contains $_.OwningProcess -and ($_.LocalAddress -eq '127.0.0.1' -or $_.LocalAddress -eq '::1') } | Select-Object -First 1 -ExpandProperty LocalPort`,
      `if ($c) { Write-Output $c }`
    ].join('; ');

    return new Promise((resolve) => {
      execFile('powershell.exe', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-Command', ps], { timeout: 5000, windowsHide: true }, (err, stdout) => {
        if (err) { resolve(null); return; }
        const port = Number.parseInt(String(stdout || '').trim(), 10);
        resolve(Number.isInteger(port) && port > 0 && port <= 65535 ? port : null);
      });
    });
  }

  // Linux / POSIX fallback via `ss -tlpn`
  const baseName = path.basename(target);
  return new Promise((resolve) => {
    execFile('ss', ['-tlpn'], { timeout: 4000 }, (err, stdout) => {
      if (err) { resolve(null); return; }
      for (const line of String(stdout || '').split(/\r?\n/)) {
        if (!line.includes(baseName)) continue;
        const m = line.match(/(?:127\.0\.0\.1|\[::1\]):(\d+)\s/);
        if (m) {
          const port = Number.parseInt(m[1], 10);
          if (Number.isInteger(port) && port > 0 && port <= 65535) { resolve(port); return; }
        }
      }
      resolve(null);
    });
  });
}

function readHttpBody(req, limit = 2 * 1024 * 1024) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (c) => {
      size += c.length;
      if (size > limit) { reject(new Error('body too large')); req.destroy(); return; }
      chunks.push(c);
    });
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
    req.on('error', reject);
  });
}

function createHttpProxyBridge(def, log = () => {}) {
  const name = String(def.name || `proxy-${def.listenPort}`);
  const listenPort = Number(def.listenPort);
  const rewriteHost = def.rewriteHost !== false;
  let cachedPort = Number(def.targetPort) > 0 ? Number(def.targetPort) : null;
  let lastCheck = 0;
  let server = null;

  async function getTargetPort(force = false) {
    if (!def.targetExePath) return cachedPort;
    const now = Date.now();
    if (!force && cachedPort && now - lastCheck < 15000) return cachedPort;
    lastCheck = now;
    const found = await resolveExeListeningPort(def.targetExePath);
    if (found) cachedPort = found;
    return cachedPort;
  }

  function forward(req, res, port, retry) {
    const headers = { ...req.headers };
    if (rewriteHost) {
      headers.host = `127.0.0.1:${port}`;
      delete headers.origin;
    }
    const up = http.request({ hostname: '127.0.0.1', port, path: req.url || '/', method: req.method, headers }, (upRes) => {
      res.writeHead(upRes.statusCode || 502, upRes.headers);
      upRes.pipe(res);
    });
    up.on('error', async (err) => {
      if (retry && def.targetExePath) {
        const refreshed = await getTargetPort(true);
        if (refreshed && refreshed !== port) { forward(req, res, refreshed, false); return; }
      }
      if (!res.headersSent) {
        res.writeHead(502, { 'content-type': 'application/json' });
        res.end(JSON.stringify({ ok: false, error: `upstream ${name} unreachable: ${err.code || err.message}` }));
      }
    });
    req.pipe(up);
  }

  return {
    name,
    type: 'http-proxy',
    listenPort,
    async start() {
      if (await probeTcpPort(listenPort, 400)) {
        log(`[bridge:${name}] reusing existing listener on 127.0.0.1:${listenPort}`);
        return { reused: true, port: listenPort };
      }
      server = http.createServer(async (req, res) => {
        const port = await getTargetPort(false);
        if (!port) {
          res.writeHead(503, { 'content-type': 'application/json' });
          res.end(JSON.stringify({ ok: false, error: `target port for ${name} not resolved` }));
          return;
        }
        forward(req, res, port, true);
      });
      await new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen(listenPort, '127.0.0.1', resolve);
      });
      log(`[bridge:${name}] http-proxy listening on 127.0.0.1:${listenPort}`);
      return { reused: false, port: server.address().port };
    },
    async stop() {
      if (server) {
        await new Promise((r) => server.close(r));
        server = null;
      }
    }
  };
}

function createStdioBridge(def, log = () => {}) {
  const name = String(def.name || `stdio-${def.listenPort}`);
  const listenPort = Number(def.listenPort);
  const command = String(def.command || '').trim();
  const args = Array.isArray(def.args) ? def.args.map(String) : [];
  if (!command) throw new Error(`stdio bridge "${name}" requires command`);

  let child = null;
  let server = null;
  let buf = '';
  const pending = new Map();

  function ensureChild() {
    if (child && child.exitCode === null && !child.killed) return child;
    child = spawn(command, args, { stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true });
    child.stdout.on('data', (chunk) => {
      buf += chunk.toString('utf8');
      let nl;
      while ((nl = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, nl).trim();
        buf = buf.slice(nl + 1);
        if (!line) continue;
        try {
          const msg = JSON.parse(line);
          if (msg.id !== undefined && pending.has(msg.id)) {
            const { resolve, timer } = pending.get(msg.id);
            clearTimeout(timer);
            pending.delete(msg.id);
            resolve(msg);
          }
        } catch {
          // Ignore non-JSON stdout lines.
        }
      }
    });
    child.stderr.on('data', (c) => log(`[bridge:${name}:err] ${String(c).trim()}`));
    child.on('exit', () => {
      for (const { reject, timer } of pending.values()) {
        clearTimeout(timer);
        reject(new Error(`stdio child ${name} exited`));
      }
      pending.clear();
      child = null;
    });
    return child;
  }

  function rpcCall(msg, timeoutMs = 30000) {
    const proc = ensureChild();
    if (msg.id === undefined) {
      proc.stdin.write(JSON.stringify(msg) + '\n');
      return Promise.resolve(null);
    }
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        pending.delete(msg.id);
        reject(new Error(`stdio bridge ${name} timeout`));
      }, timeoutMs);
      pending.set(msg.id, { resolve, reject, timer });
      proc.stdin.write(JSON.stringify(msg) + '\n');
    });
  }

  return {
    name,
    type: 'stdio',
    listenPort,
    async start() {
      if (await probeTcpPort(listenPort, 400)) {
        log(`[bridge:${name}] reusing existing listener on 127.0.0.1:${listenPort}`);
        return { reused: true, port: listenPort };
      }
      server = http.createServer(async (req, res) => {
        const urlPath = (req.url || '/').split('?')[0];
        if (req.method === 'GET' && (urlPath === '/health' || urlPath === '/healthz')) {
          res.writeHead(200, { 'content-type': 'application/json' });
          res.end(JSON.stringify({ ok: true, bridge: name, type: 'stdio' }));
          return;
        }
        if (req.method !== 'POST' || urlPath !== '/mcp') {
          res.writeHead(404, { 'content-type': 'application/json' });
          res.end('{"ok":false,"error":"NOT_FOUND"}');
          return;
        }
        try {
          const raw = await readHttpBody(req);
          const msg = JSON.parse(raw);
          const reply = await rpcCall(msg);
          if (reply === null) {
            res.writeHead(202);
            res.end();
            return;
          }
          res.writeHead(200, { 'content-type': 'application/json' });
          res.end(JSON.stringify(reply));
        } catch (err) {
          res.writeHead(502, { 'content-type': 'application/json' });
          res.end(JSON.stringify({ ok: false, error: err.message }));
        }
      });
      await new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen(listenPort, '127.0.0.1', resolve);
      });
      log(`[bridge:${name}] stdio->HTTP listening on 127.0.0.1:${listenPort}`);
      return { reused: false, port: server.address().port };
    },
    async stop() {
      if (server) {
        await new Promise((r) => server.close(r));
        server = null;
      }
      if (child) {
        try { child.kill(); } catch {}
        child = null;
      }
    }
  };
}

function createBridgeManager(defs = [], log = () => {}) {
  const handles = [];
  for (const def of defs) {
    if (!def || def.enabled === false) continue;
    if (def.type === 'stdio') handles.push(createStdioBridge(def, log));
    else handles.push(createHttpProxyBridge(def, log));
  }
  return {
    async startAll() {
      const results = [];
      for (const h of handles) results.push({ name: h.name, ...(await h.start()) });
      return results;
    },
    async stopAll() {
      for (const h of handles) await h.stop();
    }
  };
}

module.exports = {
  resolveExeListeningPort,
  createHttpProxyBridge,
  createStdioBridge,
  createBridgeManager
};
