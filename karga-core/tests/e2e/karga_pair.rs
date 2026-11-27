//! Karga pairing contract v1 (docs/contracts/karga-pairing.md): every shared
//! fixture case runs through the real `/v1/pair` route. Each case gets its own
//! sidecar and session so one case can never consume another's session.

use crate::common::*;
use ed25519_dalek::{Signer, SigningKey};
use serde_json::Value;

fn fixture() -> Value {
    let path = concat!(env!("CARGO_MANIFEST_DIR"), "/../testdata/contracts/karga-pairing/pairing-v1.json");
    serde_json::from_str(&std::fs::read_to_string(path).expect("pairing fixture")).expect("fixture JSON")
}

fn is_lower_hex_16(s: &str) -> bool {
    s.len() == 16 && s.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

#[tokio::test]
async fn karga_join_fixtures_match_every_documented_status() {
    let fx = fixture();
    let qr_nonce = fx["qr"]["valid"][0]["nonce_b64"].as_str().unwrap().to_string();
    let joins: Vec<&Value> = fx["join"]["valid"]
        .as_array()
        .unwrap()
        .iter()
        .chain(fx["join"]["invalid"].as_array().unwrap())
        .collect();
    assert_eq!(joins.len(), 10, "fixture coverage changed; update the contract doc too");

    for case in joins {
        let id = case["id"].as_str().unwrap();
        let expect_status = case["expect_status"].as_u64().unwrap() as u16;
        let up = FakeUpstream::bind().await;
        let (side, sessions, _cfg) = spawn_sidecar_pairable(up.addr.port(), &[]).await;
        crate::pairing::mint_session(sessions.file(), "phone-fixture", qr_nonce.clone()).unwrap();
        assert!(sessions.refresh_from_file().unwrap(), "{id}: session armed");

        let r = http_post_json(side.addr, "/v1/pair", &case["body"].to_string()).await;
        assert_eq!(r.status, expect_status, "{id}: {}", r.body);
        let got: Value = serde_json::from_str(&r.body).expect("JSON answer");
        if id == "join-ok" {
            assert_eq!(got["ok"], Value::Bool(true), "{id}");
            assert!(is_lower_hex_16(got["fingerprint"].as_str().unwrap()), "{id}: {got}");
        } else {
            assert_eq!(got, case["expect_body"], "{id}");
        }
        let _ = side.shutdown.send(true);
    }
}

fn karga_body(sk: &SigningKey, name: &str, nonce: &str, sig: &str) -> String {
    serde_json::json!({
        "v": 1,
        "name": name,
        "pubkey_b64": pubkey_b64(sk),
        "nonce_b64": nonce,
        "sig_b64": sig,
    })
    .to_string()
}

#[tokio::test]
async fn legacy_handshake_signature_is_refused_on_the_karga_route() {
    let up = FakeUpstream::bind().await;
    let (side, sessions, _cfg) = spawn_sidecar_pairable(up.addr.port(), &[]).await;
    let sk = test_key(61);
    let nonce = crate::auth::rand_karga_nonce();
    crate::pairing::mint_session(sessions.file(), "phone", nonce.clone()).unwrap();
    sessions.refresh_from_file().unwrap();
    // Signed with the legacy domain: must not verify under karga-pair-v1.
    let mut msg = crate::auth::HS_CONTEXT.as_bytes().to_vec();
    msg.extend_from_slice(nonce.as_bytes());
    let legacy_sig = b64(&sk.sign(&msg).to_bytes());
    let r = http_post_json(side.addr, "/v1/pair", &karga_body(&sk, "phone", &nonce, &legacy_sig)).await;
    assert_eq!(r.status, 401, "{}", r.body);
    assert!(r.body.contains("signature mismatch"), "{}", r.body);
    let _ = side.shutdown.send(true);
}

#[tokio::test]
async fn karga_nonce_session_cannot_be_consumed_by_the_legacy_route() {
    let up = FakeUpstream::bind().await;
    let (side, sessions, _cfg) = spawn_sidecar_pairable(up.addr.port(), &[]).await;
    let sk = test_key(62);
    let nonce = crate::auth::rand_karga_nonce();
    crate::pairing::mint_session(sessions.file(), "phone", nonce.clone()).unwrap();
    sessions.refresh_from_file().unwrap();
    let mut msg = crate::auth::KARGA_PAIR_CONTEXT.as_bytes().to_vec();
    msg.extend_from_slice(nonce.as_bytes());
    let karga_sig = b64(&sk.sign(&msg).to_bytes());
    let legacy_body = serde_json::json!({
        "name": "phone",
        "pubkey_b64": pubkey_b64(&sk),
        "nonce_b64": nonce,
        "sig_b64": karga_sig,
    })
    .to_string();
    // the legacy /pair route is removed (KARGA-CUT2): the Karga body must not be accepted there
    let r = http_post_json(side.addr, "/pair", &legacy_body).await;
    assert_eq!(r.status, 404, "legacy /pair must not exist: {}", r.body);
    let _ = side.shutdown.send(true);
}
