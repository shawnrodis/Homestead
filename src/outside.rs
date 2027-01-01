//! Built-in outside-network access (desktop v2.2.0): the route
//! ladder Companion climbs when the LAN address is unreachable —
//! LAN HTTP, then IPv6, router-mapped port, NAT hole-punch, the
//! manual address, and finally the sealed relay rung below —
//! with every direct outside rung speaking HS1.
//!
//! HS1 is a small authenticated, encrypted transport keyed by the
//! existing 256-bit pairing token. The token itself never leaves
//! the LAN: HKDF-SHA256 derives separate auth / offer / topic /
//! session-root / relay keys from it, and only those derived keys
//! are used outside. The phone learned the token inside the
//! encrypted QR pairing payload; nothing here sends it anywhere.
//!
//! Wire format (mirrored in Companion's Outside.kt — keep in step):
//!   Keys: HKDF-SHA256(salt "homestead-hs1-v1", ikm = token bytes),
//!     info "hs1 k_auth" / "hs1 k_offer" / "hs1 k_topic" /
//!     "hs1 k_session_root" / "hs1 k_relay", 32 bytes each.
//!     key_id is the first 8 bytes of HMAC-SHA256(k_auth,
//!     "hs1 key id") — it names the
//!     pairing in the clear without revealing anything usable.
//!   Handshake (3 messages, TCP frames or UDP datagrams):
//!     1 HELLO   initiator -> responder:
//!         key_id(8) || client_nonce(16) || aead_nonce(12) ||
//!         AES-256-GCM(k_auth, JSON {v,ts,machine_id,role,pad},
//!         AAD "hs1 hello" || key_id || client_nonce)
//!       machine_id is the responder the initiator expects ("" =
//!       any); a mismatch is silently dropped (pinning).
//!     2 ACK     responder -> initiator:
//!         server_nonce(16) || client_nonce(16) || aead_nonce(12) ||
//!         AES-256-GCM(k_auth, JSON {v,ts,machine_id,client_nonce,
//!         pad}, AAD "hs1 ack" || client_nonce || server_nonce)
//!     3 CONFIRM initiator -> responder, under the session key:
//!         session_id(8) || AES-256-GCM(k_i2r, JSON {v,ts,
//!         server_nonce}, AAD "hs1 confirm" || session_id),
//!         GCM nonce = direction byte || seq 0.
//!   Session keys: HKDF-SHA256(salt client_nonce||server_nonce,
//!     ikm k_session_root, info "hs1 session i2r" / "hs1 session
//!     r2i"). session_id = first 8 bytes of
//!     SHA256(client_nonce || server_nonce).
//!   Data: AES-256-GCM(session key, JSON) with GCM nonce
//!     [dir, seq BE u32, 0...] and AAD "hs1 data" || session_id ||
//!     seq. JSON is a request {id,method,path,body} dispatching
//!     the same route semantics as the LAN HTTP endpoint, or a
//!     response {id,status,body}. Either side may send requests
//!     (desktop asks the phone to ring over a session the phone
//!     opened). Seq starts at 1 per direction; a 128-wide replay
//!     window plus request-id dedupe in the dispatcher mean a
//!     retransmitted reboot fires exactly once.
//!   TCP framing: "HS1\x01" || type(1) || seq(4 BE) || len(4 BE)
//!     || payload, every frame. Types: 1 hello, 2 ack, 3 confirm,
//!     4 data. The magic is how port 18781 tells HS1 from HTTP:
//!     private/loopback peers may speak plain HTTP as before,
//!     public peers get HS1 only and HTTP is silently refused.
//!   UDP datagrams (21-byte header): "HS1\x01" || type(1) || session_id(8) ||
//!     seq(4 BE) || frag_idx(2 BE) || frag_count(2 BE) || payload,
//!     never over 1200 bytes; data ciphertext is fragmented and
//!     the requester retransmits until answered.
//!   Pre-auth abuse control: per-IP + global rate limit on new
//!     handshake nonces, silent drop on anything invalid, ack no
//!     larger than the hello (both padded), so no amplification.
//!
//! Rendezvous is an ntfy.sh HTTPS mailbox. Topics are
//! HMAC(k_topic, direction) — unguessable, never logged. The
//! desktop publishes AEAD-sealed, padded presence (candidates
//! only: IPv6, mapped, STUN reflexive, LAN; on change + 2-hour
//! heartbeat) and both sides exchange 60-second offers to set up
//! hole-punch / Find My Phone sessions. Presence and offers only
//! tell the two ends where to knock; HS1 does the rest directly.
//!
//! Relay rung (last resort, when no direct rung connects — e.g.
//! symmetric NAT on both ends with no IPv6/mapping): sealed
//! request/response frames ride the same mailbox topics
//! (phone->desktop on topic(true), desktop->phone on
//! topic(false)). A frame is JSON padded to exactly 2048 bytes,
//! AES-256-GCM under k_relay with AAD "hs1 relay", published as
//! base64url(nonce || ciphertext), so the mailbox operator sees
//! only fixed-size ciphertext on an unguessable topic — timing
//! and count, never content. Requests are
//! {kind:"relay-req",v,ts,id,machine_id,method,path,body} and
//! answers {kind:"relay-resp",v,ts,id,machine_id,status,body}.
//! The desktop answers only an allowlist (GET /power/status,
//! /power/identity, /power/stats; POST /power/hibernate,
//! /power/sleep, /power/reboot) and asks the phone only
//! /find/ring|stop|location, after the direct-session wait
//! fails. Limits: timestamps fresh within 120 s, machine_id
//! pinned to this PC, at most 40 relay requests/minute, request
//! ids deduped (last 128 answers cached and republished, never
//! re-dispatched — a retried reboot fires once), stats answers
//! cached 4 s, and a body that cannot fit the 2048-byte frame is
//! answered with a small error instead of an oversized publish.
//! Relay is slower and mailbox-dependent by design; every direct
//! rung is preferred and tried first. All mailbox publishes
//! (presence, offers, relay) share one serialized gate with
//! exponential backoff on ntfy HTTP 429, so a rate-limited
//! mailbox is never hammered by retries.
//!
//! Port mapping (desktop/service only, whoever owns 18781):
//! PCP, then NAT-PMP, then UPnP IGD, hand-rolled with std +
//! reqwest. Only TCP+UDP 18781 mapped to this machine, 3600 s
//! lease renewed at half-life, deleted when the toggle goes
//! off. 18780/18782 are never mapped. STUN is hand-rolled too;
//! two servers from one socket detect symmetric NAT for honest
//! wording. No port spraying; the relay above is the only
//! non-direct rung.

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Key, Nonce};
use base64::Engine;
use rand::RngCore;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, VecDeque};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex, OnceLock, Weak};
use std::time::{Duration, Instant};

pub const MAGIC: &[u8; 4] = b"HS1\x01";
pub const T_HELLO: u8 = 1;
pub const T_ACK: u8 = 2;
pub const T_CONFIRM: u8 = 3;
pub const T_DATA: u8 = 4;
const MAX_TCP_FRAME: usize = 1_048_576;
const MAX_UDP_DATAGRAM: usize = 1200;
const UDP_FRAG_PAYLOAD: usize = 1000;
const TS_WINDOW_SECS: u64 = 180;
pub const PRESENCE_PAD: usize = 1536;
pub const OFFER_PAD: usize = 1024;
/// Relay frames pad to exactly this plaintext size; anything
/// that cannot fit is never published oversized.
pub const RELAY_PAD: usize = 2048;
const RELAY_MAX_SEALED_CHARS: usize = 4096;
const RELAY_TS_WINDOW_SECS: u64 = 120;
const RELAY_RATE_PER_MIN: usize = 40;
const RELAY_DEDUPE_MAX: usize = 128;
const RELAY_STATS_CACHE: Duration = Duration::from_secs(4);
/// Presence heartbeat: republish unchanged candidates this
/// often. Change-driven publishes are the norm; the heartbeat
/// is only a backstop, so 6 hours (was 2) eases ntfy load 3x
/// with no staleness regression — Companion trusts cached
/// presence for 8 h and polls the mailbox 12 h back, and any
/// direct contact refreshes candidates immediately.
const PRESENCE_HEARTBEAT: Duration = Duration::from_secs(6 * 3600);
/// Floor between change-driven presence publishes, so flapping
/// candidates (STUN port, mapping error text) cannot turn into
/// a publish every manager tick and trip ntfy rate limits.
const PRESENCE_MIN_INTERVAL: Duration = Duration::from_secs(600);

/// Presence publish decision (patched 2026-12-25). Pure.
/// Publish only when reachability content changed (debounced
/// by PRESENCE_MIN_INTERVAL) or the slow heartbeat is due,
/// and never inside a failure-backoff window. The field log
/// showed a 429 retry every ~5 min all day: a failed publish
/// left last_publish untouched, so heartbeat_due stayed true
/// and every backoff expiry re-tried at the 5-min cap.
pub fn presence_publish_due(
    changed: bool,
    since_last_publish: Option<Duration>,
    retry_window_open: bool,
) -> bool {
    if !retry_window_open {
        return false;
    }
    let heartbeat_due = since_last_publish
        .map(|d| d >= PRESENCE_HEARTBEAT).unwrap_or(true);
    let change_due = since_last_publish
        .map(|d| d >= PRESENCE_MIN_INTERVAL).unwrap_or(true);
    (changed && change_due) || heartbeat_due
}
const NTFY_BASE: &str = "https://ntfy.sh";

fn log(line: &str) {
    crate::hap::tstat_log(line);
}

pub fn now_secs() -> u64 {
    crate::power::now_secs()
}

/// Mask a host for logs: enough to tell whether two
/// endpoints are the same machine/subnet, never the full
/// address (diagnostics bundles get shared). IPv4 keeps
/// the first two octets + last octet class only via x;
/// IPv6 keeps the first group. Pure.
pub fn mask_host(host: &str) -> String {
    if let Ok(v4) = host.parse::<Ipv4Addr>() {
        let o = v4.octets();
        return format!("{}.{}.x.x", o[0], o[1]);
    }
    if host.contains(':') {
        let first = host.split(':').next().unwrap_or("");
        return format!("{first}:…");
    }
    if host.is_empty() { "none".into() } else { "host".into() }
}

/// Masked "host:port" for transition logs. Pure.
pub fn mask_endpoint(ep: &Option<(String, u16)>) -> String {
    match ep {
        Some((h, port)) => format!("{}:{port}", mask_host(h)),
        None => "none".into(),
    }
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn unhex(s: &str) -> Option<Vec<u8>> {
    if s.len() % 2 != 0 {
        return None;
    }
    (0..s.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&s[i..i + 2], 16).ok())
        .collect()
}

fn random<const N: usize>() -> [u8; N] {
    let mut b = [0u8; N];
    rand::thread_rng().fill_bytes(&mut b);
    b
}

/// HMAC-SHA256 by hand (sha2 is already in the tree; no new deps).
pub fn hmac_sha256(key: &[u8], msg: &[u8]) -> [u8; 32] {
    let mut k = [0u8; 64];
    if key.len() > 64 {
        k[..32].copy_from_slice(&Sha256::digest(key));
    } else {
        k[..key.len()].copy_from_slice(key);
    }
    let mut inner = Sha256::new();
    inner.update(k.iter().map(|b| b ^ 0x36).collect::<Vec<_>>());
    inner.update(msg);
    let inner_hash = inner.finalize();
    let mut outer = Sha256::new();
    outer.update(k.iter().map(|b| b ^ 0x5c).collect::<Vec<_>>());
    outer.update(inner_hash);
    outer.finalize().into()
}

fn hkdf(ikm: &[u8], salt: &[u8], info: &[u8]) -> [u8; 32] {
    let hk = hkdf::Hkdf::<Sha256>::new(Some(salt), ikm);
    let mut out = [0u8; 32];
    hk.expand(info, &mut out).expect("32-byte expand");
    out
}

/// Keys derived from the pairing token. The token itself is only
/// ever an HKDF input here; it is never transmitted outside LAN.
#[derive(Clone)]
pub struct Keys {
    pub k_auth: [u8; 32],
    pub k_offer: [u8; 32],
    pub k_topic: [u8; 32],
    pub k_session_root: [u8; 32],
    pub k_relay: [u8; 32],
    pub key_id: [u8; 8],
}

pub fn derive_keys(token: &str) -> Option<Keys> {
    if token.is_empty() {
        return None;
    }
    // fresh_token() is 32 random bytes, base64url. Anything else
    // (a legacy/hand-set token) is hashed to 32 bytes so HS1 still
    // works as long as both ends hold the same string.
    let ikm: Vec<u8> = match base64::engine::general_purpose::URL_SAFE_NO_PAD.decode(token) {
        Ok(raw) if raw.len() == 32 => raw,
        _ => Sha256::digest(token.as_bytes()).to_vec(),
    };
    let salt = b"homestead-hs1-v1";
    let k_auth = hkdf(&ikm, salt, b"hs1 k_auth");
    let key_id_full = hmac_sha256(&k_auth, b"hs1 key id");
    let mut key_id = [0u8; 8];
    key_id.copy_from_slice(&key_id_full[..8]);
    Some(Keys {
        k_auth,
        k_offer: hkdf(&ikm, salt, b"hs1 k_offer"),
        k_topic: hkdf(&ikm, salt, b"hs1 k_topic"),
        k_session_root: hkdf(&ikm, salt, b"hs1 k_session_root"),
        k_relay: hkdf(&ikm, salt, b"hs1 k_relay"),
        key_id,
    })
}

impl Keys {
    /// Rendezvous mailbox topic for one direction. Unguessable
    /// without the token; never log the result.
    pub fn topic(&self, to_desktop: bool) -> String {
        let mac = hmac_sha256(
            &self.k_topic,
            if to_desktop { b"hs1 topic to-desktop" } else { b"hs1 topic to-phone" },
        );
        format!("hs1-{}", &hex(&mac)[..32])
    }
    fn session_keys(&self, client_nonce: &[u8; 16], server_nonce: &[u8; 16]) -> SessionKeys {
        let mut salt = Vec::with_capacity(32);
        salt.extend_from_slice(client_nonce);
        salt.extend_from_slice(server_nonce);
        SessionKeys {
            i2r: hkdf(&self.k_session_root, &salt, b"hs1 session i2r"),
            r2i: hkdf(&self.k_session_root, &salt, b"hs1 session r2i"),
            session_id: session_id(client_nonce, server_nonce),
        }
    }
}

#[derive(Clone)]
pub struct SessionKeys {
    pub i2r: [u8; 32],
    pub r2i: [u8; 32],
    pub session_id: [u8; 8],
}

pub fn session_id(client_nonce: &[u8; 16], server_nonce: &[u8; 16]) -> [u8; 8] {
    let mut h = Sha256::new();
    h.update(client_nonce);
    h.update(server_nonce);
    let d = h.finalize();
    let mut id = [0u8; 8];
    id.copy_from_slice(&d[..8]);
    id
}

fn aead_seal(key: &[u8; 32], nonce: &[u8; 12], aad: &[u8], plain: &[u8]) -> Vec<u8> {
    let cipher = Aes256Gcm::new(Key::<Aes256Gcm>::from_slice(key));
    cipher
        .encrypt(Nonce::from_slice(nonce), Payload { msg: plain, aad })
        .expect("aes-gcm seal")
}

fn aead_open(key: &[u8; 32], nonce: &[u8; 12], aad: &[u8], ct: &[u8]) -> Option<Vec<u8>> {
    let cipher = Aes256Gcm::new(Key::<Aes256Gcm>::from_slice(key));
    cipher.decrypt(Nonce::from_slice(nonce), Payload { msg: ct, aad }).ok()
}

/// JSON padded to a fixed plaintext size with a "pad" field, so
/// handshake/mailbox message sizes reveal nothing and an ack is
/// never larger than the hello that prompted it.
fn padded_json(mut v: Value, target: usize) -> Vec<u8> {
    if v.is_object() {
        v.as_object_mut().unwrap()
            .insert("pad".into(), Value::String(String::new()));
        let base = v.to_string().len();
        if base < target {
            v.as_object_mut().unwrap()
                .insert("pad".into(), Value::String(" ".repeat(target - base)));
        }
    }
    v.to_string().into_bytes()
}

fn ts_fresh(ts: u64, now: u64) -> bool {
    ts.abs_diff(now) <= TS_WINDOW_SECS
}

// ---- handshake codecs (pure; unit-tested with fixed vectors) ----

pub fn make_hello(
    keys: &Keys,
    client_nonce: &[u8; 16],
    aead_nonce: &[u8; 12],
    ts: u64,
    expect_machine_id: &str,
    role: &str,
) -> Vec<u8> {
    let plain = padded_json(
        json!({"v": 1, "ts": ts, "machine_id": expect_machine_id, "role": role}),
        256,
    );
    let mut aad = b"hs1 hello".to_vec();
    aad.extend_from_slice(&keys.key_id);
    aad.extend_from_slice(client_nonce);
    let ct = aead_seal(&keys.k_auth, aead_nonce, &aad, &plain);
    let mut out = Vec::new();
    out.extend_from_slice(&keys.key_id);
    out.extend_from_slice(client_nonce);
    out.extend_from_slice(aead_nonce);
    out.extend_from_slice(&ct);
    out
}

/// Returns (client_nonce, hello JSON). None = silently drop:
/// wrong pairing, bad AEAD, stale timestamp, or the initiator
/// pinned a different machine_id than ours.
pub fn parse_hello(
    keys: &Keys,
    payload: &[u8],
    self_machine_id: &str,
    expect_role: &str,
    now: u64,
) -> Option<([u8; 16], Value)> {
    if payload.len() < 8 + 16 + 12 + 16 {
        return None;
    }
    if payload[..8] != keys.key_id {
        return None;
    }
    let mut client_nonce = [0u8; 16];
    client_nonce.copy_from_slice(&payload[8..24]);
    let mut nonce = [0u8; 12];
    nonce.copy_from_slice(&payload[24..36]);
    let mut aad = b"hs1 hello".to_vec();
    aad.extend_from_slice(&keys.key_id);
    aad.extend_from_slice(&client_nonce);
    let plain = aead_open(&keys.k_auth, &nonce, &aad, &payload[36..])?;
    let v: Value = serde_json::from_slice(&plain).ok()?;
    if v["v"].as_u64() != Some(1) || !ts_fresh(v["ts"].as_u64()?, now) {
        return None;
    }
    if v["role"].as_str() != Some(expect_role) {
        return None;
    }
    let pinned = v["machine_id"].as_str().unwrap_or("");
    if !pinned.is_empty() && pinned != self_machine_id {
        return None;
    }
    Some((client_nonce, v))
}

pub fn make_ack(
    keys: &Keys,
    client_nonce: &[u8; 16],
    server_nonce: &[u8; 16],
    aead_nonce: &[u8; 12],
    ts: u64,
    self_machine_id: &str,
) -> Vec<u8> {
    let plain = padded_json(
        json!({"v": 1, "ts": ts, "machine_id": self_machine_id,
               "client_nonce": hex(client_nonce)}),
        256,
    );
    let mut aad = b"hs1 ack".to_vec();
    aad.extend_from_slice(client_nonce);
    aad.extend_from_slice(server_nonce);
    let ct = aead_seal(&keys.k_auth, aead_nonce, &aad, &plain);
    let mut out = Vec::new();
    out.extend_from_slice(server_nonce);
    out.extend_from_slice(client_nonce);
    out.extend_from_slice(aead_nonce);
    out.extend_from_slice(&ct);
    out
}

/// Returns (server_nonce, ack JSON); verifies the ack answers
/// our hello and the responder is the machine we pinned.
pub fn parse_ack(
    keys: &Keys,
    payload: &[u8],
    client_nonce: &[u8; 16],
    expect_machine_id: &str,
    now: u64,
) -> Option<([u8; 16], Value)> {
    if payload.len() < 16 + 16 + 12 + 16 {
        return None;
    }
    let mut server_nonce = [0u8; 16];
    server_nonce.copy_from_slice(&payload[..16]);
    if &payload[16..32] != client_nonce {
        return None;
    }
    let mut nonce = [0u8; 12];
    nonce.copy_from_slice(&payload[32..44]);
    let mut aad = b"hs1 ack".to_vec();
    aad.extend_from_slice(client_nonce);
    aad.extend_from_slice(&server_nonce);
    let plain = aead_open(&keys.k_auth, &nonce, &aad, &payload[44..])?;
    let v: Value = serde_json::from_slice(&plain).ok()?;
    if v["v"].as_u64() != Some(1) || !ts_fresh(v["ts"].as_u64()?, now) {
        return None;
    }
    if v["client_nonce"].as_str() != Some(&hex(client_nonce)) {
        return None;
    }
    let mid = v["machine_id"].as_str().unwrap_or("");
    if !expect_machine_id.is_empty() && mid != expect_machine_id {
        return None;
    }
    Some((server_nonce, v))
}

fn data_nonce(initiator_to_responder: bool, seq: u32) -> [u8; 12] {
    let mut n = [0u8; 12];
    n[0] = if initiator_to_responder { 0 } else { 1 };
    n[1..5].copy_from_slice(&seq.to_be_bytes());
    n
}

fn data_aad(session_id: &[u8; 8], seq: u32) -> Vec<u8> {
    let mut aad = b"hs1 data".to_vec();
    aad.extend_from_slice(session_id);
    aad.extend_from_slice(&seq.to_be_bytes());
    aad
}

pub fn make_confirm(sk: &SessionKeys, server_nonce: &[u8; 16], ts: u64) -> Vec<u8> {
    let plain = json!({"v": 1, "ts": ts, "server_nonce": hex(server_nonce)})
        .to_string()
        .into_bytes();
    let mut aad = b"hs1 confirm".to_vec();
    aad.extend_from_slice(&sk.session_id);
    let ct = aead_seal(&sk.i2r, &data_nonce(true, 0), &aad, &plain);
    let mut out = sk.session_id.to_vec();
    out.extend_from_slice(&ct);
    out
}

