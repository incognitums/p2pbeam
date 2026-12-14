# Changelog

All notable changes to `p2pbeam` are documented in this file.

## [0.6.21] - 2026-12-14

### Added
- **Web Share Multi-Select (`lib/fileshare.js`, `test-fileshare.js`):**
  - Added `POST /api/download-zip` accepting `{ items: [...] }` (bounded 256 KB JSON, `resolveInRoot` + symlink guard + `isIgnoredEntry`, recursive folder expansion via `collectFilesRecursive`, deduplicated archive paths → `streamStoredZip`), while keeping `GET /api/download-zip?path=...`.
  - Added per-row checkboxes, **Select All / Clear All**, and a bottom Action Bar (**Download Selected (.zip)** and **Delete Selected** in `full` mode with confirmation) built via safe DOM APIs without `innerHTML` sinks.
- **Android (`v0.6.21-slim`, `versionCode = 78`) — Multi-Select & System Share-Sheet:**
  - **Multi-Select in `Files` Tab (`FileViewUi.kt`, `MainActivity.kt`):** Added selection mode (`☑` button or long-press) for both Remote and Local views with checkboxes, row highlighting, and a dark-navy bottom Action Bar (`All`, batch `Download` / `Upload` into `TransferManager`, confirmed `Delete`, `Cancel`).
  - **Android Share-Sheet (`AndroidManifest.xml`, `MainActivity.kt`):** Added `ACTION_SEND` and `ACTION_SEND_MULTIPLE` (`*/*`) support on `.MainActivity` (`singleTop`, `onStart`/`onNewIntent`) so users can tap **Share → p2pbeam** from Gallery, LINE, Telegram, or other apps to upload directly to a connected peer with confirmation and safe `content://` stream handling.

## [0.6.20] - 2026-12-14

### Added
- **Bundled `p2pgate-rs` via `optionalDependencies` (`package.json`, `lib/p2pgate-bridge.js`):**
  - Added `"p2pgate-rs": "^0.1.6"` to `optionalDependencies` and taught `findP2pGateRsBin()` to resolve the npm `p2pgate-rs` binary wrapper before falling back to `PATH` (preserving `P2PGATE_BIN` priority for Android).
- **Web Share Drag-and-Drop Folder Upload (`lib/fileshare.js`):**
  - Added `#drop-zone` in `SHARE_HTML` using `webkitGetAsEntry()` recursive directory traversal (with `dataTransfer.files` fallback and zero `innerHTML` sinks) so dropping desktop folders uploads nested subfolders directly.
- **Iroh Route Status Badges (`🚀 Iroh DIRECT` / `☁️ Iroh RELAY`):**
  - Parsed `[iroh] client route=DIRECT|RELAY ... rtt=...ms` and `upgraded route=DIRECT` from `p2pgate-rs` stderr in `console-client.js`, exposed `irohRoute` via `/api/status` and `/api/peer-client/status`, and rendered live badges in `ui/client-console.html` and `ui/server-console.html`.
- **Android Asset Sync Script & Guard (`scripts/sync-android.js`, `test-cli.js`):**
  - Added `npm run sync:android` to sync shared runtime assets into `android/app/src/main/assets/nodejs-project/` while preserving Android-specific `lib/http-ui.js`, plus a byte-for-byte sync verification check in `test-cli.js`.
- **Automated CI npm Publishing (`.github/workflows/npm-publish.yml`):**
  - Added tag-triggered (`v*`) GitHub Actions workflow to verify tests and publish `p2pbeam` with `--provenance --access public`.

### Changed
- **Constant-RAM Streaming ZIP Downloads (`lib/fileshare.js`):**
  - Replaced `fs.readFileSync()` + `Buffer.concat()` in `GET /api/download-zip` with `fs.createReadStream()` + streaming CRC-32 + ZIP Data Descriptors (`flag 0x0808`) and backpressure handling for multi-GB folders.
- **Slimmer Android APK (`v0.6.20-slim`, `versionCode = 77`):**
  - Updated bundled `arm64-v8a/libp2pgate_rs.so` to size-optimized `p2pgate-rs v0.1.6` (`opt-level = "z"`, `5.77 MB` vs `10.23 MB`), reducing APK size by ~4.3 MB while adding hourly rolling-slot rotation on `iroh`.

## [0.6.19] - 2026-12-14

### Added
- **Air-Drive VFS Cache Sync Status Card & Windows Tray Indicator:**
  - Added real-time upload/sync progress tracking (`⏳ Syncing cache → device` / `✓ Cache synced`) in Client Console (`ui/client-console.html`), Server Console (`ui/server-console.html`), and Windows Tray popup (`tray/p2pbeam-tray.ps1`) via loopback `rclone --rc` (`lib/airdrive.js`, `console-client.js`, `console-server.js`).
  - Added unmount confirmation warning when pending files are still flushing from the local VFS cache to the remote device, preventing premature disconnect during background uploads.
