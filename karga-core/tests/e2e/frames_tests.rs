//! Fidelity, close-code propagation, and connection-lifecycle tests over the
//! real router with a real (fake) upstream. AUDIT F1/F2/F3/F9 e2e.
#![allow(dead_code)]

use crate::common::*;
use futures_util::{SinkExt, StreamExt};
use std::time::{Duration, Instant};
use tokio_tungstenite::tungstenite::Message as TM;

const IDLE: u64 = 300; // default-ish; individual tests override

#[tokio::test]
async fn text_binary_fidelity_and_ordering_both_directions() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), IDLE, &[&test_key(1)]).await;
    let sk = test_key(1);
    let mut cli = signed_connect(side.addr, &sk).await.expect("upgrade");

    // upstream → client: two texts then a binary, UTF-8 multibyte included.
    let mut upstream = up.accept().await;
    upstream
        .send(TM::Text("héllo ✓ {\"jsonrpc\":2.0}".into()))
        .await
        .unwrap();
    upstream.send(TM::Text("second".into())).await.unwrap();
    upstream
        .send(TM::Binary(vec![1, 2, 3, 0xff]))
        .await
        .unwrap();

    let t1 = recv_msg(&mut cli, RECV_SLACK).await;
    assert!(
        matches!(&t1, TM::Text(t) if t == "héllo ✓ {\"jsonrpc\":2.0}"),
        "{t1:?}"
    );
    let t2 = recv_msg(&mut cli, RECV_SLACK).await;
    assert!(matches!(&t2, TM::Text(t) if t == "second"), "{t2:?}");
    let b1 = recv_msg(&mut cli, RECV_SLACK).await;
    assert!(
        matches!(&b1, TM::Binary(b) if b == &vec![1, 2, 3, 0xff]),
        "{b1:?}"
    );

    // client → upstream: same fidelity through the other pump.
    cli.send(TM::Text("{\"id\":1,\"note\":\"from client ✓\"}".into()))
        .await
        .unwrap();
    cli.send(TM::Binary(vec![9, 9])).await.unwrap();
    let got_up1 = recv_msg(&mut upstream, RECV_SLACK).await;
    assert!(
        matches!(&got_up1, TM::Text(t) if t == "{\"id\":1,\"note\":\"from client ✓\"}"),
        "{got_up1:?}"
    );
    let got_up2 = recv_msg(&mut upstream, RECV_SLACK).await;
    assert!(
        matches!(&got_up2, TM::Binary(b) if b == &vec![9, 9]),
        "{got_up2:?}"
    );
}

#[tokio::test]
async fn pings_pongs_are_hop_local() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), IDLE, &[&test_key(1)]).await;
    let sk = test_key(1);
    let mut cli = signed_connect(side.addr, &sk).await.expect("upgrade");
    let mut upstream = up.accept().await;

    // Client ping → sidecar's own stack must pong it; upstream must NOT see it.
    cli.send(TM::Ping(b"cl-ping".to_vec())).await.unwrap();
    let pong = recv_msg(&mut cli, RECV_SLACK).await;
    assert!(
        matches!(&pong, TM::Pong(p) if p.as_slice() == b"cl-ping"),
        "{pong:?}"
    );
    let upstream_saw = recv(&mut upstream, Duration::from_millis(400)).await;
    assert_eq!(
        upstream_saw,
        Rcv::Timeout,
        "client ping must not reach upstream"
    );

    // Upstream ping → sidecar's upstream leg must pong it; client must NOT see it.
    upstream.send(TM::Ping(b"up-ping".to_vec())).await.unwrap();
    let pong = recv_msg(&mut upstream, RECV_SLACK).await;
    assert!(
        matches!(&pong, TM::Pong(p) if p.as_slice() == b"up-ping"),
        "{pong:?}"
    );
    let cli_saw = recv(&mut cli, Duration::from_millis(400)).await;
    assert_eq!(cli_saw, Rcv::Timeout, "upstream ping must not reach client");

    // Unsolicited client pongs are not relayed either.
    cli.send(TM::Pong(b"stray".to_vec())).await.unwrap();
    let upstream_saw = recv(&mut upstream, Duration::from_millis(400)).await;
    assert_eq!(
        upstream_saw,
        Rcv::Timeout,
        "client pong must not reach upstream"
    );
}

#[tokio::test]
async fn upstream_close_gates_4401_and_4403_reach_client_verbatim() {
    for (code, reason) in [(4401u16, "auth"), (4403u16, "chat disabled")] {
        let up = FakeUpstream::bind().await;
        let side = spawn_sidecar(up.addr.port(), IDLE, &[&test_key(1)]).await;
        let mut cli = signed_connect(side.addr, &test_key(1))
            .await
            .expect("upgrade");
        let mut upstream = up.accept().await;

        // A data frame precedes the close: ordering must be preserved.
        upstream.send(TM::Text("last words".into())).await.unwrap();
        upstream.send(ts_close(code, reason)).await.unwrap();

        let t = recv_msg(&mut cli, RECV_SLACK).await;
        assert!(matches!(&t, TM::Text(t) if t == "last words"), "{t:?}");
        let c = recv_msg(&mut cli, RECV_SLACK).await;
        expect_close(&c, code, reason);
        // The sidecar must not append its own close after the relayed one.
        let after = recv(&mut cli, RECV_SLACK).await;
        assert_eq!(
            after,
            Rcv::Eof,
            "stream must end right after the relayed close"
        );
    }
}

