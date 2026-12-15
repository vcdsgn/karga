//! Push-wake sender + device registry (N12, `docs/contracts/push-wake.md`).
//!
//! Phase 1 of R4c §11: the FCM HTTP v1 client (RS256 JWT mint with `ring`,
//! OAuth token cache, content-free data messages), the push state file
//! (`~/.config/karga/push-state.json`, atomic 0600, never the tracked
//! `config.toml`), and the signed `/v1/push/register|unregister` routes with
//! their own `GET /challenge?for=push` nonce pool (the M2 precedent: pools
//! never cross).
//!
//! Zero new crates: `ring`, `rustls`, `tokio-rustls` and `webpki-roots`
//! were already compiled transitively via tokio-tungstenite's
//! `rustls-tls-webpki-roots` feature (R4c §4); declaring them direct adds
//! no new code to the lockfile.
//!
//! The payload is content-free BY CONTRACT (§4): no text, no session ids,
//! no seq — Google learns only that the app was pinged, and when.

use crate::proxy::AppState;
use axum::body::Bytes;
use axum::extract::{ConnectInfo, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use base64::Engine;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::sync::Mutex;

/// FCM HTTP v1 send endpoint (`<project_id>` substituted per send).
pub const FCM_SEND_URL_FMT: &str = "https://fcm.googleapis.com/v1/projects/{}/messages:send";
/// Google OAuth2 token endpoint for the JWT-bearer grant.
pub const OAUTH_TOKEN_URL: &str = "https://oauth2.googleapis.com/token";
/// The one OAuth scope FCM HTTP v1 needs.
pub const FCM_SCOPE: &str = "https://www.googleapis.com/auth/firebase.messaging";
/// Access-token lifetime we mint (Google honours 3600 s; cached until
/// 5 min before exp — contract §4).
pub const TOKEN_LIFETIME_SECS: u64 = 3600;
pub const TOKEN_REFRESH_MARGIN_SECS: u64 = 300;

/// One HTTP exchange ceiling (both endpoints; loopback in tests).
const HTTP_TIMEOUT: Duration = Duration::from_secs(20);
/// Responses are small JSON; refuse to buffer more.
const MAX_RESPONSE_BYTES: usize = 64 * 1024;
/// Upstream retries (contract §6: ≤3 with backoff + Retry-After).
const MAX_RETRIES: u32 = 3;
/// Default backoff between upstream retries; `Retry-After` overrides.
const RETRY_BACKOFF: Duration = Duration::from_secs(1);
/// Never sleep longer than this honouring Retry-After (tests use 0/1 s).
const RETRY_CAP: Duration = Duration::from_secs(30);

// ── Service account + JWT (R4c §4) ─────────────────────────────────────────

/// A Firebase service account, parsed for signing. `project_id` and
/// `client_email` come from the JSON; the `private_key` PEM body is PKCS#8.
#[derive(Clone)]
pub struct ServiceAccount {
    pub project_id: String,
    pub client_email: String,
    key: Arc<ring::signature::RsaKeyPair>,
}

impl std::fmt::Debug for ServiceAccount {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ServiceAccount")
            .field("project_id", &self.project_id)
            .field("client_email", &self.client_email)
            .finish_non_exhaustive()
    }
}

impl ServiceAccount {
    pub fn from_file(path: &Path) -> anyhow::Result<Self> {
        let raw = std::fs::read_to_string(path)
            .map_err(|e| anyhow::anyhow!("{}: {e}", path.display()))?;
        Self::from_json_str(&raw).map_err(|e| anyhow::anyhow!("{}: {e:#}", path.display()))
    }

    /// Parse the console-exported service-account JSON. The private key is
    /// a PEM-wrapped PKCS#8 DER body (base64, line-wrapped).
    pub fn from_json_str(json: &str) -> anyhow::Result<Self> {
        #[derive(Deserialize)]
        struct SaFile {
            project_id: String,
            client_email: String,
            private_key: String,
        }
        let sa: SaFile = serde_json::from_str(json)?;
        let der = pem_body_to_der(&sa.private_key)?;
        let key = ring::signature::RsaKeyPair::from_pkcs8(&der)
            .map_err(|_| anyhow::anyhow!("private_key is not a usable PKCS#8 RSA key"))?;
        Ok(Self {
            project_id: sa.project_id,
            client_email: sa.client_email,
            key: Arc::new(key),
        })
    }

    /// Mint the self-signed RS256 JWT for the JWT-bearer grant, `exp` one
    /// hour after `iat` (header/claims exactly per R4c §4).
    pub fn mint_jwt(&self, iat_unix: u64, oauth_url: &str) -> anyhow::Result<String> {
        self.mint_jwt_scoped(iat_unix, oauth_url, FCM_SCOPE)
    }

    /// Same assertion with another Google scope (the wizard's key check
    /// reads the project's client settings through the Firebase
    /// management API).
    pub fn mint_jwt_scoped(
        &self,
        iat_unix: u64,
        oauth_url: &str,
        scope: &str,
    ) -> anyhow::Result<String> {
        use base64::engine::general_purpose::URL_SAFE_NO_PAD as B64URL;
        let header = serde_json::json!({"alg": "RS256", "typ": "JWT"});
        let claims = serde_json::json!({
            "iss": self.client_email,
            "scope": scope,
            "aud": oauth_url,
            "iat": iat_unix,
            "exp": iat_unix + TOKEN_LIFETIME_SECS,
        });
        let mut signing_input = String::new();
        signing_input.push_str(&B64URL.encode(header.to_string().as_bytes()));
        signing_input.push('.');
        signing_input.push_str(&B64URL.encode(claims.to_string().as_bytes()));

        let rng = ring::rand::SystemRandom::new();
        let mut sig = vec![0u8; self.key.public().modulus_len()];
        self.key
            .sign(
                &ring::signature::RSA_PKCS1_SHA256,
                &rng,
                signing_input.as_bytes(),
                &mut sig,
            )
            .map_err(|_| anyhow::anyhow!("RS256 sign failed"))?;
        signing_input.push('.');
        signing_input.push_str(&B64URL.encode(&sig));
        Ok(signing_input)
    }
}

/// `-----BEGIN PRIVATE KEY-----…-----END PRIVATE KEY-----` → DER bytes.
fn pem_body_to_der(pem: &str) -> anyhow::Result<Vec<u8>> {
    const BEGIN: &str = "-----BEGIN PRIVATE KEY-----";
    const END: &str = "-----END PRIVATE KEY-----";
    let body = pem
        .trim()
        .strip_prefix(BEGIN)
        .and_then(|s| s.strip_suffix(END))
        .ok_or_else(|| anyhow::anyhow!("private_key is not a PKCS#8 PEM block"))?;
    let b64: String = body.chars().filter(|c| !c.is_whitespace()).collect();
    base64::engine::general_purpose::STANDARD
        .decode(b64.as_bytes())
        .map_err(|e| anyhow::anyhow!("private_key base64: {e}"))
}

