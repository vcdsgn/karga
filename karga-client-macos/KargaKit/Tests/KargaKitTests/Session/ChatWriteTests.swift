import Foundation
import Testing

@testable import KargaKit

/// Rename, pin, branch and delete (BL-82), on Hermes 1.0's wire and on an older gateway's.
struct ChatWriteTests {
    /// A server with one chat besides the open one; each write is answered as the test says.
    private final class Server: @unchecked Sendable {
        private let lock = NSLock()
        private var seen: [(method: String, params: JSONValue)] = []
        private var refusals: [JSONValue] = []
        private var silent = false

        func refuse(_ reasons: [JSONValue]) { lock.withLock { refusals = reasons } }
        func keepSilent(_ value: Bool) { lock.withLock { silent = value } }
        func sent(_ method: String) -> [JSONValue] { lock.withLock { seen.filter { $0.method == method }.map(\.params) } }

        /// A refusal's data, taken once per write.
        private var pending: JSONValue?
        func refusal(_ method: String, _ params: JSONValue) -> (code: Int, message: String)? {
            lock.withLock {
                guard [GatewayMethods.sessionMutate, GatewayMethods.sessionDelete].contains(method), !refusals.isEmpty else { return nil }
                seen.append((method, params))
                pending = refusals.removeFirst()
                return (Int(pending?["code"]?.intValue ?? 4000), "refused")
            }
        }
        func data() -> JSONValue? { lock.withLock { pending } }

        func answer(_ method: String, _ params: JSONValue) -> JSONValue? {
            lock.withLock {
                seen.append((method, params))
                let id = params["session_id"] ?? "open"
                switch method {
                case GatewayMethods.sessionMostRecent: return ["session_id": "open", "source": "karga", "title": "Open"]
                case GatewayMethods.sessionList:
                    return ["sessions": [["id": "open", "session_id": "open", "source": "karga", "title": "Open", "last_active_at": 2],
                                         ["id": "other", "session_id": "other", "source": "karga", "title": "Other", "last_active_at": 1]]]
                case GatewayMethods.sessionResume:
                    return ["session_id": id, "stored_session_id": id, "revision": 7, "execution_generation": 3, "running": false, "messages": [], "open_requests": []]
                case GatewayMethods.sessionEventsSince: return ["count": 0, "epoch": "e", "latest_seq": 0, "truncated": false, "events": []]
                case GatewayMethods.sessionTitle: return ["title": params["title"] ?? .null]
                case GatewayMethods.sessionDelete: return ["deleted": id]
                case GatewayMethods.sessionMutate:
                    if silent { return nil }
                    var out: JSONValue = ["session_id": id, "operation": params["operation"] ?? .null, "revision": 8]
                    out["deleted_ids"] = [id]
                    out["branched_session_id"] = "child"
                    return out
                default: return nil
                }
            }
        }
    }

