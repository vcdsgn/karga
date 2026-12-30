# Changelog

What changed in each release of the Android app and the server, newest first. The version is the app's
`versionName`, with its Play `versionCode`. Decisions are numbered as in [docs/BRIEF.md](docs/BRIEF.md).

## 0.1.19 (versionCode 21), 2026-12-30

### Added

- **Restart Hermes from Settings.** It asks first, then says how it ended (K86). *
- **An automation reports where you want.** "Reports to" sends its results to this app, to the channel it uses now, to
  another one your server has set up, or nowhere. Before, one made in Telegram reported there for good. *
- **Skills and MCP servers have switches**, and a skill says what it is for. *
- **Choose several chats or automations at once**, to pin or delete, pause or send elsewhere.
- **Chat options**, at the top right of a chat: context, rename, pin, branch, export and delete. New chat was there; it
  is in the menu, and first in the options.

### Changed

- **The app speaks plainly.** Most of its text is new: what happened, then what to do.
- **Each kind of tool has its own icon**, in the chat and in Capabilities.
- **Switches, tabs and choices move, and rows answer a tap.** A switch that is on no longer looks like one that is off.
- **Schedules and times are said in words**, on the phone's clock, and an automation that failed says why.

### Fixed

- **Sheets stay clear of the keyboard.**
- **A page that could not be read says so**, with Retry. It looked empty.
- **A reply that lost pieces on the way is whole when it ends.**

### Server

- A paired phone can restart Hermes' gateway, change where an automation reports to, and switch a bot's skills and MCP
  servers. karga-core offers these and nothing more of Hermes' dashboard.

What is marked * needs the server of this version as well: run `karga update` there. This version was played on a phone
against a stand-in for Hermes 1.1.0, not against a real one.

## 0.1.18 (versionCode 20), 2026-12-29

### Fixed

