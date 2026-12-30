//! Crash reports: a panic writes a timestamped report to the
//! user's real Downloads folder (Windows known-folder path via
//! `dirs`, so a redirected Downloads is honoured; ~/Downloads on
//! macOS) and leaves a line in the diagnostics log naming the
//! file. The report carries version/build, the panic message and
//! location, a backtrace when available, and the recent
//! diagnostics tail — all sanitized, never overwriting an
//! existing file. The SYSTEM service has no user Downloads, so
//! its reports land beside service.log instead.

use std::io::Write;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;

pub const BUILD_STAMP: &str = match option_env!("HOMESTEAD_BUILD_STAMP") {
    Some(s) => s,
    None => "unknown",
};

static INSTALLED: AtomicBool = AtomicBool::new(false);
static WRITING: AtomicBool = AtomicBool::new(false);


static STARTED: std::sync::OnceLock<std::time::Instant> =
    std::sync::OnceLock::new();
static UPDATE_STATUS: Mutex<String> = Mutex::new(String::new());
static THERMAL_STATUS: Mutex<String> = Mutex::new(String::new());

/// Record CPU temp/throttling/fallback for the health line
/// (set by the stats sampler; sanitized slugs only).
pub fn set_thermal_status(temp_c: Option<f64>,
                          throttling: Option<bool>,
                          fallback: &str) {
    let line = format!("cpu_temp_c={} throttling={} fallback={}",
        temp_c.map(|t| format!("{t:.0}"))
            .unwrap_or_else(|| "null".into()),
        throttling.map(|b| b.to_string())
            .unwrap_or_else(|| "unknown".into()),
        health_slug(fallback));
    if let Ok(mut slot) = THERMAL_STATUS.lock() { *slot = line; }
}
static GPU_THERMAL_STATUS: Mutex<String> = Mutex::new(String::new());
pub fn set_gpu_thermal_status(vendor: &str, temp_c: Option<f64>,
                              source: &str, fallback: &str) {
    let line = format!(
        "gpu_vendor={} gpu_temp_c={} gpu_source={} gpu_fallback={}",
        health_slug(vendor),
        temp_c.map(|t| format!("{t:.0}"))
            .unwrap_or_else(|| "null".into()),
        health_slug(source), health_slug(fallback));
    if let Ok(mut slot) = GPU_THERMAL_STATUS.lock() {
        *slot = line;
    }
}
fn gpu_thermal_status() -> String {
    GPU_THERMAL_STATUS.lock().ok()
        .filter(|s| !s.trim().is_empty())
        .map(|s| s.clone())
        .unwrap_or_else(|| "gpu_vendor=unknown gpu_temp_c=unknown \
            gpu_source=unknown gpu_fallback=unknown".into())
}
fn thermal_status() -> String {
    THERMAL_STATUS.lock().ok()
        .filter(|s| !s.trim().is_empty())
        .map(|s| s.clone())
        .unwrap_or_else(|| "cpu_temp_c=unknown throttling=unknown fallback=unknown".into())
}

