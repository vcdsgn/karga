//! KARGA-F17-PIN: `GET|POST /v1/chats/pins` — the opt-in, signed saved-chat pin route.
//! The route is off (404 after auth) unless the operator sets both `KARGA_PIN_*` env vars;
//! it never starts a gateway and never falls back to the dashboard's unfenced store write.
//! The adapter is stubbed here (a script that echoes the argv it was given), so these tests
//! pin the *bridge* contract: auth, opt-in, method split, body validation, and that the
//! adapter receives exactly the home it was configured and the pin it was handed.

use crate::common::*;
use std::net::SocketAddr;
use std::path::PathBuf;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

fn paired_cfg() -> crate::config::Config {
    crate::config::Config {
        bind: "127.0.0.1:0".to_string(),
        upstream: "ws://127.0.0.1:9119/api/ws".to_string(),
        dashboard_token: TOKEN.to_string(),
        devices: vec![crate::config::DeviceEntry::Named {
            name: "phone".into(),
            key: pubkey_b64(&test_key(1)),
        }],
        idle_timeout_secs: 300,
        dictation: None,
        locale_file: std::path::PathBuf::from("/nonexistent-locale-en.yaml"),
        profile: "default".to_string(),
        bots: vec![],
        hermes_root: std::path::PathBuf::from("/nonexistent-hermes"),
        media: Default::default(),
        push: Default::default(),
        notifications: Default::default(),
    }
}

async fn call(addr: SocketAddr, method: &str, path: &str, body: &str, hdrs: &str) -> (u16, String) {
    let mut s = TcpStream::connect(addr).await.unwrap();
    let req = format!(
        "{method} {path} HTTP/1.1\r\nHost: qa\r\n{hdrs}Content-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    s.write_all(req.as_bytes()).await.unwrap();
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).await.unwrap();
    let raw = String::from_utf8_lossy(&buf).to_string();
    let status = raw.split_whitespace().nth(1).unwrap().parse().unwrap();
    let body = raw.split("\r\n\r\n").nth(1).unwrap_or("").trim().to_string();
    (status, body)
}

async fn signed(addr: SocketAddr, method: &str, path: &str, body: &str) -> (u16, String) {
    let sk = test_key(1);
    let nonce = fetch_nonce(addr).await;
    let h = format!(
        "x-karga-device: {}\r\nx-karga-nonce: {}\r\nx-karga-sig: {}\r\n",
        pubkey_b64(&sk),
        nonce,
        sign_nonce(&sk, &nonce)
    );
    call(addr, method, path, body, &h).await
}

/// A stub adapter: prints a JSON object naming the argv it received, so the test proves
/// the bridge passed the configured home and the pin body through unchanged.
fn stub_adapter(dir: &PathBuf, status: &str) -> PathBuf {
    let script = dir.join("stub_adapter.py");
    std::fs::write(
        &script,
        format!(
            "import sys, json\n\
             len_ = len(sys.argv)\n\
             out = {{\"status\": \"{status}\", \"argv_tail\": sys.argv[2:]}}\n\
             if len_ > 3:\n    out[\"revision\"] = 9\n\
             print(json.dumps(out), flush=True)\n"
        ),
    )
    .unwrap();
    script
}

/// `/bin/sh` wrapper standing in for the configured python: runs the real adapter source
/// only in production; here it just execs the stub, ignoring the `-c` source entirely.
fn stub_python(dir: &PathBuf, script: &PathBuf) -> PathBuf {
    let shim = dir.join("pin-python");
    std::fs::write(
        &shim,
        format!("#!/bin/sh\n[ \"$1\" = -I ] && shift\n[ \"$1\" = -B ] && shift\n[ \"$1\" = -c ] && shift\nshift\nexec /usr/bin/env python3 {} \"$@\"\n", script.display()),
    )
    .unwrap();
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&shim, std::fs::Permissions::from_mode(0o755)).unwrap();
    }
    shim
}

