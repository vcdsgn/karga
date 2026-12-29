# Karga — product brief

The single source of truth for product decisions. Updated 2026-12-27. V (the maintainer) approves product and design decisions; when V changes one, edit this file. Do not create competing decision documents.

## 1. Product

**Karga is a lightweight, native, speech-first client for a user's own Hermes agent.** A minimalist, chat-focused experience with access to Hermes's capabilities. The audience already runs an agent and may run local model servers. Karga connects their devices to that environment; it is not a hosted messaging service, model provider or agent runtime.

Karga is intended to be open source and independently installable. Users keep conversations, audio and processing on their own infrastructure, and may explicitly choose external endpoints. That choice is never hidden behind a blanket "everything stays local" claim.

## 2. Current state (2026-12-27)

- **Released:** 0.1.17 (versionCode 19), a beta. The source is public (K69); the Android app is not on Google Play yet. What each release changed is in [CHANGELOG.md](../CHANGELOG.md).
- **karga-core and the `karga` TUI (Rust):** setup, pairing, devices, the bridge to Hermes (its 1.0 wire and the one before), several bots (K80), notification modes, dictation. In daily use on V's machine.
- **Android client:** Flows 00 to 44 are drawn; most are built. Built as screens but not connected to the running app: background work (Flow 15). The backlog lists them (§6).
- **Speech:** through karga-core (K50), local or the user's own API (K51).
- **Mac client:** chats, approves and answers one question; in a plain window; its frames (K85) are not built, and it has no bots and no notifications yet. An iOS client is not started.
- **Not ready for production.** The open work, in order and with its evidence, is the backlog in §6.

## 3. Decisions

