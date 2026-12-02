//! Dictation through karga-core (K50).
//!
//! The phone sends audio only to its paired karga-core. Core forwards it to the
//! provider the user chose in `karga setup`:
//!
//! - **local**: karga-whisper on loopback. The phone's stream is passed through
//!   verbatim, so partials keep arriving while the user speaks.
//! - **api**: the user's OpenAI-compatible transcription API. Core collects the
//!   take, wraps it in a WAV and sends it once; the phone gets one `final` line.
//!
//! The phone speaks one contract in both cases, served under `/dictation`:
//! `POST /dictation/v1/stt` (raw PCM16 mono 16 kHz in, NDJSON `partial`/`final`/
//! `error` out) and `GET /dictation/health`. `GET /v1/stt/config` hands a signed,
//! paired phone that base URL and a phone token. The token is bound to the
//! device's public key with an HMAC, so unpairing a phone revokes its token. Provider
//! keys never leave this process (K50).

use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

use anyhow::{bail, Context, Result};
use axum::body::Body;
use axum::extract::{ConnectInfo, State};
use axum::http::{header, HeaderMap, HeaderValue, StatusCode};
use axum::response::{IntoResponse, Response};
use http_body_util::BodyExt;
use std::net::SocketAddr;
use zeroize::Zeroizing;

use crate::config::{DictationConfig, SpeechProvider};
use crate::proxy::AppState;
use crate::settings::Endpoint;

use super::transcribe::{transcribe, TranscribeRequest, MAX_UPLOAD_BYTES};

/// The path prefix the phone is given as its speech base URL.
pub const PREFIX: &str = "/dictation";
/// Token format version; the HMAC input starts with the same label.
/// F25.06: the phone's dictation language, "auto" or a Whisper code; forwarded to the provider.
pub const LANGUAGE_HEADER: &str = "x-karga-language";
/// 2026-12-02 (K75): the phone's locale, a Whisper code. Forwarded to karga-whisper beside the
/// language, as a hint for a take that has not detected its own yet. The speech API path has no
/// such field, so it is read there and not sent.
pub const LANGUAGE_HINT_HEADER: &str = "x-karga-language-hint";

/// A language code the providers understand: "auto", or 2-3 lowercase letters (region tags trimmed).
pub fn language_from(headers: &HeaderMap) -> Option<String> {
    code_from(headers.get(LANGUAGE_HEADER))
}

/// The hint, validated like [language_from]. "auto" is no hint and reads as none.
pub fn language_hint_from(headers: &HeaderMap) -> Option<String> {
    code_from(headers.get(LANGUAGE_HINT_HEADER)).filter(|code| code != "auto")
}

fn code_from(value: Option<&HeaderValue>) -> Option<String> {
    let raw = value?.to_str().ok()?.trim().to_ascii_lowercase();
    let code = raw.split(['-', '_']).next()?.to_string();
    (code == "auto" || ((2..=3).contains(&code.len()) && code.bytes().all(|b| b.is_ascii_lowercase()))).then_some(code)
}

const TOKEN_PREFIX: &str = "kd1.";
const TOKEN_LABEL: &[u8] = b"karga-dictation-v1\0";
/// The phone's take id header, passed through to karga-whisper for its log.
const TAKE_HEADER: &str = "x-karga-take";
/// The name the app sent until 2026-11-26, so every take logged `take=None`.
const LEGACY_TAKE_HEADER: &str = "x-vexline-take";
/// Connecting to local karga-whisper on loopback either works quickly or not at all.
const LOCAL_CONNECT_TIMEOUT: Duration = Duration::from_secs(3);
/// Whole-call budget for one API transcription (upload, decode, answer).
const API_TIMEOUT: Duration = Duration::from_secs(120);
const NDJSON: &str = "application/x-ndjson";

/// Dictation as this server runs it: the provider, its key and the phone-token secret.
pub struct Dictation {
    provider: SpeechProvider,
    endpoint: Endpoint,
    /// local: `host:port` of karga-whisper on loopback.
    local_authority: String,
    key: Zeroizing<String>,
    secret: ring::hmac::Key,
}

impl std::fmt::Debug for Dictation {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        // Never the key or the secret.
        f.debug_struct("Dictation")
            .field("provider", &self.provider)
            .field("url", &self.endpoint.url)
            .finish_non_exhaustive()
    }
}