pub fn parse_confirm(
    sk: &SessionKeys,
    payload: &[u8],
    server_nonce: &[u8; 16],
    now: u64,
) -> bool {
    if payload.len() < 8 + 16 || payload[..8] != sk.session_id {
        return false;
    }
    let mut aad = b"hs1 confirm".to_vec();
    aad.extend_from_slice(&sk.session_id);
    let Some(plain) = aead_open(&sk.i2r, &data_nonce(true, 0), &aad, &payload[8..]) else {
        return false;
    };
    let Ok(v) = serde_json::from_slice::<Value>(&plain) else { return false };
    v["v"].as_u64() == Some(1)
        && v["ts"].as_u64().map(|ts| ts_fresh(ts, now)).unwrap_or(false)
        && v["server_nonce"].as_str() == Some(&hex(server_nonce))
}

pub fn seal_data(sk: &SessionKeys, from_initiator: bool, seq: u32, plain: &[u8]) -> Vec<u8> {
    let key = if from_initiator { &sk.i2r } else { &sk.r2i };
    aead_seal(key, &data_nonce(from_initiator, seq), &data_aad(&sk.session_id, seq), plain)
}

pub fn open_data(sk: &SessionKeys, from_initiator: bool, seq: u32, ct: &[u8]) -> Option<Vec<u8>> {
    let key = if from_initiator { &sk.i2r } else { &sk.r2i };
    aead_open(key, &data_nonce(from_initiator, seq), &data_aad(&sk.session_id, seq), ct)
}

/// 128-wide sliding replay window over data seq numbers.
#[derive(Default)]
pub struct ReplayWindow {
    highest: u32,
    seen: u128,
}
impl ReplayWindow {
    /// True if seq is new (and records it). Retransmits are
    /// handled by the dedupe cache before this is consulted.
    pub fn check_and_mark(&mut self, seq: u32) -> bool {
        if seq == 0 {
            return false;
        }
        if seq > self.highest {
            let shift = seq - self.highest;
            self.seen = if shift >= 128 { 0 } else { self.seen << shift };
            self.highest = seq;
            self.seen |= 1;
            true
        } else {
            let back = self.highest - seq;
            if back >= 128 {
                return false;
            }
            let bit = 1u128 << back;
            if self.seen & bit != 0 {
                false
            } else {
                self.seen |= bit;
                true
            }
        }
    }
    pub fn seen(&self, seq: u32) -> bool {
        if seq == 0 || seq > self.highest {
            return false;
        }
        let back = self.highest - seq;
        back < 128 && (self.seen >> back) & 1 == 1
    }
}

/// Pre-auth rate limit: new handshake nonces per IP + globally.
/// Retransmits of a known nonce don't count (punch retries the
/// same hello), invalid hellos do.
pub struct RateLimiter {
    per_ip: HashMap<IpAddr, VecDeque<Instant>>,
    global: VecDeque<Instant>,
}
impl Default for RateLimiter {
    fn default() -> Self {
        RateLimiter { per_ip: HashMap::new(), global: VecDeque::new() }
    }
}
impl RateLimiter {
    pub fn allow(&mut self, ip: IpAddr) -> bool {
        let now = Instant::now();
        let cutoff = now - Duration::from_secs(60);
        while self.global.front().map(|t| *t < cutoff).unwrap_or(false) {
            self.global.pop_front();
        }
        if self.global.len() >= 300 {
            return false;
        }
        let entry = self.per_ip.entry(ip).or_default();
        while entry.front().map(|t| *t < cutoff).unwrap_or(false) {
            entry.pop_front();
        }
        if entry.len() >= 30 {
            return false;
        }
        entry.push_back(now);
        self.global.push_back(now);
        if self.per_ip.len() > 4096 {
            self.per_ip.retain(|_, q| !q.is_empty());
        }
        true
    }
}

// ---- peer classification ----

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum PeerClass {
    Loopback,
    Private,
    Public,
}

pub fn classify(ip: IpAddr) -> PeerClass {
    match ip {
        IpAddr::V4(v4) => classify_v4(v4),
        IpAddr::V6(v6) => {
            if let Some(v4) = v6.to_ipv4_mapped() {
                return classify_v4(v4);
            }
            if v6.is_loopback() {
                PeerClass::Loopback
            } else if is_private_v6(v6) {
                PeerClass::Private
            } else {
                PeerClass::Public
            }
        }
    }
}

fn classify_v4(v4: Ipv4Addr) -> PeerClass {
    let o = v4.octets();
    if v4.is_loopback() {
        PeerClass::Loopback
    } else if v4.is_private()
        || v4.is_link_local()
        || (o[0] == 100 && (64..128).contains(&o[1])) // CGNAT / Tailscale
        || o[0] == 0
    {
        PeerClass::Private
    } else {
        PeerClass::Public
    }
}

fn is_private_v6(v6: Ipv6Addr) -> bool {
    let seg = v6.segments();
    // fe80::/10 link-local, fc00::/7 unique-local.
    (seg[0] & 0xffc0) == 0xfe80 || (seg[0] & 0xfe00) == 0xfc00 || v6.is_unspecified()
}

/// Globally routable IPv6 (a candidate worth publishing):
/// not loopback/link-local/ULA/multicast/documentation.
pub fn is_global_ipv6(v6: Ipv6Addr) -> bool {
    let seg = v6.segments();
    !v6.is_loopback()
        && !v6.is_unspecified()
        && !v6.is_multicast()
        && !is_private_v6(v6)
        && !(seg[0] == 0x2001 && seg[1] == 0x0db8) // documentation
        && seg[0] != 0 //  ::/16 reserved (incl. v4-compatible)
}

/// Parse global IPv6 addresses out of ipconfig / ifconfig /
/// `ip -6 addr` output (std has no interface enumeration).
pub fn parse_ipv6_candidates(text: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for token in text.split(|c: char| c.is_whitespace() || c == ',' || c == '(' || c == ')') {
        let t = token.trim().trim_end_matches('%').split('%').next().unwrap_or("");
        let t = t.split('/').next().unwrap_or("");
        if let Ok(v6) = t.parse::<Ipv6Addr>() {
            if is_global_ipv6(v6) {
                let s = v6.to_string();
                if !out.contains(&s) {
                    out.push(s);
                }
            }
        }
    }
    out
}

/// This machine's global IPv6 candidates: OS interface listing
/// plus the UDP-connect source-address trick (preferred route).
pub fn ipv6_candidates() -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    if let Ok(sock) = UdpSocket::bind("[::]:0") {
        if sock.connect("[2001:4860:4860::8888]:80").is_ok() {
            if let Ok(addr) = sock.local_addr() {
                if let IpAddr::V6(v6) = addr.ip() {
                    if is_global_ipv6(v6) {
                        out.push(v6.to_string());
                    }
                }
            }
        }
    }
    let (program, args): (&str, &[&str]) = if cfg!(target_os = "windows") {
        ("ipconfig", &[])
    } else if cfg!(target_os = "macos") {
        ("ifconfig", &[])
    } else {
        ("ip", &["-6", "addr", "show", "scope", "global"])
    };
    let mut cmd = std::process::Command::new(program);
    cmd.args(args);
    let arg_strings: Vec<String> =
        args.iter().map(|a| a.to_string()).collect();
    if let Ok(output) = crate::output_logged(
        "outside-ipv6-probe", program, &arg_strings, &mut cmd) {
        for cand in parse_ipv6_candidates(&String::from_utf8_lossy(&output.stdout)) {
            if !out.contains(&cand) {
                out.push(cand);
            }
        }
    }
    out.truncate(4);
    out
}

/// Default gateway from OS routing output (pure parsers tested).
pub fn parse_gateway(text: &str) -> Option<Ipv4Addr> {
    for line in text.lines() {
        let lower = line.to_lowercase();
        // Windows ipconfig: "Default Gateway . . . : 192.168.1.1"
        // macOS route:      "gateway: 192.168.1.1"
        // Linux ip route:   "default via 192.168.1.1 dev eth0"
        let candidate = if lower.contains("default gateway") || lower.trim_start().starts_with("gateway:") {
            line.rsplit(':').next().unwrap_or("").trim().to_string()
        } else if lower.trim_start().starts_with("default via ") {
            line.split_whitespace().nth(2).unwrap_or("").to_string()
        } else {
            continue;
        };
        if let Ok(ip) = candidate.parse::<Ipv4Addr>() {
            if !ip.is_unspecified() {
                return Some(ip);
            }
        }
    }
    None
}

pub fn default_gateway() -> Option<Ipv4Addr> {
    let attempts: Vec<(&str, Vec<&str>)> = if cfg!(target_os = "windows") {
        vec![("ipconfig", vec![])]
    } else if cfg!(target_os = "macos") {
        vec![("route", vec!["-n", "get", "default"])]
    } else {
        vec![("ip", vec!["route", "show", "default"])]
    };
    for (program, args) in attempts {
        let mut cmd = std::process::Command::new(program);
        cmd.args(&args);
        let arg_strings: Vec<String> =
            args.iter().map(|a| a.to_string()).collect();
        if let Ok(output) = crate::output_logged(
            "outside-gateway-probe", program, &arg_strings,
            &mut cmd) {
            if let Some(gw) = parse_gateway(&String::from_utf8_lossy(&output.stdout)) {
                return Some(gw);
            }
        }
    }
    None
}

// ---- shared state: toggle, pairing, status line ----

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Mode {
    /// Default: on once a phone is paired, off before.
    Auto,
    On,
    Off,
}
impl Mode {
    pub fn as_str(self) -> &'static str {
        match self {
            Mode::Auto => "auto",
            Mode::On => "on",
            Mode::Off => "off",
        }
    }
    pub fn parse(s: &str) -> Mode {
        match s {
            "on" => Mode::On,
            // Legacy stored "off" migrates to on (2026-12-30):
            // outside-network access has no toggle anymore.
            _ => Mode::Auto,
        }
    }
    pub fn from_config(v: Option<bool>) -> Mode {
        match v {
            Some(true) => Mode::On,
            // Legacy stored false migrates to on (2026-12-30).
            _ => Mode::Auto,
        }
    }
}

/// Outside-access state shared by desktop UI, endpoint owner
/// (desktop or SYSTEM service) and the manager threads. No
/// exposure before pairing: effective() is false until a phone
/// has paired, whatever the toggle says.
pub struct OutsideState {
    mode: Mutex<Mode>,
    paired: AtomicBool,
    status: Mutex<String>,
}
impl OutsideState {
    pub fn new(mode: Mode, paired: bool) -> Arc<OutsideState> {
        Arc::new(OutsideState {
            mode: Mutex::new(mode),
            paired: AtomicBool::new(paired),
            status: Mutex::new(String::new()),
        })
    }
    pub fn mode(&self) -> Mode {
        *self.mode.lock().unwrap()
    }
    pub fn set_mode(&self, mode: Mode) {
        // Off no longer exists as a choice; normalize any
        // legacy caller/config value to Auto (on once paired).
        *self.mode.lock().unwrap() =
            if mode == Mode::Off { Mode::Auto } else { mode };
    }
    pub fn paired(&self) -> bool {
        self.paired.load(Ordering::Relaxed)
    }
    pub fn note_paired(&self) {
        self.paired.store(true, Ordering::Relaxed);
    }
    pub fn set_paired(&self, paired: bool) {
        self.paired.store(paired, Ordering::Relaxed);
    }
    pub fn effective(&self) -> bool {
        // Always on once paired; nothing exposed before pairing.
        self.paired()
    }
    pub fn status(&self) -> String {
        let s = self.status.lock().unwrap().clone();
        if !s.is_empty() {
            return s;
        }
        if !self.paired() {
            "Off — pair a phone first; nothing is exposed before pairing.".into()
        } else {
            "Starting…".into()
        }
    }
    pub fn set_status(&self, s: String) {
        *self.status.lock().unwrap() = s;
    }
}

/// Route dispatch shared by LAN HTTP and HS1: (method, path,
/// body, peer class, via HS1, request id) -> (status, JSON body,
/// power action to run after the reply is sent). Auth is the
/// caller's job (bearer token on LAN, HS1 handshake outside).
pub type DispatchFn = Arc<
    dyn Fn(&str, &str, &Value, PeerClass, bool, Option<&str>) -> (u16, Value, Option<String>)
        + Send
        + Sync,
>;

// ---- candidates / presence / offers ----

#[derive(Clone, Default, Debug)]
pub struct Candidates {
    pub ipv6: Vec<String>,
    pub mapped: Option<(String, u16)>, // host, TCP port
    pub mapped_udp_port: Option<u16>,
    pub srflx: Option<(String, u16)>,
    pub lan: Option<(String, u16)>,
    pub nat: String, // "cone" | "symmetric" | "unknown" | ""
    pub mapping_error: String,
}

impl Candidates {
    pub fn to_json(&self) -> Value {
        json!({
            "ipv6": self.ipv6,
            "mapped": self.mapped.as_ref().map(|(h, p)| json!({"host": h, "port": p})),
            "mapped_udp_port": self.mapped_udp_port,
            "srflx": self.srflx.as_ref().map(|(h, p)| json!({"host": h, "port": p})),
            "lan": self.lan.as_ref().map(|(h, p)| json!({"host": h, "port": p})),
            "nat": self.nat,
            "mapping_error": self.mapping_error,
        })
    }
    pub fn from_json(v: &Value) -> Candidates {
        let pair = |k: &str| -> Option<(String, u16)> {
            let o = v.get(k)?;
            let host = o["host"].as_str()?.to_string();
            let port = o["port"].as_u64()? as u16;
            if host.is_empty() || port == 0 {
                None
            } else {
                Some((host, port))
            }
        };
        Candidates {
            ipv6: v["ipv6"]
                .as_array()
                .map(|a| {
                    a.iter()
                        .filter_map(|x| x.as_str().map(|s| s.to_string()))
                        .collect()
                })
                .unwrap_or_default(),
            mapped: pair("mapped"),
            mapped_udp_port: v["mapped_udp_port"].as_u64().map(|p| p as u16),
            srflx: pair("srflx"),
            lan: pair("lan"),
            nat: v["nat"].as_str().unwrap_or("").to_string(),
            mapping_error: v["mapping_error"].as_str().unwrap_or("").to_string(),
        }
    }
    /// UDP punch targets, best first.
    pub fn udp_targets(&self, default_port: u16) -> Vec<SocketAddr> {
        let mut out: Vec<SocketAddr> = Vec::new();
        let mut push = |host: &str, port: u16| {
            if let Ok(ip) = host.parse::<IpAddr>() {
                let addr = SocketAddr::new(ip, port);
                if !out.contains(&addr) {
                    out.push(addr);
                }
            }
        };
        if let Some((h, p)) = &self.srflx {
            push(h, *p);
        }
        if let Some((h, p)) = &self.mapped {
            push(h, self.mapped_udp_port.unwrap_or(*p));
        }
        for h in &self.ipv6 {
            push(h, default_port);
        }
        if let Some((h, p)) = &self.lan {
            push(h, *p);
        }
        out
    }
}

/// Seal a mailbox message (presence/offer): AEAD under k_offer,
/// padded to a fixed size, base64url(nonce || ciphertext).
pub fn seal_mailbox(keys: &Keys, v: Value, pad_to: usize) -> String {
    let plain = padded_json(v, pad_to);
    let nonce = random::<12>();
    let ct = aead_seal(&keys.k_offer, &nonce, b"hs1 mailbox", &plain);
    let mut raw = nonce.to_vec();
    raw.extend_from_slice(&ct);
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(raw)
}

pub fn open_mailbox(keys: &Keys, sealed: &str) -> Option<Value> {
    let raw = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(sealed.trim())
        .ok()?;
    if raw.len() < 12 + 16 {
        return None;
    }
    let mut nonce = [0u8; 12];
    nonce.copy_from_slice(&raw[..12]);
    let plain = aead_open(&keys.k_offer, &nonce, b"hs1 mailbox", &raw[12..])?;
    serde_json::from_slice(&plain).ok()
}

// ---- relay rung: sealed frames over the mailbox ----

/// Seal one relay frame: JSON padded to exactly RELAY_PAD
/// bytes, AES-256-GCM under k_relay (AAD "hs1 relay"),
/// base64url(nonce || ciphertext). None when the JSON cannot
/// fit the fixed frame — callers answer with a small error
/// frame instead of ever publishing oversized.
pub fn seal_relay(keys: &Keys, v: &Value) -> Option<String> {
    seal_relay_z(keys, v, false)
}

/// Relay compression (v2.6.0): deflate INSIDE the sealed
/// envelope, only when the peer advertised relay_z (caps in
/// presence/status, or in its sealed relay-req). Compressed
/// frames pad to the next 512-byte bucket instead of the full
/// 2048 — smaller on ntfy, still padded. Old peers only ever
/// receive the plain fixed-size form; receivers accept both.
/// Decompression is capped (bomb guard) in relay_decode.
pub const RELAY_Z_CAP: &str = "relay_z";
const RELAY_MAX_INFLATED: usize = 64 * 1024;

pub fn relay_encode(v: &Value, peer_supports_z: bool) -> Value {
    if !peer_supports_z {
        return v.clone();
    }
    let raw = v.to_string().into_bytes();
    use std::io::Write;
    let mut enc = flate2::write::DeflateEncoder::new(
        Vec::new(), flate2::Compression::best());
    if enc.write_all(&raw).is_err() {
        return v.clone();
    }
    let Ok(packed) = enc.finish() else { return v.clone() };
    if packed.len() + 24 >= raw.len() {
        return v.clone();
    }
    use base64::Engine;
    json!({
        "z": 1, "n": raw.len(),
        "d": base64::engine::general_purpose::STANDARD.encode(packed),
    })
}

pub fn relay_decode(frame: &Value) -> Option<Value> {
    if frame["z"].as_u64() != Some(1) {
        return Some(frame.clone());
    }
    let declared = frame["n"].as_u64()? as usize;
    if declared == 0 || declared > RELAY_MAX_INFLATED {
        return None;
    }
    use base64::Engine;
    let packed = base64::engine::general_purpose::STANDARD
        .decode(frame["d"].as_str()?)
        .ok()?;
    if packed.len() > RELAY_MAX_INFLATED {
        return None;
    }
    use std::io::Read;
    let mut dec = flate2::read::DeflateDecoder::new(&packed[..]);
    // Read at most declared+1 bytes: a bomb is rejected the
    // moment it exceeds its declared size, never allocated.
    let mut raw = Vec::with_capacity(declared);
    let mut limited = dec.by_ref().take(declared as u64 + 1);
    limited.read_to_end(&mut raw).ok()?;
    if raw.len() != declared {
        return None;
    }
    serde_json::from_slice(&raw).ok()
}

/// Whether the paired phone advertised relay_z (in its
/// register-phone body or find-ready offer). Desktop->phone
/// relay frames compress only when this is known true; an
/// older Companion therefore only ever receives plain frames.
fn phone_supports_z() -> &'static std::sync::atomic::AtomicBool {
    static FLAG: std::sync::atomic::AtomicBool =
        std::sync::atomic::AtomicBool::new(false);
    &FLAG
}
pub fn note_phone_caps(frame: &Value) {
    if frame_supports_z(frame) {
        phone_supports_z().store(true,
            std::sync::atomic::Ordering::Relaxed);
    }
}

pub fn frame_supports_z(frame: &Value) -> bool {
    frame["caps"].as_array()
        .map(|caps| caps.iter().any(|c| c.as_str() == Some(RELAY_Z_CAP)))
        .unwrap_or(false)
}

pub fn seal_relay_z(keys: &Keys, v: &Value, peer_supports_z: bool)
    -> Option<String>
{
    if !v.is_object() {
        return None;
    }
    let encoded = relay_encode(v, peer_supports_z);
    let pad = if encoded["z"].as_u64() == Some(1) {
        let approx = encoded.to_string().len();
        approx.div_ceil(512) * 512
    } else {
        RELAY_PAD
    };
    let plain = padded_json(encoded, pad);
    if plain.len() > RELAY_PAD {
        return None;
    }
    let nonce = random::<12>();
    let ct = aead_seal(&keys.k_relay, &nonce, b"hs1 relay", &plain);
    let mut raw = nonce.to_vec();
    raw.extend_from_slice(&ct);
    Some(base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(raw))
}

pub fn open_relay(keys: &Keys, sealed: &str) -> Option<Value> {
    let sealed = sealed.trim();
    if sealed.len() > RELAY_MAX_SEALED_CHARS {
        return None;
    }
    let raw = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(sealed)
        .ok()?;
    if raw.len() < 12 + 16 {
        return None;
    }
    let mut nonce = [0u8; 12];
    nonce.copy_from_slice(&raw[..12]);
    let plain = aead_open(&keys.k_relay, &nonce, b"hs1 relay", &raw[12..])?;
    let frame: Value = serde_json::from_slice(&plain).ok()?;
    relay_decode(&frame)
}

/// The only routes the desktop answers over relay. Everything
/// else (registration, service config, processes, find-*) stays
/// off the mailbox rung; find paths are desktop->phone only.
pub fn relay_allowed(method: &str, path: &str) -> bool {
    matches!(
        (method, path),
        ("GET", "/power/status")
            | ("GET", "/power/identity")
            | ("GET", "/power/stats")
            | ("POST", "/power/stats")
            | ("POST", "/power/hibernate")
            | ("POST", "/power/sleep")
            | ("POST", "/power/reboot")
            // Plug association sync is best-effort background;
            // without this it 404ed whenever the ladder fell
            // through to relay.
            | ("POST", "/power/plug-association")
    )
}

/// Validate a relay frame's envelope: kind, version, freshness
/// (120 s), a bounded non-empty id, and machine pinning — the
/// frame must name exactly this machine. Returns the request id.
fn relay_frame_id(frame: &Value, expect_kind: &str, machine_id: &str, now: u64) -> Option<String> {
    if frame["kind"].as_str() != Some(expect_kind) || frame["v"].as_u64() != Some(1) {
        return None;
    }
    let ts = frame["ts"].as_u64()?;
    if ts.abs_diff(now) > RELAY_TS_WINDOW_SECS {
        return None;
    }
    if frame["machine_id"].as_str() != Some(machine_id) {
        return None;
    }
    let id = frame["id"].as_str()?;
    if id.is_empty() || id.len() > 128 {
        return None;
    }
    Some(id.to_string())
}

#[derive(Clone)]
struct CachedRelayResp {
    path: String,
    status: u16,
    body: Value,
}

