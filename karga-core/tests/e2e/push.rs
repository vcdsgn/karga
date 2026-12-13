//! N12 push-wake e2e: register/unregister routes through the real router,
//! and the sender's full §6 taxonomy against a local mock FCM/OAuth server
//! (plain HTTP loopback — the same code path as production minus TLS).
#![allow(clippy::too_many_arguments)]

use crate::common::*;
use ed25519_dalek::SigningKey;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

// ── Mock FCM/OAuth server ──────────────────────────────────────────────────

#[derive(Debug, Clone, PartialEq)]
struct Recorded {
    method: String,
    path: String,
    authorization: Option<String>,
    body: String,
}

#[derive(Clone)]
struct MockFcm {
    addr: SocketAddr,
    log: Arc<Mutex<Vec<Recorded>>>,
    /// status the send endpoint answers per call (defaults to 200).
    send_statuses: Arc<Mutex<Vec<u16>>>,
    /// how each connection ends (suite default: clean FIN) — N12.5.
    style: Arc<Mutex<ConnStyle>>,
}

/// How the mock ends each connection. The suite's default is a clean
/// FIN; the abrupt modes reproduce — at plain TCP — what Google's front
/// ends do to the rustls client at the TLS layer: a close with no
/// warning, which the client sees as a read that ERRORS instead of a
/// clean EOF (N12.5: `peer closed connection without sending TLS
/// close_notify`).
#[derive(Clone, Copy, Default, PartialEq)]
enum ConnStyle {
    #[default]
    Clean,
    /// RST right after a complete framed body — Content-Length (a) or
    /// chunked (b).
    RstAfterBody { chunked: bool },
    /// RST before the body is complete (c) — must stay a client error.
    RstMidBody,
}

impl MockFcm {
    /// Spawn the mock: `POST /token` (OAuth) + `POST /v1/projects/<pid>/messages:send`.
    async fn spawn() -> Self {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
            .await
            .expect("bind mock fcm");
        let addr = listener.local_addr().unwrap();
        let mock = Self {
            addr,
            log: Arc::new(Mutex::new(Vec::new())),
            send_statuses: Arc::new(Mutex::new(Vec::new())),
            style: Arc::new(Mutex::new(ConnStyle::Clean)),
        };
        let log = mock.log.clone();
        let statuses = mock.send_statuses.clone();
        let style = mock.style.clone();
        tokio::spawn(async move {
            loop {
                let Ok((mut s, _)) = listener.accept().await else {
                    return;
                };
                let log = log.clone();
                let statuses = statuses.clone();
                let style = style.clone();
                tokio::spawn(async move {
                    let style = *style.lock().unwrap();
                    // One request per connection (Connection: close).
                    let mut buf = Vec::new();
                    let mut chunk = [0u8; 8192];
                    loop {
                        let Ok(n) = s.read(&mut chunk).await else {
                            return;
                        };
                        if n == 0 {
                            return;
                        }
                        buf.extend_from_slice(&chunk[..n]);
                        if let Some(head_end) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                            // Wait for the full body.
                            let head = String::from_utf8_lossy(&buf[..head_end]).to_string();
                            let clen = head
                                .lines()
                                .find_map(|l| {
                                    let (k, v) = l.split_once(':')?;
                                    k.eq_ignore_ascii_case("content-length")
                                        .then(|| v.trim().parse::<usize>().ok())
                                        .flatten()
                                })
                                .unwrap_or(0);
                            if buf.len() >= head_end + 4 + clen {
                                break;
                            }
                        }
                    }
                    let head_end = buf.windows(4).position(|w| w == b"\r\n\r\n").unwrap();
                    let head = String::from_utf8_lossy(&buf[..head_end]).to_string();
                    let body = String::from_utf8_lossy(&buf[head_end + 4..]).to_string();
                    let mut lines = head.lines();
                    let req_line = lines.next().unwrap_or_default();
                    let mut parts = req_line.split_whitespace();
                    let method = parts.next().unwrap_or_default().to_string();
                    let path = parts.next().unwrap_or_default().to_string();
                    let authorization = lines.find_map(|l| {
                        let (k, v) = l.split_once(':')?;
                        k.eq_ignore_ascii_case("authorization")
                            .then(|| v.trim().to_string())
                    });
                    log.lock().unwrap().push(Recorded {
                        method: method.clone(),
                        path: path.clone(),
                        authorization: authorization.clone(),
                        body: body.clone(),
                    });
                    let (status, resp_body, extra) = if path == "/token" {
                        // OAuth: validate the JWT-bearer grant shape.
                        let v: serde_json::Value = serde_json::from_str(&body).unwrap_or_default();
                        assert_eq!(
                            v["grant_type"],
                            "urn:ietf:params:oauth:grant-type:jwt-bearer"
                        );
                        assert!(v["assertion"].as_str().unwrap_or("").split('.').count() == 3);
                        (
                            200,
                            r#"{"access_token": "mock-bearer-1", "expires_in": 3600}"#.to_string(),
                            String::new(),
                        )
                    } else if path.ends_with("/messages:send") {
                        let mut st = statuses.lock().unwrap();
                        let code = if st.is_empty() { 200 } else { st.remove(0) };
                        if code == 400 {
                            // Scripted INVALID_ARGUMENT with a Google-
                            // shaped body (the diagnostics lane).
                            (
                                400,
                                MockFcm::scripted_invalid_argument_body(),
                                String::new(),
                            )
                        } else if let Err(violations) = MockFcm::validate_v1_message(&body) {
                            // The real API 400s unknown fields; so does
                            // the mock (N12.6) — the old top-level
                            // collapse_key body fails here.
                            (
                                400,
                                MockFcm::invalid_argument_body(&violations),
                                String::new(),
                            )
                        } else {
                            let retry = if code == 429 {
                                "Retry-After: 0\r\n"
                            } else {
                                ""
                            };
                            (
                                code,
                                r#"{"name": "projects/mock/messages/1"}"#.to_string(),
                                retry.to_string(),
                            )
                        }
                    } else {
                        (404, "{}".to_string(), String::new())
                    };
                    write_response(s, style, status, &extra, &resp_body).await;
                });
            }
        });
        mock
    }

    fn set_style(&self, style: ConnStyle) {
        *self.style.lock().unwrap() = style;
    }

    /// Validate the request body against the FCM HTTP v1 `Message` field
    /// set (projects.messages#Message: name, data, notification, android,
    /// webpush, apns, fcm_options, token/topic/condition; the collapse key
    /// belongs in `android.collapse_key`). Unknown or mistyped fields are
    /// a 400 INVALID_ARGUMENT, exactly like the real API (N12.6).
    #[allow(clippy::type_complexity)]
    fn validate_v1_message(body: &str) -> Result<(), Vec<(String, String)>> {
        const MESSAGE_FIELDS: &[&str] = &[
            "name",
            "data",
            "notification",
            "android",
            "webpush",
            "apns",
            "fcm_options",
            "token",
            "topic",
            "condition",
        ];
        const ANDROID_FIELDS: &[&str] = &[
            "collapse_key",
            "priority",
            "ttl",
            "restricted_package_name",
            "data",
            "notification",
            "fcm_options",
            "direct_boot_ok",
        ];
        let v: serde_json::Value = serde_json::from_str(body).unwrap_or(serde_json::Value::Null);
        let Some(m) = v["message"].as_object() else {
            return Err(vec![("message".into(), "missing Message resource".into())]);
        };
        let mut errs: Vec<(String, String)> = Vec::new();
        for k in m.keys() {
            if !MESSAGE_FIELDS.contains(&k.as_str()) {
                errs.push((format!("message.{k}"), "Cannot find field.".into()));
            }
        }
        if let Some(a) = m.get("android").and_then(|a| a.as_object()) {
            for k in a.keys() {
                if !ANDROID_FIELDS.contains(&k.as_str()) {
                    errs.push((format!("message.android.{k}"), "Cannot find field.".into()));
                }
            }
        }
        if let Some(d) = m.get("data").and_then(|d| d.as_object()) {
            for (k, val) in d {
                if !val.is_string() {
                    errs.push((
                        format!("message.data.{k}"),
                        "Value must be a string.".into(),
                    ));
                }
            }
        }
        if m.get("token")
            .and_then(|t| t.as_str())
            .is_none_or(str::is_empty)
        {
            errs.push((
                "message.token".into(),
                "Must specify a target token.".into(),
            ));
        }
        if errs.is_empty() {
            Ok(())
        } else {
            Err(errs)
        }
    }

    /// A Google-shaped 400 INVALID_ARGUMENT error body — `error.message` +
    /// `error.status` + `error.details[].fieldViolations` (the real API's
    /// diagnostics shape, what the sidecar extracts into the journal).
    fn invalid_argument_body(violations: &[(String, String)]) -> String {
        let fvs: Vec<serde_json::Value> = violations
            .iter()
            .map(|(f, d)| serde_json::json!({"field": f, "description": d}))
            .collect();
        let summary = violations
            .iter()
            .map(|(f, _)| format!("\"{f}\""))
            .collect::<Vec<_>>()
            .join(", ");
        serde_json::json!({
            "error": {
                "code": 400,
                "message": format!("Invalid JSON payload received. Unknown name {summary}."),
                "status": "INVALID_ARGUMENT",
                "details": [{
                    "@type": "type.googleapis.com/google.rpc.BadRequest",
                    "fieldViolations": fvs,
                }],
            }
        })
        .to_string()
    }

    /// A scripted Google-shaped 400 (independent of body validation) — a
    /// payload bug the mock would otherwise accept, for the no-retry test.
    fn scripted_invalid_argument_body() -> String {
        serde_json::json!({
            "error": {
                "code": 400,
                "message": "Invalid JSON payload received. Unknown name \"collapse_key\" at 'message'.",
                "status": "INVALID_ARGUMENT",
                "details": [{
                    "@type": "type.googleapis.com/google.rpc.BadRequest",
                    "fieldViolations": [
                        {"field": "message.collapse_key", "description": "Cannot find field."},
                        {"field": "message.data.seq", "description": "Value must be a string."},
                    ],
                }],
            }
        })
        .to_string()
    }

    fn sends(&self) -> Vec<Recorded> {
        self.log
            .lock()
            .unwrap()
            .iter()
            .filter(|r| r.path.ends_with("/messages:send"))
            .cloned()
            .collect()
    }

    fn oauth_calls(&self) -> usize {
        self.log
            .lock()
            .unwrap()
            .iter()
            .filter(|r| r.path == "/token")
            .count()
    }

    fn push_next_statuses(&self, codes: &[u16]) {
        self.send_statuses.lock().unwrap().extend_from_slice(codes);
    }
}

