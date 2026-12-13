#!/usr/bin/env node
'use strict';

/**
 * p2pbeam - Direct P2P File Sharing CLI & Web Consoles (zero Cloud, zero Tailscale).
 *
 *   node cli.js share     [dir] [--readonly|--upload|--full] [--name <label>] [--ttl 30m]
 *   node cli.js console   [--host 127.0.0.1] [--port 18889] [--state-dir ~/.p2pbeam]
 *   node cli.js client-ui [--port 18888] [--state-dir ~/.p2pbeam]
 *   node cli.js qr        <BEAM1.xxx|B2.xxx|URL> [--open]
 *   node cli.js pair      <BEAM1.xxx|B2.xxx> | --from-file <path> [--passphrase <pw>] [--port 18894] [--dry-run]
 *   node cli.js doctor
 */

const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const { spawn, spawnSync } = require('node:child_process');
const {
  normalizeMountTarget,
  mountWebDav,
  unmountWebDav,
  installTransientSocketGuards
} = require('./lib/airdrive');

const {
  TARGET_RE,
  SECRET_RE,
  encodePair,
  encodeCompactPair,
  decodePair,
  decryptPairBundle,
  isEncryptedPairInput,
  renderPairQrSvg,
  renderPairQrTerminal
} = require('./lib/pairing');
const bridge = require('./lib/p2pgate-bridge');
const { resolveP2pGateCommand, resolveP2pGateTransport, buildGateTransportArgs } = bridge;
const {
  createServerConsole,
  serverConsoleOptionsFromArgs,
  formatConsoleBanner
} = require('./console-server');
const { createClientConsole } = require('./console-client');
const { startQuickShare } = require('./lib/share');

function openExternalTarget(target, { isUrl = false } = {}) {
  if (process.platform === 'win32') {
    const comspec = process.env.ComSpec || path.join(process.env.SystemRoot || 'C:\\Windows', 'System32', 'cmd.exe');
    spawnSync(comspec, ['/c', 'start', '', target], { stdio: 'ignore', windowsHide: true });
  } else if (process.platform === 'linux') {
    const xdgBin = fs.existsSync('/usr/bin/xdg-open') ? '/usr/bin/xdg-open' : '/bin/xdg-open';
    if (fs.existsSync(xdgBin)) spawnSync(xdgBin, [target], { stdio: 'ignore' });
  } else if (process.platform === 'android') {
    const termuxPrefix = process.env.PREFIX || '/data/data/com.termux/files/usr';
    const termuxBin = path.join(termuxPrefix, 'bin', isUrl ? 'termux-open-url' : 'termux-open');
    if (fs.existsSync(termuxBin)) spawnSync(termuxBin, [target], { stdio: 'ignore' });
  }
}

const PKG_VERSION = require('./package.json').version;
const P2PGATE_DIR = path.join(os.homedir(), '.p2pgate');
const P2PGATE_SERVER = path.join(P2PGATE_DIR, 'config.json');
const P2PGATE_CLIENT = path.join(P2PGATE_DIR, 'client.json');

function out(line) { process.stdout.write(line + '\n'); }
function step(msg) { out('  [ok]   ' + msg); }
function info(msg) { out('  [info] ' + msg); }
function warn(msg) { out('  [warn] ' + msg); }
function fail(msg) { out('  [fail] ' + msg); }
function head(msg) { out('\n' + msg); }

const BOOLEAN_FLAGS = new Set([
  'readonly', 'upload', 'full', 'ephemeral', 'persist', 'no-qr', 'verbose',
  'beam1', 'no-color',
  'open', 'dry-run', 'auto-start', 'files-only', 'print-pairing', 'no-password', 'help', 'version'
]);

function parseArgs(argv) {
  const args = { _: [] };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (!a.startsWith('--')) { args._.push(a); continue; }
    const raw = a.slice(2);
    const eq = raw.indexOf('=');
    if (eq >= 0) {
      args[raw.slice(0, eq)] = raw.slice(eq + 1);
      continue;
    }
    if (BOOLEAN_FLAGS.has(raw)) {
      args[raw] = true;
      continue;
    }
    const next = argv[i + 1];
    if (next === undefined || next.startsWith('--')) args[raw] = true;
    else { args[raw] = next; i++; }
  }
  return args;
}

