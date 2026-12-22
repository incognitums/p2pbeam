use base64::engine::general_purpose::STANDARD as BASE64_STD;
use base64::Engine;
use sha1::{Digest, Sha1};
use std::collections::hash_map::RandomState;
use std::collections::VecDeque;
use std::hash::{BuildHasher, Hasher};
use std::io::{BufRead, BufReader, Write};
use std::net::{TcpListener, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

#[cfg(windows)]
use std::os::windows::process::CommandExt;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

const WS_GUID: &str = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
const DEFAULT_AUDIO_PORT: u16 = 18896;
const MAX_CLIENT_QUEUE_FRAMES: usize = 6;
static TOKEN_COUNTER: AtomicU64 = AtomicU64::new(1);

#[derive(Debug, Clone)]
pub struct IpOption {
    pub ip: String,
    pub label: String,
    pub is_usb: bool,
}

#[derive(Debug, Clone)]
pub struct AudioStreamStatus {
    pub running: bool,
    pub port: u16,
    pub token: String,
    pub sample_rate: u32,
    pub channels: u16,
    pub listener_count: usize,
    pub kbps: u32,
    pub device_name: String,
    pub last_error: Option<String>,
}

impl Default for AudioStreamStatus {
    fn default() -> Self {
        Self {
            running: false,
            port: DEFAULT_AUDIO_PORT,
            token: String::new(),
            sample_rate: 48000,
            channels: 2,
            listener_count: 0,
            kbps: 0,
            device_name: "Default Render Device (Loopback)".to_string(),
            last_error: None,
        }
    }
}

struct Broadcaster {
    clients: Mutex<Vec<Arc<ClientQueue>>>,
}

struct ClientQueue {
    frames: Mutex<VecDeque<Arc<Vec<u8>>>>,
    closed: AtomicBool,
}

impl Broadcaster {
    fn new() -> Self {
        Self {
            clients: Mutex::new(Vec::new()),
        }
    }

    fn subscribe(&self) -> Arc<ClientQueue> {
        let q = Arc::new(ClientQueue {
            frames: Mutex::new(VecDeque::with_capacity(MAX_CLIENT_QUEUE_FRAMES + 1)),
            closed: AtomicBool::new(false),
        });
        self.clients.lock().unwrap().push(Arc::clone(&q));
        q
    }

    fn unsubscribe(&self, target: &Arc<ClientQueue>) {
        target.closed.store(true, Ordering::Relaxed);
        let mut clients = self.clients.lock().unwrap();
        clients.retain(|c| !Arc::ptr_eq(c, target));
    }

    fn broadcast(&self, frame: Arc<Vec<u8>>) {
        let mut clients = self.clients.lock().unwrap();
        clients.retain(|c| !c.closed.load(Ordering::Relaxed));
        for c in clients.iter() {
            let mut q = c.frames.lock().unwrap();
            while q.len() >= MAX_CLIENT_QUEUE_FRAMES {
                q.pop_front();
            }
            q.push_back(Arc::clone(&frame));
        }
    }

    fn close_all(&self) {
        let mut clients = self.clients.lock().unwrap();
        for c in clients.iter() {
            c.closed.store(true, Ordering::Relaxed);
        }
        clients.clear();
    }
}

pub struct AudioStreamManager {
    stop_flag: Arc<AtomicBool>,
    running: Arc<AtomicBool>,
    status: Arc<Mutex<AudioStreamStatus>>,
    listener_count: Arc<AtomicUsize>,
    broadcaster: Arc<Broadcaster>,
}

impl Default for AudioStreamManager {
    fn default() -> Self {
        Self::new()
    }
}

impl AudioStreamManager {
    pub fn new() -> Self {
        Self {
            stop_flag: Arc::new(AtomicBool::new(true)),
            running: Arc::new(AtomicBool::new(false)),
            status: Arc::new(Mutex::new(AudioStreamStatus::default())),
            listener_count: Arc::new(AtomicUsize::new(0)),
            broadcaster: Arc::new(Broadcaster::new()),
        }
    }

    pub fn status(&self) -> AudioStreamStatus {
        let mut s = self.status.lock().unwrap().clone();
        s.running = self.running.load(Ordering::Relaxed);
        s.listener_count = self.listener_count.load(Ordering::Relaxed);
        s
    }

    pub fn is_running(&self) -> bool {
        self.running.load(Ordering::Relaxed)
    }

    pub fn start(&self, port: u16) -> Result<AudioStreamStatus, String> {
        if self.running.load(Ordering::Relaxed) {
            return Ok(self.status());
        }
        if port == 0 {
            return Err("Port must be between 1 and 65535".to_string());
        }

        let listener = TcpListener::bind(("0.0.0.0", port))
            .map_err(|e| format!("Failed to bind 0.0.0.0:{port}: {e}"))?;
        listener
            .set_nonblocking(true)
            .map_err(|e| format!("Failed to configure listener: {e}"))?;

        let token = generate_session_token();
        let stop_flag = Arc::new(AtomicBool::new(false));
        let mut guard = self.status.lock().unwrap();
        guard.running = true;
        guard.port = port;
        guard.token = token.clone();
        guard.kbps = 0;
        guard.listener_count = 0;
        guard.last_error = None;
        let initial = guard.clone();
        drop(guard);

        write_runtime_file(&initial);

        // Replace stop flag cleanly for this session
        self.stop_flag.store(true, Ordering::Relaxed);
        let session_stop = stop_flag;
        self.stop_flag.store(false, Ordering::Relaxed);
        self.running.store(true, Ordering::Relaxed);
        self.listener_count.store(0, Ordering::Relaxed);

        let shared_stop = Arc::clone(&self.stop_flag);
        let shared_running = Arc::clone(&self.running);
        let shared_status = Arc::clone(&self.status);
        let shared_listeners = Arc::clone(&self.listener_count);
        let shared_bc = Arc::clone(&self.broadcaster);

        // HTTP + WS accept loop thread
        let srv_stop = Arc::clone(&shared_stop);
        let srv_status = Arc::clone(&shared_status);
        let srv_listeners = Arc::clone(&shared_listeners);
        let srv_bc = Arc::clone(&shared_bc);
        let srv_token = token.clone();
        thread::spawn(move || {
            while !srv_stop.load(Ordering::Relaxed) && !session_stop.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((stream, _addr)) => {
                        let c_stop = Arc::clone(&srv_stop);
                        let c_status = Arc::clone(&srv_status);
                        let c_listeners = Arc::clone(&srv_listeners);
                        let c_bc = Arc::clone(&srv_bc);
                        let c_token = srv_token.clone();
                        thread::spawn(move || {
                            handle_connection(
                                stream,
                                &c_token,
                                c_stop,
                                c_status,
                                c_listeners,
                                c_bc,
                            );
                        });
                    }
                    Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(25));
                    }
                    Err(_) => {
                        thread::sleep(Duration::from_millis(50));
                    }
                }
            }
            srv_bc.close_all();
        });

        // Audio capture thread
        let cap_stop = Arc::clone(&shared_stop);
        let cap_running = Arc::clone(&shared_running);
        let cap_status = Arc::clone(&shared_status);
        let cap_bc = Arc::clone(&shared_bc);
        thread::spawn(move || {
            capture_loop(cap_stop, cap_status, cap_bc);
            cap_running.store(false, Ordering::Relaxed);
        });

        Ok(initial)
    }

    pub fn stop(&self) {
        self.stop_flag.store(true, Ordering::Relaxed);
        self.running.store(false, Ordering::Relaxed);
        self.broadcaster.close_all();
        self.listener_count.store(0, Ordering::Relaxed);
        let mut guard = self.status.lock().unwrap();
        guard.running = false;
        guard.kbps = 0;
        guard.listener_count = 0;
        drop(guard);
        remove_runtime_file();
    }
}

