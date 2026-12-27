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
//! | `session.create {source: "karga"}` | `invalid_params`, field `source` | the same frame without `source`, with a minted `request_id`, and in the shape the gateway's own client sends ([`Wire::create_params`]: no `close_on_disconnect`, `cols`, `reasoning_effort`, `fast`, `room_plumbing` or `idempotency_key`; each is the key it became) |
//! | `session.resume {lazy: …}` | `invalid_params`, field `lazy` | without `lazy`, with `omit_messages: false` |
//! | `session.activate` | `unknown method` | `session.resume {session_id, profile}`, and its answer is read as a resume's |
//! | `prompt.submit` without a `submission_id` | taken; but the dashboard's relay repairs the frame, and from then on takes the socket for an old client's (below) | with a minted `submission_id`; one the phone sent is left alone |
//! | `session.interrupt`, `session.steer` | `stale_generation` | with the chat's `execution_generation`, read from its replies and events; a Stop also holds the queue (`hold_queue`), as Hermes' own client sends it |
//! | `approval.respond {request_id, choice}` | `invalid_params` | `{session_id, execution_generation, prompt_id, choice}` for a question this server knows ([`Prompts`]), remembered with the chat's generation at that moment (the choice words — `once`, `session`, `always`, `deny` — are the same on both sides); a `profile` the phone sent is kept, else the bot the chat is in, since Hermes routes on it first and strips it for this verb itself. An allow of a batched schedule card (`jobs`, 1.1.0) names every row the card showed in `include`; without it Hermes refuses the allow |
//! | `config.get {key: "provider"}` | `invalid_params` | answered here with what `model.options` reports: the same three keys |
//!
//! and a chat opened through the gateway is stored as a plain local chat — nothing says Karga opened it — so
//! the word `karga` is put back where the app and the observer read it ([`Chats`]).
//!
//! No frame of ours needs the relay's repair (`hermes_cli/web_server_session_relay.py`, `fix_up_old_shape`: a
//! repaired frame marks the socket an old client's), so every frame of Hermes reaches this side as the gateway
//! sent it, and what the relay does for an old client is done here, with the bot named
//! (`web_server_session_relay_prompts.py`, `OldPromptWire`). Hermes asks through `approval.request` /
//! `clarify.request` events; the phone gets the request it knows, `{"id": "karga-prompt-<prompt_id>",
//! "method": "approval" | "clarify", "params": …}` ([`prompt_request`]). A batched schedule card (1.1.0,
//! `jobs`) comes with one line per job at the end of its `description`, and an allow names every job in
//! `include`, by both ways an answer goes up. The phone's answer — a response frame to
//! that id, or a `clarify.lock` on it — goes up as `approval.respond` / `clarify.respond` with the chat, the
//! generation the prompt was asked at and, when the chat is in a bot other than the default one, its `profile`:
//! without it the answer lands in the default bot, where Hermes finds no such prompt. A null or missing answer
//! is the empty string, a skip. A `*.settled` event takes a card down that this phone has not answered
//! (`request.cancel`); one it answered is taken down by the app itself. The prompts open on Hermes are kept for
//! every socket together ([`Prompts`]): a phone that loses its socket answers on the next one. A prompt that
//! already waits when a chat is opened, or a socket comes back, is in no event to translate: Hermes 1.0 lists
//! it in a resume's answer (`prompts`) and, raw, among the events of a `session.events.since` replay, while
//! `open_requests` — the field the phone reads its cards from — holds Hermes' own `srq-` requests alone. So
//! each listed prompt is appended to `open_requests` as the request a live prompt gets, after the `srq-`
//! entries, and recorded like one ([`Wire::list_prompts`]); one this phone answered a moment before is left
//! out, the resume having been on its way. Hermes' own
//! `srq-` requests (a batch clarify, secrets, sudo) pass as they are, both ways, answered by id. The reply to a
//! respond call minted here never reaches the phone; on `stale_generation` the call is sent once more with the
//! generation Hermes named ([`Wire::minted_reply`]). Everything else passes as it came: the events, `prompt.submit`
//! with its id, attachments.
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
//! running turn it stays `queued` ([`Wire::starts_next`]). Hermes' own word is kept beside, as `admission`, on
//! every answer: a phone retries a send whose answer was lost under the same `submission_id` (BL-11), and
//! Hermes answers with the same admission, by then `started`, `queued`, `terminal` or `unknown`. The first two
//! read as above; the others are words the apps cannot decode, and read as `queued`, with the word beside and
//! `outcome` as it came. On the legacy wire, whose contract refuses a key it does not know, the phone's
//! `submission_id` is removed from a `prompt.submit` and nothing else changes; before `gateway.ready` a frame
//! passes as it came. `/health` says `submission_ids: true` for this.
//!
//! The same goes for a resume's answer, from which the phone learns what runs: Hermes 1.0 sends neither
//! `inflight` nor `queued` but lists the chat's admissions in `pending`, in order, each `started` or `queued`
//! with its text. For an answer without an `inflight`, the first `started` admission that is not on its way
//! into the running turn (`steering`) is sent as `inflight {user: its text, assistant: "", streaming: true}`,
//! marked `display_kind: "internal_notification"` when Hermes started it itself (`automation`) or wrote it
//! for the model alone (`display_kind: "hidden"`, whose text goes out empty); the first `queued` admission
//! that is neither is `queued: {user}`, whether or not a turn runs. A chat that runs with no such admission
//! gets no `inflight`, and nothing is guessed ([`Wire::from_admissions`]).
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

/// What becomes of one text frame from the phone: the profile guard's outcomes (`profile_guard.rs`), and
/// what the wire step makes of an answer to a question it asked in its own name.
#[derive(Debug, PartialEq, Eq)]
pub enum Verdict {
    /// Forward the frame exactly as it came.
    Forward,
    /// Forward this frame instead.
    Rewrite(String),
    /// Forward nothing; answer the phone with this frame.
    Answer(String),
    /// Forward nothing, and answer nothing: there is nothing this side can do with the frame.
    Drop,
    /// Forward this frame, and answer the phone with that one too (a `clarify.lock` on one of our prompts).
    Both { upstream: String, answer: String },
}

/// What becomes of one text frame from Hermes.
#[derive(Debug, PartialEq, Eq)]
pub enum FromHermes {
    /// To the phone, as it came or translated.
    ToPhone(String),
    /// Nothing reaches the phone for it.
    Dropped,
    /// Nothing reaches the phone for it; this frame goes back to Hermes instead (an answer sent again).
    ToHermes(String),
}

/// What every part that speaks of Hermes shares: the chats Karga opened, the default bot's model, the bots this
/// server offers, the prompts open on Hermes, and what the last socket of karga-core's own learned of the
/// gateway.
#[derive(Clone)]
pub struct Shared {
    pub chats: Arc<Chats>,
    pub models: Arc<Models>,
    /// The bots this server offers a phone (`bots.rs`).
    pub roster: Arc<crate::bots::Roster>,
    /// The prompts open on Hermes, for every phone socket.
    prompts: Arc<Prompts>,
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
            prompts: Arc::new(Prompts::new()),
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
            prompts: Arc::new(Prompts::new()),
            report: Arc::new(RwLock::new(None)),
        }
    }
}

// ── The prompts open on Hermes ──────────────────────────────────────────────

/// Which of Hermes' two questions a prompt is.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    Approval,
    Clarify,
}

impl Kind {
    /// The word the phone's request and the gateway's respond call share.
    fn word(self) -> &'static str {
        match self {
            Kind::Approval => "approval",
            Kind::Clarify => "clarify",
        }
    }
}

/// A prompt Hermes asked and has not settled: what an answer needs to name it by. The question and every
/// answer stay out of it: an id, where and when it was asked, and which rows of a schedule card the phone
/// was shown.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct OpenPrompt {
    pub session: String,
    /// The execution generation the prompt was asked at; -1 until this side learned it.
    pub generation: i64,
    pub kind: Kind,
    /// The bot the chat is in: `None` for the default bot, or until a frame of the phone's said which.
    pub bot: Option<String>,
    /// The rows of a batched schedule card the phone can be shown (`jobs`, Hermes 1.1.0), by index: an
    /// allow names them in `include`. Indices alone, as the id above; empty for every other card.
    pub jobs: Vec<i64>,
}

/// Enough for every prompt open on a machine's bots at once, and then some; the oldest leave first past it.
const MAX_OPEN_PROMPTS: usize = 256;

/// The prompts open on Hermes, by id, for every phone socket together: a phone shows a card, loses its
/// socket, reconnects and answers, and the new socket's [`Wire`] has never seen the prompt. In memory only,
/// bounded, oldest out first; a prompt leaves when Hermes settles it. Nothing of a question or an answer is
/// kept here, and nothing of it is logged.
pub struct Prompts(Mutex<Bounded<OpenPrompt>>);

impl Prompts {
    fn new() -> Self {
        Self(Mutex::new(Bounded::new(MAX_OPEN_PROMPTS)))
    }

    fn lock(&self) -> MutexGuard<'_, Bounded<OpenPrompt>> {
        self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// The prompt with this id, while it is open.
    fn get(&self, id: &str) -> Option<OpenPrompt> {
        self.lock().get(id).cloned()
    }

    /// Hermes asked, or a snapshot lists it as waiting. A bot learned for the chat already is kept: a
    /// replayed event, or a socket that never saw the chat opened, names none.
    fn open(&self, id: &str, mut prompt: OpenPrompt) {
        if prompt.bot.is_none() {
            prompt.bot = self.get(id).and_then(|known| known.bot);
        }
        self.lock().insert(id, prompt);
    }

    /// Hermes settled it: the prompt leaves, and is handed back for the cancel.
    fn settle(&self, id: &str) -> Option<OpenPrompt> {
        self.lock().take(id)
    }

    /// A frame of the phone's said which bot a chat is in: every prompt open in that chat names it from now on.
    fn learn_bot(&self, session: &str, bot: Option<String>) {
        let bot @ Some(_) = bot else { return };
        for (_, prompt) in self.lock().entries_mut() {
            if prompt.session == session {
                prompt.bot = bot.clone();
            }
        }
    }

