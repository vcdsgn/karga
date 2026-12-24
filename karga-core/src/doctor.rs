//! `karga doctor`: what this Karga can see of its Hermes and of its own services, and whether a phone's chat
//! can work with them.
//!
//! Read-only. It asks the gateway on a socket of its own, with the calls of `wire.rs` — each names a chat
//! that does not exist, so nothing the gateway does with them can change anything — reads Hermes' own
//! description of itself over its control socket (an identify, nothing more), and asks systemd what is
//! running. Nothing is restarted or written, and nothing worth keeping private is printed: no token, no
//! key, no message, no path.
//!
//! The command says what it found and exits non-zero only when a phone's chat cannot work: when the
//! gateway answers, but not as this Karga was written against.
use crate::wire::{Conformance, Learned, Silent};
use anyhow::{bail, Result};
use std::fmt::Write as _;
use std::path::PathBuf;

/// What the doctor could say in the end.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Verdict {
    /// The gateway answered as this Karga was written against (or with one wording that differs): a phone's
    /// chat can work.
    ChatCanWork,
    /// The gateway answers, but not as this Karga expects: a phone's chat will not work until Karga is updated.
    ChatWillNotWork(String),
    /// The gateway did not answer, or there are no settings to go by.
    CannotSay(String),
}

/// The report as it is printed, line by line, and the verdict the command exits on.
#[derive(Debug, Default)]
pub struct Report {
    lines: Vec<String>,
    verdict: Option<Verdict>,
}

impl Report {
    fn line(&mut self, line: impl AsRef<str>) {
        self.lines.push(line.as_ref().to_owned());
    }

    fn verdict(&mut self, verdict: Verdict) {
        if self.verdict.is_none() {
            self.verdict = Some(verdict);
        }
    }

    fn said(&self) -> Verdict {
        self.verdict
            .clone()
            .unwrap_or(Verdict::CannotSay("nothing was checked".into()))
    }
}

/// `karga doctor`.
pub fn run() -> Result<()> {
    let report = gather()?;
    for line in &report.lines {
        println!("{line}");
    }
    match report.said() {
        Verdict::ChatWillNotWork(_) => {
            bail!("Exiting non-zero: a phone's chat will not work with this Hermes (the verdict above says why).")
        }
        _ => Ok(()),
    }
}

fn gather() -> Result<Report> {
    let mut report = Report::default();
    let identity = if crate::identity::is_second() {
        "second identity"
    } else {
        "the daily setup"
    };
    report.line(format!("karga {} ({identity})", crate::version::describe()));
    let cfg = match crate::config::load() {
        Ok(cfg) => cfg,
        Err(error) => {
            report.line(format!(
                "settings: none to go by ({error}). Run karga setup first."
            ));
            report.verdict(Verdict::CannotSay("no settings".into()));
            return Ok(report);
        }
    };
    report.line(format!(
        "profile: {}; paired phones: {}",
        cfg.profile,
        cfg.devices.len()
    ));
    // The gateway as a socket of this server's own sees it.
    let upstream = cfg.upstream_url();
    let learned = block_on(crate::wire::ask(&upstream));
    // Where to look when nothing answers depends on how this Karga runs.
    let hint = if crate::identity::is_second() {
        "is the dashboard that karga run started still open?"
    } else {
        "is Hermes running? see: karga restart"
    };
    hermes(&mut report, learned.as_ref(), hint);
    // What Hermes says of itself, beside that: the home is found the way `karga setup` finds it.
    let version = std::env::var_os("HOME")
        .map(PathBuf::from)
        .filter(|home| home.is_absolute())
        .and_then(|user| {
            let explicit = std::env::var_os("HERMES_HOME").map(PathBuf::from);
            crate::hermes::default_home(&user, explicit.as_deref()).ok()
        })
        .and_then(|home| block_on(crate::hermes::Gateway::discover(&home)).ok())
        .and_then(|gateway| gateway.version().map(str::to_owned));
    report.line(version_line(version.as_deref()));
    if crate::identity::is_second() {
        services(&mut report, &[]);
    } else {
        services(&mut report, &service_states());
    }
    let verdict = report.said();
    let verdict_line = match &verdict {
        Verdict::ChatCanWork => "a phone's chat can work with this Hermes.".to_owned(),
        Verdict::ChatWillNotWork(detail) => format!(
            "A PHONE'S CHAT WILL NOT WORK with this Hermes: {detail}. Update Karga (karga update), or fix Hermes."
        ),
        Verdict::CannotSay(why) => format!("cannot say whether a phone's chat works: {why}."),
    };
    report.line(format!("verdict: {verdict_line}"));
    Ok(report)
}

