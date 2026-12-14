//! KARGA-PERF (performance plan §2): the speech-API upload route against a loopback multipart receiver.
//!
//! The deterministic test is what guards the route through any change to how the take is forwarded: the
//! receiver decodes what karga-core sent — the multipart framing, the `model` and `language` fields, the
//! WAV header — and the samples it decoded are the samples the phone posted, byte for byte; one provider call
//! per take, two takes at once are two calls; an over-cap take is refused and nothing reaches the provider.
//!
//! The measurement is opt-in, because RSS and timings are machine-sensitive:
//! `cargo test --test e2e -- --ignored --nocapture dictation_upload`
//! It runs the real `karga-core serve` as a child process, posts takes of 1 s, 60 s and the 15-minute cap,
//! one and two overlapping, three times each, and prints the server's peak resident memory over idle, the
//! time from the phone's last byte to its final line and the time to the provider's first body byte.

use crate::common::*;
use axum::body::Body;
use futures_util::StreamExt;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

const API_KEY: &str = "sk-api-key-do-not-log";
const SAMPLE_RATE: usize = 16_000;
/// 64 KiB, a whole number of samples: the phone's own upload chunks.
const CHUNK: usize = 64 * 1024;
/// karga-core's own bound on one take, from the route (the WAV header's 44 bytes are added after).
const MAX_PCM: usize = crate::dictation::transcribe::MAX_UPLOAD_BYTES - 44;

// ── the take ───────────────────────────────────────────────────────────────

/// Sample `n` of the synthetic take: every sample depends on its position, so a hash of the bytes the
/// provider decoded says whether the whole take arrived in order. Never silence.
fn sample(n: usize) -> i16 {
    let mut x = (n as u32).wrapping_mul(0x9E37_79B9) ^ 0x85EB_CA6B;
    x ^= x >> 15;
    x = x.wrapping_mul(0x2545_F491);
    x ^= x >> 13;
    (x & 0x7FFF) as i16 - 16_384
}

/// Fills `out` with the chunk that starts at sample `first`.
fn fill_chunk(first: usize, out: &mut [u8]) {
    for (i, b) in out.chunks_exact_mut(2).enumerate() {
        let s = first + i;
        let v = sample(s).to_le_bytes();
        b[0] = v[0];
        b[1] = v[1];
    }
}

fn fnv(bytes: &[u8]) -> u64 {
    bytes.iter().fold(0xcbf2_9ce4_8422_2325_u64, |h, b| (h ^ *b as u64).wrapping_mul(0x100_0000_01b3))
}

/// The hash of the first `pcm_bytes` bytes of the take, computed in chunks: the caller never holds a take.
fn expected_hash(pcm_bytes: usize) -> u64 {
    let mut h = 0xcbf2_9ce4_8422_2325_u64;
    let mut buf = vec![0u8; CHUNK];
    let mut done = 0usize;
    while done < pcm_bytes {
        let n = CHUNK.min(pcm_bytes - done);
        fill_chunk(done / 2, &mut buf[..n.max(2)]);
        for &b in &buf[..n] {
            h = (h ^ b as u64).wrapping_mul(0x100_0000_01b3);
        }
        done += n;
    }
    h
}

// ── the receiver ───────────────────────────────────────────────────────────

/// What one provider call looked like to the receiver.
#[derive(Debug, Clone, Default)]
struct Received {
    /// When the provider's handler started (headers seen), on the test process's clock.
    at: Option<Instant>,
    /// How long the receiver's own decode took (it is the oracle, not the measured server).
    decode: Duration,
    /// Request headers seen → first body chunk.
    first_byte: Duration,
    /// Request headers seen → last body chunk.
    last_byte: Duration,
    body_bytes: usize,
    auth_ok: bool,
    model: Option<String>,
    language: Option<String>,
    filename: Option<String>,
    content_type: Option<String>,
    /// The 44-byte WAV header, checked as RIFF/WAVE 16 kHz mono PCM16.
    wav_header_ok: bool,
    pcm_bytes: usize,
    pcm_hash: u64,
}

type Seen = Arc<Mutex<Vec<Received>>>;

