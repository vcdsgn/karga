//! B1: `GET /v1/locale/stop-notice` — Telegram's Stop copy from the
//! installed Hermes locale, delivered to signed devices like B0's
//! stt-config. Missing locale file/key → 404 after auth (the client then
//! uses its bundled copy); unsigned/unpaired/replayed → 401.

use crate::common::*;
use std::net::SocketAddr;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

fn paired_cfg(locale_file: &str) -> crate::config::Config {
    crate::config::Config {
        bind: "127.0.0.1:0".to_string(),
        upstream: "ws://127.0.0.1:9119/api/ws".to_string(),
        dashboard_token: TOKEN.to_string(),
        devices: vec![crate::config::DeviceEntry::Named {
            name: "phone".into(),
            key: pubkey_b64(&test_key(1)),
        }],
        idle_timeout_secs: 300,
        dictation: None,
        locale_file: std::path::PathBuf::from(locale_file),
        profile: "default".to_string(),
        bots: vec![],
        hermes_root: std::path::PathBuf::from("/nonexistent-hermes"),
        media: Default::default(),
        push: Default::default(),
        notifications: Default::default(),
    }
}

async fn call(addr: SocketAddr, path: &str, hdrs: &str) -> (u16, String) {
    let mut s = TcpStream::connect(addr).await.unwrap();
    let req = format!(
        "GET {path} HTTP/1.1\r\nHost: qa\r\n{hdrs}Content-Length: 0\r\nConnection: close\r\n\r\n"
    );
    s.write_all(req.as_bytes()).await.unwrap();
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).await.unwrap();
    let raw = String::from_utf8_lossy(&buf).to_string();
    let status = raw.split_whitespace().nth(1).unwrap().parse().unwrap();
    let body = raw.split("\r\n\r\n").nth(1).unwrap_or("").trim().to_string();
    (status, body)
}

/// Same call, but the response head too — PF1-3a asserts on ETag headers.
async fn call_full(addr: SocketAddr, path: &str, hdrs: &str) -> (u16, Vec<String>, String) {
    let mut s = TcpStream::connect(addr).await.unwrap();
    let req = format!(
        "GET {path} HTTP/1.1\r\nHost: qa\r\n{hdrs}Content-Length: 0\r\nConnection: close\r\n\r\n"
    );
    s.write_all(req.as_bytes()).await.unwrap();
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).await.unwrap();
    let raw = String::from_utf8_lossy(&buf).to_string();
    let (head, body) = raw.split_once("\r\n\r\n").unwrap_or((raw.as_str(), ""));
    let status = head.split_whitespace().nth(1).unwrap().parse().unwrap();
    let headers = head.lines().skip(1).map(str::to_string).collect();
    (status, headers, body.trim().to_string())
}

/// First value of a response header, case-insensitive.
fn header_of(headers: &[String], name: &str) -> Option<String> {
    headers.iter().find_map(|l| {
        let (k, v) = l.split_once(':')?;
        k.trim()
            .eq_ignore_ascii_case(name)
            .then(|| v.trim().to_string())
    })
}

async fn signed(addr: SocketAddr) -> (u16, String) {
    let sk = test_key(1);
    let nonce = fetch_nonce(addr).await;
    let h = format!(
        "x-karga-device: {}\r\nx-karga-nonce: {}\r\nx-karga-sig: {}\r\n",
        pubkey_b64(&sk),
        nonce,
        sign_nonce(&sk, &nonce)
    );
    call(addr, "/v1/locale/stop-notice", &h).await
}

/// A signed call with extra request headers (PF1-3a: If-None-Match),
/// returning status + response headers + body.
async fn signed_full(addr: SocketAddr, extra: &str) -> (u16, Vec<String>, String) {
    let sk = test_key(1);
    let nonce = fetch_nonce(addr).await;
    let h = format!(
        "x-karga-device: {}\r\nx-karga-nonce: {}\r\nx-karga-sig: {}\r\n{extra}",
        pubkey_b64(&sk),
        nonce,
        sign_nonce(&sk, &nonce)
    );
    call_full(addr, "/v1/locale/stop-notice", &h).await
}

/// Writes a locale fixture with V's real values and serves from it.
fn write_locale(dir: &std::path::Path) -> std::path::PathBuf {
    let path = dir.join("en.yaml");
    std::fs::write(
        &path,
        "gateway:\n  stop:\n    stopped_pending:       \"⚡ Stopped. The agent hadn't started yet — you can continue this session.\"\n    stopped:               \"⚡ Stopped. You can continue this session.\"\n",
    )
    .unwrap();
    path
}

#[tokio::test]
async fn signed_device_gets_both_strings() {
    let dir = temp_dir("stop-notice-ok");
    let cfg = paired_cfg(write_locale(&dir).to_str().unwrap());
    let sc = spawn_sidecar_full(cfg).await;
    let (st, body) = signed(sc.addr).await;
    assert_eq!(st, 200, "{body}");
    assert!(
        body.contains("\"stopped\":\"⚡ Stopped. You can continue this session.\""),
        "{body}"
    );
    assert!(
        body.contains("\"stopped_pending\":\"⚡ Stopped. The agent hadn't started yet — you can continue this session.\""),
        "{body}"
    );
}