pub fn runtime_json_path() -> Option<std::path::PathBuf> {
    Some(crate::api::state_dir_path()?.join("pc-audio.runtime.json"))
}

fn escape_json_str(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        match ch {
            '\\' => out.push_str("\\\\"),
            '"' => out.push_str("\\\""),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out
}

pub fn write_runtime_file(status: &AudioStreamStatus) {
    let Some(path) = runtime_json_path() else {
        return;
    };
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let json = format!(
        "{{\"port\":{},\"token\":\"{}\",\"sampleRate\":{},\"channels\":{},\"deviceName\":\"{}\"}}",
        status.port,
        escape_json_str(&status.token),
        status.sample_rate,
        status.channels,
        escape_json_str(&status.device_name),
    );
    let tmp = path.with_extension("json.tmp");
    if std::fs::write(&tmp, json.as_bytes()).is_ok() {
        if std::fs::rename(&tmp, &path).is_err() {
            let _ = std::fs::write(&path, json.as_bytes());
            let _ = std::fs::remove_file(&tmp);
        }
    } else {
        let _ = std::fs::write(&path, json.as_bytes());
    }
}

pub fn remove_runtime_file() {
    if let Some(path) = runtime_json_path() {
        let _ = std::fs::remove_file(path);
    }
}

pub fn is_cgnat_ipv4(ip: &str) -> bool {
    let mut parts = ip.split('.');
    let Some(a) = parts.next().and_then(|s| s.parse::<u8>().ok()) else {
        return false;
    };
    let Some(b) = parts.next().and_then(|s| s.parse::<u8>().ok()) else {
        return false;
    };
    a == 100 && (64..=127).contains(&b)
}

pub fn is_private_172_ipv4(ip: &str) -> bool {
    let mut parts = ip.split('.');
    let Some(a) = parts.next().and_then(|s| s.parse::<u8>().ok()) else {
        return false;
    };
    let Some(b) = parts.next().and_then(|s| s.parse::<u8>().ok()) else {
        return false;
    };
    a == 172 && (16..=31).contains(&b)
}

pub fn ip_sort_rank(ip: &str, is_usb: bool) -> u8 {
    if is_usb || ip.starts_with("192.168.42.") {
        0
    } else if ip.starts_with("192.168.") || ip.starts_with("10.") {
        1
    } else if is_private_172_ipv4(ip) {
        2
    } else if is_cgnat_ipv4(ip) {
        3
    } else {
        4
    }
}

pub fn generate_session_token() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let seq = TOKEN_COUNTER.fetch_add(1, Ordering::Relaxed);
    let pid = std::process::id();
    let rs = RandomState::new();
    let mut hasher = rs.build_hasher();
    hasher.write_u128(nanos);
    hasher.write_u64(seq);
    hasher.write_u32(pid);
    let h1 = hasher.finish();

    let mut sha = Sha1::new();
    sha.update(nanos.to_le_bytes());
    sha.update(seq.to_le_bytes());
    sha.update(pid.to_le_bytes());
    sha.update(h1.to_le_bytes());
    let digest = sha.finalize();
    // 12 bytes -> 24 hex characters (>= 16 hex chars required)
    digest[..12].iter().map(|b| format!("{b:02x}")).collect()
}