#[tokio::test]
async fn upstream_close_none_reaches_client() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), IDLE, &[&test_key(1)]).await;
    let mut cli = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade");
    let mut upstream = up.accept().await;
    upstream.send(TM::Close(None)).await.unwrap();
    let c = recv_msg(&mut cli, RECV_SLACK).await;
    assert!(
        matches!(c, TM::Close(None)),
        "expected code-less close, got {c:?}"
    );
}

#[tokio::test]
async fn client_close_code_reaches_upstream() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), IDLE, &[&test_key(1)]).await;
    let mut cli = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade");
    let mut upstream = up.accept().await;

    cli.send(ts_close(1000, "bye")).await.unwrap();
    let c = recv_msg(&mut upstream, RECV_SLACK).await;
    expect_close(&c, 1000, "bye");
    // Both legs finish cleanly.
    let cli_end = recv(&mut cli, RECV_SLACK).await;
    assert_eq!(cli_end, Rcv::Eof);
}

#[tokio::test]
async fn connect_refused_yields_1011_upstream_unavailable() {
    let dead_port = reserve_port(); // nothing listens there
    let side = spawn_sidecar(dead_port, IDLE, &[&test_key(1)]).await;
    let mut cli = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade 101");
    let c = recv_msg(&mut cli, RECV_SLACK).await;
    expect_close(&c, 1011, "upstream unavailable");
}

#[tokio::test]
async fn midstream_upstream_drop_yields_1011_upstream_lost() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), IDLE, &[&test_key(1)]).await;
    let mut cli = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade");
    let mut upstream = up.accept().await;
    upstream.send(TM::Text("still here".into())).await.unwrap();
    assert!(matches!(recv_msg(&mut cli, RECV_SLACK).await, TM::Text(_)));

    // Abrupt upstream death: drop the socket, no close frame.
    drop(upstream);
    let c = recv_msg(&mut cli, RECV_SLACK).await;
    expect_close(&c, 1011, "upstream lost");
}

/// Deterministic idle timeout: keep the DOWN direction busy with client
/// pings so only the upstream→client pump can idle out. (Real-time 1 s —
/// wall-clock determinism without paused-time+socket interference.)
#[tokio::test]
async fn idle_timeout_fires_with_distinct_code() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 1, &[&test_key(1)]).await;
    let cli = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade");

    // Drain-only upstream: consumes client keepalives, never sends.
    let mut upstream = up.accept().await;
    tokio::spawn(async move { while let Some(Ok(_)) = upstream.next().await {} });

    // Split first: the sink half keeps the down direction busy while the
    // stream half waits for the idle close on the up direction.
    let (mut cli_sink, mut cli_stream) = cli.split();
    tokio::spawn(async move {
        for _ in 0..40 {
            if cli_sink.send(TM::Text(r#""keepalive""#.into())).await.is_err() {
                return;
            }
            tokio::time::sleep(Duration::from_millis(250)).await;
        }
    });

    let started = Instant::now();
    let c = recv_msg(&mut cli_stream, Duration::from_secs(10)).await;
    expect_close(&c, 1001, "idle timeout");
    let elapsed = started.elapsed();
    assert!(
        elapsed < Duration::from_secs(5),
        "idle close took {elapsed:?}; expected ~1 s idle window"
    );
}

/// F3 zombie teardown: client vanishes without a close → upstream is told
/// "client gone" promptly instead of hanging half-open.
#[tokio::test]
async fn vanished_client_tears_down_upstream_bounded() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), IDLE, &[&test_key(1)]).await;
    let cli = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade");
    let mut upstream = up.accept().await;

    drop(cli); // TCP FIN, no WS close
    let started = Instant::now();
    let c = recv_msg(&mut upstream, Duration::from_secs(5)).await;
    expect_close(&c, 1001, "client gone");
    assert!(
        started.elapsed() < Duration::from_secs(3),
        "teardown must be prompt"
    );
}

/// F3 wedged peer: client connects and then goes silent (no reads, no
/// sends) while the upstream sends traffic — the idle timer must bound the
/// connection's lifetime and the upstream must be told, not left half-open.
#[tokio::test]
async fn wedged_teardown_upstream_sees_close() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 1, &[&test_key(1)]).await;
    // Client sends nothing after the upgrade; hold both halves unread.
    let (_cli_sink, _cli_stream) = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade")
        .split();
    let upstream = up.accept().await;

    // Upstream traffic the whole while, so that only the client's direction can idle. One nudge at the start
    // left the two 1 s timers to begin about together: on a slow runner the upstream's could end first, and the
    // upstream then read its own teardown ("connection ended") instead of the idle close (GitHub's runner: one
    // run in three; 400 runs at once here: 6).
    let (mut up_sink, mut up_stream) = upstream.split();
    let traffic = tokio::spawn(async move {
        loop {
            if up_sink.send(TM::Text("nudge".into())).await.is_err() {
                return;
            }
            tokio::time::sleep(Duration::from_millis(200)).await;
        }
    });

    let started = Instant::now();
    // Down pump idles at 1 s (client sends nothing) → upstream gets idle close.
    let c = recv_msg(&mut up_stream, Duration::from_secs(10)).await;
    traffic.abort();
    expect_close(&c, 1001, "idle timeout");
    let elapsed = started.elapsed();
    assert!(
        elapsed < Duration::from_secs(5),
        "bound exceeded: {elapsed:?}"
    );

    // The sidecar must still accept fresh work after tearing the zombie down.
    signed_connect(side.addr, &test_key(1))
        .await
        .expect("sidecar healthy after teardown");
}

