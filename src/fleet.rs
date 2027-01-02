//! Fleet log broker + Launching Reality bridge (v2.11.0).
//!
//! Companion asks a paired computer for another app's log by
//! slug only — `GET /power/logs?app=<slug>&lines=N`, plus
//! `?catalog=1` for metadata. The slug is resolved through the
//! fixed registry below; no request value ever becomes a path
//! component, so traversal is impossible by construction.
//! Unknown slug = 400, known slug with no log file =
//! 404 `app_log_not_found` (distinct from an old desktop,
//! which has no such endpoint at all). Catalog entries carry
//! metadata only, never absolute/user filesystem paths; a
//! log's source is the candidate-relative label below.
//!
//! Launching Reality (LR) contract, shared with the LR app:
//! state at `Launching Reality/state.json` (schema 1) —
//! `~/Library/Application Support` on macOS, `<Documents>`
//! on Windows — commands written atomically to
//! `commands/<id>.json`, results read from
//! `results/<id>.json`. Actions are an allowlist; there is
//! no arbitrary-shell path anywhere in this module. Relay
//! never carries logs/LR (see outside::relay_allowed).
//! On macOS Documents is TCC-protected and Homestead
//! never touches it at all: no stat/read/write/scan of
//! ~/Documents for LR, Mastering Reality, Leveling
//! Reality, or any other fleet app, and no pre-migration
//! fallback. Application Support is the only macOS home
//! for fleet state/logs; a legacy Documents location is
//! logged by name/purpose only (pure string logic) and
//! never probed.
//!
//! Serving process matters for profile resolution: the GUI
//! reads its own profile; the SYSTEM service scans
//! `C:\Users\*` and takes the newest file by mtime, the same
//! approach gui_diag_tail already uses for Homestead's own
//! GUI log.

use serde_json::{json, Value};
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::time::SystemTime;

/// One registry entry. `kind` decides where the log lives;
/// the concrete relative paths are fixed strings below.
pub struct FleetApp {
    pub slug: &'static str,
    pub label: &'static str,
    /// Launching Reality state.json id: the GitHub repo
    /// name ("LaunchingReality", "PhotoCraftExpress"),
    /// NOT the slug. Matching slug-to-id directly was the
    /// 2026-12-28 field bug: patch/updated/latest were
    /// unknown on every tile whose repo name differs.
    pub lr_id: &'static str,
    /// "homestead" | "roaming" | "documents" | "scan" |
    /// "phone_web_only"
    pub kind: &'static str,
}

pub const FLEET_APPS: &[FleetApp] = &[
    FleetApp { slug: "homestead", label: "Homestead", lr_id: "Homestead", kind: "homestead" },
    FleetApp { slug: "picket", label: "Picket", lr_id: "Picket", kind: "roaming" },
    FleetApp { slug: "launching-reality", label: "Launching Reality", lr_id: "LaunchingReality", kind: "documents" },
    FleetApp { slug: "utilitycloset", label: "Utility Closet", lr_id: "UtilityCloset", kind: "roaming" },
    FleetApp { slug: "masteringreality", label: "Mastering Reality", lr_id: "MasteringReality", kind: "documents" },
    FleetApp { slug: "papertrail", label: "PaperTrail", lr_id: "PaperTrail", kind: "scan" },
    FleetApp { slug: "filenamerai", label: "File Namer AI", lr_id: "FileNamerAI", kind: "scan" },
    FleetApp { slug: "levelingreality", label: "Leveling Reality", lr_id: "LevelingReality", kind: "scan" },
    FleetApp { slug: "photocraft", label: "PhotoCraft", lr_id: "PhotoCraftExpress", kind: "phone_web_only" },
    FleetApp { slug: "toolbox", label: "Toolbox", lr_id: "Toolbox", kind: "phone_web_only" },
    FleetApp { slug: "lumpiacraft", label: "Lumpiacraft", lr_id: "Lumpiacraft", kind: "phone_web_only" },
    // Companion itself: LR catalogs the companion-v* track
    // as HomesteadCompanion, so the phone tile gets a real
    // catalog latest instead of Unknown (2026-12-30).
    FleetApp { slug: "companion", label: "Homestead Companion", lr_id: "HomesteadCompanion", kind: "phone_web_only" },
];

pub fn fleet_app(slug: &str) -> Option<&'static FleetApp> {
    FLEET_APPS.iter().find(|a| a.slug == slug)
}

/// LR remote actions Companion may ask for. Anything else is
/// refused before a command file is ever written.
pub const LR_ACTIONS: &[&str] = &[
    "refresh", "update", "force", "install", "uninstall",
    "open", "close", "update-all", "rollback",
    // Desktop parity: reinstall/patch, Check for updates,
    // Automatic updates / Always force update toggles.
    "reinstall", "check-updates",
    "auto-update-on", "auto-update-off",
    "always-force-on", "always-force-off",
];

/// Actions that destroy or force-replace an install: the
/// request must carry an explicit confirm flag (Companion
/// shows a confirmation dialog naming the app first).
pub fn lr_action_needs_confirm(action: &str) -> bool {
    matches!(action, "uninstall" | "force" | "rollback"
             | "reinstall" | "close" | "always-force-on")
}

/// Server-side platform gate: install-class actions on
/// an app with no build for this computer (Picket on a
/// Mac) are refused at the broker with LR's reason,
/// even if a client still shows Install. Read-only /
/// catalog actions (check-updates, refresh) pass —
/// including a targeted check-updates naming a phone
/// app (toolbox/photocraft/companion), which is exactly
/// how Companion asks LR to re-verify that repo.
/// Unknown verdict (old LR) passes — LR re-checks.
pub fn platform_reject(action: &str, app: &str,
                       lr: &Value) -> Option<String> {
    if !matches!(action, "install" | "update" | "force"
        | "reinstall" | "open" | "close" | "uninstall"
        | "rollback" | "auto-update-on"
        | "auto-update-off") {
        return None;
    }
    let entry = fleet_app(app)
        .and_then(|fa| lr_entry(fa, lr))
        .or_else(|| lr["apps"].as_array().and_then(|apps| {
            apps.iter().find(|a| {
                a["id"].as_str() == Some(app) }) }))?;
    if entry["platform_supported"].as_bool() == Some(false) {
        return Some(clean_str_n(
            &entry["platform_reason"], 120)
            .unwrap_or_else(|| {
                "no build for this computer".into() }));
    }
    None
}

/// A user profile's roots. Documents has several candidates
/// (known folder, plain Documents, OneDrive\Documents).
#[derive(Clone, Debug)]
pub struct ProfileRoot {
    pub roaming: PathBuf,
    pub local: PathBuf,
    pub documents: Vec<PathBuf>,
}

/// Profiles to search: own profile for the GUI, every
/// `C:\Users\*` profile for the SYSTEM service.
pub fn profile_roots(service: bool) -> Vec<ProfileRoot> {
    if service {
        #[cfg(target_os = "windows")]
        {
            let mut roots = Vec::new();
            if let Ok(users) = std::fs::read_dir(r"C:\Users") {
                for user in users.flatten() {
                    let name = user.file_name()
                        .to_string_lossy().to_lowercase();
                    if matches!(name.as_str(),
                        "public" | "default" | "default user"
                        | "all users") {
                        continue;
                    }
                    let p = user.path();
                    roots.push(ProfileRoot {
                        roaming: p.join("AppData").join("Roaming"),
                        local: p.join("AppData").join("Local"),
                        documents: vec![
                            p.join("Documents"),
                            p.join("OneDrive").join("Documents"),
                            p.join("OneDrive - Personal")
                                .join("Documents"),
                        ],
                    });
                }
            }
            // Known-folder redirection: LR resolves Documents
            // via SHGetKnownFolderPath, which can point at
            // another drive / OneDrive folder that a plain
            // C:\Users\*\Documents scan never sees — the
            // SYSTEM service then reported lr_not_found while
            // LR was installed and publishing state
            // (2026-12-30). Each loaded user hive's User Shell
            // Folders values are authoritative; merge them in.
            for reg_root in registry_profile_roots() {
                match roots.iter_mut().find(|r|
                    r.roaming == reg_root.roaming) {
                    Some(existing) => {
                        for d in reg_root.documents {
                            if !existing.documents.contains(&d) {
                                existing.documents.push(d);
                            }
                        }
                    }
                    None => roots.push(reg_root),
                }
            }
            if !roots.is_empty() { return roots; }
        }
    }
    own_profile_roots()
}

fn own_profile_roots() -> Vec<ProfileRoot> {
    own_profile_roots_for(cfg!(target_os = "macos"))
}

/// Pure string check: does this path sit in a Documents
/// folder? Never touches the filesystem.
pub fn is_documents_path(path: &Path) -> bool {
    path.components().any(|c| c.as_os_str() == "Documents")
}

/// Log the legacy-Documents decision once per process,
/// by name and purpose only. Pure string logic: the
/// legacy path is never statted/read/written/scanned.
/// Sanitized path class for diagnostics: never a username
/// or absolute path, just which well-known folder a path
/// sits in. Pure string logic.
pub fn path_class(path: &Path) -> &'static str {
    let has = |n: &str| path.components()
        .any(|c| c.as_os_str() == n);
    if has("Documents") { "documents" }
    else if has("Application Support") { "application-support" }
    else if has("Downloads") { "downloads" }
    else if has("Desktop") { "desktop" }
    else if has("Applications") { "applications" }
    else if has("AppData") { "appdata" }
    else { "other" }
}

/// Central macOS guard: a Documents path is refused by
/// pure string logic before any stat/read, wherever it
/// came from (candidate table, LR state, env override,
/// stale shape). The Dec 30 2026 removal covered the
/// candidate constructors; this closes every consumer,
/// so no future path source can reintroduce the TCC
/// prompt (field 2027-01-01: prompt returned after an
/// update; ad-hoc signing resets TCC identity per build,
/// so any stray touch re-prompts).
pub fn macos_documents_refused(path: &Path, purpose: &str)
    -> bool {
    macos_documents_refused_for(
        path, purpose, cfg!(target_os = "macos"))
}

/// Only the real TCC folder counts: ~/Documents (or
/// /Users/<name>/Documents). A folder merely named
/// Documents elsewhere (tests, another volume) is not
/// TCC-protected and must keep working. Pure.
pub fn is_home_documents_path(path: &Path) -> bool {
    let parts: Vec<&std::ffi::OsStr> = path.components()
        .map(|c| c.as_os_str()).collect();
    if parts.windows(3).any(|w| w[0] == "Users"
        && w[2] == "Documents") {
        return true;
    }
    if let Some(home) = std::env::var_os("HOME") {
        let docs = PathBuf::from(home).join("Documents");
        return path.starts_with(&docs);
    }
    false
}

fn macos_documents_refused_for(path: &Path, purpose: &str,
                               is_macos: bool) -> bool {
    if is_macos && is_home_documents_path(path) {
        log_legacy_documents_skipped(purpose);
        return true;
    }
    false
}

fn log_legacy_documents_skipped(purpose: &str) {
    use std::sync::Once;
    static ONCE: Once = Once::new();
    ONCE.call_once(|| {
        crate::hap::tstat_log(&format!(
            "fleet: macOS legacy path ~/Documents skipped for {purpose}: TCC-protected, never statted/read/written/scanned; ~/Library/Application Support is used instead"));
    });
}

fn own_profile_roots_for(is_macos: bool) -> Vec<ProfileRoot> {
    let roaming = std::env::var_os("APPDATA")
        .map(PathBuf::from)
        .or_else(dirs::config_dir)
        .unwrap_or_default();
    // macOS: Documents candidates are not even
    // constructed. Every downstream consumer (LR base,
    // fleet log candidates, presence) then has no
    // Documents path it could stat, so no TCC prompt
    // can come from a fleet scan (2026-12-30: the
    // Mastering/Leveling log candidates under Documents
    // prompted even after LR itself had moved).
    let mut documents: Vec<PathBuf> = Vec::new();
    if is_macos {
        log_legacy_documents_skipped(
            "fleet/LR state and app-log discovery");
    } else {
        if let Some(d) = dirs::document_dir() {
            documents.push(d);
        }
        if let Some(home) = std::env::var_os("USERPROFILE")
            .map(PathBuf::from).or_else(dirs::home_dir) {
            documents.push(home.join("Documents"));
            documents.push(home.join("OneDrive")
                .join("Documents"));
        }
        documents.dedup();
    }
    let local = std::env::var_os("LOCALAPPDATA")
        .map(PathBuf::from)
        .or_else(dirs::data_local_dir)
        .unwrap_or_default();
    vec![ProfileRoot { roaming, local, documents }]
}

/// Expand `%VAR%` segments in a registry shell-folder value.
/// Only USERPROFILE is substituted (from ProfileList); other
/// variables are left as-is and simply won't match a folder.
pub fn expand_profile_vars(value: &str, profile: &Path) -> PathBuf {
    let replaced = value
        .replace("%USERPROFILE%", &profile.to_string_lossy())
        .replace("%userprofile%", &profile.to_string_lossy());
    PathBuf::from(replaced)
}

#[cfg(target_os = "windows")]
fn reg_subkeys(root: windows_sys::Win32::System::Registry::HKEY,
               subkey: &str) -> Vec<String> {
    use windows_sys::Win32::System::Registry::*;
    let sub: Vec<u16> = subkey.encode_utf16().chain([0]).collect();
    let mut key: HKEY = std::ptr::null_mut();
    if unsafe {
        RegOpenKeyExW(root, sub.as_ptr(), 0, KEY_READ, &mut key)
    } != 0 { return Vec::new(); }
    let mut names = Vec::new();
    for i in 0..512u32 {
        let mut buf = vec![0u16; 256];
        let mut len = buf.len() as u32;
        let rc = unsafe {
            RegEnumKeyExW(key, i, buf.as_mut_ptr(), &mut len,
                std::ptr::null_mut(), std::ptr::null_mut(),
                std::ptr::null_mut(), std::ptr::null_mut())
        };
        if rc != 0 { break; }
        names.push(String::from_utf16_lossy(
            &buf[..(len as usize).min(buf.len())]));
    }
    unsafe { RegCloseKey(key) };
    names
}

#[cfg(target_os = "windows")]
fn reg_string(root: windows_sys::Win32::System::Registry::HKEY,
              subkey: &str, name: &str) -> Option<String> {
    use windows_sys::Win32::System::Registry::*;
    let sub: Vec<u16> = subkey.encode_utf16().chain([0]).collect();
    let mut key: HKEY = std::ptr::null_mut();
    if unsafe {
        RegOpenKeyExW(root, sub.as_ptr(), 0, KEY_READ, &mut key)
    } != 0 { return None; }
    let wname: Vec<u16> = name.encode_utf16().chain([0]).collect();
    let mut buf = vec![0u16; 1024];
    let mut len = (buf.len() * 2) as u32;
    let rc = unsafe {
        RegQueryValueExW(key, wname.as_ptr(), std::ptr::null(),
            std::ptr::null_mut(),
            buf.as_mut_ptr() as *mut u8, &mut len)
    };
    unsafe { RegCloseKey(key) };
    if rc != 0 { return None; }
    let units = (len as usize / 2).min(buf.len());
    let s = String::from_utf16_lossy(&buf[..units]);
    let s = s.trim_end_matches('\0').trim().to_string();
    (!s.is_empty()).then_some(s)
}

