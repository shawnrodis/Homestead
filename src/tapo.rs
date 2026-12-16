//! Tapo camera local API (v2.0.11 patch): privacy mode,
//! motion detection and alarm toggles over the camera's own
//! local HTTPS API — no cloud. Implemented fresh from the
//! protocol behaviour documented by the open-source pytapo
//! (MIT) and python-kasa projects; no code copied.
//!
//! Two auth paths, auto-detected per camera:
//! * KLAP (newer firmware): handshake1/handshake2 against
//!   /app/handshake1|2, AES-128-CBC encrypted requests to
//!   /app/request?seq=N. Auth hash v1 = md5(md5(user)+md5(pass)),
//!   v2 = sha256(sha1(user)+sha1(pass)); both tried.
//! * Legacy (older firmware): POST / login (admin-style
//!   hashed password, or the encrypt_type "3" nonce/digest
//!   flow with securePassthrough AES), then /stok=.../ds.
//!
//! Credentials are the Tapo account email + password. They
//! are never logged. If connection fails, Third-Party
//! Compatibility (Tapo app → Me → Tapo Lab) may need enabling.

use aes::cipher::{block_padding::Pkcs7, BlockDecryptMut, BlockEncryptMut, KeyIvInit};
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use md5::{Digest as _, Md5};
use serde_json::{json, Value};
use sha1::Sha1;
use sha2::Sha256;
use std::time::Duration;

type Aes128CbcEnc = cbc::Encryptor<aes::Aes128>;
type Aes128CbcDec = cbc::Decryptor<aes::Aes128>;

#[derive(Debug, Clone, PartialEq)]
pub enum TapoError {
    /// Camera refused the credentials. Detail is safe
    /// metadata only (protocol + status/error code), never
    /// the password or any hash of it.
    AuthRejected(String),
    /// Camera unreachable / timed out / refused.
    Unreachable(String),
    /// Reached something, but not a Tapo local API we speak
    /// (often Third-Party Compatibility off).
    Unsupported(String),
    /// Camera answered with an error code.
    Camera(String),
}

impl TapoError {
    pub fn human(&self) -> String {
        match self {
            TapoError::AuthRejected(detail) => format!(
                "Tapo sign-in rejected ({detail}) — check the account email/password, and enable Third-Party Compatibility in the Tapo app (Me → Tapo Lab) if it's off. Not retrying automatically; reconnect in Settings → Tapo cameras after fixing."
            ),
            TapoError::Unreachable(e) => format!("Camera unreachable on the local network ({e})."),
            TapoError::Unsupported(e) => format!(
                "Camera didn't answer the Tapo local API ({e}). Enable Third-Party Compatibility in the Tapo app (Me → Tapo Lab) and try again."
            ),
            TapoError::Camera(e) => format!("Camera error: {e}"),
        }
    }

    /// Credentials were refused: never auto-retry (lockout
    /// risk); wait for the user to reconnect/edit credentials.
    pub fn is_auth(&self) -> bool {
        matches!(self, TapoError::AuthRejected(_))
    }

    /// Transient network failure: capped exponential backoff
    /// is appropriate. Everything else waits for user action.
    pub fn is_network(&self) -> bool {
        matches!(self, TapoError::Unreachable(_))
    }

