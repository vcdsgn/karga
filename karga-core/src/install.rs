//! The install that `karga setup` runs after the wizard saves its settings: the Hermes dashboard and the Karga server
//! as user services, the server config, and the first pairing code. Secrets are written private and never printed.

use crate::config::NotificationMode;
use crate::notifications::{CacheStatus, FirebaseClient, GoogleEndpoints, Stopped, Verified};
use crate::settings::NotificationsChoice;
use crate::setup::PairChoice;
use anyhow::{bail, Context, Result};
use std::io::{BufRead, Write};
use std::net::{Ipv4Addr, SocketAddr, TcpStream};
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::time::{Duration, Instant};

pub const DASHBOARD_PORT: u16 = 9119;
pub const SERVER_PORT: u16 = 8904;
pub const DASHBOARD_UNIT: &str = "karga-dashboard.service";
pub const SERVER_UNIT: &str = "karga-core.service";
/// The local speech module's unit (K51), present only when the user chose local dictation.
pub const WHISPER_UNIT: &str = crate::dictation::local::UNIT;
/// The server's unit before the module rename. Setup retires it so the two never fight over the port.
pub const LEGACY_SERVER_UNIT: &str = "karga-server.service";
/// The server's program before the module rename.
const LEGACY_SERVER_BIN: &str = "karga-server";

/// Where the install writes, rooted at a home directory (injected so tests use a temporary one).
pub struct Layout {
    pub home: PathBuf,
}

impl Layout {
    pub fn config_dir(&self) -> PathBuf {
        self.home.join(".config/karga")
    }
    pub fn config_file(&self) -> PathBuf {
        self.config_dir().join("karga.toml")
    }
    pub fn env_file(&self) -> PathBuf {
        self.config_dir().join("dashboard.env")
    }
    pub fn units_dir(&self) -> PathBuf {
        self.home.join(".config/systemd/user")
    }
    /// The Firebase service-account key for Instant, written by the wizard's Install.
    pub fn firebase_key_file(&self) -> PathBuf {
        self.config_dir().join("firebase-service-account.json")
    }
    /// The public client settings the server shows paired phones. No secret.
    pub fn firebase_client_file(&self) -> PathBuf {
        self.config_dir().join("firebase-client.json")
    }
    /// Where the push pipeline keeps its per-phone state.
    pub fn push_state_file(&self) -> PathBuf {
        self.config_dir().join("push-state.json")
    }
}

/// The first executable called `name` on PATH, if any.
pub fn find_on_path(name: &str) -> Option<PathBuf> {
    let path = std::env::var_os("PATH")?;
    std::env::split_paths(&path).map(|dir| dir.join(name)).find(|p| p.is_file())
}

/// The `karga-core` built with this `karga`: the one in its folder. A second identity runs from a checkout, and the
/// one on `PATH` is the installed Karga's (BL-53: it was started instead, and a change looked untested).
fn server_beside(karga: Option<&Path>) -> Option<PathBuf> {
    karga?.parent().map(|dir| dir.join("karga-core")).filter(|p| p.is_file())
}

/// The computer's Tailscale IPv4 address, when Tailscale is installed and running.
pub fn tailnet_ip() -> Option<Ipv4Addr> {
    let out = Command::new("tailscale").args(["ip", "-4"]).output().ok()?;
    if !out.status.success() {
        return None;
    }
    String::from_utf8_lossy(&out.stdout).lines().next()?.trim().parse().ok()
}

/// An address the phone can reach this computer at. Loopback and the unspecified address are refused.
pub fn parse_reachable_ip(input: &str) -> Option<Ipv4Addr> {
    let ip: Ipv4Addr = input.trim().parse().ok()?;
    (!ip.is_loopback() && !ip.is_unspecified()).then_some(ip)
}

/// A path that can go unquoted into a systemd unit.
fn check_unit_path(path: &Path) -> Result<()> {
    let text = path.to_string_lossy();
    if text.contains(['\'', '"', ' ', '\n']) {
        bail!("{} has spaces or quotes, which the service file cannot hold", path.display());
    }
    Ok(())
}

/// The server's config. `profile` is the default bot, the Hermes profile the wizard saved (K68): the one a
/// paired phone reaches without naming one. Every other profile of the machine is a bot too, as its gateway
/// lists them (D1, karga-dev #20): nothing in the config names them, and the wizard writes no `bots` line. The
/// name is one `settings::profile_name` accepts, so it needs no quoting beyond TOML's.
pub fn render_config(bind: Ipv4Addr, profile: &str) -> String {
    let server = server_port();
    let dashboard = dashboard_port();
    format!(
        "bind = \"{bind}:{server}\"\nupstream = \"ws://127.0.0.1:{dashboard}/api/ws\"\nprofile = \"{profile}\"\nidle_timeout_secs = 300\n# Every Hermes profile of this machine is a bot a paired phone can reach, the one named above first: nothing to add here.\n"
    )
}

/// The server's port for this run: the daily setup's, or a second identity's own (K67).
pub fn server_port() -> u16 {
    crate::identity::port(SERVER_PORT)
}

/// The dashboard's port for this run, the same way.
pub fn dashboard_port() -> u16 {
    crate::identity::port(DASHBOARD_PORT)
}

/// The arguments that start the dashboard in the server's Hermes profile (K68), so that a request naming no
/// profile is answered by it. The profile is named even when it is `default`: without `--profile`, Hermes follows
/// its own sticky `hermes profile use` choice. A named profile also needs `--isolated`: without it, Hermes routes
/// the launch to the machine dashboard, which runs in `default` with the profile only preselected in its web page
/// (`hermes_cli/main_dashboard.py`, `_route_named_profile_dashboard`). `default` keeps the machine dashboard.
pub fn dashboard_args(profile: &str, port: u16) -> Vec<String> {
    let mut args: Vec<String> = ["--profile", profile, "dashboard", "--port", &port.to_string(), "--host", "127.0.0.1", "--no-open"]
        .iter()
        .map(|a| a.to_string())
        .collect();
    if profile != "default" {
        args.push("--isolated".into());
    }
    args
}

pub fn render_dashboard_unit(hermes: &Path, env_file: &Path, profile: &str) -> String {
    let port = dashboard_port();
    format!(
        "[Unit]\nDescription=Hermes dashboard for Karga (127.0.0.1:{port})\nAfter=network-online.target\n\n\
         [Service]\nEnvironmentFile={}\nExecStart={} {}\n\
         Restart=on-failure\nRestartSec=5\n\n[Install]\nWantedBy=default.target\n",
        env_file.display(),
        hermes.display(),
        dashboard_args(profile, port).join(" ")
    )
}

pub fn render_server_unit(server: &Path, config: &Path, env_file: &Path) -> String {
    format!(
        "[Unit]\nDescription=Karga server\nAfter={DASHBOARD_UNIT}\nWants={DASHBOARD_UNIT}\n\n\
         [Service]\nEnvironmentFile={}\nEnvironment=KARGA_CONFIG={}\n\
         ExecStart=/bin/sh -c 'KARGA_DASHBOARD_TOKEN=\"$HERMES_DASHBOARD_SESSION_TOKEN\" exec {} serve'\n\
         Restart=on-failure\nRestartSec=5\n\n[Install]\nWantedBy=default.target\n",
        env_file.display(),
        config.display(),
        server.display()
    )
}

/// Writes a file with the given permission bits, creating its folder. The contents are never echoed.
fn write_with_mode(path: &Path, contents: &str, mode: u32) -> Result<()> {
    if let Some(parent) = path.parent() {
        // Explicit 0700: the umask must not make Karga's own folders group-writable.
        std::fs::DirBuilder::new()
            .recursive(true)
            .mode(0o700)
            .create(parent)
            .with_context(|| format!("creating {}", parent.display()))?;
    }
    let mut file = std::fs::OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(mode)
        .open(path)
        .with_context(|| format!("writing {}", path.display()))?;
    file.write_all(contents.as_bytes())?;
    std::fs::set_permissions(path, std::fs::Permissions::from_mode(mode))?;
    Ok(())
}

/// A private file (mode 600) in a private folder: keys, tokens, configs that hold them.
pub fn write_private(path: &Path, contents: &str) -> Result<()> {
    write_with_mode(path, contents, 0o600)
}

/// A readable file such as a systemd unit (mode 644). Never for secrets.
pub fn write_public(path: &Path, contents: &str) -> Result<()> {
    write_with_mode(path, contents, 0o644)
}

/// Creates the dashboard token file if it is missing. An existing token is kept, because the running dashboard uses it.
/// Returns true when a token was created.
pub fn ensure_dashboard_env(path: &Path) -> Result<bool> {
    if path.exists() {
        return Ok(false);
    }
    let mut raw = [0u8; 32];
    getrandom::getrandom(&mut raw).context("generating the dashboard token")?;
    let token: String = raw.iter().map(|b| format!("{b:02x}")).collect();
    write_with_mode(path, &format!("HERMES_DASHBOARD_SESSION_TOKEN={token}\n"), 0o600)?;
    Ok(true)
}

fn systemctl(args: &[&str]) -> Result<()> {
    let status = Command::new("systemctl")
        .arg("--user")
        .args(args)
        .status()
        .context("running systemctl --user")?;
    if !status.success() {
        bail!("systemctl --user {} failed", args.join(" "));
    }
    Ok(())
}

/// Whether something answers `GET /health` on `addr`. Connection errors count as not yet.
fn health_ok(addr: SocketAddr) -> bool {
    let Ok(mut stream) = TcpStream::connect_timeout(&addr, Duration::from_secs(2)) else {
        return false;
    };
    let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
    let _ = stream.write_all(b"GET /health HTTP/1.0\r\nHost: karga\r\n\r\n");
    let mut head = [0u8; 32];
    use std::io::Read;
    let n = stream.read(&mut head).unwrap_or(0);
    String::from_utf8_lossy(&head[..n]).contains(" 200")
}

/// The body of `GET /health` on `addr`, as JSON; None when nothing answers or it is not JSON.
fn health_json(addr: SocketAddr) -> Option<serde_json::Value> {
    let mut stream = TcpStream::connect_timeout(&addr, Duration::from_secs(2)).ok()?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
    let _ = stream.write_all(b"GET /health HTTP/1.0\r\nHost: karga\r\n\r\n");
    let mut raw = Vec::new();
    use std::io::Read;
    stream.read_to_end(&mut raw).ok()?;
    let text = String::from_utf8_lossy(&raw);
    let body = text
        .split_once("\r\n\r\n")
        .map(|(_, body)| body)
        .unwrap_or_default();
    serde_json::from_str(body).ok()
}

/// The Hermes this layout's dashboard serves, asked on a socket of this binary's own (`wire.rs`): what a
/// `karga` about to swap Karga's services for itself can know before anything is swapped. None when the
/// dashboard is not running, or carries no token yet.
fn ask_hermes(layout: &Layout) -> Option<crate::wire::Learned> {
    let token = dashboard_token(&layout.env_file()).ok()?;
    let upstream = format!("ws://127.0.0.1:{}/api/ws?token={token}", dashboard_port());
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .ok()?
        .block_on(crate::wire::ask(&upstream))
        .ok()
}

