//! Pure setup state. Effects are interpreted outside the UI; preview cannot install.
pub mod backend;
pub mod session;
pub mod upload;
use crate::settings::Purpose;
use std::fmt;
use zeroize::{Zeroize, Zeroizing};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Step {
    Welcome,
    Resume,
    Existing,
    Modules,
    Profile,
    NewProfile,
    Network,
    /// "How should Karga turn speech into text?" (K51): this computer or an API.
    SpeechSource,
    /// The requirements check for local karga-whisper, then install or fall back.
    SpeechLocal,
    Speech,
    Cleanup,
    Notifications,
    NotificationsTime,
    NotificationsInstant,
    /// Rerun "Manage notifications": the active mode's actions (F22, F23.06).
    NotificationsManage,
    /// "Remove the Firebase key?" (F22.09).
    NotificationsRemove,
    /// "Which phone should get the test?" (F22.06).
    NotificationsPhone,
    /// "Check the selected phone" (F22.07).
    NotificationsTest,
    /// "Check interval selected" (F23.03).
    NotificationsInterval,
    Review,
    PairPhone,
    Quit,
    Uninstall,
    Finished,
}

/// Whether a phone is paired straight after setup installs the services (first live setup only).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PairChoice {
    Now,
    Later,
}
/// Instant only: how far the Instant screens have come.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum InstantStage {
    /// "Instant notifications · step 1 of 2": what Instant needs.
    Intro,
    /// Step 2 of 2's first way: a one-time link another device sends the key through.
    Upload,
    /// "step 2 of 2": the guide and the key field.
    Guide,
    /// The key is being checked with Google. Nothing is sent to a phone.
    Checking,
    /// "Key verified · project …". Staged until Install.
    Verified,
    /// The check stopped. Which refusal decides the screen (F21).
    Refused(crate::notifications::Refusal),
    /// A checked key belongs to another project than the committed one.
    ProjectChange,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Scenario {
    Ready,
    HermesMissing,
    HermesStopped,
    HermesAuth,
    /// Hermes refused because folders on its path can be written by other users. Karga can fix the ones this user owns.
    HermesFolders,
    HermesOld,
    TailscaleOffline,
    /// Step 2 of 2 with its example link.
    KeyUpload,
}
impl Scenario {
    pub fn parse(s: &str) -> Option<Self> {
        Some(match s {
            "ready" => Self::Ready,
            "hermes-missing" => Self::HermesMissing,
            "hermes-stopped" => Self::HermesStopped,
            "hermes-auth" => Self::HermesAuth,
            "hermes-folders" => Self::HermesFolders,
            "hermes-old" => Self::HermesOld,
            "tailscale-offline" => Self::TailscaleOffline,
            "key-upload" => Self::KeyUpload,
            _ => return None,
        })
    }
    pub fn error(self) -> Option<&'static str> {
        match self {
            Self::Ready => None,
            Self::HermesMissing => Some("Hermes not found"),
            Self::HermesStopped => Some("Hermes isn't running"),
            Self::HermesAuth => Some("Hermes rejected the connection"),
            Self::HermesFolders => Some("Hermes folders can be changed by other users"),
            Self::HermesOld => Some("Update Hermes to continue"),
            Self::TailscaleOffline => Some("Tailscale is offline"),
            Self::KeyUpload => None,
        }
    }
}

/// Instant only: the one-time link another device sends the key through, shown on step 2 of 2.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum KeyUpload {
    /// No link; the screen is not waiting on one.
    Off,
    /// A live setup is making its link.
    Linking,
    /// The link to open on the other device. It closes at `until`, and with its screen.
    Waiting {
        /// What the other device opens.
        url: String,
        /// When the link closes by itself.
        until: std::time::Instant,
    },
    /// Ten minutes passed without a key.
    Expired,
}

