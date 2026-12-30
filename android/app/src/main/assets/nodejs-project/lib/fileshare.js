'use strict';

/**
 * Two-way P2P File Share server (loopback-only 127.0.0.1).
 *  - Read side  : browse subfolders, stream files (SHA-256 + .apk warning),
 *                 and download folders as .zip (stored PKZIP + CRC-32, zero deps).
 *  - Write side : optional Upload Inbox supporting multi-file & relative paths,
 *                 per-file/per-day quotas, symlink/traversal guard, atomic rename.
 */

const crypto = require('node:crypto');
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const http = require('node:http');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');
const { handleWebDavOptionsRoot, handleWebDavPropfindRoot, handleWebDavRequest } = require('./webdav');
const { sanitizeLanDirectPayload } = require('./lan-direct');
const { createIgnoreMatcher } = require('./ignore');

const DEFAULT_MAX_FILE_BYTES = 4096 * 1024 * 1024;
const DEFAULT_DAILY_QUOTA_BYTES = 20480 * 1024 * 1024;

// Precomputed CRC-32 table for standard PKZIP headers
const CRC_TABLE = (() => {
  const t = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    let c = i;
    for (let k = 0; k < 8; k++) c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
    t[i] = c >>> 0;
  }
  return t;
})();

function createCrc32() {
  let c = 0xffffffff;
  return {
    update(buf) {
      for (let i = 0; i < buf.length; i++) {
        c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
      }
      return this;
    },
    digest() {
      return (c ^ 0xffffffff) >>> 0;
    }
  };
}

function crc32(buf) {
  return createCrc32().update(buf).digest();
}

