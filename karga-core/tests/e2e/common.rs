//! Shared fixtures: sidecar-under-test, fake upstream, handshake client.
#![allow(dead_code)]

use base64::Engine as _;
use ed25519_dalek::{Signer, SigningKey};
use futures_util::{SinkExt, Stream, StreamExt};
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::watch;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::http::{HeaderValue, StatusCode as HttpStatus, Uri};
use tokio_tungstenite::tungstenite::protocol::frame::coding::CloseCode;
use tokio_tungstenite::tungstenite::protocol::{CloseFrame as TsCloseFrame, Message as TM};
use tokio_tungstenite::tungstenite::Error as TsError;
use tokio_tungstenite::{MaybeTlsStream, WebSocketStream};

pub use crate::auth::HS_CONTEXT;

pub const TOKEN: &str = "qa-b3-token-do-not-log-7Qz!";
/// Generous per-receive ceiling: anything slower than this locally is a bug.
pub const RECV_SLACK: Duration = Duration::from_secs(8);

pub type Ws = WebSocketStream<MaybeTlsStream<TcpStream>>;
pub type UpWs = WebSocketStream<TcpStream>;
pub type WsResult = Result<TM, TsError>;

/// Outcome of a bounded receive — `Timeout` means "nothing arrived", which
/// several tests assert on purpose.
#[derive(Debug, PartialEq)]
pub enum Rcv {
    Msg(TM),
    /// Stream ended or errored (connection dead either way).
    Eof,
    Timeout,
}

/// Works on both whole sockets and split halves.
pub async fn recv<S>(ws: &mut S, dur: Duration) -> Rcv
where
    S: Stream<Item = WsResult> + Unpin,
{
    match tokio::time::timeout(dur, ws.next()).await {
        Err(_) => Rcv::Timeout,
        Ok(Some(Ok(m))) => Rcv::Msg(m),
        Ok(Some(Err(_))) | Ok(None) => Rcv::Eof,
    }
}

pub async fn recv_msg<S>(ws: &mut S, dur: Duration) -> TM
where
    S: Stream<Item = WsResult> + Unpin,
{
    match recv(ws, dur).await {
        Rcv::Msg(m) => m,
        other => panic!("expected a frame within {dur:?}, got {other:?}"),
    }
}

/// Assert a frame IS a close with the expected code+reason.
pub fn expect_close(m: &TM, code: u16, reason: &str) {
    match m {
        TM::Close(Some(f)) => {
            assert_eq!(
                u16::from(f.code),
                code,
                "close code (reason {:?})",
                f.reason
            );
            assert_eq!(f.reason.trim(), reason, "close reason for code {code}");
        }
        other => panic!("expected Close({code}, {reason:?}), got {other:?}"),
    }
}

pub fn b64(bytes: &[u8]) -> String {
    base64::engine::general_purpose::STANDARD.encode(bytes)
}

/// Sign `"karga-hs1" || nonce_b64` — the exact handshake message.
pub fn sign_nonce(sk: &SigningKey, nonce_b64: &str) -> String {
    let mut msg = Vec::with_capacity(HS_CONTEXT.len() + nonce_b64.len());
    msg.extend_from_slice(HS_CONTEXT.as_bytes());
    msg.extend_from_slice(nonce_b64.as_bytes());
    b64(&sk.sign(&msg).to_bytes())
}

pub fn pubkey_b64(sk: &SigningKey) -> String {
    b64(sk.verifying_key().as_bytes())
}

/// Test key for a tag — **stable within the test process**: every call with
/// the same tag returns the SAME key, so `spawn_sidecar(&[&test_key(1)])` and
/// `signed_connect(addr, &test_key(1))` always talk about one key. Tags give
/// tests independent identities (1 = paired, 2 = second device, 9 = outsider…).
pub fn test_key(tag: u8) -> SigningKey {
    use std::collections::HashMap;
    use std::sync::OnceLock;
    static KEYS: OnceLock<Mutex<HashMap<u8, SigningKey>>> = OnceLock::new();
    let map = KEYS.get_or_init(|| Mutex::new(HashMap::new()));
    map.lock()
        .unwrap()
        .entry(tag)
        .or_insert_with(|| {
            let mut seed = [0u8; 32];
            seed[0] = tag;
            getrandom::getrandom(&mut seed).expect("os entropy");
            SigningKey::from_bytes(&seed)
        })
        .clone()
}

