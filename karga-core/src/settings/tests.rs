use super::*;
use std::{fs, os::unix::fs::PermissionsExt};
/// A lock released by drop can stay held briefly while a child process forked by a parallel test still
/// holds the descriptor. Busy is retried for a few seconds; a lock that never releases still fails.
fn released(paths: &Paths) -> bool {
    let started = std::time::Instant::now();
    loop {
        match Store::open(paths) {
            Ok(_) => return true,
            Err(Error::Busy) if started.elapsed() < std::time::Duration::from_secs(5) => {
                std::thread::sleep(std::time::Duration::from_millis(20));
            }
            Err(_) => return false,
        }
    }
}
struct Fixture {
    root: PathBuf,
    paths: Paths,
}
impl Fixture {
    fn new() -> Self {
        let root = env::temp_dir().join(format!("karga-store-{}", new_revision().unwrap()));
        Self {
            paths: Paths::sandbox(&root).unwrap(),
            root,
        }
    }
}
impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.root);
    }
}
fn settings() -> Settings {
    Settings {
        profile: "default".into(),
        create_profile: false,
        dictation: Some(Dictation {
            provider: crate::config::SpeechProvider::Api,
            speech: Endpoint {
                url: "https://speech.example.test/v1".into(),
                model: "whisper".into(),
            },
            cleanup: Cleanup::Raw,
        }),
        validation: Validation::Unverified,
        notifications: NotificationsChoice::default(),
    }
}
fn credentials() -> Credentials {
    Credentials {
        speech: Secret::new("test-private-key-73".into()).unwrap(),
        cleanup: Secret::default(),
        firebase_key: Secret::default(),
    }
}
fn draft() -> Draft {
    Draft {
        version: VERSION,
        base_revision: None,
        purpose: Purpose::Setup,
        checkpoint: Checkpoint::Speech,
        profile: "default".into(),
        create_profile: false,
        dictation: true,
        speech_local: false,
        local_model: String::new(),
        speech_url: "https://speech.example.test/v1".into(),
        speech_model: "whisper".into(),
        cleanup_model: String::new(),
        cleanup_mode: 2,
        speech_key_needed: true,
        clear_speech_key: false,
        notifications: NotificationsChoice::default(),
        firebase_key_needed: false,
    }
}
#[test]
fn xdg_resolution_is_absolute_and_does_not_read_legacy_paths() {
    let p = Paths::resolve(Some(Path::new("/home/test")), None, None).unwrap();
    assert_eq!(p.config, Path::new("/home/test/.config/karga"));
    assert_eq!(p.state, Path::new("/home/test/.local/state/karga"));
    let p = Paths::resolve(
        None,
        Some(Path::new("/x/config")),
        Some(Path::new("/y/state")),
    )
    .unwrap();
    assert_eq!(p.config, Path::new("/x/config/karga"));
    assert!(Paths::resolve(
        Some(Path::new("/home/test")),
        Some(Path::new("relative")),
        None
    )
    .is_err());
    assert!(Paths::sandbox(Path::new("relative")).is_err());
    assert!(Paths::resolve(None, None, None).is_err());
    assert!(Paths::resolve(Some(Path::new("/home/../other")), None, None).is_err());
}
#[test]
fn roundtrip_splits_credentials_and_preserves_private_permissions() {
    let f = Fixture::new();
    let s = Store::open(&f.paths).unwrap();
    let r = s.commit(None, settings(), &credentials()).unwrap();
    let saved = s.load().unwrap().unwrap();
    assert_eq!(saved.revision, r);
    assert_eq!(saved.settings, settings());
    assert_eq!(saved.credentials.speech.expose(), "test-private-key-73");
    assert!(!fs::read_to_string(f.paths.config.join("settings.json"))
        .unwrap()
        .contains("test-private-key"));
    for dir in [&f.paths.config, &f.paths.state] {
        assert_eq!(
            fs::metadata(dir).unwrap().permissions().mode() & 0o777,
            0o700
        );
        for entry in fs::read_dir(dir).unwrap() {
            assert_eq!(
                entry.unwrap().metadata().unwrap().permissions().mode() & 0o777,
                0o600
            );
        }
    }
}
#[test]
fn draft_roundtrip_has_no_credentials_and_stale_drafts_cannot_resume() {
    let f = Fixture::new();
    let s = Store::open(&f.paths).unwrap();
    let d = draft();
    s.save_draft(&d).unwrap();
    assert_eq!(s.load_draft().unwrap(), Some(d.clone()));
    s.commit(None, settings(), &credentials()).unwrap();
    assert_eq!(s.load_draft().unwrap(), None);
    s.state.write("draft.json", &encode(&d).unwrap()).unwrap();
    assert_eq!(s.load_draft().err(), Some(Error::StaleDraft));
}
#[test]
fn version_and_unknown_fields_fail_closed_without_overwrite() {
    let f = Fixture::new();
    let s = Store::open(&f.paths).unwrap();
    for (bytes, error) in [
        (
            b"{\"version\":999,\"new_secret\":\"do-not-echo-me\"}".as_slice(),
            Error::Version,
        ),
        (b"{bad-private-data", Error::Corrupt),
    ] {
        s.config.write("settings.json", bytes).unwrap();
        assert_eq!(s.load().err(), Some(error));
        assert_eq!(
            s.commit(None, settings(), &credentials()).err(),
            Some(error)
        );
        assert_eq!(
            s.config.read("settings.json").unwrap().unwrap().as_slice(),
            bytes
        );
        assert!(!error.to_string().contains("private-data"));
    }
    s.config.remove("settings.json").unwrap();
    let mut value = serde_json::to_value(draft()).unwrap();
    value["api_key"] = serde_json::json!("do-not-save");
    s.state
        .write("draft.json", &serde_json::to_vec(&value).unwrap())
        .unwrap();
    assert_eq!(s.load_draft().err(), Some(Error::Corrupt));
}
#[test]
fn manifest_cannot_escape_credentials_directory() {
    let f = Fixture::new();
    let s = Store::open(&f.paths).unwrap();
    let m = model::Manifest {
        version: VERSION,
        revision: "a".repeat(32),
        credentials_file: "../../victim".into(),
        settings: settings(),
    };
    s.config
        .write("settings.json", &encode(&m).unwrap())
        .unwrap();
    assert_eq!(s.load().err(), Some(Error::Corrupt));
}
#[test]
fn only_the_dedicated_profile_may_be_requested_as_new() {
    // The daily setup's dedicated profile is `karga`; a second identity's is its own (K67).
    assert!(model::creatable("karga", "karga"));
    assert!(model::creatable("karga-dev", "karga-dev"));
    assert!(!model::creatable("karga-dev", "karga"), "not the daily setup's to create");
    assert!(!model::creatable("karga", "karga-dev"), "an identity never requests the daily one");
    let f = Fixture::new();
    let s = Store::open(&f.paths).unwrap();
    // Without KARGA_HOME (as in these tests), a save that asks for another new profile is refused whole.
    let mut v = settings();
    v.create_profile = true;
    v.profile = "karga-dev".into();
    assert_eq!(
        s.commit(None, v, &credentials()).err(),
        Some(Error::InvalidProfile)
    );
    assert!(s.load().unwrap().is_none(), "nothing was saved");
    let mut v = settings();
    v.create_profile = true;
    v.profile = "karga".into();
    assert!(s.commit(None, v, &credentials()).is_ok());
}
#[test]
fn reconfigure_is_compare_and_swap_and_changes_only_requested_settings() {
    let f = Fixture::new();
    let s = Store::open(&f.paths).unwrap();
    let a = s.commit(None, settings(), &credentials()).unwrap();
    let mut changed = settings();
    changed.profile = "studio".into();
    let b = s.commit(Some(&a), changed.clone(), &credentials()).unwrap();
    assert_ne!(a, b);
    assert_eq!(s.load().unwrap().unwrap().settings, changed);
    assert_eq!(
        s.commit(Some(&a), settings(), &credentials()).err(),
        Some(Error::Conflict)
    );
    assert_eq!(s.load().unwrap().unwrap().revision, b);
    assert!(!f
        .paths
        .config
        .join(format!("credentials-{a}.json"))
        .exists());
}
#[test]
fn missing_credentials_and_permissive_files_are_not_repaired_or_overwritten() {
    let f = Fixture::new();
    let s = Store::open(&f.paths).unwrap();
    let r = s.commit(None, settings(), &credentials()).unwrap();
    let c = f.paths.config.join(format!("credentials-{r}.json"));
    fs::remove_file(&c).unwrap();
    assert_eq!(s.load().err(), Some(Error::Corrupt));
    assert!(s.commit(Some(&r), settings(), &credentials()).is_err());
    fs::write(&c, credentials().encode().unwrap().as_slice()).unwrap();
    fs::set_permissions(&c, fs::Permissions::from_mode(0o644)).unwrap();
    assert_eq!(s.load().err(), Some(Error::Permissions));
    assert_eq!(fs::metadata(c).unwrap().permissions().mode() & 0o777, 0o644);
}
#[test]
fn orphan_credentials_do_not_replace_a_committed_generation() {
    let f = Fixture::new();
    let s = Store::open(&f.paths).unwrap();
    let r = s.commit(None, settings(), &credentials()).unwrap();
    let orphan = format!("credentials-{}.json", new_revision().unwrap());
    s.config
        .write(&orphan, b"interrupted new transaction")
        .unwrap();
    assert_eq!(s.load().unwrap().unwrap().revision, r);
}
#[test]
fn all_credential_url_forms_are_rejected_and_errors_do_not_echo_values() {
    for url in [
        "https://alice:private-password@example.test/v1",
        "https://alice@example.test",
        "https://@example.test",
        "https:example.test",
        "https://example.test/?",
        "https://example.test/#",
        "https://example.test/v1?key=private-key",
        "https://example.test/#token",
        "https://alice%40example.test/",
        "https://example.test/%0a",
        "http://100.64.0.1/v1",
        "http://example.test",
        "file:///tmp/a",
        "https://example.test\\@evil.test",
        "https://example.test/ private",
    ] {
        let err = endpoint_url(url).unwrap_err();
        assert_eq!(err, Error::InvalidUrl);
        assert!(!err.to_string().contains("private-password"));
    }
    for url in [
        "https://example.test/v1",
        "http://localhost:8080/v1",
        "http://127.0.0.1:8080/v1",
        "http://[::1]:8080/v1",
    ] {
        assert!(endpoint_url(url).is_ok(), "{url}");
    }
}
#[test]
fn plaintext_keys_in_settings_are_rejected() {
    let f = Fixture::new();
    let s = Store::open(&f.paths).unwrap();
    let mut v = settings();
    v.dictation.as_mut().unwrap().speech.url = "https://example.test/test-private-key-73".into();
    assert_eq!(
        s.commit(None, v, &credentials()).err(),
        Some(Error::InvalidCredential)
    );
    assert!(s.load().unwrap().is_none());
}
#[test]
fn active_key_cannot_be_written_to_draft() {
    let f = Fixture::new();
    let s = Store::open(&f.paths).unwrap();
    let r = s.commit(None, settings(), &credentials()).unwrap();
    let mut d = draft();
    d.base_revision = Some(r);
    d.speech_model = "test-private-key-73".into();
    assert_eq!(s.save_draft(&d), Err(Error::InvalidCredential));
}
#[test]
fn simultaneous_sessions_are_excluded_and_locks_release_on_drop() {
    let f = Fixture::new();
    let a = Store::open(&f.paths).unwrap();
    assert!(matches!(Store::open(&f.paths), Err(Error::Busy)));
    drop(a);
    assert!(released(&f.paths));
}
#[test]
fn draft_and_config_can_use_the_same_xdg_root() {
    let f = Fixture::new();
    let paths = Paths {
        config: f.root.join("karga"),
        state: f.root.join("karga"),
    };
    assert!(Store::open(&paths).is_ok());
}
#[test]
fn different_server_secrets_are_independent_and_never_enter_settings() {
    let f = Fixture::new();
    let s = Store::open(&f.paths).unwrap();
    let mut value = settings();
    value.dictation.as_mut().unwrap().cleanup = Cleanup::DifferentServer {
        endpoint: Endpoint {
            url: "https://cleanup.example.test/v1".into(),
            model: "refiner".into(),
        },
    };
    let keys = Credentials {
        speech: Secret::new("speech-private-key".into()).unwrap(),
        cleanup: Secret::new("cleanup-private-key".into()).unwrap(),
        firebase_key: Secret::default(),
    };
    s.commit(None, value.clone(), &keys).unwrap();
    let loaded = s.load().unwrap().unwrap();
    assert_eq!(loaded.settings, value);
    assert_eq!(loaded.credentials.cleanup.expose(), "cleanup-private-key");
    let manifest = fs::read_to_string(f.paths.config.join("settings.json")).unwrap();
    assert!(!manifest.contains("private-key"));
}
#[test]
fn future_drafts_and_unknown_credential_fields_fail_closed() {
    let f = Fixture::new();
    let s = Store::open(&f.paths).unwrap();
    s.state
        .write("draft.json", b"{\"version\":999,\"future\":true}")
        .unwrap();
    assert_eq!(s.load_draft().err(), Some(Error::Version));
    let r = s.commit(None, settings(), &credentials()).unwrap();
    s.config
        .write(
            &format!("credentials-{r}.json"),
            b"{\"speech\":\"synthetic-secret\",\"cleanup\":\"\",\"unexpected\":true}",
        )
        .unwrap();
    assert_eq!(s.load().err(), Some(Error::Corrupt));
}
#[test]
fn disabled_dictation_cannot_retain_obsolete_credentials() {
    let f = Fixture::new();
    let s = Store::open(&f.paths).unwrap();
    let mut v = settings();
    v.dictation = None;
    assert_eq!(
        s.commit(None, v.clone(), &credentials()).err(),
        Some(Error::InvalidCredential)
    );
    assert!(s.commit(None, v, &Credentials::default()).is_ok());
}

