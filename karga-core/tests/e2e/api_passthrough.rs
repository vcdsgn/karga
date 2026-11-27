//! Desktop-parity REST passthrough (update/restart) against a mock upstream.
//! The mock records every request it sees, so tests prove both what reached
//! the dashboard (method, path, token header) and what must NOT have.

use crate::common::*;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;

type Seen = Arc<Mutex<Vec<(String, String)>>>; // (request line, raw head)

async fn mock_dashboard() -> (u16, Seen) {
    let l = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = l.local_addr().unwrap().port();
    let seen: Seen = Arc::new(Mutex::new(vec![]));
    let s2 = seen.clone();
    tokio::spawn(async move {
        loop {
            let Ok((mut c, _)) = l.accept().await else {
                return;
            };
            let seen = s2.clone();
            tokio::spawn(async move {
                let mut buf = vec![0u8; 8192];
                let n = c.read(&mut buf).await.unwrap_or(0);
                let head = String::from_utf8_lossy(&buf[..n]).to_string();
                let line = head.lines().next().unwrap_or("").to_string();
                seen.lock().unwrap().push((line.clone(), head));
                let body = if line.contains("/update/check") {
                    r#"{"behind":3,"update_available":true,"can_apply":true}"#
                } else {
                    r#"{"ok":true,"name":"mock"}"#
                };
                let resp = format!(
                    "HTTP/1.0 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{body}",
                    body.len()
                );
                let _ = c.write_all(resp.as_bytes()).await;
            });
        }
    });
    (port, seen)
}

async fn call(addr: SocketAddr, method: &str, path: &str, hdrs: &str) -> (u16, String) {
    let mut s = tokio::net::TcpStream::connect(addr).await.unwrap();
    let req = format!(
        "{method} {path} HTTP/1.1\r\nHost: qa\r\n{hdrs}Content-Length: 0\r\nConnection: close\r\n\r\n"
    );
    s.write_all(req.as_bytes()).await.unwrap();
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).await.unwrap();
    let raw = String::from_utf8_lossy(&buf).to_string();
    let status = raw.split_whitespace().nth(1).unwrap().parse().unwrap();
    let body = raw
        .split("\r\n\r\n")
        .nth(1)
        .unwrap_or("")
        .trim()
        .to_string();
    (status, body)
}

async fn signed(
    addr: SocketAddr,
    sk: &ed25519_dalek::SigningKey,
    method: &str,
    path: &str,
) -> (u16, String) {
    let nonce = fetch_nonce(addr).await;
    let h = format!(
        "x-karga-device: {}\r\nx-karga-nonce: {}\r\nx-karga-sig: {}\r\n",
        pubkey_b64(sk),
        nonce,
        sign_nonce(sk, &nonce)
    );
    call(addr, method, path, &h).await
}

#[tokio::test]
async fn signed_device_reaches_allowlisted_endpoints_with_server_side_token() {
    let (port, seen) = mock_dashboard().await;
    let sk = test_key(1);
    let sc = spawn_sidecar(port, 30, &[&sk]).await;

    let (st, body) = signed(
        sc.addr,
        &sk,
        "GET",
        "/api/hermes/update/check?force=true&profile=evil",
    )
    .await;
    assert_eq!(st, 200);
    assert!(body.contains("\"update_available\":true"), "{body}");
    let (st, _) = signed(sc.addr, &sk, "POST", "/api/hermes/update").await;
    assert_eq!(st, 200);
    let (st, _) = signed(sc.addr, &sk, "POST", "/api/gateway/restart").await;
    assert_eq!(st, 200);
    let (st, _) = signed(
        sc.addr,
        &sk,
        "GET",
        "/api/actions/hermes-update/status?lines=50",
    )
    .await;
    assert_eq!(st, 200);

    let seen = seen.lock().unwrap();
    let lines: Vec<&str> = seen.iter().map(|(l, _)| l.as_str()).collect();
    assert_eq!(
        lines[0], "GET /api/hermes/update/check?force=true HTTP/1.0",
        "unknown query keys dropped"
    );
    assert_eq!(lines[1], "POST /api/hermes/update HTTP/1.0");
    assert_eq!(lines[2], "POST /api/gateway/restart HTTP/1.0");
    assert_eq!(
        lines[3],
        "GET /api/actions/hermes-update/status?lines=50 HTTP/1.0"
    );
    for (_, head) in seen.iter() {
        assert!(
            head.contains(&format!("X-Hermes-Session-Token: {TOKEN}")),
            "token injected upstream"
        );
        assert!(
            !head.contains("x-karga-sig"),
            "device headers must not leak upstream"
        );
    }
}

#[tokio::test]
async fn unsigned_and_unpaired_requests_never_reach_upstream() {
    let (port, seen) = mock_dashboard().await;
    let sk = test_key(1);
    let outsider = test_key(9);
    let sc = spawn_sidecar(port, 30, &[&sk]).await;

    let (st, _) = call(sc.addr, "POST", "/api/gateway/restart", "").await;
    assert_eq!(st, 401, "unsigned");
    let (st, _) = call(
        sc.addr,
        "POST",
        "/api/hermes/update",
        "x-karga-device: a\r\nx-karga-nonce: b\r\nx-karga-sig: c\r\n",
    )
    .await;
    assert_eq!(st, 401, "garbage headers");
    let (st, _) = signed(sc.addr, &outsider, "POST", "/api/hermes/update").await;
    assert_eq!(st, 401, "unpaired device");

    // A nonce is single-use: replaying a valid signature fails.
    let nonce = fetch_nonce(sc.addr).await;
    let h = format!(
        "x-karga-device: {}\r\nx-karga-nonce: {}\r\nx-karga-sig: {}\r\n",
        pubkey_b64(&sk),
        nonce,
        sign_nonce(&sk, &nonce)
    );
    assert_eq!(
        call(sc.addr, "GET", "/api/hermes/update/check", &h).await.0,
        200
    );
    assert_eq!(
        call(sc.addr, "GET", "/api/hermes/update/check", &h).await.0,
        401,
        "replay"
    );

    assert_eq!(
        seen.lock().unwrap().len(),
        1,
        "only the one valid call reached upstream"
    );
}

#[tokio::test]
async fn non_allowlisted_paths_and_methods_are_rejected() {
    let (port, seen) = mock_dashboard().await;
    let sk = test_key(1);
    let sc = spawn_sidecar(port, 30, &[&sk]).await;

    for (m, p) in [
        ("GET", "/api/config"),
        ("GET", "/api/status"),
        ("GET", "/api/actions/other/status"),
        ("GET", "/api/actions/..%2fconfig/status"),
        ("DELETE", "/api/hermes/update"),
        ("GET", "/api/hermes/update"),
        ("POST", "/api/hermes/update/check"),
        ("GET", "/api/gateway/restart"),
    ] {
        let (st, _) = signed(sc.addr, &sk, m, p).await;
        assert!(st == 404 || st == 405, "{m} {p} → {st}");
    }
    assert!(
        seen.lock().unwrap().is_empty(),
        "nothing non-allowlisted reached upstream"
    );
}
