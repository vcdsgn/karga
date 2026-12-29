import Foundation
import Testing

@testable import KargaKit

/// A new chat (BL-76): empty until its first message, which makes it; and what an unsent message is judged by.
struct NewChatTests {
    private let sessionA = "fixture-session-0001"
    private let sessionB = "fixture-session-0002"

    private struct Harness {
        let gateway: FakeGateway
        let script: SessionScript
        let core: SessionCore
        let states: StreamTap<SessionState>
    }

    private func open(_ script: SessionScript, store: any SessionStore = InMemorySessionStore(),
                      refuses: (@Sendable (String, JSONValue) -> (code: Int, message: String)?)? = nil) async throws -> Harness {
        let gateway = FakeGateway()
        gateway.script.hello = [.text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"fixture-epoch-a","heartbeat":true}}}"#)]
        gateway.script.rpcHandler = { method, params in script.handler(method, params) }
        gateway.script.rpcError = refuses
        try gateway.start()
        let key = try SoftwareDeviceKey(rawRepresentation: Fixtures.sha256("karga-chat-fixture-v1 device"))
        let fetcher = URLSessionChallengeFetcher()
        let owner = ConnectionOwner(key: key, fetcher: fetcher, factory: { WebSocketTransport(server: $0, key: key, fetcher: fetcher) })
        var config = SessionCore.Config()
        config.rpcTimeout = 1
        let core = SessionCore(server: gateway.address, owner: owner, store: store, config: config)
        let states = StreamTap(core.states)
        await core.open()
        return Harness(gateway: gateway, script: script, core: core, states: states)
    }

    @Test
    func aServerWithoutAChatOpensOnAnEmptyOneAndMakesNothing() async throws {
        let script = SessionScript()
        script.mostRecent = ["session_id": nil]
        let harness = try await open(script)
        defer { harness.gateway.stop() }
        let live = try #require(await harness.states.collect(until: { $0.phase == .live }).last)
        #expect(live.isNewChat)
        #expect(live.sessionId == nil)
        #expect(script.callCount(GatewayMethods.sessionCreate) == 0, "an opened window leaves no empty chat behind")
    }

    @Test
    func aListThatCouldNotBeReadIsNoServerWithoutChats() async throws {
        let script = SessionScript()
        let harness = try await open(script, refuses: { method, _ in
            [GatewayMethods.sessionMostRecent, GatewayMethods.sessionList].contains(method) ? (5000, "no") : nil
        })
        defer { harness.gateway.stop() }
        let ended = try #require(await harness.states.collect(until: { if case .unavailable = $0.phase { return true }; return false }).last)
        #expect(!ended.isNewChat)
    }

    @Test
    func theFirstMessageMakesTheChatOnceAndTheSecondWaitsForIt() async throws {
        let script = SessionScript()
        let harness = try await open(script)
        defer { harness.gateway.stop() }
        _ = await harness.states.collect(until: { $0.phase == .live })
        await harness.core.newChat()
        #expect(await harness.core.currentState.isLive)
        async let first = harness.core.send("one")
        async let second = harness.core.send("two")
        let ids = [await first, await second]
        #expect(ids.allSatisfy { $0 != nil })
        let state = await harness.core.currentState
        #expect(script.callCount(GatewayMethods.sessionCreate) == 1)
        #expect(script.callCount(GatewayMethods.promptSubmit) == 1, "the second is a turn of its own, after the first")
        #expect(state.transcript.rows.filter { $0.state == .waiting }.count == 1)
        #expect(script.lastParams(GatewayMethods.sessionCreate)?["source"] == "karga")
        #expect(script.lastParams(GatewayMethods.promptSubmit)?["session_id"] == "fixture-runtime-new")
        #expect(state.chatId == "fixture-stored-new", "the list and a resume know the stored id")
        #expect(!state.isNewChat)
        #expect(state.transcript.rows.filter(\.isUser).map(\.text).sorted() == ["one", "two"])
    }

    private func event(_ type: String, seq: Int, _ payload: String) -> String {
        #"{"jsonrpc":"2.0","method":"event","params":{"type":"\#(type)","session_id":"\#(sessionA)","seq":\#(seq),"payload":\#(payload)}}"#
    }

    /// A chat with a reply running, and two messages typed meanwhile.
    private func busy() async throws -> (Harness, [String]) {
        let harness = try await open(SessionScript())
        _ = await harness.states.collect(until: { $0.phase == .live })
        harness.gateway.push(event("message.start", seq: 3, #"{"turn_id":"t9"}"#))
        _ = await harness.states.collect(until: { $0.transcript.inflight != nil })
        let ids = [await harness.core.send("first"), await harness.core.send("second")].compactMap { $0 }
        return (harness, ids)
    }

    @Test
    func whatIsTypedDuringAReplyWaitsAndGoesOneAtATime() async throws {
        let (harness, ids) = try await busy()
        defer { harness.gateway.stop() }
        let held = await harness.core.currentState
        #expect(harness.script.callCount(GatewayMethods.promptSubmit) == 0)
        #expect(held.transcript.items.suffix(2).map(\.id) == held.transcript.rows.filter { ids.contains($0.entryID ?? "") }.map(\.id),
                "they stand under the reply, the oldest highest")
        harness.gateway.push(event("message.complete", seq: 4, #"{"turn_id":"t9","text":"done","status":"complete"}"#))
        let went = await harness.states.collect(until: { state in !state.transcript.rows.contains { $0.entryID == ids[0] && $0.state == .waiting } })
        #expect(went.last?.transcript.rows.contains { $0.entryID == ids[1] && $0.state == .waiting } == true)
        try await Task.sleep(for: .milliseconds(200))
        #expect(harness.script.callCount(GatewayMethods.promptSubmit) == 1, "the second waits for the first one's reply")
        #expect(harness.script.lastParams(GatewayMethods.promptSubmit)?["text"] == "first")
    }

    @Test
    func rowsReadWhileAMessageIsOnItsWayDoNotCallItUnsent() async throws {
        let script = SessionScript()
        script.submit = nil // no answer yet
        let harness = try await open(script)
        defer { harness.gateway.stop() }
        _ = await harness.states.collect(until: { $0.phase == .live })
        let sending = Task { await harness.core.send("on its way") }
        _ = await harness.states.collect(until: { $0.outbox.first?.state == .sending })
        while script.callCount(GatewayMethods.promptSubmit) == 0 { try await Task.sleep(for: .milliseconds(5)) }
        await harness.core.refetch()
        #expect(await harness.core.currentState.outbox.map(\.state) == [.sending])
        _ = await harness.core.send("behind it")
        #expect(script.callCount(GatewayMethods.promptSubmit) == 1, "nothing overtakes it")
        _ = await sending.value
    }

    @Test
    func stopGivesTheWaitingMessagesBack() async throws {
        let (harness, _) = try await busy()
        defer { harness.gateway.stop() }
        #expect(await harness.core.stop() == ["first", "second"])
        let state = await harness.core.currentState
        #expect(state.outbox.isEmpty)
        #expect(!state.transcript.rows.contains { $0.state == .waiting })
        #expect(harness.script.callCount(GatewayMethods.sessionInterrupt) == 1)
        harness.gateway.push(event("message.complete", seq: 4, #"{"turn_id":"t9","text":"","status":"interrupted"}"#))
        try await Task.sleep(for: .milliseconds(200))
        #expect(harness.script.callCount(GatewayMethods.promptSubmit) == 0, "nothing goes after a stop")
    }

    @Test
    func aWaitingMessageIsTakenBackToBeEdited() async throws {
        let (harness, ids) = try await busy()
        defer { harness.gateway.stop() }
        #expect(await harness.core.takeBack(ids[0]) == "first")
        #expect(await harness.core.takeBack(ids[0]) == nil)
        #expect(await harness.core.currentState.outbox.map(\.text) == ["second"])
    }

    @Test
    func aChatThatCouldNotBeMadeKeepsTheMessageAndSendsItAgainUnderTheSameKey() async throws {
        let script = SessionScript()
        let refusal = Refusal()
        let harness = try await open(script, refuses: { method, params in refusal.answer(method, params) })
        defer { harness.gateway.stop() }
        _ = await harness.states.collect(until: { $0.phase == .live })
        await harness.core.newChat()
        let id = try #require(await harness.core.send("keep me"))
        var state = await harness.core.currentState
        #expect(state.transcript.rows.map(\.state) == [.notSent])
        #expect(state.isNewChat)
        #expect(script.callCount(GatewayMethods.promptSubmit) == 0)

        // another chat, and back: the message is still there
        await harness.core.select(sessionB)
        #expect(await !harness.core.currentState.transcript.rows.contains { $0.entryID == id })
        await harness.core.newChat()
        #expect(await harness.core.currentState.transcript.rows.map(\.text) == ["keep me"])

        refusal.stop()
        await harness.core.resend(id)
        state = await harness.core.currentState
        #expect(state.chatId == "fixture-stored-new")
        #expect(script.callCount(GatewayMethods.promptSubmit) == 1)
        #expect(refusal.keys == [id], "the refused try carried the key")
        #expect(script.lastParams(GatewayMethods.sessionCreate)?["idempotency_key"]?.stringValue == id)
    }

    @Test
    func anotherChatsRowsDoNotDecideASend() async throws {
        let script = SessionScript()
        let store = InMemorySessionStore()
        var outbox = Outbox()
        outbox.add(OutboxEntry(id: "waits", sessionId: "old-runtime", chat: sessionB, text: "for the other chat", state: .checking))
        try await store.save(outbox: outbox)
        let harness = try await open(script, store: store)
        defer { harness.gateway.stop() }
        let live = try #require(await harness.states.collect(until: { $0.phase == .live }).last)
        #expect(live.chatId == sessionA)
        #expect(live.outbox.map(\.state) == [.checking], "this chat's rows say nothing about it")
        #expect(!live.transcript.rows.contains { $0.entryID == "waits" })
        await harness.core.select(sessionB)
        let other = await harness.core.currentState
        #expect(other.transcript.rows.last?.text == "for the other chat")
        #expect(other.outbox.map(\.state) == [.notSent])
    }

    @Test
    func theChatIsKnownByTheListsIdNotTheRuntimeOne() async throws {
        let script = SessionScript()
        script.runtimeSessionId = "runtime-of-today"
        let harness = try await open(script)
        defer { harness.gateway.stop() }
        let live = try #require(await harness.states.collect(until: { $0.phase == .live }).last)
        #expect(live.sessionId == "runtime-of-today")
        #expect(live.chatId == sessionA)
    }

    private final class Refusal: @unchecked Sendable {
        private let lock = NSLock()
        private var refuses = true
        private var seen: [String] = []

        var keys: [String] { lock.withLock { seen } }
        func stop() { lock.withLock { refuses = false } }

        func answer(_ method: String, _ params: JSONValue) -> (code: Int, message: String)? {
            lock.withLock {
                guard refuses, method == GatewayMethods.sessionCreate else { return nil }
                seen.append(params["idempotency_key"]?.stringValue ?? "")
                return (5000, "not now")
            }
        }
    }
}
