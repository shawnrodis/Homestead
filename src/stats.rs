//! PC stats for Companion (desktop v2.0.14): CPU / GPU / RAM usage,
//! sampled every 3 seconds (GPU core every second) only when explicitly enabled on a background thread and served
//! from cache at GET /power/stats (same token auth as power.rs), so
//! the phone can poll ~1s in-app with little delay. The widget
//! refreshes far slower (Android limits) — in-app is the live view.
//!
//! No new dependencies: OS counters directly where cheap
//! (GetSystemTimes/GlobalMemoryStatusEx on Windows, /proc on Linux),
//! Mach host_statistics on macOS (no spawns; pmset cached 15 s), and `nvidia-smi` for GPU where present.
//! On Windows without NVIDIA (integrated graphics, AMD), GPU core /
//! memory come from the Windows GPU Engine + GPU Adapter Memory
//! performance counters and the adapter name/memory sizes from DXGI
//! — the same sources Task Manager uses.

use serde_json::{json, Value};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, RwLock};
use std::time::Duration;

#[derive(Clone, Debug, Default, PartialEq)]
pub struct WakeAssertion {
    pub process: String,
    pub pid: Option<u32>,
    pub kind: String,
    pub name: String,
    pub age_secs: Option<u64>,
}

#[derive(Clone, Default)]
pub struct PcStats {
    pub cpu_pct: Option<f64>,
    pub ram_pct: Option<f64>,
    pub ram_used_gb: Option<f64>,
    pub ram_total_gb: Option<f64>,
    pub gpu_pct: Option<f64>,
    pub gpu_mem_used_gb: Option<f64>,
    pub gpu_mem_total_gb: Option<f64>,
    pub gpu_name: Option<String>,
    pub gpu_util_source: Option<String>,
    pub disk_read_mbps: Option<f64>,
    pub disk_write_mbps: Option<f64>,
    /// Task Manager-style active time % (busiest/_Total disk).
    pub disk_active_pct: Option<f64>,
    /// (drive label, read MB/s, write MB/s, active %) per disk.
    pub disk_drives: Vec<(String, f64, f64, Option<f64>)>,
    /// Wattage (v2.4.0, bundled sensors v2.5.0): measured CPU
    /// package + GPU board watts only — no estimated allowance,
    /// no PSU curve. CPU via Linux RAPL, the bundled PawnIO
    /// signed-driver MSR read on Windows (LHM/OHM WMI fallback),
    /// or IOReport energy counters on Apple Silicon; GPU via
    /// nvidia-smi power.draw or IOReport. A component with no
    /// sensor is None and hides; total is None (gauge hidden)
    /// when neither is measured.
    pub cpu_watts: Option<f64>,
    pub gpu_watts: Option<f64>,
    pub gpu_watts_limit: Option<f64>,
    pub total_watts: Option<f64>,
    pub watts_max: Option<f64>,
    pub watts_source: Option<String>,
    pub sampled_ms: u64,
    pub enabled: bool,
    /// Seconds since keyboard/mouse/trackpad input in the
    /// interactive session. Companion uses this to show the
    /// computer the user most recently actually used, rather
    /// than whichever always-on machine answered last.
    pub user_idle_secs: Option<u64>,
    /// macOS only: sleep-preventing `pmset -g assertions`.
    /// None on other platforms / when pmset cannot be read.
    pub wake_assertions: Option<Vec<WakeAssertion>>,
    /// GPU detail group (v2.9.0): temp/fan/clocks/driver,
    /// read only while Companion asks for the gpu group.
    pub gpu_detail: Option<Value>,
    /// CPU/GPU temperatures (patched 2026-12-28, Shawn's ask):
    /// basic payload, next to wattage in Companion. Measured
    /// only — CPU via PawnIO DTS/SMN (Windows), IOReport
    /// (Mac), hwmon (Linux); GPU via NVML/nvidia-smi/IOReport.
    /// None = no sensor, with the reason in *_temp_source.
    /// A failed read clears the value (never stale-as-live);
    /// *_temp_sampled_ms lets Companion judge staleness.
    pub cpu_temp_c: Option<f64>,
    /// Intel DTS detail (patched 2026-12-30): package/core
    /// temps, TjMax, and IA32 thermal-status bits. None on
    /// AMD/Mac/Linux or when the MSR read failed — unknown,
    /// never dressed up as "no throttling" / "no sensor".
    pub cpu_package_temp_c: Option<f64>,
    pub cpu_core_temp_c: Option<f64>,
    pub cpu_tjmax_c: Option<f64>,
    pub cpu_thermal_throttling: Option<bool>,
    pub cpu_thermal_throttling_log: Option<bool>,
    pub gpu_temp_c: Option<f64>,
    /// GPU vendor slug: nvidia/amd/intel/apple/unknown.
    pub gpu_vendor: Option<String>,
    pub gpu_discrete: bool,
    /// Every adapter (multi-GPU): name/vendor/VRAM/temp+source.
    pub gpus: Vec<GpuInfo>,
    pub cpu_temp_source: Option<String>,
    pub gpu_temp_source: Option<String>,
    pub cpu_temp_sampled_ms: u64,
    pub gpu_temp_sampled_ms: u64,
}

#[derive(Clone, Debug, Default)]
pub struct GpuInfo {
    pub name: String,
    pub vendor: String,
    pub discrete: bool,
    pub primary: bool,
    pub mem_total_gb: Option<f64>,
    pub temp_c: Option<f64>,
    pub temp_source: Option<String>,
}

impl PcStats {
    pub fn to_json(&self) -> Value {
        let est = crate::hwinfo::estimate(self);
        // arch is inserted after the literal below: this
        // json! is at the macro recursion limit, one more
        // field in the literal fails the build.
        let mut payload = json!({
            "awake": true,
            "hostname": crate::power::hostname(),
            "os": std::env::consts::OS,
            "cpu_pct": self.cpu_pct,
            "ram_pct": self.ram_pct,
            "ram_used_gb": self.ram_used_gb,
            "ram_total_gb": self.ram_total_gb,
            "gpu_pct": self.gpu_pct,
            // "nvidia-smi utilization.gpu" (the metric NVIDIA
            // overlay reports) or "windows gpu engine counters"
            // (Task Manager's metric) on integrated/AMD graphics.
            "gpu_util_source": self.gpu_util_source,
            "gpu_mem_used_gb": self.gpu_mem_used_gb,
            "gpu_mem_total_gb": self.gpu_mem_total_gb,
            "gpu_name": self.gpu_name,
            "disk_read_mbps": self.disk_read_mbps,
            "disk_write_mbps": self.disk_write_mbps,
            "disk_active_pct": self.disk_active_pct,
            "disk_drives": self.disk_drives.iter().map(|(n, r, w, a)| json!({
                "name": n, "read_mbps": r, "write_mbps": w,
                "active_pct": a,
            })).collect::<Vec<_>>(),
            "watts": {
                "cpu": self.cpu_watts,
                "gpu": self.gpu_watts,
                "gpu_limit": self.gpu_watts_limit,
                // Derived at emission as a backstop: GPU watts
                // land on their own 1s thread, total/max are
                // computed in the 3s sampler from a clone, and a
                // gpu-only payload with null total/max hid the
                // Companion gauge in the field (2026-12-24).
                // Always the sum of the exact components in
                // this payload; a sampler total can go stale
                // against fresher GPU-thread watts (field
                // 2026-12-24: total=375, cpu=59, gpu=128).
                "total": combine_watts(self.cpu_watts, self.gpu_watts)
                    .or(self.total_watts),
                "max": self.watts_max.or_else(|| {
                    combine_watts(self.cpu_watts, self.gpu_watts).map(|t| {
                        watts_gauge_max(self.gpu_watts_limit,
                            self.cpu_watts.unwrap_or(0.0), t)
                    })
                }),
                "source": self.watts_source,
                // Estimated total PC draw (v2.8.0): separate
                // from the measured total above, labeled
                // estimated everywhere it renders.
                "est_total": est.as_ref().map(|e| e.total_w),
                "est_max": est.as_ref()
                    .and_then(|e| { let (a, eff) =
                        (e.allowance_w, e.efficiency);
                    self.watts_max.or_else(|| {
                        combine_watts(self.cpu_watts, self.gpu_watts)
                            .map(|t| watts_gauge_max(
                                self.gpu_watts_limit,
                                self.cpu_watts.unwrap_or(0.0), t))
                    }).map(|m| ((m + a) / eff / 50.0).ceil() * 50.0)
                }),
                "est_allowance": est.as_ref().map(|e| e.allowance_w),
                "est_efficiency": est.as_ref().map(|e| e.efficiency),
                // Component-sum breakdown (v2.9.0): where the
                // allowance comes from, so Companion's caption
                // can name the math instead of a flat guess.
                "est_breakdown": est.as_ref().map(|e| e.breakdown_json()),
            },
            "cpu_temp_c": self.cpu_temp_c,
            "cpu_package_temp_c": self.cpu_package_temp_c,
            "cpu_core_temp_c": self.cpu_core_temp_c,
            "cpu_tjmax_c": self.cpu_tjmax_c,
            "cpu_thermal_throttling":
                self.cpu_thermal_throttling,
            "cpu_thermal_throttling_log":
                self.cpu_thermal_throttling_log,
            "gpu_temp_c": self.gpu_temp_c,
            "gpu_vendor": self.gpu_vendor,
            "gpu_discrete": self.gpu_discrete,
            "gpus": self.gpus.iter().map(|g| json!({
                "name": g.name, "vendor": g.vendor,
                "discrete": g.discrete, "primary": g.primary,
                "mem_total_gb": g.mem_total_gb,
                "temp_c": g.temp_c,
                "temp_source": g.temp_source,
            })).collect::<Vec<_>>(),
            "cpu_temp_source": self.cpu_temp_source,
            "gpu_temp_source": self.gpu_temp_source,
            "cpu_temp_sampled_ms": self.cpu_temp_sampled_ms,
            "gpu_temp_sampled_ms": self.gpu_temp_sampled_ms,
            "sampled_ms": self.sampled_ms,
            "enabled": self.enabled,
            "user_idle_secs": self.user_idle_secs,
            "wake_assertions": self.wake_assertions.as_ref().map(|items| {
                items.iter().map(|a| json!({
                    "process": a.process, "pid": a.pid,
                    "type": a.kind, "name": a.name,
                    "age_secs": a.age_secs,
                })).collect::<Vec<_>>()
            }),
        });
        payload["arch"] = json!(std::env::consts::ARCH);
        payload
    }
}

/// Changed-fields-only diff of two stats payloads (nested
/// objects recurse; a removed field emits null). Mirror of
/// Companion's DeltaStats.diff — merge(diff) == full, proven
/// by tests on both sides.
pub fn delta_diff(prev: &Value, next: &Value) -> Value {
    let (Some(a), Some(b)) = (prev.as_object(), next.as_object())
    else { return next.clone() };
    let mut out = serde_json::Map::new();
    let mut keys: Vec<&String> = a.keys().chain(b.keys()).collect();
    keys.sort();
    keys.dedup();
    for k in keys {
        let av = a.get(k).unwrap_or(&Value::Null);
        let bv = b.get(k).unwrap_or(&Value::Null);
        if av == bv { continue; }
        if av.is_object() && bv.is_object() {
            let sub = delta_diff(av, bv);
            if sub.as_object().map(|o| !o.is_empty()).unwrap_or(false) {
                out.insert(k.clone(), sub);
            }
        } else {
            out.insert(k.clone(), bv.clone());
        }
    }
    Value::Object(out)
}

/// Merge a delta onto a base payload (field replacement,
/// nested objects merge field-wise).
pub fn delta_merge(base: &Value, delta: &Value) -> Value {
    let (Some(a), Some(b)) = (base.as_object(), delta.as_object())
    else { return delta.clone() };
    let mut out = a.clone();
    for (k, v) in b {
        match (out.get(k), v) {
            (Some(cur), _) if cur.is_object() && v.is_object() => {
                let merged = delta_merge(cur, v);
                out.insert(k.clone(), merged);
            }
            _ => { out.insert(k.clone(), v.clone()); }
        }
    }
    Value::Object(out)
}

fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// Parse the sleep-preventing entries from `pmset -g assertions`.
/// Typical line:
/// ` pid 123(coreaudiod): [0x0001] 00:04:12 PreventUserIdleSystemSleep named: "com.apple.audio..."`
/// BackgroundTask/UserIsActive and similar bookkeeping entries are
/// omitted: this list answers "what is keeping the Mac awake?"
pub fn parse_pmset_assertions(text: &str) -> Vec<WakeAssertion> {
    let mut out = Vec::new();
    for raw in text.lines() {
        let line = raw.trim();
        let Some(rest) = line.strip_prefix("pid ") else { continue };
        let Some(open) = rest.find('(') else { continue };
        let Some(close_rel) = rest[open..].find("):") else { continue };
        let close = open + close_rel;
        let pid = rest[..open].trim().parse::<u32>().ok();
        let process = rest[open + 1..close].trim().to_string();
        let tail = &rest[close + 2..];
        let Some(named_at) = tail.find(" named:") else { continue };
        let before_named = tail[..named_at].trim();
        let mut fields = before_named.split_whitespace();
        let _assertion_id = fields.next();
        let age = fields.next().and_then(parse_hms);
        let kind = fields.next().unwrap_or("").to_string();
        if !(kind.contains("Prevent")
            || kind.contains("NoIdleSleep")
            || kind.contains("NoDisplaySleep")
            || kind.contains("KeepAwake"))
        {
            continue;
        }
        let named = tail[named_at + " named:".len()..].trim();
        let name = named
            .strip_prefix('"')
            .and_then(|v| v.rsplit_once('"').map(|(n, _)| n))
            .unwrap_or(named)
            .trim()
            .to_string();
        if process.is_empty() || kind.is_empty() {
            continue;
        }
        out.push(WakeAssertion { process, pid, kind, name, age_secs: age });
    }
    out
}

fn parse_hms(text: &str) -> Option<u64> {
    let mut parts = text.split(':');
    let h: u64 = parts.next()?.parse().ok()?;
    let m: u64 = parts.next()?.parse().ok()?;
    let sec: u64 = parts.next()?.parse().ok()?;
    if parts.next().is_some() || m >= 60 || sec >= 60 {
        return None;
    }
    Some(h * 3600 + m * 60 + sec)
}

/// Cached macOS wake assertions for the stats payload and the
/// desktop Settings view. pmset is cheap, but stats poll every
/// second in Companion; refresh at most every 15 seconds and
/// never block a UI/endpoint caller on the first read.
#[cfg(target_os = "macos")]
pub fn mac_wake_assertions() -> Option<Vec<WakeAssertion>> {
    use std::sync::Mutex;
    static CACHE: std::sync::OnceLock<Mutex<(u64, Option<Vec<WakeAssertion>>)>> =
        std::sync::OnceLock::new();
    static REFRESHING: AtomicBool = AtomicBool::new(false);
    let cache = CACHE.get_or_init(|| Mutex::new((0, None)));
    let (at, value) = cache.lock().map(|g| g.clone()).unwrap_or((0, None));
    if now_ms().saturating_sub(at) >= 15_000
        && REFRESHING
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_ok()
    {
        let cache: &'static Mutex<(u64, Option<Vec<WakeAssertion>>)> =
            CACHE.get().expect("cache initialized");
        std::thread::spawn(move || {
            let mut cmd = std::process::Command::new("pmset");
            cmd.args(["-g", "assertions"]);
            let fresh = crate::output_logged(
                "wake-assertions", "pmset",
                &["-g".into(), "assertions".into()], &mut cmd)
                .ok()
                .filter(|o| o.status.success())
                .map(|o| parse_pmset_assertions(&String::from_utf8_lossy(&o.stdout)));
            if let Ok(mut slot) = cache.lock() {
                *slot = (now_ms(), fresh);
            }
            REFRESHING.store(false, Ordering::SeqCst);
        });
    }
    value
}

#[cfg(not(target_os = "macos"))]
pub fn mac_wake_assertions() -> Option<Vec<WakeAssertion>> {
    None
}

/// Parse one `nvidia-smi --query-gpu=... --format=csv,noheader,nounits`
/// line: "name, util, mem_used_mib, mem_total_mib[, power_w,
/// power_limit_w]". Power fields may be "[N/A]" on some cards.
/// Plausible die temperature; anything else is a broken
/// sensor read, reported unavailable rather than shown.
pub fn valid_temp_c(t: f64) -> Option<f64> {
    (t.is_finite() && (0.0..=125.0).contains(&t)).then_some(t)
}

/// One CPU thermal sample: headline temp + source, plus
/// Intel DTS detail when the MSRs read. Default = unknown.
#[derive(Clone, Debug, Default)]
pub struct CpuThermal {
    pub temp_c: Option<f64>,
    pub source: String,
    pub package_temp_c: Option<f64>,
    pub core_temp_c: Option<f64>,
    pub tjmax_c: Option<f64>,
    pub throttling: Option<bool>,
    pub throttling_log: Option<bool>,
    /// Sanitized diagnostic detail for the log (which MSRs
    /// read, readout deltas, computed temps, error codes).
    pub diag: String,
}

impl CpuThermal {
    pub fn simple(temp_c: Option<f64>, source: String) -> Self {
        CpuThermal { temp_c, source, ..Default::default() }
    }
}

/// TjMax from MSR_TEMPERATURE_TARGET (0x1A2 bits 23:16).
pub fn intel_tjmax_c(tjmax_msr: u64) -> Option<f64> {
    let tjmax = ((tjmax_msr >> 16) & 0xFF) as f64;
    (50.0..=120.0).contains(&tjmax).then_some(tjmax)
}

/// IA32_THERM_STATUS (0x19C) / IA32_PACKAGE_THERM_STATUS
/// (0x1B1) status bits: bit 0 = thermal throttling active
/// now, bit 1 = throttling log (latched since last clear).
/// Pure; the % HWiNFO shows is its own duty estimate and is
/// NOT derivable from these bits, so none is fabricated.
pub fn intel_thermal_bits(therm_msr: u64) -> (bool, bool) {
    (therm_msr & 0x1 != 0, therm_msr & 0x2 != 0)
}

/// Intel DTS: temp = TjMax (MSR 0x1A2 bits 23:16) minus the
/// digital readout (package MSR 0x1B1 / core 0x19C bits 22:16).
pub fn intel_dts_temp_c(tjmax_msr: u64, therm_msr: u64) -> Option<f64> {
    let tjmax = intel_tjmax_c(tjmax_msr)?;
    let readout = ((therm_msr >> 16) & 0x7F) as f64;
    valid_temp_c(tjmax - readout)
}

/// Full Intel thermal decode from the three MSRs (pure).
/// Package readout wins for the headline temp, core is the
/// fallback; throttling/log OR both status registers when
/// both read, else whichever read. A register that read as
/// zero is treated as absent (some parts return 0 for the
/// package MSR), matching the pre-existing temp behaviour.
pub fn intel_thermal(tjmax_msr: Option<u64>,
                     package_msr: Option<u64>,
                     core_msr: Option<u64>) -> CpuThermal {
    let tjmax_c = tjmax_msr.and_then(intel_tjmax_c);
    let pkg = package_msr.filter(|v| *v != 0);
    let core = core_msr.filter(|v| *v != 0);
    // Bit 31 = digital readout valid; without it the
    // readout is meaningless (status bits still count).
    let package_temp_c = match (tjmax_msr, pkg) {
        (Some(tj), Some(th)) if th & (1 << 31) != 0 =>
            intel_dts_temp_c(tj, th),
        _ => None,
    };
    let core_temp_c = match (tjmax_msr, core) {
        (Some(tj), Some(th)) if th & (1 << 31) != 0 =>
            intel_dts_temp_c(tj, th),
        _ => None,
    };
    let (temp_c, source) = if package_temp_c.is_some() {
        (package_temp_c, "intel package dts msr (pawnio)")
    } else if core_temp_c.is_some() {
        (core_temp_c, "intel core dts msr (pawnio)")
    } else {
        (None, "intel dts implausible/unreadable (pawnio)")
    };
    let bits: Vec<(bool, bool)> = [pkg, core].into_iter()
        .flatten().map(intel_thermal_bits).collect();
    let throttling = (!bits.is_empty())
        .then(|| bits.iter().any(|b| b.0));
    let throttling_log = (!bits.is_empty())
        .then(|| bits.iter().any(|b| b.1));
    let diag = intel_thermal_diag(tjmax_msr, pkg, core,
        tjmax_c, package_temp_c, core_temp_c,
        throttling, throttling_log);
    CpuThermal {
        temp_c, source: source.into(), package_temp_c,
        core_temp_c, tjmax_c, throttling, throttling_log, diag,
    }
}

