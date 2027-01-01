//! Native Windows self-update helper (patched 2027-01-01).
//!
//! Field 2026-12-31 22:27 EST, SERVER-SHAWNR: the old helper
//! was a hidden PowerShell script (`execution-policy bypass
//! -WindowStyle Hidden`). It stopped HomesteadService, the
//! GUI quit for the update, and then nothing landed or
//! relaunched for ~2h46m until a manual reinstall — after
//! which the service was not installed at all and the
//! firewall rule pointed nowhere. Whatever killed that
//! helper (the log cannot prove it: the script left no
//! stage record past the service stop), the shape was the
//! defect: a script interpreter Defender distrusts, service
//! stopped before the backup was even attempted, unchecked
//! copies, no trap, no journal, and a rollback that never
//! reinstalled a missing service.
//!
//! This module is the replacement: a named copy of
//! Homestead.exe itself (`HomesteadUpdateHelper.exe` in the
//! update cache, so the installed exe is never locked by
//! its own helper) run as `--update-helper <journal>`.
//! Before the GUI quits it persists a pending-update
//! journal (fingerprint, installer, backup path, whether
//! the service was installed/running). The helper then, in
//! order, logging and journaling every stage to disk:
//! wait for the GUI pid, verify the installer, stage and
//! hash-verify a backup of the current exe, only then stop
//! the service, run the installer, verify the new exe,
//! restore the service (start it, hard-restart a stale
//! one, or reinstall it elevated if it vanished), relaunch,
//! and wait for the healthy-first-launch marker. Any
//! failure rolls back exe AND service and relaunches the
//! previous build. If the helper itself is killed, the
//! journal survives: the next GUI launch detects the
//! incomplete update, logs it by name, exports a
//! diagnostics bundle to Downloads, and the startup
//! service/firewall heals finish the repair.

use serde::{Deserialize, Serialize};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::time::Duration;

/// Persisted pending-update journal. Written by the GUI
/// before it quits for an update; stage-updated by the
/// helper; deleted only on proven success. Its presence
/// at GUI launch with a dead helper pid is the
/// incomplete-update signal.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Journal {
    pub fingerprint: String,
    pub installer: String,
    pub exe_path: String,
    pub install_dir: String,
    pub backup_path: String,
    pub log_file: String,
    pub ok_marker: String,
    pub rollback_marker: String,
    pub service_was_installed: bool,
    pub service_was_running: bool,
    pub pid_to_wait: u32,
    #[serde(default)]
    pub helper_pid: u32,
    #[serde(default)]
    pub stage: String,
    #[serde(default)]
    pub started_ms: i64,
    #[serde(default)]
    pub updated_ms: i64,
    #[serde(default)]
    pub elevated: bool,
    /// Manual-installer path (no helper): journal still
    /// written so the next launch can heal the service.
    #[serde(default)]
    pub manual: bool,
}

pub fn journal_path() -> PathBuf {
    crate::config_dir().join("pending-update.json")
}

fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64).unwrap_or(0)
}

/// Atomic journal write (tmp + rename + sync): a kill
/// mid-write leaves the previous stage record, never a
/// torn file the next launch cannot parse.
pub fn write_journal(j: &Journal) -> Result<(), String> {
    let path = journal_path();
    write_journal_at(&path, j)
}

pub fn write_journal_at(path: &Path, j: &Journal) -> Result<(), String> {
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    }
    let tmp = path.with_extension("json.tmp");
    let body = serde_json::to_string_pretty(j)
        .map_err(|e| e.to_string())?;
    {
        let mut f = std::fs::File::create(&tmp)
            .map_err(|e| e.to_string())?;
        f.write_all(body.as_bytes()).map_err(|e| e.to_string())?;
        f.sync_all().map_err(|e| e.to_string())?;
    }
    // Windows rename does not replace; remove then rename.
    // The tmp is complete and synced first, so the window
    // where only the tmp exists still parses on recovery
    // (read_journal checks the tmp too).
    let _ = std::fs::remove_file(path);
    std::fs::rename(&tmp, path).map_err(|e| e.to_string())
}

pub fn read_journal() -> Option<Journal> {
    read_journal_at(&journal_path())
}

pub fn read_journal_at(path: &Path) -> Option<Journal> {
    for candidate in [path.to_path_buf(),
                      path.with_extension("json.tmp")] {
        if let Ok(text) = std::fs::read_to_string(&candidate) {
            if let Ok(j) = serde_json::from_str::<Journal>(&text) {
                return Some(j);
            }
        }
    }
    None
}

pub fn clear_journal() {
    let _ = std::fs::remove_file(journal_path());
    let _ = std::fs::remove_file(
        journal_path().with_extension("json.tmp"));
}

/// What a GUI launch should do about a leftover journal
/// (pure, unit-tested).
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum HealDecision {
    /// No journal: nothing happened.
    None,
    /// Helper still running (it relaunched us and is
    /// waiting for the healthy marker): do not fight it.
    WaitForHelper,
    /// Update proved complete: drop the journal.
    Complete,
    /// Exe missing but a verified backup exists: restore.
    RestoreBackup,
    /// Exe present, update incomplete: service/firewall
    /// heals + a named log line + bundle, then clear.
    HealService,
}

pub fn heal_decision(
    journal: Option<&Journal>, helper_alive: bool,
    exe_exists: bool, backup_exists: bool,
    ok_marker_matches: bool, journal_age_ms: i64,
) -> HealDecision {
    let Some(j) = journal else { return HealDecision::None };
    if j.stage == "complete" || ok_marker_matches {
        return HealDecision::Complete;
    }
    // A live helper owns the install — but only while the
    // journal is fresh. A helper pid recycled by an
    // unrelated process must not block healing forever;
    // the whole install (installer + healthy wait) is
    // bounded well under 30 minutes.
    if helper_alive && !j.manual && journal_age_ms < 30 * 60 * 1000 {
        return HealDecision::WaitForHelper;
    }
    if !exe_exists && backup_exists {
        return HealDecision::RestoreBackup;
    }
    HealDecision::HealService
}

