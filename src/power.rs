//! Companion power endpoint (desktop v2.0.14).
//!
//! Lets the paired Homestead Companion phone ask "is this PC awake?"
//! and put it back to sleep/hibernate from the Wake-on-LAN widget.
//! This is a LAN server (the phone is another device), unlike the
//! loopback-only bridge, so every request must carry the pairing
//! token as `Authorization: Bearer <token>`. The token is generated
//! on first run, stored in config, handed to the phone only inside
//! the encrypted one-time QR pairing payload, and can be reset in
//! Settings → Accounts (which unpairs phone power control until the
//! phone pairs again).
//!
//!   GET  /power/status    -> {"awake":true,"hostname":...,...}
//!   GET  /power/identity  -> {"machine_id":...,"hostname":...}
//!     (lets Companion confirm the LAN and public fallback
//!     addresses reach this same computer)
//!   POST /power/hibernate -> hibernate this computer (primary)
//!   POST /power/sleep     -> sleep this computer
//!   POST /power/reboot    -> reboot this computer
//!
//! Actions reply first, then act after a short delay so the phone
//! sees the confirmation. macOS has no distinct hibernate, so
//! hibernate/sleep both sleep there. Reboot works at the Windows
//! lock screen while Homestead runs in the logged-in session.
//! With the optional Windows SYSTEM service installed
//! (Settings -> Accounts), the service owns this same endpoint
//! from boot, so status/stats/hibernate/sleep/reboot also work
//! logged out / pre-login; desktop Homestead then detects the
//! service and does not bind the port itself.

use serde_json::{json, Value};
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream, UdpSocket};
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, RwLock};
use std::time::Duration;

pub const POWER_PORT: u16 = 18781;

/// Who is serving the endpoint and where its state lives.
/// Desktop default: user profile, machine id from beside
/// phone.json. Windows service: ProgramData, machine id handed
/// over at install so Companion's route test sees the same PC
/// before and after login.
#[derive(Clone)]
pub struct PowerContext {
    pub service: bool,
    pub machine_id: Option<String>,
    pub phone_file: Option<std::path::PathBuf>,
    /// Service only: persist a desktop-pushed config update
    /// (new token / stats on-off) and apply it live.
    pub on_service_config: Option<Arc<dyn Fn(&Value) -> Result<(), String> + Send + Sync>>,
    #[allow(dead_code)]
    pub stats_enabled: Option<Arc<AtomicBool>>,
}
impl Default for PowerContext {
    fn default() -> Self {
        PowerContext { service: false, machine_id: None, phone_file: None,
            on_service_config: None, stats_enabled: None }
    }
}
impl PowerContext {
    fn machine_id(&self) -> String {
        self.machine_id.clone().unwrap_or_else(machine_id)
    }
    fn phone_path(&self) -> std::path::PathBuf {
        self.phone_file.clone().unwrap_or_else(phone_file)
    }
}

pub fn lan_ip() -> Option<String> {
    let sock = UdpSocket::bind("0.0.0.0:0").ok()?;
    sock.connect("8.8.8.8:80").ok()?;
    Some(sock.local_addr().ok()?.ip().to_string())
}

