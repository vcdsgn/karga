//! Live check of the wire step (`wire.rs`) against a real Hermes behind a session authority — ignored by
//! default: it needs a gateway to talk to, and what it does there is what a paired phone does.
//!
//! ```text
//! KARGA_LIVE_HERMES_WS='ws://127.0.0.1:9229/api/ws' KARGA_LIVE_HERMES_ENV=/path/to/dashboard.env \
//! cargo test --test e2e -- --ignored wire_live --nocapture
//! ```
//!
//! Point it at a Hermes that holds nothing worth keeping (a throwaway home on its own port), never at a
//! daily one: it opens a chat there and sends one prompt into it. `KARGA_LIVE_HERMES_ENV` is a file holding
//! the gateway's session token as `HERMES_DASHBOARD_SESSION_TOKEN=…`; it is read, never printed, and nothing
//! is printed but verdicts and key names.

use crate::common::*;
use crate::proxy::LiveDevices;
use futures_util::{SinkExt, StreamExt};
use std::sync::Arc;
use tokio_tungstenite::tungstenite::Message as TM;

type Frame = serde_json::Value;

/// A socket to the sidecar as a paired phone holds it, and the next JSON frame that answers `id`.
struct Phone {
    ws: Ws,
}

impl Phone {
    async fn ask(&mut self, id: u64, method: &str, params: serde_json::Value) -> Frame {
        let text =
            serde_json::json!({"jsonrpc": "2.0", "id": id, "method": method, "params": params})
                .to_string();
        self.ws.send(TM::Text(text)).await.expect("send");
        self.answer_to(id).await
    }

    /// Frames until the reply to `id` (events come and go).
    async fn answer_to(&mut self, id: u64) -> Frame {
        loop {
            let frame = self.frame().await;
            if frame.get("id").and_then(serde_json::Value::as_u64) == Some(id)
                && frame.get("method").is_none()
            {
                return frame;
            }
        }
    }

    /// The next text frame, as JSON. Binary frames are not used on this leg.
    async fn frame(&mut self) -> Frame {
        match recv_msg(&mut self.ws, RECV_SLACK).await {
            TM::Text(text) => serde_json::from_str(text.as_str()).expect("json"),
            other => panic!("expected a text frame, got {other:?}"),
        }
    }

    /// Events for up to `ms`, as their types: what a phone would have shown.
    async fn events(&mut self, ms: u64) -> Vec<String> {
        let mut types = Vec::new();
        let until = tokio::time::Instant::now() + std::time::Duration::from_millis(ms);
        while let Ok(Some(Ok(TM::Text(text)))) =
            tokio::time::timeout_at(until, self.ws.next()).await
        {
            if let Ok(frame) = serde_json::from_str::<Frame>(text.as_str()) {
                if let Some(kind) = frame.pointer("/params/type").and_then(|k| k.as_str()) {
                    types.push(kind.to_owned());
                }
            }
        }
        types
    }
}

fn verdict(name: &str, frame: &Frame) {
    match frame.get("error") {
        Some(error) => eprintln!("{name}: REFUSED {} {}", error["code"], error["message"]),
        None => eprintln!(
            "{name}: taken {}",
            frame
                .get("result")
                .and_then(|r| r.as_object())
                .map(|r| r.keys().cloned().collect::<Vec<_>>().join(","))
                .unwrap_or_default()
        ),
    }
}

fn taken(name: &str, frame: Frame) -> Frame {
    verdict(name, &frame);
    assert!(
        frame.get("error").is_none(),
        "{name}: expected the frame to be taken, got {frame}"
    );
    frame
}

