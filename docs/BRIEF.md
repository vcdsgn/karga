# Karga — product brief

The single source of truth for product decisions. Updated 2026-12-22. V (the maintainer) approves product and design decisions; when V changes one, edit this file. Do not create competing decision documents.

## 1. Product

**Karga is a lightweight, native, speech-first client for a user's own Hermes agent.** A minimalist, chat-focused experience with access to Hermes's capabilities. The audience already runs an agent and may run local model servers. Karga connects their devices to that environment; it is not a hosted messaging service, model provider or agent runtime.

Karga is intended to be open source and independently installable. Users keep conversations, audio and processing on their own infrastructure, and may explicitly choose external endpoints. That choice is never hidden behind a blanket "everything stays local" claim.

## 2. Current state (2026-12-22)

- **Released:** 0.1.14 (versionCode 16), a beta. The source is public (K69); the Android app is not on Google Play yet. What each release changed is in [CHANGELOG.md](../CHANGELOG.md). Fixed since, not released: karga-dev #29 and #30.
- **karga-core and the `karga` TUI (Rust):** setup, pairing, devices, the bridge to Hermes (its 1.0 wire and the one before), several bots (K80), notification modes, dictation. In daily use on V's machine.
- **Android client:** Flows 00 to 44 are drawn; most are built. Built as screens but not connected to the running app: tool detail (F10.03), most message actions (F10.04), background work (Flow 15), sharing into Karga. The backlog lists them (§6).
- **Speech:** through karga-core (K50), local or the user's own API (K51).
- **Mac client:** chats, approves and answers one question; no bots and no notifications yet. Desktop and iOS clients are not started.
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
| K62 | A work-in-progress build sits beside the real one (V, 2026-11-27): `-Pkarga.sideBySide=true` gives the debug builds the application id `com.karga.android.dev` and the name "Karga Dev". Off by default, so the gate and a normal build are unchanged; release builds are never renamed. It pairs as a second device and never touches the installed app. |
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
| K83 | The drawer's Tasks row is hidden until background work (Flow 15) is built (V, 2026-12-22). The drawer frames keep it; a build without it is no deviation until then. Not done yet: BL-24. |
| K84 | A paired phone can neither restart Hermes' gateway nor update Hermes (V, 2026-12-22): karga-core no longer serves `POST /api/gateway/restart`, `POST /api/hermes/update`, the update check and the status of the two actions. No screen used them. Reading Hermes' memory status (`GET /api/memory`) stays. Not done yet: BL-48. |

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
- **Chat contract:** `session.create` idempotency replay. The duplicate-send risk has an answer since Hermes 1.0: `prompt.submit` takes a `submission_id` (BL-11, not built).
- **Android:** chat full-text search capability; memory review via `/memory`; multiple servers in v1.
- **Bots (karga-dev #9):** V decided D1 (every profile on the machine is listed), D3 (the bot's name on an unlocked phone, never content; the lock screen stays generic) and D6 (the bots of the server the app is on) on 2026-12-10, and chose the rail at the drawer's edge for Android, on every server, with one bot or several. V confirmed D2 ("Bot"), D4 (the mute switch in the bot's menu and in Settings › Bots) and D5 (the active bot, read state, pins, hidden bots and mutes belong to the device) the same day. V approved the frames F37–F43 and the assumptions A1–A12 (DESIGN.md §3) on 2026-12-10: they are the Android specification of the bots flows, not built yet. The macOS flows are not drawn yet.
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
| Server wire | `C/wire.rs` | BL-01, BL-02, BL-04, BL-03, then the server half of BL-11 |
| Server push | `C/observer.rs` | BL-05 |
| Chat core | `A/ui/karga/chat/GatewayChatPort.kt`, `A/ui/chat/TypedChat.kt` | BL-06, BL-07, BL-09, BL-08, BL-10, BL-16, BL-11, BL-12, BL-40, BL-31, BL-32 |
| Notices | `A/notify/`, `A/ClientRuntime.kt`, `A/MainActivity.kt` | BL-13, BL-14, BL-15, BL-35, BL-33 |
| Screens | `A/ui/chat/KargaChatScreen.kt`, `KargaChatStage.kt`, `KargaChatsHost.kt` | BL-20 to BL-27, then BL-36, BL-37, BL-46 |
| Mac | `karga-client-macos/` | BL-50, BL-51, BL-52 |
| Any | tools, CI, single files | BL-17, BL-30, BL-34, BL-38, BL-39, BL-41 to BL-45, BL-47, BL-48 |

**Release gates.** The app is ready for people other than V when stages 1 and 2 are done, BL-30's numbers are recorded and BL-42's scenarios pass on a device. Stage 3 and 4 items that are left then are known and listed, not discovered by users.

### Stage 1: nothing is lost, and every answer arrives

#### BL-01 An approval answered in another bot goes to that bot
Lane: server wire · Size S · Priority 1 · Found with #28 · *Proven*

**Why.** The phone names the bot on `approval.respond` (`A/net/Bots.kt`, `BotRouting.scope`). `Wire::approval_params` (`C/wire.rs`) rebuilds the parameters as four keys and drops `profile`, so Hermes takes the answer for the default bot. The approval is not pending there, the phone reads "already settled" and takes the card down, and the agent waits until its timeout.

**Change**
1. Keep `profile` when the phone sent one. Hermes strips it for this verb after routing (`H/gateway/session_controls.py`, `_PROFILE_IMPLICIT`), so the strict four-key check still passes.
2. Check every other `Verdict::Rewrite` in `on_phone_frame` for the same loss.

**Tests.** `wire::tests`: an `approval.respond` with `profile: "ops"` keeps it; one without stays as today. An e2e case with two bots in `karga-core/tests/e2e`.

**Done.** On a server with two bots, a command approved from the phone in the second bot runs at once.

#### BL-02 Karga speaks Hermes' current prompt wire, so a question in any bot can be answered
Lane: server wire · Size L · Priority 1 · Closes #28 · *Read* on both sides; the failure is *Reported* (13 of 13 questions unanswered)

**Why.** Hermes' dashboard relay takes a socket for an old client from the first frame it has to repair (`H/hermes_cli/web_server_session_relay.py`, `fix_up_old_shape`: a `prompt.submit` without `submission_id`). It then turns `clarify.request` events into requests named `relay-prompt-<id>` and answers them with a `clarify.respond` that names no profile (`web_server_session_relay_prompts.py`, `OldPromptWire._respond`). A question of another bot is therefore answered in the default bot. A client that speaks the current wire gets every frame unchanged, so no change in Hermes is needed: #28's "design decision" has an answer on Karga's side.

**Change**, all in `C/wire.rs`, canonical dialect only, so installed phones need no update:
1. Give `prompt.submit` a `submission_id` when the frame has none (`uuid_v4`). No frame that karga-core sends may need the relay's repair any more, so check `session.create`, `session.resume` and `session.activate` too (`_SHAPE_METHODS`; for example `idempotency_key` and `lazy` are repaired). From here on the relay no longer translates, so steps 2 to 5 land in the same commit.
2. Upstream event `approval.request` or `clarify.request` becomes the request the phone knows: `{"id": "karga-prompt-<prompt_id>", "method": "approval" | "clarify", "params": …}`, with the fields `OldPromptWire._request` gives it. Remember per prompt: session, generation, kind and bot.
3. Learn a session's bot: keep `profile` in `Asked`, and a bounded session → bot map filled from frames and answers that name both.
4. A response frame from the phone with a `karga-prompt-` id becomes `clarify.respond {session_id, execution_generation, prompt_id, answer, profile?}` or `approval.respond`. A null or missing answer is the empty string (a skip). Swallow Hermes' reply to it. On `stale_generation` retry once with the generation in the refusal's data; log any other refusal by method and reason, never content.
5. `approval.settled` and `clarify.settled` become `request.cancel {id, method, reason: "resolved"}` with the same id.
6. Leave Hermes' own `srq-` requests (a batch clarify, secrets, sudo) as they are: they are answered by id and already find their bot.
7. Add `clarify.respond` to the recorded calls (`CALLS`), so `karga doctor` notices a Hermes that changes it.

**Tests.** `wire::tests` for each direction, a skip, a settled prompt answered late, two bots with the same generation, and the legacy dialect untouched. An e2e round trip with a fake gateway that refuses an answer without its bot.

**Done.** Hermes' record shows `answered` for a card answered by tap, by typed text and by Skip, in the default bot and in another one. The numbers go on #28.

#### BL-03 A question that waits is on screen after a reload or a reconnect
Lane: server wire, then chat core · Size M · Priority 1 · Closes #22 · Needs BL-02, BL-04 · *Proven* (server half)

**Why.** #22 was left open because "a resume does not list a question that waits". It does: Hermes 1.0's answer to `session.resume` carries them in `prompts` (`H/tui_gateway/contracts/canonical_sessions.py`, `CanonicalSnapshot.prompts`: kind, `prompt_id`, question, choices, `multi_select`, `remaining_s`, `deadline_at`, `restored`). Karga reads it for context only (`questions_in`) and forwards an empty `open_requests`, which is the field the phone reads.

**Change**
1. In `on_hermes_frame`, for an answer to `session.resume`, append each entry of `prompts` to `open_requests` in the shape and with the id BL-02 uses, once each, and leave `srq-` entries alone.
2. App: `waitingCards` and `joinOpenChat` (`GatewayChatPort`) must put the card up when the resume says a turn runs, on a cold start, a reopened chat and a reconnect.
3. While a card waits the line does not read "Thinking" (`waitingOnPerson` already does this once the card is there).

**Tests.** The probe that failed: a resume with one `prompts` entry reaches the phone with one `open_requests` entry. `GatewayChatWatchTest`: the card is on the running turn after a cold open and after a reconnect, once, and leaves when settled elsewhere.

**Done.** On a device: raise a question, kill the app, open it, answer. Hermes' record says `answered`. The same after 35 s offline.

#### BL-04 A chat opened while the bot works says so
Lane: server wire · Size M · Priority 1 · Part of #22 and #23 · *Read*, matches the resume logged on #22 (`running: true`, no `inflight`)

**Why.** The phone learns what runs from `inflight` (prompt and text so far) and `queued`. Hermes 1.0 sends neither: it lists admissions in `pending`, each with `text` and `status` (`started`, `queued`). So `joinOpenChat` returns early (`resumed.running != true || inflight == null`), `beginTurn` cannot tell whose turn it is, and a chat opened mid-turn shows an idle composer over a working bot.

**Change**
1. In `C/wire.rs`, for an answer to `session.resume` on the canonical wire, when `running` is true and `inflight` is absent: `inflight = {user: <text of the started admission>, assistant: "", streaming: true}`. The first `queued` admission becomes `queued: {user: …}`. Skip an admission with `display_kind: "hidden"`, and mark one Hermes started by itself (`automation`) so that `isNoticeTurn` still recognises it.
2. App: treat `running: true` without `inflight` as a turn of unknown prompt, never as nothing running.
3. Text streamed before the phone joined: read it once with `session.events.since` from the turn's start if the ring still has it; otherwise the rows at the turn's end fill it in, as they do now.

**Tests.** `wire::tests` with `pending` started, queued, hidden and empty. `GatewayChatWatchTest`: a cold open mid-turn shows the prompt, the working line and Stop.

**Done.** On a device: start a long turn, kill the app, open it: prompt, working line and Stop are there, and the reply ends normally.

#### BL-05 A sleeping phone is woken for an approval and a question
Lane: server push · Size M · Priority 1 · New · *Read*

**Why.** The wake watcher rings at once only for server requests whose method is `approval`, `clarify`, `sudo` or `secret` (`C/observer.rs`, `APPROVAL_METHODS`). On Hermes 1.0 an approval and a question are events, `approval.request` and `clarify.request`, and the observer's socket never looks like an old client, so it gets them as they are. `handle_frame` files them under "stream delta (no push)". With the app parked, nobody is told that the bot waits, until the turn times out and ends.

**Change**
1. Handle the two event types as the server requests are handled: clear the debounce, `fire("approval")`, never answer. Handle `*.settled` as a cancel (log only).
2. Do not ring twice for one `prompt_id`, or for the prompts a resume lists again.
3. Check that the observer is attached to the chat when the question is raised: it holds the Bot Chat and up to 16 chats that grew. Write down what happens to a chat it does not hold, and close that gap if it is real.

**Tests.** `observer` unit tests for both events and the duplicate; e2e: a phone with no socket gets one push for a question in the default bot and one in another bot, and a phone with a live socket gets none.

**Done.** On a device in Instant mode, with the app closed: a command that needs approval brings a notice, and the tap opens the card.

#### BL-06 The chat's state changes on one thread
Lane: chat core, first · Size M · Priority 1 · New · *Proven* under stress

**Why.** `TypedChatController` says it is confined to the UI thread and changes its state by read, modify, write. It is given the runtime's scope, which is `Dispatchers.Default` (`KargaLiveChat`, `ClientRuntime.scope`), while typing, Send and Stop come from the main thread. In a stress test wired the same way, 20 of 20 runs lost reply text and 13 of 20 stayed "running" for good, because the turn's end was overwritten. Real typing collides far less often, but a lost end is exactly "Thinking" that never goes away.

**Change**
1. Give the controller and `KargaDictationHost` a scope on `Dispatchers.Main.immediate`, in `KargaLiveChat` and in `DemoChat`.
2. The port's suspending functions are then called from the main thread: move decoding and mapping (`decodeSessionResume`, `rowsOf`, `StoredChats.rows`, `modelChoiceRows`) onto `Dispatchers.Default` inside the port, so no large answer is parsed on the main thread.
3. Replace `mutableState.value = mutableState.value…` by `mutableState.update { }` where the new state depends on the old one.
4. Assert the thread in debug builds, so the rule cannot rot again.

**Tests.** A stress test like the probe: 4,000 pieces while the draft is edited, 20 rounds, nothing lost, no turn left running. The existing controller tests pass unchanged.

**Done.** The stress test is in the suite and passes 100 times in a row.

#### BL-07 A refusal never moves the user into a new chat
Lane: chat core · Size M · Priority 1 · The strongest cause found for #23 · *Proven*

**Why.** Hermes 1.0 answers every refusal of a session verb with code 4001 and says why in `data.reason` (`not_found`, `permission_denied` with "resume required", `runtime_draining`, `stale_generation`, …). `GatewayChatPort.send` reads any 4001 as "the session is gone": it clears the chat's record and sends the message into a **new chat**, where the bot knows nothing of the conversation. The first refusal seen on #29 (`permission_denied`, "resume required") is this case. Even a real `not_found` opens a new chat without asking for the stored one. `history()` forgets the chat on any refusal at all, also while Hermes restarts.

**Change**
1. One classifier for refusals, used by the port, `GatewayClient.isStaleSession` and `CronChannel`: *gone* (`not_found`), *attach first* (`permission_denied` on the subscription, `stale_generation`), *try later* (`runtime_draining`, `runtime_retired`, `storage_unavailable`, code 5001), *refused* (the rest).
2. `send`: on *gone* or *attach first*, resume the stored chat once and send again under the same submission id (BL-11). On *try later*, keep the message waiting and say so. On *refused*, end the turn as Failed with the reason.
3. A new chat is opened only when the stored chat itself is *gone*, and the screen says so in one line. New copy: V approves it.
4. `history()` clears the record only on *gone*.

**Tests.** `GatewayChatWatchTest`: "resume required" sends no `session.create`; `not_found` asks `session.resume` of the stored id first; `runtime_draining` at launch leaves the record. All three fail today.

**Done.** Restart the test identity's server (K67) in mid-chat, send: the message is in the same chat, and the bot knows the context.

#### BL-08 A chat opened before the connection is up still appears
Lane: chat core · Size S · Priority 1 · Part of #23 · *Proven*

**Why.** At launch `history()` waits 15 s for the connection, then answers "no turns", and `loadHistory` runs once. When the socket comes up later the replay is whole, so `reattach` leaves the transcript out ("the screen is up to date") and the chat stays blank under the greeting. Tailscale waking slowly is enough.

**Change**
1. `history()` and `openChat()` say what happened: loaded, empty, not connected, refused (the result type of BL-10).
2. On *not connected* the screen keeps its placeholders with the connection line, and the read runs when the socket is up. It never shows the greeting of an empty chat for one that has a record.
3. `reattach` and `settleOnReturn` read the transcript when the screen holds none of it.

**Tests.** The probe that failed: a launch with the socket up after 16 s shows the chat's turns. Another: placeholders, not the greeting, while it waits.

**Done.** On a device: start the app with Tailscale off, wait 30 s, turn it on. The chat appears without a tap.

#### BL-09 Coming back to a chat costs no transcript, and opening one costs it once
Lane: chat core · Size S · Priority 1 · Part of #23 · *Proven* (twice per open), *Read* (`defer_history`)

**Why.** The reconnect of #23 and the return of #29 ask with `defer_history: true` to leave the transcript out. Hermes 1.0 accepts that field and ignores it; only `omit_messages: true` leaves the rows out (`H/gateway/session_controls.py`, `resume`). So every return still downloads the chat: the 553 KB in 16 s that #23 measured. Opening a chat reads the whole transcript twice, once in `openChat` or `history` and again in `joinOpenChat`.

**Change**
1. Send `omitMessages = true` beside `deferHistory = true` everywhere the rows are not wanted (`reattach`, `settleOnReturn`, `askAboutChat` from `nameTheTurn`).
2. `joinOpenChat` asks without rows, and reads them only when a turn runs that the screen does not have.
3. Log the size of each resume's answer beside `VxTurn`, a number only.

**Tests.** The probe that failed: opening a chat asks for one whole transcript. The tests of #23 and #29 check `omit_messages` too.

**Done.** On a device, `/health` `connections` shows under 20 KB for a return that missed nothing, on a chat of 500 rows. The number goes on #23.

#### BL-10 Opening a chat is one operation with one result
Lane: chat core · Size M · Priority 1 · New · *Proven* (four cases)

**Why.** `TypedChatController.openChat` has no guard and reads "no turns" as failure. (1) New chat while one is loading: the loaded chat replaces the new one. (2) Two chats opened quickly: the slower answer wins. (3) Text typed while a chat loads is thrown away. (4) A chat with no messages: the screen goes back to the previous chat while the port is already on the empty one, so the next message goes to a chat the user does not see.

**Change**
1. `TypedChatPort.openChat` and `history` return `ChatOpen`: `Opened(turns)` (possibly empty), `Failed(reason)`, `NotConnected`.
2. Guard with the generation `switchBot` already uses. One function serves opening, restoring and switching bots.
3. Keep the live draft and staged files, never the snapshot from before the load.
4. The port makes a chat current only when its open is still the wanted one, so port and screen always name the same chat.
5. A failure keeps the chat before and says "Couldn't open this chat" with Retry. New copy: V approves it.

**Tests.** The four probes, each as a controller test, and one through the real port for (4).

**Done.** All pass, and no caller compares turns with an empty list to learn of a failure.

#### BL-11 A message is sent once, whatever the connection does
Lane: server wire and chat core · Size L · Priority 1 · Answers an open question of §5 · *Read*

**Why.** A send whose answer is lost ends as "Reply interrupted" and leaves the user to guess whether the bot has it. Offline, a new chat cannot send at all, and a parked send dies with its client (`Outbox` is in memory; `GatewayClient.stop` fails it). Hermes 1.0 takes a `submission_id` on `prompt.submit` and answers a repeat with the same admission, so a retry is safe.

**Change**
1. App: each message gets a submission id when Send is tapped and keeps it through every retry. karga-core passes it on, and removes it on the legacy dialect, whose contract refuses the key.
2. An outbox on disk per chat: id, text, attachment references, state (waiting, sent, confirmed, failed). The waiting messages of Flow 44 move into it, in place of the preferences.
3. On a reconnect, send the unconfirmed ones again in order under their own ids. Confirmed is an admission, a `user_row_id` or the row in the transcript.
4. Offline, the message is a waiting bubble (F44's look) with a line that says it goes when the connection is back. New copy: V approves it.
5. `/health` says that this karga-core knows submission ids; the app falls back to today's behaviour with an older one.

**Tests.** The answer lost after the admission: one row on the server. The process killed with one message waiting: it goes after the restart, once. Two messages keep their order.

**Done.** On a device: flight mode, send two messages, kill the app, connect: both arrive once, in order.

#### BL-12 A picture belongs to its message
Lane: chat core · Size M · Priority 1 · Closes #21 (points 3 and 4) · Needs BL-11 · *Read*; the failures are *Reported*

**Why.** The phone stages a picture on the server's session and hopes that the next prompt takes it. After a change of socket the session behind the same id has lost it, or gets it three times, and a picture on an idle chat cannot be taken off. `prompt.submit` on Hermes 1.0 takes `attachments: [{path, mime}]` (at most 10), and naming them clears whatever was staged (`H/gateway/session_ingress_media.py`, `admit_attachments`).

**Change**
1. Tell Hermes once per connection that this client names its attachments: `runtime.describe` does it (`H/gateway/session_controls.py`, `describe`), and `image.attach_bytes` then stores a picture without queuing it for the next prompt. The app sends it, not karga-core, since installed apps rely on the queuing.
2. Keep `path` and `mime` from the answer to `image.attach_bytes`, and send exactly this message's pictures as `attachments`. Leave the key out for a message without any: Hermes refuses an empty list.
3. A path Hermes no longer has is refused with `invalid_params`: upload those bytes again once, then send under the same submission id.
4. Remove `restage` and its session comparison. The cross on a chip then only forgets the picture on the phone, and the line "The server still holds that picture" goes.
5. Keep the bytes in the outbox's folder until the message is confirmed, so that a waiting message with a picture survives a restart. This replaces the "Attach it again" tile (W8): V confirms.
6. Pictures are per bot: the staging folder is the bot's own, so the upload and the prompt name the same bot.

**Tests.** A picture, 35 s offline, then the message: one picture on the row. A picture removed on an idle chat: none. Two messages, one picture each: each has its own.

**Done.** The three rounds of #21's last comment repeated on a device, with the server's rows as evidence.

#### BL-13 Notices on a server with one bot follow the rules of F42
Lane: notices · Size M · Priority 1 · New · *Read* · Ship it before this section is pushed (SECURITY.md)

**Why.** Two paths post notices. The one for several bots follows D3, A9 and "nothing is approved from the shade". The older one, used with one bot and until the roster is known, titles a notice "APPROVAL", shows the command, and has APPROVE and DENY buttons that act without unlocking the phone (`NotificationPolicy.onServerRequest`, `SrqActionReceiver`). The receiver also clears the notice when the answer could not be sent. The approved copy exists in `KargaNotifications` and is used nowhere.

**Change**
1. One path: `NotificationPolicy` builds every notice, with or without a bot's name. Approval: "Approval needed", "Review". Question: "Hermes has a question", "Answer". Secret and password requests read as questions do. No command, question or value in any of them.
2. Remove the APPROVE and DENY actions, `SrqActionReceiver` and its entry in the manifest.
3. Every notice has the public version of A9, and its channel is private on the lock screen. Android freezes a channel once made, so use new ids and delete the old ones; a user's own channel settings are lost once, which the changelog says.
4. An icon of our own instead of `android.R.drawable.stat_notify_chat`.

**Tests.** `NotificationPolicyTest`: no request's notice contains its command or question; none has an answering action; every one has a public version.

**Done.** Screencaps of an approval and a question on the lock screen and in the shade, with one bot.

#### BL-14 A tapped notice opens what it announced
Lane: notices · Size S · Priority 1 · #22 requirement 3 · *Read*

**Why.** With one bot, a tap on a reply found by a wake, or on a scheduled job's result, calls `CronChannelController.requestOpen`, which emits on `openRequests`. Nothing collects that flow since the old conversation screen went. A notice from the live socket carries no chat at all. The app opens on whatever chat was there last.

**Change**
1. One open request in the runtime, `(bot?, storedId?)`, replacing `botOpenRequests` and `openRequests`, consumed once by `KargaChatRoute` and kept across a cold start.
2. Every notice's intent carries the stored id when it is known, the Bot Chat's for a scheduled job, and a request code of its own.
3. A tap while a reply runs in another chat still opens the announced one (BL-24).

**Tests.** `MainActivity` with each kind of intent, cold and warm, opens the chat named; a consumed request does not open again after a rotation.

**Done.** On a device: a reply, a question and a job result, each tapped with the app closed and with it open.

#### BL-15 A muted bot is silent
Lane: notices · Size S · Priority 2 · D4 · *Read*

**Why.** In `ClientRuntime.runWakeDigest` the news of a muted bot is skipped without `hold.onNotified()`. The wake then counts as unanswered, and 20 s later the generic "New activity — open Karga" is posted: the mute replaces one notice by a vaguer one.

**Change**
1. News skipped by choice (a muted bot) serves the wake, as growth from other platforms already does.
2. Keep the generic notice for a wake that failed (no connection, list refused), not for one that looked and found nothing for this user. That second half is V's open question (§6, decision V4).

**Tests.** A wake with growth in a muted bot only: no notice, the mark set. In a muted and an unmuted bot: one notice, the unmuted one's.

**Done.** On a device with one bot muted, a finished turn there leaves the shade empty.

#### BL-16 The next question of a set appears after a reconnect
Lane: chat core · Size S · Priority 2 · New · *Proven*

**Why.** `lockAnswer` sends the next question of a set to `turnChannel`, the phone's own send. On a turn the phone joined (a reconnect, another device's turn) the watcher owns the screen, so the first answer is taken and the second question never shows. The bot waits for its timeout.

**Change**
1. Send it to `target()`, as every other card. The same for the refusal and the expiry of a lock, which today say nothing.
2. After a reconnect in the middle of a set, continue at the first question without an answer (Hermes lists the locked ones as `answers`).

**Tests.** The probe that failed: two questions on a joined turn, both asked. A reconnect after the first answer shows the second.

**Done.** A set of three questions answered on a device, with flight mode on and off in between.

#### BL-17 The fixes of #29 and #30 are proven on a device and released
Lane: release · Size S · Priority 1 · Closes #29, #30 · *Reported*, fixed in `ef77acfe` and `a2ff4516`, both unpushed

**Why.** #29's fix was never seen on a phone. #30's was, and is not published.

**Change.** Run #29's own scenario on a device: background the app while the bot writes, wait for the notice, tap it. Repeat with a background job that ends right after the turn. Take the log lines the issue asks for. Then a release (K77), with V's go.

**Done.** Evidence on both issues, and both closed by the release that carries them.

### Stage 2: every control does what it says

#### BL-20 Sharing into Karga attaches the file
Lane: screens · Size M · Priority 1 · New · *Read*

**Why.** Karga offers itself for every shared file. `MainActivity.handleShareIntent` stages the bytes in `ShareIntake`, and nothing reads it: the file is lost without a word. Shared text or a link is ignored outright.

**Change**
1. `KargaChatStage` takes the offer once and stages each file through `addAttachment`, with the limits and refusal lines of F19. Shared text (`EXTRA_TEXT`, `EXTRA_SUBJECT`) joins the draft after what is typed. Nothing is sent.
2. Read the stream while its permission lasts, as now, off the main thread, and stop at the size limit instead of reading a whole large file.
3. A share before pairing, in the demo, or while a chat loads waits until a chat can take it, or says why it cannot.

**Tests.** One file, several, one too large, text only, and a cold start.

**Done.** A photo from the gallery and a link from the browser reach the composer on a device.

#### BL-21 The actions under a reply work
Lane: screens · Size M · Priority 1 · F10.04 · *Read*; Retry *Proven*

**Why.** `KargaChatStage` handles only Retry. In the message sheet Copy, Branch from here and Select text do nothing, the sheet stays open after a tap, and the Branch icon under a reply is dead too. The actions of any reply, old ones included, act on the newest prompt. Retry sends the text alone: a file or picture that went with the message is dropped silently.

**Change**
1. Pass the turn an action belongs to. Copy copies that reply. Select text opens it as selectable text. The sheet closes on every action.
2. Branch from here: `session.mutate` branch at that row (K37), then the new chat opens. If the server route can branch a whole chat only, hide the action on older replies and record the gap; never branch at the wrong place.
3. Retry sends that turn's prompt with its attachments (BL-12); one whose bytes are gone says so before it is sent.
4. Remove an action that cannot be offered, rather than leaving a dead row.

**Tests.** One per action, on the last turn and on an older one, and Retry with a file (fails today).

**Done.** Every row of the sheet used on a device.

#### BL-22 A tool row opens its detail
Lane: screens · Size S · Priority 2 · F10.03 · *Read*

**Why.** `KargaChatScreen` takes `toolDetail`, `onToolOpen`, `onToolDetailClose` and `onCopyToolText`. `KargaChatStage` passes none of them, so a finished tool row looks tappable and opens nothing.

**Change.** Hold the open detail in the stage and wire the four. Show the tools of a stored chat with their output where the transcript has it. Put a bound on the size of the text shown.

**Tests.** A tap opens the sheet, Copy copies the block shown, and Back closes the sheet alone.

**Done.** On a device, a terminal command's output is read and copied.

#### BL-23 The dictation sheets' buttons work
Lane: screens · Size S · Priority 2 · F08.02, F08.05, F09.03 · *Read*

**Why.** Unwired in `KargaChatStage`: "Open settings" on the microphone-off sheet, "Keep" in the review, "Use refined" in the review of an original draft, and the server's name in all of them.

**Change.** Open settings goes to the app's page in Android's settings, and the microphone is checked again on return. Keep closes the review. Use refined calls `chat.useRefined()`. Pass the server's name.

**Tests.** One per button, through the stage and not the screen alone.

**Done.** Microphone refused, then allowed from the sheet, on a device: dictation works without a restart.

#### BL-24 The drawer does what a tap asks
Lane: screens · Size M · Priority 1 · F17 · *Read*

**Why.** While a reply runs, a tap on another chat closes the drawer and nothing else happens (`openChat` returns false, no word). The Tasks row shows "0" and does nothing. The chat a launch restored is not marked as the open one, and deleting it leaves it on screen, because `openId` is empty for it and is lost on a recreate.

**Change**
1. Opening another chat while a reply runs is allowed: the reply goes on in its chat, as a switch of bots already does (F38), and its row carries the Working mark.
2. Hide the Tasks row until Flow 15 is built (K83).
3. The chat on screen is the port's `openStoredChat`, one source for the highlight, for deletion and for the mark.
4. Deleting the open chat also ends its follower in the port (`openChat`, `openRuntime`), not only the record.

**Tests.** Open B while A replies, then return to A: the reply is there, whole. Delete the restored chat: a new chat, and nothing of the old one arrives.

**Done.** The same on a device.

#### BL-25 A list that could not be read says so
Lane: screens · Size M · Priority 2 · New · *Read*

**Why.** `chats()` answers a failure with an empty list, so the drawer reads "no chats": the "cleared history" of #26 on any bad connection. It also replaces the list that was loaded. A failed delete says nothing. In the drawer the export and pin lines never go away, and an old export line hides every later one.

**Change**
1. `chats()` returns the rows, or the failure. On a failure the last list stays, with one line and Retry; the first load shows the line in place of the placeholders. Copy: V approves it.
2. Keep each bot's list between openings, so a switch shows it at once and refreshes it behind.
3. One transient line for the drawer, the newest, gone after 4 s like every toast. A failed delete says so.

**Tests.** A failure after a good list, a failure first, a failed delete, and two lines in a row.

**Done.** Flight mode on a device: the drawer keeps its chats and says they may be out of date.

#### BL-26 Search finds every chat
Lane: screens · Size M · Priority 3 · F17.03 · *Read*

**Why.** Search filters the titles already loaded, at most 1,000 rows. Hermes 1.0 searches titles and ids on the server (`session.list {scope: "stored", query}`), and `picker` rows carry `preview` and `last_reply`.

**Change.** Filter the loaded rows at once, ask the server after a short pause in typing, and merge by id. Drop the answer to an older query. An older gateway keeps today's behaviour. Search inside messages stays an open question (§5).

**Tests.** Merge, a late answer, a refusal, and a blank query.

**Done.** A chat outside the first pages is found on a device.

#### BL-27 A control that is not wired fails the build
Lane: screens, after BL-20 to BL-25 · Size S · Priority 2 · New

**Why.** BL-14 and BL-20 to BL-24 are one fault made seven times: a screen built and tested alone, with a do-nothing default for each callback, and never connected. 4,220 tests did not see it, because they test the screen and not the route.

**Change**
1. Take the do-nothing defaults off the callbacks of `KargaChatScreen`, `KargaChatRoute` and the hosts; previews and tests pass their own.
2. A test that composes the real route over a fake port, walks every node with a click action, and fails on one that changes neither the state, nor the port's calls, nor the screen.
3. A test that every shared flow meant for the screen has a collector.

**Done.** Unwiring one callback on purpose fails the suite.

### Stage 3: fast on a long chat and a slow link

#### BL-30 Speed is measured before it is changed
Lane: any, first of this stage · Size M · Priority 1

**Why.** `VxConnect` was built to log when the chat is painted, but nothing calls `ClientRuntime.markPaint` any more, so every connect logs `unpainted=true`. There is no benchmark, and no number to hold a change against.

**Change**
1. Call `markPaint` where the transcript is drawn: at launch, on opening a chat, on switching bots.
2. A script beside `scripts/qa-karga-live.py` that runs on one device against `scripts/fake_hermes.py` with synthetic chats of 50, 500 and 5,000 rows, and prints: cold start to a usable composer, to the transcript, opening a chat, a return after 5 minutes, bytes per return, and slow frames while a long reply streams and while the drawer scrolls (`dumpsys gfxinfo`).
3. Put the first numbers, the device and the build into this item. V sets the budgets from them, and later items quote before and after.

**Done.** One command prints the table twice with numbers that agree.

#### BL-31 A long chat opens at its end
Lane: chat core · Size L · Priority 2 · Needs BL-09, BL-10, BL-30 · *Read*

**Why.** Opening a chat downloads and parses all of it. Hermes 1.0 pages a stored chat without attaching: `session.transcript {order: "latest", limit, cursor}`, announced as `session-transcript-v1`.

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

#### BL-41 A change in Hermes' contract is a failed check, not a broken phone
Lane: any · Size M · Priority 1 · New · *Read*

**Why.** The Android models are cut from an older contract (hash `44cede7d…`; the installed Hermes has `cf3d5bd0…`), and the generator reads `methods` only. The wire Karga really speaks is under `x-canonical-methods` in the same file. That is why `prompts`, `submission_id`, `attachments` and the ignored `defer_history` were missed. A required field that Hermes may leave out ends a connect: an answer to `session.events.since` without `open_requests` cannot be read, and the phone reconnects for ever.

**Change**
1. Teach `karga-client-android/tools/gen_contract.py` the canonical methods, and generate models for the calls Karga makes.
2. Bring in the check on the branch `ci/hermes-contract-gate` (one commit, written against 0.1.8), extended to the canonical models, for the Hermes versions Karga supports.
3. Decode replies leniently: a missing list is empty, and an answer that cannot be read costs its own feature, never the connection.
4. Write the lowest supported Hermes version into README and `karga doctor`.

**Tests.** The check fails when a used field is renamed in a copy of the contract. A replay answer without `open_requests` leaves the phone online.

**Done.** The check runs in CI without a Hermes checkout.

#### BL-42 The scenarios that broke are run before each release
Lane: any · Size L · Priority 1 · New

**Why.** Every issue from #21 to #30 was found in use on a phone. There is no test on a device or an emulator (no `androidTest`), and `scripts/fake_hermes.py` does not speak the canonical wire.

**Change**
1. Teach the fake Hermes the canonical wire: refusals with their reasons, `prompts`, `pending`, two bots, a restart, a dropped socket.
2. A suite on an emulator against a real karga-core (`KARGA_HOME`, K67) and the fake Hermes. At least: background during a reply (#29); a question, then a killed app (#22); a picture, then 35 s offline (#21); a server restart, then Send (#23); a new chat in the drawer (#30); an approval and a question in the second bot (#28); a share; a tapped notice.
3. Run it nightly and before a release. When it has been stable for a while, on pull requests.

**Done.** Each scenario fails on the commit before its fix.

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
Lane: release · Size S · Priority 1 · New

**Why.** Users get the minified release build. Tests and device checks run on the debug build, so a rule R8 breaks is found by users.

**Change.** Build the unsigned release in CI for both flavours. Run BL-42's suite on it, signed with a throwaway key. Upload the mapping file with each release. Write the release steps in CONTRIBUTING.md as a checklist that ends with this section's gates.

**Done.** One release made by the list.

#### BL-48 A paired phone cannot restart or update Hermes
Lane: any server, then notices · Size S · Priority 1 · K84 · *Read*

**Why.** karga-core passes the restart of Hermes' gateway and Hermes' update on for any paired phone, though no screen asks for them and `/restart` and `/update` are never sent (K55). The gateway carries Telegram (hard rule 2).

**Change**
1. In `C/api.rs`, `allowed` keeps `GET /api/memory` only; the four other routes leave the router in `C/proxy.rs`, with the query keys and the menu-cache reset that existed for them.
2. App: remove `start` and `status` from `HermesActionsHttp`, and `HermesActionsApi`, `HermesAction` and `ClientRuntime.hermesActions` with them. `readMemory` stays.
3. Typing `/restart` or `/update` in the composer still gets the sentence it gets today.

**Tests.** `api_passthrough`: a signed request to each removed route gets 404 and nothing reaches the dashboard; the memory status still answers. `SlashCommandsTest` for the two commands.

**Done.** The gates pass, and a signed `POST` to both routes on the test identity (K67) is refused. Never try them on the daily server.

### Stage 5: the Mac client

The Mac client chats, approves and answers one question. It has no new-chat button, no markdown, no secrets, no question sets, no notifications and no way to unpair.

#### BL-50 A failed turn says so on the Mac
Lane: Mac · Size M · Priority 2 · Closes #17 · *Reported* by reading; #17 holds the full account and the points to test

**Change.** As #17 says: `Transcript.applyComplete` reads `status` and `error`; a failed turn is its own state with Hermes' account and Retry; `thinking.delta` and the fallback `status.update` are the live wait line; a stored `failed_turn` row ends its turn. Contract: DESIGN.md §6. Look: Android's B1 to B3 until frames exist.

**Done.** #17's own "Done means".

#### BL-51 The Mac's flows are drawn
Lane: Mac · Size L · Priority 2 · Closes #16, then #9 · Needs V

**Change.** As #16 says: frames for the sidebar with bots and chats, a bot's menu, the switch by keyboard, notices per bot, a bot that is not running. Then a macOS section in DESIGN.md. No build before the frames are approved (K02).

**Done.** #16's own "Done means".

#### BL-52 The Mac client can be used all day
Lane: Mac · Size L · Priority 3 · Needs BL-50, and BL-51 for the parts that need frames

**Change**, each its own commit: new chat and refresh of the list; replies as markdown with selectable text and code; question sets and secrets; Always allow with its confirmation; unpair and the device's fingerprint; stopping with a waiting message. The faults of stage 1 are checked here too: which refusals end a chat (BL-07), `omit_messages` (BL-09), the waiting question after a restart (BL-03).

**Done.** Each with a `swift test` case and a UI test. The live round trip on a paired Mac.

### Decisions these items need from V

V1, V5 and V6 were answered on 2026-12-22: K82, K84 and K83.

| # | Question | Recommended | Items |
| --- | --- | --- | --- |
| V2 | Lines for: a chat that is gone, one that could not be opened, a list that could not be read, a message waiting for the connection. | Drafts come with each item | BL-07, BL-10, BL-11, BL-25 |
| V3 | Does the 1.4 s splash (K47) stay when the chat is ready sooner? | Keep the identity, end it when the chat is ready | BL-38 |
| V4 | May a wake that finds nothing new still post "New activity — open Karga"? | No; only when the check itself failed | BL-15 |
| V7 | The Mac's code cites a decision K81 (approvals go through `approval.respond`) that this file does not have. | Write it down as K81 | none |
| V8 | May the app offer "Copy diagnostics": the last connection, push and media lines, no content, on a tap? | Yes; it replaces asking users for `adb logcat` | a new item |

### Not covered by this read

No device was attached, so nothing here was measured on a phone. karga-whisper, the setup wizard and the pairing screens were not read in depth and got no items; their tests pass. A security review of the pairing and the media routes is still to be done before a wider release.
