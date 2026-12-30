//! The Hermes profiles a paired phone reaches (K68; karga-dev #9 and #14): the bots of this server.
//!
//! A phone's chat socket is spliced to this server's own Hermes dashboard, which hands it to the gateway with a
//! host-scoped ticket (`hermes_cli/web_server_session_relay.py`): that one socket may name every profile the
//! gateway serves (`gateway/session_controls.py`, `_sibling_for`). This check keeps the phone to the bots the
//! server offers ([`Bots`]): the default bot, the profile `karga setup` saved, and the ones its config names.
//!
//! - `params.profile` naming a bot of this server is forwarded as it came. A frame that names none is answered
//!   by the default bot, the profile the dashboard runs in. Any other name is refused. Hermes' own rule is
//!   Karga's ("Never a fallback, never a rewritten profile_id"), so a chat never lands in another bot without a
//!   word. A bot the gateway does not serve is still forwarded: Hermes refuses it itself, with today's truth.
//! - `profiles.list` is forwarded, read-only. Its answer is narrowed on the way back by the wire step
//!   (`wire.rs`), which keeps the requests ([`Lists`]): Hermes lists every profile on the machine, with home
//!   paths and previews; the phone gets this server's bots only.
//! - `profiles.describe`, `profiles.configure`, `profiles.get_asset` and `profiles.set_asset` act on a bot of
//!   this server (`params.name`). Every other `profiles.*` verb (create, delete, …) is refused.
//! - Any other parameter key that names a profile (`target_profile`, `profile_id`, …, at any depth) is refused,
//!   and so is a `cron.manage` delivery to another profile's Bot Chat (`deliver: "bot-chat:<other>"`).
//! - A frame Karga cannot read as JSON is answered with Hermes' own parse error instead of being forwarded, so
//!   no frame reaches Hermes unread (Python's parser accepts some text serde does not, `NaN` for one).
//!
//! A refusal is answered on the phone's leg the way Hermes refuses a profile nobody serves: error 4001
//! `profile_mismatch` (`gateway/session_controls.py`).
use crate::bots::Bots;
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::sync::Mutex;

/// What becomes of one text frame from the phone.
#[derive(Debug, PartialEq, Eq)]
pub enum Verdict {
    /// Forward the frame exactly as it came.
    Forward,
    /// Forward nothing; answer the phone with this frame.
    Answer(String),
}

/// The `profiles.*` verbs that act on one named profile, which a phone may use on a bot of this server.
const ON_A_BOT: [&str; 4] = [
    "profiles.describe",
    "profiles.configure",
    "profiles.get_asset",
    "profiles.set_asset",
];

/// The one key with "profile" in its name that names none: a session following its profile's config.
const NOT_A_PROFILE: &str = "follow_profile_config";

pub fn check(text: &str, bots: &Bots) -> Verdict {
    // Hermes skips a blank line without answering; so does this.
    if text.trim().is_empty() {
        return Verdict::Forward;
    }
    let Ok(frame) = serde_json::from_str::<Value>(text) else {
        return Verdict::Answer(
            json!({"jsonrpc": "2.0", "id": null, "error": {"code": -32700, "message": "parse error"}}).to_string(),
        );
    };
    // Not an object: no request Hermes would dispatch, and nothing that names a profile.
    let Some(request) = frame.as_object() else {
        return Verdict::Forward;
    };
    let id = request.get("id").cloned().unwrap_or(Value::Null);
    let method = request.get("method").and_then(Value::as_str).unwrap_or_default().to_owned();
    let on_a_bot = ON_A_BOT.contains(&method.as_str());
    // `profiles.list` is read-only and goes through; the wire step narrows its answer.
    if method.starts_with("profiles.") && method != "profiles.list" && !on_a_bot {
        return refuse(id);
    }
    let Some(params) = request.get("params").and_then(Value::as_object) else {
        return Verdict::Forward;
    };
    let names_another = params.iter().any(|(key, value)| match key.as_str() {
        "profile" | NOT_A_PROFILE => false,
        key => names_profile(key) || nested_profile_key(value),
    });
    if names_another
        || (method == "cron.manage" && delivers_elsewhere(params.get("deliver"), bots))
        || names_no_bot(params.get("profile"), bots)
        || (on_a_bot && names_no_bot(params.get("name"), bots))
    {
        return refuse(id);
    }
    Verdict::Forward
}