/// This computer's MAC address for the phone's Wake-on-LAN
/// target, so QR pairing sets the machine up ready to wake.
/// Best-effort: None just means the phone asks for it manually.
pub fn mac_address() -> Option<String> {
    fn norm(raw: &str) -> Option<String> {
        let hex: String = raw.chars().filter(|c| c.is_ascii_hexdigit()).collect();
        if hex.len() != 12 || hex.chars().all(|c| c == '0') {
            return None;
        }
        Some((0..6).map(|i| hex[i * 2..i * 2 + 2].to_uppercase())
            .collect::<Vec<_>>().join(":"))
    }
    #[cfg(target_os = "windows")]
    {
        // getmac CSV: "Connection Name","Network Adapter",
        // "Physical Address","Transport Name". Skip virtual /
        // tunnel adapters; prefer a real Ethernet/Wi-Fi NIC.
        let mut cmd = std::process::Command::new("getmac");
        cmd.args(["/v", "/fo", "csv", "/nh"]);
        crate::hide_console(&mut cmd);
        let out = cmd.output().ok()?;
        let text = String::from_utf8_lossy(&out.stdout);
        let mut fallback = None;
        for line in text.lines() {
            let fields: Vec<&str> = line.split("\",\"")
                .map(|f| f.trim_matches('"')).collect();
            if fields.len() < 3 {
                continue;
            }
            let (conn, adapter, mac) = (fields[0], fields[1], fields[2]);
            let Some(mac) = norm(mac) else { continue };
            let hay = format!("{conn} {adapter}").to_lowercase();
            if ["virtual", "vmware", "virtualbox", "hyper-v", "tailscale",
                 "wireguard", "bluetooth", "vpn", "wsl"]
                .iter().any(|k| hay.contains(k)) {
                continue;
            }
            if hay.contains("ethernet") || hay.contains("wi-fi")
                || hay.contains("wifi") || hay.contains("802.11") {
                return Some(mac);
            }
            fallback = fallback.or(Some(mac));
        }
        return fallback;
    }
    #[cfg(target_os = "macos")]
    {
        for iface in ["en0", "en1"] {
            if let Ok(out) = std::process::Command::new("ifconfig")
                .arg(iface).output() {
                let text = String::from_utf8_lossy(&out.stdout);
                for line in text.lines() {
                    if let Some(rest) = line.trim().strip_prefix("ether ") {
                        if let Some(mac) = norm(rest.trim()) {
                            return Some(mac);
                        }
                    }
                }
            }
        }
        return None;
    }
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    {
        if let Ok(entries) = std::fs::read_dir("/sys/class/net") {
            for e in entries.flatten() {
                if e.file_name() == "lo" {
                    continue;
                }
                if let Ok(text) = std::fs::read_to_string(e.path().join("address")) {
                    if let Some(mac) = norm(text.trim()) {
                        return Some(mac);
                    }
                }
            }
        }
        None
    }
}

pub fn hostname() -> String {
    // GUI apps on macOS get neither COMPUTERNAME nor HOSTNAME in
    // their environment (that is why Companion showed the Mac as
    // "This computer"); ask the OS. Cached: identity/status/
    // pairing all call this, and the name does not change mid-run.
    static NAME: std::sync::OnceLock<String> = std::sync::OnceLock::new();
    NAME.get_or_init(|| {
        for var in ["COMPUTERNAME", "HOSTNAME"] {
            if let Ok(v) = std::env::var(var) {
                let v = v.trim();
                if !v.is_empty() { return v.to_string(); }
            }
        }
        #[cfg(target_os = "macos")]
        for key in ["ComputerName", "LocalHostName"] {
            if let Ok(out) = std::process::Command::new("scutil")
                .args(["--get", key]).output() {
                let name = String::from_utf8_lossy(&out.stdout).trim().to_string();
                if out.status.success() && !name.is_empty() { return name; }
            }
        }
        #[cfg(not(target_os = "windows"))]
        if let Ok(out) = std::process::Command::new("hostname").output() {
            let name = String::from_utf8_lossy(&out.stdout).trim()
                .trim_end_matches(".local").to_string();
            if out.status.success() && !name.is_empty() { return name; }
        }
        #[cfg(target_os = "linux")]
        if let Ok(name) = std::fs::read_to_string("/etc/hostname") {
            let name = name.trim();
            if !name.is_empty() { return name.to_string(); }
        }
        crate::hap::tstat_log("power: could not determine hostname; reporting \"This computer\"");
        "This computer".to_string()
    }).clone()
}

/// Stable identity for this Homestead installation, persisted
/// next to phone.json. Companion's route test compares it over
/// the LAN and public fallback addresses: same id = same PC,
/// different id = the fallback points at another machine.
pub fn machine_id() -> String {
    static ID: std::sync::OnceLock<String> = std::sync::OnceLock::new();
    ID.get_or_init(|| machine_id_at(&phone_file().with_file_name("machine-id.txt")))
        .clone()
}

fn machine_id_at(path: &std::path::Path) -> String {
    if let Ok(existing) = std::fs::read_to_string(path) {
        let existing = existing.trim();
        if existing.len() >= 16
            && existing.chars().all(|c| c.is_ascii_alphanumeric() || c == '-') {
            return existing.to_string();
        }
    }
    use rand::RngCore;
    let mut raw = [0u8; 16];
    rand::thread_rng().fill_bytes(&mut raw);
    let id = raw.iter().map(|b| format!("{b:02x}")).collect::<String>();
    if let Some(dir) = path.parent() { let _ = std::fs::create_dir_all(dir); }
    let _ = std::fs::write(path, &id);
    id
}

fn identity_json(ctx: &PowerContext) -> Value {
    json!({
        "machine_id": ctx.machine_id(),
        "hostname": hostname(),
        "os": std::env::consts::OS,
        "version": env!("CARGO_PKG_VERSION"),
        "service": ctx.service,
        "pre_login": ctx.service,
    })
}

