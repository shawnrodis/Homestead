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
    pub fn slug(self) -> &'static str {
        match self {
            ServiceState::NotInstalled => "not-installed",
            ServiceState::Stopped => "stopped",
            ServiceState::Running => "running",
            ServiceState::Unknown => "unknown",
        }
    }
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
    sc_output_code(context, args).1
}

#[cfg(target_os = "windows")]
fn sc_output_code(context: &str, args: &[&str]) -> (Option<i32>, String) {
    let mut cmd = std::process::Command::new("sc.exe");
    cmd.args(args);
    let owned: Vec<String> = args.iter().map(|a| a.to_string()).collect();
    match crate::output_logged(context, "sc.exe", &owned, &mut cmd) {
        Ok(out) => (out.status.code(), format!("{}{}",
            String::from_utf8_lossy(&out.stdout),
            String::from_utf8_lossy(&out.stderr))),
        Err(e) => (None, e.to_string()),
    }
}

/// Access-denied detection for a failed hard stop (pure).
/// Field 2026-12-28 15:29: GUI build 52c740a, old service
/// pid 20244 NOT_STOPPABLE, unelevated `sc failure` /
/// `failureflag` exited 5 and taskkill exited 255 — the GUI
/// can never kill a SYSTEM pid, so that exact failure is
/// the one case worth a single UAC elevation.
pub fn hard_stop_access_denied(codes: &[Option<i32>], text: &str) -> bool {
    codes.iter().any(|c| *c == Some(5))
        || text.to_lowercase().contains("access is denied")
        || text.contains("FAILED 5")
}

/// Persisted anti-nag record for the one-time elevated
/// hard restart: one UAC ask per wedged service pid +
/// GUI build, then 24 h of silence if declined/failed.
/// A new service pid or a new GUI build may ask again;
/// success deletes the record.
#[derive(Clone, PartialEq, Eq, Debug)]
pub struct ElevateCooldown {
    pub service_pid: u32,
    pub build: String,
    pub until_epoch: u64,
    pub reason: String,
}

#[derive(Clone, PartialEq, Eq, Debug)]
pub enum ElevateDecision {
    Elevate,
    Blocked { until_epoch: u64, reason: String },
}

pub const ELEVATE_COOLDOWN_SECS: u64 = 24 * 60 * 60;

pub fn elevate_decision(
    now_epoch: u64, service_pid: u32, build: &str,
    record: Option<&ElevateCooldown>,
) -> ElevateDecision {
    match record {
        Some(r) if r.service_pid == service_pid
            && r.build == build && now_epoch < r.until_epoch =>
            ElevateDecision::Blocked {
                until_epoch: r.until_epoch,
                reason: r.reason.clone(),
            },
        _ => ElevateDecision::Elevate,
    }
}

pub fn cooldown_record(
    now_epoch: u64, service_pid: u32, build: &str, reason: &str,
) -> ElevateCooldown {
    ElevateCooldown {
        service_pid,
        build: build.to_string(),
        until_epoch: now_epoch + ELEVATE_COOLDOWN_SECS,
        reason: reason.to_string(),
    }
}

/// Hard stop for a NOT_STOPPABLE (1052) service: queryex
/// the pid, clear restart-on-failure so SCM cannot respawn
/// the old binary mid-restart, terminate the process tree
/// (needs elevation for a SYSTEM pid; unelevated this logs
/// access-denied honestly), wait for Stopped. Restores
/// restart-on-failure before returning true.
#[cfg(target_os = "windows")]
struct HardStop {
    stopped: bool,
    access_denied: bool,
    service_pid: Option<u32>,
}

