//! N12 observer e2e: the push-wake observer against a scripted mock gateway
//! (real WS, contract-shaped frames — `docs/contracts/push-wake.md` §3).
#![allow(clippy::too_many_arguments)]

use crate::common::*;
use crate::push_routes::{fcm_token, fp_of};
use axum::extract::ws::{Message as AxMessage, WebSocket, WebSocketUpgrade};
use axum::extract::{Query, State};
use axum::http::StatusCode;
use axum::routing::get;
use axum::Router;
use ed25519_dalek::SigningKey;
use futures_util::{SinkExt, StreamExt};
use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::net::TcpListener;
use tokio::sync::mpsc;

/// One real dashboard turn (PM live capture, 2026-10-08, anonymised —
/// docs/briefs/N12.4). The mock's ready frame and the tests' injected
/// frames come from here, so the suite speaks the REAL envelope, never a
/// re-invented one (N12.4).
const FIXTURE: &str = include_str!("../fixtures/N12.4-real-gateway-frames-2026-10-08.json");

fn fixture_frames() -> Vec<serde_json::Value> {
    serde_json::from_str(FIXTURE).expect("fixture parses")
}

// ── Scripted mock gateway ──────────────────────────────────────────────────

/// Shared mock state, cloned into the axum handler for every connection.
#[derive(Clone)]
struct GwState {
    received: Arc<Mutex<Vec<serde_json::Value>>>,
    rows: Arc<Mutex<Vec<serde_json::Value>>>,
    /// `session.active_list` rows the mock answers with — the live
    /// registry (REAL shape, tui_gateway/server.py:3048-3069: current,
    /// id, last_active, message_count, model, preview, session_key,
    /// started_at, status, title; status ∈ waiting|starting|working|idle
    /// per _session_live_status server.py:3031-3038).
    live: Arc<Mutex<Vec<serde_json::Value>>>,
    /// When set, `session.active_list` answers a JSON-RPC error instead
    /// (the fail-open lane).
    active_list_error: Arc<std::sync::atomic::AtomicBool>,
    /// `session.history` answers by session id, as the test scripts them
    /// (`{count, messages}`); an unscripted session answers an empty history.
    history: Arc<Mutex<HashMap<String, serde_json::Value>>>,
    /// `session.resume` answers by session id, as the test scripts them
    /// ([MockGateway::set_resume]); an unscripted session is answered `{session_id}`.
    resumes: Arc<Mutex<HashMap<String, serde_json::Value>>>,
    /// Sessions whose `session.resume` is refused, by id: the error object
    /// ([MockGateway::fail_resume]).
    resume_errors: Arc<Mutex<HashMap<String, serde_json::Value>>>,
    /// The rows listed to one bot alone, by the `profile` its `session.list`
    /// names ([MockGateway::set_rows_for]); a bot with none gets `rows`.
    bot_rows: Arc<Mutex<HashMap<String, Vec<serde_json::Value>>>>,
    /// The connections attached to a session: those that resumed it. As in
    /// Hermes, only they receive a session's events
    /// ([MockGateway::inject_to]).
    attached: Arc<Mutex<HashMap<String, Vec<mpsc::UnboundedSender<AxMessage>>>>>,
    sinks: Arc<Mutex<Vec<mpsc::UnboundedSender<AxMessage>>>>,
    /// Answers a connection holds back for a while, by method
    /// ([MockGateway::hold_answers]).
    holds: Arc<Mutex<HashMap<String, Duration>>>,
}

/// A gateway that speaks the real frame shapes and — like the real
/// dashboard (N12.3) — REFUSES a WS whose upgrade URL lacks
/// `?token=<TOKEN>` with HTTP 403. On an accepted connection it sends
/// `gateway.ready` first, gives canned replies to
/// `client.capabilities`/`session.list`/`session.resume`/`ping`, records
/// every frame it receives, forwards anything the test injects
/// (events, server→client requests) to every connection, and sends a
/// session's events only to the connections that resumed it, as Hermes does
/// ([`MockGateway::inject_to`]).
struct MockGateway {
    addr: SocketAddr,
    received: Arc<Mutex<Vec<serde_json::Value>>>,
    rows: Arc<Mutex<Vec<serde_json::Value>>>,
    live: Arc<Mutex<Vec<serde_json::Value>>>,
    active_list_error: Arc<std::sync::atomic::AtomicBool>,
    history: Arc<Mutex<HashMap<String, serde_json::Value>>>,
    resumes: Arc<Mutex<HashMap<String, serde_json::Value>>>,
    resume_errors: Arc<Mutex<HashMap<String, serde_json::Value>>>,
    bot_rows: Arc<Mutex<HashMap<String, Vec<serde_json::Value>>>>,
    inject_tx: mpsc::UnboundedSender<(Option<String>, serde_json::Value)>,
    close_tx: mpsc::UnboundedSender<()>,
    holds: Arc<Mutex<HashMap<String, Duration>>>,
}

impl MockGateway {
    async fn spawn() -> Self {
        let listener = TcpListener::bind("127.0.0.1:0")
            .await
            .expect("bind gateway");
        let addr = listener.local_addr().unwrap();
        let received: Arc<Mutex<Vec<serde_json::Value>>> = Arc::default();
        let rows: Arc<Mutex<Vec<serde_json::Value>>> = Arc::default();
        let live: Arc<Mutex<Vec<serde_json::Value>>> = Arc::default();
        let active_list_error = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let history: Arc<Mutex<HashMap<String, serde_json::Value>>> = Arc::default();
        let resumes: Arc<Mutex<HashMap<String, serde_json::Value>>> = Arc::default();
        let resume_errors: Arc<Mutex<HashMap<String, serde_json::Value>>> = Arc::default();
        let bot_rows: Arc<Mutex<HashMap<String, Vec<serde_json::Value>>>> = Arc::default();
        let attached: Arc<Mutex<HashMap<String, Vec<mpsc::UnboundedSender<AxMessage>>>>> =
            Arc::default();
        let sinks: Arc<Mutex<Vec<mpsc::UnboundedSender<AxMessage>>>> = Arc::default();
        let holds: Arc<Mutex<HashMap<String, Duration>>> = Arc::default();
        let (inject_tx, mut inject_rx) =
            mpsc::unbounded_channel::<(Option<String>, serde_json::Value)>();
        let (close_tx, mut close_rx) = mpsc::unbounded_channel::<()>();

        let app = Router::new().route(
            "/api/ws",
            get(gw_ws).with_state(GwState {
                received: received.clone(),
                rows: rows.clone(),
                live: live.clone(),
                active_list_error: active_list_error.clone(),
                history: history.clone(),
                resumes: resumes.clone(),
                resume_errors: resume_errors.clone(),
                bot_rows: bot_rows.clone(),
                attached: attached.clone(),
                sinks: sinks.clone(),
                holds: holds.clone(),
            }),
        );

        // Send pump: an injected frame goes to every accepted connection
        // (observer AND proxied phones), or to the connections attached to
        // one session, as Hermes sends a session's events only to its
        // viewers; close drops them all.
        tokio::spawn(async move {
            loop {
                tokio::select! {
                    Some((target, frame)) = inject_rx.recv() => {
                        let text = AxMessage::Text(frame.to_string());
                        match target {
                            None => {
                                sinks.lock().unwrap().retain(|tx| tx.send(text.clone()).is_ok());
                            }
                            Some(sid) => {
                                attached
                                    .lock()
                                    .unwrap()
                                    .entry(sid)
                                    .or_default()
                                    .retain(|tx| tx.send(text.clone()).is_ok());
                            }
                        }
                    }
                    Some(()) = close_rx.recv() => {
                        // Test control: close every client (the observer must
                        // reconnect with the bounded backoff).
                        sinks.lock().unwrap().retain(|tx| tx.send(AxMessage::Close(None)).is_ok());
                    }
                    else => break,
                }
            }
        });

        tokio::spawn(async move {
            axum::serve(listener, app).await.expect("serve gateway");
        });
        Self {
            addr,
            received,
            rows,
            live,
            active_list_error,
            history,
            resumes,
            resume_errors,
            bot_rows,
            inject_tx,
            close_tx,
            holds,
        }
    }

    /// Close every accepted connection (gateway restart simulation).
    fn drop_clients(&self) {
        self.close_tx.send(()).expect("close");
    }

    /// Send a frame to every accepted connection.
    fn inject(&self, frame: serde_json::Value) {
        self.inject_tx.send((None, frame)).expect("inject");
    }

    /// Send a frame to the connections that resumed `sid` only: a session's
    /// events reach only the viewers attached to it (`PendingControls`
    /// publishes to the session's stream). A frame for a session nobody
    /// resumed reaches no one.
    fn inject_to(&self, sid: &str, frame: serde_json::Value) {
        self.inject_tx
            .send((Some(sid.to_string()), frame))
            .expect("inject");
    }

    fn set_rows(&self, rows: Vec<serde_json::Value>) {
        *self.rows.lock().unwrap() = rows;
    }

