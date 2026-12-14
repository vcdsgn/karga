//! Notifications (BRIEF K44): the per-server mode as paired phones see it,
//! and the key check the setup wizard runs for Instant.
//!
//! The mode lives on the server (`karga setup` owns it); Android reports
//! it and never picks a second one. `GET /v1/notifications` hands a signed,
//! paired device the mode in force, the Time-based interval, and — for
//! Instant — the project's PUBLIC client settings. The private key never
//! leaves this machine: it is not in this module's output, not in logs, and
//! not in the cache file read here (that file holds what a Firebase Android
//! app would otherwise bundle: project number, app id, API key).

use crate::config::NotificationMode;
use base64::Engine as _;
use crate::fcm::TestOutcome;
use crate::proxy::AppState;
use axum::extract::{ConnectInfo, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use serde::{Deserialize, Serialize};
use std::io::Write as _;
use std::net::SocketAddr;
use std::path::Path;
use std::sync::Arc;

/// The one Android package the wizard registers and the phone is built as.
pub const ANDROID_PACKAGE: &str = "com.karga.android";

// ── What the phone sees ────────────────────────────────────────────────────

/// What a phone may learn about Instant. Each value maps to one sheet in the
/// design (F30): `ready`, or the specific thing to do next.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InstantStatus {
    /// The key checked out and the client settings are cached.
    Ready,
    /// Mode is Instant but no service-account file is there (or the
    /// `[push]` pipeline is switched off).
    KeyMissing,
    /// Google refused the key at the last check.
    KeyRejected,
    /// The project's Cloud Messaging API is switched off.
    MessagingDisabled,
    /// A key file exists but was never checked (cache absent).
    Unverified,
    /// The project has no Android app registered for [`ANDROID_PACKAGE`].
    /// Never answered today, and kept because it is the wire's own list: the
    /// client (F30) has its sheet for it and reads the word. A key check that
    /// finds no app refuses the key before Instant is switched on
    /// ([`Refusal::AppNotRegistered`]), so no phone reaches this state.
    #[allow(dead_code)]
    AppNotRegistered,
}

impl InstantStatus {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Ready => "ready",
            Self::KeyMissing => "key_missing",
            Self::KeyRejected => "key_rejected",
            Self::MessagingDisabled => "messaging_disabled",
            Self::Unverified => "unverified",
            Self::AppNotRegistered => "app_not_registered",
        }
    }
}

/// The project's public client settings, as the key check caches them
/// (`[push] client_file`). None of these is a secret: they are what
/// `google-services.json` would have baked into the APK. The private key
/// is deliberately not here and never will be.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FirebaseClient {
    /// The Firebase project id (same as the service account's).
    pub project_id: String,
    /// The project NUMBER — FCM's sender id.
    pub sender_id: String,
    /// The Android app id (`1:<number>:android:<hash>`).
    pub application_id: String,
    /// The Android app's API key.
    pub api_key: String,
    /// Unix time of the check that produced this.
    pub verified_at: u64,
    /// The last check's verdict, so a later refusal survives a restart.
    #[serde(default)]
    pub status: CacheStatus,
}

/// The key's health as last established by a check or a send.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum CacheStatus {
    #[default]
    Verified,
    KeyRejected,
    MessagingDisabled,
}

impl FirebaseClient {
    /// Exactly the four fields the phone builds its Firebase options from.
    pub fn public_json(&self) -> serde_json::Value {
        serde_json::json!({
            "project_id": self.project_id,
            "sender_id": self.sender_id,
            "application_id": self.application_id,
            "api_key": self.api_key,
        })
    }
}

pub fn load_client(path: &Path) -> Option<FirebaseClient> {
    let raw = std::fs::read_to_string(path).ok()?;
    match serde_json::from_str(&raw) {
        Ok(c) => Some(c),
        Err(e) => {
            tracing::warn!(error = %e, "firebase client cache unreadable; ignoring");
            None
        }
    }
}

/// Write the client cache atomically, readable by the owner only (it sits
/// beside the key; the restriction is for uniformity, not secrecy).
pub fn save_client(path: &Path, client: &FirebaseClient) -> std::io::Result<()> {
    use std::os::unix::fs::OpenOptionsExt;
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir)?;
    }
    let tmp = path.with_extension(format!("tmp-{}", std::process::id()));
    let body = serde_json::to_string_pretty(client).map_err(std::io::Error::other)?;
    let mut f = std::fs::OpenOptions::new()
        .create(true)
        .truncate(true)
        .write(true)
        .mode(0o600)
        .open(&tmp)?;
    f.write_all(body.as_bytes())?;
    f.flush()?;
    drop(f);
    std::fs::rename(&tmp, path)
}

/// The server facts the view is built from — kept separate from
/// [`AppState`] so the mapping is testable without a daemon.
#[derive(Debug, Clone)]
pub struct PushView<'a> {
    pub enabled: bool,
    pub project_id: &'a str,
    pub key_present: bool,
    pub client_file: &'a Path,
    /// The asking device has a registered token here.
    pub registered: bool,
}

/// `GET /v1/notifications`' body. `instant` is null unless the mode is
/// Instant; `firebase` is present only once the key is checked.
pub fn view(mode: NotificationMode, interval_minutes: u32, push: PushView<'_>) -> serde_json::Value {
    let mut v = serde_json::json!({
        "mode": mode.as_str(),
        "interval_minutes": interval_minutes,
        "instant": serde_json::Value::Null,
    });
    if mode != NotificationMode::Instant {
        return v;
    }
    let status = instant_status(&push);
    // The public client settings go out only once the key is checked.
    let firebase = match status {
        InstantStatus::Ready => load_client(push.client_file)
            .map(|c| c.public_json())
            .unwrap_or(serde_json::Value::Null),
        _ => serde_json::Value::Null,
    };
    v["instant"] = serde_json::json!({
        "status": status.as_str(),
        "project_id": push.project_id,
        "registered": push.registered,
        "firebase": firebase,
    });
    v
}

/// How ready Instant is on this server, from the facts the view is built on.
/// The wizard's "Manage notifications" reads the same rule from the files.
pub fn instant_status(push: &PushView<'_>) -> InstantStatus {
    let ours = |c: &FirebaseClient| !push.project_id.is_empty() && c.project_id == push.project_id;
    match load_client(push.client_file).filter(|c| ours(c)) {
        Some(c) => match c.status {
            CacheStatus::Verified => InstantStatus::Ready,
            CacheStatus::KeyRejected => InstantStatus::KeyRejected,
            CacheStatus::MessagingDisabled => InstantStatus::MessagingDisabled,
        },
        None if !push.enabled || !push.key_present => InstantStatus::KeyMissing,
        None => InstantStatus::Unverified,
    }
}

