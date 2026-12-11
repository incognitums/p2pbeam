# Changelog

All notable changes to `p2pbeam` are documented in this file.

## [0.6.17] - 2026-12-11

### Added
- **PC Server Console — "Connect to Peer" Tab (`Windows ↔ Linux ↔ Android`):**
  - Added embedded peer client support (`/api/peer-client/*` in `console-server.js`) and a **Connect to Peer** tab in `ui/server-console.html`.
  - Paste `B2.`, `BEAM1.`, `BEAM1E.` pairing codes or load `.p2pbeam` files directly from the main Server Console, preview host/targets, copy/reset this PC's Ed25519 client public key, open Web Share, and mount Air-Drive in one click.
- **Android (`v0.6.17-slim`, `versionCode = 74`) — Recursive Folder Download (No `.zip`):**
  - Added **Download Folder** to remote folder actions (`MainActivity.kt`), recursively scanning `/api/list?path=...` and queueing individual files into `TransferManager` while preserving subfolder hierarchy across `ALL_FILES`, `SAF_TREE`, and `MediaStore` backends (`LocalStorageManager.kt`).

### Fixed & Improved
- **Automatic Free Loopback Port Fallback (`EADDRINUSE`):** When connecting to a peer whose pairing `localPort` (e.g., `18894`) is already occupied by the local Server Console File Share, `console-client.js` automatically binds the tunnel to a free loopback port.
- **Faster Air-Drive Browsing & Zero Stale `ECONNRESET` Noise:**
  - Set `p2pAgent` to `keepAlive: false` in `lib/lan-direct.js` to avoid reusing closed P2P mux loopback sockets, and suppressed `ECONNRESET`/`aborted` error logs when the downstream client cancels a request.
  - Tuned Windows `rclone mount` flags in `lib/airdrive.js` (`--vfs-read-chunk-streams=1`, `--vfs-read-chunk-size=256K`, `--vfs-read-chunk-size-limit=64M`, `--buffer-size=0`, `--dir-cache-time=30s`, `--attr-timeout=5s`) so opening folders with many media files in Windows Explorer does not pre-fetch 32 MB per file.
  - Updated `lib/webdav.js` (`trackStreamDownload`) so small metadata/ID3 header probes (`<= 512 KB` closed early) are not falsely logged as full file downloads on the host.

## [0.6.16] - 2026-12-11

### Fixed
- **Serialized Tunnel Connect & Auto-Recovery (`console-client.js`):** Added `withTunnelLock`, TOCTOU snapshot checks in `startRecoveryMonitor`, `forceReconnect: true`, and defensive cleanup on error to eliminate `listen EADDRINUSE: 127.0.0.1:18894` zombie router leaks during concurrent reconnects.
