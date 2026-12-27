// ---------------------------------------------------------------------------
// Localhost bridge: lets the single-file web edition control the
// thermostat through the desktop app.
//
// A browser page cannot speak HomeKit (no raw TCP, no mDNS, no
// SRP/ChaCha20 sessions), so the desktop app serves a tiny HTTP API
// on loopback only, and the web page calls it. This module is ONLY
// the transport:
//
//   * It binds 127.0.0.1 (never 0.0.0.0) and refuses any peer that is
//     not loopback, so nothing off this computer can reach it.
//   * It exposes thermostat endpoints ONLY. It never serves Tuya
//     credentials, config contents, or any other app state — it does
//     not even know they exist. Status/discover/set/forget requests
//     are forwarded to the UI thread over a channel and answered
//     through the SAME spawn/report machinery the desktop tile uses
//     (one pairing store in cfg.thermostat, one busy flag, one
//     result channel); only pairing itself runs on the bridge's own
//     threads (see the two-step note below), with the finished
//     pairing handed to the UI thread to persist.
//   * It runs on its own thread and never blocks the UI thread; the
//     UI thread only drains the request channel once per frame.
//   * It runs always, paired or not: discovery and pairing from the
//     web page need it before any pairing exists.
//   * Two-step pairing (rotating-code thermostats): POST
//     /thermostat/pair/begin opens a session (M1/M2, no code needed)
//     and returns a pending_id; POST /thermostat/pair/finish sends
//     the code the thermostat is showing (M3..M6) and, on success,
//     hands the finished pairing to the UI thread to persist;
//     POST /thermostat/pair/cancel drops the session. The sessions
//     live only in the bridge's PairSessions map — never in config,
//     never on the UI thread. The setup code (pin) is carried in
//     memory for one finish request only. It is never written to
//     config, never logged, never echoed in a response, and never
//     part of a pending session (the code arrives only at finish).
//     BridgeRequest deliberately has NO Debug impl, so a stray log
//     can never print a pin.
//
// CORS: every response carries Access-Control-Allow-Origin: * plus
// the Private-Network header, and OPTIONS is answered 204, so the
// page served from GitHub Pages (https) can call http://localhost
// (localhost is a browser-trustworthy origin — the standard
// companion-app pattern). Whether a given browser actually permits
// the https-page-to-localhost fetch is browser behaviour the field
// test must confirm; see the report notes.
// ---------------------------------------------------------------------------

use crate::hap::{DiscoveredDevice, PendingPairSetup, ThermostatState};
use serde_json::{json, Map, Value};
use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{Shutdown, SocketAddr, TcpListener, TcpStream};
use std::sync::mpsc::{channel, Sender};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

/// Loopback only — never 0.0.0.0. The port is fixed so the web page
/// knows where to look; it is not shown in user-facing copy.
pub const BRIDGE_BIND_ADDR: &str = "127.0.0.1";
pub const BRIDGE_PORT: u16 = 18780;

/// Largest request body accepted (a pair/set JSON body is < 1 KiB;
/// anything bigger is not one of our requests).
const MAX_BODY_BYTES: usize = 64 * 1024;
const MAX_HEADER_BYTES: usize = 16 * 1024;

/// How long an HTTP handler waits for the UI thread to answer. HAP
/// discovery alone takes ~8 s and pairing can take longer; 90 s
/// covers the retries while still bounding a hung request.
const REPLY_TIMEOUT: Duration = Duration::from_secs(90);

// ---------------------------------------------------------------------------
// Wire types: what crosses the channel to the UI thread.
// ---------------------------------------------------------------------------

/// Answer to one bridge request: an HTTP status plus a JSON body.
pub struct BridgeResponse {
    pub status: u16,
    pub body: Value,
}

/// Latest widget snapshot + camera frames, shared between the UI
/// thread (publishes the snapshot), the camera pump workers
/// (publish frames as they arrive) and the bridge threads (answer
/// GET /widgets). This exists because eframe throttles repaints of
/// a minimized/invisible window to 100 ms: when /widgets was
/// answered on the UI thread, minimizing Homestead capped the
/// Picket camera preview at ~10 fps even in Native mode. Frames
/// now flow worker -> shared -> bridge with no UI pass involved,
/// so Native stays native while minimized or in the tray.
pub struct WidgetFrame {
    pub w: usize,
    pub h: usize,
    pub rgba: Vec<u8>,
    pub seq: u64,
    /// Wall-clock arrival (patched 2026-12-26): lets the stall
    /// watchdog work while only a widget host watches.
    pub arrived_wall_ms: i64,
    /// PNG (base64) cache for `seq`, filled by the first poll that
    /// needs it so repeat polls of the same frame never re-encode.
    /// Legacy path: old Picket builds read frame_png from
    /// GET /widgets; new builds use the binary JPEG endpoint.
    pub encoded: Option<(u64, String)>,
    /// JPEG cache for `seq` (binary frame endpoint), same
    /// fill-once rule. Arc so a 12-30 fps poll clones a
    /// pointer, not the frame.
    pub jpeg: Option<(u64, Arc<Vec<u8>>)>,
}

#[derive(Default)]
pub struct WidgetShared {
    /// Snapshot JSON without camera frames (frame_png null);
    /// `widgets_response` fills frames in from `frames`.
    pub snapshot: Value,
    pub frames: HashMap<String, WidgetFrame>,
    /// Last GET /widgets poll (idle audit): camera pumps decode
    /// only while the window is on screen or a widget host has
    /// polled recently — Picket polls every 2 s while its flyout
    /// is open, so a 15 s window keeps Native preview identical
    /// while watched and lets ffmpeg stop entirely when not.
    pub last_poll: Option<Instant>,
    /// Wall-clock twin of last_poll (patched 2026-12-25):
    /// the monotonic clock pauses across sleep/hibernate,
    /// so after wake last_poll looks seconds old while the
    /// snapshot is from last night and the UI never got its
    /// repaint wake. System time is the reference that
    /// cannot lie about a hibernate gap.
    pub last_poll_wall_ms: i64,
    /// UI wake handle, set by the UI thread on publish: a poll
    /// arriving after an idle stretch requests a repaint so
    /// suspended pumps restart immediately, not on the next
    /// slow timer tick.
    pub wake_ctx: Option<egui::Context>,
}

/// True while a widget host has polled within `within`.
pub fn widget_polled_recently(shared: &SharedWidgets, within: Duration) -> bool {
    shared
        .lock()
        .map(|g| g.last_poll.map(|t| t.elapsed() < within).unwrap_or(false))
        .unwrap_or(false)
}

pub type SharedWidgets = Arc<Mutex<WidgetShared>>;

pub fn new_shared_widgets() -> SharedWidgets {
    Arc::new(Mutex::new(WidgetShared::default()))
}

/// Build the GET /widgets body from shared state: the published
/// snapshot with each camera's latest frame (full pump resolution
/// — Stream 1 HD pumps are 960x540, never a downscaled mini
/// frame) encoded as PNG. Returns None until the UI has published
/// its first snapshot, so the caller can fall back to the UI job.
/// Stamp widget-host demand (camera pumps decode only while
/// a host polls) and wake the UI after an idle stretch so
/// suspended pumps restart immediately. Every widget route
/// — snapshot and binary frame alike — must call this, or
/// the preview would starve its own pump.
pub fn wall_now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

/// True when the gap since the last poll counts as idle by
/// either clock. Pure, so the hibernate case is testable:
/// monotonic gap tiny, wall gap hours.
pub fn widget_idle_gap(monotonic: Option<Duration>, wall_gap_ms: i64) -> bool {
    monotonic.map(|d| d >= Duration::from_secs(15)).unwrap_or(true)
        || wall_gap_ms >= 15_000
}

/// Throttled widget-route log (patched 2026-12-26): first
/// request after an idle gap, then at most one line a minute,
/// so a stale-after-resume report shows whether polls arrive.
fn log_widget_request(route: &str, status: u16, stamp: Option<i64>) {
    use std::sync::atomic::{AtomicI64, Ordering};
    static LAST: AtomicI64 = AtomicI64::new(0);
    let now = wall_now_ms();
    let last = LAST.load(Ordering::Relaxed);
    if now - last >= 60_000 {
        LAST.store(now, Ordering::Relaxed);
        crate::hap::tstat_log(&format!(
            "widget request {route} -> {status} snapshot_stamp={stamp:?} stamp_age_ms={}",
            stamp.map(|t| now - t).unwrap_or(-1)));
    }
}