/// What the wizard's "Manage notifications" needs to know about this server,
/// read from its own files. Nothing is asked over the network.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct ServerState {
    /// Instant can send now: a checked key, and the pipeline on.
    pub instant_ready: bool,
    /// Paired phones that registered for notifications: `(name, fingerprint)`.
    pub phones: Vec<(String, String)>,
}

/// [`ServerState`] for the server configured at `config`. A config that
/// cannot be read gives an empty state: nothing is ready, no phone to test.
pub fn server_state(config: &Path) -> ServerState {
    let mut state = ServerState::default();
    let Ok(cfg) = crate::config::load_raw(config) else {
        return state;
    };
    let mode = cfg.notifications.mode(cfg.push.enabled);
    state.instant_ready = mode == NotificationMode::Instant
        && !cfg.push.dry_run
        && instant_status(&PushView {
            enabled: cfg.push.enabled,
            project_id: &cfg.push.project_id,
            key_present: cfg.push.service_account_file.is_file(),
            client_file: &cfg.push.client_file,
            registered: false,
        }) == InstantStatus::Ready;
    if state.instant_ready {
        // Only a phone that registered for notifications can be woken.
        if let Ok(entries) = crate::cli::list_entries(config) {
            let registered = crate::fcm::PushState::load(cfg.push.state_file.clone()).registered();
            state.phones = entries
                .into_iter()
                .filter(|(_, fingerprint, _)| registered.iter().any(|(r, _)| r == fingerprint))
                .map(|(name, fingerprint, _)| {
                    let name = if name == "-" { "(unnamed)".to_string() } else { name };
                    (name, fingerprint)
                })
                .collect();
        }
    }
    state
}

impl AppState {
    /// The view for one device, from the live config and push state.
    pub fn notifications_view(&self, device: &str) -> serde_json::Value {
        view(
            self.cfg.notifications.mode(self.push.enabled()),
            self.cfg.notifications.interval_minutes,
            PushView {
                enabled: self.push.enabled(),
                project_id: &self.cfg.push.project_id,
                key_present: self.cfg.push.service_account_file.is_file(),
                client_file: &self.cfg.push.client_file,
                registered: self
                    .push
                    .state()
                    .registered()
                    .iter()
                    .any(|(f, _)| f == device),
            },
        )
    }
}

/// Same handshake as every signed device route (`x-karga-device|nonce|sig`,
/// single-use nonce). Returns the device FINGERPRINT — the name tokens are
/// registered under — or the status to answer.
pub(crate) fn authenticate(
    state: &AppState,
    addr: &SocketAddr,
    headers: &HeaderMap,
    path: &str,
) -> Result<String, StatusCode> {
    if !state.limits.ws.check(addr.ip()) {
        state.metrics.rate_limited_ws();
        return Err(StatusCode::TOO_MANY_REQUESTS);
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
        tracing::warn!(ip = %addr.ip(), reason, path, "api request rejected");
        return Err(StatusCode::UNAUTHORIZED);
    }
    Ok(crate::proxy::device_fingerprint(&device))
}

/// `GET /v1/notifications` — the mode in force for the asking device's
/// server, with the project's public client settings when Instant is
/// ready. Nothing here is secret (see the module note).
pub async fn get(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Response {
    let device = match authenticate(&state, &addr, &headers, "/v1/notifications") {
        Ok(d) => d,
        Err(status) => return status.into_response(),
    };
    let mode = state.cfg.notifications.mode(state.push.enabled());
    tracing::info!(path = "/v1/notifications", mode = mode.as_str(), "notifications served");
    axum::Json(state.notifications_view(&device)).into_response()
}

/// `POST /v1/notifications/test` — send one test notification to the
/// asking device. `accepted` is Google's answer, never proof of receipt.
pub async fn test(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Response {
    let device = match authenticate(&state, &addr, &headers, "/v1/notifications/test") {
        Ok(d) => d,
        Err(status) => return status.into_response(),
    };
    let outcome = state.push.test_push(&device).await;
    let (status, body) = match outcome {
        TestOutcome::Accepted => (
            StatusCode::OK,
            serde_json::json!({ "accepted": true, "project": state.push.project_id() }),
        ),
        TestOutcome::Off => (StatusCode::CONFLICT, json_err("off")),
        TestOutcome::NotReady | TestOutcome::DryRun => (StatusCode::CONFLICT, json_err("not_ready")),
        TestOutcome::NotRegistered => (StatusCode::CONFLICT, json_err("not_registered")),
        TestOutcome::Rejected => (StatusCode::BAD_GATEWAY, json_err("rejected")),
        TestOutcome::Failed => (StatusCode::INTERNAL_SERVER_ERROR, json_err("failed")),
        TestOutcome::Unreachable => (StatusCode::BAD_GATEWAY, json_err("unreachable")),
    };
    tracing::info!(path = "/v1/notifications/test", outcome = ?outcome, "push test");
    (status, axum::Json(body)).into_response()
}

fn json_err(error: &str) -> serde_json::Value {
    serde_json::json!({ "accepted": false, "error": error })
}

// ── The key check (the wizard's Instant step) ──────────────────────────────

/// The Google endpoints the key check talks to. Production is Google; the
/// tests point every one of them at a local mock.
#[derive(Debug, Clone)]
pub struct GoogleEndpoints {
    /// OAuth token exchange (`POST`, JWT-bearer grant).
    pub oauth_url: String,
    /// FCM send, probed with an EMPTY message (`{project}`).
    pub fcm_send_fmt: String,
    /// Firebase management API: the project (`{project}`) → its number.
    pub project_fmt: String,
    /// …its Android apps (`{project}`).
    pub android_apps_fmt: String,
    /// …one app's config (`{project}`, `{app}`) → its API key.
    pub android_app_config_fmt: String,
}

impl GoogleEndpoints {
    pub fn production() -> Self {
        Self {
            oauth_url: "https://oauth2.googleapis.com/token".into(),
            fcm_send_fmt: "https://fcm.googleapis.com/v1/projects/{project}/messages:send".into(),
            project_fmt: "https://firebase.googleapis.com/v1beta1/projects/{project}".into(),
            android_apps_fmt: "https://firebase.googleapis.com/v1beta1/projects/{project}/androidApps".into(),
            android_app_config_fmt:
                "https://firebase.googleapis.com/v1beta1/projects/{project}/androidApps/{app}/config".into(),
        }
    }

    /// The same endpoints on a local mock. Only this module's tests use it.
    #[cfg(test)]
    pub fn local(addr: SocketAddr) -> Self {
        let base = format!("http://{addr}");
        Self {
            oauth_url: format!("{base}/token"),
            fcm_send_fmt: format!("{base}/v1/projects/{{project}}/messages:send"),
            project_fmt: format!("{base}/v1beta1/projects/{{project}}"),
            android_apps_fmt: format!("{base}/v1beta1/projects/{{project}}/androidApps"),
            android_app_config_fmt: format!(
                "{base}/v1beta1/projects/{{project}}/androidApps/{{app}}/config"
            ),
        }
    }
}

/// Reading the project's client settings needs a wider scope than sending.
const CLOUD_PLATFORM_SCOPE: &str = "https://www.googleapis.com/auth/cloud-platform";

/// Why a key was not accepted. One variant per refusal screen (F21). None
/// carries a secret: at most a Google error status ever reaches a log.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Refusal {
    FileNotFound,
    NotAKeyFile,
    KeyRejected,
    MessagingDisabled,
    /// The Firebase management API is switched off for the project, so the
    /// client settings cannot be looked up yet.
    ManagementDisabled,
    AppNotRegistered,
    Unreachable,
}

impl Refusal {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::FileNotFound => "file_not_found",
            Self::NotAKeyFile => "not_a_key_file",
            Self::KeyRejected => "key_rejected",
            Self::MessagingDisabled => "messaging_disabled",
            Self::ManagementDisabled => "management_disabled",
            Self::AppNotRegistered => "app_not_registered",
            Self::Unreachable => "unreachable",
        }
    }

    /// The page that fixes this refusal, when one exists (the wizard offers
    /// it as a copy key — F21.04). A project id is not a secret.
    pub fn recovery_link(&self, project: &str) -> Option<String> {
        match self {
            Self::MessagingDisabled => Some(format!(
                "https://console.firebase.google.com/project/{project}/settings/cloudmessaging"
            )),
            Self::ManagementDisabled => Some(format!(
                "https://console.cloud.google.com/apis/library/firebase.googleapis.com?project={project}"
            )),
            _ => None,
        }
    }
}

