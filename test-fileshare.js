#!/usr/bin/env node
'use strict';

/**
 * test-fileshare.js - verifies Two-Way File Share:
 *  - traversal guard (../)
 *  - read-only mode rejects upload (403 INBOX_DISABLED)
 *  - upload inbox atomic write + SHA-256 checksum round-trip
 *  - .apk warning flag
 *  - oversize upload rejected (413) with temp cleanup
 *  - daily quota enforcement (413)
 *  - revoke/close stops accepting requests
 */

const crypto = require('node:crypto');
const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const { createFileShareServer, sanitizeFilename, sanitizeRelativePath } = require('./lib/fileshare');

const results = [];
function check(name, ok, detail) {
  results.push({ name, ok: Boolean(ok) });
  console.log(`  [${ok ? 'PASS' : 'FAIL'}] ${name}${detail ? ' - ' + detail : ''}`);
}

function req(port, reqPath, { method = 'GET', headers = {}, body = null } = {}) {
  return new Promise((resolve, reject) => {
    const r = http.request({ host: '127.0.0.1', port, path: reqPath, method, headers }, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => {
        const buf = Buffer.concat(chunks);
        let json = null;
        try { json = JSON.parse(buf.toString('utf8')); } catch {}
        resolve({ status: res.statusCode, headers: res.headers, buf, json });
      });
    });
    r.on('error', reject);
    if (body) r.write(body);
    r.end();
  });
}

