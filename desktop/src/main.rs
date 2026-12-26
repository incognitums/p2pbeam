#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod api;
mod audio_stream;
mod qr;
mod tray;
mod ui_theme;

use api::{
    ApiClient, ClientsResponse, FileShareStartRequest, LogsResponse, PeerClientStatusResponse,
    PeerPreviewResponse, StatusResponse,
};
use eframe::egui::{
    self, Color32, ColorImage, CornerRadius, Frame, IconData, Margin, RichText, ScrollArea,
    Stroke, TextureHandle, TextureOptions, Vec2, ViewportBuilder, ViewportCommand, ViewportId,
};
use std::fs;
use std::process::Command;
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};
use tray::TrayHandles;
use ui_theme::{
    apply_dark_navy_theme, card_frame, danger_button, danger_button_enabled, inner_row_frame,
    pill_danger, pill_idle, pill_info, pill_live, primary_button, primary_button_enabled,
    slate_button, slate_button_enabled, status_dot, success_button, success_button_enabled, ACCENT_CYAN, ACCENT_EMERALD,
    BG_CARD, BG_MAIN, BG_SIDEBAR, BORDER_SUBTLE, COLOR_DANGER, COLOR_WARN, TEXT_MUTED,
    TEXT_PRIMARY,
};

#[cfg(windows)]
use std::os::windows::process::CommandExt;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

#[cfg(windows)]
mod win32_show {
    use std::ffi::OsStr;
    use std::os::windows::ffi::OsStrExt;

    #[repr(C)]
    struct Rect {
        left: i32,
        top: i32,
        right: i32,
        bottom: i32,
    }

    #[link(name = "user32")]
    extern "system" {
        fn FindWindowW(class_name: *const u16, window_name: *const u16) -> isize;
        fn ShowWindow(hwnd: isize, cmd_show: i32) -> i32;
        fn SetForegroundWindow(hwnd: isize) -> i32;
        fn SystemParametersInfoW(
            ui_action: u32,
            ui_param: u32,
            pv_param: *mut Rect,
            f_win_ini: u32,
        ) -> i32;
    }

    const SPI_GETWORKAREA: u32 = 0x0030;

    pub fn work_area_bottom_right() -> Option<(f32, f32)> {
        let mut rect = Rect {
            left: 0,
            top: 0,
            right: 0,
            bottom: 0,
        };
        let ok = unsafe { SystemParametersInfoW(SPI_GETWORKAREA, 0, &mut rect, 0) };
        if ok != 0 && rect.right > rect.left && rect.bottom > rect.top {
            Some((rect.right as f32, rect.bottom as f32))
        } else {
            None
        }
    }

    const SW_SHOW: i32 = 5;
    const SW_RESTORE: i32 = 9;

    pub fn restore_main_window(title: &str) {
        let wide: Vec<u16> = OsStr::new(title)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        unsafe {
            let hwnd = FindWindowW(std::ptr::null(), wide.as_ptr());
            if hwnd != 0 {
                ShowWindow(hwnd, SW_RESTORE);
                ShowWindow(hwnd, SW_SHOW);
                SetForegroundWindow(hwnd);
            }
        }
    }

    pub struct SingleInstanceGuard(isize);

    #[link(name = "kernel32")]
    extern "system" {
        fn CreateMutexW(
            lp_mutex_attributes: *const std::ffi::c_void,
            b_initial_owner: i32,
            lp_name: *const u16,
        ) -> isize;
        fn GetLastError() -> u32;
        fn CloseHandle(h_object: isize) -> i32;
    }

    const ERROR_ALREADY_EXISTS: u32 = 183;

    impl SingleInstanceGuard {
        pub fn acquire(name: &str) -> Option<Self> {
            let wide: Vec<u16> = OsStr::new(name)
                .encode_wide()
                .chain(std::iter::once(0))
                .collect();
            unsafe {
                let handle = CreateMutexW(std::ptr::null(), 0, wide.as_ptr());
                if handle == 0 {
                    return None;
                }
                if GetLastError() == ERROR_ALREADY_EXISTS {
                    CloseHandle(handle);
                    return None;
                }
                Some(Self(handle))
            }
        }
    }

    impl Drop for SingleInstanceGuard {
        fn drop(&mut self) {
            unsafe {
                if self.0 != 0 {
                    CloseHandle(self.0);
                }
            }
        }
    }
}

const RUN_REG_KEY: &str = r"HKCU\Software\Microsoft\Windows\CurrentVersion\Run";
const RUN_REG_VALUE: &str = "p2pbeam";

fn is_start_with_windows_enabled() -> bool {
    #[cfg(windows)]
    {
        let mut cmd = Command::new("reg.exe");
        cmd.args(["query", RUN_REG_KEY, "/v", RUN_REG_VALUE])
            .creation_flags(CREATE_NO_WINDOW);
        cmd.output().map(|o| o.status.success()).unwrap_or(false)
    }
    #[cfg(not(windows))]
    {
        false
    }
}

fn set_start_with_windows_enabled(enable: bool) -> Result<(), String> {
    #[cfg(windows)]
    {
        let mut cmd = Command::new("reg.exe");
        if enable {
            let exe = std::env::current_exe()
                .map_err(|e| format!("Failed to determine current exe path: {e}"))?;
            let data = format!("\"{}\" --tray", exe.display());
            cmd.args([
                "add",
                RUN_REG_KEY,
                "/v",
                RUN_REG_VALUE,
                "/t",
                "REG_SZ",
                "/d",
                &data,
                "/f",
            ]);
        } else {
            cmd.args(["delete", RUN_REG_KEY, "/v", RUN_REG_VALUE, "/f"]);
        }
        cmd.creation_flags(CREATE_NO_WINDOW);
        let out = cmd
            .output()
            .map_err(|e| format!("Failed to execute reg.exe: {e}"))?;
        if out.status.success() {
            Ok(())
        } else {
            Err(String::from_utf8_lossy(&out.stderr).trim().to_string())
        }
    }
    #[cfg(not(windows))]
    {
        let _ = enable;
        Ok(())
    }
}

fn parse_start_in_tray(args: impl IntoIterator<Item = String>) -> bool {
    args.into_iter().any(|a| a == "--tray" || a == "--minimized")
}

const MAIN_WINDOW_TITLE: &str = "p2pbeam Console";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ActiveTab {
    FileShare,
    Pairing,
    ConnectPeer,
    ClientsSecurity,
    PcAudio,
    Clipboard,
    Keyboard,
    Logs,
}

impl ActiveTab {
    fn title(self) -> &'static str {
        match self {
            ActiveTab::FileShare => "File Share",
            ActiveTab::Pairing => "Pairing & QR",
            ActiveTab::ConnectPeer => "Connect to Peer",
            ActiveTab::ClientsSecurity => "Clients & Security",
            ActiveTab::PcAudio => "PC Audio",
            ActiveTab::Clipboard => "Clipboard",
            ActiveTab::Keyboard => "Keyboard",
            ActiveTab::Logs => "Live Logs",
        }
    }
}

#[derive(Default)]
struct AppState {
    status: Option<StatusResponse>,
    clients: Option<ClientsResponse>,
    peer_status: Option<PeerClientStatusResponse>,
    peer_preview: Option<PeerPreviewResponse>,
    logs: Option<LogsResponse>,
    clipboard: Option<api::ClipboardResponse>,
    keyboard_targets: Vec<String>,
    pairing_code: Option<String>,
    pairing_dirty: bool,
    toast: Option<(String, bool, Instant)>,
    last_error: Option<String>,
    busy: bool,
    connected_to_console: bool,
    pending_peer_file_content: Option<String>,
    sync_card_toggle_req: bool,
}

enum WorkerCmd {
    RefreshAll,
    GateStart,
    GateStop,
    GateRestart,
    FileShareStart(FileShareStartRequest),
    FileShareStop,
    GeneratePairing { rotate: bool, passphrase: String },
    RotatePasswordOnly,
    ApproveDevice { key: String, label: String },
    RevokeDevice { key: String, ban: bool },
    RevokeClient { key: String },
    UnblockClient { key: String },
    SetSecurityPolicy { access_policy: String, apply_now: bool },
    ResetMasterKey { clear_trusted: bool },
    PeerWebOpen { key: String },
    PeerMount { key: String, target: Option<String>, mount_mode: String },
    PeerUnmount { key: String },
    PeerClientPreview { input: String, passphrase: String },
    PeerClientConnect { input: String, passphrase: String },
    PeerClientDisconnect,
    PeerClientResetKey,
    PeerClientClearLogs,
    PeerClientMount { local_port: Option<u16> },
    PeerClientUnmount { local_port: Option<u16> },
    PickPeerFile,
    OpenWebConsole,
    FetchLogs,
    FetchClipboard,
    SendClipboard { text: String, target: String },
    DeleteClipboardItem { id: String },
    ClearClipboard,
    SendKeyboardText { text: String, press_enter: bool, target: String },
    SendKeyboardKey { key: String, target: String },
    RestartConsoleServer,
}

struct DesktopApp {
    state: Arc<Mutex<AppState>>,
    cmd_tx: Sender<WorkerCmd>,
    tray: Option<TrayHandles>,
    brand_texture: Option<TextureHandle>,
    qr_texture: Option<TextureHandle>,
    active_tab: ActiveTab,
    last_tray_state: Option<(bool, bool, String)>,

    // File Share form state
    fs_form_initialized: bool,
    fs_share_dir: String,
    fs_access_mode: String,
    fs_max_file_mb: String,
    fs_daily_quota_mb: String,
    clipboard_draft: String,
    clipboard_target: String,
    clipboard_copied_feedback: Option<(usize, Instant)>,
    kb_input: String,
    kb_target: String,
    kb_live_mode: bool,
    kb_press_enter_on_send: bool,
    kb_last_sent: String,

    // Pairing form state
    pair_passphrase: String,

    // Connect to Peer form state
    peer_pair_input: String,
    peer_passphrase: String,

    // Clients & Security form state
    selected_policy: String,
    policy_initialized: bool,
    clear_trusted_on_reset: bool,
    confirm_reset_master: bool,
    editing_label_key: Option<String>,
    editing_label_text: String,
    show_add_device: bool,
    manual_device_key: String,
    manual_device_label: String,
    mount_drive_selection: std::collections::HashMap<String, String>,
    mount_mode_selection: std::collections::HashMap<String, String>,
    show_audit_log: bool,

    // Floating sync card state
    show_sync_card: bool,
    sync_card_dismissed: bool,
    was_syncing: bool,
    sync_finished_banner: Option<(String, bool, Instant)>,

    // Logs view state
    show_persisted_logs: bool,

    // Live PC Audio Stream state
    audio_mgr: Arc<audio_stream::AudioStreamManager>,
    audio_port_input: String,
    audio_selected_ip: String,
    audio_ip_options: Vec<audio_stream::IpOption>,
    audio_qr_texture: Option<TextureHandle>,
    audio_qr_url: String,
}

impl DesktopApp {
    fn new(cc: &eframe::CreationContext<'_>) -> Self {
        apply_dark_navy_theme(&cc.egui_ctx);

        let brand_rgba = tray::build_tray_icon_rgba(true, false);
        let brand_texture = Some(cc.egui_ctx.load_texture(
            "brand_icon",
            ColorImage::from_rgba_unmultiplied([32, 32], &brand_rgba),
            TextureOptions::LINEAR,
        ));

        let state = Arc::new(Mutex::new(AppState::default()));
        let (cmd_tx, cmd_rx): (Sender<WorkerCmd>, Receiver<WorkerCmd>) = mpsc::channel();

        let worker_state = Arc::clone(&state);
        let worker_ctx = cc.egui_ctx.clone();
        thread::spawn(move || {
            let client = ApiClient::new();
            match client.ensure_server_running() {
                Ok(st) => {
                    let mut guard = worker_state.lock().unwrap();
                    guard.connected_to_console = true;
                    guard.status = Some(st);
                    guard.last_error = None;
                }
                Err(err) => {
                    let mut guard = worker_state.lock().unwrap();
                    guard.connected_to_console = false;
                    guard.last_error = Some(err);
                }
            }
            if let Ok(c) = client.get_clients() {
                worker_state.lock().unwrap().clients = Some(c);
            }
            if let Ok(p) = client.pairing_generate(true, false, "") {
                if let Some(code) = p.pair_string.or(p.compact_string) {
                    let mut guard = worker_state.lock().unwrap();
                    guard.pairing_code = Some(code);
                    guard.pairing_dirty = true;
                }
            }
            if let Ok(ps) = client.peer_client_status() {
                worker_state.lock().unwrap().peer_status = Some(ps);
            }
            worker_ctx.request_repaint();

            let mut last_poll = Instant::now();
            loop {
                let wait = Duration::from_millis(250);
                match cmd_rx.recv_timeout(wait) {
                    Ok(cmd) => {
                        handle_worker_cmd(&client, &worker_state, cmd);
                        worker_ctx.request_repaint();
                    }
                    Err(mpsc::RecvTimeoutError::Timeout) => {}
                    Err(mpsc::RecvTimeoutError::Disconnected) => break,
                }

                if last_poll.elapsed() >= Duration::from_secs(2) {
                    last_poll = Instant::now();
                    refresh_snapshot(&client, &worker_state);
                    worker_ctx.request_repaint();
                }
            }
        });

        let startup_enabled = is_start_with_windows_enabled();
        let tray = TrayHandles::init(false, startup_enabled).ok();
        let audio_mgr = Arc::new(audio_stream::AudioStreamManager::new());

        // Dedicated background tray-event watcher so tray clicks & Quit always work
        // even when the egui window is hidden in the system tray.
        if let Some(t) = &tray {
            let id_open = t.id_open.clone();
            let id_toggle_sync_card = t.id_toggle_sync_card.clone();
            let id_toggle_gate = t.id_toggle_gate.clone();
            let id_restart_server = t.id_restart_server.clone();
            let id_copy_pair = t.id_copy_pair.clone();
            let id_open_web = t.id_open_web.clone();
            let id_start_with_windows = t.id_start_with_windows.clone();
            let id_open_state = t.id_open_state.clone();
            let id_hide_tray = t.id_hide_tray.clone();
            let id_stop_exit = t.id_stop_exit.clone();
            let tray_ctx = cc.egui_ctx.clone();
            let tray_cmd_tx = cmd_tx.clone();
            let tray_state = Arc::clone(&state);
            let tray_audio_mgr = Arc::clone(&audio_mgr);
            let startup_flag = Arc::new(std::sync::atomic::AtomicBool::new(startup_enabled));
            let startup_flag_cb = Arc::clone(&startup_flag);

            thread::spawn(move || loop {
                while let Ok(ev) = tray_icon::TrayIconEvent::receiver().try_recv() {
                    match ev {
                        tray_icon::TrayIconEvent::Click {
                            button: tray_icon::MouseButton::Left,
                            button_state: tray_icon::MouseButtonState::Up,
                            ..
                        }
                        | tray_icon::TrayIconEvent::DoubleClick {
                            button: tray_icon::MouseButton::Left,
                            ..
                        } => {
                            #[cfg(windows)]
                            win32_show::restore_main_window(MAIN_WINDOW_TITLE);
                            tray_ctx.send_viewport_cmd(ViewportCommand::Visible(true));
                            tray_ctx.send_viewport_cmd(ViewportCommand::Focus);
                            tray_ctx.request_repaint();
                        }
                        _ => {}
                    }
                }

                while let Ok(ev) = muda::MenuEvent::receiver().try_recv() {
                    if ev.id == id_open {
                        #[cfg(windows)]
                        win32_show::restore_main_window(MAIN_WINDOW_TITLE);
                        tray_ctx.send_viewport_cmd(ViewportCommand::Visible(true));
                        tray_ctx.send_viewport_cmd(ViewportCommand::Focus);
                        tray_ctx.request_repaint();
                    } else if ev.id == id_toggle_sync_card {
                        tray_state.lock().unwrap().sync_card_toggle_req = true;
                        tray_ctx.request_repaint();
                    } else if ev.id == id_toggle_gate {
                        let running = tray_state
                            .lock()
                            .unwrap()
                            .status
                            .as_ref()
                            .map(|s| s.gate.running)
                            .unwrap_or(false);
                        let _ = tray_cmd_tx.send(if running {
                            WorkerCmd::GateStop
                        } else {
                            WorkerCmd::GateStart
                        });
                    } else if ev.id == id_restart_server {
                        let _ = tray_cmd_tx.send(WorkerCmd::RestartConsoleServer);
                    } else if ev.id == id_copy_pair {
                        let code_opt = tray_state.lock().unwrap().pairing_code.clone();
                        if let Some(code) = code_opt {
                            if arboard::Clipboard::new()
                                .and_then(|mut cb| cb.set_text(code))
                                .is_ok()
                            {
                                set_worker_toast(
                                    &tray_state,
                                    "Copied pairing code to clipboard",
                                    false,
                                );
                            }
                        }
                        tray_ctx.request_repaint();
                    } else if ev.id == id_open_web {
                        let _ = tray_cmd_tx.send(WorkerCmd::OpenWebConsole);
                    } else if ev.id == id_start_with_windows {
                        let next = !startup_flag_cb.load(std::sync::atomic::Ordering::Relaxed);
                        match set_start_with_windows_enabled(next) {
                            Ok(()) => {
                                startup_flag_cb.store(next, std::sync::atomic::Ordering::Relaxed);
                                set_worker_toast(
                                    &tray_state,
                                    if next {
                                        "Enabled Start with Windows (--tray)"
                                    } else {
                                        "Disabled Start with Windows"
                                    },
                                    false,
                                );
                            }
                            Err(e) => {
                                set_worker_toast(
                                    &tray_state,
                                    format!("Startup setting failed: {e}"),
                                    true,
                                );
                            }
                        }
                        tray_ctx.request_repaint();
                    } else if ev.id == id_open_state {
                        open_state_folder();
                    } else if ev.id == id_hide_tray {
                        tray_audio_mgr.stop();
                        std::process::exit(0);
                    } else if ev.id == id_stop_exit {
                        tray_audio_mgr.stop();
                        ApiClient::new().stop_console_server();
                        std::process::exit(0);
                    }
                }

                thread::sleep(Duration::from_millis(60));
            });
        }

        Self {
            state,
            cmd_tx,
            tray,
            brand_texture,
            qr_texture: None,
            active_tab: ActiveTab::FileShare,
            last_tray_state: None,
            fs_form_initialized: false,
            fs_share_dir: String::new(),
            fs_access_mode: "upload".to_string(),
            fs_max_file_mb: "4096".to_string(),
            fs_daily_quota_mb: "20480".to_string(),
            clipboard_draft: String::new(),
            clipboard_target: String::new(),
            clipboard_copied_feedback: None,
            kb_input: String::new(),
            kb_target: String::new(),
            kb_live_mode: false,
            kb_press_enter_on_send: true,
            kb_last_sent: String::new(),
            pair_passphrase: String::new(),
            peer_pair_input: String::new(),
            peer_passphrase: String::new(),
            selected_policy: "password".to_string(),
            policy_initialized: false,
            clear_trusted_on_reset: true,
            confirm_reset_master: false,
            editing_label_key: None,
            editing_label_text: String::new(),
            show_add_device: false,
            manual_device_key: String::new(),
            manual_device_label: String::new(),
            mount_drive_selection: std::collections::HashMap::new(),
            mount_mode_selection: std::collections::HashMap::new(),
            show_audit_log: false,
            show_sync_card: false,
            sync_card_dismissed: false,
            was_syncing: false,
            sync_finished_banner: None,
            show_persisted_logs: false,
            audio_mgr,
            audio_port_input: "18896".to_string(),
            audio_selected_ip: String::new(),
            audio_ip_options: Vec::new(),
            audio_qr_texture: None,
            audio_qr_url: String::new(),
        }
    }

