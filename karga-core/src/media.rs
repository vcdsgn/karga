//! Session-scoped media relay (M1, `docs/contracts/media.md` — the committed
//! contract; this module is its implementation).
//!
//! Two signed-device routes:
//!
//! * `POST /v1/media/claim {session_id, path}` — admits the claim only when
//!   the exact path occurs in a `MEDIA:` tag of a message of that session
//!   (transcript read from the dashboard, compression lineage included
//!   server-side), probes the dashboard once for size/mime, and mints a
//!   `media_id` bound to (device, session, exact path) with a short TTL.
//!   Everything that is not admitted answers one generic 403.
//! * `GET|HEAD /v1/media/{media_id}` — streams THAT path from the dashboard
//!   (`/api/files/download`; `/api/files/stream` for audio/video so Range
//!   works) through a fixed 64 KiB copy buffer. Never buffered whole; the
//!   transfer is capped at `[media] max_bytes`; a client abort drops the
//!   upstream socket with it.
//!
//! The client's path never travels outside a claim: a `media_id` is opaque,
//! and only the exact claimed path string is ever percent-encoded upstream.
//! Logs carry a path-hash prefix (FNV-1a, same convention as device ids),
//! sizes and status codes — never a full path, never content.

use crate::proxy::AppState;
use axum::body::{Body, Bytes};
use axum::extract::{ConnectInfo, State};
use axum::http::{HeaderMap, Method, StatusCode, Uri};
use axum::response::{IntoResponse, Response};
use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

// ── Limits (fixed; the configurable ones live in [media] config) ────────────

/// Transcript page size — the dashboard's own hard cap is 500.
const TRANSCRIPT_PAGE: usize = 500;
/// Upper bound on transcript pages scanned per claim (≤ 20 000 messages).
const TRANSCRIPT_MAX_PAGES: usize = 40;
/// One transcript page of JSON must fit under this (whole page is buffered).
const MAX_PAGE_BYTES: usize = 8 << 20;
/// Claim request body ceiling (`bad_request` beyond it).
const MAX_CLAIM_BODY: usize = 8 * 1024;
/// Longest admitted path string.
const MAX_PATH_BYTES: usize = 4096;
/// Probe (size check) / transcript-page exchange budget.
const PROBE_TIMEOUT: Duration = Duration::from_secs(30);
/// Idle budget for one stream read; the copy loop also carries a
/// size-derived overall deadline (see [`stream_deadline`]) so a wedged
/// upstream cannot run forever.
const STREAM_IDLE_TIMEOUT: Duration = Duration::from_secs(120);
/// Deadline floor: even a tiny transfer keeps the old 600 s budget.
const STREAM_DEADLINE_FLOOR: Duration = Duration::from_secs(600);
/// Deadline ceiling for any transfer, however slow the link.
const STREAM_DEADLINE_CAP: Duration = Duration::from_secs(3 * 3600);
/// Fixed copy buffer — a 50 MB body passes through 64 KiB at a time.
const COPY_BUF: usize = 64 * 1024;
/// Response-head ceiling for streamed upstream exchanges.
const MAX_HEAD_BYTES: usize = 64 * 1024;

/// M2 stream deadline (contract §3): `max(600 s, bytes / min_rate)`,
/// capped at 3 h. `bytes` is the transfer's announced length; the division
/// rounds UP so a partial second is granted, not clipped. A `min_rate` of 0
/// (rejected by config validation) degrades to the cap rather than panicking.
pub fn stream_deadline(bytes: u64, min_rate_bytes_per_sec: u64) -> Duration {
    if min_rate_bytes_per_sec == 0 {
        return STREAM_DEADLINE_CAP;
    }
    let secs = bytes.div_ceil(min_rate_bytes_per_sec);
    STREAM_DEADLINE_FLOOR.max(Duration::from_secs(secs)).min(STREAM_DEADLINE_CAP)
}

// ── Extension tables (mirror Hermes, HEAD 36922ad064) ───────────────────────
//
// `MEDIA_DELIVERY_EXTS` (gateway/platforms/base.py:1289) partitions exactly
// like gateway/run.py's dispatch; `_STREAMABLE_MEDIA_EXTENSIONS`
// (hermes_cli/web_routers/files.py:54) decides which route relays bytes.

const IMAGE_EXTS: &[&str] = &["png", "jpg", "jpeg", "gif", "webp", "bmp", "tiff", "svg"];
const VIDEO_EXTS: &[&str] = &["mp4", "mov", "avi", "mkv", "webm", "3gp"];
const AUDIO_EXTS: &[&str] = &["mp3", "m2a", "wav", "ogg", "opus", "m4a", "flac"];

/// Every deliverable extension (exactly Hermes' `MEDIA_DELIVERY_EXTS`,
/// gateway/platforms/base.py:1289), longest-first so at one dot a longer
/// extension always wins (`.html` over `.htm`, `.docx` over `.doc`). The
/// claim test below pins this set to the upstream list.
const DELIVERABLE_EXTS: &[&str] = &[
    // 7
    "geojson",
    // 5
    "docx", "epub", "jpeg", "pptx", "tiff", "webp", "xlsx",
    // 4
    "flac", "html", "json", "opus", "webm", "yaml",
    // 3
    "3gp", "apk", "avi", "bmp", "bz2", "csv", "doc", "gif", "gpx", "gz", "htm", "ipa",
    "jpg", "key", "kml", "kmz", "m2a", "m4a", "md", "mkv", "mov", "mp3", "mp4", "odp",
    "ods", "odt", "ogg", "pdf", "png", "ppt", "rar", "rtf", "svg", "tar", "tgz", "tsv",
    "txt", "wav", "xls", "xml", "yml", "zip",
    // 2
    "7z", "xz",
];

/// The dashboard's streamable set — audio/video the player can Range over.
const STREAMABLE_EXTS: &[&str] = &[
    "avi", "flac", "m4a", "mkv", "mov", "mp3", "mp4", "ogg", "opus", "wav", "webm",
];

/// MIME by extension — the dashboard's own `_FS_MIME_TYPES` plus the
/// deliverable kinds it leaves to `mimetypes`; `application/octet-stream`
/// fallback matches its `guess_type(...) or octet-stream`.
fn mime_of(path: &str) -> String {
    let ext = path.rsplit('.').next().unwrap_or("").to_ascii_lowercase();
    match ext.as_str() {
        "png" => "image/png",
        "jpg" | "jpeg" | "jpe" => "image/jpeg",
        "gif" => "image/gif",
        "webp" => "image/webp",
        "svg" => "image/svg+xml",
        "bmp" => "image/bmp",
        "ico" => "image/x-icon",
        "tiff" => "image/tiff",
        "mp4" | "m4a" => "audio/mp4",
        "mp3" | "m2a" => "audio/mpeg",
        "wav" => "audio/wav",
        "ogg" => "audio/ogg",
        "opus" => "audio/ogg; codecs=opus",
        "flac" => "audio/flac",
        "webm" => "video/webm",
        "mov" => "video/quicktime",
        "avi" => "video/x-msvideo",
        "mkv" => "video/x-matroska",
        "3gp" => "video/3gpp",
        "pdf" => "application/pdf",
        "txt" => "text/plain",
        "md" => "text/markdown",
        "csv" => "text/csv",
        "tsv" => "text/tab-separated-values",
        "html" | "htm" => "text/html",
        "json" => "application/json",
        "xml" => "application/xml",
        "yaml" | "yml" => "application/yaml",
        "zip" => "application/zip",
        "7z" => "application/x-7z-compressed",
        "tar" => "application/x-tar",
        "gz" => "application/gzip",
        "tgz" => "application/gzip",
        "bz2" => "application/x-bzip2",
        "xz" => "application/x-xz",
        "rar" => "application/vnd.rar",
        "apk" => "application/vnd.android.package-archive",
        "ipa" => "application/octet-stream",
        "doc" => "application/msword",
        "docx" => "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" => "application/vnd.ms-excel",
        "xlsx" => "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" => "application/vnd.ms-powerpoint",
        "pptx" => "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "epub" => "application/epub+zip",
        "kmz" | "kml" => "application/vnd.google-earth.kml+xml",
        _ => "application/octet-stream",
    }
    .to_string()
}

/// Media kind, per Hermes' own dispatch partition of `MEDIA_DELIVERY_EXTS`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Kind {
    Image,
    Audio,
    Video,
    Document,
    Apk,
}

impl Kind {
    pub fn as_str(self) -> &'static str {
        match self {
            Kind::Image => "image",
            Kind::Audio => "audio",
            Kind::Video => "video",
            Kind::Document => "document",
            Kind::Apk => "apk",
        }
    }

    /// audio/video relay through `/api/files/stream` (Range support);
    /// everything else through `/api/files/download`.
    fn streams_inline(self) -> bool {
        matches!(self, Kind::Audio | Kind::Video)
    }
}

