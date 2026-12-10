//! The wire between karga-core and Hermes, on a paired phone's chat socket.
//!
//! Karga's installed clients speak the gateway Karga was built against (Hermes up to 0.23.4): JSON-RPC 2.0 on
//! the dashboard's socket. Hermes 1.0.0 put each chat behind a session authority (`gateway/session_*.py`), and
//! its gateway refuses several frames those clients send — by hand-written checks, not by a changed contract:
//! every answer still decodes (of its declared models, 75 share a name with the clients' generated ones and no
//! required field is missing); only requests are refused. So the place to keep up is here, in karga-core, and
//! an installed app needs no update: the phone keeps speaking Karga's contract, karga-core speaks Hermes'.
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
//! | `approval.respond {request_id, choice}` | `invalid_params` | `{session_id, execution_generation, prompt_id, choice}` for a question this socket relayed, remembered with the chat's generation at that moment (the choice words — `once`, `session`, `always`, `deny` — are the same on both sides) |
//! | `config.get {key: "provider"}` | `invalid_params` | answered here with what `model.options` reports: the same three keys |
//!
//! and a chat opened through the gateway is stored as a plain local chat — nothing says Karga opened it — so
//! the word `karga` is put back where the app and the observer read it ([`Chats`]). Everything else passes as it
//! came: `session.resume`, `prompt.submit`, the events, attachments, `clarify.lock`.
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

/// What becomes of one text frame from the phone (the profile guard's three outcomes, `profile_guard.rs`).
#[derive(Debug, PartialEq, Eq)]
pub enum Verdict {
    /// Forward the frame exactly as it came.
    Forward,
    /// Forward this frame instead.
    Rewrite(String),
    /// Forward nothing; answer the phone with this frame.
    Answer(String),
}

/// What every part that speaks of Hermes shares: the chats Karga opened, and the profile's model.
#[derive(Clone)]
pub struct Shared {
    pub chats: Arc<Chats>,
    pub models: Arc<Models>,
}

impl Shared {
    /// Both kept beside the config file.
    pub fn load(config_dir: &Path) -> Self {
        Self {
            chats: Chats::load(config_dir),
            models: Models::new(),
        }
    }