    #[cfg(test)]
    fn len(&self) -> usize {
        self.lock().entries.len()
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
/// `invalid_params`), as is `clarify.respond` in its four-key shape.
const CALLS: [Call; 7] = [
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
    // With a submission id, as every prompt of ours goes out (the module's doc says why).
    Call {
        method: "prompt.submit",
        params: || json!({"session_id": NO_CHAT, "text": "", "submission_id": uuid_v4()}),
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
    Call {
        method: "clarify.respond",
        params: || json!({"session_id": NO_CHAT, "execution_generation": 0, "prompt_id": NO_CHAT, "answer": ""}),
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
    /// The method Hermes saw (a `session.activate` goes up as the `session.resume` it is there).
    method: String,
    session: Option<String>,
    /// The bot the phone named, when it named one: `None` is the default bot.
    profile: Option<String>,
    /// The prompt an `approval.respond` answers, so that a refusal leaves its card open.
    prompt: Option<String>,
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

    fn entries_mut(&mut self) -> &mut VecDeque<(String, V)> {
        &mut self.entries
    }
}

/// Enough for every request a phone has in flight and then some; a handful of chats and questions per socket.
const MAX_ASKED: usize = 256;
const MAX_SESSIONS: usize = 64;
const MAX_PROMPTS: usize = 64;

/// The ids of the requests this server asks the phone in its own name: `karga-prompt-<prompt_id>`.
const PROMPT_PREFIX: &str = "karga-prompt-";
/// The ids of the respond calls this server sends Hermes for the phone's answers: `karga-answer-<n>`.
const ANSWER_PREFIX: &str = "karga-answer-";

/// Whether this socket showed the phone a prompt's card, and whether the phone answered it here.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Card {
    /// The request went to the phone, and the phone has not answered it here.
    Up,
    /// The phone answered it here; a settled event sends it no cancel.
    Answered,
}

/// A respond call this socket minted for the phone's answer, kept for its reply.
struct Minted {
    method: String,
    params: Map<String, Value>,
    /// Sent again once on `stale_generation`; a second refusal is the last word.
    retried: bool,
}

/// The wire step of one chat socket. Both pumps hold it, so it sits behind a mutex (short critical sections,
/// no await inside). What it learned lives and dies with the socket, except the chats ([`Chats`]) and the
/// prompts open on Hermes ([`Prompts`]).
pub struct Wire {
    dialect: Option<Dialect>,
    shared: Shared,
    /// The phone's request id (its JSON text) → what it asked.
    asked: Bounded<Asked>,
    /// Session id → the execution generation last seen for it: a reply, an event, or a refusal's data.
    generations: Bounded<i64>,
    /// Session id → whether Hermes last said the chat runs a turn.
    running: Bounded<bool>,
    /// Session id → the bot the phone last named the chat to be in (`None`: none, the default bot).
    sessions: Bounded<Option<String>>,
    /// The prompts whose request this socket sent to the phone, and whether the phone answered them here.
    cards: Bounded<Card>,
    /// The respond calls this socket minted (`karga-answer-<n>`), for their replies.
    minted: Bounded<Minted>,
    /// The next `karga-answer-<n>`.
    answers: u64,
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
            sessions: Bounded::new(MAX_SESSIONS),
            cards: Bounded::new(MAX_PROMPTS),
            minted: Bounded::new(MAX_PROMPTS),
            answers: 0,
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
        let id = request.get("id").cloned();
        // A request has a method; an answer to a question (a response frame) has none.
        let Some(method) = request
            .get("method")
            .and_then(Value::as_str)
            .map(str::to_owned)
        else {
            return self.answer_frame(id.as_ref(), request);
        };
        // The one answer this side rewrites (karga-dev #14): a `profiles.list` is remembered by its id.
        self.note_list(&method, id.as_ref());
        let params = request.get("params").and_then(Value::as_object);
        let session = params
            .and_then(|params| params.get("session_id"))
            .and_then(Value::as_str)
            .map(str::to_owned);
        // The bot the phone named, when it named one: absent, `null` and `""` name none, the default bot.
        let profile = params
            .and_then(|params| params.get("profile"))
            .and_then(Value::as_str)
            .filter(|named| !named.is_empty())
            .map(str::to_owned);
        // What Hermes is asked: `session.activate` is a `session.resume` there, and its answer is read as one's.
        let asked_method = if method == "session.activate" {
            "session.resume".to_owned()
        } else {
            method.clone()
        };
        if let Some(key) = id.as_ref().and_then(id_key) {
            self.asked.insert(
                &key,
                Asked {
                    method: asked_method.clone(),
                    session: session.clone(),
                    profile: profile.clone(),
                    prompt: params
                        .filter(|_| method == "approval.respond")
                        .and_then(|params| params.get("request_id"))
                        .and_then(Value::as_str)
                        .map(str::to_owned),
                },
            );
        }
        // A frame that names a chat and its bot says which bot the chat is in.
        if let Some(bot) = &profile {
            if let Some(session) = &session {
                self.note_bot(session, Some(bot.clone()));
            }
        }
        if self.dialect != Some(Dialect::Canonical) {
            // The legacy wire's contract refuses a key it does not know: the `submission_id` the phone sends
            // so that a retry is safe (BL-11) goes from a `prompt.submit`, and nothing else changes. Before
            // `gateway.ready` the frame passes as it came, as every frame does.
            if self.dialect == Some(Dialect::Legacy) && method == "prompt.submit" {
                let removed = request
                    .get_mut("params")
                    .and_then(Value::as_object_mut)
                    .is_some_and(|params| params.remove("submission_id").is_some());
                if removed {
                    return Verdict::Rewrite(frame.to_string());
                }
            }
            return Verdict::Forward;
        }
        let Some(params) = request.get_mut("params").and_then(Value::as_object_mut) else {
            return Verdict::Forward;
        };
        if method == "clarify.lock" {
            return self.lock_answer(id.as_ref(), params);
        }
        let changed = match method.as_str() {
            "prompt.submit" => Self::submission_id(params),
            "session.create" => Self::create_params(params),
            "session.resume" => Self::resume_params(params),
            "session.activate" => {
                *params = only(params, ["session_id", "profile"]);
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
                    // The app takes its card down on the reply: no cancel is owed for it.
                    if let Some(prompt_id) = str_of(&Value::Object(translated.clone()), "prompt_id")
                    {
                        self.cards.insert(prompt_id, Card::Answered);
                    }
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
        if method == "session.activate" {
            if let Some(request) = frame.as_object_mut() {
                request.insert("method".to_owned(), Value::String(asked_method));
            }
        }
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

    /// The bot a chat is in, as the phone's frame said: kept for this socket, and for every prompt of that chat.
    fn note_bot(&mut self, session: &str, bot: Option<String>) {
        self.sessions.insert(session, bot.clone());
        self.shared.prompts.learn_bot(session, bot);
    }

    /// A prompt without a submission id gets one of ours: the dashboard's relay mints one for such a frame,
    /// and takes the socket for an old client's from the first frame it repairs. One the phone sent, or an
    /// `input_id`, is left alone.
    fn submission_id(params: &mut Map<String, Value>) -> bool {
        if !params.get("submission_id").is_some_and(truthy)
            && !params.get("input_id").is_some_and(truthy)
        {
            params.insert("submission_id".to_owned(), Value::String(uuid_v4()));
            true
        } else {
            false
        }
    }

    /// `session.create` as the gateway's own client sends it, which is what the relay makes of an old client's
    /// (`_create_params`); and what is done today besides: `source` goes, since the word `karga` is no source
    /// Hermes 1.0 knows, and a `request_id` is minted when the frame brought none (an `idempotency_key` is one).
    fn create_params(params: &mut Map<String, Value>) -> bool {
        params.remove("source");
        let key = params.remove("idempotency_key").filter(truthy);
        if let Some(key) = key.filter(|_| !params.contains_key("request_id")) {
            params.insert("request_id".to_owned(), key);
        }
        params.remove("close_on_disconnect");
        params.remove("cols");
        let effort = params
            .remove("reasoning_effort")
            .filter(|effort| effort.as_str().is_some_and(|effort| !effort.is_empty()));
        if let Some(effort) = effort {
            params.entry("reasoning").or_insert(effort);
        }
        if let Some(fast @ Value::Bool(_)) = params.remove("fast") {
            params.entry("service_tier").or_insert_with(|| {
                json!(if fast == Value::Bool(true) {
                    "priority"
                } else {
                    "normal"
                })
            });
        }
        if params.remove("room_plumbing") == Some(Value::Bool(true)) {
            params.entry("follow_profile_config").or_insert(json!(true));
        }
        params
            .entry("request_id")
            .or_insert_with(|| Value::String(uuid_v4()));
        true
    }

    /// `session.resume` with `lazy`: the gateway knows no such key, and answers the transcript
    /// (`omit_messages: false`), as the relay asks for an old client.
    fn resume_params(params: &mut Map<String, Value>) -> bool {
        if params.remove("lazy").is_some() {
            params.insert("omit_messages".to_owned(), json!(false));
            true
        } else {
            false
        }
    }

    /// `approval.respond`'s parameters in the canonical shape: the four the authority takes, the bot the
    /// chat is in when that is another than the default one, and, for an allow of a batched schedule card,
    /// every row the phone was shown (`include`, Hermes 1.1.0). Hermes routes on `profile` before it looks at
    /// the keys (`gateway/session_controls.py`, `_dispatch_checked`) and strips it for this verb itself
    /// (`_PROFILE_IMPLICIT`), so its strict check still passes. A `null`, empty or non-string one names no
    /// bot, and is left out: as a leftover key it would be `invalid_params`. The chat, the generation and the
    /// bot come from the prompt when the phone's frame lacks them; a profile the phone names wins. An
    /// `include` the phone sent is not passed on: the rows are known here, by what the card showed.
    fn approval_params(&self, params: &Map<String, Value>) -> Option<Map<String, Value>> {
        let request_id = params.get("request_id").and_then(Value::as_str)?;
        let choice = params.get("choice").and_then(Value::as_str)?;
        let prompt = self.shared.prompts.get(request_id);
        let session = params
            .get("session_id")
            .and_then(Value::as_str)
            .map(str::to_owned)
            .or_else(|| prompt.as_ref().map(|prompt| prompt.session.clone()))?;
        let generation = [
            prompt.as_ref().map(|prompt| prompt.generation),
            self.generation(&session),
        ]
        .into_iter()
        .flatten()
        .find(|generation| *generation >= 0)?;
        let mut translated = json!({"session_id": session, "execution_generation": generation, "prompt_id": request_id, "choice": choice})
            .as_object()
            .cloned()?;
        let bots = self.shared.roster.get();
        let bot = params
            .get("profile")
            .and_then(Value::as_str)
            .filter(|bot| !bot.is_empty())
            .map(str::to_owned)
            .or_else(|| {
                prompt
                    .as_ref()
                    .and_then(|prompt| prompt.bot.clone())
                    .filter(|bot| *bot != bots.default_bot())
            });
        if let Some(bot) = bot {
            translated.insert("profile".to_owned(), Value::String(bot));
        }
        if let Some(include) = prompt
            .as_ref()
            .and_then(|prompt| include_of(prompt, choice))
        {
            translated.insert("include".to_owned(), json!(include));
        }
        Some(translated)
    }

    /// A response frame from the phone: the answer to a request this server asked in its own name, or nothing
    /// of this step's.
    fn answer_frame(&mut self, id: Option<&Value>, response: &Map<String, Value>) -> Verdict {
        if self.dialect != Some(Dialect::Canonical) {
            return Verdict::Forward;
        }
        let Some(prompt_id) = id
            .and_then(Value::as_str)
            .and_then(|id| id.strip_prefix(PROMPT_PREFIX))
        else {
            return Verdict::Forward;
        };
        // A decline (an error), or nothing readable: nothing is sent, and the prompt stays open for others.
        let Some(result) = response
            .get("result")
            .and_then(Value::as_object)
            .filter(|_| !response.contains_key("error"))
        else {
            return Verdict::Drop;
        };
        // The closing response to an answer that went up as a `clarify.lock` first.
        if self.cards.get(prompt_id) == Some(&Card::Answered) {
            return Verdict::Drop;
        }
        let Some(prompt) = self.shared.prompts.get(prompt_id) else {
            return unknown("a response frame");
        };
        let answer = match prompt.kind {
            Kind::Approval => json!({
                "choice": result
                    .get("choice")
                    .and_then(Value::as_str)
                    .filter(|choice| !choice.is_empty())
                    .unwrap_or("deny"),
            }),
            // A null, a missing key or no `answers` at all is the empty answer: a skip.
            Kind::Clarify => {
                json!({"answer": text_of(result.get("answers").and_then(|answers| answers.get(prompt_id)))})
            }
        };
        self.respond(prompt_id, &prompt, answer)
            .map_or(Verdict::Drop, Verdict::Rewrite)
    }

    /// `clarify.lock` on one of our prompts: the same answer goes up as for a response frame, and the phone
    /// gets the gateway's own answer to a lock (`{"status": "ok", "remaining": []}`) for its id, or
    /// `expired` when the prompt is gone or was answered here already.
    fn lock_answer(&mut self, id: Option<&Value>, params: &Map<String, Value>) -> Verdict {
        let Some(prompt_id) = params
            .get("request_id")
            .and_then(Value::as_str)
            .and_then(|request| request.strip_prefix(PROMPT_PREFIX))
        else {
            return Verdict::Forward;
        };
        let expired = || Verdict::Answer(answer(id.cloned(), json!({"status": "expired"})));
        let Some(prompt) = self.shared.prompts.get(prompt_id) else {
            return expired();
        };
        if self.cards.get(prompt_id) == Some(&Card::Answered) {
            return expired();
        }
        let Some(upstream) = self.respond(
            prompt_id,
            &prompt,
            json!({"answer": text_of(params.get("answer"))}),
        ) else {
            return Verdict::Drop;
        };
        Verdict::Both {
            upstream,
            answer: answer(id.cloned(), json!({"status": "ok", "remaining": []})),
        }
    }

    /// The gateway's respond call for the phone's answer to `prompt`: the chat, the generation the prompt was
    /// asked at (when this side knows it), the answer, the bot when the chat is in one other than the
    /// default, and the rows an allow of a batched schedule card keeps. Minted in this socket's name, so the
    /// reply is known to be ours (`minted_reply`); the card counts as answered here.
    fn respond(&mut self, prompt_id: &str, prompt: &OpenPrompt, answer: Value) -> Option<String> {
        let generation = [Some(prompt.generation), self.generation(&prompt.session)]
            .into_iter()
            .flatten()
            .find(|generation| *generation >= 0)?;
        let mut params = json!({"session_id": prompt.session, "execution_generation": generation, "prompt_id": prompt_id})
            .as_object()?
            .clone();
        params.extend(answer.as_object()?.clone());
        if let Some(include) = answer
            .get("choice")
            .and_then(Value::as_str)
            .and_then(|choice| include_of(prompt, choice))
        {
            params.insert("include".to_owned(), json!(include));
        }
        let bots = self.shared.roster.get();
        if let Some(bot) = prompt
            .bot
            .as_deref()
            .filter(|bot| *bot != bots.default_bot())
        {
            params.insert("profile".to_owned(), Value::String(bot.to_owned()));
        }
        self.answers += 1;
        let id = format!("{ANSWER_PREFIX}{}", self.answers);
        let method = format!("{}.respond", prompt.kind.word());
        let frame =
            json!({"jsonrpc": "2.0", "id": id, "method": method, "params": params}).to_string();
        self.minted.insert(
            &id,
            Minted {
                method,
                params,
                retried: false,
            },
        );
        self.cards.insert(prompt_id, Card::Answered);
        Some(frame)
    }

    /// The reply to a respond call this socket minted: never the phone's. On `stale_generation` whose data
    /// carries the generation, the call is sent once more with it; any other refusal, or a second one, is
    /// logged by method and reason, and nothing more is sent for that answer.
    fn minted_reply(&mut self, id: &str, frame: &Value) -> FromHermes {
        let Some(mut minted) = self.minted.take(id) else {
            return FromHermes::Dropped;
        };
        let generation = frame
            .pointer("/error/data/execution_generation")
            .and_then(Value::as_i64);
        match Outcome::of(frame) {
            Outcome::Taken(result) => {
                tracing::debug!(
                    method = %minted.method,
                    status = str_of(&result, "status").unwrap_or_default(),
                    "an answer to a prompt was taken"
                );
                FromHermes::Dropped
            }
            Outcome::Refused(_, reason)
                if reason == "stale_generation" && !minted.retried && generation.is_some() =>
            {
                let generation = generation.unwrap_or_default();
                minted
                    .params
                    .insert("execution_generation".to_owned(), json!(generation));
                minted.retried = true;
                // The prompt is asked at that generation, for every answer from now on.
                if let Some(prompt_id) = minted.params.get("prompt_id").and_then(Value::as_str) {
                    let prompt_id = prompt_id.to_owned();
                    if let Some(mut prompt) = self.shared.prompts.get(&prompt_id) {
                        prompt.generation = generation;
                        self.shared.prompts.open(&prompt_id, prompt);
                    }
                }
                self.answers += 1;
                let id = format!("{ANSWER_PREFIX}{}", self.answers);
                let back = json!({"jsonrpc": "2.0", "id": id, "method": minted.method, "params": minted.params}).to_string();
                self.minted.insert(&id, minted);
                tracing::debug!("an answer to a prompt was asked at a stale generation; sent again with Hermes'");
                FromHermes::ToHermes(back)
            }
            Outcome::Refused(_, reason) => {
                // Not answered after all: its settling is the phone's to hear, and a resume lists it again.
                if let Some(prompt_id) = minted.params.get("prompt_id").and_then(Value::as_str) {
                    self.cards.insert(prompt_id, Card::Up);
                }
                tracing::warn!(
                    method = %minted.method,
                    reason = %reason,
                    "an answer to a prompt was refused; nothing more was sent for it"
                );
                FromHermes::Dropped
            }
        }
    }

    fn generation(&self, session: &str) -> Option<i64> {
        self.generations.get(session).copied()
    }

    /// A text frame from Hermes: what goes to the phone, after reading it for context. A frame
    /// with nothing to learn or translate comes back as the same string, unread beyond a key's name: this
    /// direction carries a reply's deltas.
    pub fn on_hermes_frame(&mut self, text: String) -> FromHermes {
        // Karga's own, on either wire and before anything is read for context (karga-dev #14): the answer to a
        // `profiles.list` this socket asked, with this server's bots only.
        if let Some(narrowed) = self.lists.narrow(&text, &self.shared.roster.get()) {
            return FromHermes::ToPhone(narrowed);
        }
        // Before `gateway.ready` is seen nothing is translated; until then, only look for it.
        if self.dialect.is_none() {
            if !text.contains("\"gateway.ready\"") {
                return FromHermes::ToPhone(text);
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
            return FromHermes::ToPhone(text);
        }
        if self.dialect == Some(Dialect::Legacy) {
            return FromHermes::ToPhone(text);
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
            return FromHermes::ToPhone(text);
        }
        let Some(mut frame) = parse(&text) else {
            return FromHermes::ToPhone(text);
        };
        let id = frame.get("id").cloned();
        // The reply to a respond call this socket minted is never the phone's.
        if let Some(id) = id
            .as_ref()
            .and_then(Value::as_str)
            .filter(|id| id.starts_with(ANSWER_PREFIX))
        {
            let id = id.to_owned();
            return self.minted_reply(&id, &frame);
        }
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
        for question in questions_in(&frame, &session) {
            let generation = question
                .generation
                .or_else(|| self.generation(&question.session))
                .unwrap_or(-1);
            let bot = self.sessions.get(&question.session).cloned().flatten();
            self.shared.prompts.open(
                &question.id,
                OpenPrompt {
                    session: question.session,
                    generation,
                    kind: question.kind,
                    bot,
                    jobs: question.jobs,
                },
            );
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
        self.learn_bots(&frame, asked.as_ref());
        // An approval Hermes did not take: the app asks again, so the card is open here too.
        if let (Some(prompt_id), true) = (
            asked.as_ref().and_then(|asked| asked.prompt.as_deref()),
            frame.get("error").is_some_and(Value::is_object),
        ) {
            self.cards.insert(prompt_id, Card::Up);
        }

        // ── translation ──
        // A prompt Hermes asks becomes the phone's request, and its settling a cancel or nothing.
        if let Some(out) = self.prompt_event(&frame) {
            return out;
        }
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
            changed |= Self::from_admissions(asked.as_ref(), result);
            changed |= self.list_prompts(asked.as_ref(), result);
            changed |= say_karga(result, &self.shared.chats);
            if let Some(Value::Array(rows)) = result.get_mut("sessions") {
                for row in rows.iter_mut().filter_map(Value::as_object_mut) {
                    changed |= say_karga(row, &self.shared.chats);
                }
            }
        }
        if changed {
            FromHermes::ToPhone(frame.to_string())
        } else {
            FromHermes::ToPhone(text)
        }
    }

    /// A prompt's event. `approval.request` / `clarify.request` (recorded above, with its generation and
    /// bot): the phone gets the request it knows, and the card is up on this socket. `*.settled`: the prompt
    /// leaves the ledger, and a card this socket put up and the phone has not answered is taken down with
    /// `request.cancel`; otherwise nothing reaches the phone. None when the frame is neither, or names no
    /// prompt this side can act on.
    fn prompt_event(&mut self, frame: &Value) -> Option<FromHermes> {
        if frame.get("method").and_then(Value::as_str) != Some("event") {
            return None;
        }
        let params = frame.get("params").filter(|params| params.is_object())?;
        let payload = params.get("payload").filter(|payload| payload.is_object());
        match str_of(params, "type")? {
            "approval.request" | "clarify.request" => {
                let kind = if str_of(params, "type") == Some("clarify.request") {
                    Kind::Clarify
                } else {
                    Kind::Approval
                };
                let payload = payload?;
                let prompt_id = str_of(payload, "prompt_id").filter(|id| !id.is_empty())?;
                // Without its chat nothing could answer it: the event goes as it came.
                let session = str_of(params, "session_id")?;
                self.cards.insert(prompt_id, Card::Up);
                Some(FromHermes::ToPhone(
                    prompt_request(kind, session, prompt_id, payload).to_string(),
                ))
            }
            settled @ ("approval.settled" | "clarify.settled") => {
                let prompt_id = str_of(payload?, "prompt_id")?;
                self.shared.prompts.settle(prompt_id);
                match self.cards.take(prompt_id) {
                    Some(Card::Up) => {
                        let kind = match settled {
                            "clarify.settled" => Kind::Clarify,
                            _ => Kind::Approval,
                        };
                        Some(FromHermes::ToPhone(cancel(
                            str_of(params, "session_id"),
                            prompt_id,
                            kind,
                        )))
                    }
                    _ => Some(FromHermes::Dropped),
                }
            }
            _ => None,
        }
    }

    /// The bot a chat is in, from the answer to the call that opened or resumed it on this socket: the bot
    /// the phone named on that call (none: the default bot), for each id the answer names the chat by.
    fn learn_bots(&mut self, frame: &Value, asked: Option<&Asked>) {
        let Some(result) = frame.get("result").filter(|result| result.is_object()) else {
            return;
        };
        let Some(asked) = asked
            .filter(|asked| matches!(asked.method.as_str(), "session.create" | "session.resume"))
        else {
            return;
        };
        for key in ["session_id", "stored_session_id"] {
            if let Some(chat) = str_of(result, key) {
                let chat = chat.to_owned();
                self.note_bot(&chat, asked.profile.clone());
            }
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
    /// says why). Hermes' own word is kept beside as `admission`, on every answer: the phone sends a
    /// `prompt.submit` again under its `submission_id` when the first answer was lost (BL-11), and Hermes
    /// answers with the same admission, by then `started`, `queued`, `terminal` or `unknown` (`AdmissionStatus`).
    /// That reads as the first answer did: `started` is `streaming`, and `queued` by what the chat last said.
    /// A word the apps cannot decode — `terminal`, `unknown`, any other — reads as `queued`, so the send is
    /// read at all; the word beside, and `outcome`, say what became of it. A chat whose state Hermes has not
    /// said of here is left as it came, and an answer with no status is not touched.
    fn starts_next(&self, asked: Option<&Asked>, result: &mut Map<String, Value>) -> bool {
        let Some(asked) = asked.filter(|asked| asked.method == "prompt.submit") else {
            return false;
        };
        let Some(said) = result
            .get("status")
            .and_then(Value::as_str)
            .map(str::to_owned)
        else {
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
        let status = match said.as_str() {
            // A word the apps cannot read: the claim began before the answer went out.
            "started" => "streaming",
            "queued" if idle() => "streaming",
            "streaming" | "queued" | "steered" | "redirected" => said.as_str(),
            _ => "queued",
        };
        result.insert("admission".to_owned(), json!(said));
        result.insert("status".to_owned(), json!(status));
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

    /// What a resume's answer says of the running turn and the queue, in the words the apps were cut from.
    /// Hermes 1.0 sends neither `inflight` nor `queued`: it lists the chat's admissions in `pending`, each
    /// `started` or `queued` with its text, so a chat opened mid-turn came to the phone as one that runs
    /// nothing. While the chat runs, the first `started` admission that is not on its way into the running
    /// turn (`steering`) is the running turn: its text as the prompt, no reply yet, streaming; a turn Hermes
    /// started by itself (`automation`) is marked as a machine notice, as the app reads its own, and one whose
    /// text is for the model alone (`display_kind: "hidden"`) is that with no text. The first `queued`
    /// admission that is neither is the queue, whether or not a turn runs. An answer that already carries an
    /// `inflight` is left as it came, `queued` with it; nothing is guessed for a chat that runs with no such
    /// admission, and nothing of a text is logged.
    fn from_admissions(asked: Option<&Asked>, result: &mut Map<String, Value>) -> bool {
        // A `session.activate`'s answer too: it goes up as the resume it is there.
        if !asked.is_some_and(|asked| asked.method == "session.resume") {
            return false;
        }
        if !result.get("inflight").is_none_or(Value::is_null) {
            return false;
        }
        let Some(pending) = result.get("pending").and_then(Value::as_array) else {
            return false;
        };
        let admissions = || pending.iter().filter(|admission| admission.is_object());
        let says = |admission: &Value, key: &str, word: &str| {
            admission.get(key).and_then(Value::as_str) == Some(word)
        };
        let is = |admission: &Value, key: &str| {
            admission.get(key).and_then(Value::as_bool) == Some(true)
        };
        let hidden = |admission: &Value| says(admission, "display_kind", "hidden");
        let text = |admission: &Value| str_of(admission, "text").unwrap_or_default().to_owned();
        let running = if result.get("running").and_then(Value::as_bool) == Some(true) {
            admissions()
                .find(|admission| {
                    says(admission, "status", "started") && !is(admission, "steering")
                })
                .map(|admission| {
                    let shown = !hidden(admission);
                    (
                        if shown {
                            text(admission)
                        } else {
                            String::new()
                        },
                        !shown || is(admission, "automation"),
                    )
                })
        } else {
            None
        };
        let waiting = admissions()
            .find(|admission| {
                says(admission, "status", "queued")
                    && !hidden(admission)
                    && !is(admission, "automation")
            })
            .map(text);
        let mut changed = false;
        if let Some((user, notice)) = running {
            let mut inflight = json!({"user": user, "assistant": "", "streaming": true});
            if notice {
                inflight["display_kind"] = json!("internal_notification");
            }
            result.insert("inflight".to_owned(), inflight);
            changed = true;
        }
        if result.get("queued").is_none_or(Value::is_null) {
            if let Some(user) = waiting {
                result.insert("queued".to_owned(), json!({"user": user}));
                changed = true;
            }
        }
        changed
    }

    /// What an answer lists as waiting on Hermes, in the field the phone reads its cards from
    /// (`open_requests`, karga #22): the `prompts` of a resume's answer (a `session.activate`'s too), and
    /// the prompts a `session.events.since` replay opens and no later event of its list settles. Hermes
    /// 1.0 fills `open_requests` with its own `srq-` requests alone, so a question that waited when a chat
    /// was opened, or a socket came back, was on no card. Each is appended after those, as the request a
    /// live prompt gets ([`prompt_request`]), under the id the phone knows. The phone keys a card by id, so
    /// one asked on this socket already is listed again; one this phone answered here a moment before is
    /// not, the resume having been on its way ([`Card`]). Each is recorded in the ledger, with the chat,
    /// the generation and the bot, and counts as asked here, so that its settling reaches the phone and its
    /// answer is taken; a prompt the replay settles leaves the ledger and this socket's marks. The replay's
    /// `events` are not changed.
    fn list_prompts(&mut self, asked: Option<&Asked>, result: &mut Map<String, Value>) -> bool {
        let Some(asked) = asked else {
            return false;
        };
        // What waits: (kind, id, chat, payload, generation).
        let mut waiting: Vec<(Kind, String, String, Value, Option<i64>)> = Vec::new();
        match asked.method.as_str() {
            "session.resume" => {
                let Some(chat) = result.get("session_id").and_then(Value::as_str) else {
                    return false;
                };
                for entry in result
                    .get("prompts")
                    .and_then(Value::as_array)
                    .into_iter()
                    .flatten()
                {
                    let kind = match entry.get("kind").and_then(Value::as_str) {
                        Some("approval") => Kind::Approval,
                        Some("clarify") => Kind::Clarify,
                        _ => continue,
                    };
                    let Some(id) = str_of(entry, "prompt_id").filter(|id| !id.is_empty()) else {
                        continue;
                    };
                    waiting.push((
                        kind,
                        id.to_owned(),
                        chat.to_owned(),
                        entry.clone(),
                        entry.get("execution_generation").and_then(Value::as_i64),
                    ));
                }
            }
            "session.events.since" => {
                for event in result
                    .get("events")
                    .and_then(Value::as_array)
                    .into_iter()
                    .flatten()
                {
                    let Some(payload) = event.get("payload").filter(|payload| payload.is_object())
                    else {
                        continue;
                    };
                    let Some(id) = str_of(payload, "prompt_id").filter(|id| !id.is_empty()) else {
                        continue;
                    };
                    match str_of(event, "type") {
                        Some(kind @ ("approval.request" | "clarify.request")) => {
                            // Without its chat nothing could answer it.
                            let Some(chat) = str_of(event, "session_id") else {
                                continue;
                            };
                            let kind = if kind == "clarify.request" {
                                Kind::Clarify
                            } else {
                                Kind::Approval
                            };
                            let generation = [
                                event.get("execution_generation"),
                                payload.get("execution_generation"),
                            ]
                            .into_iter()
                            .flatten()
                            .find_map(Value::as_i64);
                            waiting.push((
                                kind,
                                id.to_owned(),
                                chat.to_owned(),
                                payload.clone(),
                                generation,
                            ));
                        }
                        Some("approval.settled" | "clarify.settled") => {
                            // Settled in the replay: it leaves the ledger and this socket's marks, and is
                            // listed no more, wherever the list opened it.
                            waiting.retain(|(_, open, ..)| open != id);
                            self.shared.prompts.settle(id);
                            self.cards.take(id);
                        }
                        _ => {}
                    }
                }
            }
            _ => return false,
        }
        let mut changed = false;
        for (kind, id, chat, payload, generation) in waiting {
            // Answered from this phone a moment ago, and still listed: not again. An answer Hermes
            // refused for good put the card back up, and then it is listed (`minted_reply`).
            if self.cards.get(&id) == Some(&Card::Answered) {
                continue;
            }
            let request = prompt_request(kind, &chat, &id, &payload);
            let listed = json!({
                "id": request["id"],
                "method": request["method"],
                "params": request["params"],
            });
            if result.get("open_requests").is_none_or(Value::is_null) {
                result.insert("open_requests".to_owned(), json!([]));
            }
            let Some(Value::Array(open)) = result.get_mut("open_requests") else {
                break;
            };
            open.push(listed);
            let generation = generation.or_else(|| self.generation(&chat)).unwrap_or(-1);
            let bot = self.sessions.get(&chat).cloned().flatten();
            self.shared.prompts.open(
                &id,
                OpenPrompt {
                    session: chat,
                    generation,
                    kind,
                    bot,
                    jobs: jobs_in(&payload).iter().map(|job| job.index).collect(),
                },
            );
            self.cards.insert(&id, Card::Up);
            changed = true;
        }
        changed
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

/// One question a frame carries: its id, its chat, the generation it was asked at when the frame says,
/// which call answers it, and the rows of a batched schedule card it lists (`jobs_in`).
struct Question {
    id: String,
    session: String,
    generation: Option<i64>,
    kind: Kind,
    jobs: Vec<i64>,
}

/// The questions a frame carries: the backend's own request (a string id, `approval` or `clarify`), the event
/// it is relayed as on the canonical wire, or the open ones in a snapshot (`open_requests`, `prompts`).
fn questions_in(frame: &Value, session: &Option<String>) -> Vec<Question> {
    fn note(
        value: &Value,
        session: &Option<String>,
        generation: Option<i64>,
        kind: Kind,
        out: &mut Vec<Question>,
    ) {
        let Some(id) = ["request_id", "prompt_id"]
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
        let kind = ["kind", "method"]
            .iter()
            .find_map(|key| str_of(value, key))
            .map_or(kind, |said| match said {
                "clarify" => Kind::Clarify,
                "approval" => Kind::Approval,
                _ => kind,
            });
        out.push(Question {
            id: id.to_owned(),
            session,
            generation: generation
                .or_else(|| value.get("execution_generation").and_then(Value::as_i64)),
            kind,
            jobs: jobs_in(value).iter().map(|job| job.index).collect(),
        });
    }
    let mut out = Vec::new();
    // The backend's own request, answered by id.
    let kind = match (
        frame.get("method").and_then(Value::as_str),
        frame.get("id").is_some_and(Value::is_string),
    ) {
        (Some("approval"), true) => Some(Kind::Approval),
        (Some("clarify"), true) => Some(Kind::Clarify),
        _ => None,
    };
    if let Some(kind) = kind {
        note(
            frame.get("params").unwrap_or(frame),
            session,
            None,
            kind,
            &mut out,
        );
    }
    let said = frame.pointer("/params/type").and_then(Value::as_str);
    match said {
        Some("approval.request" | "clarify.request") => {
            // The generation the prompt was asked at: on the payload, else on the event.
            let generation = frame
                .pointer("/params/execution_generation")
                .and_then(Value::as_i64);
            let kind = if said == Some("clarify.request") {
                Kind::Clarify
            } else {
                Kind::Approval
            };
            note(
                frame.pointer("/params/payload").unwrap_or(frame),
                session,
                generation,
                kind,
                &mut out,
            );
        }
        _ => {}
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
                // A snapshot's entries say which they are (`method`, `kind`); an approval when they do not.
                note(question, &snapshot_session, None, Kind::Approval, &mut out);
            }
        }
    }
    out
}

/// The request the phone knows for a prompt Hermes asked through an event: the shape the dashboard's relay
/// makes for an old client (`OldPromptWire._request`), under an id of ours. One function: a resume's `prompts`
/// list asks the same way (BL-03). A null on a field is as good as absent, for the phone's models read
/// none; and an approval's `timeout_s` is what Hermes says is left of it (`remaining_s`, rounded down: a
/// snapshot's entry carries it for a prompt with a deadline) where it says, else the timeout it was asked
/// with.
///
/// A batched schedule card (`jobs`, Hermes 1.1.0) is shown whole: its description ends in one line per row,
/// `1. <name>: <summary>`, after an empty line, unless the description has every row's summary already, as Hermes'
/// own turn-end card does (`tools/cronjob_turn_proposals.py`, `_ask`). The rows and `why` stay here; the
/// rows the phone was shown are the ones an allow may name ([`include_of`]).
fn prompt_request(kind: Kind, session: &str, prompt_id: &str, payload: &Value) -> Value {
    let params = match kind {
        Kind::Approval => {
            let mut params = json!({"session_id": session, "request_id": prompt_id})
                .as_object()
                .expect("an object")
                .clone();
            let said = |key: &str| payload.get(key).filter(|value| !value.is_null());
            for key in ["command", "description", "choices", "edit"] {
                if let Some(value) = said(key) {
                    params.insert(key.to_owned(), value.clone());
                }
            }
            let jobs = jobs_in(payload);
            let text = params
                .get("description")
                .and_then(Value::as_str)
                .unwrap_or_default();
            // by the whole summary: a short name can stand in any text, and a job not shown must not be allowed
            let shown = |job: &Job| !job.summary.is_empty() && text.contains(job.summary);
            if !jobs.is_empty() && !jobs.iter().all(shown) {
                let lines: Vec<String> = jobs
                    .iter()
                    .map(|job| match job.summary.is_empty() {
                        true => format!("{}. {}", job.index, job.name),
                        false => format!("{}. {}: {}", job.index, job.name, job.summary),
                    })
                    .collect();
                let description = match text.trim_end() {
                    "" => lines.join("\n"),
                    said => format!("{said}\n\n{}", lines.join("\n")),
                };
                params.insert("description".to_owned(), Value::String(description));
            }
            if let Some(left) = payload.get("remaining_s").and_then(Value::as_f64) {
                params.insert("timeout_s".to_owned(), json!(left.floor() as i64));
            } else if let Some(timeout) = said("timeout_s") {
                params.insert("timeout_s".to_owned(), timeout.clone());
            }
            params
        }
        Kind::Clarify => json!({
            "session_id": session,
            "questions": [{
                "qid": prompt_id,
                "question": payload.get("question").and_then(Value::as_str).unwrap_or_default(),
                "choices": payload.get("choices").filter(|choices| truthy(choices)),
                "multi_select": payload.get("multi_select").is_some_and(truthy),
            }],
        })
        .as_object()
        .expect("an object")
        .clone(),
    };
    json!({
        "jsonrpc": "2.0",
        "id": format!("{PROMPT_PREFIX}{prompt_id}"),
        "method": kind.word(),
        "params": params,
    })
}

/// The withdrawal of one of our requests, as the gateway withdraws its own: `request.cancel` with the id the
/// phone knows, the method it was asked by, and the event's chat.
fn cancel(session: Option<&str>, prompt_id: &str, kind: Kind) -> String {
    json!({
        "jsonrpc": "2.0",
        "method": "event",
        "params": {
            "type": "request.cancel",
            "session_id": session,
            "payload": {"id": format!("{PROMPT_PREFIX}{prompt_id}"), "method": kind.word(), "reason": "resolved"},
        },
    })
    .to_string()
}

/// The parameters with only these keys kept.
fn only(params: &Map<String, Value>, keys: [&str; 2]) -> Map<String, Value> {
    params
        .iter()
        .filter(|(key, _)| keys.contains(&key.as_str()))
        .map(|(key, value)| (key.clone(), value.clone()))
        .collect()
}

/// Whether a JSON value counts as set, as Python reads it (`""`, `null`, `0`, `false`, `[]` and `{}` do not).
fn truthy(value: &Value) -> bool {
    match value {
        Value::Null => false,
        Value::Bool(set) => *set,
        Value::Number(number) => number.as_f64().is_some_and(|number| number != 0.0),
        Value::String(text) => !text.is_empty(),
        Value::Array(items) => !items.is_empty(),
        Value::Object(map) => !map.is_empty(),
    }
}

/// A clarify answer as the gateway takes it: a skip (null) is the empty answer; anything not a string is sent
/// as its JSON.
fn text_of(value: Option<&Value>) -> String {
    match value {
        None | Some(Value::Null) => String::new(),
        Some(Value::String(text)) => text.clone(),
        Some(other) => other.to_string(),
    }
}

/// One row of a batched schedule card (`jobs`, Hermes 1.1.0) as the phone can be shown it.
struct Job<'a> {
    /// 1-based, as Hermes numbers them and as `include` names them.
    index: i64,
    name: &'a str,
    summary: &'a str,
}

/// The rows of a card's `jobs` that can be shown: an integer index and a name that is not empty. A summary
/// that is absent, null or not a string is empty. A row without them is no row the phone could see, and is
/// left out everywhere: not listed, and not named in an allow.
fn jobs_in(payload: &Value) -> Vec<Job<'_>> {
    payload
        .get("jobs")
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter_map(|job| {
            let name = job.get("name")?.as_str()?;
            if name.is_empty() {
                return None;
            }
            Some(Job {
                index: job.get("index")?.as_i64()?,
                name,
                summary: job
                    .get("summary")
                    .and_then(Value::as_str)
                    .unwrap_or_default(),
            })
        })
        .collect()
}

/// The rows an allow of a batched schedule card keeps, for `include` (Hermes 1.1.0 refuses an allow without
/// it, and an `include` on any other card): every row the phone was shown, by index. A deny takes none, and
/// so does a card with no row to show: then Hermes refuses the allow, as it did before.
fn include_of<'a>(prompt: &'a OpenPrompt, choice: &str) -> Option<&'a [i64]> {
    (prompt.kind == Kind::Approval && choice != "deny" && !prompt.jobs.is_empty())
        .then_some(prompt.jobs.as_slice())
}

/// An answer from the phone to a question this server no longer knows (settled, or never seen here): nothing
/// is sent. Said once, by the kind of frame alone: never the question, the answer, or the chat.
fn unknown(frame: &str) -> Verdict {
    tracing::warn!(
        frame,
        "an answer from the phone named a question that is not open here; nothing was sent"
    );
    Verdict::Drop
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

    /// The frame the phone gets for one from Hermes; a frame that is dropped or answered back to Hermes
    /// is not what these tests look for.
    fn to_phone(wire: &mut Wire, text: String) -> String {
        match wire.on_hermes_frame(text) {
            FromHermes::ToPhone(text) => text,
            other => panic!("expected a frame for the phone, got {other:?}"),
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
        assert_eq!(to_phone(&mut wire, READY_LEGACY.to_owned()), READY_LEGACY);
        assert_eq!(wire.dialect(), Some(Dialect::Legacy));
        assert_eq!(wire.on_phone_frame(create), Verdict::Forward);
        let stop = json!({"jsonrpc":"2.0","id":3,"method":"session.interrupt","params":{"session_id":CHAT}});
        assert_eq!(wire.on_phone_frame(stop.to_string()), Verdict::Forward);
        // And upstream frames are not read at all: the same string comes back.
        let list =
            json!({"jsonrpc":"2.0","id":4,"result":{"sessions":[{"id":CHAT,"source":"local"}]}});
        assert_eq!(to_phone(&mut wire, list.to_string()), list.to_string());
    }

    #[test]
    fn the_wire_is_read_from_gateway_ready() {
        let mut wire = Wire::new(Shared::in_memory());
        // An event that merely mentions the name is not it.
        let other = event("session.info", json!({"update_command": "gateway.ready"}));
        wire.on_hermes_frame(other);
        assert_eq!(wire.dialect(), None);
        assert_eq!(
            to_phone(&mut wire, READY_CANONICAL.to_owned()),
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
        let out: Value = serde_json::from_str(&to_phone(&mut wire, reply.to_string())).unwrap();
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
        assert_eq!(to_phone(&mut wire, reply.clone()), reply);
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":2,"method":"session.list","params":{"include_hidden":true}}).to_string(),
        );
        let other = json!({"jsonrpc":"2.0","id":2,"result":{"sessions":[{"id":CHAT,"title":null}],"info":{"title":null}}}).to_string();
        assert_eq!(to_phone(&mut wire, other.clone()), other);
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
        let admitted = json!({"jsonrpc":"2.0","id":8,"result":{"admission_id":"a1","status":"queued","outcome":null,"execution_generation":null,"sequence":3}}).to_string();
        let out: Value = serde_json::from_str(&to_phone(&mut wire, admitted)).unwrap();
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
        // What the phone gets for it: the word stays, with Hermes' own beside it (BL-11), and nothing else
        // changes.
        let waits = |id: i64| json!({"jsonrpc":"2.0","id":id,"result":{"status":"queued","sequence":1,"admission":"queued"}});
        // A chat Hermes last said was running: the prompt waits, as on the wire the apps speak.
        wire.on_hermes_frame(
            json!({"jsonrpc":"2.0","id":1,"result":{"session_id":CHAT,"running":true}}).to_string(),
        );
        submit(&mut wire, 2, CHAT);
        let out: Value = serde_json::from_str(&to_phone(&mut wire, queued(2))).unwrap();
        assert_eq!(out, waits(2));
        // A chat nothing was heard of: not guessed.
        submit(&mut wire, 3, STORED);
        let out: Value = serde_json::from_str(&to_phone(&mut wire, queued(3))).unwrap();
        assert_eq!(out, waits(3));
        // The turn ends, and Hermes says so of the chat: the next prompt starts the next turn.
        to_phone(
            &mut wire,
            event(
                "session.info",
                json!({"stored_session_id": CHAT, "running": false}),
            ),
        );
        submit(&mut wire, 4, CHAT);
        let out: Value = serde_json::from_str(&to_phone(&mut wire, queued(4))).unwrap();
        assert_eq!(out["result"]["status"], "streaming");
        // A verdict about another chat is not this chat's; a `session.info` without one says nothing.
        to_phone(
            &mut wire,
            event(
                "session.info",
                json!({"stored_session_id": STORED, "running": true}),
            ),
        );
        wire.on_hermes_frame(event("session.info", json!({"stored_session_id": CHAT})));
        submit(&mut wire, 5, CHAT);
        let out: Value = serde_json::from_str(&to_phone(&mut wire, queued(5))).unwrap();
        assert_eq!(out["result"]["status"], "streaming");
        // A claim that began before its answer went out: a word the apps cannot read.
        submit(&mut wire, 6, STORED);
        let started = json!({"jsonrpc":"2.0","id":6,"result":{"status":"started"}}).to_string();
        let out: Value = serde_json::from_str(&to_phone(&mut wire, started)).unwrap();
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
            to_phone(&mut wire, created.to_string()),
            created.to_string(),
            "the answer itself is not touched"
        );
        assert!(shared.chats.contains(CHAT) && shared.chats.contains(STORED));
        // Persisted beside the config file, readable by the next start.
        let again = Chats::load(dir.path());
        assert!(again.contains(CHAT));
        // And where the app reads the word, it is Karga's again.
        let list = json!({"jsonrpc":"2.0","id":8,"result":{"scope":"live","sessions":[{"id":CHAT,"source":"local","title":"t"},{"id":"local-other","source":"cli"}]}});
        let out: Value = serde_json::from_str(&to_phone(&mut wire, list.to_string())).unwrap();
        assert_eq!(out["result"]["sessions"][0]["source"], "karga");
        assert_eq!(out["result"]["sessions"][1]["source"], "cli");
        let resumed = json!({"jsonrpc":"2.0","id":9,"result":{"session_id":CHAT,"source":"local","execution_generation":2}});
        let out: Value = serde_json::from_str(&to_phone(&mut wire, resumed.to_string())).unwrap();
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
            to_phone(
                &mut wire,
                event("session.control.update", json!({"execution_generation": 9}))
            ),
            event("session.control.update", json!({"execution_generation": 9}))
        );
        assert_eq!(
            to_phone(
                &mut wire,
                event("session.control.update", json!({"execution_generation": 8}))
            ),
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
            to_phone(&mut wire, refusal.to_string()),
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
            to_phone(&mut wire, question.to_string()),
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
        let out: Value = serde_json::from_str(&to_phone(&mut wire, reply.to_string())).unwrap();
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
        let out: Value = serde_json::from_str(&to_phone(&mut wire, reply.to_string())).unwrap();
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
        // Without a profile: the four keys, as before the phone ever named the chat's bot.
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"session_id":CHAT,"request_id":"srq-000000000000000000000000","choice":"once"}}).to_string()));
        assert_eq!(out["params"], four);
        // A null, an empty or a non-string one names no bot: Hermes would refuse the leftover key it did not strip.
        for naming in [Value::Null, json!(""), json!(3)] {
            let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":10,"method":"approval.respond","params":{"session_id":CHAT,"request_id":"srq-000000000000000000000000","choice":"once","profile":naming}}).to_string()));
            assert_eq!(out["params"], four, "profile: {naming}");
        }
        // With `profile: "ops"`: kept, next to the four keys and nothing else (the app's `all` is still dropped).
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":11,"method":"approval.respond","params":{"session_id":CHAT,"request_id":"srq-000000000000000000000000","choice":"once","profile":"ops","all":true}}).to_string()));
        assert_eq!(
            out["params"],
            json!({"session_id": CHAT, "execution_generation": 7, "prompt_id": "srq-000000000000000000000000", "choice": "once", "profile": "ops"})
        );
        // And from then on the chat is the phone's word: an answer that names no bot names the one it named.
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":12,"method":"approval.respond","params":{"session_id":CHAT,"request_id":"srq-000000000000000000000000","choice":"deny"}}).to_string()));
        assert_eq!(out["params"]["profile"], "ops");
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
            to_phone(&mut wire, options.to_string()),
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
        let narrowed = to_phone(&mut wire, answer(9));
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
            to_phone(&mut wire, unasked.to_string()),
            unasked.to_string()
        );
        // On the legacy wire, and on the canonical one.
        for ready in [READY_LEGACY, READY_CANONICAL] {
            let mut wire = Wire::new(Shared::in_memory_with(roster.clone()));
            wire.on_hermes_frame(ready.to_owned());
            assert_eq!(wire.on_phone_frame(ask.clone()), Verdict::Forward);
            assert_eq!(
                names(&to_phone(&mut wire, answer(9))),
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
            to_phone(&mut wire, options.to_string()),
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
        assert_eq!(to_phone(&mut wire, delta.clone()), delta);
        // Not JSON, or not an object: as it came.
        assert_eq!(to_phone(&mut wire, "not json".to_owned()), "not json");
        assert_eq!(to_phone(&mut wire, "[1,2]".to_owned()), "[1,2]");
        assert_eq!(wire.on_phone_frame("not json".to_owned()), Verdict::Forward);
        assert_eq!(wire.on_phone_frame("[1,2]".to_owned()), Verdict::Forward);
        // An answer to a question (a response frame) has no method: nothing to translate, either way.
        let answer_frame =
            r#"{"jsonrpc":"2.0","id":"srq-000000000000000000000000","result":{"choice":"once"}}"#
                .to_owned();
        assert_eq!(wire.on_phone_frame(answer_frame.clone()), Verdict::Forward);
        assert_eq!(to_phone(&mut wire, answer_frame.clone()), answer_frame);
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

    /// Hermes 1.0.0's answers to the check, in the order the calls are made (ids 2 to 8), with an event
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
            refusal(8, 4001, "not_found"),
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
        // Seven calls, each for a chat that does not exist; the two answers have exactly the four keys.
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
                "approval.respond",
                "clarify.respond"
            ]
        );
        assert_eq!(
            asked[5]["params"],
            json!({"session_id": NO_CHAT, "execution_generation": 0, "prompt_id": NO_CHAT, "choice": "once"})
        );
        assert_eq!(
            asked[6]["params"],
            json!({"session_id": NO_CHAT, "execution_generation": 0, "prompt_id": NO_CHAT, "answer": ""})
        );
        assert!(asked[2..]
            .iter()
            .all(|frame| frame["params"]["session_id"] == NO_CHAT));
        assert_eq!(asked[3]["params"]["text"], "");
        assert!(
            asked[3]["params"]["submission_id"]
                .as_str()
                .is_some_and(|id| id.len() == 36),
            "the probe's prompt carries a submission id, as every prompt of ours does: {}",
            asked[3]["params"]
        );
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
            7,
            "the check goes on after a drift"
        );
        assert_eq!(learned.report().wire, "canonical");
    }

    #[tokio::test(start_paused = true)]
    async fn a_refused_clarify_answer_in_its_four_key_shape_is_drifted_not_broken() {
        // The shape is understood (`not_found` would be the missing chat); another word is worth a look only.
        let mut frames = canonical_answers();
        frames[8] = refusal(8, 4001, "invalid_params");
        let learned = probe((gateway(frames), Collect::default())).await.unwrap();
        assert_eq!(
            learned.conformance,
            Conformance::Drifted("clarify.respond: invalid_params (recorded: not_found)".into())
        );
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

    // ── BL-02: the current prompt wire, so a question in any bot can be answered ───────────────

    /// A server with `default` and `ops`, on the canonical wire, where the phone opened a chat in `ops`.
    fn two_bots() -> Wire {
        let roster = crate::bots::Roster::new("default");
        roster.learn(&[("ops".to_owned(), true)]);
        let mut wire = Wire::new(Shared::in_memory_with(roster));
        wire.on_hermes_frame(READY_CANONICAL.to_owned());
        wire
    }

    /// A chat the phone opened in `ops`, at generation 4: the request, and Hermes' answer.
    fn opened_in_ops(wire: &mut Wire) {
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":7,"method":"session.create","params":{"source":"karga","profile":"ops"}})
                .to_string(),
        );
        wire.on_hermes_frame(
            json!({"jsonrpc":"2.0","id":7,"result":{"session_id":CHAT,"stored_session_id":STORED,"execution_generation":4,"running":true,"info":{"title":null}}})
                .to_string(),
        );
    }

    /// A question in a chat of `ops` comes to the phone as the request it knows, not as the event.
    #[test]
    fn a_question_in_another_bot_reaches_the_phone_as_its_request() {
        let mut wire = two_bots();
        opened_in_ops(&mut wire);
        let asked = event(
            "clarify.request",
            json!({"kind":"clarify","prompt_id":"pr-1","execution_generation":4,"question":"Which?","choices":["a","b"],"multi_select":false}),
        );
        let out: Value = serde_json::from_str(&to_phone(&mut wire, asked)).unwrap();
        assert_eq!(
            out,
            json!({"jsonrpc":"2.0","id":"karga-prompt-pr-1","method":"clarify","params":{"session_id":CHAT,"questions":[{"qid":"pr-1","question":"Which?","choices":["a","b"],"multi_select":false}]}}),
            "the phone gets the request, not the event"
        );
    }

    /// The phone's answer to that request goes to Hermes as the respond call, naming the bot the chat is in.
    #[test]
    fn an_answer_to_that_request_is_answered_in_the_bots_own_bot() {
        let mut wire = two_bots();
        opened_in_ops(&mut wire);
        to_phone(
            &mut wire,
            event(
                "clarify.request",
                json!({"kind":"clarify","prompt_id":"pr-1","execution_generation":4,"question":"Which?","choices":["a","b"],"multi_select":false}),
            ),
        );
        let out = rewritten(
            wire.on_phone_frame(
                json!({"jsonrpc":"2.0","id":"karga-prompt-pr-1","result":{"answers":{"pr-1":"a"}}})
                    .to_string(),
            ),
        );
        assert_eq!(out["method"], "clarify.respond");
        assert_eq!(
            out["params"],
            json!({"session_id":CHAT,"execution_generation":4,"prompt_id":"pr-1","answer":"a","profile":"ops"})
        );
    }

    /// A prompt the phone sends without a submission id gets one of karga-core's: the dashboard's relay
    /// repairs a frame without it, and takes the socket for an old client from then on.
    #[test]
    fn a_prompt_without_a_submission_id_gets_one() {
        let mut wire = canonical();
        let out = rewritten(wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":8,"method":"prompt.submit","params":{"session_id":CHAT,"text":"hi"}})
                .to_string(),
        ));
        assert!(
            out["params"]["submission_id"]
                .as_str()
                .is_some_and(|id| id.len() == 36),
            "{}",
            out["params"]
        );
        // One the phone sent, or an `input_id`, is left alone.
        for kept in [json!({"submission_id": "mine"}), json!({"input_id": "i1"})] {
            let mut params = json!({"session_id": CHAT, "text": "hi"});
            for (key, value) in kept.as_object().unwrap() {
                params[key] = value.clone();
            }
            assert_eq!(
                wire.on_phone_frame(
                    json!({"jsonrpc":"2.0","id":8,"method":"prompt.submit","params":params})
                        .to_string()
                ),
                Verdict::Forward,
                "{kept}"
            );
        }
    }

    /// Hermes asks a `kind` of question `id` at generation 4 in CHAT: the request the phone got for it.
    fn ask(wire: &mut Wire, kind: &str, id: &str) -> Value {
        let payload = match kind {
            "clarify" => {
                json!({"kind":"clarify","prompt_id":id,"execution_generation":4,"question":"Which?","choices":["a","b"],"multi_select":false})
            }
            _ => {
                json!({"kind":"approval","prompt_id":id,"execution_generation":4,"command":"ls","choices":["once","deny"]})
            }
        };
        serde_json::from_str(&to_phone(wire, event(&format!("{kind}.request"), payload))).unwrap()
    }

    /// The phone's response frame to a request of ours.
    fn response(id: &str, result: Value) -> String {
        json!({"jsonrpc": "2.0", "id": id, "result": result}).to_string()
    }

    fn settled(kind: &str, id: &str) -> String {
        event(
            &format!("{kind}.settled"),
            json!({"prompt_id": id, "execution_generation": 4}),
        )
    }

    /// An approval comes as the approval request the relay makes, with the fields it copies; the answer is
    /// the gateway's `approval.respond`, and no choice or an empty one is a refusal.
    #[test]
    fn an_approval_reaches_the_phone_as_its_request_and_is_answered_in_the_authoritys_shape() {
        let mut wire = canonical();
        let out = ask(&mut wire, "approval", "pr-1");
        assert_eq!(
            out,
            json!({"jsonrpc":"2.0","id":"karga-prompt-pr-1","method":"approval","params":{"session_id":CHAT,"request_id":"pr-1","command":"ls","choices":["once","deny"]}})
        );
        // The fields the relay copies, and only those: nothing else of the payload.
        wire.on_hermes_frame(event(
            "approval.request",
            json!({"kind":"approval","prompt_id":"pr-9","execution_generation":4,"command":"rm -rf /tmp/x","description":"clean up","choices":["once","deny"],"timeout_s":120,"edit":{"enabled":true},"created_at":1,"deadline_at":2}),
        ));
        assert_eq!(
            wire.shared.prompts.get("pr-9").map(|prompt| prompt.kind),
            Some(Kind::Approval)
        );
        for (id, choice) in [
            ("pr-1", json!("once")),
            ("pr-2", json!("")),
            ("pr-3", Value::Null),
        ] {
            if id != "pr-1" {
                ask(&mut wire, "approval", id);
            }
            let mut result = json!({});
            if !choice.is_null() {
                result["choice"] = choice;
            }
            let out = rewritten(
                wire.on_phone_frame(response(&format!("karga-prompt-{id}"), result).to_string()),
            );
            assert_eq!(out["method"], "approval.respond", "{id}");
            assert!(
                out["id"]
                    .as_str()
                    .is_some_and(|id| id.starts_with("karga-answer-")),
                "{}",
                out["id"]
            );
            assert_eq!(
                out["params"],
                json!({"session_id":CHAT,"execution_generation":4,"prompt_id":id,"choice":if id == "pr-1" { "once" } else { "deny" }}),
                "{id}"
            );
        }
    }

    /// A clarify with no choices, a null question or a multi-select: the request's params as the relay builds
    /// them.
    #[test]
    fn a_clarify_request_carries_the_questions_fields_and_nothing_else() {
        let mut wire = canonical();
        let out = ask(&mut wire, "clarify", "pr-1");
        assert_eq!(
            out,
            json!({"jsonrpc":"2.0","id":"karga-prompt-pr-1","method":"clarify","params":{"session_id":CHAT,"questions":[{"qid":"pr-1","question":"Which?","choices":["a","b"],"multi_select":false}]}})
        );
        assert_eq!(
            wire.shared.prompts.get("pr-1"),
            Some(OpenPrompt {
                session: CHAT.to_owned(),
                generation: 4,
                kind: Kind::Clarify,
                bot: None,
                jobs: vec![],
            }),
            "the ledger keeps the chat, the generation and the kind, and no question"
        );
        let out: Value = serde_json::from_str(&to_phone(
            &mut wire,
            event(
                "clarify.request",
                json!({"kind":"clarify","prompt_id":"pr-2","execution_generation":4,"question":null,"choices":[],"multi_select":true,"timeout_s":30}),
            ),
        ))
        .unwrap();
        assert_eq!(
            out["params"],
            json!({"session_id":CHAT,"questions":[{"qid":"pr-2","question":"","choices":null,"multi_select":true}]})
        );
    }

    /// A skip is the empty answer: a null, a missing key, and no `answers` at all.
    #[test]
    fn a_clarify_answer_that_skips_is_the_empty_answer() {
        let mut wire = canonical();
        for (at, result) in [
            ("pr-1", json!({"answers": {"pr-1": null}})),
            ("pr-2", json!({"answers": {}})),
            ("pr-3", json!({"answers": null})),
        ] {
            ask(&mut wire, "clarify", at);
            let out = rewritten(
                wire.on_phone_frame(response(&format!("karga-prompt-{at}"), result).to_string()),
            );
            assert_eq!(out["method"], "clarify.respond");
            assert_eq!(
                out["params"],
                json!({"session_id":CHAT,"execution_generation":4,"prompt_id":at,"answer":""}),
                "{at}"
            );
        }
    }

    /// A decline is an error response: nothing goes up, and the prompt stays open for others (its settling
    /// takes the card down).
    #[test]
    fn a_declined_question_sends_nothing_and_its_card_is_taken_down_by_the_settling() {
        let mut wire = canonical();
        ask(&mut wire, "clarify", "pr-1");
        assert_eq!(
            wire.on_phone_frame(
                json!({"jsonrpc":"2.0","id":"karga-prompt-pr-1","error":{"code":-32601,"message":"no handler"}}).to_string()
            ),
            Verdict::Drop
        );
        // A result that is not an object is nothing to send either.
        assert_eq!(
            wire.on_phone_frame(response("karga-prompt-pr-1", json!("yes")).to_string()),
            Verdict::Drop
        );
        assert!(wire.shared.prompts.get("pr-1").is_some(), "still open");
        let out: Value =
            serde_json::from_str(&to_phone(&mut wire, settled("clarify", "pr-1"))).unwrap();
        assert_eq!(
            out,
            json!({"jsonrpc":"2.0","method":"event","params":{"type":"request.cancel","session_id":CHAT,"payload":{"id":"karga-prompt-pr-1","method":"clarify","reason":"resolved"}}})
        );
        assert!(wire.shared.prompts.get("pr-1").is_none(), "and gone");
    }

    /// A settled prompt takes down a card the phone has not answered; one it answered is the app's to take
    /// down, and the phone hears nothing. An answer after the settling sends nothing, and panics not.
    #[test]
    fn a_settled_prompt_cancels_a_card_that_is_up_and_says_nothing_of_one_this_phone_answered() {
        let mut wire = canonical();
        ask(&mut wire, "clarify", "pr-1");
        assert_eq!(
            wire.on_hermes_frame(settled("clarify", "pr-1")),
            FromHermes::ToPhone(json!({"jsonrpc":"2.0","method":"event","params":{"type":"request.cancel","session_id":CHAT,"payload":{"id":"karga-prompt-pr-1","method":"clarify","reason":"resolved"}}}).to_string())
        );
        // A settling of a prompt never asked here, or of one already settled: nothing.
        assert_eq!(
            wire.on_hermes_frame(settled("clarify", "pr-1")),
            FromHermes::Dropped
        );
        assert_eq!(
            wire.on_hermes_frame(settled("approval", "srq-never")),
            FromHermes::Dropped
        );
        // Answered here: the app takes its card down itself.
        ask(&mut wire, "clarify", "pr-2");
        rewritten(wire.on_phone_frame(
            response("karga-prompt-pr-2", json!({"answers": {"pr-2": "a"}})).to_string(),
        ));
        assert_eq!(
            wire.on_hermes_frame(settled("clarify", "pr-2")),
            FromHermes::Dropped
        );
        // The answer that follows the settling: nothing is sent, and nothing panics.
        assert_eq!(
            wire.on_phone_frame(
                response("karga-prompt-pr-2", json!({"answers": {"pr-2": "a"}})).to_string()
            ),
            Verdict::Drop
        );
    }

    /// An approval the phone answers the app's way, `approval.respond`, counts as answered here: the settled
    /// event sends no cancel, and the reply keeps the count the app reads.
    #[test]
    fn an_approval_answered_with_approval_respond_needs_no_cancel() {
        let mut wire = canonical();
        ask(&mut wire, "approval", "pr-1");
        let out = rewritten(wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"request_id":"pr-1","choice":"once"}}).to_string(),
        ));
        assert_eq!(
            out["params"],
            json!({"session_id":CHAT,"execution_generation":4,"prompt_id":"pr-1","choice":"once"})
        );
        assert_eq!(
            wire.on_hermes_frame(settled("approval", "pr-1")),
            FromHermes::Dropped,
            "the app takes the card down on the reply"
        );
        let out: Value = serde_json::from_str(&to_phone(
            &mut wire,
            json!({"jsonrpc":"2.0","id":9,"result":{"status":"resolved","prompt_id":"pr-1"}})
                .to_string(),
        ))
        .unwrap();
        assert_eq!(out["result"]["resolved"], 1);
    }

    /// Two chats at the same generation, one in `ops` and one in the default bot: each answer names its own
    /// bot, and the default bot's names none.
    #[test]
    fn two_bots_at_the_same_generation_each_answer_names_its_own_bot() {
        let roster = crate::bots::Roster::new("default");
        roster.learn(&[("ops".to_owned(), true)]);
        let mut wire = Wire::new(Shared::in_memory_with(roster));
        to_phone(&mut wire, READY_CANONICAL.to_owned());
        for (id, chat, bot) in [(7, CHAT, Some("ops")), (8, STORED, None)] {
            let mut params = json!({"source": "karga"});
            if let Some(bot) = bot {
                params["profile"] = json!(bot);
            }
            wire.on_phone_frame(
                json!({"jsonrpc":"2.0","id":id,"method":"session.create","params":params})
                    .to_string(),
            );
            to_phone(
                &mut wire,
                json!({"jsonrpc":"2.0","id":id,"result":{"session_id":chat,"execution_generation":4,"running":true,"info":{"title":null}}}).to_string(),
            );
        }
        for (chat, id, ops) in [(CHAT, "pr-ops", true), (STORED, "pr-default", false)] {
            to_phone(
                &mut wire,
                json!({"jsonrpc":"2.0","method":"event","params":{"type":"clarify.request","session_id":chat,"payload":{"kind":"clarify","prompt_id":id,"execution_generation":4,"question":"Which?","choices":["a"],"multi_select":false}}}).to_string(),
            );
            let out = rewritten(wire.on_phone_frame(
                response(&format!("karga-prompt-{id}"), json!({"answers": {id: "a"}})).to_string(),
            ));
            assert_eq!(out["params"]["session_id"], chat);
            assert_eq!(out["params"]["execution_generation"], 4, "{id}");
            assert_eq!(
                out["params"].get("profile"),
                ops.then(|| json!("ops")).as_ref(),
                "{id}"
            );
        }
    }

    /// The phone shows a card, loses its socket, reconnects and answers: the new socket's step has never seen
    /// the prompt, and the answer still goes up with the bot the chat is in.
    #[test]
    fn an_answer_on_a_new_socket_after_a_reconnect_is_answered_from_the_ledger() {
        let roster = crate::bots::Roster::new("default");
        roster.learn(&[("ops".to_owned(), true)]);
        let shared = Shared::in_memory_with(roster);
        let mut first = Wire::new(shared.clone());
        to_phone(&mut first, READY_CANONICAL.to_owned());
        opened_in_ops(&mut first);
        ask(&mut first, "clarify", "pr-1");
        drop(first);
        let mut second = Wire::new(shared.clone());
        to_phone(&mut second, READY_CANONICAL.to_owned());
        let out = rewritten(second.on_phone_frame(
            response("karga-prompt-pr-1", json!({"answers": {"pr-1": "a"}})).to_string(),
        ));
        assert_eq!(
            out["params"],
            json!({"session_id":CHAT,"execution_generation":4,"prompt_id":"pr-1","answer":"a","profile":"ops"})
        );
        // The new socket never put the card up: the settling sends it nothing.
        assert_eq!(
            second.on_hermes_frame(settled("clarify", "pr-1")),
            FromHermes::Dropped
        );
        assert!(shared.prompts.get("pr-1").is_none());
    }

    /// `clarify.lock` on one of our prompts: the respond call goes up and the phone gets `ok` for its own id;
    /// `expired` for a prompt that is gone or was answered here; the closing response sends nothing more.
    #[test]
    fn a_clarify_lock_on_our_prompt_is_answered_ok_and_the_closing_response_sends_nothing_more() {
        let mut wire = two_bots();
        opened_in_ops(&mut wire);
        ask(&mut wire, "clarify", "pr-1");
        let lock = |request: &str, id: i64| {
            json!({"jsonrpc":"2.0","id":id,"method":"clarify.lock","params":{"request_id":request,"question_id":"pr-1","answer":"a"}}).to_string()
        };
        assert_eq!(
            wire.on_phone_frame(lock("karga-prompt-pr-1", 5)),
            Verdict::Both {
                upstream: json!({"jsonrpc":"2.0","id":"karga-answer-1","method":"clarify.respond","params":{"session_id":CHAT,"execution_generation":4,"prompt_id":"pr-1","answer":"a","profile":"ops"}}).to_string(),
                answer: json!({"jsonrpc":"2.0","id":5,"result":{"status":"ok","remaining":[]}}).to_string(),
            }
        );
        // Again, before the settling: answered here already.
        assert_eq!(
            wire.on_phone_frame(lock("karga-prompt-pr-1", 6)),
            Verdict::Answer(
                json!({"jsonrpc":"2.0","id":6,"result":{"status":"expired"}}).to_string()
            )
        );
        // The closing response for the same prompt sends nothing more, either way.
        assert_eq!(
            wire.on_phone_frame(
                response("karga-prompt-pr-1", json!({"answers": {"pr-1": "a"}})).to_string()
            ),
            Verdict::Drop
        );
        assert_eq!(
            wire.on_hermes_frame(settled("clarify", "pr-1")),
            FromHermes::Dropped
        );
        // A prompt that is gone: expired, and nothing goes up.
        assert_eq!(
            wire.on_phone_frame(lock("karga-prompt-pr-1", 7)),
            Verdict::Answer(
                json!({"jsonrpc":"2.0","id":7,"result":{"status":"expired"}}).to_string()
            )
        );
        // Hermes' own batch clarify (`srq-`) is not ours: the lock passes as it came.
        let own = lock("srq-000000000000000000000000", 8);
        assert_eq!(wire.on_phone_frame(own.clone()), Verdict::Forward);
    }

    /// The reply to a respond call this side minted never reaches the phone. On `stale_generation` it is sent
    /// once more with the generation Hermes named, and only once; any other refusal is the last word.
    #[test]
    fn an_answer_refused_as_stale_is_sent_once_more_and_only_once() {
        let mut wire = canonical();
        ask(&mut wire, "clarify", "pr-1");
        let out = rewritten(wire.on_phone_frame(
            response("karga-prompt-pr-1", json!({"answers": {"pr-1": "a"}})).to_string(),
        ));
        let first = out["id"].as_str().unwrap().to_owned();
        assert_eq!(first, "karga-answer-1");
        let stale = |id: &str, generation: i64| {
            json!({"jsonrpc":"2.0","id":id,"error":{"code":4001,"message":"stale_generation","data":{"reason":"stale_generation","execution_generation":generation}}}).to_string()
        };
        let FromHermes::ToHermes(again) = wire.on_hermes_frame(stale(&first, 5)) else {
            panic!("the stale answer is sent again");
        };
        let again: Value = serde_json::from_str(&again).unwrap();
        assert_eq!(again["id"], "karga-answer-2");
        assert_eq!(
            again["params"],
            json!({"session_id":CHAT,"execution_generation":5,"prompt_id":"pr-1","answer":"a"}),
            "the same call, at the generation Hermes named"
        );
        assert_eq!(
            wire.shared.prompts.get("pr-1").unwrap().generation,
            5,
            "the prompt is asked at that generation from now on"
        );
        // The retry's own refusal is the last word, and so is a stale refusal without a generation.
        assert_eq!(
            wire.on_hermes_frame(stale("karga-answer-2", 6)),
            FromHermes::Dropped
        );
        ask(&mut wire, "clarify", "pr-2");
        rewritten(wire.on_phone_frame(
            response("karga-prompt-pr-2", json!({"answers": {"pr-2": "a"}})).to_string(),
        ));
        assert_eq!(
            wire.on_hermes_frame(json!({"jsonrpc":"2.0","id":"karga-answer-3","error":{"code":4001,"message":"stale_generation","data":{"reason":"stale_generation"}}}).to_string()),
            FromHermes::Dropped
        );
        assert_eq!(
            wire.on_hermes_frame(json!({"jsonrpc":"2.0","id":"karga-answer-3","error":{"code":4001,"message":"invalid_params","data":{"reason":"invalid_params"}}}).to_string()),
            FromHermes::Dropped
        );
        // An id of ours this socket never minted is dropped too.
        assert_eq!(
            wire.on_hermes_frame(
                json!({"jsonrpc":"2.0","id":"karga-answer-99","result":{"status":"resolved"}})
                    .to_string()
            ),
            FromHermes::Dropped
        );
    }

    /// An answer Hermes refused for good was not given: the card counts as open again, so when the prompt is
    /// settled elsewhere the phone hears it. The same for an approval the app answered with `approval.respond`.
    #[test]
    fn a_refused_answer_leaves_the_card_open_for_its_settling() {
        let refused = |id: Value| json!({"jsonrpc":"2.0","id":id,"error":{"code":4001,"message":"storage_unavailable","data":{"reason":"storage_unavailable"}}}).to_string();
        for by_method in [false, true] {
            let mut wire = canonical();
            resumed(&mut wire, 7);
            wire.on_hermes_frame(event(
                "approval.request",
                json!({"prompt_id":"pr-1","kind":"approval","execution_generation":7,"command":"ls"}),
            ));
            let sent = rewritten(wire.on_phone_frame(if by_method {
                json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"session_id":CHAT,"request_id":"pr-1","choice":"once"}}).to_string()
            } else {
                json!({"jsonrpc":"2.0","id":"karga-prompt-pr-1","result":{"choice":"once"}}).to_string()
            }));
            wire.on_hermes_frame(refused(sent["id"].clone()));
            let FromHermes::ToPhone(cancel) =
                wire.on_hermes_frame(event("approval.settled", json!({"prompt_id":"pr-1"})))
            else {
                panic!("the phone must hear that the open card is gone (by method: {by_method})");
            };
            assert_eq!(
                parse(&cancel).unwrap()["params"]["payload"]["id"],
                "karga-prompt-pr-1"
            );
        }
    }

    /// The reply to a respond call of ours that is taken is swallowed as well, and the phone's next frame
    /// after it is Hermes' own.
    #[test]
    fn the_reply_to_a_respond_call_of_ours_is_swallowed() {
        let mut wire = canonical();
        ask(&mut wire, "approval", "pr-1");
        rewritten(
            wire.on_phone_frame(
                response("karga-prompt-pr-1", json!({"choice": "deny"})).to_string(),
            ),
        );
        assert_eq!(
            wire.on_hermes_frame(json!({"jsonrpc":"2.0","id":"karga-answer-1","result":{"status":"resolved","prompt_id":"pr-1"}}).to_string()),
            FromHermes::Dropped
        );
        let delta = r#"  {"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"local-x","seq":12,"payload":{"text":"hello","turn_id":"t1"}}}"#;
        assert_eq!(to_phone(&mut wire, delta.to_owned()), delta);
    }

    /// Hermes' own `srq-` requests (a batch clarify, secrets, sudo) and the phone's answers to them pass as
    /// they came, byte for byte, both ways.
    #[test]
    fn hermes_own_srq_requests_and_answers_pass_byte_for_byte_both_ways() {
        let mut wire = canonical();
        let secret = r#"{"jsonrpc":"2.0","id":"srq-000000000000000000000001","method":"secret","params":{"session_id":"local-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef","request_id":"srq-000000000000000000000001","prompt":"token"}}"#;
        assert_eq!(to_phone(&mut wire, secret.to_owned()), secret);
        let batch = r#"{"jsonrpc":"2.0","id":"srq-000000000000000000000002","method":"clarify","params":{"session_id":"local-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef","questions":[{"qid":"q1","question":"A?"},{"qid":"q2","question":"B?"}]}}"#;
        assert_eq!(to_phone(&mut wire, batch.to_owned()), batch);
        let answer = r#"{"jsonrpc":"2.0","id":"srq-000000000000000000000002","result":{"answers":{"q1":"x","q2":"y"}}}"#;
        assert_eq!(wire.on_phone_frame(answer.to_owned()), Verdict::Forward);
        let declined = r#"{"jsonrpc":"2.0","id":"srq-000000000000000000000001","error":{"code":-32601,"message":"no handler"}}"#;
        assert_eq!(wire.on_phone_frame(declined.to_owned()), Verdict::Forward);
        let lock = r#"{"jsonrpc":"2.0","id":4,"method":"clarify.lock","params":{"request_id":"srq-000000000000000000000002","question_id":"q1","answer":"x"}}"#;
        assert_eq!(wire.on_phone_frame(lock.to_owned()), Verdict::Forward);
    }

    /// On the legacy wire, and before `gateway.ready`, every frame passes as it came, byte for byte, both
    /// ways: the question events, the phone's answers to a request of ours, the old shapes.
    #[test]
    fn on_the_legacy_wire_and_before_ready_every_frame_passes_byte_for_byte_both_ways() {
        let from_hermes = [
            READY_LEGACY.to_owned(),
            event(
                "clarify.request",
                json!({"kind":"clarify","prompt_id":"pr-1","execution_generation":4,"question":"Which?"}),
            ),
            settled("clarify", "pr-1"),
            r#"{"jsonrpc":"2.0","id":"karga-answer-1","result":{"status":"resolved"}}"#.to_owned(),
        ];
        let from_phone = [
            r#"{"jsonrpc":"2.0","id":8,"method":"prompt.submit","params":{"session_id":"local-x","text":"hi"}}"#,
            r#"{"jsonrpc":"2.0","id":"karga-prompt-pr-1","result":{"answers":{"pr-1":"a"}}}"#,
            r#"{"jsonrpc":"2.0","id":5,"method":"clarify.lock","params":{"request_id":"karga-prompt-pr-1","answer":"a"}}"#,
            r#"{"jsonrpc":"2.0","id":9,"method":"session.activate","params":{"session_id":"local-x","lazy":true}}"#,
            r#"{"jsonrpc":"2.0","id":7,"method":"session.create","params":{"source":"karga","lazy":true}}"#,
        ];
        for ready in [None, Some(READY_LEGACY)] {
            let mut wire = Wire::new(Shared::in_memory());
            if let Some(ready) = ready {
                assert_eq!(to_phone(&mut wire, ready.to_owned()), ready);
            }
            for text in &from_hermes {
                assert_eq!(to_phone(&mut wire, text.clone()), *text, "{ready:?} {text}");
            }
            for text in from_phone {
                assert_eq!(
                    wire.on_phone_frame(text.to_owned()),
                    Verdict::Forward,
                    "{ready:?} {text}"
                );
            }
        }
    }

    /// The ledger keeps every prompt open on Hermes together, bounded, oldest out first.
    #[test]
    fn the_ledger_is_bounded_and_the_oldest_prompt_leaves_first() {
        let shared = Shared::in_memory();
        let mut wire = Wire::new(shared.clone());
        to_phone(&mut wire, READY_CANONICAL.to_owned());
        for at in 0..(MAX_OPEN_PROMPTS + 5) {
            ask(&mut wire, "clarify", &format!("pr-{at}"));
        }
        assert_eq!(shared.prompts.len(), MAX_OPEN_PROMPTS);
        assert!(
            shared.prompts.get("pr-0").is_none(),
            "the oldest left first"
        );
        assert!(shared.prompts.get("pr-4").is_none());
        assert!(shared
            .prompts
            .get(&format!("pr-{MAX_OPEN_PROMPTS}"))
            .is_some());
        assert!(shared
            .prompts
            .get(&format!("pr-{}", MAX_OPEN_PROMPTS + 4))
            .is_some());
    }

    /// `session.activate` goes up as the `session.resume` it is on the gateway, with its chat and bot only, and
    /// its answer is read as a resume's: a null title is made readable, and the chat's bot is learned.
    #[test]
    fn a_session_activate_goes_up_as_a_resume_and_its_answer_is_read_as_one() {
        let roster = crate::bots::Roster::new("default");
        roster.learn(&[("ops".to_owned(), true)]);
        let mut wire = Wire::new(Shared::in_memory_with(roster));
        to_phone(&mut wire, READY_CANONICAL.to_owned());
        let out = rewritten(wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":3,"method":"session.activate","params":{"session_id":CHAT,"profile":"ops","title":"Notes","lazy":true,"source":"karga"}}).to_string(),
        ));
        assert_eq!(out["method"], "session.resume");
        assert_eq!(out["id"], 3);
        assert_eq!(out["params"], json!({"session_id": CHAT, "profile": "ops"}));
        let out: Value = serde_json::from_str(&to_phone(
            &mut wire,
            json!({"jsonrpc":"2.0","id":3,"result":{"session_id":CHAT,"stored_session_id":STORED,"execution_generation":2,"info":{"title":null,"model":"m"}}}).to_string(),
        ))
        .unwrap();
        assert_eq!(out["result"]["info"]["title"], "");
        // The chat is known to be in `ops`: a question in it is answered there.
        ask(&mut wire, "clarify", "pr-1");
        assert_eq!(
            wire.shared.prompts.get("pr-1").unwrap().bot.as_deref(),
            Some("ops")
        );
        let out = rewritten(wire.on_phone_frame(
            response("karga-prompt-pr-1", json!({"answers": {"pr-1": "a"}})).to_string(),
        ));
        assert_eq!(out["params"]["profile"], "ops");
    }

    /// A chat's bot is learned from the answer to the call that opened or resumed it, for the stored id as
    /// well as the runtime id; and a later frame of the phone's that names the chat and a bot moves it. The
    /// two ids are learned together from an answer, and apart from a frame that names one of them.
    #[test]
    fn a_chats_bot_is_learned_from_its_answers_and_from_the_phone_naming_it() {
        let roster = crate::bots::Roster::new("default");
        roster.learn(&[("ops".to_owned(), true), ("dev".to_owned(), true)]);
        let mut wire = Wire::new(Shared::in_memory_with(roster));
        to_phone(&mut wire, READY_CANONICAL.to_owned());
        // Opened in `ops`: a prompt in the chat is `ops`' under the stored id too.
        opened_in_ops(&mut wire);
        ask(&mut wire, "clarify", "pr-c");
        to_phone(
            &mut wire,
            event("approval.request", json!({"kind":"approval","prompt_id":"pr-s","execution_generation":4,"command":"ls"})).replace(CHAT, STORED),
        );
        assert_eq!(
            wire.shared.prompts.get("pr-s").unwrap().bot.as_deref(),
            Some("ops")
        );
        // The phone resumes the runtime id in `dev`: from now on that is where that id is.
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":8,"method":"session.resume","params":{"session_id":CHAT,"profile":"dev"}}).to_string(),
        );
        assert_eq!(
            wire.shared.prompts.get("pr-c").unwrap().bot.as_deref(),
            Some("dev"),
            "an open prompt follows its chat"
        );
        assert_eq!(
            wire.shared.prompts.get("pr-s").unwrap().bot.as_deref(),
            Some("ops"),
            "the stored id was not in that frame"
        );
        let out = rewritten(wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"session_id":STORED,"request_id":"pr-s","choice":"once"}}).to_string(),
        ));
        assert_eq!(
            out["params"]["profile"], "ops",
            "the stored id's prompt, answered there"
        );
        let out = rewritten(wire.on_phone_frame(
            response("karga-prompt-pr-c", json!({"answers": {"pr-c": "a"}})).to_string(),
        ));
        assert_eq!(out["params"]["profile"], "dev");
    }

    /// The generation a prompt is asked at: on the payload, else on the event, else the chat's.
    #[test]
    fn a_prompt_generation_is_read_from_the_payload_then_the_event_then_the_chat() {
        let mut wire = canonical();
        resumed(&mut wire, 7);
        to_phone(
            &mut wire,
            json!({"jsonrpc":"2.0","method":"event","params":{"type":"clarify.request","session_id":CHAT,"execution_generation":6,"payload":{"kind":"clarify","prompt_id":"pr-e","question":"Which?","choices":["a"]}}}).to_string(),
        );
        to_phone(
            &mut wire,
            json!({"jsonrpc":"2.0","method":"event","params":{"type":"clarify.request","session_id":CHAT,"payload":{"kind":"clarify","prompt_id":"pr-c","question":"Which?","choices":["a"]}}}).to_string(),
        );
        assert_eq!(wire.shared.prompts.get("pr-e").unwrap().generation, 6);
        assert_eq!(wire.shared.prompts.get("pr-c").unwrap().generation, 7);
    }

    // ── BL-02: no frame of ours needs the relay's repair ─────────────────────────────────

    /// The dashboard relay's `_create_params` (`hermes_cli/web_server_session_relay.py`), as it is written.
    fn relay_create_params(params: &Map<String, Value>) -> Map<String, Value> {
        let mut out: Map<String, Value> = params
            .iter()
            .filter(|(key, _)| {
                ![
                    "close_on_disconnect",
                    "cols",
                    "reasoning_effort",
                    "fast",
                    "room_plumbing",
                    "idempotency_key",
                ]
                .contains(&key.as_str())
            })
            .map(|(key, value)| (key.clone(), value.clone()))
            .collect();
        if let Some(effort @ Value::String(_)) = params
            .get("reasoning_effort")
            .filter(|effort| truthy(effort))
        {
            out.entry("reasoning".to_owned())
                .or_insert_with(|| effort.clone());
        }
        if !out.contains_key("service_tier") {
            if let Some(Value::Bool(fast)) = params.get("fast") {
                out.insert(
                    "service_tier".to_owned(),
                    json!(if *fast { "priority" } else { "normal" }),
                );
            }
        }
        if params.get("room_plumbing") == Some(&Value::Bool(true))
            && !out.contains_key("follow_profile_config")
        {
            out.insert("follow_profile_config".to_owned(), json!(true));
        }
        if let Some(key) = params.get("idempotency_key").filter(|key| truthy(key)) {
            out.entry("request_id".to_owned())
                .or_insert_with(|| key.clone());
        }
        if out.get("source") == Some(&json!("desktop")) {
            out.insert("source".to_owned(), json!("gui"));
        }
        out
    }

    /// The dashboard relay's `fix_up_old_shape`, as it is written: the frame it would send the gateway in
    /// place of this one. `None` when it would send the frame as it came — which is what keeps a socket from
    /// being taken for an old client's, from whose questions the bot's name is then dropped.
    fn relay_repairs(text: &str) -> Option<String> {
        const SHAPE_METHODS: [&str; 4] = [
            "prompt.submit",
            "session.create",
            "session.resume",
            "session.activate",
        ];
        // The cheap test first: frames can be attachment-sized.
        if !SHAPE_METHODS
            .iter()
            .any(|method| text.contains(&format!("\"{method}\"")))
        {
            return None;
        }
        let Ok(mut request) = serde_json::from_str::<Value>(text) else {
            return None;
        };
        let params = request.get("params").and_then(Value::as_object)?;
        let method = request.get("method").and_then(Value::as_str)?;
        let fixed = match method {
            "prompt.submit"
                if !params.get("submission_id").is_some_and(truthy)
                    && !params.get("input_id").is_some_and(truthy) =>
            {
                let mut fixed = params.clone();
                fixed.insert(
                    "submission_id".to_owned(),
                    json!("relay-00000000-0000-0000-0000-000000000000"),
                );
                fixed
            }
            "session.create" => relay_create_params(params),
            "session.resume" if params.contains_key("lazy") => {
                let mut fixed = params.clone();
                fixed.remove("lazy");
                fixed.insert("omit_messages".to_owned(), json!(false));
                fixed
            }
            "session.activate" => params
                .iter()
                .filter(|(key, _)| key.as_str() == "session_id" || key.as_str() == "profile")
                .map(|(key, value)| (key.clone(), value.clone()))
                .collect(),
            _ => return None,
        };
        if fixed == *params {
            return None;
        }
        request["params"] = Value::Object(fixed);
        Some(request.to_string())
    }

    /// What the phone sends for the four verbs the relay repairs, in the shapes an old client sends them, each
    /// with what karga-core makes of it; and frames that are already in the gateway's shape, which pass as
    /// they came.
    #[test]
    fn no_frame_of_ours_needs_the_relays_repair() {
        let mut wire = canonical();
        let old = [
            // `prompt.submit` without a submission id, or with an empty one.
            (
                r#"{"jsonrpc":"2.0","id":1,"method":"prompt.submit","params":{"session_id":"local-x","text":"hi"}}"#,
                true,
            ),
            (
                r#"{"jsonrpc":"2.0","id":2,"method":"prompt.submit","params":{"session_id":"local-x","text":"hi","submission_id":""}}"#,
                true,
            ),
            (
                r#"{"jsonrpc":"2.0","id":3,"method":"prompt.submit","params":{"session_id":"local-x","text":"hi","submission_id":null}}"#,
                true,
            ),
            // `session.create` with the keys an old client sends, each of which the gateway refuses.
            (
                r#"{"jsonrpc":"2.0","id":4,"method":"session.create","params":{"source":"karga"}}"#,
                false,
            ),
            (
                r#"{"jsonrpc":"2.0","id":5,"method":"session.create","params":{"source":"karga","close_on_disconnect":true,"cols":80,"reasoning_effort":"medium","fast":true,"room_plumbing":true,"idempotency_key":"k1"}}"#,
                true,
            ),
            (
                r#"{"jsonrpc":"2.0","id":6,"method":"session.create","params":{"source":"desktop","fast":false,"service_tier":"flex"}}"#,
                true,
            ),
            (
                r#"{"jsonrpc":"2.0","id":7,"method":"session.create","params":{"reasoning_effort":"high","reasoning":"low","idempotency_key":"k2","request_id":"r1"}}"#,
                true,
            ),
            // `session.resume` with `lazy`, whatever its value.
            (
                r#"{"jsonrpc":"2.0","id":8,"method":"session.resume","params":{"session_id":"local-x","lazy":true}}"#,
                true,
            ),
            (
                r#"{"jsonrpc":"2.0","id":9,"method":"session.resume","params":{"session_id":"local-x","lazy":false,"omit_messages":true}}"#,
                true,
            ),
            // `session.activate`.
            (
                r#"{"jsonrpc":"2.0","id":10,"method":"session.activate","params":{"session_id":"local-x","title":"Notes","lazy":true}}"#,
                true,
            ),
        ];
        for (text, the_repair_would) in old {
            let out = match wire.on_phone_frame(text.to_owned()) {
                Verdict::Rewrite(text) => text,
                Verdict::Forward => text.to_owned(),
                other => panic!("{text}: forwarded or rewritten, not {other:?}"),
            };
            assert!(
                relay_repairs(&out).is_none(),
                "the relay would still repair this frame of ours: {out}"
            );
            assert_eq!(
                relay_repairs(text).is_some(),
                the_repair_would,
                "the copy of the relay's condition, on the frame the phone sent: {text}"
            );
        }
        // Already in the gateway's shape: as they came, on both sides of the wire.
        for text in [
            r#"{"jsonrpc":"2.0","id":11,"method":"prompt.submit","params":{"session_id":"local-x","text":"hi","submission_id":"mine"}}"#,
            r#"{"jsonrpc":"2.0","id":12,"method":"prompt.submit","params":{"session_id":"local-x","text":"hi","input_id":"i1"}}"#,
            r#"{"jsonrpc":"2.0","id":13,"method":"session.resume","params":{"session_id":"local-x","omit_messages":true}}"#,
        ] {
            assert_eq!(
                wire.on_phone_frame(text.to_owned()),
                Verdict::Forward,
                "{text}"
            );
            assert_eq!(relay_repairs(text), None, "{text}");
        }
    }

    /// `session.create` in the gateway's own shape, key for key, with what is done today kept.
    #[test]
    fn a_session_create_goes_up_in_the_gateways_own_shape() {
        let mut wire = canonical();
        let out = rewritten(wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":5,"method":"session.create","params":{"source":"karga","close_on_disconnect":true,"cols":80,"reasoning_effort":"medium","fast":true,"room_plumbing":true,"idempotency_key":"k1","title":"Notes","profile":"ops"}}).to_string(),
        ));
        assert_eq!(
            out["params"],
            json!({"request_id":"k1","reasoning":"medium","service_tier":"priority","follow_profile_config":true,"title":"Notes","profile":"ops"})
        );
        // No idempotency key: a request id is minted, as today.
        let out = rewritten(wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":6,"method":"session.create","params":{"source":"karga","fast":false}}).to_string(),
        ));
        assert_eq!(out["params"]["service_tier"], "normal");
        assert!(out["params"]["request_id"]
            .as_str()
            .is_some_and(|id| id.len() == 36));
        assert_eq!(
            out["params"].as_object().unwrap().len(),
            2,
            "{}",
            out["params"]
        );
        // Keys already in the gateway's words are kept; the old ones still go.
        let out = rewritten(wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":7,"method":"session.create","params":{"reasoning":"low","reasoning_effort":"high","service_tier":"flex","fast":true,"follow_profile_config":false,"room_plumbing":true}}).to_string(),
        ));
        assert_eq!(
            out["params"],
            json!({"reasoning":"low","service_tier":"flex","follow_profile_config":false,"request_id":out["params"]["request_id"]})
        );
    }

    /// `session.resume` with `lazy` loses it and asks for the transcript, as the relay does for an old client.
    #[test]
    fn a_session_resume_with_lazy_asks_for_the_transcript() {
        let mut wire = canonical();
        let out = rewritten(wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":2,"method":"session.resume","params":{"session_id":CHAT,"lazy":true,"profile":"ops"}}).to_string(),
        ));
        assert_eq!(
            out["params"],
            json!({"session_id": CHAT, "omit_messages": false, "profile": "ops"})
        );
        let out = rewritten(wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":3,"method":"session.resume","params":{"session_id":CHAT,"lazy":null,"omit_messages":true}}).to_string(),
        ));
        assert_eq!(
            out["params"],
            json!({"session_id": CHAT, "omit_messages": false})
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

    // ── BL-04: a chat opened while the bot works says so ────────────────────────────────────────

    /// One admission as Hermes 1.0 lists it in a resume's `pending` (`CanonicalPendingAdmission`): the
    /// contract's keys, made-up values.
    fn admission(status: &str, text: &str) -> Value {
        json!({
            "admission_id": "adm-1",
            "ref": {"profile_id": "default", "session_id": CHAT},
            "sequence": 1,
            "status": status,
            "outcome": null,
            "authority_epoch": 3,
            "execution_generation": 4,
            "input_id": "in-1",
            "text": text,
            "steering": false,
            "automation": false,
            "display_kind": null,
        })
    }

    /// A resume's answer in Hermes 1.0's shape (`CanonicalSnapshot`): what runs is in `pending`; there is
    /// no `inflight` and no `queued`.
    fn snapshot(running: bool, pending: Value) -> Value {
        json!({
            "session_id": CHAT,
            "stored_session_id": STORED,
            "messages": [],
            "message_count": 0,
            "running": running,
            "authority_epoch": 3,
            "replay_epoch": "e",
            "last_sequence": 9,
            "subscription_id": "sub-1",
            "revision": 2,
            "execution_generation": 4,
            "pending": pending,
            "prompts": [],
            "info": {"title": "Notes", "model": "m", "provider": "p"},
        })
    }

    /// The phone resumes CHAT, and Hermes answers `result`: the answer as the phone gets it.
    fn resume_answer(wire: &mut Wire, result: Value) -> Value {
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":2,"method":"session.resume","params":{"session_id":CHAT}})
                .to_string(),
        );
        serde_json::from_str(&to_phone(wire, reply(2, result))).unwrap()
    }

    /// The keys of an object, sorted: what a decoder meets, and no more.
    fn keys(value: &Value) -> Vec<String> {
        let mut keys: Vec<String> = value
            .as_object()
            .expect("an object")
            .keys()
            .cloned()
            .collect();
        keys.sort();
        keys
    }

    /// A chat opened mid-turn: the running admission is listed `started`, and the phone gets the `inflight`
    /// the apps were cut from — the prompt, no text yet, streaming — and nothing of a queue.
    #[test]
    fn a_started_admission_is_the_running_turn() {
        let mut wire = canonical();
        let pending = json!([admission("started", "Summarise the notes")]);
        let out = resume_answer(&mut wire, snapshot(true, pending.clone()));
        assert_eq!(
            out["result"]["inflight"],
            json!({"user": "Summarise the notes", "assistant": "", "streaming": true})
        );
        assert_eq!(
            keys(&out["result"]["inflight"]),
            ["assistant", "streaming", "user"]
        );
        assert!(out["result"].get("queued").is_none(), "{}", out["result"]);
        // `pending` stays as it came, and so does everything else.
        assert_eq!(out["result"]["pending"], pending);
        assert_eq!(out["result"]["running"], true);
        assert_eq!(out["result"]["execution_generation"], 4);
        assert_eq!(out["result"]["info"]["title"], "Notes");
    }

    /// A prompt waiting behind the running one is listed `queued`: the phone gets it as `queued`.
    #[test]
    fn a_queued_admission_behind_the_running_one_is_the_queue() {
        let mut wire = canonical();
        let pending = json!([admission("started", "First"), admission("queued", "Second")]);
        let out = resume_answer(&mut wire, snapshot(true, pending.clone()));
        assert_eq!(
            out["result"]["inflight"],
            json!({"user": "First", "assistant": "", "streaming": true})
        );
        assert_eq!(out["result"]["queued"], json!({"user": "Second"}));
        assert_eq!(keys(&out["result"]["queued"]), ["user"]);
        assert_eq!(out["result"]["pending"], pending);
    }

    /// Between two turns a prompt can wait in the queue: the phone gets it as `queued` and no `inflight`,
    /// for all that an admission is listed: nothing runs.
    #[test]
    fn a_queued_admission_alone_is_the_queue_and_nothing_runs() {
        let mut wire = canonical();
        let out = resume_answer(
            &mut wire,
            snapshot(false, json!([admission("queued", "Next one")])),
        );
        assert_eq!(out["result"]["queued"], json!({"user": "Next one"}));
        assert!(out["result"].get("inflight").is_none(), "{}", out["result"]);
        // However the admissions read: with nothing running there is no running turn.
        let out = resume_answer(
            &mut wire,
            snapshot(false, json!([admission("started", "Left over")])),
        );
        assert!(out["result"].get("inflight").is_none(), "{}", out["result"]);
        assert!(out["result"].get("queued").is_none(), "{}", out["result"]);
    }

    /// A queued prompt on its way into the running turn is listed `started` too, and `steering`: the running
    /// turn is the first `started` that is not one, and nothing runs when there is none.
    #[test]
    fn a_steering_admission_is_not_the_running_turn() {
        let mut wire = canonical();
        let mut steering = admission("started", "And also the budget");
        steering["steering"] = json!(true);
        let out = resume_answer(
            &mut wire,
            snapshot(
                true,
                json!([steering.clone(), admission("started", "Quarterly report")]),
            ),
        );
        assert_eq!(out["result"]["inflight"]["user"], "Quarterly report");
        assert!(out["result"].get("queued").is_none(), "{}", out["result"]);
        let out = resume_answer(&mut wire, snapshot(true, json!([steering])));
        assert!(out["result"].get("inflight").is_none(), "{}", out["result"]);
    }

    /// A turn Hermes started by itself (`automation`) is marked as a machine notice, so the app reads it as
    /// the bot's own, never as a prompt bubble; an automation waiting in the queue is not the queue shown.
    #[test]
    fn an_automation_is_marked_as_a_notice() {
        let mut wire = canonical();
        let mut automation = admission("started", "The nightly report");
        automation["automation"] = json!(true);
        let out = resume_answer(&mut wire, snapshot(true, json!([automation])));
        assert_eq!(
            out["result"]["inflight"],
            json!({"user": "The nightly report", "assistant": "", "streaming": true, "display_kind": "internal_notification"})
        );
        assert_eq!(
            keys(&out["result"]["inflight"]),
            ["assistant", "display_kind", "streaming", "user"]
        );
        let mut automation = admission("queued", "Water the plants");
        automation["automation"] = json!(true);
        let out = resume_answer(
            &mut wire,
            snapshot(
                true,
                json!([admission("started", "Quarterly report"), automation]),
            ),
        );
        assert!(out["result"].get("queued").is_none(), "{}", out["result"]);
    }

    /// A `hidden` admission is text for the model that no client shows as a user bubble: the running turn is
    /// a notice without text, and a hidden one in the queue is not the queue shown.
    #[test]
    fn a_hidden_admission_shows_no_text() {
        let mut wire = canonical();
        let mut hidden = admission("started", "[goal: dismiss]");
        hidden["display_kind"] = json!("hidden");
        let out = resume_answer(&mut wire, snapshot(true, json!([hidden])));
        assert_eq!(
            out["result"]["inflight"],
            json!({"user": "", "assistant": "", "streaming": true, "display_kind": "internal_notification"})
        );
        let mut hidden = admission("queued", "[widget: open]");
        hidden["display_kind"] = json!("hidden");
        let out = resume_answer(
            &mut wire,
            snapshot(
                false,
                json!([hidden.clone(), admission("queued", "The visible one")]),
            ),
        );
        assert_eq!(out["result"]["queued"], json!({"user": "The visible one"}));
        let out = resume_answer(&mut wire, snapshot(false, json!([hidden])));
        assert!(out["result"].get("queued").is_none(), "{}", out["result"]);
    }

    /// `running: true` with no admission that says what does: the answer is left as it came (the app is
    /// taught that case), and so is one with no `pending` at all.
    #[test]
    fn a_running_chat_with_no_started_admission_is_left_as_it_came() {
        let mut wire = canonical();
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":2,"method":"session.resume","params":{"session_id":CHAT}})
                .to_string(),
        );
        let frame = reply(2, snapshot(true, json!([])));
        assert_eq!(to_phone(&mut wire, frame.clone()), frame);
        let mut none = snapshot(true, Value::Null);
        none.as_object_mut().unwrap().remove("pending");
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":3,"method":"session.resume","params":{"session_id":CHAT}})
                .to_string(),
        );
        let frame = reply(3, none);
        assert_eq!(to_phone(&mut wire, frame.clone()), frame);
    }

    /// An answer that already says what runs, as the apps were cut from, is left alone, `queued` with it; a
    /// null is as good as absent.
    #[test]
    fn an_answer_with_an_inflight_is_left_alone() {
        let mut wire = canonical();
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":2,"method":"session.resume","params":{"session_id":CHAT}})
                .to_string(),
        );
        let mut result = snapshot(
            true,
            json!([admission("started", "First"), admission("queued", "Second")]),
        );
        result["inflight"] = json!({"user": "First", "assistant": "So far", "streaming": true});
        let frame = reply(2, result);
        assert_eq!(to_phone(&mut wire, frame.clone()), frame);
        let mut result = snapshot(true, json!([admission("started", "First")]));
        result["inflight"] = Value::Null;
        result["queued"] = Value::Null;
        let out = resume_answer(&mut wire, result);
        assert_eq!(out["result"]["inflight"]["user"], "First");
        assert_eq!(
            out["result"]["queued"],
            Value::Null,
            "no queued admission: as it came"
        );
    }

    /// Only a resume's answer is read so: a `session.create`'s passes as it came, and so does a resume's
    /// answer to a request this socket never carried.
    #[test]
    fn an_answer_to_another_method_is_left_alone() {
        let mut wire = canonical();
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":7,"method":"session.create","params":{"source":"karga"}})
                .to_string(),
        );
        let frame = reply(
            7,
            snapshot(
                true,
                json!([admission("started", "First"), admission("queued", "Second")]),
            ),
        );
        assert_eq!(to_phone(&mut wire, frame.clone()), frame);
        let frame = reply(99, snapshot(true, json!([admission("started", "First")])));
        assert_eq!(to_phone(&mut wire, frame.clone()), frame);
    }

    /// On the legacy wire the answer is the apps' own already: byte for byte.
    #[test]
    fn on_the_legacy_wire_a_resume_s_answer_passes_byte_for_byte() {
        let mut wire = Wire::new(Shared::in_memory());
        to_phone(&mut wire, READY_LEGACY.to_owned());
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":2,"method":"session.resume","params":{"session_id":CHAT}})
                .to_string(),
        );
        let frame = reply(
            2,
            snapshot(
                true,
                json!([admission("started", "First"), admission("queued", "Second")]),
            ),
        );
        assert_eq!(to_phone(&mut wire, frame.clone()), frame);
    }

    /// A `session.activate` goes up as a resume, and its answer is read as one's here too.
    #[test]
    fn a_session_activate_s_answer_says_what_runs() {
        let mut wire = canonical();
        rewritten(wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":5,"method":"session.activate","params":{"session_id":CHAT}}).to_string(),
        ));
        let out: Value = serde_json::from_str(&to_phone(
            &mut wire,
            reply(
                5,
                snapshot(
                    true,
                    json!([
                        admission("started", "Quarterly report"),
                        admission("queued", "Second")
                    ]),
                ),
            ),
        ))
        .unwrap();
        assert_eq!(out["result"]["inflight"]["user"], "Quarterly report");
        assert_eq!(out["result"]["queued"], json!({"user": "Second"}));
    }

    // ── BL-03: a question that waits is on screen after a reload or a reconnect ──────────────────

    /// One prompt as Hermes 1.0 lists it in a resume's `prompts` (`CanonicalPendingPrompt`), at generation 4
    /// in CHAT: an approval or a clarify, as its live event carries it.
    fn listed(kind: &str, id: &str) -> Value {
        match kind {
            "clarify" => {
                json!({"kind":"clarify","prompt_id":id,"execution_generation":4,"question":"Which?","choices":["a","b"],"multi_select":false})
            }
            _ => {
                json!({"kind":"approval","prompt_id":id,"execution_generation":4,"command":"ls","description":"List the folder","choices":["once","deny"]})
            }
        }
    }

    /// The phone's card for prompt `id` of that kind, as a resume or a replay lists it: an `open_requests`
    /// entry in the shape a live prompt's request has.
    fn entry(kind: &str, id: &str) -> Value {
        match kind {
            "clarify" => {
                json!({"id":format!("karga-prompt-{id}"),"method":"clarify","params":{"session_id":CHAT,"questions":[{"qid":id,"question":"Which?","choices":["a","b"],"multi_select":false}]}})
            }
            _ => {
                json!({"id":format!("karga-prompt-{id}"),"method":"approval","params":{"session_id":CHAT,"request_id":id,"command":"ls","description":"List the folder","choices":["once","deny"]}})
            }
        }
    }

    /// A resume's answer with these prompts waiting and `open_requests` as Hermes sent it.
    fn resumable(prompts: Value, open_requests: Value) -> Value {
        let mut result = snapshot(true, json!([]));
        result["prompts"] = prompts;
        result["open_requests"] = open_requests;
        result
    }

    /// The phone replays CHAT's events, and Hermes answers `result`: the answer as the phone gets it.
    fn replay_answer(wire: &mut Wire, result: Value) -> Value {
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":3,"method":"session.events.since","params":{"session_id":CHAT,"last_seen":0}}).to_string(),
        );
        serde_json::from_str(&to_phone(wire, reply(3, result))).unwrap()
    }

    /// One recorded event as a replay lists them: an event frame's `params` (`gateway/session_events.py`,
    /// `publish`).
    fn recorded(kind: &str, payload: Value, seq: i64) -> Value {
        json!({"type":kind,"session_id":CHAT,"execution_generation":4,"replay_epoch":"e","seq":seq,"payload":payload})
    }

    /// A replay's answer with these events and no open request of Hermes' own.
    fn replayed(events: Value) -> Value {
        json!({"events":events,"latest_seq":9,"truncated":false,"count":events.as_array().map(Vec::len).unwrap_or(0),"epoch":"e","open_requests":[]})
    }

    /// A server with `default` and `ops`, as two wires over one ledger share it.
    fn two_bots_shared() -> Shared {
        let roster = crate::bots::Roster::new("default");
        roster.learn(&[("ops".to_owned(), true)]);
        Shared::in_memory_with(roster)
    }

    /// The probe: a resume with one `prompts` entry reaches the phone with one `open_requests` entry, in the
    /// shape and under the id a live prompt gets; both kinds. Each is in the ledger at its generation and
    /// counts as asked here: its settling reaches the phone.
    #[test]
    fn a_resume_lists_the_prompts_that_wait_as_open_requests() {
        let mut wire = canonical();
        let out = resume_answer(
            &mut wire,
            resumable(json!([listed("approval", "pr-1")]), json!([])),
        );
        assert_eq!(
            out["result"]["open_requests"],
            json!([entry("approval", "pr-1")])
        );
        assert_eq!(
            wire.shared.prompts.get("pr-1"),
            Some(OpenPrompt {
                session: CHAT.to_owned(),
                generation: 4,
                kind: Kind::Approval,
                bot: None,
                jobs: vec![],
            })
        );
        assert_eq!(
            wire.on_hermes_frame(settled("approval", "pr-1")),
            FromHermes::ToPhone(
                json!({"jsonrpc":"2.0","method":"event","params":{"type":"request.cancel","session_id":CHAT,"payload":{"id":"karga-prompt-pr-1","method":"approval","reason":"resolved"}}}).to_string()
            ),
            "the card was asked here: its settling reaches the phone"
        );
        let out = resume_answer(
            &mut wire,
            resumable(json!([listed("clarify", "pr-2")]), json!([])),
        );
        assert_eq!(
            out["result"]["open_requests"],
            json!([entry("clarify", "pr-2")])
        );
        assert_eq!(
            wire.shared.prompts.get("pr-2").map(|prompt| prompt.kind),
            Some(Kind::Clarify)
        );
        assert_eq!(
            wire.on_hermes_frame(settled("clarify", "pr-2")),
            FromHermes::ToPhone(
                json!({"jsonrpc":"2.0","method":"event","params":{"type":"request.cancel","session_id":CHAT,"payload":{"id":"karga-prompt-pr-2","method":"clarify","reason":"resolved"}}}).to_string()
            )
        );
    }

    /// Hermes' own `srq-` entries come first and are not touched; `open_requests` is made when it is null or
    /// absent, and only when there is something to add. A `session.activate`'s answer is read as a resume's.
    #[test]
    fn an_srq_entry_comes_first_untouched_and_a_null_open_requests_is_made() {
        let mut wire = canonical();
        let srq = json!({"id":"srq-000000000000000000000000","method":"sudo","params":{"session_id":CHAT,"request_id":"srq-000000000000000000000000","command":"ls"}});
        let out = resume_answer(
            &mut wire,
            resumable(json!([listed("approval", "pr-1")]), json!([srq])),
        );
        assert_eq!(
            out["result"]["open_requests"],
            json!([srq, entry("approval", "pr-1")])
        );
        // A null is as good as absent.
        let out = resume_answer(
            &mut wire,
            resumable(json!([listed("approval", "pr-1")]), Value::Null),
        );
        assert_eq!(
            out["result"]["open_requests"],
            json!([entry("approval", "pr-1")])
        );
        // Nothing waiting: a null stays null.
        let out = resume_answer(&mut wire, resumable(json!([]), Value::Null));
        assert_eq!(out["result"]["open_requests"], Value::Null);
        // Nothing waiting and nothing there: the answer is not touched.
        let mut none = resumable(json!([]), Value::Null);
        none.as_object_mut().unwrap().remove("open_requests");
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":2,"method":"session.resume","params":{"session_id":CHAT}})
                .to_string(),
        );
        let frame = reply(2, none);
        assert_eq!(to_phone(&mut wire, frame.clone()), frame);
        // A `session.activate` goes up as a resume; its answer is read as one's here too.
        rewritten(wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":5,"method":"session.activate","params":{"session_id":CHAT}}).to_string(),
        ));
        let out: Value = serde_json::from_str(&to_phone(
            &mut wire,
            reply(5, resumable(json!([listed("clarify", "pr-2")]), json!([]))),
        ))
        .unwrap();
        assert_eq!(
            out["result"]["open_requests"],
            json!([entry("clarify", "pr-2")])
        );
    }

    /// Only a resume's and a replay's answers are listed from: another method's, with prompts listed, passes
    /// as it came.
    #[test]
    fn an_answer_to_another_method_lists_nothing() {
        let mut wire = canonical();
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":7,"method":"session.create","params":{"source":"karga"}})
                .to_string(),
        );
        let frame = reply(7, resumable(json!([listed("approval", "pr-1")]), json!([])));
        assert_eq!(to_phone(&mut wire, frame.clone()), frame);
        assert_eq!(wire.cards.get("pr-1"), None, "no card was asked here");
    }

    /// A prompt this socket asked already, by a live event or an earlier resume, is listed again — the phone
    /// keys its card by id — and nothing is doubled in the ledger.
    #[test]
    fn a_prompt_asked_already_is_listed_again_and_nothing_is_doubled() {
        let mut wire = canonical();
        let out = resume_answer(
            &mut wire,
            resumable(json!([listed("clarify", "pr-1")]), json!([])),
        );
        assert_eq!(
            out["result"]["open_requests"],
            json!([entry("clarify", "pr-1")])
        );
        let out = resume_answer(
            &mut wire,
            resumable(
                json!([listed("clarify", "pr-1"), listed("approval", "pr-2")]),
                json!([]),
            ),
        );
        assert_eq!(
            out["result"]["open_requests"],
            json!([entry("clarify", "pr-1"), entry("approval", "pr-2")]),
            "once each, whatever came before"
        );
        assert_eq!(wire.shared.prompts.len(), 2);
        assert_eq!(wire.cards.get("pr-1"), Some(&Card::Up));
        // Asked live as well, in between: still one, and still the card the settling takes down.
        ask(&mut wire, "clarify", "pr-1");
        let out = resume_answer(
            &mut wire,
            resumable(json!([listed("clarify", "pr-1")]), json!([])),
        );
        assert_eq!(
            out["result"]["open_requests"],
            json!([entry("clarify", "pr-1")])
        );
        assert_eq!(wire.shared.prompts.len(), 2);
        assert!(matches!(
            wire.on_hermes_frame(settled("clarify", "pr-1")),
            FromHermes::ToPhone(_)
        ));
    }

    /// A prompt this phone answered a moment ago and that the resume still lists (it was on its way) is not
    /// listed again: the app takes that card down itself. An answer Hermes refuses for good is not an
    /// answer: the card is up again, and listed. The mark goes when the prompt settles.
    #[test]
    fn a_prompt_answered_here_a_moment_ago_is_not_listed_again() {
        let mut wire = canonical();
        ask(&mut wire, "clarify", "pr-1");
        let sent = rewritten(wire.on_phone_frame(
            response("karga-prompt-pr-1", json!({"answers": {"pr-1": "a"}})).to_string(),
        ));
        assert_eq!(wire.cards.get("pr-1"), Some(&Card::Answered));
        let out = resume_answer(
            &mut wire,
            resumable(json!([listed("clarify", "pr-1")]), json!([])),
        );
        assert_eq!(
            out["result"]["open_requests"],
            json!([]),
            "{}",
            out["result"]
        );
        // Refused for good: the card is up again, and listed.
        wire.on_hermes_frame(
            json!({"jsonrpc":"2.0","id":sent["id"],"error":{"code":4001,"message":"storage_unavailable","data":{"reason":"storage_unavailable"}}}).to_string(),
        );
        assert_eq!(wire.cards.get("pr-1"), Some(&Card::Up));
        let out = resume_answer(
            &mut wire,
            resumable(json!([listed("clarify", "pr-1")]), json!([])),
        );
        assert_eq!(
            out["result"]["open_requests"],
            json!([entry("clarify", "pr-1")])
        );
        // The same for an approval the app answers its own way, `approval.respond`.
        ask(&mut wire, "approval", "pr-2");
        rewritten(wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"session_id":CHAT,"request_id":"pr-2","choice":"once"}}).to_string(),
        ));
        assert_eq!(wire.cards.get("pr-2"), Some(&Card::Answered));
        let out = resume_answer(
            &mut wire,
            resumable(json!([listed("approval", "pr-2")]), json!([])),
        );
        assert_eq!(out["result"]["open_requests"], json!([]));
        wire.on_hermes_frame(
            json!({"jsonrpc":"2.0","id":9,"error":{"code":4001,"message":"storage_unavailable","data":{"reason":"storage_unavailable"}}}).to_string(),
        );
        let out = resume_answer(
            &mut wire,
            resumable(json!([listed("approval", "pr-2")]), json!([])),
        );
        assert_eq!(
            out["result"]["open_requests"],
            json!([entry("approval", "pr-2")])
        );
        // Answered and taken: the mark stays while the prompt waits, for a resume on its way; it goes when
        // the prompt settles, and no cancel follows an answer this phone gave.
        ask(&mut wire, "clarify", "pr-3");
        rewritten(wire.on_phone_frame(
            response("karga-prompt-pr-3", json!({"answers": {"pr-3": "a"}})).to_string(),
        ));
        assert_eq!(wire.cards.get("pr-3"), Some(&Card::Answered));
        assert_eq!(
            wire.on_hermes_frame(settled("clarify", "pr-3")),
            FromHermes::Dropped
        );
        assert_eq!(
            wire.cards.get("pr-3"),
            None,
            "the mark went with the prompt"
        );
    }

    /// The answer to a card a resume listed reaches the right bot on a socket that never saw the event: the
    /// ledger keeps the chat's bot from the socket that did. A prompt the new socket lists counts as asked
    /// there: its settling reaches the phone.
    #[test]
    fn an_answer_to_a_listed_card_reaches_the_right_bot_on_a_new_socket() {
        let shared = two_bots_shared();
        let mut first = Wire::new(shared.clone());
        to_phone(&mut first, READY_CANONICAL.to_owned());
        opened_in_ops(&mut first);
        ask(&mut first, "clarify", "pr-1");
        ask(&mut first, "clarify", "pr-2");
        drop(first);
        let mut second = Wire::new(shared.clone());
        to_phone(&mut second, READY_CANONICAL.to_owned());
        let out = resume_answer(
            &mut second,
            resumable(
                json!([listed("clarify", "pr-1"), listed("clarify", "pr-2")]),
                json!([]),
            ),
        );
        assert_eq!(
            out["result"]["open_requests"],
            json!([entry("clarify", "pr-1"), entry("clarify", "pr-2")])
        );
        // Settled elsewhere: the phone hears of it on this socket.
        assert!(matches!(
            second.on_hermes_frame(settled("clarify", "pr-2")),
            FromHermes::ToPhone(_)
        ));
        // Answered here: with the bot the chat is in, though this socket never heard it.
        let out = rewritten(second.on_phone_frame(
            response("karga-prompt-pr-1", json!({"answers": {"pr-1": "a"}})).to_string(),
        ));
        assert_eq!(
            out["params"],
            json!({"session_id":CHAT,"execution_generation":4,"prompt_id":"pr-1","answer":"a","profile":"ops"})
        );
    }

    /// A replay's raw events: a prompt opened and not settled later in the list is listed as a resume lists
    /// it, with the generation from the event or its payload; one settled in the list leaves the ledger and
    /// this socket's marks. The events themselves are not changed.
    #[test]
    fn a_replay_lists_the_prompts_it_opens_and_settles_the_ones_it_settles() {
        let mut wire = canonical();
        // Asked live, so the ledger and this socket know it; the replay will settle it.
        ask(&mut wire, "clarify", "pr-2");
        // The generation on the payload alone, for one.
        let mut on_payload = recorded(
            "clarify.request",
            json!({"kind":"clarify","prompt_id":"pr-4","execution_generation":6,"question":"Which?","choices":["a"],"multi_select":true}),
            5,
        );
        on_payload
            .as_object_mut()
            .unwrap()
            .remove("execution_generation");
        let events = json!([
            recorded(
                "clarify.request",
                json!({"kind":"clarify","prompt_id":"pr-1","execution_generation":4,"question":"Which?","choices":["a","b"],"multi_select":false}),
                1
            ),
            recorded(
                "clarify.request",
                json!({"kind":"clarify","prompt_id":"pr-2","execution_generation":4,"question":"Which?","choices":["a"],"multi_select":false}),
                2
            ),
            recorded(
                "clarify.settled",
                json!({"prompt_id":"pr-2","execution_generation":4}),
                3
            ),
            recorded(
                "approval.request",
                json!({"kind":"approval","prompt_id":"pr-3","command":"ls","choices":["once","deny"]}),
                4
            ),
            on_payload,
            recorded("message.delta", json!({"text":"x"}), 6),
        ]);
        let out = replay_answer(&mut wire, replayed(events.clone()));
        assert_eq!(
            out["result"]["open_requests"],
            json!([
                entry("clarify", "pr-1"),
                // What the event carried, and nothing more: this one said no description.
                json!({"id":"karga-prompt-pr-3","method":"approval","params":{"session_id":CHAT,"request_id":"pr-3","command":"ls","choices":["once","deny"]}}),
                json!({"id":"karga-prompt-pr-4","method":"clarify","params":{"session_id":CHAT,"questions":[{"qid":"pr-4","question":"Which?","choices":["a"],"multi_select":true}]}})
            ]),
            "opened and never settled, in order"
        );
        assert_eq!(out["result"]["events"], events, "the replay is not changed");
        assert!(
            wire.shared.prompts.get("pr-2").is_none(),
            "settled in the replay: out of the ledger"
        );
        assert_eq!(wire.cards.get("pr-2"), None, "and its mark on this socket");
        assert_eq!(
            wire.shared
                .prompts
                .get("pr-3")
                .map(|prompt| (prompt.kind, prompt.generation)),
            Some((Kind::Approval, 4)),
            "the event's generation"
        );
        assert_eq!(
            wire.shared
                .prompts
                .get("pr-4")
                .map(|prompt| prompt.generation),
            Some(6),
            "the payload's"
        );
        assert_eq!(
            wire.cards.get("pr-3"),
            Some(&Card::Up),
            "asked here by the listing"
        );
        assert!(matches!(
            wire.on_hermes_frame(settled("approval", "pr-3")),
            FromHermes::ToPhone(_)
        ));
        // Settled alone: a prompt this socket asked live leaves too, with its mark, and nothing is listed.
        ask(&mut wire, "clarify", "pr-9");
        let out = replay_answer(
            &mut wire,
            replayed(json!([recorded(
                "clarify.settled",
                json!({"prompt_id":"pr-9"}),
                7
            )])),
        );
        assert_eq!(out["result"]["open_requests"], json!([]));
        assert!(wire.shared.prompts.get("pr-9").is_none());
        assert_eq!(wire.cards.get("pr-9"), None);
    }

    /// The card's `timeout_s` is what Hermes says is left, rounded down; without that, the timeout the prompt
    /// was asked with. A null on a field the card copies is as good as absent: the phone's models read none.
    #[test]
    fn a_listed_cards_timeout_is_the_time_left_and_a_null_field_is_left_out() {
        let mut wire = canonical();
        let mut left = listed("approval", "pr-1");
        left["remaining_s"] = json!(41.7);
        left["timeout_s"] = json!(120);
        let mut plain = listed("approval", "pr-2");
        plain["timeout_s"] = json!(120);
        let mut bare = listed("approval", "pr-3");
        bare["command"] = Value::Null;
        bare["description"] = Value::Null;
        bare["edit"] = Value::Null;
        bare["timeout_s"] = Value::Null;
        let out = resume_answer(&mut wire, resumable(json!([left, plain, bare]), json!([])));
        let open = out["result"]["open_requests"].as_array().unwrap();
        assert_eq!(open[0]["params"]["timeout_s"], 41, "{}", open[0]);
        assert_eq!(open[1]["params"]["timeout_s"], 120);
        assert!(open[2]["params"].get("timeout_s").is_none(), "{}", open[2]);
        assert!(open[2]["params"].get("command").is_none());
        assert_eq!(
            keys(&open[2]["params"]),
            ["choices", "request_id", "session_id"]
        );
    }

    /// On the legacy wire the answer is the apps' own already: byte for byte, a resume's and a replay's, and
    /// no card is asked here.
    #[test]
    fn on_the_legacy_wire_a_resume_and_a_replay_pass_byte_for_byte() {
        let mut wire = Wire::new(Shared::in_memory());
        to_phone(&mut wire, READY_LEGACY.to_owned());
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":2,"method":"session.resume","params":{"session_id":CHAT}})
                .to_string(),
        );
        let frame = reply(2, resumable(json!([listed("approval", "pr-1")]), json!([])));
        assert_eq!(to_phone(&mut wire, frame.clone()), frame);
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":3,"method":"session.events.since","params":{"session_id":CHAT,"last_seen":0}}).to_string(),
        );
        let frame = reply(
            3,
            replayed(json!([recorded(
                "clarify.request",
                json!({"kind":"clarify","prompt_id":"pr-2","question":"Which?","choices":["a"]}),
                1
            )])),
        );
        assert_eq!(to_phone(&mut wire, frame.clone()), frame);
        assert_eq!(wire.cards.get("pr-1"), None);
        assert_eq!(wire.cards.get("pr-2"), None);
    }

    // ── BL-11: a message is sent once, whatever the connection does ──────────────────────────────

    /// `prompt.submit` as the phone sends it to retry a send whose answer was lost: the same
    /// `submission_id` each time, and what else it carries.
    fn resubmitted(id: i64) -> String {
        json!({"jsonrpc":"2.0","id":id,"method":"prompt.submit","params":{"session_id":CHAT,"text":"hi","profile":"ops","title_preview":"hi","submission_id":"phone-1"}}).to_string()
    }

    /// On the legacy wire, whose contract refuses a key it does not know, the `submission_id` is removed
    /// from a `prompt.submit` and nothing else changes. Before `gateway.ready` a frame passes as it came, as
    /// before; so does a frame of another method, and a `prompt.submit` without the key.
    #[test]
    fn on_the_legacy_wire_a_submission_id_is_removed_and_nothing_else_is() {
        let mut wire = Wire::new(Shared::in_memory());
        // Before the gateway said which it is: as it came.
        assert_eq!(wire.on_phone_frame(resubmitted(8)), Verdict::Forward);
        to_phone(&mut wire, READY_LEGACY.to_owned());
        let out = rewritten(wire.on_phone_frame(resubmitted(8)));
        assert_eq!(
            out,
            json!({"jsonrpc":"2.0","id":8,"method":"prompt.submit","params":{"session_id":CHAT,"text":"hi","profile":"ops","title_preview":"hi"}})
        );
        // A null one is a key that contract refuses all the same.
        let null_id = json!({"jsonrpc":"2.0","id":9,"method":"prompt.submit","params":{"session_id":CHAT,"text":"hi","submission_id":null}}).to_string();
        let out = rewritten(wire.on_phone_frame(null_id));
        assert_eq!(out["params"], json!({"session_id":CHAT,"text":"hi"}));
        // Without the key: byte for byte, as every other frame.
        let plain = json!({"jsonrpc":"2.0","id":10,"method":"prompt.submit","params":{"session_id":CHAT,"text":"hi"}}).to_string();
        assert_eq!(wire.on_phone_frame(plain), Verdict::Forward);
        let create = json!({"jsonrpc":"2.0","id":11,"method":"session.create","params":{"source":"karga","submission_id":"x"}}).to_string();
        assert_eq!(
            wire.on_phone_frame(create),
            Verdict::Forward,
            "only prompt.submit's key goes"
        );
    }

    /// On the canonical wire the phone's own `submission_id` is kept byte for byte, the first time and on
    /// every retry: Hermes answers a repeat of it with the same admission.
    #[test]
    fn on_the_canonical_wire_the_phones_own_submission_id_is_kept_byte_for_byte() {
        let mut wire = canonical();
        assert_eq!(wire.on_phone_frame(resubmitted(8)), Verdict::Forward);
        assert_eq!(
            wire.on_phone_frame(resubmitted(9)),
            Verdict::Forward,
            "the retry, under the same id: as it came too"
        );
    }

    /// A `prompt.submit` sent again under the phone's `submission_id` is answered with the same admission, by
    /// then `started`, `queued`, `terminal` or `unknown` (`AdmissionStatus`; `outcome` says how a terminal one
    /// ended). The answer reads as the first one did — `started` is `streaming`, `queued` by what the chat
    /// last said — and a word the apps cannot decode reads as `queued`; Hermes' own word is beside as
    /// `admission`, on every answer. An answer without a status is not touched.
    #[test]
    fn a_repeated_submissions_answers_read_as_the_first_answer_did() {
        let mut wire = canonical();
        let ask = |wire: &mut Wire, id: i64| {
            assert_eq!(wire.on_phone_frame(resubmitted(id)), Verdict::Forward);
        };
        let answered = |wire: &mut Wire, id: i64, admitted: Value| -> Value {
            let frame = json!({"jsonrpc":"2.0","id":id,"result":admitted}).to_string();
            serde_json::from_str(&to_phone(wire, frame)).unwrap()
        };
        let admitted = |status: &str, outcome: Value| json!({"admission_id":"adm-1","ref":{"profile_id":"ops","session_id":CHAT},"sequence":1,"status":status,"outcome":outcome,"authority_epoch":3,"execution_generation":1});
        // The chat is idle: Hermes said so when it was opened, in `ops`.
        wire.on_phone_frame(
            json!({"jsonrpc":"2.0","id":7,"method":"session.create","params":{"source":"karga","profile":"ops"}}).to_string(),
        );
        wire.on_hermes_frame(
            json!({"jsonrpc":"2.0","id":7,"result":{"session_id":CHAT,"stored_session_id":STORED,"execution_generation":1,"running":false,"info":{"title":null}}}).to_string(),
        );
        // The first send: admitted, and started at once.
        ask(&mut wire, 8);
        let out = answered(&mut wire, 8, admitted("started", Value::Null));
        assert_eq!(
            out["result"],
            json!({"admission_id":"adm-1","ref":{"profile_id":"ops","session_id":CHAT},"sequence":1,"status":"streaming","outcome":null,"authority_epoch":3,"execution_generation":1,"admission":"started"}),
            "the word the apps read, with Hermes' beside; everything else as it came"
        );
        // The answer was lost; the phone sends it again while the turn runs: the same admission, still started.
        ask(&mut wire, 9);
        let out = answered(&mut wire, 9, admitted("started", Value::Null));
        assert_eq!(out["result"]["status"], "streaming");
        assert_eq!(out["result"]["admission"], "started");
        assert_eq!(out["result"]["admission_id"], "adm-1");
        // Hermes says the chat runs: a queued repeat waits, as on the apps' wire, with the word beside.
        to_phone(
            &mut wire,
            event(
                "session.info",
                json!({"stored_session_id": CHAT, "running": true}),
            ),
        );
        ask(&mut wire, 10);
        let out = answered(&mut wire, 10, admitted("queued", Value::Null));
        assert_eq!(out["result"]["status"], "queued");
        assert_eq!(out["result"]["admission"], "queued");
        // The turn ended elsewhere, and the phone's retry comes back terminal with how it ended; a turn
        // lost across a restart comes back unknown. The apps can decode neither word: it waits, and the
        // word beside says which, `outcome` and all as it came.
        ask(&mut wire, 11);
        let out = answered(&mut wire, 11, admitted("terminal", json!("completed")));
        assert_eq!(
            out["result"],
            json!({"admission_id":"adm-1","ref":{"profile_id":"ops","session_id":CHAT},"sequence":1,"status":"queued","outcome":"completed","authority_epoch":3,"execution_generation":1,"admission":"terminal"})
        );
        ask(&mut wire, 12);
        let out = answered(&mut wire, 12, admitted("unknown", Value::Null));
        assert_eq!(out["result"]["status"], "queued");
        assert_eq!(out["result"]["admission"], "unknown");
        // A word of Hermes' the apps never knew at all: the same.
        ask(&mut wire, 13);
        let out = answered(&mut wire, 13, json!({"status": "cancelled"}));
        assert_eq!(
            out["result"],
            json!({"status":"queued","admission":"cancelled"})
        );
        // The words the apps do know, though Hermes 1.0 says none of them: kept, the word beside.
        ask(&mut wire, 14);
        let out = answered(&mut wire, 14, json!({"status": "steered"}));
        assert_eq!(
            out["result"],
            json!({"status":"steered","admission":"steered"})
        );
        // An answer with no status at all (the typed-stop-phrase reply): as it came.
        ask(&mut wire, 15);
        let frame =
            json!({"jsonrpc":"2.0","id":15,"result":{"voice_stopped":true,"user_row_id":7}})
                .to_string();
        assert_eq!(to_phone(&mut wire, frame.clone()), frame);
    }

    // ── BL-60: several scheduled jobs in one approval can be allowed ─────────────────────────────

    #[test]
    fn a_job_whose_short_name_stands_in_the_text_by_accident_is_listed() {
        let mut wire = canonical();
        let jobs = json!([{"index":1,"name":"a","summary":"runs a script"},{"index":2,"name":"job","summary":""}]);
        let card: Value = serde_json::from_str(&to_phone(&mut wire, schedule_card("pr-1", jobs, "Schedule these 2 jobs:"))).unwrap();
        assert_eq!(card["params"]["description"], "Schedule these 2 jobs:\n\n1. a: runs a script\n2. job");
    }

    /// A batched schedule card as Hermes 1.1.0 asks it (`tools/cronjob_turn_proposals.py`, `_ask`;
    /// `gateway/session_pending_controls.py`, `register`): `approval_kind` and `jobs`, one row per job, at
    /// generation 4 in CHAT, with the description given.
    fn schedule_card(id: &str, jobs: Value, description: &str) -> String {
        event(
            "approval.request",
            json!({"kind":"approval","prompt_id":id,"execution_generation":4,"approval_kind":"schedule","command":"<cronjob_manage> (schedule \"Backup\")","description":description,"choices":["once","deny","session","always"],"jobs":jobs,"why":"You asked for these in this chat."}),
        )
    }

    /// Two jobs as Hermes lists them: the summary is its own `_summary` of the job.
    fn two_jobs() -> Value {
        json!([
            {"index":1,"name":"Backup","summary":"\"Backup\" (daily 09:00): copy the folder"},
            {"index":2,"name":"Report","summary":"\"Report\" (weekly Mon 09:00): write the report"}
        ])
    }

    /// The description of a card that said nothing of a job by name, with the two jobs listed.
    const TWO_LISTED: &str = "Schedule these 2 jobs:\n\n1. Backup: \"Backup\" (daily 09:00): copy the folder\n2. Report: \"Report\" (weekly Mon 09:00): write the report";

    /// The card the phone gets lists the jobs by name and summary, and carries neither `jobs`, `why` nor
    /// `approval_kind`; an allow names every job in `include`, by both ways an answer goes up; a deny takes
    /// none, and a card without jobs never gets the key.
    #[test]
    fn an_allow_of_a_schedule_card_names_its_jobs_and_a_deny_or_a_card_without_jobs_names_none() {
        let mut wire = canonical();
        // By method, as the app answers an approval.
        let card: Value =
            serde_json::from_str(&to_phone(&mut wire, schedule_card("pr-1", two_jobs(), "Schedule these 2 jobs:")))
                .unwrap();
        assert_eq!(
            card["params"]["description"], TWO_LISTED,
            "the jobs are listed, one line each, after an empty line"
        );
        for kept in ["jobs", "why", "approval_kind"] {
            assert!(
                card["params"].get(kept).is_none(),
                "{kept} stays between Hermes and karga-core"
            );
        }
        assert_eq!(
            wire.shared.prompts.get("pr-1").map(|prompt| prompt.jobs),
            Some(vec![1, 2]),
            "the ledger keeps the indices alone"
        );
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"request_id":"pr-1","choice":"once"}}).to_string()));
        assert_eq!(
            out["params"],
            json!({"session_id":CHAT,"execution_generation":4,"prompt_id":"pr-1","choice":"once","include":[1,2]}),
            "an allow by method names every job"
        );
        // By response frame.
        to_phone(&mut wire, schedule_card("pr-2", two_jobs(), "Schedule these 2 jobs:"));
        let out = rewritten(wire.on_phone_frame(response("karga-prompt-pr-2", json!({"choice":"session"}))));
        assert_eq!(
            out["params"],
            json!({"session_id":CHAT,"execution_generation":4,"prompt_id":"pr-2","choice":"session","include":[1,2]}),
            "an allow by response frame names every job"
        );
        // A deny takes none, by both ways; so does no choice at all, which is a deny.
        to_phone(&mut wire, schedule_card("pr-3", two_jobs(), "Schedule these 2 jobs:"));
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":10,"method":"approval.respond","params":{"request_id":"pr-3","choice":"deny"}}).to_string()));
        assert_eq!(
            out["params"],
            json!({"session_id":CHAT,"execution_generation":4,"prompt_id":"pr-3","choice":"deny"}),
            "a deny by method"
        );
        to_phone(&mut wire, schedule_card("pr-4", two_jobs(), "Schedule these 2 jobs:"));
        let out = rewritten(wire.on_phone_frame(response("karga-prompt-pr-4", json!({"choice":""}))));
        assert_eq!(
            out["params"],
            json!({"session_id":CHAT,"execution_generation":4,"prompt_id":"pr-4","choice":"deny"}),
            "a deny by response frame"
        );
        // A card without jobs never gets the key, by both ways.
        ask(&mut wire, "approval", "pr-5");
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":11,"method":"approval.respond","params":{"request_id":"pr-5","choice":"once"}}).to_string()));
        assert_eq!(
            out["params"],
            json!({"session_id":CHAT,"execution_generation":4,"prompt_id":"pr-5","choice":"once"}),
            "a card without jobs, by method"
        );
        ask(&mut wire, "approval", "pr-6");
        let out = rewritten(wire.on_phone_frame(response("karga-prompt-pr-6", json!({"choice":"once"}))));
        assert_eq!(
            out["params"],
            json!({"session_id":CHAT,"execution_generation":4,"prompt_id":"pr-6","choice":"once"}),
            "a card without jobs, by response frame"
        );
    }

    /// A schedule card that waited when the chat was opened, or when the socket came back, is listed with
    /// its jobs too: from a resume's `prompts` and from a replay's events; and an answer names them.
    #[test]
    fn a_schedule_card_is_listed_with_its_jobs_from_a_resume_and_from_a_replay() {
        let mut wire = canonical();
        let mut waiting = listed("approval", "pr-1");
        waiting["approval_kind"] = json!("schedule");
        waiting["description"] = json!("Schedule these 2 jobs:");
        waiting["jobs"] = two_jobs();
        let out = resume_answer(&mut wire, resumable(json!([waiting]), json!([])));
        let open = &out["result"]["open_requests"][0];
        assert_eq!(open["params"]["description"], TWO_LISTED, "from a resume");
        assert!(open["params"].get("jobs").is_none());
        assert_eq!(
            wire.shared.prompts.get("pr-1").map(|prompt| prompt.jobs),
            Some(vec![1, 2]),
            "the listing fills the ledger"
        );
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"request_id":"pr-1","choice":"always"}}).to_string()));
        assert_eq!(out["params"]["include"], json!([1, 2]), "answered from the listing");
        // From a replay's events.
        let mut asked = listed("approval", "pr-2");
        asked["approval_kind"] = json!("schedule");
        asked["description"] = json!("Schedule these 2 jobs:");
        asked["jobs"] = two_jobs();
        let out = replay_answer(&mut wire, replayed(json!([recorded("approval.request", asked, 1)])));
        let open = &out["result"]["open_requests"][0];
        assert_eq!(open["params"]["description"], TWO_LISTED, "from a replay");
        assert_eq!(
            wire.shared.prompts.get("pr-2").map(|prompt| prompt.jobs),
            Some(vec![1, 2]),
            "the replay fills the ledger"
        );
        let out = rewritten(wire.on_phone_frame(response("karga-prompt-pr-2", json!({"choice":"once"}))));
        assert_eq!(out["params"]["include"], json!([1, 2]), "answered from the replay");
    }

    /// A row with no integer index or no name cannot be shown, so it is neither listed nor included: nobody
    /// may allow a job the card did not show. A row whose summary is empty is named alone. A card none of
    /// whose rows can be read comes as it was, and its allow goes up without `include`, for Hermes to refuse
    /// as it did before.
    #[test]
    fn an_unreadable_row_is_neither_shown_nor_included() {
        let mut wire = canonical();
        let jobs = json!([
            {"index":1,"name":"Backup","summary":""},
            {"index":"2","name":"Report","summary":"a string for an index"},
            {"index":3,"name":null,"summary":"no name"},
            {"name":"NoIndex","summary":"no index"},
            {"index":5,"summary":"no name key"},
            {"index":6,"name":7,"summary":"a number for a name"}
        ]);
        let card: Value =
            serde_json::from_str(&to_phone(&mut wire, schedule_card("pr-1", jobs, "Schedule these jobs:")))
                .unwrap();
        assert_eq!(
            card["params"]["description"],
            "Schedule these jobs:\n\n1. Backup",
            "the readable row alone, by name"
        );
        assert_eq!(
            wire.shared.prompts.get("pr-1").map(|prompt| prompt.jobs),
            Some(vec![1])
        );
        let out = rewritten(wire.on_phone_frame(response("karga-prompt-pr-1", json!({"choice":"once"}))));
        assert_eq!(out["params"]["include"], json!([1]), "only the row that was shown");
        // None readable: the card as it came, and no `include`.
        let card: Value = serde_json::from_str(&to_phone(
            &mut wire,
            schedule_card("pr-2", json!([{"index":"1","name":"X"},{"index":2}]), "Schedule these jobs:"),
        ))
        .unwrap();
        assert_eq!(card["params"]["description"], "Schedule these jobs:", "as it came");
        assert_eq!(
            wire.shared.prompts.get("pr-2").map(|prompt| prompt.jobs),
            Some(vec![])
        );
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"request_id":"pr-2","choice":"once"}}).to_string()));
        assert_eq!(
            out["params"],
            json!({"session_id":CHAT,"execution_generation":4,"prompt_id":"pr-2","choice":"once"}),
            "no include: Hermes refuses the allow, as before"
        );
    }

    /// Hermes' own turn-end card names every job in its description already: the jobs are not said twice, and
    /// an allow still names them all. A description that names only some says all of them again, one line
    /// each.
    #[test]
    fn a_description_that_names_every_job_does_not_say_them_again() {
        let mut wire = canonical();
        let said = "Schedule these 2 jobs:\n1. \"Backup\" (daily 09:00): copy the folder\n2. \"Report\" (weekly Mon 09:00): write the report\nYou asked for these in this chat.";
        let card: Value =
            serde_json::from_str(&to_phone(&mut wire, schedule_card("pr-1", two_jobs(), said))).unwrap();
        assert_eq!(card["params"]["description"], said, "as Hermes said it");
        let out = rewritten(wire.on_phone_frame(response("karga-prompt-pr-1", json!({"choice":"once"}))));
        assert_eq!(out["params"]["include"], json!([1, 2]), "every row shown is named");
        // No description at all: the lines alone.
        let mut bare: Value = serde_json::from_str(&schedule_card("pr-2", two_jobs(), "")).unwrap();
        bare["params"]["payload"].as_object_mut().unwrap().remove("description");
        let card: Value = serde_json::from_str(&to_phone(&mut wire, bare.to_string())).unwrap();
        assert_eq!(
            card["params"]["description"],
            TWO_LISTED.strip_prefix("Schedule these 2 jobs:\n\n").unwrap(),
            "one line per job, and nothing before them"
        );
        // Some named: all of them are listed.
        let partly = "Schedule \"Backup\" and another one:";
        let card: Value = serde_json::from_str(&to_phone(&mut wire, schedule_card("pr-3", two_jobs(), partly))).unwrap();
        assert_eq!(
            card["params"]["description"],
            format!("{partly}\n\n{}", TWO_LISTED.splitn(3, '\n').nth(2).unwrap()),
            "one line per job"
        );
    }

    /// The ledger is every socket's and every bot's: a card shown in another bot, answered on a new socket
    /// after a reconnect, goes up with its bot and its jobs, by both ways.
    #[test]
    fn a_schedule_card_in_another_bot_is_answered_with_its_jobs_on_a_new_socket() {
        let shared = two_bots_shared();
        let mut first = Wire::new(shared.clone());
        to_phone(&mut first, READY_CANONICAL.to_owned());
        opened_in_ops(&mut first);
        to_phone(&mut first, schedule_card("pr-1", two_jobs(), "Schedule these 2 jobs:"));
        to_phone(&mut first, schedule_card("pr-2", two_jobs(), "Schedule these 2 jobs:"));
        drop(first);
        let mut second = Wire::new(shared);
        to_phone(&mut second, READY_CANONICAL.to_owned());
        let out = rewritten(second.on_phone_frame(json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"request_id":"pr-1","choice":"once"}}).to_string()));
        assert_eq!(
            out["params"],
            json!({"session_id":CHAT,"execution_generation":4,"prompt_id":"pr-1","choice":"once","profile":"ops","include":[1,2]}),
            "by method, from the ledger"
        );
        let out = rewritten(second.on_phone_frame(response("karga-prompt-pr-2", json!({"choice":"once"}))));
        assert_eq!(
            out["params"],
            json!({"session_id":CHAT,"execution_generation":4,"prompt_id":"pr-2","choice":"once","profile":"ops","include":[1,2]}),
            "by response frame, from the ledger"
        );
    }

    /// An allow refused as `stale_generation` is sent once more with the generation Hermes named, and
    /// `include` goes up with it again. By method the refusal is the phone's and the app asks again: that
    /// answer names the jobs too.
    #[test]
    fn an_allow_sent_again_after_a_stale_generation_keeps_include() {
        let mut wire = canonical();
        let stale = |id: Value, generation: i64| {
            json!({"jsonrpc":"2.0","id":id,"error":{"code":4001,"message":"stale_generation","data":{"reason":"stale_generation","execution_generation":generation}}}).to_string()
        };
        to_phone(&mut wire, schedule_card("pr-1", two_jobs(), "Schedule these 2 jobs:"));
        let sent = rewritten(wire.on_phone_frame(response("karga-prompt-pr-1", json!({"choice":"once"}))));
        let FromHermes::ToHermes(again) =
            wire.on_hermes_frame(stale(sent["id"].clone(), 5))
        else {
            panic!("sent again");
        };
        let again: Value = serde_json::from_str(&again).unwrap();
        assert_eq!(
            again["params"],
            json!({"session_id":CHAT,"execution_generation":5,"prompt_id":"pr-1","choice":"once","include":[1,2]}),
            "the same call, at the generation Hermes named, `include` and all"
        );
        // By method: the refusal reaches the phone, and the app's answer again names the jobs.
        to_phone(&mut wire, schedule_card("pr-2", two_jobs(), "Schedule these 2 jobs:"));
        let sent = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"session_id":CHAT,"request_id":"pr-2","choice":"once"}}).to_string()));
        assert_eq!(sent["id"], 9, "the phone's own frame, translated");
        let out: Value = serde_json::from_str(&to_phone(&mut wire, stale(json!(9), 5))).unwrap();
        assert_eq!(out["error"]["message"], "stale_generation", "the refusal is the phone's");
        let out = rewritten(wire.on_phone_frame(json!({"jsonrpc":"2.0","id":10,"method":"approval.respond","params":{"session_id":CHAT,"request_id":"pr-2","choice":"once"}}).to_string()));
        assert_eq!(
            out["params"]["include"],
            json!([1, 2]),
            "the app's own answer again names the jobs"
        );
    }
}