/// Pure, sanitized MSR-level diagnostic (numbers/booleans
/// only): which thermal MSRs read, DTS readout delta below
/// TjMax, reading-valid bit, computed temps, status bits.
/// Logged on transition/heartbeat so a server whose temps
/// don't surface names the exact failing link.
pub fn intel_thermal_diag(
    tjmax_msr: Option<u64>, pkg: Option<u64>,
    core: Option<u64>, tjmax_c: Option<f64>,
    package_temp_c: Option<f64>, core_temp_c: Option<f64>,
    throttling: Option<bool>, throttling_log: Option<bool>,
) -> String {
    fn reg(name: &str, msr: &str, v: Option<u64>,
           temp: Option<f64>) -> String {
        match v {
            Some(raw) => format!(
                "{name}={msr}:ok delta={} valid={} temp_c={}",
                (raw >> 16) & 0x7F, raw & (1 << 31) != 0,
                temp.map(|t| format!("{t:.0}"))
                    .unwrap_or_else(|| "null".into())),
            None => format!("{name}={msr}:missing"),
        }
    }
    format!("tjmax_msr=0x1a2:{} tjmax_c={} {} {} \
             throttling={} throttling_log={}",
        if tjmax_msr.is_some() { "ok" } else { "missing" },
        tjmax_c.map(|t| format!("{t:.0}"))
            .unwrap_or_else(|| "null".into()),
        reg("pkg_msr", "0x1b1", pkg, package_temp_c),
        reg("core_msr", "0x19c", core, core_temp_c),
        throttling.map(|b| b.to_string())
            .unwrap_or_else(|| "unknown".into()),
        throttling_log.map(|b| b.to_string())
            .unwrap_or_else(|| "unknown".into()))
}

/// Thermal log gate (pure): first sample and every
/// transition log immediately; a still-failing state
/// repeats on a 5-minute heartbeat, a healthy state never
/// repeats. No per-sample spam.
pub fn thermal_log_due(prev_key: Option<&str>, key: &str,
                       secs_since_log: u64,
                       failing: bool) -> bool {
    prev_key != Some(key)
        || (failing && secs_since_log >= 300)
}

/// Absence tracking (pure): returns (new missing-since,
/// recovered-after secs). A sensor that returns after an
/// absence names how long it was gone on the transition
/// line that already logs — no extra lines.
pub fn absence_recovery(missing_since: Option<u64>,
                        present: bool, now: u64)
    -> (Option<u64>, Option<u64>) {
    match (missing_since, present) {
        (Some(since), true) =>
            (None, Some(now.saturating_sub(since))),
        (None, false) => (Some(now), None),
        (keep, _) => (keep, None),
    }
}

/// Slow sampler cycle gate (pure): a cycle that blocks
/// >=1.5 s (PawnIO/WMI/smi stall) logs at most once a
/// minute; repeats count as suppressed in that line.
pub fn slow_cycle_log_due(cycle_ms: u64,
                          secs_since_log: Option<u64>) -> bool {
    cycle_ms >= 1500
        && secs_since_log.map(|s| s >= 60).unwrap_or(true)
}

/// Log one CPU thermal sample (transition/heartbeat) and
/// mirror temp/throttling/fallback into the health line.
pub fn log_cpu_thermal(t: &CpuThermal) {
    use std::sync::Mutex;
    static LAST: Mutex<Option<(String, u64, Option<u64>)>> =
        Mutex::new(None);
    let fallback = if t.temp_c.is_some() { "none" }
        else { t.source.as_str() };
    crate::crash::set_thermal_status(
        t.temp_c, t.throttling, fallback);
    let key = format!("present={} throttling={:?} source={}",
        t.temp_c.is_some(), t.throttling, t.source);
    let now = now_ms() / 1000;
    let (due, recovered) = match LAST.lock() {
        Ok(mut last) => {
            let due = thermal_log_due(
                last.as_ref().map(|(k, _, _)| k.as_str()), &key,
                last.as_ref().map(|(_, at, _)| now.saturating_sub(*at))
                    .unwrap_or(0),
                t.temp_c.is_none());
            let (missing, recovered) = absence_recovery(
                last.as_ref().and_then(|(_, _, m)| *m),
                t.temp_c.is_some(), now);
            let at = if due { now }
                else { last.as_ref().map(|(_, at, _)| *at).unwrap_or(now) };
            *last = Some((key, at, missing));
            (due, recovered)
        }
        Err(_) => (false, None),
    };
    if due {
        crate::hap::tstat_log(&format!(
            "thermal: cpu_temp_c={} package_c={} core_c={} \
             tjmax_c={} throttling={} throttling_log={} \
             source={:?} fallback={fallback:?}{} diag=[{}]",
            t.temp_c.map(|v| format!("{v:.0}"))
                .unwrap_or_else(|| "null".into()),
            t.package_temp_c.map(|v| format!("{v:.0}"))
                .unwrap_or_else(|| "null".into()),
            t.core_temp_c.map(|v| format!("{v:.0}"))
                .unwrap_or_else(|| "null".into()),
            t.tjmax_c.map(|v| format!("{v:.0}"))
                .unwrap_or_else(|| "null".into()),
            t.throttling.map(|b| b.to_string())
                .unwrap_or_else(|| "unknown".into()),
            t.throttling_log.map(|b| b.to_string())
                .unwrap_or_else(|| "unknown".into()),
            t.source,
            recovered.map(|s| format!(" recovered_after_s={s}"))
                .unwrap_or_default(),
            t.diag));
    }
}

/// GPU vendor from PCI vendor id (pure).
pub fn gpu_vendor_from_pci_id(id: u32) -> &'static str {
    match id {
        0x10DE => "nvidia",
        0x1002 | 0x1022 => "amd",
        0x8086 => "intel",
        0x106B => "apple",
        _ => "unknown",
    }
}
/// GPU vendor from adapter name (pure fallback).
pub fn gpu_vendor_from_name(name: &str) -> &'static str {
    let n = name.to_ascii_lowercase();
    if n.contains("nvidia") || n.contains("geforce")
        || n.contains("quadro") { "nvidia" }
    else if n.contains("amd") || n.contains("radeon")
        || n.contains("ati ") { "amd" }
    else if n.contains("intel") || n.contains("uhd graphics")
        || n.contains("iris") || n.contains("arc") { "intel" }
    else if n.contains("apple") { "apple" }
    else { "unknown" }
}
/// Intel iGPU proxy (pure): package DTS stands in ONLY when
/// no measured GPU temp exists, labeled as a proxy — never
/// presented as a measured iGPU sensor.
pub fn igpu_proxy_temp(vendor: Option<&str>,
                       gpu_temp_c: Option<f64>,
                       package_temp_c: Option<f64>)
    -> Option<(f64, &'static str)> {
    igpu_proxy_temp_ex(vendor, false, gpu_temp_c,
                       package_temp_c)
}
pub fn igpu_proxy_temp_ex(vendor: Option<&str>,
                          discrete: bool,
                          gpu_temp_c: Option<f64>,
                          package_temp_c: Option<f64>)
    -> Option<(f64, &'static str)> {
    igpu_proxy_temp_refresh(vendor, discrete, gpu_temp_c,
                            None, package_temp_c)
}
/// Like igpu_proxy_temp_ex, but an existing proxy value is
/// refreshed from the newest package DTS every sampler cycle
/// (field 2026-12-30: proxy set once, sampled_ms froze,
/// Companion hid it as stale age_ms=1286571). Only a measured
/// (non-proxy) GPU temp blocks the proxy.
pub fn igpu_proxy_temp_refresh(vendor: Option<&str>,
                          discrete: bool,
                          gpu_temp_c: Option<f64>,
                          gpu_temp_source: Option<&str>,
                          package_temp_c: Option<f64>)
    -> Option<(f64, &'static str)> {
    let measured = gpu_temp_c.is_some()
        && !gpu_temp_source.map(|s| s.contains("proxy"))
            .unwrap_or(false);
    if measured || vendor != Some("intel") || discrete {
        return None;
    }
    package_temp_c.map(|t| (t,
        "intel-igpu/package-dts (proxy, not measured iGPU)"))
}
/// Single-writer rule (pure): an Intel iGPU with no measured
/// temp is owned by the 3 s sampler — only it reads package
/// DTS, so only it may log/report the final gpu-thermal
/// state (proxy or honest null). The 1 s GPU thread has no
/// CPU temp and used to log null between sampler proxy
/// lines; two writers alternating through one dedupe key
/// made every line a "transition" (field 2026-12-30 server:
/// proxy 72C / null every ~3 s). Measured temps and every
/// other vendor/discrete case still log where they are read.
pub fn gpu_thermal_deferred_to_sampler(vendor: &str,
                                       discrete: bool,
                                       temp_c: Option<f64>)
    -> bool {
    vendor == "intel" && !discrete && temp_c.is_none()
}
/// Proxy hold (pure): package DTS missing for one sampler
/// cycle keeps the last proxy (honest old stamp) for up to
/// 15 s instead of flapping proxy -> null -> proxy; past
/// that the sampler transitions to the honest null once.
pub fn igpu_proxy_held(temp_c: Option<f64>,
                       source: Option<&str>,
                       sampled_ms: u64, now_ms: u64) -> bool {
    temp_c.is_some()
        && source.map(|s| s.contains("proxy")).unwrap_or(false)
        && sampled_ms > 0
        && now_ms.saturating_sub(sampled_ms) <= 15_000
}
/// Vendor-generic GPU temp source choice (pure): returns
/// (source label, fallback reason). Measured paths win;
/// Intel falls to the labeled package-DTS proxy; AMD has no
/// ADL here, so LHM/WMI or an honest null.
pub fn gpu_temp_choice(vendor: &str, nvml: bool, smi: bool,
                       lhm: bool, package_dts: bool)
    -> (&'static str, &'static str) {
    match vendor {
        "nvidia" if nvml => ("nvml temperature.gpu", "none"),
        "nvidia" if smi => ("nvidia-smi temperature.gpu", "none"),
        "nvidia" if lhm =>
            ("libre/openhardwaremonitor wmi gpu temperature",
             "nvml/nvidia-smi unavailable"),
        "amd" if lhm =>
            ("libre/openhardwaremonitor wmi gpu temperature",
             "none"),
        "intel" if lhm =>
            ("libre/openhardwaremonitor wmi gpu temperature",
             "none"),
        "intel" if package_dts => (
            "intel-igpu/package-dts (proxy, not measured iGPU)",
            "no measured igpu sensor (lhm/wmi unavailable)"),
        "amd" => ("none",
            "amd gpu temp unavailable (no adl; lhm/wmi absent)"),
        "intel" => ("none",
            "intel igpu temp unavailable (lhm/wmi absent, \
             package dts unreadable)"),
        "nvidia" => ("none",
            "nvidia gpu temp unavailable (nvml/smi/lhm absent)"),
        _ => ("none", "gpu vendor unknown, no temp source"),
    }
}
/// Discrete vs integrated (pure): real dedicated VRAM, or
/// a known discrete family name (Intel Arc, GeForce, RX).
pub fn is_discrete_gpu(name: &str, dedicated_gb: f64) -> bool {
    let n = name.to_ascii_lowercase();
    dedicated_gb >= 0.5 || n.contains("arc ")
        || n.contains("geforce") || n.contains("radeon rx")
        || n.contains("quadro")
}
/// Primary GPU index (pure): most dedicated VRAM wins
/// (dGPU over iGPU), first wins ties.
pub fn gpu_primary_index(dedicated_gb: &[f64]) -> Option<usize> {
    dedicated_gb.iter().enumerate()
        .max_by(|a, b| a.1.partial_cmp(b.1)
            .unwrap_or(std::cmp::Ordering::Equal)
            .then(b.0.cmp(&a.0)))
        .map(|(i, _)| i)
}
/// Honest unavailable reason per vendor/discrete (pure).
/// Intel Arc discrete never gets the package-DTS proxy —
/// it has its own die; ADL/IGCL presence is named when the
/// driver DLL exists but no measured path read.
pub fn gpu_temp_fallback(vendor: &str, discrete: bool,
                         driver_dll: bool) -> String {
    match (vendor, discrete) {
        ("intel", true) => format!(
            "intel arc/discrete gpu temp unavailable \
             (igcl/level-zero not read{}, lhm/wmi absent; \
             package-dts proxy not applicable to discrete)",
            if driver_dll { ", igcl dll present" } else { "" }),
        ("intel", false) =>
            "intel igpu temp unavailable (lhm/wmi absent, \
             package dts unreadable)".into(),
        ("amd", _) => format!(
            "amd gpu temp unavailable (adl{}; lhm/wmi absent)",
            if driver_dll { " dll present, no reading" }
            else { " dll absent" }),
        ("nvidia", _) =>
            "nvidia gpu temp unavailable (nvml/smi/lhm absent)"
                .into(),
        _ => "gpu vendor unknown, no temp source".into(),
    }
}
/// Parse LHM/OHM WMI GPU temperature probe output (pure):
/// a bare number, anything else is no reading.
pub fn parse_lhm_gpu_temp(text: &str) -> Option<f64> {
    text.trim().parse::<f64>().ok().and_then(valid_temp_c)
}
/// Flip-flop detector (pure): >=4 gpu-thermal state
/// transitions inside 60 s means a source is unstable
/// (measured flickering against the proxy, DTS dropping
/// past the hold, or a second writer creeping back).
/// One detection line per 10 min, never per transition.
pub fn gpu_flip_flop_due(transitions_in_60s: usize,
                         secs_since_warn: Option<u64>) -> bool {
    transitions_in_60s >= 4
        && secs_since_warn.map(|s| s >= 600).unwrap_or(true)
}

/// Log GPU vendor/source/fallback (transition + 5-min
/// failing heartbeat) and mirror into the health line.
/// Every line names the source transition (prev -> source)
/// and the sample age, so a stale or flip-flopping source
/// is provable from the log alone; flip-flops also get a
/// single detection line (see gpu_flip_flop_due).
pub fn log_gpu_thermal(vendor: &str, temp_c: Option<f64>,
                       source: &str, fallback: &str,
                       sampled_ms: u64) {
    use std::sync::Mutex;
    struct State {
        key: String,
        source: String,
        logged_at: u64,
        missing_since: Option<u64>,
        transitions: Vec<u64>,
        flip_warned_at: Option<u64>,
    }
    static LAST: Mutex<Option<State>> = Mutex::new(None);
    crate::crash::set_gpu_thermal_status(
        vendor, temp_c, source, fallback);
    let key = format!("vendor={vendor} present={} source={source}",
        temp_c.is_some());
    let now = now_ms() / 1000;
    let age_ms = (sampled_ms > 0)
        .then(|| now_ms().saturating_sub(sampled_ms));
    let (due, recovered, prev_source, kind, flip) =
        match LAST.lock() {
        Ok(mut last) => {
            let prev_key = last.as_ref().map(|st| st.key.clone());
            let prev_source = last.as_ref()
                .map(|st| st.source.clone());
            let changed = prev_key.as_deref() != Some(&key);
            let due = thermal_log_due(
                prev_key.as_deref(), &key,
                last.as_ref()
                    .map(|st| now.saturating_sub(st.logged_at))
                    .unwrap_or(0),
                temp_c.is_none());
            let (missing, recovered) = absence_recovery(
                last.as_ref().and_then(|st| st.missing_since),
                temp_c.is_some(), now);
            let mut transitions = last.as_ref()
                .map(|st| st.transitions.clone())
                .unwrap_or_default();
            let mut flip_warned_at = last.as_ref()
                .and_then(|st| st.flip_warned_at);
            let mut flip = None;
            if changed && prev_key.is_some() {
                transitions.push(now);
                transitions.retain(
                    |at| now.saturating_sub(*at) <= 60);
                if gpu_flip_flop_due(transitions.len(),
                    flip_warned_at
                        .map(|at| now.saturating_sub(at))) {
                    flip = Some(transitions.len());
                    flip_warned_at = Some(now);
                }
            }
            let kind = if prev_key.is_none() { "first" }
                else if changed { "state-change" }
                else { "heartbeat" };
            let logged_at = if due { now } else {
                last.as_ref().map(|st| st.logged_at)
                    .unwrap_or(now)
            };
            *last = Some(State {
                key, source: source.to_string(), logged_at,
                missing_since: missing, transitions,
                flip_warned_at,
            });
            (due, recovered, prev_source, kind, flip)
        }
        Err(_) => (false, None, None, "heartbeat", None),
    };
    if due {
        crate::hap::tstat_log(&format!(
            "gpu-thermal: vendor={vendor} gpu_temp_c={} \
             source={source:?} prev_source={:?} \
             transition={kind} sample_age_ms={} \
             fallback={fallback:?}{}",
            temp_c.map(|v| format!("{v:.0}"))
                .unwrap_or_else(|| "null".into()),
            prev_source.as_deref().unwrap_or("none"),
            age_ms.map(|a| a.to_string())
                .unwrap_or_else(|| "unknown".into()),
            recovered.map(|s| format!(" recovered_after_s={s}"))
                .unwrap_or_default()));
    }
    if let Some(n) = flip {
        crate::hap::tstat_log(&format!(
            "gpu-thermal flip-flop detected: \
             transitions={n} window_s=60 vendor={vendor} \
             source={source:?} prev_source={:?} \
             sample_age_ms={} (source unstable; \
             logging stays transition+heartbeat)",
            prev_source.as_deref().unwrap_or("none"),
            age_ms.map(|a| a.to_string())
                .unwrap_or_else(|| "unknown".into())));
    }
}

/// AMD Zen Tctl: SMN THM_TCON_CUR_TMP (0x59800) bits 31:21
/// in 0.125 C steps; bit 19 range-select shifts by -49 C.
pub fn amd_tctl_c(smn: u64) -> Option<f64> {
    let raw = ((smn >> 21) & 0x7FF) as f64 * 0.125;
    let t = if smn & 0x8_0000 != 0 { raw - 49.0 } else { raw };
    valid_temp_c(t)
}

pub fn parse_nvidia_smi(line: &str) -> Option<(String, f64, f64, f64, Option<f64>, Option<f64>, Option<f64>)> {
    let parts: Vec<&str> = line.split(',').map(|s| s.trim()).collect();
    if parts.len() != 4 && parts.len() < 6 {
        return None;
    }
    let watts = |i: usize| parts.get(i).and_then(|v| v.parse::<f64>().ok())
        .filter(|v| v.is_finite() && *v >= 0.0);
    Some((
        parts[0].to_string(),
        parts[1].parse().ok()?,
        parts[2].parse::<f64>().ok()? / 1024.0,
        parts[3].parse::<f64>().ok()? / 1024.0,
        watts(4),
        watts(5),
        // temperature.gpu rides the basic query now (index 6);
        // older 6-field lines simply have no temp.
        parts.get(6).and_then(|v| v.parse::<f64>().ok())
            .and_then(valid_temp_c),
    ))
}

/// Extended nvidia-smi line (detail group): temp, fan,
/// clocks, driver after the six basic fields. "[N/A]" and
/// friends parse to absent, never fabricated.
pub fn parse_nvidia_smi_detail(line: &str) -> Value {
    let parts: Vec<&str> = line.split(',').map(|s| s.trim()).collect();
    let num = |i: usize| parts.get(i)
        .and_then(|v| v.parse::<f64>().ok())
        .filter(|v| v.is_finite());
    crate::hwinfo::filter_empty(serde_json::json!({
        "model": parts.first().copied(),
        "temp_c": num(6),
        "fan_pct": num(7),
        "core_clock_mhz": num(8),
        "mem_clock_mhz": num(9),
        "driver_version": parts.get(10).copied()
            .filter(|v| !v.is_empty() && *v != "[N/A]"),
    }))
}

/// Dynamic gauge full-scale from measured limits/peaks only —
/// never a fixed number. GPU power limit when known plus
/// observed CPU peak headroom; observed total peak headroom
/// always counts too, so the scale expands fast when the total
/// approaches it. Peaks are session peaks, so the max only
/// grows within a session (no sample-to-sample jitter, no
/// shrink flapping) and resets on restart. Rounded up to 50 W
/// steps, minimum 50 W — an N100 CPU-only gauge sits at 50 W,
/// a 350 W GPU + CPU desktop around 450 W. The same value rides
/// the stats payload, so desktop Settings and Companion agree.
pub fn watts_gauge_max(gpu_limit: Option<f64>, cpu_peak: f64, total_peak: f64) -> f64 {
    let from_limit = gpu_limit.map(|limit| limit + cpu_peak * 1.2).unwrap_or(0.0);
    let base = from_limit.max(total_peak * 1.15);
    ((base / 50.0).ceil() * 50.0).max(50.0)
}

/// Measured total: CPU package + GPU board, only the parts a
/// sensor actually reported. None when neither is measured —
/// the gauge hides rather than estimating.
pub fn combine_watts(cpu: Option<f64>, gpu: Option<f64>) -> Option<f64> {
    match (cpu, gpu) {
        (None, None) => None,
        (c, g) => Some(c.unwrap_or(0.0) + g.unwrap_or(0.0)),
    }
}

