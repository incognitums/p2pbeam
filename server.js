#!/usr/bin/env node
'use strict';

/**
 * p2pbeam - an MCP server that exposes one workspace directory over loopback so a
 * p2pgate tunnel can be its only door.
 *
 * Why no shell tool: a tool that runs an arbitrary command string makes the
 * workspace root advisory - `cd ..` and `cat ~/.ssh/*` are one string away, and
 * Android has no sandbox for the Termux user. `job_run` therefore takes a name
 * from an allowlist in the config, never a command line.
 */

const http = require('node:http');
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');
const os = require('node:os');
const { spawn } = require('node:child_process');

const NAME = 'p2pbeam';
const VERSION = '0.1.0';
const MAX_READ = 256 * 1024;

function parseArgs(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (!a.startsWith('--')) continue;
    const key = a.slice(2);
    const next = argv[i + 1];
    if (!next || next.startsWith('--')) out[key] = true;
    else { out[key] = next; i++; }
  }
  return out;
}

function loadConfig(args) {
  let cfg = {};
  const cfgPath = args.config || path.join(__dirname, 'config.json');
  if (fs.existsSync(cfgPath)) {
    cfg = JSON.parse(fs.readFileSync(cfgPath, 'utf8'));
  }
  const root = path.resolve(args.root || cfg.root || process.cwd());
  return {
    root,
    host: args.host || cfg.host || '127.0.0.1',
    port: Number(args.port || cfg.port || 8787),
    token: args.token || cfg.token || process.env.P2PBEAM_TOKEN || null,
    jobs: cfg.jobs || {},
    maxRead: Number(cfg.maxRead || MAX_READ),
    auditPath: args.audit || cfg.auditPath || null,
    auditMaxBytes: Number(cfg.auditMaxBytes || 1048576)
  };
}

const cfg = loadConfig(parseArgs(process.argv.slice(2)));
const rootReal = fs.realpathSync(cfg.root);

// A workspace of "/" turns a bounded tool surface into every file on the device.
if (rootReal === path.parse(rootReal).root) {
  process.stderr.write(`[p2pbeam] refusing to run: root is the filesystem root (${rootReal})\n`);
  process.exit(2);
}
if (rootReal === fs.realpathSync(os.homedir())) {
  process.stderr.write(`[p2pbeam] warning: root is the whole home directory (${rootReal}); every file the user owns is reachable\n`);
}

// A filesystem endpoint on a reachable address without a token is an open share.
const LOOPBACK = new Set(['127.0.0.1', '::1', 'localhost']);
if (!LOOPBACK.has(cfg.host) && !cfg.token) {
  process.stderr.write(`[p2pbeam] refusing to bind ${cfg.host} without a token - set "token" or bind 127.0.0.1\n`);
  process.exit(1);
}

function log(...parts) {
  process.stderr.write(`[p2pbeam ${new Date().toISOString()}] ${parts.join(' ')}\n`);
}

class ToolError extends Error {
  constructor(code, message) { super(`${code}: ${message}`); this.code = code; }
}

// Env vars a spawned job has no business reading: the server's own token and anything
// that looks like a credential (winhelm-mcp learned this the hard way; see its
// getCleanChildEnv).
const SECRET_ENV_RE = /(^MCP_|^WINHELM_|^P2PBEAM_TOKEN$|^AUTH_TOKEN$|^SECRET$|_TOKEN$|_SECRET$|^AWS_|^SSH_AUTH_SOCK$)/i;

function cleanEnv() {
  const env = {};
  for (const [key, value] of Object.entries(process.env)) {
    if (!SECRET_ENV_RE.test(key)) env[key] = value;
  }
  env.P2PBEAM_ROOT = rootReal;
  return env;
}

// Killing the direct child leaves its grandchildren running (npm -> node -> esbuild).
// POSIX gets its own process group so one signal reaches all of them; Windows needs
// taskkill /T, where process groups do not behave the same way.
function killTree(child) {
  if (!child || !child.pid) return;
  if (process.platform === 'win32') {
    try { spawn('taskkill', ['/PID', String(child.pid), '/T', '/F'], { stdio: 'ignore', windowsHide: true }); } catch { }
    return;
  }
  try { process.kill(-child.pid, 'SIGKILL'); return; } catch { }
  try { child.kill('SIGKILL'); } catch { }
}