impl Dictation {
    /// Reads the key and the secret named by `[dictation]`. A missing or unreadable file stops the
    /// server at boot, with the file's path and never its contents.
    pub fn load(cfg: &DictationConfig) -> Result<Self> {
        cfg.validate()?;
        let key = match &cfg.key_file {
            Some(path) => read_secret_text(path)?,
            None => Zeroizing::new(String::new()),
        };
        if cfg.provider == SpeechProvider::Local && key.is_empty() {
            bail!("[dictation] local needs key_file: karga-whisper refuses requests without its token");
        }
        let raw = read_secret_text(&cfg.secret_file)?;
        let bytes = Zeroizing::new(decode_hex(raw.trim()).with_context(|| {
            format!("{} must hold 64 hex characters", cfg.secret_file.display())
        })?);
        if bytes.len() != 32 {
            bail!("{} must hold 64 hex characters", cfg.secret_file.display());
        }
        Ok(Self::new(cfg, key, &bytes))
    }

    fn new(cfg: &DictationConfig, key: Zeroizing<String>, secret: &[u8]) -> Self {
        let local_authority = url::Url::parse(&cfg.url)
            .ok()
            .and_then(|u| Some(format!("{}:{}", u.host_str()?, u.port_or_known_default()?)))
            .unwrap_or_default();
        Self {
            provider: cfg.provider,
            endpoint: Endpoint {
                url: cfg.url.trim_end_matches('/').to_string(),
                model: cfg.model.clone(),
            },
            local_authority,
            key,
            secret: ring::hmac::Key::new(ring::hmac::HMAC_SHA256, secret),
        }
    }

    pub fn provider(&self) -> SpeechProvider {
        self.provider
    }

    /// The token a paired phone presents as `Authorization: Bearer`. Bound to the device's public
    /// key (the base64 text the handshake's `X-Karga-Device` carries).
    pub fn phone_token(&self, device: &str) -> String {
        let tag = ring::hmac::sign(&self.secret, &[TOKEN_LABEL, device.as_bytes()].concat());
        format!("{TOKEN_PREFIX}{device}.{}", encode_hex(tag.as_ref()))
    }

    /// The device a token was minted for, when the token is genuine and the device is still paired.
    pub fn verify(&self, token: &str, paired: impl Fn(&str) -> bool) -> Option<String> {
        let rest = token.strip_prefix(TOKEN_PREFIX)?;
        let (device, mac) = rest.rsplit_once('.')?;
        let mac = decode_hex(mac).ok()?;
        ring::hmac::verify(&self.secret, &[TOKEN_LABEL, device.as_bytes()].concat(), &mac).ok()?;
        paired(device).then(|| device.to_string())
    }
}

fn read_secret_text(path: &Path) -> Result<Zeroizing<String>> {
    let text = std::fs::read_to_string(path)
        .with_context(|| format!("reading {}", path.display()))?;
    Ok(Zeroizing::new(text.trim().to_string()))
}

fn encode_hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn decode_hex(text: &str) -> Result<Vec<u8>> {
    if text.len() % 2 != 0 || !text.bytes().all(|b| b.is_ascii_hexdigit()) {
        bail!("not hex");
    }
    (0..text.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&text[i..i + 2], 16).map_err(Into::into))
        .collect()
}

/// Wraps raw PCM16 mono 16 kHz in a WAV header, as the API path sends it.
pub fn wav_from_pcm(pcm: &[u8]) -> Vec<u8> {
    let data_len = pcm.len() as u32;
    let mut v = Vec::with_capacity(44 + pcm.len());
    v.extend_from_slice(b"RIFF");
    v.extend_from_slice(&(36 + data_len).to_le_bytes());
    v.extend_from_slice(b"WAVEfmt ");
    v.extend_from_slice(&16u32.to_le_bytes());
    v.extend_from_slice(&1u16.to_le_bytes()); // PCM
    v.extend_from_slice(&1u16.to_le_bytes()); // mono
    v.extend_from_slice(&16_000u32.to_le_bytes());
    v.extend_from_slice(&32_000u32.to_le_bytes());
    v.extend_from_slice(&2u16.to_le_bytes());
    v.extend_from_slice(&16u16.to_le_bytes());
    v.extend_from_slice(b"data");
    v.extend_from_slice(&data_len.to_le_bytes());
    v.extend_from_slice(pcm);
    v
}

