//! Operator command boundary. Unimplemented production actions fail closed.
use crate::setup::{backend::Backend, Scenario, Setup};
use crate::{
    settings::Paths,
    setup::session::{Exit, Session},
};
use anyhow::{bail, Result};
use std::{
    io::{self, IsTerminal},
    path::PathBuf,
};

const HELP: &str = "karga — Hermes companion server\n\nUsage:\n  karga setup [--no-color] [--ascii]\n  karga setup dictation         turn dictation on, off, or change how it works\n  karga setup notifications     choose Instant, Time-based or Off\n  karga pair                    pair another phone (code first, then its name)\n  karga devices                 list paired phones\n  karga unpair <name>           remove a paired phone (type its name to confirm)\n  karga doctor                   what Karga can see of Hermes, and whether a phone's chat can work\n  karga restart                 restart Karga's services (never Hermes's gateway)\n  karga update                  move to the newest release, rebuild, update and restart Karga\n  karga update --edge           follow the branch's tip instead (development)\n  karga run                      (KARGA_HOME only) start a development identity's dashboard and server\n  karga setup --preview [--scenario NAME] [--no-color] [--ascii]\n  karga setup --sandbox DIRECTORY [--scenario NAME] [--no-color] [--ascii]\n  karga --help\n  karga --version\n\nPreview is read-only. Sandbox saves private settings/drafts only beneath\nan explicit absolute directory; use a disposable directory for testing.\nBoth use fixture profiles, never contact endpoints or change profiles/services.\n\nkarga setup [--no-color] [--ascii]\n  Reads your running Hermes (it never starts or stops it), lists its real\n  profiles and saves private Karga settings. After you confirm, it installs and starts the Karga services.\nScenarios: ready, hermes-missing, hermes-stopped, hermes-auth, hermes-old,\n           tailscale-offline, key-upload\n\nA development identity (K67) is a second Karga with its own settings, data, keys and\nports: run commands with KARGA_HOME=<folder>. karga setup then installs nothing, and\nkarga run starts its dashboard and server in the foreground (Ctrl-C stops both).\n\nThe karga-core executable is the bridge itself; systemd starts it.\n";
#[derive(Debug, PartialEq, Eq)]
enum Command {
    Help,
    Version,
    /// Pair another phone: the code first, then the phone's name.
    Pair,
    /// List the paired phones by name.
    Devices,
    /// Restart Karga's own services.
    Restart,
    /// What Karga can see of Hermes, and whether a phone's chat can work.
    Doctor,
    /// Fetch the newest release, rebuild and install, then hand over to the new karga ([Command::UpdateFinish]).
    Update,
    /// The same, following the branch's tip: [crate::update::Channel::Edge].
    UpdateEdge,
    /// The second half of an update, run by the karga that update just installed.
    UpdateFinish,
    /// Start a second identity's dashboard and server in the foreground (K67).
    Run,
    /// Unpair one phone after the user types its name.
    Unpair { name: String },
    /// Ordinary setup against the user's real Hermes and private Karga settings.
    Live {
        color: bool,
        ascii: bool,
        /// `karga setup dictation`: open at the dictation change, as the phone's Settings tells you to.
        dictation: bool,
        /// `karga setup notifications`: open at the notification mode, as the phone's Notifications page says.
        notifications: bool,
    },
    Preview {
        sandbox: Option<PathBuf>,
        scenario: Scenario,
        color: bool,
        ascii: bool,
    },
}
fn parse(args: &[String]) -> Result<Command> {
    if args.is_empty() || args == ["--help"] || args == ["-h"] {
        return Ok(Command::Help);
    }
    if args == ["--version"] {
        return Ok(Command::Version);
    }
    if args == ["pair"] {
        return Ok(Command::Pair);
    }
    match args {
        [cmd] if cmd.as_str() == "devices" => return Ok(Command::Devices),
        [cmd] if cmd.as_str() == "restart" => return Ok(Command::Restart),
        [cmd] if cmd.as_str() == "doctor" => return Ok(Command::Doctor),
        [cmd] if cmd.as_str() == "run" => return Ok(Command::Run),
        [cmd] if cmd.as_str() == "update" => return Ok(Command::Update),
        [cmd, flag] if cmd.as_str() == "update" && flag.as_str() == crate::update::FINISH_FLAG => {
            return Ok(Command::UpdateFinish)
        }
        [cmd, flag] if cmd.as_str() == "update" && flag.as_str() == crate::update::EDGE_FLAG => {
            return Ok(Command::UpdateEdge)
        }
        [cmd] if cmd.as_str() == "unpair" => bail!("usage: karga unpair <phone-name>"),
        [cmd, name] if cmd.as_str() == "unpair" => {
            return Ok(Command::Unpair { name: name.clone() })
        }
        _ => {}
    }
    if args.first().map(String::as_str) != Some("setup") {
        bail!("unsupported command; run karga --help");
    }
    let (mut preview, mut color, mut ascii, mut scenario) = (false, true, false, Scenario::Ready);
    let mut sandbox = None;
    let mut scenario_given = false;
    let mut dictation = false;
    let mut notifications = false;
    let mut iter = args.iter().skip(1);
    while let Some(arg) = iter.next() {
        match arg.as_str() {
            "--preview" if !preview => preview = true,
            "--sandbox" if sandbox.is_none() => {
                let path = iter
                    .next()
                    .map(PathBuf::from)
                    .ok_or_else(|| anyhow::anyhow!("sandbox needs an absolute directory"))?;
                if !path.is_absolute()
                    || path
                        .components()
                        .any(|c| matches!(c, std::path::Component::ParentDir))
                {
                    bail!("sandbox needs an absolute directory without parent traversal");
                }
                sandbox = Some(path);
            }
            "dictation" if !dictation && !notifications => dictation = true,
            "notifications" if !notifications && !dictation => notifications = true,
            "--no-color" => color = false,
            "--ascii" => ascii = true,
            "--scenario" => {
                scenario_given = true;
                scenario = iter
                    .next()
                    .and_then(|s| Scenario::parse(s))
                    .ok_or_else(|| {
                        anyhow::anyhow!("unknown or missing preview scenario; run karga --help")
                    })?;
            }
            _ => bail!("unsupported setup argument; run karga --help"),
        }
    }
    if (dictation || notifications) && (preview || sandbox.is_some()) {
        bail!("karga setup dictation and karga setup notifications change your real settings; they take no --preview or --sandbox");
    }
    if preview && sandbox.is_some() {
        bail!("choose either setup --preview (read-only) or setup --sandbox DIRECTORY");
    }
    if !preview && sandbox.is_none() {
        if scenario_given {
            bail!("scenarios are only available with --preview or --sandbox");
        }
        return Ok(Command::Live { color, ascii, dictation, notifications });
    }
    Ok(Command::Preview {
        sandbox,
        scenario,
        color,
        ascii,
    })
}
fn require_terminal() -> Result<()> {
    if !io::stdin().is_terminal()
        || !io::stdout().is_terminal()
        || std::env::var("TERM").as_deref() == Ok("dumb")
    {
        bail!("interactive setup needs a terminal; no changes made (run karga --help for usage)");
    }
    Ok(())
}
pub fn run(args: Vec<String>) -> Result<()> {
    crate::identity::check()?;
    match parse(&args)? {
        Command::Help => print!("{HELP}"),
        Command::Version => println!("karga {}", crate::version::describe()),
        Command::Devices => {
            let config = crate::config::config_path();
            if !config.is_file() {
                bail!("No Karga server settings yet. Run karga setup first.");
            }
            crate::cli::print_devices(&config)?;
        }
        Command::Restart => crate::install::restart()?,
        Command::Doctor => crate::doctor::run()?,
        Command::Run => crate::install::run_identity()?,
        Command::Update => crate::update::update(crate::update::Channel::Release)?,
        Command::UpdateEdge => crate::update::update(crate::update::Channel::Edge)?,
        Command::UpdateFinish => crate::update::finish()?,
        Command::Unpair { name } => {
            require_terminal()?;
            let config = crate::config::config_path();
            if !config.is_file() {
                bail!("No Karga server settings yet. Run karga setup first.");
            }
            crate::cli::unpair_with_confirmation(&config, &name, |prompt| {
                print!("{prompt}");
                std::io::Write::flush(&mut io::stdout())?;
                let mut line = String::new();
                io::stdin().read_line(&mut line)?;
                Ok(line)
            })?;
        }
        Command::Pair => {
            require_terminal()?;
            let config = crate::config::config_path();
            if !config.is_file() {
                bail!("No Karga server settings yet. Run karga setup first.");
            }
            crate::install::pair_phone(&config)?;
        }
        Command::Live { color, ascii, dictation, notifications } => {
            require_terminal()?;
            let color = color && std::env::var_os("NO_COLOR").is_none();
            let (backend, events) = Backend::from_environment()?;
            let (mut session, mut setup) = Session::open_live(&Paths::from_environment()?)?;
            // With saved settings, go straight to the dictation change. A first run is the whole setup,
            // which asks about dictation anyway, and a saved draft still offers to resume.
            if dictation && setup.step == crate::setup::Step::Existing {
                session.apply(crate::setup::Effect::EditExisting { dictation: true }, &mut setup)?;
            }
            if notifications && setup.step == crate::setup::Step::Existing {
                session.apply(crate::setup::Effect::ManageNotifications, &mut setup)?;
            }
            let exit = crate::tui::run_persistent(
                setup,
                &mut session,
                Some(backend),
                Some(events),
                color,
                ascii,
            )?;
            match exit {
                Exit::Closed => println!("Setup closed. Saved settings unchanged."),
                Exit::DraftSaved => println!("Draft saved without API keys. Run karga setup to resume."),
                Exit::SettingsSaved { pair } => {
                    // The wizard saved its settings. The daily setup now installs and starts; a second
                    // identity installs nothing, and after_setup says how it is started (K67).
                    // The wizard's store is released first: the install reads what it committed.
                    if !crate::identity::is_second() {
                        println!("Settings saved. Installing the Karga server now.");
                    }
                    // A key that came from a file goes only now: the install saved a checked copy.
                    let original = session.original_key_file.take();
                    drop(session);
                    crate::install::after_setup(pair)?;
                    crate::install::remove_original_key(original.as_deref());
                }
                Exit::PairPhone => crate::install::pair_phone(&crate::config::config_path())?,
                Exit::Uninstall => {
                    // The wizard's store is released before any Karga file is removed.
                    drop(session);
                    crate::install::uninstall()?;
                    // For a second identity only its own folder went (K67); Karga itself was never on this computer.
                    if crate::identity::is_second() {
                        println!(
                            "This identity is removed; only its empty folders are left. Run karga setup with {} set to set it up again.",
                            crate::identity::HOME_VAR
                        );
                    } else {
                        println!(
                            "Karga is removed from this computer. Run karga setup to set it up again."
                        );
                    }
                }
            }
        }
        Command::Preview {
            sandbox,
            scenario,
            color,
            ascii,
        } => {
            require_terminal()?;
            let color = color && std::env::var_os("NO_COLOR").is_none();
            if let Some(directory) = sandbox {
                let (mut session, setup) = Session::open(&Paths::sandbox(&directory)?, scenario)?;
                let exit =
                    crate::tui::run_persistent(setup, &mut session, None, None, color, ascii)?;
                println!(
                    "{}",
                    match exit {
                        Exit::Closed => "Sandbox closed. Saved settings unchanged.",
                        Exit::DraftSaved =>
                            "Draft saved without API keys. Run the same sandbox command to resume.",
                        Exit::SettingsSaved { .. } =>
                            "Sandbox settings saved (unverified). No profiles or services changed.",
                        Exit::PairPhone | Exit::Uninstall =>
                            "Pairing and uninstall need live setup. Nothing was changed.",
                    }
                );
            } else {
                crate::tui::run(Setup::preview(scenario), color, ascii)?;
                println!("Preview closed. No settings saved or services changed.");
            }
        }
    }
    Ok(())
}
#[cfg(test)]
mod tests {
    use super::*;
    fn args(s: &[&str]) -> Vec<String> {
        s.iter().map(|s| s.to_string()).collect()
    }
    #[test]
    fn help_and_version() {
        assert_eq!(parse(&[]).unwrap(), Command::Help);
        assert_eq!(parse(&args(&["--version"])).unwrap(), Command::Version);
    }
    #[test]
    fn devices_and_unpair_take_their_arguments() {
        assert_eq!(parse(&args(&["devices"])).unwrap(), Command::Devices);
        assert_eq!(
            parse(&args(&["unpair", "tablet"])).unwrap(),
            Command::Unpair {
                name: "tablet".into()
            }
        );
        assert!(parse(&args(&["unpair"])).is_err());
        assert!(parse(&args(&["unpair", "a", "b"])).is_err());
    }
    #[test]
    fn restart_takes_no_arguments() {
        assert_eq!(parse(&args(&["restart"])).unwrap(), Command::Restart);
        assert!(parse(&args(&["restart", "hermes-gateway"])).is_err());
        assert_eq!(parse(&args(&["doctor"])).unwrap(), Command::Doctor);
        assert!(HELP.contains("karga doctor"));
        assert!(HELP.contains("karga restart"));
    }
    #[test]
    fn run_takes_no_arguments() {
        assert_eq!(parse(&args(&["run"])).unwrap(), Command::Run);
        assert!(parse(&args(&["run", "now"])).is_err());
        assert!(HELP.contains("karga run"));
    }
    #[test]
    fn update_takes_only_its_two_flags() {
        assert_eq!(parse(&args(&["update"])).unwrap(), Command::Update);
        assert_eq!(parse(&args(&["update", "--edge"])).unwrap(), Command::UpdateEdge);
        assert_eq!(parse(&args(&["update", "--finish"])).unwrap(), Command::UpdateFinish);
        assert!(parse(&args(&["update", "now"])).is_err());
        assert!(parse(&args(&["update", "--edge", "--finish"])).is_err());
        assert!(HELP.contains("karga update --edge"));
        assert!(HELP.contains("karga update"));
        assert!(!HELP.contains("--finish"), "the second half is internal");
    }
    #[test]
    fn pair_is_its_own_command_without_extra_arguments() {
        assert_eq!(parse(&args(&["pair"])).unwrap(), Command::Pair);
        assert!(parse(&args(&["pair", "phone"])).is_err());
    }
    #[test]
    fn plain_setup_is_live_and_scenarios_need_a_fixture_mode() {
        assert_eq!(
            parse(&args(&["setup"])).unwrap(),
            Command::Live {
                color: true,
                ascii: false,
                dictation: false,
                notifications: false
            }
        );
        assert!(parse(&args(&["setup", "--scenario", "ready"])).is_err());
    }
    #[test]
    fn setup_dictation_opens_live_setup_at_dictation() {
        assert_eq!(
            parse(&args(&["setup", "dictation", "--ascii"])).unwrap(),
            Command::Live { color: true, ascii: true, dictation: true, notifications: false }
        );
        assert!(parse(&args(&["setup", "dictation", "dictation"])).is_err());
        assert!(parse(&args(&["setup", "dictation", "--preview"])).is_err());
        assert_eq!(
            parse(&args(&["setup", "notifications"])).unwrap(),
            Command::Live { color: true, ascii: false, dictation: false, notifications: true }
        );
        assert!(parse(&args(&["setup", "dictation", "notifications"])).is_err());
    }
    #[test]
    fn preview_options() {
        assert_eq!(
            parse(&args(&[
                "setup",
                "--preview",
                "--scenario",
                "hermes-auth",
                "--no-color",
                "--ascii"
            ]))
            .unwrap(),
            Command::Preview {
                sandbox: None,
                scenario: Scenario::HermesAuth,
                color: false,
                ascii: true
            }
        );
    }
    #[test]
    fn invalid_args_fail_without_echoing_values() {
        for a in [
            &["serve"][..],
            &["setup", "--preview", "--scenario"],
            &["setup", "--preview", "secret-key"],
        ] {
            let e = parse(&args(a)).unwrap_err().to_string();
            assert!(!e.contains("secret-key"));
        }
    }
}