/// Deliberately no Debug/Serialize: secret input must not enter logs or drafts.
pub struct Input {
    text: String,
    cursor: usize,
    secret: bool,
    /// The most characters this field holds.
    limit: usize,
}
impl Default for Input {
    fn default() -> Self {
        Self::new("", false)
    }
}
impl Input {
    pub fn new(value: &str, secret: bool) -> Self {
        Self::limited(value, secret, 2048)
    }
    /// A field with its own limit. A Firebase key file is longer than a URL.
    pub fn limited(value: &str, secret: bool, limit: usize) -> Self {
        let text: String = value.chars().take(limit).collect();
        let cursor = text.chars().count();
        Self {
            text,
            cursor,
            secret,
            limit,
        }
    }
    pub fn value(&self) -> &str {
        &self.text
    }
    pub fn cursor(&self) -> usize {
        self.cursor
    }
    pub fn displayed(&self) -> String {
        if self.secret {
            "•".repeat(self.text.chars().count())
        } else {
            self.text.clone()
        }
    }
    pub fn insert(&mut self, text: &str) {
        let remaining = self.limit.saturating_sub(self.text.chars().count());
        let text: String = text
            .chars()
            .filter(|c| {
                !c.is_control() && !matches!(*c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
            })
            .take(remaining)
            .collect();
        let text = Zeroizing::new(text);
        let index = self.byte_at(self.cursor);
        self.text.insert_str(index, &text);
        self.cursor += text.chars().count();
    }
    fn byte_at(&self, pos: usize) -> usize {
        self.text
            .char_indices()
            .nth(pos)
            .map(|(i, _)| i)
            .unwrap_or(self.text.len())
    }
    pub fn backspace(&mut self) {
        if self.cursor > 0 {
            let end = self.byte_at(self.cursor);
            self.cursor -= 1;
            let start = self.byte_at(self.cursor);
            self.text.replace_range(start..end, "");
        }
    }
    pub fn delete(&mut self) {
        if self.cursor < self.text.chars().count() {
            let start = self.byte_at(self.cursor);
            let end = self.byte_at(self.cursor + 1);
            self.text.replace_range(start..end, "");
        }
    }
    pub fn left(&mut self) {
        self.cursor = self.cursor.saturating_sub(1);
    }
    pub fn right(&mut self) {
        self.cursor = (self.cursor + 1).min(self.text.chars().count());
    }
    pub fn home(&mut self) {
        self.cursor = 0;
    }
    pub fn end(&mut self) {
        self.cursor = self.text.chars().count();
    }
}

impl Drop for Input {
    fn drop(&mut self) {
        if self.secret {
            self.text.zeroize();
        }
    }
}

pub enum Event {
    ClearSavedKey,
    Up,
    Down,
    Tab,
    BackTab,
    Enter,
    Escape,
    Space,
    Interrupt,
    Insert(String),
    Backspace,
    Delete,
    Left,
    Right,
    Home,
    End,
    /// `profiles`: `(name, served)` from live discovery; `None` for fixtures.
    Checked {
        revision: u64,
        outcome: Scenario,
        profiles: Option<Vec<(String, bool)>>,
        detail: Option<String>,
    },
    /// Result of the explicit `karga` profile creation; the error is a fixed safe message.
    ProfileCreated(Result<(), String>),
    /// Live only: the Tailscale state read for the Network step.
    NetworkChecked {
        revision: u64,
        state: crate::tailnet::Tailnet,
    },
    /// The Firebase key check's answer. `Ok` carries the key as minified JSON
    /// (a secret, which is why this enum has no `Debug`); `fixture` when
    /// Google was not asked.
    FirebaseKeyChecked {
        revision: u64,
        result:
            std::result::Result<crate::notifications::KeyVerified, crate::notifications::Refusal>,
        fixture: bool,
    },
    /// Live only: the one-time link for the key, or `None` when this computer has no Tailscale address.
    KeyUploadLink {
        revision: u64,
        url: Option<String>,
    },
    /// The key another device sent through the link (minified JSON, a secret), or why the link closed without one.
    KeyUploaded {
        revision: u64,
        result: Result<Zeroizing<String>, upload::Refused>,
    },
    /// "Send a test notification"'s answer. `fixture` when nothing was sent
    /// (a preview or a sandbox).
    TestSent {
        revision: u64,
        outcome: crate::fcm::TestOutcome,
        fixture: bool,
    },
}
#[derive(Debug, PartialEq, Eq)]
pub enum Effect {
    CheckPrerequisites {
        revision: u64,
    },
    /// Live only: remove write access for other users from the folders this user owns, then check again.
    RepairFolders {
        revision: u64,
    },
    /// Live only: read Tailscale for the Network step.
    CheckNetwork {
        revision: u64,
    },
    /// Live only: check the Firebase key with Google. The key stays in the
    /// form's field; this carries only the revision.
    CheckFirebaseKey {
        revision: u64,
    },
    /// Live only: pair another phone, after this screen closes.
    PairPhone,
    /// Live only: remove Karga from this computer, after this screen closes.
    Uninstall,
    CancelChecks,
    /// Rerun "Manage notifications": open that area, everything else kept.
    ManageNotifications,
    /// Live only: check the key this server is committed with, once more.
    CheckCommittedKey {
        revision: u64,
    },
    /// Live only: one test wake-up signal to `phones[device]`.
    SendTest {
        revision: u64,
        device: usize,
    },
    /// Live only, after explicit confirmation. Never cancellable once started.
    CreateProfile,
    ResumeDraft,
    StartOver,
    EditExisting {
        dictation: bool,
    },
    SaveDraft,
    SaveSettings,
    Exit,
}

/// The most characters the key field holds: a Firebase key file is longer
/// than the other fields allow, and this is also the store's limit for a key.
pub(super) const KEY_FIELD_LIMIT: usize = 4096;

/// The rows of Modules that take the focus, in the order ↑/↓ walks them and as
/// they are drawn. Core bridge is required and takes no focus.
pub const MODULE_DICTATION: usize = 0;
pub const MODULE_NOTIFICATIONS: usize = 1;
pub const MODULE_CONTINUE: usize = 2;
const MODULE_ROWS: usize = 3;

pub struct Setup {
    pub step: Step,
    pub selection: usize,
    pub dictation: bool,
    /// Dictation runs on this computer with karga-whisper (K51) instead of an API.
    pub speech_local: bool,
    /// The local model chosen on SpeechLocal (`dictation::local::MODELS` id).
    pub local_model: String,
    /// The dictation steps were opened from Modules (Enter or Space on Dictation), so finishing them returns
    /// there, as Notifications does (V, 2026-11-25: one behaviour for every module).
    pub speech_return: bool,
    /// Dictation has been configured in this run (or saved before), so the walk-through does not ask again.
    pub speech_set: bool,
    /// Local models whose files are already on this computer (read with the requirements check).
    pub downloaded: Vec<String>,
    /// What the local requirements check read; set when SpeechLocal opens.
    pub system: Option<crate::dictation::local::SystemReport>,
    pub profile: String,
    pub cleanup: usize,
    pub fields: [Input; 3],
    pub cleanup_model: Input,
    pub scenario: Scenario,
    pub pending: bool,
    pub persistent: bool,
    pub purpose: Purpose,
    pub create_profile: bool,
    pub speech_key_needed: bool,
    pub clear_speech_key: bool,
    pub saved_key_available: bool,
    pub cleanup_editing: bool,
    pub notice: Option<String>,
    /// Real Hermes discovery (`karga setup`); false for fixtures.
    pub live: bool,
    /// Profile list has been read (always true for fixtures).
    pub loaded: bool,
    pub profiles: Vec<(String, bool)>,
    pub creating: bool,
    pub detail: Option<String>,
    revision: u64,
    previous: Step,
    /// Tailscale state for the Network step; `Unchecked` until a live read has run.
    pub network: crate::tailnet::Tailnet,
    network_revision: u64,
    network_pending: bool,
    /// Live only: the Karga server and dashboard services are running (read when setup opens).
    pub services_running: bool,
    /// Pair a phone now, or leave it for `karga pair` (first live setup only).
    pub pair: PairChoice,
    /// Notifications as staged in this session: committed only on save.
    pub notifications: crate::settings::NotificationsChoice,
    /// What is committed on this server (Off when nothing is saved yet).
    pub committed: crate::settings::NotificationsChoice,
    /// The project of the committed Instant key, on a rerun.
    pub committed_project: Option<String>,
    /// Instant only: the key file's path or its JSON, as typed or dropped.
    /// Secret: never in a draft, a log or a `Debug` output.
    pub key_input: Input,
    pub instant: InstantStage,
    /// Instant only: the one-time link another device sends the key through (step 2 of 2).
    pub upload: KeyUpload,
    /// Why the last file sent through the link was not taken.
    pub upload_note: Option<String>,
    /// The file a key was read from, when it came from one: what the delete offer names.
    pub key_source: Option<std::path::PathBuf>,
    /// Chosen at "Key checked". Carried out only after the install saved a checked copy.
    pub delete_key_source: bool,
    /// The project a staged key was checked for; empty until then.
    pub key_project: String,
    /// Whether the staged key was checked with Google (false for a fixture).
    pub key_verified: bool,
    /// Instant only: choosing Off while a mode is committed asks first.
    pub confirm_off: bool,
    /// A checked key as minified JSON, held until save. Secret.
    key_json: Zeroizing<String>,
    key_revision: u64,
    key_pending: bool,
    upload_revision: u64,
    /// Rerun: the wizard was entered through "Manage notifications".
    pub manage: bool,
    /// This server can send Instant notifications now (read from its files
    /// when the wizard opens).
    pub instant_ready: bool,
    /// Paired phones that registered for notifications: `(name, fingerprint)`.
    pub phones: Vec<(String, String)>,
    /// The phone a test goes to, by name.
    pub test_phone: String,
    /// The test's answer; `None` while it is being sent.
    pub test_outcome: Option<crate::fcm::TestOutcome>,
    /// The answer came from a fixture: nothing was sent.
    pub test_fixture: bool,
    test_revision: u64,
    test_pending: bool,
}
impl fmt::Debug for Setup {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Setup")
            .field("step", &self.step)
            .field("revision", &self.revision)
            .finish_non_exhaustive()
    }
}
impl Setup {
    /// Real discovery: nothing is assumed until Hermes answers.
    pub fn live() -> Self {
        let mut s = Self::preview(Scenario::Ready);
        s.live = true;
        s.loaded = false;
        s.profiles.clear();
        s
    }
    pub fn can_create(&self) -> bool {
        !self.profiles.iter().any(|p| p.0 == crate::identity::dedicated_profile())
    }
    /// True when the adapter should start a read-only discovery now.
    pub fn needs_check(&self) -> bool {
        self.live
            && !self.pending
            && !self.loaded
            && !self.creating
            && self.scenario.error().is_none()
            && matches!(self.step, Step::Welcome | Step::Profile)
    }
    /// Preflight choices. The fix is offered only where this session can change files (live setup).
    pub fn welcome_choices(&self) -> Vec<&'static str> {
        match (self.live, self.scenario == Scenario::HermesFolders) {
            (true, true) => vec!["Fix folder permissions", "Check again", "Quit setup"],
            (true, false) => vec!["Check again", "Quit setup"],
            (false, _) => vec!["Check again", "Quit preview"],
        }
    }
    /// True when the Network step needs a live Tailscale read that has not started.
    pub fn needs_network_check(&self) -> bool {
        self.live
            && self.step == Step::Network
            && !self.network_pending
            && self.network == crate::tailnet::Tailnet::Unchecked
    }
    pub fn begin_network_check(&mut self) -> Effect {
        self.network_revision += 1;
        self.network_pending = true;
        Effect::CheckNetwork {
            revision: self.network_revision,
        }
    }
    /// Network step choices. Live setup continues only when this server is on the tailnet.
    pub fn network_choices(&self) -> Vec<&'static str> {
        match (self.live, &self.network) {
            (false, _) | (true, crate::tailnet::Tailnet::Connected { .. }) => vec!["Continue"],
            (true, _) => vec!["Check again", "Quit setup"],
        }
    }
    pub fn begin_check(&mut self) -> Effect {
        self.revision += 1;
        self.pending = true;
        Effect::CheckPrerequisites {
            revision: self.revision,
        }
    }
    pub fn preview(scenario: Scenario) -> Self {
        let mut s = Self {
            step: Step::Welcome,
            selection: 0,
            dictation: true,
            speech_local: false,
            local_model: crate::dictation::local::MODEL.into(),
            speech_return: false,
            speech_set: false,
            downloaded: vec![],
            system: None,
            profile: "default".into(),
            cleanup: 0,
            fields: [
                Input::new("http://127.0.0.1:8000/v1", false),
                Input::new("whisper-large-v3-turbo", false),
                Input::new("", true),
            ],
            cleanup_model: Input::new("qwen3-8b-instruct", false),
            scenario,
            pending: false,
            persistent: false,
            purpose: Purpose::Setup,
            create_profile: false,
            speech_key_needed: false,
            clear_speech_key: false,
            saved_key_available: false,
            cleanup_editing: false,
            notice: None,
            live: false,
            loaded: true,
            profiles: ["default", "work", "research"]
                .iter()
                .map(|n| (n.to_string(), true))
                .collect(),
            creating: false,
            // A preview of a refused check shows its rows, as a preview shows fixture profiles.
            detail: (scenario == Scenario::HermesAuth).then(backend::preview_refusal),
            revision: 0,
            previous: Step::Welcome,
            network: crate::tailnet::Tailnet::Unchecked,
            network_revision: 0,
            network_pending: false,
            services_running: false,
            // Only the first setup's pair page asks to pair; a rerun never reaches that page.
            pair: PairChoice::Later,
            notifications: crate::settings::NotificationsChoice::default(),
            committed: crate::settings::NotificationsChoice::default(),
            committed_project: None,
            key_input: Input::limited("", true, KEY_FIELD_LIMIT),
            instant: InstantStage::Intro,
            upload: KeyUpload::Off,
            upload_note: None,
            key_source: None,
            delete_key_source: false,
            key_project: String::new(),
            key_verified: false,
            confirm_off: false,
            key_json: Zeroizing::new(String::new()),
            key_revision: 0,
            key_pending: false,
            upload_revision: 0,
            manage: false,
            instant_ready: false,
            phones: Vec::new(),
            test_phone: String::new(),
            test_outcome: None,
            test_fixture: false,
            test_revision: 0,
            test_pending: false,
        };
        if scenario == Scenario::KeyUpload {
            // Step 2 of 2 with its example link; nothing listens on it.
            s.step = Step::NotificationsInstant;
            s.instant = InstantStage::Upload;
            s.upload = KeyUpload::Waiting {
                url: upload::PREVIEW_URL.into(),
                until: std::time::Instant::now() + upload::LIFETIME,
            };
        }
        s
    }
    fn go(&mut self, step: Step) {
        self.step = step;
        self.selection = match step {
            // Continue setup keeps the default focus; ↑ reaches Notifications, then Dictation.
            Step::Modules => MODULE_CONTINUE,
            Step::Notifications if self.confirm_off => 0,
            Step::Notifications => match self.notifications.mode {
                crate::config::NotificationMode::Instant => 0,
                crate::config::NotificationMode::Time => 1,
                crate::config::NotificationMode::Off => 2,
            },
            Step::NotificationsTime => match self.notifications.interval_minutes {
                30 => 1,
                60 => 2,
                _ => 0,
            },
            Step::NotificationsInstant => 0,
            Step::Cleanup => self.cleanup.min(2),
            Step::Profile => self
                .profiles
                .iter()
                .position(|p| p.0 == self.profile)
                .unwrap_or(if self.live { 0 } else { self.profiles.len() }),
            _ => 0,
        };
        self.cleanup_editing = false;
        self.notice = None;
        if step == Step::Modules {
            // A change made under "Manage notifications" is staged like any other.
            self.manage = false;
        }
        if step != Step::Notifications {
            self.confirm_off = false;
        }
        if step == Step::Network {
            // Every visit reads Tailscale again; a result still in flight from an earlier visit is ignored.
            self.network = crate::tailnet::Tailnet::Unchecked;
            self.network_pending = false;
            self.network_revision += 1;
        }
    }
    /// The key field's text, to hand to the check. Secret.
    pub fn key_text(&self) -> Zeroizing<String> {
        Zeroizing::new(self.key_input.value().to_string())
    }
    /// A key checked in this session, as minified JSON. Empty until one was.
    pub fn staged_key(&self) -> &str {
        &self.key_json
    }
    /// Forgets a key entered in this session. The committed key is not touched.
    fn discard_staged_key(&mut self) {
        // A link under way closes with the key it was for.
        self.upload = KeyUpload::Off;
        self.upload_note = None;
        self.upload_revision += 1;
        self.key_json.zeroize();
        self.key_input = Input::limited("", true, KEY_FIELD_LIMIT);
        self.key_project.clear();
        self.key_verified = false;
    }
    /// Instant becomes the staged mode once a key was checked for it.
    /// Instant chosen again where this server already runs it with a checked key, and no
    /// other key is under way: the committed key stands, so no key screen is needed.
    fn keeping_instant_ready(&self) -> bool {
        self.instant_ready
            && self.committed.mode == crate::config::NotificationMode::Instant
            && self.committed_project.is_some()
            && self.key_json.is_empty()
            && !matches!(
                self.instant,
                InstantStage::Upload
                    | InstantStage::Guide
                    | InstantStage::Checking
                    | InstantStage::Refused(_)
                    | InstantStage::ProjectChange
            )
    }

    fn stage_instant(&mut self) {
        if self.key_json.is_empty() {
            self.instant = InstantStage::Guide;
            return;
        }
        self.notifications = crate::settings::NotificationsChoice {
            mode: crate::config::NotificationMode::Instant,
            interval_minutes: crate::settings::NotificationsChoice::default().interval_minutes,
        };
        self.go(Step::Modules);
    }
    pub fn choices(&self) -> usize {
        match self.step {
            Step::Welcome if self.scenario.error().is_some() => self.welcome_choices().len(),
            Step::Network => self.network_choices().len(),
            Step::Profile if !self.loaded => 2,
            Step::Profile => self.profiles.len() + usize::from(self.can_create()),
            Step::Existing => 5,
            Step::Uninstall => 2,
            Step::PairPhone => 2,
            Step::Resume => 2,
            Step::NewProfile | Step::Review | Step::Quit => 2,
            Step::Speech | Step::Cleanup => 3,
            Step::SpeechSource => 2,
            // every model this computer can run, then "Use a speech API instead"; or the two fallbacks
            Step::SpeechLocal => match &self.system {
                Some(r) if r.passes() => r.fitting().len() + 1,
                _ => 2,
            },
            Step::Modules => MODULE_ROWS,
            Step::NotificationsManage if self.committed.mode == crate::config::NotificationMode::Time => 2,
            Step::NotificationsRemove => 2,
            Step::NotificationsPhone => self.phones.len().max(1),
            Step::Notifications if self.confirm_off => 2,
            Step::Notifications | Step::NotificationsTime => 3,
            Step::NotificationsInstant => match self.instant {
                InstantStage::ProjectChange => 2,
                // The field, or a key sent from another device.
                InstantStage::Guide => 2,
                // "Key checked" offers to delete the file the key came from.
                InstantStage::Verified if self.key_source.is_some() => 2,
                InstantStage::Upload => match &self.upload {
                    KeyUpload::Expired => 2,
                    _ => 1,
                },
                _ => 1,
            },
            _ => 1,
        }
    }
    pub fn input(&self) -> Option<&Input> {
        match self.step {
            Step::NotificationsInstant
                if self.instant == InstantStage::Guide && self.selection == 0 =>
            {
                Some(&self.key_input)
            }
            Step::Speech => self.fields.get(self.selection),
            Step::Cleanup if self.cleanup_editing && self.selection != 2 => {
                Some(&self.cleanup_model)
            }
            _ => None,
        }
    }
    fn input_mut(&mut self) -> Option<&mut Input> {
        match self.step {
            Step::NotificationsInstant
                if self.instant == InstantStage::Guide && self.selection == 0 =>
            {
                Some(&mut self.key_input)
            }
            Step::Speech => self.fields.get_mut(self.selection),
            Step::Cleanup if self.cleanup_editing && self.selection != 2 => {
                Some(&mut self.cleanup_model)
            }
            _ => None,
        }
    }
    /// Where the notification screens go back to on a rerun.
    fn manage_home(&self) -> Step {
        if self.committed.mode == crate::config::NotificationMode::Off {
            Step::Existing
        } else {
            Step::NotificationsManage
        }
    }
    /// A letter pressed on "Manage notifications" (F22.04–05). A letter the
    /// screen does not show, or shows dimmed, does nothing.
    fn manage_key(&mut self, text: &str) -> Vec<Effect> {
        let [key] = text.as_bytes() else {
            return vec![];
        };
        if self.committed.mode != crate::config::NotificationMode::Instant {
            return vec![];
        }
        match key {
            b'm' => {
                // Start from what is committed; nothing is staged until a mode is chosen.
                self.discard_staged_key();
                self.notifications = self.committed;
                self.go(Step::Notifications);
            }
            b'r' => {
                // A new key, sent from another device or taken from a file;
                // the committed key stands until Install.
                self.open_key_upload();
                self.go(Step::NotificationsInstant);
            }
            b'x' => self.go(Step::NotificationsRemove),
            b'c' if !self.instant_ready => {
                // The committed key, checked with Google again.
                self.key_revision += 1;
                self.key_pending = true;
                self.instant = InstantStage::Checking;
                self.go(Step::NotificationsInstant);
                return vec![Effect::CheckCommittedKey {
                    revision: self.key_revision,
                }];
            }
            b't' if self.instant_ready && !self.phones.is_empty() => {
                self.go(Step::NotificationsPhone)
            }
            _ => {}
        }
        vec![]
    }
    /// Space on Modules flips the focused row. Core bridge is required, and
    /// "Continue setup" has nothing to flip.
    fn toggle_module(&mut self) {
        match self.selection {
            // like Notifications: turning on opens its choices, turning off is immediate
            MODULE_DICTATION if self.dictation => {
                self.dictation = false;
                self.speech_set = false;
            }
            MODULE_DICTATION => self.open_speech(),
            MODULE_NOTIFICATIONS => self.toggle_notifications(),
            _ => {}
        }
    }
    /// Notifications flip between off and a mode. Turning on needs a mode, so
    /// the picker opens on the committed one, or the first. Nothing committed:
    /// off at once. A committed mode asks first.
    fn toggle_notifications(&mut self) {
        use crate::config::NotificationMode::{Off, Time};
        if self.notifications.mode == Off {
            self.go(Step::Notifications);
            self.selection = match self.committed.mode {
                Time => 1,
                _ => 0,
            };
        } else if self.committed.mode == Off {
            self.discard_staged_key();
            self.notifications = crate::settings::NotificationsChoice::default();
        } else {
            self.confirm_off = true;
            self.go(Step::Notifications);
        }
    }
    /// The dictation steps, from Modules: they return there when done.
    fn open_speech(&mut self) {
        self.dictation = true;
        self.speech_return = true;
        self.go(Step::SpeechSource);
        if self.speech_local {
            self.selection = 0;
        } else if self.speech_set {
            self.selection = 1;
        }
    }
    /// The dictation steps are done: back to Modules when they were opened there, else on to Review.
    fn finish_speech(&mut self) {
        self.speech_set = self.dictation;
        if std::mem::take(&mut self.speech_return) {
            self.go(Step::Modules);
            self.selection = MODULE_DICTATION;
        } else {
            self.go(Step::Review);
        }
    }
    /// Enter on Modules opens a module's choices (Dictation and Notifications alike), and on "Continue setup"
    /// the next screen of this setup.
    fn enter_module(&mut self) {
        match self.selection {
            MODULE_DICTATION => self.open_speech(),
            MODULE_NOTIFICATIONS => self.go(Step::Notifications),
            _ => self.go(if self.purpose == Purpose::Dictation {
                if self.dictation && !self.speech_set {
                    Step::SpeechSource
                } else {
                    Step::Review
                }
            } else if self.purpose == Purpose::Notifications {
                // Only notifications are being changed: nothing else to walk through.
                Step::Review
            } else {
                Step::Profile
            }),
        }
    }
    fn cancel_checks(&mut self) -> Vec<Effect> {
        if self.pending {
            self.pending = false;
            self.revision += 1;
            vec![Effect::CancelChecks]
        } else {
            vec![]
        }
    }
    pub fn update(&mut self, event: Event) -> Vec<Effect> {
        if let Event::Checked {
            revision,
            outcome,
            profiles,
            detail,
        } = event
        {
            if revision == self.revision && self.pending {
                self.pending = false;
                self.scenario = outcome;
                self.detail = detail;
                if let Some(profiles) = profiles {
                    self.profiles = profiles;
                    self.loaded = true;
                    if self.step == Step::Profile {
                        self.selection = self
                            .profiles
                            .iter()
                            .position(|p| p.0 == self.profile)
                            .unwrap_or(0);
                    }
                }
            }
            return vec![];
        }
        if let Event::NetworkChecked { revision, state } = event {
            if revision == self.network_revision && self.network_pending {
                self.network_pending = false;
                self.network = state;
            }
            return vec![];
        }
        if let Event::KeyUploadLink { revision, url } = event {
            if revision == self.upload_revision && self.instant == InstantStage::Upload {
                match url {
                    Some(url) => {
                        self.upload = KeyUpload::Waiting {
                            url,
                            until: std::time::Instant::now() + upload::LIFETIME,
                        }
                    }
                    // No Tailscale address on this computer: a file on it is the way.
                    None => {
                        self.upload = KeyUpload::Off;
                        self.upload_revision += 1;
                        self.instant = InstantStage::Guide;
                        self.notice = Some(
                            "This computer is not on Tailscale, so there is no link to open. Use a key file on this computer."
                                .into(),
                        );
                    }
                }
            }
            return vec![];
        }
        if let Event::KeyUploaded { revision, result } = event {
            if revision != self.upload_revision || self.instant != InstantStage::Upload {
                return vec![];
            }
            match result {
                Ok(key) => {
                    self.upload = KeyUpload::Off;
                    self.upload_note = None;
                    self.key_input = Input::limited(key.as_str(), true, KEY_FIELD_LIMIT);
                    self.key_revision += 1;
                    self.key_pending = true;
                    self.instant = InstantStage::Checking;
                    self.notice = None;
                    return vec![Effect::CheckFirebaseKey {
                        revision: self.key_revision,
                    }];
                }
                Err(upload::Refused::Expired) => {
                    self.upload = KeyUpload::Expired;
                    self.upload_note = None;
                    self.selection = 0;
                }
                Err(refused) => self.upload_note = Some(refused.line().to_string()),
            }
            return vec![];
        }

        if let Event::FirebaseKeyChecked {
            revision,
            result,
            fixture,
        } = event
        {
            if revision != self.key_revision || !self.key_pending {
                return vec![];
            }
            self.key_pending = false;
            match result {
                Ok(found) => {
                    self.key_verified = !fixture;
                    // A key read from a file: that file is what the delete offer names.
                    let typed = self.key_input.value().trim();
                    self.key_source = (!typed.is_empty() && !typed.starts_with('{'))
                        .then(|| std::path::PathBuf::from(typed));
                    self.key_project = found.project;
                    self.key_json = Zeroizing::new(found.json);
                    // The secret now lives once: the field is emptied.
                    self.key_input = Input::limited("", true, KEY_FIELD_LIMIT);
                    self.instant = if self
                        .committed_project
                        .as_deref()
                        .is_some_and(|p| p != self.key_project)
                    {
                        InstantStage::ProjectChange
                    } else {
                        InstantStage::Verified
                    };
                }
                Err(refusal) => {
                    self.key_source = None;
                    self.instant = InstantStage::Refused(refusal)
                }
            }
            self.selection = 0;
            return vec![];
        }
        if let Event::TestSent {
            revision,
            outcome,
            fixture,
        } = event
        {
            if revision != self.test_revision || !self.test_pending {
                // A test the user walked away from; its answer is not shown.
                return vec![];
            }
            self.test_pending = false;
            self.test_outcome = Some(outcome);
            self.test_fixture = fixture;
            return vec![];
        }
        if let Event::ProfileCreated(result) = event {
            if !self.creating {
                return vec![];
            }
            self.creating = false;
            match result {
                Ok(()) => {
                    let name = crate::identity::dedicated_profile();
                    self.profiles.push((name.into(), true));
                    self.profile = name.into();
                    // Already created: nothing remains to request.
                    self.create_profile = false;
                    self.go(if self.purpose == Purpose::Profile {
                        Step::Review
                    } else {
                        Step::Network
                    });
                    self.notice = Some("Created Hermes profile karga.".into());
                }
                Err(message) => self.notice = Some(message),
            }
            return vec![];
        }
        // A started profile creation cannot be cancelled without leaving a half-made profile.
        if self.creating {
            return vec![];
        }
        if matches!(event, Event::Interrupt) {
            let mut effects = self.cancel_checks();
            if self.key_pending {
                // A late answer is ignored; the field keeps what was typed.
                self.key_pending = false;
                self.key_revision += 1;
                self.instant = InstantStage::Guide;
            }
            if self.test_pending {
                // The signal may still leave; the wizard is closing and its
                // answer is never shown.
                self.test_pending = false;
                self.test_revision += 1;
            }
            if self.persistent
                && !matches!(self.step, Step::Resume | Step::Existing | Step::Finished | Step::NotificationsManage)
            {
                effects.push(Effect::SaveDraft);
            } else {
                self.go(Step::Finished);
                effects.push(Effect::Exit);
            }
            return effects;
        }
        if self.input().is_some()
            && matches!(
                event,
                Event::Insert(_) | Event::Backspace | Event::Delete | Event::Space
            )
        {
            self.revision += 1;
            self.pending = false;
            self.notice = None;
            if self.step == Step::Speech
                && self.selection == 2
                && matches!(event, Event::Insert(_) | Event::Space)
            {
                self.clear_speech_key = false;
            }
        }
        if matches!(event, Event::ClearSavedKey)
            && self.persistent
            && self.step == Step::Speech
            && self.selection == 2
        {
            self.fields[2] = Input::new("", true);
            self.clear_speech_key = true;
            self.speech_key_needed = false;
            self.notice =
                Some("The saved speech key will be removed only when you save settings.".into());
            return vec![];
        }
        if self.step == Step::Cleanup
            && matches!(event, Event::Tab | Event::BackTab)
            && self.selection != 2
        {
            self.cleanup_editing = !self.cleanup_editing;
            return vec![];
        }
        if matches!(event, Event::Escape) {
            let effects = self.cancel_checks();
            match self.step {
                Step::Speech | Step::SpeechSource => {
                    if std::mem::take(&mut self.speech_return) {
                        // back to Modules unchanged: opened by turning it on, it stays off
                        if !self.speech_set {
                            self.dictation = false;
                        }
                        self.go(Step::Modules);
                        self.selection = MODULE_DICTATION;
                    } else {
                        self.dictation = false;
                        self.speech_set = false;
                        self.go(Step::Review);
                    }
                }
                Step::SpeechLocal => self.go(Step::SpeechSource),
                Step::Uninstall => self.go(Step::Existing),
                Step::PairPhone => self.go(Step::Review),
                Step::Quit => {
                    self.go(self.previous);
                }
                Step::Notifications | Step::NotificationsTime => {
                    // Back without changing the staged mode.
                    if self.confirm_off {
                        self.confirm_off = false;
                        self.selection = 2;
                    } else {
                        self.go(if self.manage {
                            self.manage_home()
                        } else {
                            Step::Modules
                        });
                    }
                }
                Step::NotificationsInstant => {
                    // The committed key is untouched, and a key typed here is not kept.
                    self.key_pending = false;
                    self.key_revision += 1;
                    self.discard_staged_key();
                    self.instant = InstantStage::Intro;
                    self.go(if self.manage {
                        self.manage_home()
                    } else {
                        Step::Notifications
                    });
                }
                Step::NotificationsInterval => self.go(Step::NotificationsTime),
                Step::NotificationsRemove | Step::NotificationsPhone | Step::NotificationsTest => {
                    self.go(Step::NotificationsManage)
                }
                Step::NotificationsManage => self.go(Step::Existing),
                Step::Resume | Step::Existing if self.persistent => return vec![Effect::Exit],
                _ => {
                    self.previous = self.step;
                    self.go(Step::Quit);
                }
            }
            return effects;
        }
        let choices = self.choices();
        match event {
            Event::Up | Event::BackTab => self.selection = (self.selection + choices - 1) % choices,
            Event::Down | Event::Tab => self.selection = (self.selection + 1) % choices,
            Event::Space if self.step == Step::Modules => self.toggle_module(),
            Event::Space => {
                if let Some(i) = self.input_mut() {
                    i.insert(" ");
                }
            }
            Event::Insert(text) => {
                let text = Zeroizing::new(text);
                if let Some(i) = self.input_mut() {
                    i.insert(&text);
                } else if self.step == Step::NotificationsManage {
                    return self.manage_key(&text);
                }
            }
            Event::Backspace => {
                if let Some(i) = self.input_mut() {
                    i.backspace();
                }
            }
            Event::Delete => {
                if let Some(i) = self.input_mut() {
                    i.delete();
                }
            }
            Event::Left => {
                if let Some(i) = self.input_mut() {
                    i.left();
                }
            }
            Event::Right => {
                if let Some(i) = self.input_mut() {
                    i.right();
                }
            }
            Event::Home => {
                if let Some(i) = self.input_mut() {
                    i.home();
                }
            }
            Event::End => {
                if let Some(i) = self.input_mut() {
                    i.end();
                }
            }
            Event::Enter => match self.step {
                Step::Resume => {
                    return vec![if self.selection == 0 {
                        Effect::ResumeDraft
                    } else {
                        Effect::StartOver
                    }]
                }
                Step::Existing => {
                    return match self.selection {
                        0 if self.live => vec![Effect::PairPhone],
                        1 => vec![Effect::EditExisting { dictation: true }],
                        2 => vec![Effect::ManageNotifications],
                        3 => vec![Effect::EditExisting { dictation: false }],
                        4 if self.live => {
                            self.go(Step::Uninstall);
                            vec![]
                        }
                        _ => {
                            self.notice = Some(
                                "Pairing and uninstall are available in live setup only.".into(),
                            );
                            vec![]
                        }
                    }
                }
                Step::Uninstall => {
                    if self.selection == 1 {
                        return vec![Effect::Uninstall];
                    }
                    self.go(Step::Existing);
                }
                Step::Welcome if self.scenario.error().is_some() => {
                    let quit = self.welcome_choices().len() - 1;
                    if self.selection == quit {
                        self.go(Step::Finished);
                        return vec![Effect::Exit];
                    }
                    self.revision += 1;
                    self.pending = true;
                    if self.scenario == Scenario::HermesFolders && self.live && self.selection == 0
                    {
                        return vec![Effect::RepairFolders {
                            revision: self.revision,
                        }];
                    }
                    return vec![Effect::CheckPrerequisites {
                        revision: self.revision,
                    }];
                }
                Step::Welcome => self.go(Step::Modules),
                Step::Modules => self.enter_module(),
                Step::Profile if !self.loaded => {
                    if self.selection == 0 {
                        self.scenario = Scenario::Ready;
                        self.detail = None;
                        return vec![self.begin_check()];
                    }
                    self.go(Step::Welcome);
                }
                Step::Profile => {
                    if self.selection >= self.profiles.len() {
                        self.go(Step::NewProfile);
                    } else if !self.profiles[self.selection].1 {
                        self.notice =
                            Some("Hermes is not serving this profile yet. Choose another.".into());
                    } else {
                        self.profile = self.profiles[self.selection].0.clone();
                        self.create_profile = false;
                        self.go(if self.purpose == Purpose::Profile {
                            Step::Review
                        } else {
                            Step::Network
                        });
                    }
                }
                Step::NewProfile if self.selection == 0 && self.live => {
                    self.creating = true;
                    self.notice = None;
                    return vec![Effect::CreateProfile];
                }
                Step::NewProfile => {
                    if self.selection == 0 {
                        self.profile = crate::identity::dedicated_profile().into();
                        self.create_profile = true;
                        self.go(if self.purpose == Purpose::Profile {
                            Step::Review
                        } else {
                            Step::Network
                        });
                    } else {
                        self.go(Step::Profile);
                    }
                }
                Step::Network
                    if self.live
                        && !matches!(self.network, crate::tailnet::Tailnet::Connected { .. }) =>
                {
                    if self.network_pending {
                        return vec![];
                    }
                    if self.selection == self.network_choices().len() - 1 {
                        self.go(Step::Finished);
                        return vec![Effect::Exit];
                    }
                    // "Check again": the frame loop starts a new read (needs_network_check).
                    self.network = crate::tailnet::Tailnet::Unchecked;
                    return vec![];
                }
                Step::Network => self.go(if self.dictation && !self.speech_set {
                    Step::SpeechSource
                } else {
                    Step::Review
                }),
                Step::SpeechSource => {
                    if self.selection == 0 {
                        // Read-only: memory, disk, CPU and Python. A preview uses a fixture machine.
                        self.system = Some(if self.live {
                            let home = crate::identity::home().unwrap_or_default();
                            let layout = crate::dictation::local::WhisperLayout { home };
                            self.downloaded = crate::dictation::local::MODELS
                                .iter()
                                .filter(|m| crate::dictation::local::is_downloaded(&layout, m.id))
                                .map(|m| m.id.to_string())
                                .collect();
                            crate::dictation::local::SystemReport::gather(&layout.data_dir())
                        } else {
                            crate::dictation::local::SystemReport::fixture()
                        });
                        self.go(Step::SpeechLocal);
                        // a rerun starts on the model already chosen
                        if let Some(i) = self.system.as_ref().and_then(|r| r.fitting().iter().position(|m| m.id == self.local_model)) {
                            self.selection = i;
                        }
                    } else {
                        self.speech_local = false;
                        self.go(Step::Speech);
                    }
                }
                Step::SpeechLocal => {
                    let passes = self.system.as_ref().is_some_and(|r| r.passes());
                    let fitting = self.system.as_ref().map(|r| r.fitting()).unwrap_or_default();
                    match (passes, self.selection) {
                        (true, i) if i < fitting.len() => {
                            // Local needs no key and has no text model for cleanup.
                            self.local_model = fitting[i].id.to_string();
                            self.speech_local = true;
                            self.cleanup = 2;
                            self.speech_key_needed = false;
                            self.finish_speech();
                        }
                        (false, 1) => {
                            self.dictation = false;
                            self.speech_local = false;
                            self.finish_speech();
                        }
                        _ => {
                            self.speech_local = false;
                            self.go(Step::Speech);
                        }
                    }
                }
                Step::Speech => self.go(Step::Cleanup),
                Step::Cleanup => {
                    self.cleanup = self.selection;
                    self.finish_speech();
                }
                Step::Notifications if self.confirm_off => {
                    if self.selection == 1 {
                        self.discard_staged_key();
                        self.notifications = crate::settings::NotificationsChoice::default();
                    }
                    self.go(Step::Modules);
                }
                Step::NotificationsManage => {
                    if self.committed.mode == crate::config::NotificationMode::Time {
                        self.notifications = self.committed;
                        self.go(if self.selection == 0 {
                            Step::NotificationsTime
                        } else {
                            Step::Notifications
                        });
                    }
                }
                Step::NotificationsRemove => {
                    if self.selection == 1 {
                        // Removing the key is turning notifications off;
                        // Install removes the file when this is saved.
                        self.discard_staged_key();
                        self.notifications = crate::settings::NotificationsChoice::default();
                        self.go(Step::Modules);
                    } else {
                        self.go(Step::NotificationsManage);
                    }
                }
                Step::NotificationsPhone => {
                    // `go` resets the selection, so the phone is taken first.
                    let phone = self.selection;
                    if phone >= self.phones.len() {
                        return vec![];
                    }
                    self.test_phone = self.phones[phone].0.clone();
                    self.test_outcome = None;
                    self.test_fixture = false;
                    self.test_revision += 1;
                    self.test_pending = true;
                    self.go(Step::NotificationsTest);
                    return vec![Effect::SendTest {
                        revision: self.test_revision,
                        device: phone,
                    }];
                }
                Step::NotificationsTest => {
                    if !self.test_pending {
                        self.go(Step::NotificationsManage);
                    }
                }
                Step::NotificationsInterval => self.go(Step::Modules),
                Step::Notifications => match self.selection {
                    0 if self.keeping_instant_ready() => {
                        // The key installed here was checked when it was installed: it stands.
                        self.key_project = self.committed_project.clone().unwrap_or_default();
                        self.go(Step::Modules);
                    }
                    0 => {
                        if matches!(self.instant, InstantStage::Refused(_)) {
                            self.instant = InstantStage::Guide;
                        }
                        self.go(Step::NotificationsInstant);
                    }
                    1 => self.go(Step::NotificationsTime),
                    _ => {
                        // Turning off a mode that is committed asks first.
                        if self.committed.mode != crate::config::NotificationMode::Off {
                            self.confirm_off = true;
                            self.selection = 0;
                        } else {
                            self.discard_staged_key();
                            self.notifications = crate::settings::NotificationsChoice::default();
                            self.go(Step::Modules);
                        }
                    }
                },
                Step::NotificationsTime => {
                    self.notifications = crate::settings::NotificationsChoice {
                        mode: crate::config::NotificationMode::Time,
                        interval_minutes: crate::settings::NotificationsChoice::INTERVALS
                            [self.selection.min(2)],
                    };
                    self.go(Step::NotificationsInterval);
                }
                Step::NotificationsInstant => match self.instant {
                    InstantStage::Intro => self.open_key_upload(),
                    InstantStage::Upload => {
                        if self.upload == KeyUpload::Expired && self.selection == 0 {
                            self.open_key_upload();
                        } else {
                            // "Use a file already on this computer": the link closes with the screen.
                            self.close_key_upload();
                            self.instant = InstantStage::Guide;
                            self.selection = 0;
                        }
                    }
                    InstantStage::Guide => {
                        if self.selection == 1 {
                            self.open_key_upload();
                        } else if self.key_input.value().trim().is_empty() {
                            self.notice =
                                Some("Paste the key file's path, or drop the file here.".into());
                        } else {
                            self.key_revision += 1;
                            self.key_pending = true;
                            self.instant = InstantStage::Checking;
                            self.notice = None;
                            return vec![Effect::CheckFirebaseKey {
                                revision: self.key_revision,
                            }];
                        }
                    }
                    InstantStage::Checking => {}
                    InstantStage::Verified => {
                        // The delete offer is the second choice; the install carries it out
                        // after the save, never here.
                        self.delete_key_source = self.key_source.is_some() && self.selection == 1;
                        self.stage_instant();
                    }
                    InstantStage::Refused(
                        crate::notifications::Refusal::FileNotFound
                        | crate::notifications::Refusal::Unreachable
                        | crate::notifications::Refusal::MessagingDisabled,
                    ) => {
                        // "Try again": the same input, a new check.
                        self.key_revision += 1;
                        self.key_pending = true;
                        self.instant = InstantStage::Checking;
                        return vec![Effect::CheckFirebaseKey {
                            revision: self.key_revision,
                        }];
                    }
                    InstantStage::Refused(_) => self.instant = InstantStage::Guide,
                    InstantStage::ProjectChange => {
                        if self.selection == 1 {
                            self.stage_instant();
                        } else {
                            self.discard_staged_key();
                            self.instant = InstantStage::Intro;
                            self.go(Step::Notifications);
                        }
                    }
                },
                Step::Review => {
                    if self.selection == 1 {
                        self.go(match self.purpose {
                            Purpose::Setup => Step::Modules,
                            // karga setup dictation starts at the speech choice; Go back returns there
                            Purpose::Dictation => Step::SpeechSource,
                            Purpose::Profile => Step::Profile,
                            // The staged change is on Modules' Notifications row.
                            Purpose::Notifications => Step::Modules,
                        });
                    } else if self.persistent {
                        if self.live && self.purpose == Purpose::Setup {
                            self.go(Step::PairPhone);
                            return vec![];
                        }
                        return vec![Effect::SaveSettings];
                    } else {
                        self.go(Step::Finished);
                        return vec![Effect::Exit];
                    }
                }
                Step::Quit => {
                    if self.selection == 0 {
                        if self.persistent {
                            return vec![Effect::SaveDraft];
                        }
                        self.go(Step::Finished);
                        return vec![Effect::Exit];
                    } else {
                        self.go(self.previous);
                    }
                }
                Step::PairPhone => {
                    self.pair = if self.selection == 1 {
                        PairChoice::Later
                    } else {
                        PairChoice::Now
                    };
                    return vec![Effect::SaveSettings];
                }
                Step::Finished => return vec![Effect::Exit],
            },
            _ => {}
        }
        vec![]
    }
}

