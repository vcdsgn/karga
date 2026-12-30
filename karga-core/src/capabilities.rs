//! A bot's skills and MCP servers, switched on and off from the phone.
//!
//! The gateway's socket lists skills by name only and switches neither. Hermes' own switches are the dashboard's
//! `PUT /api/skills/toggle` and `PUT /api/mcp/servers/{name}/enabled`, which Hermes Desktop uses. Beside them the
//! dashboard has routes that install code and write files, so the phone gets none of it as it is. Three narrow
//! signed routes stand in front:
//!
//! - `GET /v1/capabilities/skills?bot=` lists that bot's skills: name, category, a short description, on or off.
//! - `PUT /v1/capabilities/skills` and `PUT /v1/capabilities/mcp` with `{bot, name, enabled}` switch one, and only
//!   one that bot's own list has: Hermes' skill switch writes any name it is given into the profile's configuration.
//!
//! Auth is the `/ws` handshake, as for the other signed routes; the dashboard's token never leaves the server.
use crate::api::{forward, signed_device, upstream_authority};
use crate::automations::profile_of;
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

/// The most of a skill's description a phone gets: a row shows two lines of it.
const MAX_DESCRIPTION: usize = 240;

#[derive(Deserialize)]
pub struct BotQuery {
    #[serde(default)]
    bot: String,
}

#[derive(Deserialize)]
struct Switch {
    #[serde(default)]
    bot: String,
    name: String,
    enabled: bool,
}

/// What a switch turns: where Hermes lists it, and how it is asked to change it.
#[derive(Clone, Copy)]
enum Kind {
    Skill,
    Mcp,
}

impl Kind {
    fn list(self, profile: &str) -> String {
        match self {
            Kind::Skill => format!("/api/skills?profile={profile}"),
            Kind::Mcp => format!("/api/mcp/servers?profile={profile}"),
        }
    }

    fn change(self, profile: &str, name: &str, enabled: bool) -> (String, String) {
        match self {
            Kind::Skill => (format!("/api/skills/toggle?profile={profile}"), json!({"name": name, "enabled": enabled}).to_string()),
            Kind::Mcp => (
                format!("/api/mcp/servers/{}/enabled?profile={profile}", escaped(name)),
                json!({"enabled": enabled}).to_string(),
            ),
        }
    }

    /// Whether the bot's own list has one of this name; `None` when the list cannot be read.
    fn holds(self, list: &[u8], name: &str) -> Option<bool> {
        let answer: Value = serde_json::from_slice(list).ok()?;
        let rows = match self {
            Kind::Skill => answer.as_array()?,
            Kind::Mcp => answer.get("servers")?.as_array()?,
        };
        Some(rows.iter().any(|row| row.get("name").and_then(Value::as_str) == Some(name)))
    }
}

/// `text` as one segment of a path: every byte but the unreserved ones is percent-encoded.
fn escaped(text: &str) -> String {
    text.bytes()
        .map(|b| match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => (b as char).to_string(),
            _ => format!("%{b:02X}"),
        })
        .collect()
}

/// A name in one line of a sane length; `.` and `..` would be read as a path.
fn nameable(name: &str) -> bool {
    !name.trim().is_empty() && name.len() <= 128 && name != "." && name != ".." && !name.chars().any(|c| c.is_control() || c == '/')
}

/// Hermes' skills as the phone shows them.
fn skills_for_phone(body: &[u8]) -> Option<Value> {
    let answer: Value = serde_json::from_slice(body).ok()?;
    let rows: Vec<Value> = answer
        .as_array()?
        .iter()
        .filter_map(|row| {
            let text = |key: &str| row.get(key).and_then(Value::as_str).unwrap_or_default();
            let name = row.get("name")?.as_str()?;
            let description: String = text("description").chars().take(MAX_DESCRIPTION).collect();
            let enabled = row.get("enabled").and_then(Value::as_bool).unwrap_or(true);
            Some(json!({"name": name, "category": text("category"), "description": description, "enabled": enabled}))
        })
        .collect();
    Some(json!({"skills": rows}))
}

fn upstream_failed(error: &str) -> Response {
    tracing::warn!(error, "capabilities upstream failure");
    (StatusCode::BAD_GATEWAY, "upstream unavailable").into_response()
}

