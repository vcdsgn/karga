//! Real Hermes adapter for setup effects. Attach-only: discovery and one explicit creation.
use super::{Event, Scenario};
use crate::hermes::{self, Error, Gateway, Refusal};
use std::{
    ffi::{OsStr, OsString},
    path::{Path, PathBuf},
    sync::{
        atomic::AtomicBool,
        mpsc::{channel, Receiver, Sender},
        Arc,
    },
    thread,
};

pub struct Backend {
    home: PathBuf,
    path: OsString,
    tx: Sender<Event>,
}

/// What a refusal is read with: where Hermes' API listens and what its gateway said of itself (both
/// `None` when discovery itself was refused), and Hermes' version when it is known.
#[derive(Debug, Default, PartialEq, Eq)]
pub struct Context {
    pub api: Option<String>,
    pub gateway: Option<String>,
    pub hermes_version: Option<String>,
}

/// Map an adapter error to the approved preflight screens plus a fixed safe detail.
pub fn classify(
    error: Error,
    hermes_installed: bool,
    context: &Context,
) -> (Scenario, Option<String>) {
    let scenario = match error {
        Error::Unavailable if !hermes_installed => Scenario::HermesMissing,
        Error::Unavailable | Error::NotReady | Error::Timeout => Scenario::HermesStopped,
        Error::Protocol => Scenario::HermesOld,
        _ => Scenario::HermesAuth,
    };
    let detail = match error {
        Error::Unavailable | Error::NotReady => None,
        Error::Refused(refusal) => Some(refused_detail(&refusal, context)),
        other => Some(other.to_string()),
    };
    (scenario, detail)
}

/// The panel's rows for a refusal: what happened, what to do, and what an issue needs to know.
pub fn refused_detail(refusal: &Refusal, context: &Context) -> String {
    [
        refusal.what(context.api.as_deref()),
        refusal.advice().to_owned(),
        context_line(context),
    ]
    .join("\n")
}

/// The last row of a failed check: which Karga and Hermes were involved, and the gateway as it
/// described itself when discovery got that far. No path, ticket or token.
pub fn context_line(context: &Context) -> String {
    let mut line = format!(
        "Karga {} · Hermes {}",
        crate::version::describe(),
        context.hermes_version.as_deref().unwrap_or("version unknown")
    );
    if let Some(gateway) = &context.gateway {
        line.push_str(" · ");
        line.push_str(gateway);
    }
    line
}

/// What a preview shows for `hermes-auth`: a refused profile list, worded as the live check words it.
pub(crate) fn preview_refusal() -> String {
    refused_detail(
        &Refusal::Http {
            route: hermes::HttpRoute::Profiles,
            status: 401,
        },
        &Context {
            api: Some("127.0.0.1:8823".into()),
            gateway: Some("gateway ready (systemd)".into()),
            hermes_version: Some("0.23.4".into()),
        },
    )
}

const REPAIR_FAILED: &str = "Some folders could not be changed. Run the commands below yourself.";

/// One check of Hermes. `note` is shown first when a repair just ran.
fn check_now(revision: u64, home: &Path, path: &OsStr, note: Option<&str>) -> Event {
    let installed = hermes::profile::executable(path).is_ok();
    let user = std::env::var_os("HOME").map(PathBuf::from);
    // What the gateway said of itself, for the rows of a refusal that comes after discovery.
    let mut seen = Context::default();
    let result = block_on(async {
        let gateway = Gateway::discover(home).await?;
        seen = Context {
            api: Some(gateway.api()),
            gateway: Some(gateway.summary()),
            hermes_version: gateway.version().map(str::to_owned),
        };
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
            // When discovery itself was refused, Hermes' own CLI can still name its version.
            if seen.hermes_version.is_none() {
                seen.hermes_version = hermes_version(path, home);
            }
            let (outcome, detail) = classify(error, installed, &seen);
            Event::Checked {
                revision,
                outcome,
                profiles: None,
                detail,
            }
        }
    }
}