pub fn compute_ws_accept(sec_websocket_key: &str) -> String {
    let mut sha = Sha1::new();
    sha.update(sec_websocket_key.trim().as_bytes());
    sha.update(WS_GUID.as_bytes());
    BASE64_STD.encode(sha.finalize())
}

pub fn validate_query_token(path_and_query: &str, expected_token: &str) -> bool {
    if expected_token.is_empty() {
        return false;
    }
    let query = match path_and_query.split_once('?') {
        Some((_, q)) => q,
        None => return false,
    };
    for pair in query.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k == "t" {
                return constant_time_eq(v.as_bytes(), expected_token.as_bytes());
            }
        }
    }
    false
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

pub fn encode_ws_frame(opcode: u8, payload: &[u8]) -> Vec<u8> {
    let len = payload.len();
    let mut out = Vec::with_capacity(len + 10);
    out.push(0x80 | (opcode & 0x0F));
    if len < 126 {
        out.push(len as u8);
    } else if len <= 65535 {
        out.push(126);
        out.extend_from_slice(&(len as u16).to_be_bytes());
    } else {
        out.push(127);
        out.extend_from_slice(&(len as u64).to_be_bytes());
    }
    out.extend_from_slice(payload);
    out
}

fn send_http_response(stream: &mut TcpStream, status: &str, content_type: &str, body: &[u8]) {
    let header = format!(
        "HTTP/1.1 {status}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n",
        body.len()
    );
    let _ = stream.write_all(header.as_bytes());
    let _ = stream.write_all(body);
    let _ = stream.flush();
}