/// Relay responder state: request-id dedupe (cached answers are
/// republished, never re-dispatched), in-flight ids, the
/// 40/minute request budget, and the 4-second stats cache.
/// Pure over caller-supplied instants so it is unit-testable.
#[derive(Default)]
struct RelayState {
    dedupe: VecDeque<(String, CachedRelayResp)>,
    pending: VecDeque<String>,
    rate: VecDeque<Instant>,
    stats: Option<(Instant, u16, Value)>,
}

impl RelayState {
    fn allow_rate(&mut self, now: Instant) -> bool {
        let cutoff = now - Duration::from_secs(60);
        while self.rate.front().map(|t| *t < cutoff).unwrap_or(false) {
            self.rate.pop_front();
        }
        if self.rate.len() >= RELAY_RATE_PER_MIN {
            return false;
        }
        self.rate.push_back(now);
        true
    }
    fn cached(&self, id: &str) -> Option<CachedRelayResp> {
        self.dedupe.iter().find(|(k, _)| k == id).map(|(_, v)| v.clone())
    }
    fn store(&mut self, id: String, resp: CachedRelayResp) {
        self.dedupe.retain(|(k, _)| k != &id);
        self.dedupe.push_back((id, resp));
        while self.dedupe.len() > RELAY_DEDUPE_MAX {
            self.dedupe.pop_front();
        }
    }
    fn is_pending(&self, id: &str) -> bool {
        self.pending.iter().any(|p| p == id)
    }
    fn mark_pending(&mut self, id: &str) {
        if !self.is_pending(id) {
            self.pending.push_back(id.to_string());
        }
        while self.pending.len() > RELAY_DEDUPE_MAX {
            self.pending.pop_front();
        }
    }
    fn clear_pending(&mut self, id: &str) {
        self.pending.retain(|p| p != id);
    }
    fn stats_cached(&self, now: Instant) -> Option<(u16, Value)> {
        let (at, status, body) = self.stats.as_ref()?;
        if now.duration_since(*at) <= RELAY_STATS_CACHE {
            Some((*status, body.clone()))
        } else {
            None
        }
    }
    fn store_stats(&mut self, now: Instant, status: u16, body: Value) {
        self.stats = Some((now, status, body));
    }
}

fn relay_resp_frame(id: &str, machine_id: &str, status: u16, body: Value) -> Value {
    json!({
        "kind": "relay-resp", "v": 1, "ts": now_secs(),
        "id": id, "machine_id": machine_id,
        "status": status, "body": body,
    })
}

/// Seal a relay response, substituting a small 502 error frame
/// when the real body cannot fit the fixed-size frame. Returns
/// (sealed, effective status, effective body) so dedupe/logging
/// describe what was actually published.
fn seal_relay_resp(
    keys: &Keys,
    id: &str,
    machine_id: &str,
    status: u16,
    body: Value,
) -> (String, u16, Value) {
    seal_relay_resp_z(keys, id, machine_id, status, body, false)
}

fn seal_relay_resp_z(
    keys: &Keys,
    id: &str,
    machine_id: &str,
    status: u16,
    body: Value,
    peer_supports_z: bool,
) -> (String, u16, Value) {
    if let Some(sealed) = seal_relay_z(keys,
        &relay_resp_frame(id, machine_id, status, body.clone()),
        peer_supports_z) {
        return (sealed, status, body);
    }
    let error = json!({"error": "response too large for the relay rung — try a direct route"});
    let sealed = seal_relay_z(keys,
        &relay_resp_frame(id, machine_id, 502, error.clone()),
        peer_supports_z)
        .expect("small error frame always fits");
    (sealed, 502, error)
}

// ---- STUN (hand-rolled) ----

pub fn stun_request(txid: &[u8; 12]) -> Vec<u8> {
    let mut out = Vec::with_capacity(20);
    out.extend_from_slice(&0x0001u16.to_be_bytes()); // binding request
    out.extend_from_slice(&0u16.to_be_bytes()); // length
    out.extend_from_slice(&0x2112_A442u32.to_be_bytes()); // magic cookie
    out.extend_from_slice(txid);
    out
}

/// Parse XOR-MAPPED-ADDRESS (or MAPPED-ADDRESS) from a binding
/// success response. Pure; unit-tested with crafted packets.
pub fn stun_parse_mapped(packet: &[u8], txid: &[u8; 12]) -> Option<SocketAddr> {
    if packet.len() < 20 || packet[0..2] != [0x01, 0x01] {
        return None;
    }
    if packet[4..8] != 0x2112_A442u32.to_be_bytes() || &packet[8..20] != txid {
        return None;
    }
    let len = u16::from_be_bytes([packet[2], packet[3]]) as usize;
    let mut i = 20;
    let end = (20 + len).min(packet.len());
    let mut fallback: Option<SocketAddr> = None;
    while i + 4 <= end {
        let attr = u16::from_be_bytes([packet[i], packet[i + 1]]);
        let alen = u16::from_be_bytes([packet[i + 2], packet[i + 3]]) as usize;
        let value = packet.get(i + 4..i + 4 + alen)?;
        if (attr == 0x0020 || attr == 0x0001) && alen >= 8 {
            let family = value[1];
            let xport = u16::from_be_bytes([value[2], value[3]]);
            let port = if attr == 0x0020 { xport ^ 0x2112 } else { xport };
            let addr = match family {
                0x01 if alen >= 8 => {
                    let mut octets = [value[4], value[5], value[6], value[7]];
                    if attr == 0x0020 {
                        let cookie = 0x2112_A442u32.to_be_bytes();
                        for j in 0..4 {
                            octets[j] ^= cookie[j];
                        }
                    }
                    Some(SocketAddr::new(IpAddr::V4(Ipv4Addr::from(octets)), port))
                }
                0x02 if alen >= 20 => {
                    let mut bytes = [0u8; 16];
                    bytes.copy_from_slice(&value[4..20]);
                    if attr == 0x0020 {
                        let cookie = 0x2112_A442u32.to_be_bytes();
                        for j in 0..4 {
                            bytes[j] ^= cookie[j];
                        }
                        for j in 0..12 {
                            bytes[4 + j] ^= txid[j];
                        }
                    }
                    Some(SocketAddr::new(IpAddr::V6(Ipv6Addr::from(bytes)), port))
                }
                _ => None,
            };
            if attr == 0x0020 {
                return addr;
            }
            fallback = addr;
        }
        i += 4 + ((alen + 3) & !3);
    }
    fallback
}

/// DNS cache for STUN server names (5-min TTL). Resolution
/// failure is never cached; a stale entry only ever sends a
/// STUN query to a previous server address, which either
/// answers or times out and refreshes next cycle.
fn resolve_cached(server: &str) -> Option<SocketAddr> {
    use std::net::ToSocketAddrs;
    static CACHE: OnceLock<Mutex<
        std::collections::HashMap<String, (SocketAddr, Instant)>>> =
        OnceLock::new();
    let cache = CACHE.get_or_init(|| Mutex::new(Default::default()));
    if let Ok(map) = cache.lock() {
        if let Some((addr, at)) = map.get(server) {
            if at.elapsed() < Duration::from_secs(300) {
                return Some(*addr);
            }
        }
    }
    let addr = server.to_socket_addrs().ok()?.next()?;
    if let Ok(mut map) = cache.lock() {
        map.insert(server.to_string(), (addr, Instant::now()));
    }
    Some(addr)
}

fn stun_query(socket: &UdpSocket, server: &str) -> Option<SocketAddr> {
    let addr = resolve_cached(server)?;
    let txid = random::<12>();
    let req = stun_request(&txid);
    let _ = socket.set_read_timeout(Some(Duration::from_millis(900)));
    for _ in 0..2 {
        if socket.send_to(&req, addr).is_err() {
            return None;
        }
        let deadline = Instant::now() + Duration::from_millis(900);
        let mut buf = [0u8; 512];
        while Instant::now() < deadline {
            match socket.recv_from(&mut buf) {
                Ok((n, from)) if from.ip() == addr.ip() => {
                    if let Some(mapped) = stun_parse_mapped(&buf[..n], &txid) {
                        return Some(mapped);
                    }
                }
                Ok(_) => continue,
                Err(_) => break,
            }
        }
    }
    None
}

/// Server-reflexive candidate for this socket + NAT flavour.
/// Two STUN servers from the same socket: same mapped port =
/// cone (punch can work), different = symmetric (punch likely
/// cannot; say so honestly instead of spraying ports).
pub fn stun_srflx(socket: &UdpSocket) -> (Option<SocketAddr>, String) {
    let a = stun_query(socket, "stun.l.google.com:19302");
    let b = stun_query(socket, "stun.cloudflare.com:3478");
    match (a, b) {
        (Some(x), Some(y)) => {
            if x.port() == y.port() && x.ip() == y.ip() {
                (Some(x), "cone".into())
            } else {
                (Some(x), "symmetric".into())
            }
        }
        (Some(x), None) | (None, Some(x)) => (Some(x), "unknown".into()),
        (None, None) => (None, "unknown".into()),
    }
}

// ---- port mapping: PCP -> NAT-PMP -> UPnP IGD (hand-rolled) ----

pub const MAP_LEASE_SECS: u32 = 3600;
/// External ports we may end up on: 18781, or a neighbour when
/// another Homestead on the same LAN already holds 18781.
/// 18780 (bridge) and 18782 (phone listener) are never mapped.
pub const MAP_EXTERNAL_CANDIDATES: [u16; 4] = [18781, 18783, 18784, 18785];

#[derive(Clone)]
pub struct Mapping {
    pub method: String, // "PCP" | "NAT-PMP" | "UPnP"
    pub external_host: String,
    pub tcp_port: u16,
    pub udp_port: u16,
    pub lease_secs: u32,
    gateway: Ipv4Addr,
    internal: Ipv4Addr,
    upnp_control: Option<String>,
    upnp_service: String,
}

fn v4_mapped(ip: Ipv4Addr) -> [u8; 16] {
    let mut out = [0u8; 16];
    out[10] = 0xff;
    out[11] = 0xff;
    out[12..].copy_from_slice(&ip.octets());
    out
}

/// PCP MAP request (RFC 6887): version 2, opcode 1.
pub fn pcp_map_request(
    internal: Ipv4Addr,
    protocol: u8, // 6 TCP, 17 UDP
    internal_port: u16,
    suggested_external: u16,
    lifetime: u32,
    nonce: &[u8; 12],
) -> Vec<u8> {
    let mut out = Vec::with_capacity(60);
    out.push(2); // version
    out.push(1); // MAP opcode
    out.extend_from_slice(&[0, 0]); // reserved
    out.extend_from_slice(&lifetime.to_be_bytes());
    out.extend_from_slice(&v4_mapped(internal));
    out.extend_from_slice(nonce);
    out.push(protocol);
    out.extend_from_slice(&[0, 0, 0]); // reserved
    out.extend_from_slice(&internal_port.to_be_bytes());
    out.extend_from_slice(&suggested_external.to_be_bytes());
    out.extend_from_slice(&[0u8; 16]); // suggested external IP: any
    out
}

/// Parse a PCP MAP response: (result code, lifetime, external
/// port, external IP). Pure; unit-tested.
pub fn pcp_parse_response(packet: &[u8], nonce: &[u8; 12]) -> Option<(u8, u32, u16, IpAddr)> {
    if packet.len() < 60 || packet[0] != 2 || packet[1] != 0x81 {
        return None;
    }
    let result = packet[3];
    let lifetime = u32::from_be_bytes([packet[4], packet[5], packet[6], packet[7]]);
    if &packet[24..36] != nonce {
        return None;
    }
    let external_port = u16::from_be_bytes([packet[42], packet[43]]);
    let mut ip_bytes = [0u8; 16];
    ip_bytes.copy_from_slice(&packet[44..60]);
    let v6 = Ipv6Addr::from(ip_bytes);
    let ip = v6.to_ipv4_mapped().map(IpAddr::V4).unwrap_or(IpAddr::V6(v6));
    Some((result, lifetime, external_port, ip))
}

/// NAT-PMP mapping request (RFC 6886): opcode 1 UDP / 2 TCP.
pub fn natpmp_map_request(protocol_tcp: bool, internal_port: u16, external_port: u16, lifetime: u32) -> Vec<u8> {
    let mut out = Vec::with_capacity(12);
    out.push(0); // version
    out.push(if protocol_tcp { 2 } else { 1 });
    out.extend_from_slice(&[0, 0]); // reserved
    out.extend_from_slice(&internal_port.to_be_bytes());
    out.extend_from_slice(&external_port.to_be_bytes());
    out.extend_from_slice(&lifetime.to_be_bytes());
    out
}

/// Parse a NAT-PMP mapping response: (result, lifetime,
/// internal port, mapped external port). Pure; unit-tested.
pub fn natpmp_parse_response(packet: &[u8], protocol_tcp: bool) -> Option<(u16, u32, u16, u16)> {
    if packet.len() < 16 || packet[0] != 0 || packet[1] != if protocol_tcp { 130 } else { 129 } {
        return None;
    }
    let result = u16::from_be_bytes([packet[2], packet[3]]);
    let lifetime = u32::from_be_bytes([packet[12], packet[13], packet[14], packet[15]]);
    let internal = u16::from_be_bytes([packet[8], packet[9]]);
    let external = u16::from_be_bytes([packet[10], packet[11]]);
    Some((result, lifetime, internal, external))
}

fn udp_exchange(socket: &UdpSocket, addr: SocketAddr, req: &[u8], timeout_ms: u64) -> Option<Vec<u8>> {
    let _ = socket.set_read_timeout(Some(Duration::from_millis(timeout_ms)));
    for _ in 0..2 {
        if socket.send_to(req, addr).is_err() {
            return None;
        }
        let deadline = Instant::now() + Duration::from_millis(timeout_ms);
        let mut buf = [0u8; 2048];
        while Instant::now() < deadline {
            match socket.recv_from(&mut buf) {
                Ok((n, from)) if from.ip() == addr.ip() => return Some(buf[..n].to_vec()),
                Ok(_) => continue,
                Err(_) => break,
            }
        }
    }
    None
}

fn map_via_pcp(gateway: Ipv4Addr, internal: Ipv4Addr, lifetime: u32) -> Result<Mapping, String> {
    let socket = UdpSocket::bind((internal, 0)).map_err(|e| e.to_string())?;
    let gw = SocketAddr::new(IpAddr::V4(gateway), 5351);
    let mut ports: Vec<u16> = Vec::new();
    let mut external_host = String::new();
    let mut granted = lifetime;
    for (protocol, name) in [(6u8, "TCP"), (17u8, "UDP")] {
        let nonce = random::<12>();
        let req = pcp_map_request(internal, protocol, crate::power::POWER_PORT, crate::power::POWER_PORT, lifetime, &nonce);
        let resp = udp_exchange(&socket, gw, &req, 1200)
            .ok_or_else(|| format!("PCP {name}: gateway did not answer"))?;
        let (result, lease, external, ip) = pcp_parse_response(&resp, &nonce)
            .ok_or_else(|| format!("PCP {name}: unreadable response"))?;
        if result != 0 {
            return Err(format!("PCP {name}: gateway refused (code {result})"));
        }
        if external == 18780 || external == 18782 || external == 0 {
            return Err(format!("PCP {name}: gateway assigned unusable port {external}"));
        }
        granted = granted.min(if lease == 0 { lifetime } else { lease });
        external_host = ip.to_string();
        ports.push(external);
    }
    Ok(Mapping {
        method: "PCP".into(),
        external_host,
        tcp_port: ports[0],
        udp_port: ports[1],
        lease_secs: granted,
        gateway,
        internal,
        upnp_control: None,
        upnp_service: String::new(),
    })
}

fn map_via_natpmp(gateway: Ipv4Addr, internal: Ipv4Addr, lifetime: u32) -> Result<Mapping, String> {
    let socket = UdpSocket::bind((internal, 0)).map_err(|e| e.to_string())?;
    let gw = SocketAddr::new(IpAddr::V4(gateway), 5351);
    // External address first (also proves NAT-PMP is alive).
    let resp = udp_exchange(&socket, gw, &[0, 0], 1200)
        .ok_or("NAT-PMP: gateway did not answer")?;
    if resp.len() < 12 || resp[1] != 128 {
        return Err("NAT-PMP: unreadable external-address response".into());
    }
    let result = u16::from_be_bytes([resp[2], resp[3]]);
    if result != 0 {
        return Err(format!("NAT-PMP: gateway refused (code {result})"));
    }
    let external_host = Ipv4Addr::new(resp[8], resp[9], resp[10], resp[11]).to_string();
    let mut ports: Vec<u16> = Vec::new();
    let mut granted = lifetime;
    for tcp in [true, false] {
        let req = natpmp_map_request(tcp, crate::power::POWER_PORT, crate::power::POWER_PORT, lifetime);
        let resp = udp_exchange(&socket, gw, &req, 1200)
            .ok_or("NAT-PMP: mapping request unanswered")?;
        let (result, lease, internal_port, external) = natpmp_parse_response(&resp, tcp)
            .ok_or("NAT-PMP: unreadable mapping response")?;
        if result != 0 {
            return Err(format!("NAT-PMP: gateway refused mapping (code {result})"));
        }
        if internal_port != crate::power::POWER_PORT {
            return Err(format!(
                "NAT-PMP: gateway mapped to wrong internal port {internal_port}"));
        }
        if external == 18780 || external == 18782 || external == 0 {
            return Err(format!("NAT-PMP: gateway assigned unusable port {external}"));
        }
        granted = granted.min(if lease == 0 { lifetime } else { lease });
        ports.push(external);
    }
    Ok(Mapping {
        method: "NAT-PMP".into(),
        external_host,
        tcp_port: ports[0],
        udp_port: ports[1],
        lease_secs: granted,
        gateway,
        internal,
        upnp_control: None,
        upnp_service: String::new(),
    })
}

// UPnP IGD: SSDP discovery + SOAP, hand-rolled.

pub fn ssdp_search() -> Vec<u8> {
    ssdp_search_st("urn:schemas-upnp-org:device:InternetGatewayDevice:1")
}

pub fn ssdp_search_st(st: &str) -> Vec<u8> {
    format!(
        "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: {st}\r\n\r\n"
    ).into_bytes()
}

pub fn parse_ssdp_location(text: &str) -> Option<String> {
    for line in text.lines() {
        if let Some((name, value)) = line.split_once(':') {
            if name.trim().eq_ignore_ascii_case("location") {
                let v = value.trim().to_string();
                if v.starts_with("http://") {
                    return Some(v);
                }
            }
        }
    }
    None
}

/// Extract a tag's text from device-description XML (no XML dep;
/// IGD descriptions are simple and this is all we need).
pub fn xml_tag(xml: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}>");
    let close = format!("</{tag}>");
    let start = xml.find(&open)? + open.len();
    let end = xml[start..].find(&close)? + start;
    Some(xml[start..end].trim().to_string())
}

/// Find the WAN connection service control URL in an IGD
/// description, resolved against the description URL.
pub fn upnp_control_url(desc_url: &str, xml: &str) -> Option<String> {
    upnp_service(desc_url, xml).map(|(url, _)| url)
}

/// (control URL, serviceType) of the WAN connection service.
/// The type matters: SOAP to a WANPPPConnection or :2 service
/// with a WANIPConnection:1 namespace is refused by strict IGDs.
pub fn upnp_service(desc_url: &str, xml: &str) -> Option<(String, String)> {
    for service in xml.split("<service>").skip(1) {
        let block = service.split("</service>").next().unwrap_or("");
        let kind = xml_tag(block, "serviceType").unwrap_or_default();
        if kind.contains("WANIPConnection") || kind.contains("WANPPPConnection") {
            let control = xml_tag(block, "controlURL")?;
            return Some((resolve_url(desc_url, &control), kind));
        }
    }
    None
}

fn resolve_url(base: &str, rel: &str) -> String {
    if rel.starts_with("http://") || rel.starts_with("https://") {
        return rel.to_string();
    }
    // scheme://authority + path
    let after_scheme = base.split("://").nth(1).unwrap_or(base);
    let authority = after_scheme.split('/').next().unwrap_or("");
    let scheme = base.split("://").next().unwrap_or("http");
    if let Some(stripped) = rel.strip_prefix('/') {
        format!("{scheme}://{authority}/{stripped}")
    } else {
        let dir = base.rsplit_once('/').map(|(d, _)| d).unwrap_or(base);
        format!("{dir}/{rel}")
    }
}

pub fn soap_body(action: &str, args: &[(&str, String)]) -> String {
    soap_body_typed("urn:schemas-upnp-org:service:WANIPConnection:1", action, args)
}

pub fn soap_body_typed(service: &str, action: &str, args: &[(&str, String)]) -> String {
    let mut inner = String::new();
    for (name, value) in args {
        inner.push_str(&format!("<{name}>{value}</{name}>"));
    }
    format!(
        "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:{action} xmlns:u=\"{service}\">{inner}</u:{action}></s:Body></s:Envelope>"
    )
}

fn upnp_call(control: &str, action: &str, args: &[(&str, String)]) -> Result<String, String> {
    upnp_call_typed(control, "urn:schemas-upnp-org:service:WANIPConnection:1", action, args)
}

fn upnp_call_typed(
    control: &str, service: &str, action: &str, args: &[(&str, String)],
) -> Result<String, String> {
    let client = reqwest::blocking::Client::builder()
        .timeout(Duration::from_secs(6))
        .build()
        .map_err(|e| e.to_string())?;
    let resp = client
        .post(control)
        .header("Content-Type", "text/xml; charset=\"utf-8\"")
        .header(
            "SOAPAction",
            format!("\"{service}#{action}\""),
        )
        .body(soap_body_typed(service, action, args))
        .send()
        .map_err(|e| format!("UPnP {action}: {e}"))?;
    let status = resp.status();
    let text = resp.text().map_err(|e| e.to_string())?;
    if status.is_success() {
        Ok(text)
    } else {
        let code = xml_tag(&text, "errorCode").unwrap_or_default();
        Err(format!("UPnP {action} refused (HTTP {status}{})",
            if code.is_empty() { String::new() } else { format!(", code {code}") }))
    }
}

