//! HTTP + WebSocket proxy: the agnostic bridge.
//!
//! Routes:
//!   GET  /health     → liveness, the server's Hermes profile and a metrics snapshot (no auth)
//!   GET  /challenge  → issue a pairing nonce (rate-limited, capped store)
//!   GET  /ws         → verify handshake headers, then splice client ↔ upstream
//!
//! Data path: text and binary frames are forwarded faithfully in both
//! directions, and close frames are relayed with code and reason intact —
//! the dashboard's 4401/4403 gates must reach the client (AUDIT F1).
//! Ping/Pong stay hop-local: each WebSocket stack answers its own pings.
//! The sidecar reads the phone's JSON-RPC for one purpose only: every
//! frame reaches the server's configured Hermes profile and no other (K68,
//! `profile_guard`); a frame naming another is refused and answered on the
//! phone's leg. Hermes' frames are never read. One upstream connection per client
//! connection; the upstream auth token rides the upgrade URL and is never
//! logged (AUDIT F7.4).
//!
//! Close codes the sidecar itself originates (AUDIT F2). Never 44xx — that
//! range belongs to the dashboard:
//!   1011 "upstream unavailable"   connect-time upstream failure
//!   1011 "upstream lost"          mid-session upstream failure
//!   1001 "idle timeout"           idle_timeout_secs exceeded in a direction
//!   1001 "connection ended"       the other direction finished (teardown)
//!   1001 "sidecar shutting down"  SIGTERM/SIGINT drain

use crate::auth::{verify, Challenges};
use crate::config::{Config, DeviceStore};
use crate::metrics::{fingerprint, Metrics};
use crate::ratelimit::IpLimiter;
use axum::extract::ws::{CloseFrame, Message, WebSocket};
use axum::extract::{ConnectInfo, State, WebSocketUpgrade};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use axum::{Json, Router};
use futures_util::{Sink, SinkExt, Stream, StreamExt};
use std::borrow::Cow;
use std::collections::{HashMap, VecDeque};
use std::net::SocketAddr;
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::sync::{mpsc, watch};
use tokio_tungstenite::tungstenite::protocol::frame::coding::CloseCode as TsCloseCode;
use tokio_tungstenite::tungstenite::protocol::CloseFrame as TsCloseFrame;
use tokio_tungstenite::tungstenite::protocol::WebSocketConfig as TsWsConfig;
use tokio_tungstenite::tungstenite::Error as TsError;
use tokio_tungstenite::tungstenite::Message as TM;

use crate::compress::{self, Leg};

// ── Tunables ────────────────────────────────────────────────────────────────

pub const CLOSE_UPSTREAM_UNAVAILABLE: u16 = 1011; // connect-time upstream failure
pub const CLOSE_UPSTREAM_LOST: u16 = 1011; // mid-session upstream failure
pub const CLOSE_IDLE: u16 = 1001; // idle_timeout_secs exceeded
pub const CLOSE_GOING_AWAY: u16 = 1001; // the other direction ended
pub const CLOSE_SHUTDOWN: u16 = 1001; // SIGTERM/SIGINT drain (AUDIT F9)

/// Buffered-message ceiling for the client leg (AUDIT F3); tungstenite
/// defaults to 64 MiB. 16 MiB leaves headroom for photo attaches.
pub const MAX_MESSAGE_BYTES: usize = 16 << 20;

/// Bound on close-frame sends and teardown epilogues (AUDIT F3): a wedged
/// peer must not delay connection cleanup beyond one short grace.
const SEND_GRACE: Duration = Duration::from_secs(2);

/// Answers to refused frames (K68) waiting for the phone's leg; a phone that keeps sending them waits too.
const ANSWERS_IN_FLIGHT: usize = 8;

/// Answers of the phone's sent again to Hermes (`wire.rs`: a `stale_generation` retried) waiting for the
/// phone's leg. Never awaited by the pump that produces them (`try_send`): that pump may be the one the
/// phone's leg is waiting on, through a full `answers`.
const RETRIES_IN_FLIGHT: usize = 4;

/// Frames in one one-second window from the phone that count as a burst
/// (BRIEF "Link stability": the floods of 2026-11-26/27 ran at 700–3,200 a
/// second; a chat's sends wait for their answers and never come near this).
pub const BURST_FRAMES_PER_SEC: u32 = 200;

/// Method names kept for the burst line: those of the window's first frames.
pub const BURST_METHODS_KEPT: usize = 8;

/// The window the per-second rates are measured over, and the sampler's period.
pub const LIVE_WINDOW: Duration = Duration::from_secs(1);

/// A connection with traffic logs its live line every this many windows; the
/// burst line does not wait for it.
const LIVE_LOG_EVERY: u32 = 5;

// Per-IP token buckets (AUDIT F4).
const CHALLENGE_BURST: u32 = 10;
const WS_BURST: u32 = 20;
const REFILL_PER_SEC: u32 = 1;

// ── Pure frame mapping + close-code table (AUDIT F1/F2, unit-tested) ───────

/// Why a direction ended. Maps onto the sidecar close-code table.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EndReason {
    /// No frames from this peer for `idle` (per-frame gap, AUDIT F6).
    IdleTimeout,
    /// Upstream stream ended or errored without a close frame.
    UpstreamLost,
    /// Client stream ended or errored without a close frame.
    ClientGone,
    /// The peer's close frame was forwarded verbatim; nothing more to send.
    ForwardedClose,
    /// The other direction finished first (teardown, AUDIT F3).
    TornDown,
    /// Process-wide SIGTERM/SIGINT drain (AUDIT F9).
    Shutdown,
}

/// Forwarded-frame/payload-byte counts for one direction (AUDIT F8).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct DirStats {
    pub frames: u64,
    pub bytes: u64,
}

impl DirStats {
    fn count_msg(&mut self, m: &Message) {
        self.frames += 1;
        self.bytes += match m {
            Message::Text(t) => t.len() as u64,
            Message::Binary(b) => b.len() as u64,
            _ => 0,
        };
    }

    fn count_tm(&mut self, m: &TM) {
        self.frames += 1;
        self.bytes += match m {
            TM::Text(t) => t.len() as u64,
            TM::Binary(b) => b.len() as u64,
            _ => 0,
        };
    }
}

// ── Live per-connection counters (BRIEF "Link stability") ──────────────────

/// Which way a frame went. `Up` is the phone's: client → upstream.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Dir {
    Up,
    Down,
}

#[derive(Debug, Default)]
struct LiveCounters {
    frames: AtomicU64,
    bytes: AtomicU64,
    /// Frames since the sampler's last tick.
    window: AtomicU64,
    /// The largest count any one window has had.
    peak: AtomicU32,
    /// The last tick's count: the frames a second `/health` shows.
    rate: AtomicU32,
    /// Windows over [`BURST_FRAMES_PER_SEC`] so far.
    bursts: AtomicU32,
    /// The method names of the current window's first frames, at most [`BURST_METHODS_KEPT`].
    methods: Mutex<VecDeque<String>>,
}

impl LiveCounters {
    fn note(&self, bytes: u64, method: Option<&str>) {
        self.frames.fetch_add(1, Ordering::Relaxed);
        self.bytes.fetch_add(bytes, Ordering::Relaxed);
        let nth = self.window.fetch_add(1, Ordering::Relaxed);
        // Only the window's first frames are named: a loop repeats one frame, and a line never carries more.
        if nth < BURST_METHODS_KEPT as u64 {
            if let Some(name) = method {
                match self.methods.lock() {
                    Ok(mut kept) => kept.push_back(name.to_string()),
                    Err(poisoned) => poisoned.into_inner().push_back(name.to_string()),
                }
            }
        }
    }

    /// Close the window: its count becomes the rate, the peak keeps the largest, and the first
    /// method names leave with it.
    fn close_window(&self) -> (u32, Vec<String>) {
        let count = self
            .window
            .swap(0, Ordering::Relaxed)
            .min(u64::from(u32::MAX)) as u32;
        self.rate.store(count, Ordering::Relaxed);
        self.peak.fetch_max(count, Ordering::Relaxed);
        let methods = match self.methods.lock() {
            Ok(mut kept) => std::mem::take(&mut *kept).into_iter().collect(),
            Err(poisoned) => std::mem::take(&mut *poisoned.into_inner())
                .into_iter()
                .collect(),
        };
        (count, methods)
    }

    fn snapshot(&self) -> LiveSnapshot {
        LiveSnapshot {
            frames: self.frames.load(Ordering::Relaxed),
            bytes: self.bytes.load(Ordering::Relaxed),
            rate: self.rate.load(Ordering::Relaxed),
            peak: self.peak.load(Ordering::Relaxed),
            bursts: self.bursts.load(Ordering::Relaxed),
        }
    }
}

/// One direction of a [`LiveConn`] as `/health` and the log lines show it.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct LiveSnapshot {
    pub frames: u64,
    pub bytes: u64,
    /// Frames in the last window.
    pub rate: u32,
    /// The largest window so far.
    pub peak: u32,
    /// Windows over [`BURST_FRAMES_PER_SEC`] so far.
    pub bursts: u32,
}

/// What one sampler tick found.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LiveSample {
    pub up_fps: u32,
    pub down_fps: u32,
    /// The phone's window was over [`BURST_FRAMES_PER_SEC`]; this is the count of such windows so far.
    pub up_bursts: u32,
    /// The method names the window kept (the phone's frames only).
    pub methods: Vec<String>,
}

impl LiveSample {
    pub fn up_burst(&self) -> bool {
        self.up_bursts > 0 && self.up_fps >= BURST_FRAMES_PER_SEC
    }
}

/// One live connection's counters, lock-free: the frame adapters count, the
/// sampler reads once a window and `/health` reads whenever. Bytes are the
/// wire's (a gzipped frame counts its gzip; the end-of-session line counts the
/// frames as forwarded), control frames are not counted, and no frame content
/// is kept: the only text here is a handful of method names.
#[derive(Debug)]
pub struct LiveConn {
    pub conn: u64,
    pub device: String,
    pub started: Instant,
    up: LiveCounters,
    down: LiveCounters,
}

impl LiveConn {
    fn counters(&self, dir: Dir) -> &LiveCounters {
        match dir {
            Dir::Up => &self.up,
            Dir::Down => &self.down,
        }
    }

    /// Count one frame as it was read. `method` is the name of a phone request, when the frame has one.
    pub fn note(&self, dir: Dir, bytes: u64, method: Option<&str>) {
        self.counters(dir).note(bytes, method);
    }

    fn note_message(&self, dir: Dir, m: &Message) {
        match m {
            Message::Text(t) => self.note(dir, t.len() as u64, frame_method(t)),
            Message::Binary(b) => self.note(dir, b.len() as u64, None),
            _ => {}
        }
    }

    fn note_tm(&self, dir: Dir, m: &TM) {
        match m {
            TM::Text(t) => self.note(dir, t.len() as u64, None),
            TM::Binary(b) => self.note(dir, b.len() as u64, None),
            _ => {}
        }
    }

    /// Close the window and take stock of it. The sampler's unit of work; pure apart from the counters.
    pub fn sample(&self) -> LiveSample {
        let (up_fps, methods) = self.up.close_window();
        let (down_fps, _) = self.down.close_window();
        if up_fps >= BURST_FRAMES_PER_SEC {
            self.up.bursts.fetch_add(1, Ordering::Relaxed);
        }
        LiveSample {
            up_fps,
            down_fps,
            up_bursts: self.up.bursts.load(Ordering::Relaxed),
            methods,
        }
    }

    pub fn snapshot(&self, dir: Dir) -> LiveSnapshot {
        self.counters(dir).snapshot()
    }

    /// The `/health` row: counters only.
    fn json(&self) -> serde_json::Value {
        let up = self.snapshot(Dir::Up);
        let down = self.snapshot(Dir::Down);
        serde_json::json!({
            "conn": self.conn,
            "device": self.device,
            "age_ms": self.started.elapsed().as_millis() as u64,
            "frames_up": up.frames,
            "bytes_up": up.bytes,
            "frames_down": down.frames,
            "bytes_down": down.bytes,
            "up_fps": up.rate,
            "down_fps": down.rate,
            "up_peak_fps": up.peak,
            "down_peak_fps": down.peak,
            "up_bursts": up.bursts,
        })
    }
}

/// The JSON-RPC method name of a text frame, for the burst line: the name and
/// nothing else. A scan for the frame's own `"method"` key rather than a parse
/// — it must come before any `params`, `result` or `error`, which tells a
/// request from an answer whatever its result holds, and the phone's requests
/// carry it ahead of their params (kotlinx writes a request as jsonrpc, id,
/// method, params). The profile guard parses every phone frame properly anyway.
/// None for anything that is not a request.
pub fn frame_method(text: &str) -> Option<&str> {
    let at = text.find("\"method\"")?;
    for comes_first_in_an_answer in ["\"params\"", "\"result\"", "\"error\""] {
        if text
            .find(comes_first_in_an_answer)
            .is_some_and(|pos| pos < at)
        {
            return None;
        }
    }
    let rest = text[at + "\"method\"".len()..]
        .trim_start()
        .strip_prefix(':')?
        .trim_start();
    let rest = rest.strip_prefix('"')?;
    let end = rest.find('"')?;
    let name = &rest[..end];
    (!name.is_empty() && name.len() <= 64 && !name.contains('\\')).then_some(name)
}

/// Live connections by id: entered when a session's task starts, left when it
/// ends. `/health` lists them; the logs cite the same id.
#[derive(Clone, Default)]
pub struct LiveConns {
    inner: Arc<Mutex<HashMap<u64, Arc<LiveConn>>>>,
}

impl LiveConns {
    pub fn insert(&self, conn: u64, device: &str) -> Arc<LiveConn> {
        let live = Arc::new(LiveConn {
            conn,
            device: device.to_string(),
            started: Instant::now(),
            up: LiveCounters::default(),
            down: LiveCounters::default(),
        });
        self.lock().insert(conn, live.clone());
        live
    }

    pub fn remove(&self, conn: u64) {
        self.lock().remove(&conn);
    }

    pub fn get(&self, conn: u64) -> Option<Arc<LiveConn>> {
        self.lock().get(&conn).cloned()
    }

    pub fn len(&self) -> usize {
        self.lock().len()
    }

