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
    let mut pending: Option<(Instant, u64)> = None;
    let mut key_pending: Option<(Instant, u64)> = None;
    // Which fixture answer a preview or a sandbox owes: it asks Google nothing.
    let mut late: Option<(Instant, u64, Late)> = None;
    // The key-upload link's flag for closing it, while its screen is open.
    let mut upload: Option<Arc<AtomicBool>> = None;
    loop {
        if let Some((backend, events)) = &live {
            while let Ok(event) = events.try_recv() {
                setup.update(event);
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
        if upload.is_some() && !setup.key_upload_open() {
            if let Some(closed) = upload.take() {
                closed.store(true, Ordering::Relaxed);
            }
        }
        if setup.live && setup.key_upload_open() && upload.is_none() {
            if let Some((backend, _)) = &live {
                upload = Some(backend.await_key_upload(setup.key_upload_revision()));
            }
        }
        if !setup.live {
            setup.expire_preview_upload();
        }

        if let Some((deadline, revision)) = pending {
            if Instant::now() >= deadline {
                // Explicit fixture adapter: never calls Hermes, Tailscale or a provider.
                setup.update(SetupEvent::Checked {
                    revision,
                    outcome: Scenario::Ready,
                    profiles: None,
                    detail: None,
                });
                pending = None;
            }
        }
        if let Some((deadline, revision)) = key_pending {
            if Instant::now() >= deadline {
                key_pending = None;
                // A fixture answer: Google is never asked from a preview or a sandbox.
                setup.update(SetupEvent::FirebaseKeyChecked {
                    revision,
                    result: Ok(fixture_key(setup.key_text())),
                    fixture: true,
                });
            }
        }
        if let Some((deadline, revision, owed)) = late {
            if Instant::now() >= deadline {
                late = None;
                setup.update(match owed {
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
                });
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
            let interrupted = matches!(e, SetupEvent::Interrupt);
            for effect in setup.update(e) {
                match effect {
                    Effect::Exit => return Ok(Exit::Closed),
                    Effect::CancelChecks => {
                        pending = None;
                        key_pending = None;
                        late = None;
                    }
                    Effect::CheckPrerequisites { revision } => match &live {
                        Some((backend, _)) => backend.check(revision),
                        None => {
                            pending = Some((Instant::now() + Duration::from_millis(250), revision))
                        }
                    },
                    Effect::RepairFolders { revision } => match &live {
                        Some((backend, _)) => backend.repair(revision),
                        None => unreachable!("only live setup repairs folders"),
                    },
                    Effect::CreateProfile => match &live {
                        Some((backend, _)) => backend.create_profile(),
                        None => unreachable!("only live setup requests profile creation"),
                    },
                    Effect::CheckFirebaseKey { revision } => match (&live, persistence.as_deref()) {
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
                        _ => key_pending = Some((Instant::now() + Duration::from_millis(250), revision)),
                    },
                    Effect::CheckCommittedKey { revision } => match (&live, persistence.as_deref()) {
                        (Some((backend, _)), Some(session)) => {
                            backend.check_committed_key(revision, session.committed_key())
                        }
                        _ => late = Some((Instant::now() + Duration::from_millis(250), revision, Late::CommittedKey)),
                    },
                    Effect::SendTest { revision, device } => match &live {
                        Some((backend, _)) => {
                            if let Some((_, fingerprint)) = setup.phones.get(device) {
                                backend.send_test(revision, fingerprint.clone());
                            }
                        }
                        None => late = Some((Instant::now() + Duration::from_millis(400), revision, Late::Test)),
                    },
                    other => {
                        let session = persistence.as_deref_mut().ok_or_else(|| {
                            anyhow::anyhow!("Persistence is unavailable in read-only preview.")
                        })?;
                        match session.apply(other, &mut setup) {
                            Ok(Some(exit)) => return Ok(exit),
                            Ok(None) => {}
                            Err(e) if interrupted => return Err(e),
                            Err(e) => setup.notice = Some(e.to_string()),
                        }
                    }
                }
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
}
