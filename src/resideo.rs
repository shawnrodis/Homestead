//! Resideo Connect cloud thermostat (v2.0.12).
//!
//! A second thermostat path beside HomeKit local control. HomeKit
//! pairing is single-controller — the pairing lives on one machine —
//! so a second computer (Shawn's Mac) cannot pair the same unit.
//! This module signs in to the Resideo Connect cloud (the backend
//! the phone app uses) and reads/writes the thermostat there, so
//! any machine can show and control it. Tile precedence in main.rs:
//! HomeKit when paired on this machine, cloud otherwise.
//!
//! The API is unofficial and undocumented, like DroneMobile's.
//! Endpoint and auth facts were verified against the maintained
//! open-source client sfcodes/ha-resideo (MIT; API facts only —
//! this implementation is fresh). All hosts/keys/client id live in
//! the constants block below so a Resideo-side move is a one-place
//! fix (they retired a host in Sep 2026; expect to chase this).
//!
//! Safety rules carried over from the research:
//! - Sign-in happens only on Resideo's own web page (browser
//!   flow); the account password never enters this app. Only the
//!   rotating refresh token is stored, per machine. Sign in
//!   separately on each computer — sharing one refresh-token
//!   family between two machines can trip Auth0 reuse detection
//!   and revoke the grant.
//! - Refresh is single-flight: main.rs serializes every cloud
//!   operation behind the thermostat busy flags, and the rotated
//!   token is returned to the caller for immediate persistence.
//! - Writes always send complete bodies. A bare {"ChannelId"}
//!   probe is accepted by the cloud and applies defaults (it once
//!   switched a live thermostat Off) — never send one.

use base64::Engine;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

// --- Constants (the one place to chase a Resideo-side move) ------------------

const AUTH0_BASE: &str = "https://login.resideo.com";
const OAUTH_CLIENT_ID: &str = "SRmiA7CaYi1JgivDZdzzoZu4X5VBogGt";
// The https twin of the app's iOS custom scheme — both are
// registered callbacks on the Auth0 client (verified by
// homebridge-resideo-connect, 2026-12-03). The custom scheme
// (com.resideo.firstalert://…) cannot be followed by a desktop
// browser and Brave bounces it to myid.resideo.com/auth-error
// (field failure 2026-12-16); the https twin lands in the
// address bar with ?code=&state=, readable and pasteable. The
// token exchange must send the identical redirect_uri.
const REDIRECT_URI: &str = "https://login.resideo.com/ios/com.resideo.firstalert/callback";
const AUDIENCE: &str = "https://resideo-prod.auth0.com/api/v2/";
const SCOPE: &str = "openid profile email offline_access";
const SIGN_UP_URL: &str = "https://myid.resideo.com/sign-up?userType=consumer";
// Auth0 client identifier (base64 JSON) the app sends.
const AUTH0_CLIENT_APP: &str = "eyJ2ZXJzaW9uIjoiMS4xNC4wIiwibmFtZSI6ImF1dGgwLWZsdXR0ZXIiLCJlbnYiOnsiY29yZSI6IjIuMTAuMCIsImlPUyI6IjI2LjEiLCJzd2lmdCI6IjUueCJ9fQ";

const API_BASE: &str = "https://api.ha.resideo.com";
const ACCOUNTS_PATH: &str = "/ris-public-api/api/v1/accounts";
// v2 = {DeviceId, Reported, Desired} shadow; v1 = flat bodies and
// every PUT command. The versions are not interchangeable.
const THERMOSTAT_V2: &str = "/ris-public-api/api/v2/devices/thermostats/";
const THERMOSTAT_V1: &str = "/ris-public-api/api/v1/devices/thermostats/";
// Azure APIM subscription key (prod), mandatory on the API.
const APIM_KEY: &str = "b60885e8a9b44680a29ea1f03452878a";
const CHANNEL_ID: &str = "ds-notification-service";

const WEB_UA: &str = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X)";
const APP_UA: &str = "First Alert/2440 CFNetwork/3860.600.12 Darwin/25.5.0";

/// Poll cadence for the cloud shadow (main.rs); the reference
/// client streams via SignalR, plain polling is plenty here.
pub const POLL_INTERVAL_SECS: u64 = 90;
pub const POLL_BACKOFF_SECS: u64 = 300;

// --- Persisted config / runtime session --------------------------------------

/// What Homestead persists for the cloud path. No password, ever.
#[derive(Clone, Debug, Serialize, Deserialize, Default, PartialEq, Eq)]
pub struct ResideoConfig {
    #[serde(default)]
    pub email: String,
    #[serde(default)]
    pub refresh_token: String,
    #[serde(default)]
    pub device_mac: String,
    #[serde(default)]
    pub device_name: String,
}

/// Short-lived tokens. Runtime only; the refresh token is mirrored
/// into ResideoConfig by the caller whenever it rotates.
#[derive(Clone)]
pub struct AuthSession {
    pub access_token: String,
    pub refresh_token: String,
    pub expires_at_ms: i64,
    /// Account email from the ID token, for the "Connected as"
    /// label only. Empty when Resideo omits it.
    pub email: String,
}

impl std::fmt::Debug for AuthSession {
    // Redacted: tokens must never reach a log via {:?}.
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("AuthSession")
            .field("expires_at_ms", &self.expires_at_ms)
            .finish_non_exhaustive()
    }
}