    /// The rows `session.list` answers to the bot `profile` alone, in place
    /// of [Self::set_rows]'s (a server with several bots has a store per bot).
    fn set_rows_for(&self, profile: &str, rows: Vec<serde_json::Value>) {
        self.bot_rows
            .lock()
            .unwrap()
            .insert(profile.to_string(), rows);
    }

    /// Script the `session.resume` answer for `sid`: what it lists as waiting
    /// (`prompts`, `open_requests`) and whatever else the test wants in it.
    /// Ends a refusal set with [Self::fail_resume].
    fn set_resume(&self, sid: &str, result: serde_json::Value) {
        self.resume_errors.lock().unwrap().remove(sid);
        self.resumes.lock().unwrap().insert(sid.to_string(), result);
    }

    /// Make `session.resume` of `sid` answer a refusal, as Hermes answers one
    /// (`4001`, the reason in `data`): session not found.
    fn fail_resume(&self, sid: &str) {
        self.resume_errors.lock().unwrap().insert(
            sid.to_string(),
            serde_json::json!({"code": 4001, "message": "not found", "data": {"reason": "not_found"}}),
        );
    }

    /// Set the live-registry rows `session.active_list` answers with.
    fn set_live(&self, live: Vec<serde_json::Value>) {
        *self.live.lock().unwrap() = live;
    }

    /// Script the transcript `session.history` answers for `sid`.
    fn set_history(&self, sid: &str, messages: Vec<serde_json::Value>) {
        self.history.lock().unwrap().insert(
            sid.to_string(),
            serde_json::json!({"count": messages.len(), "messages": messages}),
        );
    }

    /// Hold every answer to `method` back for `delay` before it leaves, while
    /// the other requests are answered at once: a slow answer, as a loaded
    /// dashboard gives. A request that has already arrived keeps its delay
    /// when [Self::release_answers] ends the hold.
    fn hold_answers(&self, method: &str, delay: Duration) {
        self.holds.lock().unwrap().insert(method.to_string(), delay);
    }

    /// End [Self::hold_answers] for `method`.
    fn release_answers(&self, method: &str) {
        self.holds.lock().unwrap().remove(method);
    }

    /// Make `session.active_list` answer an error (fail-open lane).
    fn fail_active_list(&self) {
        self.active_list_error
            .store(true, std::sync::atomic::Ordering::Relaxed);
    }

    /// Frames the gateway received whose JSON-RPC id equals `id` — the
    /// observer must NEVER appear here for server-request ids.
    fn responses_to(&self, id: u64) -> Vec<serde_json::Value> {
        self.received
            .lock()
            .unwrap()
            .iter()
            .filter(|v| v.get("id").and_then(|i| i.as_u64()) == Some(id))
            .cloned()
            .collect()
    }

    fn method_calls(&self, method: &str) -> Vec<serde_json::Value> {
        self.received
            .lock()
            .unwrap()
            .iter()
            .filter(|v| v["method"] == method)
            .cloned()
            .collect()
    }

    /// The `session.resume` calls for `sid`, by the bot that asked (the
    /// `profile` every `session.*` request of an observer names).
    fn resumes_of(&self, sid: &str) -> Vec<serde_json::Value> {
        self.method_calls("session.resume")
            .into_iter()
            .filter(|v| v["params"]["session_id"] == sid)
            .collect()
    }

    /// Every frame the gateway received, as text: a prompt id must never be
    /// in one that came from the observer.
    fn received_text(&self) -> String {
        self.received
            .lock()
            .unwrap()
            .iter()
            .map(|v| v.to_string())
            .collect::<Vec<_>>()
            .join("\n")
    }

    /// Replay the captured real turn (all 25 frames, in order) to every
    /// connection — the ready envelope, the RPC answers of the capture's
    /// client (string ids), the stream events and the terminal
    /// `message.complete`.
    fn replay_turn(&self) {
        for f in fixture_frames() {
            self.inject(f);
        }
    }

    /// The turn's terminal `message.complete` frame, verbatim.
    fn complete_frame(&self) -> serde_json::Value {
        fixture_frames()[24].clone()
    }

    /// Frames the gateway received that are RPC responses (id without a
    /// method) — the observer must NEVER produce one (it only asks).
    fn response_frames(&self) -> Vec<serde_json::Value> {
        self.received
            .lock()
            .unwrap()
            .iter()
            .filter(|v| v.get("id").is_some() && v.get("method").is_none())
            .cloned()
            .collect()
    }
}

/// The upgrade gate (N12.3): the production dashboard refuses a WS whose
/// upgrade URL lacks the dashboard token with HTTP 403 — the mock must
/// too, or the observer suite cannot see the defect the PM hit live.
/// Everything the sidecar dials (observer and proxied phones) must carry
/// `?token=<TOKEN>`. The token stays in memory (test constant), never in
/// an assertion failure message or log line.
async fn gw_ws(
    Query(params): Query<HashMap<String, String>>,
    ws: WebSocketUpgrade,
    State(st): State<GwState>,
) -> Result<axum::response::Response, StatusCode> {
    match params.get("token") {
        Some(t) if t == TOKEN => Ok(ws.on_upgrade(move |socket| gw_conn(socket, st))),
        _ => Err(StatusCode::FORBIDDEN),
    }
}

/// One accepted connection: same behavior as the raw mock it replaced —
/// `gateway.ready` first, canned replies, every frame recorded.
async fn gw_conn(socket: WebSocket, st: GwState) {
    let (mut sink, mut stream) = socket.split();
    let (tx, mut rx) = mpsc::unbounded_channel::<AxMessage>();
    st.sinks.lock().unwrap().push(tx.clone());
    // First frame of a connection (contract): the REAL gateway.ready
    // envelope, verbatim from the live capture — an event frame, not a
    // bare method frame (N12.4).
    let _ = sink
        .send(AxMessage::Text(
            serde_json::to_string(&fixture_frames()[0]).expect("ready frame"),
        ))
        .await;
    // Writer: outbound channel → socket.
    tokio::spawn(async move {
        while let Some(m) = rx.recv().await {
            if sink.send(m).await.is_err() {
                break;
            }
        }
    });
    // Reader: record + canned replies (same channel).
    while let Some(Ok(AxMessage::Text(txt))) = stream.next().await {
        let Ok(v) = serde_json::from_str::<serde_json::Value>(&txt) else {
            continue;
        };
        st.received.lock().unwrap().push(v.clone());
        let Some(method) = v["method"].as_str().map(str::to_string) else {
            continue;
        };
        let id = v["id"].as_u64().unwrap_or(0);
        let reply = match method.as_str() {
            "client.capabilities" => serde_json::json!({
                "server_requests": ["approval", "clarify", "sudo", "secret"],
                "declines_not_shown": false,
            }),
            "session.list" => {
                // A bot with rows of its own lists those; every other lists the shared rows.
                let profile = v["params"]["profile"].as_str().unwrap_or("");
                let sessions = st
                    .bot_rows
                    .lock()
                    .unwrap()
                    .get(profile)
                    .cloned()
                    .unwrap_or_else(|| st.rows.lock().unwrap().clone());
                serde_json::json!({ "sessions": sessions })
            }
            "session.active_list" => {
                if st
                    .active_list_error
                    .load(std::sync::atomic::Ordering::Relaxed)
                {
                    let err = serde_json::json!({
                        "jsonrpc": "2.0", "id": id,
                        "error": {"code": 5036, "message": "mock active_list failure"},
                    });
                    let _ = tx.send(AxMessage::Text(err.to_string()));
                    continue;
                }
                serde_json::json!({
                    "sessions": st.live.lock().unwrap().clone(),
                })
            }
            "session.resume" => {
                let sid = v["params"]["session_id"].as_str().unwrap_or("").to_string();
                if let Some(err) = st.resume_errors.lock().unwrap().get(&sid).cloned() {
                    // Refused: this connection is not attached to the session.
                    let frame = serde_json::json!({"jsonrpc": "2.0", "id": id, "error": err});
                    let _ = tx.send(AxMessage::Text(frame.to_string()));
                    continue;
                }
                // Attached from here on: the session's events reach this connection.
                st.attached
                    .lock()
                    .unwrap()
                    .entry(sid.clone())
                    .or_default()
                    .push(tx.clone());
                st.resumes
                    .lock()
                    .unwrap()
                    .get(&sid)
                    .cloned()
                    .unwrap_or_else(|| serde_json::json!({ "session_id": sid }))
            }
            "session.history" => st
                .history
                .lock()
                .unwrap()
                .get(v["params"]["session_id"].as_str().unwrap_or(""))
                .cloned()
                .unwrap_or_else(|| serde_json::json!({"count": 0, "messages": []})),
            "ping" => serde_json::json!({"pong": true}),
            _ => {
                continue;
            }
        };
        let resp = serde_json::json!({"jsonrpc": "2.0", "id": id, "result": reply});
        if let Some(delay) = st.holds.lock().unwrap().get(&method).copied() {
            // A held answer leaves from its own task; the loop keeps answering the rest.
            let tx = tx.clone();
            tokio::spawn(async move {
                tokio::time::sleep(delay).await;
                let _ = tx.send(AxMessage::Text(resp.to_string()));
            });
        } else {
            let _ = tx.send(AxMessage::Text(resp.to_string()));
        }
    }
}

