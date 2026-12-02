//! Screen composition only; no IO and no duplicated widget implementations.
use super::widgets::{Theme, Tone};
use crate::config::NotificationMode;
use crate::fcm::TestOutcome;
use crate::notifications::Refusal;
use crate::setup::{
    InstantStage, KeyUpload, Setup, Step, MODULE_CONTINUE, MODULE_DICTATION, MODULE_NOTIFICATIONS,
};
use ratatui::{
    layout::{Constraint, Layout, Rect},
    text::{Line, Span},
    widgets::{Paragraph, Wrap},
    Frame,
};

/// The Firebase console walk-through both step-2-of-2 screens open with.
fn console_guide(t: Theme, width: usize) -> Vec<Line<'static>> {
    t.panel(
        "firebase console",
        vec![
            t.text("1. Create a Firebase project", Tone::Text),
            t.text("https://console.firebase.google.com", Tone::Accent),
            t.text(
                "Choose Add project. Name it, turn Google Analytics off,",
                Tone::Dim,
            ),
            t.text("then create it.", Tone::Dim),
            t.text("2. Register the Android app", Tone::Text),
            t.text(
                "Project settings › Your apps › Add app › Android",
                Tone::Dim,
            ),
            t.text("Android package name: com.karga.android", Tone::Accent),
            t.text(
                "Choose Register app. Skip the configuration file it offers.",
                Tone::Dim,
            ),
            t.text("3. Download a key file", Tone::Text),
            t.text("Project settings › Service accounts ›", Tone::Dim),
            t.text("Generate new private key › Generate key", Tone::Dim),
        ],
        Tone::Accent,
        // Two columns wider than the usual box: its longest line must not wrap a lone full stop.
        width.min(64),
    )
}