/// Open for reading with full sharing on Windows
/// (FILE_SHARE_READ|WRITE|DELETE). Field 2027-01-01
/// 01:52 EST, SERVER-SHAWNR: staging the helper copy of
/// the running exe failed "source Homestead.exe
/// unhashable" — the GUI and the just-installed SYSTEM
/// service both had the image mapped, and a plain
/// fs::read could not open it. A running image must
/// still be readable; share everything and stream.
fn open_shared(path: &Path) -> std::io::Result<std::fs::File> {
    #[cfg(target_os = "windows")]
    {
        use std::os::windows::fs::OpenOptionsExt;
        std::fs::OpenOptions::new()
            .read(true)
            .share_mode(0x1 | 0x2 | 0x4)
            .open(path)
    }
    #[cfg(not(target_os = "windows"))]
    {
        std::fs::File::open(path)
    }
}

fn io_error_named(e: &std::io::Error) -> String {
    match e.raw_os_error() {
        Some(code) => format!("win32 error {code} ({e})"),
        None => e.to_string(),
    }
}

/// Streaming SHA-256 with the failure named (win32 error
/// code included) instead of swallowed into None — the
/// 01:52 field log could not say WHY the exe was
/// unhashable, only that it was.
pub fn file_sha256_detailed(path: &Path)
    -> Result<String, String>
{
    use sha2::Digest;
    let mut f = open_shared(path).map_err(|e| format!(
        "open {} failed: {}", path.display(),
        io_error_named(&e)))?;
    let mut h = sha2::Sha256::new();
    let mut buf = [0u8; 65536];
    loop {
        let n = std::io::Read::read(&mut f, &mut buf)
            .map_err(|e| format!(
                "read {} failed: {}", path.display(),
                io_error_named(&e)))?;
        if n == 0 { break; }
        h.update(&buf[..n]);
    }
    Ok(format!("{:x}", h.finalize()))
}

pub fn file_sha256(path: &Path) -> Option<String> {
    file_sha256_detailed(path).ok()
}

/// Stream-copy src to dst hashing as we go, with the
/// same full sharing. Returns (bytes, sha256 of the
/// bytes actually copied) — proof of the staged copy
/// even when hashing the source in place fails.
fn copy_shared_hashing(src: &Path, dst: &Path)
    -> Result<(u64, String), String>
{
    use sha2::Digest;
    let mut input = open_shared(src).map_err(|e| format!(
        "open {} failed: {}", src.display(),
        io_error_named(&e)))?;
    let mut output = std::fs::File::create(dst)
        .map_err(|e| format!(
            "create {} failed: {}", dst.display(),
            io_error_named(&e)))?;
    let mut h = sha2::Sha256::new();
    let mut buf = [0u8; 65536];
    let mut total: u64 = 0;
    loop {
        let n = std::io::Read::read(&mut input, &mut buf)
            .map_err(|e| format!(
                "read {} failed: {}", src.display(),
                io_error_named(&e)))?;
        if n == 0 { break; }
        output.write_all(&buf[..n]).map_err(|e| format!(
            "write {} failed: {}", dst.display(),
            io_error_named(&e)))?;
        h.update(&buf[..n]);
        total += n as u64;
    }
    output.sync_all().map_err(|e| format!(
        "sync {} failed: {}", dst.display(),
        io_error_named(&e)))?;
    Ok((total, format!("{:x}", h.finalize())))
}

