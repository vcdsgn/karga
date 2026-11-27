//! Narrow, opt-in signed saved-chat pin API. No dashboard mutation fallback.
use crate::proxy::AppState;
use axum::body::Bytes;
use axum::extract::{ConnectInfo, State};
use axum::http::{HeaderMap, Method, StatusCode};
use axum::response::{IntoResponse, Response};
use serde::{Deserialize, Serialize};
use std::{net::SocketAddr, path::PathBuf, process::Stdio, sync::Arc, time::Duration};
use tokio::io::AsyncReadExt;

pub(crate) const ADAPTER: &str = include_str!("chat_pins.py");
/// Ceiling for one adapter reply. A pin reply is ~60 bytes; an export carries a whole rendered
/// Markdown transcript, so the cap is set by that (a long chat is still well under this).
const OUTPUT_LIMIT: u64 = 4 << 20;
static SLOTS: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(2);

#[derive(Deserialize, Serialize)]
#[serde(tag = "op", rename_all = "lowercase", deny_unknown_fields)]
enum Intent {
    /// Pin/Unpin: a revision-fenced sidebar write. Every field is required; nothing else is accepted.
    Pin {
        id: String,
        request_id: String,
        revision: u64,
        pinned: bool,
    },
    /// Export: Hermes renders the (redacted) transcript. A read, so it carries no fence (K34).
    Export { id: String },
    /// K35: Hermes's own verdict on a schedule string, for the review screen before an `add`. Pure.
    Schedule { text: String },
    /// K37: authority Branch. The adapter resumes the parent live, reads both fences from that reply
    /// and sends a fenced `session.mutate branch`. `request_id` is retained per parent by the client so
    /// an ambiguous retry replays the exact same write (the same receipt idempotency Pin relies on).
    Branch { id: String, request_id: String },
}

/// A schedule string is short free text (`every 30m`, `every monday 9am`, `0 9 * * *`, ISO). No control
/// characters, no newlines, and bounded: this is a review input, never a prompt.
fn valid_schedule(s: &str) -> bool {
    !s.trim().is_empty() && s.len() <= 200 && !s.chars().any(char::is_control)
}

fn valid_id(s: &str) -> bool {
    !s.is_empty() && s.len() <= 128 && s.bytes().all(|b| b.is_ascii_alphanumeric() || b"_-".contains(&b))
}

/// Whether a Hermes home is `profile`'s: `<root>/profiles/<profile>` for a named profile, and for `default` the
/// root itself, which no `profiles` folder holds (K68).
fn home_of_profile(home: &std::path::Path, profile: &str) -> bool {
    let in_profiles = home.parent().and_then(|p| p.file_name()).is_some_and(|n| n == "profiles");
    if profile == "default" {
        !in_profiles
    } else {
        in_profiles && home.file_name().is_some_and(|n| n == profile)
    }
}

fn parse_intent(body: &[u8]) -> Option<Intent> {
    match serde_json::from_slice::<Intent>(body).ok()? {
        Intent::Pin { id, request_id, revision, pinned } => {
            (valid_id(&id) && valid_id(&request_id) && revision <= i64::MAX as u64)
                .then_some(Intent::Pin { id, request_id, revision, pinned })
        }
        Intent::Export { id } => valid_id(&id).then_some(Intent::Export { id }),
        Intent::Schedule { text } => valid_schedule(&text).then_some(Intent::Schedule { text }),
        Intent::Branch { id, request_id } => (valid_id(&id) && valid_id(&request_id))
            .then_some(Intent::Branch { id, request_id }),
    }
}