fn ext_of(path: &str) -> String {
    match path.rfind('.') {
        Some(i) if i + 1 < path.len() => path[i + 1..].to_ascii_lowercase(),
        _ => String::new(),
    }
}

pub fn classify(path: &str) -> Kind {
    let ext = ext_of(path);
    if ext == "apk" {
        Kind::Apk
    } else if AUDIO_EXTS.contains(&ext.as_str()) {
        Kind::Audio
    } else if VIDEO_EXTS.contains(&ext.as_str()) {
        Kind::Video
    } else if IMAGE_EXTS.contains(&ext.as_str()) {
        Kind::Image
    } else {
        Kind::Document
    }
}

fn is_streamable(path: &str) -> bool {
    STREAMABLE_EXTS.contains(&ext_of(path).as_str())
}

// ── MEDIA: tag grammar (mirrors Desktop's parts.ts; superset of the
//    server-side grammar — see contract §2) ─────────────────────────────────

/// Python's CJK terminator set (`_MEDIA_CJK_TERMINATORS`) — full-width
/// punctuation that legitimately ends a MEDIA path in Chinese agent output.
const CJK_TERMINATORS: &str = "（）〈〉《》：，。；！？、\u{201c}\u{201d}\u{2018}\u{2019}【】";
/// Characters that may trail a matched path (Desktop's lookahead class,
/// Python's cleanup class, minus the handled '.' and whitespace cases).
const TRAILING_BOUNDARY: &str = "`\"'*_,;:)]}";
/// Sentence punctuation stripped from BARE captures while what remains still
/// names a path (parts.ts `splitTrailingPunctuation`).
const SENTENCE_PUNCT: &str = ".,;:!?";

/// Does `value` plausibly name a file (parts.ts `isPlausibleMediaPath`)?
/// A path separator, or a dot with file content after it (extension or
/// dotfile); anything else (`...`, a lone quote, a bare English word) is
/// prose and never claimable.
fn plausible_path(value: &str) -> bool {
    if value.contains('/') || value.contains('\\') {
        return true;
    }
    let b = value.as_bytes();
    for i in 0..b.len().saturating_sub(1) {
        if b[i] == b'.' && b[i + 1] != b'.' {
            return true;
        }
    }
    false
}

/// Why a claimed path cannot be anything the app's parser names, checked
/// before the transcript is read, so nothing shaped like prose costs an
/// exchange with the dashboard (V, 2026-12-07: a sentence between two code
/// spans was claimed, forwarded, and answered 502 for a file that never
/// existed). Too long; a NUL, CR or LF; a `..` component; whitespace around
/// it; a separator-less path with whitespace in it; neither a separator nor
/// an extension. `None` when the shape is fine — whether it is THIS session's
/// media is the transcript's to say.
fn path_shape_fault(path: &str) -> Option<&'static str> {
    if path.len() > MAX_PATH_BYTES {
        return Some("too long");
    }
    if path.bytes().any(|b| b == 0 || b == b'\r' || b == b'\n') {
        return Some("NUL, CR or LF in it");
    }
    if std::path::Path::new(path)
        .components()
        .any(|c| matches!(c, std::path::Component::ParentDir))
    {
        return Some("a parent-directory component");
    }
    if path.trim() != path {
        return Some("whitespace around it");
    }
    if !path.contains(['/', '\\']) && path.chars().any(char::is_whitespace) {
        return Some("no separator but whitespace in it");
    }
    if !plausible_path(path) {
        return Some("neither a separator nor an extension");
    }
    None
}

/// Strip trailing emphasis/quote residue (parts.ts `unquoteMediaPath` tail):
/// a trailing backtick or double-quote is formatting, an apostrophe is not
/// (`john's.md`).
fn strip_quote_residue(value: &str) -> &str {
    let mut s = value;
    while let Some(last) = s.chars().last() {
        if last == '`' || last == '"' {
            s = &s[..s.len() - last.len_utf8()];
        } else {
            break;
        }
    }
    s
}

/// Bare captures shed trailing sentence punctuation while what precedes it
/// still names a path; an ellipsis never splits into a degenerate capture.
fn split_trailing_punct(value: &str) -> &str {
    let mut s = value;
    while let Some(last) = s.chars().last() {
        if SENTENCE_PUNCT.contains(last) && plausible_path(&s[..s.len() - last.len_utf8()]) {
            s = &s[..s.len() - last.len_utf8()];
        } else {
            break;
        }
    }
    s
}

fn starts_with_anchor(line: &str) -> bool {
    line.starts_with("~/")
        || line.starts_with('/')
        || (line.len() >= 3
            && line.as_bytes()[1] == b':'
            && line.as_bytes()[0].is_ascii_alphabetic()
            && (line.as_bytes()[2] == b'/' || line.as_bytes()[2] == b'\\'))
}

/// Is the character at byte offset `q` a valid path boundary? (union of the
/// Python lookahead and Desktop's — superset admission is safe: the claim
/// still requires an exact string the transcript actually contains after
/// MEDIA:).
fn boundary_at(line: &str, q: usize) -> bool {
    let b = line.as_bytes();
    if q >= b.len() {
        return true; // EOL
    }
    // `q` always follows an ascii extension, so it is a char boundary.
    let rest = &line[q..];
    let c = rest.chars().next().expect("char boundary");
    if c == ' ' || c == '\t' || c == '\r' {
        return true;
    }
    if TRAILING_BOUNDARY.contains(c) || CJK_TERMINATORS.contains(c) {
        return true;
    }
    if c == '.' {
        // Sentence-final dot only (Python's `\.(?:\s|$)`): `data.csv.` ends
        // at `csv`, `archive.tar.gz` must run past `.tar` to `.gz`.
        return rest.len() == 1
            || rest.as_bytes()[1] == b' '
            || rest.as_bytes()[1] == b'\t'
            || rest.as_bytes()[1] == b'\r';
    }
    // A glued next tag never merges (#68773): `MEDIA:/a.pngMEDIA:/b.png`.
    b[q..].len() >= 6 && b[q..q + 6].eq_ignore_ascii_case(b"MEDIA:")
}

/// Anchored scan: from `start` (an anchor prefix already verified), find the
/// earliest end such that the path ends in `.` + deliverable ext and the next
/// char is a boundary. `None` → no ext-terminated path on this line.
fn anchored_ext_end(line: &str, start: usize) -> Option<usize> {
    let b = line.as_bytes();
    let mut i = start;
    while i < b.len() {
        if b[i] == b'.' {
            for ext in DELIVERABLE_EXTS {
                let e = i + 1 + ext.len();
                // Byte-wise compare (never crosses a char boundary: all ext
                // bytes are ascii) so multibyte paths cannot panic a slice.
                if e <= b.len()
                    && b[i + 1..e].eq_ignore_ascii_case(ext.as_bytes())
                    && boundary_at(line, e)
                {
                    return Some(e);
                }
            }
        }
        i += 1;
    }
    None
}

/// Every path a Desktop-class parser (parts.ts `mediaTagValues`) can yield
/// from `text`, as normalized strings. Superset admission for the claim
/// check: a claim is admitted iff its exact path is in this set.
pub fn media_tag_paths(text: &str) -> Vec<String> {
    let lower = text.to_ascii_lowercase();
    let bytes = lower.as_bytes();
    let mut out = Vec::new();
    let mut p = 0;
    while let Some(rel) = bytes[p..].windows(5).position(|w| w == b"media") {
        let at = p + rel;
        // No word-boundary guard: Python/Desktop match the `MEDIA:` literal
        // anywhere, including inside `MULTIMEDIA:` and glued tag runs —
        // superset admission stays true to the grammar we mirror.
        let after_colon = at + 5;
        if bytes.get(after_colon) == Some(&b':') {
            if let Some(path) = capture_after(text, after_colon + 1) {
                out.push(path);
            }
            p = after_colon + 1;
            continue;
        }
        p = at + 5;
    }
    out
}

/// Does `path` end in `.` + a deliverable extension, in any case (like
/// [`anchored_ext_end`])? Byte-wise: every extension is ascii, so the
/// comparison never crosses a char boundary.
fn ends_with_deliverable_ext(path: &str) -> bool {
    let b = path.as_bytes();
    DELIVERABLE_EXTS.iter().any(|ext| {
        b.len()
            .checked_sub(ext.len() + 1)
            .is_some_and(|s| b[s] == b'.' && b[s + 1..].eq_ignore_ascii_case(ext.as_bytes()))
    })
}

