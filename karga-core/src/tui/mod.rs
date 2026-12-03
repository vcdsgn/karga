//! Terminal lifecycle and input adapter. Rendering and setup effects are separate.
pub mod screens;
pub mod widgets;

use crate::setup::{
    backend::Backend,
    session::{Exit, Session},
    Effect, Event as SetupEvent, Scenario, Setup,
};
use anyhow::Result;
use crossterm::{
    cursor::Show,
    event::{
        self, DisableBracketedPaste, EnableBracketedPaste, Event, KeyCode, KeyEvent, KeyEventKind,
        KeyModifiers,
    },
    execute,
    terminal::{disable_raw_mode, enable_raw_mode, EnterAlternateScreen, LeaveAlternateScreen},
};
use ratatui::{backend::CrosstermBackend, Terminal};
use std::{
    io,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    time::{Duration, Instant},
};

struct TerminationSignal(signal_hook::SigId);
impl Drop for TerminationSignal {
    fn drop(&mut self) {
        signal_hook::low_level::unregister(self.0);
    }
}

/// Restores partial initialization, errors and unwinding; no global panic hook.
struct TerminalGuard;
impl TerminalGuard {
    fn acquire() -> Result<Self> {
        enable_raw_mode()?;
        let guard = Self;
        execute!(io::stdout(), EnterAlternateScreen, EnableBracketedPaste)?;
        Ok(guard)
    }
}
impl Drop for TerminalGuard {
    fn drop(&mut self) {
        let _ = disable_raw_mode();
        let _ = execute!(
            io::stdout(),
            DisableBracketedPaste,
            LeaveAlternateScreen,
            Show
        );
    }
}
fn key_event(k: KeyEvent) -> Option<SetupEvent> {
    if k.kind == KeyEventKind::Release {
        return None;
    }
    if k.modifiers.contains(KeyModifiers::CONTROL) && matches!(k.code, KeyCode::Char('c' | 'd')) {
        return Some(SetupEvent::Interrupt);
    }
    if k.modifiers.contains(KeyModifiers::CONTROL) && k.code == KeyCode::Char('r') {
        return Some(SetupEvent::ClearSavedKey);
    }
    Some(match k.code {
        KeyCode::Up => SetupEvent::Up,
        KeyCode::Down => SetupEvent::Down,
        KeyCode::Tab => SetupEvent::Tab,
        KeyCode::BackTab => SetupEvent::BackTab,
        KeyCode::Enter => SetupEvent::Enter,
        KeyCode::Esc => SetupEvent::Escape,
        KeyCode::Char(' ') => SetupEvent::Space,
        KeyCode::Backspace => SetupEvent::Backspace,
        KeyCode::Delete => SetupEvent::Delete,
        KeyCode::Left => SetupEvent::Left,
        KeyCode::Right => SetupEvent::Right,
        KeyCode::Home => SetupEvent::Home,
        KeyCode::End => SetupEvent::End,
        KeyCode::Char(c)
            if !k
                .modifiers
                .intersects(KeyModifiers::CONTROL | KeyModifiers::ALT) =>
        {
            SetupEvent::Insert(c.to_string())
        }
        _ => return None,
    })
}
pub fn run(setup: Setup, color: bool, ascii: bool) -> Result<()> {
    run_inner(setup, None, None, color, ascii).map(|_| ())
}
pub fn run_persistent(
    setup: Setup,
    session: &mut Session,
    backend: Option<Backend>,
    events: Option<std::sync::mpsc::Receiver<SetupEvent>>,
    color: bool,
    ascii: bool,
) -> Result<Exit> {
    run_inner(setup, Some(session), backend.zip(events), color, ascii)
}
/// What a preview or a sandbox owes an effect it cannot run for real.
#[derive(Clone, Copy)]
enum Late {
    CommittedKey,
    Test,
}