/// Fresh 256-bit token, base64url without padding.
pub fn fresh_token() -> String {
    use base64::Engine;
    use rand::RngCore;
    let mut raw = [0u8; 32];
    rand::thread_rng().fill_bytes(&mut raw);
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(raw)
}

fn token_matches(given: &str, expected: &str) -> bool {
    // Constant-time-ish compare; tokens are long and random.
    if given.len() != expected.len() || expected.is_empty() {
        return false;
    }
    given
        .bytes()
        .zip(expected.bytes())
        .fold(0u8, |acc, (a, b)| acc | (a ^ b))
        == 0
}

/// The OS command for a power action, as (program, args).
/// Pure so it is unit-testable per platform string.
pub fn power_command(action: &str, os: &str) -> Option<(&'static str, Vec<&'static str>)> {
    match (action, os) {
        ("hibernate", "windows") => Some(("shutdown", vec!["/h"])),
        // SetSuspendState(hibernate=0, force=1, wakeup_events_disabled=0)
        ("sleep", "windows") => Some((
            "rundll32",
            vec!["powrprof.dll,SetSuspendState", "0,1,0"],
        )),
        // macOS: no user-facing hibernate distinct from sleep.
        ("hibernate" | "sleep", "macos") => Some(("pmset", vec!["sleepnow"])),
        // /f: a remote reboot must not stall on an unseen
        // "unsaved changes" prompt (incl. at the lock screen);
        // the phone's puzzle warns unsaved work is lost.
        ("reboot", "windows") => Some(("shutdown", vec!["/r", "/f", "/t", "5"])),
        // No sudo needed; System Events restarts the session.
        ("reboot", "macos") => Some((
            "osascript",
            vec!["-e", "tell application \"System Events\" to restart"],
        )),
        ("hibernate", _) => Some(("systemctl", vec!["hibernate"])),
        ("sleep", _) => Some(("systemctl", vec!["suspend"])),
        ("reboot", _) => Some(("systemctl", vec!["reboot"])),
        _ => None,
    }
}

#[cfg(target_os = "windows")]
fn run_power_action(action: &str) -> Result<(), String> {
    // SetSuspendState directly: rundll32 in session 0 (the
    // SYSTEM service, pre-login) is unreliable, and the API
    // works from both the desktop session and the service.
    if action == "sleep" || action == "hibernate" {
        #[link(name = "powrprof")]
        extern "system" {
            fn SetSuspendState(hibernate: i32, force: i32, wakeup_events_disabled: i32) -> i32;
        }
        let ok = unsafe { SetSuspendState(if action == "hibernate" { 1 } else { 0 }, 1, 0) };
        if ok != 0 { return Ok(()); }
        if action == "sleep" {
            return Err("SetSuspendState refused sleep (sleep may be disabled)".into());
        }
        // Hibernate refused (disabled): fall through to shutdown /h
        // so the error surfaces from a real command.
    }
    let (program, args) = power_command(action, "windows")
        .ok_or_else(|| format!("Unknown power action: {action}"))?;
    let mut cmd = std::process::Command::new(program);
    cmd.args(&args);
    crate::hide_console(&mut cmd);
    cmd.spawn().map(|_| ()).map_err(|e| format!("Could not run {program}: {e}"))
}

#[cfg(not(target_os = "windows"))]
fn run_power_action(action: &str) -> Result<(), String> {
    let (program, args) = power_command(action, std::env::consts::OS)
        .ok_or_else(|| format!("Unknown power action: {action}"))?;
    let mut cmd = std::process::Command::new(program);
    cmd.args(&args);
    crate::hide_console(&mut cmd);
    cmd.spawn()
        .map(|_| ())
        .map_err(|e| format!("Could not run {program}: {e}"))
}

fn reply(stream: &mut TcpStream, status: u16, body: &Value) {
    let text = body.to_string();
    let reason = match status {
        200 => "OK",
        401 => "Unauthorized",
        404 => "Not Found",
        405 => "Method Not Allowed",
        _ => "Error",
    };
    let _ = stream.write_all(
        format!(
            "HTTP/1.1 {status} {reason}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{text}",
            text.len()
        )
        .as_bytes(),
    );
    let _ = stream.flush();
}

/// (host, port, registered-at unix seconds if known). Age matters:
/// a stale address (phone moved networks, VPN address registered
/// from away) is the usual reason Ring cannot reach the phone.
pub type PhoneAddr = Arc<RwLock<Option<(String, u16, Option<u64>)>>>;

pub fn now_secs() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs()).unwrap_or(0)
}