/// What a quoted capture names, or `None`. Mirrors the app's
/// `MediaTags.quotedPath` (superset admission, like the rest of this scan):
/// the quotes' content without the whitespace around it, and a path only when
/// it is shaped like one — anchored (`~/`, `/`, `./`, `../`, a drive letter)
/// or containing a separator, and ending in a deliverable extension. Quotes
/// also close an inline-code span, so a reply that mentions the tag in code
/// and codes another phrase on the same line puts a sentence between two
/// backticks; that sentence was admitted here, claimed, and answered 502 for
/// a file that never existed (V, 2026-12-07).
fn quoted_path(inner: &str) -> Option<String> {
    let t = inner.trim();
    if t.is_empty() {
        return None;
    }
    let b = t.as_bytes();
    let anchored = t.starts_with("~/")
        || t.starts_with('/')
        || t.starts_with("./")
        || t.starts_with("../")
        || (b.len() >= 3
            && b[1] == b':'
            && b[0].is_ascii_alphabetic()
            && (b[2] == b'/' || b[2] == b'\\'));
    if !(anchored || t.contains(['/', '\\'])) {
        return None;
    }
    ends_with_deliverable_ext(t).then(|| t.to_string())
}

/// Capture one tag path starting at offset `i` (just past `MEDIA:`).
fn capture_after(text: &str, i: usize) -> Option<String> {
    let rest_all = &text[i..];
    // `MEDIA:\s*` — Python allows the path on the next line.
    let trimmed = rest_all.trim_start_matches([' ', '\t', '\r', '\n']);
    let line = &trimmed[..trimmed.find('\n').unwrap_or(trimmed.len())];
    if line.is_empty() {
        return None;
    }
    let first = line.as_bytes()[0] as char;
    // Quoted captures are the documented escape hatch for odd names
    // (`MEDIA:'/tmp/stop!.md' keeps its `!`) — a path only when shaped like one.
    if first == '`' || first == '"' || first == '\'' {
        if let Some(close) = line[1..].find(first) {
            return quoted_path(&line[1..1 + close]);
        }
        return None; // no closing quote on this line
    }
    if starts_with_anchor(line) {
        if let Some(end) = anchored_ext_end(line, 0) {
            let path = strip_quote_residue(&line[..end]);
            return plausible_path(path).then(|| path.to_string());
        }
        // No ext-terminated anchor on this line → the bare run is what a
        // Desktop-class parser yields (`/data/map` out of `…/map data.log`).
    }
    // Bare run: to the first whitespace / backtick / double-quote.
    let run_end = line
        .find([' ', '\t', '\r', '`', '"'])
        .unwrap_or(line.len());
    let bare = strip_quote_residue(&line[..run_end]);
    let path = split_trailing_punct(bare);
    plausible_path(path).then(|| path.to_string())
}

// ── Claims store ────────────────────────────────────────────────────────────

#[derive(Debug, Clone)]
pub struct ClaimEntry {
    pub device: String,
    /// Bound session — a claim is scoped to (device, session, path); kept
    /// for log/debug parity and future per-session accounting.
    #[allow(dead_code)]
    pub session_id: String,
    pub path: String,
    pub kind: Kind,
    pub mime: String,
    pub size: u64,
    /// `[[audio_as_voice]]` marker on the matching message (audio only).
    #[allow(dead_code)]
    pub voice: bool,
    pub expires_at: Instant,
}

/// media_id → claim, with TTL eviction and a per-device live-claim cap.
/// Mutex-guarded map: claims are rare (a tile render), streams don't touch it.
#[derive(Default)]
pub struct MediaClaims {
    inner: Mutex<HashMap<String, ClaimEntry>>,
}

impl MediaClaims {
    pub fn new() -> Self {
        Self::default()
    }

    fn rand_id() -> String {
        use base64::Engine as _;
        let mut buf = [0u8; 16]; // 128 random bits
        getrandom::getrandom(&mut buf).expect("OS entropy");
        base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(buf)
    }

    /// Mint a fresh claim; returns its `media_id`.
    pub fn insert(
        &self,
        device: &str,
        session_id: &str,
        path: &str,
        kind: Kind,
        mime: &str,
        size: u64,
        voice: bool,
        ttl: Duration,
        max_per_device: usize,
    ) -> String {
        let mut g = self.inner.lock().expect("claims lock");
        let now = Instant::now();
        g.retain(|_, e| e.expires_at > now);
        // Per-device cap: evict that device's soonest-expiring claims.
        while g.values().filter(|e| e.device == device).count() >= max_per_device {
            let victim = g
                .iter()
                .filter(|(_, e)| e.device == device)
                .min_by_key(|(_, e)| e.expires_at)
                .map(|(k, _)| k.clone());
            match victim {
                Some(k) => {
                    g.remove(&k);
                }
                None => break,
            }
        }
        loop {
            let id = Self::rand_id();
            if !g.contains_key(&id) {
                g.insert(
                    id.clone(),
                    ClaimEntry {
                        device: device.to_string(),
                        session_id: session_id.to_string(),
                        path: path.to_string(),
                        kind,
                        mime: mime.to_string(),
                        size,
                        voice,
                        expires_at: now + ttl,
                    },
                );
                return id;
            }
        }
    }

    /// Look up a live claim for `device` — expired or foreign ids are the
    /// same miss (generic 403, never a reason).
    pub fn get_for(&self, id: &str, device: &str) -> Option<ClaimEntry> {
        let mut g = self.inner.lock().expect("claims lock");
        let now = Instant::now();
        g.retain(|_, e| e.expires_at > now);
        g.get(id)
            .filter(|e| e.device == device)
            .filter(|e| e.expires_at > now)
            .cloned()
    }
}

// ── Per-device concurrent stream slots (M2, contract §3) ───────────────────

/// Counts live GET streams per device. A slot is an RAII guard that rides
/// inside the streamed body: normal end (EOF / budget / deadline / idle),
/// error, or hyper dropping the body on a client abort all Drop the guard,
/// releasing the slot — no explicit release path to forget.
#[derive(Default)]
pub struct StreamSlots {
    inner: std::sync::Arc<Mutex<HashMap<String, usize>>>,
}

impl StreamSlots {
    pub fn new() -> Self {
        Self::default()
    }

    /// Take one of `max` slots for `device`; `None` (→ 429 `rate_limited`)
    /// when the device already holds `max` concurrent streams.
    pub fn acquire(&self, device: &str, max: usize) -> Option<StreamSlotGuard> {
        let mut g = self.inner.lock().expect("stream slots lock");
        let n = g.entry(device.to_string()).or_insert(0);
        if *n >= max {
            return None;
        }
        *n += 1;
        Some(StreamSlotGuard {
            device: device.to_string(),
            inner: self.inner.clone(),
        })
    }

    /// Live streams held by `device` (tests).
    #[cfg(test)]
    fn held(&self, device: &str) -> usize {
        self.inner
            .lock()
            .expect("stream slots lock")
            .get(device)
            .copied()
            .unwrap_or(0)
    }
}

/// Releases one device slot on drop. `Send + 'static` so it can ride inside
/// the response body stream; dropping that stream (client abort included)
/// is the release path.
pub struct StreamSlotGuard {
    device: String,
    inner: std::sync::Arc<Mutex<HashMap<String, usize>>>,
}

impl Drop for StreamSlotGuard {
    fn drop(&mut self) {
        let mut g = self.inner.lock().expect("stream slots lock");
        match g.get_mut(&self.device) {
            Some(n) => {
                *n = n.saturating_sub(1);
                if *n == 0 {
                    g.remove(&self.device);
                }
            }
            None => {
                g.insert(self.device.clone(), 0);
            }
        }
    }
}

// ── Percent-encoding for upstream URLs ──────────────────────────────────────

/// Percent-encode everything outside RFC 3986 unreserved — a claimed path or
/// session id never injects separators or headers into the upstream request.
fn pct_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char)
            }
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

// ── Range parsing (single range; multi-range uses the first) ────────────────

#[derive(Debug, PartialEq)]
pub enum RangeSpec {
    FromTo(u64, u64),
    From(u64),
    Suffix(u64),
}

pub fn parse_range(h: &str) -> Option<RangeSpec> {
    let h = h.trim();
    let spec = h.strip_prefix("bytes=")?.trim();
    let first = spec.split(',').next()?.trim(); // multi-range → first range
    let (a, b) = first.split_once('-')?;
    let a = a.trim();
    let b = b.trim();
    match (a.is_empty(), b.is_empty()) {
        (false, false) => Some(RangeSpec::FromTo(a.parse().ok()?, b.parse().ok()?)),
        (false, true) => Some(RangeSpec::From(a.parse().ok()?)),
        (true, false) => Some(RangeSpec::Suffix(b.parse().ok()?)),
        (true, true) => None,
    }
}

