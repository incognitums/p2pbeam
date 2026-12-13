'use strict';

const fs = require('node:fs');
const fsp = require('node:fs/promises');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');
const { spawn, spawnSync } = require('node:child_process');

const WINDOWS_DRIVE_LETTERS = [
  'Z:', 'Y:', 'X:', 'W:', 'V:', 'U:', 'T:', 'S:', 'R:', 'Q:', 'P:', 'O:',
  'N:', 'M:', 'L:', 'K:', 'J:', 'I:', 'H:', 'G:', 'F:', 'E:', 'D:',
];

function parseWindowsDrivesOutput(stdout) {
  const used = new Set();
  const re = /\b([A-Za-z]):\\/g;
  let m;
  while ((m = re.exec(String(stdout || ''))) !== null) {
    used.add(m[1].toUpperCase() + ':');
  }
  return used;
}

function buildDriveLettersList(usedSet) {
  return WINDOWS_DRIVE_LETTERS.map((letter) => ({
    letter,
    free: !usedSet.has(letter),
  }));
}

function listWindowsDriveLettersFallback() {
  const out = [];
  for (const letter of WINDOWS_DRIVE_LETTERS) {
    let free = true;
    try {
      free = !fs.existsSync(letter + '\\');
    } catch {}
    out.push({ letter, free });
  }
  return out;
}

function listWindowsDriveLetters(platform = process.platform) {
  if (platform !== 'win32') return null;
  if (process.platform !== 'win32') {
    return WINDOWS_DRIVE_LETTERS.map((letter) => ({ letter, free: true }));
  }
  try {
    const res = spawnSync(winSystemBin('fsutil.exe'), ['fsinfo', 'drives'], {
      encoding: 'utf8',
      windowsHide: true,
      timeout: 2000,
    });
    if (res && res.status === 0 && res.stdout) {
      return buildDriveLettersList(parseWindowsDrivesOutput(res.stdout));
    }
  } catch {}
  return listWindowsDriveLettersFallback();
}

async function listWindowsDriveLettersAsync(platform = process.platform) {
  if (platform !== 'win32') return null;
  if (process.platform !== 'win32') {
    return WINDOWS_DRIVE_LETTERS.map((letter) => ({ letter, free: true }));
  }
  const res = await runCmdAsync(winSystemBin('fsutil.exe'), ['fsinfo', 'drives'], { timeoutMs: 2000 });
  if (res && res.status === 0 && res.stdout) {
    return buildDriveLettersList(parseWindowsDrivesOutput(res.stdout));
  }
  return listWindowsDriveLettersFallback();
}

function pickFreeDriveLetter() {
  const list = listWindowsDriveLetters('win32') || [];
  const freeSet = new Set(list.filter((d) => d.free).map((d) => d.letter));
  for (const letter of ['Z:', 'Y:', 'X:', 'W:', 'V:', 'U:', 'P:', 'M:']) {
    if (freeSet.has(letter)) return letter;
  }
  return 'Z:';
}

function normalizeMountTarget(target, platform = process.platform) {
  if (platform === 'win32') {
    let val = target ? String(target).trim() : pickFreeDriveLetter();
    while (val.endsWith('\\') || val.endsWith('/')) val = val.slice(0, -1);
    if (/^[A-Za-z]$/.test(val)) val += ':';
    val = val.toUpperCase();
    if (!/^[A-Z]:$/.test(val)) {
      throw new Error('invalid Windows drive letter: ' + val + ' (expected e.g. Z:)');
    }
    return val;
  }
  const mp = target ? String(target).trim() : path.join(os.homedir(), 'p2pbeam-drive');
  return path.resolve(mp);
}

function findFreeLoopbackPort() {
  return new Promise((resolve, reject) => {
    const srv = net.createServer();
    srv.unref();
    srv.on('error', reject);
    srv.listen(0, '127.0.0.1', () => {
      const addr = srv.address();
      const port = addr && typeof addr === 'object' ? addr.port : 0;
      srv.close((err) => {
        if (err) reject(err);
        else resolve(port);
      });
    });
  });
}

function canMountLocally(platform = process.platform) {
  return platform === 'win32' || platform === 'linux';
}

