//! The one-time link another device sends the Firebase key through (setup · Instant · step 2 of 2).
//!
//! A terminal on the server cannot see the laptop or the phone the key was downloaded on. While step 2 of 2 is
//! open, this listens on this computer's Tailscale address only, at a free port under a random single-use path,
//! for one small body: the key file. It closes after the first file that is a service account, when the screen
//! closes, or after ten minutes. Nothing is logged, written or kept here: the key goes to the wizard's check with
//! Google, and only a checked key is ever saved.

use std::{
    io,
    net::{Ipv4Addr, SocketAddr, TcpListener as StdListener},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    time::Duration,
};

use axum::{
    body::Bytes,
    extract::{DefaultBodyLimit, State},
    http::{header::CONTENT_TYPE, HeaderMap, StatusCode},
    response::{Html, IntoResponse, Response},
    routing::get,
    Router,
};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use tokio::sync::mpsc::UnboundedSender;
use zeroize::Zeroizing;

use super::KEY_FIELD_LIMIT;

/// How long a link outlives the screen it was made for, at most.
pub const LIFETIME: Duration = Duration::from_secs(10 * 60);
/// The most one request may carry: a service-account key is about 2.5 KB.
pub const BODY_LIMIT: usize = 16 * 1024;
/// The link a preview shows. Nothing listens there.
pub const PREVIEW_URL: &str = "http://100.101.102.103:8243/k-preview-link";

/// Why a link ended without a key, or why what came through it was not taken.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Refused {
    /// Ten minutes passed, or the screen closed first.
    Expired,
    /// The body is not a service-account key.
    NotAServiceAccount,
    /// Larger than the wizard can hold.
    TooLarge,
}

impl Refused {
    /// The one line the wizard shows.
    pub fn line(self) -> &'static str {
        match self {
            Self::Expired => "The link closed after ten minutes without a key.",
            Self::NotAServiceAccount => {
                "That file is not a Firebase service-account key. Nothing was saved; choose the key you downloaded."
            }
            Self::TooLarge => "That file is larger than a key can be. Nothing was saved.",
        }
    }
}

/// The listener behind a link, and the link to show.
pub struct Listener {
    inner: StdListener,
    /// What the other device opens.
    pub url: String,
    /// The single-use path under the port; never shown on its own.
    pub path: String,
}

/// Binds on `ip` (this computer's Tailscale address, never every interface) at a free port under a fresh
/// single-use path.
pub fn bind(ip: Ipv4Addr) -> io::Result<Listener> {
    let inner = StdListener::bind(SocketAddr::from((ip, 0)))?;
    inner.set_nonblocking(true)?;
    let mut secret = [0u8; 32];
    getrandom::getrandom(&mut secret)?;
    let path = format!("/k-{}", URL_SAFE_NO_PAD.encode(secret));
    let url = format!("http://{}:{}{}", ip, inner.local_addr()?.port(), path);
    Ok(Listener { inner, url, path })
}

impl Listener {
    /// Waits for the key. `Ok` is the first service account sent, as minified JSON (a secret). `Err` says
    /// why the link ended first: the ten minutes passed, or the screen set `closed` (which counts as
    /// expired, since nobody is waiting on the link any more).
    pub fn serve(
        self,
        lifetime: Duration,
        closed: Arc<AtomicBool>,
    ) -> Result<Zeroizing<String>, Refused> {
        tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|_| Refused::Expired)?
            .block_on(self.serve_async(lifetime, closed))
    }

    async fn serve_async(
        self,
        lifetime: Duration,
        closed: Arc<AtomicBool>,
    ) -> Result<Zeroizing<String>, Refused> {
        use std::future::IntoFuture;
        let Self {
            inner,
            path,
            url: _,
        } = self;
        let (accepted, mut keys) = tokio::sync::mpsc::unbounded_channel::<Zeroizing<String>>();
        let router = Router::new()
            .route(&path, get(page).post(upload))
            .layer(DefaultBodyLimit::max(BODY_LIMIT))
            .with_state(accepted);
        let listener = tokio::net::TcpListener::from_std(inner).map_err(|_| Refused::Expired)?;
        let stopped = closed.clone();
        let server = axum::serve(listener, router)
            .with_graceful_shutdown(async move {
                loop {
                    if stopped.load(Ordering::Relaxed) {
                        break;
                    }
                    tokio::time::sleep(Duration::from_millis(200)).await;
                }
            })
            .into_future();
        tokio::pin!(server);
        // `true` only when the server ended the wait itself: it cannot be polled again after that.
        let (result, ended) = tokio::select! {
            key = keys.recv() => (key.ok_or(Refused::Expired), false),
            _ = tokio::time::sleep(lifetime) => (Err(Refused::Expired), false),
            // From outside, only the screen's closing ends the server.
            _ = &mut server => (Err(Refused::Expired), true),
        };
        // The answer to the device that sent the key is written before the port closes.
        closed.store(true, Ordering::Relaxed);
        if !ended {
            let _ = tokio::time::timeout(Duration::from_secs(3), &mut server).await;
        }
        result
    }
}

