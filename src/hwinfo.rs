//! HWinfo-level PC detail for Companion (desktop v2.9.0),
//! strictly demand-driven per group (Shawn, 2026-12-25:
//! "Think HWinfo level of computer data but it should only
//! pull what Companion asks for").
//!
//! Companion's stats request names the groups it wants in a
//! `fields` body member: absent/"basic" = the gauges payload
//! exactly as before, "all" or a list like
//! ["cpu","gpu","sensors"] adds detail groups. Each group has
//! its own demand stamp; the detail sampler thread reads a
//! group ONLY while that group was asked for inside the
//! demand window, and the payload carries only asked groups.
//! Home/basic polls therefore cost exactly what they cost
//! before this existed — no PowerShell, no system_profiler,
//! no sensor reads — and the Computers detailed view asking
//! for "all" is what turns the deep reads on.
//!
//! Static inventory (board/BIOS/RAM modules/disk models) is
//! cached after the first detail demand and refreshed at
//! most hourly; dynamic values (per-core load, temps,
//! throughput) sample on the detail cadence while demanded.
//! Anything a platform cannot read without admin/a driver
//! the user does not have is simply absent — hidden, never
//! fabricated, never nagged about.

use serde_json::{json, Map, Value};
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, RwLock};
use std::time::{Duration, Instant};

/// Detail groups Companion can ask for, in render order.
pub const GROUPS: [&str; 8] = [
    "cpu", "gpu", "memory", "disk",
    "network", "system", "sensors", "battery",
];
pub const BASIC_BIT: u32 = 1 << 8;
pub const ALL_MASK: u32 = BASIC_BIT | 0xFF;

fn group_bit(name: &str) -> Option<u32> {
    GROUPS.iter().position(|g| *g == name).map(|i| 1 << i)
}

/// Parse the request's `fields`: absent/null/"basic" -> basic
/// only (old Companion, unchanged behaviour); "all" -> every
/// group; a comma string or JSON array names groups. Unknown
/// names are ignored, never an error. Basic gauges are
/// always included — detail is additive.
pub fn parse_fields(body: &Value) -> u32 {
    let mut mask = BASIC_BIT;
    let add = |mask: &mut u32, name: &str| {
        let name = name.trim().to_ascii_lowercase();
        if name == "all" {
            *mask = ALL_MASK;
        } else if let Some(bit) = group_bit(&name) {
            *mask |= bit;
        }
    };
    match &body["fields"] {
        Value::String(s) => {
            for part in s.split(',') {
                add(&mut mask, part);
            }
        }
        Value::Array(items) => {
            for item in items {
                if let Some(s) = item.as_str() {
                    add(&mut mask, s);
                }
            }
        }
        _ => {}
    }
    mask
}

pub fn fields_echo(mask: u32) -> Vec<&'static str> {
    let mut out = vec!["basic"];
    for g in GROUPS {
        if mask & group_bit(g).unwrap() != 0 {
            out.push(g);
        }
    }
    out
}

/// Same asymmetric lease as stats demand: groups start on
/// first ask, stop only after ~90 s of silence, so bursty
/// polling does not churn the detail sampler.
const DEMAND_WINDOW_MS: u64 = 90_000;
/// Per-group sample cadence while demanded (resource bound,
/// Shawn 2026-12-25): cheap counters at 2 s; groups whose
/// read spawns PowerShell/WMI or walks slow sources at 5 s;
/// static inventory hourly (see DetailSampler::statics).
/// Unasked groups sample never — GROUP_SAMPLES proves it.
pub const GROUP_CADENCE_MS: [u64; 8] = [
    15000, // cpu (PowerShell Get-Counter takes ~4 s on Windows)
    1000,  // gpu (rides the existing 1 s GPU thread)
    5000,  // memory
    5000,  // disk
    2000,  // network
    5000,  // system
    15000, // sensors (WMI spawn on Windows; absent backs off 5 min)
    10000, // battery
];
static GROUP_DEMAND_MS: [AtomicU64; 8] =
    [const { AtomicU64::new(0) }; 8];
/// Per-group sample counters: the proof an unasked group
/// does not sample. Logged on demand transitions.
pub static GROUP_SAMPLES: [AtomicU64; 8] =
    [const { AtomicU64::new(0) }; 8];

fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

pub fn note_demand_mask(mask: u32) {
    let now = now_ms();
    for (i, _) in GROUPS.iter().enumerate() {
        if mask & (1 << i) != 0 {
            GROUP_DEMAND_MS[i].store(now, Ordering::Relaxed);
        }
    }
}

fn demanded_at(last: u64, now: u64) -> bool {
    last != 0 && now.saturating_sub(last) < DEMAND_WINDOW_MS
}

pub fn group_demanded(name: &str) -> bool {
    match GROUPS.iter().position(|g| *g == name) {
        Some(i) => demanded_at(
            GROUP_DEMAND_MS[i].load(Ordering::Relaxed), now_ms()),
        None => false,
    }
}

fn demanded_mask() -> u32 {
    let now = now_ms();
    let mut mask = 0;
    for i in 0..8 {
        if demanded_at(GROUP_DEMAND_MS[i].load(Ordering::Relaxed), now) {
            mask |= 1 << i;
        }
    }
    mask
}

/// Detail-probe process spawns (PowerShell on Windows,
/// system_profiler/sysctl/df on Mac): the before/after
/// proof for batching — samples above vs spawns here.
pub static PROBE_SPAWNS: AtomicU64 = AtomicU64::new(0);

