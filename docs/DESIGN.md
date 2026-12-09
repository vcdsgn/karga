# Karga — design

Visual system, flows, architecture and wire contracts. Product decisions live in [BRIEF.md](BRIEF.md); decision IDs (K01…) refer to it.

## 1. Figma

| File | What | Status |
| --- | --- | --- |
| Karga — Android client | `00 · Cover`, `01 · Foundations`, `02 · Components`, `03 · Flows` (F00–F43), Brand page | F00–F36 approved (K22), implemented; F37–F43 (bots, karga-dev #9) drafted, awaiting V's approval |
| Karga — terminal | `02 · Server onboarding` (18 flow rows), `03 · TUI components` (`80:134`) | Approved (K17), implemented |

The Figma files are private and are not linked from the public repository; this section records what was approved and built from them. Only frames V has explicitly approved are specifications. Content in mocks (server names, models, IPs, QR payloads) is placeholder.

## 2. Rules for every Figma screen

1. **Never make a screen a component.** Screens are plain frames composed of library instances.
2. **Build bottom-up:** foundations → atoms → molecules → organisms → screens.
3. **Reuse before creating.** If something is missing, add the smallest component that solves it to the library.
4. **Fix the component, not the screen.** No detached instances and no per-screen restyling.
5. **Only layout containers are hand-made:** fill-less auto-layout frames, no text.
6. **Variants** only for states that change appearance; text properties for every user-facing string; booleans for optional parts. Every property is wired to a layer.
7. **Colour from variables only**, never raw hex (exception: QR black/white).
8. **Flow boards:** one flow per row, read left to right, screens named `Fxx.yy / screen-key`. Show each state once, in Dark; themes live in tokens, not in duplicated rows.
9. **Done means:** no detached instances, no hand-styled text, no overflow or clipped text, each row visually checked.
10. **Do not change V's terminal frame styling.**

## 3. Android client

**Direction (K21, K40):** ChatGPT-mobile restraint: one column, plain assistant text, grey user bubbles, one rounded composer. Glass blur only on floating chrome. Mono palette; lavender reserved for dictation, recording and focus. Roboto Flex for UI, Roboto Mono for code, Geist SemiBold −4% only in the wordmark. Theme: System / Light / Dark. No Material components.

**Composer:** speech-first. With dictation set up, the idle composer shows the mic as the primary action. Without it, the composer is send-first, has no mic and shows no nags. Dictation never auto-sends, and the original transcript stays one tap away until sending.

**Library:** foundations (primitive ramps, semantic `bg/*`, `text/*`, `icon/*`, `border/*` in Light/Dark, `space/*`, `radius/*`, 12 `Karga/*` text styles, `Glass/Bar`, `Elevation/*`), Brand, 72 icons, atoms, molecules and organisms. Screens are 412 × 915 frames.

**Reading width (K72):** on a window wider than 640 dp (a foldable unfolded, a tablet, a phone in landscape) the chat is one column of 640 dp, centred: the list, the tool rows and cards, the banners, the dictation bar, the attachment row and the composer. The top bar and the background span the window. On a phone the column is the window, as the frames draw it. On a wide window a card's answers keep the width of their labels, at the end of the card, the primary last (approval: Reject, then Run; secret sheet: Skip, then Save; the clarify card and the dialog already stand so). A phone keeps the frames' half-width pair.

**Tables in a reply (K73):** as wide as the columns plus 16 dp gaps, starting at the text's left edge; every column starts at its left edge, numbers included (the body face's figures are tabular). Header in the body size, Medium, `text/primary`, over a 1 dp `border/default` rule; rows separated by 1 dp `border/subtle` hairlines, 8 dp above and below each row, the rules running the table's own width. A cell wraps only when the table would otherwise overflow, its prose columns (over 220 dp) first; a table still too wide pins its first column and scrolls the rest.

**Pictures in a reply (Flow 36, F36.01–F36.10):** a picture the agent sends (anything the platform's decoder opens: png, jpeg, webp, gif's first frame, bmp, heic) shows as the picture itself, clipped to radius 14 and as wide as the content, 14 dp under the prose and 14 dp between pictures. Wide and square pictures fill the width; a tall one is 192 dp high at its own ratio, on the left. Until its bounds are known, and whenever it cannot show, the block keeps one footprint, 380 x 220 on `bg/sunken`, with a single centred caption: "Loading picture…"; "Couldn't download" with a ghost Retry 4 dp under it (a fetch that failed, a short file or a decode that failed: a tap fetches it again); or "Not available in this chat", with no button (this side cannot serve it, or the claim was refused). A path whose bytes are no picture keeps its file card. A tap opens the viewer: full screen on `bg/canvas`, following the theme; one picture per page, whole and centred at fit, turned by a swipe; the library's Page top bar with Back, and "n of N" when there is more than one picture. A double-tap zooms to 2x about the finger and back; a pinch runs from fit to 5x; a drag pans, never off the page. A tap on the picture hides the bar and the system bars together and lets the picture into the cutout; a tap brings them back. Back closes it from any state. Built as the frames show, and on four points the file does not settle, as written assumptions (karga-dev issue #8, A1–A4): the tap toggles immersive; a square picture fills the width; the reply's action row sits below the pictures; the pinch runs to 5x. Captures: `testdata/design/impl/F36`.

