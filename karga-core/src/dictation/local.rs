//! Local dictation (K51): the requirements check and the karga-whisper install.
//!
//! The check only reads this computer (memory, free disk, CPU, Python). The install runs only after
//! the user chose **Local** in `karga setup` and confirmed: it creates a Python venv, installs
//! karga-whisper's requirements, downloads one model from Hugging Face, writes karga-whisper's private
//! config and token, and starts `karga-whisper.service` bound to loopback.

use std::path::{Path, PathBuf};
use std::process::Command;

use anyhow::{bail, Context, Result};

/// The default model: the balanced choice that fits the minimum machine (K52).
pub const MODEL: &str = "small";
/// Download size of [`MODEL`], shown before the user agrees.
pub const MODEL_DOWNLOAD_MB: u64 = 490;

/// A speech model setup can install, with what it was measured to do (K52, 2026-11-25:
/// `karga-whisper/bench/results/multilingual`, FLEURS en/tr/de, int8, 4 threads). The catalog is data,
/// so a new engine is one more entry; the dots are what setup and the phone show.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct SpeechModel {
    /// The name karga-whisper loads (`[whisper] model`).
    pub id: &'static str,
    /// One or two words on what it is for.
    pub role: &'static str,
    pub download_mb: u64,
    /// Peak memory while transcribing.
    pub memory_mib: u64,
    /// Times faster than real time at 4 threads, the language given.
    pub speed_x: f32,
    /// 1..5 for the indicators: speed, and accuracy from the mean error rate.
    pub speed_dots: u8,
    pub accuracy_dots: u8,
    /// Word error rate in %, English / Turkish / German.
    pub error_rate: [f32; 3],
    /// What this computer needs beyond the base requirements.
    pub min_memory_mib: u64,
    pub min_cpus: usize,
    pub min_disk_mib: u64,
}

pub const MODELS: [SpeechModel; 2] = [
    SpeechModel {
        id: "small",
        role: "Balanced",
        download_mb: 490,
        memory_mib: 611,
        speed_x: 13.3,
        speed_dots: 4,
        accuracy_dots: 3,
        error_rate: [7.0, 20.3, 9.9],
        min_memory_mib: MIN_MEMORY_MIB,
        min_cpus: 2,
        min_disk_mib: MIN_DISK_MIB,
    },
    SpeechModel {
        id: "large-v3-turbo",
        role: "Most accurate",
        download_mb: 1620,
        memory_mib: 1650,
        speed_x: 3.7,
        speed_dots: 2,
        accuracy_dots: 5,
        error_rate: [5.2, 11.1, 3.3],
        min_memory_mib: 8 * 1024,
        min_cpus: 8,
        min_disk_mib: 3 * 1024,
    },
];

/// The catalog entry for an id, or None for a model this karga does not know.
pub fn model(id: &str) -> Option<&'static SpeechModel> {
    MODELS.iter().find(|m| m.id == id)
}

/// "●●●○○": the indicator setup prints (and, later, the phone draws).
pub fn dots(n: u8) -> String {
    (1..=5u8).map(|i| if i <= n { '●' } else { '○' }).collect()
}

/// karga-whisper's systemd user unit.
pub const UNIT: &str = "karga-whisper.service";
/// Where karga-whisper listens. Loopback only: phones reach it through karga-core (K50).
pub const PORT: u16 = 8905;
/// The port karga-whisper listens on for this setup: the daily one, or a second identity's own (K67).
pub fn port() -> u16 {
    crate::identity::port(PORT)
}
/// Minimum memory and free disk (V, 2026-11-25).
pub const MIN_MEMORY_MIB: u64 = 4 * 1024;
pub const MIN_DISK_MIB: u64 = 2 * 1024;
/// Python with `venv` and `ensurepip`; faster-whisper 1.2 needs 3.9+, 3.10 keeps a margin.
pub const MIN_PYTHON: (u32, u32) = (3, 10);

/// What the check read from this computer. Gathered once; the verdict is computed from it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SystemReport {
    pub memory_mib: Option<u64>,
    pub disk_free_mib: Option<u64>,
    pub cpus: usize,
    pub arch: String,
    /// `python3`'s version when it can make a venv, else None.
    pub python: Option<(u32, u32)>,
}

/// One line of the requirements panel.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Requirement {
    pub name: &'static str,
    pub found: String,
    pub needed: String,
    pub ok: bool,
}