#[test]
fn documents_from_before_notification_choices_load_as_off() {
    use crate::config::NotificationMode::Off;
    // A settings document, a credentials file and a draft exactly as written
    // before the notification choice existed.
    let strip = |mut v: serde_json::Value, keys: &[&str]| {
        for k in keys {
            v.as_object_mut().unwrap().remove(*k);
        }
        v
    };
    let old: Settings = serde_json::from_value(strip(
        serde_json::to_value(settings()).unwrap(),
        &["notifications"],
    ))
    .unwrap();
    assert_eq!(old.notifications, NotificationsChoice::default());
    assert_eq!(old.notifications.mode, Off);
    let old: Credentials = serde_json::from_value(strip(
        serde_json::to_value(credentials()).unwrap(),
        &["firebase_key"],
    ))
    .unwrap();
    assert!(old.firebase_key.expose().is_empty());
    let old: Draft = serde_json::from_value(strip(
        serde_json::to_value(draft()).unwrap(),
        &["notifications", "firebase_key_needed"],
    ))
    .unwrap();
    assert_eq!(old.notifications, NotificationsChoice::default());
    assert!(!old.firebase_key_needed);
}
#[test]
fn instant_needs_a_firebase_key_and_every_other_mode_refuses_one() {
    use crate::config::NotificationMode::{Instant, Off, Time};
    let f = Fixture::new();
    let s = Store::open(&f.paths).unwrap();
    let key = "firebase-private-key-31";
    let with_key = Credentials {
        firebase_key: Secret::new(key.into()).unwrap(),
        ..credentials()
    };
    let mut instant = settings();
    instant.notifications.mode = Instant;
    assert_eq!(
        s.commit(None, instant.clone(), &credentials()).err(),
        Some(Error::InvalidCredential)
    );
    assert!(s.load().unwrap().is_none());
    let revision = s.commit(None, instant, &with_key).unwrap();
    let loaded = s.load().unwrap().unwrap();
    assert_eq!(loaded.settings.notifications.mode, Instant);
    assert_eq!(loaded.credentials.firebase_key.expose(), key);
    // The key is in the credentials file only: never in the settings document.
    let text = fs::read_to_string(f.paths.config.join("settings.json")).unwrap();
    assert!(!text.contains(key));
    for mode in [Off, Time] {
        let mut other = settings();
        other.notifications.mode = mode;
        assert_eq!(
            s.commit(Some(&revision), other, &with_key).err(),
            Some(Error::InvalidCredential)
        );
    }
    assert_eq!(s.load().unwrap().unwrap().revision, revision);
}
#[test]
fn the_firebase_key_is_never_accepted_inside_settings_or_a_draft() {
    use crate::config::NotificationMode::Instant;
    let f = Fixture::new();
    let s = Store::open(&f.paths).unwrap();
    let key = "firebase-private-key-32";
    let with_key = Credentials {
        firebase_key: Secret::new(key.into()).unwrap(),
        ..credentials()
    };
    let mut v = settings();
    v.notifications.mode = Instant;
    v.profile = key.into();
    assert_eq!(
        s.commit(None, v, &with_key).err(),
        Some(Error::InvalidCredential)
    );
    let mut v = settings();
    v.notifications.mode = Instant;
    let revision = s.commit(None, v, &with_key).unwrap();
    let mut d = draft();
    d.base_revision = Some(revision);
    d.speech_model = key.into();
    assert_eq!(s.save_draft(&d), Err(Error::InvalidCredential));
}
#[test]
fn time_based_accepts_only_15_30_and_60_minutes() {
    use crate::config::NotificationMode::{Instant, Off, Time};
    for minutes in [15u32, 30, 60] {
        assert_eq!(
            NotificationsChoice {
                mode: Time,
                interval_minutes: minutes
            }
            .validate(),
            Ok(())
        );
    }
    for minutes in [0u32, 14, 20, 45, 61, u32::MAX] {
        assert_eq!(
            NotificationsChoice {
                mode: Time,
                interval_minutes: minutes
            }
            .validate(),
            Err(Error::Corrupt)
        );
    }
    // Off and Instant do not read the interval.
    for mode in [Off, Instant] {
        assert_eq!(
            NotificationsChoice {
                mode,
                interval_minutes: 20
            }
            .validate(),
            Ok(())
        );
    }
}
