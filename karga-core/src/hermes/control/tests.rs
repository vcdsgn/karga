use super::*;
use crate::hermes::{HttpRoute, UNKNOWN_VERB};
use axum::{
    extract::{
        ws::{Message, WebSocketUpgrade},
        Query, State,
    },
    http::{HeaderMap, StatusCode},
    response::IntoResponse,
    routing::get,
    Json, Router,
};
use futures_util::{SinkExt, StreamExt};
use std::{
    collections::HashMap,
    os::unix::fs::{symlink, PermissionsExt},
    sync::{Arc, Mutex},
};
use tokio::{
    io::{AsyncBufReadExt, BufReader},
    net::{TcpListener, UnixListener},
    task::JoinHandle,
};

#[derive(Clone, Default)]
struct Fake {
    grants: Arc<Mutex<HashMap<String, (String, String)>>>,
    requests: Arc<Mutex<Vec<Value>>>,
    replies: Arc<Mutex<Option<Value>>>,
    /// The status `/api/profiles` answers instead, when a test forces a refusal.
    http_status: Arc<Mutex<Option<StatusCode>>>,
    home: Arc<PathBuf>,
}
struct Fixture {
    home: PathBuf,
    server: JoinHandle<()>,
    http: JoinHandle<()>,
    fake: Fake,
}
impl Drop for Fixture {
    fn drop(&mut self) {
        self.server.abort();
        self.http.abort();
        let _ = fs::remove_dir_all(&self.home);
    }
}
impl Fixture {
    async fn new() -> Self {
        let mut bytes = [0u8; 8];
        getrandom::getrandom(&mut bytes).unwrap();
        let home = PathBuf::from(format!("/tmp/kg-{:016x}", u64::from_le_bytes(bytes)));
        fs::create_dir(&home).unwrap();
        fs::set_permissions(&home, fs::Permissions::from_mode(0o700)).unwrap();
        for name in ["alpha", "beta"] {
            fs::create_dir_all(home.join("profiles").join(name)).unwrap();
            fs::set_permissions(home.join("profiles"), fs::Permissions::from_mode(0o700)).unwrap();
            fs::set_permissions(
                home.join("profiles").join(name),
                fs::Permissions::from_mode(0o700),
            )
            .unwrap();
        }
        let fake = Fake {
            home: Arc::new(home.clone()),
            ..Fake::default()
        };
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let origin = format!("http://{}", listener.local_addr().unwrap());
        let app = Router::new()
            .route("/api/profiles", get(profiles))
            .route("/api/config", get(config))
            .route("/api/sessions", get(config))
            .route("/api/ws", get(websocket))
            .with_state(fake.clone());
        let http = tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });
        let control = UnixListener::bind(home.join("gateway.sock")).unwrap();
        fs::set_permissions(home.join("gateway.sock"), fs::Permissions::from_mode(0o600)).unwrap();
        let payload = json!({"protocol":1, "runtime_protocol":1,"kind":"hermes-gateway",
            "pid":std::process::id(),"start_time":process_start(std::process::id()).unwrap(),
            "hermes_home":home,"instance_id":"fixture-instance","authority_epoch":1,"state":"ready",
            "api_origin":origin,"supervisor":"none","capabilities":["session-authority-v1"],
            "code_version":"0.23.4",
            "served_profiles":[{"home":home,"profile_id":home},
            {"home":home.join("profiles/alpha"),"profile_id":home.join("profiles/alpha")},
            {"home":home.join("profiles/beta"),"profile_id":home.join("profiles/beta")} ]});
        let state = fake.clone();
        let server = tokio::spawn(async move {
            while let Ok((stream, _)) = control.accept().await {
                let state = state.clone();
                let payload = payload.clone();
                tokio::spawn(async move {
                    let mut reader = BufReader::new(stream);
                    let mut line = String::new();
                    if reader.read_line(&mut line).await.is_err() {
                        return;
                    }
                    let request: Value = serde_json::from_str(&line).unwrap();
                    state.requests.lock().unwrap().push(request.clone());
                    let overridden = state.replies.lock().unwrap().clone();
                    let result = if let Some(reply) = overridden {
                        reply
                    } else if request["verb"] == "identify" {
                        payload
                    } else {
                        let params = &request["params"];
                        assert_eq!(request["verb"], "session-ticket");
                        assert_eq!(params["scope"], "profile");
                        assert_eq!(params["restart_wait"], "refuse");
                        assert_eq!(params["instance_id"], "fixture-instance");
                        let mut random = [0u8; 16];
                        getrandom::getrandom(&mut random).unwrap();
                        let ticket: String = random.iter().map(|b| format!("{b:02x}")).collect();
                        state.grants.lock().unwrap().insert(
                            ticket.clone(),
                            (
                                params["profile_id"].as_str().unwrap().into(),
                                params["purpose"].as_str().unwrap().into(),
                            ),
                        );
                        json!({"ticket":ticket, "runtime_protocol":1,"instance_id":"fixture-instance",
                            "profile_id":params["profile_id"],"expires_in_seconds":30})
                    };
                    // A test's `ok: false` answer goes out as it is: a refusal, the way Hermes sends it.
                    let reply = if result["ok"] == false {
                        result
                    } else {
                        json!({"ok":true,"protocol":1,"id":1,"result":result})
                    };
                    let _ = reader
                        .get_mut()
                        .write_all(format!("{reply}\n").as_bytes())
                        .await;
                });
            }
        });
        Self {
            home,
            server,
            http,
            fake,
        }
    }
}
fn redeem(fake: &Fake, ticket: &str, purpose: &str) -> Option<String> {
    let mut grants = fake.grants.lock().unwrap();
    let (profile, p) = grants.get(ticket)?;
    if p != purpose {
        return None;
    }
    let profile = profile.clone();
    grants.remove(ticket);
    Some(profile)
}
async fn profiles(State(fake): State<Fake>, headers: HeaderMap) -> impl IntoResponse {
    if let Some(status) = *fake.http_status.lock().unwrap() {
        return (status, Json(json!({"detail": "Unauthorized"})));
    }
    let ticket = headers
        .get("X-Hermes-Gateway-Ticket")
        .and_then(|h| h.to_str().ok())
        .unwrap_or("");
    if headers.contains_key("origin") || redeem(&fake, ticket, "native-http").is_none() {
        return (StatusCode::FORBIDDEN, Json(json!({})));
    }
    let rows: Vec<_> = ["default", "alpha", "beta"]
        .iter()
        .map(|name| {
            let path = if *name == "default" {
                fake.home.as_ref().clone()
            } else {
                fake.home.join("profiles").join(name)
            };
            json!({"name":name,"path":path})
        })
        .collect();
    (StatusCode::OK, Json(json!({"profiles":rows})))
}
async fn config(
    State(fake): State<Fake>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
) -> impl IntoResponse {
    let ticket = headers
        .get("X-Hermes-Gateway-Ticket")
        .and_then(|h| h.to_str().ok())
        .unwrap_or("");
    let Some(profile) = redeem(&fake, ticket, "native-http") else {
        return (StatusCode::FORBIDDEN, Json(json!({})));
    };
    let expected = query.get("profile").map(|s| {
        if s == "default" {
            fake.home.as_ref().clone()
        } else {
            fake.home.join("profiles").join(s)
        }
    });
    if expected.as_deref() != Some(Path::new(&profile)) {
        return (StatusCode::FORBIDDEN, Json(json!({})));
    }
    (StatusCode::OK, Json(json!({"profile":profile})))
}
async fn websocket(
    State(fake): State<Fake>,
    headers: HeaderMap,
    ws: WebSocketUpgrade,
) -> axum::response::Response {
    let value = headers
        .get("sec-websocket-protocol")
        .and_then(|h| h.to_str().ok())
        .unwrap_or("");
    let ticket = value
        .split(',')
        .map(str::trim)
        .find_map(|s| s.strip_prefix("hermes-gateway-ticket."))
        .unwrap_or("");
    let Some(profile) = redeem(&fake, ticket, "interactive") else {
        return StatusCode::FORBIDDEN.into_response();
    };
    if headers.contains_key("origin") {
        return StatusCode::FORBIDDEN.into_response();
    }
    ws.protocols(["hermes-gateway-v1"]).on_upgrade(move |mut ws| async move {
        while let Some(Ok(Message::Text(text))) = ws.recv().await {
            let request: Value = serde_json::from_str(&text).unwrap();
            let wanted = request["params"]["profile"].as_str();
            let name = Path::new(&profile).file_name().unwrap().to_str().unwrap();
            let reply = if wanted.is_some_and(|p| p != profile && p != name && p != "current") {
                json!({"jsonrpc":"2.0","id":request["id"],"error":{"code":-32602,"message":"profile_mismatch"}})
            } else { json!({"jsonrpc":"2.0","id":request["id"],"result":{"profile_id":profile}}) };
            if ws.send(Message::Text(reply.to_string())).await.is_err() { break; }
            if request["method"] == "session.resume" {
                let _ = ws.send(Message::Text(json!({"jsonrpc":"2.0","method":"session.event","params":{"profile_id":profile}}).to_string())).await;
            }
        }
    })
}
#[tokio::test]
async fn real_private_control_http_ws_dials_are_profile_bound() {
    let f = Fixture::new().await;
    let g = Gateway::discover(&f.home).await.unwrap();
    assert_eq!(
        g.profiles()
            .await
            .unwrap()
            .iter()
            .map(|p| p.name.as_str())
            .collect::<Vec<_>>(),
        ["default", "alpha", "beta"]
    );
    for name in ["alpha", "beta"] {
        let c = g.select(name).unwrap();
        assert_eq!(
            c.get_json("/api/config").await.unwrap()["profile"],
            c.profile_id().to_str().unwrap()
        );
        let mut socket = c.connect_ws().await.unwrap();
        for method in [
            "session.list",
            "session.history",
            "prompt.submit",
            "session.resume",
        ] {
            socket
                .send(tokio_tungstenite::tungstenite::Message::Text(
                    json!({"jsonrpc":"2.0","id":1,"method":method,"params":{}}).to_string(),
                ))
                .await
                .unwrap();
            let reply: Value =
                serde_json::from_str(&socket.next().await.unwrap().unwrap().into_text().unwrap())
                    .unwrap();
            assert_eq!(
                reply["result"]["profile_id"],
                c.profile_id().to_str().unwrap()
            );
            if method == "session.resume" {
                let event: Value = serde_json::from_str(
                    &socket.next().await.unwrap().unwrap().into_text().unwrap(),
                )
                .unwrap();
                assert_eq!(
                    event["params"]["profile_id"],
                    c.profile_id().to_str().unwrap()
                );
            }
        }
        socket.send(tokio_tungstenite::tungstenite::Message::Text(json!({"jsonrpc":"2.0","id":2,"method":"session.list","params":{"profile":if name=="alpha" {"beta"} else {"alpha"}}}).to_string())).await.unwrap();
        let reply: Value =
            serde_json::from_str(&socket.next().await.unwrap().unwrap().into_text().unwrap())
                .unwrap();
        assert_eq!(reply["error"]["message"], "profile_mismatch");
        assert!(c.get_json("/api/gateway/restart").await.is_err());
    }
    assert!(g.select("unknown").is_err());
    assert!(g.select("../beta").is_err());
    assert!(f.fake.grants.lock().unwrap().is_empty());
    assert!(f
        .fake
        .requests
        .lock()
        .unwrap()
        .iter()
        .all(|r| matches!(r["verb"].as_str(), Some("identify" | "session-ticket"))));
}
#[tokio::test]
async fn missing_gateway_never_creates_storage_or_starts_a_process() {
    let root = std::env::temp_dir().join("karga-hermes-absent-never-create-this");
    assert!(!root.exists());
    assert_eq!(
        Gateway::discover(&root).await.unwrap_err(),
        Error::Unavailable
    );
    assert!(!root.exists());
}
#[tokio::test]
async fn descriptors_refuse_stale_pid_protocol_state_origin_and_scope() {
    let f = Fixture::new().await;
    let g = Gateway::discover(&f.home).await.unwrap();
    let mut base = serde_json::to_value(json!({"protocol":1,"runtime_protocol":1,"kind":"hermes-gateway",
        "pid":g.peer.pid,"start_time":g.peer.start,"hermes_home":f.home,
        "instance_id":"fixture-instance","authority_epoch":1,"state":"ready",
        "api_origin":g.descriptor.api_origin,"supervisor":"none","capabilities":["session-authority-v1"],
        "served_profiles":[{"home":f.home,"profile_id":f.home}]})).unwrap();
    for (key, value) in [
        ("pid", json!(0)),
        ("start_time", json!(0)),
        ("protocol", json!(99)),
        ("runtime_protocol", json!(true)),
        ("runtime_protocol", json!(2)),
        ("state", json!("draining")),
        ("authority_epoch", json!(0)),
        ("kind", json!("other")),
        ("instance_id", json!("\u{001b}secret")),
        (
            "api_origin",
            json!("http://secret:credential@127.0.0.1:1234"),
        ),
        ("api_origin", json!("http://example.com:1234")),
        ("api_origin", json!("http://127.0.0.1:1234/?token=secret")),
        ("served_profiles", json!([])),
        ("capabilities", json!([])),
    ] {
        let old = base[key].take();
        base[key] = value;
        *f.fake.replies.lock().unwrap() = Some(base.clone());
        let error = Gateway::discover(&f.home).await.unwrap_err();
        assert!(!error.to_string().contains("credential"));
        assert!(!error.to_string().contains("secret"));
        base[key] = old;
    }
}
#[tokio::test]
async fn changed_instance_and_bad_ticket_never_reach_http() {
    let f = Fixture::new().await;
    let g = Gateway::discover(&f.home).await.unwrap();
    for result in [
        json!({"ticket":"secret","runtime_protocol":1,"profile_id":f.home,"instance_id":"wrong","expires_in_seconds":30}),
        json!({"ticket":"secret\r\nInjected: yes","runtime_protocol":1,"profile_id":f.home,"instance_id":"fixture-instance","expires_in_seconds":30}),
    ] {
        *f.fake.replies.lock().unwrap() = Some(result);
        assert!(g
            .select("default")
            .unwrap()
            .get_json("/api/profiles")
            .await
            .is_err());
    }
    assert!(f.fake.grants.lock().unwrap().is_empty());
}
#[tokio::test]
async fn hostile_socket_symlink_permissions_and_fifo_pointer_fail_closed() {
    let f = Fixture::new().await;
    fs::set_permissions(
        f.home.join("gateway.sock"),
        fs::Permissions::from_mode(0o666),
    )
    .unwrap();
    assert_eq!(
        Gateway::discover(&f.home).await.unwrap_err(),
        Error::UnsafeControl
    );
    fs::remove_file(f.home.join("gateway.sock")).unwrap();
    symlink("/tmp/foreign", f.home.join("gateway.sock")).unwrap();
    assert_eq!(
        Gateway::discover(&f.home).await.unwrap_err(),
        Error::UnsafeControl
    );
    fs::remove_file(f.home.join("gateway.sock")).unwrap();
    rustix::fs::mknodat(
        rustix::fs::CWD,
        f.home.join("gateway.sock.path"),
        rustix::fs::FileType::Fifo,
        rustix::fs::Mode::from_raw_mode(0o600),
        0,
    )
    .unwrap();
    assert_eq!(
        Gateway::discover(&f.home).await.unwrap_err(),
        Error::UnsafeControl
    );
}
#[test]
fn bare_loopback_origins_and_default_root_selection_are_strict() {
    for good in ["http://127.0.0.1:9119", "https://[::1]:1234"] {
        assert!(origin(good).is_ok());
    }
    for bad in [
        "http://localhost:9119",
        "http://127.0.0.1:9119/api",
        "http://@127.0.0.1:9119",
        "http://127.0.0.1:9119#secret",
        "http://127.0.0.1:9119?token=secret",
        "http://100.64.0.1:9119",
    ] {
        assert!(origin(bad).is_err());
    }
    let home = Path::new("/synthetic/home");
    assert_eq!(default_home(home, None).unwrap(), home.join(".hermes"));
    assert_eq!(
        default_home(
            home,
            Some(Path::new("/synthetic/home/.hermes/profiles/alpha"))
        )
        .unwrap(),
        home.join(".hermes")
    );
    assert_eq!(
        default_home(home, Some(Path::new("/synthetic/custom/profiles/alpha"))).unwrap(),
        Path::new("/synthetic/custom")
    );
    assert!(default_home(home, Some(Path::new("relative"))).is_err());
}
#[test]
fn loose_profile_folders_are_listed_then_repaired_only_where_owned() {
    use std::os::unix::fs::PermissionsExt;
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let root = std::env::temp_dir().join(format!("karga-loose-{}-{nanos}", std::process::id()));
    let home = root.join(".hermes");
    let profiles = home.join("profiles");
    let work = profiles.join("work");
    let private = profiles.join("private");
    let hidden = profiles.join(".deleted");
    for dir in [&work, &private, &hidden] {
        fs::create_dir_all(dir).unwrap();
    }
    for (dir, mode) in [
        (&root, 0o700),
        (&home, 0o700),
        (&profiles, 0o775),
        (&work, 0o775),
        (&private, 0o700),
        (&hidden, 0o775),
    ] {
        fs::set_permissions(dir, fs::Permissions::from_mode(mode)).unwrap();
    }
    let loose = loose_folders(&home);
    let paths: Vec<PathBuf> = loose.iter().map(|f| f.path.clone()).collect();
    assert!(paths.contains(&profiles));
    assert!(paths.contains(&work));
    assert!(!paths.contains(&private), "private folders are not loose");
    assert!(
        !paths.contains(&hidden),
        "hidden Hermes folders are not checked"
    );
    assert!(
        loose.iter().all(|f| f.owned),
        "these folders belong to this test user"
    );
    let changed = repair_loose_folders(&home).unwrap();
    assert!(changed.contains(&profiles) && changed.contains(&work));
    assert_eq!(
        fs::metadata(&profiles).unwrap().permissions().mode() & 0o777,
        0o755
    );
    assert_eq!(
        fs::metadata(&work).unwrap().permissions().mode() & 0o777,
        0o755
    );
    assert_eq!(
        fs::metadata(&hidden).unwrap().permissions().mode() & 0o777,
        0o775
    );
    assert!(loose_folders(&home).is_empty());
    fs::remove_dir_all(&root).unwrap();
}
#[tokio::test]
async fn a_refused_control_request_keeps_the_step_and_hermes_class_and_nothing_of_its_message() {
    let f = Fixture::new().await;
    // Hermes names the class, then a message that may hold a path: only the class is kept.
    // As Hermes sends a refusal: the request's id and the protocol ride along.
    *f.fake.replies.lock().unwrap() = Some(json!({"ok": false, "error": "PermissionError: stale runtime instance at /home/someone/.hermes", "protocol": 1, "id": 1}));
    let error = Gateway::discover(&f.home).await.unwrap_err();
    assert_eq!(
        error,
        Error::Refused(Refusal::Control {
            request: ControlRequest::Identify,
            class: "PermissionError".into()
        })
    );
    let Error::Refused(refusal) = &error else { unreachable!() };
    assert_eq!(
        refusal.what(None),
        "Gateway discovery: the control socket refused identify (PermissionError)."
    );
    assert_eq!(refusal.advice(), "See Hermes' gateway log, then check again.");
    assert!(!format!("{error} {}", refusal.what(None)).contains("someone"));

    let f = Fixture::new().await;
    let g = Gateway::discover(&f.home).await.unwrap();
    assert_eq!(g.version(), Some("0.23.4"));
    assert_eq!(g.summary(), "gateway ready (none)");
    assert_eq!(g.api(), g.descriptor.api_origin.trim_start_matches("http://"));
    *f.fake.replies.lock().unwrap() =
        Some(json!({"ok": false, "error": "unknown verb: 'session-ticket'", "protocol": 1, "id": 1}));
    assert_eq!(
        g.profiles().await.unwrap_err(),
        Error::Refused(Refusal::Control {
            request: ControlRequest::SessionTicket,
            class: UNKNOWN_VERB.into()
        })
    );
    // A sound envelope around a ticket of the wrong length: that is the ticket's shape.
    *f.fake.replies.lock().unwrap() = Some(json!({"ticket": "too-short", "runtime_protocol": 1, "instance_id": "fixture-instance", "profile_id": f.home, "expires_in_seconds": 30}));
    assert_eq!(
        g.profiles().await.unwrap_err(),
        Error::Refused(Refusal::Ticket)
    );
    // Neither refusal reached the API: no ticket was granted.
    assert!(f.fake.grants.lock().unwrap().is_empty());
}
#[tokio::test]
async fn an_api_refusal_and_a_refused_handshake_keep_their_status() {
    let f = Fixture::new().await;
    let g = Gateway::discover(&f.home).await.unwrap();
    for status in [
        StatusCode::UNAUTHORIZED,
        StatusCode::NOT_FOUND,
        StatusCode::SERVICE_UNAVAILABLE,
    ] {
        *f.fake.http_status.lock().unwrap() = Some(status);
        assert_eq!(
            g.profiles().await.unwrap_err(),
            Error::Refused(Refusal::Http {
                route: HttpRoute::Profiles,
                status: status.as_u16()
            })
        );
    }
    *f.fake.http_status.lock().unwrap() = None;
    // A ticket with the right shape that the API never granted: the handshake is refused, with its status.
    *f.fake.replies.lock().unwrap() = Some(json!({"ticket": "0123456789abcdef0123456789abcdef", "runtime_protocol": 1, "instance_id": "fixture-instance", "profile_id": f.home, "expires_in_seconds": 30}));
    let refused = match g.select("default").unwrap().connect_ws().await {
        Err(error) => error,
        Ok(_) => panic!("a ticket the API does not know must not open the chat socket"),
    };
    assert_eq!(refused, Error::Refused(Refusal::Handshake { status: 403 }));
    let Error::Refused(refusal) = &refused else {
        unreachable!()
    };
    assert_eq!(
        refusal.what(None),
        "Chat connection: the handshake was answered with HTTP 403."
    );
}
#[tokio::test]
async fn only_a_version_in_its_own_shape_is_kept_from_the_identify_answer() {
    let f = Fixture::new().await;
    let g = Gateway::discover(&f.home).await.unwrap();
    let mut payload = json!({"protocol":1,"runtime_protocol":1,"kind":"hermes-gateway","pid":g.peer.pid,"start_time":g.peer.start,"hermes_home":f.home,"instance_id":"fixture-instance","authority_epoch":1,"state":"ready","api_origin":g.descriptor.api_origin,"supervisor":"none","capabilities":["session-authority-v1"],"served_profiles":[{"home":f.home,"profile_id":f.home}]});
    for (said, kept) in [
        ("0.23.4", Some("0.23.4")),
        ("0.23.4+hermes", Some("0.23.4+hermes")),
        ("/home/someone (0.2)", None),
        ("", None),
        ("v0.23.4", None),
        ("0.23.4\nsecret", None),
    ] {
        payload["code_version"] = json!(said);
        *f.fake.replies.lock().unwrap() = Some(payload.clone());
        assert_eq!(Gateway::discover(&f.home).await.unwrap().version(), kept, "{said:?}");
    }
}
