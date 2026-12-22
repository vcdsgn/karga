//! Handshake auth: forged/replayed/unpaired e2e, rate limits, nonce storm,
//! /health shape, method checks. AUDIT F4/F5/F8 e2e.
#![allow(dead_code)]

use crate::common::*;
use futures_util::SinkExt;
use tokio_tungstenite::tungstenite::Message as TM;

#[tokio::test]
async fn signed_handshake_happy_path() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let mut cli = signed_connect(side.addr, &test_key(1))
        .await
        .expect("valid handshake must pass");
    cli.send(TM::Text(r#""ping""#.into())).await.unwrap();
    let echo = recv_msg(&mut cli, RECV_SLACK).await;
    assert!(matches!(&echo, TM::Text(t) if t == r#""ping""#), "{echo:?}");

    // The upstream saw the token riding the upgrade query (by design, F7.4).
    let uri = uri_of(&up);
    assert!(uri.path().starts_with("/api/ws"), "path: {uri}");
    assert!(
        uri.query().unwrap_or("").contains("token="),
        "token must ride the query: {uri}"
    );
}

#[tokio::test]
async fn forged_signature_is_401_and_does_not_burn_the_nonce() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let victim = test_key(1);
    let imposter = test_key(2);

    let nonce = fetch_nonce(side.addr).await;
    let bad_sig = sign_nonce(&imposter, &nonce);
    let err = match connect_ws_raw(side.addr, &pubkey_b64(&victim), &nonce, &bad_sig).await {
        Err(e) => e,
        Ok(_) => panic!("forged signature must not upgrade"),
    };
    assert_eq!(rejection_status(&err).as_u16(), 401, "forged sig → 401");

    // AUDIT F4: the failed attempt must not have consumed the nonce —
    // the rightful owner can still complete the handshake with it.
    let good_sig = sign_nonce(&victim, &nonce);
    connect_ws_raw(side.addr, &pubkey_b64(&victim), &nonce, &good_sig)
        .await
        .expect("nonce must survive a failed signature");
}

#[tokio::test]
async fn replayed_nonce_is_401() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let sk = test_key(1);
    let nonce = fetch_nonce(side.addr).await;
    let sig = sign_nonce(&sk, &nonce);
    let dev = pubkey_b64(&sk);

    connect_ws_raw(side.addr, &dev, &nonce, &sig)
        .await
        .expect("first use ok");
    let err = match connect_ws_raw(side.addr, &dev, &nonce, &sig).await {
        Err(e) => e,
        Ok(_) => panic!("replayed nonce must not upgrade"),
    };
    assert_eq!(rejection_status(&err).as_u16(), 401, "replayed nonce → 401");
}

#[tokio::test]
async fn unpaired_device_is_401() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let outsider = test_key(9);
    let err = match signed_connect(side.addr, &outsider).await {
        Err(e) => e,
        Ok(_) => panic!("unpaired device must not upgrade"),
    };
    assert_eq!(rejection_status(&err).as_u16(), 401);
}

#[tokio::test]
async fn malformed_handshake_headers_are_401() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let sk = test_key(1);
    let nonce = fetch_nonce(side.addr).await;
    let dev = pubkey_b64(&sk);
    let sig = sign_nonce(&sk, &nonce);

    let cases: Vec<(&str, String, String, String)> = vec![
        ("empty device", String::new(), nonce.clone(), sig.clone()),
        ("empty nonce", dev.clone(), String::new(), sig.clone()),
        ("short nonce", dev.clone(), "abc".into(), sig.clone()),
        (
            "oversized device (rejected pre-decode)",
            "x".repeat(200),
            nonce.clone(),
            sig.clone(),
        ),
        ("non-base64 sig", dev.clone(), nonce.clone(), "z".repeat(88)),
        (
            "sig one char short",
            dev.clone(),
            nonce.clone(),
            sig[..87].to_string(),
        ),
        (
            "non-base64 device",
            "not-base64!!".into(),
            nonce.clone(),
            sig.clone(),
        ),
        (
            "wrong-length device",
            "YQ==".into(),
            nonce.clone(),
            sig.clone(),
        ),
    ];
    for (name, d, n, s) in cases {
        let err = match connect_ws_raw(side.addr, &d, &n, &s).await {
            Err(e) => e,
            Ok(_) => panic!("case {name:?}: expected 401, got a live upgrade"),
        };
        assert_eq!(
            rejection_status(&err).as_u16(),
            401,
            "case {name:?} must 401"
        );
    }
}

