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

pub const BUILD_STAMP: &str = match option_env!("HOMESTEAD_BUILD_STAMP") {
    Some(s) => s,
    None => "unknown",
};

static INSTALLED: AtomicBool = AtomicBool::new(false);
static WRITING: AtomicBool = AtomicBool::new(false);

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

/// Install the panic hook once, chaining the previous hook so
/// stderr behaviour is unchanged.
pub fn install() {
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