/// Estimated total PC draw at the wall (v2.8.0, Shawn's ask
/// 2026-12-25 — reversing the earlier measured-only rule for
/// this separate, clearly-labeled gauge). Model: measured
/// CPU+GPU plus a platform allowance for everything with no
/// sensor (board, RAM, storage, fans, USB), divided by PSU
/// efficiency. Class by what measured: a GPU board reading
/// means a desktop with a dGPU; macOS means a laptop; CPU
/// only elsewhere means a mini-PC/server. Returns
/// (estimated total, allowance, efficiency) or None when
/// nothing measured — no sensor, no estimate either.
pub fn estimated_total_watts(
    cpu: Option<f64>, gpu: Option<f64>, os: &str,
) -> Option<(f64, f64, f64)> {
    let measured = combine_watts(cpu, gpu)?;
    let (allowance, efficiency) = if gpu.is_some() {
        (45.0, 0.88)
    } else if os == "macos" {
        (8.0, 0.90)
    } else {
        (12.0, 0.85)
    };
    Some(((measured + allowance) / efficiency, allowance, efficiency))
}

/// LUID embedded in a GPU performance-counter instance name, e.g.
/// `pid_1234_luid_0x00000000_0x0000abcd_phys_0_eng_0_engtype_3D`
/// or `luid_0x00000000_0x0000abcd_phys_0`. Returns (low, high).
pub fn parse_instance_luid(name: &str) -> Option<(u32, i32)> {
    let rest = name.split("luid_").nth(1)?;
    let mut parts = rest.split('_');
    let high = u32::from_str_radix(parts.next()?.trim_start_matches("0x"), 16).ok()?;
    let low = u32::from_str_radix(parts.next()?.trim_start_matches("0x"), 16).ok()?;
    Some((low, high as i32))
}

/// Task Manager's GPU %: sum Utilization Percentage per engine type
/// (3D, Copy, VideoDecode, …) across processes for one adapter,
/// cap each type at 100, report the busiest type. Instances for
/// other adapters are ignored when the target LUID matches any.
pub fn aggregate_engine_util(
    items: &[(String, f64)],
    luid: Option<(u32, i32)>,
) -> Option<f64> {
    let matched: Vec<&(String, f64)> = match luid {
        Some(l) => {
            let m: Vec<_> = items
                .iter()
                .filter(|(n, _)| parse_instance_luid(n) == Some(l))
                .collect();
            if m.is_empty() {
                items.iter().collect()
            } else {
                m
            }
        }
        None => items.iter().collect(),
    };
    let mut by_type: std::collections::HashMap<&str, f64> = Default::default();
    for (name, value) in matched {
        if !value.is_finite() || *value < 0.0 {
            continue;
        }
        let kind = name.split("engtype_").nth(1).unwrap_or("all");
        *by_type.entry(kind).or_default() += value;
    }
    by_type
        .values()
        .map(|v| v.min(100.0))
        .fold(None, |acc: Option<f64>, v| Some(acc.map_or(v, |a| a.max(v))))
}

/// Dedicated + shared GPU memory in use (GB) for one adapter from
/// GPU Adapter Memory counter instances (values are bytes).
pub fn adapter_memory_used_gb(
    dedicated: &[(String, f64)],
    shared: &[(String, f64)],
    luid: Option<(u32, i32)>,
) -> Option<f64> {
    let sum = |items: &[(String, f64)]| -> Option<f64> {
        let matched: Vec<f64> = match luid {
            Some(l) => {
                let m: Vec<f64> = items
                    .iter()
                    .filter(|(n, _)| parse_instance_luid(n) == Some(l))
                    .map(|(_, v)| *v)
                    .collect();
                if m.is_empty() {
                    items.iter().map(|(_, v)| *v).collect()
                } else {
                    m
                }
            }
            None => items.iter().map(|(_, v)| *v).collect(),
        };
        let vals: Vec<f64> = matched
            .into_iter()
            .filter(|v| v.is_finite() && *v >= 0.0)
            .collect();
        if vals.is_empty() {
            None
        } else {
            Some(vals.iter().sum())
        }
    };
    match (sum(dedicated), sum(shared)) {
        (None, None) => None,
        (d, s) => Some((d.unwrap_or(0.0) + s.unwrap_or(0.0)) / 1_073_741_824.0),
    }
}

/// Stateful GPU sampler: the Windows performance-counter query must
/// stay open between 1s samples for the rate counter to mean
/// anything (first sample after opening has no baseline).
pub struct GpuSampler {
    #[cfg(target_os = "windows")]
    win: gpu_win::WinGpu,
    /// NVML handle, probed once: Some = library path (no
    /// process spawns), None = unavailable, use nvidia-smi.
    nvml: Option<Option<nvml::Nvml>>,
    /// nvidia-smi failure gate (patched 2026-12-28): an
    /// Intel-only mini spawned nvidia-smi ~3x/sample forever
    /// (65 spawns/22 samples in field log). After 3 straight
    /// failures, retry at most every 10 min.
    smi_failures: u32,
    smi_retry_at: Option<std::time::Instant>,
    /// nvidia-smi binary absent (spawn NotFound): permanent
    /// for this process — an Intel-only machine will not
    /// grow one, so never spawn/log it again. A binary that
    /// exists but fails keeps the 3x/10-min gate above (a
    /// driver could recover); absence cannot.
    smi_absent: bool,
    /// LHM/OHM WMI GPU temp cache + probe gate (AMD/Intel):
    /// PowerShell spawn at most every 30 s, absent = 10 min.
    lhm_cache: Option<(f64, std::time::Instant)>,
    lhm_retry_at: Option<std::time::Instant>,
}

impl GpuSampler {
    pub fn new() -> Self {
        GpuSampler {
            #[cfg(target_os = "windows")]
            win: gpu_win::WinGpu::new(),
            nvml: None,
            smi_failures: 0,
            smi_retry_at: None,
            smi_absent: false,
            lhm_cache: None,
            lhm_retry_at: None,
        }
    }
}

/// NVML via dynamic loading only — no link-time dependency, so
/// non-NVIDIA machines, the N100 server, and Mac/Linux builds
/// are unaffected; any failure falls back to nvidia-smi
/// exactly as before. Library names: nvml.dll (Windows driver
/// dir / System32), libnvidia-ml.so.1 (Linux). macOS has no
/// NVML; the probe simply fails there.
mod nvml {
    use std::ffi::{c_char, c_uint, c_ulonglong, c_void};

    type NvmlReturn = c_uint;
    type Device = *mut c_void;
    #[repr(C)]
    struct Utilization { gpu: c_uint, memory: c_uint }
    #[repr(C)]
    struct Memory { total: c_ulonglong, free: c_ulonglong, used: c_ulonglong }

    pub struct Nvml {
        device: Device,
        get_util: unsafe extern "C" fn(Device, *mut Utilization) -> NvmlReturn,
        get_mem: unsafe extern "C" fn(Device, *mut Memory) -> NvmlReturn,
        get_power: unsafe extern "C" fn(Device, *mut c_uint) -> NvmlReturn,
        get_limit: unsafe extern "C" fn(Device, *mut c_uint) -> NvmlReturn,
        get_name: unsafe extern "C" fn(Device, *mut c_char, c_uint) -> NvmlReturn,
        name: String,
        // Detail-group reads (v2.9.0), optional symbols.
        get_temp: Option<unsafe extern "C" fn(
            Device, c_uint, *mut c_uint) -> NvmlReturn>,
        get_fan: Option<unsafe extern "C" fn(
            Device, *mut c_uint) -> NvmlReturn>,
        get_clock: Option<unsafe extern "C" fn(
            Device, c_uint, *mut c_uint) -> NvmlReturn>,
        driver_version: Option<String>,
    }
    // The library stays loaded for the process life (never
    // dlclosed); the device handle is only used from the GPU
    // sampler thread.
    unsafe impl Send for Nvml {}

    #[cfg(target_os = "windows")]
    fn load_lib() -> Option<*mut c_void> {
        use windows_sys::Win32::System::LibraryLoader::LoadLibraryA;
        for name in ["nvml.dll\0",
                     "C:\\Windows\\System32\\nvml.dll\0"] {
            let h = unsafe { LoadLibraryA(name.as_ptr()) };
            if !h.is_null() { return Some(h as *mut c_void); }
        }
        None
    }
    #[cfg(not(target_os = "windows"))]
    fn load_lib() -> Option<*mut c_void> {
        extern "C" {
            fn dlopen(filename: *const c_char, flag: i32) -> *mut c_void;
        }
        for name in ["libnvidia-ml.so.1\0", "libnvidia-ml.so\0"] {
            let h = unsafe { dlopen(name.as_ptr() as *const c_char, 1) };
            if !h.is_null() { return Some(h); }
        }
        None
    }

    fn sym<T>(lib: *mut c_void, name: &str) -> Option<T> {
        let cname = std::ffi::CString::new(name).ok()?;
        #[cfg(target_os = "windows")]
        let addr = unsafe {
            windows_sys::Win32::System::LibraryLoader::GetProcAddress(
                lib as _, cname.as_ptr() as *const u8)
        };
        #[cfg(not(target_os = "windows"))]
        let addr = unsafe {
            extern "C" {
                fn dlsym(handle: *mut c_void, symbol: *const c_char)
                    -> *mut c_void;
            }
            let p = dlsym(lib, cname.as_ptr());
            if p.is_null() { None } else {
                Some(std::mem::transmute::<*mut c_void,
                    unsafe extern "C" fn() -> isize>(p))
            }
        };
        addr.map(|f| unsafe { std::mem::transmute_copy(&f) })
    }

    impl Nvml {
        pub fn probe() -> Option<Nvml> {
            let lib = load_lib()?;
            unsafe {
                let init: unsafe extern "C" fn() -> NvmlReturn =
                    sym(lib, "nvmlInit_v2")?;
                if init() != 0 { return None; }
                let get_handle: unsafe extern "C" fn(
                    c_uint, *mut Device) -> NvmlReturn =
                    sym(lib, "nvmlDeviceGetHandleByIndex_v2")?;
                let mut device: Device = std::ptr::null_mut();
                if get_handle(0, &mut device) != 0 || device.is_null() {
                    return None;
                }
                let get_name: unsafe extern "C" fn(
                    Device, *mut c_char, c_uint) -> NvmlReturn =
                    sym(lib, "nvmlDeviceGetName")?;
                let mut buf = [0 as c_char; 96];
                let name = if get_name(device, buf.as_mut_ptr(), 96) == 0 {
                    std::ffi::CStr::from_ptr(buf.as_ptr())
                        .to_string_lossy().into_owned()
                } else { "NVIDIA GPU".to_string() };
                let driver_version = sym::<unsafe extern "C" fn(
                    *mut c_char, c_uint) -> NvmlReturn>(
                    lib, "nvmlSystemGetDriverVersion")
                    .and_then(|f| {
                        let mut b = [0 as c_char; 80];
                        if f(b.as_mut_ptr(), 80) == 0 {
                            Some(std::ffi::CStr::from_ptr(b.as_ptr())
                                .to_string_lossy().into_owned())
                        } else { None }
                    });
                Some(Nvml {
                    device,
                    get_util: sym(lib, "nvmlDeviceGetUtilizationRates")?,
                    get_mem: sym(lib, "nvmlDeviceGetMemoryInfo")?,
                    get_power: sym(lib, "nvmlDeviceGetPowerUsage")?,
                    get_limit: sym(lib,
                        "nvmlDeviceGetPowerManagementLimit")?,
                    get_name,
                    name,
                    get_temp: sym(lib, "nvmlDeviceGetTemperature"),
                    get_fan: sym(lib, "nvmlDeviceGetFanSpeed"),
                    get_clock: sym(lib, "nvmlDeviceGetClockInfo"),
                    driver_version,
                })
            }
        }

        /// (name, util%, used GB, total GB, watts, limit W) —
        /// the same shape parse_nvidia_smi returns. Power is
        /// milliwatts in NVML.
        pub fn sample(&self)
            -> Option<(String, f64, f64, f64, Option<f64>, Option<f64>, Option<f64>)>
        {
            unsafe {
                let mut util = Utilization { gpu: 0, memory: 0 };
                if (self.get_util)(self.device, &mut util) != 0 {
                    return None;
                }
                let mut mem = Memory { total: 0, free: 0, used: 0 };
                if (self.get_mem)(self.device, &mut mem) != 0 {
                    return None;
                }
                let mut mw: c_uint = 0;
                let watts = if (self.get_power)(self.device, &mut mw) == 0
                    && mw > 0 { Some(mw as f64 / 1000.0) } else { None };
                let mut lim: c_uint = 0;
                let limit = if (self.get_limit)(self.device, &mut lim) == 0
                    && lim > 0 { Some(lim as f64 / 1000.0) } else { None };
                let _ = self.get_name;
                let mut temp: c_uint = 0;
                let temp_c = self.get_temp.and_then(|f|
                    (f(self.device, 0, &mut temp) == 0 && temp > 0)
                        .then_some(temp as f64))
                    .and_then(super::valid_temp_c);
                Some((self.name.clone(), util.gpu as f64,
                    mem.used as f64 / 1_073_741_824.0,
                    mem.total as f64 / 1_073_741_824.0,
                    watts, limit, temp_c))
            }
        }

        /// Detail group: temp/fan/clocks/driver. Called only
        /// while Companion asks for the gpu group.
        pub fn detail(&self) -> serde_json::Value {
            unsafe {
                let mut temp: c_uint = 0;
                // NVML_TEMPERATURE_GPU = 0
                let temp_c = self.get_temp.and_then(|f|
                    (f(self.device, 0, &mut temp) == 0 && temp > 0)
                        .then_some(temp));
                let mut fan: c_uint = 0;
                let fan_pct = self.get_fan.and_then(|f|
                    (f(self.device, &mut fan) == 0).then_some(fan));
                // NVML_CLOCK_GRAPHICS = 0, NVML_CLOCK_MEM = 2
                let clock = |kind: c_uint| -> Option<c_uint> {
                    let mut mhz: c_uint = 0;
                    self.get_clock.and_then(|f|
                        (f(self.device, kind, &mut mhz) == 0
                            && mhz > 0).then_some(mhz))
                };
                crate::hwinfo::filter_empty(serde_json::json!({
                    "model": self.name,
                    "temp_c": temp_c,
                    "fan_pct": fan_pct,
                    "core_clock_mhz": clock(0),
                    "mem_clock_mhz": clock(2),
                    "driver_version": self.driver_version,
                }))
            }
        }
    }
}

/// Record a GPU temp read + log availability transitions
/// (source / null reason), never values per-sample.
/// Hold the last measured temp through a transient null
/// (<=15 s, sampled_ms stays honest so Companion hides it
/// past that). Mac IOReport temp flickered null between
/// readings (2026-12-30); Windows already held, Mac/GPU
/// did not. Pure.
pub fn hold_temp(prev: Option<f64>, prev_ms: u64,
                 new: Option<f64>, now_ms: u64)
    -> Option<(f64, u64)> {
    match new {
        Some(t) => Some((t, now_ms)),
        None => prev
            .filter(|_| now_ms.saturating_sub(prev_ms) <= 15_000)
            .map(|t| (t, prev_ms)),
    }
}

fn set_gpu_temp(stats: &mut PcStats, temp_c: Option<f64>, source: &str) {
    match hold_temp(stats.gpu_temp_c,
                    stats.gpu_temp_sampled_ms, temp_c, now_ms()) {
        Some((t, at)) => {
            stats.gpu_temp_c = Some(t);
            stats.gpu_temp_sampled_ms = at;
            stats.gpu_temp_source = Some(source.to_string());
        }
        None => {
            stats.gpu_temp_c = None;
            stats.gpu_temp_sampled_ms = now_ms();
            stats.gpu_temp_source = Some(format!(
                "{source} unavailable (null reading)"));
        }
    }
    let vendor = stats.gpu_vendor.clone().unwrap_or_else(||
        stats.gpu_name.as_deref().map(gpu_vendor_from_name)
            .unwrap_or("unknown").to_string());
    stats.gpu_vendor = Some(vendor.clone());
    // Intel iGPU null is not a final state: the sampler owns
    // it (proxy or honest null, one writer). Logging it here
    // too alternated null/proxy through the dedupe key and
    // spammed gpu-thermal + the health line every cycle.
    if gpu_thermal_deferred_to_sampler(&vendor,
        stats.gpu_discrete, stats.gpu_temp_c) {
        return;
    }
    log_temp_state("gpu", stats.gpu_temp_c.is_some(),
        stats.gpu_temp_source.as_deref().unwrap_or(""));
    let src = stats.gpu_temp_source.clone().unwrap_or_default();
    log_gpu_thermal(&vendor, stats.gpu_temp_c, &src,
        if stats.gpu_temp_c.is_some() { "none" } else { &src },
        stats.gpu_temp_sampled_ms);
}

fn log_temp_state(which: &str, present: bool, source: &str) {
    use std::sync::Mutex;
    static LAST: Mutex<Option<String>> = Mutex::new(None);
    let state = format!("{which} present={present} source={source}");
    if let Ok(mut last) = LAST.lock() {
        // Per-sensor slot: cpu/gpu transitions both log.
        let slot = format!("{which}:");
        let prev = last.clone().unwrap_or_default();
        let mut parts: Vec<String> = prev.split('|')
            .filter(|p| !p.is_empty() && !p.starts_with(&slot))
            .map(String::from).collect();
        if !prev.split('|').any(|p| p == state) {
            crate::hap::tstat_log(&format!("temps: {state}"));
        }
        parts.push(state);
        *last = Some(parts.join("|"));
    }
}

/// May nvidia-smi be spawned at all? Absent binary: never
/// again. Present but failing: only once the retry gate
/// opens. Pure, unit-tested.
fn smi_spawn_allowed(absent: bool, failures: u32,
                     retry_due: bool) -> bool {
    !absent && (failures < 3 || retry_due)
}

/// A spawn error that means the binary does not exist —
/// the permanent-gate trigger. Other errors (permission,
/// transient) keep the retry gate.
fn smi_error_is_absent(kind: std::io::ErrorKind) -> bool {
    kind == std::io::ErrorKind::NotFound
}

