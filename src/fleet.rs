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
//! metadata only, never filesystem paths.
//!
//! Launching Reality (LR) contract, shared with the LR app:
//! state at `<Documents>/Launching Reality/state.json`
//! (schema 1), commands written atomically to
//! `commands/<id>.json`, results read from
//! `results/<id>.json`. Actions are an allowlist; there is
//! no arbitrary-shell path anywhere in this module. Relay
//! never carries logs/LR (see outside::relay_allowed).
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
    /// "homestead" | "roaming" | "documents" | "scan" |
    /// "phone_web_only"
    pub kind: &'static str,
}

pub const FLEET_APPS: &[FleetApp] = &[
    FleetApp { slug: "homestead", label: "Homestead", kind: "homestead" },
    FleetApp { slug: "picket", label: "Picket", kind: "roaming" },
    FleetApp { slug: "launching-reality", label: "Launching Reality", kind: "documents" },
    FleetApp { slug: "utilitycloset", label: "Utility Closet", kind: "roaming" },
    FleetApp { slug: "masteringreality", label: "Mastering Reality", kind: "documents" },
    FleetApp { slug: "papertrail", label: "PaperTrail", kind: "scan" },
    FleetApp { slug: "filenamerai", label: "File Namer AI", kind: "scan" },
    FleetApp { slug: "levelingreality", label: "Leveling Reality", kind: "scan" },
    FleetApp { slug: "photocraft", label: "PhotoCraft", kind: "phone_web_only" },
    FleetApp { slug: "toolbox", label: "Toolbox", kind: "phone_web_only" },
    FleetApp { slug: "lumpiacraft", label: "Lumpiacraft", kind: "phone_web_only" },
];

pub fn fleet_app(slug: &str) -> Option<&'static FleetApp> {
    FLEET_APPS.iter().find(|a| a.slug == slug)
}

/// LR remote actions Companion may ask for. Anything else is
/// refused before a command file is ever written.
pub const LR_ACTIONS: &[&str] = &[
    "refresh", "update", "force", "install", "uninstall",
    "open", "close", "update-all", "rollback",
];

/// Actions that destroy or force-replace an install: the
/// request must carry an explicit confirm flag (Companion
/// shows a confirmation dialog naming the app first).
pub fn lr_action_needs_confirm(action: &str) -> bool {
    matches!(action, "uninstall" | "force" | "rollback")
}

/// A user profile's roots. Documents has several candidates
/// (known folder, plain Documents, OneDrive\Documents).
#[derive(Clone, Debug)]
pub struct ProfileRoot {
    pub roaming: PathBuf,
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
                        documents: vec![
                            p.join("Documents"),
                            p.join("OneDrive").join("Documents"),
                        ],
                    });
                }
            }
            if !roots.is_empty() { return roots; }
        }
    }
    own_profile_roots()
}

fn own_profile_roots() -> Vec<ProfileRoot> {
    let roaming = std::env::var_os("APPDATA")
        .map(PathBuf::from)
        .or_else(dirs::config_dir)
        .unwrap_or_default();
    let mut documents: Vec<PathBuf> = Vec::new();
    if let Some(d) = dirs::document_dir() { documents.push(d); }
    if let Some(home) = std::env::var_os("USERPROFILE")
        .map(PathBuf::from).or_else(dirs::home_dir) {
        documents.push(home.join("Documents"));
        documents.push(home.join("OneDrive").join("Documents"));
    }
    documents.dedup();
    vec![ProfileRoot { roaming, documents }]
}