function waitMs(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function winSystemBin(exeName) {
  const sysRoot = process.env.SystemRoot || 'C:\\Windows';
  return path.join(sysRoot, 'System32', exeName);
}

function resolveTrustedBin(name, trustedDirs = ['/usr/bin', '/bin', '/usr/local/bin']) {
  for (const dir of trustedDirs) {
    const candidate = path.join(dir, name);
    try {
      if (fs.existsSync(candidate)) return candidate;
    } catch {}
  }
  return null;
}

function openWindowsExplorer(drive) {
  try {
    const sysRoot = process.env.SystemRoot || 'C:\\Windows';
    const explorerBin = path.join(sysRoot, 'explorer.exe');
    const ch = spawn(explorerBin, [drive + '\\'], { detached: true, stdio: 'ignore', windowsHide: false });
    ch.unref();
  } catch {}
}

/**
 * Run a child command asynchronously without blocking the Node.js event loop.
 */
function runCmdAsync(cmd, args = [], { timeoutMs = 15000 } = {}) {
  return new Promise((resolve) => {
    let settled = false;
    let timedOut = false;
    let stdout = '';
    let stderr = '';
    let child = null;
    let timer = null;

    const finish = (result) => {
      if (settled) return;
      settled = true;
      if (timer) {
        clearTimeout(timer);
        timer = null;
      }
      resolve(result);
    };

    try {
      child = spawn(cmd, args, {
        stdio: ['ignore', 'pipe', 'pipe'],
        windowsHide: true,
      });
    } catch (err) {
      finish({ status: null, timedOut: false, stdout: '', stderr: '', error: err });
      return;
    }

    if (child.stdout) {
      child.stdout.setEncoding('utf8');
      child.stdout.on('data', (chunk) => { stdout += chunk; });
    }
    if (child.stderr) {
      child.stderr.setEncoding('utf8');
      child.stderr.on('data', (chunk) => { stderr += chunk; });
    }

    if (timeoutMs > 0) {
      timer = setTimeout(() => {
        timedOut = true;
        try { child.kill(); } catch {}
      }, timeoutMs);
      if (typeof timer.unref === 'function') timer.unref();
    }

    child.on('error', (err) => {
      finish({ status: null, timedOut, stdout, stderr, error: err });
    });

    child.on('close', (code) => {
      finish({ status: typeof code === 'number' ? code : null, timedOut, stdout, stderr, error: null });
    });
  });
}

/**
 * Ensure the Windows WebClient (WebDAV) service is running, using the
 * unprivileged ETW start trigger before falling back to `net start WebClient`.
 */
async function ensureWindowsWebClientRunning({ platform = process.platform } = {}) {
  if (platform !== 'win32') {
    return { running: false, startedBy: 'unsupported-platform' };
  }

  const sc0 = await runCmdAsync('sc', ['query', 'WebClient'], { timeoutMs: 5000 });
  if (/RUNNING/i.test(sc0.stdout || '')) {
    return { running: true, startedBy: 'already-running' };
  }

  // Trigger WebClient service start without requiring Administrator privileges.
  const csSource =
    'using System; using System.Runtime.InteropServices; ' +
    'public static class P2pBeamWcEtw { ' +
    '[StructLayout(LayoutKind.Explicit, Size = 16)] public struct EVENT_DESCRIPTOR { ' +
    '[FieldOffset(0)] public ushort Id; [FieldOffset(2)] public byte Version; [FieldOffset(3)] public byte Channel; ' +
    '[FieldOffset(4)] public byte Level; [FieldOffset(5)] public byte Opcode; [FieldOffset(6)] public ushort Task; ' +
    '[FieldOffset(8)] public ulong Keyword; } ' +
    '[DllImport("advapi32.dll", ExactSpelling = true)] public static extern uint EventRegister([In] ref Guid ProviderId, [In] IntPtr EnableCallback, [In] IntPtr CallbackContext, [Out] out long RegHandle); ' +
    '[DllImport("advapi32.dll", ExactSpelling = true)] public static extern uint EventWrite([In] long RegHandle, [In] ref EVENT_DESCRIPTOR EventDescriptor, [In] uint UserDataCount, [In] IntPtr UserData); ' +
    '[DllImport("advapi32.dll", ExactSpelling = true)] public static extern uint EventUnregister([In] long RegHandle); ' +
    'public static void Fire() { Guid g = new Guid("22b6d684-fa63-4578-87c9-effcbe6643c7"); long h; ' +
    'uint rc = EventRegister(ref g, IntPtr.Zero, IntPtr.Zero, out h); if (rc != 0) throw new InvalidOperationException("EventRegister=" + rc); ' +
    'try { EVENT_DESCRIPTOR d = new EVENT_DESCRIPTOR(); rc = EventWrite(h, ref d, 0, IntPtr.Zero); if (rc != 0) throw new InvalidOperationException("EventWrite=" + rc); } ' +
    'finally { EventUnregister(h); } } }';
  const psEtwCmd = `Add-Type -TypeDefinition '${csSource}'; [P2pBeamWcEtw]::Fire()`;
  await runCmdAsync(
    'powershell.exe',
    ['-NoProfile', '-NonInteractive', '-WindowStyle', 'Hidden', '-Command', psEtwCmd],
    { timeoutMs: 10000 }
  );

  for (let i = 0; i < 20; i++) {
    await waitMs(250);
    const sc = await runCmdAsync('sc', ['query', 'WebClient'], { timeoutMs: 5000 });
    if (/RUNNING/i.test(sc.stdout || '')) {
      return { running: true, startedBy: 'etw-trigger' };
    }
  }

  await runCmdAsync('net', ['start', 'WebClient'], { timeoutMs: 8000 });
  const scFinal = await runCmdAsync('sc', ['query', 'WebClient'], { timeoutMs: 5000 });
  if (/RUNNING/i.test(scFinal.stdout || '')) {
    return { running: true, startedBy: 'net-start' };
  }
  return { running: false, startedBy: 'failed' };
}

const activeRcloneHandles = new Set();
let rcloneExitHookInstalled = false;

function registerRcloneHandle(handle) {
  activeRcloneHandles.add(handle);
  if (rcloneExitHookInstalled) return;
  rcloneExitHookInstalled = true;
  process.once('exit', () => {
    for (const h of Array.from(activeRcloneHandles)) {
      unmountWebDav(h);
    }
  });
}

function normalizeMountMode(mode) {
  if (mode === undefined || mode === null || String(mode).trim() === '') return 'network';
  const s = String(mode).trim().toLowerCase();
  if (s === 'network' || s === 'net') return 'network';
  if (s === 'local' || s === 'virtual') return 'local';
  throw new Error(`Invalid mountMode "${mode}" (expected "network" or "local")`);
}

function buildWindowsRcloneMountArgs({ target, davUrl, mountMode = 'network', rcPort = null }) {
  const mode = normalizeMountMode(mountMode);
  const args = [
    'mount',
    ':webdav:',
    target,
    '--webdav-url=' + davUrl,
    '--webdav-vendor=other',
    '--vfs-cache-mode=writes',
    '--vfs-cache-max-age=5s',
    '--vfs-write-back=2s',
  ];
  if (mode === 'network') {
    args.push('--network-mode');
  }
  args.push(
    '--dir-cache-time=5m',
    '--attr-timeout=1m',
    '--vfs-read-chunk-streams=1',
    '--vfs-read-chunk-size=256K',
    '--vfs-read-chunk-size-limit=64M',
    '--buffer-size=0',
    '--contimeout=10s',
    '--timeout=30s',
    '--low-level-retries=5',
    '--retries=3',
    '--volname=p2pbeam'
  );
  if (Number.isInteger(rcPort) && rcPort >= 1 && rcPort <= 65535) {
    args.push('--rc', '--rc-no-auth', '--rc-addr=127.0.0.1:' + rcPort);
  }
  return args;
}

async function mountWebDav({
  localPort,
  target,
  mountMode = 'network',
  openExplorer = true,
  dryRun = false,
  platform = process.platform,
  onExit = null,
} = {}) {
  const port = Number(localPort);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    return { ok: false, error: 'Invalid localPort for WebDAV mount' };
  }
  const davUrl = `http://127.0.0.1:${port}/dav`;
  const davDisplayUrl = davUrl + '/';

  let resolvedMountMode;
  try {
    resolvedMountMode = normalizeMountMode(mountMode);
  } catch (err) {
    return { ok: false, error: err.message, davUrl: davDisplayUrl };
  }

  if (!canMountLocally(platform)) {
    return {
      ok: false,
      error: 'OS drive mount is only supported on Windows and Linux desktops',
      davUrl: davDisplayUrl,
    };
  }

  let resolvedTarget;
  try {
    resolvedTarget = normalizeMountTarget(target, platform);
  } catch (err) {
    return { ok: false, error: err.message, davUrl: davDisplayUrl };
  }

  if (dryRun) {
    const command = platform === 'win32'
      ? `net use ${resolvedTarget} \\\\127.0.0.1@${port}\\dav /persistent:no`
      : `rclone mount :webdav: ${resolvedTarget} --webdav-url=${davDisplayUrl} --webdav-vendor=other --vfs-cache-mode=writes`;
    return {
      ok: true,
      dryRun: true,
      target: resolvedTarget,
      mountMode: resolvedMountMode,
      method: platform === 'win32' ? 'windows-net-use' : 'rclone-or-gio',
      davUrl: davDisplayUrl,
      command,
    };
  }

  if (platform === 'win32') {
    if (target) {
      const letters = await listWindowsDriveLettersAsync('win32');
      const hit = Array.isArray(letters) ? letters.find((d) => d.letter === resolvedTarget) : null;
      if (hit && !hit.free) {
        return { ok: false, error: `Drive ${resolvedTarget} is already in use`, davUrl: davDisplayUrl };
      }
    }
    const rclonePath = await findRcloneBinary({ platform });
    const winfspInstalled = hasWinFsp({ platform });
    if (rclonePath && winfspInstalled) {
      const rcPort = await findFreeLoopbackPort().catch(() => null);
      const child = spawn(
        rclonePath,
        buildWindowsRcloneMountArgs({
          target: resolvedTarget,
          davUrl: davDisplayUrl,
          mountMode: resolvedMountMode,
          rcPort,
        }),
        { stdio: 'ignore', windowsHide: true }
      );
      let mounted = false;
      for (let i = 0; i < 50; i++) {
        await waitMs(200);
        if (child.exitCode !== null) break;
        const accessible = await fsp.access(resolvedTarget + '\\').then(() => true, () => false);
        if (accessible) {
          mounted = true;
          break;
        }
      }
      if (mounted) {
        const handle = {
          ok: true,
          method: 'rclone',
          mountMode: resolvedMountMode,
          target: resolvedTarget,
          child,
          rcPort,
          davUrl: davDisplayUrl,
          unlimited: true,
        };
        registerRcloneHandle(handle);
        child.once('exit', (code, signal) => {
          activeRcloneHandles.delete(handle);
          if (typeof onExit === 'function') {
            try { onExit({ code, signal, target: resolvedTarget, child }); } catch {}
          }
        });
        if (openExplorer) openWindowsExplorer(resolvedTarget);
        return handle;
      }
      try { child.kill('SIGTERM'); } catch {}
      if (child.pid) {
        await runCmdAsync('taskkill', ['/PID', String(child.pid), '/T', '/F'], { timeoutMs: 3000 });
      }
    }

    const wc = await ensureWindowsWebClientRunning({ platform });
    const candidates = [
      `\\\\127.0.0.1@${port}\\DavWWWRoot\\dav`,
      `\\\\127.0.0.1@${port}\\dav`,
      davUrl,
    ];
    let lastNetRes = null;
    for (const remoteTarget of candidates) {
      const netRes = await runCmdAsync('net', ['use', resolvedTarget, remoteTarget, '/persistent:no'], { timeoutMs: 15000 });
      lastNetRes = netRes;
      if (netRes.status === 0) {
        const caps = await getAirDriveCapabilities({ platform });
        if (openExplorer) openWindowsExplorer(resolvedTarget);
        return {
          ok: true,
          method: 'windows-net-use',
          target: resolvedTarget,
          davUrl: davDisplayUrl,
          webClientStartedBy: wc.startedBy,
          unlimited: false,
          webClientLimitBytes: caps.webClientLimitBytes,
          needsUnlock: caps.needsUnlock,
        };
      }
    }

    const detail = lastNetRes && lastNetRes.timedOut
      ? 'net use timed out after 15000ms'
      : ((lastNetRes && (lastNetRes.stderr || lastNetRes.stdout)) || (lastNetRes && lastNetRes.error && lastNetRes.error.message) || 'unknown net use error').trim();
    return {
      ok: false,
      error: `Windows net use failed (WebClient running=${wc.running}): ${detail}`,
      hint: wc.running
        ? 'Check Windows Explorer or enable rclone + WinFsp if local WebDAV mount is blocked'
        : 'Start Windows WebClient service as Administrator (or enable rclone + WinFsp)',
      davUrl: davDisplayUrl,
    };
  }

  // Linux mount via rclone or gio (GVfs) using resolved absolute paths
  const rcloneBin = (await findRcloneBinary({ platform: process.platform })) || resolveTrustedBin('rclone');
  if (rcloneBin) {
    fs.mkdirSync(resolvedTarget, { recursive: true });
    const rcPort = await findFreeLoopbackPort().catch(() => null);
    const linuxArgs = [
      'mount',
      ':webdav:',
      resolvedTarget,
      '--webdav-url=' + davDisplayUrl,
      '--webdav-vendor=other',
      '--vfs-cache-mode=writes',
      '--vfs-write-back=2s',
      '--contimeout=10s',
      '--timeout=30s',
      '--low-level-retries=5',
      '--retries=3',
    ];
    if (Number.isInteger(rcPort) && rcPort >= 1 && rcPort <= 65535) {
      linuxArgs.push('--rc', '--rc-no-auth', '--rc-addr=127.0.0.1:' + rcPort);
    }
    const child = spawn(
      rcloneBin,
      linuxArgs,
      { stdio: 'ignore' }
    );
    await waitMs(800);
    if (child.exitCode === null) {
      const handle = {
        ok: true,
        method: 'rclone',
        target: resolvedTarget,
        child,
        rcPort,
        davUrl: davDisplayUrl,
      };
      registerRcloneHandle(handle);
      child.once('exit', (code, signal) => {
        activeRcloneHandles.delete(handle);
        if (typeof onExit === 'function') {
          try { onExit({ code, signal, target: resolvedTarget, child }); } catch {}
        }
      });
      return handle;
    }
  }

  const gioBin = resolveTrustedBin('gio');
  if (gioBin && (process.env.DISPLAY || process.env.WAYLAND_DISPLAY)) {
    const gioTarget = `dav://127.0.0.1:${port}/dav/`;
    const g = await runCmdAsync(gioBin, ['mount', gioTarget], { timeoutMs: 12000 });
    if (g.status === 0) {
      return {
        ok: true,
        method: 'gio',
        target: gioTarget,
        davUrl: davDisplayUrl,
      };
    }
  }

  return {
    ok: false,
    error: `Install rclone or open dav://127.0.0.1:${port}/dav/ in your file manager`,
    davUrl: davDisplayUrl,
  };
}