/// The lines of the setup screen's body. [without_welcome] leaves out the first screen's crow and wordmark: a short
/// terminal keeps the checks and the choices instead (see [draw]).
pub fn content(s: &Setup, t: Theme, width: usize, without_welcome: bool) -> Vec<Line<'static>> {
    let mut lines = t.header(match s.step {
        Step::Welcome => "setup › checks",
        Step::Resume => "setup › resume draft",
        Step::Existing => "setup › saved settings",
        Step::PairPhone => "setup › pair",
        Step::Uninstall => "setup › uninstall",
        Step::Modules => "setup › modules",
        Step::Profile | Step::NewProfile => "setup › hermes",
        Step::Network => "setup › network",
        Step::SpeechSource => "dictation › source",
        Step::SpeechLocal => "dictation › model",
        Step::Speech => "dictation › speech",
        Step::Cleanup => "dictation › cleanup",
        Step::Notifications => "setup › notifications",
        Step::NotificationsTime | Step::NotificationsInterval => {
            "setup › notifications › time-based"
        }
        Step::NotificationsInstant
        | Step::NotificationsRemove
        | Step::NotificationsPhone
        | Step::NotificationsTest => "setup › instant notifications",
        Step::NotificationsManage => match s.committed.mode {
            NotificationMode::Time => "setup › notifications › time-based",
            _ => "setup › instant notifications",
        },
        Step::Review if s.persistent => "settings › review",
        Step::Review => "install › review",
        _ => "setup",
    });
    lines.push(Line::default());
    let mut choices: Vec<&str> = vec![];
    let mut owned: Vec<String> = vec![];
    match s.step {
        Step::Resume => {
            lines.push(t.title("Continue where you left off?"));
            lines.push(Line::default());
            lines.extend(t.panel(
                "resume draft",
                vec![t.status(Tone::Success, "Saved answers found")],
                Tone::Accent,
                width.min(62),
            ));
            choices = vec!["Continue", "Start over"];
        }
        Step::Existing => {
            lines.push(t.title(if s.live {
                "Saved settings found"
            } else {
                "Saved sandbox settings found"
            }));
            lines.push(Line::default());
            lines.extend(t.panel(
                "saved settings",
                vec![
                    t.field("Hermes profile", &s.profile),
                    if s.live {
                        t.field(
                            "Karga server",
                            if s.services_running {
                                "running"
                            } else {
                                "not running"
                            },
                        )
                    } else {
                        t.field("Backend", "not integrated · no service running")
                    },
                ],
                Tone::Warning,
                width.min(62),
            ));
            choices = if s.live {
                vec![
                    "Pair another phone",
                    "Change dictation",
                    "Manage notifications",
                    "Change Hermes profile",
                    "Uninstall Karga",
                ]
            } else {
                vec![
                    "Pair another phone (not integrated)",
                    "Change dictation",
                    "Manage notifications",
                    "Change Hermes profile",
                    "Uninstall (not integrated)",
                ]
            };
        }
        Step::Uninstall => {
            lines.push(t.title("Uninstall Karga?"));
            lines.push(Line::default());
            for (index, (text, tone)) in uninstall_explained(second()).into_iter().enumerate() {
                if index == 2 {
                    lines.push(Line::default());
                }
                lines.push(t.text(text, tone));
            }
            choices = vec!["Cancel", "Uninstall Karga"];
        }
        Step::PairPhone => {
            lines.push(t.title("Pair your phone now?"));
            lines.push(Line::default());
            lines.push(t.text(
                "Pair now: setup shows a code. Scan it in the Karga app within five minutes.",
                Tone::Text,
            ));
            lines.push(t.text(
                "Later: setup finishes. Pair whenever you are ready with: karga pair",
                Tone::Dim,
            ));
            choices = vec!["Pair now", "Later"];
        }
        Step::Welcome => {
            if !without_welcome {
                lines.extend(t.welcome(width, s.live));
                lines.push(Line::default());
            }
            lines.push(t.title("Let's get started."));
            lines.push(Line::default());
            if let Some(error) = s.scenario.error() {
                let mut rows = vec![t.status(Tone::Error, error)];
                if let Some(detail) = &s.detail {
                    rows.extend(detail.lines().map(|line| t.text(line, Tone::Dim)));
                }
                lines.extend(t.panel("preflight", rows, Tone::Error, width.min(62)));
                choices = s.welcome_choices();
            } else if s.live {
                if s.loaded {
                    lines.push(t.status(
                        Tone::Success,
                        &format!("Hermes is running · {} profiles", s.profiles.len()),
                    ));
                    choices.push("Continue");
                }
            } else {
                lines.push(t.status(Tone::Success, "Hermes is running · 3 profiles (fixture)"));
                lines.push(t.status(Tone::Success, "Tailscale connected · studio (fixture)"));
                choices.push("Continue");
            }
            if s.pending {
                lines.push(t.status(
                    Tone::Accent,
                    if s.live {
                        "Checking Hermes…"
                    } else {
                        "Checking fixture…"
                    },
                ));
            }
        }
        Step::Modules => {
            lines.push(t.title("What should Karga set up?"));
            lines.push(Line::default());
            // One row style for every module. Core bridge is required and takes no focus.
            lines.push(t.checkbox(true, false, "Core bridge", "required"));
            lines.push(t.text("    Connects your devices to Hermes.", Tone::Dim));
            lines.push(Line::default());
            // like Notifications, the tag names what is set; Enter opens its choices
            let dictation_tag = if s.dictation && s.speech_set {
                if s.speech_local { format!("this computer · {}", s.local_model) } else { "your speech API".to_string() }
            } else {
                "recommended".to_string()
            };
            lines.push(t.checkbox(
                s.dictation,
                s.selection == MODULE_DICTATION,
                "Dictation",
                &dictation_tag,
            ));
            lines.push(t.text("    Speech-to-text on this computer or with your own speech API.", Tone::Dim));
            lines.push(Line::default());
            // On once a mode is chosen; the tag says which.
            lines.push(t.checkbox(
                s.notifications.mode != NotificationMode::Off,
                s.selection == MODULE_NOTIFICATIONS,
                "Notifications",
                &notifications_tag(s),
            ));
            lines.push(t.text(
                "    Choose instant delivery or a background check interval.",
                Tone::Dim,
            ));
            if s.notifications.mode == NotificationMode::Off {
                lines.push(t.text(
                    "    Off runs no notification service. Replies still sync when you open Karga.",
                    Tone::Dim,
                ));
            }
            lines.push(Line::default());
            lines.push(t.choice(s.selection == MODULE_CONTINUE, None, "Continue setup"));
            // Drawn here, each with its own focus: not the generic choice list.
            choices = vec![];
        }
        Step::Profile => {
            lines.push(t.title("Which Hermes profile should Karga use?"));
            if !s.loaded {
                lines.push(Line::default());
                if let Some(error) = s.scenario.error() {
                    let mut rows = vec![t.status(Tone::Error, error)];
                    if let Some(detail) = &s.detail {
                        rows.extend(detail.lines().map(|line| t.text(line, Tone::Dim)));
                    }
                    lines.extend(t.panel("profiles", rows, Tone::Error, width.min(62)));
                } else {
                    lines.push(t.status(Tone::Accent, "Reading Hermes profiles…"));
                }
                choices = vec!["Check again", "Go back"];
            } else {
                let labels: Vec<String> = s
                    .profiles
                    .iter()
                    .map(|(name, served)| {
                        if !served {
                            format!("{name} (not served)")
                        } else if !s.live && name == "default" {
                            "default (active)".to_string()
                        } else {
                            name.clone()
                        }
                    })
                    .collect();
                owned = labels;
                if s.can_create() {
                    owned.push("Create a new profile for Karga".into());
                }
            }
        }
        Step::NewProfile => {
            lines.push(t.title("Create the karga profile?"));
            lines.push(Line::default());
            lines.extend(t.panel(
                "new profile",
                vec![
                    t.field("Name", "karga"),
                    t.field("Source", "default"),
                    t.field("Identity", "Karga SOUL.md"),
                    t.field("Memory", "curated files copied"),
                    t.field("Channels", "none"),
                ],
                Tone::Warning,
                width.min(62),
            ));
            lines.push(t.text(
                if s.live {
                    "Creates the profile now. Your active profile is unchanged."
                } else if s.persistent {
                    "Only a profile request is saved. Hermes is unchanged."
                } else {
                    "Preview only: no profile will be created."
                },
                Tone::Dim,
            ));
            if s.creating {
                lines.push(t.status(Tone::Accent, "Creating profile…"));
            } else {
                choices = vec![
                    if s.live {
                        "Create profile"
                    } else if s.persistent {
                        "Continue"
                    } else {
                        "Continue preview"
                    },
                    "Go back",
                ];
            }
        }
        Step::Network => {
            lines.push(t.title("Your phone connects over Tailscale"));
            lines.push(Line::default());
            if !s.live {
                lines.push(t.status(
                    Tone::Success,
                    "This server is on your tailnet as studio (fixture)",
                ));
            } else {
                match &s.network {
                    crate::tailnet::Tailnet::Connected { host, tailnet } => {
                        let text = match tailnet {
                            Some(name) => {
                                format!("This server is on your tailnet as {host} ({name}).")
                            }
                            None => format!("This server is on your tailnet as {host}."),
                        };
                        lines.push(t.status(Tone::Success, &text));
                    }
                    crate::tailnet::Tailnet::Unchecked => {
                        lines.push(t.status(Tone::Accent, "Checking Tailscale…"));
                    }
                    state => {
                        let (problem, fix) = network_problem(state);
                        lines.push(t.status(Tone::Error, problem));
                        lines.push(t.text(fix, Tone::Dim));
                    }
                }
            }
            lines.push(Line::default());
            lines.push(t.text(
                "Install Tailscale on your phone and join the same tailnet.",
                Tone::Text,
            ));
            if s.live && matches!(s.network, crate::tailnet::Tailnet::Connected { .. }) {
                lines.push(t.text(
                    "Setup checks this server. Your phone is checked when you pair it.",
                    Tone::Dim,
                ));
            }
            choices = s.network_choices();
        }
        Step::SpeechSource => {
            lines.push(t.title("How should Karga turn speech into text?"));
            lines.push(Line::default());
            lines.push(t.text(
                "On this computer: karga-whisper runs here. Recordings never leave it.",
                Tone::Text,
            ));
            lines.push(t.text(
                "Your own speech API: recordings go to the service you name, with your key.",
                Tone::Text,
            ));
            choices = vec!["On this computer (karga-whisper)", "Your own speech API"];
        }
        Step::SpeechLocal => {
            // V, 2026-11-25: one line per model, what is installed said plainly, no wall of text
            use crate::dictation::local;
            let report = s.system.clone().unwrap_or_else(local::SystemReport::fixture);
            if report.passes() {
                lines.push(t.title("Which speech model?"));
                lines.push(Line::default());
                lines.push(t.status(
                    Tone::Success,
                    &format!(
                        "This computer can run local speech ({:.0} GB memory, {} cores).",
                        report.memory_mib.unwrap_or(0) as f64 / 1024.0,
                        report.cpus
                    ),
                ));
                lines.push(Line::default());
                let fitting = report.fitting();
                let verb_of = |m: &local::SpeechModel| {
                    let installed = s.downloaded.iter().any(|d| d == m.id);
                    if installed && s.local_model == m.id && s.speech_set { "Keep" } else if s.speech_set && s.speech_local { "Switch to" } else { "Use" }
                };
                let width = fitting.iter().map(|m| format!("{} {} · {}", verb_of(m), m.id, m.role).chars().count()).max().unwrap_or(0);
                owned = fitting
                    .iter()
                    .map(|m| {
                        let installed = s.downloaded.iter().any(|d| d == m.id);
                        let verb = verb_of(m);
                        let size = if installed { "installed".to_string() } else { format!("{} MB download", m.download_mb) };
                        // the name and role padded together, so speed and accuracy line up in one column
                        let name = format!("{verb} {} · {}", m.id, m.role);
                        format!("{name:<width$}  speed {}  accuracy {}  · {size}", local::dots(m.speed_dots), local::dots(m.accuracy_dots))
                    })
                    .collect();
                owned.push("Use a speech API instead".into());
                for m in local::MODELS.iter().filter(|m| report.misfit(m).is_some()) {
                    lines.push(t.text(&format!("{} is not offered: it {}.", m.id, report.misfit(m).unwrap_or_default()), Tone::Dim));
                }
                let label = save_label(second());
                lines.push(t.text(
                    format!("Nothing is downloaded until you choose {label}."),
                    Tone::Dim,
                ));
            } else {
                lines.push(t.title("This computer can't run local speech"));
                lines.push(Line::default());
                for req in report.requirements() {
                    let line = format!("{}: {} (needs {})", req.name, req.found, req.needed);
                    lines.push(t.status(if req.ok { Tone::Success } else { Tone::Error }, &line));
                }
                lines.push(Line::default());
                lines.push(t.text("You can use your own speech API, or skip dictation for now.", Tone::Dim));
                choices = vec!["Use a speech API instead", "Skip dictation"];
            }
        }
        Step::Speech => {
            lines.push(t.title("Where should Karga send recordings?"));
            lines.push(Line::default());
            lines.push(t.text(
                "Use an OpenAI-compatible audio transcription endpoint.",
                Tone::Text,
            ));
            lines.push(Line::default());
            for (i, label) in ["Server URL", "Model", "API key"].iter().enumerate() {
                lines.extend(t.input(label, &s.fields[i], s.selection == i, width));
                lines.push(Line::default());
            }
            lines.push(t.text(
                "Endpoint has not been tested. No request will be sent.",
                Tone::Dim,
            ));
            if s.persistent && s.saved_key_available {
                lines.push(t.text(
                    "Empty key keeps the saved key for the same URL only.",
                    Tone::Dim,
                ));
            }
            if s.persistent && s.clear_speech_key {
                lines.push(t.text("Saved key marked for removal on save.", Tone::Warning));
            }
        }
        Step::Cleanup => {
            lines.push(t.title("Clean up grammar and punctuation?"));
            lines.push(Line::default());
            lines.push(t.text(
                "A text model fixes punctuation and grammar. Your words stay yours.",
                Tone::Text,
            ));
            choices = vec![
                "Yes, with a model on the same server",
                "Yes, with a different server",
                "No, keep raw transcripts",
            ];
        }
        Step::Review => {
            lines.push(t.title("Ready to review"));
            lines.push(Line::default());
            lines.extend(t.panel(
                "review",
                vec![
                    t.field("Hermes", &s.profile),
                    t.field("Network", &review_network(s)),
                    t.field(
                        "Dictation",
                        &if !s.dictation {
                            "not set up".to_string()
                        } else if s.speech_local {
                            format!("this computer (karga-whisper, {})", s.local_model)
                        } else if s.persistent {
                            "your speech API, unverified".to_string()
                        } else {
                            "configured in preview".to_string()
                        },
                    ),
                    t.field("Notifications", &review_notifications(s)),
                    t.field("Installation", review_installation(s)),
                ],
                Tone::Warning,
                // Wide enough for the handoff's longest review line on one row.
                width.min(68),
            ));
            if !s.live {
                lines.push(t.text(
                    "Backend integration follows in later milestones.",
                    Tone::Dim,
                ));
            }
            lines.push(t.text(review_notifications_note(s), Tone::Dim));
            choices = vec![
                if s.live {
                    save_label(second())
                } else if s.persistent {
                    "Save sandbox settings"
                } else {
                    "Exit preview"
                },
                "Go back",
            ];
        }
        Step::Notifications => {
            if s.confirm_off {
                lines.push(t.title("Turn notifications off?"));
                lines.push(t.text(
                    "Notifications turn off. Replies still sync when you open Karga.",
                    Tone::Dim,
                ));
                choices = vec!["Keep the current mode", "Turn notifications off"];
            } else {
                lines.push(t.title("How should Karga notify you?"));
                lines.push(Line::default());
                let modes: [(&str, &[&str]); 3] = [
                    (
                        "Instant notifications",
                        &[
                            "Use your own Firebase project to get a wake-up signal",
                            "when a reply arrives.",
                        ],
                    ),
                    (
                        "Time-based notifications",
                        &[
                            "Set how often your phone checks for replies.",
                            "No Firebase needed.",
                        ],
                    ),
                    (
                        "Off",
                        &["No notification service. Replies still sync when you open Karga."],
                    ),
                ];
                for (i, (label, notes)) in modes.into_iter().enumerate() {
                    lines.push(t.choice(i == s.selection, Some(i + 1), label));
                    for note in notes {
                        lines.push(t.text(format!("    {note}"), Tone::Dim));
                    }
                }
                // Drawn here with their notes: not the generic choice list.
                choices = vec![];
            }
        }
        Step::NotificationsTime => {
            lines.push(t.title("How often should your phone check for replies?"));
            lines.push(Line::default());
            choices = vec!["Every 15 minutes", "Every 30 minutes", "Every hour"];
        }
        Step::NotificationsInstant => match s.instant {
            InstantStage::Intro => {
                lines.push(t.title("Instant notifications · step 1 of 2"));
                lines.push(Line::default());
                for text in [
                    "Use your own Firebase project to get a wake-up signal",
                    "when a reply arrives.",
                    "Google only carries a wake-up signal.",
                    "Your messages travel between your phone and your server.",
                ] {
                    lines.push(t.text(text, Tone::Text));
                }
                lines.push(t.text("Checking the key sends no notification.", Tone::Dim));
                choices = vec!["Continue"];
            }
            InstantStage::Upload => {
                lines.push(t.title("Instant notifications · step 2 of 2"));
                lines.push(Line::default());
                lines.extend(console_guide(t, width));
                match &s.upload {
                    KeyUpload::Expired => {
                        lines.push(
                            t.status(Tone::Warning, crate::setup::upload::Refused::Expired.line()),
                        );
                    }
                    KeyUpload::Waiting { url, until } => {
                        lines.push(t.text(
                            "The key downloaded to the device you were on. On that device, open:",
                            Tone::Text,
                        ));
                        lines.push(t.text(url.as_str(), Tone::Accent));
                        let left = until
                            .saturating_duration_since(std::time::Instant::now())
                            .as_secs();
                        lines.push(t.status(
                            Tone::Accent,
                            &format!("Waiting for the file… {}:{:02}", left / 60, left % 60),
                        ));
                    }
                    _ => lines.push(t.status(Tone::Accent, "Making a one-time link…")),
                }
                if let Some(note) = &s.upload_note {
                    lines.push(t.status(Tone::Error, note));
                }
                lines.push(t.text(
                    "The link works once, only over your tailnet, and closes with this screen.",
                    Tone::Dim,
                ));
                if !s.live {
                    lines.push(t.text(
                        "Preview: this link is an example; nothing is listening on it.",
                        Tone::Dim,
                    ));
                }
                choices = match s.upload {
                    KeyUpload::Expired => {
                        vec!["Make a new link", "Use a file already on this computer"]
                    }
                    _ => vec!["Use a file already on this computer"],
                };
            }
            InstantStage::Guide => {
                lines.push(t.title("Instant notifications · step 2 of 2"));
                lines.push(Line::default());
                lines.extend(console_guide(t, width));
                lines.extend(t.input("Where is the key file?", &s.key_input, true, width));
                lines.push(t.text(
                    "Paste the file's path, or its contents. Pasted JSON is hidden.",
                    Tone::Dim,
                ));
                lines.push(t.text(
                    "Only you can read the saved key in ~/.config/karga.",
                    Tone::Dim,
                ));
                choices = vec!["Check the key", "Upload from another device"];
            }
            InstantStage::Checking => {
                lines.push(t.title("Check the key file"));
                lines.push(t.status(Tone::Accent, "Checking the key with Google…"));
                lines.push(t.text("Karga hasn't sent a notification.", Tone::Dim));
            }
            InstantStage::Verified => {
                lines.push(t.title("Notifications"));
                lines.push(t.status(
                    Tone::Success,
                    &format!("Key verified · project {}", s.key_project),
                ));
                lines.push(Line::default());
                let kept = format!("Setup saves this key {}.", kept_when(second()));
                for text in [
                    kept.as_str(),
                    "After pairing, allow notifications on your phone and send a test there.",
                    "To make changes later, run karga setup and open Notifications.",
                ] {
                    lines.push(t.text(text, Tone::Text));
                }
                if !s.key_verified {
                    lines.push(t.text(
                        "Preview: the key was not checked with Google.",
                        Tone::Dim,
                    ));
                }
                if let Some(path) = &s.key_source {
                    lines.push(Line::default());
                    lines.push(t.text(
                        &format!(
                            "The key came from a file on this computer: {}",
                            path.display()
                        ),
                        Tone::Dim,
                    ));
                }
                choices = if s.key_source.is_some() {
                    vec![
                        "Continue",
                        "Continue, and delete that file once the key is saved",
                    ]
                } else {
                    vec!["Continue"]
                };
            }
            InstantStage::Refused(refusal) => {
                let (title, next) = refusal_screen(refusal);
                lines.push(t.title(title));
                lines.push(t.status(Tone::Error, "key not saved"));
                lines.push(Line::default());
                lines.push(t.text(format!("Next: {next}"), Tone::Text));
                choices = vec![match refusal {
                    Refusal::FileNotFound
                    | Refusal::Unreachable
                    | Refusal::MessagingDisabled => "Try again",
                    _ => "Back to the guide",
                }];
            }
            InstantStage::ProjectChange => {
                lines.push(t.title("Replace with a different Firebase project?"));
                lines.push(t.status(Tone::Warning, "change project"));
                lines.push(Line::default());
                lines.extend(t.panel(
                    "projects",
                    vec![
                        t.field(
                            "Current",
                            s.committed_project.as_deref().unwrap_or_default(),
                        ),
                        t.field("New", &s.key_project),
                    ],
                    Tone::Warning,
                    width.min(62),
                ));
                lines.push(t.text(
                    "Paired phones must register for notifications with the new project.",
                    Tone::Dim,
                ));
                choices = vec!["Keep current key", "Verify and replace"];
            }
        },
        Step::NotificationsManage => {
            if s.committed.mode == NotificationMode::Time {
                lines.push(t.title("Time-based notifications"));
                lines.push(t.status(
                    Tone::Success,
                    &format!(
                        "Check interval · {} minutes",
                        s.committed.interval_minutes
                    ),
                ));
                lines.push(Line::default());
                for (i, label) in ["Change check interval", "Change notification mode"]
                    .into_iter()
                    .enumerate()
                {
                    lines.push(t.choice(i == s.selection, None, label));
                }
                lines.push(t.text(
                    "Replies sync when you open Karga, even between checks.",
                    Tone::Dim,
                ));
            } else {
                lines.push(t.title("Instant notifications"));
                let project = s.committed_project.as_deref().unwrap_or_default();
                let (tone, state) = if s.instant_ready {
                    (Tone::Success, format!("Ready · project {project}"))
                } else {
                    (Tone::Warning, format!("Needs attention · project {project}"))
                };
                lines.push(t.status(tone, &state));
                lines.push(Line::default());
                lines.push(action(t, 'm', "Change notification mode", true));
                if !s.instant_ready {
                    lines.push(action(t, 'c', "Check the current key", true));
                } else if s.phones.is_empty() {
                    // F22.03: the action is named, dimmed, with the reason.
                    lines.push(action(
                        t,
                        't',
                        "Pair a phone and allow notifications first",
                        false,
                    ));
                } else {
                    lines.push(action(
                        t,
                        't',
                        "Send a test notification to a paired phone",
                        true,
                    ));
                }
                lines.push(action(t, 'r', "Replace the key", true));
                lines.push(action(t, 'x', "Remove the key", true));
                lines.push(Line::default());
                if s.instant_ready {
                    lines.push(t.text(
                        "Instant delivery uses this Firebase project.",
                        Tone::Dim,
                    ));
                    lines.push(t.text(
                        "To use a background check interval instead, change the notification mode.",
                        Tone::Dim,
                    ));
                } else {
                    lines.push(t.text(
                        "You can test a phone after the key works again.",
                        Tone::Dim,
                    ));
                }
            }
            // Drawn here: letter keys on Instant, a list of two on Time-based.
            choices = vec![];
        }
        Step::NotificationsRemove => {
            lines.push(t.title("Remove the Firebase key?"));
            lines.push(Line::default());
            lines.extend(t.panel(
                "remove key",
                vec![
                    t.field(
                        "Project",
                        s.committed_project.as_deref().unwrap_or_default(),
                    ),
                    t.field(
                        "After",
                        "Notifications turn off. Replies still sync when you open Karga.",
                    ),
                ],
                Tone::Warning,
                width.min(82),
            ));
            choices = vec!["Keep key", "Remove key"];
        }
        Step::NotificationsPhone => {
            lines.push(t.title("Which phone should get the test?"));
            lines.push(Line::default());
            for (i, (name, _)) in s.phones.iter().enumerate() {
                lines.push(t.choice(i == s.selection, None, name));
            }
            lines.push(t.text("This sends a wake-up signal only.", Tone::Dim));
            choices = vec![];
        }
        Step::NotificationsTest => {
            lines.push(t.title("Check the selected phone"));
            let phone = &s.test_phone;
            match s.test_outcome {
                None => lines.push(t.status(
                    Tone::Accent,
                    &format!("Sending a test notification to {phone}…"),
                )),
                Some(TestOutcome::Accepted) => {
                    lines.push(t.status(
                        Tone::Success,
                        &format!("Google accepted the test for {phone}"),
                    ));
                    lines.push(t.text(
                        "Delivery is confirmed only when the notification appears on the phone.",
                        Tone::Text,
                    ));
                }
                // The answers below have no designed frame; the words are Karga's own.
                Some(TestOutcome::NotRegistered) => {
                    lines.push(t.status(
                        Tone::Warning,
                        "This phone is not registered for notifications",
                    ));
                    lines.push(t.text("Open Karga on it once, then try again.", Tone::Text));
                }
                Some(TestOutcome::Rejected) => {
                    lines.push(t.status(Tone::Error, "Google refused the key"));
                    lines.push(t.text("Check or replace the key, then try again.", Tone::Text));
                }
                Some(TestOutcome::Unreachable) => {
                    lines.push(t.status(Tone::Error, "Karga could not reach Google"));
                    lines.push(t.text("Try again in a moment.", Tone::Text));
                }
                Some(TestOutcome::DryRun) => {
                    lines.push(t.status(Tone::Warning, "The server runs in dry-run mode"));
                    lines.push(t.text("Nothing was sent.", Tone::Text));
                }
                Some(TestOutcome::NotReady) => {
                    lines.push(t.status(
                        Tone::Warning,
                        "Instant notifications are not ready on this server",
                    ));
                    lines.push(t.text("Check or replace the key, then try again.", Tone::Text));
                }
                Some(TestOutcome::Off) => {
                    lines.push(t.status(Tone::Warning, "Notifications are off on this server"));
                }
                Some(TestOutcome::Failed) => {
                    lines.push(t.status(Tone::Error, "The test could not be sent"));
                }
            }
            if s.test_fixture {
                lines.push(t.text("Preview: nothing was sent.", Tone::Dim));
            }
        }
        Step::NotificationsInterval => {
            lines.push(t.title("Time-based notifications"));
            lines.push(t.status(
                Tone::Success,
                &format!(
                    "Check interval selected · {} minutes",
                    s.notifications.interval_minutes
                ),
            ));
            lines.push(t.text(
                format!(
                    "Setup saves your notification mode {}.",
                    kept_when(second())
                ),
                Tone::Text,
            ));
            lines.push(t.text(
                "After pairing, Karga checks for replies in the background. Android may delay checks.",
                Tone::Dim,
            ));
        }
        Step::Quit => {
            lines.push(t.title(if s.persistent {
                "Quit setup?"
            } else {
                "Quit preview?"
            }));
            lines.push(t.text(
                if s.persistent {
                    "Save answers and quit. API keys are not saved in drafts."
                } else {
                    "Preview answers are not saved."
                },
                Tone::Dim,
            ));
            choices = vec!["Quit", "Keep going"];
        }
        Step::Finished => {}
    }
    if !owned.is_empty() {
        choices = owned.iter().map(String::as_str).collect();
    }
    if !choices.is_empty() {
        lines.push(Line::default());
        for (i, label) in choices.iter().enumerate() {
            lines.push(t.choice(
                i == s.selection,
                (choices.len() > 1).then_some(i + 1),
                label,
            ));
        }
    }
    if s.step == Step::Cleanup && s.selection != 2 {
        lines.push(Line::default());
        lines.extend(t.input("Model", &s.cleanup_model, s.cleanup_editing, width));
        lines.push(t.text("Preview: cleanup model has not been tested.", Tone::Dim));
    }
    if s.step == Step::NotificationsTime {
        lines.push(t.text(
            "Android may delay background checks. Replies still sync when you open Karga.",
            Tone::Dim,
        ));
    }
    if s.step == Step::Profile {
        lines.push(Line::default());
        lines.push(t.text(
            "Karga uses the profile's models, tools and memory.",
            Tone::Dim,
        ));
    }
    if let Some(notice) = &s.notice {
        lines.push(Line::default());
        lines.extend(t.panel(
            "setup",
            vec![t.text(notice, Tone::Warning)],
            Tone::Warning,
            width.min(72),
        ));
    }
    lines
}
/// The problem and the fix for a Tailscale state that does not let setup continue.
fn network_problem(state: &crate::tailnet::Tailnet) -> (&'static str, &'static str) {
    use crate::tailnet::Tailnet;
    match state {
        Tailnet::NotInstalled => (
            "Tailscale is not installed on this server.",
            "Install it from tailscale.com/download, then check again.",
        ),
        Tailnet::SignedOut => (
            "Tailscale is installed but not signed in.",
            "Run tailscale up, sign in, then check again.",
        ),
        Tailnet::NeedsApproval => (
            "This server is waiting for approval on your tailnet.",
            "Approve it in the Tailscale admin console, then check again.",
        ),
        Tailnet::Stopped => (
            "Tailscale is not connected on this server.",
            "Run tailscale up, then check again.",
        ),
        _ => (
            "Could not read Tailscale's status.",
            "Check that the Tailscale service is running, then check again.",
        ),
    }
}
/// The header line. Live setup starts services when the user confirms; sandbox and preview never do.
fn setup_banner(s: &Setup) -> Option<&'static str> {
    if s.live {
        None
    } else if s.persistent {
        Some("SANDBOX · fixtures · local saves only · no services")
    } else {
        Some("PREVIEW · fixtures only · nothing saved or contacted")
    }
}
/// True while `karga setup` runs for a second identity (K67). Such a setup
/// installs nothing: no service, no program, no dashboard unit.
fn second() -> bool {
    crate::identity::is_second()
}

