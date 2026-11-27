//! Where Karga keeps its own files (K67). Normally the user's home:
//! `~/.config/karga`, `~/.local/share/karga`. With `KARGA_HOME` set, that
//! folder instead. That is a second identity: a server run from a development
//! checkout on a machine that also runs the daily setup, which it must never
//! touch. Only Karga's own files follow it. Hermes is not Karga's and stays
//! where it is.
use anyhow::{bail, Context, Result};
use std::ffi::OsStr;
use std::path::{Component, PathBuf};

/// The environment variable that selects a second identity: an absolute folder.
pub const HOME_VAR: &str = "KARGA_HOME";

/// The Hermes profile the wizard may create: the daily setup's `karga`, or a
/// second identity's own (K19). Whichever profile the wizard saves, chats
/// started on a paired phone go there and nowhere else (K68).
pub fn dedicated_profile() -> &'static str {
    if is_second() {
        "karga-dev"
    } else {
        "karga"
    }
}

/// What is wrong with a `KARGA_HOME` value that is refused.
const UNUSABLE: &str = "must be an absolute folder without '..' (got";

/// Pure resolution, so it is testable without touching the process environment.
pub fn resolve(
    second: Option<&OsStr>,
    home: Option<&OsStr>,
) -> Result<PathBuf> {
    match second.filter(|v| !v.is_empty()) {
        Some(given) => {
            let folder = PathBuf::from(given);
            let climbs = folder.components().any(|c| c == Component::ParentDir);
            if !folder.is_absolute() || climbs {
                bail!("{HOME_VAR} {UNUSABLE} {})", folder.display());
            }
            Ok(folder)
        }
        None => Ok(PathBuf::from(
            home.filter(|v| !v.is_empty()).context("HOME is not set")?,
        )),
    }
}

/// Whether this run is a second identity.
pub fn is_second() -> bool {
    std::env::var_os(HOME_VAR).is_some_and(|v| !v.is_empty())
}

/// A second identity's ports sit this far above the daily setup's, so the two
/// never meet on one machine.
pub const SECOND_OFFSET: u16 = 10;

/// The port a Karga service listens on for this run: the daily setup's, or a
/// second identity's own.
pub fn port(base: u16) -> u16 {
    port_for(is_second(), base)
}

/// Pure, for tests: a second identity's port is the daily one plus the offset.
pub fn port_for(second: bool, base: u16) -> u16 {
    if second {
        base + SECOND_OFFSET
    } else {
        base
    }
}

/// The folder Karga's own files live under.
pub fn home() -> Result<PathBuf> {
    let second = std::env::var_os(HOME_VAR);
    resolve(second.as_deref(), std::env::var_os("HOME").as_deref())
}

/// Refuses an unusable `KARGA_HOME` before any command runs. Both entry points
/// go through here, so a typo is reported and never ignored: a second identity
/// never falls back to the home folder.
pub fn check() -> Result<()> {
    home().map(|_| ())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn without_the_variable_everything_lives_under_the_home_folder() {
        let home = Some(OsStr::new("/home/x"));
        assert_eq!(resolve(None, home).unwrap(), PathBuf::from("/home/x"));
        assert!(resolve(None, Some(OsStr::new(""))).is_err());
        assert!(resolve(None, None).is_err());
    }

    #[test]
    fn an_empty_value_counts_as_not_set() {
        let empty = Some(OsStr::new(""));
        let home = Some(OsStr::new("/home/x"));
        assert_eq!(resolve(empty, home).unwrap(), PathBuf::from("/home/x"));
    }

    #[test]
    fn a_second_identity_gets_ports_of_its_own() {
        assert_eq!(port_for(false, 8904), 8904);
        assert_eq!(port_for(true, 8904), 8914);
        assert_eq!(port_for(true, 9119), 9119 + SECOND_OFFSET);
    }

    #[test]
    fn the_variable_names_an_absolute_folder_without_parent_steps() {
        let given = Some(OsStr::new("/scratch/karga-dev"));
        let home = Some(OsStr::new("/home/x"));
        assert_eq!(
            resolve(given, home).unwrap(),
            PathBuf::from("/scratch/karga-dev")
        );
        for bad in [
            "karga-dev",
            "./karga-dev",
            "/scratch/../karga-dev",
            "~/karga-dev",
        ] {
            assert!(resolve(Some(OsStr::new(bad)), home).is_err(), "{bad}");
        }
    }
}
