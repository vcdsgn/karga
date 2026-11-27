//! Device authentication.
//!
//! Handshake: the client proves possession of a paired ed25519 private key by
//! signing a server-issued challenge during the WebSocket upgrade.
//!
//!   1. client opens GET /challenge  → {"nonce": "<b64 32 bytes>"}
//!   2. client connects to /ws with headers:
//!        X-Karga-Device:  <b64 pubkey>
//!        X-Karga-Nonce:   <the nonce>
//!        X-Karga-Sig:     <b64 signature over "karga-hs1" || nonce>
//!   3. sidecar verifies the sig against the allowlist; nonce is single-use
//!      and expires after 60 s. The nonce is burned only after the signature
//!      checks out, so a failed attempt never orphans a live nonce (AUDIT F4).
//!
//! Deliberately simple: no accounts, no database, revocation = removing a
//! line from config. The tailnet already authenticates the network layer;
//! this is defense in depth, not the only lock on the door.

use base64::Engine;
use ed25519_dalek::{Signature, Verifier, VerifyingKey};
use std::collections::HashMap;
use std::sync::Mutex;
use std::time::{Duration, Instant};

pub const HS_CONTEXT: &str = "karga-hs1";
/// Karga pairing contract v1 signature domain (docs/contracts/karga-pairing.md §2, §4).
pub const KARGA_PAIR_CONTEXT: &str = "karga-pair-v1";
/// Karga pairing nonces: 32 random bytes, base64url, unpadded -> exactly 43 characters.
pub const KARGA_NONCE_CHARS: usize = 43;
pub const NONCE_TTL: Duration = Duration::from_secs(60);
/// Hard cap on live (unexpired) nonces — memory bound for the unauthenticated
/// /challenge endpoint (AUDIT F4). ~100 bytes/entry → worst case well under
/// half a megabyte.
pub const NONCE_CAP: usize = 4096;

// Exact base64 lengths (with padding): 32-byte key/nonce → 44 chars,
// 64-byte signature → 88. Cheap pre-checks before any decoding (AUDIT F5).
pub const DEVICE_B64_LEN: usize = 44;
pub const NONCE_B64_LEN: usize = 44;
pub const SIG_B64_LEN: usize = 88;

#[derive(Default)]
pub struct Challenges {
    inner: Mutex<HashMap<String, Instant>>,
}

impl Challenges {
    /// Issue a fresh nonce, or `None` if the store is at `NONCE_CAP` live
    /// entries even after pruning expired ones (caller answers 429).
    pub fn issue(&self) -> Option<String> {
        let nonce = rand_nonce();
        let mut g = self.inner.lock().expect("challenge store lock");
        // opportunistic cleanup
        g.retain(|_, issued| issued.elapsed() < NONCE_TTL);
        if g.len() >= NONCE_CAP {
            return None;
        }
        g.insert(nonce.clone(), Instant::now());
        Some(nonce)
    }

    /// Consume a nonce: true iff it exists and has not expired.
    pub fn take(&self, nonce: &str) -> bool {
        let mut g = self.inner.lock().expect("challenge store lock");
        match g.remove(nonce) {
            Some(issued) => issued.elapsed() < NONCE_TTL,
            None => false,
        }
    }
}

pub fn rand_nonce() -> String {
    // 32 bytes straight from the OS via getrandom (no extra dependency tree).
    let mut buf = [0u8; 32];
    getrandom::getrandom(&mut buf).expect("OS entropy");
    base64::engine::general_purpose::STANDARD.encode(buf)
}

/// Verify the client handshake headers. Ok(()) = admitted.
pub fn verify(
    devices: &[VerifyingKey],
    challenges: &Challenges,
    device_b64: &str,
    nonce_b64: &str,
    sig_b64: &str,
) -> Result<(), &'static str> {
    use base64::engine::general_purpose::STANDARD as B64;

    let device_s = device_b64.trim();
    let nonce_s = nonce_b64.trim();
    let sig_s = sig_b64.trim();

    // Cheap exact-length pre-checks before any base64 decoding (AUDIT F5).
    if device_s.len() != DEVICE_B64_LEN {
        return Err("device key wrong length");
    }
    if nonce_s.len() != NONCE_B64_LEN {
        return Err("nonce wrong length");
    }
    if sig_s.len() != SIG_B64_LEN {
        return Err("signature wrong length");
    }

    let device_bytes = B64.decode(device_s).map_err(|_| "device key not base64")?;
    let device: VerifyingKey = VerifyingKey::from_bytes(
        &device_bytes
            .try_into()
            .map_err(|_| "device key wrong length")?,
    )
    .map_err(|_| "invalid device key")?;

    if !devices.iter().any(|k| k.as_bytes() == device.as_bytes()) {
        return Err("device not paired");
    }

    check_sig(&device, nonce_s, sig_s)?;

    // Signature proven — burn the nonce now. A failed signature above never
    // consumed it (AUDIT F4).
    if !challenges.take(nonce_s) {
        return Err("nonce unknown, reused or expired");
    }
    Ok(())
}

