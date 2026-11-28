//! `install-karga.sh` checks the build tools before it builds anything, says how to get what is
//! missing, and ends with a command this shell can run. The real script runs in a sandbox: its own
//! HOME, a copy of the checkout's layout, and a PATH that holds only the tools a case provides.
use std::{
    fs,
    os::unix::fs::{symlink, PermissionsExt},
    path::{Path, PathBuf},
    process::{Command, Output, Stdio},
    sync::atomic::{AtomicUsize, Ordering},
};

static NEXT: AtomicUsize = AtomicUsize::new(0);

/// A cargo that builds nothing and leaves two stand-in programs where the script installs them from.
const STAND_IN_BUILD: &str = "mkdir -p target/release
printf 'karga' > target/release/karga
printf 'karga-core' > target/release/karga-core
chmod 755 target/release/karga target/release/karga-core";

fn script() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("..")
        .join("install-karga.sh")
}

fn text(out: &Output) -> String {
    format!(
        "{}{}",
        String::from_utf8_lossy(&out.stdout),
        String::from_utf8_lossy(&out.stderr)
    )
}

struct Sandbox {
    root: PathBuf,
    /// The PATH a case fills: the stubs and the real tools it names.
    path: PathBuf,
    home: PathBuf,
    /// The script, copied beside the folder it builds in.
    checkout: PathBuf,
}

impl Sandbox {
    fn new() -> Self {
        let root = std::env::temp_dir().join(format!(
            "karga-installer-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        let s = Self {
            home: root.join("home"),
            path: root.join("path"),
            checkout: root.join("karga"),
            root,
        };
        for dir in [&s.home, &s.path, &s.checkout.join("karga-core"), &s.root.join("tmp")] {
            fs::create_dir_all(dir).unwrap();
        }
        fs::copy(script(), s.checkout.join("install-karga.sh")).unwrap();
        s
    }
    /// A program of this name on the sandbox PATH that runs this text and nothing else.
    fn stub(&self, name: &str, body: &str) {
        let file = self.path.join(name);
        fs::write(&file, format!("#!/bin/sh\n{body}\n")).unwrap();
        fs::set_permissions(file, fs::Permissions::from_mode(0o755)).unwrap();
    }
    /// The real tool, by name, on the sandbox PATH.
    fn real(&self, name: &str) {
        for dir in ["/usr/bin", "/bin"] {
            let from = Path::new(dir).join(name);
            if from.is_file() {
                symlink(from, self.path.join(name)).unwrap();
                return;
            }
        }
        panic!("this machine has no {name}");
    }
    /// A file that stands in for an installed program.
    fn program(&self, path: &Path) {
        let file = self.root.join(path);
        fs::create_dir_all(file.parent().unwrap()).unwrap();
        fs::write(&file, "#!/bin/sh\nexit 0\n").unwrap();
        fs::set_permissions(file, fs::Permissions::from_mode(0o755)).unwrap();
    }
    /// The script as a person runs it, with only the sandbox's environment.
    fn run(&self, arg: Option<&str>) -> Output {
        Command::new("/bin/bash")
            .arg(self.checkout.join("install-karga.sh"))
            .args(arg)
            .env_clear()
            .env("HOME", &self.home)
            .env("PATH", &self.path)
            .env("TMPDIR", self.root.join("tmp"))
            .stdin(Stdio::null())
            .output()
            .expect("bash runs the installer")
    }
}
impl Drop for Sandbox {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.root);
    }
}

/// The sandbox as a machine that could build: systemd answers, and nothing is installed yet.
fn machine() -> Sandbox {
    let s = Sandbox::new();
    s.real("uname");
    s.real("tr");
    s.stub("systemctl", "exit 0");
    s
}

/// What a run needs once the checks pass: the tools around the build, a cargo that leaves stand-ins,
/// and a C compiler.
fn buildable(s: &Sandbox) {
    for tool in ["dirname", "mktemp", "grep", "rm", "mkdir", "install", "readlink", "chmod"] {
        s.real(tool);
    }
    s.stub("cargo", STAND_IN_BUILD);
    s.stub("cc", "exit 0");
}

