//! CPU package watts on Windows via the PawnIO driver (v2.5.0).
//!
//! Windows has no driverless CPU package-power API: the number
//! lives in a model-specific register (Intel RAPL
//! MSR_PKG_ENERGY_STATUS, AMD MSRC001_029B) that only ring 0 can
//! read. PawnIO is the signed, HVCI/Memory-Integrity-compatible
//! driver LibreHardwareMonitor, FanControl and OpenRGB moved to
//! after WinRing0 was blocklisted. The restricted edition only
//! runs cryptographically signed modules; our installer bundles
//! the official unmodified PawnIO_setup.exe (GPL-2.0, source at
//! github.com/namazso/PawnIO) and installs it with one admin
//! prompt if absent. The two signed modules embedded below
//! (PawnIO.Modules 0.2.11, LGPL-2.1, see assets/pawnio/COPYING)
//! expose `ioctl_read_msr`; we only ever read the energy-unit,
//! package-energy, and Intel thermal-status MSRs (package
//! 0x1B1 / core 0x19C / TjMax 0x1A2) — measured numbers, never
//! estimates. Temp/throttling are NOT gated on the energy
//! MSRs reading: a CPU with a working DTS but no readable
//! RAPL (field 2026-12-30, Intel N100 server) still reports
//! temp + throttling, watts alone hide. If the driver or
//! module is unavailable the gauge hides and the log says why.

use std::time::Instant;
use windows_sys::Win32::Foundation::{CloseHandle, GetLastError, GENERIC_READ, GENERIC_WRITE, HANDLE};
use windows_sys::Win32::Storage::FileSystem::{
    CreateFileW, FILE_ATTRIBUTE_NORMAL, FILE_SHARE_READ, FILE_SHARE_WRITE, OPEN_EXISTING,
};
use windows_sys::Win32::System::IO::DeviceIoControl;

const DEVICE_TYPE: u32 = 41394 << 16;
const IOCTL_LOAD_BINARY: u32 = DEVICE_TYPE | (0x821 << 2);
const IOCTL_EXECUTE_FN: u32 = DEVICE_TYPE | (0x841 << 2);
const FN_NAME_LENGTH: usize = 32;

const INTEL_MODULE: &[u8] = include_bytes!("../assets/pawnio/IntelMSR.bin");
const AMD_MODULE: &[u8] = include_bytes!("../assets/pawnio/AMDFamily17.bin");

#[derive(Clone, Copy, PartialEq)]
enum Vendor {
    Intel,
    Amd,
}

impl Vendor {
    fn detect() -> Option<Vendor> {
        // CPUID leaf 0 vendor string in EBX, EDX, ECX order.
        #[cfg(target_arch = "x86_64")]
        {
            let r = unsafe { std::arch::x86_64::__cpuid(0) };
            let mut s = [0u8; 12];
            s[0..4].copy_from_slice(&r.ebx.to_le_bytes());
            s[4..8].copy_from_slice(&r.edx.to_le_bytes());
            s[8..12].copy_from_slice(&r.ecx.to_le_bytes());
            return match &s {
                b"GenuineIntel" => Some(Vendor::Intel),
                b"AuthenticAMD" => Some(Vendor::Amd),
                _ => None,
            };
        }
        #[cfg(not(target_arch = "x86_64"))]
        None
    }

    fn module(self) -> &'static [u8] {
        match self {
            Vendor::Intel => INTEL_MODULE,
            Vendor::Amd => AMD_MODULE,
        }
    }

    /// (energy-unit MSR, package-energy MSR).
    fn msrs(self) -> (u32, u32) {
        match self {
            // MSR_RAPL_POWER_UNIT, MSR_PKG_ENERGY_STATUS.
            Vendor::Intel => (0x606, 0x611),
            // MSRC001_0299, MSRC001_029B (Zen family 17h+).
            Vendor::Amd => (0xC001_0299, 0xC001_029B),
        }
    }

    fn source(self) -> &'static str {
        match self {
            Vendor::Intel => "cpu intel rapl msr measured (pawnio)",
            Vendor::Amd => "cpu amd package-energy msr measured (pawnio)",
        }
    }
}