/// Linger ZERO = abort (RST) on close. The tokio deprecation (blocking
/// the runtime on drop) only applies to NONZERO timeouts; ZERO is exactly
/// the abort we want.
fn reset_connection(s: &tokio::net::TcpStream) {
    #[allow(deprecated)]
    let _ = s.set_linger(Some(std::time::Duration::ZERO));
}

/// Write one response and end the connection per [ConnStyle]: clean FIN,
/// or an abrupt reset (SO_LINGER(0) + drop → RST — the peer's next read
/// errors with ECONNRESET, never a clean EOF). The 100 ms settle lets the
/// body reach the client's buffer before the reset lands.
async fn write_response(
    mut s: tokio::net::TcpStream,
    style: ConnStyle,
    status: u16,
    extra: &str,
    body: &str,
) {
    let head = if matches!(style, ConnStyle::RstAfterBody { chunked: true }) {
        format!(
            "HTTP/1.1 {status} x\r\nContent-Type: application/json\r\n{extra}\
             Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
        )
    } else {
        format!(
            "HTTP/1.1 {status} x\r\nContent-Type: application/json\r\n{extra}\
             Content-Length: {}\r\nConnection: close\r\n\r\n",
            body.len()
        )
    };
    let _ = s.write_all(head.as_bytes()).await;
    match style {
        ConnStyle::Clean => {
            let _ = s.write_all(body.as_bytes()).await;
            let _ = s.shutdown().await;
        }
        ConnStyle::RstAfterBody { chunked } => {
            if chunked {
                let (a, b) = body.split_at(body.len() / 2);
                for part in [a, b] {
                    let _ = s
                        .write_all(format!("{:x}\r\n{}\r\n", part.len(), part).as_bytes())
                        .await;
                }
                let _ = s.write_all(b"0\r\n\r\n").await;
            } else {
                let _ = s.write_all(body.as_bytes()).await;
            }
            tokio::time::sleep(std::time::Duration::from_millis(100)).await;
            reset_connection(&s);
        }
        ConnStyle::RstMidBody => {
            // Half the promised body, then the plug is pulled.
            let _ = s.write_all(&body.as_bytes()[..body.len() / 2]).await;
            tokio::time::sleep(std::time::Duration::from_millis(100)).await;
            reset_connection(&s);
        }
    }
}

