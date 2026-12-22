//! The signed REST passthrough (`GET /api/memory` alone) against a mock
//! dashboard. The mock records every request it sees, so tests prove both
//! what reached the dashboard (method, path, token header) and what must
//! NOT have: the command center's update check, Hermes' update, the
//! restart of the gateway and the status of the two actions are not routes
//! of karga-core (K84), so a phone gets the router's plain 404 and the
//! dashboard nothing, whatever headers the phone sent.

use crate::common::*;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;

type Seen = Arc<Mutex<Vec<(String, String)>>>; // (request line, raw head)

/// The dashboard's memory status, in the shape Hermes' `GET /api/memory`
/// answers: the active provider, the providers and the built-in file sizes.
const MEMORY_BODY: &str =
    r#"{"active":"hindsight","providers":[],"builtin_files":{"memory":0,"user":0}}"#;

/// The routes a paired phone could once reach, each with the method and the
/// query it had. None is a route of karga-core any more (K84): the gateway
/// carries Telegram, and no screen asked for them.
const REMOVED: &[(&str, &str)] = &[
    ("GET", "/api/hermes/update/check?force=true"),
    ("POST", "/api/hermes/update"),
    ("POST", "/api/gateway/restart"),
    ("GET", "/api/actions/hermes-update/status?lines=50"),
    ("GET", "/api/actions/gateway-restart/status"),
];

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
                let body = if line.contains("/api/memory") {
                    MEMORY_BODY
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

/// The request lines the dashboard recorded, in order.
fn lines(seen: &Seen) -> Vec<String> {
    seen.lock().unwrap().iter().map(|(l, _)| l.clone()).collect()
}

#[tokio::test]
async fn removed_routes_are_404_and_never_reach_the_dashboard() {
    let (port, seen) = mock_dashboard().await;
    let sk = test_key(1);
    let sc = spawn_sidecar(port, 30, &[&sk]).await;

    for (m, p) in REMOVED {
        // Signed by a paired phone, with the method and the query it had.
        let (st, _) = signed(sc.addr, &sk, m, p).await;
        assert_eq!(st, 404, "signed {m} {p}");
        // Unsigned, the same: not a route, so not 401 either.
        let (st, _) = call(sc.addr, m, p, "").await;
        assert_eq!(st, 404, "unsigned {m} {p}");
    }
    let got = lines(&seen);
    assert!(
        got.is_empty(),
        "nothing of the removed routes reached the dashboard: {got:?}"
    );
}

#[tokio::test]
async fn signed_device_reads_the_memory_status_with_the_server_side_token() {
    let (port, seen) = mock_dashboard().await;
    let sk = test_key(1);
    let sc = spawn_sidecar(port, 30, &[&sk]).await;

    let (st, body) = signed(
        sc.addr,
        &sk,
        "GET",
        "/api/memory?force=true&profile=evil&lines=50",
    )
    .await;
    assert_eq!(st, 200);
    assert_eq!(body, MEMORY_BODY, "the dashboard's answer, as it came");

    // Memory is read only: no deeper path and no write verb is a route.
    for (m, p) in [
        ("PUT", "/api/memory/provider"),
        ("POST", "/api/memory/reset"),
        ("GET", "/api/memory/providers/hindsight/config"),
    ] {
        let (st, _) = signed(sc.addr, &sk, m, p).await;
        assert_eq!(st, 404, "{m} {p}");
    }

    assert_eq!(
        lines(&seen),
        vec!["GET /api/memory HTTP/1.0".to_string()],
        "the one read, and no query key forwarded"
    );
    for (_, head) in seen.lock().unwrap().iter() {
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
async fn unsigned_and_unpaired_memory_requests_never_reach_upstream() {
    let (port, seen) = mock_dashboard().await;
    let sk = test_key(1);
    let outsider = test_key(9);
    let sc = spawn_sidecar(port, 30, &[&sk]).await;

    let (st, _) = call(sc.addr, "GET", "/api/memory", "").await;
    assert_eq!(st, 401, "unsigned");
    let (st, _) = call(
        sc.addr,
        "GET",
        "/api/memory",
        "x-karga-device: a\r\nx-karga-nonce: b\r\nx-karga-sig: c\r\n",
    )
    .await;
    assert_eq!(st, 401, "garbage headers");
    let (st, _) = signed(sc.addr, &outsider, "GET", "/api/memory").await;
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
        call(sc.addr, "GET", "/api/memory", &h).await.0,
        200
    );
    assert_eq!(
        call(sc.addr, "GET", "/api/memory", &h).await.0,
        401,
        "replay"
    );

    assert_eq!(
        lines(&seen),
        vec!["GET /api/memory HTTP/1.0".to_string()],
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
        assert_eq!(st, 404, "{m} {p}");
    }
    assert!(
        lines(&seen).is_empty(),
        "nothing non-allowlisted reached upstream"
    );
}