fn handle_connection(
    mut stream: TcpStream,
    expected_token: &str,
    stop_flag: Arc<AtomicBool>,
    status: Arc<Mutex<AudioStreamStatus>>,
    listener_count: Arc<AtomicUsize>,
    broadcaster: Arc<Broadcaster>,
) {
    let _ = stream.set_nonblocking(false);
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));

    let mut reader = match stream.try_clone() {
        Ok(c) => BufReader::new(c),
        Err(_) => return,
    };

    let mut request_line = String::new();
    if reader.read_line(&mut request_line).unwrap_or(0) == 0 {
        return;
    }
    let parts: Vec<&str> = request_line.split_whitespace().collect();
    if parts.len() < 2 {
        return;
    }
    let path_and_query = parts[1];
    let path_only = path_and_query.split('?').next().unwrap_or("/");

    let mut ws_key = String::new();
    let mut is_upgrade = false;
    loop {
        let mut line = String::new();
        match reader.read_line(&mut line) {
            Ok(0) | Err(_) => break,
            Ok(_) => {
                let trimmed = line.trim();
                if trimmed.is_empty() {
                    break;
                }
                if let Some((k, v)) = trimmed.split_once(':') {
                    if k.eq_ignore_ascii_case("sec-websocket-key") {
                        ws_key = v.trim().to_string();
                    } else if k.eq_ignore_ascii_case("upgrade")
                        && v.trim().eq_ignore_ascii_case("websocket")
                    {
                        is_upgrade = true;
                    }
                }
            }
        }
    }

    if !validate_query_token(path_and_query, expected_token) {
        send_http_response(
            &mut stream,
            "403 Forbidden",
            "text/plain; charset=utf-8",
            b"403 Forbidden: invalid or missing session token",
        );
        return;
    }

    if path_only == "/ws" && is_upgrade && !ws_key.is_empty() {
        let accept = compute_ws_accept(&ws_key);
        let handshake = format!(
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: {accept}\r\n\r\n"
        );
        if stream.write_all(handshake.as_bytes()).is_err() {
            return;
        }
        let _ = stream.set_nodelay(true);

        let (sr, ch) = {
            let s = status.lock().unwrap();
            (s.sample_rate, s.channels)
        };
        let header_json = format!(
            r#"{{"sampleRate":{sr},"channels":{ch},"format":"pcm16"}}"#
        );
        let text_frame = encode_ws_frame(0x01, header_json.as_bytes());
        if stream.write_all(&text_frame).is_err() {
            return;
        }

        let queue = broadcaster.subscribe();
        listener_count.fetch_add(1, Ordering::Relaxed);
        while !stop_flag.load(Ordering::Relaxed) && !queue.closed.load(Ordering::Relaxed) {
            let next = queue.frames.lock().unwrap().pop_front();
            match next {
                Some(pcm) => {
                    let frame = encode_ws_frame(0x02, &pcm);
                    if stream.write_all(&frame).is_err() {
                        break;
                    }
                }
                None => {
                    thread::sleep(Duration::from_millis(5));
                }
            }
        }
        let close_frame = encode_ws_frame(0x08, &[]);
        let _ = stream.write_all(&close_frame);
        let _ = stream.flush();
        broadcaster.unsubscribe(&queue);
        listener_count.fetch_sub(1, Ordering::Relaxed);
        return;
    }

    if path_only == "/" {
        let html = RECEIVER_HTML.as_bytes();
        send_http_response(&mut stream, "200 OK", "text/html; charset=utf-8", html);
        return;
    }

    send_http_response(
        &mut stream,
        "404 Not Found",
        "text/plain; charset=utf-8",
        b"Not Found",
    );
}

#[cfg(windows)]
fn capture_loop(
    stop_flag: Arc<AtomicBool>,
    status: Arc<Mutex<AudioStreamStatus>>,
    broadcaster: Arc<Broadcaster>,
) {
    use wasapi::{
        initialize_mta, Direction, SampleType, StreamMode, WaveFormat,
    };

    let _ = initialize_mta().ok();

    let device = match wasapi::get_default_device(&Direction::Render) {
        Ok(d) => d,
        Err(e) => {
            status.lock().unwrap().last_error = Some(format!("No default render device: {e}"));
            return;
        }
    };
    let dev_name = device
        .get_friendlyname()
        .unwrap_or_else(|_| "Windows Default Audio Output".to_string());

    let mut audio_client = match device.get_iaudioclient() {
        Ok(c) => c,
        Err(e) => {
            status.lock().unwrap().last_error = Some(format!("get_iaudioclient failed: {e}"));
            return;
        }
    };

    let mix_fmt = match audio_client.get_mixformat() {
        Ok(f) => f,
        Err(e) => {
            status.lock().unwrap().last_error = Some(format!("get_mixformat failed: {e}"));
            return;
        }
    };
    let sample_rate = mix_fmt.get_samplespersec();
    let channels = 2u16;
    let desired_fmt = WaveFormat::new(
        32,
        32,
        &SampleType::Float,
        sample_rate as usize,
        channels as usize,
        None,
    );
    let (_def_time, min_time) = audio_client.get_device_period().unwrap_or((100_000, 100_000));
    let stream_mode = StreamMode::EventsShared {
        autoconvert: true,
        buffer_duration_hns: min_time,
    };

    if let Err(e) = audio_client.initialize_client(
        &desired_fmt,
        &Direction::Capture,
        &stream_mode,
    ) {
        // Fallback: try mix format directly
        if let Err(e2) = audio_client.initialize_client(
            &mix_fmt,
            &Direction::Capture,
            &stream_mode,
        ) {
            status.lock().unwrap().last_error =
                Some(format!("WASAPI initialize failed: {e} / {e2}"));
            return;
        }
    }

    let h_event = match audio_client.set_get_eventhandle() {
        Ok(h) => h,
        Err(e) => {
            status.lock().unwrap().last_error = Some(format!("Event handle failed: {e}"));
            return;
        }
    };

    let capture_client = match audio_client.get_audiocaptureclient() {
        Ok(c) => c,
        Err(e) => {
            status.lock().unwrap().last_error = Some(format!("Capture client failed: {e}"));
            return;
        }
    };

    if let Err(e) = audio_client.start_stream() {
        status.lock().unwrap().last_error = Some(format!("start_stream failed: {e}"));
        return;
    }

    {
        let mut s = status.lock().unwrap();
        s.sample_rate = sample_rate;
        s.channels = channels;
        s.device_name = dev_name;
        s.last_error = None;
        write_runtime_file(&s);
    }

    // Target ~20ms PCM16 stereo frames
    let target_frames = ((sample_rate as usize) / 50).max(256);
    let target_bytes = target_frames * (channels as usize) * 2;
    let mut pcm_acc: Vec<u8> = Vec::with_capacity(target_bytes * 2);
    let mut raw_buf: VecDeque<u8> = VecDeque::new();
    let mut bytes_this_sec = 0usize;
    let mut last_rate_tick = Instant::now();

    while !stop_flag.load(Ordering::Relaxed) {
        let _ = h_event.wait_for_event(50);
        if stop_flag.load(Ordering::Relaxed) {
            break;
        }
        let next_len = match capture_client.get_next_packet_size() {
            Ok(Some(n)) => n,
            _ => 0,
        };
        if next_len > 0 {
            raw_buf.clear();
            if capture_client.read_from_device_to_deque(&mut raw_buf).is_ok() && !raw_buf.is_empty()
            {
                let (contiguous, tail) = raw_buf.as_slices();
                convert_f32_bytes_to_pcm16(contiguous, &mut pcm_acc);
                convert_f32_bytes_to_pcm16(tail, &mut pcm_acc);
                raw_buf.clear();

                while pcm_acc.len() >= target_bytes {
                    let chunk: Vec<u8> = pcm_acc.drain(..target_bytes).collect();
                    bytes_this_sec += chunk.len();
                    broadcaster.broadcast(Arc::new(chunk));
                }
            }
        }
        if last_rate_tick.elapsed() >= Duration::from_secs(1) {
            let elapsed = last_rate_tick.elapsed().as_secs_f64().max(0.1);
            let kbps = ((bytes_this_sec as f64 * 8.0) / 1000.0 / elapsed).round() as u32;
            bytes_this_sec = 0;
            last_rate_tick = Instant::now();
            status.lock().unwrap().kbps = kbps;
        }
    }

    let _ = audio_client.stop_stream();
    status.lock().unwrap().kbps = 0;
}

