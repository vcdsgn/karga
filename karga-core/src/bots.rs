//! The bots this server offers a paired phone (karga-dev #9 and #14): the default bot and the ones the config
//! names, as Hermes' gateway lists them.
//!
//! A bot is a Hermes profile. The default bot is the profile `karga setup` saved (K68), and a phone reaches it
//! as it always did. Every other bot is opt-in: the server's config names it (`bots`), and an install that names
//! none offers the default bot only, exactly as before bots existed.
//!
//! Which of the named bots Hermes still lists, and whether its gateway serves each, is Hermes' own word, asked
//! over the gateway's control socket the way `karga setup` asks it ([`crate::hermes::Gateway::profiles`]).
//! Karga probes nothing of its own:
//!
//! - listed and served: the bot answers.
//! - listed, not served: "not running" to the phone (DESIGN.md §3, F41). Its frames still reach Hermes, which
//!   refuses them itself (`profile_mismatch`, or `runtime_draining` while it starts), so the phone always has
//!   Hermes' answer and never a verdict of Karga's that went stale.
//! - no longer listed: the bot has left the server. It leaves `/health` and the roster the phone reads, and
//!   the guard refuses its frames.
//!
//! A gateway that does not answer changes nothing: the bots stay as last learned, and a named bot is offered
//! from the start (as not served) until the gateway says otherwise.

use serde_json::{json, Value};
use std::sync::Arc;
use tokio::sync::watch;

/// One bot: a Hermes profile, and whether the gateway serves it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Bot {
    pub name: String,
    pub served: bool,
}

/// The bots a server offers, in the order the phone lists them: the default bot first, then the named bots as
/// the config names them. Never empty.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Bots {
    bots: Vec<Bot>,
}

impl Bots {
    /// The default bot alone: a server that names no other (K68, as before bots).
    pub fn one(default: &str) -> Self {
        Self {
            bots: vec![Bot {
                name: default.to_owned(),
                served: true,
            }],
        }
    }

    /// From what Hermes answered: the default bot, then each named bot that Hermes lists, with whether the
    /// gateway serves it. A named bot Hermes does not list has left the server and is left out.
    pub fn learned(default: &str, named: &[String], listed: &[(String, bool)]) -> Self {
        let mut bots = vec![Bot {
            name: default.to_owned(),
            served: true,
        }];
        for name in named {
            // The default bot is named once, first; config validation refuses it in the list.
            if name == default {
                continue;
            }
            if let Some((_, served)) = listed.iter().find(|(listed, _)| listed == name) {
                bots.push(Bot {
                    name: name.clone(),
                    served: *served,
                });
            }
        }
        Self { bots }
    }

    /// From the config before Hermes has answered: the named bots, as not served until the gateway says.
    pub fn named(default: &str, named: &[String]) -> Self {
        let unknown: Vec<(String, bool)> = named.iter().map(|name| (name.clone(), false)).collect();
        Self::learned(default, named, &unknown)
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
    /// What the config says for this process (a change to either is a restart): the default bot and the bots
    /// named.
    default: String,
    named: Vec<String>,
    bots: watch::Sender<Arc<Bots>>,
}

impl Roster {
    /// From the config. The named bots are offered from the start, as not served, until the gateway answers.
    pub fn new(default: &str, named: &[String]) -> Arc<Self> {
        let bots = Bots::named(default, named);
        Arc::new(Self {
            default: default.to_owned(),
            named: named.to_vec(),
            bots: watch::channel(Arc::new(bots)).0,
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
        let learned = Bots::learned(&self.default, &self.named, listed);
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

    #[test]
    fn a_server_that_names_no_bot_offers_the_default_bot_alone() {
        let bots = Bots::named("karga", &[]);
        assert_eq!(names(&bots), ["karga"]);
        assert_eq!(bots.default_bot(), "karga");
        assert!(bots.offers("karga"));
        assert!(!bots.offers("default"));
        assert_eq!(bots.health(), [json!({"name": "karga", "served": true})]);
    }

    #[test]
    fn before_hermes_answers_the_named_bots_are_offered_and_not_served() {
        let named = vec!["ops".to_owned(), "lab".to_owned()];
        let bots = Bots::named("karga", &named);
        assert_eq!(
            bots.health(),
            [
                json!({"name": "karga", "served": true}),
                json!({"name": "ops", "served": false}),
                json!({"name": "lab", "served": false}),
            ]
        );
        assert!(
            bots.offers("ops") && bots.offers("lab"),
            "offered from the start: Hermes answers for them"
        );
    }

    #[test]
    fn hermes_answer_decides_which_named_bots_exist_and_which_are_served() {
        let named = vec!["ops".to_owned(), "lab".to_owned(), "gone".to_owned()];
        let listed = vec![
            ("default".to_owned(), true),
            ("karga".to_owned(), true),
            ("lab".to_owned(), false),
            ("maintainer".to_owned(), true),
            ("ops".to_owned(), true),
        ];
        let bots = Bots::learned("karga", &named, &listed);
        // the config's order, not Hermes'; a profile the config does not name is no bot, however served
        assert_eq!(names(&bots), ["karga", "ops", "lab"]);
        assert_eq!(
            bots.health(),
            [
                json!({"name": "karga", "served": true}),
                json!({"name": "ops", "served": true}),
                json!({"name": "lab", "served": false}),
            ]
        );
        assert!(!bots.offers("gone"), "no longer listed: it left the server");
        assert!(!bots.offers("maintainer") && !bots.offers("default"));
    }

    #[test]
    fn the_default_bot_in_the_list_is_named_once() {
        let listed = vec![("karga".to_owned(), true), ("ops".to_owned(), true)];
        let bots = Bots::learned("karga", &["karga".to_owned(), "ops".to_owned()], &listed);
        assert_eq!(names(&bots), ["karga", "ops"]);
        assert!(
            bots.all()[0].served,
            "the default bot is always served: the dashboard runs in it"
        );
    }

    /// What the gateway answered: a profile's name, and whether it serves it.
    fn learned(listed: &[(&str, bool)]) -> Vec<(String, bool)> {
        listed
            .iter()
            .map(|&(name, served)| (name.to_owned(), served))
            .collect()
    }

    #[test]
    fn the_roster_changes_only_when_the_bots_do() {
        let roster = Roster::new("karga", &["ops".to_owned()]);
        assert_eq!(names(&roster.get()), ["karga", "ops"]);
        let served = learned(&[("default", true), ("ops", true)]);
        assert!(roster.learn(&served), "the gateway's first answer");
        assert_eq!(roster.get().health()[1]["served"], true);
        assert!(!roster.learn(&served), "the same answer again");
        let rx = roster.subscribe();
        assert!(
            !rx.has_changed().unwrap(),
            "an unchanged answer wakes nobody"
        );
        assert!(roster.learn(&learned(&[("default", true)])));
        assert_eq!(
            names(&roster.get()),
            ["karga"],
            "the bot that left Hermes' list left the server"
        );
        assert!(rx.has_changed().unwrap());
    }

    #[test]
    fn a_roster_keeps_the_config_it_was_built_from() {
        // A named bot that left Hermes' list comes back when Hermes lists it again: the config still names it.
        let roster = Roster::new("karga", &["ops".to_owned()]);
        assert!(roster.learn(&learned(&[("default", true)])));
        assert_eq!(names(&roster.get()), ["karga"]);
        assert!(roster.learn(&learned(&[("default", true), ("ops", false)])));
        assert_eq!(
            roster.get().health(),
            [
                json!({"name": "karga", "served": true}),
                json!({"name": "ops", "served": false})
            ]
        );
    }
}