/// The steps of the key check, in order.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Step {
    /// Reading and parsing what the user gave.
    File,
    /// The token exchange.
    Token,
    /// The empty-message probe.
    Messaging,
    /// The project lookup.
    Project,
    /// The Android-apps lookup.
    AndroidApps,
    /// The app-config lookup.
    AppConfig,
}

/// Where the key check stopped — for the journal and the tests: the step
/// and the HTTP status. Never a body, never a token. `detail` is the
/// transport's own wording when nothing answered, or `unexpected shape`
/// when Google answered 200 with something this code does not read.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Stopped {
    pub refusal: Refusal,
    pub step: Step,
    pub status: Option<u16>,
    pub detail: Option<String>,
}

impl Stopped {
    fn at(refusal: Refusal, step: Step) -> Self {
        Self {
            refusal,
            step,
            status: None,
            detail: None,
        }
    }

    fn http(refusal: Refusal, step: Step, status: u16) -> Self {
        Self {
            refusal,
            step,
            status: Some(status),
            detail: None,
        }
    }

    fn transport(refusal: Refusal, step: Step, detail: &str) -> Self {
        Self {
            refusal,
            step,
            status: None,
            detail: Some(detail.to_string()),
        }
    }

    /// Google answered 200 and the reply could not be read: a bug to fix,
/// not a network fault. The user still sees the short refusal; the
    /// journal sees this.
    fn shape(step: Step) -> Self {
        Self {
            refusal: Refusal::Unreachable,
            step,
            status: Some(200),
            detail: Some("unexpected shape".into()),
        }
    }
}

/// A key that checked out: the project and its public client settings.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Verified {
    pub project_id: String,
    pub client: FirebaseClient,
}

/// Check the key file at `path` with Google. Sends no push (see
/// [`classify_messaging_probe`]). The wizard checks a pasted key through
/// [`verify_key_json`]; this form is what the live checks under `tests/e2e`
/// run against a real key file. They are built against this crate without
/// `cfg(test)`, so the compiler cannot see that use.
#[allow(dead_code)]
pub async fn verify_key_file(path: &Path, e: &GoogleEndpoints) -> Result<Verified, Stopped> {
    let raw = std::fs::read(path).map_err(|_| Stopped::at(Refusal::FileNotFound, Step::File))?;
    let json =
        String::from_utf8(raw).map_err(|_| Stopped::at(Refusal::NotAKeyFile, Step::File))?;
    verify_key_json(&json, e).await
}

/// Same, for a pasted key. The text stays in memory for this call only.
pub async fn verify_key_json(json: &str, e: &GoogleEndpoints) -> Result<Verified, Stopped> {
    let sa = crate::fcm::ServiceAccount::from_json_str(json)
        .map_err(|_| Stopped::at(Refusal::NotAKeyFile, Step::File))?;
    let outcome = check(&sa, e).await;
    if let Err(s) = &outcome {
        // Step and status only — never a body, never a token.
        tracing::warn!(
            refusal = s.refusal.as_str(),
            step = ?s.step,
            status = s.status,
            detail = s.detail.as_deref().unwrap_or(""),
            "firebase key check stopped"
        );
    }
    outcome
}

async fn check(sa: &crate::fcm::ServiceAccount, e: &GoogleEndpoints) -> Result<Verified, Stopped> {
    let token = exchange(sa, &e.oauth_url).await?;
    check_messaging(&sa.project_id, &token, e).await?;
    lookup_client(&sa.project_id, &token, e).await
}

async fn exchange(
    sa: &crate::fcm::ServiceAccount,
    oauth_url: &str,
) -> Result<String, Stopped> {
    let jwt = sa
        .mint_jwt_scoped(crate::fcm::now_unix(), oauth_url, CLOUD_PLATFORM_SCOPE)
        .map_err(|_| Stopped::at(Refusal::NotAKeyFile, Step::Token))?;
    let grant = serde_json::json!({
        "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
        "assertion": jwt,
    });
    let resp = crate::fcm::http_post_bearer(oauth_url, None, &grant.to_string())
        .await
        .map_err(|e| Stopped::transport(Refusal::Unreachable, Step::Token, &e))?;
    classify_oauth(resp.status, &resp.body)
        .map_err(|r| Stopped::http(r, Step::Token, resp.status))
}