fn touch_widget_demand(g: &mut WidgetShared) {
    let now_ms = wall_now_ms();
    let was_idle = widget_idle_gap(
        g.last_poll.map(|t| t.elapsed()),
        if g.last_poll_wall_ms > 0 { now_ms - g.last_poll_wall_ms } else { i64::MAX },
    );
    g.last_poll = Some(Instant::now());
    g.last_poll_wall_ms = now_ms;
    // Always poke: while hidden, eframe runs logic() (the
    // background housekeeping) only on a repaint request, and
    // a steady 2 s poll is never "idle" — gating on was_idle
    // meant hidden passes never ran at all (2026-12-26).
    let _ = was_idle;
    if let Some(ctx) = &g.wake_ctx {
        ctx.request_repaint();
    }
}

/// `include_frames=false` (GET /widgets?frames=none) omits
/// the base64 PNG per camera — new Picket builds fetch
/// frames from the binary JPEG endpoint instead and only
/// need frame_seq/frame_url here. The default (no query)
/// is byte-for-byte the old behaviour for old Picket builds.
pub fn widgets_response(shared: &SharedWidgets, include_frames: bool)
    -> Option<Value> {
    let mut body = {
        let mut g = shared.lock().ok()?;
        touch_widget_demand(&mut g);
        if g.snapshot.is_null() {
            return None;
        }
        g.snapshot.clone()
    };
    let Some(cams) = body.get_mut("cameras").and_then(|c| c.as_array_mut()) else {
        return Some(body);
    };
    for cam in cams.iter_mut() {
        let Some(id) = cam.get("id").and_then(|v| v.as_str()).map(|s| s.to_string()) else {
            continue;
        };
        // Fast path: cached encoding for the current frame.
        let (w, h, seq, cached, rgba) = {
            let g = shared.lock().ok()?;
            match g.frames.get(&id) {
                Some(f) => (
                    f.w,
                    f.h,
                    f.seq,
                    f.encoded
                        .as_ref()
                        .filter(|(s, _)| *s == f.seq)
                        .map(|(_, e)| e.clone()),
                    if f.encoded.as_ref().map(|(s, _)| *s) == Some(f.seq) {
                        None
                    } else {
                        Some(f.rgba.clone())
                    },
                ),
                None => continue,
            }
        };
        let encoded = if !include_frames { None } else { match (cached, rgba) {
            (Some(e), _) => Some(e),
            (None, Some(rgba)) => {
                let e = encode_frame_png(w, h, &rgba);
                if let (Some(enc), Ok(mut g)) = (&e, shared.lock()) {
                    if let Some(f) = g.frames.get_mut(&id) {
                        if f.seq == seq {
                            f.encoded = Some((seq, enc.clone()));
                        }
                    }
                }
                e
            }
            (None, None) => None,
        } };
        if let Some(obj) = cam.as_object_mut() {
            obj.insert("frame_png".into(), json!(encoded));
            obj.insert("frame_w".into(), json!(w));
            obj.insert("frame_h".into(), json!(h));
            obj.insert("frame_seq".into(), json!(seq));
            obj.insert("frame_url".into(), json!(format!(
                "/widgets/camera/frame?id={id}")));
        }
    }
    Some(body)
}

/// Conditional GET /widgets (patched 2026-12-25).
/// Contract for widget hosts (Picket):
///   - Every 200 response carries
///     ETag: "w<fnv1a64-hex>" and Cache-Control: no-cache.
///     The hash covers snapshot content EXCLUDING
///     generated_at_ms (which advances on every publish as
///     a confirmed-current stamp) plus each camera's frame
///     seq and the frames variant, so it changes iff the
///     meaningful body changes. A 304 therefore also means
///     "confirmed current just now" for staleness checks.
///   - Send it back verbatim as If-None-Match on the next
///     poll. Unchanged -> 304, empty body, same ETag.
///     Changed (or no/garbled header, old clients) -> 200
///     full snapshot as before.
/// Demand is stamped on 304s too — a conditional poll is
/// still a poll, camera pumps must not starve.
pub fn widgets_etag(shared: &SharedWidgets, include_frames: bool)
    -> Option<String> {
    let g = shared.lock().ok()?;
    if g.snapshot.is_null() {
        return None;
    }
    Some(widgets_etag_of(&g.snapshot,
        &g.frames.iter().map(|(id, f)| (id.as_str(), f.seq))
            .collect::<Vec<_>>(), include_frames))
}

/// Pure etag computation over snapshot + frame seqs.
pub fn widgets_etag_of(
    snapshot: &Value,
    frame_seqs: &[(&str, u64)],
    include_frames: bool,
) -> String {
    // FNV-1a 64 over the canonical snapshot string. The
    // snapshot is small (no frames); hashing it is far
    // cheaper than serializing + sending it every poll,
    // and generated_at_ms alone cannot cover frame_seq
    // changes between snapshot publishes.
    let mut hash: u64 = 0xcbf29ce484222325;
    let mut mix = |bytes: &[u8]| {
        for b in bytes {
            hash ^= *b as u64;
            hash = hash.wrapping_mul(0x100000001b3);
        }
    };
    // Hash content without the confirmed-current stamp:
    // it advances every publish and must not bust the etag.
    let mut content = snapshot.clone();
    if let Some(o) = content.as_object_mut() {
        o.remove("generated_at_ms");
    }
    mix(content.to_string().as_bytes());
    mix(if include_frames { b"|frames" } else { b"|none" });
    let mut seqs: Vec<(&str, u64)> = frame_seqs.to_vec();
    seqs.sort();
    for (id, seq) in seqs {
        mix(b"|");
        mix(id.as_bytes());
        mix(b"=");
        mix(seq.to_string().as_bytes());
    }
    format!("\"w{hash:016x}\"")
}

/// True when an If-None-Match header value matches the
/// current etag (weak prefix and quoting tolerated). Pure.
pub fn etag_matches(if_none_match: Option<&str>, etag: &str) -> bool {
    let Some(v) = if_none_match else { return false };
    let v = v.trim().trim_start_matches("W/").trim();
    v == etag || v == "*"
}

fn encode_frame_jpeg(w: usize, h: usize, rgba: &[u8]) -> Option<Vec<u8>> {
    if w == 0 || h == 0 || w > u16::MAX as usize
        || h > u16::MAX as usize || rgba.len() < w * h * 4 {
        return None;
    }
    let mut out = Vec::new();
    // Quality 80: preview-grade, roughly a tenth of the PNG.
    jpeg_encoder::Encoder::new(&mut out, 80)
        .encode(&rgba[..w * h * 4], w as u16, h as u16,
                jpeg_encoder::ColorType::Rgba)
        .ok()?;
    Some(out)
}

/// Binary camera frame for widget hosts (patched
/// 2026-12-24). Protocol, loopback + Windows only like
/// /widgets:
///   GET /widgets/camera/frame?id=<camera id>&seq=<last seq>
///   - 200 image/jpeg, body is the raw JPEG; headers
///     X-Frame-Seq / X-Frame-W / X-Frame-H and
///     ETag: "<seq>".
///   - 304, empty body, when `seq` (or If-None-Match)
///     already equals the current frame seq — the poll
///     that used to download a whole base64 PNG to learn
///     "unchanged" now costs a header round-trip.
///   - 404 JSON when the camera has no frame yet (or the
///     id is unknown); clients fall back to frame_png in
///     GET /widgets, which old Homestead builds still send
///     and this build still sends by default.
pub fn camera_frame_response(shared: &SharedWidgets, id: &str,
                             since_seq: Option<u64>) -> HttpReply {
    let (w, h, seq, cached, rgba) = {
        let Ok(mut g) = shared.lock() else {
            return err_reply(503, "widget state unavailable");
        };
        touch_widget_demand(&mut g);
        match g.frames.get(id) {
            Some(f) => (
                f.w, f.h, f.seq,
                f.jpeg.as_ref().filter(|(s, _)| *s == f.seq)
                    .map(|(_, j)| j.clone()),
                if f.jpeg.as_ref().map(|(s, _)| *s) == Some(f.seq) {
                    None
                } else {
                    Some(f.rgba.clone())
                },
            ),
            None => return err_reply(404, "no frame for that camera yet"),
        }
    };
    let headers = vec![
        ("ETag".to_string(), format!("\"{seq}\"")),
        ("X-Frame-Seq".to_string(), seq.to_string()),
        ("X-Frame-W".to_string(), w.to_string()),
        ("X-Frame-H".to_string(), h.to_string()),
        ("Cache-Control".to_string(), "no-cache".to_string()),
    ];
    if since_seq == Some(seq) {
        log_widget_request("GET /widgets/camera/frame", 304, None);
                return HttpReply { status: 304, body: Vec::new(),
                           content_type: "image/jpeg", headers };
    }
    let jpeg = match (cached, rgba) {
        (Some(j), _) => Some(j),
        (None, Some(rgba)) => {
            let enc = encode_frame_jpeg(w, h, &rgba).map(Arc::new);
            if let (Some(j), Ok(mut g)) = (&enc, shared.lock()) {
                if let Some(f) = g.frames.get_mut(id) {
                    if f.seq == seq { f.jpeg = Some((seq, j.clone())); }
                }
            }
            enc
        }
        (None, None) => None,
    };
    match jpeg {
        Some(j) => HttpReply { status: 200, body: (*j).clone(),
                               content_type: "image/jpeg", headers },
        None => err_reply(503, "frame encode failed"),
    }
}

