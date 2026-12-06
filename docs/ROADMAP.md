# p2pbeam Product Roadmap (From Prototype to Product)

> **P2P Loopback Tunnel & Direct File/MCP Bridge — Zero Cloud, Zero Tailscale, Zero Port-Forwarding.**

`p2pbeam` puts two things on top of one shared P2P engine (`p2pgate` / HyperDHT):
a **file handoff** that a non-technical user can do with a QR code, and a **loopback MCP
bridge** for developers and agents. Transport stays in `p2pgate`; this project owns
targets, pairing UX and packaging.

---

## 1. Non-Goals (decide before adding features)

These are refusals, not TODOs. A proposal that breaks one of them is a different product.

| Never | Why |
|---|---|
| **Public ingress / relay account / hosted URL** | The moment a URL exists, someone else holds the entrance; that is the thing this project avoids |
| **VPN / TUN / IP layer** | Needs privileges and destroys the loopback-only story (`p2pgate` makes the same call) |
| **Multi-tenant / team SSO / shared workspaces** | One owner per machine in this line of versions; identity belongs to the transport, not here |
| **Custody of other protocols' credentials** (SSH keys, cloud tokens) | Keeps the trust boundary small: the client only ever names a target |
| **Continuous folder sync** (Dropbox-like daemon) | v2 ships *sessions* with a TTL, not a background mirror |
| **Forking `p2pgate`** | Transport changes go upstream as issues; this repo adds targets and UX only |

Core principles (unchanged, and still non-negotiable):

1. **Loopback-only (`127.0.0.1`)** — never bind an inbound service to LAN/WAN.
2. **Zero public ingress** — no central relay account, no public URL.
3. **Explicit allowlist** — only enabled loopback ports or shared folders are exposed.
4. **Encrypted / authenticated pairing** — `BEAM1.` + QR for convenience,
   `BEAM1E.` / `.p2pbeam` (scrypt + AES-256-GCM) for untrusted channels,
   SCRAM + `trusted_devices` for device trust.

---

## 2. Users & Success Metrics

| Persona | Primary job | Definition of "it worked" |
|---|---|---|
| **General user** | Hand files between Windows ↔ Android, Linux ↔ Android, Android ↔ Android | Scan QR → see the listing → download (or drop into the inbox) without a terminal |
| **Developer / agent** | Reach a loopback MCP server on another machine | One command on each side, tool call round-trip, no Tailscale, no public port |

Metrics we will actually measure (baseline recorded when the phase closes):

| Metric | Target | How measured |
|---|---|---|
| Time to first file (fresh pair) | ≤ 3 UI actions, ≤ 60 s after install | Screen recording of a clean-machine run |
| Transfer integrity | 100 MB, checksum equal | `sha256` before/after |
| MCP round-trip | ≤ 150 ms (`tools/list`, local Wi-Fi) | `test-console.js` timer |
| Recovery after a network blip | forward usable ≤ 10 s | toggle Wi-Fi off/on for 30 s |
| Client footprint | APK/RAM budget fixed after the Phase 2 spike | `du` / `adb shell dumpsys meminfo` |

---

## 3. Where We Are Today (2026-12-02)

| Area | State |
|---|---|
| CLI (`cli.js`) | `console`, `client-ui`, `qr`, `setup`, `pair`, `doctor` (`--open` on Windows/Linux/Termux) |
| Pairing (`lib/pairing.js`) | `BEAM1` plain string + QR (SVG & terminal), `BEAM1E` / `.p2pbeam` encrypted bundle |
| Server console (`:18889`) | Windows Tray (`start-tray.cmd`), target allowlist (Auto/Edit/Delete/Reset), start/stop forward, Lite workspace editor, pairing + QR, trusted devices |
| Client console (`:18888`) | 6-digit PIN + `/open?code=`, paste/upload/QR scan + Preview & Confirm, connect `--mux`, JSON snippet for IDEs |
| MCP lite (`server.js`) | 6 tools, workspace-bounded, `job_run` allowlist, audit JSONL |
| Tests | **63 checks green** — `test-cli.js` 21/21, `test-console.js` 15/15, `selftest.js` 27/27 |
| Not started | `package.json`, CI, one-step pairing for a *new* device, forward auto-recovery, upload inbox, Android app |

Known gaps carried over from v1 (both are first-run UX, not protocol work):

- **First pairing needs a password or a server-side device approval.** `pair` alone fails on
  a brand-new client key (challenge), so "one command + one pairing" is still not true.
- **A dead tunnel is reported but not healed.** `doctor` explains; nothing restarts the
  forward automatically.

