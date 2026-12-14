//! KARGA-F17-PIN live probe (opt-in): runs the REAL bundled adapter through the REAL
//! bridge launch path against a REAL disposable Hermes home, so the child's environment
//! is exactly what production uses — not a stub, not a hand-run command.
//!
//! Skipped unless `KARGA_PIN_PROBE_HOME` points at a disposable home that has a live
//! gateway owner (see docs/ORCHESTRATION.md, KARGA-F17-PIN-AUTHORITY for how one is made).
//! It never touches a production home: the home must live under /tmp.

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
        hermes_root: std::path::PathBuf::from(
            std::env::var("KARGA_PIN_PROBE_HERMES_ROOT").unwrap_or_else(|_| "/nonexistent".into()),
        ),
        media: Default::default(),
        push: Default::default(),
        notifications: Default::default(),
    }
}

async fn signed_get(addr: SocketAddr) -> (u16, String) {
    let sk = test_key(1);
    let nonce = fetch_nonce(addr).await;
    let h = format!(
        "x-karga-device: {}\r\nx-karga-nonce: {}\r\nx-karga-sig: {}\r\n",
        pubkey_b64(&sk),
        nonce,
        sign_nonce(&sk, &nonce)
    );
    let mut s = TcpStream::connect(addr).await.unwrap();
    let req = format!("GET /v1/chats/pins HTTP/1.1\r\nHost: qa\r\n{h}Content-Length: 0\r\nConnection: close\r\n\r\n");
    s.write_all(req.as_bytes()).await.unwrap();
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).await.unwrap();
    let raw = String::from_utf8_lossy(&buf).to_string();
    let status = raw.split_whitespace().nth(1).unwrap().parse().unwrap();
    (status, raw.split("\r\n\r\n").nth(1).unwrap_or("").trim().to_string())
}

async fn signed_post(addr: SocketAddr, body: &str) -> (u16, String) {
    signed_http(addr, "POST", body).await
}

/// One signed request to the pin route. `GET` with an empty body is the list call.
async fn signed_http(addr: SocketAddr, method: &str, body: &str) -> (u16, String) {
    let sk = test_key(1);
    let nonce = fetch_nonce(addr).await;
    let h = format!(
        "x-karga-device: {}\r\nx-karga-nonce: {}\r\nx-karga-sig: {}\r\n",
        pubkey_b64(&sk),
        nonce,
        sign_nonce(&sk, &nonce)
    );
    let mut s = TcpStream::connect(addr).await.unwrap();
    let req = format!(
        "{method} /v1/chats/pins HTTP/1.1\r\nHost: qa\r\n{h}Content-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
        body.len(),
        body
    );
    s.write_all(req.as_bytes()).await.unwrap();
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).await.unwrap();
    let raw = String::from_utf8_lossy(&buf).to_string();
    let status = raw.split_whitespace().nth(1).unwrap().parse().unwrap();
    (status, raw.split("\r\n\r\n").nth(1).unwrap_or("").trim().to_string())
}

/// The live tests share PROCESS-global env (`KARGA_PIN_*`), and cargo runs tests on parallel
/// threads: without this lock one test's `remove_var` would 404 the other's next request.
static LIVE: std::sync::Mutex<()> = std::sync::Mutex::new(());

