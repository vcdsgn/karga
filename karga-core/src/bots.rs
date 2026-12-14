//! The bots this server offers a paired phone (karga-dev #9, #14, #20): every Hermes profile of the machine, as
//! Hermes' gateway lists them, the default bot first.
//!
//! A bot is a Hermes profile. The default bot is the profile `karga setup` saved (K68), and a phone reaches it
//! as it always did. Every other profile on the machine is a bot too, with nothing to set up and no config line to
//! find: D1 (2026-12-10, karga-dev #9), restated by V on 2026-12-14 (karga-dev #20, decision A; BRIEF K80) after
//! K79 had made every bot but the default opt-in, by a line in the config. A config that still carries that line
//! (`bots`) loads as before; the line changes nothing.
//!
//! Which profiles Hermes lists, and whether its gateway serves each, is Hermes' own word, asked over the gateway's
//! control socket the way `karga setup` asks it ([`crate::hermes::Gateway::profiles`]). Karga probes nothing of
//! its own:
//!
//! - listed and served: the bot answers.
//! - listed, not served: "not running" to the phone (DESIGN.md §3, F41). Its frames still reach Hermes, which
//!   refuses them itself (`profile_mismatch`, or `runtime_draining` while it starts), so the phone always has
//!   Hermes' answer and never a verdict of Karga's that went stale.
//! - no longer listed: the bot has left the server. It leaves `/health` and the roster the phone reads, and
//!   the guard refuses its frames.
//!
//! A gateway that does not answer changes nothing: the bots stay as last learned. Before it has answered for the
//! first time only the default bot is offered, since the others are known by its answer alone.

use serde_json::{json, Value};
use std::sync::Arc;
use tokio::sync::watch;

/// One bot: a Hermes profile, and whether the gateway serves it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Bot {
    pub name: String,
    pub served: bool,
}

/// The bots a server offers, in the order the phone lists them: the default bot first, then every other profile
/// as Hermes lists it. Never empty.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Bots {
    bots: Vec<Bot>,
}

impl Bots {
    /// The default bot alone: before the gateway has answered (`Roster::new`), and on a machine that has no
    /// other profile.
    pub fn one(default: &str) -> Self {
        Self {
            bots: vec![Bot {
                name: default.to_owned(),
                served: true,
            }],
        }
    }

    /// From what Hermes answered: the default bot, then every profile it lists, in its order, with whether the
    /// gateway serves each. A profile that left Hermes' list is left out.
    pub fn learned(default: &str, listed: &[(String, bool)]) -> Self {
        let mut bots = vec![Bot {
            name: default.to_owned(),
            served: true,
        }];
        for (name, served) in listed {
            // The default bot is named once, first, and is always served: the dashboard runs in it.
            if name == default {
                continue;
            }
            bots.push(Bot {
                name: name.clone(),
                served: *served,
            });
        }
        Self { bots }
    }

    /// The profile `karga setup` saved: the bot a frame that names none goes to.
    pub fn default_bot(&self) -> &str {
        &self.bots[0].name
    }

    /// Every bot, the default bot first.
    pub fn all(&self) -> &[Bot] {
        &self.bots
    }

    /// Whether `name` is a bot of this server.
    pub fn offers(&self, name: &str) -> bool {
        self.bots.iter().any(|bot| bot.name == name)
    }

    /// The `profiles` array of `/health`: each bot's name and whether the gateway serves it.
    pub fn health(&self) -> Vec<Value> {
        self.bots
            .iter()
            .map(|bot| json!({"name": bot.name, "served": bot.served}))
            .collect()
    }
}

/// The bots a server offers right now, shared by the guard on every phone socket, `/health` and the wake
/// watcher. Swapped whole when Hermes answers; read per frame.
#[derive(Debug)]
pub struct Roster {
    /// The default bot, the first of the list: what the config says for this process (a change to it is a restart).
    default: String,
    bots: watch::Sender<Arc<Bots>>,
}

impl Roster {
    /// From the config. The default bot alone is offered until the gateway answers (`learn`).
    pub fn new(default: &str) -> Arc<Self> {
        Arc::new(Self {
            default: default.to_owned(),
            bots: watch::channel(Arc::new(Bots::one(default))).0,
        })
    }

    /// The bots as last learned.
    pub fn get(&self) -> Arc<Bots> {
        let bots = self.bots.borrow();
        Arc::clone(&*bots)
    }

    /// A receiver that changes when the bots do.
    pub fn subscribe(&self) -> watch::Receiver<Arc<Bots>> {
        self.bots.subscribe()
    }