---

## 4. Platform Matrix (target state)

| Platform | Role | Distribution |
|---|---|---|
| **Windows** | Server + Client | Tray + Edge `--app` console (dev: `node`; end user: portable ZIP with bundled `node.exe`) |
| **Linux** | Server + Client | `npm install -g p2pbeam` + browser console + `systemd --user` unit |
| **Termux (Android)** | Dev client / server | `npm install -g p2pbeam` + browser console (`termux-open-url`) |
| **Android (general)** | Standalone app | `.apk` (Kotlin UI + CameraX + foreground service + embedded Node/HyperDHT, `arm64-v8a`) |

---

## 5. Phases

Each phase lists **deliverables**, **acceptance** (how we prove it), **risks** and a rough
**effort** (S ≤ 2 days, M ≤ 1 week, L > 1 week).

### Phase 0 — Baseline & Foundations (now) · Effort M

**Goal:** make the current prototype installable, testable in CI, and honest on first run.

- `package.json` (`bin`, `engines >= 20`, `files`, Apache-2.0) and a decided npm name
  (fallback `@scope/p2pbeam` if `p2pbeam` is taken).
- Pin `p2pgate >= 1.16.0` (it ships `share --file` and the client PWA we reuse).
- CI: run the three suites on Windows + Linux across Node 20/22/24.
- One-step pairing for a new device: choose `--password` at pair time **or** an explicit
  server approval, and write the decision down.
- Forward auto-recovery: health check + restart, with a one-sentence reason when it fails.
- Local MCP bridge support (reusing the `winhelm-console-gateway` `local-bridges` pattern):
  `stdio → HTTP MCP` (e.g., `browse.exe mcp`) and `HTTP Proxy` (`targetExePath` auto-port +
  `Host: 127.0.0.1` rewrite for strict-localhost desktop MCP apps), plus one-click IDE snippets
  (`agy`, `Claude`, `Cursor`, `Codex`) on the Client Console.
  - *Guardrails:* reuse an already-running bridge or bind non-conflicting fallback ports (`EADDRINUSE`-safe);
    `stdio` commands come strictly from server-side allowlist config (never client input);
    resolve auto-ports via `Get-NetTCPConnection` on Windows and `ss`/`/proc` on Linux.

**Acceptance**
- `npm pack` → install the tarball on a clean machine → `p2pbeam doctor` is green.
- CI green on both OS; 63 checks still pass.
- New device: `setup` (server) + `pair` (client) → tool call, **without** a manual
  `p2pgate devices add`.
- Kill the network for 30 s → forward recovers by itself, or `doctor` says why.
- A `stdio` MCP tool (e.g. `browse`) and an auto-port HTTP MCP app are reachable through the
  Client Console loopback URL without Tailscale.

**Risks:** npm name unavailable; CI port collisions; Node version drift in `hyperdht`.

---

### Phase 1 — Two-Way File Share (reuse the transport) · Effort L

**Goal:** the general-user persona works end to end, with no new transport code.

Deliverables:

- Reuse `p2pgate share --file` for **read** and the 1.16 client PWA viewer; do not fork it.
- Add a **write side**: an `inbox` target with
  - bounded uploads (per-file and per-day quota, disk-full handling),
  - atomic write (temp + rename), no symlink follow, filename sanitising,
  - read/write scope per device (a receive-only device cannot upload),
  - MIME sniffing and an explicit warning for installable payloads (`.apk`).
- One "share session" model: one folder pair, TTL, revoke.
- Tests: traversal, symlink, oversize, partial upload, concurrent upload, revoke.

**Acceptance**
- Fresh pair: pick a folder → the other device sees the listing in ≤ 10 s.
- 100 MB download completes, `sha256` matches.
- Upload only when the inbox is enabled; 100% of traversal/symlink attempts rejected.
- Revoke → new requests fail immediately (already-open reads may finish).
- Works for Windows server + Windows client **and** Windows server + Termux client.

**Risks:** Android scoped storage (SAF) for the inbox; mobile background limits; upload
abuse / disk exhaustion; large-file resume semantics.

---

### Phase 2 — Android Spike, then APK MVP · Effort M (spike) + L (MVP)

**Spike first (timeboxed, 2–3 days).** Prove or kill the runtime before building UI:

- `nodejs-mobile` (or a prebuilt `libnode`) on `arm64-v8a` **plus** `hyperdht` native
  addons (`udx-native`, `sodium-native`).
- **Kill criteria:** DHT handshake cannot complete, or the build is not reproducible, or
  the APK exceeds 120 MB with no credible path down.
