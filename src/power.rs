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
//!   POST /power/wol       -> send a Wake-on-LAN magic packet
//!     on this computer's local network for Companion
//!     (relay: phone on cellular cannot broadcast at home)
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
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, RwLock};
use std::time::Duration;

pub const POWER_PORT: u16 = 18781;
/// Loopback-only sensor port owned by the SYSTEM service
/// (2026-12-28): PawnIO opens only elevated, so when the
/// unelevated GUI happens to own 18781 its CPU temp/watts
/// are null while the service could read them. The service
/// always listens here (token-authorized, 127.0.0.1 only)
/// and the GUI merges its CPU readings into stats it serves.
pub const SENSOR_PORT: u16 = 18786;

/// Reverse-channel keepalive log throttle: true at most
/// once per 10 minutes process-wide.
fn reverse_log_due() -> bool {
    use std::sync::atomic::{AtomicI64, Ordering};
    static LAST: AtomicI64 = AtomicI64::new(0);
    let now = crate::outside::now_secs() as i64;
    let last = LAST.load(Ordering::Relaxed);
    if now - last >= 600
        && LAST.compare_exchange(last, now, Ordering::Relaxed,
            Ordering::Relaxed).is_ok() {
        return true;
    }
    false
}

/// Sensor diagnostics (2026-12-28, Shawn asked for
/// instrumentation): one summary line naming the serving
/// process, merge hit/miss and sample age, logged on
/// transition (served_by / via / temp presence /
/// missing-reason / age bucket) plus a 10-minute heartbeat
/// with the exact age — Companion polls 1/s, so never
/// per-poll. Pure decision, unit-tested.
fn sensor_diag_due(prev_key: Option<&str>, key: &str,
                   secs_since_log: u64) -> bool {
    prev_key != Some(key) || secs_since_log >= 600
}
/// Per-channel transition + 10-minute heartbeat gate so two
/// alternating sources (e.g. sensor-fetch vs stats, or
/// /power/status vs /power/stats) do not defeat each other's
/// throttle and flood the diagnostics ring.
fn channel_log_due(
    state: &mut std::collections::HashMap<String, (String, i64)>,
    channel: &str,
    key: String,
    now: i64,
) -> bool {
    let due = match state.get(channel) {
        None => true,
        Some((prev, at)) => sensor_diag_due(
            Some(prev), &key, now.saturating_sub(*at).max(0) as u64),
    };
    if due {
        if state.len() > 64 { state.clear(); }
        state.insert(channel.to_string(), (key, now));
    }
    due
}
/// Service state for probe diagnostics, cached 60 s:
/// service_state() spawns sc.exe, and the probe runs every
/// 2 s — the diagnostic must not become the load.
fn service_state_slug_cached() -> &'static str {
    use std::sync::Mutex;
    static CACHE: Mutex<Option<(&'static str, i64)>> =
        Mutex::new(None);
    let now = crate::outside::now_secs() as i64;
    if let Ok(mut cache) = CACHE.lock() {
        if let Some((slug, at)) = *cache {
            if now - at < 60 { return slug; }
        }
        let slug = crate::service::service_state().slug();
        *cache = Some((slug, now));
        return slug;
    }
    "unknown"
}
fn log_sensor_diag(key: String, display: String) {
    use std::sync::{Mutex, OnceLock};
    static STATE: OnceLock<Mutex<std::collections::HashMap<String, (String, i64)>>> =
        OnceLock::new();
    let channel = key.split('|').next().unwrap_or("").to_string();
    let now = crate::outside::now_secs() as i64;
    let due = match STATE.get_or_init(|| Mutex::new(std::collections::HashMap::new())).lock() {
        Ok(mut state) => channel_log_due(&mut state, &channel, key, now),
        Err(_) => false,
    };
    if due {
        crate::hap::tstat_log(&format!("power: stats diag {display}"));
    }
}
fn age_bucket(age_ms: Option<u64>) -> &'static str {
    match age_ms {
        None => "no-sample",
        Some(a) if a <= 5_000 => "age<=5s",
        Some(a) if a <= 20_000 => "age<=20s",
        Some(_) => "age>20s",
    }
}

/// Peer (Companion) identity label from the request body
/// `_peer` object, or the X-Homestead-Peer header the HTTP
/// layer folds into `_peer_header` (pure, unit-tested).
/// Version handshake both ways (2026-12-28): each end logs
/// what it is talking to; an older Companion that sends
/// nothing reads explicitly unknown, never blank. Values
/// are sanitized/capped — this lands in the log verbatim.
pub fn peer_identity_label(body: &Value) -> String {
    peer_identity_label_from(body, false)
}

/// Loopback requests with no peer identity are this
/// Homestead probing itself (identity/status health
/// checks), not an older Companion — label them so
/// (field 2026-12-28 BOSS MAC log).
pub fn peer_identity_label_from(body: &Value, loopback: bool) -> String {
    fn clean(v: Option<&str>) -> String {
        let s: String = v.unwrap_or("")
            .chars()
            .filter(|c| c.is_ascii_alphanumeric()
                || matches!(c, '.' | '-' | '_' | '+' | '/'))
            .take(48).collect();
        if s.is_empty() { "unknown".into() } else { s }
    }
    let peer = &body["_peer"];
    if peer.is_object() {
        return format!(
            "companion version={} code={} build={} platform={}",
            clean(peer["version"].as_str()),
            peer["code"].as_u64()
                .map(|c| c.to_string())
                .unwrap_or_else(|| clean(peer["code"].as_str())),
            clean(peer["build"].as_str()),
            clean(peer["platform"].as_str()));
    }
    if let Some(h) = body["_peer_header"].as_str() {
        if !h.trim().is_empty() {
            return format!("companion header={}", clean(Some(h)));
        }
    }
    if loopback {
        return "loopback self-probe (this Homestead, no peer identity)".into();
    }
    "companion version=unknown code=unknown build=unknown platform=unknown (older Companion, no peer identity)".into()
}

