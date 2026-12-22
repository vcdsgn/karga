//! The wire between karga-core and Hermes, on a paired phone's chat socket.
//!
//! Karga's installed clients speak the gateway Karga was built against (Hermes up to 0.23.4): JSON-RPC 2.0 on
//! the dashboard's socket. Hermes 1.0.0 put each chat behind a session authority (`gateway/session_*.py`), and
//! its gateway refuses several frames those clients send — by hand-written checks, not by a changed contract:
//! every declared answer model still matches the clients' (75 share a name with the clients' generated ones and
//! no required field is missing), and by that contract only requests are refused. What the declared contract
//! does not say is below, in both directions. So the place to keep up is here, in karga-core, and an installed
//! app needs no update: the phone keeps speaking Karga's contract, karga-core speaks Hermes'.
//!
//! The first frame of an upstream socket says which Hermes answers: from 1.0.0 on, `gateway.ready` carries
//! `session_authority: true` (the canonical wire). Up to 0.23.4 it does not, and every frame is forwarded as it
//! came. On the canonical wire — observed on Hermes 1.0.0 (`2e0157dd`), and read where it could not be
//! provoked — a phone's frame becomes:
//!
//! | the phone sends | Hermes 1.0.0 answers | here |
//! | --- | --- | --- |
//! | `session.create {source: "karga"}` | `invalid_params`, field `source` | the same frame without `source`, with a minted `request_id` |
//! | `session.interrupt`, `session.steer` | `stale_generation` | with the chat's `execution_generation`, read from its replies and events; a Stop also holds the queue (`hold_queue`), as Hermes' own client sends it |
//! | `approval.respond {request_id, choice}` | `invalid_params` | `{session_id, execution_generation, prompt_id, choice}` for a question this socket relayed, remembered with the chat's generation at that moment (the choice words — `once`, `session`, `always`, `deny` — are the same on both sides); a `profile` the phone sent is kept, since Hermes routes on it first and strips it for this verb itself |
//! | `config.get {key: "provider"}` | `invalid_params` | answered here with what `model.options` reports: the same three keys |
//!
//! and a chat opened through the gateway is stored as a plain local chat — nothing says Karga opened it — so
//! the word `karga` is put back where the app and the observer read it ([`Chats`]). Everything else passes as it
//! came: `session.resume`, `prompt.submit`, the events, attachments, `clarify.lock`.
//!
//! Two things here are Karga's own and not Hermes' wire, on either dialect (karga-dev #14). The answer to a
//! `profiles.list` a phone asked is narrowed to this server's bots (`Bots`), in the server's order and without
//! their home paths: Hermes lists every profile on the machine. And the one model kept here is the default
//! bot's, so a `config.get {key: "provider"}` that names another bot is left to Hermes.
//!
//! Back to the phone, one difference is in no declared model. A chat's live information (`info`, in the answers
//! to `session.create` and `session.resume`) carries `title: null` until Hermes has written a title, where the
//! apps' generated models say a title is a string that is never null. The Android app then fails to read the
//! answer to `session.create` and ends the send before its prompt goes out — seen on a real turn, after every
//! frame of it had passed the check below. So a null title is sent as `""`, the default those models were
//! generated with ([`untitled`]). And `prompt.submit`'s answer is put in the words the apps were cut from:
//! Hermes 1.0.0 admits every prompt as `queued` and starts it when the chat is free, where `streaming` said
//! "the turn that starts next is this prompt's" — the only answer by which the app reads the turn as its own
//! and ends with it. A prompt admitted to a chat Hermes last said was idle is answered `streaming`; behind a
//! running turn it stays `queued` ([`Wire::starts_next`]).
//!
//! The translation leans on what that Hermes answered, so it is checked rather than trusted: [`Shared::watch`]
//! asks, on a socket of karga-core's own at the start and every five minutes, for a chat that cannot exist, and
//! compares the verdicts with the ones recorded here ([`CALLS`]). A call that must be refused and is taken, or
//! one that must be served and is not, means this Karga cannot talk to that Hermes: said once in the log, kept
//! on `/health`, and `karga setup`, `karga update` and `karga restart` ask the same before they swap the
//! services. A refusal in other words is noted, and nothing more. It cannot prove a chat works: only a real
//! turn can.
use futures_util::{Sink, SinkExt, Stream, StreamExt};
use serde_json::{json, Map, Value};
use std::collections::VecDeque;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError, RwLock, RwLockReadGuard};
use std::time::Duration;
use tokio_tungstenite::tungstenite::Message;

/// Which Hermes answers on the other side of a chat socket.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Dialect {
    /// Up to 0.23.4: the gateway takes Karga's frames as they are.
    Legacy,
    /// 1.0.0 and later: a session authority owns each chat.
    Canonical,
}

/// What becomes of one text frame from the phone (the profile guard's outcomes, `profile_guard.rs`).
#[derive(Debug, PartialEq, Eq)]
pub enum Verdict {
    /// Forward the frame exactly as it came.
    Forward,
    /// Forward this frame instead.
    Rewrite(String),
    /// Forward nothing; answer the phone with this frame.
    Answer(String),
}

/// What every part that speaks of Hermes shares: the chats Karga opened, the default bot's model, the bots this
/// server offers, and what the last socket of karga-core's own learned of the gateway.
#[derive(Clone)]
pub struct Shared {
    pub chats: Arc<Chats>,
    pub models: Arc<Models>,
    /// The bots this server offers a phone (`bots.rs`).
    pub roster: Arc<crate::bots::Roster>,
    /// What the last socket of karga-core's own learned of Hermes.
    report: Arc<RwLock<Option<Report>>>,
}

impl Shared {
    /// Chats kept beside the config file; the roster read as it changes.
    pub fn load(config_dir: &Path, roster: Arc<crate::bots::Roster>) -> Self {
        Self {
            chats: Chats::load(config_dir),
            models: Models::new(),
            roster,
            report: Arc::new(RwLock::new(None)),
        }
    }

    /// Nothing on disk (tests): one bot, `default`.
    #[allow(dead_code)]
    pub(crate) fn in_memory() -> Self {
        Self::in_memory_with(crate::bots::Roster::new("default"))
    }

    /// Nothing on disk (tests), and these bots.
    #[allow(dead_code)]
    pub(crate) fn in_memory_with(roster: Arc<crate::bots::Roster>) -> Self {
        Self {
            chats: Arc::new(Chats {
                path: PathBuf::new(),
                chats: Mutex::new(VecDeque::new()),
            }),
            models: Models::new(),
            roster,
            report: Arc::new(RwLock::new(None)),
        }
    }
}

// ── The chats Karga opened ──────────────────────────────────────────────────

/// Enough for every chat a paired phone opens between two clean-ups; the oldest are forgotten past it.
const MAX_CHATS: usize = 512;

/// The chats Karga opened through this server, by session id. Hermes up to 0.23.4 stored `source: "karga"`
/// itself; 1.0.0 stores a chat opened through its gateway as a plain local chat, and both the app
/// (`session.list` … `filter { it.source == "karga" }`) and karga-core's observer still tell their chats by
/// that word. So karga-core keeps the list, and says `karga` for those chats where the word is read. Karga's
/// own bookkeeping, never Hermes' state: a JSON file under the config dir, written atomically with mode 0600
/// (the `branch-retries.json` pattern).
pub struct Chats {
    path: PathBuf,
    chats: Mutex<VecDeque<String>>,
}

#[derive(Default, serde::Serialize, serde::Deserialize)]
struct ChatLedger {
    #[serde(default)]
    chats: VecDeque<String>,
}

impl Chats {
    pub fn load(config_dir: &Path) -> Arc<Self> {
        let ledger = std::fs::read(config_dir.join("karga-chats.json"))
            .ok()
            .and_then(|bytes| serde_json::from_slice::<ChatLedger>(&bytes).ok())
            .unwrap_or_default();
        Arc::new(Self {
            path: config_dir.join("karga-chats.json"),
            chats: Mutex::new(ledger.chats.into_iter().filter(|id| is_id(id)).collect()),
        })
    }

    pub fn contains(&self, id: &str) -> bool {
        self.lock().iter().any(|known| known == id)
    }

    /// Chats Karga opened (or that Hermes still marks `karga`). Nothing is written for one already remembered.
    pub fn remember<'a>(&self, ids: impl IntoIterator<Item = &'a str>) {
        let mut chats = self.lock();
        let mut fresh = false;
        for id in ids.into_iter().filter(|id| is_id(id)) {
            if !chats.iter().any(|known| known == id) {
                chats.push_back(id.to_owned());
                fresh = true;
            }
        }
        while chats.len() > MAX_CHATS {
            chats.pop_front();
        }
        // A ledger that is only in memory (tests) has no path.
        if fresh && !self.path.as_os_str().is_empty() {
            let json = serde_json::to_vec(&ChatLedger {
                chats: chats.clone(),
            })
            .unwrap_or_default();
            if let Err(e) = crate::branch_retries::write_atomic(&self.path, &json) {
                tracing::warn!(error = %e, "karga-chats.json not written");
            }
        }
    }

    fn lock(&self) -> MutexGuard<'_, VecDeque<String>> {
        self.chats.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

/// A session id worth a line in the ledger: printable, bounded, not empty.
fn is_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 160 && id.bytes().all(|b| b.is_ascii_graphic())
}

// ── The profile's model ─────────────────────────────────────────────────────

/// What `model.options` last reported for this server's profile (`model`, `provider`, `providers`): what an
/// older gateway answered to `config.get {key: "provider"}`, and what the app reads the chat's model from.
/// Kept fresh by [`Shared::watch`], a socket of karga-core's own; until then, whatever a phone's own
/// `model.options` or `session.info` reported through this server fills it.
#[derive(Default)]
pub struct Models(RwLock<Option<Value>>);

impl Models {
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    /// The last report, when there is one.
    pub fn get(&self) -> Option<Value> {
        self.lock().clone()
    }

    /// Take a report (`model.options`' result; `session.info` carries the first two keys and keeps the rest).
    pub fn learn(&self, report: &Value) {
        let (Some(model), Some(provider)) = (str_of(report, "model"), str_of(report, "provider"))
        else {
            return;
        };
        let providers = report
            .get("providers")
            .cloned()
            .or_else(|| {
                self.lock()
                    .as_ref()
                    .and_then(|old| old.get("providers").cloned())
            })
            .unwrap_or_else(|| json!([]));
        *self.0.write().unwrap_or_else(PoisonError::into_inner) =
            Some(json!({"model": model, "provider": provider, "providers": providers}));
    }

    fn lock(&self) -> RwLockReadGuard<'_, Option<Value>> {
        self.0.read().unwrap_or_else(PoisonError::into_inner)
    }
}

// ── What a socket of karga-core's own learned of Hermes ─────────────────────

/// Which Hermes answers, whether it still answers as this Karga was written against, and the profile's model.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Learned {
    pub dialect: Dialect,
    pub conformance: Conformance,
    pub model: Option<Value>,
}