/// Record the update verdict for the health line (set by
/// the desktop after each check; the service leaves it
/// unknown rather than guessing).
pub fn set_update_status(status: &str) {
    if let Ok(mut slot) = UPDATE_STATUS.lock() {
        *slot = status.to_string();
    }
}
fn update_status() -> String {
    UPDATE_STATUS.lock().ok()
        .filter(|s| !s.trim().is_empty())
        .map(|s| s.clone())
        .unwrap_or_else(|| "unknown".into())
}
pub fn uptime_secs() -> u64 {
    STARTED.get().map(|t| t.elapsed().as_secs()).unwrap_or(0)
}
fn health_slug(v: &str) -> String {
    let slug: String = v.chars().map(|c|
        if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_') {
            c
        } else { '-' }).collect();
    let mut collapsed = String::new();
    for c in slug.chars() {
        if c == '-' && collapsed.ends_with('-') { continue; }
        collapsed.push(c);
    }
    let slug = collapsed.trim_matches('-');
    if slug.is_empty() { "unknown".into() }
    else { slug.chars().take(60).collect() }
}
/// Error-ish lines in a log tail (cheap scan, no parsing).
pub fn recent_error_count<'a>(
    lines: impl Iterator<Item = &'a str>) -> usize {
    lines.filter(|l| {
        let low = l.to_ascii_lowercase();
        low.contains("error") || low.contains("failed")
            || low.contains("crash")
    }).count()
}
/// One-line health summary: first line of every copied or
/// shared log, so a pasted tail identifies itself even when
/// the session-start line has scrolled out of the budget.
pub fn health_line(errors_recent: usize) -> String {
    health_line_for("Homestead", env!("CARGO_PKG_VERSION"),
        BUILD_STAMP,
        &format!("{}-{}", std::env::consts::OS,
                 std::env::consts::ARCH),
        Some(uptime_secs()), &update_status(), errors_recent,
        &format!("{} {}", thermal_status(),
                 gpu_thermal_status()))
}
pub fn health_line_for(app: &str, version: &str, build: &str,
                       os: &str, uptime_s: Option<u64>,
                       update: &str, errors_recent: usize,
                       thermal: &str)
    -> String {
    format!("health: app={} version={} build={} os={} \
             uptime_s={} update={} errors_recent={errors_recent} \
             {thermal}",
        health_slug(app), health_slug(version),
        health_slug(build), health_slug(os),
        uptime_s.map(|u| u.to_string())
            .unwrap_or_else(|| "unknown".into()),
        health_slug(update))
}

/// Parse an HTTP Date header (IMF-fixdate, GMT) to epoch
/// seconds. Manual: no date-parser dependency for one header.
pub fn parse_http_date_epoch(v: &str) -> Option<i64> {
    let parts: Vec<&str> = v.split_whitespace().collect();
    if parts.len() != 6 { return None; }
    let day: i64 = parts[1].parse().ok()?;
    let month: i64 = match parts[2] {
        "Jan" => 1, "Feb" => 2, "Mar" => 3, "Apr" => 4,
        "May" => 5, "Jun" => 6, "Jul" => 7, "Aug" => 8,
        "Sep" => 9, "Oct" => 10, "Nov" => 11, "Dec" => 12,
        _ => return None,
    };
    let year: i64 = parts[3].parse().ok()?;
    let hms: Vec<i64> = parts[4].split(':')
        .map(|p| p.parse().ok()).collect::<Option<Vec<_>>>()?;
    if hms.len() != 3 { return None; }
    let y = if month <= 2 { year - 1 } else { year };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let mp = (month + 9) % 12;
    let doy = (153 * mp + 2) / 5 + day - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    let days = era * 146097 + doe - 719468;
    Some(days * 86400 + hms[0] * 3600 + hms[1] * 60 + hms[2])
}
fn now_epoch() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64).unwrap_or(0)
}
static SERVER_CLOCK_OFFSET: Mutex<Option<i64>> = Mutex::new(None);
/// Remember the GitHub Date header from any response (no log
/// line per response — logged once before a download).
pub fn note_server_date(date: Option<&str>) {
    if let Some(server) = date.and_then(parse_http_date_epoch) {
        if let Ok(mut slot) = SERVER_CLOCK_OFFSET.lock() {
            *slot = Some(now_epoch() - server);
        }
    }
}
/// Log clock skew vs the server Date header. Logging only —
/// a skewed clock never blocks an update. Warns past 5 min.
pub fn log_clock_skew(date: Option<&str>) {
    note_server_date(date);
    let offset = SERVER_CLOCK_OFFSET.lock().ok()
        .and_then(|slot| *slot);
    match offset {
        Some(off) if off.abs() > 300 => crate::hap::tstat_log(
            &format!("update preflight WARNING clock skew: \
                      clock_offset_s={off} vs GitHub Date \
                      header (>5 min — check the system \
                      clock; proceeding)")),
        Some(off) => crate::hap::tstat_log(&format!(
            "update preflight: clock_offset_s={off} \
             vs GitHub Date header")),
        None => crate::hap::tstat_log(
            "update preflight: clock_offset_s=unknown \
             (no GitHub Date header seen yet)"),
    }
}
/// Before an update download/install: free space on the
/// target volume vs asset + margin (64 MiB + a quarter of
/// the asset for installer staging), and clock skew.
/// Warns only; the download still proceeds.
pub fn log_update_preflight(asset_name: &str, asset_size: u64,
                            target_dir: &std::path::Path) {
    let mut dir = target_dir;
    while !dir.exists() {
        match dir.parent() {
            Some(parent) => dir = parent,
            None => break,
        }
    }
    let need = asset_size + 64 * 1024 * 1024 + asset_size / 4;
    match fs2::available_space(dir) {
        Ok(free) if free < need => crate::hap::tstat_log(
            &format!("update preflight WARNING disk space: \
                      {asset_name} free_bytes={free} \
                      need_bytes={need} (asset {asset_size} \
                      + margin) — download/install may fail")),
        Ok(free) => crate::hap::tstat_log(&format!(
            "update preflight: {asset_name} free_bytes={free} \
             need_bytes={need} (asset {asset_size} + margin)")),
        Err(e) => crate::hap::tstat_log(&format!(
            "update preflight: {asset_name} free space \
             unknown ({e})")),
    }
    log_clock_skew(None);
}

