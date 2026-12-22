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
/// frame is the four keys, as before.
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
    // A question in a chat of `ops`, asked at the generation its event carries.
    const CHAT: &str = "local-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    const ASK: &str = "srq-000000000000000000000000";
    let asked = serde_json::json!({"jsonrpc":"2.0","method":"event","params":{"type":"approval.request","session_id":CHAT,"payload":{"prompt_id":ASK,"kind":"approval","execution_generation":4,"command":"ls"}}});
    upstream.send(TM::Text(asked.to_string())).await.unwrap();
    // The phone sees the question as it came.
    let seen: serde_json::Value = match recv_msg(&mut cli, RECV_SLACK).await {
        TM::Text(t) => serde_json::from_str(&t).unwrap(),
        other => panic!("expected the question, got {other:?}"),
    };
    assert_eq!(seen, asked);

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

    // Answered in the default bot, without a profile: the four keys, as before.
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
        serde_json::json!({"session_id":CHAT,"execution_generation":4,"prompt_id":ASK,"choice":"deny"})
    );
}