type Accepted = UnboundedSender<Zeroizing<String>>;

async fn page() -> Html<&'static str> {
    Html(PAGE)
}

async fn upload(State(accepted): State<Accepted>, headers: HeaderMap, body: Bytes) -> Response {
    let content_type = headers
        .get(CONTENT_TYPE)
        .and_then(|value| value.to_str().ok())
        .unwrap_or_default();
    match key_from_upload(content_type, &body, KEY_FIELD_LIMIT) {
        Ok(key) => {
            let _ = accepted.send(key);
            Html(SAVED).into_response()
        }
        Err(refused) => (
            StatusCode::BAD_REQUEST,
            Html(document(Some(refused.line()))),
        )
            .into_response(),
    }
}

/// The key file out of what the page's form posts, as minified JSON. Reads the body only; sends nothing.
pub fn key_from_upload(
    content_type: &str,
    body: &[u8],
    limit: usize,
) -> Result<Zeroizing<String>, Refused> {
    if body.len() > BODY_LIMIT {
        return Err(Refused::TooLarge);
    }
    service_account(
        file_part(content_type, body).ok_or(Refused::NotAServiceAccount)?,
        limit,
    )
}

/// The bytes of the first file part of a `multipart/form-data` body, when a file was chosen.
fn file_part<'a>(content_type: &str, body: &'a [u8]) -> Option<&'a [u8]> {
    let boundary = content_type
        .split(';')
        .map(str::trim)
        .find_map(|part| part.strip_prefix("boundary="))?
        .trim_matches('"');
    if boundary.is_empty() {
        return None;
    }
    let mut delimiter = Vec::with_capacity(boundary.len() + 4);
    delimiter.extend_from_slice(b"--");
    delimiter.extend_from_slice(boundary.as_bytes());
    let after = &body[find(body, &delimiter)? + delimiter.len()..];
    let headers_end = find(after, b"\r\n\r\n")?;
    let headers = String::from_utf8_lossy(&after[..headers_end]).to_ascii_lowercase();
    if !headers.contains("filename=\"") || headers.contains("filename=\"\"") {
        return None;
    }
    let rest = &after[headers_end + 4..];
    let end = find(rest, &delimiter).unwrap_or(rest.len());
    let mut data = &rest[..end];
    if data.ends_with(b"\r\n") {
        data = &data[..data.len() - 2];
    }
    Some(data)
}

/// A JSON object that names itself a service account with a private key and a project, as minified JSON.
fn service_account(data: &[u8], limit: usize) -> Result<Zeroizing<String>, Refused> {
    let value: serde_json::Value =
        serde_json::from_slice(data).map_err(|_| Refused::NotAServiceAccount)?;
    let field = |name: &str| {
        value
            .get(name)
            .and_then(serde_json::Value::as_str)
            .filter(|text| !text.is_empty())
    };
    if field("type") != Some("service_account")
        || field("private_key").is_none()
        || field("project_id").is_none()
    {
        return Err(Refused::NotAServiceAccount);
    }
    let json = serde_json::to_string(&value).map_err(|_| Refused::NotAServiceAccount)?;
    if json.len() > limit {
        return Err(Refused::TooLarge);
    }
    Ok(Zeroizing::new(json))
}

fn find(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() {
        return Some(0);
    }
    haystack
        .windows(needle.len())
        .position(|window| window == needle)
}