/// Resolve against a known size → inclusive (start, end); `None` → 416.
fn resolve_range(spec: &RangeSpec, size: u64) -> Option<(u64, u64)> {
    if size == 0 {
        return None;
    }
    let last = size - 1;
    match spec {
        RangeSpec::FromTo(a, b) => (a <= b && *a <= last).then(|| (*a, (*b).min(last))),
        RangeSpec::From(a) => (*a <= last).then_some((*a, last)),
        RangeSpec::Suffix(n) => (*n > 0).then(|| (size - (*n).min(size), last)),
    }
}

// ── Upstream HTTP plumbing ──────────────────────────────────────────────────

/// One streamed upstream exchange: head parsed, body still on the wire.
pub struct UpstreamHead {
    pub status: u16,
    pub headers: Vec<(String, String)>,
    /// Bytes already read past the head terminator (start of the body).
    pub buffered: Vec<u8>,
    stream: TcpStream,
}

impl UpstreamHead {
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }

    /// Consume the socket, streaming the remaining body in ≤64 KiB chunks.
    /// `budget` caps the total; the deadline caps the whole exchange; each
    /// read gets `STREAM_IDLE_TIMEOUT`. `slot` (when present) rides in the
    /// stream state: its Drop — end of body, error, or hyper discarding the
    /// body on client abort — releases the per-device stream slot. Ends
    /// cleanly at EOF or budget.
    pub fn into_body_stream(
        self,
        budget: u64,
        deadline: Instant,
        slot: Option<StreamSlotGuard>,
    ) -> Body {
        let stream = self.stream;
        Body::from_stream(futures_util::stream::unfold(
            (stream, self.buffered, budget, deadline, slot),
            |(mut s, mut buf, mut left, deadline, slot)| async move {
                if left == 0 || Instant::now() >= deadline {
                    return None;
                }
                if buf.is_empty() {
                    let mut chunk = vec![0u8; COPY_BUF.min(left as usize)];
                    let n = match tokio::time::timeout(STREAM_IDLE_TIMEOUT, s.read(&mut chunk))
                        .await
                    {
                        Ok(Ok(0)) | Err(_) => return None, // EOF or idle timeout
                        Ok(Err(_)) => return None,
                        Ok(Ok(n)) => n,
                    };
                    if n == 0 {
                        return None;
                    }
                    chunk.truncate(n);
                    buf = chunk;
                } else {
                    let take = (buf.len() as u64).min(left) as usize;
                    let rest = buf.split_off(take);
                    left = left.saturating_sub(take as u64);
                    buf.shrink_to_fit();
                    return Some((
                        Ok::<Bytes, std::io::Error>(Bytes::from(buf)),
                        (s, rest, left, deadline, slot),
                    ));
                }
                let take = (buf.len() as u64).min(left) as usize;
                let rest = if take < buf.len() {
                    buf.split_off(take)
                } else {
                    Vec::new()
                };
                left = left.saturating_sub(take as u64);
                Some((
                    Ok::<Bytes, std::io::Error>(Bytes::from(buf)),
                    (s, rest, left, deadline, slot),
                ))
            },
        ))
    }
}

/// `host:port` of the dashboard, from the configured `ws://host:port/...` URL.
fn upstream_authority(upstream: &str) -> Option<String> {
    let rest = upstream.strip_prefix("ws://")?;
    let auth = rest.split('/').next()?;
    (!auth.is_empty()).then(|| auth.to_string())
}

/// Open one HTTP/1.0 exchange (close-delimited) and parse the response head.
/// `extra` carries optional request headers (e.g. `Range`).
async fn open_upstream(
    authority: &str,
    token: &str,
    method: &str,
    path_and_query: &str,
    extra: &[(&str, &str)],
) -> Result<UpstreamHead, String> {
    let work = async {
        let mut s = tokio::net::TcpStream::connect(authority)
            .await
            .map_err(|e| format!("connect: {e}"))?;
        let mut extra_hdr = String::new();
        for (k, v) in extra {
            extra_hdr.push_str(&format!("{k}: {v}\r\n"));
        }
        let req = format!(
            "{method} {path_and_query} HTTP/1.0\r\nHost: {authority}\r\n\
             X-Hermes-Session-Token: {token}\r\nAccept: */*\r\n{extra_hdr}\r\n"
        );
        s.write_all(req.as_bytes())
            .await
            .map_err(|e| format!("write: {e}"))?;
        let mut buf = Vec::new();
        let mut chunk = [0u8; 8192];
        loop {
            let n = s.read(&mut chunk).await.map_err(|e| format!("read: {e}"))?;
            if n == 0 {
                return Err("connection closed before head".into());
            }
            buf.extend_from_slice(&chunk[..n]);
            if buf.len() > MAX_HEAD_BYTES {
                return Err("response head too large".into());
            }
            if buf.windows(4).any(|w| w == b"\r\n\r\n") {
                break;
            }
        }
        let head_end = buf
            .windows(4)
            .position(|w| w == b"\r\n\r\n")
            .ok_or("malformed response")?;
        let head = String::from_utf8_lossy(&buf[..head_end]).to_string();
        let status: u16 = head
            .split_whitespace()
            .nth(1)
            .and_then(|s| s.parse().ok())
            .ok_or("bad status line")?;
        let headers = head
            .lines()
            .skip(1)
            .filter_map(|l| {
                let (k, v) = l.split_once(':')?;
                Some((k.trim().to_string(), v.trim().to_string()))
            })
            .collect();
        Ok(UpstreamHead {
            status,
            headers,
            buffered: buf[head_end + 4..].to_vec(),
            stream: s,
        })
    };
    tokio::time::timeout(PROBE_TIMEOUT, work)
        .await
        .map_err(|_| "upstream timeout".to_string())?
}

/// Buffered JSON exchange with a bigger ceiling than `api::forward` — one
/// transcript page can exceed its 1 MiB.
async fn forward_json(
    authority: &str,
    token: &str,
    path_and_query: &str,
) -> Result<(u16, Vec<u8>), String> {
    let mut up = open_upstream(authority, token, "GET", path_and_query, &[]).await?;
    let mut body = std::mem::take(&mut up.buffered);
    let mut s = up.stream;
    let mut chunk = [0u8; 8192];
    loop {
        let n = tokio::time::timeout(PROBE_TIMEOUT, s.read(&mut chunk))
            .await
            .map_err(|_| "upstream timeout".to_string())?
            .map_err(|e| format!("read: {e}"))?;
        if n == 0 {
            break;
        }
        body.extend_from_slice(&chunk[..n]);
        if body.len() > MAX_PAGE_BYTES {
            return Err("transcript page too large".into());
        }
    }
    Ok((up.status, body))
}

// ── Error model (contract §4) ───────────────────────────────────────────────

fn err(status: StatusCode, code: &str) -> Response {
    (
        status,
        axum::Json(serde_json::json!({ "error": code })),
    )
        .into_response()
}

/// FNV-1a path-hash prefix — same log convention as device fingerprints
/// (metrics::fingerprint): correlation without storing the path.
fn path_hash(p: &str) -> String {
    crate::metrics::fingerprint(p.as_bytes())[..12].to_string()
}

/// N18-S (R6 B4): one info line per claim outcome that used to leave no
/// trace (`not_found`, `denied`, `too_large`, `unsupported_media`,
/// `upstream`) — the "admitted" convention: outcome code, HTTP status and
/// `path_hash`, never a full path, never content. Every claim outcome is
/// now visible in the sidecar journal.
fn log_claim_outcome(outcome: &str, status: StatusCode, path: &str) {
    tracing::info!(
        outcome = %outcome,
        status = status.as_u16(),
        path_hash = %path_hash(path),
        "media claim outcome"
    );
}

// ── Transcript scan ─────────────────────────────────────────────────────────

/// Find the claimed path in the session transcript. `Ok(Some(voice))` =
/// admitted (voice: the matching message carried `[[audio_as_voice]]`);
/// `Ok(None)` = not this session's media (generic 403); `Err` = dashboard
/// unreachable — 502, distinct from an admission decision.
async fn find_in_session(
    authority: &str,
    token: &str,
    session_id: &str,
    want_path: &str,
) -> Result<Option<bool>, String> {
    let sid = pct_encode(session_id);
    for page in 0..TRANSCRIPT_MAX_PAGES {
        let offset = page * TRANSCRIPT_PAGE;
        let pq = format!(
            "/api/sessions/{sid}/messages?order=oldest&limit={TRANSCRIPT_PAGE}&offset={offset}&inline_images=false"
        );
        let (status, body) = forward_json(authority, token, &pq).await?;
        if status == 404 {
            // Unknown session is an admission failure, not a transport one.
            return Ok(None);
        }
        if status != 200 {
            return Err(format!("transcript status {status}"));
        }
        let v: serde_json::Value = serde_json::from_slice(&body)
            .map_err(|e| format!("transcript not JSON: {e}"))?;
        let messages = v
            .get("messages")
            .and_then(|m| m.as_array())
            .ok_or("transcript has no messages array")?;
        let returned = messages.len();
        for msg in messages {
            // MEDIA: tags live in the message text: `content` and the
            // display projection `display_content`, when strings.
            let mut voice = false;
            let mut found = false;
            for key in ["content", "display_content"] {
                let Some(text) = msg.get(key).and_then(|c| c.as_str()) else {
                    continue;
                };
                if text.contains("[[audio_as_voice]]") {
                    voice = true;
                }
                if media_tag_paths(text).iter().any(|p| p == want_path) {
                    found = true;
                }
            }
            if found {
                return Ok(Some(voice));
            }
        }
        if returned < TRANSCRIPT_PAGE {
            return Ok(None); // scanned the whole session, no match
        }
    }
    Ok(None) // scan budget exhausted — treat as not admitted
}