impl AuthSession {
    fn is_fresh(&self, now_ms: i64) -> bool {
        // 5-minute margin, matching the reference client.
        now_ms < self.expires_at_ms - 300_000
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ResideoErrorKind {
    /// Refresh token dead/revoked — user must sign in again.
    NeedsSignIn,
    /// Auth0 bot detection wants a CAPTCHA.
    Captcha,
    /// Account requires MFA.
    Mfa,
    /// Resideo rejected the sign-in credentials.
    InvalidCredentials,
    /// Network / 5xx / cloud refusing — keep last values, back off.
    Transient,
    /// Anything else the cloud rejected.
    Rejected,
}

#[derive(Clone, Debug)]
pub struct ResideoError {
    pub kind: ResideoErrorKind,
    pub message: String,
    /// Session as it stood when the operation failed. If the
    /// refresh rotated the token and a later call failed, this
    /// carries the NEW token — dropping it and reusing the old
    /// one trips Auth0 reuse detection and revokes the grant.
    pub session: Option<AuthSession>,
}

impl ResideoError {
    fn new(kind: ResideoErrorKind, message: impl Into<String>) -> Self {
        Self { kind, message: message.into(), session: None }
    }
    fn transient(message: impl Into<String>) -> Self {
        Self::new(ResideoErrorKind::Transient, message)
    }
    fn rejected(message: impl Into<String>) -> Self {
        Self::new(ResideoErrorKind::Rejected, message)
    }
}

type ResideoResult<T> = Result<T, ResideoError>;

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn log(line: &str) {
    // Shared diagnostics ring (Settings -> Thermostat). Callers
    // pass safe metadata only — never tokens or credentials.
    crate::hap::tstat_log(line);
}

// --- Thermostat state ----------------------------------------------------------

/// Cloud thermostat reading, temperatures in °F as the API reports
/// them (DisplayedIndoorTemperature and setpoints are always °F).
#[derive(Clone, Debug, Default, PartialEq)]
pub struct CloudThermostat {
    pub name: String,
    pub mac: String,
    pub online: bool,
    /// Homestead mode codes: 0 Off, 1 Heat, 2 Cool, 3 Auto.
    pub mode: u8,
    pub current_temp_f: Option<f64>,
    pub humidity: Option<f64>,
    pub heat_setpoint_f: Option<f64>,
    pub cool_setpoint_f: Option<f64>,
    /// NoHold / TemporaryHold / PermanentHold / HoldUntil / …
    pub setpoint_status: Option<String>,
    /// Auto / On / Circulate.
    pub fan_position: Option<String>,
    /// Equipment action (OperationStatus.Mode), e.g. Heat/Cool.
    pub operation_mode: Option<String>,
}

impl CloudThermostat {
    /// The setpoint the tile slider shows for the current mode.
    pub fn active_setpoint_f(&self) -> Option<f64> {
        match self.mode {
            2 => self.cool_setpoint_f.or(self.heat_setpoint_f),
            _ => self.heat_setpoint_f.or(self.cool_setpoint_f),
        }
    }

    /// Map onto the tile's shared state type so the existing
    /// thermostat card renders cloud and HomeKit identically.
    /// Temperatures convert °F -> °C (the tile converts back).
    pub fn to_tile_state(&self) -> crate::hap::ThermostatState {
        let mut st = crate::hap::ThermostatState {
            name: self.name.clone(),
            current_mode: match self.operation_mode.as_deref() {
                Some("Heat") | Some("EmergencyHeat") => 1,
                Some("Cool") => 2,
                _ => 0,
            },
            target_mode: self.mode,
            current_temp_c: self
                .current_temp_f
                .map(crate::hap::f_to_c)
                .unwrap_or(0.0),
            target_temp_c: self
                .active_setpoint_f()
                .map(crate::hap::f_to_c)
                .unwrap_or(0.0),
            heat_to_c: self.heat_setpoint_f.map(crate::hap::f_to_c),
            cool_to_c: self.cool_setpoint_f.map(crate::hap::f_to_c),
            humidity: self.humidity,
            fan_on: self.fan_position.as_ref().map(|p| p == "On"),
            temp_units_f: true,
            ..Default::default()
        };
        // Write targets are a HomeKit concept; leave them None so
        // nothing mistakes this for a paired accessory.
        st.w_target_mode = None;
        st
    }

    /// Optimistic local patch after accepted writes whose confirm
    /// re-read failed — the tile shows the intended state.
    fn patched(&self, changes: &crate::hap::ThermostatChanges) -> CloudThermostat {
        let mut out = self.clone();
        if let Some(m) = changes.target_mode {
            out.mode = m;
        }
        if let Some(t) = changes.target_temp_c {
            let f = crate::hap::c_to_f(t);
            if out.mode == 2 {
                out.cool_setpoint_f = Some(f);
            } else {
                out.heat_setpoint_f = Some(f);
            }
        }
        if let Some(t) = changes.heat_to_c {
            out.heat_setpoint_f = Some(crate::hap::c_to_f(t));
        }
        if let Some(t) = changes.cool_to_c {
            out.cool_setpoint_f = Some(crate::hap::c_to_f(t));
        }
        if let Some(on) = changes.fan_on {
            out.fan_position = Some(if on { "On" } else { "Auto" }.to_string());
        }
        out
    }
}

/// One device from the account graph.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct AccountDevice {
    pub name: String,
    pub mac: String,
    pub is_thermostat: bool,
}

/// Outcome of a cloud operation: the (possibly rotated) config and
/// session for the caller to persist, plus the fresh reading.
pub struct CloudOutcome {
    pub config: ResideoConfig,
    pub session: AuthSession,
    pub state: CloudThermostat,
}

// --- Small pure helpers --------------------------------------------------------

fn b64url(raw: &[u8]) -> String {
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(raw)
}

fn random_b64url(bytes: usize) -> String {
    let mut buf = vec![0u8; bytes];
    rand::thread_rng().fill_bytes(&mut buf);
    b64url(&buf)
}

fn pkce_challenge(verifier: &str) -> String {
    let mut h = Sha256::new();
    h.update(verifier.as_bytes());
    b64url(&h.finalize())
}

fn url_encode(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char)
            }
            _ => out.push_str(&format!("%{:02X}", b)),
        }
    }
    out
}

/// Query parameter from a URL or bare query string, percent-decoded.
fn query_param(url_or_query: &str, key: &str) -> Option<String> {
    let query = match url_or_query.split_once('?') {
        Some((_, q)) => q,
        None => url_or_query,
    };
    for pair in query.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k == key {
                return Some(percent_decode(v));
            }
        }
    }
    None
}

fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out: Vec<u8> = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'%' if i + 2 < bytes.len() => {
                let hex = std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap_or("");
                match u8::from_str_radix(hex, 16) {
                    Ok(b) => {
                        out.push(b);
                        i += 3;
                    }
                    Err(_) => {
                        out.push(bytes[i]);
                        i += 1;
                    }
                }
            }
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            b => {
                out.push(b);
                i += 1;
            }
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// Normalize an Auth0 error body to (code, description). A CAPTCHA
/// block must never read as a bad password — bot detection rejects
/// before credentials are evaluated.
fn auth0_error(body: &str) -> (Option<String>, Option<String>) {
    let mut code: Option<String> = None;
    let mut description: Option<String> = None;
    if let Ok(v) = serde_json::from_str::<Value>(body) {
        code = ["code", "name", "error"]
            .iter()
            .find_map(|k| v.get(k).and_then(|x| x.as_str()).map(str::to_string));
        description = ["description", "error_description"]
            .iter()
            .find_map(|k| v.get(k).and_then(|x| x.as_str()).map(str::to_string));
    }
    if code.is_none() && body.contains("Wrong email or password") {
        code = Some("invalid_user_password".to_string());
    }
    if code.is_none() && body.contains("invalid_grant") {
        code = Some("invalid_grant".to_string());
    }
    (code, description)
}

