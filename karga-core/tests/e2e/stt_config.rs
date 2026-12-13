//! K50: dictation goes through karga-core.
//!
//! `GET /v1/stt/config` hands a signed, paired phone karga-core's own
//! `/dictation` base URL and a phone token (never a provider key). The phone
//! then posts audio to `/dictation/v1/stt`; karga-core forwards it to local
//! karga-whisper (streamed both ways) or to the user's OpenAI-compatible API
//! (one take, one `final` line). Both providers are fakes on loopback here.

use crate::common::*;
use axum::body::Body;
use axum::http::{HeaderMap, StatusCode};
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

const WHISPER_KEY: &str = "whisper-key-do-not-log";
const API_KEY: &str = "sk-api-key-do-not-log";

fn base_cfg(dictation: Option<crate::config::DictationConfig>) -> crate::config::Config {
    let sk = test_key(1);
    crate::config::Config {
        // router() binds its own ephemeral port, but the speech base_url is
        // derived from this bind — assert a real tailnet-style value below.
        bind: "100.64.0.25:8904".to_string(),
        upstream: "ws://127.0.0.1:9119/api/ws".to_string(),
        dashboard_token: TOKEN.to_string(),
        devices: vec![crate::config::DeviceEntry::Named {
            name: "phone".into(),
            key: pubkey_b64(&sk),
        }],
        idle_timeout_secs: 300,
        dictation,
        locale_file: PathBuf::from("/nonexistent-locale-en.yaml"),
        profile: "default".to_string(),
        bots: vec![],
        hermes_root: PathBuf::from("/nonexistent-hermes"),
        media: Default::default(),
        push: Default::default(),
        notifications: Default::default(),
    }
}

