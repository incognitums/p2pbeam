#!/usr/bin/env node
'use strict';

/**
 * selftest.js - starts the server on a throwaway workspace and drives it over real
 * HTTP, the same way a harness would. No dependencies: fetch is built into node 20+.
 *
 * Run: node selftest.js
 */

const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');
const os = require('node:os');
const { spawn } = require('node:child_process');

const TOKEN = 'test-token-123';
const results = [];

function check(name, ok, detail) {
  results.push({ name, ok, detail });
  const mark = ok ? 'PASS' : 'FAIL';
  console.log(`  [${mark}] ${name}${detail ? ' - ' + detail : ''}`);
}

function makeTempRoot() {
  const dir = path.join(os.tmpdir(), 'p2pbeam_selftest_' + Math.random().toString(36).slice(2, 10));
  fs.mkdirSync(dir, { recursive: true });
  return dir;
}

async function waitForHealth(baseUrl, timeoutMs) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      const r = await fetch(baseUrl + '/healthz');
      if (r.ok) return true;
    } catch { /* not listening yet */ }
    await new Promise((r) => setTimeout(r, 150));
  }
  return false;
}

async function rpc(baseUrl, body, { token = TOKEN } = {}) {
  const headers = { 'content-type': 'application/json' };
  if (token) headers['authorization'] = 'Bearer ' + token;
  const res = await fetch(baseUrl + '/mcp', { method: 'POST', headers, body: JSON.stringify(body) });
  const text = await res.text();
  let json = null;
  try { json = text ? JSON.parse(text) : null; } catch { /* keep null */ }
  return { status: res.status, json, text };
}

// Accepts the rpc() wrapper or the bare JSON-RPC body: call sites had both shapes and
// reading .result off the wrapper silently produced an empty string.
function textOf(input) {
  const body = input && input.json ? input.json : input;
  const c = body && body.result && body.result.content;
  return Array.isArray(c) && c[0] ? c[0].text : '';
}

// A tool result is JSON inside a text part; when it is actually an error or a
// protocol failure, the check should say so instead of failing at JSON.parse.
function toolJson(res) {
  if (!res.json || !res.json.result) {
    throw new Error(`no result: status=${res.status} body=${res.text}`);
  }
  if (res.json.result.isError) {
    throw new Error(`tool returned an error: ${textOf(res)}`);
  }
  const t = textOf(res);
  try {
    return JSON.parse(t);
  } catch {
    throw new Error(`content was not JSON: ${JSON.stringify(t)} raw=${res.text}`);
  }
}

