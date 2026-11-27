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
//! - turns completion-class events into a debounced doorbell and
//!   approval-class server requests into an immediate one;
//! - runs the 5-minute `session.list` sweep with high-water marks in the
//!   push state file (`message_count` only — the bulk listing carries no
//!   `live_message_count`, contract §3 N12 correction);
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

/// Approval-class server→client requests (contract §3 trigger table).
const APPROVAL_METHODS: [&str; 4] = ["approval", "clarify", "sudo", "secret"];
/// Completion-class events that arm the debounce.
const COMPLETE_EVENT: &str = "message.complete";
/// Cancel-class events: log-only, never push.
const CANCEL_EVENTS: [&str; 2] = ["request.cancel", "approval.cancelled"];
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
    /// Trigger label of the running pass: "sweep" (300 s backstop) or
    /// "reply" (sessions.changed).
    via: &'static str,
    /// Trailing-edge timer armed by `sessions.changed` (N12.7).
    changed_at: Option<tokio::time::Instant>,
}
/// A sleep deadline that never fires within a daemon's lifetime.
const FAR_FUTURE: Duration = Duration::from_secs(86_400 * 365 * 50);

type Ws = WebSocketStream<MaybeTlsStream<TcpStream>>;

/// Spawn the observer task. `None` (nothing spawned) when push is disabled —
/// the daemon then runs exactly as before N12.
pub fn spawn(
    cfg: Config,
    hub: PushHub,
    live: LiveDevices,
    metrics: Arc<Metrics>,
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
    // K68: the Bot Chat held is the one of the profile the server's phones reach, never `[push] profile`.
    let pcfg = PushConfig { profile: cfg.profile.clone(), ..cfg.push.clone() };
    Some(tokio::spawn(async move {
        let mut obs = Observer {
            hub,
            live,
            metrics,
            held: HashSet::new(),
            baselined: false,
            next_id: 1,
        };
        obs.run(upstream, pcfg).await;
    }))
}

struct Observer {
    hub: PushHub,
    live: LiveDevices,
    metrics: Arc<Metrics>,
    /// Session ids this connection holds (Bot Chat + sweep growth resumes).
    held: HashSet<String>,
    /// First successful `session.list` baselines without pushing.
    baselined: bool,
    next_id: u64,
}

