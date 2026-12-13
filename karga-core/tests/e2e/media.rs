//! M1 e2e: session-scoped media (claim + streamed fetch) against a mock
//! dashboard. The mock serves the three dashboard surfaces the sidecar uses
//! (`/api/sessions/{id}/messages`, `/api/files/download`, `/api/files/stream`
//! — Range-aware, HEAD only on stream like the real FastAPI router) and
//! records every request, so tests prove both what reached the dashboard
//! (path encoding, token header, route choice) and what the device got.
//!
//! M2 additions: media-challenge/request budget isolation from the chat
//! handshake, the dedicated media nonce pool (pools never cross), the
//! per-device concurrent-stream cap, and nonce-pool isolation.

use crate::common::*;
use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

// ── Mock dashboard ──────────────────────────────────────────────────────────

#[derive(Clone)]
enum FileBody {
    Bytes(Vec<u8>),
    /// `size` bytes of a repeating 64 KiB pattern — the 50 MB test never
    /// materializes its file.
    Pattern { size: usize },
    /// Same pattern, but the mock sleeps `block_delay_ms` between 64 KiB
    /// blocks — a slow link for the concurrent-stream tests (M2).
    Slow { size: usize, block_delay_ms: u32 },
}

#[derive(Clone)]
pub struct MockFile {
    status: u16,
    mime: String,
    body: FileBody,
}

impl MockFile {
    fn ok(content: Vec<u8>, mime: &str) -> Self {
        MockFile { status: 200, mime: mime.to_string(), body: FileBody::Bytes(content) }
    }
    fn err(status: u16) -> Self {
        MockFile { status, mime: "application/json".into(), body: FileBody::Bytes(Vec::new()) }
    }
    fn len(&self) -> usize {
        match &self.body {
            FileBody::Bytes(b) => b.len(),
            FileBody::Pattern { size } | FileBody::Slow { size, .. } => *size,
        }
    }
}

#[derive(Clone, Default)]
pub struct MockDash {
    sessions: Arc<Mutex<HashMap<String, Vec<serde_json::Value>>>>,
    files: Arc<Mutex<HashMap<String, MockFile>>>,
    /// (method, path?query, token?, range?) in arrival order.
    seen: Arc<Mutex<Vec<(String, String, bool, Option<String>)>>>,
    /// Set once the streaming writer finished a body (bounded-memory proof).
    stream_done: Arc<Mutex<bool>>,
}

#[derive(Clone)]
pub struct MockHandle {
    pub addr: SocketAddr,
    dash: MockDash,
}

impl MockHandle {
    pub fn add_session(&self, id: &str, contents: &[&str]) {
        let msgs: Vec<serde_json::Value> = contents
            .iter()
            .map(|c| serde_json::json!({ "role": "assistant", "content": c }))
            .collect();
        self.dash.sessions.lock().unwrap().insert(id.to_string(), msgs);
    }
    /// ST7: rows exactly as the dashboard serves them (real captured
    /// transcript shape — tool rows, reasoning-only assistant rows with
    /// empty content, every field verbatim from the anonymised fixture).
    pub fn add_session_rows(&self, id: &str, rows: Vec<serde_json::Value>) {
        self.dash.sessions.lock().unwrap().insert(id.to_string(), rows);
    }
    pub fn add_file(&self, path: &str, file: MockFile) {
        self.dash.files.lock().unwrap().insert(path.to_string(), file);
    }
    pub fn remove_file(&self, path: &str) {
        self.dash.files.lock().unwrap().remove(path);
    }
    pub fn seen(&self) -> Vec<(String, String, bool, Option<String>)> {
        self.dash.seen.lock().unwrap().clone()
    }
    pub fn request_lines(&self) -> Vec<String> {
        self.seen().into_iter().map(|(m, p, _, _)| format!("{m} {p}")).collect()
    }
    pub fn stream_done(&self) -> bool {
        *self.dash.stream_done.lock().unwrap()
    }
}

/// One pattern block for [FileBody::Pattern] (deterministic, checksummable).
const PATTERN_BLOCK: usize = 64 * 1024;
fn pattern_byte(i: usize) -> u8 {
    ((i * 31 + 7) % 251) as u8
}

async fn mock_dashboard() -> MockHandle {
    let l = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = l.local_addr().unwrap();
    let dash = MockDash::default();
    let d2 = dash.clone();
    tokio::spawn(async move {
        loop {
            let Ok((mut c, _)) = l.accept().await else { return };
            let d = d2.clone();
            tokio::spawn(async move { serve_conn(&mut c, d).await });
        }
    });
    MockHandle { addr, dash }
}