/// Whether the gateway answered the calls Karga leans on with the answers it was written against.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Conformance {
    /// Every call got it.
    Ok,
    /// A refusal came with another wording than the one recorded: worth a look, nothing to act on.
    Drifted(String),
    /// A call that must be refused was taken, or one that must be served was not: this Karga cannot talk
    /// to that Hermes, and no restart will make it able to.
    Broken(String),
}

/// The same for `/health`, `karga doctor` and the log: method names and verdicts, no frame content.
#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize)]
pub struct Report {
    /// `canonical` (1.0.0 and later) or `legacy`.
    pub wire: &'static str,
    /// `ok`, `drifted` or `broken`.
    pub conformance: &'static str,
    /// The call that was answered otherwise, and how.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub detail: Option<String>,
    /// What `model.options` reported (`model`, `provider`, `providers`).
    pub model: Option<Value>,
}

impl Learned {
    /// `ok` when every call got its answer, `drifted`, or `broken`.
    pub fn verdict(&self) -> &'static str {
        match self.conformance {
            Conformance::Ok => "ok",
            Conformance::Drifted(_) => "drifted",
            Conformance::Broken(_) => "broken",
        }
    }

    pub fn report(&self) -> Report {
        Report {
            wire: match self.dialect {
                Dialect::Legacy => "legacy",
                Dialect::Canonical => "canonical",
            },
            conformance: self.verdict(),
            detail: match &self.conformance {
                Conformance::Ok => None,
                Conformance::Drifted(detail) | Conformance::Broken(detail) => Some(detail.clone()),
            },
            model: self.model.clone(),
        }
    }
}

impl Shared {
    /// What the last socket of karga-core's own learned of Hermes; None until there was one.
    pub fn report(&self) -> Option<Report> {
        self.report
            .read()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }

    /// Keep watch on the Hermes this server talks to, for as long as the daemon runs: [`Shared::ask`] on a
    /// socket of karga-core's own at the start, every [`WATCH_INTERVAL`], and again after a failure. The
    /// same dial as the proxy's upstream leg (tokened URL).
    pub fn watch(self, upstream: String) -> Option<tokio::task::JoinHandle<()>> {
        if upstream.is_empty() {
            return None;
        }
        Some(tokio::spawn(async move {
            let mut backoff = BACKOFF_START;
            loop {
                // A gateway that answered at all is not hammered for it; only a dial that failed is.
                let answered = match ask(&upstream).await {
                    Ok(learned) => {
                        self.note(&learned);
                        true
                    }
                    Err(Silent::Unreachable(kind)) => {
                        // The token travels in the URL: the error's kind only, never its text.
                        tracing::warn!(kind, "Hermes probe: connect failed");
                        false
                    }
                    Err(silent @ (Silent::NotAGateway | Silent::NoHello)) => {
                        tracing::warn!(?silent, "Hermes probe: the dashboard's socket is not a gateway's, or says nothing");
                        true
                    }
                };
                if answered {
                    backoff = BACKOFF_START;
                }
                tokio::time::sleep(if answered { WATCH_INTERVAL } else { backoff }).await;
                backoff = (backoff * 2).min(BACKOFF_CAP);
            }
        }))
    }

    /// Take what a probe learned, and say when it changed: a Hermes this Karga cannot talk to is said once,
    /// as a warning, not on every probe.
    pub(crate) fn note(&self, learned: &Learned) {
        let report = learned.report();
        let previous = self.report();
        let changed = previous
            .as_ref()
            .map(|previous| (previous.conformance, previous.detail.clone()))
            != Some((report.conformance, report.detail.clone()));
        if let Some(model) = &learned.model {
            self.models.learn(model);
        }
        *self.report.write().unwrap_or_else(PoisonError::into_inner) = Some(report);
        if !changed {
            return;
        }
        match &learned.conformance {
            Conformance::Ok => tracing::info!(
                wire = learned.report().wire,
                "Hermes answers as this Karga was written against"
            ),
            Conformance::Drifted(detail) => {
                tracing::warn!(detail, "Hermes answers one call differently than recorded; chat should work")
            }
            Conformance::Broken(detail) => tracing::error!(
                detail,
                "this Karga cannot talk to this Hermes: a phone's chat will not work until Karga is updated"
            ),
        }
    }
}

/// An upstream connect failure in words a person can act on: never the error's text (the token travels in
/// the URL). The proxy's category, and for an I/O error its kind: `connection refused`.
fn unreachable_kind(e: &tokio_tungstenite::tungstenite::Error) -> String {
    match e {
        tokio_tungstenite::tungstenite::Error::Io(io) => io.kind().to_string(),
        other => crate::proxy::upstream_err_kind(other).to_owned(),
    }
}

/// Why a probe could say nothing of Hermes.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Silent {
    /// The dial failed; the error's kind (`proxy::upstream_err_kind`), never its text: the token is in the URL.
    Unreachable(String),
    /// The socket's first frame was not a gateway's `gateway.ready`.
    NotAGateway,
    /// The socket opened and said nothing before the deadline, or closed first.
    NoHello,
}

/// Ask once, on a socket of karga-core's own: for the daemon's watch, `karga doctor` and the check before
/// a restart.
pub async fn ask(upstream: &str) -> Result<Learned, Silent> {
    let (ws, _) = tokio_tungstenite::connect_async_with_config(
        upstream,
        Some(tokio_tungstenite::tungstenite::protocol::WebSocketConfig {
            max_message_size: Some(crate::proxy::MAX_MESSAGE_BYTES),
            ..Default::default()
        }),
        true,
    )
    .await
    .map_err(|e| Silent::Unreachable(unreachable_kind(&e)))?;
    let (sink, stream) = ws.split();
    probe((stream, sink)).await
}

const BACKOFF_START: Duration = Duration::from_secs(1);
const BACKOFF_CAP: Duration = Duration::from_secs(60);
/// Often enough to follow a model changed elsewhere and to notice a Hermes that changed under Karga; a
/// short-lived socket each time.
const WATCH_INTERVAL: Duration = Duration::from_secs(300);
/// `gateway.ready` and then each answer, within this.
const PROBE_DEADLINE: Duration = Duration::from_secs(10);

/// A chat id in Hermes 1.0.0's shape that cannot exist: every call of the check names it, so nothing the
/// gateway does with such a call can change anything.
const NO_CHAT: &str = "local-0000000000000000000000000000000000000000000000000000000000000000";

/// What a call of the check must come back with.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Expected {
    /// A result: the gateway serves the call.
    Taken,
    /// An error with this message, as recorded.
    RefusedAs(&'static str),
    /// Not asked on that wire.
    Skip,
}

/// One call of the check: what it sends, and what each wire answered when this was written.
struct Call {
    method: &'static str,
    params: fn() -> Value,
    legacy: Expected,
    canonical: Expected,
}

/// The calls, and what Hermes answered when this was written. `canonical` was observed on 1.0.0 (`2e0157dd`)
/// in a throwaway home. `legacy` is Karga's own contract, the one the clients speak: there the check only
/// makes sure the gateway still serves the two calls every chat begins with — no refusal is asserted on a
/// wire that was not observed for this.
///
/// On the canonical wire each refusal pins something the translation leans on: `session.resume` naming a
/// chat that does not exist is `not_found`; `prompt.submit` for it is refused before anything is admitted;
/// `session.interrupt` takes a generation without a `stale_generation`; and `approval.respond` in the
/// four-key shape is understood (`not_found`: the chat is missing, not the shape — any other key set is
/// `invalid_params`).
const CALLS: [Call; 6] = [
    Call {
        method: "model.options",
        params: || json!({}),
        legacy: Expected::Taken,
        canonical: Expected::Taken,
    },
    Call {
        method: "config.get",
        params: || json!({"key": "reasoning"}),
        legacy: Expected::Taken,
        canonical: Expected::Taken,
    },
    Call {
        method: "session.resume",
        params: || json!({"session_id": NO_CHAT}),
        legacy: Expected::Skip,
        canonical: Expected::RefusedAs("not_found"),
    },
    Call {
        method: "prompt.submit",
        params: || json!({"session_id": NO_CHAT, "text": ""}),
        legacy: Expected::Skip,
        canonical: Expected::RefusedAs("permission_denied"),
    },
    Call {
        method: "session.interrupt",
        params: || json!({"session_id": NO_CHAT, "execution_generation": 0}),
        legacy: Expected::Skip,
        canonical: Expected::RefusedAs("not_found"),
    },
    Call {
        method: "approval.respond",
        params: || json!({"session_id": NO_CHAT, "execution_generation": 0, "prompt_id": NO_CHAT, "choice": "once"}),
        legacy: Expected::Skip,
        canonical: Expected::RefusedAs("not_found"),
    },
];

/// On a fresh upstream socket: read `gateway.ready`, make the calls of the check, read `model.options`.
/// [`Silent`] when the socket is not a gateway's, or its first frame stays away. Generic over stream/sink
/// so it is unit-testable without a socket.
///
/// The check proves the gateway answers the calls the translation leans on with the verdicts it leaned on
/// when this was written. It cannot prove that a phone's chat works: only a real turn can.
async fn probe<S, K, E, KE>((mut src, mut sink): (S, K)) -> Result<Learned, Silent>
where
    S: Stream<Item = Result<Message, E>> + Unpin,
    K: Sink<Message, Error = KE> + Unpin,
{
    let first = match tokio::time::timeout(PROBE_DEADLINE, src.next()).await {
        Ok(Some(Ok(message))) => message,
        _ => return Err(Silent::NoHello),
    };
    let Message::Text(text) = first else {
        return Err(Silent::NotAGateway);
    };
    let Some(frame) = parse(&text) else {
        return Err(Silent::NotAGateway);
    };
    if !is_event(&frame, "gateway.ready") {
        return Err(Silent::NotAGateway);
    }
    let dialect = if frame
        .pointer("/params/payload/session_authority")
        .and_then(Value::as_bool)
        == Some(true)
    {
        Dialect::Canonical
    } else {
        Dialect::Legacy
    };
    let mut learned = Learned {
        dialect,
        conformance: Conformance::Ok,
        model: None,
    };
    for (at, call) in CALLS.iter().enumerate() {
        let expected = match dialect {
            Dialect::Legacy => call.legacy,
            Dialect::Canonical => call.canonical,
        };
        if expected == Expected::Skip {
            continue;
        }
        let id = at as u64 + 2;
        let request =
            json!({"jsonrpc": "2.0", "id": id, "method": call.method, "params": (call.params)()});
        if sink.send(Message::Text(request.to_string())).await.is_err() {
            return Err(Silent::NoHello);
        }
        let Some(reply) = reply_to(&mut src, id).await else {
            learned.conformance = Conformance::Broken(format!("{}: no answer", call.method));
            break;
        };
        let outcome = Outcome::of(&reply);
        let verdict = match (expected, &outcome) {
            (Expected::Taken, Outcome::Taken(_)) => Conformance::Ok,
            (Expected::Taken, Outcome::Refused(code, message)) => Conformance::Broken(format!(
                "{}: refused, {} {}",
                call.method,
                code.map(|code| code.to_string()).unwrap_or_default(),
                message
            )),
            (Expected::RefusedAs(recorded), Outcome::Refused(_, message))
                if message == recorded =>
            {
                Conformance::Ok
            }
            (Expected::RefusedAs(recorded), Outcome::Refused(_, message)) => Conformance::Drifted(
                format!("{}: {} (recorded: {})", call.method, message, recorded),
            ),
            (_, Outcome::Taken(_)) => Conformance::Broken(format!(
                "{}: taken for a chat that does not exist",
                call.method
            )),
            (Expected::Skip, _) => unreachable!("skipped before the call was made"),
        };
        if let Outcome::Taken(result) = &outcome {
            // Served: that is all the check asks of it. An empty model is the profile's business, not a
            // verdict on the gateway — and it is kept all the same, so the app's read of the chat's model is
            // answered on this side of the wire rather than sent to a gateway that refuses it.
            if call.method == "model.options"
                && str_of(result, "model").is_some()
                && str_of(result, "provider").is_some()
            {
                learned.model = Some(result.clone());
            }
        }
        match (&learned.conformance, verdict) {
            (_, Conformance::Ok) => {}
            (Conformance::Ok, other) => learned.conformance = other,
            (Conformance::Drifted(_), Conformance::Broken(detail)) => {
                learned.conformance = Conformance::Broken(detail)
            }
            _ => {}
        }
        if matches!(learned.conformance, Conformance::Broken(_)) {
            break;
        }
    }
    Ok(learned)
}