pub fn counters_line() -> String {
    format!("{} probe_spawns={}",
        GROUPS.iter().enumerate()
            .map(|(i, g)| format!(
                "{g}={}", GROUP_SAMPLES[i].load(Ordering::Relaxed)))
            .collect::<Vec<_>>()
            .join(" "),
        PROBE_SPAWNS.load(Ordering::Relaxed))
}

/// Last sampled JSON per group + when. Payload reads only
/// groups the current request asked for.
fn detail_cache() -> &'static RwLock<HashMap<&'static str, (Value, u64)>> {
    static CACHE: std::sync::OnceLock<
        RwLock<HashMap<&'static str, (Value, u64)>>> =
        std::sync::OnceLock::new();
    CACHE.get_or_init(|| RwLock::new(HashMap::new()))
}

/// Detail object for the payload: only asked groups that
/// have been sampled. A group asked for the first time may
/// be missing from this reply and appear on the next poll
/// (~1 s later) once the sampler has read it — the sampler
/// wakes on demand, it is never read inline on the request
/// thread (a PowerShell spawn must not stall stats).
pub fn detail_json(mask: u32) -> Value {
    let mut out = Map::new();
    if let Ok(cache) = detail_cache().read() {
        for g in GROUPS {
            if mask & group_bit(g).unwrap() == 0 {
                continue;
            }
            if let Some((value, at)) = cache.get(g) {
                let mut v = value.clone();
                if let Some(o) = v.as_object_mut() {
                    o.insert("sampled_ms".into(), json!(at));
                }
                out.insert(g.into(), v);
            }
        }
    }
    Value::Object(out)
}

/// Drop nulls/empty strings/empty arrays from a group object
/// so unavailable readings hide instead of rendering "--".
pub fn filter_empty(v: Value) -> Value {
    match v {
        Value::Object(map) => Value::Object(
            map.into_iter()
                .map(|(k, val)| (k, filter_empty(val)))
                .filter(|(_, val)| !val.is_null()
                    && val.as_str().map(|s| !s.trim().is_empty())
                        .unwrap_or(true)
                    && val.as_array().map(|a| !a.is_empty())
                        .unwrap_or(true)
                    && val.as_object().map(|o| !o.is_empty())
                        .unwrap_or(true))
                .collect()),
        Value::Array(items) => Value::Array(
            items.into_iter().map(filter_empty).collect()),
        other => other,
    }
}


/// Generic sensor catalog (patched 2026-12-28, Shawn: desktop
/// exposes every sensor it can read; Companion pulls only
/// what it needs and renders generically, so a future gauge
/// is a desktop-only change). Flattened from the basic
/// payload + whichever detail groups were demanded: every
/// numeric leaf becomes {id,label,group,unit,value,source,
/// sampled_ms}. Units inferred from key suffix / sensor
/// type; unknown leaves still ship with unit "" and
/// Companion renders them raw — never dropped for being new.
pub fn sensor_catalog(
    basic: &Map<String, Value>, detail: &Value,
) -> Value {
    let mut out: Vec<Value> = Vec::new();
    let mut seen = std::collections::HashSet::new();
    // Map indexing panics on a missing key (Value's does
    // not); read through get() with a Null fallback.
    let getb = |k: &str| basic.get(k).unwrap_or(&Value::Null);
    let sampled = getb("sampled_ms").as_u64().unwrap_or(0);
    let mut push = |out: &mut Vec<Value>, id: String,
                    label: String, group: &str, unit: &str,
                    value: f64, source: &str, at: u64| {
        if !value.is_finite() || out.len() >= 400 { return; }
        if !seen.insert(id.clone()) { return; }
        out.push(json!({"id": id, "label": label,
            "group": group, "unit": unit, "value": value,
            "source": source, "sampled_ms": at}));
    };
    // Basic gauges, labeled.
    let basic_defs: &[(&str, &str, &str, &str)] = &[
        ("cpu_pct", "CPU load", "cpu", "%"),
        ("cpu_temp_c", "CPU temperature", "cpu", "\u{b0}C"),
        ("cpu_package_temp_c", "CPU package temperature",
            "cpu", "\u{b0}C"),
        ("cpu_core_temp_c", "CPU core temperature",
            "cpu", "\u{b0}C"),
        ("cpu_tjmax_c", "CPU TjMax", "cpu", "\u{b0}C"),
        ("gpu_pct", "GPU load", "gpu", "%"),
        ("gpu_temp_c", "GPU temperature", "gpu", "\u{b0}C"),
        ("gpu_mem_used_gb", "GPU memory used", "gpu", "GB"),
        ("gpu_mem_total_gb", "GPU memory total", "gpu", "GB"),
        ("ram_pct", "RAM load", "memory", "%"),
        ("ram_used_gb", "RAM used", "memory", "GB"),
        ("ram_total_gb", "RAM total", "memory", "GB"),
        ("disk_read_mbps", "Disk read", "disk", "MB/s"),
        ("disk_write_mbps", "Disk write", "disk", "MB/s"),
        ("disk_active_pct", "Disk active", "disk", "%"),
    ];
    for (key, label, group, unit) in basic_defs {
        if let Some(v) = getb(key).as_f64() {
            let src = match *key {
                "cpu_temp_c" | "cpu_package_temp_c"
                | "cpu_core_temp_c" | "cpu_tjmax_c" =>
                    getb("cpu_temp_source")
                        .as_str().unwrap_or(""),
                "gpu_temp_c" => getb("gpu_temp_source")
                    .as_str().unwrap_or(""),
                "gpu_pct" => getb("gpu_util_source")
                    .as_str().unwrap_or(""),
                _ => "basic stats",
            };
            let at = match *key {
                "cpu_temp_c" | "cpu_package_temp_c"
                | "cpu_core_temp_c" | "cpu_tjmax_c" =>
                    getb("cpu_temp_sampled_ms")
                        .as_u64().unwrap_or(sampled),
                "gpu_temp_c" => getb("gpu_temp_sampled_ms")
                    .as_u64().unwrap_or(sampled),
                _ => sampled,
            };
            push(&mut out, key.to_string(), label.to_string(),
                group, unit, v, src, at);
        }
    }
    // Thermal throttling bits ship as 1/0 catalog entries
    // (patched 2026-12-30) so generic rendering shows them;
    // absent/null = unknown, no entry — never a fake 0.
    for (key, label) in [
        ("cpu_thermal_throttling", "CPU thermal throttling"),
        ("cpu_thermal_throttling_log",
            "CPU thermal throttling (log)"),
    ] {
        if let Some(b) = getb(key).as_bool() {
            push(&mut out, key.to_string(), label.to_string(),
                "cpu", "", if b { 1.0 } else { 0.0 },
                getb("cpu_temp_source").as_str().unwrap_or(""),
                getb("cpu_temp_sampled_ms").as_u64()
                    .unwrap_or(sampled));
        }
    }
    // Per-GPU entries (multi-GPU): temp/VRAM per adapter,
    // source-labeled; unavailable temp ships no value entry.
    if let Some(gpus) = getb("gpus").as_array() {
        for (i, g) in gpus.iter().enumerate() {
            let name = g["name"].as_str().unwrap_or("GPU");
            let vendor = g["vendor"].as_str().unwrap_or("unknown");
            let src = g["temp_source"].as_str().unwrap_or("");
            if let Some(t) = g["temp_c"].as_f64() {
                push(&mut out, format!("gpu{i}.temp_c"),
                    format!("{name} ({vendor}) temperature"),
                    "gpu", "\u{b0}C", t, src,
                    getb("gpu_temp_sampled_ms").as_u64()
                        .unwrap_or(sampled));
            }
            if let Some(m) = g["mem_total_gb"].as_f64() {
                push(&mut out, format!("gpu{i}.mem_total_gb"),
                    format!("{name} ({vendor}) memory total"),
                    "gpu", "GB", m, "dxgi adapter", sampled);
            }
        }
    }
    if let Some(w) = getb("watts").as_object() {
        for (key, label) in [("cpu", "CPU power"),
            ("gpu", "GPU power"), ("gpu_limit", "GPU power limit"),
            ("total", "CPU+GPU power"),
            ("est_total", "Estimated total power")] {
            if let Some(v) = w.get(key).and_then(|v| v.as_f64()) {
                push(&mut out, format!("watts.{key}"),
                    label.into(), "power", "W", v,
                    w.get("source").and_then(|s| s.as_str())
                        .unwrap_or(""), sampled);
            }
        }
    }
    // Detail groups: flatten every numeric leaf generically.
    if let Some(groups) = detail.as_object() {
        for (group, gv) in groups {
            let at = gv["sampled_ms"].as_u64().unwrap_or(sampled);
            flatten_group(&mut out, &mut seen, group, group,
                gv, at, 0);
        }
    }
    Value::Array(out)
}