// ── Ports ───────────────────────────────────────────────────────────────────

/// Reserve an ephemeral port and release it. The kernel never hands out a
/// bound port, so this can never collide with the production listeners.
pub fn reserve_port() -> u16 {
    let l = std::net::TcpListener::bind("127.0.0.1:0").expect("reserve 127.0.0.1:0");
    let port = l.local_addr().expect("local addr").port();
    drop(l);
    for banned in [8902, 8903, 8904, 9119] {
        assert_ne!(port, banned, "reserved a production port");
    }
    port
}

// ── Raw HTTP/1.1 probe (for /health, /challenge, rate-limit hammering) ─────

pub struct HttpResp {
    pub status: u16,
    pub body: String,
}

pub async fn http_get(addr: SocketAddr, path: &str) -> HttpResp {
    let mut s = tokio::net::TcpStream::connect(addr)
        .await
        .expect("tcp connect");
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let req = format!("GET {path} HTTP/1.1\r\nHost: qa\r\nConnection: close\r\n\r\n");
    s.write_all(req.as_bytes()).await.expect("write req");
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).await.expect("read resp");
    let raw = String::from_utf8_lossy(&buf).to_string();
    let head_end = raw.find("\r\n\r\n").expect("http head terminator");
    let status: u16 = raw
        .split_whitespace()
        .nth(1)
        .expect("status line")
        .parse()
        .expect("status code");
    HttpResp {
        status,
        body: raw[head_end + 4..].trim().to_string(),
    }
}

/// POST a JSON body over raw TCP (B11 /pair tests); same shape as http_get.
pub async fn http_post_json(addr: SocketAddr, path: &str, body: &str) -> HttpResp {
    let mut s = tokio::net::TcpStream::connect(addr)
        .await
        .expect("tcp connect");
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let req = format!(
        "POST {path} HTTP/1.1\r\nHost: qa\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    s.write_all(req.as_bytes()).await.expect("write req");
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).await.expect("read resp");
    let raw = String::from_utf8_lossy(&buf).to_string();
    let head_end = raw.find("\r\n\r\n").expect("http head terminator");
    let status: u16 = raw
        .split_whitespace()
        .nth(1)
        .expect("status line")
        .parse()
        .expect("status code");
    HttpResp {
        status,
        body: raw[head_end + 4..].trim().to_string(),
    }
}

/// GET /challenge through the real handler and return the nonce.
pub async fn fetch_nonce(addr: SocketAddr) -> String {
    let resp = http_get(addr, "/challenge").await;
    assert_eq!(resp.status, 200, "challenge must 200, body={}", resp.body);
    let v: serde_json::Value = serde_json::from_str(&resp.body).expect("challenge json");
    v["nonce"].as_str().expect("nonce field").to_string()
}

/// Non-panicking /challenge for polling loops (429 → None).
pub async fn fetch_nonce_opt(addr: SocketAddr) -> Option<String> {
    let resp = http_get(addr, "/challenge").await;
    if resp.status != 200 {
        return None;
    }
    serde_json::from_str::<serde_json::Value>(&resp.body).ok()?["nonce"]
        .as_str()
        .map(String::from)
}

/// Full handshake returning the HTTP status on rejection (429 if the
/// challenge itself was rate-limited). For polling loops.
pub async fn try_signed_connect(addr: SocketAddr, sk: &SigningKey) -> Result<Ws, u16> {
    let Some(nonce) = fetch_nonce_opt(addr).await else {
        return Err(429);
    };
    let sig = sign_nonce(sk, &nonce);
    match connect_ws_raw(addr, &pubkey_b64(sk), &nonce, &sig).await {
        Ok(ws) => Ok(ws),
        Err(e) => Err(rejection_status(&e).as_u16()),
    }
}

// ── WS client ───────────────────────────────────────────────────────────────

