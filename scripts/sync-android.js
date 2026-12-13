#!/usr/bin/env node
'use strict';

/**
 * Syncs shared runtime files from repo root into
 * android/app/src/main/assets/nodejs-project/ while preserving Android-specific
 * files such as lib/http-ui.js and main.js.
 */

const fs = require('node:fs');
const path = require('node:path');

const SYNC_FILES = Object.freeze([
  'console-client.js',
  'ui/client-console.html',
  'lib/airdrive.js',
  'lib/fileshare.js',
  'lib/ignore.js',
  'lib/lan-direct.js',
  'lib/p2pgate-bridge.js',
  'lib/pairing.js',
  'lib/share.js',
  'lib/webdav.js'
]);

const PROTECTED_FILES = new Set([
  'lib/http-ui.js',
  'main.js',
  'package.json'
]);

function getAndroidProjectDir(rootDir = path.resolve(__dirname, '..')) {
  return path.join(rootDir, 'android', 'app', 'src', 'main', 'assets', 'nodejs-project');
}

function syncAndroidAssets(rootDir = path.resolve(__dirname, '..')) {
  const targetDir = getAndroidProjectDir(rootDir);
  if (!fs.existsSync(targetDir)) {
    throw new Error(`Android nodejs-project directory not found: ${targetDir}`);
  }

  let copied = 0;
  let unchanged = 0;
  const files = [];

  for (const rel of SYNC_FILES) {
    if (PROTECTED_FILES.has(rel)) {
      throw new Error(`Refusing to overwrite protected Android file: ${rel}`);
    }
    const src = path.join(rootDir, ...rel.split('/'));
    const dst = path.join(targetDir, ...rel.split('/'));
    const srcBuf = fs.readFileSync(src);
    fs.mkdirSync(path.dirname(dst), { recursive: true });
    let same = false;
    if (fs.existsSync(dst)) {
      const dstBuf = fs.readFileSync(dst);
      same = Buffer.compare(srcBuf, dstBuf) === 0;
    }
    if (same) {
      unchanged += 1;
      files.push({ file: rel, status: 'unchanged', bytes: srcBuf.length });
    } else {
      fs.writeFileSync(dst, srcBuf);
      copied += 1;
      files.push({ file: rel, status: 'copied', bytes: srcBuf.length });
    }
  }

  return { targetDir, copied, unchanged, total: SYNC_FILES.length, files };
}

function verifyAndroidAssetsSync(rootDir = path.resolve(__dirname, '..')) {
  const targetDir = getAndroidProjectDir(rootDir);
  const mismatched = [];
  for (const rel of SYNC_FILES) {
    const src = path.join(rootDir, ...rel.split('/'));
    const dst = path.join(targetDir, ...rel.split('/'));
    if (!fs.existsSync(src) || !fs.existsSync(dst)) {
      mismatched.push(rel);
      continue;
    }
    const srcBuf = fs.readFileSync(src);
    const dstBuf = fs.readFileSync(dst);
    if (Buffer.compare(srcBuf, dstBuf) !== 0) {
      mismatched.push(rel);
    }
  }
  return { ok: mismatched.length === 0, mismatched, checked: SYNC_FILES.length };
}

if (require.main === module) {
  const res = syncAndroidAssets();
  console.log(`sync:android complete — ${res.copied} copied, ${res.unchanged} unchanged (${res.total} shared files)`);
  for (const f of res.files) {
    console.log(`  [${f.status}] ${f.file} (${f.bytes} bytes)`);
  }
}

module.exports = {
  SYNC_FILES,
  PROTECTED_FILES,
  getAndroidProjectDir,
  syncAndroidAssets,
  verifyAndroidAssetsSync
};