/// The page with an error line in place of the first paragraph, or without one.
fn document(error: Option<&str>) -> String {
    match error {
        Some(line) => PAGE.replace(
            "<p>Choose the service-account key you downloaded from the Firebase console. Karga is waiting for it on your own computer; it travels over your tailnet and nowhere else.</p>",
            &format!("<p class=\"error\">{line}</p><p>Choose the key you downloaded and try again.</p>"),
        ),
        None => PAGE.to_string(),
    }
}

const PAGE: &str = r#"<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="color-scheme" content="dark light">
<meta name="robots" content="noindex, nofollow">
<meta name="referrer" content="no-referrer">
<title>Karga · send the key</title>
<style>
  body { margin: 0; box-sizing: border-box; min-height: 100vh; padding: clamp(3rem, 18vh, 10rem) 1.5rem 3rem; background: #111; color: #eee; font: 16px/1.5 system-ui, sans-serif; }
  main { max-width: 24rem; margin: 0 auto; }
  h1 { margin: 0 0 .5rem; font-size: 1.25rem; font-weight: 600; }
  p { margin: 0 0 1.5rem; color: #a8a8a8; }
  form { display: grid; gap: .75rem; }
  .pick { display: block; box-sizing: border-box; width: 100%; padding: .9rem 1.1rem; border-radius: .75rem; background: #eee; color: #111; font-weight: 600; text-align: center; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; cursor: pointer; }
  .pick:active { background: #d6d6d6; }
  .pick:has(input:focus-visible) { outline: 2px solid #eee; outline-offset: 3px; }
  .pick input { position: absolute; width: 1px; height: 1px; opacity: 0; }
  button { justify-self: center; padding: .6rem 1.25rem; border: 0; border-radius: .75rem; background: #262626; color: #eee; font: inherit; font-weight: 600; }
  button:active { background: #333; }
  .error { color: #f2a7a7; }
  @media (prefers-color-scheme: light) {
    body { background: #fafafa; color: #111; }
    p { color: #5f5f5f; }
    .pick { background: #111; color: #fff; }
    .pick:active { background: #2c2c2c; }
    .pick:has(input:focus-visible) { outline-color: #111; }
    button { background: #ededed; color: #111; }
    button:active { background: #e2e2e2; }
    .error { color: #a12b2b; }
  }
</style>
</head>
<body>
<main>
<h1>Send the Firebase key to Karga</h1>
<p>Choose the service-account key you downloaded from the Firebase console. Karga is waiting for it on your own computer; it travels over your tailnet and nowhere else.</p>
<form method="post" enctype="multipart/form-data">
<label class="pick"><span id="picked">Choose the key file</span><input type="file" name="file" accept=".json,application/json" required></label>
<button>Send</button>
</form>
</main>
<script>
  // Choosing the file is the whole action, so it sends at once. The button stays for a browser without script.
  const form = document.querySelector('form');
  const input = form.querySelector('input');
  input.addEventListener('change', () => {
    if (!input.files.length) return;
    document.getElementById('picked').textContent = input.files[0].name;
    (form.requestSubmit || form.submit).call(form);
  });
</script>
</body>
</html>
"#;

const SAVED: &str = r#"<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="color-scheme" content="dark light">
<meta name="robots" content="noindex, nofollow">
<title>Karga · key received</title>
<style>
  body { margin: 0; box-sizing: border-box; min-height: 100vh; padding: clamp(3rem, 18vh, 10rem) 1.5rem 3rem; background: #111; color: #eee; font: 16px/1.5 system-ui, sans-serif; }
  main { max-width: 24rem; margin: 0 auto; }
  h1 { margin: 0 0 .5rem; font-size: 1.25rem; font-weight: 600; }
  p { margin: 0 0 1rem; color: #a8a8a8; }
  @media (prefers-color-scheme: light) {
    body { background: #fafafa; color: #111; }
    p { color: #666; }
  }
</style>
</head>
<body>
<main>
<h1>Key received</h1>
<p>Return to the terminal. Karga is checking the key with Google; it is saved only if the check passes.</p>
<p>The file you chose is still on this device.</p>
</main>
</body>
</html>
"#;

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    const KEY: &str = r#"{"type":"service_account","project_id":"karga-1234","private_key":"-----BEGIN PRIVATE KEY-----\nabc\n-----END PRIVATE KEY-----\n","client_email":"k@karga-1234.iam.gserviceaccount.com"}"#;

    fn minified() -> String {
        serde_json::to_string(&serde_json::from_str::<serde_json::Value>(KEY).unwrap()).unwrap()
    }

    /// What the page's form posts for one file.
    fn multipart(filename: &str, content: &str) -> (String, Vec<u8>) {
        let mut body = format!(
            "--karga-boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{filename}\"\r\nContent-Type: application/json\r\n\r\n"
        )
        .into_bytes();
        body.extend_from_slice(content.as_bytes());
        body.extend_from_slice(b"\r\n--karga-boundary--\r\n");
        ("multipart/form-data; boundary=karga-boundary".into(), body)
    }

    fn refused_by(content_type: &str, body: &[u8]) -> Option<Refused> {
        key_from_upload(content_type, body, KEY_FIELD_LIMIT).err()
    }

    #[test]
    fn a_service_account_comes_through_as_minified_json() {
        let (content_type, body) = multipart("karga-1234.json", &format!("  {KEY}\n\n"));
        let key = key_from_upload(&content_type, &body, KEY_FIELD_LIMIT)
            .ok()
            .unwrap();
        assert_eq!(key.as_str(), minified());
        assert!(!key.as_str().contains('\n'));
    }

    #[test]
    fn anything_that_is_not_a_service_account_is_refused() {
        let (content_type, body) = multipart("notes.json", "{\"hello\": 1}");
        assert_eq!(
            refused_by(&content_type, &body),
            Some(Refused::NotAServiceAccount)
        );
        // The form sent with no file chosen.
        let (_, no_file) = multipart("", KEY);
        assert_eq!(
            refused_by(&content_type, &no_file),
            Some(Refused::NotAServiceAccount)
        );
        let (content_type, body) = multipart("a.json", "not json at all");
        assert_eq!(
            refused_by(&content_type, &body),
            Some(Refused::NotAServiceAccount)
        );
        let (content_type, body) = multipart(
            "b.json",
            r#"{"type":"service_account","project_id":"karga-1234"}"#,
        );
        assert_eq!(
            refused_by(&content_type, &body),
            Some(Refused::NotAServiceAccount)
        );
        let (content_type, body) = multipart(
            "c.json",
            r#"{"type":"authorized_user","project_id":"karga-1234","private_key":"k"}"#,
        );
        assert_eq!(
            refused_by(&content_type, &body),
            Some(Refused::NotAServiceAccount)
        );
        assert_eq!(
            refused_by("text/plain", KEY.as_bytes()),
            Some(Refused::NotAServiceAccount)
        );
    }

    #[test]
    fn a_key_too_large_for_the_field_is_refused() {
        let (content_type, body) = multipart("karga-1234.json", KEY);
        assert_eq!(
            key_from_upload(&content_type, &body, 64).err(),
            Some(Refused::TooLarge)
        );
        assert_eq!(
            refused_by(&content_type, &vec![b'x'; BODY_LIMIT + 1]),
            Some(Refused::TooLarge)
        );
    }

    fn address(listener: &Listener) -> String {
        listener
            .url
            .trim_start_matches("http://")
            .split('/')
            .next()
            .unwrap()
            .to_string()
    }

    /// The screen's flag: set it and the link closes.
    fn closed() -> Arc<AtomicBool> {
        Arc::new(AtomicBool::new(false))
    }

    /// Serves on a blocking thread until the key, the lifetime or the flag ends the link.
    fn serving(
        listener: Listener,
        lifetime: Duration,
        closed: Arc<AtomicBool>,
    ) -> impl std::future::Future<Output = Result<Zeroizing<String>, Refused>> {
        async move {
            tokio::task::spawn_blocking(move || listener.serve(lifetime, closed))
                .await
                .unwrap()
        }
    }

    async fn send(address: &str, head: String, body: &[u8]) -> String {
        let mut stream = tokio::net::TcpStream::connect(address).await.unwrap();
        stream.write_all(head.as_bytes()).await.unwrap();
        stream.write_all(body).await.unwrap();
        let mut out = Vec::new();
        stream.read_to_end(&mut out).await.unwrap();
        String::from_utf8_lossy(&out).into_owned()
    }

    async fn get(address: &str, path: &str) -> String {
        send(
            address,
            format!("GET {path} HTTP/1.1\r\nHost: karga\r\nConnection: close\r\n\r\n"),
            b"",
        )
        .await
    }

    async fn post(address: &str, path: &str, content_type: &str, body: &[u8]) -> String {
        send(
            address,
            format!(
                "POST {path} HTTP/1.1\r\nHost: karga\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                body.len()
            ),
            body,
        )
        .await
    }

    #[tokio::test]
    async fn the_link_shows_a_plain_page_and_takes_one_key_then_closes() {
        let listener = bind(Ipv4Addr::LOCALHOST).unwrap();
        let (path, address) = (listener.path.clone(), address(&listener));
        assert!(
            listener.url.starts_with("http://127.0.0.1:")
                && listener.url.ends_with(&path)
                && path.starts_with("/k-")
        );
        let served = tokio::spawn(serving(listener, Duration::from_secs(30), closed()));

        // The page: a form, no script, nothing loaded from anywhere.
        let page = get(&address, &path).await;
        assert!(page.starts_with("HTTP/1.1 200"), "{page}");
        assert!(page.contains("<form method=\"post\" enctype=\"multipart/form-data\">"));
        // The one inline script may stand; the page must load nothing from anywhere.
        assert!(
            !page.contains(" src=") && !page.contains("http") && !page.contains("https"),
            "the page loads nothing from anywhere"
        );
        assert!(
            page.contains("<button>Send</button>"),
            "the button stays for a browser without script"
        );
        assert!(!page.contains("src=") && !page.contains("href="));
        // Another path is not the link.
        assert!(get(&address, "/").await.starts_with("HTTP/1.1 404"));
        assert!(get(&address, "/k-not-the-link")
            .await
            .starts_with("HTTP/1.1 404"));

        // A file that is not a key is refused, and the link stays open for the right one.
        let (content_type, body) = multipart("notes.json", "{\"hello\": 1}");
        let answer = post(&address, &path, &content_type, &body).await;
        assert!(answer.starts_with("HTTP/1.1 400"), "{answer}");
        assert!(answer.contains("not a Firebase service-account key"));

        let (content_type, body) = multipart("karga-1234.json", KEY);
        let answer = post(&address, &path, &content_type, &body).await;
        assert!(answer.starts_with("HTTP/1.1 200"), "{answer}");
        assert!(answer.contains("Key received"));

        let key = served.await.unwrap();
        assert_eq!(
            key.ok().as_ref().map(|k| k.as_str()),
            Some(minified().as_str())
        );
        // Single use: the port is closed.
        assert!(tokio::net::TcpStream::connect(&address).await.is_err());
    }

    #[tokio::test]
    async fn a_body_over_the_limit_never_reaches_the_key() {
        let listener = bind(Ipv4Addr::LOCALHOST).unwrap();
        let (path, address) = (listener.path.clone(), address(&listener));
        let closed = closed();
        let served = tokio::spawn(serving(listener, Duration::from_secs(30), closed.clone()));
        let (content_type, body) = multipart("big.json", &"x".repeat(BODY_LIMIT + 1));
        let answer = post(&address, &path, &content_type, &body).await;
        assert!(answer.starts_with("HTTP/1.1 413"), "{answer}");
        closed.store(true, Ordering::Relaxed);
        assert_eq!(served.await.unwrap().err(), Some(Refused::Expired));
    }

    #[tokio::test]
    async fn a_link_closes_when_its_screen_closes() {
        let listener = bind(Ipv4Addr::LOCALHOST).unwrap();
        let address = address(&listener);
        let closed = closed();
        let served = tokio::spawn(serving(listener, Duration::from_secs(30), closed.clone()));
        assert!(get(&address, "/").await.starts_with("HTTP/1.1 404"));
        closed.store(true, Ordering::Relaxed);
        assert_eq!(served.await.unwrap().err(), Some(Refused::Expired));
        assert!(tokio::net::TcpStream::connect(&address).await.is_err());
    }

    #[tokio::test]
    async fn a_link_closes_after_its_lifetime() {
        let listener = bind(Ipv4Addr::LOCALHOST).unwrap();
        let address = address(&listener);
        let result = serving(listener, Duration::from_millis(300), closed()).await;
        assert_eq!(result.err(), Some(Refused::Expired));
        assert!(tokio::net::TcpStream::connect(&address).await.is_err());
    }
}
