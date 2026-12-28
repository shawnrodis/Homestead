//! Extra smart-home brands (v2.0.15) — Hue, Kasa, Wemo, ecobee.
//!
//! * Untested: Shawn does not own this hardware, so these paths are
//! written against each vendor's documented/local protocol and unit
//! tested where possible, but not verified on real devices. The UI
//! says so with an asterisk. Nest/Ring are intentionally absent:
//! both need a developer project / unofficial credentials that a
//! shipped app cannot honestly bundle.

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::io::{Read, Write};
use std::net::{TcpStream, UdpSocket};
use std::time::Duration;

#[derive(Clone, Default, Serialize, Deserialize)]
pub struct BrandsCfg {
    #[serde(default)]
    pub hue_host: String,
    #[serde(default)]
    pub hue_username: String,
    #[serde(default)]
    pub wemo_hosts: Vec<String>,
    #[serde(default)]
    pub ecobee_api_key: String,
    #[serde(default)]
    pub ecobee_refresh_token: String,
}

#[derive(Clone, Debug)]
pub struct BrandDevice {
    pub brand: String, // "Hue" | "Kasa" | "Wemo" | "ecobee"
    pub id: String,    // light id / host / thermostat id
    pub host: String,  // bridge/device host when relevant
    pub name: String,
    pub on: Option<bool>,
    pub detail: String,
}

fn http() -> Result<reqwest::blocking::Client, String> {
    reqwest::blocking::Client::builder()
        .timeout(Duration::from_secs(8))
        .build()
        .map_err(|e| e.to_string())
}

/// Diagnostic log for brand/API issues: brands.log beside
/// config.json. Brand + operation + outcome only — never keys,
/// tokens, usernames, or PINs. Rotates at 256 KB.
pub fn log_path() -> Option<std::path::PathBuf> {
    let base = if cfg!(target_os = "windows") {
        std::env::var_os("APPDATA").map(std::path::PathBuf::from)
    } else if cfg!(target_os = "macos") {
        std::env::var_os("HOME").map(|h| std::path::PathBuf::from(h).join("Library/Application Support"))
    } else {
        std::env::var_os("HOME").map(|h| std::path::PathBuf::from(h).join(".config"))
    }?;
    Some(base.join("Homestead").join("brands.log"))
}
pub fn log_text() -> String {
    // Tail only, re-sanitized on read: older builds wrote
    // lines before the sanitizer covered addresses/hostnames.
    let text = log_path()
        .and_then(|p| std::fs::read_to_string(p).ok())
        .unwrap_or_default();
    let lines: Vec<&str> = text.lines().collect();
    let start = lines.len().saturating_sub(300);
    lines[start..].iter()
        .map(|l| crate::hap::sanitize_log_line(l))
        .collect::<Vec<_>>().join("\n")
}
pub fn diag(brand: &str, op: &str, result: &str) {
    if !crate::hap::DIAG_ENABLED.load(std::sync::atomic::Ordering::Relaxed) { return; }
    let base = if cfg!(target_os = "windows") {
        std::env::var_os("APPDATA").map(std::path::PathBuf::from)
    } else if cfg!(target_os = "macos") {
        std::env::var_os("HOME").map(|h| std::path::PathBuf::from(h).join("Library/Application Support"))
    } else {
        std::env::var_os("HOME").map(|h| std::path::PathBuf::from(h).join(".config"))
    };
    let Some(base) = base else { return };
    let dir = base.join("Homestead");
    let _ = std::fs::create_dir_all(&dir);
    let path = dir.join("brands.log");
    if std::fs::metadata(&path).map(|m| m.len() > 256_000).unwrap_or(false) {
        let _ = std::fs::rename(&path, dir.join("brands.log.old"));
    }
    let secs = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs()).unwrap_or(0);
    let result = crate::hap::sanitize_log_line(result);
    if let Ok(mut f) = std::fs::OpenOptions::new().create(true).append(true).open(&path) {
        let _ = writeln!(f, "{secs} {brand} {op}: {result}");
    }
}
fn logged<T>(brand: &str, op: &str, r: Result<T, String>) -> Result<T, String> {
    match &r {
        Ok(_) => diag(brand, op, "ok"),
        Err(e) => diag(brand, op, &format!("error: {e}")),
    }
    r
}