    /// Safe diagnostic detail (protocol/status/error code).
    pub fn detail(&self) -> String {
        match self {
            TapoError::AuthRejected(d)
            | TapoError::Unreachable(d)
            | TapoError::Unsupported(d)
            | TapoError::Camera(d) => d.clone(),
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct TapoState {
    pub privacy: Option<bool>,
    pub motion: Option<bool>,
    pub alarm: Option<bool>,
    pub model: Option<String>,
    pub firmware: Option<String>,
    pub transport: &'static str,
}

fn sha256(data: &[u8]) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(data);
    h.finalize().into()
}

fn md5(data: &[u8]) -> [u8; 16] {
    let mut h = Md5::new();
    h.update(data);
    h.finalize().into()
}

fn sha1(data: &[u8]) -> [u8; 20] {
    let mut h = Sha1::new();
    h.update(data);
    h.finalize().into()
}

fn hex_upper(data: &[u8]) -> String {
    data.iter().map(|b| format!("{b:02X}")).collect()
}

fn aes_encrypt(key: &[u8; 16], iv: &[u8; 16], plain: &[u8]) -> Vec<u8> {
    Aes128CbcEnc::new(key.into(), iv.into()).encrypt_padded_vec_mut::<Pkcs7>(plain)
}

fn aes_decrypt(key: &[u8; 16], iv: &[u8; 16], cipher: &[u8]) -> Option<Vec<u8>> {
    Aes128CbcDec::new(key.into(), iv.into())
        .decrypt_padded_vec_mut::<Pkcs7>(cipher)
        .ok()
}

fn http_client() -> Result<reqwest::blocking::Client, TapoError> {
    reqwest::blocking::Client::builder()
        .danger_accept_invalid_certs(true)
        .timeout(Duration::from_secs(8))
        .build()
        .map_err(|e| TapoError::Unreachable(e.to_string()))
}

fn map_reqwest(e: reqwest::Error) -> TapoError {
    if e.is_connect() || e.is_timeout() {
        TapoError::Unreachable("connection failed or timed out".to_string())
    } else {
        TapoError::Unreachable(e.to_string())
    }
}

// ---------------- KLAP ----------------

#[derive(Clone, Copy, PartialEq)]
enum KlapVersion {
    V1,
    V2,
}

fn klap_auth_hash(version: KlapVersion, user: &str, pass: &str) -> Vec<u8> {
    match version {
        KlapVersion::V1 => md5(&[md5(user.as_bytes()).as_slice(), md5(pass.as_bytes()).as_slice()].concat()).to_vec(),
        KlapVersion::V2 => sha256(&[sha1(user.as_bytes()).as_slice(), sha1(pass.as_bytes()).as_slice()].concat()).to_vec(),
    }
}

fn klap_handshake1_hash(
    version: KlapVersion,
    local_seed: &[u8],
    remote_seed: &[u8],
    auth_hash: &[u8],
) -> [u8; 32] {
    match version {
        KlapVersion::V1 => sha256(&[local_seed, auth_hash].concat()),
        KlapVersion::V2 => sha256(&[local_seed, remote_seed, auth_hash].concat()),
    }
}

fn klap_handshake2_hash(
    version: KlapVersion,
    local_seed: &[u8],
    remote_seed: &[u8],
    auth_hash: &[u8],
) -> [u8; 32] {
    match version {
        KlapVersion::V1 => sha256(&[remote_seed, auth_hash].concat()),
        KlapVersion::V2 => sha256(&[remote_seed, local_seed, auth_hash].concat()),
    }
}

struct KlapSession {
    key: [u8; 16],
    iv_prefix: [u8; 12],
    seq: i32,
    sig: [u8; 28],
    cookie: Option<String>,
}

impl KlapSession {
    fn derive(local_seed: &[u8], remote_seed: &[u8], auth_hash: &[u8], cookie: Option<String>) -> Self {
        let key_full = sha256(&[b"lsk".as_slice(), local_seed, remote_seed, auth_hash].concat());
        let iv_full = sha256(&[b"iv".as_slice(), local_seed, remote_seed, auth_hash].concat());
        let sig_full = sha256(&[b"ldk".as_slice(), local_seed, remote_seed, auth_hash].concat());
        let mut key = [0u8; 16];
        key.copy_from_slice(&key_full[..16]);
        let mut iv_prefix = [0u8; 12];
        iv_prefix.copy_from_slice(&iv_full[..12]);
        let seq = i32::from_be_bytes(iv_full[28..32].try_into().unwrap());
        let mut sig = [0u8; 28];
        sig.copy_from_slice(&sig_full[..28]);
        KlapSession { key, iv_prefix, seq, sig, cookie }
    }

    fn encrypt(&mut self, plain: &[u8]) -> (Vec<u8>, i32) {
        self.seq = self.seq.wrapping_add(1);
        let mut iv = [0u8; 16];
        iv[..12].copy_from_slice(&self.iv_prefix);
        iv[12..].copy_from_slice(&self.seq.to_be_bytes());
        let cipher = aes_encrypt(&self.key, &iv, plain);
        let signature = sha256(
            &[self.sig.as_slice(), self.seq.to_be_bytes().as_slice(), cipher.as_slice()].concat(),
        );
        let mut out = signature.to_vec();
        out.extend_from_slice(&cipher);
        (out, self.seq)
    }

    fn decrypt(&self, msg: &[u8], seq: i32) -> Option<Vec<u8>> {
        if msg.len() < 48 || (msg.len() - 32) % 16 != 0 {
            return None;
        }
        let expected = sha256(
            &[self.sig.as_slice(), seq.to_be_bytes().as_slice(), &msg[32..]].concat(),
        );
        if msg[..32] != expected[..] {
            return None;
        }
        let mut iv = [0u8; 16];
        iv[..12].copy_from_slice(&self.iv_prefix);
        iv[12..].copy_from_slice(&seq.to_be_bytes());
        aes_decrypt(&self.key, &iv, &msg[32..])
    }
}

fn klap_connect(
    client: &reqwest::blocking::Client,
    host: &str,
    user: &str,
    pass: &str,
) -> Result<KlapSession, TapoError> {
    let mut notes: Vec<String> = Vec::new();
    let mut auth = false;
    let mut network: Option<TapoError> = None;
    for version in [KlapVersion::V1, KlapVersion::V2] {
        match klap_handshake(client, host, user, pass, version) {
            Ok(session) => return Ok(session),
            Err(e) => {
                auth |= e.is_auth();
                if e.is_network() {
                    network = Some(e.clone());
                }
                let v = match version {
                    KlapVersion::V1 => 1,
                    KlapVersion::V2 => 2,
                };
                notes.push(format!("KLAP v{v}: {}", e.detail()));
            }
        }
    }
    let detail = notes.join("; ");
    if auth {
        Err(TapoError::AuthRejected(detail))
    } else if let Some(e) = network {
        Err(e)
    } else {
        Err(TapoError::Unsupported(detail))
    }
}

fn klap_handshake(
    client: &reqwest::blocking::Client,
    host: &str,
    user: &str,
    pass: &str,
    version: KlapVersion,
) -> Result<KlapSession, TapoError> {
    let local_seed: [u8; 16] = rand::random();
    let resp = client
        .post(format!("https://{host}/app/handshake1"))
        .body(local_seed.to_vec())
        .send()
        .map_err(map_reqwest)?;
    if resp.status().as_u16() != 200 {
        return Err(TapoError::Unsupported(format!(
            "handshake1 HTTP {}",
            resp.status().as_u16()
        )));
    }
    let cookie = resp
        .headers()
        .get_all(reqwest::header::SET_COOKIE)
        .iter()
        .filter_map(|v| v.to_str().ok())
        .find_map(|v| {
            v.split(';').next().and_then(|pair| {
                let (name, value) = pair.split_once('=')?;
                (name.trim() == "TP_SESSIONID").then(|| value.trim().to_string())
            })
        });
    let content_type = resp
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("unknown")
        .to_string();
    let body = resp.bytes().map_err(map_reqwest)?;
    if body.len() != 48 {
        // Cameras that don't speak KLAP answer handshake1
        // with a small JSON error body instead of seed+hash.
        // Log only its safe shape (status/content-type and
        // the numeric error_code) — never the raw body.
        let code = serde_json::from_slice::<Value>(&body)
            .ok()
            .and_then(|v| {
                v["error_code"]
                    .as_i64()
                    .or_else(|| v["result"]["data"]["code"].as_i64())
            })
            .map(|c| format!(", error_code {c}"))
            .unwrap_or_default();
        return Err(TapoError::Unsupported(format!(
            "handshake1 HTTP 200, {} bytes, {content_type}{code} (not a KLAP seed+hash reply)",
            body.len()
        )));
    }
    let remote_seed = &body[..16];
    let server_hash = &body[16..];
    let auth_hash = klap_auth_hash(version, user, pass);
    if klap_handshake1_hash(version, &local_seed, remote_seed, &auth_hash)[..] != server_hash[..] {
        return Err(TapoError::AuthRejected(
            "handshake hash mismatch".to_string(),
        ));
    }
    let payload = klap_handshake2_hash(version, &local_seed, remote_seed, &auth_hash);
    let mut req = client
        .post(format!("https://{host}/app/handshake2"))
        .body(payload.to_vec());
    if let Some(cookie) = &cookie {
        req = req.header(reqwest::header::COOKIE, format!("TP_SESSIONID={cookie}"));
    }
    let resp = req.send().map_err(map_reqwest)?;
    if resp.status().as_u16() != 200 {
        return Err(TapoError::Unsupported(format!(
            "handshake2 HTTP {}",
            resp.status().as_u16()
        )));
    }
    Ok(KlapSession::derive(&local_seed, remote_seed, &auth_hash, cookie))
}

fn klap_request(
    client: &reqwest::blocking::Client,
    host: &str,
    session: &mut KlapSession,
    request: &Value,
) -> Result<Value, TapoError> {
    let (payload, seq) = session.encrypt(request.to_string().as_bytes());
    let mut req = client
        .post(format!("https://{host}/app/request?seq={seq}"))
        .body(payload);
    if let Some(cookie) = &session.cookie {
        req = req.header(reqwest::header::COOKIE, format!("TP_SESSIONID={cookie}"));
    }
    let resp = req.send().map_err(map_reqwest)?;
    if resp.status().as_u16() != 200 {
        return Err(TapoError::Camera(format!(
            "request HTTP {}",
            resp.status().as_u16()
        )));
    }
    let body = resp.bytes().map_err(map_reqwest)?;
    let plain = session
        .decrypt(&body, seq)
        .ok_or_else(|| TapoError::Camera("could not decrypt camera response".to_string()))?;
    serde_json::from_slice(&plain)
        .map_err(|_| TapoError::Camera("camera returned invalid JSON".to_string()))
}

// ---------------- Legacy ----------------

struct LegacySession {
    stok: String,
    secure: Option<( [u8; 16], [u8; 16], i64, String, String )>, // lsk, ivb, seq, cnonce, hashed_pass
}

fn legacy_post(
    client: &reqwest::blocking::Client,
    host: &str,
    url: &str,
    body: &Value,
    extra_headers: &[(&str, String)],
) -> Result<(u16, Value), TapoError> {
    let mut req = client
        .post(url)
        .header("Host", host)
        .header("Referer", format!("https://{host}"))
        .header("Accept", "application/json")
        .header("User-Agent", "Tapo CameraClient Android")
        .header("requestByApp", "true")
        .header("Content-Type", "application/json; charset=UTF-8")
        .body(body.to_string());
    for (name, value) in extra_headers {
        req = req.header(*name, value);
    }
    let resp = req.send().map_err(map_reqwest)?;
    let status = resp.status().as_u16();
    let text = resp.text().map_err(map_reqwest)?;
    let value: Value = serde_json::from_str(&text)
        .map_err(|_| TapoError::Unsupported(format!("non-JSON response (HTTP {status})")))?;
    Ok((status, value))
}


/// Cameras report encrypt_type as an array (["3"]) in the
/// handshake challenge; older firmware used a plain string.
/// Accept both — checking only the string form silently
/// skipped the secure flow and plain login then failed
/// with error_code -40401 (field bug, 2026-12-15).
fn encrypt_type_has_3(value: &Value) -> bool {
    match value {
        Value::String(s) => s.contains('3'),
        Value::Array(items) => items
            .iter()
            .any(|i| i.as_str().map(|s| s.contains('3')).unwrap_or(false)),
        _ => false,
    }
}

fn nonce_hex() -> String {
    let bytes: [u8; 8] = rand::random();
    hex_upper(&bytes)
}

fn legacy_connect(
    client: &reqwest::blocking::Client,
    host: &str,
    user: &str,
    pass: &str,
) -> Result<LegacySession, TapoError> {
    let hashed_md5 = hex_upper(&md5(pass.as_bytes()));
    let hashed_sha = hex_upper(&sha256(pass.as_bytes()));
    // Probe for the encrypt_type "3" secure flow.
    let probe_cnonce = nonce_hex();
    let (_, probe) = legacy_post(
        client,
        host,
        &format!("https://{host}/"),
        &json!({"method": "login", "params": {"encrypt_type": "3", "username": user, "cnonce": probe_cnonce}}),
        &[],
    )?;
    let secure = probe["error_code"].as_i64() == Some(-40413)
        && encrypt_type_has_3(&probe["result"]["data"]["encrypt_type"]);
    if !secure {
        // Plain hashed-password login. Older camera firmware
        // expects the literal username "admin" here (pytapo
        // behaviour), newer accepts the account email — try
        // both before declaring the credentials rejected.
        let mut last_code: Option<i64> = None;
        let mut last_status = 0u16;
        for username in [user, "admin"] {
            let (status, resp) = legacy_post(
                client,
                host,
                &format!("https://{host}/"),
                &json!({"method": "login", "params": {"hashed": true, "password": hashed_md5, "username": username}}),
                &[],
            )?;
            if let Some(stok) = resp["result"]["stok"].as_str() {
                return Ok(LegacySession { stok: stok.to_string(), secure: None });
            }
            last_status = status;
            last_code = resp["error_code"].as_i64().or(last_code);
            // Inner code: -40404 = temporary lockout after
            // repeated failed logins, with sec_left.
            let inner = resp["result"]["data"]["code"]
                .as_i64()
                .or_else(|| resp["data"]["code"].as_i64());
            if inner == Some(-40404) {
                let sec = resp["result"]["data"]["sec_left"]
                    .as_i64()
                    .or_else(|| resp["data"]["sec_left"].as_i64());
                return Err(TapoError::AuthRejected(format!(
                    "camera temporarily locked after repeated failed sign-ins{} — wait before reconnecting",
                    sec.map(|s| format!(" ({s}s left)")).unwrap_or_default()
                )));
            }
        }
        if last_status == 401 || last_code.is_some() {
            // -40413: camera requires the encrypt_type "3"
            // secure login flow (handled above when the
            // challenge parses); reaching here means the
            // challenge shape was unexpected.
            let hint = if last_code == Some(-40413) {
                " (camera requires secure login; challenge not recognised)"
            } else {
                ""
            };
            return Err(TapoError::AuthRejected(format!(
                "legacy login HTTP {last_status}, error_code {}{hint}",
                last_code.map(|c| c.to_string()).unwrap_or_else(|| "none".into())
            )));
        }
        return Err(TapoError::Unsupported("legacy login refused".to_string()));
    }
    // Secure flow: cnonce -> nonce/device_confirm -> digest
    // login. Username is the account email on most cameras,
    // literal "admin" on some; device_confirm validation
    // tells us which the camera expects, so a mismatch
    // falls through to the other (one extra attempt only).
    let mut last_err: Option<TapoError> = None;
    for (username, username_kind) in [(user, "email"), ("admin", "admin")] {
        // Secure flow: cnonce -> nonce/device_confirm -> digest login.
        let cnonce = nonce_hex();
        let (_, resp) = legacy_post(
            client,
            host,
            &format!("https://{host}/"),
            &json!({"method": "login", "params": {"cnonce": cnonce, "encrypt_type": "3", "username": username}}),
            &[],
        )?;
        let data = &resp["result"]["data"];
        let (Some(nonce), Some(device_confirm)) = (data["nonce"].as_str(), data["device_confirm"].as_str())
        else {
            return Err(TapoError::Unsupported("secure login challenge missing".to_string()));
        };
        let (nonce, device_confirm) = (nonce.to_string(), device_confirm.to_string());
        let hashed_pass = [hashed_sha.clone(), hashed_md5.clone()]
            .into_iter()
            .find(|candidate| {
                let confirm = hex_upper(&sha256(
                    format!("{cnonce}{candidate}{nonce}").as_bytes(),
                ));
                device_confirm == format!("{confirm}{nonce}{cnonce}")
            })
            .ok_or_else(|| {
                TapoError::AuthRejected(format!(
                    "legacy secure device_confirm mismatch (username {username_kind})"
                ))
            });
        let hashed_pass = match hashed_pass {
            Ok(h) => h,
            Err(e) => {
                last_err = Some(e);
                continue;
            }
        };
        let digest = hex_upper(&sha256(format!("{hashed_pass}{cnonce}{nonce}").as_bytes()));
        let (_, resp) = legacy_post(
            client,
            host,
            &format!("https://{host}/"),
            &json!({"method": "login", "params": {
                "cnonce": cnonce,
                "encrypt_type": "3",
                "digest_passwd": format!("{digest}{cnonce}{nonce}"),
                "username": username,
            }}),
            &[],
        )?;
        let result = &resp["result"];
        let Some(stok) = result["stok"].as_str() else {
            return Err(TapoError::AuthRejected(format!(
                "legacy secure login refused, error_code {}",
                resp["error_code"]
                    .as_i64()
                    .map(|c| c.to_string())
                    .unwrap_or_else(|| "none".into())
            )));
        };
        if result["user_group"].as_str().map(|g| g != "root").unwrap_or(false) {
            return Err(TapoError::AuthRejected(
                "legacy secure login: non-root user group".to_string(),
            ));
        }
        let start_seq = result["start_seq"].as_i64().unwrap_or(0);
        let token = |kind: &str| -> [u8; 16] {
            let hashed_key = hex_upper(&sha256(format!("{cnonce}{hashed_pass}{nonce}").as_bytes()));
            let full = sha256(format!("{kind}{cnonce}{nonce}{hashed_key}").as_bytes());
            full[..16].try_into().unwrap()
        };
        return Ok(LegacySession {
            stok: stok.to_string(),
            secure: Some((token("lsk"), token("ivb"), start_seq, cnonce, hashed_pass)),
        });
    }
    Err(last_err.unwrap_or_else(|| {
        TapoError::AuthRejected("legacy secure login refused".to_string())
    }))
}

fn legacy_request(
    client: &reqwest::blocking::Client,
    host: &str,
    session: &mut LegacySession,
    request: &Value,
) -> Result<Value, TapoError> {
    let url = format!("https://{host}/stok={}/ds", session.stok);
    let (body, headers) = match &mut session.secure {
        Some((lsk, ivb, seq, cnonce, hashed_pass)) => {
            let encrypted = aes_encrypt(lsk, ivb, request.to_string().as_bytes());
            let full = json!({"method": "securePassthrough", "params": {"request": B64.encode(&encrypted)}});
            // Tapo_tag per protocol: sha256(sha256(hashed_pass
            // + cnonce).hex + python-json(request) + seq).hex,
            // all uppercase hex.
            let inner = hex_upper(&sha256(format!("{hashed_pass}{cnonce}").as_bytes()));
            let tag = hex_upper(&sha256(
                format!("{}{}{}", inner, python_json_dumps(&full), seq).as_bytes(),
            ));
            let headers = vec![("Seq", seq.to_string()), ("Tapo_tag", tag)];
            *seq += 1;
            (full, headers)
        }
        None => (request.clone(), Vec::new()),
    };
    let header_refs: Vec<(&str, String)> = headers;
    let (_, resp) = legacy_post(client, host, &url, &body, &header_refs)?;
    if let Some((lsk, ivb, _, _, _)) = &session.secure {
        if let Some(encoded) = resp["result"]["response"].as_str() {
            let cipher = B64
                .decode(encoded)
                .map_err(|_| TapoError::Camera("bad encrypted response".to_string()))?;
            let plain = aes_decrypt(lsk, ivb, &cipher)
                .ok_or_else(|| TapoError::Camera("could not decrypt camera response".to_string()))?;
            return serde_json::from_slice(&plain)
                .map_err(|_| TapoError::Camera("camera returned invalid JSON".to_string()));
        }
    }
    Ok(resp)
}

// ---------------- High level ----------------

enum Transport {
    Klap(KlapSession),
    Legacy(LegacySession),
}

pub struct TapoCamera {
    client: reqwest::blocking::Client,
    host: String,
    transport: Transport,
}

impl TapoCamera {
    pub fn connect(host: &str, user: &str, pass: &str) -> Result<Self, TapoError> {
        // The camera hashes the account email exactly as
        // registered (lowercase); a pasted address with caps
        // or stray spaces would hash differently and read as
        // a wrong password. Password is used verbatim.
        let user = user.trim().to_lowercase();
        let user = user.as_str();
        let client = http_client()?;
        // Cameras speak the legacy secure (SslAes/stok)
        // protocol natively; KLAP is primarily a plug/bulb
        // protocol and many cameras answer its handshake1
        // with a small JSON error body. Try legacy first so
        // a KLAP non-answer never masks the real result.
        match legacy_connect(&client, host, user, pass) {
            Ok(session) => Ok(TapoCamera {
                client,
                host: host.to_string(),
                transport: Transport::Legacy(session),
            }),
            Err(legacy_err) => match klap_connect(&client, host, user, pass) {
                Ok(session) => Ok(TapoCamera {
                    client,
                    host: host.to_string(),
                    transport: Transport::Klap(session),
                }),
                Err(klap_err) => Err(
                    if legacy_err.is_auth() || klap_err.is_auth() {
                        TapoError::AuthRejected(format!(
                            "{}; {}",
                            legacy_err.detail(),
                            klap_err.detail()
                        ))
                    } else if legacy_err.is_network() {
                        legacy_err
                    } else {
                        klap_err
                    },
                ),
            },
        }
    }

    pub fn transport_name(&self) -> &'static str {
        match self.transport {
            Transport::Klap(_) => "KLAP",
            Transport::Legacy(_) => "legacy",
        }
    }

    fn request(&mut self, request: &Value) -> Result<Value, TapoError> {
        match &mut self.transport {
            Transport::Klap(session) => klap_request(&self.client, &self.host, session, request),
            Transport::Legacy(session) => {
                legacy_request(&self.client, &self.host, session, request)
            }
        }
    }

    /// multipleRequest wrapper used by all control calls.
    fn execute(&mut self, method: &str, params: Option<Value>) -> Result<Value, TapoError> {
        let mut inner = json!({"method": method});
        if let Some(params) = params {
            inner["params"] = params;
        }
        let resp = self.request(&json!({
            "method": "multipleRequest",
            "params": {"requests": [inner]},
        }))?;
        parse_execute_response(&resp)
    }

    pub fn state(&mut self) -> TapoState {
        let mut state = TapoState {
            transport: self.transport_name(),
            ..Default::default()
        };
        if let Ok(v) = self.execute(
            "getLensMaskConfig",
            Some(json!({"lens_mask": {"name": ["lens_mask_info"]}})),
        ) {
            state.privacy = on_off(&v["lens_mask"]["lens_mask_info"]["enabled"]);
        }
        if let Ok(v) = self.execute(
            "getDetectionConfig",
            Some(json!({"motion_detection": {"name": ["motion_det"]}})),
        ) {
            state.motion = on_off(&v["motion_detection"]["motion_det"]["enabled"]);
        }
        if let Ok(v) = self.execute(
            "getLastAlarmInfo",
            Some(json!({"msg_alarm": {"name": ["chn1_msg_alarm_info"]}})),
        ) {
            state.alarm = on_off(&v["msg_alarm"]["chn1_msg_alarm_info"]["enabled"]);
        }
        let info = if matches!(self.transport, Transport::Klap(_)) {
            self.execute("get_device_info", None)
        } else {
            self.execute(
                "getDeviceInfo",
                Some(json!({"device_info": {"name": ["basic_info"]}})),
            )
        };
        if let Ok(v) = info {
            let basic = if v["device_info"]["basic_info"].is_object() {
                &v["device_info"]["basic_info"]
            } else {
                &v
            };
            state.model = basic["device_model"]
                .as_str()
                .or_else(|| basic["model"].as_str())
                .map(|s| s.to_string());
            state.firmware = basic["sw_version"]
                .as_str()
                .or_else(|| basic["firmware_version"].as_str())
                .map(|s| s.to_string());
        }
        state
    }

    pub fn set_privacy(&mut self, enabled: bool) -> Result<(), TapoError> {
        self.execute(
            "setLensMaskConfig",
            Some(json!({"lens_mask": {"lens_mask_info": {"enabled": on_off_str(enabled)}}})),
        )?;
        Ok(())
    }

    pub fn set_motion(&mut self, enabled: bool) -> Result<(), TapoError> {
        self.execute(
            "setDetectionConfig",
            Some(json!({"motion_detection": {"motion_det": {"enabled": on_off_str(enabled)}}})),
        )?;
        Ok(())
    }

    pub fn set_alarm(&mut self, enabled: bool) -> Result<(), TapoError> {
        // Legacy shape (performRequest set) works on KLAP too
        // via multipleRequest on most firmware; fall back to
        // setAlarmConfig shape.
        let legacy_shape = json!({
            "method": "set",
            "msg_alarm": {"chn1_msg_alarm_info": {
                "alarm_type": "0",
                "enabled": on_off_str(enabled),
                "light_type": "0",
                "alarm_mode": ["sound", "light"],
            }},
        });
        if self.request(&legacy_shape).is_ok() {
            return Ok(());
        }
        self.execute(
            "setAlarmConfig",
            Some(json!({"msg_alarm": {"enabled": on_off_str(enabled), "alarm_mode": ["sound", "light"]}})),
        )?;
        Ok(())
    }
}

/// Python json.dumps default separators (", ", ": ") —
/// the Tapo_tag is computed over that exact serialization.
fn python_json_dumps(value: &Value) -> String {
    match value {
        Value::Object(map) => {
            let parts: Vec<String> = map
                .iter()
                .map(|(k, v)| format!("{}: {}", serde_json::to_string(k).unwrap(), python_json_dumps(v)))
                .collect();
            format!("{{{}}}", parts.join(", "))
        }
        Value::Array(items) => {
            let parts: Vec<String> = items.iter().map(python_json_dumps).collect();
            format!("[{}]", parts.join(", "))
        }
        other => other.to_string(),
    }
}

fn on_off(value: &Value) -> Option<bool> {
    match value.as_str() {
        Some("on") => Some(true),
        Some("off") => Some(false),
        _ => None,
    }
}

fn on_off_str(enabled: bool) -> &'static str {
    if enabled { "on" } else { "off" }
}