/// Open `/ws` with explicit header values (raw control over forged cases).
pub async fn connect_ws_raw(
    addr: SocketAddr,
    device: &str,
    nonce: &str,
    sig: &str,
) -> Result<Ws, TsError> {
    let mut req = format!("ws://{addr}/ws")
        .into_client_request()
        .expect("req");
    let h = req.headers_mut();
    h.insert(
        "x-karga-device",
        HeaderValue::from_str(device).expect("hdr device"),
    );
    h.insert(
        "x-karga-nonce",
        HeaderValue::from_str(nonce).expect("hdr nonce"),
    );
    h.insert(
        "x-karga-sig",
        HeaderValue::from_str(sig).expect("hdr sig"),
    );
    tokio_tungstenite::connect_async(req)
        .await
        .map(|(ws, _)| ws)
}

/// The real flow with extra request headers — X1-C's capability advertisement
/// (`x-karga-compress: gzip1`) has to arrive on the upgrade, like the app sends.
pub async fn signed_connect_with(
    addr: SocketAddr,
    sk: &SigningKey,
    extra: &[(&str, &str)],
) -> Result<Ws, TsError> {
    let nonce = fetch_nonce(addr).await;
    let sig = sign_nonce(sk, &nonce);
    let mut req = format!("ws://{addr}/ws")
        .into_client_request()
        .expect("req");
    {
        let h = req.headers_mut();
        h.insert("x-karga-device", HeaderValue::from_str(&pubkey_b64(sk)).expect("hdr"));
        h.insert("x-karga-nonce", HeaderValue::from_str(&nonce).expect("hdr"));
        h.insert("x-karga-sig", HeaderValue::from_str(&sig).expect("hdr"));
        for (k, v) in extra {
            h.insert(
                tokio_tungstenite::tungstenite::http::header::HeaderName::from_bytes(k.as_bytes())
                    .expect("hdr name"),
                HeaderValue::from_str(v).expect("hdr value"),
            );
        }
    }
    tokio_tungstenite::connect_async(req)
        .await
        .map(|(ws, _)| ws)
}

/// The real flow: GET /challenge → sign → signed upgrade.
pub async fn signed_connect(addr: SocketAddr, sk: &SigningKey) -> Result<Ws, TsError> {
    let nonce = fetch_nonce(addr).await;
    let sig = sign_nonce(sk, &nonce);
    connect_ws_raw(addr, &pubkey_b64(sk), &nonce, &sig).await
}

/// HTTP status carried by a rejected handshake (axum answered before 101).
pub fn rejection_status(e: &TsError) -> HttpStatus {
    match e {
        TsError::Http(resp) => resp.status(),
        other => panic!("expected an HTTP rejection, got {other:?}"),
    }
}

// ── Fake upstream ───────────────────────────────────────────────────────────

pub struct FakeUpstream {
    pub addr: SocketAddr,
    /// Upgrade URI of the accepted connection (exposes ?token=…).
    pub last_path: Arc<Mutex<Option<String>>>,
    listener: Mutex<Option<TcpListener>>,
}

impl FakeUpstream {
    pub async fn bind() -> Self {
        let listener = TcpListener::bind("127.0.0.1:0")
            .await
            .expect("bind upstream");
        let addr = listener.local_addr().unwrap();
        Self {
            addr,
            last_path: Arc::new(Mutex::new(None)),
            listener: Mutex::new(Some(listener)),
        }
    }

    /// Take the listener out — one consumer per fixture (echo loop OR the
    /// test's own accepts), so races for connections are impossible.
    fn take_listener(&self) -> TcpListener {
        self.listener
            .lock()
            .unwrap()
            .take()
            .expect("upstream listener already consumed (echo or accept took it)")
    }

    /// Accept exactly one upstream connection, capturing its upgrade URI.
    pub async fn accept(&self) -> UpWs {
        use tokio_tungstenite::tungstenite::http::Request;
        let listener = self.take_listener();
        let (stream, _) = listener.accept().await.expect("upstream accept");
        let path = self.last_path.clone();
        tokio_tungstenite::accept_hdr_async(stream, move |req: &Request<()>, resp| {
            *path.lock().unwrap() = Some(req.uri().to_string());
            Ok(resp)
        })
        .await
        .expect("upstream handshake")
    }