/// K38 (V's decision): Branch accepts ANY local chat, including one the authority has adopted
/// (karga -> desktop/gui, given a local-DM route). Pin/Export keep the strict rule: an adopted chat
/// is refused to them. K37: a resend of the identical intent must replay the SAME child, not be
/// refused as `admission_conflict`, and the retained fence must never reach the client.
#[tokio::test]
async fn live_bridge_branches_an_adopted_local_chat_and_replays_an_exact_retry() {
    let Ok(home) = std::env::var("KARGA_PIN_PROBE_HOME") else {
        eprintln!("SKIP: KARGA_PIN_PROBE_HOME not set (opt-in live probe)");
        return;
    };
    let parent = std::env::var("KARGA_PIN_PROBE_ADOPTED").expect("KARGA_PIN_PROBE_ADOPTED (an adopted local chat id)");
    let _live = LIVE.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    let home = PathBuf::from(&home);
    let canonical = home.canonicalize().unwrap();
    assert!(
        canonical.starts_with("/tmp/") && !canonical.starts_with("/tmp/.."),
        "live probe refuses a home outside /tmp: {}",
        canonical.display()
    );
    let python = std::env::var("KARGA_PIN_PROBE_PYTHON").expect("KARGA_PIN_PROBE_PYTHON");
    // `paired_cfg()` takes the Hermes root from the environment: the probe is pointless without it.
    std::env::var("KARGA_PIN_PROBE_HERMES_ROOT").expect("KARGA_PIN_PROBE_HERMES_ROOT");

    // A throwaway ledger, so the test never reads or writes a real bridge's retained fences.
    let dir = std::env::temp_dir().join(format!("karga-live-branch-{}", std::process::id()));
    let _ = std::fs::create_dir_all(&dir);

    unsafe {
        std::env::set_var("KARGA_PIN_HERMES_HOME", &canonical);
        std::env::set_var("KARGA_PIN_PYTHON", &python);
    }
    let sc = spawn_sidecar_full(paired_cfg()).await;
    let intent = format!(r#"{{"op":"branch","id":"{parent}","request_id":"live-retry-fresh1"}}"#);
    let (st1, first) = signed_post(sc.addr, &intent).await;
    assert_eq!(st1, 200, "body={first}");
    let v1: serde_json::Value = serde_json::from_str(&first).unwrap_or_else(|e| panic!("{e}: {first}"));
    assert_eq!(v1["status"], "ok", "K38: an adopted LOCAL chat must be branchable: {first}");
    assert!(v1.get("fence").is_none(), "the retained fence is the bridge's bookkeeping, never the client's: {first}");
    let child1 = v1["child_id"].as_str().expect("child_id").to_string();

    // The phone lost the reply and resends the identical intent: same request_id, no fence from it.
    let (st2, again) = signed_post(sc.addr, &intent).await;
    unsafe {
        std::env::remove_var("KARGA_PIN_HERMES_HOME");
        std::env::remove_var("KARGA_PIN_PYTHON");
    }
    let _ = std::fs::remove_dir_all(&dir);
    assert_eq!(st2, 200, "the retry's HTTP status (503 = the bridge's adapter launch failed, not a refusal): body={again}");
    let v2: serde_json::Value = serde_json::from_str(&again).unwrap_or_else(|e| panic!("{e}: {again}"));
    assert_eq!(v2["status"], "ok", "an exact retry must replay, not be refused: {again}");
    assert_eq!(v2["child_id"].as_str(), Some(child1.as_str()), "the retry must return the SAME child");

    // The loosening is Branch ONLY (K38): on this very adopted chat, Export must still be refused.
    // (Re-acquire the env the block above removed, and the lock, for one more signed request.)
    unsafe {
        std::env::set_var("KARGA_PIN_HERMES_HOME", &canonical);
        std::env::set_var("KARGA_PIN_PYTHON", &python);
    }
    let (st3, export) = signed_post(sc.addr, &format!(r#"{{"op":"export","id":"{parent}"}}"#)).await;
    unsafe {
        std::env::remove_var("KARGA_PIN_HERMES_HOME");
        std::env::remove_var("KARGA_PIN_PYTHON");
    }
    assert_eq!(st3, 200, "body={export}");
    let v3: serde_json::Value = serde_json::from_str(&export).unwrap_or_else(|e| panic!("{e}: {export}"));
    assert_eq!(v3["status"], "rejected", "K38/K39 loosen Branch and Pin only; Export keeps the strict rule: {export}");
    eprintln!("LIVE OK: Export still refused on the adopted chat");

    // K39: Pin now follows the any-local-chat rule too. On this very adopted chat, a pin must be
    // ACCEPTED. It is fenced by the list's current revision, exactly as the phone sends it.
    {
        unsafe {
            std::env::set_var("KARGA_PIN_HERMES_HOME", &canonical);
            std::env::set_var("KARGA_PIN_PYTHON", &python);
        }
        let (stl, list) = signed_http(sc.addr, "GET", "").await;
        let lv: serde_json::Value = serde_json::from_str(&list).unwrap_or_else(|e| panic!("{e}: {list}"));
        assert_eq!(stl, 200, "body={list}");
        // The list carries each chat's OWN revision (a pin is fenced by the row it changes).
        let revision = lv["sessions"]
            .as_array()
            .unwrap_or_else(|| panic!("list shape: {list}"))
            .iter()
            .find(|s| s["id"].as_str() == Some(parent.as_str()))
            .unwrap_or_else(|| panic!("the adopted chat must be in the list (K38): {list}"))
            ["revision"]
            .as_i64()
            .unwrap_or_else(|| panic!("the listed chat carries its revision: {list}"));
        let pin = format!(r#"{{"op":"pin","id":"{parent}","request_id":"k39-pin-adopted","revision":{revision},"pinned":true}}"#);
        let (st4, pinned) = signed_post(sc.addr, &pin).await;
        unsafe {
            std::env::remove_var("KARGA_PIN_HERMES_HOME");
            std::env::remove_var("KARGA_PIN_PYTHON");
        }
        assert_eq!(st4, 200, "body={pinned}");
        let v4: serde_json::Value = serde_json::from_str(&pinned).unwrap_or_else(|e| panic!("{e}: {pinned}"));
        assert_eq!(v4["status"], "ok", "K39: an adopted LOCAL chat must be pinnable: {pinned}");
        assert!(v4["revision"].as_i64().unwrap_or(0) > revision, "an 'ok' pin returns the advanced revision");
        eprintln!("LIVE OK: adopted chat pinned (K39), revision {revision} -> {}", v4["revision"]);
    }
    eprintln!("LIVE OK: adopted chat branched (child …{}), exact retry replayed the same child", &child1[child1.len().saturating_sub(6)..]);
}

#[tokio::test]
async fn live_bridge_lists_pins_from_a_disposable_home() {
    let Ok(home) = std::env::var("KARGA_PIN_PROBE_HOME") else {
        eprintln!("SKIP: KARGA_PIN_PROBE_HOME not set (opt-in live probe)");
        return;
    };
    let _live = LIVE.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    let home = PathBuf::from(&home);
    let canonical = home.canonicalize().unwrap();
    assert!(
        canonical.starts_with("/tmp/") && !canonical.starts_with("/tmp/.."),
        "live probe refuses a home outside /tmp: {}",
        canonical.display()
    );
    let python = std::env::var("KARGA_PIN_PROBE_PYTHON").expect("KARGA_PIN_PROBE_PYTHON");
    // `paired_cfg()` takes the Hermes root from the environment: the probe is pointless without it.
    std::env::var("KARGA_PIN_PROBE_HERMES_ROOT").expect("KARGA_PIN_PROBE_HERMES_ROOT");

    // Same env knobs the real daemon reads; the handler is the real one.
    unsafe {
        std::env::set_var("KARGA_PIN_HERMES_HOME", &canonical);
        std::env::set_var("KARGA_PIN_PYTHON", &python);
    }
    let sc = spawn_sidecar_full(paired_cfg()).await;
    let (st, body) = signed_get(sc.addr).await;
    unsafe {
        std::env::remove_var("KARGA_PIN_HERMES_HOME");
        std::env::remove_var("KARGA_PIN_PYTHON");
    }
    assert_eq!(st, 200, "body={body}");
    let v: serde_json::Value = serde_json::from_str(&body).unwrap_or_else(|e| panic!("{e}: {body}"));
    assert_eq!(v["status"], "ok", "adapter did not reach the live owner: {body}");
    let sessions = v["sessions"].as_array().expect("sessions array");
    assert!(!sessions.is_empty(), "disposable home has seeded chats");
    for s in sessions {
        assert!(s["pinned"].is_boolean(), "pinned must be a real bool: {s}");
        assert!(s["revision"].is_u64(), "revision must be present: {s}");
    }
    // K38: the list is every LOCAL chat, whatever the authority has relabelled it to. A regression
    // here made a chat vanish from Karga's own drawer right after a successful authority branch,
    // so the probe asks the adapter itself, with Hermes' own reader, which rows are local and
    // compares that with what the bridge listed. No second SQLite dependency: same adapter, same rule.
    let python = std::env::var("KARGA_PIN_PROBE_PYTHON").expect("KARGA_PIN_PROBE_PYTHON");
    let hermes_root = std::env::var("KARGA_PIN_PROBE_HERMES_ROOT").expect("KARGA_PIN_PROBE_HERMES_ROOT");
    let probe = std::process::Command::new(&python)
        .arg("-I").arg("-B").arg("-c")
        // the SAME adapter source the bridge embeds, so the probe cannot drift from what ships.
        // Appended: list the rows the adapter's OWN ownership rule accepts (no second definition).
        .arg(format!(
            "import sys, json; sys.path.insert(0, sys.argv.pop(1));\n{}\n{}",
            crate::chat_pins::ADAPTER,
            concat!(
                "db = SessionDB(db_path=Path(sys.argv[1]) / \"state.db\", read_only=True)\n",
                "try:\n",
                "    rows = db.list_sessions_rich(limit=500, compact_rows=True)\n",
                "    print(json.dumps([r['id'] for r in rows if karga_may_branch(r)]))\n",
                "finally:\n",
                "    db.close()\n",
                "sys.exit(0)\n",
            )
        ))
        .arg(&hermes_root).arg(&canonical)
        .env_clear().env("PATH", "/usr/local/bin:/usr/bin:/bin").env("LANG", "C.UTF-8")
        .env("HOME", canonical.parent().unwrap_or(&canonical)).env("HERMES_HOME", &canonical)
        .output().expect("run the adapter's local-row probe");
    unsafe {
        std::env::remove_var("KARGA_PIN_HERMES_HOME");
        std::env::remove_var("KARGA_PIN_PYTHON");
    }
    let probe_out = String::from_utf8_lossy(&probe.stdout);
    let local_rows: Vec<String> = serde_json::from_str(probe_out.trim().lines().rev().next().unwrap_or("[]"))
        .unwrap_or_else(|e| panic!("local-row probe: {e}; stderr={}", String::from_utf8_lossy(&probe.stderr)));
    let listed: std::collections::HashSet<&str> = sessions.iter().map(|s| s["id"].as_str().unwrap()).collect();
    assert!(!local_rows.is_empty(), "the disposable home has local chats");
    for id in &local_rows {
        assert!(listed.contains(id.as_str()), "local chat {id} must be listed: K38 (a regression here hid a just-branched chat)");
    }
    assert_eq!(listed.len(), local_rows.len(), "the list is exactly the local chats: nothing extra, nothing missing");
    eprintln!("LIVE OK: {} chats listed = every local chat, pinned flags well-formed", sessions.len());
}
