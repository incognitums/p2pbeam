# p2pbeam Technical Specification (`v1` — File-Only `v0.6.9-slim`)

## 1. Overview & Architecture

`p2pbeam` connects file sharing and WebDAV Air-Drive between hosts (Windows / Linux / Synology NAS / Android) over `p2pgate` (`HyperDHT` E2EE mux tunnels) on loopback `127.0.0.1` — **without Cloud storage, Tailscale, or router port-forwarding**.

When both peers share the same local subnet, `p2pbeam` automatically upgrades data traffic onto an **Encrypted LAN Direct (`⚡ LAN`)** fast-path over TLS 1.3 and falls back transparently to HyperDHT P2P on disconnect or timeout.

- **Zero modification to `p2pgate`:** `p2pbeam` calls `p2pgate/src/*` helpers via `lib/p2pgate-bridge.js` and spawns `p2pgate` CLI for server processes.
- **File-Only `v1` scope:** Only the single `files` target is exposed in Server Console / pairing payloads (the legacy multi-bridge / MCP code is preserved at Git tag `archive-with-mcp`).
- **Isolated state & ports:** Uses `~/.p2pbeam` (or `--state-dir`) and dedicated loopback ports (`18889`, `18888`, `18894`) so it never collides with other local services.

---

## 2. Port Allocation

| Role | Bind Address | Default Port | Notes |
|---|---|---|---|
| Server Console UI (`console-server.js`) | `127.0.0.1` (`0.0.0.0` headless) | `18889` | Separate Web UI / control plane for server & live clients |
| Client Console UI (`console-client.js`) | `127.0.0.1` | `18888` | Client pairing, File Share client, Air-Drive & Phone Share control |
| File Share & WebDAV (`lib/fileshare.js`) | `127.0.0.1` | `18894` | HTTP File Share (`/`, `/api/*`) + RFC 4918 WebDAV (`/dav/`) |
| Encrypted LAN Direct (`lib/lan-direct.js`) | `0.0.0.0` | Ephemeral (`0`) | TLS 1.3 data-plane mirror to loopback `127.0.0.1`; cert-pinned + token-gated |

---

## 3. Security Model

### 3.1 Console HTTP UI (`lib/http-ui.js`)
- Loopback mode delivers a per-start random 24-byte hex Bearer token via URL fragment (`http://127.0.0.1:<port>/#t=<token>`), never query strings.
- Headless/LAN mode (`--host 0.0.0.0`) requires `--token` / `P2PBEAM_CONSOLE_TOKEN` (`>= 8` chars) or auto-generates a 48-hex `console-admin.token` (`0600`) with session login (`/api/login`).
- Enforces strict `Host` validation (`127.0.0.1` / `localhost` on loopback; matching host or `--allowed-hosts` on LAN), strict `Origin` same-origin CSRF checks, and constant-time comparison (`crypto.timingSafeEqual`).

### 3.2 Device Trust & Mutual Authentication (`lib/devices.js`, `lib/clients.js`)
- Headless `p2pgate server` uses `authMode: "password"` (SCRAM verifier) with `verificationMode: "hybrid"` (`Password + Trusted` default or `Approved-Only`) and `trusted_devices` (`0600`).
- Supports real-time client listing (`GET /api/clients`), temporary or permanent revoking (`POST /api/clients/revoke`), unblocking (`POST /api/clients/unblock`), policy toggling (`POST /api/security/policy`), **Reset Master Key** (`POST /api/security/reset-master`), and **Reset Device Key Pair** (`POST /api/identity/reset`).

