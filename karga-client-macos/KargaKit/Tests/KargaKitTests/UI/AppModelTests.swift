import CryptoKit
import Foundation
import Security
import Testing

@testable import KargaKit

/// The window's model against the in-process fake gateway: a remembered identity connects and lists the chats;
/// an unknown one shows the pairing prompt, joins with a code, and forgets on unpair; the composer's send and
/// stop, the chat switch and the draft rule reach the core.
@MainActor
struct AppModelTests {
    private let sessionA = "fixture-session-0001"
    private let sessionB = "fixture-session-0002"

    private func ready() -> String {
        #"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"fixture-epoch-a","heartbeat":true,"change_events":true}}}"#
    }

    private func makeGateway(_ script: SessionScript, challengeDelay: TimeInterval = 0) -> FakeGateway {
        let gateway = FakeGateway()
        gateway.script.hello = [.text(ready())]
        gateway.script.challengeDelay = challengeDelay
        gateway.script.rpcHandler = { method, params in script.handler(method, params) }
        return gateway
    }

    private struct Harness {
        let model: AppModel
        let identity: InMemoryIdentityStore
        let states: StreamTap<SessionState>
    }

    /// A model wired to the fake: `seed` is the device key the identity holds (`nil`: never paired), `snapshot`
    /// seeds the cache in a temporary folder, `remembered` whether the server is already known, `seedSnapshot` the
    /// chat the store opens on when it holds none.
    private func makeModel(_ gateway: FakeGateway, seed: Data?, remembered: Bool = true, snapshot: SessionSnapshot? = nil,
                           pairOnStart: String? = nil, seedSnapshot: SessionSnapshot? = nil) async throws -> Harness {
        let suiteName = "karga.appmodel.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName) ?? .standard
        if remembered {
            defaults.set(gateway.address.host, forKey: "karga.server.default.host")
            defaults.set(gateway.address.port, forKey: "karga.server.default.port")
        }
        let identity = InMemoryIdentityStore(seed: seed)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("karga-appmodel-\(UUID().uuidString)", isDirectory: true)
        if let snapshot {
            try await FileSessionStore(root: root).save(snapshot: snapshot)
        }
        let model = AppModel(appName: "Karga Dev Tests", identityFactory: { _ in identity }, defaults: defaults,
                             cacheRoot: root, pairOnStart: pairOnStart, seedSnapshot: seedSnapshot)
        return Harness(model: model, identity: identity, states: StreamTap(model.stateChanges))
    }

    /// The list follows the live state; wait for it rather than read it at the moment of live.
    private func waitForChats(_ model: AppModel, count: Int) async {
        for _ in 0..<60 where model.chats.count < count {
            try? await Task.sleep(for: .milliseconds(100))
        }
    }

    private var fixtureSeed: Data {
        Fixtures.sha256("karga-chat-fixture-v1 device")
    }

    @Test
    func aRememberedIdentityConnectsListsTheChatsAndSends() async throws {
        let script = SessionScript()
        script.list = ["sessions": [["id": .string(sessionA), "title": "Fixture chat", "source": "karga", "started_at": 1_700_000_000]]]
        script.submit = ["status": "accepted", "user_row_id": 21]
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let harness = try await makeModel(gateway, seed: fixtureSeed)
        let model = harness.model
        await model.start()
        #expect(model.pairing == .paired(gateway.address))
        #expect(model.serverLabel == "127.0.0.1:\(gateway.address.port)")
        let live = await harness.states.collect(until: { $0.phase == .live })
        #expect(live.last?.sessionId == sessionA)
        await waitForChats(model, count: 1)
        #expect(model.chats.map(\.id) == [sessionA], "the list is refreshed when live")
        model.draft = "hello from the window"
        #expect(model.canSend)
        await model.send(model.draft)
        #expect(model.draft == "", "the composer clears")
        let confirmed = await harness.states.collect(until: { $0.transcript.row(rowId: 21) != nil }, timeout: 5)
        #expect(confirmed.last?.transcript.row(rowId: 21)?.text == "hello from the window")
        await model.stop()
        let interrupt = await gateway.frames(whenCountReached: gateway.clientFrames.count + 1, timeout: 3)
        #expect(interrupt.contains { JSONValue.parseLenient($0)?["method"]?.stringValue == GatewayMethods.sessionInterrupt }, "stop interrupts the turn")
    }

