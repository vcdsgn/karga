# Contributing to Karga (people and coding agents)

**Language: reply to the user in English only.** Write all prose, code comments, commit messages and documentation in English. Non-English characters inside test fixtures and Unicode tests are data, not an instruction.

## Read first

1. [docs/BRIEF.md](docs/BRIEF.md): what Karga is, decisions (K01…), open questions, and the backlog (§6, BL-01…). For the backlog, read its introduction and the item you take, not every item.
2. [docs/DESIGN.md](docs/DESIGN.md): visual system, flows, architecture, wire contracts.
3. This file: how to work safely.

These three files, plus [README.md](README.md), [CONTRIBUTING.md](CONTRIBUTING.md) and [SECURITY.md](SECURITY.md) (K59), and [CHANGELOG.md](CHANGELOG.md) (K77), are the only documentation. **Do not add other Markdown files** (task briefs, reports, ledgers, research notes, QA write-ups). Put task status and evidence in the commit message. Change a decision only by editing BRIEF.md, after V approves it. Keep private evidence (screenshots, logs, captures) outside the repository.

## Working from the backlog

The open work is [BRIEF.md §6](docs/BRIEF.md#6-backlog). `grep -n '^#### BL-' docs/BRIEF.md` lists it.

1. **Take one item**, the first of its lane whose "Needs" are done. Two agents never work in one lane at once; give each lane a worktree of its own. An item that names a decision (V1…) or new copy waits for V's answer to that part.
2. **Check that it still holds.** Read the functions it names and reproduce the fault with a failing test before changing anything. If the fault is not there, correct the item and stop. Where an item names a Hermes file, read it in the installed version: Hermes moves.
3. **Keep to the item.** Something else you find becomes a new item with its evidence, not part of the change.
4. **Done means the item's "Done" line**, with the gates below green. A device step that could not be run is said to be not run, and the item stays open for it.
5. **In the same commit,** delete the finished item from §6, put lasting facts where they belong (DESIGN.md for contracts and behaviour, BRIEF.md §3 for a decision V made), and name the item and the issue in the commit message. If a part is left, the item keeps only that part. No status notes in the file: git has the history.
6. **Issues:** post evidence on the issue or close it only with V's go.

## Repository map

| Path | What |
| --- | --- |
| `karga-core/src/` | Rust crate `karga-core`: `auth`, `pairing`, `proxy`, `api`, `media`, `notifications`, `hermes/`, `setup/`, `tui/`, `dictation/`, `bin/karga.rs` |
| `karga-client-android/app/src/main/java/com/karga/android/` | `ui/` (`karga/` chat and pairing screens, `karga/demo/` the demo: a ready-made conversation, no server, `onboarding/`, `chat/`, `attach/`, `media/`), `net/`, `domain/`, `contract/`, `pairing/`, `notify/`, `service/`, `stt/`, `theme/` |
| `karga-client-android/brand/` | Figma exports that generated resources are built from (the crow, the wordmark, the scanner's back arrow) |
| `karga-client-macos/` | The Mac client (Swift, Apple frameworks only): `App/` (the SwiftUI app), `KargaKit/` (the core without UI, a Swift package: `Connection/`, `Transport/`, `Identity/`, `Session/`, `Contract/`, `Storage/`, `UI/`; its tests are in `KargaKit/Tests/`), `KargaUITests/` (the app at the window level), `Karga.xcodeproj` (schemes `KargaDev`, `KargaRelease`; signed ad hoc, no team) |
| `karga-whisper/` | Local speech module (`server.py`, config example, systemd unit example) |
| `karga-whisper/bench/` | Benchmark scripts and their recorded results; no recordings are kept (K64: whoever runs it records the clips that `scripts/texts.sh` lists); `bench/models` is the development model dir |
| `testdata/` | `design/impl` (golden captures of the approved screens), `fixtures` (synthetic resume frames), `contracts` (pairing/chat fixtures) |
| `tools/`, `scripts/` | Brand/icon generators, Figma dump, the fake Hermes (`fake_gateway.py`: the canonical wire, a bot that does as it is told, faults on demand), QA helpers, `synth_fixtures.py` |
| `install-karga.sh` | Builds and installs `karga` and `karga-core` into `~/.local/bin` |
| (not in this repository) | The privacy policy, published only at https://karga.dev/privacy/ (K71). Every sentence on that page must match what the code does; change both together |
| `.gitleaks.toml` | Secret scanner configuration: the four synthetic values it must not report |
| `.github/workflows/scenarios.yml` | Plays the scenarios (below, "Device verification") on an emulator every night and by hand |
| `.github/workflows/checks.yml` | Runs the gates and the fixtures check on every pull request and on every change to `main`; keep it equal to the commands under "Build and test" |

## Hard rules

1. **Hermes is upstream and read-only.** Never edit `~/.hermes/hermes-agent`. Before building an integration, inspect Hermes Desktop/serve (`apps/desktop/`, `tui_gateway/`, `hermes_cli/web_routers/`) and reuse its methods, semantics and strings. If a hook is missing, stop and report the gap.
2. **Never restart `hermes-gateway.service` or call `/api/gateway/restart`** (it carries Telegram). Never run `hermes update`. Restart `karga-core`, `karga-whisper` or `karga-dashboard` only when the task needs it, and say so.
3. **No secrets in the repo.** Config lives in `~/.config/karga/` (mode 600). Never print, move or rewrite credentials. Stage named files only; never `git add -A`.
4. **No publishing, release signing, deployment or network-exposure changes** without V's explicit approval. The source is public at github.com/vcdsgn/karga (K69); every further push, release or deployment still needs V's go.
5. **Check `git status` first** and preserve unrelated changes. Ask before destructive clean-up or data migration.
6. **No analytics and no new third-party SDKs. No Material components.** The only Google library allowed is `firebase-messaging`, used for content-free wakes in Instant mode.
7. **Speech never silently leaves the configured infrastructure.** No hidden cloud fallback; a chat endpoint is not an audio endpoint. Do not send recordings or prompts to live providers without authorization.
8. **Frontend work follows approved designs** (DESIGN.md). Where the build differs from an approved frame, the build is the defect.
9. **Live checks are read-only** unless the task authorizes more (K25).
10. **The repository is public: nothing private goes into it.** Commit messages, documentation, comments and tests state the fault, the behaviour and the decision. They never quote or retell what the maintainer said, and hold nothing about the maintainer or about their devices, servers or chats.
11. **Commit in UTC.** Make every commit, amend and rebase with `TZ=UTC`; the pre-push guard refuses any other time zone.

## Build and test

Run the gates for the code you changed. Documentation-only changes need a link/diff check, not a fabricated test run. Report exactly what ran. GitHub Actions runs the same gates on every pull request (`.github/workflows/checks.yml`): when a command here changes, change it there too.

```bash
# Android (from repo root)
cd karga-client-android
export JAVA_HOME=~/android-tools/jdk-17 ANDROID_HOME=~/android-tools/android-sdk
./gradlew -q test assembleDebug --console=plain
# the build users get, minified: ./gradlew -q assembleGithubRelease assemblePlayRelease -Pkarga.release.unsigned=true
# two builds, github and play (BRIEF K57): this tests and builds both; install the github one
# capture re-recording is opt-in: ./gradlew test -Precord
# after any Android UI change: python3 ../scripts/qa-karga-dex.py (fails on a method too big for ART to compile)

# macOS (from repo root; Xcode's Swift 6 toolchain, no signing identity and no device needed)
(cd karga-client-macos/KargaKit && swift test)   # the core, on the shared contract fixtures
xcodebuild test -project karga-client-macos/Karga.xcodeproj -scheme KargaDev -destination 'platform=macOS'      # the app and its UI tests
xcodebuild build -project karga-client-macos/Karga.xcodeproj -scheme KargaRelease -destination 'platform=macOS' -derivedDataPath karga-client-macos/build/release  # the release configuration
plutil -extract NSAppTransportSecurity.NSAllowsArbitraryLoads raw karga-client-macos/build/release/Build/Products/Release/Karga.app/Contents/Info.plist  # must say true: without it the release build cannot pair

# Rust (from repo root)
cd karga-core && cargo test

# Speech (from repo root; venvs must already exist)
karga-whisper/.venv/bin/python -m pytest -q karga-whisper/
```

- Count Android results from `karga-client-android/app/build/test-results/**/*.xml`. An up-to-date Gradle run is not a fresh run. `python3 scripts/android-test-failures.py` names the tests that failed (CI prints them when the job fails; `gradle -q` alone does not).
- The Mac's UI tests need no server and no paired device: those that need an identity give the app one that lives for a single launch (`KARGA_DEV_IDENTITY=memory`). The live round trip (`testLiveScript`) runs only with `KARGA_LIVE_SCRIPT=<file>`, on a Mac that is really paired.
- No Mac test and no development build may raise a Keychain question: Karga Dev keeps its key in a file of its own (`~/Library/Application Support/Karga Dev/keys`, mode 600), and only the release build uses the Keychain. A password question during a test run is a defect. Build ad hoc, as the commands above do; do not pass a signing identity.
- After moving the checkout, Rust subprocess tests can keep stale paths; diagnose with a fresh `--target-dir` before changing code.
- Do not run `cargo fmt` over the Rust crate: it is not formatted in the current rustfmt's style, so the command reflows dozens of files nobody touched. Format the lines you wrote; `rustfmt --edition 2021 --check <file>` shows hunks without writing any.
- Kotlin LSP findings are hints; Gradle is the authority.
- Never make a run pass by deleting coverage.
- Regenerate contract fixtures with `python3 testdata/contracts/<name>/make_fixtures.py`, and brand assets with `tools/gen_karga_brand.py`.
- Fixtures that keep the shape of a recording are synthetic: never commit a raw capture. After touching one, `python3 tools/synth_fixtures.py --check` must print `clean`.
- Never copy a real address, machine name, tailnet name or home folder into the tree, not even in a test: use `192.0.2.x` or `100.64.0.x`, `example.ts.net` and `/home/user`. `python3 tools/check_private.py` must print `clean` (CI runs it; K78). Before a push, run it with `--terms <file>`: the maintainer's own terms, one per line, in a file outside the repository.
- Before a release, scan the tree to be published for secrets and for personal data; both must come back empty (plan Step 1.12):

```bash
git archive HEAD | tar -x -C /tmp/karga-tree && gitleaks dir /tmp/karga-tree --redact   # reads .gitleaks.toml at the repo root
git grep -n -I -i -E "<home path>|<machine name>|<person's name>"                        # the terms are the maintainer's own, never written here
```
- Hermes' contract, as pinned (BL-41): `python3 tools/hermes_contract.py check` compares what Karga uses (the generated Android models, the names karga-core and the Mac's sources say) with the cuts pinned under `testdata/contracts/hermes-declared/`, with no Hermes on the machine; `python3 tools/hermes_contract.py self-test` proves it fails on a planted fault. CI runs both, and `python3 testdata/contracts/hermes-declared/make_fixtures.py` checks that the cuts hold names only. To pin a new Hermes: `python3 tools/hermes_contract.py cut --contract <its gateway-contract.openrpc.json> --label <version> --out testdata/contracts/hermes-declared/hermes-<version>.json`, then regenerate the models from that document. When the lowest pinned version changes, `LOWEST_SUPPORTED` in `karga-core/src/hermes/mod.rs`, README and the pinned folder change together; the check holds them to each other.
- The Android contract models (`./gradlew :app:generateContract`) are cut from Hermes' own gateway contract: set `HERMES_CONTRACT`, or put that key in `local.properties`. The build has no default for it; the generated files are committed. The document must be the newest pinned one (the header of every generated file names its hash, and the check compares it). The generator reads the older pinned cuts too: a field they leave out is nullable in a model the app reads.

## Running locally

- Server: `./install-karga.sh`, then `karga setup` (see README). Services: `karga-core` (tailnet port 8904) and `karga-dashboard` (Hermes dashboard on loopback). Pair with `karga pair`.
- A server run from this checkout never uses the daily setup's files (K67): it runs as a second identity. Build both programs first (`cargo build --bins` in `karga-core/`), then `KARGA_HOME=<absolute empty folder> ./target/debug/karga setup` saves that identity's settings under the folder and installs nothing, and `KARGA_HOME=<folder> ./target/debug/karga run` starts its dashboard and server in the foreground on ports of their own (8914 and 9129). Pair with `KARGA_HOME=<folder> ./target/debug/karga pair` from another terminal. Keep the folder outside the checkout. Never run `./install-karga.sh` from this checkout: it installs the programs of daily use and belongs to the daily copy (it refuses under `KARGA_HOME`).
- karga-whisper: create a venv, `pip install -r requirements.txt`, copy `karga-whisper.toml.example` to `~/.config/karga/karga-whisper.toml` (chmod 600), then run `KARGA_WHISPER_CONFIG=… python server.py`. Installing its systemd unit is a service change and needs approval.

## Device verification

User-visible Android work needs device evidence: a screencap and a crash-free logcat. Figma review is design evidence only.

- Use adb at `~/android-tools/android-sdk/platform-tools/adb`. List the connected serials; never assume a device is attached.
- Install with `adb -s <serial> install -r karga-client-android/app/build/outputs/apk/github/debug/app-github-debug.apk`, then report `lastUpdateTime` from `dumpsys package com.karga.android`. Do not uninstall the separate legacy app.
- To try a work-in-progress build beside the installed Karga (K62), build with `-Pkarga.sideBySide=true`: `./gradlew -q assembleGithubDebug -Pkarga.sideBySide=true` gives `com.karga.android.dev`, named "Karga Dev". It installs next to the real app, launches with `am start -n com.karga.android.dev/com.karga.android.MainActivity` and pairs as a second device; it never replaces or touches `com.karga.android`.
- On a Fold, take screencaps with a display ID from `dumpsys SurfaceFlinger --display-id` and `screencap -d <id> -p`.
- `python3 scripts/qa-karga-device.py --list` names the checks that run on a real phone by themselves: they drive the side-by-side build only, send made-up prompts to the bot `--bot` names and to no other, and keep their evidence outside the repository. A new check goes there, so that it can be repeated.
- `python3 scripts/qa-karga-scenarios.py --list` names the scenarios that once broke, played against a real karga-core and the fake Hermes: no Hermes, no model, the same every time. They clear the side-by-side build's data and pair it anew. On a phone: `--bind <an address of this machine the phone reaches>:8924`; on an emulator (Android 10, `system-images;android-29;default;x86_64`): `--phone-host 10.0.2.2`, there also on the release build (`scripts/throwaway-release.sh <apk>`, then `--release --apk <apk>`; it has the app's real name, so never on a phone; `--side-by-side` makes the same build under the side-by-side name, for a phone and for `scripts/bench-karga-device.py`). A fault seen on a phone becomes a scenario there where the fake can play it; after a change to the fake, `python3 scripts/fake_gateway.py --self-test` must pass, also with `HERMES_CONTRACT` set.
- `scripts/qa-karga-wakes.py` proves the notices of an app that does not run, on a phone and a second device paired with one server in Instant mode: an approval, a muted bot, a scheduled job.
- If the PIN screen is showing, report **BLOCKED**.
- Check for crashes with `logcat -d -b crash` and `dumpsys dropbox --print data_app_crash`.
- Never commit private logs or captures. If no device is available, say so instead of certifying the work.

## Commits and hand-off

- One commit per task: `KARGA-<COMPONENT>: <what changed>`, the component named as its directory is: `KARGA-CORE:`,
  `KARGA-WHISPER:`, `KARGA-CLIENT-ANDROID:`, `KARGA-CLIENT-MACOS:`. A change that is no single component's names its
  area (`KARGA-CI:`, `KARGA-DOCS:`, `KARGA-RELEASE:`, `KARGA-SETUP:`). Subjects already published keep what they say.
  Report the hash.
- A release (a Play upload or a release tag) adds its entry to CHANGELOG.md in the commit that raises `versionCode` (K77).
- In the hand-off, state what changed, what ran (with counts), any service restarts, and what could not be verified.
- Keep proposed, implemented, tested and deployed distinct. A failing or partial change is not done.
- Old commit messages may mention files under `docs/briefs`, `docs/qa` and similar. Those files were moved out of the repo on 2026-11-25; git history still has them.

## Figma

Screens follow [docs/DESIGN.md §2](docs/DESIGN.md#2-rules-for-every-figma-screen). V's personal Figma account holds the Karga files; never use the office account.