fn unit_for_key(key: &str) -> &'static str {
    let k = key.to_ascii_lowercase();
    if k.ends_with("_c") || k.contains("temp") { "\u{b0}C" }
    else if k.ends_with("_pct") || k.ends_with("_percent") { "%" }
    else if k.ends_with("_mhz") { "MHz" }
    else if k.ends_with("_ghz") { "GHz" }
    else if k.ends_with("_rpm") { "RPM" }
    else if k.ends_with("_gb") { "GB" }
    else if k.ends_with("_mbps") { "MB/s" }
    else if k.ends_with("_w") || k.contains("watt") { "W" }
    else if k.ends_with("_v") || k.contains("voltage") { "V" }
    else if k.ends_with("_a") { "A" }
    else if k.ends_with("_secs") || k.ends_with("_sec") { "s" }
    else if k.ends_with("_bytes") { "B" }
    else { "" }
}

fn human_label(path: &str) -> String {
    path.rsplit('.').next().unwrap_or(path)
        .replace('_', " ")
}

fn flatten_group(out: &mut Vec<Value>,
                 seen: &mut std::collections::HashSet<String>,
                 group: &str, path: &str, v: &Value,
                 at: u64, depth: usize) {
    if depth > 4 || out.len() >= 400 { return; }
    match v {
        Value::Object(map) => {
            // Hardware-monitor sensor entry shape.
            if let (Some(name), Some(value)) = (
                map.get("name").and_then(|n| n.as_str()),
                map.get("value").and_then(|n| n.as_f64())) {
                let ty = map.get("type").and_then(|t| t.as_str())
                    .unwrap_or("");
                let unit = match ty {
                    "Temperature" => "\u{b0}C",
                    "Fan" => "RPM",
                    "Voltage" => "V",
                    "Power" => "W",
                    "Clock" => "MHz",
                    "Load" => "%",
                    "Current" => "A",
                    _ => "",
                };
                let hw = map.get("hardware")
                    .and_then(|h| h.as_str()).unwrap_or("");
                let id = format!("{group}.{hw}.{name}.{ty}");
                if value.is_finite() && seen.insert(id.clone()) {
                    out.push(json!({"id": id, "label": name,
                        "group": group, "unit": unit,
                        "value": value,
                        "source": if hw.is_empty() {
                            "hardware monitor".into()
                        } else { hw.to_string() },
                        "sampled_ms": at}));
                }
                return;
            }
            for (k, val) in map {
                if k == "sampled_ms" { continue; }
                flatten_group(out, seen, group,
                    &format!("{path}.{k}"), val, at, depth + 1);
            }
        }
        Value::Array(items) => {
            for (i, item) in items.iter().enumerate() {
                // Named array entries keep their name in id.
                let name = item.get("name")
                    .and_then(|n| n.as_str())
                    .map(|n| n.to_string())
                    .unwrap_or_else(|| i.to_string());
                flatten_group(out, seen, group,
                    &format!("{path}.{name}"), item, at,
                    depth + 1);
            }
        }
        Value::Number(n) => {
            if let Some(value) = n.as_f64() {
                if value.is_finite() && seen.insert(path.into()) {
                    out.push(json!({"id": path,
                        "label": human_label(path),
                        "group": group,
                        "unit": unit_for_key(path),
                        "value": value, "source": "detail group",
                        "sampled_ms": at}));
                }
            }
        }
        _ => {}
    }
}