/// Whether a restart may go ahead once this binary asked the Hermes that is running. One answer stops it:
/// the gateway answers, but not as this Karga was written against. A restart would put this binary in place
/// of the one that runs; when that one still talks to the gateway, the services then keep it. A gateway
/// that does not answer at all (Hermes stopped, or still starting) is no reason to hold a restart: chat
/// needs Hermes running either way.
fn restart_gate(learned: Option<&crate::wire::Learned>) -> Result<()> {
    match learned.map(|learned| &learned.conformance) {
        Some(crate::wire::Conformance::Broken(detail)) => bail!(
            "This karga cannot talk to the Hermes that is running: {detail}. A restart would not make a phone's \
             chat work, so nothing was restarted and the services keep running as they were. Update Karga \
             (karga update), or fix Hermes, then try again. See: karga doctor"
        ),
        _ => Ok(()),
    }
}

/// What the server on `addr` learned of Hermes, for one line to a person: waits for its first answer.
fn hermes_line(addr: SocketAddr) -> Option<String> {
    let deadline = Instant::now() + Duration::from_secs(12);
    while Instant::now() < deadline {
        match health_json(addr).and_then(|health| health.get("hermes").cloned()) {
            Some(hermes) if !hermes.is_null() => return Some(hermes_summary(&hermes)),
            _ => {}
        }
        std::thread::sleep(Duration::from_millis(500));
    }
    None
}

/// `/health`'s `hermes` in words a person can act on (`wire::Report`).
fn hermes_summary(hermes: &serde_json::Value) -> String {
    let wire = hermes["wire"].as_str().unwrap_or("unknown");
    let conformance = hermes["conformance"].as_str().unwrap_or("unknown");
    let detail = hermes["detail"]
        .as_str()
        .map(|detail| format!(": {detail}"))
        .unwrap_or_default();
    match conformance {
        "ok" => format!("Hermes, as this server sees it: wire {wire}, conformance ok."),
        "broken" => format!(
            "THIS KARGA CANNOT TALK TO THIS HERMES (wire {wire}, broken{detail}): a phone's chat will not work until Karga is updated."
        ),
        _ => format!("Hermes, as this server sees it: wire {wire}, conformance {conformance}{detail}."),
    }
}

fn wait_until(timeout: Duration, mut ready: impl FnMut() -> bool) -> bool {
    let deadline = Instant::now() + timeout;
    while Instant::now() < deadline {
        if ready() {
            return true;
        }
        std::thread::sleep(Duration::from_millis(500));
    }
    false
}

/// Writes the config and the two service files, starts both services, and waits until the server answers.
pub fn install(layout: &Layout, hermes: &Path, server: &Path, bind: Ipv4Addr, profile: &str) -> Result<()> {
    check_unit_path(hermes)?;
    check_unit_path(server)?;
    if retire_legacy_server(layout, server, |args| systemctl(args))? {
        println!("Replaced the karga-server service with karga-core. Paired phones and settings are kept.");
    }
    ensure_dashboard_env(&layout.env_file())?;
    write_config(layout, bind, profile)?;
    let config = layout.config_file();
    write_public(
        &layout.units_dir().join(DASHBOARD_UNIT),
        &render_dashboard_unit(hermes, &layout.env_file(), profile),
    )?;
    write_public(
        &layout.units_dir().join(SERVER_UNIT),
        &render_server_unit(server, &config, &layout.env_file()),
    )?;
    systemctl(&["daemon-reload"])?;
    systemctl(&["enable", "--now", DASHBOARD_UNIT, SERVER_UNIT])?;
    let dashboard: SocketAddr = format!("127.0.0.1:{}", dashboard_port()).parse()?;
    if !wait_until(Duration::from_secs(60), || TcpStream::connect_timeout(&dashboard, Duration::from_secs(1)).is_ok()) {
        bail!("the Hermes dashboard did not start; see: journalctl --user -u {DASHBOARD_UNIT}");
    }
    let server_addr = configured_address(&layout.config_file())?;
    if !wait_until(Duration::from_secs(60), || health_ok(server_addr)) {
        bail!("karga-core did not answer on {server_addr}; see: journalctl --user -u {SERVER_UNIT}");
    }
    Ok(())
}

/// The module rename: `karga-server.service` becomes `karga-core.service`. When the old unit file is
/// there, it is stopped, disabled and removed, and the old program next to the new one is deleted.
/// Settings, the dashboard token and paired phones live in `~/.config/karga` and are not touched.
/// Returns whether anything was retired. `systemctl` is injected so tests never touch real services.
fn retire_legacy_server(
    layout: &Layout,
    server: &Path,
    mut systemctl: impl FnMut(&[&str]) -> Result<()>,
) -> Result<bool> {
    let unit = layout.units_dir().join(LEGACY_SERVER_UNIT);
    if !unit.exists() {
        return Ok(false);
    }
    // A unit that is already stopped or disabled reports an error here; the goal is only that it is off.
    let _ = systemctl(&["disable", "--now", LEGACY_SERVER_UNIT]);
    std::fs::remove_file(&unit).with_context(|| format!("removing {}", unit.display()))?;
    if let Some(old) = server.parent().map(|dir| dir.join(LEGACY_SERVER_BIN)) {
        if old.is_file() {
            std::fs::remove_file(&old).with_context(|| format!("removing {}", old.display()))?;
        }
    }
    systemctl(&["daemon-reload"])?;
    Ok(true)
}

/// Writes the server's config from the template. A config that was there is
/// kept as `karga.toml.previous`, and the phones paired with it stay paired:
/// pairing is the user's act, not a setting this rewrite owns.
fn write_config(layout: &Layout, bind: Ipv4Addr, profile: &str) -> Result<()> {
    let config = layout.config_file();
    let previous = config.with_extension("toml.previous");
    let replaced = config.exists();
    if replaced {
        std::fs::rename(&config, &previous).context("keeping the previous config")?;
    }
    let template = render_config(bind, profile);
    let paired = if replaced {
        crate::config::load_raw_entries(&previous)
    } else {
        Ok(Vec::new())
    };
    match paired {
        Ok(entries) if !entries.is_empty() => {
            write_with_mode(&config, &template, 0o600)?;
            crate::config::write_devices(&config, &entries).context("keeping the paired phones")?;
            println!(
                "The previous config is kept as {}. {} paired phone(s) stay paired.",
                previous.display(),
                entries.len()
            );
        }
        Err(_) => {
            println!(
                "The previous config could not be read, so this one starts fresh. It is kept at {}.",
                previous.display()
            );
            write_with_mode(&config, &template, 0o600)?;
        }
        Ok(_) => write_with_mode(&config, &template, 0o600)?,
    }
    Ok(())
}

/// A Firebase key that passed the check, with what the check found.
#[derive(Clone, Copy)]
pub struct CheckedKey<'a> {
    pub json: &'a str,
    pub verified: &'a Verified,
}

/// The notification choice a config file carries. A missing or unreadable
/// file means Off with the default interval, which is also what a fresh
/// template means.
/// Puts the notification sections of the kept config back into the config. The install
/// step writes the config from its template, which has none; a choice that changes
/// nothing must leave the server's own sections in place, exactly as it ran them.
fn carry_notification_sections(previous: &Path, config: &Path) -> Result<()> {
    let Some(kept) = std::fs::read_to_string(previous)
        .ok()
        .and_then(|raw| raw.parse::<toml::Value>().ok())
    else {
        return Ok(());
    };
    let mut doc: toml::Value = toml::from_str(
        &std::fs::read_to_string(config).with_context(|| format!("reading {}", config.display()))?,
    )
    .with_context(|| format!("parsing {}", config.display()))?;
    let mut carried = false;
    for name in ["notifications", "push"] {
        if let Some(section) = kept.get(name).cloned() {
            doc.as_table_mut()
                .context("the config is not a TOML table")?
                .insert(name.to_string(), section);
            carried = true;
        }
    }
    if carried {
        write_with_mode(config, &toml::to_string_pretty(&doc)?, 0o600)?;
    }
    Ok(())
}

fn previous_notifications(path: &Path) -> NotificationsChoice {
    let table = std::fs::read_to_string(path)
        .ok()
        .and_then(|raw| raw.parse::<toml::Value>().ok())
        .and_then(|doc| doc.get("notifications").and_then(|n| n.as_table()).cloned());
    let Some(table) = table else {
        return NotificationsChoice::default();
    };
    let mode = match table.get("mode").and_then(|m| m.as_str()) {
        Some("instant") => NotificationMode::Instant,
        Some("time") => NotificationMode::Time,
        _ => NotificationMode::Off,
    };
    let mut choice = NotificationsChoice {
        mode,
        interval_minutes: table
            .get("interval_minutes")
            .and_then(|i| i.as_integer())
            .and_then(|i| u32::try_from(i).ok())
            .unwrap_or(15),
    };
    if !NotificationsChoice::INTERVALS.contains(&choice.interval_minutes) {
        choice.interval_minutes = 15;
    }
    choice
}

/// Whether the key on disk is the committed one. Only Instant has a key.
fn key_matches_disk(layout: &Layout, loaded: &crate::settings::Loaded) -> bool {
    loaded.settings.notifications.mode != NotificationMode::Instant
        || std::fs::read_to_string(layout.firebase_key_file()).is_ok_and(|on_disk| {
            on_disk.trim() == loaded.credentials.firebase_key.expose().trim()
        })
}