    /// Accept loop (in the background) echoing every Text/Binary frame back
    /// to its sender; captures the first upgrade URI.
    pub fn spawn_echo(&self) {
        let listener = self.take_listener();
        let path = self.last_path.clone();
        tokio::spawn(async move {
            loop {
                let Ok((stream, _)) = listener.accept().await else {
                    return;
                };
                let path = path.clone();
                tokio::spawn(async move {
                    use tokio_tungstenite::tungstenite::http::Request;
                    let ws = tokio_tungstenite::accept_hdr_async(
                        stream,
                        move |req: &Request<()>, resp| {
                            let mut slot = path.lock().unwrap();
                            if slot.is_none() {
                                *slot = Some(req.uri().to_string());
                            }
                            Ok(resp)
                        },
                    )
                    .await;
                    let Ok(ws) = ws else { return };
                    let (mut sink, mut src) = ws.split();
                    while let Some(Ok(m)) = src.next().await {
                        match m {
                            TM::Text(_) | TM::Binary(_) => {
                                if sink.send(m).await.is_err() {
                                    return;
                                }
                            }
                            TM::Close(_) => {
                                let _ = sink.send(m).await;
                                return;
                            }
                            _ => {}
                        }
                    }
                });
            }
        });
    }
}

pub fn ts_close(code: u16, reason: &str) -> TM {
    TM::Close(Some(TsCloseFrame {
        code: CloseCode::from(code),
        reason: reason.to_owned().into(),
    }))
}

// ── Sidecar under test ──────────────────────────────────────────────────────

pub struct Sidecar {
    pub addr: SocketAddr,
    pub shutdown: Arc<watch::Sender<bool>>,
}

/// Serve the real `router()` on an ephemeral loopback port.
pub async fn spawn_sidecar(upstream_port: u16, idle_secs: u64, keys: &[&SigningKey]) -> Sidecar {
    spawn_sidecar_in(upstream_port, idle_secs, keys, "default").await
}

/// The config and the config path every sidecar here is built from: a loopback bind that is never read (the
/// caller binds), a fake upstream, the paired devices and the default bot. In-proc tests must never admit
/// devices into the real config, so the path is a throwaway one.
fn sidecar_config(
    upstream_port: u16,
    idle_secs: u64,
    keys: &[&SigningKey],
    profile: &str,
) -> (crate::config::Config, PathBuf) {
    let devices: Vec<crate::config::DeviceEntry> = keys
        .iter()
        .enumerate()
        .map(|(i, sk)| crate::config::DeviceEntry::Named {
            name: format!("dev{i}"),
            key: pubkey_b64(sk),
        })
        .collect();
    let cfg = crate::config::Config {
        bind: "127.0.0.1:0".to_string(), // router() never reads this; we bind ourselves
        upstream: format!("ws://127.0.0.1:{upstream_port}/api/ws"),
        dashboard_token: TOKEN.to_string(),
        devices,
        idle_timeout_secs: idle_secs,
        dictation: None,
        locale_file: std::path::PathBuf::from("/nonexistent-locale-en.yaml"),
        profile: profile.to_string(),
        bots: vec![],
        hermes_root: std::path::PathBuf::from("/nonexistent-hermes"),
        media: Default::default(),
        push: Default::default(),
        notifications: Default::default(),
    };
    // In-proc tests must never admit devices into the real config.
    let config_file = std::env::temp_dir().join(format!(
        "karga-e2e-config-{}-{}.toml",
        std::process::id(),
        upstream_port
    ));
    (cfg, config_file)
}

/// Bind an ephemeral loopback port and serve `app` on it.
async fn serve_sidecar(app: axum::Router, shutdown: Arc<watch::Sender<bool>>) -> Sidecar {
    let listener = TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind sidecar");
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(
            listener,
            app.into_make_service_with_connect_info::<SocketAddr>(),
        )
        .await
        .expect("server task");
    });
    Sidecar { addr, shutdown }
}