/// Stage-copy `src` to `dst` and prove it: copy to a tmp
/// sibling, verify size + SHA-256 against the source,
/// then rename into place and verify again. Never
/// touches `dst` until the replacement is proven — the
/// unchecked Copy-Item in the old script could leave a
/// stale backup from a previous update in place and call
/// it this update's rollback.
pub fn stage_copy_verify(src: &Path, dst: &Path)
    -> Result<(u64, String), String>
{
    if let Some(dir) = dst.parent() {
        std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    }
    let tmp = dst.with_extension(format!(
        "stage-tmp-{}", std::process::id()));
    // Retry with backoff: the source is often the running
    // exe (GUI + SYSTEM service images mapped, Defender
    // scanning a fresh install). A transient sharing
    // violation must not abort the update (field
    // 2027-01-01 01:52 EST: "source Homestead.exe
    // unhashable" killed a verified delta update).
    let mut last_err = String::new();
    for attempt in 0..5u32 {
        if attempt > 0 {
            let backoff = 250u64 << (attempt - 1);
            crate::hap::tstat_log(&format!(
                "update: stage-copy {} attempt {} after {backoff}ms backoff (last: {last_err})",
                src.display(), attempt + 1));
            std::thread::sleep(Duration::from_millis(backoff));
        }
        let src_meta = match std::fs::metadata(src) {
            Ok(m) => m,
            Err(e) => {
                last_err = format!(
                    "source {} unreadable: {}",
                    src.display(), io_error_named(&e));
                continue;
            }
        };
        if src_meta.len() == 0 {
            return Err(format!(
                "source {} is empty", src.display()));
        }
        // Hashing the source in place is preferred proof,
        // but NOT required: if it fails (sharing violation
        // on a running image) the streamed copy below
        // hashes the bytes it actually moved, and size
        // equality with the source metadata proves the
        // staged copy. Never abort for unhashable source
        // alone.
        let (src_hash, src_hash_err) =
            match file_sha256_detailed(src) {
                Ok(h) => (Some(h), String::new()),
                Err(e) => (None, e),
            };
        let _ = std::fs::remove_file(&tmp);
        let (copied, copy_hash) =
            match copy_shared_hashing(src, &tmp) {
                Ok(v) => v,
                Err(e) => {
                    last_err = format!(
                        "copy {} -> {} failed: {e} (source hash: {})",
                        src.display(), tmp.display(),
                        if src_hash.is_some() {
                            "ok".to_string()
                        } else { src_hash_err.clone() });
                    continue;
                }
            };
        if copied != src_meta.len() {
            last_err = format!(
                "staged copy size {copied} != source size {} (replaced mid-copy?)",
                src_meta.len());
            continue;
        }
        if let Some(h) = &src_hash {
            if *h != copy_hash {
                last_err =
                    "staged copy hash != source hash".into();
                continue;
            }
        } else {
            crate::hap::tstat_log(&format!(
                "update: source {} unhashable in place ({src_hash_err}); staged copy proven by streamed hash {copy_hash} size={copied} own_pid={} — proceeding, not aborting",
                src.display(), std::process::id()));
        }
        // Land it and re-verify the landed file.
        let _ = std::fs::remove_file(dst);
        if let Err(e) = std::fs::rename(&tmp, dst) {
            last_err = format!(
                "rename into {} failed: {}",
                dst.display(), io_error_named(&e));
            continue;
        }
        let landed_ok = std::fs::metadata(dst)
            .map(|m| m.len() == copied).unwrap_or(false)
            && file_sha256(dst).as_deref()
                == Some(copy_hash.as_str());
        if !landed_ok {
            last_err = format!(
                "landed copy {} failed verification",
                dst.display());
            continue;
        }
        return Ok((copied, copy_hash));
    }
    let _ = std::fs::remove_file(&tmp);
    // Quarantine-suspected: the source existed when we
    // started and is gone/unreadable now. Field
    // 2027-01-01 01:52-01:53 EST (server): Defender
    // quarantined the running Homestead.exe as
    // Trojan:Win32/Bearfoos.B!ml (ML heuristic) during
    // self-update prep — "unhashable" was Defender
    // holding it. Name it, abort safely (nothing was
    // touched: service/previous state intact), and let
    // the caller back off per fingerprint instead of
    // looping reinstalls into quarantine.
    if !src.exists() {
        crate::hap::tstat_log(&format!(
            "update: QUARANTINE-SUSPECTED source {} vanished during staging ({last_err}) — check Windows Security > Protection history (field detection: Trojan:Win32/Bearfoos.B!ml); aborting safely, service/previous state untouched",
            src.display()));
        return Err(format!(
            "quarantine-suspected: source {} vanished during staging ({last_err}) — check Windows Security Protection history, restore/allow Homestead.exe, then update again",
            src.display()));
    }
    Err(format!(
        "stage-copy {} -> {} failed after 5 attempts: {last_err}",
        src.display(), dst.display()))
}

/// Restore `backup` over `exe` without ever leaving no
/// exe: stage-verify beside it, rename the current exe
/// aside, rename the staged copy in, verify; on any
/// failure put the aside copy back.
pub fn restore_backup(backup: &Path, exe: &Path)
    -> Result<(), String>
{
    let staged = exe.with_extension(format!(
        "restore-tmp-{}", std::process::id()));
    stage_copy_verify(backup, &staged)?;
    let aside = exe.with_extension(format!(
        "failed-{}", std::process::id()));
    let _ = std::fs::remove_file(&aside);
    let had_exe = exe.exists();
    if had_exe {
        std::fs::rename(exe, &aside)
            .map_err(|e| format!(
                "could not move current exe aside: {e}"))?;
    }
    match std::fs::rename(&staged, exe) {
        Ok(()) => {
            let ok = std::fs::metadata(exe)
                .map(|m| m.len() > 0).unwrap_or(false)
                && file_sha256(exe) == file_sha256(backup);
            if ok {
                let _ = std::fs::remove_file(&aside);
                Ok(())
            } else {
                let _ = std::fs::remove_file(exe);
                if had_exe {
                    let _ = std::fs::rename(&aside, exe);
                }
                Err("restored exe failed verification; \
                     previous exe put back".into())
            }
        }
        Err(e) => {
            if had_exe && !exe.exists() {
                let _ = std::fs::rename(&aside, exe);
            }
            Err(format!("restore rename failed: {e}"))
        }
    }
}

