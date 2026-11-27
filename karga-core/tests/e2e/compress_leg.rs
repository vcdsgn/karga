//! X1-C (HQ10 R2 Fix A): the compressed chat leg, end to end through the real
//! router — the negotiated path and the path an app that never heard of it takes.
//!
//! Both directions, both agreements. The un-negotiated tests are the ones that
//! matter most: an app build from before X1-C must connect to this sidecar and
//! see byte-identical frames, and this sidecar must not change what an old build
//! gets. If either of these breaks, V's phone is the thing that breaks.
#![allow(dead_code)]

use crate::common::*;
use crate::compress;
use futures_util::SinkExt;
use tokio_tungstenite::tungstenite::Message as TM;

/// A transcript-shaped payload: the shape the resume frame has, big enough that
/// compression is a win (the floor is [`compress::MIN_BYTES`]).
fn transcript(len: usize) -> String {
    let mut s = String::from("{\"jsonrpc\":\"2.0\",\"result\":{\"messages\":[");
    while s.len() < len {
        s.push_str("{\"role\":\"user\",\"text\":\"a real sentence from V's chat\",\"row_id\":7},");
    }
    s.pop(); // valid JSON: the proxy forwards only what it can read (K68)
    s.push_str("]}}");
    s
}

fn body(s: &str) -> Vec<u8> {
    compress::gzip(s.as_bytes()).expect("gzip")
}

/// Negotiated, upstream → client: the big seed frame rides gzipped and arrives
/// whole. This is the 1.77 MB resume frame on V's slow leg.
#[tokio::test]
async fn a_negotiated_leg_carries_the_seed_frame_gzipped() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let mut cli = signed_connect_with(side.addr, &test_key(1), &[("x-karga-compress", "gzip1")])
        .await
        .expect("upgrade");
    let mut upstream = up.accept().await;

    let seed = transcript(300_000);
    upstream.send(TM::Text(seed.clone())).await.expect("send");

    match recv_msg(&mut cli, RECV_SLACK).await {
        TM::Binary(b) => {
            assert!(compress::is_gzip(&b), "the frame must be marked gzip: {:?}", &b[..4]);
            assert!(
                b.len() * 4 < seed.len(),
                "the point is fewer bytes: {} on the wire vs {}",
                b.len(),
                seed.len()
            );
            let back = compress::gunzip(&b, 1 << 24).expect("inflate");
            assert_eq!(back, seed.as_bytes(), "the app must reassemble the exact frame");
        }
        other => panic!("a compressed leg must deliver the seed as a binary frame, got {other:?}"),
    }

    // The leg stays alive: the next frame is still coming through it.
    upstream.send(TM::Text("{\"ping\":1}".into())).await.expect("send");
    match recv_msg(&mut cli, RECV_SLACK).await {
        TM::Text(t) => assert_eq!(t.as_str(), "{\"ping\":1}"),
        other => panic!("small frames stay text, got {other:?}"),
    }
}

/// The same sidecar, an app that never advertised the capability (every build
/// before X1-C): byte-identical frames, exactly as today.
#[tokio::test]
async fn an_old_app_gets_the_frame_verbatim() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let mut cli = signed_connect(side.addr, &test_key(1)).await.expect("upgrade");
    let mut upstream = up.accept().await;

    let seed = transcript(300_000);
    upstream.send(TM::Text(seed.clone())).await.expect("send");

    match recv_msg(&mut cli, RECV_SLACK).await {
        TM::Text(t) => assert_eq!(t.as_str(), seed, "no capability, no change — verbatim splice"),
        other => panic!("an un-negotiated leg must not transform frames, got {other:?}"),
    }
}

/// Negotiated, client → upstream: the app's own big frame (a long prompt, a
/// pasted log) reaches the dashboard as the text frame it was.
#[tokio::test]
async fn a_compressed_client_frame_reaches_the_dashboard_as_text() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let mut cli = signed_connect_with(side.addr, &test_key(1), &[("x-karga-compress", "gzip1")])
        .await
        .expect("upgrade");
    let mut upstream = up.accept().await;

    let prompt = transcript(120_000);
    cli.send(TM::Binary(body(&prompt))).await.expect("send");

    match recv_msg(&mut upstream, RECV_SLACK).await {
        TM::Text(t) => assert_eq!(t.as_str(), prompt, "the dashboard sees its own text frame"),
        other => panic!("the upstream must receive text, got {other:?}"),
    }
}

/// A capability-flagged leg must not invent a transform: a frame below the floor
/// and an honest binary frame both ride on as they came.
#[tokio::test]
async fn a_negotiated_leg_leaves_what_it_cannot_win_alone() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let mut cli = signed_connect_with(side.addr, &test_key(1), &[("x-karga-compress", "gzip1")])
        .await
        .expect("upgrade");
    let mut upstream = up.accept().await;

    let small = "{\"jsonrpc\":\"2.0\",\"method\":\"gateway.ping\",\"id\":9}";
    cli.send(TM::Text(small.into())).await.expect("send");
    match recv_msg(&mut upstream, RECV_SLACK).await {
        TM::Text(t) => assert_eq!(t.as_str(), small),
        other => panic!("a small text frame must pass as text, got {other:?}"),
    }

    let raw = b"{\"binary\":true}".to_vec();
    cli.send(TM::Binary(raw.clone())).await.expect("send");
    match recv_msg(&mut upstream, RECV_SLACK).await {
        TM::Binary(b) => assert_eq!(b, raw, "binary that is not gzip is not ours to touch"),
        other => panic!("an uncompressed binary frame must pass through, got {other:?}"),
    }
}

/// An app that advertised the capability and then (through a bug, or a proxy
/// that mangles it) sends a broken gzip frame must not take the session down:
/// the frame is forwarded, the socket stays up, the next frame still works.
#[tokio::test]
async fn a_broken_gzip_frame_does_not_kill_the_session() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let mut cli = signed_connect_with(side.addr, &test_key(1), &[("x-karga-compress", "gzip1")])
        .await
        .expect("upgrade");
    let mut upstream = up.accept().await;

    cli.send(TM::Binary(vec![0x1f, 0x8b, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0xff, 0xfe]))
        .await
        .expect("send junk");
    match recv_msg(&mut upstream, RECV_SLACK).await {
        TM::Binary(b) => assert_eq!(b.len(), 10, "the junk frame is forwarded, not swallowed"),
        other => panic!("expected the junk binary frame upstream, got {other:?}"),
    }

    let ok = "{\"jsonrpc\":\"2.0\",\"id\":11}";
    cli.send(TM::Text(ok.into())).await.expect("send");
    match recv_msg(&mut upstream, RECV_SLACK).await {
        TM::Text(t) => assert_eq!(t.as_str(), ok, "the leg must still be working"),
        other => panic!("expected a text frame after the junk, got {other:?}"),
    }
}