impl Setup {
    /// Step 2 of 2's first way: another device sends the key through a one-time link. A live setup asks
    /// the listener for its link; a preview shows an example, since nothing listens there.
    fn open_key_upload(&mut self) {
        self.upload_revision += 1;
        self.upload_note = None;
        self.notice = None;
        self.selection = 0;
        self.instant = InstantStage::Upload;
        self.upload = if self.live {
            KeyUpload::Linking
        } else {
            KeyUpload::Waiting {
                url: upload::PREVIEW_URL.into(),
                until: std::time::Instant::now() + upload::LIFETIME,
            }
        };
    }
    /// Whether the upload screen is waiting on a listener that must stay open.
    pub fn key_upload_open(&self) -> bool {
        self.instant == InstantStage::Upload
            && matches!(&self.upload, KeyUpload::Linking | KeyUpload::Waiting { .. })
    }
    /// Which link the screen is waiting on; a report carrying another one is late.
    pub fn key_upload_revision(&self) -> u64 {
        self.upload_revision
    }
    /// The link closes with its screen.
    fn close_key_upload(&mut self) {
        self.upload = KeyUpload::Off;
        self.upload_note = None;
        self.upload_revision += 1;
    }
    /// A preview's link has no listener to close it: its ten minutes end here.
    pub fn expire_preview_upload(&mut self) {
        if let KeyUpload::Waiting { until, .. } = self.upload {
            if std::time::Instant::now() >= until {
                self.upload = KeyUpload::Expired;
                self.selection = 0;
            }
        }
    }
}