let auditBytes = 0;
function audit(entry) {
  if (!cfg.auditPath) return;
  const line = JSON.stringify({ ts: new Date().toISOString(), ...entry }) + '\n';
  auditBytes += Buffer.byteLength(line);
  if (auditBytes > cfg.auditMaxBytes) {
    try { fs.renameSync(cfg.auditPath, cfg.auditPath + '.1'); } catch { }
    auditBytes = 0;
  }
  fs.appendFile(cfg.auditPath, line, () => { });
}

// Argument previews reach the audit log: short, and never the secret itself.
function argsPreview(args) {
  let text = '';
  try { text = JSON.stringify(args); } catch { text = '[unserializable]'; }
  text = text.replace(/"(token|password|secret|passphrase|apiKey|api_key)"\s*:\s*"[^"]*"/gi, '"$1":"***"');
  return text.length > 200 ? text.slice(0, 200) + '\u2026' : text;
}

/**
 * Resolve a client path inside the workspace, following symlinks for the deepest
 * existing ancestor so a link cannot be used to step outside the root.
 */
function resolveInRoot(input) {
  const rel = String(input == null ? '' : input).replace(/^\/+/, '');
  const candidate = path.resolve(rootReal, rel);
  if (candidate !== rootReal && !candidate.startsWith(rootReal + path.sep)) {
    throw new ToolError('E_PATH_OUTSIDE', 'path escapes the workspace');
  }
  let probe = candidate;
  const missing = [];
  while (!fs.existsSync(probe)) {
    missing.push(path.basename(probe));
    const parent = path.dirname(probe);
    if (parent === probe) break;
    probe = parent;
  }
  const realProbe = fs.realpathSync(probe);
  if (realProbe !== rootReal && !realProbe.startsWith(rootReal + path.sep)) {
    throw new ToolError('E_PATH_OUTSIDE', 'path resolves outside the workspace through a link');
  }
  return missing.length ? path.join(realProbe, ...missing.reverse()) : realProbe;
}

const TOOLS = [
  {
    name: 'sys_info',
    description: 'Where this server runs: platform, arch, node version, workspace root and the allowed job names.',
    inputSchema: { type: 'object', properties: {}, additionalProperties: false }
  },
  {
    name: 'fs_list',
    description: 'List a directory inside the workspace. Paths are relative to the workspace root; "/" is the root.',
    inputSchema: {
      type: 'object',
      properties: { path: { type: 'string', description: 'directory path, default the root' } },
      additionalProperties: false
    }
  },
  {
    name: 'fs_read',
    description: 'Read a file inside the workspace. Returns utf8 text, or base64 when the bytes are not text.',
    inputSchema: {
      type: 'object',
      properties: {
        path: { type: 'string' },
        offset: { type: 'number', description: 'byte offset, default 0' },
        length: { type: 'number', description: `bytes to read, max ${MAX_READ}` }
      },
      required: ['path'],
      additionalProperties: false
    }
  },
  {
    name: 'fs_write',
    description: 'Write or append a file inside the workspace. Encoding utf8 (default) or base64.',
    inputSchema: {
      type: 'object',
      properties: {
        path: { type: 'string' },
        data: { type: 'string' },
        encoding: { type: 'string', enum: ['utf8', 'base64'] },
        append: { type: 'boolean' }
      },
      required: ['path', 'data'],
      additionalProperties: false
    }
  },
  {
    name: 'fs_stat',
    description: 'Size, type and modification time of a path inside the workspace.',
    inputSchema: { type: 'object', properties: { path: { type: 'string' } }, required: ['path'], additionalProperties: false }
  },
  {
    name: 'job_run',
    description: 'Run one of the named jobs from the server config in the workspace root. No command strings are accepted.',
    inputSchema: {
      type: 'object',
      properties: { name: { type: 'string', description: 'a job name from sys_info' } },
      required: ['name'],
      additionalProperties: false
    }
  }
];