/// The line about Hermes' own version (BL-41): what the gateway reports, and whether this Karga supports it, said
/// from the one constant. The verdict and the exit code do not depend on it: an older Hermes is named here, and the
/// conformance lines below say whether a chat works with it.
fn version_line(version: Option<&str>) -> String {
    let lowest = crate::hermes::LOWEST_SUPPORTED;
    match version {
        Some(version) if version_numbers(version) >= version_numbers(lowest) => format!(
            "Hermes' own version, as its gateway reports it: {version} (this Karga supports {lowest} and later)"
        ),
        Some(version) => format!(
            "Hermes' own version, as its gateway reports it: {version}, OLDER than this Karga supports ({lowest} and later): update Hermes"
        ),
        None => format!(
            "Hermes' own version: not reported (its control socket did not answer an identify); this Karga supports {lowest} and later"
        ),
    }
}

/// A version by its numbers: `0.23.4+hermes` counts as `0.23.4`, and `1.0.10` is later than `1.0.8`.
fn version_numbers(version: &str) -> Vec<u64> {
    version
        .split(|c: char| !c.is_ascii_digit())
        .filter(|piece| !piece.is_empty())
        .map(|piece| piece.parse().unwrap_or(0))
        .collect()
}

/// The lines about the gateway, and the verdict they add up to. `hint` says where to look when nothing answers.
fn hermes(report: &mut Report, learned: Result<&Learned, &Silent>, hint: &str) {
    let learned = match learned {
        Ok(learned) => learned,
        Err(silent) => {
            let what = match silent {
                Silent::Unreachable(kind) => {
                    format!("nothing listens on the dashboard's socket ({kind})")
                }
                Silent::NotAGateway => {
                    "something answers on the dashboard's socket, but not a gateway's hello"
                        .to_owned()
                }
                Silent::NoHello => "the dashboard's socket opens and says nothing".to_owned(),
            };
            report.line(format!("Hermes gateway: {what}; {hint}"));
            report.verdict(Verdict::CannotSay("the gateway did not answer".into()));
            return;
        }
    };
    let wire = match learned.dialect {
        crate::wire::Dialect::Legacy => "legacy (up to 0.23.4: the gateway takes Karga's frames as they are)",
        crate::wire::Dialect::Canonical => {
            "canonical (1.0.0 and later: a session authority owns each chat, and this server translates)"
        }
    };
    report.line(format!("Hermes gateway: answers; wire {wire}"));
    match &learned.conformance {
        Conformance::Ok => report.line(
            "conformance: ok — the gateway answers the calls Karga leans on as this Karga was written against",
        ),
        Conformance::Drifted(detail) => report.line(format!(
            "conformance: drifted — {detail}; chat should work, and the translation should be looked at"
        )),
        Conformance::Broken(detail) => report.line(format!(
            "conformance: BROKEN — {detail}"
        )),
    }
    let model = learned.model.as_ref();
    let named = model.and_then(|model| crate::wire::model_name(model));
    report.line(match named {
        Some(name) => format!("profile model: {name}"),
        None => "profile model: none set (a chat has nothing to answer with)".to_owned(),
    });
    report.verdict(match &learned.conformance {
        Conformance::Ok | Conformance::Drifted(_) => Verdict::ChatCanWork,
        Conformance::Broken(detail) => Verdict::ChatWillNotWork(detail.clone()),
    });
}