// ── Sidecar + observer under test ──────────────────────────────────────────

struct ObsSidecar {
    addr: SocketAddr,
    hub: crate::fcm::PushHub,
    metrics: Arc<crate::metrics::Metrics>,
    _shutdown: Arc<tokio::sync::watch::Sender<bool>>,
}

fn obs_push_cfg(dir: &std::path::Path, sweep_secs: u64) -> crate::config::PushConfig {
    crate::config::PushConfig {
        enabled: true,
        dry_run: true,
        state_file: dir.join("push-state.json"),
        debounce_secs: 1,
        sweep_interval_secs: sweep_secs,
        observer_ping_secs: 120,
        min_push_interval_secs: 0,
        hourly_cap: 100,
        ..Default::default()
    }
}

/// Unique per-spawn temp tag (parallel observer tests used to share one
/// push-state dir and clobber each other).
static OBS_SPAWN_SEQ: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

async fn spawn_obs_sidecar(gw_addr: SocketAddr, sk: &SigningKey) -> ObsSidecar {
    spawn_obs_sidecar_sweep(gw_addr, sk, 1).await
}

/// [spawn_obs_sidecar] with an explicit sweep interval (the N12.7 trigger
/// tests park the backstop far away so only the trigger can push).
async fn spawn_obs_sidecar_sweep(
    gw_addr: SocketAddr,
    sk: &SigningKey,
    sweep_secs: u64,
) -> ObsSidecar {
    let dir = temp_dir(&format!(
        "obs-{}-{}",
        std::process::id(),
        OBS_SPAWN_SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
    ));
    spawn_obs_sidecar_push(gw_addr, sk, obs_push_cfg(&dir, sweep_secs)).await
}

/// [spawn_obs_sidecar_sweep] with the push config given whole (the gate
/// tests set a minimum interval).
async fn spawn_obs_sidecar_push(
    gw_addr: SocketAddr,
    sk: &SigningKey,
    push: crate::config::PushConfig,
) -> ObsSidecar {
    spawn_obs_sidecar_known(gw_addr, sk, push, &[]).await
}

/// [spawn_obs_sidecar_push] for a server that already opened the chats in `known` (`wire.rs`).
async fn spawn_obs_sidecar_known(
    gw_addr: SocketAddr,
    sk: &SigningKey,
    push: crate::config::PushConfig,
    known: &[&str],
) -> ObsSidecar {
    spawn_obs_sidecar_with(gw_addr, sk, push, known, &[]).await
}

/// [spawn_obs_sidecar_known] for a server with other bots (K80): the roster has learned them, as it learns them from
/// the gateway's answer (`runtime::ask_bots`, `spawn_sidecar_with_bots`), so each bot's observer is started.
async fn spawn_obs_sidecar_with(
    gw_addr: SocketAddr,
    sk: &SigningKey,
    push: crate::config::PushConfig,
    known: &[&str],
    bots: &[&str],
) -> ObsSidecar {
    let dir = temp_dir(&format!(
        "obs-{}-{}",
        std::process::id(),
        OBS_SPAWN_SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
    ));
    let cfg = crate::config::Config {
        bind: "127.0.0.1:0".to_string(),
        upstream: format!("ws://{gw_addr}/api/ws"),
        dashboard_token: TOKEN.to_string(),
        devices: vec![crate::config::DeviceEntry::Named {
            name: "phone".into(),
            key: pubkey_b64(sk),
        }],
        idle_timeout_secs: 300,
        dictation: None,
        locale_file: "/nonexistent-locale-en.yaml".into(),
        profile: "default".to_string(),
        bots: vec![],
        hermes_root: "/nonexistent-hermes".into(),
        media: Default::default(),
        push,
        notifications: Default::default(),
    };
    let devices = crate::config::DeviceStore::new(cfg.device_keys().expect("keys"));
    let metrics = Arc::new(crate::metrics::Metrics::default());
    let hub = crate::fcm::PushHub::production(&cfg.push, metrics.clone()).expect("hub");
    // One registered device, registered directly (the route is covered in
    // push.rs; here we test the observer).
    hub.state().register(&fp_of(sk), &fcm_token("obs"), 0);
    let live = crate::proxy::LiveDevices::default();
    // The wire step's shared part and the bots: one each for the observer and the router, as in the daemon.
    let bots_roster = crate::bots::Roster::new(&cfg.profile);
    let listed: Vec<(String, bool)> = bots.iter().map(|name| ((*name).to_owned(), true)).collect();
    bots_roster.learn(&listed);
    let wire = crate::wire::Shared::load(&dir, bots_roster.clone());
    wire.chats.remember(known.iter().copied());
    let _observer = crate::observer::spawn(
        cfg.clone(),
        hub.clone(),
        live.clone(),
        metrics.clone(),
        wire.clone(),
        bots_roster.clone(),
    )
    .expect("observer spawned (push enabled)");
    let (tx, _rx) = tokio::sync::watch::channel(false);
    let shutdown = Arc::new(tx);
    let app = crate::proxy::router_with_push(
        cfg,
        devices,
        shutdown.clone(),
        crate::pairing::PairingSessions::new(dir.join("pairing.json")),
        dir.join("cfg.toml"),
        hub.clone(),
        live,
        metrics.clone(),
        wire,
        bots_roster,
    );
    let listener = TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind sidecar");
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(
            listener,
            app.into_make_service_with_connect_info::<SocketAddr>(),
        )
        .await
        .expect("server");
    });
    ObsSidecar {
        addr,
        hub,
        metrics,
        _shutdown: shutdown,
    }
}

fn event(etype: &str, payload: serde_json::Value) -> serde_json::Value {
    // The REAL envelope (contract + fixture): the event name is
    // params.type, the session is params.session_id, the body is
    // params.payload (N12.4).
    serde_json::json!({
        "jsonrpc": "2.0",
        "method": "event",
        "params": {"type": etype, "session_id": "s-live", "payload": payload},
    })
}

fn server_request(method: &str, id: u64, session_id: &str) -> serde_json::Value {
    serde_json::json!({
        "jsonrpc": "2.0",
        "id": id,
        "method": method,
        "params": {"session_id": session_id, "request_id": "r1"},
    })
}

/// A prompt event as Hermes 1.0 publishes it (`PendingControls.register` and
/// `register_clarify`) to the viewers attached to `session_id`: the payload
/// names the prompt (`prompt_id`), the generation and the kind, beside the
/// question or the command. Those the observer never reads; here they are
/// the mock's own words.
fn prompt_event(etype: &str, session_id: &str, prompt_id: &str) -> serde_json::Value {
    let kind = if etype.starts_with("approval") {
        "approval"
    } else {
        "clarify"
    };
    let mut payload = serde_json::json!({
        "kind": kind, "prompt_id": prompt_id, "execution_generation": 3,
    });
    if kind == "approval" {
        payload["command"] = serde_json::json!("rm -rf build");
        payload["choices"] = serde_json::json!(["once", "deny", "session", "always"]);
    } else {
        payload["question"] = serde_json::json!("Which folder?");
        payload["choices"] = serde_json::json!(["a", "b"]);
        payload["multi_select"] = serde_json::json!(false);
    }
    serde_json::json!({
        "jsonrpc": "2.0",
        "method": "event",
        "params": {"type": etype, "session_id": session_id, "payload": payload},
    })
}

/// A prompt's `*.settled` event: the prompt id and its generation, nothing else.
fn settled_event(etype: &str, session_id: &str, prompt_id: &str) -> serde_json::Value {
    serde_json::json!({
        "jsonrpc": "2.0",
        "method": "event",
        "params": {
            "type": etype, "session_id": session_id,
            "payload": {"prompt_id": prompt_id, "execution_generation": 3},
        },
    })
}

/// A `session.resume` answer that lists what waits in `sid`: `prompts` is
/// `PendingControls.snapshot` (kind and `prompt_id`), `open_requests` is
/// `session_server_requests.open_requests` (`id`, `method`). An entry is
/// `(id, kind | method)`.
fn resume_answer(sid: &str, prompts: &[(&str, &str)], open: &[(&str, &str)]) -> serde_json::Value {
    serde_json::json!({
        "session_id": sid, "stored_session_id": sid, "running": true,
        "execution_generation": 3,
        "prompts": prompts.iter().map(|(id, kind)| serde_json::json!({
            "kind": kind, "prompt_id": id, "execution_generation": 3,
        })).collect::<Vec<_>>(),
        "open_requests": open.iter().map(|(id, method)| serde_json::json!({
            "id": id, "method": method, "params": {"session_id": sid},
        })).collect::<Vec<_>>(),
    })
}