fn clean_host(h: &str) -> String {
    h.trim()
        .trim_start_matches("http://")
        .trim_start_matches("https://")
        .trim_end_matches('/')
        .to_string()
}

// ---- Philips Hue (local bridge API v1) ----

/// Press-the-link-button pairing. Returns the bridge username.
fn hue_pair_inner(host: &str) -> Result<String, String> {
    let host = clean_host(host);
    if host.is_empty() {
        return Err("Enter the Hue bridge IP address first.".into());
    }
    let v: Value = http()?
        .post(format!("http://{host}/api"))
        .json(&json!({"devicetype": "homestead#desktop"}))
        .send()
        .map_err(|e| format!("Hue bridge unreachable: {e}"))?
        .json()
        .map_err(|e| e.to_string())?;
    if let Some(u) = v[0]["success"]["username"].as_str() {
        return Ok(u.to_string());
    }
    if v[0]["error"]["type"].as_i64() == Some(101) {
        return Err("Press the link button on the Hue bridge, then try again within 30 seconds.".into());
    }
    Err(format!("Hue pairing failed: {v}"))
}

fn hue_lights_inner(host: &str, user: &str) -> Result<Vec<BrandDevice>, String> {
    let host = clean_host(host);
    let v: Value = http()?
        .get(format!("http://{host}/api/{user}/lights"))
        .send()
        .map_err(|e| format!("Hue bridge unreachable: {e}"))?
        .json()
        .map_err(|e| e.to_string())?;
    let obj = v.as_object().ok_or("Unexpected Hue response")?;
    let mut out: Vec<BrandDevice> = obj
        .iter()
        .map(|(id, l)| BrandDevice {
            brand: "Hue".into(),
            id: id.clone(),
            host: host.clone(),
            name: l["name"].as_str().unwrap_or("Light").to_string(),
            on: l["state"]["on"].as_bool(),
            detail: format!(
                "brightness {}%",
                (l["state"]["bri"].as_i64().unwrap_or(0) * 100 / 254).clamp(0, 100)
            ),
        })
        .collect();
    out.sort_by(|a, b| a.name.cmp(&b.name));
    Ok(out)
}

fn hue_set_inner(host: &str, user: &str, id: &str, on: bool) -> Result<(), String> {
    let host = clean_host(host);
    http()?
        .put(format!("http://{host}/api/{user}/lights/{id}/state"))
        .json(&json!({"on": on}))
        .send()
        .map_err(|e| e.to_string())?;
    Ok(())
}

// ---- TP-Link Kasa (local XOR protocol, port 9999) ----

pub fn kasa_crypt(data: &[u8]) -> Vec<u8> {
    let mut key = 171u8;
    data.iter()
        .map(|b| {
            let c = b ^ key;
            key = c;
            c
        })
        .collect()
}
pub fn kasa_decrypt(data: &[u8]) -> Vec<u8> {
    let mut key = 171u8;
    data.iter()
        .map(|b| {
            let p = b ^ key;
            key = *b;
            p
        })
        .collect()
}

fn kasa_sysinfo(v: &Value) -> Option<(String, bool)> {
    let s = &v["system"]["get_sysinfo"];
    Some((
        s["alias"].as_str()?.to_string(),
        s["relay_state"].as_i64().unwrap_or(0) == 1,
    ))
}

