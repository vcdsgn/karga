//! The real binary, end to end: boot fail-fast (F13), pairing CLI with proof
//! of possession (F11), live allowlist reload, SIGTERM drain (F9), and log
//! redaction (F7.4). All instances bind 127.0.0.1 ephemeral ports.
#![allow(dead_code)]

use crate::common::*;
use futures_util::{SinkExt, StreamExt};
use std::net::SocketAddr;
use std::os::unix::fs::PermissionsExt;
use std::path::PathBuf;
use std::time::Duration;
use tokio_tungstenite::tungstenite::Message as TM;

fn addr(port: u16) -> SocketAddr {
    SocketAddr::from(([127, 0, 0, 1], port))
}

// ── Boot fail-fast (AUDIT F13) ─────────────────────────────────────────────

#[tokio::test]
async fn boot_fails_fast_on_empty_token() {
    let dir = temp_dir("boot-empty-token");
    let cfg = dir.join("c.toml");
    std::fs::write(
        &cfg,
        format!(
            "bind = \"127.0.0.1:{}\"\nupstream = \"ws://127.0.0.1:1/api/ws\"\ndevices = []\n",
            reserve_port()
        ),
    )
    .unwrap();
    let out = tokio::process::Command::new(bin_path())
        .arg("serve")
        .env("KARGA_CONFIG", &cfg)
        .env_remove("KARGA_DASHBOARD_TOKEN")
        .output()
        .await
        .expect("spawn serve");
    assert!(!out.status.success(), "empty token must refuse to boot");
    let err = String::from_utf8_lossy(&out.stderr);
    assert!(err.contains("dashboard_token is empty"), "stderr: {err}");
}

#[tokio::test]
async fn boot_fails_fast_on_wildcard_bind() {
    let dir = temp_dir("boot-wildcard");
    let cfg = dir.join("c.toml");
    for bind in ["0.0.0.0:0", "[::]:0"] {
        std::fs::write(
            &cfg,
            format!(
                "bind = \"{bind}\"\nupstream = \"ws://127.0.0.1:1/api/ws\"\ndashboard_token = \"t\"\ndevices = []\n"
            ),
        )
        .unwrap();
        let out = tokio::process::Command::new(bin_path())
            .arg("serve")
            .env("KARGA_CONFIG", &cfg)
            .output()
            .await
            .expect("spawn serve");
        assert!(
            !out.status.success(),
            "wildcard bind {bind} must refuse to boot"
        );
        let err = String::from_utf8_lossy(&out.stderr);
        assert!(err.contains("refusing wildcard bind"), "stderr: {err}");
    }
}

#[tokio::test]
async fn boot_fails_fast_on_token_in_upstream_url() {
    let dir = temp_dir("boot-url-token");
    let cfg = dir.join("c.toml");
    std::fs::write(
        &cfg,
        format!(
            "bind = \"127.0.0.1:{}\"\nupstream = \"ws://127.0.0.1:1/api/ws?token=abc\"\ndashboard_token = \"t\"\ndevices = []\n",
            reserve_port()
        ),
    )
    .unwrap();
    let out = tokio::process::Command::new(bin_path())
        .arg("serve")
        .env("KARGA_CONFIG", &cfg)
        .output()
        .await
        .expect("spawn serve");
    assert!(
        !out.status.success(),
        "token in upstream URL must refuse to boot"
    );
    let err = String::from_utf8_lossy(&out.stderr);
    assert!(err.contains("must not carry a token"), "stderr: {err}");
}

// ── Pairing CLI (AUDIT F11) ────────────────────────────────────────────────

fn cli_config(dir: &PathBuf, tag: &str) -> PathBuf {
    write_serve_config(
        dir,
        tag,
        &[],
        &ServeConfigTmpl {
            idle_secs: 300,
            token_in_file: Some("t".into()),
            upstream: None,
        },
    )
    .0
}