/// Fixed candidate paths for one app under one profile.
/// Every component is a literal from this table.
fn candidate_paths(app: &FleetApp, root: &ProfileRoot) -> Vec<PathBuf> {
    let docs = |rel: &[&str]| -> Vec<PathBuf> {
        root.documents.iter().map(|d| {
            let mut p = d.clone();
            for c in rel { p.push(c); }
            p
        }).collect()
    };
    match app.slug {
        "picket" => vec![root.roaming.join("Picket")
            .join("diagnostics.log")],
        "utilitycloset" => vec![root.roaming.join("UtilityCloset")
            .join("utilitycloset.log")],
        "launching-reality" => docs(&["Launching Reality",
            "launching-reality.log"]),
        "masteringreality" => docs(&["Mastering Reality",
            "mastering-reality.log"]),
        "papertrail" => vec![root.roaming.join("com.example")
            .join("papertrail_flutter")
            .join("papertrail_diagnostics.log")],
        "filenamerai" => vec![root.roaming.join("com.example")
            .join("filenamer_flutter")
            .join("filenamer_diagnostics.log")],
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
    std::fs::metadata(path).ok()
        .filter(|m| m.is_file())
        .and_then(|m| m.modified().ok())
}

/// Newest existing file among fixed candidates across all
/// profiles (service: newest mtime wins across users).
pub fn find_app_log(app: &FleetApp, roots: &[ProfileRoot])
    -> Option<PathBuf> {
    let mut best: Option<(SystemTime, PathBuf)> = None;
    let mut consider = |path: PathBuf| {
        if let Some(t) = mtime(&path) {
            if best.as_ref().map(|(bt, _)| t > *bt)
                .unwrap_or(true) {
                best = Some((t, path));
            }
        }
    };
    for root in roots {
        for path in candidate_paths(app, root) {
            consider(path);
        }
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
        if MARKERS.iter().any(|m| low.contains(m)) {
            return Some(crate::hap::sanitize_log_line(line)
                .chars().take(200).collect());
        }
    }
    None
}

// ---- Launching Reality state ----

/// LR base dir candidates across profiles (Documents\
/// Launching Reality), newest state.json first.
fn lr_base_dirs(roots: &[ProfileRoot]) -> Vec<PathBuf> {
    let mut dirs: Vec<(SystemTime, PathBuf)> = Vec::new();
    for root in roots {
        for d in &root.documents {
            let base = d.join("Launching Reality");
            if base.is_dir() {
                let t = mtime(&base.join("state.json"))
                    .or_else(|| std::fs::metadata(&base)
                        .and_then(|m| m.modified()).ok())
                    .unwrap_or(SystemTime::UNIX_EPOCH);
                dirs.push((t, base));
            }
        }
    }
    dirs.sort_by(|a, b| b.0.cmp(&a.0));
    dirs.dedup_by(|a, b| a.1 == b.1);
    dirs.into_iter().map(|(_, p)| p).collect()
}

/// The LR base dir to read/write: the one with the newest
/// state.json, else the newest existing dir, else None
/// (LR not installed / never run on this computer).
pub fn lr_base_dir(roots: &[ProfileRoot]) -> Option<PathBuf> {
    lr_base_dirs(roots).into_iter().next()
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
    v.as_str().map(|s| s.chars()
        .filter(|c| !c.is_control()).take(120).collect::<String>())
        .filter(|s| !s.trim().is_empty())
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
        "last_updated_at": v["last_updated_at"].clone(),
        "update_state": clean_str(&v["update_state"]),
        "force_backoff": v["force_backoff"].clone(),
        "rollback_available": v["rollback_available"].as_bool()
            .or_else(|| v["previous_installer_available"].as_bool()),
        "previous_version": clean_str(&v["previous_version"]),
    })
}