- **Fallback if killed:** keep Termux + PWA as the supported path and document it; do not
  sink more time into the APK.

**APK MVP (only if the spike passes)**

- Receive: CameraX scans `BEAM1`/`BEAM1E` → connect → listing → download → install via
  `FileProvider`.
- Send: pick files → start the share + foreground service (wakelock) → show the QR.
- Background: survive 5 minutes with the screen off; notification shows progress + stop.

**Acceptance**
- Connect ≤ 15 s on 4G; 50 MB transfer with matching checksum; 5-minute background run.
- A QR produced by the `p2pbeam Console` (`BEAM1`/`BEAM1E`) or `p2pgate` 1.16 share page (`p2pgate://`) scans and connects.
- No secret in logs; state directory `0600`.

**Risks:** store policy for P2P apps (Play may reject → F-Droid/sideload), battery, APK
size, bundling `node.exe`/`libnode` license and `NOTICE` obligations.

---

### Phase 3 — Desktop Packaging · Effort M

- **Windows:** portable ZIP (`node.exe` + `p2pbeam` + `p2pgate` + `start-tray.cmd`),
  Authenticode signing if a certificate is available, no installer required.
- **Linux:** `deploy/p2pbeam-console.service` (`systemd --user`) and `install-linux.sh`.
- Update path: version check + "restart required after upgrade" note (see §6).

**Acceptance:** clean Windows VM without Node → unzip → tray → pair → transfer; uninstall
leaves no service behind.

---

### Phase 4 — Hardening & Release · Effort M

- E2E matrix Windows ↔ Linux ↔ Android; security audit of the upload path and pairing.
- Rate limits, request logging, `SECURITY.md`, troubleshooting guide.
- Versioning + changelog + release checklist executed once end to end.

**Acceptance:** audit findings closed or explicitly accepted; E2E green on three OS;
one release shipped through the documented process.

---

## 6. Dependency Contract with `p2pgate`

| Topic | Rule |
|---|---|
| Version | `>= 1.16.0 < 2` — 1.16.0 brings `share --file` and the client PWA we build on |
| Interaction | Server spawns `p2pgate` CLI; `lib/*` and `console-client.js` also `require()` `p2pgate/src` modules (`client.js`, `keygen.js`, `qr.js`, `device-registry.js`, `crypto-utils.js`, `quickstart.js`). State queries use `status --json`/control socket; never parse human-readable output |
| Upgrade | After `npm i -g p2pgate@x` the forward **must be restarted** — `--version` proves the install, not the running process |
| Direction | Missing transport features go upstream as issues; this repo does not patch `p2pgate` |

---

## 7. Consolidated Risks

| Risk | Impact | Mitigation |
|---|---|---|
| `hyperdht` native addons on Android | Phase 2 dies | Timeboxed spike with kill criteria + Termux/PWA fallback |
| Play Store rejects a P2P app | No store distribution | Sideload + F-Droid first; treat Play as optional |
| Upload abuse / malware (`.apk`) | User harm, reputation | Quotas, explicit warning, hash + size shown, never auto-install |
| Android scoped storage | Inbox unusable | App-specific directory or SAF tree picker; test on Android 13+ |
| npm name taken | Can't publish as `p2pbeam` | Scope fallback; decide in Phase 0 |
| p2pgate breaking change | Client breaks | Version pin + CI matrix against the pinned release |
| iOS users | Can't use the camera path | Out of scope for v2; documented limitation |
| Support load | Owner burnout | `doctor` first, then troubleshooting doc; no phone support model |

---

## 8. Out of Scope (revisit later, with a new decision)

iOS app · public ingress for hosted assistants · folder sync daemon · multi-user /
multi-tenant · VPN/TUN · hosted relay service.

---

## 9. Change Log of This Document

- **2026-12-02 (rev 3)** — Added `local-bridges` (`stdio → HTTP MCP` & `auto-port` HTTP proxy) and IDE config snippets to Phase 0 so the MCP/Dev workflow is complete without Tailscale.
- **2026-12-02 (rev 2)** — Synced §3, §5 Phase 2 acceptance (`BEAM1`/`BEAM1E` QR), and §6 `p2pgate/src` module dependency contract with current implementation.
- **2026-12-02** — Rewritten: added non-goals, success metrics, current status (63 checks),
  Phase 0 baseline, acceptance criteria, dependency contract and consolidated risks.
  Phase order changed: file share before desktop packaging, Android spike timeboxed.
- 2026-12-01 — Initial version (V2.0–V2.3 sketch).
