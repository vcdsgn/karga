//! Where a scheduled job's results go, set from the phone.
//!
//! Hermes' `cron.manage` can add, pause, resume and remove a job, not change one, so a job that reports to
//! Telegram could not be sent to its bot's chat instead. Hermes' own way to change a job is the dashboard's
//! `PUT /api/cron/jobs/{id}`, which Hermes Desktop uses. A phone does not get that route: its body may name any
//! field of the job, and its `?profile=` is only a hint (`hermes_cli/web_routers/cron.py`, `_job_profile`), so a
//! wrong one acts on another profile's job. Two narrow routes stand in front of it:
//!
//! - `GET /v1/automations/targets?bot=` names the places a job of that bot may report to.
//! - `PUT /v1/automations/deliver` changes `deliver`, and nothing else, of one job. The bot must be one of this
//!   server's, and the job must be in that bot's own list by its id (a name is refused: two jobs may share one).
//!   A Bot Chat of a profile that is no bot of this server is refused, as `cron.manage` refuses it.
//!
//! Auth is the `/ws` handshake, as for the other signed routes; the dashboard's token never leaves the server.
use crate::api::{forward, signed_device, upstream_authority};
use crate::profile_guard::delivers_elsewhere;
use crate::proxy::AppState;
use axum::{
    body::Bytes,
    extract::{ConnectInfo, Query, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Json, Response},
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{net::SocketAddr, sync::Arc};

/// Longest `deliver` a phone may set: a handful of targets, each with its chat and thread.
const MAX_DELIVER: usize = 512;

#[derive(Deserialize)]
pub struct TargetsQuery {
    #[serde(default)]
    bot: String,
}

#[derive(Deserialize)]
struct SetDeliver {
    #[serde(default)]
    bot: String,
    job: String,
    deliver: String,
}

/// The Hermes profile a request acts on: the bot it names, or the default bot; `None` when it is no bot of this
/// server. The name goes into a URL, so one that would need escaping is refused rather than escaped.
pub(crate) fn profile_of(bot: &str, bots: &crate::bots::Bots) -> Option<String> {
    let name = if bot.is_empty() { bots.default_bot() } else { bot };
    (plain(name) && bots.offers(name)).then(|| name.to_owned())
}

/// A name or an id made of what Hermes makes them of, short enough to be one.
fn plain(text: &str) -> bool {
    !text.is_empty()
        && text.len() <= 64
        && text.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

/// Whether `text` can be a `deliver`: something, in one line, of a sane length.
fn deliverable(text: &str) -> bool {
    !text.trim().is_empty() && text.len() <= MAX_DELIVER && !text.chars().any(char::is_control)
}

/// Hermes' delivery targets as the phone needs them: the id, the name, and whether a job can reach it today
/// (a platform with no home channel is listed, and cannot).
fn targets_for_phone(body: &[u8]) -> Option<Value> {
    let answer: Value = serde_json::from_slice(body).ok()?;
    let rows: Vec<Value> = answer
        .get("targets")?
        .as_array()?
        .iter()
        .filter_map(|row| {
            let id = row.get("id")?.as_str()?;
            let name = row.get("name").and_then(Value::as_str).unwrap_or(id);
            let ready = row.get("home_target_set").and_then(Value::as_bool).unwrap_or(false);
            Some(json!({"id": id, "name": name, "ready": ready}))
        })
        .collect();
    Some(json!({"targets": rows}))
}

/// Whether the bot's own list of jobs has one with this id.
fn holds(list: &[u8], job: &str) -> Option<bool> {
    let jobs: Value = serde_json::from_slice(list).ok()?;
    Some(jobs.as_array()?.iter().any(|row| row.get("id").and_then(Value::as_str) == Some(job)))
}

fn upstream_failed(error: &str) -> Response {
    tracing::warn!(error, "automations upstream failure");
    (StatusCode::BAD_GATEWAY, "upstream unavailable").into_response()
}

pub async fn targets(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    Query(query): Query<TargetsQuery>,
    headers: HeaderMap,
) -> Response {
    if let Err(refused) = signed_device(&state, addr, &headers, "/v1/automations/targets") {
        return refused;
    }
    let Some(profile) = profile_of(&query.bot, &state.bots.get()) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let Some(authority) = upstream_authority(&state.cfg.upstream) else {
        return StatusCode::BAD_GATEWAY.into_response();
    };
    let path = format!("/api/cron/delivery-targets?profile={profile}");
    match forward(&authority, &state.cfg.dashboard_token, "GET", &path, None).await {
        Ok((200, _, body)) => match targets_for_phone(&body) {
            Some(rows) => Json(rows).into_response(),
            None => upstream_failed("unreadable delivery targets"),
        },
        Ok((status, _, _)) => upstream_failed(&format!("delivery targets: {status}")),
        Err(e) => upstream_failed(&e),
    }
}

pub async fn set_deliver(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    if let Err(refused) = signed_device(&state, addr, &headers, "/v1/automations/deliver") {
        return refused;
    }
    let Ok(ask) = serde_json::from_slice::<SetDeliver>(&body) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let bots = state.bots.get();
    if !plain(&ask.job) || !deliverable(&ask.deliver) || delivers_elsewhere(Some(&json!(ask.deliver)), &bots) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let Some(profile) = profile_of(&ask.bot, &bots) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let Some(authority) = upstream_authority(&state.cfg.upstream) else {
        return StatusCode::BAD_GATEWAY.into_response();
    };
    let token = &state.cfg.dashboard_token;
    // the job is this bot's, by its id: Hermes would look for it in every other profile too
    let list = format!("/api/cron/jobs?profile={profile}");
    match forward(&authority, token, "GET", &list, None).await {
        Ok((200, _, body)) => match holds(&body, &ask.job) {
            Some(true) => {}
            Some(false) => return StatusCode::NOT_FOUND.into_response(),
            None => return upstream_failed("unreadable job list"),
        },
        Ok((status, _, _)) => return upstream_failed(&format!("job list: {status}")),
        Err(e) => return upstream_failed(&e),
    }
    let path = format!("/api/cron/jobs/{}?profile={profile}", ask.job);
    let change = json!({"updates": {"deliver": ask.deliver}}).to_string();
    match forward(&authority, token, "PUT", &path, Some(&change)).await {
        Ok((200, _, body)) => {
            tracing::info!(profile, job = ask.job, "automation delivery changed");
            // what Hermes stored, which is the truth the phone shows
            let stored = serde_json::from_slice::<Value>(&body)
                .ok()
                .and_then(|job| job.get("deliver").and_then(Value::as_str).map(str::to_owned));
            Json(json!({"deliver": stored.unwrap_or(ask.deliver)})).into_response()
        }
        // Hermes' own refusal (a channel that is not set up, a job that just went): its status, not its words
        Ok((status, _, _)) if (400..500).contains(&status) => {
            tracing::warn!(status, "automation delivery refused");
            StatusCode::from_u16(if status == 404 { 404 } else { 422 }).unwrap_or(StatusCode::BAD_GATEWAY).into_response()
        }
        Ok((status, _, _)) => upstream_failed(&format!("job update: {status}")),
        Err(e) => upstream_failed(&e),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::bots::Bots;

    #[test]
    fn a_request_acts_on_a_bot_of_this_server_or_on_the_default_one() {
        let bots = Bots::learned("default", &[("default".into(), true), ("ops".into(), true)]);
        assert_eq!(profile_of("", &bots).as_deref(), Some("default"));
        assert_eq!(profile_of("ops", &bots).as_deref(), Some("ops"));
        for other in ["lab", "all", "ops&profile=x", "../ops", "ops "] {
            assert_eq!(profile_of(other, &bots), None, "{other:?}");
        }
    }

    #[test]
    fn a_job_is_named_by_its_id_in_the_bots_own_list() {
        let list = br#"[{"id":"aaaaaaaaaaaa","name":"report"},{"id":"bbbbbbbbbbbb","name":"changes"}]"#;
        assert_eq!(holds(list, "bbbbbbbbbbbb"), Some(true));
        assert_eq!(holds(list, "report"), Some(false), "a name is not an id");
        assert_eq!(holds(b"{\"detail\":\"no\"}", "x"), None);
    }

    #[test]
    fn a_deliver_is_one_sane_line() {
        assert!(deliverable("origin,bot-chat"));
        assert!(deliverable("telegram:-100200300:7"));
        for bad in ["", "  ", "local\r\nX: y", &"a".repeat(MAX_DELIVER + 1)] {
            assert!(!deliverable(bad), "{bad:?}");
        }
    }

    #[test]
    fn targets_are_cut_to_what_the_phone_shows() {
        let body = br#"{"targets":[{"id":"local","name":"Local (save only)","home_target_set":true,"home_env_var":null},
            {"id":"telegram","name":"Telegram","home_target_set":false,"home_env_var":"TELEGRAM_HOME_CHANNEL"},{"name":"no id"}]}"#;
        assert_eq!(
            targets_for_phone(body),
            Some(json!({"targets": [
                {"id": "local", "name": "Local (save only)", "ready": true},
                {"id": "telegram", "name": "Telegram", "ready": false},
            ]}))
        );
        assert_eq!(targets_for_phone(b"[]"), None);
    }
}