    fn set_toast(&self, msg: impl Into<String>, is_error: bool) {
        let mut guard = self.state.lock().unwrap();
        guard.toast = Some((msg.into(), is_error, Instant::now()));
    }

    fn copy_text(&self, text: &str, ok_msg: &str) {
        match arboard::Clipboard::new().and_then(|mut cb| cb.set_text(text.to_string())) {
            Ok(_) => self.set_toast(ok_msg, false),
            Err(e) => self.set_toast(format!("Clipboard error: {e}"), true),
        }
    }

    fn sync_fs_form_from_status(&mut self, st: &StatusResponse) {
        if let Some(dir) = &st.file_share.share_dir {
            self.fs_share_dir = dir.clone();
        }
        if let Some(mode) = &st.file_share.access_mode {
            self.fs_access_mode = mode.clone();
        }
        if let Some(max_mb) = st.file_share.max_file_mb {
            self.fs_max_file_mb = max_mb.to_string();
        }
        if let Some(quota_mb) = st.file_share.daily_quota_mb {
            self.fs_daily_quota_mb = quota_mb.to_string();
        }
        self.fs_form_initialized = true;
    }
}

fn open_state_folder() {
    if let Some(dir) = api::state_dir_path() {
        #[cfg(windows)]
        {
            let _ = Command::new("explorer.exe").arg(&dir).spawn();
        }
        #[cfg(not(windows))]
        {
            let _ = Command::new("xdg-open").arg(&dir).spawn();
        }
    }
}

fn pick_p2pbeam_file() -> Option<String> {
    #[cfg(windows)]
    {
        let script = "Add-Type -AssemblyName System.Windows.Forms; \
                      $d = New-Object System.Windows.Forms.OpenFileDialog; \
                      $d.Filter = 'p2pbeam files (*.p2pbeam;*.json;*.txt)|*.p2pbeam;*.json;*.txt|All files (*.*)|*.*'; \
                      if ($d.ShowDialog() -eq 'OK') { [Console]::Out.Write($d.FileName) }";
        let mut cmd = Command::new("powershell");
        cmd.args(["-NoProfile", "-STA", "-Command", script])
            .creation_flags(CREATE_NO_WINDOW);
        let out = cmd.output().ok()?;
        let path = String::from_utf8_lossy(&out.stdout).trim().to_string();
        if path.is_empty() {
            return None;
        }
        fs::read_to_string(path).ok()
    }
    #[cfg(not(windows))]
    {
        None
    }
}

fn set_worker_toast(state: &Arc<Mutex<AppState>>, msg: impl Into<String>, is_error: bool) {
    let mut guard = state.lock().unwrap();
    guard.toast = Some((msg.into(), is_error, Instant::now()));
}

fn refresh_snapshot(client: &ApiClient, state: &Arc<Mutex<AppState>>) {
    match client.get_status() {
        Ok(st) => {
            let mut guard = state.lock().unwrap();
            guard.connected_to_console = true;
            guard.status = Some(st);
            guard.last_error = None;
        }
        Err(err) => {
            let mut guard = state.lock().unwrap();
            guard.connected_to_console = false;
            guard.last_error = Some(err);
        }
    }
    if let Ok(c) = client.get_clients() {
        state.lock().unwrap().clients = Some(c);
    }
    if let Ok(cb) = client.get_clipboard() {
        state.lock().unwrap().clipboard = Some(cb);
    }
    if let Ok(kt) = client.get_keyboard_targets() {
        state.lock().unwrap().keyboard_targets = kt.active_devices;
    }
    if let Ok(ps) = client.peer_client_status() {
        state.lock().unwrap().peer_status = Some(ps);
    }
}

fn handle_worker_cmd(client: &ApiClient, state: &Arc<Mutex<AppState>>, cmd: WorkerCmd) {
    state.lock().unwrap().busy = true;

    match cmd {
        WorkerCmd::RefreshAll => {
            refresh_snapshot(client, state);
            set_worker_toast(state, "Refreshed status", false);
        }
        WorkerCmd::GateStart => {
            if let Err(e) = client.ensure_server_running() {
                set_worker_toast(state, e, true);
            } else {
                match client.gate_start() {
                    Ok(_) => {
                        set_worker_toast(state, "Tunnel started", false);
                        refresh_snapshot(client, state);
                    }
                    Err(e) => set_worker_toast(state, e, true),
                }
            }
        }
        WorkerCmd::GateStop => match client.gate_stop() {
            Ok(_) => {
                set_worker_toast(state, "Tunnel stopped", false);
                refresh_snapshot(client, state);
            }
            Err(e) => set_worker_toast(state, e, true),
        },
        WorkerCmd::GateRestart => {
            if client.get_status().is_err() {
                match client.ensure_server_running() {
                    Ok(_) => {
                        set_worker_toast(state, "Console server started", false);
                        refresh_snapshot(client, state);
                    }
                    Err(e) => set_worker_toast(state, e, true),
                }
            } else {
                match client.gate_restart() {
                    Ok(_) => {
                        set_worker_toast(state, "Tunnel restarted", false);
                        refresh_snapshot(client, state);
                    }
                    Err(e) => set_worker_toast(state, e, true),
                }
            }
        }
        WorkerCmd::FileShareStart(req) => {
            if let Err(e) = client.ensure_server_running() {
                set_worker_toast(state, e, true);
            } else {
                match client.fileshare_start_with(&req) {
                    Ok(_) => {
                        set_worker_toast(state, "File Share started", false);
                        refresh_snapshot(client, state);
                    }
                    Err(e) => set_worker_toast(state, e, true),
                }
            }
        }
        WorkerCmd::FileShareStop => match client.fileshare_stop() {
            Ok(_) => {
                set_worker_toast(state, "File Share stopped", false);
                refresh_snapshot(client, state);
            }
            Err(e) => set_worker_toast(state, e, true),
        },
        WorkerCmd::GeneratePairing { rotate, passphrase } => {
            match client.pairing_generate(true, rotate, &passphrase) {
                Ok(resp) => {
                    let chosen = if !passphrase.trim().is_empty() {
                        resp.encrypted_string.or(resp.pair_string).or(resp.compact_string)
                    } else {
                        resp.pair_string.or(resp.compact_string)
                    };
                    if let Some(code) = chosen {
                        let mut guard = state.lock().unwrap();
                        guard.pairing_code = Some(code);
                        guard.pairing_dirty = true;
                        drop(guard);
                        set_worker_toast(
                            state,
                            if !passphrase.trim().is_empty() {
                                "Generated encrypted pairing bundle"
                            } else if rotate {
                                "Rotated password & pairing code"
                            } else {
                                "Generated fresh pairing code"
                            },
                            false,
                        );
                    } else if let Some(err) = resp.error {
                        set_worker_toast(state, err, true);
                    }
                }
                Err(e) => set_worker_toast(state, e, true),
            }
            if rotate {
                refresh_snapshot(client, state);
            }
        }
        WorkerCmd::RotatePasswordOnly => match client.pairing_rotate_password() {
            Ok(resp) => {
                if resp.ok {
                    if let Ok(p) = client.pairing_generate(true, false, "") {
                        if let Some(code) = p.pair_string.or(p.compact_string) {
                            let mut guard = state.lock().unwrap();
                            guard.pairing_code = Some(code);
                            guard.pairing_dirty = true;
                        }
                    }
                    set_worker_toast(state, "Connection password rotated", false);
                    refresh_snapshot(client, state);
                } else {
                    set_worker_toast(
                        state,
                        resp.error.unwrap_or_else(|| "Rotate failed".into()),
                        true,
                    );
                }
            }
            Err(e) => set_worker_toast(state, e, true),
        },
        WorkerCmd::ApproveDevice { key, label } => {
            match client.device_approve(&key, "trusted", &label) {
                Ok(_) => {
                    set_worker_toast(state, "Device approved / updated", false);
                    refresh_snapshot(client, state);
                }
                Err(e) => set_worker_toast(state, e, true),
            }
        }
        WorkerCmd::RevokeDevice { key, ban } => match client.device_revoke(&key, ban) {
            Ok(_) => {
                set_worker_toast(
                    state,
                    if ban {
                        "Device kicked & revoked"
                    } else {
                        "Device removed from trusted list"
                    },
                    false,
                );
                refresh_snapshot(client, state);
            }
            Err(e) => set_worker_toast(state, e, true),
        },
        WorkerCmd::RevokeClient { key } => match client.client_revoke(&key, "manual") {
            Ok(_) => {
                set_worker_toast(state, "Client kicked & revoked", false);
                refresh_snapshot(client, state);
            }
            Err(e) => set_worker_toast(state, e, true),
        },
        WorkerCmd::UnblockClient { key } => match client.client_unblock(&key) {
            Ok(_) => {
                set_worker_toast(state, "Client unblocked", false);
                refresh_snapshot(client, state);
            }
            Err(e) => set_worker_toast(state, e, true),
        },
        WorkerCmd::SetSecurityPolicy {
            access_policy,
            apply_now,
        } => match client.security_set_policy(&access_policy, apply_now) {
            Ok(resp) => {
                if resp.ok {
                    set_worker_toast(
                        state,
                        format!("Security policy updated: {access_policy}"),
                        false,
                    );
                    refresh_snapshot(client, state);
                } else {
                    set_worker_toast(
                        state,
                        resp.error.unwrap_or_else(|| "Policy update failed".into()),
                        true,
                    );
                }
            }
            Err(e) => set_worker_toast(state, e, true),
        },
        WorkerCmd::ResetMasterKey { clear_trusted } => {
            match client.security_reset_master(clear_trusted) {
                Ok(resp) => {
                    if resp.ok {
                        set_worker_toast(state, "Master key reset complete", false);
                        refresh_snapshot(client, state);
                    } else {
                        set_worker_toast(
                            state,
                            resp.error.unwrap_or_else(|| "Reset master key failed".into()),
                            true,
                        );
                    }
                }
                Err(e) => set_worker_toast(state, e, true),
            }
        }
        WorkerCmd::PeerWebOpen { key } => match client.clients_peer_open(&key) {
            Ok(resp) => {
                if resp.ok {
                    if let Some(rel) = resp.web_url {
                        if let Ok(cfg) = api::load_runtime_config() {
                            let full = format!("{}{}", cfg.base_url(), rel);
                            open_url_in_browser(&full);
                            set_worker_toast(state, "Opened Peer Web View in browser", false);
                        }
                    } else {
                        set_worker_toast(state, "No webUrl returned", true);
                    }
                } else {
                    set_worker_toast(
                        state,
                        resp.error.unwrap_or_else(|| "Open Web View failed".into()),
                        true,
                    );
                }
            }
            Err(e) => set_worker_toast(state, e, true),
        },
        WorkerCmd::PeerMount {
            key,
            target,
            mount_mode,
        } => match client.clients_peer_mount(&key, target.as_deref(), &mount_mode) {
            Ok(resp) => {
                if resp.ok {
                    set_worker_toast(state, "Peer Air-Drive mounted", false);
                    refresh_snapshot(client, state);
                } else {
                    set_worker_toast(
                        state,
                        resp.error.unwrap_or_else(|| "Mount failed".into()),
                        true,
                    );
                }
            }
            Err(e) => set_worker_toast(state, e, true),
        },
        WorkerCmd::PeerUnmount { key } => match client.clients_peer_unmount(&key) {
            Ok(_) => {
                set_worker_toast(state, "Peer Air-Drive unmounted", false);
                refresh_snapshot(client, state);
            }
            Err(e) => set_worker_toast(state, e, true),
        },
        WorkerCmd::PeerClientPreview { input, passphrase } => {
            match client.peer_client_preview(&input, &passphrase) {
                Ok(prev) => {
                    let msg = if prev.needs_passphrase {
                        "Bundle is encrypted - enter passphrase"
                    } else {
                        "Pairing code decoded"
                    };
                    let err_flag = !prev.ok;
                    state.lock().unwrap().peer_preview = Some(prev);
                    set_worker_toast(state, msg, err_flag);
                }
                Err(e) => set_worker_toast(state, e, true),
            }
        }
        WorkerCmd::PeerClientConnect { input, passphrase } => {
            match client.peer_client_connect(&input, &passphrase) {
                Ok(resp) => {
                    if resp.ok {
                        set_worker_toast(state, "Connected to peer", false);
                        if let Ok(ps) = client.peer_client_status() {
                            state.lock().unwrap().peer_status = Some(ps);
                        }
                    } else {
                        set_worker_toast(
                            state,
                            resp.error.unwrap_or_else(|| "Connect failed".into()),
                            true,
                        );
                    }
                }
                Err(e) => set_worker_toast(state, e, true),
            }
        }
        WorkerCmd::PeerClientDisconnect => match client.peer_client_disconnect() {
            Ok(_) => {
                set_worker_toast(state, "Disconnected from peer", false);
                if let Ok(ps) = client.peer_client_status() {
                    state.lock().unwrap().peer_status = Some(ps);
                }
            }
            Err(e) => set_worker_toast(state, e, true),
        },
        WorkerCmd::PeerClientResetKey => match client.peer_client_identity_reset() {
            Ok(resp) => {
                if resp.ok {
                    set_worker_toast(state, "Client Ed25519 key reset", false);
                    if let Ok(ps) = client.peer_client_status() {
                        state.lock().unwrap().peer_status = Some(ps);
                    }
                } else {
                    set_worker_toast(
                        state,
                        resp.error.unwrap_or_else(|| "Reset key failed".into()),
                        true,
                    );
                }
            }
            Err(e) => set_worker_toast(state, e, true),
        },
        WorkerCmd::PeerClientClearLogs => match client.peer_client_logs_clear() {
            Ok(_) => {
                set_worker_toast(state, "Cleared peer client logs", false);
                if let Ok(ps) = client.peer_client_status() {
                    state.lock().unwrap().peer_status = Some(ps);
                }
            }
            Err(e) => set_worker_toast(state, e, true),
        },
        WorkerCmd::PeerClientMount { local_port } => {
            match client.peer_client_airdrive_mount(local_port) {
                Ok(resp) => {
                    if resp.ok {
                        set_worker_toast(state, "Air-Drive mounted", false);
                        if let Ok(ps) = client.peer_client_status() {
                            state.lock().unwrap().peer_status = Some(ps);
                        }
                    } else {
                        set_worker_toast(
                            state,
                            resp.error.unwrap_or_else(|| "Mount failed".into()),
                            true,
                        );
                    }
                }
                Err(e) => set_worker_toast(state, e, true),
            }
        }
        WorkerCmd::PeerClientUnmount { local_port } => {
            match client.peer_client_airdrive_unmount(local_port) {
                Ok(_) => {
                    set_worker_toast(state, "Air-Drive unmounted", false);
                    if let Ok(ps) = client.peer_client_status() {
                        state.lock().unwrap().peer_status = Some(ps);
                    }
                }
                Err(e) => set_worker_toast(state, e, true),
            }
        }
        WorkerCmd::PickPeerFile => {
            if let Some(content) = pick_p2pbeam_file() {
                state.lock().unwrap().pending_peer_file_content = Some(content);
                set_worker_toast(state, "Loaded pairing file", false);
            }
        }
        WorkerCmd::OpenWebConsole => match client.open_ticket() {
            Ok(resp) => {
                if let Some(url) = resp.open_url {
                    open_url_in_browser(&url);
                    set_worker_toast(state, "Opened Web Console in browser", false);
                } else {
                    set_worker_toast(
                        state,
                        resp.error.unwrap_or_else(|| "No openUrl returned".into()),
                        true,
                    );
                }
            }
            Err(e) => set_worker_toast(state, e, true),
        },
        WorkerCmd::FetchLogs => match client.get_logs() {
            Ok(logs) => {
                state.lock().unwrap().logs = Some(logs);
            }
            Err(e) => set_worker_toast(state, e, true),
        },
        WorkerCmd::FetchClipboard => match client.get_clipboard() {
            Ok(cb) => {
                state.lock().unwrap().clipboard = Some(cb);
                set_worker_toast(state, "Clipboard refreshed", false);
            }
            Err(e) => set_worker_toast(state, format!("Clipboard fetch failed: {e}"), true),
        },
        WorkerCmd::SendClipboard { text, target } => {
            let sender = state
                .lock()
                .unwrap()
                .status
                .as_ref()
                .map(|s| s.hostname.clone())
                .filter(|h| !h.is_empty())
                .unwrap_or_else(|| "PC".to_string());
            match client.post_clipboard(&text, &sender, &target) {
                Ok(cb) => {
                    state.lock().unwrap().clipboard = Some(cb);
                    let msg = if target.is_empty() {
                        "Sent note to all phones".to_string()
                    } else {
                        format!("Sent note to {target}")
                    };
                    set_worker_toast(state, msg, false);
                }
                Err(e) => set_worker_toast(state, format!("Clipboard send failed: {e}"), true),
            }
        }
        WorkerCmd::DeleteClipboardItem { id } => match client.delete_clipboard_item(&id) {
            Ok(cb) => {
                state.lock().unwrap().clipboard = Some(cb);
                set_worker_toast(state, "Removed clipboard item", false);
            }
            Err(e) => set_worker_toast(state, format!("Delete failed: {e}"), true),
        },
        WorkerCmd::ClearClipboard => match client.clear_clipboard() {
            Ok(cb) => {
                state.lock().unwrap().clipboard = Some(cb);
                set_worker_toast(state, "Cleared all clipboard history", false);
            }
            Err(e) => set_worker_toast(state, format!("Clear failed: {e}"), true),
        },
        WorkerCmd::SendKeyboardText { text, press_enter, target } => {
            match client.send_keyboard_text(&text, press_enter, &target) {
                Ok(_) => {
                    if press_enter {
                        let msg = if target.is_empty() {
                            "Sent text + Enter to all active phones".to_string()
                        } else {
                            format!("Sent text + Enter to {target}")
                        };
                        set_worker_toast(state, msg, false);
                    }
                }
                Err(e) => set_worker_toast(state, format!("Keyboard send failed: {e}"), true),
            }
        }
        WorkerCmd::SendKeyboardKey { key, target } => {
            if let Err(e) = client.send_keyboard_key(&key, &target) {
                set_worker_toast(state, format!("Key send failed: {e}"), true);
            }
        }
        WorkerCmd::RestartConsoleServer => match client.restart_console_server() {
            Ok(st) => {
                let mut guard = state.lock().unwrap();
                guard.connected_to_console = true;
                guard.status = Some(st);
                guard.last_error = None;
                drop(guard);
                set_worker_toast(state, "Console server restarted", false);
            }
            Err(e) => set_worker_toast(state, format!("Restart failed: {e}"), true),
        },
    }

    state.lock().unwrap().busy = false;
}