function sanitizeFilename(name) {
  const base = path.basename(String(name || '').trim());
  const cleaned = base
    .replace(/[\x00-\x1f<>:"/\\|?*]/g, '_')
    .replace(/^\.+/, '')
    .trim();
  if (!cleaned || cleaned === '.' || cleaned === '..') {
    throw new Error('invalid filename');
  }
  return cleaned.slice(0, 180);
}

function formatContentDisposition(filename) {
  const raw = String(filename || 'download').replace(/[\r\n]/g, ' ').trim() || 'download';
  const asciiFallback = raw
    .replace(/[^\x20-\x7e]/g, '_')
    .replace(/["\\]/g, '_')
    .replace(/^_+(?=\.)/, 'download') || 'download';
  const encodedUtf8 = encodeURIComponent(raw)
    .replace(/['()*]/g, (c) => '%' + c.charCodeAt(0).toString(16).toUpperCase());
  return `attachment; filename="${asciiFallback}"; filename*=UTF-8''${encodedUtf8}`;
}

function sanitizeRelativePath(relInput) {
  const parts = String(relInput || '').replace(/\\/g, '/').split('/').filter(Boolean);
  if (parts.length === 0) throw new Error('invalid filename');
  const clean = [];
  for (const seg of parts) {
    if (seg === '.' || seg === '..') throw new Error('invalid path segment');
    clean.push(sanitizeFilename(seg));
  }
  return clean.join('/');
}

function resolveInRoot(rootReal, inputRel) {
  const rel = String(inputRel == null ? '' : inputRel).replace(/^[/\\]+/, '');
  const candidate = path.resolve(rootReal, rel);
  if (candidate !== rootReal && !candidate.startsWith(rootReal + path.sep)) {
    const err = new Error('path escapes shared root');
    err.code = 'E_PATH_OUTSIDE';
    throw err;
  }

  let probe = candidate;
  const missing = [];
  while (!fs.existsSync(probe)) {
    missing.push(path.basename(probe));
    const parent = path.dirname(probe);
    if (parent === probe) break;
    probe = parent;
  }

  const realProbe = fs.realpathSync(probe);
  if (realProbe !== rootReal && !realProbe.startsWith(rootReal + path.sep)) {
    const err = new Error('path resolves outside shared root via symlink');
    err.code = 'E_PATH_OUTSIDE';
    throw err;
  }

  return missing.length ? path.join(realProbe, ...missing.reverse()) : realProbe;
}

function isSubPath(parentPath, childPath) {
  const norm = (p) => {
    const resolved = path.resolve(p).replace(/[\\/]+$/, '');
    return process.platform === 'win32' ? resolved.toLowerCase() : resolved;
  };
  const p = norm(parentPath);
  const c = norm(childPath);
  if (c === p) return true;
  const sep = process.platform === 'win32' ? path.sep.toLowerCase() : path.sep;
  return c.startsWith(p + sep);
}

function resolveUniqueTargetPath(dirPath, baseName) {
  const initial = path.join(dirPath, baseName);
  if (!fs.existsSync(initial)) return initial;
  const dot = baseName.lastIndexOf('.');
  const stem = dot > 0 ? baseName.slice(0, dot) : baseName;
  const ext = dot > 0 ? baseName.slice(dot) : '';
  for (let i = 1; i <= 500; i++) {
    const candidate = path.join(dirPath, `${stem} (${i})${ext}`);
    if (!fs.existsSync(candidate)) return candidate;
  }
  return path.join(dirPath, `${stem}_${Date.now()}${ext}`);
}

function isApkBuffer(buf, filename) {
  return /\.apk$/i.test(filename || '');
}

function sha256File(filePath) {
  return new Promise((resolve, reject) => {
    const hash = crypto.createHash('sha256');
    const rs = fs.createReadStream(filePath);
    rs.on('data', (c) => hash.update(c));
    rs.on('end', () => resolve(hash.digest('hex')));
    rs.on('error', reject);
  });
}

function collectFilesRecursive(dirReal, prefix = '', isIgnored = null) {
  const out = [];
  for (const entry of fs.readdirSync(dirReal, { withFileTypes: true })) {
    if (isIgnored ? isIgnored(entry.name) : (entry.name.startsWith('.tmp-') || entry.name.startsWith('.part-'))) continue;
    const full = path.join(dirReal, entry.name);
    let st;
    try { st = fs.lstatSync(full); } catch { continue; }
    if (st.isSymbolicLink()) continue;
    const rel = prefix ? `${prefix}/${entry.name}` : entry.name;
    if (st.isDirectory()) {
      out.push(...collectFilesRecursive(full, rel, isIgnored));
    } else if (st.isFile()) {
      out.push({ full, rel, size: st.size });
    }
  }
  return out;
}

function writeStreamChunk(writable, buf) {
  if (writable.writableEnded || writable.destroyed) {
    return Promise.reject(new Error('stream closed'));
  }
  if (writable.write(buf)) return Promise.resolve();
  return new Promise((resolve, reject) => {
    const onDrain = () => { cleanup(); resolve(); };
    const onError = (err) => { cleanup(); reject(err); };
    const onClose = () => { cleanup(); reject(new Error('stream closed')); };
    const cleanup = () => {
      writable.off('drain', onDrain);
      writable.off('error', onError);
      writable.off('close', onClose);
    };
    writable.once('drain', onDrain);
    writable.once('error', onError);
    writable.once('close', onClose);
  });
}

async function streamStoredZip(files, writable) {
  const entries = [];
  let offset = 0;

  for (const f of files) {
    const nameBuf = Buffer.from(f.rel, 'utf8');
    const localHeaderOffset = offset;

    const local = Buffer.allocUnsafe(30 + nameBuf.length);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);
    local.writeUInt16LE(0x0800 | 0x0008, 6); // UTF-8 + Data Descriptor
    local.writeUInt16LE(0, 8);               // store (method 0)
    local.writeUInt16LE(0, 10);
    local.writeUInt16LE(0, 12);
    local.writeUInt32LE(0, 14);              // crc32 in data descriptor
    local.writeUInt32LE(0, 18);              // compSize in data descriptor
    local.writeUInt32LE(0, 22);              // uncompSize in data descriptor
    local.writeUInt16LE(nameBuf.length, 26);
    local.writeUInt16LE(0, 28);
    nameBuf.copy(local, 30);

    await writeStreamChunk(writable, local);
    offset += local.length;

    const hasher = createCrc32();
    let byteLength = 0;
    const rs = fs.createReadStream(f.full);
    try {
      for await (const chunk of rs) {
        hasher.update(chunk);
        byteLength += chunk.length;
        await writeStreamChunk(writable, chunk);
      }
    } finally {
      rs.destroy();
    }

    const crc = hasher.digest();
    offset += byteLength;

    const desc = Buffer.allocUnsafe(16);
    desc.writeUInt32LE(0x08074b50, 0);
    desc.writeUInt32LE(crc, 4);
    desc.writeUInt32LE(byteLength, 8);
    desc.writeUInt32LE(byteLength, 12);
    await writeStreamChunk(writable, desc);
    offset += desc.length;

    entries.push({ nameBuf, crc, size: byteLength, localHeaderOffset });
  }

  const centralOffset = offset;
  let centralSize = 0;
  for (const ent of entries) {
    const central = Buffer.allocUnsafe(46 + ent.nameBuf.length);
    central.writeUInt32LE(0x02014b50, 0);
    central.writeUInt16LE(20, 4);
    central.writeUInt16LE(20, 6);
    central.writeUInt16LE(0x0800 | 0x0008, 8);
    central.writeUInt16LE(0, 10);
    central.writeUInt16LE(0, 12);
    central.writeUInt16LE(0, 14);
    central.writeUInt32LE(ent.crc, 16);
    central.writeUInt32LE(ent.size, 20);
    central.writeUInt32LE(ent.size, 24);
    central.writeUInt16LE(ent.nameBuf.length, 28);
    central.writeUInt16LE(0, 30);
    central.writeUInt16LE(0, 32);
    central.writeUInt16LE(0, 34);
    central.writeUInt16LE(0, 36);
    central.writeUInt32LE(0, 38);
    central.writeUInt32LE(ent.localHeaderOffset, 42);
    ent.nameBuf.copy(central, 46);
    await writeStreamChunk(writable, central);
    centralSize += central.length;
    offset += central.length;
  }

  const eocd = Buffer.allocUnsafe(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(0, 4);
  eocd.writeUInt16LE(0, 6);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(centralSize, 12);
  eocd.writeUInt32LE(centralOffset, 16);
  eocd.writeUInt16LE(0, 20);
  await writeStreamChunk(writable, eocd);
  offset += eocd.length;

  return offset;
}

const SHARE_HTML = `<!doctype html>
<html lang="en"><head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>p2pbeam File Share</title>
<link rel="icon" type="image/svg+xml" href="data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 32 32'%3E%3Cdefs%3E%3ClinearGradient id='bg' x1='0' y1='0' x2='1' y2='1'%3E%3Cstop offset='0' stop-color='%23181e29'/%3E%3Cstop offset='1' stop-color='%230e121a'/%3E%3C/linearGradient%3E%3ClinearGradient id='bm' x1='0' y1='0' x2='1' y2='0'%3E%3Cstop offset='0' stop-color='%2338bdf8'/%3E%3Cstop offset='0.5' stop-color='%232ee6c5'/%3E%3Cstop offset='1' stop-color='%2312e088'/%3E%3C/linearGradient%3E%3C/defs%3E%3Crect width='32' height='32' rx='8' fill='url(%23bg)'/%3E%3Cpath d='M16 4.5L26 10.2V21.8L16 27.5L6 21.8V10.2Z' fill='none' stroke='%23ffffff' stroke-opacity='0.1' stroke-width='0.6'/%3E%3Crect x='12' y='14.6' width='8' height='2.8' fill='url(%23bm)'/%3E%3Ccircle cx='9.5' cy='16' r='5' fill='%2338bdf8'/%3E%3Ccircle cx='9.5' cy='16' r='3.5' fill='%23121926'/%3E%3Ccircle cx='9.5' cy='16' r='2.3' fill='%23ffffff'/%3E%3Ccircle cx='22.5' cy='16' r='5' fill='%2312e088'/%3E%3Ccircle cx='22.5' cy='16' r='3.5' fill='%23111c21'/%3E%3Ccircle cx='22.5' cy='16' r='2.3' fill='%23ffffff'/%3E%3C/svg%3E">
<style>
:root{color-scheme:dark;--bg:#090d16;--card:#11192b;--line:#1f2b45;--fg:#e8eefc;--muted:#8b9dc3;--ok:#22c55e;--warn:#f59e0b;--accent:#2563eb}
*{box-sizing:border-box}
body{margin:0;font:15px/1.45 system-ui,-apple-system,Segoe UI,Roboto,sans-serif;background:var(--bg);color:var(--fg);padding:1rem;max-width:860px;margin-inline:auto}
.card{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:1rem;margin-bottom:1rem}
.row{display:flex;align-items:center;justify-content:space-between;gap:.6rem;padding:.5rem 0;border-bottom:1px solid var(--line)}
.row>div:first-child{min-width:0;flex:1;overflow-wrap:anywhere}
.row:last-child{border-bottom:0}
button,.btn{font:inherit;background:var(--accent);color:#fff;border:0;border-radius:9px;padding:.42rem .8rem;text-decoration:none;cursor:pointer;display:inline-flex;align-items:center;gap:.38rem;flex-shrink:0}
button.ghost,.btn.ghost{background:#24324d}
.btn-up{background:#0284c7;color:#fff;font-weight:600}
.btn-dl{background:#16a34a;color:#fff;font-weight:600}
.ic{width:15px;height:15px;flex-shrink:0;fill:currentColor}
.log-badge{display:inline-flex;align-items:center;justify-content:center;width:22px;height:22px;border-radius:999px;vertical-align:middle;margin-right:.4rem;color:#fff}
.log-badge.up{background:#0ea5e9}
.log-badge.dl{background:#16a34a}
.pill{display:inline-block;padding:.1rem .45rem;border-radius:999px;font-size:.75rem;background:rgba(245,158,11,.18);color:var(--warn)}
.muted{color:var(--muted);font-size:.85rem}
.actions{display:flex;gap:.45rem;flex-wrap:wrap;align-items:center}
.drop-zone{border:1.5px dashed #2e4066;border-radius:11px;padding:.75rem;margin-top:.55rem;text-align:center;color:var(--muted);transition:border-color .15s,background .15s}
.drop-zone.dragover{border-color:#38bdf8;background:rgba(56,189,248,.1);color:var(--fg)}
.sel-bar{display:flex;justify-content:space-between;align-items:center;gap:.6rem;flex-wrap:wrap;background:#162238;border:1px solid #2b3f66;border-radius:11px;padding:.55rem .75rem;margin-bottom:.65rem}
.sel-check{width:17px;height:17px;accent-color:#38bdf8;cursor:pointer;flex-shrink:0;margin:0}
.btn-danger{background:#991b1b;color:#fff;font-weight:600}
</style></head><body>
<h2 style="display:flex;align-items:center;gap:.55rem;flex-wrap:wrap"><svg viewBox="0 0 36 36" width="28" height="28" style="border-radius:8px;border:1px solid #24324d;flex-shrink:0" aria-hidden="true" xmlns="http://www.w3.org/2000/svg"><defs><linearGradient id="p2pb-bg" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="#181e29"/><stop offset="1" stop-color="#0e121a"/></linearGradient><radialGradient id="p2pb-ga" cx="11" cy="18" r="9" gradientUnits="userSpaceOnUse"><stop offset="0" stop-color="#38bdf8" stop-opacity="0.42"/><stop offset="1" stop-color="#38bdf8" stop-opacity="0"/></radialGradient><radialGradient id="p2pb-gb" cx="25" cy="18" r="9" gradientUnits="userSpaceOnUse"><stop offset="0" stop-color="#12e088" stop-opacity="0.42"/><stop offset="1" stop-color="#12e088" stop-opacity="0"/></radialGradient><linearGradient id="p2pb-bm" x1="14" y1="18" x2="22" y2="18" gradientUnits="userSpaceOnUse"><stop offset="0" stop-color="#38bdf8"/><stop offset="0.5" stop-color="#2ee6c5"/><stop offset="1" stop-color="#12e088"/></linearGradient></defs><rect width="36" height="36" rx="9" fill="url(#p2pb-bg)"/><path d="M18 5L29 11.4V24.6L18 31L7 24.6V11.4Z M18 10L24.9 14V22L18 26L11.1 22V14Z M18 5V31 M7 11.4L29 24.6 M29 11.4L7 24.6" fill="none" stroke="#ffffff" stroke-opacity="0.09" stroke-width="0.65"/><circle cx="11" cy="18" r="9" fill="url(#p2pb-ga)"/><circle cx="25" cy="18" r="9" fill="url(#p2pb-gb)"/><rect x="14" y="16.6" width="8" height="2.8" fill="url(#p2pb-bm)"/><circle cx="11" cy="18" r="5.4" fill="#38bdf8"/><circle cx="11" cy="18" r="3.7" fill="#121926"/><circle cx="11" cy="18" r="2.4" fill="#ffffff"/><circle cx="25" cy="18" r="5.4" fill="#12e088"/><circle cx="25" cy="18" r="3.7" fill="#111c21"/><circle cx="25" cy="18" r="2.4" fill="#ffffff"/></svg><span>p2pbeam File Share</span><span class="pill" style="background:#1b2a44;color:#93c5fd">WebDAV /dav/</span></h2>
<div id="inbox-card" class="card" style="display:none">
  <h3 style="margin:0 0 .5rem">Upload to Shared Folder</h3>
  <div id="up-target" class="muted" style="margin-bottom:.5rem;display:none"></div>
  <div class="actions">
    <input id="up-file" type="file" multiple>
    <button id="up-btn" class="btn-up"><svg class="ic" viewBox="0 0 24 24"><path d="M12 3l6 6.5h-3.8V15H9.8V9.5H6L12 3zM4 15.5h2V18h12v-2.5h2V20H4v-4.5z"/></svg>Send Files</button>
  </div>
  <div id="up-folder-wrap" class="actions" style="margin-top:.45rem">
    <label class="muted">Folder: <input id="up-folder" type="file" webkitdirectory multiple></label>
  </div>
  <div id="drop-zone" class="drop-zone">Drag &amp; drop files or folders here</div>
  <div id="up-progress-wrap" style="display:none;margin-top:.65rem">
    <div style="height:8px;background:#1f2b45;border-radius:999px;overflow:hidden">
      <div id="up-progress-bar" style="height:100%;width:0%;background:#0ea5e9;transition:width .12s"></div>
    </div>
  </div>
  <div id="up-msg" class="muted" style="margin-top:.45rem"></div>
</div>
<div class="card">
  <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:.5rem;gap:.5rem;flex-wrap:wrap">
    <div>
      <h3 style="margin:0">Shared Files</h3>
      <div id="cwd" class="muted">/</div>
    </div>
    <div class="actions">
      <button id="select-all-btn" class="ghost" style="display:none">Select All</button>
      <button id="up-dir" class="ghost" style="display:none">↑ Up</button>
      <a id="zip-dir" class="btn btn-dl" href="api/download-zip"><svg class="ic" viewBox="0 0 24 24"><path d="M9.8 3.5h4.4v6H18L12 16 6 9.5h3.8v-6zM4 15.5h2V18h12v-2.5h2V20H4v-4.5z"/></svg>Download .zip</a>
      <button id="refresh" class="ghost">Refresh</button>
      <button id="logs-btn" class="ghost">Logs</button>
    </div>
  </div>
  <div id="sel-bar" class="sel-bar" style="display:none">
    <div id="sel-count" style="font-weight:600">0 selected</div>
    <div class="actions">
      <button id="sel-zip-btn" class="btn-dl">Download Selected (.zip)</button>
      <button id="sel-del-btn" class="btn-danger" style="display:none">Delete Selected</button>
      <button id="sel-clear-btn" class="ghost">Clear</button>
    </div>
  </div>
  <div id="list" class="muted">Loading…</div>
</div>
<div id="logs-card" class="card" style="display:none">
  <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:.5rem">
    <h3 style="margin:0">Transfer Logs</h3>
    <button id="logs-close" class="ghost">Close</button>
  </div>
  <div id="logs-list" class="muted">No transfers yet.</div>
</div>
<script>
'use strict';
let currentPath = '';
let lastShareGen = 0;
let currentAccessMode = 'readonly';
let visibleRels = [];
const selectedRels = new Set();
const SVG_UP = '<svg class="ic" viewBox="0 0 24 24"><path d="M12 3l6 6.5h-3.8V15H9.8V9.5H6L12 3zM4 15.5h2V18h12v-2.5h2V20H4v-4.5z"/></svg>';
const SVG_DL = '<svg class="ic" viewBox="0 0 24 24"><path d="M9.8 3.5h4.4v6H18L12 16 6 9.5h3.8v-6zM4 15.5h2V18h12v-2.5h2V20H4v-4.5z"/></svg>';
function fmtSize(n){if(n<1024)return n+' B';if(n<1048576)return (n/1024).toFixed(1)+' KB';return (n/1048576).toFixed(1)+' MB';}
function joinRel(a,b){return a ? (a + '/' + b) : b;}

function updateSelectionUi() {
  const bar = document.getElementById('sel-bar');
  const countEl = document.getElementById('sel-count');
  const delBtn = document.getElementById('sel-del-btn');
  const selAllBtn = document.getElementById('select-all-btn');
  const count = selectedRels.size;
  if (selAllBtn) {
    selAllBtn.style.display = visibleRels.length > 0 ? 'inline-flex' : 'none';
    const allSelected = visibleRels.length > 0 && visibleRels.every((r) => selectedRels.has(r));
    selAllBtn.textContent = allSelected ? 'Clear All' : 'Select All';
  }
  if (!bar || !countEl) return;
  if (count <= 0) {
    bar.style.display = 'none';
    return;
  }
  bar.style.display = 'flex';
  countEl.textContent = count + ' selected';
  if (delBtn) {
    delBtn.style.display = currentAccessMode === 'full' ? 'inline-flex' : 'none';
  }
}

function toggleSelectRel(rel, checked) {
  if (checked) selectedRels.add(rel);
  else selectedRels.delete(rel);
  updateSelectionUi();
}

async function downloadSelectedZip() {
  const items = Array.from(selectedRels);
  if (!items.length) return;
  const msg = document.getElementById('up-msg');
  try {
    const res = await fetch('api/download-zip', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ items })
    });
    if (!res.ok) {
      let errMsg = 'HTTP ' + res.status;
      try {
        const errJson = await res.json();
        if (errJson && errJson.error) errMsg = errJson.error;
      } catch {}
      if (msg) msg.textContent = 'ZIP download error: ' + errMsg;
      return;
    }
    const blob = await res.blob();
    const disp = res.headers.get('content-disposition') || '';
    const m = disp.match(/filename\*=UTF-8''([^;]+)/i) || disp.match(/filename="?([^";]+)"?/i);
    let fname = 'selected-files.zip';
    if (m && m[1]) {
      try { fname = decodeURIComponent(m[1]); } catch { fname = m[1]; }
    }
    const blobUrl = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = blobUrl;
    a.download = fname;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(blobUrl), 1500);
  } catch (e) {
    if (msg) msg.textContent = 'ZIP download error: ' + e.message;
  }
}

async function deleteSelectedItems() {
  if (currentAccessMode !== 'full') return;
  const items = Array.from(selectedRels);
  if (!items.length) return;
  if (!window.confirm('Delete ' + items.length + ' selected item(s)?')) return;
  const msg = document.getElementById('up-msg');
  let okCount = 0;
  const failures = [];
  for (const rel of items) {
    try {
      const res = await fetch('api/delete', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ path: rel })
      });
      const data = await res.json().catch(() => ({}));
      if (res.ok && data.ok) {
        okCount += 1;
        selectedRels.delete(rel);
      } else {
        failures.push(rel + ' (' + (data.error || ('HTTP ' + res.status)) + ')');
      }
    } catch (e) {
      failures.push(rel + ' (' + e.message + ')');
    }
  }
  if (msg) {
    msg.textContent = failures.length
      ? ('Deleted ' + okCount + '/' + items.length + '; failed: ' + failures.join(', '))
      : ('Deleted ' + okCount + ' item(s).');
  }
  await load();
}

async function load(){
  const res = await fetch('api/list?path=' + encodeURIComponent(currentPath));
  if (res.status === 404 && currentPath) { currentPath = ''; selectedRels.clear(); return load(); }
  const d = await res.json();
  if (d.shareGeneration && lastShareGen && d.shareGeneration !== lastShareGen && currentPath) {
    lastShareGen = d.shareGeneration;
    currentPath = '';
    selectedRels.clear();
    return load();
  }
  if (d.shareGeneration) lastShareGen = d.shareGeneration;
  currentAccessMode = d.accessMode || (d.inboxEnabled ? 'upload' : 'readonly');
  document.getElementById('inbox-card').style.display = d.inboxEnabled ? 'block' : 'none';
  const upTarget = document.getElementById('up-target');
  if (upTarget) {
    upTarget.style.display = currentPath ? 'block' : 'none';
    upTarget.textContent = currentPath ? ('Folder: /' + currentPath) : '';
  }
  document.getElementById('cwd').textContent = (d.shareLabel ? d.shareLabel + ' ' : '') + '/' + (currentPath || '');
  document.getElementById('up-dir').style.display = currentPath ? 'inline-block' : 'none';
  document.getElementById('zip-dir').href = 'api/download-zip?path=' + encodeURIComponent(currentPath);

  const wrap = document.getElementById('list');
  const sorted = [...d.entries].sort((a,b) => (a.type===b.type ? a.name.localeCompare(b.name) : a.type==='dir' ? -1 : 1));
  visibleRels = sorted.map((e) => joinRel(currentPath, e.name));
  const visibleSet = new Set(visibleRels);
  for (const r of Array.from(selectedRels)) {
    if (!visibleSet.has(r)) selectedRels.delete(r);
  }
  if (!sorted.length) {
    wrap.textContent = 'Folder is empty.';
    updateSelectionUi();
    return;
  }
  wrap.textContent = '';
  for (const e of sorted) {
    const row = document.createElement('div');
    row.className = 'row';
    const rel = joinRel(currentPath, e.name);
    const chk = document.createElement('input');
    chk.type = 'checkbox';
    chk.className = 'sel-check';
    chk.checked = selectedRels.has(rel);
    chk.setAttribute('aria-label', 'Select ' + e.name);
    chk.addEventListener('change', () => toggleSelectRel(rel, chk.checked));
    row.appendChild(chk);
    const left = document.createElement('div');
    const titleDiv = document.createElement('div');
    const titleB = document.createElement('b');
    const sub = document.createElement('div');
    sub.className = 'muted';
    if (e.type === 'dir') {
      titleB.textContent = '📁 ' + e.name;
      titleDiv.appendChild(titleB);
      sub.textContent = 'Folder';
      left.appendChild(titleDiv);
      left.appendChild(sub);
      const actions = document.createElement('div');
      actions.className = 'actions';
      const openBtn = document.createElement('button');
      openBtn.className = 'open-dir ghost';
      openBtn.textContent = 'Open';
      openBtn.addEventListener('click', () => { currentPath = rel; selectedRels.clear(); load(); });
      const zipLink = document.createElement('a');
      zipLink.className = 'btn btn-dl';
      zipLink.href = 'api/download-zip?path=' + encodeURIComponent(rel);
      zipLink.insertAdjacentHTML('beforeend', SVG_DL);
      zipLink.appendChild(document.createTextNode('.zip'));
      actions.appendChild(openBtn);
      actions.appendChild(zipLink);
      row.appendChild(left);
      row.appendChild(actions);
    } else {
      titleB.textContent = e.name;
      titleDiv.appendChild(titleB);
      if (e.isApk) {
        titleDiv.appendChild(document.createTextNode(' '));
        const pill = document.createElement('span');
        pill.className = 'pill';
        pill.textContent = 'APK — verify SHA-256 before install';
        titleDiv.appendChild(pill);
      }
      sub.textContent = fmtSize(e.size);
      left.appendChild(titleDiv);
      left.appendChild(sub);
      const dlLink = document.createElement('a');
      dlLink.className = 'btn btn-dl';
      dlLink.href = 'api/download?path=' + encodeURIComponent(rel);
      dlLink.insertAdjacentHTML('beforeend', SVG_DL);
      dlLink.appendChild(document.createTextNode('Download'));
      row.appendChild(left);
      row.appendChild(dlLink);
    }
    wrap.appendChild(row);
  }
  updateSelectionUi();
}

function sendChunkXhr(url, blob, onProg) {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open('POST', url);
    xhr.upload.onprogress = (ev) => {
      if (ev.lengthComputable) onProg(ev.loaded);
    };
    xhr.onload = () => {
      try {
        const r = JSON.parse(xhr.responseText);
        if (r.ok) resolve(r); else reject(new Error(r.error || ('HTTP ' + xhr.status)));
      } catch { reject(new Error('HTTP ' + xhr.status)); }
    };
    xhr.onerror = () => reject(new Error('network error'));
    xhr.send(blob);
  });
}

async function uploadOne(file, relName, onProg) {
  const CHUNK = 1024 * 1024;
  const CONCURRENCY = 3;
  const dirQ = currentPath ? ('&dir=' + encodeURIComponent(currentPath)) : '';
  const total = file.size || 0;
  if (total <= CHUNK) {
    return sendChunkXhr('api/upload?name=' + encodeURIComponent(relName) + dirQ, file, (loaded) => {
      const pct = total ? Math.min(100, Math.round((loaded * 100) / total)) : 100;
      onProg(pct, loaded, total);
    });
  }
  const uid = Array.from({ length: 16 }, () => Math.floor(Math.random() * 16).toString(16)).join('');
  const offsets = [];
  for (let off = 0; off < total; off += CHUNK) offsets.push(off);
  const inFlight = new Array(offsets.length).fill(0);
  let nextIdx = 0;
  let failed = null;

  function reportProgress() {
    const sum = inFlight.reduce((a, b) => a + b, 0);
    const cur = Math.min(total, sum);
    const pct = Math.min(99, Math.round((cur * 100) / total));
    onProg(pct, cur, total);
  }

  async function worker() {
    while (!failed) {
      const idx = nextIdx++;
      if (idx >= offsets.length) break;
      const offset = offsets[idx];
      const end = Math.min(total, offset + CHUNK);
      const slice = file.slice(offset, end);
      const url = 'api/upload?name=' + encodeURIComponent(relName) + dirQ + '&uploadId=' + uid + '&offset=' + offset + '&final=0';
      let err = null;
      for (let attempt = 0; attempt < 4; attempt++) {
        try {
          await sendChunkXhr(url, slice, (loaded) => {
            inFlight[idx] = Math.min(end - offset, loaded);
            reportProgress();
          });
          inFlight[idx] = end - offset;
          reportProgress();
          err = null;
          break;
        } catch (e) {
          inFlight[idx] = 0;
          err = e;
          await new Promise((r) => setTimeout(r, 350 * (attempt + 1)));
        }
      }
      if (err) { failed = err; break; }
    }
  }

  await Promise.all(Array.from({ length: Math.min(CONCURRENCY, offsets.length) }, () => worker()));
  if (failed) throw failed;
  const finalUrl = 'api/upload?name=' + encodeURIComponent(relName) + dirQ + '&uploadId=' + uid + '&offset=' + total + '&final=1';
  const res = await sendChunkXhr(finalUrl, new Blob([]), () => {});
  onProg(100, total, total);
  return res;
}

function readAllDirectoryEntries(dirReader) {
  return new Promise((resolve, reject) => {
    const all = [];
    function readNext() {
      dirReader.readEntries((batch) => {
        if (!batch || !batch.length) { resolve(all); return; }
        all.push(...batch);
        readNext();
      }, reject);
    }
    readNext();
  });
}

async function collectDroppedEntry(entry, prefix) {
  if (!entry) return [];
  const relName = prefix ? (prefix + '/' + entry.name) : entry.name;
  if (entry.isFile) {
    const file = await new Promise((resolve, reject) => entry.file(resolve, reject));
    return [{ file, relName }];
  }
  if (entry.isDirectory) {
    const children = await readAllDirectoryEntries(entry.createReader());
    const out = [];
    for (const child of children) {
      const nested = await collectDroppedEntry(child, relName);
      out.push(...nested);
    }
    return out;
  }
  return [];
}

async function extractDroppedItems(dataTransfer) {
  if (!dataTransfer) return [];
  const items = dataTransfer.items ? Array.from(dataTransfer.items) : [];
  const entries = [];
  let hasEntryApi = false;
  for (const item of items) {
    if (item && item.kind === 'file' && typeof item.webkitGetAsEntry === 'function') {
      hasEntryApi = true;
      const entry = item.webkitGetAsEntry();
      if (entry) entries.push(entry);
    }
  }
  if (hasEntryApi && entries.length) {
    const collected = [];
    for (const entry of entries) {
      const list = await collectDroppedEntry(entry, '');
      collected.push(...list);
    }
    return collected;
  }
  const files = dataTransfer.files ? Array.from(dataTransfer.files) : [];
  return files.map((f) => ({ file: f, relName: f.webkitRelativePath ? f.webkitRelativePath : f.name }));
}

async function uploadBatch(fileList) {
  const rawItems = Array.from(fileList || []);
  if (!rawItems.length) return;
  const items = rawItems.map((item) => {
    if (item && item.file) return { file: item.file, relName: item.relName || item.file.name };
    return { file: item, relName: item.webkitRelativePath ? item.webkitRelativePath : item.name };
  });
  const msg = document.getElementById('up-msg');
  const pWrap = document.getElementById('up-progress-wrap');
  const pBar = document.getElementById('up-progress-bar');
  if (pWrap) pWrap.style.display = 'block';
  if (pBar) pBar.style.width = '0%';
  let ok = 0;
  for (let i = 0; i < items.length; i++) {
    const f = items[i].file;
    const relName = items[i].relName;
    try {
      await uploadOne(f, relName, (pct, loaded, total) => {
        if (pBar) pBar.style.width = pct + '%';
        const mbInfo = total ? (' (' + fmtSize(loaded) + ' / ' + fmtSize(total) + ')') : (' (' + fmtSize(loaded) + ')');
        msg.textContent = 'Uploading ' + (i + 1) + '/' + items.length + ' — ' + pct + '%' + mbInfo + ' — ' + relName;
      });
      ok++;
    } catch (e) {
      msg.textContent = 'Error on ' + relName + ': ' + e.message;
      return;
    }
  }
  if (pBar) pBar.style.width = '100%';
  msg.textContent = 'Uploaded ' + ok + ' file(s) to /' + (currentPath || '') + '.';
  await load();
}

document.getElementById('refresh').addEventListener('click', load);
document.getElementById('select-all-btn').addEventListener('click', () => {
  if (!visibleRels.length) return;
  const allSelected = visibleRels.every((r) => selectedRels.has(r));
  if (allSelected) {
    for (const r of visibleRels) selectedRels.delete(r);
  } else {
    for (const r of visibleRels) selectedRels.add(r);
  }
  load();
});
document.getElementById('sel-zip-btn').addEventListener('click', downloadSelectedZip);
document.getElementById('sel-del-btn').addEventListener('click', deleteSelectedItems);
document.getElementById('sel-clear-btn').addEventListener('click', () => {
  selectedRels.clear();
  load();
});
document.getElementById('up-dir').addEventListener('click', () => {
  const parts = currentPath.split('/').filter(Boolean);
  parts.pop();
  currentPath = parts.join('/');
  selectedRels.clear();
  load();
});
document.getElementById('up-btn').addEventListener('click', () => uploadBatch(document.getElementById('up-file').files));
document.getElementById('up-folder').addEventListener('change', (ev) => uploadBatch(ev.target.files));
const inboxCard = document.getElementById('inbox-card');
const dropZone = document.getElementById('drop-zone');
let dragDepth = 0;
function setDragOver(on) {
  if (dropZone) dropZone.classList.toggle('dragover', Boolean(on));
}
if (inboxCard) {
  inboxCard.addEventListener('dragenter', (ev) => {
    ev.preventDefault();
    dragDepth += 1;
    setDragOver(true);
  });
  inboxCard.addEventListener('dragover', (ev) => {
    ev.preventDefault();
    if (ev.dataTransfer) ev.dataTransfer.dropEffect = 'copy';
    setDragOver(true);
  });
  inboxCard.addEventListener('dragleave', (ev) => {
    ev.preventDefault();
    dragDepth = Math.max(0, dragDepth - 1);
    if (dragDepth === 0) setDragOver(false);
  });
  inboxCard.addEventListener('drop', async (ev) => {
    ev.preventDefault();
    ev.stopPropagation();
    dragDepth = 0;
    setDragOver(false);
    const msg = document.getElementById('up-msg');
    try {
      if (msg) msg.textContent = 'Scanning dropped files…';
      const items = await extractDroppedItems(ev.dataTransfer);
      if (!items.length) {
        if (msg) msg.textContent = 'No files found in dropped item.';
        return;
      }
      await uploadBatch(items);
    } catch (e) {
      if (msg) msg.textContent = 'Drop error: ' + e.message;
    }
  });
}
document.getElementById('logs-btn').addEventListener('click', async () => {
  const card = document.getElementById('logs-card');
  const box = document.getElementById('logs-list');
  card.style.display = card.style.display === 'none' ? 'block' : 'none';
  if (card.style.display === 'none') return;
  try {
    const r = await (await fetch('api/logs')).json();
    if (!r.logs || !r.logs.length) { box.textContent = 'No transfers yet.'; return; }
    box.textContent = '';
    for (const x of r.logs.slice().reverse()) {
      const isUp = x.action === 'upload';
      const row = document.createElement('div');
      row.className = 'row';
      const left = document.createElement('div');
      const badge = document.createElement('span');
      badge.className = 'log-badge ' + (isUp ? 'up' : 'dl');
      badge.insertAdjacentHTML('beforeend', (isUp ? SVG_UP : SVG_DL).replace('class="ic"', 'style="width:13px;height:13px;fill:currentColor"'));
      const actB = document.createElement('b');
      actB.textContent = String(x.action || '').toUpperCase();
      left.appendChild(badge);
      left.appendChild(actB);
      left.appendChild(document.createTextNode(' ' + String(x.path || '')));
      const right = document.createElement('div');
      right.className = 'muted';
      right.textContent = fmtSize(x.size) + ' • ' + String(x.time || '').slice(11, 19);
      row.appendChild(left);
      row.appendChild(right);
      box.appendChild(row);
    }
  } catch (e) { box.textContent = e.message; }
});
document.getElementById('logs-close').addEventListener('click', () => {
  document.getElementById('logs-card').style.display = 'none';
});
if (/Android/i.test(navigator.userAgent)) {
  const fw = document.getElementById('up-folder-wrap');
  if (fw) fw.style.display = 'none';
}
load();
</script></body></html>`;

async function createFileShareServer(options = {}) {
  let accessMode = (options.accessMode === 'readonly' || options.accessMode === 'upload' || options.accessMode === 'full')
    ? options.accessMode
    : (options.inboxEnabled ? 'upload' : 'readonly');
  let inboxEnabled = accessMode !== 'readonly';
  let canManage = accessMode === 'full';
  let shareDir = path.resolve(options.shareDir);
  let inboxDir = path.resolve(options.inboxDir || shareDir);
  fs.mkdirSync(shareDir, { recursive: true });
  if (inboxEnabled) fs.mkdirSync(inboxDir, { recursive: true });

  let shareReal = fs.realpathSync(shareDir);
  let inboxReal = fs.existsSync(inboxDir) ? fs.realpathSync(inboxDir) : inboxDir;
  let shareGeneration = 1;
  let shareLabel = path.basename(shareReal) || shareReal;
  const resolveDeviceLabelFn = typeof options.resolveDeviceLabel === 'function'
    ? options.resolveDeviceLabel
    : ((_, fallback) => String(fallback || '').trim());

  function resolveDeviceNames(rawDevice = '', rawDeviceKey = '') {
    const raw = String(rawDevice || '').trim().slice(0, 64);
    const key = String(rawDeviceKey || '').trim().toLowerCase();
    const resolved = String(resolveDeviceLabelFn(key, raw) || raw || '').trim().slice(0, 64);
    const shortKey = key.slice(0, 10);
    const canonical = resolved || raw || shortKey;
    const aliases = new Set(
      [canonical, raw, shortKey, key].filter(Boolean).map((s) => s.toLowerCase())
    );
    return { raw, key, resolved, shortKey, canonical, aliases };
  }

  function reconfigure(next = {}) {
    const nextMode = next.accessMode;
    if (nextMode !== undefined && nextMode !== null) {
      if (nextMode !== 'readonly' && nextMode !== 'upload' && nextMode !== 'full') {
        throw new Error(`invalid accessMode: ${nextMode}`);
      }
      accessMode = nextMode;
      inboxEnabled = accessMode !== 'readonly';
      canManage = accessMode === 'full';
    }
    if (next.shareDir !== undefined && next.shareDir !== null) {
      const resolvedShare = path.resolve(String(next.shareDir));
      const st = fs.statSync(resolvedShare);
      if (!st.isDirectory()) throw new Error(`shareDir is not a directory: ${resolvedShare}`);
      shareDir = resolvedShare;
      shareReal = fs.realpathSync(shareDir);
      inboxDir = path.resolve(next.inboxDir || shareDir);
      if (inboxEnabled) fs.mkdirSync(inboxDir, { recursive: true });
      inboxReal = fs.existsSync(inboxDir) ? fs.realpathSync(inboxDir) : inboxDir;
      shareLabel = path.basename(shareReal) || shareReal;
    } else if (inboxEnabled && !fs.existsSync(inboxDir)) {
      fs.mkdirSync(inboxDir, { recursive: true });
      inboxReal = fs.realpathSync(inboxDir);
    }
    shareGeneration += 1;
    return {
      shareDir: shareReal,
      inboxDir: inboxReal,
      accessMode,
      inboxEnabled,
      shareGeneration,
      shareLabel
    };
  }
  const rawMaxFileBytes = options.maxFileBytes !== undefined ? Number(options.maxFileBytes) : DEFAULT_MAX_FILE_BYTES;
  const rawDailyQuotaBytes = options.dailyQuotaBytes !== undefined ? Number(options.dailyQuotaBytes) : DEFAULT_DAILY_QUOTA_BYTES;
  const maxFileBytes = rawMaxFileBytes === 0 ? Infinity : rawMaxFileBytes;
  const dailyQuotaBytes = rawDailyQuotaBytes === 0 ? Infinity : rawDailyQuotaBytes;
  const port = options.port !== undefined ? Number(options.port) : 18894;
  const isIgnoredEntry = createIgnoreMatcher({
    showSystemFiles: options.showSystemFiles,
    ignoreNames: options.ignoreNames
  });

  let quotaDay = new Date().toISOString().slice(0, 10);
  let dailyUsedBytes = 0;
  const transferLogs = [];

  function recordTransfer(action, relPath, size, sha256) {
    const p = relPath || '/';
    if (action === 'download' && transferLogs.length > 0) {
      const prev = transferLogs[transferLogs.length - 1];
      if (prev.action === 'download' && prev.path === p && (Date.now() - Date.parse(prev.time)) < 15000) {
        return;
      }
    }
    const entry = {
      time: new Date().toISOString(),
      action,
      path: p,
      size: Number(size || 0),
      sha256: sha256 || null
    };
    transferLogs.push(entry);
    if (transferLogs.length > 100) transferLogs.shift();
    if (typeof options.onTransfer === 'function') {
      try { options.onTransfer(entry); } catch {}
    }
  }

  function checkDailyQuota(incoming) {
    if (!Number.isFinite(dailyQuotaBytes)) return true;
    const today = new Date().toISOString().slice(0, 10);
    if (today !== quotaDay) {
      quotaDay = today;
      dailyUsedBytes = 0;
    }
    return dailyUsedBytes + incoming <= dailyQuotaBytes;
  }

  function sendJson(res, status, data) {
    const body = Buffer.from(JSON.stringify(data), 'utf8');
    try {
      res.removeHeader('content-range');
      res.removeHeader('content-disposition');
      res.removeHeader('accept-ranges');
    } catch {}
    res.writeHead(status, {
      'content-type': 'application/json; charset=utf-8',
      'content-length': body.length,
      'cache-control': 'no-store',
      'x-content-type-options': 'nosniff'
    });
    res.end(body);
  }

  const MAX_CLIPBOARD_ITEMS = 20;
  const MAX_CLIPBOARD_TEXT_LEN = 65536;
  const clipboardItems = [];
  let clipboardSeq = 1;

  function getClipboard(rawDevice = '', rawDeviceKey = '') {
    const { aliases } = resolveDeviceNames(rawDevice, rawDeviceKey);
    const list = aliases.size > 0
      ? clipboardItems.filter((it) => {
          const t = String(it.target || '').toLowerCase();
          const s = String(it.sender || '').toLowerCase();
          return !t || aliases.has(t) || aliases.has(s);
        })
      : clipboardItems.slice();
    return {
      latest: list[0] || null,
      items: list
    };
  }

  function setClipboard(rawText, rawSender, rawTarget = '', rawDeviceKey = '') {
    const text = String(rawText || '').slice(0, MAX_CLIPBOARD_TEXT_LEN);
    const sender = resolveDeviceNames(rawSender, rawDeviceKey).canonical || 'peer';
    const target = String(rawTarget || '').trim().slice(0, 64);
    if (clipboardItems.length > 0 && clipboardItems[0].text === text && (clipboardItems[0].target || '') === target) {
      clipboardItems[0].sender = sender;
      clipboardItems[0].updatedAt = Date.now();
      return { item: clipboardItems[0], items: clipboardItems.slice() };
    }
    const item = {
      id: `clip-${Date.now()}-${clipboardSeq++}`,
      text,
      sender,
      target,
      updatedAt: Date.now()
    };
    clipboardItems.unshift(item);
    if (clipboardItems.length > MAX_CLIPBOARD_ITEMS) {
      clipboardItems.length = MAX_CLIPBOARD_ITEMS;
    }
    return { item, items: clipboardItems.slice() };
  }

  function deleteClipboardItem(rawId) {
    const id = String(rawId || '').trim();
    const idx = id ? clipboardItems.findIndex((it) => it.id === id) : -1;
    let deleted = false;
    if (idx >= 0) {
      clipboardItems.splice(idx, 1);
      deleted = true;
    }
    return {
      deleted,
      latest: clipboardItems[0] || null,
      items: clipboardItems.slice()
    };
  }

  function clearClipboard() {
    const cleared = clipboardItems.length;
    clipboardItems.length = 0;
    return {
      cleared,
      latest: null,
      items: []
    };
  }

  function clearClipboard() {
    const cleared = clipboardItems.length;
    clipboardItems.length = 0;
    return {
      cleared,
      latest: null,
      items: []
    };
  }

  const MAX_KEYBOARD_EVENTS = 200;
  const MAX_KEYBOARD_TEXT_LEN = 16384;
  const ALLOWED_KEYBOARD_KEYS = new Set(['enter', 'send', 'backspace', 'newline', 'clear', 'tab']);
  const keyboardEvents = [];
  let keyboardSeq = 0;
  const keyboardWaiters = new Set();
  const activeKeyboardDevices = new Map();
  const KEYBOARD_DEVICE_TTL_MS = 120000;

  function setKeyboardPresence(rawDevice, enabled, rawDeviceKey = '') {
    const { canonical, raw } = resolveDeviceNames(rawDevice, rawDeviceKey);
    if (!canonical) {
      const e = new Error('MISSING_DEVICE');
      e.statusCode = 400;
      throw e;
    }
    if (enabled) {
      activeKeyboardDevices.set(canonical, Date.now());
    } else {
      activeKeyboardDevices.delete(canonical);
      if (raw && raw !== canonical) activeKeyboardDevices.delete(raw);
      wakeKeyboardWaiters();
    }
    return getKeyboardTargets();
  }

  function getKeyboardTargets() {
    const cutoff = Date.now() - KEYBOARD_DEVICE_TTL_MS;
    const active = [];
    for (const [name, ts] of activeKeyboardDevices.entries()) {
      if (ts < cutoff) {
        activeKeyboardDevices.delete(name);
      } else {
        active.push(name);
      }
    }
    active.sort();
    return { activeDevices: active };
  }

  function wakeKeyboardWaiters() {
    for (const wake of Array.from(keyboardWaiters)) {
      keyboardWaiters.delete(wake);
      try { wake(); } catch {}
    }
  }

  function pushKeyboardEvent(payload) {
    const type = String((payload && payload.type) || '').trim().toLowerCase();
    const target = String((payload && payload.target) || '').trim().slice(0, 64);
    if (type === 'text') {
      const text = typeof (payload && payload.text) === 'string' ? payload.text : '';
      if (!text.length) {
        const e = new Error('EMPTY_TEXT');
        e.statusCode = 400;
        throw e;
      }
      if (text.length > MAX_KEYBOARD_TEXT_LEN) {
        const e = new Error('TEXT_TOO_LARGE');
        e.statusCode = 413;
        throw e;
      }
      keyboardEvents.push({ seq: ++keyboardSeq, type: 'text', text, target, ts: Date.now() });
      if (payload.pressEnter === true) {
        keyboardEvents.push({ seq: ++keyboardSeq, type: 'key', key: 'enter', target, ts: Date.now() });
      }
    } else if (type === 'key') {
      const key = String((payload && payload.key) || '').trim().toLowerCase();
      if (!ALLOWED_KEYBOARD_KEYS.has(key)) {
        const e = new Error('INVALID_KEY');
        e.statusCode = 400;
        throw e;
      }
      keyboardEvents.push({ seq: ++keyboardSeq, type: 'key', key, target, ts: Date.now() });
    } else {
      const e = new Error('INVALID_KEYBOARD_EVENT');
      e.statusCode = 400;
      throw e;
    }
    if (keyboardEvents.length > MAX_KEYBOARD_EVENTS) {
      keyboardEvents.splice(0, keyboardEvents.length - MAX_KEYBOARD_EVENTS);
    }
    wakeKeyboardWaiters();
    return { seq: keyboardSeq };
  }

  function pollKeyboardEvents(sinceSeq, waitMs = 0, rawDevice = '', rawDeviceKey = '') {
    const { canonical, aliases } = resolveDeviceNames(rawDevice, rawDeviceKey);
    if (canonical) {
      activeKeyboardDevices.set(canonical, Date.now());
    }
    const since = Number.isFinite(Number(sinceSeq)) ? Math.floor(Number(sinceSeq)) : -1;
    if (since < 0) {
      return Promise.resolve({ latestSeq: keyboardSeq, events: [] });
    }
    const match = (ev) => {
      if (ev.seq <= since) return false;
      const t = String(ev.target || '').toLowerCase();
      return !t || aliases.size === 0 || aliases.has(t);
    };
    const pending = keyboardEvents.filter(match);
    const maxWait = Math.min(Math.max(0, Number(waitMs) || 0), 15000);
    if (pending.length > 0 || maxWait <= 0) {
      return Promise.resolve({ latestSeq: keyboardSeq, events: pending });
    }
    return new Promise((resolve) => {
      let settled = false;
      const finish = () => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        keyboardWaiters.delete(finish);
        if (canonical) activeKeyboardDevices.set(canonical, Date.now());
        resolve({
          latestSeq: keyboardSeq,
          events: keyboardEvents.filter(match)
        });
      };
      const timer = setTimeout(finish, maxWait);
      if (timer.unref) timer.unref();
      keyboardWaiters.add(finish);
    });
  }

  function readJsonBody(req, maxBytes = 64 * 1024) {
    return new Promise((resolve, reject) => {
      const chunks = [];
      let size = 0;
      let settled = false;
      const fail = (err, destroyReq = false) => {
        if (settled) return;
        settled = true;
        reject(err);
        if (destroyReq) {
          try { req.destroy(); } catch {}
        }
      };
      req.on('data', (c) => {
        if (settled) return;
        size += c.length;
        if (size > maxBytes) {
          const e = new Error('body too large');
          e.statusCode = 413;
          fail(e, true);
          return;
        }
        chunks.push(c);
      });
      req.on('end', () => {
        if (settled) return;
        try {
          const raw = Buffer.concat(chunks).toString('utf8').trim();
          settled = true;
          resolve(raw ? JSON.parse(raw) : {});
        } catch {
          const e = new Error('invalid json');
          e.statusCode = 400;
          fail(e, false);
        }
      });
      req.on('error', (err) => fail(err, false));
    });
  }

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url || '/', 'http://127.0.0.1');
    const p = url.pathname;

    try {
      if (req.method === 'OPTIONS' && p === '/') {
        handleWebDavOptionsRoot(req, res, { inboxEnabled, canManage });
        return;
      }

      if (req.method === 'PROPFIND' && p === '/') {
        await handleWebDavPropfindRoot(req, res, { shareLabel, inboxEnabled, shareReal });
        return;
      }

      const rawPathname = String(req.url || '/').split('?')[0];
      if (p === '/dav' || p.startsWith('/dav/') || rawPathname === '/dav' || rawPathname.startsWith('/dav/')) {
        await handleWebDavRequest(req, res, url, {
          davPrefix: '/dav',
          rawPathname,
          getState: () => ({ shareReal, accessMode, inboxEnabled, canManage, maxFileBytes, shareLabel }),
          resolveInRoot,
          isIgnoredEntry,
          checkDailyQuota,
          addDailyUsedBytes: (n) => { dailyUsedBytes += Number(n || 0); },
          recordTransfer
        });
        return;
      }

      if (req.method === 'GET' && p === '/') {
        res.writeHead(200, { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store' });
        res.end(SHARE_HTML);
        return;
      }

      if (req.method === 'GET' && (p === '/health' || p === '/healthz')) {
        const lanDirect = typeof options.getLanDirect === 'function' ? options.getLanDirect() : null;
        const payload = {
          ok: true,
          service: 'p2pbeam-fileshare',
          inboxEnabled,
          accessMode,
          shareGeneration,
          shareLabel,
          webdavPath: '/dav/'
        };
        if (lanDirect) payload.lanDirect = lanDirect;
        sendJson(res, 200, payload);
        return;
      }

      if (req.method === 'GET' && p === '/api/logs') {
        sendJson(res, 200, { ok: true, logs: transferLogs });
        return;
      }

      if (req.method === 'GET' && p === '/api/pc-audio/status') {
        const info = readPcAudioRuntime(options.stateDir);
        if (!info) {
          sendJson(res, 200, { ok: true, available: false });
          return;
        }
        const alive = await checkLoopbackPort(info.port, 400);
        if (!alive) {
          sendJson(res, 200, { ok: true, available: false });
          return;
        }
        sendJson(res, 200, {
          ok: true,
          available: true,
          sampleRate: Number(info.sampleRate) || 48000,
          channels: Number(info.channels) || 2,
          deviceName: typeof info.deviceName === 'string' ? info.deviceName : 'PC Audio'
        });
        return;
      }

      if (req.method === 'GET' && p === '/api/list') {
        const rel = url.searchParams.get('path') || '';
        const dir = resolveInRoot(shareReal, rel);
        const items = await fsp.readdir(dir, { withFileTypes: true });
        const entries = [];
        for (const e of items) {
          if (isIgnoredEntry(e.name)) continue;
          const full = path.join(dir, e.name);
          let st;
          try { st = await fsp.lstat(full); } catch { continue; }
          if (st.isSymbolicLink()) continue;
          entries.push({
            name: e.name,
            type: st.isDirectory() ? 'dir' : 'file',
            size: st.size,
            mtimeMs: Math.round(st.mtimeMs),
            isApk: /\.apk$/i.test(e.name)
          });
        }
        sendJson(res, 200, {
          ok: true,
          inboxEnabled,
          accessMode,
          shareGeneration,
          shareLabel,
          webdavPath: '/dav/',
          entries
        });
        return;
      }

      if (req.method === 'GET' && p === '/api/download') {
        const rel = url.searchParams.get('path') || '';
        const filePath = resolveInRoot(shareReal, rel);
        const lst = await fsp.lstat(filePath);
        if (lst.isSymbolicLink() || !lst.isFile()) {
          sendJson(res, 403, { ok: false, error: 'NOT_A_REGULAR_FILE' });
          return;
        }
        const name = path.basename(filePath);
        const total = lst.size;
        const rangeHdr = String(req.headers.range || '');
        const m = rangeHdr.match(/^bytes=(\d+)-(\d*)$/i);
        if (m && total > 0) {
          const start = Number(m[1]);
          const end = m[2] ? Math.min(total - 1, Number(m[2])) : (total - 1);
          if (!Number.isFinite(start) || !Number.isFinite(end) || start < 0 || start >= total || end < start) {
            res.writeHead(416, { 'content-range': `bytes */${total}` });
            res.end();
            return;
          }
          if (start === 0 && end > 0) recordTransfer('download', rel, total, null);
          res.writeHead(206, {
            'content-type': /\.apk$/i.test(name) ? 'application/vnd.android.package-archive' : 'application/octet-stream',
            'accept-ranges': 'bytes',
            'content-range': `bytes ${start}-${end}/${total}`,
            'content-length': (end - start + 1),
            'content-disposition': formatContentDisposition(name),
            'x-content-type-options': 'nosniff'
          });
          fs.createReadStream(filePath, { start, end }).pipe(res);
          return;
        }
        const sha = await sha256File(filePath);
        recordTransfer('download', rel, total, sha);
        res.writeHead(200, {
          'content-type': /\.apk$/i.test(name) ? 'application/vnd.android.package-archive' : 'application/octet-stream',
          'accept-ranges': 'bytes',
          'content-length': total,
          'content-disposition': formatContentDisposition(name),
          'x-file-sha256': sha,
          'x-content-type-options': 'nosniff'
        });
        fs.createReadStream(filePath).pipe(res);
        return;
      }

      if (req.method === 'GET' && p === '/api/download-zip') {
        const rel = url.searchParams.get('path') || '';
        const dirPath = resolveInRoot(shareReal, rel);
        const lst = await fsp.lstat(dirPath);
        if (lst.isSymbolicLink() || !lst.isDirectory()) {
          sendJson(res, 403, { ok: false, error: 'NOT_A_DIRECTORY' });
          return;
        }
        const files = collectFilesRecursive(dirPath, '', isIgnoredEntry);
        const zipName = (rel ? path.basename(dirPath) : 'beam-share') + '.zip';
        res.writeHead(200, {
          'content-type': 'application/zip',
          'content-disposition': formatContentDisposition(zipName),
          'x-content-type-options': 'nosniff'
        });
        const totalBytes = await streamStoredZip(files, res);
        res.end();
        recordTransfer('download-zip', rel || '/', totalBytes, null);
        return;
      }

      if (req.method === 'POST' && p === '/api/download-zip') {
        const body = await readJsonBody(req, 256 * 1024);
        const items = Array.isArray(body && body.items) ? body.items : null;
        if (!items || items.length === 0) {
          sendJson(res, 400, { ok: false, error: 'ITEMS_REQUIRED' });
          return;
        }
        if (items.length > 512) {
          sendJson(res, 400, { ok: false, error: 'TOO_MANY_ITEMS' });
          return;
        }

        const collected = [];
        const seenRels = new Set();
        const addFileEntry = (fullPath, relName) => {
          const normRel = String(relName || '').replace(/\\/g, '/').replace(/^\/+/, '');
          if (!normRel || seenRels.has(normRel)) return;
          seenRels.add(normRel);
          collected.push({ full: fullPath, rel: normRel });
        };

        for (const rawItem of items) {
          if (typeof rawItem !== 'string' || !rawItem.trim()) {
            sendJson(res, 400, { ok: false, error: 'INVALID_ITEM' });
            return;
          }
          const targetPath = resolveInRoot(shareReal, rawItem);
          const lst = await fsp.lstat(targetPath);
          if (lst.isSymbolicLink()) {
            sendJson(res, 403, { ok: false, error: 'SYMLINK_FORBIDDEN' });
            return;
          }
          const baseName = path.basename(targetPath);
          if (isIgnoredEntry(baseName)) {
            continue;
          }
          if (lst.isDirectory()) {
            const prefix = targetPath === shareReal ? '' : baseName;
            const nested = collectFilesRecursive(targetPath, prefix, isIgnoredEntry);
            for (const f of nested) {
              addFileEntry(f.full, f.rel);
            }
          } else if (lst.isFile()) {
            addFileEntry(targetPath, baseName);
          } else {
            sendJson(res, 403, { ok: false, error: 'UNSUPPORTED_ENTRY' });
            return;
          }
        }

        const zipName = collected.length === 1
          ? `${path.basename(collected[0].rel, path.extname(collected[0].rel)) || 'selected'}.zip`
          : 'selected-files.zip';
        res.writeHead(200, {
          'content-type': 'application/zip',
          'content-disposition': formatContentDisposition(zipName),
          'x-content-type-options': 'nosniff'
        });
        const totalBytes = await streamStoredZip(collected, res);
        res.end();
        recordTransfer('download-zip', `${items.length} item(s)`, totalBytes, null);
        return;
      }

      if (req.method === 'POST' && p === '/api/upload') {
        if (!inboxEnabled) {
          sendJson(res, 403, { ok: false, error: 'INBOX_DISABLED' });
          return;
        }
        const contentLen = Number(req.headers['content-length'] || 0);
        if (contentLen > maxFileBytes) {
          sendJson(res, 413, { ok: false, error: 'FILE_TOO_LARGE' });
          req.resume();
          return;
        }
        if (contentLen > 0 && !checkDailyQuota(contentLen)) {
          sendJson(res, 413, { ok: false, error: 'DAILY_QUOTA_EXCEEDED' });
          req.resume();
          return;
        }

        const rawName = url.searchParams.get('name') || '';
        const rawDir = url.searchParams.get('dir') || '';
        const uploadId = url.searchParams.get('uploadId') || '';
        const safeNamePart = sanitizeRelativePath(rawName);
        const safeRel = rawDir.trim() ? `${sanitizeRelativePath(rawDir)}/${safeNamePart}` : safeNamePart;
        fs.mkdirSync(inboxReal, { recursive: true });
        const destPath = resolveInRoot(inboxReal, safeRel);
        fs.mkdirSync(path.dirname(destPath), { recursive: true });

        if (uploadId) {
          if (!/^[a-f0-9]{16,32}$/i.test(uploadId)) {
            sendJson(res, 400, { ok: false, error: 'INVALID_UPLOAD_ID' });
            req.resume();
            return;
          }
          const offset = Number(url.searchParams.get('offset') || 0);
          const isFinal = url.searchParams.get('final') === '1';
          if (!Number.isFinite(offset) || offset < 0 || offset > maxFileBytes) {
            sendJson(res, 400, { ok: false, error: 'INVALID_OFFSET' });
            req.resume();
            return;
          }
          const partPath = path.join(inboxReal, `.part-${uploadId}`);
          if (!fs.existsSync(partPath)) {
            fs.closeSync(fs.openSync(partPath, 'a', 0o600));
          }
          const ws = fs.createWriteStream(partPath, { flags: 'r+', start: offset, mode: 0o600 });
          let chunkBytes = 0;
          let aborted = false;
          req.on('data', (chunk) => {
            if (aborted) return;
            chunkBytes += chunk.length;
            if (offset + chunkBytes > maxFileBytes) {
              aborted = true;
              ws.destroy();
              try { if (fs.existsSync(partPath)) fs.unlinkSync(partPath); } catch {}
              if (!res.headersSent) sendJson(res, 413, { ok: false, error: 'FILE_TOO_LARGE' });
              req.resume();
              return;
            }
            if (!ws.write(chunk)) req.pause();
          });
          ws.on('drain', () => { if (!aborted) req.resume(); });
          req.on('error', () => { aborted = true; ws.destroy(); });
          req.on('end', () => {
            if (aborted) return;
            ws.end(async () => {
              try {
                if (!isFinal) {
                  sendJson(res, 200, { ok: true, partial: true, offset: offset + chunkBytes });
                  return;
                }
                const st = await fsp.stat(partPath);
                if (!checkDailyQuota(st.size)) {
                  try { fs.unlinkSync(partPath); } catch {}
                  sendJson(res, 413, { ok: false, error: 'DAILY_QUOTA_EXCEEDED' });
                  return;
                }
                const sha256 = await sha256File(partPath);
                await fsp.rename(partPath, destPath);
                dailyUsedBytes += st.size;
                recordTransfer('upload', safeRel, st.size, sha256);
                sendJson(res, 200, {
                  ok: true,
                  name: safeRel,
                  size: st.size,
                  sha256,
                  isApk: isApkBuffer(null, safeRel),
                  warning: isApkBuffer(null, safeRel) ? 'APK payload: verify SHA-256 before installing' : null
                });
              } catch (err) {
                sendJson(res, 500, { ok: false, error: err.message });
              }
            });
          });
          return;
        }

        const tmpPath = path.join(inboxReal, `.tmp-${process.pid}-${crypto.randomBytes(6).toString('hex')}`);

        let written = 0;
        let aborted = false;
        const hash = crypto.createHash('sha256');
        const ws = fs.createWriteStream(tmpPath, { mode: 0o600 });

        const cleanup = (cb) => {
          let done = false;
          const finish = () => {
            if (done) return;
            done = true;
            try { if (fs.existsSync(tmpPath)) fs.unlinkSync(tmpPath); } catch {}
            if (cb) cb();
          };
          ws.once('close', finish);
          ws.destroy();
          setTimeout(finish, 50);
        };

        req.on('data', (chunk) => {
          if (aborted) return;
          written += chunk.length;
          if (written > maxFileBytes) {
            aborted = true;
            req.resume();
            cleanup(() => {
              if (!res.headersSent) sendJson(res, 413, { ok: false, error: 'FILE_TOO_LARGE' });
            });
            return;
          }
          if (!checkDailyQuota(written)) {
            aborted = true;
            req.resume();
            cleanup(() => {
              if (!res.headersSent) sendJson(res, 413, { ok: false, error: 'DAILY_QUOTA_EXCEEDED' });
            });
            return;
          }
          hash.update(chunk);
          if (!ws.write(chunk)) req.pause();
        });
        ws.on('drain', () => { if (!aborted) req.resume(); });
        req.on('error', () => { aborted = true; cleanup(); });

        req.on('end', () => {
          if (aborted) return;
          ws.end(async () => {
            try {
              await fsp.rename(tmpPath, destPath);
              dailyUsedBytes += written;
              const sha256 = hash.digest('hex');
              recordTransfer('upload', safeRel, written, sha256);
              sendJson(res, 200, {
                ok: true,
                name: safeRel,
                size: written,
                sha256,
                isApk: isApkBuffer(null, safeRel),
                warning: isApkBuffer(null, safeRel) ? 'APK payload: verify SHA-256 before installing' : null
              });
            } catch (err) {
              cleanup();
              sendJson(res, 500, { ok: false, error: err.message });
            }
          });
        });
        return;
      }

      if (req.method === 'POST' && p === '/api/mkdir') {
        if (!inboxEnabled) {
          sendJson(res, 403, { ok: false, error: 'WRITE_DISABLED' });
          return;
        }
        const body = await readJsonBody(req);
        const safeRel = sanitizeRelativePath(body.path);
        const destPath = resolveInRoot(shareReal, safeRel);
        if (destPath === shareReal) {
          sendJson(res, 400, { ok: false, error: 'INVALID_PATH' });
          return;
        }
        await fsp.mkdir(destPath, { recursive: true });
        recordTransfer('mkdir', safeRel, 0, null);
        sendJson(res, 200, { ok: true, path: safeRel });
        return;
      }

      if (req.method === 'POST' && p === '/api/rename') {
        if (!canManage) {
          sendJson(res, 403, { ok: false, error: 'MANAGE_DISABLED' });
          return;
        }
        const body = await readJsonBody(req);
        const safeFrom = sanitizeRelativePath(body.from);
        const safeTo = sanitizeRelativePath(body.to);
        const srcPath = resolveInRoot(shareReal, safeFrom);
        const dstPath = resolveInRoot(shareReal, safeTo);
        if (srcPath === shareReal || dstPath === shareReal) {
          sendJson(res, 403, { ok: false, error: 'CANNOT_RENAME_ROOT' });
          return;
        }
        const lst = await fsp.lstat(srcPath);
        if (lst.isSymbolicLink()) {
          sendJson(res, 403, { ok: false, error: 'SYMLINK_FORBIDDEN' });
          return;
        }
        if (fs.existsSync(dstPath)) {
          sendJson(res, 409, { ok: false, error: 'TARGET_EXISTS' });
          return;
        }
        await fsp.mkdir(path.dirname(dstPath), { recursive: true });
        await fsp.rename(srcPath, dstPath);
        recordTransfer('rename', `${safeFrom} -> ${safeTo}`, 0, null);
        sendJson(res, 200, { ok: true, from: safeFrom, to: safeTo });
        return;
      }

      if (req.method === 'POST' && (p === '/api/move' || p === '/api/copy')) {
        if (!canManage) {
          sendJson(res, 403, { ok: false, error: 'MANAGE_DISABLED' });
          return;
        }
        const isMove = p === '/api/move';
        const body = await readJsonBody(req);
        const rawItems = Array.isArray(body.items) ? body.items : [];
        if (rawItems.length === 0) {
          sendJson(res, 400, { ok: false, error: 'NO_ITEMS' });
          return;
        }
        if (rawItems.length > 500) {
          sendJson(res, 400, { ok: false, error: 'TOO_MANY_ITEMS' });
          return;
        }
        const conflictRaw = String(body.conflict || 'rename').trim().toLowerCase();
        const conflict = (conflictRaw === 'skip' || conflictRaw === 'overwrite' || conflictRaw === 'rename')
          ? conflictRaw
          : 'rename';
        const rawToDir = String(body.toDir == null ? '' : body.toDir).trim();
        const safeToDir = rawToDir ? sanitizeRelativePath(rawToDir) : '';
        const dstDirPath = resolveInRoot(shareReal, safeToDir);
        let dstDirStat;
        try {
          dstDirStat = await fsp.lstat(dstDirPath);
        } catch (err) {
          if (err.code === 'ENOENT') {
            sendJson(res, 400, { ok: false, error: 'NOT_A_DIRECTORY' });
            return;
          }
          throw err;
        }
        if (dstDirStat.isSymbolicLink()) {
          sendJson(res, 403, { ok: false, error: 'SYMLINK_FORBIDDEN' });
          return;
        }
        if (!dstDirStat.isDirectory()) {
          sendJson(res, 400, { ok: false, error: 'NOT_A_DIRECTORY' });
          return;
        }

        const completed = [];
        const skipped = [];
        const errors = [];
        let lastStatus = 200;

        for (const rawItem of rawItems) {
          let safeFrom;
          try {
            safeFrom = sanitizeRelativePath(rawItem);
          } catch (err) {
            errors.push({ item: String(rawItem), error: err.message });
            continue;
          }
          let srcPath;
          try {
            srcPath = resolveInRoot(shareReal, safeFrom);
          } catch (err) {
            if (err.code === 'E_PATH_OUTSIDE') lastStatus = 403;
            errors.push({ item: safeFrom, error: err.message });
            continue;
          }
          if (srcPath === shareReal) {
            lastStatus = 403;
            errors.push({ item: safeFrom, error: 'CANNOT_MOVE_ROOT' });
            continue;
          }
          let lst;
          try {
            lst = await fsp.lstat(srcPath);
          } catch (err) {
            errors.push({ item: safeFrom, error: err.message });
            continue;
          }
          if (lst.isSymbolicLink()) {
            lastStatus = 403;
            errors.push({ item: safeFrom, error: 'SYMLINK_FORBIDDEN' });
            continue;
          }

          const baseName = path.basename(srcPath);
          const candidateDst = path.join(dstDirPath, baseName);
          if (lst.isDirectory() && isSubPath(srcPath, dstDirPath)) {
            lastStatus = 400;
            errors.push({ item: safeFrom, error: 'INVALID_TARGET' });
            continue;
          }
          const srcParent = path.dirname(srcPath);
          const sameDir = (process.platform === 'win32'
            ? path.resolve(srcParent).toLowerCase() === path.resolve(dstDirPath).toLowerCase()
            : path.resolve(srcParent) === path.resolve(dstDirPath));

          if (isMove && sameDir) {
            skipped.push(safeFrom);
            continue;
          }

          let finalDst = candidateDst;
          if (fs.existsSync(finalDst)) {
            if (conflict === 'skip') {
              skipped.push(safeFrom);
              continue;
            }
            if (conflict === 'rename') {
              finalDst = resolveUniqueTargetPath(dstDirPath, baseName);
            }
          }

          try {
            if (isMove) {
              try {
                if (conflict === 'overwrite' && fs.existsSync(finalDst) && finalDst !== srcPath) {
                  await fsp.rm(finalDst, { recursive: true, force: true });
                }
                await fsp.rename(srcPath, finalDst);
              } catch (err) {
                if (err.code === 'EXDEV') {
                  await fsp.cp(srcPath, finalDst, {
                    recursive: true,
                    force: conflict === 'overwrite',
                    errorOnExist: false,
                    filter: (src) => {
                      try { return !fs.lstatSync(src).isSymbolicLink(); } catch { return false; }
                    }
                  });
                  await fsp.rm(srcPath, { recursive: true, force: false });
                } else {
                  throw err;
                }
              }
            } else {
              await fsp.cp(srcPath, finalDst, {
                recursive: true,
                force: conflict === 'overwrite',
                errorOnExist: false,
                filter: (src) => {
                  try { return !fs.lstatSync(src).isSymbolicLink(); } catch { return false; }
                }
              });
            }
            const relDst = path.relative(shareReal, finalDst).split(path.sep).join('/');
            completed.push({ from: safeFrom, to: relDst });
          } catch (err) {
            errors.push({ item: safeFrom, error: err.message });
          }
        }

        if (completed.length === 0 && skipped.length === 0 && errors.length > 0) {
          sendJson(res, lastStatus !== 200 ? lastStatus : 400, {
            ok: false,
            error: errors[0].error,
            [isMove ? 'moved' : 'copied']: completed,
            skipped,
            errors
          });
          return;
        }
        recordTransfer(isMove ? 'move' : 'copy', `${completed.length} item(s) -> ${safeToDir || '/'}`, 0, null);
        sendJson(res, 200, {
          ok: true,
          [isMove ? 'moved' : 'copied']: completed,
          skipped,
          errors
        });
        return;
      }

      if (req.method === 'POST' && p === '/api/peer-share') {
        const body = await readJsonBody(req);
        const publicKeyHex = String(body.publicKeyHex || '').trim().toLowerCase();
        if (!/^[0-9a-f]{64}$/.test(publicKeyHex)) {
          sendJson(res, 400, { ok: false, error: 'INVALID_PUBLIC_KEY' });
          return;
        }
        const active = Boolean(body.active);
        const pairCode = String(body.pairCode || '').trim();
        if (active && (!pairCode || pairCode.length > 4096)) {
          sendJson(res, 400, { ok: false, error: !pairCode ? 'PAIR_CODE_REQUIRED' : 'PAIR_CODE_TOO_LONG' });
          return;
        }
        const rawMode = String(body.accessMode || 'readonly').trim();
        const peerMode = (rawMode === 'readonly' || rawMode === 'upload' || rawMode === 'full') ? rawMode : 'readonly';
        const shareLabel = String(body.shareLabel || '').trim().slice(0, 120);
        const peerHost = String(body.hostName || '').trim().slice(0, 120);
        const lanDirect = sanitizeLanDirectPayload(body.lanDirect, {
          allowLoopback: Boolean(options.allowLoopbackLanDirect)
        });
        if (typeof options.onPeerShare === 'function') {
          await options.onPeerShare({
            active,
            publicKeyHex,
            pairCode,
            shareLabel,
            accessMode: peerMode,
            hostName: peerHost,
            lanDirect
          });
        }
        sendJson(res, 200, { ok: true, active, publicKeyHex });
        return;
      }

      if (req.method === 'POST' && p === '/api/delete') {
        if (!canManage) {
          sendJson(res, 403, { ok: false, error: 'MANAGE_DISABLED' });
          return;
        }
        const body = await readJsonBody(req);
        const safeRel = sanitizeRelativePath(body.path);
        const targetPath = resolveInRoot(shareReal, safeRel);
        if (targetPath === shareReal) {
          sendJson(res, 403, { ok: false, error: 'CANNOT_DELETE_ROOT' });
          return;
        }
        const lst = await fsp.lstat(targetPath);
        if (lst.isSymbolicLink()) {
          sendJson(res, 403, { ok: false, error: 'SYMLINK_FORBIDDEN' });
          return;
        }
        await fsp.rm(targetPath, { recursive: true, force: false });
        recordTransfer('delete', safeRel, 0, null);
        sendJson(res, 200, { ok: true, path: safeRel });
        return;
      }

      if (req.method === 'GET' && p === '/api/clipboard') {
        const device = url.searchParams.get('device') || '';
        const deviceKey = url.searchParams.get('deviceKey') || '';
        sendJson(res, 200, { ok: true, ...getClipboard(device, deviceKey) });
        return;
      }

      if (req.method === 'POST' && p === '/api/clipboard') {
        const body = await readJsonBody(req, 128 * 1024);
        const text = typeof body.text === 'string' ? body.text : '';
        if (!text.trim()) {
          sendJson(res, 400, { ok: false, error: 'EMPTY_TEXT' });
          return;
        }
        if (text.length > MAX_CLIPBOARD_TEXT_LEN) {
          sendJson(res, 413, { ok: false, error: 'TEXT_TOO_LARGE' });
          return;
        }
        const sender = typeof body.sender === 'string' ? body.sender : 'peer';
        const target = typeof body.target === 'string' ? body.target : '';
        const deviceKey = typeof body.deviceKey === 'string' ? body.deviceKey : '';
        const resClip = setClipboard(text, sender, target, deviceKey);
        recordTransfer('clipboard', `${resClip.item.sender}: ${resClip.item.text.slice(0, 40)}`, resClip.item.text.length, null);
        sendJson(res, 200, { ok: true, ...resClip });
        return;
      }

      if (req.method === 'DELETE' && p === '/api/clipboard') {
        const id = url.searchParams.get('id') || '';
        const out = id ? deleteClipboardItem(id) : clearClipboard();
        sendJson(res, 200, { ok: true, ...out });
        return;
      }

      if (req.method === 'POST' && p === '/api/clipboard/delete') {
        const body = await readJsonBody(req);
        const out = deleteClipboardItem(body && body.id);
        sendJson(res, 200, { ok: true, ...out });
        return;
      }

      if (req.method === 'POST' && p === '/api/clipboard/clear') {
        const out = clearClipboard();
        sendJson(res, 200, { ok: true, ...out });
        return;
      }

      if (req.method === 'POST' && p === '/api/keyboard/send') {
        const body = await readJsonBody(req, 64 * 1024);
        const out = pushKeyboardEvent(body);
        sendJson(res, 200, { ok: true, ...out });
        return;
      }

      if (req.method === 'GET' && p === '/api/keyboard/targets') {
        sendJson(res, 200, { ok: true, ...getKeyboardTargets() });
        return;
      }

      if (req.method === 'POST' && p === '/api/keyboard/presence') {
        const body = await readJsonBody(req, 16 * 1024);
        const out = setKeyboardPresence(
          body && body.device,
          Boolean(body && body.enabled),
          body && body.deviceKey
        );
        sendJson(res, 200, { ok: true, ...out });
        return;
      }

      if (req.method === 'GET' && p === '/api/keyboard/poll') {
        const sinceParam = url.searchParams.get('since');
        const waitParam = url.searchParams.get('waitMs');
        const device = url.searchParams.get('device') || '';
        const deviceKey = url.searchParams.get('deviceKey') || '';
        const since = sinceParam !== null ? Number(sinceParam) : -1;
        const waitMs = waitParam !== null ? Number(waitParam) : 0;
        const out = await pollKeyboardEvents(since, waitMs, device, deviceKey);
        sendJson(res, 200, { ok: true, ...out });
        return;
      }

      sendJson(res, 404, { ok: false, error: 'NOT_FOUND' });
    } catch (err) {
      const status = err.statusCode || (err.code === 'E_PATH_OUTSIDE' ? 403 : err.code === 'ENOENT' ? 404 : 400);
      if (!res.headersSent) {
        sendJson(res, status, { ok: false, error: err.message });
      } else if (!res.writableEnded) {
        try { res.destroy(); } catch {}
      }
    }
  });

  server.on('upgrade', (req, socket, head) => {
    let reqPath = '/';
    try {
      reqPath = new URL(req.url || '/', 'http://127.0.0.1').pathname;
    } catch {
      reqPath = '/';
    }
    if (reqPath !== '/api/pc-audio/ws') {
      try {
        socket.end('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n');
      } catch {
        try { socket.destroy(); } catch {}
      }
      return;
    }

    const info = readPcAudioRuntime(options.stateDir);
    if (!info) {
      try {
        socket.end('HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\n\r\n');
      } catch {
        try { socket.destroy(); } catch {}
      }
      return;
    }

    const upstream = net.connect(info.port, '127.0.0.1');
    let closed = false;
    const cleanup = () => {
      if (closed) return;
      closed = true;
      try { upstream.destroy(); } catch {}
      try { socket.destroy(); } catch {}
    };

    upstream.on('error', () => {
      if (!closed && !socket.destroyed && socket.writable) {
        try {
          socket.end('HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\n\r\n');
        } catch {}
      }
      cleanup();
    });
    socket.on('error', cleanup);
    socket.on('close', cleanup);
    upstream.on('close', cleanup);

    upstream.on('connect', () => {
      const wsKey = req.headers['sec-websocket-key'] || '';
      const wsVersion = req.headers['sec-websocket-version'] || '13';
      const lines = [
        `GET /ws?t=${encodeURIComponent(info.token)} HTTP/1.1`,
        `Host: 127.0.0.1:${info.port}`,
        'Upgrade: websocket',
        'Connection: Upgrade',
        `Sec-WebSocket-Key: ${wsKey}`,
        `Sec-WebSocket-Version: ${wsVersion}`
      ];
      if (req.headers['sec-websocket-protocol']) {
        lines.push(`Sec-WebSocket-Protocol: ${req.headers['sec-websocket-protocol']}`);
      }
      if (req.headers['sec-websocket-extensions']) {
        lines.push(`Sec-WebSocket-Extensions: ${req.headers['sec-websocket-extensions']}`);
      }
      upstream.write(lines.join('\r\n') + '\r\n\r\n');
      if (head && head.length) upstream.write(head);
      socket.pipe(upstream);
      upstream.pipe(socket);
    });
  });

  server.headersTimeout = 60000;
  server.keepAliveTimeout = 65000;
  server.requestTimeout = 0;
  await new Promise((resolve) => server.listen(port, '127.0.0.1', resolve));
  const actualPort = server.address().port;

  return {
    server,
    port: actualPort,
    get shareDir() { return shareReal; },
    get inboxDir() { return inboxReal; },
    get accessMode() { return accessMode; },
    get inboxEnabled() { return inboxEnabled; },
    get shareGeneration() { return shareGeneration; },
    get shareLabel() { return shareLabel; },
    getClipboard,
    setClipboard,
    deleteClipboardItem,
    clearClipboard,
    pushKeyboardEvent,
    pollKeyboardEvents,
    getKeyboardTargets,
    setKeyboardPresence,
    reconfigure,
    async close() {
      wakeKeyboardWaiters();
      await new Promise((r) => server.close(r));
    }
  };
}

function resolvePcAudioRuntimePath(stateDirOverride) {
  const base = stateDirOverride || process.env.P2PBEAM_STATE_DIR || path.join(os.homedir(), '.p2pbeam');
  return path.join(base, 'pc-audio.runtime.json');
}

function readPcAudioRuntime(stateDirOverride) {
  try {
    const filePath = resolvePcAudioRuntimePath(stateDirOverride);
    const raw = fs.readFileSync(filePath, 'utf8').replace(/^\uFEFF/, '');
    const parsed = JSON.parse(raw);
    const port = Number(parsed && parsed.port);
    const token = typeof (parsed && parsed.token) === 'string' ? parsed.token.trim() : '';
    if (!Number.isInteger(port) || port < 1 || port > 65535 || !token) return null;
    return {
      port,
      token,
      sampleRate: Number(parsed.sampleRate) || 48000,
      channels: Number(parsed.channels) || 2,
      deviceName: typeof parsed.deviceName === 'string' ? parsed.deviceName : 'PC Audio'
    };
  } catch {
    return null;
  }
}

function checkLoopbackPort(port, timeoutMs = 400) {
  return new Promise((resolve) => {
    const s = net.connect({ host: '127.0.0.1', port });
    let done = false;
    const finish = (ok) => {
      if (done) return;
      done = true;
      try { s.destroy(); } catch {}
      resolve(ok);
    };
    s.setTimeout(timeoutMs);
    s.once('connect', () => finish(true));
    s.once('timeout', () => finish(false));
    s.once('error', () => finish(false));
  });
}

module.exports = {
  createCrc32,
  streamStoredZip,
  sanitizeFilename,
  sanitizeRelativePath,
  formatContentDisposition,
  resolveInRoot,
  createFileShareServer
};