fn classify_auth_error(code: Option<&str>, fallback: String) -> ResideoError {
    match code {
        Some("invalid_user_password") | Some("invalid_credentials") => {
            ResideoError::new(
                ResideoErrorKind::InvalidCredentials,
                "Resideo rejected that sign-in. Check your email and password on Resideo's page and try again.",
            )
        }
        Some("invalid_captcha") => ResideoError::new(
            ResideoErrorKind::Captcha,
            "Resideo's bot detection blocked the sign-in (CAPTCHA). Complete the challenge on Resideo's page, then paste the redirect again.",
        ),
        Some("mfa_required") => ResideoError::new(
            ResideoErrorKind::Mfa,
            "This account requires multi-factor authentication. Complete it on Resideo's page, then paste the redirect again.",
        ),
        Some("too_many_attempts") | Some("blocked_user") => ResideoError::new(
            ResideoErrorKind::Rejected,
            "Resideo has temporarily locked sign-in for this account after repeated attempts. Wait a while, then try again.",
        ),
        Some(other) => ResideoError::rejected(format!("Resideo sign-in failed ({other}). {fallback}")),
        None => ResideoError::rejected(fallback),
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum TokenOp {
    Exchange,
    Refresh,
}

/// Token-endpoint failures by operation. `invalid_grant` means
/// different things per grant: on refresh the stored token is
/// expired/revoked (sign in again — the password was never
/// entered here, so never blame it); on code exchange the pasted
/// code expired or was already used. 429/5xx are transient.
fn classify_token_error(
    op: TokenOp,
    status: u16,
    code: Option<&str>,
    fallback: String,
) -> ResideoError {
    if status == 429 || status >= 500 {
        return ResideoError::transient(
            "Resideo's sign-in service is busy right now. Homestead will retry; the last reading stays on screen.",
        );
    }
    match (op, code) {
        (TokenOp::Refresh, Some("invalid_grant") | Some("invalid_credentials")) => {
            ResideoError::new(
            ResideoErrorKind::NeedsSignIn,
                "Your Resideo Connect sign-in expired or was revoked. Sign in again in Settings \u{2192} Thermostat.",
            )
        }
        (TokenOp::Refresh, _) if status == 401 => ResideoError::new(
            ResideoErrorKind::NeedsSignIn,
            "Your Resideo Connect sign-in expired or was revoked. Sign in again in Settings \u{2192} Thermostat.",
        ),
        (TokenOp::Exchange, Some("invalid_grant")) => ResideoError::rejected(
            "That sign-in code expired or was already used. Press \u{201c}Sign in with browser\u{201d} again and paste the new redirect.",
        ),
        _ => classify_auth_error(code, fallback),
    }
}

// --- Browser sign-in -----------------------------------------------------------

/// A pending browser authorization: open `url`, then hand the
/// pasted redirect back with the verifier/state held here.
#[derive(Clone)]
pub struct AuthorizeRequest {
    pub url: String,
    pub code_verifier: String,
    pub state: String,
}

fn authorize_url(verifier: &str, state: &str) -> String {
    let params: [(&str, &str); 11] = [
        ("state", state),
        ("scope", SCOPE),
        ("signUpUrl", SIGN_UP_URL),
        ("client_id", OAUTH_CLIENT_ID),
        ("code_challenge_method", "S256"),
        ("response_type", "code"),
        ("max_age", "0"),
        ("audience", AUDIENCE),
        ("redirect_uri", REDIRECT_URI),
        ("code_challenge", &pkce_challenge(verifier)),
        ("prompt", "login"),
    ];
    let mut url = format!("{AUTH0_BASE}/authorize?");
    for (i, (k, v)) in params.iter().enumerate() {
        if i > 0 {
            url.push('&');
        }
        url.push_str(&format!("{k}={}", url_encode(v)));
    }
    url.push_str(&format!("&auth0Client={}", url_encode(AUTH0_CLIENT_APP)));
    url
}

pub fn build_authorize_request() -> AuthorizeRequest {
    let code_verifier = random_b64url(32);
    let state = random_b64url(32);
    AuthorizeRequest {
        url: authorize_url(&code_verifier, &state),
        code_verifier,
        state,
    }
}

/// Pull the authorization code out of whatever the user pasted:
/// the full custom-scheme redirect, a URL/query carrying it, text
/// around it (browser console error, Location header), or a bare
/// code. State is verified whenever the paste carries one.
pub fn parse_authorize_redirect(pasted: &str, expected_state: &str) -> ResideoResult<String> {
    let pieces: Vec<&str> = pasted
        .split(|c: char| c.is_whitespace() || matches!(c, '\'' | '"' | '“' | '”' | '‘' | '’' | '<' | '>'))
        .filter(|p| !p.is_empty())
        .collect();
    if pieces.is_empty() {
        return Err(ResideoError::rejected("Nothing pasted — paste the full redirect address from your browser."));
    }
    let carries = |p: &str| {
        p.starts_with("code=")
            || p.starts_with("error=")
            || p.contains("?code=")
            || p.contains("&code=")
            || p.contains("?error=")
            || p.contains("&error=")
    };
    let Some(redirect) = pieces.iter().find(|p| carries(p)) else {
        if pieces.len() == 1 && !pieces[0].contains('=') {
            return Ok(pieces[0].to_string());
        }
        return Err(ResideoError::rejected(
            "That paste carries no sign-in code. Paste the full login.resideo.com/ios/…/callback address your browser landed on.",
        ));
    };
    if let Some(error) = query_param(redirect, "error") {
        let desc = query_param(redirect, "error_description").unwrap_or_default();
        return Err(classify_auth_error(
            Some(&error),
            format!("Resideo returned an error: {desc}"),
        ));
    }
    let Some(code) = query_param(redirect, "code") else {
        return Err(ResideoError::rejected("That address carries no sign-in code."));
    };
    if let Some(returned) = query_param(redirect, "state") {
        if returned != expected_state {
            return Err(ResideoError::rejected(
                "That redirect belongs to a different sign-in attempt. Press “Sign in with browser” again and paste the new redirect.",
            ));
        }
    }
    Ok(code)
}

// --- HTTP plumbing ---------------------------------------------------------------

fn no_redirect_client() -> ResideoResult<reqwest::blocking::Client> {
    reqwest::blocking::Client::builder()
        .timeout(Duration::from_secs(30))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|e| ResideoError::transient(format!("Could not start the Resideo connection: {e}")))
}

/// Account email from the ID token's claims. Display label only —
/// never an auth decision, so the signature is not checked here
/// (the token arrived over TLS straight from Resideo's token
/// endpoint, and the access token is what authorizes API calls).
fn email_from_id_token(v: &Value) -> String {
    let Some(id_token) = v.get("id_token").and_then(|x| x.as_str()) else {
        return String::new();
    };
    let Some(payload) = id_token.split('.').nth(1) else {
        return String::new();
    };
    let Ok(bytes) = base64::engine::general_purpose::URL_SAFE_NO_PAD.decode(payload) else {
        return String::new();
    };
    let Ok(claims) = serde_json::from_slice::<Value>(&bytes) else {
        return String::new();
    };
    claims
        .get("email")
        .and_then(|x| x.as_str())
        .unwrap_or_default()
        .to_string()
}

fn session_from_token_response(v: &Value) -> ResideoResult<AuthSession> {
    let access = v
        .get("access_token")
        .and_then(|x| x.as_str())
        .ok_or_else(|| ResideoError::rejected("Resideo sign-in returned no access token."))?;
    let refresh = v
        .get("refresh_token")
        .and_then(|x| x.as_str())
        .unwrap_or_default();
    let expires_in = v.get("expires_in").and_then(|x| x.as_i64()).unwrap_or(3600);
    Ok(AuthSession {
        access_token: access.to_string(),
        refresh_token: refresh.to_string(),
        expires_at_ms: now_ms() + expires_in * 1000,
        email: email_from_id_token(v),
    })
}

fn token_post(
    client: &reqwest::blocking::Client,
    body: Value,
    what: &str,
    op: TokenOp,
) -> ResideoResult<AuthSession> {
    let resp = client
        .post(format!("{AUTH0_BASE}/oauth/token"))
        .header("Auth0-Client", AUTH0_CLIENT_APP)
        .header("User-Agent", WEB_UA)
        .json(&body)
        .send()
        .map_err(|e| {
            ResideoError::transient(format!(
                "Could not reach Resideo to {what} — check your internet connection. ({e})"
            ))
        })?;
    let status = resp.status();
    let text = resp.text().unwrap_or_default();
    if !status.is_success() {
        let (code, desc) = auth0_error(&text);
        log(&format!(
            "resideo {what} failed: HTTP {}{}",
            status.as_u16(),
            code.as_ref().map(|c| format!(" ({c})")).unwrap_or_default()
        ));
        let err = classify_token_error(
            op,
            status.as_u16(),
            code.as_deref(),
            desc.unwrap_or_else(|| format!("Resideo returned HTTP {}.", status.as_u16())),
        );
        log(&format!("resideo auth state: {what} -> {:?}", err.kind));
        return Err(err);
    }
    let v: Value = serde_json::from_str(&text)
        .map_err(|_| ResideoError::rejected("Resideo sent an unreadable sign-in response."))?;
    session_from_token_response(&v)
}

fn exchange_code(
    client: &reqwest::blocking::Client,
    code: &str,
    verifier: &str,
) -> ResideoResult<AuthSession> {
    token_post(
        client,
        json!({
            "client_id": OAUTH_CLIENT_ID,
            "code": code,
            "redirect_uri": REDIRECT_URI,
            "code_verifier": verifier,
            "grant_type": "authorization_code",
        }),
        "finish sign-in",
        TokenOp::Exchange,
    )
}

fn refresh_session(
    client: &reqwest::blocking::Client,
    refresh_token: &str,
) -> ResideoResult<AuthSession> {
    if refresh_token.is_empty() {
        return Err(ResideoError::new(
            ResideoErrorKind::NeedsSignIn,
            "Not signed in to Resideo Connect. Sign in in Settings → Thermostat.",
        ));
    }
    let mut session = token_post(
        client,
        json!({
            "grant_type": "refresh_token",
            "refresh_token": refresh_token,
            "client_id": OAUTH_CLIENT_ID,
        }),
        "refresh the sign-in",
        TokenOp::Refresh,
    )?;
    // Rotation: a fresh refresh token replaces the old; if the
    // response omits one, the old token remains valid.
    if session.refresh_token.is_empty() {
        session.refresh_token = refresh_token.to_string();
    }
    log("resideo sign-in refreshed");
    Ok(session)
}

// --- API calls -------------------------------------------------------------------

struct Api {
    client: reqwest::blocking::Client,
    session: AuthSession,
}

impl Api {
    /// Authenticated request; on 401 force one refresh and retry
    /// exactly once. Returns parsed JSON (Null for empty bodies).
    fn request(
        &mut self,
        method: reqwest::Method,
        path: &str,
        body: Option<&Value>,
        retry: bool,
    ) -> ResideoResult<Value> {
        if !self.session.is_fresh(now_ms()) {
            self.session = refresh_session(&self.client, &self.session.refresh_token)?;
        }
        let url = format!("{API_BASE}{path}");
        let mut req = self
            .client
            .request(method.clone(), &url)
            .header(reqwest::header::AUTHORIZATION, format!("Bearer {}", self.session.access_token))
            .header(reqwest::header::ACCEPT, "application/json")
            .header("Ocp-Apim-Subscription-Key", APIM_KEY)
            .header("User-Agent", APP_UA);
        if let Some(b) = body {
            req = req.json(b);
        }
        let resp = req.send().map_err(|e| {
            ResideoError::transient(format!(
                "Could not reach the Resideo cloud — check your internet connection. ({e})"
            ))
        })?;
        let status = resp.status();
        if status.as_u16() == 401 && retry {
            self.session.expires_at_ms = 0;
            return self.request(method, path, body, false);
        }
        let text = resp.text().unwrap_or_default();
        if status.as_u16() == 401 {
            return Err(ResideoError::new(
                ResideoErrorKind::NeedsSignIn,
                "Your Resideo Connect sign-in expired. Sign in again in Settings → Thermostat.",
            ));
        }
        if !status.is_success() {
            log(&format!("resideo API {path} -> HTTP {}", status.as_u16()));
            if status.as_u16() == 503 {
                return Err(ResideoError::transient(
                    "The Resideo cloud is refusing requests right now. Check the Resideo Connect app; Homestead keeps showing the last reading.",
                ));
            }
            return Err(ResideoError::rejected(format!(
                "The Resideo cloud rejected the request (HTTP {}).",
                status.as_u16()
            )));
        }
        if text.trim().is_empty() {
            return Ok(Value::Null);
        }
        serde_json::from_str(&text)
            .map_err(|_| ResideoError::rejected("The Resideo cloud sent an unreadable response."))
    }

    fn get(&mut self, path: &str) -> ResideoResult<Value> {
        self.request(reqwest::Method::GET, path, None, true)
    }

    fn put_command(&mut self, mac: &str, command: &str, mut body: Value) -> ResideoResult<()> {
        // Every write carries the channel id — and always a
        // complete body (see the module-level footgun note).
        body["ChannelId"] = json!(CHANNEL_ID);
        let path = format!("{THERMOSTAT_V1}{mac}/{command}");
        self.request(reqwest::Method::PUT, &path, Some(&body), true)?;
        log(&format!("resideo write {command} accepted (202)"));
        Ok(())
    }
}

// --- Parsing (pure, fixture-tested) ----------------------------------------------

fn as_f64(v: Option<&Value>) -> Option<f64> {
    v.and_then(|x| x.as_f64().or_else(|| x.as_i64().map(|i| i as f64)))
}

fn mode_from_switch(s: Option<&str>) -> u8 {
    match s {
        Some("Heat") | Some("EmergencyHeat") => 1,
        Some("Cool") => 2,
        Some("Auto") => 3,
        _ => 0, // Off, or anything unknown: safest reading
    }
}

fn switch_from_mode(mode: u8) -> &'static str {
    match mode {
        1 => "Heat",
        2 => "Cool",
        3 => "Auto",
        _ => "Off",
    }
}