/// Decode + check an ed25519 signature over `HS_CONTEXT || nonce` — the
/// cryptographic core shared by the handshake and the pairing CLI.
fn check_sig(device: &VerifyingKey, nonce_s: &str, sig_s: &str) -> Result<(), &'static str> {
    check_sig_domain(device, HS_CONTEXT, nonce_s, sig_s)
}

/// Same signature rule with an explicit domain separator. Used by the handshake
/// (`karga-hs1`) and the Karga pairing contract (`karga-pair-v1`); the two domains
/// never verify each other's signatures.
fn check_sig_domain(
    device: &VerifyingKey,
    domain: &str,
    nonce_s: &str,
    sig_s: &str,
) -> Result<(), &'static str> {
    use base64::engine::general_purpose::STANDARD as B64;

    let sig_bytes = B64.decode(sig_s).map_err(|_| "signature not base64")?;
    let sig: Signature = Signature::from_slice(&sig_bytes).map_err(|_| "bad signature length")?;

    let mut msg = Vec::with_capacity(domain.len() + nonce_s.len());
    msg.extend_from_slice(domain.as_bytes());
    msg.extend_from_slice(nonce_s.as_bytes());

    device.verify(&msg, &sig).map_err(|_| "signature mismatch")
}

/// Karga v1 proof of possession: `karga-pair-v1 || nonce_b64` (exact text, 43 chars).
pub fn verify_karga_possession(
    vk: &VerifyingKey,
    nonce_b64url: &str,
    sig_b64: &str,
) -> Result<(), &'static str> {
    if nonce_b64url.len() != KARGA_NONCE_CHARS {
        return Err("nonce wrong length");
    }
    if !nonce_b64url
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        return Err("nonce not base64url");
    }
    if sig_b64.trim().len() != SIG_B64_LEN {
        return Err("signature wrong length");
    }
    check_sig_domain(vk, KARGA_PAIR_CONTEXT, nonce_b64url, sig_b64.trim())
}

/// Karga v1 nonce: 32 OS-random bytes, base64url without padding (43 characters).
pub fn rand_karga_nonce() -> String {
    let mut buf = [0u8; 32];
    getrandom::getrandom(&mut buf).expect("OS entropy");
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(buf)
}

/// Pairing-time proof of possession (AUDIT F11): same signature rule as the
/// handshake, minus the allowlist and nonce store — the CLI checks that the
/// device CAN sign before its key is ever admitted.
pub fn verify_possession(
    vk: &VerifyingKey,
    nonce_b64: &str,
    sig_b64: &str,
) -> Result<(), &'static str> {
    let nonce_s = nonce_b64.trim();
    let sig_s = sig_b64.trim();
    if nonce_s.len() != NONCE_B64_LEN {
        return Err("nonce wrong length");
    }
    if sig_s.len() != SIG_B64_LEN {
        return Err("signature wrong length");
    }
    check_sig(vk, nonce_s, sig_s)
}

#[cfg(test)]
mod tests {
    use super::*;
    use ed25519_dalek::{Signer, SigningKey};