/// The preview's answer to a key check: an illustrative project, and the
/// field's text as the "key" when it is JSON. Google is never asked.
fn fixture_key(text: zeroize::Zeroizing<String>) -> crate::notifications::KeyVerified {
    use crate::notifications::{CacheStatus, FirebaseClient, KeyVerified};
    let json = serde_json::from_str::<serde_json::Value>(&text)
        .ok()
        .filter(|v| v.is_object())
        .and_then(|v| serde_json::to_string(&v).ok())
        .unwrap_or_else(|| r#"{"type":"service_account","project_id":"preview-only"}"#.to_string());
    KeyVerified {
        project: "karga-1234".into(),
        client: FirebaseClient {
            project_id: "karga-1234".into(),
            sender_id: "1234567890".into(),
            application_id: "1:1234567890:android:preview".into(),
            api_key: "preview-only".into(),
            verified_at: 0,
            status: CacheStatus::Verified,
        },
        json,
    }
}

/// The loop's own bookkeeping between iterations: what a preview or a sandbox owes an effect it cannot run
/// for real, and the key-upload link's flag for closing it while its screen is open.
#[derive(Default)]
struct Owed {
    pending: Option<(Instant, u64)>,
    key_pending: Option<(Instant, u64)>,
    /// Which fixture answer is owed: it asks Google nothing.
    late: Option<(Instant, u64, Late)>,
    upload: Option<Arc<AtomicBool>>,
}

/// One event for the form, and what it asks for. Every event takes this road, from the terminal or from a
/// worker: a key that arrived through the link asks for its check from a worker's answer, and an ask that
/// is not handled here is not handled anywhere. `Ok(None)`: the loop goes on; `Ok(Some(exit))`: setup
/// ended with this event.
fn take(
    owed: &mut Owed,
    setup: &mut Setup,
    live: Option<&(Backend, std::sync::mpsc::Receiver<SetupEvent>)>,
    persistence: &mut Option<&mut Session>,
    event: SetupEvent,
) -> Result<Option<Exit>> {
    let interrupted = matches!(event, SetupEvent::Interrupt);
    for effect in setup.update(event) {
        match effect {
            Effect::Exit => return Ok(Some(Exit::Closed)),
            Effect::CancelChecks => {
                owed.pending = None;
                owed.key_pending = None;
                owed.late = None;
            }
            Effect::CheckPrerequisites { revision } => match live {
                Some((backend, _)) => backend.check(revision),
                None => {
                    owed.pending = Some((Instant::now() + Duration::from_millis(250), revision))
                }
            },
            Effect::RepairFolders { revision } => match live {
                Some((backend, _)) => backend.repair(revision),
                None => unreachable!("only live setup repairs folders"),
            },
            Effect::CreateProfile => match live {
                Some((backend, _)) => backend.create_profile(),
                None => unreachable!("only live setup requests profile creation"),
            },
            Effect::CheckFirebaseKey { revision } => match (live, persistence.as_deref()) {
                (Some((backend, _)), Some(session)) => {
                    // An empty field means the key this server is committed with
                    // ("Try again" after "Check the current key").
                    let text = setup.key_text();
                    if text.is_empty() {
                        backend.check_committed_key(revision, session.committed_key())
                    } else {
                        backend.check_firebase_key(revision, text)
                    }
                }
                _ => {
                    owed.key_pending = Some((Instant::now() + Duration::from_millis(250), revision))
                }
            },
            Effect::CheckCommittedKey { revision } => match (live, persistence.as_deref()) {
                (Some((backend, _)), Some(session)) => {
                    backend.check_committed_key(revision, session.committed_key())
                }
                _ => {
                    owed.late = Some((
                        Instant::now() + Duration::from_millis(250),
                        revision,
                        Late::CommittedKey,
                    ))
                }
            },
            Effect::SendTest { revision, device } => match live {
                Some((backend, _)) => {
                    if let Some((_, fingerprint)) = setup.phones.get(device) {
                        backend.send_test(revision, fingerprint.clone());
                    }
                }
                None => {
                    owed.late = Some((
                        Instant::now() + Duration::from_millis(400),
                        revision,
                        Late::Test,
                    ))
                }
            },
            other => {
                let session = persistence.as_deref_mut().ok_or_else(|| {
                    anyhow::anyhow!("Persistence is unavailable in read-only preview.")
                })?;
                match session.apply(other, &mut *setup) {
                    Ok(Some(exit)) => return Ok(Some(exit)),
                    Ok(None) => {}
                    Err(e) if interrupted => return Err(e),
                    Err(e) => setup.notice = Some(e.to_string()),
                }
            }
        }
    }
    Ok(None)
}

fn run_inner(
    mut setup: Setup,
    mut persistence: Option<&mut Session>,
    live: Option<(Backend, std::sync::mpsc::Receiver<SetupEvent>)>,
    color: bool,
    ascii: bool,
) -> Result<Exit> {
    let terminate = Arc::new(AtomicBool::new(false));
    let _signal = TerminationSignal(signal_hook::flag::register(
        signal_hook::consts::SIGTERM,
        terminate.clone(),
    )?);
    let _guard = TerminalGuard::acquire()?;
    let mut terminal = Terminal::new(CrosstermBackend::new(io::stdout()))?;
    terminal.clear()?;
    let theme = widgets::Theme { color, ascii };
    let mut owed = Owed::default();
    loop {
        if let Some((backend, events)) = &live {
            // A worker's answer can ask for the next effect as well: a key that arrived through the link
            // asks for its check from here. It takes the same road as a key, so nothing it asks for is
            // dropped.
            while let Ok(event) = events.try_recv() {
                if let Some(exit) = take(
                    &mut owed,
                    &mut setup,
                    live.as_ref(),
                    &mut persistence,
                    event,
                )? {
                    return Ok(exit);
                }
            }
            if setup.needs_check() {
                if let Effect::CheckPrerequisites { revision } = setup.begin_check() {
                    backend.check(revision);
                }
            }
            if setup.needs_network_check() {
                if let Effect::CheckNetwork { revision } = setup.begin_network_check() {
                    backend.network(revision);
                }
            }
        }
        // The key-upload link starts when its screen asks, and closes with it.
        if owed.upload.is_some() && !setup.key_upload_open() {
            if let Some(closed) = owed.upload.take() {
                closed.store(true, Ordering::Relaxed);
            }
        }
        if setup.live && setup.key_upload_open() && owed.upload.is_none() {
            if let Some((backend, _)) = &live {
                owed.upload = Some(backend.await_key_upload(setup.key_upload_revision()));
            }
        }
        if !setup.live {
            setup.expire_preview_upload();
        }

        if let Some((deadline, revision)) = owed.pending {
            if Instant::now() >= deadline {
                owed.pending = None;
                // Explicit fixture adapter: never calls Hermes, Tailscale or a provider.
                let answer = SetupEvent::Checked {
                    revision,
                    outcome: Scenario::Ready,
                    profiles: None,
                    detail: None,
                };
                if let Some(exit) = take(
                    &mut owed,
                    &mut setup,
                    live.as_ref(),
                    &mut persistence,
                    answer,
                )? {
                    return Ok(exit);
                }
            }
        }
        if let Some((deadline, revision)) = owed.key_pending {
            if Instant::now() >= deadline {
                owed.key_pending = None;
                // A fixture answer: Google is never asked from a preview or a sandbox.
                let answer = SetupEvent::FirebaseKeyChecked {
                    revision,
                    result: Ok(fixture_key(setup.key_text())),
                    fixture: true,
                };
                if let Some(exit) = take(
                    &mut owed,
                    &mut setup,
                    live.as_ref(),
                    &mut persistence,
                    answer,
                )? {
                    return Ok(exit);
                }
            }
        }
        if let Some((deadline, revision, kind)) = owed.late {
            if Instant::now() >= deadline {
                owed.late = None;
                let answer = match kind {
                    Late::CommittedKey => SetupEvent::FirebaseKeyChecked {
                        revision,
                        result: Ok(fixture_key(zeroize::Zeroizing::new(String::new()))),
                        fixture: true,
                    },
                    Late::Test => SetupEvent::TestSent {
                        revision,
                        outcome: crate::fcm::TestOutcome::Accepted,
                        fixture: true,
                    },
                };
                if let Some(exit) = take(
                    &mut owed,
                    &mut setup,
                    live.as_ref(),
                    &mut persistence,
                    answer,
                )? {
                    return Ok(exit);
                }
            }
        }
        let e = if terminate.load(Ordering::Relaxed) {
            Some(SetupEvent::Interrupt)
        } else {
            terminal.draw(|f| screens::draw(f, &setup, theme))?;
            if !event::poll(Duration::from_millis(80))? {
                continue;
            }
            match event::read()? {
                Event::Key(k) => key_event(k),
                Event::Paste(s) => Some(SetupEvent::Insert(s)),
                _ => None,
            }
        };
        if let Some(e) = e {
            if let Some(exit) = take(&mut owed, &mut setup, live.as_ref(), &mut persistence, e)? {
                return Ok(exit);
            }
        }
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn ctrl_c_is_not_text() {
        assert!(matches!(
            key_event(KeyEvent::new(KeyCode::Char('c'), KeyModifiers::CONTROL)),
            Some(SetupEvent::Interrupt)
        ));
    }
    #[test]
    fn key_release_is_ignored() {
        let mut k = KeyEvent::new(KeyCode::Enter, KeyModifiers::NONE);
        k.kind = KeyEventKind::Release;
        assert!(key_event(k).is_none());
    }
    #[test]
    fn editing_and_navigation_keys() {
        for key in [
            KeyCode::Enter,
            KeyCode::Esc,
            KeyCode::Backspace,
            KeyCode::Tab,
            KeyCode::Left,
            KeyCode::Char('ğ'),
        ] {
            assert!(key_event(KeyEvent::new(key, KeyModifiers::NONE)).is_some());
        }
    }

    /// A key that arrived through the link asks for its check from a worker's answer, not from a key.
    /// On the live path that answer must start the check. This is the road on which the ask was dropped
    /// once: the wizard stayed on "Checking the key with Google…" with no check running. The key here is
    /// no service account, so it is refused before any network; the answer comes back on the channel.
    #[test]
    fn a_key_sent_through_the_link_starts_its_check_on_the_live_path() {
        use crate::settings::Paths;
        use crate::setup::{
            backend::Backend, session::Session, Event, InstantStage, Scenario, Step,
        };
        use std::time::Duration;
        let root = std::env::temp_dir().join(format!("karga-tui-link-{}", std::process::id()));
        let (mut session, mut setup) =
            Session::open(&Paths::sandbox(&root).unwrap(), Scenario::Ready).unwrap();
        setup.live = true;
        setup.step = Step::NotificationsInstant;
        setup.instant = InstantStage::Intro;
        setup.update(Event::Enter);
        assert_eq!(setup.instant, InstantStage::Upload);
        let revision = setup.key_upload_revision();
        let live = Backend::new(root.clone(), std::ffi::OsString::new());
        let mut persistence = Some(&mut session);
        let mut owed = Owed::default();
        // What the listener would send: minified JSON, yet no key Google would know.
        let key = zeroize::Zeroizing::new(
            r#"{"type":"service_account","project_id":"karga-1234"}"#.to_string(),
        );
        let exit = take(
            &mut owed,
            &mut setup,
            Some(&live),
            &mut persistence,
            Event::KeyUploaded {
                revision,
                result: Ok(key),
            },
        )
        .unwrap();
        assert_eq!(exit, None);
        assert_eq!(setup.instant, InstantStage::Checking);
        // The check was started, and it is the live one: the worker answers on the channel.
        let (_, events) = live;
        match events.recv_timeout(Duration::from_secs(20)).unwrap() {
            Event::FirebaseKeyChecked {
                revision,
                result,
                fixture,
            } => {
                assert_eq!(revision, 1);
                assert!(!fixture);
                assert!(matches!(
                    result,
                    Err(crate::notifications::Refusal::NotAKeyFile)
                ));
            }
            _ => panic!("the key check did not answer"),
        }
        drop(persistence);
        let _ = std::fs::remove_dir_all(&root);
    }
}