/// Profile roots from the registry (service only): every
/// loaded user hive's real Documents/AppData locations,
/// including redirected known folders. Paths are never
/// logged — only the count, by the caller if needed.
#[cfg(target_os = "windows")]
fn registry_profile_roots() -> Vec<ProfileRoot> {
    use windows_sys::Win32::System::Registry::{
        HKEY_LOCAL_MACHINE, HKEY_USERS};
    const SHELL: &str = r"Software\Microsoft\Windows\CurrentVersion\Explorer\User Shell Folders";
    const PROFILE_LIST: &str =
        r"SOFTWARE\Microsoft\Windows NT\CurrentVersion\ProfileList";
    let mut roots = Vec::new();
    for sid in reg_subkeys(HKEY_USERS, "") {
        // Real user SIDs only; skip _Classes hives and
        // well-known service accounts.
        if !sid.starts_with("S-1-5-21-") { continue; }
        let profile = reg_string(HKEY_LOCAL_MACHINE,
            &format!(r"{PROFILE_LIST}\{sid}"), "ProfileImagePath")
            .map(|p| expand_profile_vars(&p, Path::new(r"C:\")))
            .unwrap_or_default();
        let shell = format!(r"{sid}\{SHELL}");
        let read = |name: &str| reg_string(HKEY_USERS, &shell, name)
            .map(|v| expand_profile_vars(&v, &profile));
        let Some(documents) = read("Personal") else { continue };
        let roaming = read("AppData").unwrap_or_else(||
            profile.join("AppData").join("Roaming"));
        let local = read("Local AppData").unwrap_or_else(||
            profile.join("AppData").join("Local"));
        roots.push(ProfileRoot {
            roaming, local, documents: vec![documents] });
    }
    roots
}

#[cfg(not(target_os = "windows"))]
fn registry_profile_roots() -> Vec<ProfileRoot> { Vec::new() }

/// LR's macOS base under one profile: root.roaming is
/// ~/Library/Application Support on Mac, so this is
/// ~/Library/Application Support/Launching Reality.
fn lr_app_support_base(root: &ProfileRoot) -> PathBuf {
    root.roaming.join("Launching Reality")
}

/// Fixed candidate paths for one app under one profile.
/// Every component is a literal from this table.
fn candidate_paths(app: &FleetApp, root: &ProfileRoot) -> Vec<PathBuf> {
    candidate_paths_for(app, root, cfg!(target_os = "macos"))
}

fn candidate_paths_for(app: &FleetApp, root: &ProfileRoot,
                       is_macos: bool) -> Vec<PathBuf> {
    // Belt and braces: on macOS a Documents candidate
    // is never constructed, even if a caller handed us
    // a root that still lists one (tests, stale shape).
    let docs = |rel: &[&str]| -> Vec<PathBuf> {
        if is_macos { return Vec::new(); }
        root.documents.iter().map(|d| {
            let mut p = d.clone();
            for c in rel { p.push(c); }
            p
        }).collect()
    };
    match app.slug {
        // Homestead's own GUI diagnostics file:
        // config dir/diagnostics.log (Roaming on Windows,
        // Application Support on Mac — root.roaming is
        // both). Without a candidate the catalog/bundle
        // could only print log_source/mtime unknown for
        // Homestead itself (field 2026-12-31).
        "homestead" => vec![root.roaming.join("Homestead")
            .join("diagnostics.log")],
        "picket" => vec![root.roaming.join("Picket")
            .join("diagnostics.log")],
        "utilitycloset" => vec![root.roaming.join("UtilityCloset")
            .join("utilitycloset.log")],
        "launching-reality" if is_macos => {
            // Application Support only, unconditionally:
            // no state/log probe decides a fallback, and
            // Documents is never statted (that stat is
            // what raises the TCC prompt).
            vec![lr_app_support_base(root)
                .join("launching-reality.log")]
        }
        "launching-reality" => docs(&["Launching Reality",
            "launching-reality.log"]),
        // Mastering Reality's macOS log lives in
        // Application Support with its presets; the
        // old Documents candidate here was statted on
        // every Apps pull/refresh and prompted.
        "masteringreality" if is_macos => {
            vec![root.roaming.join("Mastering Reality")
                .join("mastering-reality.log")]
        }
        "masteringreality" => docs(&["Mastering Reality",
            "mastering-reality.log"]),
        // Flutter on macOS writes under Application
        // Support/<bundle-id>Flutter (com.example.
        // papertrailFlutter), NOT the Windows Roaming
        // com.example/papertrail_flutter layout. The
        // Windows shape stays as the legacy second
        // candidate on Mac so an old copy still shows
        // (named stale by its header) instead of
        // vanishing — but it never outranks the real
        // Mac location (see find_app_log priority).
        "papertrail" if is_macos => vec![
            root.roaming.join("com.example.papertrailFlutter")
                .join("papertrail_diagnostics.log"),
            root.roaming.join("com.example")
                .join("papertrail_flutter")
                .join("papertrail_diagnostics.log")],
        "papertrail" => vec![root.roaming.join("com.example")
            .join("papertrail_flutter")
            .join("papertrail_diagnostics.log")],
        "filenamerai" if is_macos => vec![
            root.roaming.join("com.example.filenamerFlutter")
                .join("filenamer_diagnostics.log"),
            root.roaming.join("com.example")
                .join("filenamer_flutter")
                .join("filenamer_diagnostics.log")],
        "filenamerai" => vec![root.roaming.join("com.example")
            .join("filenamer_flutter")
            .join("filenamer_diagnostics.log")],
        "levelingreality" if is_macos => {
            // Application Support only on macOS (roaming
            // is ~/Library/Application Support there).
            vec![root.roaming.join("Leveling Reality")
                .join("leveling-reality.log")]
        }
        "levelingreality" => {
            let mut v = docs(&["Leveling Reality",
                "leveling-reality.log"]);
            v.push(root.roaming.join("Leveling Reality")
                .join("leveling-reality.log"));
            v
        }
        _ => Vec::new(),
    }
}

/// Scan filename for the "scan" apps: Roaming\*\name (and
/// one level deeper for the Flutter-style layouts).
fn scan_filename(slug: &str) -> Option<&'static str> {
    match slug {
        "papertrail" => Some("papertrail_diagnostics.log"),
        "filenamerai" => Some("filenamer_diagnostics.log"),
        "levelingreality" => Some("leveling-reality.log"),
        _ => None,
    }
}

fn mtime(path: &Path) -> Option<SystemTime> {
    if macos_documents_refused(path, "fleet log candidate stat") {
        return None;
    }
    std::fs::metadata(path).ok()
        .filter(|m| m.is_file())
        .and_then(|m| m.modified().ok())
}

/// Candidate-relative source label for a found log
/// (pure): components after "Application Support" on
/// Mac, else the last two components. Never carries
/// a username or an absolute path, so it is safe in
/// catalog metadata, log headers, and diagnostics.
pub fn log_source_label(path: &Path) -> String {
    let parts: Vec<String> = path.components()
        .map(|c| c.as_os_str().to_string_lossy()
            .into_owned())
        .filter(|c| !c.is_empty() && c != "/")
        .collect();
    if let Some(i) = parts.iter()
        .rposition(|c| c == "Application Support") {
        if i + 1 < parts.len() {
            return parts[i + 1..].join("/");
        }
    }
    let start = parts.len().saturating_sub(2);
    parts[start..].join("/")
}

/// Log age in seconds from its mtime epoch (pure).
pub fn log_age_secs(mtime_epoch: Option<u64>,
                    now: u64) -> Option<u64> {
    mtime_epoch.map(|mt| now.saturating_sub(mt))
}

/// A log not written in 24 h is stale for header/
/// catalog purposes: the app may simply not have
/// run, or the file may be a legacy copy — either
/// way the reader is warned instead of trusting it
/// as current. Pure.
pub const LOG_STALE_SECS: u64 = 24 * 3600;
pub fn log_is_stale(mtime_epoch: Option<u64>,
                    now: u64) -> bool {
    log_age_secs(mtime_epoch, now)
        .map(|age| age > LOG_STALE_SECS)
        .unwrap_or(false)
}

fn epoch_of(t: SystemTime) -> Option<u64> {
    t.duration_since(SystemTime::UNIX_EPOCH).ok()
        .map(|d| d.as_secs())
}

fn now_epoch() -> u64 {
    epoch_of(SystemTime::now()).unwrap_or(0)
}

/// Newest existing file among fixed candidates across all
/// profiles (service: newest mtime wins across users).
pub fn find_app_log(app: &FleetApp, roots: &[ProfileRoot])
    -> Option<PathBuf> {
    find_app_log_for(app, roots, cfg!(target_os = "macos"))
}

fn find_app_log_for(app: &FleetApp, roots: &[ProfileRoot],
                    is_macos: bool) -> Option<PathBuf> {
    let mut best: Option<(SystemTime, PathBuf)> = None;
    let mut consider = |path: PathBuf| {
        if let Some(t) = mtime(&path) {
            if best.as_ref().map(|(bt, _)| t > *bt)
                .unwrap_or(true) {
                best = Some((t, path));
            }
        }
    };
    // PaperTrail/File Namer AI: candidate order is
    // priority, not a newest-mtime contest. A legacy
    // copy touched after the real Mac log (or a scan
    // hit in a stale vendor folder) must not shadow
    // the primary location; legacy/scan are fallback
    // only when the primary does not exist.
    if matches!(app.slug, "papertrail" | "filenamerai") {
        let tiers = roots.iter()
            .map(|r| candidate_paths_for(app, r, is_macos).len())
            .max().unwrap_or(0);
        for tier in 0..tiers {
            let mut tier_best: Option<(SystemTime, PathBuf)> =
                None;
            for root in roots {
                if let Some(path) =
                    candidate_paths_for(app, root, is_macos)
                        .into_iter().nth(tier) {
                    if let Some(t) = mtime(&path) {
                        if tier_best.as_ref()
                            .map(|(bt, _)| t > *bt)
                            .unwrap_or(true) {
                            tier_best = Some((t, path));
                        }
                    }
                }
            }
            if let Some((_, path)) = tier_best {
                return Some(path);
            }
        }
        // No fixed candidate: fall through to the scan.
    } else {
        for root in roots {
            for path in candidate_paths_for(
                app, root, is_macos) {
                consider(path);
            }
        }
    }
    for root in roots {
        if let Some(name) = scan_filename(app.slug) {
            // Roaming\*\name and Roaming\*\*\name. Directory
            // names come from the filesystem, never from the
            // request; the filename is a fixed literal.
            if let Ok(dirs) = std::fs::read_dir(&root.roaming) {
                for dir in dirs.flatten() {
                    if !dir.path().is_dir() { continue; }
                    consider(dir.path().join(name));
                    if let Ok(sub) = std::fs::read_dir(dir.path()) {
                        for s in sub.flatten() {
                            if s.path().is_dir() {
                                consider(s.path().join(name));
                            }
                        }
                    }
                }
            }
        }
    }
    best.map(|(_, p)| p)
}

/// Bounded tail read: at most `max_bytes` from the end of
/// the file, lossy UTF-8, partial first line dropped when
/// the read started mid-file.
pub fn read_tail(path: &Path, max_bytes: u64) -> Option<String> {
    if macos_documents_refused(path, "fleet log read") {
        return None;
    }
    let mut f = std::fs::File::open(path).ok()?;
    let len = f.metadata().ok()?.len();
    let start = len.saturating_sub(max_bytes);
    f.seek(SeekFrom::Start(start)).ok()?;
    let mut buf = Vec::new();
    f.take(max_bytes).read_to_end(&mut buf).ok()?;
    let text = String::from_utf8_lossy(&buf).into_owned();
    if start > 0 {
        match text.find('\n') {
            Some(i) => Some(text[i + 1..].to_string()),
            None => Some(String::new()),
        }
    } else {
        Some(text)
    }
}

const TAIL_BYTES: u64 = 512 * 1024;
const CRASH_SCAN_BYTES: u64 = 64 * 1024;

/// Crash badge heuristic (pure): the last lines of the log
/// tail mention a panic/crash. Only the final 20 lines
/// count — an old crash followed by a clean run is not a
/// badge. Returns the sanitized hint line.
pub fn crash_hint(tail: &str) -> Option<String> {
    const MARKERS: &[&str] = &[
        "panic", "panicked", "crash", "fatal error",
        "unhandled exception", "segfault",
        "access violation", "stack overflow",
    ];
    let lines: Vec<&str> = tail.lines()
        .filter(|l| !l.trim().is_empty()).collect();
    let start = lines.len().saturating_sub(20);
    for line in &lines[start..] {
        let low = line.to_lowercase();
        // Mentions of crash handling are not crashes.
        if low.contains("crash report")
            || low.contains("no crash")
            || low.contains("crash log") {
            continue;
        }
        if MARKERS.iter().any(|m| low.contains(m)) {
            return Some(crate::hap::sanitize_log_line(line)
                .chars().take(200).collect());
        }
    }
    None
}

/// Crash badge only for a recently-written log: an old
/// error in the tail of a rarely-run app (Mastering
/// Reality, field 2026-12-30) is history, not a current
/// crash. 24 h window on log mtime. Pure.
pub fn crash_hint_fresh(tail: &str, log_mtime: Option<u64>,
                        now: u64) -> Option<String> {
    let mt = log_mtime?;
    if now.saturating_sub(mt) > 24 * 3600 {
        return None;
    }
    crash_hint(tail)
}

// ---- Launching Reality state ----

/// LR base dir candidates across profiles, newest
/// state.json first. Windows: Documents\Launching
/// Reality. macOS: ~/Library/Application Support/
/// Launching Reality only — there is no Documents
/// fallback, pre-migration or otherwise, so a Mac
/// never stats Documents for LR (no TCC prompt).
fn lr_base_dirs_for(roots: &[ProfileRoot], is_macos: bool)
    -> Vec<PathBuf> {
    // A dir WITH state.json always outranks a merely
    // existing (possibly empty/stale) dir from another
    // profile or an old Documents location: ranking by dir
    // mtime alone let an empty newer folder shadow the
    // real, publishing one (2026-12-30 lr_not_found).
    // Rank breaks ties toward Application Support on Mac
    // (a migrated-but-not-yet-publishing LR still gets
    // its commands there); off-Mac every rank is equal
    // and the old ordering is unchanged.
    let mut dirs: Vec<(bool, u8, SystemTime, PathBuf)> =
        Vec::new();
    let consider = |base: PathBuf, rank: u8,
                        dirs: &mut Vec<(bool, u8,
                                        SystemTime, PathBuf)>| {
        if base.is_dir() {
            let state_t = mtime(&base.join("state.json"));
            let t = state_t
                .or_else(|| std::fs::metadata(&base)
                    .and_then(|m| m.modified()).ok())
                .unwrap_or(SystemTime::UNIX_EPOCH);
            dirs.push((state_t.is_some(), rank, t, base));
        }
    };
    // LAUNCHING_REALITY_DIR overrides the base (LR's own
    // override). It names the dir holding state.json;
    // absent/unreadable simply falls through to the
    // profile scan — never an error, which matters for
    // the SYSTEM service resolving another profile.
    if let Some(dir) = std::env::var_os("LAUNCHING_REALITY_DIR")
        .map(PathBuf::from) {
        // A Documents override on macOS is refused by
        // pure string logic, before any stat: honouring
        // it would raise the TCC prompt this exists to
        // avoid. Logged by purpose, never probed.
        if is_macos && is_documents_path(&dir) {
            log_legacy_documents_skipped(
                "LAUNCHING_REALITY_DIR override");
        } else if dir.is_dir() {
            consider(dir, if is_macos { 1 } else { 0 },
                     &mut dirs);
        }
    }
    if is_macos {
        for root in roots {
            if !root.roaming.as_os_str().is_empty() {
                consider(lr_app_support_base(root), 1,
                         &mut dirs);
            }
        }
        // Application Support (plus a non-Documents
        // override) is the whole macOS search. The
        // Documents loop below is Windows-only.
        return finish_lr_base_dirs(dirs);
    }
    for root in roots {
        for d in &root.documents {
            consider(d.join("Launching Reality"), 0, &mut dirs);
        }
    }
    finish_lr_base_dirs(dirs)
}

fn finish_lr_base_dirs(
    mut dirs: Vec<(bool, u8, SystemTime, PathBuf)>,
) -> Vec<PathBuf> {
    dirs.sort_by(|a, b| b.0.cmp(&a.0)
        .then(b.1.cmp(&a.1)).then(b.2.cmp(&a.2)));
    dirs.dedup_by(|a, b| a.3 == b.3);
    dirs.into_iter().map(|(_, _, _, p)| p).collect()
}

/// Is LR installed for any profile (per-user Programs
/// install, Program Files, or the macOS app bundle in
/// /Applications)? Fixed paths only.
pub fn lr_exe_installed(roots: &[ProfileRoot]) -> bool {
    lr_exe_installed_for(roots, cfg!(target_os = "macos"),
        cfg!(target_os = "macos")
            .then(|| Path::new("/Applications")))
}

fn lr_exe_installed_for(roots: &[ProfileRoot], is_macos: bool,
                        applications: Option<&Path>) -> bool {
    // macOS bundle: /Applications/Launching Reality.app.
    // Checked first so a Mac never depends on the
    // Windows-shaped paths below.
    if is_macos {
        if let Some(apps) = applications {
            if apps.join("Launching Reality.app").is_dir() {
                return true;
            }
        }
    }
    let per_user = roots.iter().any(|r| r.local
        .join("Programs").join("Launching Reality")
        .join("Launching Reality.exe").is_file());
    if per_user { return true; }
    #[cfg(target_os = "windows")]
    {
        for var in ["ProgramFiles", "ProgramFiles(x86)"] {
            if let Some(p) = std::env::var_os(var) {
                if PathBuf::from(p).join("Launching Reality")
                    .join("Launching Reality.exe").is_file() {
                    return true;
                }
            }
        }
    }
    false
}

/// The LR base dir to read/write: newest state.json dir,
/// else newest existing dir, else — when LR is installed
/// but no state dir exists yet — the base LR will read
/// commands from (writing a command creates it):
/// Application Support on macOS, the first profile's
/// Documents on Windows. None only when LR truly is not
/// installed on this computer.
/// Source label for a chosen LR base (pure string logic).
fn lr_base_source(base: Option<&Path>, is_macos: bool)
    -> &'static str {
    match base {
        None => "none",
        Some(p) if is_documents_path(p) => "documents",
        Some(p) if p.components().any(|c|
            c.as_os_str() == "Application Support") =>
            "application_support",
        Some(_) if is_macos => "override_or_other",
        Some(_) => "documents_or_override",
    }
}

/// Age bucket for stale-transition logging (pure).
fn lr_state_age_bucket(age_secs: Option<u64>) -> &'static str {
    match age_secs {
        None => "absent",
        Some(a) if a <= 20 * 60 => "fresh",
        Some(a) if a <= 3600 => "aging",
        Some(_) => "stale",
    }
}