fn row(
    id: &str,
    title: &str,
    source: &str,
    count: i64,
    resolved_id: Option<&str>,
) -> serde_json::Value {
    let mut r = serde_json::json!({
        "id": id, "title": title, "source": source,
        "message_count": count, "preview": "", "started_at": 1,
    });
    if let Some(rid) = resolved_id {
        r["resolved_id"] = serde_json::json!(rid);
    }
    r
}

/// A live-registry row in the REAL `session.active_list` shape
/// (tui_gateway/server.py:3048-3069; status per _session_live_status
/// server.py:3031-3038: waiting|starting|working|idle — `working` is the
/// running turn).
fn live_row(session_key: &str, status: &str) -> serde_json::Value {
    serde_json::json!({
        "current": false, "id": "live-1", "last_active": 1.0,
        "message_count": 2, "model": "", "preview": "",
        "session_key": session_key, "started_at": 1.0,
        "status": status, "title": "",
    })
}

async fn wait_until(what: &str, timeout: Duration, f: impl Fn() -> bool) {
    let start = Instant::now();
    while !f() {
        if start.elapsed() > timeout {
            panic!("timed out waiting for {what}");
        }
        tokio::time::sleep(Duration::from_millis(25)).await;
    }
}

/// [wait_until] that says what the sidecar and the gateway were doing when
/// the time ran out, so a failure on a loaded runner explains itself.
async fn wait_until_else(
    what: &str,
    timeout: Duration,
    f: impl Fn() -> bool,
    explain: impl Fn() -> String,
) {
    let start = Instant::now();
    while !f() {
        if start.elapsed() > timeout {
            panic!("timed out waiting for {what}: {}", explain());
        }
        tokio::time::sleep(Duration::from_millis(25)).await;
    }
}

async fn wait_for_method(gw: &MockGateway, method: &str) {
    wait_until(method, Duration::from_secs(5), || {
        !gw.method_calls(method).is_empty()
    })
    .await;
}

// ── Tests ──────────────────────────────────────────────────────────────────

/// The approval-withdraw trap (R4c §2.4): advertise `server_requests`, then
/// NEVER answer or decline — answering can resolve an approval, declining
/// can withdraw one. Silence is the safe state; the wake fetch answers.
#[tokio::test]
async fn observer_advertises_and_never_answers_server_requests() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(21);
    gw.set_rows(vec![row("s-bot", "Bot Chat", "dashboard", 5, None)]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;

    // Connect sequence: capabilities (server_requests=true) → list → hold
    // the Bot Chat row via session.resume.
    wait_for_method(&gw, "client.capabilities").await;
    let caps = gw.method_calls("client.capabilities")[0].clone();
    assert_eq!(caps["params"]["server_requests"], true, "must advertise");
    wait_for_method(&gw, "session.resume").await;
    let resume = gw.method_calls("session.resume")[0].clone();
    assert_eq!(resume["params"]["session_id"], "s-bot");
    assert_eq!(resume["params"]["source"], "karga");

    // An approval server request: pushed immediately, NEVER answered.
    gw.inject(server_request("approval", 700, "s-bot"));
    wait_until("approval push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert!(
        gw.responses_to(700).is_empty(),
        "observer must never answer a server request"
    );
    assert_eq!(sc.metrics.snapshot().observer_reconnects, 1);

    // Hermes 1.0 asks with events, to the attached viewer: rung for the same
    // way, NEVER answered, and no frame that leaves the observer names a prompt.
    gw.inject_to("s-bot", prompt_event("clarify.request", "s-bot", "pr-e1"));
    wait_until("question push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 2
    })
    .await;
    gw.inject_to("s-bot", prompt_event("approval.request", "s-bot", "pr-e2"));
    wait_until("approval event push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 3
    })
    .await;
    gw.inject_to("s-bot", settled_event("clarify.settled", "s-bot", "pr-e1"));
    gw.inject_to("s-bot", settled_event("approval.settled", "s-bot", "pr-e2"));
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert!(
        gw.response_frames().is_empty(),
        "observer must never answer a prompt event"
    );
    assert!(
        !gw.received_text().contains("pr-e"),
        "no frame that leaves the observer names a prompt"
    );
    assert_eq!(sc.metrics.snapshot().push_sent, 3);
}

/// Completion-class triggers debounce; the pending doorbell is suppressed
/// while the device has a live proxied /ws session.
#[tokio::test]
async fn completion_debounces_and_suppresses_when_live() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(22);
    gw.set_rows(vec![]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "client.capabilities").await;

    // No device attached: the turn's terminal complete (real frame)
    // fires after the 1 s debounce.
    gw.inject(gw.complete_frame());
    wait_until("debounced push", Duration::from_secs(10), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;

    // Bursts collapse: more real completes within the window do not stack.
    gw.inject(gw.complete_frame());
    gw.inject(gw.complete_frame());
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 2, "one push for the burst");

    // Device attached (a real proxied /ws through this sidecar): the fire
    // is suppressed — the phone received the same frame live.
    let phone = signed_connect(sc.addr, &sk).await.expect("phone ws");
    tokio::time::sleep(Duration::from_millis(200)).await;
    gw.inject(gw.complete_frame());
    wait_until("suppression counter", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_debounced_suppressed >= 1
    })
    .await;
    assert_eq!(sc.metrics.snapshot().push_sent, 2, "no push while attached");

    // Detach: the next trigger pushes again.
    drop(phone);
    tokio::time::sleep(Duration::from_millis(400)).await;
    gw.inject(gw.complete_frame());
    wait_until("post-detach push", Duration::from_secs(10), || {
        sc.metrics.snapshot().push_sent == 3
    })
    .await;
}

/// Approval-class triggers are immediate and supersede a pending debounce
/// (one push, not two); cancel-class events never push.
#[tokio::test]
async fn approval_is_immediate_and_cancels_the_debounce() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(23);
    gw.set_rows(vec![]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "client.capabilities").await;

    // Complete (debounce armed) immediately followed by approval.
    gw.inject(gw.complete_frame());
    gw.inject(server_request("clarify", 701, "s1"));
    wait_until("approval push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;

    // The cancelled debounce must not add a second push.
    tokio::time::sleep(Duration::from_millis(1600)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 1, "debounce was cancelled");

    // Cancel-class frames: bookkeeping only — no push, no crash.
    gw.inject(event(
        "request.cancel",
        serde_json::json!({"request_id": "r1"}),
    ));
    gw.inject(event(
        "approval.cancelled",
        serde_json::json!({"request_id": "r1"}),
    ));
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 1);
    // And the clarify request was never answered.
    assert!(gw.responses_to(701).is_empty());
}

/// The sweep: first list baselines; growth in `message_count` (the only
/// signal — the bulk listing omits live_message_count) pushes and resumes
/// unheld Karga rows; untracked rows are ignored; a held row is not
/// resumed twice.
#[tokio::test]
async fn sweep_baselines_then_pushes_on_growth() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(24);
    gw.set_rows(vec![
        row("s-bot", "Bot Chat", "dashboard", 5, None),
        row("s-cli", "cli scratch", "cli", 9, None),
    ]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "session.resume").await;

    // Baseline happened; one sweep tick later still no push (no growth).
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 0, "baseline does not push");

    // Growth: Bot Chat +2, untracked cli +50 (ignored), new Karga row
    // with 3 messages (growth from zero + resume).
    gw.set_rows(vec![
        row("s-bot", "Bot Chat", "dashboard", 7, None),
        row("s-cli", "cli scratch", "cli", 59, None),
        row("s-new", "phone chat", "karga", 3, None),
    ]);
    wait_until("sweep growth push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;
    assert_eq!(sc.metrics.snapshot().sweep_growth_pushes, 1);

    // The new Karga row was resumed exactly once (now held).
    wait_until("s-new resume", Duration::from_secs(5), || {
        gw.method_calls("session.resume")
            .iter()
            .any(|v| v["params"]["session_id"] == "s-new")
    })
    .await;
    tokio::time::sleep(Duration::from_millis(1500)).await;
    let s_new_resumes = gw
        .method_calls("session.resume")
        .iter()
        .filter(|v| v["params"]["session_id"] == "s-new")
        .count();
    assert_eq!(s_new_resumes, 1, "held rows are not re-resumed");

    // Marks live in the state file (contract §2.4 sweep table).
    let marks = sc.hub.state().sweep_marks();
    assert_eq!(marks["s-bot"].message_count, 7);
    assert_eq!(marks["s-new"].message_count, 3);
    assert!(
        !marks.contains_key("s-cli"),
        "untracked rows never enter the sweep state"
    );
}