// ── Minimal HTTPS POST (tokio-rustls + webpki-roots; http:// for mocks) ────

/// What one POST came back with.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HttpResponse {
    pub status: u16,
    /// `Retry-After` in seconds, when present and numeric.
    pub retry_after: Option<u64>,
    pub body: String,
}

fn tls_connector() -> &'static tokio_rustls::TlsConnector {
    static CONNECTOR: std::sync::OnceLock<tokio_rustls::TlsConnector> = std::sync::OnceLock::new();
    CONNECTOR.get_or_init(|| {
        let mut roots = rustls::RootCertStore::empty();
        roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
        let config = rustls::ClientConfig::builder()
            .with_root_certificates(roots)
            .with_no_client_auth();
        tokio_rustls::TlsConnector::from(Arc::new(config))
    })
}

/// One `POST <url>` with an optional bearer, `Connection: close`,
/// reading the response BY FRAMING (N12.5: status line + headers, then
/// exactly the framed body — never to EOF). `https://` goes through
/// rustls with the webpki root store; plain `http://` is the mock-test
/// lane (loopback).
pub async fn http_post_bearer(
    url: &str,
    bearer: Option<&str>,
    body: &str,
) -> Result<HttpResponse, String> {
    http_request(url, bearer, "POST", body).await
}

/// One `GET <url>` with a bearer — same lanes and framing as the POST.
pub async fn http_get_bearer(url: &str, bearer: &str) -> Result<HttpResponse, String> {
    http_request(url, Some(bearer), "GET", "").await
}

async fn http_request(
    url: &str,
    bearer: Option<&str>,
    method: &str,
    body: &str,
) -> Result<HttpResponse, String> {
    let work = http_request_inner(url, bearer, method, body);
    tokio::time::timeout(HTTP_TIMEOUT, work)
        .await
        .map_err(|_| format!("timeout after {:?}", HTTP_TIMEOUT))?
}

fn parse_url(url: &str) -> Result<(bool, String, String, u16, String), String> {
    let (tls, rest) = if let Some(r) = url.strip_prefix("https://") {
        (true, r)
    } else if let Some(r) = url.strip_prefix("http://") {
        (false, r)
    } else {
        return Err(format!("unsupported URL scheme: {url}"));
    };
    let (authority, path) = match rest.split_once('/') {
        Some((a, p)) => (a.to_string(), format!("/{p}")),
        None => (rest.to_string(), "/".to_string()),
    };
    let default_port = if tls { 443 } else { 80 };
    let (host, port) = match authority.rsplit_once(':') {
        Some((h, p)) => (h.to_string(), p.parse::<u16>().map_err(|_| "bad port")?),
        None => (authority.to_string(), default_port),
    };
    Ok((tls, host, authority, port, path))
}

async fn http_request_inner(
    url: &str,
    bearer: Option<&str>,
    method: &str,
    body: &str,
) -> Result<HttpResponse, String> {
    let (tls, host, authority, port, path) = parse_url(url)?;
    let tcp = tokio::net::TcpStream::connect((host.as_str(), port))
        .await
        .map_err(|e| format!("connect: {e}"))?;
    if tls {
        let name =
            rustls::pki_types::ServerName::try_from(host.clone()).map_err(|_| "bad server name")?;
        let stream = tls_connector()
            .connect(name, tcp)
            .await
            .map_err(|e| format!("tls: {e}"))?;
        http_exchange(stream, authority, bearer, method, body, path).await
    } else {
        http_exchange(tcp, authority, bearer, method, body, path).await
    }
}

/// The HTTP/1.1 request/response half, generic over plain/TLS streams.
async fn http_exchange<S>(
    mut stream: S,
    authority: String,
    bearer: Option<&str>,
    method: &str,
    body: &str,
    path: String,
) -> Result<HttpResponse, String>
where
    S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin,
{
    let auth_header = bearer
        .map(|b| format!("Authorization: Bearer {b}\r\n"))
        .unwrap_or_default();
    let body_headers = if method == "POST" {
        format!(
            "Content-Type: application/json\r\nContent-Length: {}\r\n",
            body.len()
        )
    } else {
        String::new()
    };
    let req = format!(
        "{method} {path} HTTP/1.1\r\nHost: {authority}\r\n{auth_header}\
         {body_headers}Accept: application/json\r\nConnection: close\r\n\r\n{body}"
    );
    stream
        .write_all(req.as_bytes())
        .await
        .map_err(|e| format!("write: {e}"))?;
    read_framed_response(&mut stream).await
}

/// Read one HTTP/1.1 response BY FRAMING (N12.5): the status line and
/// headers, then exactly `Content-Length` body bytes, or a decoded
/// `Transfer-Encoding: chunked` body. Once the body is complete, reading
/// STOPS — Google's front ends close without TLS `close_notify`, so the
/// read-to-EOF client died on the post-body EOF (`UnexpectedEof` in
/// rustls; ECONNRESET on plain TCP). An abrupt EOF after a complete body
/// never becomes a read at all; before the body is complete it stays an
/// error. With no framing header, the body is close-delimited and only a
/// clean EOF ends it.
async fn read_framed_response<S>(stream: &mut S) -> Result<HttpResponse, String>
where
    S: tokio::io::AsyncRead + Unpin,
{
    let mut buf = Vec::new();
    let mut chunk = [0u8; 8192];

    // Grow the buffer until the full head is in.
    let head_end = loop {
        if let Some(p) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            break p;
        }
        if !read_more(stream, &mut buf, &mut chunk).await? {
            return Err("connection closed before response head".into());
        }
    };
    let head = String::from_utf8_lossy(&buf[..head_end]).to_string();
    let status: u16 = head
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .ok_or("bad status line")?;
    let header = |name: &str| {
        head.lines().find_map(|l| {
            let (k, v) = l.split_once(':')?;
            k.eq_ignore_ascii_case(name).then(|| v.trim().to_string())
        })
    };
    let retry_after = header("retry-after").and_then(|v| v.parse::<u64>().ok());
    let content_length = header("content-length").and_then(|v| v.parse::<usize>().ok());
    let chunked = header("transfer-encoding").is_some_and(|v| v.eq_ignore_ascii_case("chunked"));

    let body: Vec<u8> = if chunked {
        loop {
            match decode_chunked(&buf[head_end + 4..]) {
                Some(Ok(body)) => break body,
                Some(Err(e)) => return Err(e),
                None => {
                    if !read_more(stream, &mut buf, &mut chunk).await? {
                        return Err("connection closed before chunked body completed".into());
                    }
                }
            }
        }
    } else if let Some(n) = content_length {
        if n > MAX_RESPONSE_BYTES {
            return Err("response too large".into());
        }
        while buf.len() < head_end + 4 + n {
            if !read_more(stream, &mut buf, &mut chunk).await? {
                return Err("connection closed before body completed".into());
            }
        }
        buf[head_end + 4..head_end + 4 + n].to_vec()
    } else {
        // No framing header: close-delimited body — only a clean EOF ends it.
        while read_more(stream, &mut buf, &mut chunk).await? {}
        buf[head_end + 4..].to_vec()
    };
    Ok(HttpResponse {
        status,
        retry_after,
        body: String::from_utf8_lossy(&body).to_string(),
    })
}