fn sample_gpu(stats: &mut PcStats, sampler: &mut GpuSampler) {
    // macOS has no NVIDIA/NVML/nvidia-smi: GPU comes from
    // IOReport in the power sampler. Probing/spawning here
    // only logged failures on every Mac (2026-12-30).
    #[cfg(target_os = "macos")]
    {
        let _ = (stats, sampler);
        return;
    }
    // NVML first: a library call instead of a process spawn
    // every second. Probed once; unavailable (no NVIDIA, no
    // driver lib) falls through to nvidia-smi permanently.
    if sampler.nvml.is_none() {
        sampler.nvml = Some(nvml::Nvml::probe());
        crate::hap::tstat_log(if sampler.nvml.as_ref().unwrap().is_some() {
            "gpu: NVML library loaded — no nvidia-smi spawns"
        } else {
            "gpu: NVML unavailable — nvidia-smi fallback"
        });
    }
    if let Some(Some(nv)) = sampler.nvml.as_ref() {
        if let Some((name, util, used, total, watts, limit, temp_c)) = nv.sample() {
            NVML_READ_COUNT.fetch_add(1, Ordering::Relaxed);
            stats.gpu_name = Some(name);
            stats.gpu_pct = Some(util);
            stats.gpu_mem_used_gb = Some(used);
            stats.gpu_mem_total_gb = Some(total);
            stats.gpu_watts = watts;
            stats.gpu_watts_limit = limit;
            stats.gpu_vendor = Some("nvidia".into());
            stats.gpu_util_source = Some("nvml utilization.gpu".into());
            set_gpu_temp(stats, temp_c, "nvml temperature.gpu");
            if crate::hwinfo::group_demanded("gpu") {
                stats.gpu_detail = Some(nv.detail());
            }
            return;
        }
        // NVML read failed mid-run (driver reset?): fall back
        // to nvidia-smi for this sample, keep NVML for next.
    }
    if !smi_spawn_allowed(sampler.smi_absent,
        sampler.smi_failures,
        sampler.smi_retry_at
            .map(|t| std::time::Instant::now() >= t)
            .unwrap_or(true)) {
        // No NVIDIA here; counters path below only.
        stats.gpu_pct = None;
        stats.gpu_mem_used_gb = None;
        stats.gpu_mem_total_gb = None;
        stats.gpu_name = None;
        stats.gpu_util_source = None;
        stats.gpu_watts = None;
        stats.gpu_watts_limit = None;
        finish_non_nvidia_gpu(stats, sampler,
            "nvidia-smi absent/failing, gated");
        return;
    }
    if sampler.smi_failures >= 3 {
        // Retry gate opened: fresh failure budget.
        sampler.smi_failures = 0;
    }
    GPU_SPAWN_COUNT.fetch_add(1, Ordering::Relaxed);
    let detail = crate::hwinfo::group_demanded("gpu");
    let mut cmd = std::process::Command::new("nvidia-smi");
    cmd.args([
        if detail {
            "--query-gpu=name,utilization.gpu,memory.used,memory.total,power.draw,power.limit,temperature.gpu,fan.speed,clocks.gr,clocks.mem,driver_version"
        } else {
            "--query-gpu=name,utilization.gpu,memory.used,memory.total,power.draw,power.limit,temperature.gpu"
        },
        "--format=csv,noheader,nounits",
    ]);
    let spawned = crate::output_logged(
        "gpu-nvidia-smi", "nvidia-smi",
        &["--query-gpu".into()], &mut cmd);
    if let Err(e) = &spawned {
        if smi_error_is_absent(e.kind()) && !sampler.smi_absent {
            sampler.smi_absent = true;
            crate::hap::tstat_log(
                "gpu: nvidia-smi not found — no NVIDIA here, not spawning it again");
        }
    }
    if let Ok(out) = spawned {
        if out.status.success() {
            let text = String::from_utf8_lossy(&out.stdout);
            if let Some((name, util, used, total, watts, limit, temp_c)) =
                text.lines().next().and_then(parse_nvidia_smi)
            {
                stats.gpu_name = Some(name);
                stats.gpu_pct = Some(util);
                stats.gpu_mem_used_gb = Some(used);
                stats.gpu_mem_total_gb = Some(total);
                stats.gpu_watts = watts;
                stats.gpu_watts_limit = limit;
                sampler.smi_failures = 0;
                stats.gpu_vendor = Some("nvidia".into());
                stats.gpu_util_source = Some("nvidia-smi utilization.gpu".into());
                set_gpu_temp(stats, temp_c, "nvidia-smi temperature.gpu");
                if detail {
                    if let Some(line) = text.lines().next() {
                        stats.gpu_detail =
                            Some(parse_nvidia_smi_detail(line));
                    }
                }
                return;
            }
        }
    }
    sampler.smi_failures += 1;
    if sampler.smi_failures >= 3 {
        sampler.smi_retry_at = Some(std::time::Instant::now()
            + Duration::from_secs(600));
        crate::hap::tstat_log(
            "gpu: nvidia-smi failed 3x — gating spawns to every 10 min (no NVIDIA?)");
    }
    // No NVIDIA: clear stale fields, then Windows counters + DXGI
    // (integrated graphics / AMD). Other OSes report null GPU.
    stats.gpu_pct = None;
    stats.gpu_mem_used_gb = None;
    stats.gpu_mem_total_gb = None;
    stats.gpu_name = None;
    stats.gpu_util_source = None;
    stats.gpu_watts = None;
    stats.gpu_watts_limit = None;
    finish_non_nvidia_gpu(stats, sampler,
        "nvidia path failed this sample");
}

/// Non-NVIDIA GPU finish (vendor-generic, 2026-12-30):
/// Windows counters/DXGI name the adapter + vendor, then
/// LHM/OHM WMI measured temp if running; Intel iGPU falls
/// to the labeled package-DTS proxy at merge time (the GPU
/// thread has no CPU temp), AMD/unknown stay honest null
/// with the fallback reason in gpu_temp_source + log.
fn finish_non_nvidia_gpu(stats: &mut PcStats,
                         sampler: &mut GpuSampler,
                         nvidia_note: &str) {
    #[cfg(target_os = "windows")]
    sampler.win.sample(stats);
    let vendor = stats.gpu_vendor.clone().unwrap_or_else(||
        stats.gpu_name.as_deref().map(gpu_vendor_from_name)
            .unwrap_or("unknown").to_string());
    stats.gpu_vendor = Some(vendor.clone());
    #[cfg(target_os = "windows")]
    let lhm = sampler.lhm_gpu_temp();
    #[cfg(not(target_os = "windows"))]
    let lhm: Option<f64> = None;
    let _ = sampler;
    if let Some(t) = lhm {
        let (src, _) = gpu_temp_choice(&vendor,
            false, false, true, false);
        for g in stats.gpus.iter_mut().filter(|g| g.primary) {
            g.temp_c = Some(t);
            g.temp_source = Some(src.into());
        }
        set_gpu_temp(stats, Some(t), src);
        return;
    }
    let driver_dll = gpu_driver_dll_present(&vendor);
    let fallback = gpu_temp_fallback(&vendor,
        stats.gpu_discrete, driver_dll);
    // Intel: source names the pending proxy so merge can
    // fill it; the value stays null until package DTS lands.
    set_gpu_temp(stats, None, &format!(
        "{fallback}; {nvidia_note}"));
}

/// Vendor driver DLL presence (ADL / IGCL) for fallback
/// honesty; presence alone never fabricates a reading.
fn gpu_driver_dll_present(vendor: &str) -> bool {
    #[cfg(target_os = "windows")]
    {
        let names: &[&str] = match vendor {
            "amd" => &["atiadlxx.dll", "atiadlxy.dll"],
            "intel" => &["IntelControlLib.dll", "ze_loader.dll"],
            _ => &[],
        };
        names.iter().any(|n| std::path::Path::new(
            &format!(r"C:\Windows\System32\{n}")).exists())
    }
    #[cfg(not(target_os = "windows"))]
    { let _ = vendor; false }
}

impl GpuSampler {
    /// LHM/OHM WMI GPU temperature (Windows): cached 30 s,
    /// absent/failing gated to one probe per 10 min.
    #[cfg(target_os = "windows")]
    fn lhm_gpu_temp(&mut self) -> Option<f64> {
        if let Some((t, at)) = self.lhm_cache {
            if at.elapsed() < Duration::from_secs(30) {
                return Some(t);
            }
        }
        if self.lhm_retry_at
            .map(|t| std::time::Instant::now() < t)
            .unwrap_or(false) {
            return None;
        }
        let script = "foreach ($ns in 'root/LibreHardwareMonitor','root/OpenHardwareMonitor') { try { $s = Get-CimInstance -Namespace $ns -ClassName Sensor -ErrorAction Stop | Where-Object { $_.SensorType -eq 'Temperature' -and $_.Name -match 'GPU' } | Select-Object -First 1; if ($s) { [Console]::Out.Write($s.Value); exit 0 } } catch {} }";
        let mut cmd = std::process::Command::new("powershell");
        cmd.args(["-NoProfile", "-Command", script]);
        let out = crate::output_logged("gpu-lhm-wmi",
            "powershell", &["-NoProfile".into()], &mut cmd).ok();
        let temp = out.filter(|o| o.status.success())
            .and_then(|o| parse_lhm_gpu_temp(
                &String::from_utf8_lossy(&o.stdout)));
        match temp {
            Some(t) => {
                self.lhm_cache =
                    Some((t, std::time::Instant::now()));
                Some(t)
            }
            None => {
                self.lhm_retry_at = Some(
                    std::time::Instant::now()
                        + Duration::from_secs(600));
                None
            }
        }
    }
}

#[cfg(target_os = "windows")]
mod gpu_win {
    //! Integrated/AMD GPU via PDH counters + DXGI adapter info,
    //! hand-rolled FFI (no new dependencies), same style as the
    //! GetSystemTimes sampler below.
    use std::ffi::c_void;

    #[repr(C)]
    struct Guid {
        data1: u32,
        data2: u16,
        data3: u16,
        data4: [u8; 8],
    }
    // IID_IDXGIFactory1
    const IID_IDXGI_FACTORY1: Guid = Guid {
        data1: 0x770aae78,
        data2: 0xf26f,
        data3: 0x4dba,
        data4: [0xa8, 0x29, 0x25, 0x3c, 0x83, 0xd1, 0xb3, 0x87],
    };

    #[repr(C)]
    #[derive(Clone, Copy, Default)]
    struct Luid {
        low: u32,
        high: i32,
    }

    #[repr(C)]
    struct AdapterDesc1 {
        description: [u16; 128],
        vendor_id: u32,
        device_id: u32,
        sub_sys_id: u32,
        revision: u32,
        dedicated_video_memory: usize,
        dedicated_system_memory: usize,
        shared_system_memory: usize,
        adapter_luid: Luid,
        flags: u32,
    }

    #[link(name = "dxgi")]
    extern "system" {
        fn CreateDXGIFactory1(riid: *const Guid, factory: *mut *mut c_void) -> i32;
    }
    #[link(name = "pdh")]
    extern "system" {
        fn PdhOpenQueryW(data_source: *const u16, user_data: usize, query: *mut isize) -> u32;
        fn PdhAddEnglishCounterW(
            query: isize,
            full_counter_path: *const u16,
            user_data: usize,
            counter: *mut isize,
        ) -> u32;
        fn PdhCollectQueryData(query: isize) -> u32;
        fn PdhGetFormattedCounterArrayW(
            counter: isize,
            format: u32,
            buffer_size: *mut u32,
            item_count: *mut u32,
            item_buffer: *mut FmtItem,
        ) -> u32;
        fn PdhCloseQuery(query: isize) -> u32;
    }

    const PDH_FMT_DOUBLE: u32 = 0x0000_0200;
    const PDH_MORE_DATA: u32 = 0x8000_07d2;

    #[repr(C)]
    struct FmtValue {
        status: u32,
        _pad: u32,
        value: f64,
    }
    #[repr(C)]
    struct FmtItem {
        name: *const u16,
        value: FmtValue,
    }

    type ReleaseFn = unsafe extern "system" fn(*mut c_void) -> u32;

    unsafe fn vtable_fn<T>(obj: *mut c_void, index: usize) -> T {
        let vtable = *(obj as *mut *mut usize);
        std::mem::transmute_copy(&*vtable.add(index))
    }

    unsafe fn release(obj: *mut c_void) {
        if !obj.is_null() {
            let f: ReleaseFn = vtable_fn(obj, 2);
            f(obj);
        }
    }

    pub struct Adapter {
        name: String,
        vendor_id: u32,
        total_gb: Option<f64>,
        dedicated_gb: f64,
        luid: (u32, i32),
    }

    /// Best hardware adapter from DXGI: name (e.g. "Intel(R) UHD
    /// Graphics 730"), total GPU memory (dedicated + shared — for
    /// integrated graphics the shared pool is the usable VRAM), and
    /// LUID to match performance-counter instances.
    fn dxgi_adapters() -> Vec<Adapter> {
        unsafe {
            let mut factory: *mut c_void = std::ptr::null_mut();
            if CreateDXGIFactory1(&IID_IDXGI_FACTORY1, &mut factory) < 0 || factory.is_null() {
                return Vec::new();
            }
            // IDXGIFactory1::EnumAdapters1 is vtable slot 12.
            type EnumAdapters1 =
                unsafe extern "system" fn(*mut c_void, u32, *mut *mut c_void) -> i32;
            let enum_adapters: EnumAdapters1 = vtable_fn(factory, 12);
            let mut all: Vec<Adapter> = Vec::new();
            for i in 0..16u32 {
                let mut adapter: *mut c_void = std::ptr::null_mut();
                if enum_adapters(factory, i, &mut adapter) < 0 || adapter.is_null() {
                    break;
                }
                // IDXGIAdapter1::GetDesc1 is vtable slot 10.
                type GetDesc1 = unsafe extern "system" fn(*mut c_void, *mut AdapterDesc1) -> i32;
                let get_desc: GetDesc1 = vtable_fn(adapter, 10);
                let mut desc = AdapterDesc1 {
                    description: [0; 128],
                    vendor_id: 0,
                    device_id: 0,
                    sub_sys_id: 0,
                    revision: 0,
                    dedicated_video_memory: 0,
                    dedicated_system_memory: 0,
                    shared_system_memory: 0,
                    adapter_luid: Luid::default(),
                    flags: 0,
                };
                let hr = get_desc(adapter, &mut desc);
                release(adapter);
                if hr < 0 {
                    continue;
                }
                // DXGI_ADAPTER_FLAG_SOFTWARE = 2 (WARP / Basic Render).
                if desc.flags & 2 != 0 {
                    continue;
                }
                let end = desc
                    .description
                    .iter()
                    .position(|&c| c == 0)
                    .unwrap_or(desc.description.len());
                let name = String::from_utf16_lossy(&desc.description[..end])
                    .trim()
                    .to_string();
                if name.is_empty() {
                    continue;
                }
                let total_bytes =
                    desc.dedicated_video_memory + desc.shared_system_memory;
                let cand = Adapter {
                    vendor_id: desc.vendor_id,
                    dedicated_gb: desc.dedicated_video_memory
                        as f64 / 1_073_741_824.0,
                    name,
                    total_gb: (total_bytes > 0)
                        .then(|| total_bytes as f64 / 1_073_741_824.0),
                    luid: (desc.adapter_luid.low, desc.adapter_luid.high),
                };
                // Same adapter can enumerate twice (mirror /
                // duplicate LUID, field 2026-12-30 server):
                // one GPU, one line.
                if !all.iter().any(|a: &Adapter| a.luid == cand.luid) {
                    all.push(cand);
                }
            }
            release(factory);
            all
        }
    }

    fn wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(std::iter::once(0)).collect()
    }

    pub struct WinGpu {
        query: isize,
        engine: isize,
        dedicated: isize,
        shared: isize,
    }

    impl WinGpu {
        pub fn new() -> Self {
            WinGpu {
                query: 0,
                engine: 0,
                dedicated: 0,
                shared: 0,
            }
        }

        fn ensure_query(&mut self) -> bool {
            if self.query != 0 {
                return true;
            }
            unsafe {
                let mut query: isize = 0;
                if PdhOpenQueryW(std::ptr::null(), 0, &mut query) != 0 || query == 0 {
                    return false;
                }
                let add = |path: &str| -> isize {
                    let mut counter: isize = 0;
                    let p = wide(path);
                    if PdhAddEnglishCounterW(query, p.as_ptr(), 0, &mut counter) != 0 {
                        0
                    } else {
                        counter
                    }
                };
                self.engine = add(r"\GPU Engine(*)\Utilization Percentage");
                self.dedicated = add(r"\GPU Adapter Memory(*)\Dedicated Usage");
                self.shared = add(r"\GPU Adapter Memory(*)\Shared Usage");
                if self.engine == 0 && self.dedicated == 0 && self.shared == 0 {
                    PdhCloseQuery(query);
                    return false;
                }
                self.query = query;
                // Baseline collect: the rate counter needs a prior
                // sample before Utilization Percentage is valid.
                PdhCollectQueryData(self.query);
                true
            }
        }

        fn counter_items(&self, counter: isize) -> Vec<(String, f64)> {
            if counter == 0 {
                return Vec::new();
            }
            unsafe {
                let mut buffer_size: u32 = 0;
                let mut item_count: u32 = 0;
                let status = PdhGetFormattedCounterArrayW(
                    counter,
                    PDH_FMT_DOUBLE,
                    &mut buffer_size,
                    &mut item_count,
                    std::ptr::null_mut(),
                );
                if status != PDH_MORE_DATA || buffer_size == 0 {
                    return Vec::new();
                }
                // u64 backing store keeps FmtItem alignment.
                let mut buffer = vec![0u64; (buffer_size as usize).div_ceil(8)];
                let status = PdhGetFormattedCounterArrayW(
                    counter,
                    PDH_FMT_DOUBLE,
                    &mut buffer_size,
                    &mut item_count,
                    buffer.as_mut_ptr() as *mut FmtItem,
                );
                if status != 0 {
                    return Vec::new();
                }
                let items = std::slice::from_raw_parts(
                    buffer.as_ptr() as *const FmtItem,
                    item_count as usize,
                );
                items
                    .iter()
                    .filter(|it| it.value.status <= 1 && !it.name.is_null())
                    .map(|it| {
                        let mut len = 0usize;
                        while len < 1024 && *it.name.add(len) != 0 {
                            len += 1;
                        }
                        (
                            String::from_utf16_lossy(std::slice::from_raw_parts(
                                it.name, len,
                            )),
                            it.value.value,
                        )
                    })
                    .collect()
            }
        }

        pub fn sample(&mut self, stats: &mut super::PcStats) {
            let adapters = dxgi_adapters();
            let dedicated: Vec<f64> = adapters.iter()
                .map(|a| a.dedicated_gb).collect();
            let primary = super::gpu_primary_index(&dedicated);
            stats.gpus = adapters.iter().enumerate()
                .map(|(i, a)| {
                    let vendor = super::gpu_vendor_from_pci_id(
                        a.vendor_id).to_string();
                    let discrete = super::is_discrete_gpu(
                        &a.name, a.dedicated_gb);
                    super::GpuInfo {
                        name: a.name.clone(),
                        temp_source: Some(
                            super::gpu_temp_fallback(
                                &vendor, discrete, false)),
                        vendor, discrete,
                        primary: Some(i) == primary,
                        mem_total_gb: a.total_gb,
                        temp_c: None,
                    }
                }).collect();
            let adapter = primary.and_then(|i| adapters.get(i));
            if let Some(a) = adapter {
                stats.gpu_vendor = Some(
                    super::gpu_vendor_from_pci_id(a.vendor_id)
                        .to_string());
                stats.gpu_discrete = super::is_discrete_gpu(
                    &a.name, a.dedicated_gb);
                stats.gpu_name = Some(a.name.clone());
                stats.gpu_mem_total_gb = a.total_gb;
            }
            if !self.ensure_query() {
                return;
            }
            unsafe {
                if PdhCollectQueryData(self.query) != 0 {
                    return;
                }
            }
            let luid = adapter.map(|a| a.luid);
            let engine = self.counter_items(self.engine);
            if let Some(pct) = super::aggregate_engine_util(&engine, luid) {
                stats.gpu_pct = Some(pct);
                stats.gpu_util_source = Some("windows gpu engine counters".into());
                if stats.gpu_name.is_none() {
                    stats.gpu_name = Some("GPU".into());
                }
            }
            let dedicated = self.counter_items(self.dedicated);
            let shared = self.counter_items(self.shared);
            if let Some(used) = super::adapter_memory_used_gb(&dedicated, &shared, luid) {
                stats.gpu_mem_used_gb = Some(match stats.gpu_mem_total_gb {
                    Some(total) if total > 0.0 => used.min(total),
                    _ => used,
                });
            }
        }
    }

    impl Drop for WinGpu {
        fn drop(&mut self) {
            if self.query != 0 {
                unsafe {
                    PdhCloseQuery(self.query);
                }
            }
        }
    }
}


// ---- CPU / RAM per OS -------------------------------------------------

#[cfg(target_os = "windows")]
mod os {
    #[repr(C)]
    #[derive(Default, Clone, Copy)]
    struct FileTime {
        low: u32,
        high: u32,
    }
    impl FileTime {
        fn ticks(&self) -> u64 {
            ((self.high as u64) << 32) | self.low as u64
        }
    }
    #[repr(C)]
    #[derive(Default)]
    struct MemoryStatusEx {
        length: u32,
        memory_load: u32,
        total_phys: u64,
        avail_phys: u64,
        total_page_file: u64,
        avail_page_file: u64,
        total_virtual: u64,
        avail_virtual: u64,
        avail_extended_virtual: u64,
    }
    #[repr(C)]
    #[derive(Default)]
    struct LastInputInfo {
        size: u32,
        time: u32,
    }
    #[link(name = "wtsapi32")]
    extern "system" {
        fn GetSystemTimes(idle: *mut FileTime, kernel: *mut FileTime, user: *mut FileTime) -> i32;
        fn GlobalMemoryStatusEx(status: *mut MemoryStatusEx) -> i32;
        fn GetLastInputInfo(info: *mut LastInputInfo) -> i32;
        fn GetTickCount64() -> u64;
        fn WTSGetActiveConsoleSessionId() -> u32;
        fn WTSQuerySessionInformationW(
            server: isize,
            session_id: u32,
            info_class: i32,
            buffer: *mut *mut u8,
            bytes_returned: *mut u32,
        ) -> i32;
        fn WTSFreeMemory(memory: *mut u8);
    }

