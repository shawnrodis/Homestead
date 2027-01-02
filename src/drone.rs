//! DroneMobile vehicle status (v2.0.10).
//!
//! This module implements Cognito sign-in / MFA / token refresh, the
//! cached vehicle-status GET, and exactly one vehicle command:
//! DEVICE_STATUS, which wakes the car for a fresh status report
//! (v2.0.10, at Shawn's direction). There is deliberately no lock,
//! unlock, start, trunk, panic, aux, or location command path —
//! nothing here can operate the car beyond asking it to report.

use num_bigint::BigUint;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const COGNITO_URL: &str = "https://cognito-idp.us-east-1.amazonaws.com/";
const COGNITO_CLIENT_ID: &str = "3l3gtebtua7qft45b4splbeuiu";
const VEHICLE_URL: &str = "https://api.dronemobile.com/api/v1/vehicle?limit=100";
const COMMAND_URL: &str = "https://api.dronemobile.com/api/v1/iot/command";
pub const LOW_BATTERY_VOLTAGE: f64 = 11.8;
pub const JUMP_START_VOLTAGE: f64 = 11.0;

/// The DroneMobile data persisted in Homestead's config. The account
/// password and MFA codes are never stored; the refresh token and the
/// remembered-device secret are the long-lived credentials.
#[derive(Clone, Serialize, Deserialize, Default, PartialEq, Eq)]
pub struct CarConfig {
    #[serde(default)]
    pub email: String,
    #[serde(default)]
    pub refresh_token: String,
    #[serde(default)]
    pub device_key: Option<String>,
    #[serde(default)]
    pub device_group_key: Option<String>,
    #[serde(default)]
    pub device_password: Option<String>,
    #[serde(default)]
    pub vehicle_id: Option<String>,
}

impl CarConfig {
    pub fn remembered_device(&self) -> Option<RememberedDevice> {
        Some(RememberedDevice {
            device_key: self.device_key.clone()?,
            device_group_key: self.device_group_key.clone()?,
            device_password: self.device_password.clone()?,
        })
    }

    pub fn set_remembered_device(&mut self, device: Option<RememberedDevice>) {
        match device {
            Some(d) => {
                self.device_key = Some(d.device_key);
                self.device_group_key = Some(d.device_group_key);
                self.device_password = Some(d.device_password);
            }
            None => {
                self.device_key = None;
                self.device_group_key = None;
                self.device_password = None;
            }
        }
    }
}

#[derive(Clone, PartialEq, Eq)]
pub struct RememberedDevice {
    pub device_key: String,
    pub device_group_key: String,
    pub device_password: String,
}

/// Short-lived Cognito tokens. Runtime only; never persisted.
#[derive(Clone)]
pub struct AuthSession {
    pub access_token: String,
    pub id_token: String,
    pub refresh_token: String,
    pub expires_at_ms: i64,
}

impl AuthSession {
    fn is_fresh(&self, now_ms: i64) -> bool {
        now_ms < self.expires_at_ms - 60_000
    }
}

#[derive(Clone)]
pub struct MfaChallenge {
    pub challenge_name: String,
    pub session: String,
    pub username: String,
    pub destination: Option<String>,
}

impl MfaChallenge {
    pub fn is_sms(&self) -> bool {
        self.challenge_name == "SMS_MFA"
    }
}

pub enum SignInOutcome {
    Authenticated {
        session: AuthSession,
        device: Option<RememberedDevice>,
        remember_warning: Option<String>,
    },
    MfaRequired(MfaChallenge),
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct VehicleStatus {
    pub id: String,
    /// The vehicle's DroneMobile device key (command target). This is
    /// NOT the Cognito remembered-device key in CarConfig.
    pub device_key: Option<String>,
    pub name: String,
    pub year: Option<i64>,
    pub make: Option<String>,
    pub model: Option<String>,
    pub battery_voltage: Option<f64>,
    pub low_battery_flag: Option<bool>,
    pub engine_on: Option<bool>,
    pub armed: Option<bool>,
    pub door_open: Option<bool>,
    pub trunk_open: Option<bool>,
    pub hood_open: Option<bool>,
    pub cabin_temp_c: Option<f64>,
    pub updated_at_ms: Option<i64>,
}

impl VehicleStatus {
    pub fn display_name(&self) -> String {
        let mut parts: Vec<String> = Vec::new();
        if let Some(year) = self.year {
            parts.push(year.to_string());
        }
        if let Some(make) = &self.make {
            if !make.trim().is_empty() {
                parts.push(make.trim().to_string());
            }
        }
        if let Some(model) = &self.model {
            if !model.trim().is_empty() {
                parts.push(model.trim().to_string());
            }
        }
        if parts.is_empty() {
            if self.name.trim().is_empty() {
                "Vehicle".to_string()
            } else {
                self.name.trim().to_string()
            }
        } else if self.name.trim().is_empty() {
            parts.join(" ")
        } else {
            // Drop the redundant half when one already contains the
            // other: a vehicle named "Honda Accord" with year/make/
            // model "2022 Honda Accord" reads just "2022 Honda
            // Accord", not "Honda Accord (2022 Honda Accord)".
            // A distinct custom name ("Daily") keeps both halves.
            let name_tokens: Vec<String> = self
                .name
                .split_whitespace()
                .map(|t| t.to_lowercase())
                .collect();
            let part_tokens: Vec<String> = parts
                .join(" ")
                .split_whitespace()
                .map(|t| t.to_lowercase())
                .collect();
            if name_tokens.iter().all(|t| part_tokens.contains(t)) {
                parts.join(" ")
            } else if part_tokens.iter().all(|t| name_tokens.contains(t)) {
                self.name.trim().to_string()
            } else {
                format!("{} ({})", self.name.trim(), parts.join(" "))
            }
        }
    }

