'use strict';

/**
 * Pure-Node RFC 4918 WebDAV handler mounted at /dav/ on top of File Share.
 * Compatible with Windows Explorer WebClient (`net use`), macOS Finder, Linux
 * GNOME Files (`dav://`) / `davfs2`, and `rclone mount` over p2pgate loopback.
 */

const crypto = require('node:crypto');
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');
const { isIgnoredEntry: defaultIsIgnoredEntry } = require('./ignore');

const DAV_PREFIX = '/dav';

const MIME_TYPES = {
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.png': 'image/png',
  '.gif': 'image/gif',
  '.webp': 'image/webp',
  '.bmp': 'image/bmp',
  '.svg': 'image/svg+xml',
  '.mp4': 'video/mp4',
  '.mov': 'video/quicktime',
  '.mkv': 'video/x-matroska',
  '.webm': 'video/webm',
  '.mp3': 'audio/mpeg',
  '.wav': 'audio/wav',
  '.m4a': 'audio/mp4',
  '.flac': 'audio/flac',
  '.ogg': 'audio/ogg',
  '.pdf': 'application/pdf',
  '.txt': 'text/plain; charset=utf-8',
  '.md': 'text/markdown; charset=utf-8',
  '.log': 'text/plain; charset=utf-8',
  '.csv': 'text/csv; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.xml': 'application/xml; charset=utf-8',
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.zip': 'application/zip',
  '.7z': 'application/x-7z-compressed',
  '.tar': 'application/x-tar',
  '.gz': 'application/gzip',
  '.apk': 'application/vnd.android.package-archive'
};

function mimeTypeFor(name) {
  const ext = path.extname(String(name || '')).toLowerCase();
  return MIME_TYPES[ext] || 'application/octet-stream';
}