#[cfg(target_os = "windows")]
pub fn process_alive(pid: u32) -> bool {
    if pid == 0 || pid == std::process::id() {
        return pid == std::process::id();
    }
    use windows_sys::Win32::Foundation::CloseHandle;
    use windows_sys::Win32::System::Threading::{
        GetExitCodeProcess, OpenProcess,
        PROCESS_QUERY_LIMITED_INFORMATION,
    };
    unsafe {
        let h = OpenProcess(
            PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
        if h.is_null() {
            // Access denied also lands here; a SYSTEM pid
            // we cannot open is alive, but helper pids are
            // our own user processes, so null = gone.
            return false;
        }
        let mut code: u32 = 0;
        let ok = GetExitCodeProcess(h, &mut code);
        CloseHandle(h);
        ok != 0 && code == 259 // STILL_ACTIVE
    }
}
#[cfg(not(target_os = "windows"))]
pub fn process_alive(_pid: u32) -> bool { false }

/// Next-launch incomplete-update heal. Called once from
/// App::new (Windows). Returns true when a journal was
/// found incomplete, so the caller knows the service
/// heal that follows is a repair, not a first offer.
#[cfg(target_os = "windows")]
pub fn heal_incomplete_update_at_startup() -> bool {
    let Some(j) = read_journal() else { return false };
    let exe = PathBuf::from(&j.exe_path);
    let backup = PathBuf::from(&j.backup_path);
    let ok_matches = std::fs::read_to_string(&j.ok_marker)
        .map(|c| c.trim().split('|').next()
            .map(|fp| fp == j.fingerprint).unwrap_or(false))
        .unwrap_or(false);
    let decision = heal_decision(
        Some(&j), process_alive(j.helper_pid),
        exe.exists(), backup.exists(), ok_matches,
        now_ms().saturating_sub(j.updated_ms));
    match decision {
        HealDecision::None => false,
        HealDecision::WaitForHelper => {
            crate::hap::tstat_log(&format!(
                "update: pending-update journal present stage={} helper_pid={} still running — helper owns the install, not interfering",
                j.stage, j.helper_pid));
            false
        }
        HealDecision::Complete => {
            crate::hap::tstat_log(&format!(
                "update: pending-update journal complete stage={} — clearing",
                j.stage));
            clear_journal();
            false
        }
        HealDecision::RestoreBackup | HealDecision::HealService => {
            crate::hap::tstat_log(&format!(
                "update: INCOMPLETE UPDATE detected — journal stage={} fingerprint={} service_was_installed={} service_was_running={} exe_exists={} backup_exists={} helper_pid={} manual={}; the helper did not finish (killed/blocked/crashed). Healing: {}",
                j.stage, crate::fingerprint_short(&j.fingerprint),
                j.service_was_installed, j.service_was_running,
                exe.exists(), backup.exists(), j.helper_pid,
                j.manual,
                if decision == HealDecision::RestoreBackup {
                    "restoring verified backup exe, then service/firewall heals"
                } else {
                    "service/firewall heals below; exe left as installed"
                }));
            if decision == HealDecision::RestoreBackup {
                match restore_backup(&backup, &exe) {
                    Ok(()) => crate::hap::tstat_log(
                        "update: backup exe restored and hash-verified"),
                    Err(e) => crate::hap::tstat_log(&format!(
                        "update: backup restore FAILED: {e} — reinstall from the GitHub release")),
                }
            }
            // Post-mortem bundle in Downloads, unthrottled:
            // this is exactly the failure that left a
            // server unreachable for hours with no record.
            let _ = crate::crash::export_diagnostics(
                "incomplete-update", false);
            clear_journal();
            true
        }
    }
}
#[cfg(not(target_os = "windows"))]
pub fn heal_incomplete_update_at_startup() -> bool { false }

// ---- the helper process (--update-helper <journal>) ----

struct Helper {
    j: Journal,
    /// The journal file this helper was launched with.
    /// Stage writes go HERE, not to config_dir(): an
    /// elevated helper under a different admin account
    /// has a different profile, and writing the journal
    /// there would leave the GUI user's journal stale
    /// at stage=elevating with a dead helper pid.
    journal_file: PathBuf,
}

impl Helper {
    fn log(&self, line: &str) {
        let stamp = chrono::Local::now()
            .format("%Y-%m-%dT%H:%M:%S%.3f%:z");
        let full = format!("{stamp} helper: {line}");
        if let Some(dir) = Path::new(&self.j.log_file).parent() {
            let _ = std::fs::create_dir_all(dir);
        }
        if let Ok(mut f) = std::fs::OpenOptions::new()
            .create(true).append(true).open(&self.j.log_file)
        {
            let _ = writeln!(f, "{full}");
            let _ = f.sync_all();
        }
        crate::hap::tstat_log(&format!("update-helper: {line}"));
    }

    /// Persist the stage BEFORE doing the work it names,
    /// so a kill mid-stage still says where it died.
    fn stage(&mut self, stage: &str) {
        self.j.stage = stage.to_string();
        self.j.helper_pid = std::process::id();
        self.j.updated_ms = now_ms();
        if let Err(e) = write_journal_at(&self.journal_file, &self.j) {
            self.log(&format!(
                "WARNING journal write failed stage={stage}: {e}"));
        }
        self.log(&format!("stage={stage}"));
    }

    fn bundle(&self, reason: &str) {
        self.log(&format!(
            "exporting diagnostics bundle to Downloads reason={reason}"));
        let _ = crate::crash::export_diagnostics(reason, false);
    }
}

#[cfg(target_os = "windows")]
fn is_admin() -> bool {
    #[link(name = "shell32")]
    extern "system" { fn IsUserAnAdmin() -> i32; }
    unsafe { IsUserAnAdmin() != 0 }
}

#[cfg(target_os = "windows")]
fn run_capture(program: &str, args: &[String])
    -> (Option<i32>, String)
{
    let mut cmd = std::process::Command::new(program);
    cmd.args(args);
    crate::hide_console(&mut cmd);
    match cmd.output() {
        Ok(out) => (out.status.code(), format!("{}{}",
            String::from_utf8_lossy(&out.stdout),
            String::from_utf8_lossy(&out.stderr))),
        Err(e) => (None, e.to_string()),
    }
}

#[cfg(target_os = "windows")]
fn wait_pid_exit(pid: u32, secs: u64) -> bool {
    for _ in 0..secs * 5 {
        if !process_alive(pid) { return true; }
        std::thread::sleep(Duration::from_millis(200));
    }
    !process_alive(pid)
}

#[cfg(target_os = "windows")]
fn wait_service_state(
    want: crate::service::ServiceState, secs: u64,
) -> bool {
    for _ in 0..secs * 2 {
        if crate::service::service_state() == want {
            return true;
        }
        std::thread::sleep(Duration::from_millis(500));
    }
    crate::service::service_state() == want
}

#[cfg(target_os = "windows")]
fn sensor_listening() -> bool {
    use std::net::TcpStream;
    format!("127.0.0.1:{}", crate::power::SENSOR_PORT)
        .parse::<std::net::SocketAddr>()
        .map(|a| TcpStream::connect_timeout(
            &a, Duration::from_millis(500)).is_ok())
        .unwrap_or(false)
}

#[cfg(target_os = "windows")]
impl Helper {
    fn sc(&self, args: &[&str]) -> (Option<i32>, String) {
        let owned: Vec<String> =
            args.iter().map(|a| a.to_string()).collect();
        let (code, out) = run_capture("sc.exe", &owned);
        self.log(&format!(
            "sc.exe {} exit={code:?}", args.join(" ")));
        (code, out)
    }

    /// Grant signed-in users start/stop (elevated only),
    /// so future updates need no UAC. Best-effort.
    fn grant_service_control(&self) {
        if !is_admin() { return; }
        let (_, out) = self.sc(
            &["sdshow", crate::service::SERVICE_NAME]);
        if let Some(sd) = out.lines()
            .find(|l| l.trim_start().starts_with("D:"))
            .and_then(crate::service::sd_with_user_start_stop)
        {
            let (code, _) = self.sc(
                &["sdset", crate::service::SERVICE_NAME, &sd]);
            self.log(&format!(
                "granted signed-in users service start/stop exit={code:?}"));
        }
    }

    /// Stop the service and prove it stopped. Returns
    /// Err(named) when it cannot be stopped from here —
    /// the caller elevates once or rolls back; it never
    /// proceeds to the installer on a hope.
    fn stop_service(&self) -> Result<(), String> {
        use crate::service::ServiceState as S;
        match crate::service::service_state() {
            S::NotInstalled => {
                self.log("service not installed — nothing to stop");
                Ok(())
            }
            S::Stopped => {
                self.log("service already stopped");
                Ok(())
            }
            _ => {
                self.log("stopping HomesteadService");
                let (code, out) = self.sc(
                    &["stop", crate::service::SERVICE_NAME]);
                if wait_service_state(S::Stopped, 30) {
                    self.log("service stopped (verified)");
                    return Ok(());
                }
                self.log(&format!(
                    "service did not stop (sc stop exit={code:?} {}); state={:?}",
                    out.trim().chars().take(200).collect::<String>(),
                    crate::service::service_state()));
                if !is_admin() {
                    return Err("service-stop-needs-elevation".into());
                }
                // Elevated NOT_STOPPABLE: clear
                // restart-on-failure, terminate the tree,
                // restore failure actions either way.
                let (_, q) = self.sc(
                    &["queryex", crate::service::SERVICE_NAME]);
                let pid = crate::service::parse_queryex_pid(&q);
                self.log(&format!(
                    "hard stop: terminating service pid={pid:?}"));
                let _ = self.sc(&["failure",
                    crate::service::SERVICE_NAME,
                    "reset=", "86400", "actions=", ""]);
                let _ = self.sc(&["failureflag",
                    crate::service::SERVICE_NAME, "0"]);
                if let Some(pid) = pid {
                    let (code, _) = run_capture("taskkill", &[
                        "/F".into(), "/T".into(),
                        "/PID".into(), pid.to_string()]);
                    self.log(&format!(
                        "taskkill service pid={pid} exit={code:?}"));
                }
                let stopped = wait_service_state(S::Stopped, 15);
                let _ = self.sc(&["failure",
                    crate::service::SERVICE_NAME,
                    "reset=", "86400", "actions=",
                    "restart/5000/restart/5000/restart/30000"]);
                let _ = self.sc(&["failureflag",
                    crate::service::SERVICE_NAME, "1"]);
                if stopped {
                    self.log("service hard-stopped (verified), restart-on-failure restored");
                    Ok(())
                } else {
                    Err("service-hard-stop-failed".into())
                }
            }
        }
    }

    /// Build the --install-service config: prefer the
    /// existing ProgramData service.json (token/machine/
    /// outside state survive), else the desktop config.
    /// Token values are never logged.
    fn service_install_config(&self) -> Result<PathBuf, String> {
        let mut cfg: Option<serde_json::Value> = None;
        if let Ok(text) = std::fs::read_to_string(
            crate::service::service_config_path())
        {
            if let Ok(v) = serde_json::from_str::<serde_json::Value>(
                &text)
            {
                if !v["token"].as_str().unwrap_or("").is_empty() {
                    cfg = Some(v);
                    self.log("service reinstall config: existing service.json");
                }
            }
        }
        let cfg = match cfg {
            Some(v) => v,
            None => {
                // The GUI user's config dir is the ok
                // marker's folder — config_dir() here
                // would be an elevated admin's profile.
                let gui_config_dir = Path::new(&self.j.ok_marker)
                    .parent().map(|d| d.to_path_buf())
                    .unwrap_or_else(crate::config_dir);
                let text = std::fs::read_to_string(
                    gui_config_dir.join("config.json"))
                    .map_err(|e| format!(
                        "desktop config unreadable: {e}"))?;
                let desktop: serde_json::Value =
                    serde_json::from_str(&text)
                        .map_err(|e| e.to_string())?;
                let token = desktop["companion_token"]
                    .as_str().unwrap_or("");
                if token.is_empty() {
                    return Err(
                        "no companion token in desktop config".into());
                }
                let paired = gui_config_dir
                    .join("phone.json").exists()
                    || crate::service::service_phone_path().exists();
                self.log(&format!(
                    "service reinstall config: desktop config paired={paired}"));
                crate::service::service_config_json_outside(
                    token, &crate::power::machine_id(), true,
                    crate::outside::Mode::Auto, paired)
            }
        };
        let tmp = std::env::temp_dir().join(format!(
            "homestead-service-{}.json", std::process::id()));
        std::fs::write(&tmp, cfg.to_string())
            .map_err(|e| e.to_string())?;
        Ok(tmp)
    }

    /// Restore the service after the exe swap: start a
    /// stopped one, hard-restart a stale running one,
    /// reinstall a vanished one (one UAC). Verified by
    /// SCM Running + sensor port answering. A named Err
    /// leaves the journal for the next-launch heal.
    fn restore_service(&mut self) -> Result<(), String> {
        use crate::service::ServiceState as S;
        if !self.j.service_was_installed {
            self.log("service was not installed before update — not installing it now");
            return Ok(());
        }
        self.stage("service-restore");
        match crate::service::service_state() {
            S::Running => {
                // Running through the swap = old binary.
                // Restart it onto the installed exe.
                self.log("service still running after install (old binary) — restarting onto new exe");
                if self.stop_service().is_ok()
                    && crate::service::try_start_service()
                    && wait_service_state(S::Running, 20)
                {
                    self.log("service restarted onto new exe");
                } else {
                    self.log("unelevated restart failed — elevating installed exe --hard-restart-service once");
                    match crate::shell_execute_wait(
                        "runas", &self.j.exe_path,
                        "--hard-restart-service")
                    {
                        Ok(0) => self.log(
                            "elevated hard restart exit=0"),
                        Ok(c) => return Err(format!(
                            "service-hard-restart-exit-{c}")),
                        Err(e) => return Err(format!(
                            "service-hard-restart-elevation-failed: {e}")),
                    }
                }
            }
            S::Stopped => {
                self.log("starting HomesteadService");
                if !crate::service::try_start_service()
                    || !wait_service_state(S::Running, 20)
                {
                    self.log("sc start did not verify — elevating installed exe --hard-restart-service once");
                    match crate::shell_execute_wait(
                        "runas", &self.j.exe_path,
                        "--hard-restart-service")
                    {
                        Ok(0) => {}
                        Ok(c) => return Err(format!(
                            "service-start-exit-{c}")),
                        Err(e) => return Err(format!(
                            "service-start-elevation-failed: {e}")),
                    }
                }
            }
            S::NotInstalled => {
                self.log("service NOT INSTALLED after update — reinstalling elevated (one UAC)");
                let cfg = self.service_install_config()?;
                let params = format!(
                    "--install-service \"{}\"", cfg.display());
                let result = crate::shell_execute_wait(
                    "runas", &self.j.exe_path, &params);
                let _ = std::fs::remove_file(&cfg);
                match result {
                    Ok(0) => self.log(
                        "elevated --install-service exit=0"),
                    Ok(c) => return Err(format!(
                        "service-reinstall-exit-{c}")),
                    Err(e) => return Err(format!(
                        "service-reinstall-elevation-failed: {e}")),
                }
            }
            S::Unknown => {
                return Err("service-state-unknown".into());
            }
        }
        if !wait_service_state(S::Running, 20) {
            return Err(format!(
                "service-not-running state={:?}",
                crate::service::service_state()));
        }
        // Prove the new binary answers, not just SCM.
        let mut listening = false;
        for _ in 0..40 {
            if sensor_listening() { listening = true; break; }
            std::thread::sleep(Duration::from_millis(500));
        }
        self.log(&format!(
            "service restored: state=Running sensor_port_{}_listening={listening}",
            crate::power::SENSOR_PORT));
        if listening {
            Ok(())
        } else {
            Err("service-sensor-port-silent".into())
        }
    }

    fn relaunch(&self, exe: &Path) -> Option<std::process::Child> {
        let mut cmd = std::process::Command::new(exe);
        cmd.stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null());
        crate::hide_console(&mut cmd);
        match cmd.spawn() {
            Ok(child) => {
                self.log(&format!(
                    "relaunched {} pid={}",
                    exe.display(), child.id()));
                Some(child)
            }
            Err(e) => {
                self.log(&format!(
                    "relaunch FAILED {}: {e}", exe.display()));
                None
            }
        }
    }

    /// Roll back exe + service and relaunch the previous
    /// build. Best-effort at every step, each logged; the
    /// journal stays (stage=rolled-back) until the
    /// relaunched build's launch heal clears it, and a
    /// bundle lands in Downloads.
    fn rollback(&mut self, reason: &str) -> i32 {
        self.stage("rolling-back");
        self.log(&format!("rolling back: {reason}"));
        let _ = std::fs::write(
            &self.j.rollback_marker, &self.j.fingerprint);
        let backup = PathBuf::from(&self.j.backup_path);
        let exe = PathBuf::from(&self.j.exe_path);
        // Stop the service so the exe swap is not fighting
        // a running image; failure here is logged, the
        // rename-aside restore still works on Windows.
        if let Err(e) = self.stop_service() {
            self.log(&format!(
                "rollback service stop failed ({e}) — restoring exe anyway"));
        }
        if backup.exists() {
            match restore_backup(&backup, &exe) {
                Ok(()) => self.log(
                    "rollback exe restored and hash-verified"),
                Err(e) => self.log(&format!(
                    "rollback exe restore FAILED: {e}")),
            }
        } else {
            self.log("rollback: no backup exe exists — leaving installed exe");
        }
        if let Err(e) = self.restore_service() {
            self.log(&format!(
                "rollback service restore FAILED: {e} — next launch will heal"));
        }
        if exe.exists() {
            let _ = self.relaunch(&exe);
        } else {
            self.log("rollback: exe still missing — manual reinstall required");
        }
        self.stage("rolled-back");
        self.bundle("update-rollback");
        1
    }

    fn run(&mut self) -> i32 {
        let exe = PathBuf::from(&self.j.exe_path);
        let installer = PathBuf::from(&self.j.installer);
        let backup = PathBuf::from(&self.j.backup_path);
        self.log(&format!(
            "start pid={} elevated={} installer={} target={} service_was_installed={} service_was_running={} fingerprint={}",
            std::process::id(), is_admin(),
            installer.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default(),
            exe.display(), self.j.service_was_installed,
            self.j.service_was_running,
            crate::fingerprint_short(&self.j.fingerprint)));
        // 1. Wait for the GUI to quit. Service still
        // running meanwhile: an abort here changes nothing.
        self.stage("waiting-for-gui-exit");
        if !wait_pid_exit(self.j.pid_to_wait, 60) {
            self.log("app did not quit in 60s — aborting, nothing touched");
            self.stage("aborted-gui-did-not-quit");
            self.bundle("update-aborted");
            let _ = self.relaunch(&exe);
            return 1;
        }
        self.log("gui exited");
        // 2. Verify the installer before touching anything.
        self.stage("verifying-installer");
        match std::fs::metadata(&installer) {
            Ok(m) if m.len() > 0 => self.log(&format!(
                "installer present size={} sha256={}",
                m.len(),
                file_sha256(&installer).unwrap_or_default())),
            _ => {
                self.log("installer missing/empty — aborting, nothing touched");
                self.stage("aborted-installer-missing");
                self.bundle("update-aborted");
                let _ = self.relaunch(&exe);
                return 1;
            }
        }
        // 3. Stage + hash-verify the backup BEFORE stopping
        // the service or running the installer. A backup
        // that cannot be verified aborts the update with
        // the old build still installed and serving.
        self.stage("backing-up-exe");
        if exe.exists() {
            match stage_copy_verify(&exe, &backup) {
                Ok((size, hash)) => self.log(&format!(
                    "backup verified size={size} sha256={hash}")),
                Err(e) => {
                    self.log(&format!(
                        "backup FAILED ({e}) — aborting update, old build untouched"));
                    self.stage("aborted-backup-failed");
                    self.bundle("update-aborted");
                    let _ = self.relaunch(&exe);
                    return 1;
                }
            }
        } else {
            self.log("installed exe already missing before update — no backup possible, installer must land");
        }
        // 4. Stop the service (verified). Elevation is the
        // one fallback, by relaunching this helper copy
        // elevated with the same journal.
        self.stage("stopping-service");
        if let Err(e) = self.stop_service() {
            if e == "service-stop-needs-elevation"
                && !self.j.elevated
            {
                self.log("relaunching helper elevated once (UAC)");
                self.j.elevated = true;
                self.stage("elevating");
                let helper_exe = std::env::current_exe()
                    .map(|p| p.display().to_string())
                    .unwrap_or_default();
                let params = format!(
                    "--update-helper \"{}\"",
                    self.journal_file.display());
                match crate::shell_execute_wait(
                    "runas", &helper_exe, &params)
                {
                    Ok(code) => {
                        self.log(&format!(
                            "elevated helper exit={code}"));
                        return code;
                    }
                    Err(e) => {
                        self.log(&format!(
                            "elevation declined/failed: {e} — aborting, old build untouched"));
                        self.stage("aborted-elevation-declined");
                        self.bundle("update-aborted");
                        let _ = self.relaunch(&exe);
                        return 1;
                    }
                }
            }
            self.log(&format!(
                "service stop failed ({e}) — aborting, old build untouched"));
            self.stage("aborted-service-stop-failed");
            self.bundle("update-aborted");
            let _ = self.relaunch(&exe);
            return 1;
        }
        self.grant_service_control();
        // 5. Run the installer silently and verify exit +
        // landed exe. Any failure rolls back.
        self.stage("running-installer");
        let mut args = vec!["/S".to_string()];
        if !self.j.install_dir.contains(' ') {
            args.push(format!("/D={}", self.j.install_dir));
        }
        self.log(&format!(
            "running installer silently args={}", args.join(" ")));
        let mut cmd = std::process::Command::new(&installer);
        cmd.args(&args)
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null());
        crate::hide_console(&mut cmd);
        let installer_exit = match cmd.spawn() {
            Ok(mut child) => {
                self.log(&format!(
                    "installer spawned pid={}", child.id()));
                match child.wait() {
                    Ok(status) => {
                        self.log(&format!(
                            "installer exit={:?}", status.code()));
                        status.code()
                    }
                    Err(e) => {
                        self.log(&format!(
                            "installer wait failed: {e}"));
                        None
                    }
                }
            }
            Err(e) => {
                self.log(&format!("installer spawn FAILED: {e}"));
                None
            }
        };
        self.stage("verifying-new-exe");
        let landed = std::fs::metadata(&exe)
            .map(|m| m.len() > 0).unwrap_or(false);
        if landed {
            self.log(&format!(
                "new exe present size={} sha256={}",
                std::fs::metadata(&exe).map(|m| m.len()).unwrap_or(0),
                file_sha256(&exe).unwrap_or_default()));
        }
        if installer_exit != Some(0) || !landed {
            return self.rollback(&format!(
                "installer exit={installer_exit:?} new_exe_present={landed}"));
        }
        // 6. Restore the service onto the new exe. Failure
        // is named and journaled but does not roll back a
        // landed exe: the GUI relaunch + next-launch heal
        // finish it, and the bundle says exactly what died.
        let service_result = self.restore_service();
        if let Err(e) = &service_result {
            self.log(&format!(
                "service restore FAILED: {e} — keeping new exe, journal kept for next-launch heal"));
            self.stage("service-restore-failed");
            self.bundle("update-service-restore-failed");
        }
        // 7. Relaunch and wait for the healthy marker.
        self.stage("relaunching");
        let _ = std::fs::remove_file(&self.j.ok_marker);
        let Some(mut child) = self.relaunch(&exe) else {
            return self.rollback("relaunch spawn failed");
        };
        self.stage("waiting-healthy-marker");
        let mut healthy = false;
        for _ in 0..360 {
            if Path::new(&self.j.ok_marker).exists() {
                healthy = true;
                break;
            }
            if let Ok(Some(status)) = child.try_wait() {
                self.log(&format!(
                    "relaunched pid exited code={:?}; waiting 60s for healthy marker from a running instance",
                    status.code()));
                for _ in 0..120 {
                    if Path::new(&self.j.ok_marker).exists() {
                        healthy = true;
                        break;
                    }
                    std::thread::sleep(Duration::from_millis(500));
                }
                break;
            }
            std::thread::sleep(Duration::from_millis(500));
        }
        if !healthy {
            self.log("new build not healthy — rolling back");
            let _ = child.kill();
            let _ = child.wait();
            return self.rollback(
                "healthy-first-launch marker never appeared");
        }
        self.log("update installed, relaunched and healthy");
        if service_result.is_ok() {
            self.stage("complete");
            let _ = std::fs::remove_file(&backup);
            let _ = std::fs::remove_file(&self.journal_file);
            let _ = std::fs::remove_file(
                self.journal_file.with_extension("json.tmp"));
            self.log("backup and journal cleared; installer kept cached as delta base");
            0
        } else {
            // Healthy exe, broken service: keep journal +
            // backup so the next launch heals with context.
            self.log("exe healthy but service restore failed — journal and backup kept");
            1
        }
    }
}