async function callTool(name, args) {
  switch (name) {
    case 'sys_info':
      return {
        platform: process.platform,
        arch: process.arch,
        node: process.version,
        root: rootReal,
        hostname: os.hostname(),
        jobs: Object.keys(cfg.jobs)
      };

    case 'fs_list': {
      const dir = resolveInRoot(args && args.path);
      const entries = await fsp.readdir(dir, { withFileTypes: true });
      const out = [];
      for (const e of entries) {
        const full = path.join(dir, e.name);
        let st = null;
        try { st = await fsp.lstat(full); } catch { /* raced with a delete */ }
        out.push({
          name: e.name,
          type: e.isDirectory() ? 'dir' : e.isSymbolicLink() ? 'link' : 'file',
          size: st ? st.size : null,
          mtimeMs: st ? Math.round(st.mtimeMs) : null
        });
      }
      out.sort((a, b) => (a.type === b.type ? a.name.localeCompare(b.name) : a.type === 'dir' ? -1 : 1));
      return { path: path.relative(rootReal, dir) || '.', count: out.length, entries: out };
    }

    case 'fs_read': {
      const file = resolveInRoot(args && args.path);
      const st = await fsp.stat(file);
      if (!st.isFile()) throw new ToolError('E_NOT_FILE', 'path is not a regular file');
      const offset = Math.max(0, Number(args.offset || 0));
      const length = Math.min(Number(args.length || cfg.maxRead), cfg.maxRead);
      const fh = await fsp.open(file, 'r');
      try {
        const buf = Buffer.alloc(Math.max(0, Math.min(length, st.size - offset)));
        const { bytesRead } = await fh.read(buf, 0, buf.length, offset);
        const slice = buf.subarray(0, bytesRead);
        const binary = slice.includes(0);
        return {
          path: path.relative(rootReal, file),
          size: st.size,
          offset,
          bytesRead,
          encoding: binary ? 'base64' : 'utf8',
          truncated: offset + bytesRead < st.size,
          data: slice.toString(binary ? 'base64' : 'utf8')
        };
      } finally { await fh.close(); }
    }

    case 'fs_write': {
      const file = resolveInRoot(args && args.path);
      const enc = args.encoding === 'base64' ? 'base64' : 'utf8';
      const buf = Buffer.from(String(args.data == null ? '' : args.data), enc);
      await fsp.mkdir(path.dirname(file), { recursive: true });
      await fsp.writeFile(file, buf, { flag: args.append ? 'a' : 'w' });
      return { path: path.relative(rootReal, file), bytesWritten: buf.length, append: !!args.append };
    }

    case 'fs_stat': {
      const target = resolveInRoot(args && args.path);
      const st = await fsp.stat(target);
      return {
        path: path.relative(rootReal, target) || '.',
        type: st.isDirectory() ? 'dir' : 'file',
        size: st.size,
        mtimeMs: Math.round(st.mtimeMs),
        mode: '0' + (st.mode & 0o777).toString(8)
      };
    }

    case 'job_run': {
      const jobName = String((args && args.name) || '');
      const job = cfg.jobs[jobName];
      if (!job) throw new ToolError('E_NO_JOB', `unknown job "${jobName}" - allowed: ${Object.keys(cfg.jobs).join(', ') || 'none'}`);
      const cmd = Array.isArray(job) ? job[0] : job.cmd;
      const argv = Array.isArray(job) ? job.slice(1) : (job.args || []);
      const timeoutMs = Number((Array.isArray(job) ? {} : job).timeoutMs || 120000);
      return await new Promise((resolve) => {
        const child = spawn(cmd, argv, {
          cwd: rootReal,
          env: cleanEnv(),
          detached: process.platform !== 'win32',
          stdio: ['ignore', 'pipe', 'pipe']
        });
        let out = '';
        let err = '';
        const cap = 64 * 1024;
        // Append only what still fits: checking before the append lets the last chunk
        // push the buffer past the cap, which makes the limit depend on chunk size.
        child.stdout.on('data', (d) => { if (out.length < cap) out += d.toString('utf8').slice(0, cap - out.length); });
        child.stderr.on('data', (d) => { if (err.length < cap) err += d.toString('utf8').slice(0, cap - err.length); });
        const timer = setTimeout(() => { killTree(child); }, timeoutMs);
        child.on('error', (e) => {
          clearTimeout(timer);
          resolve({ job: jobName, error: e.message, exitCode: null });
        });
        child.on('close', (code, signal) => {
          clearTimeout(timer);
          resolve({
            job: jobName,
            exitCode: code,
            signal: signal || null,
            stdout: out,
            stderr: err,
            truncated: out.length >= cap || err.length >= cap
          });
        });
      });
    }

    default:
      throw new ToolError('E_NO_TOOL', `unknown tool "${name}"`);
  }
}

function jsonrpcResult(id, result) { return { jsonrpc: '2.0', id, result }; }
function jsonrpcError(id, code, message, data) {
  const err = { code, message };
  if (data !== undefined) err.data = data;
  return { jsonrpc: '2.0', id, error: err };
}