/// Registered phone survives desktop restarts (it used to live
/// only in memory, so Find My Phone silently died on relaunch).
fn phone_file() -> std::path::PathBuf {
    let base: std::path::PathBuf = if cfg!(target_os = "windows") {
        std::env::var_os("APPDATA").map(std::path::PathBuf::from)
    } else if cfg!(target_os = "macos") {
        std::env::var_os("HOME")
            .map(|h| std::path::PathBuf::from(h).join("Library").join("Application Support"))
    } else {
        std::env::var_os("XDG_CONFIG_HOME").map(std::path::PathBuf::from)
            .or_else(|| std::env::var_os("HOME").map(|h| std::path::PathBuf::from(h).join(".config")))
    }.unwrap_or_else(|| std::path::PathBuf::from("."));
    base.join("Homestead").join("phone.json")
}
fn load_phone_at(path: &std::path::Path) -> Option<(String, u16, Option<u64>)> {
    let v: Value = serde_json::from_str(&std::fs::read_to_string(path).ok()?).ok()?;
    Some((v["host"].as_str()?.to_string(), v["port"].as_u64()? as u16,
          v["registered_at"].as_u64()))
}
fn save_phone_at(f: &std::path::Path, host: &str, port: u16, registered_at: u64) {
    let f = f.to_path_buf();
    if let Some(dir) = f.parent() { let _ = std::fs::create_dir_all(dir); }
    let _ = std::fs::write(&f, json!({"host": host, "port": port,
        "registered_at": registered_at}).to_string());
    // The SYSTEM service writes phone.json under ProgramData,
    // whose directory ACL is SYSTEM+Administrators only — the
    // desktop (running as the user) could not read it back, so
    // the Find My Phone widget claimed "No phone registered yet"
    // while ringing worked. The file holds only host/port/time
    // (no token), so grant Users read on this file alone.
    #[cfg(target_os = "windows")]
    {
        let mut cmd = std::process::Command::new("icacls");
        cmd.args([f.display().to_string(), "/grant".into(), "BUILTIN\\Users:R".into()]);
        crate::hide_console(&mut cmd);
        let _ = cmd.output();
        // Traverse-only on the parent (no inheritance, so
        // service.json and its token stay SYSTEM+Admins only).
        if let Some(dir) = f.parent() {
            let mut cmd = std::process::Command::new("icacls");
            cmd.args([dir.display().to_string(), "/grant".into(), "BUILTIN\\Users:X".into()]);
            crate::hide_console(&mut cmd);
            let _ = cmd.output();
        }
    }
}

/// Every phone.json this machine might have: the desktop's own
/// (user profile) and, on Windows, the SYSTEM service's
/// (ProgramData). Whoever owns port 18781 receives registrations;
/// both processes must see the same record.
fn phone_candidates() -> Vec<std::path::PathBuf> {
    let mut v = vec![phone_file()];
    #[cfg(target_os = "windows")]
    v.push(crate::service::service_phone_path());
    v
}

/// Newest registration across all candidate files, with the
/// source path for diagnostics. Pure over the given paths.
fn newest_phone_at(paths: &[std::path::PathBuf])
    -> Option<((String, u16, Option<u64>), std::path::PathBuf)> {
    let mut best: Option<((String, u16, Option<u64>), std::path::PathBuf)> = None;
    for path in paths {
        if let Some(addr) = load_phone_at(path) {
            let newer = match &best {
                None => true,
                Some((cur, _)) => addr.2.unwrap_or(0) >= cur.2.unwrap_or(0),
            };
            if newer { best = Some((addr, path.clone())); }
        }
    }
    best
}

/// Re-read registration from disk into the shared slot. Desktop
/// calls this before rendering Find My Phone and before ring/
/// location, so a registration received by the SYSTEM service
/// shows up without restarting Homestead. Logs only on change.
pub fn refresh_phone_registration(phone: &PhoneAddr) {
    let Some((addr, source)) = newest_phone_at(&phone_candidates()) else { return };
    if let Ok(mut slot) = phone.write() {
        if slot.as_ref() != Some(&addr) {
            crate::hap::tstat_log(&format!(
                "find-phone: registration {}:{} (from {})",
                addr.0, addr.1, source.display()));
            *slot = Some(addr);
        }
    }
}