function readJson(file, fallback) {
  try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch { return fallback; }
}

function writeJsonPrivate(file, value) {
  fs.mkdirSync(path.dirname(file), { recursive: true, mode: 0o700 });
  const tmp = file + '.tmp-' + process.pid;
  fs.writeFileSync(tmp, JSON.stringify(value, null, 2) + '\n', { mode: 0o600 });
  fs.renameSync(tmp, file);
}

function buildClientConfig(pair, localPort) {
  return {
    mode: 'client',
    masterSecret: pair.masterSecret,
    localPort: Number(localPort),
    target: pair.target
  };
}

function p2pgateCmd(args, transport) {
  return resolveP2pGateCommand(args.p2pgate, { transport });
}

function resolveClientTransportOpts(args, pair) {
  const transport = resolveP2pGateTransport(
    args.transport !== undefined ? args.transport : (pair && pair.transport)
  );
  const remote = (args.remote && args.remote !== true ? String(args.remote).trim() : null)
    || (pair && pair.irohEndpointId)
    || undefined;
  const remoteAddr = (args['remote-addr'] && args['remote-addr'] !== true
    ? String(args['remote-addr']).trim()
    : (args.addr && args.addr !== true ? String(args.addr).trim() : null))
    || (pair && pair.irohDirectAddr)
    || undefined;
  return { transport, remote, remoteAddr };
}

function runP2p(p2p, argv, opts) {
  const r = spawnSync(p2p.bin, p2p.prefix.concat(argv), Object.assign({ encoding: 'utf8' }, opts || {}));
  return { ok: r.status === 0, status: r.status, stdout: (r.stdout || '').trim(), stderr: (r.stderr || '').trim() };
}

function httpHealth(port) {
  const http = require('node:http');
  const probe = (p, okStatuses) => new Promise((resolve) => {
    const req = http.get({ host: '127.0.0.1', port, path: p, timeout: 4000, headers: { connection: 'close' } }, (res) => {
      let body = '';
      res.on('data', (c) => { body += c.toString(); });
      res.on('end', () => resolve({
        ok: okStatuses.includes(res.statusCode),
        statusCode: res.statusCode,
        path: p,
        reason: 'status ' + res.statusCode,
        body
      }));
    });
    req.on('timeout', () => { req.destroy(); resolve({ ok: false, path: p, reason: 'timed out' }); });
    req.on('error', (e) => resolve({ ok: false, path: p, reason: e.code || e.message }));
  });
  return probe('/healthz', [200, 401])
    .then((r) => (r.ok ? r : probe('/health', [200, 401])))
    .then((r) => (r.ok ? r : probe('/', [200, 207, 401, 403])))
    .then((r) => (r.ok ? r : probe('/dav/', [200, 207, 401, 403])));
}

function portAnswers(port) {
  const net = require('node:net');
  return new Promise((resolve) => {
    const sock = net.connect({ host: '127.0.0.1', port }, () => { sock.destroy(); resolve(true); });
    sock.on('error', () => resolve(false));
    sock.setTimeout(700, () => { sock.destroy(); resolve(false); });
  });
}

