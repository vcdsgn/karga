//! OpenAI-compatible audio transcription client (S4, server plan §7).
//!
//! `POST {base}/audio/transcriptions` as multipart/form-data with one WAV
//! `file`, a `model`, optional `language` and `response_format=json`.
//!
//! Policy:
//! - Only an explicit user action may call [`transcribe`]; nothing here probes
//!   automatically. The caller owns consent (brief K24).
//! - HTTPS for any host; plain HTTP only for loopback (defense in depth — the
//!   settings validator enforces the same rule).
//! - No redirects are followed, no automatic retries (each call may cost money),
//!   bounded request and response sizes, one overall timeout.
//! - Provider response bodies are never copied into errors or logs, and the API
//!   key is never formatted into a value that can escape this module.

use std::{sync::Arc, time::Duration};

use http_body_util::{BodyExt, Full, Limited};
use hyper::{
    body::Bytes,
    header::{AUTHORIZATION, CONTENT_TYPE, HOST},
    Method, Request, StatusCode,
};
use hyper_util::rt::TokioIo;
use serde::Deserialize;
use tokio::net::TcpStream;
use tokio_rustls::TlsConnector;
use url::Url;

use crate::settings::Endpoint;

/// Largest WAV upload accepted (matches karga-whisper's 15 minute cap).
pub const MAX_UPLOAD_BYTES: usize = 900 * 16_000 * 2 + 4096;
/// Largest JSON response read from a provider.
pub const MAX_RESPONSE_BYTES: usize = 1024 * 1024;
/// Whole-call budget: connect, upload, provider decode, response.
pub const DEFAULT_TIMEOUT: Duration = Duration::from_secs(120);

/// One transcription request. The key is borrowed, never stored or cloned here.
pub struct TranscribeRequest<'a> {
    pub endpoint: &'a Endpoint,
    pub api_key: &'a str,
    pub wav: &'a [u8],
    pub language: Option<&'a str>,
}

/// Why a call did not produce text. Variants are deliberately content-free.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Failure {
    /// 401 or 403: the key or account is not accepted.
    Unauthorized,
    /// 429: rate limited or quota exhausted.
    RateLimited,
    /// 404: the base URL has no audio transcription route.
    RouteMissing,
    /// 415: the provider does not accept this audio format.
    AudioUnsupported,
    /// 400/422: the provider rejected the request (model, options or audio).
    Rejected,
    /// 5xx: provider-side transient failure. Retrying is the user's choice.
    Transient,
    /// 3xx: a redirect was returned and deliberately not followed.
    Redirect,
    /// Any other HTTP status.
    UnexpectedStatus(u16),
    /// 200 with a body that is not `{"text": string}`.
    Malformed,
    /// Upload or response exceeded its bound.
    TooLarge,
    /// The overall budget elapsed.
    Timeout,
    /// Connection, TLS or I/O failure. The cause is not exposed.
    Transport,
    /// The endpoint or credential cannot be sent safely.
    Invalid,
}

impl std::fmt::Display for Failure {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::Unauthorized => "The provider did not accept this key (401/403).",
            Self::RateLimited => "The provider is rate limiting or out of quota (429).",
            Self::RouteMissing => "No audio transcription route at this URL (404).",
            Self::AudioUnsupported => "The provider does not accept this audio format (415).",
            Self::Rejected => "The provider rejected the request (400/422).",
            Self::Transient => "The provider had a temporary failure (5xx). Try again later.",
            Self::Redirect => "The provider redirected; Karga does not follow redirects.",
            Self::UnexpectedStatus(_) => "The provider returned an unexpected status.",
            Self::Malformed => "The provider response was not a transcript.",
            Self::TooLarge => "The audio or the provider response is too large.",
            Self::Timeout => "The provider did not answer in time.",
            Self::Transport => "Could not reach the provider securely.",
            Self::Invalid => "The endpoint or key cannot be used safely.",
        })
    }
}

