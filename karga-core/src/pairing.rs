//! QR pairing sessions (B11): one scan + zero typing.
//!
//! Flow: `karga-core pair-qr <name>` (run on the box, same user as the
//! daemon) mints a one-shot nonce and writes a 0600 session file next to the
//! config. The daemon polls that file (~500 ms) and holds the session in
//! memory; only while a session is live does `POST /pair` accept joins. The
//! phone scans `karga-pair://<host>:<port>/<name>/<nonce>?v=1`, signs
//! `"karga-hs1" || nonce` with its private key, and POSTs
//! `{name, pubkey_b64, nonce_b64, sig_b64}`. The sidecar verifies possession
//! against the OFFERED pubkey first, then consumes the session (single use,
//! TTL 5 min), admits the device, and writes the outcome back into the
//! session file so the waiting CLI can report it.
//!
//! Trust model: identical to the interactive `pair` CLI — whoever can write
//! the session file (the local user) authorizes pairing; the phone proves
//! key possession before it is trusted. No daemon-restart, no extra port.

use crate::auth::{DEVICE_B64_LEN, NONCE_B64_LEN, SIG_B64_LEN};
use anyhow::{bail, Context, Result};
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

pub const SESSION_TTL: Duration = Duration::from_secs(5 * 60);

/// On-disk session (CLI → daemon) and result (daemon → CLI). One shape so
/// the file can transition in place; `status` is None while pending.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct PairingFile {
    pub v: u32,
    pub name: String,
    pub nonce: String,
    /// Unix seconds; the session is refused after this.
    pub expires_at_unix: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub status: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub fingerprint: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

/// Session file lives next to the config: `<stem>.pairing.json`.
pub fn session_file_for(config_file: &Path) -> PathBuf {
    let mut s = config_file.as_os_str().to_os_string();
    s.push(".pairing.json");
    PathBuf::from(s)
}

/// In-memory slot the daemon serves `POST /pair` against.
#[derive(Debug, Clone)]
pub struct PairingSessions {
    inner: Arc<Mutex<Option<PairingFile>>>,
    file: PathBuf,
}

#[derive(Debug, PartialEq, Eq)]
pub enum TakeError {
    /// No live session (never opened, already used, or wrong nonce).
    NotFound,
    /// Session existed but its TTL elapsed.
    Expired,
}

impl PairingSessions {
    pub fn new(file: PathBuf) -> Self {
        Self {
            inner: Arc::new(Mutex::new(None)),
            file,
        }
    }

    pub fn file(&self) -> &Path {
        &self.file
    }

    /// Replace the live session from the file (called by the poller on
    /// mtime/len change; also the test entry point). A malformed or expired
    /// file is refused with an error, leaving the previous session alone.
    pub fn refresh_from_file(&self) -> Result<bool> {
        let raw = std::fs::read_to_string(&self.file)
            .with_context(|| format!("reading {}", self.file.display()))?;
        let parsed: PairingFile = serde_json::from_str(&raw)
            .with_context(|| format!("parsing {}", self.file.display()))?;
        if parsed.v != 1 {
            bail!("unsupported pairing-file version {}", parsed.v);
        }
        if parsed.status.is_some() {
            // A result write-back: informational only, never a live session.
            return Ok(false);
        }
        // The nonce length selects the contract: 44 = legacy `karga-hs1` pairing,
        // 43 = Karga v1 (base64url). A session can only be consumed by its own contract.
        if parsed.nonce.len() != NONCE_B64_LEN && parsed.nonce.len() != crate::auth::KARGA_NONCE_CHARS {
            bail!("pairing nonce wrong length");
        }
        if unix_now() >= parsed.expires_at_unix {
            bail!("pairing session already expired");
        }
        *self.inner.lock().expect("pairing lock") = Some(parsed);
        Ok(true)
    }

    /// Clear the slot when the file disappears (CLI timeout cleanup).
    pub fn clear_if_file_gone(&self) {
        if !self.file.exists() {
            *self.inner.lock().expect("pairing lock") = None;
        }
    }

    /// Consume the session for `nonce` (single use). Proof of possession is
    /// verified by the CALLER before this — but a wrong/expired nonce is
    /// refused here without consuming a valid one.
    pub fn take(&self, nonce: &str) -> std::result::Result<PairingFile, TakeError> {
        let mut g = self.inner.lock().expect("pairing lock");
        let matches = g.as_ref().map(|s| s.nonce == nonce).unwrap_or(false);
        if !matches {
            return Err(TakeError::NotFound);
        }
        let session = g.take().expect("checked above");
        if unix_now() >= session.expires_at_unix {
            return Err(TakeError::Expired);
        }
        Ok(session)
    }

    /// Daemon → CLI outcome write-back (best effort; correlated by nonce).
    pub fn write_result(
        &self,
        nonce: &str,
        status: &str,
        fingerprint: Option<&str>,
        error: Option<&str>,
    ) {
        let doc = PairingFile {
            v: 1,
            name: String::new(),
            nonce: nonce.to_string(),
            expires_at_unix: 0,
            status: Some(status.to_string()),
            fingerprint: fingerprint.map(str::to_string),
            error: error.map(str::to_string),
        };
        let _ = crate::config::atomic_write(
            &self.file,
            serde_json::to_string_pretty(&doc).unwrap_or_default(),
        );
    }
}