// ── Size/mime probe ─────────────────────────────────────────────────────────

/// What the probe (and stream) failures map to — contract §3's table.
#[derive(Debug, PartialEq)]
pub enum Probe {
    Ok(u64, String),
    NotFound,
    Denied,
    TooLarge,
    Unsupported,
    Upstream,
}

fn probe_err(status: u16) -> Probe {
    match status {
        404 => Probe::NotFound,
        403 => Probe::Denied,
        413 => Probe::TooLarge,
        415 => Probe::Unsupported,
        _ => Probe::Upstream,
    }
}

/// Learn size+mime from the dashboard without pulling the file: HEAD the
/// stream route for audio/video, else `Range: bytes=0-0` on download (the
/// dashboard has no HEAD on download — FastAPI GET routes get none).
async fn probe_file(
    authority: &str,
    token: &str,
    kind: Kind,
    path: &str,
    max_bytes: u64,
) -> Probe {
    // Inline kinds relay through /api/files/stream, which the dashboard
    // 415s for non-streamable extensions — mirror that decision locally so
    // classification drift surfaces as `unsupported_media`, not a mystery.
    if kind.streams_inline() && !is_streamable(path) {
        return Probe::Unsupported;
    }
    let path_enc = pct_encode(path);
    let probe = if kind.streams_inline() {
        open_upstream(
            authority,
            token,
            "HEAD",
            &format!("/api/files/stream?path={path_enc}"),
            &[],
        )
        .await
        .and_then(|up| {
            if up.status != 200 {
                return Ok(probe_err(up.status));
            }
            let size = up
                .header("content-length")
                .and_then(|v| v.parse::<u64>().ok())
                .ok_or("probe without content-length")?;
            let mime = up.header("content-type").unwrap_or("application/octet-stream");
            Ok(Probe::Ok(size, mime.to_string()))
        })
    } else {
        open_upstream(
            authority,
            token,
            "GET",
            &format!("/api/files/download?path={path_enc}"),
            &[("Range", "bytes=0-0")],
        )
        .await
        .and_then(|up| match up.status {
            206 => {
                // Content-Range: bytes 0-0/<total>
                let cr = up.header("content-range").ok_or("206 without content-range")?;
                let total = cr
                    .rsplit('/')
                    .next()
                    .and_then(|t| t.trim().parse::<u64>().ok())
                    .ok_or("unparsable content-range")?;
                let mime = up.header("content-type").unwrap_or("application/octet-stream");
                Ok(Probe::Ok(total, mime.to_string()))
            }
            200 => {
                // Range ignored upstream: full body announced.
                let size = up
                    .header("content-length")
                    .and_then(|v| v.parse::<u64>().ok())
                    .ok_or("probe without content-length")?;
                let mime = up.header("content-type").unwrap_or("application/octet-stream");
                Ok(Probe::Ok(size, mime.to_string()))
            }
            other => Ok(probe_err(other)),
        })
    };
    match probe {
        Ok(Probe::Ok(size, _mime)) if size > max_bytes => Probe::TooLarge,
        other => other.unwrap_or(Probe::Upstream),
    }
}

// ── Route: POST /v1/media/claim ─────────────────────────────────────────────

pub async fn claim(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    // M2: dedicated per-IP media-request bucket (not the shared `/ws`
    // budget) — a media burst cannot starve chat reconnects.
    if !state.limits.media_request.check(addr.ip()) {
        state.metrics.rate_limited_media_request();
        return err(StatusCode::TOO_MANY_REQUESTS, "rate_limited");
    }
    let hdr = |n: &str| {
        headers
            .get(n)
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default()
            .to_string()
    };
    let (device, nonce, sig) = (
        hdr("x-karga-device"),
        hdr("x-karga-nonce"),
        hdr("x-karga-sig"),
    );
    let devices = state.devices.current();
    // M2: media routes burn nonces from the dedicated media pool
    // (`GET /challenge?for=media`); a chat-pool nonce is unknown here (401).
    if let Err(reason) =
        crate::auth::verify(&devices, &state.media_challenges, &device, &nonce, &sig)
    {
        tracing::warn!(ip = %addr.ip(), reason, path = "/v1/media/claim", "api request rejected");
        return StatusCode::UNAUTHORIZED.into_response();
    }
    if !state.media_claims.check(device.clone()) {
        return err(StatusCode::TOO_MANY_REQUESTS, "rate_limited");
    }
    let media_cfg = &state.cfg.media;

    let parsed: Option<(String, String)> = if body.len() <= MAX_CLAIM_BODY {
        serde_json::from_slice::<serde_json::Value>(&body)
            .ok()
            .and_then(|v| {
                let sid = v.get("session_id")?.as_str()?.trim().to_string();
                let path = v.get("path")?.as_str()?.to_string();
                (!sid.is_empty() && !path.is_empty()).then_some((sid, path))
            })
    } else {
        None
    };
    let Some((session_id, path)) = parsed else {
        return err(StatusCode::BAD_REQUEST, "bad_request");
    };
    if let Some(reason) = path_shape_fault(&path) {
        // `..` and shape tricks are admissions, not shape errors — one
        // generic 403 with the rest (contract §2); the reason stays in the log,
        // the path only as a hash (this module's header: never a full path).
        state.metrics.media_claim_rejection();
        tracing::info!(
            path_hash = %path_hash(&path),
            reason,
            "media claim rejected: not shaped like a path"
        );
        return err(StatusCode::FORBIDDEN, "claim_rejected");
    }

    let Some(authority) = upstream_authority(&state.cfg.upstream) else {
        log_claim_outcome("upstream", StatusCode::BAD_GATEWAY, &path);
        return err(StatusCode::BAD_GATEWAY, "upstream");
    };

    // Admission: the exact path must occur in this session's transcript.
    let voice = match find_in_session(&authority, &state.cfg.dashboard_token, &session_id, &path)
        .await
    {
        Ok(Some(voice)) => Some(voice),
        Ok(None) => {
            state.metrics.media_claim_rejection();
            tracing::info!(
                path_hash = %path_hash(&path),
                "media claim rejected: not in session"
            );
            return err(StatusCode::FORBIDDEN, "claim_rejected");
        }
        Err(e) => {
            tracing::warn!(error = %e, path_hash = %path_hash(&path), "transcript read failed");
            return err(StatusCode::BAD_GATEWAY, "upstream");
        }
    };
    let voice = voice.unwrap_or(false);

    let kind = classify(&path);
    let size_mime = match probe_file(
        &authority,
        &state.cfg.dashboard_token,
        kind,
        &path,
        media_cfg.max_bytes,
    )
    .await
    {
        Probe::Ok(size, mime) => (size, mime),
        Probe::NotFound => {
            state.metrics.media_claim_rejection();
            log_claim_outcome("not_found", StatusCode::NOT_FOUND, &path);
            return err(StatusCode::NOT_FOUND, "not_found");
        }
        Probe::Denied => {
            state.metrics.media_claim_rejection();
            log_claim_outcome("denied", StatusCode::FORBIDDEN, &path);
            return err(StatusCode::FORBIDDEN, "denied");
        }
        Probe::TooLarge => {
            state.metrics.media_claim_rejection();
            log_claim_outcome("too_large", StatusCode::PAYLOAD_TOO_LARGE, &path);
            return err(StatusCode::PAYLOAD_TOO_LARGE, "too_large");
        }
        Probe::Unsupported => {
            state.metrics.media_claim_rejection();
            log_claim_outcome(
                "unsupported_media",
                StatusCode::UNSUPPORTED_MEDIA_TYPE,
                &path,
            );
            return err(StatusCode::UNSUPPORTED_MEDIA_TYPE, "unsupported_media");
        }
        Probe::Upstream => {
            log_claim_outcome("upstream", StatusCode::BAD_GATEWAY, &path);
            return err(StatusCode::BAD_GATEWAY, "upstream");
        }
    };
    let name = path
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or(&path)
        .to_string();
    let voice = voice && kind == Kind::Audio;
    let media_id = state.media.insert(
        &device,
        &session_id,
        &path,
        kind,
        &mime_of(&path),
        size_mime.0,
        voice,
        Duration::from_secs(media_cfg.claim_ttl_secs),
        media_cfg.claims_per_device,
    );
    state.metrics.media_claim();
    tracing::info!(
        media_id = %media_id,
        kind = kind.as_str(),
        size = size_mime.0,
        path_hash = %path_hash(&path),
        "media claim admitted"
    );
    axum::Json(serde_json::json!({
        "media_id": media_id,
        "kind": kind.as_str(),
        "mime": mime_of(&path),
        "size": size_mime.0,
        "name": name,
        "voice": voice,
    }))
    .into_response()
}

