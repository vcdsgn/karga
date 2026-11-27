//! `karga update`: brings an install up to what its checkout follows. By default that is the newest release on the
//! checkout's branch, so people who install never receive unfinished work; `karga update --edge` follows the branch
//! itself, which is what the maintainer runs (K61). Either way it fetches and fast-forwards the checkout karga was
//! built from (never over local changes, never a merge), rebuilds and installs karga and karga-core with
//! install-karga.sh, then hands over to the karga it just installed, which refreshes karga-whisper's code (built
//! into karga) and restarts Karga's services. Hermes is never touched.
use anyhow::{bail, Context, Result};
use std::{
    path::{Path, PathBuf},
    process::Command,
};

/// What `karga update` follows (K61).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Channel {
    /// The newest release tag on the checkout's branch: what people who install get.
    Release,
    /// The branch itself, asked for with [EDGE_FLAG]: what the maintainer runs.
    Edge,
}

/// `karga update --edge` follows the branch instead of its newest release.
pub const EDGE_FLAG: &str = "--edge";

/// The checkout this karga was built from: install-karga.sh builds in place, so the crate's own folder sits in it.
fn built_checkout() -> PathBuf {
    let crate_dir = Path::new(env!("CARGO_MANIFEST_DIR"));
    crate_dir.parent().unwrap_or(crate_dir).to_path_buf()
}

/// Where the checkout stands against what it follows, after a fetch.
#[derive(Debug, PartialEq, Eq)]
enum Standing {
    UpToDate,
    /// The other side has commits this checkout does not, and this checkout has none of its own: fast-forward.
    Behind(u32),
    /// Local commits only: nothing to fetch in, the checkout installs as it is.
    Ahead(u32),
    /// Both sides moved: a person decides how to join them.
    Diverged { ahead: u32, behind: u32 },
}

/// `git rev-list --left-right --count HEAD...<other>` prints "ahead<TAB>behind".
fn standing(counts: &str) -> Result<Standing> {
    let mut parts = counts.split_whitespace().map(str::parse::<u32>);
    let (Some(Ok(ahead)), Some(Ok(behind)), None) = (parts.next(), parts.next(), parts.next()) else {
        bail!("git answered {counts:?} where two commit counts were expected");
    };
    Ok(match (ahead, behind) {
        (0, 0) => Standing::UpToDate,
        (0, behind) => Standing::Behind(behind),
        (ahead, 0) => Standing::Ahead(ahead),
        (ahead, behind) => Standing::Diverged { ahead, behind },
    })
}

fn git(dir: &Path, args: &[&str]) -> Result<String> {
    let out = Command::new("git")
        .arg("-C")
        .arg(dir)
        .args(args)
        .output()
        .context("running git (is it installed?)")?;
    if !out.status.success() {
        bail!("git {} failed: {}", args.join(" "), String::from_utf8_lossy(&out.stderr).trim());
    }
    Ok(String::from_utf8_lossy(&out.stdout).trim().to_string())
}

/// The newest release contained in `upstream`: a tag named like `v0.1.0`, highest version first.
fn newest_release_tag(checkout: &Path, upstream: &str) -> Result<Option<String>> {
    let tags = git(checkout, &["tag", "--merged", upstream, "--sort=-v:refname"])?;
    Ok(tags.lines().map(str::trim).find(|tag| is_release_tag(tag)).map(str::to_owned))
}

/// Digits and dots with an optional leading `v` (`v0.1.0`, `0.12.3`); a tag with any other name is not a release.
fn is_release_tag(tag: &str) -> bool {
    let name = tag.strip_prefix('v').unwrap_or(tag);
    !name.is_empty() && name.split('.').all(|part| !part.is_empty() && part.bytes().all(|b| b.is_ascii_digit()))
}