/// Query-string lookup with percent-decoding (camera ids
/// are simple, but never trust the wire).
pub fn query_param<'a>(path: &'a str, key: &str) -> Option<String> {
    let query = path.split_once('?')?.1;
    for pair in query.split('&') {
        let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
        if k == key {
            let bytes = v.as_bytes();
            let mut out: Vec<u8> = Vec::with_capacity(bytes.len());
            let mut i = 0;
            while i < bytes.len() {
                match bytes[i] {
                    b'%' if i + 2 < bytes.len() => {
                        let hex = std::str::from_utf8(&bytes[i+1..i+3]).ok()?;
                        out.push(u8::from_str_radix(hex, 16).ok()?);
                        i += 3;
                    }
                    b'+' => { out.push(b' '); i += 1; }
                    b => { out.push(b); i += 1; }
                }
            }
            return String::from_utf8(out).ok();
        }
    }
    None
}

fn encode_frame_png(w: usize, h: usize, rgba: &[u8]) -> Option<String> {
    if w == 0 || h == 0 || rgba.len() < w * h * 4 {
        return None;
    }
    let mut png_bytes = Vec::new();
    {
        let mut enc = png::Encoder::new(&mut png_bytes, w as u32, h as u32);
        enc.set_color(png::ColorType::Rgba);
        enc.set_depth(png::BitDepth::Eight);
        enc.set_compression(png::Compression::Fast);
        let mut wr = enc.write_header().ok()?;
        wr.write_image_data(&rgba[..w * h * 4]).ok()?;
    }
    use base64::Engine as _;
    Some(base64::engine::general_purpose::STANDARD.encode(png_bytes))
}

/// A validated set request. Temperatures are Fahrenheit here (the UI
/// boundary); main.rs converts to Celsius for hap::ThermostatChanges,
/// exactly like the desktop tile does.
#[derive(Clone, Debug, Default)]
pub struct SetRequest {
    pub mode: Option<u8>,
    pub target_f: Option<f64>,
    pub heat_to_f: Option<f64>,
    pub cool_to_f: Option<f64>,
    pub fan_on: Option<bool>,
}

/// One thermostat operation for the UI thread. NOTE: no Debug impl
/// on purpose — PairFinish carries the setup code, and it must never
/// be printable by a debug log. PairSave carries only the derived
/// pairing (no code ever reaches it: the bridge hands the UI thread
/// the finished pairing, never the pin).
pub enum BridgeRequest {
    /// Widget snapshot for desktop widget hosts (Picket): cached
    /// weather/car/thermostat/camera/device state, no credentials,
    /// no lighting/plugs/scenes.
    Widgets,
    /// Camera frame-rate / quality change from a widget host
    /// (Picket): applied to the camera record itself, so the
    /// desktop tile and the widget always show the same setting.
    CameraSet {
        id: String,
        fps_mode: Option<String>,
        template: Option<String>,
    },
    Status,
    Discover,
    /// A pairing finished on the bridge's own threads, for the UI
    /// thread to persist in config like a desktop pairing success.
    PairSave {
        pairing: crate::hap::ThermostatPairing,
    },
    Set(SetRequest),
    Forget,
}

/// Open pair-setup sessions for the web edition, keyed by fresh
/// random ids. Lives only in memory on the bridge threads: a session
/// holds a live socket to the thermostat, so it can never cross to
/// the UI thread or survive a restart. Finish and cancel remove the
/// entry; at most one session exists at a time (a second begin gets
/// 409), so two pages cannot interleave pair-setup on one unit.
pub struct PairSessions {
    inner: Mutex<HashMap<String, PendingPairSetup>>,
}

impl PairSessions {
    pub fn new() -> Self {
        PairSessions {
            inner: Mutex::new(HashMap::new()),
        }
    }

    pub fn is_empty(&self) -> bool {
        self.inner.lock().map(|m| m.is_empty()).unwrap_or(false)
    }

    /// Store a session if none is open; None means one already is
    /// (the caller answers 409). The check and the insert share one
    /// lock, so two simultaneous begins cannot both succeed.
    pub fn insert_if_empty(&self, pending: PendingPairSetup) -> Option<String> {
        let mut map = self.inner.lock().ok()?;
        if !map.is_empty() {
            return None;
        }
        let mut id = fresh_pending_id();
        while map.contains_key(&id) {
            id = fresh_pending_id();
        }
        map.insert(id.clone(), pending);
        Some(id)
    }

    /// Remove and return a session, if it exists. Dropping the
    /// returned value closes its socket (cancel = take + drop).
    pub fn take(&self, pending_id: &str) -> Option<PendingPairSetup> {
        self.inner.lock().ok()?.remove(pending_id)
    }
}

fn fresh_pending_id() -> String {
    let bytes: [u8; 16] = rand::random();
    bytes.iter().map(|b| format!("{:02x}", b)).collect()
}

/// A request plus the channel its answer goes back on.
pub struct BridgeJob {
    pub request: BridgeRequest,
    pub reply: Sender<BridgeResponse>,
}

// ---------------------------------------------------------------------------
// JSON shapes shared with the web edition.
// ---------------------------------------------------------------------------

/// Thermostat state in UI units (Fahrenheit, mode names), mirroring
/// the desktop tile's display: current mode + indoor temp, target
/// mode + setpoint(s), humidity and fan only when the accessory
/// exposes them (null otherwise).
pub fn state_to_json(st: &ThermostatState) -> Value {
    // Round to 1 decimal so float noise (e.g. 73.4000000001) never
    // reaches the page; the page rounds again for display.
    let f1 = |c: f64| (crate::hap::c_to_f(c) * 10.0).round() / 10.0;
    json!({
        "name": st.name,
        "current_mode": crate::hap::mode_name(st.current_mode),
        "mode": crate::hap::mode_name(st.target_mode),
        "temp_f": f1(st.current_temp_c),
        "target_f": f1(st.target_temp_c),
        "heat_to_f": st.heat_to_c.map(f1),
        "cool_to_f": st.cool_to_c.map(f1),
        "humidity": st.humidity,
        "fan_on": st.fan_on,
    })
}

/// Discovery list for the pairing picker. `paired` is the inverse of
/// the mDNS unpaired flag: true means the device already has a
/// controller pairing (possibly another controller's).
pub fn devices_to_json(devs: &[DiscoveredDevice]) -> Value {
    json!({
        "devices": devs
            .iter()
            .map(|d| json!({
                "id": d.id,
                "name": d.name,
                "model": d.model,
                "paired": !d.unpaired,
            }))
            .collect::<Vec<_>>(),
    })
}

// ---------------------------------------------------------------------------
// HTTP layer: pure request -> reply given a backend. This is the
// unit-testable seam: tests drive it with a stub backend, no socket.
// ---------------------------------------------------------------------------

/// One HTTP reply: status + raw body bytes (JSON text, or a
/// binary JPEG for the frame endpoint; empty for 204/304).
/// CORS headers are added by the socket writer, not here.
pub struct HttpReply {
    pub status: u16,
    pub body: Vec<u8>,
    pub content_type: &'static str,
    pub headers: Vec<(String, String)>,
}

impl HttpReply {
    pub fn json(status: u16, body: String) -> Self {
        HttpReply { status, body: body.into_bytes(),
                    content_type: "application/json",
                    headers: Vec::new() }
    }
    pub fn body_text(&self) -> String {
        String::from_utf8_lossy(&self.body).into_owned()
    }
}

fn err_reply(status: u16, msg: &str) -> HttpReply {
    HttpReply::json(status,
        serde_json::to_string(&json!({ "error": msg }))
            .unwrap_or_else(|_| "{\"error\":\"internal error\"}".to_string()))
}