fn map_via_upnp(internal: Ipv4Addr, lifetime: u32) -> Result<Mapping, String> {
    // SSDP multicast from the LAN interface, several search
    // targets: some IGDs answer only IGD:2 or only the WAN
    // service ST. Collect every description URL and try each
    // until one carries a WAN connection service.
    let socket = UdpSocket::bind((internal, 0)).map_err(|e| e.to_string())?;
    let target: SocketAddr = "239.255.255.250:1900".parse().unwrap();
    for st in [
        "urn:schemas-upnp-org:device:InternetGatewayDevice:1",
        "urn:schemas-upnp-org:device:InternetGatewayDevice:2",
        "urn:schemas-upnp-org:service:WANIPConnection:1",
        "urn:schemas-upnp-org:service:WANPPPConnection:1",
    ] {
        let _ = socket.send_to(&ssdp_search_st(st), target);
    }
    let _ = socket.set_read_timeout(Some(Duration::from_millis(600)));
    let mut desc_urls: Vec<String> = Vec::new();
    let deadline = Instant::now() + Duration::from_millis(3000);
    let mut buf = [0u8; 4096];
    while Instant::now() < deadline {
        match socket.recv_from(&mut buf) {
            Ok((n, _)) => {
                if let Some(url) = parse_ssdp_location(&String::from_utf8_lossy(&buf[..n])) {
                    if !desc_urls.contains(&url) {
                        desc_urls.push(url);
                    }
                }
            }
            Err(_) => {
                if !desc_urls.is_empty() {
                    break;
                }
            }
        }
    }
    if desc_urls.is_empty() {
        return Err("UPnP: no gateway answered SSDP discovery (UPnP off on the router?)".into());
    }
    let client = reqwest::blocking::Client::builder()
        .timeout(Duration::from_secs(6))
        .build()
        .map_err(|e| e.to_string())?;
    let mut found: Option<(String, String)> = None;
    let mut fetch_err = String::new();
    for desc_url in &desc_urls {
        match client.get(desc_url).send().and_then(|r| r.text()) {
            Ok(xml) => {
                if let Some(svc) = upnp_service(desc_url, &xml) {
                    found = Some(svc);
                    break;
                }
                fetch_err = "gateway description has no WANIP/WANPPPConnection service".into();
            }
            Err(e) => fetch_err = format!("description fetch failed ({e})"),
        }
    }
    let (control, service) = found
        .ok_or_else(|| format!("UPnP: {fetch_err}"))?;
    log(&format!("outside: UPnP IGD service {service} found"));
    let external_host = upnp_call_typed(&control, &service, "GetExternalIPAddress", &[])
        .ok()
        .and_then(|x| xml_tag(&x, "NewExternalIPAddress"))
        .unwrap_or_default();
    if external_host.is_empty() {
        return Err("UPnP: gateway would not report its external address".into());
    }
    // Map TCP+UDP 18781 to self only. If another Homestead on
    // this LAN already holds it, take a neighbour external port
    // (published in presence) instead of stealing theirs.
    let mut chosen: Option<u16> = None;
    let mut last_err = String::new();
    for external in MAP_EXTERNAL_CANDIDATES {
        // Conflict check: an existing entry pointing elsewhere
        // means the port is taken; do not overwrite it.
        if let Ok(existing) = upnp_call_typed(&control, &service, "GetSpecificPortMappingEntry", &[
            ("NewRemoteHost", String::new()),
            ("NewExternalPort", external.to_string()),
            ("NewProtocol", "TCP".into()),
        ]) {
            if let Some(owner) = xml_tag(&existing, "NewInternalClient") {
                if owner != internal.to_string() {
                    last_err = format!("external {external} already maps to another machine");
                    continue;
                }
            }
        }
        let mut ok = true;
        for proto in ["TCP", "UDP"] {
            // Some IGDs accept only permanent leases (error 725);
            // retry once with lease 0. Renewal/delete still run
            // on toggle-off and at half-life either way.
            let mut lease = lifetime;
            loop {
                match upnp_call_typed(&control, &service, "AddPortMapping", &[
                    ("NewRemoteHost", String::new()),
                    ("NewExternalPort", external.to_string()),
                    ("NewProtocol", proto.into()),
                    ("NewInternalPort", crate::power::POWER_PORT.to_string()),
                    ("NewInternalClient", internal.to_string()),
                    ("NewEnabled", "1".into()),
                    ("NewPortMappingDescription", "Homestead Companion".into()),
                    ("NewLeaseDuration", lease.to_string()),
                ]) {
                    Ok(_) => break,
                    Err(e) if lease != 0 && e.contains("725") => {
                        lease = 0;
                    }
                    Err(e) => {
                        last_err = e;
                        ok = false;
                        break;
                    }
                }
            }
            if !ok {
                break;
            }
        }
        if ok {
            // Verify the entry the router actually holds: a
            // stale entry pointing at another host/port (the
            // neighbour-port refusal seen in the field) must
            // not be published in presence as if it worked.
            match upnp_call_typed(&control, &service, "GetSpecificPortMappingEntry", &[
                ("NewRemoteHost", String::new()),
                ("NewExternalPort", external.to_string()),
                ("NewProtocol", "TCP".into()),
            ]) {
                Ok(entry) => {
                    let owner = xml_tag(&entry, "NewInternalClient")
                        .unwrap_or_default();
                    let inner = xml_tag(&entry, "NewInternalPort")
                        .unwrap_or_default();
                    let enabled = xml_tag(&entry, "NewEnabled")
                        .unwrap_or_default();
                    if owner != internal.to_string()
                        || inner != crate::power::POWER_PORT.to_string()
                        || !(enabled == "1" || enabled.eq_ignore_ascii_case("true"))
                    {
                        last_err = format!(
                            "UPnP: mapping {external} verified wrong                              (internal {owner}:{inner}, enabled {enabled})");
                        log(&format!("outside: {last_err}; trying next port"));
                        continue;
                    }
                    log(&format!(
                        "outside: UPnP mapping {external} verified -> {internal}:{}",
                        crate::power::POWER_PORT));
                }
                Err(e) => {
                    // Some IGDs add but won't report; the add
                    // succeeded, so keep it and say so.
                    log(&format!(
                        "outside: UPnP mapping {external} added;                          verification query refused ({e})"));
                }
            }
            chosen = Some(external);
            break;
        }
    }
    let external = chosen.ok_or_else(|| format!("UPnP: {last_err}"))?;
    Ok(Mapping {
        method: "UPnP".into(),
        external_host,
        tcp_port: external,
        udp_port: external,
        lease_secs: lifetime,
        gateway: Ipv4Addr::UNSPECIFIED,
        internal,
        upnp_control: Some(control),
        upnp_service: service,
    })
}

/// Try PCP, then NAT-PMP, then UPnP. Only 18781 (TCP+UDP) to
/// this machine; lease 3600 s.
pub fn try_map(internal: Ipv4Addr) -> Result<Mapping, String> {
    let gateway = default_gateway();
    let mut errors: Vec<String> = Vec::new();
    if let Some(gw) = gateway {
        match map_via_pcp(gw, internal, MAP_LEASE_SECS) {
            Ok(m) => return Ok(m),
            Err(e) => errors.push(e),
        }
        match map_via_natpmp(gw, internal, MAP_LEASE_SECS) {
            Ok(m) => return Ok(m),
            Err(e) => errors.push(e),
        }
    } else {
        errors.push("no default gateway found".into());
    }
    match map_via_upnp(internal, MAP_LEASE_SECS) {
        Ok(m) => Ok(m),
        Err(e) => {
            errors.push(e);
            Err(errors.join("; "))
        }
    }
}

/// Ask the router whether our mapping still points at us.
/// Some(true/false) only when the protocol can answer
/// (UPnP); None = cannot tell (PCP/NAT-PMP, query refused).
pub fn verify_mapping(m: &Mapping) -> Option<bool> {
    if m.method != "UPnP" {
        return None;
    }
    let control = m.upnp_control.as_ref()?;
    let entry = upnp_call_typed(control, &m.upnp_service,
        "GetSpecificPortMappingEntry", &[
            ("NewRemoteHost", String::new()),
            ("NewExternalPort", m.tcp_port.to_string()),
            ("NewProtocol", "TCP".into()),
        ]).ok()?;
    let owner = xml_tag(&entry, "NewInternalClient")
        .unwrap_or_default();
    let inner = xml_tag(&entry, "NewInternalPort")
        .unwrap_or_default();
    let enabled = xml_tag(&entry, "NewEnabled")
        .unwrap_or_default();
    Some(owner == m.internal.to_string()
        && inner == crate::power::POWER_PORT.to_string()
        && (enabled == "1" || enabled.eq_ignore_ascii_case("true")))
}

/// Delete a mapping (toggle off / shutdown): PCP/NAT-PMP with
/// lifetime 0, UPnP DeletePortMapping. Best-effort.
pub fn delete_mapping(m: &Mapping) {
    match m.method.as_str() {
        "PCP" => {
            if let Ok(socket) = UdpSocket::bind((m.internal, 0)) {
                let gw = SocketAddr::new(IpAddr::V4(m.gateway), 5351);
                for (protocol, external) in [(6u8, m.tcp_port), (17u8, m.udp_port)] {
                    let nonce = random::<12>();
                    let req = pcp_map_request(m.internal, protocol, crate::power::POWER_PORT, external, 0, &nonce);
                    let _ = udp_exchange(&socket, gw, &req, 800);
                }
            }
        }
        "NAT-PMP" => {
            if let Ok(socket) = UdpSocket::bind((m.internal, 0)) {
                let gw = SocketAddr::new(IpAddr::V4(m.gateway), 5351);
                for (tcp, external) in [(true, m.tcp_port), (false, m.udp_port)] {
                    let req = natpmp_map_request(tcp, crate::power::POWER_PORT, external, 0);
                    let _ = udp_exchange(&socket, gw, &req, 800);
                }
            }
        }
        "UPnP" => {
            if let Some(control) = &m.upnp_control {
                for proto in ["TCP", "UDP"] {
                    let _ = upnp_call_typed(control, &m.upnp_service, "DeletePortMapping", &[
                        ("NewRemoteHost", String::new()),
                        ("NewExternalPort", m.tcp_port.to_string()),
                        ("NewProtocol", proto.into()),
                    ]);
                }
            }
        }
        _ => {}
    }
    log(&format!("outside: {} mapping deleted", m.method));
}

// ---- sessions (TCP + UDP), bidirectional request/response ----

type Waiters = Mutex<HashMap<String, std::sync::mpsc::Sender<(u16, Value)>>>;

fn fulfill(waiters: &Waiters, id: &str, value: (u16, Value)) -> bool {
    if let Some(tx) = waiters.lock().unwrap().remove(id) {
        let _ = tx.send(value);
        true
    } else {
        false
    }
}

pub trait Session: Send + Sync {
    fn request(&self, id: &str, method: &str, path: &str, body: &Value, timeout: Duration)
        -> Result<(u16, Value), String>;
    fn key_id(&self) -> [u8; 8];
    fn last_seen(&self) -> Instant;
    fn describe(&self) -> String;
}

/// Handle one decrypted data JSON: a response fulfills a waiter;
/// a request dispatches (off-thread) and answers via `respond`.
fn handle_data_json(
    manager: &Manager,
    key_id: [u8; 8],
    peer_class: PeerClass,
    plain: &[u8],
    waiters: &Arc<Waiters>,
    respond: Arc<dyn Fn(&[u8]) + Send + Sync>,
) {
    let Ok(v) = serde_json::from_slice::<Value>(plain) else { return };
    let id = v["id"].as_str().unwrap_or("").to_string();
    if v.get("method").is_none() {
        if let (Some(status), Some(body)) = (v["status"].as_u64(), v.get("body")) {
            fulfill(waiters, &id, (status as u16, body.clone()));
        }
        return;
    }
    // Unpaired since this session opened: outside routes are
    // closed, including established sessions.
    if !manager.state.effective() {
        let resp = json!({"id": id, "status": 403,
            "body": {"error": "no phone is paired with this PC"}});
        respond(resp.to_string().as_bytes());
        return;
    }
    // Token rotated since this session opened: it no longer
    // speaks for the pairing. Refuse, don't dispatch.
    let current = derive_keys(&manager.token()).map(|k| k.key_id);
    if current != Some(key_id) {
        let resp = json!({"id": id, "status": 401,
            "body": {"error": "pairing token changed — pair again"}});
        respond(resp.to_string().as_bytes());
        return;
    }
    let method = v["method"].as_str().unwrap_or("").to_string();
    let path = v["path"].as_str().unwrap_or("").to_string();
    let body = v.get("body").cloned().unwrap_or(Value::Null);
    let dispatch = manager.dispatch.clone();
    std::thread::spawn(move || {
        let (status, resp_body, action) =
            dispatch(&method, &path, &body, peer_class, true, Some(&id));
        let resp = json!({"id": id, "status": status, "body": resp_body});
        respond(resp.to_string().as_bytes());
        if let Some(action) = action {
            // Reply is on its way; now act (sleep/hibernate/reboot).
            std::thread::sleep(Duration::from_millis(300));
            if let Err(e) = crate::power::run_power_action_pub(&action) {
                log(&format!("outside: power action {action} failed: {e}"));
            }
        }
    });
}

pub struct Manager {
    token: Arc<std::sync::RwLock<String>>,
    pub state: Arc<OutsideState>,
    dispatch: DispatchFn,
    machine_id: String,
    hostname: String,
    sessions: Mutex<Vec<Arc<dyn Session>>>,
    candidates: Mutex<Candidates>,
    mapping: Mutex<Option<Mapping>>,
    mapping_error: Mutex<String>,
    udp: Mutex<Option<Arc<UdpEndpoint>>>,
    seen_offers: Mutex<VecDeque<String>>,
    /// Waiters for relay-resp frames answering our own relay
    /// requests (Find My Phone fallback), keyed by request id.
    relay_waiters: Arc<Waiters>,
    relay: Mutex<RelayState>,
    started: AtomicBool,
}

static MANAGER: OnceLock<Arc<Manager>> = OnceLock::new();

/// Set when the desktop hands port 18781 to the SYSTEM service
/// mid-session: presence/mapping/HS1 must stop here or both
/// processes publish (ntfy 429s) and answer.
static MANAGER_STOPPED: AtomicBool = AtomicBool::new(false);

pub fn stop_manager() {
    if !MANAGER_STOPPED.swap(true, Ordering::SeqCst) {
        log("outside: manager stopping (port handed to SYSTEM service)");
    }
}

pub fn manager_stopped() -> bool {
    MANAGER_STOPPED.load(Ordering::SeqCst)
}

pub fn manager() -> Option<Arc<Manager>> {
    MANAGER.get().cloned()
}

impl Manager {
    fn token(&self) -> String {
        self.token.read().map(|t| t.clone()).unwrap_or_default()
    }
    fn keys(&self) -> Option<Keys> {
        derive_keys(&self.token())
    }
    fn register_session(&self, session: Arc<dyn Session>) {
        let mut sessions = self.sessions.lock().unwrap();
        sessions.retain(|s| s.last_seen().elapsed() < Duration::from_secs(600));
        sessions.push(session);
    }
    fn fresh_session(&self) -> Option<Arc<dyn Session>> {
        let key_id = self.keys()?.key_id;
        self.sessions
            .lock()
            .unwrap()
            .iter()
            .filter(|s| s.key_id() == key_id && s.last_seen().elapsed() < Duration::from_secs(120))
            .max_by_key(|s| s.last_seen())
            .cloned()
    }
    pub fn candidates(&self) -> Candidates {
        self.candidates.lock().unwrap().clone()
    }
}

/// Start the outside manager for whoever owns port 18781
/// (desktop or SYSTEM service). Called once, after the TCP bind
/// succeeds — the process that yields the port never maps,
/// publishes presence, or answers HS1. The offer/relay mailbox
/// loop runs in this same owner process, so when the SYSTEM
/// service owns 18781 the relay rung answers pre-login too,
/// exactly like the direct HS1 rungs.
pub fn start_manager(
    token: Arc<std::sync::RwLock<String>>,
    state: Arc<OutsideState>,
    dispatch: DispatchFn,
    machine_id: String,
) -> Arc<Manager> {
    let manager = MANAGER
        .get_or_init(|| {
            Arc::new(Manager {
                token,
                state,
                dispatch,
                machine_id,
                hostname: crate::power::hostname(),
                sessions: Mutex::new(Vec::new()),
                candidates: Mutex::new(Candidates::default()),
                mapping: Mutex::new(None),
                mapping_error: Mutex::new(String::new()),
                udp: Mutex::new(None),
                seen_offers: Mutex::new(VecDeque::new()),
                relay_waiters: Arc::new(Mutex::new(HashMap::new())),
                relay: Mutex::new(RelayState::default()),
                started: AtomicBool::new(false),
            })
        })
        .clone();
    if !manager.started.swap(true, Ordering::SeqCst) {
        // UDP HS1 on 18781 binds lazily when outside access
        // first becomes effective (manager_loop) — no socket,
        // no exposure before pairing / while toggled off.
        let m = manager.clone();
        std::thread::spawn(move || manager_loop(m));
        let m = manager.clone();
        std::thread::spawn(move || offer_loop(m));
        log("outside: manager started (presence/mapping follow the toggle + pairing)");
    }
    manager
}

