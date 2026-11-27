//! Reads this server's Tailscale state for `karga setup`. Read-only: it runs `tailscale status --json` and reports
//! what it finds. The status lists every device on the tailnet, so only a few fields are read; none are printed
//! or logged.

use serde_json::Value;
use std::{ffi::OsStr, io, process::Stdio, time::Duration};

const TIMEOUT: Duration = Duration::from_secs(5);

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Tailnet {
    /// Not read yet.
    Unchecked,
    /// This server is on the tailnet. `tailnet` is its DNS name, when the tailnet has one.
    Connected {
        host: String,
        tailnet: Option<String>,
    },
    /// The `tailscale` command is not installed or not on PATH.
    NotInstalled,
    /// Tailscale is installed but this computer is not signed in.
    SignedOut,
    /// Signed in, but an administrator still has to approve this computer.
    NeedsApproval,
    /// Tailscale is not connected here: the service is not answering, or it is stopped or starting.
    Stopped,
    /// The status could not be read or did not have the expected shape.
    Unreadable,
}

/// Reads the live status of this server. Blocks for at most a few seconds; call it from a worker thread.
pub fn check() -> Tailnet {
    check_program(OsStr::new("tailscale"))
}

fn check_program(program: &OsStr) -> Tailnet {
    let Ok(runtime) = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
    else {
        return Tailnet::Unreadable;
    };
    runtime.block_on(async {
        let mut command = tokio::process::Command::new(program);
        command
            .args(["status", "--json"])
            .stdin(Stdio::null())
            .stderr(Stdio::null())
            .kill_on_drop(true);
        match tokio::time::timeout(TIMEOUT, command.output()).await {
            Ok(Ok(out)) if out.status.success() => parse(&out.stdout),
            // A failing status command means the Tailscale service is not answering.
            Ok(Ok(_)) => Tailnet::Stopped,
            Ok(Err(e)) if e.kind() == io::ErrorKind::NotFound => Tailnet::NotInstalled,
            _ => Tailnet::Unreadable,
        }
    })
}

/// Maps the JSON from `tailscale status --json` to a state. Anything unexpected is `Unreadable`.
pub fn parse(bytes: &[u8]) -> Tailnet {
    let Ok(value) = serde_json::from_slice::<Value>(bytes) else {
        return Tailnet::Unreadable;
    };
    match value.get("BackendState").and_then(Value::as_str) {
        Some("Running") => connected(&value),
        Some("NeedsLogin") => Tailnet::SignedOut,
        Some("NeedsMachineAuth") => Tailnet::NeedsApproval,
        Some("Stopped" | "Starting" | "NoState") => Tailnet::Stopped,
        _ => Tailnet::Unreadable,
    }
}

fn connected(value: &Value) -> Tailnet {
    let host = value
        .pointer("/Self/HostName")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty());
    let tailnet = value
        .get("MagicDNSSuffix")
        .or_else(|| value.pointer("/CurrentTailnet/MagicDNSSuffix"))
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    match host {
        Some(host) => Tailnet::Connected {
            host: host.to_string(),
            tailnet,
        },
        None => Tailnet::Unreadable,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const RUNNING: &str = r#"{"BackendState":"Running","MagicDNSSuffix":"example.ts.net",
        "Self":{"HostName":"studio","Online":true,"PublicKey":"must-not-be-read"},
        "Peer":{"x":{"HostName":"phone"}}}"#;

    #[test]
    fn running_reads_the_host_and_tailnet_name_only() {
        assert_eq!(
            parse(RUNNING.as_bytes()),
            Tailnet::Connected {
                host: "studio".into(),
                tailnet: Some("example.ts.net".into()),
            }
        );
    }

    #[test]
    fn running_without_a_dns_name_still_connected() {
        let json = br#"{"BackendState":"Running","Self":{"HostName":"studio"}}"#;
        assert_eq!(
            parse(json),
            Tailnet::Connected {
                host: "studio".into(),
                tailnet: None,
            }
        );
    }

    #[test]
    fn tailnet_name_falls_back_to_the_current_tailnet() {
        let json = br#"{"BackendState":"Running","CurrentTailnet":{"MagicDNSSuffix":"alt.ts.net"},"Self":{"HostName":"studio"}}"#;
        assert_eq!(
            parse(json),
            Tailnet::Connected {
                host: "studio".into(),
                tailnet: Some("alt.ts.net".into()),
            }
        );
    }

    #[test]
    fn other_backend_states_map_to_their_fixes() {
        assert_eq!(
            parse(br#"{"BackendState":"NeedsLogin"}"#),
            Tailnet::SignedOut
        );
        assert_eq!(
            parse(br#"{"BackendState":"NeedsMachineAuth"}"#),
            Tailnet::NeedsApproval
        );
        for state in ["Stopped", "Starting", "NoState"] {
            let json = format!(r#"{{"BackendState":"{state}"}}"#);
            assert_eq!(parse(json.as_bytes()), Tailnet::Stopped, "{state}");
        }
    }

    #[test]
    fn unexpected_output_is_unreadable_not_connected() {
        assert_eq!(parse(b"not json"), Tailnet::Unreadable);
        assert_eq!(parse(br#"{"BackendState":"Running"}"#), Tailnet::Unreadable);
        assert_eq!(
            parse(br#"{"BackendState":"Running","Self":{"HostName":""}}"#),
            Tailnet::Unreadable
        );
        assert_eq!(parse(br#"{"BackendState":"Future"}"#), Tailnet::Unreadable);
        assert_eq!(parse(b""), Tailnet::Unreadable);
    }

    #[test]
    fn a_missing_program_is_not_installed() {
        assert_eq!(
            check_program(OsStr::new("/nonexistent/karga-no-such-tailscale")),
            Tailnet::NotInstalled
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn a_failing_status_command_means_the_service_is_not_answering() {
        assert_eq!(check_program(OsStr::new("false")), Tailnet::Stopped);
        // `true` prints nothing, which is not a status.
        assert_eq!(check_program(OsStr::new("true")), Tailnet::Unreadable);
    }
}