/// Read one request head (+ content-length body, if any) and answer it.
async fn serve_conn(c: &mut TcpStream, d: MockDash) {
    let mut buf = Vec::new();
    let mut chunk = [0u8; 8192];
    // head
    loop {
        let n = match c.read(&mut chunk).await {
            Ok(0) | Err(_) => return,
            Ok(n) => n,
        };
        buf.extend_from_slice(&chunk[..n]);
        if buf.windows(4).any(|w| w == b"\r\n\r\n") {
            break;
        }
        if buf.len() > 64 * 1024 {
            return;
        }
    }
    let head_end = buf.windows(4).position(|w| w == b"\r\n\r\n").unwrap();
    let head = String::from_utf8_lossy(&buf[..head_end]).to_string();
    let mut lines = head.lines();
    let req_line = lines.next().unwrap_or_default().to_string();
    let mut parts = req_line.split_whitespace();
    let method = parts.next().unwrap_or_default().to_string();
    let target = parts.next().unwrap_or_default().to_string();
    let mut token = false;
    let mut range: Option<String> = None;
    for l in lines {
        if let Some((k, v)) = l.split_once(':') {
            if k.eq_ignore_ascii_case("x-hermes-session-token") {
                token = !v.trim().is_empty();
            }
            if k.eq_ignore_ascii_case("range") {
                range = Some(v.trim().to_string());
            }
        }
    }
    d.seen.lock().unwrap().push((method.clone(), target.clone(), token, range.clone()));

    // /api/sessions/{id}/messages?order=oldest&limit=&offset=&inline_images=false
    if let Some(rest) = target.strip_prefix("/api/sessions/") {
        if let Some((sid_raw, qs)) = rest.split_once("/messages") {
            let sid = sid_raw.trim_start_matches('/').to_string();
            let mut limit = 500usize;
            let mut offset = 0usize;
            for kv in qs.trim_start_matches('?').split('&').filter(|s| !s.is_empty()) {
                if let Some((k, v)) = kv.split_once('=') {
                    match k {
                        "limit" => limit = v.parse().unwrap_or(500),
                        "offset" => offset = v.parse().unwrap_or(0),
                        _ => {}
                    }
                }
            }
            let page = {
                let sessions = d.sessions.lock().unwrap();
                sessions
                    .get(&sid)
                    .map(|all| all.iter().skip(offset).take(limit).cloned().collect::<Vec<_>>())
            };
            let Some(page) = page else {
                write_simple(c, 404, "application/json", br#"{"detail":"not found"}"#).await;
                return;
            };
            let returned = page.len();
            let body = serde_json::json!({
                "session_id": sid,
                "profile": "default",
                "messages": page,
                "pagination": { "limit": limit, "offset": offset, "order": "oldest", "returned": returned },
            })
            .to_string();
            write_simple(c, 200, "application/json", body.as_bytes()).await;
            return;
        }
    }

    // /api/files/download | /api/files/stream?path=…
    let (route, qs) = match target.split_once('?') {
        Some((r, q)) => (r, q),
        None => (target.as_str(), ""),
    };
    let path = qs.split('&').find_map(|kv| {
        kv.strip_prefix("path=").map(percent_decode)
    });
    let Some(path) = path else {
        write_simple(c, 400, "application/json", b"{}").await;
        return;
    };
    let file = {
        let files = d.files.lock().unwrap();
        files.get(&path).cloned()
    };
    let Some(file) = file else {
        write_simple(c, 404, "application/json", br#"{"detail":"File not found"}"#).await;
        return;
    };
    if file.status != 200 {
        let code = match file.status {
            403 => br#"{"detail":"Access to sensitive files is not allowed"}"#.to_vec(),
            413 => br#"{"detail":"File is too large"}"#.to_vec(),
            other => format!(r#"{{"detail":{other}}}"#).into_bytes(),
        };
        write_simple(c, file.status, &file.mime, &code).await;
        return;
    }
    // The real router 405s HEAD on download (FastAPI GET routes get no HEAD)
    // and serves it on stream — the sidecar must never HEAD download.
    if method == "HEAD" && route == "/api/files/download" {
        write_simple(c, 405, "application/json", br#"{"detail":"Method Not Allowed"}"#).await;
        return;
    }
    let size = file.len();
    let mime = file.mime.clone();

    if method == "HEAD" {
        let head = format!(
            "HTTP/1.0 200 OK\r\nContent-Type: {mime}\r\nContent-Length: {size}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n"
        );
        let _ = c.write_all(head.as_bytes()).await;
        return;
    }

    // Range (single, inclusive) on GET.
    if let Some(range) = range.as_deref().and_then(parse_srv_range) {
        if range.0 >= size {
            let head = format!(
                "HTTP/1.0 416 Range Not Satisfiable\r\nContent-Range: bytes */{size}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            );
            let _ = c.write_all(head.as_bytes()).await;
            return;
        }
        let start = range.0;
        let end = range.1.min(size - 1);
        let len = end - start + 1;
        let head = format!(
            "HTTP/1.0 206 Partial Content\r\nContent-Type: {mime}\r\nContent-Length: {len}\r\nContent-Range: bytes {start}-{end}/{size}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n"
        );
        if c.write_all(head.as_bytes()).await.is_err() {
            return;
        }
        write_body(c, &file.body, start, len, &d).await;
        return;
    }
    let head = format!(
        "HTTP/1.0 200 OK\r\nContent-Type: {mime}\r\nContent-Length: {size}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n"
    );
    if c.write_all(head.as_bytes()).await.is_err() {
        return;
    }
    write_body(c, &file.body, 0, size, &d).await;
}

/// Minimal `%XX` decode for the mock's own assertions/echo.
fn percent_decode(s: &str) -> String {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() {
            let hex = std::str::from_utf8(&b[i + 1..i + 3]).ok();
            if let Some(v) = hex.and_then(|h| u8::from_str_radix(h, 16).ok()) {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(b[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).to_string()
}

fn parse_srv_range(h: &str) -> Option<(usize, usize)> {
    let spec = h.strip_prefix("bytes=")?;
    let (a, b) = spec.split_once('-')?;
    match (a.is_empty(), b.is_empty()) {
        (false, false) => Some((a.parse().ok()?, b.parse().ok()?)),
        _ => None,
    }
}

async fn write_simple(c: &mut TcpStream, status: u16, ctype: &str, body: &[u8]) {
    let head = format!(
        "HTTP/1.0 {status} X\r\nContent-Type: {ctype}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        body.len()
    );
    let _ = c.write_all(head.as_bytes()).await;
    let _ = c.write_all(body).await;
}

/// Stream `len` bytes of the file body from `start` in 64 KiB chunks,
/// flipping the done-flag only after the LAST chunk was handed to the kernel
/// (the bounded-memory test proves bytes reach the device before this).
async fn write_body(c: &mut TcpStream, body: &FileBody, start: usize, len: usize, d: &MockDash) {
    match body {
        FileBody::Bytes(b) => {
            let mut sent = 0;
            while sent < len {
                let s = start + sent;
                let e = (s + PATTERN_BLOCK).min(start + len);
                if c.write_all(&b[s..e]).await.is_err() {
                    return;
                }
                sent = e - start;
            }
            *d.stream_done.lock().unwrap() = true;
        }
        FileBody::Pattern { size } => {
            let mut block = vec![0u8; PATTERN_BLOCK];
            for (i, slot) in block.iter_mut().enumerate() {
                *slot = pattern_byte(i);
            }
            let mut sent = 0;
            while sent < len {
                let s = start + sent;
                let chunk_len = PATTERN_BLOCK.min(len - sent);
                let off = s % PATTERN_BLOCK;
                if off == 0 {
                    if c.write_all(&block[..chunk_len]).await.is_err() {
                        return;
                    }
                } else {
                    // rotate for arbitrary offsets
                    let mut chunk = Vec::with_capacity(chunk_len);
                    for k in 0..chunk_len {
                        chunk.push(block[(off + k) % PATTERN_BLOCK]);
                    }
                    if c.write_all(&chunk).await.is_err() {
                        return;
                    }
                }
                sent += chunk_len;
            }
            let _ = size;
            *d.stream_done.lock().unwrap() = true;
        }
        FileBody::Slow { size, block_delay_ms } => {
            let mut block = vec![0u8; PATTERN_BLOCK];
            for (i, slot) in block.iter_mut().enumerate() {
                *slot = pattern_byte(i);
            }
            let mut sent = 0;
            while sent < len {
                let s = start + sent;
                let chunk_len = PATTERN_BLOCK.min(len - sent);
                let off = s % PATTERN_BLOCK;
                let ok = if off == 0 {
                    c.write_all(&block[..chunk_len]).await.is_ok()
                } else {
                    let mut chunk = Vec::with_capacity(chunk_len);
                    for k in 0..chunk_len {
                        chunk.push(block[(off + k) % PATTERN_BLOCK]);
                    }
                    c.write_all(&chunk).await.is_ok()
                };
                if !ok {
                    return;
                }
                sent += chunk_len;
                if sent < len {
                    tokio::time::sleep(Duration::from_millis(*block_delay_ms as u64)).await;
                }
            }
            let _ = size;
            *d.stream_done.lock().unwrap() = true;
        }
    }
}

// ── Sidecar under test (media-tunable config) ───────────────────────────────

async fn spawn_media_sidecar(
    upstream_port: u16,
    keys: &[&ed25519_dalek::SigningKey],
    media: crate::config::MediaConfig,
) -> Sidecar {
    let devices: Vec<crate::config::DeviceEntry> = keys
        .iter()
        .enumerate()
        .map(|(i, sk)| crate::config::DeviceEntry::Named {
            name: format!("dev{i}"),
            key: pubkey_b64(sk),
        })
        .collect();
    let cfg = crate::config::Config {
        bind: "127.0.0.1:0".to_string(),
        upstream: format!("ws://127.0.0.1:{upstream_port}/api/ws"),
        dashboard_token: TOKEN.to_string(),
        devices,
        idle_timeout_secs: 300,
        dictation: None,
        locale_file: std::path::PathBuf::from("/nonexistent-locale-en.yaml"),
        profile: "default".to_string(),
        bots: vec![],
        hermes_root: std::path::PathBuf::from("/nonexistent-hermes"),
        media,
        push: Default::default(),
        notifications: Default::default(),
    };
    spawn_sidecar_full(cfg).await
}

fn default_media() -> crate::config::MediaConfig {
    crate::config::MediaConfig::default()
}

// ── Signed HTTP client (raw TCP, like api_passthrough) ─────────────────────

pub struct FullResp {
    pub status: u16,
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
}

impl FullResp {
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }
    pub fn json(&self) -> serde_json::Value {
        serde_json::from_slice(&self.body).expect("json body")
    }
}

async fn raw_http(
    addr: SocketAddr,
    method: &str,
    path: &str,
    hdrs: &[(&str, String)],
    body: &[u8],
) -> FullResp {
    let mut s = TcpStream::connect(addr).await.expect("connect sidecar");
    let mut req = format!(
        "{method} {path} HTTP/1.1\r\nHost: qa\r\nContent-Length: {}\r\nConnection: close\r\n",
        body.len()
    );
    for (k, v) in hdrs {
        req.push_str(&format!("{k}: {v}\r\n"));
    }
    req.push_str("\r\n");
    s.write_all(req.as_bytes()).await.expect("write head");
    if !body.is_empty() {
        s.write_all(body).await.expect("write body");
    }
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).await.expect("read resp");
    let head_end = buf.windows(4).position(|w| w == b"\r\n\r\n").expect("head");
    let head = String::from_utf8_lossy(&buf[..head_end]).to_string();
    let status: u16 = head.split_whitespace().nth(1).unwrap().parse().unwrap();
    let headers = head
        .lines()
        .skip(1)
        .filter_map(|l| l.split_once(':').map(|(k, v)| (k.trim().to_string(), v.trim().to_string())))
        .collect();
    FullResp { status, headers, body: buf[head_end + 4..].to_vec() }
}

/// GET /challenge?for=media through the real handler — the ONLY pool the
/// media routes accept nonces from (M2 contract §1).
async fn fetch_media_nonce(addr: SocketAddr) -> String {
    let resp = http_get(addr, "/challenge?for=media").await;
    assert_eq!(resp.status, 200, "media challenge must 200, body={}", resp.body);
    let v: serde_json::Value = serde_json::from_str(&resp.body).expect("challenge json");
    v["nonce"].as_str().expect("nonce field").to_string()
}

async fn signed_http(
    addr: SocketAddr,
    sk: &ed25519_dalek::SigningKey,
    method: &str,
    path: &str,
    body: &[u8],
) -> FullResp {
    signed_http_range(addr, sk, method, path, body, None).await
}

async fn signed_http_range(
    addr: SocketAddr,
    sk: &ed25519_dalek::SigningKey,
    method: &str,
    path: &str,
    body: &[u8],
    range: Option<&str>,
) -> FullResp {
    let nonce = fetch_media_nonce(addr).await;
    let mut hdrs: Vec<(&str, String)> = vec![
        ("x-karga-device", pubkey_b64(sk)),
        ("x-karga-nonce", nonce.clone()),
        ("x-karga-sig", sign_nonce(sk, &nonce)),
    ];
    if let Some(r) = range {
        hdrs.push(("range", r.to_string()));
    }
    raw_http(addr, method, path, &hdrs, body).await
}

async fn claim_ok(
    addr: SocketAddr,
    sk: &ed25519_dalek::SigningKey,
    session: &str,
    path: &str,
) -> (String, serde_json::Value) {
    let body = serde_json::json!({ "session_id": session, "path": path }).to_string();
    let resp = signed_http(addr, sk, "POST", "/v1/media/claim", body.as_bytes()).await;
    assert_eq!(resp.status, 200, "claim must admit: {}", resp.body.len());
    let v = resp.json();
    (v["media_id"].as_str().expect("media_id").to_string(), v)
}

// ── Tests ───────────────────────────────────────────────────────────────────

const PNG: &str = "/home/user/hermes/out/rapport.png";
const WAV: &str = "/home/user/hermes/out/tts.wav";
const PDF_SPACED: &str = "/home/user/my docs/report June.pdf";

fn standard_fixtures(d: &MockHandle) {
    d.add_session(
        "s-chat1",
        &[
            "here is the report you asked for:\nMEDIA:/home/user/hermes/out/rapport.png\nenjoy",
            "voice note ready [[audio_as_voice]]\nMEDIA:~/hermes/out/tts.wav",
            "quoted one: MEDIA:\"/home/user/my docs/report June.pdf\" end",
        ],
    );
    // A different chat that genuinely received other files.
    d.add_session("s-chat2", &["other chat MEDIA:/home/user/other/thing.zip"]);
    d.add_file(PNG, MockFile::ok(b"\x89PNG-fake-bytes-0123456789abcdef".to_vec(), "image/png"));
    d.add_file(
        WAV,
        MockFile::ok((0..1000u32).map(|i| (i % 251) as u8).collect(), "audio/wav"),
    );
    // The real dashboard expanduser()s `~` paths; the mock keys both forms.
    d.add_file(
        "~/hermes/out/tts.wav",
        MockFile::ok((0..1000u32).map(|i| (i % 251) as u8).collect(), "audio/wav"),
    );
    d.add_file(
        PDF_SPACED,
        MockFile::ok(vec![b'P'; 4000], "application/pdf"),
    );
    d.add_file("/home/user/other/thing.zip", MockFile::ok(vec![b'Z'; 10], "application/zip"));
}

#[tokio::test]
async fn claim_ok_admits_only_this_sessions_media() {
    let dash = mock_dashboard().await;
    standard_fixtures(&dash);
    let sk = test_key(1);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], default_media()).await;

    // In the session, file exists → admitted with full metadata.
    let (id, v) = claim_ok(sc.addr, &sk, "s-chat1", PNG).await;
    assert_eq!(v["kind"], "image");
    assert_eq!(v["mime"], "image/png");
    assert_eq!(v["size"], 32);
    assert_eq!(v["name"], "rapport.png");
    assert_eq!(v["voice"], false);

    // The transcript was read with the server-side token attached.
    let seen = dash.seen();
    let msgs = seen.iter().find(|(m, p, _, _)| m == "GET" && p.contains("/messages"));
    assert!(msgs.is_some(), "sidecar read the transcript");
    assert!(msgs.unwrap().2, "dashboard token attached server-side");

    // Not in ANY message of this session → one generic 403.
    let body = serde_json::json!({ "session_id": "s-chat1", "path": "/etc/passwd" }).to_string();
    let r = signed_http(sc.addr, &sk, "POST", "/v1/media/claim", body.as_bytes()).await;
    assert_eq!(r.status, 403);
    assert_eq!(r.json()["error"], "claim_rejected");

    // In ANOTHER chat's transcript → still not this session's media.
    let body = serde_json::json!({ "session_id": "s-chat1", "path": "/home/user/other/thing.zip" })
        .to_string();
    let r = signed_http(sc.addr, &sk, "POST", "/v1/media/claim", body.as_bytes()).await;
    assert_eq!(r.status, 403);
    assert_eq!(r.json()["error"], "claim_rejected");

    // Unknown session → same generic 403, never a hint it doesn't exist.
    let body = serde_json::json!({ "session_id": "s-nope", "path": PNG }).to_string();
    let r = signed_http(sc.addr, &sk, "POST", "/v1/media/claim", body.as_bytes()).await;
    assert_eq!(r.status, 403);
    assert_eq!(r.json()["error"], "claim_rejected");
    let _ = id;
}

#[tokio::test]
async fn quoted_spaced_paths_and_voice_flag() {
    let dash = mock_dashboard().await;
    standard_fixtures(&dash);
    let sk = test_key(1);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], default_media()).await;

    // Quoted tag with interior spaces — exact string, quotes not part of it.
    let (_, v) = claim_ok(sc.addr, &sk, "s-chat1", PDF_SPACED).await;
    assert_eq!(v["kind"], "document");
    assert_eq!(v["size"], 4000);
    assert_eq!(v["name"], "report June.pdf");

    // `[[audio_as_voice]]` on the matching message + audio kind → voice.
    let (_, v) = claim_ok(sc.addr, &sk, "s-chat1", "~/hermes/out/tts.wav").await;
    assert_eq!(v["kind"], "audio");
    assert_eq!(v["voice"], true);

    // A `~`-anchored tag is claimed exactly as written.
    let (id, _) = claim_ok(sc.addr, &sk, "s-chat1", "~/hermes/out/tts.wav").await;
    let r = signed_http(sc.addr, &sk, "GET", &format!("/v1/media/{id}"), b"").await;
    assert_eq!(r.status, 200);
    assert_eq!(r.body.len(), 1000);
}

#[tokio::test]
async fn dotdot_and_path_tricks_are_generic_403() {
    let dash = mock_dashboard().await;
    standard_fixtures(&dash);
    let sk = test_key(1);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], default_media()).await;

    for trick in [
        "/home/user/../user/hermes/out/rapport.png",
        "../../etc/passwd",
        "/home/user/out/../../../etc/shadow",
        "MEDIA:/home/user/hermes/out/rapport.png",
    ] {
        let body = serde_json::json!({ "session_id": "s-chat1", "path": trick }).to_string();
        let r = signed_http(sc.addr, &sk, "POST", "/v1/media/claim", body.as_bytes()).await;
        assert_eq!(r.status, 403, "{trick} must be rejected");
        assert_eq!(r.json()["error"], "claim_rejected", "{trick}");
    }
    // Shape garbage: NUL / CR / LF never reach the upstream request line.
    for bad in ["a\0b.png", "a\r\nHost: x", "a\nb.png"] {
        let body = serde_json::json!({ "session_id": "s-chat1", "path": bad }).to_string();
        let r = signed_http(sc.addr, &sk, "POST", "/v1/media/claim", body.as_bytes()).await;
        assert_eq!(r.status, 403, "{bad:?} must be rejected");
    }
    // Malformed claim body → 400, not a crash.
    let r = signed_http(sc.addr, &sk, "POST", "/v1/media/claim", b"not json").await;
    assert_eq!(r.status, 400);
    assert_eq!(r.json()["error"], "bad_request");

    // No upstream request may carry anything but the two admitted shapes.
    for (m, p, _, _) in dash.seen() {
        assert!(p.contains("path=%2F") || p.contains("/messages"), "{m} {p}");
    }
}

