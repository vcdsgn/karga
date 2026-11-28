//! Read-only Linux discovery and private one-use grants, matching Hermes' control v1.
use super::{refusal_class, ControlRequest, Error, Refusal, Result};
use crate::settings::Secret;
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    fs::{self, File},
    io::Read,
    os::unix::fs::{FileTypeExt, MetadataExt},
    path::{Component, Path, PathBuf},
    time::Duration,
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::UnixStream,
    time::timeout,
};
use zeroize::Zeroizing;

const DEADLINE: Duration = Duration::from_secs(5);
const LIMIT: usize = 524288;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Profile {
    pub name: String,
    pub served: bool,
}
#[derive(Clone, Debug, Deserialize)]
pub(super) struct ServedProfile {
    pub home: PathBuf,
    pub profile_id: PathBuf,
}
#[derive(Clone, Debug, Deserialize)]
pub(super) struct Descriptor {
    pub protocol: u32,
    pub runtime_protocol: u32,
    pub kind: String,
    pub pid: u32,
    pub start_time: u64,
    pub hermes_home: PathBuf,
    pub instance_id: String,
    pub authority_epoch: u64,
    pub state: String,
    pub api_origin: String,
    pub supervisor: String,
    pub capabilities: Vec<String>,
    pub served_profiles: Vec<ServedProfile>,
    /// Hermes' own version, when its identify answer names it. An older answer leaves it out.
    #[serde(default)]
    pub code_version: Option<String>,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct Peer {
    pub pid: u32,
    pub start: u64,
}
/// Credential-free verified descriptor. Rechecks kernel peer/incarnation on every ticket mint.
#[derive(Clone, Debug)]
pub struct Gateway {
    pub(super) home: PathBuf,
    pub(super) descriptor: Descriptor,
    pub(super) peer: Peer,
}
impl Gateway {
    pub async fn discover(home: &Path) -> Result<Self> {
        let home = canonical_home(home)?;
        let (value, peer) = exchange(&home, ControlRequest::Identify, None).await?;
        let mut descriptor: Descriptor = serde_json::from_value(value).map_err(|_| Error::Protocol)?;
        // Shown on the checks screen, so only a version's shape is kept.
        descriptor.code_version = descriptor.code_version.take().filter(|v| is_version(v));
        validate_descriptor(&descriptor, &home, peer)?;
        Ok(Self {
            home,
            descriptor,
            peer,
        })
    }
    pub fn instance_id(&self) -> &str {
        &self.descriptor.instance_id
    }
    pub fn home(&self) -> &Path {
        &self.home
    }
    /// Hermes' version as its gateway reports it, when it does.
    pub fn version(&self) -> Option<&str> {
        self.descriptor.code_version.as_deref()
    }
    /// Where Hermes' API listens, as `127.0.0.1:8823`.
    pub fn api(&self) -> String {
        origin(&self.descriptor.api_origin)
            .ok()
            .and_then(|u| Some(format!("{}:{}", u.host_str()?, u.port()?)))
            .unwrap_or_else(|| "an unknown address".into())
    }
    /// The gateway as it described itself: `gateway ready (systemd)`.
    pub fn summary(&self) -> String {
        format!("gateway {} ({})", self.descriptor.state, self.descriptor.supervisor)
    }
    pub(super) async fn ticket(&self, profile: &Path, purpose: &str) -> Result<Secret> {
        if !matches!(purpose, "interactive" | "native-http")
            || !self
                .descriptor
                .served_profiles
                .iter()
                .any(|p| p.profile_id == profile)
        {
            return Err(Error::ProfileUnavailable);
        }
        let (mut result, peer) = exchange(
            &self.home,
            ControlRequest::SessionTicket,
            Some(json!({
                "profile_id": profile, "instance_id": self.descriptor.instance_id,
                "purpose": purpose, "scope": "profile", "restart_wait": "refuse"
            })),
        )
        .await?;
        if peer != self.peer
            || result["runtime_protocol"].as_u64() != Some(1)
            || result["instance_id"].as_str() != Some(self.instance_id())
            || result["profile_id"].as_str() != profile.to_str()
            || !matches!(result["expires_in_seconds"].as_u64(), Some(1..=30))
        {
            return Err(Error::Identity);
        }
        let value = result.as_object_mut().and_then(|r| r.remove("ticket"));
        match value {
            Some(Value::String(s))
                if (16..=256).contains(&s.len())
                    && s.bytes()
                        .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_')) =>
            {
                Secret::new(s).map_err(|_| Error::Refused(Refusal::Ticket))
            }
            _ => Err(Error::Refused(Refusal::Ticket)),
        }
    }
}

/// A version as Hermes writes it (`0.23.4`): short, and letters, digits and `._+-` only.
fn is_version(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 32
        && value.starts_with(|c: char| c.is_ascii_digit())
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._+-".contains(&b))
}

pub(super) fn validate_descriptor(d: &Descriptor, home: &Path, peer: Peer) -> Result<()> {
    if d.protocol != 1
        || d.runtime_protocol != 1
        || !d.capabilities.iter().any(|c| c == "session-authority-v1")
    {
        return Err(Error::Protocol);
    }
    if d.kind != "hermes-gateway"
        || d.pid != peer.pid
        || d.start_time != peer.start
        || d.hermes_home != home
        || d.instance_id.is_empty()
        || d.instance_id.len() > 128
        || !d
            .instance_id
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_'))
        || d.authority_epoch == 0
    {
        return Err(Error::Identity);
    }
    if d.state != "ready" {
        return Err(Error::NotReady);
    }
    if !matches!(
        d.supervisor.as_str(),
        "none" | "systemd" | "launchd" | "windows" | "external"
    ) {
        return Err(Error::Protocol);
    }
    origin(&d.api_origin)?;
    if d.served_profiles.is_empty() || d.served_profiles.len() > 1024 {
        return Err(Error::ProfileUnavailable);
    }
    let mut homes = std::collections::HashSet::new();
    for p in &d.served_profiles {
        if p.home != p.profile_id
            || !homes.insert(p.home.clone())
            || (p.home != home
                && (p.home.parent() != Some(home.join("profiles").as_path())
                    || !p
                        .home
                        .file_name()
                        .and_then(|n| n.to_str())
                        .is_some_and(crate::settings::profile_name)))
            || canonical_home(&p.home)? != p.home
        {
            return Err(Error::ProfileUnavailable);
        }
    }
    if !homes.contains(home) {
        return Err(Error::Identity);
    }
    Ok(())
}
pub(super) fn origin(value: &str) -> Result<url::Url> {
    let u = url::Url::parse(value).map_err(|_| Error::Protocol)?;
    if !matches!(u.scheme(), "http" | "https")
        || !matches!(u.host_str(), Some("127.0.0.1" | "[::1]"))
        || u.port().is_none()
        || !u.username().is_empty()
        || u.password().is_some()
        || u.path() != "/"
        || u.query().is_some()
        || u.fragment().is_some()
        || value.contains('@')
        || value.contains('\\')
        || value.chars().any(char::is_whitespace)
    {
        return Err(Error::Protocol);
    }
    Ok(u)
}
/// Hermes' default-root resolution, without reading config, the sticky active profile or secrets.
pub fn default_home(home: &Path, explicit: Option<&Path>) -> Result<PathBuf> {
    let native = home.join(".hermes");
    let chosen = match explicit {
        Some(p) if p.is_absolute() && p.starts_with(&native) => native,
        Some(p)
            if p.is_absolute()
                && p.parent()
                    .and_then(Path::file_name)
                    .is_some_and(|s| s == "profiles") =>
        {
            p.parent()
                .and_then(Path::parent)
                .ok_or(Error::UnsafeControl)?
                .to_path_buf()
        }
        Some(p) if p.is_absolute() => p.to_path_buf(),
        Some(_) => return Err(Error::UnsafeControl),
        None => native,
    };
    if chosen
        .components()
        .any(|c| matches!(c, Component::ParentDir))
    {
        return Err(Error::UnsafeControl);
    }
    Ok(chosen)
}
pub(super) fn canonical_home(path: &Path) -> Result<PathBuf> {
    if !path.is_absolute() || path.components().any(|c| matches!(c, Component::ParentDir)) {
        return Err(Error::UnsafeControl);
    }
    let path = fs::canonicalize(path).map_err(|e| {
        if e.kind() == std::io::ErrorKind::NotFound {
            Error::Unavailable
        } else {
            Error::UnsafeControl
        }
    })?;
    let uid = rustix::process::geteuid().as_raw();
    for p in path.ancestors() {
        let m = fs::symlink_metadata(p).map_err(|_| Error::UnsafeControl)?;
        let sticky_root = m.uid() == 0 && m.mode() & 0o1000 != 0 && p != path;
        if !m.is_dir()
            || (m.uid() != uid && m.uid() != 0)
            || (m.mode() & 0o022 != 0 && !sticky_root)
            || (p == path && m.uid() != uid)
        {
            return Err(Error::UnsafeControl);
        }
    }
    Ok(path)
}
/// A folder on the Hermes path that other users can write into. This is the condition `canonical_home` refuses.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LooseFolder {
    pub path: PathBuf,
    pub mode: u32,
    /// Owned by this user, so karga may remove the write bits (with the user's consent).
    pub owned: bool,
}