/// Joules per energy-counter increment from the unit MSR:
/// ESU in bits 12:8, unit = 2^-ESU joules (both vendors; AMD's
/// default ESU 16 gives the documented 15.3 µJ increment).
pub fn energy_unit_joules(unit_msr: u64) -> f64 {
    let esu = ((unit_msr >> 8) & 0x1F) as i32;
    2f64.powi(-esu)
}

/// Watts from two 32-bit energy-counter reads (wraps at 2^32).
pub fn watts_from_delta(prev: u32, now: u32, unit_joules: f64, dt_secs: f64) -> Option<f64> {
    if dt_secs < 0.5 || !unit_joules.is_finite() || unit_joules <= 0.0 {
        return None;
    }
    let delta = now.wrapping_sub(prev) as f64;
    let watts = delta * unit_joules / dt_secs;
    // A package drawing over 2 kW is a broken counter, not a PC.
    (watts.is_finite() && (0.0..=2000.0).contains(&watts)).then_some(watts)
}

pub struct MsrEnergy {
    handle: HANDLE,
    vendor: Vendor,
    unit_joules: f64,
    /// Energy MSRs read at open. False = temp/throttling
    /// only; the handle stays open for DTS/SMN reads.
    rapl_available: bool,
    prev: Option<(u32, Instant)>,
    last_watts: Option<f64>,
}

impl Drop for MsrEnergy {
    fn drop(&mut self) {
        unsafe { CloseHandle(self.handle) };
    }
}

/// Open-failure log throttle (2026-12-28): the sampler
/// retries a failed open every 60 s; log the failure kind
/// on transition plus a 10-minute heartbeat, not per retry.
fn log_open_failure(kind: &str, detail: String) {
    use std::sync::Mutex;
    static STATE: Mutex<Option<(String, i64)>> = Mutex::new(None);
    let now = crate::outside::now_secs() as i64;
    let due = match STATE.lock() {
        Ok(mut state) => {
            let due = match state.as_ref() {
                None => true,
                Some((prev, at)) => prev != kind
                    || now.saturating_sub(*at) >= 600,
            };
            if due { *state = Some((kind.to_string(), now)); }
            due
        }
        Err(_) => false,
    };
    if due { crate::hap::tstat_log(&detail); }
}

