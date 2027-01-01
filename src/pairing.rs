//! Companion phone pairing (v2.0.13).
//!
//! Desktop shows a QR code carrying only a one-time key + LAN
//! address — no secrets. The phone scans it, fetches the pairing
//! payload over the LAN, and decrypts it with that key
//! (AES-256-GCM, AAD "homestead-pair-v1"). The payload carries
//! account metadata + settings only: no passwords, no session
//! tokens. The phone signs in to each account itself, so desktop
//! sessions are never shared or booted. The server serves exactly
//! once, then stops; it also stops after 5 minutes or on cancel.

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Key, Nonce};
use base64::Engine;
use rand::RngCore;
use serde_json::{json, Value};
use std::io::{Read, Write};
use std::net::{TcpListener, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

pub struct PairingSession {
    /// JSON the QR code encodes.
    pub qr_text: String,
    /// Human fallback: host:port + short code.
    pub fallback: String,
    pub status: Arc<Mutex<String>>,
    cancel: Arc<AtomicBool>,
    pub started: Instant,
}

impl PairingSession {
    pub fn cancel(&self) {
        self.cancel.store(true, Ordering::SeqCst);
    }
    pub fn status(&self) -> String {
        self.status.lock().map(|s| s.clone()).unwrap_or_default()
    }
    pub fn done(&self) -> bool {
        let s = self.status();
        s.starts_with("Paired") || s.starts_with("Expired") || s.starts_with("Cancelled")
    }
    /// Plain outcome for the success/failure indicator:
    /// (Some(true) paired, Some(false) failed, None waiting).
    pub fn outcome(&self) -> Option<bool> {
        let s = self.status();
        if s.starts_with("Paired") {
            Some(true)
        } else if s.starts_with("Expired") || s.starts_with("Cancelled")
            || s.contains("stopped unexpectedly") {
            Some(false)
        } else {
            None
        }
    }
}

pub const FIREWALL_RULE: &str = "Homestead Companion";

/// Windows Firewall blocks inbound connections to an app with no
/// rule — silently, as a timeout on the phone. The per-user
/// installer cannot add a rule (that needs admin), and Windows'
/// own allow prompt only appears for some network profiles, so
/// pairing/PC-stats/Find-My-Phone inbound can be dead on LAN and
/// VPN alike while every other LAN service works. Check for our
/// program rule; if missing, ask once via UAC and add it
/// (profile=any so VPN-routed traffic counts too). The listeners
/// themselves already bind 0.0.0.0. Returns a plain status line.
#[cfg(target_os = "windows")]
pub fn ensure_firewall_rule() -> String {
    let run = |args: &[&str]| {
        let mut cmd = std::process::Command::new("netsh");
        cmd.args(args);
        let arg_strings: Vec<String> =
            args.iter().map(|a| a.to_string()).collect();
        crate::output_logged(
            "firewall-netsh", "netsh", &arg_strings, &mut cmd)
    };
    // TCP (LAN HTTP + HS1) and UDP (HS1 punch/mapped)
    // rules, for the GUI and for the SYSTEM service
    // (patched 2027-01-01: the startup status named a
    // stale service rule but this heal only ever re-added
    // the GUI rules, so it could never fix what it found).
    let rule_names = [
        FIREWALL_RULE.to_string(),
        format!("{FIREWALL_RULE} UDP"),
        crate::service::SERVICE_FIREWALL_RULE.to_string(),
        format!("{} UDP", crate::service::SERVICE_FIREWALL_RULE),
    ];
    let shows: Vec<_> = rule_names.iter().map(|name| {
        run(&["advfirewall", "firewall", "show", "rule",
              &format!("name={name}")])
    }).collect();
    let show = &shows[0];
    let present = |out: &std::io::Result<std::process::Output>, name: &str| {
        out.as_ref().map(|o| o.status.success()
            && String::from_utf8_lossy(&o.stdout).contains(name)).unwrap_or(false)
    };
    // Present is not enough: a rule pointing at a previous
    // exe path (moved install / swapped binary) silently
    // drops inbound as a phone-side timeout. The show
    // output must name THIS exe.
    let exe_now = std::env::current_exe()
        .map(|p| p.display().to_string()).unwrap_or_default();
    let program_ok = |out: &std::io::Result<std::process::Output>| {
        out.as_ref().map(|o| {
            String::from_utf8_lossy(&o.stdout)
                .to_lowercase()
                .contains(&exe_now.to_lowercase())
        }).unwrap_or(false)
    };
    if rule_names.iter().zip(&shows).all(|(name, out)| {
        present(out, name) && program_ok(out)
    }) {
        crate::hap::tstat_log("firewall: Homestead Companion + service rules present (TCP+UDP, program path current)");
        return "Windows Firewall already allows Homestead.".to_string();
    }
    if present(show, FIREWALL_RULE) {
        crate::hap::tstat_log(
            "firewall: rule present but program path stale/mismatched — re-adding for current exe");
    }
    let exe = match std::env::current_exe() {
        Ok(p) => p.display().to_string(),
        Err(e) => return format!("Could not find Homestead.exe to allow through the firewall: {e}"),
    };
    crate::hap::tstat_log("firewall: rule missing, requesting admin to add it");
    // Elevated self-helper via ShellExecute runas — no
    // PowerShell wrapper (Defender LOLBin trigger, field
    // 2026-12-28). The helper runs netsh directly.
    crate::hap::tstat_log(
        "spawn firewall-elevate: ShellExecute runas Homestead.exe --add-firewall-rules");
    let result = crate::shell_execute_wait(
        "runas", &exe, "--add-firewall-rules");
    match result {
        Ok(0) => {
            // Verify rather than trust the elevation exit
            // code, with retry: netsh writes from a
            // concurrent service install (field 2027-01-01
            // 01:52 EST) can make a just-added rule read
            // missing/stale for a moment, and a single
            // instant verify reported verified=false for
            // rules that were still settling.
            let mut ok = false;
            let mut detail = String::new();
            for attempt in 0..5 {
                if attempt > 0 {
                    std::thread::sleep(
                        std::time::Duration::from_secs(1));
                }
                let verifies: Vec<_> = rule_names.iter()
                    .map(|name| {
                        run(&["advfirewall", "firewall",
                              "show", "rule",
                              &format!("name={name}")])
                    }).collect();
                detail = rule_names.iter().zip(&verifies)
                    .map(|(name, out)| {
                        let program = out.as_ref().ok()
                            .map(|o| String::from_utf8_lossy(
                                &o.stdout).lines()
                                .find_map(|l| l.split_once(':')
                                    .filter(|(k, _)| k.trim()
                                        .eq_ignore_ascii_case(
                                            "Program"))
                                    .map(|(_, v)| v.trim()
                                        .to_string()))
                                .unwrap_or_else(
                                    || "none".into()))
                            .unwrap_or_else(|| "unreadable".into());
                        format!("{name}:present={} program={program}",
                            present(out, name))
                    }).collect::<Vec<_>>().join("; ");
                ok = rule_names.iter().zip(&verifies)
                    .all(|(name, out)| present(out, name)
                        && program_ok(out));
                if ok { break; }
            }
            crate::hap::tstat_log(&format!(
                "firewall: add rule verified={ok} rules=[{detail}] exe={exe_now}"));
            if ok {
                "Windows Firewall now allows Homestead — pairing should reach this computer.".to_string()
            } else {
                "Firewall rule still not present — the admin prompt may have been declined. Use “Allow through Windows Firewall” and approve it.".to_string()
            }
        }
        Ok(code) => {
            crate::hap::tstat_log(&format!(
                "firewall: elevation helper exited {code}"));
            "Could not add the firewall rule (admin prompt declined?). Pairing will time out until Homestead is allowed inbound.".to_string()
        }
        Err(e) => format!("Could not run the firewall helper: {e}"),
    }
}

/// Elevated half (`--add-firewall-rules`, run as admin via
/// ShellExecute runas): delete + re-add the TCP/UDP rules
/// for this exe with netsh directly. Exit 0 only when both
/// adds succeed.
#[cfg(target_os = "windows")]
pub fn add_firewall_rules_elevated() -> i32 {
    let exe = match std::env::current_exe() {
        Ok(p) => p.display().to_string(),
        Err(_) => return 1,
    };
    let run = |args: &[String]| -> (bool, String) {
        let mut cmd = std::process::Command::new("netsh");
        cmd.args(args);
        crate::hide_console(&mut cmd);
        match cmd.output() {
            Ok(o) => (o.status.success(), format!("{}{}",
                String::from_utf8_lossy(&o.stdout),
                String::from_utf8_lossy(&o.stderr))),
            Err(e) => (false, e.to_string()),
        }
    };
    let s = |v: &str| v.to_string();
    let svc = crate::service::SERVICE_FIREWALL_RULE;
    let rules = [(FIREWALL_RULE.to_string(), "TCP"),
        (format!("{FIREWALL_RULE} UDP"), "UDP"),
        (svc.to_string(), "TCP"),
        (format!("{svc} UDP"), "UDP")];
    // Two passes: delete+add, then verify each rule by
    // re-query naming this exe; a rule that does not
    // verify is re-added once. Exit 0 only when every
    // rule verifies — field 2027-01-01 01:52 EST exited
    // 0 with rules reading program=none.
    for pass in 0..2 {
        for (name, _) in &rules {
            let _ = run(&[s("advfirewall"), s("firewall"),
                s("delete"), s("rule"), format!("name={name}")]);
        }
        let mut adds_ok = true;
        for (name, proto) in &rules {
            let (ok, out) = run(&[s("advfirewall"),
                s("firewall"), s("add"), s("rule"),
                format!("name={name}"), s("dir=in"),
                s("action=allow"), format!("program={exe}"),
                s("profile=any"), format!("protocol={proto}"),
                s("enable=yes")]);
            crate::hap::tstat_log(&format!(
                "firewall-elevated: add {name} {proto} pass={pass} ok={ok} {}",
                out.trim().chars().take(160).collect::<String>()));
            adds_ok &= ok;
        }
        let mut verified = adds_ok;
        for (name, _) in &rules {
            let (ok, out) = run(&[s("advfirewall"),
                s("firewall"), s("show"), s("rule"),
                format!("name={name}")]);
            let program_ok = ok && out.to_lowercase()
                .contains(&exe.to_lowercase());
            crate::hap::tstat_log(&format!(
                "firewall-elevated: verify {name} pass={pass} program_ok={program_ok}"));
            verified &= program_ok;
        }
        if verified { return 0; }
    }
    1
}

#[cfg(not(target_os = "windows"))]
pub fn add_firewall_rules_elevated() -> i32 { 2 }

/// Query-only firewall status for startup diagnostics:
/// never prompts. A missing/stale rule is the classic
/// LAN-timeout-with-healthy-desktop cause, so the log must
/// name it at startup, not only during pairing.
#[cfg(target_os = "windows")]
pub fn firewall_rule_status() -> String {
    let show = |name: &str| {
        let mut cmd = std::process::Command::new("netsh");
        cmd.args(["advfirewall", "firewall", "show", "rule",
                  &format!("name={name}")]);
        crate::hide_console(&mut cmd);
        cmd.output().ok()
            .filter(|o| o.status.success())
            .map(|o| String::from_utf8_lossy(&o.stdout)
                .into_owned())
    };
    let exe = std::env::current_exe()
        .map(|p| p.display().to_string().to_lowercase())
        .unwrap_or_default();
    let program_of = |out: &str| out.lines()
        .find_map(|l| l.split_once(':')
            .filter(|(k, _)| k.trim().eq_ignore_ascii_case("Program"))
            .map(|(_, v)| v.trim().to_string()))
        .unwrap_or_else(|| "none".into());
    let check = |name: &str| match show(name) {
        None => "missing".to_string(),
        Some(out) if out.to_lowercase().contains(&exe) =>
            format!("ok(program={})", program_of(&out)),
        Some(out) => format!(
            "stale-program-path(program={})", program_of(&out)),
    };
    format!("tcp={} udp={} service_tcp={} exe={}",
        check(FIREWALL_RULE),
        check(&format!("{FIREWALL_RULE} UDP")),
        check("Homestead Companion Service"),
        std::env::current_exe()
            .map(|p| p.display().to_string())
            .unwrap_or_else(|_| "unknown".into()))
}
/// Startup firewall-heal decision (pure, unit-tested).
///
/// Patched 2027-01-01. Before: any stale/missing rule
/// inside the 24 h attempt cooldown was suppressed —
/// including `program=none` (rule present, pointing at
/// nothing) after the 2026-12-31 update failure, so the
/// server stayed LAN-unreachable with a healthy-looking
/// desktop. Now missing rules and program=none bypass
/// the cooldown (there is no working rule to fall back
/// on); the cooldown only bounds re-prompting for a
/// present-but-stale rule after a declined UAC.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum FirewallHeal {
    None,
    Heal,
    Cooldown,
}