    /// The `/health` rows, by connection id: counters only, no method names.
    pub fn json(&self) -> serde_json::Value {
        let mut rows: Vec<Arc<LiveConn>> = self.lock().values().cloned().collect();
        rows.sort_by_key(|c| c.conn);
        serde_json::Value::Array(rows.iter().map(|c| c.json()).collect())
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, HashMap<u64, Arc<LiveConn>>> {
        self.inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

/// Leaves the registry when the session's task ends, however it ends.
struct LiveReg {
    registry: LiveConns,
    conn: u64,
}

impl Drop for LiveReg {
    fn drop(&mut self) {
        self.registry.remove(self.conn);
    }
}

/// The burst line: the window's count, the largest so far, and the methods of the window's first
/// frames. Names only — no id, no params, no content.
fn log_burst(live: &LiveConn, s: &LiveSample) {
    let up = live.snapshot(Dir::Up);
    tracing::warn!(
        conn = live.conn,
        device = %live.device,
        up_fps = s.up_fps,
        up_peak_fps = up.peak,
        frames_up = up.frames,
        burst_windows = s.up_bursts,
        first_methods = %s.methods.join(", "),
        "burst from the phone"
    );
}

/// The sampler: once a window, close it and log what it held. A connection
/// with traffic logs its live line every [`LIVE_LOG_EVERY`] windows; a window
/// over [`BURST_FRAMES_PER_SEC`] from the phone is a warn line at once, naming
/// the methods of its first frames, and then one every [`LIVE_LOG_EVERY`] windows
/// of the burst while it lasts. Ends when dropped, with the session; the
/// session closes the last window itself ([`proxy`]).
async fn sample_live(live: Arc<LiveConn>) {
    let mut busy_windows = 0u32;
    let mut burst_windows_since_line = 0u32;
    loop {
        tokio::time::sleep(LIVE_WINDOW).await;
        let s = live.sample();
        if s.up_fps == 0 && s.down_fps == 0 {
            continue;
        }
        busy_windows += 1;
        if s.up_burst() {
            burst_windows_since_line += 1;
            // the first window of a burst at once, then one line every LIVE_LOG_EVERY windows while it lasts
            if s.up_bursts == 1 || burst_windows_since_line >= LIVE_LOG_EVERY {
                burst_windows_since_line = 0;
                log_burst(&live, &s);
            }
        } else {
            burst_windows_since_line = 0;
        }
        if busy_windows >= LIVE_LOG_EVERY {
            busy_windows = 0;
            let up = live.snapshot(Dir::Up);
            let down = live.snapshot(Dir::Down);
            tracing::info!(
                conn = live.conn,
                device = %live.device,
                age_ms = live.started.elapsed().as_millis() as u64,
                frames_up = up.frames,
                bytes_up = up.bytes,
                frames_down = down.frames,
                bytes_down = down.bytes,
                up_fps = s.up_fps,
                down_fps = s.down_fps,
                up_peak_fps = up.peak,
                down_peak_fps = down.peak,
                "session live"
            );
        }
    }
}

/// X1-C (HQ10 R2 Fix A): large upstream text frames ride the client leg gzipped,
/// as a binary frame marked by gzip's own magic — see [`crate::compress`] for why
/// not `permessage-deflate`. Only a win is applied: if gzip makes the frame
/// bigger, it goes over exactly as it came.
pub fn compress_for_client(m: TM, leg: Leg) -> TM {
    if leg != Leg::Gzip1 {
        return m;
    }
    let TM::Text(text) = &m else {
        return m;
    };
    if text.len() < compress::MIN_BYTES {
        return m;
    }
    match compress::gzip(text.as_bytes()) {
        Ok(packed) if packed.len() < text.len() => TM::Binary(packed),
        Ok(_) => m,
        Err(e) => {
            tracing::warn!(error = %e, "gzip failed; frame forwarded uncompressed");
            m
        }
    }
}

/// The other direction: a gzipped binary frame from the app becomes the text
/// frame the dashboard expects. A frame that will not inflate is forwarded
/// verbatim rather than tearing down V's chat over one bad frame.
pub fn expand_from_client(m: Message, leg: Leg) -> Message {
    if leg != Leg::Gzip1 {
        return m;
    }
    let Message::Binary(body) = &m else {
        return m;
    };
    if !compress::is_gzip(body) {
        return m;
    }
    match compress::gunzip(body, MAX_MESSAGE_BYTES) {
        Ok(bytes) => match String::from_utf8(bytes) {
            Ok(text) => Message::Text(text),
            Err(_) => {
                tracing::warn!("a gzipped client frame was not UTF-8; forwarded verbatim");
                m
            }
        },
        Err(e) => {
            tracing::warn!(error = %e, "a gzipped client frame would not inflate; forwarded verbatim");
            m
        }
    }
}

/// Upstream (tungstenite) → client (axum). `None` = drop: control frames
/// stay hop-local because each WebSocket stack answers its own pings
/// (AUDIT F1). Close frames are relayed with code and reason intact.
pub fn upstream_to_client(m: TM) -> Option<Message> {
    match m {
        TM::Text(t) => Some(Message::Text(t)),
        TM::Binary(b) => Some(Message::Binary(b)),
        TM::Ping(_) | TM::Pong(_) => None,
        TM::Close(c) => Some(Message::Close(c.map(|f| CloseFrame {
            code: u16::from(f.code),
            reason: f.reason,
        }))),
        TM::Frame(_) => None, // raw frames are never produced on reads
    }
}

/// Client (axum) → upstream (tungstenite). Same rules as the other direction.
pub fn client_to_upstream(m: Message) -> Option<TM> {
    match m {
        Message::Text(t) => Some(TM::Text(t)),
        Message::Binary(b) => Some(TM::Binary(b)),
        Message::Ping(_) | Message::Pong(_) => None,
        Message::Close(c) => Some(TM::Close(c.map(|f| TsCloseFrame {
            code: TsCloseCode::from(f.code),
            reason: f.reason,
        }))),
    }
}

/// Close frame the sidecar sends *to the client* when the upstream→client
/// direction ends (AUDIT F2). `None` when there is nothing usefully to send.
pub fn client_close(reason: EndReason) -> Option<CloseFrame<'static>> {
    let (code, why): (u16, &'static str) = match reason {
        EndReason::UpstreamLost => (CLOSE_UPSTREAM_LOST, "upstream lost"),
        EndReason::IdleTimeout => (CLOSE_IDLE, "idle timeout"),
        EndReason::TornDown => (CLOSE_GOING_AWAY, "connection ended"),
        EndReason::Shutdown => (CLOSE_SHUTDOWN, "sidecar shutting down"),
        EndReason::ForwardedClose | EndReason::ClientGone => return None,
    };
    Some(CloseFrame {
        code,
        reason: Cow::Borrowed(why),
    })
}

/// Close message the sidecar sends *to the upstream* when the client→upstream
/// direction ends (AUDIT F2).
pub fn upstream_close(reason: EndReason) -> Option<TM> {
    let (code, why): (u16, &'static str) = match reason {
        EndReason::ClientGone => (CLOSE_GOING_AWAY, "client gone"),
        EndReason::IdleTimeout => (CLOSE_IDLE, "idle timeout"),
        EndReason::TornDown => (CLOSE_GOING_AWAY, "connection ended"),
        EndReason::Shutdown => (CLOSE_SHUTDOWN, "sidecar shutting down"),
        EndReason::ForwardedClose | EndReason::UpstreamLost => return None,
    };
    Some(TM::Close(Some(TsCloseFrame {
        code: TsCloseCode::from(code),
        reason: Cow::Borrowed(why),
    })))
}

/// Error *category* for an upstream connect failure (AUDIT F7.4/F8): never
/// `Display` the error — some variants embed the full (token-carrying) URL.
pub fn upstream_err_kind(e: &TsError) -> &'static str {
    match e {
        TsError::ConnectionClosed | TsError::AlreadyClosed => "closed",
        TsError::Io(_) => "io",
        TsError::Tls(_) => "tls",
        TsError::Capacity(_) => "capacity",
        TsError::Protocol(_) => "protocol",
        TsError::WriteBufferFull(_) => "write-buffer-full",
        TsError::Utf8 => "utf8",
        TsError::AttackAttempt => "attack-attempt",
        TsError::Url(_) => "url",
        TsError::Http(_) => "http",
        TsError::HttpFormat(_) => "http-format",
    }
}

// ── Direction pumps (AUDIT §3: sequential read→send, no data channels) ─────

/// Resolve when a teardown/shutdown watch flips. If the sender is gone the
/// flag can never be raised — park forever instead of firing spuriously
/// (tests drop unused senders; production keeps them alive through join).
async fn flagged(rx: &mut watch::Receiver<bool>) {
    if rx.changed().await.is_err() {
        std::future::pending::<()>().await;
    }
}

/// Upstream → client pump. Ordering is trivially preserved and backpressure
/// propagates to TCP while the connection is healthy; teardown/shutdown
/// bound every wait so a wedged peer can't stall cleanup (AUDIT F3).
/// Generic over stream/sink so it is unit-testable without sockets (F10).
#[allow(clippy::too_many_arguments)]
async fn pump_up<S, K, E, KE>(
    mut src: S,
    mut dst: K,
    mut teardown: watch::Receiver<bool>,
    mut shutdown: watch::Receiver<bool>,
    idle: Duration,
    leg: Leg,
    // K68: the answers to frames the other direction refused, interleaved with the upstream's own.
    mut answers: mpsc::Receiver<TM>,
    // A frame of Hermes' the wire step answers back (`wire.rs`): the other direction sends it.
    retries: mpsc::Sender<TM>,
    wire: Arc<std::sync::Mutex<crate::wire::Wire>>,
) -> (EndReason, DirStats)
where
    S: Stream<Item = Result<TM, E>> + Unpin,
    K: Sink<Message, Error = KE> + Unpin,
{
    let mut stats = DirStats::default();
    let reason = loop {
        let item = tokio::select! {
            biased;
            // First finisher tears down both directions (AUDIT F3).
            _ = flagged(&mut teardown) => break EndReason::TornDown,
            _ = flagged(&mut shutdown) => break EndReason::Shutdown,
            Some(answer) = answers.recv() => Ok(Some(Ok(Down::ToPhone(answer)))),
            // A frame from Hermes passes the wire step (`wire.rs`) as it is read; an answer produced on
            // this side of the wire was never Hermes'.
            item = tokio::time::timeout(idle, src.next()) => {
                item.map(|frame| frame.map(|frame| frame.map(|m| from_upstream(&wire, m))))
            }
        };
        match item {
            Err(_) => break EndReason::IdleTimeout,
            Ok(None) => break EndReason::UpstreamLost,
            Ok(Some(Err(_))) => break EndReason::UpstreamLost,
            // Nothing the phone need see: a reply to an answer of ours, or a settling it was not asked about.
            Ok(Some(Ok(Down::Dropped))) => continue,
            Ok(Some(Ok(Down::ToHermes(text)))) => {
                // Never awaited here: the phone's leg may be waiting on this pump through a full `answers`.
                match retries.try_send(TM::Text(text)) {
                    Ok(()) => {}
                    Err(mpsc::error::TrySendError::Full(_)) => tracing::warn!(
                        "an answer sent again to Hermes was dropped: the phone's leg is busy"
                    ),
                    Err(mpsc::error::TrySendError::Closed(_)) => tracing::warn!(
                        "an answer sent again to Hermes was dropped: the phone's leg is gone"
                    ),
                }
                continue;
            }
            Ok(Some(Ok(Down::ToPhone(m)))) => {
                let is_close = matches!(m, TM::Close(_));
                // X1-C: the wire-side transform happens before the mapping, so the
                // byte counters below describe what the phone actually received.
                let Some(msg) = upstream_to_client(compress_for_client(m, leg)) else {
                    continue;
                }; // hop-local ping/pong
                stats.count_msg(&msg);
                let mut aborted = None;
                tokio::select! {
                    r = dst.send(msg) => {
                        if r.is_err() {
                            break EndReason::ClientGone;
                        }
                    }
                    _ = flagged(&mut teardown) => aborted = Some(EndReason::TornDown),
                    _ = flagged(&mut shutdown) => aborted = Some(EndReason::Shutdown),
                }
                if let Some(r) = aborted {
                    break r;
                }
                if is_close {
                    break EndReason::ForwardedClose;
                }
            }
        }
    };
    if let Some(frame) = client_close(reason) {
        let _ = tokio::time::timeout(SEND_GRACE, dst.send(Message::Close(Some(frame)))).await;
    }
    (reason, stats)
}

/// What the phone's text frame becomes on its way to Hermes (K68, `profile_guard`): the same frame, or nothing,
/// with an answer for the phone instead. A frame is never rewritten: it names a bot of this server, or none.
fn aim_at_profile(m: Message, bots: &crate::bots::Bots) -> Result<Message, TM> {
    let Message::Text(text) = m else {
        // Hermes reads text frames only (`receive_text`); anything else never reaches a handler.
        return Ok(m);
    };
    match crate::profile_guard::check(&text, bots) {
        crate::profile_guard::Verdict::Forward => Ok(Message::Text(text)),
        crate::profile_guard::Verdict::Answer(answer) => Err(TM::Text(answer)),
    }
}

/// The wire step of the upstream leg (`wire.rs`): a text frame is read for context and, on the canonical
/// wire, translated before it goes on — or dropped, or answered back to Hermes; any other frame passes.
fn from_upstream(wire: &std::sync::Mutex<crate::wire::Wire>, m: TM) -> Down {
    let TM::Text(text) = m else {
        return Down::ToPhone(m);
    };
    let text = text.as_str().to_owned();
    match wire
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
        .on_hermes_frame(text)
    {
        crate::wire::FromHermes::ToPhone(text) => Down::ToPhone(TM::Text(text)),
        crate::wire::FromHermes::Dropped => Down::Dropped,
        crate::wire::FromHermes::ToHermes(text) => Down::ToHermes(text),
    }
}

/// One frame from Hermes after the wire step.
enum Down {
    /// To the phone.
    ToPhone(TM),
    /// Nothing for the phone.
    Dropped,
    /// Nothing for the phone; this goes back to Hermes instead.
    ToHermes(String),
}

/// Why a phone's frame is not forwarded.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Why {
    /// It names a Hermes profile that is no bot of this server, or writes profiles (K68, karga-dev #14).
    Profile,
    /// The wire step answered it on this side of the wire.
    AnsweredHere,
}

impl Why {
    fn say(self) {
        match self {
            Why::Profile => tracing::warn!(
                "frame refused: it names a Hermes profile that is no bot of this server, or writes profiles"
            ),
            Why::AnsweredHere => tracing::debug!("request answered on this side of the wire"),
        }
    }
}

/// One phone frame after the guard and the wire step.
enum Stepped {
    /// To Hermes.
    Upstream(Message),
    /// Nothing to either side.
    Nothing,
    /// Answered on this side of the wire; nothing goes upstream.
    Answered(Why, TM),
    /// Answered on this side, and this goes to Hermes as well (a `clarify.lock` on one of our prompts).
    Both(Message, TM),
}

/// The wire step of the phone's leg: the frame to forward, the answer to the phone instead, both, or neither.
fn to_upstream(wire: &std::sync::Mutex<crate::wire::Wire>, m: Message) -> Stepped {
    let Message::Text(text) = m else {
        return Stepped::Upstream(m);
    };
    use crate::wire::Verdict;
    match wire.lock().unwrap_or_else(std::sync::PoisonError::into_inner).on_phone_frame(text.as_str().to_owned()) {
        Verdict::Forward => Stepped::Upstream(Message::Text(text)),
        Verdict::Rewrite(text) => Stepped::Upstream(Message::Text(text)),
        Verdict::Answer(text) => Stepped::Answered(Why::AnsweredHere, TM::Text(text)),
        Verdict::Drop => Stepped::Nothing,
        Verdict::Both { upstream, answer } => {
            Stepped::Both(Message::Text(upstream), TM::Text(answer))
        }
    }
}

/// What the phone's leg read: the phone's frame, or a frame of karga-core's own for Hermes.
enum Read<E> {
    Phone(Result<Message, E>),
    Ours(TM),
}

/// Client → upstream pump. Mirror of [`pump_up`], except that every frame is checked against the server's bots
/// first (K68, `profile_guard`), then passes the wire step, and one that is answered on this side goes to
/// `answers` instead of upstream. A frame the other direction sends back to Hermes (`retries`) goes out as it
/// is: it is already in Hermes' words.
#[allow(clippy::too_many_arguments)]
async fn pump_down<S, K, E, KE>(
    mut src: S,
    mut dst: K,
    mut teardown: watch::Receiver<bool>,
    mut shutdown: watch::Receiver<bool>,
    idle: Duration,
    leg: Leg,
    roster: &crate::bots::Roster,
    answers: mpsc::Sender<TM>,
    mut retries: mpsc::Receiver<TM>,
    wire: Arc<std::sync::Mutex<crate::wire::Wire>>,
) -> (EndReason, DirStats)
where
    S: Stream<Item = Result<Message, E>> + Unpin,
    K: Sink<TM, Error = KE> + Unpin,
{
    let mut stats = DirStats::default();
    let reason = loop {
        let item = tokio::select! {
            biased;
            _ = flagged(&mut teardown) => break EndReason::TornDown,
            _ = flagged(&mut shutdown) => break EndReason::Shutdown,
            Some(tm) = retries.recv() => Ok(Some(Read::Ours(tm))),
            item = tokio::time::timeout(idle, src.next()) => item.map(|frame| frame.map(Read::Phone)),
        };
        // What goes to Hermes, and whether it is the phone's close; None when nothing does.
        let sent = match item {
            Err(_) => break EndReason::IdleTimeout,
            Ok(None) => break EndReason::ClientGone,
            Ok(Some(Read::Phone(Err(_)))) => break EndReason::ClientGone,
            Ok(Some(Read::Ours(tm))) => Some((tm, false)),
            Ok(Some(Read::Phone(Ok(m)))) => {
                let is_close = matches!(m, Message::Close(_));
                let stepped = match aim_at_profile(expand_from_client(m, leg), &roster.get()) {
                    Ok(m) => to_upstream(&wire, m),
                    Err(answer) => Stepped::Answered(Why::Profile, answer),
                };
                match stepped {
                    Stepped::Upstream(m) => client_to_upstream(m).map(|tm| (tm, is_close)),
                    // An answer to a question that is not open here, or a decline: neither way.
                    Stepped::Nothing => {
                        tracing::debug!("a phone frame went neither way: a declined question, or an answer to one that is not open");
                        None
                    }
                    Stepped::Answered(why, answer) => {
                        why.say();
                        tokio::select! {
                            r = answers.send(answer) => {
                                if r.is_err() {
                                    break EndReason::ClientGone;
                                }
                            }
                            _ = flagged(&mut teardown) => break EndReason::TornDown,
                            _ = flagged(&mut shutdown) => break EndReason::Shutdown,
                        }
                        continue;
                    }
                    Stepped::Both(m, answer) => {
                        tracing::debug!(
                            "a question answered on this side of the wire, and sent to Hermes too"
                        );
                        tokio::select! {
                            r = answers.send(answer) => {
                                if r.is_err() {
                                    break EndReason::ClientGone;
                                }
                            }
                            _ = flagged(&mut teardown) => break EndReason::TornDown,
                            _ = flagged(&mut shutdown) => break EndReason::Shutdown,
                        }
                        client_to_upstream(m).map(|tm| (tm, is_close))
                    }
                }
            }
        };
        let Some((tm, is_close)) = sent else {
            continue;
        };
        stats.count_tm(&tm);
        let mut aborted = None;
        tokio::select! {
            r = dst.send(tm) => {
                if r.is_err() {
                    break EndReason::UpstreamLost;
                }
            }
            _ = flagged(&mut teardown) => aborted = Some(EndReason::TornDown),
            _ = flagged(&mut shutdown) => aborted = Some(EndReason::Shutdown),
        }
        if let Some(r) = aborted {
            break r;
        }
        if is_close {
            break EndReason::ForwardedClose;
        }
    };
    if let Some(tm) = upstream_close(reason) {
        let _ = tokio::time::timeout(SEND_GRACE, dst.send(tm)).await;
    }
    (reason, stats)
}