    /// Idle seconds in the interactive console session.
    /// WTSSessionInfo works from the SYSTEM service too;
    /// GetLastInputInfo is the fallback for the GUI process.
    fn user_idle_secs() -> Option<u64> {
        unsafe {
            let session = WTSGetActiveConsoleSessionId();
            if session != u32::MAX {
                let mut buffer: *mut u8 = std::ptr::null_mut();
                let mut bytes = 0u32;
                // WTSSessionInfo = 24. WTSINFO (x64): LastInputTime
                // at +56, CurrentTime at +72, both FILETIME ticks.
                if WTSQuerySessionInformationW(
                    0, session, 24, &mut buffer, &mut bytes,
                ) != 0 && !buffer.is_null() && bytes >= 80 {
                    let last = std::ptr::read_unaligned(buffer.add(56) as *const i64);
                    let current = std::ptr::read_unaligned(buffer.add(72) as *const i64);
                    WTSFreeMemory(buffer);
                    if last > 0 && current >= last {
                        return Some(((current - last) / 10_000_000) as u64);
                    }
                } else if !buffer.is_null() {
                    WTSFreeMemory(buffer);
                }
            }
            let mut info = LastInputInfo {
                size: std::mem::size_of::<LastInputInfo>() as u32,
                time: 0,
            };
            if GetLastInputInfo(&mut info) != 0 {
                let now = GetTickCount64();
                // LastInputInfo.time is the low 32 bits of tick count.
                let mut last = (now & !0xffff_ffffu64) | info.time as u64;
                if last > now {
                    last = last.saturating_sub(1u64 << 32);
                }
                return Some(now.saturating_sub(last) / 1000);
            }
        }
        None
    }

    pub struct Sampler {
        prev: Option<(u64, u64)>, // (idle, total)
    }
    impl Sampler {
        pub fn new() -> Self {
            Sampler { prev: None }
        }
        pub fn sample(&mut self, stats: &mut super::PcStats) {
            stats.user_idle_secs = user_idle_secs();
            unsafe {
                let (mut idle, mut kernel, mut user) =
                    (FileTime::default(), FileTime::default(), FileTime::default());
                if GetSystemTimes(&mut idle, &mut kernel, &mut user) != 0 {
                    // Kernel time includes idle.
                    let total = kernel.ticks() + user.ticks();
                    let idle_t = idle.ticks();
                    if let Some((prev_idle, prev_total)) = self.prev {
                        let dt = total.saturating_sub(prev_total);
                        let di = idle_t.saturating_sub(prev_idle);
                        if dt > 0 {
                            stats.cpu_pct =
                                Some((100.0 * (1.0 - di as f64 / dt as f64)).clamp(0.0, 100.0));
                        }
                    }
                    self.prev = Some((idle_t, total));
                }
                let mut mem = MemoryStatusEx {
                    length: std::mem::size_of::<MemoryStatusEx>() as u32,
                    ..Default::default()
                };
                if GlobalMemoryStatusEx(&mut mem) != 0 && mem.total_phys > 0 {
                    let total_gb = mem.total_phys as f64 / 1_073_741_824.0;
                    let used_gb =
                        (mem.total_phys - mem.avail_phys) as f64 / 1_073_741_824.0;
                    stats.ram_total_gb = Some(total_gb);
                    stats.ram_used_gb = Some(used_gb);
                    stats.ram_pct = Some(100.0 * used_gb / total_gb);
                }
            }
        }
    }
}

#[cfg(target_os = "linux")]
mod os {
    pub struct Sampler {
        prev: Option<(u64, u64)>,
    }
    impl Sampler {
        pub fn new() -> Self {
            Sampler { prev: None }
        }
        pub fn sample(&mut self, stats: &mut super::PcStats) {
            if let Ok(text) = std::fs::read_to_string("/proc/stat") {
                if let Some(line) = text.lines().next() {
                    let nums: Vec<u64> = line
                        .split_whitespace()
                        .skip(1)
                        .filter_map(|s| s.parse().ok())
                        .collect();
                    if nums.len() >= 5 {
                        let idle = nums[3] + nums[4];
                        let total: u64 = nums.iter().sum();
                        if let Some((pi, pt)) = self.prev {
                            let dt = total.saturating_sub(pt);
                            let di = idle.saturating_sub(pi);
                            if dt > 0 {
                                stats.cpu_pct = Some(
                                    (100.0 * (1.0 - di as f64 / dt as f64)).clamp(0.0, 100.0),
                                );
                            }
                        }
                        self.prev = Some((idle, total));
                    }
                }
            }
            if let Ok(text) = std::fs::read_to_string("/proc/meminfo") {
                let get = |key: &str| -> Option<f64> {
                    text.lines()
                        .find(|l| l.starts_with(key))?
                        .split_whitespace()
                        .nth(1)?
                        .parse::<f64>()
                        .ok()
                        .map(|kb| kb / 1_048_576.0)
                };
                if let (Some(total), Some(avail)) = (get("MemTotal:"), get("MemAvailable:")) {
                    stats.ram_total_gb = Some(total);
                    stats.ram_used_gb = Some(total - avail);
                    stats.ram_pct = Some(100.0 * (total - avail) / total);
                }
            }
        }
    }
}


/// CPU % from two Mach host_cpu_load_info tick snapshots
/// (user, system, idle, nice), wrapping u32 counters. Pure so
/// the math is testable off-Mac; the old code spawned
/// `top -l 2` (a full second of sampling) every 3 s sample.
pub fn cpu_pct_from_ticks(prev: [u32; 4], cur: [u32; 4]) -> Option<f64> {
    let d: Vec<u64> = cur.iter().zip(prev.iter())
        .map(|(c, p)| c.wrapping_sub(*p) as u64).collect();
    let total: u64 = d.iter().sum();
    if total == 0 { return None; }
    Some((100.0 * (1.0 - d[2] as f64 / total as f64)).clamp(0.0, 100.0))
}

/// RAM (used_gb, pct) the same way the old vm_stat parse
/// computed it: used = total - (free + inactive +
/// speculative) pages. Pure; counts come from
/// host_statistics64 on macOS now, no vm_stat spawn.
pub fn ram_from_pages(total_gb: f64, page_size: f64,
                      free: u64, inactive: u64,
                      speculative: u64) -> Option<(f64, f64)> {
    if total_gb <= 0.0 || page_size <= 0.0 { return None; }
    let free_gb = (free + inactive + speculative) as f64
        * page_size / 1_073_741_824.0;
    let used = (total_gb - free_gb).clamp(0.0, total_gb);
    Some((used, 100.0 * used / total_gb))
}

#[cfg(target_os = "macos")]
mod os {
    // Native counters, no process spawns (patched
    // 2026-12-24): the old sampler spawned ioreg + top +
    // sysctl + vm_stat on every 3 s sample while demanded
    // (80 spawns/min, and `top -l 2` burned a second
    // sampling). CPU/RAM now come from Mach
    // host_statistics/host_statistics64, total RAM from
    // sysctlbyname (cached), idle from CoreGraphics. The
    // only remaining spawn in the mac stats path is pmset,
    // already cached to once per 15 s (~4/min).
    use std::ffi::c_void;

    #[link(name = "CoreGraphics", kind = "framework")]
    extern "C" {
        fn CGEventSourceSecondsSinceLastEventType(
            state: i32, event_type: u32) -> f64;
    }
    extern "C" {
        fn mach_host_self() -> u32;
        fn host_statistics(host: u32, flavor: i32,
                           info: *mut c_void,
                           count: *mut u32) -> i32;
        // HOST_VM_INFO64 is only served by the 64-bit
        // entry point; host_statistics rejects the flavor
        // (patched 2026-12-24: RAM showed --% on Mac).
        fn host_statistics64(host: u32, flavor: i32,
                             info: *mut c_void,
                             count: *mut u32) -> i32;
        fn sysctlbyname(name: *const u8, old: *mut c_void,
                        old_len: *mut usize,
                        new: *mut c_void, new_len: usize) -> i32;
    }
    const HOST_CPU_LOAD_INFO: i32 = 3;
    const HOST_VM_INFO64: i32 = 4;

    fn cpu_ticks() -> Option<[u32; 4]> {
        let mut ticks = [0u32; 4];
        let mut count = 4u32;
        let rc = unsafe {
            host_statistics(mach_host_self(), HOST_CPU_LOAD_INFO,
                            ticks.as_mut_ptr() as *mut c_void,
                            &mut count)
        };
        (rc == 0 && count >= 4).then_some(ticks)
    }

    /// (free, inactive, speculative) page counts from
    /// vm_statistics64. Layout (natural_t = u32 slots):
    /// free/active/inactive/wire at 0..4, then nine u64
    /// counters (18 slots), purgeable_count at 22,
    /// speculative_count at 23. Oversized buffer + count
    /// in/out, so a future struct growth cannot overflow.
    fn vm_pages() -> Option<(u64, u64, u64)> {
        let mut buf = [0u32; 64];
        let mut count = 64u32;
        let rc = unsafe {
            host_statistics64(mach_host_self(), HOST_VM_INFO64,
                            buf.as_mut_ptr() as *mut c_void,
                            &mut count)
        };
        if rc != 0 || count < 24 { return None; }
        Some((buf[0] as u64, buf[2] as u64, buf[23] as u64))
    }

    fn sysctl_u64(name: &[u8]) -> Option<u64> {
        let mut value = 0u64;
        let mut len = 8usize;
        let rc = unsafe {
            sysctlbyname(name.as_ptr(),
                         &mut value as *mut u64 as *mut c_void,
                         &mut len, std::ptr::null_mut(), 0)
        };
        // hw.memsize is u64, hw.pagesize is int: accept
        // either width into the zeroed buffer.
        (rc == 0 && (len == 4 || len == 8)).then_some(value)
    }

    pub struct Sampler {
        prev_ticks: Option<[u32; 4]>,
        prev_at: Option<std::time::Instant>,
        /// hw.memsize / hw.pagesize never change mid-run.
        ram_total_gb: Option<f64>,
        page_size: Option<f64>,
    }
    impl Sampler {
        pub fn new() -> Self {
            Sampler { prev_ticks: None, prev_at: None,
                      ram_total_gb: None, page_size: None }
        }
        pub fn sample(&mut self, stats: &mut super::PcStats) {
            stats.wake_assertions = super::mac_wake_assertions();
            // Seconds since last keyboard/mouse/trackpad
            // input (combined session state, any input type)
            // — the HIDIdleTime value ioreg used to print.
            let idle = unsafe {
                CGEventSourceSecondsSinceLastEventType(0, u32::MAX)
            };
            if idle.is_finite() && idle >= 0.0 {
                stats.user_idle_secs = Some(idle as u64);
            }
            if let Some(ticks) = cpu_ticks() {
                // Delta only over a fresh interval: after an
                // undemanded gap the ticks span the whole
                // gap and would report a stale average.
                let fresh = self.prev_at
                    .map(|at| at.elapsed()
                        < std::time::Duration::from_secs(30))
                    .unwrap_or(false);
                if fresh {
                    if let Some(prev) = self.prev_ticks {
                        if let Some(pct) =
                            super::cpu_pct_from_ticks(prev, ticks) {
                            stats.cpu_pct = Some(pct);
                        }
                    }
                }
                self.prev_ticks = Some(ticks);
                self.prev_at = Some(std::time::Instant::now());
            }
            if self.ram_total_gb.is_none() {
                self.ram_total_gb = sysctl_u64(b"hw.memsize\0")
                    .map(|b| b as f64 / 1_073_741_824.0);
                self.page_size = sysctl_u64(b"hw.pagesize\0")
                    .map(|b| b as f64);
            }
            if let (Some(total), Some(page)) =
                (self.ram_total_gb, self.page_size) {
                if let Some((free, inactive, speculative)) =
                    vm_pages() {
                    if let Some((used, pct)) = super::ram_from_pages(
                        total, page, free, inactive, speculative) {
                        stats.ram_total_gb = Some(total);
                        stats.ram_used_gb = Some(used);
                        stats.ram_pct = Some(pct);
                    }
                }
            }
        }
    }
}

#[cfg(not(any(target_os = "windows", target_os = "linux", target_os = "macos")))]
mod os {
    pub struct Sampler;
    impl Sampler {
        pub fn new() -> Self {
            Sampler
        }
        pub fn sample(&mut self, _stats: &mut super::PcStats) {}
    }
}

/// Demand gate (idle audit, tightened v2.6.0): sampling runs
/// ONLY while someone is actually reading stats — in every
/// mode, not just Server mode. Wattage is Companion-only and
/// Computer stats have no desktop surface, so a desktop nobody
/// is polling has no reason to read PawnIO MSRs, spawn
/// nvidia-smi, query PDH, or touch IOReport. The endpoint
/// stamps `note_demand` on every /power/stats and
/// /power/processes hit; Companion polls ~1 s in-app (5 s for
/// non-selected PCs), so the 90 s silence lease (below)
/// keeps cadence identical while watched, rides out bursty
/// polling gaps, and still drops to zero sampling when
/// nobody is looking. Demand start/stop transitions log once each, with
/// the sample/spawn counters, so the saving is measurable.
static LAST_DEMAND_MS: AtomicU64 = AtomicU64::new(0);
static LOW_POWER: AtomicBool = AtomicBool::new(false);
/// Measurement counters: main samples, nvidia-smi spawns, NVML
/// reads. Before NVML, GPU sampling spawned nvidia-smi ~1/s
/// whenever demanded (and 24/7 outside Server mode).
pub static SAMPLE_COUNT: AtomicU64 = AtomicU64::new(0);
pub static GPU_SPAWN_COUNT: AtomicU64 = AtomicU64::new(0);
pub static NVML_READ_COUNT: AtomicU64 = AtomicU64::new(0);

pub fn set_low_power(on: bool) {
    LOW_POWER.store(on, Ordering::Relaxed);
    if on {
        // Fresh window so stats don't blank the moment it's enabled.
        note_demand();
    }
}
/// Asymmetric lease: demand starts sampling immediately,
/// but stopping needs ~90 s of silence. The old symmetric
/// 20 s window lapsed between bursty Companion polls
/// (backgrounded app, route failover, non-selected PC at
/// 5 s cadence with retries), churning start/stop and
/// re-warming counters/sensors every cycle.
const DEMAND_WINDOW_MS: u64 = 90_000;

pub fn note_demand() {
    LAST_DEMAND_MS.store(now_ms(), Ordering::Relaxed);
}

fn demanded_at(last: u64, now: u64) -> bool {
    last != 0 && now.saturating_sub(last) < DEMAND_WINDOW_MS
}

pub fn demanded() -> bool {
    // Strictly on demand in every mode (v2.6.0). Server mode
    // keeps its other low-power behaviours; stats demand no
    // longer depends on it.
    let _ = LOW_POWER.load(Ordering::Relaxed);
    demanded_at(LAST_DEMAND_MS.load(Ordering::Relaxed), now_ms())
}

/// Pure demand-transition decision for the once-only log.
pub fn demand_transition(was: bool, now: bool) -> Option<&'static str> {
    match (was, now) {
        (false, true) => Some("started"),
        (true, false) => Some("stopped"),
        _ => None,
    }
}