#[cfg(windows)]
fn convert_f32_bytes_to_pcm16(bytes: &[u8], out: &mut Vec<u8>) {
    for ch in bytes.chunks_exact(4) {
        let sample = f32::from_le_bytes([ch[0], ch[1], ch[2], ch[3]]);
        let clamped = sample.clamp(-1.0, 1.0);
        let pcm = (clamped * 32767.0).round() as i16;
        out.extend_from_slice(&pcm.to_le_bytes());
    }
}

#[cfg(not(windows))]
fn capture_loop(
    stop_flag: Arc<AtomicBool>,
    status: Arc<Mutex<AudioStreamStatus>>,
    _broadcaster: Arc<Broadcaster>,
) {
    status.lock().unwrap().last_error =
        Some("WASAPI loopback capture is only available on Windows".to_string());
    while !stop_flag.load(Ordering::Relaxed) {
        thread::sleep(Duration::from_millis(100));
    }
}

fn is_usb_desc_line(s: &str) -> bool {
    let low = s.to_ascii_lowercase();
    low.contains("remote ndis")
        || low.contains("usb ethernet")
        || low.contains("usb ncm")
        || low.contains("android")
        || low.contains("rndis")
        || low.contains("tether")
}

pub fn parse_windows_ipconfig_usb_ips(text: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut current_is_usb = false;
    let mut current_ips: Vec<String> = Vec::new();

    let flush = |is_usb: bool, ips: &mut Vec<String>, dest: &mut Vec<String>| {
        if is_usb {
            for ip in ips.drain(..) {
                if !dest.contains(&ip) {
                    dest.push(ip);
                }
            }
        } else {
            ips.clear();
        }
    };

    for raw_line in text.lines() {
        let trimmed = raw_line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let is_header = !raw_line.starts_with(char::is_whitespace) && raw_line.trim_end().ends_with(':');
        if is_header {
            flush(current_is_usb, &mut current_ips, &mut out);
            current_is_usb = is_usb_desc_line(trimmed);
            continue;
        }
        if (trimmed.to_ascii_lowercase().contains("description") || trimmed.contains("คำอธิบาย"))
            && is_usb_desc_line(trimmed)
        {
            current_is_usb = true;
        }
        if trimmed.to_ascii_lowercase().contains("ipv4") {
            if let Some((_, val)) = trimmed.split_once(':') {
                let ip = val
                    .split('(')
                    .next()
                    .unwrap_or("")
                    .trim()
                    .to_string();
                if ip.starts_with("192.168.")
                    || ip.starts_with("10.")
                    || ip.starts_with("172.")
                    || ip.starts_with("100.")
                {
                    current_ips.push(ip);
                }
            }
        }
    }
    flush(current_is_usb, &mut current_ips, &mut out);
    out
}