#[tokio::test]
async fn slow_client_backpressure_smoke_ordering_preserved() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), IDLE, &[&test_key(1)]).await;
    let mut cli = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade");
    let mut upstream = up.accept().await;

    const N: usize = 32;
    const SZ: usize = 256 * 1024;
    let sender = tokio::spawn(async move {
        for i in 0..N {
            let mut payload = vec![0u8; SZ];
            payload[0] = i as u8;
            if upstream.send(TM::Binary(payload)).await.is_err() {
                return false;
            }
        }
        true
    });

    // Client reads slowly — backpressure must slow the sender, never corrupt.
    for i in 0..N {
        tokio::time::sleep(Duration::from_millis(25)).await;
        let m = recv_msg(&mut cli, Duration::from_secs(20)).await;
        match m {
            TM::Binary(b) => {
                assert_eq!(b.len(), SZ, "frame {i} size");
                assert_eq!(b[0], i as u8, "frame {i} out of order");
            }
            other => panic!("frame {i}: expected binary, got {other:?}"),
        }
    }
    assert!(
        sender.await.expect("sender task"),
        "upstream sender must complete all sends"
    );
}

#[tokio::test]
async fn two_clients_are_isolated() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let side = spawn_sidecar(up.addr.port(), IDLE, &[&test_key(1), &test_key(2)]).await;
    let mut a = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade A");
    let mut b = signed_connect(side.addr, &test_key(2))
        .await
        .expect("upgrade B");

    a.send(TM::Text(r#""A-hello""#.into())).await.unwrap();
    let echo = recv_msg(&mut a, RECV_SLACK).await;
    assert!(matches!(&echo, TM::Text(t) if t == r#""A-hello""#));
    let b_saw = recv(&mut b, Duration::from_millis(400)).await;
    assert_eq!(b_saw, Rcv::Timeout, "A's frame leaked to B");

    b.send(TM::Text(r#""B-hello""#.into())).await.unwrap();
    let echo = recv_msg(&mut b, RECV_SLACK).await;
    assert!(matches!(&echo, TM::Text(t) if t == r#""B-hello""#));
    let a_saw = recv(&mut a, Duration::from_millis(400)).await;
    assert_eq!(a_saw, Rcv::Timeout, "B's frame leaked to A");
}

#[tokio::test]
async fn health_metrics_count_frames_bytes_and_gauge_returns_to_zero() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let side = spawn_sidecar(up.addr.port(), IDLE, &[&test_key(1)]).await;
    let base = http_get(side.addr, "/health").await;
    assert_eq!(base.status, 200);

    let mut cli = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade");
    let _ = &up; // echo loop accepted the upstream conn
    cli.send(TM::Text(r#""hello""#.into())).await.unwrap();
    let echo = recv_msg(&mut cli, RECV_SLACK).await;
    assert!(matches!(&echo, TM::Text(t) if t == r#""hello""#));

    cli.close(None).await.unwrap();
    // Drain until the close handshake completes.
    loop {
        match recv(&mut cli, RECV_SLACK).await {
            Rcv::Eof => break,
            Rcv::Timeout => panic!("connection did not finish closing"),
            Rcv::Msg(_) => {}
        }
    }

    // Session teardown is async: poll /health until the gauge settles.
    let mut m = None;
    for _ in 0..40 {
        let resp = http_get(side.addr, "/health").await;
        assert_eq!(resp.status, 200);
        let v: serde_json::Value = serde_json::from_str(&resp.body).unwrap();
        let met = &v["metrics"];
        if met["connections_active"].as_i64() == Some(0) {
            m = Some(met.clone());
            break;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    let met = m.expect("connections_active never returned to 0");
    // "hello" (a JSON string, 7 bytes: the proxy forwards only JSON, K68) +
    // the relayed client close = 2 frames up (Close carries no
    // bytes). Down: the echo text always; the upstream's close-echo relay
    // races the teardown, so 1 or 2 frames — either is acceptable.
    assert_eq!(met["frames_up"].as_u64(), Some(2), "client→upstream frames");
    assert_eq!(met["bytes_up"].as_u64(), Some(7), "client→upstream bytes");
    let fd = met["frames_down"].as_u64().unwrap();
    assert!((1..=2).contains(&fd), "upstream→client frames: {met}");
    assert_eq!(met["bytes_down"].as_u64(), Some(7), "upstream→client bytes");
    assert_eq!(met["handshakes_accepted"].as_u64(), Some(1));
    assert_eq!(met["upstream_connect_failures"].as_u64(), Some(0));
}

#[tokio::test]
async fn shutdown_watch_closes_live_client_and_503s_new_ones() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let side = spawn_sidecar(up.addr.port(), IDLE, &[&test_key(1)]).await;
    let mut cli = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade");

    side.shutdown.send(true).expect("flip shutdown");

    let c = recv_msg(&mut cli, RECV_SLACK).await;
    expect_close(&c, 1001, "sidecar shutting down");

    // New handshakes during drain are refused with 503 before any upgrade.
    let err = signed_connect(side.addr, &test_key(1))
        .await
        .expect_err("must be refused");
    let st = rejection_status(&err);
    assert_eq!(
        st,
        axum::http::StatusCode::SERVICE_UNAVAILABLE,
        "expected 503 during drain"
    );
}

/// K68 and karga-dev #14 end to end: a frame naming a bot of this server reaches the dashboard as it came;
/// one naming any other profile never does, and the phone gets Hermes' own refusal for it. Nothing is
/// redirected: this server's one bot is `karga-test`, so `default` is a profile it does not offer.
#[tokio::test]
async fn every_frame_reaches_a_bot_of_the_server_and_no_other_profile() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar_in(up.addr.port(), IDLE, &[&test_key(1)], "karga-test").await;
    let mut cli = signed_connect(side.addr, &test_key(1)).await.expect("upgrade");
    let mut upstream = up.accept().await;

    cli.send(TM::Text(r#"{"jsonrpc":"2.0","id":1,"method":"session.create","params":{"profile":"karga-test","source":"karga"}}"#.into()))
        .await
        .unwrap();
    let sent: serde_json::Value = match recv_msg(&mut upstream, RECV_SLACK).await {
        TM::Text(t) => serde_json::from_str(&t).unwrap(),
        other => panic!("expected the create upstream, got {other:?}"),
    };
    assert_eq!(sent["params"]["profile"], "karga-test");
    assert_eq!(sent["method"], "session.create");

    for (id, refused) in [
        (
            2,
            r#"{"jsonrpc":"2.0","id":2,"method":"session.create","params":{"profile":"default","source":"karga"}}"#,
        ),
        (
            3,
            r#"{"jsonrpc":"2.0","id":3,"method":"profiles.create","params":{"name":"x"}}"#,
        ),
        (
            4,
            r#"{"jsonrpc":"2.0","id":4,"method":"cron.manage","params":{"action":"add","deliver":"bot-chat:default"}}"#,
        ),
    ] {
        cli.send(TM::Text(refused.into())).await.unwrap();
        let answer: serde_json::Value = match recv_msg(&mut cli, RECV_SLACK).await {
            TM::Text(t) => serde_json::from_str(&t).unwrap(),
            other => panic!("expected the refusal, got {other:?}"),
        };
        assert_eq!(answer["id"], id);
        assert_eq!(answer["error"]["message"], "profile_mismatch");
    }
    cli.send(TM::Text("not json".into())).await.unwrap();
    match recv_msg(&mut cli, RECV_SLACK).await {
        TM::Text(t) => assert!(t.contains("-32700"), "{t}"),
        other => panic!("expected Hermes' parse error, got {other:?}"),
    }

    // Nothing refused reached the dashboard: the next frame it sees is the one after them.
    cli.send(TM::Text(r#"{"jsonrpc":"2.0","id":4,"method":"gateway.ping"}"#.into())).await.unwrap();
    match recv_msg(&mut upstream, RECV_SLACK).await {
        TM::Text(t) => assert!(t.contains("gateway.ping"), "{t}"),
        other => panic!("expected the ping, got {other:?}"),
    }
}

/// BL-01 (karga-dev #28) end to end, through the real router and its guard: a phone answers an approval in a
/// chat of the second bot, and the frame the gateway gets names that bot. Hermes routes on `profile` first
/// and strips it for this verb itself, so the authority's four-key check still passes. Without a profile the
/// frame is the four keys, as before. BL-02: the question itself reaches the phone as the approval request it
/// knows (`karga-prompt-<id>`), not as the event the gateway sent.
#[tokio::test]
async fn an_approval_answered_in_another_bot_reaches_that_bot() {
    let up = FakeUpstream::bind().await;
    let side =
        spawn_sidecar_with_bots(up.addr.port(), IDLE, &[&test_key(1)], "default", &["ops"]).await;
    let mut cli = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade");
    let mut upstream = up.accept().await;

    // The canonical wire, as Hermes 1.0.0 announces it (wire::tests `canonical()`); the phone sees it too.
    let ready = r#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"skin":{},"change_events":true,"heartbeat":true,"resumed_handshake":true,"session_authority":true}}}"#;
    upstream.send(TM::Text(ready.into())).await.unwrap();
    match recv_msg(&mut cli, RECV_SLACK).await {
        TM::Text(t) => assert_eq!(t, ready, "gateway.ready reaches the phone as it came"),
        other => panic!("expected gateway.ready, got {other:?}"),
    }
    // A question in a chat of `ops`, asked at the generation its event carries. The phone got no word of
    // the chat's bot here, so the answer names the bot the phone names, as before.
    const CHAT: &str = "local-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    const ASK: &str = "srq-000000000000000000000000";
    let asked = serde_json::json!({"jsonrpc":"2.0","method":"event","params":{"type":"approval.request","session_id":CHAT,"payload":{"prompt_id":ASK,"kind":"approval","execution_generation":4,"command":"ls"}}});
    upstream.send(TM::Text(asked.to_string())).await.unwrap();
    // The phone gets the approval request the relay would make for an old client, under an id of ours.
    let seen: serde_json::Value = match recv_msg(&mut cli, RECV_SLACK).await {
        TM::Text(t) => serde_json::from_str(&t).unwrap(),
        other => panic!("expected the question, got {other:?}"),
    };
    assert_eq!(
        seen,
        serde_json::json!({"jsonrpc":"2.0","id":format!("karga-prompt-{ASK}"),"method":"approval","params":{"session_id":CHAT,"request_id":ASK,"command":"ls"}})
    );

    // Answered in ops: the frame that reaches the gateway names ops, next to the four keys.
    cli.send(TM::Text(
        serde_json::json!({"jsonrpc":"2.0","id":9,"method":"approval.respond","params":{"session_id":CHAT,"request_id":ASK,"choice":"once","profile":"ops"}})
            .to_string(),
    ))
    .await
    .unwrap();
    let sent: serde_json::Value = match recv_msg(&mut upstream, RECV_SLACK).await {
        TM::Text(t) => serde_json::from_str(&t).unwrap(),
        other => panic!("expected the answer upstream, got {other:?}"),
    };
    assert_eq!(sent["method"], "approval.respond");
    assert_eq!(sent["id"], 9);
    assert_eq!(
        sent["params"],
        serde_json::json!({"session_id":CHAT,"execution_generation":4,"prompt_id":ASK,"choice":"once","profile":"ops"})
    );

    // Answered in the default bot, without a profile: the chat was the phone's word in the frame before
    // (`ops`), so that is where the answer goes now (BL-02: a frame that names a chat and its bot says
    // which bot the chat is in, and the answer follows it).
    cli.send(TM::Text(
        serde_json::json!({"jsonrpc":"2.0","id":10,"method":"approval.respond","params":{"session_id":CHAT,"request_id":ASK,"choice":"deny"}})
            .to_string(),
    ))
    .await
    .unwrap();
    let sent: serde_json::Value = match recv_msg(&mut upstream, RECV_SLACK).await {
        TM::Text(t) => serde_json::from_str(&t).unwrap(),
        other => panic!("expected the answer upstream, got {other:?}"),
    };
    assert_eq!(sent["id"], 10);
    assert_eq!(
        sent["params"],
        serde_json::json!({"session_id":CHAT,"execution_generation":4,"prompt_id":ASK,"choice":"deny","profile":"ops"})
    );

    // A chat the phone never named a bot for: answered without a profile, the four keys, as before.
    const OTHER: &str = "local-0000000000000000000000000000000000000000000000000000000000000000";
    const ASK2: &str = "srq-000000000000000000000001";
    let asked = serde_json::json!({"jsonrpc":"2.0","method":"event","params":{"type":"approval.request","session_id":OTHER,"payload":{"prompt_id":ASK2,"kind":"approval","execution_generation":2,"command":"ls"}}});
    upstream.send(TM::Text(asked.to_string())).await.unwrap();
    let seen: serde_json::Value = match recv_msg(&mut cli, RECV_SLACK).await {
        TM::Text(t) => serde_json::from_str(&t).unwrap(),
        other => panic!("expected the question, got {other:?}"),
    };
    assert_eq!(seen["id"], format!("karga-prompt-{ASK2}"));
    cli.send(TM::Text(
        serde_json::json!({"jsonrpc":"2.0","id":11,"method":"approval.respond","params":{"session_id":OTHER,"request_id":ASK2,"choice":"once"}})
            .to_string(),
    ))
    .await
    .unwrap();
    let sent: serde_json::Value = match recv_msg(&mut upstream, RECV_SLACK).await {
        TM::Text(t) => serde_json::from_str(&t).unwrap(),
        other => panic!("expected the answer upstream, got {other:?}"),
    };
    assert_eq!(sent["id"], 11);
    assert_eq!(
        sent["params"],
        serde_json::json!({"session_id":OTHER,"execution_generation":2,"prompt_id":ASK2,"choice":"once"})
    );
}

/// BL-02 end to end, through the real router, guard and both pumps: a fake gateway that, like the real one,
/// takes a respond call only when it names the bot the chat is in. A question in the second bot is answered by
/// a response frame, by `clarify.lock` and by a skip, each reaching the gateway as a `clarify.respond` with
/// that bot; the gateway's settling and its reply to the call never reach the phone; and a `stale_generation`
/// refusal sends the call once more, with the generation the gateway named.
#[tokio::test]
async fn a_question_in_the_second_bot_is_answered_in_that_bot_by_every_way_the_phone_answers() {
    let up = FakeUpstream::bind().await;
    let side =
        spawn_sidecar_with_bots(up.addr.port(), IDLE, &[&test_key(1)], "default", &["ops"]).await;
    let mut cli = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade");
    let mut upstream = up.accept().await;
    const CHAT: &str = "local-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    const STORED: &str = "local-fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

    /// What one side sent, as JSON.
    async fn json_from<S>(ws: &mut S) -> serde_json::Value
    where
        S: futures_util::Stream<Item = Result<TM, tokio_tungstenite::tungstenite::Error>> + Unpin,
    {
        match recv_msg(ws, RECV_SLACK).await {
            TM::Text(t) => serde_json::from_str(&t).expect("json"),
            other => panic!("expected a text frame, got {other:?}"),
        }
    }
    // The fake gateway takes a respond call only for the bot the chat is in, as the authority does
    // (`gateway/session_controls.py`, `_dispatch_checked`): one for another bot finds no such prompt.
    async fn taken(upstream: &mut UpWs, prompt: &str, answer: &str, generation: i64) -> String {
        let sent = json_from(upstream).await;
        assert_eq!(sent["method"], "clarify.respond", "{sent}");
        assert_eq!(
            sent["params"]["profile"], "ops",
            "the chat is in ops: without its name the authority looks in the default bot ({sent})"
        );
        assert_eq!(sent["params"]["session_id"], CHAT);
        assert_eq!(sent["params"]["prompt_id"], prompt);
        assert_eq!(sent["params"]["answer"], answer);
        assert_eq!(sent["params"]["execution_generation"], generation);
        assert_eq!(
            sent["params"].as_object().unwrap().len(),
            5,
            "the four keys and the bot: {sent}"
        );
        sent["id"].as_str().unwrap().to_owned()
    }
    let ready = r#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"skin":{},"change_events":true,"heartbeat":true,"resumed_handshake":true,"session_authority":true}}}"#;
    upstream.send(TM::Text(ready.into())).await.unwrap();
    match recv_msg(&mut cli, RECV_SLACK).await {
        TM::Text(t) => assert!(t.contains("gateway.ready")),
        other => panic!("expected gateway.ready, got {other:?}"),
    }
    // The phone opens a chat in `ops`: the gateway gets the create with the bot named and no `source`.
    cli.send(TM::Text(
        serde_json::json!({"jsonrpc":"2.0","id":7,"method":"session.create","params":{"source":"karga","profile":"ops"}})
            .to_string(),
    ))
    .await
    .unwrap();
    let create = json_from(&mut upstream).await;
    assert_eq!(create["method"], "session.create");
    assert_eq!(create["params"]["profile"], "ops");
    assert!(create["params"].get("source").is_none(), "{create}");
    upstream.send(TM::Text(
        serde_json::json!({"jsonrpc":"2.0","id":7,"result":{"session_id":CHAT,"stored_session_id":STORED,"execution_generation":4,"running":true,"info":{"title":null}}}).to_string(),
    )).await.unwrap();
    let created = json_from(&mut cli).await;
    assert_eq!(
        created["result"]["info"]["title"], "",
        "a null title is made readable, through the pumps"
    );

    // Hermes asks in that chat; the phone gets the request it knows; nothing else of the event.
    async fn ask(upstream: &mut UpWs, cli: &mut Ws, prompt: &str) {
        upstream.send(TM::Text(
            serde_json::json!({"jsonrpc":"2.0","method":"event","params":{"type":"clarify.request","session_id":CHAT,"execution_generation":4,"payload":{"kind":"clarify","prompt_id":prompt,"execution_generation":4,"question":"Which?","choices":["a","b"],"multi_select":false}}}).to_string(),
        )).await.unwrap();
        let seen = json_from(cli).await;
        assert_eq!(
            seen,
            serde_json::json!({"jsonrpc":"2.0","id":format!("karga-prompt-{prompt}"),"method":"clarify","params":{"session_id":CHAT,"questions":[{"qid":prompt,"question":"Which?","choices":["a","b"],"multi_select":false}]}})
        );
    }
    // The gateway settles a prompt and answers the call: the phone gets neither, and the next frame it
    // reads is the marker after them.
    async fn settle_and_answer(upstream: &mut UpWs, cli: &mut Ws, id: String, prompt: &str) {
        upstream.send(TM::Text(
            serde_json::json!({"jsonrpc":"2.0","method":"event","params":{"type":"clarify.settled","session_id":CHAT,"payload":{"prompt_id":prompt,"execution_generation":4}}}).to_string(),
        )).await.unwrap();
        upstream.send(TM::Text(
            serde_json::json!({"jsonrpc":"2.0","id":id,"result":{"status":"resolved","prompt_id":prompt}}).to_string(),
        )).await.unwrap();
        upstream
            .send(TM::Text(marker(prompt.to_owned())))
            .await
            .unwrap();
        let next = json_from(cli).await;
        assert_eq!(
            next["params"]["type"], "message.delta",
            "neither the settling nor the reply reached the phone: {next}"
        );
    }
    fn marker(prompt: String) -> String {
        serde_json::json!({"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":CHAT,"seq":1,"payload":{"text":prompt}}}).to_string()
    }

    // 1. A response frame with the answer.
    ask(&mut upstream, &mut cli, "pr-1").await;
    cli.send(TM::Text(
        serde_json::json!({"jsonrpc":"2.0","id":"karga-prompt-pr-1","result":{"answers":{"pr-1":"a"}}}).to_string(),
    ))
    .await
    .unwrap();
    let id = taken(&mut upstream, "pr-1", "a", 4).await;
    assert!(id.starts_with("karga-answer-"), "{id}");
    settle_and_answer(&mut upstream, &mut cli, id, "pr-1").await;

    // 2. A `clarify.lock`: the call goes up the same way, and the phone gets the lock's answer.
    ask(&mut upstream, &mut cli, "pr-2").await;
    cli.send(TM::Text(
        serde_json::json!({"jsonrpc":"2.0","id":10,"method":"clarify.lock","params":{"request_id":"karga-prompt-pr-2","question_id":"pr-2","answer":"b"}}).to_string(),
    ))
    .await
    .unwrap();
    let id = taken(&mut upstream, "pr-2", "b", 4).await;
    assert_eq!(
        json_from(&mut cli).await,
        serde_json::json!({"jsonrpc":"2.0","id":10,"result":{"status":"ok","remaining":[]}})
    );
    settle_and_answer(&mut upstream, &mut cli, id, "pr-2").await;

    // 3. A skip.
    ask(&mut upstream, &mut cli, "pr-3").await;
    cli.send(TM::Text(
        serde_json::json!({"jsonrpc":"2.0","id":"karga-prompt-pr-3","result":{"answers":null}})
            .to_string(),
    ))
    .await
    .unwrap();
    let id = taken(&mut upstream, "pr-3", "", 4).await;
    settle_and_answer(&mut upstream, &mut cli, id, "pr-3").await;

    // 4. The gateway refuses the generation: the same call comes once more, at the generation it named, and
    //    the reply to that one is swallowed like any other.
    ask(&mut upstream, &mut cli, "pr-4").await;
    cli.send(TM::Text(
        serde_json::json!({"jsonrpc":"2.0","id":"karga-prompt-pr-4","result":{"answers":{"pr-4":"d"}}}).to_string(),
    ))
    .await
    .unwrap();
    let id = taken(&mut upstream, "pr-4", "d", 4).await;
    upstream.send(TM::Text(
        serde_json::json!({"jsonrpc":"2.0","id":id,"error":{"code":4001,"message":"stale_generation","data":{"reason":"stale_generation","execution_generation":5}}}).to_string(),
    )).await.unwrap();
    let again = taken(&mut upstream, "pr-4", "d", 5).await;
    assert_ne!(again, id, "the retry is a call of its own");
    settle_and_answer(&mut upstream, &mut cli, again, "pr-4").await;
}

/// BL-03 end to end, through the real router, guard and both pumps: a question is asked in a chat of the
/// second bot, the phone's socket drops, and on the next socket — whose step never saw the event — the
/// resume's answer carries the questions that wait as open requests, the field the phone reads cards
/// from. A card the listing put up comes down with Hermes' settling; the answer the phone gives on the new
/// socket reaches the gateway as a `clarify.respond` with the bot's name, which the ledger kept from the
/// first.
#[tokio::test]
async fn a_question_that_waited_through_a_dropped_socket_is_answered_on_the_next() {
    use tokio::net::TcpListener;
    // Two sockets of the phone, so two connections of the gateway: one accepted per socket.
    let listener = TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind upstream");
    let side = spawn_sidecar_with_bots(
        listener.local_addr().unwrap().port(),
        IDLE,
        &[&test_key(1)],
        "default",
        &["ops"],
    )
    .await;
    async fn accept(listener: &TcpListener) -> UpWs {
        let (stream, _) = listener.accept().await.expect("upstream accept");
        tokio_tungstenite::accept_async(stream)
            .await
            .expect("upstream handshake")
    }
    async fn json_from<S>(ws: &mut S) -> serde_json::Value
    where
        S: futures_util::Stream<Item = Result<TM, tokio_tungstenite::tungstenite::Error>> + Unpin,
    {
        match recv_msg(ws, RECV_SLACK).await {
            TM::Text(t) => serde_json::from_str(&t).expect("json"),
            other => panic!("expected a text frame, got {other:?}"),
        }
    }
    async fn ready(upstream: &mut UpWs, cli: &mut Ws) {
        let ready = r#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"skin":{},"change_events":true,"heartbeat":true,"resumed_handshake":true,"session_authority":true}}}"#;
        upstream.send(TM::Text(ready.to_owned())).await.unwrap();
        match recv_msg(cli, RECV_SLACK).await {
            TM::Text(t) => assert!(t.contains("gateway.ready"), "{t}"),
            other => panic!("expected gateway.ready, got {other:?}"),
        }
    }
    const CHAT: &str = "local-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    const STORED: &str = "local-fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

    // 1. The first socket: the phone opens a chat in `ops`, and Hermes asks in it. The phone gets the
    //    request it knows and does not answer yet.
    let mut cli = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade");
    let mut upstream = accept(&listener).await;
    ready(&mut upstream, &mut cli).await;
    cli.send(TM::Text(
        serde_json::json!({"jsonrpc":"2.0","id":7,"method":"session.create","params":{"source":"karga","profile":"ops"}})
            .to_string(),
    ))
    .await
    .unwrap();
    let create = json_from(&mut upstream).await;
    assert_eq!(create["method"], "session.create");
    assert_eq!(create["params"]["profile"], "ops");
    upstream
        .send(TM::Text(
            serde_json::json!({"jsonrpc":"2.0","id":7,"result":{"session_id":CHAT,"stored_session_id":STORED,"execution_generation":4,"running":true,"info":{"title":null}}}).to_string(),
        ))
        .await
        .unwrap();
    json_from(&mut cli).await;
    upstream
        .send(TM::Text(
            serde_json::json!({"jsonrpc":"2.0","method":"event","params":{"type":"clarify.request","session_id":CHAT,"execution_generation":4,"payload":{"kind":"clarify","prompt_id":"pr-1","execution_generation":4,"question":"Which?","choices":["a","b"],"multi_select":false}}}).to_string(),
        ))
        .await
        .unwrap();
    let seen = json_from(&mut cli).await;
    assert_eq!(
        seen["id"], "karga-prompt-pr-1",
        "the question, as the request the phone knows: {seen}"
    );

    // 2. The phone's socket drops, the question waiting.
    drop(cli);
    drop(upstream);

    // 3. A new socket, whose step never saw the event. The phone resumes the stored chat as the app does,
    //    naming no bot; Hermes' answer carries the question in `prompts` and no open request of its own.
    let mut cli = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade again");
    let mut upstream = accept(&listener).await;
    ready(&mut upstream, &mut cli).await;
    cli.send(TM::Text(
        serde_json::json!({"jsonrpc":"2.0","id":2,"method":"session.resume","params":{"session_id":STORED,"source":"karga"}})
            .to_string(),
    ))
    .await
    .unwrap();
    let resume = json_from(&mut upstream).await;
    assert_eq!(resume["method"], "session.resume");
    assert_eq!(resume["params"]["session_id"], STORED);
    let question = serde_json::json!({"kind":"clarify","prompt_id":"pr-1","execution_generation":4,"question":"Which?","choices":["a","b"],"multi_select":false});
    let other = serde_json::json!({"kind":"clarify","prompt_id":"pr-2","execution_generation":4,"question":"Why?","choices":["c"],"multi_select":false});
    upstream
        .send(TM::Text(
            serde_json::json!({"jsonrpc":"2.0","id":2,"result":{"session_id":CHAT,"stored_session_id":STORED,"execution_generation":4,"authority_epoch":3,"replay_epoch":"e","messages":[],"message_count":0,"running":true,"pending":[],"prompts":[question, other],"open_requests":[],"info":{"title":null}}}).to_string(),
        ))
        .await
        .unwrap();
    let resumed = json_from(&mut cli).await;
    assert_eq!(resumed["id"], 2);
    assert_eq!(
        resumed["result"]["open_requests"],
        serde_json::json!([
            {"id":"karga-prompt-pr-1","method":"clarify","params":{"session_id":CHAT,"questions":[{"qid":"pr-1","question":"Which?","choices":["a","b"],"multi_select":false}]}},
            {"id":"karga-prompt-pr-2","method":"clarify","params":{"session_id":CHAT,"questions":[{"qid":"pr-2","question":"Why?","choices":["c"],"multi_select":false}]}}
        ]),
        "the questions that wait are on cards: {resumed}"
    );
    assert_eq!(
        resumed["result"]["prompts"],
        serde_json::json!([question, other]),
        "Hermes' own list is where it was"
    );

    // 4. The second is settled elsewhere: a card the listing put up on this socket comes down with the
    //    cancel, as a live event's does.
    upstream
        .send(TM::Text(
            serde_json::json!({"jsonrpc":"2.0","method":"event","params":{"type":"clarify.settled","session_id":CHAT,"payload":{"prompt_id":"pr-2","execution_generation":4}}}).to_string(),
        ))
        .await
        .unwrap();
    let cancel = json_from(&mut cli).await;
    assert_eq!(
        cancel,
        serde_json::json!({"jsonrpc":"2.0","method":"event","params":{"type":"request.cancel","session_id":CHAT,"payload":{"id":"karga-prompt-pr-2","method":"clarify","reason":"resolved"}}})
    );

    // 5. The phone answers the first: the gateway gets the call with the bot's name, which this socket
    //    never heard: the ledger kept it from the first one.
    cli.send(TM::Text(
        serde_json::json!({"jsonrpc":"2.0","id":"karga-prompt-pr-1","result":{"answers":{"pr-1":"a"}}}).to_string(),
    ))
    .await
    .unwrap();
    let sent = json_from(&mut upstream).await;
    assert_eq!(sent["method"], "clarify.respond", "{sent}");
    assert_eq!(
        sent["params"],
        serde_json::json!({"session_id":CHAT,"execution_generation":4,"prompt_id":"pr-1","answer":"a","profile":"ops"}),
        "answered in ops, as the chat was opened"
    );
}