    /// Takes what Hermes answered: each listed profile's name and whether the gateway serves it
    /// (`Bots::learned`). True when the bots changed.
    pub fn learn(&self, listed: &[(String, bool)]) -> bool {
        let learned = Bots::learned(&self.default, listed);
        self.bots.send_if_modified(|current| {
            if **current != learned {
                *current = Arc::new(learned);
                true
            } else {
                false
            }
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn names(bots: &Bots) -> Vec<&str> {
        bots.all().iter().map(|bot| bot.name.as_str()).collect()
    }

    /// What the gateway answered: a profile's name, and whether it serves it.
    fn learned(listed: &[(&str, bool)]) -> Vec<(String, bool)> {
        listed
            .iter()
            .map(|&(name, served)| (name.to_owned(), served))
            .collect()
    }

    #[test]
    fn before_the_gateway_answers_only_the_default_bot_is_offered() {
        let bots = Bots::one("karga");
        assert_eq!(names(&bots), ["karga"]);
        assert_eq!(bots.default_bot(), "karga");
        assert!(bots.offers("karga"));
        assert!(!bots.offers("default"));
        assert_eq!(bots.health(), [json!({"name": "karga", "served": true})]);
    }

    /// D1 (karga-dev #9, #20, V's decision A of 2026-12-14): every profile the machine has is a bot, with no config
    /// line to find.
    #[test]
    fn every_profile_hermes_lists_is_a_bot_the_default_bot_first() {
        let listed = learned(&[
            ("default", true),
            ("karga", true),
            ("lab", false),
            ("maintainer", true),
            ("ops", true),
        ]);
        let bots = Bots::learned("karga", &listed);
        // Hermes' order, not the alphabet's; a profile the gateway does not serve is listed and not served (F41)
        assert_eq!(
            names(&bots),
            ["karga", "default", "lab", "maintainer", "ops"]
        );
        assert_eq!(
            bots.health(),
            [
                json!({"name": "karga", "served": true}),
                json!({"name": "default", "served": true}),
                json!({"name": "lab", "served": false}),
                json!({"name": "maintainer", "served": true}),
                json!({"name": "ops", "served": true}),
            ]
        );
        assert!(
            bots.offers("lab") && bots.offers("maintainer") && bots.offers("default"),
            "nothing on the machine is left out"
        );
        assert!(!bots.offers("gone"), "not listed: not on the machine");
    }

    #[test]
    fn the_default_bot_in_the_list_is_named_once_and_is_always_served() {
        // The gateway does not serve the default bot's profile for its own reasons: the dashboard runs in it anyway.
        let listed = learned(&[("karga", false), ("ops", true)]);
        let bots = Bots::learned("karga", &listed);
        assert_eq!(names(&bots), ["karga", "ops"]);
        assert!(bots.all()[0].served);
    }

    #[test]
    fn a_machine_with_one_profile_offers_one_bot() {
        let bots = Bots::learned("default", &learned(&[("default", true)]));
        assert_eq!(names(&bots), ["default"]);
        let other = Bots::learned("karga", &learned(&[("default", true)]));
        assert_eq!(names(&other), ["karga", "default"]);
    }

    #[test]
    fn the_roster_changes_only_when_the_bots_do() {
        let roster = Roster::new("karga");
        assert_eq!(
            names(&roster.get()),
            ["karga"],
            "the gateway has not answered yet"
        );
        assert!(
            roster.learn(&learned(&[("default", true), ("ops", true)])),
            "the gateway's first answer"
        );
        assert_eq!(
            roster.get().health(),
            [
                json!({"name": "karga", "served": true}),
                json!({"name": "default", "served": true}),
                json!({"name": "ops", "served": true}),
            ]
        );
        let rx = roster.subscribe();
        assert!(
            !roster.learn(&learned(&[("default", true), ("ops", true)])),
            "the same answer again"
        );
        assert!(
            !rx.has_changed().unwrap(),
            "an unchanged answer wakes nobody"
        );
        // a profile added on the machine is offered without a restart of karga-core (in the gateway's order)
        assert!(roster.learn(&learned(&[
            ("default", true),
            ("lab", false),
            ("ops", true)
        ])));
        assert_eq!(
            roster.get().health()[2],
            json!({"name": "lab", "served": false})
        );
        assert!(rx.has_changed().unwrap());
        // and one removed on the machine leaves the server
        assert!(roster.learn(&learned(&[("default", true)])));
        assert_eq!(names(&roster.get()), ["karga", "default"]);
    }

    /// A gateway that does not answer changes nothing: the bots stay as last learned.
    #[test]
    fn what_was_learned_stays_while_the_gateway_is_silent() {
        let roster = Roster::new("karga");
        roster.learn(&learned(&[("default", true), ("ops", true)]));
        // (`runtime::ask_bots` returns Err here and calls nothing: the roster is not touched)
        assert_eq!(names(&roster.get()), ["karga", "default", "ops"]);
    }
}