fn parse_execute_response(resp: &Value) -> Result<Value, TapoError> {
    let first = &resp["result"]["responses"][0];
    if first.is_object() {
        if let Some(code) = first["error_code"].as_i64() {
            if code != 0 {
                return Err(TapoError::Camera(format!("error_code {code}")));
            }
        }
        if first["result"].is_object() {
            return Ok(first["result"].clone());
        }
        return Ok(first.clone());
    }
    if let Some(code) = resp["error_code"].as_i64() {
        if code != 0 {
            return Err(TapoError::Camera(format!("error_code {code}")));
        }
    }
    Ok(resp.clone())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn klap_auth_hashes_differ_by_version() {
        let v1 = klap_auth_hash(KlapVersion::V1, "user@example.com", "secret");
        let v2 = klap_auth_hash(KlapVersion::V2, "user@example.com", "secret");
        assert_eq!(v1.len(), 16);
        assert_eq!(v2.len(), 32);
        assert_ne!(v1, v2);
        // Deterministic.
        assert_eq!(v1, klap_auth_hash(KlapVersion::V1, "user@example.com", "secret"));
    }

    #[test]
    fn klap_session_encrypt_decrypt_roundtrip() {
        let local = [1u8; 16];
        let remote = [2u8; 16];
        let auth = klap_auth_hash(KlapVersion::V1, "u", "p");
        let mut session = KlapSession::derive(&local, &remote, &auth, None);
        let (payload, seq) = session.encrypt(b"{\"method\":\"get_device_info\"}");
        let plain = session.decrypt(&payload, seq).unwrap();
        assert_eq!(plain, b"{\"method\":\"get_device_info\"}");
        // Wrong seq fails signature.
        assert!(session.decrypt(&payload, seq + 1).is_none());
    }

    #[test]
    fn execute_response_parsing() {
        let ok = json!({"result": {"responses": [{"error_code": 0, "result": {"lens_mask": {"lens_mask_info": {"enabled": "on"}}}}]}});
        let parsed = parse_execute_response(&ok).unwrap();
        assert_eq!(on_off(&parsed["lens_mask"]["lens_mask_info"]["enabled"]), Some(true));
        let err = json!({"result": {"responses": [{"error_code": -64303}]}});
        assert!(parse_execute_response(&err).is_err());
    }

    #[test]
    fn encrypt_type_array_and_string() {
        assert!(encrypt_type_has_3(&json!(["3"])));
        assert!(encrypt_type_has_3(&json!("3")));
        assert!(!encrypt_type_has_3(&json!(["1"])));
        assert!(!encrypt_type_has_3(&json!(null)));
    }

    #[test]
    fn error_wording_guides_third_party() {
        assert!(TapoError::AuthRejected("KLAP v1".into())
            .human()
            .contains("Third-Party Compatibility"));
        assert!(TapoError::AuthRejected("x".into()).is_auth());
        assert!(!TapoError::AuthRejected("x".into()).is_network());
        assert!(TapoError::Unreachable("x".into()).is_network());
        assert!(TapoError::Unsupported("x".into()).human().contains("Tapo Lab"));
    }
}