pub fn unix_now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// CLI-side helper: mint and persist a fresh session for `name`.
pub fn mint_session(file: &Path, name: &str, nonce: String) -> Result<PairingFile> {
    let doc = PairingFile {
        v: 1,
        name: name.to_string(),
        nonce,
        expires_at_unix: unix_now() + SESSION_TTL.as_secs(),
        status: None,
        fingerprint: None,
        error: None,
    };
    crate::config::atomic_write(file, serde_json::to_string_pretty(&doc)?)?;
    Ok(doc)
}

/// Karga v1 join validation (docs/contracts/karga-pairing.md §4 step 3). Checks shape
/// only; signature and session checks happen after this.
pub fn validate_karga_join(name: &str, pubkey_b64: &str, nonce_b64: &str, sig_b64: &str) -> Result<()> {
    if !crate::cli::valid_name(name) {
        bail!("invalid name {name:?}: use 1-64 chars of [A-Za-z0-9._-]");
    }
    if pubkey_b64.trim().len() != DEVICE_B64_LEN {
        bail!("pubkey wrong length");
    }
    if nonce_b64.len() != crate::auth::KARGA_NONCE_CHARS {
        bail!("nonce wrong length");
    }
    if !nonce_b64
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        bail!("nonce not base64url");
    }
    if sig_b64.trim().len() != SIG_B64_LEN {
        bail!("signature wrong length");
    }
    Ok(())
}

/// CLI-side helper: read the outcome write-back for `our_nonce`, if any.
pub fn read_result(
    file: &Path,
    our_nonce: &str,
) -> Option<(String, Option<String>, Option<String>)> {
    let raw = std::fs::read_to_string(file).ok()?;
    let doc: PairingFile = serde_json::from_str(&raw).ok()?;
    if doc.nonce != our_nonce {
        return None;
    }
    doc.status.map(|s| (s, doc.fingerprint, doc.error))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(tag: &str) -> PathBuf {
        let p = std::env::temp_dir().join(format!("karga-b11-{}-{tag}.json", std::process::id()));
        let _ = std::fs::remove_file(&p);
        p
    }

    #[test]
    fn session_roundtrip_and_expiry() {
        let file = tmp("roundtrip");
        let minted = mint_session(&file, "phone", "N".repeat(NONCE_B64_LEN)).unwrap();
        assert_eq!(minted.name, "phone");
        assert!(minted.status.is_none());

        let sessions = PairingSessions::new(file.clone());
        assert!(sessions.refresh_from_file().unwrap());
        let taken = sessions.take(&"N".repeat(NONCE_B64_LEN)).unwrap();
        assert_eq!(taken.name, "phone");
        // Single use.
        assert_eq!(
            sessions.take(&"N".repeat(NONCE_B64_LEN)),
            Err(TakeError::NotFound)
        );
        std::fs::remove_file(&file).ok();
    }

    #[test]
    fn wrong_nonce_does_not_consume() {
        let file = tmp("wrongnonce");
        mint_session(&file, "phone", "A".repeat(NONCE_B64_LEN)).unwrap();
        let sessions = PairingSessions::new(file.clone());
        sessions.refresh_from_file().unwrap();
        assert_eq!(
            sessions.take(&"B".repeat(NONCE_B64_LEN)),
            Err(TakeError::NotFound)
        );
        // The right nonce still works afterwards.
        assert!(sessions.take(&"A".repeat(NONCE_B64_LEN)).is_ok());
        std::fs::remove_file(&file).ok();
    }

    #[test]
    fn expired_session_refused() {
        let file = tmp("expired");
        // Hand-write an already-expired session.
        let doc = PairingFile {
            v: 1,
            name: "phone".into(),
            nonce: "C".repeat(NONCE_B64_LEN),
            expires_at_unix: unix_now().saturating_sub(1),
            status: None,
            fingerprint: None,
            error: None,
        };
        crate::config::atomic_write(&file, serde_json::to_string_pretty(&doc).unwrap()).unwrap();

        let sessions = PairingSessions::new(file.clone());
        assert!(
            sessions.refresh_from_file().is_err(),
            "refresh refuses expired"
        );

        // Even a slot that somehow holds an expired session is refused.
        *sessions.inner.lock().unwrap() = Some(doc);
        assert_eq!(
            sessions.take(&"C".repeat(NONCE_B64_LEN)),
            Err(TakeError::Expired)
        );
        std::fs::remove_file(&file).ok();
    }

    #[test]
    fn result_writeback_roundtrip() {
        let file = tmp("result");
        let nonce = "D".repeat(NONCE_B64_LEN);
        mint_session(&file, "phone", nonce.clone()).unwrap();
        let sessions = PairingSessions::new(file.clone());
        sessions.write_result(&nonce, "ok", Some("abcd1234"), None);

        let (status, fp, err) = read_result(&file, &nonce).unwrap();
        assert_eq!(
            (status.as_str(), fp.as_deref(), err),
            ("ok", Some("abcd1234"), None)
        );
        // Correlation: a different nonce ignores the write-back.
        assert!(read_result(&file, &"E".repeat(NONCE_B64_LEN)).is_none());
        // A result file never becomes a live session.
        assert!(!sessions.refresh_from_file().unwrap());
        std::fs::remove_file(&file).ok();
    }

}