/// Hermes 1.0.0 stores a chat opened through its gateway as a plain local chat — nothing says Karga opened it.
/// The observer tells Karga's chats by the list karga-core keeps (`wire.rs`), so such a chat is tracked, held
/// and pushed for exactly like a row Hermes marks `karga` itself.
#[tokio::test]
async fn a_chat_karga_opened_is_tracked_whatever_hermes_stores_as_its_source() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(36);
    // A chat the phone opened through a Hermes behind a session authority: listed as a local one.
    gw.set_rows(vec![
        row("s-mine", "phone chat", "local", 4, None),
        row("s-cli", "cli scratch", "cli", 9, None),
    ]);
    let dir = temp_dir(&format!(
        "obs-known-{}-{}",
        std::process::id(),
        OBS_SPAWN_SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
    ));
    let sc = spawn_obs_sidecar_known(gw.addr, &sk, obs_push_cfg(&dir, 1), &["s-mine"]).await;
    wait_for_method(&gw, "session.list").await;
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 0, "baseline does not push");

    // It grew: the push goes out, and the chat is held for its next turns.
    gw.set_rows(vec![
        row("s-mine", "phone chat", "local", 6, None),
        row("s-cli", "cli scratch", "cli", 59, None),
    ]);
    wait_until("sweep growth push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;
    assert_eq!(sc.metrics.snapshot().sweep_growth_pushes, 1);
    wait_until("s-mine held", Duration::from_secs(5), || {
        gw.method_calls("session.resume")
            .iter()
            .any(|v| v["params"]["session_id"] == "s-mine")
    })
    .await;
    let marks = sc.hub.state().sweep_marks();
    assert_eq!(marks["s-mine"].message_count, 6);
    assert!(!marks.contains_key("s-cli"), "untracked rows never enter the sweep state");
}

/// `session.reclaimed` drops the hold immediately; the next sweep re-holds.
#[tokio::test]
async fn session_reclaimed_drops_the_hold() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(25);
    gw.set_rows(vec![row("s-bot", "Bot Chat", "dashboard", 5, None)]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "session.resume").await;
    // (message_count never changes: no sweep push in this test)
    gw.inject(event(
        "session.reclaimed",
        serde_json::json!({"session_id": "s-run", "stored_session_id": "s-bot", "reason": "phone"}),
    ));
    wait_until("re-resume after reclaim", Duration::from_secs(5), || {
        gw.method_calls("session.resume")
            .iter()
            .filter(|v| v["params"]["session_id"] == "s-bot")
            .count()
            >= 2
    })
    .await;
    assert_eq!(
        sc.metrics.snapshot().push_sent,
        0,
        "reclaim is not a trigger"
    );
}

/// Reconnect: the observer re-advertises and re-holds after the gateway
/// drops it (backoff resets after a ready'd session).
#[tokio::test]
async fn observer_reconnects_after_drop() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(26);
    gw.set_rows(vec![row("s-bot", "Bot Chat", "dashboard", 5, None)]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "client.capabilities").await;
    gw.drop_clients();
    wait_until("reconnect counted", Duration::from_secs(10), || {
        sc.metrics.snapshot().observer_reconnects >= 2
    })
    .await;
    // The reconnect replays the full connect sequence.
    wait_until("re-advertised", Duration::from_secs(5), || {
        gw.method_calls("client.capabilities").len() >= 2
    })
    .await;
    assert!(gw.method_calls("session.list").len() >= 2);
}

/// N12.3: the observer must dial the dashboard with the token on the
/// upgrade URL (`Config::upstream_url()`, the same URL the proxy's
/// upstream leg uses). The mock gateway is strict like the real dashboard:
/// HTTP 403 for a tokenless dial. Before the fix the observer dialed the
/// bare `upstream` URL, was refused forever (403 + backoff loop) and no
/// test saw it — this test (and the strict mock) were red against that
/// code.
#[tokio::test]
async fn observer_dials_with_the_dashboard_token() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(27);
    gw.set_rows(vec![]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;

    // The strict gateway accepted the observer's dial — so the dial URL
    // carried ?token=<TOKEN>. (Red before N12.3: tokenless → 403 → the
    // observer never reaches client.capabilities.)
    wait_for_method(&gw, "client.capabilities").await;
    assert_eq!(sc.metrics.snapshot().observer_reconnects, 1);

    // And the mock really does refuse a tokenless WS with HTTP 403 —
    // exactly what the production dashboard did to the tokenless dial
    // the PM observed live. (Never log the refused URL: no token involved
    // here, and the error carries only the status anyway.)
    let err = tokio_tungstenite::connect_async(format!("ws://{}/api/ws", gw.addr))
        .await
        .expect_err("tokenless dial must be refused");
    match err {
        tokio_tungstenite::tungstenite::Error::Http(resp) => {
            assert_eq!(resp.status().as_u16(), 403);
        }
        other => panic!("expected HTTP 403, got: {other:?}"),
    }
}

/// N12.4: the observer reads the REAL envelope. The mock's first frame is
/// the captured `gateway.ready` EVENT and a full real turn (25 frames) is
/// replayed verbatim — the observer must accept ready (no reconnect
/// loop), push exactly once for the turn's `message.complete`, stay
/// silent on every stream/bookkeeping event, re-pull in place when the
/// replayed `gateway.ready` arrives mid-connection, and answer nothing.
/// Red against the old `v["method"]` reader (ready rejected → 403-style
/// reconnect loop, but on a socket that DID connect).
#[tokio::test]
async fn observer_reads_the_real_envelope() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(28);
    gw.set_rows(vec![row("s-bot", "Bot Chat", "dashboard", 5, None)]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "session.resume").await;

    gw.replay_turn();
    // The turn's single message.complete → one debounced push.
    wait_until("complete push", Duration::from_secs(10), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;

    // No reconnect storm: the ready EVENT was accepted on the live socket.
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert_eq!(sc.metrics.snapshot().observer_reconnects, 1);
    // The replayed gateway.ready re-pulled in place (same connection):
    // capabilities + list again, not a reconnect.
    assert!(gw.method_calls("client.capabilities").len() >= 2);
    assert!(gw.method_calls("session.list").len() >= 2);
    // The observer only ever asks — it must produce no response frames
    // (the capture's string-id answers belong to another client).
    assert!(
        gw.response_frames().is_empty(),
        "observer must never answer on this connection"
    );
    // Stream deltas, bookkeeping and the capture's RPC traffic never push.
    assert_eq!(sc.metrics.snapshot().push_sent, 1);
}

/// N12.7: growth in a session whose turn is STILL RUNNING must not push
/// (the live finding: the sweep woke the phone mid-turn for a reply that
/// was not stored yet). Liveness is `session.active_list` (methods_session
/// .py:1150; `working` = running). While running, the growth stays PENDING
/// — the marks do not advance — so the finish still pushes.
#[tokio::test]
async fn mid_turn_growth_does_not_push_until_the_turn_finishes() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(34);
    gw.set_rows(vec![row("s-chat", "phone chat", "karga", 4, None)]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "session.list").await;
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 0, "baseline does not push");

    // Growth while the turn runs (status working): no push, ever.
    gw.set_rows(vec![row("s-chat", "phone chat", "karga", 6, None)]);
    gw.set_live(vec![live_row("s-chat", "working")]);
    tokio::time::sleep(Duration::from_millis(2500)).await;
    assert_eq!(
        sc.metrics.snapshot().push_sent,
        0,
        "a running turn is not a finished reply"
    );
    assert!(
        !gw.method_calls("session.active_list").is_empty(),
        "the guard consulted the live registry"
    );

    // The turn finishes (live registry drops to idle): NOW it pushes —
    // the mid-turn growth stayed pending instead of being baselined away.
    gw.set_live(vec![live_row("s-chat", "idle")]);
    wait_until("push after turn finish", Duration::from_secs(3), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;
    assert_eq!(sc.metrics.snapshot().sweep_growth_pushes, 1);
}

/// N12.7: `sessions.changed` is broadcast to every dashboard client
/// (tui_gateway/ws.py:362; emitted by the change watcher on a 0.5 s pass
/// with a 2.0 s coalescing floor, change_watcher.py:288,301) — the
/// observer uses it as the fast recheck trigger: one push a few seconds
/// after a finished reply, for ANY tracked chat, not just held ones. The
/// 5-minute sweep stays as the backstop only. Red before: sessions.changed
/// was log-only, so an unheld chat's reply waited for the next sweep.
#[tokio::test]
async fn sessions_changed_triggers_the_recheck_within_seconds() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(35);
    gw.set_rows(vec![row("s-chat", "phone chat", "karga", 4, None)]);
    // Backstop far away: whatever pushes here must come from the trigger.
    let sc = spawn_obs_sidecar_sweep(gw.addr, &sk, 600).await;
    wait_for_method(&gw, "session.list").await;
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 0, "baseline does not push");

    // The reply finished and was stored: rows grew, registry idle.
    gw.set_rows(vec![row("s-chat", "phone chat", "karga", 6, None)]);
    gw.set_live(vec![live_row("s-chat", "idle")]);
    let t0 = std::time::Instant::now();
    gw.inject(event("sessions.changed", serde_json::json!({})));
    wait_until("trigger push", Duration::from_secs(6), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;
    // Trigger debounce 2.5 s + detect/floor on the real box: well inside
    // the ~10 s bar. Here: debounce + two loopback RPCs.
    assert!(
        t0.elapsed() < Duration::from_secs(5),
        "the trigger, not a sweep, pushed (sweep is 600 s away)"
    );
    assert!(
        !gw.method_calls("session.active_list").is_empty(),
        "the guarded pass consulted the live registry"
    );
}