pub fn firewall_heal_decision(
    status: &str, secs_since_attempt: u64,
) -> FirewallHeal {
    if status.contains("missing")
        || status.contains("program=none")
    {
        return FirewallHeal::Heal;
    }
    if status.contains("stale") {
        if secs_since_attempt < 86_400 {
            return FirewallHeal::Cooldown;
        }
        return FirewallHeal::Heal;
    }
    FirewallHeal::None
}

/// Startup heal: a stale/missing rule silently drops LAN
/// inbound (phone timeout, desktop healthy — field
/// 2026-12-28 22:29 tcp=stale-program-path udp=missing).
/// Detect at startup and re-add; see firewall_heal_decision
/// for when the 24 h declined-prompt cooldown applies.
#[cfg(target_os = "windows")]
pub fn heal_firewall_at_startup() {
    // Exe-missing/quarantine-suspected: Defender removing
    // the exe or shortcut reads as "app uninstalled
    // itself" (Launching Reality, field 2026-12-28).
    match std::env::current_exe() {
        Ok(exe) if exe.exists() => crate::hap::tstat_log(
            &format!("startup: exe present {}", exe.display())),
        Ok(exe) => {
            crate::hap::tstat_log(&format!(
                "startup: EXE MISSING {} — quarantine/removal suspected, check Windows Security Protection history",
                exe.display()));
            let _ = crate::crash::export_diagnostics(
                "exe-missing", true);
        }
        Err(e) => {
            crate::hap::tstat_log(&format!(
                "startup: current exe unknown ({e}) — quarantine/removal suspected"));
            let _ = crate::crash::export_diagnostics(
                "exe-missing", true);
        }
    }
    let status = firewall_rule_status();
    crate::hap::tstat_log(&format!("firewall: startup status {status}"));
    let marker = crate::config_dir().join("firewall-heal-attempt.txt");
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs()).unwrap_or(0);
    let last: u64 = std::fs::read_to_string(&marker).ok()
        .and_then(|t| t.trim().parse().ok()).unwrap_or(0);
    let decision = firewall_heal_decision(
        &status, now.saturating_sub(last));
    crate::hap::tstat_log(&format!(
        "firewall: startup heal decision={decision:?} secs_since_attempt={}",
        now.saturating_sub(last)));
    match decision {
        FirewallHeal::None => return,
        FirewallHeal::Cooldown => {
            crate::hap::tstat_log(
                "firewall: present-but-stale rule, heal attempted within 24h — not prompting again");
            return;
        }
        FirewallHeal::Heal => {}
    }
    let _ = std::fs::create_dir_all(crate::config_dir());
    let _ = std::fs::write(&marker, now.to_string());
    std::thread::spawn(|| {
        let msg = ensure_firewall_rule();
        // Verify after heal, by re-query, not by trusting
        // the elevation result alone.
        let after = firewall_rule_status();
        crate::hap::tstat_log(&format!(
            "firewall: startup heal: {msg} verified_status {after}"));
    });
}
#[cfg(not(target_os = "windows"))]
pub fn heal_firewall_at_startup() {}

