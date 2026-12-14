//! Device-authenticated passthrough for the Hermes dashboard's own
//! command-center REST actions — the exact endpoints the Hermes Desktop app
//! calls for update / restart (`hermes_cli/web_routers/actions.py`).
//!
//! Not a generic proxy: only the routes in [`ALLOWED`] exist, each pinned to
//! one method. Auth is the `/ws` handshake (`x-karga-device|nonce|sig`,
//! single-use nonce from `/challenge`); the dashboard token is attached
//! server-side as `X-Hermes-Session-Token` and never reaches the client.
//! Upstream is loopback HTTP, spoken as HTTP/1.0 (no chunking, close-delimited).

use crate::proxy::AppState;
use axum::body::Body;
use axum::extract::{ConnectInfo, State};
use axum::http::{HeaderMap, Method, StatusCode, Uri};
use axum::response::{IntoResponse, Response};
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};

/// Hard ceiling for one upstream exchange.
const UPSTREAM_TIMEOUT: Duration = Duration::from_secs(30);
/// Responses are small JSON; refuse to buffer more than this.
const MAX_RESPONSE_BYTES: usize = 1 << 20;
/// How long a freshly built Telegram menu is served before the next request
/// rebuilds it (C1). Hermes re-derives the menu at gateway start and after
/// updates; 5 minutes keeps drift invisible without spawning python per open.
const MENU_TTL: Duration = Duration::from_secs(5 * 60);
/// Ceiling for one one-shot menu build (import + skills scan ≈ 1.3 s here).
const MENU_BUILD_TIMEOUT: Duration = Duration::from_secs(20);
/// The menu payload is ~60 short entries; refuse anything past this.
const MAX_MENU_STDOUT: usize = 256 * 1024;

/// Strong entity-tag over the exact body bytes (PF1-3a): SHA-256 via the
/// daemon's existing `ring` dependency (no new crate), truncated to 16
/// bytes and sent as 32 quoted hex chars. Content-derived on purpose —
/// identical payloads keep the same validator across menu-cache rebuilds
/// and sidecar restarts, so a phone's stored ETag survives both.
fn etag_for(body: &[u8]) -> String {
    let digest = ring::digest::digest(&ring::digest::SHA256, body);
    let hex: String = digest.as_ref()[..16]
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    format!("\"{hex}\"")
}

/// `If-None-Match` against the current strong tag (PF1-3a). RFC 9110
/// §13.1.2/§8.3.1: the comparison for If-None-Match is weak — an optional
/// `W/` prefix is ignored — and `*` matches any current representation.
/// Our tags are 32 quoted hex chars and can never contain the list
/// separators, so plain comma-splitting is exact. One header line is
/// expected; the app sends exactly the ETag it received, verbatim.
fn if_none_match_hit(headers: &HeaderMap, etag: &str) -> bool {
    let Some(inm) = headers
        .get("if-none-match")
        .and_then(|v| v.to_str().ok())
    else {
        return false;
    };
    let inm = inm.trim();
    if inm == "*" {
        return true;
    }
    inm.split(',').any(|tag| {
        let t = tag.trim();
        let t = t.strip_prefix("W/").unwrap_or(t);
        t == etag
    })
}