    private func open(_ server: Server, authority: Bool = true) async throws -> (SessionCore, FakeGateway) {
        let gateway = FakeGateway()
        gateway.script.hello = [.text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"e","session_authority":\#(authority)}}}"#)]
        gateway.script.rpcHandler = { server.answer($0, $1) }
        gateway.script.rpcError = { server.refusal($0, $1) }
        gateway.script.rpcErrorData = { _, _ in server.data() }
        try gateway.start()
        let key = try SoftwareDeviceKey(rawRepresentation: Fixtures.sha256("karga-chat-fixture-v1 device"))
        let fetcher = URLSessionChallengeFetcher()
        let owner = ConnectionOwner(key: key, fetcher: fetcher, factory: { WebSocketTransport(server: $0, key: key, fetcher: fetcher) })
        var config = SessionCore.Config()
        config.rpcTimeout = 0.5
        let core = SessionCore(server: gateway.address, owner: owner, store: InMemorySessionStore(), config: config)
        let states = StreamTap(core.states)
        await core.open()
        _ = await states.collect(until: { $0.phase == .live })
        return (core, gateway)
    }

    @Test
    func everyWriteGoesBehindTheChatsRevision() async throws {
        let server = Server()
        let (core, gateway) = try await open(server)
        defer { gateway.stop() }
        #expect(await core.write(.rename("New"), to: "other") == .done(title: "New"))
        #expect(await core.write(.pin(true), to: "other") == .done())
        #expect(await core.write(.branch, to: "other") == .done(branch: "child"))
        #expect(await core.write(.delete, to: "other") == .done())
        let sent = server.sent(GatewayMethods.sessionMutate)
        #expect(sent.map { $0["operation"]?.stringValue } == ["rename", "sidebar", "branch", "delete"])
        #expect(sent.allSatisfy { $0["expected_revision"] == 7 })
        #expect(sent.map { $0["expected_generation"]?.intValue } == [nil, nil, 3, 3], "the generation where Hermes asks it")
        #expect(sent[1]["payload"] == ["pinned": true])
        #expect(await core.currentState.chatId == "open", "another chat's end leaves the window alone")
    }

    @Test
    func aRefusalWithNewerFencesIsTriedOnceMore() async throws {
        let server = Server()
        let (core, gateway) = try await open(server)
        defer { gateway.stop() }
        let conflict: JSONValue = ["reason": "revision_conflict", "revision": 9, "execution_generation": 4]
        server.refuse([conflict])
        #expect(await core.write(.delete, to: "other") == .done())
        let sent = server.sent(GatewayMethods.sessionMutate)
        #expect(sent.map { $0["expected_revision"]?.intValue } == [7, 9])
        #expect(sent[0]["request_id"] != sent[1]["request_id"])
        server.refuse([conflict, conflict, conflict])
        #expect(await core.write(.pin(true), to: "other") == .refused, "once, not for ever")
    }

    @Test
    func aRunningChatIsBusyAndAMissingOneIsDeleted() async throws {
        let server = Server()
        let (core, gateway) = try await open(server)
        defer { gateway.stop() }
        server.refuse([["reason": "session_busy"]])
        #expect(await core.write(.delete, to: "other") == .busy)
        server.refuse([["reason": "not_found"]])
        #expect(await core.write(.delete, to: "other") == .done())
    }

    @Test
    func aBranchWhoseAnswerWasLostIsNotMadeTwice() async throws {
        let server = Server()
        let (core, gateway) = try await open(server)
        defer { gateway.stop() }
        server.keepSilent(true)
        #expect(await core.write(.branch, to: "other") == .unconfirmed)
        server.keepSilent(false)
        #expect(await core.write(.branch, to: "other") == .done(branch: "child"))
        let sent = server.sent(GatewayMethods.sessionMutate)
        #expect(sent.count == 2)
        #expect(sent[0] == sent[1], "word for word: the server answers a repeat from its receipt")
        _ = await core.write(.branch, to: "other")
        #expect(server.sent(GatewayMethods.sessionMutate).last != sent[0], "a new branch is a new write")
    }

    @Test
    func theOpenChatDeletedLeavesAnEmptyOne() async throws {
        let server = Server()
        let (core, gateway) = try await open(server)
        defer { gateway.stop() }
        #expect(await core.write(.delete, to: "open") == .done())
        let state = await core.currentState
        #expect(state.isNewChat)
        #expect(state.chatId == nil)
    }

    @Test
    func anOlderGatewayRenamesAndDeletesByItsVerbs() async throws {
        let server = Server()
        let (core, gateway) = try await open(server, authority: false)
        defer { gateway.stop() }
        #expect(await core.write(.rename("New"), to: "other") == .done(title: "New"))
        #expect(await core.write(.pin(true), to: "other") == .unsupported)
        #expect(await core.write(.delete, to: "other") == .done())
        #expect(server.sent(GatewayMethods.sessionMutate).isEmpty)
        #expect(await !core.pinsAndBranches)
    }

    @Test
    func aPinnedChatStandsOnceUnderPinned() throws {
        let rows = try JSONDecoder().decode([SessionListRow].self, from: Data(#"[{"id":"a","title":"A","last_active_at":1},{"id":"b","title":"B","pinned":true,"last_active_at":2}]"#.utf8))
        let sections = ChatSection.sections(of: rows)
        #expect(sections.map(\.day) == [.pinned, .older])
        #expect(sections.map { $0.chats.map(\.id) } == [["b"], ["a"]])
    }

    @Test
    func everyFailureHasASentence() {
        for write in [ChatWrite.rename("x"), .pin(true), .branch, .delete] {
            for result in [ChatWriteResult.busy, .refused, .unsupported, .unconfirmed] { #expect(AppModel.sentence(write, result)?.isEmpty == false) }
        }
    }
}