async function cmdPair(args) {
  let blob = args._[1];
  if (!blob && args['from-file']) {
    try { blob = fs.readFileSync(path.resolve(args['from-file']), 'utf8').trim(); }
    catch (e) { fail('cannot read pairing file: ' + e.message); return 2; }
  }
  const dry = !!args['dry-run'];
  if (!blob) { fail('usage: pair <BEAM1.xxx|B2.xxx> | --from-file <path> [--passphrase <pw>] [--port 18894]'); return 2; }

  const typedPassword = args.password ? String(args.password) : null;

  head('p2pbeam pair');
  let pair;
  try {
    pair = isEncryptedPairInput(blob)
      ? decryptPairBundle(blob, args.passphrase)
      : decodePair(blob);
  } catch (e) {
    fail(e.message);
    return 2;
  }

  const localPort = Number(args.port || pair.localPort || 18894);
  step('target "' + pair.target + '" from ' + (pair.name || 'an unnamed machine'));
  const effectivePassword = typedPassword || pair.password;
  if (effectivePassword) info('password provided (challenge answered automatically)');
  else warn('no password in the string: the first connection will require trusted_devices or Session PIN');

  const clientCfgPath = path.resolve(args.config || path.join(P2PGATE_DIR, 'client.' + pair.target + '.json'));
  const clientCfg = buildClientConfig(pair, localPort);
  if (!dry) {
    if (fs.existsSync(clientCfgPath)) {
      const bak = clientCfgPath + '.bak-' + new Date().toISOString().replace(/[:.]/g, '-');
      fs.copyFileSync(clientCfgPath, bak);
      fs.chmodSync(bak, 0o600);
      step('existing config backed up to ' + path.basename(bak));
    }
    writeJsonPrivate(clientCfgPath, clientCfg);
  }
  step('client config ' + (dry ? '-> ' + clientCfgPath : 'written (600): ' + clientCfgPath));

  const tOpts = resolveClientTransportOpts(args, pair);
  const transportArgs = buildGateTransportArgs(tOpts);
  const p2p = p2pgateCmd(args, tOpts.transport);
  const version = runP2p(p2p, ['--version']);
  if (!version.ok) {
    fail('cannot run ' + p2p.display + ' --version' + (version.stderr ? ': ' + version.stderr : ''));
    return 2;
  }
  info(version.stdout.split('\n')[0] + (tOpts.transport !== 'hyperdht' ? ` (transport=${tOpts.transport})` : ''));

  const baseClientArgs = ['client', '--config', clientCfgPath, '--target', pair.target, '--port', String(localPort), '--mux'].concat(transportArgs);

  if (dry) {
    info('would start: ' + p2p.display + ' ' + baseClientArgs.join(' '));
    return 0;
  }

  const child = spawn(p2p.bin, p2p.prefix.concat(baseClientArgs, ['--pin-stdin']), {
    detached: true,
    stdio: ['pipe', 'pipe', 'pipe'],
    windowsHide: true
  });
  if (child.stdout) { child.stdout.resume(); if (child.stdout.unref) child.stdout.unref(); }
  if (child.stderr) { child.stderr.resume(); if (child.stderr.unref) child.stderr.unref(); }
  if (effectivePassword) { try { child.stdin.write(effectivePassword + '\n'); } catch {} }
  try { child.stdin.end(); if (child.stdin.unref) child.stdin.unref(); } catch {}
  child.unref();

  let listening = false;
  for (let i = 0; i < 30; i++) {
    await new Promise((r) => setTimeout(r, 500));
    if (await portAnswers(localPort)) { listening = true; break; }
  }
  if (!listening) {
    fail('listener did not come up on 127.0.0.1:' + localPort + ' (is the server awake?)');
    return 1;
  }
  step('listener up on 127.0.0.1:' + localPort);

  const health = await httpHealth(localPort);
  if (health.ok) {
    head('File Share ready (loopback)');
    out('  Web UI            : http://127.0.0.1:' + localPort + '/');
    out('  WebDAV (Air-Drive): http://127.0.0.1:' + localPort + '/dav/');
    return 0;
  }

  fail('endpoint does not answer through the tunnel: ' + health.reason);
  return 1;
}

async function ensureMountClientKey(keyPath) {
  if (await bridge.keygen.clientKeyExists(keyPath)) {
    const info = await bridge.keygen.inspectClientKey(keyPath);
    return info.publicKeyHex || info.publicKey || null;
  }
  const gen = await bridge.keygen.generateClientKey(keyPath);
  return gen.publicKeyHex || gen.publicKey || null;
}

