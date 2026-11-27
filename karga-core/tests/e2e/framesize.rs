//! 16 MiB frame-cap behavior (AUDIT F3) — both directions, plus the
//! fragmented-message path that the cap does NOT cover (documented as a
//! finding, asserted as observed behavior so drift is visible).
#![allow(dead_code)]

use crate::common::*;
use futures_util::SinkExt;
use std::time::Duration;
use tokio_tungstenite::tungstenite::protocol::frame::coding::{Data as OpData, OpCode};
use tokio_tungstenite::tungstenite::protocol::frame::Frame;
use tokio_tungstenite::tungstenite::Message as TM;

const MIB: usize = 1024 * 1024;
const OVER: usize = 17 * MIB; // > MAX_MESSAGE_BYTES (16 MiB)

/// Client → sidecar: a 17 MiB message exceeds the client leg's read cap.
/// The sidecar rejects it and tears down; the client is told 1001
/// "connection ended" (the teardown close, not a policy code — noted in
/// docs/QA.md) and the upstream is told "client gone". Nothing reaches it.
#[tokio::test]
async fn oversized_client_frame_closes_connection() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let sk = test_key(1);
    let mut cli = signed_connect(side.addr, &sk).await.expect("upgrade");
    let mut upstream = up.accept().await;

    let _ = cli.send(TM::Binary(vec![0xAB; OVER])).await; // send may fail mid-flush
    let r = recv(&mut cli, RECV_SLACK).await;
    // The teardown close reaches the client before the socket closes.
    match &r {
        Rcv::Msg(TM::Close(Some(f))) => {
            assert_eq!(u16::from(f.code), 1001);
            assert_eq!(f.reason.trim(), "connection ended");
        }
        Rcv::Eof => {} // close send may lose the race with the dead leg — also fine
        other => panic!("expected teardown close or EOF, got {other:?}"),
    }
    assert_eq!(recv(&mut cli, RECV_SLACK).await, Rcv::Eof);

    // The upstream is told the client is gone; it never sees the payload.
    let c = recv_msg(&mut upstream, RECV_SLACK).await;
    expect_close(&c, 1001, "client gone");
    // The session then ends for good — EOF, never a data frame.
    let after = recv(&mut upstream, RECV_SLACK).await;
    assert_eq!(after, Rcv::Eof, "no payload may follow the close");
}

/// Upstream → sidecar: a single 17 MiB frame exceeds the upstream leg's
/// tungstenite frame cap → "upstream lost" → 1011 to the client.
#[tokio::test]
async fn oversized_upstream_single_frame_yields_1011_upstream_lost() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let mut cli = signed_connect(side.addr, &test_key(1))
        .await
        .expect("upgrade");
    let mut upstream = up.accept().await;

    // tungstenite never fragments on write: this is one 17 MiB frame.
    let _ = upstream.send(TM::Binary(vec![0xCD; OVER])).await;

    let c = recv_msg(&mut cli, RECV_SLACK).await;
    expect_close(&c, 1011, "upstream lost");
}

/// F3-b (fixed in B6, docs/QA.md): the 16 MiB message cap now covers the
/// UPSTREAM leg too (`connect_async_with_config` in proxy.rs). A fragmented
/// 17 MiB upstream message exceeds the sidecar's upstream read cap, the
/// session ends "upstream lost", and the client gets 1011 instead of a
/// 17 MiB frame it can't handle.
#[tokio::test]
async fn oversized_upstream_fragmented_message_is_rejected() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let sk = test_key(1);
    let mut cli = signed_connect(side.addr, &sk).await.expect("upgrade");
    let mut upstream = up.accept().await;

    let chunk = vec![0u8; MIB];
    for i in 0..17 {
        let opcode = if i == 0 {
            OpCode::Data(OpData::Binary)
        } else {
            OpCode::Data(OpData::Continue)
        };
        let frame = Frame::message(chunk.clone(), opcode, i == 16);
        if upstream.send(TM::Frame(frame)).await.is_err() {
            break; // sidecar stopped reading mid-stream — fine
        }
    }

    // The client is closed with 1011 "upstream lost" — never a 17 MiB frame.
    let c = recv_msg(&mut cli, Duration::from_secs(20)).await;
    expect_close(&c, 1011, "upstream lost");
    assert_eq!(recv(&mut cli, RECV_SLACK).await, Rcv::Eof);

    // No oversized payload was relayed: the session's downstream counters
    // stay below the full 17 MiB once it settles.
    drop(cli);
    let met = loop {
        let resp = http_get(side.addr, "/health").await;
        let v: serde_json::Value = serde_json::from_str(&resp.body).unwrap();
        let met = &v["metrics"];
        if met["connections_active"].as_i64() == Some(0) {
            break met.clone();
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    };
    assert_ne!(
        met["bytes_down"].as_u64(),
        Some(OVER as u64),
        "full 17 MiB must not be counted as relayed: {met}"
    );
}
