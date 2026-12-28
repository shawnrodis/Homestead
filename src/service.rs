//! Companion service: always-on Windows SYSTEM service, same exe.
//!
//! ONE app, ONE installer, ONE update path: the service is
//! Homestead.exe itself launched by the Service Control Manager
//! with `--service`. It runs as LocalSystem from boot, owns
//! Companion's token-authorized LAN endpoint on port 18781, and
//! answers status / identity / stats / processes / hibernate /
//! sleep / reboot before sign-in and after logout — whether
//! Server mode is on or not. Server mode is only low-power
//! tray-shell behaviour in the desktop app; it never installs
//! or removes this service. Stats sampling is on-demand
//! (stats::note_demand): idle service does no sampling at all.
//!
//! The service is on by default, including existing installs.
//! First launch asks once via UAC to install it (declining does
//! not nag; Settings -> Accounts has the toggle plus an
//! Install/repair button). Installing writes the service config
//! (pairing token, machine id, stats on/off) to
//! %ProgramData%\Homestead with SYSTEM+Administrators ACLs,
//! adds the firewall program rule, and registers auto-start
//! with restart-on-failure. Turning the service toggle off
//! uninstalls it. Token resets / stats toggles sync to the
//! running service over the endpoint. The Windows update
//! helper stops/restarts the service around the installer
//! swap, so updates stay one path.

use serde_json::{json, Value};
use std::io::{Read, Write};
use std::net::TcpStream;
use std::path::PathBuf;
use std::time::Duration;

pub const SERVICE_NAME: &str = "HomesteadService";
pub const SERVICE_DISPLAY: &str = "Homestead Companion Service";
pub const SERVICE_FIREWALL_RULE: &str = "Homestead Companion Service";

pub fn program_data_dir() -> PathBuf {
    std::env::var_os("ProgramData")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(r"C:\ProgramData"))
        .join("Homestead")
}
pub fn service_config_path() -> PathBuf { program_data_dir().join("service.json") }
pub fn service_log_path() -> PathBuf { program_data_dir().join("service.log") }
pub fn service_phone_path() -> PathBuf { program_data_dir().join("phone.json") }

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum ServiceState { NotInstalled, Stopped, Running, Unknown }
impl ServiceState {
    pub fn label(self) -> &'static str {
        match self {
            ServiceState::NotInstalled => "not installed — Companion power/stats need Homestead running after sign-in",
            ServiceState::Stopped => "installed but stopped",
            ServiceState::Running => "running as SYSTEM — Companion works before sign-in",
            ServiceState::Unknown => "state unknown",
        }
    }
}

/// Parse `sc.exe query` output (pure, unit-tested).
pub fn parse_sc_state(text: &str) -> ServiceState {
    if text.contains("1060") || text.to_lowercase().contains("does not exist") {
        return ServiceState::NotInstalled;
    }
    // START_PENDING is not stopped: sc start there returns
    // 1056 already-running (field 2026-12-28 12:56, logged
    // as a failed start while the service was up/wedged).
    if text.contains("RUNNING") || text.contains("START_PENDING") {
        return ServiceState::Running;
    }
    if text.contains("STOPPED")
        || text.contains("STOP_PENDING") || text.contains("PAUSED") {
        return ServiceState::Stopped;
    }
    ServiceState::Unknown
}

/// Parse `sc.exe queryex` pid (pure). Field 2026-12-28:
/// service Running but 18781 silent and `sc stop` FAILED
/// 1052 NOT_STOPPABLE — restarting it onto the new exe
/// needs the service pid to terminate when elevated.
pub fn parse_queryex_pid(text: &str) -> Option<u32> {
    text.lines().find_map(|line| {
        line.trim().strip_prefix("PID")
            .and_then(|rest| rest.trim_start_matches([' ', ':'])
                .split_whitespace().next())
            .and_then(|v| v.parse::<u32>().ok())
    }).filter(|pid| *pid != 0)
}

/// Controls the service accepts per state (pure mirror of
/// the SCM status the handler reports). STOP must be
/// accepted during START_PENDING too: accepting it only
/// once RUNNING is exactly how a wedged/slow start reads
/// as NOT_STOPPABLE (1052) to every updater.
pub fn controls_accepted(state: u32) -> u32 {
    // SERVICE_ACCEPT_STOP | SERVICE_ACCEPT_SHUTDOWN
    const ACCEPT_STOP_SHUTDOWN: u32 = 0x1 | 0x4;
    match state {
        2 | 4 => ACCEPT_STOP_SHUTDOWN, // START_PENDING | RUNNING
        _ => 0,
    }
}