async function handleMessage(msg) {
  const { id, method, params } = msg || {};
  const isNotification = id === undefined || id === null;

  if (method === 'initialize') {
    return jsonrpcResult(id, {
      protocolVersion: (params && params.protocolVersion) || '2025-03-26',
      capabilities: { tools: {} },
      serverInfo: { name: NAME, version: VERSION }
    });
  }
  if (method === 'notifications/initialized' || method === 'initialized') return null;
  if (method === 'ping') return jsonrpcResult(id, {});
  if (method === 'tools/list') return jsonrpcResult(id, { tools: TOOLS });

  if (method === 'tools/call') {
    const name = params && params.name;
    const args = (params && params.arguments) || {};
    const started = Date.now();
    try {
      const result = await callTool(name, args);
      audit({ tool: name, ok: true, ms: Date.now() - started, args: argsPreview(args) });
      return jsonrpcResult(id, { content: [{ type: 'text', text: JSON.stringify(result, null, 2) }] });
    } catch (e) {
      const text = e instanceof ToolError ? e.message : `${e.code || 'E_FAIL'}: ${e.message}`;
      audit({ tool: name, ok: false, ms: Date.now() - started, args: argsPreview(args), error: e.code || 'E_FAIL' });
      return jsonrpcResult(id, { isError: true, content: [{ type: 'text', text }] });
    }
  }

  if (isNotification) return null;
  return jsonrpcError(id, -32601, `method not found: ${method}`);
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (c) => {
      size += c.length;
      if (size > 8 * 1024 * 1024) { reject(new Error('body too large')); req.destroy(); return; }
      chunks.push(c);
    });
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
    req.on('error', reject);
  });
}

function authorized(req) {
  if (!cfg.token) return true;
  const h = req.headers['authorization'] || '';
  const m = /^Bearer\s+(.+)$/i.exec(h);
  const provided = m ? m[1].trim() : String(req.headers['x-p2pbeam-token'] || '').trim();
  return provided.length > 0 && provided === cfg.token;
}

const server = http.createServer(async (req, res) => {
  const started = Date.now();
  // Fixed base on purpose: only the path is used, so the Host header never becomes
  // part of a URL that other code might trust.
  const url = new URL(req.url, 'http://127.0.0.1');

  if (req.method === 'GET' && (url.pathname === '/healthz' || url.pathname === '/')) {
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ ok: true, server: NAME, version: VERSION, root: rootReal, jobs: Object.keys(cfg.jobs) }));
    return;
  }

  if (url.pathname !== '/mcp') {
    res.writeHead(404, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ error: 'not found' }));
    return;
  }
  if (req.method !== 'POST') {
    res.writeHead(405, { 'content-type': 'application/json', allow: 'POST' });
    res.end(JSON.stringify({ error: 'use POST' }));
    return;
  }
  if (!authorized(req)) {
    res.writeHead(401, { 'content-type': 'application/json' });
    res.end(JSON.stringify(jsonrpcError(null, -32001, 'unauthorized')));
    return;
  }

  let payload;
  try {
    payload = JSON.parse(await readBody(req));
  } catch (e) {
    res.writeHead(400, { 'content-type': 'application/json' });
    res.end(JSON.stringify(jsonrpcError(null, -32700, `parse error: ${e.message}`)));
    return;
  }

  try {
    if (Array.isArray(payload)) {
      const results = [];
      for (const m of payload) {
        const r = await handleMessage(m);
        if (r) results.push(r);
      }
      if (results.length === 0) { res.writeHead(202); res.end(); return; }
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify(results));
      return;
    }

    const out = await handleMessage(payload);
    if (!out) { res.writeHead(202); res.end(); return; }
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify(out));
  } catch (e) {
    log('handler failed', e.message);
    res.writeHead(500, { 'content-type': 'application/json' });
    res.end(JSON.stringify(jsonrpcError(payload && payload.id, -32603, `internal error: ${e.message}`)));
  } finally {
    log(`${req.method} ${url.pathname} ${payload && payload.method ? payload.method : '-'} ${Date.now() - started}ms`);
  }
});

server.listen(cfg.port, cfg.host, () => {
  log(`listening on http://${cfg.host}:${cfg.port}/mcp`);
  log(`workspace root: ${rootReal}`);
  log(`jobs: ${Object.keys(cfg.jobs).join(', ') || 'none'}`);
  log(`token: ${cfg.token ? 'required' : 'not set (loopback only)'}`);
});

for (const sig of ['SIGINT', 'SIGTERM']) {
  process.on(sig, () => {
    log(`${sig} - shutting down`);
    server.close(() => process.exit(0));
  });
}