/// Parse socketfilterfw output into a short status (pure).
/// macOS Application Firewall silently drops inbound to a
/// blocked/unsigned app — the awake-but-LAN-unreachable
/// shape — so the startup log must name it on Mac too,
/// not "n/a" (2026-12-30).
pub fn parse_mac_firewall(global: &str, stealth: &str,
                          app: &str) -> String {
    let pick = |text: &str, words: &[&str]| -> String {
        let lower = text.to_lowercase();
        for w in words {
            if lower.contains(w) { return (*w).to_string(); }
        }
        "unknown".into()
    };
    format!("macos global={} stealth={} app={}",
        pick(global, &["enabled", "disabled"]),
        pick(stealth, &["enabled", "disabled"]),
        pick(app, &["blocked", "permitted", "allowed"]))
}

#[cfg(target_os = "macos")]
pub fn firewall_rule_status() -> String {
    let run = |args: &[&str]| -> String {
        let mut cmd = std::process::Command::new(
            "/usr/libexec/ApplicationFirewall/socketfilterfw");
        cmd.args(args);
        crate::output_logged(
            "firewall-mac", "socketfilterfw",
            &args.iter().map(|a| a.to_string()).collect::<Vec<_>>(),
            &mut cmd)
            .map(|o| String::from_utf8_lossy(&o.stdout).into_owned())
            .unwrap_or_default()
    };
    let exe = std::env::current_exe()
        .map(|p| p.display().to_string()).unwrap_or_default();
    // App bundle path is what the firewall keys on; the
    // executable inside it is accepted too. Try exe first.
    parse_mac_firewall(
        &run(&["--getglobalstate"]),
        &run(&["--getstealthmode"]),
        &run(&["--getappblocked", &exe]))
}