impl SystemReport {
    /// Reads this computer. `data_dir` is where the venv and the model will go.
    pub fn gather(data_dir: &Path) -> Self {
        Self {
            memory_mib: memory_mib(),
            disk_free_mib: disk_free_mib(data_dir),
            cpus: std::thread::available_parallelism().map(|n| n.get()).unwrap_or(1),
            arch: std::env::consts::ARCH.to_string(),
            python: python_with_venv(),
        }
    }

    /// A machine that passes, for previews and tests.
    pub fn fixture() -> Self {
        Self {
            memory_mib: Some(16 * 1024),
            disk_free_mib: Some(120 * 1024),
            cpus: 8,
            arch: "x86_64".into(),
            python: Some((3, 12)),
        }
    }

    pub fn requirements(&self) -> Vec<Requirement> {
        let mib = |v: Option<u64>| v.map(gib).unwrap_or_else(|| "unknown".into());
        let arch_ok = matches!(self.arch.as_str(), "x86_64" | "aarch64");
        vec![
            Requirement {
                name: "Memory",
                found: mib(self.memory_mib),
                needed: gib(MIN_MEMORY_MIB),
                ok: self.memory_mib.is_some_and(|m| m >= MIN_MEMORY_MIB),
            },
            Requirement {
                name: "Free disk",
                found: mib(self.disk_free_mib),
                needed: gib(MIN_DISK_MIB),
                ok: self.disk_free_mib.is_some_and(|d| d >= MIN_DISK_MIB),
            },
            Requirement {
                name: "Processor",
                found: format!("{}, {} cores", self.arch, self.cpus),
                needed: "x86_64 or arm64, 2 cores".into(),
                ok: arch_ok && self.cpus >= 2,
            },
            Requirement {
                name: "Python",
                found: match self.python {
                    Some((a, b)) => format!("{a}.{b} with venv"),
                    None => "not found, or no venv module".into(),
                },
                needed: format!("{}.{} with venv", MIN_PYTHON.0, MIN_PYTHON.1),
                ok: self.python.is_some_and(|v| v >= MIN_PYTHON),
            },
        ]
    }

    pub fn passes(&self) -> bool {
        self.requirements().iter().all(|r| r.ok)
    }

    /// Why [model] does not fit this computer, or None when it does.
    pub fn misfit(&self, model: &SpeechModel) -> Option<String> {
        if self.memory_mib.is_some_and(|m| m < model.min_memory_mib) || self.memory_mib.is_none() {
            return Some(format!("needs {} memory", gib(model.min_memory_mib)));
        }
        if self.cpus < model.min_cpus {
            return Some(format!("needs {} cores", model.min_cpus));
        }
        if self.disk_free_mib.is_some_and(|d| d < model.min_disk_mib) || self.disk_free_mib.is_none() {
            return Some(format!("needs {} free disk", gib(model.min_disk_mib)));
        }
        None
    }

    /// The models this computer can run, in catalog order.
    pub fn fitting(&self) -> Vec<&'static SpeechModel> {
        MODELS.iter().filter(|m| self.misfit(m).is_none()).collect()
    }

    /// Decoder threads: half the cores (the box keeps room for Hermes), between 2 and 8.
    pub fn threads(&self) -> usize {
        (self.cpus / 2).clamp(2, 8)
    }
}

fn gib(mib: u64) -> String {
    format!("{:.1} GB", mib as f64 / 1024.0)
}

fn memory_mib() -> Option<u64> {
    let text = std::fs::read_to_string("/proc/meminfo").ok()?;
    parse_mem_total(&text)
}

fn parse_mem_total(meminfo: &str) -> Option<u64> {
    let line = meminfo.lines().find(|l| l.starts_with("MemTotal:"))?;
    let kib: u64 = line.split_whitespace().nth(1)?.parse().ok()?;
    Some(kib / 1024)
}

/// Free space for this user at `dir`, or at its nearest existing parent.
fn disk_free_mib(dir: &Path) -> Option<u64> {
    let mut probe = dir;
    while !probe.exists() {
        probe = probe.parent()?;
    }
    let st = rustix::fs::statvfs(probe).ok()?;
    Some(st.f_bavail.saturating_mul(st.f_frsize) / (1024 * 1024))
}

fn python_with_venv() -> Option<(u32, u32)> {
    let out = Command::new("python3")
        .args(["-c", "import sys, venv, ensurepip; print('%d.%d' % sys.version_info[:2])"])
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    parse_python_version(&String::from_utf8_lossy(&out.stdout))
}

fn parse_python_version(text: &str) -> Option<(u32, u32)> {
    let (a, b) = text.trim().split_once('.')?;
    Some((a.parse().ok()?, b.parse().ok()?))
}