/// Log the peer identity on transition + 10 min heartbeat
/// (stats polls 1/s; per-poll would drown the log), with
/// this process's own version/build/served_by beside it so
/// one line proves both ends.
fn log_peer_identity(body: &Value, path: &str, ctx: &PowerContext,
                     loopback: bool) {
    use std::sync::{Mutex, OnceLock};
    static STATE: OnceLock<Mutex<std::collections::HashMap<String, (String, i64)>>> =
        OnceLock::new();
    let label = peer_identity_label_from(body, loopback);
    let channel = format!("{path}|{}", if loopback { "loopback" } else { "peer" });
    let now = crate::outside::now_secs() as i64;
    let due = match STATE.get_or_init(|| Mutex::new(std::collections::HashMap::new())).lock() {
        Ok(mut state) => channel_log_due(&mut state, &channel, label.clone(), now),
        Err(_) => false,
    };
    if due {
        crate::hap::tstat_log(&format!(
            "power: peer {label} via {path}; this homestead version={} build={} served_by={}",
            env!("CARGO_PKG_VERSION"), crate::crash::BUILD_STAMP,
            if ctx.service { "service" } else { "desktop" }));
    }
}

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
    /// Outside-network access state (v2.2.0): toggle + pairing +
    /// status line, shared with the desktop UI / service config.
    pub outside: Arc<crate::outside::OutsideState>,
    /// Pairing token, for the GUI's sensor-merge query to
    /// the service. Set by start_power_server_ctx.
    pub token: Option<Arc<RwLock<String>>>,
}
impl Default for PowerContext {
    fn default() -> Self {
        PowerContext { service: false, machine_id: None, phone_file: None,
            on_service_config: None, stats_enabled: None, token: None,
            outside: crate::outside::OutsideState::new(crate::outside::Mode::Auto, false) }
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
        let out = crate::output_logged(
            "mac-getmac", "getmac",
            &["/v".into(), "/fo".into(), "csv".into(), "/nh".into()],
            &mut cmd).ok()?;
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
            let mut cmd = std::process::Command::new("ifconfig");
            cmd.arg(iface);
            if let Ok(out) = crate::output_logged(
                "mac-ifconfig", "ifconfig",
                &[iface.to_string()], &mut cmd) {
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
            let mut cmd = std::process::Command::new("scutil");
            cmd.args(["--get", key]);
            if let Ok(out) = crate::output_logged(
                "machine-name", "scutil",
                &["--get".into(), key.to_string()], &mut cmd) {
                let name = String::from_utf8_lossy(&out.stdout).trim().to_string();
                if out.status.success() && !name.is_empty() { return name; }
            }
        }
        #[cfg(not(target_os = "windows"))]
        {
            let mut cmd = std::process::Command::new("hostname");
            if let Ok(out) = crate::output_logged(
                "machine-name", "hostname", &[], &mut cmd) {
            let name = String::from_utf8_lossy(&out.stdout).trim()
                .trim_end_matches(".local").to_string();
                if out.status.success() && !name.is_empty() { return name; }
            }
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

fn outside_json(ctx: &PowerContext) -> Value {
    let cand = crate::outside::manager().map(|m| m.candidates());
    json!({
        "enabled": ctx.outside.effective(),
        "mode": ctx.outside.mode().as_str(),
        "paired": ctx.outside.paired(),
        "status": ctx.outside.status(),
        "ipv6": cand.as_ref().map(|c| c.ipv6.clone()).unwrap_or_default(),
        "mapped": cand.as_ref().map(|c| c.mapped.is_some()).unwrap_or(false),
        // Full candidates over this authenticated contact, so
        // Companion caches the mapped/IPv6 route during LAN
        // pairing/registration/stats and the reverse channel
        // never depends on a rate-limited mailbox presence.
        "candidates": cand.as_ref().map(|c| c.to_json()),
        "nat": cand.as_ref().map(|c| c.nat.clone()).unwrap_or_default(),
    })
}


// ---- smart plug association / power cycle ---------------------------
//
// A paired computer can be associated with the Smart Life/Tuya
// plug that powers it (BIOS "power on after AC loss" boots it
// when the plug comes back). The desktop GUI holds the Tuya
// session; the SYSTEM service owns this endpoint but has no
// Tuya credentials (by design), so plug state and cycle
// requests pass through small JSON files beside phone.json:
//   plugs.json       desktop publishes known plugs + this
//                    computer's associated plug; Companion may
//                    set the association (association_pending
//                    until the desktop GUI adopts it into config)
//   plug-cycle.json  Companion asks THIS computer to cycle a
//                    plug (off, 5 s, on — matching Shawn's
//                    SmartLife scene); the desktop GUI watcher
//                    executes and writes status back here.
// The executor must be a different, awake computer than the one
// the plug powers — cycling your own plug kills the process
// before it can turn the plug back on. Companion enforces that.

pub fn plugs_file_in(dir: &std::path::Path) -> std::path::PathBuf {
    dir.join("plugs.json")
}
pub fn plug_cycle_file_in(dir: &std::path::Path) -> std::path::PathBuf {
    dir.join("plug-cycle.json")
}
fn plug_dir(ctx: &PowerContext) -> std::path::PathBuf {
    ctx.phone_path().parent().map(|d| d.to_path_buf())
        .unwrap_or_else(|| std::path::PathBuf::from("."))
}
pub fn read_json_file(path: &std::path::Path) -> Option<Value> {
    serde_json::from_str(&std::fs::read_to_string(path).ok()?).ok()
}
pub fn write_json_file(path: &std::path::Path, v: &Value) {
    if let Some(dir) = path.parent() { let _ = std::fs::create_dir_all(dir); }
    let tmp = path.with_extension("json.tmp");
    if std::fs::write(&tmp, v.to_string()).is_ok() {
        let _ = std::fs::rename(&tmp, path);
    }
    // Service-written files in ProgramData must stay writable by
    // the desktop GUI (user session) — same pattern as
    // phone.json, but these two files only, never service.json.
    #[cfg(target_os = "windows")]
    {
        let mut cmd = std::process::Command::new("icacls");
        cmd.args([path.display().to_string(), "/grant".into(),
                  "BUILTIN\\Users:M".into()]);
        let _ = crate::output_logged(
            "acl-icacls", "icacls", &[], &mut cmd);
        if let Some(dir) = path.parent() {
            let mut cmd = std::process::Command::new("icacls");
            cmd.args([dir.display().to_string(), "/grant".into(),
                      "BUILTIN\\Users:X".into()]);
            let _ = crate::output_logged(
                "acl-icacls", "icacls", &[], &mut cmd);
        }
    }
}
/// plugs.json cache (patched 2026-12-30): every stats
/// poll (1 s per computer card) re-read and re-parsed this
/// file for the association chip. Cached by path+mtime+
/// size like the fleet log tails; a write from the GUI or
/// Companion changes the stamp and the next poll re-reads.
type PlugsStamp = Option<(std::time::SystemTime, u64)>;
fn plugs_stamp(path: &std::path::Path) -> PlugsStamp {
    std::fs::metadata(path).ok()
        .and_then(|m| m.modified().ok().map(|t| (t, m.len())))
}
fn plugs_cache_fresh(
    cached: Option<(&std::path::Path, PlugsStamp)>,
    path: &std::path::Path, stamp: PlugsStamp,
) -> bool {
    cached.map(|(p, s)| p == path && s == stamp)
        .unwrap_or(false)
}
fn plugs_json(ctx: &PowerContext) -> Value {
    use std::sync::{Mutex, OnceLock};
    static CACHE: OnceLock<Mutex<Option<(
        std::path::PathBuf, PlugsStamp, Value)>>> =
        OnceLock::new();
    let path = plugs_file_in(&plug_dir(ctx));
    let stamp = plugs_stamp(&path);
    let cache = CACHE.get_or_init(|| Mutex::new(None));
    if let Ok(guard) = cache.lock() {
        if let Some((p, s, v)) = &*guard {
            if plugs_cache_fresh(
                Some((p.as_path(), *s)), &path, stamp) {
                return v.clone();
            }
        }
    }
    let value = read_json_file(&path)
        .unwrap_or_else(|| json!({"plugs": [], "associated_id": "",
            "associated_name": "", "updated_at": 0}));
    if let Ok(mut guard) = cache.lock() {
        *guard = Some((path, stamp, value.clone()));
    }
    value
}
fn plug_assoc_json(ctx: &PowerContext) -> Value {
    let p = plugs_json(ctx);
    json!({
        "plug_id": p["associated_id"].as_str().unwrap_or(""),
        "plug_name": p["associated_name"].as_str().unwrap_or(""),
        "plug_updated_at": p["updated_at"].as_u64().unwrap_or(0),
    })
}

/// Latest car summary published by the GUI (voltage/locked/
/// report time only — no VIN, no location) so Companion can
/// log cross-surface discrepancies against its own reading.
static CAR_SUMMARY: std::sync::OnceLock<
    std::sync::Mutex<Option<Value>>> = std::sync::OnceLock::new();
pub fn publish_car_summary(v: Value) {
    if let Ok(mut g) = CAR_SUMMARY
        .get_or_init(|| std::sync::Mutex::new(None)).lock() {
        *g = Some(v);
    }
}
fn car_summary_json() -> Value {
    CAR_SUMMARY.get()
        .and_then(|m| m.lock().ok())
        .and_then(|g| g.clone())
        .unwrap_or(Value::Null)
}

fn identity_json(ctx: &PowerContext) -> Value {
    json!({
        "machine_id": ctx.machine_id(),
        "hostname": hostname(),
        "os": std::env::consts::OS,
        "version": env!("CARGO_PKG_VERSION"),
        "build_stamp": crate::crash::BUILD_STAMP,
        "served_by": if ctx.service { "service" } else { "desktop" },
        "service_build": if ctx.service {
            json!(crate::crash::BUILD_STAMP) } else { Value::Null },
        "desktop_build": if ctx.service {
            Value::Null } else { json!(crate::crash::BUILD_STAMP) },
        "service": ctx.service,
        "pre_login": ctx.service,
        "outside": outside_json(ctx),
        "plug": plug_assoc_json(ctx),
        // Capability advertisement: relay frames may be
        // deflated inside the sealed envelope (v2.6.0).
        "caps": ["relay_z", "wol_relay"],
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
    let arg_strings: Vec<String> =
        args.iter().map(|a| a.to_string()).collect();
    crate::spawn_logged("power-action", program, &arg_strings, &mut cmd)
        .map(|_| ()).map_err(|e| format!("Could not run {program}: {e}"))
}

#[cfg(not(target_os = "windows"))]
fn run_power_action(action: &str) -> Result<(), String> {
    let (program, args) = power_command(action, std::env::consts::OS)
        .ok_or_else(|| format!("Unknown power action: {action}"))?;
    let mut cmd = std::process::Command::new(program);
    cmd.args(&args);
    let arg_strings: Vec<String> =
        args.iter().map(|a| a.to_string()).collect();
    crate::spawn_logged("power-action", program, &arg_strings, &mut cmd)
        .map(|_| ())
        .map_err(|e| format!("Could not run {program}: {e}"))
}

/// HS1 dispatch (outside.rs) runs the action after its reply
/// is sent, same as the HTTP handler below.
pub fn run_power_action_pub(action: &str) -> Result<(), String> {
    run_power_action(action)
}

fn reply(stream: &mut TcpStream, status: u16, body: &Value) {
    reply_keep(stream, status, body, false);
}

fn reply_keep(stream: &mut TcpStream, status: u16, body: &Value,
              keep_alive: bool) {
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
            "HTTP/1.1 {status} {reason}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: {}\r\n\r\n{text}",
            text.len(),
            if keep_alive { "keep-alive" } else { "close" }
        )
        .as_bytes(),
    );
    let _ = stream.flush();
}

/// (host, port, registered-at unix seconds if known). Age matters:
/// a stale address (phone moved networks, VPN address registered
/// from away) is the usual reason Ring cannot reach the phone.
pub type PhoneAddr = Arc<RwLock<Option<(String, u16, Option<u64>)>>>;

/// Which route last proved reachable for Find My Phone.
/// Registration via HS1 (phone away / VPN) or a LAN connect
/// failure means: go outside first, don't burn 4 s on a stale
/// LAN address every ring. LAN registration/success resets.
#[derive(Clone, Copy, PartialEq)]
enum PhoneRoute { LanFirst, OutsideFirst }
fn phone_route() -> &'static std::sync::Mutex<(PhoneRoute, Option<std::time::Instant>)> {
    static ROUTE: std::sync::OnceLock<std::sync::Mutex<(PhoneRoute, Option<std::time::Instant>)>> =
        std::sync::OnceLock::new();
    ROUTE.get_or_init(|| std::sync::Mutex::new((PhoneRoute::LanFirst, None)))
}
fn note_phone_route(route: PhoneRoute) {
    let mut state = phone_route().lock().unwrap();
    *state = (route, Some(std::time::Instant::now()));
}
fn outside_first() -> bool {
    let state = phone_route().lock().unwrap();
    // Outside preference expires after 10 min so a phone that
    // came home gets LAN tried again without manual reset.
    state.0 == PhoneRoute::OutsideFirst &&
        state.1.map(|t| t.elapsed() < Duration::from_secs(600)).unwrap_or(false)
}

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
        let _ = crate::output_logged(
            "acl-icacls", "icacls", &[], &mut cmd);
        // Traverse-only on the parent (no inheritance, so
        // service.json and its token stay SYSTEM+Admins only).
        if let Some(dir) = f.parent() {
            let mut cmd = std::process::Command::new("icacls");
            cmd.args([dir.display().to_string(), "/grant".into(), "BUILTIN\\Users:X".into()]);
            let _ = crate::output_logged(
                "acl-icacls", "icacls", &[], &mut cmd);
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

/// Request-id dedupe: a retransmitted request (HS1 retry, or a
/// ladder rung retrying after a timeout) must not fire twice —
/// reboot above all. Keyed by the client-generated id, kept
/// 10 minutes. Applies to POSTs only; GETs are idempotent.
fn dedupe_store(id: &str, status: u16, body: &Value) {
    dedupe_cache().lock().unwrap().insert(
        id.to_string(), (status, body.clone(), now_secs()));
}
fn dedupe_cache() -> &'static std::sync::Mutex<std::collections::HashMap<String, (u16, Value, u64)>> {
    use std::sync::OnceLock;
    static CACHE: OnceLock<std::sync::Mutex<std::collections::HashMap<String, (u16, Value, u64)>>> =
        OnceLock::new();
    CACHE.get_or_init(|| std::sync::Mutex::new(std::collections::HashMap::new()))
}

/// Delta stats state: the last full payload sent (with its
/// sequence). One paired phone polls stats, so one slot is
/// enough; a base-sequence mismatch (reconnect, version
/// change, another client, periodic backstop) always answers
/// with a full snapshot. Correctness: Companion merges the
/// delta onto exactly the base it named, and merge(diff)==full
/// is test-proven on both sides.
fn delta_state()
    -> &'static std::sync::Mutex<(u64, Option<Value>, u64, u32)>
{
    static STATE: std::sync::OnceLock<
        std::sync::Mutex<(u64, Option<Value>, u64, u32)>> =
        std::sync::OnceLock::new();
    STATE.get_or_init(|| std::sync::Mutex::new((0, None, 0, 0)))
}

fn delta_stats_reply(full: Value, request: &Value,
                     fields_mask: u32) -> Value {
    let mut state = delta_state().lock().unwrap();
    state.0 += 1;
    let seq = state.0;
    state.2 += 1;
    let base_seq = request["_delta_base_seq"].as_u64();
    let base_version_ok = request["_delta_version"].as_str()
        .map(|v| v == env!("CARGO_PKG_VERSION"))
        .unwrap_or(false);
    // Full snapshot on connect (no base), version change,
    // unknown base (reconnect), and every 60th reply.
    // A fields change (basic <-> detail groups) forces a
    // full snapshot: the delta base must carry exactly the
    // groups the client asked for, nothing pushed beyond.
    let can_delta = base_version_ok
        && base_seq == Some(seq - 1)
        && state.1.is_some()
        && state.3 == fields_mask
        && state.2 % 60 != 0;
    let reply = if can_delta {
        let prev = state.1.as_ref().unwrap();
        let mut delta = crate::stats::delta_diff(prev, &full);
        if let Some(o) = delta.as_object_mut() {
            o.insert("_delta".into(), json!(true));
            o.insert("_base_seq".into(), json!(seq - 1));
            o.insert("_seq".into(), json!(seq));
        }
        delta
    } else {
        let mut f = full.clone();
        if let Some(o) = f.as_object_mut() {
            o.insert("_seq".into(), json!(seq));
        }
        f
    };
    state.1 = Some(full);
    state.3 = fields_mask;
    reply
}

/// The route semantics shared by LAN HTTP and HS1 (outside
/// routes): same paths, same JSON, same opt-ins. Auth is done
/// by the caller (bearer token / HS1 handshake). Returns
/// (status, body, power action to run after replying).
/// service-config and the find-phone owner routes are
/// loopback-only and never answer over HS1.
pub fn dispatch(
    method: &str,
    path: &str,
    body: &Value,
    peer: crate::outside::PeerClass,
    via_hs1: bool,
    request_id: Option<&str>,
    stats: &Arc<RwLock<crate::stats::PcStats>>,
    phone: &PhoneAddr,
    ctx: &Arc<PowerContext>,
) -> (u16, Value, Option<String>) {
    use crate::outside::PeerClass;
    if method == "POST" {
        if let Some(id) = request_id.filter(|id| !id.is_empty()) {
            if let Some((status, cached)) = dedupe_cache()
                .lock().unwrap().get(id)
                .filter(|(_, _, at)| now_secs().saturating_sub(*at) < 600)
                .map(|(s, b, _)| (*s, b.clone()))
            {
                crate::hap::tstat_log(&format!(
                    "power: duplicate request id for {method} {path} — cached reply, not re-run"));
                return (status, cached, None);
            }
        }
    }
    if matches!(path, "/power/stats" | "/power/status"
        | "/power/identity" | "/power/register-phone")
        || path.starts_with("/power/logs")
        || path.starts_with("/power/lr-") {
        log_peer_identity(body, path, ctx,
            peer == PeerClass::Loopback && !via_hs1);
    }
    let result = dispatch_inner(method, path, body, peer, via_hs1, stats, phone, ctx);
    if method == "POST" {
        if let Some(id) = request_id.filter(|id| !id.is_empty()) {
            dedupe_store(id, result.0, &result.1);
        }
    }
    let _ = PeerClass::Loopback;
    result
}


/// Merge service-sensor CPU readings into a GUI-served stats
/// payload (pure, unit-tested). Only fills fields the GUI
/// could not measure itself, only from a fresh service
/// sample; labels provenance in served_by/cpu_sensor_via and
/// names the reason when even the service has no reading.
pub fn merge_sensor_stats(o: &mut serde_json::Map<String, Value>, sensor: &Value, now_ms: u64) -> bool {
    let fresh = |v: &Value| {
        let at = v.as_u64().unwrap_or(0);
        at > 0 && now_ms.saturating_sub(at) <= 20_000
    };
    let mut merged = false;
    if o.get("cpu_temp_c").map(|v| v.is_null()).unwrap_or(true)
        && sensor["cpu_temp_c"].as_f64().is_some()
        && fresh(&sensor["cpu_temp_sampled_ms"]) {
        o.insert("cpu_temp_c".into(), sensor["cpu_temp_c"].clone());
        o.insert("cpu_temp_source".into(), sensor["cpu_temp_source"].clone());
        o.insert("cpu_temp_sampled_ms".into(),
            sensor["cpu_temp_sampled_ms"].clone());
        merged = true;
    }
    // Thermal detail (package/core/TjMax/throttling bits)
    // merges on the same freshness rule, including when the
    // GUI measured headline temp itself but cannot read the
    // status MSRs unelevated.
    if fresh(&sensor["cpu_temp_sampled_ms"]) {
        for key in ["cpu_package_temp_c", "cpu_core_temp_c",
                    "cpu_tjmax_c", "cpu_thermal_throttling",
                    "cpu_thermal_throttling_log"] {
            if o.get(key).map(|v| v.is_null()).unwrap_or(true)
                && !sensor[key].is_null() {
                o.insert(key.into(), sensor[key].clone());
                merged = true;
            }
        }
    }
    // GPU temp/vendor from service when GUI has none, then
    // Intel iGPU package-DTS proxy (labeled) as last resort.
    if o.get("gpu_temp_c").map(|v| v.is_null()).unwrap_or(true)
        && sensor["gpu_temp_c"].is_number()
        && fresh(&sensor["gpu_temp_sampled_ms"]) {
        for key in ["gpu_temp_c", "gpu_vendor",
                    "gpu_temp_source", "gpu_temp_sampled_ms"] {
            o.insert(key.into(), sensor[key].clone());
        }
        merged = true;
    }
    if o.get("gpu_vendor").map(|v| v.is_null()).unwrap_or(true)
        && !sensor["gpu_vendor"].is_null() {
        o.insert("gpu_vendor".into(),
                 sensor["gpu_vendor"].clone());
    }
    // Package DTS, else headline temp when DTS-sourced
    // (package field can be null while CPU DTS measured).
    let package_dts = o.get("cpu_package_temp_c")
        .and_then(|v| v.as_f64())
        .or_else(|| o.get("cpu_temp_source")
            .and_then(|v| v.as_str())
            .filter(|s| s.contains("dts"))
            .and_then(|_| o.get("cpu_temp_c")
                .and_then(|v| v.as_f64())));
    if let Some((t, src)) = crate::stats::igpu_proxy_temp_refresh(
        o.get("gpu_vendor").and_then(|v| v.as_str()),
        false,
        o.get("gpu_temp_c").and_then(|v| v.as_f64()),
        o.get("gpu_temp_source").and_then(|v| v.as_str()),
        package_dts) {
        o.insert("gpu_temp_c".into(), json!(t));
        o.insert("gpu_temp_source".into(), json!(src));
        if let Some(at) = o.get("cpu_temp_sampled_ms").cloned() {
            o.insert("gpu_temp_sampled_ms".into(), at);
        }
        merged = true;
    }
    let cpu_w = sensor["watts"]["cpu"].as_f64();
    if o["watts"]["cpu"].is_null() && cpu_w.is_some()
        && fresh(&sensor["sampled_ms"]) {
        if let Some(w) = o.get_mut("watts").and_then(|w| w.as_object_mut()) {
            w.insert("cpu".into(), sensor["watts"]["cpu"].clone());
            let gpu = w.get("gpu").and_then(|v| v.as_f64());
            if let Some(total) = crate::stats::combine_watts(cpu_w, gpu) {
                w.insert("total".into(), json!(total));
            }
            if let Some(src) = sensor["watts"]["source"].as_str() {
                let cur = w.get("source").and_then(|v| v.as_str())
                    .unwrap_or("").to_string();
                if !cur.contains(src) {
                    w.insert("source".into(), json!(
                        if cur.is_empty() { src.to_string() }
                        else { format!("{cur}; {src}") }));
                }
            }
        }
        merged = true;
    }
    if merged {
        o.insert("served_by".into(), json!("desktop+service-sensors"));
        o.insert("cpu_sensor_via".into(), json!("service"));
        // Which service binary supplied the reading — a
        // stale service must be tellable from a current one
        // in the payload, not just by inference.
        if let Some(b) = sensor["build_stamp"].as_str() {
            o.insert("cpu_sensor_build".into(), json!(b));
        }
    } else if o.get("cpu_temp_c").map(|v| v.is_null()).unwrap_or(true) {
        // No silent null: name both processes' reasons.
        let gui_reason = o.get("cpu_temp_source")
            .and_then(|v| v.as_str()).unwrap_or("no reading").to_string();
        let svc_reason = if sensor["cpu_temp_c"].as_f64().is_some() {
            // Present but rejected: name the freshness failure
            // instead of echoing a healthy-sounding source.
            let at = sensor["cpu_temp_sampled_ms"].as_u64().unwrap_or(0);
            format!("service sample stale (age {} ms, limit 20000)",
                now_ms.saturating_sub(at))
        } else {
            sensor["cpu_temp_source"].as_str()
                .unwrap_or("service sensor unreachable").to_string()
        };
        o.insert("cpu_temp_missing_reason".into(), json!(format!(
            "desktop: {gui_reason}; service: {svc_reason}")));
        o.insert("cpu_sensor_via".into(), json!("none"));
    }
    merged
}

/// Read an HTTP/1.1 response, stopping as soon as Content-Length
/// bytes of body arrive instead of blocking for socket EOF.
fn read_http_response(stream: &mut TcpStream) -> std::io::Result<String> {
    let mut raw = Vec::new();
    let mut buf = [0u8; 4096];
    loop {
        match stream.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                raw.extend_from_slice(&buf[..n]);
                let text = String::from_utf8_lossy(&raw);
                if let Some(head_end) = text.find("\r\n\r\n") {
                    if let Some(want) = text[..head_end].lines().find_map(|l| {
                        let (name, value) = l.split_once(':')?;
                        name.trim().eq_ignore_ascii_case("content-length")
                            .then(|| value.trim().parse::<usize>().ok())
                            .flatten()
                    }) {
                        if raw.len() >= head_end + 4 + want {
                            break;
                        }
                    }
                }
                if raw.len() > 65_536 {
                    break;
                }
            }
            Err(e) => return Err(e),
        }
    }
    Ok(String::from_utf8_lossy(&raw).into_owned())
}

/// Retry interval (ms) for background sensor-port probes:
/// 2 s when healthy, exponential backoff up to 30 s on errors.
pub fn sensor_error_backoff_ms(consecutive_errors: u32) -> u64 {
    match consecutive_errors {
        0 => 2_000,
        1 => 2_000,
        2 => 5_000,
        3 => 10_000,
        4 => 20_000,
        _ => 30_000,
    }
}

fn probe_sensor_stats_once(token: &str) -> Result<Value, String> {
    let addr: std::net::SocketAddr =
        format!("127.0.0.1:{SENSOR_PORT}").parse()
            .map_err(|e| format!("sensor port address: {e}"))?;
    let mut stream = TcpStream::connect_timeout(
        &addr, Duration::from_millis(400))
        .map_err(|e| format!(
            "service sensor port 127.0.0.1:{SENSOR_PORT} unreachable ({e}) — service stopped, not installed, or still on a pre-sensor-port build"))?;
    let _ = stream.set_read_timeout(Some(Duration::from_millis(1500)));
    let req = format!(
        "GET /power/sensor-stats HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer {token}\r\nConnection: close\r\n\r\n");
    stream.write_all(req.as_bytes())
        .map_err(|e| format!("service sensor write failed ({e})"))?;
    let resp = read_http_response(&mut stream)
        .map_err(|e| format!("service sensor read failed ({e})"))?;
    let status: u16 = resp.split_whitespace().nth(1)
        .and_then(|c| c.parse().ok()).unwrap_or(0);
    if status == 401 {
        return Err("service sensor port rejected the token (401) — desktop/service token mismatch, resync in Settings".into());
    }
    if status != 200 {
        return Err(format!("service sensor port HTTP {status}"));
    }
    let body = resp.split("\r\n\r\n").nth(1)
        .ok_or("service sensor reply had no body")?;
    serde_json::from_str(body)
        .map_err(|e| format!("service sensor reply unparseable ({e})"))
}

struct SensorCache {
    last_result: Option<Result<Value, String>>,
    last_attempt_at: Option<std::time::Instant>,
    consecutive_errors: u32,
    in_flight: bool,
}