/// Writes the notification choice into the server's config.
///
/// Instant gets the key file (mode 600), the push pipeline on, and the client
/// record from the check that admitted the key. Off and Time-based turn the
/// pipeline off and remove the key and the client record, so Off is true and
/// not merely a label. Nothing is written unless the choice, the key and the
/// project it was checked as agree. Returns whether the server must be
/// restarted to see the change.
pub fn apply_notifications(
    layout: &Layout,
    choice: NotificationsChoice,
    key: Option<CheckedKey<'_>>,
) -> Result<bool> {
    choice
        .validate()
        .map_err(|e| anyhow::anyhow!("the notification choice is not valid: {e}"))?;
    let config = layout.config_file();
    // What the server ran until now, kept by `write_config`.
    let previous = previous_notifications(&config.with_extension("toml.previous"));
    let mut key_changed = false;
    let raw = std::fs::read_to_string(&config)
        .with_context(|| format!("reading {}", config.display()))?;
    let mut doc: toml::Value = toml::from_str(&raw)
        .with_context(|| format!("parsing {}", config.display()))?;
    let table = doc.as_table_mut().context("the config is not a TOML table")?;
    let text = |s: &str| toml::Value::String(s.to_string());
    let mut take = |name: &str| {
        table
            .remove(name)
            .and_then(|v| match v {
                toml::Value::Table(t) => Some(t),
                _ => None,
            })
            .unwrap_or_default()
    };
    let mut notifications = take("notifications");
    let mut push = take("push");
    drop(take);

    notifications.insert(
        "mode".into(),
        text(match choice.mode {
            NotificationMode::Off => "off",
            NotificationMode::Instant => "instant",
            NotificationMode::Time => "time",
        }),
    );
    let stored_interval = notifications
        .get("interval_minutes")
        .and_then(toml::Value::as_integer)
        .unwrap_or_default();
    let interval_is_valid =
        NotificationsChoice::INTERVALS.contains(&(stored_interval.max(0) as u32));
    if choice.mode == NotificationMode::Time || !interval_is_valid {
        let minutes = if choice.mode == NotificationMode::Time {
            choice.interval_minutes
        } else {
            NotificationsChoice::default().interval_minutes
        };
        notifications.insert("interval_minutes".into(), toml::Value::Integer(minutes.into()));
    }
    push.insert(
        "enabled".into(),
        toml::Value::Boolean(choice.mode == NotificationMode::Instant),
    );
    match choice.mode {
        NotificationMode::Instant => {
            let key = key
                .as_ref()
                .context("Instant needs a key that passed the check; nothing was written")?;
            let json: serde_json::Value = serde_json::from_str(key.json)
                .context("the Firebase key is not a JSON file; nothing was written")?;
            let project = json["project_id"]
                .as_str()
                .filter(|p| !p.is_empty())
                .context("the Firebase key names no project; nothing was written")?;
            anyhow::ensure!(
                project == key.verified.project_id,
                "the checked key belongs to another project; nothing was written"
            );
            let key_file = layout.firebase_key_file();
            let staged = key_file.with_extension("json.new");
            key_changed = std::fs::read_to_string(&key_file)
                .map(|old| old.trim() != key.json.trim())
                .unwrap_or(true);
            write_with_mode(&staged, key.json, 0o600)?;
            std::fs::rename(&staged, &key_file)
                .with_context(|| format!("writing {}", key_file.display()))?;
            let client_file = layout.firebase_client_file();
            crate::notifications::save_client(
                &client_file,
                &FirebaseClient {
                    status: CacheStatus::Verified,
                    ..key.verified.client.clone()
                },
            )
            .with_context(|| format!("writing {}", client_file.display()))?;
            push.insert("dry_run".into(), toml::Value::Boolean(false));
            push.insert("service_account_file".into(), text(&utf8(&key_file)?));
            push.insert("project_id".into(), text(project));
            push.insert("client_file".into(), text(&utf8(&client_file)?));
            push.insert("state_file".into(), text(&utf8(&layout.push_state_file())?));
        }
        NotificationMode::Off | NotificationMode::Time => {
            // No key and no client record: the pipeline is off in fact.
            for stale in [layout.firebase_key_file(), layout.firebase_client_file()] {
                if stale.exists() {
                    std::fs::remove_file(&stale)
                        .with_context(|| format!("removing {}", stale.display()))?;
                }
            }
            for name in [
                "service_account_file",
                "project_id",
                "client_file",
                "state_file",
                "dry_run",
            ] {
                push.remove(name);
            }
        }
    }
    table.insert("notifications".into(), toml::Value::Table(notifications));
    table.insert("push".into(), toml::Value::Table(push));
    let staged = config.with_extension("toml.new");
    write_with_mode(&staged, &toml::to_string_pretty(&doc)?, 0o600)?;
    std::fs::rename(&staged, &config)
        .with_context(|| format!("writing {}", config.display()))?;
    // A server restarts when what it runs would differ: another mode or
    // interval, or another key. A rerun that changes nothing else leaves it alone.
    Ok(choice != previous || key_changed)
}

/// A path as the config spells it.
fn utf8(path: &Path) -> Result<String> {
    Ok(path
        .to_str()
        .with_context(|| format!("{} is not a UTF-8 path", path.display()))?
        .to_string())
}

/// Asks Google about the key once more, synchronously. Sends no push.
fn check_key(
    runtime: &tokio::runtime::Runtime,
    json: &str,
) -> std::result::Result<Verified, Stopped> {
    runtime.block_on(crate::notifications::verify_key_json(
        json,
        &GoogleEndpoints::production(),
    ))
}

/// The settings the wizard committed, read from where the wizard itself
/// keeps them. None when the wizard has not saved anything.
fn committed_settings() -> Result<Option<crate::settings::Loaded>> {
    let paths = crate::settings::Paths::from_environment()?;
    Ok(crate::settings::Store::open(&paths)?.load()?)
}

/// The Hermes profile the wizard saved: the one the dashboard runs in and every paired phone reaches (K68).
fn committed_profile() -> Result<String> {
    committed_settings()?
        .map(|loaded| loaded.settings.profile)
        .context("The wizard has saved no settings yet, so there is no Hermes profile to serve. Run karga setup.")
}

/// Writes the notification choice the wizard committed into the config that
/// Install just wrote, and restarts the Karga server when the choice is not
/// Off. For Instant the key is checked with Google once more on the way in:
/// a key that no longer passes leaves notifications Off and says why. The
/// rest of the setup stands either way.
fn apply_committed_notifications(layout: &Layout, service: Option<SocketAddr>) -> Result<()> {
    let Some(loaded) = committed_settings()? else {
        return Ok(());
    };
    let committed = loaded.settings.notifications;
    let kept = layout.config_file().with_extension("toml.previous");
    let previous = previous_notifications(&kept);
    if committed == previous && key_matches_disk(layout, &loaded) {
        // Already in force: no check with Google, no restart. `write_config` has just
        // rewritten the config from its template, which has no notification sections,
        // so the ones this server runs go back exactly as they were.
        carry_notification_sections(&kept, &layout.config_file())?;
        println!(
            "{}",
            if committed.mode == NotificationMode::Off {
                "Notifications are off on this server."
            } else {
                "Notifications are unchanged."
            }
        );
        return Ok(());
    }
    let mut chosen = committed;
    let mut key = None;
    let mut found = None;
    if committed.mode == NotificationMode::Instant {
        let json = loaded.credentials.firebase_key.expose();
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .context("starting the key check")?;
        match check_key(&runtime, json) {
            Ok(verified) => found = Some(verified),
            Err(stopped) => {
                println!(
                    "The Firebase key no longer passes Google's check ({}). Notifications stay Off.",
                    stopped.refusal.as_str()
                );
                println!("Everything else is installed. Run karga setup to manage notifications.");
                chosen.mode = NotificationMode::Off;
            }
        }
        key = found
            .as_ref()
            .map(|verified| CheckedKey { json, verified });
    }
    let restart = apply_notifications(layout, chosen, key.as_ref().copied())?;
    match chosen.mode {
        NotificationMode::Off if previous.mode == NotificationMode::Instant => {
            println!("Firebase key removed. Notifications are off.");
            println!("Replies still sync when you open Karga.");
        }
        NotificationMode::Off => println!("Notifications are off on this server."),
        NotificationMode::Instant => println!(
            "Instant notifications are on: this server sends wakes through your Firebase project {}.",
            key.as_ref().map(|k| k.verified.project_id.as_str()).unwrap_or_default()
        ),
        NotificationMode::Time => println!(
            "Time-based notifications are on: paired phones check for replies every {} minutes.",
            chosen.interval_minutes
        ),
    }
    if restart {
        restart_if(service)?;
    }
    Ok(())
}

/// Deletes the file a Firebase key was read from, when the user chose that at
/// "Key checked". Only after the install wrote a checked copy with the same
/// contents: a copy that is missing or different keeps the original. Says what
/// became of the file. The key itself is never printed.
pub fn remove_original_key(original: Option<&Path>) {
    let Some(original) = original else {
        return;
    };
    match crate::identity::home() {
        Ok(home) => remove_original_key_in(&Layout { home }, Some(original)),
        Err(e) => println!(
            "The key is saved. Karga could not find where to look for the original key file ({e})."
        ),
    }
}

fn remove_original_key_in(layout: &Layout, original: Option<&Path>) {
    let Some(original) = original else {
        return;
    };
    let saved = layout.firebase_key_file();
    // Never the file Karga itself saved, however the path is spelled.
    let same_file = original == saved
        || std::fs::canonicalize(original)
            .ok()
            .zip(std::fs::canonicalize(&saved).ok())
            .is_some_and(|(a, b)| a == b);
    if same_file {
        return;
    }
    let same_key = std::fs::read_to_string(original)
        .ok()
        .zip(std::fs::read_to_string(&saved).ok())
        .is_some_and(|(a, b)| a.trim() == b.trim());
    if !same_key {
        println!(
            "The original key file is kept: {}. Karga saved no checked copy of it to replace it with.",
            original.display()
        );
        return;
    }
    match std::fs::remove_file(original) {
        Ok(()) => println!("The original key file is deleted: {}", original.display()),
        Err(e) => println!(
            "The key is saved. Karga could not delete the original key file {} ({e}). Delete it yourself.",
            original.display()
        ),
    }
}

/// Restarts only the Karga server, so it reads what was just written. The
/// dashboard is left alone.
fn restart_server(addr: SocketAddr) -> Result<()> {
    systemctl(&["restart", SERVER_UNIT])?;
    if !wait_until(Duration::from_secs(60), || health_ok(addr)) {
        bail!("karga-core did not answer on {addr} after its restart; see: journalctl --user -u {SERVER_UNIT}");
    }
    Ok(())
}

fn speech_key_file(layout: &Layout) -> PathBuf {
    layout.config_dir().join("speech.key")
}
fn dictation_secret_file(layout: &Layout) -> PathBuf {
    layout.config_dir().join("dictation.secret")
}

/// The `[dictation]` table karga-core reads (K50). Keys are named by path, never inlined.
fn dictation_table(
    provider: crate::config::SpeechProvider,
    url: &str,
    model: &str,
    key_file: Option<&Path>,
    secret_file: &Path,
) -> toml::Value {
    let mut t = toml::map::Map::new();
    let provider = match provider {
        crate::config::SpeechProvider::Local => "local",
        crate::config::SpeechProvider::Api => "api",
    };
    t.insert("provider".into(), provider.into());
    t.insert("url".into(), url.into());
    if !model.is_empty() {
        t.insert("model".into(), model.into());
    }
    if let Some(key) = key_file {
        t.insert("key_file".into(), key.display().to_string().into());
    }
    t.insert("secret_file".into(), secret_file.display().to_string().into());
    toml::Value::Table(t)
}

/// Sets or removes `[dictation]` in karga-core's config.
fn set_dictation_section(config: &Path, table: Option<toml::Value>) -> Result<()> {
    let mut doc: toml::Value = toml::from_str(
        &std::fs::read_to_string(config).with_context(|| format!("reading {}", config.display()))?,
    )
    .with_context(|| format!("parsing {}", config.display()))?;
    let root = doc.as_table_mut().context("the config is not a TOML table")?;
    match table {
        Some(t) => {
            root.insert("dictation".into(), t);
        }
        None => {
            root.remove("dictation");
        }
    }
    write_private(config, &toml::to_string_pretty(&doc)?)
}

/// Stops and removes karga-whisper's service. Its venv and model stay, so choosing Local again is quick.
fn remove_whisper_service(layout: &Layout) -> Result<()> {
    let unit = layout.units_dir().join(WHISPER_UNIT);
    if unit.exists() {
        let _ = systemctl(&["disable", "--now", WHISPER_UNIT]);
        std::fs::remove_file(&unit).with_context(|| format!("removing {}", unit.display()))?;
        systemctl(&["daemon-reload"])?;
    }
    Ok(())
}

