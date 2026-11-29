//! Local persistence effect adapter. No network, subprocess, profile or service operations.
use super::{Effect, Input, InstantStage, PairChoice, Scenario, Setup, Step};
use crate::settings::{
    self, Checkpoint, Cleanup, Credentials, Dictation, Draft, Endpoint, Loaded, Paths, Purpose,
    Secret, Settings, Store, Validation,
};
use anyhow::{bail, Result};

pub struct Session {
    store: Store,
    loaded: Option<Loaded>,
    draft: Option<Draft>,
    stale: bool,
    live: bool,
    /// The file a Firebase key came from, to delete once the install saved a checked copy.
    pub original_key_file: Option<std::path::PathBuf>,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Exit {
    Closed,
    DraftSaved,
    SettingsSaved { pair: PairChoice },
    PairPhone,
    Uninstall,
}
impl Session {
    pub fn open(paths: &Paths, scenario: Scenario) -> Result<(Self, Setup)> {
        Self::open_with(paths, scenario, false)
    }
    /// Ordinary setup: real Hermes discovery instead of fixtures.
    pub fn open_live(paths: &Paths) -> Result<(Self, Setup)> {
        Self::open_with(paths, Scenario::Ready, true)
    }
    fn open_with(paths: &Paths, scenario: Scenario, live: bool) -> Result<(Self, Setup)> {
        let store = Store::open(paths)?;
        let loaded = store.load()?;
        let (draft, stale) = match store.load_draft() {
            Ok(d) => (d, false),
            Err(settings::Error::StaleDraft) => (None, true),
            Err(e) => return Err(e.into()),
        };
        let session = Self {
            store,
            loaded,
            draft,
            stale,
            live,
            original_key_file: None,
        };
        let mut form = session.form(scenario);
        if live {
            form.services_running = crate::install::services_running();
        }
        form.step = if session.draft.is_some() || stale {
            Step::Resume
        } else if session.loaded.is_some() {
            Step::Existing
        } else {
            Step::Welcome
        };
        if stale {
            form.notice = Some(
                "This draft is outdated. Start over to keep the current saved settings.".into(),
            );
        }
        Ok((session, form))
    }
    /// The Firebase key this server is committed with, for "Check the current
    /// key". Secret: it goes to the worker and is dropped there.
    pub fn committed_key(&self) -> zeroize::Zeroizing<String> {
        zeroize::Zeroizing::new(
            self.loaded
                .as_ref()
                .map(|l| l.credentials.firebase_key.expose().to_string())
                .unwrap_or_default(),
        )
    }
    fn form(&self, scenario: Scenario) -> Setup {
        let mut s = Setup::preview(scenario);
        s.persistent = true;
        if self.live {
            s.live = true;
            s.loaded = false;
            s.profiles.clear();
        }
        if let Some(loaded) = &self.loaded {
            s.profile = loaded.settings.profile.clone();
            s.create_profile = loaded.settings.create_profile;
            s.dictation = loaded.settings.dictation.is_some();
            s.speech_set = s.dictation;
            s.speech_local = loaded
                .settings
                .dictation
                .as_ref()
                .is_some_and(|d| d.provider == crate::config::SpeechProvider::Local);
            if let Some(d) = loaded.settings.dictation.as_ref().filter(|d| d.provider == crate::config::SpeechProvider::Local) {
                if crate::dictation::local::model(&d.speech.model).is_some() {
                    s.local_model = d.speech.model.clone();
                }
            }
            if let Some(d) = &loaded.settings.dictation {
                s.fields[0] = Input::new(&d.speech.url, false);
                s.fields[1] = Input::new(&d.speech.model, false);
                match &d.cleanup {
                    Cleanup::Raw => s.cleanup = 2,
                    Cleanup::SameServer { model } => {
                        s.cleanup = 0;
                        s.cleanup_model = Input::new(model, false);
                    }
                    Cleanup::DifferentServer { .. } => s.cleanup = 1,
                }
            }
            s.saved_key_available = !loaded.credentials.speech.expose().is_empty();
            // The form starts from what is committed, so saving without touching
            // notifications changes nothing.
            s.notifications = loaded.settings.notifications;
            s.committed = loaded.settings.notifications;
            if loaded.settings.notifications.mode == crate::config::NotificationMode::Instant {
                s.committed_project = Self::project_of(loaded.credentials.firebase_key.expose());
                s.key_project = s.committed_project.clone().unwrap_or_default();
            }
            if self.live {
                // What this server can do now, read from its own files.
                let server = crate::notifications::server_state(&crate::config::config_path());
                s.instant_ready = server.instant_ready;
                s.phones = server.phones;
            }
        }
        s
    }
    /// The project a committed key names, read from the key itself.
    fn project_of(key_json: &str) -> Option<String> {
        serde_json::from_str::<serde_json::Value>(key_json)
            .ok()?
            .get("project_id")?
            .as_str()
            .filter(|p| !p.is_empty())
            .map(str::to_string)
    }
    pub fn apply(&mut self, effect: Effect, s: &mut Setup) -> Result<Option<Exit>> {
        match effect {
            Effect::Exit => return Ok(Some(Exit::Closed)),
            Effect::PairPhone => return Ok(Some(Exit::PairPhone)),
            Effect::Uninstall => return Ok(Some(Exit::Uninstall)),
            Effect::SaveDraft => {
                let draft = self.capture(s);
                self.store.save_draft(&draft)?;
                return Ok(Some(Exit::DraftSaved));
            }
            Effect::SaveSettings => {
                let value = self.settings(s)?;
                let credentials = self.credentials(s, &value)?;
                // Asked at "Key checked". The operator carries it out after the install saved
                // the key, and only for a save that keeps Instant.
                let delete_original = s.delete_key_source
                    && value.notifications.mode == crate::config::NotificationMode::Instant;
                self.store.commit(
                    self.loaded.as_ref().map(|l| l.revision.as_str()),
                    value,
                    &credentials,
                )?;
                self.original_key_file = delete_original.then(|| s.key_source.clone()).flatten();
                return Ok(Some(Exit::SettingsSaved { pair: s.pair }));
            }
            Effect::ResumeDraft => {
                if self.stale {
                    bail!("This draft cannot be applied to current settings. Choose Start over.");
                }
                let d = self
                    .draft
                    .as_ref()
                    .ok_or_else(|| anyhow::anyhow!("No saved draft is available."))?;
                let mut restored = self.form(s.scenario);
                restored.profile = d.profile.clone();
                restored.create_profile = d.create_profile;
                restored.dictation = d.dictation;
                restored.speech_local = d.speech_local;
                if crate::dictation::local::model(&d.local_model).is_some() {
                    restored.local_model = d.local_model.clone();
                }
                restored.fields[0] = Input::new(&d.speech_url, false);
                restored.fields[1] = Input::new(&d.speech_model, false);
                restored.cleanup_model = Input::new(&d.cleanup_model, false);
                restored.cleanup = d.cleanup_mode as usize;
                restored.speech_key_needed = d.speech_key_needed;
                restored.clear_speech_key = d.clear_speech_key;
                restored.notifications = d.notifications;
                restored.purpose = d.purpose;
                restored.step = match d.checkpoint {
                    Checkpoint::Welcome => Step::Welcome,
                    Checkpoint::Modules => Step::Modules,
                    Checkpoint::Profile => Step::Profile,
                    Checkpoint::Network => Step::Network,
                    Checkpoint::Speech if d.speech_local => Step::SpeechSource,
                    Checkpoint::Speech => Step::Speech,
                    Checkpoint::Cleanup => Step::Cleanup,
                    Checkpoint::Review => Step::Review,
                };
                // As on every arrival there: Continue setup has the focus.
                if restored.step == Step::Modules {
                    restored.go(Step::Modules);
                }
                if d.firebase_key_needed {
                    // A key is never in a draft: back to the Instant guide to check one again.
                    restored.step = Step::NotificationsInstant;
                    restored.instant = InstantStage::Guide;
                    restored.notice = Some(
                        "Answers restored. Check the Firebase key again; drafts never save keys.".into(),
                    );
                }
                if restored.speech_key_needed {
                    restored.step = Step::Speech;
                    restored.selection = 2;
                    restored.notice = Some(
                        "Answers restored. Re-enter the API key; drafts never save keys.".into(),
                    );
                }
                *s = restored;
            }
            Effect::StartOver => {
                self.store.clear_draft()?;
                self.draft = None;
                self.stale = false;
                *s = self.form(s.scenario);
                s.step = if self.loaded.is_some() {
                    Step::Existing
                } else {
                    Step::Welcome
                };
            }
            Effect::ManageNotifications => {
                let Some(loaded) = &self.loaded else {
                    bail!("No saved settings are available to change.");
                };
                *s = self.form(s.scenario);
                s.purpose = Purpose::Notifications;
                s.manage = true;
                // Off offers the picker directly; any other mode shows its own actions.
                s.go(if loaded.settings.notifications.mode == crate::config::NotificationMode::Off {
                    Step::Notifications
                } else {
                    Step::NotificationsManage
                });
            }
            Effect::EditExisting { dictation } => {
                if self.loaded.is_none() {
                    bail!("No saved settings are available to change.");
                }
                *s = self.form(s.scenario);
                s.purpose = if dictation {
                    Purpose::Dictation
                } else {
                    Purpose::Profile
                };
                // karga setup dictation / Change dictation: straight to the speech choice (V, 2026-11-25)
                if dictation {
                    s.dictation = true;
                    s.speech_set = false;
                    s.go(Step::SpeechSource);
                    if !s.speech_local {
                        s.selection = usize::from(loaded_api(self));
                    }
                } else {
                    s.go(Step::Profile);
                }
            }
            Effect::CancelChecks
            | Effect::CheckPrerequisites { .. }
            | Effect::RepairFolders { .. }
            | Effect::CheckNetwork { .. }
            | Effect::CheckFirebaseKey { .. }
            | Effect::CheckCommittedKey { .. }
            | Effect::SendTest { .. }
            | Effect::CreateProfile => {
                bail!("A prerequisite effect must go through the backend adapter.")
            }
        }
        Ok(None)
    }
    fn capture(&self, s: &Setup) -> Draft {
        let staged = s.staged_key();
        let mut keys = vec![s.fields[2].value(), staged];
        if let Some(l) = &self.loaded {
            keys.extend([
                l.credentials.speech.expose(),
                l.credentials.cleanup.expose(),
                l.credentials.firebase_key.expose(),
            ]);
        }
        let clean = |v: &str, max| {
            if settings::safe_text(v, max) && !keys.iter().any(|k| !k.is_empty() && v.contains(k)) {
                v.to_owned()
            } else {
                String::new()
            }
        };
        let mut url = clean(s.fields[0].value(), 2048);
        if settings::endpoint_url(&url).is_err() {
            url.clear();
        }
        let mut profile = clean(&s.profile, 64);
        if !settings::profile_name(&profile) {
            profile = "default".into();
        }
        let step = if s.step == Step::Quit {
            s.previous
        } else {
            s.step
        };
        Draft {
            version: settings::VERSION,
            base_revision: self.loaded.as_ref().map(|l| l.revision.clone()),
            purpose: s.purpose,
            checkpoint: match step {
                Step::Welcome => Checkpoint::Welcome,
                Step::Modules => Checkpoint::Modules,
                Step::Profile | Step::NewProfile => Checkpoint::Profile,
                Step::Network => Checkpoint::Network,
                Step::Speech | Step::SpeechSource | Step::SpeechLocal => Checkpoint::Speech,
                Step::Cleanup => Checkpoint::Cleanup,
                Step::Notifications
                | Step::NotificationsTime
                | Step::NotificationsInstant
                | Step::NotificationsManage
                | Step::NotificationsRemove
                | Step::NotificationsPhone
                | Step::NotificationsTest
                | Step::NotificationsInterval => Checkpoint::Modules,
                _ => Checkpoint::Review,
            },
            create_profile: s.create_profile && profile == crate::identity::dedicated_profile(),
            profile,
            dictation: s.dictation,
            speech_local: s.dictation && s.speech_local,
            local_model: s.local_model.clone(),
            speech_url: url,
            speech_model: clean(s.fields[1].value(), 256),
            cleanup_model: clean(s.cleanup_model.value(), 256),
            cleanup_mode: s.cleanup.min(2) as u8,
            speech_key_needed: s.dictation
                && !s.speech_local
                && s.purpose != Purpose::Profile
                && (s.speech_key_needed || !s.fields[2].value().is_empty()),
            clear_speech_key: s.clear_speech_key,
            notifications: s.notifications,
            // A draft never carries a key, so one is asked for again only when
            // no committed Instant key can stand in, or a new key was under way.
            firebase_key_needed: s.purpose != Purpose::Profile
                && s.notifications.mode == crate::config::NotificationMode::Instant
                && (s.committed.mode != crate::config::NotificationMode::Instant
                    || !s.staged_key().is_empty()
                    || s.step == Step::NotificationsInstant),
        }
    }
    fn settings(&self, s: &Setup) -> Result<Settings> {
        // Managing notifications changes nothing else: what is committed stands.
        let keep = self
            .loaded
            .as_ref()
            .filter(|_| s.purpose == Purpose::Notifications);
        let mut value = Settings {
            profile: keep
                .map(|l| l.settings.profile.clone())
                .unwrap_or_else(|| s.profile.clone()),
            create_profile: keep
                .map(|l| l.settings.create_profile)
                .unwrap_or(s.create_profile),
            dictation: keep.and_then(|l| l.settings.dictation.clone()),
            validation: keep
                .map(|l| l.settings.validation)
                .unwrap_or(Validation::Unverified),
            // The notification choice is the one thing this rerun takes from the form.
            notifications: if s.purpose == Purpose::Profile {
                // A profile change leaves notifications alone.
                self.loaded
                    .as_ref()
                    .map(|l| l.settings.notifications)
                    .unwrap_or_default()
            } else {
                s.notifications
            },
        };
        if matches!(s.purpose, Purpose::Profile | Purpose::Notifications) {
            value.dictation = self
                .loaded
                .as_ref()
                .and_then(|l| l.settings.dictation.clone());
        } else if s.dictation && s.speech_local {
            // K51: karga-whisper on loopback; setup installs it after saving.
            value.dictation = Some(Dictation {
                provider: crate::config::SpeechProvider::Local,
                speech: Endpoint {
                    url: format!("http://127.0.0.1:{}", crate::dictation::local::PORT),
                    model: crate::dictation::local::model(&s.local_model)
                        .map_or(crate::dictation::local::MODEL, |m| m.id)
                        .into(),
                },
                cleanup: Cleanup::Raw,
            });
        } else if s.dictation {
            let cleanup = match s.cleanup {
                0 => Cleanup::SameServer {
                    model: s.cleanup_model.value().into(),
                },
                2 => Cleanup::Raw,
                _ => bail!(
                    "Different-server fields are not integrated until S4. Nothing has been saved."
                ),
            };
            value.dictation = Some(Dictation {
                provider: crate::config::SpeechProvider::Api,
                speech: Endpoint {
                    url: s.fields[0].value().into(),
                    model: s.fields[1].value().into(),
                },
                cleanup,
            });
        }
        value.validate()?;
        Ok(value)
    }
    fn credentials(&self, s: &Setup, value: &Settings) -> Result<Credentials> {
        let mut credentials = Credentials::default();
        if matches!(s.purpose, Purpose::Profile | Purpose::Notifications) {
            if let Some(l) = &self.loaded {
                credentials.speech = Secret::new(l.credentials.speech.expose().into())?;
                credentials.cleanup = Secret::new(l.credentials.cleanup.expose().into())?;
            }
        } else if let Some(d) = value
            .dictation
            .as_ref()
            .filter(|d| d.provider == crate::config::SpeechProvider::Api)
        {
            let entered = s.fields[2].value();
            if s.speech_key_needed && entered.is_empty() && !s.clear_speech_key {
                bail!("Re-enter the API key before saving these changes.");
            }
            if !entered.is_empty() {
                credentials.speech = Secret::new(entered.into())?;
            } else if !s.clear_speech_key {
                if let Some(old) = &self.loaded {
                    if let Some(old_dictation) = &old.settings.dictation {
                        if old_dictation.speech.url == d.speech.url {
                            credentials.speech =
                                Secret::new(old.credentials.speech.expose().into())?;
                        } else if !old.credentials.speech.expose().is_empty() {
                            bail!("The server URL changed. Enter its API key, or use ctrl+r in the key field for no key.");
                        }
                    }
                }
            }
        }
        // Instant saves a key only after it was checked in this session, or
        // keeps the one this server was committed with.
        if value.notifications.mode == crate::config::NotificationMode::Instant {
            let staged = s.staged_key();
            let old = self.loaded.as_ref().filter(|l| {
                l.settings.notifications.mode == crate::config::NotificationMode::Instant
            });
            credentials.firebase_key = if !staged.is_empty() {
                if !s.key_verified {
                    bail!("Check the Firebase key before saving these changes.");
                }
                Secret::new(staged.to_string())?
            } else if let Some(old) = old {
                Secret::new(old.credentials.firebase_key.expose().into())?
            } else {
                bail!("Check the Firebase key before saving these changes.");
            };
        }
        Ok(credentials)
    }
}

/// A saved dictation that uses an API (so the speech choice opens on it).
fn loaded_api(session: &Session) -> bool {
    session
        .loaded
        .as_ref()
        .and_then(|l| l.settings.dictation.as_ref())
        .is_some_and(|d| d.provider == crate::config::SpeechProvider::Api)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::setup::Event;
    /// Reopens after a drop. A child process forked by a parallel test can keep the lock's descriptor open
    /// until it execs, so `Busy` is retried for a few seconds. A lock that never releases still fails.
    fn reopen(paths: &Paths) -> (Session, Setup) {
        let started = std::time::Instant::now();
        loop {
            match Session::open(paths, Scenario::Ready) {
                Ok(opened) => return opened,
                Err(e)
                    if matches!(
                        e.downcast_ref::<crate::settings::Error>(),
                        Some(crate::settings::Error::Busy)
                    ) && started.elapsed() < std::time::Duration::from_secs(5) =>
                {
                    std::thread::sleep(std::time::Duration::from_millis(20));
                }
                Err(e) => panic!("{e:?}"),
            }
        }
    }
    struct Fixture(std::path::PathBuf);
    static NEXT_FIXTURE: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    impl Fixture {
        fn new() -> Self {
            // The clock alone can repeat across parallel tests, and two tests then share one storage lock.
            let n = NEXT_FIXTURE.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            let nanos = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos();
            Self(
                std::env::temp_dir()
                    .join(format!("karga-session-{}", std::process::id()))
                    .join(format!("{nanos}-{n}")),
            )
        }
        fn paths(&self) -> Paths {
            Paths::sandbox(&self.0).unwrap()
        }
    }
    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }
    fn save(a: &mut Session, s: &mut Setup) {
        a.apply(Effect::SaveSettings, s).unwrap();
    }
    #[test]
    fn local_dictation_saves_loopback_karga_whisper_without_a_key() {
        let f = Fixture::new();
        let paths = f.paths();
        let (mut a, mut s) = Session::open(&paths, Scenario::Ready).unwrap();
        s.dictation = true;
        s.speech_local = true;
        s.cleanup = 2;
        s.step = Step::Review;
        save(&mut a, &mut s);
        let loaded = a.store.load().unwrap().unwrap();
        let d = loaded.settings.dictation.unwrap();
        assert_eq!(d.provider, crate::config::SpeechProvider::Local);
        assert_eq!(d.speech.url, "http://127.0.0.1:8905");
        assert_eq!(d.speech.model, crate::dictation::local::MODEL);
        assert_eq!(d.cleanup, Cleanup::Raw);
        assert!(loaded.credentials.speech.expose().is_empty(), "no key: setup mints karga-whisper's token");
    }
    #[test]
    fn the_chosen_local_model_is_saved_kept_in_a_draft_and_offered_again() {
        let f = Fixture::new();
        let paths = f.paths();
        let (mut a, mut s) = Session::open(&paths, Scenario::Ready).unwrap();
        // the fixture machine fits both models: the second choice is large-v3-turbo
        s.dictation = true;
        s.step = Step::SpeechSource;
        s.selection = 0;
        s.update(crate::setup::Event::Enter);
        s.selection = 1;
        s.update(crate::setup::Event::Enter);
        assert_eq!((s.step, s.local_model.as_str()), (Step::Review, "large-v3-turbo"));
        a.apply(Effect::SaveDraft, &mut s).unwrap();
        drop(a);
        let (mut a, mut s) = reopen(&paths);
        a.apply(Effect::ResumeDraft, &mut s).unwrap();
        assert_eq!(s.local_model, "large-v3-turbo", "a draft keeps the model");
        s.step = Step::Review;
        save(&mut a, &mut s);
        let saved = a.store.load().unwrap().unwrap().settings.dictation.unwrap();
        assert_eq!(saved.speech.model, "large-v3-turbo");
        drop(a);
        // a rerun opens on the saved model
        let (a, _) = reopen(&paths);
        let mut s = a.form(Scenario::Ready);
        s.step = Step::SpeechSource;
        s.selection = 0;
        s.update(crate::setup::Event::Enter);
        assert_eq!(s.selection, 1, "the installed model is preselected");
    }
    #[test]
    fn change_dictation_opens_at_the_speech_choice_on_the_saved_provider() {
        let f = Fixture::new();
        let paths = f.paths();
        let (mut a, mut s) = Session::open(&paths, Scenario::Ready).unwrap();
        s.dictation = true;
        s.speech_local = true;
        s.cleanup = 2;
        s.step = Step::Review;
        save(&mut a, &mut s);
        drop(a);
        let (mut a, mut s) = reopen(&paths);
        a.apply(Effect::EditExisting { dictation: true }, &mut s).unwrap();
        assert_eq!((s.step, s.selection), (Step::SpeechSource, 0), "karga setup dictation lands on the speech choice");
        // finishing goes to Review, and Go back returns to the speech choice, not the module list
        s.update(crate::setup::Event::Enter);
        s.update(crate::setup::Event::Enter);
        assert_eq!(s.step, Step::Review);
        s.selection = 1;
        s.update(crate::setup::Event::Enter);
        assert_eq!(s.step, Step::SpeechSource);
    }
    #[test]
    fn a_draft_on_the_local_screens_resumes_at_the_source_choice() {
        let f = Fixture::new();
        let paths = f.paths();
        let (mut a, mut s) = Session::open(&paths, Scenario::Ready).unwrap();
        s.dictation = true;
        s.speech_local = true;
        s.step = Step::SpeechLocal;
        a.apply(Effect::SaveDraft, &mut s).unwrap();
        drop(a);
        let (mut a, mut s) = reopen(&paths);
        a.apply(Effect::ResumeDraft, &mut s).unwrap();
        assert_eq!(s.step, Step::SpeechSource, "the check runs again on resume");
        assert!(s.speech_local && !s.speech_key_needed);
    }
    #[test]
    fn draft_restores_answers_but_not_keys_and_start_over_does_not_create_settings() {
        let f = Fixture::new();
        let paths = f.paths();
        let (mut a, mut s) = Session::open(&paths, Scenario::Ready).unwrap();
        s.step = Step::Speech;
        s.fields[2].insert("new-private-key");
        s.fields[0] = Input::new("https://user:password@example.test?token=123", false);
        assert_eq!(
            a.apply(Effect::SaveDraft, &mut s).unwrap(),
            Some(Exit::DraftSaved)
        );
        let draft = std::fs::read_to_string(paths.state.join("draft.json")).unwrap();
        assert!(!draft.contains("new-private-key"));
        assert!(!draft.contains("password"));
        assert!(!draft.contains("token=123"));
        drop(a);
        let (mut a, mut s) = reopen(&paths);
        assert_eq!(s.step, Step::Resume);
        a.apply(Effect::ResumeDraft, &mut s).unwrap();
        assert_eq!(s.step, Step::Speech);
        assert_eq!(s.fields[2].value(), "");
        assert!(s.speech_key_needed);
        assert_eq!(s.fields[0].value(), "");
        assert!(a.apply(Effect::SaveSettings, &mut s).is_err());
        a.apply(Effect::StartOver, &mut s).unwrap();
        assert_eq!(s.step, Step::Welcome);
        assert!(a.store.load().unwrap().is_none());
        assert!(!paths.state.join("draft.json").exists());
    }
    #[test]
    fn a_draft_resumed_on_modules_opens_as_every_arrival_there_does() {
        let f = Fixture::new();
        let paths = f.paths();
        let (mut a, mut s) = Session::open(&paths, Scenario::Ready).unwrap();
        // Saved with the caret on the first row.
        s.go(Step::Modules);
        s.selection = 0;
        assert_eq!(
            a.apply(Effect::SaveDraft, &mut s).unwrap(),
            Some(Exit::DraftSaved)
        );
        drop(a);
        let (mut a, mut s) = reopen(&paths);
        assert_eq!(s.step, Step::Resume);
        assert_eq!(a.apply(Effect::ResumeDraft, &mut s).unwrap(), None);
        assert_eq!(
            (s.step, s.selection),
            (Step::Modules, crate::setup::MODULE_CONTINUE)
        );
    }