/// Brings the checkout to what [Channel] follows and says what it found. Builds nothing.
fn follow(checkout: &Path, branch: &str, upstream: &str, before: &str, channel: Channel) -> Result<()> {
    println!("Fetching {upstream}…");
    git(checkout, &["fetch", "--quiet", "--tags"])?;
    // The commit this run compares the checkout with, how messages name it, and whether it is a release.
    let (target, name, release) = match channel {
        Channel::Edge => (upstream.to_owned(), upstream.to_owned(), false),
        Channel::Release => match newest_release_tag(checkout, upstream)? {
            Some(tag) => (git(checkout, &["rev-list", "-n", "1", &tag])?, tag, true),
            None => {
                println!(
                    "No release tag on {upstream} yet. Until there is one, `karga update {EDGE_FLAG}` follows the \
                     branch. Installing {before} as it is."
                );
                return Ok(());
            }
        },
    };
    let counts = git(checkout, &["rev-list", "--left-right", "--count", &format!("HEAD...{target}")])?;
    match standing(&counts)? {
        Standing::UpToDate => println!(
            "{}",
            if release {
                format!("Already at {name}, the latest release on {upstream} ({before}).")
            } else {
                format!("Already up to date with {upstream} ({before}).")
            }
        ),
        Standing::Ahead(ahead) => {
            if release {
                bail!(
                    "{branch} in {} is {ahead} commit(s) ahead of {name}, the latest release on {upstream}: most \
                     likely an earlier `karga update {EDGE_FLAG}`. Nothing was changed. `karga update {EDGE_FLAG}` \
                     keeps following the branch; to return to the release, bring the checkout to {name} yourself \
                     (there: `git reset --hard {name}`, once your own commits are safe).",
                    checkout.display()
                );
            }
            println!("{branch} is {ahead} commit(s) ahead of {upstream}; installing it as it is ({before}).");
        }
        Standing::Behind(behind) => {
            git(checkout, &["merge", "--ff-only", "--quiet", &target])?;
            let after = git(checkout, &["rev-parse", "--short", "HEAD"])?;
            println!(
                "{}",
                if release {
                    format!("Updated {before} → {after}: now at {name}, the latest release ({behind} new commit(s)).")
                } else {
                    format!("Updated {before} → {after} ({behind} new commit(s) from {upstream}).")
                }
            );
        }
        Standing::Diverged { ahead, behind } => bail!(
            "{}",
            if release {
                format!(
                    "{branch} and {name}, the latest release on {upstream}, have both moved ({ahead} local, \
                     {behind} new commit(s)). Rebase or merge them yourself, then run karga update again. Nothing \
                     was changed."
                )
            } else {
                format!(
                    "{branch} and {upstream} have both moved ({ahead} local, {behind} new commit(s)). Rebase or \
                     merge them yourself, then run karga update again. Nothing was changed."
                )
            }
        ),
    }
    Ok(())
}

/// `karga update`.
pub fn update(channel: Channel) -> Result<()> {
    if crate::identity::is_second() {
        bail!(
            "karga update is for an installed copy. A second identity ({} is set) runs from its checkout: \
             bring that up to date with git, then run karga run again.",
            crate::identity::HOME_VAR
        );
    }
    let checkout = built_checkout();
    if !checkout.join("install-karga.sh").is_file() || !checkout.join(".git").exists() {
        bail!(
            "This karga was built from {} and that checkout is not there any more. Run ./install-karga.sh from your \
             Karga checkout once; karga update then works from it.",
            checkout.display()
        );
    }
    let local_changes = git(&checkout, &["status", "--porcelain", "--untracked-files=no"])?;
    if !local_changes.is_empty() {
        bail!(
            "The checkout {} has uncommitted changes. Commit or stash them, then run karga update again. Nothing \
             was changed.",
            checkout.display()
        );
    }
    let before = git(&checkout, &["rev-parse", "--short", "HEAD"])?;
    let branch = git(&checkout, &["rev-parse", "--abbrev-ref", "HEAD"])?;
    match git(&checkout, &["rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}"]) {
        Err(_) => println!(
            "The branch {branch} in {} has no upstream to fetch from; installing it as it is ({before}).",
            checkout.display()
        ),
        Ok(upstream) => follow(&checkout, &branch, &upstream, &before, channel)?,
    }
    let built = Command::new("bash")
        .arg(checkout.join("install-karga.sh"))
        .arg("--update")
        .status()
        .context("running install-karga.sh")?;
    if !built.success() {
        bail!("The build did not finish. The services were not restarted and keep running the version they had.");
    }
    // The karga just installed carries the new karga-whisper code: it finishes the update.
    let installed = crate::identity::home()?.join(".local/bin/karga");
    let finished = Command::new(&installed)
        .args(["update", FINISH_FLAG])
        .status()
        .with_context(|| format!("running {}", installed.display()))?;
    if !finished.success() {
        bail!("karga and karga-core are installed, but the services did not come back; see: karga restart");
    }
    Ok(())
}