/// Folders on the Hermes path that the check refuses: the ancestors of `home`, the profiles folder,
/// and its named profile folders. Hidden Hermes folders such as `profiles/.deleted` are not checked.
pub fn loose_folders(home: &Path) -> Vec<LooseFolder> {
    let euid = rustix::process::geteuid().as_raw();
    let profiles = home.join("profiles");
    let mut candidates: Vec<PathBuf> = home.ancestors().map(Path::to_path_buf).collect();
    candidates.push(profiles.clone());
    if let Ok(entries) = fs::read_dir(&profiles) {
        for entry in entries.flatten() {
            if entry.file_name().to_string_lossy().starts_with('.') {
                continue;
            }
            if entry.file_type().is_ok_and(|t| t.is_dir()) {
                candidates.push(entry.path());
            }
        }
    }
    candidates
        .into_iter()
        .filter_map(|path| {
            let m = fs::symlink_metadata(&path).ok()?;
            let sticky_root = m.uid() == 0 && m.mode() & 0o1000 != 0;
            (m.is_dir() && m.mode() & 0o022 != 0 && !sticky_root).then(|| LooseFolder {
                path,
                mode: m.mode() & 0o7777,
                owned: m.uid() == euid,
            })
        })
        .collect()
}

/// Removes group and other write from the loose folders this user owns. Other folders are left alone.
/// Returns the folders changed. Fails when any owned folder could not be changed.
pub fn repair_loose_folders(home: &Path) -> std::io::Result<Vec<PathBuf>> {
    let euid = rustix::process::geteuid().as_raw();
    let mut changed = Vec::new();
    let mut failed = 0usize;
    for folder in loose_folders(home).into_iter().filter(|f| f.owned) {
        match tighten(&folder.path, euid) {
            Ok(true) => changed.push(folder.path),
            Ok(false) => {}
            Err(_) => failed += 1,
        }
    }
    if failed == 0 {
        Ok(changed)
    } else {
        Err(std::io::Error::other(format!(
            "{failed} folder(s) could not be changed"
        )))
    }
}