/// Walk the account graph (users -> accounts -> locations ->
/// devices). Device class comes from the base64 global id's type
/// ("LyricThermostatDevice:MAC") — the model string alone does
/// not reliably say "thermostat".
pub fn parse_accounts(v: &Value) -> Vec<AccountDevice> {
    let mut out = Vec::new();
    let Some(users) = v
        .get("data")
        .and_then(|d| d.get("consumerUsers"))
        .and_then(|u| u.as_array())
    else {
        return out;
    };
    for user in users {
        let locations = user
            .get("consumerAccount")
            .and_then(|a| a.get("locations"))
            .and_then(|l| l.as_array());
        let Some(locations) = locations else { continue };
        for loc in locations {
            let Some(devices) = loc.get("consumerDevices").and_then(|d| d.as_array()) else {
                continue;
            };
            for cd in devices {
                let dev = cd.get("device").cloned().unwrap_or(Value::Null);
                let Some(mac) = dev.get("deviceId").and_then(|x| x.as_str()) else {
                    continue;
                };
                let name = cd
                    .get("name")
                    .and_then(|x| x.as_str())
                    .filter(|s| !s.trim().is_empty())
                    .unwrap_or(mac)
                    .to_string();
                let kind = dev
                    .get("id")
                    .and_then(|x| x.as_str())
                    .and_then(|gid| {
                        let padded = format!("{}{}", gid, "=".repeat((4 - gid.len() % 4) % 4));
                        base64::engine::general_purpose::STANDARD
                            .decode(padded)
                            .ok()
                            .map(|raw| String::from_utf8_lossy(&raw).into_owned())
                    })
                    .and_then(|decoded| decoded.split(':').next().map(str::to_string))
                    .unwrap_or_default()
                    .to_lowercase();
                let model = dev
                    .get("globalDeviceType")
                    .and_then(|x| x.as_str())
                    .unwrap_or_default()
                    .to_lowercase();
                let is_thermostat = kind.contains("thermostat")
                    || model.contains("thermostat")
                    || model.contains("lyric");
                out.push(AccountDevice {
                    name,
                    mac: mac.to_string(),
                    is_thermostat,
                });
            }
        }
    }
    out
}