/// Entry for `--update-helper <journal.json>`, dispatched
/// from service::main_mode before single-instance/GUI.
#[cfg(target_os = "windows")]
pub fn run_helper(args: &[String]) -> i32 {
    let Some(path) = args.get(2) else {
        eprintln!("usage: HomesteadUpdateHelper.exe --update-helper <journal.json>");
        return 2;
    };
    let Some(journal) = read_journal_at(Path::new(path)) else {
        eprintln!("update helper: journal unreadable: {path}");
        return 2;
    };
    // Diagnostics go to the same persistent log the GUI
    // reads, plus the helper's own update.log per stage.
    let _ = std::fs::create_dir_all(crate::config_dir());
    crate::hap::set_diag_file(
        crate::config_dir().join("diagnostics.log"));
    let mut helper = Helper {
        j: journal,
        journal_file: PathBuf::from(path),
    };
    // Trap: a panic mid-install must still attempt the
    // rollback instead of dying with the service stopped
    // and no exe — the old script's exact failure shape.
    let result = std::panic::catch_unwind(
        std::panic::AssertUnwindSafe(|| helper.run()));
    match result {
        Ok(code) => code,
        Err(_) => {
            helper.log("helper PANICKED — attempting rollback");
            helper.rollback("helper panic")
        }
    }
}
#[cfg(not(target_os = "windows"))]
pub fn run_helper(_args: &[String]) -> i32 { 2 }