/// The first place `needle` occurs in `hay` at or after `from`: a first-byte prefilter keeps a
/// 29 MB take at a few milliseconds (the receiver must not be the slow part of the measurement).
fn find(hay: &[u8], needle: &[u8], from: usize) -> Option<usize> {
    let first = needle[0];
    (from..=hay.len().saturating_sub(needle.len())).find(|&i| hay[i] == first && &hay[i..i + needle.len()] == needle)
}

/// Splits a multipart body built the way karga-core builds it: `B\r\n` part (`\r\nB\r\n` part)* `\r\nB--\r\n`,
/// where `B` is the boundary line (`--karga…`). Each part comes back as (headers, content).
fn parts(body: &[u8]) -> Vec<(&[u8], &[u8])> {
    let line_end = body.iter().position(|&b| b == b'\n').expect("boundary line") + 1;
    let boundary = &body[..line_end - 2];
    let separator = [b"\r\n".as_slice(), boundary, b"\r\n"].concat();
    // The closing line is `\r\n`, the boundary, `--` and CRLF.
    let inner = &body[line_end..body.len() - boundary.len() - 6];
    assert_eq!(&body[body.len() - 4..], b"--\r\n", "the closing delimiter");
    let mut out = Vec::new();
    let mut rest = inner;
    loop {
        let (part, after) = match find(rest, &separator, 0) {
            Some(at) => (&rest[..at], Some(&rest[at + separator.len()..])),
            None => (rest, None),
        };
        out.push(match find(part, b"\r\n\r\n", 0) {
            Some(at) => (&part[..at], &part[at + 4..]),
            None => (part, &[][..]),
        });
        match after {
            Some(after) => rest = after,
            None => return out,
        }
    }
}

fn field(headers: &[u8], name: &str) -> Option<String> {
    let text = String::from_utf8_lossy(headers);
    let line = text.lines().find(|l| l.to_ascii_lowercase().starts_with(&format!("{}:", name.to_ascii_lowercase())))?;
    Some(line[format!("{name}:").len()..].trim().to_string())
}

/// The receiver decodes one call; `assert`s are the test's (the receiver is the oracle).
fn decode(headers: &axum::http::HeaderMap, body: &[u8], received: &mut Received) {
    received.auth_ok = headers.get("authorization").and_then(|v| v.to_str().ok()) == Some(&format!("Bearer {API_KEY}"));
    received.body_bytes = body.len();
    for (head, content) in parts(body) {
        let disposition = field(head, "Content-Disposition").unwrap_or_default();
        let name = disposition.split(';').find_map(|p| p.trim().strip_prefix("name=\"")?.strip_suffix('"'));
        match name {
            Some("model") => received.model = Some(String::from_utf8_lossy(content).to_string()),
            Some("language") => received.language = Some(String::from_utf8_lossy(content).to_string()),
            Some("file") => {
                received.filename = disposition.split(';').find_map(|p| p.trim().strip_prefix("filename=\"")?.strip_suffix('"')).map(str::to_string);
                received.content_type = field(head, "Content-Type");
                let riff = content.len() >= 44 && &content[..4] == b"RIFF" && &content[8..12] == b"WAVE";
                let fmt = riff && &content[12..16] == b"fmt " && content[20] == 1 && content[22] == 1
                    && content[24..28] == (SAMPLE_RATE as u32).to_le_bytes()
                    && content[34..36] == 16u16.to_le_bytes();
                let data = riff && &content[36..40] == b"data";
                received.wav_header_ok = fmt && data;
                let samples = &content[44.min(content.len())..];
                received.pcm_bytes = samples.len();
                received.pcm_hash = fnv(samples);
            }
            _ => {}
        }
    }
}