pub async fn skills(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    Query(query): Query<BotQuery>,
    headers: HeaderMap,
) -> Response {
    if let Err(refused) = signed_device(&state, addr, &headers, "/v1/capabilities/skills") {
        return refused;
    }
    let Some(profile) = profile_of(&query.bot, &state.bots.get()) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let Some(authority) = upstream_authority(&state.cfg.upstream) else {
        return StatusCode::BAD_GATEWAY.into_response();
    };
    match forward(&authority, &state.cfg.dashboard_token, "GET", &Kind::Skill.list(&profile), None).await {
        Ok((200, _, body)) => match skills_for_phone(&body) {
            Some(rows) => Json(rows).into_response(),
            None => upstream_failed("unreadable skills"),
        },
        Ok((status, _, _)) => upstream_failed(&format!("skills: {status}")),
        Err(e) => upstream_failed(&e),
    }
}

pub async fn switch_skill(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    if let Err(refused) = signed_device(&state, addr, &headers, "/v1/capabilities/skills") {
        return refused;
    }
    switch(&state, Kind::Skill, &body).await
}

pub async fn switch_mcp(
    State(state): State<Arc<AppState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    if let Err(refused) = signed_device(&state, addr, &headers, "/v1/capabilities/mcp") {
        return refused;
    }
    switch(&state, Kind::Mcp, &body).await
}

async fn switch(state: &AppState, kind: Kind, body: &[u8]) -> Response {
    let Ok(ask) = serde_json::from_slice::<Switch>(body) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    if !nameable(&ask.name) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let Some(profile) = profile_of(&ask.bot, &state.bots.get()) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let Some(authority) = upstream_authority(&state.cfg.upstream) else {
        return StatusCode::BAD_GATEWAY.into_response();
    };
    let token = &state.cfg.dashboard_token;
    match forward(&authority, token, "GET", &kind.list(&profile), None).await {
        Ok((200, _, list)) => match kind.holds(&list, &ask.name) {
            Some(true) => {}
            Some(false) => return StatusCode::NOT_FOUND.into_response(),
            None => return upstream_failed("unreadable list"),
        },
        Ok((status, _, _)) => return upstream_failed(&format!("list: {status}")),
        Err(e) => return upstream_failed(&e),
    }
    let (path, change) = kind.change(&profile, &ask.name, ask.enabled);
    match forward(&authority, token, "PUT", &path, Some(&change)).await {
        Ok((200, _, answer)) => {
            tracing::info!(profile, name = ask.name, enabled = ask.enabled, "capability switched");
            // what Hermes stored, which is the truth the phone shows
            let stored = serde_json::from_slice::<Value>(&answer).ok().and_then(|a| a.get("enabled").and_then(Value::as_bool));
            Json(json!({"enabled": stored.unwrap_or(ask.enabled)})).into_response()
        }
        // Hermes' own refusal (a revoked skill, a setting an administrator pinned)
        Ok((status, _, _)) if (400..500).contains(&status) => {
            tracing::warn!(status, "capability switch refused");
            StatusCode::UNPROCESSABLE_ENTITY.into_response()
        }
        Ok((status, _, _)) => upstream_failed(&format!("switch: {status}")),
        Err(e) => upstream_failed(&e),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_name_stays_one_segment_of_the_path() {
        let (path, body) = Kind::Mcp.change("ops", "my server?x=1&é", false);
        assert_eq!(path, "/api/mcp/servers/my%20server%3Fx%3D1%26%C3%A9/enabled?profile=ops");
        assert_eq!(body, r#"{"enabled":false}"#);
        for bad in ["", " ", ".", "..", "a/b", "a\r\nX: y", &"a".repeat(129)] {
            assert!(!nameable(bad), "{bad:?}");
        }
        assert!(nameable("plugin:notes v2"));
    }

    #[test]
    fn skills_are_cut_to_what_the_phone_shows() {
        let long = "é".repeat(400);
        let body = json!([
            {"name": "notes", "category": "work", "description": long, "enabled": false, "path": "/home/user/x", "usage": 4},
            {"name": "plain"}, {"category": "no name"},
        ]);
        assert_eq!(
            skills_for_phone(body.to_string().as_bytes()),
            Some(json!({"skills": [
                {"name": "notes", "category": "work", "description": "é".repeat(240), "enabled": false},
                {"name": "plain", "category": "", "description": "", "enabled": true},
            ]}))
        );
        assert_eq!(skills_for_phone(b"{}"), None);
    }

    #[test]
    fn only_what_the_list_has_can_be_switched() {
        assert_eq!(Kind::Skill.holds(br#"[{"name":"notes"}]"#, "notes"), Some(true));
        assert_eq!(Kind::Skill.holds(br#"[{"name":"notes"}]"#, "Notes"), Some(false));
        assert_eq!(Kind::Mcp.holds(br#"{"servers":[{"name":"github"}]}"#, "github"), Some(true));
        assert_eq!(Kind::Mcp.holds(b"[]", "github"), None);
    }
}