/// The explanation under "Uninstall Karga?": what stops, what is deleted, then
/// what stays. A second identity has no services, and only its own folder goes.
fn uninstall_explained(second: bool) -> Vec<(&'static str, Tone)> {
    let stops;
    let deletes;
    let keeps;
    let again;
    if second {
        stops = "This identity runs no services. Nothing is stopped.";
        deletes = "Deletes this identity's settings, speech key and paired phones.";
        keeps = "Hermes and its data are kept. Nothing outside this identity's folder is changed.";
        again = "Paired phones must pair again after you set this identity up again.";
    } else {
        stops = "Stops and removes the Karga server and dashboard services.";
        deletes = "Deletes Karga's settings, speech key and paired phones on this computer.";
        keeps = "Hermes and its data are kept. The Karga programs stay in ~/.local/bin.";
        again = "Paired phones must pair again after you set Karga up again.";
    }
    vec![
        (stops, Tone::Text),
        (deletes, Tone::Text),
        (keeps, Tone::Dim),
        (again, Tone::Dim),
    ]
}

/// The review screen's Save action, in its own words.
fn save_label(second: bool) -> &'static str {
    if second {
        "Save"
    } else {
        "Save and install"
    }
}

/// When the wizard keeps a key or the notification mode: at the daily setup's
/// installation, or at Save for a second identity.
fn kept_when(second: bool) -> &'static str {
    if second {
        "when you choose Save"
    } else {
        "when you confirm installation"
    }
}