/// UI freeze watchdog verdict (pure): a stall is a frame gap
/// past 2 s while the window was on screen and active
/// (cameras/drag/download keep frames coming), capped at
/// 10 s — longer is sleep/hidden, already logged as such.
/// Idle gaps are not freezes: timers repaint minutes apart.
pub fn ui_stall_secs(gap_s: f32, on_screen: bool,
                     active: bool) -> Option<f32> {
    if !on_screen || !active || gap_s <= 2.0 || gap_s > 10.0 {
        return None;
    }
    Some(gap_s)
}
static LAST_UI_STALL: Mutex<Option<std::time::Instant>> =
    Mutex::new(None);
fn ui_stall_deduped() -> bool {
    let Ok(mut last) = LAST_UI_STALL.lock() else {
        return true };
    if last.map(|t| t.elapsed().as_secs() < 60)
        .unwrap_or(false) {
        return true;
    }
    *last = Some(std::time::Instant::now());
    false
}
/// Log a UI stall once, deduped to one line per minute.
pub fn log_ui_stall(gap_s: f32, on_screen: bool, active: bool) {
    let Some(stall) = ui_stall_secs(gap_s, on_screen, active)
    else { return };
    if ui_stall_deduped() { return; }
    crate::hap::tstat_log(&format!(
        "ui stall: frame gap {stall:.1}s while on screen"));
}
/// A single ui()/logic() pass past 2 s is a freeze
/// regardless of cadence; same dedupe.
pub fn log_ui_pass_duration(dur: std::time::Duration) {
    if dur.as_secs_f32() <= 2.0 || ui_stall_deduped() {
        return;
    }
    crate::hap::tstat_log(&format!(
        "ui stall: frame pass took {:.1}s", dur.as_secs_f32()));
}

fn report_dir() -> Option<PathBuf> {
    // Service mode: no interactive user's Downloads exists for
    // SYSTEM; keep the report beside the service log.
    if std::env::var_os("HOMESTEAD_LOG_FILE").is_some() {
        return crate::service::service_log_path()
            .parent().map(|p| p.to_path_buf());
    }
    if let Some(dir) = dirs::download_dir() {
        if dir.is_dir() {
            return Some(dir);
        }
    }
    dirs::home_dir().map(|h| h.join("Downloads"))
}

fn unique_path(dir: &std::path::Path, stamp: &str) -> Option<PathBuf> {
    for n in 0..100u32 {
        let name = if n == 0 {
            format!("Homestead-crash-{stamp}.log")
        } else {
            format!("Homestead-crash-{stamp}-{n}.log")
        };
        let path = dir.join(name);
        if !path.exists() {
            return Some(path);
        }
    }
    None
}

/// Write one crash report; returns the file name (not the full
/// path — the diagnostics log never carries a username).
pub fn write_report(kind: &str, detail: &str) -> Option<String> {
    if WRITING.swap(true, Ordering::SeqCst) {
        return None;
    }
    let result = std::panic::catch_unwind(|| write_report_inner(kind, detail))
        .ok().flatten();
    WRITING.store(false, Ordering::SeqCst);
    result
}