// The route reads its opt-in from the process env; these tests own that env, so they run
// one at a time and restore the previous values on exit.
static ENV_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

struct EnvGuard {
    home: Option<std::ffi::OsString>,
    python: Option<std::ffi::OsString>,
}
impl EnvGuard {
    fn set(home: &PathBuf, python: &PathBuf) -> Self {
        let g = Self {
            home: std::env::var_os("KARGA_PIN_HERMES_HOME"),
            python: std::env::var_os("KARGA_PIN_PYTHON"),
        };
        unsafe {
            std::env::set_var("KARGA_PIN_HERMES_HOME", home);
            std::env::set_var("KARGA_PIN_PYTHON", python);
        }
        g
    }
}
impl Drop for EnvGuard {
    fn drop(&mut self) {
        unsafe {
            for (k, v) in [
                ("KARGA_PIN_HERMES_HOME", &self.home),
                ("KARGA_PIN_PYTHON", &self.python),
            ] {
                match v {
                    Some(v) => std::env::set_var(k, v),
                    None => std::env::remove_var(k),
                }
            }
        }
    }
}

#[tokio::test]
async fn unsigned_is_401_and_the_route_is_404_without_opt_in() {
    let _lock = ENV_LOCK.lock().unwrap();
    let sc = spawn_sidecar_full(paired_cfg()).await;
    let (st, _) = call(sc.addr, "GET", "/v1/chats/pins", "", "").await;
    assert_eq!(st, 401, "unsigned never learns the route exists");
    // Neither env var is set: a signed device gets a 404, never a write path.
    let (st, body) = signed(sc.addr, "GET", "/v1/chats/pins", "").await;
    assert_eq!(st, 404, "{body}");
    let (st, _) = signed(sc.addr, "POST", "/v1/chats/pins", "{}").await;
    assert_eq!(st, 404, "no opt-in means no write path either");
}

#[tokio::test]
async fn list_and_pin_pass_the_configured_home_and_pin_to_the_adapter() {
    let _lock = ENV_LOCK.lock().unwrap();
    let dir = temp_dir("pins-list");
    std::fs::create_dir_all(&dir).unwrap();
    let home = dir.join("home");
    std::fs::create_dir_all(&home).unwrap();
    let script = stub_adapter(&dir, "ok");
    let python = stub_python(&dir, &script);
    let _guard = EnvGuard::set(&home, &python);
    let sc = spawn_sidecar_full(paired_cfg()).await;

    // GET: the adapter is handed the home as argv[2] (after `-c src hermes_root home`).
    let (st, body) = signed(sc.addr, "GET", "/v1/chats/pins", "").await;
    assert_eq!(st, 200, "{body}");
    let v: serde_json::Value = serde_json::from_str(&body).unwrap();
    assert_eq!(v["status"], "ok");
    assert_eq!(
        v["argv_tail"][0].as_str().unwrap(),
        home.to_str().unwrap(),
        "the adapter must be pointed at the configured home, not a guessed one"
    );

    // POST: the pin body reaches the adapter verbatim as argv[3].
    let pin = r#"{"op":"pin","id":"row_1","request_id":"write-1","revision":0,"pinned":true}"#;
    let (st, body) = signed(sc.addr, "POST", "/v1/chats/pins", pin).await;
    assert_eq!(st, 200, "{body}");
    let v: serde_json::Value = serde_json::from_str(&body).unwrap();
    assert_eq!(v["status"], "ok");
    assert_eq!(v["revision"], 9);
    let forwarded: serde_json::Value = serde_json::from_str(v["argv_tail"][1].as_str().unwrap()).unwrap();
    assert_eq!(forwarded["id"], "row_1");
    assert_eq!(forwarded["pinned"], true);
    assert_eq!(forwarded["revision"], 0);
    assert_eq!(forwarded["request_id"], "write-1");
}