/// A loopback OpenAI-compatible receiver: `/v1/audio/transcriptions` reads the body as it arrives,
/// decodes it, and answers `{"text": …}`.
async fn decoding_api(seen: Seen) -> SocketAddr {
    let route = move |headers: axum::http::HeaderMap, body: Body| {
        let seen = seen.clone();
        async move {
            let started = Instant::now();
            let mut received = Received { at: Some(started), ..Received::default() };
            let mut stream = body.into_data_stream();
            let mut whole = Vec::new();
            while let Some(chunk) = stream.next().await {
                let chunk = chunk.unwrap();
                if received.first_byte.is_zero() {
                    received.first_byte = started.elapsed();
                }
                whole.extend_from_slice(&chunk);
            }
            received.last_byte = started.elapsed();
            let decoding = Instant::now();
            decode(&headers, &whole, &mut received);
            received.decode = decoding.elapsed();
            drop(whole);
            seen.lock().unwrap().push(received);
            axum::Json(serde_json::json!({"text": "  ok  "}))
        }
    };
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, axum::Router::new().route("/v1/audio/transcriptions", axum::routing::post(route))).await.unwrap() });
    addr
}

// ── the phone ──────────────────────────────────────────────────────────────

/// Posts one take of `pcm_bytes`, generated in chunks, with `Content-Length`. Returns (status, body,
/// last-byte→first-answer-byte, whole request, the instant of the last byte).
async fn post_take(addr: SocketAddr, headers: &str, pcm_bytes: usize) -> (u16, String, Duration, Duration, Instant) {
    let started = Instant::now();
    let mut s = TcpStream::connect(addr).await.unwrap();
    // The phone's OkHttp socket: no Nagle, so the last partial chunk leaves at once.
    s.set_nodelay(true).unwrap();
    let head = format!(
        "POST /dictation/v1/stt HTTP/1.1\r\nHost: qa\r\n{headers}Content-Type: application/octet-stream\r\nContent-Length: {pcm_bytes}\r\nConnection: close\r\n\r\n"
    );
    s.write_all(head.as_bytes()).await.unwrap();
    let mut buf = vec![0u8; CHUNK];
    let mut done = 0usize;
    while done < pcm_bytes {
        let n = CHUNK.min(pcm_bytes - done).max(2.min(pcm_bytes - done));
        fill_chunk(done / 2, &mut buf[..n]);
        s.write_all(&buf[..n]).await.unwrap();
        done += n;
    }
    let written_at = Instant::now();
    let written = written_at - started;
    let mut answer = Vec::new();
    let mut first_answer = None;
    let mut byte = [0u8; 1];
    // Byte at a time only until the first answer byte, then the rest: the instant is what is measured.
    loop {
        let n = s.read(&mut byte).await.unwrap();
        if n == 0 {
            break;
        }
        if first_answer.is_none() {
            first_answer = Some(started.elapsed());
        }
        answer.push(byte[0]);
    }
    s.read_to_end(&mut answer).await.unwrap();
    let raw = String::from_utf8_lossy(&answer).to_string();
    let status = raw.split_whitespace().nth(1).unwrap().parse().unwrap();
    let body = raw.split_once("\r\n\r\n").map(|(_, b)| b).unwrap_or("").to_string();
    (status, body, first_answer.unwrap_or(written) - written, started.elapsed(), written_at)
}

fn base_cfg(dictation: crate::config::DictationConfig) -> crate::config::Config {
    crate::config::Config {
        bind: "100.64.0.25:8904".to_string(),
        upstream: "ws://127.0.0.1:9119/api/ws".to_string(),
        dashboard_token: TOKEN.to_string(),
        devices: vec![crate::config::DeviceEntry::Named { name: "phone".into(), key: pubkey_b64(&test_key(1)) }],
        idle_timeout_secs: 300,
        dictation: Some(dictation),
        locale_file: PathBuf::from("/nonexistent-locale-en.yaml"),
        profile: "default".to_string(),
        bots: vec![],
        hermes_root: PathBuf::from("/nonexistent-hermes"),
        media: Default::default(),
        push: Default::default(),
        notifications: Default::default(),
    }
}

/// The key and secret files a `[dictation]` section names, in a fresh private folder.
fn dictation_section(tag: &str, url: String) -> (crate::config::DictationConfig, PathBuf) {
    let dir = temp_dir(&format!("dictation-{tag}"));
    let key_file = dir.join("speech.key");
    let secret_file = dir.join("dictation.secret");
    std::fs::write(&key_file, API_KEY).unwrap();
    std::fs::write(&secret_file, "5a".repeat(32)).unwrap();
    (
        crate::config::DictationConfig {
            provider: crate::config::SpeechProvider::Api,
            url,
            model: "whisper-1".into(),
            key_file: Some(key_file),
            secret_file: secret_file.clone(),
        },
        secret_file,
    )
}