/// N12.7: if `session.active_list` errors, the growth push FAILS OPEN —
/// a possibly-mid-turn wake beats a missing doorbell. (Not a red test:
/// fail-open is the pre-N12.7 behavior, kept for availability.)
#[tokio::test]
async fn active_list_error_fails_open() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(36);
    gw.set_rows(vec![row("s-chat", "phone chat", "karga", 4, None)]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "session.list").await;
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 0, "baseline does not push");

    gw.set_rows(vec![row("s-chat", "phone chat", "karga", 6, None)]);
    gw.fail_active_list();
    wait_until("fail-open push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;
    assert_eq!(sc.metrics.snapshot().sweep_growth_pushes, 1);
}

/// How long [a_bot_chat_growth_pushes_once_its_reply_row_is_there] waits for
/// its push. The settle pass asks about the row once its 5 s lie-still delay
/// is over, so the push lands about 6 to 8 s after the reply is stored. Until
/// 2026-12-10 a sweep tick could fall inside that history round trip and the
/// answer was dropped for 15 s, which on a loaded runner passed 25 s
/// ([a_settle_answer_is_not_dropped_by_a_sweep_tick] keeps that from coming
/// back); the bound is room for a slow runner.
const SETTLE_PUSH_BOUND: Duration = Duration::from_secs(25);

/// 2026-12-10 (the notifications-with-nothing-behind-them trace): a Bot
/// Chat row grows the moment the job's own row lands — the turn runs in the
/// gateway process, where `session.active_list` cannot see it — so that
/// growth is not a finished turn. The push waits until the row lies still and
/// `session.history` ends with the assistant's reply: ONE push, after it.
#[tokio::test]
async fn a_bot_chat_growth_pushes_once_its_reply_row_is_there() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(37);
    let bot_row = |count: i64| row("s-bot", "Bot Chat", "karga", count, Some("s-bot"));
    let job_row = serde_json::json!({
        "role": "user",
        "text": "[Cronjob \"newsletter cleaner\" output — scheduled job, not the user.]",
    });
    gw.set_rows(vec![bot_row(10)]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "session.list").await; // the baseline: never a push
    tokio::time::sleep(Duration::from_millis(500)).await;

    // The job's row lands: the turn has only started.
    gw.set_rows(vec![bot_row(11)]);
    gw.set_history("s-bot", vec![job_row.clone()]);
    tokio::time::sleep(Duration::from_secs(3)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 0, "the job's own row never pushes");

    // The reply is stored and the row lies still: asked about after the settle
    // delay, pushed once.
    gw.set_rows(vec![bot_row(12)]);
    gw.set_history(
        "s-bot",
        vec![job_row, serde_json::json!({"role": "assistant", "text": "Nothing to clean today."})],
    );
    wait_until_else(
        "settle push",
        SETTLE_PUSH_BOUND,
        || sc.metrics.snapshot().push_sent == 1,
        || {
            let m = sc.metrics.snapshot();
            format!(
                "pushes sent {}, sweep growth pushes {}; the gateway got {} session.list, \
                 {} session.active_list and {} session.history requests",
                m.push_sent,
                m.sweep_growth_pushes,
                gw.method_calls("session.list").len(),
                gw.method_calls("session.active_list").len(),
                gw.method_calls("session.history").len(),
            )
        },
    )
    .await;
    assert!(
        !gw.method_calls("session.history").is_empty(),
        "the reply's row was read before the push"
    );
    tokio::time::sleep(Duration::from_secs(7)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 1, "exactly one push for the turn");
}

/// 2026-12-10 (a failed check on a loaded runner): the settle pass asks
/// `session.history` and waits. A sweep tick that fell inside that wait sent
/// `session.list`, and the answer chain then matched every answer against the
/// list's id: the history answer was dropped, and the row was asked about
/// again only after the 15 s unanswered guard. Here the gateway holds its
/// history answer for longer than a sweep tick.
#[tokio::test]
async fn a_settle_answer_is_not_dropped_by_a_sweep_tick() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(39);
    let bot_row = |count: i64| row("s-bot", "Bot Chat", "karga", count, Some("s-bot"));
    let job_row = serde_json::json!({
        "role": "user",
        "text": "[Cronjob \"newsletter cleaner\" output — scheduled job, not the user.]",
    });
    let reply_row =
        serde_json::json!({"role": "assistant", "text": "Nothing to clean today."});
    // Longer than a sweep tick (1 s): ticks fall inside the wait for the answer.
    let held = Duration::from_millis(2_500);
    gw.set_rows(vec![bot_row(10)]);
    gw.hold_answers("session.history", held);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "session.list").await; // the baseline: never a push
    tokio::time::sleep(Duration::from_millis(500)).await;

    // The job's row lands: the turn has only started, and the settle pass asks about it.
    gw.set_rows(vec![bot_row(11)]);
    gw.set_history("s-bot", vec![job_row.clone()]);
    wait_until("the settle pass to ask", Duration::from_secs(30), || {
        !gw.method_calls("session.history").is_empty()
    })
    .await;
    let lists_when_asked = gw.method_calls("session.list").len();
    // Two sweep ticks pass while the answer is still on its way (it lands at `held`).
    tokio::time::sleep(held - Duration::from_millis(500)).await;
    assert_eq!(
        gw.method_calls("session.list").len(),
        lists_when_asked,
        "a list request while the history answer is on its way would shadow that answer"
    );
    tokio::time::sleep(Duration::from_secs(1)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 0, "no reply row, no push");

    // The reply is stored: the sweep runs again, the row is asked about one settle
    // delay after the first answer, and the push comes once.
    gw.set_rows(vec![bot_row(12)]);
    gw.set_history("s-bot", vec![job_row, reply_row]);
    wait_until("the sweep to run again", Duration::from_secs(10), || {
        gw.method_calls("session.list").len() > lists_when_asked
    })
    .await;
    wait_until("the settle push", Duration::from_secs(25), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;
    tokio::time::sleep(Duration::from_secs(3)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 1, "exactly one push for the turn");
}

/// 2026-12-10: the minimum interval no longer loses a finished turn. A
/// doorbell that comes too soon after the previous one is sent when the gate
/// opens — once — instead of being dropped.
#[tokio::test]
async fn a_finished_turn_push_waits_for_the_gate_instead_of_being_lost() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(38);
    gw.set_rows(vec![]);
    let dir = temp_dir(&format!(
        "obs-gate-{}-{}",
        std::process::id(),
        OBS_SPAWN_SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
    ));
    let mut push = obs_push_cfg(&dir, 1);
    push.min_push_interval_secs = 6;
    let sc = spawn_obs_sidecar_push(gw.addr, &sk, push).await;
    wait_for_method(&gw, "client.capabilities").await;

    // One turn ends: pushed after the debounce.
    gw.inject(gw.complete_frame());
    wait_until("first push", Duration::from_secs(10), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;

    // Another ends two seconds later, inside the gate: kept, not dropped.
    tokio::time::sleep(Duration::from_secs(2)).await;
    gw.inject(gw.complete_frame());
    tokio::time::sleep(Duration::from_millis(1_500)).await; // its debounce passed: asked, and deferred
    assert_eq!(sc.metrics.snapshot().push_sent, 1, "not yet: the gate is still closed");
    wait_until("the kept push", Duration::from_secs(15), || {
        sc.metrics.snapshot().push_sent == 2
    })
    .await;
    tokio::time::sleep(Duration::from_millis(1_500)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 2, "sent once when the gate opened");
}

// ── BL-05: a prompt wakes a sleeping phone ─────────────────────────────────