// ── Route: GET|HEAD /v1/media/{media_id} ────────────────────────────────────

pub async fn fetch(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    axum::extract::Path(media_id): axum::extract::Path<String>,
    method: Method,
    headers: HeaderMap,
    uri: Uri,
) -> Response {
    // M2: dedicated per-IP media-request bucket (not the shared `/ws`
    // budget) and the dedicated media nonce pool.
    if !state.limits.media_request.check(addr.ip()) {
        state.metrics.rate_limited_media_request();
        return err(StatusCode::TOO_MANY_REQUESTS, "rate_limited");
    }
    let hdr = |n: &str| {
        headers
            .get(n)
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default()
            .to_string()
    };
    let (device, nonce, sig) = (
        hdr("x-karga-device"),
        hdr("x-karga-nonce"),
        hdr("x-karga-sig"),
    );
    let devices = state.devices.current();
    if let Err(reason) =
        crate::auth::verify(&devices, &state.media_challenges, &device, &nonce, &sig)
    {
        tracing::warn!(ip = %addr.ip(), reason, path = %uri.path(), "api request rejected");
        return StatusCode::UNAUTHORIZED.into_response();
    }
    // Unknown / expired / another device's id — one generic body.
    let Some(claim) = state.media.get_for(&media_id, &device) else {
        return err(StatusCode::FORBIDDEN, "forbidden");
    };
    let Some(authority) = upstream_authority(&state.cfg.upstream) else {
        return err(StatusCode::BAD_GATEWAY, "upstream");
    };
    let max_bytes = state.cfg.media.max_bytes;
    let path_enc = pct_encode(&claim.path);
    let route = if claim.kind.streams_inline() {
        "/api/files/stream"
    } else {
        "/api/files/download"
    };

    if method == Method::HEAD {
        // Headers only: probe size/mime, never a body (contract §3).
        return match probe_file(&authority, &state.cfg.dashboard_token, claim.kind, &claim.path, max_bytes)
            .await
        {
            Probe::Ok(size, mime) => {
                state.metrics.media_stream();
                Response::builder()
                    .status(StatusCode::OK)
                    .header("content-length", size.to_string())
                    .header("content-type", mime)
                    .header("accept-ranges", "bytes")
                    .header("x-content-type-options", "nosniff")
                    .body(Body::empty())
                    .unwrap_or_else(|_| err(StatusCode::INTERNAL_SERVER_ERROR, "upstream"))
            }
            Probe::NotFound => err(StatusCode::NOT_FOUND, "not_found"),
            Probe::Denied => err(StatusCode::FORBIDDEN, "denied"),
            Probe::TooLarge => err(StatusCode::PAYLOAD_TOO_LARGE, "too_large"),
            Probe::Unsupported => err(StatusCode::UNSUPPORTED_MEDIA_TYPE, "unsupported_media"),
            Probe::Upstream => err(StatusCode::BAD_GATEWAY, "upstream"),
        };
    }

    // GET — single Range (multi-range uses the first), resolved against the
    // size learned at claim time for the 416 pre-check.
    let range = headers
        .get("range")
        .and_then(|v| v.to_str().ok())
        .and_then(parse_range);
    let range_hdr = match range.as_ref() {
        Some(spec) => match resolve_range(spec, claim.size) {
            Some((a, b)) => Some(format!("bytes={a}-{b}")),
            None => return err_with_range(claim.size),
        },
        None => None,
    };
    let extra: Vec<(&str, String)> = match &range_hdr {
        Some(v) => vec![("Range", v.clone())],
        None => vec![],
    };
    let extra_ref: Vec<(&str, &str)> = extra.iter().map(|(k, v)| (*k, v.as_str())).collect();

    // M2: per-device concurrent-stream slot — held by the streamed body,
    // released when the transfer ends or the client aborts (contract §3).
    // Refused before the upstream connection is dialed.
    let Some(slot) = state
        .media_streams
        .acquire(&device, state.cfg.media.max_streams_per_device)
    else {
        state.metrics.media_stream_refused();
        return err(StatusCode::TOO_MANY_REQUESTS, "rate_limited");
    };

    let opened = open_upstream(
        &authority,
        &state.cfg.dashboard_token,
        "GET",
        &format!("{route}?path={path_enc}"),
        &extra_ref,
    )
    .await;
    let up = match opened {
        Ok(up) => up,
        Err(e) => {
            tracing::warn!(error = %e, media_id = %media_id, "media upstream failure");
            return err(StatusCode::BAD_GATEWAY, "upstream");
        }
    };
    if up.status == 416 {
        return err(StatusCode::RANGE_NOT_SATISFIABLE, "range_not_satisfiable");
    }
    if up.status >= 400 {
        let resp = match up.status {
            404 => err(StatusCode::NOT_FOUND, "not_found"),
            403 => err(StatusCode::FORBIDDEN, "denied"),
            413 => err(StatusCode::PAYLOAD_TOO_LARGE, "too_large"),
            415 => err(StatusCode::UNSUPPORTED_MEDIA_TYPE, "unsupported_media"),
            _ => err(StatusCode::BAD_GATEWAY, "upstream"),
        };
        tracing::info!(media_id = %media_id, status = up.status, "media stream refused upstream");
        return resp;
    }
    let status = StatusCode::from_u16(up.status).unwrap_or(StatusCode::OK);
    let declared = up
        .header("content-length")
        .and_then(|v| v.parse::<u64>().ok())
        .unwrap_or(0);
    if declared > max_bytes {
        return err(StatusCode::PAYLOAD_TOO_LARGE, "too_large");
    }
    let budget = if declared > 0 { declared } else { max_bytes };
    // M2: size-derived slow-link deadline replaces the fixed 600 s.
    let deadline =
        Instant::now() + stream_deadline(budget, state.cfg.media.min_stream_bytes_per_sec);
    let mime = up
        .header("content-type")
        .unwrap_or(claim.mime.as_str())
        .to_string();
    let content_range = up.header("content-range").map(|s| s.to_string());
    state.metrics.media_stream();
    tracing::info!(
        media_id = %media_id,
        status = up.status,
        bytes = budget,
        path_hash = %path_hash(&claim.path),
        "media stream"
    );
    let mut builder = Response::builder()
        .status(status)
        .header("content-type", mime)
        .header("accept-ranges", "bytes")
        .header("x-content-type-options", "nosniff");
    if let Some(cr) = content_range {
        builder = builder.header("content-range", cr);
    }
    if declared > 0 {
        builder = builder.header("content-length", declared.to_string());
    }
    builder
        .body(up.into_body_stream(budget, deadline, Some(slot)))
        .unwrap_or_else(|_| err(StatusCode::INTERNAL_SERVER_ERROR, "upstream"))
}

/// 416 with `Content-Range: bytes */<size>` and the JSON error body.
fn err_with_range(size: u64) -> Response {
    let body = serde_json::json!({ "error": "range_not_satisfiable" }).to_string();
    Response::builder()
        .status(StatusCode::RANGE_NOT_SATISFIABLE)
        .header("content-type", "application/json")
        .header("content-range", format!("bytes */{size}"))
        .body(Body::from(body))
        .unwrap_or_else(|_| err(StatusCode::RANGE_NOT_SATISFIABLE, "range_not_satisfiable"))
}

#[cfg(test)]
mod tests {
    use super::*;

    // ── grammar ─────────────────────────────────────────────────────────────

    fn paths(text: &str) -> Vec<String> {
        media_tag_paths(text)
    }

    #[test]
    fn grammar_bare_absolute_and_home() {
        assert_eq!(paths("see MEDIA:/home/user/rapport.png now"), vec!["/home/user/rapport.png"]);
        assert_eq!(paths("MEDIA:~/shots/screen.png"), vec!["~/shots/screen.png"]);
        assert_eq!(paths("MEDIA:C:\\out\\早报.pdf（782.6 KB）"), vec!["C:\\out\\早报.pdf"]);
    }