function unmountWebDav(handle) {
  if (!handle) return;
  activeRcloneHandles.delete(handle);
  try {
    if (handle.method === 'windows-net-use' && handle.target) {
      spawnSync(winSystemBin('net.exe'), ['use', handle.target, '/delete', '/y'], { stdio: 'ignore', windowsHide: true, timeout: 5000 });
    } else if (handle.method === 'rclone') {
      if (handle.child) {
        try { handle.child.kill('SIGTERM'); } catch {}
      }
      if (process.platform !== 'win32' && handle.target) {
        const fuserBin = resolveTrustedBin('fusermount');
        const umountBin = resolveTrustedBin('umount');
        const f = fuserBin ? spawnSync(fuserBin, ['-u', handle.target], { stdio: 'ignore', timeout: 5000 }) : { status: 1 };
        if (f.status !== 0 && umountBin) {
          spawnSync(umountBin, [handle.target], { stdio: 'ignore', timeout: 5000 });
        }
      }
    } else if (handle.method === 'gio' && handle.target) {
      const gioBin = resolveTrustedBin('gio');
      if (gioBin) {
        spawnSync(gioBin, ['mount', '-u', handle.target], { stdio: 'ignore', timeout: 5000 });
      }
    }
  } catch {}
}

/**
 * Asynchronous unmount helper that never blocks the Node.js event loop.
 */