/// 200 → the token. Google answers a deleted or unknown key, or a signature
/// it cannot verify, with 400 `invalid_grant` / `invalid_client`.
fn classify_oauth(status: u16, body: &str) -> Result<String, Refusal> {
    if status == 200 {
        return serde_json::from_str::<serde_json::Value>(body)
            .ok()
            .and_then(|v| v["access_token"].as_str().map(str::to_string))
            .ok_or(Refusal::Unreachable);
    }
    match status {
        400 | 401 => Err(Refusal::KeyRejected),
        _ => Err(Refusal::Unreachable),
    }
}

async fn check_messaging(
    project: &str,
    token: &str,
    e: &GoogleEndpoints,
) -> Result<(), Stopped> {
    let url = e.fcm_send_fmt.replace("{project}", project);
    let resp = crate::fcm::http_post_bearer(&url, Some(token), "{}")
        .await
        .map_err(|e| Stopped::transport(Refusal::Unreachable, Step::Messaging, &e))?;
    classify_messaging_probe(resp.status, &resp.body)
        .map_err(|r| Stopped::http(r, Step::Messaging, resp.status))
}

/// The probe posts an EMPTY message: Google refuses it with 400 the moment
/// the API is on, and with 403 plus its "not used / disabled" text while
/// the API is off. Nothing reaches a phone either way.
fn classify_messaging_probe(status: u16, body: &str) -> Result<(), Refusal> {
    match status {
        400 | 200 => Ok(()),
        403 if service_disabled(body) => Err(Refusal::MessagingDisabled),
        401 | 403 => Err(Refusal::KeyRejected),
        _ => Err(Refusal::Unreachable),
    }
}

async fn lookup_client(project: &str, token: &str, e: &GoogleEndpoints) -> Result<Verified, Stopped> {
    let resp = crate::fcm::http_get_bearer(&e.project_fmt.replace("{project}", project), token)
        .await
        .map_err(|e| Stopped::transport(Refusal::Unreachable, Step::Project, &e))?;
    if resp.status != 200 {
        let r = classify_management(resp.status, &resp.body);
        return Err(Stopped::http(r, Step::Project, resp.status));
    }
    let Some(sender_id) = parse_project_number(&resp.body) else {
        return Err(Stopped::shape(Step::Project));
    };
    let resp =
        crate::fcm::http_get_bearer(&e.android_apps_fmt.replace("{project}", project), token)
            .await
            .map_err(|e| Stopped::transport(Refusal::Unreachable, Step::AndroidApps, &e))?;
    if resp.status != 200 {
        let r = classify_management(resp.status, &resp.body);
        return Err(Stopped::http(r, Step::AndroidApps, resp.status));
    }
    let Some(app_id) = pick_android_app(&resp.body) else {
        return Err(Stopped::at(Refusal::AppNotRegistered, Step::AndroidApps));
    };
    let url = e
        .android_app_config_fmt
        .replace("{project}", project)
        .replace("{app}", &app_id);
    let resp = crate::fcm::http_get_bearer(&url, token)
        .await
        .map_err(|e| Stopped::transport(Refusal::Unreachable, Step::AppConfig, &e))?;
    if resp.status != 200 {
        let r = classify_management(resp.status, &resp.body);
        return Err(Stopped::http(r, Step::AppConfig, resp.status));
    }
    // The endpoint answers with the generated file itself (live check,
    // 24 Nov): read OUR client's app id and API key out of it.
    let settings = parse_app_config(&resp.body).map_err(|missing| match missing {
        Missing::NotOurs => Stopped::at(Refusal::AppNotRegistered, Step::AppConfig),
        Missing::Shape => Stopped::shape(Step::AppConfig),
    })?;
    Ok(Verified {
        project_id: project.to_string(),
        client: FirebaseClient {
            project_id: project.to_string(),
            sender_id,
            application_id: settings
                .application_id
                .filter(|a| !a.is_empty())
                .unwrap_or(app_id),
            api_key: settings.api_key,
            verified_at: crate::fcm::now_unix(),
            status: CacheStatus::Verified,
        },
    })
}

/// The KEY PATHS of Google's three answers, every value replaced by its
/// type — for the live check when a reply lacks the expected shape. Never
/// a value, so never a secret.
///
/// No screen calls it: it is the shape diagnostic of the live check
/// (`tests/e2e/notifications_live.rs`, ignored by default), which is built
/// against this crate without `cfg(test)`, so the compiler cannot see that
/// use. The two helpers below are reachable from here alone.
#[allow(dead_code)]
pub async fn shapes(
    json: &str,
    e: &GoogleEndpoints,
) -> Result<Vec<(&'static str, serde_json::Value)>, Stopped> {
    let sa = crate::fcm::ServiceAccount::from_json_str(json)
        .map_err(|_| Stopped::at(Refusal::NotAKeyFile, Step::File))?;
    let token = exchange(&sa, &e.oauth_url).await?;
    let project = sa.project_id.as_str();
    let stopped = |step, e: String| Stopped::transport(Refusal::Unreachable, step, &e);
    let mut out = Vec::new();
    let a = crate::fcm::http_get_bearer(&e.project_fmt.replace("{project}", project), &token)
        .await
        .map_err(|x| stopped(Step::Project, x))?;
    out.push((
        "project",
        serde_json::json!({ "status": a.status, "shape": skeleton(&serde_json::from_str(&a.body).unwrap_or(serde_json::Value::Null)) }),
    ));
    let b = crate::fcm::http_get_bearer(&e.android_apps_fmt.replace("{project}", project), &token)
        .await
        .map_err(|x| stopped(Step::AndroidApps, x))?;
    let apps: serde_json::Value = serde_json::from_str(&b.body).unwrap_or(serde_json::Value::Null);
    out.push((
        "androidApps",
        serde_json::json!({ "status": b.status, "shape": skeleton(&apps) }),
    ));
    let app = pick_android_app(&b.body).or_else(|| {
        apps["apps"]
            .as_array()
            .and_then(|x| x.first())
            .and_then(|x| x["appId"].as_str())
            .map(str::to_string)
    });
    if let Some(app) = app {
        let url = e
            .android_app_config_fmt
            .replace("{project}", project)
            .replace("{app}", &app);
        let c = crate::fcm::http_get_bearer(&url, &token)
            .await
            .map_err(|x| stopped(Step::AppConfig, x))?;
        let value: serde_json::Value =
            serde_json::from_str(&c.body).unwrap_or(serde_json::Value::Null);
        out.push((
            "androidAppConfig",
            serde_json::json!({ "status": c.status, "shape": skeleton(&value),
                                "configFileContents": describe_config_file(&value) }),
        ));
    }
    Ok(out)
}