/// Presence + mapping orchestration: reacts to toggle/pairing
/// within seconds, renews the mapping at half-life, republishes
/// presence on change and as a 2-hour heartbeat.
fn manager_loop(manager: Arc<Manager>) {
    let mut was_effective = false;
    // Persisted presence state (patched 2026-12-28): frequent
    // restarts reset last_publish and republished every time,
    // burning ntfy quota to HTTP 429 (1800 s backoff). Reload
    // the last publish time + key; unchanged presence inside
    // the heartbeat window is not republished after restart.
    let presence_state_path =
        crate::config_dir().join("presence-last.json");
    let (mut last_publish, mut last_published_json) =
        std::fs::read_to_string(&presence_state_path)
            .ok()
            .and_then(|t| serde_json::from_str::<Value>(&t).ok())
            .and_then(|v| {
                let at = v["at_secs"].as_u64()?;
                let key = v["key"].as_str()?.to_string();
                let age = now_secs().saturating_sub(at);
                (age < 6 * 3600).then(|| (
                    Some(Instant::now()
                        - Duration::from_secs(age)), key))
            })
            .unwrap_or((None, String::new()));
    if last_publish.is_some() {
        log("outside: presence state restored from disk (no republish until change/heartbeat)");
    }
    let mut mapping_due = Instant::now();
    let mut mapping_failures: u32 = 0;
    let mut presence_state_log_due = Instant::now() + Duration::from_secs(3600);
    let mut stun_due = Instant::now();
    // Transition instrumentation (2026-12-30, awake Mac
    // unreachable on LAN+mapped): last advertised LAN and
    // when the current router mapping was registered, so a
    // DHCP move / stale mapping is visible in the log with
    // its age instead of inferred from phone timeouts.
    let mut last_lan: Option<String> = None;
    let mut mapping_since: Option<Instant> = None;
    let mut mapping_verify_due = Instant::now()
        + Duration::from_secs(300);
    // Stagger desktops sharing one public IP (ntfy limits are
    // per-IP): first presence waits a machine-derived offset.
    let stagger = manager.machine_id.bytes()
        .fold(0u64, |a, b| a.wrapping_mul(31).wrapping_add(b as u64)) % 120;
    let mut publish_due = Instant::now() + Duration::from_secs(stagger);
    loop {
        std::thread::sleep(Duration::from_secs(3));
        if manager_stopped() { return; }
        let effective = manager.state.effective();
        if effective && !was_effective {
            log("outside: enabled (paired + toggle on) — mapping, presence, HS1 live");
            // (bind retried below while effective)
            mapping_due = Instant::now();
            stun_due = Instant::now();
            // Keep persisted last_publish: toggling/restarts
            // must not republish unchanged presence (429).
        }
        if !effective && was_effective {
            if let Some(m) = manager.mapping.lock().unwrap().take() {
                delete_mapping(&m);
            }
            if let Some(endpoint) = manager.udp.lock().unwrap().take() {
                endpoint.shutdown();
            }
            *manager.candidates.lock().unwrap() = Candidates::default();
            manager.state.set_status(if manager.state.paired() {
                "Off — Companion can reach this PC on your home network only.".into()
            } else {
                "Off — pair a phone first; nothing is exposed before pairing.".into()
            });
            log("outside: disabled — mapping deleted, presence stopped, public HS1 refused");
        }
        was_effective = effective;
        if !effective {
            continue;
        }
        if manager.udp.lock().unwrap().is_none() {
            let endpoint = UdpEndpoint::bind(manager.clone());
            *manager.udp.lock().unwrap() = endpoint;
        }
        // Refresh candidates.
        let mut cand = manager.candidates();
        cand.ipv6 = ipv6_candidates();
        let lan_now = crate::power::lan_ip();
        cand.lan = lan_now.clone()
            .map(|lan| (lan, crate::power::POWER_PORT));
        if lan_now != last_lan {
            log(&format!(
                "outside: advertised LAN {} -> {} (port {}){}",
                mask_host(last_lan.as_deref().unwrap_or("")),
                mask_host(lan_now.as_deref().unwrap_or("")),
                crate::power::POWER_PORT,
                if last_lan.is_some() {
                    " — address changed; remapping + republishing presence"
                } else { "" }));
            if last_lan.is_some() {
                // A DHCP move strands the router mapping on
                // the old internal address (mapped refused/
                // timeout while awake) until half-lease
                // renewal. Remap now, not in up to 30 min.
                mapping_due = Instant::now();
            }
            last_lan = lan_now.clone();
        }
        // Mapping registered for a different internal
        // address than we hold now is stale by definition.
        if let (Some(lan), Some(m)) = (&lan_now,
            manager.mapping.lock().unwrap().as_ref()) {
            if m.internal.to_string() != *lan
                && Instant::now() >= mapping_due - Duration::from_secs(3) {
                log(&format!(
                    "outside: mapping internal {} != current LAN {} (mapping age {}s) — remapping now",
                    mask_host(&m.internal.to_string()),
                    mask_host(lan),
                    mapping_since.map(|t| t.elapsed().as_secs())
                        .unwrap_or(0)));
                mapping_due = Instant::now();
            }
        }
        if Instant::now() >= mapping_due {
            match crate::power::lan_ip().and_then(|s| s.parse::<Ipv4Addr>().ok()) {
                Some(internal) => match try_map(internal) {
                    Ok(m) => {
                        log(&format!(
                            "outside: {} mapped TCP {} / UDP {} -> {}:{} (lease {}s, previous mapping age {}s, renew in {}s, external {})",
                            m.method, m.tcp_port, m.udp_port,
                            mask_host(&internal.to_string()),
                            crate::power::POWER_PORT, m.lease_secs,
                            mapping_since.map(|t| t.elapsed().as_secs())
                                .unwrap_or(0),
                            (m.lease_secs as u64 / 3).clamp(60, 1200),
                            mask_host(&m.external_host)
                        ));
                        mapping_since = Some(Instant::now());
                        mapping_failures = 0;
                        cand.mapped = Some((m.external_host.clone(), m.tcp_port));
                        cand.mapped_udp_port = Some(m.udp_port);
                        *manager.mapping_error.lock().unwrap() = String::new();
                        // Refresh at a third of the lease
                        // (was half): routers expire entries
                        // early / reboot and drop them, and a
                        // mapped route that dies between
                        // renewals reads as an awake machine
                        // vanishing (2026-12-30).
                        mapping_due = Instant::now()
                            + Duration::from_secs(
                                (m.lease_secs as u64 / 3)
                                    .clamp(60, 1200));
                        mapping_verify_due = Instant::now()
                            + Duration::from_secs(300);
                        let old = manager.mapping.lock().unwrap().replace(m);
                        if let Some(old) = old {
                            // Renewal landed elsewhere; drop the stale one.
                            let cur = manager.mapping.lock().unwrap();
                            if let Some(cur) = cur.as_ref() {
                                if cur.method != old.method || cur.tcp_port != old.tcp_port {
                                    drop(cur);
                                    delete_mapping(&old);
                                }
                            }
                        }
                    }
                    Err(e) => {
                        // Exponential retry 30s -> 5min cap:
                        // a gateway that never answers must
                        // not get SSDP/PCP hammered every
                        // 30s forever (2027-01-01 desktop
                        // mapped=none for hours).
                        mapping_failures += 1;
                        let retry = (30u64 << mapping_failures.min(4)).min(300);
                        log(&format!(
                            "outside: port mapping failed ({e}) — IPv6/punch may still work (previous mapping age {}s, failures={}, retry in {}s)",
                            mapping_since.map(|t| t.elapsed().as_secs())
                                .unwrap_or(0), mapping_failures, retry));
                        *manager.mapping_error.lock().unwrap() = e;
                        cand.mapped = None;
                        cand.mapped_udp_port = None;
                        mapping_due = Instant::now() + Duration::from_secs(retry);
                    }
                },
                None => {
                    mapping_due = Instant::now() + Duration::from_secs(60);
                }
            }
        }
        // Verify the router still holds our mapping every
        // 5 min (UPnP can answer this; PCP/NAT-PMP rely on
        // the early refresh above). A vanished/wrong entry
        // remaps now instead of at lease renewal.
        if Instant::now() >= mapping_verify_due {
            mapping_verify_due = Instant::now()
                + Duration::from_secs(300);
            let verify = manager.mapping.lock().unwrap()
                .as_ref().map(|m| (verify_mapping(m),
                    mapping_since.map(|t| t.elapsed().as_secs())
                        .unwrap_or(0), m.lease_secs));
            if let Some((Some(false), age, lease)) = verify {
                log(&format!(
                    "outside: router mapping GONE/wrong on verify (registration age {age}s of {lease}s lease) — remapping now"));
                mapping_due = Instant::now();
            } else if let Some((Some(true), age, lease)) = verify {
                log(&format!(
                    "outside: router mapping verified (registration age {age}s of {lease}s lease)"));
            }
        }
        if Instant::now() >= stun_due {
            if let Some(endpoint) = manager.udp.lock().unwrap().clone() {
                if let Some(socket) = endpoint.v4_socket() {
                    let (srflx, nat) = stun_srflx(&socket);
                    if let Some(addr) = srflx {
                        cand.srflx = Some((addr.ip().to_string(), addr.port()));
                    }
                    let changed = cand.srflx != manager.candidates().srflx
                        || nat != manager.candidates().nat;
                    cand.nat = nat;
                    if changed {
                        log(&format!(
                            "outside: STUN srflx {} nat={}",
                            cand.srflx.as_ref().map(|(h, p)| format!("{h}:{p}")).unwrap_or_else(|| "none".into()),
                            cand.nat
                        ));
                    }
                }
            }
            // srflx rarely changes; 5 min (was 60 s) cuts STUN
            // traffic 5x. A changed srflx still republishes
            // presence on change; mapping renewal is separate.
            stun_due = Instant::now() + Duration::from_secs(300);
        }
        cand.mapping_error = manager.mapping_error.lock().unwrap().clone();
        *manager.candidates.lock().unwrap() = cand.clone();
        // Status line for Settings.
        let mut parts: Vec<String> = Vec::new();
        if !cand.ipv6.is_empty() {
            parts.push("IPv6 ready".into());
        }
        match (&cand.mapped, manager.mapping.lock().unwrap().as_ref()) {
            (Some((_, port)), Some(m)) => parts.push(format!("router mapped via {} (port {port})", m.method)),
            _ => {
                let err = manager.mapping_error.lock().unwrap().clone();
                if !err.is_empty() {
                    parts.push(format!("router did not map a port ({err})"));
                }
            }
        }
        match cand.nat.as_str() {
            "cone" => parts.push("hole-punch possible".into()),
            "symmetric" => parts.push("symmetric NAT — hole-punch unlikely".into()),
            _ => {}
        }
        manager.state.set_status(if parts.is_empty() {
            "On — waiting for network routes (IPv6 / router mapping / punch).".into()
        } else {
            format!("On — {}.", parts.join(" · "))
        });
        if Instant::now() >= presence_state_log_due {
            presence_state_log_due = Instant::now() + Duration::from_secs(3600);
            log(&format!(
                "outside: presence state last_publish_age={}s heartbeat={}s lan={} mapped={} mapping_error={:?} mapping_failures={}",
                last_publish.map(|t| t.elapsed().as_secs()).unwrap_or(u64::MAX),
                PRESENCE_HEARTBEAT.as_secs(),
                mask_endpoint(&cand.lan), mask_endpoint(&cand.mapped),
                cand.mapping_error, mapping_failures));
        }
        // Presence: on change (debounced) + slow heartbeat.
        let presence = json!({
            "kind": "presence", "v": 1, "ts": now_secs(),
            "machine_id": manager.machine_id, "hostname": manager.hostname,
            "version": env!("CARGO_PKG_VERSION"),
            "caps": ["relay_z"],
            "candidates": cand.to_json(),
        });
        let presence_key = {
            // Only reachability candidates count as a change.
            // NAT classification and mapping-error text flap
            // between probes; publishing on those alone burned
            // ntfy quota (HTTP 429) and starved urgent offers.
            let mut p = presence.clone();
            if let Some(o) = p.as_object_mut() {
                o.remove("ts");
                if let Some(c) = o.get_mut("candidates")
                    .and_then(|c| c.as_object_mut()) {
                    c.remove("nat");
                    c.remove("mapping_error");
                    // srflx flaps and is not needed to find
                    // us; publishing on it burned quota.
                    // LAN stays in the key (2026-12-30): a
                    // DHCP move must republish, or Companion
                    // keeps dialing the paired stale address
                    // for the 6 h heartbeat. LAN changes are
                    // rare and still debounced 10 min.
                    c.remove("srflx");
                }
            }
            p.to_string()
        };
        if presence_publish_due(
            presence_key != last_published_json,
            last_publish.map(|t| t.elapsed()),
            Instant::now() >= publish_due) {
            if let Some(keys) = manager.keys() {
                let sealed = seal_mailbox(&keys, presence, PRESENCE_PAD);
                match publish_mailbox_kind(&keys.topic(false), &sealed, PublishKind::Presence) {
                    Ok(()) => {
                        log(&format!(
                            "outside: presence published (reason={} since_last={}s ipv6={} lan={} mapped={} srflx={} nat={} mapping_age={}s)",
                            if presence_key != last_published_json {
                                "change" } else { "heartbeat" },
                            last_publish.map(|t| t.elapsed().as_secs())
                                .unwrap_or(0),
                            cand.ipv6.len(),
                            mask_endpoint(&cand.lan),
                            mask_endpoint(&cand.mapped),
                            cand.srflx.is_some(),
                            if cand.nat.is_empty() { "?" } else { &cand.nat },
                            mapping_since.map(|t| t.elapsed().as_secs())
                                .unwrap_or(0)
                        ));
                        last_publish = Some(Instant::now());
                        last_published_json = presence_key.clone();
                        let _ = std::fs::write(
                            &presence_state_path,
                            json!({"at_secs": now_secs(),
                                   "key": presence_key})
                                .to_string());
                    }
                    Err(e) => {
                        // Respect the 429 backoff window when
                        // that is what failed; otherwise 60 s.
                        let retry = mailbox_backoff_remaining(PublishKind::Presence)
                            .map(|r| r.max(Duration::from_secs(300)))
                            .unwrap_or(Duration::from_secs(300));
                        log(&format!(
                            "outside: presence publish failed ({e}); retrying in {}s",
                            retry.as_secs()
                        ));
                        publish_due = Instant::now() + retry;
                    }
                }
            }
        }
    }
}

// ---- rendezvous mailbox (ntfy.sh) ----

fn mailbox_client(timeout: Duration) -> Option<reqwest::blocking::Client> {
    // One pooled client for every mailbox publish/poll:
    // keep-alive connections to ntfy are reused instead of a
    // fresh TLS handshake per frame. Per-request timeouts are
    // applied at the call sites that need a different bound.
    static CLIENT: OnceLock<Option<reqwest::blocking::Client>> =
        OnceLock::new();
    let _ = timeout;
    CLIENT.get_or_init(|| {
        reqwest::blocking::Client::builder()
            .timeout(Duration::from_secs(20))
            .pool_idle_timeout(Duration::from_secs(90))
            .build().ok()
    }).clone()
}

/// ntfy rate-limit backoff shared by every publish (presence,
/// offers, relay frames): after an HTTP 429, publishes fail
/// fast without touching the network until the window passes,
/// doubling per consecutive 429 (60 s -> 15 min cap) and
/// honoring Retry-After when the server sends one. A success
/// resets the strike count. Publishes are also serialized, so
/// a burst (presence + relay answers) cannot race past the
/// gate and hammer a mailbox that just said slow down.
/// Presence is background chatter; offers/relay frames are
/// user-initiated. A presence 429 must never starve a ring:
/// the two scopes back off independently, both capped in
/// minutes (ntfy Retry-After honored up to the cap).
#[derive(Clone, Copy, PartialEq)]
enum PublishKind { Presence, Urgent }

#[derive(Default)]
struct PublishBackoff {
    until: Option<Instant>,
    strikes: u32,
}

fn publish_backoff(kind: PublishKind) -> &'static Mutex<PublishBackoff> {
    static PRESENCE: OnceLock<Mutex<PublishBackoff>> = OnceLock::new();
    static URGENT: OnceLock<Mutex<PublishBackoff>> = OnceLock::new();
    match kind {
        PublishKind::Presence => PRESENCE.get_or_init(|| Mutex::new(PublishBackoff::default())),
        PublishKind::Urgent => URGENT.get_or_init(|| Mutex::new(PublishBackoff::default())),
    }
}

/// Backoff after the `strikes`-th consecutive 429. Pure.
/// Presence is background chatter with a 6-hour heartbeat, so
/// it backs off hard: 2 min doubling to a 30-min cap (was
/// 60 s -> 5 min, which retried a rate-limited mailbox every
/// 5 minutes all day in the 2026-12-25 field log). Urgent
/// (offers/relay, user-initiated) is unchanged at 60 s -> 3
/// min; the scopes are independent, so a presence 429 still
/// cannot starve a ring. Retry-After honored up to the cap.
fn mailbox_backoff_delay(kind: PublishKind, strikes: u32, retry_after_secs: Option<u64>) -> Duration {
    let (base, cap): (u64, u64) = match kind {
        PublishKind::Presence => (120, 1800),
        PublishKind::Urgent => (60, 180),
    };
    let exponential = base
        .saturating_mul(1u64 << strikes.saturating_sub(1).min(5))
        .min(cap);
    let secs = exponential.max(retry_after_secs.unwrap_or(0)).min(cap);
    Duration::from_secs(secs)
}

fn mailbox_backoff_remaining(kind: PublishKind) -> Option<Duration> {
    let state = publish_backoff(kind).lock().unwrap();
    state.until.and_then(|until| until.checked_duration_since(Instant::now()))
}

pub fn publish_mailbox(topic: &str, sealed: &str) -> Result<(), String> {
    publish_mailbox_kind(topic, sealed, PublishKind::Urgent)
}

fn publish_mailbox_kind(topic: &str, sealed: &str, kind: PublishKind) -> Result<(), String> {
    // Serialize publishes process-wide (see PublishBackoff).
    static PUBLISH_LOCK: OnceLock<Mutex<()>> = OnceLock::new();
    let _guard = PUBLISH_LOCK.get_or_init(|| Mutex::new(())).lock().unwrap();
    if let Some(remaining) = mailbox_backoff_remaining(kind) {
        return Err(format!(
            "mailbox rate-limited (HTTP 429); backing off {}s",
            remaining.as_secs() + 1
        ));
    }
    let client = mailbox_client(Duration::from_secs(15)).ok_or("http client")?;
    let resp = client
        .post(format!("{NTFY_BASE}/{topic}"))
        .body(sealed.to_string())
        .send()
        .map_err(|e| e.to_string())?;
    let status = resp.status();
    if status.is_success() {
        let mut state = publish_backoff(kind).lock().unwrap();
        state.until = None;
        state.strikes = 0;
        Ok(())
    } else if status.as_u16() == 429 {
        let retry_after = resp
            .headers()
            .get(reqwest::header::RETRY_AFTER)
            .and_then(|v| v.to_str().ok())
            .and_then(|v| v.trim().parse::<u64>().ok());
        let delay = {
            let mut state = publish_backoff(kind).lock().unwrap();
            state.strikes += 1;
            let delay = mailbox_backoff_delay(kind, state.strikes, retry_after);
            state.until = Some(Instant::now() + delay);
            delay
        };
        Err(format!(
            "mailbox HTTP 429; backing off {}s",
            delay.as_secs()
        ))
    } else {
        Err(format!("mailbox HTTP {status}"))
    }
}

/// Poll cached mailbox messages since a duration ("4h") or
/// message id. Returns (id, time, sealed message). The topic
/// itself is never logged.
pub fn poll_mailbox(topic: &str, since: &str) -> Vec<(String, u64, String)> {
    let Some(client) = mailbox_client(Duration::from_secs(20)) else {
        return Vec::new();
    };
    let Ok(resp) = client
        .get(format!("{NTFY_BASE}/{topic}/json?poll=1&since={since}"))
        .send()
    else {
        return Vec::new();
    };
    let Ok(text) = resp.text() else { return Vec::new() };
    parse_mailbox_lines(&text)
}

pub fn parse_mailbox_lines(text: &str) -> Vec<(String, u64, String)> {
    let mut out = Vec::new();
    for line in text.lines() {
        let Ok(v) = serde_json::from_str::<Value>(line) else { continue };
        if v["event"].as_str() != Some("message") {
            continue;
        }
        if let (Some(id), Some(msg)) = (v["id"].as_str(), v["message"].as_str()) {
            out.push((id.to_string(), v["time"].as_u64().unwrap_or(0), msg.to_string()));
        }
    }
    out
}

/// Long-poll the to-desktop mailbox for offers (punch requests
/// and Find My Phone ready notices) and relay frames (requests
/// from the phone, answers to our Find relay requests). Only
/// while effective. Runs in whichever process owns 18781 —
/// desktop or SYSTEM service — so relay answers pre-login when
/// the service is the owner.
fn offer_loop(manager: Arc<Manager>) {
    let mut since = "2m".to_string();
    loop {
        if manager_stopped() { return; }
        if !manager.state.effective() {
            std::thread::sleep(Duration::from_secs(5));
            since = "2m".into();
            continue;
        }
        let Some(keys) = manager.keys() else {
            std::thread::sleep(Duration::from_secs(5));
            continue;
        };
        let topic = keys.topic(true);
        let Some(client) = mailbox_client(Duration::from_secs(100)) else {
            std::thread::sleep(Duration::from_secs(10));
            continue;
        };
        let resp = client
            .get(format!("{NTFY_BASE}/{topic}/json?since={since}"))
            .send();
        match resp {
            Ok(resp) if resp.status().is_success() => {
                let reader = BufReader::new(resp);
                for line in reader.lines() {
                    if !manager.state.effective() {
                        break;
                    }
                    // Token rotation moves every topic/key: drop
                    // the long-poll and resubscribe under the
                    // current token instead of answering (or
                    // ignoring) frames for a dead pairing.
                    let Some(current) = manager.keys() else { break };
                    if current.topic(true) != topic {
                        log("outside: pairing token changed — resubscribing mailbox");
                        since = "2m".into();
                        break;
                    }
                    let Ok(line) = line else { break };
                    for (id, _time, sealed) in parse_mailbox_lines(&line) {
                        since = id;
                        if let Some(offer) = open_mailbox(&current, &sealed) {
                            handle_offer(&manager, &offer);
                        } else if let Some(frame) = open_relay(&current, &sealed) {
                            match frame["kind"].as_str() {
                                Some("relay-req") => {
                                    handle_relay_req(&manager, current.clone(), &frame)
                                }
                                Some("relay-resp") => handle_relay_resp(&manager, &frame),
                                _ => {}
                            }
                        }
                    }
                }
            }
            Ok(resp) => {
                // 429 gets a real backoff, not the generic 20 s.
                let wait = if resp.status().as_u16() == 429 { 120 } else { 20 };
                log(&format!(
                    "outside: mailbox poll HTTP {}; backing off {wait}s",
                    resp.status()
                ));
                std::thread::sleep(Duration::from_secs(wait));
            }
            Err(e) => {
                log(&format!("outside: mailbox poll failed ({e}); backing off"));
                std::thread::sleep(Duration::from_secs(20));
            }
        }
    }
}

fn handle_offer(manager: &Arc<Manager>, offer: &Value) {
    if offer["kind"].as_str() != Some("offer") {
        return;
    }
    let ts = offer["ts"].as_u64().unwrap_or(0);
    if now_secs().abs_diff(ts) > 90 {
        return; // offers live 60 s; stale ones are noise
    }
    let id = offer["id"].as_str().unwrap_or("").to_string();
    {
        let mut seen = manager.seen_offers.lock().unwrap();
        if seen.contains(&id) {
            return;
        }
        seen.push_back(id.clone());
        while seen.len() > 128 {
            seen.pop_front();
        }
    }
    note_phone_caps(offer);
    let purpose = offer["purpose"].as_str().unwrap_or("");
    let offer_machine = offer["machine_id"].as_str().unwrap_or("");
    if !offer_machine.is_empty() && offer_machine != manager.machine_id {
        log("outside: offer named a different machine — ignoring crossed offer");
        return;
    }
    let cand = Candidates::from_json(&offer["candidates"]);
    log(&format!(
        "outside: offer received purpose={purpose} candidates srflx={} mapped={} lan={} ipv6={}",
        cand.srflx.is_some(), cand.mapped.is_some(), cand.lan.is_some(), cand.ipv6.len()
    ));
    match purpose {
        // Phone wants a punch session, or is ready for Find My
        // Phone: knock on its candidates from UDP 18781 while it
        // knocks on ours — simultaneous authenticated hellos.
        "punch" | "find-ready" => {
            let manager = manager.clone();
            std::thread::spawn(move || punch_to(&manager, &cand, Duration::from_secs(12)));
        }
        _ => {}
    }
}

/// Publish one sealed relay response to the phone topic,
/// off-thread so a slow mailbox never stalls the offer loop.
/// Logs path + status only — never the topic or body.
fn spawn_publish_relay_resp(keys: Keys, sealed: String, path: String, status: u16) {
    std::thread::spawn(move || {
        match publish_mailbox(&keys.topic(false), &sealed) {
            Ok(()) => log(&format!("outside: relay resp {path} status={status}")),
            Err(e) => log(&format!(
                "outside: relay resp {path} status={status} publish failed ({e})"
            )),
        }
    });
}