async function cmdMount(args) {
  let blob = args._[1];
  if (!blob && args['from-file']) {
    try { blob = fs.readFileSync(path.resolve(args['from-file']), 'utf8').trim(); }
    catch (e) { fail('cannot read pairing file: ' + e.message); return 2; }
  }
  if (!blob) {
    fail('usage: mount <B2.xxx|BEAM1.xxx> [Z:|/mnt/phone] [--from-file <path>] [--passphrase <pw>] [--port 18894] [--dry-run]');
    return 2;
  }
  const dry = !!args['dry-run'];
  let pair;
  try {
    pair = isEncryptedPairInput(blob)
      ? decryptPairBundle(blob, args.passphrase)
      : decodePair(blob);
  } catch (e) {
    fail(e.message);
    return 2;
  }

  const localPort = Number(args.port || pair.localPort || 18894);
  let mountTarget = args._[2] || args.drive || args.mount || null;
  if (process.platform === 'win32') {
    try {
      mountTarget = normalizeMountTarget(mountTarget, 'win32');
    } catch (err) {
      fail(err.message);
      return 2;
    }
  }

  const davUrl = `http://127.0.0.1:${localPort}/dav`;
  const davDisplayUrl = davUrl + '/';
  const tOpts = resolveClientTransportOpts(args, pair);
  const transportArgs = buildGateTransportArgs(tOpts);
  head('p2pbeam mount (Air-Drive)');
  step(`peer "${pair.name || 'unnamed'}" -> ${davDisplayUrl}${tOpts.transport !== 'hyperdht' ? ` [${tOpts.transport}]` : ''}`);
  if (dry) {
    if (tOpts.transport !== 'hyperdht') {
      const p2p = p2pgateCmd(args, tOpts.transport);
      info(`transport: ${tOpts.transport} via ${p2p.display} ${transportArgs.join(' ')}`);
    }
    if (process.platform === 'win32') {
      info(`would mount drive ${mountTarget} via: net use ${mountTarget} ${davUrl} /persistent:no`);
    } else {
      info(`WebDAV URL: ${davDisplayUrl}`);
      if (mountTarget) info(`would try mount to ${mountTarget} via rclone / davfs2 if available`);
    }
    return 0;
  }

  const stateDir = path.resolve(args['state-dir'] || process.env.P2PBEAM_STATE_DIR || path.join(os.homedir(), '.p2pbeam'));
  fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 });
  const keyPath = path.join(stateDir, 'client_key.json');
  await ensureMountClientKey(keyPath);

  const credential = (args.password ? String(args.password) : null) || pair.password || undefined;
  const cfg = bridge.quickstart.createClientPasswordConfig({
    masterSecret: pair.masterSecret,
    clientKeyPath: keyPath,
    localPort
  });
  cfg.target = pair.target || 'files';

  let mountHandle = null;
  installTransientSocketGuards({
    label: 'p2pbeam-mount',
    onTransient: (err) => warn('ignored transient socket reset: ' + ((err && err.message) || err)),
    onFatal: () => {
      unmountWebDav(mountHandle);
      process.exit(1);
    }
  });

  let session;
  try {
    if (tOpts.transport === 'iroh') {
      const mountCfgPath = path.join(stateDir, `mount.${cfg.target}.json`);
      writeJsonPrivate(mountCfgPath, cfg);
      const p2p = p2pgateCmd(args, tOpts.transport);
      const childArgs = p2p.prefix.concat(
        ['client', '--config', mountCfgPath, '--target', cfg.target, '--port', String(localPort), '--mux'],
        transportArgs,
        ['--pin-stdin']
      );
      const child = spawn(p2p.bin, childArgs, {
        stdio: ['pipe', 'ignore', 'pipe'],
        windowsHide: true
      });
      child.stderr.on('data', (c) => {
        for (const line of String(c).split(/\r?\n/).filter(Boolean)) {
          info(line);
        }
      });
      if (credential) {
        try { child.stdin.write(credential + '\n'); } catch {}
      }
      session = {
        close: async () => {
          try { child.kill(); } catch {}
        }
      };
    } else {
      session = await bridge.client.startClient(cfg, {
        target: cfg.target,
        credential,
        mux: true,
        log: (line) => {
          if (/^(AUTH |MUX |TUNNEL |ERROR |REJECT|DENIED|REVOKED|LOCKED)/i.test(String(line || ''))) {
            info(String(line));
          }
        }
      });
    }
  } catch (err) {
    fail('tunnel failed: ' + (err.message || String(err)));
    return 1;
  }

  let ready = false;
  for (let i = 0; i < 40; i++) {
    await new Promise((r) => setTimeout(r, 400));
    if (await portAnswers(localPort)) {
      const h = await httpHealth(localPort);
      if (h.ok) { ready = true; break; }
    }
  }
  if (!ready) {
    try { await session.close(); } catch {}
    fail(`Air-Drive endpoint did not answer on ${davDisplayUrl}`);
    return 1;
  }
  step(`P2P tunnel connected (${davDisplayUrl})`);

  if (process.platform === 'win32' || mountTarget) {
    const mRes = await mountWebDav({
      localPort,
      target: mountTarget,
      openExplorer: false
    });
    if (mRes.ok) {
      mountHandle = mRes;
      step(`Air-Drive mounted (${mRes.method}) at ${mRes.target}`);
    } else {
      warn(mRes.error || 'Mount did not attach OS drive');
      if (mRes.hint) info(mRes.hint);
      info(`You can still open Web UI: http://127.0.0.1:${localPort}/ or WebDAV: ${davDisplayUrl}`);
    }
  } else {
    info(`Desktop File Manager (GNOME/Dolphin): dav://127.0.0.1:${localPort}/dav/`);
    info(`CLI mount (rclone): rclone mount :webdav: ~/phone-drive --webdav-url=${davDisplayUrl} --webdav-vendor=other --vfs-cache-mode=writes`);
  }

  out('  Web UI: http://127.0.0.1:' + localPort + '/');
  out('  Press Ctrl+C to unmount and close Air-Drive...');

  await new Promise((resolve) => {
    let stopping = false;
    const cleanup = async () => {
      if (stopping) return;
      stopping = true;
      unmountWebDav(mountHandle);
      try { await session.close(); } catch {}
      resolve();
    };
    process.on('SIGINT', cleanup);
    process.on('SIGTERM', cleanup);
  });
  return 0;
}