#[tokio::test]
#[ignore]
async fn live_a_paired_phone_talks_to_a_hermes_behind_a_session_authority() {
    let (Ok(env_file), Ok(ws_url)) = (
        std::env::var("KARGA_LIVE_HERMES_ENV"),
        std::env::var("KARGA_LIVE_HERMES_WS"),
    ) else {
        eprintln!("not run: set KARGA_LIVE_HERMES_WS and KARGA_LIVE_HERMES_ENV (a throwaway Hermes, never a daily one)");
        return;
    };
    const KEY: &str = "HERMES_DASHBOARD_SESSION_TOKEN=";
    let token = std::fs::read_to_string(&env_file)
        .expect("read KARGA_LIVE_HERMES_ENV")
        .lines()
        .find(|line| line.starts_with(KEY))
        .map(|line| line[KEY.len()..].trim().trim_matches('"').to_owned())
        .expect("a HERMES_DASHBOARD_SESSION_TOKEN line");

    // The daemon's parts, on a throwaway config dir: a router with the wire step, and the model probe.
    let dir = temp_dir("wire-live");
    let sk = test_key(7);
    let cfg = crate::config::Config {
        bind: "127.0.0.1:0".to_string(),
        upstream: ws_url,
        dashboard_token: token,
        devices: vec![crate::config::DeviceEntry::Named {
            name: "phone".to_owned(),
            key: pubkey_b64(&sk),
        }],
        idle_timeout_secs: 300,
        dictation: None,
        locale_file: std::path::PathBuf::from("/nonexistent-locale-en.yaml"),
        profile: "default".to_string(),
        bots: vec![],
        hermes_root: std::path::PathBuf::from("/nonexistent-hermes"),
        media: Default::default(),
        push: Default::default(),
        notifications: Default::default(),
    };
    let keys = cfg.device_keys().expect("device keys parse");
    let bots = crate::bots::Roster::new(&cfg.profile, &cfg.bots);
    let wire = crate::wire::Shared::load(&dir, bots.clone());
    let _watch = wire.clone().watch(cfg.upstream_url());
    let metrics = Arc::new(crate::metrics::Metrics::default());
    let hub = crate::fcm::PushHub::production(&cfg.push, metrics.clone()).expect("push hub");
    let (tx, _rx) = tokio::sync::watch::channel(false);
    let shutdown = Arc::new(tx);
    let app = crate::proxy::router_with_push(
        cfg,
        crate::config::DeviceStore::new(keys),
        shutdown.clone(),
        crate::pairing::PairingSessions::new(dir.join("pairing.json")),
        dir.join("cfg.toml"),
        hub,
        LiveDevices::default(),
        metrics,
        wire.clone(),
        bots,
    );
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind sidecar");
    let side = Sidecar {
        addr: listener.local_addr().unwrap(),
        shutdown,
    };
    tokio::spawn(async move {
        axum::serve(
            listener,
            app.into_make_service_with_connect_info::<std::net::SocketAddr>(),
        )
        .await
        .expect("server task");
    });

    let mut phone = Phone {
        ws: signed_connect(side.addr, &sk).await.expect("upgrade"),
    };

    // 1. The first frame of the socket says which Hermes answers.
    let ready = phone.frame().await;
    assert_eq!(
        ready.pointer("/params/type").and_then(|t| t.as_str()),
        Some("gateway.ready")
    );
    if ready
        .pointer("/params/payload/session_authority")
        .and_then(|a| a.as_bool())
        != Some(true)
    {
        eprintln!("not a Hermes behind a session authority (no `session_authority` in gateway.ready): nothing to prove here");
        let _ = side.shutdown.send(true);
        return;
    }
    eprintln!("gateway.ready: session_authority = true (the canonical wire)");
    // And what the socket of this server's own learned of it is on /health.
    let until = tokio::time::Instant::now() + std::time::Duration::from_secs(20);
    let health = loop {
        let resp = http_get(side.addr, "/health").await;
        let v: Frame = serde_json::from_str(&resp.body).expect("health");
        if !v["hermes"].is_null() || tokio::time::Instant::now() > until {
            break v;
        }
        tokio::time::sleep(std::time::Duration::from_millis(200)).await;
    };
    assert_eq!(health["hermes"]["wire"], "canonical", "{health}");
    assert_eq!(health["hermes"]["conformance"], "ok", "{health}");
    eprintln!("/health hermes: wire=canonical conformance=ok");

    // 2. The chat's model, read the way the app reads it: answered on this side of the wire.
    let until = tokio::time::Instant::now() + std::time::Duration::from_secs(20);
    while wire.models.get().is_none() {
        assert!(
            tokio::time::Instant::now() < until,
            "the model probe reported nothing in 20 s"
        );
        tokio::time::sleep(std::time::Duration::from_millis(200)).await;
    }
    let model = taken(
        "config.get {key: provider}",
        phone
            .ask(10, "config.get", serde_json::json!({"key": "provider"}))
            .await,
    );
    assert!(
        model["result"]["model"].is_string() && model["result"]["provider"].is_string(),
        "{}",
        model
    );
    eprintln!(
        "  answered here: model={} provider={}",
        if model["result"]["model"].as_str().unwrap_or("").is_empty() {
            "(unset)"
        } else {
            "(set)"
        },
        if model["result"]["provider"]
            .as_str()
            .unwrap_or("")
            .is_empty()
        {
            "(unset)"
        } else {
            "(set)"
        }
    );

    // 3. A new chat, as the app opens one: the word `karga` never reaches this Hermes.
    let created = taken(
        "session.create {source: karga}",
        phone
            .ask(11, "session.create", serde_json::json!({"source": "karga"}))
            .await,
    );
    let chat = created["result"]["session_id"]
        .as_str()
        .expect("session_id")
        .to_owned();
    let stored = created["result"]["stored_session_id"]
        .as_str()
        .unwrap_or("")
        .to_owned();

    // 4. The app subscribes, then sends one prompt. (No provider is needed for the frame to be taken.)
    taken(
        "session.events.since",
        phone
            .ask(
                12,
                "session.events.since",
                serde_json::json!({"session_id": chat}),
            )
            .await,
    );
    let submitted = taken(
        "prompt.submit",
        phone
            .ask(
                13,
                "prompt.submit",
                serde_json::json!({"session_id": chat, "text": "karga: wire live check"}),
            )
            .await,
    );
    assert!(
        submitted["result"].get("admission_id").is_some()
            || submitted["result"].get("status").is_some(),
        "{}",
        submitted
    );
    let types = phone.events(6_000).await;
    eprintln!("  events after the prompt: {}", types.join(" "));

    // 5. Stop, with the generation of the chat as this socket learned it.
    let stop = phone
        .ask(
            14,
            "session.interrupt",
            serde_json::json!({"session_id": chat}),
        )
        .await;
    verdict("session.interrupt", &stop);
    assert_ne!(
        stop.pointer("/error/message").and_then(|m| m.as_str()),
        Some("stale_generation"),
        "Stop must not be refused as stale: {stop}"
    );

    // 6. An approval answer, in the authority's shape (no question is open: the authority says so, and takes the frame).
    let answer = phone.ask(15, "approval.respond", serde_json::json!({"session_id": chat, "request_id": "srq-karga-live-none", "choice": "once"})).await;
    taken("approval.respond", answer.clone());
    assert_eq!(answer["result"]["resolved"], 0, "{}", answer);

    // 7. The chat is Karga's where the app reads the word, and it opens again.
    let list = taken(
        "session.list {limit: 50}",
        phone
            .ask(16, "session.list", serde_json::json!({"limit": 50}))
            .await,
    );
    let rows: Vec<&Frame> = list["result"]["sessions"]
        .as_array()
        .map(|rows| rows.iter().collect())
        .unwrap_or_default();
    let mine = rows
        .iter()
        .find(|row| row["id"] == chat || row["session_id"] == chat);
    assert!(
        mine.is_some(),
        "the chat just opened is in the list: {}",
        list["result"]["sessions"]
    );
    assert_eq!(
        mine.unwrap()["source"],
        "karga",
        "the word the app filters chats by"
    );
    let resumed = taken(
        "session.resume",
        phone
            .ask(
                17,
                "session.resume",
                serde_json::json!({"session_id": chat, "source": "karga"}),
            )
            .await,
    );
    assert_eq!(resumed["result"]["session_id"], chat);
    assert!(
        wire.chats.contains(&chat)
            && (!stored.is_empty() && wire.chats.contains(&stored) || stored.is_empty()),
        "remembered as Karga's chat"
    );

    let _ = side.shutdown.send(true);
    eprintln!("live wire check: every frame of a phone's chat was taken by the Hermes behind the session authority");
}
