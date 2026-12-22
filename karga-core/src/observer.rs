//! The push-wake observer (N12 phase 2, `docs/contracts/push-wake.md` §3).
//!
//! One persistent loopback WS from the sidecar to the dashboard
//! (`Config::upstream_url()`). It is a *listener*, never an actor:
//!
//! - advertises `client.capabilities {server_requests: true}` and then
//!   **never answers or declines any server→client request** (R4c §2.4:
//!   answering or declining can resolve or withdraw an approval — silence
//!   is the safe state; the phone's wake fetch sees and answers it live);
//! - holds the Bot Chat session for the bound profile (resume + keep), and
//!   drops the hold on `session.reclaimed`;
//! - turns completion-class events into a debounced doorbell, and a prompt
//!   into an immediate one, once per prompt (BL-05): an approval-class
//!   server request, the `approval.request` and `clarify.request` events
//!   Hermes 1.0 publishes to a session's viewers, a prompt that a
//!   `session.resume` answer lists as already waiting, and a chat it does
//!   not hold that the running guard sees `waiting`. The ids already rung
//!   for are kept over a reconnect of the socket, so a prompt delivered
//!   again (an open request replayed to a viewer that attaches later, a
//!   question listed by a resume answer) rings once;
//! - runs the 5-minute `session.list` sweep with high-water marks in the
//!   push state file (`message_count` only — the bulk listing carries no
//!   `live_message_count`, contract §3 N12 correction);
//! - for a Bot Chat row that grew, pushes only once the row lies still and
//!   its last message is the assistant's reply: a cron job's turn runs in
//!   another process than the dashboard, so the `session.active_list` guard
//!   cannot see it, and the first store is the job's own row;
//! - suppresses every push while the sidecar has a live `/ws` client
//!   session for the target device (`LiveDevices`).

use crate::config::{Config, PushConfig};
use crate::fcm::{PushHub, SweepMark};
use crate::metrics::Metrics;
use crate::proxy::{LiveDevices, MAX_MESSAGE_BYTES};
use futures_util::{SinkExt, StreamExt};
use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::time::Duration;
use tokio::net::TcpStream;
use tokio_tungstenite::tungstenite::protocol::WebSocketConfig as TsWsConfig;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::{MaybeTlsStream, WebSocketStream};

/// Approval-class server→client requests (contract §3 trigger table): the
/// method IS the request name, with a string `srq-` id.
const APPROVAL_METHODS: [&str; 4] = ["approval", "clarify", "sudo", "secret"];
/// The prompt events of Hermes 1.0 (`PendingControls.register` and
/// `register_clarify`): an approval or a question, published to the viewers
/// attached to the session. The payload names the prompt (`prompt_id`), the
/// generation and the kind; its question or command is never read here.
const PROMPT_EVENTS: [&str; 2] = ["approval.request", "clarify.request"];
/// The same prompts settled (answered, skipped, timed out, or their turn
/// resolved): cancel-class, like [`CANCEL_EVENTS`].
const SETTLED_EVENTS: [&str; 2] = ["approval.settled", "clarify.settled"];
/// Completion-class events that arm the debounce.
const COMPLETE_EVENT: &str = "message.complete";
/// Cancel-class events: log-only, never push.
const CANCEL_EVENTS: [&str; 2] = ["request.cancel", "approval.cancelled"];
/// How many prompt ids already rung for, and chats whose wait was rung for,
/// are kept: past it the oldest leaves first (as `branch_retries` keeps 256
/// fences). A prompt is open for minutes and is delivered again within them
/// (a resume answer after a reconnect); a bot raises nothing like 256 in
/// that time.
const RUNG_CAP: usize = 256;
/// Reconnect backoff bounds (contract §3).
const BACKOFF_START: Duration = Duration::from_secs(1);
const BACKOFF_CAP: Duration = Duration::from_secs(30);
/// Total held-session budget for sweep resumes (contract §3 "hold cap 16").
const HOLD_CAP: usize = 16;
/// N12.7: the trailing debounce for `sessions.changed`-triggered
/// rechecks. Upstream's change watcher detects on a 0.5 s pass and
/// coalesces bursts under a 2.0 s broadcast floor, trailing edge included
/// (tui_gateway/change_watcher.py:288,301), so a debounce past the floor
/// sees a finished turn's terminal store, not a mid-stream one.
const TRIGGER_DEBOUNCE: Duration = Duration::from_millis(2500);
/// A Bot Chat row that grew must lie still this long before the observer asks
/// whether its turn is finished, and is asked again at this rhythm while no
/// reply row is there yet.
const SETTLE_DELAY: Duration = Duration::from_secs(5);
/// How long the observer waits for the reply's row after the row last moved
/// before it pushes anyway: a possibly-mid-turn wake beats a missing doorbell.
const SETTLE_FAIL_OPEN: Duration = Duration::from_secs(120);

/// In-flight pass state (one `session.list` +, if it found growth, one
/// `session.active_list` running-guard), plus the armed trigger timer.
struct SweepFlow {
    /// Outstanding `session.list` id (tick- or trigger-started).
    pending_list: Option<u64>,
    /// Outstanding `session.active_list` id (the guard of a pass that
    /// found growth).
    pending_active: Option<u64>,
    /// Candidate marks awaiting the guard: a session whose turn still
    /// runs keeps its PRIOR mark, so the delta stays pending.
    pending_marks: Option<HashMap<String, SweepMark>>,
    /// Growth the guard is deciding on.
    pending_growth: Vec<(String, i64)>,
    /// The rows of the last pass that are the Bot Chat, by id: their turns
    /// are not visible to the guard.
    bot_chat: HashSet<String>,
    /// Outstanding `session.history` id, the row it asks about, and when it was sent.
    pending_history: Option<(u64, String, tokio::time::Instant)>,
    /// Outstanding `session.resume` calls: id → the session resumed. Their
    /// answers are read before the list/guard/history chain ([`Observer::resume_answered`]).
    pending_resume: HashMap<u64, String>,
    /// The rows of the last `session.list` answer, for the rows waited for.
    last_rows: Vec<serde_json::Value>,
    /// Trigger label of the running pass: "sweep" (300 s backstop), "reply"
    /// (sessions.changed) or "settle" (a Bot Chat row that is waited for).
    via: &'static str,
    /// Trailing-edge timer armed by `sessions.changed` (N12.7).
    changed_at: Option<tokio::time::Instant>,
}
/// A sleep deadline that never fires within a daemon's lifetime.
const FAR_FUTURE: Duration = Duration::from_secs(86_400 * 365 * 50);

/// One sweep's reading of a `session.list` answer, before anything is written or sent ([`Observer::read_pass`]).
struct SweepPass {
    /// The reading bot's mark for every row it tracks, after this pass.
    marks: HashMap<String, SweepMark>,
    /// The rows whose count grew since their last mark, with the delta.
    growth: Vec<(String, i64)>,
    /// The rows that are the Bot Chat, by id: their turns are not visible to the guard.
    bot_chat: HashSet<String>,
    /// The rows to hold from now on: the Bot Chat, and a chat that grew.
    to_resume: Vec<String>,
}

type Ws = WebSocketStream<MaybeTlsStream<TcpStream>>;

/// Spawn the wake watchers: one observer per bot this server offers (karga-dev #14), each on a socket of
/// karga-core's own, started and stopped as the roster changes. `None` (nothing spawned) when push is
/// disabled — the daemon then runs exactly as before N12.
pub fn spawn(
    cfg: Config,
    hub: PushHub,
    live: LiveDevices,
    metrics: Arc<Metrics>,
    wire: crate::wire::Shared,
    roster: Arc<crate::bots::Roster>,
) -> Option<tokio::task::JoinHandle<()>> {
    if !cfg.push.enabled {
        tracing::info!("push disabled: observer not started");
        return None;
    }
    // N12.3: dial the tokened URL (`upstream_url()`), the same one the
    // proxy's upstream leg uses — the bare `upstream` is refused with 403
    // by the dashboard. The string carries the dashboard token: it is
    // never logged (AUDIT F7.4).
    let upstream = cfg.upstream_url();
    let push = cfg.push;
    let chats = wire.chats;
    Some(tokio::spawn(async move {
        // K68, karga-dev #14: a bot's Bot Chat is held under that bot's own profile, never `[push] profile`.
        let mut changes = roster.subscribe();
        let mut watching: Vec<(String, tokio::sync::watch::Sender<bool>)> = Vec::new();
        loop {
            let bots = roster.get();
            watching.retain(|(bot, stop)| {
                if bots.offers(bot) {
                    true
                } else {
                    tracing::info!(bot = %bot, "observer stopped: the server no longer offers this bot");
                    let _ = stop.send(true);
                    false
                }
            });
            for bot in bots.all() {
                if watching.iter().any(|(watched, _)| watched == &bot.name) {
                    continue;
                }
                let (stop, stopped) = tokio::sync::watch::channel(false);
                let mut observer = Observer {
                    bot: bot.name.clone(),
                    hub: hub.clone(),
                    live: live.clone(),
                    metrics: metrics.clone(),
                    chats: chats.clone(),
                    held: HashSet::new(),
                    settling: HashMap::new(),
                    baselined: false,
                    next_id: 1,
                    rung: Recent::new(RUNG_CAP),
                    waited: Recent::new(RUNG_CAP),
                };
                let pcfg = push.clone();
                let dial = upstream.clone();
                // The observer is owned by its task: it ends when `run` returns.
                tokio::spawn(async move {
                    observer.run(dial, pcfg, stopped).await;
                });
                tracing::info!(bot = %bot.name, served = bot.served, "observer started");
                watching.push((bot.name.clone(), stop));
            }
            // The next roster change; the roster is gone only when the server is.
            if changes.changed().await.is_err() {
                break;
            }
        }
        for (_, stop) in watching {
            let _ = stop.send(true);
        }
    }))
}

