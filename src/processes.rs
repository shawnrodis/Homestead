//! Top processes per stat for Companion long-press: GET
//! /power/processes?metric=cpu|ram|gpu|vram (token auth in
//! power.rs, gated on the same "Share PC stats" opt-in).
//!
//! Windows (both of Shawn's PCs): CPU/RAM from a Toolhelp snapshot
//! + GetProcessTimes/GetProcessMemoryInfo, CPU% measured over a
//! 600ms delta as percent of total capacity (Task Manager's
//! scale). GPU core per process from the GPU Engine counters
//! (busiest engine type, like Task Manager), VRAM per process
//! from GPU Process Memory dedicated+shared counters — both work
//! for NVIDIA and integrated graphics alike.
//! macOS/Linux: `ps` for CPU/RAM; GPU/VRAM per process is not
//! exposed there, reported plainly as unavailable.
//! Same-executable processes are grouped (browsers etc.) with a
//! process count, so the list reads as top *apps*.

use serde_json::{json, Value};
use std::collections::HashMap;

#[derive(Clone, Debug)]
pub struct ProcUse {
    pub name: String,
    pub pid: u32,
    pub value: f64, // percent for cpu/gpu, GB for ram/vram
}

/// Group by executable name (case-insensitive), sum values, keep
/// the busiest pid as representative, sort desc, take `limit`.
/// Drops zero/negative entries — a top list of idle processes is
/// noise.
pub fn group_top(items: Vec<ProcUse>, limit: usize) -> Vec<(String, u32, usize, f64)> {
    let mut by_name: HashMap<String, (String, u32, usize, f64, f64)> = HashMap::new();
    for it in items {
        if !it.value.is_finite() || it.value <= 0.0 || it.name.trim().is_empty() {
            continue;
        }
        let key = it.name.to_lowercase();
        let e = by_name
            .entry(key)
            .or_insert((it.name.clone(), it.pid, 0, 0.0, 0.0));
        e.2 += 1;
        e.3 += it.value;
        if it.value > e.4 {
            e.4 = it.value;
            e.1 = it.pid;
        }
    }
    let mut out: Vec<(String, u32, usize, f64)> =
        by_name.into_values().map(|(n, pid, c, v, _)| (n, pid, c, v)).collect();
    out.sort_by(|a, b| b.3.partial_cmp(&a.3).unwrap_or(std::cmp::Ordering::Equal));
    out.truncate(limit);
    out
}

/// pid from a GPU counter instance name:
/// `pid_1234_luid_0x00000000_0x0000abcd_phys_0_eng_0_engtype_3D`.
pub fn parse_instance_pid(name: &str) -> Option<u32> {
    name.strip_prefix("pid_")?.split('_').next()?.parse().ok()
}

/// Per-pid GPU core %: sum per engine type, busiest type wins
/// (Task Manager's per-process GPU column), capped at 100.
pub fn gpu_by_pid(items: &[(String, f64)]) -> HashMap<u32, f64> {
    let mut by_pid_type: HashMap<(u32, &str), f64> = HashMap::new();
    for (name, value) in items {
        if !value.is_finite() || *value < 0.0 {
            continue;
        }
        let Some(pid) = parse_instance_pid(name) else { continue };
        let kind = name.split("engtype_").nth(1).unwrap_or("all");
        *by_pid_type.entry((pid, kind)).or_default() += value;
    }
    let mut out: HashMap<u32, f64> = HashMap::new();
    for ((pid, _), v) in by_pid_type {
        let v = v.min(100.0);
        let e = out.entry(pid).or_insert(0.0);
        if v > *e {
            *e = v;
        }
    }
    out
}

