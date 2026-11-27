//! F27.02 / F27.03: a paired phone lists the phones on its server and unpairs itself.
//! Signed like every device route; a phone can never remove another phone.

use crate::common::*;
use std::net::SocketAddr;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

async fn signed(addr: SocketAddr, sk: &ed25519_dalek::SigningKey, method: &str, path: &str) -> (u16, String) {
    let nonce = fetch_nonce(addr).await;
    let mut s = TcpStream::connect(addr).await.unwrap();
    let req = format!(
        "{method} {path} HTTP/1.1\r\nHost: qa\r\nx-karga-device: {}\r\nx-karga-nonce: {nonce}\r\nx-karga-sig: {}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
        pubkey_b64(sk),
        sign_nonce(sk, &nonce)
    );
    s.write_all(req.as_bytes()).await.unwrap();
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).await.unwrap();
    let raw = String::from_utf8_lossy(&buf).to_string();
    let status = raw.split_whitespace().nth(1).unwrap().parse().unwrap();
    (status, raw.split_once("\r\n\r\n").map(|(_, b)| b.to_string()).unwrap_or_default())
}

#[tokio::test]
async fn a_phone_sees_the_paired_phones_and_unpairs_only_itself() {
    let (fold, s9, stranger) = (test_key(1), test_key(2), test_key(3));
    let (sidecar, _sessions, cfg_path) = spawn_sidecar_pairable(1, &[&fold, &s9]).await;
    crate::config::write_devices(
        &cfg_path,
        &[
            crate::config::DeviceEntry::Named { name: "tablet".into(), key: pubkey_b64(&fold) },
            crate::config::DeviceEntry::Named { name: "s9-qa".into(), key: pubkey_b64(&s9) },
        ],
    )
    .unwrap();
    let addr = sidecar.addr;

    assert_eq!(signed(addr, &stranger, "GET", "/v1/devices").await.0, 401);

    let (st, body) = signed(addr, &s9, "GET", "/v1/devices").await;
    assert_eq!(st, 200, "{body}");
    let v: serde_json::Value = serde_json::from_str(&body).unwrap();
    let names: Vec<(&str, bool)> = v["devices"]
        .as_array()
        .unwrap()
        .iter()
        .map(|d| (d["name"].as_str().unwrap(), d["this_phone"].as_bool().unwrap()))
        .collect();
    assert_eq!(names, vec![("s9-qa", true), ("tablet", false)]);
    assert!(!body.contains(&pubkey_b64(&s9)), "public keys are not served");

    assert_eq!(signed(addr, &s9, "DELETE", "/v1/devices/self").await.0, 204);
    let left = crate::config::load_raw_entries(&cfg_path).unwrap();
    assert_eq!(left.iter().map(|e| e.name().unwrap()).collect::<Vec<_>>(), vec!["tablet"]);
    // revoked at once, not at the next poll
    assert_eq!(signed(addr, &s9, "GET", "/v1/devices").await.0, 401);
    assert_eq!(signed(addr, &fold, "GET", "/v1/devices").await.0, 200);
}