    @Test
    func anUnknownIdentityPairsWithACodeAndForgetsOnUnpair() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        gateway.script.pairResponse = (200, #"{"ok":true,"fingerprint":"0123456789abcdef"}"#)
        try gateway.start()
        defer { gateway.stop() }
        let harness = try await makeModel(gateway, seed: nil, remembered: false)
        let model = harness.model
        await model.start()
        #expect(model.pairing == .unpaired)
        await model.pair(code: "nonsense")
        guard case .failed = model.pairing else {
            Issue.record("a non-code fails: \(model.pairing)")
            return
        }
        let code = "karga-pair://\(gateway.address.host):\(gateway.address.port)/mac-fixture/wbLGVyXu07FAP5KzaSdbLEM0VSR9pLgpSYqcEPFodr4?v=1"
        await model.pair(code: code)
        #expect(model.pairing == .paired(gateway.address))
        #expect(model.fingerprint == "0123456789abcdef")
        _ = await harness.states.collect(until: { $0.phase == .live }, timeout: 6)
        #expect(model.state.phase == .live, "paired, then connected: \(model.state.phase)")
        #expect(gateway.requests.contains { $0.path.hasPrefix("/v1/pair") }, "the join went to the server")
        let kept = try harness.identity.loadSeed()
        #expect(kept?.count == 32, "the new device key is kept for that server")
        await model.unpair()
        #expect(model.pairing == .unpaired)
        #expect(model.state == SessionState())
        #expect(model.chats.isEmpty)
    }

    @Test
    func aCodeAtStartPairsBeforeTheWindow() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        gateway.script.pairResponse = (200, #"{"ok":true,"fingerprint":"0123456789abcdef"}"#)
        try gateway.start()
        defer { gateway.stop() }
        let code = "karga-pair://\(gateway.address.host):\(gateway.address.port)/mac-fixture/wbLGVyXu07FAP5KzaSdbLEM0VSR9pLgpSYqcEPFodr4?v=1"
        let harness = try await makeModel(gateway, seed: nil, remembered: false, pairOnStart: code)
        await harness.model.start()
        #expect(harness.model.pairing == .paired(gateway.address), "start() joined with the code")
        #expect(try harness.identity.loadSeed()?.count == 32, "the new key is kept")
        let live = await harness.states.collect(until: { $0.phase == .live }, timeout: 6)
        #expect(live.last?.phase == .live)
    }