/// The internal second half of `karga update`, run by the newly installed karga.
pub const FINISH_FLAG: &str = "--finish";

/// Refreshes karga-whisper's installed code to this karga's, then restarts Karga's services.
pub fn finish() -> Result<()> {
    let whisper = crate::dictation::local::WhisperLayout { home: crate::identity::home()? };
    if crate::dictation::local::refresh_code(&whisper)? {
        println!("karga-whisper's code is updated.");
    }
    crate::install::restart()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn the_checkout_is_where_the_crate_was_built() {
        let checkout = built_checkout();
        assert!(checkout.join("karga-core").is_dir());
        assert!(checkout.join("install-karga.sh").is_file());
    }

    #[test]
    fn standing_reads_git_counts() {
        assert_eq!(standing("0\t0").unwrap(), Standing::UpToDate);
        assert_eq!(standing("0\t3").unwrap(), Standing::Behind(3));
        assert_eq!(standing("2\t0").unwrap(), Standing::Ahead(2));
        assert_eq!(standing("1\t4").unwrap(), Standing::Diverged { ahead: 1, behind: 4 });
        assert!(standing("").is_err());
        assert!(standing("1").is_err());
        assert!(standing("a\tb").is_err());
        assert!(standing("1\t2\t3").is_err());
    }

    #[test]
    fn only_version_names_are_releases() {
        for tag in ["v0.1.0", "0.12.3", "v1", "1.2"] {
            assert!(is_release_tag(tag), "{tag}");
        }
        for tag in ["", "v", "vv1", "v0.1.0-rc1", "v0..1", "bench", "zzz-notes", "release"] {
            assert!(!is_release_tag(tag), "{tag}");
        }
    }

    /// A throwaway `origin` whose main branch has four commits, and a clone of it. With tags, the first three
    /// commits carry v0.1.0, v0.9.0 and v0.10.0, and the third also a tag that is not a release; the fourth commit
    /// is work past the last release. Removed when the playground goes out of scope.
    struct Playground {
        home: PathBuf,
        checkout: PathBuf,
    }

    impl Drop for Playground {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.home);
        }
    }

    fn playground(with_tags: bool) -> Playground {
        let nonce = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or_default();
        let home = std::env::temp_dir().join(format!("karga-update-{}-{nonce}", std::process::id()));
        let origin = home.join("origin.git");
        let seed = home.join("seed");
        let checkout = home.join("checkout");
        let origin_s = origin.to_str().unwrap().to_owned();
        fs::create_dir_all(&home).unwrap();
        let run = |dir: &Path, args: &[&str]| git(dir, args).unwrap();
        let commit = |dir: &Path, n: u8, message: &str| {
            fs::write(dir.join(message), format!("version {n}\n")).unwrap();
            run(dir, &["add", "--", message]);
            run(dir, &["-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-q", "-m", message]);
        };
        run(&home, &["init", "-q", "--bare", "-b", "main", &origin_s]);
        run(&home, &["init", "-q", "-b", "main", seed.to_str().unwrap()]);
        for n in 1..=4u8 {
            commit(&seed, n, &format!("file{n}.txt"));
            let tag = match (with_tags, n) {
                (true, 1) => Some("v0.1.0"),
                (true, 2) => Some("v0.9.0"),
                (true, 3) => Some("v0.10.0"),
                _ => None,
            };
            if let Some(tag) = tag {
                run(&seed, &["tag", tag]);
            }
        }
        if with_tags {
            run(&seed, &["tag", "zzz-notes"]);
        }
        run(&seed, &["remote", "add", "origin", &origin_s]);
        run(&seed, &["push", "-q", "origin", "main", "--tags"]);
        run(&home, &["clone", "-q", &origin_s, checkout.to_str().unwrap()]);
        Playground { home, checkout }
    }

    impl Playground {
        fn at(&self, revision: &str) -> String {
            git(&self.checkout, &["rev-list", "-n", "1", revision]).unwrap()
        }
        fn head(&self) -> String {
            git(&self.checkout, &["rev-parse", "HEAD"]).unwrap()
        }
        fn release_follow(&self) -> anyhow::Result<()> {
            follow(&self.checkout, "main", "origin/main", "…", Channel::Release)
        }
    }

    #[test]
    fn the_newest_release_is_the_highest_version_among_the_tags_on_the_branch() {
        let tags = playground(true);
        assert_eq!(newest_release_tag(&tags.checkout, "origin/main").unwrap().as_deref(), Some("v0.10.0"));
        // Sorted by version, not as text: 0.10.0 is newer than 0.9.0; and zzz-notes, which sorts first, is not one.
        assert_eq!(newest_release_tag(&tags.checkout, "origin/main~1").unwrap().as_deref(), Some("v0.10.0"));
        assert_eq!(newest_release_tag(&tags.checkout, "origin/main~2").unwrap().as_deref(), Some("v0.9.0"));
        let none = playground(false);
        assert_eq!(newest_release_tag(&none.checkout, "origin/main").unwrap(), None);
    }

    #[test]
    fn by_default_the_checkout_moves_to_the_newest_release_and_no_further() {
        let tags = playground(true);
        git(&tags.checkout, &["checkout", "-q", &tags.at("v0.1.0")]).unwrap();
        tags.release_follow().unwrap();
        assert_eq!(tags.head(), tags.at("v0.10.0"), "the commit past the last release stays out");
        tags.release_follow().unwrap();
        assert_eq!(tags.head(), tags.at("v0.10.0"), "a second run changes nothing");
    }

    #[test]
    fn the_edge_follows_the_branch() {
        let tags = playground(true);
        git(&tags.checkout, &["checkout", "-q", &tags.at("v0.1.0")]).unwrap();
        follow(&tags.checkout, "main", "origin/main", "…", Channel::Edge).unwrap();
        assert_eq!(tags.head(), tags.at("origin/main"));
    }

    #[test]
    fn a_checkout_ahead_of_the_newest_release_is_left_alone_and_says_why() {
        let tags = playground(true); // the clone sits on the commit past the last release
        let before = tags.head();
        let said = tags.release_follow().unwrap_err().to_string();
        assert!(said.contains("1 commit(s) ahead of v0.10.0"), "{said}");
        assert!(said.contains("karga update --edge"), "{said}");
        assert!(said.contains("Nothing was changed"), "{said}");
        assert_eq!(tags.head(), before);
    }

    #[test]
    fn own_commits_and_a_new_release_are_left_for_a_person() {
        let tags = playground(true);
        git(&tags.checkout, &["checkout", "-q", &tags.at("v0.1.0")]).unwrap();
        fs::write(tags.checkout.join("mine.txt"), "mine\n").unwrap();
        git(&tags.checkout, &["add", "mine.txt"]).unwrap();
        git(
            &tags.checkout,
            &["-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-q", "-m", "mine"],
        )
        .unwrap();
        let before = tags.head();
        let said = tags.release_follow().unwrap_err().to_string();
        assert!(said.contains("have both moved (1 local, 2 new commit(s))"), "{said}");
        assert_eq!(tags.head(), before);
    }

    #[test]
    fn without_a_release_nothing_moves() {
        let none = playground(false);
        git(&none.checkout, &["checkout", "-q", &none.at("origin/main~2")]).unwrap();
        let before = none.head();
        none.release_follow().unwrap();
        assert_eq!(none.head(), before);
    }
}
