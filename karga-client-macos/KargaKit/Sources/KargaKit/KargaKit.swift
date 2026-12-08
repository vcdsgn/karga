/**
 KargaKit: the Mac client's non-UI core.

 One local Swift package under `karga-client-macos/`, beside the app target (03-engineering-plan.md §1). It ports
 the behaviour of Android's `net/`, `contract/` and `domain/` — not their code — and knows nothing of AppKit or
 SwiftUI, so every rule in it is unit-testable with `swift test`.

 Subfolders arrive with the tasks that need them:

 - `Contract/`   Codable wire types for pairing v1, chat v1, events and server requests (M1.2)
 - `Identity/`   Ed25519 device key, Keychain storage, pairing join (M1.3)
 - `Transport/`  signed handshake (karga-hs1), the WebSocket, gzip1 frames (M1.4)
 - `Connection/` the one connection owner: generations, backoff, heartbeat, sleep/wake (M1.5)
 - `Session/`    open, resume, replay, history merge, outbox (M1.6)
 */