/// One read into `buf`; `false` on a clean EOF (FIN). A read error — the
/// rustls `UnexpectedEof` when a TLS peer drops without `close_notify`,
/// or a plain-TCP reset — is an `Err`; whether that is fatal is the
/// caller's framing decision.
async fn read_more<S>(
    stream: &mut S,
    buf: &mut Vec<u8>,
    chunk: &mut [u8; 8192],
) -> Result<bool, String>
where
    S: tokio::io::AsyncRead + Unpin,
{
    let n = stream.read(chunk).await.map_err(|e| format!("read: {e}"))?;
    if n == 0 {
        return Ok(false);
    }
    buf.extend_from_slice(&chunk[..n]);
    if buf.len() > MAX_RESPONSE_BYTES {
        return Err("response too large".into());
    }
    Ok(true)
}

/// Decode an incremental chunked body. `None` = need more bytes;
/// `Some(Ok(body))` = the terminal chunk arrived (the body is complete —
/// trailers are not read); `Some(Err)` = malformed framing.
fn decode_chunked(data: &[u8]) -> Option<Result<Vec<u8>, String>> {
    let mut out = Vec::new();
    let mut pos = 0usize;
    loop {
        let line_end = data[pos..]
            .windows(2)
            .position(|w| w == b"\r\n")
            .map(|p| p + pos)?;
        let token = &data[pos..line_end];
        let hex = match std::str::from_utf8(token.split(|&b| b == b';').next().unwrap_or(token)) {
            Ok(s) => s.trim(),
            Err(_) => return Some(Err("bad chunk size".into())),
        };
        let size = match usize::from_str_radix(hex, 16) {
            Ok(s) => s,
            Err(_) => return Some(Err("bad chunk size".into())),
        };
        if size == 0 {
            return Some(Ok(out)); // terminal chunk: the body is complete
        }
        if size > MAX_RESPONSE_BYTES || out.len() + size > MAX_RESPONSE_BYTES {
            return Some(Err("response too large".into()));
        }
        let start = line_end + 2;
        let end = match start.checked_add(size) {
            Some(e) => e,
            None => return Some(Err("response too large".into())),
        };
        if end + 2 > data.len() {
            return None; // wait for the chunk data and its CRLF
        }
        out.extend_from_slice(&data[start..end]);
        pos = end + 2;
    }
}

// ── Push state file (contract §2.4) ────────────────────────────────────────

/// One registered device's push row (state-file shape, contract §2.4).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DevicePush {
    pub token: String,
    pub registered_at: u64,
    #[serde(default)]
    pub last_push_at: u64,
    #[serde(default)]
    pub pushes_hour: u32,
    #[serde(default)]
    pub hour_bucket: u64,
}

/**
 * One sweep high-water mark (state-file shape, contract §2.4).
 *
 * `bot` is the bot whose listing the mark was read from (karga-dev #25): the table is one for the server and
 * every bot's observer reads it, so a pass replaces the marks of its own bot and no other's. Empty on a mark
 * written before the bots came; such a mark is kept until the bot it belongs to lists its row again.
 */
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SweepMark {
    pub message_count: i64,
    #[serde(default)]
    pub resolved_id: String,
    #[serde(default)]
    pub source: String,
    #[serde(default)]
    pub bot: String,
}

/// The whole state file. Unknown fields are dropped on rewrite (the shape is
/// ours; a future field arrives by changing this struct).
#[derive(Debug, Default, Serialize, Deserialize)]
pub struct PushStateFile {
    #[serde(default)]
    pub devices: HashMap<String, DevicePush>,
    #[serde(default)]
    pub sweep: HashMap<String, SweepMark>,
}

/// Verdict of the per-device push gate (min interval + hourly cap).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PushGate {
    /// Allowed; carries the device token for the send.
    Allowed(String),
    NotRegistered,
    TooSoon,
    Capped,
}

pub fn now_unix() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// The file-backed state, mutated under one lock and rewritten atomically at
/// 0600 on every change. A corrupt file is quarantined (renamed) and a fresh
/// one starts — push state is re-derivable (tokens re-register, the sweep
/// re-baselines) — contract §2.4.
pub struct PushState {
    path: PathBuf,
    inner: std::sync::Mutex<PushStateFile>,
}

impl PushState {
    /// Load (or quarantine+recreate). Never fails: an unreadable file logs
    /// and starts empty rather than refusing the daemon.
    pub fn load(path: PathBuf) -> Self {
        let inner = match std::fs::read_to_string(&path) {
            Ok(raw) => match serde_json::from_str::<PushStateFile>(&raw) {
                Ok(v) => v,
                Err(e) => {
                    let quarantine = path.with_extension(format!("corrupt-{}", now_unix()));
                    tracing::warn!(
                        path = %path.display(),
                        error = %e,
                        quarantine = %quarantine.display(),
                        "push state corrupt; quarantined and re-derived from empty"
                    );
                    let _ = std::fs::rename(&path, &quarantine);
                    PushStateFile::default()
                }
            },
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => PushStateFile::default(),
            Err(e) => {
                tracing::warn!(path = %path.display(), error = %e, "push state unreadable; starting empty");
                PushStateFile::default()
            }
        };
        Self {
            path,
            inner: std::sync::Mutex::new(inner),
        }
    }

    fn save_locked(&self, g: &PushStateFile) {
        match serde_json::to_string_pretty(g) {
            Ok(json) => {
                if let Err(e) = crate::config::atomic_write(&self.path, json) {
                    tracing::error!(path = %self.path.display(), error = %e, "push state write failed");
                }
            }
            Err(e) => tracing::error!(error = %e, "push state serialize failed"),
        }
    }

    /// Store/refresh a token for a device fingerprint (idempotent; same
    /// token refreshes `registered_at` — contract §2.2).
    pub fn register(&self, fp: &str, token: &str, now: u64) {
        let mut g = self.inner.lock().expect("push state lock");
        let entry = g.devices.entry(fp.to_string()).or_insert(DevicePush {
            token: token.to_string(),
            registered_at: now,
            last_push_at: 0,
            pushes_hour: 0,
            hour_bucket: 0,
        });
        entry.token = token.to_string();
        entry.registered_at = now;
        self.save_locked(&g);
    }

