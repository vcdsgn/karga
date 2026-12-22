# Karga — design

Visual system, flows, architecture and wire contracts. Product decisions live in [BRIEF.md](BRIEF.md); decision IDs (K01…) refer to it.

## 1. Figma

| File | What | Status |
| --- | --- | --- |
| Karga — Android client | `00 · Cover`, `01 · Foundations`, `02 · Components`, `03 · Flows` (F00–F44), Brand page | F00–F36 approved (K22), implemented; F37–F43 (bots, karga-dev #9) approved (V, 2026-12-10) and specified in §3 with its assumptions A1–A12; implemented (karga-dev #15, 0.1.11); F44 (a message that waits, karga-dev #24, #21) drawn 2026-12-15 from V's decisions, awaiting V's review of the frames |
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

**A failed turn and the wait line (karga-dev #13; no frame yet, V 2026-12-13):** a turn Hermes ends with `status: "error"` is not the user's Stop, and the two must not read the same (before this, a rate-limited turn that ran out of retries showed F06.07's amber "Reply interrupted", and the minute of retries before it was an anonymous "Thinking"). **Failed** is its own turn state: the `Banner` frame (27:248) in a danger tone (`bg/danger-soft`, the alert glyph and text in `text/primary` as on the warning banner), saying Hermes' own account from the frame's `error` (its title and `Details:` line; the terminal's next-step line naming `/retry`, `/model`, `/compress` or `/new` is dropped, since the banner has Retry), or "Reply failed. Your message is still here." when Hermes said nothing; Retry sends the prompt again as a new turn, the failed one staying above. **Interrupted** stays what it was: the user's Stop, or the socket ending before the reply did. The partial reply, tool rows and cards end as on any ended turn. A stored chat shows the same: Hermes closes a failed turn with an assistant row under `display_kind: "failed_turn"` whose `display_metadata.error` is that account (it is a boundary, never the model's answer, and is not appended to the reply). **The wait line:** while Hermes waits on its provider it rewrites one live line (`thinking.delta`, and a fallback switch as `status.update` kind `fallback`): "⏳ Rate limited — retrying in 30s (attempt 2/5)", "⚠ no output from provider for 45s — reconnecting...", "⚠ Fallback active: glm-5.3 via zai — rate limit: 429 Too Many Requests". The line stands where "Thinking" stands, in its place, for as long as the wait lasts; text streaming again, Hermes clearing the line, or the turn ending takes it away. It is never kept on the transcript. Written assumptions, to confirm: B1 the danger tone of the banner (no frame); B2 the wait line as `caption` in `text/secondary`, up to two lines, no chevron; B3 the plain "Reply failed." copy when Hermes says nothing.

**A message that waits (Flow 44, F44.01–F44.08; karga-dev #24, #21; decided by V 2026-12-15 (W1–W8 below); the waiting itself built in eee4dcaa and 43e098ed, its look built to the frames):** a message typed while a reply runs no longer steers the reply. It waits on the phone, in order, and goes as the next turn the moment no reply runs; the next follows when that turn has ended, so two typed as two are two turns. (Why: Hermes delivers a steer only once the current tool batch ends and joins every steer typed meanwhile into one row; four typed behind a question reached the bot as one row, after the question's ten-minute timeout.) One rule comes first: while the bot waits on a question or a value, a typed message is that card's answer, at once. A picture added while a reply runs, or while a message waits, stays on the phone until its own message goes, and is attached right before it (the server hands whatever pictures it holds to whichever turn starts next, and a reply that continues by itself claims them too: that lost the screenshot of #21). If it cannot be attached then, the message comes back to the composer with the picture marked failed. Stop gives every waiting message back to the composer instead of sending it; Edit on a waiting message gives that one back. The cross on a picture's chip removes the picture on the server too (`image.detach`). **What it shows (W1; `Message / User`, `State=Waiting`):** the waiting message as the user bubble at 45 % opacity of its fill, its pictures' tiles above it as for a sent message (F19.05) but without their cross, since a queued picture leaves with its message. Under the bubble, flush right, one line: the clock glyph (14, `icon/secondary`) and "Queued · sends after this reply" in `caption`/`text/secondary`, 4 apart; 12 after it the Edit button, the pencil (14) and "Edit" in `caption strong`/`text/primary`, 4 apart, in a target 48 high (TalkBack: "Edit queued message"). Edit moves the message back to the composer (F44.06), its pictures to the strip. Several waiting messages stack, the oldest highest. Lines above the composer, in the plain notice (`KargaLocalNotice`): "A picture could not be attached. The message is back in the composer.", "Removed here and on the server.", "Removed here. The server still holds that picture, so it goes with the next message.", "A file is still uploading. It goes with this message: send again in a moment." **Decisions (V 2026-12-15):** W1 the waiting message is the paler bubble (45 % of its fill); its line is "Queued · sends after this reply" behind the clock glyph, replacing the build's "Sends when the bot can take it"; the take-back control is the Edit button, always shown, replacing the build's cross; every waiting message has the line, first in line or not. W2 the busy composer's hint is "Queue a message", replacing F06.03's "Steer or queue a message", since the build only queues; F14.01–F14.06's mode chip (Steer, Queue, Interrupt, Ask aside) stays designed and unbuilt, and the frames' hint is superseded here. W3 has no case: without the chip there is no Steer to take a picture. W4 Stop with messages waiting returns them to the composer, the oldest text first, joined by a blank line, before anything typed since; their pictures return to the strip. W5 a reply that fails does not hold the waiting messages: they go when it ends; only Stop holds them. W6 the notice lines stay in the neutral plain notice and go away by themselves after 4 s (as a toast does), or sooner with the next edit or send. W7 a question card says nothing about the composer: typing answers it, with no added line. W8 a waiting message is kept for its chat when the chat is left or the app is closed; when the chat is shown again, a message without pictures returns to the line (it goes when nothing runs), and one with pictures returns to the composer with each picture marked "This picture was not sent. Attach it again, or remove it.", since its bytes are gone; that tile is the failed-upload tile with this line, not a look of its own (F44.08); a failed tile's line wraps to a second line at 260 instead of being cut. Frames: F44.01 one queued, F44.02 two, F44.03 one with a picture, F44.04 the next goes when the turn ends, F44.05 Stop, F44.06 Edit, F44.07 a picture that could not be attached (with its notice), F44.08 W8.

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
| 36 | Pictures from the agent | 37 | Switch bots |
| 38 | What a switch leaves behind | 39 | Attention across bots |
| 40 | Bot menu: pin and hide | 41 | A bot that is not running |
| 42 | Notifications per bot | 43 | Demo with bots |
| 44 | A message that waits | | |

**Bots (Flows 37–43, karga-dev #9; F37.01–F43.03):** each Hermes profile of the machine is a bot (D1, K80: the default bot first, then every other profile as the machine's gateway lists it, each shown as running or not by whether its gateway serves it), and the roster is the bots of the server the app is on (D6). The word is "Bot" (D2); Hermes' "profile" stays in detail lines ("Hermes profile dev on studio"). Each bot has its own chats, automations, memory and settings: the drawer's list and search, Tasks, Automations, Capabilities and a new chat belong to the bot on screen. A picture is a circle with the bot's initial (`Bot avatar`: 40 on the rail, 32 in a row); a picture of its own is backlog. The default bot comes first and cannot be pinned or hidden; then the pinned bots, then the rest (A1). The active bot, the read state, pins, hidden bots and mutes belong to the device (D5); nothing syncs.

**Drawer (F37.01, F37.02, F37.04):** 320 wide, the same on every server, with one bot or several (V, 2026-12-10, over a drawer header with a picker sheet and over a Bots section in the drawer): a rail 64 wide at its left edge, a 1 dp `border/subtle` divider, then 255 of content. The drawer frames of Flows 17, 24 and 27 change with it (F17.02, F24.01, F27.04). The rail (`Rail item`) holds the Karga mark, 32, at the top (a mark, not a button), a 24 x 1 divider, then one 56 x 52 cell per visible bot, 8 apart: the picture, a 40 circle on `bg/surface-raised` with a 1 dp `border/default` stroke and the initial at 16. The bot on screen carries a 4 x 28 `icon/primary` bar at the rail's edge. One other mark per picture, Needs you over Unread over Working: Needs you, a 14 badge at the picture's top-right on `bg/surface` holding an 8 `icon/warning` dot (an approval or a question waits); Unread, the same badge with an `icon/primary` dot (a reply not opened yet); Working, a 2 dp `icon/primary` arc on a `border/default` track, 4 outside the picture, turning once every 1.2 s and still with "remove animations". A bot that is not running is at 40 % opacity. A hidden bot is not on the rail, unless it is the bot on screen (A3). More bots than fit: the pictures scroll; the mark and the divider stay (A7). One tap switches bot; a long-press opens the bot menu. With one bot the rail shows the mark and that one picture. The Tasks row of the frames is hidden until Flow 15 is built (K83; BL-24). The footer names the server and the bot on screen ("karga · Online"); the top bar's line names both too ("studio · ops").

**Marks (F38.02–F38.04, F39.01–F39.04):** a bot's marks count only what waits outside the chat on screen (A4). Opening a bot clears its Unread mark; Needs you clears when the request is answered. A hidden bot shows no mark (A6). In a chat the top bar's menu button gets an 8 `icon/warning` badge while another bot needs you; Unread and Working stay on the rail.

**A switch (F38.01–F38.05):** opens the bot where you left it, or at the request that has waited longest when one of its chats waits (A5). Nothing is paired again and nothing is lost: a turn keeps running in its own bot, whose picture shows Working and then Unread; a draft stays in its chat's composer; an open sheet closes as the drawer opens, as today; a take being recorded is finished into its own chat's draft before the drawer opens.

**Bot menu (F40.01, F40.03, F40.06, F42.03):** the `List sheet`, with the bot's name, one line and a close. A bot: "Pin to top" ("Unpin" once pinned, A3), "Notifications" with a switch whose line reads "Approvals, questions and replies", or "Muted on this phone", and "Hide from the rail"; the line reads "Hermes profile dev on studio". The default bot: Notifications only, over "Default bot · Hermes profile karga on studio". A hidden bot, from Settings: "Show on the rail" and Notifications, over "Hermes profile lab on studio · hidden". The switch mutes that bot on this phone only (D4); its marks in the app stay. Hiding shows the toast "lab is hidden. It stays in Settings › Bots." with Undo (F40.04); pinning moves the picture under the default bot (F40.02).

**Settings (F24.02, F40.05, F42.04):** the home has a Bots row under Notifications, in a group of its own, its value the number of bots; it opens Settings › Bots. That page has one secondary text block ("The Hermes profiles on studio. Pin, hide and mute them here, or with a long-press on the rail. These choices stay on this phone."), then "On the rail" and "Hidden", one `Bot row` per bot: the picture at 32, the name and one line, Default bot, Pinned, On the rail, or Hidden · not running on studio, with " · Notifications off" added when the bot is muted; the bot on screen is checked. A row ends with the bot's mark: an 8 `icon/warning` dot, an `icon/primary` dot or the spinner. A tap opens that bot's menu.

**A bot that is not running (F41.01, F41.02):** Hermes lists the profile, but nothing answers for it. Its picture is faded; a tap still opens it, on its empty chat under a notice sheet (A11): "lab isn't running", "studio lists the Hermes profile lab, but nothing answers for it. Karga never starts Hermes: start lab on studio, then try again." (K20), then "Try again" and "Back to karga", which returns to the default bot. A bot that leaves the server while it is on screen returns to the default bot with the toast "lab is no longer on studio. You're back in karga." A new chat asks "What should ops do?" with several bots and "What should Hermes do?" with one; the suggestions are today's.

**Notifications (F42.01–F42.04; D3):** on an unlocked phone a notice names its bot and never the conversation: "Karga · ops · now", "Approval needed", "ops is waiting for your answer.", "Review"; a question from a bot and a reply that ends in another bot read as under A10. Each bot is its own group in the shade, and a tap opens that bot at the request. The lock screen shows the public version of every notice (A9). A server with one bot, or whose bots are not known yet, reads "Hermes is waiting for your answer." and "Hermes has a question", with the same titles and actions; a reply there reads "Reply ready", "Hermes has finished.", "Open", and a scheduled job "Scheduled job finished", "Open Karga to read the result.", "Open". No notice shows the text or the title of a chat, or a job's name or result. Nothing is approved from the shade.

**Demo (F43.01–F43.03; K58):** two bots, karga and ops, each with its own ready-made conversation. The footer and the top bar say "Demo" ("Demo · karga") over a neutral dot. Switching, opening chats and the bot menu are looking; Pin, Hide and the Notifications switch are changes and open the call-to-action sheet; nothing is kept.

Built as the frames show, and on these points the file does not settle, as written assumptions (A1–A12):
- A1. Order: the default bot, then the pinned bots, then the rest, each group in the server's order.
- A2. The default bot is the profile `karga setup` saved (K68). The app opens on the bot that was on screen, or on the default bot once that one is gone.
- A3. "Pin to top" reads "Unpin" once a bot is pinned. A hidden bot's picture is on the rail, with its bar, while that bot is on screen; hiding the bot on screen is allowed.
- A4. A bot's marks count only what waits outside the chat on screen: a request in the chat on screen is no Needs you.
- A5. A switch opens the chat that was last open in that bot, or the request that has waited longest when one of its chats waits.
- A6. A hidden bot shows no mark, on the rail or on the menu button; its notices still arrive unless it is muted.
- A7. A rail with more bots than fit scrolls its pictures; the mark and the divider stay.
- A8. The Settings row is there with one bot too ("Bots · 1"); the Settings list scrolls.
- A9. The lock screen shows the public version of every notice: "Karga", "New activity — open Karga", "Open".
- A10. A question from a bot reads "Karga · ops · now", "ops has a question", "Open Karga to answer it.", "Answer" (F16.03's line and action). A reply is notified only when it ends in a bot that is not on screen: "Karga · dev · 2 min", "Reply ready", "dev has finished.", "Open"; with one bot, a reply that finishes while the app is in the background is notified the same way, without a bot's name: "Reply ready", "Hermes has finished.", "Open".
- A11. The not-running sheet can be swiped away, which leaves that bot's chats; sending from its empty chat brings the sheet back.
- A12. Model and reasoning defaults are each bot's own, kept in its profile on the server (F18); the read state is the device's.

**Motion:** organic and quiet. Things that respond to a person (a press, the voice) use springs; things that wait (thinking, transcribing) breathe on slow sine curves, never linear blinks or spinners alone. Motion never delays input, never loops faster than once a second, and every loop stops when its state ends. Android's "remove animations" setting turns it all off. Values live in `KargaMotion` (code) and are the source of truth:

| Moment | Motion |
| --- | --- |
| Press (buttons, icon buttons, rows) | scale to 0.96 on touch, spring back (damping 0.6, stiffness 800) |
| Listening (F07.03) | live 32-bar waveform from the recorder's meter, each bar easing to its level (about 80 ms); a lavender halo behind Finish swells with the voice level and breathes on a 2.8 s sine when quiet |
| Transcribing (F07.04) | the last recorded bars settle into a low travelling wave (1.6 s period); "Transcribing…" breathes between 55 % and 100 % opacity |
| Composer mode change | idle ↔ recording ↔ transcribing crossfade with a slight rise (220 ms, emphasized easing) |
| Working (F06.03, V 2026-11-26) | "Thinking" in `text/secondary` at the end of a running turn, with a soft `text/primary` band passing over the glyphs left to right every 1.8 s (the one gradient outside the brand, clipped to the text). It stays through every quiet stretch: before the first token, between tools, and 1.2 s after the text pauses; it steps aside while a tool row spins, while text or reasoning streams, and while an approval or question waits. Fades in and out over 220 ms |
| Waiting on the provider (karga-dev #13) | While Hermes waits (a rate-limit retry, a reconnect, a fallback switch), its own line replaces "Thinking" in the same 24 dp slot, as `caption` in `text/secondary`, up to two lines; no shimmer and no chevron. It leaves the moment text streams again, Hermes clears it, or the turn ends, and "Thinking" is back for the next quiet stretch. Fades with the same 220 ms |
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
- **karga-core** (`karga-core/`): pairing, device auth, a WebSocket proxy to the gateway that admits frames for the server's bots only (K68, K80), a signed REST passthrough of Hermes' memory status alone (`GET /api/memory`, read only; K84), media, notification modes, and the `karga` setup TUI. Config lives in `~/.config/karga/` (mode 600).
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
  - **A failed turn (karga-dev #13):** `message.complete` with `status: "error"` ends the turn as failed, not as interrupted; its `error` is Hermes' account (`tui_gateway.user_messages.turn_error_text`: a title, a `Details:` line, a next step for a terminal) and is shown in the danger banner. `thinking.delta` is Hermes' live wait line (a rate-limit retry, a reconnect after silence, a process lease) and rewrites one line on the running turn; empty clears it. A fallback model switch is `status.update` with kind `fallback` (`agent.fallback_notice.FALLBACK_STATUS_KIND`) and is the same wait line, shown while the fallback answers. A stored failed turn is an assistant row with `display_kind: "failed_turn"` and `display_metadata.error`; it ends its turn as failed and is never shown as the reply.
  - Settings for the chat (F18, K54, K74, karga-dev #12): on Hermes 1.0.0 (`session_authority`), a chat model pick is `session.mutate` (`operation: "model"`, `payload: {model, provider?, reasoning?, confirm?}`, fenced on `expected_revision` and `expected_generation` with a retained `request_id` for idempotent retries; guarded picks resend the returned `confirm` token); older gateways still receive `config.set key=model value="<model> --provider <slug> --session [--reasoning <level>]"`. Reasoning effort uses `config.set key=reasoning value=<level>` with the chat's `session_id`; a reasoning set must never go out without a live session, since Hermes then writes the level as the profile default for every chat. `config.get key=reasoning` reads the chat's level. The Default model sheet writes the profile default through `profiles.configure` (`name`, `model`, `provider`, `confirm_expensive_model`) and the default reasoning level through `config.set key=reasoning` (`scope: "global"`), falling back to legacy `--global` only when `profiles.configure` is absent (`-32601`).
- **Profile (K68, K79, K80):** each Hermes profile of the machine is a bot. The default bot is the one `karga setup` saved (`profile` in `karga.toml`); the dashboard runs in it (`hermes --profile <name> dashboard`, plus `--isolated` for a named profile).
  - No frame's profile is rewritten. One that names a bot of the server (`params.profile`, or `name` in `profiles.describe|configure|get_asset|set_asset`) goes to Hermes as it came; one that names none goes to the default bot.
  - Refused with Hermes' own `4001 profile_mismatch`: a profile that is no bot of the server, every other `profiles.*` verb except `profiles.list` (whose answer is narrowed to the server's bots), any other parameter key naming a profile (at any depth), and a `cron.manage` delivery to the Bot Chat of a profile that is no bot of the server.
  - Where karga-core translates a frame for Hermes 1.0 (`karga-core/src/wire.rs`), the bot the phone named stays on it, `approval.respond` included.
  - **Approvals and questions on Hermes 1.0 (karga-dev #28):** karga-core speaks the gateway's current prompt wire itself, so the dashboard's relay passes every frame of the socket unchanged (it repairs the first old-shaped frame and takes the socket for an old client's from then on, answering that client's questions without the bot's name). A `prompt.submit` gets a `submission_id` of karga-core's when the phone sent none, and `session.create`, `session.resume` and `session.activate` go up in the gateway's own shape. Hermes' `approval.request` / `clarify.request` events reach the phone as the requests it knows, `{"id": "karga-prompt-<prompt_id>", "method": "approval" | "clarify"}`; the phone's answer, a response frame to that id or a `clarify.lock` on it, goes up as `approval.respond` / `clarify.respond` with the chat, the generation the prompt was asked at and the bot the chat is in (`profile`, when it is not the default bot); a null answer is a skip (the empty string). A `*.settled` event takes down a card the phone has not answered as `request.cancel`; the reply to the respond call never reaches the phone, and a `stale_generation` refusal sends the call once more with the generation Hermes named. Open prompts are kept in memory for every socket together, so an answer after a reconnect still arrives; Hermes' own `srq-` requests (a batch clarify, secrets, sudo) pass untouched both ways.
  - A text frame the server cannot read as JSON is answered with `-32700 parse error` and never forwarded.
- **Replay:** the client keeps `latest_seq` and `epoch` per session.
  - After a reconnect it calls `session.events.since`.
  - On `truncated` or a new epoch, it drops its local view and refetches `session.history`.
  - **Back in the app with the socket up (karga #29):** a reconnect re-attaches the open chat, but K53's warm socket (three minutes; a live turn holds it) means a return to the app brings none. Each return asks `session.resume` once with `defer_history: true` (what runs, no transcript; Hermes 1.0 ignores that field and sends the transcript, only `omit_messages: true` leaves it out: BL-09); the transcript is read only when the router and the server disagree on what runs, so a reply that streams on is left to its stream (karga #23). A turn the screen still shows as running and the server does not is ended from the rows, and is not kept as a second bubble when another turn followed it.
  - **What a resume says runs, as the apps read it (karga #22, #23):** Hermes 1.0's `session.resume` answer carries neither `inflight` nor `queued`; it lists the chat's admissions in `pending`, each `started` or `queued` with its text. On that wire karga-core fills them in for an answer that has no `inflight`: the first `started` admission that is not `steering` becomes `inflight {user, assistant: "", streaming: true}`, marked `display_kind: "internal_notification"` when it is an `automation` or `hidden` (a hidden one's text goes out empty), and the first `queued` admission that is neither becomes `queued {user}`, whether or not a turn runs; a chat that runs with no such admission gets no `inflight`, and nothing is guessed from one that does not run.
  - **A turn that streamed nothing:** `message.complete`'s `text` fills the running turn's reply when no piece reached it (a turn the bot started on its own goes out as one final send). A reply that streamed is left whole: that text is the last part alone beside commentary and tool calls.
  - **A turn the bot started on its own** (a finished background job's notice, a continuation Hermes stamps `auto_continue`) is never a prompt bubble: it is the turn before it, writing again, and its pieces stream onto that turn's reply from the rows' end.
- **Sends:** the app sends no idempotency key, so a send that got no response ends as interrupted and the user decides on Retry. Hermes 1.0 takes a `submission_id` on `prompt.submit` and answers a repeat with the same admission; karga-core mints one for each prompt only so the dashboard's relay leaves the frame alone (BL-02), and the app's retry idempotency is BL-11.
- **Refusals:** Hermes 1.0 answers every refusal of a session verb with code `4001` and names it in `error.data.reason`. Only `not_found` means that the session is gone. The app does not tell them apart yet (BL-07).

**Dictation (K50):**
- `GET /v1/stt/config` (signed like the chat handshake) returns `{base_url, token}`: `base_url` is `http://<core bind>/dictation`; `token` is `kd1.<device key>.<hmac>`, bound to the paired device's key, so unpairing revokes it. No `[dictation]` → 404 after auth.
- `POST /dictation/v1/stt` with `Authorization: Bearer <token>`: raw PCM16 mono 16 kHz in, NDJSON `{"partial"}` / `{"final"}` / `{"error"}` out. Two optional request headers carry the phone's language (each a Whisper code, or `auto`): `X-Karga-Language` (the phone's dictation language setting) and `X-Karga-Language-Hint` (K75: the phone's locale, sent only while the setting is Auto). karga-core forwards both to karga-whisper as `?language=` and `?language_hint=`; on the speech API path the language becomes the multipart `language` field and the hint is dropped, since that API has no such field.
  - **local:** streamed both ways to karga-whisper with core's own key; 503 + `Retry-After` passes through.
  - **api:** core collects the take (15 min cap), sends one WAV to `<url>/audio/transcriptions`, and answers one `final` (or `error`) line.
- `GET /dictation/health`: local asks karga-whisper; api answers from configuration and sends nothing (K24).
- Config: `[dictation]` in `karga.toml` (`provider`, `url`, `model`, `key_file`, `secret_file`); keys live only in their mode-600 files. A broken section turns dictation off and never stops chat.

**Hermes memory status (K84):** `GET /api/memory` (signed like the chat handshake) is the one REST route karga-core passes to Hermes' dashboard, with the server's session token and no query: the active provider, the providers and the built-in file sizes, read only. The command center's update check, Hermes' update, the restart of the gateway and the status of those two actions are not routes of karga-core: a plain 404, whatever the headers, and nothing reaches the dashboard. The gateway carries Telegram, and no screen asked for them.

**Legacy:** `vexline-hs1`, `X-Vexline-*` and `vexline-pair://` belong to the old app and are never accepted by a Karga client or server.

**Notifications (K44):** the wake is content-free. The phone then fetches content from its paired server. The server's wake watcher (`karga-core/src/observer.rs`, one per bot, each on its own socket to Hermes) rings at once and once per prompt for an approval or a question: a server request (`approval`, `clarify`, `sudo`, `secret`), Hermes 1.0's `approval.request` and `clarify.request` events, or what a `session.resume` answer lists as already waiting when the watcher attaches to a chat; it remembers the ids it rang for across a reconnect, and a wake that falls inside the minimum interval is sent when the gate opens, never dropped. A chat the watcher does not hold (past its cap of 16, or a resume Hermes refused) gets no events: the sweep's running guard rings once for its `waiting` status, and once more for its next wait. The watcher never answers, declines or settles a prompt.