/// Log the chosen LR base source + state age on every
/// selection change (source, base, or age bucket), and
/// warn when the state crosses into stale. No spam:
/// an unchanged selection logs nothing. The path is
/// sanitized (username redacted) before logging.
fn log_lr_base_selection(base: Option<&Path>, is_macos: bool) {
    use std::sync::Mutex;
    static LAST: Mutex<Option<(String, &'static str)>> =
        Mutex::new(None);
    let age_secs = base.and_then(|b| mtime(&b.join("state.json")))
        .and_then(|t| SystemTime::now().duration_since(t).ok())
        .map(|d| d.as_secs());
    let bucket = lr_state_age_bucket(age_secs);
    let key = format!("{}|{}",
        base.map(|b| b.to_string_lossy().into_owned())
            .unwrap_or_default(),
        lr_base_source(base, is_macos));
    let changed = LAST.lock().map(|mut last| {
        let changed = last.as_ref()
            .map(|(k, b)| k != &key || *b != bucket)
            .unwrap_or(true);
        if changed { *last = Some((key, bucket)); }
        changed
    }).unwrap_or(false);
    if !changed { return; }
    let path = base.map(|b| crate::hap::sanitize_log_line(
        &b.join("state.json").to_string_lossy()))
        .unwrap_or_else(|| "none".to_string());
    let age = age_secs.map(|a| format!("{a}s"))
        .unwrap_or_else(|| "absent".to_string());
    if bucket == "stale" || bucket == "absent" {
        crate::hap::tstat_log(&format!(
            "fleet: LR state selection source={} path={path} state_age={age} bucket={bucket} purpose=lr-state/catalog/commands stale_reason={} (macOS never falls back to ~/Documents)",
            lr_base_source(base, is_macos),
            if bucket == "absent" {
                "no state.json in the chosen base; LR not publishing there yet"
            } else {
                "state.json older than 3600s; LR heartbeat/catalog not refreshing it"
            }));
    } else {
        crate::hap::tstat_log(&format!(
            "fleet: LR state selection source={} path={path} state_age={age} bucket={bucket} purpose=lr-state/catalog/commands",
            lr_base_source(base, is_macos)));
    }
}

pub fn lr_base_dir(roots: &[ProfileRoot]) -> Option<PathBuf> {
    lr_base_dir_for(roots, cfg!(target_os = "macos"),
        cfg!(target_os = "macos")
            .then(|| Path::new("/Applications")))
}

fn lr_base_dir_for(roots: &[ProfileRoot], is_macos: bool,
                   applications: Option<&Path>)
    -> Option<PathBuf> {
    if let Some(base) = lr_base_dirs_for(roots, is_macos)
        .into_iter().next() {
        log_lr_base_selection(Some(&base), is_macos);
        return Some(base);
    }
    if lr_exe_installed_for(roots, is_macos, applications) {
        if is_macos {
            if let Some(base) = roots.iter()
                .find(|r| !r.roaming.as_os_str().is_empty())
                .map(lr_app_support_base) {
                log_lr_base_selection(Some(&base), is_macos);
                return Some(base);
            }
        }
        if is_macos {
            // No Documents command base on macOS, ever:
            // commands go to Application Support (above)
            // or nowhere.
            log_lr_base_selection(None, is_macos);
            return None;
        }
        let base = roots.iter()
            .find_map(|r| r.documents.first())
            .map(|d| d.join("Launching Reality"));
        log_lr_base_selection(base.as_deref(), is_macos);
        return base;
    }
    log_lr_base_selection(None, is_macos);
    None
}

pub fn lr_state_present(base: &Option<PathBuf>) -> bool {
    base.as_ref()
        .map(|b| b.join("state.json").is_file())
        .unwrap_or(false)
}

/// Parse an epoch-ish timestamp: seconds, milliseconds, or
/// an ISO-ish string passed through for display. Returns
/// epoch seconds when numeric.
pub fn epoch_secs(v: &Value) -> Option<u64> {
    if let Some(n) = v.as_u64() {
        // Milliseconds since epoch are > 10^12 for any
        // plausible date; seconds stay below that.
        return Some(if n > 1_000_000_000_000 { n / 1000 } else { n });
    }
    if let Some(f) = v.as_f64() {
        if f > 0.0 {
            let n = f as u64;
            return Some(if n > 1_000_000_000_000 { n / 1000 } else { n });
        }
    }
    None
}

fn clean_str(v: &Value) -> Option<String> {
    clean_str_n(v, 120)
}

fn clean_str_n(v: &Value, cap: usize) -> Option<String> {
    v.as_str().map(|s| s.chars()
        .filter(|c| !c.is_control()).take(cap)
        .collect::<String>())
        .filter(|s| !s.trim().is_empty())
}

/// Release-notes text: newlines kept, other controls
/// stripped, bounded so state stays a tile payload.
fn clean_text(v: &Value, cap: usize) -> Option<String> {
    v.as_str().map(|s| s.chars()
        .filter(|c| !c.is_control() || *c == '\n' || *c == '\t')
        .take(cap).collect::<String>())
        .filter(|s| !s.trim().is_empty())
}

/// Android variant fingerprints from LR state: strings
/// only, each capped, count capped. Empty when absent
/// (older LR) — Companion then falls back to primary.
pub fn android_variants(v: &Value) -> Vec<String> {
    v.as_array().map(|a| a.iter().take(16)
        .filter_map(|x| clean_str_n(x, 220)).collect())
        .unwrap_or_default()
}

/// Normalize one LR state app entry: contract fields only,
/// strings capped, unknowns explicit nulls.
pub fn normalize_lr_app(v: &Value) -> Value {
    json!({
        "id": clean_str(&v["id"]),
        "label": clean_str(&v["label"]),
        "installed": v["installed"].as_bool(),
        "installed_version": clean_str(&v["installed_version"]),
        "latest_version": clean_str(&v["latest_version"]),
        "patch_at": v["patch_at"].clone(),
        "installed_patch_at": v["installed_patch_at"].clone(),
        "last_updated_at": v["last_updated_at"].clone(),
        "update_state": clean_str(&v["update_state"]),
        "force_backoff": v["force_backoff"].clone(),
        "rollback_available": v["rollback_available"].as_bool()
            .or_else(|| v["previous_installer_available"].as_bool()),
        // LR schema names it rollback_version; the broker
        // read previous_version only, so it was always null.
        "previous_version": clean_str(&v["rollback_version"])
            .or_else(|| clean_str(&v["previous_version"])),
        "busy": clean_str(&v["busy"]),
        "note": clean_str(&v["note"]),
        // Raw LR fingerprint, passed through so Companion
        // can log LR-vs-Companion discrepancies with the
        // exact asset LR is judging against.
        "latest_fingerprint":
            clean_str(&v["latest_fingerprint"]),
        // Card details / toggles for Companion parity.
        "description": clean_str_n(&v["description"], 300),
        "homepage": clean_str_n(&v["homepage"], 300),
        "html_url": clean_str_n(&v["html_url"], 300),
        "web_url": clean_str_n(&v["web_url"], 300),
        "notes": clean_text(&v["notes"], 4000),
        "auto_update": v["auto_update"].as_bool(),
        "android_url": clean_str_n(&v["android_url"], 300),
        "android_size": v["android_size"].clone(),
        "android_digest":
            clean_str_n(&v["android_digest"], 80),
        // Phone verdict facts: chosen Android asset
        // fingerprint + patch epoch, and per-app catalog
        // trust stamps (API-verified vs feed-checked).
        // Null from an older LR = unknown, never fresh.
        "android_fingerprint":
            clean_str_n(&v["android_fingerprint"], 220),
        "android_variants": android_variants(
            &v["android_variants"]),
        "android_patch_at": v["android_patch_at"].clone(),
        "catalog_verified_at":
            v["catalog_verified_at"].clone(),
        "catalog_feed_at": v["catalog_feed_at"].clone(),
        "download_size": v["download_size"].clone(),
        // Platform verdict on this computer (Picket on a
        // Mac): Companion hides install, broker refuses.
        "platform_supported": v["platform_supported"]
            .as_bool(),
        "platform_reason":
            clean_str_n(&v["platform_reason"], 120),
        // How LR acquired the last installer for this app
        // ("delta-applied …" / "full …" / "fallback …" /
        // "cache …"; null when none this session).
        // Companion's Apps tile reads delta-vs-full here.
        "download_path":
            clean_str_n(&v["download_path"], 300),
    })
}

/// Read + normalize LR state.json from a base dir. None =
/// no readable state (not installed, or never run).
/// `now` is epoch seconds for age/stale math.
pub fn read_lr_state(base: Option<&Path>, now: u64) -> Value {
    read_lr_state_ex(base, now, false)
}

/// `exe_installed`: the LR exe exists on disk even though
/// no state.json was found — installed is then true and
/// only the state is missing, so Companion stops saying
/// "not installed / never run" about a running launcher.
pub fn read_lr_state_ex(base: Option<&Path>, now: u64,
                        exe_installed: bool) -> Value {
    let raw = base.and_then(|b| {
        let text = read_tail(&b.join("state.json"), 1024 * 1024)?;
        serde_json::from_str::<Value>(&text).ok()
    });
    let Some(state) = raw else {
        let installed = exe_installed
            || base.map(|b| b.is_dir()).unwrap_or(false);
        return json!({
            "installed": installed,
            "state_present": false,
            "lr_version": null,
            "generated_at": null,
            "age_secs": null,
            "stale": true,
            "catalog_stale": true,
            "stale_reason": if installed {
                "Launching Reality is installed but no state.json was found yet"
            } else {
                "no Launching Reality state found on this computer (not installed, or it has never run)"
            },
            "updates_owed_count": null,
            "catalog": {
                "last_success_at": null, "last_attempt_at": null,
                "rate_limit_until": null, "stale_reason": null,
                "age_secs": null, "next_check_at": null,
                "api_verified_at": null,
            },
            "apps": [],
        });
    };
    let generated = epoch_secs(&state["generated_at"]);
    let age = generated.map(|g| now.saturating_sub(g));
    let catalog = &state["catalog"];
    let last_success = epoch_secs(&catalog["last_success_at"]);
    let catalog_age = last_success.map(|g| now.saturating_sub(g));
    // Two different stalenesses, kept apart (2026-12-30:
    // every fleet fetch logged stale=true while LR was
    // heartbeating every 60 s, because a rate-limited
    // catalog marked the whole state stale). `stale` =
    // the state/heartbeat itself is old; `catalog_stale`
    // = LR's GitHub catalog is old or rate-limited.
    let lr_stale_reason = clean_str(&catalog["stale_reason"]);
    let stale = age.map(|a| a > 3600).unwrap_or(true);
    let catalog_stale = lr_stale_reason.is_some()
        || catalog_age.map(|a| a > 3600).unwrap_or(true);
    let apps: Vec<Value> = state["apps"].as_array()
        .map(|a| a.iter().map(normalize_lr_app).collect())
        .unwrap_or_default();
    json!({
        "installed": true,
        "state_present": true,
        "schema": state["schema"].clone(),
        "lr_version": clean_str(&state["lr_version"]),
        "generated_at": state["generated_at"].clone(),
        "age_secs": age,
        "updates_owed_count":
            state["updates_owed_count"].as_u64(),
        "always_force_update":
            state["always_force_update"].as_bool(),
        "stale": stale,
        "catalog_stale": catalog_stale,
        "stale_reason": age.filter(|a| *a > 3600).map(|a|
            format!("state is {} old", human_age(a))),
        "catalog": {
            "last_success_at": catalog["last_success_at"].clone(),
            "last_attempt_at": catalog["last_attempt_at"].clone(),
            "rate_limit_until": catalog["rate_limit_until"].clone(),
            "stale_reason": lr_stale_reason,
            "age_secs": catalog_age,
            "next_check_at": catalog["next_check_at"].clone(),
            "api_verified_at":
                catalog["api_verified_at"].clone(),
        },
        "apps": apps,
    })
}

pub fn human_age(secs: u64) -> String {
    if secs < 90 { format!("{secs}s") }
    else if secs < 5400 { format!("{}m", secs / 60) }
    else if secs < 172_800 { format!("{}h", secs / 3600) }
    else { format!("{}d", secs / 86_400) }
}

/// Canonical id form: alphanumerics only, lowercased.
/// "LaunchingReality", "launching-reality", and
/// "Launching Reality" all land on the same key.
pub fn canonical_id(id: &str) -> String {
    id.chars().filter(|c| c.is_ascii_alphanumeric())
        .flat_map(|c| c.to_lowercase()).collect()
}

/// The LR state entry for one registry app, matched on
/// repo id / slug / label in canonical form. PhotoCraft's
/// repo (PhotoCraftExpress) is why lr_id exists: neither
/// slug nor label canonicalizes to it.
pub fn lr_entry<'a>(app: &FleetApp, lr: &'a Value)
    -> Option<&'a Value> {
    let want = [canonical_id(app.lr_id),
                canonical_id(app.slug),
                canonical_id(app.label)];
    lr["apps"].as_array().and_then(|apps| {
        apps.iter().find(|a| {
            a["id"].as_str()
                .map(|id| want.contains(&canonical_id(id)))
                .unwrap_or(false)
                || a["label"].as_str()
                    .map(|l| canonical_id(l) == want[2])
                    .unwrap_or(false)
        })
    })
}

/// LR command app id for a Companion slug: the id LR
/// itself advertises (its resolve is repo/name, so
/// "launching-reality" and "photocraft" never matched),
/// else the known repo name. Non-registry ids pass
/// through only when LR advertises them verbatim.
pub fn lr_command_app(app: &str, lr: &Value) -> String {
    if let Some(fa) = fleet_app(app) {
        if let Some(entry) = lr_entry(fa, lr) {
            if let Some(id) = entry["id"].as_str() {
                return id.to_string();
            }
        }
        return fa.lr_id.to_string();
    }
    app.to_string()
}

/// Version facts for one registry app from LR state.
/// Homestead's installed version is this binary's own —
/// proof, not a guess. Latest is only ever what LR state
/// says; absent state means unknown, never "current".
pub fn app_versions(slug: &str, lr: &Value)
    -> (Option<bool>, Option<String>, Option<String>) {
    let entry = fleet_app(slug)
        .and_then(|app| lr_entry(app, lr));
    let mut installed = entry
        .and_then(|e| e["installed"].as_bool());
    let mut installed_version = entry
        .and_then(|e| clean_str(&e["installed_version"]));
    let mut latest = entry
        .and_then(|e| clean_str(&e["latest_version"]));
    if slug == "homestead" {
        // This binary answering is proof Homestead is here.
        installed = Some(true);
        installed_version = Some(env!("CARGO_PKG_VERSION").into());
    }
    if slug == "launching-reality" {
        // LR's own tile comes from its own state: a state
        // file existing proves LR is installed there, and
        // lr_version is its version even when its catalog
        // has no self entry / no latest yet.
        if installed_version.is_none() {
            installed_version = clean_str(&lr["lr_version"]);
        }
        if installed.is_none()
            && lr["state_present"].as_bool() == Some(true) {
            installed = Some(true);
        }
        if latest.is_none() {
            latest = installed_version.clone();
        }
    }
    // A known latest stays known even when the state flag
    // is absent/stale: blanking it turned every tile
    // Unknown on computers without a live LR state, even
    // though the catalog entry itself carried the version.
    // Absent entry still means latest unknown — never
    // fabricated from the installed version.
    (installed, installed_version, latest)
}