/// Answer one relay request from the phone. Envelope failures
/// (stale, mis-pinned, malformed) drop silently like HS1
/// hellos; allowlist/effective refusals get a sealed answer so
/// the phone stops waiting. Dispatch runs off-thread; the
/// power action runs after the response is published.
fn handle_relay_req(manager: &Arc<Manager>, keys: Keys, frame: &Value) {
    let Some(id) = relay_frame_id(frame, "relay-req", &manager.machine_id, now_secs()) else {
        log("outside: relay req dropped (stale, mis-pinned, or malformed)");
        return;
    };
    let method = frame["method"].as_str().unwrap_or("").to_string();
    let path = frame["path"].as_str().unwrap_or("").to_string();
    if method.len() > 16 || path.len() > 128 {
        log("outside: relay req dropped (oversized method/path)");
        return;
    }
    let body = frame.get("body").cloned().unwrap_or(Value::Null);
    // The phone advertised relay_z inside its sealed request:
    // our reply may be compressed. Absent = plain, always.
    let peer_z = frame_supports_z(frame);
    // Only allowlisted paths are ever logged verbatim; anything
    // else is described, not echoed into the log.
    let log_path = if relay_allowed(&method, &path) {
        path.clone()
    } else {
        "(non-allowlisted)".to_string()
    };
    let log_method = if !method.is_empty() && method.bytes().all(|b| b.is_ascii_alphabetic()) {
        method.as_str()
    } else {
        "(bad method)"
    };
    log(&format!("outside: relay req {log_method} {log_path}"));

    enum Decision {
        Republish(CachedRelayResp),
        Drop,
        Respond(u16, Value),
        Dispatch,
    }
    let decision = {
        let mut state = manager.relay.lock().unwrap();
        if !state.allow_rate(Instant::now()) {
            log(&format!("outside: relay req {log_method} {log_path} rate-limited (40/min)"));
            Decision::Drop
        } else if let Some(cached) = state.cached(&id) {
            // Duplicate id: republish the cached answer, never
            // re-dispatch — a retried reboot fires exactly once.
            Decision::Republish(cached)
        } else if state.is_pending(&id) {
            Decision::Drop // first attempt still dispatching
        } else if !manager.state.effective() {
            Decision::Respond(403, json!({
                "error": "no phone is paired with this PC"
            }))
        } else if !relay_allowed(&method, &path) {
            Decision::Respond(404, json!({"error": "not available over the relay rung"}))
        } else if path == "/power/stats" {
            match state.stats_cached(Instant::now()) {
                Some((status, cached_body)) => Decision::Respond(status, cached_body),
                None => {
                    state.mark_pending(&id);
                    Decision::Dispatch
                }
            }
        } else {
            state.mark_pending(&id);
            Decision::Dispatch
        }
    };

    match decision {
        Decision::Drop => {}
        Decision::Republish(cached) => {
            let (sealed, status, _) = seal_relay_resp_z(
                &keys, &id, &manager.machine_id, cached.status,
                cached.body, peer_z);
            spawn_publish_relay_resp(keys, sealed, cached.path, status);
        }
        Decision::Respond(status, resp_body) => {
            let (sealed, status, effective_body) =
                seal_relay_resp_z(&keys, &id, &manager.machine_id,
                    status, resp_body, peer_z);
            manager.relay.lock().unwrap().store(
                id.clone(),
                CachedRelayResp { path: log_path.clone(), status, body: effective_body },
            );
            spawn_publish_relay_resp(keys, sealed, log_path, status);
        }
        Decision::Dispatch => {
            let manager = manager.clone();
            let dispatch = manager.dispatch.clone();
            std::thread::spawn(move || {
                let (status, resp_body, action) =
                    dispatch(&method, &path, &body, PeerClass::Public, true, Some(&id));
                let (sealed, status, effective_body) =
                    seal_relay_resp_z(&keys, &id, &manager.machine_id,
                        status, resp_body, peer_z);
                {
                    let mut state = manager.relay.lock().unwrap();
                    state.clear_pending(&id);
                    if path == "/power/stats" && status == 200 {
                        state.store_stats(Instant::now(), status, effective_body.clone());
                    }
                    state.store(id.clone(), CachedRelayResp {
                        path: path.clone(), status, body: effective_body,
                    });
                }
                // Cached before publishing: if the publish fails,
                // the phone's retry republishes instead of
                // re-dispatching.
                match publish_mailbox(&keys.topic(false), &sealed) {
                    Ok(()) => log(&format!("outside: relay resp {path} status={status}")),
                    Err(e) => log(&format!(
                        "outside: relay resp {path} status={status} publish failed ({e})"
                    )),
                }
                if let Some(action) = action {
                    // Reply is on its way; now act (sleep/hibernate/reboot).
                    std::thread::sleep(Duration::from_millis(300));
                    if let Err(e) = crate::power::run_power_action_pub(&action) {
                        log(&format!("outside: power action {action} failed: {e}"));
                    }
                }
            });
        }
    }
}

/// Route a relay response answering our own relay request
/// (Find My Phone) to its waiter. Body is never logged — for
/// location it is the phone's GPS fix.
fn handle_relay_resp(manager: &Arc<Manager>, frame: &Value) {
    let Some(id) = relay_frame_id(frame, "relay-resp", &manager.machine_id, now_secs()) else {
        log("outside: relay resp dropped (stale, mis-pinned, or malformed)");
        return;
    };
    let Some(status) = frame["status"].as_u64().filter(|s| *s <= 599) else {
        log("outside: relay resp dropped (bad status)");
        return;
    };
    let body = frame.get("body").cloned().unwrap_or(Value::Null);
    let matched = fulfill(&manager.relay_waiters, &id, (status as u16, body));
    log(&format!(
        "outside: relay resp status={status}{}",
        if matched { "" } else { " (no waiter)" }
    ));
}

/// Send HS1 hellos to the phone's candidates from the shared
/// UDP 18781 socket until a session forms or time runs out.
fn punch_to(manager: &Arc<Manager>, cand: &Candidates, budget: Duration) {
    let Some(endpoint) = manager.udp.lock().unwrap().clone() else {
        return;
    };
    let targets = cand.udp_targets(crate::power::POWER_PORT);
    if targets.is_empty() {
        log("outside: punch offer carried no candidates");
        return;
    }
    log(&format!("outside: punching toward {} phone candidate(s)", targets.len()));
    endpoint.punch(manager, &targets, budget);
}

/// Find My Phone outside the LAN: publish an offer, the phone's
/// foreground service answers with find-ready + knocks on our
/// candidates, and the ring/stop/location request rides the
/// direct HS1 session that forms. If no direct session answers
/// within ~10 s, the same request goes out as a sealed relay
/// frame (last resort) and the relay answer is awaited for the
/// remaining ~20 s; once the relay frame is sent, a late direct
/// session is never also asked. LAN is tried first by the
/// caller; this is the outside path only.

/// Relay-only find delivery when the offer publish itself was
/// rate-limited: sealed frame straight to the phone topic.
fn find_relay_only(manager: &Arc<Manager>, method: &str, path: &str, body: &Value, budget: Duration)
    -> Result<(u16, Value), String> {
    let keys = manager.keys().ok_or("no pairing token")?;
    let id = hex(&random::<8>());
    let frame = json!({
        "kind": "relay-req", "v": 1, "ts": now_secs(),
        "id": id, "machine_id": manager.machine_id,
        "method": method, "path": path, "body": body,
    });
    let sealed = seal_relay_z(&keys, &frame,
        phone_supports_z().load(std::sync::atomic::Ordering::Relaxed))
        .ok_or("find request too large for the relay rung")?;
    let (tx, rx) = std::sync::mpsc::channel();
    manager.relay_waiters.lock().unwrap().insert(id.clone(), tx);
    if let Err(e) = publish_mailbox(&keys.topic(false), &sealed) {
        manager.relay_waiters.lock().unwrap().remove(&id);
        log(&format!("outside: find {path} relay publish FAILED ({e})"));
        return Err(format!("could not reach the rendezvous mailbox ({e})"));
    }
    log(&format!("outside: find {path} relay req published; waiting for relay resp"));
    match rx.recv_timeout(budget) {
        Ok((status, body)) => {
            log(&format!("outside: find {path} answered via relay status={status}"));
            Ok((status, body))
        }
        Err(_) => {
            manager.relay_waiters.lock().unwrap().remove(&id);
            log(&format!("outside: find {path} relay went unanswered"));
            Err("Relay rung went unanswered (Companion listening? Companion updated?)".into())
        }
    }
}

pub fn find_outside(method: &str, path: &str) -> Result<(u16, Value), String> {
    find_outside_body(method, path, &Value::Null)
}

/// Same authenticated reverse channel with a JSON body
/// (Send to phone app-install). Body rides the sealed HS1
/// session / relay frame only; never logged.
pub fn find_outside_body(method: &str, path: &str, body: &Value)
    -> Result<(u16, Value), String> {
    let manager = manager().ok_or("outside access is not running on this PC")?;
    if !manager.state.effective() {
        return Err("no phone is paired with this PC".into());
    }
    // A live session the phone already holds (its background
    // reverse channel, or a recent registration/stats session)
    // is tried BEFORE any mailbox publish: ntfy rate limits
    // must never starve an urgent ring when a direct HS1
    // channel is already open.
    if let Some(session) = manager.fresh_session() {
        let id = hex(&random::<8>());
        match session.request(&id, method, path, body,
                              Duration::from_secs(15)) {
            Ok(result) => {
                log(&format!("outside: find {path} answered via {} (existing session, no mailbox publish)", session.describe()));
                return Ok(result);
            }
            Err(e) => log(&format!(
                "outside: find {path} existing session failed ({e}); trying offer/relay")),
        }
    }
    let keys = manager.keys().ok_or("no pairing token")?;
    let offer = json!({
        "kind": "offer", "v": 1, "ts": now_secs(),
        "id": hex(&random::<8>()),
        "purpose": match path {
            "/find/ring" => "find-ring",
            "/find/stop" => "find-stop",
            "/find/app-install" => "find-app-install",
            _ => "find-location",
        },
        "machine_id": manager.machine_id,
        "candidates": manager.candidates().to_json(),
    });
    if let Err(e) = publish_mailbox(&keys.topic(false), &seal_mailbox(&keys, offer, OFFER_PAD)) {
        log(&format!("outside: find {path} offer publish FAILED ({e}); trying relay frame directly"));
        // Offer is only a knock; the sealed relay frame below
        // can still deliver. Fall through with a short direct
        // wait instead of dying silently on a mailbox 429.
        return find_relay_only(&manager, method, path, body, Duration::from_secs(25));
    }
    log(&format!("outside: find offer published for {path}; waiting for phone session"));
    let started = Instant::now();
    let deadline = started + Duration::from_secs(30);
    let direct_deadline = started + Duration::from_secs(10);
    let mut last_err = "phone did not open an outside session (Companion listening? Companion updated?)".to_string();
    // Direct rung first: a session the phone opens (or already
    // holds) gets the request; one attempt, then relay.
    while Instant::now() < direct_deadline {
        if let Some(session) = manager.fresh_session() {
            let id = hex(&random::<8>());
            let budget = deadline
                .saturating_duration_since(Instant::now())
                .min(Duration::from_secs(15));
            match session.request(&id, method, path, body, budget) {
                Ok(result) => {
                    log(&format!("outside: find {path} answered via {}", session.describe()));
                    return Ok(result);
                }
                Err(e) => {
                    last_err = e;
                    break;
                }
            }
        }
        std::thread::sleep(Duration::from_millis(400));
    }
    // Relay rung: sealed frame to the phone topic, answer via
    // the offer loop's relay-resp routing. Keys are re-derived
    // so a token rotation during the direct wait is honored.
    if !manager.state.effective() {
        return Err("no phone is paired with this PC".into());
    }
    let remaining = deadline.saturating_duration_since(Instant::now());
    if remaining < Duration::from_secs(3) {
        return Err(last_err);
    }
    let keys = manager.keys().ok_or("no pairing token")?;
    let id = hex(&random::<8>());
    let frame = json!({
        "kind": "relay-req", "v": 1, "ts": now_secs(),
        "id": id, "machine_id": manager.machine_id,
        "method": method, "path": path, "body": body,
    });
    let sealed = seal_relay_z(&keys, &frame,
        phone_supports_z().load(std::sync::atomic::Ordering::Relaxed))
        .ok_or("find request too large for the relay rung")?;
    let (tx, rx) = std::sync::mpsc::channel();
    manager.relay_waiters.lock().unwrap().insert(id.clone(), tx);
    if let Err(e) = publish_mailbox(&keys.topic(false), &sealed) {
        manager.relay_waiters.lock().unwrap().remove(&id);
        return Err(format!("could not reach the rendezvous mailbox ({e})"));
    }
    log(&format!("outside: find {path} relay req published; waiting for relay resp"));
    let remaining = deadline.saturating_duration_since(Instant::now());
    match rx.recv_timeout(remaining) {
        Ok((status, body)) => {
            log(&format!("outside: find {path} answered via relay status={status}"));
            Ok((status, body))
        }
        Err(_) => {
            manager.relay_waiters.lock().unwrap().remove(&id);
            Err(format!(
                "{last_err} Relay rung also went unanswered (Companion listening? Companion updated?)"
            ))
        }
    }
}

// ---- TCP HS1 ----

fn tcp_write_frame(stream: &mut TcpStream, kind: u8, seq: u32, payload: &[u8]) -> std::io::Result<()> {
    let mut header = Vec::with_capacity(13);
    header.extend_from_slice(MAGIC);
    header.push(kind);
    header.extend_from_slice(&seq.to_be_bytes());
    header.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    stream.write_all(&header)?;
    stream.write_all(payload)?;
    stream.flush()
}

fn tcp_read_frame(stream: &mut TcpStream) -> Option<(u8, u32, Vec<u8>)> {
    let mut header = [0u8; 13];
    stream.read_exact(&mut header).ok()?;
    if &header[..4] != MAGIC {
        return None;
    }
    let kind = header[4];
    let seq = u32::from_be_bytes([header[5], header[6], header[7], header[8]]);
    let len = u32::from_be_bytes([header[9], header[10], header[11], header[12]]) as usize;
    if len > MAX_TCP_FRAME {
        return None;
    }
    let mut payload = vec![0u8; len];
    stream.read_exact(&mut payload).ok()?;
    Some((kind, seq, payload))
}

struct TcpSession {
    writer: Mutex<TcpStream>,
    sk: SessionKeys,
    we_initiated: bool,
    send_seq: AtomicU32,
    window: Mutex<ReplayWindow>,
    dedupe: Mutex<HashMap<u32, Vec<u8>>>, // request seq -> response plaintext
    waiters: Arc<Waiters>,
    key_id: [u8; 8],
    peer: SocketAddr,
    last_seen: Mutex<Instant>,
}
impl TcpSession {
    fn send_data(&self, plain: &[u8]) {
        let seq = self.send_seq.fetch_add(1, Ordering::SeqCst) + 1;
        let ct = seal_data(&self.sk, self.we_initiated, seq, plain);
        if let Ok(mut w) = self.writer.lock() {
            let _ = tcp_write_frame(&mut w, T_DATA, seq, &ct);
        }
    }
}
impl Session for TcpSession {
    fn request(&self, id: &str, method: &str, path: &str, body: &Value, timeout: Duration)
        -> Result<(u16, Value), String>
    {
        let (tx, rx) = std::sync::mpsc::channel();
        self.waiters.lock().unwrap().insert(id.to_string(), tx);
        let req = json!({"id": id, "method": method, "path": path, "body": body});
        self.send_data(req.to_string().as_bytes());
        match rx.recv_timeout(timeout) {
            Ok(result) => Ok(result),
            Err(_) => {
                self.waiters.lock().unwrap().remove(id);
                Err("outside session timed out".into())
            }
        }
    }
    fn key_id(&self) -> [u8; 8] {
        self.key_id
    }
    fn last_seen(&self) -> Instant {
        *self.last_seen.lock().unwrap()
    }
    fn describe(&self) -> String {
        format!("HS1/TCP from {}", self.peer.ip())
    }
}

fn tcp_session_loop(manager: Arc<Manager>, session: Arc<TcpSession>, mut reader: TcpStream) {
    let peer_class = classify(session.peer.ip());
    while let Some((kind, seq, payload)) = tcp_read_frame(&mut reader) {
        *session.last_seen.lock().unwrap() = Instant::now();
        if kind != T_DATA || seq == 0 {
            continue;
        }
        // Retransmit of a request we already answered: resend
        // the cached response, never re-dispatch (reboot once).
        if let Some(cached) = session.dedupe.lock().unwrap().get(&seq).cloned() {
            let s = session.clone();
            s.send_data(&cached);
            continue;
        }
        if !session.window.lock().unwrap().check_and_mark(seq) {
            continue; // replay
        }
        let Some(plain) = open_data(&session.sk, !session.we_initiated, seq, &payload) else {
            log("outside: HS1/TCP data failed AEAD; closing session");
            break;
        };
        let s = session.clone();
        let respond: Arc<dyn Fn(&[u8]) + Send + Sync> = Arc::new(move |resp: &[u8]| {
            s.dedupe.lock().unwrap().insert(seq, resp.to_vec());
            s.send_data(resp);
        });
        handle_data_json(&manager, session.key_id, peer_class, &plain, &session.waiters, respond);
    }
    log(&format!("outside: HS1/TCP session with {} ended", session.peer.ip()));
}

/// Responder side of HS1 over an accepted TCP connection whose
/// first 4 bytes peeked as MAGIC. Silent on any failure.
pub fn handle_tcp(mut stream: TcpStream, peer: SocketAddr) {
    let Some(manager) = manager() else { return };
    if !manager.state.effective() {
        return; // toggle off / unpaired: no outside exposure
    }
    let _ = stream.set_read_timeout(Some(Duration::from_secs(10)));
    let _ = stream.set_nodelay(true);
    let Some(keys) = manager.keys() else { return };
    let Some((kind, _seq, hello)) = tcp_read_frame(&mut stream) else { return };
    if kind != T_HELLO {
        return;
    }
    // Rate limit new handshakes (invalid ones count too).
    {
        // A fresh limiter per call would be useless; the shared
        // one lives on the UDP endpoint when present, else a
        // process-wide static.
        static TCP_LIMITER: OnceLock<Mutex<RateLimiter>> = OnceLock::new();
        let limiter = TCP_LIMITER.get_or_init(|| Mutex::new(RateLimiter::default()));
        if !limiter.lock().unwrap().allow(peer.ip()) {
            return;
        }
    }
    let Some((client_nonce, _hello_json)) =
        parse_hello(&keys, &hello, &manager.machine_id, "companion", now_secs())
    else {
        log(&format!("outside: HS1/TCP hello from {} refused silently", peer.ip()));
        return;
    };
    let server_nonce = random::<16>();
    let ack = make_ack(&keys, &client_nonce, &server_nonce, &random::<12>(), now_secs(), &manager.machine_id);
    if tcp_write_frame(&mut stream, T_ACK, 0, &ack).is_err() {
        return;
    }
    let sk = keys.session_keys(&client_nonce, &server_nonce);
    let Some((kind, _seq, confirm)) = tcp_read_frame(&mut stream) else { return };
    if kind != T_CONFIRM || !parse_confirm(&sk, &confirm, &server_nonce, now_secs()) {
        log(&format!("outside: HS1/TCP confirm from {} refused silently", peer.ip()));
        return;
    }
    let _ = stream.set_read_timeout(None);
    let Ok(writer) = stream.try_clone() else { return };
    let session = Arc::new(TcpSession {
        writer: Mutex::new(writer),
        sk,
        we_initiated: false,
        send_seq: AtomicU32::new(0),
        window: Mutex::new(ReplayWindow::default()),
        dedupe: Mutex::new(HashMap::new()),
        waiters: Arc::new(Mutex::new(HashMap::new())),
        key_id: keys.key_id,
        peer,
        last_seen: Mutex::new(Instant::now()),
    });
    log(&format!("outside: HS1/TCP session established with {} ({:?} peer)", peer.ip(), classify(peer.ip())));
    manager.register_session(session.clone());
    tcp_session_loop(manager, session, stream);
}

/// Initiator side of HS1 over TCP (desktop -> phone is normally
/// phone-initiated; this exists for tests and symmetry with
/// Companion's client).
pub fn connect_tcp(
    addr: SocketAddr,
    token: &str,
    expect_machine_id: &str,
    role: &str,
    timeout: Duration,
) -> Result<Arc<dyn Session>, String> {
    let manager = manager().ok_or("outside manager not running")?;
    let keys = derive_keys(token).ok_or("bad token")?;
    let mut stream = TcpStream::connect_timeout(&addr, timeout).map_err(|e| e.to_string())?;
    let _ = stream.set_read_timeout(Some(timeout));
    let client_nonce = random::<16>();
    let hello = make_hello(&keys, &client_nonce, &random::<12>(), now_secs(), expect_machine_id, role);
    tcp_write_frame(&mut stream, T_HELLO, 0, &hello).map_err(|e| e.to_string())?;
    let (kind, _seq, ack) = tcp_read_frame(&mut stream).ok_or("no HS1 ack")?;
    if kind != T_ACK {
        return Err("unexpected HS1 frame".into());
    }
    let (server_nonce, _ack_json) =
        parse_ack(&keys, &ack, &client_nonce, expect_machine_id, now_secs())
            .ok_or("HS1 ack refused (wrong PC or token)")?;
    let sk = keys.session_keys(&client_nonce, &server_nonce);
    let confirm = make_confirm(&sk, &server_nonce, now_secs());
    tcp_write_frame(&mut stream, T_CONFIRM, 0, &confirm).map_err(|e| e.to_string())?;
    let _ = stream.set_read_timeout(None);
    let writer = stream.try_clone().map_err(|e| e.to_string())?;
    let session = Arc::new(TcpSession {
        writer: Mutex::new(writer),
        sk,
        we_initiated: true,
        send_seq: AtomicU32::new(0),
        window: Mutex::new(ReplayWindow::default()),
        dedupe: Mutex::new(HashMap::new()),
        waiters: Arc::new(Mutex::new(HashMap::new())),
        key_id: keys.key_id,
        peer: addr,
        last_seen: Mutex::new(Instant::now()),
    });
    manager.register_session(session.clone());
    let m = manager.clone();
    let s = session.clone();
    std::thread::spawn(move || tcp_session_loop(m, s, stream));
    Ok(session)
}

// ---- UDP HS1 endpoint (punch + mapped UDP) ----

pub fn udp_packet(kind: u8, session_id: &[u8; 8], seq: u32, frag_idx: u16, frag_count: u16, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(22 + payload.len());
    out.extend_from_slice(MAGIC);
    out.push(kind);
    out.extend_from_slice(session_id);
    out.extend_from_slice(&seq.to_be_bytes());
    out.extend_from_slice(&frag_idx.to_be_bytes());
    out.extend_from_slice(&frag_count.to_be_bytes());
    out.extend_from_slice(payload);
    out
}

pub fn parse_udp_packet(packet: &[u8]) -> Option<(u8, [u8; 8], u32, u16, u16, &[u8])> {
    if packet.len() < 22 || &packet[..4] != MAGIC {
        return None;
    }
    let kind = packet[4];
    let mut session_id = [0u8; 8];
    session_id.copy_from_slice(&packet[5..13]);
    let seq = u32::from_be_bytes([packet[13], packet[14], packet[15], packet[16]]);
    let frag_idx = u16::from_be_bytes([packet[17], packet[18]]);
    let frag_count = u16::from_be_bytes([packet[19], packet[20]]);
    // Header is 21 bytes: magic4 kind1 session8 seq4 idx2 count2.
    Some((kind, session_id, seq, frag_idx, frag_count, &packet[21..]))
}

pub fn fragment_data(session_id: &[u8; 8], seq: u32, ciphertext: &[u8]) -> Vec<Vec<u8>> {
    let chunks: Vec<&[u8]> = ciphertext.chunks(UDP_FRAG_PAYLOAD).collect();
    let count = chunks.len().max(1) as u16;
    if chunks.is_empty() {
        return vec![udp_packet(T_DATA, session_id, seq, 0, 1, &[])];
    }
    chunks
        .iter()
        .enumerate()
        .map(|(i, chunk)| udp_packet(T_DATA, session_id, seq, i as u16, count, chunk))
        .collect()
}