/// karga-whisper's code, built into karga so setup never depends on files beside it.
pub const SERVER_PY: &str = include_str!("../../../karga-whisper/server.py");
pub const REQUIREMENTS_TXT: &str = include_str!("../../../karga-whisper/requirements.txt");

/// Where the local module lives, rooted at a home directory (injected for tests).
pub struct WhisperLayout {
    pub home: PathBuf,
}

impl WhisperLayout {
    /// karga-whisper's code (written by setup), its venv and models.
    pub fn data_dir(&self) -> PathBuf {
        self.home.join(".local/share/karga/whisper")
    }
    pub fn app_dir(&self) -> PathBuf {
        self.data_dir().join("app")
    }
    pub fn venv(&self) -> PathBuf {
        self.data_dir().join("venv")
    }
    pub fn models(&self) -> PathBuf {
        self.data_dir().join("models")
    }
    pub fn config_file(&self) -> PathBuf {
        self.home.join(".config/karga/karga-whisper.toml")
    }
    pub fn unit_file(&self) -> PathBuf {
        self.home.join(".config/systemd/user").join(UNIT)
    }
}

/// karga-whisper's own config. The token is the bearer karga-core presents.
/// Whether [model]'s files are already in karga-whisper's model folder (faster-whisper's Hugging Face cache,
/// `models--<owner>--faster-whisper-<id>` with a snapshot), so setup can say "installed" and skip the download line.
pub fn is_downloaded(layout: &WhisperLayout, model: &str) -> bool {
    let Ok(entries) = std::fs::read_dir(layout.models()) else { return false };
    entries.flatten().any(|e| {
        let name = e.file_name().to_string_lossy().to_string();
        name.starts_with("models--")
            && name.ends_with(&format!("-{model}"))
            && std::fs::read_dir(e.path().join("snapshots")).map(|mut d| d.next().is_some()).unwrap_or(false)
    })
}

/// After a model change, the previous model's files are deleted so a switch does not keep both on disk.
/// Only Hugging Face cache folders (`models--…`) whose name does not end with the kept model are removed.
fn remove_other_models(layout: &WhisperLayout, keep: &str) {
    let Ok(entries) = std::fs::read_dir(layout.models()) else { return };
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().to_string();
        if name.starts_with("models--") && !name.ends_with(&format!("-{keep}")) && entry.path().is_dir() {
            if std::fs::remove_dir_all(entry.path()).is_ok() {
                println!("Removed the previous speech model ({name}).");
            }
        }
    }
}

pub fn render_whisper_config(layout: &WhisperLayout, token: &str, threads: usize, model: &str) -> String {
    let port = port();
    format!(
        "# Written by karga setup. Private (mode 600): it holds karga-whisper's token.\n\
         bind = \"127.0.0.1:{port}\"\n\n[whisper]\nenabled = true\ntoken = \"{token}\"\nport = {port}\n\
         model = \"{model}\"\nlanguage = \"auto\"\ncpu_threads = {threads}\nmodel_dir = \"{}\"\n",
        layout.models().display()
    )
}

pub fn render_whisper_unit(layout: &WhisperLayout) -> String {
    let port = port();
    format!(
        "[Unit]\nDescription=Karga Whisper — local speech to text (127.0.0.1:{port})\n\n\
         [Service]\nEnvironment=KARGA_WHISPER_CONFIG={}\nEnvironment=PYTHONUNBUFFERED=1\n\
         WorkingDirectory={}\nExecStart={} {}\nRestart=on-failure\nRestartSec=5\n\n\
         [Install]\nWantedBy=default.target\n",
        layout.config_file().display(),
        layout.app_dir().display(),
        layout.venv().join("bin/python").display(),
        layout.app_dir().join("server.py").display(),
    )
}

/// A long random token, hex.
pub fn random_hex(bytes: usize) -> Result<String> {
    let mut raw = vec![0u8; bytes];
    getrandom::getrandom(&mut raw).context("generating a token")?;
    Ok(raw.iter().map(|b| format!("{b:02x}")).collect())
}

/// Writes with exact permission bits, creating a private (0700) parent folder.
fn write_file(path: &Path, contents: &str, mode: u32) -> Result<()> {
    use std::io::Write;
    use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt, PermissionsExt};
    if let Some(parent) = path.parent() {
        std::fs::DirBuilder::new().recursive(true).mode(0o700).create(parent)
            .with_context(|| format!("creating {}", parent.display()))?;
    }
    let mut file = std::fs::OpenOptions::new().write(true).create(true).truncate(true).mode(mode).open(path)
        .with_context(|| format!("writing {}", path.display()))?;
    file.write_all(contents.as_bytes())?;
    std::fs::set_permissions(path, std::fs::Permissions::from_mode(mode))?;
    Ok(())
}