fn handle(
    mut stream: TcpStream,
    token: Arc<RwLock<String>>,
    stats: Arc<RwLock<crate::stats::PcStats>>,
    phone: PhoneAddr,
    ctx: Arc<PowerContext>,
) {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    // Read headers + body (register-phone / service-config carry
    // JSON); cap total so a LAN peer cannot stream forever.
    let mut raw = Vec::new();
    let mut buf = [0u8; 4096];
    loop {
        match stream.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                raw.extend_from_slice(&buf[..n]);
                let text = String::from_utf8_lossy(&raw);
                if let Some(head_end) = text.find("\r\n\r\n") {
                    let want: usize = text[..head_end].lines().find_map(|l| {
                        let (name, value) = l.split_once(':')?;
                        if name.trim().eq_ignore_ascii_case("content-length") {
                            value.trim().parse().ok()
                        } else { None }
                    }).unwrap_or(0);
                    if raw.len() >= head_end + 4 + want { break; }
                }
                if raw.len() > 65_536 { break; }
            }
            Err(_) => break,
        }
    }
    let n = raw.len();
    let buf = raw;
    let req = String::from_utf8_lossy(&buf[..n]).to_string();
    let mut lines = req.lines();
    let first = lines.next().unwrap_or("");
    let mut parts = first.split_whitespace();
    let method = parts.next().unwrap_or("");
    let path = parts.next().unwrap_or("");
    let bearer = req
        .lines()
        .find_map(|l| {
            let (name, value) = l.split_once(':')?;
            if name.trim().eq_ignore_ascii_case("authorization") {
                value.trim().strip_prefix("Bearer ").map(|s| s.trim().to_string())
            } else {
                None
            }
        })
        .unwrap_or_default();
    let body = req.split("\r\n\r\n").nth(1).unwrap_or("");
    let expected = token.read().map(|t| t.clone()).unwrap_or_default();
    if !token_matches(&bearer, &expected) {
        crate::hap::tstat_log(&format!("power: {method} {path} REFUSED (bad token)"));
        reply(&mut stream, 401, &json!({"error": "unauthorized — pair the phone again"}));
        return;
    }
    // Long-press top processes: /power/processes?metric=cpu|ram|gpu|vram
    // Same opt-in as stats — nothing sampled while stats are off.
    if method == "GET" && path.starts_with("/power/processes") {
        crate::stats::note_demand();
        let metric = path
            .split("metric=")
            .nth(1)
            .unwrap_or("")
            .split('&')
            .next()
            .unwrap_or("");
        if crate::processes::metric_label(metric).is_none() {
            reply(&mut stream, 404, &json!({"error": "metric must be cpu, ram, gpu, vram or disk"}));
            return;
        }
        let enabled = stats.read().map(|s| s.enabled).unwrap_or(false);
        if !enabled {
            reply(&mut stream, 200, &json!({
                "metric": metric, "enabled": false, "processes": [],
                "note": "PC stats are off on the desktop — turn on \"Share PC stats\" in Settings → Accounts.",
            }));
            return;
        }
        let mut body = crate::processes::top_processes(metric, 10);
        if metric == "disk" {
            // Per-drive breakdown rides along with top apps.
            if let Ok(slot) = stats.read() {
                body["drives"] = json!(slot.disk_drives.iter().map(|(n, r, w, a)| json!({
                    "name": n, "read_mbps": r, "write_mbps": w,
                    "active_pct": a,
                })).collect::<Vec<_>>());
                body["disk_read_mbps"] = json!(slot.disk_read_mbps);
                body["disk_write_mbps"] = json!(slot.disk_write_mbps);
                body["disk_active_pct"] = json!(slot.disk_active_pct);
            }
        }
        reply(&mut stream, 200, &body);
        return;
    }
    match (method, path) {
        ("GET", "/power/status") => reply(
            &mut stream,
            200,
            &json!({
                "awake": true,
                "machine_id": ctx.machine_id(),
                "hostname": hostname(),
                "os": std::env::consts::OS,
                "version": env!("CARGO_PKG_VERSION"),
                "hibernate": std::env::consts::OS != "macos",
                "reboot": true,
                "service": ctx.service,
                "pre_login": ctx.service,
            }),
        ),
        ("GET", "/power/identity") => reply(&mut stream, 200, &identity_json(&ctx)),
        ("GET", "/power/stats") => {
            crate::stats::note_demand();
            let body = stats.read().map(|s| s.to_json()).unwrap_or_else(|_| json!({"awake": true}));
            reply(&mut stream, 200, &body);
        }
        ("POST", "/power/hibernate") | ("POST", "/power/sleep") | ("POST", "/power/reboot") => {
            let action = path.trim_start_matches("/power/").to_string();
            reply(
                &mut stream,
                200,
                &json!({"ok": true, "action": action, "hostname": hostname()}),
            );
            // Act after the reply is on its way so the phone can
            // confirm before the machine goes down.
            std::thread::spawn(move || {
                std::thread::sleep(Duration::from_millis(800));
                if let Err(e) = run_power_action(&action) {
                    eprintln!("power endpoint: {e}");
                }
            });
        }
        ("POST", "/power/service-config") if ctx.service => {
            // Desktop -> service sync (token reset / stats toggle),
            // authorized by the current token like everything else.
            let parsed: Value = serde_json::from_str(body).unwrap_or(Value::Null);
            match ctx.on_service_config.as_ref().map(|f| f(&parsed)) {
                Some(Ok(())) => {
                    crate::hap::tstat_log("service: config synced from desktop");
                    reply(&mut stream, 200, &json!({"ok": true, "service": true}));
                }
                Some(Err(e)) => reply(&mut stream, 500, &json!({"error": e})),
                None => reply(&mut stream, 404, &json!({"error": "not a service"})),
            }
        }
        ("POST", "/power/register-phone") => {
            let peer = stream.peer_addr().map(|a| a.to_string()).unwrap_or_default();
            // Companion tells us where its Find My Phone listener is.
            let parsed: Value = serde_json::from_str(body).unwrap_or(Value::Null);
            let host = parsed["host"].as_str().unwrap_or("").to_string();
            let port = parsed["port"].as_u64().unwrap_or(18782) as u16;
            if host.is_empty() {
                reply(&mut stream, 404, &json!({"error": "host required"}));
            } else {
                let at = now_secs();
                if let Ok(mut slot) = phone.write() {
                    *slot = Some((host.clone(), port, Some(at)));
                }
                save_phone_at(&ctx.phone_path(), &host, port, at);
                crate::hap::tstat_log(&format!("find-phone: phone registered at {host}:{port} (request from {peer})"));
                reply(&mut stream, 200, &json!({"ok": true, "host": host, "port": port}));
            }
        }
        ("GET" | "POST", _) => reply(&mut stream, 404, &json!({"error": "not found"})),
        _ => reply(&mut stream, 405, &json!({"error": "method not allowed"})),
    }
}