/// Parse the v2 device shadow {DeviceId, Reported{…}, Desired{…}}.
pub fn parse_shadow(v: &Value, fallback_name: &str) -> CloudThermostat {
    let reported = v.get("Reported").cloned().unwrap_or(Value::Null);
    let setpoint = reported.get("Setpoint").cloned().unwrap_or(Value::Null);
    let fan = reported
        .get("FanSwitch")
        .filter(|f| !f.is_null())
        .or_else(|| setpoint.get("FanSwitch"))
        .cloned()
        .unwrap_or(Value::Null);
    CloudThermostat {
        name: reported
            .get("DeviceName")
            .and_then(|x| x.as_str())
            .filter(|s| !s.trim().is_empty())
            .unwrap_or(fallback_name)
            .to_string(),
        mac: v
            .get("DeviceId")
            .and_then(|x| x.as_str())
            .unwrap_or_default()
            .to_string(),
        online: reported.get("Online").and_then(|x| x.as_bool()).unwrap_or(false),
        mode: mode_from_switch(reported.get("SystemSwitch").and_then(|x| x.as_str())),
        current_temp_f: as_f64(reported.get("DisplayedIndoorTemperature")),
        humidity: as_f64(reported.get("DisplayedIndoorHumidity")),
        heat_setpoint_f: as_f64(setpoint.get("HeatSetpoint")),
        cool_setpoint_f: as_f64(setpoint.get("CoolSetpoint")),
        setpoint_status: setpoint
            .get("SetpointStatus")
            .and_then(|x| x.as_str())
            .map(str::to_string),
        fan_position: fan
            .get("Position")
            .and_then(|x| x.as_str())
            .map(str::to_string),
        operation_mode: reported
            .get("OperationStatus")
            .and_then(|o| o.get("Mode"))
            .and_then(|x| x.as_str())
            .map(str::to_string),
    }
}

// Write bodies (complete, always — see module note). ChannelId is
// injected by Api::put_command.
fn setpoint_body(value_f: f64) -> Value {
    // PermanentHold matches the phone app when you set a temperature
    // with the schedule off; the tile has no hold picker.
    json!({ "SetpointStatus": "PermanentHold", "SetpointValue": value_f.round() })
}
fn system_switch_body(mode: u8) -> Value {
    json!({ "SystemSwitchValue": switch_from_mode(mode) })
}
fn fan_body(on: bool) -> Value {
    json!({ "FanSwitch": { "Position": if on { "On" } else { "Auto" }, "Speed": 1 } })
}

