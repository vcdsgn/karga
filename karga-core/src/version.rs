//! What this build is: the crate's version and the commit it was built from.
/// The commit build.rs stamped from the checkout; empty for a build without a git folder.
const STAMP: Option<&str> = option_env!("KARGA_COMMIT");

/// `0.1.0 (b1074634)`: the version, and the commit it was built from. A build with no commit to its
/// name says so instead of guessing.
pub fn describe() -> String {
    described(STAMP)
}

/// `describe()` for a given stamp.
fn described(stamp: Option<&str>) -> String {
    let version = env!("CARGO_PKG_VERSION");
    match stamp.and_then(kept) {
        Some(commit) => format!("{version} ({commit})"),
        None => format!("{version} (no commit recorded)"),
    }
}

/// The stamp once it reads like a short hash: 4 to 40 hex digits. Anything else counts as absent.
fn kept(stamp: &str) -> Option<&str> {
    ((4..=40).contains(&stamp.len()) && stamp.bytes().all(|b| b.is_ascii_hexdigit()))
        .then_some(stamp)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_short_hash_counts_as_a_commit() {
        for stamp in ["", "abc", "zzzzzzz", "b10746 4", "b1074634\n", "0x1234", "HEAD"] {
            assert_eq!(kept(stamp), None, "{stamp:?}");
        }
        for stamp in ["b1074634", "0123456789abcdef0123456789abcdef01234567"] {
            assert_eq!(kept(stamp), Some(stamp), "{stamp:?}");
        }
    }

    #[test]
    fn the_version_names_the_commit_or_says_there_is_none() {
        let version = env!("CARGO_PKG_VERSION");
        assert_eq!(described(Some("b1074634")), format!("{version} (b1074634)"));
        for stamp in [None, Some(""), Some("junk")] {
            assert_eq!(described(stamp), format!("{version} (no commit recorded)"));
        }
    }

    #[test]
    fn this_build_names_a_commit_or_says_it_has_none() {
        let said = describe();
        assert!(
            said == format!("{} (no commit recorded)", env!("CARGO_PKG_VERSION"))
                || kept(said.trim_start_matches(&format!("{} (", env!("CARGO_PKG_VERSION")))
                    .trim_end_matches(')'))
                    .is_some(),
            "{said}"
        );
    }
}