#[tokio::test]
async fn prose_paths_are_refused_before_the_dashboard_is_asked() {
    let dash = mock_dashboard().await;
    standard_fixtures(&dash);
    // V, 2026-12-07: a reply that mentions the tag in code grew a card out of the sentence between two code
    // spans. The sentence was claimed, forwarded, and answered 502 for a file that never existed.
    dash.add_session(
        "s-prose",
        &[
            "It prints the posts as a relay payload with a `MEDIA:` line per photo. Sender checks and text sanitising kept; `MEDIA:` is neutralised in the text.",
            "quoted, but no deliverable extension: MEDIA:'/etc/hosts' is read at boot.",
        ],
    );
    let sk = test_key(1);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], default_media()).await;
    let before = dash.request_lines().len();

    // as the app sent it, and trimmed: one generic 403, and not one exchange with the dashboard
    for prose in [
        " line per photo. Sender checks and text sanitising kept; ",
        "line per photo. Sender checks and text sanitising kept;",
        "important",
    ] {
        let body = serde_json::json!({ "session_id": "s-prose", "path": prose }).to_string();
        let r = signed_http(sc.addr, &sk, "POST", "/v1/media/claim", body.as_bytes()).await;
        assert_eq!(r.status, 403, "{prose:?}");
        assert_eq!(r.json()["error"], "claim_rejected", "{prose:?}");
    }
    assert_eq!(
        dash.request_lines().len(),
        before,
        "a prose path reached the dashboard: {:?}",
        dash.request_lines()
    );

    // A quoted capture that is not a path (no deliverable extension) is no longer in the transcript's tag
    // set: refused after the transcript read, before any probe.
    let body = serde_json::json!({ "session_id": "s-prose", "path": "/etc/hosts" }).to_string();
    let r = signed_http(sc.addr, &sk, "POST", "/v1/media/claim", body.as_bytes()).await;
    assert_eq!(r.status, 403);
    assert_eq!(r.json()["error"], "claim_rejected");
    let asked: Vec<String> = dash
        .request_lines()
        .into_iter()
        .skip(before)
        .filter(|l| !l.contains("/messages"))
        .collect();
    assert!(
        asked.is_empty(),
        "a probe went out for /etc/hosts: {asked:?}"
    );

    // The real media of another session still claims.
    let (_, v) = claim_ok(sc.addr, &sk, "s-chat1", PNG).await;
    assert_eq!(v["name"], "rapport.png");
}