fn open_url_in_browser(url: &str) {
    #[cfg(windows)]
    {
        let mut cmd = Command::new("cmd");
        cmd.args(["/C", "start", "", url]);
        cmd.creation_flags(CREATE_NO_WINDOW);
        let _ = cmd.spawn();
    }
    #[cfg(not(windows))]
    {
        let _ = Command::new("xdg-open").arg(url).spawn();
    }
}

fn shorten_key(s: &str, head: usize, tail: usize) -> String {
    if s.len() <= head + tail + 3 {
        return s.to_string();
    }
    format!("{}...{}", &s[..head], &s[s.len() - tail..])
}

fn format_bytes(bytes: u64) -> String {
    const KB: f64 = 1024.0;
    const MB: f64 = KB * 1024.0;
    const GB: f64 = MB * 1024.0;
    let b = bytes as f64;
    if b >= GB {
        format!("{:.2} GB", b / GB)
    } else if b >= MB {
        format!("{:.1} MB", b / MB)
    } else if b >= KB {
        format!("{:.1} KB", b / KB)
    } else {
        format!("{bytes} B")
    }
}

fn format_uptime(ms: u64) -> String {
    let total_s = ms / 1000;
    let h = total_s / 3600;
    let m = (total_s % 3600) / 60;
    let s = total_s % 60;
    if h > 0 {
        format!("{h}h {m}m")
    } else if m > 0 {
        format!("{m}m {s}s")
    } else {
        format!("{s}s")
    }
}

fn nav_item(
    ui: &mut egui::Ui,
    selected: bool,
    label: &str,
    badge: Option<(&str, bool)>,
) -> bool {
    let fill = if selected {
        Color32::from_rgba_unmultiplied(0x25, 0x63, 0xEB, 48)
    } else {
        Color32::TRANSPARENT
    };
    let border = if selected {
        Color32::from_rgba_unmultiplied(0x38, 0xBD, 0xF8, 120)
    } else {
        Color32::TRANSPARENT
    };
    let resp = Frame::new()
        .fill(fill)
        .stroke(Stroke::new(1.0, border))
        .corner_radius(CornerRadius::same(8))
        .inner_margin(Margin::symmetric(10, 6))
        .show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new(label)
                        .size(13.0)
                        .strong()
                        .color(if selected { TEXT_PRIMARY } else { TEXT_MUTED }),
                );
                if let Some((text, is_live)) = badge {
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if is_live {
                            pill_live(ui, text);
                        } else {
                            pill_idle(ui, text);
                        }
                    });
                }
            });
        })
        .response;
    resp.interact(egui::Sense::click()).clicked()
}

impl eframe::App for DesktopApp {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        if ctx.input(|i| i.viewport().close_requested()) {
            ctx.send_viewport_cmd(ViewportCommand::CancelClose);
            ctx.send_viewport_cmd(ViewportCommand::Visible(false));
            return;
        }

        let (
            status,
            clients,
            peer_status,
            peer_preview,
            logs,
            pairing_code,
            pairing_dirty,
            toast,
            last_error,
            busy,
            connected,
            picked_file,
            toggle_sync_card,
        ) = {
            let mut guard = self.state.lock().unwrap();
            let toast_active = guard.toast.as_ref().and_then(|(m, is_err, ts)| {
                if ts.elapsed() < Duration::from_secs(4) {
                    Some((m.clone(), *is_err))
                } else {
                    None
                }
            });
            if toast_active.is_none() {
                guard.toast = None;
            }
            let dirty = guard.pairing_dirty;
            guard.pairing_dirty = false;
            let picked = guard.pending_peer_file_content.take();
            let toggle_card = guard.sync_card_toggle_req;
            guard.sync_card_toggle_req = false;
            (
                guard.status.clone(),
                guard.clients.clone(),
                guard.peer_status.clone(),
                guard.peer_preview.clone(),
                guard.logs.clone(),
                guard.pairing_code.clone(),
                dirty,
                toast_active,
                guard.last_error.clone(),
                guard.busy,
                guard.connected_to_console,
                picked,
                toggle_card,
            )
        };

        if toggle_sync_card {
            if self.show_sync_card {
                self.show_sync_card = false;
                self.sync_card_dismissed = true;
            } else {
                self.show_sync_card = true;
                self.sync_card_dismissed = false;
            }
        }

        if let Some(content) = picked_file {
            self.peer_pair_input = content.trim().to_string();
        }

        if !self.fs_form_initialized {
            if let Some(st) = status.as_ref() {
                self.sync_fs_form_from_status(st);
            }
        }
        if !self.policy_initialized {
            if let Some(pol) = clients
                .as_ref()
                .and_then(|c| c.security.as_ref())
                .or_else(|| status.as_ref().and_then(|s| s.security.as_ref()))
                .and_then(|s| s.access_policy.as_deref())
            {
                self.selected_policy = pol.to_string();
                self.policy_initialized = true;
            }
        }

        let gate_running = status.as_ref().map(|s| s.gate.running).unwrap_or(false);
        let fs_running = status.as_ref().map(|s| s.file_share.running).unwrap_or(false);
        let peer_live = peer_status
            .as_ref()
            .map(|p| p.state == "connected")
            .unwrap_or(false);
        let online_count = clients
            .as_ref()
            .map(|c| c.connected.len())
            .or_else(|| {
                status
                    .as_ref()
                    .and_then(|s| s.clients_summary.as_ref())
                    .map(|s| s.active_connections as usize)
            })
            .unwrap_or(0);

        let (is_syncing, tray_tip, sync_lines, total_errors) = {
            let mounted: Vec<&api::PeerShareEntry> = clients
                .as_ref()
                .map(|c| c.peer_shares.iter().filter(|p| p.mounted).collect())
                .unwrap_or_default();
            let mut total_pending = 0u64;
            let mut total_active = 0u64;
            let mut total_bytes = 0u64;
            let mut total_speed = 0.0f64;
            let mut total_errs = 0u64;
            let mut lines = Vec::<(String, Color32)>::new();

            for ps in &mounted {
                let drive = ps.mount_target.as_deref().unwrap_or("Drive");
                let label = ps
                    .host_name
                    .as_deref()
                    .or(ps.share_label.as_deref())
                    .unwrap_or("Peer");
                if let Some(sync) = ps.mount_sync.as_ref() {
                    total_pending += sync.pending_files;
                    total_active += sync.active_transfers;
                    total_errs += sync.errored_files;
                    total_bytes += sync.cache_bytes_used;
                    total_speed += sync.speed_bytes_per_sec;
                    if sync.pending_files > 0 || sync.active_transfers > 0 {
                        let cnt = if sync.pending_files > 0 {
                            format!("{} file(s)", sync.pending_files)
                        } else {
                            format!("{} active", sync.active_transfers)
                        };
                        let sp = if sync.speed_bytes_per_sec > 0.0 {
                            format!(" @ {}/s", format_bytes(sync.speed_bytes_per_sec as u64))
                        } else {
                            String::new()
                        };
                        lines.push((
                            format!("[SYNC] {drive} ({label}): {cnt} ({}){sp}", format_bytes(sync.cache_bytes_used)),
                            COLOR_WARN,
                        ));
                    } else if sync.errored_files > 0 {
                        lines.push((
                            format!("[WARN] {drive} ({label}): {} sync error(s)", sync.errored_files),
                            COLOR_DANGER,
                        ));
                    } else {
                        lines.push((format!("[OK]   {drive} ({label}): Synced"), ACCENT_EMERALD));
                    }
                } else {
                    lines.push((format!("[OK]   {drive} ({label}): Mounted"), ACCENT_EMERALD));
                }
            }

            let syncing = total_pending > 0 || total_active > 0;
            let tip = if syncing {
                let sp = if total_speed > 0.0 {
                    format!(" @ {}/s", format_bytes(total_speed as u64))
                } else {
                    String::new()
                };
                format!(
                    "p2pbeam: Syncing {total_pending} file(s) ({}){sp}",
                    format_bytes(total_bytes)
                )
            } else if !mounted.is_empty() {
                let drives: Vec<&str> = mounted
                    .iter()
                    .filter_map(|p| p.mount_target.as_deref())
                    .collect();
                format!("p2pbeam: Synced ({})", drives.join(", "))
            } else if gate_running {
                "p2pbeam Console - Tunnel: Running".to_string()
            } else {
                "p2pbeam Console - Tunnel: Stopped".to_string()
            };
            (syncing, tip, lines, total_errs)
        };

        if is_syncing && !self.was_syncing {
            self.sync_card_dismissed = false;
            self.show_sync_card = true;
            self.sync_finished_banner = None;
        } else if !is_syncing && self.was_syncing {
            if total_errors > 0 {
                self.sync_finished_banner = Some((
                    format!("! {total_errors} file(s) failed to upload"),
                    true,
                    Instant::now(),
                ));
            } else {
                self.sync_finished_banner = Some((
                    "All cached files synced".to_string(),
                    false,
                    Instant::now(),
                ));
            }
            self.show_sync_card = true;
        }
        if is_syncing && !self.sync_card_dismissed {
            self.show_sync_card = true;
        }
        self.was_syncing = is_syncing;

        let finished_banner = self.sync_finished_banner.as_ref().and_then(|(m, is_err, ts)| {
            if ts.elapsed() < Duration::from_secs(5) {
                Some((m.clone(), *is_err))
            } else {
                None
            }
        });
        if finished_banner.is_none() {
            self.sync_finished_banner = None;
        }

        let next_tray_state = (gate_running, is_syncing, tray_tip.clone());
        if self.last_tray_state.as_ref() != Some(&next_tray_state) {
            if let Some(t) = &self.tray {
                t.set_state(gate_running, is_syncing, &tray_tip);
                t.set_start_with_windows_checked(is_start_with_windows_enabled());
            }
            self.last_tray_state = Some(next_tray_state);
        }

        // Floating Borderless Sync Card (bottom-right)
        if self.show_sync_card {
            let line_count = sync_lines.len().max(1) as f32;
            let card_h = (58.0 + line_count * 22.0 + if finished_banner.is_some() { 22.0 } else { 0.0 })
                .clamp(92.0, 240.0);
            let card_w = 380.0;
            let mut close_card = false;
            let mut open_console = false;
            let mut vp_builder = ViewportBuilder::default()
                .with_title("p2pbeam Air-Drive Sync")
                .with_decorations(false)
                .with_always_on_top()
                .with_taskbar(false)
                .with_resizable(false)
                .with_inner_size([card_w, card_h]);
            #[cfg(windows)]
            if let Some((wa_right, wa_bottom)) = win32_show::work_area_bottom_right() {
                let ppp = ctx.pixels_per_point().max(1.0);
                let x = ((wa_right / ppp) - card_w - 16.0).max(16.0);
                let y = ((wa_bottom / ppp) - card_h - 16.0).max(16.0);
                vp_builder = vp_builder.with_position([x, y]);
            }
            ctx.show_viewport_immediate(
                ViewportId::from_hash_of("sync_card"),
                vp_builder,
                |sub_ctx, _class| {
                    egui::CentralPanel::default()
                        .frame(
                            Frame::new()
                                .fill(Color32::from_rgb(0x0F, 0x17, 0x2A))
                                .stroke(Stroke::new(
                                    1.0,
                                    if is_syncing {
                                        COLOR_WARN
                                    } else {
                                        BORDER_SUBTLE
                                    },
                                ))
                                .inner_margin(Margin::symmetric(12, 10)),
                        )
                        .show(sub_ctx, |ui| {
                            let header_resp = ui.horizontal(|ui| {
                                let title_txt = if is_syncing {
                                    "Syncing Cache -> Device (Do not disconnect)"
                                } else {
                                    "p2pbeam Air-Drive Sync"
                                };
                                let title_col = if is_syncing {
                                    COLOR_WARN
                                } else {
                                    TEXT_PRIMARY
                                };
                                let title_resp = ui.add(
                                    egui::Label::new(
                                        RichText::new(title_txt).size(12.5).strong().color(title_col),
                                    )
                                    .sense(egui::Sense::click_and_drag()),
                                );
                                if title_resp.drag_started() {
                                    sub_ctx.send_viewport_cmd(ViewportCommand::StartDrag);
                                }
                                ui.with_layout(
                                    egui::Layout::right_to_left(egui::Align::Center),
                                    |ui| {
                                        if ui.small_button("X").clicked() {
                                            close_card = true;
                                        }
                                        if ui
                                            .link(RichText::new("Open Console").size(11.5).color(ACCENT_CYAN))
                                            .clicked()
                                        {
                                            open_console = true;
                                        }
                                    },
                                );
                            });
                            let drag_zone = ui.interact(
                                header_resp.response.rect,
                                egui::Id::new("sync_card_drag_zone"),
                                egui::Sense::drag(),
                            );
                            if drag_zone.drag_started() {
                                sub_ctx.send_viewport_cmd(ViewportCommand::StartDrag);
                            }
                            ui.add_space(6.0);
                            if sync_lines.is_empty() {
                                ui.label(
                                    RichText::new(format!(
                                        "Tunnel: {} · No Air-Drive mounted.",
                                        if gate_running { "Running" } else { "Stopped" }
                                    ))
                                    .size(11.5)
                                    .color(TEXT_MUTED),
                                );
                            } else {
                                for (line, col) in &sync_lines {
                                    ui.label(RichText::new(line).monospace().size(11.0).color(*col));
                                }
                            }
                            if let Some((msg, is_err)) = &finished_banner {
                                ui.add_space(4.0);
                                let col = if *is_err { COLOR_DANGER } else { ACCENT_EMERALD };
                                ui.label(RichText::new(msg).size(11.5).strong().color(col));
                            }
                        });
                },
            );
            if close_card {
                self.show_sync_card = false;
                self.sync_card_dismissed = true;
            }
            if open_console {
                #[cfg(windows)]
                win32_show::restore_main_window(MAIN_WINDOW_TITLE);
                ctx.send_viewport_cmd(ViewportCommand::Visible(true));
                ctx.send_viewport_cmd(ViewportCommand::Focus);
            }
        }