/// Non-blocking service sensor fetch: always returns the cached
/// outcome immediately and refreshes on a single background
/// thread (2 s healthy cadence, exponential error backoff up to
/// 30 s). A wedged service must never stall /power/stats past
/// Companion's 1.5 s LAN budget and force UDP punch loops.
fn fetch_sensor_stats(token: &str) -> Result<Value, String> {
    use std::sync::{Mutex, OnceLock};
    static CACHE: OnceLock<Mutex<SensorCache>> = OnceLock::new();
    let cache = CACHE.get_or_init(|| Mutex::new(SensorCache {
        last_result: None,
        last_attempt_at: None,
        consecutive_errors: 0,
        in_flight: false,
    }));
    let (cached, should_spawn) = {
        let Ok(mut state) = cache.lock() else {
            return Err("service sensor cache lock poisoned".into());
        };
        let ttl_ms = sensor_error_backoff_ms(state.consecutive_errors);
        let stale = state.last_attempt_at
            .map(|at| at.elapsed() >= Duration::from_millis(ttl_ms))
            .unwrap_or(true);
        let spawn = stale && !state.in_flight;
        if spawn {
            state.in_flight = true;
            state.last_attempt_at = Some(std::time::Instant::now());
        }
        (state.last_result.clone(), spawn)
    };
    if should_spawn {
        let tok = token.to_string();
        std::thread::spawn(move || {
            struct ClearInFlight(&'static Mutex<SensorCache>);
            impl Drop for ClearInFlight {
                fn drop(&mut self) {
                    if let Ok(mut state) = self.0.lock() {
                        state.in_flight = false;
                    }
                }
            }
            let _guard = ClearInFlight(cache);
            let fetched = probe_sensor_stats_once(&tok);
            // Probe outcome timeline (transition + heartbeat):
            // ok with service build, or the exact error (incl.
            // os error code) — a silent timeout hid which link
            // failed (field 2026-12-28 10060).
            match &fetched {
                Ok(sensor) => log_sensor_diag(
                    format!("sensor-fetch|ok|{}|temp={}|throttling={}",
                        sensor["build_stamp"]
                            .as_str().unwrap_or("unknown"),
                        sensor["cpu_temp_c"].is_number(),
                        sensor["cpu_thermal_throttling"].as_bool()
                            .map(|b| b.to_string())
                            .unwrap_or_else(|| "unknown".into())),
                    format!("power: sensor probe ok service_state={} service_build={} cpu_temp_present={} cpu_temp_c={} cpu_watts_present={} cpu_thermal_throttling={} cpu_temp_source={:?}",
                        // sc.exe only on the diagnostic path:
                        // temp missing is when state matters.
                        if sensor["cpu_temp_c"].is_number() {
                            "running(sensor-answered)"
                        } else {
                            service_state_slug_cached()
                        },
                        sensor["build_stamp"].as_str().unwrap_or("unknown"),
                        sensor["cpu_temp_c"].is_number(),
                        sensor["cpu_temp_c"].as_f64()
                            .map(|t| format!("{t:.0}"))
                            .unwrap_or_else(|| "null".into()),
                        sensor["watts"]["cpu"].is_number(),
                        sensor["cpu_thermal_throttling"]
                            .as_bool()
                            .map(|b| b.to_string())
                            .unwrap_or_else(|| "unknown".into()),
                        sensor["cpu_temp_source"].as_str()
                            .unwrap_or("unknown"))),
                Err(why) => log_sensor_diag(
                    format!("sensor-fetch|err|{why}"),
                    format!("power: sensor probe FAILED service_state={} error={why}",
                        service_state_slug_cached())),
            }
            if let Ok(mut state) = cache.lock() {
                if fetched.is_ok() {
                    state.consecutive_errors = 0;
                } else {
                    state.consecutive_errors =
                        state.consecutive_errors.saturating_add(1);
                }
                state.last_attempt_at = Some(std::time::Instant::now());
                state.last_result = Some(fetched);
            }
        });
    }
    cached.unwrap_or_else(|| Err("service sensor probe pending".into()))
}

/// Service side of the sensor port: loopback only,
/// token-authorized, demand-stamping so the service sampler
/// (and its PawnIO handle) wakes while the GUI merges.
pub fn start_sensor_listener(
    token: Arc<RwLock<String>>,
    stats: Arc<RwLock<crate::stats::PcStats>>,
) {
    std::thread::spawn(move || {
        let mut bind_attempts: u32 = 0;
        let listener = loop {
            match TcpListener::bind(("127.0.0.1", SENSOR_PORT)) {
                Ok(l) => break l,
                Err(e) => {
                    bind_attempts += 1;
                    // Silent retry hid a port held by a stale
                    // service forever; name it (throttled).
                    if bind_attempts == 1 || bind_attempts % 60 == 0 {
                        crate::hap::tstat_log(&format!(
                            "power: sensor listener bind 127.0.0.1:{SENSOR_PORT} failed attempt={bind_attempts} ({e}) — stale service holding it? retrying"));
                    }
                    std::thread::sleep(Duration::from_secs(5));
                }
            }
        };
        crate::hap::tstat_log(&format!(
            "power: sensor listener on 127.0.0.1:{SENSOR_PORT} (service PawnIO readings for GUI merge)"));
        for stream in listener.incoming() {
            let Ok(mut stream) = stream else { continue };
            let token = token.clone();
            let stats = stats.clone();
            std::thread::spawn(move || {
                let _ = stream.set_read_timeout(
                    Some(Duration::from_secs(2)));
                let mut raw = [0u8; 2048];
                let n = stream.read(&mut raw).unwrap_or(0);
                let req = String::from_utf8_lossy(&raw[..n]).to_string();
                let bearer = req.lines().find_map(|l| {
                    let (name, value) = l.split_once(':')?;
                    name.trim().eq_ignore_ascii_case("authorization")
                        .then(|| value.trim()
                            .strip_prefix("Bearer ")
                            .unwrap_or("").trim().to_string())
                }).unwrap_or_default();
                let expected = token.read()
                    .map(|t| t.clone()).unwrap_or_default();
                if !req.starts_with("GET /power/sensor-stats")
                    || !token_matches(&bearer, &expected) {
                    log_sensor_diag(
                        "sensor-port|401".into(),
                        format!("served_by=service sensor-port request REJECTED 401 build={} pid={} — GUI/service token mismatch or bad path",
                            crate::crash::BUILD_STAMP,
                            std::process::id()));
                    reply(&mut stream, 401,
                        &json!({"error": "unauthorized"}));
                    return;
                }
                crate::stats::note_demand();
                // First merge after an undemanded gap would
                // reply with the pre-demand (stale/null) sample
                // and the GUI would reject it as stale: wait
                // briefly for the sampler's demand wake.
                let mut full = stats.read().map(|s| s.to_json())
                    .unwrap_or_else(|_| json!({}));
                for _ in 0..6 {
                    let now_ms = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.as_millis() as u64).unwrap_or(0);
                    let at = full["cpu_temp_sampled_ms"]
                        .as_u64().unwrap_or(0);
                    // Watts prime on the sampler's second
                    // energy read (~1 s): wait for cpu watts
                    // too, or the first merge fills temp only
                    // and CPU W lags a poll behind for no
                    // reason. Bounded by the same 0.6 s loop: waiting
                    // the full 1.2 s when watts never prime pushed
                    // replies past the GUI read timeout
                    // (os error 10060, field 2026-12-28).
                    // RAPL-unavailable CPUs (N100) never prime
                    // watts: their source says so, don't burn
                    // the whole wait on every probe.
                    let watts_never = full["watts"]["source"]
                        .as_str().unwrap_or("")
                        .contains("rapl/package-energy msr unavailable");
                    if at > 0 && now_ms.saturating_sub(at) <= 10_000
                        && (full["watts"]["cpu"].is_number()
                            || watts_never
                            || !full["cpu_temp_c"].is_number()) {
                        break;
                    }
                    std::thread::sleep(Duration::from_millis(100));
                    full = stats.read().map(|s| s.to_json())
                        .unwrap_or_else(|_| json!({}));
                }
                {
                    let now_ms = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.as_millis() as u64).unwrap_or(0);
                    let sampled = full["cpu_temp_sampled_ms"]
                        .as_u64().unwrap_or(0);
                    let age = (sampled > 0)
                        .then(|| now_ms.saturating_sub(sampled));
                    let present = full["cpu_temp_c"].is_number();
                    let source = full["cpu_temp_source"].as_str()
                        .unwrap_or("no reading").to_string();
                    let watts_present =
                        full["watts"]["cpu"].is_number();
                    let throttling = full["cpu_thermal_throttling"]
                        .as_bool()
                        .map(|b| b.to_string())
                        .unwrap_or_else(|| "unknown".into());
                    log_sensor_diag(
                        format!("sensor-port|present={present}|watts={watts_present}|throttling={throttling}|{source}|{}",
                            age_bucket(age)),
                        format!("served_by=service sensor-port request build={} pid={} cpu_temp_present={present} cpu_watts_present={watts_present} cpu_thermal_throttling={throttling} source={source:?} sample_age_ms={}",
                            crate::crash::BUILD_STAMP,
                            std::process::id(),
                            age.map(|a| a.to_string())
                                .unwrap_or_else(|| "none".into())));
                }
                reply(&mut stream, 200, &json!({
                    "cpu_temp_c": full["cpu_temp_c"],
                    "cpu_package_temp_c":
                        full["cpu_package_temp_c"],
                    "cpu_core_temp_c": full["cpu_core_temp_c"],
                    "cpu_tjmax_c": full["cpu_tjmax_c"],
                    "cpu_thermal_throttling":
                        full["cpu_thermal_throttling"],
                    "cpu_thermal_throttling_log":
                        full["cpu_thermal_throttling_log"],
                    "cpu_temp_source": full["cpu_temp_source"],
                    "gpu_temp_c": full["gpu_temp_c"],
                    "gpu_vendor": full["gpu_vendor"],
                    "gpu_temp_source": full["gpu_temp_source"],
                    "gpu_temp_sampled_ms":
                        full["gpu_temp_sampled_ms"],
                    "cpu_temp_sampled_ms": full["cpu_temp_sampled_ms"],
                    "watts": full["watts"],
                    "sampled_ms": full["sampled_ms"],
                    "served_by": "service",
                    "build_stamp": crate::crash::BUILD_STAMP,
                    "service_pid": std::process::id(),
                }));
            });
        }
    });
}

/// Bounded line count for GET /power/logs?lines=N (pure):
/// default newest 300, hard cap 1000, never zero/negative.
pub fn logs_line_bound(path: &str) -> usize {
    path.split("lines=").nth(1)
        .and_then(|v| v.split('&').next())
        .and_then(|v| v.parse::<i64>().ok())
        .map(|n| n.clamp(1, 1000) as usize)
        .unwrap_or(300)
}

/// Assemble the /power/logs text (pure): header naming the
/// computer and both builds, then the newest `lines`
/// sanitized lines across sections. Same sanitizer and
/// char budget as desktop Copy diagnostics — never raw.
pub fn build_logs_text(
    computer: &str, served_by: &str, desktop_build: Option<&str>,
    service_build: Option<&str>, timestamp: &str,
    sections: &str, lines: usize,
) -> (String, usize, usize) {
    let clean: Vec<String> = sections.lines()
        .map(crate::hap::sanitize_log_line).collect();
    let total = clean.len();
    let kept = lines.min(total);
    let header = format!(
        "{}\nHomestead desktop logs — {computer} (fetched {timestamp}, newest {kept} of {total} lines)\nversion={} served_by={served_by} desktop_build={} service_build={}",
        crate::crash::health_line(
            crate::crash::recent_error_count(
                clean[total - kept..].iter().map(|l| l.as_str()))),
        env!("CARGO_PKG_VERSION"),
        desktop_build.unwrap_or("unknown"),
        service_build.unwrap_or("unknown"));
    // Char budget like Copy diagnostics: drop oldest kept
    // lines until it fits, header always survives.
    let mut start = total - kept;
    loop {
        let body = clean[start..].join("\n");
        let text = if body.is_empty() { header.clone() }
            else { format!("{header}\n{body}") };
        if text.chars().count() <= crate::send_log::COPY_MAX_CHARS
            || start >= total {
            return (text, total - start, total);
        }
        start += 1;
    }
}

/// Icon-miss log, transition + 10-min heartbeat per app
/// (channel_log_due): the first miss names the reason
/// (bases searched / icon-cache dirs present, no paths),
/// repeats stay quiet.
fn log_icon_miss(slug: &str, bases: usize, icon_dirs: usize,
                 served_by: &str) {
    use std::sync::{Mutex, OnceLock};
    static STATE: OnceLock<Mutex<std::collections::HashMap<String, (String, i64)>>> =
        OnceLock::new();
    let key = format!("{bases}|{icon_dirs}|{served_by}");
    let now = crate::outside::now_secs() as i64;
    let due = match STATE.get_or_init(||
            Mutex::new(std::collections::HashMap::new()))
            .lock() {
        Ok(mut state) => channel_log_due(&mut state,
            &format!("lr-icon|{slug}"), key, now),
        Err(_) => false,
    };
    if due {
        crate::hap::tstat_log(&format!(
            "power: lr-icon app={slug} not in Launching Reality icon cache (lr_bases_searched={bases} icon_cache_dirs_present={icon_dirs} served_by={served_by}) — initial-letter tile; repeats throttled"));
    }
}

