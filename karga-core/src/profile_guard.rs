//! The Hermes profile a paired phone reaches (K68): the server's configured one, whatever the phone sends.
//!
//! A phone's chat socket is spliced to this server's own Hermes dashboard, and the dashboard's gate is
//! host-wide: a frame that names a profile is answered by that profile (`hermes_cli/web_routers/chat_ws.py`,
//! `profile_scope: host`). The dashboard runs in the configured profile (`hermes --profile <name> dashboard`),
//! so a frame that names none lands there; this check makes every frame that does name one land there too:
//!
//! - `params.profile` is set to the configured profile. A phone paired before K68 sends `default`; it keeps
//!   working with no re-pair, and its chats go where the server's are.
//! - `profiles.describe`, `profiles.configure`, `profiles.get_asset` and `profiles.set_asset` act on the
//!   configured profile (`params.name` is set to it). Every other `profiles.*` verb (create, list, …) is refused.
//! - Any other parameter key that names a profile (`target_profile`, `profile_id`, …, at any depth) is refused,
//!   and so is a `cron.manage` delivery to another profile's Bot Chat (`deliver: "bot-chat:<other>"`).
//! - A frame Karga cannot read as JSON is answered with Hermes' own parse error instead of being forwarded, so
//!   no frame reaches Hermes unread (Python's parser accepts some text serde does not, `NaN` for one).
//!
//! A refusal is answered on the phone's leg the way Hermes refuses a profile-bound ticket that names another
//! profile: error 4001 `profile_mismatch` (`gateway/session_controls.py`).
use serde_json::{json, Value};

/// What becomes of one text frame from the phone.
#[derive(Debug, PartialEq, Eq)]
pub enum Verdict {
    /// Forward the frame exactly as it came.
    Forward,
    /// Forward this frame instead: the same request, aimed at the configured profile.
    Rewrite(String),
    /// Forward nothing; answer the phone with this frame.
    Answer(String),
}

/// The `profiles.*` verbs that act on one named profile, which a phone may use on its server's own.
const ON_THE_PROFILE: [&str; 4] = [
    "profiles.describe",
    "profiles.configure",
    "profiles.get_asset",
    "profiles.set_asset",
];

/// The one key with "profile" in its name that names none: a session following its profile's config.
const NOT_A_PROFILE: &str = "follow_profile_config";

pub fn check(text: &str, profile: &str) -> Verdict {
    // Hermes skips a blank line without answering; so does this.
    if text.trim().is_empty() {
        return Verdict::Forward;
    }
    let Ok(mut frame) = serde_json::from_str::<Value>(text) else {
        return Verdict::Answer(
            json!({"jsonrpc": "2.0", "id": null, "error": {"code": -32700, "message": "parse error"}}).to_string(),
        );
    };
    // Not an object: no request Hermes would dispatch, and nothing that names a profile.
    let Some(request) = frame.as_object_mut() else {
        return Verdict::Forward;
    };
    let id = request.get("id").cloned().unwrap_or(Value::Null);
    let method = request.get("method").and_then(Value::as_str).unwrap_or_default().to_owned();
    let on_the_profile = ON_THE_PROFILE.contains(&method.as_str());
    if method.starts_with("profiles.") && !on_the_profile {
        return refuse(id);
    }
    let Some(params) = request.get_mut("params").and_then(Value::as_object_mut) else {
        return Verdict::Forward;
    };
    let names_another = params.iter().any(|(key, value)| match key.as_str() {
        "profile" | NOT_A_PROFILE => false,
        key => names_profile(key) || nested_profile_key(value),
    });
    if names_another || (method == "cron.manage" && delivers_elsewhere(params.get("deliver"), profile)) {
        return refuse(id);
    }
    let mut changed = aim(params.get_mut("profile"), profile);
    if on_the_profile {
        changed |= aim(params.get_mut("name"), profile);
    }
    if changed {
        Verdict::Rewrite(frame.to_string())
    } else {
        Verdict::Forward
    }
}