        if pairing_dirty {
            if let Some(code) = pairing_code.as_deref() {
                if let Ok(img) = qr::qr_to_color_image(code) {
                    self.qr_texture =
                        Some(ctx.load_texture("pairing_qr", img, TextureOptions::NEAREST));
                }
            }
        }

        // Left Sidebar (220 px)
        egui::SidePanel::left("nav")
            .exact_width(220.0)
            .resizable(false)
            .frame(
                Frame::new()
                    .fill(BG_SIDEBAR)
                    .stroke(Stroke::new(1.0, BORDER_SUBTLE))
                    .inner_margin(Margin::same(14)),
            )
            .show(ctx, |ui| {
                ui.horizontal(|ui| {
                    if let Some(tex) = &self.brand_texture {
                        ui.image((tex.id(), Vec2::splat(30.0)));
                    }
                    ui.vertical(|ui| {
                        ui.label(
                            RichText::new("p2pbeam Console")
                                .size(15.0)
                                .strong()
                                .color(TEXT_PRIMARY),
                        );
                        ui.label(
                            RichText::new("Direct P2P File Share")
                                .size(11.0)
                                .color(TEXT_MUTED),
                        );
                    });
                });

                ui.add_space(12.0);

                let nav_max_h = (ui.available_height() - 140.0).max(160.0);
                ScrollArea::vertical()
                    .id_salt("sidebar_nav")
                    .max_height(nav_max_h)
                    .show(ui, |ui| {
                        if nav_item(
                            ui,
                            self.active_tab == ActiveTab::FileShare,
                            "File Share",
                            Some((if fs_running { "Live" } else { "Idle" }, fs_running)),
                        ) {
                            self.active_tab = ActiveTab::FileShare;
                        }
                        ui.add_space(2.0);
                        if nav_item(
                            ui,
                            self.active_tab == ActiveTab::Pairing,
                            "Pairing & QR",
                            None,
                        ) {
                            self.active_tab = ActiveTab::Pairing;
                        }
                        ui.add_space(2.0);
                        if nav_item(
                            ui,
                            self.active_tab == ActiveTab::ConnectPeer,
                            "Connect to Peer",
                            Some((if peer_live { "Live" } else { "Idle" }, peer_live)),
                        ) {
                            self.active_tab = ActiveTab::ConnectPeer;
                        }
                        ui.add_space(2.0);
                        let clients_badge_owned = if online_count > 0 {
                            Some(format!("{online_count} online"))
                        } else {
                            None
                        };
                        if nav_item(
                            ui,
                            self.active_tab == ActiveTab::ClientsSecurity,
                            "Clients & Security",
                            clients_badge_owned.as_deref().map(|t| (t, true)),
                        ) {
                            self.active_tab = ActiveTab::ClientsSecurity;
                        }
                        ui.add_space(2.0);
                        let audio_live = self.audio_mgr.is_running();
                        if nav_item(
                            ui,
                            self.active_tab == ActiveTab::PcAudio,
                            "PC Audio",
                            Some(if audio_live {
                                ("Live", true)
                            } else {
                                ("Idle", false)
                            }),
                        ) {
                            self.active_tab = ActiveTab::PcAudio;
                            let usb_hosts: Vec<String> = status
                                .as_ref()
                                .and_then(|s| s.usb_direct.as_ref())
                                .map(|u| u.hosts.clone())
                                .unwrap_or_default();
                            self.audio_ip_options = audio_stream::detect_local_ipv4s(&usb_hosts);
                            if self.audio_selected_ip.is_empty()
                                || !self
                                    .audio_ip_options
                                    .iter()
                                    .any(|o| o.ip == self.audio_selected_ip)
                            {
                                if let Some(first) = self.audio_ip_options.first() {
                                    self.audio_selected_ip = first.ip.clone();
                                }
                            }
                        }
                        ui.add_space(2.0);
                        let clip_count = self
                            .state
                            .lock()
                            .unwrap()
                            .clipboard
                            .as_ref()
                            .map(|c| c.items.len().min(10))
                            .unwrap_or(0);
                        let clip_badge = if clip_count > 0 {
                            Some((format!("{clip_count}"), false))
                        } else {
                            None
                        };
                        if nav_item(
                            ui,
                            self.active_tab == ActiveTab::Clipboard,
                            "Clipboard",
                            clip_badge.as_ref().map(|(s, a)| (s.as_str(), *a)),
                        ) {
                            self.active_tab = ActiveTab::Clipboard;
                            let _ = self.cmd_tx.send(WorkerCmd::FetchClipboard);
                        }
                        ui.add_space(2.0);
                        if nav_item(ui, self.active_tab == ActiveTab::Keyboard, "Keyboard", None) {
                            self.active_tab = ActiveTab::Keyboard;
                            let _ = self.cmd_tx.send(WorkerCmd::RefreshAll);
                        }
                        ui.add_space(2.0);
                        if nav_item(ui, self.active_tab == ActiveTab::Logs, "Live Logs", None) {
                            self.active_tab = ActiveTab::Logs;
                            let _ = self.cmd_tx.send(WorkerCmd::FetchLogs);
                        }
                    });

                ui.with_layout(egui::Layout::bottom_up(egui::Align::Min), |ui| {
                    ui.add_space(2.0);
                    let btn_w = ui.available_width();
                    ui.allocate_ui(Vec2::new(btn_w, 32.0), |ui| {
                        if gate_running {
                            if ui
                                .add_sized(
                                    Vec2::new(btn_w, 32.0),
                                    egui::Button::new(
                                        RichText::new("Stop Tunnel")
                                            .color(Color32::WHITE)
                                            .strong(),
                                    )
                                    .fill(ui_theme::BTN_DANGER)
                                    .corner_radius(CornerRadius::same(8)),
                                )
                                .clicked()
                            {
                                let _ = self.cmd_tx.send(WorkerCmd::GateStop);
                            }
                        } else if ui
                            .add_sized(
                                Vec2::new(btn_w, 32.0),
                                egui::Button::new(
                                    RichText::new("Start Tunnel")
                                        .color(Color32::WHITE)
                                        .strong(),
                                )
                                .fill(ui_theme::BTN_SUCCESS)
                                .corner_radius(CornerRadius::same(8)),
                            )
                            .clicked()
                        {
                            let _ = self.cmd_tx.send(WorkerCmd::GateStart);
                        }
                    });

                    ui.add_space(10.0);
                    ui.separator();
                    ui.add_space(6.0);

                    let host_label = status
                        .as_ref()
                        .map(|s| s.hostname.as_str())
                        .filter(|h| !h.is_empty())
                        .unwrap_or("-");
                    ui.horizontal(|ui| {
                        status_dot(
                            ui,
                            if connected { ACCENT_CYAN } else { COLOR_WARN },
                            3.5,
                        );
                        ui.label(RichText::new("Console").size(12.0).color(TEXT_MUTED));
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            ui.label(RichText::new(host_label).size(12.0).color(TEXT_PRIMARY));
                        });
                    });

                    let fs_port_label = if fs_running {
                        status
                            .as_ref()
                            .and_then(|s| s.file_share.port)
                            .map(|p| format!(":{p}"))
                            .unwrap_or_else(|| "On".into())
                    } else {
                        "Off".into()
                    };
                    ui.horizontal(|ui| {
                        status_dot(
                            ui,
                            if fs_running { ACCENT_EMERALD } else { TEXT_MUTED },
                            3.5,
                        );
                        ui.label(RichText::new("File Share").size(12.0).color(TEXT_MUTED));
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            ui.label(RichText::new(fs_port_label).size(12.0).color(TEXT_PRIMARY));
                        });
                    });

                    let gate_label = if gate_running {
                        status
                            .as_ref()
                            .and_then(|s| s.gate.pid)
                            .map(|p| format!("PID {p}"))
                            .unwrap_or_else(|| "Running".into())
                    } else {
                        "Stopped".into()
                    };
                    ui.horizontal(|ui| {
                        status_dot(
                            ui,
                            if gate_running { ACCENT_EMERALD } else { TEXT_MUTED },
                            3.5,
                        );
                        ui.label(RichText::new("p2pgate").size(12.0).color(TEXT_MUTED));
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            ui.label(RichText::new(gate_label).size(12.0).color(TEXT_PRIMARY));
                        });
                    });
                });
            });

        // Main Content Area
        egui::CentralPanel::default()
            .frame(Frame::new().fill(BG_MAIN).inner_margin(Margin::same(18)))
            .show(ctx, |ui| {
                ui.horizontal(|ui| {
                    ui.label(
                        RichText::new(self.active_tab.title())
                            .size(22.0)
                            .strong()
                            .color(TEXT_PRIMARY),
                    );
                    if busy {
                        ui.add_space(6.0);
                        ui.spinner();
                    }
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if slate_button(ui, "Web Console").clicked() {
                            let _ = self.cmd_tx.send(WorkerCmd::OpenWebConsole);
                        }
                        if slate_button(ui, "Restart Tunnel").clicked() {
                            let _ = self.cmd_tx.send(WorkerCmd::GateRestart);
                        }
                        if gate_running {
                            pill_live(ui, "Tunnel Online");
                        } else if connected {
                            pill_idle(ui, "Tunnel Offline");
                        } else {
                            pill_danger(ui, "Disconnected");
                        }
                        if let Some(usb) = status.as_ref().and_then(|s| s.usb_direct.as_ref()) {
                            if usb.available {
                                let usb_pill = usb
                                    .hosts
                                    .first()
                                    .map(|h| format!("USB Direct ({h})"))
                                    .unwrap_or_else(|| "USB Direct".into());
                                pill_live(ui, &usb_pill);
                            }
                        }
                    });
                });

                ui.add_space(12.0);

                ScrollArea::vertical().show(ui, |ui| match self.active_tab {
                    ActiveTab::FileShare => {
                        self.render_file_share_tab(ui, status.as_ref(), gate_running, fs_running);
                    }
                    ActiveTab::Pairing => {
                        self.render_pairing_tab(ui, pairing_code.as_deref());
                    }
                    ActiveTab::ConnectPeer => {
                        self.render_connect_peer_tab(
                            ui,
                            peer_status.as_ref(),
                            peer_preview.as_ref(),
                        );
                    }
                    ActiveTab::ClientsSecurity => {
                        self.render_clients_security_tab(
                            ui,
                            status.as_ref(),
                            clients.as_ref(),
                        );
                    }
                    ActiveTab::PcAudio => {
                        self.render_pc_audio_tab(ui, status.as_ref());
                    }
                    ActiveTab::Clipboard => {
                        self.render_clipboard_tab(ui, fs_running);
                    }
                    ActiveTab::Keyboard => {
                        self.render_keyboard_tab(ui, fs_running);
                    }
                    ActiveTab::Logs => {
                        self.render_logs_tab(ui, logs.as_ref());
                    }
                });
            });

        // Floating non-shifting toast / error overlay (bottom-right)
        let overlay_toast: Option<(String, bool)> = toast
            .map(|(m, e)| (m, e))
            .or_else(|| last_error.as_deref().map(|e| (e.to_string(), true)));
        if let Some((msg, is_err)) = overlay_toast {
            let fg = if is_err { COLOR_DANGER } else { ACCENT_EMERALD };
            let bg = Color32::from_rgb(0x11, 0x19, 0x2B);
            egui::Area::new(egui::Id::new("main_toast_overlay"))
                .anchor(egui::Align2::RIGHT_BOTTOM, [-20.0, -18.0])
                .order(egui::Order::Foreground)
                .interactable(false)
                .show(ctx, |ui| {
                    Frame::new()
                        .fill(bg)
                        .stroke(Stroke::new(1.0, fg))
                        .corner_radius(egui::CornerRadius::same(10))
                        .inner_margin(Margin::symmetric(14, 9))
                        .shadow(egui::epaint::Shadow {
                            offset: [0, 4],
                            blur: 14,
                            spread: 0,
                            color: Color32::from_black_alpha(120),
                        })
                        .show(ui, |ui| {
                            ui.horizontal(|ui| {
                                status_dot(ui, fg, 3.5);
                                ui.label(RichText::new(msg).size(12.0).strong().color(fg));
                            });
                        });
                });
        }
    }
}

impl DesktopApp {
    fn render_file_share_tab(
        &mut self,
        ui: &mut egui::Ui,
        status: Option<&StatusResponse>,
        gate_running: bool,
        fs_running: bool,
    ) {
        ui.columns(2, |cols| {
            // Left Column
            {
                let ui = &mut cols[0];
                card_frame().show(ui, |ui| {
                    ui.horizontal(|ui| {
                        ui.label(
                            RichText::new("TWO-WAY FILE SHARE")
                                .size(12.0)
                                .strong()
                                .color(ACCENT_EMERALD),
                        );
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if fs_running {
                                let port_txt = status
                                    .and_then(|s| s.file_share.port)
                                    .map(|p| format!("Listening :{p}"))
                                    .unwrap_or_else(|| "Listening".into());
                                pill_live(ui, &port_txt);
                            } else {
                                pill_idle(ui, "Stopped");
                            }
                        });
                    });
                    ui.add_space(10.0);

                    ui.horizontal(|ui| {
                        ui.label(
                            RichText::new("Shared Folder (Download & Upload)")
                                .size(12.0)
                                .color(TEXT_MUTED),
                        );
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if ui.small_button("Sync").clicked() {
                                if let Some(st) = status {
                                    self.sync_fs_form_from_status(st);
                                }
                            }
                        });
                    });
                    ui.add(
                        egui::TextEdit::singleline(&mut self.fs_share_dir)
                            .desired_width(f32::INFINITY)
                            .margin(Margin::symmetric(8, 6)),
                    );

                    ui.add_space(8.0);
                    ui.label(RichText::new("Access Mode").size(12.0).color(TEXT_MUTED));
                    egui::ComboBox::from_id_salt("access_mode_combo")
                        .width(ui.available_width())
                        .selected_text(match self.fs_access_mode.as_str() {
                            "readonly" => "readonly (Download only)",
                            "full" => "full (Read / Write / Delete)",
                            _ => "upload (Download & Upload)",
                        })
                        .show_ui(ui, |ui| {
                            ui.selectable_value(
                                &mut self.fs_access_mode,
                                "readonly".to_string(),
                                "readonly (Download only)",
                            );
                            ui.selectable_value(
                                &mut self.fs_access_mode,
                                "upload".to_string(),
                                "upload (Download & Upload)",
                            );
                            ui.selectable_value(
                                &mut self.fs_access_mode,
                                "full".to_string(),
                                "full (Read / Write / Delete)",
                            );
                        });

                    ui.add_space(8.0);
                    ui.columns(2, |sub| {
                        sub[0].label(
                            RichText::new("Max File (MB, 0=Unlimited)")
                                .size(11.0)
                                .color(TEXT_MUTED),
                        );
                        sub[0].add(
                            egui::TextEdit::singleline(&mut self.fs_max_file_mb)
                                .desired_width(f32::INFINITY)
                                .margin(Margin::symmetric(8, 6)),
                        );
                        sub[1].label(
                            RichText::new("Daily Quota (MB, 0=Unlimited)")
                                .size(11.0)
                                .color(TEXT_MUTED),
                        );
                        sub[1].add(
                            egui::TextEdit::singleline(&mut self.fs_daily_quota_mb)
                                .desired_width(f32::INFINITY)
                                .margin(Margin::symmetric(8, 6)),
                        );
                    });

                    ui.add_space(12.0);
                    ui.horizontal(|ui| {
                        if success_button_enabled(ui, "Start File Share", !fs_running).clicked() {
                            let req = FileShareStartRequest {
                                share_dir: self.fs_share_dir.trim().to_string(),
                                access_mode: self.fs_access_mode.clone(),
                                max_file_mb: self.fs_max_file_mb.trim().parse().unwrap_or(0),
                                daily_quota_mb: self.fs_daily_quota_mb.trim().parse().unwrap_or(0),
                            };
                            let _ = self.cmd_tx.send(WorkerCmd::FileShareStart(req));
                        }
                        if danger_button_enabled(ui, "Stop / Revoke", fs_running).clicked() {
                            let _ = self.cmd_tx.send(WorkerCmd::FileShareStop);
                        }
                    });
                });

                ui.add_space(12.0);