async function cmdDoctor(args) {
  head('p2pbeam doctor');
  const server = readJson(P2PGATE_SERVER, null);
  if (server && server.targets) step('p2pgate targets: ' + Object.keys(server.targets).join(', '));
  else warn('no p2pgate server config at ' + P2PGATE_SERVER);

  const client = readJson(P2PGATE_CLIENT, null);
  const clientFiles = fs.existsSync(P2PGATE_DIR)
    ? fs.readdirSync(P2PGATE_DIR).filter((f) => /^client(\..+)?\.json$/.test(f))
    : [];
  if (client) step('client config: target ' + (client.target || 'default') + ', port ' + client.localPort);
  else if (clientFiles.length === 0) info('no client config - this machine has not been paired');

  for (const file of clientFiles) {
    const cfg = readJson(path.join(P2PGATE_DIR, file), null);
    if (!cfg || !cfg.localPort) continue;
    const up = await portAnswers(Number(cfg.localPort));
    if (up) {
      const h = await httpHealth(Number(cfg.localPort));
      if (h.ok) step(`${file}: 127.0.0.1:${cfg.localPort} (${cfg.target || 'default'}) healthy`);
      else warn(`${file}: port ${cfg.localPort} is open, but tunnel did not answer (${h.reason}) — server may be offline or device not approved`);
    } else {
      warn(`${file}: nothing listening on 127.0.0.1:${cfg.localPort} — start client with \`p2pbeam pair\` or \`p2pbeam client-ui\``);
    }
  }

  const transport = resolveP2pGateTransport(args.transport);
  step('transport: ' + transport);
  const p2p = p2pgateCmd(args, transport);
  const version = runP2p(p2p, ['--version']);
  if (version.ok) step(version.stdout.split('\n')[0]);
  else warn('cannot run ' + p2p.display + ' --version');

  return 0;
}