**Flows:**

| # | Flow | # | Flow |
| --- | --- | --- | --- |
| 00 | Launch / splash | 15 | Background work |
| 01 | Pair with a QR code | 16 | Notifications |
| 02 | Pair with a link (paste) | 17 | Find and manage chats |
| 03 | Pairing code expired | 18 | Model and reasoning |
| 04 | Phone can't reach the server | 19 | Attach a photo or file |
| 05 | Server without dictation | 20 | Slash commands and goals |
| 06 | First message, typed | 21 | Context and compression |
| 07 | Dictate a message | 22 | Automations (F22.01–F22.12, K41) |
| 08 | Compare with the original | 23 | Skills, tools, MCP and memory |
| 09 | When dictation has trouble | 24 | Settings |
| 10 | See what the agent is doing | 25 | Turn on dictation later |
| 11 | Approve a command | 26 | Connection lost and regained |
| 12 | Answer a question | 27 | Servers and devices |
| 13 | Provide a secret or password | 28 | Tables |
| 14 | Steer, queue or stop | 29 | Charts |
| 30 | Notification setup and status | 31 | Read a long reply (Jump to latest) |
| 32 | Recover a dictation take | 33 | Full-screen composer |
| 34 | Read code and links in a reply | 35 | Switch models |
| 36 | Pictures from the agent | 37 | Switch bots (drafted) |
| 38 | What a switch leaves behind (drafted) | 39 | Attention across bots (drafted) |
| 40 | Bot menu: pin and hide (drafted) | 41 | A bot that is not running (drafted) |
| 42 | Notifications per bot (drafted) | 43 | Demo with bots (drafted) |

