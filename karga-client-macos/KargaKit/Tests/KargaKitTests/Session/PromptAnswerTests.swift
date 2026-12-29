import Foundation
import Testing

@testable import KargaKit

/// Every request can be answered, and a card that goes says why (BL-81).
struct PromptAnswerTests {
    private let chat = "fixture-session-0001"

    private func open() async throws -> (SessionCore, FakeGateway, StreamTap<SessionState>) {
        let script = SessionScript()
        let gateway = FakeGateway()
        gateway.script.hello = [.text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"fixture-epoch-a"}}}"#)]
        gateway.script.rpcHandler = { method, params in method == "approval.respond" ? ["resolved": 0] : script.handler(method, params) }
        try gateway.start()
        let key = try SoftwareDeviceKey(rawRepresentation: Fixtures.sha256("karga-chat-fixture-v1 device"))
        let fetcher = URLSessionChallengeFetcher()
        let owner = ConnectionOwner(key: key, fetcher: fetcher, factory: { WebSocketTransport(server: $0, key: key, fetcher: fetcher) })
        let core = SessionCore(server: gateway.address, owner: owner, store: InMemorySessionStore())
        let states = StreamTap(core.states)
        await core.open()
        _ = await states.collect(until: { $0.phase == .live })
        return (core, gateway, states)
    }

    private func ask(_ gateway: FakeGateway, _ states: StreamTap<SessionState>, id: String, method: String, _ params: JSONValue) async {
        var params = params
        params["session_id"] = .string(chat)
        gateway.push(#"{"jsonrpc":"2.0","id":"\#(id)","method":"\#(method)","params":\#(params.text)}"#)
        _ = await states.collect(until: { $0.openRequests.contains { $0.id == id } })
    }

    private func answer(_ gateway: FakeGateway, to id: String) async -> JSONValue? {
        for _ in 0..<40 {
            if let frame = gateway.clientFrames.lazy.compactMap(JSONValue.parseLenient).first(where: { $0["id"]?.stringValue == id }) { return frame }
            try? await Task.sleep(for: .milliseconds(25))
        }
        return nil
    }

    @Test
    func aSetOfQuestionsGoesBackWholeAndASkipIsANullAnswer() async throws {
        let (core, gateway, states) = try await open()
        defer { gateway.stop() }
        let set: JSONValue = ["questions": [["qid": "a", "question": "One?"], ["qid": "b", "question": "Two?"]]]
        await ask(gateway, states, id: "srq-1", method: "clarify", set)
        #expect(await core.answerClarify(id: "srq-1", answers: ["a": "yes", "b": ""]))
        #expect(await answer(gateway, to: "srq-1")?["result"] == ["answers": ["a": "yes", "b": ""]])
        #expect(await core.currentState.openRequests.isEmpty)
        await ask(gateway, states, id: "srq-2", method: "clarify", set)
        #expect(await core.answerClarify(id: "srq-2", answers: nil))
        #expect(await answer(gateway, to: "srq-2")?["result"] == ["answers": nil])
    }

    @Test(arguments: ["secret", "sudo", "vault.code", "vault.unlock_prompt"])
    func aMaskedValueGoesToTheServerAndIsKeptNowhere(_ method: String) async throws {
        let (core, gateway, states) = try await open()
        defer { gateway.stop() }
        await ask(gateway, states, id: "srq-1", method: method, ["env_var": "TOKEN"])
        #expect(await core.answerValue(id: "srq-1", value: "hunter2"))
        #expect(await answer(gateway, to: "srq-1")?["result"] == ["value": "hunter2"])
        let state = await core.currentState
        #expect(state.openRequests.isEmpty)
        #expect(!String(describing: state).contains("hunter2"))
    }

    @Test
    func aRequestThisBuildDoesNotKnowIsRefusedNotLeftWaiting() async throws {
        let (core, gateway, states) = try await open()
        defer { gateway.stop() }
        await ask(gateway, states, id: "srq-1", method: "theme.pick", [:])
        #expect(await core.declineUnsupported(id: "srq-1"))
        #expect(await answer(gateway, to: "srq-1")?["error"]?["code"] == -32601)
    }

    @Test
    func aCardThatWasAnsweredElsewhereSaysSo() async throws {
        let (core, gateway, states) = try await open()
        defer { gateway.stop() }
        await ask(gateway, states, id: "srq-1", method: "approval", ["request_id": "r1", "command": "ls"])
        #expect(await core.answerApproval(id: "srq-1", choice: .once), "Hermes says nothing was resolved: another answer came first")
        #expect(await core.currentState.settledNote == "Answered on another device.")

        for (reason, note) in [("resolved", "Answered on another device."), ("timeout", "The request timed out.")] {
            await ask(gateway, states, id: "srq-\(reason)", method: "approval", ["request_id": "r2", "command": "ls"])
            #expect(await core.currentState.settledNote == nil, "a new card clears the line")
            gateway.push(#"{"jsonrpc":"2.0","method":"event","params":{"type":"request.cancel","session_id":"\#(chat)","payload":{"id":"srq-\#(reason)","reason":"\#(reason)"}}}"#)
            let gone = await states.collect(until: { $0.openRequests.isEmpty && $0.settledNote != nil })
            #expect(gone.last?.settledNote == note)
        }
    }
}
