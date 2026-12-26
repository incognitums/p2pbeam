<p align="center">
  <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/logo.png" width="128" height="128" alt="p2pbeam logo" />
</p>

<h1 align="center">p2pbeam</h1>

<p align="center">
  Direct P2P File Sharing &amp; WebDAV Air-Drive over HyperDHT + Encrypted LAN Direct<br />
  <strong>Zero Cloud · Zero Tailscale · Zero Port-Forwarding</strong>
</p>

<p align="center">
  <a href="https://www.npmjs.com/package/p2pbeam"><img src="https://img.shields.io/npm/v/p2pbeam.svg" alt="npm version" /></a>
  <a href="https://github.com/incognitums/p2pbeam/releases"><img src="https://img.shields.io/github/v/release/incognitums/p2pbeam" alt="GitHub Release" /></a>
  <a href="https://sonarcloud.io/summary/new_code?id=incognitums_p2pbeam"><img src="https://sonarcloud.io/api/project_badges/measure?project=incognitums_p2pbeam&metric=alert_status" alt="Quality Gate Status" /></a>
  <a href="https://sonarcloud.io/summary/new_code?id=incognitums_p2pbeam"><img src="https://sonarcloud.io/api/project_badges/measure?project=incognitums_p2pbeam&metric=security_rating" alt="Security Rating" /></a>
  <a href="https://sonarcloud.io/summary/new_code?id=incognitums_p2pbeam"><img src="https://sonarcloud.io/api/project_badges/measure?project=incognitums_p2pbeam&metric=reliability_rating" alt="Reliability Rating" /></a>
  <a href="https://sonarcloud.io/summary/new_code?id=incognitums_p2pbeam"><img src="https://sonarcloud.io/api/project_badges/measure?project=incognitums_p2pbeam&metric=sqale_rating" alt="Maintainability Rating" /></a>
  <a href="https://github.com/incognitums/p2pbeam/blob/main/LICENSE"><img src="https://img.shields.io/badge/License-Apache_2.0-blue.svg" alt="License" /></a>
</p>

<p align="center">
  <strong>English</strong> · <a href="https://github.com/incognitums/p2pbeam/blob/main/README.th.md">ภาษาไทย</a>
</p>

---

