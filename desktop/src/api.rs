use serde::{Deserialize, Serialize};
use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::thread;
use std::time::{Duration, Instant};

#[cfg(windows)]
use std::os::windows::process::CommandExt;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

/// Matches `writeJsonPrivate(runtimePath, { pid, host, allowRemote, port, token })` in console-server.js
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RuntimeConfig {
    #[serde(default)]
    pub pid: Option<u32>,
    #[serde(default)]
    #[allow(dead_code)]
    pub host: Option<String>,
    #[serde(default)]
    #[cfg_attr(not(test), allow(dead_code))]
    pub allow_remote: Option<bool>,
    pub port: u16,
    pub token: String,
}

impl RuntimeConfig {
    pub fn from_json_str(raw: &str) -> Result<Self, String> {
        let cfg: Self = serde_json::from_str(raw)
            .map_err(|e| format!("Invalid console.runtime.json: {e}"))?;
        if cfg.port == 0 {
            return Err("console.runtime.json has invalid port 0".to_string());
        }
        if cfg.token.trim().is_empty() {
            return Err("console.runtime.json is missing token".to_string());
        }
        Ok(cfg)
    }

    pub fn base_url(&self) -> String {
        // Loopback-only invariant: always connect to 127.0.0.1 regardless of bind host.
        format!("http://127.0.0.1:{}", self.port)
    }
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GateStatus {
    #[serde(default)]
    pub running: bool,
    #[serde(default)]
    pub pid: Option<u32>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileShareStatus {
    #[serde(default)]
    pub running: bool,
    #[serde(default)]
    pub port: Option<u16>,
    #[serde(default)]
    pub share_dir: Option<String>,
    #[serde(default)]
    pub access_mode: Option<String>,
    #[serde(default)]
    pub max_file_mb: Option<u64>,
    #[serde(default)]
    pub daily_quota_mb: Option<u64>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClientsSummary {
    #[serde(default)]
    pub active_connections: u64,
    #[serde(default)]
    pub connected_clients: u64,
    #[serde(default)]
    pub trusted_count: u64,
    #[serde(default)]
    pub blocked_count: u64,
    #[serde(default)]
    pub total_in: u64,
    #[serde(default)]
    pub total_out: u64,
    #[serde(default)]
    pub uptime_ms: u64,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SecurityInfo {
    #[serde(default)]
    pub access_policy: Option<String>,
    #[serde(default)]
    pub restart_pending: bool,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UsbDirectStatus {
    #[serde(default)]
    pub available: bool,
    #[serde(default)]
    pub hosts: Vec<String>,
}

/// Matches `GET /api/status` in console-server.js
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StatusResponse {
    #[serde(default)]
    #[cfg_attr(not(test), allow(dead_code))]
    pub ok: bool,
    #[serde(default)]
    pub hostname: String,
    #[serde(default)]
    pub gate: GateStatus,
    #[serde(default)]
    pub file_share: FileShareStatus,
    #[serde(default)]
    pub devices: Vec<DeviceEntry>,
    #[serde(default)]
    pub clients_summary: Option<ClientsSummary>,
    #[serde(default)]
    pub security: Option<SecurityInfo>,
    #[serde(default)]
    pub usb_direct: Option<UsbDirectStatus>,
    #[serde(default)]
    pub master_key_hint: Option<String>,
}

/// Matches connected entries in `buildClientSnapshot()` (lib/clients.js)
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ConnectedClient {
    #[serde(default)]
    pub key: String,
    #[serde(default)]
    pub label: String,
    #[serde(default)]
    pub trusted: bool,
    #[serde(default)]
    pub bytes_in: u64,
    #[serde(default)]
    pub bytes_out: u64,
    #[serde(default)]
    pub connected_since: Option<String>,
    #[serde(default)]
    pub peer_share: Option<PeerShareInfo>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PeerShareInfo {
    #[serde(default)]
    pub transport: Option<String>,
    #[serde(default)]
    pub lan_available: bool,
    #[serde(default)]
    pub lan_host: Option<String>,
    #[serde(default)]
    pub usb_direct: bool,
    #[serde(default)]
    pub mounted: bool,
    #[serde(default)]
    pub mount_target: Option<String>,
    #[serde(default)]
    pub mount_mode: Option<String>,
    #[serde(default)]
    pub mount_sync: Option<MountSyncInfo>,
}

/// Matches trusted device entries in `lib/devices.js` / `lib/clients.js`
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeviceEntry {
    #[serde(default)]
    pub key: String,
    #[serde(default)]
    pub label: String,
    #[serde(default)]
    pub active: bool,
    #[serde(default)]
    pub online: bool,
    #[serde(default)]
    pub revoked: bool,
    #[serde(default)]
    pub last_seen_at: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RecentClientEntry {
    #[serde(default)]
    pub key: String,
    #[serde(default)]
    pub label: String,
    #[serde(default)]
    pub trusted: bool,
    #[serde(default)]
    pub locked: bool,
    #[serde(default)]
    pub revoked: bool,
    #[serde(default)]
    pub success_count: u64,
    #[serde(default)]
    pub last_seen_at: Option<String>,
    #[serde(default)]
    pub targets: Vec<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BlockedClientEntry {
    #[serde(default)]
    pub key: String,
    #[serde(default)]
    pub label: String,
    #[serde(default)]
    pub locked: bool,
    #[serde(default)]
    pub revoked: bool,
    #[serde(default)]
    pub reason: Option<String>,
    #[serde(default)]
    pub last_seen_at: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AuditHistoryEntry {
    #[serde(default)]
    pub ts: Option<String>,
    #[serde(default)]
    pub event: String,
    #[serde(default)]
    pub key: Option<String>,
    #[serde(default)]
    pub label: String,
    #[serde(default)]
    pub target: Option<String>,
    #[serde(default)]
    pub reason: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClipboardItem {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub text: String,
    #[serde(default)]
    pub sender: String,
    #[serde(default)]
    pub target: String,
    #[serde(default)]
    #[allow(dead_code)]
    pub updated_at: u64,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KeyboardTargetsResponse {
    #[serde(default)]
    pub active_devices: Vec<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClipboardResponse {
    #[serde(default)]
    #[allow(dead_code)]
    pub latest: Option<ClipboardItem>,
    #[serde(default)]
    pub items: Vec<ClipboardItem>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MountSyncInfo {
    #[serde(default)]
    pub pending_files: u64,
    #[serde(default)]
    pub active_transfers: u64,
    #[serde(default)]
    pub errored_files: u64,
    #[serde(default)]
    pub cache_bytes_used: u64,
    #[serde(default)]
    pub speed_bytes_per_sec: f64,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PeerShareEntry {
    #[serde(default)]
    #[allow(dead_code)]
    pub key: String,
    #[serde(default)]
    pub host_name: Option<String>,
    #[serde(default)]
    pub share_label: Option<String>,
    #[serde(default)]
    pub mounted: bool,
    #[serde(default)]
    pub mount_target: Option<String>,
    #[serde(default)]
    pub mount_sync: Option<MountSyncInfo>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DriveLetterEntry {
    #[serde(default)]
    pub letter: String,
    #[serde(default)]
    pub free: bool,
}

/// Matches `getAirDriveCapabilities()` in `lib/airdrive.js`
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AirDriveCapabilities {
    #[serde(default)]
    pub rclone_ready: bool,
    #[serde(default)]
    pub winfsp_installed: bool,
    #[serde(default)]
    pub unlimited: bool,
    #[serde(default)]
    pub summary_label: Option<String>,
    #[serde(default)]
    pub drive_letters: Option<Vec<DriveLetterEntry>>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AirDriveInfo {
    #[serde(default)]
    pub capabilities: Option<AirDriveCapabilities>,
}

/// Matches `GET /api/clients` in console-server.js / lib/clients.js
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClientsResponse {
    #[serde(default)]
    pub control_available: bool,
    #[serde(default)]
    pub connected: Vec<ConnectedClient>,
    #[serde(default)]
    pub recent_clients: Vec<RecentClientEntry>,
    #[serde(default)]
    pub devices: Vec<DeviceEntry>,
    #[serde(default)]
    pub blocked: Vec<BlockedClientEntry>,
    #[serde(default)]
    pub history: Vec<AuditHistoryEntry>,
    #[serde(default)]
    pub peer_shares: Vec<PeerShareEntry>,
    #[serde(default)]
    pub summary: Option<ClientsSummary>,
    #[serde(default)]
    pub security: Option<SecurityInfo>,
    #[serde(default)]
    pub air_drive: Option<AirDriveInfo>,
}

/// Matches `GET /api/logs` in console-server.js
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LogsResponse {
    #[serde(default)]
    pub gate: Vec<String>,
    #[serde(default)]
    pub persisted: Vec<String>,
}

/// Matches `POST /api/pairing/generate` in console-server.js
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PairingResponse {
    #[serde(default)]
    pub pair_string: Option<String>,
    #[serde(default)]
    pub compact_string: Option<String>,
    #[serde(default)]
    pub encrypted_string: Option<String>,
    #[serde(default)]
    pub error: Option<String>,
}

/// Matches `POST /api/open-ticket` in console-server.js
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OpenTicketResponse {
    #[serde(default)]
    pub open_url: Option<String>,
    #[serde(default)]
    pub error: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PeerWebOpenResponse {
    #[serde(default)]
    pub ok: bool,
    #[serde(default)]
    pub web_url: Option<String>,
    #[serde(default)]
    pub error: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActionResponse {
    #[serde(default)]
    pub ok: bool,
    #[serde(default)]
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FileShareStartRequest {
    pub share_dir: String,
    pub access_mode: String,
    pub max_file_mb: u64,
    pub daily_quota_mb: u64,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PeerIrohRoute {
    #[serde(default)]
    #[allow(dead_code)]
    pub kind: Option<String>,
    #[serde(default)]
    #[allow(dead_code)]
    pub rtt_ms: Option<f64>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PeerMountInfo {
    #[serde(default)]
    pub mounted: bool,
    #[serde(default)]
    pub target: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PeerTunnelInfo {
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub local_port: u16,
    #[serde(default)]
    pub transport: Option<String>,
    #[serde(default)]
    pub listening: bool,
    #[serde(default)]
    pub mount: Option<PeerMountInfo>,
}

/// Matches `GET /api/peer-client/status` -> `console-client.js GET /api/status`
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PeerClientStatusResponse {
    #[serde(default)]
    pub state: String,
    #[serde(default)]
    #[allow(dead_code)]
    pub host_name: Option<String>,
    #[serde(default)]
    pub public_key_hex: Option<String>,
    #[serde(default)]
    #[allow(dead_code)]
    pub active_transport: Option<String>,
    #[serde(default)]
    #[allow(dead_code)]
    pub iroh_route: Option<PeerIrohRoute>,
    #[serde(default)]
    pub last_error: Option<String>,
    #[serde(default)]
    pub tunnels: Vec<PeerTunnelInfo>,
    #[serde(default)]
    pub logs: Vec<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PeerPreviewResponse {
    #[serde(default)]
    pub ok: bool,
    #[serde(default)]
    pub needs_passphrase: bool,
    #[serde(default)]
    pub host_name: Option<String>,
    #[serde(default)]
    pub transport: Option<String>,
    #[serde(default)]
    pub has_password: bool,
    #[serde(default)]
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
struct EmptyBody {}

pub fn is_usb_host(ip: &str) -> bool {
    ip.starts_with("192.168.42.")
}

pub fn state_dir_path() -> Option<PathBuf> {
    if let Ok(state_dir) = env::var("P2PBEAM_STATE_DIR") {
        return Some(PathBuf::from(state_dir));
    }
    let home = env::var_os("USERPROFILE").or_else(|| env::var_os("HOME"))?;
    Some(PathBuf::from(home).join(".p2pbeam"))
}

pub fn runtime_json_path() -> Option<PathBuf> {
    Some(state_dir_path()?.join("console.runtime.json"))
}

pub fn load_runtime_config() -> Result<RuntimeConfig, String> {
    let path = runtime_json_path()
        .ok_or_else(|| "Could not determine USERPROFILE/.p2pbeam/console.runtime.json".to_string())?;
    let raw = fs::read_to_string(&path)
        .map_err(|e| format!("Failed to read {}: {e}", path.display()))?;
    RuntimeConfig::from_json_str(&raw)
}

pub fn resolve_console_server_from_marker(marker_path: &Path) -> Option<PathBuf> {
    let raw = fs::read_to_string(marker_path).ok()?;
    let trimmed = raw.trim().trim_start_matches('\u{feff}');
    if trimmed.is_empty() {
        return None;
    }
    let candidate = PathBuf::from(trimmed).join("console-server.js");
    if candidate.is_file() {
        Some(candidate)
    } else {
        None
    }
}

pub fn find_console_server_js() -> Option<PathBuf> {
    if let Ok(root) = env::var("P2PBEAM_ROOT") {
        let candidate = PathBuf::from(root).join("console-server.js");
        if candidate.is_file() {
            return Some(candidate);
        }
    }
    if let Ok(exe) = env::current_exe() {
        if let Some(exe_dir) = exe.parent() {
            let marker = exe_dir.join("p2pbeam-root.txt");
            if let Some(found) = resolve_console_server_from_marker(&marker) {
                return Some(found);
            }
        }
        let mut dir: Option<&Path> = exe.parent();
        for _ in 0..5 {
            if let Some(d) = dir {
                let candidate = d.join("console-server.js");
                if candidate.is_file() {
                    return Some(candidate);
                }
                dir = d.parent();
            } else {
                break;
            }
        }
    }
    None
}

pub fn spawn_console_server_hidden(script_path: &Path) -> Result<(), String> {
    let mut cmd = Command::new("node");
    cmd.arg(script_path)
        .arg("--no-open")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    if let Some(parent) = script_path.parent() {
        cmd.current_dir(parent);
    }
    #[cfg(windows)]
    {
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    cmd.spawn()
        .map(|_| ())
        .map_err(|e| format!("Failed to spawn node console-server.js: {e}"))
}

#[derive(Clone)]
pub struct ApiClient {
    agent: ureq::Agent,
}

impl Default for ApiClient {
    fn default() -> Self {
        Self::new()
    }
}

impl ApiClient {
    pub fn new() -> Self {
        let agent = ureq::AgentBuilder::new()
            .timeout_connect(Duration::from_secs(2))
            .timeout_read(Duration::from_secs(10))
            .timeout_write(Duration::from_secs(5))
            .build();
        Self { agent }
    }

    fn get_json<T: for<'de> Deserialize<'de>>(&self, path: &str) -> Result<T, String> {
        let cfg = load_runtime_config()?;
        let url = format!("{}{}", cfg.base_url(), path);
        let auth = format!("Bearer {}", cfg.token);
        let resp = self
            .agent
            .get(&url)
            .set("Authorization", &auth)
            .call()
            .map_err(|e| format!("GET {path} failed: {}", redact_err(&e.to_string(), &cfg.token)))?;
        resp.into_json::<T>()
            .map_err(|e| format!("Failed to parse GET {path} response: {e}"))
    }

    fn post_json<B: Serialize, T: for<'de> Deserialize<'de>>(
        &self,
        path: &str,
        body: &B,
    ) -> Result<T, String> {
        let cfg = load_runtime_config()?;
        let url = format!("{}{}", cfg.base_url(), path);
        let auth = format!("Bearer {}", cfg.token);
        let resp = self
            .agent
            .post(&url)
            .set("Authorization", &auth)
            .set("Content-Type", "application/json")
            .send_json(body)
            .map_err(|e| format!("POST {path} failed: {}", redact_err(&e.to_string(), &cfg.token)))?;
        resp.into_json::<T>()
            .map_err(|e| format!("Failed to parse POST {path} response: {e}"))
    }

    pub fn ensure_server_running(&self) -> Result<StatusResponse, String> {
        if let Ok(st) = self.get_status() {
            return Ok(st);
        }
        let script = find_console_server_js().ok_or_else(|| {
            "console-server.js not found (set P2PBEAM_ROOT or place exe under p2pbeam/desktop/target/release)"
                .to_string()
        })?;
        spawn_console_server_hidden(&script)?;
        let deadline = Instant::now() + Duration::from_secs(10);
        while Instant::now() < deadline {
            thread::sleep(Duration::from_millis(250));
            if let Ok(st) = self.get_status() {
                return Ok(st);
            }
        }
        Err("Timed out waiting for console-server.js (/api/status)".to_string())
    }

    pub fn get_status(&self) -> Result<StatusResponse, String> {
        self.get_json("/api/status")
    }

    pub fn get_clients(&self) -> Result<ClientsResponse, String> {
        self.get_json("/api/clients")
    }

    pub fn get_logs(&self) -> Result<LogsResponse, String> {
        self.get_json("/api/logs")
    }

    pub fn gate_start(&self) -> Result<ActionResponse, String> {
        self.post_json("/api/gate/start", &EmptyBody {})
    }

    pub fn gate_stop(&self) -> Result<ActionResponse, String> {
        self.post_json("/api/gate/stop", &EmptyBody {})
    }

    pub fn gate_restart(&self) -> Result<ActionResponse, String> {
        self.post_json("/api/gate/restart", &EmptyBody {})
    }

    pub fn fileshare_start_with(&self, req: &FileShareStartRequest) -> Result<ActionResponse, String> {
        self.post_json("/api/fileshare/start", req)
    }

    pub fn fileshare_stop(&self) -> Result<ActionResponse, String> {
        self.post_json("/api/fileshare/stop", &EmptyBody {})
    }

    pub fn pairing_generate(
        &self,
        compact: bool,
        rotate: bool,
        passphrase: &str,
    ) -> Result<PairingResponse, String> {
        let body = if passphrase.trim().is_empty() {
            serde_json::json!({
                "compact": compact,
                "rotate": rotate,
            })
        } else {
            serde_json::json!({
                "compact": compact,
                "rotate": rotate,
                "passphrase": passphrase.trim(),
            })
        };
        self.post_json("/api/pairing/generate", &body)
    }

    pub fn pairing_rotate_password(&self) -> Result<ActionResponse, String> {
        self.post_json("/api/pairing/rotate-password", &EmptyBody {})
    }

    pub fn device_approve(&self, key: &str, mode: &str, label: &str) -> Result<ActionResponse, String> {
        let body = serde_json::json!({
            "key": key,
            "mode": mode,
            "label": label,
        });
        self.post_json("/api/devices/approve", &body)
    }

    pub fn device_revoke(&self, key: &str, ban: bool) -> Result<ActionResponse, String> {
        let body = serde_json::json!({
            "key": key,
            "ban": ban,
        });
        self.post_json("/api/devices/revoke", &body)
    }

    pub fn client_revoke(&self, key: &str, reason: &str) -> Result<ActionResponse, String> {
        let body = serde_json::json!({
            "key": key,
            "reason": reason,
        });
        self.post_json("/api/clients/revoke", &body)
    }

    pub fn client_unblock(&self, key: &str) -> Result<ActionResponse, String> {
        let body = serde_json::json!({ "key": key });
        self.post_json("/api/clients/unblock", &body)
    }

    pub fn security_set_policy(&self, access_policy: &str, apply_now: bool) -> Result<ActionResponse, String> {
        let body = serde_json::json!({
            "accessPolicy": access_policy,
            "applyNow": apply_now,
        });
        self.post_json("/api/security/policy", &body)
    }

    pub fn security_reset_master(&self, clear_trusted: bool) -> Result<ActionResponse, String> {
        let body = serde_json::json!({
            "clearTrusted": clear_trusted,
            "clearBlocklist": false,
            "restartGate": true,
        });
        self.post_json("/api/security/reset-master", &body)
    }

    pub fn clients_peer_open(&self, key: &str) -> Result<PeerWebOpenResponse, String> {
        let body = serde_json::json!({ "key": key });
        self.post_json("/api/clients/peer/open", &body)
    }

    pub fn clients_peer_mount(
        &self,
        key: &str,
        target: Option<&str>,
        mount_mode: &str,
    ) -> Result<ActionResponse, String> {
        let mut map = serde_json::Map::new();
        map.insert("key".to_string(), serde_json::Value::String(key.to_string()));
        if let Some(t) = target {
            if !t.is_empty() && t != "Auto" {
                map.insert("target".to_string(), serde_json::Value::String(t.to_string()));
            }
        }
        if !mount_mode.is_empty() {
            map.insert(
                "mountMode".to_string(),
                serde_json::Value::String(mount_mode.to_string()),
            );
        }
        self.post_json("/api/clients/peer/mount", &serde_json::Value::Object(map))
    }

    pub fn clients_peer_unmount(&self, key: &str) -> Result<ActionResponse, String> {
        let body = serde_json::json!({ "key": key });
        self.post_json("/api/clients/peer/unmount", &body)
    }

    pub fn peer_client_status(&self) -> Result<PeerClientStatusResponse, String> {
        self.get_json("/api/peer-client/status")
    }

    pub fn peer_client_preview(&self, input: &str, passphrase: &str) -> Result<PeerPreviewResponse, String> {
        let body = if passphrase.trim().is_empty() {
            serde_json::json!({ "input": input.trim() })
        } else {
            serde_json::json!({ "input": input.trim(), "passphrase": passphrase.trim() })
        };
        self.post_json("/api/peer-client/preview", &body)
    }

    pub fn peer_client_connect(&self, input: &str, passphrase: &str) -> Result<ActionResponse, String> {
        let body = if passphrase.trim().is_empty() {
            serde_json::json!({ "input": input.trim() })
        } else {
            serde_json::json!({ "input": input.trim(), "passphrase": passphrase.trim() })
        };
        self.post_json("/api/peer-client/connect", &body)
    }

    pub fn peer_client_disconnect(&self) -> Result<ActionResponse, String> {
        self.post_json("/api/peer-client/disconnect", &EmptyBody {})
    }

    pub fn peer_client_identity_reset(&self) -> Result<ActionResponse, String> {
        self.post_json("/api/peer-client/identity/reset", &EmptyBody {})
    }

    pub fn peer_client_logs_clear(&self) -> Result<ActionResponse, String> {
        self.post_json("/api/peer-client/logs/clear", &EmptyBody {})
    }

    pub fn get_clipboard(&self) -> Result<ClipboardResponse, String> {
        self.get_json("/api/clipboard")
    }

    pub fn post_clipboard(&self, text: &str, sender: &str, target: &str) -> Result<ClipboardResponse, String> {
        let body = serde_json::json!({
            "text": text,
            "sender": sender,
            "target": target,
        });
        self.post_json("/api/clipboard", &body)
    }

    pub fn delete_clipboard_item(&self, id: &str) -> Result<ClipboardResponse, String> {
        let body = serde_json::json!({ "id": id });
        self.post_json("/api/clipboard/delete", &body)
    }

    pub fn clear_clipboard(&self) -> Result<ClipboardResponse, String> {
        self.post_json("/api/clipboard/clear", &EmptyBody {})
    }

    pub fn get_keyboard_targets(&self) -> Result<KeyboardTargetsResponse, String> {
        self.get_json("/api/keyboard/targets")
    }

    pub fn send_keyboard_text(&self, text: &str, press_enter: bool, target: &str) -> Result<ActionResponse, String> {
        let body = serde_json::json!({
            "type": "text",
            "text": text,
            "pressEnter": press_enter,
            "target": target,
        });
        self.post_json("/api/keyboard/send", &body)
    }

    pub fn send_keyboard_key(&self, key: &str, target: &str) -> Result<ActionResponse, String> {
        let body = serde_json::json!({
            "type": "key",
            "key": key,
            "target": target,
        });
        self.post_json("/api/keyboard/send", &body)
    }

    pub fn peer_client_airdrive_mount(&self, local_port: Option<u16>) -> Result<ActionResponse, String> {
        let body = match local_port {
            Some(p) => serde_json::json!({ "localPort": p }),
            None => serde_json::json!({}),
        };
        self.post_json("/api/peer-client/airdrive/mount", &body)
    }

    pub fn peer_client_airdrive_unmount(&self, local_port: Option<u16>) -> Result<ActionResponse, String> {
        let body = match local_port {
            Some(p) => serde_json::json!({ "localPort": p }),
            None => serde_json::json!({}),
        };
        self.post_json("/api/peer-client/airdrive/unmount", &body)
    }

    pub fn open_ticket(&self) -> Result<OpenTicketResponse, String> {
        self.post_json("/api/open-ticket", &EmptyBody {})
    }

    pub fn stop_console_server(&self) {
        let _ = self.gate_stop();
        if let Ok(cfg) = load_runtime_config() {
            if let Some(pid) = cfg.pid {
                #[cfg(windows)]
                {
                    let mut cmd = Command::new("taskkill");
                    cmd.args(["/PID", &pid.to_string(), "/T", "/F"])
                        .stdin(Stdio::null())
                        .stdout(Stdio::null())
                        .stderr(Stdio::null())
                        .creation_flags(CREATE_NO_WINDOW);
                    let _ = cmd.status();
                }
                #[cfg(not(windows))]
                {
                    let _ = Command::new("kill").arg(pid.to_string()).status();
                }
            }
        }
    }

    pub fn restart_console_server(&self) -> Result<StatusResponse, String> {
        self.stop_console_server();
        thread::sleep(Duration::from_millis(400));
        self.ensure_server_running()
    }
}

fn redact_err(msg: &str, token: &str) -> String {
    if token.is_empty() {
        return msg.to_string();
    }
    msg.replace(token, "<redacted>")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_runtime_config_valid() {
        let json = r#"{"pid":1234,"host":"127.0.0.1","allowRemote":false,"port":18889,"token":"abc123token"}"#;
        let cfg = RuntimeConfig::from_json_str(json).expect("should parse valid runtime json");
        assert_eq!(cfg.pid, Some(1234));
        assert_eq!(cfg.port, 18889);
        assert_eq!(cfg.base_url(), "http://127.0.0.1:18889");
        assert_eq!(cfg.allow_remote, Some(false));
    }

    #[test]
    fn parse_runtime_config_missing_token_fails() {
        let json = r#"{"pid":1234,"host":"127.0.0.1","port":18889}"#;
        assert!(RuntimeConfig::from_json_str(json).is_err());
    }

    #[test]
    fn parse_runtime_config_missing_port_fails() {
        let json = r#"{"token":"abc123"}"#;
        assert!(RuntimeConfig::from_json_str(json).is_err());
    }

    #[test]
    fn parse_status_response_sample() {
        let json = r#"{
            "ok": true,
            "hostname": "MY-PC",
            "gate": { "running": true, "pid": 4321 },
            "fileShare": { "running": true, "port": 18894, "shareDir": "C:\\Users\\demo\\beam-share", "accessMode": "upload", "maxFileMb": 4096, "dailyQuotaMb": 20480 },
            "devices": [],
            "clientsSummary": { "activeConnections": 2 },
            "security": { "accessPolicy": "password", "restartPending": false },
            "masterKeyHint": "abcd1234...ef5678"
        }"#;
        let st: StatusResponse = serde_json::from_str(json).expect("should parse status json");
        assert!(st.ok);
        assert_eq!(st.hostname, "MY-PC");
        assert!(st.gate.running);
        assert_eq!(st.gate.pid, Some(4321));
        assert!(st.file_share.running);
        assert_eq!(st.file_share.port, Some(18894));
        assert_eq!(st.master_key_hint.as_deref(), Some("abcd1234...ef5678"));
    }

    #[test]
    fn parse_clients_response_sample() {
        let json = r#"{
            "controlAvailable": true,
            "connected": [
                {
                    "key": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                    "label": "Pixel 9",
                    "trusted": true,
                    "bytesIn": 1024,
                    "bytesOut": 2048,
                    "peerShare": { "transport": "lan-direct", "lanAvailable": true, "lanHost": "192.168.1.25", "mounted": true, "mountTarget": "Z:", "mountMode": "network" }
                }
            ],
            "recentClients": [
                {
                    "key": "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210",
                    "label": "",
                    "trusted": false,
                    "locked": false,
                    "revoked": false,
                    "successCount": 2,
                    "targets": ["files"]
                }
            ],
            "blocked": [
                {
                    "key": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                    "label": "Bad Device",
                    "locked": false,
                    "revoked": true,
                    "reason": "manual"
                }
            ],
            "history": [
                {
                    "ts": "2026-12-22T00:00:00.000Z",
                    "event": "auth.success",
                    "key": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                    "label": "Pixel 9",
                    "target": "files"
                }
            ],
            "devices": [
                {
                    "key": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                    "label": "Pixel 9",
                    "active": true,
                    "online": true,
                    "revoked": false
                }
            ],
            "summary": {
                "activeConnections": 1,
                "connectedClients": 1,
                "trustedCount": 1,
                "blockedCount": 1,
                "totalIn": 1024,
                "totalOut": 2048,
                "uptimeMs": 60000
            },
            "airDrive": {
                "capabilities": {
                    "rcloneReady": true,
                    "winfspInstalled": true,
                    "unlimited": true,
                    "summaryLabel": "Unlimited (rclone + WinFsp)",
                    "driveLetters": [
                        { "letter": "Z:", "free": true },
                        { "letter": "Y:", "free": false }
                    ]
                }
            }
        }"#;
        let cr: ClientsResponse = serde_json::from_str(json).expect("should parse clients json");
        assert!(cr.control_available);
        assert_eq!(cr.connected.len(), 1);
        assert_eq!(cr.blocked.len(), 1);
        assert_eq!(cr.history.len(), 1);
        let cap = cr.air_drive.as_ref().unwrap().capabilities.as_ref().unwrap();
        assert!(cap.rclone_ready);
        assert!(cap.winfsp_installed);
        assert!(cap.unlimited);
        assert_eq!(cap.summary_label.as_deref(), Some("Unlimited (rclone + WinFsp)"));
        assert_eq!(cap.drive_letters.as_ref().unwrap().len(), 2);
    }

    #[test]
    fn parse_peer_client_status_sample() {
        let json = r#"{
            "state": "connected",
            "hostName": "Studio-PC",
            "publicKeyHex": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            "activeTransport": "iroh",
            "irohRoute": { "kind": "DIRECT", "rttMs": 12.4 },
            "tunnels": [
                {
                    "name": "files",
                    "localPort": 19901,
                    "transport": "p2p",
                    "listening": true,
                    "mount": { "mounted": false, "target": null }
                }
            ],
            "logs": ["[sys] ready"]
        }"#;
        let pc: PeerClientStatusResponse =
            serde_json::from_str(json).expect("should parse peer client status");
        assert_eq!(pc.state, "connected");
        assert_eq!(pc.public_key_hex.as_deref().map(|s| s.len()), Some(64));
        assert_eq!(pc.logs.len(), 1);
    }

    #[test]
    fn resolve_root_from_marker_finds_console_server() {
        let temp_dir = env::temp_dir().join(format!("p2pbeam-marker-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&temp_dir);
        fs::create_dir_all(&temp_dir).expect("create temp dir");
        let server_js = temp_dir.join("console-server.js");
        fs::write(&server_js, "// stub").expect("write stub server");
        let marker = temp_dir.join("p2pbeam-root.txt");
        fs::write(&marker, format!("\u{feff}{}\r\n", temp_dir.display())).expect("write marker");
        let found = resolve_console_server_from_marker(&marker);
        assert_eq!(found, Some(server_js));
        let _ = fs::remove_dir_all(&temp_dir);
    }

    #[test]
    fn parse_status_response_with_usb_direct() {
        let json = r#"{
            "ok": true,
            "hostname": "USB-PC",
            "usbDirect": { "available": true, "hosts": ["192.168.42.129"] }
        }"#;
        let st: StatusResponse = serde_json::from_str(json).expect("should parse usbDirect");
        let usb = st.usb_direct.expect("usb_direct should be Some");
        assert!(usb.available);
        assert_eq!(usb.hosts, vec!["192.168.42.129"]);
        assert!(is_usb_host("192.168.42.129"));
        assert!(!is_usb_host("192.168.1.50"));
    }
}