// ── App state, routes, handlers ─────────────────────────────────────────────

pub struct AppState {
    pub cfg: Config,
    pub devices: DeviceStore,
    pub challenges: Challenges,
    pub metrics: std::sync::Arc<Metrics>,
    pub limits: Limiters,
    pub shutdown: Arc<watch::Sender<bool>>,
    /// QR pairing sessions (B11); the poller feeds them from `pairing_file`.
    pub pairing: crate::pairing::PairingSessions,
    /// Where the daemon reads/writes pairing state + admits devices.
    pub config_file: std::path::PathBuf,
    /// Telegram command-menu cache (C1 `/v1/commands/menu`); kept for its TTL alone.
    pub menu: crate::api::MenuCache,
    /// Session-scoped media claims (M1) — `media_id` → bound claim.
    pub media: crate::media::MediaClaims,
    /// Retained Branch fences (K37): the fence each `request_id` was sent with, so an exact retry
    /// replays Hermes' receipt. Karga's own bookkeeping, kept beside the config file.
    pub branch_retries: crate::branch_retries::RetainedFences,
    /// Paired and last-seen dates per phone (F27.02), beside the config file.
    pub activity: crate::devices::DeviceActivity,
    /// Per-device media-claim limiter (M1).
    pub media_claims: crate::ratelimit::DeviceLimiter,
    /// M2: dedicated single-use nonce pool for `GET /challenge?for=media` —
    /// media traffic can never consume chat-handshake nonces (and vice
    /// versa: pools do not cross, 401 either way).
    pub media_challenges: Challenges,
    /// M2: per-device concurrent GET stream slots (contract §3).
    pub media_streams: crate::media::StreamSlots,
    /// N12: the push-wake hub (sender + registry). Shared by the register
    /// routes and the observer (`crate::observer`).
    pub push: crate::fcm::PushHub,
    /// K50: the speech provider phone audio is forwarded to. None = dictation off.
    pub dictation: Option<Arc<crate::dictation::route::Dictation>>,
    /// N12: per-device register limiter (burst 2, refill 1/60 s —
    /// push-wake contract §2.2).
    pub push_register_device: crate::ratelimit::DeviceLimiter,
    /// N12: dedicated single-use nonce pool for `GET /challenge?for=push`
    /// (push-wake contract §2.1 — the M2 precedent; pools never cross).
    pub push_challenges: Challenges,
    /// N12: live `/ws` sessions per device fingerprint — the observer's
    /// device-attached suppression input (R4c §2.1).
    pub live: LiveDevices,
    /// Live per-connection counters (BRIEF "Link stability"): what `/health` lists while sessions run.
    pub live_conns: LiveConns,
    /// The socket each phone has now (karga #23): a socket that authenticates ends the one the phone had.
    pub sockets: DeviceSockets,
    /// The chats Karga opened through this server and the default bot's model, as the wire step keeps them
    /// (`wire.rs`): every phone socket's step and the observer share them.
    pub wire: crate::wire::Shared,
    /// The bots this server offers a paired phone (karga-dev #14): what the guard admits, `/health` names and
    /// the wake watcher follows, one observer per bot.
    pub bots: Arc<crate::bots::Roster>,
}

pub struct Limiters {
    pub challenge: IpLimiter,
    pub ws: IpLimiter,
    /// /pair is rate-limited like /challenge (B11 contract).
    pub pair: IpLimiter,
    /// M2: dedicated budgets for the media routes — a media burst can never
    /// drain the chat handshake's `/challenge` or `/ws` buckets.
    pub media_challenge: IpLimiter,
    pub media_request: IpLimiter,
    /// N12 (push-wake contract §2.1/§2.2): push challenges + register,
    /// per-IP burst 5 refill 1/10 s — isolated from every other bucket.
    pub push_challenge: IpLimiter,
    pub push_register: IpLimiter,
}

/// Test/daemon constructor with an injected session store + config path
/// (in-proc tests must never touch the real config).
// Used by e2e tests (tests/e2e/common.rs); the daemon builds its hub/live/
// metrics explicitly so it can share them with the observer.
#[allow(dead_code)]
pub fn router_with(
    cfg: Config,
    devices: DeviceStore,
    shutdown: Arc<watch::Sender<bool>>,
    pairing: crate::pairing::PairingSessions,
    config_file: std::path::PathBuf,
) -> Router {
    let metrics = std::sync::Arc::new(Metrics::default());
    // The daemon's hub: production Google endpoints. Unreachable error —
    // `config::load()` validation already refused an enabled non-dry-run
    // config with a broken service account (contract §7).
    let push = crate::fcm::PushHub::production(&cfg.push, metrics.clone())
        .expect("push hub (config validation covers the service account)");
    // The default bot from the config alone; nothing here asks Hermes' gateway (the daemon does,
    // `runtime::ask_bots`), so the machine's other profiles are not known on this path.
    let bots = crate::bots::Roster::new(&cfg.profile);
    let wire = crate::wire::Shared::load(
        config_file.parent().unwrap_or(std::path::Path::new(".")),
        bots.clone(),
    );
    router_with_push(
        cfg,
        devices,
        shutdown,
        pairing,
        config_file,
        push,
        LiveDevices::default(),
        metrics,
        wire,
        bots,
    )
}

/// [`router_with`] with injected push hub + live-device tracking — the N12
/// lanes (daemon and e2e) share these instances with the observer so pushes,
/// registration and suppression all see one state, and the wire step's shared
/// part (`wire::Shared`) with whatever else speaks of Hermes.
#[allow(clippy::too_many_arguments)]
pub fn router_with_push(
    cfg: Config,
    devices: DeviceStore,
    shutdown: Arc<watch::Sender<bool>>,
    pairing: crate::pairing::PairingSessions,
    config_file: std::path::PathBuf,
    push: crate::fcm::PushHub,
    live: LiveDevices,
    metrics: std::sync::Arc<Metrics>,
    wire: crate::wire::Shared,
    bots: Arc<crate::bots::Roster>,
) -> Router {
    // the retained Branch fences live beside the config file; take the dir before it is moved below
    let branch_retries = crate::branch_retries::RetainedFences::load(
        config_file.parent().unwrap_or(std::path::Path::new(".")),
    );
    let activity = crate::devices::DeviceActivity::load(config_file.parent().unwrap_or(std::path::Path::new(".")));
    let cfg_media = cfg.media.clone();
    let media_claims = crate::ratelimit::DeviceLimiter::new(
        cfg_media.claim_burst,
        cfg_media.claim_refill_per_sec,
    );
    // A broken dictation setup turns dictation off; it never stops chat (the CF1 lesson).
    let dictation = cfg.dictation.as_ref().and_then(|d| {
        match crate::dictation::route::Dictation::load(d) {
            Ok(loaded) => Some(Arc::new(loaded)),
            Err(e) => {
                tracing::error!("dictation is off: {e:#}. Run karga setup to repair it.");
                None
            }
        }
    });
    let state = Arc::new(AppState {
        dictation,
        cfg,
        devices,
        challenges: Challenges::default(),
        media_challenges: Challenges::default(),
        metrics,
        limits: Limiters {
            challenge: IpLimiter::new(CHALLENGE_BURST, REFILL_PER_SEC),
            ws: IpLimiter::new(WS_BURST, REFILL_PER_SEC),
            pair: IpLimiter::new(CHALLENGE_BURST, REFILL_PER_SEC),
            media_challenge: IpLimiter::new(
                cfg_media.media_challenge_burst,
                cfg_media.media_challenge_refill_per_sec,
            ),
            media_request: IpLimiter::new(
                cfg_media.media_request_burst,
                cfg_media.media_request_refill_per_sec,
            ),
            push_challenge: IpLimiter::new_slow(5, std::time::Duration::from_secs(10)),
            push_register: IpLimiter::new_slow(5, std::time::Duration::from_secs(10)),
        },
        shutdown,
        pairing,
        config_file,
        menu: crate::api::MenuCache::default(),
        media: crate::media::MediaClaims::new(),
        branch_retries,
        activity,
        media_claims,
        media_streams: crate::media::StreamSlots::new(),
        push,
        push_challenges: Challenges::default(),
        push_register_device: crate::ratelimit::DeviceLimiter::new_slow(
            2,
            std::time::Duration::from_secs(60),
        ),
        live,
        live_conns: LiveConns::default(),
        sockets: DeviceSockets::default(),
        wire,
        bots,
    });
    Router::new()
        .route("/health", get(health))
        .route("/challenge", get(challenge))
        .route("/ws", get(ws_upgrade))
        .route("/v1/pair", axum::routing::post(pair_join_v1))
        // Passed to the dashboard as they are (`api::upstream_path`): Hermes' memory status for the Memory tab,
        // the restart of its gateway, and how that goes. Hermes' update is no route of karga-core (K84): a plain
        // 404, and nothing reaches the dashboard.
        .route("/api/memory", get(crate::api::handler))
        .route("/api/gateway/restart", axum::routing::post(crate::api::handler))
        .route("/api/actions/gateway-restart/status", get(crate::api::handler))
        // Where a scheduled job of one of this server's bots reports to: `automations.rs`.
        .route("/v1/automations/targets", get(crate::automations::targets))
        .route("/v1/automations/deliver", axum::routing::put(crate::automations::set_deliver))
        // The skills and MCP servers of one of this server's bots, on or off: `capabilities.rs`.
        .route("/v1/capabilities/skills", get(crate::capabilities::skills).put(crate::capabilities::switch_skill))
        .route("/v1/capabilities/mcp", axum::routing::put(crate::capabilities::switch_mcp))
        // Dictation (K50): signed devices get the speech base URL and their token here,
        // then send audio to karga-core, which forwards it to the configured provider.
        .route("/v1/stt/config", get(crate::api::stt_config))
        // Paired phones and "Unpair this phone" (F27.02, F27.03): `devices.rs`.
        .route("/v1/devices", get(crate::devices::list))
        .route("/v1/devices/self", axum::routing::delete(crate::devices::unpair_self))
        .route("/dictation/v1/stt", axum::routing::post(crate::dictation::route::stt))
        .route("/dictation/health", get(crate::dictation::route::health))
        .route("/dictation/v1/cleanup", axum::routing::post(crate::dictation::route::cleanup))
        .route("/dictation/v1/info", get(crate::dictation::route::info))
        // Telegram's Stop-notice copy from the installed Hermes locale (B1) —
        // `api::stop_notice` serves gateway.stop.stopped/.stopped_pending.
        .route("/v1/locale/stop-notice", get(crate::api::stop_notice))
        // Telegram's mid-turn busy-ack copy from the installed Hermes locale
        // (N5c) — `api::busy_ack` serves gateway.busy.<pair>_head/_tail.
        .route("/v1/locale/busy-ack", get(crate::api::busy_ack))
        // Telegram's command menu, built by Hermes' own builder (C1) —
        // `api::commands_menu` one-shots `telegram_menu_commands`.
        .route("/v1/commands/menu", get(crate::api::commands_menu))
        .route(
            "/v1/chats/pins",
            get(crate::chat_pins::handler).post(crate::chat_pins::handler),
        )
        // Session-scoped media relay (M1, docs/contracts/media.md) — claim
        // then streamed fetch; `media.rs` owns both handlers.
        .route("/v1/media/claim", axum::routing::post(crate::media::claim))
        .route(
            "/v1/media/:id",
            get(crate::media::fetch).head(crate::media::fetch),
        )
        // Notification mode for signed devices (K44) — `notifications.rs`
        // owns both: the per-server mode with the project's PUBLIC client
        // settings, and the "send a test notification" action.
        .route("/v1/notifications", get(crate::notifications::get))
        .route(
            "/v1/notifications/test",
            axum::routing::post(crate::notifications::test),
        )
        // Push-wake registration (N12, docs/contracts/push-wake.md §2) —
        // `fcm.rs` owns both handlers + the ?for=push challenge pool above.
        .route(
            "/v1/push/register",
            axum::routing::post(crate::fcm::register),
        )
        .route(
            "/v1/push/unregister",
            axum::routing::post(crate::fcm::unregister),
        )
        .with_state(state)
}

/// Liveness, the bots this server offers a phone, and what it learned of Hermes. `profile` is the default bot:
/// the Hermes profile the server serves (K68), which a phone names because the pairing contract carries none.
/// `profiles` (karga-dev #14) is every bot, the default one first, each with whether the gateway serves it: a
/// bot Hermes lists but does not serve is "not running" to the phone. `connections` lists the live sessions'
/// counters while they run (BRIEF "Link stability"): the `metrics` frame counters move only when a session
/// ends. `hermes` is what the last socket of this server's own learned of the gateway (`wire.rs`): its wire,
/// whether it still answers as this Karga was written against, and the profile's model. `ok` stays true when it
/// does not: this server is alive either way, and what cannot talk to Hermes is said there.
/// `submission_ids` (BL-11) says this Karga passes the phone's `submission_id` on a `prompt.submit` to Hermes
/// 1.0, which answers a repeat with the same admission, and removes it on the legacy wire: a phone that reads
/// it retries a send whose answer was lost under the same id; with an older Karga it sends as before.
async fn health(State(state): State<Arc<AppState>>) -> impl IntoResponse {
    Json(serde_json::json!({
        "ok": true,
        "service": "karga-core",
        "profile": state.cfg.profile,
        "profiles": state.bots.get().health(),
        "hermes": state.wire.report(),
        "submission_ids": true,
        "metrics": state.metrics.snapshot(),
        "connections": state.live_conns.json(),
    }))
}

async fn challenge(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    uri: axum::http::Uri,
) -> Response {
    // M2: `?for=media` draws from a dedicated bucket AND a dedicated
    // single-use nonce pool, consumed only by the media routes; anything
    // else (absent or another value) keeps the chat handshake's budget —
    // pools never cross (contract §1).
    let query = uri.query().unwrap_or("");
    let has = |key: &str| query.split('&').any(|kv| kv == key);
    if has("for=push") {
        // N12: the push pool (push-wake contract §2.1) — same construction,
        // consumed only by /v1/push/register|unregister.
        if !state.limits.push_challenge.check(addr.ip()) {
            state.metrics.rate_limited_push_challenge();
            return (
                StatusCode::TOO_MANY_REQUESTS,
                Json(serde_json::json!({ "error": "rate limited" })),
            )
                .into_response();
        }
        return match state.push_challenges.issue() {
            Some(nonce) => {
                state.metrics.push_challenge_issued();
                Json(serde_json::json!({ "nonce": nonce })).into_response()
            }
            None => {
                state.metrics.push_nonce_cap_rejection();
                (
                    StatusCode::TOO_MANY_REQUESTS,
                    Json(serde_json::json!({ "error": "nonce capacity" })),
                )
                    .into_response()
            }
        };
    }
    let media = has("for=media");
    if media {
        if !state.limits.media_challenge.check(addr.ip()) {
            state.metrics.rate_limited_media_challenge();
            return (
                StatusCode::TOO_MANY_REQUESTS,
                Json(serde_json::json!({ "error": "rate limited" })),
            )
                .into_response();
        }
        return match state.media_challenges.issue() {
            Some(nonce) => {
                state.metrics.media_challenge_issued();
                Json(serde_json::json!({ "nonce": nonce })).into_response()
            }
            None => {
                state.metrics.media_nonce_cap_rejection();
                (
                    StatusCode::TOO_MANY_REQUESTS,
                    Json(serde_json::json!({ "error": "nonce capacity" })),
                )
                    .into_response()
            }
        };
    }
    if !state.limits.challenge.check(addr.ip()) {
        state.metrics.rate_limited_challenge();
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(serde_json::json!({ "error": "rate limited" })),
        )
            .into_response();
    }
    match state.challenges.issue() {
        Some(nonce) => {
            state.metrics.challenges_issued();
            Json(serde_json::json!({ "nonce": nonce })).into_response()
        }
        None => {
            state.metrics.nonce_cap_rejection();
            (
                StatusCode::TOO_MANY_REQUESTS,
                Json(serde_json::json!({ "error": "nonce capacity" })),
            )
                .into_response()
        }
    }
}