// ── Sidecar under test with an injected push hub ───────────────────────────

struct PushSidecar {
    addr: SocketAddr,
    hub: crate::fcm::PushHub,
    metrics: Arc<crate::metrics::Metrics>,
    state_path: std::path::PathBuf,
    _shutdown: Arc<tokio::sync::watch::Sender<bool>>,
}

fn push_cfg(
    upstream_port: u16,
    dir: &std::path::Path,
    enabled: bool,
    dry_run: bool,
    sa_file: Option<&std::path::Path>,
) -> crate::config::Config {
    let mut push = crate::config::PushConfig {
        enabled,
        dry_run,
        state_file: dir.join("push-state.json"),
        ..Default::default()
    };
    if let Some(sa) = sa_file {
        push.service_account_file = sa.to_path_buf();
        push.project_id = "mock-proj".to_string();
    }
    crate::config::Config {
        bind: "127.0.0.1:0".to_string(),
        upstream: format!("ws://127.0.0.1:{upstream_port}/api/ws"),
        dashboard_token: TOKEN.to_string(),
        devices: Vec::new(),
        idle_timeout_secs: 300,
        dictation: None,
        locale_file: "/nonexistent-locale-en.yaml".into(),
        profile: "default".to_string(),
        bots: vec![],
        hermes_root: "/nonexistent-hermes".into(),
        media: Default::default(),
        push,
        notifications: Default::default(),
    }
}

async fn spawn_push_sidecar(
    upstream_port: u16,
    mock: &MockFcm,
    enabled: bool,
    dry_run: bool,
    sa_file: Option<&std::path::Path>,
    keys: &[&SigningKey],
) -> PushSidecar {
    spawn_push_sidecar_tweaked(upstream_port, mock, enabled, dry_run, sa_file, keys, |_| {}).await
}

/// Same, after `tweak` edits the config (the notification-mode tests set
/// their `[notifications]` table and client cache through it).
#[allow(clippy::too_many_arguments)]
async fn spawn_push_sidecar_tweaked(
    upstream_port: u16,
    mock: &MockFcm,
    enabled: bool,
    dry_run: bool,
    sa_file: Option<&std::path::Path>,
    keys: &[&SigningKey],
    tweak: impl FnOnce(&mut crate::config::Config),
) -> PushSidecar {
    let dir = temp_dir(&format!("push-sc-{upstream_port}"));
    let mut cfg = push_cfg(upstream_port, &dir, enabled, dry_run, sa_file);
    tweak(&mut cfg);
    let devices: Vec<crate::config::DeviceEntry> = keys
        .iter()
        .enumerate()
        .map(|(i, sk)| crate::config::DeviceEntry::Named {
            name: format!("dev{i}"),
            key: pubkey_b64(sk),
        })
        .collect();
    cfg.devices = devices;
    let parsed = cfg.device_keys().expect("keys parse");
    let metrics = Arc::new(crate::metrics::Metrics::default());
    let hub = crate::fcm::PushHub::with_endpoints(
        &cfg.push,
        metrics.clone(),
        &format!("http://{}/v1/projects/{{}}/messages:send", mock.addr),
        &format!("http://{}/token", mock.addr),
    )
    .expect("hub");
    let state_path = cfg.push.state_file.clone();
    let (tx, _rx) = tokio::sync::watch::channel(false);
    let shutdown = Arc::new(tx);
    let bots = crate::bots::Roster::new(&cfg.profile, &cfg.bots);
    let app = crate::proxy::router_with_push(
        cfg,
        crate::config::DeviceStore::new(parsed),
        shutdown.clone(),
        crate::pairing::PairingSessions::new(dir.join("pairing.json")),
        dir.join("cfg.toml"),
        hub.clone(),
        crate::proxy::LiveDevices::default(),
        metrics.clone(),
        crate::wire::Shared::load(&dir, bots.clone()),
        bots,
    );
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind sidecar");
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(
            listener,
            app.into_make_service_with_connect_info::<SocketAddr>(),
        )
        .await
        .expect("server");
    });
    PushSidecar {
        addr,
        hub,
        metrics,
        state_path,
        _shutdown: shutdown,
    }
}

/// Signed POST with arbitrary headers (the /v1/push/* handshake).
async fn signed_post(
    addr: SocketAddr,
    path: &str,
    sk: &SigningKey,
    body: &str,
    nonce: String,
) -> HttpResp {
    let mut s = tokio::net::TcpStream::connect(addr).await.expect("tcp");
    let req = format!(
        "POST {path} HTTP/1.1\r\nHost: qa\r\nx-karga-device: {}\r\nx-karga-nonce: {nonce}\r\n\
         x-karga-sig: {}\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\
         Connection: close\r\n\r\n{body}",
        pubkey_b64(sk),
        sign_nonce(sk, &nonce),
        body.len()
    );
    s.write_all(req.as_bytes()).await.expect("write");
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).await.expect("read");
    let raw = String::from_utf8_lossy(&buf).to_string();
    let head_end = raw.find("\r\n\r\n").expect("terminator");
    HttpResp {
        status: raw
            .split_whitespace()
            .nth(1)
            .and_then(|x| x.parse().ok())
            .expect("status"),
        body: raw[head_end + 4..].trim().to_string(),
    }
}

async fn push_nonce(addr: SocketAddr) -> String {
    let resp = http_get(addr, "/challenge?for=push").await;
    assert_eq!(resp.status, 200, "push challenge, body={}", resp.body);
    serde_json::from_str::<serde_json::Value>(&resp.body).unwrap()["nonce"]
        .as_str()
        .unwrap()
        .to_string()
}

/// A nonce from the chat handshake's own pool (`/challenge`, no `?for=`):
/// the notification routes draw from it, like `/v1/stt/config`.
async fn plain_nonce(addr: SocketAddr) -> String {
    let resp = http_get(addr, "/challenge").await;
    assert_eq!(resp.status, 200, "challenge, body={}", resp.body);
    serde_json::from_str::<serde_json::Value>(&resp.body).unwrap()["nonce"]
        .as_str()
        .unwrap()
        .to_string()
}