/// The Installation line on the review screen.
fn installation_line(live: bool, second: bool) -> &'static str {
    if !live {
        "not performed"
    } else if second {
        "nothing installed · started with karga run"
    } else {
        "services start on confirm"
    }
}
fn review_installation(s: &Setup) -> &'static str {
    installation_line(s.live, second())
}
/// The Network line on the review screen.
fn review_network(s: &Setup) -> String {
    if !s.live {
        return "Tailscale · studio (fixture)".into();
    }
    match &s.network {
        crate::tailnet::Tailnet::Connected { host, .. } => format!("Tailscale · {host}"),
        crate::tailnet::Tailnet::Unchecked => "Tailscale not checked in this edit".into(),
        _ => "Tailscale not connected".into(),
    }
}
/// One letter-keyed action line of "Manage notifications": the key, then the
/// action. A dimmed one is named but does nothing.
fn action(t: Theme, key: char, label: &str, enabled: bool) -> Line<'static> {
    Line::from(vec![
        Span::styled(format!("{key}   "), t.style(Tone::Dim)),
        Span::styled(
            label.to_string(),
            t.style(if enabled { Tone::Text } else { Tone::Dim }),
        ),
    ])
}

/// The state the Modules row shows.
fn notifications_tag(s: &Setup) -> String {
    match s.notifications.mode {
        NotificationMode::Off if s.committed.mode == NotificationMode::Off => "optional · off".into(),
        NotificationMode::Off => "off".into(),
        NotificationMode::Instant if s.key_verified && !s.key_project.is_empty() => {
            format!("instant · project {}", s.key_project)
        }
        // The committed key of a server that is ready: checked when it was installed.
        NotificationMode::Instant
            if s.instant_ready
                && s.committed.mode == NotificationMode::Instant
                && s.committed_project.as_deref() == Some(s.key_project.as_str()) =>
        {
            format!("instant · project {}", s.key_project)
        }
        NotificationMode::Instant => "instant · needs attention".into(),
        NotificationMode::Time => format!(
            "time-based · about every {} minutes",
            s.notifications.interval_minutes
        ),
    }
}