/// Fleet/LR dispatch (v2.11.0), split out of dispatch_inner.
/// Auth already done by the caller (paired token / HS1).
fn fleet_dispatch(
    method: &str, path: &str, body: &Value,
    ctx: &Arc<PowerContext>, loopback: bool,
) -> (u16, Value, Option<String>) {
    // Loopback self-probes must not read as an older
    // Companion in fleet log lines (field 2026-12-31):
    // the flag existed at dispatch() but never reached
    // here, so every peer= below said unknown/older.
    let peer = peer_identity_label_from(body, loopback);
    use crate::fleet::*;
    let served_by = if ctx.service { "service" } else { "desktop" };
    let stamp = chrono::Local::now()
        .format("%Y-%m-%d %H:%M:%S").to_string();
    let now = crate::outside::now_secs();
    let roots = profile_roots(ctx.service);
    let base = lr_base_dir(&roots);
    let exe_installed = lr_exe_installed(&roots);
    if base.is_none() || !lr_state_present(&base) {
        // Discovery diagnostics without paths/usernames:
        // how many profiles/Documents candidates were
        // searched, and whether the exe exists at all.
        crate::hap::tstat_log(&format!(
            "power: lr discovery base_found={} state_present={} exe_installed={exe_installed} profiles={} documents_candidates={} served_by={served_by}",
            base.is_some(), lr_state_present(&base),
            roots.len(),
            roots.iter().map(|r| r.documents.len())
                .sum::<usize>()));
    }
    let lr = read_lr_state_cached_ex(
        base.as_deref(), now, exe_installed);
    let envelope = |extra: Value| -> Value {
        let mut o = json!({
            "computer": hostname(),
            "os": std::env::consts::OS,
            "version": env!("CARGO_PKG_VERSION"),
            "build_stamp": crate::crash::BUILD_STAMP,
            "served_by": served_by,
            "fetched_at": stamp,
        });
        if let (Some(o), Some(e)) =
            (o.as_object_mut(), extra.as_object()) {
            for (k, v) in e { o.insert(k.clone(), v.clone()); }
        }
        o
    };

    if path.starts_with("/power/lr-icon") {
        // Tile icon from LR's icon cache, slug-only.
        // Relay never carries it (lr- prefix exclusion).
        let pairs = parse_query(path);
        let slug = query_get(&pairs, "app").unwrap_or("");
        let Some(app) = fleet_app(slug) else {
            return (400, json!({ "error": "unknown_app",
                "app": slug }), None);
        };
        // Search every LR base, not just the chosen
        // state base (see fleet::lr_icon_bases).
        let bases = lr_icon_bases(&roots, base.as_deref());
        let icon = icon_b64_in(&bases, app);
        return match icon {
            Some(b64) => (200, envelope(json!({
                "app": slug,
                "icon_png_b64": b64,
                "icon_fingerprint":
                    icon_fingerprint_in(&bases, app),
            })), None),
            None => {
                // Reason without paths, logged on
                // transition + heartbeat only: a missing
                // icon is decoration, not an error storm.
                let icons_dirs = bases.iter().filter(|b|
                    b.join("cache").join("icons").is_dir())
                    .count();
                log_icon_miss(slug, bases.len(), icons_dirs,
                    served_by);
                (404, json!({
                    "error": "icon_not_found", "app": slug,
                    "detail": "no cached Launching Reality icon for this app",
                    "lr_bases_searched": bases.len(),
                    "icon_cache_dirs_present": icons_dirs,
                }), None)
            }
        };
    }

    if path.starts_with("/power/lr-state") {
        let apps = catalog_json_with_base(&roots, &lr,
            &lr_icon_bases(&roots, base.as_deref()));
        // Loopback self-probes stay quiet here; the
        // peer-identity heartbeat already names them.
        if !loopback {
            crate::hap::tstat_log(&format!(
                "power: lr-state fetched installed={} lr_version={} stale={} served_by={served_by} peer={}",
                lr["installed"], lr["lr_version"].as_str()
                    .unwrap_or("unknown"), lr["stale"],
                peer.clone()));
        }
        return (200, envelope(json!({
            "lr": lr, "apps": apps,
        })), None);
    }

    if path.starts_with("/power/lr-status") {
        let pairs = parse_query(path);
        let id = query_get(&pairs, "id")
            .map(|s| s.to_string())
            .or_else(|| body["id"].as_str().map(|s| s.to_string()))
            .unwrap_or_default();
        if !valid_command_id(&id) {
            return (400, json!({ "error": "bad_id",
                "detail": "command id is missing or malformed" }),
                None);
        }
        let status = lr_status(base.as_deref(), &id);
        return (200, envelope(status), None);
    }

    if path.starts_with("/power/lr-action") {
        if method != "POST" {
            return (405, json!({ "error": "method_not_allowed" }),
                None);
        }
        let action = body["action"].as_str().unwrap_or("");
        let app = body["app"].as_str().unwrap_or("");
        let id = body["id"].as_str().unwrap_or("");
        let confirm = body["confirm"].as_bool().unwrap_or(false);
        if !LR_ACTIONS.contains(&action) {
            return (400, json!({ "error": "unknown_action",
                "detail": "action is not on the allowlist" }), None);
        }
        if !valid_command_id(id) {
            return (400, json!({ "error": "bad_id",
                "detail": "command id is missing or malformed" }),
                None);
        }
        // refresh / update-all act on the whole catalog;
        // every other action names exactly one app.
        let app_optional = matches!(action, "refresh"
            | "update-all" | "check-updates"
            | "always-force-on" | "always-force-off");
        if !app_optional && !valid_action_app(app, &lr) {
            return (400, json!({ "error": "unknown_app",
                "app": app,
                "detail": "app is not a fleet app or advertised by Launching Reality" }),
                None);
        }
        if app_optional && !app.is_empty()
            && !valid_action_app(app, &lr) {
            return (400, json!({ "error": "unknown_app",
                "app": app }), None);
        }
        if let Some(reason) =
            platform_reject(action, app, &lr) {
            crate::hap::tstat_log(&format!(
                "power: lr-action REFUSED platform-incompatible action={action} app={app} reason={reason} peer={}",
                peer.clone()));
            return (400, json!({
                "error": "platform_incompatible",
                "action": action, "app": app,
                "detail": reason }), None);
        }
        if lr_action_needs_confirm(action) && !confirm {
            return (400, json!({ "error": "confirm_required",
                "action": action, "app": app,
                "detail": "this action needs an explicit confirmation" }),
                None);
        }
        let Some(base) = base else {
            crate::hap::tstat_log(&format!(
                "power: lr-action refused (no Launching Reality) action={action} app={app} id={id} peer={}",
                peer.clone()));
            return (404, json!({ "error": "lr_not_found",
                "detail": "Launching Reality is not installed on this computer, or has never run" }),
                None);
        };
        // LR resolves commands by repo/name; Companion
        // speaks slugs. Translate here, at the broker —
        // a targeted check-updates keeps its app through
        // translation (toolbox -> Toolbox, photocraft ->
        // PhotoCraftExpress, companion ->
        // HomesteadCompanion); no app stays catalog-wide.
        let lr_app = if app.is_empty() { String::new() }
            else { lr_command_app(app, &lr) };
        // Audit both ends: Companion logs the press, this
        // line (with the peer version) logs the queueing
        // and the slug -> LR id translation.
        crate::hap::tstat_log(&format!(
            "power: lr-action action={action} app={} lr_app={} id={id} confirm={confirm} served_by={served_by} peer={}",
            if app.is_empty() { "(catalog)" } else { app },
            if lr_app.is_empty() { "(catalog)" }
                else { &lr_app },
            peer.clone()));
        return match write_lr_command(
            &base, id, action, &lr_app, confirm, now) {
            Ok((state, existing)) => (200, envelope(json!({
                "id": id, "action": action, "app": app,
                "lr_app": lr_app,
                "state": state, "existing": existing,
            })), None),
            Err(e) if e == "id_conflict" => (409, json!({
                "error": "id_conflict", "id": id,
                "detail": "that command id was already used for a different action" }),
                None),
            Err(e) => (500, json!({ "error": "lr_write_failed",
                "detail": e }), None),
        };
    }

    // /power/logs?app=<slug>&lines=N | ?catalog=1
    let pairs = parse_query(path);
    if query_get(&pairs, "path").is_some()
        || query_get(&pairs, "file").is_some() {
        return (400, json!({ "error": "path_not_allowed",
            "detail": "logs are fetched by app slug only" }), None);
    }
    if query_get(&pairs, "catalog") == Some("1") {
        let apps = catalog_json_with_base(&roots, &lr,
            &lr_icon_bases(&roots, base.as_deref()));
        if !loopback {
            crate::hap::tstat_log(&format!(
                "power: fleet catalog fetched apps={} lr_installed={} served_by={served_by} peer={}",
                apps.len(), lr["installed"],
                peer.clone()));
        }
        return (200, envelope(json!({
            "catalog": true, "lr": lr, "apps": apps,
        })), None);
    }
    let slug = query_get(&pairs, "app").unwrap_or("homestead");
    let Some(app) = fleet_app(slug) else {
        return (400, json!({ "error": "unknown_app",
            "app": slug,
            "detail": "app is not on the fleet registry" }), None);
    };
    let lines = logs_line_bound(path);
    let (installed, installed_version, latest) =
        app_versions(slug, &lr);
    // LR's last-acquire verdict for this app
    // (delta-applied/full/fallback/cache), for
    // Companion diagnostics + Copy-all bundle.
    let download_path = lr_entry(app, &lr)
        .map(|e| e["download_path"].clone())
        .unwrap_or(Value::Null);

    if slug == "homestead" {
        // Existing GUI+service sections, unchanged.
        let (sections, desktop_build, service_build) =
            if ctx.service {
                let gui = crate::hap::gui_diag_tail(lines);
                let sections = format!(
                    "--- desktop GUI log ---\n{}\n--- Companion service log ---\n{}",
                    if gui.is_empty() {
                        "(no GUI diagnostics.log found)".to_string()
                    } else { gui },
                    crate::hap::tstat_log_text());
                (sections, None,
                 Some(crate::crash::BUILD_STAMP.to_string()))
            } else {
                let svc = crate::hap::service_log_tail();
                let sections = format!(
                    "--- Companion service log ---\n{}\n--- desktop GUI log ---\n{}",
                    if svc.is_empty() {
                        "(no service log)".to_string()
                    } else { svc },
                    crate::hap::tstat_log_text());
                let svc_build = ctx.token.as_ref()
                    .and_then(|t| t.read().ok().map(|t| t.clone()))
                    .and_then(|tok| fetch_sensor_stats(&tok).ok())
                    .and_then(|v| v["build_stamp"].as_str()
                        .map(|b| b.to_string()));
                (sections,
                 Some(crate::crash::BUILD_STAMP.to_string()),
                 svc_build)
            };
        let (text, kept, total) = build_logs_text(
            &hostname(), served_by,
            desktop_build.as_deref(), service_build.as_deref(),
            &stamp, &sections, lines);
        // Real provenance for Homestead's own log, same
        // fields every other app carries — these were
        // absent, so the bundle printed unknown for
        // log_source/mtime/download_path context
        // (field 2026-12-31). No file yet = explicit
        // in-memory reason, never invented values.
        let hs_path = find_app_log(app, &roots);
        let hs_meta = hs_path.as_ref()
            .and_then(|p| std::fs::metadata(p).ok());
        let hs_mtime = hs_meta.as_ref()
            .and_then(|m| m.modified().ok())
            .and_then(|t| t.duration_since(
                std::time::SystemTime::UNIX_EPOCH).ok())
            .map(|d| d.as_secs());
        let hs_source = hs_path.as_ref()
            .map(|p| log_source_label(p))
            .unwrap_or_else(|| "in-memory ring (no Homestead/diagnostics.log found)".to_string());
        crate::hap::tstat_log(&format!(
            "power: desktop logs fetched lines={kept}/{total} served_by={served_by} desktop_build={} service_build={} peer={}",
            desktop_build.as_deref().unwrap_or("unknown"),
            service_build.as_deref().unwrap_or("unknown"),
            peer.clone()));
        return (200, envelope(json!({
            "app": "homestead", "label": "Homestead",
            "desktop_build": desktop_build,
            "service_build": service_build,
            "installed": installed,
            "installed_version": installed_version,
            "latest_version": latest,
            "download_path": download_path,
            "catalog_age_secs": lr["catalog"]["age_secs"],
            "catalog_stale": lr["stale"],
            "log_source": hs_source,
            "log_mtime": hs_mtime,
            "log_age_secs": log_age_secs(hs_mtime, now),
            "log_stale": hs_mtime.map(|_|
                log_is_stale(hs_mtime, now)),
            "log_size": hs_meta.map(|m| m.len()),
            "lines_requested": lines,
            "lines_returned": kept,
            "total_lines": total,
            "log": text,
        })), None);
    }

    if app.kind == "phone_web_only" {
        return (404, json!({
            "error": "app_log_not_found", "app": slug,
            "label": app.label,
            "detail": format!(
                "{} is phone/web only — it has no desktop log on {}",
                app.label, hostname()),
        }), None);
    }
    // Delta pull (optimization): ?offset=N returns only
    // bytes after N plus next_offset; rotation is flagged.
    let offset = query_get(&pairs, "offset")
        .and_then(|v| v.parse::<u64>().ok());
    let want_gzip = query_get(&pairs, "gzip") == Some("1")
        || body["accept_gzip"].as_bool() == Some(true);
    if let Some(offset) = offset {
        if let Some(path) = find_app_log(app, &roots) {
            if let Some((delta, next, rotated)) =
                read_delta(&path, offset, 512 * 1024) {
                let clean: Vec<String> = delta.lines()
                    .map(crate::hap::sanitize_log_line).collect();
                let text = clean.join("\n");
                let gz = if want_gzip {
                    gzip_b64(&text)
                        .filter(|g| g.len() < text.len())
                } else { None };
                crate::hap::tstat_log(&format!(
                    "power: fleet logs delta app={slug} offset={offset} next_offset={next} rotated={rotated} gzip={} peer={}",
                    gz.is_some(), peer.clone()));
                let dmeta = std::fs::metadata(&path).ok();
                let dmtime = dmeta.as_ref()
                    .and_then(|m| m.modified().ok())
                    .and_then(|t| t.duration_since(
                        std::time::SystemTime::UNIX_EPOCH)
                        .ok()).map(|d| d.as_secs());
                return (200, envelope(json!({
                    "app": slug, "label": app.label,
                    "installed_version": installed_version,
                    "latest_version": latest,
                    "download_path": download_path,
                    "log_source": log_source_label(&path),
                    "log_mtime": dmtime,
                    "log_age_secs":
                        log_age_secs(dmtime, now),
                    "log_stale": dmtime.map(|_|
                        log_is_stale(dmtime, now)),
                    "offset": offset, "next_offset": next,
                    "rotated": rotated,
                    "lines_returned": clean.len(),
                    "log": if gz.is_some() { Value::Null }
                        else { json!(text) },
                    "log_gzip_b64": gz,
                })), None);
            }
        }
        return (404, json!({
            "error": "app_log_not_found", "app": slug,
            "label": app.label,
            "detail": "no log file to pull a delta from",
        }), None);
    }
    let Some(fetched) = fetch_app_log(app, &roots, lines) else {
        crate::hap::tstat_log(&format!(
            "power: fleet logs app={slug} not found served_by={served_by} peer={}",
            peer.clone()));
        return (404, json!({
            "error": "app_log_not_found", "app": slug,
            "label": app.label,
            "detail": format!(
                "no {} log found on {} — the app may not be installed there, or has not written a log yet",
                app.label, hostname()),
        }), None);
    };
    let raw = &fetched.raw;
    let (text, kept, total) = app_log_text_with_source(
        app, &hostname(), &stamp,
        installed_version.as_deref(), latest.as_deref(),
        raw, lines, Some(&fetched.source),
        fetched.mtime_epoch, now);
    let crash = crash_hint(raw);
    let log_age = log_age_secs(fetched.mtime_epoch, now);
    let log_stale = fetched.mtime_epoch
        .map(|_| log_is_stale(fetched.mtime_epoch, now));
    crate::hap::tstat_log(&format!(
        "power: fleet logs fetched app={slug} lines={kept}/{total} installed_version={} latest_version={} download_path={} log_source={} log_mtime_epoch={} log_age_s={} log_stale={} crash_suspected={} served_by={served_by} peer={}",
        installed_version.as_deref().unwrap_or("unknown"),
        latest.as_deref().unwrap_or("unknown"),
        download_path.as_str().unwrap_or("unknown"),
        fetched.source,
        fetched.mtime_epoch.map(|v| v.to_string())
            .unwrap_or_else(|| "unknown".into()),
        log_age.map(|v| v.to_string())
            .unwrap_or_else(|| "unknown".into()),
        log_stale.map(|v| v.to_string())
            .unwrap_or_else(|| "unknown".into()),
        crash.is_some(), peer.clone()));
    let gz = if want_gzip {
        gzip_b64(&text).filter(|g| g.len() < text.len())
    } else { None };
    let next_offset = find_app_log(app, &roots)
        .and_then(|p| std::fs::metadata(p).ok())
        .map(|m| m.len());
    (200, envelope(json!({
        "app": slug, "label": app.label,
        "desktop_build": if ctx.service { Value::Null }
            else { json!(crate::crash::BUILD_STAMP) },
        "service_build": if ctx.service {
            json!(crate::crash::BUILD_STAMP) } else { Value::Null },
        "installed": installed,
        "installed_version": installed_version,
        "latest_version": latest,
        "download_path": download_path,
        "catalog_age_secs": lr["catalog"]["age_secs"],
        "catalog_stale": lr["stale"],
        "log_source": fetched.source,
        "log_mtime": fetched.mtime_epoch,
        "log_age_secs": log_age,
        "log_stale": log_stale,
        "log_size": fetched.size,
        "crash_suspected": crash.is_some(),
        "crash_hint": crash,
        "lines_requested": lines,
        "lines_returned": kept,
        "total_lines": total,
        "next_offset": next_offset,
        "log": if gz.is_some() { Value::Null }
            else { json!(text) },
        "log_gzip_b64": gz,
    })), None)
}

/// Parse a MAC address ("AA:BB:..", "-" / "." separators, or
/// bare hex) for the WoL relay. Pure, unit-tested.
fn parse_mac(raw: &str) -> Option<[u8; 6]> {
    let hex: String = raw.trim().chars()
        .filter(|c| !matches!(c, ':' | '-' | '.')).collect();
    if hex.len() != 12 || !hex.chars().all(|c| c.is_ascii_hexdigit()) {
        return None;
    }
    let mut mac = [0u8; 6];
    for i in 0..6 {
        mac[i] = u8::from_str_radix(&hex[i * 2..i * 2 + 2], 16).ok()?;
    }
    Some(mac)
}

/// Standard magic packet: 6x 0xFF, MAC repeated 16 times. Pure.
fn magic_packet(mac: &[u8; 6]) -> [u8; 102] {
    let mut packet = [0xFFu8; 102];
    for i in 0..16 {
        packet[6 + i * 6..6 + (i + 1) * 6].copy_from_slice(mac);
    }
    packet
}

/// Destinations for a relayed magic packet (pure): limited
/// broadcast always; directed subnet broadcast + the host
/// itself when the target host is a plain IPv4 address.
/// Some routers/APs drop one form but pass another.
fn wol_destinations(host: &str) -> Vec<String> {
    let mut out = vec!["255.255.255.255".to_string()];
    if let Ok(ip) = host.trim().parse::<std::net::Ipv4Addr>() {
        let o = ip.octets();
        out.push(format!("{}.{}.{}.255", o[0], o[1], o[2]));
        out.push(ip.to_string());
    }
    out.sort();
    out.dedup();
    out
}

/// Send the magic packet on this computer's LAN, 3x per
/// destination (UDP is fire-and-forget). Returns how many
/// destinations accepted a send. Packet sent is not wake
/// proven — Companion's awake check confirms.
fn send_wol(mac: &[u8; 6], host: &str, port: u16) -> Result<usize, String> {
    let packet = magic_packet(mac);
    let socket = UdpSocket::bind("0.0.0.0:0")
        .map_err(|e| format!("bind failed: {e}"))?;
    socket.set_broadcast(true)
        .map_err(|e| format!("broadcast enable failed: {e}"))?;
    let mut sent = 0usize;
    let mut last_err = String::new();
    for dest in wol_destinations(host) {
        let mut ok = false;
        for _ in 0..3 {
            match socket.send_to(&packet, (dest.as_str(), port)) {
                Ok(_) => ok = true,
                Err(e) => last_err = e.to_string(),
            }
        }
        if ok { sent += 1; }
    }
    if sent == 0 {
        Err(if last_err.is_empty() { "send failed".into() } else { last_err })
    } else {
        Ok(sent)
    }
}