function escapeXml(value) {
  return String(value == null ? '' : value)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function allowedMethods(state) {
  if (!state || !state.inboxEnabled) return 'OPTIONS, GET, HEAD, PROPFIND';
  if (!state.canManage) return 'OPTIONS, GET, HEAD, PROPFIND, PUT, MKCOL, COPY, LOCK, UNLOCK, PROPPATCH';
  return 'OPTIONS, GET, HEAD, PROPFIND, PUT, MKCOL, DELETE, MOVE, COPY, LOCK, UNLOCK, PROPPATCH';
}

function handleWebDavOptionsRoot(req, res, state) {
  res.writeHead(200, {
    DAV: '1, 2',
    'MS-Author-Via': 'DAV',
    Allow: allowedMethods(state),
    'Content-Length': '0'
  });
  res.end();
}

async function getQuotaXml(dirPath) {
  if (!dirPath || typeof fsp.statfs !== 'function') return '';
  try {
    const st = await fsp.statfs(dirPath);
    if (!st) return '';
    const bsize = Number(st.bsize || 0);
    const blocks = Number(st.blocks || 0);
    const bfree = Number(st.bfree || 0);
    const bavail = Number(st.bavail != null ? st.bavail : bfree);
    if (!Number.isFinite(bsize) || bsize <= 0 || !Number.isFinite(blocks) || blocks <= 0) return '';
    const availBytes = Math.max(0, Math.floor(bavail * bsize));
    const usedBytes = Math.max(0, Math.floor(Math.max(0, blocks - bfree) * bsize));
    return `<D:quota-available-bytes>${availBytes}</D:quota-available-bytes><D:quota-used-bytes>${usedBytes}</D:quota-used-bytes>`;
  } catch {
    return '';
  }
}

/**
 * Respond to root `PROPFIND /` queries (e.g. Windows WebClient probing `\host@port\DavWWWRoot\dav`).
 */
async function handleWebDavPropfindRoot(req, res, state) {
  await drainBody(req).catch(() => '');
  const depthHdr = String(req.headers.depth || '1').trim().toLowerCase();
  const depth = depthHdr === '0' ? 0 : 1;
  const nowIso = new Date().toISOString();
  const nowRfc = new Date().toUTCString();
  const rootLabel = (state && state.shareLabel) || 'p2pbeam';
  const quotaXml = state && state.shareReal ? await getQuotaXml(state.shareReal) : '';
  const lockSupport = state && state.inboxEnabled
    ? `<D:supportedlock><D:lockentry><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockentry></D:supportedlock>`
    : '<D:supportedlock/>';
  const buildDirResp = (href, name) =>
    `<D:response>` +
      `<D:href>${escapeXml(href)}</D:href>` +
      `<D:propstat>` +
        `<D:prop>` +
          `<D:displayname>${escapeXml(name)}</D:displayname>` +
          `<D:resourcetype><D:collection/></D:resourcetype>` +
          `<D:creationdate>${nowIso}</D:creationdate>` +
          `<D:getlastmodified>${nowRfc}</D:getlastmodified>` +
          quotaXml +
          lockSupport +
        `</D:prop>` +
        `<D:status>HTTP/1.1 200 OK</D:status>` +
      `</D:propstat>` +
    `</D:response>`;
  const entries = [buildDirResp('/', rootLabel)];
  if (depth === 1) {
    entries.push(buildDirResp('/dav/', 'dav'));
  }
  sendDavXml(
    res,
    207,
    `<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">${entries.join('')}</D:multistatus>`
  );
}

function parseDavRelPath(pathname, prefix = DAV_PREFIX) {
  const cleanPrefix = prefix.endsWith('/') ? prefix.slice(0, -1) : prefix;
  if (pathname === cleanPrefix || pathname === cleanPrefix + '/') return '';
  if (!pathname.startsWith(cleanPrefix + '/')) {
    const e = new Error('NOT_WEBDAV_PATH');
    e.statusCode = 404;
    throw e;
  }
  const rawTail = pathname.slice(cleanPrefix.length + 1);
  if (!rawTail) return '';
  const segments = [];
  for (const part of rawTail.split('/')) {
    if (!part) continue;
    let decoded;
    try {
      decoded = decodeURIComponent(part);
    } catch {
      const e = new Error('INVALID_URI_ENCODING');
      e.statusCode = 400;
      throw e;
    }
    if (!decoded || decoded.includes('\0') || decoded.includes('/') || decoded.includes('\\') || decoded === '.' || decoded === '..') {
      const e = new Error('FORBIDDEN_PATH');
      e.statusCode = 403;
      throw e;
    }
    segments.push(decoded);
  }
  return segments.join('/');
}

function encodeHrefPath(relPath, isDir, prefix = DAV_PREFIX) {
  const cleanPrefix = prefix.endsWith('/') ? prefix.slice(0, -1) : prefix;
  if (!relPath) return cleanPrefix + '/';
  const encoded = relPath.split('/').filter(Boolean).map((s) => encodeURIComponent(s)).join('/');
  return `${cleanPrefix}/${encoded}${isDir ? '/' : ''}`;
}

function makeEtag(st) {
  return `"${Number(st.size || 0).toString(16)}-${Math.round(Number(st.mtimeMs || 0)).toString(16)}"`;
}

function buildPropResponseXml(href, displayName, st, inboxEnabled, extraPropXml = '') {
  const isDir = st.isDirectory();
  const mtime = new Date(st.mtimeMs || Date.now());
  const ctime = new Date(st.birthtimeMs || st.mtimeMs || Date.now());
  const lockSupport = inboxEnabled
    ? `<D:supportedlock><D:lockentry><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockentry></D:supportedlock>`
    : '<D:supportedlock/>';
  const resType = isDir ? '<D:resourcetype><D:collection/></D:resourcetype>' : '<D:resourcetype/>';
  const fileProps = isDir
    ? ''
    : `<D:getcontentlength>${Number(st.size || 0)}</D:getcontentlength><D:getcontenttype>${escapeXml(mimeTypeFor(displayName))}</D:getcontenttype>`;

  return `<D:response>` +
    `<D:href>${escapeXml(href)}</D:href>` +
    `<D:propstat>` +
      `<D:prop>` +
        `<D:displayname>${escapeXml(displayName)}</D:displayname>` +
        resType +
        `<D:creationdate>${ctime.toISOString()}</D:creationdate>` +
        `<D:getlastmodified>${mtime.toUTCString()}</D:getlastmodified>` +
        `<D:getetag>${escapeXml(makeEtag(st))}</D:getetag>` +
        fileProps +
        extraPropXml +
        lockSupport +
      `</D:prop>` +
      `<D:status>HTTP/1.1 200 OK</D:status>` +
    `</D:propstat>` +
  `</D:response>`;
}

function drainBody(req, maxBytes = 64 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', (c) => {
      size += c.length;
      if (size > maxBytes) {
        const e = new Error('BODY_TOO_LARGE');
        e.statusCode = 413;
        reject(e);
        req.destroy();
        return;
      }
      chunks.push(c);
    });
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
    req.on('error', reject);
  });
}