struct UdpSession {
    peer: SocketAddr,
    socket: Arc<UdpSocket>,
    sk: SessionKeys,
    we_initiated: bool,
    send_seq: AtomicU32,
    window: Mutex<ReplayWindow>,
    dedupe: Mutex<HashMap<u32, Vec<Vec<u8>>>>, // request seq -> response datagrams
    waiters: Arc<Waiters>,
    key_id: [u8; 8],
    last_seen: Mutex<Instant>,
}
impl UdpSession {
    fn send_datagrams(&self, datagrams: &[Vec<u8>]) {
        for d in datagrams {
            debug_assert!(d.len() <= MAX_UDP_DATAGRAM);
            let _ = self.socket.send_to(d, self.peer);
        }
    }
    fn send_data(&self, plain: &[u8]) -> Vec<Vec<u8>> {
        let seq = self.send_seq.fetch_add(1, Ordering::SeqCst) + 1;
        let ct = seal_data(&self.sk, self.we_initiated, seq, plain);
        let datagrams = fragment_data(&self.sk.session_id, seq, &ct);
        self.send_datagrams(&datagrams);
        datagrams
    }
}
impl Session for UdpSession {
    fn request(&self, id: &str, method: &str, path: &str, body: &Value, timeout: Duration)
        -> Result<(u16, Value), String>
    {
        let (tx, rx) = std::sync::mpsc::channel();
        self.waiters.lock().unwrap().insert(id.to_string(), tx);
        let req = json!({"id": id, "method": method, "path": path, "body": body});
        let datagrams = self.send_data(req.to_string().as_bytes());
        let deadline = Instant::now() + timeout;
        loop {
            match rx.recv_timeout(Duration::from_millis(700)) {
                Ok(result) => return Ok(result),
                Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {
                    if Instant::now() >= deadline {
                        self.waiters.lock().unwrap().remove(id);
                        return Err("outside UDP session timed out".into());
                    }
                    // Retransmit the identical datagrams; the
                    // peer dedupes by seq + request id.
                    self.send_datagrams(&datagrams);
                }
                Err(_) => return Err("outside UDP session closed".into()),
            }
        }
    }
    fn key_id(&self) -> [u8; 8] {
        self.key_id
    }
    fn last_seen(&self) -> Instant {
        *self.last_seen.lock().unwrap()
    }
    fn describe(&self) -> String {
        format!("HS1/UDP with {}", self.peer.ip())
    }
}

struct PendingResponder {
    server_nonce: [u8; 16],
    client_nonce: [u8; 16],
    ack_packet: Vec<u8>,
    sk: SessionKeys,
    expiry: Instant,
    last_ack_sent: Instant,
}
struct PendingInitiator {
    client_nonce: [u8; 16],
    hello_packet: Vec<u8>,
    expect_machine_id: String,
    expiry: Instant,
}

pub struct UdpEndpoint {
    sockets: Vec<Arc<UdpSocket>>,
    sessions: Mutex<HashMap<SocketAddr, Arc<UdpSession>>>,
    pending_resp: Mutex<HashMap<SocketAddr, PendingResponder>>,
    pending_init: Mutex<HashMap<SocketAddr, PendingInitiator>>,
    seen_nonces: Mutex<HashMap<[u8; 16], (SocketAddr, Instant)>>,
    reassembly: Mutex<HashMap<(SocketAddr, [u8; 8], u32), (u16, HashMap<u16, Vec<u8>>, Instant)>>,
    limiter: Mutex<RateLimiter>,
    manager: Weak<Manager>,
    closed: AtomicBool,
}

impl UdpEndpoint {
    fn bind(manager: Arc<Manager>) -> Option<Arc<UdpEndpoint>> {
        let port = crate::power::POWER_PORT;
        let mut sockets: Vec<Arc<UdpSocket>> = Vec::new();
        // v4 and v6 separately: Windows/macOS default to
        // v6-only sockets, Linux dual-stack makes the second
        // bind fail — either way we end up listening on both.
        if let Ok(s) = UdpSocket::bind(("0.0.0.0", port)) {
            sockets.push(Arc::new(s));
        }
        if let Ok(s) = UdpSocket::bind((Ipv6Addr::UNSPECIFIED, port)) {
            sockets.push(Arc::new(s));
        }
        if sockets.is_empty() {
            log(&format!("outside: could not bind UDP {port}; punch/mapped-UDP unavailable"));
            return None;
        }
        log(&format!("outside: HS1/UDP listening on {port} ({} socket(s))", sockets.len()));
        let endpoint = Arc::new(UdpEndpoint {
            sockets: sockets.clone(),
            sessions: Mutex::new(HashMap::new()),
            pending_resp: Mutex::new(HashMap::new()),
            pending_init: Mutex::new(HashMap::new()),
            seen_nonces: Mutex::new(HashMap::new()),
            reassembly: Mutex::new(HashMap::new()),
            limiter: Mutex::new(RateLimiter::default()),
            manager: Arc::downgrade(&manager),
            closed: AtomicBool::new(false),
        });
        for socket in sockets {
            let ep = endpoint.clone();
            std::thread::spawn(move || ep.recv_loop(socket));
        }
        Some(endpoint)
    }

    fn shutdown(&self) {
        // Recv threads poll this flag (1 s read timeout) and
        // exit, dropping their socket Arcs so the port is
        // released for a later re-enable.
        self.closed.store(true, Ordering::SeqCst);
        self.sessions.lock().unwrap().clear();
        log("outside: HS1/UDP socket closing (toggle off)");
    }

    fn v4_socket(&self) -> Option<Arc<UdpSocket>> {
        self.sockets
            .iter()
            .find(|s| s.local_addr().map(|a| a.is_ipv4()).unwrap_or(false))
            .cloned()
            .or_else(|| self.sockets.first().cloned())
    }

    fn socket_for(&self, peer: SocketAddr) -> Option<Arc<UdpSocket>> {
        self.sockets
            .iter()
            .find(|s| s.local_addr().map(|a| a.is_ipv4() == peer.is_ipv4()).unwrap_or(false))
            .cloned()
            .or_else(|| self.sockets.first().cloned())
    }

    /// Punch: send our hello to every candidate repeatedly
    /// until a session with one of them forms.
    fn punch(&self, manager: &Arc<Manager>, targets: &[SocketAddr], budget: Duration) {
        let Some(keys) = manager.keys() else { return };
        let client_nonce = random::<16>();
        let hello = make_hello(&keys, &client_nonce, &random::<12>(), now_secs(), "", "desktop");
        let packet = udp_packet(T_HELLO, &[0u8; 8], 0, 0, 1, &hello);
        {
            let mut pending = self.pending_init.lock().unwrap();
            for target in targets {
                pending.insert(*target, PendingInitiator {
                    client_nonce,
                    hello_packet: packet.clone(),
                    expect_machine_id: String::new(),
                    expiry: Instant::now() + budget + Duration::from_secs(5),
                });
            }
        }
        let deadline = Instant::now() + budget;
        while Instant::now() < deadline {
            if targets.iter().any(|t| self.sessions.lock().unwrap().contains_key(t)) {
                log("outside: punch session established");
                return;
            }
            for target in targets {
                if let Some(socket) = self.socket_for(*target) {
                    let _ = socket.send_to(&packet, target);
                }
            }
            std::thread::sleep(Duration::from_millis(500));
        }
        log("outside: punch window ended without a session");
    }

    fn recv_loop(&self, socket: Arc<UdpSocket>) {
        let _ = socket.set_read_timeout(Some(Duration::from_secs(1)));
        let mut buf = [0u8; 2048];
        loop {
            if self.closed.load(Ordering::SeqCst) {
                return;
            }
            let Ok((n, peer)) = socket.recv_from(&mut buf) else {
                continue;
            };
            if n > MAX_UDP_DATAGRAM {
                continue;
            }
            let Some(manager) = self.manager.upgrade() else { return };
            if !manager.state.effective() {
                continue; // silent while off/unpaired
            }
            self.handle_datagram(&manager, &socket, peer, &buf[..n]);
        }
    }

    fn handle_datagram(&self, manager: &Arc<Manager>, socket: &Arc<UdpSocket>, peer: SocketAddr, packet: &[u8]) {
        let Some((kind, session_id, seq, frag_idx, frag_count, payload)) =
            parse_udp_packet(packet)
        else {
            return;
        };
        let Some(keys) = manager.keys() else { return };
        match kind {
            T_HELLO => self.handle_hello(manager, &keys, socket, peer, payload),
            T_ACK => self.handle_ack(manager, &keys, socket, peer, payload),
            T_CONFIRM => {
                let pending = self.pending_resp.lock().unwrap().remove(&peer);
                if let Some(p) = pending {
                    if parse_confirm(&p.sk, payload, &p.server_nonce, now_secs()) {
                        self.establish(manager, socket.clone(), peer, p.sk, false, keys.key_id);
                    }
                }
            }
            T_DATA => {
                if seq == 0 || frag_count == 0 || frag_count > 512 || frag_idx >= frag_count {
                    return;
                }
                // Reassemble.
                let complete = {
                    let mut map = self.reassembly.lock().unwrap();
                    map.retain(|_, (_, _, at)| at.elapsed() < Duration::from_secs(30));
                    let entry = map
                        .entry((peer, session_id, seq))
                        .or_insert_with(|| (frag_count, HashMap::new(), Instant::now()));
                    entry.1.insert(frag_idx, payload.to_vec());
                    if entry.1.len() == frag_count as usize {
                        let mut ct = Vec::new();
                        for i in 0..frag_count {
                            ct.extend_from_slice(&entry.1[&i]);
                        }
                        map.remove(&(peer, session_id, seq));
                        Some(ct)
                    } else {
                        None
                    }
                };
                let Some(ct) = complete else { return };
                self.handle_data(manager, socket, peer, session_id, seq, &ct);
            }
            _ => {}
        }
    }

    fn handle_hello(&self, manager: &Arc<Manager>, keys: &Keys, socket: &Arc<UdpSocket>, peer: SocketAddr, payload: &[u8]) {
        // Retransmit of a hello we already acked: resend the
        // same ack (rate-capped), don't count against the limit.
        if payload.len() >= 24 {
            let mut nonce = [0u8; 16];
            nonce.copy_from_slice(&payload[8..24]);
            let mut pending = self.pending_resp.lock().unwrap();
            if let Some(p) = pending.get_mut(&peer) {
                if p.client_nonce == nonce {
                    if p.last_ack_sent.elapsed() >= Duration::from_millis(400) {
                        p.last_ack_sent = Instant::now();
                        let ack = p.ack_packet.clone();
                        drop(pending);
                        let _ = socket.send_to(&ack, peer);
                    }
                    return;
                }
            }
            // Same nonce from a different peer = replay.
            let seen = self.seen_nonces.lock().unwrap();
            if let Some((owner, at)) = seen.get(&nonce) {
                if *owner != peer && at.elapsed() < Duration::from_secs(600) {
                    return;
                }
            }
        }
        if !self.limiter.lock().unwrap().allow(peer.ip()) {
            return;
        }
        let Some((client_nonce, _)) =
            parse_hello(keys, payload, &manager.machine_id, "companion", now_secs())
        else {
            return; // silent: invalid, wrong pairing, wrong machine
        };
        // Discovery/punch hello acked: name the source class
        // so a broadcast-discovery recovery is provable from
        // this log alone (masked, transition-frequency only
        // because retransmits take the resend path above).
        log(&format!(
            "outside: HS1/UDP hello acked from {} peer {} (discovery/punch)",
            format!("{:?}", classify(peer.ip())).to_lowercase(),
            mask_host(&peer.ip().to_string())));
        self.seen_nonces
            .lock()
            .unwrap()
            .insert(client_nonce, (peer, Instant::now()));
        let server_nonce = random::<16>();
        let ack = make_ack(keys, &client_nonce, &server_nonce, &random::<12>(), now_secs(), &manager.machine_id);
        let ack_packet = udp_packet(T_ACK, &[0u8; 8], 0, 0, 1, &ack);
        let sk = keys.session_keys(&client_nonce, &server_nonce);
        self.pending_resp.lock().unwrap().insert(peer, PendingResponder {
            server_nonce,
            client_nonce,
            ack_packet: ack_packet.clone(),
            sk,
            expiry: Instant::now() + Duration::from_secs(30),
            last_ack_sent: Instant::now(),
        });
        let _ = socket.send_to(&ack_packet, peer);
    }

    fn handle_ack(&self, manager: &Arc<Manager>, keys: &Keys, socket: &Arc<UdpSocket>, peer: SocketAddr, payload: &[u8]) {
        let pending = {
            let mut map = self.pending_init.lock().unwrap();
            match map.get(&peer) {
                Some(p) if p.expiry > Instant::now() => {
                    let copy = PendingInitiator {
                        client_nonce: p.client_nonce,
                        hello_packet: p.hello_packet.clone(),
                        expect_machine_id: p.expect_machine_id.clone(),
                        expiry: p.expiry,
                    };
                    Some(copy)
                }
                _ => None,
            }
        };
        let Some(pending) = pending else { return };
        let Some((server_nonce, _)) = parse_ack(
            keys, payload, &pending.client_nonce, &pending.expect_machine_id, now_secs(),
        ) else {
            return;
        };
        let sk = keys.session_keys(&pending.client_nonce, &server_nonce);
        let confirm = make_confirm(&sk, &server_nonce, now_secs());
        let packet = udp_packet(T_CONFIRM, &sk.session_id, 0, 0, 1, &confirm);
        for _ in 0..3 {
            let _ = socket.send_to(&packet, peer);
        }
        self.pending_init.lock().unwrap().remove(&peer);
        self.establish(manager, socket.clone(), peer, sk, true, keys.key_id);
    }

    fn establish(
        &self,
        manager: &Arc<Manager>,
        socket: Arc<UdpSocket>,
        peer: SocketAddr,
        sk: SessionKeys,
        we_initiated: bool,
        key_id: [u8; 8],
    ) -> Arc<UdpSession> {
        let session = Arc::new(UdpSession {
            peer,
            socket,
            sk,
            we_initiated,
            send_seq: AtomicU32::new(0),
            window: Mutex::new(ReplayWindow::default()),
            dedupe: Mutex::new(HashMap::new()),
            waiters: Arc::new(Mutex::new(HashMap::new())),
            key_id,
            last_seen: Mutex::new(Instant::now()),
        });
        self.sessions.lock().unwrap().insert(peer, session.clone());
        manager.register_session(session.clone());
        log(&format!(
            "outside: HS1/UDP session established with {} ({})",
            peer.ip(),
            if we_initiated { "we knocked" } else { "phone knocked" }
        ));
        session
    }

