#!/usr/bin/env node
'use strict';

/**
 * p2pbeam - P2P MCP tunnel CLI & Pairing Consoles.
 *
 *   node cli.js console   [--port 18889] [--state-dir ~/.p2pbeam]
 *   node cli.js client-ui [--port 18888] [--state-dir ~/.p2pbeam]
 *   node cli.js setup     [--root <dir>] [--port 8787] [--password <pw>] [--dry-run]
 *   node cli.js pair      BEAM1.xxxxx | --from-file <path> [--passphrase <pw>] [--port 18790] [--dry-run]
 *   node cli.js doctor
 */

const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const { spawn, spawnSync } = require('node:child_process');

const {
  TARGET_RE,
  SECRET_RE,
  encodePair,
  decodePair,
  decryptPairBundle,
  isEncryptedPairInput,
  renderPairQrSvg,
  renderPairQrTerminal
} = require('./lib/pairing');
const { resolveP2pGateCommand } = require('./lib/p2pgate-bridge');
const {
  createServerConsole,
  serverConsoleOptionsFromArgs,
  formatConsoleBanner
} = require('./console-server');
const { createClientConsole } = require('./console-client');
const { startQuickShare } = require('./lib/share');

const MCP_CONFIG = path.join(os.homedir(), '.p2pbeam', 'config.json');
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
  'open', 'dry-run', 'auto-start', 'files-only', 'print-pairing', 'no-password', 'help'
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

function upsertTarget(serverCfg, name, port) {
  const next = Object.assign({}, serverCfg);
  const targets = Object.assign({}, next.targets || {});
  targets[name] = Object.assign({}, targets[name] || {}, { port });
  next.targets = targets;
  return next;
}

function buildClientConfig(pair, localPort) {
  return {
    mode: 'client',
    masterSecret: pair.masterSecret,
    localPort: Number(localPort),
    target: pair.target
  };
}

function p2pgateCmd(args) {
  return resolveP2pGateCommand(args.p2pgate);
}

function runP2p(p2p, argv, opts) {
  const r = spawnSync(p2p.bin, p2p.prefix.concat(argv), Object.assign({ encoding: 'utf8' }, opts || {}));
  return { ok: r.status === 0, status: r.status, stdout: (r.stdout || '').trim(), stderr: (r.stderr || '').trim() };
}

function httpHealth(port) {
  const http = require('node:http');
  const probe = (p) => new Promise((resolve) => {
    const req = http.get({ host: '127.0.0.1', port, path: p, timeout: 4000 }, (res) => {
      let body = '';
      res.on('data', (c) => { body += c.toString(); });
      res.on('end', () => resolve({ ok: res.statusCode === 200 || res.statusCode === 401, reason: 'status ' + res.statusCode, body }));
    });
    req.on('timeout', () => { req.destroy(); resolve({ ok: false, reason: 'timed out' }); });
    req.on('error', (e) => resolve({ ok: false, reason: e.code || e.message }));
  });
  return probe('/healthz').then((r) => (r.ok ? r : probe('/health')));
}

function portAnswers(port) {
  const net = require('node:net');
  return new Promise((resolve) => {
    const sock = net.connect({ host: '127.0.0.1', port }, () => { sock.destroy(); resolve(true); });
    sock.on('error', () => resolve(false));
    sock.setTimeout(700, () => { sock.destroy(); resolve(false); });
  });
}