async function main() {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'p2pbeam_fs_'));
  const shareDir = path.join(tmp, 'share');
  const inboxDir = path.join(tmp, 'inbox');
  fs.mkdirSync(shareDir, { recursive: true });
  fs.mkdirSync(inboxDir, { recursive: true });

  const sample = crypto.randomBytes(64 * 1024);
  const sampleSha = crypto.createHash('sha256').update(sample).digest('hex');
  fs.writeFileSync(path.join(shareDir, 'sample.bin'), sample);
  fs.writeFileSync(path.join(shareDir, 'app-debug.apk'), Buffer.from('PK\x03\x04apk'));
  fs.mkdirSync(path.join(shareDir, 'sub'), { recursive: true });
  fs.writeFileSync(path.join(shareDir, 'sub', 'note.txt'), 'inside subdir');

  try {
    check('sanitizeFilename strips traversal & unsafe chars',
      sanitizeFilename('../../evil:file?.apk') === 'evil_file_.apk');
    check('sanitizeRelativePath preserves clean subdirs and rejects ..', (() => {
      if (sanitizeRelativePath('photos/2026/a.jpg') !== 'photos/2026/a.jpg') return false;
      try { sanitizeRelativePath('photos/../secret.txt'); return false; } catch { return true; }
    })());

    // 1. Read-only mode
    const ro = await createFileShareServer({ port: 0, shareDir, inboxDir, inboxEnabled: false });
    try {
      const list = await req(ro.port, '/api/list');
      check('list shows shared files, dirs, and flags .apk',
        list.status === 200 && list.json.entries.length === 3 &&
        list.json.entries.find((e) => e.name === 'app-debug.apk').isApk === true &&
        list.json.entries.find((e) => e.name === 'sub').type === 'dir');

      const zipRes = await req(ro.port, '/api/download-zip?path=sub');
      check('download-zip returns valid PKZIP archive for folder',
        zipRes.status === 200 && zipRes.buf.subarray(0, 4).equals(Buffer.from([0x50, 0x4b, 0x03, 0x04])) &&
        zipRes.buf.includes(Buffer.from('note.txt')));

      const dl = await req(ro.port, '/api/download?path=sample.bin');
      const dlSha = crypto.createHash('sha256').update(dl.buf).digest('hex');
      check('streaming download preserves exact SHA-256',
        dl.status === 200 && dlSha === sampleSha && dl.headers['x-file-sha256'] === sampleSha);

      const trav = await req(ro.port, '/api/download?path=../../etc/passwd');
      check('path traversal is refused (403)', trav.status === 403);

      const upBlocked = await req(ro.port, '/api/upload?name=test.txt', { method: 'POST', body: Buffer.from('hi') });
      check('upload is refused when inboxEnabled=false (403)',
        upBlocked.status === 403 && upBlocked.json.error === 'INBOX_DISABLED');
    } finally {
      await ro.close();
    }

    // 2. Write-enabled inbox mode
    const rw = await createFileShareServer({
      port: 0,
      shareDir,
      inboxDir,
      inboxEnabled: true,
      maxFileBytes: 1024,
      dailyQuotaBytes: 1500
    });
    const closedPort = rw.port;
    try {
      const payload = Buffer.from('hello beam inbox');
      const payloadSha = crypto.createHash('sha256').update(payload).digest('hex');
      const up = await req(rw.port, '/api/upload?name=build.apk', { method: 'POST', body: payload });
      check('inbox upload succeeds atomically with SHA-256 & apk warning',
        up.status === 200 && up.json.sha256 === payloadSha && up.json.isApk === true &&
        fs.existsSync(path.join(inboxDir, 'build.apk')));

      const relUp = await req(rw.port, '/api/upload?name=folder/nested.txt', { method: 'POST', body: Buffer.from('nested') });
      check('inbox upload with relative folder path creates nested file',
        relUp.status === 200 && fs.existsSync(path.join(inboxDir, 'folder', 'nested.txt')));

      const big = await req(rw.port, '/api/upload?name=too-big.bin', { method: 'POST', body: Buffer.alloc(2048) });
      const leftoverTemps = fs.readdirSync(inboxDir).filter((f) => f.startsWith('.tmp-'));
      check('oversize upload rejected (413) and temp cleaned up',
        big.status === 413 && leftoverTemps.length === 0);

      const overQuota = await req(rw.port, '/api/upload?name=q1.bin', { method: 'POST', body: Buffer.alloc(900) });
      const overQuota2 = await req(rw.port, '/api/upload?name=q2.bin', { method: 'POST', body: Buffer.alloc(700) });
      check('daily quota rejects excess upload (413)',
        overQuota.status === 200 && overQuota2.status === 413);

      // AccessMode=upload allows mkdir and refuses rename/delete
      const mkUpload = await req(rw.port, '/api/mkdir', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ path: 'up-dir' })
      });
      const renBlocked = await req(rw.port, '/api/rename', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ from: 'up-dir', to: 'up-dir-2' })
      });
      const delBlocked = await req(rw.port, '/api/delete', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ path: 'up-dir' })
      });
      check('upload mode allows mkdir and refuses rename/delete (403)',
        mkUpload.status === 200 && fs.existsSync(path.join(shareDir, 'up-dir')) &&
        renBlocked.status === 403 && delBlocked.status === 403);
    } finally {
      await rw.close();
    }

    // 2b. Full file manager mode
    const full = await createFileShareServer({
      port: 0,
      shareDir,
      inboxEnabled: true,
      accessMode: 'full',
      maxFileBytes: 4096,
      dailyQuotaBytes: 16384
    });
    try {
      fs.writeFileSync(path.join(shareDir, '.part-hidden'), 'tmp');
      const lstFull = await req(full.port, '/api/list');
      check('list returns accessMode and hides .part- files',
        lstFull.status === 200 && lstFull.json.accessMode === 'full' &&
        !lstFull.json.entries.some((e) => e.name === '.part-hidden'));

      const mkFull = await req(full.port, '/api/mkdir', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ path: 'mgr-dir' })
      });
      const renFull = await req(full.port, '/api/rename', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ from: 'mgr-dir', to: 'mgr-dir-renamed' })
      });
      const delFull = await req(full.port, '/api/delete', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ path: 'mgr-dir-renamed' })
      });
      check('full mode allows mkdir, rename, and delete',
        mkFull.status === 200 && renFull.status === 200 && delFull.status === 200 &&
        !fs.existsSync(path.join(shareDir, 'mgr-dir-renamed')));

      const delTrav = await req(full.port, '/api/delete', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ path: '../outside' })
      });
      const delRoot = await req(full.port, '/api/delete', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ path: '/' })
      });
      check('full mode refuses deleting root or path traversal',
        (delTrav.status === 400 || delTrav.status === 403) &&
        (delRoot.status === 400 || delRoot.status === 403));
    } finally {
      await full.close();
    }

    // 3. Revoked / closed server refuses connections
    const afterRevoke = await req(closedPort, '/api/list').then(() => false).catch(() => true);
    check('closed/revoked file share rejects new requests', afterRevoke);
  } finally {
    try { fs.rmSync(tmp, { recursive: true, force: true }); } catch {}
  }

  const failed = results.filter((r) => !r.ok);
  console.log(`\n${results.length - failed.length}/${results.length} checks passed`);
  if (failed.length) {
    console.log('failed: ' + failed.map((f) => f.name).join(' | '));
    process.exitCode = 1;
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