#[cfg(target_os = "windows")]
fn hard_stop_service() -> HardStop {
    let text = sc_output("service-queryex",
                         &["queryex", SERVICE_NAME]);
    let Some(pid) = parse_queryex_pid(&text) else {
        log("service: hard stop — queryex gave no pid");
        return HardStop {
            stopped: service_state() == ServiceState::Stopped,
            access_denied: false,
            service_pid: None,
        };
    };
    log(&format!(
        "service: sc stop rejected/not-stoppable; terminating service process tree pid={pid}"));
    let (c1, t1) = sc_output_code("service-failure-off",
        &["failure", SERVICE_NAME, "reset=", "86400",
          "actions=", ""]);
    let (c2, t2) = sc_output_code("service-failureflag-off",
        &["failureflag", SERVICE_NAME, "0"]);
    let mut codes = vec![c1, c2];
    let mut texts = format!("{t1}{t2}");
    let mut cmd = std::process::Command::new("taskkill");
    cmd.args(["/F", "/T", "/PID", &pid.to_string()]);
    match crate::output_logged("service-taskkill", "taskkill",
            &["/F".into(), "/T".into(), "/PID".into(),
              pid.to_string()], &mut cmd) {
        Ok(out) => {
            codes.push(out.status.code());
            texts.push_str(&String::from_utf8_lossy(&out.stdout));
            texts.push_str(&String::from_utf8_lossy(&out.stderr));
            log(&format!(
                "service: taskkill pid={pid} status={} {}",
                out.status,
                String::from_utf8_lossy(&out.stdout).trim()));
        }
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
    let access_denied = !stopped
        && hard_stop_access_denied(&codes, &texts);
    log(&format!(
        "service: hard stop stopped={stopped} access_denied={access_denied} pid={pid}"));
    HardStop { stopped, access_denied, service_pid: Some(pid) }
}

#[cfg(target_os = "windows")]
fn now_epoch() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs()).unwrap_or(0)
}

#[cfg(target_os = "windows")]
fn cooldown_path() -> PathBuf {
    crate::config_dir().join("service-elevate-cooldown.json")
}

#[cfg(target_os = "windows")]
fn load_cooldown() -> Option<ElevateCooldown> {
    let text = std::fs::read_to_string(cooldown_path()).ok()?;
    let v: Value = serde_json::from_str(&text).ok()?;
    Some(ElevateCooldown {
        service_pid: v["service_pid"].as_u64()? as u32,
        build: v["build"].as_str()?.to_string(),
        until_epoch: v["until_epoch"].as_u64()?,
        reason: v["reason"].as_str().unwrap_or("").to_string(),
    })
}

#[cfg(target_os = "windows")]
fn save_cooldown(record: &ElevateCooldown) {
    let path = cooldown_path();
    if let Some(dir) = path.parent() {
        let _ = std::fs::create_dir_all(dir);
    }
    let body = json!({
        "service_pid": record.service_pid,
        "build": record.build,
        "until_epoch": record.until_epoch,
        "reason": record.reason,
    }).to_string();
    if let Err(e) = std::fs::write(&path, body) {
        log(&format!("service: could not persist elevation cooldown: {e}"));
    }
}

#[cfg(target_os = "windows")]
fn port_listening(port: u16) -> bool {
    format!("127.0.0.1:{port}").parse()
        .map(|a| TcpStream::connect_timeout(
            &a, Duration::from_millis(500)).is_ok())
        .unwrap_or(false)
}

/// One UAC elevation to hard-restart a NOT_STOPPABLE
/// service the unelevated GUI cannot kill (field
/// 2026-12-28: old service pid 20244, sc failure code 5,
/// taskkill 255, sensor port unreachable, CPU temp null).
/// Same exe elevated as `--hard-restart-service`; the GUI
/// itself stays unelevated. Cooldown is persisted BEFORE
/// the prompt so a crash/decline can never nag-loop:
/// 24 h per service pid + build, cleared on success.
#[cfg(target_os = "windows")]
fn maybe_elevate_hard_restart(service_pid: u32) -> bool {
    use std::sync::atomic::{AtomicBool, Ordering};
    static IN_FLIGHT: AtomicBool = AtomicBool::new(false);
    if IN_FLIGHT.compare_exchange(
        false, true, Ordering::SeqCst, Ordering::SeqCst).is_err() {
        log("service: elevated hard restart already in flight — not asking twice");
        return false;
    }
    let done = elevate_hard_restart_once(service_pid);
    IN_FLIGHT.store(false, Ordering::SeqCst);
    done
}