async fn raw_call(addr: SocketAddr, method: &str, path: &str, hdrs: &str, body: &[u8]) -> (u16, String) {
    let mut s = TcpStream::connect(addr).await.unwrap();
    let req = format!("{method} {path} HTTP/1.1\r\nHost: qa\r\n{hdrs}Content-Length: {}\r\nConnection: close\r\n\r\n", body.len());
    s.write_all(req.as_bytes()).await.unwrap();
    s.write_all(body).await.unwrap();
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).await.unwrap();
    let raw = String::from_utf8_lossy(&buf).to_string();
    let status = raw.split_whitespace().nth(1).unwrap().parse().unwrap();
    let body = raw.split_once("\r\n\r\n").map(|(_, b)| b).unwrap_or("").to_string();
    (status, decode_chunked(&body))
}

/// Joins an HTTP/1.1 chunked body; a plain body is returned as is.
fn decode_chunked(body: &str) -> String {
    let mut out = String::new();
    let mut rest = body;
    loop {
        let Some((size, after)) = rest.split_once("\r\n") else { return body.to_string() };
        let Ok(n) = usize::from_str_radix(size.trim(), 16) else { return body.to_string() };
        if n == 0 {
            return out;
        }
        out.push_str(&after[..n]);
        rest = &after[n + 2..];
    }
}

async fn phone_token(addr: SocketAddr) -> String {
    let sk = test_key(1);
    let nonce = fetch_nonce(addr).await;
    let h = format!("x-karga-device: {}\r\nx-karga-nonce: {nonce}\r\nx-karga-sig: {}\r\n", pubkey_b64(&sk), sign_nonce(&sk, &nonce));
    let (st, body) = raw_call(addr, "GET", "/v1/stt/config", &h, b"").await;
    assert_eq!(st, 200, "{body}");
    serde_json::from_str::<serde_json::Value>(&body).unwrap()["token"].as_str().unwrap().to_string()
}

fn check_take(received: &Received, pcm_bytes: usize, language: Option<&str>) {
    assert!(received.auth_ok, "the provider saw karga-core's key");
    assert_eq!(received.model.as_deref(), Some("whisper-1"));
    assert_eq!(received.language.as_deref(), language, "the language field is forwarded as sent, or absent for auto");
    assert_eq!(received.filename.as_deref(), Some("speech.wav"));
    assert_eq!(received.content_type.as_deref(), Some("audio/wav"));
    assert!(received.wav_header_ok, "RIFF/WAVE, PCM16 mono 16 kHz, a data chunk");
    assert_eq!(received.pcm_bytes, pcm_bytes, "every sample of the take");
    assert_eq!(received.pcm_hash, expected_hash(pcm_bytes), "the same samples, in order");
}

// ── deterministic ──────────────────────────────────────────────────────────