fn run(step: &str, cmd: &mut Command) -> Result<()> {
    let status = cmd.status().with_context(|| format!("{step}: could not start"))?;
    if !status.success() {
        bail!("{step} did not finish (exit {}). Nothing else was changed; run karga setup to try again.", status.code().unwrap_or(-1));
    }
    Ok(())
}

/// `karga update`: brings an installed karga-whisper's code up to this karga's. Its config, token, venv and
/// model stay. Python packages are reinstalled only when requirements.txt changed. Returns whether anything
/// changed; a computer without karga-whisper installed is left alone (false).
pub fn refresh_code(layout: &WhisperLayout) -> Result<bool> {
    let server = layout.app_dir().join("server.py");
    let requirements = layout.app_dir().join("requirements.txt");
    let python = layout.venv().join("bin/python");
    if !server.is_file() || !python.is_file() {
        return Ok(false);
    }
    let same = |path: &Path, wanted: &str| std::fs::read_to_string(path).map(|have| have == wanted).unwrap_or(false);
    let code_changed = !same(&server, SERVER_PY);
    let packages_changed = !same(&requirements, REQUIREMENTS_TXT);
    if code_changed {
        write_file(&server, SERVER_PY, 0o644)?;
    }
    if packages_changed {
        write_file(&requirements, REQUIREMENTS_TXT, 0o644)?;
        println!("Updating karga-whisper's Python packages…");
        run(
            "Updating the Python packages",
            Command::new(&python).args(["-m", "pip", "install", "--quiet", "--disable-pip-version-check", "-r"]).arg(&requirements),
        )?;
    }
    Ok(code_changed || packages_changed)
}