    /// Delete a device's entry: unconditionally for an empty body, or when
    /// the offered token matches the stored one (contract §2.3, idempotent).
    pub fn unregister(&self, fp: &str, token: Option<&str>) {
        let mut g = self.inner.lock().expect("push state lock");
        let matches = match (g.devices.get(fp), token) {
            (None, _) => false,
            (Some(_), None) => true,
            (Some(stored), Some(offered)) => stored.token == offered,
        };
        if matches {
            g.devices.remove(fp);
            self.save_locked(&g);
        }
    }

    /// FCM said UNREGISTERED (404): drop the token; the phone re-registers
    /// with a live one on its next connect (contract §2.5).
    pub fn delete_device(&self, fp: &str) {
        let mut g = self.inner.lock().expect("push state lock");
        if g.devices.remove(fp).is_some() {
            self.save_locked(&g);
        }
    }

    /// All registered (fingerprint, token) pairs — the push fan-out set.
    pub fn registered(&self) -> Vec<(String, String)> {
        let g = self.inner.lock().expect("push state lock");
        g.devices
            .iter()
            .map(|(fp, d)| (fp.clone(), d.token.clone()))
            .collect()
    }

    /// The per-device send gate: min-interval + hourly cap (contract §4).
    /// Applies `last_push_at` / `pushes_hour` only when allowed.
    pub fn gate_push(
        &self,
        fp: &str,
        now: u64,
        min_interval_secs: u64,
        hourly_cap: u32,
    ) -> PushGate {
        let mut g = self.inner.lock().expect("push state lock");
        let Some(entry) = g.devices.get_mut(fp) else {
            return PushGate::NotRegistered;
        };
        if now.saturating_sub(entry.last_push_at) < min_interval_secs {
            return PushGate::TooSoon;
        }
        let hour = now.saturating_sub(now % 3600);
        if entry.hour_bucket != hour {
            entry.hour_bucket = hour;
            entry.pushes_hour = 0;
        }
        if entry.pushes_hour >= hourly_cap {
            return PushGate::Capped;
        }
        entry.pushes_hour += 1;
        entry.last_push_at = now;
        let token = entry.token.clone();
        self.save_locked(&g);
        PushGate::Allowed(token)
    }

    /// Swap the whole sweep-mark table in (observer sweeps own it).
    /// How long until the minimum interval lets the next push to `fp`
    /// through: `Some(secs)` while [`Self::gate_push`] would say `TooSoon`,
    /// `None` when it would not (or the device is not registered). Read-only —
    /// unlike the gate, it applies nothing.
    pub fn push_wait_secs(&self, fp: &str, now: u64, min_interval_secs: u64) -> Option<u64> {
        let g = self.inner.lock().expect("push state lock");
        let opens_at = g
            .devices
            .get(fp)?
            .last_push_at
            .saturating_add(min_interval_secs);
        (opens_at > now).then(|| opens_at - now)
    }

    /// Write one bot's sweep-mark table in: its observer's pass owns exactly that bot's marks. The marks of
    /// every other bot stay as they are (karga-dev #25). Before the bots, the whole table was swapped here, so
    /// with one observer per bot every pass erased the marks the other observers had just set, and each of
    /// their next passes read every tracked chat as new and pushed.
    pub fn set_sweep_marks_for(&self, bot: &str, marks: HashMap<String, SweepMark>) {
        let mut g = self.inner.lock().expect("push state lock");
        g.sweep.retain(|_, mark| mark.bot != bot);
        g.sweep.extend(marks);
        self.save_locked(&g);
    }

    /// Read-only copy of the sweep marks.
    pub fn sweep_marks(&self) -> HashMap<String, SweepMark> {
        self.inner.lock().expect("push state lock").sweep.clone()
    }
}

// ── Token cache (contract §4: cached until 5 min before exp) ──────────────

#[derive(Default)]
pub struct TokenCache {
    inner: Mutex<Option<(String, u64)>>,
}

/// A cached token is usable until this far before its `exp`.
pub fn usable_until(exp_unix: u64, now: u64) -> bool {
    now.saturating_add(TOKEN_REFRESH_MARGIN_SECS) < exp_unix
}

impl TokenCache {
    /// The cached bearer, or a freshly minted+exchanged one.
    pub async fn access_token(
        &self,
        sa: &ServiceAccount,
        oauth_url: &str,
        now: u64,
    ) -> Result<String, String> {
        if let Some((tok, exp)) = self.inner.lock().await.as_ref() {
            if usable_until(*exp, now) {
                return Ok(tok.clone());
            }
        }
        let jwt = sa
            .mint_jwt(now, oauth_url)
            .map_err(|e| format!("jwt mint: {e:#}"))?;
        let grant = serde_json::json!({
            "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
            "assertion": jwt,
        });
        let resp = http_post_bearer(oauth_url, None, &grant.to_string()).await?;
        if resp.status != 200 {
            return Err(format!("oauth token exchange: HTTP {}", resp.status));
        }
        #[derive(Deserialize)]
        struct TokenResp {
            access_token: String,
            #[serde(default = "default_expires_in")]
            expires_in: u64,
        }
        fn default_expires_in() -> u64 {
            TOKEN_LIFETIME_SECS
        }
        let parsed: TokenResp =
            serde_json::from_str(&resp.body).map_err(|e| format!("oauth response parse: {e}"))?;
        let exp = now + parsed.expires_in;
        *self.inner.lock().await = Some((parsed.access_token.clone(), exp));
        Ok(parsed.access_token)
    }

    /// Drop the cached token (a 401 from FCM → one refresh + one retry).
    pub async fn invalidate(&self) {
        *self.inner.lock().await = None;
    }
}

// ── The sender (contract §4 + §6) ──────────────────────────────────────────

/// The exact content-free FCM payload (contract §4): data-only, HIGH
/// priority, one global collapse key. No `notification` block (it would
/// never reach onMessageReceived), no text, no session ids, no seq.
/// N12.6: `collapse_key` lives in `android` — the v1 `Message` resource
/// has no top-level collapse key (live 400 INVALID_ARGUMENT, 8 Oct).
pub fn fcm_message_body(token: &str) -> String {
    serde_json::json!({
        "message": {
            "token": token,
            "android": {"priority": "HIGH", "collapse_key": "vxl"},
            "data": {"v": "1"}
        }
    })
    .to_string()
}

/// The test notification's payload (K44): the doorbell plus a `test` mark,
/// so the phone posts "Notifications are working on this phone" without
/// fetching anything. Still content-free — no text, no session ids.
pub fn fcm_test_body(token: &str) -> String {
    serde_json::json!({
        "message": {
            "token": token,
            "android": {"priority": "HIGH", "collapse_key": "vxl-test"},
            "data": {"v": "1", "test": "1"}
        }
    })
    .to_string()
}