fn dispatch_inner(
    method: &str,
    path: &str,
    body: &Value,
    peer: crate::outside::PeerClass,
    via_hs1: bool,
    stats: &Arc<RwLock<crate::stats::PcStats>>,
    phone: &PhoneAddr,
    ctx: &Arc<PowerContext>,
) -> (u16, Value, Option<String>) {
    use crate::outside::PeerClass;
    // Fleet logs + Launching Reality broker (v2.11.0):
    // paired-only — LAN HTTP token auth / HS1 handshake
    // already gated this dispatch; relay never allowlists
    // any of it (size + privacy, both ends). POST too:
    // HttpURLConnection turns GET+body into POST on the
    // LAN rung (the _peer body rides along).
    if matches!(method, "GET" | "POST")
        && (path.starts_with("/power/logs")
            || path.starts_with("/power/lr-state")
            || path.starts_with("/power/lr-icon")
            || path.starts_with("/power/lr-action")
            || path.starts_with("/power/lr-status")) {
        return fleet_dispatch(method, path, body, ctx,
            peer == PeerClass::Loopback && !via_hs1);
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
            return (404, json!({"error": "metric must be cpu, ram, gpu, vram or disk"}), None);
        }
        let enabled = stats.read().map(|s| s.enabled).unwrap_or(false);
        if !enabled {
            return (200, json!({
                "metric": metric, "enabled": false, "processes": [],
                "note": "PC stats are off on the desktop — turn on \"Share PC stats\" in Settings → Accounts.",
            }), None);
        }
        let mut body = crate::processes::top_processes(metric, 10);
        if metric == "disk" {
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
        return (200, body, None);
    }
    match (method, path) {
        ("GET", "/power/status") => {
            if body["reverse_channel"].as_bool() == Some(true)
                && reverse_log_due() {
                // Keepalive arrives every 45 s; log at most
                // every 10 min or the ring buffer is all
                // keepalives (2026-12-25 field log).
                crate::hap::tstat_log(
                    "outside: reverse channel connected (phone holds HS1 session; find requests push down it)");
            }
            (200, json!({
            "awake": true,
            "machine_id": ctx.machine_id(),
            "hostname": hostname(),
            "os": std::env::consts::OS,
            "version": env!("CARGO_PKG_VERSION"),
            "build_stamp": crate::crash::BUILD_STAMP,
            "served_by": if ctx.service { "service" } else { "desktop" },
            "service_build": if ctx.service {
                json!(crate::crash::BUILD_STAMP) } else { Value::Null },
            "desktop_build": if ctx.service {
                Value::Null } else { json!(crate::crash::BUILD_STAMP) },
            "hibernate": std::env::consts::OS != "macos",
            "reboot": true,
            "service": ctx.service,
            "pre_login": ctx.service,
            "outside": outside_json(ctx),
            "plug": plug_assoc_json(ctx),
            "caps": ["relay_z", "wol_relay"],
            }), None)
        }
        ("GET", "/power/identity") => (200, identity_json(ctx), None),
        // POST too: delta-stats carries a JSON body, and
        // HttpURLConnection silently turns GET+body into POST
        // on the LAN rung — that 404ed every delta poll.
        ("GET" | "POST", "/power/stats") => {
            crate::stats::note_demand();
            // Demand groups (v2.9.0): only groups Companion
            // explicitly asks for are sampled or sent. A
            // basic poll's payload does not grow.
            let fields_mask = crate::hwinfo::parse_fields(body);
            crate::hwinfo::note_demand_mask(fields_mask);
            let mut full = stats.read().map(|s| s.to_json()).unwrap_or_else(|_| json!({"awake": true}));
            if let Some(o) = full.as_object_mut() {
                o.insert("outside".into(), outside_json(ctx));
                o.insert("plug".into(), plug_assoc_json(ctx));
                o.insert("car".into(), car_summary_json());
                o.insert("version".into(),
                    json!(env!("CARGO_PKG_VERSION")));
                // Patch identity (2026-12-28): same-version
                // patches must be tellable apart on the
                // Companion card — build stamp is the patch id.
                o.insert("build_stamp".into(),
                    json!(crate::crash::BUILD_STAMP));
                o.insert("caps".into(), json!(["relay_z"]));
                // Who served stats: service (SYSTEM, PawnIO
                // readable) vs GUI (may lack driver access) —
                // null temps must say which process answered.
                o.insert("served_by".into(), json!(
                    if ctx.service { "service" } else { "desktop" }));
                // GUI owns 18781 but cannot open PawnIO
                // unelevated: merge the service's CPU
                // temp/watts so Companion never sees a
                // silent null while a sensor exists.
                // Always ask the service (2 s cached): even
                // when the GUI measured CPU itself, the
                // payload must name via + service_build
                // instead of unknown/unknown (field
                // 2026-12-28 17:24, 62C/48W measured).
                #[cfg(target_os = "windows")]
                if !ctx.service {
                    if let Some(tok) = ctx.token.as_ref()
                        .and_then(|t| t.read().ok()
                            .map(|t| t.clone())) {
                        match fetch_sensor_stats(&tok) {
                            Ok(sensor) => {
                                let now = std::time::SystemTime::now()
                                    .duration_since(
                                        std::time::UNIX_EPOCH)
                                    .map(|d| d.as_millis() as u64)
                                    .unwrap_or(0);
                                merge_sensor_stats(o, &sensor, now);
                                // Service answered: its build
                                // is known even when the GUI
                                // supplied the reading itself.
                                if let Some(b) =
                                    sensor["build_stamp"].as_str() {
                                    o.insert(
                                        "cpu_sensor_build".into(),
                                        json!(b));
                                }
                            }
                            Err(why) => {
                                let measured = o
                                    .get("cpu_temp_c")
                                    .map(|v| v.is_number())
                                    .unwrap_or(false)
                                    || o["watts"]["cpu"].is_number();
                                if measured {
                                    // GUI measured it; a dead
                                    // sensor port does not make
                                    // the reading unprovenanced.
                                    o.insert(
                                        "cpu_sensor_via".into(),
                                        json!("desktop"));
                                    o.insert(
                                        "cpu_sensor_missing_reason"
                                            .into(), json!(why));
                                } else {
                                    let reason = o
                                        .get("cpu_temp_source")
                                        .and_then(|v| v.as_str())
                                        .unwrap_or("no reading")
                                        .to_string();
                                    o.insert(
                                        "cpu_temp_missing_reason"
                                            .into(), json!(format!(
                                        "desktop: {reason}; service: {why}")));
                                    o.insert(
                                        "cpu_sensor_via".into(),
                                        json!("none"));
                                }
                            }
                        }
                    }
                }
                if o.get("cpu_sensor_via").is_none() {
                    // Serving process measured (or not): name
                    // it, never leave via to default unknown.
                    let measured = o.get("cpu_temp_c")
                        .map(|v| v.is_number()).unwrap_or(false)
                        || o["watts"]["cpu"].is_number();
                    o.insert("cpu_sensor_via".into(), json!(
                        if !measured { "none" }
                        else if ctx.service { "service" }
                        else { "desktop" }));
                }
                {
                    // Transition-only diag: who served, merge
                    // hit/miss, exact sample age on heartbeat,
                    // missing-reason changes (never per poll).
                    let now_ms = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.as_millis() as u64).unwrap_or(0);
                    let sampled = o.get("cpu_temp_sampled_ms")
                        .and_then(|v| v.as_u64()).unwrap_or(0);
                    let age = (sampled > 0)
                        .then(|| now_ms.saturating_sub(sampled));
                    let served = o.get("served_by")
                        .and_then(|v| v.as_str()).unwrap_or("?")
                        .to_string();
                    let via = o.get("cpu_sensor_via")
                        .and_then(|v| v.as_str())
                        .unwrap_or(if ctx.service { "service" }
                                  else { "desktop" }).to_string();
                    let present = o.get("cpu_temp_c")
                        .map(|v| v.is_number()).unwrap_or(false);
                    let throttling = o
                        .get("cpu_thermal_throttling")
                        .and_then(|v| v.as_bool())
                        .map(|b| b.to_string())
                        .unwrap_or_else(|| "unknown".into());
                    let cpu_w = !o["watts"]["cpu"].is_null();
                    let reason = o.get("cpu_temp_missing_reason")
                        .and_then(|v| v.as_str()).unwrap_or("")
                        .to_string();
                    // Sustained naming (patched 2026-12-31):
                    // the transition + 10-minute heartbeat
                    // line carries the measured value and the
                    // service build, not just present/absent,
                    // so a sustained via/service_build is
                    // provable from the log alone. Value and
                    // build stay out of the dedupe key.
                    let temp_c = o.get("cpu_temp_c")
                        .and_then(|v| v.as_f64())
                        .map(|t| format!("{t:.0}"))
                        .unwrap_or_else(|| "none".into());
                    let svc_build = if ctx.service {
                        crate::crash::BUILD_STAMP.to_string()
                    } else {
                        o.get("cpu_sensor_build")
                            .and_then(|v| v.as_str())
                            .unwrap_or("unknown").to_string()
                    };
                    log_sensor_diag(
                        format!("stats|{served}|via={via}|temp={present}|cpu_w={cpu_w}|throttling={throttling}|{}|{reason}",
                            age_bucket(age)),
                        format!("served_by={served} cpu_sensor_via={via} service_build={svc_build} cpu_temp_present={present} cpu_temp_c={temp_c} cpu_watts_present={cpu_w} cpu_thermal_throttling={throttling} sample_age_ms={}{}",
                            age.map(|a| a.to_string())
                                .unwrap_or_else(|| "none".into()),
                            if reason.is_empty() { String::new() }
                            else { format!(" cpu_temp_missing_reason={reason:?}") }));
                }
                // Version handshake: GUI build and service
                // build as separate fields, null = unknown,
                // so an old service is provable from the
                // Companion log alone (2026-12-28).
                {
                    let svc_build = if ctx.service {
                        Some(crate::crash::BUILD_STAMP.to_string())
                    } else {
                        o.get("cpu_sensor_build")
                            .and_then(|v| v.as_str())
                            .map(|v| v.to_string())
                    };
                    o.insert("service_build".into(),
                        svc_build.map(|b| json!(b))
                            .unwrap_or(Value::Null));
                    o.insert("desktop_build".into(),
                        if ctx.service { Value::Null }
                        else { json!(crate::crash::BUILD_STAMP) });
                }
                if fields_mask != crate::hwinfo::BASIC_BIT {
                    o.insert("fields".into(),
                        json!(crate::hwinfo::fields_echo(fields_mask)));
                    let detail =
                        crate::hwinfo::detail_json(fields_mask);
                    // No clone of the whole payload per poll:
                    // the catalog reads the basic map in place.
                    let catalog = crate::hwinfo::sensor_catalog(
                        o, &detail);
                    o.insert("sensors_catalog".into(), catalog);
                    o.insert("detail".into(), detail);
                }
            }
            (200, delta_stats_reply(full, body, fields_mask), None)
        }
        ("POST", "/power/hibernate") | ("POST", "/power/sleep") | ("POST", "/power/reboot") => {
            let action = path.trim_start_matches("/power/").to_string();
            crate::hap::tstat_log(&format!(
                "power: {action} requested via {} ({peer:?} peer)",
                if via_hs1 { "HS1 outside route" } else { "LAN HTTP" }));
            (200, json!({"ok": true, "action": action, "hostname": hostname()}),
             Some(action))
        }
        ("POST", "/power/service-config") if ctx.service => {
            // Desktop -> service sync (token reset / stats toggle /
            // outside toggle), authorized by the current token.
            // Loopback only: this route reconfigures the service,
            // so LAN and HS1 peers never reach it.
            if peer != PeerClass::Loopback || via_hs1 {
                crate::hap::tstat_log("service: config sync REFUSED (not loopback)");
                return (403, json!({"error": "loopback only"}), None);
            }
            match ctx.on_service_config.as_ref().map(|f| f(body)) {
                Some(Ok(())) => {
                    crate::hap::tstat_log("service: config synced from desktop");
                    (200, json!({"ok": true, "service": true}), None)
                }
                Some(Err(e)) => (500, json!({"error": e}), None),
                None => (404, json!({"error": "not a service"}), None),
            }
        }
        // Find My Phone owner routes: the desktop UI asks whoever
        // owns 18781 (itself or the SYSTEM service) to ring /
        // locate, so the outside path runs in the process that
        // holds the manager + sessions. Loopback only.
        ("POST", "/power/find-phone") => {
            if peer != PeerClass::Loopback || via_hs1 {
                return (403, json!({"error": "loopback only"}), None);
            }
            let action = body["action"].as_str().unwrap_or("");
            if action != "ring" && action != "stop" {
                return (404, json!({"error": "action must be ring or stop"}), None);
            }
            let token = body["token"].as_str().unwrap_or("").to_string();
            match find_phone(phone, &token, action) {
                Ok(msg) => (200, json!({"ok": true, "message": msg}), None),
                Err(e) => (502, json!({"error": e}), None),
            }
        }
        ("GET", "/power/find-location") => {
            if peer != PeerClass::Loopback || via_hs1 {
                return (403, json!({"error": "loopback only"}), None);
            }
            // Token rides a header on HTTP; the loopback caller
            // already proved it. Location itself needs the phone
            // token, which the owner holds via the request body
            // convention below (POST form).
            (404, json!({"error": "use POST /power/find-location"}), None)
        }
        ("POST", "/power/find-location") => {
            if peer != PeerClass::Loopback || via_hs1 {
                return (403, json!({"error": "loopback only"}), None);
            }
            let token = body["token"].as_str().unwrap_or("").to_string();
            match phone_location(phone, &token) {
                Ok((lat, lon, acc, time_ms)) => (200, json!({
                    "lat": lat, "lon": lon, "accuracy_m": acc, "time_ms": time_ms,
                }), None),
                Err(e) => (502, json!({"error": e}), None),
            }
        }
        ("POST", "/power/phone-app-result") => {
            // Companion reports the Send-to-phone outcome;
            // authenticated by the pairing token like every
            // dispatch route. Written where LR polls it.
            let id = body["id"].as_str().unwrap_or("");
            let repo = body["repo"].as_str().unwrap_or("");
            let state = body["state"].as_str().unwrap_or("");
            if !crate::fleet::valid_phone_result(id, repo, state) {
                return (400, json!({"error": "bad phone result"}), None);
            }
            crate::hap::tstat_log(&format!(
                "phone-send: outcome from phone repo={repo} state={state}"));
            match crate::fleet::write_phone_result(body) {
                Ok(()) => (200, json!({"ok": true}), None),
                Err(e) => (500, json!({"error": e}), None),
            }
        }
        ("POST", "/power/register-phone") => {
            // Companion tells us where its Find My Phone listener
            // is. Registration also proves a phone is paired,
            // which is what arms outside access in Auto mode.
            crate::outside::note_phone_caps(body);
            let host = body["host"].as_str().unwrap_or("").to_string();
            let port = body["port"].as_u64().unwrap_or(18782) as u16;
            if host.is_empty() {
                (404, json!({"error": "host required"}), None)
            } else {
                let at = now_secs();
                // Registration stability: a fresh home-LAN
                // registration is not overwritten by a tunnel /
                // 464XLAT / public address the phone happens to
                // report while away — that flapped the record
                // between networks and stranded Ring. The
                // registration still proves pairing either way.
                fn is_lan_host(h: &str) -> bool {
                    h.parse::<std::net::Ipv4Addr>()
                        .map(|ip| {
                            let o = ip.octets();
                            ip.is_private() && !ip.is_loopback()
                                // 172.20.x is the OpenVPN/hotspot
                                // tunnel range here, and 100.64/10
                                // is carrier CGNAT — neither is a
                                // LAN address the desktop can ring.
                                && !(o[0] == 172 && o[1] == 20)
                                && !(o[0] == 100 && (64..128).contains(&o[1]))
                        })
                        .unwrap_or(false)
                }
                let keep_existing = phone.read().ok()
                    .and_then(|slot| slot.clone())
                    .map(|(old_host, _, old_at)| {
                        is_lan_host(&old_host) && !is_lan_host(&host) &&
                            old_at.map(|t| at.saturating_sub(t) < 3600)
                                .unwrap_or(false)
                    })
                    .unwrap_or(false);
                if keep_existing {
                    crate::hap::tstat_log(
                        "find-phone: kept existing LAN registration;                          ignored non-LAN registration address");
                } else {
                    if let Ok(mut slot) = phone.write() {
                        *slot = Some((host.clone(), port, Some(at)));
                    }
                    save_phone_at(&ctx.phone_path(), &host, port, at);
                    note_phone_route(if via_hs1 {
                        PhoneRoute::OutsideFirst
                    } else { PhoneRoute::LanFirst });
                    crate::hap::tstat_log(&format!(
                        "find-phone: phone registered at {host}:{port} via {}",
                        if via_hs1 { "HS1" } else { "LAN" }));
                }
                ctx.outside.note_paired();
                (200, json!({"ok": true, "host": host, "port": port, "outside": outside_json(ctx)}), None)
            }
        }

        ("GET", "/power/plugs") => (200, plugs_json(ctx), None),
        ("POST", "/power/plug-association") => {
            // Companion assigns (or clears) the plug powering
            // THIS computer. Stored in plugs.json now; the
            // desktop GUI adopts it into config on its next poll.
            let id = body["plug_id"].as_str().unwrap_or("").trim().to_string();
            let name = body["plug_name"].as_str().unwrap_or("").trim().to_string();
            let mut p = plugs_json(ctx);
            if !id.is_empty() {
                let known = p["plugs"].as_array().map(|a| a.iter()
                    .any(|d| d["id"].as_str() == Some(id.as_str())))
                    .unwrap_or(false);
                if !known {
                    return (404, json!({"error":
                        "that plug is not in this computer's known Smart Life plugs — open Homestead here so it can list them"}), None);
                }
            }
            if let Some(o) = p.as_object_mut() {
                o.insert("associated_id".into(), json!(id));
                o.insert("associated_name".into(), json!(name));
                o.insert("association_pending".into(), json!(true));
                o.insert("updated_at".into(), json!(now_secs()));
            }
            write_json_file(&plugs_file_in(&plug_dir(ctx)), &p);
            crate::hap::tstat_log(&format!(
                "plug: association for this computer set from Companion: {}",
                if id.is_empty() { "none".to_string() } else { name.clone() }));
            (200, json!({"ok": true, "plug_id": id, "plug_name": name}), None)
        }
        ("POST", "/power/wol") => {
            // WoL relay (2027-01-01): Companion on cellular
            // cannot broadcast on the home LAN, so an awake
            // paired Homestead sends the magic packet locally.
            // Auth already gated this dispatch (LAN token /
            // HS1). Only helps if this computer shares a LAN
            // with the target; packet sent != wake proven.
            let mac_raw = body["mac"].as_str().unwrap_or("");
            let host = body["host"].as_str().unwrap_or("").trim().to_string();
            let port = body["port"].as_u64()
                .filter(|p| (1..=65535).contains(p)).unwrap_or(9) as u16;
            let target: String = body["target_name"].as_str().unwrap_or("")
                .chars().filter(|c| !c.is_control()).take(64).collect();
            let Some(mac) = parse_mac(mac_raw) else {
                return (400, json!({"error": "bad MAC address"}), None);
            };
            // Sanitized log: target name + MAC suffix only.
            let suffix = format!("{:02X}:{:02X}", mac[4], mac[5]);
            match send_wol(&mac, &host, port) {
                Ok(dests) => {
                    crate::hap::tstat_log(&format!(
                        "wol relay: magic packet sent for {target} (mac ..{suffix}) to {dests} destination(s) on this LAN — wake not proven until it answers"));
                    (200, json!({
                        "ok": true, "sent": true,
                        "executor": hostname(),
                        "destinations": dests,
                        "note": "magic packet sent on this computer's LAN; wake is proven only when the target answers",
                    }), None)
                }
                Err(e) => {
                    crate::hap::tstat_log(&format!(
                        "wol relay: send failed for {target} (mac ..{suffix}): {e}"));
                    (500, json!({"error": format!("magic packet send failed: {e}")}), None)
                }
            }
        }
        ("POST", "/power/plug-cycle") => {
            // Ask THIS (awake, executor) computer to cycle a plug:
            // off, wait 5 s, on. The desktop GUI watcher runs it
            // with its Tuya session; poll GET for status.
            let id = body["plug_id"].as_str().unwrap_or("").trim().to_string();
            let name = body["plug_name"].as_str().unwrap_or("").trim().to_string();
            let target = body["target_name"].as_str().unwrap_or("").trim().to_string();
            if id.is_empty() {
                return (404, json!({"error": "plug_id required"}), None);
            }
            let p = plugs_json(ctx);
            let known = p["plugs"].as_array().map(|a| a.iter()
                .any(|d| d["id"].as_str() == Some(id.as_str())))
                .unwrap_or(false);
            if !known {
                return (404, json!({"error":
                    "that plug is not in this computer's known Smart Life plugs — open Homestead here so it can list them"}), None);
            }
            let cycle_id = format!("{}-{}", now_secs(), std::process::id());
            let req = json!({
                "id": cycle_id, "plug_id": id, "plug_name": name,
                "target_name": target, "status": "pending",
                "message": "Waiting for Homestead on this computer to run it",
                "requested_at": now_secs(), "updated_at": now_secs(),
            });
            write_json_file(&plug_cycle_file_in(&plug_dir(ctx)), &req);
            crate::hap::tstat_log(&format!(
                "plug: power-cycle requested via Companion for {name} (target {target}) — off, 5s, on"));
            (200, json!({"ok": true, "id": cycle_id, "status": "pending"}), None)
        }
        ("GET", "/power/plug-cycle") => {
            let cur = read_json_file(&plug_cycle_file_in(&plug_dir(ctx)))
                .unwrap_or_else(|| json!({"status": "none"}));
            (200, cur, None)
        }
        ("GET" | "POST", _) => (404, json!({"error": "not found"}), None),
        _ => (405, json!({"error": "method not allowed"}), None),
    }
}

fn handle(
    mut stream: TcpStream,
    token: Arc<RwLock<String>>,
    stats: Arc<RwLock<crate::stats::PcStats>>,
    phone: PhoneAddr,
    ctx: Arc<PowerContext>,
) {
    // Peer classification first: public peers get HS1 only.
    // Plain HTTP from the internet is silently refused — no
    // banner, no 401, nothing to fingerprint. Private/loopback
    // peers keep LAN HTTP exactly as before.
    let peer_addr = stream.peer_addr().ok();
    let peer_class = peer_addr
        .map(|a| crate::outside::classify(a.ip()))
        .unwrap_or(crate::outside::PeerClass::Public);
    // Inbound proof marker, transition-only: which class
    // of peer last reached the listener (loopback health
    // probe vs LAN phone vs public HS1), so "awake but
    // unreachable" separates no-inbound from bad-inbound.
    {
        use std::sync::atomic::{AtomicU8, Ordering};
        static LAST_PEER_CLASS: AtomicU8 = AtomicU8::new(255);
        let code = match peer_class {
            crate::outside::PeerClass::Loopback => 0,
            crate::outside::PeerClass::Private => 1,
            crate::outside::PeerClass::Public => 2,
        };
        if LAST_PEER_CLASS.swap(code, Ordering::SeqCst) != code {
            crate::hap::tstat_log(&format!(
                "power: inbound peer class -> {peer_class:?} (listener proof)"));
        }
    }
    let mut peek = [0u8; 4];
    let peeked = stream.peek(&mut peek).unwrap_or(0);
    if peeked == 4 && &peek == crate::outside::MAGIC {
        if let Some(peer) = peer_addr {
            crate::outside::handle_tcp(stream, peer);
        }
        return;
    }
    if peer_class == crate::outside::PeerClass::Public {
        crate::hap::tstat_log(&format!(
            "power: plain HTTP from public peer {} refused silently (HS1 only outside)",
            peer_addr.map(|a| a.ip().to_string()).unwrap_or_default()));
        return; // drop: silent refusal
    }
    // HTTP/1.1 keep-alive: Companion polls stats ~1/s over LAN;
    // one pooled connection replaces a TCP handshake per poll.
    // Idle pooled connections time out in 30 s; the client
    // retries a GET once on a reused-but-dead connection.
    // Auth is checked on EVERY request, keep-alive or not.
    let mut first_request = true;
    loop {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(
        if first_request { 5 } else { 30 })));
    first_request = false;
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
    if raw.is_empty() { return; } // pooled connection idled out
    let req = String::from_utf8_lossy(&raw).to_string();
    let mut lines = req.lines();
    let first = lines.next().unwrap_or("");
    let mut parts = first.split_whitespace();
    let method = parts.next().unwrap_or("").to_string();
    let path = parts.next().unwrap_or("").to_string();
    let header = |name: &str| -> String {
        req.lines()
            .find_map(|l| {
                let (n, value) = l.split_once(':')?;
                if n.trim().eq_ignore_ascii_case(name) {
                    Some(value.trim().to_string())
                } else {
                    None
                }
            })
            .unwrap_or_default()
    };
    let bearer = header("authorization")
        .strip_prefix("Bearer ")
        .map(|s| s.trim().to_string())
        .unwrap_or_default();
    let request_id = header("x-homestead-request-id");
    let keep_alive = !header("connection")
        .eq_ignore_ascii_case("close");
    let body_text = req.split("\r\n\r\n").nth(1).unwrap_or("");
    let mut body: Value = serde_json::from_str(body_text).unwrap_or(Value::Null);
    // Peer identity header (LAN/VPN rungs) folds into the
    // body so dispatch logs it the same as HS1/relay _peer.
    let peer_header = header("x-homestead-peer");
    if !peer_header.is_empty() {
        if !body.is_object() { body = json!({}); }
        if let Some(o) = body.as_object_mut() {
            o.entry("_peer_header")
                .or_insert_with(|| json!(peer_header));
        }
    }
    let expected = token.read().map(|t| t.clone()).unwrap_or_default();
    if !token_matches(&bearer, &expected) {
        crate::hap::tstat_log(&format!("power: {method} {path} REFUSED (bad token)"));
        reply(&mut stream, 401, &json!({"error": "unauthorized — pair the phone again"}));
        return; // bad token: never keep the connection
    }
    let (status, resp_body, action) = dispatch(
        &method, &path, &body, peer_class, false,
        if request_id.is_empty() { None } else { Some(&request_id) },
        &stats, &phone, &ctx,
    );
    // Request log (path/status/auth only, never the token or
    // body): a 404 here is provable from diagnostics instead
    // of guessed at. Stats successes throttle to 1/min — the
    // 1 s poll would drown the log; failures always log.
    {
        use std::sync::atomic::{AtomicU64, Ordering};
        static LAST_STATS_LOG: AtomicU64 = AtomicU64::new(0);
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs()).unwrap_or(0);
        let stats_ok = status == 200 && path == "/power/stats";
        if !stats_ok
            || now.saturating_sub(LAST_STATS_LOG.load(Ordering::Relaxed)) >= 60
        {
            if stats_ok { LAST_STATS_LOG.store(now, Ordering::Relaxed); }
            let safe_path: String = path.chars().take(80).collect();
            crate::hap::tstat_log(&format!(
                "power: {method} {safe_path} -> {status} (auth ok, {peer_class:?})"));
        }
    }
    reply_keep(&mut stream, status, &resp_body, keep_alive);
    if let Some(action) = action {
        // Act after the reply is on its way so the phone can
        // confirm before the machine goes down.
        std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(800));
            if let Err(e) = run_power_action(&action) {
                eprintln!("power endpoint: {e}");
            }
        });
    }
    if !keep_alive { return; }
    } // keep-alive loop
}