fn backend_reply(resp: BridgeResponse) -> HttpReply {
    HttpReply::json(resp.status,
        serde_json::to_string(&resp.body)
            .unwrap_or_else(|_| "{\"error\":\"internal error\"}".to_string()))
}

/// CORS headers every response carries, including the Private-Network
/// header browsers require for public-page-to-localhost fetches.
fn cors_header_block() -> String {
    [
        "Access-Control-Allow-Origin: *",
        "Access-Control-Allow-Methods: GET, POST, OPTIONS",
        "Access-Control-Allow-Headers: Content-Type, If-None-Match",
        "Access-Control-Allow-Private-Network: true",
    ]
    .join("\r\n")
}

fn reason_phrase(status: u16) -> &'static str {
    match status {
        200 => "OK",
        204 => "No Content",
        304 => "Not Modified",
        400 => "Bad Request",
        403 => "Forbidden",
        404 => "Not Found",
        405 => "Method Not Allowed",
        409 => "Conflict",
        413 => "Content Too Large",
        502 => "Bad Gateway",
        503 => "Service Unavailable",
        504 => "Gateway Timeout",
        _ => "Unknown",
    }
}

fn parse_begin_body(body: &[u8]) -> Result<String, &'static str> {
    let v: Value = serde_json::from_slice(body).map_err(|_| "malformed JSON body")?;
    v.get("device_id")
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
        .map(|s| s.to_string())
        .ok_or("pair/begin needs a device_id string")
}

fn parse_finish_body(body: &[u8]) -> Result<(String, String), &'static str> {
    let v: Value = serde_json::from_slice(body).map_err(|_| "malformed JSON body")?;
    let pending_id = v
        .get("pending_id")
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
        .ok_or("pair/finish needs a pending_id string")?;
    let pin = v
        .get("pin")
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
        .ok_or("pair/finish needs a pin string")?;
    Ok((pending_id.to_string(), pin.to_string()))
}

fn parse_cancel_body(body: &[u8]) -> Result<String, &'static str> {
    let v: Value = serde_json::from_slice(body).map_err(|_| "malformed JSON body")?;
    v.get("pending_id")
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
        .map(|s| s.to_string())
        .ok_or("pair/cancel needs a pending_id string")
}

/// Resolve a device id to a live address (fresh discovery: the
/// page's device list carries no addresses, and the accessory must
/// be advertising right now for pairing to work at all), open the
/// pair-setup session, and store it. Returns the pending id.
fn begin_session(sessions: &PairSessions, device_id: &str) -> Result<String, (u16, String)> {
    let devs = crate::hap::discover(Duration::from_secs(8))
        .map_err(|e| (502, format!("discovery failed: {e}")))?;
    let dev = devs
        .iter()
        .find(|d| d.id == device_id)
        .ok_or_else(|| {
            (
                404,
                "device not found — press Discover again, then pair".to_string(),
            )
        })?;
    let pending = crate::hap::begin_pair_setup(dev)
        .map_err(|e| (502, format!("could not start pairing: {e}")))?;
    sessions.insert_if_empty(pending).ok_or((
        409,
        "a pairing is already in progress — finish or cancel it first".to_string(),
    ))
}

fn opt_temp(obj: &Map<String, Value>, key: &str) -> Result<Option<f64>, &'static str> {
    match obj.get(key) {
        None => Ok(None),
        Some(v) => v
            .as_f64()
            .map(Some)
            .ok_or("temperature fields must be numbers"),
    }
}

fn parse_set_body(body: &[u8]) -> Result<BridgeRequest, &'static str> {
    let v: Value = serde_json::from_slice(body).map_err(|_| "malformed JSON body")?;
    let obj = v.as_object().ok_or("set body must be a JSON object")?;
    let mut req = SetRequest::default();
    if let Some(m) = obj.get("mode") {
        let lower = m
            .as_str()
            .ok_or("mode must be a string")?
            .to_ascii_lowercase();
        req.mode = Some(match lower.as_str() {
            "off" => 0,
            "heat" => 1,
            "cool" => 2,
            "auto" => 3,
            _ => return Err("unknown mode (use off, heat, cool, or auto)"),
        });
    }
    if let Some(f) = obj.get("fan") {
        let lower = f
            .as_str()
            .ok_or("fan must be a string")?
            .to_ascii_lowercase();
        req.fan_on = Some(match lower.as_str() {
            "on" => true,
            "auto" => false,
            _ => return Err("unknown fan value (use on or auto)"),
        });
    }
    req.target_f = opt_temp(obj, "target_f")?;
    req.heat_to_f = opt_temp(obj, "heat_to_f")?;
    req.cool_to_f = opt_temp(obj, "cool_to_f")?;
    if req.mode.is_none()
        && req.target_f.is_none()
        && req.heat_to_f.is_none()
        && req.cool_to_f.is_none()
        && req.fan_on.is_none()
    {
        return Err("nothing to set");
    }
    Ok(BridgeRequest::Set(req))
}

fn parse_camera_set_body(body: &[u8]) -> Result<BridgeRequest, &'static str> {
    let v: Value = serde_json::from_slice(body).map_err(|_| "malformed JSON body")?;
    let obj = v.as_object().ok_or("camera body must be a JSON object")?;
    let id = obj.get("id").and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
        .ok_or("camera set needs an id string")?.to_string();
    let fps_mode = match obj.get("fps_mode") {
        None => None,
        Some(m) => match m.as_str() {
            Some("low") => Some("low".to_string()),
            Some("native") => Some("native".to_string()),
            _ => return Err("fps_mode must be low or native"),
        },
    };
    let template = match obj.get("template") {
        None => None,
        Some(m) => match m.as_str() {
            Some("tapo1") => Some("tapo1".to_string()),
            Some("tapo2") => Some("tapo2".to_string()),
            _ => return Err("template must be tapo1 or tapo2"),
        },
    };
    if fps_mode.is_none() && template.is_none() {
        return Err("nothing to set");
    }
    Ok(BridgeRequest::CameraSet { id, fps_mode, template })
}