/// Applies the committed dictation choice (K50, K51) once the settings are written, then restarts
/// karga-core so it reads it. Skip removes the section; Local installs and starts karga-whisper;
/// an API writes its key file. A Local install that fails leaves dictation off and the rest running.
/// A second identity has no service to restart or start (K67): `service` is None, and karga-whisper
/// is installed without its unit, to be started by hand.
fn apply_committed_dictation(layout: &Layout, service: Option<SocketAddr>) -> Result<()> {
    use crate::config::SpeechProvider;
    use crate::dictation::local;
    let Some(loaded) = committed_settings()? else {
        return Ok(());
    };
    let config = layout.config_file();
    let secret = dictation_secret_file(layout);
    let key = speech_key_file(layout);
    let Some(dictation) = loaded.settings.dictation.as_ref() else {
        remove_whisper_service(layout)?;
        set_dictation_section(&config, None)?;
        let _ = std::fs::remove_file(&key);
        println!("Dictation is off. Phones show a send-first composer.");
        return restart_if(service);
    };
    if !secret.exists() {
        write_private(&secret, &local::random_hex(32)?)?;
    }
    match dictation.provider {
        SpeechProvider::Local => {
            let whisper = local::WhisperLayout { home: layout.home.clone() };
            let report = local::SystemReport::gather(&whisper.data_dir());
            let model = local::model(&dictation.speech.model).unwrap_or(&local::MODELS[0]);
            let installed = if !report.passes() {
                Err(anyhow::anyhow!("this computer no longer meets karga-whisper's requirements"))
            } else if let Some(why) = report.misfit(model) {
                Err(anyhow::anyhow!("the {} model {why}; choose another with karga setup dictation", model.id))
            } else {
                local::install(&whisper, report.threads(), model, service.is_some())
            };
            let token = match installed {
                Ok(token) => token,
                Err(e) => {
                    println!("karga-whisper was not installed: {e:#}");
                    println!(
                        "Dictation stays off. {} Run karga setup to try again.",
                        if service.is_some() { "Everything else is running." } else { "Everything else is saved." }
                    );
                    set_dictation_section(&config, None)?;
                    return restart_if(service);
                }
            };
            write_private(&key, &token)?;
            if service.is_some() {
                systemctl(&["daemon-reload"])?;
                // restart, not start: a rerun must load the new token.
                systemctl(&["enable", WHISPER_UNIT])?;
                systemctl(&["restart", WHISPER_UNIT])?;
                let whisper_addr: SocketAddr = format!("127.0.0.1:{}", local::port()).parse()?;
                println!("Starting karga-whisper (the first start loads the model)…");
                if !wait_until(Duration::from_secs(120), || TcpStream::connect_timeout(&whisper_addr, Duration::from_secs(1)).is_ok()) {
                    println!("karga-whisper did not start yet; see: journalctl --user -u {WHISPER_UNIT}");
                }
            } else {
                println!("karga-whisper is installed without a service (K67). Start it yourself:");
                println!("  KARGA_WHISPER_CONFIG={} {} {}", whisper.config_file().display(), whisper.venv().join("bin/python").display(), whisper.app_dir().join("server.py").display());
            }
            set_dictation_section(
                &config,
                // the model is recorded so phones can show it (F25.05)
                Some(dictation_table(SpeechProvider::Local, &format!("http://127.0.0.1:{}", local::port()), model.id, Some(&key), &secret)),
            )?;
            println!("Dictation is on: speech is transcribed on this computer by karga-whisper ({}).", model.id);
        }
        SpeechProvider::Api => {
            remove_whisper_service(layout)?;
            let api_key = loaded.credentials.speech.expose();
            let key_file = if api_key.is_empty() {
                let _ = std::fs::remove_file(&key);
                None
            } else {
                write_private(&key, api_key)?;
                Some(key.as_path())
            };
            set_dictation_section(
                &config,
                Some(dictation_table(SpeechProvider::Api, &dictation.speech.url, &dictation.speech.model, key_file, &secret)),
            )?;
            println!("Dictation is on: recordings go to {} through this server.", dictation.speech.url);
        }
    }
    restart_if(service)
}

/// Restarts the server after a change, when there is a service to restart: a second identity has none (K67).
fn restart_if(service: Option<SocketAddr>) -> Result<()> {
    if let Some(addr) = service {
        restart_server(addr)?;
    }
    Ok(())
}

/// The Karga units `karga restart` restarts, in start order: the ones whose unit file exists.
/// Hermes's own units are never on this list.
fn restart_plan(installed: impl Fn(&str) -> bool) -> Vec<&'static str> {
    [DASHBOARD_UNIT, WHISPER_UNIT, SERVER_UNIT]
        .into_iter()
        .filter(|unit| installed(unit))
        .collect()
}

/// `karga restart`: restarts Karga's own services and waits until karga-core answers again.
pub fn restart() -> Result<()> {
    if crate::identity::is_second() {
        bail!(
            "A second identity ({} is set) runs no service: stop it with Ctrl-C and start it again with karga run.",
            crate::identity::HOME_VAR
        );
    }
    check_platform(Path::new("systemctl"))?;
    let layout = Layout { home: crate::identity::home()? };
    let units = restart_plan(|unit| layout.units_dir().join(unit).is_file());
    if !units.contains(&SERVER_UNIT) {
        bail!("Karga is not installed as a service here. Run karga setup first.");
    }
    // Before anything is swapped: this binary asks the Hermes that is running whether it can talk to it.
    restart_gate(ask_hermes(&layout).as_ref())?;
    println!("Restarting {}…", units.iter().map(|u| u.trim_end_matches(".service")).collect::<Vec<_>>().join(", "));
    let mut args = vec!["restart"];
    args.extend(units.iter().copied());
    systemctl(&args)?;
    let addr = configured_address(&layout.config_file())?;
    if !wait_until(Duration::from_secs(60), || health_ok(addr)) {
        bail!("karga-core did not answer on {addr} after the restart; see: journalctl --user -u {SERVER_UNIT}");
    }
    println!("Karga is running again on {addr}.");
    if let Some(line) = hermes_line(addr) {
        println!("{line}");
    }
    Ok(())
}

/// The address karga-core listens on, from its config's `bind = "ip:port"`. The port comes from the
/// file as well: a second identity's is not the daily one (K67).
fn configured_address(config: &Path) -> Result<SocketAddr> {
    let text = std::fs::read_to_string(config).with_context(|| format!("reading {}", config.display()))?;
    let value: toml::Value = toml::from_str(&text).with_context(|| format!("reading {}", config.display()))?;
    value
        .get("bind")
        .and_then(|b| b.as_str())
        .and_then(|b| b.parse::<SocketAddr>().ok())
        .filter(|a| a.is_ipv4())
        .with_context(|| format!("{} has no usable bind address", config.display()))
}

/// Whether this user's services run without a login (systemd "linger"), so Karga starts at boot.
fn linger_enabled() -> bool {
    let user = std::env::var("USER").unwrap_or_default();
    Command::new("loginctl")
        .args(["show-user", &user, "--property=Linger", "--value"])
        .output()
        .map(|out| parse_linger(&String::from_utf8_lossy(&out.stdout)))
        .unwrap_or(false)
}

fn parse_linger(value: &str) -> bool {
    value.trim() == "yes"
}

/// What the start-at-boot answer means: an empty answer is yes.
fn wants_boot(answer: &str) -> Option<bool> {
    match answer.trim().to_ascii_lowercase().as_str() {
        "" | "y" | "yes" => Some(true),
        "n" | "no" => Some(false),
        _ => None,
    }
}

/// Asks whether Karga should start when the computer starts (before anyone logs in), and turns on
/// systemd linger for this user when the answer is yes. Skipped when linger is already on.
fn offer_start_at_boot() -> Result<()> {
    if linger_enabled() {
        println!("Karga starts when this computer starts.");
        return Ok(());
    }
    println!();
    println!("Karga's services start when you log in. They can also start when this computer starts,");
    println!("so your phone reaches Karga after a reboot without anyone logging in.");
    let yes = loop {
        match wants_boot(&ask("Start Karga when this computer starts? [Y/n] ")?) {
            Some(answer) => break answer,
            None => println!("Answer y or n."),
        }
    };
    if !yes {
        println!("Karga starts when you log in. To change this later: loginctl enable-linger");
        return Ok(());
    }
    let status = Command::new("loginctl").arg("enable-linger").status();
    if matches!(status, Ok(s) if s.success()) && linger_enabled() {
        println!("Karga now starts when this computer starts.");
    } else {
        let user = std::env::var("USER").unwrap_or_else(|_| "$USER".into());
        println!("This system needs an administrator for that. Run: sudo loginctl enable-linger {user}");
    }
    Ok(())
}

fn ask(prompt: &str) -> Result<String> {
    print!("{prompt}");
    std::io::stdout().flush()?;
    let mut line = String::new();
    if std::io::stdin().lock().read_line(&mut line)? == 0 {
        bail!("no answer given");
    }
    Ok(line.trim().to_string())
}

/// What to say once Setup has finished and the phone was not paired now.
fn pairing_notes(paired: usize) -> Vec<&'static str> {
    if paired == 0 {
        vec![
            "Setup is complete. The Karga server is running. No phone is paired yet.",
            "To pair a phone later, run:  karga pair",
            "It shows a code to scan in the Karga app within five minutes.",
            "To see paired phones, run:  karga devices",
        ]
    } else {
        vec![
            "Setup is complete. The Karga server is running. Your paired phones stay paired.",
            "To pair another phone, run:  karga pair",
            "To see paired phones, run:  karga devices",
        ]
    }
}

/// What `karga setup` does after the wizard saved its settings. Asks only what it cannot find on its own.
/// Karga runs its server and dashboard as systemd user services, so it supports Linux with systemd for now.
/// macOS is planned and not available yet. Checked before any file is written.
fn check_platform(systemctl: &Path) -> Result<()> {
    if !cfg!(target_os = "linux") {
        bail!("Karga runs on Linux for now. macOS support is planned; it is not available yet. Your settings are saved.");
    }
    let ready = Command::new(systemctl)
        .args(["--user", "show-environment"])
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .map(|s| s.success())
        .unwrap_or(false);
    if !ready {
        bail!("Karga needs systemd user services, and they are not available in this session. Log in to a session with systemd, then run karga setup again. Your settings are saved.");
    }
    Ok(())
}

pub fn after_setup(pair: PairChoice) -> Result<()> {
    if crate::identity::is_second() {
        return after_setup_identity();
    }
    check_platform(Path::new("systemctl"))?;
    let layout = Layout { home: crate::identity::home()? };
    let hermes = find_on_path("hermes").context(
        "Hermes is not installed or not on PATH. Install Hermes, then run karga setup again. Settings are saved.",
    )?;
    let server = find_on_path("karga-core")
        .or_else(|| std::env::current_exe().ok()?.parent().map(|d| d.join("karga-core")).filter(|p| p.is_file()))
        .context("karga-core is not installed next to karga. Install it, then run karga setup again.")?;
    let profile = committed_profile()?;
    let bind = reachable_address()?;
    // Before the services are swapped for the programs on disk: if a dashboard is running, this binary asks
    // its Hermes whether it can talk to it. On a first install nothing answers yet, and that is fine.
    restart_gate(ask_hermes(&layout).as_ref())?;
    println!("Installing the Hermes dashboard and the Karga server, then starting them…");
    install(&layout, &hermes, &server, bind, &profile)?;
    let addr = configured_address(&layout.config_file())?;
    apply_committed_notifications(&layout, Some(addr))?;
    apply_committed_dictation(&layout, Some(addr))?;
    println!("The Karga server is running.");
    offer_start_at_boot()?;
    match pair {
        PairChoice::Now => pair_phone(&layout.config_file()),
        PairChoice::Later => {
            println!();
            // A rerun keeps its paired phones, so it must not claim none is paired.
            let paired = crate::config::load_raw_entries(&layout.config_file())
                .map(|entries| entries.len())
                .unwrap_or(0);
            for line in pairing_notes(paired) {
                println!("{line}");
            }
            Ok(())
        }
    }
}

