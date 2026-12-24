//! Same-user native Hermes gateway integration. Attach only: no lifecycle verbs.
mod control;
mod native;
pub mod profile;

pub use control::{
    default_home, loose_folders, repair_loose_folders, Gateway, LooseFolder, Profile,
};
pub use native::ProfileConnection;
use std::fmt;

/// The oldest Hermes whose gateway this Karga can talk to (BL-41). `karga doctor` names it in its version line, the
/// README says it, and `tools/hermes_contract.py check` holds all three to the lowest contract pinned under
/// `testdata/contracts/hermes-declared/`. Raise it here when an older wire is dropped from `wire.rs`.
pub const LOWEST_SUPPORTED: &str = "0.23.4";

pub type Result<T> = std::result::Result<T, Error>;
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Error {
    Unavailable,
    UnsafeControl,
    Protocol,
    Identity,
    NotReady,
    ProfileUnavailable,
    /// Hermes itself refused. [Refusal] says at which step and with what status or class, and nothing more.
    Refused(Refusal),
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
            Self::Refused(_) => "Hermes refused profile-bound authentication. Check again.",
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

/// Why Hermes refused, as far as Karga can say without repeating anything Hermes sent: the step, and
/// a status or an exception class. Never Hermes' message, a ticket or a path.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Refusal {
    /// Hermes' control socket answered `ok: false` to this request.
    Control { request: ControlRequest, class: String },
    /// The control socket's ticket did not have the shape Karga accepts.
    Ticket,
    /// The profile-bound HTTP request to this route was answered with this status.
    Http { route: HttpRoute, status: u16 },
    /// The WebSocket handshake was answered with this status (0 when Hermes sent none).
    Handshake { status: u16 },
    /// The WebSocket opened without Hermes confirming the ticket subprotocol.
    Subprotocol,
}

/// The two requests Karga makes on Hermes' control socket.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ControlRequest {
    /// Gateway discovery.
    Identify,
    /// The one-use ticket a profile-bound request carries.
    SessionTicket,
}
impl ControlRequest {
    /// Hermes' own name for the request.
    pub const fn verb(self) -> &'static str {
        match self {
            Self::Identify => "identify",
            Self::SessionTicket => "session-ticket",
        }
    }
}

/// The read-only routes Karga calls with a ticket.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HttpRoute {
    Profiles,
    Config,
    Sessions,
}
impl HttpRoute {
    /// What the route reads, as the checks screen names it.
    const fn subject(self) -> &'static str {
        match self {
            Self::Profiles => "Profile list",
            Self::Config => "Config",
            Self::Sessions => "Session list",
        }
    }
}

/// What Hermes' control socket says when it does not know a request: an older Hermes.
pub const UNKNOWN_VERB: &str = "unknown_verb";

impl Refusal {
    /// What happened, in one line: the step, and the status or class. `api` is where Hermes' API
    /// listens (`127.0.0.1:8823`) for the lines that name it.
    pub fn what(&self, api: Option<&str>) -> String {
        match self {
            Self::Control { request: ControlRequest::Identify, class } => {
                format!("Gateway discovery: the control socket refused identify ({class}).")
            }
            Self::Control { request: ControlRequest::SessionTicket, class } => {
                format!("Ticket: the control socket refused session-ticket ({class}).")
            }
            Self::Ticket => "Ticket: Hermes' answer has a shape Karga does not know.".into(),
            Self::Http { route, status } => format!(
                "{}: Hermes' API at {} answered HTTP {status} to the gateway's ticket.",
                route.subject(),
                api.unwrap_or("an unknown address")
            ),
            Self::Handshake { status: 0 } => {
                "Chat connection: Hermes did not complete the handshake.".into()
            }
            Self::Handshake { status } => {
                format!("Chat connection: the handshake was answered with HTTP {status}.")
            }
            Self::Subprotocol => {
                "Chat connection: Hermes did not confirm the ticket subprotocol.".into()
            }
        }
    }

    /// What to do about it, in one line.
    pub fn advice(&self) -> &'static str {
        match self {
            Self::Control { class, .. } if class == UNKNOWN_VERB => "Update Hermes, then check again.",
            Self::Control { request: ControlRequest::Identify, .. } => {
                "See Hermes' gateway log, then check again."
            }
            Self::Control { .. } => "Check that Hermes is up to date, then check again.",
            Self::Ticket => "Update Hermes, then check again.",
            Self::Http { status: 401, .. } => {
                "Another Hermes process may be listening there. Restart Hermes yourself, then check again."
            }
            Self::Http { status: 403, .. } => {
                "Hermes' API and its gateway may not serve the same profile. Restart Hermes yourself, then check again."
            }
            Self::Http { status: 404 | 405, .. } => {
                "This Hermes may be too old for Karga. Update Hermes, then check again."
            }
            Self::Http { status: 500..=599, .. } => "Wait for Hermes, then check again.",
            Self::Http { .. } | Self::Handshake { .. } | Self::Subprotocol => {
                "Check Hermes, then check again."
            }
        }
    }
}