#[tokio::test]
async fn pair_cli_proves_possession_and_writes_0600() {
    let dir = temp_dir("pair-happy");
    let cfg = cli_config(&dir, "pair");
    let sk = test_key(4);

    let (code, out, err) = run_pair_cli(&cfg, "tablet", &pubkey_b64(&sk), Some(&sk)).await;
    assert_eq!(code, Some(0), "stdout={out} stderr={err}");
    assert!(out.contains("paired"), "stdout: {out}");

    let raw = std::fs::read_to_string(&cfg).unwrap();
    assert!(
        raw.contains(&pubkey_b64(&sk)),
        "key must be in config: {raw}"
    );
    assert!(raw.contains("name = \"tablet\""), "named entry: {raw}");
    let mode = std::fs::metadata(&cfg).unwrap().permissions().mode();
    assert_eq!(mode & 0o777, 0o600, "config must be 0600 after a rewrite");

    let (code, out, _) = run_cli(&["list"], &cfg).await;
    assert_eq!(code, Some(0));
    assert!(out.contains("tablet"), "list: {out}");
}

#[tokio::test]
async fn pair_cli_rejects_wrong_signature_and_touches_nothing() {
    let dir = temp_dir("pair-bad");
    let cfg = cli_config(&dir, "pair");
    let victim = test_key(5);
    let imposter = test_key(6);
    let before = std::fs::read_to_string(&cfg).unwrap();

    // Imposter signs; victim's key is what would be admitted.
    let (code, out, err) =
        run_pair_cli(&cfg, "tablet", &pubkey_b64(&victim), Some(&imposter)).await;
    assert_ne!(code, Some(0), "imposter must not pair");
    assert!(
        format!("{out}{err}").contains("proof of possession failed"),
        "out={out} err={err}"
    );
    let after = std::fs::read_to_string(&cfg).unwrap();
    assert_eq!(before, after, "failed pair must not touch the config");
}

#[tokio::test]
async fn pair_cli_rejects_invalid_name() {
    let dir = temp_dir("pair-name");
    let cfg = cli_config(&dir, "pair");
    let (code, _out, err) = run_cli(&["pair", "bad name!", "AAAA"], &cfg).await;
    assert_ne!(code, Some(0), "invalid name must be refused");
    assert!(err.contains("invalid name"), "stderr: {err}");
}

#[tokio::test]
async fn unpair_cli_roundtrip() {
    let dir = temp_dir("unpair");
    let cfg = cli_config(&dir, "unpair");
    let sk = test_key(7);

    let (code, _, err) = run_pair_cli(&cfg, "phone", &pubkey_b64(&sk), Some(&sk)).await;
    assert_eq!(code, Some(0), "{err}");

    let (code, _, _) = run_cli(&["unpair", "phone"], &cfg).await;
    assert_eq!(code, Some(0));
    let (_, out, _) = run_cli(&["list"], &cfg).await;
    assert!(
        out.contains("no devices paired"),
        "list after unpair: {out}"
    );

    let (code, _, err) = run_cli(&["unpair", "phone"], &cfg).await;
    assert_ne!(code, Some(0), "second unpair must fail");
    assert!(err.contains("no device named"), "stderr: {err}");
}

// ── Live allowlist reload (AUDIT F11) ──────────────────────────────────────