- **Android (`v0.6.19-slim`, `versionCode = 76`) — Smooth Audio Transitions & Embedded Cover Art:**
  - Added smooth audio fade-out (`260 ms`), fade-in (`360 ms`), and resume ramp (`180 ms`) in `AudioPlayerManager.kt`, paired with animated cover/title slide-fade-scale transitions in `AudioPlayerUi.kt`.
  - Added embedded album cover art extraction via `MediaMetadataRetriever.getEmbeddedPicture()` (downsampled `<= 512px`, `LruCache(12)`) across Full Player, Mini-Player, `MediaSession`, and Lock Screen notifications (`BeamService.kt`).
- **Optional Iroh QUIC Fallback Transport (`--transport iroh` via `p2pgate-rs`):**
  - Added optional `--transport iroh` support across `share`, `console`, `pair`, `mount`, `doctor`, and Client Console UI (`Auto` / `HyperDHT` / `Iroh`), keeping `HyperDHT` as the default primary transport.
  - Extended compact `B2.` pairing format (`COMPACT_FLAG_IROH = 0x10`, optional `0x20`/`0x40`) producing ultra-compact `37×37` QR codes for Iroh Quick Share.
  - `findP2pGateRsBin()` in `lib/p2pgate-bridge.js` now searches `PATH`, `/usr/local/bin/p2pgate-rs`, `/usr/bin/p2pgate-rs`, and `~/.cargo/bin/`.
  - Android APK bundles static `aarch64-unknown-linux-musl` `libp2pgate_rs.so` (`p2pgate-rs v0.1.1`) for `arm64-v8a`.

### Fixed
- **Android Asset Re-Extraction (`NodeRuntimeBridge.kt`):**
  - Updated extraction marker to `.extracted-vc-$versionCode-$lastUpdateTime` so APK reinstalls and upgrades always refresh bundled `assets/nodejs-project/` files.

## [0.6.18] - 2026-12-11

### Added
- **NAS & OS Metadata Ignore Filter (`lib/ignore.js`):**
  - Automatically hides Synology NAS and OS metadata entries (`@eaDir`, `#recycle`, `#snapshot`, `@SynoResource`, `@SynoEAStream`, `@tmp`, `.DS_Store`, `._*`, `Thumbs.db`, `desktop.ini`, `$RECYCLE.BIN`, `System Volume Information`) plus internal `.tmp-*` / `.part-*` staging files across `GET /api/list`, `GET /api/download-zip` (root & nested), and WebDAV `PROPFIND`.
  - Configurable via environment variables `P2PBEAM_SHOW_SYSTEM_FILES=1` (opt-out to reveal system/NAS folders) and `P2PBEAM_IGNORE_NAMES` (comma-separated extra names to hide).
- **Windows Air-Drive Mount Mode Selector (`Network Drive (Fast)` vs `Local Drive (Compat)`):**
  - Added `mountMode` (`network` default / `local`) to `lib/airdrive.js`, `console-client.js`, and `console-server.js`, with a Windows-only dropdown next to the drive-letter selector in **Connect to Peer**, **Live Connected Clients**, and **Client Console** (persisted in `localStorage`).
  - `Network Drive (Fast)` mounts `rclone` with `--network-mode` so Windows Explorer skips heavy ID3/thumbnail scans on large media/NAS folders; `Local Drive (Compat)` omits `--network-mode` for apps that refuse Network Drives.
- **Clear Logs Button (`Peer Client Logs` & `Client Logs`):**
  - Added `POST /api/logs/clear` (`console-client.js`) and proxy `POST /api/peer-client/logs/clear` (`console-server.js`) with a **Clear Logs** button in `ui/server-console.html` and `ui/client-console.html`.
- **Android (`v0.6.18-slim`, `versionCode = 75`):**
  - Synced embedded Node runtime assets (`lib/ignore.js`, `lib/fileshare.js`, `lib/webdav.js`, `lib/airdrive.js`, `console-client.js`, `ui/client-console.html`) so Phone Air-Drive also filters NAS/OS metadata clutter (`@eaDir`, `#recycle`, `.DS_Store`, `Thumbs.db`).

### Improved
- **Air-Drive Cache Tuning (`lib/airdrive.js`):** Increased Windows `rclone mount` `--dir-cache-time` to `5m` and `--attr-timeout` to `1m` for smoother repeat folder navigation.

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