async function cmdQr(args) {
  let text = args._[1];
  if (!text && args['from-file']) {
    text = fs.readFileSync(path.resolve(args['from-file']), 'utf8').trim();
  }
  if (!text) {
    fail('usage: qr <text|BEAM1.xxx|URL> | --from-file <path> [--open]');
    return 2;
  }
  const term = renderPairQrTerminal(text, 1);
  if (term) out(term);
  else warn('text is too long for QR (>523 bytes)');

  if (args.open) {
    const svg = renderPairQrSvg(text, { margin: 2 });
    if (!svg) { fail('cannot build SVG QR'); return 2; }
    const htmlFile = path.join(os.tmpdir(), 'p2pbeam-qr.html');
    fs.writeFileSync(htmlFile, `<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1"><body style="margin:0;display:grid;place-items:center;min-height:100vh;background:#111;color:#eee;font-family:system-ui"><div style="background:#fff;padding:16px;border-radius:12px;max-width:90vw;width:320px">${svg}</div></body>`, 'utf8');
    openExternalTarget(htmlFile, { isUrl: false });
    step('opened QR in viewer: ' + htmlFile);
  }
  return 0;
}

async function cmdConsole(args) {
  const c = await createServerConsole(serverConsoleOptionsFromArgs(args));
  formatConsoleBanner(c, out);
  if (args.open) {
    openExternalTarget(c.openUrl || c.url, { isUrl: true });
  }
  await new Promise((resolve) => {
    let closing = false;
    const shutdown = async () => {
      if (closing) return;
      closing = true;
      await c.close();
      resolve();
    };
    process.on('SIGINT', shutdown);
    process.on('SIGTERM', shutdown);
  });
  return 0;
}

async function cmdShare(args) {
  const dir = args._[1] || args.dir || args['share-dir'] || process.cwd();
  let accessMode = 'readonly';
  if (args.full) accessMode = 'full';
  else if (args.upload) accessMode = 'upload';
  else if (args.readonly) accessMode = 'readonly';
  else if (args.mode && args.mode !== true) accessMode = String(args.mode);
  else if (args['access-mode'] && args['access-mode'] !== true) accessMode = String(args['access-mode']);

  const verbose = Boolean(args.verbose);
  let resolveDone = null;
  const donePromise = new Promise((resolve) => { resolveDone = resolve; });

  const formatLog = (scope, msg) => {
    const text = String(msg || '');
    if (scope === 'p2p' && !verbose) {
      if (!/^(AUTH |MUX |TUNNEL |OPEN |CLOSE |ERROR |CLIENT |CONTROL |GATE |REJECT|DENIED|REVOKED|LOCKED)/i.test(text) && !/error|fail|revok|lock|connect|disconnect/i.test(text)) {
        return;
      }
    }
    out(`  [${scope}] ${text}`);
  };

  const transport = resolveP2pGateTransport(args.transport);
  const s = await startQuickShare({
    dir,
    accessMode,
    transport,
    p2pgateBin: args.p2pgate && args.p2pgate !== true ? String(args.p2pgate) : undefined,
    hostName: args.name && args.name !== true ? String(args.name) : undefined,
    ttl: args.ttl && args.ttl !== true ? String(args.ttl) : undefined,
    maxFileMb: args['max-file-mb'] !== undefined && args['max-file-mb'] !== true ? Number(args['max-file-mb']) : undefined,
    dailyQuotaMb: args['daily-quota-mb'] !== undefined && args['daily-quota-mb'] !== true ? Number(args['daily-quota-mb']) : undefined,
    port: args.port !== undefined && args.port !== true ? Number(args.port) : undefined,
    clientPort: args['client-port'] !== undefined && args['client-port'] !== true ? Number(args['client-port']) : undefined,
    passphrase: args.passphrase && args.passphrase !== true ? String(args.passphrase) : undefined,
    password: args.password && args.password !== true ? String(args.password) : undefined,
    stateDir: args['state-dir'] && args['state-dir'] !== true ? String(args['state-dir']) : undefined,
    ephemeral: args.ephemeral ? true : (args.persist || args['state-dir'] ? false : true),
    compact: !args.beam1 && transport === 'hyperdht',
    ansi: !args['no-color'] && !process.env.NO_COLOR,
    onLog: formatLog,
    onClose: (reason) => {
      if (resolveDone) resolveDone(reason);
    }
  });

  out('p2pbeam Quick Share (no Web Console)');
  out('  Folder   : ' + s.shareDir);
  out('  Mode     : ' + s.accessMode);
  out('  Name     : ' + s.hostName);
  out('  Transport: ' + (s.transport || transport));
  if (s.irohEndpointId) out('  Iroh ID  : ' + s.irohEndpointId);
  if (s.irohDirectAddr) out('  Iroh Addr: ' + s.irohDirectAddr);
  out('  Session  : ' + (s.ephemeral ? 'ephemeral (new key; auto-cleaned on exit)' : 'persistent (' + s.stateDir + ')'));
  if (s.ttlMs) out('  TTL    : ' + Math.round(s.ttlMs / 1000) + 's');
  out('');
  out('  Pairing Code:');
  out('  ' + s.displayPair);
  if (!args['no-qr']) {
    out('');
    out(s.qrTerminal);
  }
  out('  Waiting for P2P connections... Press Ctrl+C to stop.');

  let stopping = false;
  const shutdown = async () => {
    if (stopping) return;
    stopping = true;
    await s.close('signal');
  };
  process.on('SIGINT', shutdown);
  process.on('SIGTERM', shutdown);

  await donePromise;
  return 0;
}