fn run(cmd: &str, args: &[&str]) -> Option<String> {
    PROBE_SPAWNS.fetch_add(1, Ordering::Relaxed);
    let mut c = std::process::Command::new(cmd);
    c.args(args);
    let arg_strings: Vec<String> =
        args.iter().map(|a| a.to_string()).collect();
    let out = crate::output_logged(
        "hwinfo-probe", cmd, &arg_strings, &mut c).ok()?;
    if !out.status.success() {
        return None;
    }
    Some(String::from_utf8_lossy(&out.stdout).into_owned())
}

#[cfg(target_os = "windows")]
fn powershell_json(script: &str) -> Option<Value> {
    let text = run("powershell",
        &["-NoProfile", "-NonInteractive", "-Command", script])?;
    serde_json::from_str(text.trim()).ok()
}

/// Sampler state: static inventory cache + network counter
/// history for throughput deltas.
struct DetailSampler {
    static_cache: HashMap<&'static str, (Value, Instant)>,
    net_prev: HashMap<String, (u64, u64, Instant)>,
    #[cfg(target_os = "macos")]
    mac: Option<Option<macmon::Sampler>>,
}

impl DetailSampler {
    fn new() -> Self {
        DetailSampler {
            static_cache: HashMap::new(),
            net_prev: HashMap::new(),
            #[cfg(target_os = "macos")]
            mac: None,
        }
    }

    /// Static inventory for a group, read at most hourly.
    fn statics(&mut self, group: &'static str) -> Value {
        if let Some((v, at)) = self.static_cache.get(group) {
            if at.elapsed() < Duration::from_secs(3600) {
                return v.clone();
            }
        }
        // Windows: one PowerShell spawn fills every stale
        // inventory group, so the hourly inventory burst is
        // one process instead of four (patched 2026-12-30).
        #[cfg(target_os = "windows")]
        let v = {
            let stale: Vec<&'static str> =
                ["cpu", "memory", "disk", "system"]
                    .into_iter()
                    .filter(|g| self.static_cache.get(g)
                        .map(|(_, at)| at.elapsed()
                            >= Duration::from_secs(3600))
                        .unwrap_or(true))
                    .collect();
            for (g, value) in platform::statics_batch(&stale) {
                self.static_cache
                    .insert(g, (value, Instant::now()));
            }
            self.static_cache.get(group)
                .map(|(v, _)| v.clone())
                .unwrap_or_else(|| json!({}))
        };
        #[cfg(not(target_os = "windows"))]
        let v = platform::static_inventory(group);
        self.static_cache
            .insert(group, (v.clone(), Instant::now()));
        v
    }

    fn sample(&mut self, group: &'static str,
              stats: &Arc<RwLock<crate::stats::PcStats>>) -> Value {
        let value = match group {
            // GPU detail rides the existing 1 s GPU thread
            // (NVML/nvidia-smi already warm there); this
            // thread only republishes what it measured.
            "gpu" => {
                let from_stats = stats.read()
                    .map(|s| s.gpu_detail.clone())
                    .unwrap_or(None);
                match from_stats {
                    Some(v) if v.as_object()
                        .map(|o| !o.is_empty()).unwrap_or(false) => v,
                    // Mac iGPU: IOReport via platform sampler.
                    _ => platform::dynamic(self, group),
                }
            }
            _ => platform::dynamic(self, group),
        };
        self.sample_with_dynamic(group, value)
    }

    /// Finish a sampled group: throughput deltas, cached
    /// static inventory merged under dynamic values, empty
    /// readings hidden. The dynamic value may come from a
    /// batched read (one spawn for every due group).
    fn sample_with_dynamic(&mut self, group: &'static str,
                           mut value: Value) -> Value {
        if group == "network" {
            self.add_throughput(&mut value);
        }
        // Merge cached static inventory under dynamic values.
        let statics = self.statics(group);
        if let (Some(dst), Some(src)) =
            (value.as_object_mut(), statics.as_object())
        {
            for (k, v) in src {
                dst.entry(k.clone()).or_insert_with(|| v.clone());
            }
        }
        filter_empty(value)
    }

    /// rx/tx bytes counters -> Mbps from the previous sample.
    fn add_throughput(&mut self, v: &mut Value) {
        let Some(adapters) = v.get_mut("adapters")
            .and_then(|a| a.as_array_mut()) else { return };
        let now = Instant::now();
        for a in adapters.iter_mut() {
            let name = a["name"].as_str().unwrap_or("").to_string();
            let rx = a["rx_bytes"].as_u64();
            let tx = a["tx_bytes"].as_u64();
            if let (Some(rx), Some(tx)) = (rx, tx) {
                if let Some((prx, ptx, at)) = self.net_prev.get(&name) {
                    let dt = now.duration_since(*at).as_secs_f64();
                    if dt > 0.2 {
                        if let Some(o) = a.as_object_mut() {
                            o.insert("rx_mbps".into(), json!(
                                (rx.saturating_sub(*prx) as f64
                                    * 8.0 / 1_000_000.0 / dt * 10.0)
                                    .round() / 10.0));
                            o.insert("tx_mbps".into(), json!(
                                (tx.saturating_sub(*ptx) as f64
                                    * 8.0 / 1_000_000.0 / dt * 10.0)
                                    .round() / 10.0));
                        }
                    }
                }
                self.net_prev.insert(name, (rx, tx, now));
            }
        }
    }
}