async function lstatOrNull(p) {
  try {
    return await fsp.lstat(p);
  } catch (err) {
    if (err && err.code === 'ENOENT') return null;
    throw err;
  }
}

function sendDavText(res, status, msg = '', extraHeaders = {}) {
  const buf = Buffer.from(String(msg || ''), 'utf8');
  res.writeHead(status, Object.assign({
    'Content-Type': 'text/plain; charset=utf-8',
    'Content-Length': buf.length,
    'Cache-Control': 'no-store'
  }, extraHeaders));
  res.end(buf);
}

function sendDavXml(res, status, xml, extraHeaders = {}) {
  const buf = Buffer.from(xml, 'utf8');
  res.writeHead(status, Object.assign({
    'Content-Type': 'application/xml; charset=utf-8',
    'Content-Length': buf.length,
    'Cache-Control': 'no-store',
    DAV: '1, 2'
  }, extraHeaders));
  res.end(buf);
}

async function handleWebDavRequest(req, res, url, ctx) {
  const state = ctx.getState();
  const prefix = ctx.davPrefix || DAV_PREFIX;
  const method = String(req.method || 'GET').toUpperCase();

  if (method === 'OPTIONS') {
    handleWebDavOptionsRoot(req, res, state);
    return;
  }

  const rel = parseDavRelPath(ctx.rawPathname || url.pathname, prefix);
  const target = rel ? ctx.resolveInRoot(state.shareReal, rel) : state.shareReal;

  if (method === 'PROPFIND') {
    await drainBody(req).catch(() => '');
    const depthHdr = String(req.headers.depth || '1').trim().toLowerCase();
    const depth = depthHdr === '0' ? 0 : 1;
    const lst = await lstatOrNull(target);
    if (!lst) {
      sendDavText(res, 404, 'Not Found');
      return;
    }
    if (lst.isSymbolicLink()) {
      sendDavText(res, 403, 'Symlink Forbidden');
      return;
    }
    const entriesXml = [];
    const rootDisplay = rel ? path.basename(target) : (state.shareLabel || 'p2pbeam');
    const quotaXml = (!rel && lst.isDirectory()) ? await getQuotaXml(state.shareReal) : '';
    entriesXml.push(buildPropResponseXml(encodeHrefPath(rel, lst.isDirectory(), prefix), rootDisplay, lst, state.inboxEnabled, quotaXml));

    if (lst.isDirectory() && depth === 1) {
      const isIgnored = typeof ctx.isIgnoredEntry === 'function' ? ctx.isIgnoredEntry : defaultIsIgnoredEntry;
      const dirItems = (await fsp.readdir(target, { withFileTypes: true }))
        .filter((ent) => !isIgnored(ent.name));
      const BATCH_SIZE = 32;
      for (let i = 0; i < dirItems.length; i += BATCH_SIZE) {
        const batch = dirItems.slice(i, i + BATCH_SIZE);
        const batchXml = await Promise.all(batch.map(async (ent) => {
          const childPath = path.join(target, ent.name);
          const cst = await lstatOrNull(childPath);
          if (!cst || cst.isSymbolicLink()) return '';
          const childRel = rel ? `${rel}/${ent.name}` : ent.name;
          return buildPropResponseXml(encodeHrefPath(childRel, cst.isDirectory(), prefix), ent.name, cst, state.inboxEnabled);
        }));
        for (const itemXml of batchXml) {
          if (itemXml) entriesXml.push(itemXml);
        }
      }
    }

    const xml = `<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">${entriesXml.join('')}</D:multistatus>`;
    sendDavXml(res, 207, xml);
    return;
  }

  if (method === 'GET' || method === 'HEAD') {
    const lst = await lstatOrNull(target);
    if (!lst) {
      sendDavText(res, 404, 'Not Found');
      return;
    }
    if (lst.isSymbolicLink()) {
      sendDavText(res, 403, 'Symlink Forbidden');
      return;
    }
    if (lst.isDirectory()) {
      res.writeHead(200, {
        'Content-Type': 'text/plain; charset=utf-8',
        'Content-Length': '0',
        ETag: makeEtag(lst),
        'Last-Modified': new Date(lst.mtimeMs || Date.now()).toUTCString()
      });
      res.end();
      return;
    }
    if (!lst.isFile()) {
      sendDavText(res, 404, 'Not Found');
      return;
    }

    const total = Number(lst.size || 0);
    const commonHeaders = {
      'Content-Type': mimeTypeFor(path.basename(target)),
      'Accept-Ranges': 'bytes',
      ETag: makeEtag(lst),
      'Last-Modified': new Date(lst.mtimeMs || Date.now()).toUTCString(),
      'Cache-Control': 'no-store'
    };

    const trackStreamDownload = (rs, startOffset) => {
      if (method !== 'GET' || total <= 0) return;
      let recorded = false;
      let sentBytes = 0;
      const threshold = Math.min(total, 512 * 1024);
      const tryRecord = (completed) => {
        if (recorded) return;
        if (completed ? (startOffset === 0 && sentBytes >= total) : (sentBytes > threshold)) {
          recorded = true;
          ctx.recordTransfer('download', rel, total, null);
        }
      };
      rs.on('data', (chunk) => {
        sentBytes += chunk.length;
        tryRecord(false);
      });
      rs.on('end', () => tryRecord(true));
    };

    const rangeHdr = String(req.headers.range || '');
    const m = rangeHdr.match(/^bytes=(\d+)-(\d*)$/i);
    if (m && total > 0) {
      const start = Number(m[1]);
      const end = m[2] ? Math.min(total - 1, Number(m[2])) : (total - 1);
      if (!Number.isFinite(start) || !Number.isFinite(end) || start < 0 || start >= total || end < start) {
        res.writeHead(416, { 'Content-Range': `bytes */${total}` });
        res.end();
        return;
      }
      const len = end - start + 1;
      res.writeHead(206, Object.assign({}, commonHeaders, {
        'Content-Range': `bytes ${start}-${end}/${total}`,
        'Content-Length': len
      }));
      if (method === 'HEAD') { res.end(); return; }
      const rs = fs.createReadStream(target, { start, end });
      trackStreamDownload(rs, start);
      rs.on('error', () => { if (!res.headersSent) res.writeHead(500); res.end(); });
      res.on('close', () => rs.destroy());
      rs.pipe(res);
      return;
    }

    res.writeHead(200, Object.assign({}, commonHeaders, { 'Content-Length': total }));
    if (method === 'HEAD' || total === 0) { res.end(); return; }
    const rs = fs.createReadStream(target);
    trackStreamDownload(rs, 0);
    rs.on('error', () => { if (!res.headersSent) res.writeHead(500); res.end(); });
    res.on('close', () => rs.destroy());
    rs.pipe(res);
    return;
  }

  if (method === 'PUT') {
    if (!state.inboxEnabled) {
      await drainBody(req).catch(() => {});
      sendDavText(res, 403, 'Read-Only Share');
      return;
    }
    if (!rel) {
      await drainBody(req).catch(() => {});
      sendDavText(res, 403, 'Cannot PUT to root');
      return;
    }
    const existing = await lstatOrNull(target);
    if (existing) {
      if (existing.isSymbolicLink() || existing.isDirectory()) {
        await drainBody(req).catch(() => {});
        sendDavText(res, 409, 'Conflict');
        return;
      }
      // In 'upload' mode, refuse overwriting non-empty files; allow 0-byte WebClient placeholders.
      if (!state.canManage && Number(existing.size || 0) > 0) {
        await drainBody(req).catch(() => {});
        sendDavText(res, 403, 'Overwrite requires Full access mode');
        return;
      }
    }

    const declaredLen = Number(req.headers['content-length'] || 0);
    if (Number.isFinite(declaredLen) && declaredLen > 0) {
      if (declaredLen > state.maxFileBytes || !ctx.checkDailyQuota(declaredLen)) {
        await drainBody(req).catch(() => {});
        sendDavText(res, 413, 'Payload Too Large / Quota Exceeded');
        return;
      }
    }

    const parentDir = path.dirname(target);
    const parentSt = await lstatOrNull(parentDir);
    if (!parentSt || !parentSt.isDirectory() || parentSt.isSymbolicLink()) {
      await drainBody(req).catch(() => {});
      sendDavText(res, 409, 'Parent Collection Missing');
      return;
    }

    const tmpPath = path.join(parentDir, `.tmp-dav-${process.pid}-${crypto.randomBytes(6).toString('hex')}`);
    let written = 0;
    let aborted = false;
    let ws;
    try {
      ws = fs.createWriteStream(tmpPath, { flags: 'wx' });
      await new Promise((resolve, reject) => {
        const failStream = (statusCode, message) => {
          if (aborted) return;
          aborted = true;
          const e = new Error(message);
          e.statusCode = statusCode;
          try { req.destroy(); } catch {}
          try { ws.destroy(); } catch {}
          reject(e);
        };
        ws.on('error', (err) => failStream(500, err.message));
        req.on('aborted', () => failStream(499, 'Client aborted'));
        req.on('error', (err) => failStream(400, err.message));
        req.on('data', (chunk) => {
          if (aborted) return;
          written += chunk.length;
          if (written > state.maxFileBytes || !ctx.checkDailyQuota(written)) {
            failStream(413, 'Payload Too Large / Quota Exceeded');
            return;
          }
          if (!ws.write(chunk)) {
            req.pause();
            ws.once('drain', () => { if (!aborted) req.resume(); });
          }
        });
        req.on('end', () => {
          if (aborted) return;
          ws.end(() => resolve());
        });
      });

      await fsp.rename(tmpPath, target);
      const finalSt = await fsp.lstat(target);
      if (written > 0) {
        ctx.addDailyUsedBytes(written);
        ctx.recordTransfer('upload', rel, written, null);
      }
      res.writeHead(existing ? 204 : 201, {
        ETag: makeEtag(finalSt),
        'Content-Length': '0'
      });
      res.end();
    } catch (err) {
      try { if (ws) ws.destroy(); } catch {}
      try { if (fs.existsSync(tmpPath)) fs.unlinkSync(tmpPath); } catch {}
      if (!res.headersSent) {
        sendDavText(res, err.statusCode || 500, err.message || 'PUT failed');
      }
    }
    return;
  }

  if (method === 'MKCOL') {
    const body = await drainBody(req).catch(() => '');
    if (!state.inboxEnabled) {
      sendDavText(res, 403, 'Read-Only Share');
      return;
    }
    if (body && body.trim().length > 0) {
      sendDavText(res, 415, 'Unsupported Media Type');
      return;
    }
    if (!rel) {
      sendDavText(res, 405, 'Collection Already Exists');
      return;
    }
    const existing = await lstatOrNull(target);
    if (existing) {
      sendDavText(res, 405, 'Already Exists');
      return;
    }
    const parentSt = await lstatOrNull(path.dirname(target));
    if (!parentSt || !parentSt.isDirectory()) {
      sendDavText(res, 409, 'Parent Missing');
      return;
    }
    await fsp.mkdir(target);
    ctx.recordTransfer('mkdir', rel, 0, null);
    sendDavText(res, 201, 'Created');
    return;
  }

  if (method === 'DELETE') {
    await drainBody(req).catch(() => '');
    if (!state.canManage) {
      sendDavText(res, 403, 'Full Access Required for DELETE');
      return;
    }
    if (!rel) {
      sendDavText(res, 403, 'Cannot Delete Root');
      return;
    }
    const lst = await lstatOrNull(target);
    if (!lst) {
      sendDavText(res, 404, 'Not Found');
      return;
    }
    if (lst.isSymbolicLink()) {
      sendDavText(res, 403, 'Symlink Forbidden');
      return;
    }
    await fsp.rm(target, { recursive: true, force: false });
    ctx.recordTransfer('delete', rel, 0, null);
    res.writeHead(204, { 'Content-Length': '0' });
    res.end();
    return;
  }

  if (method === 'MOVE' || method === 'COPY') {
    await drainBody(req).catch(() => '');
    const isMove = method === 'MOVE';
    if (isMove && !state.canManage) {
      sendDavText(res, 403, 'Full Access Required for MOVE');
      return;
    }
    if (!isMove && !state.inboxEnabled) {
      sendDavText(res, 403, 'Read-Only Share');
      return;
    }
    if (!rel) {
      sendDavText(res, 403, 'Cannot Move/Copy Root');
      return;
    }
    const destHdr = req.headers.destination;
    if (!destHdr) {
      sendDavText(res, 400, 'Missing Destination');
      return;
    }
    let destPathname;
    try {
      destPathname = new URL(String(destHdr), 'http://127.0.0.1').pathname;
    } catch {
      sendDavText(res, 400, 'Invalid Destination');
      return;
    }
    const dstRel = parseDavRelPath(destPathname, prefix);
    if (!dstRel || dstRel === rel) {
      sendDavText(res, 403, 'Invalid Destination Path');
      return;
    }
    const dstPath = ctx.resolveInRoot(state.shareReal, dstRel);
    const srcLst = await lstatOrNull(target);
    if (!srcLst) {
      sendDavText(res, 404, 'Source Not Found');
      return;
    }
    if (srcLst.isSymbolicLink()) {
      sendDavText(res, 403, 'Symlink Forbidden');
      return;
    }
    const dstParent = await lstatOrNull(path.dirname(dstPath));
    if (!dstParent || !dstParent.isDirectory()) {
      sendDavText(res, 409, 'Destination Parent Missing');
      return;
    }
    const overwrite = String(req.headers.overwrite || 'T').trim().toUpperCase() !== 'F';
    const dstExisting = await lstatOrNull(dstPath);
    if (dstExisting) {
      if (!overwrite) {
        sendDavText(res, 412, 'Destination Exists');
        return;
      }
      if (!state.canManage) {
        sendDavText(res, 403, 'Overwrite Requires Full Access');
        return;
      }
      await fsp.rm(dstPath, { recursive: true, force: false });
    }

    if (isMove) {
      await fsp.rename(target, dstPath);
      ctx.recordTransfer('rename', `${rel} -> ${dstRel}`, 0, null);
    } else {
      await fsp.cp(target, dstPath, { recursive: true, force: true, dereference: false });
      ctx.recordTransfer('copy', `${rel} -> ${dstRel}`, srcLst.isFile() ? Number(srcLst.size || 0) : 0, null);
    }
    res.writeHead(dstExisting ? 204 : 201, { 'Content-Length': '0' });
    res.end();
    return;
  }

  if (method === 'LOCK') {
    await drainBody(req).catch(() => '');
    if (!state.inboxEnabled) {
      sendDavText(res, 403, 'Read-Only Share');
      return;
    }
    const lockToken = `opaquelocktoken:${crypto.randomUUID()}`;
    const lst = await lstatOrNull(target);
    const isDir = lst ? lst.isDirectory() : false;
    const href = encodeHrefPath(rel, isDir, prefix);
    const xml = `<?xml version="1.0" encoding="utf-8"?>` +
      `<D:prop xmlns:D="DAV:"><D:lockdiscovery><D:activelock>` +
      `<D:locktype><D:write/></D:locktype>` +
      `<D:lockscope><D:exclusive/></D:lockscope>` +
      `<D:depth>0</D:depth>` +
      `<D:owner><D:href>p2pbeam</D:href></D:owner>` +
      `<D:timeout>Second-3600</D:timeout>` +
      `<D:locktoken><D:href>${escapeXml(lockToken)}</D:href></D:locktoken>` +
      `<D:lockroot><D:href>${escapeXml(href)}</D:href></D:lockroot>` +
      `</D:activelock></D:lockdiscovery></D:prop>`;
    sendDavXml(res, 200, xml, { 'Lock-Token': `<${lockToken}>` });
    return;
  }

  if (method === 'UNLOCK') {
    await drainBody(req).catch(() => '');
    res.writeHead(204, { 'Content-Length': '0' });
    res.end();
    return;
  }

  if (method === 'PROPPATCH') {
    const body = await drainBody(req).catch(() => '');
    if (!state.inboxEnabled) {
      sendDavText(res, 403, 'Read-Only Share');
      return;
    }
    const lst = await lstatOrNull(target);
    if (!lst) {
      sendDavText(res, 404, 'Not Found');
      return;
    }
    const propNames = [];
    const propRe = /<([A-Za-z0-9_-]+(?::[A-Za-z0-9_-]+)?)[\s/>]/g;
    const blockMatch = body.match(/<(?:[A-Za-z0-9_-]+:)?prop\b[^>]*>([\s\S]*?)<\/(?:[A-Za-z0-9_-]+:)?prop>/i);
    if (blockMatch) {
      let m;
      while ((m = propRe.exec(blockMatch[1])) !== null) {
        const tag = m[1];
        if (!tag.startsWith('/') && !propNames.includes(tag) && propNames.length < 24) {
          propNames.push(tag);
        }
      }
    }
    const propsXml = propNames.length
      ? propNames.map((t) => `<${t.includes(':') ? t.split(':')[1] : t}/>`).join('')
      : '<D:displayname/>';
    const href = encodeHrefPath(rel, lst.isDirectory(), prefix);
    const xml = `<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:"><D:response><D:href>${escapeXml(href)}</D:href><D:propstat><D:prop>${propsXml}</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>`;
    sendDavXml(res, 207, xml);
    return;
  }

  res.writeHead(405, {
    Allow: allowedMethods(state),
    'Content-Length': '0'
  });
  res.end();
}

module.exports = {
  DAV_PREFIX,
  handleWebDavOptionsRoot,
  handleWebDavPropfindRoot,
  handleWebDavRequest
};
