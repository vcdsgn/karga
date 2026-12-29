import CryptoKit
import Foundation
import Testing

@testable import KargaKit

/// What the scripted gateway answers, mutable between phases of a test.
final class SessionScript: @unchecked Sendable {
    let lock = NSLock()
    var epoch = "fixture-epoch-a"
    var mostRecent: JSONValue? = ["session_id": "fixture-session-0001", "source": "karga", "title": "Fixture chat", "started_at": 1_700_000_000]
    var list: JSONValue?
    var resumeMessages: [JSONValue] = [
        ["role": "user", "row_id": 1, "text": "cached question", "timestamp": 1_700_000_000],
        ["role": "assistant", "row_id": 2, "text": "the answer", "timestamp": 1_700_000_001],
    ]
    var resumeOmitted = false
    var resumeInflight: JSONValue?
    /// The answer to `session.events.since` for a `last_seen`.
    var eventsSince: ((Int64) -> JSONValue)? = { _ in ["count": 0, "epoch": "fixture-epoch-a", "latest_seq": 0, "truncated": false, "events": []] }
    var submit: JSONValue? = ["status": "accepted", "user_row_id": 21]
    /// The answer to `session.create`; `nil` keeps silent.
    var create: JSONValue? = ["session_id": "fixture-runtime-new", "stored_session_id": "fixture-stored-new", "message_count": 0, "messages": []]
    var calls: [String] = []
    /// The runtime id a resume answer carries when it differs from the id asked for (the gateway's two ids).
    var runtimeSessionId: String?

    func handler(_ method: String, _ params: JSONValue) -> JSONValue? {
        lock.lock()
        defer { lock.unlock() }
        calls.append(method)
        lastParamsValue[method] = params
        switch method {
        case GatewayMethods.sessionMostRecent:
            return mostRecent
        case GatewayMethods.sessionList:
            return list ?? ["sessions": []]
        case GatewayMethods.sessionResume:
            let sessionID: JSONValue = runtimeSessionId.map(JSONValue.string) ?? params["session_id"] ?? "fixture-session-0001"
            var result: JSONValue = ["session_id": sessionID, "resumed": "ok", "running": false, "messages": .array(resumeMessages),
                                     "messages_omitted": JSONValue(resumeOmitted), "open_requests": [], "info": ["title": "Fixture chat", "model": "fixture-model"]]
            if let resumeInflight { result["inflight"] = resumeInflight }
            return result
        case GatewayMethods.sessionEventsSince:
            guard let eventsSince else { return nil }
            var result = eventsSince(Int64(params["last_seen"]?.doubleValue ?? 0))
            if result["epoch"] == nil { result["epoch"] = .string(epoch) }
            return result
        case GatewayMethods.promptSubmit:
            return submit
        case GatewayMethods.sessionCreate:
            return create
        case GatewayMethods.sessionInterrupt:
            return ["interrupted": true]
        default:
            return nil
        }
    }

    func callCount(_ method: String) -> Int {
        lock.lock()
        defer { lock.unlock() }
        return calls.filter { $0 == method }.count
    }

    func lastParams(_ method: String) -> JSONValue? {
        lock.lock()
        defer { lock.unlock() }
        return lastParamsValue[method]
    }

    private var lastParamsValue: [String: JSONValue] = [:]

}

/// The session core against the in-process fake gateway: spec §4.1 (open), §4.4 (reconcile: replay gap,
/// truncation, epoch change, duplicate-free merge) and §4.3 (sends: pending at once, confirmed, checking,
/// not sent, unknown, parked).
struct SessionCoreTests {
    private let sessionA = "fixture-session-0001"
    private let sessionB = "fixture-session-0002"

    private func ready(_ epoch: String = "fixture-epoch-a") -> String {
        #"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"\#(epoch)","heartbeat":true,"change_events":true}}}"#
    }

    private func makeGateway(_ script: SessionScript) -> FakeGateway {
        let gateway = FakeGateway()
        gateway.script.hello = [.text(ready(script.epoch))]
        gateway.script.rpcHandler = { [script] method, params in script.handler(method, params) }
        return gateway
    }

    private func makeCore(_ gateway: FakeGateway, store: (any SessionStore)? = nil, config coreConfig: SessionCore.Config = SessionCore.Config()) throws -> (SessionCore, StreamTap<SessionState>) {
        let key = try SoftwareDeviceKey(rawRepresentation: Fixtures.sha256("karga-chat-fixture-v1 device"))
        var ownerConfig = ConnectionOwner.Config()
        ownerConfig.heartbeatInterval = 0.5
        ownerConfig.pongTimeout = 1
        ownerConfig.rpcTimeout = 1
        ownerConfig.readyTimeout = 2
        let fetcher = URLSessionChallengeFetcher()
        let owner = ConnectionOwner(key: key, fetcher: fetcher, factory: { server in
            WebSocketTransport(server: server, key: key, fetcher: fetcher)
        }, config: ownerConfig, backoff: BackoffPolicy(jitterRatio: 0))
        var config = coreConfig
        config.rpcTimeout = 1
        config.snapshotDebounce = 0.1
        let core = SessionCore(server: gateway.address, owner: owner, store: store ?? InMemorySessionStore(), config: config)
        return (core, StreamTap(core.states))
    }