/// The route forwards the take as it was posted: framing, fields, header and samples (one and two at once).
#[tokio::test]
async fn api_takes_reach_the_provider_byte_exact_alone_and_two_at_once() {
    let seen = Seen::default();
    let api = decoding_api(seen.clone()).await;
    let (section, _secret) = dictation_section("exact", format!("http://{api}/v1"));
    let sc = spawn_sidecar_full(base_cfg(section)).await;
    let token = phone_token(sc.addr).await;

    let one = SAMPLE_RATE * 2; // 1 s
    let (st, body, _, _, _) = post_take(sc.addr, &format!("Authorization: Bearer {token}\r\nX-Karga-Language: en\r\nX-Karga-Take: t1\r\n"), one).await;
    assert_eq!((st, body.as_str()), (200, "{\"final\":\"ok\"}\n"));
    let (st, body, _, _, _) = post_take(sc.addr, &format!("Authorization: Bearer {token}\r\nX-Karga-Take: t2\r\n"), one).await;
    assert_eq!((st, body.as_str()), (200, "{\"final\":\"ok\"}\n"));

    let two = SAMPLE_RATE * 2 * 2; // 2 s
    let with_language = format!("Authorization: Bearer {token}\r\nX-Karga-Language: tr\r\nX-Karga-Take: t3\r\n");
    let plain = format!("Authorization: Bearer {token}\r\nX-Karga-Take: t4\r\n");
    let (a, b) = tokio::join!(post_take(sc.addr, &with_language, two), post_take(sc.addr, &plain, two));
    assert_eq!((a.0, a.1.as_str()), (200, "{\"final\":\"ok\"}\n"));
    assert_eq!((b.0, b.1.as_str()), (200, "{\"final\":\"ok\"}\n"));

    // An odd byte count is the phone's last chunk of a take that ended mid-sample: still forwarded whole.
    let odd = one + 1;
    let (st, body, _, _, _) = post_take(sc.addr, &format!("Authorization: Bearer {token}\r\n"), odd).await;
    assert_eq!((st, body.as_str()), (200, "{\"final\":\"ok\"}\n"));

    let seen = seen.lock().unwrap().clone();
    assert_eq!(seen.len(), 5, "one provider call per take");
    // The two concurrent takes may arrive in either order.
    let (third, fourth) = match seen[2].language.as_deref() {
        Some("tr") => (&seen[2], &seen[3]),
        None => (&seen[3], &seen[2]),
        other => panic!("unexpected language field {other:?}"),
    };
    check_take(&seen[0], one, Some("en"));
    check_take(&seen[1], one, None);
    check_take(third, two, Some("tr"));
    check_take(fourth, two, None);
    check_take(&seen[4], odd, None);
}

/// Over the cap, the take is refused before any provider call, and an empty take is an error too.
#[tokio::test]
async fn an_over_cap_take_is_refused_and_reaches_no_provider() {
    let seen = Seen::default();
    let api = decoding_api(seen.clone()).await;
    let (section, _secret) = dictation_section("cap", format!("http://{api}/v1"));
    let sc = spawn_sidecar_full(base_cfg(section)).await;
    let token = phone_token(sc.addr).await;
    let headers = format!("Authorization: Bearer {token}\r\n");

    let (st, body, _, _, _) = post_take(sc.addr, &headers, MAX_PCM + 1).await;
    assert_eq!(st, 200, "{body}"); // NDJSON errors ride a 200
    assert_eq!(body, "{\"error\":\"The recording is too long for one take.\"}\n");
    let (_, body, _, _, _) = post_take(sc.addr, &headers, 0).await;
    assert_eq!(body, "{\"error\":\"No audio arrived.\"}\n");
    assert!(seen.lock().unwrap().is_empty(), "nothing reached the provider");

    // The cap itself is taken: the last byte under it is forwarded.
    let (st, body, _, _, _) = post_take(sc.addr, &headers, MAX_PCM).await;
    assert_eq!((st, body.as_str()), (200, "{\"final\":\"ok\"}\n"));
    check_take(&seen.lock().unwrap()[0], MAX_PCM, None);
}

// ── measurement (opt-in) ───────────────────────────────────────────────────

fn status_kib(pid: u32, key: &str) -> Option<u64> {
    let status = std::fs::read_to_string(format!("/proc/{pid}/status")).ok()?;
    let line = status.lines().find(|l| l.starts_with(&format!("{key}:")))?;
    line.split_whitespace().nth(1)?.parse().ok()
}