/// Writes the key and secret files a `[dictation]` section names, in a fresh private folder.
fn dictation_section(
    tag: &str,
    provider: crate::config::SpeechProvider,
    url: String,
    key: &str,
) -> crate::config::DictationConfig {
    let dir = std::env::temp_dir().join(format!("karga-e2e-dictation-{tag}-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let key_file = dir.join("speech.key");
    let secret_file = dir.join("dictation.secret");
    std::fs::write(&key_file, key).unwrap();
    std::fs::write(&secret_file, "5a".repeat(32)).unwrap();
    crate::config::DictationConfig {
        provider,
        url,
        model: "whisper-1".into(),
        key_file: Some(key_file),
        secret_file,
    }
}

async fn call(addr: SocketAddr, method: &str, path: &str, hdrs: &str, body: &[u8]) -> (u16, String) {
    let mut s = TcpStream::connect(addr).await.unwrap();
    let req = format!(
        "{method} {path} HTTP/1.1\r\nHost: qa\r\n{hdrs}Content-Length: {}\r\nConnection: close\r\n\r\n",
        body.len()
    );
    s.write_all(req.as_bytes()).await.unwrap();
    s.write_all(body).await.unwrap();
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).await.unwrap();
    let raw = String::from_utf8_lossy(&buf).to_string();
    let status = raw.split_whitespace().nth(1).unwrap().parse().unwrap();
    let body = raw.split_once("\r\n\r\n").map(|(_, b)| b).unwrap_or("").to_string();
    (status, decode_chunked(&body))
}

/// Joins an HTTP/1.1 chunked body; a plain body is returned as is.
fn decode_chunked(body: &str) -> String {
    let mut out = String::new();
    let mut rest = body;
    loop {
        let Some((size, after)) = rest.split_once("\r\n") else {
            return body.to_string();
        };
        let Ok(n) = usize::from_str_radix(size.trim(), 16) else {
            return body.to_string();
        };
        if n == 0 {
            return out;
        }
        out.push_str(&after[..n]);
        rest = &after[n + 2..];
    }
}

async fn signed_config(sk: &ed25519_dalek::SigningKey, addr: SocketAddr) -> (u16, String) {
    let nonce = fetch_nonce(addr).await;
    let h = format!(
        "x-karga-device: {}\r\nx-karga-nonce: {}\r\nx-karga-sig: {}\r\n",
        pubkey_b64(sk),
        nonce,
        sign_nonce(sk, &nonce)
    );
    call(addr, "GET", "/v1/stt/config", &h, b"").await
}

async fn phone_token(addr: SocketAddr) -> String {
    let (st, body) = signed_config(&test_key(1), addr).await;
    assert_eq!(st, 200, "{body}");
    let v: serde_json::Value = serde_json::from_str(&body).unwrap();
    v["token"].as_str().unwrap().to_string()
}

/// What a fake provider saw: the Authorization header and the body length.
type Seen = Arc<Mutex<Vec<(String, usize)>>>;
/// The query of each `/v1/stt` request the fake karga-whisper was sent, as `Uri::query` gives it (no `?`).
type Queries = Arc<Mutex<Vec<String>>>;

async fn serve(app: axum::Router) -> SocketAddr {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    addr
}

async fn fake_whisper(seen: Seen) -> SocketAddr {
    fake_whisper_asked(seen, Queries::default()).await
}

/// A fake karga-whisper: answers `/v1/stt` with one partial and a final naming the byte count.
async fn fake_whisper_asked(seen: Seen, queries: Queries) -> SocketAddr {
    let stt = {
        let seen = seen.clone();
        let queries = queries.clone();
        move |uri: axum::http::Uri, headers: HeaderMap, body: axum::body::Bytes| async move {
            let auth = headers.get("authorization").and_then(|v| v.to_str().ok()).unwrap_or("").to_string();
            seen.lock().unwrap().push((auth.clone(), body.len()));
            queries.lock().unwrap().push(uri.query().unwrap_or("").to_string());
            if auth != format!("Bearer {WHISPER_KEY}") {
                return (StatusCode::UNAUTHORIZED, String::new());
            }
            (
                StatusCode::OK,
                format!("{{\"partial\": \"he\"}}\n{{\"final\": \"heard {} bytes\"}}\n", body.len()),
            )
        }
    };
    let health = move |headers: HeaderMap| async move {
        let ok = headers.get("authorization").and_then(|v| v.to_str().ok()) == Some(&format!("Bearer {WHISPER_KEY}"));
        if ok { StatusCode::OK } else { StatusCode::UNAUTHORIZED }
    };
    serve(
        axum::Router::new()
            .route("/v1/stt", axum::routing::post(stt))
            .route("/health", axum::routing::get(health)),
    )
    .await
}

/// A fake OpenAI-compatible API: `/v1/audio/transcriptions` answers `{"text": …}`.
async fn fake_api(seen: Seen) -> SocketAddr {
    let route = move |headers: HeaderMap, body: Body| {
        let seen = seen.clone();
        async move {
            let bytes = axum::body::to_bytes(body, usize::MAX).await.unwrap();
            let auth = headers.get("authorization").and_then(|v| v.to_str().ok()).unwrap_or("").to_string();
            seen.lock().unwrap().push((auth, bytes.len()));
            let text = String::from_utf8_lossy(&bytes);
            assert!(text.contains("name=\"model\"\r\n\r\nwhisper-1"), "model field");
            assert!(text.contains("RIFF"), "a WAV is uploaded");
            axum::Json(serde_json::json!({"text": "  hello from the api  "}))
        }
    };
    serve(axum::Router::new().route("/v1/audio/transcriptions", axum::routing::post(route))).await
}

#[tokio::test]
async fn config_hands_the_phone_core_and_a_token_never_a_provider_key() {
    let seen = Seen::default();
    let whisper = fake_whisper(seen.clone()).await;
    let section = dictation_section("cfg", crate::config::SpeechProvider::Local, format!("http://{whisper}"), WHISPER_KEY);
    let sc = spawn_sidecar_full(base_cfg(Some(section))).await;
    let (st, body) = signed_config(&test_key(1), sc.addr).await;
    assert_eq!(st, 200, "{body}");
    let v: serde_json::Value = serde_json::from_str(&body).unwrap();
    assert_eq!(v["base_url"], "http://100.64.0.25:8904/dictation");
    assert!(v["token"].as_str().unwrap().starts_with("kd1."));
    assert!(!body.contains(WHISPER_KEY), "the provider key stays on the server");
}

#[tokio::test]
async fn local_takes_stream_through_to_karga_whisper_with_cores_key() {
    let seen = Seen::default();
    let whisper = fake_whisper(seen.clone()).await;
    let section = dictation_section("local", crate::config::SpeechProvider::Local, format!("http://{whisper}"), WHISPER_KEY);
    let sc = spawn_sidecar_full(base_cfg(Some(section))).await;
    let token = phone_token(sc.addr).await;
    let auth = format!("Authorization: Bearer {token}\r\nX-Karga-Take: take-1\r\n");

    let (st, body) = call(sc.addr, "POST", "/dictation/v1/stt", &auth, &[0u8; 640]).await;
    assert_eq!(st, 200, "{body}");
    assert_eq!(body, "{\"partial\": \"he\"}\n{\"final\": \"heard 640 bytes\"}\n");
    // karga-whisper saw core's key, never the phone's token.
    assert_eq!(seen.lock().unwrap().as_slice(), &[(format!("Bearer {WHISPER_KEY}"), 640)]);

    let (st, body) = call(sc.addr, "GET", "/dictation/health", &auth, b"").await;
    assert_eq!(st, 200, "{body}");
    assert!(body.contains("\"provider\":\"local\""), "{body}");
}

#[tokio::test]
async fn the_language_and_the_locale_hint_reach_karga_whisper_as_the_query() {
    let seen = Seen::default();
    let queries = Queries::default();
    let whisper = fake_whisper_asked(seen.clone(), queries.clone()).await;
    let section = dictation_section("language", crate::config::SpeechProvider::Local, format!("http://{whisper}"), WHISPER_KEY);
    let sc = spawn_sidecar_full(base_cfg(Some(section))).await;
    let token = phone_token(sc.addr).await;

    let cases: [(&str, &str); 5] = [
        // Auto, with the phone's locale as the hint (K75)
        ("X-Karga-Language: auto\r\nX-Karga-Language-Hint: EN-us\r\n", "language=auto&language_hint=en"),
        // A fixed language carries no hint
        ("X-Karga-Language: tr-TR\r\nX-Karga-Language-Hint: en\r\n", "language=tr"),
        // A hint alone still reaches the server's configured language setting
        ("X-Karga-Language-Hint: de\r\n", "language_hint=de"),
        // What is not a code is dropped in karga-core and never forwarded
        ("X-Karga-Language: klingon\r\nX-Karga-Language-Hint: e&x=1\r\n", ""),
        // No headers: the query karga-whisper had before
        ("", ""),
    ];
    for (headers, _) in cases {
        let auth = format!("Authorization: Bearer {token}\r\n{headers}");
        let (st, body) = call(sc.addr, "POST", "/dictation/v1/stt", &auth, &[0u8; 64]).await;
        assert_eq!(st, 200, "{headers:?}: {body}");
    }
    assert_eq!(queries.lock().unwrap().as_slice(), cases.map(|(_, query)| query.to_string()));
    // and every one of them was karga-core's own request, with its own key
    assert!(seen.lock().unwrap().iter().all(|(auth, _)| auth == &format!("Bearer {WHISPER_KEY}")));
}

#[tokio::test]
async fn api_takes_are_sent_once_and_answer_one_final() {
    let seen = Seen::default();
    let api = fake_api(seen.clone()).await;
    let section = dictation_section("api", crate::config::SpeechProvider::Api, format!("http://{api}/v1"), API_KEY);
    let sc = spawn_sidecar_full(base_cfg(Some(section))).await;
    let token = phone_token(sc.addr).await;
    let auth = format!("Authorization: Bearer {token}\r\n");

    let (st, body) = call(sc.addr, "POST", "/dictation/v1/stt", &auth, &[0u8; 3200]).await;
    assert_eq!(st, 200, "{body}");
    assert_eq!(body, "{\"final\":\"hello from the api\"}\n");
    let calls = seen.lock().unwrap().clone();
    assert_eq!(calls.len(), 1);
    assert_eq!(calls[0].0, format!("Bearer {API_KEY}"));

    // Health answers from configuration: no request reaches a paid API without a tap (K24).
    let (st, _) = call(sc.addr, "GET", "/dictation/health", &auth, b"").await;
    assert_eq!(st, 200);
    assert_eq!(seen.lock().unwrap().len(), 1, "health sent nothing to the API");
}

#[tokio::test]
async fn bad_or_revoked_tokens_get_401_and_reach_no_provider() {
    let seen = Seen::default();
    let whisper = fake_whisper(seen.clone()).await;
    let section = dictation_section("auth", crate::config::SpeechProvider::Local, format!("http://{whisper}"), WHISPER_KEY);
    let sc = spawn_sidecar_full(base_cfg(Some(section.clone()))).await;
    let token = phone_token(sc.addr).await;

    for hdr in [
        String::new(),
        "Authorization: Bearer nope\r\n".to_string(),
        format!("Authorization: Bearer {WHISPER_KEY}\r\n"),
        format!("Authorization: Bearer {}x\r\n", &token[..token.len() - 1]),
    ] {
        let (st, _) = call(sc.addr, "POST", "/dictation/v1/stt", &hdr, &[0u8; 64]).await;
        assert_eq!(st, 401, "{hdr:?}");
    }
    // The same token on a server where this phone is no longer paired: revoked.
    let mut unpaired = base_cfg(Some(section));
    unpaired.devices.clear();
    let other = spawn_sidecar_full(unpaired).await;
    let hdr = format!("Authorization: Bearer {token}\r\n");
    assert_eq!(call(other.addr, "POST", "/dictation/v1/stt", &hdr, &[0u8; 64]).await.0, 401);
    assert!(seen.lock().unwrap().is_empty(), "no refused request reached karga-whisper");
}

#[tokio::test]
async fn a_stopped_karga_whisper_is_a_502_and_unhealthy() {
    // Bind and drop: nothing listens on this port.
    let port = TcpListener::bind("127.0.0.1:0").await.unwrap().local_addr().unwrap().port();
    let section = dictation_section("down", crate::config::SpeechProvider::Local, format!("http://127.0.0.1:{port}"), WHISPER_KEY);
    let sc = spawn_sidecar_full(base_cfg(Some(section))).await;
    let token = phone_token(sc.addr).await;
    let hdr = format!("Authorization: Bearer {token}\r\n");
    assert_eq!(call(sc.addr, "POST", "/dictation/v1/stt", &hdr, &[0u8; 64]).await.0, 502);
    assert_eq!(call(sc.addr, "GET", "/dictation/health", &hdr, b"").await.0, 503);
}

#[tokio::test]
async fn unsigned_unpaired_and_replayed_config_requests_are_rejected() {
    let sk = test_key(1);
    let outsider = test_key(9);
    let section = dictation_section("cfg-auth", crate::config::SpeechProvider::Api, "https://api.example.com/v1".into(), API_KEY);
    let sc = spawn_sidecar_full(base_cfg(Some(section))).await;

    assert_eq!(call(sc.addr, "GET", "/v1/stt/config", "", b"").await.0, 401, "unsigned");
    let garbage = "x-karga-device: a\r\nx-karga-nonce: b\r\nx-karga-sig: c\r\n";
    assert_eq!(call(sc.addr, "GET", "/v1/stt/config", garbage, b"").await.0, 401, "garbage headers");
    assert_eq!(signed_config(&outsider, sc.addr).await.0, 401, "unpaired device");

    // Nonce is single-use: replaying a valid signature fails.
    let nonce = fetch_nonce(sc.addr).await;
    let h = format!(
        "x-karga-device: {}\r\nx-karga-nonce: {}\r\nx-karga-sig: {}\r\n",
        pubkey_b64(&sk),
        nonce,
        sign_nonce(&sk, &nonce)
    );
    assert_eq!(call(sc.addr, "GET", "/v1/stt/config", &h, b"").await.0, 200);
    assert_eq!(call(sc.addr, "GET", "/v1/stt/config", &h, b"").await.0, 401, "replay");
}

#[tokio::test]
async fn no_dictation_is_404_after_auth_and_401_before() {
    let sc = spawn_sidecar_full(base_cfg(None)).await;
    assert_eq!(signed_config(&test_key(1), sc.addr).await.0, 404, "no [dictation]");
    // Strangers cannot probe whether dictation exists.
    assert_eq!(call(sc.addr, "GET", "/v1/stt/config", "", b"").await.0, 401);
    let hdr = "Authorization: Bearer kd1.x.00\r\n";
    assert_eq!(call(sc.addr, "POST", "/dictation/v1/stt", hdr, b"").await.0, 404);
}

#[tokio::test]
async fn a_broken_dictation_setup_turns_dictation_off_not_chat() {
    let mut section = dictation_section("broken", crate::config::SpeechProvider::Local, "http://127.0.0.1:8905".into(), WHISPER_KEY);
    section.secret_file = PathBuf::from("/nonexistent/dictation.secret");
    let sc = spawn_sidecar_full(base_cfg(Some(section))).await;
    assert_eq!(call(sc.addr, "GET", "/health", "", b"").await.0, 200, "the bridge is up");
    assert_eq!(signed_config(&test_key(1), sc.addr).await.0, 404, "dictation is off");
}