    pub fn low_battery(&self) -> Option<bool> {
        let by_voltage = self.battery_voltage.map(|v| v <= LOW_BATTERY_VOLTAGE);
        match (self.low_battery_flag, by_voltage) {
            (Some(flag), Some(voltage)) => Some(flag || voltage),
            (Some(flag), None) => Some(flag),
            (None, voltage) => voltage,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum DroneErrorKind {
    NeedsSignIn,
    Transient,
    Rejected,
}

#[derive(Clone, Debug)]
pub struct DroneError {
    pub kind: DroneErrorKind,
    pub message: String,
    /// A DEVICE_STATUS wake command was accepted before this
    /// failure (2027-01-02): distinguishes a wake-from-sleep
    /// network race that never reached DroneMobile (safe to
    /// retry the wake soon) from a spent wake whose report
    /// fetch then failed (spacing still applies).
    pub wake_sent: bool,
}

impl DroneError {
    fn transient(message: impl Into<String>) -> Self {
        Self {
            kind: DroneErrorKind::Transient,
            message: message.into(),
            wake_sent: false,
        }
    }
    fn rejected(message: impl Into<String>) -> Self {
        Self {
            kind: DroneErrorKind::Rejected,
            message: message.into(),
            wake_sent: false,
        }
    }
    fn needs_sign_in(message: impl Into<String>) -> Self {
        Self {
            kind: DroneErrorKind::NeedsSignIn,
            message: message.into(),
            wake_sent: false,
        }
    }
}

impl std::fmt::Display for DroneError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

pub struct FetchOutcome {
    pub session: AuthSession,
    pub config: CarConfig,
    pub vehicles: Vec<VehicleStatus>,
}

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn cognito_headers(target: &str) -> Vec<(&'static str, String)> {
    vec![
        ("Referer", "https://accounts.dronemobile.com/".to_string()),
        (
            "X-Amz-Target",
            format!("AWSCognitoIdentityProviderService.{target}"),
        ),
        ("X-Amz-User-Agent", "aws-amplify/5.0.4 js".to_string()),
        ("Content-Type", "application/x-amz-json-1.1".to_string()),
        ("Accept", "*/*".to_string()),
        (
            "User-Agent",
            format!("Homestead/{}", env!("CARGO_PKG_VERSION")),
        ),
    ]
}

/// Build a Cognito request with exactly one Content-Type header.
/// Headers must be applied BEFORE `.json()`: reqwest's `.header()`
/// appends, and `.json()` inserts `application/json` only when no
/// Content-Type is present yet. The original order (.json() first,
/// header after) sent two Content-Type headers, which AWS front ends
/// can mishandle — the likely cause of the 2026-12-15 field failure
/// ("unexpected sign-in response" on an HTTP 200).
fn cognito_request(
    client: &reqwest::blocking::Client,
    target: &str,
    payload: &Value,
) -> reqwest::blocking::RequestBuilder {
    let mut req = client.post(COGNITO_URL);
    for (name, value) in cognito_headers(target) {
        req = req.header(name, value);
    }
    req.json(payload)
}

fn sign_in_payload(email: &str, password: &str) -> Value {
    // DEVICE_KEY is deliberately omitted on password sign-in. Including
    // it would make Cognito offer DEVICE_SRP_AUTH instead of MFA; this
    // build does not answer that challenge.
    json!({
        "AuthFlow": "USER_PASSWORD_AUTH",
        "ClientId": COGNITO_CLIENT_ID,
        "AuthParameters": {
            "USERNAME": email,
            "PASSWORD": password,
        },
        "ClientMetadata": {},
    })
}

fn mfa_payload(challenge: &MfaChallenge, code: &str) -> Value {
    let code_key = if challenge.challenge_name == "SMS_MFA" {
        "SMS_MFA_CODE"
    } else {
        "SOFTWARE_TOKEN_MFA_CODE"
    };
    json!({
        "ChallengeName": challenge.challenge_name,
        "ClientId": COGNITO_CLIENT_ID,
        "Session": challenge.session,
        "ChallengeResponses": {
            "USERNAME": challenge.username,
            code_key: code,
        },
    })
}

fn refresh_payload(config: &CarConfig) -> Value {
    let mut params = serde_json::Map::new();
    params.insert(
        "REFRESH_TOKEN".to_string(),
        Value::String(config.refresh_token.clone()),
    );
    if let Some(device_key) = &config.device_key {
        if !device_key.is_empty() {
            params.insert(
                "DEVICE_KEY".to_string(),
                Value::String(device_key.clone()),
            );
        }
    }
    json!({
        "AuthFlow": "REFRESH_TOKEN_AUTH",
        "ClientId": COGNITO_CLIENT_ID,
        "AuthParameters": params,
    })
}

/// Safe, loggable description of a Cognito body: top-level key names
/// only. Values (tokens, sessions, codes) are never included.
fn top_level_keys(body: &Value) -> String {
    match body.as_object() {
        Some(map) if !map.is_empty() => {
            let mut keys: Vec<&str> = map.keys().map(|k| k.as_str()).collect();
            keys.sort_unstable();
            keys.join(", ")
        }
        Some(_) => "(empty object)".to_string(),
        None => "(not a JSON object)".to_string(),
    }
}

/// Cognito `__type` short name + `message`, sanitized and truncated.
/// These are service error strings, safe to show and log.
fn cognito_detail(body: &Value) -> Option<String> {
    let error_type = body.get("__type").and_then(|v| v.as_str()).unwrap_or("");
    let short_type = error_type.rsplit('#').next().unwrap_or(error_type).trim();
    let message = body.get("message").and_then(|v| v.as_str()).unwrap_or("");
    let clean: String = message
        .chars()
        .filter(|c| !c.is_control())
        .take(160)
        .collect();
    let clean = clean.trim();
    match (short_type.is_empty(), clean.is_empty()) {
        (false, false) => Some(format!("{short_type}: {clean}")),
        (false, true) => Some(short_type.to_string()),
        (true, false) => Some(clean.to_string()),
        (true, true) => None,
    }
}

fn cognito_error(body: &Value, status: u16, context: &str) -> DroneError {
    let error_type = body
        .get("__type")
        .and_then(|v| v.as_str())
        .unwrap_or_default();
    if error_type.contains("CodeMismatchException") {
        return DroneError::rejected("That verification code was incorrect. Try again.");
    }
    if error_type.contains("ExpiredCodeException") {
        return DroneError::rejected(
            "That verification code expired. Cancel and sign in again for a new code.",
        );
    }
    if error_type.contains("TooManyRequestsException")
        || error_type.contains("LimitExceededException")
        || status == 429
    {
        return DroneError::transient(
            "DroneMobile is rate-limiting sign-in attempts. Wait a few minutes and try again.",
        );
    }
    if error_type.contains("NotAuthorizedException")
        || error_type.contains("UserNotFoundException")
    {
        return if context == "refresh" {
            DroneError::needs_sign_in(
                "DroneMobile sign-in expired. Sign in again in Settings → Car (DroneMobile).",
            )
        } else {
            DroneError::rejected("DroneMobile rejected that email or password.")
        };
    }
    if error_type.contains("PasswordResetRequiredException") {
        return DroneError::rejected(
            "DroneMobile requires a password reset before this account can sign in.",
        );
    }
    if error_type.contains("UserNotConfirmedException") {
        return DroneError::rejected("That DroneMobile account has not been confirmed yet.");
    }
    if status >= 500 {
        return DroneError::transient("DroneMobile's sign-in service is unavailable right now.");
    }
    // Include the safe service specifics so a screenshot or the
    // diagnostics log is decisive instead of generic.
    let detail = cognito_detail(body)
        .map(|d| format!(" ({d})"))
        .unwrap_or_else(|| format!(" (HTTP {status}, keys: {})", top_level_keys(body)));
    DroneError::rejected(match context {
        "mfa" => format!("DroneMobile could not verify that code{detail}."),
        "refresh" => {
            format!("DroneMobile could not renew the sign-in{detail}. Sign in again in Settings.")
        }
        _ => format!("DroneMobile sign-in failed{detail}."),
    })
}

/// Decode a Cognito response body. reqwest has no gzip decoding in
/// this build, so gunzip manually if the body arrives compressed
/// anyway. On failure returns a safe metadata description (status,
/// content type/encoding, byte length) — never body content.
fn decode_cognito_body(
    status: u16,
    content_type: &str,
    content_encoding: &str,
    bytes: &[u8],
) -> Result<Value, String> {
    let meta = format!(
        "HTTP {status}, {}, {} bytes{}",
        if content_type.is_empty() {
            "no content-type"
        } else {
            content_type
        },
        bytes.len(),
        if content_encoding.is_empty() {
            String::new()
        } else {
            format!(", content-encoding {content_encoding}")
        }
    );
    let gzipped = content_encoding.to_ascii_lowercase().contains("gzip")
        || bytes.starts_with(&[0x1f, 0x8b]);
    let decoded: Vec<u8> = if gzipped {
        use std::io::Read;
        let mut out = Vec::new();
        match flate2::read::GzDecoder::new(bytes).read_to_end(&mut out) {
            Ok(_) => out,
            Err(_) => return Err(format!("unreadable gzip response ({meta})")),
        }
    } else {
        bytes.to_vec()
    };
    serde_json::from_slice::<Value>(&decoded)
        .map_err(|_| format!("unreadable response ({meta})"))
}

fn cognito_post(
    client: &reqwest::blocking::Client,
    target: &str,
    payload: &Value,
    context: &str,
) -> Result<Value, DroneError> {
    let resp = cognito_request(client, target, payload)
        .send()
        .map_err(|_| {
            DroneError::transient("Could not reach DroneMobile. Check the internet connection.")
        })?;
    let status = resp.status().as_u16();
    let header = |name: &str| {
        resp.headers()
            .get(name)
            .and_then(|v| v.to_str().ok())
            .unwrap_or("")
            .to_string()
    };
    let content_type = header("content-type");
    let content_encoding = header("content-encoding");
    let bytes = resp.bytes().map_err(|_| {
        DroneError::transient("Could not read DroneMobile's response. Try again.")
    })?;
    let body = match decode_cognito_body(status, &content_type, &content_encoding, &bytes) {
        Ok(body) => body,
        Err(meta) => {
            // Safe metadata only — never the body itself.
            crate::hap::tstat_log(&format!(
                "DroneMobile {context} response not JSON: {meta}"
            ));
            return Err(if status == 200 {
                DroneError::rejected(format!(
                    "DroneMobile returned an {meta}. Try again; if it persists, copy the diagnostics log from Settings and send it."
                ))
            } else {
                DroneError::rejected(format!("DroneMobile sign-in failed ({meta})."))
            });
        }
    };
    if status == 200 {
        // Auth contexts must yield tokens or a challenge; anything
        // else is the field-failure shape. Log safe metadata so the
        // next failure is decisive. Device calls legitimately
        // return {} and are excluded.
        if matches!(context, "sign-in" | "mfa" | "refresh")
            && body.get("AuthenticationResult").is_none()
            && body.get("ChallengeName").is_none()
        {
            crate::hap::tstat_log(&format!(
                "DroneMobile {context} unexpected 200 shape: HTTP {status}, {}, {} bytes, keys: {}{}",
                if content_type.is_empty() {
                    "no content-type"
                } else {
                    &content_type
                },
                bytes.len(),
                top_level_keys(&body),
                cognito_detail(&body)
                    .map(|d| format!(", {d}"))
                    .unwrap_or_default()
            ));
        }
        Ok(body)
    } else {
        Err(cognito_error(&body, status, context))
    }
}

struct ParsedAuth {
    session: AuthSession,
    new_device: Option<(String, String)>,
}

fn parse_auth_result(body: &Value, fallback_refresh: Option<&str>) -> Result<ParsedAuth, DroneError> {
    let result = body.get("AuthenticationResult").ok_or_else(|| {
        DroneError::rejected(format!(
            "DroneMobile returned an unexpected sign-in response (keys: {}{}). Copy the diagnostics log from Settings and send it if this persists.",
            top_level_keys(body),
            cognito_detail(body)
                .map(|d| format!("; {d}"))
                .unwrap_or_default()
        ))
    })?;
    let access_token = result
        .get("AccessToken")
        .and_then(|v| v.as_str())
        .ok_or_else(|| DroneError::rejected("DroneMobile returned an incomplete sign-in response."))?
        .to_string();
    let id_token = result
        .get("IdToken")
        .and_then(|v| v.as_str())
        .ok_or_else(|| DroneError::rejected("DroneMobile returned an incomplete sign-in response."))?
        .to_string();
    let refresh_token = result
        .get("RefreshToken")
        .and_then(|v| v.as_str())
        .map(|s| s.to_string())
        .or_else(|| fallback_refresh.map(|s| s.to_string()))
        .ok_or_else(|| DroneError::rejected("DroneMobile returned an incomplete sign-in response."))?;
    let expires_in = result
        .get("ExpiresIn")
        .and_then(|v| v.as_i64())
        .unwrap_or(3600);
    let new_device = result.get("NewDeviceMetadata").and_then(|m| {
        let key = m.get("DeviceKey")?.as_str()?.to_string();
        let group = m
            .get("DeviceGroupKey")
            .and_then(|v| v.as_str())
            .unwrap_or_default()
            .to_string();
        Some((key, group))
    });
    Ok(ParsedAuth {
        session: AuthSession {
            access_token,
            id_token,
            refresh_token,
            expires_at_ms: now_ms() + expires_in.saturating_mul(1000),
        },
        new_device,
    })
}

/// User-facing message for Cognito challenges Homestead cannot
/// complete itself. MFA_SETUP / NEW_PASSWORD_REQUIRED must be
/// finished in the DroneMobile app before Homestead can sign in.
fn unsupported_challenge_message(name: &str) -> String {
    match name {
        "MFA_SETUP" => "DroneMobile requires two-factor setup on this account first. Complete it in the DroneMobile app, then sign in here again.".to_string(),
        "NEW_PASSWORD_REQUIRED" => "DroneMobile requires a new password on this account first. Set it in the DroneMobile app, then sign in here again.".to_string(),
        _ => format!("DroneMobile requested an unsupported sign-in step ({name})."),
    }
}

/// Parse MFAS_CAN_CHOOSE from a SELECT_MFA_TYPE challenge. Cognito
/// sends a JSON-array string like `["SMS_MFA","SOFTWARE_TOKEN_MFA"]`;
/// accept comma/space separated forms defensively.
fn parse_mfa_choices(params: Option<&Value>) -> Vec<String> {
    let Some(raw) = params
        .and_then(|p| p.get("MFAS_CAN_CHOOSE"))
        .and_then(|v| v.as_str())
    else {
        return Vec::new();
    };
    if let Ok(Value::Array(items)) = serde_json::from_str::<Value>(raw) {
        return items
            .iter()
            .filter_map(|v| v.as_str().map(|s| s.trim().to_string()))
            .filter(|s| !s.is_empty())
            .collect();
    }
    raw.split(|c: char| c == ',' || c.is_whitespace() || c == '[' || c == ']' || c == '"')
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .collect()
}

fn choose_mfa_type(choices: &[String]) -> Option<String> {
    for preferred in ["SOFTWARE_TOKEN_MFA", "SMS_MFA"] {
        if choices.iter().any(|c| c == preferred) {
            return Some(preferred.to_string());
        }
    }
    choices.first().cloned()
}

enum ChallengeStep {
    Mfa(MfaChallenge),
    SelectMfa {
        session: String,
        username: String,
        choice: String,
    },
}

fn parse_challenge(body: &Value, email: &str) -> Result<Option<ChallengeStep>, DroneError> {
    let Some(name) = body.get("ChallengeName").and_then(|v| v.as_str()) else {
        return Ok(None);
    };
    let params = body.get("ChallengeParameters");
    let username = params
        .and_then(|p| p.get("USER_ID_FOR_SRP"))
        .and_then(|v| v.as_str())
        .filter(|s| !s.is_empty())
        .unwrap_or(email)
        .to_string();
    let session = || {
        body.get("Session")
            .and_then(|v| v.as_str())
            .filter(|s| !s.is_empty())
            .map(|s| s.to_string())
            .ok_or_else(|| {
                DroneError::rejected(
                    "DroneMobile returned an incomplete verification challenge.",
                )
            })
    };
    match name {
        "SMS_MFA" | "SOFTWARE_TOKEN_MFA" => {
            let destination = params
                .and_then(|p| p.get("CODE_DELIVERY_DESTINATION"))
                .and_then(|v| v.as_str())
                .map(|s| s.to_string());
            Ok(Some(ChallengeStep::Mfa(MfaChallenge {
                challenge_name: name.to_string(),
                session: session()?,
                username,
                destination,
            })))
        }
        "SELECT_MFA_TYPE" => {
            let choices = parse_mfa_choices(params);
            let choice = choose_mfa_type(&choices).ok_or_else(|| {
                DroneError::rejected(
                    "DroneMobile asked to choose a verification method but offered none Homestead supports.",
                )
            })?;
            Ok(Some(ChallengeStep::SelectMfa {
                session: session()?,
                username,
                choice,
            }))
        }
        _ => Err(DroneError::rejected(unsupported_challenge_message(name))),
    }
}

fn select_mfa_payload(session: &str, username: &str, choice: &str) -> Value {
    json!({
        "ChallengeName": "SELECT_MFA_TYPE",
        "ClientId": COGNITO_CLIENT_ID,
        "Session": session,
        "ChallengeResponses": {
            "USERNAME": username,
            "ANSWER": choice,
        },
    })
}

fn parse_mfa_challenge(body: &Value, email: &str) -> Result<Option<MfaChallenge>, DroneError> {
    match parse_challenge(body, email)? {
        Some(ChallengeStep::Mfa(challenge)) => Ok(Some(challenge)),
        Some(ChallengeStep::SelectMfa { .. }) => Err(DroneError::rejected(
            "DroneMobile requested an unsupported sign-in step (SELECT_MFA_TYPE).",
        )),
        None => Ok(None),
    }
}

const B64: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

fn b64_encode(data: &[u8]) -> String {
    let mut out = String::new();
    for chunk in data.chunks(3) {
        let b = [chunk[0], *chunk.get(1).unwrap_or(&0), *chunk.get(2).unwrap_or(&0)];
        let n = ((b[0] as u32) << 16) | ((b[1] as u32) << 8) | b[2] as u32;
        out.push(B64[(n >> 18) as usize & 63] as char);
        out.push(B64[(n >> 12) as usize & 63] as char);
        out.push(if chunk.len() > 1 {
            B64[(n >> 6) as usize & 63] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            B64[n as usize & 63] as char
        } else {
            '='
        });
    }
    out
}

fn sha256_hex(data: &[u8]) -> String {
    let digest = Sha256::digest(data);
    digest.iter().map(|b| format!("{b:02x}")).collect()
}

fn hex_bytes(hex: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(hex.len() / 2);
    let bytes = hex.as_bytes();
    let mut i = 0;
    while i + 1 < bytes.len() {
        let hi = (bytes[i] as char).to_digit(16).unwrap_or(0) as u8;
        let lo = (bytes[i + 1] as char).to_digit(16).unwrap_or(0) as u8;
        out.push((hi << 4) | lo);
        i += 2;
    }
    out
}

fn pad_hex_bigint(value: &BigUint) -> String {
    let mut h = format!("{value:x}");
    if h.len() % 2 == 1 {
        h.insert(0, '0');
    } else if matches!(h.chars().next(), Some('8'..='9' | 'a'..='f' | 'A'..='F')) {
        h.insert_str(0, "00");
    }
    h
}

const COGNITO_N_HEX: &str = concat!(
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1",
    "29024E088A67CC74020BBEA63B139B22514A08798E3404DD",
    "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245",
    "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED",
    "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D",
    "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F",
    "83655D23DCA3AD961C62F356208552BB9ED529077096966D",
    "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B",
    "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9",
    "DE2BCBF6955817183995497CEA956AE515D2261898FA0510",
    "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64",
    "ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7",
    "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6B",
    "F12FFA06D98A0864D87602733EC86A64521F2B18177B200C",
    "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB31",
    "43DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF"
);

fn device_verifier_with_random(
    device_group_key: &str,
    device_key: &str,
    password_random: &[u8; 40],
    salt_random: &[u8; 16],
) -> (String, Value) {
    let device_password = b64_encode(password_random);
    let full_password = format!("{device_group_key}{device_key}:{device_password}");
    let full_password_hash = sha256_hex(full_password.as_bytes());
    let salt = BigUint::from_bytes_be(salt_random);
    let salt_hex = pad_hex_bigint(&salt);
    let x_hex = sha256_hex(&hex_bytes(&format!("{salt_hex}{full_password_hash}")));
    let x = BigUint::parse_bytes(x_hex.as_bytes(), 16).unwrap_or_default();
    let n = BigUint::parse_bytes(COGNITO_N_HEX.as_bytes(), 16).unwrap_or_default();
    let verifier = BigUint::from(2u32).modpow(&x, &n);
    let verifier_hex = pad_hex_bigint(&verifier);
    (
        device_password,
        json!({
            "PasswordVerifier": b64_encode(&hex_bytes(&verifier_hex)),
            "Salt": b64_encode(&hex_bytes(&salt_hex)),
        }),
    )
}

fn generate_device_verifier(device_group_key: &str, device_key: &str) -> (String, Value) {
    let mut password_random = [0u8; 40];
    let mut salt_random = [0u8; 16];
    rand::thread_rng().fill_bytes(&mut password_random);
    rand::thread_rng().fill_bytes(&mut salt_random);
    device_verifier_with_random(
        device_group_key,
        device_key,
        &password_random,
        &salt_random,
    )
}

fn remember_device(
    client: &reqwest::blocking::Client,
    access_token: &str,
    device_key: &str,
    device_group_key: &str,
) -> Result<RememberedDevice, DroneError> {
    let (device_password, verifier_config) =
        generate_device_verifier(device_group_key, device_key);
    cognito_post(
        client,
        "ConfirmDevice",
        &json!({
            "AccessToken": access_token,
            "DeviceKey": device_key,
            "DeviceName": "Homestead",
            "DeviceSecretVerifierConfig": verifier_config,
        }),
        "device",
    )?;
    cognito_post(
        client,
        "UpdateDeviceStatus",
        &json!({
            "AccessToken": access_token,
            "DeviceKey": device_key,
            "DeviceRememberedStatus": "remembered",
        }),
        "device",
    )?;
    Ok(RememberedDevice {
        device_key: device_key.to_string(),
        device_group_key: device_group_key.to_string(),
        device_password,
    })
}

fn finish_auth(
    client: &reqwest::blocking::Client,
    parsed: ParsedAuth,
) -> SignInOutcome {
    let mut device = None;
    let mut remember_warning = None;
    if let Some((device_key, device_group_key)) = parsed.new_device {
        match remember_device(
            client,
            &parsed.session.access_token,
            &device_key,
            &device_group_key,
        ) {
            Ok(d) => device = Some(d),
            Err(_) => {
                remember_warning = Some(
                    "Signed in, but DroneMobile would not remember this computer; a later sign-in may ask for verification again."
                        .to_string(),
                );
            }
        }
    }
    SignInOutcome::Authenticated {
        session: parsed.session,
        device,
        remember_warning,
    }
}

pub fn sign_in(
    client: &reqwest::blocking::Client,
    email: &str,
    password: &str,
) -> Result<SignInOutcome, DroneError> {
    let mut body = cognito_post(
        client,
        "InitiateAuth",
        &sign_in_payload(email, password),
        "sign-in",
    )?;
    // SELECT_MFA_TYPE is answered automatically (preferring the
    // authenticator app), then the resulting SMS/software challenge
    // goes through the normal code-entry UI. Bounded loop: Cognito
    // should need at most one selection step.
    for _ in 0..3 {
        match parse_challenge(&body, email)? {
            Some(ChallengeStep::Mfa(challenge)) => {
                return Ok(SignInOutcome::MfaRequired(challenge));
            }
            Some(ChallengeStep::SelectMfa {
                session,
                username,
                choice,
            }) => {
                crate::hap::tstat_log(&format!(
                    "DroneMobile sign-in: SELECT_MFA_TYPE, choosing {choice}"
                ));
                body = cognito_post(
                    client,
                    "RespondToAuthChallenge",
                    &select_mfa_payload(&session, &username, &choice),
                    "sign-in",
                )?;
            }
            None => break,
        }
    }
    Ok(finish_auth(client, parse_auth_result(&body, None)?))
}

pub fn complete_mfa(
    client: &reqwest::blocking::Client,
    challenge: &MfaChallenge,
    code: &str,
) -> Result<SignInOutcome, DroneError> {
    let code = code.trim();
    if code.len() != 6 || !code.bytes().all(|b| b.is_ascii_digit()) {
        return Err(DroneError::rejected(
            "Enter the 6-digit verification code.",
        ));
    }
    let body = cognito_post(
        client,
        "RespondToAuthChallenge",
        &mfa_payload(challenge, code),
        "mfa",
    )?;
    if let Some(name) = body.get("ChallengeName").and_then(|v| v.as_str()) {
        return Err(DroneError::rejected(unsupported_challenge_message(name)));
    }
    Ok(finish_auth(client, parse_auth_result(&body, None)?))
}

fn refresh_session(
    client: &reqwest::blocking::Client,
    config: &CarConfig,
) -> Result<(AuthSession, Option<RememberedDevice>), DroneError> {
    if config.refresh_token.trim().is_empty() {
        return Err(DroneError::needs_sign_in(
            "DroneMobile sign-in expired. Sign in again in Settings → Car (DroneMobile).",
        ));
    }
    let body = cognito_post(
        client,
        "InitiateAuth",
        &refresh_payload(config),
        "refresh",
    )
    .map_err(|mut e| {
        if e.kind == DroneErrorKind::Rejected {
            e.kind = DroneErrorKind::NeedsSignIn;
        }
        e
    })?;
    if let Some(name) = body.get("ChallengeName").and_then(|v| v.as_str()) {
        return Err(DroneError::needs_sign_in(format!(
            "DroneMobile needs a fresh sign-in ({name}). Sign in again in Settings → Car (DroneMobile)."
        )));
    }
    let parsed = parse_auth_result(&body, Some(&config.refresh_token))?;
    let mut device = config.remembered_device();
    if let Some((device_key, device_group_key)) = parsed.new_device {
        if let Ok(d) = remember_device(
            client,
            &parsed.session.access_token,
            &device_key,
            &device_group_key,
        ) {
            device = Some(d);
        }
    }
    Ok((parsed.session, device))
}

fn value_id(v: Option<&Value>) -> Option<String> {
    match v {
        Some(Value::String(s)) if !s.trim().is_empty() => Some(s.trim().to_string()),
        Some(Value::Number(n)) => Some(n.to_string()),
        _ => None,
    }
}

fn value_f64(v: Option<&Value>) -> Option<f64> {
    match v {
        Some(Value::Number(n)) => n.as_f64().filter(|x| x.is_finite()),
        Some(Value::String(s)) => s.trim().parse::<f64>().ok().filter(|x| x.is_finite()),
        _ => None,
    }
}

fn value_i64(v: Option<&Value>) -> Option<i64> {
    match v {
        Some(Value::Number(n)) => n.as_i64().or_else(|| n.as_f64().map(|x| x as i64)),
        Some(Value::String(s)) => s
            .trim()
            .parse::<i64>()
            .ok()
            .or_else(|| s.trim().parse::<f64>().ok().map(|x| x as i64)),
        _ => None,
    }
}

fn value_bool(v: Option<&Value>) -> Option<bool> {
    match v {
        Some(Value::Bool(b)) => Some(*b),
        Some(Value::Number(n)) => n.as_i64().map(|x| x != 0),
        Some(Value::String(s)) => match s.trim().to_ascii_lowercase().as_str() {
            "true" | "1" | "yes" | "on" => Some(true),
            "false" | "0" | "no" | "off" => Some(false),
            _ => None,
        },
        _ => None,
    }
}

fn value_string(v: Option<&Value>) -> Option<String> {
    v.and_then(|x| x.as_str())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

fn parse_timestamp_ms(v: Option<&Value>) -> Option<i64> {
    match v {
        Some(Value::Number(n)) => {
            let raw = n.as_i64()?;
            // Accept either epoch seconds or milliseconds defensively.
            Some(if raw.abs() < 10_000_000_000 {
                raw.saturating_mul(1000)
            } else {
                raw
            })
        }
        Some(Value::String(s)) => {
            let s = s.trim();
            if let Ok(dt) = chrono::DateTime::parse_from_rfc3339(s) {
                return Some(dt.timestamp_millis());
            }
            if let Ok(dt) = chrono::NaiveDateTime::parse_from_str(s, "%Y-%m-%dT%H:%M:%S%.f") {
                return Some(dt.and_utc().timestamp_millis());
            }
            if let Ok(dt) = chrono::NaiveDateTime::parse_from_str(s, "%Y-%m-%d %H:%M:%S") {
                return Some(dt.and_utc().timestamp_millis());
            }
            None
        }
        _ => None,
    }
}

pub fn parse_vehicle(v: &Value) -> Option<VehicleStatus> {
    let id = value_id(v.get("id").or_else(|| v.get("vehicle_id")))?;
    let lks = v.get("last_known_state");
    let controller = lks.and_then(|x| x.get("controller"));
    let get_lks = |key: &str| lks.and_then(|x| x.get(key));
    let get_controller = |key: &str| controller.and_then(|x| x.get(key));
    Some(VehicleStatus {
        id,
        device_key: value_string(v.get("device_key")),
        name: value_string(v.get("vehicle_name").or_else(|| v.get("name")))
            .unwrap_or_else(|| "Vehicle".to_string()),
        year: value_i64(v.get("vehicle_year").or_else(|| v.get("year"))),
        make: value_string(v.get("vehicle_make").or_else(|| v.get("make"))),
        model: value_string(v.get("vehicle_model").or_else(|| v.get("model"))),
        battery_voltage: value_f64(get_controller("main_battery_voltage")),
        low_battery_flag: value_bool(v.get("low_battery")),
        engine_on: value_bool(get_controller("engine_on")),
        armed: value_bool(get_controller("armed")),
        door_open: value_bool(get_controller("door_open")),
        trunk_open: value_bool(get_controller("trunk_open")),
        hood_open: value_bool(get_controller("hood_open")),
        cabin_temp_c: value_f64(get_controller("current_temperature")),
        updated_at_ms: parse_timestamp_ms(get_lks("timestamp").or_else(|| v.get("last_updated"))),
    })
}

pub fn parse_vehicles(body: &Value) -> Vec<VehicleStatus> {
    body.get("results")
        .and_then(|v| v.as_array())
        .map(|items| items.iter().filter_map(parse_vehicle).collect())
        .unwrap_or_default()
}

enum VehicleGet {
    Ok(Vec<VehicleStatus>),
    Unauthorized,
    Err(DroneError),
}

fn get_vehicles_once(
    client: &reqwest::blocking::Client,
    session: &AuthSession,
) -> VehicleGet {
    let resp = match client
        .get(VEHICLE_URL)
        .header("Authorization", format!("Bearer {}", session.id_token))
        .header("Accept", "application/json")
        .timeout(Duration::from_secs(30))
        .send()
    {
        Ok(r) => r,
        Err(_) => {
            return VehicleGet::Err(DroneError::transient(
                "Could not reach DroneMobile. Check the internet connection.",
            ))
        }
    };
    let status = resp.status().as_u16();
    if status == 401 {
        return VehicleGet::Unauthorized;
    }
    if status == 429 {
        return VehicleGet::Err(DroneError::transient(
            "DroneMobile is rate-limiting status checks. The tile will retry later.",
        ));
    }
    if status >= 500 {
        return VehicleGet::Err(DroneError::transient(
            "DroneMobile's status service is unavailable right now.",
        ));
    }
    if status != 200 {
        return VehicleGet::Err(DroneError::transient(format!(
            "DroneMobile status check failed (HTTP {status})."
        )));
    }
    match resp.json::<Value>() {
        Ok(body) => VehicleGet::Ok(parse_vehicles(&body)),
        Err(_) => VehicleGet::Err(DroneError::transient(
            "DroneMobile returned an unreadable status response.",
        )),
    }
}

/// Fetch cached vehicle status only. A 401 causes exactly one refresh
/// and one retry; a dead refresh token becomes NeedsSignIn, never a loop.
pub fn fetch_vehicles(
    client: &reqwest::blocking::Client,
    stored: &CarConfig,
    session: Option<AuthSession>,
) -> Result<FetchOutcome, DroneError> {
    let mut config = stored.clone();
    let mut session = match session {
        Some(s) if s.is_fresh(now_ms()) => s,
        _ => {
            let (s, device) = refresh_session(client, &config)?;
            config.refresh_token = s.refresh_token.clone();
            config.set_remembered_device(device);
            s
        }
    };

    match get_vehicles_once(client, &session) {
        VehicleGet::Ok(vehicles) => Ok(FetchOutcome {
            session,
            config,
            vehicles,
        }),
        VehicleGet::Err(e) => Err(e),
        VehicleGet::Unauthorized => {
            let (s, device) = refresh_session(client, &config)?;
            config.refresh_token = s.refresh_token.clone();
            config.set_remembered_device(device);
            session = s;
            match get_vehicles_once(client, &session) {
                VehicleGet::Ok(vehicles) => Ok(FetchOutcome {
                    session,
                    config,
                    vehicles,
                }),
                VehicleGet::Unauthorized => Err(DroneError::needs_sign_in(
                    "DroneMobile rejected the renewed sign-in. Sign in again in Settings → Car (DroneMobile).",
                )),
                VehicleGet::Err(e) => Err(e),
            }
        }
    }
}

/// How old the cached reading may be before the automatic wake
/// fires (v2.0.10): 2 hours. Worst case ~12 wakes/day ≈ 360/month
/// against DroneMobile's community-reported ~500 commands/month
/// allowance; manual and launch wakes are extra.
pub const AUTO_WAKE_STALE_MS: i64 = 2 * 60 * 60 * 1000;
/// Launch wake is skipped when the cached reading is this fresh
/// (another client just woke the car): 5 minutes.
pub const LAUNCH_WAKE_FRESH_MS: i64 = 5 * 60 * 1000;
/// After sending DEVICE_STATUS, re-read cached status this often…
pub const FORCED_WAIT_POLL_SECS: u64 = 5;
/// …for at most this many checks (~60 s) waiting for the vehicle
/// timestamp to advance.
pub const FORCED_WAIT_CHECKS: usize = 12;

/// Automatic 2-hour wake decision: only when the cached vehicle
/// timestamp is already older than 2 hours. This stale check is the
/// dedupe across Shawn's Windows + Mac installs and the official
/// app — whoever woke the car recently makes the reading fresh and
/// every other client skips. A missing timestamp counts as stale
/// (the caller also rate-limits wake attempts to one per 2 hours).
pub fn should_auto_wake(updated_at_ms: Option<i64>, now_ms: i64) -> bool {
    match updated_at_ms {
        Some(updated) => now_ms - updated >= AUTO_WAKE_STALE_MS,
        None => true,
    }
}

/// Launch wake decision: wake once per app launch unless the cached
/// reading is under 5 minutes old (simultaneous Windows+Mac boot, or
/// the official app just refreshed).
pub fn should_launch_wake(updated_at_ms: Option<i64>, now_ms: i64) -> bool {
    match updated_at_ms {
        Some(updated) => now_ms - updated >= LAUNCH_WAKE_FRESH_MS,
        None => true,
    }
}

/// Did the vehicle report again after the wake command?
pub fn timestamp_advanced(pre_ms: Option<i64>, new_ms: Option<i64>) -> bool {
    match (pre_ms, new_ms) {
        (Some(pre), Some(new)) => new > pre,
        (None, Some(_)) => true,
        _ => false,
    }
}

fn device_status_payload(vehicle_device_key: &str) -> Value {
    // device_type "2" is the DroneMobile controller module, per
    // the reference client (field-verified v2.0.10).
    json!({
        "device_key": vehicle_device_key,
        "command": "DEVICE_STATUS",
        "device_type": "2",
    })
}

/// Vehicle commands Shawn approved 2026-12-15 (lock, unlock,
/// remote start/stop, trunk). Deliberately NO panic/aux/
/// location, and no hood command exists (sensor-only).
/// device_type "1" (vehicle) for these, per the reference
/// client; DEVICE_STATUS alone uses "2" (controller).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CarCommand {
    Lock,
    Unlock,
    RemoteStart,
    RemoteStop,
    OpenTrunk,
}

impl CarCommand {
    pub fn api_name(self) -> &'static str {
        match self {
            CarCommand::Lock => "ARM",
            CarCommand::Unlock => "DISARM",
            CarCommand::RemoteStart => "REMOTE_START",
            CarCommand::RemoteStop => "REMOTE_STOP",
            CarCommand::OpenTrunk => "TRUNK",
        }
    }
    pub fn label(self) -> &'static str {
        match self {
            CarCommand::Lock => "Lock",
            CarCommand::Unlock => "Unlock",
            CarCommand::RemoteStart => "Remote start",
            CarCommand::RemoteStop => "Stop engine",
            CarCommand::OpenTrunk => "Open trunk",
        }
    }
}

fn car_command_payload(vehicle_device_key: &str, cmd: CarCommand) -> Value {
    json!({
        "device_key": vehicle_device_key,
        "command": cmd.api_name(),
        "device_type": "1",
    })
}

enum CommandSend {
    Sent,
    Unauthorized,
    Err(DroneError),
}

fn command_error(status: u16, body: &Value) -> DroneError {
    // Command failures come back as {parsed: {detail: ...}} (424) or
    // a plain detail/message; surface the safe text only.
    let detail = body
        .get("parsed")
        .and_then(|p| p.get("detail"))
        .and_then(|d| d.as_str())
        .or_else(|| body.get("detail").and_then(|d| d.as_str()))
        .or_else(|| body.get("message").and_then(|d| d.as_str()))
        .map(|s| s.trim())
        .filter(|s| !s.is_empty());
    match (status, detail) {
        (429, _) => DroneError::transient(
            "DroneMobile is rate-limiting commands. Try again later.",
        ),
        (_, Some(detail)) => {
            DroneError::transient(format!("DroneMobile refused the command: {detail}"))
        }
        (424, None) => DroneError::transient(
            "DroneMobile could not reach the car.",
        ),
        (s, None) if s >= 500 => DroneError::transient(
            "DroneMobile's command service is unavailable right now.",
        ),
        (s, None) => DroneError::transient(format!(
            "DroneMobile command failed (HTTP {s})."
        )),
    }
}

fn send_device_status_once(
    client: &reqwest::blocking::Client,
    session: &AuthSession,
    vehicle_device_key: &str,
) -> CommandSend {
    send_command_once(client, session, &device_status_payload(vehicle_device_key))
}

fn send_command_once(
    client: &reqwest::blocking::Client,
    session: &AuthSession,
    payload: &Value,
) -> CommandSend {
    let resp = match client
        .post(COMMAND_URL)
        .header("Authorization", format!("Bearer {}", session.id_token))
        .header("Accept", "application/json")
        .json(payload)
        .timeout(Duration::from_secs(30))
        .send()
    {
        Ok(r) => r,
        Err(_) => {
            return CommandSend::Err(DroneError::transient(
                "Could not reach DroneMobile. Check the internet connection.",
            ))
        }
    };
    let status = resp.status().as_u16();
    if status == 200 {
        return CommandSend::Sent;
    }
    if status == 401 {
        return CommandSend::Unauthorized;
    }
    let body: Value = resp.json().unwrap_or_else(|_| json!({}));
    CommandSend::Err(command_error(status, &body))
}

pub struct ForcedOutcome {
    pub fetch: FetchOutcome,
    /// True when the vehicle timestamp advanced past the pre-command
    /// reading within the wait window; false on timeout (the fetch
    /// still carries the last known values).
    pub advanced: bool,
}

fn selected_vehicle<'a>(
    vehicles: &'a [VehicleStatus],
    vehicle_id: Option<&str>,
) -> Option<&'a VehicleStatus> {
    vehicle_id
        .and_then(|id| vehicles.iter().find(|v| v.id == id))
        .or_else(|| vehicles.first())
}