/// The device behind a request's bearer token, or the response that refuses it. Rate limits use the
/// chat handshake's budget, and every refusal is 401 with no detail.
fn admit(state: &AppState, addr: SocketAddr, headers: &HeaderMap) -> Result<(Arc<Dictation>, String), Response> {
    if !state.limits.ws.check(addr.ip()) {
        state.metrics.rate_limited_ws();
        return Err(StatusCode::TOO_MANY_REQUESTS.into_response());
    }
    let Some(dictation) = state.dictation.clone() else {
        return Err(StatusCode::NOT_FOUND.into_response());
    };
    let token = headers
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.strip_prefix("Bearer "))
        .unwrap_or_default();
    let devices = state.devices.current();
    match dictation.verify(token, |device| is_paired(&devices, device)) {
        Some(device) => Ok((dictation, device)),
        None => {
            tracing::warn!(ip = %addr.ip(), path = "/dictation", "dictation request rejected");
            Err(StatusCode::UNAUTHORIZED.into_response())
        }
    }
}

/// Whether `device_b64` (standard base64 of an Ed25519 key) is one of the paired keys.
fn is_paired(devices: &[ed25519_dalek::VerifyingKey], device_b64: &str) -> bool {
    use base64::Engine;
    let Ok(raw) = base64::engine::general_purpose::STANDARD.decode(device_b64) else {
        return false;
    };
    devices.iter().any(|key| key.as_bytes().as_slice() == raw.as_slice())
}

fn ndjson_line(key: &str, text: &str) -> Response {
    let mut line = serde_json::json!({ key: text }).to_string();
    line.push('\n');
    ([(header::CONTENT_TYPE, NDJSON)], line).into_response()
}

/// `POST /dictation/v1/stt`
pub async fn stt(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    body: Body,
) -> Response {
    let (dictation, _device) = match admit(&state, addr, &headers) {
        Ok(admitted) => admitted,
        Err(refused) => return refused,
    };
    // Phones built before 2026-11-26 send the old name; both are the same id.
    let take = headers.get(TAKE_HEADER).or_else(|| headers.get(LEGACY_TAKE_HEADER)).cloned();
    // The take id is logged; audio and text never are.
    tracing::info!(take = ?take.as_ref().and_then(|t| t.to_str().ok()), provider = ?dictation.provider, "dictation take");
    let language = language_from(&headers);
    // A fixed language needs no hint: karga-whisper would only ignore it there.
    let hint = language_hint_from(&headers).filter(|_| language.as_deref().unwrap_or("auto") == "auto");
    match dictation.provider {
        SpeechProvider::Local => local_stream(&dictation, take, language, hint, body).await,
        SpeechProvider::Api => api_take(&dictation, language, body).await,
    }
}

/// `POST /dictation/v1/cleanup` (K07): `{"text": …, "session_id"?: …}` → `{"text": cleaned}`, or 502 when
/// Hermes could not clean it up (the phone then keeps the raw transcript as "Not refined"). The same phone
/// token as audio. Text is never logged.
pub async fn cleanup(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    if let Err(refused) = admit(&state, addr, &headers) {
        return refused;
    }
    let Ok(request) = serde_json::from_slice::<serde_json::Value>(&body) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let Some(text) = request["text"].as_str() else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    if text.chars().count() > super::cleanup::MAX_INPUT_CHARS {
        return StatusCode::PAYLOAD_TOO_LARGE.into_response();
    }
    let started = std::time::Instant::now();
    match super::cleanup::refine(&state.cfg.upstream_url(), text, request["session_id"].as_str()).await {
        Ok(cleaned) => {
            tracing::info!(ms = started.elapsed().as_millis() as u64, words = text.split_whitespace().count(), "dictation cleaned up");
            axum::Json(serde_json::json!({ "text": cleaned })).into_response()
        }
        Err(e) => {
            tracing::warn!(ms = started.elapsed().as_millis() as u64, "dictation clean-up failed: {e:#}");
            StatusCode::BAD_GATEWAY.into_response()
        }
    }
}