/// Start the detail sampler. Idles at zero reads until a
/// stats request names a detail group; each demanded group
/// samples on a ~2 s cadence, unasked groups never.
pub fn start_detail_sampler(
    enabled: Arc<AtomicBool>,
    stats: Arc<RwLock<crate::stats::PcStats>>,
) {
    std::thread::spawn(move || {
        let mut sampler = DetailSampler::new();
        let mut last_sampled: HashMap<&'static str, Instant> =
            HashMap::new();
        let mut was_mask: u32 = 0;
        loop {
            if !enabled.load(Ordering::Relaxed) {
                std::thread::sleep(Duration::from_millis(500));
                continue;
            }
            let mask = demanded_mask();
            if mask != was_mask {
                crate::hap::tstat_log(&format!(
                    "hwinfo demand groups={:?} samples {}",
                    fields_echo(mask | BASIC_BIT), counters_line()));
                was_mask = mask;
            }
            // Estimate inventory: read once after Companion
            // first asks for stats (basic poll shows the
            // estimate gauge), then at most hourly. Zero
            // reads while nobody polls.
            if crate::stats::demanded() {
                let stale = inventory_cache().read().ok()
                    .and_then(|c| c.as_ref()
                        .map(|(_, at)| at.elapsed()
                            >= Duration::from_secs(3600)))
                    .unwrap_or(true);
                if stale && !load_inventory_disk_cache() {
                    refresh_inventory(&mut sampler);
                }
            }
            if mask == 0 {
                std::thread::sleep(Duration::from_millis(250));
                continue;
            }
            // Every due group in one batched read (Windows:
            // one PowerShell spawn for all of them instead
            // of one per group). GPU rides its own thread
            // and stays on the single-group path.
            let due: Vec<(usize, &'static str)> = GROUPS
                .iter().enumerate()
                .filter(|(i, group)| {
                    mask & (1 << i) != 0
                        && last_sampled.get(*group)
                            .map(|at| at.elapsed()
                                >= Duration::from_millis(
                                    GROUP_CADENCE_MS[*i]))
                            .unwrap_or(true)
                })
                .map(|(i, group)| (i, *group))
                .collect();
            for (i, group) in &due {
                last_sampled.insert(group, Instant::now());
                GROUP_SAMPLES[*i].fetch_add(1, Ordering::Relaxed);
            }
            let batch_groups: Vec<&'static str> = due.iter()
                .map(|(_, g)| *g)
                .filter(|g| *g != "gpu")
                .collect();
            let mut dynamics: std::collections::HashMap<
                &'static str, Value> =
                platform::dynamic_batch(&mut sampler, &batch_groups)
                    .into_iter().collect();
            for (_, group) in &due {
                let value = if *group == "gpu" {
                    sampler.sample(group, &stats)
                } else {
                    sampler.sample_with_dynamic(
                        group,
                        dynamics.remove(group)
                            .unwrap_or_else(|| json!({})))
                };
                if let Ok(mut cache) = detail_cache().write() {
                    cache.insert(group, (value, now_ms()));
                }
            }
            std::thread::sleep(Duration::from_millis(250));
        }
    });
}

mod platform;
#[cfg(test)]
mod tests;

// ---- Estimated total draw model (v2.9.0) ------------------
// Shawn, 2026-12-25: the HWinfo-level data exists primarily
// to make the estimated total wattage accurate; the only
// gauges are measured CPU+GPU and estimated total. The flat
// platform allowance (45/12/8 W) is replaced by a
// component sum from actual inventory, read once after
// Companion first asks for stats (the estimate gauge rides
// the basic poll), cached an hour, zero cost otherwise.
//
// Per-component assumptions (average draw, not peak):
//   RAM module   3.0 W desktop DIMM / 1.5 W SO-DIMM,
//                +0.5 W per 16 GB above 16 GB per module
//   NVMe SSD     2.5 W    SATA SSD 1.5 W    HDD 6 W
//   Fan          1.5 W each (counted from sensors when
//                readable, else class default 4/1/1)
//   Board        16 W desktop ATX (chipset, VRM losses,
//                audio/NIC/controllers) / 7 W mini /
//                5 W laptop
//   USB + other  5 W desktop / 2 W mini / 2 W laptop
//   PSU eff.     88% desktop / 85% mini brick / 90% laptop
//                (PSU class is not detectable in software;
//                the assumption rides the payload explicitly)
// CPU/GPU watts are measured when a sensor exists. When
// not, CPU is modeled from load% x TDP class (table below)
// and GPU from load% x power limit — labeled modeled in
// the breakdown, never presented as measured.

#[derive(Clone, Debug)]
pub struct Inventory {
    pub class: &'static str, // desktop | mini | laptop
    pub cpu_model: Option<String>,
    pub ram_modules: Vec<(f64, Option<f64>)>, // (gb, mhz)
    pub ram_total_gb: Option<f64>,
    pub drives: Vec<String>, // media/bus descriptions
    pub fan_count: Option<usize>,
    /// Internal display allowance W (Mac laptop only).
    pub display_w: Option<f64>,
}

impl Default for Inventory {
    fn default() -> Self {
        Inventory {
            class: if cfg!(target_os = "macos") {
                "laptop"
            } else {
                "desktop"
            },
            cpu_model: None,
            ram_modules: Vec::new(),
            ram_total_gb: None,
            drives: Vec::new(),
            fan_count: None,
            display_w: None,
        }
    }
}

fn inventory_cache()
    -> &'static RwLock<Option<(Inventory, Instant)>>
{
    static CACHE: std::sync::OnceLock<
        RwLock<Option<(Inventory, Instant)>>> =
        std::sync::OnceLock::new();
    CACHE.get_or_init(|| RwLock::new(None))
}

pub static INVENTORY_READS: AtomicU64 = AtomicU64::new(0);

fn current_inventory() -> Inventory {
    inventory_cache().read()
        .ok()
        .and_then(|c| c.as_ref().map(|(i, _)| i.clone()))
        .unwrap_or_default()
}

// ---- Inventory disk cache (patched 2026-12-25) ------------
// Service restarts (three during one update day) each paid a
// PowerShell/system_profiler inventory burst. The inventory
// now persists beside the config/log with the same hourly
// TTL; it is loaded only on Companion demand (pull-only
// preserved) and contains no secrets — class, CPU model,
// RAM/drive/fan counts for the estimate model.

pub const INVENTORY_TTL_SECS: i64 = 3600;

/// Cache file: beside HOMESTEAD_LOG_FILE when set (Windows
/// SYSTEM service -> ProgramData, writable by the service),
/// else beside config.json (desktop user profile / Mac
/// Application Support).
fn inventory_cache_path() -> std::path::PathBuf {
    if let Ok(log) = std::env::var("HOMESTEAD_LOG_FILE") {
        if let Some(dir) = std::path::Path::new(&log).parent() {
            return dir.join("hwinfo-inventory.json");
        }
    }
    crate::config_dir().join("hwinfo-inventory.json")
}

pub fn inventory_to_json(inv: &Inventory, saved_at_secs: i64) -> Value {
    json!({
        "v": 1,
        "saved_at_secs": saved_at_secs,
        "class": inv.class,
        "cpu_model": inv.cpu_model,
        "ram_modules": inv.ram_modules.iter()
            .map(|(gb, mhz)| json!([gb, mhz]))
            .collect::<Vec<_>>(),
        "ram_total_gb": inv.ram_total_gb,
        "drives": inv.drives,
        "fan_count": inv.fan_count,
        "display_w": inv.display_w,
    })
}

/// Parse a cache file body; None on corrupt/unknown shape or
/// stale/future timestamp. Pure.
pub fn inventory_from_json(
    v: &Value, now_secs: i64,
) -> Option<(Inventory, i64)> {
    if v["v"].as_u64() != Some(1) {
        return None;
    }
    let saved = v["saved_at_secs"].as_i64()?;
    let age = now_secs - saved;
    if !(0..INVENTORY_TTL_SECS).contains(&age) {
        return None;
    }
    let class = match v["class"].as_str()? {
        "desktop" => "desktop",
        "mini" => "mini",
        "laptop" => "laptop",
        _ => return None,
    };
    let ram_modules = v["ram_modules"].as_array()?
        .iter().filter_map(|m| {
            let a = m.as_array()?;
            Some((a.first()?.as_f64()?,
                  a.get(1).and_then(|x| x.as_f64())))
        }).collect();
    let drives = v["drives"].as_array()?
        .iter().filter_map(|d| d.as_str().map(String::from))
        .collect();
    Some((Inventory {
        class,
        cpu_model: v["cpu_model"].as_str().map(String::from),
        ram_modules,
        ram_total_gb: v["ram_total_gb"].as_f64(),
        drives,
        fan_count: v["fan_count"].as_u64().map(|n| n as usize),
        display_w: v["display_w"].as_f64(),
    }, age))
}

/// Load the disk cache into memory if fresh. Called only
/// from the demand path; returns true when a fresh cache
/// made the inventory read unnecessary.
fn load_inventory_disk_cache() -> bool {
    let Ok(text) = std::fs::read_to_string(inventory_cache_path())
    else { return false };
    let Ok(v) = serde_json::from_str::<Value>(&text)
    else { return false };
    let Some((inv, age)) =
        inventory_from_json(&v, crate::outside::now_secs() as i64)
    else { return false };
    crate::hap::tstat_log(&format!(
        "hwinfo inventory from disk cache (age {}s, class={})",
        age, inv.class));
    if let Ok(mut cache) = inventory_cache().write() {
        // Backdate the in-memory stamp by the cache age so
        // the hourly refresh still fires on schedule.
        *cache = Some((inv,
            Instant::now() - Duration::from_secs(age as u64)));
    }
    true
}

fn save_inventory_disk_cache(inv: &Inventory) {
    let body = inventory_to_json(
        inv, crate::outside::now_secs() as i64).to_string();
    let path = inventory_cache_path();
    if let Some(dir) = path.parent() {
        let _ = std::fs::create_dir_all(dir);
    }
    // Temp + rename: a crash mid-write never leaves a torn
    // cache (corrupt cache would just re-read, but cheap).
    let tmp = path.with_extension("json.tmp");
    if std::fs::write(&tmp, body).is_ok() {
        let _ = std::fs::rename(&tmp, &path);
    }
}

/// Machine class for the estimate model. Battery/chassis
/// evidence beats name heuristics: a Windows laptop (battery
/// or laptop chassis type) is "laptop", a Mac desktop (Mac
/// mini/iMac/Studio/Pro model, no battery) is "mini"/"desktop"
/// instead of the old blanket Mac=laptop.
pub fn classify_machine(
    is_macos: bool, cpu_lc: &str, system_lc: &str,
    model_id: &str, battery: bool,
    chassis_types: &[u64], chassis_type: Option<u64>,
) -> &'static str {
    // SMBIOS chassis: 8 portable, 9 laptop, 10 notebook,
    // 11 hand-held, 14 sub-notebook, 30 tablet, 31 convertible,
    // 32 detachable.
    let laptop_chassis = chassis_types.iter()
        .chain(chassis_type.iter())
        .any(|t| matches!(t, 8 | 9 | 10 | 11 | 14 | 30 | 31 | 32));
    if is_macos {
        let id = model_id.to_ascii_lowercase();
        let name = system_lc;
        if battery || id.contains("macbook")
            || name.contains("macbook") {
            return "laptop";
        }
        if id.contains("macmini") || name.contains("mac mini") {
            return "mini";
        }
        if id.contains("imac") || id.contains("macstudio")
            || id.contains("macpro") || name.contains("imac")
            || name.contains("mac studio")
            || name.contains("mac pro") {
            return "desktop";
        }
        // Unknown Mac with no battery evidence: keep the old
        // laptop default only when a battery exists (above);
        // otherwise desktop is the safer allowance.
        return "desktop";
    }
    if battery || laptop_chassis {
        return "laptop";
    }
    if ["n100", "n95", "n5105", "j4125", "celeron",
        "pentium silver", "atom"]
        .iter().any(|k| cpu_lc.contains(k))
        || ["mini", "nuc", "tiny", "micro", "sff"]
            .iter().any(|k| system_lc.contains(k))
    {
        return "mini";
    }
    "desktop"
}