async function cmdClientUi(args) {
  const transport = args.transport !== undefined && args.transport !== true
    ? resolveP2pGateTransport(args.transport)
    : undefined;
  const c = await createClientConsole({
    port: args.port ? Number(args.port) : undefined,
    stateDir: args['state-dir'] || undefined,
    transport,
    p2pgateBin: args.p2pgate !== undefined && args.p2pgate !== true ? String(args.p2pgate) : undefined
  });
  out('p2pbeam Client Console (loopback only)');
  out('  UI        : ' + c.url);
  out('  PIN       : ' + c.pin + '  (6-digit login if opening http://127.0.0.1:' + c.port + ')');
  out('  PublicKey : ' + c.publicKeyHex);
  if (transport) out('  Transport : ' + transport);
  if (args.open) {
    openExternalTarget(c.openUrl || c.url, { isUrl: true });
  }
  await new Promise((resolve) => process.on('SIGINT', async () => { await c.close(); resolve(); }));
  return 0;
}

async function cmdTray(args) {
  const trayScript = path.join(__dirname, 'tray', 'p2pbeam-tray.ps1');
  if (!fs.existsSync(trayScript)) {
    fail(`Windows Tray script not found: ${trayScript}`);
    return 1;
  }
  const powershell = path.join(
    process.env.SystemRoot || 'C:\\Windows',
    'System32',
    'WindowsPowerShell',
    'v1.0',
    'powershell.exe'
  );
  const psArgs = ['-NoProfile', '-STA', '-ExecutionPolicy', 'RemoteSigned', '-WindowStyle', 'Hidden', '-File', trayScript];
  if (args['dry-run']) {
    step(`would start Windows Tray: ${powershell} ${psArgs.join(' ')}`);
    return 0;
  }
  if (process.platform !== 'win32') {
    warn('Windows Tray is only supported on Windows. Use "p2pbeam console --open" or "p2pbeam share <dir>" instead.');
    return 1;
  }
  const psQuote = (s) => `'${String(s).replace(/'/g, "''")}'`;
  const psArgList = psArgs.map(psQuote).join(',');
  const launchCmd = `Start-Process -FilePath ${psQuote(powershell)} -ArgumentList @(${psArgList}) -WindowStyle Hidden`;
  const res = spawnSync(
    powershell,
    ['-NoProfile', '-NonInteractive', '-WindowStyle', 'Hidden', '-Command', launchCmd],
    { stdio: ['ignore', 'pipe', 'pipe'], windowsHide: true, timeout: 10000 }
  );
  if (res.status !== 0) {
    const detail = String((res.stderr || res.stdout || '')).trim() || (res.error && res.error.message) || 'unknown error';
    fail(`Failed to start Windows Tray: ${detail}`);
    return 1;
  }
  step(`Started p2pbeam Windows Tray (${trayScript})`);
  return 0;
}

