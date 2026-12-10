//! New operator CLI must never accidentally start the legacy daemon or alter HOME.
use std::process::{Command, Stdio};
fn run(args: &[&str]) -> std::process::Output {
    Command::new(env!("CARGO_BIN_EXE_karga"))
        .args(args)
        .stdin(Stdio::null())
        .output()
        .unwrap()
}
#[test]
fn help_is_plain_and_names_limits() {
    let out = run(&["--help"]);
    assert!(out.status.success());
    let text = String::from_utf8(out.stdout).unwrap();
    assert!(text.contains("preview"));
    assert!(!text.contains('\x1b'));
}
#[test]
fn version_is_available_without_a_tty() {
    assert!(run(&["--version"]).status.success());
}
#[test]
fn version_names_the_commit_it_was_built_from_or_says_none_was_recorded() {
    let out = run(&["--version"]);
    assert!(out.status.success());
    let text = String::from_utf8(out.stdout).unwrap();
    let opening = format!("karga {} (", env!("CARGO_PKG_VERSION"));
    assert!(text.starts_with(&opening), "{text}");
    let inside = text[opening.len()..].trim_end_matches([')', '\n']);
    assert!(
        inside == "no commit recorded"
            || ((4..=40).contains(&inside.len())
                && inside.bytes().all(|b| b.is_ascii_hexdigit())),
        "{text}"
    );
    // Built from a checkout: the stamp is that checkout's HEAD, not an older commit.
    let checkout = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .parent()
        .unwrap();
    if checkout.join(".git").exists() {
        let head = Command::new("git")
            .current_dir(checkout)
            .args(["rev-parse", "--short", "HEAD"])
            .output()
            .unwrap();
        assert_eq!(inside, String::from_utf8(head.stdout).unwrap().trim(), "{text}");
    }
}
#[test]
fn preview_refuses_a_pipe_without_terminal_escape_sequences() {
    let out = run(&["setup", "--preview"]);
    assert!(!out.status.success());
    assert!(out.stdout.is_empty());
    assert!(String::from_utf8(out.stderr)
        .unwrap()
        .contains("needs a terminal"));
}
#[test]
fn unfinished_production_commands_fail_closed() {
    for args in [
        &["setup"][..],
        &["pair"],
        &["serve"],
        &["service", "enable"],
    ] {
        let out = run(args);
        assert!(!out.status.success());
        assert!(out.stdout.is_empty());
    }
}
#[test]
fn sandbox_refuses_a_pipe_before_creating_its_directory() {
    let path = std::env::temp_dir().join(format!(
        "karga-no-tty-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    let out = run(&["setup", "--sandbox", path.to_str().unwrap()]);
    assert!(!out.status.success());
    assert!(out.stdout.is_empty());
    assert!(!path.exists());
    assert!(String::from_utf8(out.stderr)
        .unwrap()
        .contains("needs a terminal"));
}
#[test]
fn sandbox_arguments_fail_without_echoing_paths_or_secrets() {
    for args in [
        &["setup", "--sandbox"][..],
        &["setup", "--sandbox", "relative-secret-path"],
        &["setup", "--sandbox", "/tmp/test", "--preview"],
        &["setup", "--sandbox", "/tmp/../private-secret-path"],
    ] {
        let out = run(args);
        assert!(!out.status.success());
        let error = String::from_utf8(out.stderr).unwrap();
        assert!(!error.contains("secret-path"));
    }
}
#[test]
fn arguments_with_credentials_are_not_echoed() {
    let out = run(&["setup", "--preview", "https://user:password@example.test"]);
    let err = String::from_utf8(out.stderr).unwrap();
    assert!(!err.contains("password"));
}
// A second identity (K67) keeps its own settings: the real `karga` reads them from KARGA_HOME, never from HOME.
fn run_as(args: &[&str], env: &[(&str, &str)]) -> std::process::Output {
    let mut command = Command::new(env!("CARGO_BIN_EXE_karga"));
    command
        .args(args)
        .stdin(Stdio::null())
        .env_remove("KARGA_CONFIG")
        .env_remove("KARGA_HOME");
    for (key, value) in env {
        command.env(key, value);
    }
    command.output().unwrap()
}
fn folder(tag: &str) -> std::path::PathBuf {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let path = std::env::temp_dir().join(format!("karga-operator-{tag}-{}-{nanos}", std::process::id()));
    std::fs::create_dir_all(&path).unwrap();
    path
}

#[test]
fn a_second_identity_reads_its_own_settings_never_the_home_folder() {
    let identity = folder("identity");
    let home = folder("home");
    let key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
    let config = |root: &std::path::Path, phone: &str, port: u16| {
        let dir = root.join(".config/karga");
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(
            dir.join("karga.toml"),
            format!("bind = \"127.0.0.1:{port}\"\n[[devices]]\nname = \"{phone}\"\nkey = \"{key}\"\n"),
        )
        .unwrap();
    };
    config(&identity, "dev-phone", 8914);
    config(&home, "daily-phone", 8904);
    let env = [("HOME", home.to_str().unwrap()), ("KARGA_HOME", identity.to_str().unwrap())];
    let out = run_as(&["devices"], &env);
    assert!(out.status.success(), "{}", String::from_utf8_lossy(&out.stderr));
    let text = String::from_utf8(out.stdout).unwrap();
    assert!(text.contains("dev-phone"), "{text}");
    assert!(!text.contains("daily-phone"), "the daily setup's phones are not this identity's");
    // A relative folder is refused, and nothing falls back to the home folder.
    let out = run_as(&["devices"], &[("HOME", env[0].1), ("KARGA_HOME", "relative-folder")]);
    assert!(!out.status.success());
    let err = String::from_utf8_lossy(&out.stderr);
    assert!(err.contains("KARGA_HOME"), "{err}");
    assert!(!String::from_utf8_lossy(&out.stdout).contains("daily-phone"));
}

#[test]
fn run_is_for_a_second_identity_and_needs_its_settings() {
    let out = run_as(&["run"], &[]);
    assert!(!out.status.success());
    assert!(String::from_utf8_lossy(&out.stderr).contains("KARGA_HOME"));
    let empty = folder("empty");
    let out = run_as(&["run"], &[("KARGA_HOME", empty.to_str().unwrap())]);
    assert!(!out.status.success());
    let err = String::from_utf8_lossy(&out.stderr);
    assert!(err.contains("karga setup"), "{err}");
    // An identity without settings stays empty: nothing is written on the way to the refusal.
    assert_eq!(std::fs::read_dir(&empty).unwrap().count(), 0);
}

#[test]
fn doctor_runs_without_a_gateway_and_says_what_it_saw_without_secrets() {
    // A second identity whose dashboard's socket nobody listens on (the discard port): the report is
    // made all the same, names no token and no URL, and is not a failure — there was nothing to judge.
    let identity = folder("doctor");
    let home = folder("doctor-home");
    let dir = identity.join(".config/karga");
    std::fs::create_dir_all(&dir).unwrap();
    let token = "a-token-that-must-not-be-printed";
    std::fs::write(
        dir.join("karga.toml"),
        format!(
            "bind = \"127.0.0.1:8914\"\nupstream = \"ws://127.0.0.1:9/api/ws\"\nprofile = \"doctor-check\"\ndashboard_token = \"{token}\"\n"
        ),
    )
    .unwrap();
    let out = Command::new(env!("CARGO_BIN_EXE_karga"))
        .args(["doctor"])
        .stdin(Stdio::null())
        .env_remove("KARGA_CONFIG")
        .env_remove("HERMES_HOME")
        .env_remove("KARGA_DASHBOARD_TOKEN")
        .env("HOME", &home)
        .env("KARGA_HOME", &identity)
        .output()
        .unwrap();
    let said = format!(
        "{}{}",
        String::from_utf8_lossy(&out.stdout),
        String::from_utf8_lossy(&out.stderr)
    );
    assert!(out.status.success(), "{said}");
    assert!(said.contains("profile: doctor-check; paired phones: 0"), "{said}");
    assert!(said.contains("nothing listens on the dashboard's socket"), "{said}");
    assert!(
        said.contains("verdict: cannot say whether a phone's chat works: the gateway did not answer."),
        "{said}"
    );
    assert!(!said.contains(token), "the token is never said: {said}");
    assert!(!said.contains("ws://"), "nor the socket's URL: {said}");
    assert!(!said.contains("karga-doctor-home"), "nor a path: {said}");
}

#[test]
fn restart_and_update_refuse_under_a_second_identity() {
    let identity = folder("guards");
    let home = folder("guards-home");
    let env = [("HOME", home.to_str().unwrap()), ("KARGA_HOME", identity.to_str().unwrap())];
    for args in [&["restart"][..], &["update"][..]] {
        let out = run_as(args, &env);
        assert!(!out.status.success(), "{args:?}");
        let err = String::from_utf8_lossy(&out.stderr);
        assert!(err.contains("second identity") && err.contains("karga run"), "{args:?}: {err}");
    }
}