struct Observer {
    /// The bot whose Bot Chat this observer holds, named on every request it sends.
    bot: String,
    hub: PushHub,
    live: LiveDevices,
    metrics: Arc<Metrics>,
    /// The chats Karga opened (`wire::Chats`): a row of one is tracked whatever Hermes stores as its source.
    chats: Arc<crate::wire::Chats>,
    /// Session ids this connection holds (Bot Chat + sweep growth resumes).
    held: HashSet<String>,
    /// The prompts already rung for: an event's `prompt_id`, or a server
    /// request's id. Kept over a reconnect of the socket and over a
    /// `gateway.ready`, since a prompt can outlive both (a question an
    /// earlier owner asked is restored on attach, with its id).
    rung: Recent,
    /// The chats not held whose wait the running guard rang for, by session
    /// id: forgotten when a later guard answer sees the chat no longer
    /// `waiting`, so its next wait rings again.
    waited: Recent,
    /// Bot Chat rows that grew and are waited for, by id.
    settling: HashMap<String, SettleWatch>,
    /// First successful `session.list` baselines without pushing.
    baselined: bool,
    next_id: u64,
}

/// A Bot Chat row that grew. Its turn runs in the gateway process, not in the
/// one that answers `session.active_list` ("live TUI sessions in this
/// process", tui_gateway/methods_session.py), so the guard reads the row as
/// idle while the turn has only started, and the job's own row is the growth.
/// The push waits until the row lies still and `session.history` ends with
/// the assistant's reply.
#[derive(Clone, Copy, Debug)]
struct SettleWatch {
    /// The row's `message_count` as last seen.
    count: i64,
    /// When that count last moved.
    quiet_since: tokio::time::Instant,
    /// When the row is asked about next.
    next_check: tokio::time::Instant,
}

impl SettleWatch {
    fn new(count: i64, now: tokio::time::Instant) -> Self {
        Self { count, quiet_since: now, next_check: now + SETTLE_DELAY }
    }

    /// What the sweep saw of the row.
    fn saw(&mut self, count: i64, now: tokio::time::Instant) {
        if count > self.count {
            self.count = count;
            self.quiet_since = now;
            self.next_check = now + SETTLE_DELAY;
        }
    }

    /// Whether the row is asked about now, and whether the wait is over without a reply.
    fn verdict(&self, now: tokio::time::Instant) -> SettleVerdict {
        if now < self.next_check {
            SettleVerdict::Wait
        } else if now.duration_since(self.quiet_since) >= SETTLE_FAIL_OPEN {
            SettleVerdict::FailOpen
        } else {
            SettleVerdict::Check
        }
    }

    /// When the row is looked at next.
    fn deadline(&self) -> tokio::time::Instant {
        self.next_check
    }
}

#[derive(Debug, PartialEq, Eq)]
enum SettleVerdict {
    /// Not yet: the row moved recently, or was just asked about.
    Wait,
    /// Ask `session.history` whether the reply's row is there.
    Check,
    /// No reply row for SETTLE_FAIL_OPEN: push anyway (fail-open).
    FailOpen,
}

/// Whether a `session.history` answer ends with the assistant's reply: the
/// last message has role `assistant` (the projection drops an empty text, so
/// an assistant row there is a reply with text; a turn still working ends
/// with the job's row or a tool row).
fn reply_row_present(history: &serde_json::Value) -> bool {
    history["messages"]
        .as_array()
        .and_then(|m| m.last())
        .map(|last| last["role"].as_str() == Some("assistant") && last["text"].as_str().is_some_and(|t| !t.trim().is_empty()))
        .unwrap_or(false)
}

impl Observer {
    /// Until `stop` says so (the server no longer offers this bot), whatever the dashboard does.
    async fn run(
        &mut self,
        upstream: String,
        pcfg: PushConfig,
        mut stop: tokio::sync::watch::Receiver<bool>,
    ) {
        let mut backoff = BACKOFF_START;
        let mut auth_warned = false; // 401/403 WARN said once per refusal streak
        loop {
            // N12.3: same dial as the proxy's upstream leg (proxy.rs) —
            // tokened URL, 16 MiB buffered-message cap (tungstenite defaults
            // to 64 MiB), TCP_NODELAY on the loopback leg.
            match tokio::select! {
                dialed = tokio_tungstenite::connect_async_with_config(
                    upstream.as_str(),
                    Some(TsWsConfig {
                        max_message_size: Some(MAX_MESSAGE_BYTES),
                        ..Default::default()
                    }),
                    true,
                ) => dialed,
                _ = stop.changed() => {
                    tracing::info!(bot = %self.bot, "observer stopped");
                    return;
                }
            } {
                Ok((ws, _)) => {
                    self.metrics.observer_reconnect();
                    tracing::info!(bot = %self.bot, "observer (re)connected");
                    auth_warned = false;
                    let ready = tokio::select! {
                        ready = self.session(ws, &pcfg) => ready,
                        _ = stop.changed() => {
                            tracing::info!(bot = %self.bot, "observer stopped");
                            return;
                        }
                    };
                    // A session that reached gateway.ready resets the
                    // backoff; a failed handshake does not.
                    if ready {
                        backoff = BACKOFF_START;
                    }
                }
                Err(e) => {
                    if let Some(status) = auth_rejection(&e) {
                        // A permanent 401/403 is a config error — the
                        // dashboard token is wrong or missing — not a
                        // transient failure: say it once, clearly, and
                        // retry at the cap instead of hammering. The
                        // message carries the status only, never the URL
                        // (it holds the token).
                        backoff = BACKOFF_CAP;
                        if !auth_warned {
                            tracing::warn!(
                                status,
                                "observer refused by the dashboard (401/403): dashboard_token is wrong or missing — a config error; retrying at the backoff cap"
                            );
                            auth_warned = true;
                        }
                    } else {
                        // `%e` renders as e.g. "HTTP error: 403 Forbidden" —
                        // tungstenite errors never carry the URL.
                        tracing::warn!(bot = %self.bot, error = %e, "observer connect failed");
                    }
                }
            }
            tracing::info!(?backoff, "observer reconnecting");
            // karga-dev #14: the wait for the next dial ends when the server stops offering this bot.
            tokio::select! {
                _ = tokio::time::sleep(backoff) => {}
                _ = stop.changed() => {
                    tracing::info!(bot = %self.bot, "observer stopped");
                    return;
                }
            }
            backoff = (backoff * 2).min(BACKOFF_CAP);
        }
    }

