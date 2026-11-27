//! Versioned, explicit persistence schemas. Drafts cannot contain credential values.
use super::{Error, Result};
use serde::{Deserialize, Serialize};
use zeroize::{Zeroize, Zeroizing};

pub const VERSION: u32 = 1;
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Endpoint {
    pub url: String,
    pub model: String,
}
impl Endpoint {
    pub fn validate(&self) -> Result<()> {
        endpoint_url(&self.url)?;
        if !safe_text(&self.model, 256) || self.model.is_empty() {
            return Err(Error::InvalidModel);
        }
        Ok(())
    }
}
/// Syntax/destination validation only: this never proves an audio capability.
pub fn endpoint_url(value: &str) -> Result<url::Url> {
    if !safe_text(value, 2048) || value.chars().any(|c| c.is_whitespace()) || value.contains('\\') {
        return Err(Error::InvalidUrl);
    }
    let (_, rest) = value.split_once("://").ok_or(Error::InvalidUrl)?;
    if rest
        .split(['/', '?', '#'])
        .next()
        .is_some_and(|authority| authority.contains('@'))
    {
        return Err(Error::InvalidUrl);
    }
    let url = url::Url::parse(value).map_err(|_| Error::InvalidUrl)?;
    if !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
    {
        return Err(Error::InvalidUrl);
    }
    let loopback = match url.host() {
        Some(url::Host::Ipv4(ip)) => ip.is_loopback(),
        Some(url::Host::Ipv6(ip)) => ip.is_loopback(),
        Some(url::Host::Domain(host)) => host.eq_ignore_ascii_case("localhost"),
        _ => false,
    };
    if url.host().is_none() || !(url.scheme() == "https" || (url.scheme() == "http" && loopback)) {
        return Err(Error::InvalidUrl);
    }
    // Reject encoded controls/authority delimiters as well as literal credential syntax.
    let lower = value.to_ascii_lowercase();
    if ["%00", "%0a", "%0d", "%40"]
        .iter()
        .any(|s| lower.contains(s))
    {
        return Err(Error::InvalidUrl);
    }
    Ok(url)
}
pub fn safe_text(value: &str, max: usize) -> bool {
    value.len() <= max
        && !value
            .chars()
            .any(|c| c.is_control() || matches!(c,'\u{202a}'..='\u{202e}'|'\u{2066}'..='\u{2069}'))
}
pub fn profile_name(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 64
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
        && !value.starts_with('.')
}

/// The profile this setup may ask to create new: the daily `karga`, or a second identity's own (K67).
fn dedicated() -> &'static str {
    crate::identity::dedicated_profile()
}

/// Pure, for tests: a new profile may only be requested under the dedicated name.
pub(super) fn creatable(profile: &str, dedicated: &str) -> bool {
    profile == dedicated
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "mode", rename_all = "snake_case", deny_unknown_fields)]
pub enum Cleanup {
    Raw,
    SameServer { model: String },
    DifferentServer { endpoint: Endpoint },
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Dictation {
    /// Local karga-whisper or the user's API (K51). Documents from before the choice were API endpoints.
    #[serde(default)]
    pub provider: crate::config::SpeechProvider,
    pub speech: Endpoint,
    pub cleanup: Cleanup,
}
/// The notification mode this server runs, as the wizard commits it. The
/// mode is the server's own type, so the document and the server cannot
/// disagree about what a mode means.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct NotificationsChoice {
    pub mode: crate::config::NotificationMode,
    /// Read for Time-based only: one of 15, 30 or 60 minutes.
    pub interval_minutes: u32,
}
impl Default for NotificationsChoice {
    fn default() -> Self {
        Self {
            mode: crate::config::NotificationMode::Off,
            interval_minutes: 15,
        }
    }
}
impl NotificationsChoice {
    pub const INTERVALS: [u32; 3] = [15, 30, 60];