    private func cachedSnapshot(_ sessionId: String, title: String = "Cached") -> SessionSnapshot {
        var transcript = Transcript()
        transcript.rows = [TranscriptRow(rowId: 1, role: "user", text: "cached question")]
        transcript.whole = true
        return SessionSnapshot(sessionId: sessionId, title: title, source: "karga", transcript: transcript, epoch: "fixture-epoch-a", latestSeq: 9)
    }

    private func isLive(_ state: SessionState) -> Bool {
        state.phase == .live
    }

    private func completeFrame(seq: Int64, text: String, user: Int64, assistant: Int64) -> String {
        let payload: JSONValue = ["text": .string(text), "status": "completed",
                                  "persisted_turn": ["row_ids": [.int(user), .int(assistant)], "user_row_id": .int(user), "final_assistant_row_id": .int(assistant)]]
        return #"{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"\#(sessionA)","seq":\#(seq),"payload":\#(payload.text)}}"#
    }

    @Test
    func openShowsTheCacheThenTheMostRecentKargaChat() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let store = InMemorySessionStore()
        try await store.save(snapshot: cachedSnapshot(sessionA))
        let (core, states) = try makeCore(gateway, store: store)
        await core.open()
        let seen = await states.collect(until: isLive)
        #expect(seen.first?.phase == .cached, "the cached chat at once: \(seen.map { "\($0.phase)" })")
        #expect(seen.first?.transcript.rows.first?.text == "cached question")
        #expect(seen.first?.actionsDisabled == true)
        let live = try #require(seen.last)
        #expect(live.sessionId == sessionA)
        #expect(live.title == "Fixture chat")
        #expect(live.transcript.rows.map(\.rowId) == [1, 2])
        #expect(live.transcript.whole)
        #expect(live.info?.model == "fixture-model")
        #expect(live.actionsDisabled == false)
        #expect(script.callCount(GatewayMethods.sessionMostRecent) == 1)
        #expect(script.callCount(GatewayMethods.sessionList) == 0, "no list when most_recent is a Karga chat")
        // the cache carried a watermark (seq 9 under the same epoch): the ring fills the gap after it
        #expect(script.callCount(GatewayMethods.sessionEventsSince) == 1, "a cached watermark is replayed from")
        #expect(script.lastParams(GatewayMethods.sessionEventsSince)?["last_seen"] == .int(9))
        #expect(script.lastParams(GatewayMethods.sessionEventsSince)?["replay_epoch"]?.stringValue == "fixture-epoch-a")
        #expect(live.epoch == "fixture-epoch-a")
        await core.close()
    }

    @Test
    func openFallsBackToTheListAndSwitchesBeforeLiveContent() async throws {
        let script = SessionScript()
        script.mostRecent = ["session_id": "cli-session", "source": "cli", "title": "not a karga chat"]
        let newer: JSONValue = ["id": .string(sessionB), "title": "Newer chat", "source": "karga", "started_at": 1_700_000_500]
        let older: JSONValue = ["id": .string(sessionA), "title": "Older chat", "source": "karga", "started_at": 1_700_000_100]
        script.list = ["sessions": [newer, older]]
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let store = InMemorySessionStore()
        try await store.save(snapshot: cachedSnapshot(sessionA))
        let (core, states) = try makeCore(gateway, store: store)
        await core.open()
        let seen = await states.collect(until: isLive)
        let live = try #require(seen.last)
        #expect(live.sessionId == sessionB, "the newest Karga chat, switched to before the first live paint")
        #expect(live.title == "Fixture chat")
        #expect(live.continueTitle == nil)
        #expect(script.callCount(GatewayMethods.sessionList) == 1)
        #expect(script.lastParams(GatewayMethods.sessionResume)?["session_id"]?.stringValue == sessionB)
        await core.close()
    }

    @Test
    func aDraftKeepsTheDeviceOnItsChatAndOffersContinue() async throws {
        let script = SessionScript()
        script.mostRecent = ["session_id": .string(sessionB), "source": "karga", "title": "Newer chat"]
        let gateway = makeGateway(script)
        gateway.script.challengeDelay = 0.4
        try gateway.start()
        defer { gateway.stop() }
        let store = InMemorySessionStore()
        try await store.save(snapshot: cachedSnapshot(sessionA))
        let (core, states) = try makeCore(gateway, store: store)
        await core.open()
        await core.uiChanged(draft: "still typing", readingHistory: false)
        let seen = await states.collect(until: isLive)
        let live = try #require(seen.last)
        #expect(live.sessionId == sessionA, "R5: a draft holds the device here")
        #expect(live.continueTitle == "Newer chat", "and the quiet line offers the newer chat")
        #expect(script.lastParams(GatewayMethods.sessionResume)?["session_id"]?.stringValue == sessionA)
        await core.close()
    }

    @Test
    func aReplayedGapFillsTheTurnWithoutDuplicates() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive)
        // the device's own send, confirmed by the ack as row 3, then the turn runs live on this socket
        script.submit = ["status": "accepted", "user_row_id": 3]
        _ = await core.send("again")
        _ = await states.collect(until: { $0.transcript.row(rowId: 3) != nil }, timeout: 5)
        gateway.enqueue([
            .text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"\#(sessionA)","seq":3,"payload":{"turn_id":"t1"}}}"#),
            .text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"\#(sessionA)","seq":4,"payload":{"text":"answer","offset":0,"segment":0}}}"#),
            .text(completeFrame(seq: 5, text: "answer", user: 3, assistant: 4)),
        ])
        let withTurn = await states.collect(until: { $0.transcript.rows.count == 4 }, timeout: 5)
        #expect(withTurn.last?.transcript.rows.map(\.rowId) == [1, 2, 3, 4])
        #expect(withTurn.last?.latestSeq == 5)
        // the socket drops; the ring holds two more events for the same turn
        script.resumeMessages.append(["role": "user", "row_id": 3, "text": "again", "timestamp": 1_700_000_002])
        script.resumeMessages.append(["role": "assistant", "row_id": 4, "text": "answer", "timestamp": 1_700_000_003])
        script.eventsSince = { _ in
            ["count": 2, "epoch": "fixture-epoch-a", "latest_seq": 7, "truncated": false, "events": [
                ["type": "message.delta", "session_id": .string(self.sessionA), "seq": 6, "payload": ["text": " more", "offset": 6]],
                ["type": "message.complete", "session_id": .string(self.sessionA), "seq": 7, "payload": ["text": "answer more", "status": "completed",
                                                                                                       "persisted_turn": ["row_ids": [3, 4], "user_row_id": 3, "final_assistant_row_id": 4]]],
            ]] as JSONValue
        }
        gateway.enqueue([.drop])
        let replayed = await states.collect(until: { $0.phase == .live && $0.latestSeq == 7 }, timeout: 6)
        let state = try #require(replayed.last)
        #expect(state.transcript.rows.map(\.rowId) == [1, 2, 3, 4], "no duplicates after the replay: \(state.transcript.rows.map(\.rowId))")
        #expect(state.transcript.row(rowId: 4)?.text == "answer more", "the replayed complete updated the streamed row")
        #expect(state.transcript.row(rowId: 3)?.text == "again")
        #expect(script.callCount(GatewayMethods.sessionEventsSince) == 1)
        #expect(script.lastParams(GatewayMethods.sessionEventsSince)?["last_seen"] == .int(5), "from the watermark")
        #expect(script.lastParams(GatewayMethods.sessionEventsSince)?["replay_epoch"]?.stringValue == "fixture-epoch-a")
        await core.close()
    }

    @Test
    func aTruncatedRingRefetchesTheTranscript() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive)
        gateway.enqueue([
            .text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"notice","session_id":"\#(sessionA)","seq":3,"payload":{"text":"n"}}}"#),
        ])
        _ = await states.collect(until: { $0.latestSeq == 3 }, timeout: 5)
        script.resumeMessages.append(["role": "assistant", "row_id": 5, "text": "the long turn", "timestamp": 1_700_000_002])
        script.eventsSince = { _ in ["count": 0, "epoch": "fixture-epoch-a", "latest_seq": 9, "truncated": true, "events": []] }
        let resumesBefore = script.callCount(GatewayMethods.sessionResume)
        gateway.enqueue([.drop])
        let refetched = await states.collect(until: { $0.phase == .live && $0.transcript.rows.count == 3 }, timeout: 6)
        let state = try #require(refetched.last)
        #expect(state.transcript.rows.map(\.rowId) == [1, 2, 5], "the whole transcript came back")
        #expect(script.callCount(GatewayMethods.sessionEventsSince) == 1)
        #expect(script.callCount(GatewayMethods.sessionResume) == resumesBefore + 2, "the sync's resume, then the refetch")
        await core.close()
    }

    @Test
    func anEpochChangeResyncsFromScratch() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive)
        gateway.enqueue([
            .text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"notice","session_id":"\#(sessionA)","seq":3,"payload":{"text":"n"}}}"#),
        ])
        _ = await states.collect(until: { $0.latestSeq == 3 }, timeout: 5)
        // the gateway restarted while the socket was down: a new epoch on the next ready (M0: the ring reset is silent)
        script.epoch = "fixture-epoch-b"
        gateway.script.hello = [.text(ready("fixture-epoch-b"))]
        script.resumeMessages.append(["role": "assistant", "row_id": 5, "text": "after the restart", "timestamp": 1_700_000_002])
        gateway.enqueue([.drop])
        let restarted = await states.collect(until: { $0.phase == .live && $0.epoch == "fixture-epoch-b" && $0.transcript.rows.count == 3 }, timeout: 6)
        let state = try #require(restarted.last)
        #expect(state.epoch == "fixture-epoch-b")
        #expect(script.callCount(GatewayMethods.sessionEventsSince) == 0, "a full re-sync replays nothing from the old ring")
        #expect(state.transcript.rows.map(\.rowId) == [1, 2, 5])
        // and the watermarks are gone: the next reconnect of the same epoch has nothing to replay from
        gateway.enqueue([.drop])
        _ = await states.collect(until: { $0.phase == .live && $0.latestSeq == nil }, timeout: 6)
        #expect(script.callCount(GatewayMethods.sessionEventsSince) == 0, "no watermark, no replay")
        await core.close()
    }
}

