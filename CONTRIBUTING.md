# Contributing to Karga

Bug reports and pull requests are welcome. Karga has one maintainer, so a clear report or a small, focused change gets the fastest answer.

## Before you start

- **A bug:** open an issue with what you expected, what happened, which version, and how to reproduce it. Logs help, once you have checked they carry no tokens, server names or private paths.
- **A new feature, or a change to how the app looks or behaves:** open an issue first. The design is approved screen by screen in [docs/DESIGN.md](docs/DESIGN.md), and the project treats a build that differs from an approved screen as the defect. An issue first saves you work.
- **A security problem:** not in an issue or a pull request. See [SECURITY.md](SECURITY.md).

The known open work, in order, is the backlog in [docs/BRIEF.md](docs/BRIEF.md#6-backlog). If you want to take an item, say so in its issue or open one.

## Building and testing

[AGENTS.md](AGENTS.md) holds the working rules in full, for people and for coding agents. The commands:

```bash
# Android client: tests and debug builds
cd karga-client-android
./gradlew -q test assembleDebug --console=plain

# Server
cd karga-core && cargo test

# Speech module (in its virtualenv)
karga-whisper/.venv/bin/python -m pytest -q karga-whisper/

# Test fixtures must be synthetic and carry nothing personal
python3 tools/synth_fixtures.py --check
```

To try the server from source without touching an installed Karga, run it as a second identity: everything it owns then lives under one folder of yours, on ports of its own, and nothing is installed.

```bash
cd karga-core && cargo build --bins
KARGA_HOME=/tmp/karga-dev-home ./target/debug/karga setup   # writes only under that folder
KARGA_HOME=/tmp/karga-dev-home ./target/debug/karga run      # its dashboard and server, in the foreground
```

`KARGA_HOME` must be an absolute folder; keep it outside the checkout. Never run `./install-karga.sh` from a development checkout: it installs the programs of daily use and belongs to a clone that is only ever updated.

Run the checks for the code you changed, and say which ones you ran. GitHub Actions runs these same commands on every pull request and on every change to `main` (`.github/workflows/checks.yml`), on a fresh machine with nothing but the checkout; a change to a command here is a change there too.

## Rules that apply to every change

- **Hermes is upstream.** Karga talks to Hermes the way Hermes Desktop does. Do not edit a Hermes installation to make Karga work; if something is missing on that side, say so in an issue.
- **No secrets in the repository**, and nothing personal in tests and fixtures: no home directories, real addresses, hostnames or names.
- **No analytics and no new third-party SDKs** without discussing it first. The app uses no Material components.
- **Speech never leaves the configured infrastructure** without the owner's choice. No hidden cloud fallback.
- **English everywhere:** code, comments, commit messages and issues.
- **Documentation stays where it is.** The README, this file, [SECURITY.md](SECURITY.md), [docs/BRIEF.md](docs/BRIEF.md), [docs/DESIGN.md](docs/DESIGN.md) and [AGENTS.md](AGENTS.md) are the whole of it. Put status and evidence in the commit message, not in a new file.

## Commits and pull requests

- One commit per change, titled `KARGA-<COMPONENT>: what changed`, with the component named as in [AGENTS.md](AGENTS.md#commits-and-hand-off) and the description in lower case.
- A pull request says what changed, what was run (with the counts) and what could not be verified. "It compiles" is not a test run.
- Do not delete a test to make a run pass. Do not commit logs or screenshots from your own devices.

## Release builds (maintainer)

Release builds are signed with the upload key, never the debug key. The keystore lives outside the repository; the build reads it from the environment or `~/.gradle/gradle.properties`, all four values or none:

```properties
KARGA_UPLOAD_KEYSTORE=/absolute/path/to/karga-upload.jks
KARGA_UPLOAD_KEYSTORE_PASSWORD=…
KARGA_UPLOAD_KEY_ALIAS=upload
KARGA_UPLOAD_KEY_PASSWORD=…
```

- **Play:** `./gradlew bundlePlayRelease`. Play App Signing signs what it delivers.
- **GitHub:** `./gradlew assembleGithubRelease -Pkarga.release.unsigned=true`, then sign the APK with the app signing key (`apksigner sign --ks karga-app-signing.jks --out karga.apk app-github-release-unsigned.apk`) so it matches the Play build.

The steps, in order. A step that could not be done is said in the release's notes for the maintainer, not skipped in silence:

1. `main` stands still, and what will be pushed has been read for secrets and personal text ([AGENTS.md](AGENTS.md#build-and-test), the last points).
2. One `KARGA-RELEASE` commit raises `versionCode` and `versionName`, adds the [CHANGELOG](CHANGELOG.md) entry and corrects the released version in the brief.
3. Every gate is green on that commit, here and on GitHub.
4. The scenarios pass on the release build, on an emulator: `scripts/throwaway-release.sh /tmp/karga.apk`, then `python3 scripts/qa-karga-scenarios.py --release --phone-host 10.0.2.2 --apk /tmp/karga.apk`. The workflow `scenarios`, started by hand on that commit, does the same.
5. On a phone, with the side-by-side build and a real Hermes: `approval`, `question-after-kill`, `send-offline`, `return-to-reply` and `notice-opens` of `scripts/qa-karga-device.py`.
6. The tag `vX.Y.Z` on that commit. Everything below is built from the tag in a clean checkout.
7. The Play bundle, and the GitHub APK, signed with the app signing key. `apksigner verify --print-certs` shows the same certificate as the release before.
8. The mapping file of the same build goes with the GitHub release, as `karga-X.Y.Z-mapping.txt.gz` (`app/build/outputs/mapping/githubRelease/mapping.txt`): without it a crash of that build cannot be read. The Play bundle carries its own.
9. The signed APK is installed over the release before on a phone: it opens, is still paired, and answers a message.
10. The release is published once 7 to 9 are done.

The build refuses to sign with a keystore inside the checkout, with only some of the four values, or with any of them in the repository's own `gradle.properties`. A release you build with your own key is a different app to Android: uninstall the official one first.

## Licence

MIT; see [LICENSE](LICENSE). By contributing you agree that your contributions are made under the same licence.
