'use strict';

/**
 * Resolves and loads modules from the sibling/installed `p2pgate` package
 * without modifying `p2pgate` itself.
 */

const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

function hasP2pGateSrc(dir) {
  return Boolean(
    dir &&
    fs.existsSync(path.join(dir, 'server.js')) &&
    fs.existsSync(path.join(dir, 'client.js'))
  );
}

function findP2pGateSrc() {
  const priorityCandidates = [
    process.env.P2PGATE_SRC,
    path.resolve(__dirname, '..', '..', 'p2pgate', 'src')
  ].filter(Boolean);

  for (const dir of priorityCandidates) {
    if (hasP2pGateSrc(dir)) return dir;
  }

  try {
    const pkgPath = require.resolve('p2pgate/package.json');
    const dir = path.join(path.dirname(pkgPath), 'src');
    if (hasP2pGateSrc(dir)) return dir;
  } catch {
    // Ignore.
  }

  const fallbackCandidates = [
    path.join(os.homedir(), 'p2pgate', 'src'),
    path.join(os.homedir(), 'tunnel', 'p2pgate', 'src'),
    path.resolve(path.dirname(process.execPath), '..', 'lib', 'node_modules', 'p2pgate', 'src')
  ].filter(Boolean);

  for (const dir of fallbackCandidates) {
    if (hasP2pGateSrc(dir)) return dir;
  }

  return null;
}

const P2PGATE_SRC = findP2pGateSrc();

function requireGate(name) {
  if (!P2PGATE_SRC) {
    const err = new Error('cannot locate p2pgate/src (set P2PGATE_SRC or place p2pgate next to p2pbeam)');
    err.code = 'P2PGATE_NOT_FOUND';
    throw err;
  }
  return require(path.join(P2PGATE_SRC, name));
}

function resolveP2pGateCommand(override) {
  if (override && String(override).trim()) {
    const raw = String(override).trim();
    if (fs.existsSync(raw)) return { bin: raw, prefix: [], display: raw };
    if (raw.startsWith('"')) {
      const closeIdx = raw.indexOf('"', 1);
      if (closeIdx > 1) {
        const bin = raw.slice(1, closeIdx);
        const rest = raw.slice(closeIdx + 1).trim();
        return { bin, prefix: rest ? rest.split(/\s+/).filter(Boolean) : [], display: raw };
      }
    }
    const parts = raw.split(/\s+/).filter(Boolean);
    for (let i = parts.length - 1; i >= 1; i--) {
      const candidate = parts.slice(0, i).join(' ');
      if (fs.existsSync(candidate)) return { bin: candidate, prefix: parts.slice(i), display: raw };
    }
    return { bin: parts[0], prefix: parts.slice(1), display: raw };
  }

  if (process.env.P2PGATE_BIN) {
    return resolveP2pGateCommand(process.env.P2PGATE_BIN);
  }

  if (P2PGATE_SRC) {
    const cliPath = path.join(P2PGATE_SRC, 'cli.js');
    if (fs.existsSync(cliPath)) {
      return { bin: process.execPath, prefix: [cliPath], display: `${process.execPath} ${cliPath}` };
    }
  }

  return { bin: 'p2pgate', prefix: [], display: 'p2pgate' };
}

module.exports = {
  P2PGATE_SRC,
  requireGate,
  resolveP2pGateCommand,
  get qr() { return requireGate('qr.js'); },
  get deviceRegistry() { return requireGate('device-registry.js'); },
  get cryptoUtils() { return requireGate('crypto-utils.js'); },
  get keygen() { return requireGate('keygen.js'); },
  get quickstart() { return requireGate('quickstart.js'); },
  get uiHttp() { return requireGate('ui-http.js'); },
  get configLoader() { return requireGate('config-loader.js'); },
  get server() { return requireGate('server.js'); },
  get client() { return requireGate('client.js'); },
  get control() { return requireGate('control.js'); },
  get authGuard() { return requireGate('auth-guard.js'); }
};