async function cmdSetup(args) {
  const root = path.resolve(args.root || path.join(os.homedir(), 'work'));
  const port = Number(args.port || 8787);
  const target = String(args.target || 'mcp');
  const dry = !!args['dry-run'];

  head('p2pbeam setup');
  info('root   : ' + root);
  info('mcp    : 127.0.0.1:' + port);
  info('target : ' + target + ' (p2pgate)');

  if (!dry) fs.mkdirSync(root, { recursive: true });
  step('workspace ' + (dry ? 'would be created' : 'ready'));

  const mcpCfg = {
    root,
    host: '127.0.0.1',
    port,
    token: null,
    auditPath: path.join(os.homedir(), '.p2pbeam', 'audit.jsonl'),
    jobs: {
      'git-status': { cmd: 'git', args: ['status', '--short'], timeoutMs: 30000 },
      'node-version': { cmd: 'node', args: ['-v'], timeoutMs: 15000 }
    }
  };
  if (!dry) writeJsonPrivate(MCP_CONFIG, mcpCfg);
  step('mcp config ' + (dry ? '-> ' + MCP_CONFIG : 'written (600)'));

  const serverCfg = readJson(P2PGATE_SERVER, null);
  if (!serverCfg) {
    fail('no p2pgate server config at ' + P2PGATE_SERVER);
    info('run `p2pgate server` once (it generates config + masterSecret) then re-run setup');
    return 2;
  }
  const withTarget = upsertTarget(serverCfg, target, port);
  const changed = JSON.stringify(withTarget.targets) !== JSON.stringify(serverCfg.targets);
  if (changed) {
    if (!dry) writeJsonPrivate(P2PGATE_SERVER, withTarget);
    step('p2pgate target "' + target + '" -> 127.0.0.1:' + port + (dry ? ' (dry run)' : ' added'));
  } else {
    step('p2pgate target "' + target + '" already points at :' + port);
  }

  if (!SECRET_RE.test(String(serverCfg.masterSecret || ''))) {
    fail('p2pgate config has no usable masterSecret');
    return 2;
  }

  let pairPassword = args.password ? String(args.password) : null;
  if (!pairPassword && !args['no-password']) {
    const bridge = require('./lib/p2pgate-bridge');
    pairPassword = bridge.quickstart.generateConnectionPassword();
    if (!dry) {
      const verifier = await bridge.cryptoUtils.deriveScramVerifier(pairPassword);
      const updatedCfg = Object.assign({}, withTarget, {
        authMode: 'password',
        verificationMode: withTarget.verificationMode || 'hybrid',
        authPin: { enabled: true, unattended: bridge.cryptoUtils.serializeScramVerifier(verifier) }
      });
      writeJsonPrivate(P2PGATE_SERVER, updatedCfg);
      step('one-step SCRAM password configured in ' + P2PGATE_SERVER);
    } else {
      step('would configure one-step SCRAM password in ' + P2PGATE_SERVER);
    }
  } else if (args['no-password']) {
    warn('--no-password set: new devices must be enrolled in trusted_devices');
  }

  const pair = encodePair({
    masterSecret: serverCfg.masterSecret,
    password: pairPassword || undefined,
    target,
    localPort: Number(args['pair-port'] || 18790),
    name: os.hostname()
  });

  head('next: keep both processes alive');
  info('mcp    : node ' + path.join(__dirname, 'server.js') + ' --config ' + MCP_CONFIG);
  info('p2pgate: p2pgate server --config ' + P2PGATE_SERVER);

  const pairOut = args['pair-out'] ? path.resolve(args['pair-out']) : null;
  if (pairOut) {
    fs.mkdirSync(path.dirname(pairOut), { recursive: true, mode: 0o700 });
    fs.writeFileSync(pairOut, pair + '\n', { mode: 0o600 });
    step('pairing string written to ' + pairOut + ' (600)');
    info('copy it to the other machine, pair there, then delete it');
  } else {
    head('pairing string (shown once, treat it like a password)');
    out(pair);
    head('on the other machine');
    out('  node ' + path.join(__dirname, 'cli.js') + ' pair ' + pair.slice(0, 12) + '…');
  }
  return 0;
}

async function cmdPair(args) {
  let blob = args._[1];
  if (!blob && args['from-file']) {
    try { blob = fs.readFileSync(path.resolve(args['from-file']), 'utf8').trim(); }
    catch (e) { fail('cannot read pairing file: ' + e.message); return 2; }
  }
  const dry = !!args['dry-run'];
  if (!blob) { fail('usage: pair BEAM1.xxxxx | --from-file <path> [--passphrase <pw>] [--port 18790]'); return 2; }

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

  const localPort = Number(args.port || pair.localPort);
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

  const p2p = p2pgateCmd(args);
  const version = runP2p(p2p, ['--version']);
  if (!version.ok) {
    fail('cannot run ' + p2p.display + ' --version' + (version.stderr ? ': ' + version.stderr : ''));
    return 2;
  }
  info(version.stdout.split('\n')[0]);

  if (dry) {
    info('would start: ' + p2p.display + ' client --config ' + clientCfgPath + ' --target ' + pair.target + ' --port ' + localPort + ' --mux');
    return 0;
  }

  const child = spawn(p2p.bin, p2p.prefix.concat(['client', '--config', clientCfgPath, '--target', pair.target, '--port', String(localPort), '--mux', '--pin-stdin']), {
    detached: true,
    stdio: ['pipe', 'ignore', 'ignore']
  });
  if (effectivePassword) { try { child.stdin.write(effectivePassword + '\n'); } catch {} }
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
    head('MCP endpoint for your agent');
    out('  http://127.0.0.1:' + localPort + '/mcp');
    return 0;
  }

  fail('endpoint does not answer through the tunnel: ' + health.reason);
  return 1;
}

async function cmdDoctor(args) {
  head('p2pbeam doctor');
  const mcp = readJson(MCP_CONFIG, null);
  if (mcp) step('mcp config: ' + MCP_CONFIG + ' (root ' + mcp.root + ')');
  else warn('no mcp config at ' + MCP_CONFIG + ' - run setup');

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

  const p2p = p2pgateCmd(args);
  const version = runP2p(p2p, ['--version']);
  if (version.ok) step(version.stdout.split('\n')[0]);
  else warn('cannot run ' + p2p.display + ' --version');

  if (mcp) {
    const up = await portAnswers(Number(mcp.port));
    if (up) step('mcp server answering on 127.0.0.1:' + mcp.port);
    else warn('mcp server not answering on 127.0.0.1:' + mcp.port + ' — run `node server.js` or start Lite MCP from Console');
  }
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
    if (process.platform === 'android') {
      spawnSync('termux-open', [htmlFile], { stdio: 'ignore' });
    } else if (process.platform === 'win32') {
      spawnSync('cmd', ['/c', 'start', '', htmlFile], { stdio: 'ignore', windowsHide: true });
    }
    step('opened QR in viewer: ' + htmlFile);
  }
  return 0;
}