/// Passes the phone's stream to karga-whisper and its NDJSON answer back, both unbuffered.
async fn local_stream(
    dictation: &Dictation,
    take: Option<HeaderValue>,
    language: Option<String>,
    hint: Option<String>,
    body: Body,
) -> Response {
    let connect = tokio::net::TcpStream::connect(&dictation.local_authority);
    let stream = match tokio::time::timeout(LOCAL_CONNECT_TIMEOUT, connect).await {
        Ok(Ok(stream)) => stream,
        _ => {
            tracing::warn!("karga-whisper is not answering on {}", dictation.local_authority);
            return StatusCode::BAD_GATEWAY.into_response();
        }
    };
    let (mut sender, conn) =
        match hyper::client::conn::http1::handshake(hyper_util::rt::TokioIo::new(stream)).await {
            Ok(pair) => pair,
            Err(_) => return StatusCode::BAD_GATEWAY.into_response(),
        };
    tokio::spawn(async move {
        let _ = conn.await;
    });
    // karga-whisper takes the language as ?language= (auto detects once per take) and the
    // phone's locale as ?language_hint= (K75). Both are validated codes, never free text.
    let mut query = String::new();
    for (name, value) in [("language", language), ("language_hint", hint)].into_iter().filter_map(|(n, v)| v.map(|v| (n, v))) {
        query.push(if query.is_empty() { '?' } else { '&' });
        query.push_str(name);
        query.push('=');
        query.push_str(&value);
    }
    let mut request = hyper::Request::post(format!("{}/v1/stt{query}", base_path(&dictation.endpoint.url)))
        .header(header::HOST, dictation.local_authority.as_str())
        .header(header::CONTENT_TYPE, "application/octet-stream")
        .header(header::AUTHORIZATION, format!("Bearer {}", dictation.key.as_str()));
    if let Some(take) = take {
        request = request.header(TAKE_HEADER, take);
    }
    let Ok(request) = request.body(body) else {
        return StatusCode::BAD_GATEWAY.into_response();
    };
    match sender.send_request(request).await {
        Ok(upstream) => {
            let status = upstream.status();
            if status == StatusCode::UNAUTHORIZED {
                // The phone's token was fine; core's key for karga-whisper is not. Never a 401 to the phone.
                tracing::warn!("karga-whisper refused karga-core's token; run karga setup to repair dictation");
                return StatusCode::BAD_GATEWAY.into_response();
            }
            let mut response = Response::builder().status(status);
            for name in [header::CONTENT_TYPE, header::RETRY_AFTER] {
                if let Some(value) = upstream.headers().get(&name) {
                    response = response.header(name, value);
                }
            }
            response
                .body(Body::new(upstream.into_body()))
                .unwrap_or_else(|_| StatusCode::BAD_GATEWAY.into_response())
        }
        Err(_) => StatusCode::BAD_GATEWAY.into_response(),
    }
}

/// Collects one take (bounded), sends it to the user's API once, and answers with one line.
async fn api_take(dictation: &Dictation, language: Option<String>, body: Body) -> Response {
    let limit = MAX_UPLOAD_BYTES - 44;
    let pcm = match http_body_util::Limited::new(body, limit).collect().await {
        Ok(collected) => collected.to_bytes(),
        Err(_) => return ndjson_line("error", "The recording is too long for one take."),
    };
    if pcm.is_empty() {
        return ndjson_line("error", "No audio arrived.");
    }
    let wav = wav_from_pcm(&pcm);
    let request = TranscribeRequest {
        endpoint: &dictation.endpoint,
        api_key: dictation.key.as_str(),
        wav: &wav,
        // the OpenAI audio API detects when no language is sent
        language: language.as_deref().filter(|l| *l != "auto"),
    };
    match transcribe(request, API_TIMEOUT).await {
        Ok(text) => ndjson_line("final", text.trim()),
        Err(failure) => {
            tracing::warn!(%failure, "speech API call failed");
            ndjson_line("error", &failure.to_string())
        }
    }
}

