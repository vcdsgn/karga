# Karga

A native Android app for the [Hermes agent](https://github.com/NousResearch/hermes-agent) you already run.

Karga connects your phone to Hermes on your own Linux machine, over Tailscale. There is no Karga account, no cloud service and no model inside. Your conversations stay between your phone and your machine.

Website and documentation: [karga.dev](https://karga.dev)

> **Beta.** Karga works end to end, but expect rough edges. The Android app is not on Google Play yet.

## What it does

- Chat with Hermes, with its reasoning and tool calls shown in the conversation
- Approve commands and answer the agent's questions from your phone
- Send and receive files
- Dictate by voice, transcribed on your own machine or by a speech API you choose
- Pin, rename, branch and export chats
- Optional notifications, with or without Firebase

## How it works

```
Karga (phone)  ⇄  karga-core (your machine)  ⇄  Hermes
                        ⇅ optional
                  karga-whisper (speech-to-text)
```

The phone only talks to `karga-core`, a small bridge that runs next to Hermes. Each phone has its own Ed25519 key. Pairing registers the public half, and every connection is signed with it. Karga uses your existing Hermes setup and doesn't change it.

## Requirements

- Linux with systemd, and a working [Hermes](https://hermes-agent.nousresearch.com/docs/) install. Karga works with Hermes 0.23.4 and later.
- [Rust](https://rustup.rs) and a C compiler (`cc`), to build `karga-core`
- [Tailscale](https://tailscale.com) on the machine and the phone
- Android 8.0 or newer

## Install

On the machine where Hermes runs:

```bash
git clone https://github.com/vcdsgn/karga.git
cd karga
./install-karga.sh
karga setup
```

The installer stops before building if a tool is missing and says how to get it. After installing Rust, open a new terminal so `cargo` is on your `PATH`. It installs into `~/.local/bin`; if that is not on your `PATH`, the last line gives the full command to run.

The setup wizard finds Hermes, starts Karga's two services and shows a QR code. Scan it with the Karga app to pair your phone. If you close setup first, run `karga pair` later for a new code.

Dictation and notifications are optional and set up in the same wizard. The full guide, with troubleshooting, is at [karga.dev/docs](https://karga.dev/docs/).

## Good to know

- Karga follows the approval settings of your Hermes profile. If approvals are off, commands you send from the phone run without asking.
- `karga update` updates and rebuilds Karga without touching Hermes.
- After updating Hermes, run `karga doctor`. It says which Hermes Karga sees and whether your phone's chat can work with it; `karga setup`, `karga update` and `karga restart` ask the same question first, and leave the running services alone when the answer is no.
- `karga setup` → **Uninstall** removes Karga and leaves Hermes and its data alone.

## Build from source

The Android build needs JDK 17 and an Android SDK (`JAVA_HOME` and `ANDROID_HOME`).

```bash
cd karga-client-android && ./gradlew test assembleDebug   # Android app
cd karga-core && cargo test                               # server
```

See [CONTRIBUTING.md](CONTRIBUTING.md) for the rest.

## Privacy

No account, no analytics, no crash reporting. Speech and text only go to endpoints you configure, with no hidden cloud fallback. Details: https://karga.dev/privacy/

## License

MIT. Karga is an independent project, not affiliated with Nous Research or Tailscale.