#[cfg(not(any(target_os = "windows", target_os = "macos")))]
pub fn firewall_rule_status() -> String {
    "n/a (not Windows/macOS)".to_string()
}

#[cfg(not(target_os = "windows"))]
pub fn ensure_firewall_rule() -> String {
    "No Windows Firewall on this platform.".to_string()
}

fn b64(raw: &[u8]) -> String {
    base64::engine::general_purpose::STANDARD.encode(raw)
}

/// LAN IP via the UDP-connect trick (no packets sent).
fn lan_ip() -> Option<String> {
    let sock = UdpSocket::bind("0.0.0.0:0").ok()?;
    sock.connect("8.8.8.8:80").ok()?;
    Some(sock.local_addr().ok()?.ip().to_string())
}

/// Start a one-shot pairing server serving `payload` (JSON) encrypted
/// under a fresh one-time key.
pub fn start_pairing(payload: Value) -> Result<PairingSession, String> {
    let host = lan_ip().ok_or("Could not find this computer's LAN address. Connect to Wi-Fi/Ethernet and try again.")?;
    let listener = TcpListener::bind("0.0.0.0:0")
        .map_err(|e| format!("Could not start the pairing server: {e}"))?;
    listener
        .set_nonblocking(true)
        .map_err(|e| format!("Could not start the pairing server: {e}"))?;
    let port = listener
        .local_addr()
        .map_err(|e| format!("Could not start the pairing server: {e}"))?
        .port();
    crate::hap::tstat_log(&format!(
        "pair: listening on 0.0.0.0:{port}, advertising {host}:{port}"
    ));
    // Inbound is firewall-blocked without a program rule; check
    // (and prompt once) off-thread so the QR shows immediately.
    #[cfg(all(target_os = "windows", not(test)))]
    std::thread::spawn(|| {
        let _ = ensure_firewall_rule();
    });

    let mut key = [0u8; 32];
    rand::thread_rng().fill_bytes(&mut key);
    let mut nonce = [0u8; 12];
    rand::thread_rng().fill_bytes(&mut nonce);
    let cipher = Aes256Gcm::new(Key::<Aes256Gcm>::from_slice(&key));
    let ciphertext = cipher
        .encrypt(
            Nonce::from_slice(&nonce),
            Payload {
                msg: payload.to_string().as_bytes(),
                aad: b"homestead-pair-v1",
            },
        )
        .map_err(|_| "Could not encrypt the pairing payload.".to_string())?;
    let body = json!({
        "v": 1,
        "nonce": b64(&nonce),
        "ciphertext": b64(&ciphertext),
    })
    .to_string();

    // Compact QR text (~70 chars vs ~130 for JSON): far fewer QR
    // modules, so the code scans reliably off a monitor. Key is
    // base64url without padding. The app still accepts the old
    // JSON form.
    let key_url = base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(key);
    let qr_text = format!("hsp1:{host}:{port}:{key_url}");
    let fallback = format!("{host}:{port}");

    let status = Arc::new(Mutex::new(
        "Waiting for the phone to scan… (same Wi-Fi network)".to_string(),
    ));
    let cancel = Arc::new(AtomicBool::new(false));
    {
        let status = status.clone();
        let cancel = cancel.clone();
        std::thread::spawn(move || {
            // Session outcome + duration land in the log
            // (status text alone never reached a copied log,
            // so expired/cancelled pairings were invisible).
            let session_started = Instant::now();
            let mut stray_requests: u64 = 0;
            let deadline = Instant::now() + Duration::from_secs(300);
            loop {
                if cancel.load(Ordering::SeqCst) {
                    crate::hap::tstat_log(&format!(
                        "pair: session cancelled after {}s ({} stray request(s))",
                        session_started.elapsed().as_secs(), stray_requests));
                    if let Ok(mut s) = status.lock() {
                        *s = "Cancelled — pairing was stopped here, so the code no longer works. Start pairing again when ready.".to_string();
                    }
                    return;
                }
                if Instant::now() > deadline {
                    crate::hap::tstat_log(&format!(
                        "pair: session expired after {}s with no scan ({} stray request(s))",
                        session_started.elapsed().as_secs(), stray_requests));
                    if let Ok(mut s) = status.lock() {
                        *s = "Expired — the code only lasts 5 minutes. Start pairing again for a fresh code, then scan it right away.".to_string();
                    }
                    return;
                }
                match listener.accept() {
                    Ok((mut stream, peer)) => {
                        crate::hap::tstat_log(&format!("pair: connection from {peer}"));
                        let _ = stream.set_nonblocking(false);
                        let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
                        let mut buf = [0u8; 2048];
                        let n = stream.read(&mut buf).unwrap_or(0);
                        let req = String::from_utf8_lossy(&buf[..n]);
                        crate::hap::tstat_log(&format!("pair: request {}", req.lines().next().unwrap_or("")));
                        if req.starts_with("GET /pair") {
                            let resp = format!(
                                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                                body.len(),
                                body
                            );
                            let _ = stream.write_all(resp.as_bytes());
                            let _ = stream.flush();
                            crate::hap::tstat_log(&format!(
                                "pair: paired after {}s ({} stray request(s) first)",
                                session_started.elapsed().as_secs(), stray_requests));
                            if let Ok(mut s) = status.lock() {
                                *s = "Paired ✓ — settings, Wake-on-LAN machine, PC stats and Find My Phone sent to the phone. Sign in to each account there.".to_string();
                            }
                            return; // one-shot: key dies here
                        } else {
                            stray_requests += 1;
                            let _ = stream.write_all(
                                b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                            );
                        }
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        std::thread::sleep(Duration::from_millis(150));
                    }
                    Err(e) => {
                        crate::hap::tstat_log(&format!(
                            "pair: session failed after {}s: {e}",
                            session_started.elapsed().as_secs()));
                        if let Ok(mut s) = status.lock() {
                            *s = "Failed — the pairing server stopped unexpectedly (network change?). Check Wi-Fi/Ethernet, then start pairing again.".to_string();
                        }
                        return;
                    }
                }
            }
        });
    }

    Ok(PairingSession {
        qr_text,
        fallback,
        status,
        cancel,
        started: Instant::now(),
    })
}