// --- Operations used by main.rs --------------------------------------------------

fn finish(
    mut api: Api,
    config: ResideoConfig,
    discover: bool,
) -> ResideoResult<CloudOutcome> {
    let r = finish_inner(&mut api, config, discover);
    attach_session(r, api.session.clone())
        .map(|mut outcome| {
            outcome.session = api.session.clone();
            outcome.config.refresh_token = api.session.refresh_token.clone();
            outcome
        })
}

fn finish_inner(
    api: &mut Api,
    mut config: ResideoConfig,
    discover: bool,
) -> ResideoResult<CloudOutcome> {
    if discover || config.device_mac.is_empty() {
        let accounts = api.get(ACCOUNTS_PATH)?;
        let devices = parse_accounts(&accounts);
        let thermostat = devices.iter().find(|d| d.is_thermostat).ok_or_else(|| {
            ResideoError::rejected(
                "Signed in, but no thermostat was found in this Resideo Connect account. The thermostat must appear in the Resideo Connect app (not Resideo – Smart Home).",
            )
        })?;
        config.device_mac = thermostat.mac.clone();
        config.device_name = thermostat.name.clone();
        log("resideo thermostat found in account");
    }
    let shadow = api.get(&format!("{THERMOSTAT_V2}{}", config.device_mac))?;
    let mut state = parse_shadow(&shadow, &config.device_name);
    if state.mac.is_empty() {
        state.mac = config.device_mac.clone();
    }
    if !state.name.is_empty() {
        config.device_name = state.name.clone();
    }
    config.refresh_token = api.session.refresh_token.clone();
    Ok(CloudOutcome { config, session: api.session.clone(), state })
}

fn attach_session<T>(r: ResideoResult<T>, session: AuthSession) -> ResideoResult<T> {
    r.map_err(|mut e| {
        if e.session.is_none() && !session.refresh_token.is_empty() {
            log("resideo auth state: preserving rotated session after failed call");
            e.session = Some(session);
        }
        e
    })
}

fn api_for(config: &ResideoConfig, session: Option<AuthSession>) -> ResideoResult<Api> {
    let client = no_redirect_client()?;
    let session = match session {
        Some(s) => s,
        None => AuthSession {
            access_token: String::new(),
            refresh_token: config.refresh_token.clone(),
            expires_at_ms: 0, // forces the refresh in Api::request
            email: config.email.clone(),
        },
    };
    Ok(Api { client, session })
}

/// Browser sign-in completion: exchange the pasted redirect's code.
pub fn complete_browser_sign_in(
    email: &str,
    pasted: &str,
    request: &AuthorizeRequest,
) -> ResideoResult<CloudOutcome> {
    let code = parse_authorize_redirect(pasted, &request.state)?;
    let client = no_redirect_client()?;
    let session = exchange_code(&client, &code, &request.code_verifier)?;
    log("resideo sign-in ok (browser)");
    // The ID token names the account; the caller's email is only a
    // fallback label (e.g. re-sign-in keeping the known address).
    let email = if session.email.is_empty() {
        email.trim().to_string()
    } else {
        session.email.clone()
    };
    let config = ResideoConfig {
        email,
        refresh_token: session.refresh_token.clone(),
        ..Default::default()
    };
    finish(Api { client, session }, config, true)
}

/// Poll the shadow once.
pub fn fetch_state(
    config: &ResideoConfig,
    session: Option<AuthSession>,
) -> ResideoResult<CloudOutcome> {
    let api = api_for(config, session)?;
    finish(api, config.clone(), false)
}

/// Apply tile changes (mode / setpoint / fan), then confirm by
/// re-reading the shadow. Writes are asynchronous (202); the
/// device applies within seconds. If the confirm read fails, the
/// optimistically patched previous state is returned instead of
/// erroring a change the cloud already accepted.
pub fn apply_changes(
    config: &ResideoConfig,
    session: Option<AuthSession>,
    prev: &CloudThermostat,
    changes: &crate::hap::ThermostatChanges,
) -> ResideoResult<CloudOutcome> {
    let mut api = api_for(config, session)?;
    let r = apply_inner(&mut api, config, prev, changes);
    attach_session(r, api.session.clone()).map(|mut o| {
        o.session = api.session.clone();
        o.config.refresh_token = api.session.refresh_token.clone();
        o
    })
}

