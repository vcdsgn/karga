//! C1: `GET /v1/commands/menu` — Telegram's command menu, built one-shot by
//! Hermes' own `telegram_menu_commands` with the checkout's venv and served
//! to signed devices like B0/B1's routes. A broken/absent builder → 503
//! after auth (the client keeps the gateway's catalog menu); unsigned /
//! unpaired / replayed → 401. The builder's own output is covered on-box by
//! `api::tests::menu_build_runs_hermes_own_builder_on_this_box`.

use crate::common::*;
use std::net::SocketAddr;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

fn paired_cfg(hermes_root: &str) -> crate::config::Config {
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
        locale_file: std::path::PathBuf::from("/nonexistent-locale-en.yaml"),
        profile: "default".to_string(),
        bots: vec![],
        hermes_root: std::path::PathBuf::from(hermes_root),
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

async fn signed(addr: SocketAddr, path: &str) -> (u16, String) {
    let sk = test_key(1);
    let nonce = fetch_nonce(addr).await;
    let h = format!(
        "x-karga-device: {}\r\nx-karga-nonce: {}\r\nx-karga-sig: {}\r\n",
        pubkey_b64(&sk),
        nonce,
        sign_nonce(&sk, &nonce)
    );
    call(addr, path, &h).await
}

/// A signed call with extra request headers (PF1-3a: If-None-Match),
/// returning status + response headers + body.
async fn signed_full(
    addr: SocketAddr,
    path: &str,
    extra: &str,
) -> (u16, Vec<String>, String) {
    let sk = test_key(1);
    let nonce = fetch_nonce(addr).await;
    let h = format!(
        "x-karga-device: {}\r\nx-karga-nonce: {}\r\nx-karga-sig: {}\r\n{extra}",
        pubkey_b64(&sk),
        nonce,
        sign_nonce(&sk, &nonce)
    );
    call_full(addr, path, &h).await
}

#[tokio::test]
async fn broken_builder_is_503_after_auth_and_unsigned_is_401() {
    // No venv at this root: the import cannot run — the route must answer
    // 503 (never a panic, never a hang), telling the client to fall back.
    let sc = spawn_sidecar_full(paired_cfg("/nonexistent-hermes")).await;
    let (st, body) = signed(sc.addr, "/v1/commands/menu").await;
    assert_eq!(st, 503, "{body}");
    assert!(body.contains("fallback"), "{body}");
    // unsigned never learns the route exists
    let (st, _) = call(sc.addr, "/v1/commands/menu", "").await;
    assert_eq!(st, 401);
}

#[tokio::test]
async fn a_replayed_nonce_is_refused_like_the_ws_handshake() {
    let sc = spawn_sidecar_full(paired_cfg("/nonexistent-hermes")).await;
    let sk = test_key(1);
    let nonce = fetch_nonce(sc.addr).await;
    let h = format!(
        "x-karga-device: {}\r\nx-karga-nonce: {}\r\nx-karga-sig: {}\r\n",
        pubkey_b64(&sk),
        nonce,
        sign_nonce(&sk, &nonce)
    );
    let (first, _) = call(sc.addr, "/v1/commands/menu", &h).await;
    assert_eq!(first, 503); // the signed call itself works (builder absent here)
    let (replay, _) = call(sc.addr, "/v1/commands/menu", &h).await;
    assert_eq!(replay, 401, "single-use nonce: the second use is refused");
}

#[tokio::test]
async fn unknown_v1_routes_stay_404_without_spending_a_nonce() {
    let sc = spawn_sidecar_full(paired_cfg("/nonexistent-hermes")).await;
    let (st, _) = call(sc.addr, "/v1/commands/other", "").await;
    assert_eq!(st, 404);
}

// ── PF1-3a: ETag / If-None-Match on /v1/commands/menu ──────────────

/// A valid menu payload printed by the stub builder below (variant A).
const MENU_A: &str = r#"{"source":"telegram","hidden":0,"commands":[{"name":"help","description":"Show available commands"}]}"#;
/// Variant B: one description changed — a different body, same shape.
const MENU_B: &str = r#"{"source":"telegram","hidden":1,"commands":[{"name":"help","description":"Show available commands (updated)"}]}"#;

/// A hermes root whose `venv/bin/python3` is an executable stub printing
/// one fixed payload line — the builder contract only needs the LAST
/// stdout line to be valid JSON, so this gives a deterministic 200 path
/// without V's checkout.
fn stub_hermes_root(dir: &std::path::Path, name: &str, payload: &str) -> std::path::PathBuf {
    let root = dir.join(name);
    std::fs::create_dir_all(root.join("venv/bin")).expect("stub venv dir");
    let py = root.join("venv/bin/python3");
    std::fs::write(&py, format!("#!/bin/sh\nprintf '%s\\n' '{payload}'\n"))
        .expect("write stub python");
    use std::os::unix::fs::PermissionsExt;
    std::fs::set_permissions(&py, std::fs::Permissions::from_mode(0o755)).expect("chmod stub");
    root
}

#[tokio::test]
async fn menu_etag_flow_is_200_match_304_stale_200() {
    let dir = temp_dir("menu-etag");
    let root = stub_hermes_root(&dir, "hermes", MENU_A);
    let sc = spawn_sidecar_full(paired_cfg(root.to_str().unwrap())).await;

    // No validator → 200, full body (unchanged shape), strong ETag present.
    let (st, hdrs, body) = signed_full(sc.addr, "/v1/commands/menu", "").await;
    assert_eq!(st, 200, "{body}");
    let etag = header_of(&hdrs, "etag").expect("200 carries an ETag");
    assert_eq!(etag.len(), 34, "strong quoted 32-hex tag: {etag}");
    let served: serde_json::Value = serde_json::from_str(&body).expect("body is JSON");
    assert_eq!(served, serde_json::from_str::<serde_json::Value>(MENU_A).unwrap());

    // Exact echo → 304: empty body, the SAME ETag, no representation headers.
    let (st, h2, b2) = signed_full(
        sc.addr,
        "/v1/commands/menu",
        &format!("If-None-Match: {etag}\r\n"),
    )
    .await;
    assert_eq!(st, 304);
    assert_eq!(b2, "", "304 carries no body");
    assert_eq!(
        header_of(&h2, "etag").as_deref(),
        Some(etag.as_str()),
        "304 repeats the current ETag"
    );
    assert_eq!(header_of(&h2, "content-type"), None, "no representation headers on 304");

    // Weak comparison (RFC 9110 §13.1.2): W/"tag" matches the strong tag.
    let (st, _, _) = signed_full(
        sc.addr,
        "/v1/commands/menu",
        &format!("If-None-Match: W/{etag}\r\n"),
    )
    .await;
    assert_eq!(st, 304);

    // `*` matches any current representation.
    let (st, _, _) = signed_full(sc.addr, "/v1/commands/menu", "If-None-Match: *\r\n").await;
    assert_eq!(st, 304);

    // A stale validator → 200 with the FULL body and the current ETag.
    let (st, h5, b5) = signed_full(
        sc.addr,
        "/v1/commands/menu",
        "If-None-Match: \"deadbeef\"\r\n",
    )
    .await;
    assert_eq!(st, 200, "{b5}");
    assert_eq!(header_of(&h5, "etag").as_deref(), Some(etag.as_str()));
    assert_eq!(
        serde_json::from_str::<serde_json::Value>(&b5).unwrap(),
        serde_json::from_str::<serde_json::Value>(MENU_A).unwrap(),
        "mismatch serves the full body"
    );
}

#[tokio::test]
async fn menu_etag_is_content_derived_across_rebuilds_and_changes_with_content() {
    let dir = temp_dir("menu-etag-content");
    let root_a = stub_hermes_root(&dir, "hermes-a", MENU_A);
    let root_b = stub_hermes_root(&dir, "hermes-b", MENU_B);

    // Two sidecars over the same payload: the second rebuilds from scratch
    // (fresh menu cache) and must mint the SAME tag — validators survive
    // restarts because they hash the body, not a build run.
    let sc1 = spawn_sidecar_full(paired_cfg(root_a.to_str().unwrap())).await;
    let (_, h1, _) = signed_full(sc1.addr, "/v1/commands/menu", "").await;
    let sc2 = spawn_sidecar_full(paired_cfg(root_a.to_str().unwrap())).await;
    let (_, h2, _) = signed_full(sc2.addr, "/v1/commands/menu", "").await;
    assert_eq!(header_of(&h1, "etag"), header_of(&h2, "etag"), "same body → same ETag");

    // Different content → different tag (and the old one no longer 304s).
    let etag_a = header_of(&h1, "etag").unwrap();
    let sc3 = spawn_sidecar_full(paired_cfg(root_b.to_str().unwrap())).await;
    let (st, h3, b3) = signed_full(
        sc3.addr,
        "/v1/commands/menu",
        &format!("If-None-Match: {etag_a}\r\n"),
    )
    .await;
    assert_eq!(st, 200, "stale validator → full body: {b3}");
    let etag_b = header_of(&h3, "etag").unwrap();
    assert_ne!(etag_a, etag_b, "different body → different ETag");
}

#[tokio::test]
async fn menu_error_responses_never_304_or_carry_an_etag() {
    // Broken builder (no venv): 503 — a failed build has no representation
    // to validate, so even If-None-Match: * must not turn it into a 304.
    let sc = spawn_sidecar_full(paired_cfg("/nonexistent-hermes")).await;
    let (st, hdrs, body) =
        signed_full(sc.addr, "/v1/commands/menu", "If-None-Match: *\r\n").await;
    assert_eq!(st, 503, "{body}");
    assert_eq!(header_of(&hdrs, "etag"), None, "error responses carry no validator");
}