fn write_report_inner(kind: &str, detail: &str) -> Option<String> {
    let dir = report_dir()?;
    let _ = std::fs::create_dir_all(&dir);
    let now = chrono::Local::now();
    let stamp = format!("{}-{:03}",
        now.format("%Y%m%d-%H%M%S"), now.timestamp_subsec_millis());
    let path = unique_path(&dir, &stamp)?;
    let thread = std::thread::current();
    let tail = crate::hap::tstat_log_text();
    let tail_lines: Vec<&str> = tail.lines().collect();
    let tail_start = tail_lines.len().saturating_sub(200);
    let mut body = String::new();
    body.push_str(&health_line(recent_error_count(
        tail_lines[tail_start..].iter().copied())));
    body.push('\n');
    body.push_str("Homestead crash report\n");
    body.push_str(&format!("time: {}\n", now.format("%Y-%m-%d %H:%M:%S%.3f %:z")));
    body.push_str(&format!("version: {}\n", env!("CARGO_PKG_VERSION")));
    body.push_str(&format!("build: {BUILD_STAMP}\n"));
    body.push_str(&format!("os: {} {}\n",
        std::env::consts::OS, std::env::consts::ARCH));
    body.push_str(&format!("kind: {kind}\n"));
    body.push_str(&format!("thread: {}\n",
        thread.name().unwrap_or("(unnamed)")));
    body.push_str(&format!("detail: {}\n",
        crate::hap::sanitize_log_line(detail)));
    let backtrace = std::backtrace::Backtrace::force_capture();
    body.push_str(&format!("\nbacktrace:\n{}\n",
        crate::hap::sanitize_log_line(&backtrace.to_string())));
    body.push_str("\nrecent diagnostics log:\n");
    for line in &tail_lines[tail_start..] {
        body.push_str(&crate::hap::sanitize_log_line(line));
        body.push('\n');
    }
    // create_new: a same-millisecond second crash gets its own
    // file (unique_path already skipped existing names).
    let mut f = std::fs::OpenOptions::new()
        .write(true).create_new(true).open(&path).ok()?;
    f.write_all(body.as_bytes()).ok()?;
    let _ = f.sync_all();
    let name = path.file_name()?.to_string_lossy().into_owned();
    crate::hap::tstat_log(&format!(
        "crash: {kind} — report written to Downloads/{name}"));
    Some(name)
}

/// Export a diagnostics copy to the user's Downloads folder
/// (known folder via dirs — never a hardcoded path),
/// treated like a crash report: timestamped
/// `Homestead-diagnostics-<stamp>-<reason>.log`, sanitized,
/// bounded to the newest 500 lines, never overwriting.
/// Automatic exports (missing bundled exe / quarantine
/// suspected, update failure) throttle to one per reason
/// per day via a marker in the config dir; manual export
/// always writes. The SYSTEM service has no user Downloads
/// and exports nothing. Returns the file name.
pub fn export_diagnostics(reason: &str, automatic: bool)
    -> Option<String>
{
    if std::env::var_os("HOMESTEAD_LOG_FILE").is_some() {
        return None; // service mode: no user Downloads
    }
    let now = chrono::Local::now();
    if automatic {
        let marker = crate::config_dir()
            .join(format!("diag-export-{reason}.txt"));
        if let Ok(text) = std::fs::read_to_string(&marker) {
            if let Ok(last) = text.trim().parse::<i64>() {
                if now.timestamp() - last < 24 * 3600 {
                    return None;
                }
            }
        }
        let _ = std::fs::create_dir_all(crate::config_dir());
        let _ = std::fs::write(&marker,
            now.timestamp().to_string());
    }
    let dir = dirs::download_dir()
        .filter(|d| d.is_dir())
        .or_else(|| dirs::home_dir().map(|h| h.join("Downloads")))?;
    let _ = std::fs::create_dir_all(&dir);
    let stamp = format!("{}-{:03}",
        now.format("%Y%m%d-%H%M%S"),
        now.timestamp_subsec_millis());
    let mut path = None;
    for n in 0..100u32 {
        let name = if n == 0 {
            format!("Homestead-diagnostics-{stamp}-{reason}.log")
        } else {
            format!(
                "Homestead-diagnostics-{stamp}-{reason}-{n}.log")
        };
        let candidate = dir.join(name);
        if !candidate.exists() { path = Some(candidate); break; }
    }
    let path = path?;
    let text = crate::hap::tstat_log_text();
    let lines: Vec<&str> = text.lines().collect();
    let start = lines.len().saturating_sub(500);
    let mut body = String::new();
    body.push_str(&health_line(recent_error_count(
        lines[start..].iter().copied())));
    body.push('\n');
    body.push_str("Homestead diagnostics export\n");
    body.push_str(&format!("time: {}\n",
        now.format("%Y-%m-%d %H:%M:%S%.3f %:z")));
    body.push_str(&format!("version: {}\n",
        env!("CARGO_PKG_VERSION")));
    body.push_str(&format!("build: {BUILD_STAMP}\n"));
    body.push_str(&format!("reason: {reason}\n"));
    body.push_str(&format!(
        "log: newest {} of {} lines (sanitized)\n\n",
        lines.len() - start, lines.len()));
    for line in &lines[start..] {
        body.push_str(&crate::hap::sanitize_log_line(line));
        body.push('\n');
    }
    let mut f = std::fs::OpenOptions::new()
        .write(true).create_new(true).open(&path).ok()?;
    f.write_all(body.as_bytes()).ok()?;
    let _ = f.sync_all();
    let name = path.file_name()?.to_string_lossy().into_owned();
    crate::hap::tstat_log(&format!(
        "diagnostics export reason={reason} \
         automatic={automatic} written to Downloads/{name}"));
    Some(name)
}