/// Start the LAN power server. `token` is shared so Settings can
/// reset it live. A bind failure only disables phone power control.
pub fn start_power_server(token: Arc<RwLock<String>>, stats: Arc<RwLock<crate::stats::PcStats>>, phone: PhoneAddr) {
    start_power_server_ctx(token, stats, phone, PowerContext::default(), false);
}

/// `retry_bind`: the Windows service keeps retrying while the
/// desktop still owns the port (installed mid-session), then
/// takes over when desktop exits. Desktop passes false: if the
/// service (or another Homestead) owns 18781, desktop yields.
pub fn start_power_server_ctx(
    token: Arc<RwLock<String>>,
    stats: Arc<RwLock<crate::stats::PcStats>>,
    phone: PhoneAddr,
    ctx: PowerContext,
    retry_bind: bool,
) {
    let ctx = Arc::new(ctx);
    refresh_phone_registration(&phone);
    if let Some(addr) = load_phone_at(&ctx.phone_path()) {
        if let Ok(mut slot) = phone.write() {
            if slot.is_none() { *slot = Some(addr); }
        }
    }
    std::thread::spawn(move || {
        let listener = loop {
            match TcpListener::bind(("0.0.0.0", POWER_PORT)) {
                Ok(l) => break l,
                Err(e) => {
                    crate::hap::tstat_log(&format!(
                        "power: bind 0.0.0.0:{POWER_PORT} failed ({e}){}",
                        if retry_bind { " — desktop likely owns it; retrying" }
                        else { " — yielding to whoever owns it (service?)" }));
                    if !retry_bind { return; }
                    std::thread::sleep(Duration::from_secs(5));
                }
            }
        };
        crate::hap::tstat_log(&format!(
            "power: listening on 0.0.0.0:{POWER_PORT} ({})",
            if ctx.service { "SYSTEM service, pre-login" } else { "desktop" }));
        for stream in listener.incoming() {
            match stream {
                Ok(s) => {
                    let token = token.clone();
                    let stats = stats.clone();
                    let phone = phone.clone();
                    let ctx = ctx.clone();
                    std::thread::spawn(move || handle(s, token, stats, phone, ctx));
                }
                Err(_) => std::thread::sleep(Duration::from_millis(100)),
            }
        }
    });
}