#[cfg(target_os = "windows")]
pub fn service_state() -> ServiceState {
    let mut cmd = std::process::Command::new("sc.exe");
    cmd.args(["query", SERVICE_NAME]);
    match crate::output_logged(
        "service-state", "sc.exe",
        &["query".into(), SERVICE_NAME.into()], &mut cmd) {
        Ok(out) => parse_sc_state(&format!(
            "{}{}", String::from_utf8_lossy(&out.stdout),
            String::from_utf8_lossy(&out.stderr))),
        Err(_) => ServiceState::Unknown,
    }
}
#[cfg(not(target_os = "windows"))]
pub fn service_state() -> ServiceState { ServiceState::NotInstalled }

/// Start the installed service (signed-in users hold start
/// rights in the service DACL since v2.6.0, so no UAC).
/// Returns sc.exe exit success; caller logs. Field
/// 2026-12-28: service stopped around an update, GUI bound
/// 18781 and served stats without PawnIO (CPU temp/watts
/// null) forever because the yield watchdog only released
/// to a RUNNING service and nobody started it.
#[cfg(target_os = "windows")]
pub fn try_start_service() -> bool {
    let mut cmd = std::process::Command::new("sc.exe");
    cmd.args(["start", SERVICE_NAME]);
    match crate::output_logged(
        "service-start", "sc.exe",
        &["start".into(), SERVICE_NAME.into()], &mut cmd) {
        // 1056 = already running: success, not failure.
        Ok(out) => out.status.success()
            || out.status.code() == Some(1056),
        Err(_) => false,
    }
}
#[cfg(not(target_os = "windows"))]
pub fn try_start_service() -> bool { false }

/// Restart a wedged-but-running service (SCM says Running,
/// listener not answering): stop, wait for Stopped, start.
/// Users hold stop/start in the DACL. Caller logs.
/// Restart verdict (pure): a restart only counts when the
/// service actually stopped and started again. The old code
/// fell through to sc start after a rejected stop, got 1056
/// (already running, counted as success), and reported a
/// restart that never happened — the stale pre-update service
/// kept running and the GUI released 18781 to it.
pub fn restart_verdict(stopped: bool, started: bool) -> bool {
    stopped && started
}

#[cfg(target_os = "windows")]
fn sc_output(context: &str, args: &[&str]) -> String {
    let mut cmd = std::process::Command::new("sc.exe");
    cmd.args(args);
    let owned: Vec<String> = args.iter().map(|a| a.to_string()).collect();
    match crate::output_logged(context, "sc.exe", &owned, &mut cmd) {
        Ok(out) => format!("{}{}",
            String::from_utf8_lossy(&out.stdout),
            String::from_utf8_lossy(&out.stderr)),
        Err(e) => e.to_string(),
    }
}

/// Hard stop for a NOT_STOPPABLE (1052) service: queryex
/// the pid, clear restart-on-failure so SCM cannot respawn
/// the old binary mid-restart, terminate the process tree
/// (needs elevation for a SYSTEM pid; unelevated this logs
/// access-denied honestly), wait for Stopped. Restores
/// restart-on-failure before returning true.
#[cfg(target_os = "windows")]
fn hard_stop_service() -> bool {
    let text = sc_output("service-queryex",
                         &["queryex", SERVICE_NAME]);
    let Some(pid) = parse_queryex_pid(&text) else {
        log("service: hard stop — queryex gave no pid");
        return service_state() == ServiceState::Stopped;
    };
    log(&format!(
        "service: sc stop rejected/not-stoppable; terminating service process tree pid={pid}"));
    let _ = sc_output("service-failure-off",
        &["failure", SERVICE_NAME, "reset=", "86400",
          "actions=", ""]);
    let _ = sc_output("service-failureflag-off",
        &["failureflag", SERVICE_NAME, "0"]);
    let mut cmd = std::process::Command::new("taskkill");
    cmd.args(["/F", "/T", "/PID", &pid.to_string()]);
    match crate::output_logged("service-taskkill", "taskkill",
            &["/F".into(), "/T".into(), "/PID".into(),
              pid.to_string()], &mut cmd) {
        Ok(out) => log(&format!(
            "service: taskkill pid={pid} status={} {}",
            out.status,
            String::from_utf8_lossy(&out.stdout).trim())),
        Err(e) => log(&format!("service: taskkill spawn failed: {e}")),
    }
    let mut stopped = false;
    for _ in 0..30 {
        if service_state() == ServiceState::Stopped {
            stopped = true;
            break;
        }
        std::thread::sleep(std::time::Duration::from_millis(500));
    }
    // Restore restart-on-failure either way: leaving it
    // cleared would silently downgrade the service.
    let _ = sc_output("service-failure-restore",
        &["failure", SERVICE_NAME, "reset=", "86400",
          "actions=", "restart/5000/restart/5000/restart/30000"]);
    let _ = sc_output("service-failureflag-restore",
        &["failureflag", SERVICE_NAME, "1"]);
    log(&format!("service: hard stop stopped={stopped}"));
    stopped
}