/// Poll `fetch_ts` until the timestamp advances past `pre_ms` or the
/// check budget runs out. Split out with injected fetch/sleep so the
/// wait logic is unit-testable without network or real delays.
fn wait_for_advance<F, S>(
    pre_ms: Option<i64>,
    checks: usize,
    mut fetch_ts: F,
    mut sleep: S,
) -> Result<bool, DroneError>
where
    F: FnMut() -> Result<Option<i64>, DroneError>,
    S: FnMut(),
{
    for _ in 0..checks {
        sleep();
        if timestamp_advanced(pre_ms, fetch_ts()?) {
            return Ok(true);
        }
    }
    Ok(false)
}

/// True forced refresh (v2.0.10): read cached status, send ONE
/// DEVICE_STATUS command to the selected vehicle, then re-read the
/// cached status every ~5 s for up to ~60 s until the vehicle
/// timestamp advances. A 401 on the command causes exactly one token
/// refresh and one command retry, mirroring fetch_vehicles. This is
/// the only command Homestead ever sends — no lock/start/trunk.
pub fn forced_refresh(
    client: &reqwest::blocking::Client,
    stored: &CarConfig,
    session: Option<AuthSession>,
    vehicle_id: Option<&str>,
) -> Result<ForcedOutcome, DroneError> {
    let mut outcome = fetch_vehicles(client, stored, session)?;
    let vehicle = selected_vehicle(&outcome.vehicles, vehicle_id).ok_or_else(|| {
        DroneError::transient("DroneMobile returned no vehicle to refresh.")
    })?;
    let pre_ms = vehicle.updated_at_ms;
    let device_key = vehicle.device_key.clone().ok_or_else(|| {
        DroneError::transient(
            "DroneMobile did not provide a device key for this vehicle, so it cannot be woken.",
        )
    })?;

    match send_device_status_once(client, &outcome.session, &device_key) {
        CommandSend::Sent => {}
        CommandSend::Err(e) => return Err(e),
        CommandSend::Unauthorized => {
            // One refresh + one retry, same discipline as the GET.
            outcome = fetch_vehicles(client, &outcome.config, None)?;
            match send_device_status_once(client, &outcome.session, &device_key) {
                CommandSend::Sent => {}
                CommandSend::Err(e) => return Err(e),
                CommandSend::Unauthorized => {
                    return Err(DroneError::needs_sign_in(
                        "DroneMobile rejected the renewed sign-in. Sign in again in Settings → Car (DroneMobile).",
                    ))
                }
            }
        }
    }

    // Wait for the car to report. Each re-read is a cached-status
    // GET (free); only the command above counts against the
    // monthly allowance. Keep the freshest outcome either way.
    let mut latest = outcome;
    let advanced = {
        let mut fetch_ts = || -> Result<Option<i64>, DroneError> {
            let next = fetch_vehicles(client, &latest.config, Some(latest.session.clone()))?;
            let ts = selected_vehicle(&next.vehicles, vehicle_id)
                .and_then(|v| v.updated_at_ms);
            latest = next;
            Ok(ts)
        };
        wait_for_advance(pre_ms, FORCED_WAIT_CHECKS, &mut fetch_ts, || {
            std::thread::sleep(Duration::from_secs(FORCED_WAIT_POLL_SECS));
        })
        .map_err(|mut e| { e.wake_sent = true; e })?
    };
    Ok(ForcedOutcome {
        fetch: latest,
        advanced,
    })
}


