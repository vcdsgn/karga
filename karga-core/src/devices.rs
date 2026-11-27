//! Paired phones as the phone sees them (Figma F27.01–F27.03): who else is paired with this server,
//! when each phone was paired and last connected, and "Unpair this phone", which revokes the asking
//! phone's own key.
//!
//! The dates are Karga's own bookkeeping, kept beside the config file in `device-activity.json`
//! (mode 0600, the `push-state.json` pattern): timestamps only, keyed by device fingerprint. Last
//! seen is written at most every [`SEEN_EVERY_SECS`], so a busy phone does not rewrite the file on
//! every connect. The device list itself stays in `karga.toml`.
use crate::proxy::AppState;
use axum::{
    extract::{ConnectInfo, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Json, Response},
};
use serde::{Deserialize, Serialize};
use std::{
    collections::HashMap,
    io::Write,
    net::SocketAddr,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
};

/// How stale a stored last-seen may get before a connect rewrites it.
pub const SEEN_EVERY_SECS: u64 = 600;

#[derive(Clone, Copy, Debug, Default, Deserialize, Serialize, PartialEq, Eq)]
pub struct Activity {
    /// Unix seconds. Absent for phones paired before Karga kept dates.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub paired_at: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_seen: Option<u64>,
}

#[derive(Default, Deserialize, Serialize)]
struct Ledger {
    #[serde(default)]
    devices: HashMap<String, Activity>,
}

pub struct DeviceActivity {
    path: PathBuf,
    ledger: Mutex<Ledger>,
}

impl DeviceActivity {
    pub fn load(config_dir: &Path) -> Self {
        let path = config_dir.join("device-activity.json");
        let ledger = std::fs::read(&path)
            .ok()
            .and_then(|b| serde_json::from_slice::<Ledger>(&b).ok())
            .unwrap_or_default();
        Self { path, ledger: Mutex::new(ledger) }
    }

    pub fn get(&self, fp: &str) -> Activity {
        self.lock().devices.get(fp).copied().unwrap_or_default()
    }

    /// A phone joined: it is paired and seen now.
    pub fn paired(&self, fp: &str, now: u64) {
        let mut ledger = self.lock();
        ledger.devices.insert(fp.to_owned(), Activity { paired_at: Some(now), last_seen: Some(now) });
        self.save(&ledger);
    }

    /// A phone connected. Persists only when the stored time is older than [`SEEN_EVERY_SECS`].
    pub fn seen(&self, fp: &str, now: u64) {
        let mut ledger = self.lock();
        let entry = ledger.devices.entry(fp.to_owned()).or_default();
        if entry.last_seen.is_some_and(|t| now.saturating_sub(t) < SEEN_EVERY_SECS) {
            return;
        }
        entry.last_seen = Some(now);
        self.save(&ledger);
    }