/// GUI detected the service rejecting the pairing token
/// (401 on identity): Companion is unreachable on every
/// rung while the desktop looks healthy. Heal by the same
/// one-UAC elevated hard restart, whose resync now reads
/// the newest desktop config across profiles. Blocking;
/// call off the UI thread.
#[cfg(target_os = "windows")]
pub fn heal_token_mismatch() -> bool {
    let pid = parse_queryex_pid(
        &sc_output("service-queryex", &["queryex", SERVICE_NAME]))
        .unwrap_or(0);
    log(&format!(
        "service: token mismatch heal requested service_pid={pid}"));
    maybe_elevate_hard_restart(pid)
}
#[cfg(not(target_os = "windows"))]
pub fn heal_token_mismatch() -> bool { false }

/// Desktop companion token for resync: newest config.json
/// across user profiles, NOT just this process's APPDATA.
/// Elevated under a different admin account, APPDATA is
/// that account's profile — resyncing from a stale config
/// there poisons the service token and invalidates the
/// phone pairing (field 2026-12-28 16:14). Values are
/// never logged; only the profile count is.
#[cfg(target_os = "windows")]
fn newest_desktop_token() -> String {
    let mut candidates: Vec<(std::time::SystemTime, String)> =
        Vec::new();
    let mut consider = |path: std::path::PathBuf| {
        if let Ok(meta) = std::fs::metadata(&path) {
            if let Ok(text) = std::fs::read_to_string(&path) {
                if let Ok(v) = serde_json::from_str::<Value>(&text) {
                    if let Some(tok) =
                        v["companion_token"].as_str()
                            .filter(|t| !t.is_empty()) {
                        candidates.push((
                            meta.modified().unwrap_or(
                                std::time::UNIX_EPOCH),
                            tok.to_string()));
                    }
                }
            }
        }
    };
    consider(crate::config_dir().join("config.json"));
    if let Ok(users) = std::fs::read_dir(r"C:\Users") {
        for user in users.flatten() {
            let name = user.file_name()
                .to_string_lossy().to_lowercase();
            if matches!(name.as_str(),
                "public" | "default" | "default user"
                | "all users") {
                continue;
            }
            consider(user.path().join("AppData").join("Roaming")
                .join("Homestead").join("config.json"));
        }
    }
    let distinct: std::collections::HashSet<&String> =
        candidates.iter().map(|(_, t)| t).collect();
    log(&format!(
        "service: token resync scanned {} desktop config(s), {} distinct token(s); using newest",
        candidates.len(), distinct.len()));
    candidates.sort_by(|a, b| b.0.cmp(&a.0));
    candidates.into_iter().next()
        .map(|(_, t)| t).unwrap_or_default()
}