async function unmountWebDavAsync(handle) {
  if (!handle) return;
  activeRcloneHandles.delete(handle);
  try {
    if (handle.method === 'windows-net-use' && handle.target) {
      await runCmdAsync(winSystemBin('net.exe'), ['use', handle.target, '/delete', '/y'], { timeoutMs: 10000 });
    } else if (handle.method === 'rclone') {
      if (handle.child) {
        try { handle.child.kill('SIGTERM'); } catch {}
        if (process.platform === 'win32') {
          for (let i = 0; i < 4 && handle.child.exitCode === null; i++) {
            await waitMs(200);
          }
          if (handle.child.exitCode === null && handle.child.pid) {
            await runCmdAsync(winSystemBin('taskkill.exe'), ['/PID', String(handle.child.pid), '/T', '/F'], { timeoutMs: 5000 });
          }
          await waitMs(300);
        }
      }
      if (process.platform !== 'win32' && handle.target) {
        const fuserBin = resolveTrustedBin('fusermount');
        const umountBin = resolveTrustedBin('umount');
        const f = fuserBin ? await runCmdAsync(fuserBin, ['-u', handle.target], { timeoutMs: 5000 }) : { status: 1 };
        if (f.status !== 0 && umountBin) {
          await runCmdAsync(umountBin, [handle.target], { timeoutMs: 5000 });
        }
      }
    } else if (handle.method === 'gio' && handle.target) {
      const gioBin = resolveTrustedBin('gio');
      if (gioBin) {
        await runCmdAsync(gioBin, ['mount', '-u', handle.target], { timeoutMs: 10000 });
      }
    }
  } catch {}
}

