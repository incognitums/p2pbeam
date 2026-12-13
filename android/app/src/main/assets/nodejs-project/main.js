'use strict';

const fs = require('node:fs');
const path = require('node:path');

const dataDir = process.env.P2PBEAM_DATA_DIR || __dirname;
process.env.HOME = dataDir;
process.env.P2PGATE_SRC = path.join(__dirname, 'node_modules', 'p2pgate', 'src');

const nativeLibDir = process.env.P2PBEAM_NATIVE_LIB_DIR;
if (nativeLibDir) {
  const rsNativeCandidate = path.join(nativeLibDir, 'libp2pgate_rs.so');
  if (!process.env.P2PGATE_BIN && fs.existsSync(rsNativeCandidate)) {
    process.env.P2PGATE_BIN = rsNativeCandidate;
  }
  const origDlopen = process.dlopen;
  process.dlopen = function patchedDlopen(moduleObj, filename, flags) {
    let target = filename;
    if (typeof filename === 'string' && filename.endsWith('.node')) {
      const base = path.basename(filename, '.node').split('@')[0];
      const soCandidate = path.join(nativeLibDir, 'lib' + base + '.so');
      if (fs.existsSync(soCandidate)) {
        target = soCandidate;
      }
    }
    return origDlopen.call(this, moduleObj, target, flags);
  };
}

const stateDir = path.join(dataDir, '.p2pbeam');
const errPath = path.join(stateDir, 'android-runtime-error.txt');

function formatErr(err, depth = 0) {
  if (!err || depth > 3) return '';
  let s = (err.stack || err.message) ? String(err.stack || err.message) : String(err);
  if (err.cause) {
    s += '\nCaused by: ' + formatErr(err.cause, depth + 1);
  }
  return s;
}

function recordFatal(err) {
  try {
    fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 });
    fs.writeFileSync(errPath, formatErr(err), 'utf8');
  } catch (_) {}
  console.error('[p2pbeam-android] boot failed:', err);
}

async function boot() {
  fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 });
  const { createClientConsole } = require('./console-client');
  const c = await createClientConsole({ port: 18888, stateDir });
  fs.writeFileSync(
    path.join(stateDir, 'android-runtime.json'),
    JSON.stringify({ port: c.port, token: c.token, pin: c.pin, publicKeyHex: c.publicKeyHex }),
    { mode: 0o600 }
  );
  console.log('[p2pbeam-android] client console listening on 127.0.0.1:' + c.port);
}

process.on('uncaughtException', (err) => {
  recordFatal(err);
});

process.on('unhandledRejection', (err) => {
  recordFatal(err);
});

boot().catch((err) => {
  recordFatal(err);
});