/// Send one approved vehicle command, then a DEVICE_STATUS
/// wake, then wait for the vehicle timestamp to advance so
/// the tile shows the resulting state. 401 -> one refresh +
/// one retry of the command. Each command (and the wake)
/// counts against the monthly cellular allowance.
pub fn send_car_command(
    client: &reqwest::blocking::Client,
    stored: &CarConfig,
    session: Option<AuthSession>,
    vehicle_id: Option<&str>,
    cmd: CarCommand,
) -> Result<ForcedOutcome, DroneError> {
    let mut outcome = fetch_vehicles(client, stored, session)?;
    let vehicle = selected_vehicle(&outcome.vehicles, vehicle_id).ok_or_else(|| {
        DroneError::transient("DroneMobile returned no vehicle to command.")
    })?;
    let pre_ms = vehicle.updated_at_ms;
    let device_key = vehicle.device_key.clone().ok_or_else(|| {
        DroneError::transient(
            "DroneMobile did not provide a device key for this vehicle, so it cannot be commanded.",
        )
    })?;
    let payload = car_command_payload(&device_key, cmd);
    match send_command_once(client, &outcome.session, &payload) {
        CommandSend::Sent => {}
        CommandSend::Err(e) => return Err(e),
        CommandSend::Unauthorized => {
            outcome = fetch_vehicles(client, &outcome.config, None)?;
            match send_command_once(client, &outcome.session, &payload) {
                CommandSend::Sent => {}
                CommandSend::Err(e) => return Err(e),
                CommandSend::Unauthorized => {
                    return Err(DroneError::needs_sign_in(
                        "DroneMobile rejected the renewed sign-in. Sign in again in Settings → Car (DroneMobile).",
                    ))
                }
            }
        }
    }
    // Wake for a fresh report so the tile reflects the command.
    let _ = send_device_status_once(client, &outcome.session, &device_key);
    let mut latest = outcome;
    let advanced = {
        let mut fetch_ts = || -> Result<Option<i64>, DroneError> {
            let next = fetch_vehicles(client, &latest.config, Some(latest.session.clone()))?;
            let ts = selected_vehicle(&next.vehicles, vehicle_id)
                .and_then(|v| v.updated_at_ms);
            latest = next;
            Ok(ts)
        };
        wait_for_advance(pre_ms, FORCED_WAIT_CHECKS, &mut fetch_ts, || {
            std::thread::sleep(Duration::from_secs(FORCED_WAIT_POLL_SECS));
        })
        .map_err(|mut e| { e.wake_sent = true; e })?
    };
    Ok(ForcedOutcome {
        fetch: latest,
        advanced,
    })
}