/// The reply to a call: a result, or an error's code and message.
enum Outcome {
    Taken(Value),
    Refused(Option<i64>, String),
}

impl Outcome {
    fn of(reply: &Value) -> Self {
        match reply.get("error").filter(|error| error.is_object()) {
            Some(error) => Outcome::Refused(
                error.get("code").and_then(Value::as_i64),
                error
                    .get("message")
                    .and_then(Value::as_str)
                    .unwrap_or_default()
                    .to_owned(),
            ),
            None => Outcome::Taken(reply.get("result").cloned().unwrap_or(Value::Null)),
        }
    }
}

/// Frames until the reply to `id` (events come and go); None at the deadline or the socket's end.
async fn reply_to<S, E>(src: &mut S, id: u64) -> Option<Value>
where
    S: Stream<Item = Result<Message, E>> + Unpin,
{
    loop {
        let next = tokio::time::timeout(PROBE_DEADLINE, src.next())
            .await
            .ok()??
            .ok()?;
        match next {
            Message::Text(text) => {
                let Some(frame) = parse(&text) else { continue };
                if frame.get("id").and_then(Value::as_u64) == Some(id)
                    && frame.get("method").is_none()
                {
                    return Some(frame);
                }
            }
            Message::Close(_) => return None,
            _ => {}
        }
    }
}

/// The model and its provider as a person reads them, when `model.options` named both.
pub fn model_name(report: &Value) -> Option<String> {
    match (str_of(report, "model"), str_of(report, "provider")) {
        (Some(model), Some(provider)) if !model.is_empty() && !provider.is_empty() => {
            Some(format!("{model} ({provider})"))
        }
        _ => None,
    }
}

fn str_of<'a>(value: &'a Value, key: &str) -> Option<&'a str> {
    value.get(key).and_then(Value::as_str)
}

// ── One socket ──────────────────────────────────────────────────────────────

/// The phone's request id → what it asked, long enough to read Hermes' answer in its context.
struct Asked {
    method: String,
    session: Option<String>,
}

/// Whether a `config.get {key: "provider"}` names a bot other than the default one, whose model is the one
/// kept here. Absent, `null` and `""` name none: the default bot.
fn names_another_bot(value: Option<&Value>, bots: &crate::bots::Bots) -> bool {
    value
        .and_then(Value::as_str)
        .is_some_and(|named| !named.is_empty() && named != bots.default_bot())
}

/// A bounded map that forgets what was inserted first.
struct Bounded<V> {
    cap: usize,
    entries: VecDeque<(String, V)>,
}

impl<V> Bounded<V> {
    fn new(cap: usize) -> Self {
        Self {
            cap,
            entries: VecDeque::new(),
        }
    }

    fn get(&self, key: &str) -> Option<&V> {
        self.entries.iter().find(|(k, _)| k == key).map(|(_, v)| v)
    }

    /// Insert or replace; when full, the oldest entry leaves first.
    fn insert(&mut self, key: &str, value: V) {
        self.take(key);
        if self.entries.len() >= self.cap {
            self.entries.pop_front();
        }
        self.entries.push_back((key.to_owned(), value));
    }

    fn take(&mut self, key: &str) -> Option<V> {
        let at = self.entries.iter().position(|(k, _)| k == key)?;
        self.entries.remove(at).map(|(_, v)| v)
    }
}

/// Enough for every request a phone has in flight and then some; a handful of chats and questions per socket.
const MAX_ASKED: usize = 256;
const MAX_SESSIONS: usize = 64;
const MAX_PROMPTS: usize = 64;

/// The wire step of one chat socket. Both pumps hold it, so it sits behind a mutex (short critical sections,
/// no await inside). What it learned lives and dies with the socket, except the chats ([`Chats`]).
pub struct Wire {
    dialect: Option<Dialect>,
    shared: Shared,
    /// The phone's request id (its JSON text) → what it asked.
    asked: Bounded<Asked>,
    /// Session id → the execution generation last seen for it: a reply, an event, or a refusal's data.
    generations: Bounded<i64>,
    /// Session id → whether Hermes last said the chat runs a turn.
    running: Bounded<bool>,
    /// A question the backend asked (an approval, a clarify): its id → the chat, and the chat's generation
    /// when it was asked.
    prompts: Bounded<(String, i64)>,
    /// The `profiles.list` requests of this socket, whose answers are narrowed (`profile_guard::Lists`).
    lists: crate::profile_guard::Lists,
}

impl Wire {
    pub fn new(shared: Shared) -> Self {
        Self {
            dialect: None,
            shared,
            asked: Bounded::new(MAX_ASKED),
            generations: Bounded::new(MAX_SESSIONS),
            running: Bounded::new(MAX_SESSIONS),
            prompts: Bounded::new(MAX_PROMPTS),
            lists: crate::profile_guard::Lists::default(),
        }
    }

    /// The Hermes on the other side, once its `gateway.ready` was seen.
    pub fn dialect(&self) -> Option<Dialect> {
        self.dialect
    }

    /// A text frame from the phone: what to make of it. Runs after the profile guard, which has already
    /// answered a frame that is not JSON.
    pub fn on_phone_frame(&mut self, text: String) -> Verdict {
        let Ok(mut frame) = serde_json::from_str::<Value>(&text) else {
            return Verdict::Forward;
        };
        let Some(request) = frame.as_object_mut() else {
            return Verdict::Forward;
        };
        // A request has a method; an answer to a question (a response frame) has none, and nothing to translate.
        let Some(method) = request.get("method").and_then(Value::as_str) else {
            return Verdict::Forward;
        };
        let method = method.to_owned();
        let id = request.get("id").cloned();
        // The one answer this side rewrites (karga-dev #14): a `profiles.list` is remembered by its id.
        self.note_list(&method, id.as_ref());
        let session = request
            .get("params")
            .and_then(|params| params.get("session_id"))
            .and_then(Value::as_str)
            .map(str::to_owned);
        if let Some(key) = id.as_ref().and_then(id_key) {
            self.asked.insert(
                &key,
                Asked {
                    method: method.clone(),
                    session: session.clone(),
                },
            );
        }
        if self.dialect != Some(Dialect::Canonical) {
            return Verdict::Forward;
        }
        let Some(params) = request.get_mut("params").and_then(Value::as_object_mut) else {
            return Verdict::Forward;
        };
        let changed = match method.as_str() {
            "session.create" => {
                params.remove("source");
                params
                    .entry("request_id")
                    .or_insert_with(|| Value::String(uuid_v4()));
                true
            }
            "session.interrupt" | "session.steer" => {
                match session
                    .as_deref()
                    .and_then(|session| self.generation(session))
                {
                    Some(generation) => {
                        params.insert("execution_generation".to_owned(), json!(generation));
                        if method == "session.interrupt" {
                            params.entry("hold_queue").or_insert(json!(true));
                        }
                        true
                    }
                    // Not known here: Hermes answers `stale_generation`, whose data carries the generation,
                    // which is then learned for the next try.
                    None => false,
                }
            }
            "approval.respond" => match self.approval_params(params) {
                Some(translated) => {
                    *params = translated;
                    true
                }
                // Neither the chat nor its generation is known here: the app takes "no such method" as its
                // cue to answer the question's own frame instead, as it does on a Hermes without
                // `approval.respond`.
                None => return Verdict::Answer(not_found(id)),
            },
            "config.get" if params.get("key").and_then(Value::as_str) == Some("provider") => {
                // karga-dev #14: the one model kept here is the default bot's. A frame that names another bot
                // gets Hermes' own answer for it.
                if names_another_bot(params.get("profile"), &self.shared.roster.get()) {
                    return Verdict::Forward;
                }
                return match self.shared.models.get() {
                    Some(report) => Verdict::Answer(answer(id, report)),
                    // Nothing known yet: let Hermes refuse it, as it would without this step.
                    None => Verdict::Forward,
                };
            }
            _ => false,
        };
        if changed {
            Verdict::Rewrite(frame.to_string())
        } else {
            Verdict::Forward
        }
    }

    /// A `profiles.list` the phone asked is remembered by its id, for the answer that is narrowed
    /// (`profile_guard::Lists`).
    fn note_list(&mut self, method: &str, id: Option<&Value>) {
        if method == "profiles.list" {
            self.lists.note(id.unwrap_or(&Value::Null));
        }
    }

    /// `approval.respond`'s parameters in the canonical shape: the four the authority takes, and the bot the
    /// phone named (`profile`) when it named one. Hermes routes on `profile` before it looks at the keys
    /// (`gateway/session_controls.py`, `_dispatch_checked`) and strips it for this verb itself
    /// (`_PROFILE_IMPLICIT`), so its strict check still passes. A `null`, empty or non-string one names no
    /// bot, and is left out: as a leftover key it would be `invalid_params`.
    fn approval_params(&self, params: &Map<String, Value>) -> Option<Map<String, Value>> {
        let request_id = params.get("request_id").and_then(Value::as_str)?;
        let choice = params.get("choice").and_then(Value::as_str)?;
        let asked = self.prompts.get(request_id);
        let session = params
            .get("session_id")
            .and_then(Value::as_str)
            .map(str::to_owned)
            .or_else(|| asked.map(|(session, _)| session.clone()))?;
        let generation = asked
            .map(|(_, generation)| *generation)
            .or_else(|| self.generation(&session))
            .filter(|generation| *generation >= 0)?;
        let mut translated = json!({"session_id": session, "execution_generation": generation, "prompt_id": request_id, "choice": choice})
            .as_object()
            .cloned()?;
        if let Some(bot) = params
            .get("profile")
            .and_then(Value::as_str)
            .filter(|bot| !bot.is_empty())
        {
            translated.insert("profile".to_owned(), Value::String(bot.to_owned()));
        }
        Some(translated)
    }

    fn generation(&self, session: &str) -> Option<i64> {
        self.generations.get(session).copied()
    }