/// A value's key paths with each leaf replaced by its type name.
#[allow(dead_code)] // reachable from `shapes` alone, and from one test
fn skeleton(v: &serde_json::Value) -> serde_json::Value {
    match v {
        serde_json::Value::Object(m) => serde_json::Value::Object(
            m.iter().map(|(k, x)| (k.clone(), skeleton(x))).collect(),
        ),
        serde_json::Value::Array(a) => {
            serde_json::Value::Array(a.iter().take(2).map(skeleton).collect())
        }
        other => serde_json::json!(match other {
            serde_json::Value::Bool(_) => "bool",
            serde_json::Value::Number(_) => "number",
            serde_json::Value::String(_) => "string",
            _ => "null",
        }),
    }
}

fn classify_management(status: u16, body: &str) -> Refusal {
    if service_disabled(body) {
        Refusal::ManagementDisabled
    } else if matches!(status, 401 | 403) {
        Refusal::KeyRejected
    } else {
        Refusal::Unreachable
    }
}

/// Google's wording for an API that is switched off for the project.
fn service_disabled(body: &str) -> bool {
    let l = body.to_ascii_lowercase();
    l.contains("service_disabled")
        || l.contains("has not been used in project")
        || (l.contains("is disabled") && l.contains("enable"))
}

/// `projectNumber` arrives as a string (protobuf int64); accept a bare
/// number too.
fn parse_project_number(body: &str) -> Option<String> {
    let v: serde_json::Value = serde_json::from_str(body).ok()?;
    match &v["projectNumber"] {
        serde_json::Value::String(s) => Some(s.clone()),
        serde_json::Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}

/// The registered Android app with OUR package name → its app id.
fn pick_android_app(body: &str) -> Option<String> {
    let v: serde_json::Value = serde_json::from_str(body).ok()?;
    v["apps"]
        .as_array()?
        .iter()
        .find(|a| a["packageName"] == ANDROID_PACKAGE)?
        ["appId"]
        .as_str()
        .map(str::to_string)
}

/// The generated file's text. Google declares `configFileContents` as
/// bytes, and JSON carries bytes as base64; plain JSON text is accepted
/// too, so either encoding reads.
fn config_file_text(v: &serde_json::Value) -> Option<String> {
    let raw = v["configFileContents"].as_str()?;
    let cleaned: String = raw.chars().filter(|c| !c.is_whitespace()).collect();
    if let Ok(bytes) = base64::engine::general_purpose::STANDARD.decode(&cleaned) {
        if let Ok(text) = String::from_utf8(bytes) {
            return Some(text);
        }
    }
    Some(raw.to_string())
}

/// Which encoding the reply used — for the diagnostic; never the content.
#[allow(dead_code)] // reachable from `shapes` alone
fn describe_config_file(v: &serde_json::Value) -> &'static str {
    match config_file_text(v) {
        Some(text) if serde_json::from_str::<serde_json::Value>(&text).is_ok() => {
            if v["configFileContents"].as_str().is_some_and(|r| r.trim_start().starts_with('{')) {
                "JSON text"
            } else {
                "base64 of a JSON object"
            }
        }
        Some(_) => "text that is not JSON",
        None => "absent",
    }
}

/// Why an app-config reply yielded nothing: it is not for our package, or
/// it cannot be read.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Missing {
    NotOurs,
    Shape,
}

struct AppSettings {
    application_id: Option<String>,
    api_key: String,
}