/// Spec §4.3: the send paths.
extension SessionCoreTests {
    @Test
    func aSendShowsAtOnceAndConfirmsByRowID() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive)
        script.submit = ["status": "accepted", "user_row_id": 21]
        let entryID = await core.send("hello from the Mac")
        #expect(entryID != nil)
        let confirmed = await states.collect(until: { $0.transcript.row(rowId: 21) != nil }, timeout: 5)
        let state = try #require(confirmed.last)
        let row = try #require(state.transcript.row(rowId: 21))
        #expect(row.text == "hello from the Mac")
        #expect(row.state == .confirmed)
        #expect(state.transcript.rows.filter { $0.text == "hello from the Mac" }.count == 1, "never two copies")
        #expect(state.outbox.isEmpty, "a confirmed send leaves the outbox")
        #expect(script.lastParams(GatewayMethods.promptSubmit)?["text"]?.stringValue == "hello from the Mac")
        await core.close()
    }

    @Test
    func anUnackedSendIsConfirmedByTheTranscript() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive)
        script.submit = nil  // the gateway never answers; the socket is fine
        _ = await core.send("maybe")
        let checking = await states.collect(until: { $0.outbox.first?.state == .checking }, timeout: 5)
        #expect(checking.last?.transcript.rows.first { $0.text == "maybe" }?.state == .checking, "Checking delivery…")
        // Hermes did write it; the next sync sees the row
        script.resumeMessages.append(["role": "user", "row_id": 11, "text": "maybe", "timestamp": nil])
        gateway.enqueue([.drop])
        let decided = await states.collect(until: { $0.phase == .live && $0.transcript.row(rowId: 11) != nil }, timeout: 6)
        let state = try #require(decided.last)
        #expect(state.transcript.row(rowId: 11)?.state == .confirmed)
        #expect(state.transcript.rows.filter { $0.text == "maybe" }.count == 1)
        #expect(state.outbox.isEmpty)
        await core.close()
    }

    @Test
    func anAbsentSendIsNotSentAndCanBeSentAgain() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive)
        script.submit = nil
        _ = await core.send("lost")
        _ = await states.collect(until: { $0.outbox.first?.state == .checking }, timeout: 5)
        gateway.enqueue([.drop])  // the transcript has no such row
        let notSent = await states.collect(until: { $0.phase == .live && $0.outbox.first?.state == .notSent }, timeout: 6)
        let state = try #require(notSent.last)
        #expect(state.transcript.rows.first { $0.text == "lost" }?.state == .notSent, "Not sent · Send again")
        let entryID = try #require(state.outbox.first?.id)
        script.submit = ["status": "accepted", "user_row_id": 31]
        await core.resend(entryID)
        let resent = await states.collect(until: { $0.transcript.row(rowId: 31) != nil }, timeout: 5)
        #expect(resent.last?.transcript.row(rowId: 31)?.text == "lost")
        #expect(resent.last?.outbox.isEmpty == true)
        #expect(script.callCount(GatewayMethods.promptSubmit) == 2)
        await core.close()
    }

    @Test
    func anUnknownDeliveryStaysUnknownUntilCheckedAgainstAWholeTranscript() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive)
        script.submit = nil
        _ = await core.send("partial")
        _ = await states.collect(until: { $0.outbox.first?.state == .checking }, timeout: 5)
        script.resumeOmitted = true  // the next resume cannot prove an absence
        gateway.enqueue([.drop])
        let unknown = await states.collect(until: { $0.phase == .live && $0.outbox.first?.state == .unknown }, timeout: 6)
        #expect(unknown.last?.transcript.rows.first { $0.text == "partial" }?.state == .unknown, "Delivery unknown")
        script.resumeOmitted = false
        await core.checkAgain()
        let decided = await states.collect(until: { $0.outbox.first?.state == .notSent }, timeout: 5)
        #expect(decided.last?.transcript.rows.first { $0.text == "partial" }?.state == .notSent)
        await core.close()
    }

    @Test
    func aParkedSendFlushesWhenTheSocketReturns() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive)
        let owner = core.owner
        await owner.sleep()
        try await Task.sleep(for: .milliseconds(300))
        script.submit = ["status": "accepted", "user_row_id": 41]
        _ = await core.send("while offline")
        let parked = await states.collect(until: { $0.outbox.first?.state == .parked }, timeout: 5)
        #expect(parked.last?.transcript.rows.first { $0.text == "while offline" }?.state == .pending, "the pending row shows at once")
        #expect(script.callCount(GatewayMethods.promptSubmit) == 0, "nothing is tried without a socket")
        await owner.wake()
        let flushed = await states.collect(until: { $0.transcript.row(rowId: 41) != nil }, timeout: 6)
        #expect(flushed.last?.transcript.row(rowId: 41)?.text == "while offline")
        #expect(script.callCount(GatewayMethods.promptSubmit) == 1)
        await core.close()
    }

    @Test
    func aForeignTurnRefetchesTheUserRow() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive)
        // the other device sent a prompt: no event carries its text (F-B)
        script.resumeMessages.append(["role": "user", "row_id": 3, "text": "from the phone", "timestamp": 1_700_000_002])
        script.resumeMessages.append(["role": "assistant", "row_id": 4, "text": "sure", "timestamp": 1_700_000_003])
        // the turn starts: the rows are asked for at once (F-B)
        gateway.enqueue([
            .text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"\#(sessionA)","seq":3,"payload":{"turn_id":"t9"}}}"#),
        ])
        let refetched = await states.collect(until: { $0.transcript.row(rowId: 3) != nil }, timeout: 5)
        let arrived = try #require(refetched.last)
        #expect(arrived.transcript.rows.map(\.rowId) == [1, 2, 3, 4], "the user's row arrived by the refetch: \(arrived.transcript.rows.map(\.rowId))")
        #expect(script.callCount(GatewayMethods.sessionResume) == 2, "the sync's, then the refetch at the start")
        // The turn ends only once that answer is in: the check at its end finds the question and asks for nothing
        // more. Sent together with the start, the end could be handled before the answer was applied, and the check
        // then asks for one more read on purpose (refetchAgain): three, on a slow machine.
        gateway.enqueue([
            .text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"\#(sessionA)","seq":4,"payload":{"text":"sure","offset":0,"segment":0}}}"#),
            .text(completeFrame(seq: 5, text: "sure", user: 3, assistant: 4)),
        ])
        let ended = await states.collect(until: { $0.latestSeq == 5 }, timeout: 5)
        let state = try #require(ended.last)
        #expect(state.transcript.rows.map(\.rowId) == [1, 2, 3, 4], "the user's row arrived by the refetch, the assistant's once: \(state.transcript.rows.map(\.rowId))")
        #expect(script.callCount(GatewayMethods.sessionResume) == 2, "and the end asks for nothing more")
        await core.close()
    }

    @Test
    func theSnapshotIsWrittenForTheNextOpen() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let store = InMemorySessionStore()
        let (core, _) = try makeCore(gateway, store: store)
        await core.open()
        try await Task.sleep(for: .milliseconds(900))
        await core.close()
        let snapshot = try #require(try await store.loadSnapshot())
        #expect(snapshot.sessionId == sessionA)
        #expect(snapshot.transcript.rows.map(\.rowId) == [1, 2])
        #expect(snapshot.epoch == "fixture-epoch-a")
        #expect(snapshot.title == "Fixture chat")
        // the next open shows it at once
        let (again, states) = try makeCore(gateway, store: store)
        await again.open()
        let seen = await states.collect(until: isLive)
        #expect(seen.first?.phase == .cached)
        #expect(seen.first?.transcript.rows.map(\.rowId) == [1, 2])
        await again.close()
    }

    @Test
    func aHaltMakesTheCoreUnavailable() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        gateway.script.upgradeStatus = 401
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        let seen = await states.collect(until: { if case .unavailable = $0.phase { return true }; return false })
        #expect(seen.last?.phase == .unavailable("auth rejected (401)"))
        #expect(script.calls.isEmpty, "no session call without a socket")
        await core.close()
    }
    @Test
    func anApprovalIsAnsweredThroughApprovalRespond() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        let base = gateway.script.rpcHandler
        gateway.script.rpcHandler = { method, params in
            base?(method, params) ?? (method == GatewayMethods.approvalRespond ? ["resolved": 1] : nil)
        }
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive, timeout: 5)
        gateway.push(#"{"jsonrpc":"2.0","id":"srq-approval-1","method":"approval","params":{"session_id":"fixture-session-0001","request_id":"req-1","command":"rm -rf /tmp/karga-fixture-dir"}}"#)
        _ = await states.collect(until: { $0.openRequests.count == 1 }, timeout: 5)
        await core.answerApproval(id: "srq-approval-1", choice: .once)
        // K81: the RPC carries the prompt's own id, not the frame's, so every device hears the cancel
        let frames = gateway.clientFrames.filter { $0.contains(GatewayMethods.approvalRespond) }
        #expect(frames.count == 1)
        #expect(frames.first?.contains(#""request_id":"req-1""#) == true)
        #expect(frames.first?.contains(#""choice":"once""#) == true)
        let seen = await states.collect(until: { $0.openRequests.isEmpty }, timeout: 5)
        #expect(seen.contains { $0.openRequests.isEmpty })
    }

    @Test
    func aClarifyIsAnsweredWithTheResponseFrame() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive, timeout: 5)
        let members = #""request_id":"req-2","questions":[{"qid":"q1","question":"Which file?"}]"#
        gateway.push(#"{"jsonrpc":"2.0","id":"srq-clarify-1","method":"clarify","params":{"session_id":"fixture-session-0001",\#(members)}}"#)
        _ = await states.collect(until: { $0.openRequests.count == 1 }, timeout: 5)
        await core.answerClarify(id: "srq-clarify-1", text: "the first one")
        // the answer is fire-and-forget: the gateway records it when it receives it, a moment later
        var frames: [String] = []
        for _ in 0..<50 where frames.isEmpty {
            frames = gateway.clientFrames.filter { $0.contains("srq-clarify-1") }
            if frames.isEmpty { try await Task.sleep(for: .milliseconds(100)) }
        }
        #expect(frames.count == 1)
        #expect(frames.first?.contains(#""answers":{"q1":"the first one"}"#) == true)
        let seen = await states.collect(until: { $0.openRequests.isEmpty }, timeout: 5)
        #expect(seen.contains { $0.openRequests.isEmpty })
    }

    @Test
    func aRequestAnsweredOnAnotherDeviceClosesWhenTheTurnMovesOn() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive, timeout: 5)
        gateway.push(#"{"jsonrpc":"2.0","id":"srq-approval-2","method":"approval","params":{"session_id":"fixture-session-0001","request_id":"req-3","command":"ls"}}"#)
        _ = await states.collect(until: { $0.openRequests.count == 1 }, timeout: 5)
        // a session event is not the turn moving on: the card stays
        gateway.push(#"{"jsonrpc":"2.0","method":"event","params":{"type":"session.info","session_id":"fixture-session-0001","seq":8,"payload":{"model":"fixture"}}}"#)
        let afterInfo = await states.collect(until: { $0.latestSeq == 8 }, timeout: 5)
        #expect(afterInfo.first { $0.latestSeq == 8 }?.openRequests.count == 1)
        // the turn's next event means the answer was given elsewhere (H1) or the prompt timed out: the card closes
        gateway.push(startFrame(turn: "turn-after", seq: 9))
        let seen = await states.collect(until: { $0.openRequests.isEmpty }, timeout: 5)
        #expect(seen.contains { $0.openRequests.isEmpty })
    }

    private func startFrame(turn: String, session: String = "fixture-session-0001", seq: Int) -> String {
        #"{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"\#(session)","seq":\#(seq),"payload":{"turn_id":"\#(turn)"}}}"#
    }

    @Test
    func aTurnStartedByAnotherDeviceRefetchesTheTranscript() async throws {
        let script = SessionScript()
        let before: JSONValue = ["role": "assistant", "row_id": 1, "text": "before", "timestamp": 1_700_000_000]
        script.resumeMessages = [before]
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        let live = await states.collect(until: { $0.phase == .live }, timeout: 5)
        #expect(live.last?.transcript.rows.count == 1, "live on the cached transcript first")
        // the phone asked; Hermes wrote its row; this device only sees the turn start (F-B)
        script.resumeMessages = [before, ["role": "user", "row_id": 2, "text": "from the phone", "timestamp": 1_700_000_002]]
        gateway.push(startFrame(turn: "turn-foreign", seq: 7))
        let seen = await states.collect(until: { $0.transcript.row(rowId: 2) != nil }, timeout: 5)
        #expect(seen.last?.transcript.row(rowId: 2)?.text == "from the phone", "the other device's question arrived with the refetch")
        #expect(script.calls.filter { $0 == GatewayMethods.sessionResume }.count >= 2, "a second resume fetched it")
    }

    @Test
    func aTurnStartedHereDoesNotRefetch() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, _) = try makeCore(gateway)
        await core.open()
        await core.send("from this Mac")
        gateway.push(startFrame(turn: "turn-own", seq: 7))
        try await Task.sleep(for: .milliseconds(1200))
        #expect(script.calls.filter { $0 == GatewayMethods.sessionResume }.count == 1, "its own turn needs no refetch: it wrote the user's row")
    }
    @Test
    func aQuestionThatRanAheadOfTheStartArrivesByTheTurnsEnd() async throws {
        let script = SessionScript()
        let before: JSONValue = ["role": "assistant", "row_id": 1, "text": "before", "timestamp": 1_700_000_000]
        script.resumeMessages = [before]
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive, timeout: 5)
        // the turn starts, but the answer to the start-time refetch runs ahead of Hermes: no question yet
        gateway.push(startFrame(turn: "turn-late", seq: 7))
        for _ in 0..<40 where script.calls.filter({ $0 == GatewayMethods.sessionResume }).count < 2 {
            try await Task.sleep(for: .milliseconds(100))
        }
        #expect(await core.state.transcript.row(rowId: 2) == nil, "the start-time answer had no question")
        // Hermes has written the row by the time the turn ends; the completion names no row ids
        script.resumeMessages = [before, ["role": "user", "row_id": 2, "text": "from the phone", "timestamp": 1_700_000_002]]
        let complete: JSONValue = ["turn_id": "turn-late", "text": "Rome", "status": "completed"]
        gateway.push(#"{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"fixture-session-0001","seq":8,"payload":\#(complete.text)}}"#)
        let ended = await states.collect(until: { $0.transcript.row(rowId: 2) != nil }, timeout: 5)
        #expect(ended.last?.transcript.row(rowId: 2)?.text == "from the phone", "the completion fetched the question")
        #expect(ended.last?.transcript.inflight == nil, "and the turn is over")
    }
    @Test
    func aRefetchWaitsOutHermesSettling() async throws {
        let script = SessionScript()
        let before: JSONValue = ["role": "assistant", "row_id": 1, "text": "before", "timestamp": 1_700_000_000]
        script.resumeMessages = [before]
        let gateway = makeGateway(script)
        // the open's resume succeeds; the refetch's first two attempts meet Hermes' 4007, the third is answered
        let misses = ResumeMisses(failFrom: 2, through: 3)
        gateway.script.rpcError = { method, _ in method == GatewayMethods.sessionResume ? misses.next() : nil }
        try gateway.start()
        defer { gateway.stop() }
        var config = SessionCore.Config()
        config.refetchRetryDelays = [0.05, 0.1]
        let (core, states) = try makeCore(gateway, config: config)
        await core.open()
        _ = await states.collect(until: isLive, timeout: 5)
        script.resumeMessages = [before, ["role": "user", "row_id": 2, "text": "from the phone", "timestamp": 1_700_000_002]]
        gateway.push(startFrame(turn: "turn-settling", seq: 7))
        let seen = await states.collect(until: { $0.transcript.row(rowId: 2) != nil }, timeout: 5)
        #expect(seen.last?.transcript.row(rowId: 2)?.text == "from the phone", "the retry brought the question")
        // the fake's method log holds only the calls that reached the result handler: the two misses did not
        #expect(script.callCount(GatewayMethods.sessionResume) == 2, "the open's resume and the retry's third attempt")
        #expect(misses.seen == 4, "the open, then three attempts")
        #expect(await core.state.lastError?.contains("refetch failed") != true, "a settling miss is not an error")
    }
    @Test
    func aRefetchResumesWithTheStoredHandleNotTheRuntimeId() async throws {
        let script = SessionScript()
        script.runtimeSessionId = "fixture-runtime-0001"
        let before: JSONValue = ["role": "assistant", "row_id": 1, "text": "before", "timestamp": 1_700_000_000]
        script.resumeMessages = [before]
        let gateway = makeGateway(script)
        // the gateway knows the listing's id only: asked for the runtime id, it answers "session not found"
        gateway.script.rpcError = { method, params in
            guard method == GatewayMethods.sessionResume, params["session_id"]?.stringValue == "fixture-runtime-0001" else { return nil }
            return (4007, "session not found")
        }
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        let live = await states.collect(until: isLive, timeout: 5)
        #expect(live.last?.sessionId == "fixture-runtime-0001", "events and submits carry the runtime id")
        script.resumeMessages = [before, ["role": "user", "row_id": 2, "text": "from the phone", "timestamp": 1_700_000_002]]
        gateway.push(startFrame(turn: "turn-handle", session: "fixture-runtime-0001", seq: 7))
        let seen = await states.collect(until: { $0.transcript.row(rowId: 2) != nil }, timeout: 5)
        #expect(seen.last?.transcript.row(rowId: 2)?.text == "from the phone", "the refetch asked with the handle")
        #expect(script.lastParams(GatewayMethods.sessionResume)?["session_id"]?.stringValue == "fixture-session-0001")
        #expect(script.callCount(GatewayMethods.sessionResume) == 2, "the open and the refetch: no retry was needed")
    }
}

