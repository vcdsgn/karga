//! Configuration: TOML file + env overlay (KARGA_DASHBOARD_TOKEN wins).
//! Device allowlist: named entries (written by `karga-core pair`) with
//! bare-string back-compat; mutations go through [`write_devices`] which
//! rewrites the file atomically at mode 0600.

use anyhow::{Context, Result};
use ed25519_dalek::VerifyingKey;
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::sync::{Arc, RwLock};

#[derive(Debug, Clone, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Config {
    pub bind: String,
    pub upstream: String,
    /// The default bot (K68): the Hermes profile the wizard saved. Every paired phone reaches it, the dashboard
    /// runs in it, and it is where a frame that names no profile goes (`profile_guard`). Absent in configs written
    /// before K68: `default`, which is where those servers' phone chats already went.
    #[serde(default = "default_profile")]
    pub profile: String,
    /// The other bots a paired phone may reach (karga-dev #9, #14): Hermes profiles by name, in the order the
    /// phone lists them. Opt-in per bot: with no list a phone reaches `profile` only. Each must be a profile the
    /// machine has; whether the gateway serves it is Hermes' own word (`bots.rs`).
    #[serde(default)]
    pub bots: Vec<String>,
    #[serde(default)]
    pub dashboard_token: String,
    #[serde(default)]
    pub devices: Vec<DeviceEntry>,
    #[serde(default = "default_idle")]
    pub idle_timeout_secs: u64,
    /// `[dictation]` (K50): the speech provider this server forwards
    /// phone audio to. Absent section = dictation off.
    #[serde(default)]
    pub dictation: Option<DictationConfig>,
    /// Hermes locale file the Stop-notice endpoint reads (B1). Default:
    /// the installed Hermes' `locales/en.yaml` (`~/.hermes/hermes-agent`).
    #[serde(default = "default_locale_file")]
    pub locale_file: PathBuf,
    /// Installed Hermes checkout the command-menu endpoint reads (C1). The
    /// Telegram menu builder is imported one-shot, read-only, with the
    /// checkout's own venv (`<root>/venv/bin/python3`) from `<root>` as cwd.
    #[serde(default = "default_hermes_root")]
    pub hermes_root: PathBuf,
    /// Session-scoped media relay (M1, `docs/contracts/media.md`). Absent
    /// section = documented defaults; every key optional.
    #[serde(default)]
    pub media: MediaConfig,
    /// Push-wake sender + observer (N12, `docs/contracts/push-wake.md`).
    /// Absent section = fully disabled; every key optional with the
    /// contract §7 defaults (safe-by-default: `dry_run = true`).
    #[serde(default)]
    pub push: PushConfig,
    /// `[notifications]` (K44): the per-server notification mode and the
    /// Time-based check interval. Absent on older configs; the mode then
    /// follows `[push] enabled` (an enabled push pipeline was Instant).
    #[serde(default)]
    pub notifications: NotificationsConfig,
}

/// `[media]` table (M1 + M2): claim TTL, byte ceiling, per-device claim
/// limits, and the M2 rate budgets that isolate media from the chat
/// handshake. Defaults mirror the dashboard's own caps — see
/// `docs/contracts/media.md` §5.
#[derive(Debug, Clone, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct MediaConfig {
    /// Lifetime of a `media_id` claim.
    #[serde(default = "default_media_ttl")]
    pub claim_ttl_secs: u64,
    /// Whole-file byte ceiling — matches the dashboard's
    /// `_MANAGED_FILE_MAX_BYTES` (100 MiB) by default.
    #[serde(default = "default_media_max_bytes")]
    pub max_bytes: u64,
    /// Live claims one device may hold at once.
    #[serde(default = "default_media_claims_per_device")]
    pub claims_per_device: usize,
    /// Per-device claim token bucket: burst size and refill (M2: 40/5 —
    /// M1's 10/1 starved a cold chat's thumbnail burst).
    #[serde(default = "default_media_claim_burst")]
    pub claim_burst: u32,
    #[serde(default = "default_media_claim_refill")]
    pub claim_refill_per_sec: u32,
    /// Per-IP bucket for `GET /challenge?for=media` (M2) — media challenges
    /// never touch the chat handshake's `/challenge` budget.
    #[serde(default = "default_media_challenge_burst")]
    pub media_challenge_burst: u32,
    #[serde(default = "default_media_challenge_refill")]
    pub media_challenge_refill_per_sec: u32,
    /// Per-IP bucket for the claim/fetch routes (M2) — replaces the shared
    /// `limits.ws` bucket on those routes so a media burst cannot starve
    /// `/ws` upgrades or the other `/v1/...` routes.
    #[serde(default = "default_media_request_burst")]
    pub media_request_burst: u32,
    #[serde(default = "default_media_request_refill")]
    pub media_request_refill_per_sec: u32,
    /// Concurrent GET streams one device may hold (M2); the next answers
    /// 429 `rate_limited` until a slot frees (stream end or client abort).
    #[serde(default = "default_media_max_streams")]
    pub max_streams_per_device: usize,
    /// Slow-link floor for the stream deadline: `max(600 s, bytes / floor)`,
    /// capped at 3 h (M2). Bytes per second; must be > 0.
    #[serde(default = "default_media_min_stream_rate")]
    pub min_stream_bytes_per_sec: u64,
}