/// One test notification's terminal answer (wizard and
/// `POST /v1/notifications/test`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TestOutcome {
    /// Notifications are Off on this server.
    Off,
    /// Enabled, but no usable service account is loaded.
    NotReady,
    /// `dry_run`: the journal-only pipeline; nothing was sent.
    DryRun,
    /// The phone has no registered token here.
    NotRegistered,
    /// Google accepted the message. Not proof of receipt.
    Accepted,
    /// Google refused the credentials (key rejected, or messaging off).
    Rejected,
    /// 400: payload bug.
    Failed,
    /// Network / 429 / 5xx after retries.
    Unreachable,
}

/// FCM token shape (contract §2.2): 140..4096 chars of [A-Za-z0-9:_-].
pub fn valid_fcm_token(t: &str) -> bool {
    (140..=4096).contains(&t.len())
        && t.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b':' | b'_' | b'-'))
}

/// One send's terminal classification (contract §6).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SendOutcome {
    /// 200 — reset retry state.
    Sent,
    /// 404 / UNREGISTERED — delete the token, stop until re-register.
    Unregistered,
    /// 401 — refresh OAuth once and retry; a second one gives up.
    AuthRejected,
    /// 400 / INVALID_ARGUMENT — payload bug; log loudly, never auto-retry.
    PayloadError,
    /// 429 / 5xx / network — retry with backoff + Retry-After.
    Retryable,
}

/// Extract FCM's 400 diagnostics: (`error.message`, the
/// `error.details[].fieldViolations` as "field: description" strings).
/// Content-free by construction — Google's INVALID_ARGUMENT body names
/// fields and schema reasons, never payload values or tokens — so it is
/// safe for the journal. Anything unparseable degrades to empty strings.
fn fcm_400_diagnostics(body: &str) -> (String, Vec<String>) {
    let Ok(v) = serde_json::from_str::<serde_json::Value>(body) else {
        return (String::new(), Vec::new());
    };
    let msg = v["error"]["message"].as_str().unwrap_or("").to_string();
    let mut violations = Vec::new();
    if let Some(details) = v["error"]["details"].as_array() {
        for d in details {
            let Some(fvs) = d["fieldViolations"].as_array() else {
                continue;
            };
            for fv in fvs {
                if let Some(field) = fv["field"].as_str() {
                    violations.push(format!(
                        "{field}: {}",
                        fv["description"].as_str().unwrap_or("")
                    ));
                }
            }
        }
    }
    (msg, violations)
}

fn classify(status: u16) -> SendOutcome {
    match status {
        200 => SendOutcome::Sent,
        404 => SendOutcome::Unregistered,
        401 | 403 => SendOutcome::AuthRejected,
        400 => SendOutcome::PayloadError,
        _ => SendOutcome::Retryable,
    }
}

/// Shared sender + registry. Clone-cheap (one `Arc`); the routes and the
/// observer hold the same hub so registration and pushes see one state.
pub struct PushHub {
    inner: Arc<HubInner>,
}

struct HubInner {
    enabled: bool,
    dry_run: bool,
    project_id: String,
    min_interval: u64,
    hourly_cap: u32,
    sa: Option<ServiceAccount>,
    fcm_url_fmt: String,
    oauth_url: String,
    state: PushState,
    tokens: TokenCache,
    metrics: Arc<crate::metrics::Metrics>,
}

impl Clone for PushHub {
    fn clone(&self) -> Self {
        Self {
            inner: self.inner.clone(),
        }
    }
}

impl PushHub {
    /// The daemon's hub: production Google endpoints, service account per
    /// config (present whenever enabled && !dry_run — boot-validated).
    pub fn production(
        cfg: &crate::config::PushConfig,
        metrics: Arc<crate::metrics::Metrics>,
    ) -> anyhow::Result<Self> {
        Self::with_endpoints(cfg, metrics, FCM_SEND_URL_FMT, OAUTH_TOKEN_URL)
    }

    /// Same, with testable endpoints (e2e: a local mock FCM/OAuth server).
    pub fn with_endpoints(
        cfg: &crate::config::PushConfig,
        metrics: Arc<crate::metrics::Metrics>,
        fcm_url_fmt: &str,
        oauth_url: &str,
    ) -> anyhow::Result<Self> {
        let sa = if cfg.enabled && !cfg.dry_run {
            Some(ServiceAccount::from_file(&cfg.service_account_file)?)
        } else {
            None
        };
        Ok(Self {
            inner: Arc::new(HubInner {
                enabled: cfg.enabled,
                dry_run: cfg.dry_run,
                project_id: cfg.project_id.clone(),
                min_interval: cfg.min_push_interval_secs,
                hourly_cap: cfg.hourly_cap,
                sa,
                fcm_url_fmt: fcm_url_fmt.to_string(),
                oauth_url: oauth_url.to_string(),
                state: PushState::load(cfg.state_file.clone()),
                tokens: TokenCache::default(),
                metrics,
            }),
        })
    }

    pub fn enabled(&self) -> bool {
        self.inner.enabled
    }

    /// The `project` field of a register reply (null when unset).
    pub fn project_id(&self) -> Option<String> {
        (!self.inner.project_id.is_empty()).then(|| self.inner.project_id.clone())
    }

    pub fn state(&self) -> &PushState {
        &self.inner.state
    }

    /// How long the per-device gate would hold the next push to `fp` back
    /// (the observer defers a finished turn's doorbell by it instead of
    /// losing it); `None` when it would go out now.
    pub fn push_wait_secs(&self, fp: &str) -> Option<u64> {
        self.inner
            .state
            .push_wait_secs(fp, now_unix(), self.inner.min_interval)
    }

    /// Fire one doorbell at `fp` (`trigger` is journal-only: complete |
    /// approval | sweep). Applies the per-device gate, honours dry_run, and
    /// implements the whole §6 taxonomy including UNREGISTERED cleanup.
    pub async fn push_now(&self, fp: &str, trigger: &str) {
        let hub = &self.inner;
        let now = now_unix();
        let token = match hub
            .state
            .gate_push(fp, now, hub.min_interval, hub.hourly_cap)
        {
            PushGate::Allowed(token) => token,
            PushGate::NotRegistered => return,
            PushGate::TooSoon => {
                tracing::info!(device = fp, trigger, "push skipped: min interval");
                return;
            }
            PushGate::Capped => {
                hub.metrics.push_capped();
                tracing::warn!(device = fp, trigger, "push_capped: hourly cap reached");
                return;
            }
        };
        if hub.dry_run {
            hub.metrics.push_sent();
            tracing::info!(device = fp, trigger, dry_run = true, "push sent");
            return;
        }
        let Some(sa) = hub.sa.clone() else {
            // Unreachable when booted per contract §7 (validation refuses
            // enabled && !dry_run without a service account) — belt+braces.
            tracing::error!(device = fp, "push skipped: no service account loaded");
            return;
        };
        match self.send_with_retries(sa, &token, fp, trigger).await {
            SendOutcome::Sent => {
                hub.metrics.push_sent();
                tracing::info!(device = fp, trigger, "push sent");
            }
            SendOutcome::Unregistered => {
                hub.state.delete_device(fp);
                hub.metrics.push_unregistered();
                tracing::info!(
                    device = fp,
                    "push unregistered: token deleted; device re-registers"
                );
            }
            SendOutcome::AuthRejected => {
                hub.metrics.push_failed_auth();
                tracing::warn!(device = fp, trigger, "push failed: auth rejected twice");
            }
            SendOutcome::PayloadError => {
                hub.metrics.push_failed_payload();
            }
            SendOutcome::Retryable => {
                hub.metrics.push_failed_upstream();
                tracing::warn!(
                    device = fp,
                    trigger,
                    "push failed: upstream (gave up after retries)"
                );
            }
        }
    }