    pub fn forget(&self, fp: &str) {
        let mut ledger = self.lock();
        if ledger.devices.remove(fp).is_some() {
            self.save(&ledger);
        }
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, Ledger> {
        self.ledger.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// Atomic, mode 0600. A failure is logged and never fatal: the dates are a convenience.
    fn save(&self, ledger: &Ledger) {
        let write = || -> std::io::Result<()> {
            use std::os::unix::fs::OpenOptionsExt;
            let tmp = self.path.with_extension("json.tmp");
            let mut f = std::fs::OpenOptions::new().write(true).create(true).truncate(true).mode(0o600).open(&tmp)?;
            f.write_all(&serde_json::to_vec(ledger).unwrap_or_default())?;
            f.sync_all()?;
            std::fs::rename(&tmp, &self.path)
        };
        if let Err(e) = write() {
            tracing::warn!("device activity not saved: {e}");
        }
    }
}

/// One row of `GET /v1/devices`. No keys: the fingerprint is the log-correlation id.
#[derive(Debug, Serialize, PartialEq, Eq)]
pub struct DeviceRow {
    pub name: String,
    pub fingerprint: String,
    pub this_phone: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub paired_at: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub last_seen: Option<u64>,
}

/// The rows for the asking phone: itself first, then the rest in config order.
pub fn rows(entries: &[crate::config::DeviceEntry], asking_fp: &str, activity: &DeviceActivity) -> Vec<DeviceRow> {
    let mut rows: Vec<DeviceRow> = entries
        .iter()
        .map(|e| {
            let fingerprint = crate::proxy::device_fingerprint(e.key());
            let seen = activity.get(&fingerprint);
            DeviceRow {
                name: e.name().unwrap_or("unnamed phone").to_owned(),
                this_phone: fingerprint == asking_fp,
                fingerprint,
                paired_at: seen.paired_at,
                last_seen: seen.last_seen,
            }
        })
        .collect();
    rows.sort_by_key(|r| !r.this_phone);
    rows
}

/// `GET /v1/devices` — the phones paired with this server (F27.02 "Devices on <server>").
pub async fn list(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Response {
    let fp = match crate::notifications::authenticate(&state, &addr, &headers, "/v1/devices") {
        Ok(fp) => fp,
        Err(code) => return code.into_response(),
    };
    match crate::config::load_raw_entries(&state.config_file) {
        Ok(entries) => {
            tracing::info!(path = "/v1/devices", "device list served");
            Json(serde_json::json!({ "devices": rows(&entries, &fp, &state.activity) })).into_response()
        }
        Err(e) => {
            tracing::error!("device list unreadable: {e:#}");
            StatusCode::INTERNAL_SERVER_ERROR.into_response()
        }
    }
}

/// Removes the entry whose key has this fingerprint. Returns the remaining entries, or None when it
/// is not there (already unpaired, or a legacy unnamed entry the operator must remove by hand).
pub fn without(entries: &[crate::config::DeviceEntry], fp: &str) -> Option<Vec<crate::config::DeviceEntry>> {
    let kept: Vec<_> = entries
        .iter()
        .filter(|e| crate::proxy::device_fingerprint(e.key()) != fp)
        .cloned()
        .collect();
    (kept.len() < entries.len()).then_some(kept)
}

/// `DELETE /v1/devices/self` — "Unpair this phone" (F27.03). Only the asking phone's own key is
/// revoked: its push registration and dates go with it, and the live allowlist drops it at once.
/// Other phones are never touched from a phone.
pub async fn unpair_self(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Response {
    let fp = match crate::notifications::authenticate(&state, &addr, &headers, "/v1/devices/self") {
        Ok(fp) => fp,
        Err(code) => return code.into_response(),
    };
    let entries = match crate::config::load_raw_entries(&state.config_file) {
        Ok(e) => e,
        Err(e) => {
            tracing::error!("device list unreadable: {e:#}");
            return StatusCode::INTERNAL_SERVER_ERROR.into_response();
        }
    };
    let Some(kept) = without(&entries, &fp) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    if let Err(e) = crate::config::write_devices(&state.config_file, &kept) {
        tracing::error!("unpair not saved: {e:#}");
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    }
    if let Ok(keys) = crate::config::load_raw_devices(&state.config_file) {
        state.devices.replace(keys);
    }
    state.push.state().unregister(&fp, None);
    state.activity.forget(&fp);
    tracing::info!(device = %fp, ip = %addr.ip(), "device unpaired itself");
    StatusCode::NO_CONTENT.into_response()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::DeviceEntry;

    fn tmp() -> PathBuf {
        let dir = std::env::temp_dir().join(format!("karga-activity-{}", crate::auth::rand_karga_nonce()));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn last_seen_is_written_at_most_every_ten_minutes_and_survives_a_reload() {
        let dir = tmp();
        let a = DeviceActivity::load(&dir);
        a.paired("fp1", 1_000);
        a.seen("fp1", 1_000 + SEEN_EVERY_SECS - 1);
        assert_eq!(a.get("fp1"), Activity { paired_at: Some(1_000), last_seen: Some(1_000) });
        a.seen("fp1", 1_000 + SEEN_EVERY_SECS);
        let b = DeviceActivity::load(&dir);
        assert_eq!(b.get("fp1"), Activity { paired_at: Some(1_000), last_seen: Some(1_000 + SEEN_EVERY_SECS) });
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(std::fs::metadata(dir.join("device-activity.json")).unwrap().permissions().mode() & 0o777, 0o600);
        b.forget("fp1");
        assert_eq!(DeviceActivity::load(&dir).get("fp1"), Activity::default());
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn the_asking_phone_comes_first_and_unpair_removes_only_it() {
        let key = |c: char| c.to_string().repeat(43) + "=";
        let entries = vec![
            DeviceEntry::Named { name: "fold".into(), key: key('A') },
            DeviceEntry::Named { name: "s9".into(), key: key('B') },
        ];
        let s9 = crate::proxy::device_fingerprint(&key('B'));
        let dir = tmp();
        let activity = DeviceActivity::load(&dir);
        activity.paired(&s9, 42);
        let r = rows(&entries, &s9, &activity);
        assert_eq!((r[0].name.as_str(), r[0].this_phone, r[0].paired_at), ("s9", true, Some(42)));
        assert_eq!((r[1].name.as_str(), r[1].this_phone, r[1].paired_at), ("fold", false, None));
        let kept = without(&entries, &s9).unwrap();
        assert_eq!(kept.len(), 1);
        assert_eq!(kept[0].name(), Some("fold"));
        assert!(without(&kept, &s9).is_none());
        std::fs::remove_dir_all(dir).unwrap();
    }
}