/// The Notifications line on the review.
fn review_notifications(s: &Setup) -> String {
    match s.notifications.mode {
        NotificationMode::Off => "off · no notification service".into(),
        NotificationMode::Instant if s.key_verified => {
            format!("instant · project {} (key verified)", s.key_project)
        }
        // The committed key of a server that is ready: checked when it was
        // installed. A server whose key no longer passes still needs attention.
        NotificationMode::Instant
            if s.instant_ready
                && s.committed.mode == NotificationMode::Instant
                && s.committed_project.as_deref() == Some(s.key_project.as_str()) =>
        {
            format!("instant · project {} (key verified)", s.key_project)
        }
        NotificationMode::Instant => "instant · needs attention".into(),
        NotificationMode::Time => format!(
            "time-based · about every {} minutes",
            s.notifications.interval_minutes
        ),
    }
}

/// The one line under the review, for the staged mode.
fn review_notifications_note(s: &Setup) -> &'static str {
    match s.notifications.mode {
        NotificationMode::Off => {
            "Replies still sync when you open Karga. Choose a mode later: karga setup › Manage notifications."
        }
        NotificationMode::Instant => {
            "Instant delivery needs a paired phone with notifications allowed."
        }
        NotificationMode::Time => {
            "Android may delay background checks. Replies still sync when you open Karga."
        }
    }
}

/// The refusal screens (F21): the title and the one next step. The last two
/// refusals have no designed frame; their words are Karga's own.
fn refusal_screen(refusal: Refusal) -> (&'static str, &'static str) {
    match refusal {
        Refusal::FileNotFound => (
            "That file was not found",
            "Check the path or drag the file here again.",
        ),
        Refusal::NotAKeyFile => (
            "That is not a Firebase key file",
            "Project settings › Service accounts › Generate new private key.",
        ),
        Refusal::KeyRejected => (
            "Google did not accept this key",
            "Download a new key from Service accounts and try again.",
        ),
        Refusal::MessagingDisabled => (
            "Messaging is not switched on for this project",
            "Open the project's Cloud Messaging settings and enable the API.",
        ),
        Refusal::Unreachable => (
            "Karga could not reach Google",
            "Check this computer's connection. No new key was saved.",
        ),
        Refusal::ManagementDisabled => (
            "This project does not let Karga read its settings",
            "Enable the Firebase Management API for the project, then try again.",
        ),
        Refusal::AppNotRegistered => (
            "The Karga app is not registered with this project",
            "Project settings › Your apps › Add app › Android, package name com.karga.android.",
        ),
    }
}

fn hints(s: &Setup) -> &'static str {
    match s.step {
        Step::Modules => "↑/↓ to navigate · space to toggle · enter to select",
        Step::Notifications | Step::NotificationsTime => {
            "↑/↓ to navigate · enter to select · esc to go back"
        }
        Step::NotificationsInterval => "enter to return to modules · esc to change interval",
        Step::NotificationsManage if s.committed.mode == NotificationMode::Time => {
            "↑/↓ to navigate · enter to select · esc to go back"
        }
        Step::NotificationsManage => "esc to go back",
        Step::NotificationsPhone => "↑/↓ to navigate · enter to send test · esc to go back",
        Step::NotificationsTest => "enter to return",
        Step::NotificationsRemove => "↑/↓ to navigate · enter to select · esc to keep key",
        Step::NotificationsInstant if s.instant == InstantStage::Checking => "esc to cancel check",
        Step::NotificationsInstant if s.instant == InstantStage::Upload => {
            "↑/↓ to choose · enter to select · esc to go back"
        }
        Step::NotificationsInstant if s.instant == InstantStage::Guide => {
            "↑/↓ to choose · paste the path or the key · enter to select · esc to go back"
        }
        Step::NotificationsInstant => "enter to continue · esc to go back",
        Step::Speech if s.persistent && s.selection == 2 => {
            "ctrl+r for no key · enter to continue · esc to skip dictation"
        }
        Step::Speech => "tab to next field · enter to continue · esc to skip dictation",
        Step::SpeechSource => "↑/↓ to choose · enter to continue · esc to skip dictation",
        Step::SpeechLocal => "↑/↓ to choose · enter to continue · esc to go back",
        Step::Cleanup => "↑/↓ to choose · tab to edit model · enter to continue",
        Step::PairPhone => "↑/↓ to choose · enter to continue · esc to go back",
        _ => "↑/↓ to navigate · enter to select · esc to quit",
    }
}
pub fn draw(f: &mut Frame, s: &Setup, t: Theme) {
    let area = f.area();
    if area.width < 60 || area.height < 20 {
        f.render_widget(
            Paragraph::new("Enlarge terminal to 60×20. Ctrl-C exits."),
            area,
        );
        return;
    }
    let pad = if area.width >= 90 { 4 } else { 1 };
    let inner = Rect::new(
        area.x + pad,
        area.y + 1,
        area.width.saturating_sub(pad * 2),
        area.height.saturating_sub(2),
    );
    let regions = Layout::vertical([
        Constraint::Length(1),
        Constraint::Min(1),
        Constraint::Length(2),
    ])
    .split(inner);
    f.render_widget(
        Paragraph::new(t.text(setup_banner(s).unwrap_or(""), Tone::Warning)),
        regions[0],
    );
    let content_width = regions[1].width as usize;
    let content_height = regions[1].height as usize;
    let mut lines = content(s, t, content_width, false);
    let wrapped = |lines: &[Line<'static>]| -> usize {
        lines
            .iter()
            .map(|l| l.width().max(1).div_ceil(content_width))
            .sum()
    };
    let mut total = wrapped(&lines);
    // A short terminal keeps the first screen's checks and choices, not its crow: on 80×24 a refused check pushed
    // the welcome block off the top (issue #2). The block goes first, then the body scrolls as before.
    if s.step == Step::Welcome && total > content_height {
        lines = content(s, t, content_width, true);
        total = wrapped(&lines);
    }
    let mut scroll = 0;
    // On small terminals keep the active input visible rather than the banner.
    if s.step == Step::Speech {
        let target = (13 + s.selection * 5).min(total);
        scroll = target
            .saturating_sub(content_height)
            .min(u16::MAX as usize) as u16;
    } else if s.step == Step::NotificationsInstant
        && s.instant == InstantStage::Guide
        && s.key_input.value().is_empty()
    {
        // A short terminal shows the console steps first; the field once something is in it.
        scroll = 0;
    } else if total > content_height {
        scroll = (total - content_height).min(u16::MAX as usize) as u16;
    }
    f.render_widget(
        Paragraph::new(lines)
            .wrap(Wrap { trim: false })
            .scroll((scroll, 0)),
        regions[1],
    );
    let hint = if t.ascii {
        hints(s).replace("↑/↓", "up/down")
    } else {
        hints(s).to_string()
    };
    f.render_widget(
        Paragraph::new(t.text(hint, Tone::Dim)).wrap(Wrap { trim: false }),
        regions[2],
    );
}
#[cfg(test)]
mod tests {
    use super::*;
    use crate::setup::Scenario;
    use ratatui::{backend::TestBackend, Terminal};
    #[test]
    fn the_local_check_lists_each_requirement_and_what_install_downloads() {
        let out = render(Step::SpeechLocal, 120, 40);
        assert!(out.contains("This computer can run local speech (16 GB memory, 8 cores)."), "{out}");
        // one choice per model with its dots and size; nothing is installed in the fixture
        assert!(out.contains("Use small · Balanced"), "{out}");
        assert!(out.contains("speed ●●●●○  accuracy ●●●○○  · 490 MB download"), "{out}");
        assert!(out.contains("Use large-v3-turbo · Most accurate"), "{out}");
        assert!(out.contains("Nothing is downloaded until you choose Save and install."), "{out}");
        let out = render(Step::SpeechSource, 100, 30);
        assert!(out.contains("On this computer (karga-whisper)") && out.contains("Your own speech API"), "{out}");
    }
    fn render(step: Step, w: u16, h: u16) -> String {
        render_selected(step, 0, w, h)
    }
    fn render_setup(s: &Setup, w: u16, h: u16) -> String {
        let mut terminal = Terminal::new(TestBackend::new(w, h)).unwrap();
        terminal.draw(|f| draw(f, s, Theme { color: true, ascii: false })).unwrap();
        let buffer = terminal.backend().buffer().clone();
        (0..buffer.area.height)
            .map(|y| (0..buffer.area.width).map(|x| buffer[(x, y)].symbol().to_string()).collect::<String>())
            .collect::<Vec<_>>()
            .join("\n")
    }
    #[test]
    fn the_installed_model_reads_keep_and_the_other_reads_switch_with_its_download() {
        let mut s = Setup::preview(Scenario::Ready);
        s.step = Step::SpeechLocal;
        s.system = Some(crate::dictation::local::SystemReport::fixture());
        s.speech_local = true;
        s.speech_set = true;
        s.local_model = "small".into();
        s.downloaded = vec!["small".into()];
        let out = render_setup(&s, 120, 30);
        assert!(out.contains("Keep small · Balanced"), "{out}");
        assert!(out.contains("· installed"), "{out}");
        assert!(out.contains("Switch to large-v3-turbo · Most accurate"), "{out}");
        assert!(out.contains("1620 MB download"), "{out}");
    }