/// Which `session.resume` calls fail with Hermes' 4007, counted across the run (thread-safe: the gateway answers on its queue).
private final class ResumeMisses: @unchecked Sendable {
    private let lock = NSLock()
    private var calls = 0
    private let from: Int
    private let through: Int

    init(failFrom: Int, through: Int) {
        from = failFrom
        self.through = through
    }

    func next() -> (code: Int, message: String)? {
        lock.lock()
        defer { lock.unlock() }
        calls += 1
        return (from...through).contains(calls) ? (4007, "session not found") : nil
    }

    var seen: Int {
        lock.lock()
        defer { lock.unlock() }
        return calls
    }
}

/// M2.0, R1: whose turn starts is what `prompt.submit` answered, not a clock.
extension SessionCoreTests {
    private func startFrame(_ turn: String, seq: Int64) -> String {
        #"{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"\#(sessionA)","seq":\#(seq),"payload":{"turn_id":"\#(turn)"}}}"#
    }

    private func deltaFrame(_ text: String, offset: Int64, seq: Int64) -> String {
        #"{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"\#(sessionA)","seq":\#(seq),"payload":{"text":"\#(text)","offset":\#(offset),"segment":0}}}"#
    }

    private func row(_ rowId: Int64, _ role: String, _ text: String, at timestamp: Int64) -> JSONValue {
        ["role": .string(role), "row_id": .int(rowId), "text": .string(text), "timestamp": .int(timestamp)]
    }