#[tokio::test]
async fn ttl_expiry_invalidates_media_id() {
    let dash = mock_dashboard().await;
    standard_fixtures(&dash);
    let sk = test_key(1);
    let media = crate::config::MediaConfig { claim_ttl_secs: 1, ..default_media() };
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], media).await;

    let (id, _) = claim_ok(sc.addr, &sk, "s-chat1", PNG).await;
    tokio::time::sleep(Duration::from_millis(1300)).await;
    let r = signed_http(sc.addr, &sk, "GET", &format!("/v1/media/{id}"), b"").await;
    assert_eq!(r.status, 403);
    assert_eq!(r.json()["error"], "forbidden");
}

#[tokio::test]
async fn media_id_is_bound_to_the_claiming_device() {
    let dash = mock_dashboard().await;
    standard_fixtures(&dash);
    let phone = test_key(1);
    let tablet = test_key(2);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&phone, &tablet], default_media()).await;

    let (id, _) = claim_ok(sc.addr, &phone, "s-chat1", PNG).await;
    // The other paired device replays it → generic forbidden.
    let r = signed_http(sc.addr, &tablet, "GET", &format!("/v1/media/{id}"), b"").await;
    assert_eq!(r.status, 403);
    assert_eq!(r.json()["error"], "forbidden");
    // Owner still streams it.
    let r = signed_http(sc.addr, &phone, "GET", &format!("/v1/media/{id}"), b"").await;
    assert_eq!(r.status, 200);
    // Unknown id → same generic body.
    let r = signed_http(sc.addr, &phone, "GET", "/v1/media/bogus", b"").await;
    assert_eq!(r.status, 403);
    assert_eq!(r.json()["error"], "forbidden");
}

#[tokio::test]
async fn range_gets_return_206_with_the_right_bytes() {
    let dash = mock_dashboard().await;
    standard_fixtures(&dash);
    let sk = test_key(1);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], default_media()).await;

    let (id, _) = claim_ok(sc.addr, &sk, "s-chat1", "~/hermes/out/tts.wav").await;
    let full: Vec<u8> = (0..1000u32).map(|i| (i % 251) as u8).collect();

    let r = signed_http_range(sc.addr, &sk, "GET", &format!("/v1/media/{id}"), b"", Some("bytes=100-199"))
        .await;
    assert_eq!(r.status, 206);
    assert_eq!(r.body, full[100..200], "exact slice");
    assert_eq!(r.header("content-range").unwrap(), "bytes 100-199/1000");
    assert_eq!(r.header("accept-ranges").unwrap(), "bytes");
    assert_eq!(r.header("content-length").unwrap(), "100");

    // Open-ended.
    let r = signed_http_range(sc.addr, &sk, "GET", &format!("/v1/media/{id}"), b"", Some("bytes=990-")).await;
    assert_eq!(r.status, 206);
    assert_eq!(r.body, full[990..]);

    // Suffix.
    let r = signed_http_range(sc.addr, &sk, "GET", &format!("/v1/media/{id}"), b"", Some("bytes=-50")).await;
    assert_eq!(r.status, 206);
    assert_eq!(r.body, full[950..]);

    // Beyond EOF → 416 with total in Content-Range.
    let r = signed_http_range(sc.addr, &sk, "GET", &format!("/v1/media/{id}"), b"", Some("bytes=5000-6000"))
        .await;
    assert_eq!(r.status, 416);
    assert_eq!(r.header("content-range").unwrap(), "bytes */1000");

    // Audio relays through /api/files/stream (Range-capable).
    assert!(
        dash.request_lines().iter().any(|l| l.starts_with("GET /api/files/stream?path=")),
        "audio goes through the stream route"
    );
}