/// Installs karga-whisper: venv, requirements, model, config and token, and for the daily setup its service
/// unit. Returns the token karga-core uses. Output from pip and the download is shown, so a slow network is
/// visible. A second identity (K67) gets no unit: it starts the module by hand.
pub fn install(layout: &WhisperLayout, threads: usize, model: &SpeechModel, service: bool) -> Result<String> {
    // The code ships inside this binary, so an uninstall or a skipped installer step can never
    // leave setup without it, and a rerun always matches the karga that runs it.
    let requirements = layout.app_dir().join("requirements.txt");
    write_file(&layout.app_dir().join("server.py"), SERVER_PY, 0o644)?;
    write_file(&requirements, REQUIREMENTS_TXT, 0o644)?;
    let python = layout.venv().join("bin/python");
    if !python.is_file() {
        println!("Creating karga-whisper's Python environment…");
        run("Creating the Python environment", Command::new("python3").arg("-m").arg("venv").arg(layout.venv()))?;
    }
    println!("Installing karga-whisper's Python packages (about 420 MB the first time)…");
    run(
        "Installing the Python packages",
        Command::new(&python).args(["-m", "pip", "install", "--quiet", "--disable-pip-version-check", "-r"]).arg(&requirements),
    )?;
    if is_downloaded(layout, model.id) {
        println!("Using the installed speech model {}.", model.id);
    } else {
        println!("Downloading the speech model {} (about {} MB) from Hugging Face…", model.id, model.download_mb);
    }
    std::fs::create_dir_all(layout.models()).context("creating the model folder")?;
    run(
        "Downloading the model",
        Command::new(&python)
            .args(["-c", "import sys; from faster_whisper import WhisperModel; WhisperModel(sys.argv[1], device='cpu', compute_type='int8', download_root=sys.argv[2])"])
            .arg(model.id)
            .arg(layout.models()),
    )?;
    remove_other_models(layout, model.id);
    let token = random_hex(32)?;
    write_file(&layout.config_file(), &render_whisper_config(layout, &token, threads, model.id), 0o600)?;
    if service {
        write_file(&layout.unit_file(), &render_whisper_unit(layout), 0o644)?;
    }
    Ok(token)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The real install in a throwaway home: venv, pip, model download, config and unit files.
    /// Ignored by default (network, ~800 MB). Set KARGA_LIVE_WHISPER_HOME to a disposable, empty folder.
    #[test]
    #[ignore = "downloads packages and a model; set KARGA_LIVE_WHISPER_HOME"]
    fn live_install_into_a_throwaway_home() {
        let home = PathBuf::from(std::env::var("KARGA_LIVE_WHISPER_HOME").expect("KARGA_LIVE_WHISPER_HOME"));
        let layout = WhisperLayout { home };
        let token = install(&layout, 4, &MODELS[0], true).expect("install");
        assert_eq!(token.len(), 64);
        let cfg = std::fs::read_to_string(layout.config_file()).unwrap();
        assert!(cfg.contains(&token));
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(std::fs::metadata(layout.config_file()).unwrap().permissions().mode() & 0o777, 0o600);
        assert!(layout.unit_file().is_file());
        assert!(layout.venv().join("bin/python").is_file());
    }

    /// The regression behind a setup that saved Local but left dictation off: the code lived only in
    /// a folder that `karga uninstall` deletes. Now it is built in and is the checkout's own code.
    #[test]
    fn karga_whisper_code_is_built_in() {
        assert!(SERVER_PY.contains("KARGA_WHISPER_CONFIG"));
        assert!(REQUIREMENTS_TXT.contains("faster-whisper"));
    }

    #[test]
    fn the_accurate_model_is_offered_only_to_a_strong_computer() {
        let base = SystemReport::fixture();
        let strong = SystemReport { memory_mib: Some(16 * 1024), cpus: 16, disk_free_mib: Some(50 * 1024), ..base.clone() };
        assert_eq!(strong.fitting().iter().map(|m| m.id).collect::<Vec<_>>(), vec!["small", "large-v3-turbo"]);
        let modest = SystemReport { memory_mib: Some(6 * 1024), cpus: 16, ..strong.clone() };
        assert_eq!(modest.fitting().len(), 1);
        assert_eq!(modest.misfit(&MODELS[1]).as_deref(), Some("needs 8.0 GB memory"));
        let few_cores = SystemReport { cpus: 4, ..strong.clone() };
        assert_eq!(few_cores.misfit(&MODELS[1]).as_deref(), Some("needs 8 cores"));
        assert_eq!(dots(3), "●●●○○");
        assert_eq!(model("large-v3-turbo").map(|m| m.role), Some("Most accurate"));
        assert!(model("tiny").is_none());
    }

    #[test]
    fn requirements_pass_and_fail_on_each_line() {
        let ok = SystemReport::fixture();
        assert!(ok.passes());
        assert_eq!(ok.requirements().len(), 4);
        for broken in [
            SystemReport { memory_mib: Some(3 * 1024), ..ok.clone() },
            SystemReport { memory_mib: None, ..ok.clone() },
            SystemReport { disk_free_mib: Some(1024), ..ok.clone() },
            SystemReport { cpus: 1, ..ok.clone() },
            SystemReport { arch: "riscv64".into(), ..ok.clone() },
            SystemReport { python: None, ..ok.clone() },
            SystemReport { python: Some((3, 8)), ..ok.clone() },
        ] {
            assert!(!broken.passes(), "{broken:?}");
            assert_eq!(broken.requirements().iter().filter(|r| !r.ok).count(), 1, "{broken:?}");
        }
    }

    #[test]
    fn threads_leave_room_for_hermes() {
        let r = |cpus| SystemReport { cpus, ..SystemReport::fixture() }.threads();
        assert_eq!((r(2), r(4), r(8), r(32)), (2, 2, 4, 8));
    }

    #[test]
    fn parsers_read_real_shapes() {
        assert_eq!(parse_mem_total("MemTotal:       16303204 kB\nMemFree: 1 kB\n"), Some(15921));
        assert_eq!(parse_mem_total("nothing"), None);
        assert_eq!(parse_python_version("3.12\n"), Some((3, 12)));
        assert_eq!(parse_python_version("junk"), None);
        assert!(disk_free_mib(Path::new("/definitely/not/here/yet")).is_some(), "walks up to /");
    }

    #[test]
    fn config_and_unit_bind_loopback_and_name_the_paths() {
        let layout = WhisperLayout { home: PathBuf::from("/home/x") };
        let cfg = render_whisper_config(&layout, "tok", 4, "small");
        assert!(cfg.contains("bind = \"127.0.0.1:8905\""));
        assert!(cfg.contains(&format!("model = \"{MODEL}\"")));
        assert!(cfg.contains("cpu_threads = 4"));
        assert!(cfg.contains("model_dir = \"/home/x/.local/share/karga/whisper/models\""));
        let unit = render_whisper_unit(&layout);
        assert!(unit.contains("ExecStart=/home/x/.local/share/karga/whisper/venv/bin/python /home/x/.local/share/karga/whisper/app/server.py"));
        assert!(unit.contains("KARGA_WHISPER_CONFIG=/home/x/.config/karga/karga-whisper.toml"));
        assert!(!unit.contains("tok"), "the token stays in the private config");
    }
}