    #[test]
    fn grammar_quoted_needs_a_path_shape() {
        // the escape hatch for odd names: anchored, every character inside kept
        assert_eq!(
            paths("MEDIA:'/tmp/stop!.md' tail"),
            vec!["/tmp/stop!.md"]
        );
        assert_eq!(
            paths(r#"MEDIA:"/data/my file June.pdf" next"#),
            vec!["/data/my file June.pdf"]
        );
        assert_eq!(paths("MEDIA:`/x/a b.ogg`"), vec!["/x/a b.ogg"]);
        assert_eq!(paths("MEDIA:`./notes/plan.md`"), vec!["./notes/plan.md"]);
        assert_eq!(paths("MEDIA:'../out/a.PNG'"), vec!["../out/a.PNG"]);
        // the whitespace around the content is not part of the path
        assert_eq!(paths("MEDIA:' /tmp/a.png '"), vec!["/tmp/a.png"]);
        // not shaped like a path: prose, like a bare word without quotes
        assert!(paths("MEDIA:'report.md'").is_empty());
        assert!(paths("MEDIA:'important'").is_empty());
        assert!(paths("MEDIA:'/x/a.exe'").is_empty());
        // the same file, unquoted, still comes through the bare run
        assert_eq!(paths("MEDIA:/x/a.exe"), vec!["/x/a.exe"]);
    }

    #[test]
    fn grammar_a_mention_in_code_grows_no_path_out_of_the_prose() {
        // V, 2026-12-07: the sentence between two code spans was admitted here, claimed,
        // forwarded to the dashboard and answered 502 for a file that never existed
        assert!(paths(
            "It prints the posts as a relay payload with a `MEDIA:` line per photo. Sender checks and text \
             sanitising kept; `MEDIA:` is neutralised in the text."
        )
        .is_empty());
        assert!(paths(
            "One `MEDIA:` line per post, email text marked untrusted). Telegram stays available behind \
             `MEDIA:` for the others."
        )
        .is_empty());
        // a real tag after the mention, on the same line, is still found
        assert_eq!(
            paths("`MEDIA:` is the tag; `MEDIA:/x/a.png` ends the reply"),
            vec!["/x/a.png"]
        );
    }

    #[test]
    fn path_shape_fault_names_what_the_app_would_never_claim() {
        // what the app's parser names: anchored, bare, spaced, extensionless, unknown extension
        assert_eq!(path_shape_fault("/home/user/my docs/report June.pdf"), None);
        assert_eq!(path_shape_fault("report.md"), None);
        assert_eq!(path_shape_fault("/etc/caddy/Caddyfile"), None);
        assert_eq!(path_shape_fault("/x/a.exe"), None);
        assert_eq!(path_shape_fault("~/shots/screen.png"), None);
        // the prose capture of 2026-12-07, as the app sent it and trimmed
        assert_eq!(
            path_shape_fault(" line per photo. Sender checks and text sanitising kept; "),
            Some("whitespace around it")
        );
        assert_eq!(
            path_shape_fault("line per photo. Sender checks and text sanitising kept;"),
            Some("no separator but whitespace in it")
        );
        assert_eq!(
            path_shape_fault("important"),
            Some("neither a separator nor an extension")
        );
        assert_eq!(path_shape_fault("a\nb.png"), Some("NUL, CR or LF in it"));
        assert_eq!(
            path_shape_fault("../../etc/passwd"),
            Some("a parent-directory component")
        );
        assert_eq!(
            path_shape_fault(&"a".repeat(MAX_PATH_BYTES + 1)),
            Some("too long")
        );
    }

    #[test]
    fn grammar_anchored_interior_spaces_stop_at_ext() {
        assert_eq!(
            paths("MEDIA:~/shots/screen 2026 deep.png and prose"),
            vec!["~/shots/screen 2026 deep.png"]
        );
        // unknown-ext with spaces → the bare run, like Desktop
        assert_eq!(paths("MEDIA:/data/map data.log"), vec!["/data/map"]);
    }

    #[test]
    fn grammar_glued_tags_split() {
        assert_eq!(
            paths("MEDIA:/a.pngMEDIA:/b.png"),
            vec!["/a.png", "/b.png"]
        );
    }

    #[test]
    fn grammar_sentence_punctuation_bare_only() {
        assert_eq!(paths("open MEDIA:/tmp/a.pdf."), vec!["/tmp/a.pdf"]);
        // quoted keeps its punctuation
        assert_eq!(paths("open MEDIA:'/tmp/a.pdf'."), vec!["/tmp/a.pdf"]);
        // multi-extension runs past .tar to .gz
        assert_eq!(
            paths("MEDIA:/x/archive.tar.gz."),
            vec!["/x/archive.tar.gz"]
        );
        assert_eq!(paths("MEDIA:/x/archive.tar.gz next"), vec!["/x/archive.tar.gz"]);
    }

    #[test]
    fn grammar_emphasis_wrapped_and_relative() {
        assert_eq!(paths("**MEDIA:/x/out.pdf**"), vec!["/x/out.pdf"]);
        assert_eq!(paths("MEDIA:report.md here"), vec!["report.md"]);
        // Caddyfile-style extensionless absolute (bare run, plausible by /)
        assert_eq!(paths("MEDIA:/etc/caddy/Caddyfile ok"), vec!["/etc/caddy/Caddyfile"]);
    }

    #[test]
    fn grammar_drops_prose() {
        // No separator, no dotted file → prose, never claimable.
        assert!(paths("MEDIA:important").is_empty());
        assert!(paths("MEDIA:...").is_empty());
        // A quoted capture must close on the same line.
        assert!(paths("MEDIA:\"unclosed.png").is_empty());
        // The `MEDIA:` literal matches inside MULTIMEDIA: too — Python and
        // Desktop behave the same (no word boundary in the grammar).
        assert_eq!(paths("check MULTIMEDIA:/x/a.png"), vec!["/x/a.png"]);
        // case-insensitive scanner (Python parity; superset of Desktop)
        assert_eq!(paths("media:/x/a.PNG"), vec!["/x/a.PNG"]);
    }

    #[test]
    fn classify_and_mime_match_hermes_dispatch() {
        assert_eq!(classify("/x/a.png"), Kind::Image);
        assert_eq!(classify("/x/a.JPG"), Kind::Image);
        assert_eq!(classify("/x/a.mp3"), Kind::Audio);
        assert_eq!(classify("/x/a.opus"), Kind::Audio);
        assert_eq!(classify("/x/a.mp4"), Kind::Video);
        assert_eq!(classify("/x/a.3gp"), Kind::Video);
        assert_eq!(classify("/x/app.apk"), Kind::Apk);
        assert_eq!(classify("/x/r.pdf"), Kind::Document);
        assert_eq!(classify("/x/r.tar.gz"), Kind::Document);
        assert_eq!(mime_of("/x/a.png"), "image/png");
        assert_eq!(mime_of("/x/app.apk"), "application/vnd.android.package-archive");
        assert_eq!(mime_of("/x/weird.xyz"), "application/octet-stream");
        assert!(is_streamable("/x/a.mp4") && is_streamable("/x/a.opus"));
        assert!(!is_streamable("/x/a.pdf"));
    }

    #[test]
    fn range_parsing_and_resolution() {
        assert_eq!(parse_range("bytes=0-499"), Some(RangeSpec::FromTo(0, 499)));
        assert_eq!(parse_range("bytes=500-"), Some(RangeSpec::From(500)));
        assert_eq!(parse_range("bytes=-500"), Some(RangeSpec::Suffix(500)));
        // multi-range → first
        assert_eq!(
            parse_range("bytes=0-1,5-9"),
            Some(RangeSpec::FromTo(0, 1))
        );
        assert_eq!(parse_range("bytes=abc"), None);
        assert_eq!(parse_range("items=0-1"), None);
        let size = 1000;
        assert_eq!(resolve_range(&RangeSpec::FromTo(0, 499), size), Some((0, 499)));
        assert_eq!(resolve_range(&RangeSpec::FromTo(990, 10_000), size), Some((990, 999)));
        assert_eq!(resolve_range(&RangeSpec::From(999), size), Some((999, 999)));
        assert_eq!(resolve_range(&RangeSpec::From(1000), size), None, "start beyond EOF");
        assert_eq!(resolve_range(&RangeSpec::Suffix(100), size), Some((900, 999)));
        assert_eq!(resolve_range(&RangeSpec::Suffix(10_000), size), Some((0, 999)));
        assert_eq!(resolve_range(&RangeSpec::Suffix(0), size), None);
    }

    #[test]
    fn percent_encoding_is_total() {
        assert_eq!(pct_encode("a b/c~d-e.png"), "a%20b%2Fc~d-e.png");
        assert_eq!(pct_encode("/home/user/x.png"), "%2Fhome%2Fuser%2Fx.png");
        assert_eq!(pct_encode("C:\\out\\a b.pdf"), "C%3A%5Cout%5Ca%20b.pdf");
    }

    #[test]
    fn claims_store_ttl_device_binding_and_cap() {
        let claims = MediaClaims::new();
        let id = claims.insert(
            "devA", "s1", "/x/a.png", Kind::Image, "image/png", 10, false,
            Duration::from_secs(3600), 64,
        );
        assert!(claims.get_for(&id, "devA").is_some());
        assert!(claims.get_for(&id, "devB").is_none(), "foreign device is a miss");
        assert!(claims.get_for("nope", "devA").is_none());

        // TTL expiry: a 0-second claim is already gone.
        let id0 = claims.insert(
            "devA", "s1", "/x/b.png", Kind::Image, "image/png", 10, false,
            Duration::from_secs(0), 64,
        );
        assert!(claims.get_for(&id0, "devA").is_none(), "expired claim is a miss");

        // Per-device cap: with room for 2, the third evicts the oldest.
        let i1 = claims.insert("devB", "s", "/1.png", Kind::Image, "", 1, false, Duration::from_secs(3600), 2);
        let i2 = claims.insert("devB", "s", "/2.png", Kind::Image, "", 1, false, Duration::from_secs(3600), 2);
        let i3 = claims.insert("devB", "s", "/3.png", Kind::Image, "", 1, false, Duration::from_secs(3600), 2);
        assert!(claims.get_for(&i1, "devB").is_none(), "oldest evicted");
        assert!(claims.get_for(&i2, "devB").is_some());
        assert!(claims.get_for(&i3, "devB").is_some());
        // Other devices untouched by the eviction.
        assert!(claims.get_for(&id, "devA").is_some());
    }

    #[test]
    fn deliverable_ext_set_matches_hermes() {
        // MEDIA_DELIVERY_EXTS, gateway/platforms/base.py:1289 — pinned so an
        // upstream extension addition shows up here as a diff, not a mystery.
        let mut got: Vec<&str> = DELIVERABLE_EXTS.to_vec();
        got.sort_unstable();
        let mut want = [
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "tiff", "svg", "mp4", "mov", "avi",
            "mkv", "webm", "3gp", "mp3", "m2a", "wav", "ogg", "opus", "m4a", "flac", "pdf",
            "docx", "doc", "odt", "rtf", "txt", "md", "epub", "xlsx", "xls", "ods", "csv",
            "tsv", "json", "xml", "yaml", "yml", "kmz", "kml", "geojson", "gpx", "pptx",
            "ppt", "odp", "key", "zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar", "apk",
            "ipa", "html", "htm",
        ];
        want.sort_unstable();
        assert_eq!(got, want);
        // and no duplicates snuck in
        let uniq = got.iter().collect::<std::collections::BTreeSet<_>>();
        assert_eq!(uniq.len(), got.len());
    }

    #[test]
    fn path_hash_is_a_short_prefix() {
        assert_eq!(path_hash("/x/a.png").len(), 12);
        assert_ne!(path_hash("/x/a.png"), path_hash("/x/b.png"));
    }

    // ── N18-S: claim-outcome log line shape ───────────────────────────

    /// The captured-line sink — same MakeWriter trick the e2e suite uses,
    /// scoped with `with_default` so this unit test owns its subscriber.
    #[derive(Clone)]
    struct LogBuf(Arc<Mutex<String>>);

    impl std::io::Write for LogBuf {
        fn write(&mut self, b: &[u8]) -> std::io::Result<usize> {
            self.0.lock().unwrap().push_str(&String::from_utf8_lossy(b));
            Ok(b.len())
        }
        fn flush(&mut self) -> std::io::Result<()> {
            Ok(())
        }
    }

    impl<'a> tracing_subscriber::fmt::MakeWriter<'a> for LogBuf {
        type Writer = LogBuf;
        fn make_writer(&'a self) -> Self::Writer {
            self.clone()
        }
    }

    #[test]
    fn claim_outcome_line_carries_code_status_hash_and_no_path() {
        let buf = Arc::new(Mutex::new(String::new()));
        let sub = tracing_subscriber::fmt()
            .with_ansi(false)
            .with_max_level(tracing_subscriber::filter::LevelFilter::INFO)
            .with_writer(LogBuf(buf.clone()))
            .finish();
        tracing::subscriber::with_default(sub, || {
            log_claim_outcome("not_found", StatusCode::NOT_FOUND, "/n18/gone/a.png");
        });
        let lines: Vec<String> = buf
            .lock()
            .unwrap()
            .split('\n')
            .filter(|l| !l.trim().is_empty())
            .map(String::from)
            .collect();
        assert_eq!(lines.len(), 1, "one line per outcome: {lines:?}");
        let line = &lines[0];
        assert!(line.contains("media claim outcome"), "message: {line}");
        assert!(line.contains("outcome=not_found"), "outcome code: {line}");
        assert!(line.contains("status=404"), "HTTP status: {line}");
        assert!(line.contains("path_hash=") && line.contains(&path_hash("/n18/gone/a.png")), "path hash: {line}");
        assert!(!line.contains("/n18/gone/a.png"), "never a full path: {line}");
    }

    // ── M2: stream deadline formula ───────────────────────────────────

    const KIB: u64 = 1024;

    #[test]
    fn deadline_floor_wins_for_small_transfers() {
        // 1 MiB at the default 50 KiB/s floor needs ~21 s — the 600 s
        // floor still governs, exactly like M1.
        let d = stream_deadline(1024 * KIB, 50 * KIB);
        assert_eq!(d, Duration::from_secs(600));
        // Even a zero-byte transfer keeps the floor.
        assert_eq!(stream_deadline(0, 50 * KIB), Duration::from_secs(600));
    }

    #[test]
    fn deadline_scales_on_a_slow_link() {
        // 100 MB at 50 KiB/s = exactly 2048 s (> 600) — a slow link may
        // take ~34 min instead of being cut at 600 s.
        let d = stream_deadline(100 * 1024 * KIB, 50 * KIB);
        assert_eq!(d, Duration::from_secs(2048));
        // The M1 failure case from the brief: 100 MB needed ~1.4 Mbps to
        // fit in 600 s; at the 50 KiB/s floor it now gets 2048 s.
        // A 10 MB range on the same floor: 205 s < floor → 600 s.
        assert_eq!(stream_deadline(10 * 1024 * KIB, 50 * KIB), Duration::from_secs(600));
    }

    #[test]
    fn deadline_rounds_up_and_caps_at_three_hours() {
        // One byte past the 600 s boundary rounds UP to a whole extra
        // second, never clipped: 600 s × 50 KiB/s + 1 B → 601 s.
        assert_eq!(stream_deadline(600 * 50 * KIB + 1, 50 * KIB), Duration::from_secs(601));
        // Exactly at the boundary stays 600 s (no spurious round-up).
        assert_eq!(stream_deadline(600 * 50 * KIB, 50 * KIB), Duration::from_secs(600));
        // Cap: 1 GB at 1 KiB/s would want ~12.1 days → 3 h.
        assert_eq!(stream_deadline(1024 * 1024 * KIB, KIB), Duration::from_secs(3 * 3600));
        // Exactly at the cap stays at the cap (min, not cap-1).
        let at_cap_bytes = 3 * 3600 * 50 * KIB;
        assert_eq!(stream_deadline(at_cap_bytes, 50 * KIB), Duration::from_secs(3 * 3600));
        // One byte past the cap-clamping size is still the cap.
        assert_eq!(stream_deadline(at_cap_bytes + 1, 50 * KIB), Duration::from_secs(3 * 3600));
        // A degenerate min_rate of 0 (config validation forbids it)
        // degrades to the cap rather than panicking.
        assert_eq!(stream_deadline(1, 0), Duration::from_secs(3 * 3600));
    }

    // ── M2: per-device stream slots ───────────────────────────────────

    #[test]
    fn stream_slots_cap_and_release_on_drop() {
        let slots = StreamSlots::new();
        let g1 = slots.acquire("devA", 2).expect("first slot");
        assert_eq!(slots.held("devA"), 1);
        let _g2 = slots.acquire("devA", 2).expect("second slot");
        assert_eq!(slots.held("devA"), 2);
        assert!(slots.acquire("devA", 2).is_none(), "third concurrent stream refused");
        drop(g1);
        assert_eq!(slots.held("devA"), 1, "slot released when the guard drops");
        let _g3 = slots.acquire("devA", 2).expect("freed slot reusable");
        assert_eq!(slots.held("devA"), 2);
    }

    #[test]
    fn stream_slots_are_per_device_and_map_stays_clean() {
        let slots = StreamSlots::new();
        let a = slots.acquire("devA", 1).expect("devA slot");
        assert!(slots.acquire("devA", 1).is_none(), "devA at cap");
        assert!(slots.acquire("devB", 1).is_some(), "devB has its own slots");
        drop(a);
        // The entry is removed at zero, not left behind.
        assert!(slots.inner.lock().unwrap().is_empty(), "zero-slot entries removed");
    }
}