    #[test]
    fn reconfigure_keeps_secret_but_does_not_forward_it_to_a_changed_endpoint() {
        let f = Fixture::new();
        let (mut a, mut s) = Session::open(&f.paths(), Scenario::Ready).unwrap();
        s.fields[2].insert("private-api-key");
        s.cleanup = 2;
        save(&mut a, &mut s);
        drop(a);
        let (mut a, mut s) = reopen(&f.paths());
        assert_eq!(s.step, Step::Existing);
        assert_eq!(s.fields[2].value(), "");
        a.apply(Effect::EditExisting { dictation: true }, &mut s)
            .unwrap();
        s.fields[1] = Input::new("new-model", false);
        save(&mut a, &mut s);
        assert_eq!(
            a.store.load().unwrap().unwrap().credentials.speech.expose(),
            "private-api-key"
        );
        drop(a);
        let (mut a, mut s) = reopen(&f.paths());
        a.apply(Effect::EditExisting { dictation: true }, &mut s)
            .unwrap();
        s.fields[0] = Input::new("https://other.example.test/v1", false);
        assert!(a.apply(Effect::SaveSettings, &mut s).is_err());
        s.step = Step::Speech;
        s.selection = 2;
        s.update(Event::ClearSavedKey);
        save(&mut a, &mut s);
        assert!(a
            .store
            .load()
            .unwrap()
            .unwrap()
            .credentials
            .speech
            .expose()
            .is_empty());
    }
    #[test]
    fn profile_only_change_preserves_dictation_and_keys() {
        let f = Fixture::new();
        let (mut a, mut s) = Session::open(&f.paths(), Scenario::Ready).unwrap();
        s.fields[2].insert("private-api-key");
        s.cleanup = 2;
        save(&mut a, &mut s);
        drop(a);
        let (mut a, mut s) = reopen(&f.paths());
        a.apply(Effect::EditExisting { dictation: false }, &mut s)
            .unwrap();
        s.selection = 1;
        s.update(Event::Enter);
        assert_eq!(s.step, Step::Review);
        save(&mut a, &mut s);
        let loaded = a.store.load().unwrap().unwrap();
        assert_eq!(loaded.settings.profile, "work");
        assert_eq!(loaded.credentials.speech.expose(), "private-api-key");
        assert!(loaded.settings.dictation.is_some());
    }
    #[test]
    fn interrupt_is_a_draft_effect_but_menus_exit_without_replacing_a_draft() {
        let mut s = Setup::preview(Scenario::Ready);
        s.persistent = true;
        s.step = Step::Speech;
        assert_eq!(s.update(Event::Interrupt), vec![Effect::SaveDraft]);
        s.step = Step::Resume;
        assert_eq!(s.update(Event::Interrupt), vec![Effect::Exit]);
    }
    #[test]
    fn typed_key_after_clear_requires_reentry_and_skip_does_not_request_unused_keys() {
        let f = Fixture::new();
        let (a, mut s) = Session::open(&f.paths(), Scenario::Ready).unwrap();
        s.step = Step::Speech;
        s.selection = 2;
        s.update(Event::ClearSavedKey);
        s.update(Event::Insert("new-private-key".into()));
        let draft = a.capture(&s);
        assert!(draft.speech_key_needed);
        assert!(!draft.clear_speech_key);
        s.update(Event::Escape);
        assert!(!a.capture(&s).speech_key_needed);
    }
    #[test]
    fn draft_filters_a_key_accidentally_pasted_into_a_public_field() {
        let f = Fixture::new();
        let (a, mut s) = Session::open(&f.paths(), Scenario::Ready).unwrap();
        s.fields[2].insert("private-api-key");
        s.fields[1] = Input::new("private-api-key", false);
        assert_eq!(a.capture(&s).speech_model, "");
    }
    /// Drives the real Instant screens: the guide, a typed key, the check's
    /// answer, Continue. The key is never anywhere but the form.
    fn stage_instant(s: &mut Setup, project: &str) {
        let key = format!(r#"{{"project_id":"{project}","private_key":"KEY-TEXT"}}"#);
        s.step = Step::NotificationsInstant;
        s.instant = InstantStage::Guide;
        s.update(Event::Insert(key.clone()));
        assert_eq!(
            s.update(Event::Enter),
            vec![Effect::CheckFirebaseKey { revision: 1 }]
        );
        s.update(Event::FirebaseKeyChecked {
            revision: 1,
            result: Ok(crate::notifications::KeyVerified {
                project: project.into(),
                client: crate::notifications::FirebaseClient {
                    project_id: project.into(),
                    sender_id: "1234567890".into(),
                    application_id: "1:1234567890:android:test".into(),
                    api_key: "public".into(),
                    verified_at: 0,
                    status: crate::notifications::CacheStatus::Verified,
                },
                json: key,
            }),
            fixture: false,
        });
        assert_eq!(s.instant, InstantStage::Verified);
        s.update(Event::Enter);
        assert_eq!(
            (s.step, s.notifications.mode),
            (Step::Modules, crate::config::NotificationMode::Instant)
        );
    }

    #[test]
    fn instant_saves_the_checked_key_and_it_lives_only_in_the_credentials_file() {
        use crate::config::NotificationMode::Instant;
        let f = Fixture::new();
        let (mut a, mut s) = reopen(&f.paths());
        s.dictation = false;
        stage_instant(&mut s, "karga-1234");
        // "Delete the original once saved" reaches the operator, and as a path only.
        s.delete_key_source = true;
        s.key_source = Some(std::path::PathBuf::from(
            "/home/me/Downloads/karga-key.json",
        ));
        // A draft made from here asks for the key again and does not carry it.
        let draft = a.capture(&s);
        assert!(draft.firebase_key_needed);
        assert!(!serde_json::to_string(&draft).unwrap().contains("KEY-TEXT"));
        assert!(matches!(
            a.apply(Effect::SaveSettings, &mut s).unwrap(),
            Some(Exit::SettingsSaved { .. })
        ));
        assert_eq!(
            a.original_key_file.as_deref(),
            Some(std::path::Path::new("/home/me/Downloads/karga-key.json"))
        );
        let loaded = a.store.load().unwrap().unwrap();
        assert_eq!(loaded.settings.notifications.mode, Instant);
        assert!(loaded.credentials.firebase_key.expose().contains("karga-1234"));
        let settings = std::fs::read_to_string(f.paths().config.join("settings.json")).unwrap();
        assert!(!settings.contains("KEY-TEXT"), "the key is inside settings.json");
        // A later session starts from what is committed, and a profile change
        // keeps the committed key.
        drop(a);
        let (mut b, mut s) = reopen(&f.paths());
        assert_eq!(s.notifications.mode, Instant);
        assert_eq!(s.committed_project.as_deref(), Some("karga-1234"));
        assert_eq!(s.key_project, "karga-1234");
        s.purpose = Purpose::Profile;
        s.step = Step::Review;
        assert!(matches!(
            b.apply(Effect::SaveSettings, &mut s).unwrap(),
            Some(Exit::SettingsSaved { .. })
        ));
        let loaded = b.store.load().unwrap().unwrap();
        assert_eq!(loaded.settings.notifications.mode, Instant);
        assert!(loaded.credentials.firebase_key.expose().contains("karga-1234"));
    }

    #[test]
    fn instant_is_never_saved_with_a_key_that_was_not_checked() {
        use crate::config::NotificationMode::Instant;
        let f = Fixture::new();
        let (mut a, mut s) = reopen(&f.paths());
        s.dictation = false;
        s.notifications.mode = Instant;
        let error = a.apply(Effect::SaveSettings, &mut s).unwrap_err().to_string();
        assert!(error.contains("Check the Firebase key"), "{error}");
        assert!(a.store.load().unwrap().is_none());
    }

    #[test]
    fn a_resumed_draft_with_instant_goes_back_to_the_key_guide() {
        use crate::config::NotificationMode::Instant;
        let f = Fixture::new();
        let (mut a, mut s) = reopen(&f.paths());
        s.dictation = false;
        stage_instant(&mut s, "karga-1234");
        assert!(matches!(
            a.apply(Effect::SaveDraft, &mut s).unwrap(),
            Some(Exit::DraftSaved)
        ));
        drop(a);
        let (mut a, mut s) = reopen(&f.paths());
        assert!(a.apply(Effect::ResumeDraft, &mut s).unwrap().is_none());
        assert_eq!(
            (s.step, s.instant),
            (Step::NotificationsInstant, InstantStage::Guide)
        );
        assert_eq!(s.notifications.mode, Instant);
        assert!(s.staged_key().is_empty(), "a draft never carries the key");
        assert!(s
            .notice
            .as_deref()
            .is_some_and(|n| n.contains("Check the Firebase key again")));
    }

    #[test]
    fn managing_notifications_changes_only_notifications() {
        use crate::config::NotificationMode::Time;
        let f = Fixture::new();
        let paths = f.paths();
        let (mut a, mut s) = Session::open(&paths, Scenario::Ready).unwrap();
        s.dictation = false;
        s.notifications.interval_minutes = 15;
        s.notifications.mode = Time;
        save(&mut a, &mut s);
        drop(a);
        let (mut a, mut s) = reopen(&paths);
        let before = a.loaded.as_ref().unwrap().settings.clone();
        assert_eq!(before.notifications.interval_minutes, 15);

        a.apply(Effect::ManageNotifications, &mut s).unwrap();
        assert_eq!(
            (s.purpose, s.step, s.manage),
            (Purpose::Notifications, Step::NotificationsManage, true)
        );
        assert_eq!(s.update(Event::Enter), vec![], "Change check interval");
        assert_eq!(s.step, Step::NotificationsTime);
        s.update(Event::Down);
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!(s.step, Step::NotificationsInterval);
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!(s.step, Step::Modules);
        // "Continue setup" with only notifications changed goes to the review.
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!(s.step, Step::Review);
        s.selection = 0;
        assert_eq!(s.update(Event::Enter), vec![Effect::SaveSettings]);
        save(&mut a, &mut s);
        drop(a);

        let (a, _) = reopen(&paths);
        let after = a.loaded.as_ref().unwrap().settings.clone();
        assert_eq!((after.notifications.mode, after.notifications.interval_minutes), (Time, 30));
        assert_eq!(after.profile, before.profile);
        assert_eq!(after.create_profile, before.create_profile);
        assert_eq!(
            (serde_json::to_value(&after.dictation).unwrap(), serde_json::to_value(&after.validation).unwrap()),
            (serde_json::to_value(&before.dictation).unwrap(), serde_json::to_value(&before.validation).unwrap()),
            "the Hermes profile and dictation are what was committed"
        );
    }

    #[test]
    fn removing_the_key_on_a_rerun_turns_notifications_off_and_drops_the_key() {
        use crate::config::NotificationMode::Off;
        let f = Fixture::new();
        let paths = f.paths();
        let (mut a, mut s) = Session::open(&paths, Scenario::Ready).unwrap();
        stage_instant(&mut s, "karga-1234");
        save(&mut a, &mut s);
        drop(a);
        let (mut a, mut s) = reopen(&paths);
        assert!(!a.committed_key().is_empty());

        a.apply(Effect::ManageNotifications, &mut s).unwrap();
        assert_eq!(s.step, Step::NotificationsManage);
        assert_eq!(s.update(Event::Insert("x".into())), vec![]);
        assert_eq!(s.step, Step::NotificationsRemove);
        s.update(Event::Down);
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!((s.step, s.notifications.mode), (Step::Modules, Off));
        s.update(Event::Enter);
        s.selection = 0;
        assert_eq!(s.update(Event::Enter), vec![Effect::SaveSettings]);
        save(&mut a, &mut s);
        drop(a);

        let (a, _) = reopen(&paths);
        let loaded = a.loaded.as_ref().unwrap();
        assert_eq!(loaded.settings.notifications.mode, Off);
        assert!(
            loaded.credentials.firebase_key.expose().is_empty(),
            "the key is not kept once it is removed"
        );
        assert!(a.committed_key().is_empty());
    }

    #[test]
    fn a_draft_asks_for_the_key_again_only_when_a_new_one_was_under_way() {
        let f = Fixture::new();
        let paths = f.paths();
        let (mut a, mut s) = Session::open(&paths, Scenario::Ready).unwrap();
        stage_instant(&mut s, "karga-1234");
        save(&mut a, &mut s);
        drop(a);
        let (mut a, mut s) = reopen(&paths);
        // A rerun for dictation on a server with a working Instant key.
        a.apply(Effect::EditExisting { dictation: true }, &mut s).unwrap();
        assert!(!a.capture(&s).firebase_key_needed, "the committed key stands in");
        // A new key, under way: a draft cannot carry it.
        a.apply(Effect::ManageNotifications, &mut s).unwrap();
        s.update(Event::Insert("r".into()));
        assert_eq!(s.step, Step::NotificationsInstant);
        assert!(a.capture(&s).firebase_key_needed);
    }
}