/// Route one request. Never panics on hostile input: every parse
/// failure becomes a 400, every unknown path a 404. Bodies are never
/// echoed back (a finish body contains the setup code). Pairing runs
/// on the bridge's own threads through `sessions`; only the finished
/// pairing crosses to the UI thread (PairSave), via `backend`.
pub fn handle_http(
    method: &str,
    raw_path: &str,
    body: &[u8],
    backend: &dyn Fn(BridgeRequest) -> BridgeResponse,
    sessions: &PairSessions,
) -> HttpReply {
    // Browsers preflight cross-origin POSTs (and private-network
    // fetches) with OPTIONS; answer it before any routing.
    if method == "OPTIONS" {
        return HttpReply::json(204, String::new());
    }
    let path = raw_path.split('?').next().unwrap_or(raw_path);
    match (method, path) {
        // Widget snapshot is Windows-only (Picket desktop widgets).
        ("GET", "/widgets") if cfg!(windows) =>
            backend_reply(backend(BridgeRequest::Widgets)),
        ("POST", "/widgets/camera") if cfg!(windows) =>
            match parse_camera_set_body(body) {
                Ok(req) => backend_reply(backend(req)),
                Err(m) => err_reply(400, m),
            },
        ("GET", "/thermostat/status") => backend_reply(backend(BridgeRequest::Status)),
        ("GET", "/thermostat/discover") => backend_reply(backend(BridgeRequest::Discover)),
        ("POST", "/thermostat/pair/begin") => match parse_begin_body(body) {
            Err(m) => err_reply(400, m),
            Ok(device_id) => {
                if !sessions.is_empty() {
                    err_reply(
                        409,
                        "a pairing is already in progress — finish or cancel it first",
                    )
                } else {
                    match begin_session(sessions, &device_id) {
                        Ok(pending_id) => HttpReply::json(200,
                            json!({ "pending_id": pending_id }).to_string()),
                        Err((status, msg)) => err_reply(status, &msg),
                    }
                }
            }
        },
        ("POST", "/thermostat/pair/finish") => match parse_finish_body(body) {
            Err(m) => err_reply(400, m),
            Ok((pending_id, pin)) => {
                // A malformed code must not consume the session:
                // the user can retype without starting over.
                if crate::hap::normalize_setup_code(&pin).is_err() {
                    err_reply(400, "pin must be 8 digits (e.g. 123-45-678)")
                } else {
                    match sessions.take(&pending_id) {
                        None => err_reply(
                            404,
                            "no such pairing session — press Start pairing first",
                        ),
                        Some(pending) => {
                            match crate::hap::finish_pair_setup(pending, &pin) {
                                Ok(pairing) => {
                                    backend_reply(backend(BridgeRequest::PairSave { pairing }))
                                }
                                Err(e) => {
                                    // The session is spent either
                                    // way (the SRP state is gone
                                    // after a failed M3), so the
                                    // error tells the page to start
                                    // over with a fresh code.
                                    err_reply(502, &format!("pairing failed: {e}"))
                                }
                            }
                        }
                    }
                }
            }
        },
        ("POST", "/thermostat/pair/cancel") => match parse_cancel_body(body) {
            Err(m) => err_reply(400, m),
            Ok(pending_id) => match sessions.take(&pending_id) {
                // Dropping the taken session closes its socket.
                Some(_) => HttpReply::json(200,
                    json!({ "ok": true }).to_string()),
                None => err_reply(404, "no such pairing session"),
            },
        },
        ("POST", "/thermostat/set") => match parse_set_body(body) {
            Ok(req) => backend_reply(backend(req)),
            Err(m) => err_reply(400, m),
        },
        ("POST", "/thermostat/forget") => backend_reply(backend(BridgeRequest::Forget)),
        // Diagnostics log (v1.6.4): read straight from hap's ring
        // buffer — no UI-thread round trip, no backend job. The
        // buffer holds outcomes/temperatures/modes/ids/statuses
        // only, never codes, keys, or credentials (see hap).
        ("GET", "/thermostat/log") => HttpReply::json(200,
            json!({ "log": crate::hap::tstat_log_text() }).to_string()),
        _ => {
            let known = matches!(
                path,
                "/widgets"
                    | "/widgets/camera"
                    | "/widgets/camera/frame"
                    | "/thermostat/status"
                    | "/thermostat/discover"
                    | "/thermostat/pair/begin"
                    | "/thermostat/pair/finish"
                    | "/thermostat/pair/cancel"
                    | "/thermostat/set"
                    | "/thermostat/forget"
                    | "/thermostat/log"
            );
            if known {
                err_reply(405, "method not allowed")
            } else {
                err_reply(404, "not found")
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Socket layer: loopback listener, one thread per connection.
// ---------------------------------------------------------------------------

/// The loopback gate, applied to every accepted connection even
/// though a 127.0.0.1 listener only ever sees loopback peers: a
/// future bind change must not silently widen this.
pub fn is_loopback_peer(addr: &SocketAddr) -> bool {
    addr.ip().is_loopback()
}

/// Start the bridge thread. Never blocks the caller; a bind failure
/// (port already in use) only disables web-edition control — the
/// desktop tile keeps working — and is reported on stderr.
/// Pairing sessions live in the map created here, shared by every
/// connection thread (see PairSessions).
pub fn start_bridge(tx: Sender<BridgeJob>, widgets: SharedWidgets) {
    let sessions = Arc::new(PairSessions::new());
    let spawn = thread::Builder::new()
        .name("tstat-bridge".to_string())
        .spawn(move || serve(tx, sessions, widgets));
    if let Err(e) = spawn {
        eprintln!("thermostat bridge: could not start thread: {e}");
    }
}

fn serve(tx: Sender<BridgeJob>, sessions: Arc<PairSessions>, widgets: SharedWidgets) {
    let listener = match TcpListener::bind((BRIDGE_BIND_ADDR, BRIDGE_PORT)) {
        Ok(l) => l,
        Err(e) => {
            eprintln!(
                "thermostat bridge: could not listen on {BRIDGE_BIND_ADDR}:{BRIDGE_PORT}: {e} \
                 (web-edition thermostat control unavailable; the desktop tile still works)"
            );
            return;
        }
    };
    for stream in listener.incoming() {
        match stream {
            Ok(s) => {
                let tx = tx.clone();
                let sessions = sessions.clone();
                let widgets = widgets.clone();
                thread::spawn(move || handle_connection(s, tx, sessions, widgets));
            }
            Err(_) => continue,
        }
    }
}

fn handle_connection(stream: TcpStream, tx: Sender<BridgeJob>, sessions: Arc<PairSessions>, widgets: SharedWidgets) {
    let mut stream = stream;
    let reply = process_connection(&mut stream, &tx, &sessions, &widgets);
    let _ = write_response(&mut stream, &reply);
    let _ = stream.shutdown(Shutdown::Both);
}

fn process_connection(
    stream: &mut TcpStream,
    tx: &Sender<BridgeJob>,
    sessions: &PairSessions,
    widgets: &SharedWidgets,
) -> HttpReply {
    match stream.peer_addr() {
        Ok(a) if is_loopback_peer(&a) => {}
        _ => {
            return HttpReply::json(403,
                "{\"error\":\"forbidden: loopback only\"}".to_string());
        }
    }
    let _ = stream.set_read_timeout(Some(Duration::from_secs(30)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(30)));
    let (method, path, body, if_none_match) = match read_request(stream) {
        Ok(t) => t,
        Err(m) => return err_reply(400, m),
    };
    let backend = |req: BridgeRequest| -> BridgeResponse {
        let (reply_tx, reply_rx) = channel::<BridgeResponse>();
        let sent = tx.send(BridgeJob {
            request: req,
            reply: reply_tx,
        });
        if sent.is_err() {
            return BridgeResponse {
                status: 503,
                body: json!({ "error": "desktop app is shutting down" }),
            };
        }
        match reply_rx.recv_timeout(REPLY_TIMEOUT) {
            Ok(r) => r,
            Err(_) => BridgeResponse {
                status: 504,
                body: json!({ "error": "the desktop app did not answer in time — try again" }),
            },
        }
    };
    // Widget snapshot: answered here from shared state, never via
    // the UI thread — a minimized window's repaint throttle must
    // not cap the widget camera frame rate (see WidgetShared).
    if cfg!(windows) && method == "GET"
        && path.split('?').next() == Some("/widgets/camera/frame") {
        let Some(id) = query_param(&path, "id")
            .filter(|s| !s.trim().is_empty()) else {
            return err_reply(400, "frame needs an id query parameter");
        };
        // seq query param wins; If-None-Match: "<seq>" is the
        // standard spelling of the same thing.
        let since = query_param(&path, "seq")
            .and_then(|s| s.parse::<u64>().ok())
            .or_else(|| if_none_match.as_deref()
                .map(|v| v.trim().trim_start_matches("W/")
                    .trim_matches('"').to_string())
                .and_then(|s| s.parse::<u64>().ok()));
        return camera_frame_response(widgets, &id, since);
    }
    // Explicit refresh demand from a widget host (patched
    // 2026-12-25): Picket sends this on resume and whenever
    // its staleness check sees old data, so the full app
    // republishes and restarts camera pumps without the
    // user opening it. Answered here: stamp demand, wake
    // the UI, report the snapshot stamp we hold.
    if cfg!(windows) && method == "POST"
        && path.split('?').next() == Some("/widgets/refresh") {
        let stamp = {
            let mut g = match widgets.lock() {
                Ok(g) => g,
                Err(_) => return err_reply(500, "widget state unavailable"),
            };
            touch_widget_demand(&mut g);
            if let Some(ctx) = &g.wake_ctx {
                ctx.request_repaint();
            }
            g.snapshot.get("generated_at_ms").cloned()
                .unwrap_or(Value::Null)
        };
        log_widget_request("POST /widgets/refresh", 200, stamp.as_i64());
        return HttpReply::json(200, json!({
            "ok": true, "generated_at_ms": stamp,
        }).to_string());
    }
    if cfg!(windows) && method == "GET" && path.split('?').next() == Some("/widgets") {
        let include_frames =
            query_param(&path, "frames").as_deref() != Some("none");
        if let Some(etag) = widgets_etag(widgets, include_frames) {
            let headers = vec![
                ("ETag".to_string(), etag.clone()),
                ("Cache-Control".to_string(), "no-cache".to_string()),
            ];
            if etag_matches(if_none_match.as_deref(), &etag) {
                // Still stamp demand: conditional polls keep
                // camera pumps alive exactly like full ones.
                let stamp = if let Ok(mut g) = widgets.lock() {
                    touch_widget_demand(&mut g);
                    g.snapshot.get("generated_at_ms")
                        .and_then(|v| v.as_i64())
                } else { None };
                log_widget_request("GET /widgets", 304, stamp);
                return HttpReply { status: 304, body: Vec::new(),
                    content_type: "application/json", headers };
            }
            if let Some(body) = widgets_response(widgets, include_frames) {
                log_widget_request("GET /widgets", 200, body.get("generated_at_ms").and_then(|v| v.as_i64()));
                let mut reply = HttpReply::json(200, body.to_string());
                reply.headers = headers;
                return reply;
            }
        }
    }
    handle_http(&method, &path, &body, &backend, sessions)
}

fn read_request(stream: &mut TcpStream)
    -> Result<(String, String, Vec<u8>, Option<String>), &'static str> {
    let mut buf: Vec<u8> = Vec::new();
    let mut chunk = [0u8; 4096];
    let header_end = loop {
        if buf.len() > MAX_HEADER_BYTES {
            return Err("request headers too large");
        }
        match buf.windows(4).position(|w| w == b"\r\n\r\n") {
            Some(p) => break p + 4,
            None => match stream.read(&mut chunk) {
                Ok(0) => return Err("connection closed before request"),
                Ok(n) => buf.extend_from_slice(&chunk[..n]),
                Err(_) => return Err("could not read request"),
            },
        }
    };
    let head = String::from_utf8_lossy(&buf[..header_end]).into_owned();
    let mut lines = head.lines();
    let request_line = lines.next().ok_or("empty request")?;
    let mut parts = request_line.split_whitespace();
    let method = parts.next().ok_or("missing method")?.to_string();
    let path = parts.next().ok_or("missing path")?.to_string();
    let mut content_length = 0usize;
    let mut if_none_match: Option<String> = None;
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            if k.trim().eq_ignore_ascii_case("if-none-match") {
                if_none_match = Some(v.trim().to_string());
            }
            if k.trim().eq_ignore_ascii_case("content-length") {
                content_length = v
                    .trim()
                    .parse::<usize>()
                    .map_err(|_| "bad Content-Length")?;
                if content_length > MAX_BODY_BYTES {
                    return Err("request body too large");
                }
            }
        }
    }
    let mut body = buf[header_end..].to_vec();
    while body.len() < content_length {
        if body.len() > MAX_BODY_BYTES {
            return Err("request body too large");
        }
        match stream.read(&mut chunk) {
            Ok(0) => return Err("connection closed mid-body"),
            Ok(n) => body.extend_from_slice(&chunk[..n]),
            Err(_) => return Err("could not read request"),
        }
    }
    body.truncate(content_length);
    Ok((method, path, body, if_none_match))
}

fn write_response(stream: &mut TcpStream, reply: &HttpReply) -> std::io::Result<()> {
    let mut head = format!(
        "HTTP/1.1 {} {}\r\nContent-Type: {}\r\nContent-Length: {}\r\n{}\r\n",
        reply.status,
        reason_phrase(reply.status),
        reply.content_type,
        reply.body.len(),
        cors_header_block()
    );
    for (k, v) in &reply.headers {
        head.push_str(&format!("{k}: {v}\r\n"));
    }
    head.push_str("Connection: close\r\n\r\n");
    stream.write_all(head.as_bytes())?;
    stream.write_all(&reply.body)
}

// ---------------------------------------------------------------------------
// Unit tests (no hardware, no thermostat needed). The HTTP layer is
// driven through handle_http with stub backends; the socket layer
// gets one live loopback round-trip for CORS + 400 behaviour.
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Read as _;
    use std::net::TcpListener;

    fn stub(status: u16, body: Value) -> impl Fn(BridgeRequest) -> BridgeResponse {
        move |_| BridgeResponse {
            status,
            body: body.clone(),
        }
    }

    #[test]
    fn widget_idle_gap_sees_hibernate_by_wall_clock() {
        // Hibernate: monotonic clock paused (2 s gap) while
        // wall time jumped ~15 h. Old code read not-idle and
        // never woke the UI; the widget showed last night.
        assert!(widget_idle_gap(
            Some(Duration::from_secs(2)), 15 * 3600 * 1000));
        assert!(widget_idle_gap(None, 0));
        assert!(widget_idle_gap(
            Some(Duration::from_secs(20)), 20_000));
        assert!(!widget_idle_gap(
            Some(Duration::from_secs(2)), 2_000));
    }

    #[test]
    fn widgets_etag_conditional_logic() {
        let snap = json!({"app":"Homestead",
            "generated_at_ms": 1234, "cameras":[]});
        let a = widgets_etag_of(&snap, &[("c1", 7)], false);
        // Stable for identical content, quoted w<hash>.
        assert_eq!(a, widgets_etag_of(&snap, &[("c1", 7)], false));
        assert!(a.starts_with("\"w") && a.ends_with("\""));
        // Stamp-only change (confirmed-current advance)
        // must NOT bust the etag, or 304s never happen.
        let snap_restamped = json!({"app":"Homestead",
            "generated_at_ms": 9999, "cameras":[]});
        assert_eq!(a, widgets_etag_of(
            &snap_restamped, &[("c1", 7)], false));
        // Frame seq, content, and variant each change it.
        assert_ne!(a, widgets_etag_of(&snap, &[("c1", 8)], false));
        assert_ne!(a, widgets_etag_of(&snap, &[("c1", 7)], true));
        let snap2 = json!({"app":"Homestead",
            "generated_at_ms": 1234, "cameras":[], "x": 1});
        assert_ne!(a, widgets_etag_of(&snap2, &[("c1", 7)], false));
        // Matching: exact, weak, star; old client (no
        // header) and garbage never match -> full 200.
        assert!(etag_matches(Some(&a), &a));
        assert!(etag_matches(Some(&format!("W/{a}")), &a));
        assert!(etag_matches(Some("*"), &a));
        assert!(!etag_matches(None, &a));
        assert!(!etag_matches(Some("\"wdeadbeef-1\""), &a));
        assert!(!etag_matches(Some("garbage"), &a));
        // Shared-state etag is None before first publish.
        let shared = new_shared_widgets();
        assert!(widgets_etag(&shared, false).is_none());
        shared.lock().unwrap().snapshot = snap.clone();
        assert_eq!(widgets_etag(&shared, false),
            Some(widgets_etag_of(&snap, &[], false)));
    }

    #[test]
    fn widgets_response_serves_full_res_frame_from_shared() {
        // Minimized-window regression: /widgets is built from
        // shared state (no UI thread), at full pump resolution.
        let shared = new_shared_widgets();
        assert!(widgets_response(&shared, true).is_none());
        {
            let mut g = shared.lock().unwrap();
            g.snapshot = json!({"app":"Homestead","cameras":[
                {"id":"c1","name":"Parking Lot","fps_mode":"native",
                 "template":"tapo1","frame_png":null}]});
            g.frames.insert(
                "c1".to_string(),
                WidgetFrame {
                    w: 960,
                    h: 540,
                    rgba: vec![128; 960 * 540 * 4],
                    seq: 7, arrived_wall_ms: 0,
                    encoded: None,
                    jpeg: None,
                },
            );
        }
        let body = widgets_response(&shared, true).unwrap();
        let cam = &body["cameras"][0];
        assert_eq!(cam["frame_w"], 960);
        assert_eq!(cam["frame_h"], 540);
        assert_eq!(cam["frame_seq"], 7);
        assert!(cam["frame_png"].as_str().unwrap().len() > 100);
        // Second poll reuses the cached encoding.
        let body2 = widgets_response(&shared, true).unwrap();
        assert_eq!(body2["cameras"][0]["frame_png"], cam["frame_png"]);
    }

    #[test]
    fn bind_address_is_loopback_only() {
        // The "refused non-loopback bind" check at the level a test
        // can prove: the server binds this address and no other.
        let ip: std::net::IpAddr = BRIDGE_BIND_ADDR.parse().unwrap();
        assert!(ip.is_loopback());
        assert_eq!(BRIDGE_PORT, 18780);
    }

    #[test]
    fn loopback_peer_predicate() {
        assert!(is_loopback_peer(&"127.0.0.1:1".parse().unwrap()));
        assert!(is_loopback_peer(&"[::1]:1".parse().unwrap()));
        assert!(!is_loopback_peer(&"192.168.1.5:1".parse().unwrap()));
        assert!(!is_loopback_peer(&"8.8.8.8:1".parse().unwrap()));
    }

    #[test]
    fn unpaired_status_passes_through() {
        let r = handle_http(
            "GET",
            "/thermostat/status",
            b"",
            &stub(200, json!({ "paired": false })),
            &PairSessions::new(),
        );
        assert_eq!(r.status, 200);
        assert_eq!(r.body_text(), "{\"paired\":false}");
    }

    #[test]
    fn thermostat_log_route_serves_ring_buffer() {
        // v1.6.4: the log endpoint needs no backend job — it reads
        // hap's buffer directly, and a wrong method is 405 (the
        // path is known), not 404.
        crate::hap::tstat_log_clear();
        crate::hap::tstat_log("Fetch ok: Cool indoor 77°F setpoint 77°F (0.8s)");
        let r = handle_http(
            "GET",
            "/thermostat/log",
            b"",
            &stub(200, json!({})),
            &PairSessions::new(),
        );
        assert_eq!(r.status, 200);
        assert!(r.body_text().contains("Fetch ok: Cool"));
        let r = handle_http(
            "POST",
            "/thermostat/log",
            b"",
            &stub(200, json!({})),
            &PairSessions::new(),
        );
        assert_eq!(r.status, 405);
    }

    #[test]
    fn camera_set_body_validates() {
        match parse_camera_set_body(br#"{"id":"c1","fps_mode":"native","template":"tapo2"}"#) {
            Ok(BridgeRequest::CameraSet { id, fps_mode, template }) => {
                assert_eq!(id, "c1");
                assert_eq!(fps_mode.as_deref(), Some("native"));
                assert_eq!(template.as_deref(), Some("tapo2"));
            }
            _ => panic!("expected CameraSet"),
        }
        assert!(parse_camera_set_body(br#"{"fps_mode":"low"}"#).is_err());
        assert!(parse_camera_set_body(br#"{"id":"c1"}"#).is_err());
        assert!(parse_camera_set_body(br#"{"id":"c1","fps_mode":"fast"}"#).is_err());
        assert!(parse_camera_set_body(br#"{"id":"c1","template":"custom"}"#).is_err());
    }

    #[test]
    fn options_answers_204_and_cors_covers_private_network() {
        let r = handle_http(
            "OPTIONS",
            "/thermostat/status",
            b"",
            &stub(200, json!({})),
            &PairSessions::new(),
        );
        assert_eq!(r.status, 204);
        assert_eq!(r.body_text(), "");
        let cors = cors_header_block();
        assert!(cors.contains("Access-Control-Allow-Origin: *"));
        assert!(cors.contains("Access-Control-Allow-Headers: Content-Type, If-None-Match"));
        assert!(cors.contains("Access-Control-Allow-Private-Network: true"));
    }

    #[test]
    fn malformed_json_is_400_never_panic() {
        let sessions = PairSessions::new();
        // Begin: garbage, non-object, missing device_id, empty id.
        for body in [
            &b"{not json"[..],
            b"[]",
            b"{}",
            b"{\"device_id\":\"\"}",
        ] {
            let r = handle_http(
                "POST",
                "/thermostat/pair/begin",
                body,
                &stub(200, json!({})),
                &sessions,
            );
            assert_eq!(r.status, 400, "body {:?}", String::from_utf8_lossy(body));
        }
        // Finish: garbage, missing pin, missing pending_id, empty id.
        // One body carries a real-looking code: it must never be
        // echoed back.
        for body in [
            &b"{not json"[..],
            b"{\"pending_id\":\"x\"}",
            b"{\"pin\":\"123-45-678\"}",
            b"{\"pending_id\":\"\",\"pin\":\"123-45-678\"}",
        ] {
            let r = handle_http(
                "POST",
                "/thermostat/pair/finish",
                body,
                &stub(200, json!({})),
                &sessions,
            );
            assert_eq!(r.status, 400, "body {:?}", String::from_utf8_lossy(body));
            assert!(!r.body_text().contains("123-45-678"));
        }
        // Cancel: garbage, missing pending_id.
        for body in [&b"{not json"[..], b"{}"] {
            let r = handle_http(
                "POST",
                "/thermostat/pair/cancel",
                body,
                &stub(200, json!({})),
                &sessions,
            );
            assert_eq!(r.status, 400, "body {:?}", String::from_utf8_lossy(body));
        }
        // Set: garbage, non-object, unknown mode, unknown fan,
        // non-numeric temp, and an empty set.
        for body in [
            &b"{oops"[..],
            b"[]",
            b"{\"mode\":\"banana\"}",
            b"{\"fan\":\"sometimes\"}",
            b"{\"target_f\":\"warm\"}",
            b"{}",
        ] {
            let r = handle_http(
                "POST",
                "/thermostat/set",
                body,
                &stub(200, json!({})),
                &sessions,
            );
            assert_eq!(r.status, 400, "body {:?}", String::from_utf8_lossy(body));
        }
    }

    #[test]
    fn unknown_path_404_wrong_method_405() {
        let sessions = PairSessions::new();
        let r = handle_http("GET", "/nope", b"", &stub(200, json!({})), &sessions);
        assert_eq!(r.status, 404);
        let r = handle_http(
            "POST",
            "/thermostat/status",
            b"",
            &stub(200, json!({})),
            &sessions,
        );
        assert_eq!(r.status, 405);
        let r = handle_http(
            "GET",
            "/thermostat/pair/begin",
            b"",
            &stub(200, json!({})),
            &sessions,
        );
        assert_eq!(r.status, 405);
        // The old single-shot pair route is gone, not kept as an
        // alias: a stale client gets a plain 404.
        let r = handle_http(
            "POST",
            "/thermostat/pair",
            b"{\"device_id\":\"x\",\"pin\":\"123-45-678\"}",
            &stub(200, json!({})),
            &sessions,
        );
        assert_eq!(r.status, 404);
        assert!(!r.body_text().contains("123-45-678"));
        // Query strings do not break routing.
        let r = handle_http(
            "GET",
            "/thermostat/status?x=1",
            b"",
            &stub(200, json!({ "paired": false })),
            &sessions,
        );
        assert_eq!(r.status, 200);
    }

    #[test]
    fn set_body_parses_modes_fan_and_temps() {
        let req = parse_set_body(b"{\"mode\":\"Cool\",\"target_f\":74,\"fan\":\"On\"}").unwrap();
        match req {
            BridgeRequest::Set(s) => {
                assert_eq!(s.mode, Some(2));
                assert_eq!(s.target_f, Some(74.0));
                assert_eq!(s.fan_on, Some(true));
                assert_eq!(s.heat_to_f, None);
            }
            _ => panic!("expected Set"),
        }
        let req = parse_set_body(b"{\"heat_to_f\":68,\"cool_to_f\":78}").unwrap();
        match req {
            BridgeRequest::Set(s) => {
                assert_eq!(s.mode, None);
                assert_eq!(s.heat_to_f, Some(68.0));
                assert_eq!(s.cool_to_f, Some(78.0));
            }
            _ => panic!("expected Set"),
        }
    }

    #[test]
    fn state_json_uses_fahrenheit_and_mode_names() {
        let st = ThermostatState {
            name: "Thermostat".to_string(),
            current_mode: 2,
            target_mode: 2,
            current_temp_c: 22.5,
            target_temp_c: 23.0,
            heat_to_c: Some(20.0),
            cool_to_c: None,
            humidity: Some(45.0),
            fan_on: Some(true),
            ..Default::default()
        };
        let j = state_to_json(&st);
        assert_eq!(j["temp_f"], 72.5);
        assert_eq!(j["target_f"], 73.4);
        assert_eq!(j["heat_to_f"], 68.0);
        assert!(j["cool_to_f"].is_null());
        assert_eq!(j["humidity"], 45.0);
        assert_eq!(j["fan_on"], true);
        assert_eq!(j["mode"], "Cool");
        assert_eq!(j["current_mode"], "Cool");
    }


    #[test]
    fn camera_frame_binary_jpeg_seq_and_304() {
        let shared = new_shared_widgets();
        // No frame yet: 404 JSON, client falls back to PNG.
        let r = camera_frame_response(&shared, "c1", None);
        assert_eq!(r.status, 404);
        {
            let mut g = shared.lock().unwrap();
            g.snapshot = json!({"app":"Homestead","cameras":[
                {"id":"c1","name":"Parking Lot","frame_png":null}]});
            // Gradient frame so PNG-vs-JPEG size is realistic.
            let (w, h) = (960usize, 540usize);
            let mut rgba = vec![0u8; w * h * 4];
            for y in 0..h { for x in 0..w {
                let i = (y * w + x) * 4;
                rgba[i] = (x * 255 / w) as u8;
                rgba[i+1] = (y * 255 / h) as u8;
                rgba[i+2] = ((x + y) % 256) as u8;
                rgba[i+3] = 255;
            } }
            g.frames.insert("c1".to_string(), WidgetFrame {
                w, h, rgba, seq: 7, arrived_wall_ms: 0, encoded: None, jpeg: None });
        }
        let r = camera_frame_response(&shared, "c1", None);
        assert_eq!(r.status, 200);
        assert_eq!(r.content_type, "image/jpeg");
        assert_eq!(&r.body[..2], &[0xFF, 0xD8]); // JPEG SOI
        assert!(r.headers.iter().any(|(k, v)|
            k == "X-Frame-Seq" && v == "7"));
        assert!(r.headers.iter().any(|(k, v)|
            k == "ETag" && v == "\"7\""));
        // Same seq: 304, no body to download or decode.
        let r304 = camera_frame_response(&shared, "c1", Some(7));
        assert_eq!(r304.status, 304);
        assert!(r304.body.is_empty());
        // Older seq: fresh frame again (cache hit, same bytes).
        let r2 = camera_frame_response(&shared, "c1", Some(6));
        assert_eq!(r2.status, 200);
        assert_eq!(r2.body, r.body);
        // frames=none: snapshot carries seq/url, no PNG; the
        // default still carries frame_png for old Picket.
        let slim = widgets_response(&shared, false).unwrap();
        let cam = &slim["cameras"][0];
        assert!(cam["frame_png"].is_null());
        assert_eq!(cam["frame_seq"], 7);
        assert_eq!(cam["frame_url"], "/widgets/camera/frame?id=c1");
        let full = widgets_response(&shared, true).unwrap();
        let png_b64 = full["cameras"][0]["frame_png"]
            .as_str().unwrap().len();
        eprintln!("frame bytes: jpeg={} png-b64={}",
                  r.body.len(), png_b64);
        assert!(r.body.len() * 3 < png_b64,
            "jpeg {} vs png-b64 {}", r.body.len(), png_b64);
        // Demand stamped: pumps stay alive on frame polls.
        assert!(widget_polled_recently(
            &shared, Duration::from_secs(15)));
        assert_eq!(query_param("/x?id=a%20b&seq=7", "id"),
                   Some("a b".to_string()));
        assert_eq!(query_param("/x?frames=none", "frames"),
                   Some("none".to_string()));
    }

    #[test]
    fn live_loopback_roundtrip_cors_and_400() {
        // Real sockets, stub backend whose receiver is dropped (the
        // two requests below fail before ever reaching it: OPTIONS
        // short-circuits, malformed JSON 400s).
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let (tx, rx) = channel::<BridgeJob>();
        drop(rx);
        let sessions = Arc::new(PairSessions::new());
        let server = thread::spawn(move || {
            for stream in listener.incoming().take(2) {
                if let Ok(s) = stream {
                    handle_connection(s, tx.clone(), sessions.clone(), new_shared_widgets());
                }
            }
        });
        let mut roundtrip = |req: &str| -> String {
            let mut sock = TcpStream::connect(("127.0.0.1", port)).unwrap();
            sock.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
            sock.write_all(req.as_bytes()).unwrap();
            let mut out = String::new();
            sock.read_to_string(&mut out).unwrap();
            out
        };
        let preflight = roundtrip("OPTIONS /thermostat/status HTTP/1.1\r\nHost: x\r\n\r\n");
        assert!(preflight.contains("204"), "preflight: {preflight}");
        assert!(preflight.contains("Access-Control-Allow-Origin: *"), "preflight: {preflight}");
        assert!(
            preflight.contains("Access-Control-Allow-Private-Network: true"),
            "preflight: {preflight}"
        );
        let bad = roundtrip(
            "POST /thermostat/pair/begin HTTP/1.1\r\nHost: x\r\nContent-Length: 4\r\n\r\n{bad",
        );
        assert!(bad.contains("400"), "bad begin: {bad}");
        server.join().unwrap();
    }

    // -- Two-step pairing session tests ------------------------------
    // A minimal M1/M2-only accessory: answers one pair-setup M1 with
    // a fixed M2 (salt + public key), then waits for the client to
    // close. Begin only stores M2's values — no SRP math runs until
    // finish, which these tests never reach — so the values need not
    // be a real server key.

    fn spawn_m1m2_server() -> (u16, thread::JoinHandle<()>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let handle = thread::spawn(move || {
            let (mut s, _) = listener.accept().unwrap();
            let _ = s.set_read_timeout(Some(Duration::from_secs(10)));
            let mut buf = Vec::new();
            let mut chunk = [0u8; 4096];
            let head_end = loop {
                match buf.windows(4).position(|w| w == b"\r\n\r\n") {
                    Some(p) => break p + 4,
                    None => match s.read(&mut chunk) {
                        Ok(0) => return,
                        Ok(n) => buf.extend_from_slice(&chunk[..n]),
                        Err(_) => return,
                    },
                }
            };
            let head = String::from_utf8_lossy(&buf[..head_end]).into_owned();
            let mut content_len = 0usize;
            for line in head.lines().skip(1) {
                if let Some((k, v)) = line.split_once(':') {
                    if k.trim().eq_ignore_ascii_case("content-length") {
                        content_len = v.trim().parse().unwrap_or(0);
                    }
                }
            }
            while buf.len() < head_end + content_len {
                match s.read(&mut chunk) {
                    Ok(0) => return,
                    Ok(n) => buf.extend_from_slice(&chunk[..n]),
                    Err(_) => return,
                }
            }
            // Tag 6 = State (M2), 2 = Salt, 3 = PublicKey.
            let body = crate::hap::tlv_encode(&[
                (6, &[2u8][..]),
                (2, &[0xabu8; 16][..]),
                (3, &[0xcdu8; 384][..]),
            ]);
            let resp = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\n\r\n", body.len());
            let _ = s.write_all(resp.as_bytes());
            let _ = s.write_all(&body);
            // Wait for the client to close (cancel drops the pending)
            // or time out; either way exit without panicking.
            loop {
                match s.read(&mut chunk) {
                    Ok(0) => return,
                    Ok(_) => {}
                    Err(_) => return,
                }
            }
        });
        (port, handle)
    }

    fn m1m2_device(port: u16) -> DiscoveredDevice {
        DiscoveredDevice {
            id: "test-id".to_string(),
            name: "Test T6".to_string(),
            model: "T6".to_string(),
            addresses: vec!["127.0.0.1".to_string()],
            port,
            ..Default::default()
        }
    }

    #[test]
    fn pair_sessions_second_begin_409_and_finish_after_cancel_404() {
        let sessions = PairSessions::new();
        let (port1, server1) = spawn_m1m2_server();
        let pending = crate::hap::begin_pair_setup(&m1m2_device(port1)).unwrap();
        let id = sessions.insert_if_empty(pending).expect("first insert");
        // A second session cannot open while one is pending: the
        // map-level insert refuses, and the HTTP layer answers 409
        // before any discovery runs.
        let (port2, server2) = spawn_m1m2_server();
        let pending2 = crate::hap::begin_pair_setup(&m1m2_device(port2)).unwrap();
        assert!(sessions.insert_if_empty(pending2).is_none());
        let r = handle_http(
            "POST",
            "/thermostat/pair/begin",
            b"{\"device_id\":\"x\"}",
            &stub(200, json!({})),
            &sessions,
        );
        assert_eq!(r.status, 409);
        // Unknown finish/cancel: 404, no panic, pin never echoed.
        let r = handle_http(
            "POST",
            "/thermostat/pair/finish",
            b"{\"pending_id\":\"nope\",\"pin\":\"123-45-678\"}",
            &stub(200, json!({})),
            &sessions,
        );
        assert_eq!(r.status, 404);
        assert!(!r.body_text().contains("123-45-678"));
        let r = handle_http(
            "POST",
            "/thermostat/pair/cancel",
            b"{\"pending_id\":\"nope\"}",
            &stub(200, json!({})),
            &sessions,
        );
        assert_eq!(r.status, 404);
        // Cancel the real session, then finishing it fails cleanly
        // (404, no panic): the session is gone, not half-alive.
        let r = handle_http(
            "POST",
            "/thermostat/pair/cancel",
            format!("{{\"pending_id\":\"{id}\"}}").as_bytes(),
            &stub(200, json!({})),
            &sessions,
        );
        assert_eq!(r.status, 200);
        let r = handle_http(
            "POST",
            "/thermostat/pair/finish",
            format!("{{\"pending_id\":\"{id}\",\"pin\":\"123-45-678\"}}").as_bytes(),
            &stub(200, json!({})),
            &sessions,
        );
        assert_eq!(r.status, 404);
        assert!(!r.body_text().contains("123-45-678"));
        server1.join().unwrap();
        server2.join().unwrap();
    }
}