#[cfg(target_os = "windows")]
fn elevate_hard_restart_once(service_pid: u32) -> bool {
    let build = crate::crash::BUILD_STAMP;
    let now = now_epoch();
    if let ElevateDecision::Blocked { until_epoch, reason } =
        elevate_decision(now, service_pid, build, load_cooldown().as_ref()) {
        log(&format!(
            "service: elevation cooldown active reason={reason} pid={service_pid} until_epoch={until_epoch} — not asking again"));
        return false;
    }
    save_cooldown(&cooldown_record(now, service_pid, build, "pending"));
    log(&format!(
        "service: elevation requested (UAC) to hard-restart NOT_STOPPABLE service pid={service_pid} onto current exe build={build}"));
    let helper = match std::env::current_exe() {
        Ok(p) => p,
        Err(e) => {
            log(&format!("service: elevation failed — no current exe: {e}"));
            save_cooldown(&cooldown_record(
                now_epoch(), service_pid, build, "elevated-failed"));
            return false;
        }
    };
    // ShellExecute runas directly — no PowerShell wrapper
    // (Defender LOLBin trigger, field 2026-12-28). Declined
    // UAC comes back as win32 error 1223 in the message.
    log("spawn service-elevate-restart: ShellExecute runas \
         Homestead.exe --hard-restart-service");
    let (code, text) = match crate::shell_execute_wait(
        "runas", &helper.display().to_string(),
        "--hard-restart-service") {
        Ok(c) => (Some(c), String::new()),
        Err(e) => (None, e),
    };
    if text.contains("1223") {
        log(&format!(
            "service: elevation declined pid={service_pid} — cooldown 24h, GUI keeps serving 18781"));
        save_cooldown(&cooldown_record(
            now_epoch(), service_pid, build, "uac-declined"));
        return false;
    }
    if code != Some(0) {
        log(&format!(
            "service: elevation failed pid={service_pid} helper_exit={code:?} {} — cooldown 24h",
            text.trim()));
        save_cooldown(&cooldown_record(
            now_epoch(), service_pid, build, "elevated-failed"));
        return false;
    }
    // Verify, don't trust the exit code: service Running
    // under a NEW pid (the wedged one is gone) and its
    // sensor port (18786, service-only) answering proves
    // the new binary is up; 18781 may still be the GUI's
    // until the watchdog releases it. The helper already
    // verified the sensor build stamp equals this build.
    let mut verified = false;
    let mut new_pid = None;
    for _ in 0..20 {
        new_pid = parse_queryex_pid(
            &sc_output("service-queryex", &["queryex", SERVICE_NAME]));
        if service_state() == ServiceState::Running
            && new_pid.is_some() && new_pid != Some(service_pid)
            && port_listening(crate::power::SENSOR_PORT) {
            verified = true;
            break;
        }
        std::thread::sleep(Duration::from_millis(500));
    }
    if verified {
        let _ = std::fs::remove_file(cooldown_path());
        log(&format!(
            "service: elevation succeeded — service restarted onto current exe old_pid={service_pid} new_pid={new_pid:?}, sensor port {} listening, cooldown cleared",
            crate::power::SENSOR_PORT));
        true
    } else {
        log(&format!(
            "service: elevation failed verification pid={service_pid} new_pid={new_pid:?} state={:?} sensor_port_listening={} — cooldown 24h",
            service_state(), port_listening(crate::power::SENSOR_PORT)));
        save_cooldown(&cooldown_record(
            now_epoch(), service_pid, build, "elevated-failed"));
        false
    }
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
        // kill the service process and restart onto the
        // current exe. Unelevated that kill is access-
        // denied against a SYSTEM pid — self-heal once
        // via a single UAC elevation (cooldown-bounded).
        let hard = hard_stop_service();
        stopped = hard.stopped;
        if !stopped && hard.access_denied {
            if maybe_elevate_hard_restart(
                hard.service_pid.unwrap_or(0)) {
                return restart_verdict(true, true);
            }
        }
    }
    if !stopped {
        log("service: restart aborted — service did not stop (not-stoppable and hard stop failed); old process still running");
        return restart_verdict(false, false);
    }
    restart_verdict(true, try_start_service())
}
#[cfg(not(target_os = "windows"))]
pub fn try_restart_service() -> bool { false }

/// Startup service-heal decision (pure, unit-tested).
///
/// Patched 2027-01-01. Before: the install offer fired
/// once ever (desktops) or once per build (Server mode),
/// and the caller marked `service_prompted` before even
/// checking state — so after the 2026-12-31 update failure
/// and manual reinstall left SERVER-SHAWNR with no service
/// at all, nothing healed it and Companion was GUI-served
/// with null CPU temp/watts (PawnIO needs the SYSTEM
/// service). Now: when there is evidence the service was
/// previously installed (recorded installed, service.json
/// present, prompted before, Server mode, or an
/// incomplete-update journal), a missing service is
/// reinstalled once per launch (one UAC, bounded by the
/// caller) and a stopped one is started without UAC
/// first. Fresh installs keep the old rule: one offer,
/// declining does not nag beyond it — but leaving the
/// service toggle ON after declining a repair re-offers
/// next launch; the toggle off is the opt-out and always
/// wins. Unknown state never prompts.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum ServiceHeal {
    None,
    /// Installed but stopped: sc start (user DACL, no
    /// UAC); caller falls back to Install if that fails.
    StartStopped,
    /// Missing: elevated --install-service, one UAC.
    Install,
}