#[cfg(test)]
mod key_upload_tests {
    use super::*;

    fn live() -> Setup {
        let mut s = Setup::live();
        s.step = Step::NotificationsInstant;
        s.instant = InstantStage::Intro;
        s
    }

    #[test]
    fn intro_opens_the_link_and_the_field_offers_it_too() {
        let mut s = live();
        s.update(Event::Enter);
        assert_eq!(s.instant, InstantStage::Upload);
        assert_eq!(s.upload, KeyUpload::Linking);
        assert!(s.key_upload_open());
        assert_eq!(s.choices(), 1);
        // "Use a file already on this computer": the link is gone and the field is selected.
        s.update(Event::Enter);
        assert_eq!(s.instant, InstantStage::Guide);
        assert_eq!(s.upload, KeyUpload::Off);
        assert!(!s.key_upload_open());
        assert_eq!(s.choices(), 2);
        assert_eq!(s.selection, 0);
        s.update(Event::Down);
        assert_eq!(s.selection, 1);
        s.update(Event::Enter);
        assert_eq!(s.instant, InstantStage::Upload);
        assert_eq!(s.upload, KeyUpload::Linking);
    }

    #[test]
    fn a_key_sent_through_the_link_goes_to_the_check_and_is_not_saved_before_it() {
        let mut s = live();
        s.update(Event::Enter);
        let revision = s.key_upload_revision();
        let effects = s.update(Event::KeyUploadLink {
            revision,
            url: Some("http://100.64.0.1:8243/k-example".into()),
        });
        assert!(effects.is_empty());
        assert!(
            matches!(&s.upload, KeyUpload::Waiting { url, .. } if url == "http://100.64.0.1:8243/k-example")
        );
        // A file that is not a key is refused, and the link stays open.
        s.update(Event::KeyUploaded {
            revision,
            result: Err(upload::Refused::NotAServiceAccount),
        });
        assert_eq!(s.instant, InstantStage::Upload);
        assert_eq!(
            s.upload_note.as_deref(),
            Some(upload::Refused::NotAServiceAccount.line())
        );
        assert!(s.key_upload_open());
        assert!(s.key_json.as_str().is_empty());
        // The key: into the field, and to Google.
        let effects = s.update(Event::KeyUploaded {
            revision,
            result: Ok(Zeroizing::new("{\"type\":\"service_account\"}".into())),
        });
        assert_eq!(effects, vec![Effect::CheckFirebaseKey { revision: 1 }]);
        assert_eq!(s.instant, InstantStage::Checking);
        assert!(!s.key_upload_open());
        assert_eq!(s.key_input.value(), "{\"type\":\"service_account\"}");
        assert!(s.key_json.as_str().is_empty());
        assert_eq!(s.upload_note, None);
    }