| ID | Decision |
| --- | --- |
| K01 | Redesign is required. Breaking presentation/flow changes are acceptable; no silent data loss or unsafe deployment. |
| K02 | Design and flows come first and are validated with V before frontend work. They drive the client/server architecture. |
| K03 | Android first (native Kotlin, Jetpack Compose). Desktop next; iOS possible later. |
| K04 | Modular boundaries: native clients, a server-side Hermes bridge, an independently configurable dictation harness. No monolith and no plugin platform. |
| K05 | Karga owns the dictation harness and its quality, not the model runtime. Users choose engines, models and endpoints. No required phone-local inference or Karga-hosted models. |
| K06 | Endpoint-based setup supports the user's compatible local or remote backend: endpoint, model, auth, and a capability check. Nothing is hard-wired to one machine or vendor. |
| K07 | Dictation quality covers sentence cleanup, grammar, punctuation and accuracy, while preserving meaning, names, numbers, commands and technical terms. |
| K08 | Product name **Karga**; lowercase `karga` wordmark. Vexline identities are migrated deliberately, not by search-and-replace. |
| K09 | Keep one clear source of truth for contributors: this brief, `docs/DESIGN.md`, `AGENTS.md`. |
| K10 | References: ChatGPT mobile for conversational restraint; Rex for native craft. |
| K11 | Neutral grayscale, no warm tint, no legacy custom-font requirement, no dark-only mandate. |
| K12 | MIT is the intended license. Nothing is published until V authorizes release; third-party assets need rights review. |
| K13 | Onboarding is Tailscale-first; QR pairing authorizes the device. Public HTTPS is deferred. |
| K14 | Onboarding presents modules: Core (required), dictation (recommended). Pairing is separate (`karga pair`). Reuse a Hermes profile or create a dedicated `karga` profile. |
| K15 | Terminal flow only; no download-page mockup. Distribution: see K43. |
| K16 | Designs are modular and atomic (see `docs/DESIGN.md`). |
| K17 | Server terminal designs are approved and implemented. Not approval for deployment or publication. |
| K18 | Server in Rust, extending the existing bridge, with Ratatui/Crossterm components. Linux with systemd user services first. |
| K19 | A new `karga` profile is a normal clone of `default` (no messaging channels, no `--clone-all`, no alias) with the Karga persona. Never overwrite a profile or switch the global active profile. |
| K20 | Use Hermes's native gateway protocol, attach-only. Karga never starts, stops or restarts Hermes. |
| K21 | Android direction: ChatGPT-mobile language; glass blur only on floating chrome; mono palette with lavender reserved for dictation, recording and focus; Roboto Flex UI, Roboto Mono code, Geist only in the wordmark. Without speech the composer is send-first with no nags. v1 scope: core chat, agent control, manage. |
| K22 | Android flows F01–F29 are approved; the client refactor follows them. |
| K23 | Identity migration is a clean break: fresh install, fresh pairing, no import or deletion of old app data. |
| K24 | Sample requests to speech/chat endpoints happen only on an explicit tap. |
| K25 | Live checks are read-only unless separately authorized (profile creation, service changes, model requests). |
| K26 | Karga owns its versioned pairing contract (`karga-pair://`, `karga-pair-v1`), with shared fixtures in `testdata/contracts`. |
| K27 | Separate modules: `karga-core`, `karga-client-android`, `karga-client-desktop`, `karga-client-ios`, `karga-whisper` (K49). Users may run karga-whisper, their own OpenAI-compatible speech server, or a paid API; karga-core only needs an endpoint URL and token. |
| K28 | Chat handshake is Karga-only: prefix `karga-hs1`, headers `X-Karga-*`. No fallback to `vexline-hs1`/`X-Vexline-*`. |
| K29 | New sessions use Hermes source `karga`. |
| K30 | The server starts with an empty paired-device list; every phone pairs again. |
| K31 | The server decides pairing-code expiry (five minutes); no client-side clock rejects a link. |
| K32 | Server platform: Linux with systemd user services and Tailscale. macOS planned, not built. Unsupported systems stop with a plain message before writing files. |
| K33 | Pin is server-backed (Hermes `session.mutate`) and shown in a Pinned section. |
| K34 | Export is Markdown, Save only, redaction always on, rendered by Hermes (`session.export`). |
| K35 | Guided automation creation uses a structured schedule and a mandatory review showing Hermes's own parse; Save is disabled if it does not parse. |
| K36 | Run now and run history are removed until Hermes enforces ownership at action time. |
| K37 | Branch uses the authority path (`session.mutate branch`, fenced on revision and generation); no fallback to the legacy branch. |
| K38 | Branch and the chat list act on any local chat (`origin.platform == "local"`); external platform chats are never acted on. A retried Branch replays the exact original write. |
| K39 | Pin accepts any local chat, like Branch. Export stays strict. |
| K40 | Theme is the user's choice: System / Light / Dark, default System. |
| K41 | The F22 automations designs (F22.01–F22.12) are the approved flow; deviations are defects. |
| K42 | Approval mode (Manual / Smart / Off) is settable from Settings, written as Hermes Desktop does (`config.set approvals.mode`), after a confirmation naming the server and the old and new mode. |
| K43 | Karga ships on Google Play. Play rules join the release gate (no battery-optimization exemption request, declared foreground service). Release signing and data-safety form are V's steps. |
| K44 | Notifications are optional in `karga setup`: **Off** (default), **Instant** (the user's own Firebase project; Google carries a content-free wake only), or **Time-based** (background checks, no Firebase). No automatic fallback between modes, no relay, no UnifiedPush. The app carries no Firebase project. |
| K45 | The project is modules the user installs as wanted: karga-core (from git, on the user's machine), optional speech (karga-whisper) and later modules, and clients. Every flow starts from karga-core's setup. |
| K46 | The brand is the crow from the design. Launcher and Play Store icons are always the Light app icon (ink crow on paper); everything else follows the theme. Assets are generated from `karga-client-android/brand/` by `tools/gen_karga_brand.py`, never redrawn. |
| K47 | Launch identity: the F00.01 dither splash (wordmark fades in after 0.4 s, occasional horizontal tear kept). On Android 12+ the platform splash shows the launch ground only. Shown on every cold start, once per process (V, 2026-11-26). |
| K48 | The model switch lists only providers Hermes reports as authenticated, in Hermes's order. Karga keeps no model list of its own. |
| K49 | Module names (2026-11-25): folder, crate/program and service share one name: `karga-core` (`karga-core.service`), `karga-client-<platform>`, `karga-whisper` (`karga-whisper.service`). The `karga` CLI keeps its name. `karga setup` retires the old `karga-server.service` and keeps settings and paired phones. |
| K50 | Dictation goes through karga-core: the phone sends audio only to its paired karga-core (device-signed), which forwards it to the configured provider, either local karga-whisper (bound to loopback) or the user's OpenAI-compatible API. Provider keys never leave the server. |
| K51 | `karga setup` offers dictation as **Skip**, **Local (karga-whisper)** or **Your own speech API**. Local checks the minimum system requirements first and installs the venv, the model and the user service only after consent. Nothing is downloaded when the user skips or picks an API. |
| K52 | Local speech offers a choice of models, each shown with measured speed, accuracy and size; the catalog (`karga-core/src/dictation/local.rs` `MODELS`) is data so more engines can be added. Today: faster-whisper `small` ("Balanced", the default, fits the 4 GB / 2 GB minimum) and `large-v3-turbo` ("Most accurate", offered only with 8 GB memory, 8 cores and 3 GB free disk). Both int8 on the CPU, threads = half the cores (2 to 8), language auto-detected once per recording or fixed. Re-running `karga setup dictation` changes the model and removes the old one. Benchmark 2026-11-25 (`karga-whisper/bench/results/multilingual`, FLEURS en/tr/de, 4 threads, error %, × real time): small 7.0/20.3/9.9, 13×, 0.6 GB; large-v3-turbo 5.2/11.1/3.3, 3.7×, 1.6 GB. Not chosen: Parakeet v3 (no Turkish), Qwen3-ASR 0.6B (3.7 GB memory), Omnilingual 300M (least accurate). V chose to offer the options (2026-11-25). |
| K53 | The connection stays warm for **3 minutes** after the app goes to the background (socket, one heartbeat a minute, the silent foreground-service notification), then parks as before. The 90 s grace after a turn stays. A return inside the three minutes sends at once instead of paying a reconnect first (1.7 s on the S9 over Tailscale). Android only, no server change. V chose 3 minutes (2026-11-25). |
| K54 | The **Model** sheet (top bar) changes this chat only and says nothing about defaults. It is one plain list of names: the model in use (checked) and up to three models this phone used recently, then **More models** for the providers and their models; no subtitle, no section headers, no radio rings. A pick spins in its row until Hermes confirms, then the check moves and the sheet **stays open** (rows keep their order while it is open); so does an effort pick. The default for new chats lives in **Settings › Chat › Default model** ("glm-5.4 · Medium"), which opens the same list titled "Default model", without the reasoning display switch: a pick writes the profile's default model through `profiles.configure` (Hermes 1.0.0 removed `config.set key=model`) and its default effort through `config.set key=reasoning` with `scope: global` (falling back to `--global` on older gateways), and the check moves. A model Hermes guards as expensive is asked about in Hermes' own words before it is written. Android only, no server change. V chose this layout (2026-11-26) over a default line or button in the chat's sheet, and `profiles.configure` for the default write (karga-dev #12). |
| K55 | **Slash commands** (F20) are Hermes', wired as Hermes Desktop wires them. The palette offers what `complete.slash` returns for the draft, through Desktop's gate over `commands.catalog`: no list of Karga's own, Hermes' descriptions, aliases and what Karga's buttons already cover left out. Send runs the command by `slash.exec`, then `command.dispatch` for what the slash worker does not serve (4018), and follows the directive: the bubble keeps the command as typed and the model gets Hermes' text. A command the catalog keeps for Hermes' terminal, settings or messaging platforms is not forwarded (Desktop's own sentences), and `/restart` and `/update` are never asked for from Karga. `/model` opens Karga's sheet. A half-typed name is completed by Send, never run. The goal banner reads Hermes' goal lines with Desktop's parser: "Goal · <title>", Pause and Resume are `/goal pause` and `/goal resume`, no progress number. Not in this pass: argument completions; `/new`, `/stop`, `/title`, `/compress` and `/branch` as app actions. |
| K56 | Loading never guesses and never jumps: while a value is read from the server its place is kept (the default line's space, a text-shaped placeholder for a list or a value) and nothing is labelled from values not yet read. Placeholders are text-shaped bars on `bg/sunken`, flat colour, pulsing slowly and shallowly (2.4 s, 60–100 % opacity; off with "remove animations"); never button-shaped. Speech is checked quietly once when the app opens (a health read, no audio, so K24 holds): the mic shows meanwhile and the banner appears only if the check still fails after a few tries; after that only Retry checks. V, 2026-11-26. |
| K57 | Two Android builds from one source (2026-11-26): `github` (as today) and `play` (no install permission; a delivered APK is a file like any other and is saved through Android's own file dialog). Neither build asks for a battery-optimisation exemption, and the app offers no battery setting. |
| K58 | Demo mode (2026-11-26): while no server is paired, the welcome screen's top bar offers "Try Demo" (Figma `Demo`, 248:15752; never on "Pair another server"). The demo is the real chat over a ready-made conversation, in both builds, with no server behind it and nothing kept: each launch starts again. Looking is free (conversations open, the thinking row, message actions, the context sheet; each conversation shows its own goal and context). Every change, and the menu's other destinations (Search, Automations, Capabilities, Settings), opens the call-to-action sheet ("Start using Karga", Figma `CTA`, 248:15878), whose two buttons leave the demo for real pairing. "Quit demo" ends it from the drawer. The top bar's status line and the drawer's footer say "Demo", over a neutral dot. |
| K59 | Public repository files (2026-11-27, V approved): `LICENSE` (MIT, Copyright (c) 2026 vcdsgn); `README.md` written for newcomers, with six screenshots of the demo in `docs/screenshots/` (to be replaced with captures from a release candidate); `SECURITY.md` (private reporting through GitHub); `CONTRIBUTING.md` (issues and pull requests welcome; `AGENTS.md` keeps the working rules); and a `PRIVACY.md` for the Play listing and a stable page. These, with `docs/BRIEF.md`, `docs/DESIGN.md` and `AGENTS.md`, are the whole documentation; no other Markdown files. |
| K60 | One live history (V, 2026-11-27): after publication, development happens in the public repository and nowhere else, and the maintainer installs his daily copy from a clone of it, so he uses what everyone gets. The old history of the private repository is archived privately, never published; the workshop folder is then pointed at the public repository and work continues there. Config, keys and pairing live outside the repository, so which clone a build came from changes nothing for them. |
| K61 | `karga update` follows the latest release by default (V, 2026-11-27): it fast-forwards to the newest release tag on the branch it was built from, so people who install never receive unfinished work. `karga update --edge` follows the branch itself; it is for a throwaway checkout that wants to try the branch tip. The maintainer's daily copy follows releases like everyone else's (V, 2026-11-27): unreleased work is tried only in the workshop. |
| K62 | A work-in-progress build sits beside the real one (V, 2026-11-27): `-Pkarga.sideBySide=true` gives the debug builds the application id `com.karga.android.dev` and the name "Karga Dev". Off by default, so the gate and a normal build are unchanged. Decided 2026-12-24: the switch also renames a release build that is asked for unsigned, so that speed is measured on what users get; a release that Gradle signs is never renamed. It pairs as a second device and never touches the installed app. |
| K63 | No code from outside the repository (V, 2026-11-27): karga-whisper is published complete. Its optional finals adapter for a private engine of V's was removed, with the setting, the log filter that existed for it and the benchmark script built around it (`bench/results/b12.json` stays as the record). What finishes a recording is the built-in chain: the larger final model when one is configured, then the internal full decode, then the window fallback. |
| K64 | No recordings in the repository (V, 2026-11-27): the eight benchmark clips are removed and `karga-whisper/bench/samples/` is ignored, so nobody's voice is published by accident. Whoever runs the benchmark records the lines in `bench/scripts/texts.sh` (and three seconds each of silence and noise) as 16 kHz mono PCM16 WAV files; the scripts say so when one is missing, before touching any results. The recorded results stay as measured, and the public-domain speech clip in `karga-whisper/fixtures/` stays for the end-to-end check. |
| K65 | The crow artwork is V's own work (V, 2026-11-27) and is released with the project under the MIT licence (K12, K46): the source drawing in `karga-client-android/brand/` and everything `tools/gen_karga_brand.py` makes from it. |
| K66 | Workshop and daily copy are kept apart (V, 2026-11-27). The workshop is the development checkout: branches, tests and improvements happen there, and it pushes to the public repository. The daily copy is a separate clean clone of the public repository, installed with the release installer like any user's, moved only by `karga update` to release tags, and never edited. The first public commit is the workshop's current tree on `main`; the old history is archived privately. On the phone, unreleased work is "Karga Dev" (K62); on the machine, a development server runs under its own identity (K67), never beside the daily setup without one. |
| K67 | A server run from a development checkout uses a second identity (V, 2026-11-27), so it never touches the daily setup on the same machine. `KARGA_HOME=<folder>` is the switch: every file Karga owns then lives under that folder (settings, paired phones, push state, speech keys, the speech module's files), and its ports sit ten above the daily ones (server 8914, dashboard 9129, speech 8915). Hermes itself is not Karga's: it stays where it is and is attached read-only. Under `KARGA_HOME`, `karga setup` installs nothing (no service, no program), `karga run` starts the identity's dashboard and server in the foreground and stops both when either leaves, and the wizard's dedicated Hermes profile is `karga-dev` instead of `karga`, which keeps the server's own work apart. Chats started on a phone paired with it go to the profile its setup saved, like the daily setup's (K68). `karga restart`, `karga update` and `install-karga.sh` refuse under `KARGA_HOME` and say why; a value that cannot be used is refused by every command and never ignored. The daily copy is set up as any user's copy is, without `KARGA_HOME`. |
| K68 | Phone chats use the server's Hermes profile (V, 2026-11-27; revised 2026-12-13 for bots, K79). The profile `karga setup` saves is the **default bot**: the one a paired phone reaches without naming one, and until K79 the only one. The server's dashboard runs in it (`hermes --profile <name> dashboard`, with `--isolated` for a named profile, since Hermes otherwise routes it to the machine dashboard, which runs in `default`; named even for `default`, so Hermes' sticky profile never decides), and karga-core checks every frame a phone sends against the server's bots. The pairing contract is unchanged. Until K79 the server set a request's `profile` to its own whatever the phone sent, so phones paired earlier (which send `default` on every frame) needed no re-pair; since K79 no frame is rewritten: one that names a bot of the server goes to Hermes as it came, one that names no profile goes to the default bot, and one that names another profile in any other way (another `profiles.*` verb, another key naming a profile, a cron delivery to another profile's Bot Chat) is refused with Hermes' own `profile_mismatch`; a frame karga-core cannot read is answered, never forwarded. Sessions, the chat list, pins, export, branch, automations, memory and notifications come from the bot's profile. A config written before K68 names no profile and serves `default`, as before; `karga setup` writes the saved one. Chosen over sending the profile to the phone at pairing: that would need a contract and app change and would leave the choice with the phone. The app used to label the server's profile with the name it stored at pairing (`default`); since 2026-11-27 the server names its own profile in `GET /health`, and the servers screens ask each listed server once while they are open. The stored name is left as it is: the server decides anyway, and a server from before K68 that does not say keeps it. |
| K69 | Publishing is one commit made from the workshop's tree (V, 2026-11-27). When V gives the go, with every gate green, the tree clean, and the exported tree clean in the secret scan and the personal-data search, the workshop makes a branch with no parent (`git checkout --orphan main`) and one root commit of the tracked tree, authored as the public identity (`vcdsgn`, GitHub noreply address). Only that branch is pushed to the new public remote: never `master`, never `--all` or `--mirror`. The check is a fresh clone of the public repository: `git rev-list --all` counts one commit, its author is right, and no hash of the old history is reachable. The old `master` history stays in the workshop as the private archive (K60), with a bundle of it kept outside the repository, and is not deleted until V says so. Release tags are made on `main` (K61). The full procedure is in the release plan, which is kept outside the repository. |
| K70 | The README is text only (V, 2026-11-27): no screenshots in the repository, so `docs/screenshots/` is gone and K59's six demo captures with it. The README says what Karga is, how to install it and where the full guide lives (karga.dev/docs); maintainer release signing moved to `CONTRIBUTING.md`. |
| K71 | The privacy policy lives in one place, the website: https://karga.dev/privacy/ (V, 2026-11-27). `PRIVACY.md` leaves the repository, which ends the part of K59 about it; the Play listing and the Data safety form point at the page. The rule of K59 stays: every sentence on the page must match what the code does, so a change to what the app sends or keeps is a change to the page too. The source of the site is not in this repository. |
| K72 | One reading column on wide windows (V, 2026-11-28). On a window wider than 640 dp (a foldable unfolded, a tablet, a phone turned to landscape) the chat keeps to one column of 640 dp, centred: the message list, tool rows, approval and question cards, file cards, banners, the dictation bar, the attachment row and the composer. Only the top bar and the background span the window. 640 dp rather than 600 or 720: with the 16 dp gutters it puts about 75 characters of body text on a line, the top of the readable range, and still leaves clear margins on a 10-inch tablet (800 dp) and on an unfolded foldable (841 dp). On such a window Run and Reject keep the width of their labels (96 dp at least) at the end of the approval card, Reject first and Run last, as the clarify card's and the dialog's answers already stand; the secret sheet's Skip and Save share a row the same way. A phone never reaches 640 dp, so a phone is unchanged. The chat's other sheets (model, tool detail, message actions, attach, context) still span the window. |
| K73 | Tables in a reply (V, 2026-11-28: the columns were spread across the screen and the numbers drifted to its end). A table is as wide as its columns and the 16 dp gaps between them, starts at the text's left edge and takes no spare width. Every column starts at its left edge, numbers included: Roboto Flex's figures share one advance width, so digits still line up, and one rule holds for every column, including a column of bare numbers with different digit counts. The header is the body size, Medium, in `text/primary`, over a 1 dp `border/default` rule; rows are separated by 1 dp `border/subtle` hairlines, and the rules run the table's own width. A cell wraps only when the table would otherwise overflow: columns wider than 220 dp (prose) wrap first, down to their widest word; only when even that is not enough does the table pin its first column and scroll the rest sideways, as before. The Figma data card's own table (F28.01 `Data / Table`, `KargaDataTable`) is not changed. |
| K74 | The **Reasoning** segments in the chat's Model sheet (V asked, 2026-12-02): a pick is sent as Hermes' own `/reasoning <level>` (`config.set key=reasoning`, scoped to this chat), never as a model switch and never as the profile default. The sheet stays open: the picked segment shows that it waits on Hermes and the others wait with it; on Hermes' answer the selection settles. A refusal keeps the old level and says so in one line inside the sheet, with no toast. A pick that got no answer is not sent again later; it settles on what the server says at the next read. An effort change leaves nothing in the transcript (the earlier in-chat line is gone). The level shown is the one Hermes last reported for the chat, at once when the sheet opens and refreshed by a read; the phone keeps no level of its own per model. A model pick carries the chat's level with it (`/model X --provider P --session --reasoning <level>`), because Hermes derives a switched model's reasoning from its own config again; with no level known, or one that is not one of Hermes' words, the model goes alone. Settings › Chat › Default model keeps its `--global` write. Android only, no server change. |
| K75 | Far-field dictation (V asked, 2026-12-02: far speech arrived at a very low level, quiet distant speech sat under the meter's floor or a few pixels high, so the animation "barely moved", and low-SNR audio detected the wrong languages). The phone raises quiet speech itself, in software, before upload, over the untouched `VOICE_RECOGNITION` source and without the platform's own gain control, so every phone behaves the same: a slow, bounded gain brings speech to −22 dBFS RMS, at most ×8 (+18 dB) and rising no faster than 12 dB a second; nothing under −50 dBFS raises it, loud speech is never attenuated, a peak limiter keeps raised samples under −1 dBFS, and every take starts from unity. The upload, the kept take and the meter all read the same gained bytes. The recording meter follows the take instead of one fixed scale: it tracks the room's noise floor (silence reads flat in any room; a sound that stays a whole second without one quiet frame is adopted as the room) and scales to the take's own speech peak, so quiet speech fills it and loud speech is not pinned at the top. With Language set to Auto the phone also sends its locale as `X-Karga-Language-Hint`; karga-core forwards it to karga-whisper as `?language_hint=`, and an unsure detection transcribes in that language while a confident one still wins. Auto stays the default; V dictates in English, so Language set to English remains the surest setting on that phone. On the server, karga-whisper raises quiet speech (under −37 dBFS) to −22 dBFS before each decode, never loud audio or silence, and never fixes a take's language on a detection made from speech that quiet. The speech API path has no such fields and gets none of that server-side help. |
| K76 | Link stability: a connection's traffic is counted and bounded (V asked, 2026-12-02). karga-core keeps live counters per connection id (frames and bytes each way, frames in the last second, the largest one-second burst) and shows them on `/health` under `connections` while the session runs; the process counters under `metrics` still move only when a session ends. When the phone sends more than 200 frames in a second, karga-core warns (at once for the first such second, then once every five seconds while the burst lasts) with the connection id, the count and the method names of the window's first frames, never an id or a parameter. The app keeps every frame it sends within the same 200 a second per connection: a call or a parked frame past the limit waits for room and goes out in order; an answer to a server request (approval, question, secret) is one tap of the user's: it is counted but never held back or refused. The device log carries the same burst line (`adb logcat -s KargaLink:*`). The limit is a guard, not the fix: the cause of the 2026-11-26 floods stays open under "Link stability". |
| K77 | A changelog (V, 2026-12-03): `CHANGELOG.md` at the repository root joins the documentation of K59. It lists what changed in each release, newest first, under the app's `versionName` and Play `versionCode`, in plain words for the people who install Karga, and names the decisions it follows. A release (a Play upload or a release tag) adds its entry in the commit that raises `versionCode`. Its short form is the Play release notes (500 characters at most). |
| K78 | No personal network data in the public tree (V, 2026-12-03: a test carried the real Tailscale address of the maintainer's machine, copied from a live reply). Examples use `192.0.2.x` or `100.64.0.x`, `example.ts.net` and `/home/user`. `tools/check_private.py` fails on any other Tailscale address, tailnet name or home folder in a tracked file, and runs in CI with the other gates; with `--terms <file>` it also looks for the maintainer's own terms, kept in a file outside the repository and never written here. |
| K79 | A server may offer a paired phone more than one bot (karga-dev #14; V, 2026-12-13; revised 2026-12-14 by K80). The default bot (K68) is always reachable. Until K80 every other bot was opt-in: `bots` in `karga.toml` named each, as Hermes profiles, and an install that named none, which is what `karga setup` writes, offered the default bot alone, exactly as before. A named bot was offered as soon as it was named, and shown as not served until the gateway had answered. Which bots Hermes lists, and which its gateway serves, is Hermes' own word, read from the gateway's descriptor the way `karga setup` reads it, when the server starts and every 30 seconds after; Karga probes nothing (K20). A bot the gateway does not serve is "not running" to the phone (DESIGN.md §3, F41): its frames still reach Hermes, which refuses them itself, so the phone always has Hermes' answer and never a verdict of Karga's that went stale. A bot Hermes no longer lists has left the server: it leaves `GET /health` and the wake watcher, and its frames are refused. No frame is rewritten. One that names a bot of the server goes to Hermes as it came, one that names no profile goes to the default bot, and one that names any other profile is refused with Hermes' own `profile_mismatch`. Refusing was chosen over redirecting to the default bot, which would hide from the phone which bot answered (V, 2026-12-13). Consequence, accepted with it: a phone that sends `default` on every frame (paired before the server named its profile, K68) is refused on a server whose default bot is another profile; such a server names `default` among its bots, and those phones need no re-pair. `GET /health` keeps `profile`, the default bot, and adds `profiles`: every bot with whether the gateway serves it, the default bot first. The answer to a `profiles.list` reaches the phone with the server's bots only and without their home paths. The one model the server answers itself is the default bot's; a question that names another bot is Hermes'. The wake watcher holds each bot's Bot Chat over a socket of its own. A change to `bots` in the config took effect at a restart, like every key but the devices. The setup wizard has no bots screen: until K80 a server's other bots were lines in its config. On the phone, choosing a bot is karga-dev #15. |
| K80 | Every Hermes profile of the machine is a bot a paired phone can reach, listed automatically: D1 as karga-dev #9 states it, V's decision A of 2026-12-14 (karga-dev #20). This revises K79. The default bot (K68) comes first, and every other profile follows as the machine's gateway lists it; nothing in the config names a bot, and `karga setup` writes no `bots` line (one written by hand under K79 still loads and changes nothing). V saw it on 2026-12-14: the rail of a server whose machine has several profiles listed `default` alone, because K79 made the others opt-in by a line whose only mention was a comment in the config, a route nobody finds; D1 had been the decision on record since 2026-12-10. What K79 keeps: which profiles Hermes lists, and which its gateway serves, is Hermes' own word, read when the server starts and every 30 seconds after, and Karga probes nothing (K20); a bot the gateway does not serve is "not running" to the phone (DESIGN.md §3, F41), its frames still reaching Hermes, which refuses them itself, so the phone always has Hermes' answer and never a verdict of Karga's that went stale; a bot Hermes no longer lists has left the server, and its frames are refused; no frame is rewritten (one that names a bot of the server goes to Hermes as it came, one that names no profile goes to the default bot, and one that names any other profile is refused with Hermes' own `profile_mismatch`); `GET /health` keeps `profile`, the default bot, and `profiles`: every bot with whether the gateway serves it, the default bot first; a `profiles.list` answer reaches the phone with the server's bots only and without their home paths; the one model the server answers itself is the default bot's, and a question that names another bot is Hermes'; the wake watcher holds each bot's Bot Chat over a socket of its own. Before the gateway has answered for the first time only the default bot is offered, since the others are known by its answer alone. A phone that sends `default` on every frame (paired before K68) now reaches a bot on every server: the gateway always lists `default`, so where the default bot is another profile, `default` is a bot of its own and those frames are forwarded. Nothing is new in `karga setup` or on the phone: a server offers the profiles, and the phone lists what it offers. |
| K82 | The phone keeps recent chats (V, 2026-12-22): the newest page of the chats last opened, per server and bot, in the app's private storage, so that a chat is on screen at once and can be read offline. Bounded in number and size, never backed up, and removed with the chat, its bot and the pairing. The server stays the truth: what was kept is replaced by what it answers. The privacy page (K71) says so from the release that ships it. Not built yet: BL-32. |
| K83 | The drawer's Tasks row is hidden until background work (Flow 15) is built (V, 2026-12-22). The drawer frames keep it; a build without it is no deviation until then. |
| K84 | A paired phone can neither restart Hermes' gateway nor update Hermes (V, 2026-12-22): karga-core no longer serves `POST /api/gateway/restart`, `POST /api/hermes/update`, the update check and the status of the two actions. No screen used them. Reading Hermes' memory status (`GET /api/memory`) stays. |
| K85 | The Mac client is built to its own Figma file (V, 2026-12-08, confirmed 2026-12-29): Flows 00 to 36 at Android's numbers and Flows 40 to 45 of its own. Android stays the reference for behaviour, words and order. Where the file differs from an Android rule, the file holds on the Mac: the system's blue for selection and primary actions, status colours beside words (K11, K21), a chat column of 680 pt (K72), SF Pro and the system's monospaced face. Lavender stays with dictation, recording and focus. |

Further Android design decisions:
- **Pairing input:** paste of the same `karga-pair://` payload as the QR, followed by the same confirmation.
- **Notifications** for approvals/questions never carry conversation content or server names. On the lock screen they are generic; on an unlocked phone a server with several bots names the bot (V, 2026-12-10, karga-dev #9 D3).
- **Bots (Android, karga-dev #9; V, 2026-12-10):** the word is "Bot" (D2), and Hermes' "profile" stays in detail lines. The drawer has a rail on every server, with one bot or several, so the drawer frames of Flows 17, 24 and 27 change with it. A bot is muted by the Notifications switch in its menu and in Settings › Bots (D4). The active bot, the read state, pins, hidden bots and mutes belong to the device, and nothing syncs (D5). The flows are specified in [DESIGN.md §3](DESIGN.md#3-android-client).
- **Busy input** falls back to Queue only if neither the user nor the server chose a mode.
- **Persistent server changes** (default model, approval policy) need an explicit confirmation naming the server/profile.
- **Message actions:** Branch from here, not Undo.

## 4. Dictation harness

**Karga owns:** the recording and draft lifecycle (start, stop, cancel, finalize, edit, send, retry without losing words); a provider-adapter boundary; endpoint/model/credential configuration with capability validation; the text-quality layer (sentence boundaries, punctuation, grammar, protected vocabulary); an evaluation corpus (English, Turkish and mixed technical vocabulary proposed); transparent failure (the raw transcript stays recoverable; a late transcript never overwrites the user's edits).

**The user chooses:** a transcription engine that actually accepts audio, and optionally a separate text-refinement endpoint.

**Guardrails:**
- An OpenAI-compatible chat endpoint is not an audio-transcription endpoint. Do not promise partials or model discovery a provider lacks.
- No mandatory downloads, GPU drivers, inference daemon or phone-local model. No dependency on the commercial Wispr Flow service.
- No automatic switch from a private endpoint to a cloud one.
- Credentials never appear in committed config, build constants, exports, screenshots or logs.
- Cleanup is not an instruction channel: no tool execution, translation, factual additions or creative rewriting.
- No auto-send. Flow: record → draft → refine → edit → send.

The guided local install of karga-whisper is committed scope (K51). It is always optional; the API path needs no download.

## 5. Open questions

- **Networking:** listener/ACL diagnostics; public HTTPS deferred.
- **Link stability (2026-11-26, evidence only; 2026-12-02, instrumented; 2026-12-04, one lead closed):** three bursts of ~85-byte frames from the phone (61,007 / 51,112 / 36,645 messages in 19–51 s), each on a fresh second connection a few seconds after a model switch on the same chat; after each, large reads (model list, chat list) time out and some switches answer with an error until the gateway's RPC backlog drains or karga-core is restarted. The gateway's own log of that day is rotated away, so the frames' method is not recoverable. Since K76 both sides count by connection while it runs: `/health` `connections` and a `karga-core` warning line with the method names of a burst's first frames, and the app's `KargaLink` line, with a guard at 200 frames a second. The next flood names its own method. Still open, the cause: no path in the app was found that sends without waiting for its answer (outbox flush, replay, ping and settings resend all wait), and every flood in the journal opened 1–20 s after a push wake to the same device, two of five as two sessions opened in the same millisecond, which points at a second, orphaned client on a cold-start wake, outside the files of K76. That second client was possible: `applyConfig` decided from a config written before the client started and a client written after it was published, so two of the three cold-wake entries (the config observer, the foreground return, the wake) could each start and publish one, and the loser was never stopped. Reproduced in a JVM test and closed on 2026-12-04: one owner (`ConnectionOwner`) serializes every start, replacement and park and decides each from the state under its lock. Whether the floods were that orphan stays open; the device log now names the link's generation on every wake, beside the K76 lines. The commit that added the 2026-11-26 line holds the evidence.
- **Notifications:** the remaining wizard and phone questions of 2026-11-24 (17 of 23 still open).
- **Deployment:** scope of an optional runtime installer.
- **Server:** how the inline action that authorizes a sample test is presented.
- **Chat contract:** `session.create` idempotency replay. The duplicate-send risk has an answer since Hermes 1.0: `prompt.submit` takes a `submission_id`, and the app sends each message under one (DESIGN.md §6, Sends).
- **Android:** chat full-text search capability; memory review via `/memory`; multiple servers in v1.
- **Bots (karga-dev #9):** V decided D1 (every profile on the machine is listed), D3 (the bot's name on an unlocked phone, never content; the lock screen stays generic) and D6 (the bots of the server the app is on) on 2026-12-10, and chose the rail at the drawer's edge for Android, on every server, with one bot or several. V confirmed D2 ("Bot"), D4 (the mute switch in the bot's menu and in Settings › Bots) and D5 (the active bot, read state, pins, hidden bots and mutes belong to the device) the same day. V approved the frames F37–F43 and the assumptions A1–A12 (DESIGN.md §3) on 2026-12-10: they are the Android specification of the bots flows, not built yet. The Mac's frames (K85) have no bots yet: BL-51.
- **Design backlog:** a bot avatar creator, so a bot can have a picture of its own (V, 2026-12-10). Until then a bot shows its initial.
- **Release:** full Hermes capability review and release cut. TTS and voice conversation are not implied by dictation.

## 6. Backlog

Written 2026-12-22 from a read of the whole repository at `a2ff4516`, the open issues, and Hermes v1.0.8 as installed (read-only). At that commit every gate is green (Android 4,220 tests, Rust 950, speech 76, none failed), so what follows is what the tests do not catch. How to take an item is in [AGENTS.md](../AGENTS.md#working-from-the-backlog).

**How to read an item**
- **Evidence.** *Proven*: a test asserting the right behaviour was run against `a2ff4516` in a throwaway copy and failed. *Read*: found by reading the code on both sides, not run. *Reported*: seen by V, in the issue named. Line numbers move; the names of functions are given instead.
- **Size** is scope, not time: S is one or two files, M is one component, L crosses components or changes a contract.
- **Paths.** `A/` is `karga-client-android/app/src/main/java/com/karga/android/`, `C/` is `karga-core/src/`, `H/` is the Hermes checkout (read-only, hard rule 1).
- **Lanes.** Items of one lane touch the same files: one at a time, in the order given. Different lanes can run side by side in separate worktrees.

| Lane | Files | Order |
| --- | --- | --- |
| Chat core | `A/ui/karga/chat/GatewayChatPort.kt`, `A/ui/chat/TypedChat.kt` | BL-70, BL-71, BL-54, BL-57, BL-56, BL-40, BL-31, BL-32 |
| Notices | `A/notify/`, `A/ClientRuntime.kt`, `A/MainActivity.kt` | BL-62, BL-68, BL-35, BL-33 |
| Screens | `A/ui/chat/KargaChatScreen.kt`, `KargaChatStage.kt`, `KargaChatsHost.kt` | BL-64, BL-69, then BL-36, BL-37, BL-46 |
| Mac | `karga-client-macos/` | BL-72 to BL-76, BL-50, BL-77 to BL-83, then BL-84 to BL-92; BL-51 beside them |
| Any | tools, CI, single files | BL-17, BL-30, BL-34, BL-38, BL-39, BL-42 to BL-45, BL-47, BL-53, BL-55 |

**Release gates.** The app is ready for people other than V when stages 1 and 2 are done, BL-30's numbers are recorded and BL-42's scenarios pass on a device. Stage 3 and 4 items that are left then are known and listed, not discovered by users.

### Stage 1: nothing is lost, and every answer arrives

#### BL-68 A wake tells what is new, once
Lane: notices · Size S · Priority 2 · New · All *proven* on a device but the last, seen once

**Why.** Four small faults beside each other. The first wake after a pairing has no marks to compare with (`WakeDigest.changed` takes the list as its start), so an approval asked then brings "New activity — open Karga" and not "Approval needed"; the next ones are right. A wake for an approval or a job also posted "Reply ready" for a chat whose reply had been read on the phone minutes before: what the digest compares with (`wakeMarks`) moves with a wake alone, not with what the open app showed. The generic "New activity — open Karga" stays in the shade after the app was opened, where the others go: `WakeNotifier` posts it past the keys that `onForegrounded` clears. And a Run tapped the moment its card appeared, as the chat was still being joined, left the card as it was with no word; the same tap later ran the command. The cause is not known: `answer` in `GatewayChatPort` returns false without a word when it does not hold the request or is not online.

**Change.** A chat on screen moves its mark as its rows arrive, and the marks exist from the first time the app is left. Opening the app clears the generic notice. Find why the early tap was lost; an answer that cannot be taken yet waits for the join, or says so. Whether a wake that finds nothing posts at all is decision V4.

**Tests.** The first wake after a pairing, with a new chat that waits for an approval; A reply read in the open app, then a wake for another chat; the generic notice and `onForegrounded`; an answer during a join.

**Done.** `scripts/qa-karga-wakes.py approval` and `job` report no other notice.

#### BL-58 A question that came just before the app was left is announced
Lane: notices · Size S · Priority 2 · New · Seen on a device

**Why.** A question or an approval that arrives while the app is open posts no notice, whatever chat is on screen, and leaving the app does not post one either. Asked in one chat while another was on screen, five seconds before the app was left, it waited out its 90 seconds with an empty shade.

**Change.** As the app goes to the background, post the notice of every request that is still open and was not on screen, by the same words and the same mute. Beside it: a notice's tap opens the chat with the keyboard down, for it covers the question.

**Tests.** `NotificationCoordinator`: an open request in another chat, in the chat on screen, in a muted bot, and one answered before the app is left.

**Done.** On a device, the same steps bring the notice.

#### BL-70 A waiting question is on screen after a cold start, every time
Lane: chat core · Size S · Priority 1 · New · Seen once, in the nightly scenarios

**Why.** The scenario `question-after-kill` failed once on GitHub's emulator, on the code of 0.1.16: the app was ended while a question waited, and after the start the chat stood on "Thinking" without the card for 40 s. The server had answered both resumes with the chat's open question, and the replay of its three events came after them. All other runs passed, so it is an order of answers that is seldom met. What drops the request is not known; `routeAsk` and `holding` in `GatewayChatPort` are where to look.

**Change.** Reproduce it in `GatewayChatWatchTest` with the answers in that order, then keep the request until its chat is on screen.

**Done.** The failing order is a test, and the scenario passes ten times in a row on an emulator.

#### BL-71 A reply that ended after a compaction comes back as that reply
Lane: chat core · Size M · Priority 1 · New · Issue #32 · Reported, not reproduced

**Why.** A long turn that Hermes compacted while the app was away came back as "Reply interrupted" with Retry, though its reply was finished: the turn on screen is matched to the rows by its prompt or its message id, and a compaction leaves neither. Retry then asks for the same work again. The evidence and the likely cause are in the issue.

**Change.** Match a turn by something a compaction keeps, and offer Retry only for a message that has no answer.

**Done.** A turn compacted while the app is away, played by the fake Hermes, comes back whole and without Retry.

#### BL-62 A refused replay does not keep the phone offline
Lane: notices · Size S · Priority 2 · New · *Proven* with a fake Hermes

**Why.** On every connect the app asks `session.events.since` for each chat it knows. A refusal that says the chat is gone is taken (`replayOneSession` in `A/net/GatewayClient.kt`); any other reason ends the connect, and the next one asks the same again: the phone reconnects for ever, and no chat of any bot can be used. No such refusal has been seen from Hermes 1.1.0; #26 was this fault with the reason Hermes gives for a chat it dropped.

**Change.** A refusal that is not "try later" counts as a truncated replay of that chat, as an answer that cannot be read does. "Try later" and a lost socket end the connect as now.

**Tests.** A replay refused with `permission_denied`, and one refused with a reason the app does not know: the connection stays, and the chat reads itself again.

**Done.** Both tests, and no scenario fails.

#### BL-17 The fixes of #29 and #30 are proven on a device and released
Lane: release · Size S · Priority 1 · Closes #29, #30 · Released in 0.1.15

A return to a reply that ended meanwhile, also with a background job that ends after the turn, and the drawer's recent chats were checked on a device.

**Left.** Post the evidence on both issues and close them.

### Stage 2: every control does what it says

#### BL-64 Sentences name the server and the reason they mean
Lane: screens · Size S · Priority 2 · New · *Read*

**Why.** Some sentences still carry the frames' sample server: "removed from studio" (`KargaChatsCopy.deleteBody`), "on studio" in `KargaSecretCopy.SECRET_HELPER`, `PASSWORD_HELPER` and `SAVED_TOAST`, `KargaApprovalCopy.ALWAYS_DETAIL` and `KargaSettings`' `CLEAN_UP_DETAIL`. An answered approval says "this server" where its dialog names it. Two more say what may not be true: a recording that cannot start for another reason than the permission (another app holds the microphone) reads "Microphone is off for Karga"; and the microphone question says "Audio goes only to <server> for transcription." also where that server sends it on to the user's own speech API (K51).

**Change.** Pass the server's name, as the dictation sheets have it. A capture that failed with the permission there says so ("The microphone is in use by another app."). With an outside API the question reads "Audio goes to <server>, which sends it to your speech API." New copy is a draft until it is approved.

**Tests.** Each sentence with a server of another name; a source check that no copy says "studio".

**Done.** No sentence on a device names a server the phone is not paired with.

#### BL-69 Compress can be reached before the context is nearly full
Lane: screens · Size S · Priority 3 · New · *Proven* on a device · Needs a decision and a frame

**Why.** The only way to the Context sheet, and so to Compress, is the banner at 85 %. Hermes 1.1.0 compresses by itself at 50 % unless its configuration says otherwise, so on a usual server the banner, the sheet and the button are never seen.

**Change.** A place where the sheet can always be opened. Which one is to be decided.

**Done.** On a device: a chat at 12 % shows its context and can be compressed.

### Stage 3: fast on a long chat and a slow link

#### BL-30 Speed is measured before it is changed
Lane: any, first of this stage · Size S · Priority 1 · Needs V10

`scripts/bench-karga-device.py` measures a phone against the fake Hermes; the times are the app's `VxPaint` lines (DESIGN.md §6). The first numbers, 0.1.16 with those lines, minified, on an Android 10 phone, lowest and highest of three tables (each time the middle of five, the return taken once):

| | 50 rows | 500 rows | 5,000 rows |
| --- | --- | --- | --- |
| Open a chat, ms | 828–910 | 943–1,487 | 1,358–1,373 |
| Cold start to the composer, ms | 1,994–2,013 | 1,977–2,012 | 1,971–2,049 |
| Cold start to the transcript, ms | 2,943–3,088 | 3,140–3,323 | 3,986–4,139 |
| Return after 5 minutes, ms | 2,751–3,660 | 3,232–3,747 | 3,524–5,320 |
| Bytes of that return | 17 KB | 130 KB | 1.27 MB |

Slow frames: 93–95 % while a reply streams (a tenth of them over 61–65 ms), 3–5 % while the drawer scrolls. What stands out: a return after the connection was parked reads the whole chat again (BL-31, BL-32), and hardly a frame is on time while a reply streams (BL-36, BL-37).

**Left.** The budgets, set from these numbers (V10); later items quote before and after against them. The return needs `--returns 3` before a change to it is judged: one alone varies by a third. Compare two builds on one day over one link, never with this table alone: opening a chat downloads it, and the composer's time does not show a slow link. Compared so, over one slow link, a chat of 5,000 rows opened in 5,385 ms on the build of this table and in 5,094 ms on the newest.

**Done.** The budgets stand here.

#### BL-31 A long chat opens at its end
Lane: chat core · Size L · Priority 2 · Needs BL-09, BL-10, BL-30 · *Read*

**Why.** Opening a chat downloads and parses all of it. Hermes 1.0 pages a stored chat without attaching: `session.transcript {order: "latest", limit, cursor}`, announced as `session-transcript-v1`. The whole decoded answer, tool results included, is also kept for as long as the chat is open (`transcriptRead` in `GatewayChatPort`), beside the turns made of it.

**Change.** Attach with `omit_messages`, read the newest page, and load older pages as the reader nears the top, keeping the place. Turns that span a page edge are joined by row id. An older gateway keeps the whole read. Every place that compares the screen's rows with the server's (`resync`, `holdsAfter`) works on the loaded window.

**Tests.** Page edges inside a turn, a compaction row, `reset: true`, a reconnect with two pages loaded.

**Done.** BL-30's numbers for 5,000 rows are close to those for 50.

#### BL-32 The last chat is readable at once, and offline
Lane: chat core · Size L · Priority 2 · K82 · Needs BL-31

**Why.** Nothing of a transcript is kept on the phone, so a start without a connection shows nothing at all, and every start waits for the network.

**Change.** Keep the newest page of the chats last opened, per server and bot, in the app's private storage (K82), with a bound on number and size that this item proposes from BL-30's numbers, and outside Android's backup. Draw it first, marked as not yet refreshed, then replace it by row id. Remove it with the chat, the bot and the pairing. `HistoryCleanup` must not delete it. The privacy page changes with the release that ships it (K71): draft the sentence here for V.

**Done.** In flight mode, a cold start shows the last chat, read-only, with the connection line.

#### BL-33 A connect asks only for what the app uses
Lane: notices · Size S · Priority 2 · New · *Read*

**Why.** Each time the app comes online it may fetch the stop-notice texts and Telegram's command menu, each with a signed challenge. No screen reads either since the chat was rebuilt. For the menu karga-core starts a Python process of Hermes (about 1.3 s by its own comment).

**Change.** Remove both from `ClientRuntime` with their classes (`StopNoticeHttp`, `CommandsMenuHttp`, `CommandMenuRepository`, `CommandMenuStore`, `domain/StopNotice`). Keep the server routes for one release, since installed apps still call them, and note the release in which they go.

**Tests.** A connect test that lists the requests made: speech settings, notifications, health.

**Done.** The same list on a device's connect, from karga-core's log.

#### BL-34 One HTTP client
Lane: any · Size S · Priority 3 · New · *Read*

**Why.** About fifteen classes build an `OkHttpClient` of their own, each with its connections and threads, and `testSpeech` builds one per tap. Requests to one server never share a connection.

**Change.** One base client in the runtime; each class takes `base.newBuilder()` with its own timeouts, which shares the pool. The socket keeps its ping setting. The demo keeps its client that refuses every call.

**Done.** A connect opens one HTTP connection to karga-core beside the socket.

#### BL-35 A wake reads one list, not whole chats
Lane: notices · Size S · Priority 2 · New · *Read*

**Why.** For each chat that grew, `runWakeDigest` downloads the whole transcript to find the last reply (the 230 to 376 KB per background visit noted on #23), one after the other, inside the 20 s a wake has. With several bots a notice never shows the text, so it is downloaded for nothing.

**Change.** Ask the list with `picker: true` and take `last_reply`. With several bots, only its presence matters. Fall back to a resume where the gateway has no picker fields. Check that the listing covers closed chats as well (#30's two feeds).

**Tests.** A wake with three grown chats sends no `session.resume`.

**Done.** Under 20 KB for a wake with one new reply, from `/health`.

#### BL-36 The list draws only what changed
Lane: screens · Size M · Priority 2 · Needs BL-30 · *Read*

**Why.** Turns are listed without keys, newest first, so each new turn shifts every item's position and its remembered state (an open reasoning row, the "streaming" flag) lands on another turn. `expandedReasoning` is kept by position and survives into the next chat. With reasoning hidden, `KargaChatStage` copies every turn on each piece of text. The drawer and search are plain scrolling columns that build up to 1,000 rows at each opening.

**Change**
1. A stable key per turn (row id, else turn id, else a local id given at Send), and remembered state keyed by it and by the chat.
2. `LazyColumn` for the drawer's sections and for search.
3. Hide reasoning where it is drawn instead of copying the state.
4. Make the state types stable to Compose, and check with the compiler's report that a piece of text recomposes the running turn alone.

**Tests.** An open reasoning row stays with its turn when a new one arrives, and is closed in another chat.

**Done.** Slow frames in BL-30's streaming and drawer runs, before and after.

#### BL-37 A fast reply is drawn once per frame
Lane: screens · Size S · Priority 3 · Needs BL-06, BL-30 · *Read*

**Why.** Every piece builds a new string of the whole reply and a new list of turns. The cost of one piece grows with the length of the reply.

**Change.** Collect the pieces that arrive within a frame and apply them together; anything that is not text flushes them first, so the order stays. Measure before going further, for example a builder for the running turn.

**Tests.** Tool, card and end events keep their place in the text. No text is lost when a turn ends inside a frame.

**Done.** BL-30's numbers for a 20,000-character reply, before and after.

#### BL-38 A faster cold start
Lane: any · Size M · Priority 2 · Needs BL-30, decision V3 for the splash

**Why.** The splash holds the screen for 1.4 s before the chat is composed, and there is no baseline profile, so the first start after each update runs uncompiled code.

**Change.** Compose the chat under the splash and start reading it at once. Add a baseline profile for launch, opening a chat and the drawer (AndroidX tooling, build time only; check it against hard rule 6). Move the first key and settings reads off the start path where BL-30 shows them.

**Done.** Cold start of a release build before and after.

#### BL-39 Files on the phone are bounded
Lane: any · Size S · Priority 3 · New · *Read*

**Why.** `cache/agent-media` and `cache/captures` only grow; Android clears them when it likes. Kept thumbnails stay after their chat is deleted.

**Change.** Delete a camera capture once it is staged. Bound `agent-media` by size, oldest first, never a file on screen. Remove thumbnails with their chat and with the pairing.

**Done.** Tests for each, and unpairing leaves nothing of that server behind.

### Stage 4: easier to change, harder to break

#### BL-40 The chat port is taken apart
Lane: chat core, after stage 1 · Size L · Priority 2 · New · *Read*

**Why.** `GatewayChatPort` is 2,899 lines: turn routing, opening, sending, attachments, models, settings, automations, skills, cards. Its routing state (`holding`, `held`, `ownRunning`, the stream position) is plain fields touched by several coroutines on a pool of threads and by the caller's thread. Most bugs of December were in this file.

**Change**, each step a commit with the tests green and no change in behaviour:
1. Confine the routing state to one thread (`limitedParallelism(1)`), callers included.
2. Move out what does not touch it: models and effort, settings, automations, capabilities, the chat list, attachments.
3. Make the turn router a pure state machine, events and answers in, updates out, with no client in it, tested from recorded shapes (`testdata/fixtures`, synthetic).
4. What is left opens, follows and sends.

**Done.** No file over 800 lines in the chat's core. The router's tests need no fake socket.

#### BL-42 The scenarios that broke are run before each release
Lane: any · Size S · Priority 1

`scripts/qa-karga-scenarios.py` plays them on a phone or an emulator against a real karga-core and a fake Hermes. Each of the eleven passes on the current build. Nine fail on the build before their fix (the one for the second bot because that karga-core leaned on the dashboard's relay, which the fake does not have); `away-during-a-reply` passes there too, and `socket-lost-in-a-reply` was not run on an older build.

**Left.** The workflow (`.github/workflows/scenarios.yml`) passes on GitHub since 2026-12-25. After ten green nights in a row, run it on pull requests too.

**Done.** Ten green nights, and a pull request that ran it.

#### BL-43 A red check means a defect
Lane: any · Size M · Priority 2 · *Measured*: of the last 35 runs 6 failed and 2 were cancelled

**Why.** At least three of the six failures were in the Mac job. A check that fails by chance is ignored when it is right.

**Change.** Go through the six logs, name each cause, and fix the timing in the test or the code under it; no retries that hide it. Keep the failing tests' names in the job summary for the Mac and Rust too, as Android does.

**Done.** 20 runs in a row on `main` without a failure that a second run turns green.

#### BL-44 Dead code goes
Lane: any, after BL-33 · Size M · Priority 3 · New · *Read*

**Why.** Files with no caller outside tests make the app look more finished than it is, and mislead whoever reads it. By a name search: `domain/ToolRunSummary`, `SubAgentFold`, `ChoicePicker`, `BusyAck`, `DayDivider`, `UsageFooter`, `AgentStatus`, `StreamParseCache`, `MessagePartsRender`, `net/SessionRecovery`, `net/PairingQr`, `notify/inbox/`. The banner, unread count and visible-chat state of `CronChannel` have no reader either. Comments still speak of "the ViewModel".

**Change.** Confirm each with the compiler, then remove it with its tests in one commit per group. Keep `KargaBackground` (Flow 15), which will be built later (K83).

**Done.** The suite passes, and the commit lists what went.

#### BL-45 karga-core starts cleanly at boot
Lane: any server · Size S · Priority 3 · Noted on #20 · *Reported*

**Why.** At boot the tailnet address is not there yet, the bind fails (os error 99), and systemd starts the service again 5 s later.

**Change.** In `C/runtime.rs`, wait for the configured address with a bounded back-off, say it once in the log, and stop with a plain message when it never comes. Any other bind error still fails at once.

**Tests.** An address that appears later, one that never does, and a port in use.

**Done.** One clean start in the journal after a reboot of the test identity.

#### BL-46 A usable app for everyone
Lane: screens · Size M · Priority 2 · New

**Why.** Accessibility was built in part by part, and nothing in the repository records a check of the whole app.

**Change.** Walk each flow with TalkBack, at 200 % font size, in landscape and with animations off. List the defects here first, then fix them. To look at first: a new reply and a card are announced once and not piece by piece; focus moves into an opened sheet and returns; every target is 48 dp; the composer stays usable at 200 %; contrast of muted text on both themes.

**Done.** Send, answer, approve, switch chat and dictate, all done with TalkBack alone on a device.

#### BL-47 The release build is the build that is tested
Lane: release · Size S · Priority 1

Both flavours' release builds are built by the gates' workflow, the scenarios run on the minified build on an emulator (`scripts/throwaway-release.sh`, `qa-karga-scenarios.py --release`), and CONTRIBUTING.md has the release's steps, the mapping file among them.

**Left.** 0.1.16 is the first release made by the list. Its last steps are open: the signed APK installed over the release before, and the release published.

**Done.** 0.1.16 is published by the list.

#### BL-53 `karga run` starts the server it was built with
Lane: any · Size S · Priority 2 · K67 · *Proven*

**Why.** `run_identity` (`C/install.rs`) looks for `karga-core` on `PATH` before it looks next to itself. On a machine with an installed Karga, `KARGA_HOME=<folder> ./target/debug/karga run` therefore runs the installed server under the second identity: a change in the checkout looks untested or broken, and nothing says so (`/health` and the first log line name the installed build).

**Change.** The `karga-core` beside the running `karga` first, `PATH` only when there is none. Say in one line which file was started. `karga update` and the services keep their own way.

**Tests.** A `PATH` with another `karga-core` first: the one beside the program is chosen.

**Done.** With Karga installed, `karga run` from a checkout logs the checkout's commit. Until then: `PATH=<build folder>:$PATH`.

#### BL-54 Two reads of one chat keep their order
Lane: chat core · Size S · Priority 1 · New · *Proven* for (2), the rest *Read*

**Why.** Everything in `GatewayChatPort` runs on one thread, but two of its reads can be under way at once. Since a turn is matched by its `submission_id` (DESIGN.md §6, Sends), an older answer no longer doubles a turn, shortens a reply or undoes an end on Hermes 1.0. What is left: (1) `positionStream` takes its place from whichever answer came last, so an older one can make the next piece look like a hole, and it is dropped until the turn ends; (2) the cards of an older answer (`waitingCards`) can take down one that is open; (3) `nameRunning` takes the answer's `started` id even while the router follows another turn; (4) on the older wire, without ids, both faults of before remain. (2) was seen on a slow emulator: a question waits, the app is ended and opened, and in 2 of 8 runs the chat came back on "Thinking" without the question's card, though each answer listed it, until Hermes took the question back (scenario `question-after-kill`).

**Change.** A read says at its start which one it is; an answer that is not of the latest read moves neither the stream nor the cards, nor names the turn. `endTurn()` ends the turn the answer was asked about.

**Tests.** In `GatewayChatOrderTest`, two reads answered in reverse order around a piece and around a question; one pair on the older wire.

**Done.** The tests pass, and `question-after-kill` passes ten times in a row on an emulator.

#### BL-56 A reconnect asks only about chats it can still use
Lane: chat core · Size S · Priority 2 · New · Seen on a device

**Why.** The app keeps a watermark for every chat it ever heard an event of, and asks `session.events.since` for each on every reconnect: fifteen asks on a phone in use for one day, all but three answered as truncated, with no event. Each ask makes Hermes load that chat again, and the list only grows.

**Change.** Forget a watermark whose replay is truncated and is not the open chat's, and those not touched for some days; ask for the open chat, the scheduled jobs' channel and the chats with a request open, and let the drawer's list say what else is new.

**Tests.** `GatewayClientTest`: a reconnect with ten old watermarks asks for the chats in use only, and a truncated one is asked once.

**Done.** On a device, a reconnect asks for no more than three chats.

#### BL-57 A turn the phone lost sight of comes back whole
Lane: chat core · Size S · Priority 3 · New · *Read*

**Why.** After a lost connection whose replay was cut, the phone's own running turn keeps the tool rows it had: those that ran meanwhile are in the server's rows and are not shown (`merged` in `ScreenRows.kt` keeps the screen's list). The rebuild of an own turn at a join (`joinOpenChat`) is reached by no test. A whole replay after an earlier read of the rows could append text that is on screen, since a piece of an own turn is appended and not placed.

**Change.** Take the tools of the running turn from the rows by their call id, adding what the screen lacks; place the pieces of an own turn as those of any other.

**Tests.** In `GatewayChatOrderTest`: a tool that runs while the socket is down, with a cut replay and with a whole one; a stopped message and a command on screen in the drawn orders.

**Done.** The tests pass, and `question-offline` with a second tool shows every row once.

#### BL-59 A file added without a connection waits like a picture
Lane: chat core · Size S · Priority 3 · New · *Read*

**Why.** A picture added with no connection stays on the phone and goes with its message. A file fails at once ("Could not attach. Try again."): Send then holds the message back, and the file has to be added again. A file added while a reply runs, or behind a waiting message, is kept with its bytes, but `putUp` in `GatewayChatPort` puts everything it keeps up as a picture: the server refuses it, and the message comes back to the composer. On an older Hermes, a Retry pressed while a stopped send still uploads its picture can carry that picture twice.

**Change.** Keep a file's bytes as a picture's are kept, attach it inside the send, and compose the prompt's reference then. On the older wire, take a stopped send's picture off the session as soon as its place is known.

**Tests.** `GatewayChatPicturesTest`: a file added offline, a restart, the network back: one message with its file. The same with a file added while a reply runs.

**Done.** On a device: a text file sent offline arrives with its message.

#### BL-55 Comments and tests say what the code does, not who asked for it
Lane: any · Size S · Priority 3 · Hard rule 10 · *Read*

**Why.** About 200 comments, test names and messages in the sources name the maintainer or tell what was seen on their phone, from before the rule.

**Change.** Reword them to the fault and the behaviour, and keep the decision number and the issue. No code changes.

**Done.** A search for the maintainer's initial in comments finds none, and the diff touches comments and test names only.

### Stage 5: the Mac client

The Mac client chats, approves and answers one question, in a plain window. Its connection, replay and sending are built and tested; its look is not. The frames of Flows 00 to 36 and 40 to 45 are its specification (K85, [DESIGN.md §7](DESIGN.md#7-macos-client)); `M` below is a flow of that file and `K/` is `karga-client-macos/KargaKit/Sources/KargaKit/`. Every item: Lane: Mac. Every item with a screen is done when it stands beside its frame, Light and Dark, with a `swift test` case for its logic and a UI test for its controls. What a test cannot show, the live round trip on a paired Mac does.

First: it can be relied on:

#### BL-72 The window opens whatever the Keychain does
Size S · Priority 1 · New · *Read*

**Fault.** `AppModel.start` reads the device key on the main thread. An app signed ad hoc is a new identity after each build, so macOS asks before the read, and the app has no window until the question is answered.

**Change.** The key is read, written and deleted off the main thread; the window says what it waits for. A read that is refused says so and can be tried again: it is not a device that was never paired, and must not lead to a new pairing.

**Done.** Tests: a store that blocks leaves the main thread free; a refused read is its own state with Try again.

#### BL-73 The release build can pair
Size S · Priority 1 · New · *Read*

**Fault.** `Karga-Info.plist`, with the App Transport Security exception, belongs to the Debug configuration alone. The server speaks plain HTTP inside the tailnet, so the release build is refused by the system before a packet leaves.

**Done.** The release build carries the exception, and CI's release step fails without it.

#### BL-74 One close frame for one close
Size S · Priority 1 · New · *Proven* by CI: `disconnectClosesTheSocketAndReportsNothing` fails now and then with two

**Done.** A close asked for twice, or answered by the peer meanwhile, sends one frame, by a test that does not depend on timing.

#### BL-75 The transcript stands at its end
Size S · Priority 1 · New · Seen on a device

**Fault.** A long chat opened cold can stand at its top, and the end leaves the view as the draft grows.

**Done.** One rule: at the end the window follows, scrolled up it stays; with UI tests for a cold open and a growing draft.

#### BL-76 A new chat
Size M · Priority 1 · New · *Read* · M06, M45.04

**Fault.** There is no way to start a chat, and a server without a Karga chat ends at "no Karga chat on this identity yet".

**Change.** New chat (⌘N, the toolbar) by `session.create` with source `karga` (K29). A server with no chat opens on an empty one. The chat is created with its first message, so that opening the app leaves no empty chats behind.

#### BL-50 A failed turn says so on the Mac
Size M · Priority 2 · Closes #17 · *Reported* by reading; #17 holds the full account and the points to test

**Change.** As #17 says: `Transcript.applyComplete` reads `status` and `error`; a failed turn is its own state with Hermes' account and Retry; `thinking.delta` and the fallback `status.update` are the live wait line; a stored `failed_turn` row ends its turn. Contract: DESIGN.md §6. Look: the file's Notice component in its danger tone, with Android's B1 to B3 for the words.

**Done.** #17's own "Done means".

Second: the approved window:

#### BL-77 Colours, type and the window
Size M · Priority 1 · M40, M17.02

**Change.** The file's 33 semantic colours and 14 text styles in code under their Figma names, and no other colour in a view. The sidebar (search, Pinned, days, the server and its state), the toolbar (title, server, new chat), the widths of M40.01 to M40.05.

#### BL-78 Messages as drawn
Size L · Priority 1 · Needs BL-77 · M06, M28, M31, M34

**Change.** Bubbles and plain replies in a column of 680; markdown, code blocks with Copy, tables (K73), links; text selectable; the actions under a reply (Copy, Retry, Branch, More); Jump to latest. Android's parser (`domain/`) is the reference for what a reply means.

#### BL-79 The composer as drawn
Size M · Priority 1 · Needs BL-77 · M06, M14, M33

**Change.** The composer's states; Return sends, Shift-Return breaks the line, and neither while an input method composes; a message sent while a reply runs waits and is shown waiting (Flow 44's rules); Stop with a message waiting; the expanded editor. Each send carries a `submission_id` (DESIGN.md §6, Sends).

#### BL-80 What the agent is doing
Size M · Priority 2 · Needs BL-78 · M10

**Change.** Tool rows, their detail with input and output (BL-22's rules), the reasoning row, "Thinking", sub-agents and todos.

#### BL-81 Every prompt can be answered
Size M · Priority 1 · Needs BL-77 · M11, M12, M13, M42.02, M42.06 · *Read*

**Fault.** Of several questions the first alone is answered; a secret, a password or a vault code shows a line and no field, and the agent waits until it times out.

**Change.** The approval card with this session and Always allow behind its confirmation; every question of a set; secret, sudo and vault, their values never kept, logged or shown again; a card settled elsewhere says "Answered on another device", since Hermes does not say which.

#### BL-82 Find and manage chats
Size M · Priority 2 · Needs BL-77 · M17, M45.05

**Change.** The list follows the server's changes; search by title; rename, pin, branch, export, delete. A list that could not be read keeps what it had and says so (BL-25's rules; today an empty answer and a failed one look alike).

#### BL-83 Pairing, the connection and unpairing
Size M · Priority 2 · Needs BL-77 · M01 to M04, M26, M27, M42.03 to M42.07

**Change.** Welcome, the link, its confirmation and its failures as drawn; a click on a `karga-pair://` link opens the app; the connection's states in words; the server, this device's fingerprint, unpair. A chat deleted elsewhere says so. A link lasts five minutes, not the ten of M03.02. Checked with it: which refusals end a chat (BL-07), `omit_messages` (BL-09), the waiting question after a restart (BL-03).

Third: a proper Mac app:

#### BL-84 Menus and shortcuts
Size M · Priority 2 · Needs BL-79, BL-82 · M41

**Change.** The menu bar with every command, each also reachable by keyboard. Esc never stops a reply. ⌥⌘D (the Dock's) and ⇧⌘V (Paste and Match Style) are taken by macOS: tried on a Mac first, and another proposed where they collide.

#### BL-85 Settings
Size M · Priority 2 · Needs BL-83 · M24, M43

#### BL-86 Notifications and the menu bar
Size L · Priority 2 · Needs BL-81, BL-85 · M16, M30

**Change.** Native notifications for approvals, questions and finished replies while the app runs, also without a window; a menu bar item; none for the chat in front. They never carry conversation content. M30's "studio isn't sending events" frames are left out: the Mac hears over its own connection.

#### BL-87 Model, reasoning and context
Size M · Priority 2 · Needs BL-77 · M18, M21, M35

#### BL-88 Files and pictures
Size L · Priority 2 · Needs BL-79 · M19, M36, M44

**Change.** Attach by the panel, by drop and by paste; the agent's pictures and files through karga-core's media route, the viewer.

Fourth: bots, and the rest of Android:

#### BL-51 Bots are drawn for the Mac
Size M · Priority 2 · Closes #16, then #9 · Needs V

**Change.** The file has no bots: frames for the sidebar with bots and chats, a bot's menu, the switch by keyboard, notices per bot, a bot that is not running, as #16 says. No build before the frames are approved (K02). Until BL-89 the Mac speaks to the default bot alone.

#### BL-89 Bots on the Mac
Size L · Priority 2 · Needs BL-51, BL-86

#### BL-90 Dictation
Size L · Priority 2 · Needs BL-79 · M05, M07 to M09, M25, M32

#### BL-91 Commands, automations, skills, memory and background work
Size L · Priority 3 · Needs BL-85 · M15, M20, M22, M23, each flow its own commit

**Open.** M29's charts have no source in Hermes but HTML the agent wrote; showing that needs a decision and a security review, so it is not part of this.

#### BL-92 The Mac client is released
Size L · Priority 3 · Needs BL-72 to BL-86 · Needs V's go for each step

**Change.** The icon, a stable signature, the hardened runtime, notarization, how updates arrive, README and changelog.

### Decisions these items need from V

V1, V5 and V6 were answered on 2026-12-22: K82, K84 and K83.

| # | Question | Recommended | Items |
| --- | --- | --- | --- |
| V2 | The lines for a list that could not be read. | As built: "These chats may be out of date." over the chats read before, "Couldn’t read your chats." where there are none, both with Retry | none |
| V3 | Does the 1.4 s splash (K47) stay when the chat is ready sooner? | Keep the identity, end it when the chat is ready | BL-38 |
| V4 | May a wake that finds nothing new still post "New activity — open Karga"? | No; only when the check itself failed | BL-68 |
| V7 | The Mac's code cites a decision K81 (approvals go through `approval.respond`) that this file does not have. | Write it down as K81 | none |
| V8 | May the app offer "Copy diagnostics": the last connection, push and media lines, no content, on a tap? | Yes; it replaces asking users for `adb logcat` | a new item |
| V10 | The speed budgets, on the phone and build of BL-30. | Composer 1.5 s, transcript 2 s, opening a chat 0.7 s, a return 1 s and at most 50 KB, each whatever the length of the chat; slow frames under 10 % while a reply streams and under 5 % in the drawer | BL-30, then stage 3 |

### Not covered by this read

No device was attached, so nothing here was measured on a phone. karga-whisper, the setup wizard and the pairing screens were not read in depth and got no items; their tests pass. A security review of the pairing and the media routes is still to be done before a wider release.
