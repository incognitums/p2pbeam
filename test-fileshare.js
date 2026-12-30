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
const { createFileShareServer, sanitizeFilename, sanitizeRelativePath, createCrc32 } = require('./lib/fileshare');

function parseStreamingZip(buf) {
  let off = 0;
  const localEntries = [];
  while (off + 4 <= buf.length && buf.readUInt32LE(off) === 0x04034b50) {
    const flags = buf.readUInt16LE(off + 6);
    const method = buf.readUInt16LE(off + 8);
    const localCrc = buf.readUInt32LE(off + 14);
    const localComp = buf.readUInt32LE(off + 18);
    const localUncomp = buf.readUInt32LE(off + 22);
    const nameLen = buf.readUInt16LE(off + 26);
    const extraLen = buf.readUInt16LE(off + 28);
    const name = buf.subarray(off + 30, off + 30 + nameLen).toString('utf8');
    const dataStart = off + 30 + nameLen + extraLen;
    let cursor = dataStart;
    let foundDesc = false;
    while (cursor + 16 <= buf.length) {
      if (buf.readUInt32LE(cursor) === 0x08074b50) {
        const descCrc = buf.readUInt32LE(cursor + 4);
        const descComp = buf.readUInt32LE(cursor + 8);
        const descUncomp = buf.readUInt32LE(cursor + 12);
        const payload = buf.subarray(dataStart, cursor);
        if (descComp === payload.length && descUncomp === payload.length) {
          localEntries.push({ name, flags, method, localCrc, localComp, localUncomp, descCrc, descComp, descUncomp, payload });
          off = cursor + 16;
          foundDesc = true;
          break;
        }
      }
      cursor += 1;
    }
    if (!foundDesc) throw new Error('missing data descriptor for ' + name);
  }
  const centralEntries = [];
  while (off + 4 <= buf.length && buf.readUInt32LE(off) === 0x02014b50) {
    const flags = buf.readUInt16LE(off + 8);
    const crc = buf.readUInt32LE(off + 16);
    const comp = buf.readUInt32LE(off + 20);
    const uncomp = buf.readUInt32LE(off + 24);
    const nameLen = buf.readUInt16LE(off + 28);
    const extraLen = buf.readUInt16LE(off + 30);
    const commentLen = buf.readUInt16LE(off + 32);
    const name = buf.subarray(off + 46, off + 46 + nameLen).toString('utf8');
    centralEntries.push({ name, flags, crc, comp, uncomp });
    off += 46 + nameLen + extraLen + commentLen;
  }
  if (off + 22 > buf.length || buf.readUInt32LE(off) !== 0x06054b50) {
    throw new Error('missing EOCD');
  }
  const totalEntries = buf.readUInt16LE(off + 10);
  return { localEntries, centralEntries, totalEntries };
}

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

      // Thai / Unicode filename containing '..' in name and Thai folder zip
      const thaiDir = 'เสียงธรรม';
      const thaiName = '011. แสดงธรรม..พิจารณาสังขาร.mp3';
      const thaiRel = `${thaiDir}/${thaiName}`;
      const thaiPayload = Buffer.from('thai-audio-payload-123456');
      fs.mkdirSync(path.join(shareDir, thaiDir), { recursive: true });
      fs.writeFileSync(path.join(shareDir, thaiDir, thaiName), thaiPayload);

      const thaiDl = await req(ro.port, '/api/download?path=' + encodeURIComponent(thaiRel));
      const cd200 = String(thaiDl.headers['content-disposition'] || '');
      check('Thai filename with .. downloads via /api/download (200) with RFC 5987 Content-Disposition',
        thaiDl.status === 200 && thaiDl.buf.equals(thaiPayload) &&
        cd200.includes(`filename*=UTF-8''${encodeURIComponent(thaiName)}`));

      const thaiRange = await req(ro.port, '/api/download?path=' + encodeURIComponent(thaiRel), {
        headers: { Range: 'bytes=0-0' }
      });
      const cd206 = String(thaiRange.headers['content-disposition'] || '');
      check('Thai filename Range bytes=0-0 returns 206 with valid Content-Range and Content-Disposition',
        thaiRange.status === 206 && thaiRange.buf.equals(thaiPayload.subarray(0, 1)) &&
        thaiRange.headers['content-range'] === `bytes 0-0/${thaiPayload.length}` &&
        cd206.includes("filename*=UTF-8''"));

      const thaiZip = await req(ro.port, '/api/download-zip?path=' + encodeURIComponent(thaiDir));
      const cdZip = String(thaiZip.headers['content-disposition'] || '');
      check('Thai folder download-zip returns 200 PKZIP with RFC 5987 Content-Disposition',
        thaiZip.status === 200 && thaiZip.buf.subarray(0, 4).equals(Buffer.from([0x50, 0x4b, 0x03, 0x04])) &&
        cdZip.includes(`filename*=UTF-8''${encodeURIComponent(thaiDir + '.zip')}`));

      // B2. Streaming ZIP with Data Descriptor (flag 0x0808) + CRC32 + medium binary & Thai files
      const medZipDir = path.join(shareDir, 'zip-stream-test');
      const medNestedDir = path.join(medZipDir, 'โฟลเดอร์ย่อย');
      fs.mkdirSync(medNestedDir, { recursive: true });
      const medBin = crypto.randomBytes(512 * 1024 + 137);
      const thaiDocName = 'รายงานผลการทดสอบ.txt';
      const thaiDocBuf = Buffer.from('ข้อมูลภาษาไทยสำหรับทดสอบ Streaming ZIP Data Descriptor\n'.repeat(64), 'utf8');
      fs.writeFileSync(path.join(medZipDir, 'medium-blob.bin'), medBin);
      fs.writeFileSync(path.join(medNestedDir, thaiDocName), thaiDocBuf);

      const streamZipRes = await req(ro.port, '/api/download-zip?path=zip-stream-test');
      const parsedZip = parseStreamingZip(streamZipRes.buf);
      const binEntry = parsedZip.localEntries.find((e) => e.name === 'medium-blob.bin');
      const thaiEntry = parsedZip.localEntries.find((e) => e.name === `โฟลเดอร์ย่อย/${thaiDocName}`);
      const binCentral = parsedZip.centralEntries.find((e) => e.name === 'medium-blob.bin');
      const thaiCentral = parsedZip.centralEntries.find((e) => e.name === `โฟลเดอร์ย่อย/${thaiDocName}`);
      const expectedBinCrc = createCrc32().update(medBin).digest();
      const expectedThaiCrc = createCrc32().update(thaiDocBuf).digest();
      check('Streaming ZIP uses Data Descriptor (0x0808) and preserves exact CRC32 + content for medium & Thai files',
        streamZipRes.status === 200 &&
        parsedZip.totalEntries === 2 &&
        Boolean(binEntry && thaiEntry && binCentral && thaiCentral) &&
        (binEntry.flags & 0x0808) === 0x0808 &&
        binEntry.localCrc === 0 && binEntry.localComp === 0 && binEntry.localUncomp === 0 &&
        binEntry.descCrc === expectedBinCrc && binCentral.crc === expectedBinCrc &&
        binEntry.payload.equals(medBin) &&
        (thaiEntry.flags & 0x0808) === 0x0808 &&
        thaiEntry.descCrc === expectedThaiCrc && thaiCentral.crc === expectedThaiCrc &&
        thaiEntry.payload.equals(thaiDocBuf));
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

    // 2c. Hot-swap reconfigure (no server restart / no QR rotation needed)
    const shareDir2 = path.join(tmp, 'share2');
    fs.mkdirSync(shareDir2, { recursive: true });
    fs.writeFileSync(path.join(shareDir2, 'second.txt'), 'hello-2');
    const hs = await createFileShareServer({ port: 0, shareDir, accessMode: 'readonly' });
    try {
      const gen1 = await req(hs.port, '/api/list');
      const reconf = hs.reconfigure({ shareDir: shareDir2, accessMode: 'upload' });
      const gen2 = await req(hs.port, '/api/list');
      check('reconfigure hot-swaps folder & mode cleanly on the same port',
        gen1.json.shareGeneration === 1 && reconf.shareGeneration === 2 && gen2.json.shareGeneration === 2 &&
        gen2.json.accessMode === 'upload' && gen2.json.shareLabel === 'share2' &&
        gen2.json.entries.some((e) => e.name === 'second.txt') && !gen2.json.entries.some((e) => e.name === 'sample.bin'));
    } finally {
      await hs.close();
    }

    // 2d. WebDAV (/dav/) Air-Drive compatibility
    const dav = await createFileShareServer({ port: 0, shareDir, accessMode: 'readonly', maxFileBytes: 4096, dailyQuotaBytes: 16384 });
    try {
      const optRoot = await req(dav.port, '/', { method: 'OPTIONS' });
      const propSlash0 = await req(dav.port, '/', { method: 'PROPFIND', headers: { Depth: '0' } });
      const propSlash1 = await req(dav.port, '/', { method: 'PROPFIND', headers: { Depth: '1' } });
      check('WebDAV root PROPFIND / returns 207 with collection and DAV headers',
        propSlash0.status === 207 && propSlash0.headers.dav === '1, 2' &&
        propSlash0.buf.toString('utf8').includes('<D:collection/>') &&
        propSlash1.status === 207 && propSlash1.buf.toString('utf8').includes('/dav/'));
      const optDav = await req(dav.port, '/dav/', { method: 'OPTIONS' });
      const propDav0 = await req(dav.port, '/dav/', { method: 'PROPFIND', headers: { Depth: '0' } });
      const propDav0Text = propDav0.buf.toString('utf8');
      const propRoot = await req(dav.port, '/dav/', { method: 'PROPFIND', headers: { Depth: '1' } });
      const propText = propRoot.buf.toString('utf8');
      const slashQuotaAvail = propSlash0.buf.toString('utf8').match(/<D:quota-available-bytes>(\d+)<\/D:quota-available-bytes>/);
      const slashQuotaUsed = propSlash0.buf.toString('utf8').match(/<D:quota-used-bytes>(\d+)<\/D:quota-used-bytes>/);
      const davQuotaAvail = propDav0Text.match(/<D:quota-available-bytes>(\d+)<\/D:quota-available-bytes>/);
      const davQuotaUsed = propDav0Text.match(/<D:quota-used-bytes>(\d+)<\/D:quota-used-bytes>/);
      check('WebDAV PROPFIND / and /dav/ return RFC 4331 disk quota properties',
        propDav0.status === 207 &&
        Boolean(slashQuotaAvail && slashQuotaUsed && davQuotaAvail && davQuotaUsed) &&
        Number(davQuotaAvail[1]) + Number(davQuotaUsed[1]) > 0 &&
        Number(slashQuotaAvail[1]) + Number(slashQuotaUsed[1]) > 0);
      const davGet = await req(dav.port, '/dav/sample.bin');
      const davRange = await req(dav.port, '/dav/sample.bin', { headers: { Range: 'bytes=0-9' } });
      const davHead = await req(dav.port, '/dav/sample.bin', { method: 'HEAD' });
      const davPutRo = await req(dav.port, '/dav/blocked.txt', { method: 'PUT', body: 'no' });
      const davMkRo = await req(dav.port, '/dav/blocked-dir', { method: 'MKCOL' });
      check('WebDAV readonly exposes OPTIONS, 207 PROPFIND, Range 206, HEAD and blocks writes (403)',
        optRoot.status === 200 && optRoot.headers.dav === '1, 2' && optRoot.headers['ms-author-via'] === 'DAV' &&
        optDav.status === 200 && !(optDav.headers.allow || '').includes('PUT') &&
        propRoot.status === 207 && propText.includes('sample.bin') && propText.includes('/dav/sub/') &&
        davGet.status === 200 && davGet.buf.equals(sample) &&
        davRange.status === 206 && davRange.buf.equals(sample.subarray(0, 10)) &&
        davHead.status === 200 && davHead.buf.length === 0 && Number(davHead.headers['content-length']) === sample.length &&
        davPutRo.status === 403 && davMkRo.status === 403);

      dav.reconfigure({ accessMode: 'upload' });
      const putZero = await req(dav.port, '/dav/dav-note.txt', { method: 'PUT', body: '' });
      const lockRes = await req(dav.port, '/dav/dav-note.txt', { method: 'LOCK', body: '<D:lockinfo xmlns:D="DAV:"/>' });
      const putReal = await req(dav.port, '/dav/dav-note.txt', { method: 'PUT', body: 'air-drive-ok' });
      const propPatch = await req(dav.port, '/dav/dav-note.txt', {
        method: 'PROPPATCH',
        body: '<D:propertyupdate xmlns:D="DAV:"><D:set><D:prop><Z:Win32LastModifiedTime xmlns:Z="urn:schemas-microsoft-com:"/></D:prop></D:set></D:propertyupdate>'
      });
      const unlockRes = await req(dav.port, '/dav/dav-note.txt', { method: 'UNLOCK' });
      const putOverwriteBlocked = await req(dav.port, '/dav/dav-note.txt', { method: 'PUT', body: 'overwrite' });
      const mkDav = await req(dav.port, '/dav/dav-folder', { method: 'MKCOL' });
      const cpDav = await req(dav.port, '/dav/dav-note.txt', { method: 'COPY', headers: { Destination: '/dav/dav-folder/copied.txt' } });
      const delBlockedDav = await req(dav.port, '/dav/dav-note.txt', { method: 'DELETE' });
      check('WebDAV upload handles Windows 0-byte+LOCK+PUT+PROPPATCH+UNLOCK, MKCOL, COPY & blocks overwrite/DELETE',
        putZero.status === 201 && lockRes.status === 200 && Boolean(lockRes.headers['lock-token']) &&
        putReal.status === 204 && propPatch.status === 207 && unlockRes.status === 204 &&
        putOverwriteBlocked.status === 403 && mkDav.status === 201 && cpDav.status === 201 && delBlockedDav.status === 403);

      dav.reconfigure({ accessMode: 'full' });
      const mvDav = await req(dav.port, '/dav/dav-folder/copied.txt', { method: 'MOVE', headers: { Destination: '/dav/dav-folder/moved.txt' } });
      const movedGet = await req(dav.port, '/dav/dav-folder/moved.txt');
      const delDirDav = await req(dav.port, '/dav/dav-folder', { method: 'DELETE' });
      const delFileDav = await req(dav.port, '/dav/dav-note.txt', { method: 'DELETE' });
      const travDav = await req(dav.port, '/dav/%2e%2e/outside', { method: 'PROPFIND' });
      check('WebDAV full allows MOVE & DELETE and blocks traversal (403)',
        mvDav.status === 201 && movedGet.status === 200 && movedGet.buf.toString('utf8') === 'air-drive-ok' &&
        delDirDav.status === 204 && delFileDav.status === 204 && !fs.existsSync(path.join(shareDir, 'dav-folder')) &&
        travDav.status === 403);

      const batchDir = path.join(shareDir, 'batch-dir');
      fs.mkdirSync(batchDir, { recursive: true });
      for (let i = 0; i < 65; i++) {
        fs.writeFileSync(path.join(batchDir, `item-${String(i).padStart(2, '0')}.txt`), String(i), 'utf8');
      }
      const batchProp = await req(dav.port, '/dav/batch-dir/', { method: 'PROPFIND', headers: { Depth: '1' } });
      const batchXml = batchProp.buf.toString('utf8');
      const allBatchPresent = Array.from({ length: 65 }, (_, i) => `item-${String(i).padStart(2, '0')}.txt`)
        .every((name) => batchXml.includes(name));
      check('WebDAV PROPFIND Depth=1 returns all 65 entries across bounded stat batches',
        batchProp.status === 207 && allBatchPresent);
    } finally {
      await dav.close();
    }

    // 2e. SHARE_HTML relative API paths & POST /api/peer-share callback/validation
    const peerEvents = [];
    const peerSrv = await createFileShareServer({
      port: 0,
      shareDir,
      accessMode: 'readonly',
      onPeerShare: (ev) => peerEvents.push(ev)
    });
    try {
      const shareHtmlRes = await req(peerSrv.port, '/');
      const shareHtml = shareHtmlRes.buf.toString('utf8');
      check('SHARE_HTML uses relative api/ paths for /peer-view reverse proxy compatibility',
        shareHtmlRes.status === 200 &&
        !shareHtml.includes("'/api/") &&
        !shareHtml.includes('"/api/') &&
        shareHtml.includes('api/list?path='));

      check('SHARE_HTML avoids innerHTML XSS sinks and renders names/logs via textContent',
        !shareHtml.includes('.innerHTML') &&
        shareHtml.includes('titleB.textContent') &&
        shareHtml.includes('document.createTextNode'));

      check('SHARE_HTML includes multi-select checkboxes and action bar without innerHTML XSS sinks',
        shareHtml.includes('id="select-all-btn"') &&
        shareHtml.includes('id="sel-bar"') &&
        shareHtml.includes('id="sel-zip-btn"') &&
        shareHtml.includes('id="sel-del-btn"') &&
        shareHtml.includes('api/download-zip') &&
        !shareHtml.includes('.innerHTML'));

      const multiThaiDir = 'เสียงธรรม';
      const multiThaiName = '011. แสดงธรรม..พิจารณาสังขาร.mp3';
      const multiThaiPayload = Buffer.from('thai-audio-payload-123456');
      const multiThaiDocName = 'รายงานผลการทดสอบ.txt';
      const multiMedBin = fs.readFileSync(path.join(shareDir, 'zip-stream-test', 'medium-blob.bin'));
      const multiThaiDocBuf = fs.readFileSync(path.join(shareDir, 'zip-stream-test', 'โฟลเดอร์ย่อย', multiThaiDocName));
      const multiExpectedBinCrc = createCrc32().update(multiMedBin).digest();
      const multiExpectedThaiCrc = createCrc32().update(multiThaiDocBuf).digest();
      const multiZipRes = await req(peerSrv.port, '/api/download-zip', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({
          items: ['sample.bin', 'zip-stream-test', `${multiThaiDir}/${multiThaiName}`]
        })
      });
      const parsedMultiZip = parseStreamingZip(multiZipRes.buf);
      const multiSampleEnt = parsedMultiZip.localEntries.find((e) => e.name === 'sample.bin');
      const multiBinEnt = parsedMultiZip.localEntries.find((e) => e.name === 'zip-stream-test/medium-blob.bin');
      const multiThaiDocEnt = parsedMultiZip.localEntries.find((e) => e.name === `zip-stream-test/โฟลเดอร์ย่อย/${multiThaiDocName}`);
      const multiThaiAudioEnt = parsedMultiZip.localEntries.find((e) => e.name === multiThaiName);
      const multiBinCen = parsedMultiZip.centralEntries.find((e) => e.name === 'zip-stream-test/medium-blob.bin');
      const multiThaiAudioCen = parsedMultiZip.centralEntries.find((e) => e.name === multiThaiName);
      check('POST /api/download-zip packs multiple files + nested subdir + Thai names with valid CRC-32',
        multiZipRes.status === 200 &&
        parsedMultiZip.totalEntries === 4 &&
        Boolean(multiSampleEnt && multiBinEnt && multiThaiDocEnt && multiThaiAudioEnt && multiBinCen && multiThaiAudioCen) &&
        multiSampleEnt.payload.equals(sample) &&
        multiBinEnt.descCrc === multiExpectedBinCrc && multiBinCen.crc === multiExpectedBinCrc &&
        multiThaiDocEnt.descCrc === multiExpectedThaiCrc &&
        multiThaiAudioEnt.payload.equals(multiThaiPayload) &&
        multiThaiAudioCen.crc === createCrc32().update(multiThaiPayload).digest());

      const multiZipTrav = await req(peerSrv.port, '/api/download-zip', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ items: ['../outside'] })
      });
      const multiZipEmpty = await req(peerSrv.port, '/api/download-zip', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ items: [] })
      });
      check('POST /api/download-zip rejects traversal (403) and empty items (400)',
        multiZipTrav.status === 403 && multiZipEmpty.status === 400);

      check('SHARE_HTML includes drag-and-drop folder upload via webkitGetAsEntry with files fallback',
        shareHtml.includes('id="drop-zone"') &&
        shareHtml.includes('webkitGetAsEntry') &&
        shareHtml.includes('readEntries') &&
        shareHtml.includes('dataTransfer.files'));

      const badKey = await req(peerSrv.port, '/api/peer-share', {
        method: 'POST',
        body: JSON.stringify({ active: true, publicKeyHex: 'not-hex', pairCode: 'B2.abc' }),
        headers: { 'content-type': 'application/json' }
      });
      const validKey = 'a'.repeat(64);
      const onRes = await req(peerSrv.port, '/api/peer-share', {
        method: 'POST',
        body: JSON.stringify({
          active: true,
          publicKeyHex: validKey,
          pairCode: 'B2.TESTCODE',
          shareLabel: 'Camera',
          accessMode: 'upload',
          hostName: 'Pixel'
        }),
        headers: { 'content-type': 'application/json' }
      });
      const offRes = await req(peerSrv.port, '/api/peer-share', {
        method: 'POST',
        body: JSON.stringify({ active: false, publicKeyHex: validKey }),
        headers: { 'content-type': 'application/json' }
      });
      check('POST /api/peer-share validates key and forwards active/inactive announcements',
        badKey.status === 400 &&
        onRes.status === 200 && offRes.status === 200 &&
        peerEvents.length === 2 &&
        peerEvents[0].active === true && peerEvents[0].pairCode === 'B2.TESTCODE' &&
        peerEvents[0].shareLabel === 'Camera' && peerEvents[0].accessMode === 'upload' &&
        peerEvents[1].active === false && peerEvents[1].publicKeyHex === validKey);
    } finally {
      await peerSrv.close();
    }

    // 2f. System/NAS metadata ignore filter (@eaDir, #recycle, .DS_Store, Thumbs.db)
    const nasDir = path.join(tmp, 'nas-share');
    fs.mkdirSync(path.join(nasDir, '@eaDir', 'song.mp3'), { recursive: true });
    fs.mkdirSync(path.join(nasDir, '#recycle'), { recursive: true });
    fs.mkdirSync(path.join(nasDir, 'album', '@eaDir'), { recursive: true });
    fs.writeFileSync(path.join(nasDir, 'song.mp3'), 'real-audio', 'utf8');
    fs.writeFileSync(path.join(nasDir, '@eaDir', 'song.mp3', 'SYNOFILE_THUMB_M.jpg'), 'thumb-bytes', 'utf8');
    fs.writeFileSync(path.join(nasDir, '#recycle', 'deleted.txt'), 'trash', 'utf8');
    fs.writeFileSync(path.join(nasDir, '.DS_Store'), 'mac-meta', 'utf8');
    fs.writeFileSync(path.join(nasDir, '._song.mp3'), 'appledouble', 'utf8');
    fs.writeFileSync(path.join(nasDir, 'Thumbs.db'), 'win-thumb', 'utf8');
    fs.writeFileSync(path.join(nasDir, 'desktop.ini'), 'win-ini', 'utf8');
    fs.writeFileSync(path.join(nasDir, '.part-upload1'), 'partial', 'utf8');
    fs.writeFileSync(path.join(nasDir, '.tmp-upload1'), 'temp', 'utf8');
    fs.writeFileSync(path.join(nasDir, 'album', 'track1.mp3'), 'track-one', 'utf8');
    fs.writeFileSync(path.join(nasDir, 'album', '@eaDir', 'meta.bin'), 'nested-eadir', 'utf8');
    fs.writeFileSync(path.join(nasDir, 'custom-skip.log'), 'custom', 'utf8');

    const nasSrv = await createFileShareServer({
      port: 0,
      shareDir: nasDir,
      accessMode: 'readonly',
      ignoreNames: 'custom-skip.log'
    });
    try {
      const listRes = await req(nasSrv.port, '/api/list');
      const names = JSON.parse(listRes.buf.toString('utf8')).entries.map((e) => e.name).sort();
      check('GET /api/list hides @eaDir, #recycle, OS metadata, temp files, and custom ignoreNames',
        listRes.status === 200 &&
        JSON.stringify(names) === JSON.stringify(['album', 'song.mp3']));

      const zipRes = await req(nasSrv.port, '/api/download-zip');
      const zipStr = zipRes.buf.toString('utf8');
      check('GET /api/download-zip excludes @eaDir (root & nested), #recycle, OS metadata, and temp files',
        zipRes.status === 200 &&
        zipStr.includes('song.mp3') &&
        zipStr.includes('album/track1.mp3') &&
        !zipStr.includes('@eaDir') &&
        !zipStr.includes('SYNOFILE_THUMB_M.jpg') &&
        !zipStr.includes('#recycle') &&
        !zipStr.includes('.DS_Store') &&
        !zipStr.includes('._song.mp3') &&
        !zipStr.includes('Thumbs.db') &&
        !zipStr.includes('desktop.ini') &&
        !zipStr.includes('.part-upload1') &&
        !zipStr.includes('.tmp-upload1') &&
        !zipStr.includes('custom-skip.log'));

      const davProp = await req(nasSrv.port, '/dav/', { method: 'PROPFIND', headers: { Depth: '1' } });
      const davXml = davProp.buf.toString('utf8');
      check('WebDAV PROPFIND Depth=1 hides @eaDir, #recycle, OS metadata, temp files, and custom ignoreNames',
        davProp.status === 207 &&
        davXml.includes('song.mp3') &&
        davXml.includes('album') &&
        !davXml.includes('@eaDir') &&
        !davXml.includes('#recycle') &&
        !davXml.includes('.DS_Store') &&
        !davXml.includes('._song.mp3') &&
        !davXml.includes('Thumbs.db') &&
        !davXml.includes('desktop.ini') &&
        !davXml.includes('.part-upload1') &&
        !davXml.includes('.tmp-upload1') &&
        !davXml.includes('custom-skip.log'));

      const directGet = await req(nasSrv.port, '/api/download?path=' + encodeURIComponent('@eaDir/song.mp3/SYNOFILE_THUMB_M.jpg'));
      check('Direct download of ignored path remains accessible (listing/zip filter only)',
        directGet.status === 200 && directGet.buf.toString('utf8') === 'thumb-bytes');
    } finally {
      await nasSrv.close();
    }

    const showSysSrv = await createFileShareServer({
      port: 0,
      shareDir: nasDir,
      accessMode: 'readonly',
      showSystemFiles: true
    });
    try {
      const listAll = await req(showSysSrv.port, '/api/list');
      const allNames = JSON.parse(listAll.buf.toString('utf8')).entries.map((e) => e.name);
      check('showSystemFiles: true reveals @eaDir and OS metadata while still hiding .tmp-/.part-',
        listAll.status === 200 &&
        allNames.includes('@eaDir') &&
        allNames.includes('#recycle') &&
        allNames.includes('.DS_Store') &&
        !allNames.includes('.part-upload1') &&
        !allNames.includes('.tmp-upload1'));
    } finally {
      await showSysSrv.close();
    }

    // 3. Revoked / closed server refuses connections
    const afterRevoke = await req(closedPort, '/api/list').then(() => false).catch(() => true);
    check('closed/revoked file share rejects new requests', afterRevoke);

    // 4. PC Audio P2P proxy: /api/pc-audio/status + /api/pc-audio/ws upgrade
    const audioStateDir = path.join(tmp, 'pc-audio-state');
    fs.mkdirSync(audioStateDir, { recursive: true });
    const net = require('node:net');
    const mockAudioToken = 'secret-audio-tok-123';
    let seenUpgradeLine = '';
    let seenHostHeader = '';
    const mockAudioSrv = net.createServer((sock) => {
      sock.once('data', (chunk) => {
        const text = chunk.toString('utf8');
        const lines = text.split('\r\n');
        seenUpgradeLine = lines[0] || '';
        seenHostHeader = lines.find((l) => l.toLowerCase().startsWith('host:')) || '';
        sock.write(
          'HTTP/1.1 101 Switching Protocols\r\n' +
          'Upgrade: websocket\r\n' +
          'Connection: Upgrade\r\n' +
          'Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n'
        );
        sock.write(Buffer.from('PCM_OK'));
      });
    });
    await new Promise((r) => mockAudioSrv.listen(0, '127.0.0.1', r));
    const mockAudioPort = mockAudioSrv.address().port;

    const audioProxySrv = await createFileShareServer({
      port: 0,
      shareDir: nasDir,
      accessMode: 'readonly',
      stateDir: audioStateDir
    });
    try {
      // Missing runtime file -> available: false
      const stMissing = await req(audioProxySrv.port, '/api/pc-audio/status');
      const stMissingJson = JSON.parse(stMissing.buf.toString('utf8'));
      check('/api/pc-audio/status returns available:false when runtime file is missing',
        stMissing.status === 200 && stMissingJson.ok === true && stMissingJson.available === false);

      // Missing runtime file -> 503 on /api/pc-audio/ws
      const ws503 = await new Promise((resolve) => {
        const s = net.connect(audioProxySrv.port, '127.0.0.1', () => {
          s.write(
            'GET /api/pc-audio/ws HTTP/1.1\r\n' +
            `Host: 127.0.0.1:${audioProxySrv.port}\r\n` +
            'Upgrade: websocket\r\n' +
            'Connection: Upgrade\r\n' +
            'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n' +
            'Sec-WebSocket-Version: 13\r\n\r\n'
          );
        });
        let data = '';
        s.on('data', (d) => { data += d.toString('utf8'); });
        s.on('end', () => resolve(data));
        s.on('close', () => resolve(data));
      });
      check('/api/pc-audio/ws returns 503 when runtime file is missing', ws503.startsWith('HTTP/1.1 503'));

      // Write runtime file -> available: true and token NOT leaked
      fs.writeFileSync(
        path.join(audioStateDir, 'pc-audio.runtime.json'),
        JSON.stringify({
          port: mockAudioPort,
          token: mockAudioToken,
          sampleRate: 48000,
          channels: 2,
          deviceName: 'Mock Speakers'
        }),
        'utf8'
      );
      const stOk = await req(audioProxySrv.port, '/api/pc-audio/status');
      const stOkRaw = stOk.buf.toString('utf8');
      const stOkJson = JSON.parse(stOkRaw);
      check('/api/pc-audio/status returns metadata without leaking token',
        stOk.status === 200 &&
        stOkJson.ok === true &&
        stOkJson.available === true &&
        stOkJson.sampleRate === 48000 &&
        stOkJson.channels === 2 &&
        stOkJson.deviceName === 'Mock Speakers' &&
        !stOkRaw.includes(mockAudioToken) &&
        !('token' in stOkJson));

      // WebSocket upgrade proxy injects ?t=<token> and pipes bytes
      const wsRes = await new Promise((resolve, reject) => {
        const s = net.connect(audioProxySrv.port, '127.0.0.1', () => {
          s.write(
            'GET /api/pc-audio/ws HTTP/1.1\r\n' +
            `Host: 127.0.0.1:${audioProxySrv.port}\r\n` +
            'Upgrade: websocket\r\n' +
            'Connection: Upgrade\r\n' +
            'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n' +
            'Sec-WebSocket-Version: 13\r\n\r\n'
          );
        });
        let data = '';
        const timer = setTimeout(() => { s.destroy(); resolve(data); }, 1500);
        s.on('data', (d) => {
          data += d.toString('utf8');
          if (data.includes('PCM_OK')) {
            clearTimeout(timer);
            s.destroy();
            resolve(data);
          }
        });
        s.on('error', (e) => { clearTimeout(timer); reject(e); });
      });
      check('/api/pc-audio/ws proxies upgrade with injected token and streams PCM',
        wsRes.includes('HTTP/1.1 101 Switching Protocols') &&
        wsRes.includes('PCM_OK') &&
        seenUpgradeLine === `GET /ws?t=${mockAudioToken} HTTP/1.1` &&
        seenHostHeader === `Host: 127.0.0.1:${mockAudioPort}`);
    } finally {
      await audioProxySrv.close();
      await new Promise((r) => mockAudioSrv.close(r));
    }

    // ─── ORDER-AS: POST /api/move & POST /api/copy tests ───────────────
    const mcDir = path.join(tmp, 'move-copy-share');
    fs.mkdirSync(path.join(mcDir, 'src', 'nested'), { recursive: true });
    fs.mkdirSync(path.join(mcDir, 'dest'), { recursive: true });
    fs.writeFileSync(path.join(mcDir, 'src', 'a.txt'), 'hello-a', 'utf8');
    fs.writeFileSync(path.join(mcDir, 'src', 'nested', 'b.txt'), 'hello-b', 'utf8');
    fs.writeFileSync(path.join(mcDir, 'dest', 'a.txt'), 'existing-a', 'utf8');

    const mcFullSrv = await createFileShareServer({ shareDir: mcDir, port: 0, accessMode: 'full', allowLoopbackLanDirect: true });
    const mcRoSrv = await createFileShareServer({ shareDir: mcDir, port: 0, accessMode: 'readonly', allowLoopbackLanDirect: true });
    const mcUpSrv = await createFileShareServer({ shareDir: mcDir, port: 0, accessMode: 'upload', allowLoopbackLanDirect: true });
    const postJson = (port, urlPath, obj) => {
      const body = JSON.stringify(obj);
      return req(port, urlPath, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) },
        body
      });
    };
    try {
      // Blocked in readonly and upload modes
      const roMove = await postJson(mcRoSrv.port, '/api/move', { items: ['src/a.txt'], toDir: 'dest' });
      check('POST /api/move blocked in readonly mode (403)', roMove.status === 403);
      const upCopy = await postJson(mcUpSrv.port, '/api/copy', { items: ['src/a.txt'], toDir: 'dest' });
      check('POST /api/copy blocked in upload mode (403)', upCopy.status === 403);

      // Copy file with auto-rename on conflict
      const cpRes = await postJson(mcFullSrv.port, '/api/copy', { items: ['src/a.txt', 'src/nested'], toDir: 'dest', conflict: 'rename' });
      const cpJson = JSON.parse(cpRes.buf.toString('utf8'));
      check('POST /api/copy copies file & folder with auto-rename',
        cpRes.status === 200 &&
        cpJson.ok === true &&
        cpJson.copied.length === 2 &&
        fs.existsSync(path.join(mcDir, 'src', 'a.txt')) &&
        fs.existsSync(path.join(mcDir, 'dest', 'a (1).txt')) &&
        fs.existsSync(path.join(mcDir, 'dest', 'nested', 'b.txt')));

      // Block path traversal on copy
      const travRes = await postJson(mcFullSrv.port, '/api/copy', { items: ['../secret.txt'], toDir: 'dest' });
      check('POST /api/copy blocks path traversal', travRes.status === 400 || travRes.status === 403);

      // Move folder into itself -> blocked
      const selfRes = await postJson(mcFullSrv.port, '/api/move', { items: ['src'], toDir: 'src/nested' });
      check('POST /api/move blocks moving folder into itself', selfRes.status === 400);

      // Move file across subfolder with auto-rename
      const mvRes = await postJson(mcFullSrv.port, '/api/move', { items: ['src/a.txt'], toDir: 'dest', conflict: 'rename' });
      const mvJson = JSON.parse(mvRes.buf.toString('utf8'));
      check('POST /api/move moves file across subfolder with auto-rename',
        mvRes.status === 200 &&
        mvJson.ok === true &&
        mvJson.moved.length === 1 &&
        !fs.existsSync(path.join(mcDir, 'src', 'a.txt')) &&
        fs.existsSync(path.join(mcDir, 'dest', 'a (2).txt')));

      // Quick Clipboard Sync tests
      const clipEmpty = await req(mcFullSrv.port, '/api/clipboard');
      const clipEmptyJson = JSON.parse(clipEmpty.buf.toString('utf8'));
      check('GET /api/clipboard returns empty initially',
        clipEmpty.status === 200 && clipEmptyJson.ok === true && clipEmptyJson.latest === null && Array.isArray(clipEmptyJson.items) && clipEmptyJson.items.length === 0);

      const clipBad = await postJson(mcFullSrv.port, '/api/clipboard', { text: '   ', sender: 'phone' });
      check('POST /api/clipboard rejects empty text (400)', clipBad.status === 400);

      const clipTooBig = await postJson(mcFullSrv.port, '/api/clipboard', { text: 'x'.repeat(70000), sender: 'phone' });
      check('POST /api/clipboard rejects oversize text (413)', clipTooBig.status === 413);

      const clipPost1 = await postJson(mcFullSrv.port, '/api/clipboard', { text: 'hello from phone', sender: 'OPPO' });
      const clipPost1Json = JSON.parse(clipPost1.buf.toString('utf8'));
      const clipPost2 = await postJson(mcFullSrv.port, '/api/clipboard', { text: 'https://example.com', sender: 'PC' });
      const clipPost2Json = JSON.parse(clipPost2.buf.toString('utf8'));
      const clipDup = await postJson(mcFullSrv.port, '/api/clipboard', { text: 'https://example.com', sender: 'PC' });
      const clipDupJson = JSON.parse(clipDup.buf.toString('utf8'));
      check('POST /api/clipboard stores, orders latest-first, and deduplicates consecutive identical text',
        clipPost1.status === 200 &&
        clipPost1Json.item.sender === 'OPPO' &&
        clipPost2.status === 200 &&
        clipPost2Json.items.length === 2 &&
        clipPost2Json.items[0].text === 'https://example.com' &&
        clipDup.status === 200 &&
        clipDupJson.items.length === 2);

      const clipDel = await req(mcFullSrv.port, `/api/clipboard?id=${encodeURIComponent(clipPost2Json.item.id)}`, { method: 'DELETE' });
      const clipDelJson = JSON.parse(clipDel.buf.toString('utf8'));
      check('DELETE /api/clipboard?id=... removes only target item',
        clipDel.status === 200 &&
        clipDelJson.ok === true &&
        clipDelJson.deleted === true &&
        clipDelJson.items.length === 1 &&
        clipDelJson.items[0].text === 'hello from phone');

      const clipClear = await postJson(mcFullSrv.port, '/api/clipboard/clear', {});
      const clipClearJson = JSON.parse(clipClear.buf.toString('utf8'));
      check('POST /api/clipboard/clear empties clipboard history',
        clipClear.status === 200 &&
        clipClearJson.ok === true &&
        clipClearJson.cleared === 1 &&
        clipClearJson.items.length === 0 &&
        clipClearJson.latest === null);

      // Remote Keyboard long-poll tests
      const kbInit = await req(mcFullSrv.port, '/api/keyboard/poll?since=-1&waitMs=0');
      const kbInitJson = JSON.parse(kbInit.buf.toString('utf8'));
      check('GET /api/keyboard/poll?since=-1 returns latestSeq and empty events',
        kbInit.status === 200 && kbInitJson.ok === true && Array.isArray(kbInitJson.events) && kbInitJson.events.length === 0);

      const kbBadKey = await postJson(mcFullSrv.port, '/api/keyboard/send', { type: 'key', key: 'invalid_key' });
      const kbBadText = await postJson(mcFullSrv.port, '/api/keyboard/send', { type: 'text', text: '' });
      check('POST /api/keyboard/send rejects invalid key or empty text (400)',
        kbBadKey.status === 400 && kbBadText.status === 400);

      const pollPromise = req(mcFullSrv.port, `/api/keyboard/poll?since=${kbInitJson.latestSeq}&waitMs=3000`);
      await new Promise((r) => setTimeout(r, 80));
      const kbSend = await postJson(mcFullSrv.port, '/api/keyboard/send', { type: 'text', text: 'สวัสดี', pressEnter: true });
      const kbPoll = await pollPromise;
      const kbPollJson = JSON.parse(kbPoll.buf.toString('utf8'));
      check('POST /api/keyboard/send wakes long-poll and queues text + enter key',
        kbSend.status === 200 &&
        kbPoll.status === 200 &&
        kbPollJson.events.length === 2 &&
        kbPollJson.events[0].type === 'text' &&
        kbPollJson.events[0].text === 'สวัสดี' &&
        kbPollJson.events[1].type === 'key' &&
        kbPollJson.events[1].key === 'enter');

      // Per-device targeting tests (Keyboard + Clipboard)
      await req(mcFullSrv.port, '/api/keyboard/poll?since=-1&waitMs=0&device=PhoneA');
      await req(mcFullSrv.port, '/api/keyboard/poll?since=-1&waitMs=0&device=PhoneB');
      const kbTargetsRes = await req(mcFullSrv.port, '/api/keyboard/targets');
      const kbTargetsJson = JSON.parse(kbTargetsRes.buf.toString('utf8'));
      const kbSeqStart = kbPollJson.latestSeq;
      await postJson(mcFullSrv.port, '/api/keyboard/send', { type: 'text', text: 'onlyA', target: 'PhoneA' });
      const pollA = JSON.parse((await req(mcFullSrv.port, `/api/keyboard/poll?since=${kbSeqStart}&waitMs=0&device=PhoneA`)).buf.toString('utf8'));
      const pollB = JSON.parse((await req(mcFullSrv.port, `/api/keyboard/poll?since=${kbSeqStart}&waitMs=0&device=PhoneB`)).buf.toString('utf8'));
      check('Keyboard target routing delivers only to target device and tracks active devices',
        kbTargetsRes.status === 200 &&
        kbTargetsJson.activeDevices.includes('PhoneA') &&
        kbTargetsJson.activeDevices.includes('PhoneB') &&
        pollA.events.length === 1 && pollA.events[0].text === 'onlyA' &&
        pollB.events.length === 0);

      // Explicit keyboard presence ON/OFF tests
      const presOn = await postJson(mcFullSrv.port, '/api/keyboard/presence', { device: 'PhoneC', enabled: true });
      const targetsOn = JSON.parse((await req(mcFullSrv.port, '/api/keyboard/targets')).buf.toString('utf8'));
      const presOff = await postJson(mcFullSrv.port, '/api/keyboard/presence', { device: 'PhoneC', enabled: false });
      const targetsOff = JSON.parse((await req(mcFullSrv.port, '/api/keyboard/targets')).buf.toString('utf8'));
      check('POST /api/keyboard/presence adds and removes device in targets',
        presOn.status === 200 &&
        targetsOn.activeDevices.includes('PhoneC') &&
        presOff.status === 200 &&
        !targetsOff.activeDevices.includes('PhoneC'));

      // Explicit chat 'send' key action test
      const sendKeyStart = JSON.parse((await req(mcFullSrv.port, '/api/keyboard/poll?since=-1&waitMs=0')).buf.toString('utf8')).latestSeq;
      const sendKeyRes = await postJson(mcFullSrv.port, '/api/keyboard/send', { type: 'key', key: 'send' });
      const sendKeyPoll = JSON.parse((await req(mcFullSrv.port, `/api/keyboard/poll?since=${sendKeyStart}&waitMs=0`)).buf.toString('utf8'));
      check('POST /api/keyboard/send accepts and delivers key=send',
        sendKeyRes.status === 200 &&
        sendKeyPoll.events.length === 1 &&
        sendKeyPoll.events[0].type === 'key' &&
        sendKeyPoll.events[0].key === 'send');

      await postJson(mcFullSrv.port, '/api/clipboard', { text: 'for-all', sender: 'PC', target: '' });
      await postJson(mcFullSrv.port, '/api/clipboard', { text: 'secret-A', sender: 'PC', target: 'PhoneA' });
      const clipA = JSON.parse((await req(mcFullSrv.port, '/api/clipboard?device=PhoneA')).buf.toString('utf8'));
      const clipB = JSON.parse((await req(mcFullSrv.port, '/api/clipboard?device=PhoneB')).buf.toString('utf8'));
      check('Clipboard target filtering shows targeted note only to recipient device plus broadcasts',
        clipA.items.some((i) => i.text === 'secret-A') &&
        clipA.items.some((i) => i.text === 'for-all') &&
        !clipB.items.some((i) => i.text === 'secret-A') &&
        clipB.items.some((i) => i.text === 'for-all'));

      // Device alias resolution tests (deviceKey -> trusted device label)
      const redmiKey = '292707c06c0000000000000000000000000000000000000000000000009f87eb';
      const aliasSrv = await createFileShareServer({
        port: 0,
        shareDir: mcDir,
        inboxDir: mcDir,
        accessMode: 'full',
        resolveDeviceLabel: (k, fallback) => (k === redmiKey ? 'redmi14c' : fallback)
      });
      try {
        const fromPhone = JSON.parse(
          (await postJson(aliasSrv.port, '/api/clipboard', {
            text: 'from-phone',
            sender: '2409BRN2CA',
            deviceKey: redmiKey
          })).buf.toString('utf8')
        );
        await postJson(aliasSrv.port, '/api/clipboard', {
          text: 'for-redmi',
          sender: 'PC',
          target: 'redmi14c'
        });
        const clipRedmi = JSON.parse(
          (await req(aliasSrv.port, `/api/clipboard?device=2409BRN2CA&deviceKey=${redmiKey}`)).buf.toString('utf8')
        );
        const clipOther = JSON.parse(
          (await req(aliasSrv.port, '/api/clipboard?device=Realme5')).buf.toString('utf8')
        );
        await postJson(aliasSrv.port, '/api/keyboard/presence', {
          device: '2409BRN2CA',
          deviceKey: redmiKey,
          enabled: true
        });
        const kbAliasTargets = JSON.parse(
          (await req(aliasSrv.port, '/api/keyboard/targets')).buf.toString('utf8')
        );
        const kbAliasInit = JSON.parse(
          (await req(aliasSrv.port, `/api/keyboard/poll?since=-1&waitMs=0&device=2409BRN2CA&deviceKey=${redmiKey}`)).buf.toString('utf8')
        );
        await postJson(aliasSrv.port, '/api/keyboard/send', {
          type: 'text',
          text: 'hello-redmi',
          target: 'redmi14c'
        });
        const kbAliasPoll = JSON.parse(
          (await req(aliasSrv.port, `/api/keyboard/poll?since=${kbAliasInit.latestSeq}&waitMs=0&device=2409BRN2CA&deviceKey=${redmiKey}`)).buf.toString('utf8')
        );
        check('Device alias resolution maps deviceKey to trusted label for clipboard and keyboard',
          fromPhone.item && fromPhone.item.sender === 'redmi14c' &&
          clipRedmi.items.some((i) => i.text === 'for-redmi') &&
          !clipOther.items.some((i) => i.text === 'for-redmi') &&
          kbAliasTargets.activeDevices.includes('redmi14c') &&
          kbAliasPoll.events.length === 1 && kbAliasPoll.events[0].text === 'hello-redmi');
      } finally {
        await aliasSrv.close();
      }
    } finally {
      await mcFullSrv.close();
      await mcRoSrv.close();
      await mcUpSrv.close();
    }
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