#[cfg(target_os = "windows")]
pub fn try_restart_service() -> bool {
    let out = sc_output("service-stop", &["stop", SERVICE_NAME]);
    if out.contains("FAILED 1052") {
        log("service: sc stop FAILED 1052 NOT_STOPPABLE — hard stop");
    }
    let mut stopped = false;
    for _ in 0..20 {
        if service_state() == ServiceState::Stopped {
            stopped = true;
            break;
        }
        std::thread::sleep(std::time::Duration::from_millis(500));
    }
    if !stopped {
        // Never leave the old binary running silently:
        // kill the service process (elevated) and restart
        // onto the current exe.
        stopped = hard_stop_service();
    }
    if !stopped {
        log("service: restart aborted — service did not stop (not-stoppable and hard stop failed; elevation needed?); old process still running");
        return restart_verdict(false, false);
    }
    restart_verdict(true, try_start_service())
}
#[cfg(not(target_os = "windows"))]
pub fn try_restart_service() -> bool { false }

/// First-launch auto-install decision (pure, unit-tested):
/// prompt once when the service is enabled, never offered, and
/// not already running. Unknown state does not prompt — the
/// Settings Install/repair button covers that.
pub fn service_auto_install(enabled: bool, prompted: bool, state: ServiceState) -> bool {
    enabled && !prompted
        && matches!(state, ServiceState::NotInstalled | ServiceState::Stopped)
}

/// Config handed to the elevated installer via a temp file in
/// the user's profile (deleted right after; never on a command
/// line, where any process could read the token).
pub fn service_config_json(token: &str, machine_id: &str, stats_enabled: bool) -> Value {
    service_config_json_outside(token, machine_id, stats_enabled,
        crate::outside::Mode::Auto, false)
}

/// Service config incl. outside-access mode + pairing, so the
/// service (endpoint owner pre-login) maps/publishes/answers
/// HS1 exactly as the desktop toggle says — and exposes
/// nothing before a phone has paired.
pub fn service_config_json_outside(
    token: &str, machine_id: &str, stats_enabled: bool,
    outside_mode: crate::outside::Mode, paired: bool,
) -> Value {
    json!({
        "token": token,
        "machine_id": machine_id,
        "stats_enabled": stats_enabled,
        "outside_mode": outside_mode.as_str(),
        "paired": paired,
        "version": env!("CARGO_PKG_VERSION"),
    })
}

/// Run the bundled helper elevated (`--install-service <cfg>` /
/// `--uninstall-service`) via PowerShell Start-Process -Verb
/// RunAs, the same UAC path as the firewall rule. Blocking;
/// call off the UI thread. Verifies the resulting state.
#[cfg(target_os = "windows")]
fn run_elevated(args: &str) -> Result<(), String> {
    // Same exe, elevated: --install-service / --uninstall-service
    // are handled in main() before any GUI/single-instance work.
    let helper = std::env::current_exe()
        .map_err(|e| format!("Could not find Homestead.exe: {e}"))?;
    let ps = format!(
        "Start-Process -FilePath '{}' -Verb RunAs -Wait -WindowStyle Hidden -ArgumentList '{}'",
        helper.display().to_string().replace('\'', "''"),
        args.replace('\'', "''"));
    let mut cmd = std::process::Command::new("powershell");
    cmd.args(["-NoProfile", "-Command", &ps]);
    let out = crate::output_logged(
        "service-elevate", "powershell",
        &["-NoProfile".into(), "-Command".into(), ps.clone()],
        &mut cmd)
        .map_err(|e| format!("Could not request admin: {e}"))?;
    if out.status.success() { Ok(()) } else {
        Err("Admin prompt declined or the helper failed — see the diagnostics log / service.log.".to_string())
    }
}

#[cfg(target_os = "windows")]
pub fn install_service(token: &str, machine_id: &str, stats_enabled: bool) -> Result<String, String> {
    install_service_outside(token, machine_id, stats_enabled,
        crate::outside::Mode::Auto, false)
}

#[cfg(target_os = "windows")]
pub fn install_service_outside(
    token: &str, machine_id: &str, stats_enabled: bool,
    outside_mode: crate::outside::Mode, paired: bool,
) -> Result<String, String> {
    let cfg = service_config_json_outside(token, machine_id, stats_enabled, outside_mode, paired);
    let tmp = std::env::temp_dir().join(format!(
        "homestead-service-{}.json", std::process::id()));
    std::fs::write(&tmp, cfg.to_string())
        .map_err(|e| format!("Could not stage service config: {e}"))?;
    let result = run_elevated(&format!("--install-service \"{}\"", tmp.display()));
    let _ = std::fs::remove_file(&tmp);
    result?;
    // Verify rather than trust the elevation exit code. The
    // service may sit in bind-retry while this desktop still
    // owns 18781 — that is coexistence, not failure.
    for _ in 0..20 {
        if service_state() == ServiceState::Running {
            crate::hap::tstat_log("service: installed and running (SYSTEM, auto-start)");
            return Ok("Companion service running as SYSTEM — Companion works before sign-in, Server mode or not. Close Homestead and the service keeps answering.".to_string());
        }
        std::thread::sleep(Duration::from_millis(500));
    }
    Err(format!("Service install did not verify (state: {:?}). Check {} and the diagnostics log.",
        service_state(), service_log_path().display()))
}