/// Takeover-failure backoff shared across rebinds: each
/// rebind spawns a fresh watchdog, so a per-thread retry
/// loop restarted the service every ~2 min forever when
/// takeover kept failing (field 2026-12-28 22:29-22:32).
/// Failures double the wait 5 min -> 60 min cap; a verified
/// takeover clears it.
static TAKEOVER_NEXT_TRY_MS: std::sync::atomic::AtomicU64 =
    std::sync::atomic::AtomicU64::new(0);
static TAKEOVER_FAILURES: std::sync::atomic::AtomicU32 =
    std::sync::atomic::AtomicU32::new(0);

pub fn takeover_backoff_secs(failures: u32) -> u64 {
    if failures == 0 { return 0; }
    (300u64 << (failures - 1).min(4)).min(3600)
}

fn note_takeover_failure() {
    use std::sync::atomic::Ordering;
    let n = TAKEOVER_FAILURES.fetch_add(1, Ordering::SeqCst) + 1;
    let wait = takeover_backoff_secs(n);
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64).unwrap_or(0);
    TAKEOVER_NEXT_TRY_MS.store(now + wait * 1000, Ordering::SeqCst);
    crate::hap::tstat_log(&format!(
        "power: takeover failure #{n} — next service restart attempt in {wait}s"));
}

fn takeover_backoff_remaining_secs() -> u64 {
    use std::sync::atomic::Ordering;
    let next = TAKEOVER_NEXT_TRY_MS.load(Ordering::SeqCst);
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64).unwrap_or(0);
    next.saturating_sub(now) / 1000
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
///
/// Listens on [::]:18781 and 0.0.0.0:18781 (whichever bind;
/// Windows/macOS v6 sockets are v6-only, Linux dual-stack makes
/// one redundant). Whoever binds owns outside access too: the
/// manager (mapping, presence, HS1/UDP, offers) starts here,
/// never in the yielding process.
pub fn start_power_server_ctx(
    token: Arc<RwLock<String>>,
    stats: Arc<RwLock<crate::stats::PcStats>>,
    phone: PhoneAddr,
    ctx: PowerContext,
    retry_bind: bool,
) {
    let mut ctx = ctx;
    ctx.token = Some(token.clone());
    let ctx = Arc::new(ctx);
    refresh_phone_registration(&phone);
    if let Some(addr) = load_phone_at(&ctx.phone_path()) {
        ctx.outside.note_paired();
        if let Ok(mut slot) = phone.write() {
            if slot.is_none() { *slot = Some(addr); }
        }
    }
    std::thread::spawn(move || {
        let mut bind_attempts: u32 = 0;
        let listeners = loop {
            let mut bound: Vec<TcpListener> = Vec::new();
            if let Ok(l) = TcpListener::bind(("0.0.0.0", POWER_PORT)) {
                bound.push(l);
            }
            if let Ok(l) = TcpListener::bind((std::net::Ipv6Addr::UNSPECIFIED, POWER_PORT)) {
                bound.push(l);
            }
            if !bound.is_empty() {
                break bound;
            }
            bind_attempts += 1;
            // Log the first failure and then every ~5 minutes,
            // not every retry: a service installed mid-session
            // used to spam the log every 5 s for minutes.
            if bind_attempts == 1 || bind_attempts % 60 == 0 {
                crate::hap::tstat_log(&format!(
                    "power: bind {POWER_PORT} failed (attempt {bind_attempts}){}",
                    if retry_bind { " — desktop likely owns it; retrying" }
                    else { " — yielding to whoever owns it (service?)" }));
            }
            if !retry_bind { return; }
            // Fast takeover at first, then back off.
            // 5 s always: a 30 s retry sleep plus TIME_WAIT
            // after the GUI releases 18781 outran the 60 s
            // takeover verify, so the GUI rebound and the
            // restart loop repeated (2026-12-28 22:29).
            std::thread::sleep(Duration::from_secs(5));
        };
        crate::hap::tstat_log(&format!(
            "power: listening on {POWER_PORT} ({} listener(s) [{}], {}) bind=0.0.0.0+[::] advertised_lan={} firewall[{}]",
            listeners.len(),
            listeners.iter()
                .map(|l| l.local_addr()
                    .map(|a| a.to_string())
                    .unwrap_or_else(|_| "?".into()))
                .collect::<Vec<_>>().join(","),
            if ctx.service { "SYSTEM service, pre-login" } else { "desktop" },
            crate::outside::mask_endpoint(
                &lan_ip().map(|h| (h, POWER_PORT))),
            crate::pairing::firewall_rule_status()));
        // Outside manager: mapping/presence/HS1 for the owner.
        {
            let dispatch_stats = stats.clone();
            let dispatch_phone = phone.clone();
            let dispatch_ctx = ctx.clone();
            let dispatch: crate::outside::DispatchFn = Arc::new(
                move |method, path, body, peer, via_hs1, request_id| {
                    dispatch(method, path, body, peer, via_hs1, request_id,
                             &dispatch_stats, &dispatch_phone, &dispatch_ctx)
                });
            crate::outside::start_manager(
                token.clone(), ctx.outside.clone(), dispatch, ctx.machine_id());
        }
        // Desktop holding the port while the SYSTEM service is
        // running means the service is locked out retrying its
        // bind and stats come from the GUI, which may not open
        // PawnIO (server temps null, 2026-12-28, despite the
        // startup yield wait — the GUI had bound as fallback or
        // predated it). Release the port so the service takes
        // over; it retries every 5-30 s.
        let release = Arc::new(AtomicBool::new(false));
        #[cfg(target_os = "windows")]
        if !ctx.service {
            let release = release.clone();
            let rebind_token = token.clone();
            let rebind_stats = stats.clone();
            let rebind_phone = phone.clone();
            let rebind_ctx = (*ctx).clone();
            std::thread::spawn(move || {
                // After releasing, prove the service took
                // over; if nobody answers, rebind — a wedged
                // service must not leave 18781 dead while
                // the GUI looks healthy (2026-12-28).
                let verify_takeover = |release: &Arc<AtomicBool>| {
                    // 150 s: TIME_WAIT on the released port
                    // can block the service bind for ~2 min.
                    for probe in 0..30 {
                        std::thread::sleep(Duration::from_secs(5));
                        let waited_s = (probe + 1) * 5;
                        let tok = rebind_token.read()
                            .map(|t| t.clone()).unwrap_or_default();
                        match probe_service_ex(&tok) {
                            ProbeVerdict::Service => {
                                crate::hap::tstat_log(&format!(
                                    "power: service takeover verified after ~{waited_s}s — service answers 18781"));
                            TAKEOVER_FAILURES.store(0,
                                std::sync::atomic::Ordering::SeqCst);
                            TAKEOVER_NEXT_TRY_MS.store(0,
                                std::sync::atomic::Ordering::SeqCst);
                                return;
                            }
                            ProbeVerdict::TokenMismatch => {
                                crate::hap::tstat_log(&format!(
                                    "power: service took 18781 after ~{waited_s}s but REJECTS pairing token — healing via elevated resync"));
                                std::thread::spawn(|| {
                                    crate::service::heal_token_mismatch();
                                });
                                return;
                            }
                            _ => {}
                        }
                    }
                    crate::hap::tstat_log(
                        "power: service did NOT take over 18781 within 150s of release — desktop rebinding as fallback, takeover backed off");
                    note_takeover_failure();
                    // Crash-report treatment: a takeover
                    // failure drops a diagnostics copy in
                    // Downloads for upload (throttled to
                    // once a day inside the exporter).
                    let _ = crate::crash::export_diagnostics(
                        "service-takeover-failure", true);
                    let _ = release;
                    start_power_server_ctx(
                        rebind_token.clone(),
                        rebind_stats.clone(),
                        rebind_phone.clone(),
                        rebind_ctx.clone(), false);
                };
                // Grace: a service still starting after an update
                // gets its chance via the startup yield first.
                std::thread::sleep(Duration::from_secs(15));
                let mut last_state = None;
                loop {
                    let state = crate::service::service_state();
                    if last_state != Some(state) {
                        crate::hap::tstat_log(&format!(
                            "power: desktop owns 18781, SCM service state={state:?}"));
                        last_state = Some(state);
                    }
                    match state {
                        crate::service::ServiceState::Running => {
                            let backoff =
                                takeover_backoff_remaining_secs();
                            if backoff > 0 {
                                crate::hap::tstat_log(&format!(
                                    "power: takeover backed off {backoff}s — desktop keeps 18781 and merges service sensors"));
                                std::thread::sleep(
                                    Duration::from_secs(
                                        backoff.min(300)));
                                continue;
                            }
                            // Sensor port healthy = service is
                            // alive and bind-retrying 18781;
                            // restarting it only risks wedging
                            // a working service (and its PawnIO
                            // readings). Just release.
                            let tok = rebind_token.read()
                                .map(|t| t.clone())
                                .unwrap_or_default();
                            if matches!(
                                probe_sensor_port(&tok),
                                ProbeVerdict::Service) {
                                crate::hap::tstat_log(
                                    "power: service sensor port healthy — releasing 18781 without restarting service");
                                crate::outside::stop_manager();
                                release.store(true, Ordering::SeqCst);
                                verify_takeover(&release);
                                return;
                            }
                            // GUI owns it and the sensor port
                            // is silent too: restart service
                            // so a fresh process bind-retries,
                            // then release (releasing to a
                            // wedged service = nobody serves).
                            crate::hap::tstat_log(&format!(
                                "power: SYSTEM service running but desktop owns 18781 — restarting service, then releasing port for takeover (attempt after {} failure(s), backoff {}s)",
                                TAKEOVER_FAILURES.load(
                                    std::sync::atomic::Ordering::SeqCst),
                                takeover_backoff_remaining_secs()));
                            let ok = crate::service::
                                try_restart_service();
                            crate::hap::tstat_log(&format!(
                                "power: service restart {}",
                                if ok { "accepted" }
                                else { "FAILED — keeping 18781 and merging service sensors; retry in 5 min" }));
                            if !ok {
                                // Releasing to a service that
                                // did not restart = nobody
                                // serves and the GUI never
                                // rebinds. Keep serving, back
                                // off (5 min doubling to 1 h)
                                // instead of hammering sc stop /
                                // hard-stop every 5 min forever
                                // while CPU temp stays null.
                                note_takeover_failure();
                                std::thread::sleep(
                                    Duration::from_secs(30));
                                continue;
                            }
                            crate::outside::stop_manager();
                            release.store(true, Ordering::SeqCst);
                            verify_takeover(&release);
                            return;
                        }
                        crate::service::ServiceState::Stopped => {
                            let backoff =
                                takeover_backoff_remaining_secs();
                            if backoff > 0 {
                                std::thread::sleep(
                                    Duration::from_secs(
                                        backoff.min(300)));
                                continue;
                            }
                            // Nobody else will start it: GUI
                            // serving means no PawnIO CPU
                            // temp/watts. Users hold start
                            // rights in the DACL; try, log,
                            // then release once it runs.
                            let ok =
                                crate::service::try_start_service();
                            crate::hap::tstat_log(&format!(
                                "power: service installed but stopped — sc start {}",
                                if ok { "accepted" } else { "FAILED (DACL?) — keeping 18781, backing off" }));
                            if !ok {
                                note_takeover_failure();
                                std::thread::sleep(
                                    Duration::from_secs(30));
                                continue;
                            }
                            if ok {
                                // Fresh service is bind-retrying;
                                // release straight to it instead
                                // of restarting it next pass.
                                std::thread::sleep(
                                    Duration::from_secs(5));
                                crate::outside::stop_manager();
                                release.store(true, Ordering::SeqCst);
                                verify_takeover(&release);
                                return;
                            }
                            std::thread::sleep(
                                Duration::from_secs(30));
                            continue;
                        }
                        crate::service::ServiceState::NotInstalled => {
                            // Recheck instead of giving up for
                            // the process life: installing the
                            // service later (Settings repair)
                            // must still take over + serve
                            // PawnIO temps without a GUI restart.
                            std::thread::sleep(
                                Duration::from_secs(300));
                            continue;
                        }
                        crate::service::ServiceState::Unknown => {}
                    }
                    std::thread::sleep(Duration::from_secs(30));
                }
            });
        }
        // Listener health self-check: loopback identity
        // probe with our own token. Three silent misses =
        // wedged accept loop (LAN timeouts, healthy UI):
        // service exits for SCM restart (its watchdog),
        // GUI rebinds fresh listeners.
        {
            let health_token = token.clone();
            let health_stats = stats.clone();
            let health_phone = phone.clone();
            let health_ctx = (*ctx).clone();
            let health_release = release.clone();
            let is_service = ctx.service;
            std::thread::spawn(move || {
                std::thread::sleep(Duration::from_secs(60));
                let mut misses = 0;
                // LAN self-probe state (transition-logged):
                // loopback answering proves the accept loop,
                // not that LAN peers can reach us — macOS
                // Application Firewall / AP isolation drop
                // inbound while loopback stays healthy
                // (awake Mac, phone LAN timeout, 2026-12-30).
                let mut lan_probe_state: Option<String> = None;
                loop {
                    if health_release.load(Ordering::SeqCst) {
                        return; // released to service on purpose
                    }
                    let tok = health_token.read()
                        .map(|t| t.clone()).unwrap_or_default();
                    match probe_service_ex(&tok) {
                        ProbeVerdict::Service
                        | ProbeVerdict::Desktop => { misses = 0; }
                        verdict => {
                            misses += 1;
                            crate::hap::tstat_log(&format!(
                                "power: listener health probe miss {misses}/3 verdict={verdict:?} served_by={}",
                                if is_service { "service" }
                                else { "desktop" }));
                            if misses >= 3 {
                                if is_service {
                                    crate::hap::tstat_log(
                                        "power: service listener wedged — exiting for SCM restart");
                                    std::process::exit(1);
                                }
                                crate::hap::tstat_log(
                                    "power: desktop listener wedged — rebinding 18781");
                                health_release.store(
                                    true, Ordering::SeqCst);
                                std::thread::sleep(
                                    Duration::from_secs(1));
                                start_power_server_ctx(
                                    health_token.clone(),
                                    health_stats.clone(),
                                    health_phone.clone(),
                                    health_ctx.clone(), false);
                                return;
                            }
                        }
                    }
                    // Self-probe via our own advertised LAN
                    // address (identity, our token). A silent
                    // verdict here + healthy loopback + phone
                    // timeouts points at OS firewall / AP
                    // isolation, not sleep or a dead listener.
                    if let Some(lan) = lan_ip() {
                        let verdict = probe_at(&lan, &tok);
                        let state = format!(
                            "{verdict:?} via {}",
                            crate::outside::mask_host(&lan));
                        if lan_probe_state.as_deref()
                            != Some(state.as_str()) {
                            crate::hap::tstat_log(&format!(
                                "power: LAN self-probe {state} (loopback probe misses={misses}){}",
                                if verdict == ProbeVerdict::Silent {
                                    " — inbound LAN may be blocked (OS firewall/AP isolation) even though this machine is awake"
                                } else { "" }));
                            lan_probe_state = Some(state);
                        }
                    }
                    std::thread::sleep(Duration::from_secs(30));
                }
            });
        }
        for listener in listeners {
            let token = token.clone();
            let stats = stats.clone();
            let phone = phone.clone();
            let ctx = ctx.clone();
            let release = release.clone();
            let _ = listener.set_nonblocking(true);
            std::thread::spawn(move || {
                loop {
                    if release.load(Ordering::SeqCst) {
                        crate::hap::tstat_log(
                            "power: desktop listener released 18781 to SYSTEM service");
                        return;
                    }
                    match listener.accept() {
                        Ok((s, _)) => {
                            // Accepted sockets can inherit the
                            // listener's nonblocking mode (Windows);
                            // the handler does blocking reads.
                            let _ = s.set_nonblocking(false);
                            let token = token.clone();
                            let stats = stats.clone();
                            let phone = phone.clone();
                            let ctx = ctx.clone();
                            std::thread::spawn(move || handle(s, token, stats, phone, ctx));
                        }
                        Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                            std::thread::sleep(Duration::from_millis(200));
                        }
                        Err(_) => std::thread::sleep(Duration::from_millis(100)),
                    }
                }
            });
        }
    });
}