    /// A text frame from Hermes: the frame to forward to the phone, after reading it for context. A frame
    /// with nothing to learn or translate comes back as the same string, unread beyond a key's name: this
    /// direction carries a reply's deltas.
    pub fn on_hermes_frame(&mut self, text: String) -> String {
        // Karga's own, on either wire and before anything is read for context (karga-dev #14): the answer to a
        // `profiles.list` this socket asked, with this server's bots only.
        if let Some(narrowed) = self.lists.narrow(&text, &self.shared.roster.get()) {
            return narrowed;
        }
        // Before `gateway.ready` is seen nothing is translated; until then, only look for it.
        if self.dialect.is_none() {
            if !text.contains("\"gateway.ready\"") {
                return text;
            }
            if let Some(frame) = parse(&text) {
                if is_event(&frame, "gateway.ready") {
                    let authority = frame
                        .pointer("/params/payload/session_authority")
                        .and_then(Value::as_bool)
                        == Some(true);
                    self.dialect = Some(if authority {
                        Dialect::Canonical
                    } else {
                        Dialect::Legacy
                    });
                    tracing::info!(dialect = ?self.dialect, "upstream wire");
                }
            }
            return text;
        }
        if self.dialect == Some(Dialect::Legacy) {
            return text;
        }
        // Canonical. An event matters for a generation, a question, the model (while none is known), or whether
        // its chat runs a turn; a reply or a question is read whole.
        let model_wanted = self.shared.models.get().is_none();
        let needles = [
            "execution_generation",
            "prompt_id",
            "request_id",
            "session.info",
        ];
        if text.starts_with(EVENT_PREFIX) && !needles.iter().any(|needle| text.contains(needle)) {
            return text;
        }
        let Some(mut frame) = parse(&text) else {
            return text;
        };
        let id = frame.get("id").cloned();
        let asked = id
            .as_ref()
            .and_then(id_key)
            .and_then(|key| self.asked.take(&key));

        // ── context ──
        let session = frame
            .pointer("/params/session_id")
            .or_else(|| frame.pointer("/result/session_id"))
            .and_then(Value::as_str)
            .map(str::to_owned)
            .or_else(|| asked.as_ref().and_then(|asked| asked.session.clone()));
        if let (Some(session), Some(generation)) = (&session, generation_in(&frame)) {
            if self
                .generation(session)
                .is_none_or(|known| generation > known)
            {
                self.generations.insert(session, generation);
            }
        }
        for (question, session, generation) in questions_in(&frame, &session) {
            let generation = generation
                .or_else(|| self.generation(&session))
                .unwrap_or(-1);
            self.prompts.insert(&question, (session, generation));
        }
        self.note_running(&frame);
        if model_wanted {
            let report = frame
                .pointer("/result")
                .or_else(|| frame.pointer("/params/payload"));
            if let Some(report) = report.filter(|report| report.is_object()) {
                self.shared.models.learn(report);
            }
        }
        self.learn_chats(&frame, asked.as_ref().map(|asked| asked.method.as_str()));

        // ── translation ──
        let mut changed = false;
        if let Some(result) = frame.get_mut("result").and_then(Value::as_object_mut) {
            if asked
                .as_ref()
                .is_some_and(|asked| asked.method == "approval.respond")
            {
                // The app counts the answers taken: 1 or more is "delivered", 0 is "already settled".
                let resolved =
                    i64::from(result.get("status").and_then(Value::as_str) == Some("resolved"));
                result.insert("resolved".to_owned(), json!(resolved));
                changed = true;
            }
            changed |= Self::readable(asked.as_ref(), result);
            changed |= self.starts_next(asked.as_ref(), result);
            changed |= say_karga(result, &self.shared.chats);
            if let Some(Value::Array(rows)) = result.get_mut("sessions") {
                for row in rows.iter_mut().filter_map(Value::as_object_mut) {
                    changed |= say_karga(row, &self.shared.chats);
                }
            }
        }
        if changed {
            frame.to_string()
        } else {
            text
        }
    }

    /// Whether a chat runs a turn, as Hermes last said of it: in the answer to `session.create` or
    /// `session.resume`, and in each `session.info` that carries a verdict. Events that only show a turn say
    /// nothing here; the verdict does.
    fn note_running(&mut self, frame: &Value) {
        let mut note = |body: &Value| {
            let Some(running) = body.get("running").and_then(Value::as_bool) else {
                return;
            };
            for key in ["session_id", "stored_session_id"] {
                if let Some(chat) = body.get(key).and_then(Value::as_str) {
                    self.running.insert(chat, running);
                }
            }
        };
        if let Some(result) = frame.get("result") {
            note(result);
        } else if is_event(frame, "session.info") {
            if let Some(payload) = frame.pointer("/params/payload") {
                note(payload);
            }
        }
    }

    /// What `prompt.submit`'s answer says of the prompt, in the words the apps were cut from (the module's doc
    /// says why). A chat whose state Hermes has not said of here is left as it came.
    fn starts_next(&self, asked: Option<&Asked>, result: &mut Map<String, Value>) -> bool {
        let Some(asked) = asked.filter(|asked| asked.method == "prompt.submit") else {
            return false;
        };
        let idle = || {
            asked
                .session
                .as_deref()
                .and_then(|chat| self.running.get(chat))
                .copied()
                == Some(false)
        };
        let starts = match result.get("status").and_then(Value::as_str) {
            // A word the apps cannot read: the claim began before the answer went out.
            Some("started") => true,
            Some("queued") => idle(),
            _ => return false,
        };
        if !starts {
            return false;
        }
        result.insert("status".to_owned(), json!("streaming"));
        true
    }

    /// What an answer carries that the phone cannot read as it comes; the module's doc says which, and why.
    fn readable(asked: Option<&Asked>, result: &mut Map<String, Value>) -> bool {
        let Some(asked) = asked else {
            return false;
        };
        if !matches!(
            asked.method.as_str(),
            "session.create" | "session.resume" | "session.most_recent"
        ) {
            return false;
        }
        result
            .get_mut("info")
            .and_then(Value::as_object_mut)
            .map_or(false, untitled)
    }

    /// Chats Karga opened: the answer to a `session.create` sent through here, a row Hermes still marks `karga`.
    fn learn_chats(&mut self, frame: &Value, asked: Option<&str>) {
        let Some(result) = frame.get("result").filter(|result| result.is_object()) else {
            return;
        };
        let mut ids: Vec<&str> = Vec::new();
        if asked == Some("session.create") {
            ids.extend(
                ["session_id", "stored_session_id"]
                    .iter()
                    .filter_map(|key| str_of(result, key)),
            );
        }
        let rows = result
            .get("sessions")
            .and_then(Value::as_array)
            .map(|rows| rows.as_slice())
            .unwrap_or_default();
        for row in std::iter::once(result).chain(rows) {
            if row.get("source").and_then(Value::as_str) == Some("karga") {
                ids.extend(
                    ["session_id", "id"]
                        .iter()
                        .filter_map(|key| str_of(row, key)),
                );
            }
        }
        if !ids.is_empty() {
            self.shared.chats.remember(ids);
        }
    }
}

/// Events start with this (kotlinx and Python write the keys in this order); a scan before any parse.
const EVENT_PREFIX: &str = r#"{"jsonrpc":"2.0","method":"event""#;

fn parse(text: &str) -> Option<Value> {
    serde_json::from_str::<Value>(text)
        .ok()
        .filter(Value::is_object)
}

/// Whether the frame is an event of this type.
fn is_event(frame: &Value, kind: &str) -> bool {
    frame.get("method").and_then(Value::as_str) == Some("event")
        && frame.pointer("/params/type").and_then(Value::as_str) == Some(kind)
}

/// A frame id as the phone wrote it (a number or a string): its JSON text.
fn id_key(id: &Value) -> Option<String> {
    match id {
        Value::Number(_) | Value::String(_) => Some(id.to_string()),
        _ => None,
    }
}

/// The execution generation a frame carries: on an event, on a reply, or in a refusal's data.
fn generation_in(frame: &Value) -> Option<i64> {
    [
        "/params/execution_generation",
        "/params/payload/execution_generation",
        "/result/execution_generation",
        "/error/data/execution_generation",
    ]
    .iter()
    .filter_map(|at| frame.pointer(at))
    .find_map(Value::as_i64)
}

/// The questions a frame carries: the backend's own request (a string id, `approval` or `clarify`), the event
/// it is relayed as on the canonical wire, or the open ones in a snapshot (`open_requests`, `prompts`). Each
/// with the chat it belongs to and the generation it was asked at, when the frame says.
fn questions_in(frame: &Value, session: &Option<String>) -> Vec<(String, String, Option<i64>)> {
    fn note(value: &Value, session: &Option<String>, out: &mut Vec<(String, String, Option<i64>)>) {
        let Some(question) = ["request_id", "prompt_id"]
            .iter()
            .find_map(|key| str_of(value, key))
        else {
            return;
        };
        let Some(session) = str_of(value, "session_id")
            .map(str::to_owned)
            .or_else(|| session.clone())
        else {
            return;
        };
        out.push((
            question.to_owned(),
            session,
            value.get("execution_generation").and_then(Value::as_i64),
        ));
    }
    let mut out = Vec::new();
    let is_a_question = matches!(frame.get("id"), Some(Value::String(_)))
        && matches!(
            frame.get("method").and_then(Value::as_str),
            Some("approval" | "clarify")
        );
    if is_a_question {
        note(frame.get("params").unwrap_or(frame), session, &mut out);
    }
    if matches!(
        frame.pointer("/params/type").and_then(Value::as_str),
        Some("approval.request" | "clarify.request")
    ) {
        note(
            frame.pointer("/params/payload").unwrap_or(frame),
            session,
            &mut out,
        );
    }
    if let Some(result) = frame.get("result").filter(|result| result.is_object()) {
        let snapshot_session = str_of(result, "session_id")
            .map(str::to_owned)
            .or_else(|| session.clone());
        for key in ["open_requests", "prompts"] {
            for question in result
                .get(key)
                .and_then(Value::as_array)
                .into_iter()
                .flatten()
            {
                note(question, &snapshot_session, &mut out);
            }
        }
    }
    out
}

/// For a chat Karga opened, the word the app and the observer read a chat by. True when it was not there yet.
/// A chat's title before Hermes has written one: `null` on the canonical wire, absent on the wire the installed
/// apps were cut from. Their models say it is a string that is never null, and the null ends a send before its
/// prompt goes out. `""` is the default those models were generated with.
fn untitled(info: &mut Map<String, Value>) -> bool {
    if info.get("title") == Some(&Value::Null) {
        info.insert("title".to_owned(), Value::String(String::new()));
        true
    } else {
        false
    }
}

fn say_karga(row: &mut Map<String, Value>, chats: &Chats) -> bool {
    let opened_here = ["session_id", "id"]
        .iter()
        .filter_map(|key| row.get(*key))
        .find_map(Value::as_str)
        .is_some_and(|id| chats.contains(id));
    if opened_here
        && row
            .get("source")
            .and_then(Value::as_str)
            .is_some_and(|source| source != "karga")
    {
        row.insert("source".to_owned(), Value::String("karga".to_owned()));
        true
    } else {
        false
    }
}

