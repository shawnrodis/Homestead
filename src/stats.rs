//! PC stats for Companion (desktop v2.0.14): CPU / GPU / RAM usage,
//! sampled every 3 seconds (GPU core every second) only when explicitly enabled on a background thread and served
//! from cache at GET /power/stats (same token auth as power.rs), so
//! the phone can poll ~1s in-app with little delay. The widget
//! refreshes far slower (Android limits) — in-app is the live view.
//!
//! No new dependencies: OS counters directly where cheap
//! (GetSystemTimes/GlobalMemoryStatusEx on Windows, /proc on Linux),
//! `top`/`vm_stat` on macOS, and `nvidia-smi` for GPU where present
//! (null GPU fields when it isn't — e.g. macOS, integrated-only).

use serde_json::{json, Value};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, RwLock};
use std::time::Duration;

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
    pub sampled_ms: u64,
    pub enabled: bool,
}

impl PcStats {
    pub fn to_json(&self) -> Value {
        json!({
            "awake": true,
            "hostname": crate::power::hostname(),
            "os": std::env::consts::OS,
            "cpu_pct": self.cpu_pct,
            "ram_pct": self.ram_pct,
            "ram_used_gb": self.ram_used_gb,
            "ram_total_gb": self.ram_total_gb,
            "gpu_pct": self.gpu_pct,
            // nvidia-smi utilization.gpu: GPU core utilization,
            // the metric NVIDIA overlay reports as GPU usage.
            "gpu_util_source": "utilization.gpu",
            "gpu_mem_used_gb": self.gpu_mem_used_gb,
            "gpu_mem_total_gb": self.gpu_mem_total_gb,
            "gpu_name": self.gpu_name,
            "sampled_ms": self.sampled_ms,
            "enabled": self.enabled,
        })
    }
}

fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// Parse one `nvidia-smi --query-gpu=... --format=csv,noheader,nounits`
/// line: "name, util, mem_used_mib, mem_total_mib".
pub fn parse_nvidia_smi(line: &str) -> Option<(String, f64, f64, f64)> {
    let parts: Vec<&str> = line.split(',').map(|s| s.trim()).collect();
    if parts.len() != 4 {
        return None;
    }
    Some((
        parts[0].to_string(),
        parts[1].parse().ok()?,
        parts[2].parse::<f64>().ok()? / 1024.0,
        parts[3].parse::<f64>().ok()? / 1024.0,
    ))
}