/// Sets a present value to the configured profile; true when that changed it.
fn aim(value: Option<&mut Value>, profile: &str) -> bool {
    match value {
        Some(value) if value.as_str() != Some(profile) => {
            *value = Value::String(profile.to_owned());
            true
        }
        _ => false,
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

/// A delivery list (`origin,bot-chat:work`) that sends a job's results to another profile's Bot Chat.
fn delivers_elsewhere(deliver: Option<&Value>, profile: &str) -> bool {
    let Some(Value::String(deliver)) = deliver else {
        return false;
    };
    deliver.split(',').any(|target| {
        let target = target.trim();
        target
            .get(..9)
            .filter(|head| head.eq_ignore_ascii_case("bot-chat:"))
            .is_some_and(|_| target[9..].trim() != profile)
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

#[cfg(test)]
mod tests {
    use super::*;

    fn rewritten(verdict: Verdict) -> Value {
        match verdict {
            Verdict::Rewrite(text) => serde_json::from_str(&text).unwrap(),
            other => panic!("expected a rewrite, got {other:?}"),
        }
    }

    fn refused(verdict: &Verdict) -> bool {
        matches!(verdict, Verdict::Answer(text)
            if serde_json::from_str::<Value>(text).unwrap()["error"]["message"] == "profile_mismatch")
    }

    #[test]
    fn a_phone_that_sends_default_lands_in_the_configured_profile() {
        // The app paired before K68 always sends `default`: session create, resume, list, delete, cron channel.
        for method in ["session.create", "session.resume", "session.list", "session.delete", "session.active_list"] {
            let frame = format!(r#"{{"jsonrpc":"2.0","id":7,"method":"{method}","params":{{"profile":"default","source":"karga"}}}}"#);
            let out = rewritten(check(&frame, "karga-test"));
            assert_eq!(out["params"]["profile"], "karga-test", "{method}");
            assert_eq!(out["params"]["source"], "karga", "nothing else changes");
            assert_eq!(out["id"], 7);
            assert_eq!(out["method"], method);
        }
    }

    #[test]
    fn any_named_profile_is_replaced_not_only_default() {
        for named in [r#""maintainer""#, r#""hermes""#, r#""""#, "null", "3", r#"["x"]"#] {
            let frame = format!(r#"{{"id":1,"method":"session.list","params":{{"profile":{named}}}}}"#);
            assert_eq!(rewritten(check(&frame, "work"))["params"]["profile"], "work", "{named}");
        }
    }

    #[test]
    fn a_frame_already_aimed_at_the_profile_or_naming_none_is_forwarded_untouched() {
        let frames = [
            r#"{"id":1,"method":"session.list","params":{"profile":"work"}}"#,
            r#"{"id":2,"method":"prompt.submit","params":{"session_id":"s","text":"my profile picture"}}"#,
            r#"{"id":3,"method":"session.create","params":{"follow_profile_config":true}}"#,
            r#"{"id":4,"method":"gateway.ping"}"#,
            // a reply to one of Hermes' own requests (a sudo prompt) has no method and no params
            r#"{"jsonrpc":"2.0","id":"srv-1","result":{"ok":true}}"#,
            r#"[1,2]"#,
            "   ",
        ];
        for frame in frames {
            assert_eq!(check(frame, "work"), Verdict::Forward, "{frame}");
        }
    }

    #[test]
    fn the_server_profile_is_described_whatever_name_the_phone_asks_for() {
        let out = rewritten(check(r#"{"id":9,"method":"profiles.describe","params":{"name":"default"}}"#, "work"));
        assert_eq!(out["params"]["name"], "work");
        let out = rewritten(check(r#"{"id":9,"method":"profiles.configure","params":{"name":"maintainer","model":"m"}}"#, "work"));
        assert_eq!(out["params"]["name"], "work");
        assert_eq!(out["params"]["model"], "m");
    }

    #[test]
    fn other_profiles_verbs_are_refused_with_hermes_own_refusal() {
        for frame in [
            r#"{"id":5,"method":"profiles.create","params":{"name":"evil","clone_from":"default"}}"#,
            r#"{"id":5,"method":"profiles.list","params":{}}"#,
            r#"{"id":5,"method":"profiles.list"}"#,
            r#"{"id":5,"method":"profiles.delete","params":{"name":"default"}}"#,
        ] {
            let verdict = check(frame, "work");
            assert!(refused(&verdict), "{frame}");
            let Verdict::Answer(text) = verdict else { unreachable!() };
            let answer: Value = serde_json::from_str(&text).unwrap();
            assert_eq!(answer["id"], 5, "the refusal answers the request it refuses");
            assert_eq!(answer["error"]["code"], 4001);
        }
    }

    #[test]
    fn any_other_key_naming_a_profile_is_refused_at_any_depth() {
        for frame in [
            r#"{"id":1,"method":"connections.operate","params":{"target":{"target_profile":"default"}}}"#,
            r#"{"id":1,"method":"groups.forward","params":{"from_profile":"default"}}"#,
            r#"{"id":1,"method":"x","params":{"items":[{"Profile_Id":"/home/u/.hermes"}]}}"#,
            r#"{"id":1,"method":"x","params":{"nested":{"profile":"default"}}}"#,
            r#"{"id":1,"method":"x","params":{"seatable_profiles":["default"]}}"#,
        ] {
            assert!(refused(&check(frame, "work")), "{frame}");
        }
    }

    #[test]
    fn a_cron_job_may_deliver_to_this_profiles_bot_chat_and_nowhere_else_by_profile() {
        let to = |deliver: &str| format!(r#"{{"id":1,"method":"cron.manage","params":{{"action":"add","deliver":"{deliver}"}}}}"#);
        for allowed in ["origin", "local", "bot-chat", "bot-chat:work", "origin, bot-chat:work", "telegram:123"] {
            assert_eq!(check(&to(allowed), "work"), Verdict::Forward, "{allowed}");
        }
        for elsewhere in ["bot-chat:default", "origin,bot-chat:default", " BOT-CHAT:maintainer", "bot-chat:"] {
            assert!(refused(&check(&to(elsewhere), "work")), "{elsewhere}");
        }
    }

    #[test]
    fn a_frame_karga_cannot_read_is_answered_not_forwarded() {
        // Python's json.loads takes NaN; serde does not. Forwarding what Karga could not read would let it pass unchecked.
        for frame in [r#"{"id":1,"method":"session.list","params":{"profile":"default"},"x":NaN}"#, "not json", "{"] {
            match check(frame, "work") {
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
        // serde and Python both keep the last value; the rewrite leaves one key, the configured profile.
        let out = rewritten(check(r#"{"id":1,"method":"session.list","params":{"profile":"work","profile":"default"}}"#, "work"));
        assert_eq!(out["params"]["profile"], "work");
        assert_eq!(
            check(r#"{"id":1,"method":"session.list","params":{"profile":"default","profile":"work"}}"#, "work"),
            Verdict::Forward,
            "the value Hermes would read is already the configured profile"
        );
    }
}
