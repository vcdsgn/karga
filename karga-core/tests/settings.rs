//! Cross-process storage ownership and SIGKILL recovery, entirely in a disposable tree.
use std::{
    io::{BufRead, BufReader, Write},
    process::{Child, Command, Stdio},
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use karga_core::settings::{Credentials, Paths, Settings, Store, Validation};
struct ChildGuard(Child);
impl Drop for ChildGuard {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}
#[test]
fn storage_child() {
    let Some(root) = std::env::var_os("KARGA_TEST_STORAGE_ROOT") else {
        return;
    };
    let store = Store::open(&Paths::sandbox(std::path::Path::new(&root)).unwrap()).unwrap();
    store
        .commit(
            None,
            Settings {
                profile: "default".into(),
                create_profile: false,
                dictation: None,
                validation: Validation::Unverified,
                notifications: Default::default(),
            },
            &Credentials::default(),
        )
        .unwrap();
    println!("LOCKED");
    std::io::stdout().flush().unwrap();
    loop {
        std::thread::park();
    }
}
#[test]
fn process_lock_and_committed_generation_survive_killed_writer() {
    let root = std::env::temp_dir().join(format!(
        "karga-process-test-{}-{}",
        std::process::id(),
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    struct Cleanup(std::path::PathBuf);
    impl Drop for Cleanup {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }
    let _cleanup = Cleanup(root.clone());
    let mut child = ChildGuard(
        Command::new(std::env::current_exe().unwrap())
            .args(["--exact", "storage_child", "--nocapture"])
            .env("KARGA_TEST_STORAGE_ROOT", &root)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .unwrap(),
    );
    let output = child.0.stdout.take().unwrap();
    let (send, receive) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        for line in BufReader::new(output).lines().map_while(Result::ok) {
            if line.trim() == "LOCKED" {
                let _ = send.send(());
                break;
            }
        }
    });
    receive
        .recv_timeout(Duration::from_secs(10))
        .expect("child did not acquire storage");
    let paths = Paths::sandbox(&root).unwrap();
    assert!(matches!(
        Store::open(&paths),
        Err(karga_core::settings::Error::Busy)
    ));
    child.0.kill().unwrap();
    child.0.wait().unwrap();
    let store = Store::open(&paths).unwrap();
    assert_eq!(store.load().unwrap().unwrap().settings.profile, "default");
}