/// The services of the daily setup as systemd sees them: `(unit, state)`; none for a second identity.
fn services(report: &mut Report, states: &[(String, String)]) {
    if crate::identity::is_second() {
        report.line(
            "services: none to ask about (a second identity runs in the foreground: karga run)",
        );
        return;
    }
    match states.split_last() {
        Some((last, first)) if !first.is_empty() => {
            let mut line = String::from("services: ");
            for (unit, state) in first {
                let _ = write!(line, "{unit} {state}, ");
            }
            let _ = write!(line, "{} {}", last.0, last.1);
            report.line(line);
        }
        Some((only, _)) => report.line(format!("services: {} {}", only.0, only.1)),
        None => report.line("services: none installed (systemd was not asked)"),
    }
}

/// `systemctl --user is-active` for each of Karga's units: read-only, and `inactive` or `unknown` are answers
/// like any other (the command exits non-zero for them).
fn service_states() -> Vec<(String, String)> {
    let units = [
        crate::install::SERVER_UNIT,
        crate::install::DASHBOARD_UNIT,
        crate::install::WHISPER_UNIT,
    ];
    let output = std::process::Command::new("systemctl")
        .arg("--user")
        .arg("is-active")
        .args(units)
        .output();
    let Ok(output) = output else {
        return Vec::new();
    };
    let text = String::from_utf8_lossy(&output.stdout);
    units
        .iter()
        .zip(text.lines().map(str::trim))
        .filter(|(_, state)| !state.is_empty())
        .map(|(unit, state)| {
            (
                unit.trim_end_matches(".service").to_owned(),
                state.to_owned(),
            )
        })
        .collect()
}

