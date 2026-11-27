//! Real Hermes adapter for setup effects. Attach-only: discovery and one explicit creation.
use super::{Event, Scenario};
use crate::hermes::{self, Error, Gateway};
use std::{
    ffi::{OsStr, OsString},
    path::{Path, PathBuf},
    sync::mpsc::{channel, Receiver, Sender},
    thread,
};

pub struct Backend {
    home: PathBuf,
    path: OsString,
    tx: Sender<Event>,
}
/// Map an adapter error to the approved preflight screens plus a fixed safe detail line.
pub fn classify(error: Error, hermes_installed: bool) -> (Scenario, Option<String>) {
    let scenario = match error {
        Error::Unavailable if !hermes_installed => Scenario::HermesMissing,
        Error::Unavailable | Error::NotReady | Error::Timeout => Scenario::HermesStopped,
        Error::Protocol => Scenario::HermesOld,
        _ => Scenario::HermesAuth,
    };
    let detail = match error {
        Error::Unavailable | Error::NotReady => None,
        other => Some(other.to_string()),
    };
    (scenario, detail)
}
const REPAIR_FAILED: &str = "Some folders could not be changed. Run the commands below yourself.";

/// One check of Hermes. `note` is shown first when a repair just ran.
fn check_now(revision: u64, home: &Path, path: &OsStr, note: Option<&str>) -> Event {
    let installed = hermes::profile::executable(path).is_ok();
    let user = std::env::var_os("HOME").map(PathBuf::from);
    let result = block_on(async {
        let gateway = Gateway::discover(home).await?;
        gateway.profiles().await
    });
    match result {
        Ok(list) => Event::Checked {
            revision,
            outcome: Scenario::Ready,
            profiles: Some(list.into_iter().map(|p| (p.name, p.served)).collect()),
            detail: None,
        },
        Err(error) => {
            let loose = if matches!(error, Error::UnsafeControl) {
                hermes::loose_folders(home)
            } else {
                Vec::new()
            };
            if !loose.is_empty() {
                return Event::Checked {
                    revision,
                    outcome: Scenario::HermesFolders,
                    profiles: None,
                    detail: Some(folder_detail(user.as_deref(), &loose, note)),
                };
            }
            let (outcome, detail) = classify(error, installed);
            Event::Checked {
                revision,
                outcome,
                profiles: None,
                detail,
            }
        }
    }
}

/// One line per folder: where it is, and for a folder that belongs to someone else, the command to run.
fn folder_detail(user: Option<&Path>, loose: &[hermes::LooseFolder], note: Option<&str>) -> String {
    let mut lines: Vec<String> = note.map(str::to_string).into_iter().collect();
    for folder in loose {
        let shown = display_path(user, &folder.path);
        if folder.owned {
            lines.push(format!(
                "{shown} can be written by other users ({:o})",
                folder.mode
            ));
        } else {
            lines.push(format!(
                "{shown} belongs to another user. Ask them to run: chmod go-w {}",
                folder.path.display()
            ));
        }
    }
    lines.join("\n")
}

fn display_path(user: Option<&Path>, path: &Path) -> String {
    match user.and_then(|u| path.strip_prefix(u).ok()) {
        Some(rest) if rest.as_os_str().is_empty() => "~".into(),
        Some(rest) => format!("~/{}", rest.display()),
        None => path.display().to_string(),
    }
}

