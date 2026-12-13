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
const pair = cli.encodePair({ masterSecret: SECRET, target: 'files', localPort: 18894, name: 'phone' });
check('a pairing string is URL-safe', /^BEAM1\.[A-Za-z0-9_-]+$/.test(pair), pair.slice(0, 18) + '…');

const decoded = cli.decodePair(pair);
check('it round-trips masterSecret, target and port',
  decoded.masterSecret === SECRET && decoded.target === 'files' && decoded.localPort === 18894,
  `target=${decoded.target} port=${decoded.localPort}`);

check('a password is optional and absent by default', decoded.password === null);

const withPw = cli.decodePair(cli.encodePair({ masterSecret: SECRET, password: 'pw', target: 'files', localPort: 18894 }));
check('a password, when given, travels with it', withPw.password === 'pw');

const b2 = cli.encodeCompactPair({ masterSecret: SECRET, password: 'pw', target: 'files', localPort: 18894, name: 'nas' });
const b2Dec = cli.decodePair(b2);
check('encodeCompactPair (B2.) round-trips files:18894 and password',
  b2.startsWith('B2.') && b2Dec.masterSecret === SECRET && b2Dec.target === 'files' && b2Dec.localPort === 18894 && b2Dec.password === 'pw');

for (const [label, bad, expect] of [
  ['wrong prefix', 'BEAM2.abc', 'not a pairing string'],
  ['short secret', 'BEAM1.' + Buffer.from(JSON.stringify({ v: 1, s: 'abc', t: 'files', lp: 18894 })).toString('base64url'), 'invalid masterSecret'],
  ['bad target name', 'BEAM1.' + Buffer.from(JSON.stringify({ v: 1, s: SECRET, t: 'a b', lp: 18894 })).toString('base64url'), 'invalid target name'],
  ['bad port', 'BEAM1.' + Buffer.from(JSON.stringify({ v: 1, s: SECRET, t: 'files', lp: 80 })).toString('base64url'), 'invalid local port'],
  ['wrong version', 'BEAM1.' + Buffer.from(JSON.stringify({ v: 9, s: SECRET, t: 'files', lp: 18894 })).toString('base64url'), 'unsupported pairing version']
]) {
  let message = '';
  try { cli.decodePair(bad); } catch (e) { message = e.message; }
  check('it refuses ' + label, message.includes(expect), message || '(accepted it)');
}

check('it refuses to encode an invalid secret', (() => {
  try { cli.encodePair({ masterSecret: 'xyz', target: 'files' }); return false; } catch { return true; }
})());

// --- config helpers -------------------------------------------------------
const clientCfg = cli.buildClientConfig(decoded, 18894);
check('the client config carries mode, secret, port and target',
  clientCfg.mode === 'client' && clientCfg.masterSecret === SECRET &&
  clientCfg.localPort === 18894 && clientCfg.target === 'files',
  JSON.stringify(Object.keys(clientCfg)));

