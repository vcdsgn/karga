use super::*;
use std::os::unix::fs::{symlink, PermissionsExt};
struct Root(PathBuf);
impl Root {
    fn new() -> Self {
        let mut random = [0u8; 8];
        getrandom::getrandom(&mut random).unwrap();
        let path = PathBuf::from(format!("/tmp/kgp-{:016x}", u64::from_le_bytes(random)));
        fs::create_dir(&path).unwrap();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o700)).unwrap();
        Self(path)
    }
    fn script(&self, body: &str) -> PathBuf {
        let exe = self.0.join("fake-hermes");
        fs::write(&exe, format!("#!/bin/sh\n{body}\n")).unwrap();
        fs::set_permissions(&exe, fs::Permissions::from_mode(0o700)).unwrap();
        exe
    }
    fn cloned(&self) -> PathBuf {
        let path = self.0.join("profiles/karga");
        fs::create_dir_all(&path).unwrap();
        for p in [&self.0.join("profiles"), &path] {
            fs::set_permissions(p, fs::Permissions::from_mode(0o700)).unwrap();
        }
        fs::write(path.join("SOUL.md"), b"inherited persona").unwrap();
        path
    }
}
impl Drop for Root {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}
#[tokio::test]
async fn argv_explicitly_clones_default_without_shell_alias_channels_or_active_switch() {
    let r = Root::new();
    let exe = r.script("printf '%s\\n' \"$@\"; printf '%s' \"$HERMES_HOME\" >&2");
    let out = run_cli(&exe, &r.0, &prefix(NAME), Duration::from_secs(2))
        .await
        .unwrap();
    let argv = String::from_utf8(out.to_vec()).unwrap();
    assert_eq!(
        argv.lines().collect::<Vec<_>>(),
        [
            "--profile",
            "default",
            "profile",
            "create",
            "karga",
            "--clone-from",
            "default",
            "--no-alias"
        ]
    );
    assert!(!argv.contains("clone-all"));
    assert!(!argv.contains("channels"));
    assert!(!argv.contains("use"));
}
#[tokio::test]
async fn cli_failure_output_limits_and_timeout_are_redacted() {
    let r = Root::new();
    let exe = r.script("printf 'private-secret' >&2; exit 1");
    let e = run_cli(&exe, &r.0, &prefix(NAME), Duration::from_secs(2))
        .await
        .unwrap_err();
    assert_eq!(e, Error::CreationFailed);
    assert!(!e.to_string().contains("private-secret"));
    let exe = r.script("exec /bin/sleep 10");
    assert_eq!(
        run_cli(&exe, &r.0, &prefix(NAME), Duration::from_millis(30))
            .await
            .unwrap_err(),
        Error::CreationUncertain
    );
    let exe = r.script("/usr/bin/head -c 65537 /dev/zero");
    assert_eq!(
        run_cli(&exe, &r.0, &prefix(NAME), Duration::from_secs(2))
            .await
            .unwrap_err(),
        Error::CreationUncertain
    );
}
#[test]
fn persona_only_replaces_regular_cloned_file_privately_and_atomically() {
    let r = Root::new();
    assert!(ensure_absent(&r.0, NAME).is_ok());
    let path = r.cloned();
    assert_eq!(ensure_absent(&r.0, NAME), Err(Error::ProfileExists));
    write_persona(&r.0, NAME).unwrap();
    assert_eq!(fs::read_to_string(path.join("SOUL.md")).unwrap(), PERSONA);
    assert_eq!(
        fs::metadata(path.join("SOUL.md")).unwrap().mode() & 0o777,
        0o600
    );
    assert_eq!(fs::read_dir(path).unwrap().count(), 1);
}
#[test]
fn existing_or_broken_link_profile_is_never_created_over() {
    let r = Root::new();
    fs::create_dir(r.0.join("profiles")).unwrap();
    fs::set_permissions(r.0.join("profiles"), fs::Permissions::from_mode(0o700)).unwrap();
    symlink("/tmp/absent-karga-target", r.0.join("profiles/karga")).unwrap();
    assert_eq!(ensure_absent(&r.0, NAME), Err(Error::ProfileExists));
    assert!(write_persona(&r.0, NAME).is_err());
}
#[test]
fn a_second_identitys_profile_is_guarded_on_its_own() {
    // The daily `karga` and an identity's `karga-dev` never block or stand in for each other (K67).
    let r = Root::new();
    fs::create_dir(r.0.join("profiles")).unwrap();
    fs::set_permissions(r.0.join("profiles"), fs::Permissions::from_mode(0o700)).unwrap();
    symlink("/tmp/absent-karga-target", r.0.join("profiles/karga")).unwrap();
    assert_eq!(ensure_absent(&r.0, NAME), Err(Error::ProfileExists));
    assert!(ensure_absent(&r.0, "karga-dev").is_ok());
    assert!(!prefix("karga-dev").contains(&NAME), "the command names the identity's profile");
    assert_eq!(prefix("karga-dev")[4], "karga-dev");
    assert_eq!(prefix(NAME)[4], NAME);
}
#[test]
fn persona_rejects_symlink_hardlink_and_fifo_without_modifying_victim() {
    let r = Root::new();
    let path = r.cloned();
    let victim = r.0.join("victim");
    fs::write(&victim, b"untouched").unwrap();
    fs::remove_file(path.join("SOUL.md")).unwrap();
    symlink(&victim, path.join("SOUL.md")).unwrap();
    assert!(write_persona(&r.0, NAME).is_err());
    fs::remove_file(path.join("SOUL.md")).unwrap();
    fs::hard_link(&victim, path.join("SOUL.md")).unwrap();
    assert!(write_persona(&r.0, NAME).is_err());
    fs::remove_file(path.join("SOUL.md")).unwrap();
    rfs::mknodat(
        rfs::CWD,
        path.join("SOUL.md"),
        rfs::FileType::Fifo,
        Mode::from_raw_mode(0o600),
        0,
    )
    .unwrap();
    assert!(write_persona(&r.0, NAME).is_err());
    assert_eq!(fs::read(victim).unwrap(), b"untouched");
}