/// Per-pid VRAM GB from GPU Process Memory dedicated+shared
/// counter instances (values are bytes).
pub fn vram_by_pid(dedicated: &[(String, f64)], shared: &[(String, f64)]) -> HashMap<u32, f64> {
    let mut out: HashMap<u32, f64> = HashMap::new();
    for (name, value) in dedicated.iter().chain(shared.iter()) {
        if !value.is_finite() || *value < 0.0 {
            continue;
        }
        let Some(pid) = parse_instance_pid(name) else { continue };
        *out.entry(pid).or_default() += value / 1_073_741_824.0;
    }
    out
}

pub fn metric_label(metric: &str) -> Option<(&'static str, &'static str)> {
    // (label, unit)
    match metric {
        "cpu" => Some(("CPU", "percent")),
        "ram" => Some(("RAM", "gb")),
        "gpu" => Some(("GPU core", "percent")),
        "vram" => Some(("VRAM", "gb")),
        "disk" => Some(("Disk", "mbps")),
        _ => None,
    }
}

/// Sample top processes for one metric. Blocking (~600ms on
/// Windows for the CPU/GPU rate delta); call off the UI thread.
pub fn top_processes(metric: &str, limit: usize) -> Value {
    let Some((label, unit)) = metric_label(metric) else {
        return json!({"error": "unknown metric"});
    };
    let (items, note) = sample(metric);
    let grouped = group_top(items, limit);
    json!({
        "metric": metric,
        "label": label,
        "unit": unit,
        "hostname": crate::power::hostname(),
        "note": note,
        "processes": grouped.iter().map(|(name, pid, count, value)| json!({
            "name": name, "pid": pid, "count": count,
            "value": (value * 100.0).round() / 100.0,
        })).collect::<Vec<_>>(),
    })
}

#[cfg(target_os = "windows")]
fn sample(metric: &str) -> (Vec<ProcUse>, Option<String>) {
    win::sample(metric)
}

#[cfg(not(target_os = "windows"))]
fn sample(metric: &str) -> (Vec<ProcUse>, Option<String>) {
    if metric == "gpu" || metric == "vram" || metric == "disk" {
        return (
            Vec::new(),
            Some("Per-process GPU/disk use is only available on Windows desktops.".into()),
        );
    }
    // ps: pid, %cpu (of one core — divide by cores for total
    // capacity), rss KiB, comm (may contain spaces on macOS).
    let cores = std::thread::available_parallelism()
        .map(|n| n.get() as f64)
        .unwrap_or(1.0);
    let mut cmd = std::process::Command::new("ps");
    cmd.args(["-axo", "pid=,%cpu=,rss=,comm="]);
    let out = crate::output_logged(
        "process-list", "ps",
        &["-axo".into(), "pid=,%cpu=,rss=,comm=".into()],
        &mut cmd);
    let Ok(out) = out else {
        return (Vec::new(), Some("Could not run ps on the desktop.".into()));
    };
    let text = String::from_utf8_lossy(&out.stdout);
    let mut items = Vec::new();
    for line in text.lines() {
        let mut parts = line.split_whitespace();
        let (Some(pid), Some(cpu), Some(rss)) = (parts.next(), parts.next(), parts.next())
        else {
            continue;
        };
        let name = parts.collect::<Vec<_>>().join(" ");
        let base = name.rsplit('/').next().unwrap_or(&name).to_string();
        let value = if metric == "cpu" {
            cpu.parse::<f64>().unwrap_or(0.0) / cores
        } else {
            rss.parse::<f64>().unwrap_or(0.0) / 1_048_576.0
        };
        if let Ok(pid) = pid.parse() {
            items.push(ProcUse { name: base, pid, value });
        }
    }
    (items, None)
}

#[cfg(target_os = "windows")]
mod win {
    use super::{gpu_by_pid, vram_by_pid, ProcUse};
    use std::collections::HashMap;
    use std::ffi::c_void;

    const TH32CS_SNAPPROCESS: u32 = 0x0000_0002;
    const PROCESS_QUERY_LIMITED_INFORMATION: u32 = 0x1000;
    const INVALID_HANDLE: isize = -1;