impl Default for MediaConfig {
    fn default() -> Self {
        Self {
            claim_ttl_secs: default_media_ttl(),
            max_bytes: default_media_max_bytes(),
            claims_per_device: default_media_claims_per_device(),
            claim_burst: default_media_claim_burst(),
            claim_refill_per_sec: default_media_claim_refill(),
            media_challenge_burst: default_media_challenge_burst(),
            media_challenge_refill_per_sec: default_media_challenge_refill(),
            media_request_burst: default_media_request_burst(),
            media_request_refill_per_sec: default_media_request_refill(),
            max_streams_per_device: default_media_max_streams(),
            min_stream_bytes_per_sec: default_media_min_stream_rate(),
        }
    }
}

fn default_media_ttl() -> u64 {
    600
}
fn default_media_max_bytes() -> u64 {
    100 * 1024 * 1024
}
fn default_media_claims_per_device() -> usize {
    64
}
fn default_media_claim_burst() -> u32 {
    40
}
fn default_media_claim_refill() -> u32 {
    5
}
fn default_media_challenge_burst() -> u32 {
    60
}
fn default_media_challenge_refill() -> u32 {
    10
}
fn default_media_request_burst() -> u32 {
    120
}
fn default_media_request_refill() -> u32 {
    20
}
fn default_media_max_streams() -> usize {
    6
}
fn default_media_min_stream_rate() -> u64 {
    50 * 1024
}

/// `[push]` table (N12, push-wake contract §7). Defaults: enabled off,
/// dry_run ON — the whole pipeline runs journal-only until Phase 4 flips
/// `dry_run` with V's Firebase project in place.
#[derive(Debug, Clone, Deserialize)]
#[serde(deny_unknown_fields, default)]
pub struct PushConfig {
    /// Master switch: false = push routes answer 503, observer/sender/sweep off.
    pub enabled: bool,
    /// Firebase service-account JSON (mode 600, outside the repo).
    pub service_account_file: PathBuf,
    /// Must match the JSON's project_id; boot-validated when enabled && !dry_run.
    pub project_id: String,
    /// Push state file (device tokens + sweep high-water marks). Never the
    /// tracked `config.toml`, never the live pairing config.
    pub state_file: PathBuf,
    /// Full pipeline with the FCM POST replaced by a journal line (Phases 0-2).
    pub dry_run: bool,
    /// Per-device minimum seconds between pushes (contract §4 rate limit).
    pub min_push_interval_secs: u64,
    /// Per-device soft hourly cap; beyond it log `push_capped` and skip.
    pub hourly_cap: u32,
    /// Completion-class trigger debounce (approvals skip it: 60 s deadline).
    pub debounce_secs: u64,
    /// Observer `gateway.ping` keepalive cadence.
    pub observer_ping_secs: u64,
    /// Observer `session.list` sweep cadence (the growth backstop).
    pub sweep_interval_secs: u64,
    /// Read and ignored since K68, so configs that carry it still load: the observer holds the Bot Chat of the
    /// server's own `profile`, the one its phones reach.
    pub profile: String,
    /// Where the wizard's key check caches the project's PUBLIC client
    /// settings (project number, Android app id, API key) for paired phones
    /// (`GET /v1/notifications`). Never the private key.
    pub client_file: PathBuf,
}

impl Default for PushConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            service_account_file: karga_config_dir().join("firebase-service-account.json"),
            project_id: String::new(),
            state_file: karga_config_dir().join("push-state.json"),
            dry_run: true,
            min_push_interval_secs: 30,
            hourly_cap: 20,
            debounce_secs: 10,
            observer_ping_secs: 60,
            sweep_interval_secs: 300,
            profile: "default".to_string(),
            client_file: karga_config_dir().join("firebase-client.json"),
        }
    }
}

/// `[notifications]` (K44). Mutually exclusive, chosen in `karga setup`,
/// never switched automatically: a refused key or a failed test does not
/// turn Instant into Time-based, and an unreachable server is not Off.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum NotificationMode {
    /// No notification service: no scheduled checks on the phone, no
    /// permission prompt. Replies still sync when Karga opens.
    Off,
    /// The user's own Firebase project carries a content-free wake-up
    /// signal; the `[push]` pipeline is the server half.
    Instant,
    /// The paired phone checks on the stored interval; no Firebase.
    Time,
}

impl NotificationMode {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Off => "off",
            Self::Instant => "instant",
            Self::Time => "time",
        }
    }
}

/// The intervals the wizard offers (F23) and Android's periodic scheduler
/// can honour without rounding.
pub const NOTIFICATION_INTERVALS: [u32; 3] = [15, 30, 60];

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize, Serialize)]
#[serde(deny_unknown_fields, default)]
pub struct NotificationsConfig {
    /// `None` until the wizard writes the table (older configs).
    pub mode: Option<NotificationMode>,
    /// Read only for [`NotificationMode::Time`]; one of
    /// [`NOTIFICATION_INTERVALS`].
    pub interval_minutes: u32,
}

impl Default for NotificationsConfig {
    fn default() -> Self {
        Self {
            mode: None,
            interval_minutes: 15,
        }
    }
}

impl NotificationsConfig {
    /// The mode in force. A config that predates the table keeps what it
    /// had: an enabled push pipeline was Instant, anything else Off.
    pub fn mode(&self, push_enabled: bool) -> NotificationMode {
        self.mode.unwrap_or(if push_enabled {
            NotificationMode::Instant
        } else {
            NotificationMode::Off
        })
    }
}

