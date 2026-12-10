//! Retained Branch fences (K37). Hermes replays a `session.mutate` receipt only on an EXACT retry:
//! the same `request_id` AND the fence values the first attempt used. Any other fence is
//! `admission_conflict`, even though the write already happened. The first attempt reads the fence
//! from the live parent and advances it, so a resend that re-read would never be exact.
//!
//! The bridge therefore remembers the fence each `request_id` was sent with, and hands it back on a
//! resend, so an ambiguous retry repeats the identical write (and gets the same child) instead of
//! being refused. Karga's own bookkeeping, never Hermes' state: a JSON file under the config dir,
//! written atomically with mode 0600 (the `push-state.json` pattern). Bounded, so it cannot grow
//! without limit; an entry is kept only long enough to cover a retry.
use serde::{Deserialize, Serialize};
use std::{collections::HashMap, fs, io::Write, path::{Path, PathBuf}};

/// Enough entries for every chat a paired phone could retry; the oldest are dropped past it.
const MAX_ENTRIES: usize = 256;

#[derive(Clone, Copy, Debug, Deserialize, Serialize, PartialEq, Eq)]
pub struct Fence {
    pub revision: u64,
    pub generation: u64,
}

/// `request_id -> fence`, as kept on disk.
#[derive(Default, Deserialize, Serialize)]
struct Ledger {
    #[serde(default)]
    fences: HashMap<String, Fence>,
}

pub struct RetainedFences {
    path: PathBuf,
    ledger: std::sync::Mutex<Ledger>,
}

impl RetainedFences {
    pub fn load(config_dir: &Path) -> Self {
        let ledger = fs::read(&config_dir.join("branch-retries.json"))
            .ok()
            .and_then(|b| serde_json::from_slice::<Ledger>(&b).ok())
            .unwrap_or_default();
        Self { path: config_dir.join("branch-retries.json"), ledger: std::sync::Mutex::new(ledger) }
    }

    /// The fence a previous attempt of this `request_id` used, if any.
    pub fn get(&self, request_id: &str) -> Option<Fence> {
        self.lock().fences.get(request_id).copied()
    }

    /// Record the fence a `request_id` was sent with. A failure to persist is not fatal: the next
    /// resend simply falls back to a fresh fence, which Hermes then refuses as non-exact rather than
    /// mis-applying — safe, just not idempotent.
    pub fn remember(&self, request_id: &str, fence: Fence) {
        let mut ledger = self.lock();
        if ledger.fences.len() >= MAX_ENTRIES && !ledger.fences.contains_key(request_id) {
            // HashMap has no order; drop an arbitrary one. Every entry is equally a retry aid.
            if let Some(key) = ledger.fences.keys().next().cloned() {
                ledger.fences.remove(&key);
            }
        }
        ledger.fences.insert(request_id.to_owned(), fence);
        let json = serde_json::to_vec(&*ledger).unwrap_or_default();
        let _ = write_atomic(&self.path, &json);
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, Ledger> {
        self.lock_inner().unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    fn lock_inner(&self) -> Result<std::sync::MutexGuard<'_, Ledger>, std::sync::PoisonError<std::sync::MutexGuard<'_, Ledger>>> {
        self.ledger.lock()
    }
}

/// Write `bytes` to `path` atomically (temp file in the same dir, fsync, rename) with mode 0600.
pub(crate) fn write_atomic(path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    let dir = path.parent().ok_or_else(|| std::io::Error::new(std::io::ErrorKind::InvalidInput, "no parent"))?;
    fs::create_dir_all(dir)?;
    let tmp = dir.join(format!(".{}.{}", path.file_name().unwrap_or_default().to_string_lossy(), std::process::id()));
    let mut file = fs::OpenOptions::new().write(true).create(true).truncate(true).mode_0600().open(&tmp)?;
    file.write_all(bytes)?;
    file.sync_all()?;
    drop(file);
    fs::rename(&tmp, path)
}

trait Mode0600 {
    fn mode_0600(&mut self) -> &mut fs::OpenOptions;
}

impl Mode0600 for fs::OpenOptions {
    #[cfg(unix)]
    fn mode_0600(&mut self) -> &mut fs::OpenOptions {
        use std::os::unix::fs::OpenOptionsExt;
        self.mode(0o600)
    }
    #[cfg(not(unix))]
    fn mode_0600(&mut self) -> &mut fs::OpenOptions {
        self
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("karga-branch-retries-{}-{}", name, std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn a_remembered_fence_is_returned_for_the_same_request_id_only() {
        let dir = tmp("same-id");
        let store = RetainedFences::load(&dir);
        assert!(store.get("branch-1").is_none(), "nothing retained yet");
        store.remember("branch-1", Fence { revision: 4, generation: 0 });
        assert_eq!(store.get("branch-1"), Some(Fence { revision: 4, generation: 0 }));
        assert!(store.get("branch-2").is_none(), "a different request_id has no fence");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn the_fence_survives_a_restart_of_the_bridge() {
        let dir = tmp("restart");
        RetainedFences::load(&dir).remember("branch-9", Fence { revision: 7, generation: 2 });
        // a fresh instance reads the same file: the retry can arrive after a bridge restart
        assert_eq!(RetainedFences::load(&dir).get("branch-9"), Some(Fence { revision: 7, generation: 2 }));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_missing_or_corrupt_file_is_an_empty_ledger_not_a_failure() {
        let dir = tmp("empty");
        assert!(RetainedFences::load(&dir).get("x").is_none(), "no file yet");
        fs::write(dir.join("branch-retries.json"), b"{not json").unwrap();
        assert!(RetainedFences::load(&dir).get("x").is_none(), "a corrupt file must not take the route down");
        let _ = fs::remove_dir_all(&dir);
    }

    #[cfg(unix)]
    #[test]
    fn the_file_is_private_to_the_user() {
        use std::os::unix::fs::PermissionsExt;
        let dir = tmp("mode");
        RetainedFences::load(&dir).remember("branch-1", Fence { revision: 1, generation: 0 });
        let mode = fs::metadata(dir.join("branch-retries.json")).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o600, "fences are Karga's own bookkeeping and are not world-readable");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn the_ledger_is_bounded() {
        let dir = tmp("bounded");
        let store = RetainedFences::load(&dir);
        for i in 0..(MAX_ENTRIES + 40) {
            store.remember(&format!("branch-{i}"), Fence { revision: i as u64, generation: 0 });
        }
        assert!(store.lock().fences.len() <= MAX_ENTRIES, "the ledger must not grow without limit");
        let _ = fs::remove_dir_all(&dir);
    }
}
