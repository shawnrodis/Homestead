//! Per-platform detail reads. Every function here runs ONLY
//! while its group is demanded (see hwinfo.rs), on the
//! detail sampler thread, at the group's cadence. Expensive
//! reads (PowerShell/WMI spawns, system_profiler, SMART) are
//! either static inventory (hourly cache in hwinfo.rs) or
//! throttled by the group cadence table there. Anything
//! unreadable without admin/a missing tool returns absent.

use super::DetailSampler;
use serde_json::Value;
#[cfg(any(target_os = "windows", target_os = "macos", target_os = "linux"))]
use serde_json::json;

/// Static inventory per group (cached hourly by caller):
/// model/board/BIOS/RAM modules/disk models — things that
/// do not change while the machine runs.
pub fn static_inventory(group: &str) -> Value {
    #[cfg(target_os = "windows")]
    return win::statics(group);
    #[cfg(target_os = "macos")]
    return mac::statics(group);
    #[cfg(target_os = "linux")]
    return linux::statics(group);
    #[cfg(not(any(target_os = "windows", target_os = "macos",
                  target_os = "linux")))]
    {
        let _ = group;
        json!({})
    }
}

/// Static inventory for several groups at once. Windows
/// reads them in one PowerShell spawn; other platforms
/// read per group (their sources are separate tools).
pub fn statics_batch(groups: &[&'static str])
    -> Vec<(&'static str, Value)>
{
    #[cfg(target_os = "windows")]
    return win::statics_batch(groups);
    #[cfg(not(target_os = "windows"))]
    return groups.iter()
        .map(|g| (*g, static_inventory(g))).collect();
}

/// Dynamic values for several due groups at once. Windows
/// reads them in one PowerShell spawn (patched 2026-12-30);
/// other platforms read per group. Same values, same
/// cadences — fewer processes.
pub fn dynamic_batch(
    sampler: &mut DetailSampler,
    groups: &[&'static str],
) -> Vec<(&'static str, Value)> {
    #[cfg(target_os = "windows")]
    {
        let _ = sampler;
        return win::dynamic_batch(groups);
    }
    #[cfg(not(target_os = "windows"))]
    return groups.iter()
        .map(|g| (*g, dynamic(sampler, g))).collect();
}

/// Dynamic values per group at the group's cadence.
pub fn dynamic(sampler: &mut DetailSampler, group: &str) -> Value {
    #[cfg(target_os = "windows")]
    {
        let _ = sampler;
        return win::dynamic(group);
    }
    #[cfg(target_os = "macos")]
    return mac::dynamic(sampler, group);
    #[cfg(target_os = "linux")]
    {
        let _ = sampler;
        return linux::dynamic(group);
    }
    #[cfg(not(any(target_os = "windows", target_os = "macos",
                  target_os = "linux")))]
    {
        let _ = (sampler, group);
        json!({})
    }
}

/// Internal-display allowance (Mac laptops): brightness
/// from ioreg, scaled 2-9 W. Read only during the hourly
/// inventory refresh. None elsewhere (external monitors
/// have their own plugs and are not PC draw).
pub fn display_allowance_w() -> Option<f64> {
    #[cfg(target_os = "macos")]
    {
        let text = super::run("ioreg", &["-rn", "AppleBacklightDisplay"])?;
        let grab = |key: &str| -> Option<f64> {
            text.lines().find(|l| l.contains(key))
                .and_then(|l| l.rsplit('=').next())
                .and_then(|n| n.trim().trim_matches(|c: char|
                    !c.is_ascii_digit() && c != '.')
                    .parse::<f64>().ok())
        };
        // "brightness" value + max in the same dict on most
        // models; fall back to a mid-brightness 5 W when the
        // panel exists but brightness is unreadable.
        match (grab("\"brightness\""), grab("\"max-brightness\"")) {
            (Some(b), Some(max)) if max > 0.0 =>
                Some(2.0 + 7.0 * (b / max).clamp(0.0, 1.0)),
            _ => Some(5.0),
        }
    }
    #[cfg(not(target_os = "macos"))]
    None
}

#[cfg(target_os = "windows")]
mod win {
    use super::super::powershell_json;
    use serde_json::Value;
#[cfg(any(target_os = "windows", target_os = "macos", target_os = "linux"))]
use serde_json::json;

    const PRE: &str = "$ErrorActionPreference='SilentlyContinue';";

