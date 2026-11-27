# Security policy

## Report a vulnerability

Please do not describe a security problem in a public issue.

Use GitHub's private vulnerability reporting instead: open the repository's **Security** tab and choose **Report a vulnerability**. Only the maintainer sees what you write there.

Tell us:

- what you found and what it would let someone do;
- how to reproduce it, with the commit or release you tested;
- whether it has already been published or exploited.

You will get an acknowledgement. Karga has one maintainer, so please allow some time; if you plan to publish, give 90 days.

## What counts

Karga keeps a phone in contact with one Hermes agent over a network its owner controls, and is meant to let nothing and nobody else in. We want to hear about:

- getting a phone paired, or its requests accepted, without the server owner's consent: the QR code and pairing link, the Ed25519 handshake, device keys;
- reaching `karga-core` or `karga-whisper` from outside the network each is bound to;
- making the app or `karga-core` talk to an endpoint the owner did not configure, or send speech, text or files anywhere else;
- running code on the server or on the phone through what the other side sends: a reply, a file, tool output, a notification;
- secrets leaking into logs, error output or the repository: provider keys, tokens, pairing material.

## Out of scope

- **Hermes itself, and the models and tools it runs.** Report those to their own projects. Karga carries messages to and from Hermes; what an agent does with a request from its owner is Hermes's behaviour.
- **What needs an unlocked phone or the server owner's own account.** Both are inside the trust boundary.
- **A build with its checks removed**, or a server bound to a public interface on purpose.

## Supported versions

Only the latest release gets fixes.