impl MsrEnergy {
    /// Open the PawnIO device, load the vendor's signed module,
    /// and read the energy unit. None (with a log line) when the
    /// driver is not installed or the CPU has no such counter.
    pub fn open() -> Option<MsrEnergy> {
        let Some(vendor) = Vendor::detect() else {
            log_open_failure("unknown-vendor",
                "wattage: PawnIO open skipped (unknown CPU vendor); cpu temp/watts hidden in this process".into());
            return None;
        };
        let path: Vec<u16> = "\\\\?\\GLOBALROOT\\Device\\PawnIO\0"
            .encode_utf16()
            .collect();
        let handle = unsafe {
            CreateFileW(
                path.as_ptr(),
                GENERIC_READ | GENERIC_WRITE,
                FILE_SHARE_READ | FILE_SHARE_WRITE,
                std::ptr::null(),
                OPEN_EXISTING,
                FILE_ATTRIBUTE_NORMAL,
                std::ptr::null_mut(),
            )
        };
        if handle.is_null() || handle == windows_sys::Win32::Foundation::INVALID_HANDLE_VALUE {
            let err = unsafe { GetLastError() };
            log_open_failure(&format!("open-{err}"), format!(
                "wattage: PawnIO open failed (win32 error {err}{}); cpu temp/watts hidden in this process",
                match err {
                    5 => " access denied — unelevated process; the SYSTEM service owns PawnIO",
                    2 => " device not found — driver not installed/declined",
                    _ => "",
                }));
            return None;
        }
        let module = vendor.module();
        let mut returned = 0u32;
        let ok = unsafe {
            DeviceIoControl(
                handle,
                IOCTL_LOAD_BINARY,
                module.as_ptr() as *const _,
                module.len() as u32,
                std::ptr::null_mut(),
                0,
                &mut returned,
                std::ptr::null_mut(),
            )
        };
        if ok == 0 {
            let err = unsafe { GetLastError() };
            log_open_failure(&format!("module-{err}"), format!(
                "wattage: PawnIO signed module failed to load (win32 error {err}); cpu watts hidden"));
            unsafe { CloseHandle(handle) };
            return None;
        }
        let mut msr = MsrEnergy {
            handle,
            vendor,
            unit_joules: 0.0,
            rapl_available: false,
            prev: None,
            last_watts: None,
        };
        let (unit_msr, energy_msr) = vendor.msrs();
        let (unit, unit_err) = msr.read_msr_err(unit_msr);
        let (energy, energy_err) = msr.read_msr_err(energy_msr);
        // Decoupled (2026-12-30): energy-MSR failure hides
        // watts only. Returning None here used to take CPU
        // temp/throttling down with it, so a DTS-capable CPU
        // without readable RAPL reported null temp forever
        // while HWiNFO showed 82-83 C + throttling.
        match (unit, energy) {
            (Some(u), Some(_)) => {
                msr.unit_joules = energy_unit_joules(u);
                msr.rapl_available = true;
                crate::hap::tstat_log(&format!(
                    "wattage: PawnIO driver open, {} module loaded, package-energy MSR readable",
                    match vendor {
                        Vendor::Intel => "IntelMSR",
                        Vendor::Amd => "AMDFamily17",
                    }
                ));
            }
            _ => {
                log_open_failure("msr-unreadable", format!(
                    "wattage: PawnIO open but package-energy MSR unreadable on this CPU (unit_msr={unit_msr:#x} ok={} win32_error={unit_err}, energy_msr={energy_msr:#x} ok={} win32_error={energy_err}); cpu watts hidden, cpu temp/throttling still read via PawnIO",
                    unit.is_some(), energy.is_some()));
            }
        }
        Some(msr)
    }

    fn read_msr(&self, index: u32) -> Option<u64> {
        self.execute("ioctl_read_msr", index as i64)
    }

    fn read_msr_err(&self, index: u32) -> (Option<u64>, u32) {
        self.execute_err("ioctl_read_msr", index as i64)
    }

    fn execute(&self, name: &str, arg: i64) -> Option<u64> {
        self.execute_err(name, arg).0
    }

    /// Execute a signed-module function; on failure also
    /// return the Win32 error so temp/watts reasons can
    /// name it instead of a bare "unreadable".
    fn execute_err(&self, name: &str, arg: i64) -> (Option<u64>, u32) {
        let mut input = [0u8; FN_NAME_LENGTH + 8];
        input[..name.len()].copy_from_slice(name.as_bytes());
        input[FN_NAME_LENGTH..].copy_from_slice(&arg.to_le_bytes());
        let mut output = [0u8; 8];
        let mut returned = 0u32;
        let ok = unsafe {
            DeviceIoControl(
                self.handle,
                IOCTL_EXECUTE_FN,
                input.as_ptr() as *const _,
                input.len() as u32,
                output.as_mut_ptr() as *mut _,
                output.len() as u32,
                &mut returned,
                std::ptr::null_mut(),
            )
        };
        if ok != 0 && returned >= 8 {
            (Some(u64::from_le_bytes(output)), 0)
        } else {
            (None, unsafe { GetLastError() })
        }
    }

    pub fn rapl_available(&self) -> bool {
        self.rapl_available
    }