    /// One WS connection lifecycle. Returns whether `gateway.ready` was seen
    /// (backoff reset signal). Held sessions are per-connection — the
    /// dashboard drops the resume when the socket goes, so a reconnect
    /// re-holds from the fresh `session.list`.
    async fn session(&mut self, mut ws: Ws, pcfg: &PushConfig) -> bool {
        self.held.clear();

        // First frame must be gateway.ready (contract: "First frame of a
        // connection"). Anything else → treat as protocol break, reconnect.
        let deadline = tokio::time::Instant::now() + Duration::from_secs(30);
        let first = tokio::select! {
            m = ws.next() => m,
            _ = tokio::time::sleep_until(deadline) => {
                tracing::warn!("observer: no gateway.ready within 30 s");
                return false;
            }
        };
        let Some(Ok(Message::Text(txt))) = first else {
            tracing::warn!("observer: connection closed before gateway.ready");
            return false;
        };
        // N12.4: ready is an EVENT — {"method":"event","params":
        // {"type":"gateway.ready",…}} — not a bare method frame.
        // Classify (the one classifier used everywhere), never read
        // v["method"] for an event name.
        let first_kind = serde_json::from_str::<serde_json::Value>(&txt)
            .ok()
            .as_ref()
            .and_then(classify_frame);
        if !matches!(&first_kind, Some(FrameKind::Event { name, .. }) if name == "gateway.ready") {
            tracing::warn!(frame = %truncate(&txt), "observer: first frame was not gateway.ready");
            return false;
        }
        self.metrics.observer_frame();

        // Advertise, then pull the session table (also the sweep baseline /
        // Bot Chat hold source). We answer NOTHING the server asks.
        self.send(
            &mut ws,
            "client.capabilities",
            serde_json::json!({"server_requests": true}),
        )
        .await;
        let list_id = self
            .send(
                &mut ws,
                "session.list",
                serde_json::json!({"include_hidden": true}),
            )
            .await;
        let mut flow = SweepFlow {
            pending_list: Some(list_id),
            pending_active: None,
            pending_marks: None,
            pending_growth: Vec::new(),
            bot_chat: HashSet::new(),
            pending_history: None,
            pending_resume: HashMap::new(),
            last_rows: Vec::new(),
            via: "sweep",
            changed_at: None,
        };

        let mut debounce: Option<tokio::time::Instant> = None;
        let mut next_sweep =
            tokio::time::Instant::now() + Duration::from_secs(pcfg.sweep_interval_secs);
        let mut next_ping =
            tokio::time::Instant::now() + Duration::from_secs(pcfg.observer_ping_secs);

        loop {
            // Materialize the three timers (a far-future sleep for "off").
            let far = tokio::time::Instant::now() + FAR_FUTURE;
            let settle_at = self.settling.values().map(SettleWatch::deadline).min().unwrap_or(far);
            let mut debounce_sleep = Box::pin(tokio::time::sleep_until(debounce.unwrap_or(far)));
            let mut sweep_sleep = Box::pin(tokio::time::sleep_until(next_sweep));
            let mut changed_sleep =
                Box::pin(tokio::time::sleep_until(flow.changed_at.unwrap_or(far)));
            let mut ping_sleep = Box::pin(tokio::time::sleep_until(next_ping));
            let mut settle_sleep = Box::pin(tokio::time::sleep_until(settle_at));
            let (mut debounced, mut swept, mut triggered, mut pinged, mut settled) =
                (false, false, false, false, false);

            let msg = tokio::select! {
                m = ws.next() => m,
                _ = &mut debounce_sleep => { debounced = true; None }
                _ = &mut sweep_sleep => { swept = true; None }
                _ = &mut changed_sleep => { triggered = true; None }
                _ = &mut ping_sleep => { pinged = true; None }
                _ = &mut settle_sleep => { settled = true; None }
            };

            if settled {
                // A Bot Chat row waited for is looked at: the table is pulled and the row's
                // history read once it lies still (the same guarded pass, labelled "settle").
                // A history read the dashboard never answered is asked again, not waited for forever.
                if flow
                    .pending_history
                    .as_ref()
                    .is_some_and(|(_, _, sent_at)| sent_at.elapsed() > 3 * SETTLE_DELAY)
                {
                    tracing::warn!("observer: session.history unanswered; asking again");
                    flow.pending_history = None;
                }
                if flow.pending_list.is_none()
                    && flow.pending_active.is_none()
                    && flow.pending_history.is_none()
                {
                    flow.via = "settle";
                    let id = self
                        .send(
                            &mut ws,
                            "session.list",
                            serde_json::json!({"include_hidden": true}),
                        )
                        .await;
                    if id == 0 {
                        return true;
                    }
                    flow.pending_list = Some(id);
                }
                continue;
            }

            if debounced {
                debounce = None;
                self.fire_finished("complete").await;
                continue;
            }
            if pinged {
                // Cheapest liveness probe; the reply (if any) is ignored
                // like every other response we did not ask to act on.
                if self.send(&mut ws, "ping", serde_json::json!({})).await == 0 {
                    return true;
                }
                next_ping =
                    tokio::time::Instant::now() + Duration::from_secs(pcfg.observer_ping_secs);
                continue;
            }
            if triggered {
                // N12.7: sessions.changed fired its trailing debounce —
                // re-pull the table now (the same guarded pass as the
                // sweep tick, labeled "reply"; the 300 s backstop cadence
                // is untouched).
                if flow.pending_history.is_some() {
                    // The settle pass is waiting for its history answer. A list sent
                    // now would shadow that answer (an answer is matched against the
                    // pending list first), so the trigger fires again once it landed.
                    flow.changed_at =
                        Some(tokio::time::Instant::now() + Duration::from_millis(200));
                    continue;
                }
                flow.changed_at = None;
                if flow.pending_list.is_none() && flow.pending_active.is_none() {
                    flow.via = "reply";
                    let id = self
                        .send(
                            &mut ws,
                            "session.list",
                            serde_json::json!({"include_hidden": true}),
                        )
                        .await;
                    if id == 0 {
                        return true;
                    }
                    flow.pending_list = Some(id);
                }
                continue;
            }
            if swept {
                // Not while the settle pass waits for its history answer: a list sent
                // now would shadow that answer (2026-12-10, a dropped push on a loaded
                // runner; a_settle_answer_is_not_dropped_by_a_sweep_tick).
                if flow.pending_list.is_none()
                    && flow.pending_active.is_none()
                    && flow.pending_history.is_none()
                {
                    flow.via = "sweep";
                    let id = self
                        .send(
                            &mut ws,
                            "session.list",
                            serde_json::json!({"include_hidden": true}),
                        )
                        .await;
                    if id == 0 {
                        return true;
                    }
                    flow.pending_list = Some(id);
                    next_sweep =
                        tokio::time::Instant::now() + Duration::from_secs(pcfg.sweep_interval_secs);
                } else {
                    // A previous sweep, or the settle pass's answer, still on its way;
                    // retry soon.
                    next_sweep = tokio::time::Instant::now() + Duration::from_secs(1);
                }
                continue;
            }

            let Some(msg) = msg else {
                tracing::info!("observer: upstream closed the connection");
                return true;
            };
            let Ok(msg) = msg else {
                tracing::warn!(error = %msg.unwrap_err(), "observer: ws error");
                return true;
            };
            match msg {
                Message::Text(txt) => {
                    self.metrics.observer_frame();
                    self.handle_frame(&mut ws, &txt, &mut flow, &mut debounce, pcfg)
                        .await;
                }
                Message::Close(_) => {
                    tracing::info!("observer: close frame");
                    return true;
                }
                // Binary never occurs on this protocol; pings/pongs are
                // handled by tungstenite itself.
                _ => {}
            }
        }
    }

