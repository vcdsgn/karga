# Privacy policy

*Version 1, 27 November 2026. It covers the Karga Android app, `karga-core` and `karga-whisper`.*

## In short

Karga is a client for an agent that you run yourself. The app sends your messages, files and audio to one place only: the server you paired it with. There is no account, no analytics and no crash reporting, and the developer never receives your conversations, audio or files.

## How Karga works

```
Karga on your phone  ⇄  karga-core on your machine  ⇄  Hermes  ⇄  the models and tools you gave it
```

Everything you type, dictate or attach goes to your server, which hands it to Hermes. Which model answers, which tools run and where that model is hosted is set by how you configured Hermes. Karga has no part in that and keeps no copy.

## What the app sends, and where

| What | Where it goes |
| --- | --- |
| Messages, files and what belongs to them (file names, sizes) | Your server, over your private network |
| Audio from the microphone | Your server, which passes it to the speech engine chosen there: local `karga-whisper`, or a transcription API you configured on the server |
| A signature | Every connection to your server is signed with the phone's own key; only the public half of that key was registered when you paired |
| The pairing code | Shown by `karga pair` on the server; it authorises this phone and expires after five minutes |

The app contains no other server address.

**Encryption comes from your network, not from Karga.** Karga signs its connections but does not encrypt them. Setup therefore assumes a private network such as Tailscale, and the server refuses to listen on every address (`0.0.0.0`). If you pair over a network you do not trust, what travels is not protected by Karga.

## What the app keeps on the phone

- Your server's address, the phone's own key and your settings.
- The chat list, cached messages and images the server sent, in the app's private storage. Other apps cannot read them.
- None of this is included in Android's cloud backup or in a device-to-device transfer.
- An export is written only when you ask for one: a Markdown file, with sensitive content removed, saved where you choose.

## What the server keeps

`karga-core` keeps its settings and the list of paired phones under `~/.config/karga` on your machine, and writes a log to the system journal. The conversations themselves belong to Hermes and are kept the way you configured Hermes. With local `karga-whisper`, recorded audio is transcribed on your machine and goes nowhere else. With a transcription API of your own, the audio goes to that provider under its terms.

## Notifications (optional, off by default)

- **Off:** the app contacts the server while you are using it, and for about three minutes after you leave it.
- **Time-based:** the app checks the server for news now and then, in the background. No one else is involved.
- **Instant:** through Google's Firebase Cloud Messaging, using a Firebase project that you configure on your server. The app ships with no Firebase values; it receives them from your server after pairing, registers with Google, and hands the registration token to your server. Google learns that this phone uses that Firebase project. The push messages carry no content: they only tell the app to contact your server.

What a notification shows is generic, on the lock screen too: never the text of a conversation and never the server's name.

## What the developer receives

Nothing from the app. There is no analytics, no crash reporting and no usage data, and there are no accounts.

Two things exist independently of the app. Google Play collects performance and crash statistics for every app it distributes, and shows the developer aggregates in the Play Console. GitHub counts downloads. The app takes no part in either.

## Other parties

- **Tailscale**, if you use it for the private network, under its own privacy policy. Its coordination servers know about your devices, not about what Karga carries.
- **Google**, only with Instant notifications, as described above.
- **A transcription provider**, only if you configure one on the server.
- **The companies behind the models Hermes uses**, under your Hermes configuration. Karga adds nothing to this and hides nothing from it.
- **Nous Research**, the makers of Hermes: Karga is not affiliated with them and sends them nothing.

## Permissions

| Permission | Why |
| --- | --- |
| Camera | To scan the pairing code |
| Microphone | To dictate, when you do |
| Network | To reach your server |
| Notifications | To show them, if you turned them on |
| Foreground service | To keep the connection for a short while after you leave the app, and to fetch new messages after a notification |
| Install apps (GitHub build only) | To install an APK that your agent produced, after Android asks you. The Play build does not have this permission and saves such files instead |

## Deleting your data

- **Phone:** uninstalling the app removes everything it kept.
- **Server:** `karga unpair <name>` removes a phone's authorisation. Choosing **Uninstall** in `karga setup` removes Karga's settings, keys and paired phones, and leaves Hermes untouched.
- **Conversations:** they belong to Hermes; delete them there.

## Children

Karga is a tool for people who run their own server and is not made for children. The developer does not knowingly collect anything from anyone, children included.

## Changes to this policy

A new version is published with the app update it belongs to, with its date at the top.

## Contact

vcdsgn, the developer. For a question about this policy, open an issue in the Karga repository; please keep private details out of a public issue.