**Bots (Flows 37–43, karga-dev #9; drafted, not yet a specification):** each Hermes profile the server serves is a bot (D1), and the roster is the bots of the server the app is on (D6). The drawer always has a rail at its left edge, even when the server has one bot: the Karga mark at the top (a mark, not a button), then the bots' pictures (`Drawer`, `Bots=One|Several`). V chose this layout on 2026-12-10 over a drawer header with a picker sheet and over a Bots section in the drawer. A tap switches bot; a long-press opens the bot menu (Pin to top, Notifications, Hide from the rail). Settings has a Bots row under Notifications that opens Settings › Bots: every bot, with hidden bots under Hidden, where Show on the rail brings one back. A picture is a circle with the bot's initial for now. The marks are Needs you (amber dot) over Unread (primary dot) over Working (an arc turning round the picture). The chat's menu button gets an amber dot while another bot needs you. The top bar and the drawer's footer name the bot ("studio · ops", "ops · Online"). A switch keeps drafts and running turns. A notification names its bot on an unlocked phone and never carries the conversation; the lock screen keeps the generic line (D3). With one bot, notifications name no bot and the rail shows the mark and that one bot.

**Motion:** organic and quiet. Things that respond to a person (a press, the voice) use springs; things that wait (thinking, transcribing) breathe on slow sine curves, never linear blinks or spinners alone. Motion never delays input, never loops faster than once a second, and every loop stops when its state ends. Android's "remove animations" setting turns it all off. Values live in `KargaMotion` (code) and are the source of truth:

| Moment | Motion |
| --- | --- |
| Press (buttons, icon buttons, rows) | scale to 0.96 on touch, spring back (damping 0.6, stiffness 800) |
| Listening (F07.03) | live 32-bar waveform from the recorder's meter, each bar easing to its level (about 80 ms); a lavender halo behind Finish swells with the voice level and breathes on a 2.8 s sine when quiet |
| Transcribing (F07.04) | the last recorded bars settle into a low travelling wave (1.6 s period); "Transcribing…" breathes between 55 % and 100 % opacity |
| Composer mode change | idle ↔ recording ↔ transcribing crossfade with a slight rise (220 ms, emphasized easing) |
| Working (F06.03, V 2026-11-26) | "Thinking" in `text/secondary` at the end of a running turn, with a soft `text/primary` band passing over the glyphs left to right every 1.8 s (the one gradient outside the brand, clipped to the text). It stays through every quiet stretch: before the first token, between tools, and 1.2 s after the text pauses; it steps aside while a tool row spins, while text or reasoning streams, and while an approval or question waits. Fades in and out over 220 ms |
| Dictation chip (Refined / Not refined) | pops in: fade with scale 0.9 → 1 on a spring |
| Reasoning row open/close, tool row done | size change on a spring; the tool's spinner crossfades to its check |
| Sheets and scrim | the sheet rises from its own height on a spring (damping 0.85, stiffness 400); the scrim fades in over 220 ms |
| Toasts | rise 12 dp and fade in, 220 ms |

Copy reuses Hermes Desktop strings where they exist ("Approval needed", "Run", "Reject", "Allow this session", "Always allow…", "Skip", "Confirm and continue").

**Automations (V 2026-12-07):** a job created in the app reports into the app: `cron.manage add` names Hermes' `deliver: bot-chat`, the server's own Bot Chat, which is the cron channel (without it Hermes defaults the job to `local`, saved and delivered nowhere). F22.09's server-settings line therefore reads "Uses Hermes defaults for repeat count and context. Results are delivered here." in place of the frame's "…repeat count, context and delivery.", and F22.02's "Delivers to: This app" is shown for a job whose every target is bare `bot-chat`; any other target is shown as Hermes stores it.

**Brand (K46, K47):** the crow. Launcher and Play Store icons are always the Light app icon. Everything else follows the theme; the mark uses `text/primary` and `bg/canvas`. Sources are the Figma exports in `karga-client-android/brand/`; `tools/gen_karga_brand.py` generates every asset. Never redraw by hand.

## 4. Server terminal (TUI)

- **Type:** JetBrains Mono 15/20, one size; hierarchy from weight, colour and spacing. Styles `TUI/Regular`, `TUI/Bold`.
- **Colour:** `text`, `secondary`, `terminal/accent` (lavender `#B4A7FF`), `terminal/success|danger|warning`, `background`, `border`.
- **Glyphs:** single-cell only: `● ✕ ⚠ ■ □ · └ ❯ █ → ─ │ ╭ ╮ ╰ ╯ ▀ ▄ ▐ ▌`. Never `✓ ✗ ○ ⎿ ◉` in aligned content; `✔ ⏺ ✳` render double width.
- **Screen:** 1000 × 720 frame, 36 padding, 16 gap. Order: `Header` → `Prompt title` (or `Welcome banner`) → `Content` → `Key hints`. Blocking errors, consent and summaries go in a `Panel` of the matching tone; choices follow the panel.
- **Copy:** terse, one idea per line, sentence case; say what happened and what to do next. No reassurance filler. Key hints are lowercase `key to action` joined by ` · `.
- **Modules:** Core (required), dictation (recommended), notifications (optional). Setup returns to the shell; pairing is `karga pair`.
- **Modules behave alike:** Enter on a module opens its choices (Dictation: `dictation › source`; Notifications: the mode picker) and finishing returns to Modules with the row's tag naming the choice; Space turns a module off at once, or on through its choices. Dictation set up here is not asked again in the walk-through. `karga setup dictation` (and Change dictation) starts at `dictation › source`; `karga setup notifications` starts at the notification mode.
- **Dictation screens (K51):** `dictation › source` (On this computer / Your own speech API) → `dictation › model` ("Which speech model?": one line saying this computer can run local speech, then one choice per model that fits with its role, speed and accuracy dots and either "installed" or its download size; the current model reads Keep, others Switch to (K52); models that do not fit are named with the reason. Below the minimum: the failing requirement lines, then Use a speech API instead / Skip dictation) or the existing `dictation › speech` fields. Local skips cleanup. Nothing is downloaded before Save and install. After install, setup asks whether Karga starts when the computer starts (systemd linger).

## 5. Architecture

```
karga-client-android ──(tailnet, Ed25519-signed)──▶ karga-core :8904 ──▶ Hermes dashboard (karga-dashboard, loopback)
                                              │                    └─ tui_gateway JSON-RPC (native gateway, attach-only)
                                                     └──▶ speech: karga-whisper (loopback) or the user's OpenAI-compatible API
```

- **Hermes is the agent backend.** Karga reuses Hermes Desktop/serve protocols, methods and strings (upstream contract: `apps/shared/src/gateway-contract.openrpc.json` in the Hermes repo). Karga never adds a parallel agent API and never edits Hermes.
- **karga-core** (`karga-core/`): pairing, device auth, a WebSocket proxy to the gateway that keeps every frame in the server's Hermes profile (K68), signed REST passthrough, media, notification modes, and the `karga` setup TUI. Config lives in `~/.config/karga/` (mode 600).
- **karga-whisper** (`karga-whisper/`): `POST /v1/audio/transcriptions` (OpenAI-compatible, 16 kHz mono PCM16 WAV, bearer token), `POST /v1/stt` (streaming NDJSON partial/final), `GET /health`. Binds loopback; only karga-core talks to it.

## 6. Wire contracts

The executable specification is the fixture set in `testdata/contracts/` (regenerate with each folder's `make_fixtures.py`). Server and Android tests both read it.

**Pairing v1 (K26, K31):**
- QR / paste payload: `karga-pair://<host>:<port>/<device-name>/<nonce>?v=1`.
  - Device name: 1–64 characters of `[A-Za-z0-9._-]`.
  - Nonce: exactly 43 characters of unpadded base64url.
  - `v=1` is required; userinfo is rejected.
- Join with `POST /v1/pair`, body `{v, name, pubkey_b64, nonce_b64, sig_b64}`.
  - `pubkey_b64` is the standard base64 of the 32-byte Ed25519 key.
  - The signature is Ed25519 over `karga-pair-v1` followed by the exact `nonce_b64` text.
  - The server checks possession before touching session state.
- Codes are single-use, last five minutes, and the server alone decides expiry.

**Chat v1 (K28, K29):**
- **Handshake:**
  1. `GET /challenge` returns a single-use nonce that expires after 60 s.
  2. The client signs `karga-hs1` followed by the nonce text.
  3. The client sends the request with headers `X-Karga-Device`, `X-Karga-Nonce` and `X-Karga-Sig`.
  4. The server consumes the nonce only after the signature verifies.
  5. Every failure returns 401 with no detail; rate limits return 429.
- **Transport:** JSON-RPC 2.0 over `/ws`.
  - Offering `X-Karga-Compress: gzip1` lets the server send large frames as binary gzip (magic `1f 8b`).
- **Methods are Hermes's own:**
  - Sessions: `session.create` (with `source: "karga"` and `idempotency_key`), `session.resume`, `session.list`, `session.history`, `session.events.since`, `session.title`, `session.mutate`.
  - Turns and requests: `prompt.submit`, `session.interrupt`, `session.steer`, `approval.respond`.
  - Unknown notifications are ignored.
  - Settings for the chat (F18, K54, K74): `config.set key=model value="<model> --provider <slug> --session [--reasoning <level>]"` and `config.set key=reasoning value=<level>`, each with the chat's `session_id`; a reasoning set must never go out without a live session, since Hermes then writes the level as the profile default for every chat. `config.get key=reasoning` reads the chat's level. The Default model sheet writes `--global` instead of `--session`.
- **Profile (K68):** the server answers for one Hermes profile, the one `karga setup` saved (`profile` in `karga.toml`); its dashboard runs in it (`hermes --profile <name> dashboard`, plus `--isolated` for a named profile).
  - A request's `params.profile` is set to that profile, whatever the phone sent; `profiles.describe|configure|get_asset|set_asset` get it as `name`.
  - Refused with Hermes' own `4001 profile_mismatch`: every other `profiles.*` verb, any other parameter key naming a profile (at any depth), and a `cron.manage` delivery to another profile's Bot Chat.
  - A text frame the server cannot read as JSON is answered with `-32700 parse error` and never forwarded.
- **Replay:** the client keeps `latest_seq` and `epoch` per session.
  - After a reconnect it calls `session.events.since`.
  - On `truncated` or a new epoch, it drops its local view and refetches `session.history`.
- **Sends:** `prompt.submit` has no idempotency key. A send that got no response is retried only after replay shows the user row is absent.

**Dictation (K50):**
- `GET /v1/stt/config` (signed like the chat handshake) returns `{base_url, token}`: `base_url` is `http://<core bind>/dictation`; `token` is `kd1.<device key>.<hmac>`, bound to the paired device's key, so unpairing revokes it. No `[dictation]` → 404 after auth.
- `POST /dictation/v1/stt` with `Authorization: Bearer <token>`: raw PCM16 mono 16 kHz in, NDJSON `{"partial"}` / `{"final"}` / `{"error"}` out. Two optional request headers carry the phone's language (each a Whisper code, or `auto`): `X-Karga-Language` (the phone's dictation language setting) and `X-Karga-Language-Hint` (K75: the phone's locale, sent only while the setting is Auto). karga-core forwards both to karga-whisper as `?language=` and `?language_hint=`; on the speech API path the language becomes the multipart `language` field and the hint is dropped, since that API has no such field.
  - **local:** streamed both ways to karga-whisper with core's own key; 503 + `Retry-After` passes through.
  - **api:** core collects the take (15 min cap), sends one WAV to `<url>/audio/transcriptions`, and answers one `final` (or `error`) line.
- `GET /dictation/health`: local asks karga-whisper; api answers from configuration and sends nothing (K24).
- Config: `[dictation]` in `karga.toml` (`provider`, `url`, `model`, `key_file`, `secret_file`); keys live only in their mode-600 files. A broken section turns dictation off and never stops chat.

**Legacy:** `vexline-hs1`, `X-Vexline-*` and `vexline-pair://` belong to the old app and are never accepted by a Karga client or server.

**Notifications (K44):** the wake is content-free. The phone then fetches content from its paired server.