/// `GET /dictation/health`: local asks karga-whisper; api answers from configuration alone, because
/// a request to a paid API needs the user's explicit tap (K24).
pub async fn health(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Response {
    let (dictation, _) = match admit(&state, addr, &headers) {
        Ok(admitted) => admitted,
        Err(refused) => return refused,
    };
    let ready = match dictation.provider {
        SpeechProvider::Api => true,
        SpeechProvider::Local => local_health(&dictation).await,
    };
    let body = serde_json::json!({ "ok": ready, "provider": dictation.provider });
    let status = if ready { StatusCode::OK } else { StatusCode::SERVICE_UNAVAILABLE };
    (status, axum::Json(body)).into_response()
}

/// `GET /dictation/v1/info` (F25.05): where speech runs and the model, with its measured indicators when it is a
/// catalogued local model (K52). Nothing secret: no URL path, key or token.
pub async fn info(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Response {
    let (dictation, _) = match admit(&state, addr, &headers) {
        Ok(admitted) => admitted,
        Err(refused) => return refused,
    };
    let mut body = serde_json::json!({ "provider": dictation.provider, "model": dictation.endpoint.model });
    match dictation.provider {
        SpeechProvider::Local => {
            if let Some(m) = super::local::model(&dictation.endpoint.model) {
                body["role"] = m.role.into();
                body["speed_dots"] = m.speed_dots.into();
                body["accuracy_dots"] = m.accuracy_dots.into();
                body["speed_x"] = m.speed_x.into();
            }
        }
        SpeechProvider::Api => {
            body["host"] = url::Url::parse(&dictation.endpoint.url)
                .ok()
                .and_then(|u| u.host_str().map(str::to_owned))
                .unwrap_or_default()
                .into();
        }
    }
    axum::Json(body).into_response()
}

async fn local_health(dictation: &Dictation) -> bool {
    let call = async {
        let stream = tokio::net::TcpStream::connect(&dictation.local_authority).await.ok()?;
        let (mut sender, conn) =
            hyper::client::conn::http1::handshake(hyper_util::rt::TokioIo::new(stream)).await.ok()?;
        tokio::spawn(async move {
            let _ = conn.await;
        });
        let request = hyper::Request::get(format!("{}/health", base_path(&dictation.endpoint.url)))
            .header(header::HOST, dictation.local_authority.as_str())
            .header(header::AUTHORIZATION, format!("Bearer {}", dictation.key.as_str()))
            .body(http_body_util::Empty::<axum::body::Bytes>::new())
            .ok()?;
        Some(sender.send_request(request).await.ok()?.status())
    };
    matches!(tokio::time::timeout(LOCAL_CONNECT_TIMEOUT, call).await, Ok(Some(StatusCode::OK)))
}

/// The path part of a base URL, without a trailing slash (`http://h:1/x/` → `/x`).
fn base_path(url: &str) -> String {
    url::Url::parse(url)
        .map(|u| u.path().trim_end_matches('/').to_string())
        .unwrap_or_default()
}

#[cfg(test)]
mod language_tests {
    use super::*;

    #[test]
    fn the_language_header_is_a_code_or_auto_and_nothing_else() {
        let with = |v: &str| {
            let mut h = HeaderMap::new();
            h.insert(LANGUAGE_HEADER, v.parse().unwrap());
            language_from(&h)
        };
        assert_eq!(with("auto").as_deref(), Some("auto"));
        assert_eq!(with("tr-TR").as_deref(), Some("tr"));
        assert_eq!(with("EN").as_deref(), Some("en"));
        assert_eq!(with("klingon"), None);
        assert_eq!(with("e&x=1"), None);
        assert_eq!(language_from(&HeaderMap::new()), None);
    }

    #[test]
    fn the_language_hint_is_validated_the_same_way_and_auto_is_no_hint() {
        let hint = |v: &str| {
            let mut h = HeaderMap::new();
            h.insert(LANGUAGE_HINT_HEADER, v.parse().unwrap());
            language_hint_from(&h)
        };
        assert_eq!(hint("en").as_deref(), Some("en"));
        assert_eq!(hint(" de-DE ").as_deref(), Some("de"));
        assert_eq!(hint("TR").as_deref(), Some("tr"));
        assert_eq!(hint("yue").as_deref(), Some("yue"));
        // what could reach a URL or a provider is refused before that
        for junk in ["auto", "klingon", "e&x=1", "e?y=2", "en/../../x", "", "e n"] {
            assert_eq!(hint(junk), None, "{junk:?}");
        }
        assert_eq!(language_hint_from(&HeaderMap::new()), None);
        // the two headers are read apart: a hint is not a language and the other way round
        let mut h = HeaderMap::new();
        h.insert(LANGUAGE_HINT_HEADER, "en".parse().unwrap());
        assert_eq!(language_from(&h), None);
        h = HeaderMap::new();
        h.insert(LANGUAGE_HEADER, "en".parse().unwrap());
        assert_eq!(language_hint_from(&h), None);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;

    fn cfg(provider: SpeechProvider, url: &str) -> DictationConfig {
        DictationConfig {
            provider,
            url: url.into(),
            model: "whisper-1".into(),
            key_file: None,
            secret_file: PathBuf::from("/unused"),
        }
    }

    fn dictation() -> Dictation {
        Dictation::new(
            &cfg(SpeechProvider::Local, "http://127.0.0.1:8905"),
            Zeroizing::new("whisper-token".into()),
            &[7u8; 32],
        )
    }

    #[test]
    fn a_phone_token_verifies_for_its_own_paired_device_only() {
        let d = dictation();
        let token = d.phone_token("pixel.9");
        assert!(token.starts_with("kd1.pixel.9."));
        assert_eq!(d.verify(&token, |_| true).as_deref(), Some("pixel.9"));
        // Unpairing revokes: the same token stops working.
        assert_eq!(d.verify(&token, |_| false), None);
        // Another device's name with this MAC fails.
        let forged = token.replace("pixel.9", "fold");
        assert_eq!(d.verify(&forged, |_| true), None);
        // A token from another server's secret fails.
        let other = Dictation::new(
            &cfg(SpeechProvider::Local, "http://127.0.0.1:8905"),
            Zeroizing::new("t".into()),
            &[8u8; 32],
        );
        assert_eq!(d.verify(&other.phone_token("pixel.9"), |_| true), None);
        for junk in ["", "kd1.", "kd1.x", "kd1.x.zz", "Bearer x", "kd2.pixel.9.00"] {
            assert_eq!(d.verify(junk, |_| true), None, "{junk:?}");
        }
    }

    #[test]
    fn only_paired_keys_pass() {
        use base64::Engine;
        let key = ed25519_dalek::SigningKey::from_bytes(&[3u8; 32]).verifying_key();
        let b64 = base64::engine::general_purpose::STANDARD.encode(key.as_bytes());
        assert!(is_paired(&[key], &b64));
        assert!(!is_paired(&[], &b64));
        assert!(!is_paired(&[key], "not base64!"));
    }

    #[test]
    fn debug_output_names_no_key() {
        let shown = format!("{:?}", dictation());
        assert!(!shown.contains("whisper-token"));
        assert!(shown.contains("127.0.0.1:8905"));
    }

    #[test]
    fn local_authority_and_base_path_come_from_the_url() {
        let d = Dictation::new(
            &cfg(SpeechProvider::Local, "http://127.0.0.1:8905/"),
            Zeroizing::new("t".into()),
            &[1u8; 32],
        );
        assert_eq!(d.local_authority, "127.0.0.1:8905");
        assert_eq!(base_path("http://127.0.0.1:8905/"), "");
        assert_eq!(base_path("http://127.0.0.1:8905/whisper/"), "/whisper");
    }

    #[test]
    fn wav_from_pcm_wraps_16k_mono_pcm16() {
        let wav = wav_from_pcm(&[1, 2, 3, 4]);
        assert_eq!(&wav[0..4], b"RIFF");
        assert_eq!(u32::from_le_bytes(wav[24..28].try_into().unwrap()), 16_000);
        assert_eq!(u32::from_le_bytes(wav[40..44].try_into().unwrap()), 4);
        assert_eq!(&wav[44..], &[1, 2, 3, 4]);
    }

    #[test]
    fn load_reads_key_and_secret_files_and_refuses_bad_ones() {
        let dir = std::env::temp_dir().join(format!("karga-dictation-load-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let secret = dir.join("dictation.secret");
        let key = dir.join("speech.key");
        std::fs::write(&secret, format!("{}\n", "ab".repeat(32))).unwrap();
        std::fs::write(&key, "whisper-token\n").unwrap();
        let mut c = cfg(SpeechProvider::Local, "http://127.0.0.1:8905");
        c.secret_file = secret.clone();
        c.key_file = Some(key.clone());
        let d = Dictation::load(&c).unwrap();
        assert_eq!(d.key.as_str(), "whisper-token");
        // Local without a key is refused: karga-whisper always wants its token.
        c.key_file = None;
        assert!(Dictation::load(&c).is_err());
        // A short secret is refused, and the error names the file, never the contents.
        c.key_file = Some(key);
        std::fs::write(&secret, "abcd").unwrap();
        let err = format!("{:#}", Dictation::load(&c).unwrap_err());
        assert!(err.contains("dictation.secret") && !err.contains("abcd"), "{err}");
        std::fs::remove_dir_all(dir).unwrap();
    }
}