/// Install the panic hook once, chaining the previous hook so
/// stderr behaviour is unchanged.
pub fn install() {
    let _ = STARTED.set(std::time::Instant::now());
    if INSTALLED.swap(true, Ordering::SeqCst) {
        return;
    }
    let previous = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        let location = info.location()
            .map(|l| format!(" at {}:{}:{}", l.file(), l.line(), l.column()))
            .unwrap_or_default();
        let message = if let Some(s) = info.payload().downcast_ref::<&str>() {
            s.to_string()
        } else if let Some(s) = info.payload().downcast_ref::<String>() {
            s.clone()
        } else {
            "panic (non-string payload)".to_string()
        };
        let _ = write_report("panic", &format!("{message}{location}"));
        previous(info);
    }));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn health_line_and_http_date() {
        let h = health_line_for("Homestead", "2.11.0",
            "abc123", "windows-x86_64", Some(42),
            "up-to-date (latest 2.11.0)", 3,
            "cpu_temp_c=83 throttling=true fallback=none");
        assert!(h.starts_with("health: app=Homestead \
            version=2.11.0 build=abc123"), "{h}");
        assert!(h.contains("uptime_s=42"), "{h}");
        assert!(h.contains("errors_recent=3"), "{h}");
        assert!(h.contains("cpu_temp_c=83 throttling=true \
            fallback=none"), "{h}");
        assert_eq!(parse_http_date_epoch(
            "Wed, 30 Dec 2026 16:49:15 GMT"),
            Some(1798649355));
        assert_eq!(parse_http_date_epoch("junk"), None);
    }
    #[test]
    fn ui_stall_only_on_screen_active() {
        assert_eq!(ui_stall_secs(3.0, true, true), Some(3.0));
        assert_eq!(ui_stall_secs(3.0, false, true), None);
        assert_eq!(ui_stall_secs(3.0, true, false), None);
        assert_eq!(ui_stall_secs(60.0, true, true), None);
        assert_eq!(ui_stall_secs(1.0, true, true), None);
    }
    #[test]
    fn unique_path_never_overwrites() {
        let dir = std::env::temp_dir()
            .join(format!("homestead-crash-test-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let first = unique_path(&dir, "20261227-010203-004").unwrap();
        std::fs::write(&first, "x").unwrap();
        let second = unique_path(&dir, "20261227-010203-004").unwrap();
        assert_ne!(first, second);
        assert!(second.file_name().unwrap()
            .to_string_lossy().ends_with("-1.log"));
        let _ = std::fs::remove_dir_all(&dir);
    }
}