/// Read + normalize LR state.json from a base dir. None =
/// no readable state (not installed, or never run).
/// `now` is epoch seconds for age/stale math.
pub fn read_lr_state(base: Option<&Path>, now: u64) -> Value {
    let raw = base.and_then(|b| {
        let text = read_tail(&b.join("state.json"), 1024 * 1024)?;
        serde_json::from_str::<Value>(&text).ok()
    });
    let Some(state) = raw else {
        return json!({
            "installed": false,
            "state_present": false,
            "lr_version": null,
            "generated_at": null,
            "age_secs": null,
            "stale": true,
            "stale_reason": "no Launching Reality state found on this computer (not installed, or it has never run)",
            "catalog": {
                "last_success_at": null, "last_attempt_at": null,
                "rate_limit_until": null, "stale_reason": null,
                "age_secs": null, "next_check_at": null,
            },
            "apps": [],
        });
    };
    let generated = epoch_secs(&state["generated_at"]);
    let age = generated.map(|g| now.saturating_sub(g));
    let catalog = &state["catalog"];
    let last_success = epoch_secs(&catalog["last_success_at"]);
    let catalog_age = last_success.map(|g| now.saturating_sub(g));
    // Stale: no timestamp proof, or state older than an
    // hour, or LR itself says the catalog is stale.
    let lr_stale_reason = clean_str(&catalog["stale_reason"]);
    let stale = age.map(|a| a > 3600).unwrap_or(true)
        || lr_stale_reason.is_some();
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
        "stale": stale,
        "stale_reason": lr_stale_reason.clone().or_else(||
            age.filter(|a| *a > 3600).map(|a| format!(
                "state is {} old", human_age(a)))),
        "catalog": {
            "last_success_at": catalog["last_success_at"].clone(),
            "last_attempt_at": catalog["last_attempt_at"].clone(),
            "rate_limit_until": catalog["rate_limit_until"].clone(),
            "stale_reason": lr_stale_reason,
            "age_secs": catalog_age,
            "next_check_at": catalog["next_check_at"].clone(),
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

/// Version facts for one registry app from LR state.
/// Homestead's installed version is this binary's own —
/// proof, not a guess. Latest is only ever what LR state
/// says; absent state means unknown, never "current".
pub fn app_versions(slug: &str, lr: &Value)
    -> (Option<bool>, Option<String>, Option<String>) {
    let entry = lr["apps"].as_array().and_then(|apps| {
        apps.iter().find(|a| {
            a["id"].as_str() == Some(slug)
                || a["id"].as_str()
                    .map(|id| id.replace(['_', ' '], "-")
                        .to_lowercase() == slug)
                    .unwrap_or(false)
        })
    });
    let installed = entry.and_then(|e| e["installed"].as_bool());
    let mut installed_version = entry
        .and_then(|e| clean_str(&e["installed_version"]));
    let mut latest = entry
        .and_then(|e| clean_str(&e["latest_version"]));
    if slug == "homestead" {
        installed_version = Some(env!("CARGO_PKG_VERSION").into());
    }
    if slug == "launching-reality" && installed_version.is_none() {
        installed_version = clean_str(&lr["lr_version"]);
    }
    if lr["state_present"].as_bool() != Some(true) {
        latest = None;
    }
    (installed, installed_version, latest)
}

/// Catalog metadata for every registry app. No paths.
pub fn catalog_json(roots: &[ProfileRoot], lr: &Value) -> Vec<Value> {
    FLEET_APPS.iter().map(|app| {
        let (installed, installed_version, latest) =
            app_versions(app.slug, lr);
        let entry = lr["apps"].as_array().and_then(|apps| {
            apps.iter().find(|a| a["id"].as_str() == Some(app.slug))
        });
        let (log_state, log_mtime, log_size, crash) =
            if app.kind == "phone_web_only" {
                ("phone_web_only", None, None, None)
            } else if app.slug == "homestead" {
                ("available", None, None, None)
            } else {
                match find_app_log(app, roots) {
                    Some(path) => {
                        let meta = std::fs::metadata(&path).ok();
                        let mt = meta.as_ref()
                            .and_then(|m| m.modified().ok())
                            .and_then(|t| t.duration_since(
                                SystemTime::UNIX_EPOCH).ok())
                            .map(|d| d.as_secs());
                        let size = meta.map(|m| m.len());
                        let crash = read_tail_cached(&path, CRASH_SCAN_BYTES)
                            .and_then(|t| crash_hint(&t));
                        ("available", mt, size, crash)
                    }
                    None => ("not_found", None, None, None),
                }
            };
        json!({
            "id": app.slug,
            "label": app.label,
            "log_state": log_state,
            "log_mtime": log_mtime,
            "log_size": log_size,
            "crash_suspected": crash.is_some(),
            "crash_hint": crash,
            "installed": installed,
            "installed_version": installed_version,
            "latest_version": latest,
            "patch_at": entry.map(|e| e["patch_at"].clone())
                .unwrap_or(Value::Null),
            "last_updated_at": entry
                .map(|e| e["last_updated_at"].clone())
                .unwrap_or(Value::Null),
            "update_state": entry
                .and_then(|e| clean_str(&e["update_state"])),
            "rollback_available": entry
                .and_then(|e| e["rollback_available"].as_bool()),
            "previous_version": entry
                .and_then(|e| clean_str(&e["previous_version"])),
        })
    }).collect()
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
        "detail": clean_str(&v["detail"]),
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
    let clean: Vec<String> = raw_tail.lines()
        .map(crate::hap::sanitize_log_line).collect();
    let total = clean.len();
    let kept = lines.min(total);
    let header = format!(
        "{} logs — {computer} (fetched {timestamp}, newest {kept} of {total} lines)\napp={} installed_version={} latest_version={}",
        app.label, app.slug,
        installed_version.unwrap_or("unknown"),
        latest.unwrap_or("unknown"));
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

/// Fetch one app's log sections text (main + LR crash log
/// when present). None = no log file found.
pub fn fetch_app_log_raw(app: &FleetApp, roots: &[ProfileRoot],
                         lines: usize) -> Option<String> {
    let path = find_app_log(app, roots)?;
    let mut tail = read_tail_cached(&path, TAIL_BYTES)?;
    let _ = lines;
    if app.slug == "launching-reality" {
        // Crash log beside the main log rides along as its
        // own labeled section when LR wrote one.
        let mut crash: Option<(SystemTime, PathBuf)> = None;
        for root in roots {
            for d in &root.documents {
                let dir = d.join("Launching Reality");
                if let Ok(entries) = std::fs::read_dir(&dir) {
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
        }
        if let Some((_, crash_path)) = crash {
            if let Some(crash_tail) =
                read_tail(&crash_path, CRASH_SCAN_BYTES) {
                tail = format!(
                    "--- Launching Reality log ---\n{tail}\n--- Launching Reality crash log ---\n{crash_tail}");
            }
        }
    }
    Some(tail)
}


// ---- caches (optimizations, 2026-12-28) ----
// Broker never calls GitHub for fleet status: LR state.json
// is the only source, cached by path+mtime+size so repeated
// catalog/lr-state/log calls in one Companion sweep do not
// re-read or re-parse it. Log tails cache the same way, so
// an unchanged log is not re-read or re-sanitized.

fn file_stamp(path: &Path) -> Option<(SystemTime, u64)> {
    let m = std::fs::metadata(path).ok()?;
    Some((m.modified().ok()?, m.len()))
}

pub fn read_lr_state_cached(base: Option<&Path>, now: u64) -> Value {
    use std::sync::Mutex;
    static CACHE: Mutex<Option<(PathBuf, SystemTime, u64, Value)>> =
        Mutex::new(None);
    let Some(base) = base else {
        return read_lr_state(None, now);
    };
    let state_path = base.join("state.json");
    let Some((mtime, size)) = file_stamp(&state_path) else {
        return read_lr_state(Some(base), now);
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
                if age.map(|a| a > 3600).unwrap_or(true) {
                    v["stale"] = json!(true);
                }
                let ls = epoch_secs(
                    &v["catalog"]["last_success_at"]);
                v["catalog"]["age_secs"] =
                    json!(ls.map(|g| now.saturating_sub(g)));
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
        (dir, ProfileRoot {
            roaming, documents: vec![documents] })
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
        assert!(text.starts_with("Picket logs — DESKTOP-TEST"));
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
    fn lr_action_allowlist_idempotent_confirm() {
        let (dir, root) = temp_root("lraction");
        let base = root.documents[0].join("Launching Reality");
        std::fs::create_dir_all(&base).unwrap();
        assert!(LR_ACTIONS.contains(&"update"));
        assert!(!LR_ACTIONS.contains(&"shell"));
        assert!(lr_action_needs_confirm("uninstall"));
        assert!(lr_action_needs_confirm("force"));
        assert!(!lr_action_needs_confirm("update"));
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