#[cfg(target_os = "windows")]
pub fn uninstall_service() -> Result<String, String> {
    run_elevated("--uninstall-service")?;
    for _ in 0..20 {
        if service_state() == ServiceState::NotInstalled {
            crate::hap::tstat_log("service: uninstalled");
            return Ok("Companion service removed. Desktop Homestead serves Companion again while it runs; restart Homestead if the endpoint was yielded to the service.".to_string());
        }
        std::thread::sleep(Duration::from_millis(500));
    }
    Err("Service uninstall did not verify — it may still be stopping; check again in a moment.".to_string())
}

#[cfg(not(target_os = "windows"))]
pub fn install_service(_t: &str, _m: &str, _s: bool) -> Result<String, String> {
    Err("The pre-login service is Windows-only.".to_string())
}
#[cfg(not(target_os = "windows"))]
pub fn install_service_outside(
    _t: &str, _m: &str, _s: bool,
    _mode: crate::outside::Mode, _paired: bool,
) -> Result<String, String> {
    Err("The pre-login service is Windows-only.".to_string())
}
#[cfg(not(target_os = "windows"))]
pub fn uninstall_service() -> Result<String, String> {
    Err("The pre-login service is Windows-only.".to_string())
}

/// Push token/stats changes to the running service. Authorized
/// by the *current* token, so call before rotating locally (or
/// pass the old token). Best-effort: no service = quiet no-op.
pub fn sync_service_config(current_token: &str, new_token: Option<&str>, stats_enabled: bool) {
    sync_service_config_outside(current_token, new_token, stats_enabled,
        crate::outside::Mode::Auto, None);
}