#[tokio::test]
async fn an_unfenced_or_over_broad_pin_body_is_refused_before_the_adapter_runs() {
    let _lock = ENV_LOCK.lock().unwrap();
    let dir = temp_dir("pins-reject");
    std::fs::create_dir_all(&dir).unwrap();
    let home = dir.join("home");
    std::fs::create_dir_all(&home).unwrap();
    let script = stub_adapter(&dir, "ok");
    let python = stub_python(&dir, &script);
    let _guard = EnvGuard::set(&home, &python);
    let sc = spawn_sidecar_full(paired_cfg()).await;

    for bad in [
        // no revision: an unfenced write
        r#"{"op":"pin","id":"row_1","request_id":"w","pinned":true}"#,
        // tries to name another profile: not this route's to grant
        r#"{"op":"pin","id":"row_1","request_id":"w","revision":0,"pinned":true,"profile":"other"}"#,
        // path-ish id: never reaches the adapter
        r#"{"op":"pin","id":"../row_1","request_id":"w","revision":0,"pinned":true}"#,
    ] {
        let (st, _) = signed(sc.addr, "POST", "/v1/chats/pins", bad).await;
        assert_eq!(st, 400, "refused before the adapter: {bad}");
    }
}

#[tokio::test]
async fn adapter_statuses_map_onto_the_client_contract() {
    let _lock = ENV_LOCK.lock().unwrap();
    let dir = temp_dir("pins-status");
    std::fs::create_dir_all(&dir).unwrap();
    let home = dir.join("home");
    std::fs::create_dir_all(&home).unwrap();
    let script = stub_adapter(&dir, "unavailable");
    let python = stub_python(&dir, &script);
    let _guard = EnvGuard::set(&home, &python);
    let sc = spawn_sidecar_full(paired_cfg()).await;

    // "unavailable" (no live owner) is passed through as 200 + status, so the client shows
    // "unsupported" copy rather than treating it as a confirmed write.
    let pin = r#"{"op":"pin","id":"row_1","request_id":"write-1","revision":0,"pinned":true}"#;
    let (st, body) = signed(sc.addr, "POST", "/v1/chats/pins", pin).await;
    assert_eq!(st, 200, "{body}");
    let v: serde_json::Value = serde_json::from_str(&body).unwrap();
    assert_eq!(v["status"], "unavailable");
    assert_eq!(v["revision"], 9, "a stubbed revision on an 'unavailable' is still not 'ok'");
}

#[tokio::test]
async fn an_export_intent_reaches_the_adapter_as_op_and_id_only() {
    let _lock = ENV_LOCK.lock().unwrap();
    let dir = temp_dir("pins-export");
    std::fs::create_dir_all(&dir).unwrap();
    let home = dir.join("home");
    std::fs::create_dir_all(&home).unwrap();
    let script = stub_adapter(&dir, "ok");
    let python = stub_python(&dir, &script);
    let _guard = EnvGuard::set(&home, &python);
    let sc = spawn_sidecar_full(paired_cfg()).await;

    let (st, body) = signed(sc.addr, "POST", "/v1/chats/pins", r#"{"op":"export","id":"row_1"}"#).await;
    assert_eq!(st, 200, "{body}");
    let v: serde_json::Value = serde_json::from_str(&body).unwrap();
    assert_eq!(v["status"], "ok");
    let forwarded: serde_json::Value = serde_json::from_str(v["argv_tail"][1].as_str().unwrap()).unwrap();
    assert_eq!(forwarded, serde_json::json!({"op": "export", "id": "row_1"}), "nothing but op and id");

    // K34: the client cannot pick a format or turn redaction off; refused before the adapter runs.
    for bad in [
        r#"{"op":"export","id":"row_1","format":"json"}"#,
        r#"{"op":"export","id":"row_1","redact":false}"#,
    ] {
        let (st, _) = signed(sc.addr, "POST", "/v1/chats/pins", bad).await;
        assert_eq!(st, 400, "refused before the adapter: {bad}");
    }
}