#[tokio::test]
async fn challenge_rate_limit_429_after_burst() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;

    for i in 0..10 {
        let resp = http_get(side.addr, "/challenge").await;
        assert_eq!(resp.status, 200, "request {i} within burst must pass");
    }
    // Five rapid concurrent requests: all must be denied (refill is 1/s).
    let mut tasks = Vec::new();
    for _ in 0..5 {
        let addr = side.addr;
        tasks.push(tokio::spawn(async move {
            http_get(addr, "/challenge").await.status
        }));
    }
    for t in tasks {
        assert_eq!(t.await.unwrap(), 429, "burst exhausted → 429");
    }

    let resp = http_get(side.addr, "/health").await;
    let v: serde_json::Value = serde_json::from_str(&resp.body).unwrap();
    assert_eq!(v["metrics"]["rate_limited_challenge"].as_u64(), Some(5));
}

#[tokio::test]
async fn ws_rate_limit_429_after_burst() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let sk = test_key(1);
    let (dev, nonce, sig) = (pubkey_b64(&sk), "A".repeat(44), "B".repeat(88));

    // 20 attempts with a never-valid handshake → 20× 401 (each burns a /ws token).
    for i in 0..20 {
        let err = match connect_ws_raw(side.addr, &dev, &nonce, &sig).await {
            Err(e) => e,
            Ok(_) => panic!("attempt {i} must be rejected"),
        };
        assert_eq!(rejection_status(&err).as_u16(), 401, "attempt {i}");
    }
    // Attempt 21+ hits the /ws bucket → 429 before auth is even evaluated.
    for i in 0..3 {
        let err = match connect_ws_raw(side.addr, &dev, &nonce, &sig).await {
            Err(e) => e,
            Ok(_) => panic!("over-burst attempt {i} must be rejected"),
        };
        assert_eq!(
            rejection_status(&err).as_u16(),
            429,
            "attempt {} past burst",
            21 + i
        );
    }

    // And the counter says so.
    let resp = http_get(side.addr, "/health").await;
    let v: serde_json::Value = serde_json::from_str(&resp.body).unwrap();
    assert!(
        v["metrics"]["rate_limited_ws"].as_u64().unwrap() >= 1,
        "rate_limited_ws counter: {v}"
    );
}

/// AUDIT F4 nonce-storm probe: hammer /challenge as fast as the loopback
/// allows and watch the store. The rate limiter must wall the nonce cap —
/// issuance stays far below NONCE_CAP (4096) and the cap rejection counter
/// stays at zero because the bucket runs dry first.
#[tokio::test]
async fn nonce_storm_rate_limiter_walls_the_store() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;

    let mut ok = 0u32;
    let mut limited = 0u32;
    for _ in 0..250 {
        match http_get(side.addr, "/challenge").await.status {
            200 => ok += 1,
            429 => limited += 1,
            other => panic!("unexpected status {other}"),
        }
    }
    assert!(
        limited >= 200,
        "storm must be limited (ok={ok}, limited={limited})"
    );
    assert!(ok <= 50, "issuance must stay near the burst cap (ok={ok})");

    let resp = http_get(side.addr, "/health").await;
    let v: serde_json::Value = serde_json::from_str(&resp.body).unwrap();
    let met = &v["metrics"];
    assert_eq!(met["challenges_issued"].as_u64(), Some(ok as u64));
    assert_eq!(
        met["nonce_cap_rejections"].as_u64(),
        Some(0),
        "nonce cap must be unreachable behind the rate limiter: {met}"
    );
    assert_eq!(met["rate_limited_challenge"].as_u64(), Some(limited as u64));
}