impl Backend {
    pub fn from_environment() -> hermes::Result<(Self, Receiver<Event>)> {
        let user = std::env::var_os("HOME")
            .map(PathBuf::from)
            .filter(|p| p.is_absolute())
            .ok_or(Error::UnsafeControl)?;
        let explicit = std::env::var_os("HERMES_HOME").map(PathBuf::from);
        let home = hermes::default_home(&user, explicit.as_deref())?;
        Ok(Self::new(
            home,
            std::env::var_os("PATH").unwrap_or_default(),
        ))
    }
    pub fn new(home: PathBuf, path: OsString) -> (Self, Receiver<Event>) {
        let (tx, rx) = channel();
        (Self { home, path, tx }, rx)
    }
    fn spawn<F>(&self, work: F)
    where
        F: FnOnce(PathBuf, OsString) -> Event + Send + 'static,
    {
        let (tx, home, path) = (self.tx.clone(), self.home.clone(), self.path.clone());
        thread::spawn(move || {
            let _ = tx.send(work(home, path));
        });
    }
    pub fn check(&self, revision: u64) {
        self.spawn(move |home, path| check_now(revision, &home, &path, None));
    }
    /// Removes write access for other users from the Hermes folders this user owns, then checks again.
    pub fn repair(&self, revision: u64) {
        self.spawn(move |home, path| {
            let note = hermes::repair_loose_folders(&home)
                .err()
                .map(|_| REPAIR_FAILED);
            check_now(revision, &home, &path, note)
        });
    }
    /// Reads this server's Tailscale state for the Network step.
    pub fn network(&self, revision: u64) {
        self.spawn(move |_, _| Event::NetworkChecked {
            revision,
            state: crate::tailnet::check(),
        });
    }
    /// Only called after the user confirmed the displayed profile request.
    /// Checks the Firebase key with Google. Sends no push. The field's text
    /// is moved onto the worker and dropped there.
    pub fn check_firebase_key(&self, revision: u64, input: zeroize::Zeroizing<String>) {
        self.spawn(move |home, _| Event::FirebaseKeyChecked {
            revision,
            result: check_firebase_key_now(&home, &input),
            fixture: false,
        });
    }
    /// "Check the current key": the key this server is committed with,
    /// checked with Google again. Sends no push. The key is moved onto the
    /// worker and dropped there.
    pub fn check_committed_key(&self, revision: u64, key: zeroize::Zeroizing<String>) {
        self.spawn(move |home, _| Event::FirebaseKeyChecked {
            revision,
            result: check_firebase_key_now(&home, &key),
            fixture: false,
        });
    }
    /// "Send a test notification": one wake-up signal to one paired phone,
    /// through the server's own pipeline and Firebase project.
    pub fn send_test(&self, revision: u64, fingerprint: String) {
        self.spawn(move |_, _| Event::TestSent {
            revision,
            outcome: send_test_from(&crate::config::config_path(), &fingerprint),
            fixture: false,
        });
    }
    pub fn create_profile(&self) {
        self.spawn(move |home, path| {
            let result = block_on(async {
                let executable = hermes::profile::executable(&path)?;
                let gateway = Gateway::discover(&home).await?;
                hermes::profile::create(&gateway, &executable, crate::identity::dedicated_profile()).await
            });
            Event::ProfileCreated(result.map_err(|e| e.to_string()))
        });
    }
}
/// One key check: the field's text in (the JSON or a path), the answer out.
/// Nothing is sent to a phone, and nothing is logged.
fn check_firebase_key_now(
    home: &Path,
    input: &str,
) -> std::result::Result<crate::notifications::KeyVerified, crate::notifications::Refusal> {
    use crate::notifications::{verify_key_json, GoogleEndpoints, KeyVerified, Refusal};
    let json = zeroize::Zeroizing::new(crate::notifications::key_json_from_input(
        input, Some(home),
    )?);
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .map_err(|_| Refusal::Unreachable)?;
    let verified = runtime
        .block_on(verify_key_json(&json, &GoogleEndpoints::production()))
        .map_err(|stopped| stopped.refusal)?;
    Ok(KeyVerified {
        project: verified.project_id,
        client: verified.client,
        json: json.to_string(),
    })
}
/// One test push to one phone, exactly as the server sends it (`fcm.rs`),
/// from the server's own config. A config or a pipeline that cannot be read
/// counts as not ready; nothing is sent then.
pub(crate) fn send_test_from(config: &Path, fingerprint: &str) -> crate::fcm::TestOutcome {
    use crate::fcm::{PushHub, TestOutcome};
    let not_ready = || TestOutcome::NotReady;
    let Ok(cfg) = crate::config::load_raw(config) else {
        return not_ready();
    };
    let metrics = std::sync::Arc::new(crate::metrics::Metrics::default());
    let Ok(hub) = PushHub::production(&cfg.push, metrics) else {
        return not_ready();
    };
    let Ok(runtime) = tokio::runtime::Builder::new_current_thread().enable_all().build() else {
        return not_ready();
    };
    runtime.block_on(hub.test_push(fingerprint))
}

fn block_on<T>(future: impl std::future::Future<Output = hermes::Result<T>>) -> hermes::Result<T> {
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .map_err(|_| Error::Transport)?
        .block_on(future)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn errors_map_to_approved_preflight_states_without_leaking_values() {
        assert_eq!(
            classify(Error::Unavailable, false).0,
            Scenario::HermesMissing
        );
        assert_eq!(
            classify(Error::Unavailable, true).0,
            Scenario::HermesStopped
        );
        assert_eq!(classify(Error::NotReady, true).0, Scenario::HermesStopped);
        assert_eq!(classify(Error::Protocol, true).0, Scenario::HermesOld);
        assert_eq!(classify(Error::Identity, true).0, Scenario::HermesAuth);
        assert_eq!(classify(Error::UnsafeControl, true).0, Scenario::HermesAuth);
        assert!(classify(Error::UnsafeControl, true)
            .1
            .unwrap()
            .contains("unsafe"));
    }
    #[test]
    fn folder_detail_names_each_folder_and_the_command_for_others() {
        let user = Path::new("/home/sam");
        assert_eq!(
            display_path(Some(user), Path::new("/home/sam/.hermes/profiles")),
            "~/.hermes/profiles"
        );
        assert_eq!(display_path(Some(user), Path::new("/home")), "/home");
        let loose = vec![
            hermes::LooseFolder {
                path: PathBuf::from("/home/sam/.hermes/profiles"),
                mode: 0o775,
                owned: true,
            },
            hermes::LooseFolder {
                path: PathBuf::from("/srv/hermes"),
                mode: 0o777,
                owned: false,
            },
        ];
        let text = folder_detail(Some(user), &loose, Some(REPAIR_FAILED));
        assert!(text.starts_with(REPAIR_FAILED));
        assert!(text.contains("~/.hermes/profiles can be written by other users (775)"));
        assert!(text.contains(
            "/srv/hermes belongs to another user. Ask them to run: chmod go-w /srv/hermes"
        ));
    }

    #[test]
    fn a_test_push_without_a_readable_server_config_is_not_ready_and_sends_nothing() {
        use crate::fcm::TestOutcome;
        let base = std::env::temp_dir().join(format!("karga-no-config-{}", std::process::id()));
        assert_eq!(super::send_test_from(&base, "fingerprint"), TestOutcome::NotReady);
        std::fs::write(&base, "not a config [").unwrap();
        assert_eq!(super::send_test_from(&base, "fingerprint"), TestOutcome::NotReady);
        let _ = std::fs::remove_file(&base);
    }
}