    fn handshake(
        sk: &SigningKey,
        ch: &Challenges,
        devices: &[VerifyingKey],
    ) -> Result<(), &'static str> {
        let nonce = ch.issue().expect("nonce available");
        let mut msg = Vec::new();
        msg.extend_from_slice(HS_CONTEXT.as_bytes());
        msg.extend_from_slice(nonce.as_bytes());
        let sig = sk.sign(&msg);
        let b64 = base64::engine::general_purpose::STANDARD;
        verify(
            devices,
            ch,
            &b64.encode(sk.verifying_key().as_bytes()),
            &nonce,
            &b64.encode(sig.to_bytes()),
        )
    }

    #[test]
    fn happy_path() {
        let sk = SigningKey::from_bytes(&[1u8; 32]);
        let devices = vec![sk.verifying_key()];
        let ch = Challenges::default();
        assert!(handshake(&sk, &ch, &devices).is_ok());
    }

    #[test]
    fn unpaired_device_rejected() {
        let sk = SigningKey::from_bytes(&[1u8; 32]);
        let other = SigningKey::from_bytes(&[2u8; 32]);
        let ch = Challenges::default();
        assert_eq!(
            handshake(&sk, &ch, &[other.verifying_key()]).unwrap_err(),
            "device not paired"
        );
    }

    #[test]
    fn nonce_single_use() {
        let sk = SigningKey::from_bytes(&[1u8; 32]);
        let devices = vec![sk.verifying_key()];
        let ch = Challenges::default();
        let b64 = base64::engine::general_purpose::STANDARD;

        // manual flow: one nonce, two verify attempts
        let nonce = ch.issue().expect("nonce available");
        let mut msg = Vec::new();
        msg.extend_from_slice(HS_CONTEXT.as_bytes());
        msg.extend_from_slice(nonce.as_bytes());
        let sig = b64.encode(sk.sign(&msg).to_bytes());
        let dev = b64.encode(sk.verifying_key().as_bytes());

        assert!(verify(devices.as_slice(), &ch, &dev, &nonce, &sig).is_ok());
        assert!(verify(devices.as_slice(), &ch, &dev, &nonce, &sig).is_err()); // consumed
    }

    #[test]
    fn foreign_signature_rejected() {
        let sk = SigningKey::from_bytes(&[1u8; 32]);
        let devices = vec![sk.verifying_key()];
        let ch = Challenges::default();
        let nonce = ch.issue().expect("nonce available");
        let imposter = SigningKey::from_bytes(&[9u8; 32]);
        let mut msg = Vec::new();
        msg.extend_from_slice(HS_CONTEXT.as_bytes());
        msg.extend_from_slice(nonce.as_bytes());
        let sig = imposter.sign(&msg);
        let b64 = base64::engine::general_purpose::STANDARD;
        assert!(verify(
            devices.as_slice(),
            &ch,
            &b64.encode(sk.verifying_key().as_bytes()),
            &nonce,
            &b64.encode(sig.to_bytes())
        )
        .is_err());
    }

    #[test]
    fn failed_signature_does_not_burn_nonce() {
        // AUDIT F4: nonce is consumed only after the signature verifies.
        let sk = SigningKey::from_bytes(&[1u8; 32]);
        let devices = vec![sk.verifying_key()];
        let ch = Challenges::default();
        let b64 = base64::engine::general_purpose::STANDARD;
        let nonce = ch.issue().expect("nonce available");
        let dev = b64.encode(sk.verifying_key().as_bytes());

        let mut msg = Vec::new();
        msg.extend_from_slice(HS_CONTEXT.as_bytes());
        msg.extend_from_slice(nonce.as_bytes());
        let bad = b64.encode(SigningKey::from_bytes(&[9u8; 32]).sign(&msg).to_bytes());
        let good = b64.encode(sk.sign(&msg).to_bytes());

        // Failed attempt …
        assert_eq!(
            verify(devices.as_slice(), &ch, &dev, &nonce, &bad).unwrap_err(),
            "signature mismatch"
        );
        // … must not have consumed the nonce.
        assert!(verify(devices.as_slice(), &ch, &dev, &nonce, &good).is_ok());
    }

    #[test]
    fn header_length_prechecks() {
        // AUDIT F5: exact-length rejection before any base64 decoding.
        let sk = SigningKey::from_bytes(&[1u8; 32]);
        let devices = vec![sk.verifying_key()];
        let ch = Challenges::default();
        let b64 = base64::engine::general_purpose::STANDARD;
        let nonce = ch.issue().expect("nonce available");
        let dev = b64.encode(sk.verifying_key().as_bytes());
        let good_sig = {
            let mut msg = Vec::new();
            msg.extend_from_slice(HS_CONTEXT.as_bytes());
            msg.extend_from_slice(nonce.as_bytes());
            b64.encode(sk.sign(&msg).to_bytes())
        };

        assert_eq!(
            verify(devices.as_slice(), &ch, &"too-short", &nonce, &good_sig).unwrap_err(),
            "device key wrong length"
        );
        assert_eq!(
            verify(devices.as_slice(), &ch, &dev, &"too-short", &good_sig).unwrap_err(),
            "nonce wrong length"
        );
        assert_eq!(
            verify(devices.as_slice(), &ch, &dev, &nonce, &"too-short").unwrap_err(),
            "signature wrong length"
        );
        // Oversized values are rejected the same way.
        let long = "x".repeat(200);
        assert_eq!(
            verify(devices.as_slice(), &ch, &long, &nonce, &good_sig).unwrap_err(),
            "device key wrong length"
        );
    }

    #[test]
    fn nonce_store_cap() {
        // AUDIT F4: bounded growth — at capacity, issue() refuses (→ 429)
        // until entries expire.
        let ch = Challenges::default();
        {
            let mut g = ch.inner.lock().expect("lock in test");
            for i in 0..NONCE_CAP {
                g.insert(format!("{i:044}"), Instant::now());
            }
        }
        assert!(ch.issue().is_none(), "cap reached");

        // Expired entries are pruned on issue, making room again.
        {
            let mut g = ch.inner.lock().expect("lock in test");
            let stale = Instant::now()
                .checked_sub(NONCE_TTL + Duration::from_secs(1))
                .expect("clock skew beyond TTL");
            if let Some(k) = g.keys().next().cloned() {
                g.insert(k, stale);
            }
        }
        assert!(ch.issue().is_some(), "room after pruning");
    }

    #[test]
    fn verify_possession_accepts_real_signer() {
        use base64::engine::general_purpose::STANDARD as B64;
        let sk = SigningKey::from_bytes(&[5u8; 32]);
        let nonce = rand_nonce();
        let mut msg = Vec::new();
        msg.extend_from_slice(HS_CONTEXT.as_bytes());
        msg.extend_from_slice(nonce.as_bytes());
        let sig = B64.encode(sk.sign(&msg).to_bytes());

        assert!(verify_possession(&sk.verifying_key(), &nonce, &sig).is_ok());
        // Wrong key fails.
        let other = SigningKey::from_bytes(&[6u8; 32]);
        assert!(verify_possession(&other.verifying_key(), &nonce, &sig).is_err());
        // Length pre-checks (F5) apply here too.
        assert_eq!(
            verify_possession(&sk.verifying_key(), "short", &sig).unwrap_err(),
            "nonce wrong length"
        );
    }
}