/// [`spawn_sidecar_in`] for a server with several bots (K80): `bots` are the other profiles Hermes lists
/// besides the default bot `profile`, each served by its gateway. The roster is learned here as the daemon
/// learns it from the gateway (`runtime::ask_bots`), which this path never asks, so the guard admits them.
/// Served through [`crate::proxy::router_with_push`], the seam that takes the roster.
pub async fn spawn_sidecar_with_bots(
    upstream_port: u16,
    idle_secs: u64,
    keys: &[&SigningKey],
    profile: &str,
    bots: &[&str],
) -> Sidecar {
    let (cfg, config_file) = sidecar_config(upstream_port, idle_secs, keys, profile);
    let keys = cfg.device_keys().expect("device keys parse");
    let bots_listed: Vec<(String, bool)> =
        bots.iter().map(|name| ((*name).to_owned(), true)).collect();
    let roster = crate::bots::Roster::new(profile);
    roster.learn(&bots_listed);
    let wire = crate::wire::Shared::load(
        config_file.parent().unwrap_or(std::path::Path::new(".")),
        roster.clone(),
    );
    let metrics = Arc::new(crate::metrics::Metrics::default());
    let push = crate::fcm::PushHub::production(&cfg.push, metrics.clone())
        .expect("push hub (config validation covers the service account)");
    let (tx, _rx) = watch::channel(false);
    let shutdown = Arc::new(tx);
    let app = crate::proxy::router_with_push(
        cfg,
        crate::config::DeviceStore::new(keys),
        shutdown.clone(),
        crate::pairing::PairingSessions::new(std::env::temp_dir().join(format!(
            "karga-e2e-pairing-{}-{}.json",
            std::process::id(),
            upstream_port
        ))),
        config_file,
        push,
        crate::proxy::LiveDevices::default(),
        metrics,
        wire,
        roster,
    );
    serve_sidecar(app, shutdown).await
}

/// [`spawn_sidecar`] for a server configured with Hermes profile `profile` (K68).
pub async fn spawn_sidecar_in(upstream_port: u16, idle_secs: u64, keys: &[&SigningKey], profile: &str) -> Sidecar {
    let (cfg, config_file) = sidecar_config(upstream_port, idle_secs, keys, profile);
    let keys = cfg.device_keys().expect("device keys parse");
    let (tx, _rx) = watch::channel(false);
    let shutdown = Arc::new(tx);
    let app = crate::proxy::router_with(
        cfg,
        crate::config::DeviceStore::new(keys),
        shutdown.clone(),
        crate::pairing::PairingSessions::new(std::env::temp_dir().join(format!(
            "karga-e2e-pairing-{}-{}.json",
            std::process::id(),
            upstream_port
        ))),
        config_file,
    );
    serve_sidecar(app, shutdown).await
}

/// [`spawn_sidecar`] with a caller-built [`crate::config::Config`] — the B0
/// Dictation route tests need `[dictation]` sections and a real-looking bind host.
pub async fn spawn_sidecar_full(cfg: crate::config::Config) -> Sidecar {
    let keys = cfg.device_keys().expect("device keys parse");
    let (tx, _rx) = watch::channel(false);
    let shutdown = Arc::new(tx);
    let app = crate::proxy::router_with(
        cfg,
        crate::config::DeviceStore::new(keys),
        shutdown.clone(),
        crate::pairing::PairingSessions::new(std::env::temp_dir().join(format!(
            "karga-e2e-pairing-stt-{}.json",
            std::process::id()
        ))),
        std::env::temp_dir().join(format!(
            "karga-e2e-config-stt-{}.toml",
            std::process::id()
        )),
    );
    let listener = TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind sidecar");
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(
            listener,
            app.into_make_service_with_connect_info::<SocketAddr>(),
        )
        .await
        .expect("server task");
    });
    Sidecar { addr, shutdown }
}

/// Like [`spawn_sidecar`], but hands back the pairing session store and the
/// temp config path so /pair tests can arm sessions and verify admits
/// (B11). Never touches the repo config.
pub async fn spawn_sidecar_pairable(
    upstream_port: u16,
    keys: &[&SigningKey],
) -> (Sidecar, crate::pairing::PairingSessions, PathBuf) {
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
        media: Default::default(),
        push: Default::default(),
        notifications: Default::default(),
    };
    let parsed = cfg.device_keys().expect("device keys parse");
    let (tx, _rx) = watch::channel(false);
    let shutdown = Arc::new(tx);
    let dir = temp_dir(&format!("pair-{upstream_port}"));
    let cfg_path = dir.join("cfg.toml");
    std::fs::write(
        &cfg_path,
        format!(
            "bind = \"127.0.0.1:0\"\nupstream = \"ws://127.0.0.1:{upstream_port}/api/ws\"\ndashboard_token = \"t\"\ndevices = []\n"
        ),
    )
    .expect("write test config");
    let sessions = crate::pairing::PairingSessions::new(dir.join("pairing.json"));
    let app = crate::proxy::router_with(
        cfg,
        crate::config::DeviceStore::new(parsed),
        shutdown.clone(),
        sessions.clone(),
        cfg_path.clone(),
    );
    let listener = TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind sidecar");
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(
            listener,
            app.into_make_service_with_connect_info::<SocketAddr>(),
        )
        .await
        .expect("server task");
    });
    (Sidecar { addr, shutdown }, sessions, cfg_path)
}