    /// Nothing on disk (tests).
    #[allow(dead_code)]
    pub(crate) fn in_memory() -> Self {
        Self {
            chats: Arc::new(Chats {
                path: PathBuf::new(),
                chats: Mutex::new(VecDeque::new()),
            }),
            models: Models::new(),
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
/// Kept fresh on a socket of karga-core's own ([`Models::keep_fresh`]); until then, whatever a phone's own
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

    /// Ask `model.options` on a socket of karga-core's own now and then, for as long as the daemon runs.
    /// The same dial as the proxy's upstream leg (tokened URL); a failure retries at a growing delay.
    pub fn keep_fresh(self: &Arc<Self>, upstream: String) -> Option<tokio::task::JoinHandle<()>> {
        let models = Arc::downgrade(self);
        if upstream.is_empty() {
            return None;
        }
        Some(tokio::spawn(async move {
            let mut backoff = BACKOFF_START;
            loop {
                let fresh = match tokio_tungstenite::connect_async_with_config(
                    upstream.as_str(),
                    Some(tokio_tungstenite::tungstenite::protocol::WebSocketConfig {
                        max_message_size: Some(crate::proxy::MAX_MESSAGE_BYTES),
                        ..Default::default()
                    }),
                    true,
                )
                .await
                {
                    Ok((ws, _)) => {
                        let (sink, stream) = ws.split();
                        match ask_models((stream, sink)).await {
                            Some(report) => {
                                if let Some(models) = models.upgrade() {
                                    models.learn(&report);
                                }
                                true
                            }
                            None => {
                                tracing::warn!(
                                    "model.options: no answer on a socket of this server's own"
                                );
                                false
                            }
                        }
                    }
                    // The token travels in the URL: the error's kind only, never its text.
                    Err(e) => {
                        tracing::warn!(
                            kind = crate::proxy::upstream_err_kind(&e),
                            "model.options: connect failed"
                        );
                        false
                    }
                };
                if fresh {
                    backoff = BACKOFF_START;
                }
                tokio::time::sleep(if fresh { MODELS_INTERVAL } else { backoff }).await;
                backoff = (backoff * 2).min(BACKOFF_CAP);
            }
        }))
    }

    fn lock(&self) -> RwLockReadGuard<'_, Option<Value>> {
        self.0.read().unwrap_or_else(PoisonError::into_inner)
    }
}

const BACKOFF_START: Duration = Duration::from_secs(1);
const BACKOFF_CAP: Duration = Duration::from_secs(60);
/// Often enough to follow a model changed elsewhere; a short-lived socket each time.
const MODELS_INTERVAL: Duration = Duration::from_secs(300);
/// `gateway.ready` and then the answer, each within this.
const MODELS_DEADLINE: Duration = Duration::from_secs(10);

/// The one request: what the app asks for its model picker, with no chat named.
const MODELS_ASK: &str = r#"{"jsonrpc":"2.0","id":1,"method":"model.options","params":{}}"#;

/// On a fresh upstream socket: wait for `gateway.ready`, ask `model.options`, return its result. None when
/// the socket is not a gateway's, or stays silent past the deadline. Generic over stream/sink so it is
/// unit-testable without a socket.
async fn ask_models<S, K, E, KE>((mut src, mut sink): (S, K)) -> Option<Value>
where
    S: Stream<Item = Result<Message, E>> + Unpin,
    K: Sink<Message, Error = KE> + Unpin,
{
    let first = tokio::time::timeout(MODELS_DEADLINE, src.next())
        .await
        .ok()??
        .ok()?;
    let Message::Text(text) = first else {
        return None;
    };
    if !parse(&text).is_some_and(|frame| is_event(&frame, "gateway.ready")) {
        return None;
    }
    sink.send(Message::Text(MODELS_ASK.to_owned())).await.ok()?;
    loop {
        let next = tokio::time::timeout(MODELS_DEADLINE, src.next())
            .await
            .ok()??
            .ok()?;
        match next {
            Message::Text(text) => {
                let Some(frame) = parse(&text) else { continue };
                if frame.get("id").and_then(Value::as_i64) != Some(1) {
                    continue; // an event that came first
                }
                let result = frame.get("result")?;
                return (str_of(result, "model").is_some() && str_of(result, "provider").is_some())
                    .then(|| result.clone());
            }
            Message::Close(_) => return None,
            _ => {}
        }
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
    /// A question the backend asked (an approval, a clarify): its id → the chat, and the chat's generation
    /// when it was asked.
    prompts: Bounded<(String, i64)>,
}

impl Wire {
    pub fn new(shared: Shared) -> Self {
        Self {
            dialect: None,
            shared,
            asked: Bounded::new(MAX_ASKED),
            generations: Bounded::new(MAX_SESSIONS),
            prompts: Bounded::new(MAX_PROMPTS),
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

    /// `approval.respond`'s parameters in the canonical shape: exactly the four the authority takes.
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
        json!({"session_id": session, "execution_generation": generation, "prompt_id": request_id, "choice": choice})
            .as_object()
            .cloned()
    }

    fn generation(&self, session: &str) -> Option<i64> {
        self.generations.get(session).copied()
    }

    /// A text frame from Hermes: the frame to forward to the phone, after reading it for context. A frame
    /// with nothing to learn or translate comes back as the same string, unread beyond a key's name: this
    /// direction carries a reply's deltas.
    pub fn on_hermes_frame(&mut self, text: String) -> String {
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
        // Canonical. An event matters for a generation, a question, the model (while none is known);
        // a reply or a question is read whole.
        let model_wanted = self.shared.models.get().is_none();
        let needles = [
            "execution_generation",
            "prompt_id",
            "request_id",
            "session.info",
        ];
        let relevant = |needle: &str| needle != "session.info" || model_wanted;
        if text.starts_with(EVENT_PREFIX)
            && !needles
                .iter()
                .any(|needle| relevant(needle) && text.contains(needle))
        {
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

    /// A fresh directory under the system temp dir, removed when it goes out of scope.
    struct TempDir(std::path::PathBuf);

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
        let shared = Shared::load(dir.path());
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

    #[tokio::test(start_paused = true)]
    async fn model_options_is_asked_on_a_socket_of_karga_cores_own() {
        fn gateway(frames: Vec<String>) -> impl Stream<Item = Result<Message, std::io::Error>> {
            futures_util::stream::iter(frames.into_iter().map(|text| Ok(Message::Text(text))))
        }
        let ready = READY_CANONICAL;
        let delta = r#"{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","payload":{"text":"x"}}}"#;
        let answer = r#"{"jsonrpc":"2.0","id":1,"result":{"model":"example-model","provider":"example-provider","providers":["example-provider"]}}"#;
        let sent = Collect::default();
        let report = ask_models((
            gateway(vec![ready.to_owned(), delta.to_owned(), answer.to_owned()]),
            sent.clone(),
        ))
        .await
        .unwrap();
        assert_eq!(report["model"], "example-model");
        assert_eq!(report["provider"], "example-provider");
        {
            let asked = sent.0.lock().unwrap();
            assert_eq!(asked.len(), 1, "one request on the socket");
            assert!(matches!(&asked[0], Message::Text(text) if text.as_str() == MODELS_ASK));
        }
        // Not answered before the deadline, or not a gateway's socket at all: nothing.
        let report = ask_models((gateway(vec![ready.to_owned()]), Collect::default())).await;
        assert!(report.is_none(), "silent past the deadline");
        let report = ask_models((
            gateway(vec![delta.to_owned(), answer.to_owned()]),
            Collect::default(),
        ))
        .await;
        assert!(report.is_none(), "not a gateway's socket");
        let report = ask_models((
            gateway(vec![
                ready.to_owned(),
                r#"{"jsonrpc":"2.0","id":1,"result":{"model":"m"}}"#.to_owned(),
            ]),
            Collect::default(),
        ))
        .await;
        assert!(
            report.is_none(),
            "an answer without a provider is not a report"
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