async fn signed_get(addr: SocketAddr, path: &str, sk: &SigningKey, nonce: String) -> HttpResp {
    let mut s = tokio::net::TcpStream::connect(addr).await.expect("tcp");
    let req = format!(
        "GET {path} HTTP/1.1\r\nHost: qa\r\nx-karga-device: {}\r\nx-karga-nonce: {nonce}\r\n\
         x-karga-sig: {}\r\nConnection: close\r\n\r\n",
        pubkey_b64(sk),
        sign_nonce(sk, &nonce)
    );
    s.write_all(req.as_bytes()).await.expect("write");
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).await.expect("read");
    let raw = String::from_utf8_lossy(&buf).to_string();
    let head_end = raw.find("\r\n\r\n").expect("terminator");
    HttpResp {
        status: raw
            .split_whitespace()
            .nth(1)
            .and_then(|x| x.parse().ok())
            .expect("status"),
        body: raw[head_end + 4..].trim().to_string(),
    }
}

async fn register_token(addr: SocketAddr, sk: &SigningKey, token: &str) -> HttpResp {
    let nonce = push_nonce(addr).await;
    signed_post(
        addr,
        "/v1/push/register",
        sk,
        &serde_json::json!({"token": token, "platform": "android"}).to_string(),
        nonce,
    )
    .await
}

pub fn fcm_token(seed: &str) -> String {
    // Contract §2.2 shape: 140..4096 of [A-Za-z0-9:_-].
    let mut t = seed.replace('-', "_").replace('.', "_");
    while t.len() < 140 {
        t.push_str("_pad");
    }
    t
}

pub fn fp_of(sk: &SigningKey) -> String {
    use base64::Engine;
    crate::metrics::fingerprint(
        &base64::engine::general_purpose::STANDARD
            .decode(pubkey_b64(sk))
            .unwrap(),
    )
}

async fn write_sa(dir: &std::path::Path) -> std::path::PathBuf {
    let path = dir.join("sa.json");
    // Same fixture key the unit tests use (committed, never a real secret).
    let sa = serde_json::json!({
        "type": "service_account",
        "project_id": "mock-proj",
        "private_key_id": "test",
        "private_key": include_str!("../fixtures/fcm_test_key.pem"),
        "client_email": "test@mock-proj.iam.gserviceaccount.com",
        "client_id": "1",
    })
    .to_string();
    std::fs::write(&path, sa).expect("write sa");
    path
}

// ── Tests: routes ──────────────────────────────────────────────────────────

#[tokio::test]
async fn register_roundtrip_via_push_pool() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    let sk = test_key(1);
    let sc = spawn_push_sidecar(up.addr.port(), &mock, true, true, None, &[&sk]).await;
    let token = fcm_token("e1-sometoken");
    let resp = register_token(sc.addr, &sk, &token).await;
    assert_eq!(resp.status, 200, "{}", resp.body);
    let v: serde_json::Value = serde_json::from_str(&resp.body).unwrap();
    assert_eq!(v["ok"], true);
    assert_eq!(v["fingerprint"], fp_of(&sk));
    assert_eq!(
        v["project"],
        serde_json::Value::Null,
        "no project in dry_run-less config"
    );

    // State file: mode 0600, keyed by fingerprint (contract §2.4).
    use std::os::unix::fs::PermissionsExt;
    let mode = std::fs::metadata(&sc.state_path)
        .unwrap()
        .permissions()
        .mode();
    assert_eq!(mode & 0o777, 0o600);
    let raw = std::fs::read_to_string(&sc.state_path).unwrap();
    let state: serde_json::Value = serde_json::from_str(&raw).unwrap();
    let dev = &state["devices"][fp_of(&sk)];
    assert_eq!(dev["token"], token);

    // Counter surfaced on /health.
    let health = http_get(sc.addr, "/health").await;
    let h: serde_json::Value = serde_json::from_str(&health.body).unwrap();
    assert_eq!(h["metrics"]["push_registers"], 1);
}

#[tokio::test]
async fn pools_never_cross() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    let sk = test_key(2);
    let sc = spawn_push_sidecar(up.addr.port(), &mock, true, true, None, &[&sk]).await;

    // A chat-pool nonce is unknown to the push route → 401.
    let chat_nonce = fetch_nonce(sc.addr).await;
    let resp = signed_post(
        sc.addr,
        "/v1/push/register",
        &sk,
        &serde_json::json!({"token": fcm_token("x")}).to_string(),
        chat_nonce,
    )
    .await;
    assert_eq!(resp.status, 401);

    // And a push-pool nonce cannot open /ws (unknown to the chat pool).
    let push_nonce_value = push_nonce(sc.addr).await;
    let err = connect_ws_raw(
        sc.addr,
        &pubkey_b64(&sk),
        &push_nonce_value,
        &sign_nonce(&sk, &push_nonce_value),
    )
    .await
    .err()
    .map(|e| rejection_status(&e).as_u16());
    assert_eq!(err, Some(401), "push nonce must not authenticate /ws");
}

#[tokio::test]
async fn register_503_when_disabled_and_400_on_bad_token() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    let sk = test_key(3);
    let sc = spawn_push_sidecar(up.addr.port(), &mock, false, true, None, &[&sk]).await;
    let resp = register_token(sc.addr, &sk, &fcm_token("t")).await;
    assert_eq!(resp.status, 503);

    // Enabled: charset/length gate (contract §2.2). The per-device bucket
    // allows 2 registers/min, so each bad token comes from its own device.
    let up2 = FakeUpstream::bind().await;
    up2.spawn_echo();
    let sk_b = test_key(13);
    let sk_c = test_key(14);
    let sc2 = spawn_push_sidecar(
        up2.addr.port(),
        &mock,
        true,
        true,
        None,
        &[&sk, &sk_b, &sk_c],
    )
    .await;
    let bads = [
        ("short".to_string(), &sk),
        ("a".repeat(139), &sk_b),
        (format!("{}!", "b".repeat(150)), &sk_c),
    ];
    for (bad, key) in bads {
        let resp = register_token(sc2.addr, key, &bad).await;
        assert_eq!(resp.status, 400, "token {bad:?}");
    }
}