    /// "Send a test notification" (wizard, phone): one content-free wake
    /// marked as a test, to `fp`'s registered token. It skips the per-device
    /// gate (the user's own single action) and nothing else: dry_run sends
    /// nothing, UNREGISTERED deletes the token, and `Accepted` is Google's
    /// answer — never proof of receipt.
    pub async fn test_push(&self, fp: &str) -> TestOutcome {
        let hub = &self.inner;
        if !hub.enabled {
            return TestOutcome::Off;
        }
        let Some((_, token)) = hub.state.registered().into_iter().find(|(f, _)| f == fp) else {
            return TestOutcome::NotRegistered;
        };
        if hub.dry_run {
            tracing::info!(device = fp, dry_run = true, "push test skipped: dry run");
            return TestOutcome::DryRun;
        }
        let Some(sa) = hub.sa.clone() else {
            // Unreachable when booted per contract §7 — belt+braces.
            tracing::error!(device = fp, "push test skipped: no service account loaded");
            return TestOutcome::NotReady;
        };
        match self
            .send_body_with_retries(sa, &fcm_test_body(&token), fp, "test")
            .await
        {
            SendOutcome::Sent => {
                hub.metrics.push_sent();
                tracing::info!(device = fp, trigger = "test", "push test accepted by Google");
                TestOutcome::Accepted
            }
            SendOutcome::Unregistered => {
                hub.state.delete_device(fp);
                hub.metrics.push_unregistered();
                TestOutcome::NotRegistered
            }
            SendOutcome::AuthRejected => {
                hub.metrics.push_failed_auth();
                TestOutcome::Rejected
            }
            SendOutcome::PayloadError => {
                hub.metrics.push_failed_payload();
                TestOutcome::Failed
            }
            SendOutcome::Retryable => {
                hub.metrics.push_failed_upstream();
                TestOutcome::Unreachable
            }
        }
    }

    async fn send_with_retries(
        &self,
        sa: ServiceAccount,
        token: &str,
        fp: &str,
        trigger: &str,
    ) -> SendOutcome {
        self.send_body_with_retries(sa, &fcm_message_body(token), fp, trigger)
            .await
    }

    /// The retry loop over a ready-made FCM `Message` body (the test
    /// notification is the one caller that differs from the doorbell).
    async fn send_body_with_retries(
        &self,
        sa: ServiceAccount,
        body: &str,
        fp: &str,
        trigger: &str,
    ) -> SendOutcome {
        let hub = &self.inner;
        let url = hub.fcm_url_fmt.replace("{}", &sa.project_id);
        let mut retries = 0u32;
        let mut refreshed = false;
        loop {
            let bearer = match hub
                .tokens
                .access_token(&sa, &hub.oauth_url, now_unix())
                .await
            {
                Ok(b) => b,
                Err(e) => {
                    tracing::warn!(device = fp, error = %e, "oauth token fetch failed");
                    return SendOutcome::Retryable;
                }
            };
            let resp = match http_post_bearer(&url, Some(&bearer), &body).await {
                Ok(r) => r,
                Err(e) => {
                    tracing::warn!(device = fp, error = %e, "fcm send network error");
                    return SendOutcome::Retryable;
                }
            };
            match classify(resp.status) {
                SendOutcome::Sent => return SendOutcome::Sent,
                SendOutcome::Unregistered => return SendOutcome::Unregistered,
                SendOutcome::PayloadError => {
                    // N12.6: log FCM's own diagnostics (content-free by
                    // construction — Google's INVALID_ARGUMENT body names
                    // fields and schema reasons, never payload values or
                    // tokens) so the next payload bug is readable from the
                    // journal.
                    let (msg, violations) = fcm_400_diagnostics(&resp.body);
                    tracing::error!(
                        device = fp,
                        fcm_message = %msg,
                        field_violations = ?violations,
                        "push failed: INVALID_ARGUMENT (payload bug — never auto-retried)"
                    );
                    return SendOutcome::PayloadError;
                }
                SendOutcome::AuthRejected if !refreshed => {
                    // Contract §6: one refresh + one retry on 401.
                    refreshed = true;
                    hub.metrics.push_auth_refresh();
                    hub.tokens.invalidate().await;
                    tracing::info!(
                        device = fp,
                        "push auth refresh: retrying once with a fresh token"
                    );
                    continue;
                }
                SendOutcome::AuthRejected => return SendOutcome::AuthRejected,
                SendOutcome::Retryable => {
                    if retries >= MAX_RETRIES {
                        return SendOutcome::Retryable;
                    }
                    retries += 1;
                    let backoff = resp
                        .retry_after
                        .map(Duration::from_secs)
                        .unwrap_or(RETRY_BACKOFF)
                        .min(RETRY_CAP);
                    tracing::warn!(
                        device = fp,
                        trigger,
                        status = resp.status,
                        retry = retries,
                        ?backoff,
                        "fcm upstream retry"
                    );
                    tokio::time::sleep(backoff).await;
                }
            }
        }
    }
}

// ── Routes (contract §2) ───────────────────────────────────────────────────

fn hdr(headers: &HeaderMap, name: &str) -> String {
    headers
        .get(name)
        .and_then(|v| v.to_str().ok())
        .unwrap_or_default()
        .to_string()
}

fn push_error(status: StatusCode, error: &str) -> Response {
    (status, axum::Json(serde_json::json!({ "error": error }))).into_response()
}