const HELP = `p2pbeam v${PKG_VERSION} - Direct P2P File Sharing (zero Cloud, zero Tailscale)

  p2pbeam share     [dir] [--readonly|--upload|--full] [--name <label>] [--ttl 30m]
                    [--transport hyperdht|iroh] [--ephemeral|--persist] [--state-dir <dir>]
                    [--passphrase <pw>] [--beam1] [--no-color] [--no-qr]
      terminal-only: share a folder directly over P2P and print QR (zero Web Console)

  p2pbeam console   [--host 127.0.0.1] [--port 18889] [--state-dir ~/.p2pbeam]
                    [--transport hyperdht|iroh] [--token <secret>] [--name <label>] [--auto-start]
                    [--share-dir <dir>] [--access-mode readonly|upload|full]
                    [--print-pairing] [--allowed-hosts <csv>] [--open]
      server side: Web Console UI for File Share, pairing & device security

  p2pbeam tray      [--dry-run]
      Windows only: launch the p2pbeam system tray app

  p2pbeam client-ui [--port 18888] [--state-dir ~/.p2pbeam] [--open]
      client side: loopback Console UI to pair (B2/BEAM1/.p2pbeam/QR) & browse shared files

  p2pbeam qr        <B2.xxx|BEAM1.xxx|URL> [--open]
      render QR code in terminal (and open with termux-open on Android if --open)

  p2pbeam pair      <B2.xxx|BEAM1.xxx> | --from-file <path> [--passphrase <pw>] [--port 18894]
                    [--transport hyperdht|iroh] [--remote <endpointId>] [--remote-addr <ip:port>] [--dry-run]
      client side: writes the p2pgate client config, starts the tunnel, prints local File Share & WebDAV URL

  p2pbeam mount     <B2.xxx|BEAM1.xxx> [Z:|/mnt/phone] [--from-file <path>] [--passphrase <pw>] [--port 18894]
                    [--transport hyperdht|iroh] [--remote <endpointId>] [--remote-addr <ip:port>] [--dry-run]
      Air-Drive: mounts the remote shared folder as a local WebDAV network drive (Windows Z: / Linux)

  p2pbeam doctor    [--transport hyperdht|iroh]
      what is configured and what is answering on this machine

  p2pbeam --version
      print installed p2pbeam version
`;

async function main() {
  const args = parseArgs(process.argv.slice(2));
  const cmd = args._[0];
  if (args.version || cmd === '-v' || cmd === 'version') { out(PKG_VERSION); return 0; }
  if (!cmd || args.help) { process.stdout.write(HELP); return 0; }
  if (cmd === 'share') return cmdShare(args);
  if (cmd === 'console') return cmdConsole(args);
  if (cmd === 'tray') return cmdTray(args);
  if (cmd === 'client-ui') return cmdClientUi(args);
  if (cmd === 'qr') return cmdQr(args);
  if (cmd === 'pair') return cmdPair(args);
  if (cmd === 'mount') return cmdMount(args);
  if (cmd === 'doctor') return cmdDoctor(args);
  fail(`unknown command: ${cmd}`);
  process.stdout.write(HELP);
  return 2;
}

module.exports = { encodePair, encodeCompactPair, decodePair, buildClientConfig, TARGET_RE, SECRET_RE };

if (require.main === module) {
  main().then((code) => process.exit(code)).catch((e) => { fail(e.message); process.exit(1); });
}