#[tokio::test]
async fn unregister_is_idempotent_and_scoped() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    let sk = test_key(4);
    let sc = spawn_push_sidecar(up.addr.port(), &mock, true, true, None, &[&sk]).await;
    let token = fcm_token("unreg");
    assert_eq!(register_token(sc.addr, &sk, &token).await.status, 200);

    // Wrong token: kept. Right token: deleted. Second call: still 200.
    let n = push_nonce(sc.addr).await;
    let resp = signed_post(
        sc.addr,
        "/v1/push/unregister",
        &sk,
        &serde_json::json!({"token": "not-the-one-but-long-enough-padding-padding"}).to_string(),
        n,
    )
    .await;
    assert_eq!(resp.status, 200);
    let state: serde_json::Value =
        serde_json::from_str(&std::fs::read_to_string(&sc.state_path).unwrap()).unwrap();
    assert!(
        state["devices"][fp_of(&sk)].is_object(),
        "mismatch keeps the entry"
    );

    let n = push_nonce(sc.addr).await;
    let resp = signed_post(
        sc.addr,
        "/v1/push/unregister",
        &sk,
        &serde_json::json!({"token": token}).to_string(),
        n,
    )
    .await;
    assert_eq!(resp.status, 200);
    let n = push_nonce(sc.addr).await;
    let resp = signed_post(sc.addr, "/v1/push/unregister", &sk, "", n).await;
    assert_eq!(resp.status, 200, "idempotent");
    let state: serde_json::Value =
        serde_json::from_str(&std::fs::read_to_string(&sc.state_path).unwrap()).unwrap();
    assert!(state["devices"].as_object().unwrap().is_empty());
}

// ── Tests: sender vs mock FCM/OAuth (§6 taxonomy) ──────────────────────────

#[tokio::test]
async fn send_happy_path_payload_shape_and_bearer() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    let sk = test_key(5);
    let dir = temp_dir("send-ok");
    let sa = write_sa(&dir).await;
    let sc = spawn_push_sidecar(up.addr.port(), &mock, true, false, Some(&sa), &[&sk]).await;
    let token = fcm_token("send-ok");
    assert_eq!(register_token(sc.addr, &sk, &token).await.status, 200);

    sc.hub.push_now(&fp_of(&sk), "complete").await;
    assert_eq!(sc.metrics.snapshot().push_sent, 1);
    assert_eq!(mock.oauth_calls(), 1, "one OAuth exchange");
    let sends = mock.sends();
    assert_eq!(sends.len(), 1);
    assert_eq!(sends[0].path, "/v1/projects/mock-proj/messages:send");
    assert_eq!(
        sends[0].authorization.as_deref(),
        Some("Bearer mock-bearer-1")
    );
    // Contract §4, exactly: content-free doorbell.
    let body: serde_json::Value = serde_json::from_str(&sends[0].body).unwrap();
    let m = &body["message"];
    assert_eq!(m["token"], token);
    assert_eq!(m["android"]["collapse_key"], "vxl");
    assert_eq!(m["android"]["priority"], "HIGH");
    assert_eq!(m["data"]["v"], "1");
    assert!(m.get("collapse_key").is_none(), "no top-level collapse_key");
    assert!(m.get("notification").is_none());
}

#[tokio::test]
async fn send_404_unregisters_the_token() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    mock.push_next_statuses(&[404]);
    let sk = test_key(6);
    let dir = temp_dir("send-404");
    let sa = write_sa(&dir).await;
    let sc = spawn_push_sidecar(up.addr.port(), &mock, true, false, Some(&sa), &[&sk]).await;
    let token = fcm_token("send-404");
    assert_eq!(register_token(sc.addr, &sk, &token).await.status, 200);

    sc.hub.push_now(&fp_of(&sk), "sweep").await;
    assert_eq!(sc.metrics.snapshot().push_unregistered, 1);
    let state: serde_json::Value =
        serde_json::from_str(&std::fs::read_to_string(&sc.state_path).unwrap()).unwrap();
    assert!(
        state["devices"].as_object().unwrap().is_empty(),
        "token deleted"
    );
    // A later push has nobody to send to — no OAuth call, no send.
    sc.hub.push_now(&fp_of(&sk), "sweep").await;
    assert_eq!(mock.oauth_calls(), 1);
    assert_eq!(mock.sends().len(), 1);
}

#[tokio::test]
async fn send_401_refreshes_once_then_succeeds() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    mock.push_next_statuses(&[401, 200]);
    let sk = test_key(7);
    let dir = temp_dir("send-401");
    let sa = write_sa(&dir).await;
    let sc = spawn_push_sidecar(up.addr.port(), &mock, true, false, Some(&sa), &[&sk]).await;
    let token = fcm_token("send-401");
    assert_eq!(register_token(sc.addr, &sk, &token).await.status, 200);

    sc.hub.push_now(&fp_of(&sk), "approval").await;
    let s = sc.metrics.snapshot();
    assert_eq!(s.push_sent, 1, "second attempt lands");
    assert_eq!(s.push_auth_refresh, 1, "exactly one refresh");
    assert_eq!(mock.oauth_calls(), 2, "token re-minted after the 401");
    assert_eq!(mock.sends().len(), 2);
}

#[tokio::test]
async fn send_double_401_gives_up_and_400_never_retries() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    mock.push_next_statuses(&[401, 401]);
    let sk = test_key(8);
    let dir = temp_dir("send-401x2");
    let sa = write_sa(&dir).await;
    let sc = spawn_push_sidecar(up.addr.port(), &mock, true, false, Some(&sa), &[&sk]).await;
    let token = fcm_token("send-401x2");
    assert_eq!(register_token(sc.addr, &sk, &token).await.status, 200);
    sc.hub.push_now(&fp_of(&sk), "complete").await;
    assert_eq!(sc.metrics.snapshot().push_failed_auth, 1);
    assert_eq!(mock.sends().len(), 2, "one retry only");
    // Token kept (only UNREGISTERED deletes).
    let state: serde_json::Value =
        serde_json::from_str(&std::fs::read_to_string(&sc.state_path).unwrap()).unwrap();
    assert!(state["devices"][fp_of(&sk)].is_object());

    // 400 = payload bug: never auto-retried (contract §6).
    let up2 = FakeUpstream::bind().await;
    up2.spawn_echo();
    let mock2 = MockFcm::spawn().await;
    mock2.push_next_statuses(&[400]);
    let sk2 = test_key(9);
    let dir2 = temp_dir("send-400");
    let sa2 = write_sa(&dir2).await;
    let sc2 = spawn_push_sidecar(up2.addr.port(), &mock2, true, false, Some(&sa2), &[&sk2]).await;
    let token2 = fcm_token("send-400");
    // Same device fingerprint across sidecars? No — different key, different fp.
    assert_eq!(register_token(sc2.addr, &sk2, &token2).await.status, 200);
    sc2.hub.push_now(&fp_of(&sk2), "complete").await;
    assert_eq!(sc2.metrics.snapshot().push_failed_payload, 1);
    assert_eq!(mock2.sends().len(), 1, "400 → no retry");
}