#[tokio::test]
async fn health_is_unauthenticated_and_complete() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let resp = http_get(side.addr, "/health").await;
    assert_eq!(resp.status, 200);
    let v: serde_json::Value = serde_json::from_str(&resp.body).unwrap();
    assert_eq!(v["ok"].as_bool(), Some(true));
    assert_eq!(v["service"].as_str(), Some("karga-core"));
    // K68: the server names the Hermes profile it serves, so a phone can show it (the pairing contract carries none)
    assert_eq!(v["profile"].as_str(), Some("default"));
    // karga-dev #14: every bot the server offers, the default one first, each with whether the gateway serves
    // it. This server names no other, and nothing here has asked a gateway.
    assert_eq!(
        v["profiles"],
        serde_json::json!([{"name": "default", "served": true}])
    );
    for key in [
        "handshakes_accepted",
        "handshakes_rejected",
        "challenges_issued",
        "nonce_cap_rejections",
        "rate_limited_challenge",
        "rate_limited_ws",
        "upstream_connect_failures",
        "connections_total",
        "connections_active",
        "frames_up",
        "bytes_up",
        "frames_down",
        "bytes_down",
    ] {
        assert!(
            v["metrics"].get(key).is_some(),
            "/health missing metric {key}"
        );
    }
    // The gateway as the last socket of this server's own learned of it (`wire.rs`): named from the
    // start, and nothing until one asked.
    assert!(v.get("hermes").is_some(), "/health names the Hermes it talks to");
    assert!(v["hermes"].is_null(), "no socket of this server's own has asked yet: {}", v["hermes"]);
    // BL-11: this karga-core passes the phone's `submission_id` on (and removes it on the legacy wire), so the
    // app can retry a send under the same id; an older one says nothing here, and the app sends as before.
    assert_eq!(
        v["submission_ids"].as_bool(),
        Some(true),
        "/health says whether this karga-core knows submission ids: {v}"
    );
}

#[tokio::test]
async fn wrong_methods_405_and_unknown_paths_404() {
    let up = FakeUpstream::bind().await;
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;

    let post = |path: &'static str| async move {
        let mut s = tokio::net::TcpStream::connect(side.addr).await.unwrap();
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        s.write_all(
            format!("POST {path} HTTP/1.1\r\nHost: qa\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                .as_bytes(),
        )
        .await
        .unwrap();
        let mut buf = String::new();
        s.read_to_string(&mut buf).await.unwrap();
        buf.split_whitespace()
            .nth(1)
            .unwrap()
            .parse::<u16>()
            .unwrap()
    };
    assert_eq!(post("/challenge").await, 405);
    assert_eq!(post("/ws").await, 405);
    assert_eq!(http_get(side.addr, "/nope").await.status, 404);
}

/// AUDIT F4: exactly one of N racing verifiers can win a single-use nonce.
#[tokio::test]
async fn nonce_race_has_exactly_one_winner() {
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let side = spawn_sidecar(up.addr.port(), 300, &[&test_key(1)]).await;
    let sk = test_key(1);
    let nonce = fetch_nonce(side.addr).await;
    let dev = pubkey_b64(&sk);
    let sig = sign_nonce(&sk, &nonce);

    let mut tasks = Vec::new();
    for _ in 0..6 {
        let (addr, dev, nonce, sig) = (side.addr, dev.clone(), nonce.clone(), sig.clone());
        tasks.push(tokio::spawn(async move {
            match connect_ws_raw(addr, &dev, &nonce, &sig).await {
                Ok(_) => true,
                Err(e) => {
                    assert_eq!(rejection_status(&e).as_u16(), 401, "losers must 401");
                    false
                }
            }
        }));
    }
    let mut upgrades = 0;
    for t in tasks {
        if t.await.unwrap() {
            upgrades += 1;
        }
    }
    assert_eq!(upgrades, 1, "exactly one winner");

    let resp = http_get(side.addr, "/health").await;
    let v: serde_json::Value = serde_json::from_str(&resp.body).unwrap();
    assert_eq!(v["metrics"]["handshakes_accepted"].as_u64(), Some(1));
    assert_eq!(v["metrics"]["handshakes_rejected"].as_u64(), Some(5));
}