/// Whether a parameter that may name a bot (`profile`, or a `profiles.*` verb's `name`) names one this server
/// does not offer. Absent, `null` and `""` name none: Hermes reads all three as its own profile
/// (`params.get("profile") or ""`), which is the default bot.
fn names_no_bot(value: Option<&Value>, bots: &Bots) -> bool {
    match value {
        None | Some(Value::Null) => false,
        Some(Value::String(name)) => !name.is_empty() && !bots.offers(name),
        Some(_) => true,
    }
}

fn names_profile(key: &str) -> bool {
    key.to_ascii_lowercase().contains("profile")
}

/// A key naming a profile anywhere inside a parameter's value.
fn nested_profile_key(value: &Value) -> bool {
    match value {
        Value::Object(map) => map
            .iter()
            .any(|(key, value)| (key != NOT_A_PROFILE && names_profile(key)) || nested_profile_key(value)),
        Value::Array(items) => items.iter().any(nested_profile_key),
        _ => false,
    }
}

/// A delivery list (`origin,bot-chat:ops`) that sends a job's results to the Bot Chat of a profile that is
/// no bot of this server.
pub(crate) fn delivers_elsewhere(deliver: Option<&Value>, bots: &Bots) -> bool {
    let Some(Value::String(deliver)) = deliver else {
        return false;
    };
    deliver.split(',').any(|target| {
        let target = target.trim();
        target
            .get(..9)
            .filter(|head| head.eq_ignore_ascii_case("bot-chat:"))
            .is_some_and(|_| {
                let named = target[9..].trim();
                named.is_empty() || !bots.offers(named)
            })
    })
}

fn refuse(id: Value) -> Verdict {
    Verdict::Answer(
        json!({
            "jsonrpc": "2.0",
            "id": id,
            "error": {"code": 4001, "message": "profile_mismatch", "data": {"reason": "profile_mismatch"}},
        })
        .to_string(),
    )
}

/// Enough for every roster read a phone has in flight; one that keeps asking without being answered forgets
/// the oldest.
const MAX_ASKED: usize = 32;

/// The `profiles.list` requests of one phone socket, so that their answers can be narrowed on the way back.
/// It is the one answer Karga rewrites between Hermes and the phone.
#[derive(Debug, Default)]
pub struct Lists {
    /// The requests' ids, as JSON text.
    asked: Mutex<VecDeque<String>>,
}

impl Lists {
    /// Phone → Hermes: a `profiles.list` went through this socket.
    pub fn note(&self, id: &Value) {
        let mut asked = self
            .asked
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if asked.len() >= MAX_ASKED {
            asked.pop_front();
        }
        asked.push_back(id.to_string());
    }

