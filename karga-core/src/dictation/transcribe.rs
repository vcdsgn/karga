//! OpenAI-compatible audio transcription client (S4, server plan §7).
//!
//! `POST {base}/audio/transcriptions` as multipart/form-data with one WAV
//! `file`, a `model`, optional `language` and `response_format=json`.
//!
//! The body is sent in three pieces around the take — the fields and the file
//! part's head with the WAV header, the samples themselves, the closing
//! delimiter — with an exact Content-Length, so the samples are never copied
//! into a WAV and a multipart buffer (performance plan §2: a 15-minute take
//! used to cost three cap-sized allocations).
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

use std::{pin::Pin, sync::Arc, task::{Context, Poll}, time::Duration};

use http_body_util::{BodyExt, Limited};
use hyper::{
    body::{Bytes, Frame, SizeHint},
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
/// The WAV header sent before the samples: RIFF, fmt and data chunks, 44 bytes.
pub const WAV_HEADER_LEN: usize = 44;
/// Largest JSON response read from a provider.
pub const MAX_RESPONSE_BYTES: usize = 1024 * 1024;
/// Whole-call budget: connect, upload, provider decode, response.
pub const DEFAULT_TIMEOUT: Duration = Duration::from_secs(120);

/// One transcription request. The key is borrowed, never stored or cloned here.
pub struct TranscribeRequest<'a> {
    pub endpoint: &'a Endpoint,
    pub api_key: &'a str,
    /// The take: raw PCM16 mono 16 kHz. Sent as the WAV's samples without being copied.
    pub pcm: Bytes,
    pub language: Option<&'a str>,
}

/// The request body: the pieces of the multipart in a row, each shared rather than copied, with an
/// exact length — so Content-Length is known and nothing is chunked.
struct Pieces(Vec<Bytes>, usize);

impl hyper::body::Body for Pieces {
    type Data = Bytes;
    type Error = std::convert::Infallible;

    fn poll_frame(mut self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<Option<Result<Frame<Bytes>, Self::Error>>> {
        Poll::Ready(if self.0.is_empty() {
            None
        } else {
            Some(Ok(Frame::data(self.0.remove(0))))
        })
    }

    fn is_end_stream(&self) -> bool {
        self.0.is_empty()
    }

    fn size_hint(&self) -> SizeHint {
        SizeHint::with_exact(self.1 as u64)
    }
}

type MultipartBody = http_body_util::combinators::BoxBody<Bytes, std::convert::Infallible>;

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
    if req.pcm.len() > MAX_UPLOAD_BYTES - WAV_HEADER_LEN {
        return Err(Failure::TooLarge);
    }
    let url = crate::settings::endpoint_url(&req.endpoint.url).map_err(|_| Failure::Invalid)?;
    let target = Target::from_url(&url)?;
    let (boundary, content_length, body) = multipart(req.endpoint.model.as_str(), req.language, req.pcm)?;
    let call = send(target, req.api_key, boundary, content_length, body);
    match tokio::time::timeout(timeout, call).await {
        Ok(result) => result,
        Err(_) => Err(Failure::Timeout),
    }
}

/// The 44-byte WAV header for `pcm_len` bytes of 16 kHz mono PCM16 (a RIFF chunk holding `fmt ` and `data`).
pub fn wav_header(pcm_len: usize) -> [u8; WAV_HEADER_LEN] {
    let data_len = pcm_len as u32;
    let mut h = [0u8; WAV_HEADER_LEN];
    h[0..4].copy_from_slice(b"RIFF");
    h[4..8].copy_from_slice(&(36 + data_len).to_le_bytes());
    h[8..16].copy_from_slice(b"WAVEfmt ");
    h[16..20].copy_from_slice(&16u32.to_le_bytes());
    h[20..22].copy_from_slice(&1u16.to_le_bytes()); // PCM
    h[22..24].copy_from_slice(&1u16.to_le_bytes()); // mono
    h[24..28].copy_from_slice(&16_000u32.to_le_bytes());
    h[28..32].copy_from_slice(&32_000u32.to_le_bytes());
    h[32..34].copy_from_slice(&2u16.to_le_bytes());
    h[34..36].copy_from_slice(&16u16.to_le_bytes());
    h[36..40].copy_from_slice(b"data");
    h[40..44].copy_from_slice(&data_len.to_le_bytes());
    h
}