    #[test]
    fn a_report_about_an_earlier_link_cannot_touch_the_screen() {
        let mut s = live();
        s.update(Event::Enter);
        let stale = s.key_upload_revision();
        s.update(Event::Enter);
        s.instant = InstantStage::Intro;
        s.update(Event::Enter);
        s.update(Event::KeyUploadLink {
            revision: stale,
            url: Some("http://100.64.0.1:1/k-stale".into()),
        });
        assert_eq!(s.upload, KeyUpload::Linking);
        s.update(Event::KeyUploaded {
            revision: stale,
            result: Ok(Zeroizing::new("{}".into())),
        });
        assert_eq!(s.instant, InstantStage::Upload);
        assert_eq!(s.key_input.value(), "");
        // Nor can a report arrive once the screen is gone.
        let current = s.key_upload_revision();
        s.update(Event::Escape);
        assert_eq!(s.upload, KeyUpload::Off);
        assert!(!s.key_upload_open());
        s.update(Event::KeyUploaded {
            revision: current,
            result: Ok(Zeroizing::new("{}".into())),
        });
        assert_eq!(s.key_input.value(), "");
    }

    #[test]
    fn without_a_tailscale_address_a_file_on_this_computer_is_the_way() {
        let mut s = live();
        s.update(Event::Enter);
        let revision = s.key_upload_revision();
        s.update(Event::KeyUploadLink {
            revision,
            url: None,
        });
        assert_eq!(s.instant, InstantStage::Guide);
        assert!(!s.key_upload_open());
        assert_eq!(s.selection, 0);
        assert!(s.notice.as_deref().unwrap().contains("not on Tailscale"));
    }

    #[test]
    fn an_expired_link_offers_a_new_one() {
        let mut s = live();
        s.update(Event::Enter);
        let revision = s.key_upload_revision();
        s.update(Event::KeyUploaded {
            revision,
            result: Err(upload::Refused::Expired),
        });
        assert_eq!(s.upload, KeyUpload::Expired);
        assert_eq!(s.choices(), 2);
        assert!(!s.key_upload_open());
        s.update(Event::Enter);
        assert_eq!(s.upload, KeyUpload::Linking);
        assert!(s.key_upload_open());
        assert_eq!(s.key_upload_revision(), revision + 1);
    }