/// A shell that sources the script, so that nothing of it runs, and then runs `body`.
/// The script is `$1`, then `args`.
fn call(body: &str, args: &[&str]) -> String {
    let out = Command::new("/bin/bash")
        .args(["-c", body, "karga-installer-test"])
        .arg(script())
        .args(args)
        .env_clear()
        .env("HOME", "/nowhere")
        .env("PATH", "/usr/bin:/bin")
        .stdin(Stdio::null())
        .output()
        .expect("bash runs");
    assert!(out.status.success(), "{}", text(&out));
    String::from_utf8_lossy(&out.stdout).into_owned()
}

#[test]
fn without_rust_and_a_c_compiler_it_stops_before_building_and_names_both() {
    let s = machine();
    let out = s.run(None);
    let text = text(&out);
    assert_eq!(out.status.code(), Some(1), "{text}");
    assert!(text.contains("Karga needs Rust (cargo) to build, and it was not found."));
    assert!(text.contains("Install it from https://rustup.rs, open a new terminal, then run this again."));
    assert!(text.contains("Karga needs a C compiler named cc to build, and it was not found."));
    assert!(text.contains("Install your distribution's build tools yourself, then run this again:"));
    let packages = [
        "sudo apt install build-essential",
        "sudo dnf install gcc",
        "sudo zypper install gcc",
        "sudo pacman -S --needed base-devel",
        "its C compiler and build tools",
    ];
    assert!(
        packages.iter().any(|p| text.contains(p)),
        "the package line names this machine's distribution: {text}"
    );
    assert!(!text.contains("Building karga"), "nothing is built: {text}");
    assert!(!s.checkout.join("karga-core/target").exists());
}

#[test]
fn rust_installed_by_rustup_but_off_path_says_what_to_run() {
    let s = machine();
    let cargo = s.home.join(".cargo/bin/cargo");
    s.program(&cargo);
    s.real("cc");
    let out = s.run(None);
    let text = text(&out);
    assert_eq!(out.status.code(), Some(1), "{text}");
    assert!(
        text.contains(&format!(
            "Rust is installed at {}, but this shell does not have it on PATH.",
            cargo.display()
        ))
    );
    assert!(text.contains(&format!(
        "Run:  source \"{}\"",
        s.home.join(".cargo/env").display()
    )));
    assert!(text.contains("Then run this again."));
    assert!(!text.contains("rustup.rs"), "{text}");
    assert!(!text.contains("C compiler"), "{text}");
}

#[test]
fn without_a_c_compiler_it_names_the_package_and_nothing_else() {
    let s = machine();
    s.stub("cargo", "exit 0");
    let out = s.run(None);
    let text = text(&out);
    assert_eq!(out.status.code(), Some(1), "{text}");
    assert!(text.contains("Karga needs a C compiler named cc to build, and it was not found."));
    assert!(!text.contains("Rust (cargo)"), "{text}");
    assert!(!text.contains("Building karga"), "{text}");
}

#[test]
fn with_every_tool_it_installs_and_names_the_command_this_shell_can_run() {
    let s = machine();
    buildable(&s);
    let out = s.run(None);
    let text = text(&out);
    assert!(out.status.success(), "{text}");
    let bin = s.home.join(".local/bin");
    for name in ["karga", "karga-core"] {
        let file = bin.join(name);
        assert_eq!(fs::read_to_string(&file).unwrap(), name);
        assert_eq!(fs::metadata(&file).unwrap().permissions().mode() & 0o777, 0o755);
    }
    // ~/.local/bin is not on this shell's PATH, so the next step is the full command.
    assert!(text.contains(&format!(
        "Add {} to your PATH, for example: export PATH=\"{}:$PATH\"",
        bin.display(),
        bin.display()
    )));
    assert!(text.contains(&format!(
        "Next, run:  {} setup   (first time: settings, services, then the phone code)",
        bin.join("karga").display()
    )));
    assert!(text.contains("Hermes was not found on PATH. Install Hermes first: karga setup needs it."));
    assert!(!text.contains("Another karga is first on PATH"), "{text}");
}

#[test]
fn an_update_ends_after_the_install_without_the_first_time_advice() {
    let s = machine();
    buildable(&s);
    let out = s.run(Some("--update"));
    let text = text(&out);
    assert!(out.status.success(), "{text}");
    assert!(text.contains("Installed:"));
    assert!(!text.contains("Next, run:"), "{text}");
    assert!(!text.contains("Hermes was not found"), "{text}");
}