#[tokio::test]
async fn oversize_maps_to_the_contract_code() {
    let dash = mock_dashboard().await;
    standard_fixtures(&dash);
    let sk = test_key(1);
    let media = crate::config::MediaConfig { max_bytes: 1024, ..default_media() };
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], media).await;

    let body = serde_json::json!({ "session_id": "s-chat1", "path": PDF_SPACED }).to_string();
    let r = signed_http(sc.addr, &sk, "POST", "/v1/media/claim", body.as_bytes()).await;
    assert_eq!(r.status, 413);
    assert_eq!(r.json()["error"], "too_large");
}

#[tokio::test]
async fn dashboard_404_and_403_map_to_stable_codes() {
    let dash = mock_dashboard().await;
    standard_fixtures(&dash);
    // Tag present in the transcript, but the file itself is gone/denied.
    dash.add_session("s-missing", &["MEDIA:/gone/out/a.png"]);
    dash.add_session("s-denied", &["MEDIA:/home/user/.hermes/auth.json"]);
    dash.add_file("/gone/out/a.png", MockFile::err(404));
    dash.add_file("/home/user/.hermes/auth.json", MockFile::err(403));

    let sk = test_key(1);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], default_media()).await;

    let body = serde_json::json!({ "session_id": "s-missing", "path": "/gone/out/a.png" }).to_string();
    let r = signed_http(sc.addr, &sk, "POST", "/v1/media/claim", body.as_bytes()).await;
    assert_eq!(r.status, 404);
    assert_eq!(r.json()["error"], "not_found");

    let body =
        serde_json::json!({ "session_id": "s-denied", "path": "/home/user/.hermes/auth.json" }).to_string();
    let r = signed_http(sc.addr, &sk, "POST", "/v1/media/claim", body.as_bytes()).await;
    assert_eq!(r.status, 403);
    assert_eq!(r.json()["error"], "denied");

    // A file deleted BETWEEN claim and fetch maps at fetch time too.
    dash.add_session("s-vanish", &["MEDIA:/tmp/vanish.pdf"]);
    dash.add_file("/tmp/vanish.pdf", MockFile::ok(vec![b'V'; 100], "application/pdf"));
    let (id, _) = claim_ok(sc.addr, &sk, "s-vanish", "/tmp/vanish.pdf").await;
    dash.remove_file("/tmp/vanish.pdf");
    let r = signed_http(sc.addr, &sk, "GET", &format!("/v1/media/{id}"), b"").await;
    assert_eq!(r.status, 404);
    assert_eq!(r.json()["error"], "not_found");
}

#[tokio::test]
async fn fifty_mb_streams_without_buffering() {
    let dash = mock_dashboard().await;
    let size = 50 * 1024 * 1024;
    dash.add_session("s-big", &["MEDIA:/data/big/video clip.mp4"]);
    dash.add_file(
        "/data/big/video clip.mp4",
        MockFile { status: 200, mime: "video/mp4".into(), body: FileBody::Pattern { size } },
    );
    let sk = test_key(1);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], default_media()).await;

    let (id, v) = claim_ok(sc.addr, &sk, "s-big", "/data/big/video clip.mp4").await;
    assert_eq!(v["kind"], "video");
    assert_eq!(v["size"], size as u64);

    // Manual read: first bytes must arrive while the mock is still writing
    // (a buffering relay would answer nothing until the mock finishes).
    let nonce = fetch_media_nonce(sc.addr).await;
    let mut s = TcpStream::connect(sc.addr).await.expect("connect");
    let req = format!(
        "GET /v1/media/{id} HTTP/1.1\r\nHost: qa\r\nx-karga-device: {}\r\nx-karga-nonce: {nonce}\r\nx-karga-sig: {}\r\nConnection: close\r\n\r\n",
        pubkey_b64(&sk),
        sign_nonce(&sk, &nonce)
    );
    s.write_all(req.as_bytes()).await.expect("write");

    // Read the head, then at least one body chunk.
    let mut buf = Vec::with_capacity(size);
    let mut chunk = [0u8; 64 * 1024];
    let mut head_done = false;
    let first_chunk = tokio::time::timeout(Duration::from_secs(20), async {
        loop {
            let n = s.read(&mut chunk).await.expect("read");
            assert!(n > 0, "connection closed before any body byte");
            buf.extend_from_slice(&chunk[..n]);
            if !head_done && buf.windows(4).any(|w| w == b"\r\n\r\n") {
                head_done = true;
            }
            if head_done && buf.len() > 4096 {
                return;
            }
        }
    })
    .await;
    assert!(first_chunk.is_ok(), "body bytes arrived");
    assert!(
        !dash.stream_done(),
        "bytes reached the device before the mock finished writing — not buffered"
    );

    // …then the rest, and verify every byte against the pattern.
    let read_rest = async {
        loop {
            let n = match s.read(&mut chunk).await {
                Ok(0) => break,
                Ok(n) => n,
                Err(_) => break,
            };
            buf.extend_from_slice(&chunk[..n]);
        }
    };
    tokio::time::timeout(Duration::from_secs(60), read_rest)
        .await
        .expect("full body within budget");
    let head_end = buf.windows(4).position(|w| w == b"\r\n\r\n").unwrap();
    let body = &buf[head_end + 4..];
    assert_eq!(body.len(), size, "all 50 MiB relayed");
    for k in 0..body.len() {
        assert_eq!(body[k], pattern_byte(k % PATTERN_BLOCK), "byte {k} of the pattern");
    }
}

#[tokio::test]
async fn head_answers_headers_only() {
    let dash = mock_dashboard().await;
    standard_fixtures(&dash);
    let sk = test_key(1);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], default_media()).await;

    // Document (no HEAD upstream on download — the sidecar probes with
    // Range 0-0 and must not send HEAD there).
    let (doc_id, _) = claim_ok(sc.addr, &sk, "s-chat1", PDF_SPACED).await;
    let r = signed_http(sc.addr, &sk, "HEAD", &format!("/v1/media/{doc_id}"), b"").await;
    assert_eq!(r.status, 200);
    assert_eq!(r.header("content-length").unwrap(), "4000");
    assert_eq!(r.header("content-type").unwrap(), "application/pdf");
    assert_eq!(r.header("accept-ranges").unwrap(), "bytes");
    assert!(r.body.is_empty(), "HEAD carries no body");
    assert!(
        !dash.seen().iter().any(|(m, p, _, _)| m == "HEAD" && p.starts_with("/api/files/download")),
        "download is HEAD-ed upstream (the dashboard 405s it)"
    );

    // Audio HEAD goes to the stream route, which does support HEAD.
    let (wav_id, _) = claim_ok(sc.addr, &sk, "s-chat1", "~/hermes/out/tts.wav").await;
    let r = signed_http(sc.addr, &sk, "HEAD", &format!("/v1/media/{wav_id}"), b"").await;
    assert_eq!(r.status, 200);
    assert_eq!(r.header("content-length").unwrap(), "1000");
    assert!(r.body.is_empty());
}

