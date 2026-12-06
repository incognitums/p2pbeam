# p2pbeam Technical Specification (v2 — P2P MCP Tunnel & Pairing Console)

## 1. Overview & Goals

`p2pbeam` connects local MCP servers on a host machine (Windows) to a client machine (`lindesk` / Termux / Linux / another PC) over `p2pgate` (`HyperDHT` P2P TCP mux tunnels) **without Tailscale, public ingress, or `/etc/hosts` edits**.

- **Zero modification to `p2pgate`**: `p2pbeam` requires modules from `p2pgate/src/*` via `lib/p2pgate-bridge.js` and spawns `p2pgate` CLI for server processes.
- **Zero conflict with `winhelm-console-gateway`**: Uses separate loopback ports (`18889`, `18888`, `18890–18893`, `8787`) and an isolated state directory (`~/.p2pbeam` or `--state-dir`).

---

## 2. Port Allocation (Non-Conflicting Default Map)

| Role | Host Bind | Default Port | Notes |
|---|---|---|---|
| Server Console UI | `127.0.0.1` | `18889` | Separate from `winhelm-console-gateway` admin (`18789`) |
| Client Console UI | `127.0.0.1` | `18888` | Loopback-only client pairing & status UI |
| `winhelm` target | `127.0.0.1` | `18790` → client `18890` | Pure TCP forward; client/IDE sends Bearer token |
| `lnwjud` target | `127.0.0.1` | `64465` → client `18891` | Local bridge target |
| `browse` target | `127.0.0.1` | `19989` → client `18892` | Local bridge target |
| `p2pbeam` Lite (6 tools) | `127.0.0.1` | `8787` → client `18893` | Built-in workspace-scoped MCP server (`server.js`) |

---

## 3. Security Model

1. **Loopback-only binding**: Both consoles, `p2pgate` targets, client listeners, and `server.js` bind exclusively to `127.0.0.1`.
2. **Console UI protection (`lib/http-ui.js`)**:
   - Per-start random 24-byte hex Bearer token delivered in URL fragment (`http://127.0.0.1:<port>/#t=<token>`), never in query strings.
   - Strict `Host` header check (`127.0.0.1:<port>` or `localhost:<port>`) against DNS rebinding.
   - Strict `Origin` header check against cross-origin CSRF.
   - Constant-time token comparison (`crypto.timingSafeEqual`).
3. **Target Port Allowlist (`lib/targets.js`)**:
   - Only `host === "127.0.0.1"` is accepted.
   - Port must be integer `1024..65535`; target name must match `/^[A-Za-z0-9_-]{1,32}$/`.
   - Disabled targets are omitted from `p2pgate-server.json`.
4. **Device Trust & Mutual Auth (`lib/devices.js`)**:
   - Headless `p2pgate server` uses `authMode: "password"` (SCRAM verifier) + `verificationMode: "hybrid"` + `trusted_devices` (`0o600`), avoiding interactive TTY/Session PIN dependency.
   - Devices can be approved as `trusted` (fastpath) or `scram` (password required), or revoked.
5. **WinHelm Bearer Token Policy**:
   - Tunnel forwards raw TCP only. The client/IDE supplies `Authorization: Bearer <token>` directly; `masterSecret` and WinHelm token are never mixed.

---

## 4. Pairing Formats (`lib/pairing.js`)

### 4.1 `BEAM1.` (Plaintext Compact String & QR)
Prefix `BEAM1.` followed by `base64url(JSON)`:
```json
{
  "v": 1,
  "s": "<64-hex masterSecret>",
  "p": "<optional connectionPassword>",
  "t": "<primary target name>",
  "lp": 18890,
  "ts": [["browse", 18892]],
  "n": "<optional host label>"
}
```
Compact field names keep multi-target strings within `p2pgate/src/qr.js` limits (versions 1–15, ≤ 523 bytes).

### 4.2 `BEAM1E.` & `.p2pbeam` (Encrypted Pairing Bundle)
Encrypted with `scrypt` (`N=16384, r=8, p=1`) + `aes-256-gcm` (16-byte salt, 12-byte IV, 16-byte auth tag):
```json
{
  "format": "p2pbeam-pair",
  "v": 1,
  "alg": "scrypt-aes-256-gcm",
  "salt": "<base64url>",
  "iv": "<base64url>",
  "tag": "<base64url>",
  "data": "<base64url>"
}
```
`BEAM1E.<base64url(JSON)>` wraps the same JSON object as a copyable string.

---

## 5. Console HTTP APIs

### 5.1 Server Console (`console-server.js`, default `:18889`)
All `/api/*` endpoints require `Authorization: Bearer <token>`.
- `GET /api/status` — process status (`gate`, `lite`), target reachability probes, `trusted_devices`, `hasConnectionPassword`, `hasWinHelmToken`
- `GET /api/logs` — recent stdout/stderr lines from managed `p2pgate` and `p2pbeam` processes
- `POST /api/gate/start | /api/gate/stop | /api/gate/restart` — manage headless `p2pgate server`
- `POST /api/lite/start | /api/lite/stop` — manage `p2pbeam/server.js`
- `POST /api/targets/toggle` — `{ name, enabled }`
- `POST /api/targets/upsert` — `{ name, label, port, clientPort, healthPath, authHint }`
- `POST /api/pairing/generate` — `{ targets?, includePassword?, passphrase? }` → `{ pairString, qrSvg, encryptedBundle, encryptedString, targets }`
- `POST /api/pairing/rotate-password` — rotates `connectionPassword` and SCRAM verifier
- `POST /api/devices/approve` — `{ key, mode, expires, label }`
- `POST /api/devices/revoke` — `{ key }`
- `POST /api/winhelm-token` — explicit read of `~/.winhelm/auth-token` for clipboard copy

### 5.2 Client Console (`console-client.js`, default `:18888`)
All `/api/*` endpoints require `Authorization: Bearer <token>`.
- `GET /api/status` — `{ state, hostName, publicKeyHex, lastError, tunnels, lastSaved, logs }`
- `POST /api/connect` — `{ input, passphrase?, password? }` → starts `--mux` client sessions via `p2pgate/src/client.js`
- `POST /api/disconnect` — closes all active tunnel sessions

---

## 6. CLI Interface (`cli.js`)

- `node cli.js console [--port 18889] [--state-dir ~/.p2pbeam]`
- `node cli.js client-ui [--port 18888] [--state-dir ~/.p2pbeam]`
- `node cli.js setup [--root <dir>] [--port 8787] [--password <pw>] [--dry-run]`
- `node cli.js pair BEAM1.xxxxx | --from-file <path> [--passphrase <pw>] [--port 18790] [--dry-run]`
- `node cli.js doctor`

---

## 7. State Directory Layout (`~/.p2pbeam` or `--state-dir`)

- `console.json` (`0600`) — console port, `connectionPassword`, target allowlist
- `p2pgate-server.json` (`0600`) — `p2pgate` server config (`masterSecret`, SCRAM `authPin.unattended`, `targets`)
- `trusted_devices` (`0600`) — enrolled client public keys (`trusted` / `scram`)
- `client_key.json` (`0600`) — client device Ed25519 keypair
- `config.json` (`0600`) — `p2pbeam/server.js` lite workspace config
