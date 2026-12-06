#!/usr/bin/env node
'use strict';

/**
 * test-cli.js - the pairing/config logic, without touching the real ~/.p2pgate.
 *
 * Every check runs in a throwaway HOME so a test can never read or overwrite the
 * operator's own masterSecret.
 */

const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const cli = require('./cli.js');

const results = [];
function check(name, ok, detail) {
  results.push({ name, ok });
  console.log(`  [${ok ? 'PASS' : 'FAIL'}] ${name}${detail ? ' - ' + detail : ''}`);
}

const SECRET = 'a'.repeat(60) + '1234';

function tempHome() {
  const dir = path.join(os.tmpdir(), 'p2pbeam_cli_' + Math.random().toString(36).slice(2, 9));
  fs.mkdirSync(dir, { recursive: true });
  return dir;
}

function runCli(args, home) {
  return spawnSync(process.execPath, [path.join(__dirname, 'cli.js')].concat(args), {
    encoding: 'utf8',
    env: Object.assign({}, process.env, { HOME: home, USERPROFILE: home })
  });
}

// --- pairing string -------------------------------------------------------
const pair = cli.encodePair({ masterSecret: SECRET, target: 'mcp', localPort: 18790, name: 'phone' });
check('a pairing string is URL-safe', /^BEAM1\.[A-Za-z0-9_-]+$/.test(pair), pair.slice(0, 18) + '…');

const decoded = cli.decodePair(pair);
check('it round-trips masterSecret, target and port',
  decoded.masterSecret === SECRET && decoded.target === 'mcp' && decoded.localPort === 18790,
  `target=${decoded.target} port=${decoded.localPort}`);

check('a password is optional and absent by default', decoded.password === null);

const withPw = cli.decodePair(cli.encodePair({ masterSecret: SECRET, password: 'pw', target: 'mcp' }));
check('a password, when given, travels with it', withPw.password === 'pw');

for (const [label, bad, expect] of [
  ['wrong prefix', 'BEAM2.abc', 'not a pairing string'],
  ['short secret', 'BEAM1.' + Buffer.from(JSON.stringify({ v: 1, s: 'abc', t: 'mcp', lp: 18790 })).toString('base64url'), 'invalid masterSecret'],
  ['bad target name', 'BEAM1.' + Buffer.from(JSON.stringify({ v: 1, s: SECRET, t: 'a b', lp: 18790 })).toString('base64url'), 'invalid target name'],
  ['bad port', 'BEAM1.' + Buffer.from(JSON.stringify({ v: 1, s: SECRET, t: 'mcp', lp: 80 })).toString('base64url'), 'invalid local port'],
  ['wrong version', 'BEAM1.' + Buffer.from(JSON.stringify({ v: 9, s: SECRET, t: 'mcp', lp: 18790 })).toString('base64url'), 'unsupported pairing version']
]) {
  let message = '';
  try { cli.decodePair(bad); } catch (e) { message = e.message; }
  check('it refuses ' + label, message.includes(expect), message || '(accepted it)');
}

check('it refuses to encode an invalid secret', (() => {
  try { cli.encodePair({ masterSecret: 'xyz', target: 'mcp' }); return false; } catch { return true; }
})());

// --- config helpers -------------------------------------------------------
const existing = {
  masterSecret: SECRET,
  targets: { default: { host: '127.0.0.1', port: 8022, allow: null } },
  defaultTarget: 'default'
};
const merged = cli.upsertTarget(existing, 'mcp', 8787);
check('a new target is added without dropping the existing one',
  Object.keys(merged.targets).sort().join(',') === 'default,mcp' &&
  merged.targets.default.port === 8022 && merged.targets.mcp.port === 8787,
  Object.keys(merged.targets).join(','));
check('adding the same target twice is a no-op',
  JSON.stringify(cli.upsertTarget(merged, 'mcp', 8787)) === JSON.stringify(merged));
check('the original config object is not mutated', existing.targets.mcp === undefined);

const clientCfg = cli.buildClientConfig(decoded, 18790);
check('the client config carries mode, secret, port and target',
  clientCfg.mode === 'client' && clientCfg.masterSecret === SECRET &&
  clientCfg.localPort === 18790 && clientCfg.target === 'mcp',
  JSON.stringify(Object.keys(clientCfg)));

// --- the CLI itself, in a throwaway HOME --------------------------------
const emptyHome = tempHome();
try {
  const r = runCli(['setup', '--dry-run'], emptyHome);
  check('setup stops when this machine has no p2pgate server config',
    r.status === 2 && (r.stdout + r.stderr).includes('no p2pgate server config'),
    'exit=' + r.status);

  // A synthetic server config: never the operator's own.
  const gateDir = path.join(emptyHome, '.p2pgate');
  fs.mkdirSync(gateDir, { recursive: true });
  fs.writeFileSync(path.join(gateDir, 'config.json'), JSON.stringify({
    masterSecret: SECRET,
    targets: { default: { host: '127.0.0.1', port: 8022, allow: null } },
    defaultTarget: 'default'
  }));

  const before = fs.readFileSync(path.join(gateDir, 'config.json'), 'utf8');
  const setup = runCli(['setup', '--dry-run', '--root', path.join(emptyHome, 'work')], emptyHome);
  const printed = (setup.stdout.match(/BEAM1\.[A-Za-z0-9_-]+/) || [''])[0];
  check('setup prints a pairing string on a dry run', setup.status === 0 && printed.length > 20,
    'exit=' + setup.status);
  check('a dry run leaves the p2pgate config untouched',
    before === fs.readFileSync(path.join(gateDir, 'config.json'), 'utf8'));

  const fromSetup = cli.decodePair(printed);
  check('the printed string points at the mcp target', fromSetup.target === 'mcp', fromSetup.target);

  const pairFile = path.join(emptyHome, 'pair.txt');
  const setupOut = runCli(['setup', '--dry-run', '--root', path.join(emptyHome, 'work'), '--pair-out', pairFile], emptyHome);
  const fileText = fs.existsSync(pairFile) ? fs.readFileSync(pairFile, 'utf8').trim() : '';
  check('--pair-out writes the string to a file and keeps it out of stdout',
    setupOut.status === 0 && fileText.startsWith('BEAM1.') && !setupOut.stdout.includes('BEAM1.'),
    'status=' + setupOut.status + ' file=' + (fileText ? 'yes' : 'no'));

  const pairRun = runCli(['pair', '--from-file', pairFile, '--dry-run', '--p2pgate', process.execPath], emptyHome);
  check('pair accepts the string and reaches its dry-run plan',
    pairRun.status === 0 && (pairRun.stdout || '').includes('would start'),
    'exit=' + pairRun.status + ' ' + (pairRun.stdout + pairRun.stderr).split('\n').filter((l) => l.includes('fail')).join(''));

  const doctor = runCli(['doctor'], emptyHome);
  check('doctor reports what exists on this machine', doctor.status === 0 && (doctor.stdout || '').includes('p2pgate targets'),
    'exit=' + doctor.status);
} finally {
  try { fs.rmSync(emptyHome, { recursive: true, force: true }); } catch { }
}

const failed = results.filter((r) => !r.ok);
console.log('');
console.log(`${results.length - failed.length}/${results.length} checks passed`);
if (failed.length) {
  console.log('failed: ' + failed.map((f) => f.name).join(' | '));
  process.exitCode = 1;
}