/// Segments in the Car tile's battery voltage gauge.
pub const VOLTAGE_GAUGE_SEGMENTS: usize = 14;

/// Colour zone for the voltage gauge, by resting-voltage health.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum VoltageGaugeZone {
    /// 11.6 V and below (DroneMobile's own red zone).
    Red,
    /// Above 11.6 V but below 12.0 V.
    Orange,
    /// 12.0 V and beyond, including charging voltage.
    Green,
}

/// Map a battery voltage to (lit segments, colour zone) for the
/// tile's segmented gauge. The fill is a state-of-charge-ish
/// curve over 11.0 V (empty) to 12.7 V (full resting charge),
/// clamped at both ends, so engine-running charging voltage
/// (~13.8-14.4 V) simply pegs the gauge full. The curve is
/// nonlinear (power 1.6) because resting voltage falls off
/// faster than charge at the low end: 11.5 V lights ~2 of 14
/// segments, matching the DroneMobile app's own readout.
pub fn voltage_gauge(voltage: f64) -> (usize, VoltageGaugeZone) {
    // Zone boundaries match the DroneMobile app's scheme:
    // red <= 11.6 V, orange < 12.0 V, green >= 12.0 V. (The
    // separate low-battery warning still uses the API flag or
    // <= 11.8 V; the gauge colours are their own scale.)
    let zone = if voltage <= 11.6 {
        VoltageGaugeZone::Red
    } else if voltage < 12.0 {
        VoltageGaugeZone::Orange
    } else {
        VoltageGaugeZone::Green
    };
    let frac = ((voltage - 11.0) / (12.7 - 11.0)).clamp(0.0, 1.0);
    let lit = (frac.powf(1.6) * VOLTAGE_GAUGE_SEGMENTS as f64).round() as usize;
    (lit.min(VOLTAGE_GAUGE_SEGMENTS), zone)
}