**p2pbeam** delivers peer-to-peer file transfers and WebDAV network drives on local loopback `127.0.0.1` over [`p2pgate`](https://www.npmjs.com/package/p2pgate) (`HyperDHT`) — with **no cloud relays, no Tailscale, and no router port-forwarding**, plus automatic **Encrypted LAN Direct (`⚡ LAN`)** acceleration whenever peers share the same local network.

> **p2pbeam v1 (File-Only):** Focused purely on P2P file sharing and WebDAV Air-Drive. The legacy release that included multi-target MCP bridging is preserved at Git tag `archive-with-mcp`.

---

## Key Highlights (`v0.6.30` CLI & Desktop / `v0.6.30-slim` Android)

- **Native Rust Desktop App (`p2pbeam-desktop.exe`):** Lightweight Windows native GUI (`eframe`/`egui`, ~6 MB single binary with Thai font support), System Tray (`Start with Windows` & `Restart Console Server`), scrollable sidebar navigation, draggable **Floating Air-Drive Sync Card**, and one-click Desktop/Startup installer (`desktop/Install-p2pbeam-Desktop.cmd`).
- **USB Direct (`🔌 USB Tethering`):** Auto-detects Windows **Remote NDIS / USB tethering** adapters (ranked ahead of Wi-Fi) with live `USB Direct` header/client badges and a 1-tap `🔌 USB Tethering` shortcut on Android.
- **Live PC Audio Streaming (PC → Android / Browser):** Stream live PC audio over the encrypted **P2P Tunnel** or **LAN Direct** WebSocket proxy with a Persistent Mini-Bar, **Saved Channels** (1-tap auto-connect P2P), and Lock Screen controls.
- **Remote PC Keyboard (`⌨️ Type`):** Type Thai/English from PC (`Keyboard` tab) directly into any Android app via the `p2pbeam Remote Keyboard` IME — featuring an explicit **ON/OFF toggle**, **Live Checklist**, clickable **`Ready Devices`** pills, **per-device targeting**, **Live Keystroke Mode**, and chat **`Send`** (`Ctrl+Enter = Send` + IME `➤` button; enable *"Enter key sends"* in LINE Settings → Chats for instant Send).
- **Clipboard Sync (10-Item History + Per-Device Targeting):** Dedicated Desktop **`Clipboard`** tab and Android **`📋 Note`** BottomSheet with Copy, Delete, Clear All, and per-device targeting.
- **Full File Manager Suite & Zero-Cloud Daily Tools:** Remote & Local **Move / Copy / New Folder**, **Zip Extract** (Zip Slip guarded) & **Compress to `.zip`**, **File Details & SHA-256**, rounded list thumbnails, incremental **Auto Photo Backup**, and **Settings Backup / Restore** (`.json`, never exporting tokens or keys).
- **Server Console "Connect to Peer" Tab (Windows ↔ Linux):** Paste `B2.` / `BEAM1.` / `BEAM1E.` pairing codes or load `.p2pbeam` bundles directly inside the main Server Console (`18889`) to connect to another PC/NAS/phone without launching a separate client UI — with automatic free loopback port fallback on `EADDRINUSE`, one-click Web Share, Air-Drive mount, VFS cache sync status, and **Clear Logs**.
- **Direct P2P + Encrypted LAN Direct (`⚡ LAN`) + Optional Iroh QUIC (`--transport iroh`):** Connects across the internet via end-to-end encrypted `HyperDHT` E2EE (default), automatically upgrades same-LAN traffic to a direct **TLS 1.3 (ECDSA P-256 + SHA-256 Certificate Pinning + 256-bit token)** fast path, and falls back seamlessly to P2P when switching networks — with hardened auth error classification, serialized tunnel recovery, loopback P2P `keepAlive: false` (eliminates stale `ECONNRESET` retries), client-cancel log filtering, and bundled optional `p2pgate-rs` (`--transport iroh` with hourly slot rotation and live `🚀 Iroh DIRECT` / `☁️ Iroh RELAY` route badges).
- **Air-Drive (WebDAV `/dav/`, Drive Selector `Auto` / `Z:`–`D:`, `Network` / `Local` Mode & VFS Cache Sync Card):** Mount any PC or NAS folder on your phone or desktop, or mount your phone's storage in Windows Explorer with one click — featuring a **custom drive-letter selector (`Auto` + `Z:`–`D:` with immediate busy-drive detection)**, a **Windows mount-mode selector (`Network Drive (Fast)` via `--network-mode` for fast media/NAS folder browsing vs `Local Drive (Compat)` for apps that refuse Network Drives)**, **real-time VFS cache sync progress (`⏳ Syncing cache → device` / `✓ Cache synced`) + unmount guard** via loopback `rclone --rc` (in Consoles & Windows Tray), **real RFC 4331 disk quota**, **`🚀 Enable Unlimited (rclone)`** (`rclone` + `WinFsp` tuned with `--vfs-read-chunk-streams=1`, `--vfs-read-chunk-size=256K` scaling to `64M`, `--buffer-size=0`, `--dir-cache-time=5m`, `--attr-timeout=1m`), **`🔓 Unlock 4 GB`**, persistent `SmartLoopbackRouter`, and real transfer-size WebDAV download logging (`> 512 KB` or full file).
- **Clean NAS / OS Metadata Filtering:** Automatically hides Synology/OS system clutter (`@eaDir`, `#recycle`, `#snapshot`, `.DS_Store`, `._*`, `Thumbs.db`, `desktop.ini`) across Web UI listings, `.zip` folder downloads, and WebDAV Air-Drive (override with `P2PBEAM_SHOW_SYSTEM_FILES=1` or extend via `P2PBEAM_IGNORE_NAMES`).
- **Native Android App (`v0.6.30-slim`, ~21 MB, `arm64-v8a` — includes slim `p2pgate-rs` Iroh QUIC engine):**
  - **Multi-Select & System Share-Sheet (`Share → p2pbeam`):** Long-press or tap `☑` in **Files** (Remote & Local) to batch Download/Upload/Delete selected items, or use Android's **Share** menu from any app (Gallery, LINE, Telegram) to send files directly to a connected peer.
  - **Recursive Folder Download (No `.zip`):** Tap **Download Folder** on any remote folder to queue all files and subfolders directly into `ALL_FILES`, `SAF_TREE`, or `MediaStore` while preserving the full directory hierarchy — ideal for large folders without `.zip` RAM limits.
  - **Unicode / Thai Filename Downloads & Unified Dark-Navy Dialogs:** Full RFC 5987 `filename*` download/ZIP headers with `/dav/`-first non-ASCII fallback (works even against `<= v0.6.14` servers), safe UTF-8 filename sanitization & short `.part` temp names, opt-in **`🐞 Debug Logging`** (1 MB rotating log, redacted sharing/export, and always-on `crash.log`), and consistent dark-navy AlertDialogs & text inputs.
  - Distinct **Emerald-Green Download (`#16A34A`)** and **Sky-Blue Upload (`#0EA5E9`)** tray icons across List / Compact / Details views, Transfer Queue, In-App Previewer, and Web File Share.
  - Zero-dependency native **Background Audio Player** (smooth audio fade-out/fade-in & UI track transitions, **embedded album cover art** in Full/Mini-Player & Lock Screen, `MediaSession` Lock Screen controls, persistent Mini-Player bar, **full-screen swipeable Player ↔ Playlist**, long-press/handle **drag-and-drop track reordering**, Shuffle/Repeat, Speed `0.75x–2x` & Sleep Timer pickers, auto-resume) and **Full-Screen Video Player** (edge-to-edge dark cutout support, `-10s/+10s` double-tap seek, speed picker, rotation toggle, screen lock).
  - **Folder Bookmarks, Recent History & Full-Screen Custom Playlists** (browse Local/Remote folders & files directly inside any playlist, 1-tap audio folder quick-bar & folder `⋮ → Add Folder to Playlist`, natural alphanumeric sorting, and drag-to-reorder), plus **Files tab state persistence** across `Files` / `Connect` / `Share` tabs, **zoomable images**, **PDF/Office/text** previewer, and 1-screen **Phone Air-Drive** host with **Biometric / Device Credential Security**.
- **Quick Terminal Share (`p2pbeam share`):** Instant single-process terminal sharing with compact **`B2.`** pairing codes and **33×33 ANSI QR** cards.
- **Linux Headless / Docker / Synology NAS:** Built-in remote console mode with admin token & strict CSRF protection — see [docs/DOCKER_NAS.md](docs/DOCKER_NAS.md).

---

## Screenshots

### Desktop Server Console

<p align="center">
  <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/console-fileshare.png" width="820" alt="p2pbeam Server Console — File Share" />
</p>

| Pairing & QR Generator | Clients, Air-Drive & Security |
| :---: | :---: |
| <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/console-pairing.png" width="420" alt="Pairing & QR Generator" /> | <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/console-security.png" width="420" alt="Clients & Security" /> |

### Android App (`v0.6.30-slim`)

| Connect & Peers | Remote (`Full · ⚡ LAN`) | Local Upload (`SAF`) | Phone Air-Drive |
| :---: | :---: | :---: | :---: |
| <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-connect.png" width="200" alt="Android Connect" /> | <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-remote-lan.png" width="200" alt="Android Remote LAN Direct" /> | <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-local-upload.png" width="200" alt="Android Local Upload" /> | <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-phone-airdrive.png" width="200" alt="Android Phone Air-Drive" /> |

| Audio Player (Dark) | Playlist Queue | Player Options | Speed Picker |
| :---: | :---: | :---: | :---: |
| <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-audio-player.png" width="200" alt="Android Audio Player" /> | <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-audio-playlist.png" width="200" alt="Android Playlist Queue" /> | <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-audio-options.png" width="200" alt="Android Audio Player Options" /> | <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-audio-speed.png" width="200" alt="Android Playback Speed Picker" /> |

---

## Quick Start

### Prerequisites
- **PC / Server:** `Node.js >= 20` (on Windows, install **WinFsp** if you want unlimited-size drive mounts via `rclone`)
- **Android:** Download `p2pbeam-android-0.6.30-slim.apk` (`arm64-v8a`) from [GitHub Releases](https://github.com/incognitums/p2pbeam/releases)

### Installation (Windows / Linux / macOS / NAS / Termux)
```sh
# Install globally from npm (recommended)
npm install -g p2pbeam

# Or run Quick Share directly without global install via npx
npx p2pbeam share ./folder

# Or install directly from GitHub / clone locally for development
npm install -g github:incognitums/p2pbeam
git clone https://github.com/incognitums/p2pbeam.git && cd p2pbeam && npm install
```

### Workflow 1 — Windows PC ↔ Android
1. **PC (Server Console):** Run `p2pbeam tray` (or `start-tray.cmd` / `p2pbeam console --port 18889 --open`) and click **Start Tunnel** (`File Share` and the `B2.` QR start automatically).
2. **Android:** Open **p2pbeam** on the **Connect** tab → tap **Scan QR** and scan the code on your PC.
3. **Transfer files:** Tap the green Download button to pull files from PC, tap any file to preview, or switch to the **Local** tab and tap the blue Upload button to beam files back.
4. **Phone → PC Air-Drive:** On the mobile **Share** tab, toggle **"Allow connected PC to Web View / Map Drive"** and tap **Start Share**. On your PC under **Clients & Security → Live Connected Clients**, pick a drive letter (`Auto` or `Z:`–`D:`) and click **🌐 Web View** or **💿 Map Drive**.

---

## 1. Quick Terminal Share (`p2pbeam share`)

Share any folder straight from the terminal with no Web Console overhead, printing a compact **`B2.`** pairing code and **33×33 ANSI white-card QR**:

```sh
# Read-only ephemeral share (cleans up temporary state on Ctrl+C)
p2pbeam share /path/to/folder

# Enable uploads / full file management with custom name and TTL
p2pbeam share /path/to/folder --upload --name DS224-QUICK --ttl 30m
p2pbeam share /path/to/folder --full --persist --passphrase my-secret

# Use legacy BEAM1. format or disable QR / ANSI colors
p2pbeam share /path/to/folder --beam1 --no-color
```

---

## 2. Server Console Web UI (`p2pbeam console` & `p2pbeam tray`)

Manage shared folders, Pairing / QR codes, trusted devices (`trusted_devices`), and live **Revoke / Unblock** controls in real time:

```sh
# Windows: launch the p2pbeam System Tray app (reliable hidden STA PowerShell launcher)
p2pbeam tray

# All platforms: launch the Server Console Web UI from the terminal
p2pbeam console --port 18889 [--open]
# UI URL: http://127.0.0.1:18889/#t=<token>
```

- Starting the **P2P Tunnel (`p2pgate`)** automatically launches **File Share** and **Encrypted LAN Direct**.
- Generate **Pairing & QR** credentials (`B2.` / `BEAM1.` / encrypted `.p2pbeam` bundle).
- Enforce device access policies (`Password + Trusted` or `Approved-Only`), **Revoke** / **Unblock**, **Reset Master Key**, and inspect **Live Logs**.
- Access **Live Connected Clients** sharing back from Android (**🌐 Web View** or **💿 Map Drive** with the `Auto` / `Z:`–`D:` drive-letter selector, real disk quota display, and Windows Air-Drive unlock controls).
- For Headless / LAN / Docker / Synology NAS deployments, see [docs/DOCKER_NAS.md](docs/DOCKER_NAS.md).

---

## 3. Client Side (Desktop / Linux / Termux / WebDAV Air-Drive)

### Client Web UI
```sh
p2pbeam client-ui --port 18888 [--open]
```
Paste `B2.` / `BEAM1.` / `BEAM1E.`, upload a `.p2pbeam` bundle, or tap **Scan QR**, then launch **🌐 Web View** (`http://127.0.0.1:18894/`) or pick a drive letter (`Auto` / `Z:`–`D:` on Windows) and click **💿 Map Drive** right from the Client Console.

### One-Command CLI Pairing & Air-Drive (`mount`)
```sh
# Open local Web View + WebDAV endpoint
p2pbeam pair <B2.xxx|BEAM1.xxx> [--port 18894]
p2pbeam pair --from-file p2pbeam-pair.p2pbeam --passphrase <pw>

# Air-Drive: auto-pick free Windows drive (or specify e.g. M:) / Linux mount point
p2pbeam mount <B2.xxx|BEAM1.xxx>
p2pbeam mount <B2.xxx|BEAM1.xxx> M:
p2pbeam mount <B2.xxx|BEAM1.xxx> ~/phone-drive

# Render terminal QR / run diagnostics / print version
p2pbeam qr <B2.xxx|BEAM1.xxx|URL>
p2pbeam doctor
p2pbeam --version
```

- **WebDAV (Air-Drive):** `http://127.0.0.1:18894/dav/` works with GNOME Files / Dolphin (`dav://127.0.0.1:18894/dav/`), `rclone mount`, or Windows Explorer, honoring `Read-Only` / `Upload` / `Full` permissions from the host.
- **Windows Air-Drive & LAN Speed Tips:**
  - Windows `WebClient` caps downloads at ~48 MB (`0x800700DF`) — click **`🚀 Enable Unlimited (rclone)`** in the Console to auto-configure `~/.p2pbeam/bin/rclone.exe` (uses 4 parallel streams for 4 GB+ files and needs no UAC prompt once `WinFsp` is installed).
  - If **`⚡ LAN Direct`** plateaus around 1–5 MB/s, the mobile device is likely on crowded **2.4 GHz Wi-Fi** — switch both PC (or wired Ethernet) and phone onto **5 GHz Wi-Fi** for full throughput.

---

## 4. Android App (`v0.6.30-slim`)

- **Remote PC Keyboard (`⌨️ Type`), Live PC Audio & Clipboard Sync (`📋 Note`):** Enable **`p2pbeam Remote Keyboard`** (`⌨️ Type` quick button with ON/OFF toggle & Live Checklist) to receive Thai/English typing and chat **`Send` (`➤`)** from PC, listen to **Live PC Audio** with Saved Channels (1-tap auto-connect P2P) and Lock Screen controls, and sync notes via **`📋 Note`** (10-item history + per-device targeting).
- **Full File Manager Suite, Auto Photo Backup & Settings Backup:** Move, Copy, New Folder, Zip Extract (Zip Slip guarded), Compress to `.zip`, File Details & SHA-256, rounded list thumbnails, 1-tap **`🔌 USB Tethering`** shortcut, incremental **Auto Photo Backup**, and **Settings Backup / Restore** (`.json`, never exporting tokens/keys).

- **Multi-Select & System Share-Sheet (`Share → p2pbeam`):** Toggle selection mode (`☑` button or long-press) in Remote/Local **Files** to batch Download, Upload, or Delete multiple files/folders, or receive files directly from other apps via `ACTION_SEND` / `ACTION_SEND_MULTIPLE`.

- **Color-Coded Transfer Actions & Unified Dark-Navy UI:** Consistent **Green Download (`#16A34A` / `#10B981`)** and **Sky-Blue Upload (`#0EA5E9` / `#0284C7`)** tray icons across List / Compact / Details views, Bottom Sheet, Transfer Queue, Previewer (`Save`), and Web File Share — paired with unified dark-navy cards & styled inputs across all dialogs and **RFC 5987 Unicode/Thai filename downloads** (`/dav/`-first non-ASCII fallback).
- **Clean 3-Tab Home UI & Opt-In Debug Logging:** Organized into **Connect** / **Share** / **Files** (retaining your last browsed Local folder when switching tabs) plus **⚙ Settings** (Device Public Key, Full Storage Access, custom Download folder, Preview Cache cleanup, Background & Battery setup, and opt-in **`🐞 Debug Logging`** with 1 MB rotation, `crash.log`, automatic secret redaction & `.log` share/export) and live **`· ⚡ LAN`** route badges.
- **Native Background Audio Player:** Zero-dependency `MediaPlayer` + `MediaSession` player for Local and streamed `/dav/` audio folders — includes **smooth audio fade-out/fade-in & UI track transitions**, **embedded album cover art** across Full Player, Mini-Player & Lock Screen, **Lock Screen & Quick Settings `MediaStyle` controls**, persistent **Mini-Player bar** (stays minimized when switching tracks), **full-screen horizontal swipe between Player and live-editable Playlist**, long-press or `⠿` handle **drag-and-drop track reordering**, natural alphanumeric **Sort**, Shuffle/Repeat, direct **Playback Speed (`0.75x–2x`)** & **Sleep Timer** pickers, and per-track auto-resume.
- **Native Full-Screen Video Player:** Plays Local and streamed `/dav/` videos (`MP4` / `WebM` / `MKV` / `MOV`) with true edge-to-edge dark display-cutout layout, auto-hiding controls overlay, `-10s` / `+10s` double-tap seek, speed picker, orientation toggle, screen lock, folder video queue, position auto-resume, and external app fallback.
- **Folder Bookmarks, Recent History & Full-Screen Custom Playlists:** Star Remote or Local folders, jump quickly via **Bookmarks / History** from the path bar, open **Full-Screen Custom Playlists** with built-in **Local/Remote Browser Picker** (multi-select tracks or 1-tap entire folder add), 1-tap audio-folder quick bar, folder `⋮ → Add Folder to Playlist`, **Sort** (`Name A→Z/Z→A`, `Size`, `Reverse`), and **drag-to-reorder**.
- **1-Screen Phone Air-Drive & Storage Switcher:** Pick **📱 Internal Storage**, **💾 SD Card**, **📁 This Folder**, **📥 Downloads**, **📷 Camera**, or **📂 More…**, choose `Read-Only` / `+ Upload` / `Full`, and set an Auto-Stop timer (`15m / 30m / 1h / Manual`) with automatic **SD Card / USB OTG** detection, `SAF → Path` resolution, animated **`STARTING…`** loading indicator before **`LIVE`**, and real phone storage quota reporting over WebDAV.
- **Mobile Security Suite:** Protect Start Share, privilege elevation, QR reveal (with Privacy Mask), folder changes, and Key Pair resets behind **BiometricPrompt / Device Credential**, plus **Lock App on Open**, **Fresh QR Code per session**, and **Auto-Stop Timer**.
- **Live Client Bridge, Keep-Alive & OEM Background Setup:** Holds `PARTIAL_WAKE_LOCK` and `WifiLock` continuously during active client sessions and shares so background peers stay connected, paired with an OEM-aware **Background & Wake-Up Setup** guide and warning banner (Xiaomi/HyperOS, Samsung, OPPO/Realme/OnePlus, Vivo/iQOO, Huawei/Honor); reopening the app restores active sessions automatically and reconnecting to the same host keeps mounted PC Air-Drives intact.
- **In-App Previewer:** Tap any Remote or Local file to preview **Images** (pinch/double-tap zoom), **Text/Code/Log** (up to 512 KB), **PDF**, **Office** (`.docx`/`.pptx`/`.xlsx`), and **Video/Audio** (HTTP Range streaming over `/dav/`, 80 MiB LRU cache).

Build instructions are in [android/README.md](android/README.md).

---

## Default Loopback Ports

| Service | Address | Default Port | Notes |
|---|---|---|---|
| **Server Console UI** | `127.0.0.1` | `18889` | Pass `--host 0.0.0.0` for Headless/NAS access (see [docs/DOCKER_NAS.md](docs/DOCKER_NAS.md)) |
| **Client Console UI** | `127.0.0.1` | `18888` | Paste pairing strings / Scan QR / open File Share & Air-Drive |
| **File Share & WebDAV** | `127.0.0.1` | `18894` | Endpoint for both host share (`files`) and client loopback tunnel |
| **Encrypted LAN Direct** | Private LAN IP | Ephemeral TLS port | Active only on shared LANs; verified via SHA-256 cert pin + 256-bit token |

---

## Documentation & Development

- **ภาษาไทย:** [README.th.md](README.th.md)
- **Architecture & API Spec:** [docs/SPEC.md](docs/SPEC.md)
- **Linux Headless / Docker / Synology NAS:** [docs/DOCKER_NAS.md](docs/DOCKER_NAS.md)
- **Android Build & App Guide:** [android/README.md](android/README.md)
- **Roadmap:** [docs/ROADMAP.md](docs/ROADMAP.md)

### Running Tests (from a source clone)

All test suites run in isolated temporary directories on ephemeral ports and never touch `~/.p2pbeam`, `~/.p2pgate`, or running instances:

```sh
npm run check
npm test
```

---

## License

[Apache-2.0](LICENSE)