    /// One text frame, read through the wire classifier (N12.4: the real
    /// envelope — see [`FrameKind`]). Never replies to server requests.
    async fn handle_frame(
        &mut self,
        ws: &mut Ws,
        txt: &str,
        flow: &mut SweepFlow,
        debounce: &mut Option<tokio::time::Instant>,
        pcfg: &PushConfig,
    ) {
        let Ok(v) = serde_json::from_str::<serde_json::Value>(txt) else {
            tracing::warn!(frame = %truncate(txt), "observer: non-JSON frame");
            return;
        };
        match classify_frame(&v) {
            // Answer to one of our requests. Ids echo verbatim — ours are
            // numeric, so another client's string ids never land here.
            // The answer to a resume is read first: it says whether a prompt
            // already waits in that chat. Then the sweep chain, which only
            // the sweep list carries state for. An answer is matched against the
            // first pending request, so the passes ask one request at a time, and
            // no sweep or trigger starts a list while the settle pass waits for its
            // history answer. A resume's id is never one of theirs.
            Some(FrameKind::Response { id, result, error }) => {
                if let Some(sid) = id.as_u64().and_then(|id| flow.pending_resume.remove(&id)) {
                    self.resume_answered(sid, result.as_ref(), error.as_ref())
                        .await;
                } else if let Some(want) = flow.pending_list {
                    if responds_to(&id, want) {
                        flow.pending_list = None;
                        if let Some(result) = result {
                            let rows = result["sessions"].as_array().cloned().unwrap_or_default();
                            flow.bot_chat.clear();
                            flow.last_rows = rows.clone();
                            let (marks, growth) = self
                                .process_list(
                                    ws,
                                    &rows,
                                    &mut flow.bot_chat,
                                    &mut flow.pending_resume,
                                )
                                .await;
                            if growth.is_empty() {
                                // No growth: finalize now (the rows may still tell a waited-for
                                // Bot Chat row where it stands).
                                self.hub.state().set_sweep_marks_for(&self.bot, marks);
                                self.settle_check(ws, flow).await;
                            } else {
                                // N12.7: growth needs the running-guard —
                                // one `session.active_list` (live registry,
                                // methods_session.py:1150) decides which
                                // grown sessions' turns actually finished.
                                let id = self
                                    .send(ws, "session.active_list", serde_json::json!({}))
                                    .await;
                                if id == 0 {
                                    return;
                                }
                                flow.pending_active = Some(id);
                                flow.pending_marks = Some(marks);
                                flow.pending_growth = growth;
                            }
                        } else if let Some(err) = error {
                            // An error reply is not the table (contract:
                            // {"id":…,"error":…}): say it once, code only,
                            // and let the next sweep tick re-ask — not the
                            // 1 s unanswered-retry loop.
                            tracing::warn!(
                                id = want, code = %err["code"],
                                "session.list error; retrying next sweep"
                            );
                        }
                    }
                } else if let Some(want) = flow.pending_active {
                    if responds_to(&id, want) {
                        flow.pending_active = None;
                        let Some(mut marks) = flow.pending_marks.take() else {
                            return;
                        };
                        let growth = std::mem::take(&mut flow.pending_growth);
                        // Fail-open: a possibly-mid-turn wake beats a
                        // missing doorbell, so an error reply pushes like
                        // the pre-N12.7 sweep did.
                        let fail_open = error.is_some();
                        if fail_open {
                            tracing::warn!(
                                code = %error.and_then(|e| e["code"].as_i64()).unwrap_or(0),
                                "session.active_list error; failing open"
                            );
                        }
                        let live = result
                            .and_then(|r| r["sessions"].as_array().cloned())
                            .unwrap_or_default();
                        let old = self.hub.state().sweep_marks();
                        let mut finished: Vec<(String, i64)> = Vec::new();
                        for (sid, delta) in growth {
                            // `working`/`starting` = a turn still runs on it
                            // (server.py:3031-3038); `idle` or absent =
                            // finished (or never live here); `waiting` = the
                            // turn is parked on a prompt, and is a ring for a
                            // chat this observer does not hold (BL-05).
                            let turn = turn_status(&live, &sid, fail_open);
                            let rings = waiting_rings(
                                turn,
                                self.held.contains(&sid),
                                &mut self.waited,
                                &sid,
                            );
                            if rings {
                                tracing::info!(
                                    sid = %sid, delta, via = flow.via,
                                    "prompt push: a chat the observer does not hold waits on a prompt"
                                );
                                self.fire_prompt().await;
                            }
                            match turn {
                                Turn::Finished => finished.push((sid, delta)),
                                Turn::Running | Turn::Waiting => {
                                    // Keep the PRIOR mark: the delta stays
                                    // pending until the turn finishes, so the
                                    // next sweep asks the guard again.
                                    match old.get(&sid) {
                                        Some(prior) => {
                                            marks.insert(sid.clone(), prior.clone());
                                        }
                                        None => {
                                            marks.remove(&sid);
                                        }
                                    }
                                }
                            }
                        }
                        // Marks are written for this bot alone (state file 0600); the other bots' stay.
                        let counts: HashMap<String, i64> = finished
                            .iter()
                            .filter_map(|(sid, _)| marks.get(sid).map(|m| (sid.clone(), m.message_count)))
                            .collect();
                        self.hub.state().set_sweep_marks_for(&self.bot, marks);
                        let now = tokio::time::Instant::now();
                        let mut pushed = false;
                        for (sid, delta) in &finished {
                            let count = counts.get(sid).copied().unwrap_or(0);
                            if flow.bot_chat.contains(sid) {
                                // The turn runs where the guard cannot see it: the growth is the
                                // job's own row, and the push waits for the reply's (settle_check).
                                match self.settling.get_mut(sid) {
                                    Some(watch) => watch.saw(count, now),
                                    None => {
                                        self.settling
                                            .insert(sid.clone(), SettleWatch::new(count, now));
                                    }
                                }
                                tracing::debug!(
                                    sid = %sid, delta, count,
                                    "growth: a Bot Chat turn waits for its reply row"
                                );
                            } else {
                                tracing::info!(
                                    sid = %sid, delta, via = flow.via,
                                    "growth push: turn finished"
                                );
                                pushed = true;
                            }
                        }
                        if pushed {
                            self.metrics.sweep_growth_push();
                            self.fire_finished(flow.via).await;
                        }
                        self.settle_check(ws, flow).await;
                    }
                } else if let Some((want, sid, _)) = flow.pending_history.clone() {
                    if responds_to(&id, want) {
                        flow.pending_history = None;
                        let now = tokio::time::Instant::now();
                        // Only a row still waited for is pushed for (the fail-open bound may have
                        // let it go while this answer was on its way).
                        if result.as_ref().is_some_and(reply_row_present)
                            && self.settling.remove(&sid).is_some()
                        {
                            tracing::info!(
                                sid = %sid,
                                "growth push: Bot Chat turn finished (its reply row is there)"
                            );
                            self.metrics.sweep_growth_push();
                            self.fire_finished("settle").await;
                        } else {
                            // The turn still runs, or the answer was not the history: the row is
                            // asked about again after the delay, and gives up at the fail-open bound.
                            if let Some(err) = &error {
                                tracing::warn!(
                                    code = %err["code"],
                                    "session.history error; the Bot Chat row is asked about again"
                                );
                            }
                            if let Some(watch) = self.settling.get_mut(&sid) {
                                watch.next_check = now + SETTLE_DELAY;
                            }
                        }
                    }
                }
                // capabilities/ping replies: nothing to act on.
            }
            // Every event arrives in the one envelope: name is
            // params.type, the body is params.payload.
            Some(FrameKind::Event {
                name,
                session_id,
                payload,
            }) => match name.as_str() {
                "gateway.ready" => {
                    // Dashboard restarted under us: re-advertise and re-pull.
                    self.held.clear();
                    self.send(
                        ws,
                        "client.capabilities",
                        serde_json::json!({"server_requests": true}),
                    )
                    .await;
                    let id = self
                        .send(
                            ws,
                            "session.list",
                            serde_json::json!({"include_hidden": true}),
                        )
                        .await;
                    // A dashboard restart orphans any in-flight guard:
                    // drop it — unwritten marks leave the delta pending for
                    // this fresh pull to re-see. The resumes too: the new
                    // gateway holds none of them, and will answer none.
                    flow.pending_active = None;
                    flow.pending_marks = None;
                    flow.pending_growth.clear();
                    flow.pending_history = None;
                    flow.pending_resume.clear();
                    flow.pending_list = Some(id);
                }
                t if t == COMPLETE_EVENT => {
                    // Debounce: bursts collapse into one doorbell; a
                    // device connecting in between suppresses at fire
                    // time (live check) — same net effect as cancelling.
                    *debounce =
                        Some(tokio::time::Instant::now() + Duration::from_secs(pcfg.debounce_secs));
                }
                t if PROMPT_EVENTS.contains(&t) => {
                    // Hermes 1.0's approval or question, to the viewers attached
                    // to the session: as a server request is, at once, once per
                    // prompt, and it supersedes a debounced push (the wake
                    // fetch fetches everything). A prompt already rung for
                    // supersedes nothing: the debounce stands. NEVER answer.
                    if self.prompt(payload["prompt_id"].as_str()).await {
                        *debounce = None;
                    }
                }
                t if CANCEL_EVENTS.contains(&t) => {
                    tracing::debug!(etype = %t, "observer: cancel-class event (no push)");
                }
                t if SETTLED_EVENTS.contains(&t) => {
                    // Cancel-class too: the prompt is over. Its id may leave
                    // the memory; a settled prompt is not raised again (an
                    // answered or skipped question is not restored on attach).
                    if let Some(id) = payload["prompt_id"].as_str() {
                        self.rung.remove(id);
                    }
                    tracing::debug!(etype = %t, "observer: prompt settled (no push)");
                }
                "session.reclaimed" => {
                    // Another consumer took the session: drop the hold
                    // immediately (contract §3). The ids live in the event
                    // payload (SessionReclaimedPayload).
                    let dropped = [
                        payload["session_id"].as_str(),
                        payload["stored_session_id"].as_str(),
                    ]
                    .into_iter()
                    .flatten()
                    .filter(|s| self.held.remove(*s))
                    .map(|s| s.to_string())
                    .collect::<Vec<_>>();
                    if dropped.is_empty() {
                        tracing::debug!(
                            session = ?session_id,
                            "session.reclaimed for a session we do not hold"
                        );
                    } else {
                        tracing::info!(sessions = ?dropped, "observer: hold dropped (reclaimed)");
                    }
                }
                "sessions.changed" => {
                    // N12.7: the fast trigger — the session table moved
                    // (a store landed). Trailing debounce, then one
                    // guarded re-pull; the 300 s sweep stays the backstop.
                    if self.baselined {
                        flow.changed_at = Some(tokio::time::Instant::now() + TRIGGER_DEBOUNCE);
                    }
                }
                other => {
                    tracing::debug!(etype = other, "observer: stream delta (no push)");
                }
            },
            // The agent asking the client something (the method IS the
            // request name, with an id). Approval-class: doorbell
            // immediately, cancel any pending debounced push (superseded —
            // the wake fetch fetches everything), once per request. NEVER
            // answer or decline.
            Some(FrameKind::ServerRequest { method, id }) => {
                if APPROVAL_METHODS.contains(&method.as_str()) {
                    if self.prompt(id.as_deref()).await {
                        *debounce = None;
                    }
                } else {
                    // Some other server→client request we never answer
                    // (silence is the safe state).
                    tracing::debug!(method = %method, "observer: frame ignored");
                }
            }
            None => {
                tracing::warn!(frame = %truncate(txt), "observer: unrecognized frame shape");
            }
        }
    }

    /// Read one `session.list` answer for a bot, against the marks the state holds: nothing is written and
    /// nothing is sent here. The first pass of an observer baselines without reporting growth. `message_count`
    /// only (contract §3 N12 correction — the bulk listing omits `live_message_count`).
    ///
    /// karga-dev #25: every bot's observer reads and writes the one table of the state file, so a pass finds the
    /// prior mark of its rows where the last pass of the same bot left it, whatever another bot's passes wrote
    /// in between. A row with no mark counts from zero (a new session's messages are growth a phone may have
    /// slept through; an empty new one is not).
    fn read_pass(
        bot: &str,
        chats: &crate::wire::Chats,
        held: &HashSet<String>,
        first_run: bool,
        old: &HashMap<String, SweepMark>,
        rows: &[serde_json::Value],
    ) -> SweepPass {
        let mut pass = SweepPass {
            marks: HashMap::new(),
            growth: Vec::new(),
            bot_chat: HashSet::new(),
            to_resume: Vec::new(),
        };

        for row in rows {
            let (Some(id), title, source) = (
                row["id"].as_str(),
                row["title"].as_str().unwrap_or(""),
                row["source"].as_str().unwrap_or(""),
            ) else {
                continue;
            };
            // Tracked rows: the phone's own sessions + the Bot Chat tip. Hermes up to 0.23.4 marks the
            // former `karga` itself; 1.0.0 stores a chat opened through its gateway as a local one, so a
            // chat Karga opened is known by its id (`wire.rs`).
            let karga = source == "karga" || chats.contains(id);
            let tracked = karga || title == "Bot Chat";
            if !tracked {
                continue;
            }
            let count = row["message_count"].as_i64().unwrap_or(0);
            let resolved = row["resolved_id"].as_str().unwrap_or("").to_string();
            // Lineage following (contract §3): prefer the mark under row.id;
            // else migrate a mark whose resolved_id points at row.id (the
            // session was re-tipped under a new stored id).
            let prior = old.get(id).or_else(|| {
                old.values()
                    .find(|m| !m.resolved_id.is_empty() && m.resolved_id == id)
            });
            if !first_run {
                let delta = match prior {
                    Some(m) => count - m.message_count,
                    // A row we have never seen counts from zero: a brand-new
                    // session's messages are growth the phone may have slept
                    // through. An empty new session (0) is not.
                    None => count,
                };
                if delta >= 1 {
                    pass.growth.push((id.to_string(), delta));
                }
            }
            pass.marks.insert(
                id.to_string(),
                SweepMark {
                    message_count: count,
                    resolved_id: resolved.clone(),
                    source: source.to_string(),
                    bot: bot.to_string(),
                },
            );
            // Hold management: Bot Chat is always held; a karga row with
            // growth is held so later turns arrive live (cap 16).
            if title == "Bot Chat" {
                pass.bot_chat.insert(id.to_string());
                if !held.contains(id) {
                    pass.to_resume.push(id.to_string());
                }
            } else if karga
                && !held.contains(id)
                && pass.growth.iter().any(|(g, _)| g == id)
                && held.len() + pass.to_resume.len() < HOLD_CAP
            {
                pass.to_resume.push(id.to_string());
            }
        }

        pass
    }