fn sample_gpu(stats: &mut PcStats) {
    let mut cmd = std::process::Command::new("nvidia-smi");
    cmd.args([
        "--query-gpu=name,utilization.gpu,memory.used,memory.total",
        "--format=csv,noheader,nounits",
    ]);
    crate::hide_console(&mut cmd);
    let out = cmd.output();
    if let Ok(out) = out {
        if out.status.success() {
            let text = String::from_utf8_lossy(&out.stdout);
            if let Some((name, util, used, total)) =
                text.lines().next().and_then(parse_nvidia_smi)
            {
                stats.gpu_name = Some(name);
                stats.gpu_pct = Some(util);
                stats.gpu_mem_used_gb = Some(used);
                stats.gpu_mem_total_gb = Some(total);
                return;
            }
        }
    }
    stats.gpu_pct = None;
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
    extern "system" {
        fn GetSystemTimes(idle: *mut FileTime, kernel: *mut FileTime, user: *mut FileTime) -> i32;
        fn GlobalMemoryStatusEx(status: *mut MemoryStatusEx) -> i32;
    }

    pub struct Sampler {
        prev: Option<(u64, u64)>, // (idle, total)
    }
    impl Sampler {
        pub fn new() -> Self {
            Sampler { prev: None }
        }
        pub fn sample(&mut self, stats: &mut super::PcStats) {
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

#[cfg(target_os = "macos")]
mod os {
    pub struct Sampler;
    impl Sampler {
        pub fn new() -> Self {
            Sampler
        }
        pub fn sample(&mut self, stats: &mut super::PcStats) {
            // CPU: second `top` sample is the live one (~1s apart).
            if let Ok(out) = std::process::Command::new("top")
                .args(["-l", "2", "-n", "0"])
                .output()
            {
                let text = String::from_utf8_lossy(&out.stdout);
                if let Some(line) = text.lines().filter(|l| l.contains("CPU usage")).last() {
                    // "CPU usage: 12.3% user, 4.5% sys, 83.2% idle"
                    if let Some(idle) = line
                        .split(',')
                        .find(|p| p.contains("idle"))
                        .and_then(|p| p.trim().trim_end_matches("% idle").parse::<f64>().ok())
                    {
                        stats.cpu_pct = Some((100.0 - idle).clamp(0.0, 100.0));
                    }
                }
            }
            let total = std::process::Command::new("sysctl")
                .args(["-n", "hw.memsize"])
                .output()
                .ok()
                .and_then(|o| {
                    String::from_utf8_lossy(&o.stdout)
                        .trim()
                        .parse::<f64>()
                        .ok()
                })
                .map(|b| b / 1_073_741_824.0);
            if let (Some(total), Ok(out)) = (
                total,
                std::process::Command::new("vm_stat").output(),
            ) {
                let text = String::from_utf8_lossy(&out.stdout);
                let page_size = text
                    .lines()
                    .next()
                    .and_then(|l| {
                        l.split("page size of ")
                            .nth(1)?
                            .split(' ')
                            .next()?
                            .parse::<f64>()
                            .ok()
                    })
                    .unwrap_or(16384.0);
                let pages = |key: &str| -> f64 {
                    text.lines()
                        .find(|l| l.starts_with(key))
                        .and_then(|l| {
                            l.split(':').nth(1)?.trim().trim_end_matches('.').parse::<f64>().ok()
                        })
                        .unwrap_or(0.0)
                };
                let free_gb = (pages("Pages free")
                    + pages("Pages inactive")
                    + pages("Pages speculative"))
                    * page_size
                    / 1_073_741_824.0;
                stats.ram_total_gb = Some(total);
                stats.ram_used_gb = Some((total - free_gb).max(0.0));
                stats.ram_pct = Some(100.0 * (total - free_gb).max(0.0) / total);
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

/// Start the sampler; returns the shared cache the endpoint reads.
/// Explicit opt-in: while `enabled` is false nothing is sampled at
/// all (no nvidia-smi, no counters) — the thread just waits.
pub fn start_sampler(enabled: Arc<AtomicBool>) -> Arc<RwLock<PcStats>> {
    let cache = Arc::new(RwLock::new(PcStats::default()));
    // GPU core on its own 1s thread: utilization.gpu is the metric
    // NVIDIA overlay shows, and at the old 6s cadence it visibly
    // lagged the overlay. nvidia-smi spawn ~1/s only while enabled.
    {
        let shared = cache.clone();
        let enabled = enabled.clone();
        std::thread::spawn(move || loop {
            if enabled.load(Ordering::Relaxed) {
                let mut gpu = PcStats::default();
                sample_gpu(&mut gpu);
                if let Ok(mut slot) = shared.write() {
                    slot.gpu_pct = gpu.gpu_pct;
                    slot.gpu_mem_used_gb = gpu.gpu_mem_used_gb;
                    slot.gpu_mem_total_gb = gpu.gpu_mem_total_gb;
                    slot.gpu_name = gpu.gpu_name;
                }
            }
            std::thread::sleep(Duration::from_millis(1000));
        });
    }
    let shared = cache.clone();
    std::thread::spawn(move || {
        let mut sampler = os::Sampler::new();
        loop {
            if !enabled.load(Ordering::Relaxed) {
                if let Ok(mut slot) = shared.write() {
                    if slot.enabled { *slot = PcStats::default(); }
                }
                std::thread::sleep(Duration::from_millis(500));
                continue;
            }
            let mut stats = shared.read().map(|s| s.clone()).unwrap_or_default();
            sampler.sample(&mut stats);
            stats.sampled_ms = now_ms();
            stats.enabled = true;
            if let Ok(mut slot) = shared.write() {
                // GPU thread may have written fresher core values
                // since our clone; don't roll them back.
                stats.gpu_pct = slot.gpu_pct;
                stats.gpu_mem_used_gb = slot.gpu_mem_used_gb;
                stats.gpu_mem_total_gb = slot.gpu_mem_total_gb;
                stats.gpu_name = slot.gpu_name.clone();
                *slot = stats;
            }
            std::thread::sleep(Duration::from_millis(3000));
        }
    });
    cache
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_nvidia_smi_line() {
        let (name, util, used, total) =
            parse_nvidia_smi("NVIDIA GeForce RTX 3080 Ti, 37, 5120, 12288").unwrap();
        assert_eq!(name, "NVIDIA GeForce RTX 3080 Ti");
        assert_eq!(util, 37.0);
        assert_eq!(used, 5.0);
        assert_eq!(total, 12.0);
        assert!(parse_nvidia_smi("garbage").is_none());
    }
}