pub fn service_heal_decision(
    enabled: bool, prompted: bool, declined: bool,
    server_mode: bool, previously_installed: bool,
    state: ServiceState,
) -> ServiceHeal {
    if !enabled {
        return ServiceHeal::None;
    }
    match state {
        ServiceState::Running | ServiceState::Unknown =>
            ServiceHeal::None,
        // A stopped service exists, so it was installed:
        // starting it needs no prompt and no UAC.
        ServiceState::Stopped => ServiceHeal::StartStopped,
        ServiceState::NotInstalled => {
            if previously_installed || server_mode {
                // Evidence it was here before and vanished
                // (update failure, manual reinstall):
                // heal once per launch, not once ever.
                // A past decline does not override this:
                // the service existed and is gone.
                ServiceHeal::Install
            } else if !prompted {
                // Fresh install, never offered: the one
                // first-launch offer.
                ServiceHeal::Install
            } else if declined {
                // Fresh offer declined, no evidence it was
                // ever installed: do not nag. (Legacy
                // prompted-but-never-declined records —
                // marked by old builds before checking
                // state — fall through to Install once;
                // that attempt records declined or
                // installed, so it cannot loop.)
                ServiceHeal::None
            } else {
                ServiceHeal::Install
            }
        }
    }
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
/// `--uninstall-service`) via ShellExecute runas — no
/// PowerShell wrapper (Defender LOLBin trigger, field
/// 2026-12-28). Blocking; call off the UI thread.
#[cfg(target_os = "windows")]
fn run_elevated(args: &str) -> Result<(), String> {
    // Same exe, elevated: --install-service / --uninstall-service
    // are handled in main() before any GUI/single-instance work.
    let helper = std::env::current_exe()
        .map_err(|e| format!("Could not find Homestead.exe: {e}"))?;
    log(&format!(
        "spawn service-elevate: ShellExecute runas Homestead.exe {args}"));
    match crate::shell_execute_wait(
        "runas", &helper.display().to_string(), args) {
        Ok(0) => Ok(()),
        Ok(c) => Err(format!(
            "Admin helper exited {c} — see the diagnostics log / service.log.")),
        Err(e) if e.contains("1223") => Err(
            "Admin prompt declined.".to_string()),
        Err(e) => Err(format!("Could not request admin: {e}")),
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
    fn service_heal_decision_covers_vanished_service() {
        use ServiceHeal as H;
        use ServiceState as S;
        // Fresh install: one first-launch offer.
        assert_eq!(service_heal_decision(
            true, false, false, false, false, S::NotInstalled), H::Install);
        // Field 2027-01-01: service vanished after a failed
        // update + manual reinstall on a server that had it
        // (prompted/server-mode/recorded evidence): heal
        // every launch, not once ever/per build.
        assert_eq!(service_heal_decision(
            true, true, false, true, true, S::NotInstalled), H::Install);
        assert_eq!(service_heal_decision(
            true, true, false, false, true, S::NotInstalled), H::Install);
        assert_eq!(service_heal_decision(
            true, false, false, true, false, S::NotInstalled), H::Install);
        // Stopped: start it, no UAC needed first.
        assert_eq!(service_heal_decision(
            true, true, false, true, true, S::Stopped), H::StartStopped);
        // Running/unknown: nothing to do, never prompt.
        assert_eq!(service_heal_decision(
            true, false, false, false, false, S::Running), H::None);
        assert_eq!(service_heal_decision(
            true, true, false, true, true, S::Unknown), H::None);
        // Fresh offer declined, never installed: no nag.
        assert_eq!(service_heal_decision(
            true, true, true, false, false, S::NotInstalled),
            H::None);
        // ...but evidence it existed overrides a decline.
        assert_eq!(service_heal_decision(
            true, true, true, false, true, S::NotInstalled),
            H::Install);
        // Toggle off always wins, evidence or not.
        assert_eq!(service_heal_decision(
            false, true, false, true, true, S::NotInstalled), H::None);
        assert_eq!(service_heal_decision(
            false, false, false, false, false, S::Stopped), H::None);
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
    fn elevation_asks_once_then_cooldown_blocks() {
        // Field 2026-12-28: sc failure code 5 + taskkill
        // 255 from the unelevated GUI is access-denied.
        assert!(hard_stop_access_denied(
            &[Some(5), Some(5), Some(255)], ""));
        assert!(hard_stop_access_denied(
            &[Some(0)], "ERROR: Access is denied."));
        assert!(!hard_stop_access_denied(
            &[Some(0), Some(0)], "SUCCESS"));
        // No record: ask once.
        assert_eq!(elevate_decision(1_000, 20244, "b1", None),
            ElevateDecision::Elevate);
        // Declined/failed record blocks same pid+build 24h.
        let rec = cooldown_record(1_000, 20244, "b1", "uac-declined");
        assert_eq!(rec.until_epoch, 1_000 + 86_400);
        assert!(matches!(
            elevate_decision(2_000, 20244, "b1", Some(&rec)),
            ElevateDecision::Blocked { reason, .. }
                if reason == "uac-declined"));
        // Expired, new service pid, or new GUI build: ask again.
        assert_eq!(elevate_decision(
            1_000 + 86_400, 20244, "b1", Some(&rec)),
            ElevateDecision::Elevate);
        assert_eq!(elevate_decision(2_000, 999, "b1", Some(&rec)),
            ElevateDecision::Elevate);
        assert_eq!(elevate_decision(2_000, 20244, "b2", Some(&rec)),
            ElevateDecision::Elevate);
        // Success clears the record: None asks again.
        assert_eq!(elevate_decision(2_000, 20244, "b1", None),
            ElevateDecision::Elevate);
        // sc qc binPath parse, quoted and bare.
        assert_eq!(parse_qc_bin_path(
            "        BINARY_PATH_NAME   : \"C:\\Users\\x\\Homestead.exe\" --service"),
            Some(r"C:\Users\x\Homestead.exe".to_string()));
        assert_eq!(parse_qc_bin_path("garbage"), None);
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
        Some("--hard-restart-service") => Some(match hard_restart_elevated() {
            Ok(m) => { log(&format!("service: {m}")); 0 }
            Err(e) => { log(&format!("service: hard restart FAILED: {e}")); 1 }
        }),
        Some("--add-firewall-rules") =>
            Some(crate::pairing::add_firewall_rules_elevated()),
        Some("--update-helper") =>
            Some(crate::update_helper::run_helper(args)),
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
#[cfg(not(target_os = "windows"))]
fn hard_restart_elevated() -> Result<String, String> { Err("Windows-only".into()) }

/// Parse `sc.exe qc` BINARY_PATH_NAME (pure): the exe the
/// SCM will actually launch, quotes/args stripped.
pub fn parse_qc_bin_path(text: &str) -> Option<String> {
    let line = text.lines()
        .find(|l| l.contains("BINARY_PATH_NAME"))?;
    let rest = line.split_once(':')?.1.trim();
    if let Some(quoted) = rest.strip_prefix('"') {
        quoted.split('"').next().map(|s| s.to_string())
    } else {
        rest.split_whitespace().next().map(|s| s.to_string())
    }
}

/// Elevated half of the self-heal: this same exe, run as
/// admin via one UAC ask (or by the installer/update
/// helper). Hard-stops a NOT_STOPPABLE service, resyncs
/// the service token from the desktop config so the GUI
/// sensor merge can always authenticate, starts the
/// service onto THIS exe, then proves it: SCM Running,
/// binPath is this exe, sensor port answers with this
/// build stamp, and CPU temp/watts presence is logged
/// with its exact source/reason either way.
#[cfg(target_os = "windows")]
fn hard_restart_elevated() -> Result<String, String> {
    std::env::set_var("HOMESTEAD_LOG_FILE", service_log_path());
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    log(&format!(
        "service: elevated hard restart start pid={} exe={} build={}",
        std::process::id(), exe.display(),
        crate::crash::BUILD_STAMP));
    if service_state() == ServiceState::NotInstalled {
        return Err("service not installed".into());
    }
    // Token resync before start: GUI config token is the
    // one the merge query presents; service.json must
    // match or every merge 401s. Values never logged.
    match load_service_config() {
        Ok(mut cfg) => {
            let desktop_token = newest_desktop_token();
            if desktop_token.is_empty() {
                log("service: desktop config token unreadable — keeping service token");
            } else if cfg["token"].as_str() == Some(&desktop_token) {
                log("service: token already matches desktop config");
            } else {
                cfg["token"] = json!(desktop_token);
                save_service_config(&cfg)?;
                log("service: token resynced from desktop config");
            }
        }
        Err(e) => log(&format!(
            "service: service config unreadable ({e}) — restart will likely fail to start")),
    }
    if service_state() != ServiceState::Stopped {
        let _ = run_cmd("sc.exe", &["stop", SERVICE_NAME]);
        if !wait_state(ServiceState::Stopped, 10) {
            let hard = hard_stop_service();
            if !hard.stopped {
                return Err(format!(
                    "hard stop failed even elevated (pid={:?} access_denied={})",
                    hard.service_pid, hard.access_denied));
            }
        }
    }
    // binPath must point at this exe or the restart just
    // relaunches whatever stale path SCM holds.
    let (_, qc) = run_cmd("sc.exe", &["qc", SERVICE_NAME]);
    match parse_qc_bin_path(&qc) {
        Some(p) if p.eq_ignore_ascii_case(&exe.display().to_string()) =>
            log(&format!("service: binPath verified = {p}")),
        Some(p) => {
            log(&format!(
                "service: binPath {p} != current exe {} — repointing",
                exe.display()));
            let bin = format!("\"{}\" --service", exe.display());
            let (ok, out) = run_cmd("sc.exe", &["config",
                SERVICE_NAME, "binPath=", &bin]);
            if !ok { return Err(format!("sc config binPath failed: {out}")); }
        }
        None => log("service: binPath unreadable from sc qc — starting anyway, sensor build check will judge"),
    }
    // Firewall rules re-ensured while already elevated:
    // a stale program path drops LAN inbound as a timeout
    // with a healthy-looking desktop (field 2026-12-28).
    for (rule, protocol) in [(SERVICE_FIREWALL_RULE, "TCP"),
                             ("Homestead Companion Service UDP", "UDP")] {
        let _ = run_cmd("netsh", &["advfirewall", "firewall",
            "delete", "rule", &format!("name={rule}")]);
        let (fw_ok, fw_out) = run_cmd("netsh", &[
            "advfirewall", "firewall", "add", "rule",
            &format!("name={rule}"),
            "dir=in", "action=allow",
            &format!("program={}", exe.display()),
            "profile=any", &format!("protocol={protocol}"),
            "enable=yes",
        ]);
        log(&format!(
            "service: firewall rule {rule} re-ensured={fw_ok} {fw_out}"));
    }
    // Restore restart-on-failure (hard stop cleared it;
    // a plain stop may not have — restoring is idempotent).
    let _ = run_cmd("sc.exe", &["failure", SERVICE_NAME,
        "reset=", "86400",
        "actions=", "restart/5000/restart/5000/restart/30000"]);
    let _ = run_cmd("sc.exe", &["failureflag", SERVICE_NAME, "1"]);
    let (ok, out) = run_cmd("sc.exe", &["start", SERVICE_NAME]);
    if !ok && service_state() != ServiceState::Running {
        return Err(format!("sc start failed: {out}"));
    }
    if !wait_state(ServiceState::Running, 20) {
        return Err("service did not reach RUNNING".into());
    }
    let new_pid = parse_queryex_pid(
        &sc_output("service-queryex", &["queryex", SERVICE_NAME]));
    log(&format!(
        "service: restarted, SCM Running new_pid={new_pid:?} port18781_listening={}",
        port_listening(crate::power::POWER_PORT)));
    // Prove the NEW binary: sensor port must answer with
    // this build stamp (an old service has no sensor port
    // at all; a stale one reports its own stamp).
    let token = load_service_config()
        .map(|c| c["token"].as_str().unwrap_or("").to_string())
        .unwrap_or_default();
    let mut last = String::new();
    for _ in 0..40 {
        match fetch_sensor_for_verify(&token) {
            Ok(sensor) => {
                let svc_build = sensor["build_stamp"].as_str()
                    .unwrap_or("").to_string();
                if svc_build != crate::crash::BUILD_STAMP {
                    return Err(format!(
                        "sensor port answered build={svc_build} != current {} — old service binary still serving",
                        crate::crash::BUILD_STAMP));
                }
                log(&format!(
                    "service: sensor port verified build={svc_build} service_pid={} cpu_temp_present={} cpu_temp_source={:?} cpu_watts_present={} watts_source={:?} cpu_thermal_throttling={}",
                    sensor["service_pid"],
                    sensor["cpu_temp_c"].is_number(),
                    sensor["cpu_temp_source"].as_str().unwrap_or("?"),
                    sensor["watts"]["cpu"].is_number(),
                    sensor["watts"]["source"].as_str().unwrap_or("?"),
                    sensor["cpu_thermal_throttling"].as_bool()
                        .map(|b| b.to_string())
                        .unwrap_or_else(|| "unknown".into())));
                return Ok(format!(
                    "hard restart verified (new_pid={new_pid:?}, sensor build={svc_build}, cpu_temp_present={}, cpu_watts_present={})",
                    sensor["cpu_temp_c"].is_number(),
                    sensor["watts"]["cpu"].is_number()));
            }
            Err(e) => last = e,
        }
        std::thread::sleep(Duration::from_millis(500));
    }
    Err(format!("sensor port never verified: {last}"))
}

/// GET the service sensor subset with the service token
/// (elevated verify only; GUI merge has its own fetch).
#[cfg(target_os = "windows")]
fn fetch_sensor_for_verify(token: &str) -> Result<Value, String> {
    let addr: std::net::SocketAddr =
        format!("127.0.0.1:{}", crate::power::SENSOR_PORT)
            .parse::<std::net::SocketAddr>()
            .map_err(|e| e.to_string())?;
    let mut stream = TcpStream::connect_timeout(
        &addr, Duration::from_millis(700))
        .map_err(|e| format!("connect: {e}"))?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(3)));
    let req = format!(
        "GET /power/sensor-stats HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer {token}\r\nConnection: close\r\n\r\n");
    stream.write_all(req.as_bytes())
        .map_err(|e| format!("write: {e}"))?;
    let mut resp = String::new();
    stream.read_to_string(&mut resp)
        .map_err(|e| format!("read: {e}"))?;
    let status: u16 = resp.split_whitespace().nth(1)
        .and_then(|c| c.parse().ok()).unwrap_or(0);
    if status != 200 {
        return Err(format!("HTTP {status}"));
    }
    let body = resp.split("\r\n\r\n").nth(1)
        .ok_or("no body")?;
    serde_json::from_str(body).map_err(|e| e.to_string())
}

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
    // actually polls (stats::note_demand, 90 s silence lease).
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
        let mut sensor_misses = 0;
        loop {
            let tok = token.read().map(|t| t.clone())
                .unwrap_or_default();
            // GUI owning 18781 is healthy coexistence, not a
            // wedge: probe_service()==Some(false) means the
            // desktop answered. Only silence/token rejection
            // counts — requiring Some(true) made the service
            // exit every ~3 min whenever the GUI held the
            // port, feeding the takeover restart loop
            // (field 2026-12-28 22:29-22:32).
            if matches!(crate::power::probe_service_ex(&tok),
                crate::power::ProbeVerdict::Service
                | crate::power::ProbeVerdict::Desktop) {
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
            // Probe our own sensor listener (18786) too: when the
            // desktop owns 18781, a wedged 18786 used to go
            // unnoticed forever. TokenMismatch still proves the
            // listener is alive (GUI handles token resync).
            if matches!(crate::power::probe_sensor_port(&tok),
                crate::power::ProbeVerdict::Service
                | crate::power::ProbeVerdict::TokenMismatch) {
                sensor_misses = 0;
            } else {
                sensor_misses += 1;
                log(&format!(
                    "service: sensor port {} health probe miss {sensor_misses}/3",
                    crate::power::SENSOR_PORT));
                if sensor_misses >= 3 {
                    log("service: sensor listener wedged — exiting for SCM restart");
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