#[tokio::test]
async fn send_429_retries_with_retry_after_then_lands() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    mock.push_next_statuses(&[429, 200]);
    let sk = test_key(10);
    let dir = temp_dir("send-429");
    let sa = write_sa(&dir).await;
    let sc = spawn_push_sidecar(up.addr.port(), &mock, true, false, Some(&sa), &[&sk]).await;
    let token = fcm_token("send-429");
    assert_eq!(register_token(sc.addr, &sk, &token).await.status, 200);

    // Retry-After: 0 keeps this fast; the default backoff is 1 s.
    sc.hub.push_now(&fp_of(&sk), "complete").await;
    assert_eq!(sc.metrics.snapshot().push_sent, 1);
    assert_eq!(mock.sends().len(), 2, "one retry honoured");
}

#[tokio::test]
async fn dry_run_journals_without_posting() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    let sk = test_key(11);
    let sc = spawn_push_sidecar(up.addr.port(), &mock, true, true, None, &[&sk]).await;
    let token = fcm_token("dry");
    assert_eq!(register_token(sc.addr, &sk, &token).await.status, 200);

    sc.hub.push_now(&fp_of(&sk), "complete").await;
    assert_eq!(sc.metrics.snapshot().push_sent, 1, "dry-run counts as sent");
    assert_eq!(mock.sends().len(), 0, "no FCM POST in dry_run");
    assert_eq!(mock.oauth_calls(), 0, "no OAuth either");

    // Min-interval gate still applies (journal-only skip, no counter).
    sc.hub.push_now(&fp_of(&sk), "approval").await;
    assert_eq!(
        sc.metrics.snapshot().push_sent,
        1,
        "second push within 30 s is skipped"
    );
}

/// N12.5 (a): the server resets the connection right after a COMPLETE
/// Content-Length body — at plain TCP that reset is the analog of Google
/// closing without TLS close_notify (a read that errors instead of a
/// clean EOF). Reading by framing, the OAuth exchange AND the FCM send
/// (same client) must both succeed; the read-to-EOF client died on the
/// reset after the body.
#[tokio::test]
async fn send_survives_reset_after_content_length_body() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    mock.set_style(ConnStyle::RstAfterBody { chunked: false });
    let sk = test_key(30);
    let dir = temp_dir("send-rst-clen");
    let sa = write_sa(&dir).await;
    let sc = spawn_push_sidecar(up.addr.port(), &mock, true, false, Some(&sa), &[&sk]).await;
    let token = fcm_token("rst-clen");
    assert_eq!(register_token(sc.addr, &sk, &token).await.status, 200);

    sc.hub.push_now(&fp_of(&sk), "sweep").await;
    assert_eq!(sc.metrics.snapshot().push_sent, 1, "push landed");
    assert_eq!(mock.oauth_calls(), 1, "oauth POST survived the reset");
    assert_eq!(mock.sends().len(), 1, "FCM send POST survived the reset");
}

/// N12.5 (b): the same abrupt reset after a complete CHUNKED body.
#[tokio::test]
async fn send_survives_reset_after_chunked_body() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    mock.set_style(ConnStyle::RstAfterBody { chunked: true });
    let sk = test_key(31);
    let dir = temp_dir("send-rst-chunked");
    let sa = write_sa(&dir).await;
    let sc = spawn_push_sidecar(up.addr.port(), &mock, true, false, Some(&sa), &[&sk]).await;
    let token = fcm_token("rst-chunked");
    assert_eq!(register_token(sc.addr, &sk, &token).await.status, 200);

    sc.hub.push_now(&fp_of(&sk), "sweep").await;
    assert_eq!(sc.metrics.snapshot().push_sent, 1, "push landed");
    assert_eq!(mock.oauth_calls(), 1, "oauth POST survived the reset");
    assert_eq!(mock.sends().len(), 1, "FCM send POST survived the reset");
}

/// N12.6: a 400 INVALID_ARGUMENT (Google-shaped body) is a payload bug —
/// ONE attempt, never auto-retried, counted push_failed_payload; the
/// error body's message + fieldViolations are extracted for the journal
/// (shape unit-tested in fcm.rs).
#[tokio::test]
async fn send_400_invalid_argument_never_retries() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    mock.push_next_statuses(&[400]);
    let sk = test_key(33);
    let dir = temp_dir("send-400");
    let sa = write_sa(&dir).await;
    let sc = spawn_push_sidecar(up.addr.port(), &mock, true, false, Some(&sa), &[&sk]).await;
    let token = fcm_token("send-400");
    assert_eq!(register_token(sc.addr, &sk, &token).await.status, 200);

    sc.hub.push_now(&fp_of(&sk), "sweep").await;
    assert_eq!(sc.metrics.snapshot().push_sent, 0);
    assert_eq!(sc.metrics.snapshot().push_failed_payload, 1);
    assert_eq!(mock.oauth_calls(), 1);
    assert_eq!(
        mock.sends().len(),
        1,
        "one attempt — no retry on INVALID_ARGUMENT"
    );
}

/// N12.5 (c): the server resets MID-body — the body never completes, and
/// that must STAY an error: the OAuth exchange fails, nothing is sent.
#[tokio::test]
async fn send_fails_when_reset_mid_body() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    mock.set_style(ConnStyle::RstMidBody);
    let sk = test_key(32);
    let dir = temp_dir("send-rst-mid");
    let sa = write_sa(&dir).await;
    let sc = spawn_push_sidecar(up.addr.port(), &mock, true, false, Some(&sa), &[&sk]).await;
    let token = fcm_token("rst-mid");
    assert_eq!(register_token(sc.addr, &sk, &token).await.status, 200);

    sc.hub.push_now(&fp_of(&sk), "sweep").await;
    assert_eq!(
        sc.metrics.snapshot().push_sent,
        0,
        "an incomplete body never lands"
    );
    assert_eq!(sc.metrics.snapshot().push_failed_upstream, 1);
    assert_eq!(
        mock.oauth_calls(),
        1,
        "the /token request was made (then cut)"
    );
    assert!(mock.sends().is_empty(), "no FCM send without a token");
}

// ── Tests: the notification mode routes (K44) ─────────────────────────────