                card_frame().show(ui, |ui| {
                    ui.label(
                        RichText::new("P2P TUNNEL (P2PGATE)")
                            .size(12.0)
                            .strong()
                            .color(ACCENT_CYAN),
                    );
                    ui.add_space(6.0);
                    ui.label(
                        RichText::new(
                            "Publishes your local File Share over the encrypted P2P gateway.",
                        )
                        .size(12.0)
                        .color(TEXT_MUTED),
                    );
                    ui.add_space(10.0);
                    ui.horizontal(|ui| {
                        if primary_button_enabled(ui, "Start", !gate_running).clicked() {
                            let _ = self.cmd_tx.send(WorkerCmd::GateStart);
                        }
                        if danger_button_enabled(ui, "Stop", gate_running).clicked() {
                            let _ = self.cmd_tx.send(WorkerCmd::GateStop);
                        }
                    });
                });
            }

            // Right Column
            {
                let ui = &mut cols[1];
                card_frame().show(ui, |ui| {
                    ui.label(
                        RichText::new("QUICK PAIRING & QR")
                            .size(12.0)
                            .strong()
                            .color(ACCENT_CYAN),
                    );
                    ui.add_space(6.0);
                    ui.label(
                        RichText::new(
                            "Generate a compact B2. pairing code and QR for the p2pbeam mobile app or another PC.",
                        )
                        .size(12.0)
                        .color(TEXT_MUTED),
                    );
                    ui.add_space(10.0);
                    if primary_button(ui, "Generate Pairing & QR").clicked() {
                        let _ = self.cmd_tx.send(WorkerCmd::GeneratePairing {
                            rotate: false,
                            passphrase: String::new(),
                        });
                        self.active_tab = ActiveTab::Pairing;
                    }
                });

                ui.add_space(12.0);

                card_frame().show(ui, |ui| {
                    ui.label(
                        RichText::new("SYSTEM READINESS")
                            .size(12.0)
                            .strong()
                            .color(TEXT_PRIMARY),
                    );
                    ui.add_space(8.0);

                    let trusted_count = status.map(|s| s.devices.len()).unwrap_or(0);
                    let gate_pid = status.and_then(|s| s.gate.pid);
                    let fs_sub = if fs_running {
                        let port_s = status
                            .and_then(|s| s.file_share.port)
                            .map(|p| p.to_string())
                            .unwrap_or_else(|| "?".into());
                        let dir_s = status
                            .and_then(|s| s.file_share.share_dir.as_deref())
                            .unwrap_or("-");
                        format!("Listening 127.0.0.1:{port_s} · {dir_s}")
                    } else {
                        "Click Start File Share".into()
                    };

                    readiness_row(ui, "File Share service active", &fs_sub, fs_running);
                    ui.add_space(6.0);
                    readiness_row(
                        ui,
                        "Pairing auth ready",
                        &format!("{trusted_count} trusted device(s)"),
                        true,
                    );
                    ui.add_space(6.0);
                    let gate_sub = gate_pid
                        .map(|p| format!("PID {p}"))
                        .unwrap_or_else(|| "Stopped".into());
                    readiness_row(ui, "p2pgate P2P tunnel running", &gate_sub, gate_running);
                    if let Some(usb) = status.and_then(|s| s.usb_direct.as_ref()) {
                        if usb.available {
                            ui.add_space(6.0);
                            let usb_sub = if usb.hosts.is_empty() {
                                "USB Direct prioritized ahead of Wi-Fi".to_string()
                            } else {
                                usb.hosts.join(", ")
                            };
                            readiness_row(ui, "USB Tethering Direct", &usb_sub, true);
                        }
                    }
                });
            }
        });
    }

    fn render_pairing_tab(&mut self, ui: &mut egui::Ui, pairing_code: Option<&str>) {
        card_frame().show(ui, |ui| {
            ui.horizontal(|ui| {
                if let Some(tex) = &self.qr_texture {
                    Frame::new()
                        .fill(Color32::WHITE)
                        .corner_radius(CornerRadius::same(10))
                        .inner_margin(Margin::same(8))
                        .show(ui, |ui| {
                            ui.image((tex.id(), Vec2::splat(240.0)));
                        });
                } else {
                    let (rect, _) =
                        ui.allocate_exact_size(Vec2::splat(240.0), egui::Sense::hover());
                    ui.painter()
                        .rect_filled(rect, CornerRadius::same(10), BG_MAIN);
                    ui.painter().text(
                        rect.center(),
                        egui::Align2::CENTER_CENTER,
                        "No QR Code",
                        egui::FontId::proportional(14.0),
                        TEXT_MUTED,
                    );
                }

                ui.add_space(18.0);
                ui.vertical(|ui| {
                    ui.label(
                        RichText::new("Scan with p2pbeam App")
                            .size(16.0)
                            .strong()
                            .color(TEXT_PRIMARY),
                    );
                    ui.add_space(4.0);
                    ui.label(
                        RichText::new("Compact B2. pairing code:")
                            .size(12.0)
                            .color(TEXT_MUTED),
                    );
                    ui.add_space(4.0);

                    let mut code_display = pairing_code.unwrap_or("").to_string();
                    ui.add(
                        egui::TextEdit::multiline(&mut code_display)
                            .desired_rows(4)
                            .desired_width(ui.available_width())
                            .font(egui::TextStyle::Monospace)
                            .interactive(false),
                    );

                    ui.add_space(8.0);
                    ui.label(
                        RichText::new("Optional passphrase (min 6 chars, leave blank for B2 + QR)")
                            .size(12.0)
                            .color(TEXT_MUTED),
                    );
                    ui.add(
                        egui::TextEdit::singleline(&mut self.pair_passphrase)
                            .password(true)
                            .hint_text("Leave blank for standard B2. + QR")
                            .desired_width(320.0)
                            .margin(Margin::symmetric(8, 6)),
                    );

                    ui.add_space(10.0);
                    ui.horizontal(|ui| {
                        if primary_button(ui, "Copy Code").clicked() {
                            if let Some(c) = pairing_code {
                                self.copy_text(c, "Copied pairing code to clipboard");
                            }
                        }
                        if success_button(ui, "Generate Fresh QR").clicked() {
                            let _ = self.cmd_tx.send(WorkerCmd::GeneratePairing {
                                rotate: false,
                                passphrase: self.pair_passphrase.clone(),
                            });
                        }
                        if danger_button(ui, "Rotate Password").clicked() {
                            let _ = self.cmd_tx.send(WorkerCmd::RotatePasswordOnly);
                        }
                    });
                });
            });
        });
    }

    fn render_connect_peer_tab(
        &mut self,
        ui: &mut egui::Ui,
        peer_status: Option<&PeerClientStatusResponse>,
        peer_preview: Option<&PeerPreviewResponse>,
    ) {
        let state_str = peer_status.map(|p| p.state.as_str()).unwrap_or("idle");
        let is_connected = state_str == "connected";
        let pubkey = peer_status
            .and_then(|p| p.public_key_hex.as_deref())
            .unwrap_or("");

        // Card 1: THIS PC CLIENT PUBLIC KEY (ED25519)
        card_frame().show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new("THIS PC CLIENT PUBLIC KEY (ED25519)")
                        .size(12.0)
                        .strong()
                        .color(ACCENT_CYAN),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if danger_button(ui, "Reset Key").clicked() {
                        let _ = self.cmd_tx.send(WorkerCmd::PeerClientResetKey);
                    }
                    if slate_button(ui, "Copy Key").clicked() && !pubkey.is_empty() {
                        self.copy_text(pubkey, "Copied client public key");
                    }
                });
            });
            ui.add_space(6.0);
            let mut key_ro = if pubkey.is_empty() {
                "Loading client identity key...".to_string()
            } else {
                pubkey.to_string()
            };
            ui.add(
                egui::TextEdit::singleline(&mut key_ro)
                    .desired_width(f32::INFINITY)
                    .font(egui::TextStyle::Monospace)
                    .interactive(false)
                    .margin(Margin::symmetric(8, 6)),
            );
        });

        ui.add_space(12.0);

        // Card 2: CONNECT TO REMOTE PEER
        card_frame().show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new("CONNECT TO REMOTE PEER (WINDOWS / LINUX / ANDROID)")
                        .size(12.0)
                        .strong()
                        .color(ACCENT_CYAN),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if is_connected {
                        pill_live(ui, "Connected");
                    } else {
                        pill_idle(ui, state_str);
                    }
                });
            });
            ui.add_space(8.0);
            ui.label(
                RichText::new("B2.xxxx, BEAM1.xxxx, BEAM1E.xxxx, or .p2pbeam JSON")
                    .size(12.0)
                    .color(TEXT_MUTED),
            );
            ui.add(
                egui::TextEdit::multiline(&mut self.peer_pair_input)
                    .desired_rows(3)
                    .desired_width(f32::INFINITY)
                    .font(egui::TextStyle::Monospace)
                    .margin(Margin::symmetric(8, 6)),
            );

            ui.add_space(8.0);
            ui.horizontal(|ui| {
                ui.add(
                    egui::TextEdit::singleline(&mut self.peer_passphrase)
                        .password(true)
                        .hint_text("Passphrase (only for BEAM1E / .p2pbeam)")
                        .desired_width(280.0)
                        .margin(Margin::symmetric(8, 6)),
                );
                if slate_button(ui, "Load .p2pbeam File").clicked() {
                    let _ = self.cmd_tx.send(WorkerCmd::PickPeerFile);
                }
                if slate_button(ui, "Preview").clicked() {
                    let _ = self.cmd_tx.send(WorkerCmd::PeerClientPreview {
                        input: self.peer_pair_input.clone(),
                        passphrase: self.peer_passphrase.clone(),
                    });
                }
                if success_button(ui, "Connect").clicked() {
                    let _ = self.cmd_tx.send(WorkerCmd::PeerClientConnect {
                        input: self.peer_pair_input.clone(),
                        passphrase: self.peer_passphrase.clone(),
                    });
                }
            });

            if let Some(prev) = peer_preview {
                ui.add_space(8.0);
                inner_row_frame().show(ui, |ui| {
                    if let Some(err) = prev.error.as_deref() {
                        ui.label(RichText::new(err).color(COLOR_DANGER));
                    } else if prev.needs_passphrase {
                        ui.label(
                            RichText::new("Encrypted bundle detected - enter passphrase above.")
                                .color(COLOR_WARN),
                        );
                    } else {
                        let host = prev.host_name.as_deref().unwrap_or("Unnamed Peer");
                        let tr = prev.transport.as_deref().unwrap_or("hyperdht");
                        ui.label(
                            RichText::new(format!(
                                "Host: {host}   |   Transport: {tr}   |   Password: {}",
                                if prev.has_password { "yes" } else { "no" }
                            ))
                            .color(TEXT_PRIMARY),
                        );
                    }
                });
            }
        });

        ui.add_space(12.0);

        // Card 3: CONNECTED PEER TUNNELS
        card_frame().show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new("CONNECTED PEER TUNNELS")
                        .size(12.0)
                        .strong()
                        .color(ACCENT_EMERALD),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if danger_button_enabled(ui, "Disconnect", is_connected).clicked() {
                        let _ = self.cmd_tx.send(WorkerCmd::PeerClientDisconnect);
                    }
                });
            });
            ui.add_space(8.0);
            if let Some(ps) = peer_status {
                if let Some(err) = ps.last_error.as_deref() {
                    ui.label(RichText::new(err).size(12.0).color(COLOR_DANGER));
                    ui.add_space(6.0);
                }
                if ps.tunnels.is_empty() {
                    ui.label(
                        RichText::new("No active peer tunnel.")
                            .size(12.0)
                            .color(TEXT_MUTED),
                    );
                } else {
                    for t in &ps.tunnels {
                        inner_row_frame().show(ui, |ui| {
                            ui.horizontal(|ui| {
                                status_dot(
                                    ui,
                                    if t.listening { ACCENT_EMERALD } else { TEXT_MUTED },
                                    3.5,
                                );
                                ui.label(
                                    RichText::new(format!(
                                        "{} (127.0.0.1:{})",
                                        t.name, t.local_port
                                    ))
                                    .color(TEXT_PRIMARY),
                                );
                                let badge = match t.transport.as_deref() {
                                    Some("lan-direct") => "LAN Direct",
                                    Some("direct") => "DIRECT",
                                    _ => "RELAY",
                                };
                                pill_info(ui, badge);
                                let mounted = t.mount.as_ref().map(|m| m.mounted).unwrap_or(false);
                                if let Some(target) =
                                    t.mount.as_ref().and_then(|m| m.target.as_deref())
                                {
                                    if mounted {
                                        pill_live(ui, target);
                                    }
                                }
                                ui.with_layout(
                                    egui::Layout::right_to_left(egui::Align::Center),
                                    |ui| {
                                        if mounted {
                                            if danger_button(ui, "Unmount Air-Drive").clicked() {
                                                let _ = self.cmd_tx.send(
                                                    WorkerCmd::PeerClientUnmount {
                                                        local_port: Some(t.local_port),
                                                    },
                                                );
                                            }
                                        } else if success_button(ui, "Mount Air-Drive").clicked() {
                                            let _ =
                                                self.cmd_tx.send(WorkerCmd::PeerClientMount {
                                                    local_port: Some(t.local_port),
                                                });
                                        }
                                    },
                                );
                            });
                        });
                        ui.add_space(6.0);
                    }
                }
            } else {
                ui.label(
                    RichText::new("Loading peer client status...")
                        .size(12.0)
                        .color(TEXT_MUTED),
                );
            }
        });

        ui.add_space(12.0);

        // Card 4: PEER CLIENT LOGS
        card_frame().show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new("PEER CLIENT LOGS")
                        .size(12.0)
                        .strong()
                        .color(TEXT_PRIMARY),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if slate_button(ui, "Clear Logs").clicked() {
                        let _ = self.cmd_tx.send(WorkerCmd::PeerClientClearLogs);
                    }
                });
            });
            ui.add_space(8.0);
            Frame::new()
                .fill(BG_CARD.gamma_multiply(0.6))
                .stroke(Stroke::new(1.0, BORDER_SUBTLE))
                .corner_radius(CornerRadius::same(8))
                .inner_margin(Margin::same(10))
                .show(ui, |ui| {
                    ScrollArea::vertical()
                        .id_salt("peer_client_logs_scroll")
                        .max_height(150.0)
                        .show(ui, |ui| {
                            let peer_logs = peer_status.map(|p| p.logs.as_slice()).unwrap_or(&[]);
                            if peer_logs.is_empty() {
                                ui.label(
                                    RichText::new("No peer client logs yet.")
                                        .size(12.0)
                                        .color(TEXT_MUTED),
                                );
                            } else {
                                for line in peer_logs.iter().rev() {
                                    ui.label(
                                        RichText::new(line)
                                            .monospace()
                                            .size(11.5)
                                            .color(TEXT_MUTED),
                                    );
                                }
                            }
                        });
                });
        });
    }

    fn render_clients_security_tab(
        &mut self,
        ui: &mut egui::Ui,
        status: Option<&StatusResponse>,
        clients: Option<&ClientsResponse>,
    ) {
        let summary = clients
            .and_then(|c| c.summary.as_ref())
            .or_else(|| status.and_then(|s| s.clients_summary.as_ref()));
        let online_n = summary
            .map(|s| s.connected_clients)
            .unwrap_or_else(|| clients.map(|c| c.connected.len() as u64).unwrap_or(0));
        let trusted_n = summary
            .map(|s| s.trusted_count)
            .unwrap_or_else(|| status.map(|s| s.devices.len() as u64).unwrap_or(0));
        let blocked_n = summary.map(|s| s.blocked_count).unwrap_or(0);
        let traffic_txt = summary
            .map(|s| format!("{} / {}", format_bytes(s.total_in), format_bytes(s.total_out)))
            .unwrap_or_else(|| "0 B / 0 B".into());
        let uptime_txt = summary
            .map(|s| format!("Uptime {}", format_uptime(s.uptime_ms)))
            .unwrap_or_else(|| "Uptime -".into());

        // Card 1: SECURITY & LIVE TELEMETRY
        card_frame().show(ui, |ui| {
            ui.label(
                RichText::new("SECURITY & LIVE TELEMETRY")
                    .size(12.0)
                    .strong()
                    .color(ACCENT_CYAN),
            );
            ui.add_space(8.0);
            ui.columns(4, |cols| {
                stat_box(&mut cols[0], "Online Clients", &online_n.to_string(), "live sessions");
                stat_box(&mut cols[1], "Traffic (In / Out)", &traffic_txt, &uptime_txt);
                stat_box(&mut cols[2], "Trusted Devices", &trusted_n.to_string(), "registered");
                stat_box(&mut cols[3], "Blocked / Revoked", &blocked_n.to_string(), "denied keys");
            });

            ui.add_space(10.0);
            ui.separator();
            ui.add_space(8.0);

            ui.allocate_ui_with_layout(
                Vec2::new(ui.available_width(), 30.0),
                egui::Layout::left_to_right(egui::Align::Center),
                |ui| {
                    ui.label(RichText::new("Access Policy:").size(12.0).color(TEXT_MUTED));
                    egui::ComboBox::from_id_salt("sec_policy_combo")
                        .width(240.0)
                        .selected_text(if self.selected_policy == "approved-only" {
                            "Approved Devices Only"
                        } else {
                            "Password + Trusted (Default)"
                        })
                        .show_ui(ui, |ui| {
                            ui.selectable_value(
                                &mut self.selected_policy,
                                "password".to_string(),
                                "Password + Trusted (Default)",
                            );
                            ui.selectable_value(
                                &mut self.selected_policy,
                                "approved-only".to_string(),
                                "Approved Devices Only",
                            );
                        });
                    if primary_button(ui, "Apply Policy").clicked() {
                        let _ = self.cmd_tx.send(WorkerCmd::SetSecurityPolicy {
                            access_policy: self.selected_policy.clone(),
                            apply_now: true,
                        });
                    }
                    let restart_pending = clients
                        .and_then(|c| c.security.as_ref())
                        .or_else(|| status.and_then(|s| s.security.as_ref()))
                        .map(|s| s.restart_pending)
                        .unwrap_or(false);
                    if restart_pending {
                        pill_info(ui, "Restart pending");
                    }
                },
            );

            ui.add_space(8.0);
            ui.horizontal(|ui| {
                let hint = status
                    .and_then(|s| s.master_key_hint.as_deref())
                    .unwrap_or("-");
                ui.label(
                    RichText::new(format!("Master Key: {hint}"))
                        .size(12.0)
                        .monospace()
                        .color(TEXT_MUTED),
                );
                ui.checkbox(&mut self.clear_trusted_on_reset, "Clear trusted devices");
                if self.confirm_reset_master {
                    if danger_button(ui, "Confirm Reset").clicked() {
                        self.confirm_reset_master = false;
                        let _ = self.cmd_tx.send(WorkerCmd::ResetMasterKey {
                            clear_trusted: self.clear_trusted_on_reset,
                        });
                    }
                    if slate_button(ui, "Cancel").clicked() {
                        self.confirm_reset_master = false;
                    }
                } else if danger_button(ui, "Reset Master Key").clicked() {
                    self.confirm_reset_master = true;
                }
            });
        });

        ui.add_space(12.0);

        // Card 2: LIVE CONNECTED CLIENTS
        card_frame().show(ui, |ui| {
            let cap_opt = clients
                .and_then(|c| c.air_drive.as_ref())
                .and_then(|a| a.capabilities.as_ref());
            let airdrive_banner = cap_opt
                .map(|cap| {
                    if let Some(label) = cap.summary_label.as_deref() {
                        format!("Air-Drive: {label}")
                    } else if cap.unlimited || (cap.rclone_ready && cap.winfsp_installed) {
                        "Air-Drive: Unlimited (rclone + WinFsp)".to_string()
                    } else if cap.rclone_ready {
                        "Air-Drive: rclone ready (WinFsp missing)".to_string()
                    } else {
                        "Air-Drive: Standard (WebDAV)".to_string()
                    }
                })
                .unwrap_or_else(|| "Air-Drive: Checking...".to_string());
            let free_letters: Vec<String> = cap_opt
                .and_then(|c| c.drive_letters.as_ref())
                .map(|list| {
                    list.iter()
                        .filter(|d| d.free)
                        .map(|d| d.letter.clone())
                        .collect()
                })
                .unwrap_or_else(|| vec!["Z:".into(), "Y:".into(), "X:".into()]);
            let ctrl_ok = clients.map(|c| c.control_available).unwrap_or(false);

            ui.horizontal(|ui| {
                ui.label(
                    RichText::new("LIVE CONNECTED CLIENTS")
                        .size(12.0)
                        .strong()
                        .color(ACCENT_EMERALD),
                );
                pill_info(ui, &airdrive_banner);
                if ctrl_ok {
                    pill_live(ui, "Control Socket Live");
                }
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if slate_button(ui, "Refresh").clicked() {
                        let _ = self.cmd_tx.send(WorkerCmd::RefreshAll);
                    }
                });
            });
            ui.add_space(8.0);

            if let Some(c) = clients {
                if c.connected.is_empty() {
                    ui.label(
                        RichText::new("No clients currently connected.")
                            .size(12.0)
                            .color(TEXT_MUTED),
                    );
                } else {
                    for cli in &c.connected {
                        let name = if cli.label.is_empty() {
                            shorten_key(&cli.key, 10, 6)
                        } else {
                            cli.label.clone()
                        };
                        let ps = cli.peer_share.as_ref();
                        let mounted = ps.map(|p| p.mounted).unwrap_or(false);
                        let drive_target = ps.and_then(|p| p.mount_target.as_deref());
                        let is_editing = self.editing_label_key.as_deref() == Some(&cli.key);

                        inner_row_frame().show(ui, |ui| {
                            ui.horizontal(|ui| {
                                status_dot(ui, ACCENT_EMERALD, 3.5);
                                ui.label(RichText::new(&name).strong().color(TEXT_PRIMARY));
                                if cli.trusted {
                                    pill_live(ui, "trusted");
                                }
                                if let Some(p) = ps {
                                    if p.transport.as_deref() == Some("lan-direct") {
                                        let is_usb = p.usb_direct
                                            || p.lan_host
                                                .as_deref()
                                                .map(api::is_usb_host)
                                                .unwrap_or(false);
                                        if is_usb {
                                            let usb_txt = p
                                                .lan_host
                                                .as_deref()
                                                .map(|h| format!("USB Direct ({h})"))
                                                .unwrap_or_else(|| "USB Direct".into());
                                            pill_live(ui, &usb_txt);
                                        } else {
                                            let lan_txt = p
                                                .lan_host
                                                .as_deref()
                                                .map(|h| format!("LAN Direct ({h})"))
                                                .unwrap_or_else(|| "LAN Direct".into());
                                            pill_info(ui, &lan_txt);
                                        }
                                    } else if p.usb_direct {
                                        let usb_txt = p
                                            .lan_host
                                            .as_deref()
                                            .map(|h| format!("USB Direct ({h})"))
                                            .unwrap_or_else(|| "USB Direct".into());
                                        pill_live(ui, &usb_txt);
                                    } else if p.lan_available {
                                        pill_info(ui, "DIRECT");
                                    }
                                    if mounted {
                                        let d = drive_target.unwrap_or("Mounted");
                                        let mode = p.mount_mode.as_deref().unwrap_or("Network");
                                        pill_live(ui, &format!("{d} ({mode})"));
                                    }
                                    if let Some(sync) = p.mount_sync.as_ref() {
                                        let st = if sync.errored_files > 0 {
                                            format!("{} err", sync.errored_files)
                                        } else if sync.active_transfers + sync.pending_files > 0 {
                                            format!("Syncing {}", sync.active_transfers + sync.pending_files)
                                        } else {
                                            "Cache synced".into()
                                        };
                                        pill_idle(ui, &st);
                                    }
                                }
                            });
                            ui.horizontal(|ui| {
                                ui.label(
                                    RichText::new(format!(
                                        "{}   |   In {} / Out {}   |   Since {}",
                                        shorten_key(&cli.key, 10, 6),
                                        format_bytes(cli.bytes_in),
                                        format_bytes(cli.bytes_out),
                                        cli.connected_since.as_deref().unwrap_or("-")
                                    ))
                                    .size(11.0)
                                    .color(TEXT_MUTED),
                                );
                            });
                            if is_editing {
                                ui.horizontal(|ui| {
                                    ui.add(
                                        egui::TextEdit::singleline(&mut self.editing_label_text)
                                            .hint_text("Device label")
                                            .desired_width(200.0),
                                    );
                                    if primary_button(ui, "Save").clicked() {
                                        let _ = self.cmd_tx.send(WorkerCmd::ApproveDevice {
                                            key: cli.key.clone(),
                                            label: self.editing_label_text.trim().to_string(),
                                        });
                                        self.editing_label_key = None;
                                    }
                                    if slate_button(ui, "Cancel").clicked() {
                                        self.editing_label_key = None;
                                    }
                                });
                            }
                            ui.add_space(4.0);
                            ui.allocate_ui_with_layout(
                                Vec2::new(ui.available_width(), 30.0),
                                egui::Layout::left_to_right(egui::Align::Center),
                                |ui| {
                                    if slate_button(ui, "Web View").clicked() {
                                        let _ = self.cmd_tx.send(WorkerCmd::PeerWebOpen {
                                            key: cli.key.clone(),
                                        });
                                    }
                                    if mounted {
                                        let lbl = drive_target
                                            .map(|d| format!("Unmount {d}"))
                                            .unwrap_or_else(|| "Unmount".into());
                                        if danger_button(ui, &lbl).clicked() {
                                            let _ = self.cmd_tx.send(WorkerCmd::PeerUnmount {
                                                key: cli.key.clone(),
                                            });
                                        }
                                    } else if ps.is_some() {
                                        let sel_drive = self
                                            .mount_drive_selection
                                            .entry(cli.key.clone())
                                            .or_insert_with(|| "Auto".to_string());
                                        egui::ComboBox::from_id_salt(format!("drv_{}", cli.key))
                                            .width(72.0)
                                            .selected_text(sel_drive.as_str())
                                            .show_ui(ui, |ui| {
                                                ui.selectable_value(sel_drive, "Auto".to_string(), "Auto");
                                                for letter in &free_letters {
                                                    ui.selectable_value(
                                                        sel_drive,
                                                        letter.clone(),
                                                        letter.as_str(),
                                                    );
                                                }
                                            });
                                        let sel_mode = self
                                            .mount_mode_selection
                                            .entry(cli.key.clone())
                                            .or_insert_with(|| "network".to_string());
                                        egui::ComboBox::from_id_salt(format!("mode_{}", cli.key))
                                            .width(118.0)
                                            .selected_text(if sel_mode == "local" {
                                                "Local (Compat)"
                                            } else {
                                                "Network"
                                            })
                                            .show_ui(ui, |ui| {
                                                ui.selectable_value(
                                                    sel_mode,
                                                    "network".to_string(),
                                                    "Network",
                                                );
                                                ui.selectable_value(
                                                    sel_mode,
                                                    "local".to_string(),
                                                    "Local (Compat)",
                                                );
                                            });
                                        if success_button(ui, "Map Drive").clicked() {
                                            let target = if sel_drive == "Auto" {
                                                None
                                            } else {
                                                Some(sel_drive.clone())
                                            };
                                            let _ = self.cmd_tx.send(WorkerCmd::PeerMount {
                                                key: cli.key.clone(),
                                                target,
                                                mount_mode: sel_mode.clone(),
                                            });
                                        }
                                    }
                                    if slate_button(ui, "Copy Key").clicked() {
                                        self.copy_text(&cli.key, "Copied device key");
                                    }
                                    if slate_button(ui, "Edit Label").clicked() {
                                        self.editing_label_key = Some(cli.key.clone());
                                        self.editing_label_text = cli.label.clone();
                                    }
                                    if danger_button(ui, "Kick & Revoke").clicked() {
                                        let _ = self.cmd_tx.send(WorkerCmd::RevokeClient {
                                            key: cli.key.clone(),
                                        });
                                    }
                                },
                            );
                        });
                        ui.add_space(6.0);
                    }
                }
            }
        });

        ui.add_space(12.0);

        // Card 3: RECENT UNAPPROVED DEVICES
        card_frame().show(ui, |ui| {
            ui.label(
                RichText::new("RECENT UNAPPROVED DEVICES")
                    .size(12.0)
                    .strong()
                    .color(COLOR_WARN),
            );
            ui.add_space(8.0);
            let unapproved: Vec<&api::RecentClientEntry> = clients
                .map(|c| {
                    c.recent_clients
                        .iter()
                        .filter(|r| !r.trusted && !r.revoked && !r.locked)
                        .collect()
                })
                .unwrap_or_default();
            if unapproved.is_empty() {
                ui.label(
                    RichText::new("No recent unapproved devices.")
                        .size(12.0)
                        .color(TEXT_MUTED),
                );
            } else {
                for r in unapproved {
                    let name = if r.label.is_empty() {
                        shorten_key(&r.key, 10, 6)
                    } else {
                        r.label.clone()
                    };
                    inner_row_frame().show(ui, |ui| {
                        ui.horizontal(|ui| {
                            status_dot(ui, COLOR_WARN, 3.5);
                            ui.label(RichText::new(name).color(TEXT_PRIMARY));
                            ui.label(
                                RichText::new(format!(
                                    "{} · {} logins · targets: {}",
                                    r.last_seen_at.as_deref().unwrap_or("-"),
                                    r.success_count,
                                    if r.targets.is_empty() {
                                        "-".into()
                                    } else {
                                        r.targets.join(",")
                                    }
                                ))
                                .size(11.0)
                                .color(TEXT_MUTED),
                            );
                            ui.with_layout(
                                egui::Layout::right_to_left(egui::Align::Center),
                                |ui| {
                                    if danger_button(ui, "Revoke").clicked() {
                                        let _ = self.cmd_tx.send(WorkerCmd::RevokeDevice {
                                            key: r.key.clone(),
                                            ban: true,
                                        });
                                    }
                                    if success_button(ui, "Approve").clicked() {
                                        let _ = self.cmd_tx.send(WorkerCmd::ApproveDevice {
                                            key: r.key.clone(),
                                            label: r.label.clone(),
                                        });
                                    }
                                    if slate_button(ui, "Copy Key").clicked() {
                                        self.copy_text(&r.key, "Copied device key");
                                    }
                                },
                            );
                        });
                    });
                    ui.add_space(6.0);
                }
            }
        });

        ui.add_space(12.0);

        // Card 4: TRUSTED DEVICES
        card_frame().show(ui, |ui| {
            ui.label(
                RichText::new("TRUSTED DEVICES")
                    .size(12.0)
                    .strong()
                    .color(TEXT_PRIMARY),
            );
            ui.add_space(8.0);
            let devices = clients
                .map(|c| c.devices.as_slice())
                .or_else(|| status.map(|s| s.devices.as_slice()))
                .unwrap_or(&[]);
            if devices.is_empty() {
                ui.label(
                    RichText::new("No trusted devices registered yet.")
                        .size(12.0)
                        .color(TEXT_MUTED),
                );
            } else {
                for dev in devices {
                    let name = if dev.label.is_empty() {
                        shorten_key(&dev.key, 12, 8)
                    } else {
                        dev.label.clone()
                    };
                    inner_row_frame().show(ui, |ui| {
                        ui.horizontal(|ui| {
                            status_dot(
                                ui,
                                if dev.online {
                                    ACCENT_EMERALD
                                } else if dev.revoked {
                                    COLOR_DANGER
                                } else {
                                    TEXT_MUTED
                                },
                                3.5,
                            );
                            ui.label(RichText::new(name).color(TEXT_PRIMARY));
                            if dev.active {
                                pill_live(ui, "trusted");
                            }
                            if dev.online {
                                pill_info(ui, "Online");
                            } else if dev.revoked {
                                pill_danger(ui, "Revoked");
                            }
                            ui.label(
                                RichText::new(format!(
                                    "{} · {}",
                                    shorten_key(&dev.key, 10, 6),
                                    dev.last_seen_at.as_deref().unwrap_or("-")
                                ))
                                .size(11.0)
                                .color(TEXT_MUTED),
                            );
                            ui.with_layout(
                                egui::Layout::right_to_left(egui::Align::Center),
                                |ui| {
                                    if danger_button(ui, "Kick & Revoke").clicked() {
                                        let _ = self.cmd_tx.send(WorkerCmd::RevokeDevice {
                                            key: dev.key.clone(),
                                            ban: true,
                                        });
                                    }
                                    if slate_button(ui, "Remove").clicked() {
                                        let _ = self.cmd_tx.send(WorkerCmd::RevokeDevice {
                                            key: dev.key.clone(),
                                            ban: false,
                                        });
                                    }
                                    if slate_button(ui, "Copy Key").clicked() {
                                        self.copy_text(&dev.key, "Copied device key");
                                    }
                                },
                            );
                        });
                    });
                    ui.add_space(6.0);
                }
            }

            ui.add_space(6.0);
            let toggle_txt = if self.show_add_device {
                "- Hide manual add device"
            } else {
                "+ Add device manually by 64-hex key"
            };
            if slate_button(ui, toggle_txt).clicked() {
                self.show_add_device = !self.show_add_device;
            }
            if self.show_add_device {
                ui.add_space(6.0);
                inner_row_frame().show(ui, |ui| {
                    ui.horizontal(|ui| {
                        ui.add(
                            egui::TextEdit::singleline(&mut self.manual_device_key)
                                .hint_text("64-hex Ed25519 public key")
                                .desired_width(340.0),
                        );
                        ui.add(
                            egui::TextEdit::singleline(&mut self.manual_device_label)
                                .hint_text("Label (optional)")
                                .desired_width(180.0),
                        );
                        if success_button(ui, "Approve").clicked() {
                            let k = self.manual_device_key.trim().to_string();
                            let l = self.manual_device_label.trim().to_string();
                            if !k.is_empty() {
                                let _ = self
                                    .cmd_tx
                                    .send(WorkerCmd::ApproveDevice { key: k, label: l });
                                self.manual_device_key.clear();
                                self.manual_device_label.clear();
                            }
                        }
                    });
                });
            }
        });

        ui.add_space(12.0);

        // Card 5: BLOCKED & REVOKED CLIENTS
        let blocked = clients.map(|c| c.blocked.as_slice()).unwrap_or(&[]);
        card_frame().show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new("BLOCKED & REVOKED CLIENTS")
                        .size(12.0)
                        .strong()
                        .color(COLOR_DANGER),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if blocked.is_empty() {
                        pill_idle(ui, "0");
                    } else {
                        pill_danger(ui, &blocked.len().to_string());
                    }
                });
            });
            ui.add_space(8.0);
            if blocked.is_empty() {
                ui.label(
                    RichText::new("No blocked or revoked clients.")
                        .size(12.0)
                        .color(TEXT_MUTED),
                );
            } else {
                for b in blocked {
                    let name = if b.label.is_empty() {
                        shorten_key(&b.key, 12, 8)
                    } else {
                        b.label.clone()
                    };
                    inner_row_frame().show(ui, |ui| {
                        ui.horizontal(|ui| {
                            status_dot(ui, COLOR_DANGER, 3.5);
                            ui.label(RichText::new(name).color(TEXT_PRIMARY));
                            if b.revoked {
                                pill_danger(ui, "revoked");
                            } else if b.locked {
                                pill_info(ui, "locked");
                            }
                            if let Some(reason) = b.reason.as_deref() {
                                ui.label(RichText::new(reason).size(11.0).color(TEXT_MUTED));
                            }
                            if let Some(ts) = b.last_seen_at.as_deref() {
                                ui.label(RichText::new(ts).size(11.0).color(TEXT_MUTED));
                            }
                            ui.with_layout(
                                egui::Layout::right_to_left(egui::Align::Center),
                                |ui| {
                                    if success_button(ui, "Unblock").clicked() {
                                        let _ = self.cmd_tx.send(WorkerCmd::UnblockClient {
                                            key: b.key.clone(),
                                        });
                                    }
                                    if slate_button(ui, "Copy Key").clicked() {
                                        self.copy_text(&b.key, "Copied device key");
                                    }
                                },
                            );
                        });
                    });
                    ui.add_space(6.0);
                }
            }
        });

        ui.add_space(12.0);

        // Card 6: RAW AUDIT LOG (CLICK TO EXPAND)
        let history = clients.map(|c| c.history.as_slice()).unwrap_or(&[]);
        card_frame().show(ui, |ui| {
            ui.horizontal(|ui| {
                let arrow = if self.show_audit_log { "v" } else { ">" };
                if slate_button(
                    ui,
                    &format!("{arrow} RAW AUDIT LOG (CLICK TO EXPAND)"),
                )
                .clicked()
                {
                    self.show_audit_log = !self.show_audit_log;
                }
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    pill_idle(ui, &history.len().to_string());
                });
            });
            if self.show_audit_log {
                ui.add_space(8.0);
                Frame::new()
                    .fill(BG_CARD.gamma_multiply(0.6))
                    .stroke(Stroke::new(1.0, BORDER_SUBTLE))
                    .corner_radius(CornerRadius::same(8))
                    .inner_margin(Margin::same(10))
                    .show(ui, |ui| {
                        ScrollArea::vertical()
                            .id_salt("audit_history_scroll")
                            .max_height(220.0)
                            .show(ui, |ui| {
                                if history.is_empty() {
                                    ui.label(
                                        RichText::new("No audit entries yet.")
                                            .size(12.0)
                                            .color(TEXT_MUTED),
                                    );
                                } else {
                                    for h in history {
                                        let ts = h.ts.as_deref().unwrap_or("-");
                                        let who = if !h.label.is_empty() {
                                            h.label.clone()
                                        } else if let Some(k) = h.key.as_deref() {
                                            shorten_key(k, 8, 6)
                                        } else {
                                            "-".into()
                                        };
                                        let target = h.target.as_deref().unwrap_or("-");
                                        let reason = h.reason.as_deref().unwrap_or("");
                                        let line = if reason.is_empty() {
                                            format!("[{ts}] {} | {who} | target={target}", h.event)
                                        } else {
                                            format!(
                                                "[{ts}] {} | {who} | target={target} | {reason}",
                                                h.event
                                            )
                                        };
                                        ui.label(
                                            RichText::new(line)
                                                .monospace()
                                                .size(11.0)
                                                .color(TEXT_MUTED),
                                        );
                                    }
                                }
                            });
                    });
            }
        });
    }

    fn render_pc_audio_tab(&mut self, ui: &mut egui::Ui, status: Option<&StatusResponse>) {
        if self.audio_ip_options.is_empty() {
            let usb_hosts: Vec<String> = status
                .and_then(|s| s.usb_direct.as_ref())
                .map(|u| u.hosts.clone())
                .unwrap_or_default();
            self.audio_ip_options = audio_stream::detect_local_ipv4s(&usb_hosts);
            if let Some(first) = self.audio_ip_options.first() {
                self.audio_selected_ip = first.ip.clone();
            }
        }

        let audio_st = self.audio_mgr.status();
        let listen_url = if audio_st.running && !audio_st.token.is_empty() {
            format!(
                "http://{}:{}/?t={}",
                self.audio_selected_ip, audio_st.port, audio_st.token
            )
        } else {
            String::new()
        };

        if !listen_url.is_empty() && listen_url != self.audio_qr_url {
            if let Ok(img) = qr::qr_to_color_image(&listen_url) {
                self.audio_qr_texture = Some(ui.ctx().load_texture(
                    "pc_audio_qr",
                    img,
                    TextureOptions::NEAREST,
                ));
                self.audio_qr_url = listen_url.clone();
            }
        } else if listen_url.is_empty() && !self.audio_qr_url.is_empty() {
            self.audio_qr_texture = None;
            self.audio_qr_url.clear();
        }

        ui.columns(2, |cols| {
            // Left column: PC AUDIO STREAM
            cols[0].vertical(|ui| {
                card_frame().show(ui, |ui| {
                    ui.horizontal(|ui| {
                        ui.label(
                            RichText::new("PC AUDIO STREAM")
                                .size(12.0)
                                .strong()
                                .color(TEXT_PRIMARY),
                        );
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if audio_st.running {
                                pill_live(ui, "Streaming");
                                ui.add_space(6.0);
                                pill_live(ui, "P2P Ready (via p2pbeam tunnel)");
                            } else {
                                pill_idle(ui, "Stopped");
                            }
                        });
                    });
                    ui.add_space(10.0);

                    inner_row_frame().show(ui, |ui| {
                        ui.vertical(|ui| {
                            ui.label(
                                RichText::new(format!("Device: {}", audio_st.device_name))
                                    .size(12.0)
                                    .color(TEXT_PRIMARY),
                            );
                            ui.label(
                                RichText::new(format!(
                                    "{} Hz · {}ch PCM16 · {} listener(s) · {} kbps",
                                    audio_st.sample_rate,
                                    audio_st.channels,
                                    audio_st.listener_count,
                                    audio_st.kbps
                                ))
                                .size(11.5)
                                .color(TEXT_MUTED),
                            );
                        });
                    });

                    if let Some(err) = &audio_st.last_error {
                        ui.add_space(6.0);
                        ui.label(RichText::new(format!("Error: {err}")).size(11.5).color(COLOR_DANGER));
                    }

                    ui.add_space(10.0);
                    ui.label(RichText::new("Network Interface / IP").size(11.5).color(TEXT_MUTED));
                    let selected_label = self
                        .audio_ip_options
                        .iter()
                        .find(|o| o.ip == self.audio_selected_ip)
                        .map(|o| o.label.clone())
                        .unwrap_or_else(|| self.audio_selected_ip.clone());
                    egui::ComboBox::from_id_salt("pc_audio_ip_combo")
                        .selected_text(selected_label)
                        .width(ui.available_width())
                        .show_ui(ui, |ui| {
                            for opt in &self.audio_ip_options {
                                let label = if opt.is_usb {
                                    RichText::new(&opt.label).color(ACCENT_EMERALD).strong()
                                } else {
                                    RichText::new(&opt.label)
                                };
                                ui.selectable_value(
                                    &mut self.audio_selected_ip,
                                    opt.ip.clone(),
                                    label,
                                );
                            }
                        });

                    ui.add_space(8.0);
                    ui.horizontal(|ui| {
                        ui.label(RichText::new("Port").size(11.5).color(TEXT_MUTED));
                        ui.add(
                            egui::TextEdit::singleline(&mut self.audio_port_input)
                                .desired_width(90.0),
                        );
                        if slate_button(ui, "Refresh IPs").clicked() {
                            let usb_hosts: Vec<String> = status
                                .and_then(|s| s.usb_direct.as_ref())
                                .map(|u| u.hosts.clone())
                                .unwrap_or_default();
                            self.audio_ip_options = audio_stream::detect_local_ipv4s(&usb_hosts);
                            if !self
                                .audio_ip_options
                                .iter()
                                .any(|o| o.ip == self.audio_selected_ip)
                            {
                                if let Some(first) = self.audio_ip_options.first() {
                                    self.audio_selected_ip = first.ip.clone();
                                }
                            }
                        }
                    });

                    ui.add_space(12.0);
                    ui.horizontal(|ui| {
                        if success_button_enabled(ui, "Start PC Audio Stream", !audio_st.running)
                            .clicked()
                        {
                            match self.audio_port_input.trim().parse::<u16>() {
                                Ok(port) if port > 0 => match self.audio_mgr.start(port) {
                                    Ok(_) => {
                                        self.set_toast(
                                            format!("PC Audio Stream started on port {port}"),
                                            false,
                                        );
                                    }
                                    Err(e) => self.set_toast(e, true),
                                },
                                _ => self.set_toast("Invalid port (use 1-65535)", true),
                            }
                        }
                        if danger_button_enabled(ui, "Stop Stream", audio_st.running).clicked() {
                            self.audio_mgr.stop();
                            self.set_toast("PC Audio Stream stopped", false);
                        }
                    });

                    ui.add_space(10.0);
                    ui.label(
                        RichText::new(
                            "P2P Ready: Android app can listen directly via p2pbeam tunnel (4G/5G/Wi-Fi/USB, no QR needed). For Direct LAN or browser playback, scan the QR on the right.",
                        )
                        .size(11.0)
                        .color(TEXT_MUTED),
                    );
                });
            });

            // Right column: BROWSER LISTEN QR
            cols[1].vertical(|ui| {
                card_frame().show(ui, |ui| {
                    ui.label(
                        RichText::new("BROWSER LISTEN QR")
                            .size(12.0)
                            .strong()
                            .color(TEXT_PRIMARY),
                    );
                    ui.add_space(10.0);
                    if audio_st.running && !listen_url.is_empty() {
                        ui.vertical_centered(|ui| {
                            if let Some(tex) = &self.audio_qr_texture {
                                Frame::new()
                                    .fill(Color32::WHITE)
                                    .corner_radius(CornerRadius::same(10))
                                    .inner_margin(Margin::same(10))
                                    .show(ui, |ui| {
                                        ui.image((tex.id(), Vec2::new(220.0, 220.0)));
                                    });
                            }
                        });
                        ui.add_space(10.0);
                        let mut url_ro = listen_url.clone();
                        ui.add(
                            egui::TextEdit::singleline(&mut url_ro)
                                .font(egui::TextStyle::Monospace)
                                .desired_width(ui.available_width()),
                        );
                        ui.add_space(8.0);
                        ui.horizontal(|ui| {
                            if primary_button(ui, "Copy URL").clicked() {
                                self.copy_text(&listen_url, "Copied PC Audio URL");
                            }
                            if slate_button(ui, "Open in Browser").clicked() {
                                open_url_in_browser(&listen_url);
                            }
                        });
                    } else {
                        ui.label(
                            RichText::new(
                                "Start PC Audio Stream to generate a Browser Listen QR code.",
                            )
                            .size(12.0)
                            .color(TEXT_MUTED),
                        );
                    }
                });
            });
        });
    }

    fn collect_device_targets(&self) -> (Vec<String>, Vec<String>) {
        let guard = self.state.lock().unwrap();
        let active_kb = guard.keyboard_targets.clone();
        let mut names = active_kb.clone();
        if let Some(ref c) = guard.clients {
            for cli in &c.connected {
                let lbl = cli.label.trim();
                let name = if !lbl.is_empty() {
                    lbl.to_string()
                } else {
                    cli.key.chars().take(10).collect::<String>()
                };
                if !name.is_empty() && !names.iter().any(|n| n == &name) {
                    names.push(name);
                }
            }
        }
        (names, active_kb)
    }

    fn render_clipboard_tab(&mut self, ui: &mut egui::Ui, fs_running: bool) {
        let (device_targets, _) = self.collect_device_targets();
        let items: Vec<api::ClipboardItem> = self
            .state
            .lock()
            .unwrap()
            .clipboard
            .as_ref()
            .map(|c| c.items.iter().take(10).cloned().collect())
            .unwrap_or_default();

        card_frame().show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new("SEND NOTE / LINK TO PHONE")
                        .size(12.0)
                        .strong()
                        .color(ACCENT_CYAN),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if ui.button("Refresh").clicked() {
                        let _ = self.cmd_tx.send(WorkerCmd::FetchClipboard);
                    }
                    if danger_button_enabled(ui, "Clear All", fs_running && !items.is_empty()).clicked() {
                        self.clipboard_copied_feedback = None;
                        let _ = self.cmd_tx.send(WorkerCmd::ClearClipboard);
                    }
                });
            });
            ui.add_space(6.0);
            ui.horizontal(|ui| {
                ui.label(RichText::new("Target:").size(12.0).color(TEXT_MUTED));
                let sel_label = if self.clipboard_target.is_empty() {
                    "All Devices".to_string()
                } else {
                    self.clipboard_target.clone()
                };
                egui::ComboBox::from_id_salt("clipboard_target_combo")
                    .selected_text(sel_label)
                    .width(200.0)
                    .show_ui(ui, |ui| {
                        ui.selectable_value(&mut self.clipboard_target, String::new(), "All Devices");
                        for dev in &device_targets {
                            ui.selectable_value(&mut self.clipboard_target, dev.clone(), dev);
                        }
                    });
            });
            ui.add_space(8.0);
            ui.add(
                egui::TextEdit::multiline(&mut self.clipboard_draft)
                    .desired_rows(4)
                    .desired_width(f32::INFINITY)
                    .hint_text("Type or paste text / link to send to your phone..."),
            );
            ui.add_space(10.0);
            ui.horizontal(|ui| {
                if primary_button_enabled(ui, "Send to Phone", fs_running).clicked() {
                    let to_send = self.clipboard_draft.trim().to_string();
                    if !to_send.is_empty() {
                        let _ = self.cmd_tx.send(WorkerCmd::SendClipboard {
                            text: to_send,
                            target: self.clipboard_target.clone(),
                        });
                        self.clipboard_draft.clear();
                    }
                }
                if ui.add_enabled(fs_running, egui::Button::new("Paste & Send")).clicked() {
                    let cb_text = arboard::Clipboard::new()
                        .and_then(|mut cb| cb.get_text())
                        .unwrap_or_default()
                        .trim()
                        .to_string();
                    if !cb_text.is_empty() {
                        let _ = self.cmd_tx.send(WorkerCmd::SendClipboard {
                            text: cb_text,
                            target: self.clipboard_target.clone(),
                        });
                    } else {
                        set_worker_toast(&self.state, "Windows clipboard is empty", true);
                    }
                }
            });
        });

        ui.add_space(12.0);

        card_frame().show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new("RECENT CLIPBOARD HISTORY (LAST 10)")
                        .size(12.0)
                        .strong()
                        .color(ACCENT_CYAN),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    pill_info(ui, &format!("{}", items.len()));
                });
            });
            ui.add_space(8.0);
            if items.is_empty() {
                ui.label(
                    RichText::new("No synced clipboard items yet. Send a note from PC or phone to start.")
                        .size(12.0)
                        .color(TEXT_MUTED),
                );
            } else {
                let mut clear_feedback = false;
                for (idx, item) in items.iter().enumerate() {
                    let num = idx + 1;
                    let is_copied = match self.clipboard_copied_feedback {
                        Some((copied_idx, ts)) if copied_idx == idx => {
                            if ts.elapsed() < Duration::from_secs(2) {
                                ui.ctx().request_repaint_after(Duration::from_millis(250));
                                true
                            } else {
                                clear_feedback = true;
                                false
                            }
                        }
                        _ => false,
                    };
                    inner_row_frame().show(ui, |ui| {
                        ui.horizontal(|ui| {
                            pill_info(ui, &format!("#{num}"));
                            pill_live(ui, if item.sender.is_empty() { "peer" } else { &item.sender });
                            if !item.target.is_empty() {
                                pill_idle(ui, &format!("-> {}", item.target));
                            }
                            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                                let del_btn = egui::Button::new(
                                    RichText::new("X")
                                        .size(12.0)
                                        .strong()
                                        .color(COLOR_DANGER),
                                )
                                .fill(Color32::from_rgb(0x2A, 0x12, 0x15))
                                .stroke(Stroke::new(1.0, Color32::from_rgb(0x7F, 0x1D, 0x1D)))
                                .corner_radius(egui::CornerRadius::same(7))
                                .min_size(Vec2::new(30.0, 26.0));
                                if ui.add(del_btn).clicked() {
                                    self.clipboard_copied_feedback = None;
                                    let _ = self.cmd_tx.send(WorkerCmd::DeleteClipboardItem {
                                        id: item.id.clone(),
                                    });
                                }
                                let (btn_text, btn_fill, btn_stroke) = if is_copied {
                                    (
                                        "Copied!",
                                        ui_theme::BTN_SUCCESS,
                                        Stroke::new(1.0, ACCENT_EMERALD),
                                    )
                                } else {
                                    (
                                        "Copy",
                                        ui_theme::BTN_SLATE,
                                        Stroke::new(1.0, ACCENT_CYAN),
                                    )
                                };
                                let btn = egui::Button::new(
                                    RichText::new(btn_text)
                                        .size(12.0)
                                        .strong()
                                        .color(Color32::WHITE),
                                )
                                .fill(btn_fill)
                                .stroke(btn_stroke)
                                .corner_radius(egui::CornerRadius::same(7))
                                .min_size(Vec2::new(76.0, 26.0));
                                if ui.add(btn).clicked() {
                                    ui.ctx().copy_text(item.text.clone());
                                    if let Ok(mut cb) = arboard::Clipboard::new() {
                                        let _ = cb.set_text(item.text.clone());
                                    }
                                    self.clipboard_copied_feedback = Some((idx, Instant::now()));
                                    set_worker_toast(
                                        &self.state,
                                        format!("Copied #{num} to clipboard"),
                                        false,
                                    );
                                }
                            });
                        });
                        ui.add_space(4.0);
                        let preview = if item.text.chars().count() > 300 {
                            format!("{}...", item.text.chars().take(300).collect::<String>())
                        } else {
                            item.text.clone()
                        };
                        ui.label(RichText::new(preview).size(12.5).color(TEXT_PRIMARY));
                    });
                    ui.add_space(6.0);
                }
                if clear_feedback {
                    self.clipboard_copied_feedback = None;
                }
            }
        });
    }

    fn render_keyboard_tab(&mut self, ui: &mut egui::Ui, fs_running: bool) {
        let (device_targets, active_kb) = self.collect_device_targets();
        card_frame().show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new("REMOTE PC KEYBOARD -> PHONE")
                        .size(12.0)
                        .strong()
                        .color(ACCENT_CYAN),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if slate_button(ui, "Refresh").clicked() {
                        let _ = self.cmd_tx.send(WorkerCmd::RefreshAll);
                    }
                    ui.add_space(6.0);
                    if fs_running {
                        pill_live(ui, "Ready");
                    } else {
                        pill_idle(ui, "File Share Stopped");
                    }
                });
            });
            ui.add_space(8.0);
            if !active_kb.is_empty() {
                ui.horizontal_wrapped(|ui| {
                    ui.label(RichText::new("Ready Devices:").size(12.0).color(TEXT_MUTED));
                    for dev in &active_kb {
                        let selected = self.kb_target == *dev;
                        let bg = if selected {
                            Color32::from_rgba_unmultiplied(0x16, 0xA3, 0x4A, 90)
                        } else {
                            Color32::from_rgba_unmultiplied(0x16, 0xA3, 0x4A, 38)
                        };
                        let border = if selected {
                            Color32::from_rgb(0x4A, 0xDE, 0x80)
                        } else {
                            Color32::from_rgba_unmultiplied(0x22, 0xC5, 0x5E, 120)
                        };
                        let btn = egui::Button::new(
                            RichText::new(format!("{dev} · Ready"))
                                .size(11.5)
                                .strong()
                                .color(Color32::from_rgb(0x86, 0xEF, 0xAC)),
                        )
                        .fill(bg)
                        .stroke(Stroke::new(1.0, border))
                        .corner_radius(CornerRadius::same(12));
                        if ui.add(btn).clicked() {
                            self.kb_target = dev.clone();
                        }
                    }
                });
            } else {
                Frame::new()
                    .fill(Color32::from_rgba_unmultiplied(0xF5, 0x9E, 0x0B, 28))
                    .stroke(Stroke::new(
                        1.0,
                        Color32::from_rgba_unmultiplied(0xF5, 0x9E, 0x0B, 110),
                    ))
                    .corner_radius(CornerRadius::same(8))
                    .inner_margin(Margin::symmetric(10, 6))
                    .show(ui, |ui| {
                        ui.label(
                            RichText::new(
                                "No phone has Remote Keyboard turned ON yet. Open p2pbeam -> tap ⌨️ Type -> turn ON & switch keyboard.",
                            )
                            .size(11.5)
                            .color(Color32::from_rgb(0xFC, 0xD3, 0x4D)),
                        );
                    });
            }
            ui.add_space(8.0);
            ui.horizontal(|ui| {
                ui.label(RichText::new("Target Device:").size(12.0).color(TEXT_MUTED));
                let sel_text = if self.kb_target.is_empty() {
                    "All Active Phones".to_string()
                } else if active_kb.iter().any(|d| d == &self.kb_target) {
                    format!("{} (IME active)", self.kb_target)
                } else {
                    self.kb_target.clone()
                };
                egui::ComboBox::from_id_salt("kb_target_combo")
                    .selected_text(sel_text)
                    .width(220.0)
                    .show_ui(ui, |ui| {
                        ui.selectable_value(&mut self.kb_target, String::new(), "All Active Phones");
                        for dev in &device_targets {
                            let label = if active_kb.iter().any(|d| d == dev) {
                                format!("{dev} (IME active)")
                            } else {
                                dev.clone()
                            };
                            ui.selectable_value(&mut self.kb_target, dev.clone(), label);
                        }
                    });
                ui.add_space(12.0);
                ui.checkbox(&mut self.kb_live_mode, "Live Keystroke Mode");
                ui.add_space(12.0);
                ui.checkbox(&mut self.kb_press_enter_on_send, "Ctrl+Enter = Send");
            });
            ui.add_space(8.0);

            let kb_edit_id = egui::Id::new("kb_input_edit");
            let has_focus = ui.memory(|m| m.has_focus(kb_edit_id));
            let ctrl_enter = fs_running
                && has_focus
                && ui.input_mut(|i| i.consume_key(egui::Modifiers::CTRL, egui::Key::Enter));
            let live_shift_enter = fs_running
                && has_focus
                && self.kb_live_mode
                && ui.input_mut(|i| i.consume_key(egui::Modifiers::SHIFT, egui::Key::Enter));
            let live_enter = fs_running
                && has_focus
                && self.kb_live_mode
                && !ctrl_enter
                && !live_shift_enter
                && ui.input_mut(|i| i.consume_key(egui::Modifiers::NONE, egui::Key::Enter));

            let input_resp = ui.add(
                egui::TextEdit::multiline(&mut self.kb_input)
                    .id(kb_edit_id)
                    .desired_rows(4)
                    .desired_width(f32::INFINITY)
                    .hint_text(if self.kb_live_mode {
                        "Type here to stream characters live to your phone..."
                    } else {
                        "Compose Thai/English text here, then press Ctrl+Enter or click Send..."
                    }),
            );

            if ctrl_enter {
                if !self.kb_input.is_empty() {
                    let text_out = self.kb_input.clone();
                    self.kb_last_sent = text_out.clone();
                    self.kb_input.clear();
                    let _ = self.cmd_tx.send(WorkerCmd::SendKeyboardText {
                        text: text_out,
                        press_enter: false,
                        target: self.kb_target.clone(),
                    });
                }
                if self.kb_press_enter_on_send {
                    let _ = self.cmd_tx.send(WorkerCmd::SendKeyboardKey {
                        key: "send".to_string(),
                        target: self.kb_target.clone(),
                    });
                }
            } else if self.kb_live_mode && fs_running {
                if live_shift_enter {
                    let _ = self.cmd_tx.send(WorkerCmd::SendKeyboardKey {
                        key: "newline".to_string(),
                        target: self.kb_target.clone(),
                    });
                } else if live_enter {
                    let _ = self.cmd_tx.send(WorkerCmd::SendKeyboardKey {
                        key: "enter".to_string(),
                        target: self.kb_target.clone(),
                    });
                } else if !self.kb_input.is_empty() {
                    let text_out = self.kb_input.clone();
                    self.kb_input.clear();
                    self.kb_last_sent = text_out.clone();
                    let _ = self.cmd_tx.send(WorkerCmd::SendKeyboardText {
                        text: text_out,
                        press_enter: false,
                        target: self.kb_target.clone(),
                    });
                } else if input_resp.has_focus()
                    && ui.input(|i| i.key_pressed(egui::Key::Backspace))
                {
                    let _ = self.cmd_tx.send(WorkerCmd::SendKeyboardKey {
                        key: "backspace".to_string(),
                        target: self.kb_target.clone(),
                    });
                }
            }

            ui.add_space(10.0);
            ui.horizontal(|ui| {
                let can_send = fs_running && !self.kb_input.is_empty();
                if primary_button_enabled(ui, "Send Text", can_send).clicked() {
                    let text_out = self.kb_input.clone();
                    self.kb_last_sent = text_out.clone();
                    self.kb_input.clear();
                    let _ = self.cmd_tx.send(WorkerCmd::SendKeyboardText {
                        text: text_out,
                        press_enter: false,
                        target: self.kb_target.clone(),
                    });
                }
                if success_button_enabled(ui, "Send + Enter", can_send).clicked() {
                    let text_out = self.kb_input.clone();
                    self.kb_last_sent = text_out.clone();
                    self.kb_input.clear();
                    let _ = self.cmd_tx.send(WorkerCmd::SendKeyboardText {
                        text: text_out,
                        press_enter: false,
                        target: self.kb_target.clone(),
                    });
                    let _ = self.cmd_tx.send(WorkerCmd::SendKeyboardKey {
                        key: "send".to_string(),
                        target: self.kb_target.clone(),
                    });
                }
                if slate_button_enabled(ui, "Paste PC Clipboard", fs_running).clicked() {
                    let cb_text = arboard::Clipboard::new()
                        .and_then(|mut cb| cb.get_text())
                        .unwrap_or_default();
                    if !cb_text.is_empty() {
                        self.kb_last_sent = cb_text.clone();
                        let _ = self.cmd_tx.send(WorkerCmd::SendKeyboardText {
                            text: cb_text,
                            press_enter: false,
                            target: self.kb_target.clone(),
                        });
                    } else {
                        set_worker_toast(&self.state, "Windows clipboard is empty", true);
                    }
                }
            });

            ui.add_space(10.0);
            ui.horizontal(|ui| {
                ui.label(RichText::new("Quick Keys:").size(12.0).color(TEXT_MUTED));
                if success_button_enabled(ui, "Send (Ctrl+Enter)", fs_running).clicked() {
                    if !self.kb_input.is_empty() {
                        let text_out = self.kb_input.clone();
                        self.kb_last_sent = text_out.clone();
                        self.kb_input.clear();
                        let _ = self.cmd_tx.send(WorkerCmd::SendKeyboardText {
                            text: text_out,
                            press_enter: false,
                            target: self.kb_target.clone(),
                        });
                    }
                    let _ = self.cmd_tx.send(WorkerCmd::SendKeyboardKey {
                        key: "send".to_string(),
                        target: self.kb_target.clone(),
                    });
                }
                for (label, key_name) in [
                    ("Enter", "enter"),
                    ("Newline", "newline"),
                    ("Backspace", "backspace"),
                    ("Tab", "tab"),
                    ("Clear Field", "clear"),
                ] {
                    if slate_button_enabled(ui, label, fs_running).clicked() {
                        let _ = self.cmd_tx.send(WorkerCmd::SendKeyboardKey {
                            key: key_name.to_string(),
                            target: self.kb_target.clone(),
                        });
                    }
                }
            });

            if !self.kb_last_sent.is_empty() {
                ui.add_space(8.0);
                let prev = if self.kb_last_sent.chars().count() > 80 {
                    format!("{}...", self.kb_last_sent.chars().take(80).collect::<String>())
                } else {
                    self.kb_last_sent.clone()
                };
                ui.label(
                    RichText::new(format!("Last sent: {prev}"))
                        .size(11.5)
                        .color(TEXT_MUTED),
                );
            }
        });

        ui.add_space(12.0);
        card_frame().show(ui, |ui| {
            ui.label(
                RichText::new("HOW TO USE ON ANDROID")
                    .size(12.0)
                    .strong()
                    .color(ACCENT_CYAN),
            );
            ui.add_space(6.0);
            ui.label(
                RichText::new(
                    "1. On phone: p2pbeam Settings -> Remote PC Keyboard -> Enable 'p2pbeam Remote Keyboard'\n\
                     2. Open any app (LINE, Browser, Facebook) and switch keyboard to 'p2pbeam Remote Keyboard'\n\
                     3. Type Thai/English here and click Send or press Ctrl+Enter\n\
                     4. Chat apps (LINE): Press Ctrl+Enter or click Send. In LINE Settings -> Chats, turn ON \"Enter key sends\" for instant Send.",
                )
                .size(12.0)
                .color(TEXT_MUTED),
            );
        });
    }

    fn render_logs_tab(&mut self, ui: &mut egui::Ui, logs: Option<&LogsResponse>) {
        card_frame().show(ui, |ui| {
            ui.horizontal(|ui| {
                let gate_btn = if !self.show_persisted_logs {
                    primary_button(ui, "Gate Logs")
                } else {
                    slate_button(ui, "Gate Logs")
                };
                if gate_btn.clicked() {
                    self.show_persisted_logs = false;
                }
                let pers_btn = if self.show_persisted_logs {
                    primary_button(ui, "Persisted Logs")
                } else {
                    slate_button(ui, "Persisted Logs")
                };
                if pers_btn.clicked() {
                    self.show_persisted_logs = true;
                }
                if slate_button(ui, "Refresh").clicked() {
                    let _ = self.cmd_tx.send(WorkerCmd::FetchLogs);
                }
                if slate_button(ui, "Copy Logs").clicked() {
                    if let Some(l) = logs {
                        let lines = if self.show_persisted_logs {
                            &l.persisted
                        } else {
                            &l.gate
                        };
                        self.copy_text(&lines.join("\n"), "Copied logs to clipboard");
                    }
                }
            });

            ui.add_space(10.0);
            Frame::new()
                .fill(BG_CARD.gamma_multiply(0.6))
                .stroke(Stroke::new(1.0, BORDER_SUBTLE))
                .corner_radius(CornerRadius::same(8))
                .inner_margin(Margin::same(10))
                .show(ui, |ui| {
                    ScrollArea::vertical()
                        .id_salt("full_logs_scroll")
                        .max_height(500.0)
                        .show(ui, |ui| {
                            if let Some(l) = logs {
                                let lines = if self.show_persisted_logs {
                                    &l.persisted
                                } else {
                                    &l.gate
                                };
                                if lines.is_empty() {
                                    ui.label(
                                        RichText::new("No log entries yet.")
                                            .size(12.0)
                                            .color(TEXT_MUTED),
                                    );
                                } else {
                                    for line in lines.iter().rev() {
                                        ui.label(
                                            RichText::new(line)
                                                .monospace()
                                                .size(11.5)
                                                .color(TEXT_MUTED),
                                        );
                                    }
                                }
                            } else {
                                ui.label(
                                    RichText::new("Loading logs...")
                                        .size(12.0)
                                        .color(TEXT_MUTED),
                                );
                            }
                        });
                });
        });
    }
}

