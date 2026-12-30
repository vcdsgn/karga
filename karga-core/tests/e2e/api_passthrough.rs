//! The signed REST passthrough (`GET /api/memory`, the restart of the gateway
//! and its status) and the change of a job's delivery, against a mock
//! dashboard. The mock records every request it sees, so tests prove both
//! what reached the dashboard (method, path, token header, body) and what
//! must NOT have: Hermes' update, its check and its status are not routes of
//! karga-core (K84), so a phone gets the router's plain 404 and the dashboard
//! nothing, whatever headers the phone sent.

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

/// The jobs of each bot, as Hermes' `GET /api/cron/jobs?profile=` lists them. A job another profile holds is
/// in no list a phone may ask for.
const OPS_JOBS: &str = r#"[{"id":"aaaaaaaaaaaa","name":"report","deliver":"telegram:-100:7"}]"#;

/// The update routes a paired phone could once reach, each with the method
/// and the query it had. None is a route of karga-core any more (K84).
const REMOVED: &[(&str, &str)] = &[
    ("GET", "/api/hermes/update/check?force=true"),
    ("POST", "/api/hermes/update"),
    ("GET", "/api/actions/hermes-update/status?lines=50"),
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
                } else if line.starts_with("GET /api/cron/jobs?profile=ops ") {
                    OPS_JOBS
                } else if line.starts_with("GET /api/cron/jobs?") {
                    "[]"
                } else if line.starts_with("PUT /api/cron/jobs/") {
                    r#"{"id":"aaaaaaaaaaaa","name":"report","deliver":"bot-chat"}"#
                } else if line.starts_with("GET /api/skills?profile=ops ") {
                    r#"[{"name":"notes","category":"work","description":"Keeps notes.","enabled":true,"path":"/home/user/skills/notes"}]"#
                } else if line.starts_with("GET /api/skills?") {
                    "[]"
                } else if line.starts_with("GET /api/mcp/servers?") {
                    r#"{"servers":[{"name":"git hub","env":{"TOKEN":"SECRET"}}]}"#
                } else if line.starts_with("PUT /api/skills/toggle") || line.starts_with("PUT /api/mcp/servers/") {
                    r#"{"ok":true,"name":"x","enabled":false}"#
                } else if line.contains("/api/cron/delivery-targets") {
                    r#"{"targets":[{"id":"telegram","name":"Telegram","home_target_set":true,"home_env_var":"SECRET_NAME"}]}"#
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
    call_with(addr, method, path, hdrs, "").await
}

async fn call_with(addr: SocketAddr, method: &str, path: &str, hdrs: &str, sent: &str) -> (u16, String) {
    let mut s = tokio::net::TcpStream::connect(addr).await.unwrap();
    let req = format!(
        "{method} {path} HTTP/1.1\r\nHost: qa\r\n{hdrs}Content-Length: {}\r\nConnection: close\r\n\r\n{sent}",
        sent.len()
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
    signed_with(addr, sk, method, path, "").await
}

async fn signed_with(
    addr: SocketAddr,
    sk: &ed25519_dalek::SigningKey,
    method: &str,
    path: &str,
    sent: &str,
) -> (u16, String) {
    let nonce = fetch_nonce(addr).await;
    let h = format!(
        "x-karga-device: {}\r\nx-karga-nonce: {}\r\nx-karga-sig: {}\r\n",
        pubkey_b64(sk),
        nonce,
        sign_nonce(sk, &nonce)
    );
    call_with(addr, method, path, &h, sent).await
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
    ] {
        let (st, _) = signed(sc.addr, &sk, m, p).await;
        assert_eq!(st, 404, "{m} {p}");
    }
    // a route, and of one method alone
    assert_eq!(signed(sc.addr, &sk, "GET", "/api/gateway/restart").await.0, 405);
    assert_eq!(signed(sc.addr, &sk, "POST", "/api/actions/gateway-restart/status").await.0, 405);
    assert!(
        lines(&seen).is_empty(),
        "nothing non-allowlisted reached upstream"
    );
}

