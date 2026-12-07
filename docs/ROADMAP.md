# p2pbeam Product Roadmap (`v1` File-Only)

> **Direct P2P File Sharing & Air-Drive over HyperDHT + Encrypted LAN Direct — Zero Cloud, Zero Tailscale, Zero Port-Forwarding.**

`p2pbeam` builds zero-cloud P2P file handoff and WebDAV Air-Drive cleanly on top of `p2pgate` (`HyperDHT`). Transport remains isolated inside upstream `p2pgate`; `p2pbeam` owns pairing UX, HTTP/WebDAV Air-Drive, LAN Direct TLS fast-path, device security, headless NAS support, and native Android client/host packaging.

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

## 2. Completed Milestones (Through `v0.6.9-slim`, `2026-12-07`)

| Area | Status | Delivered Details |
|---|---|---|
| **CLI & Quick Terminal Share** | Done | `share`, `console`, `client-ui`, `qr`, `pair`, `mount`, `doctor`; `B2.` 33×33 ANSI QR + `BEAM1.` / `BEAM1E.` / `.p2pbeam` |
| **Desktop Server & Client Consoles** | Done | Windows Tray (`start-tray.cmd`), Auto-start File Share, Live Connected Clients, Trusted Devices, Revoke/Unblock, Reset Master Key & Key Pair |
| **Linux Headless / Docker / NAS** | Done | `--host 0.0.0.0`, CSRF origin checks, `console-admin.token` (`0600`), `/healthz`, `systemd` unit, Synology DS224+ Docker guide |
| **WebDAV Air-Drive & 1-Click Windows Unlimited** | Done | RFC 4918 `/dav/`, `Z:` Explorer mounting, 1-click `🚀 Enable Unlimited (rclone)` (managed `rclone` + `WinFsp` 4-stream VFS read) & `🔓 Unlock 4 GB` |
| **Encrypted LAN Direct (`⚡ LAN`)** | Done | Ephemeral TLS 1.3 + ECDSA P-256 cert pinning + 256-bit token + private-IP guard + seamless P2P fallback in both Phone↔PC directions |
| **Native Android App (`v0.6.9-slim`)** | Done | ~18.5 MB slim APK (`arm64-v8a`), 3-tab UI, In-App Previewer, 1-Screen Phone Air-Drive + SD Card/OTG switcher, Biometric Security Suite, Color-coded Green Download / Sky-Blue Upload icons |
| **Automated Test Suite** | Done | **99/99 checks passing** (`test-cli.js` 16/16, `test-console.js` 60/60, `test-fileshare.js` 23/23) + `npm run check` |

---

## 3. Next Steps (`v1.0` Public Release)

1. **GitHub Actions CI:** Automated workflow running `npm run check && npm test` on push & PRs.
2. **GitHub Releases (`v1.0`):** Attach tagged release artifacts (signed/release Android APK + Windows Portable ZIP + SHA-256 checksums).
3. **Quality-of-Life Polish:** Optional multi-select batch Queue actions in Android and Finder WebDAV mount polish on macOS.