/// Is something already answering the power endpoint, and is it
/// the SYSTEM service? Desktop uses this at startup to yield the
/// port to the service instead of racing it. Token-authorized
/// identity probe on loopback; None = nobody answered.
/// Who owns 18781, judged from the identity probe.
/// TokenMismatch is its own verdict: the old probe parsed
/// a 401 {"error":"unauthorized"} as service=false, so the
/// GUI yielded to a service that was rejecting the pairing
/// token and Companion read "unreachable" forever while
/// the desktop looked healthy (field 2026-12-28 16:14).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ProbeVerdict {
    Service, Desktop, TokenMismatch, Silent,
}

/// Pure verdict from HTTP status + body.
pub fn probe_verdict(status: u16, body: &Value) -> ProbeVerdict {
    match status {
        401 | 403 => ProbeVerdict::TokenMismatch,
        200 if body["service"].as_bool() == Some(true) =>
            ProbeVerdict::Service,
        200 => ProbeVerdict::Desktop,
        _ => ProbeVerdict::Silent,
    }
}

pub fn probe_service_ex(token: &str) -> ProbeVerdict {
    probe_at("127.0.0.1", token)
}

/// Identity probe at a specific host (loopback or our own
/// advertised LAN address for the self-probe above).
pub fn probe_at(host: &str, token: &str) -> ProbeVerdict {
    let addr: std::net::SocketAddr =
        match format!("{host}:{POWER_PORT}").parse() {
            Ok(a) => a,
            Err(_) => return ProbeVerdict::Silent,
        };
    let Ok(mut stream) = TcpStream::connect_timeout(
        &addr, Duration::from_millis(700)) else {
        return ProbeVerdict::Silent;
    };
    let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
    let req = format!(
        "GET /power/identity HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer {token}\r\nConnection: close\r\n\r\n");
    if stream.write_all(req.as_bytes()).is_err() {
        return ProbeVerdict::Silent;
    }
    let mut resp = String::new();
    if stream.read_to_string(&mut resp).is_err() {
        return ProbeVerdict::Silent;
    }
    let status: u16 = resp.split_whitespace().nth(1)
        .and_then(|c| c.parse().ok()).unwrap_or(0);
    let body: Value = resp.split("\r\n\r\n").nth(1)
        .and_then(|b| serde_json::from_str(b).ok())
        .unwrap_or(Value::Null);
    probe_verdict(status, &body)
}

/// Pure verdict for the service sensor port (127.0.0.1:18786).
pub fn sensor_probe_verdict(status: u16, body: &Value) -> ProbeVerdict {
    match status {
        401 | 403 => ProbeVerdict::TokenMismatch,
        200 if body["served_by"].as_str() == Some("service") =>
            ProbeVerdict::Service,
        _ => ProbeVerdict::Silent,
    }
}

/// Self-watchdog probe for the service sensor listener so a
/// wedged 18786 restarts the service even while the GUI owns 18781.
pub fn probe_sensor_port(token: &str) -> ProbeVerdict {
    let Ok(addr) = format!("127.0.0.1:{SENSOR_PORT}")
        .parse::<std::net::SocketAddr>() else {
        return ProbeVerdict::Silent;
    };
    let Ok(mut stream) = TcpStream::connect_timeout(
        &addr, Duration::from_millis(700)) else {
        return ProbeVerdict::Silent;
    };
    let _ = stream.set_read_timeout(Some(Duration::from_millis(1500)));
    let req = format!(
        "GET /power/sensor-stats HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer {token}\r\nConnection: close\r\n\r\n");
    if stream.write_all(req.as_bytes()).is_err() {
        return ProbeVerdict::Silent;
    }
    let Ok(resp) = read_http_response(&mut stream) else {
        return ProbeVerdict::Silent;
    };
    let status: u16 = resp.split_whitespace().nth(1)
        .and_then(|c| c.parse().ok()).unwrap_or(0);
    let body: Value = resp.split("\r\n\r\n").nth(1)
        .and_then(|b| serde_json::from_str(b).ok())
        .unwrap_or(Value::Null);
    sensor_probe_verdict(status, &body)
}