/// Where dictation goes (K50, K51), as `karga setup` chose it.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum SpeechProvider {
    /// karga-whisper on this computer, reached on loopback.
    Local,
    /// The user's OpenAI-compatible transcription API.
    #[default]
    Api,
}

/// `[dictation]` table (K50). Keys live in their own private files, never in this one.
#[derive(Debug, Clone, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct DictationConfig {
    pub provider: SpeechProvider,
    /// local: karga-whisper's base URL on loopback (`http://127.0.0.1:8905`).
    /// api: the OpenAI-compatible base URL (`https://api.example.com/v1`).
    pub url: String,
    /// api: the transcription model. local: unused.
    #[serde(default)]
    pub model: String,
    /// The provider's bearer key: karga-whisper's token, or the API key. An API without auth may omit it.
    #[serde(default)]
    pub key_file: Option<PathBuf>,
    /// 32 random bytes, hex, that sign each paired phone's dictation token.
    pub secret_file: PathBuf,
}

impl DictationConfig {
    pub fn validate(&self) -> Result<()> {
        let url = crate::settings::endpoint_url(&self.url)
            .map_err(|_| anyhow::anyhow!("[dictation] url {:?} is not a usable https URL (or http on loopback)", self.url))?;
        match self.provider {
            SpeechProvider::Local => {
                let loopback = match url.host() {
                    Some(url::Host::Ipv4(ip)) => ip.is_loopback(),
                    Some(url::Host::Ipv6(ip)) => ip.is_loopback(),
                    Some(url::Host::Domain(d)) => d.eq_ignore_ascii_case("localhost"),
                    None => false,
                };
                if !(loopback && url.scheme() == "http") {
                    anyhow::bail!("[dictation] local karga-whisper must be reached on loopback over http");
                }
            }
            SpeechProvider::Api => {
                if !crate::settings::safe_text(&self.model, 256) || self.model.is_empty() {
                    anyhow::bail!("[dictation] api needs a model name");
                }
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod default_path_tests {
    /// The defaults name no user: they resolve under whoever runs the server.
    #[test]
    fn hermes_defaults_follow_the_user_not_a_name() {
        std::env::remove_var("KARGA_HERMES_LOCALE");
        std::env::remove_var("KARGA_HERMES_ROOT");
        let home = std::path::PathBuf::from(std::env::var_os("HOME").expect("HOME is set"));
        assert_eq!(super::default_locale_file(), home.join(".hermes/hermes-agent/locales/en.yaml"));
        assert_eq!(super::default_hermes_root(), home.join(".hermes/hermes-agent"));
    }
}

/// Default locale file: the installed Hermes' `locales/en.yaml` (B1 endpoint
/// source; overridable per-box via the `locale_file` config key or
/// `KARGA_HERMES_LOCALE`).
pub(crate) fn default_locale_file() -> PathBuf {
    expand_tilde(PathBuf::from(
        std::env::var("KARGA_HERMES_LOCALE")
            .unwrap_or_else(|_| "~/.hermes/hermes-agent/locales/en.yaml".to_string()),
    ))
}

/// Default Hermes checkout root (C1 menu endpoint source; overridable
/// per-box via the `hermes_root` config key or `KARGA_HERMES_ROOT`).
pub(crate) fn default_hermes_root() -> PathBuf {
    expand_tilde(PathBuf::from(
        std::env::var("KARGA_HERMES_ROOT")
            .unwrap_or_else(|_| "~/.hermes/hermes-agent".to_string()),
    ))
}

/// `~/.config/karga` of whichever setup runs: the user's, or a second identity's own folder (K67).
fn karga_config_dir() -> PathBuf {
    crate::identity::home()
        .map(|home| home.join(".config/karga"))
        .unwrap_or_else(|_| PathBuf::from("~/.config/karga"))
}

/// `~/…` → `$HOME/…` (config paths are written for V's box). Hermes's paths: they keep the real home (K67).
fn expand_tilde(p: PathBuf) -> PathBuf {
    let s = p.to_string_lossy().to_string();
    if let Some(rest) = s.strip_prefix("~/") {
        if let Ok(home) = std::env::var("HOME") {
            return PathBuf::from(home).join(rest);
        }
    }
    p
}

/// One allowlist entry. New configs use `[{name = "phone", key = "…"}]`;
/// hand-written `devices = ["<b64>"]` still parses (AUDIT F11).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(untagged)]
pub enum DeviceEntry {
    Named { name: String, key: String },
    Bare(String),
}

impl DeviceEntry {
    pub fn key(&self) -> &str {
        match self {
            DeviceEntry::Named { key, .. } | DeviceEntry::Bare(key) => key,
        }
    }

    pub fn name(&self) -> Option<&str> {
        match self {
            DeviceEntry::Named { name, .. } => Some(name),
            DeviceEntry::Bare(_) => None,
        }
    }
}

fn default_idle() -> u64 {
    300
}

pub(crate) fn default_profile() -> String {
    "default".to_string()
}


pub fn config_path() -> PathBuf {
    std::env::var("KARGA_CONFIG").map(PathBuf::from).unwrap_or_else(|_| {
        // the installed default: this setup's Karga config (the user's, or a second identity's, K67),
        // not a file in the source tree. An unusable KARGA_HOME never lands in this fallback: both entry
        // points refuse it first (identity::check).
        crate::identity::home()
            .map(|home| home.join(".config/karga/karga.toml"))
            .unwrap_or_else(|_| PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("config.toml"))
    })
}

pub fn load() -> Result<Config> {
    let path = config_path();
    let mut cfg = load_raw(&path)?;

    if let Ok(tok) = std::env::var("KARGA_DASHBOARD_TOKEN") {
        if !tok.is_empty() {
            cfg.dashboard_token = tok;
        }
    }
    cfg.validate()?;
    Ok(cfg)
}

/// Parse a config file with no validation and no env overlay — for the
/// pairing CLI and the live allowlist reloader (which must work even when
/// the token comes from the daemon's env, not the file).
pub fn load_raw(path: &Path) -> Result<Config> {
    let raw =
        std::fs::read_to_string(path).with_context(|| format!("reading {}", path.display()))?;
    toml::from_str(&raw).with_context(|| format!("parsing {}", path.display()))
}

/// Parse just the `devices` array from a config file, tolerating unknown
/// top-level keys — the pairing CLI must not reject a config over fields
/// it doesn't touch. (The daemon's own parse stays strict.)
pub fn load_raw_entries(path: &Path) -> Result<Vec<DeviceEntry>> {
    let raw =
        std::fs::read_to_string(path).with_context(|| format!("reading {}", path.display()))?;
    let doc: toml::Value =
        toml::from_str(&raw).with_context(|| format!("parsing {}", path.display()))?;
    let empty = toml::Value::Array(Vec::new());
    let arr = doc.get("devices").unwrap_or(&empty);
    let list = arr.as_array().context("`devices` must be an array")?;
    list.iter()
        .map(|v| {
            v.clone()
                .try_into::<DeviceEntry>()
                .with_context(|| format!("bad device entry: {v}"))
        })
        .collect()
}

/// Parse the device allowlist out of a config file (live reload path).
pub fn load_raw_devices(path: &Path) -> Result<Vec<VerifyingKey>> {
    load_raw(path)?.device_keys()
}

/// Rewrite the `devices` array in `path`, preserving every other top-level
/// key. Comments are not preserved (TOML round-trip limitation). The file is
/// written to a sibling temp file and renamed into place at mode 0600, so a
/// crash mid-write never leaves a half-paired config behind.
pub fn write_devices(path: &Path, entries: &[DeviceEntry]) -> Result<()> {
    let raw =
        std::fs::read_to_string(path).with_context(|| format!("reading {}", path.display()))?;
    let mut doc: toml::Value =
        toml::from_str(&raw).with_context(|| format!("parsing {}", path.display()))?;
    let table = doc
        .as_table_mut()
        .with_context(|| format!("{} is not a TOML table", path.display()))?;
    table.insert(
        "devices".into(),
        toml::Value::Array(
            entries
                .iter()
                .map(|e| match e {
                    DeviceEntry::Named { name, key } => toml::Value::Table(
                        [
                            ("name".to_string(), toml::Value::String(name.clone())),
                            ("key".to_string(), toml::Value::String(key.clone())),
                        ]
                        .into_iter()
                        .collect(),
                    ),
                    DeviceEntry::Bare(key) => toml::Value::String(key.clone()),
                })
                .collect(),
        ),
    );
    atomic_write(path, toml::to_string_pretty(&doc)?)
}

/// Create-then-rename write, same directory, mode 0600 (AUDIT F11).
pub(crate) fn atomic_write(path: &Path, contents: String) -> Result<()> {
    use std::io::Write;
    use std::os::unix::fs::PermissionsExt;

    let file_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .context("config path has no file name")?;
    let tmp = path
        .parent()
        .unwrap_or_else(|| Path::new("."))
        .join(format!(".{file_name}.tmp-{}", std::process::id()));
    let mut f =
        std::fs::File::create(&tmp).with_context(|| format!("creating {}", tmp.display()))?;
    f.set_permissions(std::fs::Permissions::from_mode(0o600))
        .with_context(|| format!("chmod 600 {}", tmp.display()))?;
    f.write_all(contents.as_bytes())
        .and_then(|_| f.sync_all())
        .with_context(|| format!("writing {}", tmp.display()))?;
    std::fs::rename(&tmp, path)
        .with_context(|| format!("renaming {} -> {}", tmp.display(), path.display()))
}

/// Shared, atomically-replaceable device allowlist for the running daemon.
/// Readers grab an `Arc` clone; the live reloader swaps in a fresh one.
#[derive(Clone, Debug)]
pub struct DeviceStore(Arc<RwLock<Arc<Vec<VerifyingKey>>>>);

impl DeviceStore {
    pub fn new(keys: Vec<VerifyingKey>) -> Self {
        Self(Arc::new(RwLock::new(Arc::new(keys))))
    }

    pub fn current(&self) -> Arc<Vec<VerifyingKey>> {
        self.0.read().expect("device store lock").clone()
    }

    pub fn replace(&self, keys: Vec<VerifyingKey>) {
        *self.0.write().expect("device store lock") = Arc::new(keys);
    }

    pub fn len(&self) -> usize {
        self.current().len()
    }
}

impl Config {
    /// Fail fast on misconfiguration at boot (AUDIT F13):
    /// secret token present after the env overlay, no wildcard bind,
    /// and a sane upstream URL that carries no token of its own (F7.4).
    pub fn validate(&self) -> Result<()> {
        if self.dashboard_token.is_empty() {
            anyhow::bail!(
                "dashboard_token is empty — set it in {} or the KARGA_DASHBOARD_TOKEN env var (AUDIT F7)",
                config_path().display()
            );
        }
        if self.bind.starts_with("0.0.0.0:")
            || self.bind.starts_with("[::]:")
            || self.bind.starts_with(":::")
            || self
                .bind
                .parse::<std::net::SocketAddr>()
                .map(|a| a.ip().is_unspecified())
                .unwrap_or(false)
        {
            anyhow::bail!(
                "refusing wildcard bind {:?} — bind the Tailscale IP (see config comment)",
                self.bind
            );
        }
        if !(self.upstream.starts_with("ws://") || self.upstream.starts_with("wss://")) {
            anyhow::bail!("upstream {:?} must be a ws:// or wss:// URL", self.upstream);
        }
        if !crate::settings::profile_name(&self.profile) {
            anyhow::bail!("profile {:?} is not a Hermes profile name; run karga setup again", self.profile);
        }
        validate_bots(&self.bots, &self.profile)?;
        if !NOTIFICATION_INTERVALS.contains(&self.notifications.interval_minutes) {
            anyhow::bail!(
                "notifications.interval_minutes must be 15, 30 or 60 (found {})",
                self.notifications.interval_minutes
            );
        }
        if self.upstream.contains("token=") {
            anyhow::bail!("upstream URL must not carry a token — use dashboard_token (AUDIT F7.4)");
        }
        if let Some(dictation) = &self.dictation {
            dictation.validate()?;
        }
        if self.media.min_stream_bytes_per_sec == 0 {
            anyhow::bail!(
                "[media] min_stream_bytes_per_sec must be > 0 (stream deadline divisor)"
            );
        }
        if self.media.max_streams_per_device == 0 {
            anyhow::bail!("[media] max_streams_per_device must be >= 1");
        }
        if self.push.enabled {
            if self.push.min_push_interval_secs == 0 || self.push.hourly_cap == 0 {
                anyhow::bail!(
                    "[push] min_push_interval_secs and hourly_cap must be >= 1"
                );
            }
            if self.push.observer_ping_secs == 0 || self.push.sweep_interval_secs == 0 {
                anyhow::bail!("[push] observer_ping_secs and sweep_interval_secs must be >= 1");
            }
            // Contract §7: with a live sender (enabled && !dry_run) a broken
            // service account must refuse boot, not degrade to silent
            // no-push. In dry_run none is required (Phases 0-2: mocks only).
            if !self.push.dry_run {
                let path = &self.push.service_account_file;
                let sa = crate::fcm::ServiceAccount::from_file(path).map_err(|e| {
                    anyhow::anyhow!(
                        "[push] enabled without dry_run but the service account is unusable: {e:#} \
                         (set [push].service_account_file, or keep dry_run = true)"
                    )
                })?;
                if self.push.project_id.is_empty() {
                    anyhow::bail!(
                        "[push] project_id is empty — set it to the Firebase project id (contract §7)"
                    );
                }
                if self.push.project_id != sa.project_id {
                    anyhow::bail!(
                        "[push] project_id {:?} does not match the service account's {:?}",
                        self.push.project_id,
                        sa.project_id
                    );
                }
            }
        }
        Ok(())
    }
}

impl Config {
    /// Parse the device allowlist into verifying keys.
    pub fn device_keys(&self) -> Result<Vec<VerifyingKey>> {
        self.devices.iter().map(|e| parse_key(e.key())).collect()
    }

    pub fn upstream_url(&self) -> String {
        let mut url = self.upstream.clone();
        if !url.contains('?') {
            url.push('?');
        } else {
            url.push('&');
        }
        url.push_str("token=");
        url.push_str(&self.dashboard_token);
        url
    }
}

/// Parse one device pubkey (base64, whitespace-insensitive) into a verifying key.
pub fn parse_key(s: &str) -> Result<VerifyingKey> {
    use base64::Engine;
    let cleaned: String = s.chars().filter(|c| !c.is_whitespace()).collect();
    let bytes = base64::engine::general_purpose::STANDARD
        .decode(cleaned.as_bytes())
        .with_context(|| format!("device key not valid base64: {s}"))?;
    VerifyingKey::from_bytes(&bytes.try_into().map_err(|v: Vec<u8>| {
        anyhow::anyhow!("device key wrong length: {} bytes (want 32)", v.len())
    })?)
    .context("invalid ed25519 device key")
}

/// The `bots` list (karga-dev #14): each a profile name, none the default profile (that one is always the first
/// bot), none twice. Whether the machine has each profile is Hermes' word at run time, not the config's.
fn validate_bots(bots: &[String], default: &str) -> Result<()> {
    let mut seen = std::collections::HashSet::new();
    for bot in bots {
        if !crate::settings::profile_name(bot) {
            anyhow::bail!("bots: {bot:?} is not a Hermes profile name");
        }
        if bot == default {
            anyhow::bail!(
                "bots must not name the default profile {bot:?}: it is always the first bot"
            );
        }
        if !seen.insert(bot) {
            anyhow::bail!("bots names {bot:?} twice");
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use ed25519_dalek::SigningKey;

    #[test]
    fn parses_example_config() {
        let cfg: Config = toml::from_str(
            "bind = \"0.0.0.0:8904\"\nupstream = \"ws://127.0.0.1:9119/api/ws\"\ndevices = []\n",
        )
        .unwrap();
        assert_eq!(cfg.idle_timeout_secs, 300);
    }

    fn valid_cfg() -> Config {
        toml::from_str(
            "bind = \"100.64.0.25:8904\"\nupstream = \"ws://127.0.0.1:9119/api/ws\"\ndashboard_token = \"x\"\ndevices = []\n",
        )
        .unwrap()
    }

    #[test]
    fn validate_accepts_good_config() {
        valid_cfg().validate().unwrap();
    }

    #[test]
    fn bots_are_opt_in_and_each_must_be_a_profile_named_once() {
        // A config from before bots existed names none: the default bot only (K68 as it was).
        assert!(valid_cfg().bots.is_empty());
        let cfg: Config = toml::from_str(
            "bind = \"127.0.0.1:8904\"\nupstream = \"ws://127.0.0.1:9119/api/ws\"\ndashboard_token = \"t\"\nprofile = \"karga\"\nbots = [\"ops\", \"lab\"]\n",
        )
        .unwrap();
        assert_eq!(
            cfg.bots,
            ["ops", "lab"],
            "the config's order is the phone's"
        );
        cfg.validate().unwrap();

        let with_bots = |bots: &str| {
            toml::from_str::<Config>(&format!(
                "bind = \"127.0.0.1:8904\"\nupstream = \"ws://127.0.0.1:9119/api/ws\"\ndashboard_token = \"t\"\nprofile = \"karga\"\nbots = {bots}\n"
            ))
            .unwrap()
        };
        for (bots, said) in [
            ("[\"a b\"]", "is not a Hermes profile name"),
            ("[\"../x\"]", "is not a Hermes profile name"),
            ("[\"karga\"]", "must not name the default profile"),
            ("[\"ops\", \"ops\"]", "twice"),
        ] {
            let err = with_bots(bots).validate().unwrap_err().to_string();
            assert!(err.contains(said), "{bots}: {err}");
        }
    }

    #[test]
    fn validate_rejects_empty_token() {
        // AUDIT F13: secret must come from config or env overlay before boot.
        let mut cfg = valid_cfg();
        cfg.dashboard_token = String::new();
        assert!(cfg.validate().is_err());
    }

    #[test]
    fn validate_rejects_wildcard_bind() {
        for bad in ["0.0.0.0:8904", "[::]:8904", ":::8904"] {
            let mut cfg = valid_cfg();
            cfg.bind = bad.to_string();
            assert!(cfg.validate().is_err(), "should refuse bind {bad}");
        }
    }

    #[test]
    fn validate_rejects_bad_upstream() {
        let mut cfg = valid_cfg();
        cfg.upstream = "http://127.0.0.1:9119/api/ws".to_string();
        assert!(cfg.validate().is_err());

        // AUDIT F7.4: never let a token ride the upstream URL in config.
        let mut cfg = valid_cfg();
        cfg.upstream = "ws://127.0.0.1:9119/api/ws?token=abc".to_string();
        assert!(cfg.validate().is_err());
    }

    #[test]
    fn key_roundtrip() {
        use base64::Engine;
        let sk = SigningKey::from_bytes(&[7u8; 32]);
        let vk_b64 =
            base64::engine::general_purpose::STANDARD.encode(sk.verifying_key().as_bytes());
        let vk = parse_key(&vk_b64).unwrap();
        assert_eq!(vk.as_bytes(), sk.verifying_key().as_bytes());
    }

    #[test]
    fn device_entries_parse_bare_named_and_mixed() {
        use base64::Engine;
        // Migration (AUDIT F11): hand-written bare strings keep parsing
        // alongside the new named form.
        let named = SigningKey::from_bytes(&[3u8; 32]);
        let named_b64 =
            base64::engine::general_purpose::STANDARD.encode(named.verifying_key().as_bytes());
        let toml_str = format!(
            "bind = \"127.0.0.1:8904\"\nupstream = \"ws://127.0.0.1:9119/api/ws\"\n\
             devices = [\"44Mv87bLsG/GpOzOti53arGoP77JKmhXBxNozakrkfY=\", {{ name = \"phone\", key = \"{named_b64}\" }}]\n"
        );
        let cfg: Config = toml::from_str(&toml_str).unwrap();
        assert_eq!(cfg.devices.len(), 2);
        assert_eq!(cfg.devices[0].name(), None);
        assert_eq!(
            cfg.devices[0].key(),
            "44Mv87bLsG/GpOzOti53arGoP77JKmhXBxNozakrkfY="
        );
        assert_eq!(cfg.devices[1].name(), Some("phone"));
        assert_eq!(cfg.devices[1].key(), named_b64);
        // Flattening parses both into verifying keys.
        let keys = cfg.device_keys().unwrap();
        assert_eq!(keys.len(), 2);
        assert_eq!(keys[1].as_bytes(), named.verifying_key().as_bytes());
    }

    #[test]
    fn device_store_swaps_atomically() {
        let sk1 = SigningKey::from_bytes(&[1u8; 32]);
        let sk2 = SigningKey::from_bytes(&[2u8; 32]);
        let store = DeviceStore::new(vec![sk1.verifying_key()]);
        assert_eq!(store.len(), 1);
        assert_eq!(
            store.current()[0].as_bytes(),
            sk1.verifying_key().as_bytes()
        );
        let snapshot = store.current(); // reader holds an Arc …
        store.replace(vec![sk2.verifying_key()]);
        assert_eq!(store.len(), 1);
        assert_eq!(
            store.current()[0].as_bytes(),
            sk2.verifying_key().as_bytes()
        );
        // … and the old snapshot stays intact for that reader.
        assert_eq!(snapshot[0].as_bytes(), sk1.verifying_key().as_bytes());
    }

    #[test]
    fn dictation_section_parses_both_providers() {
        let cfg: Config = toml::from_str(&format!(
            "{CF1_BASE}[dictation]\nprovider = \"local\"\nurl = \"http://127.0.0.1:8905\"\n\
             key_file = \"/k/speech.key\"\nsecret_file = \"/k/dictation.secret\"\n"
        ))
        .unwrap();
        cfg.validate().unwrap();
        let d = cfg.dictation.as_ref().unwrap();
        assert_eq!(d.provider, SpeechProvider::Local);
        assert_eq!(d.key_file.as_deref(), Some(std::path::Path::new("/k/speech.key")));

        let cfg: Config = toml::from_str(&format!(
            "{CF1_BASE}[dictation]\nprovider = \"api\"\nurl = \"https://api.example.com/v1\"\n\
             model = \"whisper-1\"\nsecret_file = \"/k/dictation.secret\"\n"
        ))
        .unwrap();
        cfg.validate().unwrap();
        assert!(cfg.dictation.as_ref().unwrap().key_file.is_none());

        let absent: Config = toml::from_str(CF1_BASE).unwrap();
        assert!(absent.dictation.is_none(), "no section, no dictation");
    }

    #[test]
    fn dictation_refuses_what_would_leak_or_misroute() {
        let parse = |body: &str| toml::from_str::<Config>(&format!("{CF1_BASE}[dictation]\n{body}"));
        let secret = "secret_file = \"/k/s\"\n";
        // Local karga-whisper is loopback only.
        let cfg = parse(&format!("provider = \"local\"\nurl = \"http://100.64.0.9:8905\"\n{secret}")).unwrap();
        assert!(cfg.validate().is_err());
        // An API over plain http off loopback would send the key in clear.
        let cfg = parse(&format!("provider = \"api\"\nurl = \"http://api.example.com/v1\"\nmodel = \"m\"\n{secret}")).unwrap();
        assert!(cfg.validate().is_err());
        // An API needs a model.
        let cfg = parse(&format!("provider = \"api\"\nurl = \"https://api.example.com/v1\"\n{secret}")).unwrap();
        assert!(cfg.validate().is_err());
        // Keys never go in this file, and typos refuse boot.
        assert!(parse(&format!("provider = \"api\"\nurl = \"https://a.example/v1\"\nmodel = \"m\"\napi_key = \"sk-x\"\n{secret}")).is_err());
        assert!(parse(&format!("provider = \"cloud\"\nurl = \"https://a.example/v1\"\n{secret}")).is_err());
        // The pre-rename [stt] table is no longer read.
        assert!(toml::from_str::<Config>(&format!("{CF1_BASE}[stt]\nenabled = false\n")).is_err());
    }

    // ── N12: [push] ─────────────────────────────────────────────────────

    #[test]
    fn push_section_defaults_and_disabled_validation() {
        // Absent section → disabled, dry_run, contract defaults.
        let cfg: Config = toml::from_str(
            "bind = \"127.0.0.1:8904\"\nupstream = \"ws://127.0.0.1:9119/api/ws\"\ndashboard_token = \"t\"\n",
        )
        .unwrap();
        assert!(!cfg.push.enabled && cfg.push.dry_run);
        assert_eq!(cfg.push.min_push_interval_secs, 30);
        assert_eq!(cfg.push.hourly_cap, 20);
        assert_eq!(cfg.push.debounce_secs, 10);
        assert_eq!(cfg.push.observer_ping_secs, 60);
        assert_eq!(cfg.push.sweep_interval_secs, 300);
        assert_eq!(cfg.push.profile, "default");
        // K68: a config from before the server named its profile serves `default`, as it always did.
        assert_eq!(cfg.profile, "default");
        cfg.validate().unwrap(); // disabled: no service account needed

        for bad in ["", "../x", ".hidden", "a b"] {
            let cfg: Config = toml::from_str(&format!(
                "bind = \"127.0.0.1:8904\"\nupstream = \"ws://127.0.0.1:9119/api/ws\"\ndashboard_token = \"t\"\nprofile = {bad:?}\n"
            ))
            .unwrap();
            assert!(cfg.validate().is_err(), "{bad:?} is no profile name");
        }

        // Enabled + dry_run still needs no service account (Phases 0-2).
        let cfg: Config = toml::from_str(
            "bind = \"127.0.0.1:8904\"\nupstream = \"ws://127.0.0.1:9119/api/ws\"\ndashboard_token = \"t\"\
             \n[push]\nenabled = true\n",
        )
        .unwrap();
        assert!(cfg.push.enabled && cfg.push.dry_run);
        cfg.validate().unwrap();

        // Unknown keys still fail fast (deny_unknown_fields).
        let e = toml::from_str::<Config>(
            "bind = \"127.0.0.1:8904\"\nupstream = \"ws://127.0.0.1:9119/api/ws\"\ndashboard_token = \"t\"\
             \n[push]\nenabled = true\nprojct_id = \"typo\"\n",
        );
        assert!(e.is_err());
    }

    #[test]
    fn push_enabled_live_requires_a_usable_service_account() {
        // enabled && !dry_run with no file → pointed refusal (contract §7).
        let cfg: Config = toml::from_str(
            "bind = \"127.0.0.1:8904\"\nupstream = \"ws://127.0.0.1:9119/api/ws\"\ndashboard_token = \"t\"\
             \n[push]\nenabled = true\ndry_run = false\n\
             service_account_file = \"/nonexistent/karga-sa.json\"\nproject_id = \"p\"\n",
        )
        .unwrap();
        let err = format!("{:#}", cfg.validate().unwrap_err());
        assert!(err.contains("service account"), "pointed message, got: {err}");

        // A real-shaped file but project mismatch → refusal too.
        let dir = std::env::temp_dir().join(format!("karga-push-cfg-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let sa = dir.join("sa.json");
        std::fs::write(&sa, crate::fcm::tests::test_service_account_json("proj-x")).unwrap();
        let cfg: Config = toml::from_str(&format!(
            "bind = \"127.0.0.1:8904\"\nupstream = \"ws://127.0.0.1:9119/api/ws\"\ndashboard_token = \"t\"\
             \n[push]\nenabled = true\ndry_run = false\nservice_account_file = {:?}\nproject_id = \"other\"\n",
            sa.display()
        ))
        .unwrap();
        assert!(cfg.validate().is_err());

        let cfg: Config = toml::from_str(&format!(
            "bind = \"127.0.0.1:8904\"\nupstream = \"ws://127.0.0.1:9119/api/ws\"\ndashboard_token = \"t\"\
             \n[push]\nenabled = true\ndry_run = false\nservice_account_file = {:?}\nproject_id = \"proj-x\"\n",
            sa.display()
        ))
        .unwrap();
        cfg.validate().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    // ── shared base for table tests ─────────────────────────────────────

    const CF1_BASE: &str = "bind = \"127.0.0.1:8904\"\nupstream = \"ws://127.0.0.1:9119/api/ws\"\ndashboard_token = \"t\"\n";

    #[test]
    fn unknown_keys_refuse_boot() {
        // Every table is strict: a typo fails at parse.
        assert!(toml::from_str::<Config>(&format!("{CF1_BASE}bnd = \"127.0.0.1:1\"\n")).is_err());
        assert!(toml::from_str::<Config>(&format!("{CF1_BASE}[media]\nclaim_ttl_sec = 5\n")).is_err());
        assert!(toml::from_str::<Config>(&format!("{CF1_BASE}[push]\nenabledd = true\n")).is_err());
    }

    #[test]
    fn notifications_absent_means_off_unless_push_was_enabled() {
        // No table at all — every config written before K44: Off.
        let cfg: super::Config = toml::from_str(CF1_BASE).unwrap();
        assert_eq!(cfg.notifications.mode(false), super::NotificationMode::Off);
        cfg.validate().unwrap();
        // A config that predates the table but ran the push pipeline keeps
        // what it had: Instant is the only mode that pipeline ever served.
        let cfg: super::Config = toml::from_str(&format!(
            "{CF1_BASE}[push]\nenabled = true\ndry_run = true\n"
        ))
        .unwrap();
        assert_eq!(
            cfg.notifications.mode(cfg.push.enabled),
            super::NotificationMode::Instant
        );
    }

    #[test]
    fn notifications_table_parses_and_reports_its_interval() {
        let cfg: super::Config = toml::from_str(&format!(
            "{CF1_BASE}[notifications]\nmode = \"time\"\ninterval_minutes = 30\n"
        ))
        .unwrap();
        assert_eq!(cfg.notifications.mode(false), super::NotificationMode::Time);
        assert_eq!(cfg.notifications.interval_minutes, 30);
        cfg.validate().unwrap();
        let cfg: super::Config = toml::from_str(&format!(
            "{CF1_BASE}[notifications]\nmode = \"instant\"\n"
        ))
        .unwrap();
        assert_eq!(cfg.notifications.mode(false), super::NotificationMode::Instant);
        assert_eq!(cfg.notifications.interval_minutes, 15, "the default interval stays valid");
    }

    #[test]
    fn notifications_refuse_what_the_phone_could_not_honour() {
        // Android cannot run a 7-minute periodic check; refuse at boot
        // rather than let the phone quietly round it.
        let cfg: super::Config = toml::from_str(&format!(
            "{CF1_BASE}[notifications]\nmode = \"time\"\ninterval_minutes = 7\n"
        ))
        .unwrap();
        let err = format!("{:#}", cfg.validate().unwrap_err());
        assert!(err.contains("15, 30 or 60"), "{err}");
        assert!(err.contains('7'), "names the value: {err}");
        // A typo of the mode is a parse error, never a silent Off.
        assert!(toml::from_str::<super::Config>(&format!(
            "{CF1_BASE}[notifications]\nmode = \"instantly\"\n"
        ))
        .is_err());
        assert!(toml::from_str::<super::Config>(&format!(
            "{CF1_BASE}[notifications]\nintervall_minutes = 30\n"
        ))
        .is_err());
    }
}