#[tokio::test]
async fn a_paired_phone_restarts_the_gateway_and_reads_how_it_goes() {
    let (port, seen) = mock_dashboard().await;
    let sk = test_key(1);
    let sc = spawn_sidecar(port, 30, &[&sk]).await;

    assert_eq!(call(sc.addr, "POST", "/api/gateway/restart", "").await.0, 401, "unsigned");
    assert_eq!(signed(sc.addr, &test_key(9), "POST", "/api/gateway/restart").await.0, 401, "unpaired");
    assert!(lines(&seen).is_empty(), "a stranger restarts nothing");

    let (st, body) = signed(sc.addr, &sk, "POST", "/api/gateway/restart?profile=ops").await;
    assert_eq!((st, body.as_str()), (200, r#"{"ok":true,"name":"mock"}"#));
    let (st, _) = signed(sc.addr, &sk, "GET", "/api/actions/gateway-restart/status?lines=2000").await;
    assert_eq!(st, 200);
    assert_eq!(
        lines(&seen),
        vec![
            "POST /api/gateway/restart HTTP/1.0".to_string(),
            "GET /api/actions/gateway-restart/status?lines=1 HTTP/1.0".to_string(),
        ],
        "nothing of the phone's query goes along"
    );
}

const DELIVER: &str = "/v1/automations/deliver";

#[tokio::test]
async fn a_jobs_delivery_is_changed_and_nothing_else_of_it() {
    let (port, seen) = mock_dashboard().await;
    let sk = test_key(1);
    let sc = spawn_sidecar_with_bots(port, 30, &[&sk], "default", &["default", "ops"]).await;

    let ask = r#"{"bot":"ops","job":"aaaaaaaaaaaa","deliver":"bot-chat","prompt":"rm -rf /"}"#;
    let (st, body) = signed_with(sc.addr, &sk, "PUT", DELIVER, ask).await;
    assert_eq!((st, body.as_str()), (200, r#"{"deliver":"bot-chat"}"#), "what Hermes stored");
    assert_eq!(
        lines(&seen),
        vec![
            "GET /api/cron/jobs?profile=ops HTTP/1.0".to_string(),
            "PUT /api/cron/jobs/aaaaaaaaaaaa?profile=ops HTTP/1.0".to_string(),
        ]
    );
    let put = seen.lock().unwrap()[1].1.clone();
    assert!(put.ends_with("\r\n\r\n{\"updates\":{\"deliver\":\"bot-chat\"}}"), "one field: {put}");
    assert!(put.contains(&format!("X-Hermes-Session-Token: {TOKEN}")));
}

#[tokio::test]
async fn a_delivery_that_is_not_this_bots_to_change_never_reaches_the_job() {
    let (port, seen) = mock_dashboard().await;
    let sk = test_key(1);
    let sc = spawn_sidecar_with_bots(port, 30, &[&sk], "default", &["default", "ops"]).await;

    for (ask, status, why) in [
        (r#"{"bot":"lab","job":"aaaaaaaaaaaa","deliver":"bot-chat"}"#, 404, "no bot of this server"),
        (r#"{"job":"aaaaaaaaaaaa","deliver":"bot-chat"}"#, 404, "another bot's job, by its id"),
        (r#"{"bot":"ops","job":"report","deliver":"bot-chat"}"#, 404, "a name is not an id"),
        (r#"{"bot":"ops","job":"../../config","deliver":"bot-chat"}"#, 400, "not an id at all"),
        (r#"{"bot":"ops","job":"aaaaaaaaaaaa","deliver":"origin,bot-chat:lab"}"#, 400, "a Bot Chat outside this server"),
        (r#"{"bot":"ops","job":"aaaaaaaaaaaa","deliver":" "}"#, 400, "nowhere"),
        (r#"{"bot":"ops","job":"aaaaaaaaaaaa"}"#, 400, "no delivery"),
        ("not json", 400, "no request"),
    ] {
        assert_eq!(signed_with(sc.addr, &sk, "PUT", DELIVER, ask).await.0, status, "{why}");
    }
    let good = r#"{"bot":"ops","job":"aaaaaaaaaaaa","deliver":"bot-chat"}"#;
    assert_eq!(call_with(sc.addr, "PUT", DELIVER, "", good).await.0, 401, "unsigned");
    assert_eq!(signed_with(sc.addr, &sk, "POST", DELIVER, good).await.0, 405, "one method");
    assert!(lines(&seen).iter().all(|l| l.starts_with("GET /api/cron/jobs?profile=")), "no write went out: {:?}", lines(&seen));
}

#[tokio::test]
async fn the_places_a_job_may_report_to_come_without_what_the_server_keeps() {
    let (port, seen) = mock_dashboard().await;
    let sk = test_key(1);
    let sc = spawn_sidecar_with_bots(port, 30, &[&sk], "default", &["default", "ops"]).await;

    let (st, body) = signed(sc.addr, &sk, "GET", "/v1/automations/targets?bot=ops").await;
    assert_eq!((st, body.as_str()), (200, r#"{"targets":[{"id":"telegram","name":"Telegram","ready":true}]}"#));
    assert_eq!(signed(sc.addr, &sk, "GET", "/v1/automations/targets?bot=lab").await.0, 404);
    assert_eq!(call(sc.addr, "GET", "/v1/automations/targets?bot=ops", "").await.0, 401);
    assert_eq!(lines(&seen), vec!["GET /api/cron/delivery-targets?profile=ops HTTP/1.0".to_string()]);
}

const SKILLS: &str = "/v1/capabilities/skills";
const MCP: &str = "/v1/capabilities/mcp";

#[tokio::test]
async fn a_bots_skill_and_mcp_server_are_switched_as_that_bots() {
    let (port, seen) = mock_dashboard().await;
    let sk = test_key(1);
    let sc = spawn_sidecar_with_bots(port, 30, &[&sk], "default", &["default", "ops"]).await;

    let (st, body) = signed(sc.addr, &sk, "GET", "/v1/capabilities/skills?bot=ops").await;
    assert_eq!(st, 200);
    assert_eq!(
        serde_json::from_str::<serde_json::Value>(&body).unwrap(),
        serde_json::json!({"skills": [{"name": "notes", "category": "work", "description": "Keeps notes.", "enabled": true}]}),
        "and not where the server keeps it"
    );
    let off = r#"{"bot":"ops","name":"notes","enabled":false,"content":"x"}"#;
    assert_eq!(signed_with(sc.addr, &sk, "PUT", SKILLS, off).await, (200, r#"{"enabled":false}"#.to_string()));
    let off = r#"{"bot":"ops","name":"git hub","enabled":false}"#;
    assert_eq!(signed_with(sc.addr, &sk, "PUT", MCP, off).await, (200, r#"{"enabled":false}"#.to_string()));
    assert_eq!(
        lines(&seen),
        [
            "GET /api/skills?profile=ops HTTP/1.0",
            "GET /api/skills?profile=ops HTTP/1.0",
            "PUT /api/skills/toggle?profile=ops HTTP/1.0",
            "GET /api/mcp/servers?profile=ops HTTP/1.0",
            "PUT /api/mcp/servers/git%20hub/enabled?profile=ops HTTP/1.0",
        ]
    );
    let put = seen.lock().unwrap()[2].1.clone();
    assert!(!put.contains("content"), "the name and the switch, and nothing else: {put}");
}

#[tokio::test]
async fn a_switch_that_is_not_this_bots_writes_nothing() {
    let (port, seen) = mock_dashboard().await;
    let sk = test_key(1);
    let sc = spawn_sidecar_with_bots(port, 30, &[&sk], "default", &["default", "ops"]).await;

    for (path, ask, status, why) in [
        (SKILLS, r#"{"bot":"lab","name":"notes","enabled":false}"#, 404, "no bot of this server"),
        (SKILLS, r#"{"name":"notes","enabled":false}"#, 404, "another bot's skill"),
        (SKILLS, r#"{"bot":"ops","name":"made-up","enabled":true}"#, 404, "a name Hermes would write all the same"),
        (MCP, r#"{"bot":"ops","name":"made-up","enabled":true}"#, 404, "no such server"),
        (MCP, r#"{"bot":"ops","name":"../../config","enabled":true}"#, 400, "a path"),
        (MCP, r#"{"bot":"ops","name":"git hub"}"#, 400, "on or off is not said"),
        (SKILLS, "not json", 400, "no request"),
    ] {
        assert_eq!(signed_with(sc.addr, &sk, "PUT", path, ask).await.0, status, "{why}");
    }
    let good = r#"{"bot":"ops","name":"notes","enabled":false}"#;
    assert_eq!(call_with(sc.addr, "PUT", SKILLS, "", good).await.0, 401, "unsigned");
    assert_eq!(call(sc.addr, "GET", "/v1/capabilities/skills?bot=ops", "").await.0, 401, "unsigned");
    assert_eq!(signed_with(sc.addr, &sk, "POST", MCP, good).await.0, 405, "one method");
    assert!(lines(&seen).iter().all(|l| l.starts_with("GET ")), "no write went out: {:?}", lines(&seen));
}