    #[test]
    fn a_refused_check_on_an_80x24_terminal_keeps_its_title_and_choices_instead_of_the_crow() {
        // issue #2: the panel's length pushed the welcome block, and with it the title, off the top of a 24-row terminal
        let out = render_setup(&Setup::preview(Scenario::HermesAuth), 80, 24);
        assert!(out.contains("Let's get started."), "{out}");
        assert!(out.contains("Hermes rejected the connection"), "{out}");
        assert!(out.contains("Check again") && out.contains("Quit preview"), "{out}");
        assert!(
            !out.contains('█'),
            "the crow gives its rows to the panel on a short terminal\n{out}"
        );
        // the frame's size keeps everything, the crow included
        let roomy = render_setup(&Setup::preview(Scenario::HermesAuth), 120, 40);
        assert!(roomy.contains('█') && roomy.contains("Let's get started."), "{roomy}");
    }
    fn render_selected(step: Step, selection: usize, w: u16, h: u16) -> String {
        let mut terminal = Terminal::new(TestBackend::new(w, h)).unwrap();
        let mut s = Setup::preview(Scenario::Ready);
        s.step = step;
        s.selection = selection;
        terminal
            .draw(|f| {
                draw(
                    f,
                    &s,
                    Theme {
                        color: true,
                        ascii: false,
                    },
                )
            })
            .unwrap();
        let b = terminal.backend().buffer();
        (0..h)
            .map(|y| {
                (0..w)
                    .map(|x| b[(x, y)].symbol())
                    .collect::<String>()
                    .trim_end()
                    .to_string()
            })
            .collect::<Vec<_>>()
            .join("\n")
    }
    #[test]
    fn every_screen_renders_at_supported_sizes() {
        for (w, h) in [(100, 36), (80, 24), (60, 20), (24, 8), (10, 4)] {
            for step in [
                Step::Welcome,
                Step::Resume,
                Step::Existing,
                Step::Modules,
                Step::Profile,
                Step::NewProfile,
                Step::Network,
                Step::Speech,
                Step::Cleanup,
                Step::Notifications,
                Step::NotificationsTime,
                Step::NotificationsInstant,
                Step::NotificationsManage,
                Step::NotificationsRemove,
                Step::NotificationsPhone,
                Step::NotificationsTest,
                Step::NotificationsInterval,
                Step::Review,
                Step::Quit,
            ] {
                let out = render(step, w, h);
                assert!(!out.is_empty());
            }
        }
    }
    #[test]
    fn preview_is_always_labelled() {
        for step in [Step::Welcome, Step::Speech, Step::Review] {
            assert!(render(step, 100, 36).contains("PREVIEW"));
        }
    }
    #[test]
    fn module_screen_matches_fixture_snapshot() {
        // As the screen opens: Continue setup has the focus.
        let out = render_selected(Step::Modules, MODULE_CONTINUE, 80, 24);
        let snapshot = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("tests/snapshots/modules-80x24.txt");
        if std::env::var_os("UPDATE_KARGA_SNAPSHOTS").is_some() {
            std::fs::write(&snapshot, format!("{}\n", out.trim_end())).unwrap();
        }
        assert_eq!(
            out.trim_end(),
            std::fs::read_to_string(snapshot).unwrap().trim_end()
        );
    }
    #[test]
    fn live_setup_has_no_mode_banner_and_sandbox_keeps_its_label() {
        let mut live = Setup::preview(Scenario::Ready);
        live.live = true;
        assert_eq!(setup_banner(&live), None);
        assert_eq!(review_installation(&live), "services start on confirm");
        let mut sandbox = Setup::preview(Scenario::Ready);
        sandbox.persistent = true;
        assert!(setup_banner(&sandbox).unwrap().contains("no services"));
        assert_eq!(review_installation(&sandbox), "not performed");
    }
    #[test]
    fn a_second_identity_is_told_that_nothing_is_installed() {
        // KARGA_HOME is not set while tests run, so the rule is checked through its
        // inputs; the live run of 2026-11-27 saw the wording itself (K67).
        assert_eq!(
            installation_line(true, true),
            "nothing installed · started with karga run"
        );
        assert_eq!(installation_line(true, false), "services start on confirm");
        assert_eq!(installation_line(false, true), "not performed");
        assert_eq!(save_label(true), "Save");
        assert_eq!(save_label(false), "Save and install");
        assert_eq!(kept_when(true), "when you choose Save");
        assert_eq!(kept_when(false), "when you confirm installation");
        let daily: Vec<_> = uninstall_explained(false).into_iter().map(|(t, _)| t).collect();
        assert_eq!(daily[0], "Stops and removes the Karga server and dashboard services.");
        assert!(daily[2].contains("stay in ~/.local/bin"), "{daily:?}");
        let identity: Vec<_> = uninstall_explained(true).into_iter().map(|(t, _)| t).collect();
        assert_eq!(identity[0], "This identity runs no services. Nothing is stopped.");
        assert!(identity[2].contains("Nothing outside this identity's folder"), "{identity:?}");
    }
    #[test]
    fn no_install_success_is_faked() {
        let out = render(Step::Review, 100, 36);
        assert!(out.contains("not performed"));
        assert!(!out.contains("Karga is running"));
    }
    #[test]
    fn active_field_is_visible_when_narrow() {
        for (i, label) in ["Server URL", "Model", "API key"].iter().enumerate() {
            let out = render_selected(Step::Speech, i, 60, 20);
            assert!(out.contains(label), "missing active label {label}");
            assert!(out.contains('█'), "missing active cursor {label}");
        }
    }
    /// The screens' text, as one string, for a form in any state.
    fn text_of(s: &Setup) -> String {
        content(s, Theme { color: false, ascii: true }, 80, false)
            .iter()
            .map(|line| line.to_string())
            .collect::<Vec<_>>()
            .join("\n")
    }

    #[test]
    fn modules_shows_notifications_with_its_state_and_continue_apart() {
        let mut s = Setup::preview(Scenario::Ready);
        s.step = Step::Modules;
        let out = text_of(&s);
        for needle in [
            "Notifications",
            "optional · off",
            "Continue setup",
            "Choose instant delivery or a background check interval.",
            "Off runs no notification service. Replies still sync when you open Karga.",
        ] {
            assert!(out.contains(needle), "Modules is missing {needle:?}");
        }
        s.notifications.mode = crate::config::NotificationMode::Time;
        s.notifications.interval_minutes = 30;
        assert!(text_of(&s).contains("time-based · about every 30 minutes"));
    }