#[tokio::test]
async fn concurrent_claims_are_independent() {
    let dash = mock_dashboard().await;
    standard_fixtures(&dash);
    let sk = test_key(1);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], default_media()).await;

    let paths = [PNG, "~/hermes/out/tts.wav", PDF_SPACED, "/home/user/other/thing.zip"];
    // /home/user/other/thing.zip is only tagged in s-chat2 — claim it there.
    let mut tasks = tokio::task::JoinSet::new();
    for p in paths {
        let addr = sc.addr;
        let sk = sk.clone();
        tasks.spawn(async move {
            let body = serde_json::json!({ "session_id": if p.ends_with("thing.zip") { "s-chat2" } else { "s-chat1" }, "path": p }).to_string();
            signed_http(addr, &sk, "POST", "/v1/media/claim", body.as_bytes()).await
        });
    }
    let mut ids = Vec::new();
    while let Some(res) = tasks.join_next().await {
        let r = res.expect("task");
        assert_eq!(r.status, 200, "concurrent claim admitted: {:?}", r.body);
        ids.push(r.json()["media_id"].as_str().unwrap().to_string());
    }
    let uniq: std::collections::HashSet<_> = ids.iter().cloned().collect();
    assert_eq!(uniq.len(), 4, "distinct media_ids");

    // All four stream to completion afterwards.
    for id in &ids {
        let r = signed_http(sc.addr, &sk, "GET", &format!("/v1/media/{id}"), b"").await;
        assert_eq!(r.status, 200, "{id} streams");
    }
}

#[tokio::test]
async fn transcript_scan_pages_past_the_first_page() {
    let dash = mock_dashboard().await;
    // 600 messages; the tag is in #550 — only the second page finds it.
    let mut msgs = Vec::new();
    for i in 0..600 {
        if i == 550 {
            msgs.push(format!("MEDIA:{PNG}"));
        } else {
            msgs.push(format!("note {i}"));
        }
    }
    let refs: Vec<&str> = msgs.iter().map(|s| s.as_str()).collect();
    dash.add_session("s-paged", &refs);
    dash.add_file(PNG, MockFile::ok(vec![b'p'; 16], "image/png"));
    let sk = test_key(1);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], default_media()).await;

    let (id, _) = claim_ok(sc.addr, &sk, "s-paged", PNG).await;
    let r = signed_http(sc.addr, &sk, "GET", &format!("/v1/media/{id}"), b"").await;
    assert_eq!(r.status, 200);
    let pages: Vec<_> = dash
        .request_lines()
        .into_iter()
        .filter(|l| l.contains("/messages"))
        .collect();
    assert!(pages.len() >= 2, "scanned at least two pages: {pages:?}");
    assert!(pages.iter().any(|l| l.contains("offset=500")), "reached page two");
}

#[tokio::test]
async fn unsigned_claims_rejected_and_device_rate_limited() {
    let dash = mock_dashboard().await;
    standard_fixtures(&dash);
    let sk = test_key(1);
    let media =
        crate::config::MediaConfig { claim_burst: 2, claim_refill_per_sec: 0, ..default_media() };
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], media).await;

    // Unsigned → 401, before any transcript read.
    let r = raw_http(sc.addr, "POST", "/v1/media/claim", &[], br#"{"session_id":"s-chat1","path":"/x"}"#).await;
    assert_eq!(r.status, 401);
    assert!(dash.seen().is_empty(), "no upstream traffic for unsigned callers");

    // Signed twice fills the device bucket…
    claim_ok(sc.addr, &sk, "s-chat1", PNG).await;
    claim_ok(sc.addr, &sk, "s-chat1", "~/hermes/out/tts.wav").await;
    // …the third claim within the burst cap → 429.
    let body = serde_json::json!({ "session_id": "s-chat1", "path": PDF_SPACED }).to_string();
    let r = signed_http(sc.addr, &sk, "POST", "/v1/media/claim", body.as_bytes()).await;
    assert_eq!(r.status, 429);
    assert_eq!(r.json()["error"], "rate_limited");
}

#[tokio::test]
async fn get_on_claim_route_is_not_found() {
    let dash = mock_dashboard().await;
    let sk = test_key(1);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], default_media()).await;
    let r = signed_http(sc.addr, &sk, "GET", "/v1/media/claim", b"").await;
    assert_eq!(r.status, 405, "only POST claims");
}

// ── M2: budgets, pools, concurrency ─────────────────────────────────────

/// The M1 failure mode from the brief: one image costs two challenges, so a
/// cold chat with 12 images cost 24 — past the old shared burst of 10, and
/// into the same bucket the chat WebSocket handshake needs. With the M2
/// media budgets every claim+fetch pair succeeds with no 429, and a plain
/// `/challenge` + `/ws` upgrade from the SAME IP mid-burst still passes.
#[tokio::test]
async fn cold_chat_of_12_images_no_429_and_chat_alive_mid_burst() {
    let dash = mock_dashboard().await;
    let mut msgs = Vec::new();
    let mut paths = Vec::new();
    for i in 0..12 {
        let p = format!("/home/user/hermes/out/shot{i:02}.png");
        dash.add_file(&p, MockFile::ok(vec![(i % 7) as u8; 64], "image/png"));
        paths.push(p.clone());
        msgs.push(format!("MEDIA:{p}"));
    }
    let refs: Vec<&str> = msgs.iter().map(|s| s.as_str()).collect();
    dash.add_session("s-cold", &refs);
    let sk = test_key(1);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], default_media()).await;

    for (i, p) in paths.iter().enumerate() {
        // claim + fetch: two media challenges, two media requests, one claim.
        let (id, _) = claim_ok(sc.addr, &sk, "s-cold", p).await;
        let r = signed_http(sc.addr, &sk, "GET", &format!("/v1/media/{id}"), b"").await;
        assert_eq!(r.status, 200, "image {i} must stream, no 429");
        assert_eq!(r.body.len(), 64);

        if i == 5 {
            // Mid-burst from the same IP: the chat handshake budget is
            // untouched — a plain challenge + signed /ws upgrade succeeds
            // (the 101 proves auth and rate limits both passed; the mock
            // dash is not a ws server, so the socket closes right after).
            let ws = signed_connect(sc.addr, &sk).await;
            assert!(
                ws.is_ok(),
                "chat handshake mid media burst: {:?}",
                ws.err().as_ref().map(rejection_status)
            );
        }
    }
    // All 24 media challenges + 24 media requests landed; the 12th image
    // still worked, so nothing hit a media 429 along the way.
}

/// Draining the media budgets to 429 leaves every chat budget intact: the
/// plain `/challenge` bucket is still full (10 successes then its own 429)
/// and a `/ws` upgrade still passes.
#[tokio::test]
async fn draining_media_budgets_leaves_chat_budgets_untouched() {
    let dash = mock_dashboard().await;
    standard_fixtures(&dash);
    let sk = test_key(1);
    let media = crate::config::MediaConfig {
        media_challenge_burst: 8,
        media_challenge_refill_per_sec: 0,
        media_request_burst: 4,
        media_request_refill_per_sec: 0,
        ..default_media()
    };
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], media).await;

    // Fill the media-request bucket: 1 claim + 3 fetches = 4 requests.
    let (id, _) = claim_ok(sc.addr, &sk, "s-chat1", PNG).await;
    for _ in 0..3 {
        let r = signed_http(sc.addr, &sk, "GET", &format!("/v1/media/{id}"), b"").await;
        assert_eq!(r.status, 200);
    }
    // The 5th media request → 429 (media budget drained).
    let r = signed_http(sc.addr, &sk, "GET", &format!("/v1/media/{id}"), b"").await;
    assert_eq!(r.status, 429);
    assert_eq!(r.json()["error"], "rate_limited");

    // Drain the media-challenge bucket too (5 challenges used, 3 left).
    for _ in 0..3 {
        fetch_media_nonce(sc.addr).await;
    }
    assert_eq!(http_get(sc.addr, "/challenge?for=media").await.status, 429);

    // Chat budgets: a /ws upgrade (plain challenge + ws bucket) still passes.
    let ws = signed_connect(sc.addr, &sk).await;
    assert!(
        ws.is_ok(),
        "ws upgrade after media drain: {:?}",
        ws.err().as_ref().map(rejection_status)
    );
    // The plain /challenge bucket is still FULL: the upgrade above used one
    // of its 10 burst tokens, the other 9 are all still there…
    for i in 0..9 {
        assert_eq!(http_get(sc.addr, "/challenge").await.status, 200, "chat challenge {i}");
    }
    // …and it enforces its own burst after that — untouched by the 13 media
    // challenge calls above.
    assert_eq!(http_get(sc.addr, "/challenge").await.status, 429);
}