// --- the CLI itself, in a throwaway HOME --------------------------------
const emptyHome = tempHome();
try {
  // A synthetic server config: never the operator's own.
  const gateDir = path.join(emptyHome, '.p2pgate');
  fs.mkdirSync(gateDir, { recursive: true });
  fs.writeFileSync(path.join(gateDir, 'config.json'), JSON.stringify({
    masterSecret: SECRET,
    targets: { files: { host: '127.0.0.1', port: 18894, allow: null } },
    defaultTarget: 'files'
  }));

  const pairFile = path.join(emptyHome, 'pair.txt');
  fs.writeFileSync(pairFile, cli.encodePair({ masterSecret: SECRET, target: 'files', localPort: 18894, name: 'nas' }), 'utf8');

  const pairRun = runCli(['pair', '--from-file', pairFile, '--dry-run', '--p2pgate', process.execPath], emptyHome);
  check('pair --from-file accepts BEAM1 and reaches dry-run plan',
    pairRun.status === 0 && (pairRun.stdout || '').includes('would start') && (pairRun.stdout || '').includes('18894'),
    'exit=' + pairRun.status + ' ' + (pairRun.stdout + pairRun.stderr).split('\n').filter((l) => l.includes('fail')).join(''));

  const pairB2Run = runCli(['pair', b2, '--dry-run', '--p2pgate', process.execPath], emptyHome);
  check('pair accepts compact B2 string and reaches dry-run plan',
    pairB2Run.status === 0 && (pairB2Run.stdout || '').includes('would start'),
    'exit=' + pairB2Run.status);

  const mountDry = runCli(['mount', b2, 'Z:', '--dry-run', '--p2pgate', process.execPath], emptyHome);
  check('mount --dry-run decodes B2 and reports WebDAV Air-Drive URL',
    mountDry.status === 0 && (mountDry.stdout || '').includes('http://127.0.0.1:18894/dav/'),
    'exit=' + mountDry.status);

  const doctor = runCli(['doctor'], emptyHome);
  check('doctor reports what exists on this machine',
    doctor.status === 0 && (doctor.stdout || '').includes('p2pbeam doctor') && (doctor.stdout || '').includes('p2pgate targets: files'),
    'exit=' + doctor.status);

  const pkgVersion = require('./package.json').version;
  const verRun = runCli(['--version'], emptyHome);
  const shortVerRun = runCli(['-v'], emptyHome);
  check('--version and -v print package.json version',
    verRun.status === 0 && (verRun.stdout || '').trim() === pkgVersion &&
    shortVerRun.status === 0 && (shortVerRun.stdout || '').trim() === pkgVersion,
    'ver=' + (verRun.stdout || '').trim() + ' short=' + (shortVerRun.stdout || '').trim());

  const trayDry = runCli(['tray', '--dry-run'], emptyHome);
  const trayOut = trayDry.stdout || '';
  check('tray --dry-run resolves bundled p2pbeam-tray.ps1 with RemoteSigned',
    trayDry.status === 0 &&
    trayOut.includes('would start') &&
    trayOut.includes('p2pbeam-tray.ps1') &&
    trayOut.includes('-ExecutionPolicy RemoteSigned') &&
    !trayOut.includes('launch-tray.vbs') &&
    !trayOut.includes('Bypass'),
    'exit=' + trayDry.status);

  // --- iroh transport integration checks ----------------------------------
  const irohEndpointId = 'b'.repeat(64);
  const irohDirectAddr = '127.0.0.1:54321';
  const pairIroh = cli.encodePair({
    masterSecret: SECRET,
    password: 'pw',
    target: 'files',
    localPort: 18894,
    name: 'iroh-host',
    transport: 'iroh',
    irohEndpointId,
    irohDirectAddr
  });
  const decIroh = cli.decodePair(pairIroh);
  check('encodePair/decodePair preserves iroh transport, endpointId and directAddr',
    decIroh.transport === 'iroh' &&
    decIroh.irohEndpointId === irohEndpointId &&
    decIroh.irohDirectAddr === irohDirectAddr,
    `tr=${decIroh.transport} addr=${decIroh.irohDirectAddr}`);

  const pairIrohDry = runCli(['pair', pairIroh, '--dry-run', '--p2pgate', process.execPath], emptyHome);
  const pairIrohOut = pairIrohDry.stdout || '';
  check('pair --dry-run propagates --transport iroh, --remote, and --remote-addr',
    pairIrohDry.status === 0 &&
    pairIrohOut.includes('--transport iroh') &&
    pairIrohOut.includes('--remote ' + irohEndpointId) &&
    pairIrohOut.includes('--remote-addr ' + irohDirectAddr),
    'exit=' + pairIrohDry.status);

  const mountIrohDry = runCli(['mount', b2, 'Z:', '--transport', 'iroh', '--remote', irohEndpointId, '--remote-addr', irohDirectAddr, '--dry-run', '--p2pgate', process.execPath], emptyHome);
  const mountIrohOut = mountIrohDry.stdout || '';
  check('mount --transport iroh --dry-run includes iroh transport arguments',
    mountIrohDry.status === 0 &&
    mountIrohOut.includes('[iroh]') &&
    mountIrohOut.includes('--transport iroh') &&
    mountIrohOut.includes('--remote ' + irohEndpointId) &&
    mountIrohOut.includes('--remote-addr ' + irohDirectAddr),
    'exit=' + mountIrohDry.status);

  const doctorIroh = runCli(['doctor', '--transport', 'iroh', '--p2pgate', process.execPath], emptyHome);
  check('doctor --transport iroh reports transport=iroh',
    doctorIroh.status === 0 && (doctorIroh.stdout || '').includes('transport: iroh'),
    'exit=' + doctorIroh.status);

  const { serverConsoleOptionsFromArgs } = require('./console-server.js');
  const srvOptsIroh = serverConsoleOptionsFromArgs({ transport: 'iroh', port: '18889' });
  check('serverConsoleOptionsFromArgs parses --transport iroh',
    srvOptsIroh.transport === 'iroh' && srvOptsIroh.port === 18889);

  const b2IrohMin = cli.encodeCompactPair({
    masterSecret: SECRET,
    password: 'pw',
    target: 'files',
    localPort: 18894,
    name: 'ds224-dhamma-readonly',
    transport: 'iroh'
  });
  const decB2IrohMin = cli.decodePair(b2IrohMin);
  check('compact B2 for iroh without endpointId/addr stays <= 100 chars and round-trips transport=iroh',
    b2IrohMin.startsWith('B2.') &&
    b2IrohMin.length <= 100 &&
    decB2IrohMin.transport === 'iroh' &&
    decB2IrohMin.irohEndpointId === null &&
    decB2IrohMin.irohDirectAddr === null,
    `len=${b2IrohMin.length}`);

  const b2Iroh = cli.encodeCompactPair({
    masterSecret: SECRET,
    password: 'pw',
    target: 'files',
    localPort: 18894,
    name: 'ds224-dhamma-readonly',
    transport: 'iroh',
    irohEndpointId,
    irohDirectAddr
  });
  const decB2Iroh = cli.decodePair(b2Iroh);
  check('compact B2 round-trips iroh transport, endpointId, and directAddr shorter than BEAM1',
    b2Iroh.startsWith('B2.') &&
    b2Iroh.length < pairIroh.length &&
    decB2Iroh.transport === 'iroh' &&
    decB2Iroh.irohEndpointId === irohEndpointId &&
    decB2Iroh.irohDirectAddr === irohDirectAddr,
    `b2=${b2Iroh.length} beam1=${pairIroh.length}`);

  // --- B1: optionalDependencies + npm p2pgate-rs binary resolution ----------
  const pkgJson = require('./package.json');
  check('package.json declares p2pgate-rs in optionalDependencies',
    Boolean(pkgJson.optionalDependencies && typeof pkgJson.optionalDependencies['p2pgate-rs'] === 'string'));

  const mockNodeModules = path.join(emptyHome, 'mock_node_modules');
  const mockPkgBinDir = path.join(mockNodeModules, 'p2pgate-rs', 'bin');
  const mockBinPath = path.join(mockPkgBinDir, process.platform === 'win32' ? 'fake-p2pgate-rs.exe' : 'fake-p2pgate-rs');
  fs.mkdirSync(mockPkgBinDir, { recursive: true });
  fs.writeFileSync(mockBinPath, 'fake-bin', 'utf8');
  fs.writeFileSync(path.join(mockPkgBinDir, 'p2pgate-rs.js'),
    `module.exports = { resolveBinaryPath: () => ${JSON.stringify(mockBinPath)} };\n`, 'utf8');
  const bridgePath = path.join(__dirname, 'lib', 'p2pgate-bridge.js');
  const npmResolveRun = spawnSync(
    process.execPath,
    ['-e', `console.log(require(${JSON.stringify(bridgePath)}).findP2pGateRsBin() || '')`],
    {
      encoding: 'utf8',
      env: Object.assign({}, process.env, { NODE_PATH: mockNodeModules, PATH: '' })
    }
  );
  let installedBin = null;
  try {
    const realMod = require('p2pgate-rs/bin/p2pgate-rs.js');
    const p = realMod && typeof realMod.resolveBinaryPath === 'function' ? realMod.resolveBinaryPath() : null;
    if (p && fs.existsSync(p)) installedBin = p;
  } catch { }
  const expectedBin = installedBin || mockBinPath;
  check('findP2pGateRsBin resolves npm p2pgate-rs package binary before PATH',
    npmResolveRun.status === 0 && (npmResolveRun.stdout || '').trim() === expectedBin,
    (npmResolveRun.stdout || '').trim() || (npmResolveRun.stderr || '').trim());

  // --- B5: Android shared runtime sync guard ------------------------------
  const { verifyAndroidAssetsSync, SYNC_FILES } = require('./scripts/sync-android.js');
  const syncCheck = verifyAndroidAssetsSync(__dirname);
  const androidHttpUiPath = path.join(__dirname, 'android', 'app', 'src', 'main', 'assets', 'nodejs-project', 'lib', 'http-ui.js');
  const rootHttpUiPath = path.join(__dirname, 'lib', 'http-ui.js');
  const androidHttpUiPreserved = fs.existsSync(androidHttpUiPath) &&
    Buffer.compare(fs.readFileSync(androidHttpUiPath), fs.readFileSync(rootHttpUiPath)) !== 0;
  check(`Android shared runtime assets match root byte-for-byte (${SYNC_FILES.length} files) and preserve Android lib/http-ui.js`,
    syncCheck.ok && androidHttpUiPreserved,
    syncCheck.ok ? 'all synced' : ('mismatched: ' + syncCheck.mismatched.join(', ')));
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