impl Observer {
    async fn run(&mut self, upstream: String, pcfg: PushConfig) {
        let mut backoff = BACKOFF_START;
        let mut auth_warned = false; // 401/403 WARN said once per refusal streak
        loop {
            // N12.3: same dial as the proxy's upstream leg (proxy.rs) —
            // tokened URL, 16 MiB buffered-message cap (tungstenite defaults
            // to 64 MiB), TCP_NODELAY on the loopback leg.
            match tokio_tungstenite::connect_async_with_config(
                upstream.as_str(),
                Some(TsWsConfig {
                    max_message_size: Some(MAX_MESSAGE_BYTES),
                    ..Default::default()
                }),
                true,
            )
            .await
            {
                Ok((ws, _)) => {
                    self.metrics.observer_reconnect();
                    tracing::info!("observer (re)connected");
                    auth_warned = false;
                    let ready = self.session(ws, &pcfg).await;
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
                        tracing::warn!(error = %e, "observer connect failed");
                    }
                }
            }
            tracing::info!(?backoff, "observer reconnecting");
            tokio::time::sleep(backoff).await;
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
            let mut debounce_sleep = Box::pin(tokio::time::sleep_until(debounce.unwrap_or(far)));
            let mut sweep_sleep = Box::pin(tokio::time::sleep_until(next_sweep));
            let mut changed_sleep =
                Box::pin(tokio::time::sleep_until(flow.changed_at.unwrap_or(far)));
            let mut ping_sleep = Box::pin(tokio::time::sleep_until(next_ping));
            let (mut debounced, mut swept, mut triggered, mut pinged) =
                (false, false, false, false);

            let msg = tokio::select! {
                m = ws.next() => m,
                _ = &mut debounce_sleep => { debounced = true; None }
                _ = &mut sweep_sleep => { swept = true; None }
                _ = &mut changed_sleep => { triggered = true; None }
                _ = &mut ping_sleep => { pinged = true; None }
            };

            if debounced {
                debounce = None;
                self.fire("complete").await;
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
                if flow.pending_list.is_none() && flow.pending_active.is_none() {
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
                    // Previous sweep still unanswered; retry soon.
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
            // Only the sweep list carries state.
            Some(FrameKind::Response { id, result, error }) => {
                if let Some(want) = flow.pending_list {
                    if responds_to(&id, want) {
                        flow.pending_list = None;
                        if let Some(result) = result {
                            let rows = result["sessions"].as_array().cloned().unwrap_or_default();
                            let (marks, growth) = self.process_list(ws, &rows, pcfg).await;
                            if growth.is_empty() {
                                // No growth: finalize now.
                                self.hub.state().set_sweep_marks(marks);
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
                            // `working`/`waiting`/`starting` = a turn still
                            // runs on it (server.py:3031-3038); `idle` or
                            // absent = finished (or never live here).
                            let running = !fail_open
                                && live.iter().any(|l| {
                                    l["session_key"].as_str() == Some(sid.as_str())
                                        && matches!(
                                            l["status"].as_str(),
                                            Some("working" | "waiting" | "starting")
                                        )
                                });
                            if running {
                                // Keep the PRIOR mark: the delta stays
                                // pending until the turn finishes.
                                match old.get(&sid) {
                                    Some(prior) => {
                                        marks.insert(sid.clone(), prior.clone());
                                    }
                                    None => {
                                        marks.remove(&sid);
                                    }
                                }
                            } else {
                                finished.push((sid, delta));
                            }
                        }
                        // Marks are swapped atomically (state file 0600).
                        self.hub.state().set_sweep_marks(marks);
                        if !finished.is_empty() {
                            for (sid, delta) in &finished {
                                tracing::info!(
                                    sid = %sid, delta, via = flow.via,
                                    "growth push: turn finished"
                                );
                            }
                            self.metrics.sweep_growth_push();
                            self.fire(flow.via).await;
                        }
                    }
                }
                // capabilities/ping/resume replies: nothing to act on.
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
                    // this fresh pull to re-see.
                    flow.pending_active = None;
                    flow.pending_marks = None;
                    flow.pending_growth.clear();
                    flow.pending_list = Some(id);
                }
                t if t == COMPLETE_EVENT => {
                    // Debounce: bursts collapse into one doorbell; a
                    // device connecting in between suppresses at fire
                    // time (live check) — same net effect as cancelling.
                    *debounce =
                        Some(tokio::time::Instant::now() + Duration::from_secs(pcfg.debounce_secs));
                }
                t if CANCEL_EVENTS.contains(&t) => {
                    tracing::debug!(etype = %t, "observer: cancel-class event (no push)");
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
            // the wake fetch fetches everything). NEVER answer or decline.
            Some(FrameKind::ServerRequest { method }) => {
                if APPROVAL_METHODS.contains(&method.as_str()) {
                    *debounce = None;
                    self.fire("approval").await;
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

    /// The pass body: baseline-or-grow against the state-file marks, hold
    /// management, resume fan-out. `message_count` only (contract §3 N12
    /// correction — the bulk listing omits `live_message_count`). Returns
    /// the candidate marks + growth; the CALLER finalizes (no growth →
    /// write; growth → the `session.active_list` running-guard first, so
    /// a still-running turn keeps its prior mark and stays pending).
    async fn process_list(
        &mut self,
        ws: &mut Ws,
        rows: &[serde_json::Value],
        pcfg: &PushConfig,
    ) -> (HashMap<String, SweepMark>, Vec<(String, i64)>) {
        let old = self.hub.state().sweep_marks();
        let first_run = !self.baselined;
        let mut new_marks: HashMap<String, SweepMark> = HashMap::new();
        let mut growth: Vec<(String, i64)> = Vec::new();
        let mut to_resume: Vec<String> = Vec::new();

        for row in rows {
            let (Some(id), title, source) = (
                row["id"].as_str(),
                row["title"].as_str().unwrap_or(""),
                row["source"].as_str().unwrap_or(""),
            ) else {
                continue;
            };
            // Tracked rows: the phone's own sessions + the Bot Chat tip.
            let tracked = source == "karga" || title == "Bot Chat";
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
                    growth.push((id.to_string(), delta));
                }
            }
            new_marks.insert(
                id.to_string(),
                SweepMark {
                    message_count: count,
                    resolved_id: resolved.clone(),
                    source: source.to_string(),
                },
            );
            // Hold management: Bot Chat is always held; a karga row with
            // growth is held so later turns arrive live (cap 16).
            if title == "Bot Chat" && !self.held.contains(id) {
                to_resume.push(id.to_string());
            } else if source == "karga"
                && !self.held.contains(id)
                && growth.iter().any(|(g, _)| g == id)
                && self.held.len() + to_resume.len() < HOLD_CAP
            {
                to_resume.push(id.to_string());
            }
        }

        // The CALLER swaps the marks once growth is decided (0600 rewrite).
        if first_run {
            tracing::info!("sweep baseline");
            self.baselined = true;
        }

        for sid in &to_resume {
            // Stored-id resume (the dashboard stamps the live-consumer lease
            // itself); source/profile per R4c §2.3. The profile is the
            // server's own (K68), which is also the dashboard's launch
            // profile; empty → null → that launch profile.
            let profile = if pcfg.profile.is_empty() {
                serde_json::Value::Null
            } else {
                serde_json::json!(pcfg.profile)
            };
            self.send(
                ws,
                "session.resume",
                serde_json::json!({
                    "session_id": sid,
                    "source": "karga",
                    "profile": profile,
                }),
            )
            .await;
            self.held.insert(sid.clone());
        }

        if !growth.is_empty() {
            for (sid, delta) in &growth {
                tracing::debug!(sid = %sid, delta, "sweep growth (guard pending)");
            }
        }
        (new_marks, growth)
    }

    /// Fan a trigger out to every registered device, suppressed per device
    /// while its `/ws` session is live (it received the same frame live).
    async fn fire(&self, trigger: &str) {
        for (fp, _token) in self.hub.state().registered() {
            if self.live.count(&fp) > 0 {
                self.metrics.push_debounced_suppressed();
                tracing::debug!(device = %fp, trigger, "push suppressed: device attached");
                continue;
            }
            self.hub.push_now(&fp, trigger).await;
        }
    }

    /// Send one JSON-RPC request; returns its id (0 on send failure, which
    /// the caller treats as a dead connection).
    async fn send(&mut self, ws: &mut Ws, method: &str, params: serde_json::Value) -> u64 {
        let id = self.next_id;
        self.next_id += 1;
        let frame = serde_json::json!({
            "jsonrpc": "2.0",
            "id": id,
            "method": method,
            "params": params,
        });
        match ws.send(Message::Text(frame.to_string())).await {
            Ok(()) => id,
            Err(e) => {
                tracing::warn!(method, error = %e, "observer: send failed");
                0
            }
        }
    }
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
    /// something (the method IS the request name).
    ServerRequest { method: String },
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
                    Some(FrameKind::ServerRequest { method }) if method == m),
                "{m} must classify as a server request"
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