/// The address phones reach this computer at: its Tailscale address, or one the person types.
fn reachable_address() -> Result<Ipv4Addr> {
    match tailnet_ip() {
        Some(ip) => {
            println!("Using this computer's Tailscale address {ip}.");
            Ok(ip)
        }
        None => loop {
            let answer = ask("Tailscale is not running here. Enter the address your phone can reach this computer at: ")?;
            match parse_reachable_ip(&answer) {
                Some(ip) => return Ok(ip),
                None => println!("That is not a usable address. Try again."),
            }
        },
    }
}

/// `karga setup` under `KARGA_HOME` (K67): saves this identity's settings and installs nothing. No service,
/// no program, no unit: the identity is started by hand, with `karga run`.
fn after_setup_identity() -> Result<()> {
    let layout = Layout { home: crate::identity::home()? };
    find_on_path("hermes").context(
        "Hermes is not installed or not on PATH. Install Hermes, then run karga setup again. Settings are saved.",
    )?;
    let profile = committed_profile()?;
    let bind = reachable_address()?;
    install_identity(&layout, bind, &profile)?;
    apply_committed_notifications(&layout, None)?;
    apply_committed_dictation(&layout, None)?;
    let home = layout.home.display();
    let var = crate::identity::HOME_VAR;
    println!("Settings saved under {home}. Nothing was installed as a service, and no program was replaced.");
    println!();
    println!("Start this identity with:   {var}={home} karga run");
    println!("It listens on {} and its dashboard on 127.0.0.1:{}.", configured_address(&layout.config_file())?, dashboard_port());
    println!("Then pair a phone from another terminal:   {var}={home} karga pair");
    Ok(())
}

/// Writes a second identity's files and nothing else (K67): the dashboard token and the config, under its own
/// folder and with its own ports.
fn install_identity(layout: &Layout, bind: Ipv4Addr, profile: &str) -> Result<()> {
    ensure_dashboard_env(&layout.env_file())?;
    write_config(layout, bind, profile)
}


/// Whether the Karga server and dashboard user services are both running.
pub fn services_running() -> bool {
    ["karga-core", "karga-dashboard"].iter().all(|unit| {
        Command::new("systemctl")
            .args(["--user", "is-active", "--quiet", unit])
            .status()
            .map(|s| s.success())
            .unwrap_or(false)
    })
}

/// `karga run`, for a second identity only (K67): starts this identity's Hermes dashboard and its Karga server
/// in the foreground, each on its own port, and stops both when either leaves. Ctrl-C reaches all three, since
/// they share the terminal's process group.
pub fn run_identity() -> Result<()> {
    if !crate::identity::is_second() {
        bail!(
            "karga run is for a second identity: set {} to a folder first (K67). An installed Karga runs as a \
             service: karga restart",
            crate::identity::HOME_VAR
        );
    }
    let layout = Layout { home: crate::identity::home()? };
    let config = layout.config_file();
    if !config.is_file() {
        bail!(
            "This identity has no settings yet ({}). Run karga setup with the same {} first.",
            config.display(),
            crate::identity::HOME_VAR
        );
    }
    let addr = configured_address(&config)?;
    let profile = crate::config::load_raw(&config)?.profile;
    if !crate::settings::profile_name(&profile) {
        bail!("{} names no usable Hermes profile ({profile:?}). Run karga setup again.", config.display());
    }
    let hermes = find_on_path("hermes")
        .context("Hermes is not installed or not on PATH; this identity's dashboard cannot start without it.")?;
    let server = server_beside(std::env::current_exe().ok().as_deref())
        .or_else(|| find_on_path("karga-core"))
        .context("karga-core is not next to karga. Run this from the folder both are in (target/debug, or ~/.local/bin).")?;
    println!("Starting {}.", server.display());
    let token = dashboard_token(&layout.env_file())?;
    let dport = dashboard_port();
    let mut dashboard = Command::new(&hermes)
        // K68: the dashboard runs in the identity's profile, the one its phones reach.
        .args(dashboard_args(&profile, dport))
        .env("HERMES_DASHBOARD_SESSION_TOKEN", &token)
        .stdin(Stdio::null())
        .spawn()
        .with_context(|| format!("starting the dashboard ({})", hermes.display()))?;
    let dashboard_addr: SocketAddr = format!("127.0.0.1:{dport}").parse()?;
    if !wait_until(Duration::from_secs(30), || TcpStream::connect_timeout(&dashboard_addr, Duration::from_secs(1)).is_ok()) {
        let _ = stop(&mut dashboard);
        bail!("the dashboard did not start on {dashboard_addr}");
    }
    println!("This identity's dashboard is on {dashboard_addr}, in the Hermes profile {profile}.");
    let mut server = Command::new(&server)
        .arg("serve")
        .env("KARGA_CONFIG", &config)
        .env("KARGA_DASHBOARD_TOKEN", &token)
        .spawn()
        .with_context(|| format!("starting {}", server.display()))?;
    println!("This identity's Karga server is on {addr}. Ctrl-C stops both.");
    // On its own thread: the server and the dashboard are watched without a pause.
    std::thread::spawn(move || {
        if let Some(line) = hermes_line(addr) {
            println!("{line}");
        }
    });
    loop {
        if let Some(status) = server.try_wait()? {
            let _ = stop(&mut dashboard);
            return match status.code() {
                Some(0) => Ok(()),
                _ => bail!("karga-core left ({status}); the dashboard was stopped with it"),
            };
        }
        if let Some(status) = dashboard.try_wait()? {
            let _ = stop(&mut server);
            bail!("the dashboard left ({status}); karga-core was stopped with it");
        }
        std::thread::sleep(Duration::from_millis(200));
    }
}

/// Stops a child the gentle way (TERM), then firmly (KILL) if it has not left five seconds later.
fn stop(child: &mut Child) -> std::io::Result<()> {
    use rustix::process::{kill_process, Pid, Signal};
    if let Some(pid) = Pid::from_raw(child.id() as i32) {
        let _ = kill_process(pid, Signal::Term);
    }
    let deadline = Instant::now() + Duration::from_secs(5);
    while Instant::now() < deadline {
        if child.try_wait()?.is_some() {
            return Ok(());
        }
        std::thread::sleep(Duration::from_millis(100));
    }
    child.kill()
}

/// The token this identity's dashboard and server share, from the env file setup wrote.
fn dashboard_token(env_file: &Path) -> Result<String> {
    let text = std::fs::read_to_string(env_file).with_context(|| format!("reading {}", env_file.display()))?;
    text.lines()
        .find_map(|line| line.strip_prefix("HERMES_DASHBOARD_SESSION_TOKEN=").map(str::to_owned))
        .filter(|token| !token.is_empty())
        .with_context(|| format!("{} carries no dashboard token; run karga setup again", env_file.display()))
}

/// Stops and removes the Karga services, then deletes Karga's own files: settings, speech key, dashboard
/// token, paired phones and drafts. Hermes and its data are not touched. The programs in ~/.local/bin stay.
/// A second identity (K67) has no services, so the service manager is not asked: only its own files go.
pub fn uninstall() -> Result<()> {
    let home = crate::identity::home()?;
    if crate::identity::is_second() {
        println!("A second identity ({} is set) has no services. Its own files are removed, nothing else.", crate::identity::HOME_VAR);
    } else {
        let units = home.join(".config/systemd/user");
        // karga-server is the server's unit name before the module rename.
        for unit in ["karga-core", "karga-server", "karga-whisper", "karga-dashboard"] {
            // A unit that is already gone reports an error here; the goal is only that it is stopped and disabled.
            let _ = Command::new("systemctl")
                .args(["--user", "disable", "--now", &format!("{unit}.service")])
                .status();
            let file = units.join(format!("{unit}.service"));
            if file.exists() {
                std::fs::remove_file(&file).with_context(|| format!("removing {}", file.display()))?;
            }
        }
        let _ = Command::new("systemctl")
            .args(["--user", "daemon-reload"])
            .status();
        println!("Stopped and removed the Karga server and dashboard services.");
    }
    let paths = crate::settings::Paths::from_environment()?;
    let config_file = crate::config::config_path();
    let config_dir = config_file
        .parent()
        .map(Path::to_path_buf)
        .unwrap_or_else(|| paths.config.clone());
    remove_karga_files(&[
        paths.config.as_path(),
        paths.state.as_path(),
        config_dir.as_path(),
    ])?;
    // karga-whisper's code, Python environment and model: only Karga's own folder.
    let whisper = crate::dictation::local::WhisperLayout { home: home.clone() }.data_dir();
    if whisper.is_dir() {
        std::fs::remove_dir_all(&whisper).with_context(|| format!("removing {}", whisper.display()))?;
        let _ = std::fs::remove_dir(home.join(".local/share/karga"));
        println!("Removed karga-whisper, its Python environment and its speech model.");
    }
    println!("Removed Karga's settings, speech key, Firebase key, dashboard token and paired phones.");
    println!("Hermes and its data were not changed.");
    Ok(())
}

/// Removes only Karga's own files from each folder, then the folder itself if nothing else is left in it.
fn remove_karga_files(folders: &[&Path]) -> Result<()> {
    const NAMES: [&str; 18] = [
        "karga.toml",
        "karga.toml.previous",
        "karga.toml.new",
        "karga.toml.pairing.json",
        "karga.toml.pair-qr.svg",
        "dashboard.env",
        "settings.json",
        ".settings.lock",
        "draft.json",
        ".draft.lock",
        "firebase-service-account.json",
        "firebase-service-account.json.new",
        "firebase-client.json",
        "push-state.json",
        "device-activity.json",
        "speech.key",
        "dictation.secret",
        "karga-whisper.toml",
    ];
    for folder in folders {
        if !folder.is_dir() {
            continue;
        }
        for name in NAMES {
            remove_if_present(&folder.join(name))?;
        }
        for entry in
            std::fs::read_dir(folder).with_context(|| format!("reading {}", folder.display()))?
        {
            let path = entry?.path();
            let is_credentials = path
                .file_name()
                .and_then(|n| n.to_str())
                .is_some_and(|n| n.starts_with("credentials-") && n.ends_with(".json"));
            if is_credentials {
                remove_if_present(&path)?;
            }
        }
        // Only succeeds when the folder is empty; anything else the user keeps there stays.
        let _ = std::fs::remove_dir(folder);
    }
    Ok(())
}

fn remove_if_present(path: &Path) -> Result<()> {
    match std::fs::remove_file(path) {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e).with_context(|| format!("removing {}", path.display())),
    }
}

/// Pairs a phone: the code comes first, and the phone's name is asked once the phone has joined.
/// Until then the code carries a temporary name.
pub fn pair_phone(config: &Path) -> Result<()> {
    if crate::identity::is_second() {
        let addr = configured_address(config)?;
        if !health_ok(addr) {
            let home = crate::identity::home().map(|h| h.display().to_string()).unwrap_or_default();
            bail!(
                "The Karga server of this identity is not running on {addr}. Start it with: {}={home} karga run",
                crate::identity::HOME_VAR
            );
        }
    } else if !services_running() {
        bail!("The Karga server is not running. Start it with: systemctl --user start karga-core karga-dashboard");
    }
    let temporary = crate::cli::temporary_device_name();
    crate::cli::run_pair_qr(config, &temporary)?;
    println!();
    println!("Name this phone. The name appears in the server's device list.");
    loop {
        let answer = ask("Name for this phone [my-phone]: ")?;
        let Some(name) = phone_name(&answer) else {
            println!("Use letters, numbers, dots, dashes or underscores, with no spaces (up to 64 characters). Try again.");
            continue;
        };
        match crate::cli::rename_device(config, &temporary, &name) {
            Ok(()) => {
                println!("Saved this phone as '{name}'.");
                return Ok(());
            }
            Err(e) => println!("{e}. Choose another name."),
        }
    }
}