/// Opens the folder without following links and changes the mode on that handle.
fn tighten(path: &Path, euid: u32) -> std::io::Result<bool> {
    let flags = rustix::fs::OFlags::RDONLY
        | rustix::fs::OFlags::DIRECTORY
        | rustix::fs::OFlags::NOFOLLOW
        | rustix::fs::OFlags::CLOEXEC;
    let fd = rustix::fs::open(path, flags, rustix::fs::Mode::empty())?;
    let st = rustix::fs::fstat(&fd)?;
    if st.st_uid != euid {
        return Err(std::io::Error::other("not owned by this user"));
    }
    if st.st_mode & 0o022 == 0 {
        return Ok(false);
    }
    rustix::fs::fchmod(
        &fd,
        rustix::fs::Mode::from_raw_mode(st.st_mode & 0o7777 & !0o022),
    )?;
    Ok(true)
}

fn private(path: &Path, socket: bool) -> Result<()> {
    let m = fs::symlink_metadata(path).map_err(|e| {
        if e.kind() == std::io::ErrorKind::NotFound {
            Error::Unavailable
        } else {
            Error::UnsafeControl
        }
    })?;
    if m.uid() != rustix::process::geteuid().as_raw()
        || m.mode() & 0o077 != 0
        || if socket {
            !m.file_type().is_socket()
        } else {
            !m.is_dir()
        }
    {
        return Err(Error::UnsafeControl);
    }
    Ok(())
}
fn socket_path(home: &Path) -> Result<PathBuf> {
    if canonical_home(home)? != home {
        return Err(Error::UnsafeControl);
    }
    let direct = home.join("gateway.sock");
    match fs::symlink_metadata(&direct) {
        Ok(_) => {
            private(&direct, true)?;
            return Ok(direct);
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
        Err(_) => return Err(Error::UnsafeControl),
    }
    let flags = rustix::fs::OFlags::RDONLY
        | rustix::fs::OFlags::NOFOLLOW
        | rustix::fs::OFlags::NONBLOCK
        | rustix::fs::OFlags::CLOEXEC;
    let fd = rustix::fs::open(
        home.join("gateway.sock.path"),
        flags,
        rustix::fs::Mode::empty(),
    )
    .map_err(|e| {
        if e == rustix::io::Errno::NOENT {
            Error::Unavailable
        } else {
            Error::UnsafeControl
        }
    })?;
    let f: File = fd.into();
    let m = f.metadata().map_err(|_| Error::UnsafeControl)?;
    if !m.is_file()
        || m.uid() != rustix::process::geteuid().as_raw()
        || m.mode() & 0o077 != 0
        || m.nlink() != 1
        || m.len() > 4096
    {
        return Err(Error::UnsafeControl);
    }
    let mut data = String::new();
    f.take(4097)
        .read_to_string(&mut data)
        .map_err(|_| Error::UnsafeControl)?;
    if data.len() > 4096 {
        return Err(Error::TooLarge);
    }
    let target = PathBuf::from(data.trim());
    let hash = ring::digest::digest(&ring::digest::SHA256, home.as_os_str().as_encoded_bytes());
    let hash: String = hash.as_ref()[..8]
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    if !target.is_absolute()
        || target.file_name().is_none_or(|n| n != "control.sock")
        || target
            .parent()
            .and_then(Path::file_name)
            .is_none_or(|n| n != format!("hermes-gw-{hash}").as_str())
        || target
            .components()
            .any(|c| matches!(c, Component::ParentDir))
    {
        return Err(Error::UnsafeControl);
    }
    let parent = target.parent().ok_or(Error::UnsafeControl)?;
    if canonical_home(parent)? != parent {
        return Err(Error::UnsafeControl);
    }
    private(parent, false)?;
    private(&target, true)?;
    Ok(target)
}
fn process_start(pid: u32) -> Result<u64> {
    let bytes = fs::read(format!("/proc/{pid}/stat")).map_err(|_| Error::Identity)?;
    let rest = bytes.rsplit(|c| *c == b')').next().ok_or(Error::Identity)?;
    let value = rest
        .split(|c| c.is_ascii_whitespace())
        .filter(|s| !s.is_empty())
        .nth(19)
        .ok_or(Error::Identity)?;
    std::str::from_utf8(value)
        .ok()
        .and_then(|s| s.parse().ok())
        .filter(|s| *s > 0)
        .ok_or(Error::Identity)
}
async fn exchange(home: &Path, request: ControlRequest, params: Option<Value>) -> Result<(Value, Peer)> {
    timeout(DEADLINE, async {
        let mut socket = UnixStream::connect(socket_path(home)?)
            .await
            .map_err(|_| Error::Unavailable)?;
        let credentials = socket.peer_cred().map_err(|_| Error::UnsafeControl)?;
        if credentials.uid() != rustix::process::geteuid().as_raw() {
            return Err(Error::UnsafeControl);
        }
        let pid = credentials
            .pid()
            .and_then(|p| u32::try_from(p).ok())
            .filter(|p| *p > 0)
            .ok_or(Error::Identity)?;
        let peer = Peer {
            pid,
            start: process_start(pid)?,
        };
        let mut request_line = json!({"protocol":1, "id":1, "verb":request.verb()});
        if let Some(params) = params {
            request_line["params"] = params;
        }
        let mut request_line = serde_json::to_vec(&request_line).map_err(|_| Error::Protocol)?;
        request_line.push(b'\n');
        socket
            .write_all(&request_line)
            .await
            .map_err(|_| Error::Transport)?;
        let mut data = Zeroizing::new(Vec::new());
        loop {
            let mut chunk = Zeroizing::new([0u8; 4096]);
            let n = socket
                .read(chunk.as_mut())
                .await
                .map_err(|_| Error::Transport)?;
            if n == 0 {
                return Err(Error::Protocol);
            }
            data.extend_from_slice(&chunk[..n]);
            if data.len() > LIMIT {
                return Err(Error::TooLarge);
            }
            if let Some(end) = data.iter().position(|b| *b == b'\n') {
                if process_start(pid)? != peer.start {
                    return Err(Error::Identity);
                }
                let mut response: Value =
                    serde_json::from_slice(&data[..end]).map_err(|_| Error::Protocol)?;
                if response["protocol"].as_u64() != Some(1) || response["id"].as_u64() != Some(1) {
                    return Err(Error::Protocol);
                }
                if response["ok"] != true {
                    // Hermes' own word for why: its exception class or a fixed token, never its message.
                    return Err(Error::Refused(Refusal::Control {
                        request,
                        class: refusal_class(response["error"].as_str().unwrap_or("")),
                    }));
                }
                let result = response
                    .as_object_mut()
                    .and_then(|r| r.remove("result"))
                    .filter(Value::is_object)
                    .ok_or(Error::Protocol)?;
                return Ok((result, peer));
            }
        }
    })
    .await
    .map_err(|_| Error::Timeout)?
}

#[cfg(test)]
mod tests;