    fn handle_data(
        &self,
        manager: &Arc<Manager>,
        socket: &Arc<UdpSocket>,
        peer: SocketAddr,
        session_id: [u8; 8],
        seq: u32,
        ct: &[u8],
    ) {
        let session = {
            let sessions = self.sessions.lock().unwrap();
            sessions.get(&peer).filter(|s| s.sk.session_id == session_id).cloned()
        };
        let session = match session {
            Some(s) => s,
            None => {
                // Data before confirm (UDP reorder): a valid AEAD
                // under the pending session key proves the peer;
                // establish implicitly.
                let pending = self.pending_resp.lock().unwrap().remove(&peer);
                match pending {
                    Some(p) if p.sk.session_id == session_id && p.expiry > Instant::now() => {
                        let keys = manager.keys();
                        let key_id = keys.map(|k| k.key_id).unwrap_or([0u8; 8]);
                        self.establish(manager, socket.clone(), peer, p.sk, false, key_id)
                    }
                    _ => return,
                }
            }
        };
        *session.last_seen.lock().unwrap() = Instant::now();
        if let Some(cached) = session.dedupe.lock().unwrap().get(&seq).cloned() {
            session.send_datagrams(&cached);
            return;
        }
        if !session.window.lock().unwrap().check_and_mark(seq) {
            return; // replay
        }
        let Some(plain) = open_data(&session.sk, !session.we_initiated, seq, ct) else {
            log("outside: HS1/UDP data failed AEAD; dropping");
            return;
        };
        let s = session.clone();
        let respond: Arc<dyn Fn(&[u8]) + Send + Sync> = Arc::new(move |resp: &[u8]| {
            let datagrams = s.send_data(resp);
            s.dedupe.lock().unwrap().insert(seq, datagrams);
        });
        handle_data_json(
            manager,
            session.key_id,
            classify(peer.ip()),
            &plain,
            &session.waiters,
            respond,
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_keys() -> Keys {
        // Fixed token: 32 bytes 0x00..0x1f, base64url.
        let raw: Vec<u8> = (0u8..32).collect();
        let token = base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(raw);
        derive_keys(&token).unwrap()
    }

    /// Pinned wire vectors: Companion's Outside.kt derives the
    /// identical keys/topics/hello from the identical token
    /// (token = bytes 0x00..0x1f base64url). If these change,
    /// the Kotlin side must change in the same commit or HS1
    /// breaks between versions.
    #[test]
    fn pinned_vectors() {
        let k = test_keys();
        assert_eq!(hex(&k.key_id), "ca5d6977a5aa9e7b");
        assert_eq!(hex(&k.k_auth),
            "63ee53b98110814e4ad849beefa654e7292be6c3432648a75364bf48f54c8a11");
        assert_eq!(hex(&k.k_relay),
            "f668fbd60bab6beb0d92c2933052364f471f28c500236d9f78a3b544eccedd60");
        assert_eq!(k.topic(true), "hs1-c93d7e988f2f9195a74700d0f75eca07");
        assert_eq!(k.topic(false), "hs1-397707c9968c33086b68be8b3a1b5318");
        let client_nonce = [7u8; 16];
        let server_nonce = [9u8; 16];
        let hello = make_hello(&k, &client_nonce, &[3u8; 12], 1_700_000_000,
                               "machine-abc", "companion");
        assert_eq!(hello.len(), 36 + 256 + 16);
        assert_eq!(hex(&hello[..36]),
            "ca5d6977a5aa9e7b07070707070707070707070707070707030303030303030303030303");
        let sk = k.session_keys(&client_nonce, &server_nonce);
        assert_eq!(hex(&sk.session_id), "ff40019d2d589d42");
        assert_eq!(hex(&sk.i2r),
            "26189f833748d43577efeee12365e59a2a06ef12ae4276a6a1c139a8c793fdd0");
    }

    #[test]
    fn handshake_round_trip_and_pinning() {
        let k = test_keys();
        let now = 1_700_000_000u64;
        let client_nonce = [7u8; 16];
        let server_nonce = [9u8; 16];
        let hello = make_hello(&k, &client_nonce, &[3u8; 12], now, "machine-abc", "companion");
        let (nonce, json) = parse_hello(&k, &hello, "machine-abc", "companion", now).unwrap();
        assert_eq!(nonce, client_nonce);
        assert_eq!(json["role"], "companion");
        // Pinned to a different machine: silent drop.
        assert!(parse_hello(&k, &hello, "machine-xyz", "companion", now).is_none());
        // Wrong role.
        assert!(parse_hello(&k, &hello, "machine-abc", "desktop", now).is_none());
        // Stale timestamp (replay).
        assert!(parse_hello(&k, &hello, "machine-abc", "companion", now + 3600).is_none());
        // Tampered ciphertext.
        let mut bad = hello.clone();
        *bad.last_mut().unwrap() ^= 1;
        assert!(parse_hello(&k, &bad, "machine-abc", "companion", now).is_none());
        // Wrong pairing token.
        let other = derive_keys(&fresh_token_for_test()).unwrap();
        assert!(parse_hello(&other, &hello, "machine-abc", "companion", now).is_none());

        let ack = make_ack(&k, &client_nonce, &server_nonce, &[4u8; 12], now, "machine-abc");
        let (sn, ack_json) = parse_ack(&k, &ack, &client_nonce, "machine-abc", now).unwrap();
        assert_eq!(sn, server_nonce);
        assert_eq!(ack_json["machine_id"], "machine-abc");
        assert!(parse_ack(&k, &ack, &client_nonce, "machine-xyz", now).is_none());
        assert!(parse_ack(&k, &ack, &[1u8; 16], "machine-abc", now).is_none());
        // No amplification: ack no larger than hello.
        assert!(ack.len() <= hello.len() + 16);

        let sk = k.session_keys(&client_nonce, &server_nonce);
        let confirm = make_confirm(&sk, &server_nonce, now);
        assert!(parse_confirm(&sk, &confirm, &server_nonce, now));
        assert!(!parse_confirm(&sk, &confirm, &[2u8; 16], now));

        // Data both directions, wrong direction fails.
        let ct = seal_data(&sk, true, 1, b"{\"id\":\"1\"}");
        assert_eq!(open_data(&sk, true, 1, &ct).unwrap(), b"{\"id\":\"1\"}");
        assert!(open_data(&sk, false, 1, &ct).is_none());
        assert!(open_data(&sk, true, 2, &ct).is_none());
    }

    fn fresh_token_for_test() -> String {
        crate::power::fresh_token()
    }

    #[test]
    fn key_separation_and_topics() {
        let k = test_keys();
        assert_ne!(k.k_auth, k.k_offer);
        assert_ne!(k.k_offer, k.k_topic);
        assert_ne!(k.k_topic, k.k_session_root);
        assert_ne!(k.k_session_root, k.k_relay);
        assert_ne!(k.k_offer, k.k_relay);
        assert_ne!(k.topic(true), k.topic(false));
        assert!(k.topic(true).starts_with("hs1-"));
        // Deterministic for the same token.
        assert_eq!(test_keys().key_id, k.key_id);
        assert_eq!(test_keys().topic(true), k.topic(true));
        // Empty token derives nothing.
        assert!(derive_keys("").is_none());
    }

    #[test]
    fn mailbox_seal_open_padded() {
        let k = test_keys();
        let sealed = seal_mailbox(&k, json!({"kind": "presence", "ts": 5}), PRESENCE_PAD);
        let opened = open_mailbox(&k, &sealed).unwrap();
        assert_eq!(opened["kind"], "presence");
        // Padded: two different payloads seal to the same length.
        let sealed2 = seal_mailbox(&k, json!({"kind": "offer", "purpose": "punch",
            "candidates": {"ipv6": ["2001:db8::1"]}}), PRESENCE_PAD);
        assert_eq!(sealed.len(), sealed2.len());
        let other = derive_keys(&fresh_token_for_test()).unwrap();
        assert!(open_mailbox(&other, &sealed).is_none());
    }

    #[test]
    fn replay_window() {
        let mut w = ReplayWindow::default();
        assert!(w.check_and_mark(1));
        assert!(!w.check_and_mark(1));
        assert!(w.check_and_mark(3));
        assert!(w.check_and_mark(2)); // out of order within window
        assert!(!w.check_and_mark(2));
        assert!(!w.check_and_mark(0));
        assert!(w.check_and_mark(1000)); // jump forward
        assert!(!w.check_and_mark(3)); // too old now
        assert!(w.seen(1000));
    }

    #[test]
    fn rate_limiter_caps() {
        let mut rl = RateLimiter::default();
        let ip: IpAddr = "203.0.113.9".parse().unwrap();
        for _ in 0..30 {
            assert!(rl.allow(ip));
        }
        assert!(!rl.allow(ip));
        // A different IP still has its own budget.
        assert!(rl.allow("203.0.113.10".parse().unwrap()));
    }

    #[test]
    fn mask_host_never_leaks_full_address() {
        assert_eq!(mask_host("192.168.1.20"), "192.168.x.x");
        assert_eq!(mask_host("203.0.113.9"), "203.0.x.x");
        assert_eq!(mask_host("2601:1234::5"), "2601:…");
        assert_eq!(mask_host(""), "none");
        assert_eq!(mask_endpoint(&Some(("192.168.1.20".into(), 18781))),
                   "192.168.x.x:18781");
        assert_eq!(mask_endpoint(&None), "none");
    }

    #[test]
    fn peer_classification() {
        use PeerClass::*;
        assert_eq!(classify("127.0.0.1".parse().unwrap()), Loopback);
        assert_eq!(classify("::1".parse().unwrap()), Loopback);
        assert_eq!(classify("192.168.1.20".parse().unwrap()), Private);
        assert_eq!(classify("10.0.0.5".parse().unwrap()), Private);
        assert_eq!(classify("172.16.3.4".parse().unwrap()), Private);
        assert_eq!(classify("100.64.1.2".parse().unwrap()), Private); // CGNAT/Tailscale
        assert_eq!(classify("169.254.1.1".parse().unwrap()), Private);
        assert_eq!(classify("fe80::1".parse().unwrap()), Private);
        assert_eq!(classify("fd00::1".parse().unwrap()), Private);
        assert_eq!(classify("203.0.113.9".parse().unwrap()), Public);
        assert_eq!(classify("2600::1".parse().unwrap()), Public);
        assert_eq!(classify("::ffff:192.168.1.1".parse().unwrap()), Private);
        assert_eq!(classify("::ffff:203.0.113.9".parse().unwrap()), Public);
    }

    #[test]
    fn ipv6_candidate_parsing() {
        let ipconfig = "   IPv6 Address. . . . . . . . . . . : 2601:1234:abcd::5(Preferred)\r\n   Temporary IPv6 Address. . . . . . : 2601:1234:abcd::99(Preferred)\r\n   Link-local IPv6 Address . . . . . : fe80::1%12(Preferred)\r\n   IPv4 Address. . . . . . . . . . . : 192.168.1.20(Preferred)";
        assert_eq!(parse_ipv6_candidates(ipconfig),
                   vec!["2601:1234:abcd::5", "2601:1234:abcd::99"]);
        let ifconfig = "inet6 fe80::1%en0 prefixlen 64\ninet6 2601:db8::7 prefixlen 64 autoconf";
        assert_eq!(parse_ipv6_candidates(ifconfig), vec!["2601:db8::7"]);
        let ip_addr = "2: eth0    inet6 2001:4860::8888/64 scope global";
        assert_eq!(parse_ipv6_candidates(ip_addr), vec!["2001:4860::8888"]);
        assert!(!is_global_ipv6("2001:db8::1".parse().unwrap())); // documentation
        assert!(!is_global_ipv6("fd00::1".parse().unwrap()));
    }

    #[test]
    fn gateway_parsing() {
        assert_eq!(parse_gateway("   Default Gateway . . . . . . . . . : 192.168.1.1"),
                   Some(Ipv4Addr::new(192, 168, 1, 1)));
        assert_eq!(parse_gateway("default via 10.0.0.1 dev eth0 proto dhcp"),
                   Some(Ipv4Addr::new(10, 0, 0, 1)));
        assert_eq!(parse_gateway("   gateway: 172.16.0.1"),
                   Some(Ipv4Addr::new(172, 16, 0, 1)));
        assert_eq!(parse_gateway("nothing here"), None);
    }

    #[test]
    fn stun_codec() {
        let txid = [5u8; 12];
        let req = stun_request(&txid);
        assert_eq!(req.len(), 20);
        assert_eq!(&req[8..20], &txid);
        // Craft a success response: XOR-MAPPED 203.0.113.9:54321.
        let mut resp = Vec::new();
        resp.extend_from_slice(&0x0101u16.to_be_bytes());
        resp.extend_from_slice(&12u16.to_be_bytes());
        resp.extend_from_slice(&0x2112_A442u32.to_be_bytes());
        resp.extend_from_slice(&txid);
        resp.extend_from_slice(&0x0020u16.to_be_bytes());
        resp.extend_from_slice(&8u16.to_be_bytes());
        resp.push(0);
        resp.push(0x01);
        resp.extend_from_slice(&(54321u16 ^ 0x2112).to_be_bytes());
        let cookie = 0x2112_A442u32.to_be_bytes();
        let ip = [203, 0, 113, 9];
        for i in 0..4 {
            resp.push(ip[i] ^ cookie[i]);
        }
        assert_eq!(stun_parse_mapped(&resp, &txid),
                   Some("203.0.113.9:54321".parse().unwrap()));
        assert!(stun_parse_mapped(&resp, &[6u8; 12]).is_none());
    }

    #[test]
    fn pcp_and_natpmp_codecs() {
        let nonce = [8u8; 12];
        let req = pcp_map_request(Ipv4Addr::new(192, 168, 1, 20), 6, 18781, 18781, 3600, &nonce);
        assert_eq!(req.len(), 60);
        assert_eq!(req[0], 2);
        assert_eq!(req[1], 1);
        // Craft a success response mapping to 203.0.113.9:18781.
        let mut resp = vec![0u8; 60];
        resp[0] = 2;
        resp[1] = 0x81;
        resp[3] = 0;
        resp[4..8].copy_from_slice(&3600u32.to_be_bytes());
        resp[24..36].copy_from_slice(&nonce);
        resp[42..44].copy_from_slice(&18781u16.to_be_bytes());
        resp[44..60].copy_from_slice(&v4_mapped(Ipv4Addr::new(203, 0, 113, 9)));
        let (result, lease, external, ip) = pcp_parse_response(&resp, &nonce).unwrap();
        assert_eq!((result, lease, external), (0, 3600, 18781));
        assert_eq!(ip.to_string(), "203.0.113.9");
        assert!(pcp_parse_response(&resp, &[1u8; 12]).is_none());

        let req = natpmp_map_request(true, 18781, 18781, 3600);
        assert_eq!(req.len(), 12);
        assert_eq!(req[1], 2);
        let mut resp = vec![0u8; 16];
        resp[1] = 130;
        resp[8..10].copy_from_slice(&18781u16.to_be_bytes());
        resp[10..12].copy_from_slice(&18783u16.to_be_bytes());
        resp[12..16].copy_from_slice(&3600u32.to_be_bytes());
        assert_eq!(natpmp_parse_response(&resp, true), Some((0, 3600, 18781, 18783)));
        assert!(natpmp_parse_response(&resp, false).is_none());
        // Never map the bridge/phone ports.
        assert!(!MAP_EXTERNAL_CANDIDATES.contains(&18780));
        assert!(!MAP_EXTERNAL_CANDIDATES.contains(&18782));
        assert_eq!(MAP_EXTERNAL_CANDIDATES[0], crate::power::POWER_PORT);
    }

    #[test]
    fn upnp_parsing() {
        let ssdp = "HTTP/1.1 200 OK\r\nLOCATION: http://192.168.1.1:5000/rootDesc.xml\r\nST: urn:...";
        assert_eq!(parse_ssdp_location(ssdp).unwrap(),
                   "http://192.168.1.1:5000/rootDesc.xml");
        let xml = "<root><device><serviceList>\
            <service><serviceType>urn:schemas-upnp-org:service:WANIPConnection:1</serviceType>\
            <controlURL>/ctl/IPConn</controlURL></service>\
            </serviceList></device></root>";
        assert_eq!(upnp_control_url("http://192.168.1.1:5000/rootDesc.xml", xml).unwrap(),
                   "http://192.168.1.1:5000/ctl/IPConn");
        let body = soap_body("AddPortMapping", &[
            ("NewExternalPort", "18781".into()),
            ("NewProtocol", "TCP".into()),
        ]);
        assert!(body.contains("<NewExternalPort>18781</NewExternalPort>"));
        assert_eq!(xml_tag("<NewExternalIPAddress>203.0.113.9</NewExternalIPAddress>",
                           "NewExternalIPAddress").unwrap(), "203.0.113.9");
    }

    #[test]
    fn udp_fragmentation_round_trip() {
        let session_id = [4u8; 8];
        let ct = vec![0xABu8; 2500];
        let datagrams = fragment_data(&session_id, 42, &ct);
        assert_eq!(datagrams.len(), 3);
        for d in &datagrams {
            assert!(d.len() <= MAX_UDP_DATAGRAM, "datagram {} bytes", d.len());
        }
        let mut reassembled = Vec::new();
        for d in &datagrams {
            let (kind, sid, seq, _idx, count, payload) = parse_udp_packet(d).unwrap();
            assert_eq!(kind, T_DATA);
            assert_eq!(sid, session_id);
            assert_eq!(seq, 42);
            assert_eq!(count, 3);
            reassembled.extend_from_slice(payload);
        }
        assert_eq!(reassembled, ct);
        assert!(parse_udp_packet(b"GET / HTTP/1.1").is_none());
    }

    #[test]
    fn candidates_json_round_trip() {
        let cand = Candidates {
            ipv6: vec!["2601::5".into()],
            mapped: Some(("203.0.113.9".into(), 18781)),
            mapped_udp_port: Some(18781),
            srflx: Some(("203.0.113.9".into(), 40000)),
            lan: Some(("192.168.1.20".into(), 18781)),
            nat: "cone".into(),
            mapping_error: String::new(),
        };
        let back = Candidates::from_json(&cand.to_json());
        assert_eq!(back.ipv6, cand.ipv6);
        assert_eq!(back.mapped, cand.mapped);
        assert_eq!(back.srflx, cand.srflx);
        assert_eq!(back.nat, "cone");
        let targets = cand.udp_targets(18781);
        assert_eq!(targets[0].to_string(), "203.0.113.9:40000");
    }

    #[test]
    fn mailbox_line_parsing() {
        let text = "{\"id\":\"a1\",\"time\":100,\"event\":\"open\",\"topic\":\"x\"}\n\
                    {\"id\":\"a2\",\"time\":101,\"event\":\"message\",\"topic\":\"x\",\"message\":\"sealed\"}\n\
                    {\"id\":\"a3\",\"time\":102,\"event\":\"keepalive\"}";
        let msgs = parse_mailbox_lines(text);
        assert_eq!(msgs.len(), 1);
        assert_eq!(msgs[0].0, "a2");
        assert_eq!(msgs[0].2, "sealed");
    }

    #[test]
    fn relay_seal_open_round_trip_and_wrong_key() {
        let k = test_keys();
        let req = json!({
            "kind": "relay-req", "v": 1, "ts": 1_700_000_000u64,
            "id": "abc123", "machine_id": "machine-abc",
            "method": "GET", "path": "/power/stats", "body": null,
        });
        let sealed = seal_relay(&k, &req).unwrap();
        let opened = open_relay(&k, &sealed).unwrap();
        assert_eq!(opened["kind"], "relay-req");
        assert_eq!(opened["id"], "abc123");
        assert_eq!(opened["path"], "/power/stats");
        // Fixed size: a bigger body seals to the same length.
        let resp = json!({
            "kind": "relay-resp", "v": 1, "ts": 1_700_000_000u64,
            "id": "abc123", "machine_id": "machine-abc",
            "status": 200, "body": {"hostname": "pc", "blob": "x".repeat(500)},
        });
        assert_eq!(seal_relay(&k, &resp).unwrap().len(), sealed.len());
        assert!(sealed.len() <= RELAY_MAX_SEALED_CHARS);
        // Wrong pairing token cannot open it; mailbox key neither.
        let other = derive_keys(&fresh_token_for_test()).unwrap();
        assert!(open_relay(&other, &sealed).is_none());
        assert!(open_mailbox(&k, &sealed).is_none());
        // Oversized sealed input is rejected before decoding.
        assert!(open_relay(&k, &"A".repeat(RELAY_MAX_SEALED_CHARS + 1)).is_none());
        // JSON that cannot fit the 2048-byte frame is never sealed.
        let huge = json!({"kind": "relay-resp", "body": {"blob": "x".repeat(3000)}});
        assert!(seal_relay(&k, &huge).is_none());
        // The small-error substitution always fits and reports 502.
        let (sealed_err, status, _) =
            seal_relay_resp(&k, "abc123", "machine-abc", 200, json!({"blob": "x".repeat(3000)}));
        assert_eq!(status, 502);
        assert_eq!(open_relay(&k, &sealed_err).unwrap()["status"], 502);
    }

    #[test]
    fn relay_allowlist_and_frame_validation() {
        for (method, path) in [
            ("GET", "/power/status"), ("GET", "/power/identity"),
            ("GET", "/power/stats"), ("POST", "/power/stats"),
            ("POST", "/power/hibernate"),
            ("POST", "/power/sleep"), ("POST", "/power/reboot"),
            ("POST", "/power/plug-association"),
        ] {
            assert!(relay_allowed(method, path), "{method} {path}");
        }
        for (method, path) in [
            ("GET", "/power/reboot"),
            ("GET", "/power/processes"), ("POST", "/power/register-phone"),
            // Fleet logs / LR never ride relay (size + privacy).
            ("GET", "/power/logs"), ("POST", "/power/logs"),
            ("GET", "/power/logs?catalog=1"),
            ("GET", "/power/logs?app=picket"),
            ("GET", "/power/lr-state"), ("POST", "/power/lr-action"),
            ("GET", "/power/lr-status"),
            ("POST", "/power/service-config"), ("POST", "/find/ring"),
            ("GET", "/find/location"), ("DELETE", "/power/status"),
        ] {
            assert!(!relay_allowed(method, path), "{method} {path}");
        }
        let now = 1_700_000_000u64;
        let frame = json!({
            "kind": "relay-req", "v": 1, "ts": now,
            "id": "abc123", "machine_id": "machine-abc",
            "method": "POST", "path": "/power/reboot", "body": null,
        });
        assert_eq!(
            relay_frame_id(&frame, "relay-req", "machine-abc", now).as_deref(),
            Some("abc123"));
        // Stale, mis-pinned, wrong kind/version, empty id: drop.
        assert!(relay_frame_id(&frame, "relay-req", "machine-abc", now + 121).is_none());
        assert!(relay_frame_id(&frame, "relay-req", "machine-xyz", now).is_none());
        assert!(relay_frame_id(&frame, "relay-resp", "machine-abc", now).is_none());
        let mut bad = frame.clone();
        bad["v"] = json!(2);
        assert!(relay_frame_id(&bad, "relay-req", "machine-abc", now).is_none());
        bad = frame.clone();
        bad["id"] = json!("");
        assert!(relay_frame_id(&bad, "relay-req", "machine-abc", now).is_none());
        bad = frame;
        bad["machine_id"] = json!("");
        assert!(relay_frame_id(&bad, "relay-req", "machine-abc", now).is_none());
    }

    #[test]
    fn relay_dedupe_rate_and_stats_cache() {
        let mut state = RelayState::default();
        let resp = |status: u16| CachedRelayResp {
            path: "/power/reboot".into(), status, body: json!({"ok": true}),
        };
        state.store("id-1".into(), resp(200));
        assert_eq!(state.cached("id-1").unwrap().status, 200);
        assert!(state.cached("id-2").is_none());
        // Re-storing an id replaces, never duplicates.
        state.store("id-1".into(), resp(502));
        assert_eq!(state.cached("id-1").unwrap().status, 502);
        // Cache is capped at 128; oldest evicted first.
        for i in 0..200 {
            state.store(format!("bulk-{i}"), resp(200));
        }
        assert_eq!(state.dedupe.len(), RELAY_DEDUPE_MAX);
        assert!(state.cached("bulk-0").is_none());
        assert!(state.cached("bulk-199").is_some());
        // Pending marks an in-flight dispatch exactly once.
        state.mark_pending("in-flight");
        assert!(state.is_pending("in-flight"));
        state.clear_pending("in-flight");
        assert!(!state.is_pending("in-flight"));
        // Rate: 40/minute, then the window slides.
        let t0 = Instant::now();
        for _ in 0..RELAY_RATE_PER_MIN {
            assert!(state.allow_rate(t0));
        }
        assert!(!state.allow_rate(t0));
        assert!(state.allow_rate(t0 + Duration::from_secs(61)));
        // Stats cache: fresh within 4 s, stale after.
        state.store_stats(t0, 200, json!({"cpu": 12}));
        assert_eq!(state.stats_cached(t0 + Duration::from_secs(3)).unwrap().0, 200);
        assert!(state.stats_cached(t0 + Duration::from_secs(5)).is_none());
    }

    #[test]
    fn relay_compression_round_trip_and_fallback() {
        let k = test_keys();
        let body = json!({"hostname": "DESKTOP-SHAWNR",
            "cpu_pct": 42.0, "watts": {"cpu": 55.0, "gpu": 120.0,
            "total": 175.0}, "disk_drives": [{"name": "C:",
            "read_mbps": 3.0}], "outside": {"candidates": {}}});
        let req = json!({"kind": "relay-resp", "v": 1,
            "ts": now_secs(), "id": "abc123",
            "machine_id": "machine-abc", "status": 200,
            "body": body});
        let plain = seal_relay(&k, &req).unwrap();
        let packed = seal_relay_z(&k, &req, true).unwrap();
        assert!(packed.len() < plain.len(),
            "compressed {} !< plain {}", packed.len(), plain.len());
        assert_eq!(open_relay(&k, &packed).unwrap()["body"],
            req["body"]);
        // Old peer: never compressed, fixed-size frame.
        assert_eq!(seal_relay_z(&k, &req, false).unwrap().len(),
            plain.len());
        // Bomb / tamper rejection.
        assert!(relay_decode(&json!({"z": 1,
            "n": 10_000_000, "d": "AAAA"})).is_none());
        assert!(relay_decode(&json!({"z": 1,
            "n": 5, "d": "not-base64!!"})).is_none());
        let enc = relay_encode(&req, true);
        let mut tampered = enc.clone();
        tampered["n"] = json!(9999);
        assert!(relay_decode(&tampered).is_none());
        assert_eq!(relay_decode(&enc).unwrap()["body"], req["body"]);
    }

    #[test]
    fn mailbox_429_backoff_delay() {
        // Presence backs off hard (patched 2026-12-25): the
        // old 60 s -> 5 min schedule retried a 429 mailbox
        // every 5 minutes all day.
        assert_eq!(mailbox_backoff_delay(PublishKind::Presence, 1, None), Duration::from_secs(120));
        assert_eq!(mailbox_backoff_delay(PublishKind::Presence, 2, None), Duration::from_secs(240));
        assert_eq!(mailbox_backoff_delay(PublishKind::Presence, 3, None), Duration::from_secs(480));
        assert_eq!(mailbox_backoff_delay(PublishKind::Presence, 4, None), Duration::from_secs(960));
        assert_eq!(mailbox_backoff_delay(PublishKind::Presence, 5, None), Duration::from_secs(1800));
        assert_eq!(mailbox_backoff_delay(PublishKind::Presence, 9, None), Duration::from_secs(1800));
        // Urgent unchanged, independent scope.
        assert_eq!(mailbox_backoff_delay(PublishKind::Urgent, 1, None), Duration::from_secs(60));
        assert_eq!(mailbox_backoff_delay(PublishKind::Urgent, 9, None), Duration::from_secs(180));
        assert_eq!(mailbox_backoff_delay(PublishKind::Presence, 1, Some(300)), Duration::from_secs(300));
        assert_eq!(mailbox_backoff_delay(PublishKind::Presence, 3, Some(10)), Duration::from_secs(480));
        assert_eq!(mailbox_backoff_delay(PublishKind::Presence, 1, Some(99_999)), Duration::from_secs(1800));
        assert_eq!(mailbox_backoff_delay(PublishKind::Urgent, 1, Some(99_999)), Duration::from_secs(180));
        // Presence cadence: 6-hour heartbeat backstop, with a
        // debounce floor for change-driven republishes.
        assert_eq!(PRESENCE_HEARTBEAT, Duration::from_secs(6 * 3600));
        assert!(PRESENCE_MIN_INTERVAL >= Duration::from_secs(60));
        assert!(PRESENCE_MIN_INTERVAL < PRESENCE_HEARTBEAT);
        // Publish decision: unchanged content inside the
        // heartbeat never publishes; changed content waits
        // out the debounce; backoff window blocks all.
        let m = Duration::from_secs(60);
        assert!(!presence_publish_due(false, Some(m * 30), true));
        assert!(presence_publish_due(false, Some(PRESENCE_HEARTBEAT), true));
        assert!(presence_publish_due(false, None, true));
        assert!(!presence_publish_due(true, Some(m), true));
        assert!(presence_publish_due(true, Some(PRESENCE_MIN_INTERVAL), true));
        assert!(!presence_publish_due(true, None, false));
        assert!(!presence_publish_due(false, None, false));
    }

    #[test]
    fn outside_state_gating() {
        let state = OutsideState::new(Mode::Auto, false);
        assert!(!state.effective(), "no exposure before pairing");
        state.note_paired();
        assert!(state.effective(), "auto on once paired");
        // Legacy Off migrates to on: no toggle remains.
        state.set_mode(Mode::Off);
        assert!(state.effective());
        assert_eq!(Mode::parse("off"), Mode::Auto);
        assert_eq!(Mode::from_config(Some(false)), Mode::Auto);
        state.set_mode(Mode::On);
        assert!(state.effective());
        let unpaired_on = OutsideState::new(Mode::On, false);
        assert!(!unpaired_on.effective(), "even On waits for pairing");
    }
}