    /// The pass body over a `session.list` answer: the candidate marks + growth of [`Self::read_pass`] for
    /// this bot, then the holds it opens, each remembered in `pending_resume` by its request id so its answer is
    /// read. The CALLER finalizes (no growth → write; growth → the `session.active_list` running-guard first, so a
    /// still-running turn keeps its prior mark and stays pending).
    async fn process_list(
        &mut self,
        ws: &mut Ws,
        rows: &[serde_json::Value],
        bot_chat: &mut HashSet<String>,
        pending_resume: &mut HashMap<u64, String>,
    ) -> (HashMap<String, SweepMark>, Vec<(String, i64)>) {
        let old = self.hub.state().sweep_marks();
        let first_run = !self.baselined;
        let pass = Self::read_pass(&self.bot, &self.chats, &self.held, first_run, &old, rows);
        *bot_chat = pass.bot_chat;
        if first_run {
            tracing::info!("sweep baseline");
            self.baselined = true;
        }

        for sid in &pass.to_resume {
            // Stored-id resume (the dashboard stamps the live-consumer lease
            // itself); source per R4c §2.3. `send` names the bot (K68, karga-dev #14).
            let id = self
                .send(
                    ws,
                    "session.resume",
                    serde_json::json!({
                        "session_id": sid,
                        "source": "karga",
                    }),
                )
                .await;
            self.held.insert(sid.clone());
            if id != 0 {
                pending_resume.insert(id, sid.clone());
            }
        }

        for (sid, delta) in &pass.growth {
            tracing::debug!(sid = %sid, delta, "sweep growth (guard pending)");
        }
        (pass.marks, pass.growth)
    }
    /// After a `session.list` answer was processed: its rows say where the Bot Chat
    /// rows waited for stand, and the first that lies still is asked about (one
    /// `session.history` at a time; its answer decides the push).
    async fn settle_check(&mut self, ws: &mut Ws, flow: &mut SweepFlow) {
        let now = tokio::time::Instant::now();
        for (sid, watch) in self.settling.iter_mut() {
            let count = flow
                .last_rows
                .iter()
                .find(|r| r["id"].as_str() == Some(sid.as_str()))
                .and_then(|r| r["message_count"].as_i64());
            if let Some(count) = count {
                watch.saw(count, now);
            }
        }
        let mut give_up: Vec<String> = Vec::new();
        let mut ask: Option<String> = None;
        for (sid, watch) in self.settling.iter() {
            if flow.pending_history.as_ref().is_some_and(|(_, asked, _)| asked == sid) {
                continue; // its answer is on the way and decides
            }
            match watch.verdict(now) {
                SettleVerdict::Wait => {}
                SettleVerdict::FailOpen => give_up.push(sid.clone()),
                SettleVerdict::Check => {
                    if flow.pending_history.is_none() {
                        ask = Some(sid.clone());
                        break;
                    }
                }
            }
        }
        for sid in &give_up {
            self.settling.remove(sid);
            tracing::warn!(
                sid = %sid,
                "growth push: a Bot Chat row lay still without a reply row; pushing anyway (fail-open)"
            );
        }
        if !give_up.is_empty() {
            self.metrics.sweep_growth_push();
            self.fire_finished("settle").await;
        }
        if let Some(sid) = ask {
            let id = self
                .send(ws, "session.history", serde_json::json!({"session_id": sid}))
                .await;
            if id == 0 {
                return;
            }
            flow.pending_history = Some((id, sid, now));
        }
    }

    /// A prompt waits (an approval or a question): one ring per prompt, and
    /// true when it rang. `id` is the event's `prompt_id` or the server
    /// request's; a frame without one rings as it did before the memory
    /// existed. A prompt handled while every device was attached counts as
    /// rung for all the same: that phone received the frame itself.
    async fn prompt(&mut self, id: Option<&str>) -> bool {
        if let Some(id) = id {
            if !self.rung.insert(id) {
                tracing::debug!("observer: prompt already rung for (no push)");
                return false;
            }
        }
        self.fire_prompt().await;
        true
    }

    /// The answer to a `session.resume` this observer asked for. A result
    /// lists what already waits in the chat (`prompts`, `open_requests`):
    /// one ring for the whole answer when any of it was not rung for yet,
    /// and every prompt it lists is remembered, so neither a later event nor
    /// a later answer rings for it again. An error means the chat is not held
    /// after all: the hold is dropped, the code alone is said, and a later
    /// growth resumes it again.
    async fn resume_answered(
        &mut self,
        sid: String,
        result: Option<&serde_json::Value>,
        error: Option<&serde_json::Value>,
    ) {
        if let Some(err) = error {
            self.held.remove(&sid);
            tracing::warn!(
                sid = %sid, code = %err["code"],
                "session.resume refused: the chat is not held; a later growth tries again"
            );
            return;
        }
        let listed = prompts_listed(result.unwrap_or(&serde_json::Value::Null));
        let fresh = listed.iter().filter(|id| self.rung.insert(id)).count();
        if fresh > 0 {
            tracing::info!(
                sid = %sid, prompts = listed.len(),
                "prompt push: a prompt already waits in a chat the observer resumed"
            );
            self.fire_prompt().await;
        }
    }

    /// Fan a trigger out to every registered device, suppressed per device
    /// while its `/ws` session is live (it received the same frame live).
    /// The minimum interval never drops a doorbell: one that falls inside
    /// it is sent when the gate opens, once.
    async fn fire(&self, trigger: &'static str) {
        for (fp, _token) in self.hub.state().registered() {
            if self.live.count(&fp) > 0 {
                self.metrics.push_debounced_suppressed();
                tracing::debug!(device = %fp, trigger, "push suppressed: device attached");
                continue;
            }
            if let Some(wait) = self.hub.push_wait_secs(&fp) {
                tracing::info!(
                    device = %fp, trigger, wait_secs = wait,
                    "push deferred: not lost to the minimum interval"
                );
                let hub = self.hub.clone();
                let fp_deferred = fp.clone();
                defer_push(self.live.clone(), fp, wait, move || {
                    tokio::spawn(async move { hub.push_now(&fp_deferred, trigger).await });
                });
                continue;
            }
            self.hub.push_now(&fp, trigger).await;
        }
    }

    /// [Self::fire] for a trigger that stands for a finished turn (a reply
    /// completed, a Bot Chat row settled).
    async fn fire_finished(&self, trigger: &'static str) {
        self.fire(trigger).await;
    }

    /// [Self::fire] for a prompt: an approval or a question waits, so the
    /// doorbell goes out at once, with no debounce, and is kept through the
    /// minimum interval like a finished turn's (a bot now waits for a
    /// person: losing the wake would lose the prompt until its timeout).
    /// The trigger label is `approval`, as it was for server requests. A
    /// prompt settled before the gate opened still gets its wake then: a
    /// needless one is accepted over machinery to take a deferred push back.
    async fn fire_prompt(&self) {
        self.fire("approval").await;
    }

    /// Send one JSON-RPC request; returns its id (0 on send failure, which
    /// the caller treats as a dead connection). Every `session.*` request names
    /// the bot this observer watches (K68, karga-dev #14): each of those takes a
    /// `profile` in Hermes' contracts (`SessionParams`, `ProfileParams`) and is
    /// answered from that bot's own store. `client.capabilities` takes none, and
    /// Hermes refuses a parameter it does not know (4000).
    async fn send(&mut self, ws: &mut Ws, method: &str, mut params: serde_json::Value) -> u64 {
        let id = self.next_id;
        self.next_id += 1;
        if method.starts_with("session.") {
            if let Some(params) = params.as_object_mut() {
                params.insert("profile".to_owned(), serde_json::json!(self.bot));
            }
        }
        let frame = serde_json::json!({
            "jsonrpc": "2.0",
            "id": id,
            "method": method,
            "params": params,
        });
        match ws.send(Message::Text(frame.to_string())).await {
            Ok(()) => id,
            Err(e) => {
                tracing::warn!(bot = %self.bot, method, error = %e, "observer: send failed");
                0
            }
        }
    }
}

/// The ids of the prompts already handled, bounded: past `cap` the oldest
/// leaves first. Kept in the [`Observer`], so it survives a reconnect of the
/// socket (the prompts do: the gateway holds them until a person answers).
struct Recent {
    cap: usize,
    ids: std::collections::VecDeque<String>,
}

impl Recent {
    fn new(cap: usize) -> Self {
        Self {
            cap,
            ids: std::collections::VecDeque::new(),
        }
    }

    fn contains(&self, id: &str) -> bool {
        self.ids.iter().any(|kept| kept == id)
    }