async fn ws_upgrade(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: axum::http::HeaderMap,
    ws: WebSocketUpgrade,
) -> Result<Response, StatusCode> {
    if !state.limits.ws.check(addr.ip()) {
        state.metrics.rate_limited_ws();
        return Err(StatusCode::TOO_MANY_REQUESTS);
    }
    if *state.shutdown.borrow() {
        return Err(StatusCode::SERVICE_UNAVAILABLE); // draining (AUDIT F9)
    }

    let hdr = |name: &str| {
        headers
            .get(name)
            .and_then(|v| v.to_str().ok())
            .map(|s| s.to_string())
            .unwrap_or_default()
    };

    let device = hdr("x-karga-device");
    let nonce = hdr("x-karga-nonce");
    let sig = hdr("x-karga-sig");

    let conn = state.metrics.next_conn_id();
    let fp = device_fingerprint(&device);
    let devices = state.devices.current();
    // X1-C: the compressed leg is offered by the app and agreed here, once, for
    // the whole session. No header (every app build before X1-C, and any app that
    // does not know the capability) means the splice stays verbatim.
    let leg = Leg::from_header(
        headers
            .get(compress::HEADER)
            .and_then(|v| v.to_str().ok()),
    );

    let mut verdict = verify(&devices, &state.challenges, &device, &nonce, &sig);
    if verdict == Err("device not paired") {
        // The allowlist poll runs every few seconds; a device paired moments
        // ago may be on disk but not yet in memory (field: rejected 44 ms
        // after /pair, reloaded 418 ms later). Re-read before refusing.
        if let Ok(keys) = crate::config::load_raw_devices(&state.config_file) {
            if keys.len() != devices.len() || keys.iter().zip(devices.iter()).any(|(a, b)| a != b) {
                tracing::info!(
                    devices = keys.len(),
                    "allowlist refreshed on unknown device"
                );
                state.devices.replace(keys);
                verdict = verify(
                    &state.devices.current(),
                    &state.challenges,
                    &device,
                    &nonce,
                    &sig,
                );
            }
        }
    }

    match verdict {
        Ok(()) => {
            state.metrics.handshakes_accepted();
            tracing::info!(conn, device = %fp, ip = %addr.ip(), leg = leg.label(), "session open");
            state.activity.seen(&fp, crate::pairing::unix_now());
            let upstream_url = state.cfg.upstream_url();
            let idle = Duration::from_secs(state.cfg.idle_timeout_secs);
            let st = state.clone();
            // Counted from here, before the 101 goes out: once it has, the
            // session belongs to its own task and nothing else tracks it.
            let active = ActiveGuard::new(state.metrics.clone());
            Ok(ws
                .max_message_size(MAX_MESSAGE_BYTES) // AUDIT F3
                .on_upgrade(move |socket| {
                    proxy(socket, upstream_url, idle, conn, fp, leg, st, active)
                }))
        }
        Err(reason) => {
            state.metrics.handshakes_rejected();
            tracing::warn!(conn, device = %fp, ip = %addr.ip(), reason, "handshake rejected");
            Err(StatusCode::UNAUTHORIZED)
        }
    }
}

/// Log fingerprint of a device given its base64 header value — computed over
/// the DECODED key bytes so it matches the `pair`/`list` fingerprints (it used
/// to hash the base64 text, which made one phone look like two devices).
/// N12: the push state file keys on this (push-wake contract §1).
pub fn device_fingerprint(device_b64: &str) -> String {
    use base64::engine::general_purpose::STANDARD as B64;
    use base64::Engine;
    match B64.decode(device_b64.trim()) {
        Ok(bytes) => fingerprint(&bytes),
        Err(_) => fingerprint(device_b64.as_bytes()),
    }
}

// ── QR pairing join (Karga pairing contract v1) ───────────────────────────

/// Tail of the Karga join route (`/v1/pair`), reached only after proof of possession:
/// consume the one-shot session, check the name, admit the device, answer.
async fn finish_join(
    state: &AppState,
    addr: SocketAddr,
    name: &str,
    pubkey: &str,
    nonce: &str,
) -> Response {
    // One-shot session: wrong/absent nonce → 404; expired → 410.
    let session = match state.pairing.take(&nonce) {
        Ok(s) => s,
        Err(crate::pairing::TakeError::NotFound) => {
            state.metrics.pair_rejected();
            return pair_error(StatusCode::NOT_FOUND, "no pairing session for this nonce");
        }
        Err(crate::pairing::TakeError::Expired) => {
            state.metrics.pair_rejected();
            state
                .pairing
                .write_result(&nonce, "rejected", None, Some("session expired"));
            return pair_error(StatusCode::GONE, "pairing session expired");
        }
    };
    if session.name != name {
        state.metrics.pair_rejected();
        return pair_error(
            StatusCode::BAD_REQUEST,
            "name does not match the pairing session",
        );
    }

    match crate::cli::admit_device(&state.config_file, &name, &pubkey) {
        Ok(fp) => {
            state.metrics.pair_accepted();
            // Make the new key live now, not at the next poll tick.
            if let Ok(keys) = crate::config::load_raw_devices(&state.config_file) {
                state.devices.replace(keys);
            }
            tracing::info!(device = %fp, name = %name, ip = %addr.ip(), "device paired via QR");
            state.activity.paired(&fp, crate::pairing::unix_now());
            state.pairing.write_result(&nonce, "ok", Some(&fp), None);
            Json(serde_json::json!({ "ok": true, "fingerprint": fp })).into_response()
        }
        Err(e) => {
            state.metrics.pair_rejected();
            let msg = format!("{e:#}");
            state
                .pairing
                .write_result(&nonce, "rejected", None, Some(&msg));
            let code = if msg.contains("already paired") {
                StatusCode::CONFLICT
            } else {
                StatusCode::INTERNAL_SERVER_ERROR
            };
            pair_error(code, &msg)
        }
    }
}

/// POST /v1/pair — Karga pairing contract v1 (docs/contracts/karga-pairing.md §4).
/// Versioned body `{v:1, name, pubkey_b64, nonce_b64, sig_b64}`; the signature
/// domain is `karga-pair-v1` and the nonce is 43-character base64url. The legacy
/// `/pair` route is removed (KARGA-CUT2).
async fn pair_join_v1(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    body: axum::body::Bytes,
) -> Response {
    if !state.limits.pair.check(addr.ip()) {
        state.metrics.rate_limited_pair();
        return pair_error(StatusCode::TOO_MANY_REQUESTS, "rate limited");
    }
    let payload: serde_json::Value = match serde_json::from_slice(&body) {
        Ok(v) => v,
        Err(_) => {
            state.metrics.pair_rejected();
            return pair_error(StatusCode::BAD_REQUEST, "body is not JSON");
        }
    };
    // Contract §4 step 2: the version is checked before any other field.
    if payload.get("v").and_then(|v| v.as_u64()) != Some(1) {
        state.metrics.pair_rejected();
        return pair_error(StatusCode::BAD_REQUEST, "unsupported contract version");
    }
    let field = |k: &str| {
        payload
            .get(k)
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string()
    };
    let (name, pubkey, nonce, sig) = (
        field("name"),
        field("pubkey_b64"),
        field("nonce_b64"),
        field("sig_b64"),
    );
    // Contract §4 step 3: shape before any cryptography.
    if let Err(reason) = crate::pairing::validate_karga_join(&name, &pubkey, &nonce, &sig) {
        state.metrics.pair_rejected();
        return pair_error(StatusCode::BAD_REQUEST, &reason.to_string());
    }
    let vk = match crate::config::parse_key(&pubkey) {
        Ok(vk) => vk,
        Err(e) => {
            state.metrics.pair_rejected();
            return pair_error(StatusCode::BAD_REQUEST, &format!("bad pubkey: {e:#}"));
        }
    };
    // Contract §4 step 4: proof of possession before the offered key is trusted.
    if let Err(reason) = crate::auth::verify_karga_possession(&vk, &nonce, &sig) {
        state.metrics.pair_rejected();
        state
            .pairing
            .write_result(&nonce, "rejected", None, Some(reason));
        return pair_error(StatusCode::UNAUTHORIZED, reason);
    }
    finish_join(&state, addr, &name, &pubkey, &nonce).await
}


fn pair_error(status: StatusCode, error: &str) -> Response {
    (status, Json(serde_json::json!({ "error": error }))).into_response()
}

// ── N12: per-device live-session tracking (observer suppression) ─────────

/// Live `/ws` client sessions per device fingerprint. The observer's
/// suppression is exact, not heuristic (R4c §2.6): a trigger pushes only
/// while the sidecar has ZERO live proxied connections for the device —
/// while the phone is connected it received the same frame live.
#[derive(Clone, Default)]
pub struct LiveDevices {
    inner: std::sync::Arc<std::sync::Mutex<std::collections::HashMap<String, u64>>>,
}

impl LiveDevices {
    /// Live session count for a device fingerprint (0 = suppressed nothing —
    /// pushes are allowed).
    pub fn count(&self, fp: &str) -> u64 {
        self.inner
            .lock()
            .expect("live devices lock")
            .get(fp)
            .copied()
            .unwrap_or(0)
    }

    /// RAII guard: one live session while it lives.
    pub(crate) fn guard(&self, fp: &str) -> LiveGuard {
        let mut g = self.inner.lock().expect("live devices lock");
        *g.entry(fp.to_string()).or_insert(0) += 1;
        drop(g);
        LiveGuard {
            inner: self.inner.clone(),
            fp: fp.to_string(),
        }
    }
}

pub(crate) struct LiveGuard {
    pub(crate) inner: std::sync::Arc<std::sync::Mutex<std::collections::HashMap<String, u64>>>,
    pub(crate) fp: String,
}

impl Drop for LiveGuard {
    fn drop(&mut self) {
        let mut g = self.inner.lock().expect("live devices lock");
        match g.get_mut(&self.fp) {
            Some(n) if *n <= 1 => {
                g.remove(&self.fp);
            }
            Some(n) => *n -= 1,
            None => {}
        }
    }
}

// ── karga #23: one socket per phone ────────────────────────────────────────

/// The socket each phone has now. A phone closes its old socket before it opens a new one (the app's
/// ConnectionOwner), but the old session can outlive that moment here: a close handshake is bounded, not
/// instant, and a phone whose network died without a close leaves a session behind until the idle timeout.
/// So the server settles it itself: a socket that authenticates ends the socket the phone had, and dials
/// Hermes only once that one has ended. Hermes never has two sockets of one phone, and a session left behind
/// is gone the moment the phone returns.
#[derive(Clone, Default)]
pub struct DeviceSockets {
    inner: std::sync::Arc<std::sync::Mutex<std::collections::HashMap<String, Arc<DeviceSocket>>>>,
}

/// One phone socket's handles: the id `/health` and the logs name, what tears its pumps down, and what says
/// it has ended.
struct DeviceSocket {
    conn: u64,
    teardown: watch::Sender<bool>,
    ended: watch::Receiver<bool>,
}

impl DeviceSockets {
    /// Makes `socket` the phone's socket. The one it replaces, if any, is returned, to be ended.
    fn set(&self, fp: &str, socket: Arc<DeviceSocket>) -> Option<Arc<DeviceSocket>> {
        self.inner
            .lock()
            .expect("device sockets lock")
            .insert(fp.to_owned(), socket)
    }

    /// Forgets the phone's socket, when it is still this one.
    fn clear(&self, fp: &str, conn: u64) {
        let mut sockets = self.inner.lock().expect("device sockets lock");
        if sockets.get(fp).is_some_and(|socket| socket.conn == conn) {
            sockets.remove(fp);
        }
    }

    /// Ends the phone's previous socket and waits, bounded, for it to have ended. False when it did not in
    /// time: the phone's new socket goes on either way, for a session wedged in its close never holds it.
    async fn settle(&self, previous: &DeviceSocket) -> bool {
        let _ = previous.teardown.send(true);
        let mut ended = previous.ended.clone();
        let waited = tokio::time::timeout(SEND_GRACE, ended.wait_for(|ended| *ended)).await;
        waited.is_ok()
    }
}

/// Set down when a session's task ends: the phone's socket is forgotten when it is still this one, and a
/// session waiting for this one to end goes on.
struct SocketReg {
    sockets: DeviceSockets,
    fp: String,
    conn: u64,
    ended: watch::Sender<bool>,
}

impl Drop for SocketReg {
    fn drop(&mut self) {
        self.sockets.clear(&self.fp, self.conn);
        let _ = self.ended.send(true);
    }
}

// ── Connection lifecycle ────────────────────────────────────────────────────

/// RAII gauge: one active connection while this guard lives. It owns its
/// handle so the handshake can start it and hand it to the session's task
/// (an `on_upgrade` callback is `'static`): the session counts from the
/// moment its upgrade is accepted, not from the task's first poll. The
/// shutdown drain (runtime.rs) relies on that — a session not yet counted
/// is a session the drain would not wait for.
struct ActiveGuard(Arc<Metrics>);

impl ActiveGuard {
    fn new(m: Arc<Metrics>) -> Self {
        m.conn_opened();
        Self(m)
    }
}

impl Drop for ActiveGuard {
    fn drop(&mut self) {
        self.0.conn_closed();
    }
}

async fn close_client_with(client: WebSocket, code: u16, reason: &'static str) {
    let (mut cs, _) = client.split();
    let frame = CloseFrame {
        code,
        reason: Cow::Borrowed(reason),
    };
    let _ = tokio::time::timeout(SEND_GRACE, cs.send(Message::Close(Some(frame)))).await;
}

#[allow(clippy::too_many_arguments)]
async fn proxy(
    client: WebSocket,
    upstream_url: String,
    idle: Duration,
    conn: u64,
    device: String,
    leg: Leg,
    state: Arc<AppState>,
    // Started by the handshake that accepted this session; it ends here.
    _active: ActiveGuard,
) {
    // N12: this device counts as live (observer suppression) for exactly as
    // long as the proxied connection lives.
    let _live = state.live.guard(&device);
    let started = Instant::now();
    let mut shutdown_rx = state.shutdown.subscribe();
    // BRIEF "Link stability": counted from the moment the session's task starts, upstream dial
    // included, so a connect that hangs is on /health too; the row leaves with this task.
    let live = state.live_conns.insert(conn, &device);
    let _live_reg = LiveReg {
        registry: state.live_conns.clone(),
        conn,
    };

    // karga #23: one socket per phone. This socket's first act is to end the one the phone had, made before
    // the dial because the teardown channel is what ends it; Hermes is dialled only once it has ended.
    let (td_tx, td_up) = watch::channel(false);
    let td_down = td_tx.subscribe();
    let (ended_tx, ended_rx) = watch::channel(false);
    let previous = state.sockets.set(
        &device,
        Arc::new(DeviceSocket {
            conn,
            teardown: td_tx.clone(),
            ended: ended_rx,
        }),
    );
    let _socket_reg = SocketReg {
        sockets: state.sockets.clone(),
        fp: device.clone(),
        conn,
        ended: ended_tx,
    };
    if let Some(old) = previous {
        let settled = state.sockets.settle(&old).await;
        tracing::info!(
            conn,
            device = %device,
            old_conn = old.conn,
            settled,
            "a new socket of this phone ended the previous one"
        );
    }

    // Raced with SIGTERM during the upgrade handshake — don't even dial.
    if *shutdown_rx.borrow_and_update() {
        close_client_with(client, CLOSE_SHUTDOWN, "sidecar shutting down").await;
        tracing::info!(
            conn,
            device = %device,
            to_client_reason = ?EndReason::Shutdown,
            dur_ms = started.elapsed().as_millis() as u64,
            "session ended"
        );
        return;
    }

    match tokio_tungstenite::connect_async_with_config(
        upstream_url,
        // F3-b (B6, docs/QA.md): cap the upstream leg's buffered messages at
        // the same 16 MiB as the client leg — tungstenite defaults to 64 MiB,
        // letting a fragmented oversized dashboard message through.
        Some(TsWsConfig {
            max_message_size: Some(MAX_MESSAGE_BYTES),
            ..Default::default()
        }),
        true, // TCP_NODELAY on the loopback leg
    )
    .await
    {
        Ok((upstream, _resp)) => {
            let (us, ur) = upstream.split();
            let (cs, cr) = client.split();
            // The live counters are kept where each frame is read, so the pumps stay as they are.
            let live_up = live.clone();
            let cr = cr.inspect(move |item| {
                if let Ok(m) = item {
                    live_up.note_message(Dir::Up, m);
                }
            });
            let live_down = live.clone();
            let ur = ur.inspect(move |item| {
                if let Ok(m) = item {
                    live_down.note_tm(Dir::Down, m);
                }
            });
            let shut_up = shutdown_rx.clone();
            let shut_down = shutdown_rx;
            let (answer_tx, answer_rx) = mpsc::channel(ANSWERS_IN_FLIGHT);
            // What the upstream leg sends Hermes back for the phone's leg (`wire.rs`: an answer sent again).
            let (retry_tx, retry_rx) = mpsc::channel(RETRIES_IN_FLIGHT);
            // What this socket learned of Hermes lives with this socket (`wire.rs`).
            let wire = Arc::new(std::sync::Mutex::new(crate::wire::Wire::new(state.wire.clone())));
            let wire_up = wire.clone();
            // The last to ask it: the session's end line says which Hermes this socket spoke to.
            let wire_log = wire.clone();

            let up = async {
                let r = pump_up(
                    ur, cs, td_up, shut_up, idle, leg, answer_rx, retry_tx, wire_up,
                )
                .await;
                let _ = td_tx.send(true); // bound the other direction (AUDIT F3)
                r
            };
            let down = async {
                // The bots are read per frame: a frame that names a bot the server has just stopped offering
                // is refused from that moment (karga-dev #14).
                let r = pump_down(
                    cr,
                    us,
                    td_down,
                    shut_down,
                    idle,
                    leg,
                    &state.bots,
                    answer_tx,
                    retry_rx,
                    wire,
                )
                .await;
                let _ = td_tx.send(true);
                r
            };
            let pumps = async { tokio::join!(up, down) };
            // The sampler lives exactly as long as the pumps: it never ends on its own, so the
            // select below is the join, and dropping it is its exit.
            let ((to_client_reason, s_down), (to_upstream_reason, s_up)) = tokio::select! {
                r = pumps => r,
                () = sample_live(live.clone()) => unreachable!("the sampler ends only when dropped"),
            };

            // The window the sampler did not get to close (under a second long, so its count is a
            // floor): a short flood still gets its line, and the ended line its peak.
            let last = live.sample();
            if last.up_burst() {
                log_burst(&live, &last);
            }

            state.metrics.add_down(s_down.frames, s_down.bytes); // upstream→client
            state.metrics.add_up(s_up.frames, s_up.bytes); // client→upstream
            let up_peak = live.snapshot(Dir::Up).peak;
            let down_peak = live.snapshot(Dir::Down).peak;
            tracing::info!(
                conn,
                device = %device,
                hermes = ?wire_log.lock().unwrap_or_else(std::sync::PoisonError::into_inner).dialect(),
                to_client_reason = ?to_client_reason,
                to_upstream_reason = ?to_upstream_reason,
                frames_up = s_up.frames,
                bytes_up = s_up.bytes,
                frames_down = s_down.frames,
                bytes_down = s_down.bytes,
                up_peak_fps = up_peak,
                down_peak_fps = down_peak,
                dur_ms = started.elapsed().as_millis() as u64,
                "session ended"
            );
        }
        Err(e) => {
            state.metrics.upstream_connect_failure();
            // AUDIT F7.4: category only — the error's Display may embed the
            // token-carrying upgrade URL.
            tracing::error!(
                conn,
                kind = upstream_err_kind(&e),
                "upstream connect failed"
            );
            close_client_with(client, CLOSE_UPSTREAM_UNAVAILABLE, "upstream unavailable").await;
        }
    }
}

