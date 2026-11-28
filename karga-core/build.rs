//! Stamps the commit this build comes from, as the Android build does (app/build.gradle.kts). A build
//! script is the only place that can: `karga --version` and a failed check name it (issue #2).
use std::{
    path::{Path, PathBuf},
    process::Command,
};

fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    // A build without the folder Cargo always names has nothing to stamp.
    let Some(root) = std::env::var_os("CARGO_MANIFEST_DIR")
        .map(PathBuf::from)
        .and_then(|manifest| manifest.parent().map(Path::to_path_buf))
    else {
        println!("cargo:rustc-env=KARGA_COMMIT=");
        return;
    };
    // A source archive has no git folder: the stamp stays empty, and `karga --version` says so.
    let Some(git) = git_dir(&root) else {
        println!("cargo:rustc-env=KARGA_COMMIT=");
        return;
    };
    // The stamp follows HEAD: the build runs again when the commit moves. HEAD sits in the git folder
    // of this checkout; the branches in the shared folder a worktree names, or the same folder. Only
    // paths that exist are named, because a missing one would make Cargo run this script every time.
    let branches = std::fs::read_to_string(git.join("commondir"))
        .ok()
        .map(|shared| git.join(shared.trim()))
        .unwrap_or_else(|| git.clone());
    let watch = |folder: &Path, names: &[&str]| {
        for name in names {
            let path = folder.join(name);
            if path.exists() {
                println!("cargo:rerun-if-changed={}", path.display());
            }
        }
    };
    watch(&git, &["HEAD"]);
    watch(&branches, &["packed-refs", "refs/heads"]);
    let commit = commit(&root).unwrap_or_default();
    println!("cargo:rustc-env=KARGA_COMMIT={commit}");
}

/// The git folder of this checkout: `.git` itself, or the private folder a worktree's `.git` file
/// points to.
fn git_dir(root: &Path) -> Option<PathBuf> {
    let dot_git = root.join(".git");
    if dot_git.is_dir() {
        return Some(dot_git);
    }
    let pointer = std::fs::read_to_string(&dot_git).ok()?;
    Some(root.join(pointer.strip_prefix("gitdir:")?.trim()))
}

/// The short hash of HEAD, once it reads like one. A git that fails is not a build error.
fn commit(root: &Path) -> Option<String> {
    let output = Command::new("git")
        .current_dir(root)
        .args(["rev-parse", "--short", "HEAD"])
        .output()
        .ok()?;
    let hash = std::str::from_utf8(&output.stdout).ok()?.trim();
    (output.status.success()
        && (4..=40).contains(&hash.len())
        && hash.bytes().all(|b| b.is_ascii_hexdigit()))
    .then(|| hash.to_owned())
}