/// Builds the multipart body around a random boundary.
fn multipart(model: &str, language: Option<&str>, pcm: Bytes) -> Result<(String, usize, MultipartBody), Failure> {
    let mut seed = [0u8; 12];
    getrandom::getrandom(&mut seed).map_err(|_| Failure::Invalid)?;
    multipart_with_boundary(&format!("karga{}", hex(&seed)), model, language, pcm)
}

/// Builds the multipart body around the take: the fields and the file part's head with the WAV
/// header, then the samples (shared, not copied), then the closing delimiter; the length is exact.
/// A boundary that occurs in the audio would end the file part early, so it is refused.
fn multipart_with_boundary(boundary: &str, model: &str, language: Option<&str>, pcm: Bytes) -> Result<(String, usize, MultipartBody), Failure> {
    let boundary = boundary.to_string();
    let marker = format!("--{boundary}");
    if pcm.windows(marker.len()).any(|w| w == marker.as_bytes()) {
        return Err(Failure::Invalid); // astronomically unlikely; never send a corrupt body
    }
    let mut head = Vec::with_capacity(640);
    let text_field = |head: &mut Vec<u8>, name: &str, value: &str| {
        head.extend_from_slice(
            format!("--{boundary}\r\nContent-Disposition: form-data; name=\"{name}\"\r\n\r\n{value}\r\n")
                .as_bytes(),
        );
    };
    text_field(&mut head, "model", model);
    if let Some(lang) = language.filter(|l| !l.is_empty()) {
        text_field(&mut head, "language", lang);
    }
    text_field(&mut head, "response_format", "json");
    head.extend_from_slice(
        format!(
            "--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n"
        )
        .as_bytes(),
    );
    head.extend_from_slice(&wav_header(pcm.len()));
    let tail = Bytes::from(format!("\r\n--{boundary}--\r\n").into_bytes());
    let content_length = head.len() + pcm.len() + tail.len();
    let body = Pieces(vec![Bytes::from(head), pcm, tail], content_length).boxed();
    Ok((boundary, content_length, body))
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

async fn send(target: Target, api_key: &str, boundary: String, content_length: usize, body: MultipartBody) -> Result<String, Failure> {
    let tcp = TcpStream::connect((target.host.as_str(), target.port))
        .await
        .map_err(|_| Failure::Transport)?;
    let (status, response) = if target.tls {
        let server_name = rustls::pki_types::ServerName::try_from(target.host.clone()).map_err(|_| Failure::Invalid)?;
        let tls = TlsConnector::from(tls_config())
            .connect(server_name, tcp)
            .await
            .map_err(|_| Failure::Transport)?;
        exchange(TokioIo::new(tls), &target, api_key, &boundary, content_length, body).await?
    } else {
        exchange(TokioIo::new(tcp), &target, api_key, &boundary, content_length, body).await?
    };
    interpret(status, &response)
}

async fn exchange<T>(
    io: TokioIo<T>,
    target: &Target,
    api_key: &str,
    boundary: &str,
    content_length: usize,
    body: MultipartBody,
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
        .header(hyper::header::CONTENT_LENGTH, content_length)
        .header(hyper::header::CONNECTION, "close");
    if !api_key.is_empty() {
        let value = format!("Bearer {api_key}");
        let header = hyper::header::HeaderValue::try_from(value).map_err(|_| Failure::Invalid)?;
        builder = builder.header(AUTHORIZATION, header);
    }
    let request = builder.body(body).map_err(|_| Failure::Invalid)?;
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

    fn pcm() -> Bytes {
        Bytes::from_static(b"\x01\x00\xff\xff\x2a\x00\xce\xfe\x7f\x00\x80\x00")
    }

    async fn call(url: &str, key: &str, language: Option<&str>, timeout: Duration) -> Result<String, Failure> {
        let ep = endpoint(url);
        transcribe(TranscribeRequest { endpoint: &ep, api_key: key, pcm: pcm(), language }, timeout).await
    }

    #[test]
    fn wav_header_describes_16k_mono_pcm16() {
        let h = wav_header(10);
        assert_eq!(h.len(), WAV_HEADER_LEN);
        assert_eq!(&h[0..4], b"RIFF");
        assert_eq!(u32::from_le_bytes(h[4..8].try_into().unwrap()), 36 + 10);
        assert_eq!(&h[8..16], b"WAVEfmt ");
        assert_eq!(u32::from_le_bytes(h[16..20].try_into().unwrap()), 16);
        assert_eq!(u16::from_le_bytes(h[20..22].try_into().unwrap()), 1);
        assert_eq!(u16::from_le_bytes(h[22..24].try_into().unwrap()), 1);
        assert_eq!(u32::from_le_bytes(h[24..28].try_into().unwrap()), 16_000);
        assert_eq!(u32::from_le_bytes(h[28..32].try_into().unwrap()), 32_000);
        assert_eq!(u16::from_le_bytes(h[32..34].try_into().unwrap()), 2);
        assert_eq!(u16::from_le_bytes(h[34..36].try_into().unwrap()), 16);
        assert_eq!(&h[36..40], b"data");
        assert_eq!(u32::from_le_bytes(h[40..44].try_into().unwrap()), 10);
    }

    /// The body in three pieces carries the same bytes the one buffer used to, and its length is exact.
    #[tokio::test]
    async fn the_body_is_the_fields_the_wav_and_the_delimiter_with_an_exact_length() {
        let (_, length, body) = multipart("whisper-test", Some("en"), pcm()).unwrap();
        let collected = body.collect().await.unwrap().to_bytes();
        assert_eq!(collected.len(), length, "Content-Length is the body's length");
        let text = String::from_utf8_lossy(&collected).to_string();
        let boundary = text.lines().next().unwrap().to_string(); // `--karga…`
        assert!(text.starts_with(&format!("{boundary}\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\nwhisper-test\r\n")));
        assert!(text.contains("\r\n\r\nen\r\n"));
        assert!(text.contains("name=\"response_format\"\r\n\r\njson\r\n"));
        let part_head = "filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n";
        let file_at = text.find(part_head).unwrap() + part_head.len();
        let samples = pcm();
        let wav = &collected[file_at..];
        assert_eq!(&wav[..WAV_HEADER_LEN], &wav_header(samples.len()));
        assert_eq!(&wav[WAV_HEADER_LEN..WAV_HEADER_LEN + samples.len()], &samples[..], "the samples, in order");
        assert_eq!(&wav[WAV_HEADER_LEN + samples.len()..], format!("\r\n{boundary}--\r\n").as_bytes());

        // No language: the field is absent, not empty.
        let (_, length, body) = multipart("m", None, pcm()).unwrap();
        let text = String::from_utf8_lossy(&body.collect().await.unwrap().to_bytes()).to_string();
        assert!(!text.contains("language"), "{text}");
        assert!(length < 640 + samples.len(), "the framing stays under its reservation: {length}");
    }

    #[test]
    fn a_boundary_inside_the_audio_is_refused() {
        // A marker that occurs in the samples would end the file part early: never sent, refused as invalid.
        let boundary = "karga0123456789abcdef01234567";
        let mut audio = format!("--{boundary}").into_bytes();
        audio.extend_from_slice(&[7u8; 32]);
        assert!(matches!(multipart_with_boundary(boundary, "m", None, Bytes::from(audio)), Err(Failure::Invalid)));
        // The same audio under another boundary is fine.
        let mut audio = b"\x01\x02".to_vec();
        audio.extend_from_slice(b"--karga0123456789abcdef01234567");
        assert!(multipart_with_boundary("kargaffffffffffffffffffffffffff", "m", None, Bytes::from(audio)).is_ok());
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
        let huge = Bytes::from(vec![0u8; MAX_UPLOAD_BYTES - WAV_HEADER_LEN + 1]);
        let err = transcribe(TranscribeRequest { endpoint: &ep, api_key: "k", pcm: huge, language: None }, Duration::from_secs(1))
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