    /// Hermes → phone: the answer to a `profiles.list` this socket asked, with this server's bots only, in the
    /// server's order and without their home paths; `None` for every other frame, an error answer included.
    pub fn narrow(&self, text: &str, bots: &Bots) -> Option<String> {
        let mut asked = self
            .asked
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if asked.is_empty() {
            return None;
        }
        let Ok(mut frame) = serde_json::from_str::<Value>(text) else {
            return None;
        };
        let key = frame.get("id").cloned().unwrap_or(Value::Null).to_string();
        // One answer per request, whatever it says.
        let at = asked.iter().position(|asked| *asked == key)?;
        asked.remove(at);
        let rows = frame.pointer_mut("/result/profiles")?.as_array_mut()?;
        let mut kept = Vec::with_capacity(rows.len());
        for bot in bots.all() {
            if let Some(at) = rows
                .iter()
                .position(|row| row.get("name").and_then(Value::as_str) == Some(bot.name.as_str()))
            {
                // The home path is the server's, not the phone's.
                let mut row = rows.remove(at);
                if let Some(row) = row.as_object_mut() {
                    row.remove("path");
                }
                kept.push(row);
            }
        }
        *rows = kept;
        Some(frame.to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// `default` with `ops` served and `lab` listed but not served.
    fn bots() -> Bots {
        Bots::learned(
            "default",
            &[
                ("default".to_owned(), true),
                ("ops".to_owned(), true),
                ("lab".to_owned(), false),
            ],
        )
    }

    fn forwarded(text: &str, bots: &Bots) -> bool {
        check(text, bots) == Verdict::Forward
    }

    fn refusal(text: &str, bots: &Bots) -> Value {
        match check(text, bots) {
            Verdict::Answer(text) => serde_json::from_str(&text).unwrap(),
            Verdict::Forward => panic!("{text}: expected a refusal, got a forward"),
        }
    }

    #[test]
    fn a_frame_naming_a_bot_of_this_server_is_forwarded_as_it_came() {
        let bots = bots();
        for method in ["session.create", "session.resume", "session.list", "session.delete", "session.active_list"] {
            for bot in ["default", "ops", "lab"] {
                let frame = format!(
                    r#"{{"jsonrpc":"2.0","id":7,"method":"{method}","params":{{"profile":"{bot}","source":"karga"}}}}"#
                );
                assert!(
                    forwarded(&frame, &bots),
                    "{method} for {bot}: nothing in it is rewritten, not even a stale source"
                );
            }
        }
        assert!(forwarded(
            r#"{"id":1,"method":"prompt.submit","params":{"profile":"ops","session_id":"s","text":"my profile picture"}}"#,
            &bots
        ));
        // A bot the gateway does not serve is not Karga's to refuse: Hermes answers for it, today's truth.
        assert!(forwarded(
            r#"{"id":2,"method":"session.list","params":{"profile":"lab"}}"#,
            &bots
        ));
    }

    #[test]
    fn a_frame_that_names_no_bot_goes_to_the_default_bot() {
        let bots = Bots::learned(
            "karga",
            &[("default".to_owned(), true), ("ops".to_owned(), true)],
        );
        for params in [
            r#"{}"#,
            r#"{"profile":null}"#,
            r#"{"profile":""}"#,
            r#"{"follow_profile_config":true}"#,
        ] {
            let frame = format!(r#"{{"id":1,"method":"session.list","params":{params}}}"#);
            assert!(
                forwarded(&frame, &bots),
                "{params}: Hermes reads each as its own profile, the default bot"
            );
        }
    }

    #[test]
    fn a_frame_naming_a_profile_that_is_no_bot_is_refused_with_hermes_own_refusal() {
        let bots = bots();
        for named in [
            r#""default2""#,
            r#""maintainer""#,
            r#""OPS""#,
            r#""ops ""#,
            r#""3""#,
            "3",
            "true",
            r#"["ops"]"#,
        ] {
            let frame =
                format!(r#"{{"id":5,"method":"session.create","params":{{"profile":{named}}}}}"#);
            let answer = refusal(&frame, &bots);
            assert_eq!(answer["error"]["code"], 4001, "{named}");
            assert_eq!(answer["error"]["message"], "profile_mismatch", "{named}");
            assert_eq!(
                answer["id"], 5,
                "the refusal answers the request it refuses"
            );
        }
        // A phone from before K68 sends `default` on every frame. On a server whose default bot is another
        // profile, `default` is a bot of its own now that the gateway lists it (karga-dev #20): the frame is
        // forwarded, and Hermes answers for that profile.
        let listed = Bots::learned(
            "karga",
            &[("default".to_owned(), true), ("ops".to_owned(), true)],
        );
        assert!(forwarded(
            r#"{"id":1,"method":"session.list","params":{"profile":"default"}}"#,
            &listed
        ));
        // A server that does not list `default` refuses it as any profile it does not offer (V, 2026-12-13).
        let unlisted = Bots::learned("karga", &[("ops".to_owned(), true)]);
        assert_eq!(
            refusal(
                r#"{"id":1,"method":"session.list","params":{"profile":"default"}}"#,
                &unlisted
            )["error"]["code"],
            4001
        );
    }

    #[test]
    fn profiles_list_goes_through_and_its_answer_is_narrowed_to_the_servers_bots() {
        let bots = bots();
        let lists = Lists::default();
        assert_eq!(
            check(
                r#"{"id":9,"method":"profiles.list","params":{"include_sessions":true}}"#,
                &bots
            ),
            Verdict::Forward
        );
        lists.note(&json!(9));

        let row = |name: &str, model: &str| json!({"name": name, "path": format!("/home/user/.hermes/profiles/{name}"), "model": model, "has_avatar": true});
        let answer = json!({"jsonrpc": "2.0", "id": 9, "result": {"profiles": [
            row("default", "glm-5.4"), row("karga-test", "x"), row("lab", "y"), row("maintainer", "z"), row("ops", "w"),
            json!({"name": "broken"}),
        ], "bot_mode_protocol": true, "install_id": "machine-1"}});
        let narrowed: Value =
            serde_json::from_str(&lists.narrow(&answer.to_string(), &bots).unwrap()).unwrap();
        let rows = narrowed["result"]["profiles"].as_array().unwrap();
        assert_eq!(
            rows.iter()
                .map(|r| r["name"].as_str().unwrap())
                .collect::<Vec<_>>(),
            ["default", "ops", "lab"],
            "this server's bots only, in the server's order"
        );
        assert_eq!(rows[0]["model"], "glm-5.4", "a kept row is Hermes' row");
        assert!(
            rows.iter().all(|r| r.get("path").is_none()),
            "no home path reaches the phone"
        );
        assert_eq!(narrowed["result"]["install_id"], "machine-1");
        assert_eq!(narrowed["id"], 9);
        assert_eq!(narrowed["jsonrpc"], "2.0");

        // One answer per request: the same answer again, or any other frame, is none of Karga's.
        assert_eq!(lists.narrow(&answer.to_string(), &bots), None);
        assert_eq!(
            lists.narrow(
                r#"{"jsonrpc":"2.0","id":9,"result":{"profiles":[]}}"#,
                &bots
            ),
            None
        );
        assert_eq!(lists.narrow(r#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"profile":"x"}}}"#, &bots), None);
    }

    #[test]
    fn a_refused_profiles_list_answer_passes_as_it_came() {
        let bots = bots();
        let lists = Lists::default();
        lists.note(&json!("r-1"));
        let error =
            r#"{"jsonrpc":"2.0","id":"r-1","error":{"code":4001,"message":"profile_mismatch"}}"#;
        assert_eq!(
            lists.narrow(error, &bots),
            None,
            "Hermes' own words, byte for byte"
        );
        // and the request is forgotten: a later frame with that id is not mistaken for its answer
        assert_eq!(
            lists.narrow(
                r#"{"jsonrpc":"2.0","id":"r-1","result":{"profiles":[{"name":"maintainer"}]}}"#,
                &bots
            ),
            None
        );
    }

    #[test]
    fn a_profiles_list_asked_over_and_over_forgets_the_oldest() {
        let bots = bots();
        let lists = Lists::default();
        for id in 0..(MAX_ASKED as i64 + 2) {
            lists.note(&json!(id));
        }
        let answer = |id: i64| {
            json!({"id": id, "result": {"profiles": [{"name": "maintainer"}]}}).to_string()
        };
        assert_eq!(lists.narrow(&answer(0), &bots), None, "forgotten");
        assert_eq!(lists.narrow(&answer(1), &bots), None, "forgotten");
        let narrowed: Value =
            serde_json::from_str(&lists.narrow(&answer(MAX_ASKED as i64 + 1), &bots).unwrap())
                .unwrap();
        assert_eq!(
            narrowed["result"]["profiles"],
            json!([]),
            "maintainer is no bot of this server"
        );
    }

    #[test]
    fn profiles_verbs_act_on_a_bot_of_this_server_only() {
        let bots = bots();
        for method in ON_A_BOT {
            for bot in ["default", "ops", "lab"] {
                let frame = format!(
                    r#"{{"id":9,"method":"{method}","params":{{"name":"{bot}","model":"m"}}}}"#
                );
                assert!(forwarded(&frame, &bots), "{method} on {bot}");
            }
            assert_eq!(
                refusal(
                    &format!(r#"{{"id":9,"method":"{method}","params":{{"name":"maintainer"}}}}"#),
                    &bots
                )["error"]["code"],
                4001,
                "{method} on a profile that is no bot"
            );
            // No name: Hermes says "name required" itself (4063).
            assert!(
                forwarded(
                    &format!(r#"{{"id":9,"method":"{method}","params":{{}}}}"#),
                    &bots
                ),
                "{method} without a name"
            );
        }
    }

    #[test]
    fn other_profiles_verbs_are_refused_with_hermes_own_refusal() {
        let bots = bots();
        for frame in [
            r#"{"id":5,"method":"profiles.create","params":{"name":"evil","clone_from":"default"}}"#,
            r#"{"id":5,"method":"profiles.delete","params":{"name":"ops"}}"#,
            r#"{"id":5,"method":"profiles.rename","params":{"name":"ops","to":"x"}}"#,
            r#"{"id":5,"method":"profiles.export","params":{"name":"default"}}"#,
        ] {
            let answer = refusal(frame, &bots);
            assert_eq!(answer["error"]["code"], 4001, "{frame}");
            assert_eq!(answer["id"], 5);
        }
    }

    #[test]
    fn any_other_key_naming_a_profile_is_refused_at_any_depth() {
        let bots = bots();
        for frame in [
            r#"{"id":1,"method":"connections.operate","params":{"target":{"target_profile":"default"}}}"#,
            r#"{"id":1,"method":"groups.forward","params":{"from_profile":"ops"}}"#,
            r#"{"id":1,"method":"x","params":{"items":[{"Profile_Id":"/home/u/.hermes"}]}}"#,
            r#"{"id":1,"method":"x","params":{"nested":{"profile":"ops"}}}"#,
            r#"{"id":1,"method":"x","params":{"seatable_profiles":["ops"]}}"#,
        ] {
            assert_eq!(
                refusal(frame, &bots)["error"]["code"],
                4001,
                "{frame}: a bot is named by `profile` alone"
            );
        }
        // `profiles.list` is not refused as a `profiles.*` verb: it is read-only. Its `profile` is judged
        // as on any other frame (a bot of this server, or none), and its answer is narrowed on the way back
        // (`Lists`).
        for profile in [r#""ops""#, r#""lab""#, "null"] {
            let frame =
                format!(r#"{{"id":1,"method":"profiles.list","params":{{"profile":{profile}}}}}"#);
            assert!(forwarded(&frame, &bots), "{frame}");
        }
        assert_eq!(
            refusal(
                r#"{"id":1,"method":"profiles.list","params":{"profile":"maintainer"}}"#,
                &bots
            )["error"]["code"],
            4001,
            "a profile that is no bot is refused on this verb too"
        );
    }

    #[test]
    fn a_cron_job_may_deliver_to_a_bots_bot_chat_and_nowhere_else_by_profile() {
        let bots = bots();
        let to = |deliver: &str| format!(r#"{{"id":1,"method":"cron.manage","params":{{"action":"add","deliver":"{deliver}"}}}}"#);
        for allowed in [
            "origin",
            "local",
            "bot-chat",
            "bot-chat:default",
            "bot-chat:ops",
            "bot-chat:lab",
            "origin, bot-chat:ops",
            "telegram:123",
        ] {
            assert!(forwarded(&to(allowed), &bots), "{allowed}");
        }
        for elsewhere in [
            "bot-chat:maintainer",
            "origin,bot-chat:maintainer",
            " BOT-CHAT:maintainer",
            "bot-chat:",
        ] {
            assert_eq!(
                refusal(&to(elsewhere), &bots)["error"]["code"],
                4001,
                "{elsewhere}"
            );
        }
    }

    #[test]
    fn a_frame_karga_cannot_read_is_answered_not_forwarded() {
        // Python's json.loads takes NaN; serde does not. Forwarding what Karga could not read would let it pass unchecked.
        for frame in [
            r#"{"id":1,"method":"session.list","params":{"profile":"ops"},"x":NaN}"#,
            "not json",
            "{",
        ] {
            match check(frame, &bots()) {
                Verdict::Answer(text) => {
                    let answer: Value = serde_json::from_str(&text).unwrap();
                    assert_eq!(answer["error"]["code"], -32700, "{frame}");
                }
                other => panic!("{frame}: expected Hermes' parse error, got {other:?}"),
            }
        }
    }

    #[test]
    fn a_duplicated_profile_key_is_read_as_hermes_reads_it() {
        // serde and Python both keep the last value.
        let bots = bots();
        assert_eq!(
            refusal(
                r#"{"id":1,"method":"session.list","params":{"profile":"ops","profile":"maintainer"}}"#,
                &bots
            )["error"]["code"],
            4001
        );
        assert!(
            forwarded(
                r#"{"id":1,"method":"session.list","params":{"profile":"maintainer","profile":"ops"}}"#,
                &bots
            ),
            "the value Hermes would read names a bot of this server"
        );
    }

    #[test]
    fn a_frame_that_is_no_request_passes() {
        let bots = bots();
        for frame in [
            r#"{"jsonrpc":"2.0","id":"srv-1","result":{"ok":true}}"#,
            r#"{"jsonrpc":"2.0","id":4,"error":{"code":-32601,"message":"x"}}"#,
            r#"[1,2]"#,
            "   ",
            r#"{"id":1,"method":"gateway.ping"}"#,
        ] {
            assert!(forwarded(frame, &bots), "{frame}");
        }
    }
}