#[derive(Deserialize)]
struct TranscriptionBody {
    text: String,
}

/// Transcribe one WAV with an explicit user action. Errors never include the
/// provider body or the key.
pub async fn transcribe(req: TranscribeRequest<'_>, timeout: Duration) -> Result<String, Failure> {
    if req.wav.len() > MAX_UPLOAD_BYTES {
        return Err(Failure::TooLarge);
    }
    let url = crate::settings::endpoint_url(&req.endpoint.url).map_err(|_| Failure::Invalid)?;
    let target = Target::from_url(&url)?;
    let (boundary, body) = multipart(req.endpoint.model.as_str(), req.language, req.wav)?;
    let call = send(target, req.api_key, boundary, body);
    match tokio::time::timeout(timeout, call).await {
        Ok(result) => result,
        Err(_) => Err(Failure::Timeout),
    }
}

/// Builds the multipart body. The boundary is random and checked against the audio.
fn multipart(model: &str, language: Option<&str>, wav: &[u8]) -> Result<(String, Vec<u8>), Failure> {
    let mut seed = [0u8; 12];
    getrandom::getrandom(&mut seed).map_err(|_| Failure::Invalid)?;
    let boundary = format!("karga{}", hex(&seed));
    let marker = format!("--{boundary}");
    if wav.windows(marker.len()).any(|w| w == marker.as_bytes()) {
        return Err(Failure::Invalid); // astronomically unlikely; never send a corrupt body
    }
    let mut body = Vec::with_capacity(wav.len() + 512);
    let text_field = |body: &mut Vec<u8>, name: &str, value: &str| {
        body.extend_from_slice(
            format!("--{boundary}\r\nContent-Disposition: form-data; name=\"{name}\"\r\n\r\n{value}\r\n")
                .as_bytes(),
        );
    };
    text_field(&mut body, "model", model);
    if let Some(lang) = language.filter(|l| !l.is_empty()) {
        text_field(&mut body, "language", lang);
    }
    text_field(&mut body, "response_format", "json");
    body.extend_from_slice(
        format!(
            "--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n"
        )
        .as_bytes(),
    );
    body.extend_from_slice(wav);
    body.extend_from_slice(format!("\r\n--{boundary}--\r\n").as_bytes());
    Ok((boundary, body))
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

struct Target {
    host: String,
    port: u16,
    tls: bool,
    path: String,
    host_header: String,
}

impl Target {
    fn from_url(url: &Url) -> Result<Self, Failure> {
        let host = url.host_str().ok_or(Failure::Invalid)?.to_string();
        let tls = match url.scheme() {
            "https" => true,
            "http" => {
                let loopback = host.eq_ignore_ascii_case("localhost")
                    || host.parse::<std::net::IpAddr>().is_ok_and(|ip| ip.is_loopback());
                if !loopback {
                    return Err(Failure::Invalid);
                }
                false
            }
            _ => return Err(Failure::Invalid),
        };
        let port = url.port_or_known_default().ok_or(Failure::Invalid)?;
        let base = url.path().trim_end_matches('/');
        let host_header = match url.port() {
            Some(p) => format!("{host}:{p}"),
            None => host.clone(),
        };
        Ok(Self {
            host,
            port,
            tls,
            path: format!("{base}/audio/transcriptions"),
            host_header,
        })
    }
}

fn tls_config() -> Arc<rustls::ClientConfig> {
    let mut roots = rustls::RootCertStore::empty();
    roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    let config = rustls::ClientConfig::builder_with_provider(Arc::new(rustls::crypto::ring::default_provider()))
        .with_safe_default_protocol_versions()
        .expect("ring provider supports the default TLS versions")
        .with_root_certificates(roots)
        .with_no_client_auth();
    Arc::new(config)
}

async fn send(target: Target, api_key: &str, boundary: String, body: Vec<u8>) -> Result<String, Failure> {
    let tcp = TcpStream::connect((target.host.as_str(), target.port))
        .await
        .map_err(|_| Failure::Transport)?;
    let (status, response) = if target.tls {
        let server_name = rustls::pki_types::ServerName::try_from(target.host.clone()).map_err(|_| Failure::Invalid)?;
        let tls = TlsConnector::from(tls_config())
            .connect(server_name, tcp)
            .await
            .map_err(|_| Failure::Transport)?;
        exchange(TokioIo::new(tls), &target, api_key, &boundary, body).await?
    } else {
        exchange(TokioIo::new(tcp), &target, api_key, &boundary, body).await?
    };
    interpret(status, &response)
}

async fn exchange<T>(
    io: TokioIo<T>,
    target: &Target,
    api_key: &str,
    boundary: &str,
    body: Vec<u8>,
) -> Result<(StatusCode, Bytes), Failure>
where
    T: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send + 'static,
{
    let (mut sender, connection) = hyper::client::conn::http1::handshake(io)
        .await
        .map_err(|_| Failure::Transport)?;
    tokio::spawn(async move {
        let _ = connection.await; // connection errors surface through the request below
    });
    let mut builder = Request::builder()
        .method(Method::POST)
        .uri(target.path.as_str())
        .header(HOST, target.host_header.as_str())
        .header(CONTENT_TYPE, format!("multipart/form-data; boundary={boundary}"))
        .header(hyper::header::CONTENT_LENGTH, body.len())
        .header(hyper::header::CONNECTION, "close");
    if !api_key.is_empty() {
        let value = format!("Bearer {api_key}");
        let header = hyper::header::HeaderValue::try_from(value).map_err(|_| Failure::Invalid)?;
        builder = builder.header(AUTHORIZATION, header);
    }
    let request = builder
        .body(Full::new(Bytes::from(body)))
        .map_err(|_| Failure::Invalid)?;
    let response = sender.send_request(request).await.map_err(|_| Failure::Transport)?;
    let status = response.status();
    let bounded = Limited::new(response.into_body(), MAX_RESPONSE_BYTES);
    let bytes = match bounded.collect().await {
        Ok(collected) => collected.to_bytes(),
        Err(err) => {
            return Err(if err.downcast_ref::<http_body_util::LengthLimitError>().is_some() {
                Failure::TooLarge
            } else {
                Failure::Transport
            })
        }
    };
    Ok((status, bytes))
}

fn interpret(status: StatusCode, body: &[u8]) -> Result<String, Failure> {
    match status.as_u16() {
        200 => {
            let parsed: TranscriptionBody = serde_json::from_slice(body).map_err(|_| Failure::Malformed)?;
            Ok(parsed.text)
        }
        401 | 403 => Err(Failure::Unauthorized),
        404 => Err(Failure::RouteMissing),
        415 => Err(Failure::AudioUnsupported),
        400 | 422 => Err(Failure::Rejected),
        429 => Err(Failure::RateLimited),
        500..=599 => Err(Failure::Transient),
        300..=399 => Err(Failure::Redirect),
        other => Err(Failure::UnexpectedStatus(other)),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;
    use tokio::{
        io::{AsyncReadExt, AsyncWriteExt},
        net::TcpListener,
    };

    /// Captured request: (request head, body bytes).
    type Captured = Arc<Mutex<Vec<(String, Vec<u8>)>>>;

    /// A loopback HTTP server that answers each connection with `status` and `body`.
    /// `delay` holds the response to exercise timeouts.
    async fn fake_server(status: &'static str, body: &'static str, delay: Duration) -> (String, Captured) {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let captured: Captured = Arc::new(Mutex::new(Vec::new()));
        let sink = captured.clone();
        tokio::spawn(async move {
            loop {
                let Ok((mut sock, _)) = listener.accept().await else { return };
                let sink = sink.clone();
                tokio::spawn(async move {
                    let mut buf = Vec::new();
                    let mut chunk = [0u8; 4096];
                    let head_end = loop {
                        if let Some(p) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                            break p + 4;
                        }
                        let n = sock.read(&mut chunk).await.unwrap_or(0);
                        if n == 0 {
                            return;
                        }
                        buf.extend_from_slice(&chunk[..n]);
                    };
                    let head = String::from_utf8_lossy(&buf[..head_end]).to_string();
                    let length = head
                        .lines()
                        .find_map(|l| l.to_ascii_lowercase().strip_prefix("content-length:").map(|v| v.trim().parse::<usize>().unwrap()))
                        .unwrap_or(0);
                    while buf.len() < head_end + length {
                        let n = sock.read(&mut chunk).await.unwrap_or(0);
                        if n == 0 {
                            break;
                        }
                        buf.extend_from_slice(&chunk[..n]);
                    }
                    let body_bytes = buf[head_end..].to_vec();
                    sink.lock().unwrap().push((head, body_bytes));
                    tokio::time::sleep(delay).await;
                    let response = format!(
                        "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                        body.len()
                    );
                    let _ = sock.write_all(response.as_bytes()).await;
                    let _ = sock.shutdown().await;
                });
            }
        });
        (format!("http://{addr}/v1"), captured)
    }

    fn endpoint(url: &str) -> Endpoint {
        Endpoint { url: url.into(), model: "whisper-test".into() }
    }

    fn wav() -> Vec<u8> {
        let mut v = b"RIFF....WAVEfmt ".to_vec();
        v.extend_from_slice(&[0u8; 64]);
        v
    }

    async fn call(url: &str, key: &str, language: Option<&str>, timeout: Duration) -> Result<String, Failure> {
        let ep = endpoint(url);
        transcribe(TranscribeRequest { endpoint: &ep, api_key: key, wav: &wav(), language }, timeout).await
    }

    #[tokio::test]
    async fn success_posts_multipart_with_bearer_and_returns_text() {
        let (url, captured) = fake_server("200 OK", r#"{"text":"the backup failed"}"#, Duration::ZERO).await;
        let text = call(&url, "sk-test-key", Some("en"), Duration::from_secs(5)).await.unwrap();
        assert_eq!(text, "the backup failed");
        let (head, body) = captured.lock().unwrap()[0].clone();
        assert!(head.starts_with("POST /v1/audio/transcriptions HTTP/1.1"), "{head}");
        assert!(head.to_ascii_lowercase().contains("authorization: bearer sk-test-key"), "{head}");
        assert!(head.to_ascii_lowercase().contains("content-type: multipart/form-data; boundary=karga"));
        let text_body = String::from_utf8_lossy(&body).to_string();
        assert!(text_body.contains("name=\"model\"\r\n\r\nwhisper-test"));
        assert!(text_body.contains("name=\"language\"\r\n\r\nen"));
        assert!(text_body.contains("name=\"response_format\"\r\n\r\njson"));
        assert!(text_body.contains("filename=\"speech.wav\""));
    }

    #[tokio::test]
    async fn empty_key_sends_no_authorization_header() {
        let (url, captured) = fake_server("200 OK", r#"{"text":"ok"}"#, Duration::ZERO).await;
        call(&url, "", None, Duration::from_secs(5)).await.unwrap();
        let (head, _) = captured.lock().unwrap()[0].clone();
        assert!(!head.to_ascii_lowercase().contains("authorization:"));
    }

    #[tokio::test]
    async fn status_codes_map_to_distinct_content_free_failures() {
        let cases = [
            ("401 Unauthorized", Failure::Unauthorized),
            ("403 Forbidden", Failure::Unauthorized),
            ("404 Not Found", Failure::RouteMissing),
            ("415 Unsupported Media Type", Failure::AudioUnsupported),
            ("400 Bad Request", Failure::Rejected),
            ("422 Unprocessable Entity", Failure::Rejected),
            ("429 Too Many Requests", Failure::RateLimited),
            ("503 Service Unavailable", Failure::Transient),
            ("302 Found", Failure::Redirect),
            ("418 I'm a teapot", Failure::UnexpectedStatus(418)),
        ];
        for (status, expected) in cases {
            let (url, _) = fake_server(status, r#"{"error":"leak-me-not"}"#, Duration::ZERO).await;
            let err = call(&url, "sk-secret-zz", None, Duration::from_secs(5)).await.unwrap_err();
            assert_eq!(err, expected, "{status}");
            let shown = format!("{err} {err:?}");
            assert!(!shown.contains("leak-me-not") && !shown.contains("sk-secret-zz"), "{shown}");
        }
    }

    #[tokio::test]
    async fn malformed_200_body_is_malformed_not_success() {
        let (url, _) = fake_server("200 OK", r#"{"transcript":"wrong field"}"#, Duration::ZERO).await;
        assert_eq!(call(&url, "k", None, Duration::from_secs(5)).await, Err(Failure::Malformed));
    }

    #[tokio::test]
    async fn redirect_is_not_followed() {
        let (url, captured) = fake_server("307 Temporary Redirect", "", Duration::ZERO).await;
        assert_eq!(call(&url, "k", None, Duration::from_secs(5)).await, Err(Failure::Redirect));
        assert_eq!(captured.lock().unwrap().len(), 1, "exactly one request, no follow-up");
    }

    #[tokio::test]
    async fn slow_provider_hits_the_overall_budget() {
        let (url, _) = fake_server("200 OK", r#"{"text":"late"}"#, Duration::from_secs(3)).await;
        assert_eq!(call(&url, "k", None, Duration::from_millis(300)).await, Err(Failure::Timeout));
    }

    #[tokio::test]
    async fn oversized_response_is_refused() {
        let big: &'static str = Box::leak(format!(r#"{{"text":"{}"}}"#, "a".repeat(MAX_RESPONSE_BYTES + 10)).into_boxed_str());
        let (url, _) = fake_server("200 OK", big, Duration::ZERO).await;
        assert_eq!(call(&url, "k", None, Duration::from_secs(10)).await, Err(Failure::TooLarge));
    }

    #[tokio::test]
    async fn oversized_upload_is_refused_before_connecting() {
        let ep = endpoint("http://127.0.0.1:9/v1");
        let huge = vec![0u8; MAX_UPLOAD_BYTES + 1];
        let err = transcribe(TranscribeRequest { endpoint: &ep, api_key: "k", wav: &huge, language: None }, Duration::from_secs(1))
            .await
            .unwrap_err();
        assert_eq!(err, Failure::TooLarge);
    }

    #[tokio::test]
    async fn plain_http_to_a_remote_host_is_refused_by_the_transport() {
        let target = Url::parse("http://api.example.test/v1").unwrap();
        assert_eq!(Target::from_url(&target).err(), Some(Failure::Invalid));
        let loopback = Url::parse("http://127.0.0.1:8905/v1").unwrap();
        assert!(Target::from_url(&loopback).is_ok());
    }

    #[tokio::test]
    async fn tls_to_a_plain_server_fails_as_transport_not_success() {
        // The https branch must negotiate TLS. Against a plain server it must fail closed.
        let (addr, _) = fake_server("200 OK", r#"{"text":"should never be trusted"}"#, Duration::ZERO).await;
        let plain = addr.replacen("http://", "https://", 1);
        let err = call(&plain, "k", None, Duration::from_secs(5)).await.unwrap_err();
        assert!(matches!(err, Failure::Transport | Failure::Timeout), "{err:?}");
    }

    #[tokio::test]
    async fn connection_refused_is_transport() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);
        let err = call(&format!("http://127.0.0.1:{port}/v1"), "k", None, Duration::from_secs(5)).await;
        assert_eq!(err, Err(Failure::Transport));
    }
}