const TRANSIENT_SOCKET_CODES = new Set([
  'ECONNRESET',
  'EPIPE',
  'ECONNABORTED',
  'ERR_STREAM_PREMATURE_CLOSE',
  'ECONNREFUSED',
]);

function isTransientSocketError(err) {
  let cur = err;
  for (let i = 0; i < 4 && cur && typeof cur === 'object'; i++) {
    if (cur.code && TRANSIENT_SOCKET_CODES.has(String(cur.code))) return true;
    cur = cur.cause;
  }
  const msg = err && err.message ? String(err.message) : '';
  return /\b(ECONNRESET|EPIPE|ECONNABORTED|ERR_STREAM_PREMATURE_CLOSE|ECONNREFUSED)\b/.test(msg);
}

/**
 * Guard console/CLI processes against crashing on transient socket resets.
 */
function installTransientSocketGuards({ label = 'p2pbeam', onTransient, onFatal } = {}) {
  const handle = (kind, err) => {
    if (isTransientSocketError(err)) {
      const msg = `[${label}] ignored transient socket ${kind}: ${(err && err.message) || err}\n`;
      if (typeof onTransient === 'function') onTransient(err, msg);
      else process.stderr.write(msg);
      return;
    }
    process.stderr.write(`[${label}] fatal ${kind}: ${(err && (err.stack || err.message)) || err}\n`);
    if (typeof onFatal === 'function') onFatal(err);
    else process.exit(1);
  };
  process.on('uncaughtException', (err) => handle('uncaughtException', err));
  process.on('unhandledRejection', (err) => handle('unhandledRejection', err));
}