    /// Remember `id`: true when it was not remembered yet.
    fn insert(&mut self, id: &str) -> bool {
        if self.contains(id) {
            return false;
        }
        if self.ids.len() >= self.cap {
            self.ids.pop_front();
        }
        self.ids.push_back(id.to_owned());
        true
    }

    /// Forget `id`: true when it was remembered.
    fn remove(&mut self, id: &str) -> bool {
        match self.ids.iter().position(|kept| kept == id) {
            Some(at) => self.ids.remove(at).is_some(),
            None => false,
        }
    }
}

/// What the running guard (`session.active_list`) says of one grown chat
/// ([`turn_status`]).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Turn {
    /// `working` or `starting`: the turn still runs, and its reply is not
    /// stored yet.
    Running,
    /// `waiting`: the turn is parked on a prompt (an approval, a question, a
    /// value), whether or not this observer is attached to the chat.
    Waiting,
    /// `idle` or absent: finished, or never live here. The guard's own error
    /// reads as finished too (fail-open: a possibly-mid-turn wake beats a
    /// missing doorbell).
    Finished,
}

/// The status of session `sid` in a `session.active_list` answer.
fn turn_status(live: &[serde_json::Value], sid: &str, fail_open: bool) -> Turn {
    if fail_open {
        return Turn::Finished;
    }
    match live
        .iter()
        .find(|l| l["session_key"].as_str() == Some(sid))
        .and_then(|l| l["status"].as_str())
    {
        Some("working" | "starting") => Turn::Running,
        Some("waiting") => Turn::Waiting,
        _ => Turn::Finished,
    }
}

/// The waiting rule of the running guard (BL-05): a grown chat that is
/// `waiting` rings, once per wait, for a chat the observer does not hold —
/// past `HOLD_CAP`, or a resume the gateway refused. Such a chat receives no
/// events, so the guard is the only place its wait shows; the sweeps that
/// follow ask the guard again (its mark stays pending), and ring nothing
/// more while the same wait lasts. A held chat got its prompt as an event or
/// in its resume answer, so it does not ring here. The wait is remembered in
/// `waited` by session id, and forgotten when a guard answer sees the chat
/// no longer `waiting`, so its next wait rings again.
fn waiting_rings(turn: Turn, held: bool, waited: &mut Recent, sid: &str) -> bool {
    match turn {
        Turn::Waiting => !held && waited.insert(sid),
        Turn::Running | Turn::Finished => {
            waited.remove(sid);
            false
        }
    }
}

/// The prompts a `session.resume` answer lists as waiting in the resumed
/// chat: `prompts` of kind `approval` or `clarify`, by `prompt_id`
/// (`PendingControls.snapshot`), and `open_requests` of the approval-class
/// methods, by their id (`session_server_requests.open_requests`). Ids only:
/// the question, the command and the choices in the same entries are never
/// read.
fn prompts_listed(result: &serde_json::Value) -> Vec<String> {
    let mut ids: Vec<String> = result["prompts"]
        .as_array()
        .into_iter()
        .flatten()
        .filter(|p| matches!(p["kind"].as_str(), Some("approval" | "clarify")))
        .filter_map(|p| p["prompt_id"].as_str())
        .map(str::to_owned)
        .collect();
    ids.extend(
        result["open_requests"]
            .as_array()
            .into_iter()
            .flatten()
            .filter(|r| {
                r["method"]
                    .as_str()
                    .is_some_and(|m| APPROVAL_METHODS.contains(&m))
            })
            .filter_map(|r| r["id"].as_str())
            .map(str::to_owned),
    );
    ids
}

/// The three frame kinds of the wire protocol (mirrors the app's
/// `GatewayFrame`, android `contract/GatewayWire.kt`; one real turn lives
/// in `tests/fixtures/N12.4-real-gateway-frames-2026-10-08.json`). The
/// dashboard wraps EVERY event in one envelope —
/// `{"jsonrpc":"2.0","method":"event","params":{"type":<name>,
/// "session_id":…,"payload":…}}` — `gateway.ready` included (it carries
/// no session_id; `message.start` carries no payload). A server→client
/// request carries the request name AS the method with an id
/// (`{"method":"approval","id":…,"params":…}`), answered with a plain
/// JSON-RPC response; RPC replies are `{"id":…,"result"|"error":…}`
/// with ids echoed verbatim (ours are numeric).
enum FrameKind {
    /// `method == "event"`: name from `params.type`, session from
    /// `params.session_id`, body `params.payload`.
    Event {
        name: String,
        session_id: Option<String>,
        payload: serde_json::Value,
    },
    /// `method != "event"` with an id: the agent asking the client
    /// something (the method IS the request name; the id is the request's,
    /// a string `srq-` one, kept so the same request delivered twice rings
    /// once).
    ServerRequest { method: String, id: Option<String> },
    /// `{"id":…,"result"|"error":…}` — an answer to a request.
    Response {
        id: serde_json::Value,
        result: Option<serde_json::Value>,
        error: Option<serde_json::Value>,
    },
}

/// Shape-sniff one parsed frame into its kind (the app's decode order:
/// method first, then id, else unrecognized). `None` on a shape the
/// protocol never sends.
fn classify_frame(v: &serde_json::Value) -> Option<FrameKind> {
    if let Some(method) = v.get("method").and_then(serde_json::Value::as_str) {
        if method == "event" {
            let p = &v["params"];
            Some(FrameKind::Event {
                name: p.get("type")?.as_str()?.to_string(),
                session_id: p
                    .get("session_id")
                    .and_then(serde_json::Value::as_str)
                    .map(str::to_string),
                payload: p.get("payload").cloned().unwrap_or(serde_json::Value::Null),
            })
        } else {
            Some(FrameKind::ServerRequest {
                method: method.to_string(),
                id: v
                    .get("id")
                    .and_then(serde_json::Value::as_str)
                    .map(str::to_owned),
            })
        }
    } else if v.get("id").is_some() {
        Some(FrameKind::Response {
            id: v["id"].clone(),
            result: v.get("result").cloned(),
            error: v.get("error").cloned(),
        })
    } else {
        None
    }
}

/// True when a response id answers our request `want` — numeric echo
/// only (the app's `respondsTo`): string ids belong to another client.
fn responds_to(id: &serde_json::Value, want: u64) -> bool {
    id.as_u64() == Some(want)
}

/// Redact-ish truncation for frame snippets in logs (never the URL/token).
fn truncate(s: &str) -> &str {
    &s[..s.len().min(120)]
}

/// A permanent dashboard refusal (HTTP 401/403): the token on the upgrade
/// URL is wrong or missing — a config error, not a transient failure.
/// Returns the refused status code.
fn auth_rejection(e: &tokio_tungstenite::tungstenite::Error) -> Option<u16> {
    match e {
        tokio_tungstenite::tungstenite::Error::Http(resp) => match resp.status().as_u16() {
            401 | 403 => Some(resp.status().as_u16()),
            _ => None,
        },
        _ => None,
    }
}

#[cfg(test)]
mod wire_tests {
    use super::*;

    /// One real dashboard turn (PM live capture, 2026-10-08, anonymised).
    const FIXTURE: &str =
        include_str!("../tests/fixtures/N12.4-real-gateway-frames-2026-10-08.json");

    fn fixture() -> Vec<serde_json::Value> {
        serde_json::from_str(FIXTURE).expect("fixture is a JSON array")
    }

    /// The classifier names every frame of the real turn, in order — the
    /// event names exactly as the dashboard sent them (N12.4: the old
    /// `v["method"]` read matched none of these).
    #[test]
    fn classifies_every_frame_of_the_real_turn() {
        let frames = fixture();
        assert_eq!(frames.len(), 25);
        let expect: [&str; 25] = [
            "gateway.ready",
            "@response",
            "@response",
            "@response",
            "sessions.changed",
            "session.info",
            "message.start",
            "session.title",
            "thinking.delta",
            "session.title",
            "sessions.changed",
            "thinking.delta",
            "platforms.changed",
            "tool.generating",
            "thinking.delta",
            "session.usage",
            "tool.start",
            "tool.complete",
            "thinking.delta",
            "sessions.changed",
            "thinking.delta",
            "message.delta",
            "thinking.delta",
            "session.usage",
            "message.complete",
        ];
        for (i, (f, want)) in frames.iter().zip(expect).enumerate() {
            match classify_frame(f).unwrap_or_else(|| panic!("frame {i} did not classify: {f}")) {
                FrameKind::Event {
                    name,
                    session_id,
                    payload,
                } => {
                    assert_eq!(&name, want, "frame {i} event name");
                    if name != "gateway.ready" {
                        assert!(
                            session_id.is_some(),
                            "frame {i} ({name}) carries params.session_id"
                        );
                    }
                    // Payloads: an object when present; `message.start`
                    // carries none (Null here, never a read).
                    assert!(
                        payload.is_object() || payload.is_null(),
                        "frame {i} payload"
                    );
                }
                FrameKind::Response { id, result, error } => {
                    assert_eq!(want, "@response", "frame {i} should be a response");
                    // The capture client used string ids; ours are numeric —
                    // both classify, only numerics match our pending calls.
                    assert!(id.is_string() || id.is_u64());
                    assert!(result.is_some() ^ error.is_some());
                }
                FrameKind::ServerRequest { .. } => {
                    panic!("fixture has no server requests (frame {i})");
                }
            }
        }
    }