async function cmdConsole(args) {
  const c = await createServerConsole(serverConsoleOptionsFromArgs(args));
  formatConsoleBanner(c, out);
  if (args.open) {
    if (process.platform === 'win32') {
      spawnSync('cmd', ['/c', 'start', '', c.openUrl || c.url], { stdio: 'ignore', windowsHide: true });
    } else if (process.platform === 'linux') {
      spawnSync('xdg-open', [c.openUrl || c.url], { stdio: 'ignore' });
    } else if (process.platform === 'android') {
      spawnSync('termux-open-url', [c.openUrl || c.url], { stdio: 'ignore' });
    }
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

  const s = await startQuickShare({
    dir,
    accessMode,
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
    compact: !args.beam1,
    ansi: !args['no-color'] && !process.env.NO_COLOR,
    onLog: formatLog,
    onClose: (reason) => {
      if (resolveDone) resolveDone(reason);
    }
  });

  out('p2pbeam Quick Share (no Web Console)');
  out('  Folder : ' + s.shareDir);
  out('  Mode   : ' + s.accessMode);
  out('  Name   : ' + s.hostName);
  out('  Session: ' + (s.ephemeral ? 'ephemeral (new key; auto-cleaned on exit)' : 'persistent (' + s.stateDir + ')'));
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
  const c = await createClientConsole({
    port: args.port ? Number(args.port) : undefined,
    stateDir: args['state-dir'] || undefined
  });
  out('p2pbeam Client Console (loopback only)');
  out('  UI        : ' + c.url);
  out('  PIN       : ' + c.pin + '  (6-digit login if opening http://127.0.0.1:' + c.port + ')');
  out('  PublicKey : ' + c.publicKeyHex);
  if (args.open) {
    if (process.platform === 'android') {
      spawnSync('termux-open-url', [c.openUrl || c.url], { stdio: 'ignore' });
    } else if (process.platform === 'linux') {
      spawnSync('xdg-open', [c.openUrl || c.url], { stdio: 'ignore' });
    } else if (process.platform === 'win32') {
      spawnSync('cmd', ['/c', 'start', '', c.openUrl || c.url], { stdio: 'ignore', windowsHide: true });
    }
  }
  await new Promise((resolve) => process.on('SIGINT', async () => { await c.close(); resolve(); }));
  return 0;
}

const HELP = `p2pbeam - P2P MCP tunnel & pairing consoles

  node cli.js share     [dir] [--readonly|--upload|--full] [--name <label>] [--ttl 30m]
                        [--ephemeral|--persist] [--state-dir <dir>] [--passphrase <pw>]
                        [--beam1] [--no-color] [--no-qr]
      terminal-only: share a folder directly over P2P and print QR (zero Web Console)

  node cli.js console   [--host 127.0.0.1] [--port 18889] [--state-dir ~/.p2pbeam]
                        [--token <secret>] [--name <label>] [--auto-start]
                        [--share-dir <dir>] [--access-mode readonly|upload|full]
                        [--files-only] [--print-pairing] [--allowed-hosts <csv>] [--open]
      server side: loopback or LAN/headless Console UI for p2pgate + file share + devices

  node cli.js client-ui [--port 18888] [--state-dir ~/.p2pbeam] [--open]
      client side: loopback Console UI to pair (BEAM1/.p2pbeam/QR) & open 127.0.0.1:<port>/mcp

  node cli.js qr        <BEAM1.xxx|URL> [--open]
      render QR code in terminal (and open with termux-open on Android if --open)

  node cli.js setup [--root <dir>] [--port 8787] [--password <pw>] [--dry-run]
      server side: workspace + mcp config + p2pgate target, then prints a pairing string

  node cli.js pair BEAM1.xxxxx | --from-file <path> [--passphrase <pw>] [--port 18790] [--dry-run]
      client side: writes the p2pgate client config, starts the mux listener, prints the MCP URL

  node cli.js doctor
      what is configured and what is answering on this machine
`;

async function main() {
  const args = parseArgs(process.argv.slice(2));
  const cmd = args._[0];
  if (!cmd || args.help) { process.stdout.write(HELP); return 0; }
  if (cmd === 'share') return cmdShare(args);
  if (cmd === 'console') return cmdConsole(args);
  if (cmd === 'client-ui') return cmdClientUi(args);
  if (cmd === 'qr') return cmdQr(args);
  if (cmd === 'setup') return cmdSetup(args);
  if (cmd === 'pair') return cmdPair(args);
  if (cmd === 'doctor') return cmdDoctor(args);
  fail(`unknown command: ${cmd}`);
  process.stdout.write(HELP);
  return 2;
}

module.exports = { encodePair, decodePair, upsertTarget, buildClientConfig, TARGET_RE, SECRET_RE };

if (require.main === module) {
  main().then((code) => process.exit(code)).catch((e) => { fail(e.message); process.exit(1); });
}