#[test]
fn the_package_line_follows_the_distribution() {
    let dir = std::env::temp_dir().join(format!("karga-os-release-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    let cases = [
        ("ID=ubuntu\nID_LIKE=debian\n", "Debian, Ubuntu, Mint:", "sudo apt install build-essential"),
        ("ID=ubuntu\n", "Debian, Ubuntu, Mint:", "sudo apt install build-essential"),
        (
            "ID=linuxmint\nID_LIKE=\"ubuntu debian\"\n",
            "Debian, Ubuntu, Mint:",
            "sudo apt install build-essential",
        ),
        ("ID=fedora\n", "Fedora, RHEL, Alma, Rocky:", "sudo dnf install gcc"),
        (
            "ID=rocky\nID_LIKE=\"rhel centos fedora\"\n",
            "Fedora, RHEL, Alma, Rocky:",
            "sudo dnf install gcc",
        ),
        (
            "ID=opensuse-tumbleweed\nID_LIKE=\"opensuse suse\"\n",
            "openSUSE:",
            "sudo zypper install gcc",
        ),
        ("ID=manjaro\nID_LIKE=arch\n", "Arch, Manjaro:", "sudo pacman -S --needed base-devel"),
        ("ID=nixos\n", "your distribution:", "its C compiler and build tools"),
    ];
    for (content, label, package) in cases {
        let file = dir.join("os-release");
        fs::write(&file, content).unwrap();
        let line = call("source \"$1\"; c_compiler_hint \"$2\"", &[file.to_str().unwrap()]);
        let line = line.trim_end();
        assert!(line.starts_with(label) && line.ends_with(package), "{content}: {line}");
    }
    // No os-release at all: the general line, and no error.
    let missing = dir.join("missing");
    let line = call("source \"$1\"; c_compiler_hint \"$2\"", &[missing.to_str().unwrap()]);
    let line = line.trim_end();
    assert!(
        line.starts_with("your distribution:") && line.ends_with("its C compiler and build tools"),
        "{line}"
    );
    fs::remove_dir_all(&dir).unwrap();
}

#[test]
fn the_next_step_is_karga_setup_only_when_path_finds_the_karga_just_installed() {
    let s = Sandbox::new();
    let bin = Path::new("bin");
    let other = Path::new("other");
    s.program(&bin.join("karga"));
    s.program(&other.join("karga"));
    let nowere = s.root.join("nowhere");
    fs::create_dir_all(&nowere).unwrap();
    let setup = "source \"$1\"; setup_command \"$2\" \"$3\"";
    let full = format!("{} setup", s.root.join(bin).join("karga").display());

    // ~/.local/bin is on PATH: the short command.
    assert_eq!(
        call(setup, &[s.root.join(bin).to_str().unwrap(), s.root.join(bin).to_str().unwrap()]).trim(),
        "karga setup"
    );
    // It is not: the full command, which works in this shell as it is.
    assert_eq!(
        call(setup, &[s.root.join(bin).to_str().unwrap(), nowere.to_str().unwrap()]).trim(),
        full
    );
    // Another karga is first on PATH: `karga` would run that one, so again the full command, and it is said.
    let shadowing = format!("{}:{}", s.root.join(other).display(), s.root.join(bin).display());
    assert_eq!(call(setup, &[s.root.join(bin).to_str().unwrap(), &shadowing]).trim(), full);
    let said = call(
        "source \"$1\"; shadowed_karga \"$2\" \"$3\"",
        &[s.root.join(bin).to_str().unwrap(), &shadowing],
    );
    assert_eq!(
        said.trim_end(),
        format!(
            "Another karga is first on PATH: {}\nThe one just installed is: {}",
            s.root.join(other).join("karga").display(),
            s.root.join(bin).join("karga").display()
        )
    );
    // The one just installed is first: nothing is said.
    assert_eq!(
        call(
            "source \"$1\"; shadowed_karga \"$2\" \"$3\"",
            &[s.root.join(bin).to_str().unwrap(), s.root.join(bin).to_str().unwrap()]
        ),
        ""
    );
}