/// Warning for a battery too low to reliably crank, or None.
/// Cold weather cuts cranking power further, so mention the
/// outside temperature when the weather reading is available.
pub fn jump_start_warning(voltage: f64, outside_temp_f: Option<f64>) -> Option<String> {
    if voltage > JUMP_START_VOLTAGE {
        return None;
    }
    Some(match outside_temp_f {
        Some(t) if t <= 32.0 => format!(
            "⚠ Likely needs a jump start — and it's {t:.0}°F out, which makes cranking even harder."
        ),
        Some(t) if t < 50.0 => format!(
            "⚠ Likely needs a jump start — the cold ({t:.0}°F) makes cranking harder."
        ),
        _ => "⚠ Likely needs a jump start.".to_string(),
    })
}

/// Colour zone for a temperature gauge.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TempGaugeZone {
    Blue,
    Green,
    Orange,
    Red,
}

/// Map a cabin temperature (°F) to (lit segments, colour zone)
/// for the tile's segmented gauge: linear fill 0 °F (empty) to
/// 120 °F (full), clamped — a parked summer cabin past 120 °F
/// simply pegs full. Zones: blue below 50 °F, green 50-85 °F,
/// orange above 85 °F up to 105 °F, red above 105 °F.
pub fn cabin_temp_gauge(temp_f: f64) -> (usize, TempGaugeZone) {
    let zone = if temp_f < 50.0 {
        TempGaugeZone::Blue
    } else if temp_f <= 85.0 {
        TempGaugeZone::Green
    } else if temp_f <= 105.0 {
        TempGaugeZone::Orange
    } else {
        TempGaugeZone::Red
    };
    let frac = (temp_f / 120.0).clamp(0.0, 1.0);
    let lit = (frac * VOLTAGE_GAUGE_SEGMENTS as f64).round() as usize;
    (lit.min(VOLTAGE_GAUGE_SEGMENTS), zone)
}


/// Shared temperature gradient (v2.0.11 patch): normalized
/// position 0 (cold) to 1 (hot) -> RGB, blue -> cyan ->
/// green -> yellow -> orange -> red. BOTH temperature
/// gauges (Car cabin 0-120 °F, Thermostat indoor 40-100 °F)
/// colour each lit segment by its position on this one
/// gradient, so the bar reads as a thermometer and the
/// colouring is consistent between tiles (relative to each
/// gauge's scale). The voltage gauge keeps its DroneMobile
/// red/orange/green zones.
pub fn temp_gradient_rgb(frac: f64) -> (u8, u8, u8) {
    const STOPS: [(f64, (u8, u8, u8)); 6] = [
        (0.0, (0x25, 0x63, 0xeb)),  // blue
        (0.25, (0x06, 0xb6, 0xd4)), // cyan
        (0.5, (0x22, 0xc5, 0x5e)),  // green
        (0.7, (0xea, 0xb3, 0x08)),  // yellow
        (0.85, (0xf9, 0x73, 0x16)), // orange
        (1.0, (0xf4, 0x3f, 0x5e)),  // red
    ];
    let f = frac.clamp(0.0, 1.0);
    for w in STOPS.windows(2) {
        let (f0, c0) = w[0];
        let (f1, c1) = w[1];
        if f <= f1 {
            let t = if f1 > f0 { (f - f0) / (f1 - f0) } else { 0.0 };
            let mix = |a: u8, b: u8| (a as f64 + (b as f64 - a as f64) * t).round() as u8;
            return (mix(c0.0, c1.0), mix(c0.1, c1.1), mix(c0.2, c1.2));
        }
    }
    STOPS[5].1
}

pub fn cabin_temp_f(temp_c: f64) -> f64 {
    temp_c * 9.0 / 5.0 + 32.0
}

/// Car data older than this renders stale (dimmed, "as of"):
/// 30 min (2027-01-01 field mismatch: hour-old driving data —
/// 14.4 V charging, unlocked — read as current after parking).
pub const CAR_STALE_MS: i64 = 30 * 60 * 1000;

/// Stale is about the car's data timestamp, not when we fetched
/// DroneMobile's cache. Unknown data time counts as stale.
pub fn car_data_stale(updated_at_ms: Option<i64>, now_ms: i64) -> bool {
    match updated_at_ms {
        Some(u) => now_ms - u > CAR_STALE_MS,
        None => true,
    }
}

pub fn car_data_age_min(updated_at_ms: Option<i64>, now_ms: i64) -> Option<i64> {
    updated_at_ms.map(|u| ((now_ms - u) / 60_000).max(0))
}

/// Presence wake anti-spam (2027-01-02): a deliberate open
/// (tray reopen / Companion Home) with stale data wakes the
/// car regardless of the periodic spacing — the user is
/// looking at stale data NOW. Only a 10 min anti-spam gate
/// stops open/close flapping from burning DroneMobile's
/// ~500/month allowance; a wake that produced a fresh report
/// clears staleness anyway, so repeat opens only spend when
/// the car still has not reported.
pub const PRESENCE_WAKE_ANTI_SPAM_MS: i64 = 10 * 60 * 1000;
pub fn should_open_wake(updated_at_ms: Option<i64>, now_ms: i64,
                        last_wake_age_ms: Option<i64>) -> bool {
    car_data_stale(updated_at_ms, now_ms)
        && last_wake_age_ms
            .map(|a| a >= PRESENCE_WAKE_ANTI_SPAM_MS).unwrap_or(true)
}

/// Periodic stale-wake spacing (2027-01-02): the configured
/// spacing (default 2 h) applies while nobody is looking.
/// While a viewer is present (window on screen or a widget
/// host polling — Picket), spacing is capped at 1 h so stale
/// data on a watched screen is acted on within the hour, not
/// labelled for two. Budget: viewer-present worst case is
/// 1 wake/hour of actual viewing; even 8 viewing-hours/day
/// with a car that never reports is ~240/month, inside the
/// ~500/month allowance alongside presence/manual wakes, and
/// a reporting car clears staleness and spends nothing.
/// Configured 0 (Off) stays off.
pub fn effective_wake_spacing_secs(configured_hours: u64,
                                   viewer_present: bool) -> Option<u64> {
    if configured_hours == 0 { return None; }
    let secs = configured_hours * 3600;
    Some(if viewer_present { secs.min(3600) } else { secs })
}

/// Seconds until the next periodic stale wake is allowed;
/// None when automatic wake is off, Some(0) when due now.
pub fn next_wake_in_secs(configured_hours: u64, viewer_present: bool,
                         last_wake_age_secs: Option<u64>) -> Option<u64> {
    let spacing = effective_wake_spacing_secs(configured_hours, viewer_present)?;
    Some(match last_wake_age_secs {
        None => 0,
        Some(age) => spacing.saturating_sub(age),
    })
}

fn clock_label(ms: i64) -> String {
    chrono::DateTime::from_timestamp_millis(ms)
        .map(|t| t.with_timezone(&chrono::Local).format("%-I:%M %p").to_string())
        .unwrap_or_default()
}

/// Freshness label naming BOTH clocks plainly: when the car
/// last reported (the data's age) vs when we last checked
/// DroneMobile's cache (not a car report). Stale data leads
/// with "Stale" so it cannot read as current.
pub fn car_data_label(
    updated_at_ms: Option<i64>,
    fetched_ms: Option<i64>,
    now_ms: i64,
) -> String {
    match updated_at_ms {
        Some(u) => {
            let checked = match fetched_ms {
                Some(f) if f - u > 15 * 60 * 1000 =>
                    format!(" · checked DroneMobile {}", clock_label(f)),
                _ => String::new(),
            };
            if car_data_stale(updated_at_ms, now_ms) {
                format!("⚠ Stale — car last reported {} ({}){checked}",
                    clock_label(u), updated_ago(u, now_ms))
            } else {
                format!("Car reported {} · {}{checked}",
                    updated_ago(u, now_ms), clock_label(u))
            }
        }
        None => match fetched_ms {
            Some(f) => format!("⚠ Stale — car report time unknown · checked DroneMobile {}", clock_label(f)),
            None => "⚠ Stale — car report time unknown".to_string(),
        },
    }
}

/// "As of 5:28 PM: " prefix for stale status facts (lock,
/// engine, panels) so they never read as current fact.
pub fn car_as_of_prefix(updated_at_ms: Option<i64>, now_ms: i64) -> String {
    if !car_data_stale(updated_at_ms, now_ms) { return String::new(); }
    match updated_at_ms {
        Some(u) => format!("As of {}: ", clock_label(u)),
        None => "Last known: ".to_string(),
    }
}