/// The label for the paired phone. An empty answer uses the default; anything else must follow the server's name rule.
fn phone_name(answer: &str) -> Option<String> {
    let name = answer.trim();
    if name.is_empty() {
        return Some("my-phone".into());
    }
    crate::cli::valid_name(name).then(|| name.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn scratch(tag: &str) -> PathBuf {
        let nanos = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos();
        std::env::temp_dir().join(format!("karga-install-{tag}-{}-{nanos}", std::process::id()))
    }

    #[test]
    fn a_restart_is_held_only_when_this_karga_cannot_talk_to_the_running_hermes() {
        use crate::wire::{Conformance, Dialect, Learned};
        let learned = |conformance| Learned {
            dialect: Dialect::Canonical,
            conformance,
            model: None,
        };
        let held = restart_gate(Some(&learned(Conformance::Broken(
            "prompt.submit: taken for a chat that does not exist".into(),
        ))))
        .unwrap_err()
        .to_string();
        assert!(
            held.contains("cannot talk to the Hermes that is running: prompt.submit: taken"),
            "{held}"
        );
        assert!(held.contains("nothing was restarted"), "{held}");
        assert!(held.contains("karga doctor"), "{held}");
        assert!(restart_gate(Some(&learned(Conformance::Ok))).is_ok());
        assert!(
            restart_gate(Some(&learned(Conformance::Drifted(
                "approval.respond: invalid_params (recorded: not_found)".into()
            ))))
            .is_ok(),
            "a wording that differs is no reason to hold a restart"
        );
        assert!(
            restart_gate(None).is_ok(),
            "a gateway that does not answer is no reason either"
        );
    }

    #[test]
    fn the_hermes_line_says_what_health_carries() {
        assert_eq!(
            hermes_summary(&serde_json::json!({"wire":"canonical","conformance":"ok"})),
            "Hermes, as this server sees it: wire canonical, conformance ok."
        );
        assert!(
            hermes_summary(&serde_json::json!({
                "wire":"canonical","conformance":"broken","detail":"model.options: refused, -32601 unknown method"
            }))
            .contains("CANNOT TALK TO THIS HERMES (wire canonical, broken: model.options: refused, -32601 unknown method)"),
            "{}",
            hermes_summary(&serde_json::json!({"wire":"canonical","conformance":"broken","detail":"model.options: refused, -32601 unknown method"}))
        );
        assert_eq!(
            hermes_summary(
                &serde_json::json!({"wire":"legacy","conformance":"drifted","detail":"x"})
            ),
            "Hermes, as this server sees it: wire legacy, conformance drifted: x."
        );
    }

    #[test]
    fn uninstall_removes_only_karga_files_and_keeps_hermes() {
        let root = scratch("uninstall");
        let config = root.join("config/karga");
        let state = root.join("state/karga");
        let hermes = root.join(".hermes");
        for dir in [&config, &state, &hermes.join("profiles/work")] {
            std::fs::create_dir_all(dir).unwrap();
        }
        for name in [
            "karga.toml",
            "dashboard.env",
            "settings.json",
            "credentials-abc.json",
            ".settings.lock",
            "firebase-service-account.json",
            "push-state.json",
            "device-activity.json",
            "speech.key",
            "dictation.secret",
            "karga-whisper.toml",
        ] {
            std::fs::write(config.join(name), "x").unwrap();
        }
        std::fs::write(state.join("draft.json"), "x").unwrap();
        std::fs::write(config.join("notes.txt"), "not Karga's").unwrap();
        std::fs::write(hermes.join("config.yaml"), "keep").unwrap();
        std::fs::write(hermes.join("profiles/work/SOUL.md"), "keep").unwrap();
        remove_karga_files(&[config.as_path(), state.as_path()]).unwrap();
        assert!(!config.join("karga.toml").exists());
        assert!(!config.join("credentials-abc.json").exists());
        assert!(
            !config.join("firebase-service-account.json").exists(),
            "the Firebase key leaves with the rest"
        );
        assert!(!config.join("push-state.json").exists());
        assert!(
            !config.join("device-activity.json").exists(),
            "the record of when phones were last seen leaves with the rest"
        );
        for name in ["speech.key", "dictation.secret", "karga-whisper.toml"] {
            assert!(!config.join(name).exists(), "{name} leaves with the rest");
        }
        assert!(!state.join("draft.json").exists());
        assert!(!state.exists(), "an empty Karga folder is removed");
        assert!(
            config.join("notes.txt").exists(),
            "files that are not Karga's stay"
        );
        assert!(
            hermes.join("config.yaml").exists() && hermes.join("profiles/work/SOUL.md").exists()
        );
        std::fs::remove_dir_all(&root).unwrap();
    }
    #[test]
    fn dictation_section_names_key_files_and_parses_back() {
        let home = scratch("dictation-section");
        std::fs::create_dir_all(&home).unwrap();
        let config = home.join("karga.toml");
        std::fs::write(&config, render_config("100.64.0.7".parse().unwrap(), "default")).unwrap();
        let table = dictation_table(
            crate::config::SpeechProvider::Api,
            "https://api.example.com/v1",
            "whisper-1",
            Some(Path::new("/k/speech.key")),
            Path::new("/k/dictation.secret"),
        );
        set_dictation_section(&config, Some(table)).unwrap();
        let text = std::fs::read_to_string(&config).unwrap();
        let parsed: crate::config::Config = toml::from_str(&text).unwrap();
        let d = parsed.dictation.unwrap();
        d.validate().unwrap();
        assert_eq!(d.key_file.as_deref(), Some(Path::new("/k/speech.key")));
        assert_eq!(parsed.bind, "100.64.0.7:8904", "the rest of the config is kept");
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(std::fs::metadata(&config).unwrap().permissions().mode() & 0o777, 0o600);
        set_dictation_section(&config, None).unwrap();
        let parsed: crate::config::Config = toml::from_str(&std::fs::read_to_string(&config).unwrap()).unwrap();
        assert!(parsed.dictation.is_none());
        std::fs::remove_dir_all(home).unwrap();
    }

    #[test]
    fn restart_covers_installed_karga_units_in_start_order() {
        let all = restart_plan(|_| true);
        assert_eq!(all, [DASHBOARD_UNIT, WHISPER_UNIT, SERVER_UNIT]);
        assert!(all.iter().all(|u| u.starts_with("karga-")), "never a Hermes unit");
        let no_whisper = restart_plan(|u| u != WHISPER_UNIT);
        assert_eq!(no_whisper, [DASHBOARD_UNIT, SERVER_UNIT]);
        assert!(restart_plan(|_| false).is_empty());
    }

    #[test]
    fn a_second_identity_gets_ports_of_its_own() {
        use crate::identity::{port_for, SECOND_OFFSET};
        assert_eq!(port_for(false, SERVER_PORT), SERVER_PORT);
        assert_eq!(port_for(false, DASHBOARD_PORT), DASHBOARD_PORT);
        assert_eq!(port_for(true, SERVER_PORT), SERVER_PORT + SECOND_OFFSET);
        assert_eq!(port_for(true, DASHBOARD_PORT), DASHBOARD_PORT + SECOND_OFFSET);
        assert_eq!(port_for(true, crate::dictation::local::PORT), crate::dictation::local::PORT + SECOND_OFFSET);
        // Ten apart is enough: server, dashboard and speech module each stay clear of every daily port.
        let daily = [SERVER_PORT, DASHBOARD_PORT, crate::dictation::local::PORT];
        for second in daily {
            let moved = port_for(true, second);
            assert!(!daily.contains(&moved), "{moved} is a daily port");
        }
    }

    #[test]
    fn installing_an_identity_writes_files_and_no_unit() {
        let home = scratch("identity");
        std::fs::create_dir_all(&home).unwrap();
        let layout = Layout { home: home.clone() };
        install_identity(&layout, "100.64.0.7".parse().unwrap(), "karga-dev").unwrap();
        assert_eq!(dashboard_token(&layout.env_file()).unwrap().len(), 64);
        assert_eq!(
            configured_address(&layout.config_file()).unwrap(),
            "100.64.0.7:8904".parse::<SocketAddr>().unwrap()
        );
        assert!(!layout.units_dir().join(SERVER_UNIT).exists(), "a second identity has no service");
        assert!(!layout.units_dir().join(DASHBOARD_UNIT).exists());
        assert_eq!(std::fs::metadata(layout.config_file()).unwrap().permissions().mode() & 0o777, 0o600);
        // A rerun keeps the paired phones, like the daily setup does.
        crate::config::write_devices(&layout.config_file(), &[crate::config::DeviceEntry::Named {
            name: "phone".into(),
            key: "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=".into(),
        }])
        .unwrap();
        install_identity(&layout, "100.64.0.7".parse().unwrap(), "karga-dev").unwrap();
        assert_eq!(crate::config::load_raw_entries(&layout.config_file()).unwrap().len(), 1);
        assert_eq!(crate::config::load_raw(&layout.config_file()).unwrap().profile, "karga-dev");
    }

    #[test]
    fn the_dashboard_token_comes_from_the_env_file() {
        let home = scratch("token");
        std::fs::create_dir_all(&home).unwrap();
        let file = home.join("dashboard.env");
        assert!(dashboard_token(&file).is_err(), "a missing file has no token");
        std::fs::write(&file, "OTHER=1\nHERMES_DASHBOARD_SESSION_TOKEN=\n").unwrap();
        assert!(dashboard_token(&file).is_err(), "an empty token is no token");
        std::fs::write(&file, "HERMES_DASHBOARD_SESSION_TOKEN=abc\n").unwrap();
        assert_eq!(dashboard_token(&file).unwrap(), "abc");
    }

    #[test]
    fn restart_reads_the_address_and_port_from_the_config() {
        let home = scratch("bind");
        std::fs::create_dir_all(&home).unwrap();
        let config = home.join("karga.toml");
        std::fs::write(&config, render_config("100.64.0.7".parse().unwrap(), "default")).unwrap();
        assert_eq!(configured_address(&config).unwrap(), "100.64.0.7:8904".parse::<SocketAddr>().unwrap());
        // A second identity's port is in its file, not assumed (K67).
        std::fs::write(&config, "bind = \"100.64.0.7:8914\"\n").unwrap();
        assert_eq!(configured_address(&config).unwrap(), "100.64.0.7:8914".parse::<SocketAddr>().unwrap());
        std::fs::write(&config, "upstream = \"ws://x\"\n").unwrap();
        assert!(configured_address(&config).is_err());
        std::fs::remove_dir_all(home).unwrap();
    }

    #[test]
    fn start_at_boot_answers_and_linger_state() {
        assert_eq!(wants_boot(""), Some(true), "Enter means yes");
        assert_eq!(wants_boot(" Y "), Some(true));
        assert_eq!(wants_boot("no"), Some(false));
        assert_eq!(wants_boot("maybe"), None);
        assert!(parse_linger("yes\n"));
        assert!(!parse_linger("no\n"));
        assert!(!parse_linger(""));
    }

    #[test]
    fn the_karga_server_unit_is_retired_and_settings_stay() {
        let home = scratch("retire");
        let layout = Layout { home: home.clone() };
        let bin = home.join(".local/bin");
        std::fs::create_dir_all(&bin).unwrap();
        std::fs::create_dir_all(layout.units_dir()).unwrap();
        std::fs::create_dir_all(layout.config_dir()).unwrap();
        std::fs::write(bin.join("karga-server"), "old").unwrap();
        std::fs::write(bin.join("karga-core"), "new").unwrap();
        std::fs::write(layout.units_dir().join(LEGACY_SERVER_UNIT), "[Unit]").unwrap();
        std::fs::write(layout.config_file(), "bind = \"100.64.0.1:8904\"").unwrap();
        let mut calls = Vec::new();
        let retired = retire_legacy_server(&layout, &bin.join("karga-core"), |args| {
            calls.push(args.join(" "));
            Ok(())
        })
        .unwrap();
        assert!(retired);
        assert_eq!(calls, ["disable --now karga-server.service", "daemon-reload"]);
        assert!(!layout.units_dir().join(LEGACY_SERVER_UNIT).exists());
        assert!(!bin.join("karga-server").exists());
        assert!(bin.join("karga-core").exists());
        assert!(layout.config_file().exists(), "settings and paired phones are kept");
        // Nothing to retire the second time, and no service is touched.
        let mut again = 0;
        assert!(!retire_legacy_server(&layout, &bin.join("karga-core"), |_| {
            again += 1;
            Ok(())
        })
        .unwrap());
        assert_eq!(again, 0);
        std::fs::remove_dir_all(home).unwrap();
    }

    #[test]
    fn phone_name_defaults_and_follows_the_server_rule() {
        assert_eq!(phone_name(""), Some("my-phone".into()));
        assert_eq!(phone_name("  "), Some("my-phone".into()));
        assert_eq!(phone_name(" tablet "), Some("tablet".into()));
        assert_eq!(phone_name("Folding Phone"), None);
        assert_eq!(phone_name("a/b"), None);
        assert_eq!(phone_name(&"x".repeat(65)), None);
    }
    #[cfg(target_os = "linux")]
    #[test]
    fn platform_check_needs_a_working_systemd_user_session() {
        // Real programs that exist on every Linux system; no script is written and run here.
        assert!(check_platform(Path::new("true")).is_ok());
        assert!(check_platform(Path::new("false")).is_err());
        assert!(check_platform(Path::new("/nonexistent/systemctl")).is_err());
    }
    #[test]
    fn karga_folders_are_private_whatever_the_umask() {
        let root = scratch("private-dir");
        let file = root.join("config/karga/karga.toml");
        write_with_mode(&file, "x", 0o600).unwrap();
        let dir = file.parent().unwrap();
        assert_eq!(
            std::fs::metadata(dir).unwrap().permissions().mode() & 0o777,
            0o700
        );
        std::fs::remove_dir_all(&root).unwrap();
    }
    #[test]
    fn config_names_the_bind_address_and_no_devices() {
        let text = render_config(Ipv4Addr::new(100, 64, 0, 25), "karga");
        assert!(text.contains("bind = \"100.64.0.25:8904\""));
        assert!(text.contains("upstream = \"ws://127.0.0.1:9119/api/ws\""));
        assert!(!text.contains("[[devices]]"));
        // K68: the profile the wizard saved, the one every paired phone reaches.
        let cfg: crate::config::Config = toml::from_str(&text).unwrap();
        assert_eq!(cfg.profile, "karga");
        // karga-dev #20 (D1): nothing to name. The template points at no `bots` line, and writes none.
        assert!(!text.contains("bots = "), "{text}");
        assert!(
            cfg.bots.is_empty(),
            "every profile of the machine is a bot without a line"
        );
    }

    /// karga-dev #20 (D1, V's decision A of 2026-12-14): on a machine with several Hermes profiles, the config the
    /// wizard writes needs no line edited by hand for the phone's rail to list them all. The roster takes the default
    /// bot from the config and every other profile from the gateway's answer (`bots.rs`).
    #[test]
    fn the_wizards_config_offers_every_profile_of_a_machine_with_several() {
        let text = render_config(Ipv4Addr::new(100, 64, 0, 25), "karga");
        // (the dashboard token comes from the environment overlay when the server runs: not in the template)
        let cfg: crate::config::Config = toml::from_str(&text).unwrap();
        assert!(cfg.bots.is_empty(), "the wizard writes no bots line");
        let roster = crate::bots::Roster::new(&cfg.profile);
        assert_eq!(
            serde_json::to_value(roster.get().health()).unwrap(),
            serde_json::json!([{"name": "karga", "served": true}]),
            "before the gateway answers: the default bot alone"
        );
        // what the gateway answers on a machine with four profiles, one of which it does not serve
        let listed: Vec<(String, bool)> = [
            ("default", true),
            ("karga", true),
            ("lab", false),
            ("ops", true),
        ]
        .iter()
        .map(|(name, served)| (name.to_string(), *served))
        .collect();
        assert!(roster.learn(&listed), "the gateway's answer");
        assert_eq!(
            serde_json::to_value(roster.get().health()).unwrap(),
            serde_json::json!([
                {"name": "karga", "served": true},
                {"name": "default", "served": true},
                {"name": "lab", "served": false},
                {"name": "ops", "served": true},
            ]),
            "the default bot first, then every profile of the machine, the one not served shown as such"
        );
    }

    #[test]
    fn server_unit_reads_the_config_and_never_carries_the_token() {
        let unit = render_server_unit(
            Path::new("/home/x/.local/bin/karga-core"),
            Path::new("/home/x/.config/karga/karga.toml"),
            Path::new("/home/x/.config/karga/dashboard.env"),
        );
        assert!(unit.contains("Environment=KARGA_CONFIG=/home/x/.config/karga/karga.toml"));
        assert!(unit.contains("exec /home/x/.local/bin/karga-core serve"));
        assert!(unit.contains("EnvironmentFile=/home/x/.config/karga/dashboard.env"));
        assert!(!unit.contains("HERMES_DASHBOARD_SESSION_TOKEN="));
    }

    #[test]
    fn dashboard_unit_runs_the_hermes_dashboard_on_localhost() {
        let unit = render_dashboard_unit(Path::new("/home/x/.local/bin/hermes"), Path::new("/home/x/.config/karga/dashboard.env"), "karga");
        // K68: its own server in the server's profile; Hermes would otherwise route a named profile to the machine
        // dashboard, which runs in `default`.
        assert!(unit.contains(
            "ExecStart=/home/x/.local/bin/hermes --profile karga dashboard --port 9119 --host 127.0.0.1 --no-open --isolated\n"
        ));
        // `default` is the machine dashboard's own profile, named so Hermes' sticky profile never decides.
        assert_eq!(
            dashboard_args("default", 9119).join(" "),
            "--profile default dashboard --port 9119 --host 127.0.0.1 --no-open"
        );
    }

    #[test]
    fn a_new_dashboard_token_is_private_and_an_existing_one_is_kept() {
        let dir = scratch("env");
        let path = dir.join("dashboard.env");
        assert!(ensure_dashboard_env(&path).unwrap());
        let first = std::fs::read_to_string(&path).unwrap();
        let token = first.trim().strip_prefix("HERMES_DASHBOARD_SESSION_TOKEN=").unwrap();
        assert_eq!(token.len(), 64);
        assert!(token.chars().all(|c| c.is_ascii_hexdigit()));
        assert_eq!(std::fs::metadata(&path).unwrap().permissions().mode() & 0o777, 0o600);
        assert!(!ensure_dashboard_env(&path).unwrap());
        assert_eq!(std::fs::read_to_string(&path).unwrap(), first);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn only_a_phone_reachable_address_is_accepted() {
        assert_eq!(parse_reachable_ip("100.64.0.25"), Some(Ipv4Addr::new(100, 64, 0, 25)));
        assert_eq!(parse_reachable_ip(" 192.168.1.20 "), Some(Ipv4Addr::new(192, 168, 1, 20)));
        assert_eq!(parse_reachable_ip("127.0.0.1"), None);
        assert_eq!(parse_reachable_ip("0.0.0.0"), None);
        assert_eq!(parse_reachable_ip("not-an-address"), None);
    }

    #[test]
    fn a_second_identity_starts_the_server_beside_it() {
        let dir = std::env::temp_dir().join(format!("karga-beside-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let karga = dir.join("karga");
        assert_eq!(server_beside(Some(&karga)), None, "none there: PATH is asked");
        std::fs::write(dir.join("karga-core"), "").unwrap();
        assert_eq!(server_beside(Some(&karga)), Some(dir.join("karga-core")));
        assert_eq!(server_beside(None), None);
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn paths_with_spaces_are_refused_for_service_files() {
        assert!(check_unit_path(Path::new("/home/x/bin/karga-core")).is_ok());
        assert!(check_unit_path(Path::new("/home/x/my bin/karga-core")).is_err());
    }
}

#[cfg(test)]
mod notification_tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    fn scratch(tag: &str) -> Layout {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        Layout {
            home: std::env::temp_dir().join(format!(
                "karga-notify-{tag}-{}-{nanos}",
                std::process::id()
            )),
        }
    }

    #[test]
    fn the_original_key_file_goes_only_once_an_identical_checked_copy_is_saved() {
        let layout = scratch("original-key");
        let original = layout.home.join("downloads/karga-key.json");
        std::fs::create_dir_all(original.parent().unwrap()).unwrap();
        std::fs::write(&original, "{\"project_id\":\"karga-1234\"}\n").unwrap();
        // Nothing saved yet: the original stays.
        remove_original_key_in(&layout, Some(&original));
        assert!(original.exists(), "no checked copy, nothing deleted");
        std::fs::create_dir_all(layout.config_dir()).unwrap();
        write_private(
            &layout.firebase_key_file(),
            "  {\"project_id\":\"karga-1234\"} ",
        )
        .unwrap();
        // The file Karga itself saved is never a candidate.
        let own = layout.firebase_key_file();
        remove_original_key_in(&layout, Some(&own));
        assert!(
            own.exists(),
            "the saved key is not deleted as its own original"
        );
        assert!(original.exists());
        // A saved copy that differs keeps the original.
        std::fs::write(&layout.firebase_key_file(), "{\"project_id\":\"other\"}").unwrap();
        remove_original_key_in(&layout, Some(&original));
        assert!(original.exists(), "another key was saved");
        // The same key, saved: the original goes and the copy stays.
        std::fs::write(
            &layout.firebase_key_file(),
            "{\"project_id\":\"karga-1234\"}\n",
        )
        .unwrap();
        remove_original_key_in(&layout, Some(&original));
        assert!(!original.exists());
        assert!(layout.firebase_key_file().exists());
        // No request, nothing happens.
        remove_original_key_in(&layout, None);
        std::fs::remove_dir_all(&layout.home).unwrap();
    }

    fn bind() -> Ipv4Addr {
        "10.0.0.1".parse().unwrap()
    }

    /// One table of the config, as the server will read it.
    fn table(path: &Path, name: &str) -> toml::Value {
        std::fs::read_to_string(path)
            .unwrap()
            .parse::<toml::Value>()
            .unwrap()[name]
            .clone()
    }

    /// A service-account file and what its check found, for one project.
    fn checked(project: &str) -> (String, Verified) {
        let json = format!(
            r#"{{"type":"service_account","project_id":"{project}","private_key":"not-a-real-key","client_email":"karga@{project}.iam.gserviceaccount.com"}}"#
        );
        let verified = Verified {
            project_id: project.into(),
            client: FirebaseClient {
                project_id: project.into(),
                sender_id: "123456789".into(),
                application_id: "1:123456789:android:abc123".into(),
                api_key: "public-api-key".into(),
                verified_at: 1,
                status: CacheStatus::Verified,
            },
        };
        (json, verified)
    }

    #[test]
    fn a_rerun_keeps_paired_phones_and_the_previous_config() {
        let layout = scratch("rerun");
        let config = layout.config_file();
        let hand = "bind = \"1.2.3.4:8904\"\n[[devices]]\nname = \"phone\"\nkey = \"AAAA\"\n[push]\nenabled = false\n";
        write_with_mode(&config, hand, 0o600).unwrap();
        write_config(&layout, bind(), "default").unwrap();
        let previous = config.with_extension("toml.previous");
        assert_eq!(std::fs::read_to_string(&previous).unwrap(), hand);
        let entries = crate::config::load_raw_entries(&config).unwrap();
        assert_eq!(entries.len(), 1);
        assert!(matches!(
            &entries[0],
            crate::config::DeviceEntry::Named { name, .. } if name.as_str() == "phone"
        ));
        let text = std::fs::read_to_string(&config).unwrap();
        assert!(text.contains("bind = \"10.0.0.1:8904\""));
        assert!(!text.contains("[push]"), "the template decides the settings");
        // A backup without a current config brings nothing back.
        std::fs::remove_file(&config).unwrap();
        write_config(&layout, bind(), "default").unwrap();
        assert!(crate::config::load_raw_entries(&config).unwrap().is_empty());
    }

    #[test]
    fn off_removes_the_key_and_the_client_record_and_turns_the_pipeline_off() {
        let layout = scratch("off");
        write_config(&layout, bind(), "default").unwrap();
        write_with_mode(&layout.firebase_key_file(), "old key", 0o600).unwrap();
        write_with_mode(&layout.firebase_client_file(), "{}", 0o600).unwrap();
        let restart = apply_notifications(&layout, NotificationsChoice::default(), None).unwrap();
        assert!(!restart, "Off is what a fresh config already means");
        assert!(!layout.firebase_key_file().exists());
        assert!(!layout.firebase_client_file().exists());
        let config = layout.config_file();
        assert_eq!(table(&config, "notifications")["mode"].as_str(), Some("off"));
        assert_eq!(table(&config, "push")["enabled"].as_bool(), Some(false));
        assert_eq!(
            std::fs::metadata(&config).unwrap().permissions().mode() & 0o777,
            0o600
        );
    }

    #[test]
    fn time_based_writes_the_interval_and_no_key() {
        let layout = scratch("time");
        write_config(&layout, bind(), "default").unwrap();
        let choice = NotificationsChoice {
            mode: NotificationMode::Time,
            interval_minutes: 30,
        };
        assert!(apply_notifications(&layout, choice, None).unwrap());
        let config = layout.config_file();
        assert_eq!(
            table(&config, "notifications")["mode"].as_str(),
            Some("time")
        );
        assert_eq!(
            table(&config, "notifications")["interval_minutes"].as_integer(),
            Some(30)
        );
        assert_eq!(table(&config, "push")["enabled"].as_bool(), Some(false));
        assert!(!layout.firebase_key_file().exists());
        // An interval outside the three values is refused before anything is written.
        let before = std::fs::read_to_string(&config).unwrap();
        let bad = NotificationsChoice {
            mode: NotificationMode::Time,
            interval_minutes: 20,
        };
        assert!(apply_notifications(&layout, bad, None).is_err());
        assert_eq!(std::fs::read_to_string(&config).unwrap(), before);
    }

    #[test]
    fn instant_writes_the_key_privately_the_pipeline_and_the_client_record() {
        let layout = scratch("instant");
        write_config(&layout, bind(), "default").unwrap();
        let (json, verified) = checked("proj-1");
        let key = CheckedKey {
            json: &json,
            verified: &verified,
        };
        let choice = NotificationsChoice {
            mode: NotificationMode::Instant,
            interval_minutes: 15,
        };
        assert!(apply_notifications(&layout, choice, Some(key)).unwrap());
        let key_file = layout.firebase_key_file();
        assert_eq!(std::fs::read_to_string(&key_file).unwrap(), json);
        assert_eq!(
            std::fs::metadata(&key_file).unwrap().permissions().mode() & 0o777,
            0o600
        );
        let config = layout.config_file();
        assert_eq!(
            table(&config, "notifications")["mode"].as_str(),
            Some("instant")
        );
        let push = table(&config, "push");
        assert_eq!(push["enabled"].as_bool(), Some(true));
        assert_eq!(push["dry_run"].as_bool(), Some(false));
        assert_eq!(push["project_id"].as_str(), Some("proj-1"));
        assert_eq!(push["service_account_file"].as_str(), key_file.to_str());
        assert_eq!(
            push["client_file"].as_str(),
            layout.firebase_client_file().to_str()
        );
        assert_eq!(push["state_file"].as_str(), layout.push_state_file().to_str());
        let client = crate::notifications::load_client(&layout.firebase_client_file()).unwrap();
        assert_eq!(client.api_key, "public-api-key");
        assert_eq!(client.status, CacheStatus::Verified);
        // The config never carries the key itself.
        assert!(!std::fs::read_to_string(&config)
            .unwrap()
            .contains("not-a-real-key"));
        // Choosing Off afterwards removes all of it again.
        apply_notifications(&layout, NotificationsChoice::default(), None).unwrap();
        assert!(!key_file.exists());
        assert!(!layout.firebase_client_file().exists());
        let push = table(&config, "push");
        assert_eq!(push["enabled"].as_bool(), Some(false));
        assert!(push.get("service_account_file").is_none());
    }

    #[test]
    fn instant_without_a_matching_checked_key_writes_nothing() {
        let layout = scratch("refused");
        write_config(&layout, bind(), "default").unwrap();
        let config = layout.config_file();
        let before = std::fs::read_to_string(&config).unwrap();
        let choice = NotificationsChoice {
            mode: NotificationMode::Instant,
            interval_minutes: 15,
        };
        assert!(apply_notifications(&layout, choice, None).is_err());
        let (json, verified) = checked("proj-1");
        let (_, other_project) = checked("proj-2");
        // The check found another project than the key names.
        let mismatch = CheckedKey {
            json: &json,
            verified: &other_project,
        };
        assert!(apply_notifications(&layout, choice, Some(mismatch)).is_err());
        // Not a JSON file.
        let not_json = CheckedKey {
            json: "not json",
            verified: &verified,
        };
        assert!(apply_notifications(&layout, choice, Some(not_json)).is_err());
        assert_eq!(std::fs::read_to_string(&config).unwrap(), before);
        assert!(!layout.firebase_key_file().exists());
        assert!(!layout.firebase_client_file().exists());
        assert!(!layout
            .firebase_key_file()
            .with_extension("json.new")
            .exists());
        assert!(!config.with_extension("toml.new").exists());
    }

    /// What the server ran until this rerun. `write_config` keeps that file.
    fn ran(layout: &Layout, mode: &str, interval_minutes: i64) {
        std::fs::write(
            layout.config_file().with_extension("toml.previous"),
            format!("[notifications]\nmode = \"{mode}\"\ninterval_minutes = {interval_minutes}\n"),
        )
        .unwrap();
    }
    fn kept(layout: &Layout) -> std::path::PathBuf {
        let path = layout.config_file().with_extension("toml.previous");
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        path
    }

    #[test]
    fn the_previous_choice_is_read_from_the_kept_config_and_defaults_to_off() {
        let layout = scratch("previous");
        assert_eq!(
            previous_notifications(&kept(&layout)),
            NotificationsChoice::default(),
            "no kept config: a first install"
        );
        std::fs::write(kept(&layout), "[server]\nbind = \"127.0.0.1:8904\"\n").unwrap();
        assert_eq!(
            previous_notifications(&kept(&layout)),
            NotificationsChoice::default(),
            "no notifications table: the template's Off"
        );
        ran(&layout, "instant", 60);
        assert_eq!(
            previous_notifications(&kept(&layout)),
            NotificationsChoice {
                mode: NotificationMode::Instant,
                interval_minutes: 60
            }
        );
        ran(&layout, "time", 45);
        assert_eq!(
            previous_notifications(&kept(&layout)).interval_minutes,
            15,
            "an interval outside the three values falls back to the default"
        );
    }

    #[test]
    fn the_server_restarts_when_what_it_runs_would_differ_and_otherwise_not() {
        let time = |minutes| NotificationsChoice {
            mode: NotificationMode::Time,
            interval_minutes: minutes,
        };
        // A first install with Off: no server was sending anything.
        let layout = scratch("first-off");
        write_config(&layout, bind(), "default").unwrap();
        assert!(!apply_notifications(&layout, NotificationsChoice::default(), None).unwrap());
        // A rerun that turns Instant off: the server kept sending until it restarted.
        let layout = scratch("instant-off");
        write_config(&layout, bind(), "default").unwrap();
        ran(&layout, "instant", 15);
        assert!(apply_notifications(&layout, NotificationsChoice::default(), None).unwrap());
        // A rerun that changes nothing leaves the server alone.
        let layout = scratch("same-time");
        write_config(&layout, bind(), "default").unwrap();
        ran(&layout, "time", 30);
        assert!(!apply_notifications(&layout, time(30), None).unwrap());
        // Another interval is a change.
        ran(&layout, "time", 30);
        assert!(apply_notifications(&layout, time(60), None).unwrap());
    }

    #[test]
    fn a_finished_rerun_does_not_claim_that_no_phone_is_paired() {
        assert!(pairing_notes(0)[0].contains("No phone is paired yet"));
        assert!(pairing_notes(1)[0].contains("Your paired phones stay paired"));
        assert!(pairing_notes(2).iter().all(|line| !line.contains("No phone is paired")));
        assert!(pairing_notes(2).iter().any(|line| line.contains("karga devices")));
    }

    #[test]
    fn an_unchanged_rerun_puts_back_what_the_server_runs_after_the_config_rewrite() -> Result<()> {
        let layout = scratch("unchanged-carry");
        write_config(&layout, bind(), "default").unwrap();
        let (json, verified) = checked("karga-1234");
        let instant = crate::settings::NotificationsChoice {
            mode: NotificationMode::Instant,
            interval_minutes: 15,
        };
        assert!(apply_notifications(
            &layout,
            instant,
            Some(CheckedKey {
                json: &json,
                verified: &verified
            })
        )?);
        let running = std::fs::read_to_string(layout.config_file()).unwrap();
        // The install step rewrites the config from its template: phones stay, sections go.
        write_config(&layout, bind(), "default").unwrap();
        let kept = layout.config_file().with_extension("toml.previous");
        assert_eq!(previous_notifications(&kept), instant);
        assert!(!std::fs::read_to_string(layout.config_file())
            .unwrap()
            .contains("notifications"));
        carry_notification_sections(&kept, &layout.config_file())?;
        assert_eq!(
            std::fs::read_to_string(layout.config_file()).unwrap(),
            running,
            "as the server runs it, byte for byte"
        );
        Ok(())
    }

    #[test]
    fn nothing_is_carried_from_a_config_that_had_no_notification_sections() -> Result<()> {
        let layout = scratch("unchanged-carry-none");
        write_config(&layout, bind(), "default").unwrap();
        let template = std::fs::read_to_string(layout.config_file()).unwrap();
        carry_notification_sections(
            &layout.config_file().with_extension("toml.previous"),
            &layout.config_file(),
        )?;
        assert_eq!(std::fs::read_to_string(layout.config_file()).unwrap(), template);
        Ok(())
    }
}