/// `POST /v1/push/register` (contract §2.2): same signed handshake as every
/// `/v1/*` route, but the nonce must come from the `?for=push` pool — a
/// chat-handshake or media nonce is simply unknown here (pools never cross).
pub async fn register(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    if !state.limits.push_register.check(addr.ip()) {
        state.metrics.rate_limited_push_register();
        return push_error(StatusCode::TOO_MANY_REQUESTS, "rate limited");
    }
    if !state.push.enabled() {
        return push_error(StatusCode::SERVICE_UNAVAILABLE, "push disabled");
    }
    let (device, nonce, sig) = (
        hdr(&headers, "x-karga-device"),
        hdr(&headers, "x-karga-nonce"),
        hdr(&headers, "x-karga-sig"),
    );
    let devices = state.devices.current();
    if let Err(reason) =
        crate::auth::verify(&devices, &state.push_challenges, &device, &nonce, &sig)
    {
        tracing::warn!(ip = %addr.ip(), reason, path = "/v1/push/register", "push request rejected");
        return push_error(StatusCode::UNAUTHORIZED, reason);
    }
    let fp = crate::proxy::device_fingerprint(&device);
    if !state.push_register_device.check(fp.clone()) {
        state.metrics.rate_limited_push_register();
        return push_error(StatusCode::TOO_MANY_REQUESTS, "rate limited");
    }
    let payload: serde_json::Value = match serde_json::from_slice(&body) {
        Ok(v) => v,
        Err(_) => return push_error(StatusCode::BAD_REQUEST, "body is not JSON"),
    };
    let token = payload
        .get("token")
        .and_then(|t| t.as_str())
        .unwrap_or("")
        .to_string();
    if !valid_fcm_token(&token) {
        return push_error(StatusCode::BAD_REQUEST, "token malformed");
    }
    state.push.state().register(&fp, &token, now_unix());
    state.metrics.push_registers();
    tracing::info!(device = %fp, ip = %addr.ip(), "push token registered");
    axum::Json(serde_json::json!({
        "ok": true,
        "fingerprint": fp,
        "project": state.push.project_id(),
    }))
    .into_response()
}

/// `POST /v1/push/unregister` (contract §2.3): same auth; body carries the
/// token or is empty (empty = delete the caller's entry). Idempotent.
pub async fn unregister(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    if !state.limits.push_register.check(addr.ip()) {
        state.metrics.rate_limited_push_register();
        return push_error(StatusCode::TOO_MANY_REQUESTS, "rate limited");
    }
    if !state.push.enabled() {
        return push_error(StatusCode::SERVICE_UNAVAILABLE, "push disabled");
    }
    let (device, nonce, sig) = (
        hdr(&headers, "x-karga-device"),
        hdr(&headers, "x-karga-nonce"),
        hdr(&headers, "x-karga-sig"),
    );
    let devices = state.devices.current();
    if let Err(reason) =
        crate::auth::verify(&devices, &state.push_challenges, &device, &nonce, &sig)
    {
        tracing::warn!(ip = %addr.ip(), reason, path = "/v1/push/unregister", "push request rejected");
        return push_error(StatusCode::UNAUTHORIZED, reason);
    }
    let fp = crate::proxy::device_fingerprint(&device);
    let offered = serde_json::from_slice::<serde_json::Value>(&body)
        .ok()
        .and_then(|v| v.get("token").and_then(|t| t.as_str()).map(str::to_string));
    state.push.state().unregister(&fp, offered.as_deref());
    state.metrics.push_unregisters();
    tracing::info!(device = %fp, ip = %addr.ip(), "push token unregistered");
    axum::Json(serde_json::json!({ "ok": true, "fingerprint": fp })).into_response()
}

// ── Tests ──────────────────────────────────────────────────────────────────

#[cfg(test)]
pub mod tests {
    use super::*;

    /// A throwaway 2048-bit test key (committed fixture; NOT a secret —
    /// never registered with any Google project).
    pub const TEST_SA_KEY_PEM: &str = include_str!("../tests/fixtures/fcm_test_key.pem");

    /// A full service-account JSON around the fixture key.
    pub fn test_service_account_json(project_id: &str) -> String {
        serde_json::json!({
            "type": "service_account",
            "project_id": project_id,
            "private_key_id": "test",
            "private_key": TEST_SA_KEY_PEM,
            "client_email": format!("test@{project_id}.iam.gserviceaccount.com"),
            "client_id": "1",
        })
        .to_string()
    }

    fn sa() -> ServiceAccount {
        ServiceAccount::from_json_str(&test_service_account_json("proj-test")).unwrap()
    }

    #[test]
    fn service_account_parses_the_fixture() {
        let sa = sa();
        assert_eq!(sa.project_id, "proj-test");
        assert_eq!(sa.client_email, "test@proj-test.iam.gserviceaccount.com");
    }

    #[test]
    fn service_account_rejects_garbage() {
        assert!(ServiceAccount::from_json_str("{}").is_err());
        assert!(ServiceAccount::from_json_str(
            r#"{"project_id":"p","client_email":"e","private_key":"not a pem"}"#
        )
        .is_err());
        // A valid PEM that is not an RSA key.
        let bad = r#"{"project_id":"p","client_email":"e","private_key":"-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----"}"#;
        assert!(ServiceAccount::from_json_str(bad).is_err());
    }

    #[test]
    fn jwt_structure_and_rs256_signature() {
        use base64::engine::general_purpose::URL_SAFE_NO_PAD as B64URL;
        let sa = sa();
        let oauth = "https://oauth2.googleapis.com/token";
        let jwt = sa.mint_jwt(1791440000, oauth).unwrap();
        let parts: Vec<&str> = jwt.split('.').collect();
        assert_eq!(parts.len(), 3, "header.claims.sig");
        let header: serde_json::Value =
            serde_json::from_slice(&B64URL.decode(parts[0]).unwrap()).unwrap();
        assert_eq!(header["alg"], "RS256");
        assert_eq!(header["typ"], "JWT");
        let claims: serde_json::Value =
            serde_json::from_slice(&B64URL.decode(parts[1]).unwrap()).unwrap();
        assert_eq!(claims["iss"], sa.client_email);
        assert_eq!(claims["scope"], FCM_SCOPE);
        assert_eq!(claims["aud"], oauth);
        assert_eq!(claims["iat"].as_u64(), Some(1791440000));
        assert_eq!(
            claims["exp"].as_u64(),
            Some(1791440000 + TOKEN_LIFETIME_SECS)
        );

        // RS256 signature shape: modulus-length (256 bytes for the 2048-bit
        // fixture) — the verifier-side public-half extraction from PKCS#8 is
        // out of ring's helper set; the mock-FCM e2e proves the signature
        // round-trips by exchanging it for a bearer token.
        let sig = B64URL.decode(parts[2]).unwrap();
        assert_eq!(sig.len(), 2048 / 8);
    }

    #[test]
    fn token_cache_usable_until_semantics() {
        // Contract §4: cached until 5 min before exp.
        assert!(usable_until(1_000_000, 1_000_000 - 600));
        assert!(!usable_until(1_000_000, 1_000_000 - 300));
        assert!(!usable_until(1_000_000, 1_000_000));
    }

    #[test]
    fn token_validation_shape() {
        let ok = "a".repeat(140);
        assert!(valid_fcm_token(&ok));
        assert!(valid_fcm_token(&":_A-b9".repeat(30)));
        assert!(!valid_fcm_token(&"a".repeat(139)), "too short");
        assert!(!valid_fcm_token(&"a".repeat(4097)), "too long");
        assert!(
            !valid_fcm_token(&format!("{}!", "a".repeat(150))),
            "bad charset"
        );
        assert!(
            !valid_fcm_token(&format!("{}.{}", "a".repeat(70), "b".repeat(70))),
            "dot not allowed"
        );
    }