/// On-disk presence evidence for one app, independent of
/// Launching Reality: a macOS .app bundle or a Windows
/// per-user/Program Files exe. LR state alone decided
/// "installed" before, so on a Mac (no LR) File Namer AI /
/// Leveling Reality rendered "Not installed" while their
/// logs were right there. Fixed candidate names only —
/// label and repo-id spellings, never request input.
/// Returns the evidence kind: "app_bundle" | "executable".
pub fn app_presence_evidence(app: &FleetApp,
                             roots: &[ProfileRoot])
    -> Option<&'static str> {
    app_presence_evidence_for(app, roots,
        cfg!(target_os = "macos"))
}

fn app_presence_evidence_for(app: &FleetApp,
                             roots: &[ProfileRoot],
                             is_macos: bool)
    -> Option<&'static str> {
    let names = [app.label, app.lr_id];
    // macOS bundles: /Applications plus each profile's
    // ~/Applications, derived from the Application
    // Support root below — never from a Documents
    // parent on macOS. Off-Mac the Documents-parent
    // derivation stays (it keeps this testable there
    // and matches the Windows profile shape).
    let mut app_dirs: Vec<PathBuf> = Vec::new();
    if is_macos {
        app_dirs.push(PathBuf::from("/Applications"));
    }
    for root in roots {
        if !is_macos {
            for d in &root.documents {
                if let Some(home) = d.parent() {
                    app_dirs.push(home.join("Applications"));
                }
            }
        }
        // ~/Library/Application Support -> home is two up.
        if let Some(home) = root.roaming.parent()
            .and_then(|p| p.parent()) {
            app_dirs.push(home.join("Applications"));
        }
    }
    app_dirs.sort(); app_dirs.dedup();
    for dir in &app_dirs {
        for name in names {
            if dir.join(format!("{name}.app")).is_dir() {
                return Some("app_bundle");
            }
        }
    }
    // Windows exes: per-user Programs install, then
    // Program Files. Both label and repo-id spellings.
    for root in roots {
        for name in names {
            let dir = root.local.join("Programs").join(name);
            if dir.join(format!("{name}.exe")).is_file() {
                return Some("executable");
            }
        }
    }
    #[cfg(target_os = "windows")]
    for var in ["ProgramFiles", "ProgramFiles(x86)"] {
        if let Some(base) = std::env::var_os(var) {
            for name in names {
                if PathBuf::from(&base).join(name)
                    .join(format!("{name}.exe")).is_file() {
                    return Some("executable");
                }
            }
        }
    }
    None
}

/// Presence verdict for one catalog tile (pure): bundle/exe
/// evidence or LR saying installed proves installed; a log
/// alone proves the app ran here but not that it is still
/// installed, so it is unknown — never "not installed";
/// only LR explicitly saying false with no other evidence
/// is not installed. Returns (installed, presence, source).
pub fn presence_verdict(
    lr_installed: Option<bool>,
    evidence: Option<&'static str>,
    log_available: bool,
    self_app: bool,
) -> (Option<bool>, &'static str, &'static str) {
    if self_app {
        return (Some(true), "installed", "self");
    }
    if let Some(kind) = evidence {
        return (Some(true), "installed", kind);
    }
    if lr_installed == Some(true) {
        return (Some(true), "installed", "launching_reality");
    }
    if log_available {
        return (None, "unknown", "log");
    }
    if lr_installed == Some(false) {
        return (Some(false), "not_installed",
                "launching_reality");
    }
    (None, "unknown", "none")
}

/// Is Launching Reality's catalog fresh and authoritative
/// enough that Homestead's own periodic GitHub check can
/// defer to it? Pure over the normalized lr state: state
/// generated within ~20 min, catalog success within
/// ~30 min with no stale reason, and LR's Homestead entry
/// says current or update-owed (either way LR owns the
/// next step). Anything else — absent, stale, unknown —
/// means Homestead checks standalone exactly as before.
/// Returns the Homestead update_state when deferring.
pub fn lr_catalog_authority(lr: &Value, now: u64)
    -> Option<String> {
    if lr["state_present"].as_bool() != Some(true) {
        return None;
    }
    let fresh = |v: &Value, max_age: u64| -> bool {
        epoch_secs(v).map(|t| {
            // Small future skew is clock noise, not proof
            // of staleness; beyond that, distrust it.
            t <= now.saturating_add(300)
                && now.saturating_sub(t) <= max_age
        }).unwrap_or(false)
    };
    if !fresh(&lr["generated_at"], 20 * 60) {
        return None;
    }
    let catalog = &lr["catalog"];
    if clean_str(&catalog["stale_reason"]).is_some()
        || !fresh(&catalog["last_success_at"], 30 * 60) {
        return None;
    }
    let app = fleet_app("homestead")?;
    let entry = lr_entry(app, lr)?;
    let state = clean_str(&entry["update_state"])?;
    let low = state.to_lowercase();
    if low.contains("current") || low.contains("up-to-date")
        || low.contains("owed") || low.contains("available") {
        Some(state)
    } else {
        None
    }
}

/// Catalog metadata for every registry app. No absolute
/// paths (log_source is candidate-relative only).
pub fn catalog_json(roots: &[ProfileRoot], lr: &Value) -> Vec<Value> {
    catalog_json_with_base(roots, lr, &[])
}

/// Catalog with the LR base dir, so tiles can carry an
/// icon fingerprint (the icon bytes ride /power/lr-icon,
/// phone-cached by this fingerprint).
pub fn catalog_json_with_base(
    roots: &[ProfileRoot], lr: &Value, bases: &[PathBuf],
) -> Vec<Value> {
    FLEET_APPS.iter().map(|app| {
        let (lr_installed, installed_version, latest) =
            app_versions(app.slug, lr);
        let entry = lr_entry(app, lr);
        let (log_state, log_mtime, log_size, crash,
             log_source) =
            if app.kind == "phone_web_only" {
                ("phone_web_only", None, None, None, None)
            } else {
                match find_app_log(app, roots) {
                    Some(path) => {
                        let meta = std::fs::metadata(&path).ok();
                        let mt = meta.as_ref()
                            .and_then(|m| m.modified().ok())
                            .and_then(epoch_of);
                        let size = meta.map(|m| m.len());
                        let crash = read_tail_cached(&path, CRASH_SCAN_BYTES)
                            .and_then(|t|
                                crash_hint_fresh(&t, mt,
                                    now_epoch()));
                        ("available", mt, size, crash,
                         Some(log_source_label(&path)))
                    }
                    // Homestead's log also lives in the
                    // serving process's ring, so it is
                    // available even with no diagnostics
                    // file yet — say so instead of unknown.
                    None if app.slug == "homestead" =>
                        ("available", None, None, None,
                         Some("in-memory ring (no Homestead/diagnostics.log found)".to_string())),
                    None => ("not_found", None, None, None,
                             None),
                }
            };
        let log_now = now_epoch();
        let log_age = log_age_secs(log_mtime, log_now);
        let log_stale = log_mtime
            .map(|_| log_is_stale(log_mtime, log_now));
        let evidence = if app.kind == "phone_web_only" {
            None
        } else {
            app_presence_evidence(app, roots)
        };
        let (installed, presence, presence_source) =
            presence_verdict(lr_installed, evidence,
                log_state == "available",
                app.slug == "homestead");
        // Log provenance rides as map inserts: the
        // json! literal is at the macro recursion limit.
        let mut out = json!({
            "id": app.slug,
            "label": app.label,
            "log_state": log_state,
            "log_mtime": log_mtime,
            "log_size": log_size,
            "crash_suspected": crash.is_some(),
            "crash_hint": crash,
            "installed": installed,
            "presence": presence,
            "presence_source": presence_source,
            "installed_version": installed_version,
            "latest_version": latest,
            "lr_id": app.lr_id,
            "patch_at": entry.map(|e| e["patch_at"].clone())
                .unwrap_or(Value::Null),
            "installed_patch_at": entry
                .map(|e| e["installed_patch_at"].clone())
                .unwrap_or(Value::Null),
            "icon_fingerprint":
                icon_fingerprint_in(bases, app),
            "last_updated_at": entry
                .map(|e| e["last_updated_at"].clone())
                .unwrap_or(Value::Null),
            "update_state": entry
                .and_then(|e| clean_str(&e["update_state"])),
            "rollback_available": entry
                .and_then(|e| e["rollback_available"].as_bool()),
            "previous_version": entry
                .and_then(|e| clean_str(&e["previous_version"])),
            "busy": entry.and_then(|e| clean_str(&e["busy"])),
            "note": entry.and_then(|e| clean_str(&e["note"])),
            // Raw LR side, untouched by broker presence
            // evidence: Companion compares its verdict
            // against these to catch discrepancies.
            "lr_installed": entry
                .and_then(|e| e["installed"].as_bool()),
            "latest_fingerprint": entry
                .and_then(|e| clean_str(&e["latest_fingerprint"])),
            "description": entry
                .and_then(|e| clean_str_n(&e["description"], 300)),
            "homepage": entry
                .and_then(|e| clean_str_n(&e["homepage"], 300)),
            "html_url": entry
                .and_then(|e| clean_str_n(&e["html_url"], 300)),
            "web_url": entry
                .and_then(|e| clean_str_n(&e["web_url"], 300)),
            "notes": entry
                .and_then(|e| clean_text(&e["notes"], 4000)),
            "auto_update": entry
                .and_then(|e| e["auto_update"].as_bool()),
            "android_url": entry
                .and_then(|e| clean_str_n(&e["android_url"], 300)),
            "android_size": entry
                .map(|e| e["android_size"].clone())
                .unwrap_or(Value::Null),
            "android_digest": entry.and_then(|e|
                clean_str_n(&e["android_digest"], 80)),
            "android_fingerprint": entry.and_then(|e|
                clean_str_n(&e["android_fingerprint"], 220)),
            "android_variants": entry
                .map(|e| android_variants(
                    &e["android_variants"]))
                .unwrap_or_default(),
            "android_patch_at": entry
                .map(|e| e["android_patch_at"].clone())
                .unwrap_or(Value::Null),
            "catalog_verified_at": entry
                .map(|e| e["catalog_verified_at"].clone())
                .unwrap_or(Value::Null),
            "catalog_feed_at": entry
                .map(|e| e["catalog_feed_at"].clone())
                .unwrap_or(Value::Null),
            "download_size": entry
                .map(|e| e["download_size"].clone())
                .unwrap_or(Value::Null),
            "platform_supported": entry
                .and_then(|e| e["platform_supported"]
                    .as_bool()),
            "platform_reason": entry.and_then(|e|
                clean_str_n(&e["platform_reason"], 120)),
        });
        if let Some(o) = out.as_object_mut() {
            o.insert("log_source".into(), json!(log_source));
            o.insert("log_age_secs".into(), json!(log_age));
            o.insert("log_stale".into(), json!(log_stale));
            // LR download_path rides the catalog tile
            // payload (map insert: json! recursion limit).
            o.insert("download_path".into(), json!(entry
                .and_then(|e| clean_str_n(
                    &e["download_path"], 300))));
        }
        out
    }).collect()
}

// ---- app icons (LR cache) ----

/// LR caches README icons at cache/icons/<Repo>.png with
/// display thumbnails under cache/icons/thumbs/
/// <Repo>-<px>-<hash>.png. The broker serves the smallest
/// thumbnail (else the raw icon when bounded) so Companion
/// tiles show the real icon; slug-only, fixed repo name,
/// PNG magic checked, size capped. None = no icon cached
/// (Companion falls back to an initial-letter tile).
/// Icon-cache repo name for a tile. Companion shares
/// Homestead's icon and LR never caches a
/// HomesteadCompanion icon (its own UI maps the tile to
/// Homestead), so the broker must map it too — looking
/// for HomesteadCompanion.png 404'd every time.
fn icon_repo(app: &FleetApp) -> &'static str {
    if app.slug == "companion" { "Homestead" }
    else { app.lr_id }
}

pub fn find_app_icon(base: &Path, app: &FleetApp)
    -> Option<PathBuf> {
    if macos_documents_refused(base, "LR icon cache") {
        return None;
    }
    let icons = base.join("cache").join("icons");
    let prefix = format!("{}-", icon_repo(app));
    let mut thumbs: Vec<(u64, PathBuf)> = Vec::new();
    if let Ok(entries) = std::fs::read_dir(icons.join("thumbs")) {
        for e in entries.flatten() {
            let name = e.file_name().to_string_lossy().into_owned();
            // Real thumbs are <Repo>-<px>-<hash>.png. The
            // prefix alone also matches LR's own menu-bar
            // template thumb (LaunchingReality-tray-44-…,
            // black on transparent, smallest file) — served
            // to Companion it rendered as a blank tile
            // (2026-12-30). Require a numeric px segment.
            let px_segment = name.strip_prefix(&prefix)
                .and_then(|rest| rest.split('-').next())
                .map(|seg| !seg.is_empty()
                    && seg.bytes().all(|b| b.is_ascii_digit()))
                .unwrap_or(false);
            if px_segment && name.ends_with(".png") {
                if let Ok(m) = e.metadata() {
                    if m.is_file() && m.len() <= 512 * 1024 {
                        thumbs.push((m.len(), e.path()));
                    }
                }
            }
        }
    }
    thumbs.sort();
    if let Some((_, path)) = thumbs.into_iter().next() {
        return Some(path);
    }
    let raw = icons.join(format!("{}.png", icon_repo(app)));
    match std::fs::metadata(&raw) {
        Ok(m) if m.is_file() && m.len() <= 512 * 1024 => Some(raw),
        _ => None,
    }
}

/// "size-mtime" fingerprint for the phone icon cache.
pub fn icon_fingerprint(base: &Path, app: &FleetApp)
    -> Option<String> {
    let path = find_app_icon(base, app)?;
    let (mtime, size) = file_stamp(&path)?;
    let secs = mtime.duration_since(SystemTime::UNIX_EPOCH)
        .map(|d| d.as_secs()).unwrap_or(0);
    Some(format!("{size}-{secs}"))
}

/// Icon PNG bytes, magic-checked and bounded.
pub fn read_app_icon(base: &Path, app: &FleetApp)
    -> Option<Vec<u8>> {
    let path = find_app_icon(base, app)?;
    let bytes = std::fs::read(&path).ok()?;
    if bytes.len() > 512 * 1024 || bytes.len() < 8
        || &bytes[1..4] != b"PNG" {
        return None;
    }
    Some(bytes)
}

pub fn icon_b64(base: &Path, app: &FleetApp) -> Option<String> {
    use base64::Engine as _;
    read_app_icon(base, app).map(|b|
        base64::engine::general_purpose::STANDARD.encode(b))
}

/// Every LR base that could hold the icon cache, chosen
/// state base first. The state base is picked by newest
/// state.json across profiles/Documents candidates, but
/// LR's icon cache lives in LR's own app dir — when the
/// two disagree (Documents vs OneDrive Documents, a
/// migrated Mac folder, service profile scan vs GUI),
/// looking only in the state base 404'd every tile icon
/// on every computer (field 2026-12-31, errors_recent=42
/// from the repeated misses). Search them all; the
/// catalog fingerprint and the icon endpoint use this
/// same list, so an advertised fingerprint is servable.
pub fn lr_icon_bases(roots: &[ProfileRoot],
                     chosen: Option<&Path>) -> Vec<PathBuf> {
    let mut bases: Vec<PathBuf> = Vec::new();
    if let Some(c) = chosen { bases.push(c.to_path_buf()); }
    for b in lr_base_dirs_for(roots,
            cfg!(target_os = "macos")) {
        if !bases.contains(&b) { bases.push(b); }
    }
    bases
}

fn png_magic_ok(path: &Path) -> bool {
    use std::io::Read as _;
    let mut buf = [0u8; 8];
    std::fs::File::open(path)
        .and_then(|mut f| f.read_exact(&mut buf)).is_ok()
        && &buf[1..4] == b"PNG"
}