/// Hermes 1.0 publishes an approval and a question as events (`approval.request`, `clarify.request`) to the
/// viewers attached to the session. Until BL-05 the observer filed both under "stream delta (no push)": with the
/// app parked, nobody was told that the bot waits for a person. One push per prompt, remembered over a reconnect
/// of the socket: the same event again, and the same prompt in the resume answer after the gateway dropped the
/// observer, ring nothing; a second prompt rings again.
#[tokio::test]
async fn a_question_event_rings_once_per_prompt() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(40);
    gw.set_rows(vec![row("s-bot", "Bot Chat", "dashboard", 5, None)]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "session.resume").await;

    // The bot asks, in the chat the observer holds.
    gw.inject_to("s-bot", prompt_event("clarify.request", "s-bot", "pr-1"));
    wait_until_else(
        "question push",
        Duration::from_secs(5),
        || sc.metrics.snapshot().push_sent == 1,
        || {
            let m = sc.metrics.snapshot();
            format!(
                "pushes sent {}, finished-turn pushes {}; the gateway got {} session.resume calls",
                m.push_sent,
                m.sweep_growth_pushes,
                gw.method_calls("session.resume").len()
            )
        },
    )
    .await;
    assert_eq!(
        sc.metrics.snapshot().sweep_growth_pushes,
        0,
        "a prompt is not a finished turn"
    );

    // The same event again: one prompt, one push.
    gw.inject_to("s-bot", prompt_event("clarify.request", "s-bot", "pr-1"));
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(
        sc.metrics.snapshot().push_sent,
        1,
        "the same prompt does not ring twice"
    );

    // The gateway drops the observer. It reconnects, resumes the chat again, and the answer lists the question
    // that still waits: still one push for it.
    gw.set_resume("s-bot", resume_answer("s-bot", &[("pr-1", "clarify")], &[]));
    gw.drop_clients();
    wait_until("reconnect", Duration::from_secs(10), || {
        sc.metrics.snapshot().observer_reconnects >= 2
    })
    .await;
    wait_until("resumed again", Duration::from_secs(5), || {
        gw.resumes_of("s-bot").len() >= 2
    })
    .await;
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(
        sc.metrics.snapshot().push_sent,
        1,
        "a prompt rung for before a reconnect rings nothing after it"
    );

    // A second question: a second push.
    gw.inject_to("s-bot", prompt_event("clarify.request", "s-bot", "pr-2"));
    wait_until("second push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 2
    })
    .await;
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 2);
    assert!(gw.response_frames().is_empty(), "never answered");
}

/// An approval event is handled as an approval server request is: it rings at once, cancels the pending debounce
/// (which stays cancelled: one push, not two) and is never answered. The debounce is set wide, so the approval's
/// ring is told from the complete's own.
#[tokio::test]
async fn an_approval_event_is_immediate_and_cancels_the_debounce() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(41);
    gw.set_rows(vec![row("s-bot", "Bot Chat", "dashboard", 5, None)]);
    let dir = temp_dir(&format!(
        "obs-approval-event-{}-{}",
        std::process::id(),
        OBS_SPAWN_SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
    ));
    let mut push = obs_push_cfg(&dir, 1);
    push.debounce_secs = 3;
    let sc = spawn_obs_sidecar_push(gw.addr, &sk, push).await;
    wait_for_method(&gw, "session.resume").await;

    // The turn's last piece and the approval that needs one, back to back.
    gw.inject(gw.complete_frame());
    gw.inject_to("s-bot", prompt_event("approval.request", "s-bot", "pr-9"));
    let t0 = Instant::now();
    wait_until("approval push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;
    assert!(
        t0.elapsed() < Duration::from_secs(2),
        "at once: not the complete's debounce"
    );

    // Past the debounce: it was cancelled, not left to ring a second time.
    tokio::time::sleep(Duration::from_millis(3_500)).await;
    assert_eq!(
        sc.metrics.snapshot().push_sent,
        1,
        "the cancelled debounce adds no second push"
    );
    assert!(gw.response_frames().is_empty(), "never answered");

    // The same approval again, a prompt already rung for, supersedes nothing: the
    // complete before it still rings.
    gw.inject(gw.complete_frame());
    gw.inject_to("s-bot", prompt_event("approval.request", "s-bot", "pr-9"));
    wait_until("the complete's push", Duration::from_secs(10), || {
        sc.metrics.snapshot().push_sent == 2
    })
    .await;
}

/// With the phone attached (a live proxied socket) the prompt reaches it as the event itself: no push. The prompt
/// still counts as handled: listed by a resume answer after a reconnect, it rings nothing then either.
#[tokio::test]
async fn a_question_with_the_phone_attached_pushes_nothing() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(42);
    gw.set_rows(vec![row("s-bot", "Bot Chat", "dashboard", 5, None)]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "session.resume").await;
    let phone = signed_connect(sc.addr, &sk).await.expect("phone ws");
    tokio::time::sleep(Duration::from_millis(200)).await;

    gw.inject_to("s-bot", prompt_event("clarify.request", "s-bot", "pr-1"));
    wait_until("suppression counter", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_debounced_suppressed >= 1
    })
    .await;
    assert_eq!(sc.metrics.snapshot().push_sent, 0, "no push while attached");

    // Parked, then a reconnect: the resume answer lists the prompt that still waits.
    drop(phone);
    tokio::time::sleep(Duration::from_millis(400)).await;
    gw.set_resume("s-bot", resume_answer("s-bot", &[("pr-1", "clarify")], &[]));
    gw.drop_clients();
    wait_until("reconnect", Duration::from_secs(10), || {
        sc.metrics.snapshot().observer_reconnects >= 2
    })
    .await;
    wait_until("resumed again", Duration::from_secs(5), || {
        gw.resumes_of("s-bot").len() >= 2
    })
    .await;
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(
        sc.metrics.snapshot().push_sent,
        0,
        "a prompt handled while the phone was attached rings nothing later"
    );
}

/// A prompt raised before the observer attached to the chat: the first turn of a chat, since the observer resumes
/// a chat only once its row grew. Hermes lists what waits in the resume answer (`prompts`, `open_requests`). Until
/// BL-05 that answer was ignored, so the first question of a chat rang nothing. One ring for the whole answer, at
/// once, without waiting for the turn to end.
#[tokio::test]
async fn a_prompt_waiting_in_the_resume_answer_of_a_grown_chat_rings_once() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(43);
    gw.set_rows(vec![row("s-chat", "phone chat", "karga", 4, None)]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "session.list").await;
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 0, "baseline does not push");

    // The person's row lands and the turn parks on a question and a sudo prompt before the observer ever
    // resumes the chat: the answer lists both.
    gw.set_resume(
        "s-chat",
        resume_answer(
            "s-chat",
            &[("pr-1", "clarify")],
            &[("srq-000000000001", "sudo")],
        ),
    );
    gw.set_rows(vec![row("s-chat", "phone chat", "karga", 5, None)]);
    gw.set_live(vec![live_row("s-chat", "waiting")]);
    let t0 = Instant::now();
    wait_until("the resume answer's push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;
    assert!(
        t0.elapsed() < Duration::from_secs(5),
        "at once, not at the turn's end"
    );
    assert_eq!(
        sc.metrics.snapshot().sweep_growth_pushes,
        0,
        "the turn is not finished"
    );
    assert_eq!(gw.resumes_of("s-chat").len(), 1);

    // The chat is held from now on, so the guard does not ring for it, and the sweeps that follow, each seeing
    // it wait, ring nothing.
    tokio::time::sleep(Duration::from_millis(2500)).await;
    assert_eq!(
        sc.metrics.snapshot().push_sent,
        1,
        "one ring for the whole answer"
    );
}

/// `approval.settled` and `clarify.settled` are cancel-class, like `request.cancel`: logged, never pushed, never
/// answered, for a prompt the observer rung for and for one it never saw.
#[tokio::test]
async fn a_settled_prompt_never_pushes() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(48);
    gw.set_rows(vec![row("s-bot", "Bot Chat", "dashboard", 5, None)]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "session.resume").await;

    gw.inject_to("s-bot", prompt_event("approval.request", "s-bot", "pr-1"));
    wait_until("approval push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;
    // Answered elsewhere, or timed out.
    gw.inject_to("s-bot", settled_event("approval.settled", "s-bot", "pr-1"));
    gw.inject_to("s-bot", settled_event("clarify.settled", "s-bot", "pr-0"));
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 1);
    assert!(gw.response_frames().is_empty(), "never answered");
}

/// Each bot has an observer of its own, on a socket of its own (K79), and Hermes sends a session's events only to
/// the viewers attached to that session. A question in the second bot's chat is rung for by that bot's observer
/// alone: one push, not one per bot.
#[tokio::test]
async fn a_question_in_the_second_bots_chat_rings_once() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(44);
    gw.set_rows(vec![row("s-bot", "Bot Chat", "dashboard", 5, None)]);
    gw.set_rows_for("ops", vec![row("s-ops", "Bot Chat", "dashboard", 3, None)]);
    let dir = temp_dir(&format!(
        "obs-bots-{}-{}",
        std::process::id(),
        OBS_SPAWN_SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
    ));
    let sc = spawn_obs_sidecar_with(gw.addr, &sk, obs_push_cfg(&dir, 600), &[], &["ops"]).await;

    // Each observer holds its own bot's Bot Chat, and asks as that bot.
    wait_until("the ops observer", Duration::from_secs(5), || {
        gw.resumes_of("s-ops")
            .iter()
            .any(|f| f["params"]["profile"] == "ops")
    })
    .await;
    wait_until("the default observer", Duration::from_secs(5), || {
        gw.resumes_of("s-bot")
            .iter()
            .any(|f| f["params"]["profile"] == "default")
    })
    .await;
    assert!(
        gw.resumes_of("s-ops")
            .iter()
            .all(|f| f["params"]["profile"] == "ops"),
        "the default bot's observer does not hold the other bot's chat"
    );

    gw.inject_to("s-ops", prompt_event("clarify.request", "s-ops", "pr-ops"));
    wait_until("the ops push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(
        sc.metrics.snapshot().push_sent,
        1,
        "one push, from the bot whose chat asks"
    );
}