/// UDP broadcast discovery on the LAN.
fn kasa_discover_inner() -> Result<Vec<BrandDevice>, String> {
    let sock = UdpSocket::bind("0.0.0.0:0").map_err(|e| e.to_string())?;
    sock.set_broadcast(true).map_err(|e| e.to_string())?;
    sock.set_read_timeout(Some(Duration::from_millis(700)))
        .map_err(|e| e.to_string())?;
    let req = kasa_crypt(br#"{"system":{"get_sysinfo":{}}}"#);
    sock.send_to(&req, "255.255.255.255:9999")
        .map_err(|e| e.to_string())?;
    let mut out = Vec::new();
    let mut buf = [0u8; 4096];
    while let Ok((n, addr)) = sock.recv_from(&mut buf) {
        if let Ok(v) = serde_json::from_slice::<Value>(&kasa_decrypt(&buf[..n])) {
            if let Some((name, on)) = kasa_sysinfo(&v) {
                out.push(BrandDevice {
                    brand: "Kasa".into(),
                    id: addr.ip().to_string(),
                    host: addr.ip().to_string(),
                    name,
                    on: Some(on),
                    detail: addr.ip().to_string(),
                });
            }
        }
    }
    out.sort_by(|a, b| a.name.cmp(&b.name));
    out.dedup_by(|a, b| a.host == b.host);
    Ok(out)
}

fn kasa_set_inner(host: &str, on: bool) -> Result<(), String> {
    let payload = format!(
        r#"{{"system":{{"set_relay_state":{{"state":{}}}}}}}"#,
        if on { 1 } else { 0 }
    );
    let enc = kasa_crypt(payload.as_bytes());
    let mut stream = TcpStream::connect((clean_host(host).as_str(), 9999))
        .map_err(|e| format!("Kasa device unreachable: {e}"))?;
    stream
        .set_read_timeout(Some(Duration::from_secs(4)))
        .map_err(|e| e.to_string())?;
    let mut frame = (enc.len() as u32).to_be_bytes().to_vec();
    frame.extend_from_slice(&enc);
    stream.write_all(&frame).map_err(|e| e.to_string())?;
    let mut head = [0u8; 4];
    let _ = stream.read_exact(&mut head);
    Ok(())
}

// ---- Belkin Wemo (local SOAP, port 49153) ----

fn wemo_soap(host: &str, action: &str, body: &str) -> Result<String, String> {
    let host = clean_host(host);
    let xml = format!(
        r#"<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:{action} xmlns:u="urn:Belkin:service:basicevent:1">{body}</u:{action}></s:Body></s:Envelope>"#
    );
    http()?
        .post(format!("http://{host}:49153/upnp/control/basicevent1"))
        .header("Content-Type", "text/xml; charset=\"utf-8\"")
        .header(
            "SOAPACTION",
            format!("\"urn:Belkin:service:basicevent:1#{action}\""),
        )
        .body(xml)
        .send()
        .map_err(|e| format!("Wemo device unreachable: {e}"))?
        .text()
        .map_err(|e| e.to_string())
}

fn wemo_state_inner(host: &str) -> Result<BrandDevice, String> {
    let host = clean_host(host);
    let text = wemo_soap(&host, "GetBinaryState", "")?;
    let on = text.contains("<BinaryState>1</BinaryState>");
    Ok(BrandDevice {
        brand: "Wemo".into(),
        id: host.clone(),
        host: host.clone(),
        name: format!("Wemo ({host})"),
        on: Some(on),
        detail: host,
    })
}

fn wemo_set_inner(host: &str, on: bool) -> Result<(), String> {
    wemo_soap(
        host,
        "SetBinaryState",
        &format!("<BinaryState>{}</BinaryState>", if on { 1 } else { 0 }),
    )?;
    Ok(())
}

// ---- ecobee (cloud, PIN auth with the user's own API key) ----

/// Step 1: returns (pin, auth_code) — user enters the PIN at
/// ecobee.com → My Apps, then we exchange the code.
fn ecobee_pin_inner(api_key: &str) -> Result<(String, String), String> {
    let v: Value = http()?
        .get("https://api.ecobee.com/authorize")
        .query(&[
            ("response_type", "ecobeePin"),
            ("client_id", api_key.trim()),
            ("scope", "smartWrite"),
        ])
        .send()
        .map_err(|e| e.to_string())?
        .json()
        .map_err(|e| e.to_string())?;
    match (v["ecobeePin"].as_str(), v["code"].as_str()) {
        (Some(p), Some(c)) => Ok((p.to_string(), c.to_string())),
        _ => Err(format!("ecobee PIN request failed: {v}")),
    }
}

/// Step 2: exchange the auth code; returns (access, refresh).
fn ecobee_exchange_inner(api_key: &str, code: &str) -> Result<(String, String), String> {
    let v: Value = http()?
        .post("https://api.ecobee.com/token")
        .query(&[
            ("grant_type", "ecobeePin"),
            ("code", code),
            ("client_id", api_key.trim()),
        ])
        .send()
        .map_err(|e| e.to_string())?
        .json()
        .map_err(|e| e.to_string())?;
    match (v["access_token"].as_str(), v["refresh_token"].as_str()) {
        (Some(a), Some(r)) => Ok((a.to_string(), r.to_string())),
        _ => Err("ecobee authorization not completed yet — enter the PIN at ecobee.com → My Apps, then try again.".into()),
    }
}

fn ecobee_refresh_inner(api_key: &str, refresh: &str) -> Result<(String, String), String> {
    let v: Value = http()?
        .post("https://api.ecobee.com/token")
        .query(&[
            ("grant_type", "refresh_token"),
            ("refresh_token", refresh),
            ("client_id", api_key.trim()),
        ])
        .send()
        .map_err(|e| e.to_string())?
        .json()
        .map_err(|e| e.to_string())?;
    match (v["access_token"].as_str(), v["refresh_token"].as_str()) {
        (Some(a), Some(r)) => Ok((a.to_string(), r.to_string())),
        _ => Err("ecobee session expired — pair again.".into()),
    }
}

fn ecobee_thermostats_inner(access: &str) -> Result<Vec<BrandDevice>, String> {
    let v: Value = http()?
        .get("https://api.ecobee.com/1/thermostat")
        .bearer_auth(access)
        .query(&[(
            "json",
            r#"{"selection":{"selectionType":"registered","selectionMatch":"","includeRuntime":true,"includeSettings":true}}"#,
        )])
        .send()
        .map_err(|e| e.to_string())?
        .json()
        .map_err(|e| e.to_string())?;
    let list = v["thermostatList"]
        .as_array()
        .ok_or("Unexpected ecobee response")?;
    Ok(list
        .iter()
        .map(|t| {
            let temp = t["runtime"]["actualTemperature"].as_i64().unwrap_or(0) as f32 / 10.0;
            BrandDevice {
                brand: "ecobee".into(),
                id: t["identifier"].as_str().unwrap_or_default().to_string(),
                host: String::new(),
                name: t["name"].as_str().unwrap_or("Thermostat").to_string(),
                on: None,
                detail: format!("{temp:.1}° · {}", t["settings"]["hvacMode"].as_str().unwrap_or("")),
            }
        })
        .collect())
}


pub fn hue_pair(host: &str) -> Result<String, String> { logged("Hue", "pair", hue_pair_inner(host)) }
pub fn hue_lights(host: &str, user: &str) -> Result<Vec<BrandDevice>, String> { logged("Hue", "list", hue_lights_inner(host, user)) }
pub fn hue_set(host: &str, user: &str, id: &str, on: bool) -> Result<(), String> { logged("Hue", "set", hue_set_inner(host, user, id, on)) }
pub fn kasa_discover() -> Result<Vec<BrandDevice>, String> { logged("Kasa", "discover", kasa_discover_inner()) }
pub fn kasa_set(host: &str, on: bool) -> Result<(), String> { logged("Kasa", "set", kasa_set_inner(host, on)) }
pub fn wemo_state(host: &str) -> Result<BrandDevice, String> { logged("Wemo", "state", wemo_state_inner(host)) }
pub fn wemo_set(host: &str, on: bool) -> Result<(), String> { logged("Wemo", "set", wemo_set_inner(host, on)) }
pub fn ecobee_pin(k: &str) -> Result<(String, String), String> { logged("ecobee", "pin", ecobee_pin_inner(k)) }
pub fn ecobee_exchange(k: &str, c: &str) -> Result<(String, String), String> { logged("ecobee", "exchange", ecobee_exchange_inner(k, c)) }
pub fn ecobee_refresh(k: &str, r: &str) -> Result<(String, String), String> { logged("ecobee", "refresh", ecobee_refresh_inner(k, r)) }
pub fn ecobee_thermostats(a: &str) -> Result<Vec<BrandDevice>, String> { logged("ecobee", "list", ecobee_thermostats_inner(a)) }

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn kasa_roundtrip() {
        let msg = br#"{"system":{"get_sysinfo":{}}}"#;
        assert_eq!(kasa_decrypt(&kasa_crypt(msg)), msg);
        // Known vector: first byte 0x7b ^ 171 = 0xd0.
        assert_eq!(kasa_crypt(b"{")[0], 0xd0);
    }
    #[test]
    fn host_cleaning() {
        assert_eq!(clean_host(" http://192.168.1.2/ "), "192.168.1.2");
    }
    #[test]
    fn sysinfo_parse() {
        let v = json!({"system":{"get_sysinfo":{"alias":"Lamp","relay_state":1}}});
        assert_eq!(kasa_sysinfo(&v), Some(("Lamp".into(), true)));
    }
}
