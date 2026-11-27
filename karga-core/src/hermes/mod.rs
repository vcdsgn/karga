//! Same-user native Hermes gateway integration. Attach only: no lifecycle verbs.
mod control;
mod native;
pub mod profile;

pub use control::{
    default_home, loose_folders, repair_loose_folders, Gateway, LooseFolder, Profile,
};
pub use native::ProfileConnection;
use std::fmt;

pub type Result<T> = std::result::Result<T, Error>;
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Error {
    Unavailable,
    UnsafeControl,
    Protocol,
    Identity,
    NotReady,
    ProfileUnavailable,
    Authentication,
    Timeout,
    TooLarge,
    Transport,
    ProfileExists,
    CreationFailed,
    CreationUncertain,
    PersonaFailed,
}
impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(match self {
            Self::Unavailable => "Hermes is unavailable. Start Hermes yourself, then check again.",
            Self::UnsafeControl => "Hermes control files are unsafe. Check their ownership and permissions.",
            Self::Protocol => "This Hermes native protocol is unsupported. Check your Hermes version.",
            Self::Identity => "Hermes runtime identity changed or could not be verified. Check again.",
            Self::NotReady => "Hermes is not ready. Wait for it, then check again.",
            Self::ProfileUnavailable => "This profile is not served by the verified Hermes gateway.",
            Self::Authentication => "Hermes refused profile-bound authentication. Check again.",
            Self::Timeout => "Hermes did not answer before the deadline. Check again.",
            Self::TooLarge => "Hermes returned an oversized response.",
            Self::Transport => "The Hermes connection failed. Check again.",
            Self::ProfileExists => "The karga profile already exists. Reuse it as-is from the profile list, or go back.",
            Self::CreationFailed => "Hermes could not create the profile. Check the profile list before retrying.",
            Self::CreationUncertain => "Profile creation was interrupted. The profile may exist; check the list before retrying.",
            Self::PersonaFailed => "The profile was created, but its persona could not be saved. It was not deleted. Review it in Hermes before reuse.",
        })
    }
}
impl std::error::Error for Error {}