/// Start the sampler; returns the shared cache the endpoint reads.
/// Explicit opt-in: while `enabled` is false nothing is sampled at
/// all (no nvidia-smi, no counters) — the thread just waits. Same
/// while enabled but undemanded (see note_demand).
pub fn start_sampler(enabled: Arc<AtomicBool>) -> Arc<RwLock<PcStats>> {
    // Warm the cache for the first poll after launch.
    note_demand();
    let cache = Arc::new(RwLock::new(PcStats::default()));
    // HWinfo detail groups + estimate inventory (v2.9.0):
    // zero reads until Companion asks.
    crate::hwinfo::start_detail_sampler(enabled.clone(), cache.clone());
    // GPU core on its own 1s thread: utilization.gpu is the metric
    // NVIDIA overlay shows, and at the old 6s cadence it visibly
    // lagged the overlay. nvidia-smi spawn ~1/s only while enabled.
    {
        let shared = cache.clone();
        let enabled = enabled.clone();
        std::thread::spawn(move || {
            let mut gpu_sampler = GpuSampler::new();
            loop {
                let active = enabled.load(Ordering::Relaxed) && demanded();
                if active {
                    let mut gpu = PcStats::default();
                    sample_gpu(&mut gpu, &mut gpu_sampler);
                    if let Ok(mut slot) = shared.write() {
                        slot.gpu_pct = gpu.gpu_pct;
                        slot.gpu_mem_used_gb = gpu.gpu_mem_used_gb;
                        slot.gpu_mem_total_gb = gpu.gpu_mem_total_gb;
                        slot.gpu_name = gpu.gpu_name;
                        slot.gpu_vendor = gpu.gpu_vendor;
                        slot.gpu_discrete = gpu.gpu_discrete;
                        if !gpu.gpus.is_empty() {
                            // Preserve the iGPU package-DTS
                            // proxy the 3 s sampler set: this
                            // 1 s thread has no CPU temp and
                            // would null it every second
                            // (field 2026-12-30 server).
                            let proxy = slot.gpu_temp_source
                                .as_deref()
                                .filter(|s| s.contains("proxy"))
                                .and_then(|s| slot.gpu_temp_c
                                    .map(|t| (t, s.to_string())));
                            slot.gpus = gpu.gpus;
                            if let Some((t, src)) = proxy {
                                for g in slot.gpus.iter_mut()
                                    .filter(|g| g.primary) {
                                    if g.temp_c.is_none() {
                                        g.temp_c = Some(t);
                                        g.temp_source = Some(src.clone());
                                    }
                                }
                            }
                        }
                        slot.gpu_util_source = gpu.gpu_util_source;
                        slot.gpu_watts = gpu.gpu_watts;
                        slot.gpu_watts_limit = gpu.gpu_watts_limit;
                        // A null from this thread must not
                        // clobber sampler-owned Intel iGPU
                        // state (labeled proxy, or its honest
                        // null): the sampler is the single
                        // writer for that state, in the slot
                        // as well as the log. A stale measured
                        // temp is not sampler-owned and still
                        // yields to this thread's null, so the
                        // proxy can take over when LHM vanishes.
                        let keep_sampler = gpu.gpu_temp_c.is_none()
                            && gpu_thermal_deferred_to_sampler(
                                slot.gpu_vendor.as_deref()
                                    .unwrap_or(""),
                                gpu.gpu_discrete, None)
                            && slot.gpu_temp_source.as_deref()
                                .map(|s| s.contains("proxy")
                                    || s == gpu_temp_fallback(
                                        "intel", false, false))
                                .unwrap_or(false);
                        if gpu.gpu_temp_sampled_ms > 0
                            && !keep_sampler {
                            slot.gpu_temp_c = gpu.gpu_temp_c;
                            slot.gpu_temp_source = gpu.gpu_temp_source;
                            slot.gpu_temp_sampled_ms =
                                gpu.gpu_temp_sampled_ms;
                        }
                        if gpu.gpu_detail.is_some() {
                            slot.gpu_detail = gpu.gpu_detail;
                        }
                    }
                }
                std::thread::sleep(Duration::from_millis(if active { 1000 } else { 250 }));
            }
        });
    }
    // Disk read/write (overall + per-drive) on its own 1s thread:
    // PDH PhysicalDisk rate counters on Windows, /proc/diskstats
    // deltas on Linux. Only while stats are enabled.
    {
        let shared = cache.clone();
        let enabled = enabled.clone();
        std::thread::spawn(move || {
            let mut disk = disk::DiskSampler::new();
            loop {
                let active = enabled.load(Ordering::Relaxed) && demanded();
                if active {
                    if let Some((read, write, active, drives)) = disk.sample() {
                        if let Ok(mut slot) = shared.write() {
                            slot.disk_read_mbps = Some(read);
                            slot.disk_write_mbps = Some(write);
                            slot.disk_active_pct = active;
                            slot.disk_drives = drives;
                        }
                    }
                }
                std::thread::sleep(Duration::from_millis(if active { 1000 } else { 250 }));
            }
        });
    }
    let shared = cache.clone();
    std::thread::spawn(move || {
        let mut sampler = os::Sampler::new();
        let mut power = power::PowerSampler::new();
        let mut was_demanded = false;
        // Sampler timing: slow-cycle + start-to-start gap
        // (sleep/wake or a blocking sensor read stalls every
        // stats consumer; sampled_ms alone never said why).
        let mut prev_cycle_start: Option<std::time::Instant> = None;
        let mut last_slow_log: Option<std::time::Instant> = None;
        let mut suppressed_slow: u64 = 0;
        loop {
            if !enabled.load(Ordering::Relaxed) {
                if let Ok(mut slot) = shared.write() {
                    if slot.enabled { *slot = PcStats::default(); }
                }
                std::thread::sleep(Duration::from_millis(500));
                continue;
            }
            let is_demanded = demanded();
            if let Some(t) = demand_transition(was_demanded, is_demanded) {
                crate::hap::tstat_log(&format!(
                    "stats demand {t}: samples={} nvidia-smi-spawns={} nvml-reads={}",
                    SAMPLE_COUNT.load(Ordering::Relaxed),
                    GPU_SPAWN_COUNT.load(Ordering::Relaxed),
                    NVML_READ_COUNT.load(Ordering::Relaxed)));
            }
            was_demanded = is_demanded;
            if !is_demanded {
                prev_cycle_start = None;
                // Enabled but nobody polling: keep the flag (the
                // processes endpoint gates on it) and last values,
                // sample nothing — no PawnIO, no nvidia-smi/NVML,
                // no PDH, no IOReport.
                if let Ok(mut slot) = shared.write() {
                    slot.enabled = true;
                }
                std::thread::sleep(Duration::from_millis(250));
                continue;
            }
            let cycle_start = std::time::Instant::now();
            if let Some(prev) = prev_cycle_start {
                let gap_s = prev.elapsed().as_secs();
                // Nominal cadence is ~3 s + sample time; a
                // >15 s start-to-start gap while demanded is
                // sleep/wake or a wedged read, once per gap.
                if gap_s > 15 {
                    crate::hap::tstat_log(&format!(
                        "stats sampler gap: {gap_s}s between cycles (sleep/wake or stalled read); values were stale meanwhile"));
                }
            }
            prev_cycle_start = Some(cycle_start);
            SAMPLE_COUNT.fetch_add(1, Ordering::Relaxed);
            let mut stats = shared.read().map(|s| s.clone()).unwrap_or_default();
            sampler.sample(&mut stats);
            power.sample(&mut stats);
            stats.sampled_ms = now_ms();
            stats.enabled = true;
            if let Ok(mut slot) = shared.write() {
                // GPU thread may have written fresher core values
                // since our clone; don't roll them back.
                stats.gpu_pct = slot.gpu_pct;
                stats.gpu_mem_used_gb = slot.gpu_mem_used_gb;
                stats.gpu_mem_total_gb = slot.gpu_mem_total_gb;
                stats.gpu_name = slot.gpu_name.clone();
                stats.gpu_vendor = slot.gpu_vendor.clone();
                stats.gpu_discrete = slot.gpu_discrete;
                if !slot.gpus.is_empty() {
                    stats.gpus = slot.gpus.clone();
                }
                stats.gpu_util_source = slot.gpu_util_source.clone();
                stats.gpu_watts = slot.gpu_watts;
                stats.gpu_watts_limit = slot.gpu_watts_limit;
                stats.gpu_detail = slot.gpu_detail.clone();
                // GPU temp fresher on the 1 s thread (Mac: power
                // sampler just wrote it into stats; keep that).
                #[cfg(not(target_os = "macos"))]
                if slot.gpu_temp_sampled_ms > 0 {
                    stats.gpu_temp_c = slot.gpu_temp_c;
                    stats.gpu_temp_source =
                        slot.gpu_temp_source.clone();
                    stats.gpu_temp_sampled_ms =
                        slot.gpu_temp_sampled_ms;
                }
                // Intel iGPU proxy: package DTS, labeled.
                if let Some((t, src)) = igpu_proxy_temp_refresh(
                    stats.gpu_vendor.as_deref(),
                    stats.gpu_discrete,
                    stats.gpu_temp_c,
                    stats.gpu_temp_source.as_deref(),
                    // Measured package DTS directly; headline
                    // temp only when its source is DTS.
                    stats.cpu_package_temp_c.or_else(||
                        stats.cpu_temp_c.filter(|_| stats
                            .cpu_temp_source.as_deref()
                            .map(|s| s.contains("dts"))
                            .unwrap_or(false)))) {
                    let prev_age_ms = now_ms()
                        .saturating_sub(stats.gpu_temp_sampled_ms);
                    stats.gpu_temp_c = Some(t);
                    stats.gpu_temp_source = Some(src.into());
                    // Freshest honest stamp: this cycle's DTS
                    // read (cpu stamp can lag the cycle).
                    stats.gpu_temp_sampled_ms = stats
                        .cpu_temp_sampled_ms.max(stats.sampled_ms);
                    for g in stats.gpus.iter_mut()
                        .filter(|g| g.primary) {
                        g.temp_c = Some(t);
                        g.temp_source = Some(src.into());
                    }
                    log_temp_state("gpu", true, src);
                    log_gpu_thermal("intel", Some(t), src,
                        "no measured igpu sensor",
                        stats.gpu_temp_sampled_ms);
                    if prev_age_ms > 15_000 {
                        crate::hap::tstat_log(&format!(
                            "gpu-thermal proxy refresh: \
                             temp={t:.0}C prev_age_ms={prev_age_ms} \
                             sampled_ms={} age_ms={}",
                            stats.gpu_temp_sampled_ms,
                            now_ms().saturating_sub(
                                stats.gpu_temp_sampled_ms)));
                    }
                } else if gpu_thermal_deferred_to_sampler(
                    stats.gpu_vendor.as_deref().unwrap_or(""),
                    stats.gpu_discrete, None)
                    && !(stats.gpu_temp_c.is_some()
                        && !stats.gpu_temp_source.as_deref()
                            .map(|s| s.contains("proxy"))
                            .unwrap_or(false))
                    && !igpu_proxy_held(stats.gpu_temp_c,
                        stats.gpu_temp_source.as_deref(),
                        stats.gpu_temp_sampled_ms, now_ms()) {
                    // No package DTS either: the sampler (sole
                    // writer for this state) records the honest
                    // null once, then the 5-min failing
                    // heartbeat. Constant source string, so the
                    // dedupe key stays stable across cycles —
                    // the GPU thread's varying null note never
                    // reaches the log.
                    // Stale-proxy transition only: keep the
                    // proxy stamp so the line's sample age
                    // names how long DTS had been gone.
                    let prev_sampled_ms =
                        if stats.gpu_temp_source.as_deref()
                            .map(|s| s.contains("proxy"))
                            .unwrap_or(false) {
                            stats.gpu_temp_sampled_ms
                        } else { 0 };
                    let fallback =
                        gpu_temp_fallback("intel", false, false);
                    stats.gpu_temp_c = None;
                    stats.gpu_temp_source =
                        Some(fallback.clone());
                    stats.gpu_temp_sampled_ms = stats.sampled_ms;
                    for g in stats.gpus.iter_mut()
                        .filter(|g| g.primary) {
                        g.temp_c = None;
                        g.temp_source = Some(fallback.clone());
                    }
                    log_temp_state("gpu", false, &fallback);
                    log_gpu_thermal("intel", None,
                        &fallback, &fallback,
                        // Stale-proxy transition: age names
                        // how long DTS had been gone.
                        if prev_sampled_ms > 0 {
                            prev_sampled_ms
                        } else { stats.sampled_ms });
                }
                // Total/max must match the freshened GPU watts,
                // not the clone power.sample saw.
                stats.total_watts =
                    combine_watts(stats.cpu_watts, stats.gpu_watts);
                if stats.watts_max.is_none() {
                    stats.watts_max = stats.total_watts.map(|t| {
                        watts_gauge_max(stats.gpu_watts_limit,
                            stats.cpu_watts.unwrap_or(0.0), t)
                    });
                }
                stats.disk_read_mbps = slot.disk_read_mbps;
                stats.disk_write_mbps = slot.disk_write_mbps;
                stats.disk_active_pct = slot.disk_active_pct;
                stats.disk_drives = slot.disk_drives.clone();
                *slot = stats;
            }
            let cycle_ms = cycle_start.elapsed().as_millis() as u64;
            if cycle_ms >= 1500 {
                if slow_cycle_log_due(cycle_ms,
                    last_slow_log.map(|t| t.elapsed().as_secs())) {
                    crate::hap::tstat_log(&format!(
                        "stats sampler slow cycle: {cycle_ms}ms{}",
                        if suppressed_slow > 0 {
                            format!(" (+{suppressed_slow} slow cycles suppressed)")
                        } else { String::new() }));
                    suppressed_slow = 0;
                    last_slow_log = Some(std::time::Instant::now());
                } else {
                    suppressed_slow += 1;
                }
            }
            std::thread::sleep(Duration::from_millis(3000));
        }
    });
    cache
}


// ---- Wattage -----------------------------------------------------
// Measured CPU package + GPU board watts only (Shawn,
// 2026-12-23): no estimated allowance, no PSU curve, no
// calibration. CPU measured where a driverless source exists
// (Linux RAPL; Libre/OpenHardwareMonitor WMI on Windows when
// running), GPU via nvidia-smi power.draw. Anything without
// a sensor hides; no sensor at all hides the gauge.

mod power {
    use std::time::Instant;

    pub struct PowerSampler {
        /// Linux RAPL: (energy_uj, at).
        rapl_prev: Option<(u64, Instant)>,
        rapl_path: Option<String>,
        rapl_probed: bool,
        /// Windows PawnIO MSR reader (bundled signed driver +
        /// signed module; see assets/pawnio). None = unprobed.
        #[cfg(target_os = "windows")]
        pawn: Option<Option<crate::pawnio::MsrEnergy>>,
        /// Next PawnIO/WMI re-probe after a failed open. A
        /// failed first open (driver busy during an update,
        /// service restart race) used to hide CPU watts for
        /// the process's whole life (field 2026-12-26: server
        /// gauge vanished). Retry every 60 s instead.
        #[cfg(target_os = "windows")]
        sensor_retry_at: Option<Instant>,
        /// Windows LHM/OHM WMI fallback: None = unprobed,
        /// Some(false) = absent (never spawn PowerShell again),
        /// Some(true) = poll it (cached, it is not cheap).
        wmi_ok: Option<bool>,
        wmi_cache: Option<(f64, Option<f64>, Instant)>,
        /// macOS IOReport energy counters via macmon (MIT).
        #[cfg(target_os = "macos")]
        mac: Option<Option<macmon::Sampler>>,
        logged_source: Option<String>,
        /// Rendered/hidden state only — embedding rounded watts
        /// here logged nearly every 3 s sample. Values get a
        /// 5-minute summary instead.
        logged_rendered: Option<bool>,
        summary_at: Option<Instant>,
        summary_samples: u64,
        summary_last_total: Option<f64>,
        cpu_peak: f64,
        total_peak: f64,
        /// Last measured CPU watts + when: a transient PawnIO
        /// failure must not blank temp+watts for one sample
        /// (field 2026-12-28 desktop CPU -- while GPU showed).
        last_cpu_watts: Option<(f64, Instant)>,
        /// Thermal read stashed before a PawnIO handle drop
        /// (watts MSR failed): temp/throttling from that same
        /// sample must not blank just because watts did.
        #[allow(dead_code)] // Windows-only writer/reader
        pending_thermal: Option<super::CpuThermal>,
    }

    impl PowerSampler {
        pub fn new() -> Self {
            PowerSampler {
                rapl_prev: None,
                rapl_path: None,
                rapl_probed: false,
                #[cfg(target_os = "windows")]
                pawn: None,
                #[cfg(target_os = "windows")]
                sensor_retry_at: None,
                wmi_ok: None,
                wmi_cache: None,
                #[cfg(target_os = "macos")]
                mac: None,
                logged_source: None,
                logged_rendered: None,
                summary_at: None,
                summary_samples: 0,
                summary_last_total: None,
                cpu_peak: 0.0,
                total_peak: 0.0,
                last_cpu_watts: None,
                pending_thermal: None,
            }
        }

        fn log_once(&mut self, source: &str) {
            if self.logged_source.as_deref() != Some(source) {
                crate::hap::tstat_log(&format!("wattage source: {source}"));
                self.logged_source = Some(source.to_string());
            }
        }

        #[cfg(target_os = "linux")]
        fn cpu_measured(&mut self) -> (Option<f64>, &'static str) {
            if !self.rapl_probed {
                self.rapl_probed = true;
                for i in 0..4 {
                    let path = format!("/sys/class/powercap/intel-rapl:{i}/energy_uj");
                    if std::fs::read_to_string(&path).is_ok() {
                        self.rapl_path = Some(path);
                        break;
                    }
                }
            }
            let Some(path) = self.rapl_path.clone() else {
                return (None, "cpu sensor unavailable");
            };
            let Ok(energy) = std::fs::read_to_string(&path)
                .and_then(|s| s.trim().parse::<u64>().map_err(std::io::Error::other))
            else {
                return (None, "cpu sensor unavailable");
            };
            let now = Instant::now();
            let prev = self.rapl_prev.replace((energy, now));
            let Some((prev_energy, prev_at)) = prev else {
                return (None, "cpu rapl measured (priming)");
            };
            let dt = now.duration_since(prev_at).as_secs_f64();
            if dt < 0.5 {
                return (None, "cpu rapl measured (priming)");
            }
            match energy.checked_sub(prev_energy) {
                Some(delta) => (
                    Some(delta as f64 / 1_000_000.0 / dt),
                    "cpu rapl measured",
                ),
                None => (None, "cpu rapl measured (counter wrap)"),
            }
        }

        #[cfg(target_os = "windows")]
        fn cpu_measured(&mut self) -> (Option<f64>, &'static str) {
            // First choice: the bundled PawnIO path — signed
            // driver (installed by our installer) + signed
            // module embedded in this exe, reading the CPU's
            // own package-energy MSR. No separate app needed.
            let retry_due = self.sensor_retry_at
                .map(|t| Instant::now() >= t).unwrap_or(true);
            if (self.pawn.is_none()
                || matches!(self.pawn, Some(None))) && retry_due {
                self.pawn = Some(crate::pawnio::MsrEnergy::open());
                if matches!(self.pawn, Some(None)) {
                    self.sensor_retry_at = Some(Instant::now()
                        + std::time::Duration::from_secs(60));
                }
            }
            let pawn_open = matches!(self.pawn, Some(Some(_)));
            if let Some(Some(msr)) = self.pawn.as_mut() {
                if msr.rapl_available() {
                    let (w, source) = msr.sample();
                    if w.is_some()
                        || source != "cpu sensor unavailable" {
                        return (w, source);
                    }
                    // Stash temp/throttling before the drop
                    // below: watts failing must not blank a
                    // thermal reading this handle can still
                    // take (N100 field case, 2026-12-30).
                    self.pending_thermal =
                        Some(msr.cpu_thermal());
                } else {
                    // PawnIO open for temp/throttling, but this
                    // CPU exposes no readable RAPL/package-energy
                    // MSR: watts fall through to WMI below, the
                    // handle (and temp) stays. Temp used to be
                    // gated on RAPL opening, so such a CPU showed
                    // null temp despite a working DTS sensor.
                }
                if msr.rapl_available() {
                // MSR read failing on a live handle (driver
                // reset, sleep/hibernate, module evicted by
                // another process): drop the handle and reopen
                // shortly instead of hiding watts forever
                // (field 2026-12-26: server total went -- while
                // PawnIO had opened fine at service start).
                crate::hap::tstat_log(
                    "wattage: PawnIO MSR read failed; reopening driver");
                self.pawn = None;
                self.sensor_retry_at = Some(Instant::now()
                    + std::time::Duration::from_secs(5));
                return (None, "cpu sensor unavailable (reopening)");
                }
            }
            // Fallback: Libre/OpenHardwareMonitor WMI if the
            // user runs one (pre-2.5.0 behaviour).
            if self.wmi_ok == Some(false) {
                return (None, if pawn_open {
                    "cpu rapl/package-energy msr unavailable (pawnio temp only)"
                } else {
                    "cpu sensor unavailable"
                });
            }
            if let Some((w, _, at)) = self.wmi_cache {
                if at.elapsed() < std::time::Duration::from_secs(6) {
                    return (Some(w), "cpu libre/openhardwaremonitor wmi measured");
                }
            }
            let script = "foreach ($ns in 'root/LibreHardwareMonitor','root/OpenHardwareMonitor') {                 try { $all = Get-CimInstance -Namespace $ns -ClassName Sensor -ErrorAction Stop;                 $s = $all | Where-Object { $_.SensorType -eq 'Power' -and $_.Name -match 'Package' } |                 Select-Object -First 1;                 $t = $all | Where-Object { $_.SensorType -eq 'Temperature' -and $_.Name -match 'Package|Tctl|CPU Core' } |                 Select-Object -First 1;                 if ($s) { [Console]::Out.Write(\"$($s.Value);$($t.Value)\"); exit 0 } } catch {} }";
            let mut cmd = std::process::Command::new("powershell");
            cmd.args(["-NoProfile", "-NonInteractive", "-Command", script]);
            let Ok(out) = crate::output_logged(
                "cpu-wmi-powershell", "powershell",
                &["-NoProfile".into(), "-NonInteractive".into(),
                  "-Command".into(), script.to_string()],
                &mut cmd) else {
                self.wmi_ok = Some(false);
                return (None, "cpu sensor unavailable");
            };
            let text = String::from_utf8_lossy(&out.stdout);
            let mut fields = text.trim().split(';');
            let watts = fields.next()
                .and_then(|v| v.parse::<f64>().ok());
            let temp = fields.next()
                .and_then(|v| v.parse::<f64>().ok())
                .and_then(super::valid_temp_c);
            match watts {
                Some(w) if w.is_finite() && w >= 0.0 => {
                    self.wmi_ok = Some(true);
                    self.wmi_cache = Some((w, temp, Instant::now()));
                    (Some(w), "cpu libre/openhardwaremonitor wmi measured")
                }
                _ => {
                    if self.wmi_ok.is_none() {
                        crate::hap::tstat_log(if pawn_open {
                            "wattage: PawnIO open (temp/throttling) but no RAPL/package-energy MSR and no Libre/OpenHardwareMonitor WMI watts; cpu watts hidden, temp unaffected"
                        } else {
                            "wattage: no PawnIO driver and no Libre/OpenHardwareMonitor WMI sensor; cpu watts hidden"
                        });
                    }
                    self.wmi_ok = Some(false);
                    (None, if pawn_open {
                        "cpu rapl/package-energy msr unavailable (pawnio temp only)"
                    } else {
                        "cpu sensor unavailable"
                    })
                }
            }
        }

        #[cfg(target_os = "macos")]
        fn mac_measured(&mut self)
            -> (Option<f64>, Option<f64>, &'static str,
                Option<f64>, Option<f64>) {
            // IOReport "Energy Model" counters, unprivileged on
            // Apple Silicon — the same data powermetrics shows,
            // without root. Intel Macs / VMs report nothing and
            // the gauge hides; no estimate is substituted.
            if self.mac.is_none() {
                self.mac = Some(match macmon::Sampler::new() {
                    Ok(s) => Some(s),
                    Err(e) => {
                        crate::hap::tstat_log(&format!(
                            "wattage: IOReport sampler unavailable ({e}); mac watts hidden"
                        ));
                        None
                    }
                });
            }
            let Some(Some(sampler)) = self.mac.as_mut() else {
                return (None, None, "cpu+gpu sensor unavailable",
                    None, None);
            };
            match sampler.get_metrics_now() {
                Ok(m) => {
                    let cpu = (m.cpu_power > 0.0).then_some(m.cpu_power as f64);
                    let gpu = (m.gpu_power > 0.0).then_some(m.gpu_power as f64);
                    let cpu_t = m.temp.cpu_temp_avg
                        .map(|t| t as f64)
                        .and_then(super::valid_temp_c);
                    let gpu_t = m.temp.gpu_temp_avg
                        .map(|t| t as f64)
                        .and_then(super::valid_temp_c);
                    if cpu.is_none() && gpu.is_none() {
                        (None, None, "cpu+gpu ioreport counters idle/unavailable",
                            cpu_t, gpu_t)
                    } else {
                        (cpu, gpu, "cpu+gpu ioreport measured",
                            cpu_t, gpu_t)
                    }
                }
                Err(_) => (None, None, "cpu+gpu sensor unavailable",
                    None, None),
            }
        }

        #[cfg(not(any(target_os = "linux", target_os = "windows", target_os = "macos")))]
        fn cpu_measured(&mut self) -> (Option<f64>, &'static str) {
            (None, "cpu sensor unavailable")
        }

        #[cfg(target_os = "windows")]
        fn cpu_temp(&mut self) -> super::CpuThermal {
            if let Some(t) = self.pending_thermal.take() {
                return t;
            }
            if let Some(Some(msr)) = self.pawn.as_mut() {
                return msr.cpu_thermal();
            }
            // WMI fallback rides the watts probe cache: temp
            // was queried alongside package power.
            if let Some((_, t, at)) = self.wmi_cache {
                if at.elapsed() < std::time::Duration::from_secs(6) {
                    return super::CpuThermal::simple(t,
                        if t.is_some() {
                        "libre/openhardwaremonitor wmi temperature"
                            .into()
                    } else {
                        "wmi present but no cpu temperature sensor"
                            .into()
                    });
                }
            }
            super::CpuThermal::simple(None,
                "pawnio unavailable in this process (unelevated GUI or driver absent; service owns it) and no wmi temp sensor"
                .into())
        }

