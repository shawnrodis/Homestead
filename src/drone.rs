//! DroneMobile read-only vehicle status (patched 2.0.8, Windows-first).
//!
//! This module deliberately implements only Cognito sign-in / MFA /
//! token refresh and the cached vehicle-status GET. It has no vehicle
//! command path at all: nothing here can wake, lock, unlock, start, or
//! otherwise operate the car.

use num_bigint::BigUint;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const COGNITO_URL: &str = "https://cognito-idp.us-east-1.amazonaws.com/";
const COGNITO_CLIENT_ID: &str = "3l3gtebtua7qft45b4splbeuiu";
const VEHICLE_URL: &str = "https://api.dronemobile.com/api/v1/vehicle?limit=100";
pub const LOW_BATTERY_VOLTAGE: f64 = 11.8;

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
    pub mileage_miles: Option<f64>,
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
        } else if self.name.trim().is_empty()
            || parts
                .join(" ")
                .eq_ignore_ascii_case(self.name.trim())
        {
            parts.join(" ")
        } else {
            format!("{} ({})", self.name.trim(), parts.join(" "))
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
}

impl DroneError {
    fn transient(message: impl Into<String>) -> Self {
        Self {
            kind: DroneErrorKind::Transient,
            message: message.into(),
        }
    }
    fn rejected(message: impl Into<String>) -> Self {
        Self {
            kind: DroneErrorKind::Rejected,
            message: message.into(),
        }
    }
    fn needs_sign_in(message: impl Into<String>) -> Self {
        Self {
            kind: DroneErrorKind::NeedsSignIn,
            message: message.into(),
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
    ]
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
    DroneError::rejected(match context {
        "mfa" => "DroneMobile could not verify that code.",
        "refresh" => "DroneMobile could not renew the sign-in. Sign in again in Settings.",
        _ => "DroneMobile sign-in failed.",
    })
}

fn cognito_post(
    client: &reqwest::blocking::Client,
    target: &str,
    payload: &Value,
    context: &str,
) -> Result<Value, DroneError> {
    let mut req = client.post(COGNITO_URL).json(payload);
    for (name, value) in cognito_headers(target) {
        req = req.header(name, value);
    }
    let resp = req.send().map_err(|_| {
        DroneError::transient("Could not reach DroneMobile. Check the internet connection.")
    })?;
    let status = resp.status().as_u16();
    let body: Value = resp.json().unwrap_or_else(|_| json!({}));
    if status == 200 {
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
    let result = body
        .get("AuthenticationResult")
        .ok_or_else(|| DroneError::rejected("DroneMobile returned an unexpected sign-in response."))?;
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

fn parse_mfa_challenge(body: &Value, email: &str) -> Result<Option<MfaChallenge>, DroneError> {
    let Some(name) = body.get("ChallengeName").and_then(|v| v.as_str()) else {
        return Ok(None);
    };
    if name != "SMS_MFA" && name != "SOFTWARE_TOKEN_MFA" {
        return Err(DroneError::rejected(format!(
            "DroneMobile requested an unsupported sign-in step ({name})."
        )));
    }
    let session = body
        .get("Session")
        .and_then(|v| v.as_str())
        .filter(|s| !s.is_empty())
        .ok_or_else(|| {
            DroneError::rejected("DroneMobile returned an incomplete verification challenge.")
        })?
        .to_string();
    let params = body.get("ChallengeParameters");
    let username = params
        .and_then(|p| p.get("USER_ID_FOR_SRP"))
        .and_then(|v| v.as_str())
        .filter(|s| !s.is_empty())
        .unwrap_or(email)
        .to_string();
    let destination = params
        .and_then(|p| p.get("CODE_DELIVERY_DESTINATION"))
        .and_then(|v| v.as_str())
        .map(|s| s.to_string());
    Ok(Some(MfaChallenge {
        challenge_name: name.to_string(),
        session,
        username,
        destination,
    }))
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
    let body = cognito_post(
        client,
        "InitiateAuth",
        &sign_in_payload(email, password),
        "sign-in",
    )?;
    if let Some(challenge) = parse_mfa_challenge(&body, email)? {
        return Ok(SignInOutcome::MfaRequired(challenge));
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
    if body.get("ChallengeName").is_some() {
        return Err(DroneError::rejected(
            "DroneMobile requested another unsupported sign-in step.",
        ));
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
    if body.get("ChallengeName").is_some() {
        return Err(DroneError::needs_sign_in(
            "DroneMobile needs a fresh sign-in. Sign in again in Settings → Car (DroneMobile).",
        ));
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
        mileage_miles: value_f64(get_lks("mileage")),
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

pub fn cabin_temp_f(temp_c: f64) -> f64 {
    temp_c * 9.0 / 5.0 + 32.0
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

pub fn format_mileage(miles: f64) -> String {
    let rounded = miles.round() as i64;
    let sign = if rounded < 0 { "-" } else { "" };
    let digits = rounded.unsigned_abs().to_string();
    let mut out = String::new();
    for (i, ch) in digits.chars().enumerate() {
        if i > 0 && (digits.len() - i) % 3 == 0 {
            out.push(',');
        }
        out.push(ch);
    }
    format!("{sign}{out} mi")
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
                    "mileage": 54321.4,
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
        assert_eq!(format_mileage(v.mileage_miles.unwrap()), "54,321 mi");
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
    fn updated_ago_labels() {
        let now = 1_700_000_000_000;
        assert_eq!(updated_ago(now - 30_000, now), "just now");
        assert_eq!(updated_ago(now - 5 * 60_000, now), "5 min ago");
        assert_eq!(updated_ago(now - 3 * 3_600_000, now), "3 hr ago");
        assert_eq!(updated_ago(now - 2 * 86_400_000, now), "2 days ago");
    }
}