    #[test]
    fn a_preview_shows_an_example_link_that_expires() {
        let mut s = Setup::preview(Scenario::Ready);
        s.step = Step::NotificationsInstant;
        s.update(Event::Enter);
        assert!(matches!(&s.upload, KeyUpload::Waiting { url, .. } if url == upload::PREVIEW_URL));
        s.expire_preview_upload();
        assert_ne!(s.upload, KeyUpload::Expired);
        if let KeyUpload::Waiting { until, .. } = &mut s.upload {
            *until = std::time::Instant::now() - std::time::Duration::from_secs(1);
        }
        s.expire_preview_upload();
        assert_eq!(s.upload, KeyUpload::Expired);
        let shown = Setup::preview(Scenario::KeyUpload);
        assert_eq!(
            (shown.step, shown.instant),
            (Step::NotificationsInstant, InstantStage::Upload)
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn enter(s: &mut Setup, n: usize) {
        for _ in 0..n {
            s.update(Event::Enter);
        }
    }
    #[test]
    fn full_preview_path() {
        let mut s = Setup::preview(Scenario::Ready);
        enter(&mut s, 6);
        assert_eq!(s.step, Step::Review);
        assert_eq!(s.update(Event::Enter), vec![Effect::Exit]);
    }
    #[test]
    fn core_is_required_dictation_is_optional() {
        let mut s = Setup::preview(Scenario::Ready);
        enter(&mut s, 1);
        // The caret starts on Continue setup and reaches Dictation in two steps.
        s.update(Event::Up);
        s.update(Event::Up);
        assert_eq!(s.selection, MODULE_DICTATION);
        s.update(Event::Space);
        s.update(Event::Down);
        s.update(Event::Down);
        enter(&mut s, 3);
        assert_eq!(s.step, Step::Review);
        assert!(!s.dictation);
    }
    #[test]
    fn profile_creation_never_creates_an_effect() {
        let mut s = Setup::preview(Scenario::Ready);
        enter(&mut s, 2);
        s.selection = 3;
        assert!(s.update(Event::Enter).is_empty());
        assert_eq!(s.step, Step::NewProfile);
        assert!(s.update(Event::Enter).is_empty());
        assert_eq!(s.profile, "karga");
    }
    #[test]
    fn dictation_offers_this_computer_or_an_api_and_checks_first() {
        let mut s = Setup::preview(Scenario::Ready);
        enter(&mut s, 4);
        assert_eq!((s.step, s.choices()), (Step::SpeechSource, 2));
        // This computer: the check runs (a fixture machine in preview) and passes.
        enter(&mut s, 1);
        assert_eq!(s.step, Step::SpeechLocal);
        assert!(s.system.as_ref().unwrap().passes());
        s.update(Event::Escape);
        assert_eq!(s.step, Step::SpeechSource, "esc goes back, not out");
        enter(&mut s, 2);
        assert_eq!(s.step, Step::Review, "local skips the API and cleanup screens");
        assert!(s.dictation && s.speech_local && !s.speech_key_needed);
        assert_eq!(s.cleanup, 2, "raw: karga-whisper has no text model");

        // An API goes to the endpoint screen.
        s.go(Step::SpeechSource);
        s.speech_local = true;
        s.selection = 1;
        s.update(Event::Enter);
        assert_eq!(s.step, Step::Speech);
        assert!(!s.speech_local);

        // esc on the source screen skips dictation.
        s.go(Step::SpeechSource);
        s.update(Event::Escape);
        assert_eq!(s.step, Step::Review);
        assert!(!s.dictation);
    }
    #[test]
    fn a_machine_below_the_minimum_falls_back_to_an_api_or_skip() {
        let small = crate::dictation::local::SystemReport {
            memory_mib: Some(2048),
            ..crate::dictation::local::SystemReport::fixture()
        };
        let mut s = Setup::preview(Scenario::Ready);
        s.dictation = true;
        s.system = Some(small.clone());
        s.go(Step::SpeechLocal);
        s.update(Event::Enter);
        assert_eq!(s.step, Step::Speech, "first choice: use a speech API instead");
        assert!(!s.speech_local);
        s.system = Some(small);
        s.go(Step::SpeechLocal);
        s.selection = 1;
        s.update(Event::Enter);
        assert_eq!(s.step, Step::Review);
        assert!(!s.dictation && !s.speech_local, "second choice: skip dictation");
    }
    #[test]
    fn skip_speech_then_revisit() {
        let mut s = Setup::preview(Scenario::Ready);
        enter(&mut s, 4);
        s.update(Event::Escape);
        assert_eq!(s.step, Step::Review);
        s.selection = 1;
        s.update(Event::Enter);
        assert_eq!(s.step, Step::Modules);
    }
    #[test]
    fn quit_cancel_and_interrupt() {
        let mut s = Setup::preview(Scenario::Ready);
        enter(&mut s, 2);
        s.update(Event::Escape);
        s.selection = 1;
        s.update(Event::Enter);
        assert_eq!(s.step, Step::Profile);
        assert_eq!(s.update(Event::Interrupt), vec![Effect::Exit]);
    }
    #[test]
    fn stale_check_cannot_overwrite_new_result() {
        let mut s = Setup::preview(Scenario::HermesMissing);
        s.update(Event::Enter);
        s.update(Event::Enter);
        s.update(Event::Checked {
            revision: 1,
            outcome: Scenario::Ready,
            profiles: None,
            detail: None,
        });
        assert!(s.pending);
        s.update(Event::Checked {
            revision: 2,
            outcome: Scenario::HermesAuth,
            profiles: None,
            detail: None,
        });
        assert!(!s.pending);
        assert_eq!(s.scenario, Scenario::HermesAuth);
    }
    #[test]
    fn canceled_validation_cannot_turn_green_after_returning_to_welcome() {
        let mut s = Setup::preview(Scenario::HermesAuth);
        s.update(Event::Enter);
        let revision = s.revision;
        assert_eq!(s.update(Event::Escape), vec![Effect::CancelChecks]);
        s.update(Event::Escape);
        s.update(Event::Checked {
            revision,
            outcome: Scenario::Ready,
            profiles: None,
            detail: None,
        });
        assert_eq!(s.scenario, Scenario::HermesAuth);
        assert!(!s.pending);
    }
    #[test]
    fn editing_changes_the_validation_revision_and_cleanup_model_is_editable() {
        let mut s = Setup::preview(Scenario::Ready);
        s.step = Step::Cleanup;
        s.update(Event::Tab);
        let revision = s.revision;
        s.update(Event::Insert("-edited".into()));
        assert!(s.revision > revision);
        assert!(s.cleanup_model.value().ends_with("-edited"));
    }
    #[test]
    fn secret_is_masked_and_debug_is_redacted() {
        let mut s = Setup::preview(Scenario::Ready);
        s.fields[2].insert("secret-token");
        assert_eq!(s.fields[2].displayed(), "•".repeat(12));
        assert!(!format!("{s:?}").contains("secret-token"));
    }
    #[test]
    fn unicode_editing_and_controls() {
        let mut i = Input::new("Türkçe猫", false);
        i.left();
        i.backspace();
        assert_eq!(i.value(), "Türkç猫");
        i.delete();
        i.insert("\x1b\n\tA\u{202e}B");
        assert_eq!(i.value(), "TürkçAB");
        i.home();
        i.delete();
        assert_eq!(i.value(), "ürkçAB");
    }
    #[test]
    fn inputs_are_bounded() {
        let mut i = Input::default();
        i.insert(&"x".repeat(3000));
        assert_eq!(i.value().len(), 2048);
    }
    fn checked(s: &mut Setup, profiles: Vec<(&str, bool)>) {
        let revision = s.revision;
        s.update(Event::Checked {
            revision,
            outcome: Scenario::Ready,
            profiles: Some(profiles.into_iter().map(|(n, v)| (n.into(), v)).collect()),
            detail: None,
        });
    }
    #[test]
    fn live_setup_assumes_nothing_until_hermes_answers() {
        let mut s = Setup::live();
        assert!(!s.loaded && s.profiles.is_empty());
        assert!(s.needs_check());
        let effect = s.begin_check();
        assert!(matches!(effect, Effect::CheckPrerequisites { .. }));
        assert!(!s.needs_check(), "one check at a time");
        // Enter before the answer cannot advance.
        assert_eq!(s.choices(), 1);
        checked(&mut s, vec![("default", true), ("alpha", true)]);
        assert!(s.loaded);
        enter(&mut s, 2);
        assert_eq!(s.step, Step::Profile);
        assert_eq!(s.choices(), 3, "two real profiles plus create");
    }
    #[test]
    fn live_errors_stop_the_checker_until_the_user_asks_again() {
        let mut s = Setup::live();
        let revision = match s.begin_check() {
            Effect::CheckPrerequisites { revision } => revision,
            _ => unreachable!(),
        };
        s.update(Event::Checked {
            revision,
            outcome: Scenario::HermesStopped,
            profiles: None,
            detail: None,
        });
        assert!(!s.needs_check());
        assert!(!s.loaded);
        assert!(matches!(
            s.update(Event::Enter).as_slice(),
            [Effect::CheckPrerequisites { .. }]
        ));
    }
    #[test]
    fn existing_karga_is_reused_not_offered_for_creation_and_unserved_is_refused() {
        let mut s = Setup::live();
        s.begin_check();
        checked(
            &mut s,
            vec![("default", true), ("karga", true), ("idle", false)],
        );
        s.step = Step::Profile;
        assert!(!s.can_create());
        assert_eq!(s.choices(), 3);
        s.selection = 2;
        s.update(Event::Enter);
        assert_eq!(s.step, Step::Profile);
        assert!(s.notice.is_some());
        s.selection = 1;
        s.update(Event::Enter);
        assert_eq!(s.profile, "karga");
        assert!(!s.create_profile);
        assert_eq!(s.step, Step::Network);
    }
    #[test]
    fn live_profile_creation_needs_confirmation_and_ignores_cancellation_while_running() {
        let mut s = Setup::live();
        s.begin_check();
        checked(&mut s, vec![("default", true)]);
        s.step = Step::Profile;
        s.selection = 1;
        assert!(s.update(Event::Enter).is_empty());
        assert_eq!(s.step, Step::NewProfile);
        // Going back is not creation.
        s.selection = 1;
        s.update(Event::Enter);
        assert_eq!(s.step, Step::Profile);
        s.go(Step::NewProfile);
        assert_eq!(s.update(Event::Enter), vec![Effect::CreateProfile]);
        assert!(s.creating);
        assert!(s.update(Event::Interrupt).is_empty());
        assert!(s.update(Event::Escape).is_empty());
        assert_eq!(s.step, Step::NewProfile);
        s.update(Event::ProfileCreated(Ok(())));
        assert!(!s.creating && !s.create_profile);
        assert_eq!(s.profile, "karga");
        assert_eq!(s.step, Step::Network);
        assert!(s.profiles.iter().any(|p| p.0 == "karga"));
    }
    #[test]
    fn failed_creation_stays_put_with_a_safe_message_and_no_profile() {
        let mut s = Setup::live();
        s.begin_check();
        checked(&mut s, vec![("default", true)]);
        s.go(Step::NewProfile);
        s.update(Event::Enter);
        s.update(Event::ProfileCreated(Err(
            "Hermes could not create the profile.".into(),
        )));
        assert_eq!(s.step, Step::NewProfile);
        assert!(!s.creating && s.can_create());
        assert!(s.notice.is_some());
        // A stray late result is ignored.
        s.update(Event::ProfileCreated(Ok(())));
        assert_eq!(s.step, Step::NewProfile);
    }
    #[test]
    fn fixture_preview_never_requests_creation() {
        let mut s = Setup::preview(Scenario::Ready);
        s.go(Step::NewProfile);
        assert!(s.update(Event::Enter).is_empty());
        assert!(!s.creating);
    }
    #[test]
    fn selection_wraps() {
        let mut s = Setup::preview(Scenario::Ready);
        enter(&mut s, 2);
        s.update(Event::Up);
        assert_eq!(s.selection, 3);
        s.update(Event::Down);
        assert_eq!(s.selection, 0);
    }
    #[test]
    fn folder_fix_is_offered_only_where_files_can_change() {
        let mut live = Setup::live();
        live.scenario = Scenario::HermesFolders;
        assert_eq!(
            live.welcome_choices(),
            vec!["Fix folder permissions", "Check again", "Quit setup"]
        );
        assert_eq!(
            Setup::preview(Scenario::HermesFolders).welcome_choices(),
            vec!["Check again", "Quit preview"]
        );
        let mut auth = Setup::live();
        auth.scenario = Scenario::HermesAuth;
        assert_eq!(auth.welcome_choices(), vec!["Check again", "Quit setup"]);
    }
    #[test]
    fn fix_runs_a_repair_and_the_other_choices_do_not() {
        let mut fix = Setup::live();
        fix.scenario = Scenario::HermesFolders;
        fix.selection = 0;
        let effects = fix.update(Event::Enter);
        assert!(matches!(effects.as_slice(), [Effect::RepairFolders { .. }]));
        assert!(fix.pending);
        let mut again = Setup::live();
        again.scenario = Scenario::HermesFolders;
        again.selection = 1;
        assert!(matches!(
            again.update(Event::Enter).as_slice(),
            [Effect::CheckPrerequisites { .. }]
        ));
        let mut quit = Setup::live();
        quit.scenario = Scenario::HermesFolders;
        quit.selection = 2;
        assert_eq!(quit.update(Event::Enter), vec![Effect::Exit]);
    }
    #[test]
    fn pair_page_comes_after_review_only_for_first_live_setup() {
        let mut first = Setup::live();
        first.purpose = Purpose::Setup;
        first.persistent = true;
        first.go(Step::Review);
        assert!(first.update(Event::Enter).is_empty());
        assert_eq!(first.step, Step::PairPhone);
        first.selection = 1;
        assert_eq!(first.update(Event::Enter), vec![Effect::SaveSettings]);
        assert_eq!(first.pair, PairChoice::Later);
        let mut now = Setup::live();
        now.purpose = Purpose::Setup;
        now.persistent = true;
        now.go(Step::PairPhone);
        assert_eq!(now.update(Event::Enter), vec![Effect::SaveSettings]);
        assert_eq!(now.pair, PairChoice::Now);
        let mut edit = Setup::live();
        edit.purpose = Purpose::Dictation;
        edit.persistent = true;
        edit.go(Step::Review);
        assert_eq!(edit.update(Event::Enter), vec![Effect::SaveSettings]);
    }
    #[test]
    fn saved_settings_menu_pairs_and_uninstalls_only_in_live_setup() {
        let mut live = Setup::live();
        live.step = Step::Existing;
        live.selection = 0;
        assert_eq!(live.update(Event::Enter), vec![Effect::PairPhone]);
        live.selection = 2;
        assert_eq!(live.update(Event::Enter), vec![Effect::ManageNotifications]);
        live.selection = 4;
        assert!(live.update(Event::Enter).is_empty());
        assert_eq!(live.step, Step::Uninstall);
        live.selection = 0;
        live.update(Event::Enter);
        assert_eq!(
            live.step,
            Step::Existing,
            "Cancel goes back without removing anything"
        );
        live.step = Step::Uninstall;
        live.selection = 1;
        assert_eq!(live.update(Event::Enter), vec![Effect::Uninstall]);
        let mut sandbox = Setup::preview(Scenario::Ready);
        sandbox.step = Step::Existing;
        sandbox.selection = 0;
        assert!(sandbox.update(Event::Enter).is_empty());
        assert!(sandbox.notice.is_some());
    }
    #[test]
    fn network_step_reads_tailscale_and_continues_only_when_connected() {
        use crate::tailnet::Tailnet;
        let mut s = Setup::live();
        s.go(Step::Network);
        assert!(s.needs_network_check());
        let Effect::CheckNetwork { revision } = s.begin_network_check() else {
            panic!("expected a Tailscale read")
        };
        assert!(!s.needs_network_check(), "one read at a time");
        assert!(
            s.update(Event::Enter).is_empty(),
            "Enter is ignored while reading"
        );
        s.update(Event::NetworkChecked {
            revision,
            state: Tailnet::NotInstalled,
        });
        assert_eq!(s.network_choices(), vec!["Check again", "Quit setup"]);
        s.selection = 0;
        assert!(s.update(Event::Enter).is_empty());
        assert!(s.needs_network_check(), "Check again starts a new read");
        let Effect::CheckNetwork { revision } = s.begin_network_check() else {
            panic!("expected a Tailscale read")
        };
        s.update(Event::NetworkChecked {
            revision,
            state: Tailnet::Connected {
                host: "studio".into(),
                tailnet: None,
            },
        });
        assert_eq!(s.network_choices(), vec!["Continue"]);
        s.selection = 0;
        s.update(Event::Enter);
        assert_ne!(s.step, Step::Network);
    }
    #[test]
    fn stale_tailscale_results_are_ignored_and_fixtures_never_read() {
        use crate::tailnet::Tailnet;
        let mut s = Setup::live();
        s.go(Step::Network);
        let Effect::CheckNetwork { revision: old } = s.begin_network_check() else {
            panic!("expected a Tailscale read")
        };
        s.go(Step::Modules);
        s.go(Step::Network);
        s.update(Event::NetworkChecked {
            revision: old,
            state: Tailnet::Connected {
                host: "studio".into(),
                tailnet: None,
            },
        });
        assert_eq!(s.network, Tailnet::Unchecked);
        assert!(s.needs_network_check());
        // Quit is the last choice while Tailscale is not connected.
        s.network = Tailnet::Stopped;
        s.selection = 1;
        assert_eq!(s.update(Event::Enter), vec![Effect::Exit]);
        let mut fixture = Setup::preview(Scenario::Ready);
        fixture.go(Step::Network);
        assert!(!fixture.needs_network_check());
        assert_eq!(fixture.network_choices(), vec!["Continue"]);
    }
}
#[cfg(test)]
mod notification_tests {
    use super::*;
    use crate::config::NotificationMode::{Instant, Off, Time};
    use crate::notifications::{CacheStatus, FirebaseClient, KeyVerified, Refusal};

    /// Google's answer for a key of `project`.
    fn answer(project: &str) -> Event {
        Event::FirebaseKeyChecked {
            revision: 1,
            result: Ok(KeyVerified {
                project: project.into(),
                client: FirebaseClient {
                    project_id: project.into(),
                    sender_id: "1234567890".into(),
                    application_id: "1:1234567890:android:test".into(),
                    api_key: "public".into(),
                    verified_at: 0,
                    status: CacheStatus::Verified,
                },
                json: format!(r#"{{"project_id":"{project}","private_key":"KEY-TEXT"}}"#),
            }),
            fixture: false,
        }
    }

    /// Opens the mode picker from Modules with Enter on the Notifications row.
    fn picker() -> Setup {
        let mut s = Setup::preview(Scenario::Ready);
        s.update(Event::Enter);
        assert_eq!(s.step, Step::Modules);
        s.update(Event::Up);
        assert_eq!(s.selection, MODULE_NOTIFICATIONS, "↑ from Continue setup");
        s.update(Event::Enter);
        assert_eq!(s.step, Step::Notifications);
        s
    }

    /// From the picker to the Instant guide, ready for the key.
    fn guide() -> Setup {
        let mut s = picker();
        s.update(Event::Up);
        s.update(Event::Up);
        assert_eq!(s.selection, 0, "Instant is the first choice");
        s.update(Event::Enter);
        assert_eq!(s.instant, InstantStage::Intro);
        s.update(Event::Enter);
        assert_eq!(
            s.instant,
            InstantStage::Upload,
            "step 2 of 2 opens on the link"
        );
        // "Use a file already on this computer" leads to the field.
        s.update(Event::Enter);
        assert_eq!(s.instant, InstantStage::Guide);
        s
    }

    #[test]
    fn enter_on_modules_continues_and_the_row_opens_the_picker() {
        let mut s = Setup::preview(Scenario::Ready);
        s.update(Event::Enter);
        assert_eq!(s.selection, MODULE_CONTINUE, "Continue setup keeps the default focus");
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!(s.step, Step::Profile);
        let s = picker();
        assert_eq!(s.selection, 2, "Off is the default mode");
        assert_eq!(s.choices(), 3);
    }

    #[test]
    fn the_caret_walks_every_module_row_and_core_bridge_takes_none() {
        let mut s = Setup::preview(Scenario::Ready);
        s.update(Event::Enter);
        assert_eq!((s.step, s.choices()), (Step::Modules, MODULE_ROWS));
        // ↑ walks up the screen and wraps; Core bridge is required and is never a stop.
        for row in [MODULE_NOTIFICATIONS, MODULE_DICTATION, MODULE_CONTINUE] {
            s.update(Event::Up);
            assert_eq!(s.selection, row);
        }
        s.update(Event::Down);
        assert_eq!(s.selection, MODULE_DICTATION, "↓ walks back the way it came");
    }

    #[test]
    fn space_and_enter_flip_only_the_focused_module() {
        // Space on Continue setup changes nothing there; Enter moves on.
        let mut s = Setup::preview(Scenario::Ready);
        s.update(Event::Enter);
        s.update(Event::Space);
        assert!(s.dictation);
        assert_eq!(s.notifications.mode, Off);
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!(s.step, Step::Profile);
        // Enter on Dictation opens its choices, as Enter on Notifications does; done, it returns to Modules.
        let mut s = Setup::preview(Scenario::Ready);
        s.update(Event::Enter);
        s.update(Event::Up);
        s.update(Event::Up);
        s.update(Event::Enter);
        assert_eq!(s.step, Step::SpeechSource);
        s.update(Event::Enter); // this computer: the fixture machine passes
        s.update(Event::Enter); // the first model
        assert_eq!((s.step, s.selection), (Step::Modules, MODULE_DICTATION));
        assert!(s.dictation && s.speech_set && s.speech_local);
        // Space turns it off at once, and on again through its choices; Esc there leaves it off.
        s.update(Event::Space);
        assert!(!s.dictation && !s.speech_set);
        s.update(Event::Space);
        assert_eq!(s.step, Step::SpeechSource);
        s.update(Event::Escape);
        assert_eq!((s.step, s.dictation), (Step::Modules, false));
        s.update(Event::Space);
        s.update(Event::Enter);
        s.update(Event::Enter);
        assert!(s.dictation);
        assert_eq!((s.step, s.selection), (Step::Modules, MODULE_DICTATION));
        // Space on Notifications opens the picker and leaves dictation alone.
        s.update(Event::Down);
        s.update(Event::Space);
        assert!(s.dictation);
        assert_eq!(s.step, Step::Notifications);
    }

    #[test]
    fn dictation_set_up_from_modules_is_not_asked_again() {
        let mut s = Setup::preview(Scenario::Ready);
        s.speech_set = true;
        s.dictation = true;
        s.go(Step::Network);
        s.network = crate::tailnet::Tailnet::Connected { host: "100.1.2.3".into(), tailnet: None };
        s.update(Event::Enter);
        assert_eq!(s.step, Step::Review);
        let mut fresh = Setup::preview(Scenario::Ready);
        fresh.dictation = true;
        fresh.go(Step::Network);
        fresh.network = crate::tailnet::Tailnet::Connected { host: "100.1.2.3".into(), tailnet: None };
        fresh.update(Event::Enter);
        assert_eq!(fresh.step, Step::SpeechSource, "never set up: the walk-through asks");
    }

    #[test]
    fn space_on_notifications_turns_it_on_through_the_picker() {
        // Off, nothing committed: the picker opens on the first mode; Esc changes nothing.
        let mut s = Setup::preview(Scenario::Ready);
        s.update(Event::Enter);
        s.update(Event::Up);
        s.update(Event::Space);
        assert_eq!((s.step, s.selection), (Step::Notifications, 0));
        s.update(Event::Escape);
        assert_eq!((s.step, s.notifications.mode), (Step::Modules, Off));
        // Off while a mode is committed: the picker opens on the committed one.
        let mut s = Setup::preview(Scenario::Ready);
        s.committed.mode = Time;
        s.update(Event::Enter);
        s.update(Event::Up);
        s.update(Event::Space);
        assert_eq!((s.step, s.selection), (Step::Notifications, 1));
        s.update(Event::Enter);
        assert_eq!(s.step, Step::NotificationsTime);
    }

    #[test]
    fn space_on_notifications_turns_it_off_in_place_or_asks_first() {
        // A staged mode, nothing committed: off at once, on the same row.
        let mut s = Setup::preview(Scenario::Ready);
        s.notifications.mode = Instant;
        s.key_json = Zeroizing::new("{\"project_id\":\"karga-1234\"}".into());
        s.key_project = "karga-1234".into();
        s.key_verified = true;
        s.update(Event::Enter);
        s.update(Event::Up);
        s.update(Event::Space);
        assert_eq!((s.step, s.selection), (Step::Modules, MODULE_NOTIFICATIONS));
        assert_eq!(s.notifications.mode, Off);
        assert!(
            s.staged_key().is_empty() && s.key_project.is_empty(),
            "a staged key goes with the mode"
        );
        // A committed mode: the question comes first.
        let mut s = Setup::preview(Scenario::Ready);
        s.committed.mode = Time;
        s.notifications = s.committed;
        s.update(Event::Enter);
        s.update(Event::Up);
        s.update(Event::Space);
        assert_eq!((s.step, s.confirm_off, s.selection), (Step::Notifications, true, 0));
        s.update(Event::Down);
        s.update(Event::Enter);
        assert_eq!((s.step, s.notifications.mode), (Step::Modules, Off));
        // Keeping the mode leaves it staged.
        let mut s = Setup::preview(Scenario::Ready);
        s.committed.mode = Time;
        s.notifications = s.committed;
        s.update(Event::Enter);
        s.update(Event::Up);
        s.update(Event::Space);
        s.update(Event::Enter);
        assert_eq!((s.step, s.notifications.mode), (Step::Modules, Time));
    }

    #[test]
    fn escape_changes_nothing_and_time_based_stages_the_interval() {
        let mut s = picker();
        assert_eq!(s.update(Event::Escape), vec![]);
        assert_eq!((s.step, s.notifications.mode), (Step::Modules, Off));
        let mut s = picker();
        s.update(Event::Up);
        s.update(Event::Enter);
        assert_eq!(s.step, Step::NotificationsTime);
        s.update(Event::Down);
        s.update(Event::Down);
        assert_eq!(s.update(Event::Escape), vec![]);
        assert_eq!(
            (s.step, s.notifications.mode, s.notifications.interval_minutes),
            (Step::Modules, Off, 15)
        );
        let mut s = picker();
        s.update(Event::Up);
        s.update(Event::Enter);
        s.update(Event::Down);
        s.update(Event::Down);
        s.update(Event::Enter);
        // F23.03: the choice is confirmed on its own screen before Modules.
        assert_eq!(
            (s.step, s.notifications.mode, s.notifications.interval_minutes),
            (Step::NotificationsInterval, Time, 60)
        );
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!(
            (s.step, s.notifications.mode, s.notifications.interval_minutes),
            (Step::Modules, Time, 60)
        );
        assert_eq!(s.selection, MODULE_CONTINUE, "back on Modules, Continue has the focus");
    }
    #[test]
    fn leaving_the_interval_confirmation_goes_back_to_the_interval_and_keeps_what_was_chosen() {
        let mut s = picker();
        s.update(Event::Up);
        s.update(Event::Enter);
        s.update(Event::Down);
        s.update(Event::Enter);
        assert_eq!(
            (s.step, s.notifications.interval_minutes),
            (Step::NotificationsInterval, 30)
        );
        assert_eq!(s.update(Event::Escape), vec![]);
        assert_eq!(
            (s.step, s.notifications.interval_minutes),
            (Step::NotificationsTime, 30)
        );
    }

    #[test]
    fn instant_stages_only_after_the_key_was_checked() {
        let mut s = guide();
        assert_eq!(s.update(Event::Enter), vec![], "nothing to check yet");
        assert!(s.notice.as_deref().is_some_and(|n| n.contains("Paste the key file's path")));
        s.update(Event::Insert(r#"{"project_id":"karga-1234"}"#.into()));
        assert_eq!(s.update(Event::Enter), vec![Effect::CheckFirebaseKey { revision: 1 }]);
        assert_eq!(s.instant, InstantStage::Checking);
        assert_eq!(s.update(Event::Enter), vec![], "a check cannot be hurried");
        // An answer to a check that is no longer running is ignored.
        s.update(Event::FirebaseKeyChecked {
            revision: 0,
            result: Err(Refusal::Unreachable),
            fixture: false,
        });
        assert_eq!(s.instant, InstantStage::Checking);
        s.update(answer("karga-1234"));
        assert_eq!(
            (s.instant, s.key_project.as_str(), s.key_verified),
            (InstantStage::Verified, "karga-1234", true)
        );
        assert!(s.key_input.value().is_empty(), "the field is emptied once the key is held");
        assert_eq!(s.notifications.mode, Off, "nothing is staged before Continue");
        s.update(Event::Enter);
        assert_eq!((s.step, s.notifications.mode), (Step::Modules, Instant));
        let staged = s.staged_key();
        assert!(staged.contains("karga-1234") && staged.contains("KEY-TEXT"), "{staged}");
        assert!(!staged.contains('\n'), "the key is held minified");
    }

    #[test]
    fn a_refusal_keeps_the_field_and_offers_the_guide_or_another_try() {
        let mut s = guide();
        s.update(Event::Insert("/no/such/key.json".into()));
        s.update(Event::Enter);
        s.update(Event::FirebaseKeyChecked {
            revision: 1,
            result: Err(Refusal::FileNotFound),
            fixture: false,
        });
        assert_eq!(s.instant, InstantStage::Refused(Refusal::FileNotFound));
        assert_eq!(s.key_input.value(), "/no/such/key.json", "the field keeps what was typed");
        assert_eq!(
            s.update(Event::Enter),
            vec![Effect::CheckFirebaseKey { revision: 2 }],
            "a file that was not found: try again"
        );
        s.update(Event::FirebaseKeyChecked {
            revision: 2,
            result: Err(Refusal::KeyRejected),
            fixture: false,
        });
        assert_eq!(s.update(Event::Enter), vec![], "a rejected key goes back to the guide");
        assert_eq!(s.instant, InstantStage::Guide);
        assert_eq!(s.notifications.mode, Off);
    }

    #[test]
    fn a_key_for_another_project_asks_before_it_replaces_the_current_one() {
        let mut s = picker();
        s.committed.mode = Instant;
        s.committed_project = Some("karga-1234".into());
        s.notifications = s.committed;
        s.update(Event::Up);
        s.update(Event::Up);
        s.update(Event::Enter);
        // Step 2 of 2 opens on the link; "use a file already on this computer" leads to the field.
        s.update(Event::Enter);
        s.update(Event::Enter);
        s.update(Event::Insert("{\"project_id\":\"other-9876\"}".into()));
        s.update(Event::Enter);
        s.update(answer("other-9876"));
        assert_eq!(s.instant, InstantStage::ProjectChange);
        assert_eq!((s.selection, s.choices()), (0, 2), "keep the current key is the default");
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!((s.step, s.instant), (Step::Notifications, InstantStage::Intro));
        assert!(s.staged_key().is_empty(), "the other project's key is not kept");
        assert_eq!(s.notifications.mode, Instant);
    }

    #[test]
    fn a_verified_replacement_is_staged_only_on_verify_and_replace() {
        let mut s = picker();
        s.committed.mode = Instant;
        s.committed_project = Some("karga-1234".into());
        s.notifications = s.committed;
        s.update(Event::Up);
        s.update(Event::Up);
        s.update(Event::Enter);
        // Step 2 of 2 opens on the link; "use a file already on this computer" leads to the field.
        s.update(Event::Enter);
        s.update(Event::Enter);
        s.update(Event::Insert("{\"project_id\":\"other-9876\"}".into()));
        s.update(Event::Enter);
        s.update(answer("other-9876"));
        s.update(Event::Down);
        s.update(Event::Enter);
        assert_eq!((s.step, s.key_project.as_str()), (Step::Modules, "other-9876"));
        assert!(s.staged_key().contains("other-9876"));
    }

    #[test]
    fn turning_off_a_committed_mode_asks_first() {
        let mut s = picker();
        s.committed.mode = Time;
        s.update(Event::Enter);
        assert!(s.confirm_off);
        assert_eq!((s.selection, s.choices()), (0, 2));
        assert_eq!(s.update(Event::Enter), vec![], "keep the current mode");
        assert_eq!((s.step, s.confirm_off, s.notifications.mode), (Step::Modules, false, Off));
        let mut s = picker();
        s.committed.mode = Time;
        s.update(Event::Enter);
        s.update(Event::Down);
        s.update(Event::Enter);
        assert_eq!((s.step, s.notifications.mode), (Step::Modules, Off));
        // Escape on the question stays on the picker and changes nothing.
        let mut s = picker();
        s.committed.mode = Time;
        s.update(Event::Enter);
        s.update(Event::Escape);
        assert_eq!((s.step, s.confirm_off, s.selection), (Step::Notifications, false, 2));
    }

    #[test]
    fn leaving_instant_drops_the_typed_key_and_ctrl_c_cancels_a_check() {
        let mut s = Setup::preview(Scenario::Ready);
        s.persistent = true;
        s.step = Step::NotificationsInstant;
        s.instant = InstantStage::Guide;
        s.update(Event::Insert("{\"project_id\":\"karga-1234\"}".into()));
        assert_eq!(s.update(Event::Enter), vec![Effect::CheckFirebaseKey { revision: 1 }]);
        assert_eq!(s.update(Event::Interrupt), vec![Effect::SaveDraft]);
        assert_eq!((s.instant, s.key_pending), (InstantStage::Guide, false));
        // The cancelled check's answer is ignored.
        s.update(answer("karga-1234"));
        assert_eq!(s.instant, InstantStage::Guide);
        assert!(s.staged_key().is_empty());
        // Escape drops what was typed; the committed key is not this form's to touch.
        s.update(Event::Escape);
        assert_eq!(s.step, Step::Notifications);
        assert!(s.key_input.value().is_empty());
        assert!(s.staged_key().is_empty());
    }

    #[test]
    fn a_preview_answer_is_labelled_as_not_checked() {
        let mut s = guide();
        s.update(Event::Insert("{\"project_id\":\"karga-1234\"}".into()));
        s.update(Event::Enter);
        s.update(Event::FirebaseKeyChecked {
            revision: 1,
            result: Err(Refusal::Unreachable),
            fixture: true,
        });
        assert_eq!(s.instant, InstantStage::Refused(Refusal::Unreachable));
    }

    #[test]
    fn the_key_field_holds_a_whole_key_file_and_nothing_wider() {
        let long = "x".repeat(3000);
        let mut key = Input::limited("", true, 4096);
        key.insert(&long);
        assert_eq!(key.value().chars().count(), 3000);
        let mut url = Input::new("", false);
        url.insert(&long);
        assert_eq!(url.value().chars().count(), 2048);
        // Control characters never enter a field, so a pasted key file arrives minified.
        key.insert("{\n  \"a\": 1\n}");
        assert!(key.value().ends_with("{  \"a\": 1}"));
    }

    /// The rerun screen for a server committed with `mode`, whose key is (or
    /// is not) ready, with two phones that registered for notifications.
    fn manage(mode: crate::config::NotificationMode, ready: bool) -> Setup {
        let mut s = Setup::live();
        s.persistent = true;
        s.purpose = Purpose::Notifications;
        s.manage = true;
        s.committed = crate::settings::NotificationsChoice {
            mode,
            interval_minutes: 30,
        };
        s.committed_project = Some("karga-1234".into());
        s.key_project = "karga-1234".into();
        s.instant_ready = ready;
        s.phones = vec![("Pixel 9".into(), "fp-1".into()), ("Fold".into(), "fp-2".into())];
        s.go(Step::NotificationsManage);
        s
    }

    #[test]
    fn instant_management_takes_letter_keys_and_only_the_letters_it_shows() {
        use crate::fcm::TestOutcome;
        let mut s = manage(Instant, true);
        assert_eq!(s.choices(), 1, "letters, not a list");
        assert_eq!(s.update(Event::Insert("t".into())), vec![]);
        assert_eq!((s.step, s.choices()), (Step::NotificationsPhone, 2));
        s.update(Event::Down);
        assert_eq!(
            s.update(Event::Enter),
            vec![Effect::SendTest {
                revision: 1,
                device: 1
            }]
        );
        assert_eq!(
            (s.step, s.test_phone.as_str()),
            (Step::NotificationsTest, "Fold")
        );
        assert!(
            s.update(Event::Enter).is_empty(),
            "nothing to press while the test is being sent"
        );
        s.update(Event::TestSent {
            revision: 0,
            outcome: TestOutcome::Accepted,
            fixture: false,
        });
        assert!(
            s.test_outcome.is_none(),
            "an answer to an earlier test is not shown"
        );
        s.update(Event::TestSent {
            revision: 1,
            outcome: TestOutcome::NotRegistered,
            fixture: false,
        });
        assert_eq!(s.test_outcome, Some(TestOutcome::NotRegistered));
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!(s.step, Step::NotificationsManage);

        assert_eq!(s.update(Event::Insert("x".into())), vec![]);
        assert_eq!((s.step, s.choices()), (Step::NotificationsRemove, 2));
        s.update(Event::Escape);
        assert_eq!(s.step, Step::NotificationsManage, "esc keeps the key");
        s.key_json = Zeroizing::new(serde_json::json!({ "project_id": "karga-1234" }).to_string());
        s.update(Event::Insert("x".into()));
        s.update(Event::Down);
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!(
            (s.step, s.notifications.mode, s.manage),
            (Step::Modules, Off, false)
        );
        assert!(s.key_json.is_empty(), "a staged key goes with the removed one");

        let mut s = manage(Instant, true);
        assert_eq!(s.update(Event::Insert("r".into())), vec![]);
        assert_eq!(
            (s.step, s.instant),
            (Step::NotificationsInstant, InstantStage::Upload),
            "a new key starts with the link"
        );
        assert_eq!(
            s.update(Event::Enter),
            vec![],
            "or a file already on this computer"
        );
        assert_eq!(s.instant, InstantStage::Guide);
        s.update(Event::Escape);
        assert_eq!(
            s.step,
            Step::NotificationsManage,
            "back to the actions, not to the menu"
        );

        let mut s = manage(Instant, true);
        s.update(Event::Insert("m".into()));
        assert_eq!(s.step, Step::Notifications);
        assert_eq!(s.selection, 0, "the committed mode is the one offered");
        s.update(Event::Escape);
        assert_eq!(s.step, Step::NotificationsManage);

        let mut s = manage(Instant, false);
        assert_eq!(
            s.update(Event::Insert("t".into())),
            vec![],
            "dimmed: no test while the key needs attention"
        );
        assert_eq!(s.step, Step::NotificationsManage);
        assert_eq!(
            s.update(Event::Insert("c".into())),
            vec![Effect::CheckCommittedKey { revision: 1 }]
        );
        assert_eq!(
            (s.step, s.instant),
            (Step::NotificationsInstant, InstantStage::Checking)
        );
        s.update(answer("karga-1234"));
        assert_eq!(s.instant, InstantStage::Verified);
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!((s.step, s.notifications.mode), (Step::Modules, Instant));
        assert!(s.key_verified);
    }

    #[test]
    fn a_key_from_a_file_offers_to_delete_it_and_only_the_second_choice_does() {
        let path = "/home/me/Downloads/karga-key.json";
        // A typed path is remembered as where the key came from.
        let mut s = guide();
        s.key_input = Input::limited(path, true, KEY_FIELD_LIMIT);
        s.update(Event::Enter);
        assert!(s.key_pending, "the path goes to the check");
        s.update(answer("karga-1234"));
        assert_eq!(s.instant, InstantStage::Verified);
        assert_eq!(s.key_source.as_deref(), Some(std::path::Path::new(path)));
        assert_eq!(s.selection, 0, "Continue, never the delete choice");
        assert_eq!(s.choices(), 2);
        s.update(Event::Enter);
        assert_eq!(s.step, Step::Modules);
        assert!(!s.delete_key_source, "Continue keeps the file");

        // The second choice asks for it. The deletion itself waits for the save.
        let mut s = guide();
        s.key_input = Input::limited(path, true, KEY_FIELD_LIMIT);
        s.update(Event::Enter);
        s.update(answer("karga-1234"));
        s.update(Event::Down);
        s.update(Event::Enter);
        assert_eq!(s.step, Step::Modules);
        assert!(s.delete_key_source);

        // A pasted key, like one sent from another device, names no file to delete.
        let mut s = guide();
        s.key_input = Input::limited("{\"project_id\":\"karga-1234\"}", true, KEY_FIELD_LIMIT);
        s.update(Event::Enter);
        s.update(answer("karga-1234"));
        assert_eq!(s.instant, InstantStage::Verified);
        assert!(s.key_source.is_none());
        assert_eq!(s.choices(), 1);

        // A refused check forgets where the key was to come from.
        let mut s = guide();
        s.key_input = Input::limited(path, true, KEY_FIELD_LIMIT);
        s.key_source = Some(std::path::PathBuf::new());
        s.update(Event::Enter);
        s.update(Event::FirebaseKeyChecked {
            revision: s.key_revision,
            result: Err(crate::notifications::Refusal::FileNotFound),
            fixture: false,
        });
        assert!(s.key_source.is_none());
    }

    #[test]
    fn time_based_management_is_a_list_of_two_that_comes_back_to_itself() {
        let mut s = manage(Time, false);
        assert_eq!(s.choices(), 2);
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!(s.step, Step::NotificationsTime);
        assert_eq!(s.selection, 1, "the committed interval is the one offered");
        s.update(Event::Down);
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!(
            (s.step, s.notifications.interval_minutes),
            (Step::NotificationsInterval, 60)
        );
        assert_eq!(s.update(Event::Escape), vec![]);
        assert_eq!(
            (s.step, s.notifications.interval_minutes),
            (Step::NotificationsTime, 60),
            "the staged interval is kept while it is being changed"
        );
        s.update(Event::Enter);
        assert_eq!(
            (s.step, s.notifications.interval_minutes),
            (Step::NotificationsInterval, 60),
            "the staged interval is the one offered again"
        );
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!(s.step, Step::Modules);
        assert_eq!(
            s.committed.interval_minutes, 30,
            "what is committed stands until it is saved"
        );

        let mut s = manage(Time, false);
        s.update(Event::Down);
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!(s.step, Step::Notifications);
        s.update(Event::Up);
        assert_eq!(s.update(Event::Enter), vec![]);
        assert_eq!(s.step, Step::NotificationsInstant);
        s.update(Event::Escape);
        assert_eq!(
            s.step,
            Step::NotificationsManage,
            "back to the actions it came from"
        );
        s.update(Event::Escape);
        assert_eq!(s.step, Step::Existing);
    }

    #[test]
    fn a_server_with_notifications_off_has_no_letters_and_goes_back_to_the_menu() {
        let mut s = manage(Off, false);
        assert_eq!(
            s.update(Event::Insert("t".into())),
            vec![],
            "nothing is committed: no letters"
        );
        s.go(Step::Notifications);
        s.update(Event::Escape);
        assert_eq!(s.step, Step::Existing);
    }

    #[test]
    fn interrupt_while_a_test_is_sent_leaves_no_answer_waiting() {
        use crate::fcm::TestOutcome;
        let mut s = manage(Instant, true);
        s.update(Event::Insert("t".into()));
        s.update(Event::Enter);
        assert!(s.test_pending);
        s.update(Event::Interrupt);
        assert!(!s.test_pending, "Ctrl-C closes the wizard; no answer is waited for");
        s.update(Event::TestSent {
            revision: 1,
            outcome: TestOutcome::Accepted,
            fixture: false,
        });
        assert!(s.test_outcome.is_none(), "the late answer is dropped");
    }

    #[test]
    fn a_rerun_that_saves_never_waits_for_a_phone_to_pair() {
        // Pairing after the install step belongs to the first setup's pair page.
        // A rerun skips that page, so it must not reach the install step asking to pair.
        let fresh = Setup::live();
        assert_eq!(fresh.pair, PairChoice::Later);
        for purpose in [Purpose::Dictation, Purpose::Profile, Purpose::Notifications] {
            let mut rerun = Setup::live();
            rerun.purpose = purpose;
            rerun.persistent = true;
            rerun.go(Step::Review);
            assert_eq!(rerun.update(Event::Enter), vec![Effect::SaveSettings]);
            assert_eq!(rerun.pair, PairChoice::Later);
        }
    }

    #[test]
    fn instant_chosen_again_on_a_ready_server_asks_for_no_key() {
        let mut s = picker();
        s.instant_ready = true;
        s.committed.mode = Instant;
        s.committed_project = Some("karga-1234".into());
        s.notifications = s.committed;
        // Manage › Change notification mode starts from what is committed: nothing staged.
        s.discard_staged_key();
        s.go(Step::Notifications);
        assert_eq!((s.selection, s.notifications.mode), (0, Instant));
        assert_eq!(s.update(Event::Enter), vec![], "nothing is asked of Google");
        assert_eq!((s.step, s.instant), (Step::Modules, InstantStage::Intro));
        assert!(s.staged_key().is_empty(), "no key is read into the wizard");
        assert_eq!(s.key_project, "karga-1234", "the committed key's project names the mode");
    }
}