    /// `gateway.ready` arrives as an EVENT envelope; the flat
    /// `{"method":"gateway.ready"}` the observer used to accept is a
    /// server-request shape now.
    #[test]
    fn ready_is_an_event_envelope() {
        let frames = fixture();
        match classify_frame(&frames[0]).expect("ready classifies") {
            FrameKind::Event {
                name,
                session_id,
                payload,
            } => {
                assert_eq!(name, "gateway.ready");
                assert!(session_id.is_none(), "ready carries no session_id");
                assert!(payload["change_events"].is_boolean(), "ready payload");
            }
            _ => panic!("ready must classify as an event"),
        }
        let flat = serde_json::json!({"jsonrpc":"2.0","method":"gateway.ready","params":{}});
        assert!(matches!(
            classify_frame(&flat),
            Some(FrameKind::ServerRequest { .. })
        ));
    }

    /// Approval-class server requests: the method IS the request name,
    /// with an id (string "srq-…" ids like the real ones — classified for
    /// the trigger, never answered).
    #[test]
    fn approval_requests_classify_by_method() {
        for m in APPROVAL_METHODS {
            let f = serde_json::json!({
                "jsonrpc": "2.0", "id": "srq-7", "method": m,
                "params": {"session_id": "s-bot", "request_id": "r1"},
            });
            assert!(
                matches!(classify_frame(&f),
                    Some(FrameKind::ServerRequest { method, id }) if method == m && id.as_deref() == Some("srq-7")),
                "{m} must classify as a server request, by its id"
            );
        }
    }

    /// Numeric echo: our calls carry numeric ids, the gateway echoes them
    /// verbatim; another client's string ids never answer our pending call.
    #[test]
    fn response_ids_match_our_numeric_calls_only() {
        assert!(responds_to(&serde_json::json!(2), 2));
        assert!(!responds_to(&serde_json::json!(3), 2));
        assert!(
            !responds_to(&serde_json::json!("2"), 2),
            "string ids are another client's"
        );
        let err =
            serde_json::json!({"jsonrpc":"2.0","id":9,"error":{"code":-32000,"message":"boom"}});
        match classify_frame(&err) {
            Some(FrameKind::Response { id, result, error }) => {
                assert!(responds_to(&id, 9));
                assert!(result.is_none() && error.is_some());
            }
            _ => panic!("error reply is a response"),
        }
    }
}

/// A doorbell that stands for a finished turn and that the minimum interval
/// would drop now: sent when the gate opens, once — unless the device
/// attached by then (it receives the frames live, so it gets nothing).
fn defer_push(live: LiveDevices, fp: String, wait_secs: u64, send: impl FnOnce() + Send + 'static) {
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_secs(wait_secs + 1)).await;
        if live.count(&fp) > 0 {
            tracing::debug!(device = %fp, "push suppressed: device attached before the deferred push");
            return;
        }
        send();
    });
}