- **A reply that ended while the app was away comes back as that reply.** When Hermes had shortened a long chat
  meanwhile, the app said "Reply interrupted", and Retry asked for the same work again (karga #32).
- **A question that waits is there after the app was closed and opened.** Now and then the chat showed "Thinking" with
  nothing to answer.
- **Run and Reject work from the moment the card appears.** A tap right then did nothing, without a word.
- **One chat the server refuses no longer keeps the app offline.**
- **Hermes' summary of a shortened chat is a quiet line**, never a long reply in the chat.
- **Sentences name your server.** Deleting a chat, always allowing a command and a saved secret named another one.

### Server

- karga-core waits for its network address after a restart of the computer. Before, it failed and was started again until
  the address was there.
- `karga run`, for a second identity, starts the server built beside it, not the installed one.

This version was played on a phone against a stand-in for Hermes 1.1.0, not against a real one. Known there: a new chat's
first reply once lacked a few words in its middle after the connection dropped twice; opening the chat again shows what
Hermes has. Install the update on the phone; the server's changes arrive with `karga update`, which follows release tags
(K61).

## 0.1.17 (versionCode 19), 2026-12-27

### Security

- **A secret you show while you type it is hidden again when you leave the app.**

### Added

- **Share into Karga.** Photos, files, text and links from other apps stand in the message you are writing. Nothing is
  sent until you send it; a file goes up to your server as it is added.
- **Tool rows open.** A tap shows what the tool was given and what came back, also in a chat opened again.
- **Branch from here** starts a new chat from any finished reply.
- **Search finds every chat by its title**, however old it is.
- **A chat that is nearly full says so**, and can be compressed. Hermes often does that by itself before.

### Fixed

- **Copy, Select text and Retry work, and act on the reply they stand under.** Retry always took the newest message.
- **Delete deletes a chat.** On Hermes 0.23.4 and later it did nothing, without a word.
- **Another chat opens while a reply runs.** The reply goes on in its own chat.
- **The chat list stays when the connection is bad**, and says that it may be out of date.
- **Pictures and files you added go along when you open another chat.** They were dropped, and only the text stayed.
- **The microphone can be refused, and allowed later.** The question no longer covers the chat until a restart.
- **A new chat's first reply is not doubled when the connection drops.**
- **The notification of a scheduled job opens its result**, where the chat could be blank.
- **The app goes to sleep a few minutes after an approval.** It could stay awake for a quarter of an hour.

### Server

- An approval for several scheduled jobs at once can be allowed. The card lists the jobs, and Run allows all of them.

This version was tried with Hermes 1.1.0. Known there: now and then a question that waits may not show after the app was
closed and opened again, and a very long reply that ended while the app was away can read as interrupted (karga #32).
Install the update on the phone; the server change arrives with `karga update`, which follows release tags (K61).

## 0.1.16 (versionCode 18), 2026-12-24

### Fixed

- **An answer the app cannot read no longer keeps it offline.** When Hermes leaves something out of an answer, or says
  something this version of Karga does not know, the app goes on with the rest. Before, it could reconnect again and
  again without ever coming online.

### Server

- `karga doctor` says which versions of Hermes Karga works with: 0.23.4 and later.

This version was tried with Hermes 1.1.0. Known there: an approval for several scheduled jobs at once can be rejected,
but not allowed yet. Install the update on the phone; the change to `karga doctor` arrives with `karga update`, which
follows release tags (K61).

## 0.1.15 (versionCode 17), 2026-12-24

### Security

- **Approvals and questions are answered in the app, on an unlocked phone, and no notification shows what a chat
  says.** Please update the app.

### Added

- **You can write without a connection.** A message waits under "Not sent yet · goes when you're connected", with
  Edit, and goes by itself when the connection is back, also after the app was closed.
- **Pictures wait with their message (karga-dev #21).** A picture added without a connection stays on the phone
  until its message goes, and survives a restart of the app.
- **A tap on a notification opens the chat it is about (karga #22).**

### Fixed

- **A message is sent once, whatever the connection does.** A send whose answer was lost ended as "Reply
  interrupted", and trying again could run it twice.
- **Each message has its own pictures (karga-dev #21).** A picture could be lost, go more than once, or go with
  another message. A message whose picture could not be attached is held back instead of going without it.
- **A question or an approval is still there when you come back (karga #22)**, after the app was closed or the
  connection was lost, and the answer reaches the bot that asked, also when that is not the default bot (karga #28).
- **A chat no longer stays on "Thinking" under a reply that has ended (karga #29).**
- **Coming back to a chat no longer loads all of it again (karga #23)**, and a message never moves into a new chat
  because the server was busy for a moment.
- **The drawer lists the chats of the last hours too (karga #30).**
- **A muted bot is silent.** Its news no longer turns into the general "New activity" notification.

### Server

- A sleeping phone is woken for an approval and a question, not only for a reply.
- Karga speaks the current prompt wire of Hermes 1.0, so a question in any bot can be answered.
- Karga no longer has routes of its own that restart Hermes' gateway or update Hermes (K84). No screen used them.

After the update Android starts the Messages and Approvals notification channels afresh: a sound or an importance
you had set for them has to be set once more. Install the update on the phone; the server changes arrive with
`karga update`, which follows release tags (K61).

## 0.1.14 (versionCode 16), 2026-12-16

### Fixed

- **The drawer lists the bot's chats from the store, not only the ones of this moment (karga-dev #26).** It asked
  for fifty live sessions, so after an update of Hermes or of the server it read as a cleared history while every
  chat sat in the store. It now pages through the bot's store. A stored chat the gateway refuses to replay is
  forgotten, so one such chat no longer keeps the phone reconnecting for good.
- **The top bar and the model sheets name the model and the reasoning level of the bot on screen, read again on
  every switch (karga-dev #27).** They kept what they read once per connection, so after a switch the bar showed
  the bot before's model or level. A stored chat's own level is read as its own.
- **The cross on a picture's chip says what the server did (karga-dev #21).** It said "Removed here and on the
  server." while the server still held the picture, which then went with the next message. Now it is removed
  only when the server says so; otherwise the phone says the server still holds it.
- **A long value in Settings cuts no word of its label (karga-dev #27).** The value ends in an ellipsis and the
  label keeps its line.

### Server

- One observer per bot keeps its own marks (karga-dev #25). With several bots, each pass used to push every
  tracked chat to every device, every few minutes.

The fixes are in the phone app: install the update on the phone. The server change arrives with `karga update`,
which follows release tags (K61).

## 0.1.13 (versionCode 15), 2026-12-15

### Added

- **A message typed while a reply runs waits as the next message (karga-dev #24, #21).** It used to
  steer the reply, and several typed in a row reached the bot as one. Now it waits on the phone, in
  order, shown as a paler bubble with "Queued · sends after this reply" and an Edit button, and it
  goes as the next turn the moment no reply runs: two typed as two are two turns. A picture added
  meanwhile stays on the phone and goes with its own message. Stop gives every waiting message back
  to the composer; Edit gives one back. What waits is kept for its chat when you leave it or close
  the app. A message typed while the bot waits on a question or a value is still its answer, sent at
  once.

### Fixed

- **The open chat hears the server again after you return to the app (karga #23).** A reply could
  stay on "Thinking" for good, and no question card reached the screen. A question the bot waits on
  is still on screen after a reconnect (karga #22), and a reconnect that missed nothing no longer
  reads the whole transcript, so a long chat returns at once.

### Server

- Every Hermes profile of the machine is a bot, listed automatically (karga-dev #20, K80). The bot
  rail needs no `bots` line in `karga.toml` any more: the default bot first, then each profile Hermes
  lists.
- One socket per phone (karga #23): a phone's new socket ends its previous one, so two sockets of
  one phone no longer follow the same chat at once.

The waiting messages and the reconnect fixes are in the phone app: install the update on the phone.
The server changes arrive with `karga update`, which follows release tags (K61).

## 0.1.12 (versionCode 14), 2026-12-14

### Fixed

- **Chats made outside the phone open with their messages.** Some chats, such as ones started from
  Hermes on the server, opened empty on the phone: the server sent their messages in a shape the app
  did not read. The app now reads both shapes, as Hermes Desktop does. Notifications for such a reply
  read it the same way.

The fix is in the phone app only: install the update on the phone.

## 0.1.11 (versionCode 13), 2026-12-14

### Added

- **Choose a bot on the phone (K79, karga-dev #15).** The drawer has a rail at its left edge with
  each bot the server offers: one tap switches, and each bot keeps its own chats, Tasks, Automations
  and Capabilities. A bot's picture shows when it waits for you, has an unread reply, or is working,
  and the menu button shows when another bot waits for you. A draft stays in the bot where you typed
  it. A long-press opens the bot's menu: pin it to the top, hide it from the rail, or mute its
  notifications; Settings › Bots lists them all. These choices stay on this phone.
- **Notifications name their bot.** Approvals, questions and replies from a bot say which bot, have a
  channel of their own in the system settings, and show only "New activity — open Karga" on the lock
  screen. Tapping one opens that bot.
- **A bot that isn't running says so**, with Try again and a way back to the default bot. A bot that
  leaves the server returns the app to the default bot.
- **The demo has two bots**, karga and ops.

With one bot, the drawer shows the rail with that bot alone, and nothing else changes. Install the
update on the phone; a server offers more bots once they are named in its `karga.toml` (0.1.10).

## 0.1.10 (versionCode 12), 2026-12-14

### Fixed

- **Switching the model works again with Hermes 1.0.0 (K54).** Hermes 1.0.0 no longer accepts the way
  the app changed a chat's model, so a pick in the Model sheet and the default model in Settings were
  both refused. Each now goes through Hermes' own way: a pick changes this chat, and the default model
  is written to the profile. When Hermes refuses, the app says why, instead of "Try again."
- **A failed turn no longer looks like your own Stop.** A turn that ran out of retries ended as the
  amber "Reply interrupted", the same as pressing Stop. It now ends as an error banner with Hermes' own
  account of what went wrong and a Retry, which sends the message again. While Hermes waits on its
  provider (a rate limit, a reconnect, a switch to another model) one live line takes the place of
  "Thinking", so a retry is no longer a silent wait.
- **No "Dictation is unavailable" right after pairing.** A phone paired a moment ago ran its speech
  check before it had its speech settings, and so reported a healthy speech server as not responding.
  The check now waits for the settings. On a server without dictation it no longer asks at all.

### Added

- **A server can offer more than one bot (K79).** Each is a Hermes profile named in the server's
  config (`bots` in `karga.toml`); an install that names none offers one bot, as before. This is on
  the server only: nothing changes on the phone until choosing a bot comes with a later app update.

The three fixes are in the phone app and need no change on the server: install the update on the
phone. The bots arrive on the server with `karga update`, which follows release tags (K61).

## 0.1.9 (versionCode 11), 2026-12-11

### Fixed

- **The phone chats again with Hermes 1.0.0.** Hermes 1.0.0 changed how its gateway talks to Karga's
  server: a phone connected and showed Online, but every message ended as "Reply interrupted". The
  server now speaks the newer Hermes' wire, in both directions, in what it asks and in what it answers.
  The fix is on the server, so an installed phone needs no app update.

### Added

- **`karga doctor` says whether a phone's chat can work.** It reports which Hermes answers and whether
  it answers as Karga expects, and exits with an error when it does not.
- **`karga setup`, `karga update` and `karga restart` ask Hermes first.** When the running Hermes cannot
  be talked to, the services are left as they are and the command says why.

This release changes the server only. Run `karga update` on the server; it follows release tags
(K61). There is nothing to install on the phone.

Known with Hermes 1.0.0: a message sent while a reply is still running shows its reply, but the chat
may keep showing Stop until it is reopened, and the context counter stays hidden.

## 0.1.8 (versionCode 10), 2026-12-10

### Added

- **A turn started somewhere else shows live on the phone.** While a chat is open and the same chat
  gets a prompt from another device on the server, the reply streams in as if the phone had asked:
  tool calls and questions appear, Stop works, and a prompt the phone sends meanwhile waits behind it.
  Before, the phone showed nothing of that turn until the chat was reopened.
- **An approval answered on the phone closes everywhere.** The answer goes through the server, so the
  same card on another device closes with it.

### Fixed

- **The question row of a turn started somewhere else is there from its start.** Before, it came with
  the first words of the reply, and a turn stopped before any reply left no row.

No change on the server: another device's turn arrives over the connection the phone already has.

## 0.1.7 (versionCode 9), 2026-12-10

### Fixed

- **A scheduled job notifies once, with its reply.** Before, the phone could wake while the job had only started,
  show nothing, and then miss the push that carried the reply, so the notification had nothing behind it. The
  server now pushes when the reply is stored, a second reply that finishes soon after is no longer dropped, and the
  app stays awake for a job that is still running until its reply is there.

The matching change on the server (karga-core) ships in the same source, and the fix is complete only when the
server is updated too: the app alone keeps watching a running job for about a minute; the server alone still meets
an app that gives up early.

## 0.1.6 (versionCode 8), 2026-12-08

### Added

- **Pictures from the agent show as pictures.** When the agent sends a picture with a reply (PNG, JPEG,
  WebP, GIF, BMP or HEIC), it shows in the reply, as wide as the text, and several pictures stand one under
  the other. While a picture is still loading, or could not be downloaded, its place says so; one that
  could not be downloaded offers Retry.
- **A tap opens a picture full screen.** Swipe between the pictures of a reply. Double-tap or pinch to
  zoom, drag to move around, and tap the picture to hide the bars and use the whole screen. Back returns
  to the same reply.
- **The demo sends pictures too,** so this can be tried without a server.

No change on the server: pictures arrive over the route that already brings files.

## 0.1.5 (versionCode 7), 2026-12-07

### Fixed

- **No more file cards grown out of ordinary text.** A reply that mentioned Karga's file tag inside a code
  snippet could show a file card titled with a sentence from the reply, reading "Couldn't download", and Retry
  never helped. A card is now made only for something shaped like a file path. Real attachments are not
  affected.

The matching check on the server (karga-core) ships in the same source. The app works with older servers.

## 0.1.4 (versionCode 6), 2026-12-07

### Fixed

- **An automation created in Karga now reports back to Karga (K41).** A scheduled job you create in the app
  sends its result to the app: as a banner while you are in Karga, and as a notification ("Scheduled jobs")
  when you are not. Until now the app left the delivery target to the server, and the server's default for a
  job with no chat of origin is to save the result and deliver it nowhere, so the job ran and nothing
  arrived. The job's page now shows "Delivers to: This app" for such a job, and the last screen before
  saving says that results are delivered here.

Jobs created somewhere else, such as from Telegram, keep the target they were made with. The server needs
no change for this release.

## 0.1.3 (versionCode 5), 2026-12-07

### Changed

- **Long replies stream with less work.** A reply that arrives in pieces is drawn with less work on each
  piece: only the paragraph that grew is drawn again, a code block is coloured only for what was added to
  it, and the pass that finds file tags is skipped when the reply has none. What is shown does not change.

### Fixed

- After the app wakes on a push, it no longer keeps a second chat connection open beside the first.

### Server and setup

- karga-whisper returns the final text sooner after you stop talking: the take is decoded once after the
  stop instead of twice, and a short take that came with the phone's language hint skips a detection pass
  that could not change its answer. On the server it was measured on, a short phrase's final took 8 s and
  takes 2 to 5 s; with the language hint its first words show at 3.4 s instead of 5 s. The same words come
  back.
- karga-core sends a dictation take on to a speech API without copying it first: a 15-minute take needs
  30 MB of memory instead of 85 MB.
- `karga setup` checks a Firebase key that arrived through the link, so the wizard no longer waits forever
  on "Checking the key with Google…".

The speech change needs the new karga-whisper. The app works with older servers.

## 0.1.2 (versionCode 4), 2026-12-03

### Changed

- **Reasoning level (K74).** A level pick now uses Hermes' own reasoning command for this chat only.
  It no longer switches the model. The Model sheet stays open while the pick is on its way: the
  chosen level shows a spinner and the others wait. A refusal shows one line in the sheet, with no
  toast and no line in the chat. The current level shows as soon as the sheet opens. A pick that got
  no answer is never sent again later. A model pick carries the chat's current level with it.
- **Dictation from a distance (K75).** The app raises quiet speech before sending it (at most x8,
  never clipping). The voice meter follows the room's noise and your own level, so quiet speech
  still moves it. karga-whisper raises quiet audio before decoding.
- **Language on Auto (K75).** The phone sends its own language as a hint. When the server is unsure
  what language it hears, it decodes in the hint's language. A quiet recording no longer fixes the
  language on its own guess.

### Added

- **Connection counters (K76).** karga-core's `/health` lists each live connection with its message
  and byte counts and peak rate. A burst of more than 200 messages a second from a phone is logged
  with method names only, never content. The app holds its own sending to the same limit and logs
  bursts under `KargaLink`. Approval and answer taps are never held back.

### Fixed

- One connection attempt can no longer open two connections at once.

### Server

- The dictation and connection improvements need the new karga-core and karga-whisper. The app
  works with older servers, which ignore the new language hint.

## 0.1.1 (versionCode 3), 2026-12-02

### Android

- Replies render the full markdown grammar.
- A sent picture shows on your side of the chat and is still there when the chat is reopened.
- Machine and background notices are one quiet line, with details on tap.
- A clarify option too long for its row makes the row taller instead of running into the next one.
- The reasoning display switch keeps a tap the connection timed out on, and catches up when the
  connection is back.
- The foreground-service notice shows at once, and the service stops when nothing needs it.

### Server and setup

- The Firebase key arrives through a one-time link instead of a pasted secret.
- A refused setup check says what happened and what to do next.
- The installer checks the build tools up front and names the next command.
- On shutdown the server waits until every connection is closed properly.

## 0.1.0 (versionCode 2), 2026-11-28

- First closed-test upload to Google Play.