pub fn updated_ago(updated_at_ms: i64, now_ms: i64) -> String {
    let secs = ((now_ms - updated_at_ms) / 1000).max(0);
    if secs < 60 {
        "just now".to_string()
    } else if secs < 3600 {
        let mins = secs / 60;
        format!("{mins} min ago")
    } else if secs < 86_400 {
        let hours = secs / 3600;
        format!("{hours} hr ago")
    } else {
        let days = secs / 86_400;
        if days == 1 {
            "1 day ago".to_string()
        } else {
            format!("{days} days ago")
        }
    }
}


#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sign_in_payload_omits_device_key() {
        let payload = sign_in_payload("driver@example.com", "secret");
        assert_eq!(payload["AuthFlow"], "USER_PASSWORD_AUTH");
        assert_eq!(payload["AuthParameters"]["USERNAME"], "driver@example.com");
        assert!(payload["AuthParameters"].get("DEVICE_KEY").is_none());
    }

    #[test]
    fn mfa_payload_uses_internal_username_and_right_code_key() {
        let challenge = MfaChallenge {
            challenge_name: "SOFTWARE_TOKEN_MFA".into(),
            session: "session".into(),
            username: "internal-user".into(),
            destination: None,
        };
        let payload = mfa_payload(&challenge, "123456");
        assert_eq!(payload["ChallengeResponses"]["USERNAME"], "internal-user");
        assert_eq!(
            payload["ChallengeResponses"]["SOFTWARE_TOKEN_MFA_CODE"],
            "123456"
        );
        assert!(payload["ChallengeResponses"].get("SMS_MFA_CODE").is_none());
    }

    #[test]
    fn refresh_payload_includes_remembered_device_key() {
        let config = CarConfig {
            email: "driver@example.com".into(),
            refresh_token: "refresh".into(),
            device_key: Some("device-key".into()),
            ..Default::default()
        };
        let payload = refresh_payload(&config);
        assert_eq!(payload["AuthFlow"], "REFRESH_TOKEN_AUTH");
        assert_eq!(payload["AuthParameters"]["DEVICE_KEY"], "device-key");
    }

    #[test]
    fn parse_mfa_challenge_prefers_user_id_for_srp() {
        let body = json!({
            "ChallengeName": "SMS_MFA",
            "Session": "opaque",
            "ChallengeParameters": {
                "USER_ID_FOR_SRP": "internal-user",
                "CODE_DELIVERY_DESTINATION": "+1 ***-***-1234"
            }
        });
        let challenge = parse_mfa_challenge(&body, "driver@example.com")
            .unwrap()
            .unwrap();
        assert_eq!(challenge.username, "internal-user");
        assert!(challenge.is_sms());
    }

    #[test]
    fn parse_auth_keeps_old_refresh_when_omitted() {
        let body = json!({
            "AuthenticationResult": {
                "AccessToken": "access",
                "IdToken": "id",
                "ExpiresIn": 3600,
                "NewDeviceMetadata": {
                    "DeviceKey": "device",
                    "DeviceGroupKey": "group"
                }
            }
        });
        let parsed = parse_auth_result(&body, Some("old-refresh")).unwrap();
        assert_eq!(parsed.session.refresh_token, "old-refresh");
        assert_eq!(parsed.new_device, Some(("device".into(), "group".into())));
    }

    #[test]
    fn device_verifier_is_deterministic_with_fixed_randomness() {
        let (password, config) =
            device_verifier_with_random("group", "device", &[7u8; 40], &[9u8; 16]);
        let (password2, config2) =
            device_verifier_with_random("group", "device", &[7u8; 40], &[9u8; 16]);
        assert_eq!(password, password2);
        assert_eq!(config, config2);
        assert!(config["PasswordVerifier"].as_str().unwrap().len() > 100);
        assert!(config["Salt"].as_str().unwrap().len() >= 20);
    }

    #[test]
    fn parse_vehicle_fixture() {
        let body = json!({
            "results": [{
                "id": 12345,
                "vehicle_name": "Daily",
                "vehicle_year": "2021",
                "vehicle_make": "Honda",
                "vehicle_model": "Accord",
                "low_battery": true,
                "last_known_state": {
                    "timestamp": "2026-12-15T20:38:00Z",
                    "controller": {
                        "engine_on": false,
                        "armed": true,
                        "door_open": false,
                        "trunk_open": false,
                        "hood_open": true,
                        "main_battery_voltage": 11.6,
                        "current_temperature": 25.0
                    }
                }
            }]
        });
        let vehicles = parse_vehicles(&body);
        assert_eq!(vehicles.len(), 1);
        let v = &vehicles[0];
        assert_eq!(v.id, "12345");
        assert_eq!(v.display_name(), "Daily (2021 Honda Accord)");
        assert_eq!(v.battery_voltage, Some(11.6));
        assert_eq!(v.low_battery(), Some(true));
        assert_eq!(v.armed, Some(true));
        assert_eq!(v.hood_open, Some(true));
        assert_eq!(cabin_temp_f(v.cabin_temp_c.unwrap()), 77.0);
    }

    #[test]
    fn display_name_drops_redundant_vehicle_name() {
        let v = VehicleStatus {
            name: "Honda Accord".to_string(),
            year: Some(2022),
            make: Some("Honda".to_string()),
            model: Some("Accord".to_string()),
            ..Default::default()
        };
        assert_eq!(v.display_name(), "2022 Honda Accord");
    }


    #[test]
    fn voltage_gauge_mapping() {
        use VoltageGaugeZone::*;
        // Empty at/below 11.0 V, red zone.
        assert_eq!(voltage_gauge(11.0), (0, Red));
        assert_eq!(voltage_gauge(10.4), (0, Red));
        // 11.5 V lights ~2 segments, like the DroneMobile app.
        assert_eq!(voltage_gauge(11.5), (2, Red));
        // DroneMobile zone boundaries: red <= 11.6 V, orange
        // above that, green >= 12.0 V.
        assert_eq!(voltage_gauge(11.6).1, Red);
        assert_eq!(voltage_gauge(11.7).1, Orange);
        assert_eq!(voltage_gauge(11.9).1, Orange);
        assert_eq!(voltage_gauge(12.0), (6, Green));
        assert_eq!(voltage_gauge(12.4), (10, Green));
        // Full at 12.7 V and pegged full at charging voltage.
        assert_eq!(voltage_gauge(12.7), (14, Green));
        assert_eq!(voltage_gauge(14.4), (14, Green));
    }

    #[test]
    fn jump_start_warning_thresholds() {
        assert_eq!(jump_start_warning(11.1, Some(20.0)), None);
        assert_eq!(
            jump_start_warning(11.0, None).as_deref(),
            Some("⚠ Likely needs a jump start.")
        );
        assert!(jump_start_warning(10.8, Some(28.0))
            .unwrap()
            .contains("28°F out"));
        assert!(jump_start_warning(10.8, Some(45.0))
            .unwrap()
            .contains("cold (45°F)"));
        assert_eq!(
            jump_start_warning(10.8, Some(70.0)).as_deref(),
            Some("⚠ Likely needs a jump start.")
        );
    }