#[cfg(test)]
mod tests {
    use super::*;

    fn journal(stage: &str) -> Journal {
        Journal {
            fingerprint: "fp".into(),
            installer: "i".into(),
            exe_path: "e".into(),
            install_dir: "d".into(),
            backup_path: "b".into(),
            log_file: "l".into(),
            ok_marker: "ok".into(),
            rollback_marker: "rb".into(),
            service_was_installed: true,
            service_was_running: true,
            pid_to_wait: 1,
            helper_pid: 2,
            stage: stage.into(),
            started_ms: 0,
            updated_ms: 0,
            elevated: false,
            manual: false,
        }
    }

    #[test]
    fn heal_decision_covers_killed_helper() {
        // No journal: nothing to heal.
        assert_eq!(heal_decision(None, false, true, true, false, 0),
                   HealDecision::None);
        // Helper alive (relaunched us, waiting healthy):
        // never fight it.
        assert_eq!(heal_decision(
            Some(&journal("waiting-healthy-marker")),
            true, true, true, false, 0), HealDecision::WaitForHelper);
        // Complete stage or matching ok marker: clear.
        assert_eq!(heal_decision(
            Some(&journal("complete")), false, true, true, false, 0),
            HealDecision::Complete);
        assert_eq!(heal_decision(
            Some(&journal("running-installer")),
            false, true, true, true, 0), HealDecision::Complete);
        // Killed helper, exe gone, backup present: restore.
        assert_eq!(heal_decision(
            Some(&journal("running-installer")),
            false, false, true, false, 0),
            HealDecision::RestoreBackup);
        // Killed helper, exe present: service heal.
        assert_eq!(heal_decision(
            Some(&journal("stopping-service")),
            false, true, true, false, 0), HealDecision::HealService);
        // Manual installer journal: no helper to wait for.
        let mut manual = journal("manual-installer");
        manual.manual = true;
        assert_eq!(heal_decision(
            Some(&manual), true, true, false, false, 0),
            HealDecision::HealService);
        // Recycled helper pid + stale journal: heal anyway.
        assert_eq!(heal_decision(
            Some(&journal("running-installer")),
            true, true, true, false, 31 * 60 * 1000),
            HealDecision::HealService);
    }