const CAPABILITY_CACHE_TTL_MS = 15000;
const capabilityCache = new Map();

function getManagedRclonePath(platform = process.platform) {
  const binName = platform === 'win32' ? 'rclone.exe' : 'rclone';
  return path.join(os.homedir(), '.p2pbeam', 'bin', binName);
}

function hasWinFsp({ platform = process.platform } = {}) {
  if (platform !== 'win32') return true;
  const candidates = [];
  const pf86 = process.env['ProgramFiles(x86)'] || 'C:\\Program Files (x86)';
  const pf = process.env.ProgramFiles || 'C:\\Program Files';
  candidates.push(
    path.join(pf86, 'WinFsp', 'bin', 'winfsp-x64.dll'),
    path.join(pf86, 'WinFsp'),
    path.join(pf, 'WinFsp', 'bin', 'winfsp-x64.dll'),
    path.join(pf, 'WinFsp')
  );
  return candidates.some((p) => {
    try { return fs.existsSync(p); } catch { return false; }
  });
}

async function findRcloneBinary({ platform = process.platform } = {}) {
  const managed = getManagedRclonePath(platform);
  try {
    if (fs.existsSync(managed)) return managed;
  } catch {}

  if (platform === 'win32') {
    if (process.env.LOCALAPPDATA) {
      const wingetLink = path.join(process.env.LOCALAPPDATA, 'Microsoft', 'WinGet', 'Links', 'rclone.exe');
      try {
        if (fs.existsSync(wingetLink)) return wingetLink;
      } catch {}
    }
    const w = await runCmdAsync('where', ['rclone'], { timeoutMs: 3000 });
    if (w.status === 0 && w.stdout) {
      for (const line of String(w.stdout).split(/\r?\n/)) {
        const trimmed = line.trim();
        if (trimmed && fs.existsSync(trimmed)) return trimmed;
      }
    }
    return null;
  }

  const w = await runCmdAsync('which', ['rclone'], { timeoutMs: 3000 });
  if (w.status === 0 && w.stdout) {
    const first = String(w.stdout).split(/\r?\n/).map((s) => s.trim()).find(Boolean);
    if (first) return first;
  }
  return null;
}

function parseWebClientRegQuery(stdout) {
  const text = String(stdout || '');
  let fileSizeLimitBytes = null;
  let sendReceiveTimeoutSec = null;

  const sizeMatch = text.match(/FileSizeLimitInBytes\s+REG_DWORD\s+(0x[0-9a-fA-F]+|\d+)/i);
  if (sizeMatch) {
    fileSizeLimitBytes = Number(sizeMatch[1]) >>> 0;
  }

  const timeoutMatch = text.match(/SendReceiveTimeoutInSec\s+REG_DWORD\s+(0x[0-9a-fA-F]+|\d+)/i);
  if (timeoutMatch) {
    sendReceiveTimeoutSec = Number(timeoutMatch[1]) >>> 0;
  }

  return { fileSizeLimitBytes, sendReceiveTimeoutSec };
}

function clearAirDriveCapabilitiesCache() {
  capabilityCache.clear();
}

async function getAirDriveCapabilities({ platform = process.platform, forceRefresh = false } = {}) {
  const now = Date.now();
  const cached = capabilityCache.get(platform);
  if (!forceRefresh && cached && now - cached.at < CAPABILITY_CACHE_TTL_MS) {
    if (platform === 'win32') {
      return Object.assign({}, cached.value, { driveLetters: await listWindowsDriveLettersAsync(platform) });
    }
    return cached.value;
  }

  const rclonePath = await findRcloneBinary({ platform });
  if (platform === 'win32') {
    const winfspInstalled = hasWinFsp({ platform });
    const regRes = await runCmdAsync(
      'reg',
      ['query', 'HKLM\\SYSTEM\\CurrentControlSet\\Services\\WebClient\\Parameters'],
      { timeoutMs: 4000 }
    );
    const parsed = parseWebClientRegQuery(regRes.stdout || '');
    const webClientLimitBytes = parsed.fileSizeLimitBytes != null ? parsed.fileSizeLimitBytes : 50000000;
    const webClientTimeoutSec = parsed.sendReceiveTimeoutSec;
    const webClientUnlocked = webClientLimitBytes >= 0x80000000;
    const rcloneReady = Boolean(rclonePath && winfspInstalled);
    const unlimited = rcloneReady;
    const preferredMethod = rcloneReady ? 'rclone' : 'windows-net-use';
    const maxFileSizeBytes = rcloneReady ? null : webClientLimitBytes;
    const needsUnlock = !rcloneReady && !webClientUnlocked;
    const canOneClickUnlimited = winfspInstalled && !rclonePath;
    const summaryLabel = rcloneReady
      ? 'Unlimited (rclone + WinFsp)'
      : (webClientUnlocked ? '4 GB limit (Windows WebClient)' : '48 MB limit (Windows WebClient default)');

    const value = {
      platform,
      canMountLocally: true,
      rclonePath,
      winfspInstalled,
      rcloneReady,
      preferredMethod,
      unlimited,
      maxFileSizeBytes,
      webClientLimitBytes,
      webClientTimeoutSec,
      webClientUnlocked,
      needsUnlock,
      canOneClickUnlimited,
      summaryLabel,
      driveLetters: await listWindowsDriveLettersAsync(platform),
    };
    capabilityCache.set(platform, { at: now, value });
    return value;
  }

  const value = {
    platform,
    canMountLocally: canMountLocally(platform),
    rclonePath,
    winfspInstalled: true,
    rcloneReady: Boolean(rclonePath),
    preferredMethod: rclonePath ? 'rclone' : 'gio',
    unlimited: true,
    maxFileSizeBytes: null,
    webClientLimitBytes: null,
    webClientTimeoutSec: null,
    webClientUnlocked: true,
    needsUnlock: false,
    canOneClickUnlimited: false,
    summaryLabel: rclonePath ? 'Unlimited (rclone)' : 'Standard (WebDAV)',
    driveLetters: null,
  };
  capabilityCache.set(platform, { at: now, value });
  return value;
}