pub fn detect_local_ipv4s(usb_hosts: &[String]) -> Vec<IpOption> {
    let mut out: Vec<IpOption> = Vec::new();
    fn push_unique(out: &mut Vec<IpOption>, ip: String, label: String, is_usb: bool) {
        if ip.is_empty() || ip.starts_with("127.") || ip.starts_with("169.254.") {
            return;
        }
        if out.iter().any(|x| x.ip == ip) {
            return;
        }
        out.push(IpOption { ip, label, is_usb });
    }

    for h in usb_hosts {
        push_unique(&mut out, h.clone(), format!("USB Direct ({h})"), true);
    }

    #[cfg(windows)]
    {
        let mut cmd = std::process::Command::new("ipconfig");
        cmd.arg("/all");
        cmd.creation_flags(CREATE_NO_WINDOW);
        if let Ok(output) = cmd.output() {
            let text = String::from_utf8_lossy(&output.stdout);
            let win_usb_ips = parse_windows_ipconfig_usb_ips(&text);
            for line in text.lines() {
                if line.contains("IPv4") {
                    if let Some((_, val)) = line.split_once(':') {
                        let ip = val
                            .split('(')
                            .next()
                            .unwrap_or("")
                            .trim()
                            .to_string();
                        if ip.starts_with("192.168.")
                            || ip.starts_with("10.")
                            || ip.starts_with("172.")
                            || ip.starts_with("100.")
                        {
                            let is_usb =
                                ip.starts_with("192.168.42.") || win_usb_ips.contains(&ip);
                            let label = if is_usb {
                                format!("USB Direct ({ip})")
                            } else if is_cgnat_ipv4(&ip) {
                                format!("Tailscale / CGNAT ({ip})")
                            } else {
                                format!("LAN ({ip})")
                            };
                            push_unique(&mut out, ip, label, is_usb);
                        }
                    }
                }
            }
        }
    }

    if out.is_empty() {
        if let Ok(sock) = UdpSocket::bind("0.0.0.0:0") {
            let _ = sock.connect("8.8.8.8:80");
            if let Ok(addr) = sock.local_addr() {
                let ip = addr.ip().to_string();
                let is_usb = ip.starts_with("192.168.42.");
                push_unique(
                    &mut out,
                    ip.clone(),
                    if is_usb {
                        format!("USB Direct ({ip})")
                    } else {
                        format!("LAN ({ip})")
                    },
                    is_usb,
                );
            }
        }
    }

    out.sort_by_key(|x| ip_sort_rank(&x.ip, x.is_usb));
    if out.is_empty() {
        out.push(IpOption {
            ip: "127.0.0.1".to_string(),
            label: "Loopback (127.0.0.1)".to_string(),
            is_usb: false,
        });
    }
    out
}