pub(crate) async fn handler(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    method: Method,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    if !state.limits.ws.check(addr.ip()) {
        return StatusCode::TOO_MANY_REQUESTS.into_response();
    }
    let h = |name| headers.get(name).and_then(|v| v.to_str().ok()).unwrap_or("");
    if crate::auth::verify(&state.devices.current(), &state.challenges, h("x-karga-device"), h("x-karga-nonce"), h("x-karga-sig")).is_err() {
        return StatusCode::UNAUTHORIZED.into_response();
    }
    let Some(home) = std::env::var_os("KARGA_PIN_HERMES_HOME").map(PathBuf::from) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let Some(python) = std::env::var_os("KARGA_PIN_PYTHON").map(PathBuf::from) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    if !home.is_absolute() || !python.is_absolute() {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !home_of_profile(&home, &state.cfg.profile) {
        // K68: the store this route reads and writes is the server's profile's, the one its phones reach.
        tracing::warn!("chat pins refused: KARGA_PIN_HERMES_HOME is not the home of this server's Hermes profile");
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    let intent = if method == Method::POST {
        let Some(intent) = parse_intent(&body) else { return StatusCode::BAD_REQUEST.into_response(); };
        Some(intent)
    } else {
        None
    };
    let Ok(_slot) = SLOTS.try_acquire() else { return StatusCode::SERVICE_UNAVAILABLE.into_response(); };
    // the id to remember a Branch fence under; `intent` itself is moved into the launch below
    let branch_request = match &intent {
        Some(Intent::Branch { request_id, .. }) => Some(request_id.clone()),
        _ => None,
    };
    let run = async {
        let mut command = tokio::process::Command::new(python);
        command
            .arg("-I").arg("-B").arg("-c")
            .arg(format!("import sys; sys.path.insert(0, sys.argv.pop(1));\n{ADAPTER}"))
            .arg(&state.cfg.hermes_root).arg(&home)
            .env_clear().env("PATH", "/usr/local/bin:/usr/bin:/bin").env("LANG", "C.UTF-8")
            .env("HOME", home.parent().unwrap_or(&home)).env("HERMES_HOME", &home)
            .stdin(Stdio::null()).stderr(Stdio::null()).stdout(Stdio::piped()).kill_on_drop(true);
        if let Some(intent) = intent {
            // K37: a Branch resend carries the fence its first attempt used, so the retry is EXACT and
            // replays Hermes' receipt. Only the bridge adds this; the phone's intent is {id, request_id}.
            let mut json = serde_json::to_value(&intent).ok()?;
            if let Intent::Branch { request_id, .. } = &intent {
                if let Some(fence) = state.branch_retries.get(request_id) {
                    json["fence"] = serde_json::json!({"revision": fence.revision, "generation": fence.generation});
                }
            }
            command.arg(serde_json::to_string(&json).ok()?);
        }
        let mut child = command.spawn().ok()?;
        let mut body = Vec::new();
        child.stdout.take()?.take(OUTPUT_LIMIT + 1).read_to_end(&mut body).await.ok()?;
        if body.len() as u64 > OUTPUT_LIMIT || !child.wait().await.ok()?.success() { return None; }
        serde_json::from_slice::<serde_json::Value>(body.split(|&b| b == b'\n').rev().find(|l| !l.is_empty())?).ok()
    };
    match tokio::time::timeout(Duration::from_secs(30), run).await {
        Ok(Some(mut value)) => {
            // the fence is the bridge's bookkeeping, not the phone's business: record it, then strip it
            if let Some(request_id) = &branch_request {
                let fence = value.get("fence").and_then(|f| serde_json::from_value::<crate::branch_retries::Fence>(f.clone()).ok());
                if value.get("status").and_then(|s| s.as_str()) == Some("ok") {
                    if let Some(fence) = fence {
                        state.branch_retries.remember(request_id, fence);
                    }
                }
            }
            if let Some(object) = value.as_object_mut() { object.remove("fence"); }
            axum::Json(value).into_response()
        }
        _ => StatusCode::SERVICE_UNAVAILABLE.into_response(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_pin_store_must_be_the_servers_profile() {
        use std::path::Path;
        assert!(home_of_profile(Path::new("/home/u/.hermes"), "default"));
        assert!(!home_of_profile(Path::new("/home/u/.hermes/profiles/work"), "default"));
        assert!(home_of_profile(Path::new("/home/u/.hermes/profiles/work"), "work"));
        assert!(!home_of_profile(Path::new("/home/u/.hermes/profiles/other"), "work"));
        assert!(!home_of_profile(Path::new("/home/u/.hermes"), "work"));
        assert!(!home_of_profile(Path::new("/home/u/work"), "work"));
    }

    #[test]
    fn only_a_fenced_pin_intent_is_accepted() {
        assert!(matches!(
            parse_intent(br#"{"op":"pin","id":"row_1","request_id":"write-1","revision":0,"pinned":true}"#),
            Some(Intent::Pin { .. })
        ));
        for body in [
            // tries to name another profile: not this route's to grant
            &br#"{"op":"pin","id":"row_1","request_id":"write-1","revision":0,"pinned":true,"profile":"other"}"#[..],
            // path-ish id
            &br#"{"op":"pin","id":"../row_1","request_id":"write-1","revision":0,"pinned":true}"#[..],
            // no revision: an unfenced write
            &br#"{"op":"pin","id":"row_1","request_id":"write-1","pinned":false}"#[..],
            // the pre-intent shape (no op) is no longer accepted
            &br#"{"id":"row_1","request_id":"write-1","revision":0,"pinned":true}"#[..],
        ] { assert!(parse_intent(body).is_none(), "{body:?}"); }
    }

    #[test]
    fn an_export_intent_is_a_bare_read_and_accepts_no_extra_fields() {
        assert!(matches!(
            parse_intent(br#"{"op":"export","id":"row_1"}"#),
            Some(Intent::Export { .. })
        ));
        // K34: the format and redaction are fixed server-side; a client cannot choose them.
        assert!(parse_intent(br#"{"op":"export","id":"row_1","format":"json"}"#).is_none());
        assert!(parse_intent(br#"{"op":"export","id":"row_1","redact":false}"#).is_none());
        assert!(parse_intent(br#"{"op":"export","id":"../etc"}"#).is_none());
        assert!(parse_intent(br#"{"op":"delete","id":"row_1"}"#).is_none());
    }

    #[test]
    fn a_schedule_intent_is_short_free_text_without_control_characters() {
        assert!(matches!(
            parse_intent(br#"{"op":"schedule","text":"every monday 9am"}"#),
            Some(Intent::Schedule { .. })
        ));
        assert!(parse_intent(br#"{"op":"schedule","text":""}"#).is_none());
        assert!(parse_intent(br#"{"op":"schedule","text":"   "}"#).is_none());
        assert!(parse_intent(br#"{"op":"schedule","text":"every\n30m"}"#).is_none(), "no newlines");
        assert!(parse_intent(&format!(r#"{{"op":"schedule","text":"{}"}}"#, "x".repeat(201)).as_bytes()).is_none());
        // it is a review input, not an instruction: nothing else rides along
        assert!(parse_intent(br#"{"op":"schedule","text":"0 9 * * *","profile":"other"}"#).is_none());
    }

    #[test]
    fn a_branch_intent_is_the_stored_id_and_a_retained_request_id() {
        assert!(matches!(
            parse_intent(br#"{"op":"branch","id":"row_1","request_id":"branch-attempt-1"}"#),
            Some(Intent::Branch { .. })
        ));
        // the client never supplies the fence: the adapter reads it from the owner after resume
        assert!(parse_intent(br#"{"op":"branch","id":"row_1","request_id":"k","expected_revision":2}"#).is_none());
        assert!(parse_intent(br#"{"op":"branch","id":"row_1"}"#).is_none(), "request_id is required");
        assert!(parse_intent(br#"{"op":"branch","id":"../x","request_id":"k"}"#).is_none());
    }
}