/// Read inventory from the static sources + one sensors
/// pass for fan count. Called by the sampler thread only,
/// at most hourly, only after Companion asked for stats.
fn refresh_inventory(sampler: &mut DetailSampler) {
    INVENTORY_READS.fetch_add(1, Ordering::Relaxed);
    let cpu = sampler.statics("cpu");
    let memory = sampler.statics("memory");
    let disk = sampler.statics("disk");
    let system = sampler.statics("system");
    let sensors = platform::dynamic(sampler, "sensors");
    let mut inv = Inventory::default();
    inv.cpu_model = cpu["model"].as_str().map(|s| s.to_string());
    let model_lc = inv.cpu_model.clone().unwrap_or_default()
        .to_ascii_lowercase();
    let system_lc = format!("{} {}",
        system["system_model"].as_str().unwrap_or(""),
        system["motherboard"].as_str().unwrap_or(""))
        .to_ascii_lowercase();
    inv.class = classify_machine(
        cfg!(target_os = "macos"), &model_lc, &system_lc,
        system["model_id"].as_str().unwrap_or(""),
        system["battery_present"].as_bool().unwrap_or(false),
        &system["chassis_types"].as_array()
            .map(|a| a.iter().filter_map(|v| v.as_u64()).collect::<Vec<u64>>())
            .unwrap_or_default(),
        system["chassis_type"].as_u64());
    if let Some(modules) = memory["modules"].as_array() {
        inv.ram_modules = modules.iter().map(|m| (
            m["capacity_gb"].as_f64().unwrap_or(0.0),
            m["configured_speed_mhz"].as_f64()
                .or_else(|| m["speed_mhz"].as_f64()),
        )).filter(|(gb, _)| *gb > 0.0).collect();
    }
    inv.ram_total_gb = memory["total_gb"].as_f64();
    if let Some(disks) = disk["physical_disks"].as_array() {
        inv.drives = disks.iter().map(|d| format!("{} {} {}",
            d["media"].as_str().unwrap_or(""),
            d["bus"].as_str().unwrap_or(""),
            d["model"].as_str().unwrap_or("")))
            .collect();
    }
    if inv.drives.is_empty() {
        if let Some(vols) = disk["volumes_raw"].as_array() {
            inv.drives = vols.iter()
                .map(|_| "ssd".to_string()).collect();
        }
    }
    if let Some(list) = sensors["sensors"].as_array() {
        let fans = list.iter()
            .filter(|s| s["type"].as_str() == Some("Fan"))
            .count();
        if fans > 0 {
            inv.fan_count = Some(fans);
        }
    }
    if let Some(fans) = sensors["fans"].as_array() {
        if !fans.is_empty() {
            inv.fan_count = Some(fans.len());
        }
    }
    inv.display_w = platform::display_allowance_w();
    crate::hap::tstat_log(&format!(
        "hwinfo inventory read #{}: class={} cpu={:?} \
         ram_modules={} drives={} fans={:?}",
        INVENTORY_READS.load(Ordering::Relaxed), inv.class,
        inv.cpu_model, inv.ram_modules.len(), inv.drives.len(),
        inv.fan_count));
    save_inventory_disk_cache(&inv);
    if let Ok(mut cache) = inventory_cache().write() {
        *cache = Some((inv, Instant::now()));
    }
}