    #[test]
    fn stage_copy_verify_and_restore_round_trip() {
        let dir = std::env::temp_dir().join(format!(
            "homestead-helper-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let exe = dir.join("Homestead.exe");
        let backup = dir.join("Homestead.exe.update-backup");
        std::fs::write(&exe, b"old-build-bytes").unwrap();
        let (size, hash) = stage_copy_verify(&exe, &backup).unwrap();
        assert_eq!(size, 15);
        assert_eq!(hash, file_sha256(&exe).unwrap());
        assert_eq!(std::fs::read(&backup).unwrap(),
                   b"old-build-bytes");
        // New build lands, then rollback restores the old.
        std::fs::write(&exe, b"new-build-bytes!").unwrap();
        restore_backup(&backup, &exe).unwrap();
        assert_eq!(std::fs::read(&exe).unwrap(),
                   b"old-build-bytes");
        // Restore with exe missing entirely (the field
        // failure: nothing left installed).
        std::fs::remove_file(&exe).unwrap();
        restore_backup(&backup, &exe).unwrap();
        assert_eq!(std::fs::read(&exe).unwrap(),
                   b"old-build-bytes");
        // Empty source is refused, dst untouched.
        let empty = dir.join("empty.exe");
        std::fs::write(&empty, b"").unwrap();
        assert!(stage_copy_verify(&empty, &backup).is_err());
        assert_eq!(std::fs::read(&backup).unwrap(),
                   b"old-build-bytes");
        // Detailed hash names its failure instead of
        // swallowing it (field 2027-01-01 unhashable).
        let missing = dir.join("nope.exe");
        let err = file_sha256_detailed(&missing).unwrap_err();
        assert!(err.contains("open"), "{err}");
        assert_eq!(file_sha256(&missing), None);
        // Streamed copy hashes the bytes it moved.
        let streamed = dir.join("streamed.exe");
        let (n, h) = copy_shared_hashing(&exe, &streamed)
            .unwrap();
        assert_eq!(n, 15);
        assert_eq!(h, file_sha256(&exe).unwrap());
        // Journal round-trips through disk.
        let jpath = dir.join("pending-update.json");
        write_journal_at(&jpath, &journal("running-installer"))
            .unwrap();
        let back = read_journal_at(&jpath).unwrap();
        assert_eq!(back.stage, "running-installer");
        assert!(back.service_was_running);
        let _ = std::fs::remove_dir_all(&dir);
    }
}