        #[cfg(target_os = "linux")]
        fn cpu_temp(&mut self) -> super::CpuThermal {
            // hwmon package sensor (coretemp/k10temp/zenpower).
            if let Ok(dirs) = std::fs::read_dir("/sys/class/hwmon") {
                for dir in dirs.flatten() {
                    let name = std::fs::read_to_string(
                        dir.path().join("name"))
                        .unwrap_or_default();
                    let name = name.trim();
                    if !matches!(name,
                        "coretemp" | "k10temp" | "zenpower") {
                        continue;
                    }
                    if let Ok(v) = std::fs::read_to_string(
                        dir.path().join("temp1_input")) {
                        if let Ok(milli) = v.trim().parse::<f64>() {
                            if let Some(t) =
                                super::valid_temp_c(milli / 1000.0) {
                                return super::CpuThermal::simple(
                                    Some(t),
                                    format!("hwmon {name} temp1"));
                            }
                        }
                    }
                }
            }
            super::CpuThermal::simple(None,
                "no hwmon cpu temperature sensor".into())
        }

        #[cfg(not(any(target_os = "linux", target_os = "windows",
                      target_os = "macos")))]
        fn cpu_temp(&mut self) -> super::CpuThermal {
            super::CpuThermal::simple(None,
                "cpu temperature unsupported on this os".into())
        }

        pub fn sample(&mut self, stats: &mut super::PcStats) {
            #[cfg(target_os = "macos")]
            let (cpu, gpu, source) = {
                let (cpu, gpu, src, cpu_t, gpu_t) =
                    self.mac_measured();
                // Hold last temp <=15 s through IOReport
                // null flicker, same as Windows.
                match super::hold_temp(
                    stats.cpu_temp_c, stats.cpu_temp_sampled_ms,
                    cpu_t, super::now_ms()) {
                    Some((t, at)) => {
                        stats.cpu_temp_c = Some(t);
                        stats.cpu_temp_sampled_ms = at;
                        stats.cpu_temp_source =
                            Some("ioreport cpu_temp_avg".into());
                    }
                    None => {
                        stats.cpu_temp_c = None;
                        stats.cpu_temp_sampled_ms = super::now_ms();
                        stats.cpu_temp_source = Some(
                            "ioreport cpu temp unavailable (null)"
                                .into());
                    }
                }
                // IOReport carries no package/core/TjMax or
                // throttling bits: unknown, not false.
                stats.cpu_package_temp_c = None;
                stats.cpu_core_temp_c = None;
                stats.cpu_tjmax_c = None;
                stats.cpu_thermal_throttling = None;
                stats.cpu_thermal_throttling_log = None;
                crate::crash::set_thermal_status(
                    stats.cpu_temp_c, None,
                    if stats.cpu_temp_c.is_some() { "none" }
                    else { "ioreport-null" });
                super::log_temp_state("cpu",
                    stats.cpu_temp_c.is_some(),
                    stats.cpu_temp_source.as_deref().unwrap_or(""));
                super::set_gpu_temp(stats, gpu_t,
                    "ioreport gpu_temp_avg");
                (cpu, gpu, src.to_string())
            };
            // Watts first: cpu_measured() is what opens PawnIO.
            // Temp used to read before it, so after a handle
            // drop/reopen cycle temp reported "pawnio
            // unavailable" while watts measured fine.
            #[cfg(not(target_os = "macos"))]
            let (cpu, gpu, source) = {
                let (cpu, cpu_source) = self.cpu_measured();
                let therm = self.cpu_temp();
                super::log_cpu_thermal(&therm);
                match therm.temp_c {
                    Some(t) => {
                        stats.cpu_temp_c = Some(t);
                        stats.cpu_package_temp_c =
                            therm.package_temp_c;
                        stats.cpu_core_temp_c =
                            therm.core_temp_c;
                        stats.cpu_tjmax_c = therm.tjmax_c;
                        stats.cpu_thermal_throttling =
                            therm.throttling;
                        stats.cpu_thermal_throttling_log =
                            therm.throttling_log;
                        stats.cpu_temp_sampled_ms = super::now_ms();
                        stats.cpu_temp_source = Some(therm.source);
                    }
                    None => {
                        // Hold last measured temp up to 15 s
                        // (sampled_ms stays honest; Companion
                        // hides past 15 s) instead of blanking
                        // on one transient read failure. The
                        // held package/core/throttling fields
                        // ride the same honest timestamp.
                        let held = stats.cpu_temp_c.is_some()
                            && super::now_ms().saturating_sub(
                                stats.cpu_temp_sampled_ms) <= 15_000;
                        if !held {
                            stats.cpu_temp_c = None;
                            stats.cpu_package_temp_c = None;
                            stats.cpu_core_temp_c = None;
                            stats.cpu_tjmax_c = therm.tjmax_c;
                            // Valid status bits survive a
                            // temp-only failure, stamped fresh
                            // so Companion can judge them.
                            stats.cpu_thermal_throttling =
                                therm.throttling;
                            stats.cpu_thermal_throttling_log =
                                therm.throttling_log;
                            stats.cpu_temp_sampled_ms =
                                super::now_ms();
                            stats.cpu_temp_source =
                                Some(therm.source);
                        }
                    }
                }
                super::log_temp_state("cpu",
                    stats.cpu_temp_c.is_some(),
                    stats.cpu_temp_source.as_deref().unwrap_or(""));
                let gpu = stats.gpu_watts;
                let gpu_source = if gpu.is_some() {
                    "gpu measured"
                } else {
                    "gpu sensor unavailable"
                };
                (cpu, gpu, format!("{cpu_source}, {gpu_source}"))
            };
            // Hold last CPU watts up to 15 s on transient
            // failure, same as temp; total recomputes below.
            let cpu = match cpu {
                Some(c) => {
                    self.last_cpu_watts = Some((c, Instant::now()));
                    Some(c)
                }
                None => self.last_cpu_watts
                    .filter(|(_, at)| at.elapsed()
                        <= std::time::Duration::from_secs(15))
                    .map(|(c, _)| c),
            };
            stats.cpu_watts = cpu;
            #[cfg(target_os = "macos")]
            {
                stats.gpu_watts = gpu;
            }
            stats.total_watts = super::combine_watts(cpu, gpu);
            if let Some(c) = cpu {
                self.cpu_peak = self.cpu_peak.max(c);
            }
            if let Some(t) = stats.total_watts {
                self.total_peak = self.total_peak.max(t);
            }
            stats.watts_max = stats.total_watts.map(|_| {
                super::watts_gauge_max(stats.gpu_watts_limit, self.cpu_peak, self.total_peak)
            });
            self.log_once(&source);
            let rendered = stats.total_watts.is_some();
            if self.logged_rendered != Some(rendered) {
                self.logged_rendered = Some(rendered);
                crate::hap::tstat_log(&format!(
                    "wattage {}: cpu={} gpu={} total={} max={} source={source}",
                    if rendered { "rendered" } else { "hidden" },
                    stats.cpu_watts.map(|w| format!("{w:.0}W")).unwrap_or_else(|| "--".into()),
                    gpu.map(|w| format!("{w:.0}W")).unwrap_or_else(|| "--".into()),
                    stats.total_watts.map(|w| format!("{w:.0}W")).unwrap_or_else(|| "--".into()),
                    stats.watts_max.map(|w| format!("{w:.0}W")).unwrap_or_else(|| "--".into()),
                ));
            }
            self.summary_samples += 1;
            self.summary_last_total = stats.total_watts;
            let due = self.summary_at
                .map(|t| t.elapsed() >= std::time::Duration::from_secs(300))
                .unwrap_or(false);
            if due && self.summary_samples > 1 {
                let now = super::now_ms();
                crate::hap::tstat_log(&format!(
                    "wattage summary: {} samples in 5 min, last total={} \
                     cpu_temp={} (age {}ms) gpu_temp={} (age {}ms)",
                    self.summary_samples,
                    self.summary_last_total
                        .map(|w| format!("{w:.0}W"))
                        .unwrap_or_else(|| "--".into()),
                    stats.cpu_temp_c
                        .map(|t| format!("{t:.0}C"))
                        .unwrap_or_else(|| "null".into()),
                    now.saturating_sub(stats.cpu_temp_sampled_ms),
                    stats.gpu_temp_c
                        .map(|t| format!("{t:.0}C"))
                        .unwrap_or_else(|| "null".into()),
                    now.saturating_sub(stats.gpu_temp_sampled_ms)));
                self.summary_samples = 0;
                self.summary_at = Some(Instant::now());
            } else if self.summary_at.is_none() {
                self.summary_at = Some(Instant::now());
            }
            stats.watts_source = Some(source);
        }
    }
}

// ---- Disk read/write -------------------------------------------------
// Overall + per-drive MB/s. Windows: PDH \PhysicalDisk(*)\Disk
// Read/Write Bytes/sec (instances "_Total", "0 C:", "1 D: E:", …).
// Linux: /proc/diskstats sector deltas per whole disk.

/// Friendly drive label from a PhysicalDisk instance name:
/// "0 C:" -> "C:", "1 D: E:" -> "D: E:", "_Total" stays.
pub fn drive_label(instance: &str) -> String {
    let rest = instance
        .split_once(' ')
        .filter(|(n, _)| n.chars().all(|c| c.is_ascii_digit()))
        .map(|(_, r)| r)
        .unwrap_or(instance);
    rest.trim().to_string()
}

/// Combine read/write/idle counter items into (total read,
/// total write, active %, per-drive). Active % is Task
/// Manager's disk active time: 100 - % Idle Time, clamped
/// 0..100 (raw % Disk Time can exceed 100 on multi-queue
/// drives, so idle-inverted is the honest meter).
pub fn combine_disk(
    reads: &[(String, f64)],
    writes: &[(String, f64)],
    idles: &[(String, f64)],
) -> (f64, f64, Option<f64>, Vec<(String, f64, f64, Option<f64>)>) {
    let mb = |b: f64| (b.max(0.0) / 1_048_576.0 * 100.0).round() / 100.0;
    let act = |idle: f64| ((100.0 - idle).clamp(0.0, 100.0) * 10.0).round() / 10.0;
    let mut drives: Vec<(String, f64, f64, Option<f64>)> = Vec::new();
    let (mut total_r, mut total_w) = (0.0, 0.0);
    let mut total_active: Option<f64> = None;
    for (name, v) in reads {
        if name == "_Total" { total_r = mb(*v); }
        else { drives.push((drive_label(name), mb(*v), 0.0, None)); }
    }
    for (name, v) in writes {
        if name == "_Total" { total_w = mb(*v); }
        else if let Some(d) = drives.iter_mut().find(|d| d.0 == drive_label(name)) { d.2 = mb(*v); }
        else { drives.push((drive_label(name), 0.0, mb(*v), None)); }
    }
    for (name, v) in idles {
        if name == "_Total" { total_active = Some(act(*v)); }
        else if let Some(d) = drives.iter_mut().find(|d| d.0 == drive_label(name)) { d.3 = Some(act(*v)); }
        else { drives.push((drive_label(name), 0.0, 0.0, Some(act(*v)))); }
    }
    if total_r == 0.0 && total_w == 0.0 {
        total_r = drives.iter().map(|d| d.1).sum();
        total_w = drives.iter().map(|d| d.2).sum();
    }
    if total_active.is_none() {
        total_active = drives.iter().filter_map(|d| d.3)
            .fold(None, |m: Option<f64>, a| Some(m.map_or(a, |m| m.max(a))));
    }
    drives.sort_by(|a, b| a.0.cmp(&b.0));
    (total_r, total_w, total_active, drives)
}

#[cfg(target_os = "windows")]
mod disk {
    pub struct DiskSampler {
        query: isize,
        read: isize,
        write: isize,
        idle: isize,
    }
    #[repr(C)]
    struct FmtValue { status: u32, _pad: u32, value: f64 }
    #[repr(C)]
    struct FmtItem { name: *const u16, value: FmtValue }
    #[link(name = "pdh")]
    extern "system" {
        fn PdhOpenQueryW(s: *const u16, u: usize, q: *mut isize) -> u32;
        fn PdhAddEnglishCounterW(q: isize, p: *const u16, u: usize, c: *mut isize) -> u32;
        fn PdhCollectQueryData(q: isize) -> u32;
        fn PdhGetFormattedCounterArrayW(
            c: isize, f: u32, bs: *mut u32, ic: *mut u32, buf: *mut FmtItem,
        ) -> u32;
    }
    fn wide(s: &str) -> Vec<u16> { s.encode_utf16().chain(std::iter::once(0)).collect() }
    impl DiskSampler {
        pub fn new() -> Self { DiskSampler { query: 0, read: 0, write: 0, idle: 0 } }
        fn items(&self, counter: isize) -> Vec<(String, f64)> {
            if counter == 0 { return Vec::new(); }
            unsafe {
                let (mut bs, mut ic) = (0u32, 0u32);
                if PdhGetFormattedCounterArrayW(counter, 0x200, &mut bs, &mut ic,
                    std::ptr::null_mut()) != 0x8000_07d2 || bs == 0 {
                    return Vec::new();
                }
                let mut buffer = vec![0u64; (bs as usize).div_ceil(8)];
                if PdhGetFormattedCounterArrayW(counter, 0x200, &mut bs, &mut ic,
                    buffer.as_mut_ptr() as *mut FmtItem) != 0 {
                    return Vec::new();
                }
                std::slice::from_raw_parts(buffer.as_ptr() as *const FmtItem, ic as usize)
                    .iter()
                    .filter(|it| it.value.status <= 1 && !it.name.is_null())
                    .map(|it| {
                        let mut len = 0usize;
                        while len < 1024 && *it.name.add(len) != 0 { len += 1; }
                        (String::from_utf16_lossy(
                            std::slice::from_raw_parts(it.name, len)), it.value.value)
                    })
                    .collect()
            }
        }
        pub fn sample(&mut self) -> Option<(f64, f64, Option<f64>, Vec<(String, f64, f64, Option<f64>)>)> {
            unsafe {
                if self.query == 0 {
                    let mut q: isize = 0;
                    if PdhOpenQueryW(std::ptr::null(), 0, &mut q) != 0 || q == 0 {
                        return None;
                    }
                    let add = |path: &str| -> isize {
                        let mut c: isize = 0;
                        let p = wide(path);
                        if PdhAddEnglishCounterW(q, p.as_ptr(), 0, &mut c) != 0 { 0 } else { c }
                    };
                    self.read = add(r"\PhysicalDisk(*)\Disk Read Bytes/sec");
                    self.write = add(r"\PhysicalDisk(*)\Disk Write Bytes/sec");
                    self.idle = add(r"\PhysicalDisk(*)\% Idle Time");
                    self.query = q;
                    PdhCollectQueryData(self.query); // rate baseline
                    return None;
                }
                if PdhCollectQueryData(self.query) != 0 { return None; }
            }
            let reads = self.items(self.read);
            let writes = self.items(self.write);
            let idles = self.items(self.idle);
            if reads.is_empty() && writes.is_empty() { return None; }
            Some(super::combine_disk(&reads, &writes, &idles))
        }
    }
}

#[cfg(target_os = "linux")]
mod disk {
    use std::collections::HashMap;
    pub struct DiskSampler {
        prev: HashMap<String, (u64, u64, u64)>,
        prev_at: Option<std::time::Instant>,
    }
    impl DiskSampler {
        pub fn new() -> Self { DiskSampler { prev: HashMap::new(), prev_at: None } }
        pub fn sample(&mut self) -> Option<(f64, f64, Option<f64>, Vec<(String, f64, f64, Option<f64>)>)> {
            let text = std::fs::read_to_string("/proc/diskstats").ok()?;
            let now = std::time::Instant::now();
            let elapsed = self.prev_at.map(|t| now.duration_since(t).as_secs_f64());
            let mut cur = HashMap::new();
            let mut drives = Vec::new();
            let (mut tr, mut tw) = (0.0, 0.0);
            let mut t_active: Option<f64> = None;
            for line in text.lines() {
                let f: Vec<&str> = line.split_whitespace().collect();
                if f.len() < 14 { continue; }
                let name = f[2];
                // Whole disks only, not partitions/loop/ram.
                let whole = (name.starts_with("sd") && name.len() == 3)
                    || (name.starts_with("nvme") && !name.contains('p'))
                    || (name.starts_with("vd") && name.len() == 3)
                    || name.starts_with("mmcblk") && !name.contains('p');
                if !whole { continue; }
                let read_sectors: u64 = f[5].parse().unwrap_or(0);
                let write_sectors: u64 = f[9].parse().unwrap_or(0);
                // Field 13: ms spent doing I/O — active time.
                let io_ms: u64 = f[12].parse().unwrap_or(0);
                cur.insert(name.to_string(), (read_sectors, write_sectors, io_ms));
                if let (Some(&(pr, pw, pio)), Some(dt)) = (self.prev.get(name), elapsed) {
                    if dt > 0.0 {
                        let r = read_sectors.saturating_sub(pr) as f64 * 512.0 / dt / 1_048_576.0;
                        let w = write_sectors.saturating_sub(pw) as f64 * 512.0 / dt / 1_048_576.0;
                        tr += r; tw += w;
                        let active = ((io_ms.saturating_sub(pio) as f64
                            / (dt * 1000.0) * 100.0).clamp(0.0, 100.0) * 10.0).round() / 10.0;
                        t_active = Some(t_active.map_or(active, |m: f64| m.max(active)));
                        drives.push((name.to_string(),
                            (r * 100.0).round() / 100.0, (w * 100.0).round() / 100.0,
                            Some(active)));
                    }
                }
            }
            let had_prev = self.prev_at.is_some();
            self.prev = cur;
            self.prev_at = Some(now);
            if had_prev { Some((tr, tw, t_active, drives)) } else { None }
        }
    }
}

#[cfg(not(any(target_os = "windows", target_os = "linux")))]
mod disk {
    pub struct DiskSampler;
    impl DiskSampler {
        pub fn new() -> Self { DiskSampler }
        pub fn sample(&mut self) -> Option<(f64, f64, Option<f64>, Vec<(String, f64, f64, Option<f64>)>)> { None }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hold_temp_flicker() {
        // Transient null within 15 s holds, honest stamp.
        assert_eq!(hold_temp(Some(60.0), 1_000, None, 10_000),
                   Some((60.0, 1_000)));
        // Past 15 s, null wins.
        assert_eq!(hold_temp(Some(60.0), 1_000, None, 20_000),
                   None);
        assert_eq!(hold_temp(None, 0, Some(61.0), 5_000),
                   Some((61.0, 5_000)));
    }

    #[test]
    fn watts_json_gpu_only_derives_total_and_max() {
        // Field failure 2026-12-24: GPU measured, CPU absent,
        // Companion showed no gauge. The payload must carry a
        // total and max whenever any component is measured,
        // even if the sampler's total was never computed.
        let mut st = PcStats::default();
        st.gpu_watts = Some(45.0);
        st.gpu_watts_limit = Some(350.0);
        let w = &st.to_json()["watts"];
        assert_eq!(w["gpu"], 45.0);
        assert_eq!(w["total"], 45.0);
        assert_eq!(w["max"], 350.0);
        assert!(w["cpu"].is_null());
        // Stale sampler total never overrides the components.
        let mut st = PcStats::default();
        st.cpu_watts = Some(59.0);
        st.gpu_watts = Some(128.0);
        st.total_watts = Some(375.0);
        assert_eq!(st.to_json()["watts"]["total"], 187.0);
        // No sensor at all still hides.
        let w = &PcStats::default().to_json()["watts"];
        assert!(w["total"].is_null() && w["max"].is_null());
    }

    #[test]
    fn cpu_temp_register_math() {
        // Intel: TjMax 100, readout 42 -> 58 C.
        assert_eq!(intel_dts_temp_c(100 << 16, 42 << 16), Some(58.0));
        // Implausible TjMax / readout beyond TjMax -> null.
        assert_eq!(intel_dts_temp_c(0, 42 << 16), None);
        assert_eq!(intel_dts_temp_c(100 << 16, 127 << 16), None);
        // AMD: 58 C = 464 steps of 0.125 at bits 31:21.
        assert_eq!(amd_tctl_c(464 << 21), Some(58.0));
        // Range-select bit: raw 107 C - 49 = 58 C.
        assert_eq!(amd_tctl_c((856 << 21) | 0x8_0000), Some(58.0));
        assert_eq!(amd_tctl_c(0), Some(0.0));
        assert_eq!(valid_temp_c(200.0), None);
        assert_eq!(valid_temp_c(f64::NAN), None);
    }