async fn notifications(sc: &PushSidecar, sk: &SigningKey) -> serde_json::Value {
    let nonce = plain_nonce(sc.addr).await;
    let resp = signed_get(sc.addr, "/v1/notifications", sk, nonce).await;
    assert_eq!(resp.status, 200, "GET /v1/notifications: {}", resp.body);
    serde_json::from_str(&resp.body).unwrap()
}

async fn send_test(sc: &PushSidecar, sk: &SigningKey) -> HttpResp {
    let nonce = plain_nonce(sc.addr).await;
    signed_post(sc.addr, "/v1/notifications/test", sk, "", nonce).await
}

#[tokio::test]
async fn notifications_are_off_until_the_server_says_otherwise() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    let sk = test_key(31);
    let sc = spawn_push_sidecar(up.addr.port(), &mock, false, true, None, &[&sk]).await;

    let v = notifications(&sc, &sk).await;
    assert_eq!(
        v,
        serde_json::json!({"mode": "off", "interval_minutes": 15, "instant": null})
    );
    let t = send_test(&sc, &sk).await;
    assert_eq!(t.status, 409, "{}", t.body);
    assert_eq!(
        serde_json::from_str::<serde_json::Value>(&t.body).unwrap()["error"],
        "off"
    );
    assert!(mock.sends().is_empty(), "nothing is sent for an Off server");
}

#[tokio::test]
async fn notifications_need_a_signed_paired_device() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    let sk = test_key(32);
    let stranger = test_key(33);
    let sc = spawn_push_sidecar(up.addr.port(), &mock, false, true, None, &[&sk]).await;
    let nonce = plain_nonce(sc.addr).await;
    let resp = signed_get(sc.addr, "/v1/notifications", &stranger, nonce).await;
    assert_eq!(resp.status, 401);
    let nonce = plain_nonce(sc.addr).await;
    let resp = signed_post(sc.addr, "/v1/notifications/test", &stranger, "", nonce).await;
    assert_eq!(resp.status, 401);
}

#[tokio::test]
async fn an_instant_server_reports_itself_and_sends_one_marked_test_wake() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    let sk = test_key(34);
    let dir = temp_dir("notify-instant");
    let sa = write_sa(&dir).await;
    let sc = spawn_push_sidecar(up.addr.port(), &mock, true, false, Some(&sa), &[&sk]).await;

    // Before registration: the mode and the key are known, the phone is not.
    let v = notifications(&sc, &sk).await;
    assert_eq!(
        v["mode"], "instant",
        "an enabled push pipeline predates the [notifications] table"
    );
    assert_eq!(v["instant"]["status"], "unverified", "a key file never checked");
    assert_eq!(v["instant"]["registered"], false);
    assert!(v["instant"]["firebase"].is_null(), "no client settings before a check");
    let t = send_test(&sc, &sk).await;
    assert_eq!(t.status, 409, "{}", t.body);
    assert_eq!(
        serde_json::from_str::<serde_json::Value>(&t.body).unwrap()["error"],
        "not_registered"
    );
    assert!(mock.sends().is_empty());

    let token = fcm_token("notify-instant");
    assert_eq!(register_token(sc.addr, &sk, &token).await.status, 200);
    assert_eq!(notifications(&sc, &sk).await["instant"]["registered"], true);

    let t = send_test(&sc, &sk).await;
    assert_eq!(t.status, 200, "{}", t.body);
    assert_eq!(
        serde_json::from_str::<serde_json::Value>(&t.body).unwrap(),
        serde_json::json!({"accepted": true, "project": "mock-proj"})
    );
    let sends = mock.sends();
    assert_eq!(sends.len(), 1, "exactly one wake, to the asking phone");
    let m = &serde_json::from_str::<serde_json::Value>(&sends[0].body).unwrap()["message"];
    assert_eq!(m["token"], token);
    assert_eq!(m["data"]["test"], "1", "the wake is marked as the test");
    assert!(m.get("notification").is_none(), "still content-free");
}

#[tokio::test]
async fn a_checked_key_shows_ready_with_public_settings_only() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    let sk = test_key(35);
    let dir = temp_dir("notify-ready");
    let sa = write_sa(&dir).await;
    let client_file = dir.join("firebase-client.json");
    let sc = spawn_push_sidecar_tweaked(
        up.addr.port(),
        &mock,
        true,
        false,
        Some(&sa),
        &[&sk],
        |cfg| cfg.push.client_file = client_file.clone(),
    )
    .await;
    assert_eq!(
        notifications(&sc, &sk).await["instant"]["status"],
        "unverified"
    );
    crate::notifications::save_client(
        &client_file,
        &crate::notifications::FirebaseClient {
            project_id: "mock-proj".into(),
            sender_id: "42".into(),
            application_id: "1:42:android:abc".into(),
            api_key: "AIza-public".into(),
            verified_at: 1,
            status: crate::notifications::CacheStatus::Verified,
        },
    )
    .unwrap();
    let v = notifications(&sc, &sk).await;
    assert_eq!(v["instant"]["status"], "ready");
    assert_eq!(v["instant"]["firebase"]["sender_id"], "42");
    assert_eq!(v["instant"]["firebase"]["api_key"], "AIza-public");
    assert!(!v.to_string().contains("private_key"));
}

#[tokio::test]
async fn a_time_based_server_reports_its_interval_and_sends_no_test_wake() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let mock = MockFcm::spawn().await;
    let sk = test_key(36);
    let sc = spawn_push_sidecar_tweaked(
        up.addr.port(),
        &mock,
        false,
        true,
        None,
        &[&sk],
        |cfg| {
            cfg.notifications = crate::config::NotificationsConfig {
                mode: Some(crate::config::NotificationMode::Time),
                interval_minutes: 30,
            };
        },
    )
    .await;
    let v = notifications(&sc, &sk).await;
    assert_eq!(v["mode"], "time");
    assert_eq!(v["interval_minutes"], 30, "the configured interval, not a default");
    assert!(v["instant"].is_null());
    let t = send_test(&sc, &sk).await;
    assert_eq!(t.status, 409, "{}", t.body);
    assert_eq!(
        serde_json::from_str::<serde_json::Value>(&t.body).unwrap()["error"],
        "off"
    );
    assert!(mock.sends().is_empty());
}