/// Is something already answering the power endpoint, and is it
/// the SYSTEM service? Desktop uses this at startup to yield the
/// port to the service instead of racing it. Token-authorized
/// identity probe on loopback; None = nobody answered.
pub fn probe_service(token: &str) -> Option<bool> {
    let mut stream = TcpStream::connect_timeout(
        &format!("127.0.0.1:{POWER_PORT}").parse().ok()?,
        Duration::from_millis(700)).ok()?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
    let req = format!(
        "GET /power/identity HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer {token}\r\nConnection: close\r\n\r\n");
    stream.write_all(req.as_bytes()).ok()?;
    let mut resp = String::new();
    stream.read_to_string(&mut resp).ok()?;
    let body: Value = serde_json::from_str(resp.split("\r\n\r\n").nth(1)?).ok()?;
    Some(body["service"].as_bool().unwrap_or(false))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn token_compare() {
        assert!(token_matches("abc", "abc"));
        assert!(!token_matches("abd", "abc"));
        assert!(!token_matches("ab", "abc"));
        assert!(!token_matches("", ""));
        assert_eq!(fresh_token().len(), 43);
    }

    #[test]
    fn machine_id_persists() {
        let dir = std::env::temp_dir()
            .join(format!("homestead-id-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let path = dir.join("machine-id.txt");
        let first = machine_id_at(&path);
        assert_eq!(first.len(), 32);
        assert_eq!(machine_id_at(&path), first);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn newest_phone_registration_wins() {
        let dir = std::env::temp_dir()
            .join(format!("homestead-phone-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let desktop = dir.join("desktop-phone.json");
        let service = dir.join("service-phone.json");
        save_phone_at(&desktop, "192.168.1.10", 18782, 100);
        save_phone_at(&service, "192.168.1.11", 18782, 200);
        let (addr, source) = newest_phone_at(&[desktop.clone(), service.clone()]).unwrap();
        assert_eq!(addr.0, "192.168.1.11");
        assert_eq!(source, service);
        save_phone_at(&desktop, "192.168.1.12", 18782, 300);
        let (addr, _) = newest_phone_at(&[desktop, service]).unwrap();
        assert_eq!(addr.0, "192.168.1.12");
        assert!(newest_phone_at(&[]).is_none());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn power_commands_per_os() {
        assert_eq!(power_command("hibernate", "windows").unwrap().0, "shutdown");
        assert_eq!(power_command("sleep", "windows").unwrap().0, "rundll32");
        assert_eq!(power_command("hibernate", "macos").unwrap().1, vec!["sleepnow"]);
        assert_eq!(power_command("sleep", "linux").unwrap().1, vec!["suspend"]);
        assert_eq!(power_command("reboot", "windows").unwrap(),
                   ("shutdown", vec!["/r", "/f", "/t", "5"]));
        assert_eq!(power_command("reboot", "macos").unwrap().0, "osascript");
        assert_eq!(power_command("reboot", "linux").unwrap().1, vec!["reboot"]);
        assert!(power_command("shutdown", "windows").is_none());
    }

    #[test]
    fn status_requires_token_and_answers() {
        let token = Arc::new(RwLock::new("test-token".to_string()));
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let t = token.clone();
        std::thread::spawn(move || {
            for s in listener.incoming().take(2) {
                handle(s.unwrap(), t.clone(), Arc::new(RwLock::new(crate::stats::PcStats::default())), Arc::new(RwLock::new(None)), Arc::new(PowerContext::default()));
            }
        });
        let mut s = TcpStream::connect(("127.0.0.1", port)).unwrap();
        s.write_all(b"GET /power/status HTTP/1.1\r\nHost: x\r\n\r\n").unwrap();
        let mut resp = String::new();
        s.read_to_string(&mut resp).unwrap();
        assert!(resp.contains("401"), "{resp}");
        let mut s = TcpStream::connect(("127.0.0.1", port)).unwrap();
        s.write_all(b"GET /power/status HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer test-token\r\n\r\n")
            .unwrap();
        let mut resp = String::new();
        s.read_to_string(&mut resp).unwrap();
        assert!(resp.contains("200") && resp.contains("\"awake\":true"), "{resp}");
    }
}

fn registered(phone: &PhoneAddr) -> Option<(String, u16, Option<u64>)> {
    refresh_phone_registration(phone);
    phone.read().ok().and_then(|slot| slot.clone())
}

fn age_hint(at: Option<u64>) -> String {
    match at {
        Some(at) => {
            let age = now_secs().saturating_sub(at);
            if age < 120 { format!(" Registered {}s ago.", age) }
            else if age < 7200 { format!(" Registered {} min ago — if the phone changed networks since, open Companion once to re-register.", age / 60) }
            else { format!(" Registered {}h ago — open Companion once to re-register its current address.", age / 3600) }
        }
        None => " Registration time unknown (registered by an older build) — open Companion once to re-register.".to_string(),
    }
}

/// Connect with a hard timeout (plain connect() can hang ~20s+ on a
/// stale address, which read as "Ring does nothing").
fn connect_phone(host: &str, port: u16, timeout: Duration) -> Result<TcpStream, String> {
    use std::net::ToSocketAddrs;
    let addrs: Vec<_> = (host, port).to_socket_addrs()
        .map_err(|e| format!("Could not resolve phone address {host}:{port}: {e}"))?
        .collect();
    let mut last = String::new();
    for addr in &addrs {
        match TcpStream::connect_timeout(addr, timeout) {
            Ok(s) => return Ok(s),
            Err(e) => last = e.to_string(),
        }
    }
    Err(last)
}

fn phone_request(phone: &PhoneAddr, token: &str, method: &str, path: &str,
                 read_timeout: Duration) -> Result<(u16, String), String> {
    let (host, port, at) = registered(phone)
        .ok_or("No phone registered yet — in Companion, Accounts tab, turn on Find My Phone listening (and pair with this desktop).")?;
    let started = std::time::Instant::now();
    crate::hap::tstat_log(&format!("find-phone: {method} {path} -> {host}:{port}{}", age_hint(at)));
    let mut stream = connect_phone(&host, port, Duration::from_secs(4)).map_err(|e| {
        crate::hap::tstat_log(&format!("find-phone: connect {host}:{port} FAILED after {:?}: {e}", started.elapsed()));
        format!("Could not reach the phone at {host}:{port}: {e}. Same Wi-Fi/VPN? Is Companion's Find My Phone listening on (Accounts tab)?{}",
                age_hint(at))
    })?;
    let _ = stream.set_read_timeout(Some(read_timeout));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));
    let req = format!(
        "{method} {path} HTTP/1.1\r\nHost: {host}\r\nAuthorization: Bearer {token}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    );
    stream.write_all(req.as_bytes()).map_err(|e| {
        crate::hap::tstat_log(&format!("find-phone: send FAILED: {e}"));
        format!("Could not send to the phone: {e}")
    })?;
    let mut resp = String::new();
    let read = stream.read_to_string(&mut resp);
    let status: u16 = resp.split_whitespace().nth(1)
        .and_then(|c| c.parse().ok()).unwrap_or(0);
    crate::hap::tstat_log(&format!(
        "find-phone: {method} {path} <- HTTP {status} in {:?}{}",
        started.elapsed(),
        if read.is_err() { " (read error)" } else { "" }));
    if status == 0 {
        return Err("Phone listener accepted the connection but sent no reply — open Companion, check Find My Phone listening, and update Companion.".to_string());
    }
    let body = resp.split("\r\n\r\n").nth(1).unwrap_or("").to_string();
    Ok((status, body))
}

/// Send a Find My Phone ring/stop to the registered phone.
/// Blocking; call off the UI thread. Returns a status line.
pub fn find_phone(phone: &PhoneAddr, token: &str, action: &str) -> Result<String, String> {
    let (status, _) = phone_request(phone, token, "POST", &format!("/find/{action}"),
                                    Duration::from_secs(5))?;
    match status {
        200 => Ok(if action == "ring" {
            "Phone confirmed ringing — stop it from its notification, the app, or here.".to_string()
        } else {
            "Ringing stopped.".to_string()
        }),
        401 => Err("Phone refused the token — pair with desktop again in Companion.".to_string()),
        other => Err(format!("Phone answered HTTP {other} — is Companion up to date?")),
    }
}

/// Ask the registered phone for its GPS location (LAN + token only).
/// Blocking; call off the UI thread. Returns (lat, lon, accuracy_m, time_ms).
pub fn phone_location(phone: &PhoneAddr, token: &str) -> Result<(f64, f64, f64, u64), String> {
    let (status, body) = phone_request(phone, token, "GET", "/find/location",
                                       Duration::from_secs(12))?;
    let v: Value = serde_json::from_str(&body).unwrap_or(Value::Null);
    if status == 200 {
        Ok((
            v["lat"].as_f64().unwrap_or(0.0),
            v["lon"].as_f64().unwrap_or(0.0),
            v["accuracy_m"].as_f64().unwrap_or(0.0),
            v["time_ms"].as_u64().unwrap_or(0),
        ))
    } else if status == 401 {
        Err("Phone refused the token — pair with desktop again in Companion.".to_string())
    } else {
        Err(v["error"].as_str().unwrap_or("Location unavailable.").to_string())
    }
}
