//! N5c: `GET /v1/locale/busy-ack` — Telegram's mid-turn acknowledgement
//! copy from the installed Hermes locale (`gateway.busy.*`), same handshake
//! and error rules as B1's stop-notice. Missing locale file/key → 404 after
//! auth (the client then uses its bundled copy); unsigned/unpaired/replayed
//! → 401. Fixture: a trimmed copy of the real `gateway.busy` block with
//! distractor sections (`tests/fixtures/busy_ack_locale.yaml`).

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

async fn signed(addr: SocketAddr) -> (u16, String) {
    let sk = test_key(1);
    let nonce = fetch_nonce(addr).await;
    let h = format!(
        "x-karga-device: {}\r\nx-karga-nonce: {}\r\nx-karga-sig: {}\r\n",
        pubkey_b64(&sk),
        nonce,
        sign_nonce(&sk, &nonce)
    );
    call(addr, "/v1/locale/busy-ack", &h).await
}

/// Serves from a trimmed copy of the real `gateway.busy` block (with
/// distractor sections), values verbatim from the installed locale.
fn write_locale(dir: &std::path::Path) -> std::path::PathBuf {
    let path = dir.join("en.yaml");
    std::fs::write(
        &path,
        include_str!("../fixtures/busy_ack_locale.yaml"),
    )
    .unwrap();
    path
}

#[tokio::test]
async fn signed_device_gets_all_eight_strings() {
    let dir = temp_dir("busy-ack-ok");
    let cfg = paired_cfg(write_locale(&dir).to_str().unwrap());
    let sc = spawn_sidecar_full(cfg).await;
    let (st, body) = signed(sc.addr).await;
    assert_eq!(st, 200, "{body}");
    for v in [
        "\"redirected_head\":\"↪ Redirected current run\"",
        "\"redirected_tail\":\". I'll adjust using your correction.\"",
        "\"steered_head\":\"⏩ Steered into current run\"",
        "\"steered_tail\":\". Your message arrives after the next tool call.\"",
        "\"queued_head\":\"⏳ Queued for the next turn\"",
        "\"queued_tail\":\". I'll respond once the current task finishes.\"",
        "\"interrupting_head\":\"⚡ Interrupting current task\"",
        "\"interrupting_tail\":\". I'll respond to your message shortly.\"",
    ] {
        assert!(body.contains(v), "missing {v} in: {body}");
    }
    // The distractor values must not leak into the payload.
    assert!(!body.contains("WRONG"), "{body}");
}

#[tokio::test]
async fn missing_locale_is_404_after_auth() {
    let sc = spawn_sidecar_full(paired_cfg("/nonexistent-locale-en.yaml")).await;
    let (st, _) = signed(sc.addr).await;
    assert_eq!(st, 404, "signed but no locale → bundled copy on the client");
    // unsigned never learns even that much
    let (st, _) = call(sc.addr, "/v1/locale/busy-ack", "").await;
    assert_eq!(st, 401);
}

#[tokio::test]
async fn locale_without_gateway_busy_is_404() {
    let dir = temp_dir("busy-ack-missing-keys");
    let path = dir.join("en.yaml");
    std::fs::write(&path, "gateway:\n  title:\n    set_to: \"x\"\n").unwrap();
    let sc = spawn_sidecar_full(paired_cfg(path.to_str().unwrap())).await;
    let (st, _) = signed(sc.addr).await;
    assert_eq!(st, 404);
}

#[tokio::test]
async fn locale_missing_one_busy_key_is_404() {
    let dir = temp_dir("busy-ack-partial");
    let path = dir.join("en.yaml");
    std::fs::write(
        &path,
        "gateway:\n  busy:\n    steered_head: \"a\"\n    steered_tail: \"b\"\n    redirected_head: \"c\"\n    redirected_tail: \"d\"\n    queued_head: \"e\"\n    queued_tail: \"f\"\n    interrupting_head: \"g\"\n",
    )
    .unwrap();
    let sc = spawn_sidecar_full(paired_cfg(path.to_str().unwrap())).await;
    let (st, _) = signed(sc.addr).await;
    assert_eq!(st, 404, "seven of eight keys → all-or-nothing 404");
}