    // Each group read is a PowerShell expression producing a
    // hashtable. Due groups run in ONE PowerShell spawn
    // (patched 2026-12-30): a spawn per group meant up to
    // ~80 powershell.exe launches a minute with every group
    // demanded (network alone every 2 s), each paying full
    // interpreter + CIM startup. Cadences and values are
    // unchanged; only the process count drops. A group that
    // throws yields {} for that group, never the batch.
    fn statics_expr(group: &str) -> Option<String> {
        Some(match group {
            "cpu" => "$p=Get-CimInstance Win32_Processor|Select-Object -First 1;\
                @{model=$p.Name;manufacturer=$p.Manufacturer;cores=$p.NumberOfCores;\
                threads=$p.NumberOfLogicalProcessors;max_clock_mhz=$p.MaxClockSpeed;\
                socket=$p.SocketDesignation;l2_cache_kb=$p.L2CacheSize;\
                l3_cache_kb=$p.L3CacheSize}".into(),
            "memory" => "$m=@(Get-CimInstance Win32_PhysicalMemory|ForEach-Object{\
                @{capacity_gb=[math]::Round($_.Capacity/1GB,1);speed_mhz=$_.Speed;\
                configured_speed_mhz=$_.ConfiguredClockSpeed;manufacturer=$_.Manufacturer;\
                part=$_.PartNumber;slot=$_.DeviceLocator}});\
                @{modules=$m;module_count=$m.Count}".into(),
            "disk" => "$d=@(Get-PhysicalDisk|ForEach-Object{\
                @{model=$_.FriendlyName;media=$_.MediaType;bus=$_.BusType;\
                size_gb=[math]::Round($_.Size/1GB,1);health=$_.HealthStatus;\
                operational=$_.OperationalStatus}});\
                @{physical_disks=$d}".into(),
            "system" => "$cs=Get-CimInstance Win32_ComputerSystem;\
                $bb=Get-CimInstance Win32_BaseBoard;$bios=Get-CimInstance Win32_BIOS;\
                $os=Get-CimInstance Win32_OperatingSystem;\
                $enc=Get-CimInstance Win32_SystemEnclosure|Select-Object -First 1;\
                $bat=@(Get-CimInstance Win32_Battery).Count;\
                @{system_model=$cs.Model;manufacturer=$cs.Manufacturer;\
                chassis_types=@($enc.ChassisTypes);battery_present=($bat -gt 0);\
                motherboard=($bb.Manufacturer+' '+$bb.Product);\
                bios_version=$bios.SMBIOSBIOSVersion;\
                os_name=$os.Caption;os_build=$os.BuildNumber;\
                os_version=$os.Version}".into(),
            _ => return None,
        })
    }

    fn dynamic_expr(group: &str) -> Option<String> {
        Some(match group {
            "cpu" => "$p=Get-CimInstance Win32_Processor|Select-Object -First 1;\
                $cores=@(Get-Counter '\\Processor(*)\\% Processor Time' -SampleInterval 1 -MaxSamples 2|\
                Select-Object -Last 1 -ExpandProperty CounterSamples|\
                Where-Object{$_.InstanceName -match '^\\d+$'}|\
                Sort-Object{[int]$_.InstanceName}|\
                ForEach-Object{[math]::Round($_.CookedValue,1)});\
                @{load_pct=$p.LoadPercentage;current_clock_mhz=$p.CurrentClockSpeed;\
                per_core_pct=$cores}".into(),
            "memory" => "$os=Get-CimInstance Win32_OperatingSystem;\
                $pf=Get-CimInstance Win32_PageFileUsage|Select-Object -First 1;\
                @{total_gb=[math]::Round($os.TotalVisibleMemorySize/1MB,2);\
                free_gb=[math]::Round($os.FreePhysicalMemory/1MB,2);\
                swap_total_gb=if($pf){[math]::Round($pf.AllocatedBaseSize/1KB,2)};\
                swap_used_gb=if($pf){[math]::Round($pf.CurrentUsage/1KB,2)}}".into(),
            "disk" => "$v=@(Get-CimInstance Win32_LogicalDisk -Filter 'DriveType=3'|\
                ForEach-Object{@{name=$_.DeviceID;label=$_.VolumeName;\
                filesystem=$_.FileSystem;size_gb=[math]::Round($_.Size/1GB,1);\
                free_gb=[math]::Round($_.FreeSpace/1GB,1)}});\
                @{volumes=$v}".into(),
            "network" => "$a=@(Get-NetAdapter -Physical|\
                Where-Object{$_.Status -eq 'Up'}|ForEach-Object{\
                $s=Get-NetAdapterStatistics -Name $_.Name;\
                $ip=Get-NetIPAddress -InterfaceIndex $_.ifIndex -AddressFamily IPv4|\
                Select-Object -First 1;\
                @{name=$_.Name;description=$_.InterfaceDescription;\
                link_mbps=[math]::Round($_.LinkSpeed/1MB,0);\
                rx_bytes=$s.ReceivedBytes;tx_bytes=$s.SentBytes;\
                ipv4=$ip.IPAddress;mac=$_.MacAddress}});\
                @{adapters=$a}".into(),
            "system" => "$os=Get-CimInstance Win32_OperatingSystem;\
                @{uptime_secs=[int]((Get-Date)-$os.LastBootUpTime).TotalSeconds;\
                process_count=@(Get-Process).Count;\
                thread_count=@(Get-Process|ForEach-Object{$_.Threads.Count}|\
                Measure-Object -Sum).Sum}".into(),
            // Libre/OpenHardwareMonitor WMI when the user runs
            // one: every temperature/fan/voltage/power sensor.
            // Absent/failing backs off 5 minutes (below) so we
            // don't churn PowerShell spawns on machines without
            // LHM/OHM installed.
            "sensors" => "$out=@();\
                foreach($ns in 'root/LibreHardwareMonitor','root/OpenHardwareMonitor'){\
                try{$s=Get-CimInstance -Namespace $ns -ClassName Sensor -ErrorAction Stop|\
                Where-Object{$_.SensorType -in 'Temperature','Fan','Voltage','Power','Clock','Load'};\
                if($s){$out=@($s|ForEach-Object{@{name=$_.Name;type=$_.SensorType;\
                value=[math]::Round($_.Value,2);hardware=$_.Parent}});break}}catch{}};\
                @{sensors=$out}".into(),
            "battery" => "$b=Get-CimInstance Win32_Battery|Select-Object -First 1;\
                if(-not $b){@{}}else{\
                $cyc=(Get-CimInstance -Namespace root\\wmi -ClassName BatteryCycleCount|\
                Select-Object -First 1).CycleCount;\
                @{percent=$b.EstimatedChargeRemaining;status=$b.BatteryStatus;\
                charging=($b.BatteryStatus -eq 2 -or $b.BatteryStatus -eq 6);\
                cycle_count=$cyc;name=$b.Name;\
                runtime_min=$b.EstimatedRunTime}}".into(),
            _ => return None,
        })
    }