async function unlockWindowsWebClientLimit({ dryRun = false, platform = process.platform } = {}) {
  if (platform !== 'win32') {
    return { ok: false, error: 'WebClient registry unlock is only supported on Windows' };
  }

  const elevatedScript = [
    '& reg.exe add "HKLM\\SYSTEM\\CurrentControlSet\\Services\\WebClient\\Parameters" /v FileSizeLimitInBytes /t REG_DWORD /d 0xffffffff /f | Out-Null',
    '& reg.exe add "HKLM\\SYSTEM\\CurrentControlSet\\Services\\WebClient\\Parameters" /v SendReceiveTimeoutInSec /t REG_DWORD /d 3600 /f | Out-Null',
    'Stop-Service -Name WebClient -Force -ErrorAction SilentlyContinue',
    'Start-Service -Name WebClient -ErrorAction SilentlyContinue',
  ].join('\n');

  if (dryRun) {
    return {
      ok: true,
      dryRun: true,
      action: 'unlock-webclient-limit',
      targetLimitBytes: 0xffffffff,
      targetTimeoutSec: 3600,
      command: elevatedScript,
    };
  }

  const encoded = Buffer.from(elevatedScript, 'utf16le').toString('base64');
  const outerCmd =
    "Start-Process -FilePath 'powershell.exe' -Verb RunAs -Wait -WindowStyle Hidden " +
    `-ArgumentList @('-NoProfile','-NonInteractive','-WindowStyle','Hidden','-EncodedCommand','${encoded}')`;

  await runCmdAsync(
    'powershell.exe',
    ['-NoProfile', '-NonInteractive', '-WindowStyle', 'Hidden', '-Command', outerCmd],
    { timeoutMs: 120000 }
  );

  clearAirDriveCapabilitiesCache();
  const status = await getAirDriveCapabilities({ platform, forceRefresh: true });
  return {
    ok: Boolean(status.webClientUnlocked),
    unlocked: Boolean(status.webClientUnlocked),
    cancelled: !status.webClientUnlocked,
    error: status.webClientUnlocked ? null : 'UAC prompt was cancelled or registry update did not apply',
    status,
  };
}