    /// CPU temperature + thermal throttling (patched
    /// 2026-12-28 temp, 2026-12-30 throttling): Intel
    /// package DTS (MSR 0x1B1) and core DTS (0x19C), TjMax
    /// 0x1A2, status/log bits from both thermal registers;
    /// AMD Zen Tctl via SMN THM_TCON_CUR_TMP through the
    /// signed module's ioctl_read_smn (no throttling bits
    /// claimed there). Unknown stays unknown — a failed
    /// read names its Win32 error, value never fabricated,
    /// and "no sensor" is never claimed from a failed read.
    pub fn cpu_thermal(&self) -> crate::stats::CpuThermal {
        use crate::stats::CpuThermal;
        match self.vendor {
            Vendor::Intel => {
                let (tjmax, tj_err) = self.read_msr_err(0x1A2);
                let (pkg, pkg_err) = self.read_msr_err(0x1B1);
                let (core, core_err) = self.read_msr_err(0x19C);
                let mut t = crate::stats::intel_thermal(
                    tjmax, pkg, core);
                t.diag = format!("{} msr_win32_err \
                    tjmax={tj_err} pkg={pkg_err} core={core_err} \
                    rapl_available={}", t.diag,
                    self.rapl_available);
                if t.temp_c.is_none() {
                    t.source = format!(
                        "intel dts msr unreadable/implausible (pawnio tjmax_ok={} win32_error={tj_err}, package_ok={} win32_error={pkg_err}, core_ok={} win32_error={core_err})",
                        tjmax.is_some(), pkg.is_some(),
                        core.is_some());
                }
                t
            }
            Vendor::Amd => {
                match self.execute_err("ioctl_read_smn", 0x0005_9800) {
                    (Some(raw), _) if raw != 0 => {
                        match crate::stats::amd_tctl_c(raw) {
                            Some(t) => {
                                let mut th = CpuThermal::simple(
                                    Some(t),
                                    "amd zen tctl smn (pawnio)".into());
                                th.diag = format!(
                                    "smn=0x59800:ok rapl_available={}",
                                    self.rapl_available);
                                th
                            }
                            None => CpuThermal::simple(None,
                                format!(
                                "amd tctl implausible (smn={raw:#x})")),
                        }
                    }
                    (Some(_), _) => CpuThermal::simple(None,
                        "amd tctl smn read zero (pawnio)".into()),
                    (None, err) => CpuThermal::simple(None,
                        format!(
                        "amd tctl smn unreadable (pawnio win32_error={err})")),
                }
            }
        }
    }

    pub fn sample(&mut self) -> (Option<f64>, &'static str) {
        if !self.rapl_available {
            return (None,
                "cpu rapl/package-energy msr unavailable (pawnio temp only)");
        }
        let (_, energy_msr) = self.vendor.msrs();
        let Some(raw) = self.read_msr(energy_msr) else {
            return (None, "cpu sensor unavailable");
        };
        let counter = raw as u32;
        let now = Instant::now();
        if let Some((prev, prev_at)) = self.prev {
            let dt = now.duration_since(prev_at).as_secs_f64();
            if dt < 0.5 {
                return (self.last_watts, self.vendor.source());
            }
            self.prev = Some((counter, now));
            if let Some(w) = watts_from_delta(prev, counter, self.unit_joules, dt) {
                self.last_watts = Some(w);
            }
            (self.last_watts, self.vendor.source())
        } else {
            self.prev = Some((counter, now));
            (None, self.vendor.source())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn energy_unit_and_watts_math() {
        // AMD default ESU 16 -> 15.258 µJ; Intel ESU 14 -> 61 µJ.
        assert!((energy_unit_joules(16 << 8) - 1.525_878_9e-5).abs() < 1e-12);
        assert!((energy_unit_joules(14 << 8) - 6.103_515_6e-5).abs() < 1e-12);
        // 1,000,000 increments at 15.258 µJ over 1 s = 15.258 W.
        let w = watts_from_delta(0, 1_000_000, energy_unit_joules(16 << 8), 1.0).unwrap();
        assert!((w - 15.258_789).abs() < 1e-4);
        // Counter wrap: prev near 2^32.
        let w = watts_from_delta(u32::MAX - 499_999, 500_000, energy_unit_joules(16 << 8), 1.0)
            .unwrap();
        assert!((w - 15.258_789).abs() < 1e-4);
        // Too-short interval and absurd power are rejected.
        assert!(watts_from_delta(0, 10, 1e-5, 0.1).is_none());
        assert!(watts_from_delta(0, u32::MAX, 1.0, 1.0).is_none());
    }
}