/// A chat the observer does not hold, because HOLD_CAP (16) is reached, receives none of its session's events: the
/// running guard is the only place its wait shows, as `waiting`. Until BL-05 the guard read `waiting` as `working`,
/// so the chat was never heard at all. It rings once per wait: the sweeps that follow while it still waits ring
/// nothing, and it rings again once a guard answer saw it not waiting and it waits again.
#[tokio::test]
async fn a_chat_over_the_hold_cap_rings_once_per_wait() {
    // With the Bot Chat that is HOLD_CAP: the next chat that grows is not resumed.
    const HELD_CHATS: i64 = 15;
    let gw = MockGateway::spawn().await;
    let sk = test_key(45);
    let rows = |held_count: i64, over_count: i64| {
        let mut rows = vec![
            row("s-bot", "Bot Chat", "dashboard", 5, None),
            row("s-over", "phone chat", "karga", over_count, None),
        ];
        rows.extend((0..HELD_CHATS).map(|i| {
            row(
                &format!("h-{i:02}"),
                "phone chat",
                "karga",
                held_count,
                None,
            )
        }));
        rows
    };
    gw.set_rows(rows(3, 4));
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "session.list").await;
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 0, "baseline does not push");

    // Fifteen chats grow and are held: the cap. None is live, so their turns finished: one push for the pass.
    gw.set_rows(rows(5, 4));
    wait_until("the fifteen resumes", Duration::from_secs(5), || {
        gw.method_calls("session.resume").len() >= 16
    })
    .await;
    wait_until("their finished push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 1);

    // A chat past the cap grows and its turn parks on a prompt: not resumed, so no event reaches the observer.
    gw.set_rows(rows(5, 5));
    gw.set_live(vec![live_row("s-over", "waiting")]);
    wait_until_else(
        "the wait's push",
        Duration::from_secs(5),
        || sc.metrics.snapshot().push_sent == 2,
        || {
            let m = sc.metrics.snapshot();
            format!(
                "pushes sent {}, finished-turn pushes {}; {} active_list calls, {} resumes of s-over",
                m.push_sent,
                m.sweep_growth_pushes,
                gw.method_calls("session.active_list").len(),
                gw.resumes_of("s-over").len()
            )
        },
    )
    .await;
    assert_eq!(
        sc.metrics.snapshot().sweep_growth_pushes,
        1,
        "the wait is not a finished turn"
    );
    assert!(
        gw.resumes_of("s-over").is_empty(),
        "past the cap, the chat is not held"
    );
    tokio::time::sleep(Duration::from_millis(3500)).await; // three more sweeps see it wait
    assert_eq!(sc.metrics.snapshot().push_sent, 2, "one push for one wait");

    // The prompt is answered and the turn works on: the next guard answer forgets the wait.
    let asked = gw.method_calls("session.active_list").len();
    gw.set_live(vec![live_row("s-over", "working")]);
    wait_until("the guard asked again", Duration::from_secs(5), || {
        gw.method_calls("session.active_list").len() > asked
    })
    .await;
    tokio::time::sleep(Duration::from_millis(500)).await;
    assert_eq!(
        sc.metrics.snapshot().push_sent,
        2,
        "a turn that works on is not a new wait"
    );

    // It waits again: a second ring.
    let asked = gw.method_calls("session.active_list").len();
    gw.set_live(vec![live_row("s-over", "waiting")]);
    wait_until("the guard asked again", Duration::from_secs(5), || {
        gw.method_calls("session.active_list").len() > asked
    })
    .await;
    wait_until("the second wait's push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 3
    })
    .await;
    tokio::time::sleep(Duration::from_millis(2500)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 3, "one push per wait");
}

/// A prompt inside the minimum interval is not lost. Until BL-05 an approval rang through the path that drops (a
/// server request inside the interval was skipped as too soon, a prompt event was not seen at all): both now wait
/// for the gate and go out once when it opens.
#[tokio::test]
async fn a_prompt_inside_the_minimum_interval_waits_for_the_gate() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(46);
    gw.set_rows(vec![row("s-bot", "Bot Chat", "dashboard", 5, None)]);
    let dir = temp_dir(&format!(
        "obs-gate-prompt-{}-{}",
        std::process::id(),
        OBS_SPAWN_SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
    ));
    let mut push = obs_push_cfg(&dir, 1);
    push.min_push_interval_secs = 6;
    let sc = spawn_obs_sidecar_push(gw.addr, &sk, push).await;
    wait_for_method(&gw, "session.resume").await;

    // One turn ends: pushed after the debounce.
    gw.inject(gw.complete_frame());
    wait_until("first push", Duration::from_secs(10), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;

    // An approval request two seconds later, inside the gate: kept, not dropped.
    tokio::time::sleep(Duration::from_secs(2)).await;
    gw.inject(server_request("approval", 702, "s1"));
    tokio::time::sleep(Duration::from_millis(1_500)).await;
    assert_eq!(
        sc.metrics.snapshot().push_sent,
        1,
        "not yet: the gate is still closed"
    );
    wait_until("the kept approval", Duration::from_secs(15), || {
        sc.metrics.snapshot().push_sent == 2
    })
    .await;

    // The same for a prompt event, inside the gate that follows.
    tokio::time::sleep(Duration::from_secs(2)).await;
    gw.inject_to("s-bot", prompt_event("clarify.request", "s-bot", "pr-1"));
    tokio::time::sleep(Duration::from_millis(1_500)).await;
    assert_eq!(
        sc.metrics.snapshot().push_sent,
        2,
        "not yet: the gate is still closed"
    );
    wait_until("the kept question", Duration::from_secs(15), || {
        sc.metrics.snapshot().push_sent == 3
    })
    .await;
    tokio::time::sleep(Duration::from_millis(1_500)).await;
    assert_eq!(sc.metrics.snapshot().push_sent, 3, "each sent once");
}

/// A refused resume means the chat is not held after all: the hold is dropped, and the chat's next growth resumes
/// it again. Until BL-05 the answer was ignored and the chat stayed "held" without ever being attached.
#[tokio::test]
async fn a_refused_resume_does_not_hold_the_chat() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(47);
    gw.set_rows(vec![row("s-chat", "phone chat", "karga", 4, None)]);
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_for_method(&gw, "session.list").await;
    tokio::time::sleep(Duration::from_millis(1500)).await;

    // It grows: resumed, and refused. Not live, so the growth is pushed for as a finished turn.
    gw.fail_resume("s-chat");
    gw.set_rows(vec![row("s-chat", "phone chat", "karga", 6, None)]);
    wait_until("the refused resume", Duration::from_secs(5), || {
        gw.resumes_of("s-chat").len() == 1
    })
    .await;
    wait_until("the finished push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;
    tokio::time::sleep(Duration::from_millis(1500)).await;

    // It grows again and a prompt waits in it: resumed again, and the answer is read.
    gw.set_resume(
        "s-chat",
        resume_answer("s-chat", &[("pr-1", "clarify")], &[]),
    );
    gw.set_live(vec![live_row("s-chat", "waiting")]);
    gw.set_rows(vec![row("s-chat", "phone chat", "karga", 7, None)]);
    wait_until("resumed again", Duration::from_secs(5), || {
        gw.resumes_of("s-chat").len() == 2
    })
    .await;
    wait_until("the prompt's push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 2
    })
    .await;
    tokio::time::sleep(Duration::from_millis(1500)).await;
    assert_eq!(
        sc.metrics.snapshot().push_sent,
        2,
        "one push for the prompt"
    );
}

/// A prompt that already waits when karga-core starts (a restart while a bot waits for a person) is listed by the
/// first resume of the Bot Chat: one push, within seconds, and nothing more while it waits.
#[tokio::test]
async fn a_prompt_waiting_when_karga_core_starts_rings_once() {
    let gw = MockGateway::spawn().await;
    let sk = test_key(49);
    gw.set_rows(vec![row("s-bot", "Bot Chat", "dashboard", 5, None)]);
    gw.set_resume(
        "s-bot",
        resume_answer(
            "s-bot",
            &[("pr-old", "approval")],
            &[("srq-000000000002", "secret")],
        ),
    );
    let t0 = Instant::now();
    let sc = spawn_obs_sidecar(gw.addr, &sk).await;
    wait_until("the first resume's push", Duration::from_secs(5), || {
        sc.metrics.snapshot().push_sent == 1
    })
    .await;
    assert!(
        t0.elapsed() < Duration::from_secs(5),
        "at once, from the first resume"
    );
    assert_eq!(sc.metrics.snapshot().sweep_growth_pushes, 0);

    // The sweeps that follow resume nothing new (the chat is held): one ring.
    tokio::time::sleep(Duration::from_millis(2500)).await;
    assert_eq!(
        sc.metrics.snapshot().push_sent,
        1,
        "one ring for the prompts"
    );
}