/// `304 Not Modified` (PF1-3a): the same strong ETag and no body — RFC
/// 9110 §15.4.5, so no content-type/content-length either. Repeated opens
/// cost one tiny header set, not the menu/locale bodies.
fn not_modified(etag: &str) -> Response {
    Response::builder()
        .status(StatusCode::NOT_MODIFIED)
        .header("etag", etag)
        .body(Body::empty())
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

/// One-shot, read-only Telegram-menu build (C1): Hermes' own builder
/// (`telegram_menu_commands`) imported with the checkout's venv, cwd = the
/// checkout root (the repo's modules — e.g. `hermes_yaml` — are not
/// installed into site-packages). Stdout may carry earlier lines (skills
/// warnings); only the LAST line is the payload. Nothing here writes,
/// spawns agents or touches Telegram — the same function the Telegram
/// adapter imports builds the menu it registers via set_my_commands.
const MENU_BUILD_SCRIPT: &str = r#"
import json
from hermes_cli.commands_platforms import telegram_menu_commands, telegram_menu_max_commands
menu, hidden = telegram_menu_commands(telegram_menu_max_commands())
print(json.dumps({"source": "telegram", "hidden": hidden,
                  "commands": [{"name": n, "description": d} for n, d in menu]}))
"#;

/// Query keys that may be forwarded, per route class. Everything else is dropped.
const ALLOWED_QUERY: &[&str] = &["force", "lines"];

/// Exact (method, path) pairs plus whether the last segment is a bounded name.
fn allowed(method: &Method, path: &str) -> bool {
    match (method.as_str(), path) {
        ("GET", "/api/hermes/update/check") => true,
        ("POST", "/api/hermes/update") => true,
        ("POST", "/api/gateway/restart") => true,
        ("GET", "/api/actions/hermes-update/status") => true,
        ("GET", "/api/actions/gateway-restart/status") => true,
        // read-only memory status for the Memory tab: the active provider, the providers and the built-in file sizes
        ("GET", "/api/memory") => true,
        _ => false,
    }
}

/// Keep only allowlisted, value-sane query pairs (digits / true / false).
fn clean_query(q: Option<&str>) -> String {
    let kept: Vec<String> = q
        .unwrap_or("")
        .split('&')
        .filter_map(|kv| {
            let (k, v) = kv.split_once('=')?;
            let ok_v =
                !v.is_empty() && v.len() <= 8 && v.bytes().all(|b| b.is_ascii_alphanumeric());
            (ALLOWED_QUERY.contains(&k) && ok_v).then(|| format!("{k}={v}"))
        })
        .collect();
    if kept.is_empty() {
        String::new()
    } else {
        format!("?{}", kept.join("&"))
    }
}

/// `host:port` of the upstream, from the configured `ws://host:port/...` URL.
fn upstream_authority(upstream: &str) -> Option<String> {
    let rest = upstream.strip_prefix("ws://")?;
    let auth = rest.split('/').next()?;
    (!auth.is_empty()).then(|| auth.to_string())
}

/// One HTTP/1.0 exchange; returns (status, content-type, body).
pub async fn forward(
    authority: &str,
    token: &str,
    method: &str,
    path_and_query: &str,
) -> Result<(u16, String, Vec<u8>), String> {
    let work = async {
        let mut s = tokio::net::TcpStream::connect(authority)
            .await
            .map_err(|e| format!("connect: {e}"))?;
        let body_hdr = if method == "POST" {
            "Content-Type: application/json\r\nContent-Length: 0\r\n"
        } else {
            ""
        };
        let req = format!(
            "{method} {path_and_query} HTTP/1.0\r\nHost: {authority}\r\n\
             X-Hermes-Session-Token: {token}\r\nAccept: application/json\r\n{body_hdr}\r\n"
        );
        s.write_all(req.as_bytes())
            .await
            .map_err(|e| format!("write: {e}"))?;
        let mut buf = Vec::new();
        let mut chunk = [0u8; 8192];
        loop {
            let n = s.read(&mut chunk).await.map_err(|e| format!("read: {e}"))?;
            if n == 0 {
                break;
            }
            buf.extend_from_slice(&chunk[..n]);
            if buf.len() > MAX_RESPONSE_BYTES {
                return Err("response too large".into());
            }
        }
        let head_end = buf
            .windows(4)
            .position(|w| w == b"\r\n\r\n")
            .ok_or("malformed response")?;
        let head = String::from_utf8_lossy(&buf[..head_end]).to_string();
        let status: u16 = head
            .split_whitespace()
            .nth(1)
            .and_then(|s| s.parse().ok())
            .ok_or("bad status line")?;
        let ctype = head
            .lines()
            .find_map(|l| {
                let (k, v) = l.split_once(':')?;
                k.eq_ignore_ascii_case("content-type")
                    .then(|| v.trim().to_string())
            })
            .unwrap_or_else(|| "application/json".into());
        Ok((status, ctype, buf[head_end + 4..].to_vec()))
    };
    tokio::time::timeout(UPSTREAM_TIMEOUT, work)
        .await
        .map_err(|_| "upstream timeout".to_string())?
}

/// `GET /v1/stt/config` — served by karga-core itself, not proxied (B0, K50).
/// Hands a signed, paired device the speech base URL (karga-core's own
/// `/dictation`) and its phone token, so pairing never has to carry them and
/// provider keys never reach the phone. Same handshake auth as the passthrough
/// above (`x-karga-device|nonce|sig`, single-use nonce). No `[dictation]` →
/// 404 *after* auth (existence is not leaked to strangers).
pub async fn stt_config(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Response {
    if !state.limits.ws.check(addr.ip()) {
        state.metrics.rate_limited_ws();
        return StatusCode::TOO_MANY_REQUESTS.into_response();
    }
    let hdr = |n: &str| {
        headers
            .get(n)
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default()
            .to_string()
    };
    let (device, nonce, sig) = (
        hdr("x-karga-device"),
        hdr("x-karga-nonce"),
        hdr("x-karga-sig"),
    );
    let devices = state.devices.current();
    if let Err(reason) = crate::auth::verify(&devices, &state.challenges, &device, &nonce, &sig) {
        tracing::warn!(ip = %addr.ip(), reason, path = "/v1/stt/config", "api request rejected");
        return StatusCode::UNAUTHORIZED.into_response();
    }
    match state.dictation.as_ref() {
        None => StatusCode::NOT_FOUND.into_response(),
        Some(dictation) => {
            // Never log the token — the payload only.
            tracing::info!(path = "/v1/stt/config", "stt config served");
            axum::Json(serde_json::json!({
                "base_url": format!("http://{}{}", state.cfg.bind, crate::dictation::route::PREFIX),
                "token": dictation.phone_token(device.trim()),
            }))
            .into_response()
        }
    }
}

/// `GET /v1/commands/menu` — served by the sidecar itself (C1). Hands a
/// signed, paired device Telegram's command menu, built by Hermes' own
/// `telegram_menu_commands` (same entries / order / descriptions the
/// gateway registers with set_my_commands, honouring
/// `platforms.telegram.extra.command_menu`). Built one-shot with the
/// installed Hermes venv and cached for [MENU_TTL]; the cache is dropped
/// after a successful `/api/hermes/update` passthrough. Same handshake
/// auth as the passthrough above. Build failure (upstream rename, missing
/// venv) → 503 *after* auth; the client then falls back to the gateway's
/// `commands.catalog` menu, so an upstream change can't take the menu down.
///
/// PF1-3a: every 200 carries a strong `ETag` over the exact body bytes;
/// `If-None-Match` (weak comparison, `*` allowed) → `304` with the same
/// ETag and an empty body. Auth still burns a nonce first — a 304 is
/// never an auth bypass. Error statuses (401/429/503) carry no ETag.
pub async fn commands_menu(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Response {
    if !state.limits.ws.check(addr.ip()) {
        state.metrics.rate_limited_ws();
        return StatusCode::TOO_MANY_REQUESTS.into_response();
    }
    let hdr = |n: &str| {
        headers
            .get(n)
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default()
            .to_string()
    };
    let (device, nonce, sig) = (
        hdr("x-karga-device"),
        hdr("x-karga-nonce"),
        hdr("x-karga-sig"),
    );
    let devices = state.devices.current();
    if let Err(reason) = crate::auth::verify(&devices, &state.challenges, &device, &nonce, &sig) {
        tracing::warn!(ip = %addr.ip(), reason, path = "/v1/commands/menu", "api request rejected");
        return StatusCode::UNAUTHORIZED.into_response();
    }
    let root = state.cfg.hermes_root.clone();
    match state
        .menu
        .get(MENU_TTL, || build_menu_via_python(&root))
        .await
    {
        Ok(payload) => {
            let etag = etag_for(payload.as_bytes());
            if if_none_match_hit(&headers, &etag) {
                tracing::info!(path = "/v1/commands/menu", "telegram menu not modified (304)");
                return not_modified(&etag);
            }
            tracing::info!(path = "/v1/commands/menu", "telegram menu served");
            Response::builder()
                .status(StatusCode::OK)
                .header("content-type", "application/json")
                .header("etag", etag)
                .body(Body::from(payload))
                .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
        }
        Err(e) => {
            tracing::warn!(error = %e, "telegram menu build failed; client falls back to the catalog");
            (
                StatusCode::SERVICE_UNAVAILABLE,
                axum::Json(serde_json::json!({"error": "menu unavailable", "fallback": "catalog"})),
            )
                .into_response()
        }
    }
}

/// Run [MENU_BUILD_SCRIPT] with the installed Hermes venv and return the
/// validated, canonical payload. Any failure is a string for the log line.
async fn build_menu_via_python(hermes_root: &std::path::Path) -> Result<String, String> {
    let python = hermes_root.join("venv/bin/python3");
    if !python.is_file() {
        return Err(format!("{}: no venv interpreter", python.display()));
    }
    let run = async {
        tokio::process::Command::new(&python)
            .arg("-c")
            .arg(MENU_BUILD_SCRIPT)
            .current_dir(hermes_root)
            .stdin(std::process::Stdio::null())
            .kill_on_drop(true)
            .output()
            .await
            .map_err(|e| format!("spawn {}: {e}", python.display()))
    };
    let out = tokio::time::timeout(MENU_BUILD_TIMEOUT, run)
        .await
        .map_err(|_| "menu build timed out".to_string())??;
    if !out.status.success() {
        let tail = String::from_utf8_lossy(&out.stderr);
        let tail = tail.lines().last().unwrap_or("").chars().take(200).collect::<String>();
        return Err(format!("builder exited {}: {tail}", out.status));
    }
    if out.stdout.len() > MAX_MENU_STDOUT {
        return Err(format!("builder stdout too large: {} bytes", out.stdout.len()));
    }
    validate_menu_payload(&out.stdout)
}

/// Keep only the last stdout line (earlier lines are skills warnings) and
/// re-serialize the validated value — the shape the client parses:
/// `{"source":"telegram","hidden":N,"commands":[{"name","description"}]}`.
pub fn validate_menu_payload(stdout: &[u8]) -> Result<String, String> {
    let text = String::from_utf8_lossy(stdout);
    let line = text
        .lines()
        .rev()
        .find(|l| !l.trim().is_empty())
        .ok_or("builder printed nothing")?;
    let value: serde_json::Value = serde_json::from_str(line)
        .map_err(|e| format!("builder output is not JSON: {e}"))?;
    let commands = value
        .get("commands")
        .and_then(|c| c.as_array())
        .ok_or("builder output has no commands array")?;
    if commands.is_empty() {
        return Err("builder returned an empty menu".to_string());
    }
    for entry in commands {
        let name = entry
            .get("name")
            .and_then(|n| n.as_str())
            .filter(|n| !n.trim().is_empty())
            .ok_or("menu entry without a name")?;
        if !name
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_')
        {
            // Telegram menu names are [a-z0-9_] by construction; anything
            // else means the builder's contract moved.
            return Err(format!("menu entry name not telegram-sanitized: {name:?}"));
        }
        if !entry
            .get("description")
            .and_then(|d| d.as_str())
            .is_some()
        {
            return Err(format!("menu entry {name:?} without a description"));
        }
    }
    serde_json::to_string(&value).map_err(|e| format!("re-serialize: {e}"))
}

/// TTL cache around the one-shot menu build (C1). One builder run at a
/// time — the phone opens the menu rarely, simplicity beats single-flight
/// cleverness; a miss just waits for the running build.
#[derive(Default)]
pub struct MenuCache(std::sync::Mutex<Option<(std::time::Instant, String)>>);

impl MenuCache {
    /// The cached payload, or [fetch] rebuilt when absent/older than [ttl].
    pub async fn get<F, Fut>(&self, ttl: Duration, fetch: F) -> Result<String, String>
    where
        F: FnOnce() -> Fut,
        Fut: std::future::Future<Output = Result<String, String>>,
    {
        if let Some((at, payload)) = self.0.lock().expect("menu cache lock").as_ref() {
            if at.elapsed() < ttl {
                return Ok(payload.clone());
            }
        }
        let fresh = fetch().await?;
        *self.0.lock().expect("menu cache lock") = Some((std::time::Instant::now(), fresh.clone()));
        Ok(fresh)
    }

    /// Drop the cached payload (e.g. `/update` landed: new commands/skills
    /// may have changed the menu). The next request rebuilds.
    pub fn invalidate(&self) {
        self.0.lock().expect("menu cache lock").take();
    }
}

/// `GET /v1/locale/stop-notice` — served by the sidecar itself (B1).
/// Hands a signed, paired device Telegram's Stop-notice copy from the
/// INSTALLED Hermes locale (`gateway.stop.stopped` / `.stopped_pending` in
/// `locales/en.yaml`), so the strings follow Hermes updates; the client's
/// bundled copy is only a fallback. Same handshake auth as the passthrough
/// above. File missing / key missing → 404 *after* auth (the caller then
/// uses its bundled copy).
///
/// PF1-3a: like the menu, every 200 carries a strong `ETag` over the exact
/// body bytes and `If-None-Match` (weak comparison, `*` allowed) → `304`
/// with the same ETag and an empty body — a Hermes locale reword changes
/// the hash, so the phone re-fetches exactly when the copy changed. Error
/// statuses (401/429/404) carry no ETag and never 304.
pub async fn stop_notice(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Response {
    if !state.limits.ws.check(addr.ip()) {
        state.metrics.rate_limited_ws();
        return StatusCode::TOO_MANY_REQUESTS.into_response();
    }
    let hdr = |n: &str| {
        headers
            .get(n)
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default()
            .to_string()
    };
    let (device, nonce, sig) = (
        hdr("x-karga-device"),
        hdr("x-karga-nonce"),
        hdr("x-karga-sig"),
    );
    let devices = state.devices.current();
    if let Err(reason) = crate::auth::verify(&devices, &state.challenges, &device, &nonce, &sig) {
        tracing::warn!(ip = %addr.ip(), reason, path = "/v1/locale/stop-notice", "api request rejected");
        return StatusCode::UNAUTHORIZED.into_response();
    }
    let yaml = match tokio::fs::read_to_string(&state.cfg.locale_file).await {
        Ok(text) => text,
        Err(e) => {
            tracing::warn!(path = %state.cfg.locale_file.display(), error = %e, "locale file unreadable; stop-notice falls back to client copy");
            return StatusCode::NOT_FOUND.into_response();
        }
    };
    match locale_stop_strings(&yaml) {
        Some((stopped, stopped_pending)) => {
            // Serialize once: the ETag covers the exact bytes on the wire
            // (byte-identical to the previous axum::Json body). A Value of
            // strings cannot fail to serialize — but never 200 an empty body.
            let value = serde_json::json!({
                "stopped": stopped,
                "stopped_pending": stopped_pending,
            });
            let Ok(body) = serde_json::to_vec(&value) else {
                return StatusCode::INTERNAL_SERVER_ERROR.into_response();
            };
            let etag = etag_for(&body);
            if if_none_match_hit(&headers, &etag) {
                tracing::info!(path = "/v1/locale/stop-notice", "stop-notice not modified (304)");
                return not_modified(&etag);
            }
            tracing::info!(path = "/v1/locale/stop-notice", "stop-notice strings served");
            Response::builder()
                .status(StatusCode::OK)
                .header("content-type", "application/json")
                .header("etag", etag)
                .body(Body::from(body))
                .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
        }
        None => {
            tracing::warn!(path = "/v1/locale/stop-notice", "gateway.stop.* missing from locale; client falls back");
            StatusCode::NOT_FOUND.into_response()
        }
    }
}

/// `GET /v1/locale/busy-ack` — served by the sidecar itself (N5c).
/// Hands a signed, paired device Telegram's mid-turn acknowledgement copy
/// from the INSTALLED Hermes locale: the four head/tail pairs `gateway.busy`
/// carries for the app path — `redirected_*`, `steered_*`, `queued_*`,
/// `interrupting_*` (`locales/en.yaml` gateway.busy block; the demotion
/// variants are deliberately not served — the wire cannot select them, see
/// docs/contracts/busy-ack.md §1). Same handshake auth and error rules as
/// stop-notice above: file missing / any key missing → 404 *after* auth (the
/// caller then uses its bundled copy).
pub async fn busy_ack(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Response {
    if !state.limits.ws.check(addr.ip()) {
        state.metrics.rate_limited_ws();
        return StatusCode::TOO_MANY_REQUESTS.into_response();
    }
    let hdr = |n: &str| {
        headers
            .get(n)
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default()
            .to_string()
    };
    let (device, nonce, sig) = (
        hdr("x-karga-device"),
        hdr("x-karga-nonce"),
        hdr("x-karga-sig"),
    );
    let devices = state.devices.current();
    if let Err(reason) = crate::auth::verify(&devices, &state.challenges, &device, &nonce, &sig) {
        tracing::warn!(ip = %addr.ip(), reason, path = "/v1/locale/busy-ack", "api request rejected");
        return StatusCode::UNAUTHORIZED.into_response();
    }
    let yaml = match tokio::fs::read_to_string(&state.cfg.locale_file).await {
        Ok(text) => text,
        Err(e) => {
            tracing::warn!(path = %state.cfg.locale_file.display(), error = %e, "locale file unreadable; busy-ack falls back to client copy");
            return StatusCode::NOT_FOUND.into_response();
        }
    };
    match locale_busy_ack_strings(&yaml) {
        Some(s) => {
            tracing::info!(path = "/v1/locale/busy-ack", "busy-ack strings served");
            axum::Json(serde_json::json!({
                "redirected_head": s.redirected_head,
                "redirected_tail": s.redirected_tail,
                "steered_head": s.steered_head,
                "steered_tail": s.steered_tail,
                "queued_head": s.queued_head,
                "queued_tail": s.queued_tail,
                "interrupting_head": s.interrupting_head,
                "interrupting_tail": s.interrupting_tail,
            }))
            .into_response()
        }
        None => {
            tracing::warn!(path = "/v1/locale/busy-ack", "gateway.busy.* missing from locale; client falls back");
            StatusCode::NOT_FOUND.into_response()
        }
    }
}

/// Extract `gateway.stop.stopped` / `gateway.stop.stopped_pending` from a
/// Hermes locale YAML — the B1 pair, now a thin wrapper over the shared
/// indent-aware key-path walk below ([locale_section_strings]).
pub fn locale_stop_strings(yaml: &str) -> Option<(String, String)> {
    let vals = locale_section_strings(yaml, "stop", &["stopped", "stopped_pending"])?;
    Some((vals[0].clone(), vals[1].clone()))
}

/// The four busy-ack pairs served by `/v1/locale/busy-ack` (N5c), in the
/// contract's flat-JSON key order (docs/contracts/busy-ack.md §1).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BusyAckStrings {
    pub redirected_head: String,
    pub redirected_tail: String,
    pub steered_head: String,
    pub steered_tail: String,
    pub queued_head: String,
    pub queued_tail: String,
    pub interrupting_head: String,
    pub interrupting_tail: String,
}

/// Extract the eight `gateway.busy` ack strings from a Hermes locale YAML.
/// All-or-nothing like [locale_stop_strings]: any key missing → `None`
/// (route answers 404, client falls back to its bundled copy).
pub fn locale_busy_ack_strings(yaml: &str) -> Option<BusyAckStrings> {
    const KEYS: &[&str] = &[
        "redirected_head",
        "redirected_tail",
        "steered_head",
        "steered_tail",
        "queued_head",
        "queued_tail",
        "interrupting_head",
        "interrupting_tail",
    ];
    let vals: [String; 8] = locale_section_strings(yaml, "busy", KEYS)?
        .try_into()
        .ok()?;
    let [redirected_head, redirected_tail, steered_head, steered_tail, queued_head, queued_tail, interrupting_head, interrupting_tail] =
        vals;
    Some(BusyAckStrings {
        redirected_head,
        redirected_tail,
        steered_head,
        steered_tail,
        queued_head,
        queued_tail,
        interrupting_head,
        interrupting_tail,
    })
}

/// Extract the scalar values of `gateway.<section>.<key>` for every key in
/// `keys` (output in `keys` order, first occurrence wins). The locale files
/// are flat, two-space-indented maps with double-quoted single-line values —
/// an indent-aware key-path walk covers them without a YAML dependency.
/// Distractor sections (other `stop:`/`busy:` tables, comments, blank lines,
/// CRLF) are handled by tracking the FULL key path, not the last segment.
/// `Some` only when every key is present.
fn locale_section_strings(yaml: &str, section: &str, keys: &[&str]) -> Option<Vec<String>> {
    let mut found: Vec<Option<String>> = vec![None; keys.len()];
    // Stack of (indent, key) of the mappings we are inside of.
    let mut stack: Vec<(usize, String)> = Vec::new();
    for raw in yaml.lines() {
        let line = raw.trim_end_matches('\r');
        let trimmed = line.trim_start();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let indent = line.len() - trimmed.len();
        let Some((key, rest)) = trimmed.split_once(':') else {
            continue;
        };
        let key = key.trim();
        if key.is_empty() {
            continue;
        }
        while stack.last().is_some_and(|(ind, _)| *ind >= indent) {
            stack.pop();
        }
        let value = rest.trim();
        if value.is_empty() {
            stack.push((indent, key.to_string()));
            continue;
        }
        let in_section = stack.len() == 2
            && stack[0].1 == "gateway"
            && stack[1].1 == section;
        if in_section {
            if let Some(slot) = keys.iter().position(|k| k == &key) {
                if found[slot].is_none() {
                    found[slot] = Some(unquote(value));
                }
            }
        }
    }
    let vals: Vec<String> = found.into_iter().collect::<Option<Vec<_>>>()?;
    Some(vals)
}

/// `"…"` → `…` (the locale's quoted single-line scalars; no escapes in these values).
fn unquote(v: &str) -> String {
    v.trim()
        .strip_prefix('"')
        .and_then(|s| s.strip_suffix('"'))
        .unwrap_or(v)
        .to_string()
}

pub async fn handler(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    method: Method,
    uri: Uri,
    headers: HeaderMap,
) -> Response {
    // Path allowlist first: unknown routes answer 404 without spending a nonce.
    if !allowed(&method, uri.path()) {
        return StatusCode::NOT_FOUND.into_response();
    }
    if !state.limits.ws.check(addr.ip()) {
        state.metrics.rate_limited_ws();
        return StatusCode::TOO_MANY_REQUESTS.into_response();
    }
    let hdr = |n: &str| {
        headers
            .get(n)
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default()
            .to_string()
    };
    let (device, nonce, sig) = (
        hdr("x-karga-device"),
        hdr("x-karga-nonce"),
        hdr("x-karga-sig"),
    );
    let devices = state.devices.current();
    if let Err(reason) = crate::auth::verify(&devices, &state.challenges, &device, &nonce, &sig) {
        tracing::warn!(ip = %addr.ip(), reason, path = uri.path(), "api request rejected");
        return StatusCode::UNAUTHORIZED.into_response();
    }
    let Some(authority) = upstream_authority(&state.cfg.upstream) else {
        return StatusCode::BAD_GATEWAY.into_response();
    };
    let pq = format!("{}{}", uri.path(), clean_query(uri.query()));
    tracing::info!(path = uri.path(), method = %method, "api passthrough");
    match forward(&authority, &state.cfg.dashboard_token, method.as_str(), &pq).await {
        Ok((status, ctype, body)) => {
            // C1: a finished /update may add/rename commands and skills —
            // the next menu request rebuilds from the updated checkout.
            if method == Method::POST && uri.path() == "/api/hermes/update" && status < 400 {
                state.menu.invalidate();
                tracing::info!("update accepted; telegram menu cache dropped");
            }
            Response::builder()
                .status(StatusCode::from_u16(status).unwrap_or(StatusCode::BAD_GATEWAY))
                .header("content-type", ctype)
                .body(Body::from(body))
                .unwrap_or_else(|_| StatusCode::BAD_GATEWAY.into_response())
        }
        Err(e) => {
            tracing::warn!(error = %e, "api upstream failure");
            (StatusCode::BAD_GATEWAY, "upstream unavailable").into_response()
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn allowlist_is_exact() {
        assert!(allowed(&Method::GET, "/api/hermes/update/check"));
        assert!(allowed(&Method::POST, "/api/hermes/update"));
        assert!(allowed(&Method::POST, "/api/gateway/restart"));
        assert!(allowed(&Method::GET, "/api/actions/hermes-update/status"));
        assert!(!allowed(&Method::GET, "/api/hermes/update"));
        assert!(!allowed(&Method::POST, "/api/hermes/update/check"));
        assert!(!allowed(&Method::GET, "/api/config"));
        assert!(!allowed(&Method::GET, "/api/actions/../config/status"));
        assert!(!allowed(&Method::GET, "/api/actions/other/status"));
        // memory is read only: no write, and no deeper paths
        assert!(allowed(&Method::GET, "/api/memory"));
        assert!(!allowed(&Method::POST, "/api/memory"));
        assert!(!allowed(&Method::PUT, "/api/memory/provider"));
        assert!(!allowed(&Method::POST, "/api/memory/reset"));
        assert!(!allowed(&Method::GET, "/api/memory/providers/hindsight/config"));
    }

    #[test]
    fn query_is_filtered() {
        assert_eq!(
            clean_query(Some("force=true&profile=x&lines=50")),
            "?force=true&lines=50"
        );
        assert_eq!(clean_query(Some("force=a%0d%0a")), "");
        assert_eq!(clean_query(None), "");
    }

    #[test]
    fn authority_parse() {
        assert_eq!(
            upstream_authority("ws://127.0.0.1:9119/api/ws").as_deref(),
            Some("127.0.0.1:9119")
        );
        assert_eq!(upstream_authority("http://x"), None);
    }

    /// The real locale shape (locales/en.yaml, abridged) + distractors.
    const LOCALE_FIXTURE: &str = r##"#
# Hermes locale (fixture)
approval:
  expired: "⚠️ Approval expired"
gateway:
  # Messenger replies to slash commands and implicit state changes.
  draining:         "⏳ Draining {count} active agent(s) before restart..."
  stop:
    stopped_pending:       "⚡ Stopped. The agent hadn't started yet — you can continue this session."
    stopped:               "⚡ Stopped. You can continue this session."
    no_active:             "No active task to stop."
  title:
    set_to: "✏️ Session title set: {title}"
stop:                 # distractor: same key, different parent
  stopped: "WRONG PATH"
title:
  stopped: "ALSO WRONG"
"##;

    #[test]
    fn locale_scanner_extracts_gateway_stop() {
        let (stopped, pending) = locale_stop_strings(LOCALE_FIXTURE)
            .expect("gateway.stop.* present in fixture");
        assert_eq!(stopped, "⚡ Stopped. You can continue this session.");
        assert_eq!(
            pending,
            "⚡ Stopped. The agent hadn't started yet — you can continue this session."
        );
    }

    #[test]
    fn locale_scanner_handles_crlf_comments_and_missing_keys() {
        // CRLF line endings must not corrupt the values.
        let crlf = LOCALE_FIXTURE.replace('\n', "\r\n");
        assert!(locale_stop_strings(&crlf).is_some());
        // A locale without the gateway.stop table → None (→ 404 → client copy).
        assert!(locale_stop_strings("gateway:\n  title:\n    set_to: \"x\"\n").is_none());
        // Only one of the two keys → still None.
        assert!(locale_stop_strings("gateway:\n  stop:\n    stopped: \"x\"\n").is_none());
    }

    #[test]
    fn locale_scanner_reads_the_installed_hermes_copy() {
        // The deployed default must actually carry the strings (guards a
        // path/config drift on V's box; skipped when the box lacks it).
        let Ok(yaml) = std::fs::read_to_string(crate::config::default_locale_file()) else {
            return;
        };
        let (stopped, pending) = locale_stop_strings(&yaml).expect("installed locale has gateway.stop.*");
        assert!(stopped.starts_with("⚡ Stopped."));
        assert!(pending.starts_with("⚡ Stopped."));
    }

    // ── N5c: /v1/locale/busy-ack ────────────────────────────────────────

    /// The real `gateway.busy` block (trimmed; values verbatim) + distractors.
    const BUSY_ACK_FIXTURE: &str = include_str!("../tests/fixtures/busy_ack_locale.yaml");

    #[test]
    fn locale_scanner_extracts_gateway_busy_ack() {
        let s = locale_busy_ack_strings(BUSY_ACK_FIXTURE)
            .expect("gateway.busy.* present in fixture");
        assert_eq!(s.redirected_head, "↪ Redirected current run");
        assert_eq!(s.redirected_tail, ". I'll adjust using your correction.");
        assert_eq!(s.steered_head, "⏩ Steered into current run");
        assert_eq!(s.steered_tail, ". Your message arrives after the next tool call.");
        assert_eq!(s.queued_head, "⏳ Queued for the next turn");
        assert_eq!(s.queued_tail, ". I'll respond once the current task finishes.");
        assert_eq!(s.interrupting_head, "⚡ Interrupting current task");
        assert_eq!(s.interrupting_tail, ". I'll respond to your message shortly.");
    }

    #[test]
    fn locale_busy_ack_scanner_handles_crlf_comments_and_missing_keys() {
        // CRLF line endings must not corrupt the values (distractor sections
        // and comments are exercised by the fixture itself).
        let crlf = BUSY_ACK_FIXTURE.replace('\n', "\r\n");
        assert!(locale_busy_ack_strings(&crlf).is_some());
        // No gateway.busy table → None (→ 404 → client copy).
        assert!(locale_busy_ack_strings("gateway:\n  title:\n    set_to: \"x\"\n").is_none());
        // One of the eight keys missing → still None.
        assert!(locale_busy_ack_strings("gateway:\n  busy:\n    steered_head: \"a\"\n    steered_tail: \"b\"\n    redirected_head: \"c\"\n    redirected_tail: \"d\"\n    queued_head: \"e\"\n    queued_tail: \"f\"\n    interrupting_head: \"g\"\n").is_none());
    }

    #[test]
    fn locale_busy_ack_reads_the_installed_hermes_copy() {
        // The deployed default must carry all eight keys (guards a
        // path/config drift on V's box; skipped when the box lacks it).
        let Ok(yaml) = std::fs::read_to_string(crate::config::default_locale_file()) else {
            return;
        };
        let s = locale_busy_ack_strings(&yaml).expect("installed locale has gateway.busy.*");
        assert_eq!(s.redirected_head, "↪ Redirected current run");
        assert_eq!(s.queued_head, "⏳ Queued for the next turn");
        assert_eq!(s.interrupting_head, "⚡ Interrupting current task");
    }

    // ── C1: /v1/commands/menu ───────────────────────────────────────────

    #[test]
    fn menu_script_imports_hermes_own_builder() {
        // The payload must come from Hermes' telegram_menu_commands, never a
        // sidecar-side copy of the list.
        assert!(MENU_BUILD_SCRIPT.contains("telegram_menu_commands"));
        assert!(MENU_BUILD_SCRIPT.contains("telegram_menu_max_commands"));
    }

    #[test]
    fn menu_payload_takes_the_last_stdout_line_and_validates() {
        // Skills warnings may precede the payload line; only the last line is JSON.
        let stdout = b"Skill 'plan' generates slash command '/plan' which collides; skipping\n\n{\"source\":\"telegram\",\"hidden\":164,\"commands\":[{\"name\":\"help\",\"description\":\"Show available commands\"},{\"name\":\"restart\",\"description\":\"Gracefully restart the gateway\"}]}\n";
        let payload = validate_menu_payload(stdout).expect("valid payload");
        let v: serde_json::Value = serde_json::from_str(&payload).unwrap();
        let names: Vec<&str> = v["commands"]
            .as_array()
            .unwrap()
            .iter()
            .map(|e| e["name"].as_str().unwrap())
            .collect();
        assert_eq!(names, vec!["help", "restart"]);
        assert_eq!(v["hidden"].as_i64(), Some(164));
    }

    #[test]
    fn menu_payload_rejects_broken_builder_output() {
        // Empty / non-JSON / no commands / empty list / bad name shape → 503 →
        // the client falls back to the catalog menu.
        assert!(validate_menu_payload(b"").is_err());
        assert!(validate_menu_payload(b"not json at all").is_err());
        assert!(validate_menu_payload(b"{\"commands\":[]}" ).is_err());
        assert!(validate_menu_payload(b"{\"source\":\"telegram\",\"commands\":[{\"name\":\"Help\",\"description\":\"x\"}]}").is_err());
        assert!(validate_menu_payload(
            b"{\"source\":\"telegram\",\"commands\":[{\"name\":\"help\",\"description\":\"ok\"},{\"name\":\"weird-name\",\"description\":\"x\"}]}"
        ).is_err());
        // An entry without a description is a contract change, not a menu.
        assert!(validate_menu_payload(
            b"{\"source\":\"telegram\",\"commands\":[{\"name\":\"help\"}]}"
        ).is_err());
    }

    #[tokio::test]
    async fn menu_cache_serves_within_ttl_and_rebuilds_after_invalidate() {
        let cache = MenuCache::default();
        let builds = std::sync::atomic::AtomicUsize::new(0);
        let fetch = || {
            let n = builds.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            async move { Ok(format!("{{\"build\":{n}}}")) }
        };
        let a = cache.get(Duration::from_secs(300), fetch).await.unwrap();
        let b = cache.get(Duration::from_secs(300), fetch).await.unwrap();
        assert_eq!(a, b, "same cached payload");
        assert_eq!(builds.load(std::sync::atomic::Ordering::SeqCst), 1);

        // TTL expiry rebuilds.
        tokio::time::sleep(Duration::from_millis(5)).await;
        let c = cache.get(Duration::from_millis(1), fetch).await.unwrap();
        assert_eq!(c, "{\"build\":1}");

        // /update invalidation rebuilds even within the TTL.
        cache.invalidate();
        let d = cache.get(Duration::from_secs(300), fetch).await.unwrap();
        assert_eq!(d, "{\"build\":2}");
        // A failed build must not poison the cache with an error / stale entry.
        cache.invalidate();
        assert!(cache
            .get(Duration::from_secs(300), || async { Err("boom".to_string()) })
            .await
            .is_err());
        let e = cache.get(Duration::from_secs(300), fetch).await.unwrap();
        assert_eq!(e, "{\"build\":3}");
    }

    #[tokio::test]
    async fn menu_build_runs_hermes_own_builder_on_this_box() {
        // Parity guard on V's box (skipped where the checkout is absent):
        // the payload IS telegram_menu_commands' answer — priority order,
        // model/restart/update present, and the Telegram cap honoured.
        let root = crate::config::default_hermes_root();
        if !root.join("venv/bin/python3").is_file() {
            return;
        }
        let payload = build_menu_via_python(&root).await.expect("builder runs");
        let v: serde_json::Value = serde_json::from_str(&payload).unwrap();
        let names: Vec<&str> = v["commands"]
            .as_array()
            .unwrap()
            .iter()
            .map(|e| e["name"].as_str().unwrap())
            .collect();
        assert!(!names.is_empty() && names.len() <= 100, "Bot API cap");
        // The entries V reported missing from the app menu (C1 brief).
        // `/commands` is not among them any more: Hermes 1.0.0 folded the name
        // into `/help` (the retired-name table in hermes_cli/commands.py) and the
        // menu offers only what runs, so `/help` stands in its place. The menu is
        // Hermes' own: a name upstream retires is drift to record here, not a
        // defect to work around in the builder.
        for want in ["help", "model", "restart", "update", "approve", "deny"] {
            assert!(names.contains(&want), "menu must contain /{want}");
        }
        // Telegram's priority order: help, new, stop, status, … model (#8),
        // … restart (#10), update (#11) — indexes shift with config, so assert
        // the tier order (help before model before restart before update).
        let at = |n: &str| names.iter().position(|x| *x == n).unwrap();
        assert!(at("help") < at("model"));
        assert!(at("model") < at("restart"));
        assert!(at("restart") < at("update"));
        // Sanitized names only (the client inserts them verbatim after '/').
        assert!(names
            .iter()
            .all(|n| n.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_')));
    }

    // ── PF1-3a: ETag / If-None-Match ─────────────────────────────────────

    #[test]
    fn etag_is_strong_quoted_and_content_derived() {
        let a = etag_for(b"{\"menu\":[]}");
        assert_eq!(a, etag_for(b"{\"menu\":[]}"), "same bytes → same tag");
        assert_ne!(a, etag_for(b"{\"menu\":[1]}"), "different bytes → different tag");
        // 32 hex chars in double quotes, never a `W/` prefix (strong).
        let bytes = a.as_bytes();
        assert_eq!(bytes.len(), 34, "quoted 32-char tag: {a}");
        assert_eq!(bytes[0], b'"');
        assert_eq!(bytes[33], b'"');
        assert!(a[1..33]
            .bytes()
            .all(|c| c.is_ascii_hexdigit()),
            "hex only: {a}");
    }

    #[test]
    fn if_none_match_uses_weak_comparison_star_and_lists() {
        let etag = etag_for(b"body");
        let hit = |v: Option<&str>| {
            let mut h = HeaderMap::new();
            if let Some(v) = v {
                h.insert(
                    "if-none-match",
                    v.parse().expect("header value"),
                );
            }
            if_none_match_hit(&h, &etag)
        };
        // No header → 200, never a 304 without a validator.
        assert!(!hit(None));
        // Exact echo, and the RFC 9110 §13.1.2 weak comparison (W/ ignored).
        assert!(hit(Some(etag.as_str())));
        assert!(hit(Some(&format!("W/{etag}"))));
        // `*` matches any current representation; a list matches if any
        // member does; surrounding whitespace is tolerated.
        assert!(hit(Some("*")));
        assert!(hit(Some(&format!("\"stale\", {etag}"))));
        assert!(hit(Some(&format!("\"stale\", W/{etag} "))));
        // The weak prefix is case-sensitive (`%s"W/"` in RFC 9110 §8.3.1):
        // a malformed `w/` tag must not 304 — the client gets a full 200.
        // A stale validator must fall through to 200 with the full body —
        // including a weak-tagged stale one.
        assert!(!hit(Some("\"stale\"")));
        assert!(!hit(Some("W/\"stale\"")));
        assert!(!hit(Some("")));
        assert!(!hit(Some("* *")));
    }
}