### 3.3 Encrypted LAN Direct Fast-Path (`lib/lan-direct.js`)
- **Ephemeral TLS 1.3 + Pinning:** `generateSelfSignedLanCert()` builds a runtime ECDSA P-256 self-signed X.509 certificate per session. Clients connect with `createPinnedHttpsAgent(certSha256)` which verifies the peer TLS socket's `fingerprint256` inside `'secureConnect'` **before any HTTP request bytes are written**.
- **Per-Session Auth Token:** Requires a 256-bit `x-p2pbeam-lan-token` header checked with constant-time hex comparison and stripped before forwarding to loopback.
- **Private Network Guard (Anti-SSRF):** `isPrivateLanIp()` & `isAllowedLanRemoteAddress()` allow only RFC 1918 (`10/8`, `172.16/12`, `192.168/16`), CGNAT (`100.64/10`), and link-local/ULA local addresses while rejecting public WAN IPs and external spoofing (`403 FORBIDDEN_REMOTE_IP` / `403 FORBIDDEN_LAN_TOKEN`).
- **Transparent Fallback:** `createSmartLoopbackRouter()` buffers idempotent requests (`GET`, `HEAD`, `OPTIONS`, `PROPFIND`) and transparently retries over P2P HyperDHT mux if LAN Direct drops or stalls.

### 3.4 File Share, Quota & WebDAV (`lib/fileshare.js`, `lib/webdav.js`)
- Strict path normalization and root confinement (`sanitizeFilename`, `sanitizeRelativePath`, realpath boundary checks); refuses path traversal (`403`).
- Access modes: `readonly`, `upload` (adds atomic `.part-` chunk/stream upload + SHA-256 + `mkdir`), and `full` (adds `rename` / `delete` / WebDAV `MOVE` / `DELETE`).
- Enforces configurable per-file caps (`--max-file-mb`, default `4096` MB) and daily upload quota (`--daily-quota-mb`, default `20480` MB).
- RFC 4918 WebDAV handler mounted at `/dav/` supports `OPTIONS`, `PROPFIND`, `GET` / `HEAD` with HTTP `Range` (`206`), `PUT` (including Windows `0-byte` + `LOCK`/`UNLOCK` + `PROPPATCH`), `MKCOL`, `COPY`, `MOVE`, and `DELETE`.

### 3.5 Mobile Security (`android/app/src/main/java/dev/p2pbeam/app/AuthGuardUi.kt`)
- Hardware-backed `BiometricPrompt` with Device Credential fallback protects starting Phone Share, raising share permissions, viewing pairing QR (covered by Privacy Mask), changing shared folders, and resetting device keys.
- Configurable **Lock App on Open**, **Fresh QR Code**, and **Auto-Stop TTL** timers.

---

## 4. Pairing Formats (`lib/pairing.js`)

| Prefix / Extension | Encoding | Use Case |
|---|---|---|
| `B2.<base64url>` | Compact binary (`encodeCompactPair`) | Default compact QR v4 (`33×33` modules), holds secret + optional PIN/password + `files:18894` + optional label |
| `BEAM1.<base64url>` | UTF-8 JSON `base64url` | Human-inspectable copy-paste & QR (`<= 523` bytes) |
| `BEAM1E.<base64url>` / `.p2pbeam` | `scrypt` (`N=16384,r=8,p=1`) + `aes-256-gcm` | Passphrase-encrypted string or file bundle for sharing over untrusted channels |

---

## 5. HTTP APIs

All `/api/*` endpoints require `Authorization: Bearer <token>` (or valid session cookie) and matching `Host` / same-origin `Origin`.

### 5.1 Server Console (`console-server.js`, default `:18889`)
- **Public health/open:** `GET /healthz`, `GET /`, `GET /open`
- **Status & Logs:** `GET /api/status`, `GET /api/logs`
- **Gate & File Share:** `POST /api/gate/start | /api/gate/stop | /api/gate/restart`, `POST /api/fileshare/start | /api/fileshare/stop`
- **Pairing & Security:** `POST /api/pairing/generate`, `POST /api/pairing/rotate-password`, `POST /api/security/policy`, `POST /api/security/reset-master`, `POST /api/open-ticket`
- **Devices & Clients:** `GET /api/clients`, `POST /api/clients/revoke`, `POST /api/clients/unblock`, `POST /api/devices/approve`, `POST /api/devices/revoke`
- **Peer Bridge & Air-Drive:** `POST /api/clients/peer/open | /api/clients/peer/mount | /api/clients/peer/unmount | /api/clients/peer/close`, `POST /api/airdrive/unlock-limit`, `POST /api/airdrive/install-rclone`

