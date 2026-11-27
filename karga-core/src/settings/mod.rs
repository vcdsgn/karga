//! Private, versioned Karga operator storage; independent of the legacy Vexline configuration.
//! This module performs local IO only. Saving settings neither installs nor validates a backend.
mod fs;
mod model;
pub use model::*;
use serde::{Deserialize, Serialize};
use std::{
    env, fmt,
    fs::File,
    path::{Path, PathBuf},
};
use zeroize::Zeroizing;
pub type Result<T> = std::result::Result<T, Error>;
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Error {
    UnsafePath,
    UnsafeFile,
    Permissions,
    Busy,
    Io,
    Durability,
    TooLarge,
    Corrupt,
    Version,
    Conflict,
    StaleDraft,
    InvalidUrl,
    InvalidModel,
    InvalidProfile,
    InvalidCredential,
}
impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(match self {
        Self::UnsafePath=>"Storage needs an absolute, owned path without symlinks or unsafe ancestors.",
        Self::UnsafeFile=>"Storage refused an unsafe file (symlink or non-regular file).",
        Self::Permissions=>"Karga directories must be owned and 0700; files must be owned, single-link and 0600.",
        Self::Busy=>"Another setup session is using this storage. Close it and try again.",
        Self::Io=>"Private settings IO failed; existing settings have not intentionally been replaced.",
        Self::Durability=>"The rename completed but disk synchronization failed. Reopen setup to check the saved revision.",
        Self::TooLarge=>"Settings exceed the private storage size limit.",
        Self::Corrupt=>"Settings are malformed or contain unsupported fields; nothing was overwritten.",
        Self::Version=>"This settings version is unsupported; nothing was overwritten.",
        Self::Conflict=>"Settings changed since this session began. Reopen setup before saving.",
        Self::StaleDraft=>"The draft belongs to a different settings revision; current settings are unchanged.",
        Self::InvalidUrl=>"Use HTTPS, or HTTP on loopback, with no credentials, query or fragment in the URL.",
        Self::InvalidModel=>"Enter a model name without control characters (up to 256 bytes).",
        Self::InvalidProfile=>"The profile name is invalid; only a new karga profile may be requested.",
        Self::InvalidCredential=>"Credential data is invalid or appears in a non-secret setting.",
    })
    }
}
impl std::error::Error for Error {}
#[derive(Clone)]
pub struct Paths {
    pub config: PathBuf,
    pub state: PathBuf,
}
impl Paths {
    pub fn from_environment() -> Result<Self> {
        if crate::identity::is_second() {
            // A second identity keeps its store to itself (K67): the user's XDG folders do not apply to it.
            let home = crate::identity::home().map_err(|_| Error::UnsafePath)?;
            return Self::resolve(Some(home.as_path()), None, None);
        }
        Self::resolve(
            env::var_os("HOME").as_deref().map(Path::new),
            env::var_os("XDG_CONFIG_HOME").as_deref().map(Path::new),
            env::var_os("XDG_STATE_HOME").as_deref().map(Path::new),
        )
    }
    /// Pure resolution is separately testable without changing process-wide environment.
    pub fn resolve(
        home: Option<&Path>,
        config: Option<&Path>,
        state: Option<&Path>,
    ) -> Result<Self> {
        fn base(explicit: Option<&Path>, home: Option<&Path>, suffix: &str) -> Result<PathBuf> {
            let p = match explicit.filter(|p| !p.as_os_str().is_empty()) {
                Some(p) => p.to_owned(),
                None => home
                    .filter(|h| h.is_absolute())
                    .ok_or(Error::UnsafePath)?
                    .join(suffix),
            };
            if !p.is_absolute()
                || p.components()
                    .any(|c| matches!(c, std::path::Component::ParentDir))
            {
                return Err(Error::UnsafePath);
            }
            Ok(p.join("karga"))
        }
        Ok(Self {
            config: base(config, home, ".config")?,
            state: base(state, home, ".local/state")?,
        })
    }
    pub fn sandbox(root: &Path) -> Result<Self> {
        if !root.is_absolute() {
            return Err(Error::UnsafePath);
        }
        Ok(Self {
            config: root.join("config/karga"),
            state: root.join("state/karga"),
        })
    }
}
pub struct Loaded {
    pub revision: String,
    pub settings: Settings,
    pub credentials: Credentials,
}
pub struct Store {
    config: fs::Directory,
    state: fs::Directory,
    // Locks stay held through the whole setup session, including all reads and effects.
    _config_lock: File,
    _draft_lock: File,
}
impl Store {
    pub fn open(paths: &Paths) -> Result<Self> {
        let config = fs::Directory::open(&paths.config)?;
        let config_lock = config.lock(".settings.lock")?;
        let state = fs::Directory::open(&paths.state)?;
        let draft_lock = state.lock(".draft.lock")?;
        Ok(Self {
            config,
            state,
            _config_lock: config_lock,
            _draft_lock: draft_lock,
        })
    }
    fn manifest(&self) -> Result<Option<model::Manifest>> {
        let Some(bytes) = self.config.read("settings.json")? else {
            return Ok(None);
        };
        check_version(&bytes)?;
        let manifest: model::Manifest = decode(&bytes)?;
        manifest.validate()?;
        Ok(Some(manifest))
    }
    pub fn load(&self) -> Result<Option<Loaded>> {
        let Some(m) = self.manifest()? else {
            return Ok(None);
        };
        let bytes = self
            .config
            .read(&m.credentials_file)?
            .ok_or(Error::Corrupt)?;
        let credentials: Credentials = decode(&bytes)?;
        validate_pair(&m.settings, &credentials)?;
        Ok(Some(Loaded {
            revision: m.revision,
            settings: m.settings,
            credentials,
        }))
    }
    pub fn load_draft(&self) -> Result<Option<Draft>> {
        let Some(bytes) = self.state.read("draft.json")? else {
            return Ok(None);
        };
        check_version(&bytes)?;
        let draft: Draft = decode(&bytes)?;
        draft.validate()?;
        // Both settings and credentials are checked before offering a resume.
        let current = self.load()?;
        if draft.base_revision.as_deref() != current.as_ref().map(|c| c.revision.as_str()) {
            return Err(Error::StaleDraft);
        }
        Ok(Some(draft))
    }
    pub fn save_draft(&self, draft: &Draft) -> Result<()> {
        draft.validate()?;
        let current = self.load()?;
        if draft.base_revision.as_deref() != current.as_ref().map(|c| c.revision.as_str()) {
            return Err(Error::Conflict);
        }
        if let Some(c) = current {
            let fields = [
                draft.profile.as_str(),
                draft.speech_url.as_str(),
                draft.speech_model.as_str(),
                draft.cleanup_model.as_str(),
            ];
            // Compare raw values, not JSON keys/escaping: custody keys must not leak into draft fields.
            for key in [
                c.credentials.speech.expose(),
                c.credentials.cleanup.expose(),
                c.credentials.firebase_key.expose(),
            ] {
                if !key.is_empty() && fields.iter().any(|value| value.contains(key)) {
                    return Err(Error::InvalidCredential);
                }
            }
        }
        self.state.write("draft.json", &encode(draft)?)
    }
    pub fn clear_draft(&self) -> Result<()> {
        self.state.remove("draft.json")
    }
    /// The manifest rename is the commit point. New credentials are durable FIRST.
    /// A crash before it leaves the old revision usable, possibly with one private orphan.
    /// A crash after it leaves a complete new pair. Old credential cleanup is best-effort.
    pub fn commit(
        &self,
        expected: Option<&str>,
        settings: Settings,
        credentials: &Credentials,
    ) -> Result<String> {
        validate_pair(&settings, credentials)?;
        let old = self.load()?;
        if old.as_ref().map(|v| v.revision.as_str()) != expected {
            return Err(Error::Conflict);
        }
        let revision = new_revision()?;
        let m = model::Manifest {
            version: VERSION,
            credentials_file: format!("credentials-{revision}.json"),
            revision: revision.clone(),
            settings,
        };
        self.config
            .write(&m.credentials_file, &credentials.encode()?)?;
        // On durability failure the manifest MAY have committed; keep the new credentials.
        if let Err(e) = self.config.write("settings.json", &encode(&m)?) {
            if e != Error::Durability {
                let _ = self.config.remove(&m.credentials_file);
            }
            return Err(e);
        }
        if let Some(old) = old {
            let _ = self
                .config
                .remove(&format!("credentials-{}.json", old.revision));
        }
        // Do not report a committed manifest as an unsuccessful save if draft cleanup fails.
        // A stale draft is refused on next entry, never reapplied over current settings.
        let _ = self.clear_draft();
        Ok(revision)
    }
}
fn validate_pair(settings: &Settings, credentials: &Credentials) -> Result<()> {
    settings.validate()?;
    credentials.validate()?;
    let mut fields = vec![settings.profile.as_str()];
    if let Some(d) = &settings.dictation {
        fields.extend([d.speech.url.as_str(), d.speech.model.as_str()]);
        match &d.cleanup {
            Cleanup::SameServer { model } => fields.push(model),
            Cleanup::DifferentServer { endpoint } => {
                fields.extend([endpoint.url.as_str(), endpoint.model.as_str()])
            }
            Cleanup::Raw => {}
        }
        if !matches!(d.cleanup, Cleanup::DifferentServer { .. })
            && !credentials.cleanup.expose().is_empty()
        {
            return Err(Error::InvalidCredential);
        }
    } else if !credentials.speech.expose().is_empty() || !credentials.cleanup.expose().is_empty() {
        return Err(Error::InvalidCredential);
    }
    // Instant is the only mode that runs with a Firebase key, and it cannot
    // run without one.
    let needs_firebase_key = settings.notifications.mode == crate::config::NotificationMode::Instant;
    if needs_firebase_key == credentials.firebase_key.expose().is_empty() {
        return Err(Error::InvalidCredential);
    }
    for key in [
        credentials.speech.expose(),
        credentials.cleanup.expose(),
        credentials.firebase_key.expose(),
    ] {
        if !key.is_empty() && fields.iter().any(|f| f.contains(key)) {
            return Err(Error::InvalidCredential);
        }
    }
    Ok(())
}
fn encode<T: Serialize>(value: &T) -> Result<Zeroizing<Vec<u8>>> {
    Ok(Zeroizing::new(
        serde_json::to_vec_pretty(value).map_err(|_| Error::Corrupt)?,
    ))
}
fn check_version(bytes: &[u8]) -> Result<()> {
    // Unknown fields are skipped, not allocated into an unzeroized JSON Value tree.
    #[derive(Deserialize)]
    struct Header {
        version: u32,
    }
    let header: Header = decode(bytes)?;
    if header.version != VERSION {
        return Err(Error::Version);
    }
    Ok(())
}
fn decode<'a, T: Deserialize<'a>>(bytes: &'a [u8]) -> Result<T> {
    serde_json::from_slice(bytes).map_err(|_| Error::Corrupt)
}
fn new_revision() -> Result<String> {
    let mut bytes = [0u8; 16];
    getrandom::getrandom(&mut bytes).map_err(|_| Error::Io)?;
    Ok(bytes.iter().map(|b| format!("{b:02x}")).collect())
}

#[cfg(test)]
mod tests;