    pub fn validate(&self) -> Result<()> {
        if self.mode == crate::config::NotificationMode::Time
            && !Self::INTERVALS.contains(&self.interval_minutes)
        {
            return Err(Error::Corrupt);
        }
        Ok(())
    }
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Settings {
    pub profile: String,
    pub create_profile: bool,
    pub dictation: Option<Dictation>,
    // v1 records only honest validation state; only S3/S4 may introduce verified metadata.
    pub validation: Validation,
    // Absent in documents from before notification choices: Off.
    #[serde(default)]
    pub notifications: NotificationsChoice,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Validation {
    Unverified,
}
impl Settings {
    pub fn validate(&self) -> Result<()> {
        self.notifications.validate()?;
        if !profile_name(&self.profile) || (self.create_profile && !creatable(&self.profile, dedicated())) {
            return Err(Error::InvalidProfile);
        }
        if let Some(d) = &self.dictation {
            d.speech.validate()?;
            match &d.cleanup {
                Cleanup::SameServer { model } if model.is_empty() || !safe_text(model, 256) => {
                    return Err(Error::InvalidModel)
                }
                Cleanup::DifferentServer { endpoint } => endpoint.validate()?,
                _ => {}
            }
        }
        Ok(())
    }
}
/// Private key values never implement Debug or Clone. Serialization is used ONLY by the credential store.
#[derive(Default, Serialize, Deserialize)]
#[serde(transparent)]
pub struct Secret(String);
impl Secret {
    pub fn new(mut value: String) -> Result<Self> {
        if !safe_text(&value, 4096) {
            value.zeroize();
            return Err(Error::InvalidCredential);
        }
        Ok(Self(value))
    }
    pub fn expose(&self) -> &str {
        &self.0
    }
}
impl Drop for Secret {
    fn drop(&mut self) {
        self.0.zeroize();
    }
}
#[derive(Default, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Credentials {
    pub speech: Secret,
    pub cleanup: Secret,
    // The Firebase service-account key, for Instant only. It lives here,
    // never in the settings or a draft.
    #[serde(default)]
    pub firebase_key: Secret,
}
impl Credentials {
    pub fn validate(&self) -> Result<()> {
        if !safe_text(self.speech.expose(), 4096)
            || !safe_text(self.cleanup.expose(), 4096)
            || !safe_text(self.firebase_key.expose(), 4096)
        {
            return Err(Error::InvalidCredential);
        }
        Ok(())
    }
    pub fn encode(&self) -> Result<Zeroizing<Vec<u8>>> {
        Ok(Zeroizing::new(
            serde_json::to_vec(self).map_err(|_| Error::Corrupt)?,
        ))
    }
}
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Checkpoint {
    Welcome,
    Modules,
    Profile,
    Network,
    Speech,
    Cleanup,
    Review,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Purpose {
    Setup,
    Dictation,
    Profile,
    /// A rerun from "Manage notifications": only notifications change.
    Notifications,
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Draft {
    pub version: u32,
    pub base_revision: Option<String>,
    pub purpose: Purpose,
    pub checkpoint: Checkpoint,
    pub profile: String,
    pub create_profile: bool,
    pub dictation: bool,
    /// K51: local karga-whisper was chosen. Absent in older drafts: an API.
    #[serde(default)]
    pub speech_local: bool,
    /// The local model chosen (`dictation::local::MODELS`). Absent in older drafts: the default.
    #[serde(default)]
    pub local_model: String,
    pub speech_url: String,
    pub speech_model: String,
    pub cleanup_model: String,
    pub cleanup_mode: u8,
    // Only booleans: new keys must be re-entered after resuming, never silently discarded.
    pub speech_key_needed: bool,
    pub clear_speech_key: bool,
    // Absent in drafts from before notification choices: Off, no key needed.
    #[serde(default)]
    pub notifications: NotificationsChoice,
    // A Firebase key must be pasted again after resuming, never restored.
    #[serde(default)]
    pub firebase_key_needed: bool,
}
impl Draft {
    pub fn validate(&self) -> Result<()> {
        if self.version != VERSION {
            return Err(Error::Version);
        }
        if self.base_revision.as_deref().is_some_and(|r| !revision(r)) {
            return Err(Error::Corrupt);
        }
        if !profile_name(&self.profile) || (self.create_profile && !creatable(&self.profile, dedicated())) {
            return Err(Error::InvalidProfile);
        }
        if !self.speech_url.is_empty() {
            endpoint_url(&self.speech_url)?;
        }
        if !safe_text(&self.speech_model, 256)
            || (!self.local_model.is_empty() && !profile_name(&self.local_model))
            || !safe_text(&self.cleanup_model, 256)
            || self.cleanup_mode > 2
        {
            return Err(Error::Corrupt);
        }
        self.notifications.validate()?;
        Ok(())
    }
}
pub fn revision(value: &str) -> bool {
    value.len() == 32
        && value
            .bytes()
            .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
}
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Manifest {
    pub version: u32,
    pub revision: String,
    pub credentials_file: String,
    pub settings: Settings,
}
impl Manifest {
    pub fn validate(&self) -> Result<()> {
        if self.version != VERSION {
            return Err(Error::Version);
        }
        if !revision(&self.revision)
            || self.credentials_file != format!("credentials-{}.json", self.revision)
        {
            return Err(Error::Corrupt);
        }
        self.settings.validate()
    }
}