    #[test]
    fn payload_is_exactly_the_contract_shape() {
        let body: serde_json::Value =
            serde_json::from_str(&fcm_message_body("tok-abcdef")).unwrap();
        let m = &body["message"];
        assert_eq!(m["token"], "tok-abcdef");
        assert_eq!(m["android"]["priority"], "HIGH");
        assert_eq!(m["android"]["collapse_key"], "vxl");
        assert_eq!(m["data"]["v"], "1");
        // Content-free, forever (V's words, 8 Oct 2026).
        assert!(m.get("notification").is_none(), "no notification block");
        // N12.6: the v1 Message field set — collapse_key lives in android,
        // never at the message top level.
        assert_eq!(
            m.as_object().unwrap().keys().collect::<Vec<_>>(),
            vec!["android", "data", "token"],
            "no stray keys carry content"
        );
        assert_eq!(
            m["android"].as_object().unwrap().keys().collect::<Vec<_>>(),
            vec!["collapse_key", "priority"]
        );
        assert!(m.get("collapse_key").is_none(), "no top-level collapse_key");
    }

    /// FCM's 400 diagnostics, extracted for the journal: the Google error
    /// shape carries field names and schema reasons only (N12.6).
    #[test]
    fn fcm_400_diagnostics_extracts_google_shape() {
        let body = r#"{
            "error": {
              "code": 400,
              "message": "Invalid JSON payload received. Unknown name \"collapse_key\" at 'message'.",
              "status": "INVALID_ARGUMENT",
              "details": [{
                "@type": "type.googleapis.com/google.rpc.BadRequest",
                "fieldViolations": [
                  {"field": "message.collapse_key", "description": "Cannot find field."},
                  {"field": "message.data.seq", "description": "Value must be a string."}
                ]
              }]
            }
        }"#;
        let (msg, violations) = fcm_400_diagnostics(body);
        assert_eq!(
            msg,
            "Invalid JSON payload received. Unknown name \"collapse_key\" at 'message'."
        );
        assert_eq!(
            violations,
            vec![
                "message.collapse_key: Cannot find field.".to_string(),
                "message.data.seq: Value must be a string.".to_string(),
            ]
        );
        // Garbage or empty bodies degrade to empties, never a panic.
        assert_eq!(fcm_400_diagnostics("not json"), (String::new(), Vec::new()));
        assert_eq!(fcm_400_diagnostics("{}"), (String::new(), Vec::new()));
    }

    #[test]
    fn outcome_taxonomy_maps_statuses() {
        assert_eq!(classify(200), SendOutcome::Sent);
        assert_eq!(classify(404), SendOutcome::Unregistered);
        assert_eq!(classify(401), SendOutcome::AuthRejected);
        assert_eq!(classify(403), SendOutcome::AuthRejected);
        assert_eq!(classify(400), SendOutcome::PayloadError);
        assert_eq!(classify(429), SendOutcome::Retryable);
        assert_eq!(classify(500), SendOutcome::Retryable);
        assert_eq!(classify(503), SendOutcome::Retryable);
    }

    #[test]
    fn url_parsing() {
        assert_eq!(
            parse_url("https://fcm.googleapis.com/v1/projects/p/messages:send").unwrap(),
            (
                true,
                "fcm.googleapis.com".into(),
                "fcm.googleapis.com".into(),
                443,
                "/v1/projects/p/messages:send".into()
            )
        );
        assert_eq!(
            parse_url("http://127.0.0.1:8080/token").unwrap(),
            (
                false,
                "127.0.0.1".into(),
                "127.0.0.1:8080".into(),
                8080,
                "/token".into()
            )
        );
        assert_eq!(parse_url("http://127.0.0.1:8080").unwrap().4, "/");
        assert!(parse_url("ftp://x/y").is_err());
    }

    #[test]
    fn push_state_roundtrip_register_unregister_quarantine() {
        let dir = std::env::temp_dir().join(format!("karga-push-state-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("push-state.json");

        let st = PushState::load(path.clone());
        st.register("fp1", &"t".repeat(150), 1000);
        assert_eq!(st.registered(), vec![("fp1".into(), "t".repeat(150))]);
        // Mode 0600 (contract §2.4).
        use std::os::unix::fs::PermissionsExt;
        let mode = std::fs::metadata(&path).unwrap().permissions().mode();
        assert_eq!(mode & 0o777, 0o600);

        // Re-register same token refreshes registered_at.
        st.register("fp1", &"t".repeat(150), 2000);
        let st2 = PushState::load(path.clone());
        assert_eq!(st2.registered()[0].1, "t".repeat(150));

        // Unregister with the wrong token: no-op; right token: deleted.
        st.unregister("fp1", Some("nope"));
        assert_eq!(st2.registered().len(), 1);
        st.unregister("fp1", Some(&"t".repeat(150)));
        assert!(st.registered().is_empty());
        // Empty body unregisters unconditionally.
        st.register("fp1", &"t".repeat(150), 3000);
        st.unregister("fp1", None);
        assert!(st.registered().is_empty());

        // Corrupt file → quarantined + fresh state.
        std::fs::write(&path, "{not json").unwrap();
        let st3 = PushState::load(path.clone());
        assert!(st3.registered().is_empty());
        assert!(
            std::fs::read_dir(&dir).unwrap().any(|e| {
                e.unwrap()
                    .file_name()
                    .to_string_lossy()
                    .contains("corrupt-")
            }),
            "quarantine rename happened"
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn push_gate_min_interval_and_hourly_cap() {
        let dir = std::env::temp_dir().join(format!("karga-push-gate-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let st = PushState::load(dir.join("state.json"));

        assert_eq!(
            st.gate_push("fp", 1000, 30, 2),
            PushGate::NotRegistered,
            "unregistered device never pushes"
        );
        st.register("fp", &"t".repeat(150), 0);
        assert!(matches!(
            st.gate_push("fp", 1000, 30, 2),
            PushGate::Allowed(_)
        ));
        assert_eq!(
            st.gate_push("fp", 1010, 30, 2),
            PushGate::TooSoon,
            "10 s < 30 s floor"
        );
        assert!(
            matches!(st.gate_push("fp", 1030, 30, 2), PushGate::Allowed(_)),
            "exactly 30 s passes"
        );
        assert_eq!(
            st.gate_push("fp", 1100, 30, 2),
            PushGate::Capped,
            "cap 2/hour reached"
        );
        assert_eq!(
            st.gate_push("fp", 2000, 30, 2),
            PushGate::Capped,
            "still capped within the hour"
        );
        // Next hour: bucket resets.
        assert!(matches!(
            st.gate_push("fp", 1000 + 3600, 30, 2),
            PushGate::Allowed(_)
        ));
        let _ = std::fs::remove_dir_all(&dir);
    }
}