pub fn probe_service(token: &str) -> Option<bool> {
    match probe_service_ex(token) {
        ProbeVerdict::Service => Some(true),
        ProbeVerdict::Desktop => Some(false),
        // Mismatch/silent: caller must not yield on this.
        ProbeVerdict::TokenMismatch | ProbeVerdict::Silent => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_dispatch_ctx() -> (Arc<RwLock<crate::stats::PcStats>>, PhoneAddr, Arc<PowerContext>) {
        let stats = Arc::new(RwLock::new(crate::stats::PcStats::default()));
        let phone: PhoneAddr = Arc::new(RwLock::new(None));
        let ctx = Arc::new(PowerContext::default());
        (stats, phone, ctx)
    }



    #[test]
    fn takeover_backoff_doubles_and_caps() {
        assert_eq!(takeover_backoff_secs(0), 0);
        assert_eq!(takeover_backoff_secs(1), 300);
        assert_eq!(takeover_backoff_secs(2), 600);
        assert_eq!(takeover_backoff_secs(3), 1200);
        assert_eq!(takeover_backoff_secs(4), 2400);
        assert_eq!(takeover_backoff_secs(5), 3600);
        assert_eq!(takeover_backoff_secs(99), 3600);
    }

    #[test]
    fn peer_identity_and_logs_bound_and_sanitize() {
        // Handshake: full identity, header fallback, and
        // explicit unknown for an older Companion.
        let body = json!({"_peer": {"version": "0.13.0",
            "code": 21, "build": "1798490000-abc1234",
            "platform": "android"}});
        assert_eq!(peer_identity_label(&body),
            "companion version=0.13.0 code=21 build=1798490000-abc1234 platform=android");
        assert!(peer_identity_label(&json!({}))
            .contains("version=unknown"));
        // Loopback self-probe is not an older Companion.
        assert!(peer_identity_label_from(&json!({}), true)
            .contains("loopback self-probe"));
        assert!(!peer_identity_label_from(&json!({}), true)
            .contains("older Companion"));
        assert!(peer_identity_label(&json!({"_peer_header":
            "HomesteadCompanion/0.12.0+20"}))
            .contains("HomesteadCompanion/0.12.0+20"));
        // Log injection through peer fields is stripped.
        let evil = json!({"_peer": {"version": "x\nFAKE LOG",
            "platform": "android"}});
        assert!(!peer_identity_label(&evil).contains("\n"));
        // Line bound: default/cap/floor/garbage.
        assert_eq!(logs_line_bound("/power/logs"), 300);
        assert_eq!(logs_line_bound("/power/logs?lines=50"), 50);
        assert_eq!(logs_line_bound("/power/logs?lines=99999"), 1000);
        assert_eq!(logs_line_bound("/power/logs?lines=0"), 1);
        assert_eq!(logs_line_bound("/power/logs?lines=abc"), 300);
        // Logs text: header names computer + both builds,
        // newest lines only, secrets/IPs sanitized out.
        let sections = (0..500).map(|i| format!(
            "12:00:00 event {i} token=sekrit peer 192.168.1.50"))
            .collect::<Vec<_>>().join("\n");
        let (text, kept, total) = build_logs_text(
            "DESKTOP-TEST", "service", None, Some("b-svc"),
            "2026-12-28 15:40:00", &sections, 300);
        assert_eq!((kept, total), (300, 500));
        assert!(text.starts_with("health: app=Homestead "), "{text}");
        assert!(text.contains(
            "Homestead desktop logs — DESKTOP-TEST"));
        assert!(text.contains("desktop_build=unknown"));
        assert!(text.contains("service_build=b-svc"));
        assert!(text.contains("event 499"));
        assert!(!text.contains("event 199 "));
        assert!(!text.contains("sekrit"));
        assert!(!text.contains("192.168.1.50"));
        // Auth primitive the endpoint rides on.
        assert!(token_matches("abc", "abc"));
        assert!(!token_matches("abd", "abc"));
        assert!(!token_matches("", "abc"));
    }
    #[test]
    fn plugs_cache_stamp_decision() {
        let path = std::path::Path::new("/x/plugs.json");
        let stamp = Some((std::time::SystemTime::UNIX_EPOCH, 42));
        assert!(plugs_cache_fresh(Some((path, stamp)), path, stamp));
        // Changed size or path re-reads; missing file is a
        // stamp too (appearing later must be picked up).
        assert!(!plugs_cache_fresh(Some((path, stamp)), path,
            Some((std::time::SystemTime::UNIX_EPOCH, 43))));
        assert!(!plugs_cache_fresh(Some((path, None)), path, stamp));
        assert!(plugs_cache_fresh(Some((path, None)), path, None));
        assert!(!plugs_cache_fresh(None, path, stamp));
    }

    #[test]
    fn probe_verdict_names_token_mismatch() {
        // Field 2026-12-28: a 401 identity reply parsed as
        // "another Homestead owns 18781", the GUI yielded,
        // and Companion was unreachable while the desktop
        // looked healthy. 401 is its own verdict now.
        assert_eq!(probe_verdict(401,
            &json!({"error": "unauthorized"})),
            ProbeVerdict::TokenMismatch);
        assert_eq!(probe_verdict(200,
            &json!({"service": true})), ProbeVerdict::Service);
        assert_eq!(probe_verdict(200,
            &json!({"service": false})), ProbeVerdict::Desktop);
        assert_eq!(probe_verdict(0, &Value::Null),
            ProbeVerdict::Silent);
    }

    #[test]
    fn fleet_dispatch_rejects_unknown_and_unconfirmed() {
        use crate::outside::PeerClass;
        let (stats, phone, ctx) = test_dispatch_ctx();
        let call = |method: &str, path: &str, body: Value| {
            dispatch(method, path, &body,
                PeerClass::Private, false, None,
                &stats, &phone, &ctx)
        };
        // Unknown slug: 400, distinct from not-found.
        let (status, body, _) = call("GET",
            "/power/logs?app=../evil", json!({}));
        assert_eq!(status, 400);
        assert_eq!(body["error"], "unknown_app");
        // No path parameter, ever.
        let (status, body, _) = call("GET",
            "/power/logs?app=picket&path=/etc/passwd", json!({}));
        assert_eq!(status, 400);
        assert_eq!(body["error"], "path_not_allowed");
        // Phone/web-only app: honest 404 app_log_not_found.
        let (status, body, _) = call("GET",
            "/power/logs?app=toolbox", json!({}));
        assert_eq!(status, 404);
        assert_eq!(body["error"], "app_log_not_found");
        // Catalog: metadata only, app field validated shape.
        let (status, body, _) = call("GET",
            "/power/logs?catalog=1", json!({}));
        assert_eq!(status, 200);
        assert!(body["apps"].as_array().unwrap().len() >= 11);
        // LR actions: allowlist + confirm gate + id shape.
        let (status, body, _) = call("POST", "/power/lr-action",
            json!({"action": "shell", "app": "picket",
                   "id": "x1"}));
        assert_eq!(status, 400);
        assert_eq!(body["error"], "unknown_action");
        let (status, body, _) = call("POST", "/power/lr-action",
            json!({"action": "uninstall", "app": "picket",
                   "id": "x2"}));
        assert_eq!(status, 400);
        assert_eq!(body["error"], "confirm_required");
        let (status, body, _) = call("POST", "/power/lr-action",
            json!({"action": "update", "app": "../evil",
                   "id": "x3"}));
        assert_eq!(status, 400);
        assert_eq!(body["error"], "unknown_app");
        let (status, _, _) = call("GET",
            "/power/lr-status?id=../evil", json!({}));
        assert_eq!(status, 400);
        // lr-state always answers with honest installed flag.
        let (status, body, _) = call("GET",
            "/power/lr-state", json!({}));
        assert_eq!(status, 200);
        assert!(body["lr"]["installed"].is_boolean());
    }

    #[test]
    fn sensor_diag_logs_transitions_and_heartbeat_only() {
        assert!(sensor_diag_due(None, "a", 0));
        assert!(!sensor_diag_due(Some("a"), "a", 599));
        assert!(sensor_diag_due(Some("a"), "a", 600));
        assert!(sensor_diag_due(Some("a"), "b", 1));
        assert_eq!(age_bucket(None), "no-sample");
        assert_eq!(age_bucket(Some(5_000)), "age<=5s");
        assert_eq!(age_bucket(Some(20_000)), "age<=20s");
        assert_eq!(age_bucket(Some(20_001)), "age>20s");
        // Independent channels must not reset each other's throttle.
        let mut state = std::collections::HashMap::new();
        assert!(channel_log_due(&mut state, "sensor-fetch", "err1".into(), 100));
        assert!(channel_log_due(&mut state, "stats", "desk".into(), 101));
        assert!(!channel_log_due(&mut state, "sensor-fetch", "err1".into(), 102));
        assert!(!channel_log_due(&mut state, "stats", "desk".into(), 103));
        assert!(channel_log_due(&mut state, "sensor-fetch", "ok1".into(), 104));
        assert!(channel_log_due(&mut state, "stats", "desk".into(), 701));
        // Error backoff doubles and caps at 30 s.
        assert_eq!(sensor_error_backoff_ms(0), 2_000);
        assert_eq!(sensor_error_backoff_ms(1), 2_000);
        assert_eq!(sensor_error_backoff_ms(2), 5_000);
        assert_eq!(sensor_error_backoff_ms(3), 10_000);
        assert_eq!(sensor_error_backoff_ms(4), 20_000);
        assert_eq!(sensor_error_backoff_ms(5), 30_000);
        assert_eq!(sensor_error_backoff_ms(99), 30_000);
        // Sensor port verdict checks served_by="service".
        assert_eq!(sensor_probe_verdict(401, &json!({})),
            ProbeVerdict::TokenMismatch);
        assert_eq!(sensor_probe_verdict(200, &json!({"served_by": "service"})),
            ProbeVerdict::Service);
        assert_eq!(sensor_probe_verdict(200, &json!({})),
            ProbeVerdict::Silent);
        assert_eq!(sensor_probe_verdict(0, &Value::Null),
            ProbeVerdict::Silent);
    }

    #[test]
    fn sensor_merge_fills_gui_nulls_from_service() {
        let mut full = json!({
            "cpu_temp_c": null,
            "cpu_temp_source": "pawnio unavailable and no wmi temp sensor",
            "cpu_temp_sampled_ms": 0,
            "watts": {"cpu": null, "gpu": 40.0, "total": 40.0,
                      "source": "gpu nvidia"},
            "served_by": "desktop",
        });
        let sensor = json!({
            "cpu_temp_c": 83.0,
            "cpu_package_temp_c": 83.0,
            "cpu_core_temp_c": 82.0,
            "cpu_tjmax_c": 105.0,
            "cpu_thermal_throttling": true,
            "cpu_thermal_throttling_log": true,
            "cpu_temp_source": "intel package dts msr (pawnio)",
            "cpu_temp_sampled_ms": 9_000,
            "sampled_ms": 9_000,
            "watts": {"cpu": 55.0,
                      "source": "cpu amd package-energy msr measured (pawnio)"},
            "build_stamp": "1798489007-52c740a",
        });
        assert!(merge_sensor_stats(full.as_object_mut().unwrap(), &sensor, 10_000));
        assert_eq!(full["cpu_temp_c"], 83.0);
        assert_eq!(full["cpu_package_temp_c"], 83.0);
        assert_eq!(full["cpu_core_temp_c"], 82.0);
        assert_eq!(full["cpu_tjmax_c"], 105.0);
        assert_eq!(full["cpu_thermal_throttling"], true);
        assert_eq!(full["cpu_thermal_throttling_log"], true);
        assert_eq!(full["watts"]["cpu"], 55.0);
        assert_eq!(full["watts"]["total"], 95.0);
        assert_eq!(full["served_by"], "desktop+service-sensors");
        assert_eq!(full["cpu_sensor_via"], "service");
        assert_eq!(full["cpu_sensor_build"], "1798489007-52c740a");
        // Stale service sample never fills.
        let mut full2 = json!({"cpu_temp_c": null,
            "cpu_temp_source": "x", "watts": {"cpu": null}});
        assert!(!merge_sensor_stats(full2.as_object_mut().unwrap(), &sensor, 99_000));
        assert!(full2["cpu_temp_missing_reason"].as_str()
            .unwrap().contains("stale"));
        // GUI's own headline temp wins, but thermal detail
        // it cannot read unelevated still merges.
        let mut full3 = json!({"cpu_temp_c": 50.0,
            "watts": {"cpu": 30.0, "gpu": 10.0, "total": 40.0}});
        assert!(merge_sensor_stats(full3.as_object_mut().unwrap(), &sensor, 10_000));
        assert_eq!(full3["cpu_temp_c"], 50.0);
        assert_eq!(full3["cpu_thermal_throttling"], true);
        assert_eq!(full3["served_by"],
            "desktop+service-sensors");
        // iGPU proxy from headline DTS when package field
        // is null (field 2026-12-30 server).
        let mut full4 = json!({
            "cpu_temp_c": 79.0, "cpu_package_temp_c": null,
            "cpu_temp_source": "intel package dts msr (pawnio)",
            "cpu_temp_sampled_ms": 9_000,
            "gpu_vendor": "intel", "gpu_temp_c": null,
            "watts": {"cpu": 5.0}});
        let mut sensor4 = sensor.clone();
        sensor4["cpu_temp_c"] = json!(79.0);
        sensor4["cpu_package_temp_c"] = Value::Null;
        merge_sensor_stats(full4.as_object_mut().unwrap(),
            &sensor4, 10_000);
        assert_eq!(full4["gpu_temp_c"], 79.0);
        assert!(full4["gpu_temp_source"].as_str().unwrap()
            .contains("proxy"));
        // Stale proxy refreshes value + timestamp each merge.
        full4["cpu_temp_c"] = json!(72.0);
        full4["cpu_temp_sampled_ms"] = json!(19_000);
        merge_sensor_stats(full4.as_object_mut().unwrap(),
            &sensor4, 20_000);
        assert_eq!(full4["gpu_temp_c"], 72.0);
        assert_eq!(full4["gpu_temp_sampled_ms"], 19_000);
    }

    #[test]
    fn plug_association_and_cycle_queue() {
        use crate::outside::PeerClass;
        let dir = std::env::temp_dir()
            .join(format!("homestead-plug-test-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        write_json_file(&plugs_file_in(&dir), &json!({
            "plugs": [{"id": "p1", "name": "Desktop plug", "state": true}],
            "associated_id": "", "associated_name": "", "updated_at": 1,
        }));
        let stats = Arc::new(RwLock::new(crate::stats::PcStats::default()));
        let phone: PhoneAddr = Arc::new(RwLock::new(None));
        let ctx = Arc::new(PowerContext {
            phone_file: Some(dir.join("phone.json")),
            ..Default::default()
        });
        // Unknown plug refused.
        let (status, _, _) = dispatch("POST", "/power/plug-cycle",
            &json!({"plug_id": "nope", "plug_name": "Nope"}),
            PeerClass::Private, false, None, &stats, &phone, &ctx);
        assert_eq!(status, 404);
        // Association sticks + pending for desktop adoption.
        let (status, _, _) = dispatch("POST", "/power/plug-association",
            &json!({"plug_id": "p1", "plug_name": "Desktop plug"}),
            PeerClass::Private, false, None, &stats, &phone, &ctx);
        assert_eq!(status, 200);
        let p = plugs_json(&ctx);
        assert_eq!(p["associated_id"], "p1");
        assert_eq!(p["association_pending"], true);
        // Cycle queues pending for the GUI watcher.
        let (status, body, _) = dispatch("POST", "/power/plug-cycle",
            &json!({"plug_id": "p1", "plug_name": "Desktop plug",
                    "target_name": "DESKTOP"}),
            PeerClass::Private, false, None, &stats, &phone, &ctx);
        assert_eq!(status, 200);
        assert_eq!(body["status"], "pending");
        let (status, body, _) = dispatch("GET", "/power/plug-cycle",
            &Value::Null, PeerClass::Private, false, None,
            &stats, &phone, &ctx);
        assert_eq!(status, 200);
        assert_eq!(body["status"], "pending");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn dispatch_reboot_dedupes_by_request_id() {
        use crate::outside::PeerClass;
        let (stats, phone, ctx) = test_dispatch_ctx();
        let id = format!("test-reboot-{}", now_secs());
        let (status, _, action) = dispatch("POST", "/power/reboot", &Value::Null,
            PeerClass::Public, true, Some(&id), &stats, &phone, &ctx);
        assert_eq!(status, 200);
        assert_eq!(action.as_deref(), Some("reboot"));
        // Retransmit (HS1 retry / next ladder rung): cached
        // reply, action NOT returned again — reboot fires once.
        let (status2, body2, action2) = dispatch("POST", "/power/reboot", &Value::Null,
            PeerClass::Public, true, Some(&id), &stats, &phone, &ctx);
        assert_eq!(status2, 200);
        assert_eq!(body2["ok"], true);
        assert!(action2.is_none());
    }

    #[test]
    fn dispatch_service_config_loopback_only() {
        use crate::outside::PeerClass;
        let (stats, phone, _) = test_dispatch_ctx();
        let ctx = Arc::new(PowerContext { service: true, ..Default::default() });
        for (peer, via_hs1) in [(PeerClass::Private, false),
                                (PeerClass::Public, true),
                                (PeerClass::Loopback, true)] {
            let (status, _, _) = dispatch("POST", "/power/service-config",
                &json!({"token": "x"}), peer, via_hs1, None, &stats, &phone, &ctx);
            assert_eq!(status, 403, "{peer:?} via_hs1={via_hs1} must be refused");
        }
        // Find-phone owner routes are loopback-only too.
        let (status, _, _) = dispatch("POST", "/power/find-phone",
            &json!({"action": "ring", "token": "x"}),
            PeerClass::Private, false, None, &stats, &phone, &ctx);
        assert_eq!(status, 403);
    }

    #[test]
    fn dispatch_status_and_identity_carry_outside() {
        use crate::outside::PeerClass;
        let (stats, phone, ctx) = test_dispatch_ctx();
        let (status, body, _) = dispatch("GET", "/power/status", &Value::Null,
            PeerClass::Public, true, None, &stats, &phone, &ctx);
        assert_eq!(status, 200);
        assert_eq!(body["outside"]["enabled"], false); // unpaired: no exposure
        assert_eq!(body["outside"]["paired"], false);
        // Candidates ride authenticated contact so Companion can
        // cache the mapped/IPv6 route without mailbox presence.
        assert!(body["outside"].get("candidates").is_some());
    }

    #[test]
    fn dispatch_stats_accepts_post_delta_body() {
        // Regression: Companion delta-stats sends a JSON body;
        // HttpURLConnection turns GET+body into POST on LAN,
        // which used to 404 every poll after the first.
        use crate::outside::PeerClass;
        let (stats, phone, ctx) = test_dispatch_ctx();
        let (status, body, _) = dispatch("POST", "/power/stats",
            &json!({"_delta_base_seq": 1, "_delta_version": "x"}),
            PeerClass::Private, false, None, &stats, &phone, &ctx);
        assert_eq!(status, 200);
        assert!(body.get("hostname").is_some() || body.get("awake").is_some());
    }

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
    #[test]
    fn wol_relay_packet_and_destinations() {
        let mac = parse_mac("AA:BB:CC:DD:EE:FF").unwrap();
        assert_eq!(mac, [0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF]);
        assert_eq!(parse_mac("aa-bb-cc-dd-ee-ff"), Some(mac));
        assert_eq!(parse_mac("aabbccddeeff"), Some(mac));
        assert_eq!(parse_mac("AA:BB:CC"), None);
        assert_eq!(parse_mac("ZZ:BB:CC:DD:EE:FF"), None);
        let packet = magic_packet(&mac);
        assert_eq!(packet.len(), 102);
        assert!(packet[..6].iter().all(|b| *b == 0xFF));
        assert_eq!(&packet[6..12], &mac);
        assert_eq!(&packet[96..102], &mac);
        assert_eq!(wol_destinations(""),
            vec!["255.255.255.255".to_string()]);
        assert_eq!(wol_destinations("192.168.1.50"), vec![
            "192.168.1.255".to_string(),
            "192.168.1.50".to_string(),
            "255.255.255.255".to_string(),
        ]);
        // Non-IPv4 host never becomes a destination.
        assert_eq!(wol_destinations("evil.example"),
            vec!["255.255.255.255".to_string()]);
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
    phone_request_body(phone, token, method, path, None, read_timeout)
}

fn phone_request_body(phone: &PhoneAddr, token: &str, method: &str,
                      path: &str, body: Option<&Value>,
                      read_timeout: Duration)
    -> Result<(u16, String), String> {
    let (host, port, at) = registered(phone)
        .ok_or("No phone registered yet — in Companion, Accounts tab, turn on Find My Phone listening (and pair with this desktop).")?;
    let started = std::time::Instant::now();
    crate::hap::tstat_log(&format!("find-phone: {method} {path} -> {host}:{port}{}", age_hint(at)));
    let mut stream = connect_phone(&host, port, Duration::from_secs(4)).map_err(|e| {
        crate::hap::tstat_log(&format!("find-phone: connect {host}:{port} FAILED after {:?}: {e}", started.elapsed()));
        format!("Could not reach the phone on the home network ({e}). Same Wi-Fi? Is Companion's Find My Phone listening on (Accounts tab)?{}",
                age_hint(at))
    })?;
    let _ = stream.set_read_timeout(Some(read_timeout));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));
    let payload = body.map(|b| b.to_string()).unwrap_or_default();
    let req = format!(
        "{method} {path} HTTP/1.1\r\nHost: {host}\r\nAuthorization: Bearer {token}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{payload}",
        payload.len()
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

/// Send to phone: forward one validated LR phone command to
/// the paired Companion over the authenticated reverse
/// channel (LAN token, else sealed HS1 outside route). The
/// phone only prompts; nothing installs without the user
/// confirming there. Err detail is honest (unpaired etc).
pub fn send_app_to_phone(phone: &PhoneAddr, token: &str,
                         cmd: &Value)
    -> Result<(String, Value), String> {
    refresh_phone_registration(phone);
    let registered = phone.read().ok()
        .and_then(|s| s.clone()).is_some();
    if !registered && token.is_empty() {
        return Err("unpaired: no phone paired with Homestead on this computer".into());
    }
    let repo = cmd["repo"].as_str().unwrap_or("?");
    crate::hap::tstat_log(&format!(
        "phone-send: forwarding {repo} to paired phone (confirm on phone required)"));
    if outside_first() {
        match crate::outside::find_outside_body(
            "POST", "/find/app-install", cmd) {
            Ok((200, body)) => return Ok((
                "phone prompted (outside route); confirm on the phone".into(),
                body)),
            Ok((401, _)) => return Err(
                "unpaired: phone refused the pairing — pair again in Companion".into()),
            Ok((other, body)) => return Err(body["error"]
                .as_str().map(|e| e.to_string()).unwrap_or_else(
                    || format!("phone answered {other}"))),
            Err(e) => crate::hap::tstat_log(&format!(
                "phone-send: outside failed ({e}); trying LAN")),
        }
    }
    match phone_request_body(phone, token, "POST",
        "/find/app-install", Some(cmd),
        Duration::from_secs(8)) {
        Ok((200, body)) => { note_phone_route(PhoneRoute::LanFirst);
            let v: Value = serde_json::from_str(&body)
                .unwrap_or(Value::Null);
            Ok(("phone prompted; confirm on the phone".into(), v)) }
        Ok((401, _)) => Err(
            "unpaired: phone refused the token — pair again in Companion".into()),
        Ok((404, _)) => Err(
            "phone Companion is too old for Send to phone — update Companion on the phone".into()),
        Ok((other, body)) => Err(serde_json::from_str::<Value>(&body)
            .ok().and_then(|v| v["error"].as_str()
                .map(|e| e.to_string()))
            .unwrap_or_else(|| format!("phone answered HTTP {other}"))),
        Err(lan_err) => {
            note_phone_route(PhoneRoute::OutsideFirst);
            match crate::outside::find_outside_body(
                "POST", "/find/app-install", cmd) {
                Ok((200, body)) => Ok((
                    "phone prompted (outside route); confirm on the phone".into(),
                    body)),
                Ok((401, _)) => Err(
                    "unpaired: phone refused the pairing — pair again in Companion".into()),
                Ok((other, body)) => Err(body["error"]
                    .as_str().map(|e| e.to_string())
                    .unwrap_or_else(|| format!("phone answered {other}"))),
                Err(outside_err) => Err(if !registered {
                    "unpaired: no phone registered with Homestead on this computer — pair in Companion and turn on Find My Phone listening".into()
                } else {
                    format!("{lan_err} Outside route: {outside_err}")
                }),
            }
        }
    }
}

/// Send a Find My Phone ring/stop to the registered phone.
/// LAN first, exactly as before; if the LAN route fails and
/// outside access is on, the offer + direct HS1 session path
/// (outside.rs) tries from wherever the phone is. Blocking;
/// call off the UI thread. Returns a status line.
pub fn find_phone(phone: &PhoneAddr, token: &str, action: &str) -> Result<String, String> {
    if outside_first() {
        crate::hap::tstat_log(&format!(
            "find-phone: {action} via outside route first (registration/reachability says LAN is stale)"));
        match crate::outside::find_outside("POST", &format!("/find/{action}")) {
            Ok((200, _)) => return Ok(if action == "ring" {
                "Phone confirmed ringing (outside route) — stop it from its notification, the app, or here.".to_string()
            } else { "Ringing stopped (outside route).".to_string() }),
            Ok((401, _)) => return Err("Phone refused the pairing — pair with desktop again in Companion.".to_string()),
            Ok((other, body)) => return Err(body["error"].as_str()
                .map(|e| e.to_string())
                .unwrap_or_else(|| format!("Phone answered {other} over the outside route."))),
            Err(e) => crate::hap::tstat_log(&format!(
                "find-phone: outside {action} failed ({e}); falling back to LAN")),
        }
    }
    let lan = phone_request(phone, token, "POST", &format!("/find/{action}"),
                            Duration::from_secs(5));
    match lan {
        Ok((200, _)) => { note_phone_route(PhoneRoute::LanFirst); Ok(if action == "ring" {
            "Phone confirmed ringing — stop it from its notification, the app, or here.".to_string()
        } else {
            "Ringing stopped.".to_string()
        }) },
        Ok((401, _)) => Err("Phone refused the token — pair with desktop again in Companion.".to_string()),
        Ok((other, _)) => Err(format!("Phone answered HTTP {other} — is Companion up to date?")),
        Err(lan_err) => {
            note_phone_route(PhoneRoute::OutsideFirst);
            crate::hap::tstat_log(&format!(
                "find-phone: LAN {action} failed ({lan_err}); trying outside route"));
            match crate::outside::find_outside("POST", &format!("/find/{action}")) {
                Ok((200, _)) => Ok(if action == "ring" {
                    "Phone confirmed ringing (outside route) — stop it from its notification, the app, or here.".to_string()
                } else {
                    "Ringing stopped (outside route).".to_string()
                }),
                Ok((401, _)) => Err("Phone refused the pairing — pair with desktop again in Companion.".to_string()),
                Ok((other, body)) => Err(body["error"].as_str()
                    .map(|e| e.to_string())
                    .unwrap_or_else(|| format!("Phone answered {other} over the outside route."))),
                Err(outside_err) => Err(format!("{lan_err} Outside route: {outside_err}")),
            }
        }
    }
}

/// Ask the registered phone for its GPS location: LAN first,
/// then the outside HS1 session. Blocking; call off the UI
/// thread. Returns (lat, lon, accuracy_m, time_ms).
pub fn phone_location(phone: &PhoneAddr, token: &str) -> Result<(f64, f64, f64, u64), String> {
    if outside_first() {
        crate::hap::tstat_log(
            "find-phone: location via outside route first (LAN stale)");
        match crate::outside::find_outside("GET", "/find/location") {
            Ok((status, body)) => {
                let v = body;
                if status == 200 {
                    return Ok((v["lat"].as_f64().unwrap_or(0.0),
                               v["lon"].as_f64().unwrap_or(0.0),
                               v["accuracy_m"].as_f64().unwrap_or(0.0),
                               v["time_ms"].as_u64().unwrap_or(0)));
                }
                return Err(v["error"].as_str()
                    .unwrap_or("Location unavailable.").to_string());
            }
            Err(e) => crate::hap::tstat_log(&format!(
                "find-phone: outside location failed ({e}); falling back to LAN")),
        }
    }
    let lan = phone_request(phone, token, "GET", "/find/location",
                            Duration::from_secs(12));
    let parse = |status: u16, body: &str| -> Result<(f64, f64, f64, u64), String> {
        let v: Value = serde_json::from_str(body).unwrap_or(Value::Null);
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
    };
    match lan {
        Ok((status, body)) if status == 200 || status == 401 => parse(status, &body),
        Ok((status, body)) => {
            // Phone answered but has no fix: that answer stands,
            // an outside retry would ask the same phone.
            parse(status, &body)
        }
        Err(lan_err) => {
            note_phone_route(PhoneRoute::OutsideFirst);
            crate::hap::tstat_log(&format!(
                "find-phone: LAN location failed ({lan_err}); trying outside route"));
            match crate::outside::find_outside("GET", "/find/location") {
                Ok((status, body)) => parse(status, &body.to_string()),
                Err(outside_err) => Err(format!("{lan_err} Outside route: {outside_err}")),
            }
        }
    }
}

/// Ask whoever owns 18781 on loopback (this desktop or the
/// SYSTEM service) to ring/stop/locate, so the outside path
/// runs in the process holding the sessions. None = nobody
/// answered on loopback (caller falls back to direct LAN).
pub fn find_via_owner(token: &str, action: &str) -> Option<Result<String, String>> {
    let (status, body) = owner_request(token, "/power/find-phone",
                                       &json!({"action": action, "token": token}))?;
    Some(match status {
        200 => Ok(body["message"].as_str().unwrap_or("Done.").to_string()),
        _ => Err(body["error"].as_str().unwrap_or("Find My Phone failed.").to_string()),
    })
}

pub fn location_via_owner(token: &str) -> Option<Result<(f64, f64, f64, u64), String>> {
    let (status, body) = owner_request(token, "/power/find-location",
                                       &json!({"token": token}))?;
    Some(if status == 200 {
        Ok((
            body["lat"].as_f64().unwrap_or(0.0),
            body["lon"].as_f64().unwrap_or(0.0),
            body["accuracy_m"].as_f64().unwrap_or(0.0),
            body["time_ms"].as_u64().unwrap_or(0),
        ))
    } else {
        Err(body["error"].as_str().unwrap_or("Location unavailable.").to_string())
    })
}

fn owner_request(token: &str, path: &str, body: &Value) -> Option<(u16, Value)> {
    let mut stream = TcpStream::connect_timeout(
        &format!("127.0.0.1:{POWER_PORT}").parse().ok()?,
        Duration::from_millis(900)).ok()?;
    // Ring/location over the outside route can take ~30 s while
    // the phone knocks back; wait for the owner's verdict.
    let _ = stream.set_read_timeout(Some(Duration::from_secs(45)));
    let body_text = body.to_string();
    let req = format!(
        "POST {path} HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer {token}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body_text}",
        body_text.len());
    stream.write_all(req.as_bytes()).ok()?;
    let mut resp = String::new();
    stream.read_to_string(&mut resp).ok()?;
    let status: u16 = resp.split_whitespace().nth(1)?.parse().ok()?;
    let parsed: Value = serde_json::from_str(resp.split("\r\n\r\n").nth(1)?).ok()?;
    Some((status, parsed))
}

/// Outside-access status line from whoever owns 18781, for the
/// Settings toggle. None = endpoint not answering.
pub fn outside_status_via_owner(token: &str) -> Option<String> {
    let mut stream = TcpStream::connect_timeout(
        &format!("127.0.0.1:{POWER_PORT}").parse().ok()?,
        Duration::from_millis(900)).ok()?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(3)));
    let req = format!(
        "GET /power/status HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer {token}\r\nConnection: close\r\n\r\n");
    stream.write_all(req.as_bytes()).ok()?;
    let mut resp = String::new();
    stream.read_to_string(&mut resp).ok()?;
    let body: Value = serde_json::from_str(resp.split("\r\n\r\n").nth(1)?).ok()?;
    body["outside"]["status"].as_str().map(|s| s.to_string())

}