/// Push token/stats/outside-mode changes to the running
/// service. `paired: None` leaves the service's pairing flag
/// as-is (it also learns it from register-phone directly).
pub fn sync_service_config_outside(
    current_token: &str, new_token: Option<&str>, stats_enabled: bool,
    outside_mode: crate::outside::Mode, paired: Option<bool>,
) {
    if service_state() != ServiceState::Running { return; }
    let mut body = json!({
        "token": new_token.unwrap_or(current_token),
        "stats_enabled": stats_enabled,
        "outside_mode": outside_mode.as_str(),
    });
    if let Some(paired) = paired {
        body["paired"] = json!(paired);
    }
    let body = body.to_string();
    let addr = format!("127.0.0.1:{}", crate::power::POWER_PORT);
    let Ok(mut stream) = addr.parse()
        .map_err(|_| ())
        .and_then(|a| TcpStream::connect_timeout(&a, Duration::from_millis(800)).map_err(|_| ()))
    else {
        crate::hap::tstat_log("service: config sync skipped (endpoint unreachable — desktop may still own the port; reinstall/update the service to resync)");
        return;
    };
    let _ = stream.set_read_timeout(Some(Duration::from_secs(3)));
    let req = format!(
        "POST /power/service-config HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer {current_token}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len());
    if stream.write_all(req.as_bytes()).is_ok() {
        let mut resp = String::new();
        let _ = stream.read_to_string(&mut resp);
        let ok = resp.contains(" 200");
        crate::hap::tstat_log(&format!("service: config sync {}", if ok { "ok" } else { "REFUSED" }));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn sd_grant_adds_user_start_stop_once() {
        let d = "D:(A;;CCLCSWRPWPDTLOCRRC;;;SY)(A;;CCDCLCSWRPWPDTLOCRSDRCWDWO;;;BA)(A;;CCLCSWLOCRRC;;;IU)S:(AU;FA;CCDCLCSWRPWPDTLOCRSDRCWDWO;;;WD)";
        let out = sd_with_user_start_stop(d).unwrap();
        assert!(out.contains("(A;;CCLCSWRPWPLORC;;;AU)S:"));
        assert!(sd_with_user_start_stop(&out).is_none());
        assert!(sd_with_user_start_stop("garbage").is_none());
        // No change-config/delete/DACL rights in the grant.
        assert!(!out.contains("DC") || out.matches("DC").count() == d.matches("DC").count());
    }
    #[test]
    fn parses_sc_query() {
        assert_eq!(parse_sc_state("STATE : 4  RUNNING"), ServiceState::Running);
        assert_eq!(parse_sc_state("STATE : 1  STOPPED"), ServiceState::Stopped);
        assert_eq!(parse_sc_state("[SC] EnumQueryServicesStatus:OpenService FAILED 1060"),
            ServiceState::NotInstalled);
        assert_eq!(parse_sc_state("garbage"), ServiceState::Unknown);
    }
    #[test]
    fn auto_install_prompts_once_only_when_missing() {
        assert!(service_auto_install(true, false, ServiceState::NotInstalled));
        assert!(service_auto_install(true, false, ServiceState::Stopped));
        assert!(!service_auto_install(true, false, ServiceState::Running));
        assert!(!service_auto_install(true, false, ServiceState::Unknown));
        assert!(!service_auto_install(true, true, ServiceState::NotInstalled),
            "declined once = no nagging");
        assert!(!service_auto_install(false, false, ServiceState::NotInstalled),
            "explicit opt-out wins");
    }
    #[test]
    fn queryex_pid_and_stop_accepted_during_start() {
        let text = "        STATE              : 4  RUNNING\n        PID                : 1636\n";
        assert_eq!(parse_queryex_pid(text), Some(1636));
        assert_eq!(parse_queryex_pid("        PID                : 0\n"), None);
        assert_eq!(parse_queryex_pid("garbage"), None);
        // SERVICE_ACCEPT_STOP in START_PENDING (2) and
        // RUNNING (4); never in STOPPED (1)/STOP_PENDING (3).
        assert_ne!(controls_accepted(2) & 0x1, 0);
        assert_ne!(controls_accepted(4) & 0x1, 0);
        assert_eq!(controls_accepted(1), 0);
        assert_eq!(controls_accepted(3), 0);
    }
    #[test]
    fn restart_only_counts_when_it_stopped_and_started() {
        assert!(restart_verdict(true, true));
        // Rejected stop + 1056 already-running is NOT a restart.
        assert!(!restart_verdict(false, true));
        assert!(!restart_verdict(true, false));
        assert!(!restart_verdict(false, false));
    }
    #[test]
    fn config_carries_token_and_id() {
        let v = service_config_json("tok", "mid", true);
        assert_eq!(v["token"], "tok");
        assert_eq!(v["machine_id"], "mid");
        assert_eq!(v["stats_enabled"], true);
    }
}

// ---- service runtime (same exe, --service) ----------------------

/// Entry for --service / --install-service / --uninstall-service,
/// called from main() before single-instance/GUI. None = not a
/// service mode, continue with the GUI.
pub fn main_mode(args: &[String]) -> Option<i32> {
    match args.get(1).map(|s| s.as_str()) {
        Some("--service") => Some(run_as_service()),
        Some("--install-service") => Some(match args.get(2) {
            Some(f) => match install_elevated(f) {
                Ok(m) => { log(&format!("service: {m}")); 0 }
                Err(e) => { log(&format!("service: install FAILED: {e}")); 1 }
            },
            None => { eprintln!("usage: Homestead.exe --install-service <config.json>"); 2 }
        }),
        Some("--uninstall-service") => Some(match uninstall_elevated() {
            Ok(m) => { log(&format!("service: {m}")); 0 }
            Err(e) => { log(&format!("service: uninstall FAILED: {e}")); 1 }
        }),
        _ => None,
    }
}

fn log(line: &str) {
    // Route through the shared diagnostics sink; in service mode
    // HOMESTEAD_LOG_FILE points it at ProgramData\service.log.
    crate::hap::tstat_log(line);
    eprintln!("{line}");
}

#[cfg(not(target_os = "windows"))]
fn run_as_service() -> i32 { eprintln!("--service is Windows-only."); 2 }
#[cfg(not(target_os = "windows"))]
fn install_elevated(_f: &str) -> Result<String, String> { Err("Windows-only".into()) }
#[cfg(not(target_os = "windows"))]
fn uninstall_elevated() -> Result<String, String> { Err("Windows-only".into()) }

#[cfg(target_os = "windows")]
fn load_service_config() -> Result<Value, String> {
    let path = service_config_path();
    let text = std::fs::read_to_string(&path)
        .map_err(|e| format!("read {}: {e}", path.display()))?;
    let v: Value = serde_json::from_str(&text)
        .map_err(|e| format!("parse {}: {e}", path.display()))?;
    if v["token"].as_str().unwrap_or("").is_empty() {
        return Err("service config has no token".into());
    }
    Ok(v)
}

#[cfg(target_os = "windows")]
fn save_service_config(v: &Value) -> Result<(), String> {
    let path = service_config_path();
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    }
    let tmp = path.with_extension("json.tmp");
    std::fs::write(&tmp, v.to_string()).map_err(|e| e.to_string())?;
    std::fs::rename(&tmp, &path).map_err(|e| e.to_string())
}

#[cfg(target_os = "windows")]
fn start_endpoint() -> Result<(), String> {
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::{Arc, RwLock};
    std::env::set_var("HOMESTEAD_LOG_FILE", service_log_path());
    let cfg = load_service_config()?;
    let token = Arc::new(RwLock::new(cfg["token"].as_str().unwrap_or("").to_string()));
    let stats_enabled = Arc::new(AtomicBool::new(
        cfg["stats_enabled"].as_bool().unwrap_or(true)));
    let machine_id = cfg["machine_id"].as_str().unwrap_or("").to_string();
    let outside = crate::outside::OutsideState::new(
        crate::outside::Mode::parse(cfg["outside_mode"].as_str().unwrap_or("auto")),
        cfg["paired"].as_bool().unwrap_or(false));
    let phone: crate::power::PhoneAddr = Arc::new(RwLock::new(None));
    // On-demand sampling: stats threads idle until Companion
    // actually polls (stats::note_demand, 20 s window).
    crate::stats::set_low_power(true);
    let stats = crate::stats::start_sampler(stats_enabled.clone());
    let (tok_cb, flag_cb, mid_cb) =
        (token.clone(), stats_enabled.clone(), machine_id.clone());
    let outside_cb = outside.clone();
    let ctx = crate::power::PowerContext {
        service: true,
        machine_id: (!machine_id.is_empty()).then(|| machine_id.clone()),
        phone_file: Some(service_phone_path()),
        stats_enabled: Some(stats_enabled.clone()),
        outside: outside.clone(),
        token: None,
        on_service_config: Some(Arc::new(move |v: &Value| {
            let new_token = v["token"].as_str().unwrap_or("");
            if new_token.is_empty() { return Err("token required".into()); }
            let enabled = v["stats_enabled"].as_bool().unwrap_or(true);
            let mode = crate::outside::Mode::parse(
                v["outside_mode"].as_str().unwrap_or("auto"));
            if let Some(paired) = v["paired"].as_bool() {
                outside_cb.set_paired(paired);
            }
            outside_cb.set_mode(mode);
            save_service_config(&service_config_json_outside(
                new_token, &mid_cb, enabled, mode, outside_cb.paired()))?;
            if let Ok(mut t) = tok_cb.write() { *t = new_token.to_string(); }
            flag_cb.store(enabled, Ordering::Relaxed);
            Ok(())
        })),
    };
    // retry_bind: installed mid-session while desktop owns 18781,
    // wait and take over when desktop exits.
    // Sensor port first: even while the GUI still owns
    // 18781, it can merge this service's PawnIO CPU
    // temp/watts instead of serving nulls.
    crate::power::start_sensor_listener(token.clone(), stats.clone());
    crate::power::start_power_server_ctx(token.clone(), stats, phone, ctx, true);
    // Self-watchdog: SCM Running but listener wedged reads as
    // "asleep" to Companion forever (2026-12-28). Probe our
    // own endpoint; 3 misses -> exit so SCM restart-on-failure
    // brings a fresh process (GUI fallback covers the gap).
    std::thread::spawn(move || {
        std::thread::sleep(std::time::Duration::from_secs(90));
        let mut misses = 0;
        loop {
            let tok = token.read().map(|t| t.clone())
                .unwrap_or_default();
            if crate::power::probe_service(&tok) == Some(true) {
                misses = 0;
            } else {
                misses += 1;
                log(&format!(
                    "service: listener health probe miss {misses}/3"));
                if misses >= 3 {
                    log("service: listener wedged — exiting for SCM restart");
                    std::process::exit(1);
                }
            }
            std::thread::sleep(std::time::Duration::from_secs(30));
        }
    });
    log(&format!(
        "service: endpoint starting (SYSTEM, port {}, stats {}, on-demand sampling)",
        crate::power::POWER_PORT,
        if stats_enabled.load(Ordering::Relaxed) { "on" } else { "off" }));
    Ok(())
}

#[cfg(target_os = "windows")]
mod scm {
    use super::*;
    use std::ffi::c_void;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::OnceLock;
    use windows_sys::Win32::System::Services::*;

    static STATUS_HANDLE: OnceLock<usize> = OnceLock::new();
    static STOP: AtomicBool = AtomicBool::new(false);

    fn set_status(state: u32, checkpoint: u32, wait_hint: u32) {
        let Some(&handle) = STATUS_HANDLE.get() else { return };
        let status = SERVICE_STATUS {
            dwServiceType: SERVICE_WIN32_OWN_PROCESS,
            dwCurrentState: state,
            dwControlsAccepted: controls_accepted(state),
            dwWin32ExitCode: 0,
            dwServiceSpecificExitCode: 0,
            dwCheckPoint: checkpoint,
            dwWaitHint: wait_hint,
        };
        unsafe { SetServiceStatus(handle as SERVICE_STATUS_HANDLE, &status); }
    }

    unsafe extern "system" fn control_handler(
        control: u32, _event_type: u32, _event_data: *mut c_void, _ctx: *mut c_void,
    ) -> u32 {
        match control {
            SERVICE_CONTROL_STOP | SERVICE_CONTROL_SHUTDOWN => {
                log("service: stop control received");
                set_status(SERVICE_STOP_PENDING, 1, 5000);
                STOP.store(true, Ordering::SeqCst);
                0
            }
            SERVICE_CONTROL_INTERROGATE => 0,
            _ => 120, // ERROR_CALL_NOT_IMPLEMENTED
        }
    }

    unsafe extern "system" fn service_main(_argc: u32, _argv: *mut *mut u16) {
        std::env::set_var("HOMESTEAD_LOG_FILE", service_log_path());
        let name: Vec<u16> = SERVICE_NAME.encode_utf16().chain([0]).collect();
        let handle = RegisterServiceCtrlHandlerExW(
            name.as_ptr(), Some(control_handler), std::ptr::null_mut());
        if handle.is_null() {
            log("service: RegisterServiceCtrlHandlerExW failed");
            return;
        }
        let _ = STATUS_HANDLE.set(handle as usize);
        set_status(SERVICE_START_PENDING, 1, 10_000);
        match start_endpoint() {
            Ok(()) if !STOP.load(Ordering::SeqCst) => {
                set_status(SERVICE_RUNNING, 0, 0);
                log("service: running (pre-login endpoint live)");
                while !STOP.load(Ordering::SeqCst) {
                    std::thread::sleep(Duration::from_millis(250));
                }
                log("service: stop requested, exiting");
            }
            Ok(()) => log("service: stop requested during start, exiting"),
            Err(e) => log(&format!("service: FAILED to start: {e}")),
        }
        set_status(SERVICE_STOPPED, 0, 0);
    }

    pub fn run() -> i32 {
        let name: Vec<u16> = SERVICE_NAME.encode_utf16().chain([0]).collect();
        let table = [
            SERVICE_TABLE_ENTRYW {
                lpServiceName: name.as_ptr() as *mut u16,
                lpServiceProc: Some(service_main),
            },
            SERVICE_TABLE_ENTRYW {
                lpServiceName: std::ptr::null_mut(),
                lpServiceProc: None,
            },
        ];
        let ok = unsafe { StartServiceCtrlDispatcherW(table.as_ptr()) };
        if ok == 0 {
            log("service: StartServiceCtrlDispatcherW failed (not started by SCM?)");
            1
        } else { 0 }
    }
}

#[cfg(target_os = "windows")]
fn run_as_service() -> i32 { scm::run() }

#[cfg(target_os = "windows")]
fn run_cmd(program: &str, args: &[&str]) -> (bool, String) {
    let mut cmd = std::process::Command::new(program);
    cmd.args(args);
    let arg_strings: Vec<String> =
        args.iter().map(|a| a.to_string()).collect();
    match crate::output_logged(
        "service-cmd", program, &arg_strings, &mut cmd) {
        Ok(out) => (out.status.success(), format!(
            "{}{}", String::from_utf8_lossy(&out.stdout).trim(),
            String::from_utf8_lossy(&out.stderr).trim())),
        Err(e) => (false, e.to_string()),
    }
}

#[cfg(target_os = "windows")]
fn wait_state(want: ServiceState, secs: u64) -> bool {
    for _ in 0..secs * 2 {
        if service_state() == want { return true; }
        std::thread::sleep(Duration::from_millis(500));
    }
    service_state() == want
}

/// Add signed-in-user start/stop/query to the service DACL
/// (v2.6.0), so the automatic updater can stop/restart the
/// service around an install with no UAC prompt — Server
/// mode on a headless box included. Query/start/stop/
/// interrogate only: no change-config, no delete, no DACL
/// edit. Pure transform of `sc sdshow` output; None when the
/// grant is already there or the input is not a DACL.
pub fn sd_with_user_start_stop(sd: &str) -> Option<String> {
    let sd = sd.trim();
    if !sd.starts_with("D:") || sd.contains(";;;AU)") { return None; }
    let ace = "(A;;CCLCSWRPWPLORC;;;AU)";
    Some(match sd.find("S:") {
        Some(i) => format!("{}{}{}", &sd[..i], ace, &sd[i..]),
        None => format!("{sd}{ace}"),
    })
}

/// Elevated half of install: this same exe, run as admin.
/// Registers binPath = "<this exe> --service" — no copy, so the
/// normal Homestead update replaces the service binary too
/// (update helper stops/restarts the service around the swap).
#[cfg(target_os = "windows")]
fn install_elevated(cfg_file: &str) -> Result<String, String> {
    std::env::set_var("HOMESTEAD_LOG_FILE", service_log_path());
    let text = std::fs::read_to_string(cfg_file)
        .map_err(|e| format!("read staged config: {e}"))?;
    let cfg: Value = serde_json::from_str(&text)
        .map_err(|e| format!("parse staged config: {e}"))?;
    if cfg["token"].as_str().unwrap_or("").is_empty() {
        return Err("staged config has no token".into());
    }
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    if service_state() != ServiceState::NotInstalled {
        let _ = run_cmd("sc.exe", &["stop", SERVICE_NAME]);
        let _ = wait_state(ServiceState::Stopped, 15);
    }
    save_service_config(&cfg)?;
    let _ = run_cmd("icacls", &[
        &program_data_dir().display().to_string(),
        "/inheritance:r",
        "/grant", "SYSTEM:(OI)(CI)F",
        "/grant", "Administrators:(OI)(CI)F",
    ]);
    // TCP for LAN HTTP + HS1, UDP for HS1 punch/mapped routes.
    for (rule, protocol) in [(SERVICE_FIREWALL_RULE, "TCP"),
                             ("Homestead Companion Service UDP", "UDP")] {
        let _ = run_cmd("netsh", &["advfirewall", "firewall", "delete", "rule",
            &format!("name={rule}")]);
        let (fw_ok, fw_out) = run_cmd("netsh", &[
            "advfirewall", "firewall", "add", "rule",
            &format!("name={rule}"),
            "dir=in", "action=allow",
            &format!("program={}", exe.display()),
            "profile=any", &format!("protocol={protocol}"), "enable=yes",
        ]);
        log(&format!("service: firewall rule {rule} added={fw_ok} {fw_out}"));
    }
    let bin = format!("\"{}\" --service", exe.display());
    let verb = if service_state() == ServiceState::NotInstalled { "create" } else { "config" };
    let (ok, out) = run_cmd("sc.exe", &[verb, SERVICE_NAME, "binPath=", &bin,
        "start=", "auto", "obj=", "LocalSystem", "DisplayName=", SERVICE_DISPLAY]);
    if !ok { return Err(format!("sc {verb} failed: {out}")); }
    let _ = run_cmd("sc.exe", &["description", SERVICE_NAME,
        "Homestead Companion service: answers Companion (status, PC stats, sleep/hibernate/reboot) before sign-in. Token-authorized LAN endpoint on port 18781."]);
    let _ = run_cmd("sc.exe", &["failure", SERVICE_NAME, "reset=", "86400",
        "actions=", "restart/5000/restart/5000/restart/30000"]);
    // Signed-in users may start/stop the service (see
    // sd_with_user_start_stop): automatic updates then need
    // no admin prompt. Best-effort — the updater's one-time
    // elevated fallback covers a failure here.
    let (_, sd_out) = run_cmd("sc.exe", &["sdshow", SERVICE_NAME]);
    if let Some(sd) = sd_out.lines().find(|l| l.trim_start().starts_with("D:"))
        .and_then(sd_with_user_start_stop) {
        let (ok, _) = run_cmd("sc.exe", &["sdset", SERVICE_NAME, &sd]);
        log(&format!("service: user start/stop grant applied={ok}"));
    }
    let (ok, out) = run_cmd("sc.exe", &["start", SERVICE_NAME]);
    if !ok && service_state() != ServiceState::Running {
        return Err(format!("sc start failed: {out}"));
    }
    if !wait_state(ServiceState::Running, 20) {
        return Err("service did not reach RUNNING".into());
    }
    Ok("installed and running (same exe, --service)".into())
}

#[cfg(target_os = "windows")]
fn uninstall_elevated() -> Result<String, String> {
    std::env::set_var("HOMESTEAD_LOG_FILE", service_log_path());
    if service_state() != ServiceState::NotInstalled {
        let _ = run_cmd("sc.exe", &["stop", SERVICE_NAME]);
        let _ = wait_state(ServiceState::Stopped, 15);
        let (ok, out) = run_cmd("sc.exe", &["delete", SERVICE_NAME]);
        if !ok && service_state() != ServiceState::NotInstalled {
            return Err(format!("sc delete failed: {out}"));
        }
        let _ = wait_state(ServiceState::NotInstalled, 15);
    }
    for rule in [SERVICE_FIREWALL_RULE, "Homestead Companion Service UDP"] {
        let _ = run_cmd("netsh", &["advfirewall", "firewall", "delete", "rule",
            &format!("name={rule}")]);
    }
    let _ = std::fs::remove_file(service_config_path());
    let _ = std::fs::remove_file(service_phone_path());
    Ok("uninstalled (log kept for diagnostics)".into())
}