    #[repr(C)]
    struct ProcessEntry32W {
        size: u32,
        usage: u32,
        pid: u32,
        default_heap_id: usize,
        module_id: u32,
        threads: u32,
        parent_pid: u32,
        pri_class_base: i32,
        flags: u32,
        exe_file: [u16; 260],
    }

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
    struct ProcessMemoryCounters {
        cb: u32,
        page_fault_count: u32,
        peak_working_set_size: usize,
        working_set_size: usize,
        quota_peak_paged_pool_usage: usize,
        quota_paged_pool_usage: usize,
        quota_peak_non_paged_pool_usage: usize,
        quota_non_paged_pool_usage: usize,
        pagefile_usage: usize,
        peak_pagefile_usage: usize,
    }

    #[repr(C)]
    #[derive(Default)]
    struct IoCounters {
        read_ops: u64,
        write_ops: u64,
        other_ops: u64,
        read_bytes: u64,
        write_bytes: u64,
        other_bytes: u64,
    }

    extern "system" {
        fn CreateToolhelp32Snapshot(flags: u32, pid: u32) -> isize;
        fn Process32FirstW(snapshot: isize, entry: *mut ProcessEntry32W) -> i32;
        fn Process32NextW(snapshot: isize, entry: *mut ProcessEntry32W) -> i32;
        fn OpenProcess(access: u32, inherit: i32, pid: u32) -> isize;
        fn CloseHandle(handle: isize) -> i32;
        fn GetProcessTimes(
            process: isize,
            creation: *mut FileTime,
            exit: *mut FileTime,
            kernel: *mut FileTime,
            user: *mut FileTime,
        ) -> i32;
        fn GetProcessIoCounters(process: isize, counters: *mut IoCounters) -> i32;
        fn K32GetProcessMemoryInfo(
            process: isize,
            counters: *mut ProcessMemoryCounters,
            cb: u32,
        ) -> i32;
        fn PdhOpenQueryW(data_source: *const u16, user_data: usize, query: *mut isize) -> u32;
        fn PdhAddEnglishCounterW(
            query: isize,
            path: *const u16,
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
    #[link(name = "pdh")]
    extern "system" {}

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

    fn wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(std::iter::once(0)).collect()
    }

    /// pid -> executable name for every process we can see.
    fn process_names() -> HashMap<u32, String> {
        let mut names = HashMap::new();
        unsafe {
            let snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
            if snap == INVALID_HANDLE || snap == 0 {
                return names;
            }
            let mut entry = ProcessEntry32W {
                size: std::mem::size_of::<ProcessEntry32W>() as u32,
                usage: 0,
                pid: 0,
                default_heap_id: 0,
                module_id: 0,
                threads: 0,
                parent_pid: 0,
                pri_class_base: 0,
                flags: 0,
                exe_file: [0; 260],
            };
            let mut ok = Process32FirstW(snap, &mut entry);
            while ok != 0 {
                let end = entry
                    .exe_file
                    .iter()
                    .position(|&c| c == 0)
                    .unwrap_or(entry.exe_file.len());
                let name = String::from_utf16_lossy(&entry.exe_file[..end]);
                if entry.pid > 4 && !name.is_empty() {
                    names.insert(entry.pid, name);
                }
                ok = Process32NextW(snap, &mut entry);
            }
            CloseHandle(snap);
        }
        names
    }

    /// (cpu ticks kernel+user, working set bytes) for one pid.
    fn proc_times_mem(pid: u32) -> Option<(u64, usize)> {
        unsafe {
            let handle = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
            if handle == 0 {
                return None;
            }
            let (mut c, mut e, mut k, mut u) = (
                FileTime::default(),
                FileTime::default(),
                FileTime::default(),
                FileTime::default(),
            );
            let ticks = if GetProcessTimes(handle, &mut c, &mut e, &mut k, &mut u) != 0 {
                Some(k.ticks() + u.ticks())
            } else {
                None
            };
            let mut mem = ProcessMemoryCounters {
                cb: std::mem::size_of::<ProcessMemoryCounters>() as u32,
                ..Default::default()
            };
            let ws = if K32GetProcessMemoryInfo(handle, &mut mem, mem.cb) != 0 {
                mem.working_set_size
            } else {
                0
            };
            CloseHandle(handle);
            ticks.map(|t| (t, ws))
        }
    }

    fn counter_items(counter: isize) -> Vec<(String, f64)> {
        if counter == 0 {
            return Vec::new();
        }
        unsafe {
            let mut buffer_size: u32 = 0;
            let mut item_count: u32 = 0;
            if PdhGetFormattedCounterArrayW(
                counter,
                PDH_FMT_DOUBLE,
                &mut buffer_size,
                &mut item_count,
                std::ptr::null_mut(),
            ) != PDH_MORE_DATA
                || buffer_size == 0
            {
                return Vec::new();
            }
            let mut buffer = vec![0u64; (buffer_size as usize).div_ceil(8)];
            if PdhGetFormattedCounterArrayW(
                counter,
                PDH_FMT_DOUBLE,
                &mut buffer_size,
                &mut item_count,
                buffer.as_mut_ptr() as *mut FmtItem,
            ) != 0
            {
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
                        String::from_utf16_lossy(std::slice::from_raw_parts(it.name, len)),
                        it.value.value,
                    )
                })
                .collect()
        }
    }

    /// One PDH query over the given counter paths; when `rate` is
    /// set, collect, wait 600ms, collect again (GPU Engine
    /// Utilization is a rate counter and needs the delta).
    fn pdh_sample(paths: &[&str], rate: bool) -> Vec<Vec<(String, f64)>> {
        unsafe {
            let mut query: isize = 0;
            if PdhOpenQueryW(std::ptr::null(), 0, &mut query) != 0 || query == 0 {
                return paths.iter().map(|_| Vec::new()).collect();
            }
            let counters: Vec<isize> = paths
                .iter()
                .map(|p| {
                    let mut counter: isize = 0;
                    let path = wide(p);
                    if PdhAddEnglishCounterW(query, path.as_ptr(), 0, &mut counter) != 0 {
                        0
                    } else {
                        counter
                    }
                })
                .collect();
            PdhCollectQueryData(query);
            if rate {
                std::thread::sleep(std::time::Duration::from_millis(600));
                PdhCollectQueryData(query);
            }
            let out = counters.iter().map(|&c| counter_items(c)).collect();
            PdhCloseQuery(query);
            out
        }
    }

    pub fn sample(metric: &str) -> (Vec<ProcUse>, Option<String>) {
        let names = process_names();
        let named = |by_pid: HashMap<u32, f64>| -> Vec<ProcUse> {
            by_pid
                .into_iter()
                .filter_map(|(pid, value)| {
                    names.get(&pid).map(|name| ProcUse {
                        name: name.clone(),
                        pid,
                        value,
                    })
                })
                .collect()
        };
        match metric {
            "ram" => {
                let items = names
                    .iter()
                    .filter_map(|(&pid, name)| {
                        let (_, ws) = proc_times_mem(pid)?;
                        Some(ProcUse {
                            name: name.clone(),
                            pid,
                            value: ws as f64 / 1_073_741_824.0,
                        })
                    })
                    .collect();
                (items, None)
            }
            "cpu" => {
                let cores = std::thread::available_parallelism()
                    .map(|n| n.get() as f64)
                    .unwrap_or(1.0);
                let first: HashMap<u32, u64> = names
                    .keys()
                    .filter_map(|&pid| proc_times_mem(pid).map(|(t, _)| (pid, t)))
                    .collect();
                let started = std::time::Instant::now();
                std::thread::sleep(std::time::Duration::from_millis(600));
                let elapsed_ticks = started.elapsed().as_secs_f64() * 10_000_000.0; // 100ns units
                let mut by_pid = HashMap::new();
                for (&pid, &before) in &first {
                    if let Some((after, _)) = proc_times_mem(pid) {
                        let pct = 100.0 * after.saturating_sub(before) as f64
                            / (elapsed_ticks * cores);
                        if pct > 0.0 {
                            by_pid.insert(pid, pct.min(100.0));
                        }
                    }
                }
                (named(by_pid), None)
            }
            "disk" => {
                // Read+write transfer bytes delta over 600ms.
                let io_bytes = |pid: u32| -> Option<u64> {
                    unsafe {
                        let handle = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
                        if handle == 0 { return None; }
                        let mut io = IoCounters::default();
                        let ok = GetProcessIoCounters(handle, &mut io);
                        CloseHandle(handle);
                        if ok != 0 { Some(io.read_bytes + io.write_bytes) } else { None }
                    }
                };
                let first: HashMap<u32, u64> = names.keys()
                    .filter_map(|&pid| io_bytes(pid).map(|b| (pid, b))).collect();
                let started = std::time::Instant::now();
                std::thread::sleep(std::time::Duration::from_millis(600));
                let dt = started.elapsed().as_secs_f64();
                let mut by_pid = HashMap::new();
                for (&pid, &before) in &first {
                    if let Some(after) = io_bytes(pid) {
                        let mbps = after.saturating_sub(before) as f64 / dt / 1_048_576.0;
                        if mbps > 0.0 { by_pid.insert(pid, mbps); }
                    }
                }
                (named(by_pid), None)
            }
            "gpu" => {
                let sets = pdh_sample(&[r"\GPU Engine(*)\Utilization Percentage"], true);
                (named(gpu_by_pid(&sets[0])), None)
            }
            "vram" => {
                let sets = pdh_sample(
                    &[
                        r"\GPU Process Memory(*)\Dedicated Usage",
                        r"\GPU Process Memory(*)\Shared Usage",
                    ],
                    false,
                );
                (named(vram_by_pid(&sets[0], &sets[1])), None)
            }
            _ => (Vec::new(), None),
        }
    }

    // c_void kept for FFI signatures above if extended.
    #[allow(dead_code)]
    fn _unused(_: *mut c_void) {}
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn groups_by_app_and_sorts() {
        let items = vec![
            ProcUse { name: "chrome.exe".into(), pid: 10, value: 5.0 },
            ProcUse { name: "Chrome.exe".into(), pid: 11, value: 7.0 },
            ProcUse { name: "game.exe".into(), pid: 12, value: 40.0 },
            ProcUse { name: "idle.exe".into(), pid: 13, value: 0.0 },
        ];
        let top = group_top(items, 10);
        assert_eq!(top.len(), 2);
        assert_eq!(top[0].0, "game.exe");
        assert_eq!(top[1].2, 2); // two chrome processes grouped
        assert_eq!(top[1].3, 12.0);
        assert_eq!(top[1].1, 11); // busiest pid represents the group
    }

    #[test]
    fn gpu_and_vram_per_pid() {
        let engine = vec![
            ("pid_10_luid_0x0_0x2a_phys_0_eng_0_engtype_3D".into(), 30.0),
            ("pid_10_luid_0x0_0x2a_phys_0_eng_1_engtype_Copy".into(), 80.0),
            ("pid_11_luid_0x0_0x2a_phys_0_eng_0_engtype_3D".into(), 25.0),
        ];
        let by_pid = gpu_by_pid(&engine);
        assert_eq!(by_pid[&10], 80.0); // busiest engine type
        assert_eq!(by_pid[&11], 25.0);
        assert_eq!(parse_instance_pid("pid_10_luid_0x0_0x2a"), Some(10));
        let dedicated = vec![("pid_10_luid_0x0_0x2a_phys_0".into(), 536_870_912.0)];
        let shared = vec![("pid_10_luid_0x0_0x2a_phys_0".into(), 536_870_912.0)];
        assert_eq!(vram_by_pid(&dedicated, &shared)[&10], 1.0);
    }
}