// ── Live: one real test wake to a phone, through a DISPOSABLE bridge ──────
//
// Ignored by default. `live_bridge_arm` prepares a disposable bridge's config
// for Instant with a real key (read by path only): the mode, the push
// pipeline with its own state and cache files inside the bridge directory
// (never production's), and a second, QA-only device. Restart that bridge
// with the new build and start the app on the phone so it registers; then
// `live_bridge_test` holds the phone's token as the QA device and sends the
// test wake. Nothing here touches a production server, and nothing prints a
// key or a token.
//
// ```text
// KARGA_LIVE_KEY_FILE=/path/key.json KARGA_LIVE_BRIDGE_DIR=/tmp/karga-… \
//   cargo test --test e2e -- --ignored live_bridge_arm --nocapture
// KARGA_LIVE_BRIDGE_DIR=/tmp/karga-… KARGA_LIVE_BRIDGE_ADDR=127.0.0.1:18904 \
//   cargo test --test e2e -- --ignored live_bridge_test --nocapture
// ```

/// The QA-only second device: a FIXED key, so the arming run and the
/// sending run always hold the same one (`test_key` caches a random key
/// per process and is not deterministic across runs).
fn live_qa_key() -> SigningKey {
    SigningKey::from_bytes(&[0x4b; 32])
}

#[tokio::test]
#[ignore]
async fn live_bridge_arm() {
    let key_file = std::env::var("KARGA_LIVE_KEY_FILE").expect("set KARGA_LIVE_KEY_FILE");
    let dir = std::path::PathBuf::from(std::env::var("KARGA_LIVE_BRIDGE_DIR").expect("set KARGA_LIVE_BRIDGE_DIR"));
    let config = dir.join("karga.toml");
    assert!(config.is_file(), "no bridge config at {}", config.display());

    // 1. The key, checked against Google, and the client cache it yields.
    let verified = crate::notifications::verify_key_file(
        std::path::Path::new(&key_file),
        &crate::notifications::GoogleEndpoints::production(),
    )
    .await
    .expect("the key checks out");
    let client_file = dir.join("firebase-client.json");
    crate::notifications::save_client(&client_file, &verified.client).unwrap();

    // 2. The config: mode Instant; the push pipeline on, the key by path,
    //    and every state file inside the bridge directory.
    let mut doc: toml::Value = toml::from_str(&std::fs::read_to_string(&config).unwrap()).unwrap();
    let table = doc.as_table_mut().unwrap();
    let mut push = table
        .remove("push")
        .and_then(|v| match v {
            toml::Value::Table(t) => Some(t),
            _ => None,
        })
        .unwrap_or_default();
    let flag = |b: bool| toml::Value::Boolean(b);
    let text = |s: &str| toml::Value::String(s.to_string());
    push.insert("enabled".into(), flag(true));
    push.insert("dry_run".into(), flag(false));
    push.insert("service_account_file".into(), text(&key_file));
    push.insert("project_id".into(), text(&verified.project_id));
    push.insert("client_file".into(), text(client_file.to_str().unwrap()));
    push.insert(
        "state_file".into(),
        text(dir.join("push-state.json").to_str().unwrap()),
    );
    table.insert("push".into(), toml::Value::Table(push));
    let mut notifications = toml::Table::new();
    notifications.insert("mode".into(), text("instant"));
    notifications.insert("interval_minutes".into(), toml::Value::Integer(15));
    table.insert("notifications".into(), toml::Value::Table(notifications));
    let tmp = config.with_extension("toml.live-tmp");
    std::fs::write(&tmp, toml::to_string_pretty(&doc).unwrap()).unwrap();
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&tmp, std::fs::Permissions::from_mode(0o600)).unwrap();
    }
    std::fs::rename(&tmp, &config).unwrap();

    // 3. A second, QA-only device (so the test wake can be signed for here).
    let mut entries = crate::config::load_raw_entries(&config).unwrap();
    // One QA entry, always this test's key (an earlier arming is replaced).
    entries.retain(|e| {
        !matches!(
            e,
            crate::config::DeviceEntry::Named { name, .. } if name == "live-qa"
        )
    });
    entries.push(crate::config::DeviceEntry::Named {
        name: "live-qa".into(),
        key: pubkey_b64(&live_qa_key()),
    });
    crate::config::write_devices(&config, &entries).unwrap();
    eprintln!(
        "armed: mode instant, project {}, push on (dry run off), state and cache inside the bridge directory, devices {}",
        verified.project_id,
        entries.len()
    );
}

#[tokio::test]
#[ignore]
async fn live_bridge_test() {
    let dir = std::path::PathBuf::from(std::env::var("KARGA_LIVE_BRIDGE_DIR").expect("set KARGA_LIVE_BRIDGE_DIR"));
    let addr: SocketAddr = std::env::var("KARGA_LIVE_BRIDGE_ADDR")
        .expect("set KARGA_LIVE_BRIDGE_ADDR")
        .parse()
        .expect("an address");
    let sk = live_qa_key();
    let me = fp_of(&sk);

    // 1. The phone's registered token: the entry that is not ours. It is
    //    used, never printed.
    let state_path = dir.join("push-state.json");
    let state: serde_json::Value = serde_json::from_str(
        &std::fs::read_to_string(&state_path)
            .expect("the bridge has push state — has the phone registered since the restart?"),
    )
    .unwrap();
    let devices = state["devices"].as_object().expect("devices in push state");
    let phone = devices
        .iter()
        .filter(|(fp, v)| {
            fp.as_str() != me && v["token"].as_str().is_some_and(|t| !t.is_empty())
        })
        .map(|(_, v)| v["token"].as_str().unwrap().to_string())
        .next()
        .expect("the phone has registered a token");
    eprintln!("registered devices in push state: {}", devices.len());

    // 2. Hold the same token as the QA device.
    let nonce = push_nonce(addr).await;
    let body = serde_json::json!({"token": phone, "platform": "android"}).to_string();
    let r = signed_post(addr, "/v1/push/register", &sk, &body, nonce).await;
    assert_eq!(r.status, 200, "the QA device's register was refused");

    // 3. What the phone would be told (no client settings printed).
    let nonce = plain_nonce(addr).await;
    let r = signed_get(addr, "/v1/notifications", &sk, nonce).await;
    assert_eq!(r.status, 200);
    let v: serde_json::Value = serde_json::from_str(&r.body).unwrap();
    eprintln!(
        "mode={} instant.status={} registered={}",
        v["mode"], v["instant"]["status"], v["instant"]["registered"]
    );

    // 4. The test wake: Google's answer, reported as acceptance.
    let nonce = plain_nonce(addr).await;
    let r = signed_post(addr, "/v1/notifications/test", &sk, "", nonce).await;
    eprintln!("test wake: HTTP {} {}", r.status, r.body);
}