/// First servable icon across bases. A candidate whose
/// bytes are not PNG is skipped, never advertised:
/// fingerprint-from-metadata + magic-checked read was
/// another way to advertise an icon that then 404s.
pub fn find_app_icon_in(bases: &[PathBuf], app: &FleetApp)
    -> Option<PathBuf> {
    bases.iter().filter_map(|b| find_app_icon(b, app))
        .find(|p| png_magic_ok(p))
}

pub fn icon_fingerprint_in(bases: &[PathBuf],
                           app: &FleetApp) -> Option<String> {
    let path = find_app_icon_in(bases, app)?;
    let (mtime, size) = file_stamp(&path)?;
    let secs = mtime.duration_since(SystemTime::UNIX_EPOCH)
        .map(|d| d.as_secs()).unwrap_or(0);
    Some(format!("{size}-{secs}"))
}

pub fn icon_b64_in(bases: &[PathBuf], app: &FleetApp)
    -> Option<String> {
    use base64::Engine as _;
    let path = find_app_icon_in(bases, app)?;
    let bytes = std::fs::read(&path).ok()?;
    if bytes.len() > 512 * 1024 || bytes.len() < 8
        || &bytes[1..4] != b"PNG" {
        return None;
    }
    Some(base64::engine::general_purpose::STANDARD
        .encode(bytes))
}

// ---- query parsing ----

/// Parse a query string into (key, value) pairs with
/// percent-decoding. Pure.
pub fn parse_query(path: &str) -> Vec<(String, String)> {
    let Some(q) = path.split_once('?').map(|(_, q)| q) else {
        return Vec::new();
    };
    q.split('&').filter(|p| !p.is_empty()).map(|pair| {
        let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
        (pct_decode(k), pct_decode(v))
    }).collect()
}

fn pct_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out: Vec<u8> = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'%' if i + 2 < bytes.len() => {
                let hex = std::str::from_utf8(&bytes[i + 1..i + 3])
                    .ok()
                    .and_then(|h| u8::from_str_radix(h, 16).ok());
                match hex {
                    Some(b) => { out.push(b); i += 3; }
                    None => { out.push(bytes[i]); i += 1; }
                }
            }
            b'+' => { out.push(b' '); i += 1; }
            b => { out.push(b); i += 1; }
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

pub fn query_get<'a>(pairs: &'a [(String, String)], key: &str)
    -> Option<&'a str> {
    pairs.iter().find(|(k, _)| k == key).map(|(_, v)| v.as_str())
}

// ---- LR command files ----

/// Command/result id: filename-safe, bounded, no dots-only
/// or traversal shapes. Pure.
pub fn valid_command_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 128
        && !id.contains("..")
        && id.chars().all(|c| c.is_ascii_alphanumeric()
            || matches!(c, '-' | '_' | '.'))
        && !id.starts_with('.')
}

/// App id for an action: a registry slug, or an id LR state
/// itself advertises (charset-checked either way — it lands
/// in a JSON file, never in a path or a shell).
pub fn valid_action_app(app: &str, lr: &Value) -> bool {
    if fleet_app(app).is_some() { return true; }
    let charset_ok = !app.is_empty() && app.len() <= 64
        && app.chars().all(|c| c.is_ascii_alphanumeric()
            || matches!(c, '-' | '_' | '.'));
    charset_ok && lr["apps"].as_array().map(|apps| {
        apps.iter().any(|a| a["id"].as_str() == Some(app))
    }).unwrap_or(false)
}

/// Write a command file atomically (tmp + rename).
/// Idempotent: same id + same action/app returns the
/// existing command; same id with a different action/app
/// is a conflict. Returns (state, existing).
pub fn write_lr_command(
    base: &Path, id: &str, action: &str, app: &str,
    confirm: bool, now: u64,
) -> Result<(String, bool), String> {
    let commands = base.join("commands");
    let results = base.join("results");
    std::fs::create_dir_all(&commands)
        .map_err(|e| format!("could not create LR commands dir: {e}"))?;
    let _ = std::fs::create_dir_all(&results);
    // A result already landed: that is the state.
    if let Some(result) = read_lr_result(base, id) {
        return Ok((result["state"].as_str()
            .unwrap_or("done").to_string(), true));
    }
    let target = commands.join(format!("{id}.json"));
    if target.exists() {
        let existing = std::fs::read_to_string(&target).ok()
            .and_then(|t| serde_json::from_str::<Value>(&t).ok());
        return match existing {
            Some(v) if v["action"].as_str() == Some(action)
                && v["app"].as_str() == Some(app) => {
                Ok(("queued".into(), true))
            }
            Some(_) => Err("id_conflict".into()),
            None => Err("existing command file unreadable".into()),
        };
    }
    let body = json!({
        "id": id, "action": action, "app": app,
        "requested_at": now, "confirm": confirm,
    });
    let tmp = commands.join(format!(".{id}.tmp"));
    std::fs::write(&tmp, body.to_string())
        .map_err(|e| format!("could not write LR command: {e}"))?;
    std::fs::rename(&tmp, &target)
        .map_err(|e| format!("could not queue LR command: {e}"))?;
    Ok(("queued".into(), false))
}

/// Read a result file, normalized. State strings pass
/// through (including LR's UAC-needed state) — capped and
/// control-stripped, never whitelisted into a lie.
pub fn read_lr_result(base: &Path, id: &str) -> Option<Value> {
    let text = read_tail(
        &base.join("results").join(format!("{id}.json")),
        256 * 1024)?;
    let v: Value = serde_json::from_str(&text).ok()?;
    Some(json!({
        "id": id,
        "state": clean_str(&v["state"])
            .unwrap_or_else(|| "unknown".into()),
        // Outcome detail (UAC declined/timeout + retry
        // hint) runs past the 120-char label cap.
        "detail": clean_str_n(&v["detail"], 1000),
        "relaunch": v["relaunch"].as_bool(),
        "finished_at": v["finished_at"].clone(),
    }))
}

/// Status for one command id: result if landed, "queued"
/// while the command file waits, "unknown" otherwise.
pub fn lr_status(base: Option<&Path>, id: &str) -> Value {
    if let Some(base) = base {
        if let Some(result) = read_lr_result(base, id) {
            return result;
        }
        if base.join("commands").join(format!("{id}.json"))
            .exists() {
            return json!({ "id": id, "state": "queued",
                "detail": null, "relaunch": null,
                "finished_at": null });
        }
    }
    json!({ "id": id, "state": "unknown", "detail": null,
        "relaunch": null, "finished_at": null })
}

/// Sanitized, bounded log text for one app file: newest
/// `lines`, same sanitizer + char budget as Homestead's
/// own logs. Returns (text, kept, total).
pub fn app_log_text(
    app: &FleetApp, computer: &str, timestamp: &str,
    installed_version: Option<&str>, latest: Option<&str>,
    raw_tail: &str, lines: usize,
) -> (String, usize, usize) {
    app_log_text_with_source(app, computer, timestamp,
        installed_version, latest, raw_tail, lines,
        None, None, now_epoch())
}