    #[test]
    fn intel_thermal_decode_package_core_throttling() {
        // N100 field shape (2026-12-30 HWiNFO): TjMax 105,
        // package readout 22 -> 83 C, core readout 23 ->
        // 82 C, thermal-status + log bits set on package.
        let tj = 105u64 << 16;
        let pkg = (1u64 << 31) | (22u64 << 16) | 0x3;
        let core = (1u64 << 31) | (23u64 << 16);
        let t = intel_thermal(Some(tj), Some(pkg), Some(core));
        assert_eq!(t.temp_c, Some(83.0));
        assert_eq!(t.package_temp_c, Some(83.0));
        assert_eq!(t.core_temp_c, Some(82.0));
        assert_eq!(t.tjmax_c, Some(105.0));
        assert_eq!(t.throttling, Some(true));
        assert_eq!(t.throttling_log, Some(true));
        assert!(t.source.contains("package"));
        // Core-only fallback labels itself core, bits clear
        // read as false (measured), not unknown.
        let t = intel_thermal(Some(tj), Some(0), Some(core));
        assert_eq!(t.temp_c, Some(82.0));
        assert_eq!(t.package_temp_c, None);
        assert_eq!(t.throttling, Some(false));
        assert_eq!(t.throttling_log, Some(false));
        assert!(t.source.contains("core"));
        // Log-only (latched, not active now) stays distinct.
        assert_eq!(intel_thermal_bits(0x2), (false, true));
        assert_eq!(intel_thermal_bits(0x1), (true, false));
        // Nothing read: unknown across the board, never
        // "no sensor" / "not throttling".
        let t = intel_thermal(None, None, None);
        assert_eq!(t.temp_c, None);
        assert_eq!(t.throttling, None);
        assert_eq!(t.throttling_log, None);
        // Readout-valid bit clear: temp null, bits honest.
        let t = intel_thermal(Some(tj), Some((22u64 << 16) | 0x1), None);
        assert_eq!(t.temp_c, None);
        assert_eq!(t.throttling, Some(true));
        // Diag names each MSR, delta, valid bit, temps.
        let d = intel_thermal_diag(Some(tj), Some(pkg),
            Some(core), Some(105.0), Some(83.0), Some(82.0),
            Some(true), Some(true));
        assert!(d.contains("pkg_msr=0x1b1:ok delta=22 \
            valid=true temp_c=83"), "{d}");
        assert!(d.contains("core_msr=0x19c:ok delta=23"), "{d}");
        assert!(d.contains("throttling=true"), "{d}");
        let d = intel_thermal_diag(None, None, None, None,
            None, None, None, None);
        assert!(d.contains("pkg_msr=0x1b1:missing"), "{d}");
        assert!(d.contains("throttling=unknown"), "{d}");
        // Log gate: first + transitions immediate, failing
        // heartbeat at 300 s, healthy never repeats.
        assert!(thermal_log_due(None, "a", 0, false));
        assert!(thermal_log_due(Some("a"), "b", 0, false));
        assert!(!thermal_log_due(Some("a"), "a", 299, true));
        assert!(thermal_log_due(Some("a"), "a", 300, true));
        assert!(!thermal_log_due(Some("a"), "a", 99_999, false));
        // Absence recovery: missing stamps once, return
        // reports the outage, steady states stay quiet.
        assert_eq!(absence_recovery(None, false, 100),
            (Some(100), None));
        assert_eq!(absence_recovery(Some(100), false, 160),
            (Some(100), None));
        assert_eq!(absence_recovery(Some(100), true, 460),
            (None, Some(360)));
        assert_eq!(absence_recovery(None, true, 460),
            (None, None));
        assert!(slow_cycle_log_due(1500, None));
        assert!(!slow_cycle_log_due(1499, None));
        assert!(!slow_cycle_log_due(9000, Some(59)));
        assert!(slow_cycle_log_due(9000, Some(60)));
        // Implausible TjMax: temps null, bits still honest.
        let t = intel_thermal(Some(0), Some(pkg), None);
        assert_eq!(t.temp_c, None);
        assert_eq!(t.tjmax_c, None);
        assert_eq!(t.throttling, Some(true));
    }

    #[test]
    fn gpu_vendor_and_temp_source_selection() {
        assert_eq!(gpu_vendor_from_pci_id(0x10DE), "nvidia");
        assert_eq!(gpu_vendor_from_pci_id(0x1002), "amd");
        assert_eq!(gpu_vendor_from_pci_id(0x8086), "intel");
        assert_eq!(gpu_vendor_from_pci_id(0x1234), "unknown");
        assert_eq!(gpu_vendor_from_name(
            "Intel(R) UHD Graphics"), "intel");
        assert_eq!(gpu_vendor_from_name(
            "AMD Radeon RX 7800 XT"), "amd");
        assert_eq!(gpu_vendor_from_name(
            "NVIDIA GeForce RTX 3080 Ti"), "nvidia");
        // Measured wins; Intel proxy labeled; AMD honest null.
        assert_eq!(gpu_temp_choice("nvidia", true, false,
            false, false).0, "nvml temperature.gpu");
        assert!(gpu_temp_choice("intel", false, false,
            false, true).0.contains("proxy"));
        assert!(gpu_temp_choice("amd", false, false,
            false, false).1.contains("no adl"));
        assert_eq!(gpu_temp_choice("amd", false, false,
            true, false).1, "none");
        // Proxy only for Intel with no measured temp.
        assert_eq!(igpu_proxy_temp(Some("intel"), None,
            Some(83.0)).map(|(t, _)| t), Some(83.0));
        assert_eq!(igpu_proxy_temp(Some("intel"), Some(81.0),
            Some(83.0)), None);
        assert_eq!(igpu_proxy_temp(Some("amd"), None,
            Some(83.0)), None);
        assert_eq!(parse_lhm_gpu_temp("81"), Some(81.0));
        assert_eq!(parse_lhm_gpu_temp(""), None);
        assert_eq!(parse_lhm_gpu_temp("999"), None);
        // Multi-GPU primary + discrete/Arc honesty.
        assert_eq!(gpu_primary_index(&[0.0, 8.0, 0.5]), Some(1));
        assert_eq!(gpu_primary_index(&[]), None);
        assert!(is_discrete_gpu("Intel(R) Arc(TM) A770", 16.0));
        assert!(!is_discrete_gpu("Intel(R) UHD Graphics", 0.0));
        assert_eq!(igpu_proxy_temp_ex(Some("intel"), true,
            None, Some(83.0)), None);
        // Existing proxy refreshes; measured blocks.
        assert_eq!(igpu_proxy_temp_refresh(Some("intel"),
            false, Some(70.0),
            Some("intel-igpu/package-dts (proxy, not measured iGPU)"),
            Some(72.0)).map(|(t, _)| t), Some(72.0));
        assert_eq!(igpu_proxy_temp_refresh(Some("intel"),
            false, Some(81.0), Some("lhm wmi"), Some(72.0)),
            None);
        assert!(gpu_temp_fallback("intel", true, false)
            .contains("proxy not applicable"));
        assert!(gpu_temp_fallback("amd", true, true)
            .contains("adl dll present"));
        // Single writer: only the sampler logs Intel iGPU
        // null/proxy; the GPU thread's null is deferred, so
        // alternating writers cannot defeat the dedupe.
        assert!(gpu_thermal_deferred_to_sampler(
            "intel", false, None));
        assert!(!gpu_thermal_deferred_to_sampler(
            "intel", false, Some(72.0)));
        assert!(!gpu_thermal_deferred_to_sampler(
            "intel", true, None));
        assert!(!gpu_thermal_deferred_to_sampler(
            "amd", false, None));
        assert!(!gpu_thermal_deferred_to_sampler(
            "nvidia", false, None));
        // Steady proxy (value may move) logs once, never
        // per cycle; steady null heartbeats at 300 s only.
        let proxy_key = "vendor=intel present=true \
            source=intel-igpu/package-dts \
            (proxy, not measured iGPU)";
        assert!(thermal_log_due(None, proxy_key, 0, false));
        assert!(!thermal_log_due(Some(proxy_key),
            proxy_key, 3, false));
        assert!(!thermal_log_due(Some(proxy_key),
            proxy_key, 99_999, false));
        let null_key = "vendor=intel present=false \
            source=intel igpu temp unavailable";
        assert!(thermal_log_due(Some(proxy_key),
            null_key, 3, true));
        assert!(!thermal_log_due(Some(null_key),
            null_key, 299, true));
        assert!(thermal_log_due(Some(null_key),
            null_key, 300, true));
        // One missing DTS cycle holds the proxy; a stale
        // one does not, and measured never counts as proxy.
        let src = Some(
            "intel-igpu/package-dts (proxy, not measured iGPU)");
        assert!(igpu_proxy_held(Some(72.0), src, 1_000, 4_000));
        assert!(!igpu_proxy_held(Some(72.0), src, 1_000, 16_001));
        assert!(!igpu_proxy_held(Some(72.0),
            Some("lhm wmi"), 1_000, 4_000));
        assert!(!igpu_proxy_held(None, src, 1_000, 4_000));
        // Flip-flop detector: 4 transitions/60 s warns
        // once, then stays quiet for 10 min.
        assert!(!gpu_flip_flop_due(3, None));
        assert!(gpu_flip_flop_due(4, None));
        assert!(!gpu_flip_flop_due(9, Some(599)));
        assert!(gpu_flip_flop_due(9, Some(600)));
    }

    #[test]
    fn estimated_total_watts_model() {
        // Desktop dGPU: (140 measured + 45) / 0.88.
        let (t, a, e) =
            estimated_total_watts(Some(44.0), Some(96.0), "windows")
                .unwrap();
        assert!((t - 210.2).abs() < 0.1 && a == 45.0 && e == 0.88);
        // N100 server CPU-only: (2 + 12) / 0.85.
        let (t, _, _) =
            estimated_total_watts(Some(2.0), None, "windows").unwrap();
        assert!((t - 16.5).abs() < 0.1);
        // Mac laptop: (2 + 8) / 0.90.
        let (t, _, _) =
            estimated_total_watts(Some(2.0), None, "macos").unwrap();
        assert!((t - 11.1).abs() < 0.1);
        // No sensor: no estimate.
        assert!(estimated_total_watts(None, None, "windows").is_none());
    }

    #[test]
    fn watts_gauge_max_is_dynamic() {
        // Desktop: 350 W GPU limit + 63 W CPU peak -> 450 W.
        assert_eq!(watts_gauge_max(Some(350.0), 63.0, 161.0), 450.0);
        // Server CPU-only (N100-class peak): small scale.
        assert_eq!(watts_gauge_max(None, 15.0, 15.0), 50.0);
        assert_eq!(watts_gauge_max(None, 40.0, 40.0), 50.0);
        // Peak expansion: total approaching the limit-based max
        // pushes the scale up.
        assert_eq!(watts_gauge_max(Some(350.0), 63.0, 420.0), 500.0);
        assert_eq!(watts_gauge_max(None, 90.0, 90.0), 150.0);
        // No jitter: small peak wiggles stay in the same step.
        assert_eq!(watts_gauge_max(Some(350.0), 60.0, 150.0),
                   watts_gauge_max(Some(350.0), 63.0, 161.0));
    }

    #[test]
    fn delta_merge_equals_full() {
        let mut prev = json!({"hostname":"D","cpu_pct":10.0,
            "watts":{"cpu":50.0,"gpu":100.0,"total":150.0},
            "disk_drives":[{"name":"C:","read_mbps":1.0}]});
        // Deterministic pseudo-random walk (LCG).
        let mut seed = 42u64;
        let mut rnd = move || {
            seed = seed.wrapping_mul(6364136223846793005)
                .wrapping_add(1442695040888963407);
            (seed >> 33) as u32
        };
        for _ in 0..200 {
            let gpu = if rnd() % 2 == 0 {
                json!(rnd() % 300) } else { Value::Null };
            let next = json!({"hostname": if rnd() % 20 == 0 {"S"} else {"D"},
                "cpu_pct": rnd() % 100,
                "watts":{"cpu":50.0,"gpu":gpu,"total":150.0},
                "disk_drives":[{"name":"C:","read_mbps":1.0}]});
            let delta = delta_diff(&prev, &next);
            assert_eq!(delta_merge(&prev, &delta), next);
            prev = next;
        }
        // Unchanged payload diffs to nothing.
        assert_eq!(delta_diff(&prev, &prev), json!({}));
    }

    #[test]
    fn demand_transitions_log_once() {
        assert_eq!(demand_transition(false, true), Some("started"));
        assert_eq!(demand_transition(true, false), Some("stopped"));
        assert_eq!(demand_transition(true, true), None);
        assert_eq!(demand_transition(false, false), None);
    }

    #[test]
    fn demand_window_gates_sampling() {
        assert!(!demanded_at(0, 1_000_000));
        assert!(demanded_at(1_000_000, 1_000_000));
        assert!(demanded_at(1_000_000, 1_000_000 + DEMAND_WINDOW_MS - 1));
        assert!(!demanded_at(1_000_000, 1_000_000 + DEMAND_WINDOW_MS));
        // Asymmetric lease: ~90 s of silence before stop, so
        // bursty polling gaps (30-60 s) never churn start/stop.
        assert_eq!(DEMAND_WINDOW_MS, 90_000);
        assert!(demanded_at(1_000_000, 1_060_000));
        assert!(!demanded_at(1_000_000, 1_090_000));
    }

    #[test]
    fn nvidia_smi_absent_gates_permanently() {
        // Binary absent: never spawn again, whatever the
        // failure count or retry clock says.
        assert!(!smi_spawn_allowed(true, 0, true));
        assert!(!smi_spawn_allowed(true, 99, true));
        // Present but failing: 3x then retry-gated.
        assert!(smi_spawn_allowed(false, 0, false));
        assert!(smi_spawn_allowed(false, 2, false));
        assert!(!smi_spawn_allowed(false, 3, false));
        assert!(smi_spawn_allowed(false, 3, true));
        assert!(smi_error_is_absent(
            std::io::ErrorKind::NotFound));
        assert!(!smi_error_is_absent(
            std::io::ErrorKind::PermissionDenied));
    }

    #[test]
    fn parses_pmset_wake_assertions() {
        let text = r#"
Assertion status system-wide:
   PreventUserIdleSystemSleep     1
Listed by owning process:
   pid 123(coreaudiod): [0x000000010001] 00:04:12 PreventUserIdleSystemSleep named: "com.apple.audio.BuiltInSpeakerDevice"
   pid 456(caffeinate): [0x000000020002] 01:02:03 PreventUserIdleDisplaySleep named: "caffeinate command-line tool"
   pid 789(powerd): [0x000000030003] 00:00:30 UserIsActive named: "com.apple.powerd.userActive"
   pid 321(backupd): [0x000000040004] 00:10:00 BackgroundTask named: "Time Machine backup"
"#;
        let got = parse_pmset_assertions(text);
        assert_eq!(got.len(), 2);
        assert_eq!(got[0].process, "coreaudiod");
        assert_eq!(got[0].pid, Some(123));
        assert_eq!(got[0].age_secs, Some(252));
        assert_eq!(got[1].process, "caffeinate");
        assert_eq!(got[1].kind, "PreventUserIdleDisplaySleep");
    }

    #[test]
    fn parses_nvidia_smi_line() {
        let (name, util, used, total, watts, limit, temp) =
            parse_nvidia_smi("NVIDIA GeForce RTX 3080 Ti, 37, 5120, 12288, 121.5, 350, 61").unwrap();
        assert_eq!(name, "NVIDIA GeForce RTX 3080 Ti");
        assert_eq!(util, 37.0);
        assert_eq!(used, 5.0);
        assert_eq!(total, 12.0);
        assert_eq!(watts, Some(121.5));
        assert_eq!(limit, Some(350.0));
        let (_, _, _, _, w2, l2, t2) =
            parse_nvidia_smi("Some GPU, 0, 0, 8192, [N/A], [N/A]").unwrap();
        assert_eq!((w2, l2), (None, None));
        assert_eq!(temp, Some(61.0));
        assert!(parse_nvidia_smi("garbage").is_none());
    }

    #[test]
    fn combines_disk_drives() {
        let reads = vec![("_Total".into(), 3_145_728.0), ("0 C:".into(), 2_097_152.0), ("1 D:".into(), 1_048_576.0)];
        let writes = vec![("_Total".into(), 1_048_576.0), ("0 C:".into(), 524_288.0), ("1 D:".into(), 524_288.0)];
        let idles = vec![("_Total".into(), 60.0), ("0 C:".into(), 55.0), ("1 D:".into(), 90.0)];
        let (r, w, active, drives) = combine_disk(&reads, &writes, &idles);
        assert_eq!((r, w), (3.0, 1.0));
        assert_eq!(active, Some(40.0));
        assert_eq!(drives, vec![
            ("C:".into(), 2.0, 0.5, Some(45.0)),
            ("D:".into(), 1.0, 0.5, Some(10.0)),
        ]);
        // Idle over 100 clamps active to 0; no _Total -> busiest.
        let (_, _, a2, _) = combine_disk(&[], &[], &[("0 C:".into(), 130.0)]);
        assert_eq!(a2, Some(0.0));
        assert_eq!(drive_label("1 D: E:"), "D: E:");
    }

    #[test]
    fn wattage_measured_only_math() {
        assert_eq!(combine_watts(Some(50.0), Some(120.0)), Some(170.0));
        assert_eq!(combine_watts(None, Some(120.0)), Some(120.0));
        assert_eq!(combine_watts(Some(50.0), None), Some(50.0));
        assert_eq!(combine_watts(None, None), None);
        // 3080 Ti limit 350 + CPU peak headroom -> 450 gauge.
        assert_eq!(watts_gauge_max(Some(350.0), 80.0, 300.0), 450.0);
        assert_eq!(watts_gauge_max(None, 0.0, 20.0), 50.0);
    }

    #[test]
    fn parses_counter_instance_luid() {
        assert_eq!(
            parse_instance_luid(
                "pid_1234_luid_0x00000000_0x0000abcd_phys_0_eng_0_engtype_3D"
            ),
            Some((0xabcd, 0))
        );
        assert_eq!(
            parse_instance_luid("luid_0x00000001_0x00000002_phys_0"),
            Some((2, 1))
        );
        assert_eq!(parse_instance_luid("pid_1_eng_0"), None);
    }

    #[test]
    fn aggregates_engine_util_like_task_manager() {
        let items = vec![
            ("pid_1_luid_0x0_0x2a_phys_0_eng_0_engtype_3D".into(), 30.0),
            ("pid_2_luid_0x0_0x2a_phys_0_eng_0_engtype_3D".into(), 25.0),
            ("pid_1_luid_0x0_0x2a_phys_0_eng_1_engtype_Copy".into(), 80.0),
            // Other adapter: ignored when the LUID matches.
            ("pid_9_luid_0x0_0x99_phys_0_eng_0_engtype_3D".into(), 100.0),
        ];
        assert_eq!(aggregate_engine_util(&items, Some((0x2a, 0))), Some(80.0));
        // Per-type sums cap at 100.
        let hot = vec![
            ("pid_1_luid_0x0_0x2a_phys_0_eng_0_engtype_3D".into(), 70.0),
            ("pid_2_luid_0x0_0x2a_phys_0_eng_0_engtype_3D".into(), 70.0),
        ];
        assert_eq!(aggregate_engine_util(&hot, Some((0x2a, 0))), Some(100.0));
        assert_eq!(aggregate_engine_util(&[], Some((0x2a, 0))), None);
    }

    #[test]
    fn sums_adapter_memory_for_luid() {
        let dedicated = vec![("luid_0x0_0x2a_phys_0".into(), 536_870_912.0)];
        let shared = vec![
            ("luid_0x0_0x2a_phys_0".into(), 536_870_912.0),
            ("luid_0x0_0x99_phys_0".into(), 9_999_999_999.0),
        ];
        assert_eq!(
            adapter_memory_used_gb(&dedicated, &shared, Some((0x2a, 0))),
            Some(1.0)
        );
        assert_eq!(adapter_memory_used_gb(&[], &[], Some((0x2a, 0))), None);
    }

    #[test]
    fn mac_native_cpu_and_ram_math() {
        // 25 user + 25 sys + 50 idle ticks -> 50% busy.
        assert_eq!(cpu_pct_from_ticks([0, 0, 0, 0], [25, 25, 50, 0]),
                   Some(50.0));
        // Wrapping counters still delta correctly.
        assert_eq!(cpu_pct_from_ticks(
            [u32::MAX, 0, u32::MAX, 0], [24, 25, 49, 0]), Some(50.0));
        // No elapsed ticks -> no reading (never a fake 0/100).
        assert_eq!(cpu_pct_from_ticks([1, 2, 3, 4], [1, 2, 3, 4]), None);
        // 16 GiB total, 16 KiB pages, 262144 free-ish pages
        // (= 4 GiB) -> 12 GiB used, 75%.
        assert_eq!(ram_from_pages(16.0, 16384.0, 131072, 131072, 0),
                   Some((12.0, 75.0)));
        assert_eq!(ram_from_pages(0.0, 16384.0, 1, 1, 1), None);
        // The mac sampler must not spawn per-sample tools:
        // only the 15 s-cached pmset remains in this file's
        // macOS path (80/min -> ~4/min while demanded).
        let src = include_str!("stats.rs");
        for tool in ["\"ioreg\"", "\"top\"", "\"sysctl\"",
                     "\"vm_stat\""] {
            assert!(!src.contains(&format!("Command::new({tool})")),
                    "mac stats spawn regressed: {tool}");
        }
    }
}
