'use strict';

/**
 * Phase 2 Android Spike probe:
 * Verifies that p2pgate + hyperdht native addons (udx-native, sodium-native)
 * load cleanly in the embedded Node runtime and can initialize client keys.
 */

const os = require('node:os');
const path = require('node:path');
const fs = require('node:fs');
const bridge = require('../lib/p2pgate-bridge');

async function main() {
  const start = Date.now();
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'p2pbeam_spike_'));
  try {
    const keyPath = path.join(tmp, 'client_key.json');
    const key = await bridge.keygen.generateClientKey(keyPath);
    const dhtMod = require(path.join(bridge.P2PGATE_SRC, '..', 'node_modules', 'hyperdht'));
    const dht = new dhtMod({ ephemeral: true });
    await dht.ready();
    await dht.destroy();

    console.log(JSON.stringify({
      ok: true,
      platform: process.platform,
      arch: process.arch,
      node: process.version,
      publicKeyPrefix: String(key.publicKey || '').slice(0, 12),
      elapsedMs: Date.now() - start
    }, null, 2));
  } finally {
    try { fs.rmSync(tmp, { recursive: true, force: true }); } catch {}
  }
}

main().catch((err) => {
  console.error('SPIKE_FAILED:', err);
  process.exit(1);
});