/// TDP class (W) by CPU model substring; None = unknown,
/// CPU watts then stay unmodeled rather than guessed.
pub fn cpu_tdp_w(model: &str) -> Option<f64> {
    let m = model.to_ascii_lowercase();
    let table: &[(&str, f64)] = &[
        ("5950x", 105.0), ("5900x", 105.0), ("5800x3d", 105.0),
        ("7800x3d", 120.0), ("7950x", 170.0), ("7900x", 170.0),
        ("7700x", 105.0), ("7600x", 105.0), ("5800x", 105.0),
        ("5600", 65.0), ("3600", 65.0), ("14900", 125.0),
        ("13900", 125.0), ("12900", 125.0), ("14700", 125.0),
        ("13700", 125.0), ("12700", 125.0), ("14600", 125.0),
        ("13600", 125.0), ("12600", 125.0), ("12400", 65.0),
        ("13400", 65.0), ("14400", 65.0), ("n100", 6.0),
        ("n95", 15.0), ("n5105", 10.0), ("j4125", 10.0),
        ("apple m1", 20.0), ("apple m2", 25.0),
        ("apple m3", 25.0), ("apple m4", 30.0),
    ];
    table.iter().find(|(k, _)| m.contains(k)).map(|(_, w)| *w)
}

#[derive(Clone, Debug)]
pub struct Estimate {
    pub total_w: f64,
    pub allowance_w: f64,
    pub efficiency: f64,
    pub ram_w: f64,
    pub storage_w: f64,
    pub fans_w: f64,
    pub board_w: f64,
    pub usb_other_w: f64,
    pub display_w: f64,
    pub cpu_w: Option<f64>,
    pub gpu_w: Option<f64>,
    pub cpu_source: &'static str,
    pub gpu_source: &'static str,
    pub class: &'static str,
}