#[tokio::test]
async fn live_reload_pair_admits_and_unpair_revokes_without_bouncing() {
    let dir = temp_dir("reload");
    let ka = test_key(1);
    let kb = test_key(2);
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let (cfg, _port_unused) = write_serve_config(
        &dir,
        "reload",
        &[("phone-a", &ka)],
        &ServeConfigTmpl {
            idle_secs: 300,
            token_in_file: None,
            upstream: Some(format!("ws://127.0.0.1:{}/api/ws", up.addr.port())),
        },
    );
    let (child, port, _log) = spawn_serve_env(&cfg, &[("KARGA_DASHBOARD_TOKEN", TOKEN)]).await;
    wait_ready(port).await;

    let side = addr(port);
    // A is paired at boot and stays connected throughout.
    let mut a = signed_connect(side, &ka).await.expect("A paired at boot");
    a.send(TM::Text(r#""a1""#.into())).await.unwrap();
    assert!(matches!(recv_msg(&mut a, RECV_SLACK).await, TM::Text(t) if t == r#""a1""#));

    // Pair B via the real CLI while the daemon runs.
    let (code, out, err) = run_pair_cli(&cfg, "phone-b", &pubkey_b64(&kb), Some(&kb)).await;
    assert_eq!(code, Some(0), "{out}{err}");

    // Reload polls every 5 s — B must be admitted within ~6 s, no restart.
    // (Kept inside the daemon's actual ≤10 s lifetime — see the ignored
    // qa_fail test below for the lifetime bug itself.)
    let mut b = Err(0u16);
    for _ in 0..24 {
        b = try_signed_connect(side, &kb).await;
        if b.is_ok() {
            break;
        }
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
    let mut b = b.expect("B must be admitted after live reload");
    b.send(TM::Text(r#""b1""#.into())).await.unwrap();
    assert!(matches!(recv_msg(&mut b, RECV_SLACK).await, TM::Text(t) if t == r#""b1""#));

    // A's connection was never bounced.
    a.send(TM::Text(r#""a2""#.into())).await.unwrap();
    assert!(matches!(recv_msg(&mut a, RECV_SLACK).await, TM::Text(t) if t == r#""a2""#));

    drop(child); // kill_on_drop
}

/// Unpair must revoke within the reload window without restarting the daemon
/// and without touching other devices' live connections.
#[tokio::test]
async fn live_reload_unpair_revokes_without_bouncing() {
    let dir = temp_dir("unpair-live");
    let ka = test_key(1);
    let kb = test_key(2);
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let (cfg, _port_unused) = write_serve_config(
        &dir,
        "unpair-live",
        &[("phone-a", &ka), ("phone-b", &kb)],
        &ServeConfigTmpl {
            idle_secs: 300,
            token_in_file: None,
            upstream: Some(format!("ws://127.0.0.1:{}/api/ws", up.addr.port())),
        },
    );
    let (child, port, _log) = spawn_serve_env(&cfg, &[("KARGA_DASHBOARD_TOKEN", TOKEN)]).await;
    wait_ready(port).await;

    let side = addr(port);
    let mut a = signed_connect(side, &ka).await.expect("A paired at boot");
    let mut b = signed_connect(side, &kb).await.expect("B paired at boot");
    let _ = &mut b; // held to observe non-bounce semantics

    // Revoke B via the real CLI while the daemon runs.
    let (code, _, err) = run_cli(&["unpair", "phone-b"], &cfg).await;
    assert_eq!(code, Some(0), "{err}");

    // Reload polls every 5 s — B must be revoked within ~6 s.
    let mut last = 0u16;
    for _ in 0..24 {
        last = match try_signed_connect(side, &kb).await {
            Err(status) => status,
            Ok(ws) => {
                drop(ws); // still admitted — keep polling
                tokio::time::sleep(Duration::from_millis(250)).await;
                continue;
            }
        };
        if last == 401 {
            break;
        }
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
    assert_eq!(
        last, 401,
        "B must be revoked after unpair (last status {last})"
    );

    // A's connection was never bounced.
    a.send(TM::Text(r#""a3""#.into())).await.unwrap();
    assert!(matches!(recv_msg(&mut a, RECV_SLACK).await, TM::Text(t) if t == r#""a3""#));
    let _ = b; // B's old socket; daemon dropped it during revoke or keeps it (both fine)

    drop(child); // kill_on_drop
}

/// F9 regression guard (executable documentation — fixed in B6):
/// the daemon must run indefinitely with no signal; the drain budget arms
/// only when SIGTERM/SIGINT arrives. Asserted against a live subprocess with
/// a keepalive client so idle can never fire.
/// Full analysis: docs/QA.md §lifecycle.
#[tokio::test]
async fn qa_fail_daemon_must_survive_past_10s_without_a_signal() {
    let dir = temp_dir("lifetime");
    let ka = test_key(1);
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let (cfg, _port_unused) = write_serve_config(
        &dir,
        "lifetime",
        &[("phone", &ka)],
        &ServeConfigTmpl {
            idle_secs: 300,
            token_in_file: None,
            upstream: Some(format!("ws://127.0.0.1:{}/api/ws", up.addr.port())),
        },
    );
    let (mut child, port, log) = spawn_serve_env(&cfg, &[("KARGA_DASHBOARD_TOKEN", TOKEN)]).await;
    wait_ready(port).await;

    // A healthy client with 2 s keepalives (idle 300 never fires).
    let cli = signed_connect(addr(port), &ka).await.expect("upgrade");
    let (mut sink, mut stream) = cli.split();
    let pinger = tokio::spawn(async move {
        loop {
            if sink.send(TM::Text(r#""keepalive""#.into())).await.is_err() {
                return;
            }
            tokio::time::sleep(Duration::from_secs(2)).await;
        }
    });

    // The correct behavior: still serving 13 s in (no signal was sent).
    tokio::time::sleep(Duration::from_secs(13)).await;
    let alive = tokio::net::TcpStream::connect(("127.0.0.1", port))
        .await
        .is_ok();
    let logs = String::from_utf8_lossy(&log.lock().unwrap()).to_string();
    assert!(alive, "daemon died without any signal; log:\n{logs}");
    assert!(
        !logs.contains("drain deadline exceeded"),
        "drain deadline fired without a signal; log:\n{logs}"
    );
    // And the proxied path still works.
    let echo = recv_msg(&mut stream, RECV_SLACK).await;
    assert!(matches!(&echo, TM::Text(t) if t == r#""keepalive""#), "{echo:?}");
    pinger.abort();
    // The daemon survived — by design, nothing kills it from inside. Kill it
    // explicitly so the test binary can finish (QA wrote the tail against
    // the dying binary; the fix makes survival real).
    let _ = child.start_kill();
    let _ = child.wait().await;
}

// ── Graceful shutdown drain (AUDIT F9) ─────────────────────────────────────

#[tokio::test]
async fn sigterm_drains_with_1001_shutdown_close_then_exits() {
    let dir = temp_dir("drain");
    let ka = test_key(1);
    let up = FakeUpstream::bind().await;
    up.spawn_echo();
    let (cfg, _port_unused) = write_serve_config(
        &dir,
        "drain",
        &[("phone", &ka)],
        &ServeConfigTmpl {
            idle_secs: 300,
            token_in_file: None,
            upstream: Some(format!("ws://127.0.0.1:{}/api/ws", up.addr.port())),
        },
    );
    let (mut child, port, _log) =
        spawn_serve_env(&cfg, &[("KARGA_DASHBOARD_TOKEN", TOKEN)]).await;
    wait_ready(port).await;

    let mut cli = signed_connect(addr(port), &ka).await.expect("upgrade");
    cli.send(TM::Text(r#""pre-term""#.into())).await.unwrap();
    assert!(matches!(recv_msg(&mut cli, RECV_SLACK).await, TM::Text(t) if t == r#""pre-term""#));

    sigterm(&child);
    let c = recv_msg(&mut cli, Duration::from_secs(6)).await;
    expect_close(&c, 1001, "sidecar shutting down");

    let status = tokio::time::timeout(Duration::from_secs(12), child.wait())
        .await
        .expect("process must exit within the drain budget")
        .expect("wait");
    assert!(status.success(), "clean exit after drain, got {status}");
}

// ── Log redaction (AUDIT F7.4) ─────────────────────────────────────────────

#[tokio::test]
async fn upstream_failure_logs_category_never_the_token() {
    let dir = temp_dir("logredact");
    let ka = test_key(1);
    let dead_upstream = reserve_port(); // nothing listens → connect refused
    let (cfg, _port_unused) = write_serve_config(
        &dir,
        "logredact",
        &[("phone", &ka)],
        &ServeConfigTmpl {
            idle_secs: 300,
            token_in_file: None,
            upstream: Some(format!("ws://127.0.0.1:{dead_upstream}/api/ws")),
        },
    );
    let (mut child, port, log) = spawn_serve_env(&cfg, &[("KARGA_DASHBOARD_TOKEN", TOKEN)]).await;
    wait_ready(port).await;

    let mut cli = signed_connect(addr(port), &ka)
        .await
        .expect("upgrade still succeeds");
    let c = recv_msg(&mut cli, RECV_SLACK).await;
    expect_close(&c, 1011, "upstream unavailable");

    sigterm(&child);
    let _ = tokio::time::timeout(Duration::from_secs(12), child.wait()).await;

    let logs = String::from_utf8_lossy(&log.lock().unwrap()).to_string();
    assert!(
        logs.contains("upstream connect failed"),
        "expected the category-only error line; logs:\n{logs}"
    );
    assert!(!logs.contains(TOKEN), "TOKEN leaked into logs:\n{logs}");
    assert!(
        !logs.contains("token="),
        "token-carrying URL leaked into logs:\n{logs}"
    );
}

// ── CF1: a dictation problem can't brick the bridge ──────────────────────

#[tokio::test]
async fn boot_survives_a_broken_dictation_setup_cf1() {
    // The 28 Oct outage taught that speech settings must never stop the
    // bridge (it crash-looped ~18.7k times). A [dictation] section whose
    // secret file is gone turns dictation off and keeps chat up, with the
    // provider logged once at startup and the key never logged.
    let dir = temp_dir("boot-dictation-broken");
    let ka = test_key(1);
    let (cfg, _port_unused) = write_serve_config(
        &dir,
        "boot-dictation-broken",
        &[("phone", &ka)],
        &ServeConfigTmpl {
            idle_secs: 300,
            token_in_file: None,
            upstream: None,
        },
    );
    // A local provider whose key file is fine and whose secret file is missing.
    let key_file = dir.join("speech.key");
    std::fs::write(&key_file, "speech-qa-key-do-not-log").unwrap();
    let mut toml_src = std::fs::read_to_string(&cfg).unwrap();
    toml_src.push_str(&format!(
        "[dictation]\nprovider = \"local\"\nurl = \"http://127.0.0.1:8905\"\n\
         key_file = \"{}\"\nsecret_file = \"{}\"\n",
        key_file.display(),
        dir.join("missing.secret").display()
    ));
    std::fs::write(&cfg, toml_src).unwrap();
    let (mut child, port, log) =
        spawn_serve_env(&cfg, &[("KARGA_DASHBOARD_TOKEN", TOKEN)]).await;
    wait_ready(port).await; // the listener answering IS the fix

    sigterm(&child);
    let _ = tokio::time::timeout(Duration::from_secs(12), child.wait()).await;
    // tracing wraps field names/`=` in ANSI colour codes (they are
    // invisible in the rendered panic dump) — strip them before the
    // contains() assertions.
    let logs = {
        let raw = String::from_utf8_lossy(&log.lock().unwrap()).to_string();
        let mut clean = String::with_capacity(raw.len());
        let mut it = raw.chars();
        while let Some(c) = it.next() {
            if c == '\u{1b}' {
                // skip ESC [ … m
                if it.next() == Some('[') {
                    for c2 in it.by_ref() {
                        if c2 == 'm' {
                            break;
                        }
                    }
                }
            } else {
                clean.push(c);
            }
        }
        clean
    };
    assert!(logs.contains("dictation config"), "startup [dictation] summary missing:\n{logs}");
    assert!(logs.contains("provider=Local"), "{logs}");
    assert!(logs.contains("dictation is off"), "{logs}");
    assert!(
        !logs.contains("speech-qa-key-do-not-log"),
        "the key must never be logged:\n{logs}"
    );
}

// ── Repo hygiene guard (AUDIT F7 regression) ───────────────────────────────

#[test]
fn tracked_config_carries_no_secret_and_test_key_is_ignored() {
    // The deployed config must keep dashboard_token empty.
    let raw = include_str!("../../config.toml");
    let token_line = raw
        .lines()
        .find(|l| l.trim_start().starts_with("dashboard_token"))
        .expect("dashboard_token line present");
    assert!(
        token_line.contains("\"\""),
        "tracked config must keep the token empty, found: {token_line}"
    );

    let git = |args: &[&str]| {
        String::from_utf8(
            std::process::Command::new("git")
                .args(args)
                .output()
                .expect("git available")
                .stdout,
        )
        .unwrap()
    };
    assert!(
        !git(&["ls-files", "config.toml"]).trim().is_empty(),
        "config.toml must stay tracked (it is the templated, token-less form)"
    );
    assert!(
        git(&["ls-files", ".test_device_key"]).trim().is_empty(),
        ".test_device_key must never be tracked"
    );
}