#[tokio::test]
async fn missing_locale_is_404_after_auth() {
    let sc = spawn_sidecar_full(paired_cfg("/nonexistent-locale-en.yaml")).await;
    let (st, _) = signed(sc.addr).await;
    assert_eq!(st, 404, "signed but no locale → bundled copy on the client");
    // unsigned never learns even that much
    let (st, _) = call(sc.addr, "/v1/locale/stop-notice", "").await;
    assert_eq!(st, 401);
}

#[tokio::test]
async fn locale_without_gateway_stop_is_404() {
    let dir = temp_dir("stop-notice-missing-keys");
    let path = dir.join("en.yaml");
    std::fs::write(&path, "gateway:\n  title:\n    set_to: \"x\"\n").unwrap();
    let sc = spawn_sidecar_full(paired_cfg(path.to_str().unwrap())).await;
    let (st, _) = signed(sc.addr).await;
    assert_eq!(st, 404);
}

// ── PF1-3a: ETag / If-None-Match on /v1/locale/stop-notice ─────────

#[tokio::test]
async fn stop_notice_etag_flow_is_200_match_304_stale_200() {
    let dir = temp_dir("stop-notice-etag");
    let cfg = paired_cfg(write_locale(&dir).to_str().unwrap());
    let sc = spawn_sidecar_full(cfg).await;

    // No validator → 200, both strings, strong ETag over the body bytes.
    let (st, hdrs, body) = signed_full(sc.addr, "").await;
    assert_eq!(st, 200, "{body}");
    let etag = header_of(&hdrs, "etag").expect("200 carries an ETag");
    assert_eq!(etag.len(), 34, "strong quoted 32-hex tag: {etag}");
    assert!(body.contains("\"stopped\":"), "{body}");

    // Exact echo → 304: empty body, the SAME ETag, no representation headers.
    let (st, h2, b2) = signed_full(sc.addr, &format!("If-None-Match: {etag}\r\n")).await;
    assert_eq!(st, 304);
    assert_eq!(b2, "", "304 carries no body");
    assert_eq!(
        header_of(&h2, "etag").as_deref(),
        Some(etag.as_str()),
        "304 repeats the current ETag"
    );
    assert_eq!(header_of(&h2, "content-type"), None, "no representation headers on 304");

    // Weak comparison (RFC 9110 §13.1.2): W/"tag" matches the strong tag.
    let (st, _, _) = signed_full(sc.addr, &format!("If-None-Match: W/{etag}\r\n")).await;
    assert_eq!(st, 304);

    // Stale validator → 200 with the FULL body, same current ETag.
    let (st, h4, b4) = signed_full(sc.addr, "If-None-Match: \"deadbeef\"\r\n").await;
    assert_eq!(st, 200, "{b4}");
    assert_eq!(header_of(&h4, "etag").as_deref(), Some(etag.as_str()));
    assert_eq!(b4, body, "mismatch serves the full body");
}

#[tokio::test]
async fn stop_notice_etag_rotates_when_the_locale_changes() {
    let dir = temp_dir("stop-notice-etag-rotate");
    let path = write_locale(&dir);
    let sc = spawn_sidecar_full(paired_cfg(path.to_str().unwrap())).await;
    let (_, h1, _) = signed_full(sc.addr, "").await;
    let etag1 = header_of(&h1, "etag").expect("first ETag");

    // A Hermes reword on disk: the next open must see a new validator.
    std::fs::write(
        &path,
        "gateway:\n  stop:\n    stopped_pending:       \"⚡ Stopped. The agent hadn't started yet — you can continue this session.\"\n    stopped:               \"⚡ Stopped. You can continue this session now.\"\n",
    )
    .unwrap();
    let (st, h2, b2) = signed_full(sc.addr, &format!("If-None-Match: {etag1}\r\n")).await;
    assert_eq!(st, 200, "old validator no longer matches: {b2}");
    let etag2 = header_of(&h2, "etag").expect("rotated ETag");
    assert_ne!(etag1, etag2, "different strings → different ETag");
    assert!(b2.contains("this session now."), "{b2}");

    // And the new validator 304s.
    let (st, _, _) = signed_full(sc.addr, &format!("If-None-Match: {etag2}\r\n")).await;
    assert_eq!(st, 304);
}

#[tokio::test]
async fn stop_notice_404_never_304s_or_carries_an_etag() {
    // Missing locale: 404 after auth — no representation, so even
    // If-None-Match: * must not turn it into a 304, and no ETag is served.
    let sc = spawn_sidecar_full(paired_cfg("/nonexistent-locale-en.yaml")).await;
    let (st, hdrs, _) = signed_full(sc.addr, "If-None-Match: *\r\n").await;
    assert_eq!(st, 404);
    assert_eq!(header_of(&hdrs, "etag"), None, "error responses carry no validator");
}