// ── Tests ───────────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;
    use base64::engine::general_purpose::STANDARD as B64;
    use base64::Engine;
    use ed25519_dalek::{Signer, SigningKey};
    use futures_util::{SinkExt, StreamExt};
    use futures_util::stream;

    /// A socket's wire step that has not seen `gateway.ready`: every frame passes as it came.
    fn fresh_wire() -> Arc<std::sync::Mutex<crate::wire::Wire>> {
        Arc::new(std::sync::Mutex::new(crate::wire::Wire::new(crate::wire::Shared::in_memory())))
    }
    use std::convert::Infallible;
    use std::io;
    use std::pin::Pin;
    use std::task::{Context, Poll};
    use tokio::net::TcpListener;
    use tokio::sync::mpsc;
    use tokio_tungstenite::tungstenite::client::IntoClientRequest;
    use tokio_tungstenite::tungstenite::http::HeaderValue;

    fn watches() -> (
        (watch::Sender<bool>, watch::Receiver<bool>),
        (watch::Sender<bool>, watch::Receiver<bool>),
    ) {
        (watch::channel(false), watch::channel(false))
    }

    fn axum_frame(code: u16, reason: &str) -> Message {
        Message::Close(Some(CloseFrame {
            code,
            reason: Cow::Owned(reason.to_string()),
        }))
    }

    fn ts_frame(code: u16, reason: &str) -> TM {
        TM::Close(Some(TsCloseFrame {
            code: TsCloseCode::from(code),
            reason: Cow::Owned(reason.to_string()),
        }))
    }

    /// A transcript-shaped payload well past the compression floor.
    fn big_text(len: usize) -> TM {
        let mut s = String::from("{\"messages\":[");
        while s.len() < len {
            s.push_str("{\"role\":\"user\",\"text\":\"a real sentence from the chat\"},");
        }
        s.push_str("]}");
        TM::Text(s)
    }

    fn text_of(m: &TM) -> String {
        match m {
            TM::Text(t) => t.to_string(),
            other => panic!("expected a text frame, got {other:?}"),
        }
    }

    #[test]
    fn a_leg_that_never_negotiated_splices_every_frame_verbatim() {
        // The old-app path: no capability header, so nothing may change — this is
        // the "an old app build must still connect" guarantee at frame level.
        let big = big_text(4000);
        assert_eq!(text_of(&compress_for_client(big.clone(), Leg::Off)), text_of(&big));
        let plain = TM::Text("hi".into());
        assert_eq!(text_of(&compress_for_client(plain, Leg::Off)), "hi");
        let packed = compress::gzip(b"{\"a\":1}").expect("gzip");
        let m = expand_from_client(Message::Binary(packed.clone()), Leg::Off);
        assert!(matches!(m, Message::Binary(b) if b == packed));
    }

    #[test]
    fn a_negotiated_leg_carries_big_text_as_gzipped_binary_and_back() {
        let big = big_text(50_000);
        let original = text_of(&big);
        let out = compress_for_client(big, Leg::Gzip1);
        let packed = match &out {
            TM::Binary(b) => b.clone(),
            other => panic!("a 50 KB text frame must ride as binary, got {other:?}"),
        };
        assert!(compress::is_gzip(&packed));
        assert!(
            packed.len() * 4 < original.len(),
            "compression must actually win: {} vs {}",
            packed.len(),
            original.len()
        );
        // …and the dashboard gets exactly the frame it sent.
        match expand_from_client(Message::Binary(packed), Leg::Gzip1) {
            Message::Text(t) => assert_eq!(t, original),
            other => panic!("the upstream must see text, got {other:?}"),
        }
    }

    #[test]
    fn frames_below_the_floor_stay_text_on_a_compressed_leg() {
        // A streaming chat is mostly small deltas; framing overhead would make
        // these bigger, and CPU is not free on a phone either.
        let small = TM::Text("{\"t\":\"delta\"}".into());
        assert_eq!(text_of(&compress_for_client(small.clone(), Leg::Gzip1)), text_of(&small));
        assert!(compress::MIN_BYTES >= 1024, "the floor must stay off the deltas");
    }

    #[test]
    fn an_uncompressed_client_frame_is_not_mistaken_for_one() {
        // Text and honest binary both pass a compressed leg untouched.
        let text = Message::Text("{\"jsonrpc\":\"2.0\"}".into());
        assert!(matches!(expand_from_client(text.clone(), Leg::Gzip1), Message::Text(_)));
        let binary = Message::Binary(b"{\"binary\":true}".to_vec());
        assert!(matches!(
            expand_from_client(binary.clone(), Leg::Gzip1),
            Message::Binary(_)
        ));
    }

    #[test]
    fn a_frame_that_will_not_inflate_is_forwarded_not_fatal() {
        // One bad frame must not take V's chat down: it goes upstream as it came
        // and the gateway's own protocol error path answers for it.
        let junk = Message::Binary(vec![0x1f, 0x8b, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0xff, 0xfe]);
        match expand_from_client(junk.clone(), Leg::Gzip1) {
            Message::Binary(b) => assert_eq!(b, vec![0x1f, 0x8b, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0xff, 0xfe]),
            other => panic!("a broken gzip frame must pass through as binary, got {other:?}"),
        }
    }

    #[test]
    fn an_inflating_bomb_is_refused_and_left_as_binary() {
        // Past the message ceiling the sidecar never expands it — client or no
        // client, the leg's memory bound holds (AUDIT F3).
        let bomb = compress::gzip(&vec![0u8; MAX_MESSAGE_BYTES + (1 << 20)]).expect("gzip");
        match expand_from_client(Message::Binary(bomb.clone()), Leg::Gzip1) {
            Message::Binary(b) => assert_eq!(b, bomb, "over the ceiling: forward, do not inflate"),
            other => panic!("a bomb must not be inflated, got {other:?}"),
        }
    }

    /// No frame was refused: the answers channel stays empty.
    fn no_answers() -> mpsc::Receiver<TM> {
        mpsc::channel(1).1
    }

    /// Where refusals would go; these tests' frames are never refused.
    fn answer_sink() -> mpsc::Sender<TM> {
        mpsc::channel(1).0
    }

    /// Nothing for the phone's leg to send back to Hermes; these tests' frames bring no retry.
    fn no_retries() -> mpsc::Receiver<TM> {
        mpsc::channel(1).1
    }

    /// Where a retried answer would go; these tests bring none (a closed channel is logged, not fatal).
    fn retry_sink() -> mpsc::Sender<TM> {
        mpsc::channel(1).0
    }

    fn drain<T>(rx: &mut mpsc::UnboundedReceiver<T>) -> Vec<T> {
        std::iter::from_fn(|| rx.try_recv().ok()).collect()
    }

    /// Test-only adapter: a tokio unbounded sender as a `Sink`. (tokio's
    /// mpsc Sink impls were removed in 1.x and futures' channel would be a
    /// new dependency — 20 lines win, AUDIT B2 "no new deps".)
    struct ChannelSink<T>(mpsc::UnboundedSender<T>);

    impl<T> Sink<T> for ChannelSink<T> {
        type Error = Infallible;
        fn poll_ready(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<Result<(), Infallible>> {
            Poll::Ready(Ok(()))
        }
        fn start_send(self: Pin<&mut Self>, item: T) -> Result<(), Infallible> {
            self.0.send(item).expect("test receiver stays alive");
            Ok(())
        }
        fn poll_flush(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<Result<(), Infallible>> {
            Poll::Ready(Ok(()))
        }
        fn poll_close(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<Result<(), Infallible>> {
            Poll::Ready(Ok(()))
        }
    }

    // ── F1: frame mapping ──────────────────────────────────────────────

    #[test]
    fn upstream_to_client_matrix() {
        assert!(
            matches!(upstream_to_client(TM::Text("hi".into())), Some(Message::Text(t)) if t == "hi")
        );
        assert!(
            matches!(upstream_to_client(TM::Binary(vec![1, 2])), Some(Message::Binary(b)) if b == vec![1, 2])
        );
        assert!(upstream_to_client(TM::Ping(vec![])).is_none());
        assert!(upstream_to_client(TM::Pong(vec![])).is_none());
        // Close codes+reasons relayed verbatim — incl. the dashboard's gates.
        match upstream_to_client(ts_frame(4401, "auth")) {
            Some(Message::Close(Some(f))) => {
                assert_eq!(f.code, 4401);
                assert_eq!(&*f.reason, "auth");
            }
            other => panic!("expected close frame, got {other:?}"),
        }
        assert!(matches!(
            upstream_to_client(TM::Close(None)),
            Some(Message::Close(None))
        ));
    }

    #[test]
    fn client_to_upstream_matrix() {
        assert!(
            matches!(client_to_upstream(axum_frame_text("yo")), Some(TM::Text(t)) if t == "yo")
        );
        assert!(
            matches!(client_to_upstream(Message::Binary(vec![3])), Some(TM::Binary(b)) if b == vec![3])
        );
        assert!(client_to_upstream(Message::Ping(vec![])).is_none());
        assert!(client_to_upstream(Message::Pong(vec![])).is_none());
        match client_to_upstream(axum_frame(1008, "policy")) {
            Some(TM::Close(Some(f))) => {
                assert_eq!(u16::from(f.code), 1008);
                assert_eq!(&*f.reason, "policy");
            }
            other => panic!("expected close frame, got {other:?}"),
        }
        assert!(matches!(
            client_to_upstream(Message::Close(None)),
            Some(TM::Close(None))
        ));
    }

    fn axum_frame_text(t: &str) -> Message {
        Message::Text(t.to_string())
    }

    // ── F2: close-code table ───────────────────────────────────────────

    #[test]
    fn sidecar_never_uses_dashboard_close_range() {
        for r in [
            EndReason::IdleTimeout,
            EndReason::UpstreamLost,
            EndReason::ClientGone,
            EndReason::ForwardedClose,
            EndReason::TornDown,
            EndReason::Shutdown,
        ] {
            if let Some(f) = client_close(r) {
                assert!(
                    !(4400..=4499).contains(&f.code),
                    "{r:?} → client code {}",
                    f.code
                );
            }
            if let Some(TM::Close(Some(f))) = upstream_close(r) {
                assert!(
                    !(4400..=4499).contains(&u16::from(f.code)),
                    "{r:?} → upstream code {}",
                    f.code
                );
            }
        }
    }

    #[test]
    fn close_code_table() {
        let codes = |r| client_close(r).map(|f| (f.code, f.reason.to_string()));
        assert_eq!(
            codes(EndReason::UpstreamLost),
            Some((1011, "upstream lost".into()))
        );
        assert_eq!(
            codes(EndReason::IdleTimeout),
            Some((1001, "idle timeout".into()))
        );
        assert_eq!(
            codes(EndReason::TornDown),
            Some((1001, "connection ended".into()))
        );
        assert_eq!(
            codes(EndReason::Shutdown),
            Some((1001, "sidecar shutting down".into()))
        );
        // Nothing usefully to send in these cases (already relayed / peer dead).
        assert!(client_close(EndReason::ForwardedClose).is_none());
        assert!(client_close(EndReason::ClientGone).is_none());
        assert!(upstream_close(EndReason::ForwardedClose).is_none());
        assert!(upstream_close(EndReason::UpstreamLost).is_none());
    }

    #[test]
    fn max_message_bytes_is_16mib() {
        assert_eq!(MAX_MESSAGE_BYTES, 16 * 1024 * 1024);
    }

    #[test]
    fn upstream_error_kinds_are_safe_categories() {
        assert_eq!(upstream_err_kind(&TsError::Utf8), "utf8");
        assert_eq!(
            upstream_err_kind(&TsError::Io(io::Error::new(
                io::ErrorKind::BrokenPipe,
                "boom"
            ))),
            "io"
        );
        assert_eq!(upstream_err_kind(&TsError::ConnectionClosed), "closed");
    }

    // ── F1/F3: pumps ───────────────────────────────────────────────────

    #[tokio::test]
    async fn pump_up_forwards_and_propagates_close() {
        let ((_, td), (_, sd)) = watches();
        let (tx, mut rx) = mpsc::unbounded_channel();
        let src = stream::iter(vec![
            Ok::<TM, io::Error>(TM::Text("hello".to_string())),
            Ok(TM::Ping(vec![0u8; 8])),
            Ok(TM::Binary(vec![9])),
            Ok(ts_frame(4403, "chat disabled")),
        ]);
        let (reason, stats) = pump_up(
            src,
            ChannelSink(tx),
            td,
            sd,
            Duration::from_secs(60),
            Leg::Off,
            no_answers(),
            retry_sink(),
            fresh_wire(),
        )
        .await;
        assert_eq!(reason, EndReason::ForwardedClose);
        assert_eq!(stats.frames, 3); // ping dropped
        assert_eq!(stats.bytes, "hello".len() as u64 + 1);
        let got = drain(&mut rx);
        assert!(matches!(&got[0], Message::Text(t) if t == "hello"));
        assert!(matches!(&got[1], Message::Binary(b) if b == &vec![9]));
        match &got[2] {
            Message::Close(Some(f)) => {
                assert_eq!(f.code, 4403); // dashboard gate code relayed (F1)
                assert_eq!(&*f.reason, "chat disabled");
            }
            o => panic!("expected 4403 close, got {o:?}"),
        }
        assert_eq!(got.len(), 3); // no extra sidecar close after a relayed one
    }

    #[tokio::test(start_paused = true)]
    async fn pump_up_idle_timeout_closes_with_reason() {
        let ((_, td), (_, sd)) = watches();
        let (tx, mut rx) = mpsc::unbounded_channel();
        let src = stream::pending::<Result<TM, io::Error>>();
        let (reason, _) = pump_up(
            src,
            ChannelSink(tx),
            td,
            sd,
            Duration::from_secs(300),
            Leg::Off,
            no_answers(),
            retry_sink(),
            fresh_wire(),
        )
        .await;
        assert_eq!(reason, EndReason::IdleTimeout);
        let got = drain(&mut rx);
        match &got[..] {
            [Message::Close(Some(f))] => {
                assert_eq!(f.code, 1001);
                assert_eq!(&*f.reason, "idle timeout");
            }
            o => panic!("expected one idle close, got {o:?}"),
        }
    }

    #[tokio::test]
    async fn pump_teardown_breaks_blocked_read() {
        let ((td_tx, td), (_, sd)) = watches();
        let (tx, mut rx) = mpsc::unbounded_channel();
        let src = stream::pending::<Result<TM, io::Error>>();
        let handle = tokio::spawn(pump_up(
            src,
            ChannelSink(tx),
            td,
            sd,
            Duration::from_secs(3600),
            Leg::Off,
            no_answers(),
            retry_sink(),
            fresh_wire(),
        ));
        tokio::time::sleep(Duration::from_millis(10)).await;
        td_tx.send(true).expect("teardown send");
        let (reason, _) = tokio::time::timeout(Duration::from_secs(1), handle)
            .await
            .expect("teardown must bound a blocked read")
            .expect("task join");
        assert_eq!(reason, EndReason::TornDown);
        let got = drain(&mut rx);
        match &got[..] {
            [Message::Close(Some(f))] => assert_eq!(&*f.reason, "connection ended"),
            o => panic!("expected teardown close, got {o:?}"),
        }
    }

    /// A sink whose readiness never comes — like a wedged TCP peer.
    struct StuckSink;

    impl Sink<Message> for StuckSink {
        type Error = io::Error;
        fn poll_ready(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<Result<(), io::Error>> {
            Poll::Pending
        }
        fn start_send(self: Pin<&mut Self>, _: Message) -> Result<(), io::Error> {
            Ok(())
        }
        fn poll_flush(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<Result<(), io::Error>> {
            Poll::Pending
        }
        fn poll_close(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<Result<(), io::Error>> {
            Poll::Pending
        }
    }

    /// A sink that errors immediately — like a gone TCP peer.
    struct FailSink;

    impl Sink<Message> for FailSink {
        type Error = io::Error;
        fn poll_ready(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<Result<(), io::Error>> {
            Poll::Ready(Err(io::Error::new(io::ErrorKind::BrokenPipe, "gone")))
        }
        fn start_send(self: Pin<&mut Self>, _: Message) -> Result<(), io::Error> {
            Ok(())
        }
        fn poll_flush(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<Result<(), io::Error>> {
            Poll::Ready(Err(io::Error::new(io::ErrorKind::BrokenPipe, "gone")))
        }
        fn poll_close(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<Result<(), io::Error>> {
            Poll::Ready(Err(io::Error::new(io::ErrorKind::BrokenPipe, "gone")))
        }
    }

    #[tokio::test]
    async fn pump_up_send_stall_is_bounded_by_teardown() {
        let ((td_tx, td), (_, sd)) = watches();
        let src = stream::iter(vec![Ok::<TM, io::Error>(TM::Text("x".to_string()))]);
        let handle = tokio::spawn(pump_up(
            src,
            StuckSink,
            td,
            sd,
            Duration::from_secs(3600),
            Leg::Off,
            no_answers(),
            retry_sink(),
            fresh_wire(),
        ));
        tokio::time::sleep(Duration::from_millis(10)).await;
        td_tx.send(true).expect("teardown send");
        // The epilogue close-send against a stuck sink takes the full SEND_GRACE —
        // that's the bound working as designed; give it grace + slack.
        let (reason, stats) = tokio::time::timeout(SEND_GRACE + Duration::from_secs(1), handle)
            .await
            .expect("teardown must bound a stuck send")
            .expect("task join");
        assert_eq!(reason, EndReason::TornDown);
        assert_eq!(stats.frames, 1); // counted before the aborted send
    }

    #[tokio::test]
    async fn pump_up_dead_peer_send_reports_client_gone() {
        let ((_, td), (_, sd)) = watches();
        let src = stream::iter(vec![Ok::<TM, io::Error>(TM::Text("x".to_string()))]);
        let (reason, _) = pump_up(
            src,
            FailSink,
            td,
            sd,
            Duration::from_secs(60),
            Leg::Off,
            no_answers(),
            retry_sink(),
            fresh_wire(),
        )
        .await;
        assert_eq!(reason, EndReason::ClientGone);
    }

    #[tokio::test]
    async fn pump_shutdown_signal_closes_with_shutdown_reason() {
        let ((_, td), (sd_tx, sd)) = watches();
        sd_tx.send(true).expect("shutdown send");
        let (tx, mut rx) = mpsc::unbounded_channel();
        let src = stream::pending::<Result<TM, io::Error>>();
        let (reason, _) = pump_up(
            src,
            ChannelSink(tx),
            td,
            sd,
            Duration::from_secs(3600),
            Leg::Off,
            no_answers(),
            retry_sink(),
            fresh_wire(),
        )
        .await;
        assert_eq!(reason, EndReason::Shutdown);
        let got = drain(&mut rx);
        match &got[..] {
            [Message::Close(Some(f))] => {
                assert_eq!(f.code, 1001);
                assert_eq!(&*f.reason, "sidecar shutting down");
            }
            o => panic!("expected shutdown close, got {o:?}"),
        }
    }

    /// One bot, `default` (tests).
    fn roster(default: &str) -> Arc<crate::bots::Roster> {
        crate::bots::Roster::new(default)
    }

    #[tokio::test]
    async fn pump_down_relays_close_and_drops_ping() {
        let ((_, td), (_, sd)) = watches();
        let (tx, mut rx) = mpsc::unbounded_channel::<TM>();
        let src = stream::iter(vec![
            Ok::<Message, io::Error>(Message::Text(r#"{"id":1,"method":"gateway.ping"}"#.to_string())),
            Ok(Message::Ping(vec![])),
            Ok(axum_frame(1000, "bye")),
        ]);
        let (reason, stats) = pump_down(
            src,
            ChannelSink(tx),
            td,
            sd,
            Duration::from_secs(60),
            Leg::Off,
            &roster("default"),
            answer_sink(),
            no_retries(),
            fresh_wire(),
        )
        .await;
        assert_eq!(reason, EndReason::ForwardedClose);
        assert_eq!(stats.frames, 2); // ping dropped
        let got = drain(&mut rx);
        assert!(matches!(&got[0], TM::Text(t) if t == r#"{"id":1,"method":"gateway.ping"}"#));
        match &got[1] {
            TM::Close(Some(f)) => {
                assert_eq!(u16::from(f.code), 1000);
                assert_eq!(&*f.reason, "bye");
            }
            o => panic!("expected client close relayed, got {o:?}"),
        }
    }

    // ── K68: every frame reaches a bot of this server ───────────────────

    #[tokio::test]
    async fn a_frame_naming_a_bot_goes_up_as_it_came_and_one_naming_another_profile_is_refused() {
        // karga-dev #14: nothing is redirected. This server's one bot is `karga-test`, so `default` is a
        // profile it does not offer (V, 2026-12-13: refuse, as Hermes does).
        let ((_, td), (_, sd)) = watches();
        let (tx, mut rx) = mpsc::unbounded_channel::<TM>();
        let (answer_tx, mut answer_rx) = mpsc::channel(ANSWERS_IN_FLIGHT);
        let frames = [
            r#"{"id":3,"method":"session.create","params":{"profile":"karga-test","source":"karga"}}"#,
            r#"{"id":4,"method":"session.create","params":{"profile":"default","source":"karga"}}"#,
            r#"{"id":5,"method":"session.list","params":{}}"#,
        ];
        let src = stream::iter(
            frames
                .iter()
                .map(|f| Ok::<Message, io::Error>(Message::Text(f.to_string())))
                .collect::<Vec<_>>(),
        );
        let (reason, stats) = pump_down(
            src,
            ChannelSink(tx),
            td,
            sd,
            Duration::from_secs(60),
            Leg::Off,
            &roster("karga-test"),
            answer_tx,
            no_retries(),
            fresh_wire(),
        )
        .await;
        assert_eq!(reason, EndReason::ClientGone);
        assert_eq!(stats.frames, 2, "the refused frame never went upstream");
        let got = drain(&mut rx);
        assert_eq!(
            text_of(&got[0]),
            frames[0],
            "a frame naming a bot is forwarded byte for byte"
        );
        assert_eq!(
            text_of(&got[1]),
            frames[2],
            "and one naming none, which the default bot answers"
        );
        let refused = json_of(
            &answer_rx
                .try_recv()
                .expect("the refusal went to the phone's leg"),
        );
        assert_eq!(refused["id"], 4, "it answers the request it refuses");
        assert_eq!(refused["error"]["code"], 4001);
        assert_eq!(refused["error"]["message"], "profile_mismatch");
    }

    #[tokio::test]
    async fn a_profiles_list_answer_reaches_the_phone_with_the_servers_bots_only() {
        // karga-dev #14: Hermes lists every profile on the machine; the phone gets this server's bots, without
        // their home paths, on either wire (no `gateway.ready` was seen on this socket).
        let ((_, td), (_, sd)) = watches();
        let (up_tx, mut up_rx) = mpsc::unbounded_channel::<TM>();
        let (answer_tx, answer_rx) = mpsc::channel(ANSWERS_IN_FLIGHT);
        let roster = crate::bots::Roster::new("karga");
        roster.learn(&[
            ("default".to_owned(), true),
            ("karga".to_owned(), true),
            ("ops".to_owned(), true),
        ]);
        let wire = Arc::new(std::sync::Mutex::new(crate::wire::Wire::new(
            crate::wire::Shared::in_memory_with(roster.clone()),
        )));
        let ask = r#"{"jsonrpc":"2.0","id":9,"method":"profiles.list","params":{"include_sessions":true}}"#;
        let src = stream::iter(vec![Ok::<Message, io::Error>(Message::Text(
            ask.to_string(),
        ))]);
        pump_down(
            src,
            ChannelSink(up_tx),
            td,
            sd,
            Duration::from_secs(60),
            Leg::Off,
            &roster,
            answer_tx,
            no_retries(),
            wire.clone(),
        )
        .await;
        let asked = drain(&mut up_rx);
        assert_eq!(text_of(&asked[0]), ask, "the request goes up as it came");

        let ((_, td), (_, sd)) = watches();
        let (client_tx, mut client_rx) = mpsc::unbounded_channel::<Message>();
        let row = |name: &str| {
            format!(
                r#"{{"name":"{name}","path":"/home/user/.hermes/profiles/{name}","display_name":"{name}"}}"#
            )
        };
        let answer = format!(
            r#"{{"jsonrpc":"2.0","id":9,"result":{{"profiles":[{},{}],"bot_mode_protocol":true}}}}"#,
            row("maintainer"),
            row("ops")
        );
        let hermes = stream::iter(vec![Ok::<TM, io::Error>(TM::Text(answer))]);
        let (_, _) = pump_up(
            hermes,
            ChannelSink(client_tx),
            td,
            sd,
            Duration::from_secs(60),
            Leg::Off,
            answer_rx,
            retry_sink(),
            wire,
        )
        .await;
        let delivered = drain(&mut client_rx);
        let texts: Vec<String> = delivered
            .iter()
            .filter_map(|m| match m {
                Message::Text(t) => Some(t.as_str().to_owned()),
                _ => None,
            })
            .collect();
        let narrowed: serde_json::Value = serde_json::from_str(&texts[0]).unwrap();
        let names: Vec<&str> = narrowed["result"]["profiles"]
            .as_array()
            .unwrap()
            .iter()
            .map(|r| r["name"].as_str().unwrap())
            .collect();
        assert_eq!(names, ["ops"], "maintainer is no bot of this server, and the default bot was not in Hermes' answer to begin with");
        assert!(
            narrowed["result"]["profiles"][0].get("path").is_none(),
            "no home path reaches the phone"
        );
        assert_eq!(narrowed["result"]["profiles"][0]["display_name"], "ops");
        assert_eq!(narrowed["id"], 9);
    }

    #[tokio::test]
    async fn a_refused_frame_never_reaches_hermes_and_the_phone_gets_the_answer() {
        let ((_, td), (_, sd)) = watches();
        let (up_tx, mut up_rx) = mpsc::unbounded_channel::<TM>();
        let (answer_tx, answer_rx) = mpsc::channel(ANSWERS_IN_FLIGHT);
        let src = stream::iter(vec![
            Ok::<Message, io::Error>(Message::Text(r#"{"id":4,"method":"profiles.create","params":{"name":"x"}}"#.to_string())),
            Ok(Message::Text(r#"{"id":5,"method":"gateway.ping"}"#.to_string())),
        ]);
        let (reason, stats) = pump_down(
            src,
            ChannelSink(up_tx),
            td,
            sd,
            Duration::from_secs(60),
            Leg::Off,
            &roster("work"),
            answer_tx,
            no_retries(),
            fresh_wire(),
        )
        .await;
        assert_eq!(reason, EndReason::ClientGone);
        assert_eq!(stats.frames, 1, "only the ping went upstream");
        let upstream: Vec<TM> = drain(&mut up_rx).into_iter().filter(|m| matches!(m, TM::Text(_))).collect();
        assert_eq!(upstream.len(), 1, "the refused frame never went upstream");
        assert!(text_of(&upstream[0]).contains("gateway.ping"));
        // …and the upstream→phone pump delivers the refusal to the phone.
        let ((_, td), (_, sd)) = watches();
        let (client_tx, mut client_rx) = mpsc::unbounded_channel::<Message>();
        let hermes = stream::iter(Vec::<Result<TM, io::Error>>::new());
        let (_, _) = pump_up(
            hermes,
            ChannelSink(client_tx),
            td,
            sd,
            Duration::from_secs(60),
            Leg::Off,
            answer_rx,
            retry_sink(),
            fresh_wire(),
        )
        .await;
        let delivered = drain(&mut client_rx);
        let answer = delivered
            .iter()
            .find_map(|m| match m {
                Message::Text(t) => serde_json::from_str::<serde_json::Value>(t).ok(),
                _ => None,
            })
            .expect("the phone gets an answer");
        assert_eq!(answer["id"], 4);
        assert_eq!(answer["error"]["code"], 4001);
        assert_eq!(answer["error"]["message"], "profile_mismatch");
    }

    /// `gateway.ready` as Hermes 1.0.0 sends it (synthetic; the skin object is left out).
    const READY_CANONICAL: &str = r#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"change_events":true,"heartbeat":true,"resumed_handshake":true,"session_authority":true}}}"#;

    /// A socket's wire step that has seen a canonical gateway's `gateway.ready`.
    fn canonical_wire() -> Arc<std::sync::Mutex<crate::wire::Wire>> {
        let wire = fresh_wire();
        wire.lock().unwrap().on_hermes_frame(READY_CANONICAL.to_owned());
        wire
    }

    fn json_of(m: &TM) -> serde_json::Value {
        serde_json::from_str(&text_of(m)).expect("json")
    }

    /// The text of a text frame as the phone's leg carries it.
    fn phone_text(m: &Message) -> String {
        match m {
            Message::Text(t) => t.as_str().to_owned(),
            other => panic!("expected a text frame, got {other:?}"),
        }
    }

    #[tokio::test]
    async fn on_the_canonical_wire_a_new_chat_opens_without_the_word_karga_and_the_model_is_answered_here() {
        let ((_, td), (_, sd)) = watches();
        let (up_tx, mut up_rx) = mpsc::unbounded_channel::<TM>();
        let (answer_tx, answer_rx) = mpsc::channel(ANSWERS_IN_FLIGHT);
        let wire = canonical_wire();
        // The profile's model, as a `model.options` reply that passed by taught it.
        wire.lock().unwrap().on_hermes_frame(
            r#"{"jsonrpc":"2.0","id":90,"result":{"model":"example-model","provider":"example-provider","providers":["example-provider"]}}"#.to_owned(),
        );
        let src = stream::iter(vec![
            Ok::<Message, io::Error>(Message::Text(
                r#"{"jsonrpc":"2.0","id":3,"method":"session.create","params":{"source":"karga"}}"#.to_string(),
            )),
            Ok(Message::Text(r#"{"jsonrpc":"2.0","id":4,"method":"config.get","params":{"key":"provider"}}"#.to_string())),
            Ok(Message::Text(ping_text(5))),
        ]);
        let (reason, stats) = pump_down(
            src,
            ChannelSink(up_tx),
            td,
            sd,
            Duration::from_secs(60),
            Leg::Off,
            &roster("default"),
            answer_tx,
            no_retries(),
            wire.clone(),
        )
        .await;
        assert_eq!(reason, EndReason::ClientGone);
        assert_eq!(stats.frames, 2, "the create and the ping went upstream; the model was answered on this side");
        let upstream: Vec<TM> = drain(&mut up_rx).into_iter().filter(|m| matches!(m, TM::Text(_))).collect();
        let create = json_of(&upstream[0]);
        assert_eq!(create["method"], "session.create");
        assert!(create["params"].get("source").is_none(), "{}", create["params"]);
        assert!(create["params"]["request_id"].as_str().is_some_and(|id| id.len() == 36));
        assert!(text_of(&upstream[1]).contains("gateway.ping"));
        // …and the answer reaches the phone through the other pump, after Hermes' own first frame passed.
        let ((_, td), (_, sd)) = watches();
        let (client_tx, mut client_rx) = mpsc::unbounded_channel::<Message>();
        let hermes = stream::iter(vec![Ok::<TM, io::Error>(TM::Text(READY_CANONICAL.to_owned()))]);
        let (_, _) = pump_up(hermes, ChannelSink(client_tx), td, sd, Duration::from_secs(60), Leg::Off, answer_rx, retry_sink(), wire).await;
        let delivered = drain(&mut client_rx);
        // (The close frame that ends the leg is not a text frame.)
        let texts: Vec<String> = delivered
            .iter()
            .filter_map(|m| match m {
                Message::Text(t) => Some(t.as_str().to_owned()),
                _ => None,
            })
            .collect();
        assert!(texts.iter().any(|t| t.contains("gateway.ready")), "Hermes' frame passes as it came");
        let answer: serde_json::Value =
            serde_json::from_str(texts.iter().find(|t| t.contains("\"result\"")).expect("the model's answer")).unwrap();
        assert_eq!(answer["id"], 4);
        assert_eq!(answer["result"]["model"], "example-model");
        assert_eq!(answer["result"]["provider"], "example-provider");
    }

    #[tokio::test]
    async fn the_wire_step_reads_what_hermes_sends_and_leaves_the_rest_as_it_came() {
        let ((_, td), (_, sd)) = watches();
        let (client_tx, mut client_rx) = mpsc::unbounded_channel::<Message>();
        let wire = canonical_wire();
        // A chat this socket opened a moment ago: known to the step, and to the ledger it shares.
        {
            let mut step = wire.lock().unwrap();
            step.on_phone_frame(r#"{"jsonrpc":"2.0","id":7,"method":"session.create","params":{"source":"karga"}}"#.to_owned());
            step.on_hermes_frame(
                r#"{"jsonrpc":"2.0","id":7,"result":{"session_id":"local-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef","stored_session_id":"local-fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210","execution_generation":1}}"#.to_owned(),
            );
        }
        let delta = r#"{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"local-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef","seq":3,"payload":{"text":"hello"}}}"#;
        let list = r#"{"jsonrpc":"2.0","id":8,"result":{"scope":"live","sessions":[{"id":"local-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef","source":"local","title":"t"}]}}"#;
        let hermes = stream::iter(vec![
            Ok::<TM, io::Error>(TM::Text(READY_CANONICAL.to_owned())),
            Ok(TM::Text(delta.to_owned())),
            Ok(TM::Text(list.to_owned())),
        ]);
        let (_, stats) = pump_up(
            hermes,
            ChannelSink(client_tx),
            td,
            sd,
            Duration::from_secs(60),
            Leg::Off,
            no_answers(),
            retry_sink(),
            wire,
        )
        .await;
        assert_eq!(stats.frames, 3);
        let delivered = drain(&mut client_rx);
        assert_eq!(phone_text(&delivered[1]), delta, "a delta is not touched");
        let list: serde_json::Value = match &delivered[2] {
            Message::Text(t) => serde_json::from_str(t).unwrap(),
            other => panic!("expected the list, got {other:?}"),
        };
        assert_eq!(list["result"]["sessions"][0]["source"], "karga", "the word the app reads a chat by");
    }

    // ── BL-02: questions through the pumps ───────────────────────────────

    /// A wire step on the canonical wire that has seen a question come up in a chat of `ops`, at generation 4.
    fn wire_with_a_question_in_ops() -> (
        Arc<std::sync::Mutex<crate::wire::Wire>>,
        Arc<crate::bots::Roster>,
    ) {
        let roster = crate::bots::Roster::new("default");
        roster.learn(&[("default".to_owned(), true), ("ops".to_owned(), true)]);
        let wire = Arc::new(std::sync::Mutex::new(crate::wire::Wire::new(
            crate::wire::Shared::in_memory_with(roster.clone()),
        )));
        let chat = "local-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        {
            let mut step = wire.lock().unwrap();
            step.on_hermes_frame(READY_CANONICAL.to_owned());
            step.on_phone_frame(
                r#"{"jsonrpc":"2.0","id":7,"method":"session.create","params":{"source":"karga","profile":"ops"}}"#.to_owned(),
            );
            step.on_hermes_frame(
                serde_json::json!({"jsonrpc":"2.0","id":7,"result":{"session_id":chat,"execution_generation":4}}).to_string(),
            );
            step.on_hermes_frame(
                serde_json::json!({"jsonrpc":"2.0","method":"event","params":{"type":"clarify.request","session_id":chat,"payload":{"kind":"clarify","prompt_id":"pr-1","execution_generation":4,"question":"Which?","choices":["a"],"multi_select":false}}}).to_string(),
            );
        }
        (wire, roster)
    }

    fn json_of_message(m: &Message) -> serde_json::Value {
        match m {
            Message::Text(t) => serde_json::from_str(t).expect("json"),
            other => panic!("expected a text frame, got {other:?}"),
        }
    }

    /// The phone answers a question of `ops` with a `clarify.lock`: the respond call goes up to Hermes with
    /// the bot named, and the phone gets the lock's answer through the other pump.
    #[tokio::test]
    async fn a_clarify_lock_on_our_prompt_goes_up_with_the_bot_and_the_phone_gets_ok() {
        let (wire, roster) = wire_with_a_question_in_ops();
        let ((_, td), (_, sd)) = watches();
        let (up_tx, mut up_rx) = mpsc::unbounded_channel::<TM>();
        let (answer_tx, mut answer_rx) = mpsc::channel(ANSWERS_IN_FLIGHT);
        let lock = r#"{"jsonrpc":"2.0","id":5,"method":"clarify.lock","params":{"request_id":"karga-prompt-pr-1","question_id":"pr-1","answer":"a"}}"#;
        let src = stream::iter(vec![Ok::<Message, io::Error>(Message::Text(
            lock.to_string(),
        ))]);
        let (reason, stats) = pump_down(
            src,
            ChannelSink(up_tx),
            td,
            sd,
            Duration::from_secs(60),
            Leg::Off,
            &roster,
            answer_tx,
            no_retries(),
            wire,
        )
        .await;
        assert_eq!(reason, EndReason::ClientGone);
        assert_eq!(
            stats.frames, 1,
            "the respond call went upstream, and it alone"
        );
        let sent = json_of(&drain(&mut up_rx)[0]);
        assert_eq!(sent["method"], "clarify.respond");
        assert_eq!(sent["params"]["profile"], "ops");
        assert_eq!(sent["params"]["execution_generation"], 4);
        let answer = json_of(
            &answer_rx
                .try_recv()
                .expect("the lock's answer for the phone"),
        );
        assert_eq!(
            answer,
            serde_json::json!({"jsonrpc":"2.0","id":5,"result":{"status":"ok","remaining":[]}})
        );
    }

    /// A question's event becomes the phone's request; its settling, a cancel for a card the phone has not
    /// answered and nothing for one it was never asked; a declined answer goes neither way. The counters count
    /// what was really sent.
    #[tokio::test]
    async fn a_prompt_event_becomes_a_request_and_its_settling_a_cancel_or_nothing() {
        let (wire, _) = wire_with_a_question_in_ops();
        let ((_, td), (_, sd)) = watches();
        let (client_tx, mut client_rx) = mpsc::unbounded_channel::<Message>();
        let chat = "local-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        let settle = |id: &str| {
            serde_json::json!({"jsonrpc":"2.0","method":"event","params":{"type":"clarify.settled","session_id":chat,"payload":{"prompt_id":id,"execution_generation":4}}}).to_string()
        };
        // The wire already saw pr-1 come up (the fixture); the phone has not answered it.
        let hermes = stream::iter(vec![
            Ok::<TM, io::Error>(TM::Text(settle("pr-9"))), // never asked here: nothing
            Ok(TM::Text(settle("pr-1"))),                  // the card is up: a cancel
        ]);
        let (_, stats) = pump_up(
            hermes,
            ChannelSink(client_tx.clone()),
            td,
            sd,
            Duration::from_secs(60),
            Leg::Off,
            no_answers(),
            retry_sink(),
            wire.clone(),
        )
        .await;
        assert_eq!(stats.frames, 1, "only the cancel reached the phone");
        let got = drain(&mut client_rx);
        let cancel = json_of_message(&got[0]);
        assert_eq!(cancel["params"]["type"], "request.cancel");
        assert_eq!(
            cancel["params"]["payload"],
            serde_json::json!({"id":"karga-prompt-pr-1","method":"clarify","reason":"resolved"})
        );
        assert_eq!(cancel["params"]["session_id"], chat);

        // A question the phone declines: nothing goes up, nothing comes back.
        let ((_, td), (_, sd)) = watches();
        let (up_tx, mut up_rx) = mpsc::unbounded_channel::<TM>();
        let (answer_tx, mut answer_rx) = mpsc::channel(ANSWERS_IN_FLIGHT);
        let decline = r#"{"jsonrpc":"2.0","id":"karga-prompt-pr-1","error":{"code":-32601,"message":"no handler"}}"#;
        let src = stream::iter(vec![Ok::<Message, io::Error>(Message::Text(
            decline.to_string(),
        ))]);
        let (reason, stats) = pump_down(
            src,
            ChannelSink(up_tx.clone()),
            td,
            sd,
            Duration::from_secs(60),
            Leg::Off,
            &roster("default"),
            answer_tx,
            no_retries(),
            wire,
        )
        .await;
        assert_eq!(reason, EndReason::ClientGone);
        assert_eq!(stats.frames, 0, "a decline goes neither way");
        assert!(
            drain(&mut up_rx)
                .into_iter()
                .all(|m| matches!(m, TM::Close(_))),
            "nothing but the leg's own close"
        );
        assert!(answer_rx.try_recv().is_err());
    }

    /// The reply to a respond call minted here never reaches the phone; on `stale_generation` the call goes
    /// back to Hermes through the retries channel, with the generation Hermes named.
    #[tokio::test]
    async fn the_reply_to_our_answer_is_swallowed_and_a_stale_one_goes_back_through_the_retries() {
        let (wire, _) = wire_with_a_question_in_ops();
        // The phone answered: the call minted for it is `karga-answer-1`.
        wire.lock().unwrap().on_phone_frame(
            r#"{"jsonrpc":"2.0","id":"karga-prompt-pr-1","result":{"answers":{"pr-1":"a"}}}"#
                .to_owned(),
        );
        let ((_, td), (_, sd)) = watches();
        let (client_tx, mut client_rx) = mpsc::unbounded_channel::<Message>();
        let (retry_tx, mut retry_rx) = mpsc::channel(RETRIES_IN_FLIGHT);
        let stale = r#"{"jsonrpc":"2.0","id":"karga-answer-1","error":{"code":4001,"message":"stale_generation","data":{"reason":"stale_generation","execution_generation":5}}}"#;
        let taken = r#"{"jsonrpc":"2.0","id":"karga-answer-2","result":{"status":"resolved","prompt_id":"pr-1"}}"#;
        let settled = r#"{"jsonrpc":"2.0","method":"event","params":{"type":"clarify.settled","session_id":"local-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef","payload":{"prompt_id":"pr-1","execution_generation":4}}}"#;
        let delta = r#"{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"local-x","seq":12,"payload":{"text":"hello"}}}"#;
        let hermes = stream::iter(vec![
            Ok::<TM, io::Error>(TM::Text(stale.to_string())),
            Ok(TM::Text(taken.to_string())),
            Ok(TM::Text(settled.to_string())),
            Ok(TM::Text(delta.to_string())),
        ]);
        let (_, stats) = pump_up(
            hermes,
            ChannelSink(client_tx.clone()),
            td,
            sd,
            Duration::from_secs(60),
            Leg::Off,
            no_answers(),
            retry_tx,
            wire,
        )
        .await;
        assert_eq!(
            stats.frames, 1,
            "neither reply nor the settling reached the phone: the delta alone"
        );
        let got = drain(&mut client_rx);
        assert_eq!(phone_text(&got[0]), delta);
        let again = json_of(&retry_rx.try_recv().expect("the stale answer went back"));
        assert_eq!(again["method"], "clarify.respond");
        assert_eq!(again["params"]["execution_generation"], 5);
        assert_eq!(again["params"]["profile"], "ops");
        assert!(retry_rx.try_recv().is_err(), "and nothing else did");
    }

    // ── Link stability: live per-connection counters ───────────────────

    /// One phone request as the app writes it: jsonrpc, id, method, params.
    fn ping_wire(id: u32) -> TM {
        TM::Text(ping_text(id))
    }

    fn ping_text(id: u32) -> String {
        format!(r#"{{"jsonrpc":"2.0","id":{id},"method":"gateway.ping","params":{{}}}}"#)
    }

    #[test]
    fn frame_method_names_a_request_and_nothing_else() {
        let request = r#"{"jsonrpc":"2.0","id":7,"method":"config.set","params":{"key":"model","value":"a model V picked"}}"#;
        assert_eq!(frame_method(request), Some("config.set"));
        // a method inside the params is not the frame's: the first key before params is
        assert_eq!(
            frame_method(
                r#"{"jsonrpc":"2.0","id":1,"method":"cron.manage","params":{"method":"x"}}"#
            ),
            Some("cron.manage")
        );
        // answers carry no method of their own, whatever their result or error holds
        assert_eq!(
            frame_method(r#"{"jsonrpc":"2.0","id":"srq-1","result":{"choice":"once"}}"#),
            None
        );
        assert_eq!(
            frame_method(r#"{"jsonrpc":"2.0","id":1,"result":{"method":"nested"}}"#),
            None
        );
        assert_eq!(
            frame_method(
                r#"{"jsonrpc":"2.0","id":1,"error":{"code":-32601,"message":"no \"method\" here"}}"#
            ),
            None
        );
        // not a name: missing, empty, too long to be one, or escaped
        assert_eq!(frame_method(r#"{"jsonrpc":"2.0","id":1}"#), None);
        assert_eq!(
            frame_method(r#"{"jsonrpc":"2.0","id":1,"method":""}"#),
            None
        );
        assert_eq!(
            frame_method(format!(r#"{{"method":"{}"}}"#, "a".repeat(65)).as_str()),
            None
        );
        assert_eq!(frame_method(r#"{"method":"a\"b"}"#), None);
        assert_eq!(frame_method("not json at all"), None);
    }

    #[test]
    fn live_counters_count_data_frames_both_ways_and_name_only_the_phone() {
        let registry = LiveConns::default();
        let live = registry.insert(7, "dev");
        let text = r#"{"jsonrpc":"2.0","id":1,"method":"gateway.ping","params":{}}"#;
        live.note_message(Dir::Up, &Message::Text(text.to_string()));
        live.note_message(Dir::Up, &Message::Ping(vec![])); // control frames: hop-local, not counted
        live.note_message(Dir::Up, &Message::Binary(vec![0x1f, 0x8b, 0x08, 0x00])); // wire bytes, no name
        live.note_tm(Dir::Down, &TM::Text("an event".into()));
        live.note_tm(Dir::Down, &TM::Pong(vec![]));
        let sample = live.sample();
        assert_eq!(sample.up_fps, 2);
        assert_eq!(sample.down_fps, 1);
        assert_eq!(sample.methods, vec!["gateway.ping".to_string()]);
        assert!(!sample.up_burst());
        let up = live.snapshot(Dir::Up);
        assert_eq!(
            (up.frames, up.bytes, up.rate, up.peak, up.bursts),
            (2, text.len() as u64 + 4, 2, 2, 0)
        );
        let down = live.snapshot(Dir::Down);
        assert_eq!(
            (down.frames, down.bytes, down.rate, down.peak),
            (1, 8, 1, 1)
        );
        // the window is closed: the next second starts from zero
        let quiet = live.sample();
        assert_eq!((quiet.up_fps, quiet.down_fps), (0, 0));
        assert!(quiet.methods.is_empty());
        assert_eq!(
            live.snapshot(Dir::Up).frames,
            2,
            "the totals are the session's"
        );
    }

    #[test]
    fn a_window_over_the_threshold_is_one_burst_and_names_its_first_frames() {
        let live = LiveConns::default().insert(1, "dev");
        for id in 0..BURST_FRAMES_PER_SEC {
            let method = if id % 2 == 0 {
                "config.set"
            } else {
                "gateway.ping"
            };
            live.note(Dir::Up, 85, Some(method));
        }
        let burst = live.sample();
        assert!(burst.up_burst());
        assert_eq!(burst.up_bursts, 1);
        assert_eq!(burst.up_fps, BURST_FRAMES_PER_SEC);
        assert_eq!(
            burst.methods.len(),
            BURST_METHODS_KEPT,
            "a line never carries more"
        );
        // the window's first frames, in order: the ids alternate, so the names do
        let expected: Vec<String> = (0..BURST_METHODS_KEPT)
            .map(|i| {
                if i % 2 == 0 {
                    "config.set"
                } else {
                    "gateway.ping"
                }
                .to_string()
            })
            .collect();
        assert_eq!(burst.methods, expected);
        // a quiet window ends it; the next flood is a new burst with its own first frames
        assert!(!live.sample().up_burst());
        for _ in 0..BURST_FRAMES_PER_SEC {
            live.note(Dir::Up, 85, Some("model.options"));
        }
        let again = live.sample();
        assert_eq!(again.up_bursts, 2);
        assert_eq!(
            again.methods,
            vec!["model.options".to_string(); BURST_METHODS_KEPT]
        );
        assert_eq!(
            live.snapshot(Dir::Up).peak,
            BURST_FRAMES_PER_SEC,
            "the largest window is kept"
        );
        // one under the threshold is no burst, and the phone's direction alone decides
        let live = LiveConns::default().insert(2, "dev");
        for _ in 0..BURST_FRAMES_PER_SEC {
            live.note(Dir::Up, 85, Some("session.usage"));
            live.note(Dir::Down, 3_000, None);
        }
        live.note(Dir::Up, 85, None);
        let s = live.sample();
        assert_eq!(s.up_fps, BURST_FRAMES_PER_SEC + 1);
        assert_eq!(s.down_fps, BURST_FRAMES_PER_SEC);
        assert!(s.up_burst());
    }

    #[test]
    fn health_rows_are_by_connection_and_carry_counters_only() {
        let registry = LiveConns::default();
        let second = registry.insert(2, "dev-b");
        let first = registry.insert(1, "dev-a");
        first.note(Dir::Up, 85, Some("config.set"));
        let rows = registry.json();
        let rows = rows.as_array().expect("an array");
        assert_eq!(rows.len(), 2);
        assert_eq!(rows[0]["conn"], 1, "by connection id: {rows:?}");
        assert_eq!(rows[1]["conn"], 2);
        assert_eq!(rows[0]["device"], "dev-a");
        assert_eq!(rows[0]["frames_up"], 1);
        assert_eq!(rows[0]["bytes_up"], 85);
        assert_eq!(rows[0]["frames_down"], 0);
        assert_eq!(rows[0]["up_fps"], 0, "no window has closed yet");
        assert!(rows[0]["age_ms"].as_u64().unwrap() < 60_000);
        for key in [
            "conn",
            "device",
            "age_ms",
            "frames_up",
            "bytes_up",
            "frames_down",
            "bytes_down",
            "up_fps",
            "down_fps",
            "up_peak_fps",
            "down_peak_fps",
            "up_bursts",
        ] {
            assert!(
                rows[0].get(key).is_some(),
                "missing {key} in a /health connection row"
            );
        }
        // the names a burst line carries never reach /health
        assert!(!registry.json().to_string().contains("config.set"));
        registry.remove(1);
        assert_eq!(registry.len(), 1);
        assert!(registry.get(1).is_none());
        assert!(Arc::ptr_eq(&registry.get(2).unwrap(), &second));
    }

    // ── Link stability: the real router, one live session on /health ───

    fn pubkey_b64(sk: &SigningKey) -> String {
        B64.encode(sk.verifying_key().as_bytes())
    }

    fn sign_nonce(sk: &SigningKey, nonce_b64: &str) -> String {
        let mut msg = Vec::with_capacity(crate::auth::HS_CONTEXT.len() + nonce_b64.len());
        msg.extend_from_slice(crate::auth::HS_CONTEXT.as_bytes());
        msg.extend_from_slice(nonce_b64.as_bytes());
        B64.encode(sk.sign(&msg).to_bytes())
    }

    /// `GET path` over a raw connection; the body after the header block.
    async fn http_get(addr: SocketAddr, path: &str) -> String {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let mut tcp = tokio::net::TcpStream::connect(addr)
            .await
            .expect("connect sidecar");
        tcp.write_all(
            format!("GET {path} HTTP/1.1\r\nHost: karga-test\r\nConnection: close\r\n\r\n")
                .as_bytes(),
        )
        .await
        .unwrap();
        let mut raw = Vec::new();
        tcp.read_to_end(&mut raw).await.unwrap();
        let raw = String::from_utf8(raw).expect("utf8");
        raw.split_once("\r\n\r\n")
            .map(|(_, body)| body.to_string())
            .expect("a header block")
    }

    /// The real router on an ephemeral loopback port, one paired key, a throwaway config path:
    /// never the daily setup's files (the e2e suite's recipe, in-process). The address, and the
    /// paired key the test signs with.
    async fn serve_router(upstream_port: u16, tag: u8) -> (SocketAddr, SigningKey) {
        let mut seed = [0u8; 32];
        seed[0] = tag;
        let sk = SigningKey::from_bytes(&seed);
        let cfg = crate::config::Config {
            bind: "127.0.0.1:0".to_string(),
            upstream: format!("ws://127.0.0.1:{upstream_port}/api/ws"),
            dashboard_token: "qa-live-counters-token".to_string(),
            devices: vec![crate::config::DeviceEntry::Named {
                name: "dev".to_string(),
                key: pubkey_b64(&sk),
            }],
            idle_timeout_secs: 300,
            dictation: None,
            locale_file: std::path::PathBuf::from("/nonexistent-locale-en.yaml"),
            profile: "default".to_string(),
            bots: vec![],
            hermes_root: std::path::PathBuf::from("/nonexistent-hermes"),
            media: Default::default(),
            push: Default::default(),
            notifications: Default::default(),
        };
        let keys = cfg.device_keys().expect("device keys parse");
        let (tx, _rx) = watch::channel(false);
        let app = router_with(
            cfg,
            crate::config::DeviceStore::new(keys),
            Arc::new(tx),
            crate::pairing::PairingSessions::new(std::env::temp_dir().join(format!(
                "karga-live-pairing-{}-{tag}.json",
                std::process::id()
            ))),
            std::env::temp_dir().join(format!(
                "karga-live-config-{}-{tag}.toml",
                std::process::id()
            )),
        );
        let listener = TcpListener::bind("127.0.0.1:0")
            .await
            .expect("bind sidecar");
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(
                listener,
                app.into_make_service_with_connect_info::<SocketAddr>(),
            )
            .await
            .expect("server task");
        });
        (addr, sk)
    }

    /// The real flow: GET /challenge → sign → signed upgrade.
    async fn signed_connect(
        addr: SocketAddr,
        sk: &SigningKey,
    ) -> tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>
    {
        let nonce: serde_json::Value =
            serde_json::from_str(&http_get(addr, "/challenge").await).unwrap();
        let nonce = nonce["nonce"].as_str().unwrap();
        let sig = sign_nonce(sk, nonce);
        let mut req = format!("ws://{addr}/ws").into_client_request().unwrap();
        let h = req.headers_mut();
        h.insert(
            "x-karga-device",
            HeaderValue::from_str(&pubkey_b64(sk)).unwrap(),
        );
        h.insert("x-karga-nonce", HeaderValue::from_str(nonce).unwrap());
        h.insert("x-karga-sig", HeaderValue::from_str(&sig).unwrap());
        tokio_tungstenite::connect_async(req)
            .await
            .map(|(ws, _)| ws)
            .expect("upgrade")
    }

    async fn health(addr: SocketAddr) -> serde_json::Value {
        serde_json::from_str(&http_get(addr, "/health").await).unwrap()
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_session_is_counted_on_health_while_it_runs_and_leaves_when_it_ends() {
        // a fake gateway: one event down, then it drains what the phone sends
        let gateway = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let gateway_port = gateway.local_addr().unwrap().port();
        let (drained_tx, mut drained_rx) = mpsc::unbounded_channel::<()>();
        tokio::spawn(async move {
            let (stream, _) = gateway.accept().await.unwrap();
            let mut ws = tokio_tungstenite::accept_async(stream).await.unwrap();
            ws.send(TM::Text(
                r#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready"}}"#.into(),
            ))
            .await
            .unwrap();
            while let Some(Ok(TM::Text(_))) = ws.next().await {
                let _ = drained_tx.send(());
            }
        });
        let (addr, sk) = serve_router(gateway_port, 9).await;
        let mut cli = signed_connect(addr, &sk).await;

        // live, before anything is sent: the row exists while the metrics have not moved
        let open = health(addr).await;
        let rows = open["connections"].as_array().unwrap();
        assert_eq!(rows.len(), 1, "{open}");
        assert_eq!(rows[0]["conn"], 1);
        assert_eq!(rows[0]["device"], device_fingerprint(&pubkey_b64(&sk)));
        assert_eq!(rows[0]["frames_up"], 0);
        assert_eq!(
            open["metrics"]["frames_up"], 0,
            "the process counters wait for the end"
        );
        assert_eq!(open["metrics"]["connections_active"], 1);

        // the flood: well over the threshold inside one window, each frame a named request
        let flood = BURST_FRAMES_PER_SEC * 3;
        for id in 0..flood {
            cli.send(TM::Text(text_of(&ping_wire(id)))).await.unwrap();
        }
        // the gateway saw every frame, so the sidecar read every frame before the window closes
        let mut seen_by_gateway = 0u32;
        while seen_by_gateway < flood {
            tokio::time::timeout(Duration::from_secs(5), drained_rx.recv())
                .await
                .expect("the gateway drains the flood in time")
                .expect("the gateway is still reading");
            seen_by_gateway += 1;
        }

        // the sampler closes the window within a second, while the session is still open: the
        // burst is on /health before the session ends, which is the point of the live row
        let mut seen = None;
        for _ in 0..80 {
            let v = health(addr).await;
            if let Some(row) = v["connections"].as_array().and_then(|r| r.first()) {
                if row["up_bursts"].as_u64().unwrap_or(0) >= 1 {
                    seen = Some(row.clone());
                    break;
                }
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        let row = seen.expect("the flood was never counted as a burst");
        assert!(row["frames_up"].as_u64().unwrap() >= flood as u64, "{row}");
        assert!(
            row["up_peak_fps"].as_u64().unwrap() >= u64::from(BURST_FRAMES_PER_SEC),
            "{row}"
        );
        assert!(row["frames_down"].as_u64().unwrap() >= 1, "{row}");
        assert!(row["bytes_down"].as_u64().unwrap() >= 1, "{row}");
        assert!(row["age_ms"].as_u64().unwrap() < 60_000);

        // ended: the row leaves, and only now do the process counters move
        cli.send(TM::Close(None)).await.unwrap();
        let mut ended = None;
        for _ in 0..80 {
            let v = health(addr).await;
            if v["connections"].as_array().unwrap().is_empty()
                && v["metrics"]["connections_active"] == 0
            {
                ended = Some(v);
                break;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        let ended = ended.expect("the session never left /health");
        assert!(
            ended["metrics"]["frames_up"].as_u64().unwrap() >= flood as u64,
            "{ended}"
        );
    }

    // ── karga #23: one socket per phone ───────────────────────────────────

    /// A phone socket's handles as the session makes them: what the registry holds, what says it was torn down,
    /// and what says it ended.
    fn socket(
        conn: u64,
    ) -> (
        Arc<DeviceSocket>,
        watch::Receiver<bool>,
        watch::Sender<bool>,
    ) {
        let (teardown, torn) = watch::channel(false);
        let (ended, ended_rx) = watch::channel(false);
        (
            Arc::new(DeviceSocket {
                conn,
                teardown,
                ended: ended_rx,
            }),
            torn,
            ended,
        )
    }

    #[tokio::test]
    async fn a_phones_new_socket_takes_the_place_of_the_old_and_waits_bounded_for_its_end() {
        let sockets = DeviceSockets::default();
        let (first, mut first_torn, first_ended) = socket(1);
        assert!(
            sockets.set("phone", first.clone()).is_none(),
            "the phone's first socket replaces none"
        );
        // (its end is never declared below: the second is the session wedged in its close)
        let (second, _second_torn, _second_ended) = socket(2);
        let replaced = sockets.set("phone", second.clone()).unwrap();
        assert!(
            Arc::ptr_eq(&replaced, &first),
            "the second takes the place of the first"
        );

        // settling the first tears it down at once, and goes on only once it has ended
        let wait = tokio::spawn({
            let sockets = sockets.clone();
            async move { sockets.settle(&first).await }
        });
        tokio::time::timeout(Duration::from_secs(5), first_torn.changed())
            .await
            .expect("torn down at once")
            .expect("the receiver is alive");
        assert!(*first_torn.borrow_and_update());
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert!(!wait.is_finished(), "it waits for the first to end");
        first_ended.send(true).unwrap();
        assert!(
            tokio::time::timeout(Duration::from_secs(5), wait)
                .await
                .expect("it goes on once the first ended")
                .unwrap(),
            "ended in time"
        );

        // a session wedged in its close never holds the phone's new one
        let (third, _third_torn, _third_ended) = socket(3);
        sockets.set("phone", third.clone());
        let wedged = tokio::spawn({
            let sockets = sockets.clone();
            async move { sockets.settle(&second).await }
        });
        let began = std::time::Instant::now();
        let settled = tokio::time::timeout(SEND_GRACE + Duration::from_secs(5), wedged)
            .await
            .expect("bounded")
            .unwrap();
        assert!(
            !settled,
            "the second never ended: the new one goes on anyway"
        );
        assert!(
            began.elapsed() >= SEND_GRACE,
            "it waited as long as it is bounded to"
        );

        // a session that ends late forgets only itself
        let (fourth, _fourth_torn, fourth_ended) = socket(4);
        sockets.set("phone", fourth.clone());
        sockets.clear("phone", 3);
        let late = sockets.set("phone", fourth.clone()).unwrap();
        assert!(
            Arc::ptr_eq(&late, &fourth),
            "the third ended after the fourth took its place: the fourth is still the phone's socket"
        );
        sockets.clear("phone", 4);
        assert!(
            sockets.set("phone", fourth).is_none(),
            "the fourth ended: the phone has no socket now"
        );
        drop(fourth_ended);
    }

    /// The next event the gateway reports, in order.
    async fn gateway_event(seen: &mut mpsc::UnboundedReceiver<&'static str>) -> &'static str {
        tokio::time::timeout(Duration::from_secs(10), seen.recv())
            .await
            .expect("the gateway reports in time")
            .expect("the gateway is still reporting")
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_phones_second_socket_ends_the_first_and_the_phone_has_one_socket() {
        // a fake gateway that says, for each socket it gets, when it got it and when it closed
        let gateway = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let gateway_port = gateway.local_addr().unwrap().port();
        let (seen_tx, mut seen) = mpsc::unbounded_channel::<&'static str>();
        tokio::spawn(async move {
            while let Ok((stream, _)) = gateway.accept().await {
                let _ = seen_tx.send("accepted");
                let seen_tx = seen_tx.clone();
                tokio::spawn(async move {
                    let mut ws = tokio_tungstenite::accept_async(stream).await.unwrap();
                    let _ = ws
                        .send(TM::Text(
                            r#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready"}}"#.into(),
                        ))
                        .await;
                    while let Some(Ok(_)) = ws.next().await {}
                    let _ = seen_tx.send("closed");
                });
            }
        });
        let (addr, sk) = serve_router(gateway_port, 23).await;
        let mut first = signed_connect(addr, &sk).await;
        assert_eq!(
            gateway_event(&mut seen).await,
            "accepted",
            "the first socket reached Hermes"
        );

        // the phone opens a second socket while the first is still open on this side (V, 2026-12-14, 16:39:05)
        let _second = signed_connect(addr, &sk).await;

        // the first is closed by the server, and the second took its place at Hermes. Which of the two the gateway
        // reports first is its own scheduling (two tasks of its own): the first's leg is dropped before the second
        // dials (`DeviceSockets::settle`), and the registry test above is where that order is proven.
        tokio::time::timeout(SEND_GRACE + Duration::from_secs(5), async {
            while let Some(item) = first.next().await {
                if matches!(item, Ok(TM::Close(_)) | Err(_)) {
                    break;
                }
            }
        })
        .await
        .expect("the first socket is closed by the server");
        let mut reported = [
            gateway_event(&mut seen).await,
            gateway_event(&mut seen).await,
        ];
        reported.sort_unstable();
        assert_eq!(
            reported,
            ["accepted", "closed"],
            "the second reached Hermes, and the first's leg closed"
        );
        assert!(
            tokio::time::timeout(Duration::from_millis(300), seen.recv())
                .await
                .is_err(),
            "the phone's one socket stays open: nothing more to report"
        );
        let device = device_fingerprint(&pubkey_b64(&sk));
        let mut left = None;
        for _ in 0..100 {
            let rows = health(addr).await["connections"]
                .as_array()
                .unwrap()
                .clone();
            if rows.len() == 1 && rows[0]["conn"] == 2 {
                left = Some(rows);
                break;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        let rows = left.expect("the phone's first session left /health");
        assert_eq!(rows[0]["device"], device);
    }
}