/// app_log_text plus the log's provenance header:
/// log_source (candidate-relative), mtime epoch, age,
/// and a stale warning past 24 h — so a legacy/wrong
/// copy is named in the bundle instead of reading as
/// the app's current log. Pure given [now].
pub fn app_log_text_with_source(
    app: &FleetApp, computer: &str, timestamp: &str,
    installed_version: Option<&str>, latest: Option<&str>,
    raw_tail: &str, lines: usize,
    log_source: Option<&str>, log_mtime: Option<u64>,
    now: u64,
) -> (String, usize, usize) {
    let clean: Vec<String> = raw_tail.lines()
        .map(crate::hap::sanitize_log_line).collect();
    let total = clean.len();
    let kept = lines.min(total);
    let errors = crate::crash::recent_error_count(
        clean[total - kept..].iter().map(|l| l.as_str()));
    let health = if app.slug == "homestead" {
        crate::crash::health_line(errors)
    } else {
        crate::crash::health_line_for(&app.slug,
            installed_version.unwrap_or("unknown"), "unknown",
            &format!("{}-{}", std::env::consts::OS,
                     std::env::consts::ARCH),
            None,
            match (installed_version, latest) {
                (Some(i), Some(l)) if i != l =>
                    "update-available",
                (Some(_), Some(_)) => "up-to-date",
                _ => "unknown",
            }, errors,
            "cpu_temp_c=unknown throttling=unknown fallback=unknown")
    };
    let age = log_age_secs(log_mtime, now);
    let stale = log_is_stale(log_mtime, now);
    let mut header = format!(
        "{health}\n{} logs — {computer} (fetched {timestamp}, newest {kept} of {total} lines)\napp={} installed_version={} latest_version={} log_source={} log_mtime_epoch={} log_age_s={} log_stale={}",
        app.label, app.slug,
        installed_version.unwrap_or("unknown"),
        latest.unwrap_or("unknown"),
        log_source.unwrap_or("unknown"),
        log_mtime.map(|v| v.to_string())
            .unwrap_or_else(|| "unknown".into()),
        age.map(|v| v.to_string())
            .unwrap_or_else(|| "unknown".into()),
        if log_mtime.is_some() {
            stale.to_string()
        } else { "unknown".into() });
    if stale {
        header += &format!(
            "\nWARNING: log is stale (age {}s, source {}) — the app may not have run recently, or this is a legacy copy; do not read it as current",
            age.unwrap_or(0),
            log_source.unwrap_or("unknown"));
    }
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

/// One fetched app log plus its provenance.
pub struct AppLogFetch {
    pub raw: String,
    pub source: String,
    pub mtime_epoch: Option<u64>,
    pub size: Option<u64>,
}

/// Fetch one app's log sections text (main + LR crash log
/// when present). None = no log file found.
pub fn fetch_app_log_raw(app: &FleetApp, roots: &[ProfileRoot],
                         lines: usize) -> Option<String> {
    fetch_app_log(app, roots, lines).map(|f| f.raw)
}

pub fn fetch_app_log(app: &FleetApp, roots: &[ProfileRoot],
                     lines: usize) -> Option<AppLogFetch> {
    let path = find_app_log(app, roots)?;
    let source = log_source_label(&path);
    let meta = std::fs::metadata(&path).ok();
    let mtime_epoch = meta.as_ref()
        .and_then(|m| m.modified().ok())
        .and_then(epoch_of);
    let size = meta.map(|m| m.len());
    let mut tail = read_tail_cached(&path, TAIL_BYTES)?;
    let _ = lines;
    if app.slug == "launching-reality" {
        // Crash log beside the found main log rides along
        // as its own labeled section when LR wrote one.
        // Beside the found log only — never a scan of the
        // Documents roots (TCC on Mac, and the found log
        // already says which base LR lives in).
        let mut crash: Option<(SystemTime, PathBuf)> = None;
        if let Some(dir) = path.parent() {
            if let Ok(entries) = std::fs::read_dir(dir) {
                for e in entries.flatten() {
                    let n = e.file_name()
                        .to_string_lossy().to_lowercase();
                    if n.contains("crash") && n.ends_with(".log") {
                        if let Some(t) = mtime(&e.path()) {
                            if crash.as_ref()
                                .map(|(bt, _)| t > *bt)
                                .unwrap_or(true) {
                                crash = Some((t, e.path()));
                            }
                        }
                    }
                }
            }
        }
        if let Some((_, crash_path)) = crash {
            if let Some(crash_tail) =
                read_tail(&crash_path, CRASH_SCAN_BYTES) {
                tail = format!(
                    "--- Launching Reality log ---\n{tail}\n--- Launching Reality crash log ---\n{crash_tail}");
            }
        }
    }
    Some(AppLogFetch { raw: tail, source,
                       mtime_epoch, size })
}


// ---- caches (optimizations, 2026-12-28) ----
// Broker never calls GitHub for fleet status: LR state.json
// is the only source, cached by path+mtime+size so repeated
// catalog/lr-state/log calls in one Companion sweep do not
// re-read or re-parse it. Log tails cache the same way, so
// an unchanged log is not re-read or re-sanitized.

fn file_stamp(path: &Path) -> Option<(SystemTime, u64)> {
    if macos_documents_refused(path, "fleet state/log stamp") {
        return None;
    }
    let m = std::fs::metadata(path).ok()?;
    Some((m.modified().ok()?, m.len()))
}

pub fn read_lr_state_cached(base: Option<&Path>, now: u64) -> Value {
    read_lr_state_cached_ex(base, now, false)
}

pub fn read_lr_state_cached_ex(base: Option<&Path>, now: u64,
                               exe_installed: bool) -> Value {
    use std::sync::Mutex;
    static CACHE: Mutex<Option<(PathBuf, SystemTime, u64, Value)>> =
        Mutex::new(None);
    let Some(base) = base else {
        return read_lr_state_ex(None, now, exe_installed);
    };
    let state_path = base.join("state.json");
    let Some((mtime, size)) = file_stamp(&state_path) else {
        return read_lr_state_ex(Some(base), now, exe_installed);
    };
    if let Ok(cache) = CACHE.lock() {
        if let Some((p, t, sz, v)) = &*cache {
            if p == &state_path && *t == mtime && *sz == size {
                // Ages must stay honest: recompute age fields
                // from the cached parse, never serve frozen age.
                let mut v = v.clone();
                let generated = epoch_secs(&v["generated_at"]);
                let age = generated.map(|g| now.saturating_sub(g));
                v["age_secs"] = json!(age);
                v["stale"] = json!(
                    age.map(|a| a > 3600).unwrap_or(true));
                let ls = epoch_secs(
                    &v["catalog"]["last_success_at"]);
                let catalog_age =
                    ls.map(|g| now.saturating_sub(g));
                v["catalog"]["age_secs"] = json!(catalog_age);
                v["catalog_stale"] = json!(
                    v["catalog"]["stale_reason"].is_string()
                    || catalog_age.map(|a| a > 3600)
                        .unwrap_or(true));
                return v;
            }
        }
    }
    let fresh = read_lr_state(Some(base), now);
    if let Ok(mut cache) = CACHE.lock() {
        *cache = Some((state_path, mtime, size, fresh.clone()));
    }
    fresh
}

/// Cached raw tail for one log file, keyed by
/// path+mtime+size. Returns None when unreadable.
pub fn read_tail_cached(path: &Path, max_bytes: u64)
    -> Option<String> {
    use std::collections::HashMap;
    use std::sync::Mutex;
    static CACHE: Mutex<Option<HashMap<
        (PathBuf, u64), (SystemTime, u64, String)>>> =
        Mutex::new(None);
    let (mtime, size) = file_stamp(path)?;
    let key = (path.to_path_buf(), max_bytes);
    if let Ok(cache) = CACHE.lock() {
        if let Some(map) = &*cache {
            if let Some((t, sz, text)) = map.get(&key) {
                if *t == mtime && *sz == size {
                    return Some(text.clone());
                }
            }
        }
    }
    let text = read_tail(path, max_bytes)?;
    if let Ok(mut cache) = CACHE.lock() {
        let map = cache.get_or_insert_with(HashMap::new);
        if map.len() > 64 { map.clear(); }
        map.insert(key, (mtime, size, text.clone()));
    }
    Some(text)
}

/// Delta log pull: bytes from `offset` to EOF (bounded).
/// Rotation/truncation (offset past EOF, or file shrank)
/// falls back to a fresh tail and says so. Returns
/// (text, next_offset, rotated).
pub fn read_delta(path: &Path, offset: u64, max_bytes: u64)
    -> Option<(String, u64, bool)> {
    let size = std::fs::metadata(path).ok()?.len();
    if offset > size {
        let tail = read_tail(path, max_bytes)?;
        return Some((tail, size, true));
    }
    let mut f = std::fs::File::open(path).ok()?;
    f.seek(SeekFrom::Start(offset)).ok()?;
    let mut buf = Vec::new();
    f.take(max_bytes).read_to_end(&mut buf).ok()?;
    let next = offset + buf.len() as u64;
    Some((String::from_utf8_lossy(&buf).into_owned(),
          next, false))
}

/// gzip + base64 for negotiated log transport. Only used
/// when the caller asked and it actually shrinks the text;
/// plain text is the fallback everywhere.
pub fn gzip_b64(text: &str) -> Option<String> {
    use base64::Engine as _;
    use std::io::Write as _;
    let mut enc = flate2::write::GzEncoder::new(
        Vec::new(), flate2::Compression::default());
    enc.write_all(text.as_bytes()).ok()?;
    let gz = enc.finish().ok()?;
    Some(base64::engine::general_purpose::STANDARD.encode(gz))
}

pub fn gunzip_b64(encoded: &str) -> Option<String> {
    use base64::Engine as _;
    let gz = base64::engine::general_purpose::STANDARD
        .decode(encoded).ok()?;
    let mut out = Vec::new();
    flate2::read::GzDecoder::new(&gz[..])
        .take(4 * 1024 * 1024)
        .read_to_end(&mut out).ok()?;
    String::from_utf8(out).ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_root(tag: &str) -> (PathBuf, ProfileRoot) {
        let dir = std::env::temp_dir().join(format!(
            "homestead-fleet-test-{}-{tag}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let roaming = dir.join("Roaming");
        let documents = dir.join("Documents");
        std::fs::create_dir_all(&roaming).unwrap();
        std::fs::create_dir_all(&documents).unwrap();
        (dir.clone(), ProfileRoot {
            roaming, local: dir.join("Local"),
            documents: vec![documents] })
    }

    #[test]
    fn registry_allowlist_and_traversal_impossible() {
        assert!(fleet_app("picket").is_some());
        for bad in ["../picket", "..\\picket", "picket/diagnostics",
                    "/etc/passwd", "", "PICKET", "picket ",
                    "homestead\x00", "unknown-app"] {
            assert!(fleet_app(bad).is_none(), "{bad:?}");
        }
        // Query parse: app + lines + catalog, percent-decoded.
        let q = parse_query(
            "/power/logs?app=launching-reality&lines=50&catalog=1");
        assert_eq!(query_get(&q, "app"), Some("launching-reality"));
        assert_eq!(query_get(&q, "lines"), Some("50"));
        assert_eq!(query_get(&q, "catalog"), Some("1"));
        let q = parse_query("/power/logs?app=%2e%2e%2fpicket");
        assert_eq!(query_get(&q, "app"), Some("../picket"));
        assert!(fleet_app(query_get(&q, "app").unwrap()).is_none());
        assert!(parse_query("/power/logs").is_empty());
    }

    #[test]
    fn catalog_temp_dirs_and_no_paths() {
        let (dir, root) = temp_root("catalog");
        let picket = root.roaming.join("Picket");
        std::fs::create_dir_all(&picket).unwrap();
        std::fs::write(picket.join("diagnostics.log"),
            "boot ok\ntoken=<redacted>\n").unwrap();
        // Flutter scan layout for PaperTrail.
        let pt = root.roaming.join("some.vendor")
            .join("papertrail_flutter");
        std::fs::create_dir_all(&pt).unwrap();
        std::fs::write(pt.join("papertrail_diagnostics.log"),
            "scan found\npanic: boom\n").unwrap();
        let lr = read_lr_state(None, 1_000_000);
        let catalog = catalog_json(&[root.clone()], &lr);
        let by_id = |id: &str| catalog.iter()
            .find(|a| a["id"] == id).unwrap().clone();
        assert_eq!(by_id("picket")["log_state"], "available");
        assert_eq!(by_id("papertrail")["log_state"], "available");
        assert_eq!(by_id("papertrail")["crash_suspected"], true);
        assert_eq!(by_id("utilitycloset")["log_state"], "not_found");
        assert_eq!(by_id("photocraft")["log_state"], "phone_web_only");
        assert_eq!(by_id("toolbox")["log_state"], "phone_web_only");
        assert_eq!(by_id("lumpiacraft")["log_state"], "phone_web_only");
        // No paths anywhere in catalog metadata.
        let text = serde_json::to_string(&catalog).unwrap();
        assert!(!text.contains(&dir.display().to_string()));
        assert!(!text.contains("Roaming"));
        // No LR state: latest unknown, never claimed.
        assert!(by_id("picket")["latest_version"].is_null());
        assert_eq!(by_id("homestead")["installed_version"],
            env!("CARGO_PKG_VERSION"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn app_log_sanitized_and_bounded() {
        let app = fleet_app("picket").unwrap();
        let raw = (0..500).map(|i| format!(
            "event {i} token=<redacted> at 192.168.1.50"))
            .collect::<Vec<_>>().join("\n");
        let (text, kept, total) = app_log_text(
            app, "DESKTOP-TEST", "2026-12-28 16:00:00",
            None, None, &raw, 120);
        assert_eq!((kept, total), (120, 500));
        assert!(text.starts_with("health: app=picket "), "{text}");
        assert!(text.contains("Picket logs — DESKTOP-TEST"));
        assert!(text.contains("installed_version=unknown"));
        assert!(text.contains("latest_version=unknown"));
        assert!(!text.contains("sekrit"));
        assert!(!text.contains("192.168.1.50"));
    }

    #[test]
    fn crash_hint_only_tail() {
        assert!(crash_hint("ok\npanic: boom\n").is_some());
        assert!(crash_hint("ok\nall good\n").is_none());
        // Old crash, long clean run after: no badge.
        let mut lines = vec!["panic: old".to_string()];
        lines.extend((0..30).map(|i| format!("clean {i}")));
        assert!(crash_hint(&lines.join("\n")).is_none());
        // Old log tail: history, not a current crash.
        assert!(crash_hint_fresh("panic: old", Some(1000),
                                 1000 + 25 * 3600).is_none());
        assert!(crash_hint_fresh("panic: now", Some(1000),
                                 1000 + 3600).is_some());
        assert!(crash_hint_fresh("panic: ?", None, 1000)
            .is_none());
        assert!(crash_hint(
            "crash reports go to Downloads").is_none());
    }

    #[test]
    fn lr_state_parse_and_stale() {
        let (dir, root) = temp_root("lrstate");
        let base = root.documents[0].join("Launching Reality");
        std::fs::create_dir_all(&base).unwrap();
        std::fs::write(base.join("state.json"), json!({
            "schema": 1, "generated_at": 900_000,
            "lr_version": "0.2.0",
            "catalog": { "last_success_at": 800_000,
                "last_attempt_at": 900_000,
                "rate_limit_until": 950_000,
                "stale_reason": "rate limited" },
            "apps": [{ "id": "picket", "label": "Picket",
                "installed": true, "installed_version": "1.3.0",
                "latest_version": "1.4.0", "patch_at": 123,
                "last_updated_at": 456,
                "update_state": "update-owed",
                "rollback_available": true,
                "previous_version": "1.2.0" }],
        }).to_string()).unwrap();
        let lr = read_lr_state(Some(&base), 1_000_000);
        assert_eq!(lr["installed"], true);
        assert_eq!(lr["lr_version"], "0.2.0");
        assert_eq!(lr["age_secs"], 100_000);
        assert_eq!(lr["stale"], true);
        assert_eq!(lr["catalog_stale"], true);
        assert_eq!(lr["catalog"]["age_secs"], 200_000);
        assert_eq!(lr["apps"][0]["rollback_available"], true);
        let (installed, iv, latest) = app_versions("picket", &lr);
        assert_eq!(installed, Some(true));
        assert_eq!(iv.as_deref(), Some("1.3.0"));
        assert_eq!(latest.as_deref(), Some("1.4.0"));
        // Missing state: explicit not-installed + stale.
        let none = read_lr_state(None, 1_000_000);
        assert_eq!(none["installed"], false);
        assert_eq!(none["stale"], true);
        let _ = std::fs::remove_dir_all(&dir);
    }


    #[test]
    fn lr_fresh_state_catalog_stale_only() {
        // Heartbeating state + rate-limited catalog:
        // stale=false, catalog_stale=true (2026-12-30).
        let (dir, root) = temp_root("lrfresh");
        let base = root.documents[0].join("Launching Reality");
        std::fs::create_dir_all(&base).unwrap();
        std::fs::write(base.join("state.json"), json!({
            "schema": 1, "generated_at": 999_940,
            "lr_version": "0.1.0",
            "catalog": { "last_success_at": 800_000,
                "stale_reason": "rate limited" },
            "apps": [],
        }).to_string()).unwrap();
        let lr = read_lr_state(Some(&base), 1_000_000);
        assert_eq!(lr["installed"], true);
        assert_eq!(lr["stale"], false);
        assert_eq!(lr["catalog_stale"], true);
        assert_eq!(lr["stale_reason"], Value::Null);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn lr_discovery_state_dir_outranks_empty_and_exe_fallback() {
        let (dir, mut root) = temp_root("lrdisco");
        // Empty newer dir in first Documents candidate,
        // real state in second (redirected) candidate.
        let empty = root.documents[0].join("Launching Reality");
        std::fs::create_dir_all(&empty).unwrap();
        let real_docs = dir.join("RedirectedDocs");
        let real = real_docs.join("Launching Reality");
        std::fs::create_dir_all(&real).unwrap();
        std::fs::write(real.join("state.json"), "{}").unwrap();
        root.documents.push(real_docs);
        assert_eq!(lr_base_dir_for(&[root.clone()], false, None),
            Some(real));
        // No state dir anywhere but exe installed: base is
        // the Documents base, installed=true, state missing.
        let (dir2, root2) = temp_root("lrexe");
        let exe_dir = root2.local.join("Programs")
            .join("Launching Reality");
        std::fs::create_dir_all(&exe_dir).unwrap();
        std::fs::write(
            exe_dir.join("Launching Reality.exe"), b"MZ").unwrap();
        assert!(lr_exe_installed_for(&[root2.clone()],
            false, None));
        let base = lr_base_dir_for(&[root2], false, None)
            .unwrap();
        let lr = read_lr_state_ex(Some(&base), 1_000_000, true);
        assert_eq!(lr["installed"], true);
        assert_eq!(lr["state_present"], false);
        assert_eq!(
            expand_profile_vars(
                r"%USERPROFILE%\Documents",
                Path::new(r"C:\Users\someone")),
            PathBuf::from(r"C:\Users\someone\Documents"));
        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_dir_all(&dir2);
    }

    #[test]
    fn lr_macos_app_support_only_never_documents() {
        // root.roaming stands in for ~/Library/Application
        // Support, as own_profile_roots resolves it on Mac.
        let (dir, root) = temp_root("lrmac");
        let app_base = lr_app_support_base(&root);
        let docs_base = root.documents[0]
            .join("Launching Reality");
        std::fs::create_dir_all(&app_base).unwrap();
        std::fs::create_dir_all(&docs_base).unwrap();
        // Both publish: Application Support wins even
        // though the Documents copy is newer — Documents
        // is not consulted at all once new state exists.
        std::fs::write(app_base.join("state.json"), "{}")
            .unwrap();
        std::fs::write(docs_base.join("state.json"), "{}")
            .unwrap();
        assert_eq!(lr_base_dir_for(&[root.clone()], true, None),
            Some(app_base.clone()));
        // Log candidate follows the same preference.
        let lr = fleet_app("launching-reality").unwrap();
        assert_eq!(candidate_paths_for(lr, &root, true),
            vec![app_base.join("launching-reality.log")]);
        // Windows behavior unchanged: Documents wins,
        // roaming is not an LR base.
        assert_eq!(lr_base_dir_for(&[root.clone()], false, None),
            Some(docs_base.clone()));
        assert_eq!(candidate_paths_for(lr, &root, false),
            vec![docs_base.join("launching-reality.log")]);

        // Only Documents publishes (pre-migration shape):
        // macOS still never looks there. The existing
        // Application Support dir is the base, and the
        // log candidate stays in Application Support.
        std::fs::remove_file(app_base.join("state.json"))
            .unwrap();
        assert_eq!(lr_base_dir_for(&[root.clone()], true, None),
            Some(app_base.clone()));
        assert_eq!(candidate_paths_for(lr, &root, true),
            vec![app_base.join("launching-reality.log")]);

        // Neither publishes but both dirs exist: commands
        // go to Application Support, where migrated LR
        // reads them.
        std::fs::remove_file(docs_base.join("state.json"))
            .unwrap();
        assert_eq!(lr_base_dir_for(&[root.clone()], true, None),
            Some(app_base.clone()));
        // An Application Support log alone also pins the
        // log candidate there.
        std::fs::write(app_base.join("launching-reality.log"),
            "mac log\n").unwrap();
        assert_eq!(candidate_paths_for(lr, &root, true),
            vec![app_base.join("launching-reality.log")]);
        let _ = std::fs::remove_dir_all(&dir);

        // Installed bundle, no base anywhere: exe check
        // sees /Applications, and the command base is
        // Application Support (write creates it).
        let (dir2, root2) = temp_root("lrmacbundle");
        let applications = dir2.join("Applications");
        std::fs::create_dir_all(applications
            .join("Launching Reality.app")).unwrap();
        assert!(lr_exe_installed_for(&[root2.clone()], true,
            Some(&applications)));
        assert!(!lr_exe_installed_for(&[root2.clone()], true,
            None));
        assert!(!lr_exe_installed_for(&[root2.clone()], false,
            Some(&applications)));
        let base = lr_base_dir_for(&[root2.clone()], true,
            Some(&applications)).unwrap();
        assert_eq!(base, lr_app_support_base(&root2));
        assert!(!base.exists());
        let (state, _) = write_lr_command(&base, "cmd-mac",
            "refresh", "launching-reality", false, 42).unwrap();
        assert_eq!(state, "queued");
        assert!(base.join("commands").join("cmd-mac.json")
            .exists());
        // Same install shape off-Mac: no bundle check, and
        // no base without a Windows exe.
        assert_eq!(lr_base_dir_for(&[root2], false,
            Some(&applications)), None);
        let _ = std::fs::remove_dir_all(&dir2);
    }

    #[test]
    #[test]
    fn macos_documents_guard_refuses_every_consumer() {
        let docs = Path::new(
            "/Users/x/Documents/Launching Reality/state.json");
        assert!(macos_documents_refused_for(
            docs, "test", true));
        assert!(!macos_documents_refused_for(
            docs, "test", false));
        let support = Path::new(
            "/Users/x/Library/Application Support/Launching Reality/state.json");
        assert!(!macos_documents_refused_for(
            support, "test", true));
        assert_eq!(path_class(docs), "documents");
        assert_eq!(path_class(support), "application-support");
        assert_eq!(path_class(Path::new("/Applications/Homestead.app")),
            "applications");
        // A Documents folder that is not ~/Documents is
        // not TCC-protected and is never refused.
        assert!(!macos_documents_refused_for(
            Path::new("/tmp/x/Documents/state.json"),
            "test", true));
    }

    fn macos_never_constructs_documents_paths() {
        // Guard (2026-12-30 TCC prompt): no macOS fleet
        // path decision may construct a Documents path,
        // for any registry app, even when the root still
        // lists a Documents candidate.
        let (dir, root) = temp_root("macguard");
        assert!(own_profile_roots_for(true).iter()
            .all(|r| r.documents.is_empty()));
        for app in FLEET_APPS {
            for path in candidate_paths_for(app, &root, true) {
                assert!(!is_documents_path(&path),
                    "{} macOS candidate is a Documents path: {}",
                    app.slug, path.display());
            }
        }
        // Mastering/Leveling macOS logs are Application
        // Support, matching where those apps now write.
        let mastering = fleet_app("masteringreality").unwrap();
        assert_eq!(candidate_paths_for(mastering, &root, true),
            vec![root.roaming.join("Mastering Reality")
                .join("mastering-reality.log")]);
        let leveling = fleet_app("levelingreality").unwrap();
        assert_eq!(candidate_paths_for(leveling, &root, true),
            vec![root.roaming.join("Leveling Reality")
                .join("leveling-reality.log")]);
        // Only a Documents LR base exists: macOS finds
        // no base at all rather than statting it.
        let docs_base = root.documents[0]
            .join("Launching Reality");
        std::fs::create_dir_all(&docs_base).unwrap();
        std::fs::write(docs_base.join("state.json"), "{}")
            .unwrap();
        assert!(lr_base_dirs_for(&[root.clone()], true)
            .iter().all(|p| !is_documents_path(p)));
        assert_eq!(lr_base_dir_for(&[root.clone()], true, None),
            None);
        // Selection logging labels: source + age bucket
        // are pure and name the stale/absent transition.
        assert_eq!(lr_base_source(
            Some(Path::new(
                "/Users/x/Library/Application Support/Launching Reality")),
            true), "application_support");
        assert_eq!(lr_base_source(
            Some(Path::new("/Users/x/Documents/Launching Reality")),
            true), "documents");
        assert_eq!(lr_state_age_bucket(None), "absent");
        assert_eq!(lr_state_age_bucket(Some(60)), "fresh");
        assert_eq!(lr_state_age_bucket(Some(3 * 3600)), "stale");
        // Presence on macOS derives ~/Applications from
        // Application Support, not a Documents parent.
        assert_eq!(app_presence_evidence_for(
            mastering, &[root], true), None);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn mac_flutter_log_candidates_primary_then_legacy() {
        let (dir, mut root) = temp_root("macflutter");
        root.roaming = dir.join("Library")
            .join("Application Support");
        std::fs::create_dir_all(&root.roaming).unwrap();
        for (slug, primary, legacy, file) in [
            ("papertrail", "com.example.papertrailFlutter",
             "papertrail_flutter",
             "papertrail_diagnostics.log"),
            ("filenamerai", "com.example.filenamerFlutter",
             "filenamer_flutter",
             "filenamer_diagnostics.log"),
        ] {
            let app = fleet_app(slug).unwrap();
            let cands = candidate_paths_for(app, &root, true);
            assert_eq!(cands, vec![
                root.roaming.join(primary).join(file),
                root.roaming.join("com.example")
                    .join(legacy).join(file)], "{slug}");
            // Windows keeps the Roaming shape only.
            assert_eq!(candidate_paths_for(app, &root, false),
                vec![cands[1].clone()], "{slug}");
            // Legacy alone is found (fallback); once the
            // primary exists it wins even if legacy was
            // written later — priority, not mtime.
            std::fs::create_dir_all(
                cands[1].parent().unwrap()).unwrap();
            std::fs::write(&cands[1], "legacy\n").unwrap();
            assert_eq!(find_app_log_for(
                app, &[root.clone()], true),
                Some(cands[1].clone()), "{slug}");
            std::fs::create_dir_all(
                cands[0].parent().unwrap()).unwrap();
            std::fs::write(&cands[0], "primary\n")
                .unwrap();
            std::fs::write(&cands[1], "legacy newer\n")
                .unwrap();
            assert_eq!(find_app_log_for(
                app, &[root.clone()], true),
                Some(cands[0].clone()), "{slug}");
            assert_eq!(log_source_label(&cands[0]),
                format!("{primary}/{file}"));
        }
        // Header provenance + stale warning (pure).
        let app = fleet_app("papertrail").unwrap();
        let now = 2_000_000_000u64;
        let (text, _, _) = app_log_text_with_source(
            app, "BOSS MAC", "2026-12-30 22:00:00",
            Some("0.3.0"), Some("0.3.0"), "ran\n", 120,
            Some("com.example.papertrailFlutter/papertrail_diagnostics.log"),
            Some(now - 3 * 24 * 3600), now);
        assert!(text.contains(
            "log_source=com.example.papertrailFlutter/papertrail_diagnostics.log"), "{text}");
        assert!(text.contains(&format!(
            "log_mtime_epoch={}", now - 3 * 24 * 3600)));
        assert!(text.contains("log_age_s=259200"));
        assert!(text.contains("log_stale=true"));
        assert!(text.contains("WARNING: log is stale"));
        let (fresh, _, _) = app_log_text_with_source(
            app, "BOSS MAC", "2026-12-30 22:00:00",
            None, None, "ran\n", 120, Some("x/y.log"),
            Some(now - 60), now);
        assert!(fresh.contains("log_stale=false"));
        assert!(!fresh.contains("WARNING: log is stale"));
        assert!(log_is_stale(Some(now - LOG_STALE_SECS - 1),
            now));
        assert!(!log_is_stale(None, now));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn lr_crash_log_beside_found_log() {
        let (dir, root) = temp_root("lrcrash");
        let base = if cfg!(target_os = "macos") {
            lr_app_support_base(&root)
        } else {
            root.documents[0].join("Launching Reality")
        };
        std::fs::create_dir_all(&base).unwrap();
        std::fs::write(base.join("launching-reality.log"),
            "main log\n").unwrap();
        std::fs::write(base.join("launching-reality-crash.log"),
            "crash details\n").unwrap();
        let lr = fleet_app("launching-reality").unwrap();
        let raw = fetch_app_log_raw(lr, &[root], 50).unwrap();
        assert!(raw.contains("main log"), "{raw}");
        assert!(raw.contains("crash details"), "{raw}");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn lr_repo_ids_map_to_slugs() {
        // Real LR state.json shape (schema 1): id is the
        // GitHub repo name, rollback_version (not
        // previous_version), installed_patch_at present.
        let (dir, root) = temp_root("lrids");
        let base = root.documents[0].join("Launching Reality");
        std::fs::create_dir_all(&base).unwrap();
        let app = |id: &str, label: &str, iv: &str| json!({
            "id": id, "label": label, "installed": true,
            "installed_version": iv, "latest_version": iv,
            "patch_at": 111, "installed_patch_at": 100,
            "last_updated_at": 222, "update_state": "current",
            "force_backoff": null, "rollback_available": true,
            "rollback_version": "0.0.9", "busy": "", "note": "",
            "latest_fingerprint": "App-Setup.exe@2026-12-30 size=1 digest=abc",
            "android_fingerprint": "App.apk|42|2026-12-30T21:20:00Z|sha256:abc",
            "android_variants": [
                "App.apk|42|2026-12-30T21:20:00Z|sha256:abc",
                "App-arm64.apk|40|2026-12-30T21:20:00Z|sha256:def"],
            "android_patch_at": 998_000,
            "catalog_verified_at": 999_000,
            "catalog_feed_at": 998_500,
            "download_path":
                "fallback no-cached-base; full 123 bytes",
        });
        std::fs::write(base.join("state.json"), json!({
            "schema": 1, "schema_version": 1,
            "generated_at": 999_000, "lr_version": "0.1.0",
            "catalog": { "last_success_at": 999_000 },
            "updates_owed_count": 0,
            "apps": [
                app("Homestead", "Homestead", "2.11.0"),
                app("Picket", "Picket", "1.3.0"),
                app("LaunchingReality", "Launching Reality", "0.1.0"),
                app("UtilityCloset", "Utility Closet", "1.2.6"),
                app("PhotoCraftExpress", "PhotoCraft Express", "0.2.11"),
            ],
        }).to_string()).unwrap();
        let lr = read_lr_state(Some(&base), 1_000_000);
        assert_eq!(lr["updates_owed_count"], 0);
        let catalog = catalog_json(&[root.clone()], &lr);
        let by_id = |id: &str| catalog.iter()
            .find(|a| a["id"] == id).unwrap().clone();
        for (slug, iv) in [("homestead", "2.11.0"),
                           ("picket", "1.3.0"),
                           ("utilitycloset", "1.2.6"),
                           ("photocraft", "0.2.11")] {
            let a = by_id(slug);
            assert_eq!(a["installed"], true, "{slug}");
            assert_eq!(a["installed_version"], iv, "{slug}");
            assert_eq!(a["latest_version"], iv, "{slug}");
            assert_eq!(a["patch_at"], 111, "{slug}");
            assert_eq!(a["installed_patch_at"], 100, "{slug}");
            assert_eq!(a["last_updated_at"], 222, "{slug}");
            assert_eq!(a["previous_version"], "0.0.9", "{slug}");
            // Raw LR side passes through for Companion
            // discrepancy logging.
            assert_eq!(a["lr_installed"], true, "{slug}");
            assert!(a["latest_fingerprint"].as_str()
                .unwrap().contains("digest=abc"), "{slug}");
            // Phone verdict facts pass through untouched.
            assert_eq!(a["android_fingerprint"],
                "App.apk|42|2026-12-30T21:20:00Z|sha256:abc",
                "{slug}");
            assert_eq!(a["android_patch_at"], 998_000, "{slug}");
            assert_eq!(a["android_variants"].as_array()
                .unwrap().len(), 2, "{slug}");
            assert!(a["android_variants"][1].as_str().unwrap()
                .starts_with("App-arm64.apk|40|"), "{slug}");
            assert_eq!(a["catalog_verified_at"], 999_000,
                       "{slug}");
            assert_eq!(a["catalog_feed_at"], 998_500, "{slug}");
            // LR download_path passes through normalize +
            // catalog so Companion can show delta/full.
            assert_eq!(a["download_path"],
                "fallback no-cached-base; full 123 bytes",
                "{slug}");
        }
        // LR self tile from its own state.
        let lr_tile = by_id("launching-reality");
        assert_eq!(lr_tile["installed"], true);
        assert_eq!(lr_tile["installed_version"], "0.1.0");
        assert_eq!(lr_tile["latest_version"], "0.1.0");
        assert_eq!(lr_tile["patch_at"], 111);
        // Every slug maps to its exact LR repo id.
        let table: Vec<(&str, &str)> = FLEET_APPS.iter()
            .map(|a| (a.slug, a.lr_id)).collect();
        assert_eq!(table, vec![
            ("homestead", "Homestead"),
            ("picket", "Picket"),
            ("launching-reality", "LaunchingReality"),
            ("utilitycloset", "UtilityCloset"),
            ("masteringreality", "MasteringReality"),
            ("papertrail", "PaperTrail"),
            ("filenamerai", "FileNamerAI"),
            ("levelingreality", "LevelingReality"),
            ("photocraft", "PhotoCraftExpress"),
            ("toolbox", "Toolbox"),
            ("lumpiacraft", "Lumpiacraft"),
            ("companion", "HomesteadCompanion"),
        ]);
        for app in FLEET_APPS {
            assert_eq!(lr_command_app(app.slug, &lr), app.lr_id,
                "{}", app.slug);
        }
        // Command ids translate slug -> repo id LR resolves.
        assert_eq!(lr_command_app("launching-reality", &lr),
                   "LaunchingReality");
        assert_eq!(lr_command_app("photocraft", &lr),
                   "PhotoCraftExpress");
        assert_eq!(lr_command_app("picket", &lr), "Picket");
        // Targeted check-updates ids: phone slugs land on
        // the repo ids LR resolves.
        assert_eq!(lr_command_app("toolbox", &lr), "Toolbox");
        assert_eq!(lr_command_app("companion", &lr),
                   "HomesteadCompanion");
        for slug in ["toolbox", "photocraft", "companion"] {
            assert!(platform_reject("check-updates", slug,
                                    &lr).is_none(), "{slug}");
            assert!(valid_action_app(slug, &lr), "{slug}");
        }
        // Icon: thumbnail preferred, fingerprint stable.
        let thumbs = base.join("cache").join("icons")
            .join("thumbs");
        std::fs::create_dir_all(&thumbs).unwrap();
        std::fs::write(thumbs.join("Picket-144-0123456789abcdef.png"),
            b"\x89PNG\r\n\x1a\nrest").unwrap();
        let picket = fleet_app("picket").unwrap();
        assert!(icon_fingerprint(&base, picket).is_some());
        // LR's menu-bar template thumb must never be served
        // as the app icon (blank tile, 2026-12-30).
        std::fs::write(thumbs.join(
            "LaunchingReality-tray-44-0123456789abcdef.png"),
            b"\x89PNG\r\n\x1a\ntray").unwrap();
        assert!(icon_b64(&base,
            fleet_app("launching-reality").unwrap()).is_none());
        std::fs::write(thumbs.join(
            "LaunchingReality-144-0123456789abcdef.png"),
            b"\x89PNG\r\n\x1a\nreal-icon-bytes").unwrap();
        assert!(icon_b64(&base,
            fleet_app("launching-reality").unwrap()).is_some());
        assert!(icon_b64(&base, picket).is_some());
        assert!(icon_b64(&base,
            fleet_app("toolbox").unwrap()).is_none());
        // Companion tile maps to Homestead's cached icon
        // (LR never caches HomesteadCompanion).
        let icons = base.join("cache").join("icons");
        std::fs::write(icons.join("Homestead.png"),
            b"\x89PNG\r\n\x1a\nhomestead-icon").unwrap();
        assert!(icon_b64(&base,
            fleet_app("companion").unwrap()).is_some());
        // Multi-base: icon in the second base is found
        // and fingerprinted; a non-PNG candidate is
        // never advertised.
        let empty = dir.join("empty-base");
        std::fs::create_dir_all(&empty).unwrap();
        let bases = vec![empty.clone(), base.clone()];
        assert!(icon_b64_in(&bases, picket).is_some());
        assert!(icon_fingerprint_in(&bases, picket).is_some());
        std::fs::write(icons.join("Toolbox.png"),
            b"not a png at all").unwrap();
        assert!(icon_fingerprint_in(&bases,
            fleet_app("toolbox").unwrap()).is_none());
        assert!(icon_b64_in(&bases,
            fleet_app("toolbox").unwrap()).is_none());
        // Homestead's own log meta in the catalog: real
        // source/mtime when diagnostics.log exists.
        let hs_dir = root.roaming.join("Homestead");
        std::fs::create_dir_all(&hs_dir).unwrap();
        std::fs::write(hs_dir.join("diagnostics.log"),
            "line\n").unwrap();
        let catalog = catalog_json(&[root.clone()], &lr);
        let hs = catalog.iter()
            .find(|a| a["id"] == "homestead").unwrap();
        assert_eq!(hs["log_source"],
            "Homestead/diagnostics.log");
        assert!(hs["log_mtime"].as_u64().is_some());
        assert!(hs["log_size"].as_u64().is_some());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn delta_pull_and_rotation() {
        let (dir, root) = temp_root("delta");
        let log = root.roaming.join("app.log");
        std::fs::write(&log, "one\ntwo\n").unwrap();
        let (text, next, rotated) =
            read_delta(&log, 0, 1024).unwrap();
        assert_eq!(text, "one\ntwo\n");
        assert_eq!(next, 8);
        assert!(!rotated);
        std::fs::write(&log, "one\ntwo\nthree\n").unwrap();
        let (text, next, rotated) =
            read_delta(&log, next, 1024).unwrap();
        assert_eq!(text, "three\n");
        assert_eq!(next, 14);
        assert!(!rotated);
        // Rotation: file replaced smaller, offset past EOF.
        std::fs::write(&log, "new\n").unwrap();
        let (text, next, rotated) =
            read_delta(&log, 14, 1024).unwrap();
        assert_eq!(text, "new\n");
        assert_eq!(next, 4);
        assert!(rotated);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn gzip_roundtrip_and_cache_hits() {
        let text = "log line token=<redacted>\n".repeat(200);
        let encoded = gzip_b64(&text).unwrap();
        assert!(encoded.len() < text.len());
        assert_eq!(gunzip_b64(&encoded).unwrap(), text);
        let (dir, root) = temp_root("cache");
        let log = root.roaming.join("cached.log");
        std::fs::write(&log, "alpha\n").unwrap();
        assert_eq!(read_tail_cached(&log, 1024).unwrap(),
                   "alpha\n");
        // Same stamp: cache serves; changed file: re-read.
        std::fs::write(&log, "alpha\nbeta\n").unwrap();
        assert_eq!(read_tail_cached(&log, 1024).unwrap(),
                   "alpha\nbeta\n");
        // LR state cache: ages recomputed, parse reused.
        let base = root.documents[0].join("Launching Reality");
        std::fs::create_dir_all(&base).unwrap();
        std::fs::write(base.join("state.json"), json!({
            "schema": 1, "generated_at": 1000,
            "lr_version": "0.2.0", "catalog": {}, "apps": [],
        }).to_string()).unwrap();
        let a = read_lr_state_cached(Some(&base), 1100);
        let b = read_lr_state_cached(Some(&base), 2000);
        assert_eq!(a["age_secs"], 100);
        assert_eq!(b["age_secs"], 1000);
        assert_eq!(b["lr_version"], "0.2.0");
        let _ = std::fs::remove_dir_all(&dir);
    }


    #[test]
    fn presence_bundle_exe_log_and_lr_verdicts() {
        // Pure verdict table.
        assert_eq!(presence_verdict(Some(false),
            Some("app_bundle"), true, false),
            (Some(true), "installed", "app_bundle"));
        assert_eq!(presence_verdict(None,
            Some("executable"), false, false).0, Some(true));
        assert_eq!(presence_verdict(Some(true), None,
            false, false),
            (Some(true), "installed", "launching_reality"));
        // Log-only: unknown, never not-installed — even
        // when LR explicitly said false.
        assert_eq!(presence_verdict(Some(false), None,
            true, false), (None, "unknown", "log"));
        assert_eq!(presence_verdict(None, None, true, false),
            (None, "unknown", "log"));
        assert_eq!(presence_verdict(Some(false), None,
            false, false),
            (Some(false), "not_installed", "launching_reality"));
        assert_eq!(presence_verdict(None, None, false, false),
            (None, "unknown", "none"));
        assert_eq!(presence_verdict(None, None, false, true),
            (Some(true), "installed", "self"));

        // Mac shape: no LR state, File Namer AI bundle in
        // ~/Applications + log present; Leveling Reality
        // log only. Neither may read not-installed.
        let (dir, mut root) = temp_root("presence");
        // Mac-shaped roaming so ~/Applications derives
        // from Application Support on a Mac host too.
        root.roaming = dir.join("Library")
            .join("Application Support");
        std::fs::create_dir_all(&root.roaming).unwrap();
        let apps = dir.join("Applications");
        std::fs::create_dir_all(
            apps.join("FileNamerAI.app")).unwrap();
        let fn_dir = root.roaming.join("com.example")
            .join("filenamer_flutter");
        std::fs::create_dir_all(&fn_dir).unwrap();
        std::fs::write(fn_dir.join("filenamer_diagnostics.log"),
            "ran\n").unwrap();
        for lr_dir in [
            root.documents[0].join("Leveling Reality"),
            root.roaming.join("Leveling Reality"),
        ] {
            std::fs::create_dir_all(&lr_dir).unwrap();
            std::fs::write(lr_dir.join("leveling-reality.log"),
                "ran\n").unwrap();
        }
        // Windows exe evidence for Picket.
        let picket_exe = root.local.join("Programs")
            .join("Picket");
        std::fs::create_dir_all(&picket_exe).unwrap();
        std::fs::write(picket_exe.join("Picket.exe"), b"MZ")
            .unwrap();
        let no_lr = read_lr_state(None, 1_000_000);
        let catalog = catalog_json(&[root.clone()], &no_lr);
        let by_id = |id: &str| catalog.iter()
            .find(|a| a["id"] == id).unwrap().clone();
        let f = by_id("filenamerai");
        assert_eq!(f["installed"], true);
        assert_eq!(f["presence"], "installed");
        assert_eq!(f["presence_source"], "app_bundle");
        assert_eq!(f["log_state"], "available");
        let l = by_id("levelingreality");
        assert!(l["installed"].is_null());
        assert_eq!(l["presence"], "unknown");
        assert_eq!(l["presence_source"], "log");
        let pk = by_id("picket");
        assert_eq!(pk["installed"], true);
        assert_eq!(pk["presence_source"], "executable");
        // Homestead self-proof without LR.
        assert_eq!(by_id("homestead")["installed"], true);
        assert_eq!(by_id("homestead")["presence_source"],
            "self");
        // No evidence, no LR: unknown, not not-installed.
        let uc = by_id("utilitycloset");
        assert!(uc["installed"].is_null());
        assert_eq!(uc["presence"], "unknown");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn known_latest_kept_without_live_lr_state() {
        // Entry carries latest but the state flag is absent
        // (stale/absent LR): latest must not be blanked.
        let lr = json!({
            "state_present": false,
            "apps": [{ "id": "Picket", "label": "Picket",
                "installed": true, "installed_version": "1.3.0",
                "latest_version": "1.4.0" }],
        });
        let (_, iv, latest) = app_versions("picket", &lr);
        assert_eq!(iv.as_deref(), Some("1.3.0"));
        assert_eq!(latest.as_deref(), Some("1.4.0"));
    }

    #[test]
    fn lr_catalog_authority_freshness() {
        let now = 1_000_000u64;
        let mk = |gen: u64, cat: u64, stale: Value,
                  state: &str| json!({
            "state_present": true, "generated_at": gen,
            "catalog": { "last_success_at": cat,
                "stale_reason": stale },
            "apps": [{ "id": "Homestead",
                "label": "Homestead",
                "update_state": state }],
        });
        // Fresh + current/owed: defer.
        assert_eq!(lr_catalog_authority(
            &mk(now - 60, now - 300, Value::Null, "current"),
            now).as_deref(), Some("current"));
        assert!(lr_catalog_authority(
            &mk(now - 60, now - 300, Value::Null,
                "update-owed"), now).is_some());
        // Boundaries: 20 min state / 30 min catalog.
        assert!(lr_catalog_authority(
            &mk(now - 1200, now - 1800, Value::Null,
                "current"), now).is_some());
        assert!(lr_catalog_authority(
            &mk(now - 1201, now - 300, Value::Null,
                "current"), now).is_none());
        assert!(lr_catalog_authority(
            &mk(now - 60, now - 1801, Value::Null,
                "current"), now).is_none());
        // Stale reason, unknown state, absent state: no.
        assert!(lr_catalog_authority(
            &mk(now - 60, now - 300, json!("rate limited"),
                "current"), now).is_none());
        assert!(lr_catalog_authority(
            &mk(now - 60, now - 300, Value::Null, "unknown"),
            now).is_none());
        assert!(lr_catalog_authority(
            &read_lr_state(None, now), now).is_none());
        // No Homestead entry: no deferral.
        let mut no_entry = mk(now - 60, now - 300,
            Value::Null, "current");
        no_entry["apps"] = json!([]);
        assert!(lr_catalog_authority(&no_entry, now).is_none());
    }

    #[test]
    #[test]
    fn platform_reject_refuses_incompatible() {
        let lr = json!({"apps": [{
            "id": "Picket", "label": "Picket",
            "platform_supported": false,
            "platform_reason": "Windows only"}]});
        assert_eq!(platform_reject("install", "picket", &lr)
            .as_deref(), Some("Windows only"));
        assert!(platform_reject("check-updates",
            "picket", &lr).is_none());
        let lr2 = json!({"apps": [{
            "id": "Picket", "label": "Picket"}]});
        assert!(platform_reject("install", "picket", &lr2)
            .is_none());
    }

    #[test]
    fn lr_action_allowlist_idempotent_confirm() {
        let (dir, root) = temp_root("lraction");
        let base = root.documents[0].join("Launching Reality");
        std::fs::create_dir_all(&base).unwrap();
        assert!(LR_ACTIONS.contains(&"update"));
        assert!(!LR_ACTIONS.contains(&"shell"));
        assert!(lr_action_needs_confirm("uninstall"));
        assert!(lr_action_needs_confirm("force"));
        assert!(!lr_action_needs_confirm("update"));
        for a in ["reinstall", "check-updates",
                  "auto-update-on", "auto-update-off",
                  "always-force-on", "always-force-off"] {
            assert!(LR_ACTIONS.contains(&a), "{a}");
        }
        assert!(lr_action_needs_confirm("always-force-on"));
        assert!(lr_action_needs_confirm("reinstall"));
        assert!(lr_action_needs_confirm("close"));
        // Long UAC outcome detail is not label-truncated.
        let long = "x".repeat(300);
        assert_eq!(clean_str_n(&json!(long), 1000)
            .unwrap().len(), 300);
        // Notes keep line breaks, drop other controls.
        assert_eq!(clean_text(&json!("a\nb\u{7}c"), 4000)
            .unwrap(), "a\nbc");
        assert!(valid_command_id("abc-123_X.y"));
        for bad in ["../x", "a/b", "", ".hidden", "a..b"] {
            assert!(!valid_command_id(bad), "{bad:?}");
        }
        let (state, existing) = write_lr_command(
            &base, "cmd-1", "update", "picket", false, 42).unwrap();
        assert_eq!((state.as_str(), existing), ("queued", false));
        // Same id + same action/app: idempotent, no rewrite.
        let (state, existing) = write_lr_command(
            &base, "cmd-1", "update", "picket", false, 43).unwrap();
        assert_eq!((state.as_str(), existing), ("queued", true));
        // Same id, different action: conflict.
        assert_eq!(write_lr_command(
            &base, "cmd-1", "uninstall", "picket", true, 44)
            .unwrap_err(), "id_conflict");
        assert_eq!(lr_status(Some(&base), "cmd-1")["state"],
            "queued");
        assert_eq!(lr_status(Some(&base), "nope")["state"],
            "unknown");
        // Result lands, UAC state passes through honestly.
        std::fs::create_dir_all(base.join("results")).unwrap();
        std::fs::write(base.join("results").join("cmd-1.json"),
            json!({ "id": "cmd-1", "state": "uac_needed",
                "detail": "approve the prompt on the desktop",
                "relaunch": false, "finished_at": 99 })
            .to_string()).unwrap();
        let status = lr_status(Some(&base), "cmd-1");
        assert_eq!(status["state"], "uac_needed");
        // App validation: registry or LR-advertised only.
        let lr = json!({ "apps": [{ "id": "custom-app" }] });
        assert!(valid_action_app("picket", &lr));
        assert!(valid_action_app("custom-app", &lr));
        assert!(!valid_action_app("../evil", &lr));
        assert!(!valid_action_app("not-advertised", &lr));
        let _ = std::fs::remove_dir_all(&dir);
    }
}

// ---- Send to phone (desktop -> paired Companion) ----

/// Phone-command allowlist, re-validated here and again on
/// the phone: only Shawn's Android/web fleet apps, APK only
/// from that repo's GitHub release with a SHA-256 digest.
pub fn valid_phone_command(cmd: &Value) -> bool {
    let repo = cmd["repo"].as_str().unwrap_or("");
    let kind = cmd["kind"].as_str().unwrap_or("");
    let url = cmd["url"].as_str().unwrap_or("");
    if !valid_command_id(cmd["id"].as_str().unwrap_or("")) {
        return false;
    }
    match (repo, kind) {
        ("Toolbox" | "PhotoCraftExpress" | "Homestead", "apk") =>
            url.starts_with(&format!(
                "https://github.com/shawnrodis/{repo}/releases/download/"))
            && url.ends_with(".apk")
            && cmd["size"].as_u64().unwrap_or(0) > 0
            && cmd["digest"].as_str()
                .and_then(|d| d.strip_prefix("sha256:"))
                .map(|d| d.len() == 64
                    && d.chars().all(|c| c.is_ascii_hexdigit()))
                .unwrap_or(false),
        ("Toolbox" | "Lumpiacraft", "web") =>
            url.starts_with(&format!(
                "https://shawnrodis.github.io/{repo}/")),
        // Reverse manage: open/uninstall prompt on the
        // phone; status is a read-only fleet report.
        ("Toolbox" | "PhotoCraftExpress" | "Homestead",
         "open" | "uninstall" | "status") => true,
        ("Lumpiacraft", "status") => true,
        _ => false,
    }
}

pub fn valid_phone_result(id: &str, repo: &str, state: &str)
    -> bool {
    valid_command_id(id)
        && matches!(repo, "Toolbox" | "PhotoCraftExpress"
            | "Homestead" | "Lumpiacraft")
        && matches!(state, "prompted" | "confirmed"
            | "declined" | "installed" | "failed" | "unpaired"
            | "opened" | "uninstalled"
            | "uninstall-prompted" | "status")
}

fn lr_phone_base() -> Option<PathBuf> {
    lr_base_dir(&profile_roots(false))
}

pub fn write_phone_result(body: &Value) -> Result<(), String> {
    let base = lr_phone_base()
        .ok_or("Launching Reality not found")?;
    let dir = base.join("phone-results");
    std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
    let id = body["id"].as_str().unwrap_or("phone");
    // Status reports carry the phone fleet rows; pass
    // only the allowlisted fields, capped.
    let apps: Vec<Value> = body["apps"].as_array()
        .map(|rows| rows.iter().take(8).map(|r| json!({
            "repo": clean_str_n(&r["repo"], 40),
            "package": clean_str_n(&r["package"], 80),
            "installed": r["installed"].as_bool(),
            "version": clean_str_n(&r["version"], 40),
            "build": r["build"].as_u64(),
            "launchable": r["launchable"].as_bool(),
            "web_only": r["web_only"].as_bool(),
        })).collect()).unwrap_or_default();
    let clean = json!({
        "id": id,
        "repo": body["repo"].as_str().unwrap_or(""),
        "state": body["state"].as_str().unwrap_or(""),
        "detail": body["detail"].as_str().unwrap_or("")
            .chars().filter(|c| !c.is_control())
            .take(300).collect::<String>(),
        "apps": apps,
    });
    std::fs::write(dir.join(format!("{id}.json")),
        clean.to_string()).map_err(|e| e.to_string())
}

/// Watch LR phone-commands and forward each once to the
/// paired phone. Unpaired/unreachable writes an honest
/// result LR logs; the command is consumed either way so
/// it never loops. Runs in the GUI process (LR is a GUI
/// app too); pairing token is read live each pass.
pub fn spawn_phone_command_watcher(
    phone: crate::power::PhoneAddr,
    token: std::sync::Arc<std::sync::RwLock<String>>,
) {
    std::thread::spawn(move || {
        let mut unpaired_logged = false;
        let mut pairing_written: Option<(bool, u64)> = None;
        loop {
            std::thread::sleep(
                std::time::Duration::from_secs(3));
            let Some(base) = lr_phone_base() else { continue };
            // Publish pairing state for Launching Reality:
            // fresh + unpaired disables Send to phone there
            // with the reason instead of a silent queue.
            crate::power::refresh_phone_registration(&phone);
            let paired = phone.read().ok()
                .and_then(|s| s.clone()).is_some()
                || token.read().map(|t| !t.is_empty())
                    .unwrap_or(false);
            let now = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_secs()).unwrap_or(0);
            let stale = pairing_written
                .map(|(p, at)| p != paired || now - at >= 60)
                .unwrap_or(true);
            if stale {
                let body = json!({"paired": paired,
                    "updated_at": now}).to_string();
                if std::fs::write(
                    base.join("phone-pairing.json"), body)
                    .is_ok() {
                    pairing_written = Some((paired, now));
                }
            }
            let dir = base.join("phone-commands");
            let Ok(entries) = std::fs::read_dir(&dir)
            else { continue };
            for entry in entries.flatten() {
                let path = entry.path();
                if path.extension().map(|e| e != "json")
                    .unwrap_or(true) { continue; }
                let Ok(text) = std::fs::read_to_string(&path)
                else { continue };
                let cmd: Value = serde_json::from_str(&text)
                    .unwrap_or(Value::Null);
                let _ = std::fs::remove_file(&path);
                let id = cmd["id"].as_str()
                    .unwrap_or("phone").to_string();
                let repo = cmd["repo"].as_str()
                    .unwrap_or("?").to_string();
                if !valid_phone_command(&cmd) {
                    crate::hap::tstat_log(&format!(
                        "phone-send: refused invalid command repo={repo} id={id}"));
                    let _ = write_phone_result(&json!({
                        "id": id, "repo": repo,
                        "state": "failed",
                        "detail": "not an allowlisted verified phone asset"}));
                    continue;
                }
                let tok = token.read()
                    .map(|t| t.clone()).unwrap_or_default();
                let kind = cmd["kind"].as_str()
                    .unwrap_or("").to_string();
                match crate::power::send_app_to_phone(
                    &phone, &tok, &cmd) {
                    Ok((detail, body)) => {
                        unpaired_logged = false;
                        crate::hap::tstat_log(&format!(
                            "phone-send: {repo} kind={kind} {detail}"));
                        let detail = if kind == "status" {
                            body["apps"].as_array().map(|rows|
                                rows.iter().map(|r| format!(
                                    "{}={}",
                                    r["repo"].as_str()
                                        .unwrap_or("?"),
                                    if r["installed"].as_bool()
                                        == Some(true) {
                                        format!("v{} build {}",
                                            r["version"].as_str()
                                                .unwrap_or("?"),
                                            r["build"].as_u64()
                                                .unwrap_or(0))
                                    } else {
                                        "not installed".into()
                                    }))
                                    .collect::<Vec<_>>()
                                    .join(", "))
                                .unwrap_or(detail)
                        } else { detail };
                        let _ = write_phone_result(&json!({
                            "id": id, "repo": repo,
                            "state": if kind == "status" {
                                "status" } else { "prompted" },
                            "detail": detail,
                            "apps": body["apps"].clone()}));
                    }
                    Err(detail) => {
                        let unpaired =
                            detail.starts_with("unpaired");
                        if unpaired {
                            if !unpaired_logged {
                                unpaired_logged = true;
                                crate::hap::tstat_log(
                                    "phone-send: no phone paired with Homestead on this computer — Send to phone needs pairing (Companion Accounts tab); commands get an unpaired result until paired");
                            }
                        } else {
                            crate::hap::tstat_log(&format!(
                                "phone-send: {repo} failed: {detail}"));
                        }
                        let _ = write_phone_result(&json!({
                            "id": id, "repo": repo,
                            "state": if unpaired {
                                "unpaired" } else { "failed" },
                            "detail": detail}));
                    }
                }
            }
        }
    });
}