// ── Subprocess helpers (real binary) ────────────────────────────────────────

pub fn bin_path() -> PathBuf {
    std::path::PathBuf::from(env!("CARGO_BIN_EXE_karga-core"))
}

/// Temp dir unique per test+binary run.
pub fn temp_dir(tag: &str) -> PathBuf {
    let d = std::env::temp_dir().join(format!("karga-b3-{}-{tag}", std::process::id()));
    let _ = std::fs::remove_dir_all(&d);
    std::fs::create_dir_all(&d).expect("temp dir");
    d
}

#[derive(Default)]
pub struct ServeConfigTmpl {
    pub idle_secs: u64,
    pub token_in_file: Option<String>,
    pub upstream: Option<String>,
}

/// Write a serve config; returns (path, configured sidecar port).
pub fn write_serve_config(
    dir: &PathBuf,
    tag: &str,
    devices: &[(&str, &SigningKey)],
    tmpl: &ServeConfigTmpl,
) -> (PathBuf, u16) {
    let port = reserve_port();
    let upstream = tmpl
        .upstream
        .clone()
        .unwrap_or_else(|| format!("ws://127.0.0.1:{}/api/ws", reserve_port()));
    let token = tmpl.token_in_file.clone().unwrap_or_default();
    let mut toml_src = format!(
        "bind = \"127.0.0.1:{port}\"\nupstream = \"{upstream}\"\ndashboard_token = \"{token}\"\n",
    );
    if !devices.is_empty() {
        toml_src.push_str("devices = [\n");
        for (name, sk) in devices {
            toml_src.push_str(&format!(
                "  {{ name = \"{name}\", key = \"{}\" }},\n",
                pubkey_b64(sk)
            ));
        }
        toml_src.push_str("]\n");
    } else {
        toml_src.push_str("devices = []\n");
    }
    toml_src.push_str(&format!("idle_timeout_secs = {}\n", tmpl.idle_secs));
    let path = dir.join(format!("{tag}.toml"));
    std::fs::write(&path, toml_src).expect("write config");
    (path, port)
}