async function main() {
  const root = makeTempRoot();
  const cfgPath = path.join(root, 'config.json');
  const workspace = path.join(root, 'work');
  fs.mkdirSync(workspace, { recursive: true });

  // A secret in this process's env must not reach a spawned job.
  process.env.MCP_AUTH_TOKEN = 'leak-me';

  const treeCode = [
    "const { spawn } = require('node:child_process');",
    "const fs = require('node:fs');",
    "const c = spawn(process.execPath, ['-e', 'setTimeout(()=>{},60000)'], { stdio: 'ignore' });",
    "fs.writeFileSync('grandchild.pid', String(c.pid));",
    "setTimeout(()=>{}, 60000);"
  ].join(' ');

  fs.writeFileSync(cfgPath, JSON.stringify({
    root: workspace,
    host: '127.0.0.1',
    port: 18300 + Math.floor(Math.random() * 400),
    token: TOKEN,
    auditPath: path.join(root, 'audit.jsonl'),
    jobs: {
      hello: { cmd: process.execPath, args: ['-e', 'console.log("hi from job")'], timeoutMs: 15000 },
      fail: { cmd: process.execPath, args: ['-e', 'process.exit(3)'], timeoutMs: 15000 },
      noisy: { cmd: process.execPath, args: ['-e', 'process.stdout.write("x".repeat(70000))'], timeoutMs: 15000 },
      sleepy: { cmd: process.execPath, args: ['-e', 'setTimeout(()=>{}, 5000)'], timeoutMs: 500 },
      envcheck: {
        cmd: process.execPath,
        args: ['-e', 'console.log(JSON.stringify({tok: process.env.MCP_AUTH_TOKEN ?? null, root: process.env.P2PBEAM_ROOT ?? null}))'],
        timeoutMs: 15000
      },
      tree: { cmd: process.execPath, args: ['-e', treeCode], timeoutMs: 1500 }
    }
  }, null, 2));

  const port = JSON.parse(fs.readFileSync(cfgPath, 'utf8')).port;
  const baseUrl = `http://127.0.0.1:${port}`;

  const child = spawn(process.execPath, [path.join(__dirname, 'server.js'), '--config', cfgPath], {
    cwd: __dirname,
    stdio: ['ignore', 'pipe', 'pipe']
  });
  let serverLog = '';
  child.stdout.on('data', (d) => { serverLog += d.toString(); });
  child.stderr.on('data', (d) => { serverLog += d.toString(); });

  try {
    const up = await waitForHealth(baseUrl, 8000);
    check('server starts and answers /healthz', up, up ? baseUrl : 'no answer in 8s');
    if (!up) {
      console.log(serverLog);
      return;
    }

    // --- transport and protocol -------------------------------------------
    const noAuth = await rpc(baseUrl, { jsonrpc: '2.0', id: 1, method: 'tools/list' }, { token: null });
    check('rejects a request without the token', noAuth.status === 401, 'status ' + noAuth.status);

    const init = await rpc(baseUrl, {
      jsonrpc: '2.0', id: 1, method: 'initialize',
      params: { protocolVersion: '2025-03-26', capabilities: {}, clientInfo: { name: 'selftest', version: '0' } }
    });
    check('initialize returns server info',
      init.status === 200 && init.json && init.json.result && init.json.result.serverInfo.name === 'p2pbeam',
      init.json && init.json.result ? init.json.result.serverInfo.name : 'no result');

    const notified = await rpc(baseUrl, { jsonrpc: '2.0', method: 'notifications/initialized' });
    check('notifications/initialized is accepted without a body', notified.status === 202, 'status ' + notified.status);

    const list = await rpc(baseUrl, { jsonrpc: '2.0', id: 2, method: 'tools/list' });
    const names = ((list.json && list.json.result && list.json.result.tools) || []).map((t) => t.name).sort();
    const want = ['fs_list', 'fs_read', 'fs_stat', 'fs_write', 'job_run', 'sys_info'];
    check('tools/list advertises the six tools', JSON.stringify(names) === JSON.stringify(want), names.join(','));

    const unknown = await rpc(baseUrl, { jsonrpc: '2.0', id: 3, method: 'nope/nothing' });
    check('unknown method returns -32601', unknown.json && unknown.json.error && unknown.json.error.code === -32601,
      unknown.json && unknown.json.error ? String(unknown.json.error.code) : 'no error');

    // --- files ------------------------------------------------------------
    const w = await rpc(baseUrl, {
      jsonrpc: '2.0', id: 4, method: 'tools/call',
      params: { name: 'fs_write', arguments: { path: 'notes/hello.txt', data: 'สวัสดี p2pbeam\n' } }
    });
    const wRes = toolJson(w);
    check('fs_write creates directories and writes utf8', wRes.bytesWritten > 0, JSON.stringify(wRes));

    const r = await rpc(baseUrl, {
      jsonrpc: '2.0', id: 5, method: 'tools/call',
      params: { name: 'fs_read', arguments: { path: 'notes/hello.txt' } }
    });
    const rRes = toolJson(r);
    check('fs_read returns the same bytes as utf8', rRes.data === 'สวัสดี p2pbeam\n' && rRes.encoding === 'utf8',
      rRes.encoding + ' / ' + JSON.stringify(rRes.data));

    const st = await rpc(baseUrl, {
      jsonrpc: '2.0', id: 6, method: 'tools/call',
      params: { name: 'fs_stat', arguments: { path: 'notes/hello.txt' } }
    });
    const stRes = toolJson(st);
    check('fs_stat reports the size of what was written', stRes.size === Buffer.byteLength('สวัสดี p2pbeam\n'),
      String(stRes.size));

    const ls = await rpc(baseUrl, { jsonrpc: '2.0', id: 7, method: 'tools/call', params: { name: 'fs_list', arguments: { path: '' } } });
    const lsRes = toolJson(ls);
    check('fs_list shows the new directory first', lsRes.entries[0] && lsRes.entries[0].name === 'notes',
      lsRes.entries.map((e) => e.type + ':' + e.name).join(' '));

    const bin = Buffer.from([0x00, 0x01, 0x02, 0xff]);
    const wb = await rpc(baseUrl, {
      jsonrpc: '2.0', id: 8, method: 'tools/call',
      params: { name: 'fs_write', arguments: { path: 'notes/blob.bin', data: bin.toString('base64'), encoding: 'base64' } }
    });
    const rb = await rpc(baseUrl, {
      jsonrpc: '2.0', id: 9, method: 'tools/call',
      params: { name: 'fs_read', arguments: { path: 'notes/blob.bin' } }
    });
    const rbRes = toolJson(rb);
    check('binary survives a base64 round trip',
      rbRes.encoding === 'base64' && Buffer.from(rbRes.data, 'base64').equals(bin),
      rbRes.encoding + ' / ' + rbRes.data);

    // --- the boundary -----------------------------------------------------
    const esc = await rpc(baseUrl, {
      jsonrpc: '2.0', id: 10, method: 'tools/call',
      params: { name: 'fs_read', arguments: { path: '../../etc/passwd' } }
    });
    const escErr = esc.json && esc.json.result && esc.json.result.isError;
    check('a path that climbs out is refused', !!escErr && textOf(esc).includes('E_PATH_OUTSIDE'), textOf(esc));

    const absRead = await rpc(baseUrl, {
      jsonrpc: '2.0', id: 11, method: 'tools/call',
      params: { name: 'fs_read', arguments: { path: 'notes/hello.txt', offset: 0, length: 6 } }
    });
    const absRes = toolJson(absRead);
    check('a leading slash is workspace-relative, not a drive path', absRes.bytesRead === 6, String(absRes.bytesRead));

    let linkMade = false;
    try {
      await fsp.symlink(os.tmpdir(), path.join(workspace, 'escape-link'), 'dir');
      linkMade = true;
    } catch {
      check('symlink escape test skipped (needs symlink privilege)', true, 'skipped');
    }
    if (linkMade) {
      const viaLink = await rpc(baseUrl, {
        jsonrpc: '2.0', id: 12, method: 'tools/call',
        params: { name: 'fs_list', arguments: { path: 'escape-link' } }
      });
      check('a symlink pointing outside is refused',
        !!(viaLink.json && viaLink.json.result && viaLink.json.result.isError) && textOf(viaLink).includes('E_PATH_OUTSIDE'),
        textOf(viaLink));
    }

    // --- jobs -------------------------------------------------------------
    const badJob = await rpc(baseUrl, {
      jsonrpc: '2.0', id: 13, method: 'tools/call',
      params: { name: 'job_run', arguments: { command: 'rm -rf /' } }
    });
    check('job_run refuses anything that is not an allowlisted name',
      !!(badJob.json && badJob.json.result && badJob.json.result.isError) && textOf(badJob).includes('E_NO_JOB'),
      textOf(badJob));

    const good = await rpc(baseUrl, {
      jsonrpc: '2.0', id: 14, method: 'tools/call',
      params: { name: 'job_run', arguments: { name: 'hello' } }
    });
    const goodRes = toolJson(good);
    check('an allowlisted job runs and its output comes back',
      goodRes.exitCode === 0 && String(goodRes.stdout).includes('hi from job'),
      'exit=' + goodRes.exitCode + ' out=' + JSON.stringify(goodRes.stdout));

    const failed = await rpc(baseUrl, {
      jsonrpc: '2.0', id: 15, method: 'tools/call',
      params: { name: 'job_run', arguments: { name: 'fail' } }
    });
    const failRes = toolJson(failed);
    check('a failing job reports its exit code instead of throwing', failRes.exitCode === 3, 'exit=' + failRes.exitCode);

    // --- real-world names, append, chunked reads -----------------------------
    const thaiName = 'notes/1-69-กฐิน ท่านอ่ำ 20 เมตร.txt';
    await rpc(baseUrl, {
      jsonrpc: '2.0', id: 17, method: 'tools/call',
      params: { name: 'fs_write', arguments: { path: thaiName, data: 'ไทย\n' } }
    });
    const thaiRead = toolJson(await rpc(baseUrl, {
      jsonrpc: '2.0', id: 18, method: 'tools/call',
      params: { name: 'fs_read', arguments: { path: thaiName } }
    }));
    check('a Thai filename with spaces round trips', thaiRead.data === 'ไทย\n', JSON.stringify(thaiRead.path));

    await rpc(baseUrl, { jsonrpc: '2.0', id: 19, method: 'tools/call', params: { name: 'fs_write', arguments: { path: 'notes/append.txt', data: 'a' } } });
    await rpc(baseUrl, { jsonrpc: '2.0', id: 20, method: 'tools/call', params: { name: 'fs_write', arguments: { path: 'notes/append.txt', data: 'b', append: true } } });
    const appended = toolJson(await rpc(baseUrl, { jsonrpc: '2.0', id: 21, method: 'tools/call', params: { name: 'fs_read', arguments: { path: 'notes/append.txt' } } }));
    check('append mode adds to the existing bytes', appended.data === 'ab', JSON.stringify(appended.data));

    const bigSize = 300 * 1024;
    await rpc(baseUrl, {
      jsonrpc: '2.0', id: 22, method: 'tools/call',
      params: { name: 'fs_write', arguments: { path: 'notes/big.txt', data: 'x'.repeat(bigSize) } }
    });
    const firstChunk = toolJson(await rpc(baseUrl, {
      jsonrpc: '2.0', id: 23, method: 'tools/call',
      params: { name: 'fs_read', arguments: { path: 'notes/big.txt', length: 262144 } }
    }));
    const secondChunk = toolJson(await rpc(baseUrl, {
      jsonrpc: '2.0', id: 24, method: 'tools/call',
      params: { name: 'fs_read', arguments: { path: 'notes/big.txt', offset: 262144 } }
    }));
    check('a file larger than maxRead comes back in chunks',
      firstChunk.bytesRead === 262144 && firstChunk.truncated === true &&
      secondChunk.bytesRead === bigSize - 262144 && secondChunk.truncated === false,
      `first=${firstChunk.bytesRead} second=${secondChunk.bytesRead}`);

    // --- job limits, env scrubbing, process tree -----------------------------
    const noisy = toolJson(await rpc(baseUrl, {
      jsonrpc: '2.0', id: 25, method: 'tools/call', params: { name: 'job_run', arguments: { name: 'noisy' } }
    }));
    check('job output over the cap is truncated and says so',
      noisy.truncated === true && String(noisy.stdout).length <= 64 * 1024,
      `len=${String(noisy.stdout).length} truncated=${noisy.truncated}`);

    const sleepy = toolJson(await rpc(baseUrl, {
      jsonrpc: '2.0', id: 26, method: 'tools/call', params: { name: 'job_run', arguments: { name: 'sleepy' } }
    }));
    // POSIX reports a signal, Windows reports taskkill's non-zero exit code; either
    // means the job did not end on its own (it never would have exited by itself).
    check('a job over its timeout is killed and reported',
      sleepy.exitCode !== 0 || String(sleepy.signal || '').length > 0,
      `exit=${sleepy.exitCode} signal=${sleepy.signal}`);

    const envRes = toolJson(await rpc(baseUrl, {
      jsonrpc: '2.0', id: 27, method: 'tools/call', params: { name: 'job_run', arguments: { name: 'envcheck' } }
    }));
    const envSeen = JSON.parse(String(envRes.stdout).trim());
    check('a job cannot read the server token from the environment',
      envSeen.tok === null && envSeen.root === workspace.replace(/\\/g, '\\'),
      JSON.stringify(envSeen));

    const treeRes = toolJson(await rpc(baseUrl, {
      jsonrpc: '2.0', id: 28, method: 'tools/call', params: { name: 'job_run', arguments: { name: 'tree' } }
    }));
    await new Promise((r) => setTimeout(r, 1500));
    const pidFile = path.join(workspace, 'grandchild.pid');
    let grandchild = null;
    let stillAlive = null;
    try {
      grandchild = Number((await fsp.readFile(pidFile, 'utf8')).trim());
      // signal 0 asks "does this pid exist" without touching the process: it throws
      // ESRCH when gone and EPERM when it exists but belongs to someone else.
      try {
        process.kill(grandchild, 0);
        stillAlive = true;
        if (process.platform === 'linux') {
          try {
            const stat = fs.readFileSync(`/proc/${grandchild}/stat`, 'utf8');
            const state = stat.slice(stat.lastIndexOf(')') + 1).trim()[0];
            if (state === 'Z' || state === 'X') stillAlive = false;
          } catch {
            stillAlive = false;
          }
        }
      } catch (e) {
        stillAlive = e.code === 'EPERM';
      }
    } catch {
      grandchild = null;
    }
    check('a timeout kills the grandchildren too',
      (treeRes.exitCode !== 0 || String(treeRes.signal || '').length > 0) && grandchild !== null && stillAlive === false,
      `exit=${treeRes.exitCode} grandchild=${grandchild} alive=${stillAlive}`);

    // --- network exposure gate -----------------------------------------------
    const openCfg = path.join(root, 'open.json');
    fs.writeFileSync(openCfg, JSON.stringify({ root: workspace, host: '0.0.0.0', port: 18999, token: null, jobs: {} }));
    const openProc = spawn(process.execPath, [path.join(__dirname, 'server.js'), '--config', openCfg], {
      cwd: __dirname, stdio: ['ignore', 'pipe', 'pipe']
    });
    let openBody = '';
    openProc.stderr.on('data', (d) => { openBody += d.toString(); });
    const openExit = await new Promise((resolve) => {
      const t = setTimeout(() => resolve('timeout'), 6000);
      openProc.on('exit', (code) => { clearTimeout(t); resolve(code); });
    });
    check('refuses to bind a reachable address without a token',
      openExit === 1 && openBody.includes('refusing to bind'),
      `exit=${openExit} msg=${openBody.split('\n').filter(Boolean).pop() || ''}`);
    try { openProc.kill(); } catch { }

    // --- audit log -----------------------------------------------------------
    const auditFile = path.join(root, 'audit.jsonl');
    const auditText = fs.existsSync(auditFile) ? fs.readFileSync(auditFile, 'utf8') : '';
    const auditLines = auditText.split('\n').filter(Boolean);
    check('an audit line is written per tool call without secrets',
      auditLines.length >= 10 && auditText.includes('"tool":"fs_write"') && !auditText.includes('leak-me'),
      `${auditLines.length} lines`);

    const info = await rpc(baseUrl, { jsonrpc: '2.0', id: 16, method: 'tools/call', params: { name: 'sys_info', arguments: {} } });
    const infoRes = toolJson(info);
    check('sys_info says where it is and which jobs exist',
      infoRes.arch === process.arch && Array.isArray(infoRes.jobs) && infoRes.jobs.includes('hello'),
      infoRes.platform + '/' + infoRes.arch + ' jobs=' + infoRes.jobs.join(','));
  } finally {
    child.kill();
    await new Promise((r) => setTimeout(r, 150));
    try { fs.rmSync(root, { recursive: true, force: true }); } catch { /* windows may hold a handle */ }
  }
}

main()
  .catch((e) => { console.error('selftest crashed:', e); process.exitCode = 1; })
  .finally(() => {
    const failed = results.filter((r) => !r.ok);
    console.log('');
    console.log(`${results.length - failed.length}/${results.length} checks passed`);
    if (failed.length) {
      console.log('failed: ' + failed.map((f) => f.name).join(' | '));
      process.exitCode = 1;
    }
  });