    /// One line of a rendered screen, without the left padding.
    fn row<'a>(out: &'a str, label: &str) -> &'a str {
        out.lines()
            .map(str::trim_start)
            .find(|line| line.contains(label))
            .unwrap_or_else(|| panic!("no row with {label}:\n{out}"))
    }

    #[test]
    fn the_caret_on_modules_reaches_each_row_and_the_rows_share_one_style() {
        for (focused, label) in [
            (MODULE_DICTATION, "Dictation"),
            (MODULE_NOTIFICATIONS, "Notifications"),
            (MODULE_CONTINUE, "Continue setup"),
        ] {
            let out = render_selected(Step::Modules, focused, 80, 24);
            assert!(
                row(&out, label).starts_with("❯ "),
                "the caret is not on {label} with selection {focused}:\n{out}"
            );
            assert_eq!(
                out.lines().filter(|line| line.contains('❯')).count(),
                1,
                "one caret on the screen:\n{out}"
            );
        }
        // Unfocused, every module row is a checkbox with its tag in one column.
        let out = render_selected(Step::Modules, MODULE_CONTINUE, 80, 24);
        assert!(row(&out, "Core bridge").starts_with("■ Core bridge"));
        assert!(row(&out, "Dictation").starts_with("■ Dictation"));
        assert!(row(&out, "Notifications").starts_with("□ Notifications"));
        // A character column: `find` counts bytes, and ■ is three of them.
        let column = |label: &str, tag: &str| {
            let line = row(&out, label);
            let at = line
                .find(tag)
                .unwrap_or_else(|| panic!("{label} has no tag {tag}:\n{out}"));
            line[..at].chars().count()
        };
        assert_eq!(
            (
                column("Core bridge", "required"),
                column("Dictation", "recommended"),
                column("Notifications", "optional"),
            ),
            (25, 25, 25)
        );
    }

    #[test]
    fn a_chosen_mode_shows_notifications_on() {
        let mut s = Setup::preview(Scenario::Ready);
        s.step = Step::Modules;
        s.selection = MODULE_NOTIFICATIONS;
        s.notifications.mode = crate::config::NotificationMode::Time;
        s.notifications.interval_minutes = 30;
        let out = render_form(&s, 80, 24);
        let line = row(&out, "Notifications");
        assert!(
            line.starts_with("❯ ■ Notifications") && line.contains("time-based · about every 30 minutes"),
            "{out}"
        );
        // The line for Off goes with the mode.
        assert!(!out.contains("Off runs no notification service"));
    }

    #[test]
    fn notification_screens_use_the_handoff_words() {
        let mut s = Setup::preview(Scenario::Ready);
        let screens: [(Step, &[&str]); 2] = [
            (
                Step::Notifications,
                &[
                    "How should Karga notify you?",
                    "Instant notifications",
                    "Time-based notifications",
                    "No Firebase needed.",
                    "No notification service. Replies still sync when you open Karga.",
                ],
            ),
            (
                Step::NotificationsTime,
                &[
                    "How often should your phone check for replies?",
                    "Every 15 minutes",
                    "Every 30 minutes",
                    "Every hour",
                    "Android may delay background checks. Replies still sync when you open Karga.",
                ],
            ),
        ];
        for (step, needles) in screens {
            s.step = step;
            s.selection = usize::MAX;
            let out = text_of(&s);
            for needle in needles {
                assert!(out.contains(needle), "{step:?} is missing {needle:?}");
            }
        }
        s.step = Step::Notifications;
        s.confirm_off = true;
        let out = text_of(&s);
        assert!(out.contains("Turn notifications off?"));
        assert!(out.contains("Keep the current mode"));
    }

    #[test]
    fn the_instant_guide_never_shows_what_was_pasted() {
        let mut s = Setup::preview(Scenario::Ready);
        s.step = Step::NotificationsInstant;
        s.instant = InstantStage::Guide;
        s.key_input.insert(r#"{"private_key":"PASTED-SECRET-PEM"}"#);
        let out = text_of(&s);
        for needle in ["Instant notifications · step 2 of 2", "Where is the key file?", "com.karga.android"] {
            assert!(out.contains(needle), "the guide is missing {needle:?}");
        }
        assert!(out.contains("•••••"), "the masked field is not drawn");
        assert!(!out.contains("PASTED-SECRET-PEM"), "the key was echoed");
        s.instant = InstantStage::Checking;
        let out = text_of(&s);
        assert!(out.contains("Checking the key with Google…"));
        assert!(out.contains("Karga hasn't sent a notification."));
        assert!(!out.contains('•'), "nothing of the key is shown while checking");
        s.instant = InstantStage::Verified;
        s.key_project = "karga-1234".into();
        let out = text_of(&s);
        assert!(out.contains("Key verified · project karga-1234"));
        assert!(out.contains("Preview: the key was not checked with Google."));
    }

    #[test]
    fn every_refusal_has_its_screen_and_a_project_change_asks() {
        let mut s = Setup::preview(Scenario::Ready);
        s.step = Step::NotificationsInstant;
        let screens = [
            (Refusal::FileNotFound, "That file was not found"),
            (Refusal::NotAKeyFile, "That is not a Firebase key file"),
            (Refusal::KeyRejected, "Google did not accept this key"),
            (
                Refusal::MessagingDisabled,
                "Messaging is not switched on for this project",
            ),
            (Refusal::Unreachable, "Karga could not reach Google"),
            (
                Refusal::ManagementDisabled,
                "This project does not let Karga read its settings",
            ),
            (
                Refusal::AppNotRegistered,
                "The Karga app is not registered with this project",
            ),
        ];
        for (refusal, title) in screens {
            s.instant = InstantStage::Refused(refusal);
            let out = text_of(&s);
            assert!(out.contains(title), "{refusal:?} has no screen");
            assert!(out.contains("key not saved"));
            assert!(out.contains("Next: "));
        }
        s.instant = InstantStage::Refused(Refusal::Unreachable);
        assert!(text_of(&s).contains("Try again"));
        s.instant = InstantStage::Refused(Refusal::KeyRejected);
        assert!(text_of(&s).contains("Back to the guide"));
        s.instant = InstantStage::ProjectChange;
        s.committed_project = Some("karga-1234".into());
        s.key_project = "other-9876".into();
        let out = text_of(&s);
        for needle in [
            "Replace with a different Firebase project?",
            "karga-1234",
            "other-9876",
            "Paired phones must register for notifications with the new project.",
            "Keep current key",
            "Verify and replace",
        ] {
            assert!(out.contains(needle), "the project change is missing {needle:?}");
        }
    }

    #[test]
    fn the_review_names_the_mode_in_the_handoff_words() {
        let mut s = Setup::preview(Scenario::Ready);
        s.step = Step::Review;
        let out = text_of(&s);
        assert!(out.contains("off · no notification service"));
        assert!(out.contains("Choose a mode later: karga setup › Manage notifications."));
        s.notifications.mode = crate::config::NotificationMode::Time;
        s.notifications.interval_minutes = 60;
        assert!(text_of(&s).contains("time-based · about every 60 minutes"));
        s.notifications.mode = crate::config::NotificationMode::Instant;
        s.key_project = "karga-1234".into();
        s.key_verified = true;
        let out = text_of(&s);
        assert!(out.contains("instant · project karga-1234 (key verified)"));
        assert!(out.contains("Instant delivery needs a paired phone with notifications allowed."));
    }
    /// Renders a form in any state, as the terminal would show it.
    fn render_form(s: &Setup, w: u16, h: u16) -> String {
        let mut terminal = Terminal::new(TestBackend::new(w, h)).unwrap();
        terminal
            .draw(|f| {
                draw(
                    f,
                    s,
                    Theme {
                        color: true,
                        ascii: false,
                    },
                )
            })
            .unwrap();
        let buf = terminal.backend().buffer();
        (0..h)
            .map(|y| {
                (0..w)
                    .map(|x| buf[(x, y)].symbol())
                    .collect::<String>()
                    .trim_end()
                    .to_string()
            })
            .collect::<Vec<_>>()
            .join("\n")
    }

    #[test]
    fn a_short_terminal_shows_the_steps_first_and_the_field_once_something_is_pasted() {
        let mut s = Setup::preview(Scenario::Ready);
        s.step = Step::NotificationsInstant;
        s.instant = InstantStage::Guide;
        let empty = render_form(&s, 80, 24);
        for needle in ["Instant notifications · step 2 of 2", "1. Create a Firebase project"] {
            assert!(empty.contains(needle), "at 24 rows {needle:?} is cut off:\n{empty}");
        }
        s.key_input.insert(r#"{"private_key":"PASTED-SECRET-PEM"}"#);
        let typed = render_form(&s, 80, 24);
        assert!(typed.contains("Check the key"), "at 24 rows the action is cut off:\n{typed}");
        assert!(typed.contains('•'), "at 24 rows the field is cut off:\n{typed}");
        assert!(!typed.contains("PASTED-SECRET-PEM"));
        // A taller terminal shows the whole screen at once.
        let all = render_form(&s, 80, 40);
        for needle in [
            "Instant notifications · step 2 of 2",
            "1. Create a Firebase project",
            "Where is the key file?",
            "Pasted JSON is hidden",
            "Check the key",
        ] {
            assert!(all.contains(needle), "at 40 rows {needle:?} is missing:\n{all}");
        }
        // No row of the console box wraps into a lone full stop.
        assert!(
            !all.lines().any(|line| line.trim() == "."),
            "a line of the box wrapped badly:\n{all}"
        );
    }

    #[test]
    fn modules_marks_instant_without_a_checked_key_as_needing_attention() {
        let mut s = Setup::preview(Scenario::Ready);
        s.step = Step::Modules;
        s.notifications.mode = crate::config::NotificationMode::Instant;
        let out = text_of(&s);
        assert!(out.contains("instant · needs attention"), "{out}");
        s.key_verified = true;
        s.key_project = "karga-1234".into();
        assert!(text_of(&s).contains("instant · project karga-1234"));
    }

    /// The rerun screen for a server committed with `mode`, with one phone.
    fn managing(mode: NotificationMode, ready: bool) -> Setup {
        let mut s = Setup::live();
        s.committed = crate::settings::NotificationsChoice {
            mode,
            interval_minutes: 30,
        };
        s.committed_project = Some("karga-1234".into());
        s.key_project = "karga-1234".into();
        s.notifications = s.committed;
        s.instant_ready = ready;
        s.phones = vec![("Pixel 9".into(), "fp-1".into())];
        s.test_phone = "Pixel 9".into();
        s.step = Step::NotificationsManage;
        s
    }
    fn shows(s: &Setup, words: &[&str]) {
        let screen = text_of(s);
        for words in words {
            assert!(screen.contains(words), "missing {words:?} in\n{screen}");
        }
    }

    #[test]
    fn manage_notifications_uses_the_frames_words() {
        shows(
            &managing(NotificationMode::Instant, true),
            &[
                "Instant notifications",
                "Ready · project karga-1234",
                "Change notification mode",
                "Send a test notification to a paired phone",
                "Replace the key",
                "Remove the key",
                "Instant delivery uses this Firebase project.",
            ],
        );
        assert!(!text_of(&managing(NotificationMode::Instant, true)).contains("Check the current key"));
        shows(
            &managing(NotificationMode::Instant, false),
            &[
                "Needs attention · project karga-1234",
                "Check the current key",
                "You can test a phone after the key works again.",
            ],
        );
        assert!(!text_of(&managing(NotificationMode::Instant, false)).contains("paired phone"));
        // F22.03: with no phone the test is named, dimmed, with its reason.
        let mut no_phone = managing(NotificationMode::Instant, true);
        no_phone.phones.clear();
        shows(&no_phone, &["Pair a phone and allow notifications first"]);
        assert!(!text_of(&no_phone).contains("Send a test notification"));
        shows(
            &managing(NotificationMode::Time, false),
            &[
                "Time-based notifications",
                "Check interval · 30 minutes",
                "Change check interval",
                "Change notification mode",
                "Replies sync when you open Karga, even between checks.",
            ],
        );
        for (step, words) in [
            (Step::NotificationsRemove, "Remove the Firebase key?"),
            (Step::NotificationsPhone, "Which phone should get the test?"),
            (Step::NotificationsTest, "Check the selected phone"),
            (Step::NotificationsInterval, "Check interval selected · 30 minutes"),
        ] {
            let mut s = managing(NotificationMode::Instant, true);
            s.step = step;
            shows(&s, &[words]);
        }
        let mut s = managing(NotificationMode::Instant, true);
        s.step = Step::NotificationsRemove;
        shows(&s, &["Project", "karga-1234", "Keep key", "Remove key"]);
        let mut s = managing(NotificationMode::Instant, true);
        s.step = Step::NotificationsPhone;
        shows(&s, &["Pixel 9", "This sends a wake-up signal only."]);
    }

    #[test]
    fn the_test_screen_names_each_answer_and_never_promises_delivery() {
        for (outcome, words) in [
            (TestOutcome::Accepted, "Google accepted the test for Pixel 9"),
            (TestOutcome::NotRegistered, "This phone is not registered for notifications"),
            (TestOutcome::Rejected, "Google refused the key"),
            (TestOutcome::Unreachable, "Karga could not reach Google"),
            (TestOutcome::DryRun, "Nothing was sent."),
            (TestOutcome::NotReady, "Instant notifications are not ready on this server"),
            (TestOutcome::Off, "Notifications are off on this server"),
            (TestOutcome::Failed, "The test could not be sent"),
        ] {
            let mut s = managing(NotificationMode::Instant, true);
            s.step = Step::NotificationsTest;
            s.test_outcome = Some(outcome);
            shows(&s, &[words]);
            assert!(
                !text_of(&s).contains("delivered"),
                "{outcome:?}: Google taking the test is not delivery"
            );
        }
        let mut s = managing(NotificationMode::Instant, true);
        s.step = Step::NotificationsTest;
        shows(&s, &["Sending a test notification to Pixel 9"]);
        s.test_fixture = true;
        shows(&s, &["Preview: nothing was sent."]);
    }

    #[test]
    fn every_management_screen_shows_its_whole_text_on_twenty_four_rows() {
        use crate::config::NotificationMode::{Instant, Time};
        // The frame pads every row, and wraps long sentences: compare words.
        let flat = |s: &Setup| {
            render_form(s, 80, 24)
                .split_whitespace()
                .collect::<Vec<_>>()
                .join(" ")
        };
        // (state, the last line of the screen): cut off first when a screen is too tall.
        for (s, last) in [
            (managing(Instant, true), "change the notification mode."),
            (managing(Instant, false), "after the key works again."),
            (managing(Time, false), "even between checks."),
        ] {
            let screen = flat(&s);
            assert!(screen.contains(last), "80x24 cut off {last:?}:\n{screen}");
            assert!(screen.contains("Instant notifications") || screen.contains("Time-based notifications"));
        }
        for (step, last) in [
            (Step::NotificationsRemove, "Remove key"),
            (Step::NotificationsPhone, "wake-up signal only."),
            (Step::NotificationsTest, "appears on the phone."),
            (Step::NotificationsInterval, "Android may delay checks."),
        ] {
            let mut s = managing(Instant, true);
            s.step = step;
            if step == Step::NotificationsTest {
                s.test_outcome = Some(TestOutcome::Accepted);
            }
            let screen = flat(&s);
            assert!(screen.contains(last), "{step:?} at 80x24 cut off {last:?}:\n{screen}");
        }
    }

    #[test]
    fn on_a_rerun_the_committed_key_of_a_ready_server_reads_as_verified_and_no_other_does() {
        // A rerun for something else, on a server whose Instant key works: the key
        // was checked when it was installed, so the row and the review say so.
        let mut s = managing(NotificationMode::Instant, true);
        s.manage = false;
        s.step = Step::Modules;
        let row = text_of(&s);
        assert!(row.contains("instant · project karga-1234"), "{row}");
        assert!(!row.contains("needs attention"), "{row}");
        s.step = Step::Review;
        shows(&s, &["instant · project karga-1234 (key verified)"]);
        // The key no longer passes: the server itself says so.
        let mut s = managing(NotificationMode::Instant, false);
        s.step = Step::Review;
        shows(&s, &["instant · needs attention"]);
        // A key checked in this session needs no server state behind it.
        let mut s = managing(NotificationMode::Instant, false);
        s.key_verified = true;
        s.step = Step::Modules;
        assert!(text_of(&s).contains("instant · project karga-1234"));
        // The fixture answer of a preview is never a verified key.
        let mut s = Setup::preview(Scenario::Ready);
        s.notifications.mode = NotificationMode::Instant;
        s.key_project = "karga-1234".into();
        s.step = Step::Review;
        shows(&s, &["instant · needs attention"]);
    }
    #[test]
    fn a_refused_check_shows_what_happened_what_to_do_and_the_context() {
        let s = Setup::preview(Scenario::HermesAuth);
        for (w, h) in [(100, 36), (80, 24)] {
            let out = render_setup(&s, w, h);
            // The panel's rows as one text, however they are wrapped at this width.
            let rows: Vec<&str> = out.lines().map(str::trim_start).collect();
            let from = rows
                .iter()
                .position(|row| row.starts_with("╭─ preflight"))
                .unwrap_or(0);
            let panel = rows[from + 1..]
                .iter()
                .take_while(|row| row.starts_with("│"))
                .map(|row| {
                    row.strip_prefix('│')
                        .unwrap_or(row)
                        .trim_end()
                        .trim_end_matches('│')
                        .trim()
                })
                .collect::<Vec<_>>()
                .join(" ");
            let version = crate::version::describe();
            assert_eq!(
                panel,
                format!(
                    "✕ Hermes rejected the connection Profile list: Hermes' API at 127.0.0.1:8823 answered HTTP 401 to the gateway's ticket. Another Hermes process may be listening there. Restart Hermes yourself, then check again. Karga {version} · Hermes 0.23.4 · gateway ready (systemd)"
                ),
                "{w}x{h}\n{out}"
            );
            // Both choices stay on the screen, under the rows.
            let choices = rows.iter().any(|row| row.contains("Check again"))
                && rows.iter().any(|row| row.contains("Quit preview"));
            assert!(choices, "{w}x{h}\n{out}");
        }
    }
}