impl Estimate {
    pub fn breakdown_json(&self) -> Value {
        let r = |v: f64| (v * 10.0).round() / 10.0;
        json!({
            "ram_w": r(self.ram_w),
            "storage_w": r(self.storage_w),
            "fans_w": r(self.fans_w),
            "board_w": r(self.board_w),
            "usb_other_w": r(self.usb_other_w),
            "display_w": r(self.display_w),
            "allowance_w": r(self.allowance_w),
            "efficiency": self.efficiency,
            "cpu_w": self.cpu_w.map(r),
            "gpu_w": self.gpu_w.map(r),
            "cpu_source": self.cpu_source,
            "gpu_source": self.gpu_source,
            "class": self.class,
        })
    }
}

/// Component-sum allowance from inventory (pure; testable).
pub fn allowance_from_inventory(inv: &Inventory)
    -> (f64, f64, f64, f64, f64, f64, f64)
{
    let laptop = inv.class == "laptop";
    let mini = inv.class == "mini";
    let ram_w = if !inv.ram_modules.is_empty() {
        inv.ram_modules.iter().map(|(gb, _)| {
            (if laptop { 1.5 } else { 3.0 })
                + ((gb - 16.0).max(0.0) / 16.0) * 0.5
        }).sum()
    } else {
        // Module layout unreadable: estimate count from
        // total capacity, 16 GB sticks.
        let total = inv.ram_total_gb.unwrap_or(
            if laptop { 16.0 } else { 32.0 });
        let sticks = (total / 16.0).ceil().max(1.0);
        sticks * if laptop { 1.5 } else { 3.0 }
    };
    let storage_w = if inv.drives.is_empty() {
        if laptop || mini { 2.5 } else { 5.0 }
    } else {
        inv.drives.iter().map(|d| {
            let d = d.to_ascii_lowercase();
            if d.contains("hdd") || d.contains("hard") {
                6.0
            } else if d.contains("nvme") {
                2.5
            } else if d.contains("ssd") || d.contains("sata") {
                1.5
            } else {
                2.5
            }
        }).sum()
    };
    let fan_count = inv.fan_count.unwrap_or(
        if inv.class == "desktop" { 4 } else { 1 });
    let fans_w = fan_count as f64 * 1.5;
    let board_w = match inv.class {
        "laptop" => 5.0,
        "mini" => 7.0,
        _ => 16.0,
    };
    let usb_other_w = if inv.class == "desktop" { 5.0 } else { 2.0 };
    let efficiency = match inv.class {
        "laptop" => 0.90,
        "mini" => 0.85,
        _ => 0.88,
    };
    let display_w = inv.display_w.unwrap_or(0.0);
    (ram_w, storage_w, fans_w, board_w, usb_other_w,
     display_w, efficiency)
}

/// Estimated total draw for the current stats sample.
/// None only when neither CPU nor GPU watts can be measured
/// or modeled — then the gauge hides, as before.
pub fn estimate(stats: &crate::stats::PcStats) -> Option<Estimate> {
    let inv = current_inventory();
    let (ram_w, storage_w, fans_w, board_w, usb_other_w,
         display_w, efficiency) = allowance_from_inventory(&inv);
    let allowance_w = ram_w + storage_w + fans_w + board_w
        + usb_other_w + display_w;
    let (cpu_w, cpu_source) = match stats.cpu_watts {
        Some(w) => (Some(w), "measured"),
        None => match (stats.cpu_pct,
                       inv.cpu_model.as_deref()
                           .and_then(cpu_tdp_w)) {
            (Some(load), Some(tdp)) => (
                Some(6.0 + (load / 100.0) * (tdp - 6.0).max(0.0)),
                "modeled from load x TDP class"),
            _ => (None, "unavailable"),
        },
    };
    let (gpu_w, gpu_source) = match stats.gpu_watts {
        Some(w) => (Some(w), "measured"),
        None => match (stats.gpu_pct, stats.gpu_watts_limit) {
            (Some(load), Some(limit)) => (
                Some(15.0 + (load / 100.0) * (limit - 15.0) * 0.8),
                "modeled from load x power limit"),
            _ => (None, "unavailable"),
        },
    };
    if cpu_w.is_none() && gpu_w.is_none() {
        return None;
    }
    let measured = cpu_w.unwrap_or(0.0) + gpu_w.unwrap_or(0.0);
    Some(Estimate {
        total_w: (measured + allowance_w) / efficiency,
        allowance_w,
        efficiency,
        ram_w, storage_w, fans_w, board_w, usb_other_w,
        display_w,
        cpu_w, gpu_w, cpu_source, gpu_source,
        class: inv.class,
    })
}
