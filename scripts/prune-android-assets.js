#!/usr/bin/env node
'use strict';

/**
 * Prunes unused non-runtime files (.bare, native C/C++ sources, .d.ts, .md,
 * tests/examples) and replaces duplicate .node prebuilds with tiny JNI-redirect
 * stubs inside android/app/src/main/assets/nodejs-project/node_modules.
 */

const fs = require('node:fs');
const path = require('node:path');

const STUB_CONTENT = 'p2pbeam-jni-redirect';
const PRUNE_DIRS = new Set(['test', 'tests', 'example', 'examples']);
const PRUNE_NAMES = new Set(['binding.gyp', 'cmakelists.txt', 'makefile']);
const PRUNE_EXTS = ['.bare', '.cc', '.c', '.h', '.d.ts', '.md', '.map', '.gypi'];

function pruneAndroidAssets(rootDir = path.resolve(__dirname, '..')) {
  const nodeModulesDir = path.join(rootDir, 'android', 'app', 'src', 'main', 'assets', 'nodejs-project', 'node_modules');
  const jniLibsDir = path.join(rootDir, 'android', 'app', 'src', 'main', 'jniLibs', 'arm64-v8a');
  const p2pgateSrcDir = path.join(nodeModulesDir, 'p2pgate', 'src');

  if (!fs.existsSync(nodeModulesDir)) {
    return { skipped: true, removedFiles: 0, removedDirs: 0, stubbedFiles: 0, bytesSaved: 0 };
  }

  let removedFiles = 0;
  let removedDirs = 0;
  let stubbedFiles = 0;
  let bytesSaved = 0;

  function dirSize(dir) {
    let total = 0;
    for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
      const p = path.join(dir, ent.name);
      if (ent.isDirectory()) total += dirSize(p);
      else if (ent.isFile()) total += fs.statSync(p).size;
    }
    return total;
  }

  function walk(dir) {
    if (path.resolve(dir) === path.resolve(p2pgateSrcDir)) return;
    for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
      const full = path.join(dir, ent.name);
      const low = ent.name.toLowerCase();

      if (ent.isDirectory()) {
        if (PRUNE_DIRS.has(low)) {
          bytesSaved += dirSize(full);
          fs.rmSync(full, { recursive: true, force: true });
          removedDirs += 1;
          continue;
        }
        walk(full);
        continue;
      }

      if (!ent.isFile()) continue;

      if (low.endsWith('.node') && full.includes(`${path.sep}prebuilds${path.sep}`)) {
        const base = path.basename(ent.name, '.node').split('@')[0];
        const jniCounterpart = path.join(jniLibsDir, `lib${base}.so`);
        if (fs.existsSync(jniCounterpart)) {
          const prev = fs.readFileSync(full);
          if (prev.toString('utf8') !== STUB_CONTENT) {
            bytesSaved += Math.max(0, prev.length - STUB_CONTENT.length);
            fs.writeFileSync(full, STUB_CONTENT, 'utf8');
            stubbedFiles += 1;
          }
        }
        continue;
      }

      if (PRUNE_NAMES.has(low) || PRUNE_EXTS.some((ext) => low.endsWith(ext))) {
        bytesSaved += fs.statSync(full).size;
        fs.unlinkSync(full);
        removedFiles += 1;
      }
    }
  }

  walk(nodeModulesDir);
  return { skipped: false, removedFiles, removedDirs, stubbedFiles, bytesSaved };
}

if (require.main === module) {
  const res = pruneAndroidAssets();
  console.log(JSON.stringify(res));
}

module.exports = { pruneAndroidAssets };
