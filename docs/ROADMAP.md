# p2pbeam Product Roadmap (`v1` File-Only)

> **Direct P2P File Sharing & Air-Drive over HyperDHT + Encrypted LAN Direct (+ Optional Iroh QUIC) — Zero Cloud, Zero Tailscale, Zero Port-Forwarding.**

`p2pbeam` builds zero-cloud P2P file handoff and WebDAV Air-Drive cleanly on top of `p2pgate` (`HyperDHT`) and `p2pgate-rs` (`--transport iroh`). Transport remains isolated inside `p2pgate` / `p2pgate-rs`; `p2pbeam` owns pairing UX, HTTP/WebDAV Air-Drive, LAN Direct TLS fast-path, device security, headless NAS support, and native Android client/host packaging.

*(Legacy multi-target MCP tunnel code was branched off and preserved at Git tag `archive-with-mcp`.)*

---

## 1. Non-Goals

| Refusal | Reason |
|---|---|
| **Public ingress / hosted relay accounts** | Keeps entrance private to peer devices with zero third-party URLs |
| **Kernel VPN / TUN / IP overlay driver** | Requires elevated drivers and breaks user-space loopback simplicity |
| **Multi-tenant SSO / shared cloud accounts** | Machine-to-machine device identity and ephemeral secrets stay local |
| **Always-on cloud folder mirroring daemon** | Sharing uses explicit active sessions with access modes & TTL timers |
| **Forking `p2pgate`** | Transport improvements belong upstream; `p2pbeam` consumes `p2pgate` unmodified |

---

## 2. Completed Milestones (Through `v0.6.19` / `v0.6.19-slim`, `2026-12-14`)

| Area | Status | Delivered Details |
|---|---|---|
| **CLI & Quick Terminal Share** | Done | `share`, `console`, `client-ui`, `qr`, `pair`, `mount`, `doctor`; compact `B2.` 33×33/37×37 ANSI QR + `BEAM1.` / `BEAM1E.` / `.p2pbeam`; optional `--transport iroh` |
| **Desktop Server & Client Consoles** | Done | Windows Tray (`start-tray.cmd`) + VFS sync popup, **Connect to Peer** tab inside Server Console, Auto-start File Share, Live Connected Clients, Trusted Devices, Revoke/Unblock, Clear Logs, Reset Keys |
| **Linux Headless / Docker / NAS** | Done | `--host 0.0.0.0`, CSRF origin checks, `console-admin.token` (`0600`), `/healthz`, `systemd` unit, Synology DS224+ Docker guide, NAS/OS metadata ignore filter (`@eaDir`, `#recycle`, etc.) |
| **WebDAV Air-Drive & Windows Unlimited** | Done | RFC 4918 `/dav/`, RFC 4331 disk quota, Drive Selector (`Auto` / `Z:`–`D:`), `Network` / `Local` mount modes, `🚀 Enable Unlimited (rclone + WinFsp)`, `🔓 Unlock 4 GB`, real-time VFS cache sync card & unmount guard |
| **Encrypted LAN Direct (`⚡ LAN`)** | Done | Ephemeral TLS 1.3 + ECDSA P-256 cert pinning + 256-bit token + private-IP guard + seamless P2P fallback (`SmartLoopbackRouter`) |
| **Native Android App (`v0.6.19-slim`)** | Done | ~22.8 MB APK (`arm64-v8a` w/ bundled `libp2pgate_rs.so`), 3-tab UI, Recursive Folder Download (no `.zip`), Background Audio Player (smooth fade transitions + embedded cover art + drag-to-reorder playlists), Full-Screen Video Player, In-App Previewer, Phone Air-Drive + Biometric Security, `🐞 Debug Logging` |
| **Automated Test Suite** | Done | **128/128 checks passing** (`test-cli.js` 25/25, `test-console.js` 69/69, `test-fileshare.js` 34/34) + `npm run check` |

---

## 3. Completed Pre-Freeze Milestone (`v0.6.20` / `v0.6.20-slim`, `2026-12-14`)

| # | Item | Target Files | Goal |
|---|---|---|---|
| **B1** | [x] **Bundle `p2pgate-rs` via `optionalDependencies`** | `package.json`, `lib/p2pgate-bridge.js` | Installing `npm install -g p2pbeam` automatically installs `p2pgate-rs` (zero-`postinstall`) for `--transport iroh` |
| **B2** | [x] **Streaming ZIP (`buildStoredZip()`)** | `lib/fileshare.js`, `test-fileshare.js` | Replace `fs.readFileSync()` + `Buffer.concat()` with `fs.createReadStream()` + ZIP Data Descriptor (`flag 0x0808`) for constant RAM on multi-GB folders |
| **B3** | [x] **Drag-and-Drop Folder Upload on Web Share** | `lib/fileshare.js` | Support `webkitGetAsEntry()` in Web Share UI so dropping folders from desktop uploads nested subfolders cleanly |
| **B4** | [x] **`🚀 Iroh DIRECT` / `☁️ Iroh RELAY` Route Badge** | `console-client.js`, `ui/client-console.html`, `ui/server-console.html` | Parse `[iroh] client route=DIRECT|RELAY ... rtt=...ms` from `p2pgate-rs` stderr and display live route badges in UI |
| **B5** | [x] **`npm run sync:android` + Sync Guard + Slim `.so` (`v0.1.6`)** | `scripts/sync-android.js`, `package.json`, `test-cli.js`, `android/.../libp2pgate_rs.so` | Automated Android asset sync (preserving `lib/http-ui.js`), verified in `npm test`, and rebuild `v0.6.20-slim` APK with smaller `opt-level = "z"` `libp2pgate_rs.so` |
| **C1–C3** | [x] **Multi-Select & Android Share-Sheet (`v0.6.21` / `v0.6.21-slim`)** | `lib/fileshare.js`, `FileViewUi.kt`, `MainActivity.kt`, `AndroidManifest.xml` | Web Share `POST /api/download-zip` + checkboxes, Android Remote/Local Multi-Select batch actions, and `ACTION_SEND` / `ACTION_SEND_MULTIPLE` (`138/138` checks) |

`p2pbeam` is now in **maintenance / bug-fix mode (Feature Freeze)** as development focus shifts to **`p2ptalk`**.

---

## 4. Deferred / Post-Freeze Ideas (Evaluate Only If Needed)

- **Automatic `Auto` Transport (`iroh` ↔ `HyperDHT` fallback):** Only consider after verifying `p2pgate-rs v0.1.6` hourly slot rotation and real-world `DIRECT` vs `RELAY` rates on NAS/Docker.
- **Android `.part` HTTP Range Resume:** Resume interrupted single-file downloads from existing `.part` files across Wi-Fi ↔ 4G handoffs (`TransferManager.kt`).
- **Rust WebDAV / File-Server Offload (`--serve-dir`):** Deferred to avoid duplicating battle-tested Windows/rclone WebDAV edge cases already solved in `lib/webdav.js` and `lib/fileshare.js`.