#[cfg(test)]
mod push_tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};

    #[test]
    fn the_gate_says_how_long_a_finished_turn_waits() {
        let dir = std::env::temp_dir().join(format!("karga-push-wait-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let st = crate::fcm::PushState::load(dir.join("state.json"));
        assert_eq!(
            st.push_wait_secs("fp", 1000, 30),
            None,
            "an unregistered device waits for nothing"
        );
        st.register("fp", &"t".repeat(150), 0);
        assert_eq!(
            st.push_wait_secs("fp", 1000, 30),
            None,
            "never pushed to: it would go out now"
        );
        assert!(matches!(
            st.gate_push("fp", 1000, 30, 2),
            crate::fcm::PushGate::Allowed(_)
        ));
        assert_eq!(
            st.push_wait_secs("fp", 1010, 30),
            Some(20),
            "10 s after a push: 20 s until the gate opens"
        );
        assert_eq!(
            st.push_wait_secs("fp", 1030, 30),
            None,
            "exactly 30 s later: now"
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test(start_paused = true)]
    async fn a_deferred_push_waits_out_the_gate_and_skips_a_device_that_attached() {
        let live = LiveDevices::default();
        let sent = Arc::new(AtomicUsize::new(0));
        let fp = "fp-phone";
        defer_push(live.clone(), fp.to_string(), 20, {
            let sent = Arc::clone(&sent);
            move || {
                sent.fetch_add(1, Ordering::SeqCst);
            }
        });
        defer_push(live.clone(), "fp-other".to_string(), 20, || {
            panic!("an attached device gets no push")
        });
        let _attached = live.guard("fp-other"); // it attaches before the gate opens

        tokio::time::sleep(Duration::from_secs(20)).await;
        assert_eq!(
            sent.load(Ordering::SeqCst),
            0,
            "not before the gate opens (the wait, and a second to be sure)"
        );

        tokio::time::sleep(Duration::from_secs(2)).await;
        assert_eq!(
            sent.load(Ordering::SeqCst),
            1,
            "sent once, when the gate opens"
        );
    }
}

#[cfg(test)]
mod settle_tests {
    use super::*;

    #[test]
    fn a_bot_chat_row_waits_until_it_lies_still() {
        let t0 = tokio::time::Instant::now();
        let mut watch = SettleWatch::new(41, t0);
        assert_eq!(
            watch.verdict(t0),
            SettleVerdict::Wait,
            "not at once: the turn has only started"
        );
        assert_eq!(watch.verdict(t0 + SETTLE_DELAY), SettleVerdict::Check);
        // the reply's row lands: the count moves, and the row is asked about a delay later
        watch.saw(42, t0 + SETTLE_DELAY + Duration::from_secs(3));
        assert_eq!(watch.count, 42);
        assert_eq!(
            watch.verdict(t0 + SETTLE_DELAY + Duration::from_secs(3)),
            SettleVerdict::Wait
        );
        assert_eq!(
            watch.deadline(),
            t0 + 2 * SETTLE_DELAY + Duration::from_secs(3)
        );
        // a row that did not move says nothing new
        watch.saw(42, t0 + 2 * SETTLE_DELAY);
        assert_eq!(watch.count, 42);
    }

    #[test]
    fn a_row_that_never_gets_its_reply_gives_up_fail_open() {
        let t0 = tokio::time::Instant::now();
        let watch = SettleWatch::new(41, t0);
        let quiet = t0 + SETTLE_FAIL_OPEN;
        assert_eq!(
            watch.verdict(quiet - Duration::from_millis(1)),
            SettleVerdict::Check
        );
        assert_eq!(watch.verdict(quiet), SettleVerdict::FailOpen);
        // a row that moved again is not given up on: it is asked about a delay after the move
        let mut watch = SettleWatch::new(41, t0);
        watch.saw(42, t0 + SETTLE_FAIL_OPEN - Duration::from_secs(10));
        assert_eq!(
            watch.deadline(),
            t0 + SETTLE_FAIL_OPEN - Duration::from_secs(10) + SETTLE_DELAY
        );
        assert_eq!(
            watch.verdict(watch.deadline() - Duration::from_millis(1)),
            SettleVerdict::Wait
        );
        assert_eq!(watch.verdict(watch.deadline()), SettleVerdict::Check);
    }

    #[test]
    fn the_history_ends_with_the_assistant_reply_only_once_the_turn_is_done() {
        let history = |messages: &[(&str, &str)]| {
            serde_json::json!({ "count": messages.len(), "messages": messages
                .iter()
                .map(|(role, text)| serde_json::json!({"role": role, "text": text}))
                .collect::<Vec<_>>() })
        };
        assert!(
            !reply_row_present(&history(&[])),
            "no rows: nothing to wake for"
        );
        assert!(
            !reply_row_present(&history(&[(
                "user",
                "[Cronjob \"newsletter cleaner\"] run the cleanup"
            )])),
            "the job's own row is the growth: the turn has only started"
        );
        assert!(!reply_row_present(&history(&[
            ("user", "the job"),
            ("assistant", "let me look"),
            ("tool", "")
        ])));
        assert!(
            !reply_row_present(&history(&[("user", "the job"), ("assistant", "   ")])),
            "an assistant row without text is no reply"
        );
        assert!(reply_row_present(&history(&[
            ("user", "the job"),
            ("assistant", "Nothing to clean today.")
        ])));
        assert!(reply_row_present(&history(&[
            ("user", "the job"),
            ("assistant", "looking"),
            ("tool", ""),
            ("assistant", "Done: 3 rows.")
        ])));
    }
}

/// BL-05: a prompt rings once, and a chat the observer does not hold rings once per wait.
#[cfg(test)]
mod prompt_tests {
    use super::*;

    fn live_status(sid: &str, status: &str) -> serde_json::Value {
        serde_json::json!({"session_key": sid, "status": status})
    }

    /// The memory of ids already rung for is bounded, the oldest out first, and says whether an id is new.
    #[test]
    fn the_memory_of_prompts_rung_for_is_bounded_oldest_out_first() {
        let mut rung = Recent::new(4);
        assert!(rung.insert("pr-1"), "the first time is new");
        assert!(!rung.insert("pr-1"), "the same prompt again is not");
        assert!(rung.contains("pr-1"));
        for n in 2..=4 {
            assert!(rung.insert(&format!("pr-{n}")));
        }
        // Past the cap the oldest leaves first.
        assert!(rung.insert("pr-5"));
        assert!(!rung.contains("pr-1"), "the oldest left first");
        assert!(rung.contains("pr-2") && rung.contains("pr-5"));
        // A settled prompt leaves it, and only a remembered one can; with room
        // again, nothing leaves.
        assert!(rung.remove("pr-3"));
        assert!(!rung.remove("pr-3"));
        assert!(rung.insert("pr-6"));
        assert!(rung.contains("pr-2") && !rung.contains("pr-3"));
        assert_eq!(RUNG_CAP, 256);
    }

    /// A resume answer lists what waits: approvals and questions by `prompt_id`, and the approval-class server
    /// requests by id. Another kind or method, and an entry without an id, is not a prompt; nothing of the content
    /// beside the ids is read.
    #[test]
    fn a_resume_answer_lists_the_prompts_that_wait() {
        let result = serde_json::json!({
            "session_id": "s-chat", "running": true,
            "prompts": [
                {"kind": "approval", "prompt_id": "pr-a", "execution_generation": 2,
                 "command": "rm -rf build", "choices": ["once", "deny"]},
                {"kind": "clarify", "prompt_id": "pr-q", "execution_generation": 2,
                 "question": "Which folder?", "choices": ["a"]},
                {"kind": "other", "prompt_id": "pr-x"},
                {"kind": "clarify"},
                {"prompt_id": "pr-nokind"},
            ],
            "open_requests": [
                {"id": "srq-sudo", "method": "sudo", "params": {"session_id": "s-chat"}},
                {"id": "srq-batch", "method": "clarify",
                 "params": {"session_id": "s-chat", "question": "One or two?"}},
                {"id": "srq-theme", "method": "ui.theme.apply", "params": {}},
                {"method": "secret"},
            ],
        });
        assert_eq!(
            prompts_listed(&result),
            ["pr-a", "pr-q", "srq-sudo", "srq-batch"]
        );
        assert!(
            prompts_listed(&serde_json::json!({"session_id": "s-chat"})).is_empty(),
            "a chat with nothing waiting lists nothing"
        );
        assert!(prompts_listed(&serde_json::Value::Null).is_empty());
    }

    /// The guard reads a grown chat as running, waiting or finished from the live registry; its own error reads as
    /// finished.
    #[test]
    fn the_guard_reads_waiting_apart_from_working() {
        let live = [
            live_status("s-working", "working"),
            live_status("s-starting", "starting"),
            live_status("s-waiting", "waiting"),
            live_status("s-idle", "idle"),
        ];
        assert_eq!(turn_status(&live, "s-working", false), Turn::Running);
        assert_eq!(turn_status(&live, "s-starting", false), Turn::Running);
        assert_eq!(turn_status(&live, "s-waiting", false), Turn::Waiting);
        assert_eq!(turn_status(&live, "s-idle", false), Turn::Finished);
        assert_eq!(
            turn_status(&live, "s-elsewhere", false),
            Turn::Finished,
            "absent: never live here"
        );
        assert_eq!(
            turn_status(&live, "s-waiting", true),
            Turn::Finished,
            "the guard's error fails open"
        );
    }

    /// A chat the observer does not hold rings once per wait; a held chat never rings here (its prompt came as an
    /// event or in its resume answer); a later guard answer that sees the chat run or finish forgets the wait, so
    /// the next one rings again.
    #[test]
    fn the_waiting_rule_rings_once_per_wait_for_a_chat_not_held() {
        let mut waited = Recent::new(RUNG_CAP);
        // Not held: the first guard answer that sees it wait rings, the next ones do not.
        assert!(waiting_rings(Turn::Waiting, false, &mut waited, "s-over"));
        assert!(!waiting_rings(Turn::Waiting, false, &mut waited, "s-over"));
        // Held: nothing, and nothing remembered.
        assert!(!waiting_rings(Turn::Waiting, true, &mut waited, "s-held"));
        assert!(!waited.contains("s-held"));
        // The turn works on: the wait is forgotten...
        assert!(!waiting_rings(Turn::Running, false, &mut waited, "s-over"));
        assert!(!waited.contains("s-over"));
        // ...so the next wait rings again...
        assert!(waiting_rings(Turn::Waiting, false, &mut waited, "s-over"));
        // ...and a finished turn is forgotten the same way.
        assert!(!waiting_rings(Turn::Finished, false, &mut waited, "s-over"));
        assert!(waiting_rings(Turn::Waiting, false, &mut waited, "s-over"));
    }
}

/// karga-dev #25: one server, one push state, one observer per bot. Each bot's pass reads the marks the last
/// pass of the same bot wrote, whatever another bot's pass wrote in between.
#[cfg(test)]
mod sweep_tests {
    use super::*;

    fn row(id: &str, title: &str, source: &str, count: i64) -> serde_json::Value {
        serde_json::json!({
            "id": id, "resolved_id": id, "title": title, "source": source,
            "message_count": count, "started_at": 1.0,
        })
    }

    fn temp_state(name: &str) -> (std::path::PathBuf, crate::fcm::PushState) {
        let dir = std::env::temp_dir().join(format!("karga-sweep-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("state.json");
        (dir, crate::fcm::PushState::load(path))
    }

    /// One observer's pass as `process_list` runs it: read against the table, then this bot's marks written.
    fn sweep(
        state: &crate::fcm::PushState,
        chats: &crate::wire::Chats,
        bot: &str,
        rows: &[serde_json::Value],
        first: bool,
    ) -> Vec<(String, i64)> {
        let old = state.sweep_marks();
        let pass = Observer::read_pass(bot, chats, &HashSet::new(), first, &old, rows);
        state.set_sweep_marks_for(bot, pass.marks);
        pass.growth
    }

    #[test]
    fn two_bots_that_both_track_chats_report_no_growth_on_their_second_sweep() {
        let (dir, state) = temp_state("two-bots");
        let chats = crate::wire::Shared::in_memory().chats;
        // Each bot's listing: a chat of the phone's, and that bot's own Bot Chat. The ops chat is one Hermes
        // up to 0.23.4 marked `karga` itself; the lab chat is one 1.0.0 stores as a plain local chat, which
        // karga-core knows by its id.
        chats.remember(["lab-chat"]);
        let ops = [
            row("ops-chat", "Deploy notes", "karga", 11),
            row("ops-bot-chat", "Bot Chat", "local", 2),
        ];
        let lab = [
            row("lab-chat", "Lab notes", "local", 8),
            row("lab-bot-chat", "Bot Chat", "local", 4),
        ];

        // The baselines, one per observer.
        assert!(sweep(&state, &chats, "ops", &ops, true).is_empty());
        assert!(sweep(&state, &chats, "lab", &lab, true).is_empty());
        let marks = state.sweep_marks();
        assert_eq!(marks.len(), 4, "both bots' marks are in the one table");

        // The second sweep of each, in both orders: nothing grew, so nothing is pushed. Before karga-dev #25
        // each pass replaced the whole table, the other bot's marks went with it, and its next pass read
        // every tracked chat as new: deltas 11 and 2, 8 and 4, every five minutes.
        assert!(
            sweep(&state, &chats, "ops", &ops, false).is_empty(),
            "ops: lab's pass did not erase ops's marks"
        );
        assert!(
            sweep(&state, &chats, "lab", &lab, false).is_empty(),
            "lab: ops's pass did not erase lab's marks"
        );
        assert!(sweep(&state, &chats, "lab", &lab, false).is_empty());
        assert!(sweep(&state, &chats, "ops", &ops, false).is_empty());

        // A row that did grow is still reported, by its own bot, with its delta.
        let grown = [
            row("ops-chat", "Deploy notes", "karga", 13),
            row("ops-bot-chat", "Bot Chat", "local", 2),
        ];
        assert_eq!(
            sweep(&state, &chats, "ops", &grown, false),
            vec![("ops-chat".to_string(), 2)]
        );
        assert!(sweep(&state, &chats, "lab", &lab, false).is_empty());

        // The table survives the file, each mark under its bot.
        let again = crate::fcm::PushState::load(dir.join("state.json"));
        let marks = again.sweep_marks();
        assert_eq!(marks.len(), 4);
        assert_eq!(marks["ops-chat"].bot, "ops");
        assert_eq!(marks["ops-chat"].message_count, 13);
        assert_eq!(marks["lab-chat"].bot, "lab");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_mark_from_before_the_bots_still_stands_until_its_bot_lists_its_row_again() {
        let (dir, _) = temp_state("before-bots");
        let path = dir.join("state.json");
        // The shape the file had before karga-dev #25: no bot in a mark.
        std::fs::write(
            &path,
            r#"{"devices":{},"sweep":{"x":{"message_count":5,"resolved_id":"x","source":"karga"}}}"#,
        )
        .unwrap();
        let state = crate::fcm::PushState::load(path.clone());
        let chats = crate::wire::Shared::in_memory().chats;
        let ops = [row("x", "Notes", "karga", 5)];

        // The first pass after the change finds the old mark: no phantom growth.
        assert!(sweep(&state, &chats, "ops", &ops, false).is_empty());
        assert_eq!(
            state.sweep_marks()["x"].bot,
            "ops",
            "and the mark is ops's from now on"
        );

        // Another bot's pass leaves a row it does not list alone, tagged or not.
        std::fs::write(
            &path,
            r#"{"devices":{},"sweep":{"x":{"message_count":5,"resolved_id":"x","source":"karga"}}}"#,
        )
        .unwrap();
        let state = crate::fcm::PushState::load(path);
        assert!(sweep(&state, &chats, "lab", &[row("y", "Lab", "karga", 3)], true).is_empty());
        let marks = state.sweep_marks();
        assert_eq!(marks.len(), 2, "x, from before the bots, and y");
        assert_eq!(marks["x"].bot, "", "untouched: it is not lab's to replace");
        let _ = std::fs::remove_dir_all(&dir);
    }
}