    /// One script for every requested group: each group in
    /// its own try/catch, one JSON object out. Pure.
    fn batch_script(
        groups: &[&'static str],
        expr: fn(&str) -> Option<String>,
    ) -> String {
        let mut script = format!("{PRE}$o=@{{}};");
        for group in groups {
            if let Some(e) = expr(group) {
                script += &format!(
                    "try{{$o['{group}']=$({e})}}catch{{$o['{group}']=@{{}}}};");
            }
        }
        script += "$o|ConvertTo-Json -Compress -Depth 6";
        script
    }

    fn run_batch(
        groups: &[&'static str],
        expr: fn(&str) -> Option<String>,
    ) -> Vec<(&'static str, Value)> {
        let runnable: Vec<&'static str> = groups.iter()
            .copied().filter(|g| expr(g).is_some()).collect();
        let out = if runnable.is_empty() {
            json!({})
        } else {
            powershell_json(&batch_script(&runnable, expr))
                .unwrap_or_else(|| json!({}))
        };
        groups.iter().map(|g| {
            let v = out.get(g).cloned()
                .filter(|v| v.is_object())
                .unwrap_or_else(|| json!({}));
            (*g, v)
        }).collect()
    }

    pub fn statics(group: &str) -> Value {
        // Single-group callers share the batch path.
        let groups: [&'static str; 1] =
            [match group {
                "cpu" => "cpu", "memory" => "memory",
                "disk" => "disk", "system" => "system",
                _ => return json!({}),
            }];
        statics_batch(&groups).pop()
            .map(|(_, v)| v).unwrap_or_else(|| json!({}))
    }

    pub fn statics_batch(groups: &[&'static str])
        -> Vec<(&'static str, Value)>
    {
        run_batch(groups, statics_expr)
    }

    pub fn dynamic(group: &str) -> Value {
        let groups: [&'static str; 1] =
            [match group {
                "cpu" => "cpu", "gpu" => "gpu",
                "memory" => "memory", "disk" => "disk",
                "network" => "network", "system" => "system",
                "sensors" => "sensors", "battery" => "battery",
                _ => return json!({}),
            }];
        dynamic_batch(&groups).pop()
            .map(|(_, v)| v).unwrap_or_else(|| json!({}))
    }

    pub fn dynamic_batch(groups: &[&'static str])
        -> Vec<(&'static str, Value)>
    {
        use std::sync::atomic::{AtomicU64, Ordering};
        static SENSORS_ABSENT_UNTIL_MS: AtomicU64 =
            AtomicU64::new(0);
        let now_ms = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0);
        // Sensors absent: leave it out of the spawn entirely
        // (its value is {} either way) until the backoff ends.
        let sensors_absent = groups.contains(&"sensors")
            && now_ms < SENSORS_ABSENT_UNTIL_MS
                .load(Ordering::Relaxed);
        let runnable: Vec<&'static str> = groups.iter()
            .copied()
            .filter(|g| !(sensors_absent && *g == "sensors"))
            .collect();
        let mut results = run_batch(&runnable, dynamic_expr);
        if groups.contains(&"sensors") && !sensors_absent {
            let has_sensors = results.iter()
                .find(|(g, _)| *g == "sensors")
                .and_then(|(_, v)| v["sensors"].as_array())
                .map(|a| !a.is_empty()).unwrap_or(false);
            SENSORS_ABSENT_UNTIL_MS.store(
                if has_sensors { 0 }
                else { now_ms.saturating_add(300_000) },
                Ordering::Relaxed);
        }
        if sensors_absent {
            results.push(("sensors", json!({})));
        }
        results
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        #[test]
        fn batch_script_one_spawn_all_groups() {
            let script = batch_script(
                &["cpu", "memory", "network", "sensors"],
                dynamic_expr);
            // One JSON conversion for the whole batch, each
            // group isolated in its own try/catch.
            assert_eq!(script.matches("ConvertTo-Json").count(), 1);
            for g in ["cpu", "memory", "network", "sensors"] {
                assert!(script.contains(
                    &format!("try{{$o['{g}']=$(")), "{g}");
                assert!(script.contains(
                    &format!("catch{{$o['{g}']=@{{}}}}")), "{g}");
            }
            // Unknown groups add nothing to the script.
            let empty = batch_script(&["gpu"], dynamic_expr);
            assert!(!empty.contains("$o['gpu']"));
            // Statics batch covers the inventory groups.
            let statics = batch_script(
                &["cpu", "memory", "disk", "system"],
                statics_expr);
            assert_eq!(
                statics.matches("ConvertTo-Json").count(), 1);
            assert!(statics.contains("Win32_PhysicalMemory"));
            assert!(statics.contains("Get-PhysicalDisk"));
        }
    }
}

#[cfg(target_os = "macos")]
mod mac {
    use super::super::{run, DetailSampler};
    use serde_json::Value;
#[cfg(any(target_os = "windows", target_os = "macos", target_os = "linux"))]
use serde_json::json;

    fn sysctl(key: &str) -> Option<String> {
        run("sysctl", &["-n", key]).map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
    }

    pub fn statics(group: &str) -> Value {
        match group {
            "cpu" => json!({
                "model": sysctl("machdep.cpu.brand_string"),
                "cores": sysctl("hw.physicalcpu")
                    .and_then(|s| s.parse::<u64>().ok()),
                "threads": sysctl("hw.logicalcpu")
                    .and_then(|s| s.parse::<u64>().ok()),
                "max_clock_mhz": sysctl("hw.cpufrequency_max")
                    .and_then(|s| s.parse::<u64>().ok())
                    .map(|hz| hz / 1_000_000),
            }),
            "memory" => {
                // system_profiler is slow: static cache only.
                let mut out = json!({
                    "total_gb": sysctl("hw.memsize")
                        .and_then(|s| s.parse::<u64>().ok())
                        .map(|b| (b as f64 / 1_073_741_824.0 * 10.0)
                            .round() / 10.0),
                });
                if let Some(text) = run("system_profiler",
                    &["SPMemoryDataType", "-json"]) {
                    if let Ok(v) = serde_json::from_str::<Value>(&text) {
                        if let Some(o) = out.as_object_mut() {
                            o.insert("modules_raw".into(),
                                v["SPMemoryDataType"].clone());
                        }
                    }
                }
                out
            }
            "system" => {
                let mut out = json!({
                    "os_name": run("sw_vers", &["-productName"])
                        .map(|s| s.trim().to_string()),
                    "os_version": run("sw_vers", &["-productVersion"])
                        .map(|s| s.trim().to_string()),
                    "os_build": run("sw_vers", &["-buildVersion"])
                        .map(|s| s.trim().to_string()),
                    "model_id": sysctl("hw.model"),
                    "battery_present": run("ioreg",
                        &["-rn", "AppleSmartBattery"])
                        .map(|t| t.contains("AppleSmartBattery"))
                        .unwrap_or(false),
                });
                if let Some(text) = run("system_profiler",
                    &["SPHardwareDataType", "-json"]) {
                    if let Ok(v) = serde_json::from_str::<Value>(&text) {
                        // Model/chip only — never the serial.
                        let hw = &v["SPHardwareDataType"][0];
                        if let Some(o) = out.as_object_mut() {
                            o.insert("system_model".into(),
                                hw["machine_name"].clone());
                            o.insert("chip".into(),
                                hw["chip_type"].clone());
                            o.insert("firmware".into(),
                                hw["boot_rom_version"].clone());
                        }
                    }
                }
                out
            }
            "disk" => {
                let mut out = json!({});
                if let Some(text) = run("system_profiler",
                    &["SPStorageDataType", "-json"]) {
                    if let Ok(v) = serde_json::from_str::<Value>(&text) {
                        if let Some(o) = out.as_object_mut() {
                            o.insert("volumes_raw".into(),
                                v["SPStorageDataType"].clone());
                        }
                    }
                }
                out
            }
            _ => json!({}),
        }
    }

    fn macmon(sampler: &mut DetailSampler)
        -> Option<macmon::Metrics>
    {
        if sampler.mac.is_none() {
            sampler.mac = Some(macmon::Sampler::new().ok());
        }
        sampler.mac.as_mut()
            .and_then(|s| s.as_mut())
            .and_then(|s| s.get_metrics_now().ok())
    }

    pub fn dynamic(sampler: &mut DetailSampler, group: &str) -> Value {
        match group {
            "gpu" => {
                let mut out = json!({});
                if let Some(m) = macmon(sampler) {
                    if let Some(o) = out.as_object_mut() {
                        o.insert("temp_c".into(),
                            json!(m.temp.gpu_temp_avg.map(|t|
                                (t as f64 * 10.0).round() / 10.0)));
                        o.insert("core_clock_mhz".into(),
                            json!(m.gpu_freq_mhz));
                        o.insert("active_pct".into(), json!(
                            (m.gpu_active_ratio as f64 * 1000.0)
                                .round() / 10.0));
                        o.insert("ane_w".into(), json!(
                            (m.ane_power as f64 * 100.0).round()
                                / 100.0));
                    }
                }
                out
            }
            "cpu" => {
                let mut out = json!({});
                if let Some(m) = macmon(sampler) {
                    if let Some(o) = out.as_object_mut() {
                        o.insert("temp_c".into(),
                            json!(m.temp.cpu_temp_avg.map(|t|
                                (t as f64 * 10.0).round() / 10.0)));
                        o.insert("per_core".into(), json!(m.cpu_tiers
                            .iter().flat_map(|t| t.cores.iter())
                            .map(|c| json!({
                                "core": c.core_id,
                                "freq_mhz": c.freq_mhz,
                                "active_pct": (c.active_ratio as f64
                                    * 1000.0).round() / 10.0,
                            })).collect::<Vec<_>>()));
                        o.insert("tiers".into(), json!(m.cpu_tiers
                            .iter().map(|t| json!({
                                "freq_mhz": t.freq_mhz,
                                "active_pct": (t.active_ratio as f64
                                    * 1000.0).round() / 10.0,
                            })).collect::<Vec<_>>()));
                    }
                }
                out
            }
            "sensors" => {
                let mut out = json!({});
                if let Some(m) = macmon(sampler) {
                    if let Some(o) = out.as_object_mut() {
                        o.insert("cpu_temp_c".into(),
                            json!(m.temp.cpu_temp_avg.map(|t|
                                (t as f64 * 10.0).round() / 10.0)));
                        o.insert("gpu_temp_c".into(),
                            json!(m.temp.gpu_temp_avg.map(|t|
                                (t as f64 * 10.0).round() / 10.0)));
                        // IOReport power planes (no admin,
                        // unlike powermetrics).
                        o.insert("ane_w".into(), json!(
                            (m.ane_power as f64 * 100.0).round()
                                / 100.0));
                        o.insert("chip_w".into(), json!(
                            (m.chip_power as f64 * 100.0).round()
                                / 100.0));
                        o.insert("sys_w".into(), json!(
                            (m.sys_power as f64 * 100.0).round()
                                / 100.0));
                        o.insert("fans".into(), json!(m.fans.iter()
                            .map(|f| json!({
                                "name": f.name, "rpm": f.rpm,
                            })).collect::<Vec<_>>()));
                    }
                }
                out
            }
            "memory" => {
                let mut out = json!({});
                if let Some(m) = macmon(sampler) {
                    if let Some(o) = out.as_object_mut() {
                        o.insert("used_gb".into(), json!(
                            (m.memory.ram_usage as f64
                                / 1_073_741_824.0 * 100.0).round()
                                / 100.0));
                        o.insert("swap_used_gb".into(), json!(
                            (m.memory.swap_usage as f64
                                / 1_073_741_824.0 * 100.0).round()
                                / 100.0));
                        o.insert("swap_total_gb".into(), json!(
                            (m.memory.swap_total as f64
                                / 1_073_741_824.0 * 100.0).round()
                                / 100.0));
                    }
                }
                out
            }
            "disk" => {
                // df is cheap; volumes only, no APFS internals.
                let mut vols = Vec::new();
                if let Some(text) = run("df", &["-kP"]) {
                    for line in text.lines().skip(1) {
                        let f: Vec<&str> =
                            line.split_whitespace().collect();
                        if f.len() < 6 || !f[0].starts_with("/dev/") {
                            continue;
                        }
                        let kb = |i: usize| f[i].parse::<f64>()
                            .unwrap_or(0.0) / 1_048_576.0;
                        vols.push(json!({
                            "name": f[5],
                            "size_gb": (kb(1) * 10.0).round() / 10.0,
                            "free_gb": (kb(3) * 10.0).round() / 10.0,
                        }));
                    }
                }
                json!({ "volumes": vols })
            }
            "network" => {
                // netstat -ibn: per-interface byte counters.
                let mut adapters = Vec::new();
                let mut seen = std::collections::HashSet::new();
                if let Some(text) = run("netstat", &["-ibn"]) {
                    for line in text.lines().skip(1) {
                        let f: Vec<&str> =
                            line.split_whitespace().collect();
                        if f.len() < 10 || f[0].starts_with("lo")
                            || !seen.insert(f[0].to_string()) {
                            continue;
                        }
                        // Columns: Name Mtu Network Address
                        // Ipkts Ierrs Ibytes Opkts Oerrs Obytes
                        if let (Ok(rx), Ok(tx)) =
                            (f[6].parse::<u64>(), f[9].parse::<u64>())
                        {
                            adapters.push(json!({
                                "name": f[0],
                                "rx_bytes": rx, "tx_bytes": tx,
                            }));
                        }
                    }
                }
                json!({ "adapters": adapters })
            }
            "system" => {
                let boot = sysctl("kern.boottime")
                    .and_then(|s| {
                        // "{ sec = 1234567890, usec = 0 }"
                        s.split("sec = ").nth(1)
                            .and_then(|r| r.split(',').next())
                            .and_then(|n| n.trim().parse::<u64>().ok())
                    });
                let now = std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .map(|d| d.as_secs()).unwrap_or(0);
                json!({
                    "uptime_secs": boot.map(|b| now.saturating_sub(b)),
                    "process_count": run("ps", &["-axo", "pid="])
                        .map(|s| s.lines().count()),
                })
            }
            "battery" => {
                let mut out = json!({});
                if let Some(text) = run("pmset", &["-g", "batt"]) {
                    if let Some(o) = out.as_object_mut() {
                        for part in text.split(|c: char| c == ';'
                            || c == '\n') {
                            let part = part.trim();
                            if let Some(p) = part.strip_suffix('%') {
                                if let Some(n) = p.rsplit(|c: char|
                                    !c.is_ascii_digit()).next() {
                                    o.insert("percent".into(),
                                        json!(n.parse::<u64>().ok()));
                                }
                            }
                            if part.contains("charging")
                                && !part.contains("discharging") {
                                o.insert("charging".into(), json!(true));
                            }
                            if part.contains("discharging") {
                                o.insert("charging".into(), json!(false));
                            }
                            if part.contains("remaining") {
                                o.insert("runtime".into(),
                                    json!(part.to_string()));
                            }
                        }
                    }
                }
                if let Some(text) = run("ioreg",
                    &["-rn", "AppleSmartBattery"]) {
                    let grab = |key: &str| -> Option<u64> {
                        text.lines()
                            .find(|l| l.contains(key))
                            .and_then(|l| l.rsplit('=').next())
                            .and_then(|n| n.trim().parse::<u64>().ok())
                    };
                    if let Some(o) = out.as_object_mut() {
                        o.insert("cycle_count".into(),
                            json!(grab("\"CycleCount\"")));
                        let max = grab("\"MaxCapacity\"");
                        let design = grab("\"DesignCapacity\"");
                        o.insert("health_pct".into(), json!(
                            match (max, design) {
                                (Some(m), Some(d)) if d > 0 =>
                                    Some((m as f64 / d as f64 * 1000.0)
                                        .round() / 10.0),
                                _ => None,
                            }));
                        o.insert("temp_c".into(), json!(
                            grab("\"Temperature\"")
                                .map(|t| t as f64 / 100.0)));
                    }
                }
                out
            }
            _ => json!({}),
        }
    }
}

#[cfg(target_os = "linux")]
mod linux {
    use super::super::run;
    use serde_json::Value;
#[cfg(any(target_os = "windows", target_os = "macos", target_os = "linux"))]
use serde_json::json;

    fn read(path: &str) -> Option<String> {
        std::fs::read_to_string(path).ok()
    }

    pub fn statics(group: &str) -> Value {
        match group {
            "cpu" => {
                let info = read("/proc/cpuinfo").unwrap_or_default();
                let field = |k: &str| info.lines()
                    .find(|l| l.starts_with(k))
                    .and_then(|l| l.split(':').nth(1))
                    .map(|s| s.trim().to_string());
                json!({
                    "model": field("model name"),
                    "threads": info.matches("processor").count(),
                    "cores": field("cpu cores")
                        .and_then(|s| s.parse::<u64>().ok()),
                    "cache": field("cache size"),
                })
            }
            "memory" => {
                // dmidecode needs root; modules hide without it.
                let mut out = json!({});
                if let Some(text) = run("dmidecode",
                    &["-t", "memory"]) {
                    let mut modules = Vec::new();
                    let mut cur = serde_json::Map::new();
                    for line in text.lines() {
                        let line = line.trim();
                        if line.starts_with("Memory Device") {
                            if !cur.is_empty() {
                                modules.push(Value::Object(cur.clone()));
                                cur.clear();
                            }
                        } else if let Some((k, v)) =
                            line.split_once(':') {
                            let k = k.trim();
                            if ["Size", "Speed", "Manufacturer",
                                "Part Number", "Locator"]
                                .contains(&k)
                                && !v.trim().starts_with("No Module")
                                && v.trim() != "Unknown" {
                                cur.insert(
                                    k.to_lowercase()
                                        .replace(' ', "_"),
                                    json!(v.trim()));
                            }
                        }
                    }
                    if !cur.is_empty() {
                        modules.push(Value::Object(cur));
                    }
                    if let Some(o) = out.as_object_mut() {
                        o.insert("modules".into(), json!(modules));
                    }
                }
                out
            }
            "disk" => {
                let mut out = json!({});
                if let Some(text) = run("lsblk",
                    &["-dno", "NAME,MODEL,SIZE,TYPE,ROTA"]) {
                    let disks: Vec<Value> = text.lines()
                        .filter(|l| l.contains("disk"))
                        .map(|l| json!({ "info": l.trim() }))
                        .collect();
                    if let Some(o) = out.as_object_mut() {
                        o.insert("physical_disks".into(), json!(disks));
                    }
                }
                out
            }
            "system" => {
                let dmi = |f: &str| read(&format!(
                    "/sys/devices/virtual/dmi/id/{f}"))
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty()
                        && s != "To be filled by O.E.M.");
                let os = read("/etc/os-release").unwrap_or_default();
                let os_field = |k: &str| os.lines()
                    .find(|l| l.starts_with(k))
                    .and_then(|l| l.split_once('='))
                    .map(|(_, v)| v.trim_matches('"').to_string());
                json!({
                    "system_model": dmi("product_name"),
                    "manufacturer": dmi("sys_vendor"),
                    "motherboard": match (dmi("board_vendor"),
                                          dmi("board_name")) {
                        (Some(a), Some(b)) => Some(format!("{a} {b}")),
                        (a, b) => a.or(b),
                    },
                    "bios_version": dmi("bios_version"),
                    "chassis_type": dmi("chassis_type")
                        .and_then(|v| v.parse::<u64>().ok()),
                    "battery_present": std::fs::read_dir(
                        "/sys/class/power_supply")
                        .map(|d| d.flatten().any(|e| e.file_name()
                            .to_string_lossy().starts_with("BAT")))
                        .unwrap_or(false),
                    "os_name": os_field("PRETTY_NAME"),
                    "os_version": os_field("VERSION_ID"),
                })
            }
            _ => json!({}),
        }
    }

    pub fn dynamic(group: &str) -> Value {
        match group {
            "cpu" => {
                // Per-core load from /proc/stat deltas is
                // stateful; the sampler cadence makes a
                // 200 ms double-read cheap and stateless.
                let read_cores = || -> Vec<(u64, u64)> {
                    read("/proc/stat").unwrap_or_default().lines()
                        .filter(|l| l.starts_with("cpu")
                            && l.as_bytes().get(3)
                                .map(|b| b.is_ascii_digit())
                                .unwrap_or(false))
                        .map(|l| {
                            let f: Vec<u64> = l.split_whitespace()
                                .skip(1)
                                .filter_map(|n| n.parse().ok())
                                .collect();
                            let idle = f.get(3).copied().unwrap_or(0)
                                + f.get(4).copied().unwrap_or(0);
                            (f.iter().sum(), idle)
                        })
                        .collect()
                };
                let a = read_cores();
                std::thread::sleep(
                    std::time::Duration::from_millis(200));
                let b = read_cores();
                let per_core: Vec<f64> = a.iter().zip(b.iter())
                    .map(|((t1, i1), (t2, i2))| {
                        let dt = t2.saturating_sub(*t1) as f64;
                        if dt <= 0.0 { 0.0 } else {
                            ((1.0 - (i2.saturating_sub(*i1) as f64)
                                / dt) * 1000.0).round() / 10.0
                        }
                    })
                    .collect();
                let freq = read(
                    "/sys/devices/system/cpu/cpu0/cpufreq/\
                     scaling_cur_freq")
                    .and_then(|s| s.trim().parse::<u64>().ok())
                    .map(|khz| khz / 1000);
                let max_freq = read(
                    "/sys/devices/system/cpu/cpu0/cpufreq/\
                     cpuinfo_max_freq")
                    .and_then(|s| s.trim().parse::<u64>().ok())
                    .map(|khz| khz / 1000);
                json!({
                    "per_core_pct": per_core,
                    "current_clock_mhz": freq,
                    "max_clock_mhz": max_freq,
                    "temp_c": hwmon_temp(),
                })
            }
            "memory" => {
                let info = read("/proc/meminfo").unwrap_or_default();
                let kb = |k: &str| info.lines()
                    .find(|l| l.starts_with(k))
                    .and_then(|l| l.split_whitespace().nth(1))
                    .and_then(|n| n.parse::<f64>().ok())
                    .map(|n| (n / 1_048_576.0 * 100.0).round()
                        / 100.0);
                json!({
                    "total_gb": kb("MemTotal:"),
                    "free_gb": kb("MemAvailable:"),
                    "swap_total_gb": kb("SwapTotal:"),
                    "swap_used_gb": match (kb("SwapTotal:"),
                                           kb("SwapFree:")) {
                        (Some(t), Some(f)) => Some(
                            ((t - f) * 100.0).round() / 100.0),
                        _ => None,
                    },
                })
            }
            "disk" => {
                let mut vols = Vec::new();
                if let Some(text) = run("df", &["-kP"]) {
                    for line in text.lines().skip(1) {
                        let f: Vec<&str> =
                            line.split_whitespace().collect();
                        if f.len() < 6
                            || !f[0].starts_with("/dev/") {
                            continue;
                        }
                        let gb = |i: usize| f[i].parse::<f64>()
                            .unwrap_or(0.0) / 1_048_576.0;
                        vols.push(json!({
                            "name": f[5],
                            "size_gb": (gb(1) * 10.0).round() / 10.0,
                            "free_gb": (gb(3) * 10.0).round() / 10.0,
                        }));
                    }
                }
                // SMART health/temp only if smartctl already
                // exists; never require installing it.
                let mut smart = Vec::new();
                if let Some(scan) = run("smartctl", &["--scan"]) {
                    for line in scan.lines().take(4) {
                        let Some(dev) = line.split_whitespace().next()
                        else { continue };
                        if let Some(text) =
                            run("smartctl", &["-H", "-A", dev]) {
                            let health = text.lines()
                                .find(|l| l.contains(
                                    "overall-health"))
                                .and_then(|l| l.rsplit(':').next())
                                .map(|s| s.trim().to_string());
                            let temp = text.lines()
                                .find(|l| l.contains(
                                    "Temperature_Celsius")
                                    || l.contains(
                                        "Temperature Sensor"))
                                .and_then(|l| l.split_whitespace()
                                    .last())
                                .and_then(|n| n.parse::<f64>().ok());
                            smart.push(json!({
                                "device": dev, "health": health,
                                "temp_c": temp,
                            }));
                        }
                    }
                }
                json!({ "volumes": vols, "smart": smart })
            }
            "network" => {
                let mut adapters = Vec::new();
                if let Some(text) = read("/proc/net/dev") {
                    for line in text.lines().skip(2) {
                        let Some((name, rest)) =
                            line.split_once(':') else { continue };
                        let name = name.trim();
                        if name == "lo" {
                            continue;
                        }
                        let f: Vec<u64> = rest.split_whitespace()
                            .filter_map(|n| n.parse().ok()).collect();
                        if f.len() >= 16 {
                            let speed = read(&format!(
                                "/sys/class/net/{name}/speed"))
                                .and_then(|s| s.trim()
                                    .parse::<i64>().ok())
                                .filter(|s| *s > 0);
                            adapters.push(json!({
                                "name": name,
                                "link_mbps": speed,
                                "rx_bytes": f[0],
                                "tx_bytes": f[8],
                            }));
                        }
                    }
                }
                json!({ "adapters": adapters })
            }
            "system" => {
                let uptime = read("/proc/uptime")
                    .and_then(|s| s.split_whitespace().next()
                        .and_then(|n| n.parse::<f64>().ok()))
                    .map(|s| s as u64);
                let procs = std::fs::read_dir("/proc")
                    .map(|d| d.filter(|e| e.as_ref()
                        .map(|e| e.file_name().to_string_lossy()
                            .chars().all(|c| c.is_ascii_digit()))
                        .unwrap_or(false))
                        .count())
                    .ok();
                json!({
                    "uptime_secs": uptime,
                    "process_count": procs,
                })
            }
            "sensors" => {
                let mut sensors = Vec::new();
                if let Ok(entries) =
                    std::fs::read_dir("/sys/class/hwmon") {
                    for entry in entries.flatten() {
                        let dir = entry.path();
                        let chip = std::fs::read_to_string(
                            dir.join("name"))
                            .map(|s| s.trim().to_string())
                            .unwrap_or_default();
                        for i in 1..=16 {
                            let label = std::fs::read_to_string(
                                dir.join(format!("temp{i}_label")))
                                .map(|s| s.trim().to_string())
                                .unwrap_or_else(|_| format!("temp{i}"));
                            if let Ok(raw) = std::fs::read_to_string(
                                dir.join(format!("temp{i}_input"))) {
                                if let Ok(milli) =
                                    raw.trim().parse::<f64>() {
                                    sensors.push(json!({
                                        "name": label,
                                        "type": "Temperature",
                                        "value": (milli / 100.0).round()
                                            / 10.0,
                                        "hardware": chip,
                                    }));
                                }
                            }
                            if let Ok(raw) = std::fs::read_to_string(
                                dir.join(format!("fan{i}_input"))) {
                                if let Ok(rpm) =
                                    raw.trim().parse::<u64>() {
                                    sensors.push(json!({
                                        "name": format!("fan{i}"),
                                        "type": "Fan",
                                        "value": rpm,
                                        "hardware": chip,
                                    }));
                                }
                            }
                        }
                    }
                }
                json!({ "sensors": sensors })
            }
            "battery" => {
                let mut out = json!({});
                if let Ok(entries) = std::fs::read_dir(
                    "/sys/class/power_supply") {
                    for entry in entries.flatten() {
                        let dir = entry.path();
                        let kind = std::fs::read_to_string(
                            dir.join("type"))
                            .unwrap_or_default();
                        if kind.trim() != "Battery" {
                            continue;
                        }
                        let grab = |f: &str| std::fs::read_to_string(
                            dir.join(f))
                            .map(|s| s.trim().to_string()).ok();
                        out = json!({
                            "percent": grab("capacity")
                                .and_then(|s| s.parse::<u64>().ok()),
                            "status": grab("status"),
                            "charging": grab("status")
                                .map(|s| s == "Charging"),
                            "cycle_count": grab("cycle_count")
                                .and_then(|s| s.parse::<u64>().ok()),
                            "health_pct": match (
                                grab("energy_full")
                                    .and_then(|s| s.parse::<f64>().ok()),
                                grab("energy_full_design")
                                    .and_then(|s| s.parse::<f64>().ok()),
                            ) {
                                (Some(f), Some(d)) if d > 0.0 =>
                                    Some((f / d * 1000.0).round()
                                        / 10.0),
                                _ => None,
                            },
                        });
                        break;
                    }
                }
                out
            }
            _ => json!({}),
        }
    }

    fn hwmon_temp() -> Option<f64> {
        // Prefer coretemp/k10temp package readings.
        let entries = std::fs::read_dir("/sys/class/hwmon").ok()?;
        let mut fallback = None;
        for entry in entries.flatten() {
            let dir = entry.path();
            let chip = std::fs::read_to_string(dir.join("name"))
                .unwrap_or_default();
            if let Ok(raw) =
                std::fs::read_to_string(dir.join("temp1_input")) {
                if let Ok(milli) = raw.trim().parse::<f64>() {
                    let c = (milli / 100.0).round() / 10.0;
                    if chip.contains("coretemp")
                        || chip.contains("k10temp")
                        || chip.contains("zenpower") {
                        return Some(c);
                    }
                    fallback = fallback.or(Some(c));
                }
            }
        }
        fallback
    }
}