/// Hermes' version from its CLI (`hermes --version`), for a check the gateway could not answer.
/// Read-only and bounded; `None` when there is no answer in time.
fn hermes_version(path: &OsStr, home: &Path) -> Option<String> {
    let executable = hermes::profile::executable(path).ok()?;
    // Its own runtime: this one answers `Option`, where `block_on` serves the crate's `Result`.
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .ok()?
        .block_on(hermes::profile::version(&executable, home))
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
    /// "Upload from another device": opens the one-time link on this computer's Tailscale address and
    /// waits on it for the key. Sends the link first, then the key (minified JSON, a secret) or why the
    /// link closed. Nothing is logged or written. Set the returned flag and the link closes.
    pub fn await_key_upload(&self, revision: u64) -> Arc<AtomicBool> {
        let closed = Arc::new(AtomicBool::new(false));
        let (tx, flag) = (self.tx.clone(), closed.clone());
        thread::spawn(move || {
            let address = crate::install::tailnet_ip()
                .filter(|ip| crate::install::parse_reachable_ip(&ip.to_string()).is_some());
            let Some(ip) = address else {
                let _ = tx.send(Event::KeyUploadLink {
                    revision,
                    url: None,
                });
                return;
            };
            let Ok(listener) = super::upload::bind(ip) else {
                let _ = tx.send(Event::KeyUploadLink {
                    revision,
                    url: None,
                });
                return;
            };
            if tx
                .send(Event::KeyUploadLink {
                    revision,
                    url: Some(listener.url.clone()),
                })
                .is_err()
            {
                return;
            }
            let result = listener.serve(super::upload::LIFETIME, flag);
            let _ = tx.send(Event::KeyUploaded { revision, result });
        });
        closed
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
        let none = Context::default();
        assert_eq!(
            classify(Error::Unavailable, false, &none).0,
            Scenario::HermesMissing
        );
        assert_eq!(
            classify(Error::Unavailable, true, &none).0,
            Scenario::HermesStopped
        );
        assert_eq!(classify(Error::NotReady, true, &none).0, Scenario::HermesStopped);
        assert_eq!(classify(Error::Protocol, true, &none).0, Scenario::HermesOld);
        assert_eq!(classify(Error::Identity, true, &none).0, Scenario::HermesAuth);
        assert_eq!(classify(Error::UnsafeControl, true, &none).0, Scenario::HermesAuth);
        assert!(classify(Error::UnsafeControl, true, &none)
            .1
            .unwrap()
            .contains("unsafe"));
    }
    #[test]
    fn a_refusal_is_shown_with_what_happened_what_to_do_and_the_context() {
        let context = Context {
            api: Some("127.0.0.1:8823".into()),
            gateway: Some("gateway ready (systemd)".into()),
            hermes_version: Some("0.23.4".into()),
        };
        let (scenario, detail) = classify(
            Error::Refused(Refusal::Http {
                route: hermes::HttpRoute::Profiles,
                status: 401,
            }),
            true,
            &context,
        );
        assert_eq!(scenario, Scenario::HermesAuth);
        let detail = detail.unwrap();
        assert_eq!(
            detail.lines().collect::<Vec<_>>(),
            [
                "Profile list: Hermes' API at 127.0.0.1:8823 answered HTTP 401 to the gateway's ticket.",
                "Another Hermes process may be listening there. Restart Hermes yourself, then check again.",
                &format!(
                    "Karga {} · Hermes 0.23.4 · gateway ready (systemd)",
                    crate::version::describe()
                ),
            ]
        );
        assert_eq!(
            refused_detail(
                &Refusal::Http {
                    route: hermes::HttpRoute::Profiles,
                    status: 401
                },
                &context
            ),
            detail
        );
    }
    #[test]
    fn a_refused_discovery_has_no_api_and_no_gateway_and_names_no_path() {
        let context = Context::default();
        let detail = refused_detail(
            &Refusal::Control {
                request: hermes::ControlRequest::Identify,
                class: "ModuleNotFoundError".into(),
            },
            &context,
        );
        assert_eq!(
            detail,
            format!(
                "Gateway discovery: the control socket refused identify (ModuleNotFoundError).\nSee Hermes' gateway log, then check again.\nKarga {} · Hermes version unknown",
                crate::version::describe()
            )
        );
        assert_eq!(context_line(&context), detail.lines().last().unwrap());
        // A ticket refused after discovery: the gateway's summary is there, the API is not named.
        let after = Context {
            gateway: Some("gateway ready (none)".into()),
            ..Context::default()
        };
        let detail = refused_detail(
            &Refusal::Control {
                request: hermes::ControlRequest::SessionTicket,
                class: "PermissionError".into(),
            },
            &after,
        );
        assert!(detail.contains("gateway ready (none)"), "{detail}");
        // Every row a refusal produces is free of paths, so nothing of the machine rides along.
        for refusal in [
            Refusal::Ticket,
            Refusal::Http {
                route: hermes::HttpRoute::Sessions,
                status: 503,
            },
            Refusal::Handshake { status: 0 },
            Refusal::Subprotocol,
        ] {
            let detail = refused_detail(&refusal, &context);
            assert!(!detail.contains('/'), "{detail}");
            assert_eq!(detail.lines().count(), 3, "{detail}");
        }
    }
    #[test]
    fn the_preview_shows_a_refusal_as_the_live_check_words_it() {
        let preview = preview_refusal();
        assert!(preview.starts_with(
            "Profile list: Hermes' API at 127.0.0.1:8823 answered HTTP 401 to the gateway's ticket.\nAnother Hermes process may be listening there. Restart Hermes yourself, then check again.\nKarga "
        ));
        assert!(preview.ends_with(" · Hermes 0.23.4 · gateway ready (systemd)"));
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