#[test]
    fn temp_gradient_stops() {
        assert_eq!(temp_gradient_rgb(0.0), (0x25, 0x63, 0xeb)); // blue
        assert_eq!(temp_gradient_rgb(0.5), (0x22, 0xc5, 0x5e)); // green
        assert_eq!(temp_gradient_rgb(1.0), (0xf4, 0x3f, 0x5e)); // red
        // Clamping.
        assert_eq!(temp_gradient_rgb(-1.0), temp_gradient_rgb(0.0));
        assert_eq!(temp_gradient_rgb(2.0), temp_gradient_rgb(1.0));
        // Hue progression: blue channel falls, red rises overall.
        let cold = temp_gradient_rgb(0.1);
        let mid = temp_gradient_rgb(0.5);
        let hot = temp_gradient_rgb(0.95);
        assert!(cold.2 > mid.2 && mid.2 > hot.2);
        assert!(hot.0 > mid.0 && mid.0 >= cold.0);
        // Midpoint of blue->cyan interpolates.
        let q = temp_gradient_rgb(0.125);
        assert!(q.2 > 0xd4 && q.2 < 0xeb);
    }

    #[test]
    fn cabin_temp_gauge_mapping() {
        use TempGaugeZone::*;
        assert_eq!(cabin_temp_gauge(0.0), (0, Blue));
        assert_eq!(cabin_temp_gauge(32.0), (4, Blue));
        assert_eq!(cabin_temp_gauge(49.9).1, Blue);
        assert_eq!(cabin_temp_gauge(50.0).1, Green);
        assert_eq!(cabin_temp_gauge(72.0), (8, Green));
        assert_eq!(cabin_temp_gauge(85.0).1, Green);
        assert_eq!(cabin_temp_gauge(90.0), (11, Orange));
        assert_eq!(cabin_temp_gauge(105.0).1, Orange);
        assert_eq!(cabin_temp_gauge(110.0), (13, Red));
        // Parked summer cabin: clamped full.
        assert_eq!(cabin_temp_gauge(130.0), (14, Red));
    }

    #[test]
    fn low_battery_falls_back_to_voltage_threshold() {
        let mut v = parse_vehicle(&json!({
            "id": "1",
            "last_known_state": {"controller": {"main_battery_voltage": 11.8}}
        }))
        .unwrap();
        assert_eq!(v.low_battery(), Some(true));
        v.battery_voltage = Some(12.6);
        assert_eq!(v.low_battery(), Some(false));
        v.low_battery_flag = Some(true);
        assert_eq!(v.low_battery(), Some(true));
        v.low_battery_flag = Some(false);
        v.battery_voltage = Some(11.6);
        assert_eq!(v.low_battery(), Some(true));
    }

    #[test]
    fn cognito_request_has_single_amz_content_type() {
        // Regression: .json() before .header() sent two Content-Type
        // headers (application/json + application/x-amz-json-1.1).
        let client = reqwest::blocking::Client::new();
        let req = cognito_request(&client, "InitiateAuth", &json!({"a": 1}))
            .build()
            .unwrap();
        let types: Vec<_> = req.headers().get_all("content-type").iter().collect();
        assert_eq!(types.len(), 1);
        assert_eq!(types[0], "application/x-amz-json-1.1");
        assert_eq!(req.headers()["accept"], "*/*");
        assert!(req.headers()["user-agent"]
            .to_str()
            .unwrap()
            .starts_with("Homestead/"));
    }

    #[test]
    fn select_mfa_type_prefers_software_token() {
        let body = json!({
            "ChallengeName": "SELECT_MFA_TYPE",
            "Session": "opaque",
            "ChallengeParameters": {
                "USER_ID_FOR_SRP": "internal-user",
                "MFAS_CAN_CHOOSE": "[\"SMS_MFA\",\"SOFTWARE_TOKEN_MFA\"]"
            }
        });
        match parse_challenge(&body, "driver@example.com").unwrap() {
            Some(ChallengeStep::SelectMfa {
                username, choice, ..
            }) => {
                assert_eq!(username, "internal-user");
                assert_eq!(choice, "SOFTWARE_TOKEN_MFA");
            }
            _ => panic!("expected SelectMfa step"),
        }
        let payload = select_mfa_payload("s", "internal-user", "SOFTWARE_TOKEN_MFA");
        assert_eq!(payload["ChallengeResponses"]["ANSWER"], "SOFTWARE_TOKEN_MFA");
    }

    #[test]
    fn select_mfa_type_sms_only_and_loose_format() {
        let params = json!({"MFAS_CAN_CHOOSE": "SMS_MFA"});
        assert_eq!(
            choose_mfa_type(&parse_mfa_choices(Some(&params))),
            Some("SMS_MFA".to_string())
        );
        assert_eq!(choose_mfa_type(&[]), None);
    }

    #[test]
    fn mfa_setup_and_new_password_messages_point_to_app() {
        for name in ["MFA_SETUP", "NEW_PASSWORD_REQUIRED"] {
            let body = json!({"ChallengeName": name, "Session": "opaque"});
            let err = parse_challenge(&body, "driver@example.com")
                .err()
                .unwrap();
            assert!(err.message.contains("DroneMobile app"), "{}", err.message);
        }
    }

    #[test]
    fn non_json_body_reports_safe_metadata_only() {
        let err = decode_cognito_body(200, "text/html", "", b"<html>secret</html>")
            .unwrap_err();
        assert!(err.contains("HTTP 200"), "{err}");
        assert!(err.contains("text/html"), "{err}");
        assert!(err.contains("19 bytes"), "{err}");
        assert!(!err.contains("secret"), "{err}");
    }

    #[test]
    fn gzipped_body_decodes() {
        use std::io::Write;
        let mut encoder =
            flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
        encoder
            .write_all(br#"{"AuthenticationResult":{}}"#)
            .unwrap();
        let bytes = encoder.finish().unwrap();
        let body = decode_cognito_body(200, "application/x-amz-json-1.1", "gzip", &bytes)
            .unwrap();
        assert!(body.get("AuthenticationResult").is_some());
    }

    #[test]
    fn empty_200_body_error_names_keys() {
        let err = parse_auth_result(&json!({}), None).err().unwrap();
        assert!(err.message.contains("unexpected sign-in response"));
        assert!(err.message.contains("empty object"), "{}", err.message);
        let err = parse_auth_result(
            &json!({"__type": "com.amazonaws#WeirdException", "message": "nope"}),
            None,
        )
        .err()
        .unwrap();
        assert!(err.message.contains("WeirdException: nope"), "{}", err.message);
    }

    #[test]
    fn car_data_stale_uses_car_timestamp() {
        let now = 1_700_000_000_000i64;
        assert!(car_data_stale(None, now));
        assert!(!car_data_stale(Some(now - 29 * 60_000), now));
        // The 2027-01-01 mismatch: 1 hr old is stale, not current.
        assert!(car_data_stale(Some(now - 60 * 60_000), now));
        assert!(car_data_label(Some(now - 5 * 60_000), Some(now), now)
            .starts_with("Car reported 5 min ago"));
        let stale = car_data_label(Some(now - 60 * 60_000), Some(now - 11 * 60_000), now);
        assert!(stale.starts_with("⚠ Stale — car last reported"), "{stale}");
        assert!(stale.contains("(1 hr ago)"), "{stale}");
        assert!(stale.contains("checked DroneMobile"), "{stale}");
        assert!(car_data_label(None, Some(now), now)
            .starts_with("⚠ Stale — car report time unknown"));
        assert_eq!(car_as_of_prefix(Some(now - 5 * 60_000), now), "");
        assert!(car_as_of_prefix(Some(now - 60 * 60_000), now).starts_with("As of "));
        assert_eq!(car_as_of_prefix(None, now), "Last known: ");
        // Presence wake (2027-01-02): stale + 10 min anti-spam
        // only — a deliberate open 46 min after the last report
        // (Shawn's field case) wakes instead of sitting stale
        // behind the 2 h periodic spacing.
        assert!(should_open_wake(Some(now - 60 * 60_000), now, None));
        assert!(should_open_wake(Some(now - 46 * 60_000), now, Some(46 * 60_000)));
        assert!(!should_open_wake(Some(now - 60 * 60_000), now, Some(5 * 60_000)));
        assert!(should_open_wake(Some(now - 60 * 60_000), now, Some(10 * 60_000)));
        assert!(!should_open_wake(Some(now - 5 * 60_000), now, None));
        // Periodic spacing: configured while unwatched, capped
        // at 1 h while a viewer is present, Off stays off.
        assert_eq!(effective_wake_spacing_secs(2, false), Some(7200));
        assert_eq!(effective_wake_spacing_secs(2, true), Some(3600));
        assert_eq!(effective_wake_spacing_secs(4, true), Some(3600));
        assert_eq!(effective_wake_spacing_secs(1, false), Some(3600));
        assert_eq!(effective_wake_spacing_secs(0, true), None);
        assert_eq!(next_wake_in_secs(2, true, Some(46 * 60)), Some(14 * 60));
        assert_eq!(next_wake_in_secs(2, false, Some(46 * 60)), Some(74 * 60));
        assert_eq!(next_wake_in_secs(2, true, None), Some(0));
        assert_eq!(next_wake_in_secs(0, true, None), None);
    }

    #[test]
    fn updated_ago_labels() {
        let now = 1_700_000_000_000;
        assert_eq!(updated_ago(now - 30_000, now), "just now");
        assert_eq!(updated_ago(now - 5 * 60_000, now), "5 min ago");
        assert_eq!(updated_ago(now - 3 * 3_600_000, now), "3 hr ago");
        assert_eq!(updated_ago(now - 2 * 86_400_000, now), "2 days ago");
    }

    #[test]
    fn device_status_payload_shape() {
        let payload = device_status_payload("vehicle-device-key");
        assert_eq!(payload["device_key"], "vehicle-device-key");
        assert_eq!(payload["command"], "DEVICE_STATUS");
        assert_eq!(payload["device_type"], "2");

        // Vehicle commands: device_type "1", exact API names.
        for (cmd, name) in [
            (CarCommand::Lock, "ARM"),
            (CarCommand::Unlock, "DISARM"),
            (CarCommand::RemoteStart, "REMOTE_START"),
            (CarCommand::RemoteStop, "REMOTE_STOP"),
            (CarCommand::OpenTrunk, "TRUNK"),
        ] {
            let p = car_command_payload("key123", cmd);
            assert_eq!(p["command"], name);
            assert_eq!(p["device_type"], "1");
            assert_eq!(p["device_key"], "key123");
        }
        assert_eq!(payload.as_object().unwrap().len(), 3);
    }

    #[test]
    fn vehicle_parse_keeps_device_key() {
        let body = json!({"results": [{
            "id": 42,
            "device_key": "veh-key-1",
            "vehicle_name": "Accord",
            "last_known_state": {"timestamp": "2026-12-15T20:38:00Z"}
        }]});
        let vehicles = parse_vehicles(&body);
        assert_eq!(vehicles.len(), 1);
        assert_eq!(vehicles[0].device_key.as_deref(), Some("veh-key-1"));
    }

    #[test]
    fn auto_wake_only_when_stale() {
        let now = 1_700_000_000_000;
        assert!(!should_auto_wake(Some(now - 60_000), now));
        assert!(!should_auto_wake(Some(now - AUTO_WAKE_STALE_MS + 1), now));
        assert!(should_auto_wake(Some(now - AUTO_WAKE_STALE_MS), now));
        assert!(should_auto_wake(Some(now - 5 * 3_600_000), now));
        assert!(should_auto_wake(None, now));
    }

    #[test]
    fn launch_wake_skips_fresh_reading() {
        let now = 1_700_000_000_000;
        assert!(!should_launch_wake(Some(now - 60_000), now));
        assert!(!should_launch_wake(Some(now - LAUNCH_WAKE_FRESH_MS + 1), now));
        assert!(should_launch_wake(Some(now - LAUNCH_WAKE_FRESH_MS), now));
        assert!(should_launch_wake(Some(now - 29 * 60_000), now));
        assert!(should_launch_wake(None, now));
    }

    #[test]
    fn timestamp_advance_rules() {
        assert!(timestamp_advanced(Some(100), Some(101)));
        assert!(!timestamp_advanced(Some(100), Some(100)));
        assert!(!timestamp_advanced(Some(100), Some(99)));
        assert!(timestamp_advanced(None, Some(100)));
        assert!(!timestamp_advanced(Some(100), None));
        assert!(!timestamp_advanced(None, None));
    }

    #[test]
    fn wait_for_advance_polls_until_fresh() {
        let readings = [Some(100), Some(100), Some(250)];
        let mut idx = 0;
        let advanced = wait_for_advance(
            Some(100),
            12,
            || {
                let ts = readings[idx.min(readings.len() - 1)];
                idx += 1;
                Ok(ts)
            },
            || {},
        )
        .unwrap();
        assert!(advanced);
        assert_eq!(idx, 3);
    }

    #[test]
    fn wait_for_advance_times_out() {
        let mut calls = 0;
        let advanced = wait_for_advance(
            Some(100),
            4,
            || {
                calls += 1;
                Ok(Some(100))
            },
            || {},
        )
        .unwrap();
        assert!(!advanced);
        assert_eq!(calls, 4);
    }

    #[test]
    fn command_error_surfaces_detail() {
        let err = command_error(424, &json!({"parsed": {"detail": "device offline"}}));
        assert!(err.message.contains("device offline"), "{}", err.message);
        let err = command_error(429, &json!({}));
        assert!(err.message.contains("rate-limiting"), "{}", err.message);
        let err = command_error(424, &json!({}));
        assert!(err.message.contains("could not reach the car"), "{}", err.message);
    }
}