/// Poll until the sidecar's TCP listener answers (≤6 s).
pub async fn wait_ready(port: u16) {
    for _ in 0..60 {
        if tokio::net::TcpStream::connect(("127.0.0.1", port))
            .await
            .is_ok()
        {
            return;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    panic!("sidecar on port {port} never became ready");
}

pub type SharedLog = Arc<Mutex<Vec<u8>>>;

/// Spawn the real binary as `serve` with piped stdio (stdout drained into a
/// shared buffer for later assertions).
pub async fn spawn_serve_env(
    config_path: &PathBuf,
    extra_env: &[(&str, &str)],
) -> (tokio::process::Child, u16, SharedLog) {
    let raw = std::fs::read_to_string(config_path).expect("read config");
    let bind_line = raw
        .lines()
        .find(|l| l.starts_with("bind = "))
        .expect("bind line");
    let port: u16 = bind_line
        .split(':')
        .next_back()
        .and_then(|p| p.trim_end_matches('"').parse().ok())
        .expect("bind port");
    let mut cmd = tokio::process::Command::new(bin_path());
    cmd.arg("serve")
        .env("KARGA_CONFIG", config_path)
        .env("RUST_LOG", "info")
        .kill_on_drop(true) // no orphaned daemons when a test fails
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped());
    for (k, v) in extra_env {
        cmd.env(k, v);
    }
    let mut child = cmd.spawn().expect("spawn sidecar binary");
    let log: SharedLog = Arc::new(Mutex::new(Vec::new()));
    let mut stdout = child.stdout.take().expect("stdout piped");
    let log2 = log.clone();
    tokio::spawn(async move {
        use tokio::io::AsyncReadExt;
        // Incremental chunks: the buffer must be live while the child runs.
        let mut chunk = [0u8; 8192];
        loop {
            match stdout.read(&mut chunk).await {
                Ok(0) | Err(_) => break,
                Ok(n) => log2.lock().unwrap().extend_from_slice(&chunk[..n]),
            }
        }
    });
    (child, port, log)
}

/// Send SIGTERM via kill(1) (std has no signal API).
pub fn sigterm(child: &tokio::process::Child) {
    let pid = child.id().expect("child pid");
    let st = std::process::Command::new("kill")
        .args(["-TERM", &pid.to_string()])
        .status()
        .expect("kill(1) available");
    assert!(st.success(), "kill -TERM failed");
}

/// Drive `pair <name> <key>` through the real binary: read the printed nonce,
/// sign it with `sk`, feed the signature on stdin. Returns (exit code, stdout, stderr).
pub async fn run_pair_cli(
    config_path: &PathBuf,
    name: &str,
    key_b64: &str,
    sk: Option<&SigningKey>,
) -> (Option<i32>, String, String) {
    use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt};
    let mut child = tokio::process::Command::new(bin_path())
        .args(["pair", name, key_b64])
        .env("KARGA_CONFIG", config_path)
        .stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .spawn()
        .expect("spawn pair CLI");
    // stderr drains concurrently; stdout is read manually below (the pipe is
    // consumed here, so wait_with_output could not re-read it).
    let mut stderr_pipe = child.stderr.take().expect("stderr piped");
    let stderr_task = tokio::spawn(async move {
        let mut buf = Vec::new();
        let _ = stderr_pipe.read_to_end(&mut buf).await;
        String::from_utf8_lossy(&buf).to_string()
    });

    let mut stdout = tokio::io::BufReader::new(child.stdout.take().expect("stdout"));
    let mut nonce = None;
    let mut head = String::new();
    loop {
        let mut line = String::new();
        match tokio::time::timeout(Duration::from_secs(5), stdout.read_line(&mut line)).await {
            Err(_) => panic!("pair CLI did not print a nonce in time; saw: {head}"),
            Ok(Ok(0)) | Ok(Err(_)) => break,
            Ok(Ok(_)) => {
                if let Some(rest) = line.strip_prefix("challenge nonce : ") {
                    nonce = Some(rest.trim().to_string());
                }
                head.push_str(&line);
                if nonce.is_some() {
                    break;
                }
            }
        }
    }
    if let Some(sk) = sk {
        let mut stdin = child.stdin.take().expect("stdin piped");
        let sig = sign_nonce(sk, nonce.as_deref().expect("nonce seen"));
        stdin.write_all(sig.as_bytes()).await.expect("write sig");
        stdin.write_all(b"\n").await.expect("write newline");
        stdin.flush().await.expect("flush stdin");
        drop(stdin); // EOF
    } else if let Some(mut stdin) = child.stdin.take() {
        let _ = stdin.write_all(b"invalid-signature-input\n").await;
        drop(stdin);
    }

    let mut rest = Vec::new();
    let _ = stdout.read_to_end(&mut rest).await; // until process exit
    let status = child.wait().await.expect("pair CLI wait");
    let stdout_all = format!("{head}{}", String::from_utf8_lossy(&rest));
    (
        status.code(),
        stdout_all,
        stderr_task.await.unwrap_or_default(),
    )
}

/// Subcommands with no stdin interaction (list/unpair/bad name).
pub async fn run_cli(args: &[&str], config_path: &PathBuf) -> (Option<i32>, String, String) {
    let out = tokio::process::Command::new(bin_path())
        .args(args)
        .env("KARGA_CONFIG", config_path)
        .output()
        .await
        .expect("spawn cli");
    (
        out.status.code(),
        String::from_utf8_lossy(&out.stdout).to_string(),
        String::from_utf8_lossy(&out.stderr).to_string(),
    )
}

pub fn uri_of(upstream: &FakeUpstream) -> Uri {
    let raw = upstream
        .last_path
        .lock()
        .unwrap()
        .clone()
        .expect("upstream saw a request");
    raw.parse().expect("uri")
}