fn block_on<T>(future: impl std::future::Future<Output = T>) -> T {
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("a tokio runtime")
        .block_on(future)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::wire::{Dialect, Models};
    use serde_json::json;

    fn learned(conformance: Conformance, model: Option<serde_json::Value>) -> Learned {
        Learned {
            dialect: Dialect::Canonical,
            conformance,
            model,
        }
    }

    fn text(report: &Report) -> String {
        report.lines.join("\n")
    }

    const HINT: &str = "is Hermes running? see: karga restart";

    #[test]
    fn a_gateway_that_answers_as_recorded_lets_a_chat_work() {
        let mut report = Report::default();
        hermes(
            &mut report,
            Ok(&learned(
                Conformance::Ok,
                Some(
                    json!({"model": "example-model", "provider": "example-provider", "providers": []}),
                ),
            )),
            HINT,
        );
        let text = text(&report);
        assert!(text.contains("wire canonical"), "{text}");
        assert!(text.contains("conformance: ok"), "{text}");
        assert!(
            text.contains("profile model: example-model (example-provider)"),
            "{text}"
        );
        assert_eq!(report.said(), Verdict::ChatCanWork);
    }

    #[test]
    fn a_broken_gateway_is_said_aloud_and_fails_the_command() {
        let mut report = Report::default();
        hermes(
            &mut report,
            Ok(&learned(
                Conformance::Broken("prompt.submit: taken for a chat that does not exist".into()),
                None,
            )),
            HINT,
        );
        let text = text(&report);
        assert!(
            text.contains("conformance: BROKEN — prompt.submit: taken"),
            "{text}"
        );
        assert!(text.contains("profile model: none set"), "{text}");
        assert_eq!(
            report.said(),
            Verdict::ChatWillNotWork("prompt.submit: taken for a chat that does not exist".into())
        );
    }

    #[test]
    fn a_drifted_wording_is_reported_and_does_not_fail_the_command() {
        let mut report = Report::default();
        hermes(
            &mut report,
            Ok(&learned(
                Conformance::Drifted(
                    "approval.respond: invalid_params (recorded: not_found)".into(),
                ),
                None,
            )),
            HINT,
        );
        assert!(
            text(&report).contains("conformance: drifted — approval.respond: invalid_params"),
            "{}",
            text(&report)
        );
        assert_eq!(report.said(), Verdict::ChatCanWork);
    }

    #[test]
    fn a_gateway_that_does_not_answer_cannot_be_judged() {
        let mut report = Report::default();
        hermes(
            &mut report,
            Err(&Silent::Unreachable("connection refused".into())),
            HINT,
        );
        let said = text(&report);
        assert!(
            said.contains("nothing listens on the dashboard's socket (connection refused); is Hermes running? see: karga restart"),
            "{said}"
        );
        assert_eq!(
            report.said(),
            Verdict::CannotSay("the gateway did not answer".into())
        );
        let mut report = Report::default();
        hermes(&mut report, Err(&Silent::NotAGateway), HINT);
        assert!(
            text(&report).contains("not a gateway's hello"),
            "{}",
            text(&report)
        );
        let mut report = Report::default();
        hermes(&mut report, Err(&Silent::NoHello), HINT);
        assert!(
            text(&report).contains("opens and says nothing"),
            "{}",
            text(&report)
        );
        assert_eq!(
            report.said(),
            Verdict::CannotSay("the gateway did not answer".into())
        );
    }

    #[test]
    fn services_are_listed_as_systemd_states() {
        let states = vec![
            ("karga-core".to_owned(), "active".to_owned()),
            ("karga-dashboard".to_owned(), "active".to_owned()),
            ("karga-whisper".to_owned(), "inactive".to_owned()),
        ];
        let mut report = Report::default();
        services(&mut report, &states);
        assert_eq!(
            text(&report),
            "services: karga-core active, karga-dashboard active, karga-whisper inactive"
        );
        let mut report = Report::default();
        services(&mut report, &[]);
        assert_eq!(
            text(&report),
            "services: none installed (systemd was not asked)"
        );
    }

    #[test]
    fn the_first_verdict_stands() {
        let mut report = Report::default();
        report.verdict(Verdict::ChatCanWork);
        report.verdict(Verdict::CannotSay("later".into()));
        assert_eq!(report.said(), Verdict::ChatCanWork);
    }

    /// BL-41: the line names the lowest Hermes this Karga supports, from the one constant, for a supported Hermes, an
    /// older one and a gateway that reports no version. A version with a suffix counts by its numbers.
    #[test]
    fn the_version_line_names_the_lowest_supported_hermes() {
        assert_eq!(
            version_line(Some("1.1.0")),
            "Hermes' own version, as its gateway reports it: 1.1.0 (this Karga supports 0.23.4 and later)"
        );
        assert_eq!(
            version_line(Some("0.23.4+hermes")),
            "Hermes' own version, as its gateway reports it: 0.23.4+hermes (this Karga supports 0.23.4 and later)"
        );
        assert_eq!(
            version_line(Some("0.22.1")),
            "Hermes' own version, as its gateway reports it: 0.22.1, OLDER than this Karga supports \
             (0.23.4 and later): update Hermes"
        );
        assert_eq!(
            version_line(None),
            "Hermes' own version: not reported (its control socket did not answer an identify); \
             this Karga supports 0.23.4 and later"
        );
    }

    #[test]
    fn a_model_is_named_from_what_model_options_reported() {
        let models = Models::new();
        assert!(models.get().is_none());
        models.learn(&json!({"model": "m", "provider": "p"}));
        let named = crate::wire::model_name(models.get().as_ref().unwrap());
        assert_eq!(named, Some("m (p)".to_owned()));
        assert_eq!(
            crate::wire::model_name(&json!({"model": "", "provider": ""})),
            None
        );
    }
}