    private var runningTurn: JSONValue { ["user": "the phone's question", "assistant": "", "streaming": true, "status": "running"] }

    @Test
    func anotherDevicesTurnRightAfterTheMacsOwnIsFetchedAtItsStart() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive)
        // the Mac's own send: the ack says streaming, so the next start is its own, and nothing is fetched for it
        script.submit = ["status": "streaming", "user_row_id": 21]
        _ = await core.send("mine")
        _ = await states.collect(until: { $0.transcript.row(rowId: 21) != nil }, timeout: 5)
        let resumes = script.callCount(GatewayMethods.sessionResume)
        gateway.enqueue([
            .text(startFrame("t1", seq: 3)),
            .text(deltaFrame("ok", offset: 0, seq: 4)),
            .text(completeFrame(seq: 5, text: "ok", user: 21, assistant: 22)),
        ])
        _ = await states.collect(until: { $0.transcript.row(rowId: 22) != nil }, timeout: 5)
        #expect(script.callCount(GatewayMethods.sessionResume) == resumes, "the Mac's own turn fetches nothing")
        // the phone asks within the skew of the Mac's send: another device's turn, fetched as it starts (C03's bound)
        script.resumeMessages.append(row(21, "user", "mine", at: 1_700_000_003))
        script.resumeMessages.append(row(22, "assistant", "ok", at: 1_700_000_004))
        script.resumeMessages.append(row(23, "user", "the phone's question", at: 1_700_000_005))
        script.resumeInflight = runningTurn
        gateway.enqueue([.text(startFrame("t2", seq: 6))])
        let fetched = await states.collect(until: { $0.transcript.row(rowId: 23) != nil }, timeout: 5)
        #expect(fetched.last?.transcript.row(rowId: 23)?.text == "the phone's question", "the question is there while the turn runs")
        #expect(script.callCount(GatewayMethods.sessionResume) == resumes + 1, "F-B at the start")
        await core.close()
    }

    @Test
    func aQueuedPromptBehindAnotherDevicesTurnIsDecidedByTheRows() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive)
        // the Mac's prompt is queued behind a turn the phone runs: the ack says queued, and there is no row yet
        script.submit = ["status": "queued"]
        _ = await core.send("and me?")
        _ = await states.collect(until: { $0.outbox.first?.state == .checking }, timeout: 5)
        let resumes = script.callCount(GatewayMethods.sessionResume)
        script.resumeInflight = runningTurn
        gateway.enqueue([.text(startFrame("t2", seq: 3))])
        // in doubt, one resume says whose turn it is — the phone's — and fetches the rows either way
        let decided = await states.collect(until: { $0.transcript.inflight?.user == "the phone's question" }, timeout: 5)
        #expect(decided.last?.transcript.inflight?.user == "the phone's question")
        #expect(script.callCount(GatewayMethods.sessionResume) == resumes + 1, "one resume decides and fetches")
        await core.close()
    }

    @Test
    func aQueuedPromptThatTheRowsNameAsTheRunningTurnIsTheMacsOwn() async throws {
        let script = SessionScript()
        let gateway = makeGateway(script)
        try gateway.start()
        defer { gateway.stop() }
        let (core, states) = try makeCore(gateway)
        await core.open()
        _ = await states.collect(until: isLive)
        script.submit = ["status": "queued"]
        _ = await core.send("mine, queued")
        _ = await states.collect(until: { $0.outbox.first?.state == .checking }, timeout: 5)
        script.resumeInflight = ["user": "mine, queued", "assistant": "", "streaming": true, "status": "running"]
        script.resumeMessages.append(row(21, "user", "mine, queued", at: 1_700_000_003))
        gateway.enqueue([.text(startFrame("t3", seq: 3))])
        let decided = await states.collect(until: { $0.transcript.inflight?.user == "mine, queued" }, timeout: 5)
        #expect(decided.last?.transcript.row(rowId: 21) != nil, "the user's row came with the resume")
        // and the end of that turn fetches nothing more: the start's resume said it is the Mac's own
        let resumes = script.callCount(GatewayMethods.sessionResume)
        script.resumeInflight = nil
        script.resumeMessages.append(row(22, "assistant", "queued answer", at: 1_700_000_004))
        gateway.enqueue([.text(completeFrame(seq: 5, text: "queued answer", user: 21, assistant: 22))])
        _ = await states.collect(until: { $0.transcript.row(rowId: 22) != nil }, timeout: 5)
        #expect(script.callCount(GatewayMethods.sessionResume) == resumes, "an own turn owes nothing at its end")
        await core.close()
    }
}