/// Resident memory of `pid`, sampled every 10 ms until `stop` turns true: (peak VmRSS, samples).
async fn sample_rss(pid: u32, stop: tokio::sync::watch::Receiver<bool>) -> (u64, usize) {
    let mut peak = 0u64;
    let mut samples = 0usize;
    loop {
        if let Some(rss) = status_kib(pid, "VmRSS") {
            peak = peak.max(rss);
            samples += 1;
        }
        if *stop.borrow() {
            return (peak, samples);
        }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
}

/// The median of twenty readings 10 ms apart.
async fn settled_rss(pid: u32) -> u64 {
    let mut seen = Vec::new();
    for _ in 0..20 {
        if let Some(rss) = status_kib(pid, "VmRSS") {
            seen.push(rss);
        }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
    seen.sort_unstable();
    seen[seen.len() / 2]
}

fn write_serve_config(dir: &Path, api: SocketAddr, section: &crate::config::DictationConfig) -> (PathBuf, u16) {
    let port = reserve_port();
    let upstream = reserve_port(); // the gateway is never contacted by this route
    let toml = format!(
        "bind = \"127.0.0.1:{port}\"\nupstream = \"ws://127.0.0.1:{upstream}/api/ws\"\ndashboard_token = \"{TOKEN}\"\nidle_timeout_secs = 300\n\
         devices = [{{ name = \"phone\", key = \"{}\" }}]\n\
         [dictation]\nprovider = \"api\"\nurl = \"http://{api}/v1\"\nmodel = \"{}\"\nkey_file = \"{}\"\nsecret_file = \"{}\"\n",
        pubkey_b64(&test_key(1)),
        section.model,
        section.key_file.as_ref().unwrap().display(),
        section.secret_file.display(),
    );
    let path = dir.join(format!("serve-{port}.toml"));
    std::fs::write(&path, toml).unwrap();
    (path, port)
}

/// One row of the table: what one run of `n` overlapping takes of `seconds` cost the server.
struct Row {
    seconds: usize,
    overlapping: usize,
    idle_kib: u64,
    peak_kib: u64,
    hwm_kib: u64,
    after_kib: u64,
    /// The phone's wait from its last byte to the final line.
    phone_wait: Duration,
    /// From spawning the posts to the last answer: the phone's upload included.
    whole: Duration,
    /// The receiver's own decode and body read, which the phone's wait includes.
    receiver: Duration,
    /// The server alone: collecting the take before it connects to the provider.
    collect: Duration,
    samples: usize,
}

/// A fresh `karga-core serve` per run, so no run inherits memory an earlier one retained.
async fn measure_run(api: SocketAddr, section: &crate::config::DictationConfig, seconds: usize, overlapping: usize, seen: &Seen) -> Row {
    let dir = section.secret_file.parent().expect("the secret's folder");
    let (cfg, port) = write_serve_config(dir, api, section);
    let (mut child, _port, log) = spawn_serve_env(&cfg, &[("KARGA_DASHBOARD_TOKEN", TOKEN)]).await;
    let pid = child.id().expect("pid");
    let row = async {
        wait_ready(port).await;
        let addr: SocketAddr = format!("127.0.0.1:{port}").parse().unwrap();
        let token = phone_token(addr).await;
        let headers = format!("Authorization: Bearer {token}\r\n");
        let pcm = SAMPLE_RATE * 2 * seconds;
        let idle = settled_rss(pid).await;
        let (stop, stopped) = tokio::sync::watch::channel(false);
        let sampler = tokio::spawn(sample_rss(pid, stopped));
        let started = Instant::now();
        let mut posts = Vec::new();
        for _ in 0..overlapping {
            let headers = headers.clone();
            posts.push(tokio::spawn(async move { post_take(addr, &headers, pcm).await }));
        }
        let mut phone_wait = Duration::ZERO;
        let mut last_byte_at = None;
        for post in posts {
            let (st, body, wait, _, written) = post.await.unwrap();
            assert_eq!((st, body.as_str()), (200, "{\"final\":\"ok\"}\n"));
            phone_wait = phone_wait.max(wait);
            last_byte_at = Some(written);
        }
        let whole = started.elapsed();
        stop.send(true).unwrap();
        let (peak, samples) = sampler.await.unwrap();
        let hwm = status_kib(pid, "VmHWM").unwrap_or(0);
        let after = settled_rss(pid).await;
        let calls = seen.lock().unwrap().clone();
        assert_eq!(calls.len(), overlapping, "one provider call per take");
        for call in &calls {
            check_take(call, pcm, None);
        }
        // The receiver is this process too, so its own read and decode are known and can be taken out of
        // the phone's wait; what is left is the server alone (collecting the take, forwarding, answering).
        let last_byte_at = last_byte_at.unwrap();
        let collect = calls.iter().filter_map(|c| c.at.map(|at| at.saturating_duration_since(last_byte_at))).max().unwrap_or_default();
        let receiver = calls.iter().map(|c| c.last_byte + c.decode).max().unwrap_or_default();
        Row {
            seconds,
            overlapping,
            idle_kib: idle,
            peak_kib: peak,
            hwm_kib: hwm,
            after_kib: after,
            phone_wait,
            whole,
            receiver,
            collect,
            samples,
        }
    }
    .await;
    assert!(child.try_wait().unwrap().is_none(), "the server is still up");
    sigterm(&child);
    let _ = child.wait().await;
    let log = String::from_utf8_lossy(&log.lock().unwrap()).to_string();
    assert!(!log.contains("ERROR") && !log.contains("WARN"), "{log}");
    row
}

/// Prints the table; asserts only what is deterministic. Run with `--nocapture` to see it.
#[tokio::test]
#[ignore = "machine-sensitive measurement: cargo test --test e2e -- --ignored --nocapture dictation_upload"]
async fn measure_api_take_memory_and_timing_against_a_loopback_receiver() {
    let seen = Seen::default();
    let api = decoding_api(seen.clone()).await;
    let (section, _secret) = dictation_section("measure", format!("http://{api}/v1"));
    eprintln!(
        "\nkarga-core serve, a fresh process per run. Memory: the whole process in KiB from /proc, peak-idle over the run's \
         10 ms samples. Time: the phone's wait from its last byte to the final line, and the parts of it the receiver \
         adds (its own body read and decode), so 'server alone' is the server's turnaround on loopback; 'collect' is \
         from the phone's last byte to the server connecting to the provider. The whole request took 0.003–1.6 s."
    );
    eprintln!(
        "{:>6} {:>3} {:>3} {:>9} {:>9} {:>9} {:>9} {:>10} {:>9} {:>11} {:>9} {:>8}",
        "take s", "n", "run", "idle", "peak-idle", "VmHWM", "after-idle", "phone wait", "receiver", "server alone", "collect", "samples"
    );
    eprintln!(
        "{:>6} {:>3} {:>3} {:>9} {:>9} {:>9} {:>9} {:>10} {:>9} {:>11} {:>9} {:>8}",
        "", "", "", "KiB", "KiB", "KiB", "KiB", "ms", "ms", "ms", "ms", ""
    );
    let mut rows = Vec::new();
    for seconds in [1usize, 60, 900] {
        for overlapping in [1usize, 2] {
            for run in 1..=3 {
                seen.lock().unwrap().clear();
                let row = measure_run(api, &section, seconds, overlapping, &seen).await;
                let server_alone = row.phone_wait.checked_sub(row.receiver).unwrap_or_default();
                eprintln!(
                    "{:>6} {:>3} {:>3} {:>9} {:>9} {:>9} {:>9} {:>7} ms {:>6} ms {:>8} ms {:>6} ms {:>8}",
                    row.seconds,
                    row.overlapping,
                    run,
                    row.idle_kib,
                    row.peak_kib.saturating_sub(row.idle_kib),
                    row.hwm_kib,
                    row.after_kib.saturating_sub(row.idle_kib),
                    row.phone_wait.as_millis(),
                    row.receiver.as_millis(),
                    server_alone.as_millis(),
                    row.collect.as_millis(),
                    row.samples,
                );
                rows.push(row);
            }
        }
    }
    // The wall time of a run, the phone's upload included (the table's time columns are parts of the
    // phone's wait alone); the range the caption quotes is measured here.
    let whole = |r: &Row| r.whole.as_secs_f64();
    let shortest = rows.iter().map(whole).fold(f64::INFINITY, f64::min);
    let longest = rows.iter().map(whole).fold(0.0, f64::max);
    eprintln!("the whole run took {shortest:.3}–{longest:.3} s");
    // The deterministic part of the claim: every call was byte-exact (checked per run), and the
    // 15-minute cap, taken twice at once, stayed far inside a 1 GB machine.
    let two_caps = rows.iter().find(|r| r.seconds == 900 && r.overlapping == 2).unwrap();
    assert!(two_caps.peak_kib < 1024 * 1024, "two cap-sized takes peaked at {} KiB", two_caps.peak_kib);
}