/// Hermes' own word for a refusal, and nothing else from its `error` text: the exception class it
/// names (`PermissionError: …`), or one of its fixed tokens. Anything else is `unclassified`.
pub(crate) fn refusal_class(error: &str) -> String {
    let class = error.split(':').next().unwrap_or("").trim();
    let is_class = !class.is_empty()
        && class.len() <= 48
        && class.starts_with(|c: char| c.is_ascii_uppercase())
        && class
            .bytes()
            .all(|b| b == b'_' || b.is_ascii_alphanumeric());
    if is_class {
        return class.to_owned();
    }
    match error.trim() {
        "response serialization failed" => "serialization_failed",
        "response_too_large" => "response_too_large",
        other if other.starts_with("unknown verb") => UNKNOWN_VERB,
        _ => "unclassified",
    }
    .to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_refusal_keeps_hermes_class_and_nothing_of_its_message() {
        assert_eq!(refusal_class("PermissionError: stale runtime instance"), "PermissionError");
        assert_eq!(
            refusal_class("ModuleNotFoundError: No module named '/home/someone/private'"),
            "ModuleNotFoundError"
        );
        assert_eq!(refusal_class("RuntimeStoreError: x"), "RuntimeStoreError");
        assert_eq!(refusal_class("response_too_large"), "response_too_large");
        assert_eq!(refusal_class("response serialization failed"), "serialization_failed");
        assert_eq!(refusal_class("unknown verb: 'identify'"), UNKNOWN_VERB);
        // A ticket, a path, or anything lowercase or free-form names no class.
        for not_a_class in [
            "",
            "0123456789abcdef0123456789abcdef",
            "/home/someone/.hermes/gateway.sock",
            "ticket secret",
            "9Error",
            "Error with spaces",
        ] {
            assert_eq!(refusal_class(not_a_class), "unclassified", "{not_a_class:?}");
        }
    }

    #[test]
    fn the_display_of_a_refusal_names_the_step_and_the_status_and_nothing_else() {
        let api = Some("127.0.0.1:8823");
        assert_eq!(
            Refusal::Control { request: ControlRequest::Identify, class: "PermissionError".into() }
                .what(api.as_deref()),
            "Gateway discovery: the control socket refused identify (PermissionError)."
        );
        assert_eq!(
            Refusal::Control { request: ControlRequest::SessionTicket, class: UNKNOWN_VERB.into() }
                .what(api.as_deref()),
            "Ticket: the control socket refused session-ticket (unknown_verb)."
        );
        assert_eq!(
            Refusal::Ticket.what(api.as_deref()),
            "Ticket: Hermes' answer has a shape Karga does not know."
        );
        assert_eq!(
            Refusal::Http { route: HttpRoute::Profiles, status: 401 }.what(api.as_deref()),
            "Profile list: Hermes' API at 127.0.0.1:8823 answered HTTP 401 to the gateway's ticket."
        );
        assert_eq!(
            Refusal::Http { route: HttpRoute::Sessions, status: 503 }.what(None),
            "Session list: Hermes' API at an unknown address answered HTTP 503 to the gateway's ticket."
        );
        assert_eq!(
            Refusal::Handshake { status: 403 }.what(None),
            "Chat connection: the handshake was answered with HTTP 403."
        );
        assert_eq!(
            Refusal::Handshake { status: 0 }.what(None),
            "Chat connection: Hermes did not complete the handshake."
        );
        assert_eq!(
            Refusal::Subprotocol.what(None),
            "Chat connection: Hermes did not confirm the ticket subprotocol."
        );
        // The generic sentence stays what the rest of Karga shows and logs.
        assert_eq!(
            Error::Refused(Refusal::Ticket).to_string(),
            "Hermes refused profile-bound authentication. Check again."
        );
    }

    #[test]
    fn each_refusal_has_one_next_step() {
        let identify = |class: &str| Refusal::Control {
            request: ControlRequest::Identify,
            class: class.into(),
        };
        assert_eq!(
            identify("PermissionError").advice(),
            "See Hermes' gateway log, then check again."
        );
        assert_eq!(identify(UNKNOWN_VERB).advice(), "Update Hermes, then check again.");
        assert_eq!(
            Refusal::Control { request: ControlRequest::SessionTicket, class: UNKNOWN_VERB.into() }
                .advice(),
            "Update Hermes, then check again."
        );
        assert_eq!(
            Refusal::Control {
                request: ControlRequest::SessionTicket,
                class: "PermissionError".into()
            }
            .advice(),
            "Check that Hermes is up to date, then check again."
        );
        assert_eq!(Refusal::Ticket.advice(), "Update Hermes, then check again.");
        let http = |status| Refusal::Http { route: HttpRoute::Profiles, status };
        assert_eq!(
            http(401).advice(),
            "Another Hermes process may be listening there. Restart Hermes yourself, then check again."
        );
        assert_eq!(
            http(403).advice(),
            "Hermes' API and its gateway may not serve the same profile. Restart Hermes yourself, then check again."
        );
        assert_eq!(
            http(404).advice(),
            "This Hermes may be too old for Karga. Update Hermes, then check again."
        );
        assert_eq!(http(405).advice(), http(404).advice());
        assert_eq!(http(503).advice(), "Wait for Hermes, then check again.");
        assert_eq!(http(418).advice(), "Check Hermes, then check again.");
        assert_eq!(Refusal::Handshake { status: 403 }.advice(), "Check Hermes, then check again.");
        assert_eq!(Refusal::Subprotocol.advice(), "Check Hermes, then check again.");
    }
}