    @Test
    func aRefusedJoinShowsTheServersWords() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        gateway.script.pairResponse = (410, "")
        try gateway.start()
        defer { gateway.stop() }
        let harness = try await makeModel(gateway, seed: nil, remembered: false)
        let model = harness.model
        await model.start()
        let code = "karga-pair://\(gateway.address.host):\(gateway.address.port)/mac-fixture/wbLGVyXu07FAP5KzaSdbLEM0VSR9pLgpSYqcEPFodr4?v=1"
        await model.pair(code: code)
        #expect(model.pairing == .failed(PairingResult.refused(.expired).userMessage))
    }

    @Test
    func switchingChatsResumesTheOtherChat() async throws {
        let script = SessionScript()
        let newer: JSONValue = ["id": .string(sessionB), "title": "Newer chat", "source": "karga", "started_at": 1_700_000_500]
        let older: JSONValue = ["id": .string(sessionA), "title": "Older chat", "source": "karga", "started_at": 1_700_000_100]
        script.list = ["sessions": [newer, older]]
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let harness = try await makeModel(gateway, seed: fixtureSeed)
        let model = harness.model
        await model.start()
        _ = await harness.states.collect(until: { $0.phase == .live })
        await waitForChats(model, count: 2)
        #expect(model.chats.map(\.id) == [sessionB, sessionA])
        // most_recent opened the older chat (A); the window picks the newer one (B) from the list
        await model.select(model.chats[0])
        let switched = await harness.states.collect(until: { $0.phase == .live && $0.sessionId == sessionB }, timeout: 6)
        #expect(switched.last?.sessionId == sessionB)
        #expect(script.lastParams(GatewayMethods.sessionResume)?["session_id"]?.stringValue == sessionB)
    }

    @Test
    func aDraftHoldsTheDeviceOnItsChat() async throws {
        let script = SessionScript()
        script.mostRecent = ["session_id": .string(sessionB), "source": "karga", "title": "Newer chat"]
        let gateway = makeGateway(script, challengeDelay: 0.4)
        try gateway.start()
        defer { gateway.stop() }
        var transcript = Transcript()
        transcript.rows = [TranscriptRow(rowId: 1, role: "user", text: "cached question")]
        let cached = SessionSnapshot(sessionId: sessionA, title: "Cached", transcript: transcript, epoch: "fixture-epoch-a")
        let harness = try await makeModel(gateway, seed: fixtureSeed, snapshot: cached)
        let model = harness.model
        await model.start()
        model.draft = "still typing"
        let live = await harness.states.collect(until: { $0.phase == .live }, timeout: 8)
        #expect(live.last?.sessionId == sessionA, "the draft reached the core before the open decision")
        #expect(live.last?.continueTitle == "Newer chat")
    }

    // MARK: a seeded snapshot is the cold chat (F4's UI test opens the app on it)

    @Test
    func aSeededSnapshotIsTheColdChatWhenTheCacheHoldsNone() async throws {
        let gateway = makeGateway(SessionScript(), challengeDelay: 0.4)
        try gateway.start()
        defer { gateway.stop() }
        var transcript = Transcript()
        transcript.rows = [TranscriptRow(rowId: 1, role: "user", text: "seeded question")]
        let seeded = SessionSnapshot(sessionId: sessionA, title: "Seeded", transcript: transcript)
        let harness = try await makeModel(gateway, seed: fixtureSeed, seedSnapshot: seeded)
        await harness.model.start()
        let states = await harness.states.collect(until: { $0.phase == .cached }, timeout: 3)
        #expect(states.contains { $0.phase == .cached }, "the store held none, so the seeded chat is the cached one")
        #expect(states.first { $0.phase == .cached }?.transcript.rows.map(\.text) == ["seeded question"])
    }

    @Test
    func whatTheDeviceCachedItselfWinsOverASeededSnapshot() async throws {
        let gateway = makeGateway(SessionScript(), challengeDelay: 0.4)
        try gateway.start()
        defer { gateway.stop() }
        var cachedTranscript = Transcript()
        cachedTranscript.rows = [TranscriptRow(rowId: 1, role: "user", text: "cached question")]
        var seededTranscript = Transcript()
        seededTranscript.rows = [TranscriptRow(rowId: 1, role: "user", text: "seeded question")]
        let cached = SessionSnapshot(sessionId: sessionA, title: "Cached", transcript: cachedTranscript)
        let seeded = SessionSnapshot(sessionId: sessionA, title: "Seeded", transcript: seededTranscript)
        let harness = try await makeModel(gateway, seed: fixtureSeed, snapshot: cached, seedSnapshot: seeded)
        await harness.model.start()
        let states = await harness.states.collect(until: { $0.phase == .cached }, timeout: 3)
        #expect(states.first { $0.phase == .cached }?.transcript.rows.map(\.text) == ["cached question"])
    }

    /// A keychain that waits for the person, then answers or refuses (BL-72).
    private final class SlowIdentityStore: IdentityStore, @unchecked Sendable {
        let answer = DispatchSemaphore(value: 0)
        private let lock = NSLock()
        private var refuses = true
        private var readOnMain = false
        let seed: Data

        init(seed: Data) { self.seed = seed }

        var wasReadOnMain: Bool { lock.withLock { readOnMain } }
        func allow() { lock.withLock { refuses = false } }

        func loadSeed() throws -> Data? {
            lock.withLock { readOnMain = readOnMain || Thread.isMainThread }
            if Thread.isMainThread { return nil }
            answer.wait()
            if lock.withLock({ refuses }) { throw IdentityStoreError.keychain(errSecAuthFailed) }
            return seed
        }

        func saveSeed(_ seed: Data) throws {}
        func deleteSeed() throws {}
    }

    @Test
    func aKeychainThatAsksLeavesTheWindowFreeAndARefusalIsNoNewDevice() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let defaults = try #require(UserDefaults(suiteName: "karga.appmodel.\(UUID().uuidString)"))
        defaults.set(gateway.address.host, forKey: "karga.server.default.host")
        defaults.set(gateway.address.port, forKey: "karga.server.default.port")
        let identity = SlowIdentityStore(seed: fixtureSeed)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("karga-appmodel-\(UUID().uuidString)", isDirectory: true)
        let model = AppModel(appName: "Karga Dev Tests", identityFactory: { _ in identity }, defaults: defaults, cacheRoot: root)

        let starting = Task { await model.start() }
        for _ in 0..<50 where model.pairing != .readingKey {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(model.pairing == .readingKey, "the main actor runs while the keychain waits")
        identity.answer.signal()
        await starting.value
        #expect(!identity.wasReadOnMain)
        #expect(model.pairing == .keyRefused(gateway.address), "still paired, not a new device")
        #expect(gateway.requests.isEmpty)

        identity.allow()
        identity.answer.signal()
        await model.start()
        #expect(model.pairing == .paired(gateway.address), "Try again reads the key once more")
    }
}