fn answer(id: Option<Value>, result: Value) -> String {
    json!({"jsonrpc": "2.0", "id": id, "result": result}).to_string()
}

fn not_found(id: Option<Value>) -> String {
    json!({"jsonrpc": "2.0", "id": id, "error": {"code": -32601, "message": "method not found"}})
        .to_string()
}

/// A random UUID, as Hermes' own client mints request ids.
fn uuid_v4() -> String {
    let mut bytes = [0u8; 16];
    getrandom::getrandom(&mut bytes).expect("OS entropy");
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    let hex: String = bytes.iter().map(|byte| format!("{byte:02x}")).collect();
    format!(
        "{}-{}-{}-{}-{}",
        &hex[..8],
        &hex[8..12],
        &hex[12..16],
        &hex[16..20],
        &hex[20..]
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    #[cfg(unix)]
    use std::os::unix::fs::PermissionsExt;

    // Synthetic frames in Hermes 1.0.0's shapes: the key names and verdicts are its, the ids are made up.
    const READY_CANONICAL: &str = r#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"skin":{},"change_events":true,"heartbeat":true,"resumed_handshake":true,"session_authority":true}}}"#;
    const READY_LEGACY: &str = r#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"skin":{},"change_events":true,"heartbeat":true,"resumed_handshake":true}}}"#;
    const CHAT: &str = "local-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    const STORED: &str = "local-fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

    fn canonical() -> Wire {
        let mut wire = Wire::new(Shared::in_memory());
        wire.on_hermes_frame(READY_CANONICAL.to_owned());
        wire
    }

    fn rewritten(verdict: Verdict) -> Value {
        match verdict {
            Verdict::Rewrite(text) => serde_json::from_str(&text).unwrap(),
            other => panic!("expected a rewrite, got {other:?}"),
        }
    }

    fn answered(verdict: &Verdict) -> Value {
        match verdict {
            Verdict::Answer(text) => serde_json::from_str(text).unwrap(),
            other => panic!("expected an answer, got {other:?}"),
        }
    }

    fn event(kind: &str, payload: Value) -> String {
        json!({"jsonrpc":"2.0","method":"event","params":{"type":kind,"session_id":CHAT,"payload":payload}}).to_string()
    }

    /// `session.resume`'s answer: where the phone's next Stop reads the generation.
    fn resumed(wire: &mut Wire, generation: i64) {
        let reply = json!({"jsonrpc":"2.0","id":2,"result":{"session_id":CHAT,"stored_session_id":STORED,"execution_generation":generation,"authority_epoch":3,"replay_epoch":"e","messages":[],"running":false}});
        wire.on_hermes_frame(reply.to_string());
    }

    #[test]
    fn before_ready_and_on_a_legacy_gateway_every_frame_passes_as_it_came() {
        let mut wire = Wire::new(Shared::in_memory());
        assert_eq!(wire.dialect(), None);
        let create =
            r#"{"jsonrpc":"2.0","id":1,"method":"session.create","params":{"source":"karga"}}"#
                .to_owned();
        assert_eq!(wire.on_phone_frame(create.clone()), Verdict::Forward);
        assert_eq!(wire.on_hermes_frame(READY_LEGACY.to_owned()), READY_LEGACY);
        assert_eq!(wire.dialect(), Some(Dialect::Legacy));
        assert_eq!(wire.on_phone_frame(create), Verdict::Forward);
        let stop = json!({"jsonrpc":"2.0","id":3,"method":"session.interrupt","params":{"session_id":CHAT}});
        assert_eq!(wire.on_phone_frame(stop.to_string()), Verdict::Forward);
        // And upstream frames are not read at all: the same string comes back.
        let list =
            json!({"jsonrpc":"2.0","id":4,"result":{"sessions":[{"id":CHAT,"source":"local"}]}});
        assert_eq!(wire.on_hermes_frame(list.to_string()), list.to_string());
    }

    #[test]
    fn the_wire_is_read_from_gateway_ready() {
        let mut wire = Wire::new(Shared::in_memory());
        // An event that merely mentions the name is not it.
        let other = event("session.info", json!({"update_command": "gateway.ready"}));
        wire.on_hermes_frame(other);
        assert_eq!(wire.dialect(), None);
        assert_eq!(
            wire.on_hermes_frame(READY_CANONICAL.to_owned()),
            READY_CANONICAL
        );
        assert_eq!(wire.dialect(), Some(Dialect::Canonical));
    }

    #[test]
    fn a_new_chat_is_opened_without_the_word_karga_and_with_a_request_id() {
        let mut wire = canonical();
        let out = rewritten(wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":7,"method":"session.create","params":{"source":"karga"}}).to_string(),
        ));
        assert_eq!(out["id"], 7);
        assert_eq!(out["method"], "session.create");
        let params = out["params"].as_object().unwrap();
        assert_eq!(
            params.len(),
            1,
            "source is gone, nothing else is added: {params:?}"
        );
        let request_id = params["request_id"].as_str().unwrap();
        assert_eq!(request_id.len(), 36, "a UUID: {request_id}");
        assert_eq!(&request_id[14..15], "4");
        // A frame that already names one keeps it.
        let out = rewritten(wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":8,"method":"session.create","params":{"source":"karga","request_id":"r1"}}).to_string(),
        ));
        assert_eq!(out["params"], json!({"request_id": "r1"}));
    }

    #[test]
    fn a_chat_without_a_title_yet_comes_to_the_phone_with_an_empty_one() {
        let mut wire = canonical();
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":7,"method":"session.create","params":{"source":"karga"}})
                .to_string(),
        );
        // The shape of a real answer, with made-up values: a null title, a null that may be one.
        let reply = json!({"jsonrpc":"2.0","id":7,"result":{"session_id":CHAT,"stored_session_id":STORED,"message_count":0,"messages":[],"running":false,"info":{"title":null,"model":"m","provider":"p","project":null}}});
        let out: Value = serde_json::from_str(&wire.on_hermes_frame(reply.to_string())).unwrap();
        assert_eq!(out["result"]["info"]["title"], "");
        assert_eq!(out["result"]["info"]["project"], Value::Null);
        assert_eq!(out["result"]["info"]["model"], "m");
        assert_eq!(out["result"]["session_id"], CHAT);
        assert_eq!(out["result"]["messages"], json!([]));
    }

    #[test]
    fn a_title_that_exists_is_left_alone_and_so_is_a_null_outside_a_chats_live_info() {
        let mut wire = canonical();
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":1,"method":"session.resume","params":{"session_id":CHAT,"source":"karga"}}).to_string(),
        );
        let reply =
            json!({"jsonrpc":"2.0","id":1,"result":{"session_id":CHAT,"info":{"title":"Notes"}}})
                .to_string();
        assert_eq!(wire.on_hermes_frame(reply.clone()), reply);
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":2,"method":"session.list","params":{"include_hidden":true}}).to_string(),
        );
        let other = json!({"jsonrpc":"2.0","id":2,"result":{"sessions":[{"id":CHAT,"title":null}],"info":{"title":null}}}).to_string();
        assert_eq!(wire.on_hermes_frame(other.clone()), other);
    }

    /// A fresh directory under the system temp dir, removed when it goes out of scope.
    struct TempDir(std::path::PathBuf);

    #[test]
    fn a_prompt_admitted_to_an_idle_chat_is_answered_as_the_turn_that_starts_next() {
        let mut wire = canonical();
        let ask = |wire: &mut Wire, id: i64, method: &str, params: Value| {
            wire.on_phone_frame(
                json!({"jsonrpc":"2.0","id":id,"method":method,"params":params}).to_string(),
            );
        };
        // A new chat: Hermes says it runs nothing.
        ask(&mut wire, 7, "session.create", json!({"source": "karga"}));
        wire.on_hermes_frame(
            json!({"jsonrpc":"2.0","id":7,"result":{"session_id":CHAT,"stored_session_id":STORED,"running":false,"info":{"title":null}}}).to_string(),
        );
        ask(
            &mut wire,
            8,
            "prompt.submit",
            json!({"session_id": CHAT, "text": "hi"}),
        );
        let out: Value = serde_json::from_str(&wire.on_hermes_frame(
            json!({"jsonrpc":"2.0","id":8,"result":{"admission_id":"a1","status":"queued","outcome":null,"execution_generation":null,"sequence":3}}).to_string(),
        )).unwrap();
        assert_eq!(out["result"]["status"], "streaming");
        // Everything else in the answer is as it came.
        assert_eq!(out["result"]["admission_id"], "a1");
        assert_eq!(out["result"]["sequence"], 3);
        assert_eq!(out["result"]["execution_generation"], Value::Null);
    }

    #[test]
    fn a_prompt_behind_a_running_turn_stays_queued_and_a_chat_hermes_said_nothing_of_is_left_alone()
    {
        let mut wire = canonical();
        let submit = |wire: &mut Wire, id: i64, chat: &str| {
            wire.on_phone_frame(
                json!({"jsonrpc":"2.0","id":id,"method":"prompt.submit","params":{"session_id":chat,"text":"hi"}}).to_string(),
            );
        };
        let queued = |id: i64| {
            json!({"jsonrpc":"2.0","id":id,"result":{"status":"queued","sequence":1}}).to_string()
        };
        // A chat Hermes last said was running: the prompt waits, as on the wire the apps speak.
        wire.on_hermes_frame(
            json!({"jsonrpc":"2.0","id":1,"result":{"session_id":CHAT,"running":true}}).to_string(),
        );
        submit(&mut wire, 2, CHAT);
        assert_eq!(wire.on_hermes_frame(queued(2)), queued(2));
        // A chat nothing was heard of: not guessed.
        submit(&mut wire, 3, STORED);
        assert_eq!(wire.on_hermes_frame(queued(3)), queued(3));
        // The turn ends, and Hermes says so of the chat: the next prompt starts the next turn.
        wire.on_hermes_frame(event(
            "session.info",
            json!({"stored_session_id": CHAT, "running": false}),
        ));
        submit(&mut wire, 4, CHAT);
        let out: Value = serde_json::from_str(&wire.on_hermes_frame(queued(4))).unwrap();
        assert_eq!(out["result"]["status"], "streaming");
        // A verdict about another chat is not this chat's; a `session.info` without one says nothing.
        wire.on_hermes_frame(event(
            "session.info",
            json!({"stored_session_id": STORED, "running": true}),
        ));
        wire.on_hermes_frame(event("session.info", json!({"stored_session_id": CHAT})));
        submit(&mut wire, 5, CHAT);
        let out: Value = serde_json::from_str(&wire.on_hermes_frame(queued(5))).unwrap();
        assert_eq!(out["result"]["status"], "streaming");
        // A claim that began before its answer went out: a word the apps cannot read.
        submit(&mut wire, 6, STORED);
        let started = json!({"jsonrpc":"2.0","id":6,"result":{"status":"started"}}).to_string();
        let out: Value = serde_json::from_str(&wire.on_hermes_frame(started)).unwrap();
        assert_eq!(out["result"]["status"], "streaming");
    }

    impl TempDir {
        fn new(tag: &str) -> Self {
            static NEXT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
            let dir = std::env::temp_dir().join(format!(
                "karga-wire-{tag}-{}-{}",
                std::process::id(),
                NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
            ));
            let _ = std::fs::remove_dir_all(&dir);
            std::fs::create_dir_all(&dir).unwrap();
            Self(dir)
        }

        fn path(&self) -> &std::path::Path {
            &self.0
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn a_chat_opened_here_is_remembered_from_the_answer_and_called_karga_afterwards() {
        let dir = TempDir::new("chats");
        let shared = Shared::load(dir.path(), crate::bots::Roster::new("default"));
        let mut wire = Wire::new(shared.clone());
        wire.on_hermes_frame(READY_CANONICAL.to_owned());
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":7,"method":"session.create","params":{"source":"karga"}})
                .to_string(),
        );
        let created = json!({"jsonrpc":"2.0","id":7,"result":{"session_id":CHAT,"stored_session_id":STORED,"execution_generation":1,"running":false,"prompts":[]}});
        assert_eq!(
            wire.on_hermes_frame(created.to_string()),
            created.to_string(),
            "the answer itself is not touched"
        );
        assert!(shared.chats.contains(CHAT) && shared.chats.contains(STORED));
        // Persisted beside the config file, readable by the next start.
        let again = Chats::load(dir.path());
        assert!(again.contains(CHAT));
        // And where the app reads the word, it is Karga's again.
        let list = json!({"jsonrpc":"2.0","id":8,"result":{"scope":"live","sessions":[{"id":CHAT,"source":"local","title":"t"},{"id":"local-other","source":"cli"}]}});
        let out: Value = serde_json::from_str(&wire.on_hermes_frame(list.to_string())).unwrap();
        assert_eq!(out["result"]["sessions"][0]["source"], "karga");
        assert_eq!(out["result"]["sessions"][1]["source"], "cli");
        let resumed = json!({"jsonrpc":"2.0","id":9,"result":{"session_id":CHAT,"source":"local","execution_generation":2}});
        let out: Value = serde_json::from_str(&wire.on_hermes_frame(resumed.to_string())).unwrap();
        assert_eq!(out["result"]["source"], "karga");
    }

    #[test]
    fn a_chat_hermes_still_marks_karga_is_remembered_too() {
        let shared = Shared::in_memory();
        let mut wire = Wire::new(shared.clone());
        wire.on_hermes_frame(READY_CANONICAL.to_owned());
        let list = json!({"jsonrpc":"2.0","id":4,"result":{"sessions":[{"id":"agent:main:karga:dm:1","source":"karga"},{"session_id":"agent:main:karga:dm:2","source":"karga"}]}});
        wire.on_hermes_frame(list.to_string());
        assert!(
            shared.chats.contains("agent:main:karga:dm:1")
                && shared.chats.contains("agent:main:karga:dm:2")
        );
    }

    #[test]
    fn stop_and_steer_carry_the_generation_of_the_resume_that_came_before() {
        let mut wire = canonical();
        resumed(&mut wire, 7);
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":3,"method":"session.interrupt","params":{"session_id":CHAT}}).to_string()));
        assert_eq!(
            out["params"],
            json!({"session_id": CHAT, "execution_generation": 7, "hold_queue": true})
        );
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":4,"method":"session.steer","params":{"session_id":CHAT,"text":"and also"}}).to_string()));
        assert_eq!(
            out["params"],
            json!({"session_id": CHAT, "text": "and also", "execution_generation": 7})
        );
        // What the phone already sends is kept.
        let out = rewritten(wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":5,"method":"session.interrupt","params":{"session_id":CHAT,"hold_queue":false}}).to_string(),
        ));
        assert_eq!(out["params"]["hold_queue"], false);
    }

    #[test]
    fn a_generation_moves_forward_only() {
        let mut wire = canonical();
        resumed(&mut wire, 7);
        assert_eq!(
            wire.on_hermes_frame(event(
                "session.control.update",
                json!({"execution_generation": 9})
            )),
            event("session.control.update", json!({"execution_generation": 9}))
        );
        assert_eq!(
            wire.on_hermes_frame(event(
                "session.control.update",
                json!({"execution_generation": 8})
            )),
            event("session.control.update", json!({"execution_generation": 8}))
        );
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":3,"method":"session.interrupt","params":{"session_id":CHAT}}).to_string()));
        assert_eq!(out["params"]["execution_generation"], 9);
        // The generation on the event itself, not in its payload.
        wire.on_hermes_frame(json!({"jsonrpc":"2.0","method":"event","params":{"type":"session.info","session_id":CHAT,"execution_generation":11,"payload":{}}}).to_string());
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":4,"method":"session.interrupt","params":{"session_id":CHAT}}).to_string()));
        assert_eq!(out["params"]["execution_generation"], 11);
    }

    #[test]
    fn a_stop_that_hermes_refused_teaches_the_generation_for_the_next_one() {
        let mut wire = canonical();
        let stop = json!({"jsonrpc":"2.0","id":3,"method":"session.interrupt","params":{"session_id":CHAT}});
        assert_eq!(
            wire.on_phone_frame(stop.to_string()),
            Verdict::Forward,
            "nothing known yet: as it came"
        );
        let refusal = json!({"jsonrpc":"2.0","id":3,"error":{"code":4001,"message":"stale_generation","data":{"reason":"stale_generation","execution_generation":5}}});
        assert_eq!(
            wire.on_hermes_frame(refusal.to_string()),
            refusal.to_string(),
            "the refusal reaches the phone as it is"
        );
        let out = rewritten(wire.on_phone_frame(stop.to_string()));
        assert_eq!(out["params"]["execution_generation"], 5);
    }

    #[test]
    fn an_approval_is_answered_in_the_authoritys_shape() {
        let mut wire = canonical();
        resumed(&mut wire, 7);
        // The question, as the backend asks it on its own socket.
        let question = json!({"jsonrpc":"2.0","id":"srq-000000000000000000000000","method":"approval","params":{"session_id":CHAT,"request_id":"srq-000000000000000000000000","command":"rm -rf /tmp/x","choices":["once","session","always","deny"]}});
        assert_eq!(
            wire.on_hermes_frame(question.to_string()),
            question.to_string()
        );
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"session_id":CHAT,"request_id":"srq-000000000000000000000000","choice":"once"}}).to_string()));
        assert_eq!(
            out["params"],
            json!({"session_id": CHAT, "execution_generation": 7, "prompt_id": "srq-000000000000000000000000", "choice": "once"})
        );
        // Without the chat, and with the app's `all`: both taken care of.
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":10,"method":"approval.respond","params":{"request_id":"srq-000000000000000000000000","choice":"always","all":true}}).to_string()));
        assert_eq!(
            out["params"],
            json!({"session_id": CHAT, "execution_generation": 7, "prompt_id": "srq-000000000000000000000000", "choice": "always"})
        );
        // The answer, with what the app counts.
        let reply = json!({"jsonrpc":"2.0","id":10,"result":{"status":"resolved","prompt_id":"srq-000000000000000000000000"}});
        let out: Value = serde_json::from_str(&wire.on_hermes_frame(reply.to_string())).unwrap();
        assert_eq!(out["result"]["resolved"], 1);
        assert_eq!(out["result"]["status"], "resolved");
        assert_eq!(
            wire.on_phone_frame(
                json!({"jsonrpc":"2.0","id":11,"method":"approval.respond","params":{"request_id":"srq-000000000000000000000000","choice":"once"}})
                    .to_string()
            ),
            Verdict::Rewrite(
                json!({"jsonrpc":"2.0","id":11,"method":"approval.respond","params":{"session_id":CHAT,"execution_generation":7,"prompt_id":"srq-000000000000000000000000","choice":"once"}})
                    .to_string()
            ),
            "the question is still known here (nothing retired it on this socket): translated"
        );
        let reply = json!({"jsonrpc":"2.0","id":11,"result":{"status":"already_resolved","prompt_id":"srq-000000000000000000000000"}});
        let out: Value = serde_json::from_str(&wire.on_hermes_frame(reply.to_string())).unwrap();
        assert_eq!(out["result"]["resolved"], 0);
    }

    /// karga-dev #28 (BL-01): the phone names the bot on `approval.respond`, and Hermes routes on it before
    /// anything else (`gateway/session_controls.py`, `_dispatch_checked`), so the bot is kept in the
    /// translated frame; without one the frame is the four keys, as before.
    #[test]
    fn an_approval_answered_in_another_bot_keeps_the_bot_the_phone_named() {
        let mut wire = canonical();
        resumed(&mut wire, 7);
        let question = json!({"jsonrpc":"2.0","id":"srq-000000000000000000000000","method":"approval","params":{"session_id":CHAT,"request_id":"srq-000000000000000000000000","command":"rm -rf /tmp/x","choices":["once","session","always","deny"]}});
        wire.on_hermes_frame(question.to_string());
        let four = json!({"session_id": CHAT, "execution_generation": 7, "prompt_id": "srq-000000000000000000000000", "choice": "once"});
        // With `profile: "ops"`: kept, next to the four keys and nothing else (the app's `all` is still dropped).
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"session_id":CHAT,"request_id":"srq-000000000000000000000000","choice":"once","profile":"ops","all":true}}).to_string()));
        assert_eq!(
            out["params"],
            json!({"session_id": CHAT, "execution_generation": 7, "prompt_id": "srq-000000000000000000000000", "choice": "once", "profile": "ops"})
        );
        // Without a profile: the four keys, as today.
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":10,"method":"approval.respond","params":{"session_id":CHAT,"request_id":"srq-000000000000000000000000","choice":"once"}}).to_string()));
        assert_eq!(out["params"], four);
        // A null, an empty or a non-string one names no bot: Hermes would refuse the leftover key it did not strip.
        for naming in [Value::Null, json!(""), json!(3)] {
            let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":11,"method":"approval.respond","params":{"session_id":CHAT,"request_id":"srq-000000000000000000000000","choice":"once","profile":naming}}).to_string()));
            assert_eq!(out["params"], four, "profile: {naming}");
        }
    }

    /// The other rewrites of `on_phone_frame` edit the params in place, so the bot the phone named stays.
    #[test]
    fn the_other_rewrites_keep_the_bot_the_phone_named() {
        let mut wire = canonical();
        resumed(&mut wire, 7);
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":7,"method":"session.create","params":{"source":"karga","profile":"ops"}}).to_string()));
        let params = out["params"].as_object().unwrap();
        assert_eq!(
            params.len(),
            2,
            "source gone, request_id added, profile kept: {params:?}"
        );
        assert_eq!(out["params"]["profile"], "ops");
        assert!(out["params"]["request_id"].is_string());
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":8,"method":"session.interrupt","params":{"session_id":CHAT,"profile":"ops"}}).to_string()));
        assert_eq!(
            out["params"],
            json!({"session_id": CHAT, "execution_generation": 7, "hold_queue": true, "profile": "ops"})
        );
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":9,"method":"session.steer","params":{"session_id":CHAT,"text":"and also","profile":"ops"}}).to_string()));
        assert_eq!(
            out["params"],
            json!({"session_id": CHAT, "text": "and also", "execution_generation": 7, "profile": "ops"})
        );
    }

    #[test]
    fn a_question_is_learned_from_its_event_and_from_a_snapshot() {
        let mut wire = canonical();
        let asked_at = event(
            "approval.request",
            json!({"prompt_id":"pr-1","kind":"approval","execution_generation":4,"command":"ls"}),
        );
        wire.on_hermes_frame(asked_at);
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"request_id":"pr-1","choice":"deny"}}).to_string()));
        assert_eq!(
            out["params"],
            json!({"session_id": CHAT, "execution_generation": 4, "prompt_id": "pr-1", "choice": "deny"})
        );
        // A cold open: the open questions are in the resume's snapshot, the chat's generation with it.
        let mut wire = canonical();
        let snapshot = json!({"jsonrpc":"2.0","id":2,"result":{"session_id":CHAT,"stored_session_id":STORED,"execution_generation":6,"open_requests":[{"request_id":"srq-000000000000000000000001","method":"approval"}],"prompts":[{"prompt_id":"pr-2","kind":"clarify"}]}});
        wire.on_hermes_frame(snapshot.to_string());
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"request_id":"srq-000000000000000000000001","choice":"once"}}).to_string()));
        assert_eq!(out["params"]["execution_generation"], 6);
        assert_eq!(out["params"]["session_id"], CHAT);
    }

    #[test]
    fn an_answer_is_translated_by_the_chats_generation_alone_and_refused_without_one() {
        let mut wire = canonical();
        resumed(&mut wire, 7);
        // Not a question this socket relayed (one from before a restart, say), but the chat is known: the
        // authority judges the question itself (`already_resolved`, or taken).
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"session_id":CHAT,"request_id":"srq-unknown","choice":"once"}}).to_string()));
        assert_eq!(
            out["params"],
            json!({"session_id": CHAT, "execution_generation": 7, "prompt_id": "srq-unknown", "choice": "once"})
        );
        // A question known but no generation for its chat: the phone's own frame is the way.
        let mut wire = canonical();
        wire.on_hermes_frame(json!({"jsonrpc":"2.0","id":"srq-000000000000000000000000","method":"approval","params":{"session_id":"local-other","request_id":"srq-000000000000000000000000"}}).to_string());
        let out = answered(&wire.on_phone_frame(json!({"jsonrpc":"2.0","id":10,"method":"approval.respond","params":{"request_id":"srq-000000000000000000000000","choice":"once"}}).to_string()));
        assert_eq!(out["error"]["code"], -32601);
    }

    #[test]
    fn the_model_is_answered_here_from_what_model_options_reported() {
        let shared = Shared::in_memory();
        let mut wire = Wire::new(shared.clone());
        wire.on_hermes_frame(READY_CANONICAL.to_owned());
        let ask = json!({"jsonrpc":"2.0","id":5,"method":"config.get","params":{"key":"provider"}});
        assert_eq!(
            wire.on_phone_frame(ask.to_string()),
            Verdict::Forward,
            "nothing known yet"
        );
        // The phone's own picker asked; that answer passes through and is kept.
        let options = json!({"jsonrpc":"2.0","id":6,"result":{"model":"example-model","provider":"example-provider","providers":["example-provider"]}});
        assert_eq!(
            wire.on_hermes_frame(options.to_string()),
            options.to_string()
        );
        let out = answered(&wire.on_phone_frame(ask.to_string()));
        assert_eq!(
            out,
            json!({"jsonrpc":"2.0","id":5,"result":{"model":"example-model","provider":"example-provider","providers":["example-provider"]}})
        );
        // Any other key is Hermes' to answer.
        let other =
            json!({"jsonrpc":"2.0","id":5,"method":"config.get","params":{"key":"reasoning"}});
        assert_eq!(wire.on_phone_frame(other.to_string()), Verdict::Forward);
        // A `session.info` that passes by is enough until then, and keeps the list of providers once there.
        let mut fresh = Wire::new(Shared::in_memory());
        fresh.on_hermes_frame(READY_CANONICAL.to_owned());
        fresh.on_hermes_frame(event("session.info", json!({"model":"m2","provider":"p2"})));
        assert_eq!(
            fresh.shared.models.get(),
            Some(json!({"model":"m2","provider":"p2","providers":[]}))
        );
        fresh
            .shared
            .models
            .learn(&json!({"model":"m3","provider":"p3","providers":["p3"]}));
        fresh
            .shared
            .models
            .learn(&json!({"model":"m4","provider":"p4"}));
        assert_eq!(
            fresh.shared.models.get(),
            Some(json!({"model":"m4","provider":"p4","providers":["p3"]}))
        );
    }

    #[test]
    fn a_profiles_list_answer_is_narrowed_to_the_servers_bots_on_either_wire() {
        // karga-dev #14: Hermes lists every profile on the machine, with home paths. The phone gets this
        // server's bots, in the server's order and without the paths.
        let roster = crate::bots::Roster::new("karga");
        roster.learn(&[("default".to_owned(), true), ("ops".to_owned(), true)]);
        let row = |name: &str| json!({"name": name, "path": format!("/home/user/.hermes/profiles/{name}"), "display_name": name});
        let answer = |id: u64| {
            json!({"jsonrpc":"2.0","id":id,"result":{"profiles":[row("default"),row("maintainer"),row("ops")],"bot_mode_protocol":true}}).to_string()
        };
        let ask = json!({"jsonrpc":"2.0","id":9,"method":"profiles.list","params":{"include_sessions":true}}).to_string();
        let names = |text: &str| -> Vec<String> {
            let narrowed: serde_json::Value = serde_json::from_str(text).unwrap();
            narrowed["result"]["profiles"]
                .as_array()
                .unwrap()
                .iter()
                .map(|row| row["name"].as_str().unwrap().to_owned())
                .collect()
        };
        // Before `gateway.ready` nothing else is translated; this is.
        let mut wire = Wire::new(Shared::in_memory_with(roster.clone()));
        assert_eq!(wire.on_phone_frame(ask.clone()), Verdict::Forward);
        let narrowed = wire.on_hermes_frame(answer(9));
        assert_eq!(
            names(&narrowed),
            ["default", "ops"],
            "this server's bots, in its order: the gateway lists default and ops (karga-dev #20), not maintainer"
        );
        let narrowed: serde_json::Value = serde_json::from_str(&narrowed).unwrap();
        assert!(
            narrowed["result"]["profiles"][0].get("path").is_none(),
            "no home path reaches the phone"
        );
        assert!(
            narrowed["result"]["profiles"]
                .as_array()
                .unwrap()
                .iter()
                .all(|row| row.get("path").is_none()),
            "no home path reaches the phone, of any bot"
        );
        assert_eq!(narrowed["result"]["profiles"][1]["display_name"], "ops");
        assert_eq!(
            narrowed["result"]["bot_mode_protocol"], true,
            "the rest of the answer passes as it came"
        );
        // An answer to a list this socket never asked is Hermes' own, word for word.
        let unasked = json!({"jsonrpc":"2.0","id":10,"result":{"profiles":[row("maintainer")]}});
        assert_eq!(
            wire.on_hermes_frame(unasked.to_string()),
            unasked.to_string()
        );
        // On the legacy wire, and on the canonical one.
        for ready in [READY_LEGACY, READY_CANONICAL] {
            let mut wire = Wire::new(Shared::in_memory_with(roster.clone()));
            wire.on_hermes_frame(ready.to_owned());
            assert_eq!(wire.on_phone_frame(ask.clone()), Verdict::Forward);
            assert_eq!(
                names(&wire.on_hermes_frame(answer(9))),
                ["default", "ops"],
                "{ready:.40}"
            );
        }
    }

    #[test]
    fn the_model_of_another_bot_is_hermes_own_answer() {
        // karga-dev #14: the one model kept here is the default bot's. A question that names another bot is
        // left to Hermes, whatever this side learned of the default bot's model.
        let roster = crate::bots::Roster::new("karga");
        let mut wire = Wire::new(Shared::in_memory_with(roster));
        wire.on_hermes_frame(READY_CANONICAL.to_owned());
        let options = json!({"jsonrpc":"2.0","id":6,"result":{"model":"example-model","provider":"example-provider","providers":["example-provider"]}});
        assert_eq!(
            wire.on_hermes_frame(options.to_string()),
            options.to_string()
        );
        for naming in [None, Some(""), Some("karga")] {
            let mut params = json!({"key":"provider"});
            if let Some(named) = naming {
                params["profile"] = json!(named);
            }
            let ask =
                json!({"jsonrpc":"2.0","id":5,"method":"config.get","params":params}).to_string();
            assert_eq!(
                answered(&wire.on_phone_frame(ask))["result"]["model"],
                "example-model",
                "{naming:?}"
            );
        }
        let ops = json!({"jsonrpc":"2.0","id":5,"method":"config.get","params":{"key":"provider","profile":"ops"}}).to_string();
        assert_eq!(
            wire.on_phone_frame(ops),
            Verdict::Forward,
            "ops' model is Hermes' to say"
        );
    }

    #[test]
    fn a_reply_or_a_question_is_read_and_a_delta_is_not() {
        let mut wire = canonical();
        let delta = r#"  {"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"local-x","seq":12,"payload":{"text":"hello","turn_id":"t1"}}}"#.to_owned();
        assert_eq!(wire.on_hermes_frame(delta.clone()), delta);
        // Not JSON, or not an object: as it came.
        assert_eq!(wire.on_hermes_frame("not json".to_owned()), "not json");
        assert_eq!(wire.on_hermes_frame("[1,2]".to_owned()), "[1,2]");
        assert_eq!(wire.on_phone_frame("not json".to_owned()), Verdict::Forward);
        assert_eq!(wire.on_phone_frame("[1,2]".to_owned()), Verdict::Forward);
        // An answer to a question (a response frame) has no method: nothing to translate, either way.
        let answer_frame =
            r#"{"jsonrpc":"2.0","id":"srq-000000000000000000000000","result":{"choice":"once"}}"#
                .to_owned();
        assert_eq!(wire.on_phone_frame(answer_frame.clone()), Verdict::Forward);
        assert_eq!(wire.on_hermes_frame(answer_frame.clone()), answer_frame);
    }

    /// A sink that keeps what it was given.
    #[derive(Clone, Default)]
    struct Collect(Arc<Mutex<Vec<Message>>>);

    impl Sink<Message> for Collect {
        type Error = std::convert::Infallible;

        fn poll_ready(
            self: std::pin::Pin<&mut Self>,
            _: &mut std::task::Context<'_>,
        ) -> std::task::Poll<Result<(), Self::Error>> {
            std::task::Poll::Ready(Ok(()))
        }

        fn start_send(self: std::pin::Pin<&mut Self>, message: Message) -> Result<(), Self::Error> {
            self.0.lock().unwrap().push(message);
            Ok(())
        }

        fn poll_flush(
            self: std::pin::Pin<&mut Self>,
            _: &mut std::task::Context<'_>,
        ) -> std::task::Poll<Result<(), Self::Error>> {
            std::task::Poll::Ready(Ok(()))
        }

        fn poll_close(
            self: std::pin::Pin<&mut Self>,
            _: &mut std::task::Context<'_>,
        ) -> std::task::Poll<Result<(), Self::Error>> {
            std::task::Poll::Ready(Ok(()))
        }
    }

    /// A gateway's answers, scripted: one text frame per entry, in order.
    fn gateway(frames: Vec<String>) -> impl Stream<Item = Result<Message, std::io::Error>> {
        futures_util::stream::iter(frames.into_iter().map(|text| Ok(Message::Text(text))))
    }

    fn reply(id: u64, result: Value) -> String {
        json!({"jsonrpc": "2.0", "id": id, "result": result}).to_string()
    }

    fn refusal(id: u64, code: i64, message: &str) -> String {
        json!({"jsonrpc": "2.0", "id": id, "error": {"code": code, "message": message, "data": {"reason": message}}})
            .to_string()
    }

    /// Hermes 1.0.0's answers to the check, in the order the calls are made (ids 2 to 7), with an event
    /// in between for good measure.
    fn canonical_answers() -> Vec<String> {
        vec![
            READY_CANONICAL.to_owned(),
            reply(
                2,
                json!({"model":"example-model","provider":"example-provider","providers":["example-provider"]}),
            ),
            event("sessions.changed", json!({})),
            reply(3, json!({"value":"medium","display":"Medium"})),
            refusal(4, 4001, "not_found"),
            refusal(5, 4001, "permission_denied"),
            refusal(6, 4001, "not_found"),
            refusal(7, 4001, "not_found"),
        ]
    }

    fn sent_text(message: &Message) -> String {
        match message {
            Message::Text(text) => text.as_str().to_owned(),
            other => panic!("expected a text frame, got {other:?}"),
        }
    }

    #[tokio::test(start_paused = true)]
    async fn the_check_reads_a_canonical_gateway_as_it_was_recorded() {
        let sent = Collect::default();
        let learned = probe((gateway(canonical_answers()), sent.clone()))
            .await
            .expect("a gateway");
        assert_eq!(learned.dialect, Dialect::Canonical);
        assert_eq!(learned.conformance, Conformance::Ok);
        assert_eq!(learned.verdict(), "ok");
        assert_eq!(
            learned.model.as_ref().and_then(|m| m["model"].as_str()),
            Some("example-model")
        );
        assert_eq!(
            learned.report(),
            Report {
                wire: "canonical",
                conformance: "ok",
                detail: None,
                model: Some(
                    json!({"model":"example-model","provider":"example-provider","providers":["example-provider"]})
                ),
            }
        );
        // Six calls, each for a chat that does not exist; the approval answer has exactly the four keys.
        let asked: Vec<Value> = sent
            .0
            .lock()
            .unwrap()
            .iter()
            .map(|message| serde_json::from_str(&sent_text(message)).unwrap())
            .collect();
        let methods: Vec<&str> = asked
            .iter()
            .map(|frame| frame["method"].as_str().unwrap())
            .collect();
        assert_eq!(
            methods,
            [
                "model.options",
                "config.get",
                "session.resume",
                "prompt.submit",
                "session.interrupt",
                "approval.respond"
            ]
        );
        assert_eq!(
            asked[5]["params"],
            json!({"session_id": NO_CHAT, "execution_generation": 0, "prompt_id": NO_CHAT, "choice": "once"})
        );
        assert!(asked[2..]
            .iter()
            .all(|frame| frame["params"]["session_id"] == NO_CHAT));
        assert_eq!(asked[3]["params"]["text"], "");
    }

    #[tokio::test(start_paused = true)]
    async fn a_taken_call_for_a_chat_that_does_not_exist_is_broken_and_stops_the_check() {
        let mut frames = canonical_answers();
        frames[5] = reply(5, json!({"admission_id": "a1", "status": "queued"})); // prompt.submit, taken
        let sent = Collect::default();
        let learned = probe((gateway(frames), sent.clone())).await.unwrap();
        assert_eq!(
            learned.conformance,
            Conformance::Broken("prompt.submit: taken for a chat that does not exist".into())
        );
        assert_eq!(learned.verdict(), "broken");
        assert_eq!(
            sent.0.lock().unwrap().len(),
            4,
            "nothing is asked after a broken call"
        );
        assert_eq!(
            learned.report().detail.as_deref(),
            Some("prompt.submit: taken for a chat that does not exist")
        );
    }

    #[tokio::test(start_paused = true)]
    async fn a_call_that_must_be_served_and_is_not_is_broken() {
        let mut frames = canonical_answers();
        frames[1] = refusal(2, -32601, "unknown method: model.options");
        let learned = probe((gateway(frames), Collect::default())).await.unwrap();
        assert_eq!(
            learned.conformance,
            Conformance::Broken(
                "model.options: refused, -32601 unknown method: model.options".into()
            )
        );
        assert!(learned.model.is_none());
    }

    #[tokio::test(start_paused = true)]
    async fn another_refusal_wording_is_drifted_not_broken() {
        let mut frames = canonical_answers();
        frames[7] = refusal(7, 4001, "invalid_params"); // approval.respond: the shape, not the chat, refused
        let sent = Collect::default();
        let learned = probe((gateway(frames), sent.clone())).await.unwrap();
        assert_eq!(
            learned.conformance,
            Conformance::Drifted("approval.respond: invalid_params (recorded: not_found)".into())
        );
        assert_eq!(learned.verdict(), "drifted");
        assert_eq!(
            sent.0.lock().unwrap().len(),
            6,
            "the check goes on after a drift"
        );
        assert_eq!(learned.report().wire, "canonical");
    }

    #[tokio::test(start_paused = true)]
    async fn a_gateway_that_stays_silent_is_broken() {
        let learned = probe((
            gateway(vec![READY_CANONICAL.to_owned()]),
            Collect::default(),
        ))
        .await
        .unwrap();
        assert_eq!(
            learned.conformance,
            Conformance::Broken("model.options: no answer".into())
        );
    }

    #[tokio::test(start_paused = true)]
    async fn on_a_legacy_gateway_only_the_two_calls_every_chat_begins_with_are_made() {
        let frames = vec![
            READY_LEGACY.to_owned(),
            reply(2, json!({"model":"m","provider":"p","providers":[]})),
            reply(3, json!({"value":"medium","display":"Medium"})),
        ];
        let sent = Collect::default();
        let learned = probe((gateway(frames), sent.clone())).await.unwrap();
        assert_eq!(learned.dialect, Dialect::Legacy);
        assert_eq!(learned.conformance, Conformance::Ok);
        let asked = sent.0.lock().unwrap();
        let methods: Vec<String> = asked
            .iter()
            .map(|message| {
                serde_json::from_str::<Value>(&sent_text(message)).unwrap()["method"]
                    .as_str()
                    .unwrap()
                    .to_owned()
            })
            .collect();
        assert_eq!(methods, ["model.options", "config.get"]);
        drop(asked);
        // And a gateway that stopped serving one of them is not one Karga can talk to either.
        let frames = vec![
            READY_LEGACY.to_owned(),
            refusal(2, -32601, "unknown method"),
            reply(3, json!({"value":"medium"})),
        ];
        let learned = probe((gateway(frames), Collect::default())).await.unwrap();
        assert_eq!(
            learned.conformance,
            Conformance::Broken("model.options: refused, -32601 unknown method".into())
        );
    }

    #[tokio::test(start_paused = true)]
    async fn a_socket_that_is_not_a_gateway_s_says_so() {
        let frames = vec![event("message.delta", json!({"text": "x"}))];
        assert_eq!(
            probe((gateway(frames), Collect::default())).await,
            Err(Silent::NotAGateway)
        );
        assert_eq!(
            probe((gateway(vec![]), Collect::default())).await,
            Err(Silent::NoHello)
        );
    }

    #[tokio::test(start_paused = true)]
    async fn model_options_served_without_a_model_is_ok_and_kept() {
        // A profile with no model set is the profile's business, not a verdict on the gateway; and the
        // answer is kept, so the app's model read is still answered here.
        let mut frames = canonical_answers();
        frames[1] = reply(2, json!({"model": "", "provider": "", "providers": []}));
        let learned = probe((gateway(frames), Collect::default())).await.unwrap();
        assert_eq!(learned.conformance, Conformance::Ok);
        assert_eq!(
            learned.model,
            Some(json!({"model": "", "provider": "", "providers": []}))
        );
        assert_eq!(
            model_name(learned.model.as_ref().unwrap()),
            None,
            "and a person reads it as none set"
        );
    }

    #[test]
    fn what_a_probe_learned_is_kept_for_health_and_doctor() {
        let shared = Shared::in_memory();
        assert!(
            shared.report().is_none(),
            "nothing until a socket of this server's own asked"
        );
        let learned = Learned {
            dialect: Dialect::Canonical,
            conformance: Conformance::Broken(
                "prompt.submit: taken for a chat that does not exist".into(),
            ),
            model: None,
        };
        shared.note(&learned);
        assert_eq!(shared.report().unwrap().conformance, "broken");
        assert_eq!(
            shared.report().unwrap().detail.as_deref(),
            Some("prompt.submit: taken for a chat that does not exist")
        );
        assert_eq!(
            shared.models.get(),
            None,
            "no model came back: the app's read is not answered from nothing"
        );
        let learned = Learned {
            dialect: Dialect::Canonical,
            conformance: Conformance::Ok,
            model: Some(json!({"model":"m","provider":"p","providers":["p"]})),
        };
        shared.note(&learned);
        assert_eq!(shared.report().unwrap().conformance, "ok");
        assert_eq!(
            shared.models.get(),
            Some(json!({"model":"m","provider":"p","providers":["p"]})),
            "what the app reads the chat's model from"
        );
        let learned = Learned {
            dialect: Dialect::Canonical,
            conformance: Conformance::Broken("model.options: no answer".into()),
            model: None,
        };
        shared.note(&learned);
        assert_eq!(
            shared.models.get(),
            Some(json!({"model":"m","provider":"p","providers":["p"]})),
            "a later probe without a model keeps the last one"
        );
    }

    #[test]
    fn the_ledger_is_bounded_and_takes_ids_only() {
        let dir = TempDir::new("ledger");
        let chats = Chats::load(dir.path());
        chats.remember(["", "has space", "line\nbreak", &"x".repeat(200)]);
        assert!(
            !dir.path().join("karga-chats.json").exists(),
            "nothing worth a line was written"
        );
        let ids: Vec<String> = (0..(MAX_CHATS + 5)).map(|n| format!("local-{n}")).collect();
        chats.remember(ids.iter().map(String::as_str));
        assert!(!chats.contains("local-0"), "the oldest left first");
        assert!(chats.contains(&format!("local-{}", MAX_CHATS + 4)));
        let again = Chats::load(dir.path());
        assert!(again.contains(&format!("local-{}", MAX_CHATS + 4)));
        #[cfg(unix)]
        {
            let mode = std::fs::metadata(dir.path().join("karga-chats.json"))
                .unwrap()
                .permissions()
                .mode()
                & 0o777;
            assert_eq!(mode, 0o600);
        }
    }
}