/// The config endpoint answers `{configFilename, configFileContents}`:
/// the generated file as a JSON string. Inside it, the client entry whose
/// package is ours carries `mobilesdk_app_id` and `api_key[0].current_key`.
/// A bare `apiKey` (top level, or under `config`) is still accepted, so an
/// older reply shape is not a refusal.
fn parse_app_config(body: &str) -> Result<AppSettings, Missing> {
    let v: serde_json::Value = serde_json::from_str(body).map_err(|_| Missing::Shape)?;
    if let Some(text) = config_file_text(&v) {
        let file: serde_json::Value =
            serde_json::from_str(&text).map_err(|_| Missing::Shape)?;
        let client = file["client"]
            .as_array()
            .and_then(|c| {
                c.iter().find(|c| {
                    c["client_info"]["android_client_info"]["package_name"] == ANDROID_PACKAGE
                })
            })
            .ok_or(Missing::NotOurs)?;
        let api_key = client["api_key"]
            .as_array()
            .and_then(|k| k.first())
            .and_then(|k| k["current_key"].as_str())
            .filter(|k| !k.is_empty())
            .ok_or(Missing::Shape)?
            .to_string();
        let application_id = client["client_info"]["mobilesdk_app_id"]
            .as_str()
            .map(str::to_string);
        return Ok(AppSettings {
            application_id,
            api_key,
        });
    }
    let api_key = v["apiKey"]
        .as_str()
        .or_else(|| v["config"]["apiKey"].as_str())
        .filter(|k| !k.is_empty())
        .ok_or(Missing::Shape)?
        .to_string();
    Ok(AppSettings {
        application_id: None,
        api_key,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    fn tmp(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("karga-notify-{}-{}", std::process::id(), name));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir.join("firebase-client.json")
    }

    fn client(status: CacheStatus) -> FirebaseClient {
        FirebaseClient {
            project_id: "karga-1234".into(),
            sender_id: "1234567890".into(),
            application_id: "1:1234567890:android:abc".into(),
            api_key: "AIza-public".into(),
            verified_at: 7,
            status,
        }
    }

    #[test]
    fn off_and_time_carry_no_instant_block() {
        for (mode, minutes) in [(NotificationMode::Off, 15), (NotificationMode::Time, 30)] {
            let v = view(
                mode,
                minutes,
                PushView {
                    enabled: false,
                    project_id: "",
                    key_present: false,
                    client_file: Path::new("/nonexistent/client.json"),
                    registered: false,
                },
            );
            assert_eq!(v["mode"], mode.as_str());
            assert_eq!(v["interval_minutes"], minutes);
            assert!(v["instant"].is_null(), "{mode:?} must not claim Instant facts");
        }
    }

    #[test]
    fn instant_says_what_is_missing_before_it_says_ready() {
        let client_file = tmp("states");
        let push = |enabled: bool, key_present: bool| PushView {
            enabled,
            project_id: "karga-1234",
            key_present,
            client_file: &client_file,
            registered: true,
        };
        assert_eq!(
            view(NotificationMode::Instant, 15, push(false, false))["instant"]["status"],
            "key_missing"
        );
        assert_eq!(
            view(NotificationMode::Instant, 15, push(true, false))["instant"]["status"],
            "key_missing"
        );
        let unverified = view(NotificationMode::Instant, 15, push(true, true));
        assert_eq!(unverified["instant"]["status"], "unverified");
        assert!(unverified["instant"]["firebase"].is_null());
        assert_eq!(unverified["instant"]["registered"], true);

        // A refusal found by the last check outlives the restart.
        save_client(&client_file, &client(CacheStatus::MessagingDisabled)).unwrap();
        let refused = view(NotificationMode::Instant, 15, push(true, true));
        assert_eq!(refused["instant"]["status"], "messaging_disabled");
        assert!(refused["instant"]["firebase"].is_null());

        save_client(&client_file, &client(CacheStatus::Verified)).unwrap();
        let ready = view(NotificationMode::Instant, 15, push(true, true));
        assert_eq!(ready["instant"]["status"], "ready");
        assert_eq!(ready["instant"]["firebase"]["sender_id"], "1234567890");
        assert_eq!(ready["instant"]["firebase"]["api_key"], "AIza-public");

        // A cache for another project is not this server's key.
        let other = PushView {
            project_id: "other-9876",
            ..push(true, true)
        };
        assert_eq!(
            view(NotificationMode::Instant, 15, other)["instant"]["status"],
            "unverified"
        );

        // The things that must never travel.
        let text = ready.to_string();
        for secret in ["private_key", "client_email", "BEGIN"] {
            assert!(!text.contains(secret), "leaked {secret}");
        }
        let _ = std::fs::remove_dir_all(client_file.parent().unwrap());
    }

    #[test]
    fn client_cache_is_written_for_the_owner_only() {
        let path = tmp("perms");
        save_client(&path, &client(CacheStatus::Verified)).unwrap();
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = std::fs::metadata(&path).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o600);
        }
        assert_eq!(load_client(&path).unwrap().application_id, "1:1234567890:android:abc");
        let _ = std::fs::remove_dir_all(path.parent().unwrap());
    }

    #[test]
    fn google_answers_are_classified_into_the_one_refusal() {
        use Refusal::*;
        let disabled = r#"{"error":{"code":403,"message":"Cloud Messaging API has not been used in project 123 before or it is disabled. Enable it by visiting https://console.developer.google.com/apis/api/fcm.googleapis.com/overview?project=123 then retry.","status":"PERMISSION_DENIED"}}"#;
        assert_eq!(classify_messaging_probe(400, "{}"), Ok(()));
        assert_eq!(classify_messaging_probe(403, disabled), Err(MessagingDisabled));
        assert_eq!(classify_messaging_probe(403, r#"{"error":"denied"}"#), Err(KeyRejected));
        assert_eq!(classify_messaging_probe(401, ""), Err(KeyRejected));
        assert_eq!(classify_messaging_probe(500, ""), Err(Unreachable));
        assert_eq!(classify_oauth(200, r#"{"access_token":"t"}"#), Ok("t".to_string()));
        assert_eq!(classify_oauth(400, r#"{"error":"invalid_grant"}"#), Err(KeyRejected));
        assert_eq!(classify_oauth(503, ""), Err(Unreachable));
        assert_eq!(classify_management(403, disabled), ManagementDisabled);
        assert_eq!(classify_management(403, "denied"), KeyRejected);
        assert_eq!(classify_management(404, ""), Unreachable);
        assert_eq!(
            parse_project_number(r#"{"projectId":"p","projectNumber":"42"}"#).as_deref(),
            Some("42")
        );
        assert_eq!(
            pick_android_app(
                r#"{"apps":[{"appId":"1:1:android:zzz","packageName":"com.other.app"},{"appId":"1:1:android:abc","packageName":"com.karga.android"}]}"#
            )
            .as_deref(),
            Some("1:1:android:abc")
        );
        assert_eq!(pick_android_app(r#"{"apps":[]}"#), None);
        // The real endpoint answers with the generated file (live, 24 Nov).
        let real = serde_json::json!({
            "configFilename": "google-services.json",
            "configFileContents": serde_json::json!({
                "project_info": {"project_number": "42"},
                "client": [{
                    "client_info": {"mobilesdk_app_id": "1:1:android:zzz",
                        "android_client_info": {"package_name": "com.other.app"}},
                    "api_key": [{"current_key": "AIza-other"}]
                }, {
                    "client_info": {"mobilesdk_app_id": "1:1:android:abc",
                        "android_client_info": {"package_name": "com.karga.android"}},
                    "api_key": [{"current_key": "AIza-public"}]
                }]
            })
            .to_string()
        })
        .to_string();
        let got = parse_app_config(&real).unwrap();
        assert_eq!(got.api_key, "AIza-public", "OUR client's key, not the first client's");
        assert_eq!(got.application_id.as_deref(), Some("1:1:android:abc"));
        // Google sends the file as base64 (bytes in JSON); text is accepted too.
        let b64 = serde_json::json!({"configFilename": "google-services.json",
            "configFileContents": base64::engine::general_purpose::STANDARD.encode(
                serde_json::from_str::<serde_json::Value>(&real).unwrap()["configFileContents"]
                    .as_str().unwrap())})
        .to_string();
        assert_eq!(parse_app_config(&b64).unwrap().api_key, "AIza-public");
        assert_eq!(
            describe_config_file(&serde_json::from_str(&b64).unwrap()),
            "base64 of a JSON object"
        );
        assert_eq!(
            describe_config_file(&serde_json::from_str(&real).unwrap()),
            "JSON text"
        );
        let other = serde_json::json!({"configFileContents": serde_json::json!({"client": [{
            "client_info": {"android_client_info": {"package_name": "com.other.app"}},
            "api_key": [{"current_key": "x"}]}]}).to_string()})
        .to_string();
        // No `Debug` for the parsed settings on purpose: they hold the key.
        assert_eq!(parse_app_config(&other).err().unwrap(), Missing::NotOurs);
        assert_eq!(
            parse_app_config(r#"{"configFileContents":"not json"}"#).err().unwrap(),
            Missing::Shape
        );
        assert_eq!(parse_app_config(r#"{"apiKey":"AIza-x"}"#).unwrap().api_key, "AIza-x");
        assert_eq!(
            skeleton(&serde_json::from_str::<serde_json::Value>(&real).unwrap())["configFileContents"],
            "string",
            "the diagnostic never shows a value"
        );
        assert_eq!(
            MessagingDisabled.recovery_link("karga-1234").as_deref(),
            Some("https://console.firebase.google.com/project/karga-1234/settings/cloudmessaging")
        );
        assert_eq!(KeyRejected.recovery_link("karga-1234"), None);
    }

    // ── the key check against a mock Google ──────────────────────────────

    #[derive(Debug, Clone, Copy, PartialEq, Eq)]
    enum Fault {
        None,
        KeyRejected,
        MessagingDisabled,
        ManagementDisabled,
        AppNotRegistered,
    }

    fn answer(fault: Fault, head: &str, body: &str) -> (u16, String) {
        use base64::Engine as _;
        use serde_json::json;
        let mut parts = head.lines().next().unwrap_or_default().split_whitespace();
        let (method, path) = (
            parts.next().unwrap_or_default(),
            parts.next().unwrap_or_default(),
        );
        match (method, path) {
            ("POST", "/token") if fault == Fault::KeyRejected => (
                400,
                json!({"error": "invalid_grant", "error_description": "Invalid JWT Signature."})
                    .to_string(),
            ),
            ("POST", "/token") => (
                200,
                json!({"access_token": "mock-bearer", "expires_in": 3600}).to_string(),
            ),
            ("POST", p) if p.ends_with("/messages:send") => {
                assert_eq!(body, "{}", "the probe must not carry a message");
                if fault == Fault::MessagingDisabled {
                    (
                        403,
                        json!({"error": {"code": 403, "status": "PERMISSION_DENIED", "message":
                            "Cloud Messaging API has not been used in project 1 before or it is disabled. Enable it by visiting https://console.developer.google.com/apis/api/fcm.googleapis.com/overview?project=1 then retry."}})
                        .to_string(),
                    )
                } else {
                    (
                        400,
                        json!({"error": {"code": 400, "status": "INVALID_ARGUMENT", "message":
                            "Validation error: 'message' must not be null"}})
                        .to_string(),
                    )
                }
            }
            ("GET", _) => {
                assert!(
                    head.to_ascii_lowercase().contains("authorization: bearer mock-bearer"),
                    "lookups must carry the token: {head}"
                );
                let disabled = (
                    403,
                    json!({"error": {"code": 403, "status": "PERMISSION_DENIED", "message":
                        "Firebase Management API has not been used in project 1 before or it is disabled. Enable it by visiting https://console.developer.google.com/apis/api/firebase.googleapis.com/overview?project=1 then retry."}})
                    .to_string(),
                );
                if path.ends_with("/androidApps/1:1:android:abc/config") {
                    assert_eq!(fault, Fault::None);
                    // The shape Google really answers with (live, 24 Nov): the
                    // generated file as a string, with another client first.
                    let file = json!({
                        "project_info": {"project_number": "42", "project_id": "mock-proj"},
                        "client": [{
                            "client_info": {"mobilesdk_app_id": "1:1:android:abc",
                                "android_client_info": {"package_name": "com.other.app"}},
                            "api_key": [{"current_key": "AIza-other"}]
                        }, {
                            "client_info": {"mobilesdk_app_id": "1:1:android:abc",
                                "android_client_info": {"package_name": "com.karga.android"}},
                            "api_key": [{"current_key": "AIza-public"}]
                        }],
                        "configuration_version": "1"
                    });
                    (
                        200,
                        json!({"configFilename": "google-services.json",
                               "configFileContents":
                                   base64::engine::general_purpose::STANDARD.encode(file.to_string())})
                        .to_string(),
                    )
                } else if path.ends_with("/androidApps") {
                    let apps = if fault == Fault::AppNotRegistered {
                        json!([{"appId": "1:1:android:zzz", "packageName": "com.other.app"}])
                    } else {
                        json!([
                            {"appId": "1:1:android:zzz", "packageName": "com.other.app"},
                            {"appId": "1:1:android:abc", "packageName": "com.karga.android"},
                        ])
                    };
                    (200, json!({"apps": apps}).to_string())
                } else {
                    match fault {
                        Fault::ManagementDisabled => disabled,
                        _ => (
                            200,
                            json!({"projectId": "mock-proj", "projectNumber": "42", "displayName": "Mock"})
                                .to_string(),
                        ),
                    }
                }
            }
            _ => (404, json!({"error": "no such mock route"}).to_string()),
        }
    }

    /// One-request-per-connection mock of Google's four endpoints.
    async fn mock_google(fault: Fault) -> GoogleEndpoints {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let endpoints = GoogleEndpoints::local(listener.local_addr().unwrap());
        tokio::spawn(async move {
            loop {
                let Ok((mut s, _)) = listener.accept().await else {
                    return;
                };
                tokio::spawn(async move {
                    let mut buf = Vec::new();
                    let mut chunk = [0u8; 4096];
                    loop {
                        let Ok(n) = s.read(&mut chunk).await else { return };
                        if n == 0 {
                            return;
                        }
                        buf.extend_from_slice(&chunk[..n]);
                        if let Some(h) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                            let head = String::from_utf8_lossy(&buf[..h]).to_string();
                            let clen = head
                                .lines()
                                .find_map(|l| {
                                    let (k, v) = l.split_once(':')?;
                                    k.eq_ignore_ascii_case("content-length")
                                        .then(|| v.trim().parse::<usize>().ok())
                                        .flatten()
                                })
                                .unwrap_or(0);
                            if buf.len() >= h + 4 + clen {
                                break;
                            }
                        }
                    }
                    let head_end = buf.windows(4).position(|w| w == b"\r\n\r\n").unwrap();
                    let head = String::from_utf8_lossy(&buf[..head_end]).into_owned();
                    let body = String::from_utf8_lossy(&buf[head_end + 4..]).into_owned();
                    let (code, text) = answer(fault, &head, &body);
                    let resp = format!(
                        "HTTP/1.1 {code} X\r\nContent-Type: application/json\r\n\
                         Content-Length: {}\r\nConnection: close\r\n\r\n{text}",
                        text.len()
                    );
                    let _ = s.write_all(resp.as_bytes()).await;
                });
            }
        });
        endpoints
    }

    fn sa_json() -> String {
        let pem = std::fs::read_to_string(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/tests/fixtures/fcm_test_key.pem"
        ))
        .unwrap();
        serde_json::json!({
            "type": "service_account",
            "project_id": "mock-proj",
            "private_key_id": "test",
            "private_key": pem,
            "client_email": "test@mock-proj.iam.gserviceaccount.com",
            "client_id": "1",
        })
        .to_string()
    }

    #[tokio::test]
    async fn a_good_key_yields_the_public_client_settings() {
        let e = mock_google(Fault::None).await;
        let v = verify_key_json(&sa_json(), &e).await.unwrap();
        assert_eq!(v.project_id, "mock-proj");
        assert_eq!(v.client.sender_id, "42");
        assert_eq!(v.client.application_id, "1:1:android:abc");
        assert_eq!(v.client.api_key, "AIza-public");
        assert_eq!(v.client.status, CacheStatus::Verified);
    }

    #[tokio::test]
    async fn each_fault_is_one_named_refusal() {
        for (fault, refusal) in [
            (Fault::KeyRejected, Refusal::KeyRejected),
            (Fault::MessagingDisabled, Refusal::MessagingDisabled),
            (Fault::ManagementDisabled, Refusal::ManagementDisabled),
            (Fault::AppNotRegistered, Refusal::AppNotRegistered),
        ] {
            let e = mock_google(fault).await;
            let stopped = verify_key_json(&sa_json(), &e)
                .await
                .expect_err("refused");
            assert_eq!(stopped.refusal, refusal, "{fault:?} stopped at {:?}", stopped.step);
        }
    }

    #[tokio::test]
    async fn garbage_and_missing_files_never_reach_google() {
        let e = mock_google(Fault::None).await;
        assert_eq!(
            verify_key_json("{\"hello\": 1}", &e).await.unwrap_err().refusal,
            Refusal::NotAKeyFile
        );
        assert_eq!(
            verify_key_json(
                "{\"project_id\":\"p\",\"client_email\":\"e\",\"private_key\":\"nonsense\"}",
                &e
            )
            .await
            .unwrap_err()
            .refusal,
            Refusal::NotAKeyFile
        );
        let missing = tmp("missing").with_file_name("nope.json");
        assert_eq!(
            verify_key_file(&missing, &e).await.unwrap_err().refusal,
            Refusal::FileNotFound
        );
        let _ = std::fs::remove_dir_all(missing.parent().unwrap());
    }

    #[test]
    fn fcm_test_body_is_the_doorbell_plus_a_mark() {
        let body: serde_json::Value =
            serde_json::from_str(&crate::fcm::fcm_test_body("tok")).unwrap();
        assert_eq!(body["message"]["token"], "tok");
        assert_eq!(body["message"]["data"]["v"], "1");
        assert_eq!(body["message"]["data"]["test"], "1");
        assert!(body["message"].get("notification").is_none());
    }
}

/// A key that passed the check, ready to be committed: what the check found,
/// plus the key as minified JSON. The JSON is a secret, so this type has no
/// `Debug` and must never be logged.
pub struct KeyVerified {
    pub project: String,
    pub client: FirebaseClient,
    pub json: String,
}

/// Reads the key from what was typed or dropped into the field: the JSON
/// itself, or the path of the key file. A leading `~/` uses `home`; the
/// `file://` prefix and quotes some terminals add are tolerated. Returns the
/// key as minified JSON, the only form Karga commits. Sends nothing.
pub fn key_json_from_input(
    input: &str,
    home: Option<&std::path::Path>,
) -> std::result::Result<String, Refusal> {
    let mut text = input.trim();
    if let Some(rest) = text.strip_prefix("file://") {
        text = rest;
    }
    let text = text.trim_matches(|c| c == '"' || c == '\'');
    let raw = if text.starts_with('{') {
        text.to_string()
    } else {
        let path = match text.strip_prefix("~/") {
            Some(rest) => home
                .map(|home| home.join(rest))
                .ok_or(Refusal::FileNotFound)?,
            None => std::path::Path::new(text).to_path_buf(),
        };
        std::fs::read_to_string(&path).map_err(|_| Refusal::FileNotFound)?
    };
    let value: serde_json::Value =
        serde_json::from_str(&raw).map_err(|_| Refusal::NotAKeyFile)?;
    if !value.is_object() {
        return Err(Refusal::NotAKeyFile);
    }
    serde_json::to_string(&value).map_err(|_| Refusal::NotAKeyFile)
}

#[cfg(test)]
mod key_input_tests {
    use super::{key_json_from_input, Refusal};

    const KEY: &str = r#"{ "type": "service_account", "project_id": "karga-1234", "private_key": "-----BEGIN PRIVATE KEY-----\nabc\n-----END PRIVATE KEY-----\n" }"#;

    #[test]
    fn pasted_json_is_minified_and_keeps_its_escaped_newlines() {
        let json = key_json_from_input(KEY, None).unwrap();
        assert_eq!(
            json,
            r#"{"private_key":"-----BEGIN PRIVATE KEY-----\nabc\n-----END PRIVATE KEY-----\n","project_id":"karga-1234","type":"service_account"}"#
        );
        assert!(!json.contains('\n'));
        // Quotes and the file:// prefix some terminals add are tolerated.
        assert_eq!(key_json_from_input(&format!("\"{KEY}\""), None).unwrap(), json);
    }

    #[test]
    fn a_path_is_read_and_a_home_is_used_only_for_a_tilde() {
        let dir = std::env::temp_dir().join(format!("karga-key-input-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let file = dir.join("karga-1234-abcdef.json");
        std::fs::write(&file, KEY).unwrap();
        let shown = file.to_str().unwrap();
        assert_eq!(key_json_from_input(shown, None).unwrap(), key_json_from_input(KEY, None).unwrap());
        assert_eq!(
            key_json_from_input(&format!("file://{shown}"), None).unwrap(),
            key_json_from_input(KEY, None).unwrap()
        );
        // A bare name is looked for where the terminal is, not in the home folder.
        assert_eq!(
            key_json_from_input("karga-1234-abcdef.json", Some(&dir)),
            Err(Refusal::FileNotFound)
        );
        assert_eq!(
            key_json_from_input("~/karga-1234-abcdef.json", Some(&dir)).unwrap(),
            key_json_from_input(KEY, None).unwrap()
        );
        assert_eq!(
            key_json_from_input("~/karga-1234-abcdef.json", None),
            Err(Refusal::FileNotFound)
        );
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn what_is_not_a_key_file_is_said_so_and_nothing_else() {
        assert_eq!(key_json_from_input("", None), Err(Refusal::FileNotFound));
        assert_eq!(
            key_json_from_input("/no/such/key.json", None),
            Err(Refusal::FileNotFound)
        );
        // Anything that is not JSON is read as a path.
        assert_eq!(key_json_from_input("not json", None), Err(Refusal::FileNotFound));
        assert_eq!(key_json_from_input("[1, 2]", None), Err(Refusal::FileNotFound));
        // A file that exists but is no key file.
        let plain = std::env::temp_dir().join(format!("karga-not-a-key-{}.json", std::process::id()));
        std::fs::write(&plain, "hello").unwrap();
        assert_eq!(
            key_json_from_input(plain.to_str().unwrap(), None),
            Err(Refusal::NotAKeyFile)
        );
        std::fs::remove_file(&plain).unwrap();
        assert_eq!(key_json_from_input("{\"project_id\":", None), Err(Refusal::NotAKeyFile));
    }
}