fn stat_box(ui: &mut egui::Ui, label: &str, value: &str, sub: &str) {
    inner_row_frame().show(ui, |ui| {
        ui.set_min_width(ui.available_width());
        ui.vertical(|ui| {
            ui.label(RichText::new(label).size(11.0).color(TEXT_MUTED));
            ui.label(RichText::new(value).size(16.0).strong().color(TEXT_PRIMARY));
            ui.label(RichText::new(sub).size(10.5).color(TEXT_MUTED));
        });
    });
}

fn readiness_row(ui: &mut egui::Ui, title: &str, subtitle: &str, ready: bool) {
    inner_row_frame().show(ui, |ui| {
        ui.horizontal(|ui| {
            status_dot(ui, if ready { ACCENT_EMERALD } else { TEXT_MUTED }, 4.0);
            ui.vertical(|ui| {
                ui.label(RichText::new(title).size(12.5).strong().color(TEXT_PRIMARY));
                ui.label(RichText::new(subtitle).size(11.0).color(TEXT_MUTED));
            });
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if ready {
                    pill_live(ui, "Ready");
                } else {
                    pill_idle(ui, "Idle");
                }
            });
        });
    });
}

fn main() -> eframe::Result<()> {
    let start_in_tray = parse_start_in_tray(std::env::args().skip(1));

    #[cfg(windows)]
    let _single_instance = match win32_show::SingleInstanceGuard::acquire(
        r"Local\p2pbeam_desktop_singleton",
    ) {
        Some(guard) => guard,
        None => {
            if !start_in_tray {
                win32_show::restore_main_window(MAIN_WINDOW_TITLE);
            }
            return Ok(());
        }
    };

    let icon_rgba = tray::build_tray_icon_rgba(true, false);
    let options = eframe::NativeOptions {
        viewport: ViewportBuilder::default()
            .with_inner_size([1040.0, 720.0])
            .with_min_inner_size([860.0, 640.0])
            .with_title(MAIN_WINDOW_TITLE)
            .with_visible(!start_in_tray)
            .with_icon(IconData {
                rgba: icon_rgba,
                width: 32,
                height: 32,
            }),
        ..Default::default()
    };

    eframe::run_native(
        MAIN_WINDOW_TITLE,
        options,
        Box::new(|cc| Ok(Box::new(DesktopApp::new(cc)))),
    )
}