fn apply_inner(
    api: &mut Api,
    config: &ResideoConfig,
    prev: &CloudThermostat,
    changes: &crate::hap::ThermostatChanges,
) -> ResideoResult<CloudOutcome> {
    let mac = config.device_mac.clone();
    if mac.is_empty() {
        return Err(ResideoError::new(
            ResideoErrorKind::NeedsSignIn,
            "No Resideo thermostat is connected yet. Sign in in Settings → Thermostat.",
        ));
    }
    // Setpoints first, then mode/fan: switching mode with the new
    // setpoint already in place avoids a transient wrong target.
    if let Some(t) = changes.heat_to_c {
        api.put_command(&mac, "heatSetpoint", setpoint_body(crate::hap::c_to_f(t)))?;
    }
    if let Some(t) = changes.cool_to_c {
        api.put_command(&mac, "coolSetpoint", setpoint_body(crate::hap::c_to_f(t)))?;
    }
    if let Some(t) = changes.target_temp_c {
        // The slider edits the active mode's setpoint; in Auto/Off
        // the tile uses the heat-to/cool-to pair or (Off) the heat
        // setpoint, matching the displayed active setpoint.
        let effective_mode = changes.target_mode.unwrap_or(prev.mode);
        let (command, _) = if effective_mode == 2 {
            ("coolSetpoint", ())
        } else {
            ("heatSetpoint", ())
        };
        api.put_command(&mac, command, setpoint_body(crate::hap::c_to_f(t)))?;
    }
    if let Some(mode) = changes.target_mode {
        api.put_command(&mac, "systemSwitch", system_switch_body(mode))?;
    }
    if let Some(on) = changes.fan_on {
        api.put_command(&mac, "fanSwitch", fan_body(on))?;
    }
    // Confirm: give the device a moment, then re-read. One retry.
    std::thread::sleep(Duration::from_secs(3));
    let mut config = config.clone();
    for attempt in 0..2 {
        match api.get(&format!("{THERMOSTAT_V2}{mac}")) {
            Ok(shadow) => {
                let mut state = parse_shadow(&shadow, &config.device_name);
                if state.mac.is_empty() {
                    state.mac = mac.clone();
                }
                config.refresh_token = api.session.refresh_token.clone();
                return Ok(CloudOutcome { config, session: api.session.clone(), state });
            }
            Err(e) => {
                if attempt == 0 {
                    std::thread::sleep(Duration::from_secs(2));
                } else {
                    log(&format!("resideo confirm re-read failed: {}", e.message));
                }
            }
        }
    }
    config.refresh_token = api.session.refresh_token.clone();
    Ok(CloudOutcome {
        config,
        session: api.session.clone(),
        state: prev.patched(changes),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pkce_challenge_is_s256_b64url() {
        // RFC 7636 appendix B test vector.
        assert_eq!(
            pkce_challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        );
    }

    #[test]
    fn authorize_url_carries_pkce_and_state() {
        let req = build_authorize_request();
        assert!(req.url.starts_with("https://login.resideo.com/authorize?"));
        assert_eq!(query_param(&req.url, "state").as_deref(), Some(req.state.as_str()));
        assert_eq!(
            query_param(&req.url, "code_challenge").as_deref(),
            Some(pkce_challenge(&req.code_verifier).as_str())
        );
        assert_eq!(query_param(&req.url, "code_challenge_method").as_deref(), Some("S256"));
        // Exact https-twin redirect (custom scheme bounces to
        // myid.resideo.com/auth-error in desktop browsers).
        assert_eq!(
            query_param(&req.url, "redirect_uri").as_deref(),
            Some("https://login.resideo.com/ios/com.resideo.firstalert/callback")
        );
        assert_eq!(query_param(&req.url, "client_id").as_deref(), Some(OAUTH_CLIENT_ID));
        assert_eq!(query_param(&req.url, "response_type").as_deref(), Some("code"));
        assert_eq!(query_param(&req.url, "audience").as_deref(), Some(AUDIENCE));
        assert_eq!(query_param(&req.url, "scope").as_deref(), Some(SCOPE));
    }

    #[test]
    fn parse_redirect_variants() {
        let full = "https://login.resideo.com/ios/com.resideo.firstalert/callback?code=abc123&state=xyz";
        assert_eq!(parse_authorize_redirect(full, "xyz").unwrap(), "abc123");
        // Wrapped in a browser console error line.
        let wrapped = format!("Failed to launch '{full}' because the scheme does not have a registered handler.");
        assert_eq!(parse_authorize_redirect(&wrapped, "xyz").unwrap(), "abc123");
        // Bare code.
        assert_eq!(parse_authorize_redirect("abc123", "xyz").unwrap(), "abc123");
        // State mismatch is refused.
        assert!(parse_authorize_redirect(full, "other").is_err());
        // Error redirect classifies.
        let err = parse_authorize_redirect(
            "com.resideo.firstalert://cb?error=mfa_required&error_description=need%20mfa&state=xyz",
            "xyz",
        )
        .unwrap_err();
        assert_eq!(err.kind, ResideoErrorKind::Mfa);
        assert!(parse_authorize_redirect("   ", "xyz").is_err());
        assert!(parse_authorize_redirect("hello world", "xyz").is_err());
    }

    #[test]
    fn auth0_error_classification() {
        let (code, _) = auth0_error(r#"{"code":"invalid_captcha","description":"Invalid captcha value"}"#);
        assert_eq!(code.as_deref(), Some("invalid_captcha"));
        assert_eq!(
            classify_auth_error(code.as_deref(), String::new()).kind,
            ResideoErrorKind::Captcha
        );
        let (code, _) = auth0_error(r#"{"code":"invalid_user_password"}"#);
        assert_eq!(
            classify_auth_error(code.as_deref(), String::new()).kind,
            ResideoErrorKind::InvalidCredentials
        );
        // HTML error page fallback.
        let (code, _) = auth0_error("<html>Wrong email or password</html>");
        assert_eq!(code.as_deref(), Some("invalid_user_password"));
    }

    #[test]
    fn token_error_classification_by_operation() {
        // Dead refresh token: sign in again, never blame password.
        let e = classify_token_error(TokenOp::Refresh, 403, Some("invalid_grant"), String::new());
        assert_eq!(e.kind, ResideoErrorKind::NeedsSignIn);
        assert!(!e.message.contains("password"));
        assert_eq!(classify_token_error(TokenOp::Refresh, 401, None, String::new()).kind, ResideoErrorKind::NeedsSignIn);
        // Expired/reused pasted code.
        let e = classify_token_error(TokenOp::Exchange, 403, Some("invalid_grant"), String::new());
        assert_eq!(e.kind, ResideoErrorKind::Rejected);
        assert!(e.message.contains("expired or was already used"));
        // Busy service is transient on either operation.
        assert_eq!(classify_token_error(TokenOp::Refresh, 503, None, String::new()).kind, ResideoErrorKind::Transient);
        assert_eq!(classify_token_error(TokenOp::Exchange, 429, None, String::new()).kind, ResideoErrorKind::Transient);
        // invalid_grant in a non-JSON body is not a bad password.
        let (code, _) = auth0_error("error: invalid_grant");
        assert_eq!(code.as_deref(), Some("invalid_grant"));
    }

    #[test]
    fn email_claim_from_id_token() {
        let payload = base64::engine::general_purpose::URL_SAFE_NO_PAD
            .encode(r#"{"email":"you@example.com","sub":"auth0|1"}"#);
        let v = json!({ "id_token": format!("header.{payload}.sig") });
        assert_eq!(email_from_id_token(&v), "you@example.com");
        assert_eq!(email_from_id_token(&json!({})), "");
        assert_eq!(email_from_id_token(&json!({ "id_token": "junk" })), "");
    }

    fn accounts_fixture() -> Value {
        // Shape from the reference client's account-graph walker;
        // global id is base64("LyricThermostatDevice:A0B1C2D3E4F5").
        let gid = base64::engine::general_purpose::STANDARD
            .encode("LyricThermostatDevice:A0B1C2D3E4F5");
        let smoke_gid = base64::engine::general_purpose::STANDARD
            .encode("SmokeDetectorDevice:112233445566");
        json!({
            "data": { "consumerUsers": [ { "consumerAccount": { "locations": [ {
                "name": "Home",
                "consumerDevices": [
                    { "name": "Thermostat", "device": {
                        "deviceId": "A0B1C2D3E4F5", "globalDeviceType": "Denali_T6", "id": gid } },
                    { "name": "Hallway smoke", "device": {
                        "deviceId": "112233445566", "globalDeviceType": "Smoke", "id": smoke_gid } }
                ]
            } ] } } ] }
        })
    }

    #[test]
    fn parse_accounts_finds_thermostat_by_global_id() {
        let devices = parse_accounts(&accounts_fixture());
        assert_eq!(devices.len(), 2);
        assert!(devices[0].is_thermostat);
        assert_eq!(devices[0].mac, "A0B1C2D3E4F5");
        assert_eq!(devices[0].name, "Thermostat");
        assert!(!devices[1].is_thermostat);
        assert!(parse_accounts(&json!({})).is_empty());
        assert!(parse_accounts(&json!({"data": {}})).is_empty());
    }

    fn shadow_fixture() -> Value {
        json!({
            "DeviceId": "A0B1C2D3E4F5",
            "Reported": {
                "DeviceName": "Thermostat",
                "Online": true,
                "SystemSwitch": "Off",
                "DisplayedIndoorTemperature": 77,
                "DisplayedIndoorHumidity": 41,
                "OperationStatus": { "Mode": "EquipmentOff", "FanRequest": false },
                "Setpoint": {
                    "HeatSetpoint": 68, "CoolSetpoint": 74,
                    "SetpointStatus": "NoHold"
                },
                "FanSwitch": { "Position": "Auto", "Speed": 1 }
            },
            "Desired": {}
        })
    }

    #[test]
    fn parse_shadow_off_state() {
        let st = parse_shadow(&shadow_fixture(), "fallback");
        assert_eq!(st.name, "Thermostat");
        assert_eq!(st.mac, "A0B1C2D3E4F5");
        assert!(st.online);
        assert_eq!(st.mode, 0);
        assert_eq!(st.current_temp_f, Some(77.0));
        assert_eq!(st.humidity, Some(41.0));
        assert_eq!(st.heat_setpoint_f, Some(68.0));
        assert_eq!(st.cool_setpoint_f, Some(74.0));
        assert_eq!(st.setpoint_status.as_deref(), Some("NoHold"));
        assert_eq!(st.fan_position.as_deref(), Some("Auto"));
        // Tile mapping: °F in, °C stored, fan Auto = off.
        let tile = st.to_tile_state();
        assert_eq!(tile.target_mode, 0);
        assert!((crate::hap::c_to_f(tile.current_temp_c) - 77.0).abs() < 0.01);
        assert!((crate::hap::c_to_f(tile.target_temp_c) - 68.0).abs() < 0.01);
        assert_eq!(tile.fan_on, Some(false));
        assert_eq!(tile.humidity, Some(41.0));
    }

    #[test]
    fn parse_shadow_variants() {
        // Heat mode, fan nested under Setpoint, string numbers absent.
        let v = json!({
            "DeviceId": "MAC1",
            "Reported": {
                "Online": false,
                "SystemSwitch": "Heat",
                "DisplayedIndoorTemperature": 70.5,
                "OperationStatus": { "Mode": "Heat" },
                "Setpoint": { "HeatSetpoint": 72, "CoolSetpoint": 76,
                              "SetpointStatus": "PermanentHold",
                              "FanSwitch": { "Position": "Circulate" } }
            }
        });
        let st = parse_shadow(&v, "Hallway");
        assert_eq!(st.name, "Hallway");
        assert_eq!(st.mode, 1);
        assert!(!st.online);
        assert_eq!(st.fan_position.as_deref(), Some("Circulate"));
        assert_eq!(st.to_tile_state().current_mode, 1);
        assert_eq!(st.active_setpoint_f(), Some(72.0));
        // Empty/garbage shadow never panics.
        let st = parse_shadow(&json!({}), "x");
        assert_eq!(st.mode, 0);
        assert_eq!(st.current_temp_f, None);
        // EmergencyHeat reads as Heat; unknown switch reads Off.
        assert_eq!(mode_from_switch(Some("EmergencyHeat")), 1);
        assert_eq!(mode_from_switch(Some("Auto")), 3);
        assert_eq!(mode_from_switch(Some("Whatever")), 0);
        assert_eq!(mode_from_switch(None), 0);
    }

    #[test]
    fn write_bodies_are_complete() {
        assert_eq!(
            setpoint_body(71.6),
            json!({ "SetpointStatus": "PermanentHold", "SetpointValue": 72.0 })
        );
        assert_eq!(system_switch_body(1), json!({ "SystemSwitchValue": "Heat" }));
        assert_eq!(system_switch_body(0), json!({ "SystemSwitchValue": "Off" }));
        assert_eq!(system_switch_body(3), json!({ "SystemSwitchValue": "Auto" }));
        assert_eq!(
            fan_body(true),
            json!({ "FanSwitch": { "Position": "On", "Speed": 1 } })
        );
        assert_eq!(
            fan_body(false),
            json!({ "FanSwitch": { "Position": "Auto", "Speed": 1 } })
        );
    }

    #[test]
    fn patched_state_applies_changes() {
        let prev = parse_shadow(&shadow_fixture(), "Thermostat");
        let changes = crate::hap::ThermostatChanges {
            target_mode: Some(2),
            target_temp_c: Some(crate::hap::f_to_c(73.0)),
            fan_on: Some(true),
            ..Default::default()
        };
        let out = prev.patched(&changes);
        assert_eq!(out.mode, 2);
        assert_eq!(out.cool_setpoint_f, Some(73.0));
        assert_eq!(out.heat_setpoint_f, Some(68.0));
        assert_eq!(out.fan_position.as_deref(), Some("On"));
    }

    #[test]
    fn config_roundtrip_and_old_config_defaults() {
        let cfg = ResideoConfig {
            email: "a@b.c".into(),
            refresh_token: "tok".into(),
            device_mac: "MAC".into(),
            device_name: "Thermostat".into(),
        };
        let text = serde_json::to_string(&cfg).unwrap();
        assert_eq!(serde_json::from_str::<ResideoConfig>(&text).unwrap(), cfg);
        // Partial/legacy objects load with defaults.
        let partial: ResideoConfig = serde_json::from_str("{}").unwrap();
        assert_eq!(partial, ResideoConfig::default());
    }
}