/// A held-open GET stream occupies one of the device's 6 slots; the 7th
/// concurrent stream gets 429 `rate_limited`, and a slot frees when a
/// stream ENDS (EOF) or the client ABORTS (body dropped). HEAD holds no
/// slot (it is a probe, not a transfer).
#[tokio::test]
async fn seventh_concurrent_stream_is_429_until_a_slot_frees() {
    let dash = mock_dashboard().await;
    // 40 blocks of 64 KiB, one block per 150 ms ≈ 6 s of upstream streaming.
    let size = 40 * PATTERN_BLOCK;
    dash.add_session("s-slow", &["MEDIA:/data/slow/big video.mp4"]);
    dash.add_file(
        "/data/slow/big video.mp4",
        MockFile { status: 200, mime: "video/mp4".into(), body: FileBody::Slow { size, block_delay_ms: 150 } },
    );
    let sk = test_key(1);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], default_media()).await;
    let (id, _) = claim_ok(sc.addr, &sk, "s-slow", "/data/slow/big video.mp4").await;

    // Hold six streams open mid-body: each reads the head, then parks.
    let mut held: Vec<TcpStream> = Vec::new();
    for _ in 0..6 {
        held.push(open_and_hold(sc.addr, &sk, &id).await);
    }
    // HEAD still answers — a probe holds no stream slot.
    let r = signed_http(sc.addr, &sk, "HEAD", &format!("/v1/media/{id}"), b"").await;
    assert_eq!(r.status, 200, "HEAD does not consume a stream slot");

    // The 7th GET → 429 rate_limited.
    let r = signed_http(sc.addr, &sk, "GET", &format!("/v1/media/{id}"), b"").await;
    assert_eq!(r.status, 429);
    assert_eq!(r.json()["error"], "rate_limited");

    // A stream ENDING frees its slot: drain stream 0 to EOF, then a new
    // GET is admitted again.
    drain_to_eof(held.remove(0)).await;
    let mut _again = open_and_hold(sc.addr, &sk, &id).await;

    // A client ABORT frees its slot too: drop stream 1's socket; the slot
    // releases asynchronously (hyper drops the body on the write error), so
    // poll until a fresh stream is admitted.
    drop(held.remove(0));
    let mut admitted = false;
    for _ in 0..40 {
        if let Ok(Some(s)) = tokio::time::timeout(
            Duration::from_secs(1),
            open_and_hold_opt(sc.addr, &sk, &id),
        )
        .await
        {
            drain_to_eof(s).await;
            admitted = true;
            break;
        }
        // still full — the abort has not been noticed yet
    }
    assert!(admitted, "aborting a client freed a stream slot");
}

/// Open a signed GET and read just the response head, keeping the socket
/// open mid-body — one held stream slot.
async fn open_and_hold(addr: SocketAddr, sk: &ed25519_dalek::SigningKey, id: &str) -> TcpStream {
    match open_and_hold_opt(addr, sk, id).await {
        Some(s) => s,
        None => panic!("stream {id} was refused (expected a slot)"),
    }
}

/// [`open_and_hold`] for poll loops: `None` = 429 (all slots busy).
async fn open_and_hold_opt(
    addr: SocketAddr,
    sk: &ed25519_dalek::SigningKey,
    id: &str,
) -> Option<TcpStream> {
    let nonce = fetch_media_nonce(addr).await;
    let mut s = TcpStream::connect(addr).await.expect("connect sidecar");
    let req = format!(
        "GET /v1/media/{id} HTTP/1.1\r\nHost: qa\r\nx-karga-device: {}\r\nx-karga-nonce: {nonce}\r\nx-karga-sig: {}\r\nConnection: close\r\n\r\n",
        pubkey_b64(sk),
        sign_nonce(sk, &nonce)
    );
    s.write_all(req.as_bytes()).await.expect("write");
    let mut buf = Vec::new();
    let mut chunk = [0u8; 8192];
    loop {
        let n = tokio::time::timeout(Duration::from_secs(10), s.read(&mut chunk))
            .await
            .expect("read within 10s")
            .expect("read");
        assert!(n > 0, "closed before head");
        buf.extend_from_slice(&chunk[..n]);
        if let Some(head_end) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            let head = String::from_utf8_lossy(&buf[..head_end]).to_string();
            if !head.starts_with("HTTP/1.1 200") {
                assert!(head.starts_with("HTTP/1.1 429"), "unexpected head: {head}");
                return None;
            }
            return Some(s);
        }
    }
}

/// Read a held stream to EOF (upstream ends → the slot frees on end).
async fn drain_to_eof(mut s: TcpStream) {
    let mut chunk = [0u8; 64 * 1024];
    loop {
        match tokio::time::timeout(Duration::from_secs(30), s.read(&mut chunk)).await {
            Err(_) => panic!("stream did not end within 30s"),
            Ok(Ok(0)) | Ok(Err(_)) => return,
            Ok(Ok(_)) => {}
        }
    }
}

/// The media and chat nonce pools never cross: a media nonce is rejected by
/// `/ws`, a chat nonce is rejected by a media route (both 401 — the nonce is
/// simply unknown in the other pool).
#[tokio::test]
async fn media_and_chat_nonce_pools_do_not_cross() {
    let dash = mock_dashboard().await;
    standard_fixtures(&dash);
    let sk = test_key(1);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], default_media()).await;

    // Media nonce on /ws → 401.
    let media_nonce = fetch_media_nonce(sc.addr).await;
    let err = connect_ws_raw(sc.addr, &pubkey_b64(&sk), &media_nonce, &sign_nonce(&sk, &media_nonce))
        .await
        .err()
        .expect("/ws must refuse a media-pool nonce");
    assert_eq!(rejection_status(&err).as_u16(), 401);

    // Chat nonce on a media route → 401 (before any transcript read).
    let seen_before = dash.seen().len();
    let chat_nonce = fetch_nonce(sc.addr).await;
    let hdrs: Vec<(&str, String)> = vec![
        ("x-karga-device", pubkey_b64(&sk)),
        ("x-karga-nonce", chat_nonce.clone()),
        ("x-karga-sig", sign_nonce(&sk, &chat_nonce)),
    ];
    let body = serde_json::json!({ "session_id": "s-chat1", "path": PNG }).to_string();
    let r = raw_http(sc.addr, "POST", "/v1/media/claim", &hdrs, body.as_bytes()).await;
    assert_eq!(r.status, 401, "chat-pool nonce is unknown to the media routes");
    assert_eq!(dash.seen().len(), seen_before, "no upstream traffic for a wrong-pool nonce");

    // And the same media_id still streams with a proper media nonce — the
    // refused attempts burned nothing.
    let (id, _) = claim_ok(sc.addr, &sk, "s-chat1", PNG).await;
    let r = signed_http(sc.addr, &sk, "GET", &format!("/v1/media/{id}"), b"").await;
    assert_eq!(r.status, 200);
}

// ── N18-S: one log line per claim outcome (R6 B4) ─────────────────────
//
// The claim outcomes that only bumped a metric (`not_found`, `denied`,
// `too_large`, `unsupported_media`, `upstream`) previously left no log
// line at all — the 9 Oct not_found claim was invisible in the sidecar
// journal. Each test drives the REAL handler in-process and asserts the
// captured `tracing` output carries exactly one line for its outcome,
// with the outcome code, the HTTP status and the path_hash — and never
// the path itself.