/// QR module matrix (true = dark) with a 2-module quiet zone, for
/// painter rendering in egui.
pub fn qr_matrix(text: &str) -> Option<Vec<Vec<bool>>> {
    let code = qrcode::QrCode::new(text.as_bytes()).ok()?;
    let width = code.width();
    let colors = code.to_colors();
    let quiet = 4usize; // full quiet zone helps phone scanners
    let size = width + quiet * 2;
    let mut out = vec![vec![false; size]; size];
    for y in 0..width {
        for x in 0..width {
            out[y + quiet][x + quiet] = colors[y * width + x] == qrcode::Color::Dark;
        }
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn firewall_heal_bypasses_cooldown_when_no_working_rule() {
        use super::{firewall_heal_decision, FirewallHeal as H};
        // Field 2027-01-01: program=none inside the 24h
        // cooldown was suppressed and the server stayed
        // unreachable. Missing/program=none always heal.
        assert_eq!(firewall_heal_decision(
            "tcp=stale-program-path(program=none) udp=ok", 60),
            H::Heal);
        assert_eq!(firewall_heal_decision(
            "tcp=missing udp=missing", 60), H::Heal);
        // Present-but-stale: cooldown bounds re-prompting.
        assert_eq!(firewall_heal_decision(
            "tcp=stale-program-path(program=C:\\old\\Homestead.exe)",
            60), H::Cooldown);
        assert_eq!(firewall_heal_decision(
            "tcp=stale-program-path(program=C:\\old\\Homestead.exe)",
            86_400), H::Heal);
        // All ok: nothing.
        assert_eq!(firewall_heal_decision(
            "tcp=ok(program=C:\\x\\Homestead.exe) udp=ok", 0),
            H::None);
    }

    #[test]
    fn mac_firewall_parse() {
        assert_eq!(
            parse_mac_firewall(
                "Firewall is enabled. (State = 1)",
                "Stealth mode disabled",
                "/Applications/Homestead.app is permitted."),
            "macos global=enabled stealth=disabled app=permitted");
        assert_eq!(
            parse_mac_firewall("Firewall is disabled.",
                "Stealth mode enabled", "is blocked."),
            "macos global=disabled stealth=enabled app=blocked");
        assert_eq!(parse_mac_firewall("", "", ""),
            "macos global=unknown stealth=unknown app=unknown");
    }

    #[test]
    fn qr_matrix_has_quiet_zone() {
        let m = qr_matrix("{\"v\":1}").expect("qr");
        assert!(m.len() > 20);
        assert!(m[0].iter().all(|c| !c));
        assert!(m.iter().any(|row| row.iter().any(|c| *c)));
    }

    #[test]
    fn pairing_payload_round_trips_through_server() {
        // Bind may fail in sandboxes without LAN; skip then.
        let Ok(session) = start_pairing(json!({"hello": "phone"})) else {
            return;
        };
        let parts: Vec<&str> = session.qr_text.split(':').collect();
        assert_eq!(parts[0], "hsp1");
        let host = parts[1];
        let port: u64 = parts[2].parse().unwrap();
        let key = base64::engine::general_purpose::URL_SAFE_NO_PAD
            .decode(parts[3])
            .unwrap();
        let _ = host;
        let mut stream = std::net::TcpStream::connect(("127.0.0.1", port as u16)).unwrap();
        stream.write_all(b"GET /pair HTTP/1.1\r\nHost: x\r\n\r\n").unwrap();
        let mut resp = String::new();
        stream.read_to_string(&mut resp).unwrap();
        let body: Value =
            serde_json::from_str(resp.split("\r\n\r\n").nth(1).unwrap()).unwrap();
        let nonce = base64::engine::general_purpose::STANDARD
            .decode(body["nonce"].as_str().unwrap())
            .unwrap();
        let ct = base64::engine::general_purpose::STANDARD
            .decode(body["ciphertext"].as_str().unwrap())
            .unwrap();
        let cipher = Aes256Gcm::new(Key::<Aes256Gcm>::from_slice(&key));
        let plain = cipher
            .decrypt(
                Nonce::from_slice(&nonce),
                Payload { msg: &ct, aad: b"homestead-pair-v1" },
            )
            .unwrap();
        assert_eq!(String::from_utf8(plain).unwrap(), "{\"hello\":\"phone\"}");
        assert!(session.status().starts_with("Paired"));
    }
}