### 5.2 Client Console (`console-client.js`, default `:18888`)
- **UI & Auth:** `GET /`, `GET /open`, `POST /api/login`
- **Tunnel & Identity:** `GET /api/status`, `GET /api/logs`, `POST /api/preview`, `POST /api/connect`, `POST /api/disconnect`, `POST /api/identity/reset`
- **Phone / Peer Share:** `GET /api/share/status`, `POST /api/share/start | /api/share/update | /api/share/stop | /api/share/pc-airdrive`
- **Air-Drive & Windows Helpers:** `POST /api/airdrive/mount | /api/airdrive/unmount | /api/airdrive/unlock-limit | /api/airdrive/install-rclone`

### 5.3 File Share & WebDAV (`lib/fileshare.js`, default `:18894`)
- **Web UI & Health:** `GET /` (`SHARE_HTML`), `GET /health` / `GET /healthz`
- **File Operations:** `GET /api/list`, `GET /api/download`, `GET /api/download-zip`, `POST /api/upload`, `POST /api/mkdir`, `POST /api/rename`, `POST /api/delete`, `GET /api/logs`
- **Live Client Announcement:** `POST /api/peer-share` (carries share readiness + `lanDirect` announcement for PC Web View / Air-Drive)
- **WebDAV:** `OPTIONS|PROPFIND|GET|HEAD|PUT|MKCOL|COPY|MOVE|DELETE|LOCK|UNLOCK /dav/*`

---

## 6. CLI Interface (`cli.js`)

- `node cli.js share [dir] [--readonly|--upload|--full] [--name <label>] [--ttl 30m] [--ephemeral|--persist] [--state-dir <dir>] [--passphrase <pw>] [--beam1] [--no-color] [--no-qr]`
- `node cli.js console [--host 127.0.0.1] [--port 18889] [--state-dir ~/.p2pbeam] [--token <secret>] [--name <label>] [--auto-start] [--share-dir <dir>] [--access-mode readonly|upload|full] [--print-pairing] [--allowed-hosts <csv>] [--open]`
- `node cli.js client-ui [--port 18888] [--state-dir ~/.p2pbeam] [--open]`
- `node cli.js qr <B2.xxx|BEAM1.xxx|URL> [--open]`
- `node cli.js pair <B2.xxx|BEAM1.xxx> | --from-file <path> [--passphrase <pw>] [--port 18894] [--dry-run]`
- `node cli.js mount <B2.xxx|BEAM1.xxx> [Z:|/mnt/phone] [--from-file <path>] [--passphrase <pw>] [--port 18894] [--dry-run]`
- `node cli.js doctor`

---

## 7. State Directory Layout (`~/.p2pbeam` or `--state-dir`)

- `console.json` (`0600`) — console port, `connectionPassword`, `fileShare` settings, `files` target
- `p2pgate-server.json` (`0600`) — `p2pgate` server config (`masterSecret`, SCRAM `authPin.unattended`, `targets`, `auditLog`)
- `trusted_devices` (`0600`) — enrolled client public keys (`trusted` / `scram`) and blocklist metadata
- `client_key.json` (`0600`) — client device public keypair
- `console-admin.token` (`0600`) — auto-generated 48-hex admin token for non-loopback `--host 0.0.0.0` sessions
- `console.runtime.json` — active console PID, port, and ephemeral runtime Bearer token
- `p2pbeam.log` / `p2pgate-audit.jsonl` — rotated diagnostics & transport audit logs
- `bin/rclone.exe` *(Windows optional)* — managed `rclone` binary installed via 1-Click `🚀 Enable Unlimited (rclone)`