async function installWindowsRclone({ dryRun = false, platform = process.platform } = {}) {
  if (platform !== 'win32') {
    return { ok: false, error: 'Managed rclone install is only supported on Windows' };
  }

  const targetPath = getManagedRclonePath('win32');
  const downloadUrl = process.arch === 'arm64'
    ? 'https://downloads.rclone.org/rclone-current-windows-arm64.zip'
    : 'https://downloads.rclone.org/rclone-current-windows-amd64.zip';

  if (dryRun) {
    return {
      ok: true,
      dryRun: true,
      action: 'install-rclone',
      targetPath,
      downloadUrl,
      winfspInstalled: hasWinFsp({ platform }),
    };
  }

  const existing = await findRcloneBinary({ platform });
  if (existing) {
    clearAirDriveCapabilitiesCache();
    const status = await getAirDriveCapabilities({ platform, forceRefresh: true });
    return {
      ok: true,
      alreadyInstalled: true,
      rclonePath: existing,
      status,
    };
  }

  const psEscape = (s) => String(s).replace(/'/g, "''");
  const targetDir = path.dirname(targetPath);
  const psScript = [
    "$ErrorActionPreference = 'Stop'",
    '[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12',
    "$tmpBase = Join-Path ([System.IO.Path]::GetTempPath()) ('p2pbeam-rclone-' + [Guid]::NewGuid().ToString('N'))",
    "$zipPath = $tmpBase + '.zip'",
    "$extDir = $tmpBase + '-ext'",
    `$url = '${psEscape(downloadUrl)}'`,
    `$dstDir = '${psEscape(targetDir)}'`,
    `$dstExe = '${psEscape(targetPath)}'`,
    'try {',
    '  Invoke-WebRequest -Uri $url -OutFile $zipPath -MaximumRedirection 5 -TimeoutSec 120',
    '  Expand-Archive -Path $zipPath -DestinationPath $extDir -Force',
    "  $found = Get-ChildItem -Path $extDir -Filter 'rclone.exe' -Recurse | Select-Object -First 1",
    "  if (-not $found) { throw 'rclone.exe not found inside archive' }",
    '  New-Item -ItemType Directory -Path $dstDir -Force | Out-Null',
    '  Copy-Item -Path $found.FullName -Destination $dstExe -Force',
    '} finally {',
    '  Remove-Item -Path $zipPath -Force -ErrorAction SilentlyContinue',
    '  Remove-Item -Path $extDir -Recurse -Force -ErrorAction SilentlyContinue',
    '}',
  ].join('\n');

  const encoded = Buffer.from(psScript, 'utf16le').toString('base64');
  const installRes = await runCmdAsync(
    'powershell.exe',
    ['-NoProfile', '-NonInteractive', '-WindowStyle', 'Hidden', '-EncodedCommand', encoded],
    { timeoutMs: 180000 }
  );

  const ver = fs.existsSync(targetPath)
    ? await runCmdAsync(targetPath, ['version'], { timeoutMs: 8000 })
    : { status: 1, stdout: '', stderr: '' };

  if (installRes.status !== 0 || ver.status !== 0) {
    return {
      ok: false,
      error: 'Failed to install or verify rclone.exe: ' + ((installRes.stderr || ver.stderr || installRes.stdout || 'unknown error').trim()),
    };
  }

  clearAirDriveCapabilitiesCache();
  const status = await getAirDriveCapabilities({ platform, forceRefresh: true });
  return {
    ok: true,
    rclonePath: targetPath,
    versionLine: String(ver.stdout || '').split(/\r?\n/).map((s) => s.trim()).find(Boolean) || 'rclone',
    status,
  };
}

async function getRcloneMountSyncStatus(handle, { timeoutMs = 700 } = {}) {
  if (!handle || handle.method !== 'rclone' || !Number.isInteger(handle.rcPort) || handle.rcPort <= 0) {
    return null;
  }
  const base = `http://127.0.0.1:${handle.rcPort}`;
  try {
    const signal = AbortSignal.timeout(timeoutMs);
    const [vfsRes, coreRes] = await Promise.all([
      fetch(`${base}/vfs/stats`, { method: 'POST', signal }).then((r) => (r.ok ? r.json() : null)).catch(() => null),
      fetch(`${base}/core/stats`, { method: 'POST', signal }).then((r) => (r.ok ? r.json() : null)).catch(() => null),
    ]);
    if (!vfsRes && !coreRes) return null;
    const dc = (vfsRes && vfsRes.diskCache) || {};
    const uploadsInProgress = Number(dc.uploadsInProgress || 0);
    const uploadsQueued = Number(dc.uploadsQueued || 0);
    const activeTransfers = coreRes && Array.isArray(coreRes.transferring) ? coreRes.transferring.length : 0;
    return {
      uploadsInProgress,
      uploadsQueued,
      pendingFiles: uploadsInProgress + uploadsQueued,
      erroredFiles: Number(dc.erroredFiles || 0),
      cacheBytesUsed: Number(dc.bytesUsed || 0),
      speedBytesPerSec: Number((coreRes && coreRes.speed) || 0),
      activeTransfers,
    };
  } catch {
    return null;
  }
}

module.exports = {
  pickFreeDriveLetter,
  parseWindowsDrivesOutput,
  listWindowsDriveLetters,
  listWindowsDriveLettersAsync,
  normalizeMountTarget,
  normalizeMountMode,
  buildWindowsRcloneMountArgs,
  findFreeLoopbackPort,
  canMountLocally,
  runCmdAsync,
  ensureWindowsWebClientRunning,
  mountWebDav,
  unmountWebDav,
  unmountWebDavAsync,
  getRcloneMountSyncStatus,
  getManagedRclonePath,
  hasWinFsp,
  findRcloneBinary,
  parseWebClientRegQuery,
  clearAirDriveCapabilitiesCache,
  getAirDriveCapabilities,
  unlockWindowsWebClientLimit,
  installWindowsRclone,
  isTransientSocketError,
  installTransientSocketGuards,
};