const RECEIVER_HTML: &str = r#"<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<title>p2pbeam PC Audio</title>
<style>
  :root { color-scheme: dark; }
  * { box-sizing: border-box; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; }
  body { margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center;
         background: radial-gradient(circle at top, #13223b 0%, #0b1220 65%); color: #e2e8f0; padding: 16px; }
  .card { width: 100%; max-width: 420px; background: rgba(17,25,38,0.92); border: 1px solid #243247;
          border-radius: 18px; padding: 24px; box-shadow: 0 20px 50px rgba(0,0,0,0.45); }
  h1 { margin: 0 0 6px; font-size: 22px; color: #f8fafc; display: flex; align-items: center; justify-content: space-between; }
  .badge { font-size: 12px; font-weight: 600; padding: 4px 10px; border-radius: 999px; background: #1e293b; color: #94a3b8; }
  .badge.live { background: rgba(18,224,136,0.16); color: #12e088; border: 1px solid rgba(18,224,136,0.35); }
  .badge.warn { background: rgba(245,158,11,0.16); color: #fbbf24; border: 1px solid rgba(245,158,11,0.35); }
  .meta { font-size: 13px; color: #94a3b8; margin-bottom: 20px; }
  button.primary { width: 100%; border: 0; border-radius: 14px; padding: 18px; font-size: 18px; font-weight: 700;
                   color: #062116; background: linear-gradient(135deg, #38bdf8, #12e088); cursor: pointer; margin-bottom: 18px; }
  button.primary.stop { color: #fff; background: linear-gradient(135deg, #ef4444, #b91c1c); }
  .row { margin-bottom: 14px; }
  label { display: flex; justify-content: space-between; font-size: 13px; color: #cbd5e1; margin-bottom: 6px; }
  select, input[type=range] { width: 100%; }
  select { background: #0f172a; color: #e2e8f0; border: 1px solid #334155; border-radius: 10px; padding: 10px; font-size: 14px; }
  input[type=range] { accent-color: #12e088; }
  .foot { font-size: 12px; color: #64748b; text-align: center; margin-top: 8px; }
</style>
</head>
<body>
  <div class="card">
    <h1>p2pbeam PC Audio <span id="status" class="badge">Idle</span></h1>
    <div id="meta" class="meta">Tap to start live PCM16 stereo playback</div>
    <button id="toggleBtn" class="primary">▶ Tap to Listen</button>
    <div class="row">
      <label for="preset"><span>Buffer Preset</span><span id="presetLabel">Balanced (80ms)</span></label>
      <select id="preset">
        <option value="0.04">Low (40ms)</option>
        <option value="0.08" selected>Balanced (80ms)</option>
        <option value="0.16">Stable (160ms)</option>
      </select>
    </div>
    <div class="row">
      <label for="volume"><span>Volume</span><span id="volLabel">100%</span></label>
      <input id="volume" type="range" min="0" max="150" value="100">
    </div>
    <div class="foot">100% Offline WebAudio · No external CDN</div>
  </div>
<script>
(() => {
  const params = new URLSearchParams(location.search);
  const token = params.get('t') || '';
  const statusEl = document.getElementById('status');
  const metaEl = document.getElementById('meta');
  const toggleBtn = document.getElementById('toggleBtn');
  const presetEl = document.getElementById('preset');
  const presetLabel = document.getElementById('presetLabel');
  const volEl = document.getElementById('volume');
  const volLabel = document.getElementById('volLabel');

  let ws = null;
  let audioCtx = null;
  let gainNode = null;
  let running = false;
  let nextTime = 0;
  let sampleRate = 48000;
  let channels = 2;
  let bytesThisSec = 0;
  let rateTimer = null;
  let reconnectTimer = null;

  function setStatus(text, cls) {
    statusEl.textContent = text;
    statusEl.className = 'badge' + (cls ? ' ' + cls : '');
  }

  presetEl.addEventListener('change', () => {
    presetLabel.textContent = presetEl.options[presetEl.selectedIndex].text;
  });

  volEl.addEventListener('input', () => {
    const pct = Number(volEl.value);
    volLabel.textContent = pct + '%';
    if (gainNode) gainNode.gain.value = pct / 100;
  });

  function cleanupSocket() {
    if (reconnectTimer) { clearTimeout(reconnectTimer); reconnectTimer = null; }
    if (ws) { try { ws.onclose = null; ws.close(); } catch {} ws = null; }
  }

  function stopPlayback() {
    running = false;
    cleanupSocket();
    if (rateTimer) { clearInterval(rateTimer); rateTimer = null; }
    if (audioCtx) { try { audioCtx.close(); } catch {} audioCtx = null; gainNode = null; }
    nextTime = 0;
    toggleBtn.textContent = '▶ Tap to Listen';
    toggleBtn.classList.remove('stop');
    setStatus('Idle', '');
    metaEl.textContent = 'Stopped';
  }

  function connectWs() {
    if (!running) return;
    const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
    const url = proto + '//' + location.host + '/ws?t=' + encodeURIComponent(token);
    setStatus('Connecting', 'warn');
    ws = new WebSocket(url);
    ws.binaryType = 'arraybuffer';

    ws.onopen = () => {
      setStatus('Live', 'live');
      nextTime = audioCtx ? audioCtx.currentTime + Number(presetEl.value) : 0;
    };

    ws.onmessage = (ev) => {
      if (!running || !audioCtx) return;
      if (typeof ev.data === 'string') {
        try {
          const info = JSON.parse(ev.data);
          if (info.sampleRate) sampleRate = info.sampleRate;
          if (info.channels) channels = info.channels;
          metaEl.textContent = sampleRate + ' Hz · ' + channels + 'ch PCM16';
        } catch {}
        return;
      }
      const bytes = ev.data;
      bytesThisSec += bytes.byteLength;
      const view = new Int16Array(bytes);
      const frames = Math.floor(view.length / channels);
      if (frames <= 0) return;
      const buffer = audioCtx.createBuffer(channels, frames, sampleRate);
      for (let ch = 0; ch < channels; ch++) {
        const out = buffer.getChannelData(ch);
        for (let i = 0; i < frames; i++) {
          out[i] = view[i * channels + ch] / 32768;
        }
      }
      const src = audioCtx.createBufferSource();
      src.buffer = buffer;
      src.connect(gainNode);

      const targetDelay = Number(presetEl.value);
      const now = audioCtx.currentTime;
      if (nextTime < now || nextTime - now > targetDelay * 2.5 + 0.08) {
        nextTime = now + targetDelay;
      }
      src.start(nextTime);
      nextTime += buffer.duration;
    };

    ws.onclose = () => {
      if (!running) return;
      setStatus('Reconnecting', 'warn');
      reconnectTimer = setTimeout(connectWs, 1000);
    };
  }

  toggleBtn.addEventListener('click', async () => {
    if (running) {
      stopPlayback();
      return;
    }
    const AC = window.AudioContext || window.webkitAudioContext;
    audioCtx = new AC();
    if (audioCtx.state === 'suspended') await audioCtx.resume();
    gainNode = audioCtx.createGain();
    gainNode.gain.value = Number(volEl.value) / 100;
    gainNode.connect(audioCtx.destination);
    running = true;
    toggleBtn.textContent = '⏹ Stop';
    toggleBtn.classList.add('stop');
    bytesThisSec = 0;
    rateTimer = setInterval(() => {
      const kbps = Math.round((bytesThisSec * 8) / 1000);
      bytesThisSec = 0;
      if (running) {
        metaEl.textContent = sampleRate + ' Hz · ' + channels + 'ch PCM16 · ' + kbps + ' kbps';
      }
    }, 1000);
    connectWs();
  });
})();
</script>
</body>
</html>
"#;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rfc6455_ws_accept_matches_spec() {
        assert_eq!(
            compute_ws_accept("dGhlIHNhbXBsZSBub25jZQ=="),
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo="
        );
    }

    #[test]
    fn validate_query_token_checks_exact_match() {
        assert!(validate_query_token("/ws?t=deadbeef", "deadbeef"));
        assert!(validate_query_token("/?foo=1&t=deadbeef&bar=2", "deadbeef"));
        assert!(!validate_query_token("/ws?t=wrong", "deadbeef"));
        assert!(!validate_query_token("/ws", "deadbeef"));
        assert!(!validate_query_token("/ws?t=", "deadbeef"));
    }

    #[test]
    fn encode_ws_binary_frame_headers() {
        let small = vec![0xAAu8; 40];
        let f_small = encode_ws_frame(0x02, &small);
        assert_eq!(f_small[0], 0x82);
        assert_eq!(f_small[1], 40);
        assert_eq!(f_small.len(), 2 + 40);

        let medium = vec![0x55u8; 300];
        let f_med = encode_ws_frame(0x02, &medium);
        assert_eq!(f_med[0], 0x82);
        assert_eq!(f_med[1], 126);
        assert_eq!(u16::from_be_bytes([f_med[2], f_med[3]]), 300);
        assert_eq!(f_med.len(), 4 + 300);
    }

    #[test]
    fn ip_sort_rank_prioritizes_usb_and_lan_over_cgnat() {
        let mut ips = vec![
            IpOption {
                ip: "100.81.177.10".to_string(),
                label: "Tailscale / CGNAT (100.81.177.10)".to_string(),
                is_usb: false,
            },
            IpOption {
                ip: "172.20.10.2".to_string(),
                label: "LAN (172.20.10.2)".to_string(),
                is_usb: false,
            },
            IpOption {
                ip: "192.168.1.42".to_string(),
                label: "LAN (192.168.1.42)".to_string(),
                is_usb: false,
            },
            IpOption {
                ip: "192.168.42.129".to_string(),
                label: "USB Direct (192.168.42.129)".to_string(),
                is_usb: true,
            },
        ];
        ips.sort_by_key(|x| ip_sort_rank(&x.ip, x.is_usb));
        let ordered: Vec<&str> = ips.iter().map(|x| x.ip.as_str()).collect();
        assert_eq!(
            ordered,
            vec!["192.168.42.129", "192.168.1.42", "172.20.10.2", "100.81.177.10"]
        );
    }

    #[test]
    fn parse_windows_ipconfig_usb_ips_detects_remote_ndis() {
        let sample = "\
Windows IP Configuration\r\n\
\r\n\
Ethernet adapter Ethernet 3:\r\n\
   Description . . . . . . . . . . . : Remote NDIS based Internet Sharing Device\r\n\
   IPv4 Address. . . . . . . . . . . : 10.95.149.193(Preferred)\r\n\
\r\n\
Wireless LAN adapter Wi-Fi:\r\n\
   Description . . . . . . . . . . . : Intel(R) Wi-Fi 6E AX211 160MHz\r\n\
   IPv4 Address. . . . . . . . . . . : 192.168.1.50(Preferred)\r\n\
";
        let ips = parse_windows_ipconfig_usb_ips(sample);
        assert_eq!(ips, vec!["10.95.149.193".to_string()]);
    }
}
