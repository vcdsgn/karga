# Karga

A lightweight, native, speech-first Android client for **your own [Hermes](https://hermes-agent.nousresearch.com/docs/) agent**.

Karga connects your phone to the Hermes agent you already run on your own machine. It is not a hosted service, a model provider or an agent runtime. Conversations, audio and processing stay on infrastructure you choose.

| Chat, with reasoning and tool rows | Files from your server | Dictation |
| --- | --- | --- |
| ![A chat: a question about a failed NAS backup, a thought row, two tool rows and the answer](docs/screenshots/chat.png) | ![A reply followed by file cards with Download buttons](docs/screenshots/files.png) | ![A dictated question, marked as dictated and refined, and its answer](docs/screenshots/dictation.png) |

| The drawer | An approval | A question |
| --- | --- | --- |
| ![The navigation drawer: search, new chat, tasks, automations, capabilities and saved chats](docs/screenshots/drawer.png) | ![An approval card for a docker command, with Run and Reject](docs/screenshots/approval.png) | ![A question card with options, Skip and Confirm and continue](docs/screenshots/question.png) |

*The demo that ships with the app, on a Galaxy S9.*

## What you get

- **Chat with your agent:** replies, its reasoning, and one row for each tool call, such as a file it read or a command it ran.
- **Approvals and questions** answered from the phone. A command waits for you unless approvals are off in the Hermes profile you chose.
- **Files** sent with a message and received as cards with a Download button.
- **Dictation** from the microphone button, through your server and the speech engine you chose there.
- **Saved chats:** pin, rename, branch from any message, export.
- **Automations, tasks, model and reasoning pick, approvals mode, theme, notifications.**
- **A demo without a server:** "Try Demo" on the welcome screen runs the real chat over a ready-made conversation.

## How it works

```
Karga on the phone  ⇄  karga-core on your machine  ⇄  Hermes  ⇄  your models and tools
                              ⇅ optional
                       karga-whisper (local speech-to-text)
```

The phone talks only to **karga-core**, a small bridge you run next to Hermes. The first time the app runs it creates an Ed25519 key; only its public half is registered on the server when you pair, and every connection is signed with it. `karga-core` carries messages, files and audio between the phone and Hermes. **karga-whisper** is an optional local speech-to-text module for that bridge. Karga includes no model and hosts nothing.

## Requirements

- **On the server:** Linux with systemd user services, [Hermes](https://hermes-agent.nousresearch.com/docs/) installed and working, and [Rust](https://rustup.rs) to build `karga-core`.
- **On the phone:** Android 8.0 or newer.
- **Between them:** a private network that both are on. Setup and pairing assume [Tailscale](https://tailscale.com). Karga exposes nothing to the public internet.
- **To build the app yourself:** JDK 17 and the Android SDK. To install it, nothing.

## Install

### 1. The server

```bash
./install-karga.sh   # builds karga + karga-core into ~/.local/bin
karga setup          # wizard: finds Hermes, writes ~/.config/karga, starts the services, offers pairing
```

Setup starts two user services, `karga-dashboard` (Hermes dashboard backend) and `karga-core` (the bridge, port 8904 on the tailnet). It can pair a phone at the end, or later with `karga pair`. `karga devices` lists paired phones; `karga unpair <name>` removes one. `karga restart` restarts Karga's own services (never Hermes's gateway). `karga update` brings the checkout Karga was built from to the newest release (with `--edge`, to the tip of its branch), then rebuilds, updates karga-whisper's code and restarts the services. It only ever fast-forwards: it refuses over uncommitted changes or a diverged branch.

### 2. The phone

Install the APK from this repository's **Releases** page, or build it yourself (see below). Karga needs no account.

### 3. Pair

On the server, run `karga pair`. It shows a QR code. In the app, choose **Scan pairing code**, or **Paste a pairing link** with the same code as text. From then on the phone connects on its own.

To look at the app without a server, tap **Try Demo** on the welcome screen.

### Check it works

```bash
systemctl --user status karga-dashboard karga-core
curl -s -o /dev/null -w "%{http_code}\n" http://<tailscale-address>:8904/health   # expect 200
journalctl --user -u karga-core -n 50
```

### Known limits

- Services start at login. Setup asks whether Karga should also start when the computer starts (systemd linger: `loginctl enable-linger`).
- If Hermes approvals are off in the chosen profile, commands sent from the app run without confirmation. Check before use.
- Dictation is optional. In `karga setup` choose **On this computer** (karga-whisper: setup checks for 4 GB of memory, 2 GB of free disk and Python 3.10+, then installs it and downloads the `small` model, about 900 MB in all) or **Your own speech API** (any OpenAI-compatible transcription endpoint and key). Phones always send audio to karga-core, which forwards it; provider keys stay on the server.
- Notifications are optional (Off / Instant via your own Firebase project / Time-based), chosen in `karga setup`.

### Start over

Run `karga setup` on an installed server and choose **Uninstall**. It stops and removes the Karga services and deletes Karga's own files (settings, keys, paired phones). This does not touch Hermes or its data. An install from before the module rename runs `karga-server.service`; the next `karga setup` replaces it with `karga-core.service` and keeps your settings and paired phones.

**Troubleshooting.** If the wizard reports that Hermes folders can be changed by other users, choose **Fix folder permissions** (or run `chmod go-w` on the listed folders yourself), then **Check again**.

## Privacy

No Karga account and no mandatory third-party speech processing. Devices authenticate with Ed25519 signatures; the tailnet encrypts transport. Tailscale uses its own coordination infrastructure. Speech and text go only to endpoints you configure; there is no hidden cloud fallback. The full policy, with what goes where: [PRIVACY.md](PRIVACY.md).

## Building from source

Development and the test gate use debug builds:

```bash
cd karga-client-android
./gradlew -q test assembleDebug --console=plain
```

[CONTRIBUTING.md](CONTRIBUTING.md) lists the checks for the server and the speech module, and [AGENTS.md](AGENTS.md) holds the working rules. A debug build installs and runs; it is simply not the signed release. To try a change next to your installed Karga, add `-Pkarga.sideBySide=true` to the build: it then installs as a second app, "Karga Dev", and pairs as a second device.

The server has the same courtesy. A server run from the checkout lives as a second identity (`KARGA_HOME=<folder>`), with its own settings, data, keys and ports, so it never touches an installed Karga on the same machine: `karga setup` then installs nothing, and `karga run` starts it in the foreground. The commands are in [CONTRIBUTING.md](CONTRIBUTING.md).

## Building a release (maintainer)

A release build is signed with the **upload key**, never with the debug key: Google Play refuses debug-signed uploads, and a phone that took a debug-signed build could not install the real one over it. The keystore lives outside the repository. The build reads its path and passwords from the environment or `~/.gradle/gradle.properties`, under four names (all four or none):

```properties
KARGA_UPLOAD_KEYSTORE=/home/you/.config/karga/karga-upload.jks
KARGA_UPLOAD_KEYSTORE_PASSWORD=…
KARGA_UPLOAD_KEY_ALIAS=upload
KARGA_UPLOAD_KEY_PASSWORD=…
```

The path is absolute (`~` is not expanded).

- **Play:** `./gradlew bundlePlayRelease` gives a bundle signed with the upload key. Play App Signing holds the app signing key and signs what it delivers.
- **GitHub:** `./gradlew assembleGithubRelease -Pkarga.release.unsigned=true` gives `app-github-release-unsigned.apk`. Sign it with the app signing key, so it carries the same signature as the Play build: `apksigner sign --ks karga-app-signing.jks --out karga.apk app-github-release-unsigned.apk`, then `apksigner verify --print-certs karga.apk`. Without that flag Gradle signs the APK with the upload key and says so: such an APK does not match the Play build.

Without the key and without that flag, a release build stops at once. So does any build while a keystore is inside the checkout, only some of the four values are set, or one of the four names sits in the repository's own `gradle.properties`.

`keytool` writes PKCS12 keystores by default, where the key's password is the store's. Pass `-storetype JKS` if you want two passwords.

**Building it yourself?** You do not need the project's keys, and they are not in the repository: the build refuses to read signing values from inside it. A debug build works out of the box. For a release build of your own, point the same four names at a keystore of yours in `~/.gradle/gradle.properties`. Android treats a differently signed build as a different app, so yours replaces neither the Play nor the GitHub one, nor they yours: uninstall first. People who only install Karga do nothing; Android checks the signature for them.

## Repository layout

| Path | Contents |
| --- | --- |
| `karga-core/` | **karga-core** (Rust): the Hermes bridge (`karga-core`) and the setup TUI (`karga`). Every install starts here. |
| `karga-client-android/` | **karga-client-android** (Kotlin, Jetpack Compose, no Material). Application ID `com.karga.android`. Desktop and iOS clients will sit next to it. |
| `karga-whisper/` | **karga-whisper**, the optional local speech-to-text module (faster-whisper). `bench/` holds its benchmarks and their recorded results; no recordings are kept in the repository. |
| `testdata/` | Shared test fixtures: golden captures of the approved screens, protocol fixtures. |
| `tools/`, `scripts/` | Asset generators, QA helpers and fake backends for development. |
| `docs/screenshots/` | The screenshots in this file. |
| `docs/BRIEF.md` | Product brief: what Karga is, decisions, open questions. |
| `docs/DESIGN.md` | Design: visual system, flows, architecture and wire contracts. |
| `AGENTS.md` | How to work on the code, for people and coding agents. |
| `CONTRIBUTING.md` | How to report a bug and send a change. |
| `SECURITY.md` | How to report a security problem privately. |
| `PRIVACY.md` | What the app sends where, what it keeps, and what the developer receives. |

## Contributing

Bug reports and pull requests are welcome: see [CONTRIBUTING.md](CONTRIBUTING.md).

## Status

**Pre-release, not published.** The Android client and the Linux server work end to end on the maintainer's devices. Dictation through the server and store distribution are not finished. See [docs/BRIEF.md](docs/BRIEF.md) for decisions and open questions.

## Not affiliated

Karga is an independent open-source project. It is not affiliated with, endorsed by or supported by Nous Research, the makers of Hermes, or by Tailscale.

## License

MIT; see [LICENSE](LICENSE).