/// Shared sink for the whole e2e process: a global fmt subscriber whose
/// writer appends into one string. Installed once; tests snapshot and
/// filter by (outcome code, path_hash), which is unique per claim below,
/// so parallel tests can never collide on each other's lines.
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

fn claim_log_capture() -> Arc<Mutex<String>> {
    static CAP: std::sync::OnceLock<Arc<Mutex<String>>> = std::sync::OnceLock::new();
    CAP.get_or_init(|| {
        let buf: Arc<Mutex<String>> = Arc::new(Mutex::new(String::new()));
        let sub = tracing_subscriber::fmt()
            .with_ansi(false)
            .with_max_level(tracing_subscriber::filter::LevelFilter::INFO)
            .with_writer(LogBuf(buf.clone()))
            .finish();
        let _ = tracing::subscriber::set_global_default(sub);
        buf
    })
    .clone()
}

/// The captured lines naming `outcome=<code>` for exactly this path —
/// the hash is computed the way the sidecar does (metrics::fingerprint,
/// 12-char prefix).
fn outcome_lines(logs: &Arc<Mutex<String>>, code: &str, path: &str) -> Vec<String> {
    let hash = crate::metrics::fingerprint(path.as_bytes())[..12].to_string();
    logs.lock()
        .unwrap()
        .split('\n')
        .filter(|l| l.contains(&format!("outcome={code}")) && l.contains(&format!("path_hash={hash}")))
        .map(String::from)
        .collect()
}

/// Exactly one line for this outcome, with the HTTP status, and never a
/// full path in it.
fn assert_one_outcome_line(logs: &Arc<Mutex<String>>, code: &str, status: u16, path: &str) {
    let lines = outcome_lines(logs, code, path);
    assert_eq!(lines.len(), 1, "exactly one {code} line for {path:?}, got {lines:?}");
    let line = &lines[0];
    assert!(line.contains("media claim"), "message names the claim: {line}");
    assert!(line.contains(&format!("status={status}")), "HTTP status on the line: {line}");
    assert!(!line.contains(path), "never a full path: {line}");
}

async fn claim_req(
    addr: SocketAddr,
    sk: &ed25519_dalek::SigningKey,
    session: &str,
    path: &str,
) -> FullResp {
    let body = serde_json::json!({ "session_id": session, "path": path }).to_string();
    signed_http(addr, sk, "POST", "/v1/media/claim", body.as_bytes()).await
}

/// One claim-outcome case: fixtures → claim → contract response + one line.
async fn run_outcome_case(
    code: &str,
    status: u16,
    path: &str,
    file: Option<MockFile>,
    media: crate::config::MediaConfig,
) {
    let logs = claim_log_capture();
    let dash = mock_dashboard().await;
    // The tag must be in the transcript — everything here is a PROBE
    // outcome, past transcript admission.
    dash.add_session("s-n18", &[&format!("MEDIA:{path}")]);
    if let Some(f) = file {
        dash.add_file(path, f);
    }
    let sk = test_key(1);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], media).await;

    let r = claim_req(sc.addr, &sk, "s-n18", path).await;
    assert_eq!(r.status, status, "{code} keeps its contract status, body={:?}", r.body);
    assert_eq!(r.json()["error"], code, "{code} keeps its contract code");
    assert_one_outcome_line(&logs, code, status, path);
}

#[tokio::test]
async fn claim_outcome_not_found_logs_one_line() {
    run_outcome_case(
        "not_found",
        404,
        "/n18/gone/a.png",
        Some(MockFile::err(404)),
        default_media(),
    )
    .await;
}

#[tokio::test]
async fn claim_outcome_denied_logs_one_line() {
    run_outcome_case(
        "denied",
        403,
        "/n18/.hermes/auth.json",
        Some(MockFile::err(403)),
        default_media(),
    )
    .await;
}

#[tokio::test]
async fn claim_outcome_too_large_logs_one_line() {
    run_outcome_case(
        "too_large",
        413,
        "/n18/big/report.pdf",
        Some(MockFile::ok(vec![b'B'; 4000], "application/pdf")),
        crate::config::MediaConfig { max_bytes: 1024, ..default_media() },
    )
    .await;
}

#[tokio::test]
async fn claim_outcome_unsupported_media_logs_one_line() {
    // `.m2a` classifies as audio but is not streamable — the probe refuses
    // locally (contract §3), no upstream file needed.
    run_outcome_case(
        "unsupported_media",
        415,
        "/n18/sfx/sound.m2a",
        None,
        default_media(),
    )
    .await;
}

#[tokio::test]
async fn claim_outcome_upstream_logs_one_line() {
    // The dashboard answering 5xx on the probe is a transport outcome —
    // `upstream`, distinct from every admission decision.
    run_outcome_case(
        "upstream",
        502,
        "/n18/broken/x.pdf",
        Some(MockFile::err(500)),
        default_media(),
    )
    .await;
}

// ── ST7: the app-session transcript shape ───────────────────────────────────

/// The failing delivery, replayed server-side: the phone never asked for the
/// APK because the app half never hosted the card (ST7 app fix) — this test
/// pins that the SIDECAR half would have admitted it against a transcript
/// with the shape the dashboard serves (tools/synth_fixtures.py writes it:
/// tool rows with JSON content, reasoning-only assistant rows with EMPTY
/// content, plain assistant rows) including the build-delivery row whose
/// standalone `MEDIA:` line names the APK. Signed media challenge → claim →
/// 200 `apk` with full metadata → the stream serves the bytes.
#[tokio::test]
async fn st7_transcript_admits_the_delivered_apk() {
    let dash = mock_dashboard().await;
    let doc: serde_json::Value =
        serde_json::from_str(include_str!("../fixtures/st7-app-session-transcript.json")).unwrap();
    let sid = doc["session_id"].as_str().unwrap().to_string();
    let rows = doc["messages"].as_array().unwrap().clone();
    assert!(
        rows.iter().any(|m| m["content"]
            .as_str()
            .map(|c| c.contains("MEDIA:/home/user/.hermes/cache/documents/karga-demo-release-0a1b2c3d.apk"))
            .unwrap_or(false)),
        "fixture must carry the delivery row's MEDIA: line"
    );
    assert!(
        rows.iter().any(|m| m["role"] == "assistant" && m["content"].as_str() == Some("")),
        "fixture must carry the empty-content reasoning-only rows the real transcript has"
    );
    dash.add_session_rows(&sid, rows);
    const APK: &str = "/home/user/.hermes/cache/documents/karga-demo-release-0a1b2c3d.apk";
    dash.add_file(
        APK,
        MockFile::ok(vec![b'A'; 4096], "application/vnd.android.package-archive"),
    );

    let sk = test_key(7);
    let sc = spawn_media_sidecar(dash.addr.port(), &[&sk], default_media()).await;

    let (media_id, v) = claim_ok(sc.addr, &sk, &sid, APK).await;
    assert_eq!(v["kind"], "apk");
    assert_eq!(v["name"], "karga-demo-release-0a1b2c3d.apk");
    assert_eq!(v["size"], 4096);
    assert_eq!(v["voice"], false);

    // the claim really binds to the exact stored id the app sends
    let seen = dash.seen();
    let transcript = seen
        .iter()
        .find(|(m, p, _, _)| m == "GET" && p.contains("/messages"))
        .expect("sidecar read the transcript");
    assert!(transcript.1.contains(&sid), "claim read this session's transcript");

    // and the stream delivers the file
    let r = signed_http(sc.addr, &sk, "GET", &format!("/v1/media/{media_id}"), b"").await;
    assert_eq!(r.status, 200);
    assert_eq!(r.body.len(), 4096);
}