/// The sidecar's handshake rule agrees with the Karga chat fixture (docs/contracts/karga-chat.md, section 2):
/// the valid case is accepted, and every rejection case is refused by the same check.
#[cfg(test)]
mod karga_fixture_tests {
    use super::*;
    use base64::engine::general_purpose::STANDARD as B64;

    #[test]
    fn handshake_agrees_with_the_karga_chat_fixture() {
        let fixture: serde_json::Value =
            serde_json::from_str(include_str!("../../testdata/contracts/karga-chat/chat-v1.json")).expect("fixture parses");
        let cases = fixture["handshake"]["cases"].as_array().expect("cases");
        assert!(!cases.is_empty());
        for case in cases {
            let name = case["name"].as_str().expect("name");
            let expect_accept = case["expect"] == "accept";
            let h = &case["headers"];
            let accepted = match (
                h.get("X-Karga-Device").and_then(|v| v.as_str()),
                h.get("X-Karga-Nonce").and_then(|v| v.as_str()),
                h.get("X-Karga-Sig").and_then(|v| v.as_str()),
            ) {
                (Some(device), Some(nonce), Some(sig)) => match B64.decode(device) {
                    Ok(bytes) if bytes.len() == 32 => {
                        let mut raw = [0u8; 32];
                        raw.copy_from_slice(&bytes);
                        match VerifyingKey::from_bytes(&raw) {
                            Ok(key) => check_sig(&key, nonce, sig).is_ok(),
                            Err(_) => false,
                        }
                    }
                    _ => false,
                },
                _ => false,
            };
            assert_eq!(accepted, expect_accept, "fixture case: {name}");
        }
    }
}
