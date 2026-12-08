import Foundation
import Testing

@testable import KargaKit

/// The Mac twin of Android's `WireContractSnakeCaseTest.kt`: a request's params carry exactly the schema's
/// snake_case names, present-when-set only; and, beyond Android's five cases, every wire type the contract
/// encodes spells its keys in snake_case.
struct WireSnakeCaseTests {
    private func paramsKeys(of wire: String) throws -> Set<String> {
        let params = try #require(JSONValue.parseLenient(wire)?["params"], "no params in \(wire)")
        return Set(try #require(params.objectValue).keys)
    }

    @Test
    func sessionCreateParamsCarrySourceAndProfileOnTheWire() throws {
        let wire = GatewayWire.request(id: 15, method: GatewayMethods.sessionCreate, params: SessionCreateParams(source: "karga", profile: "default"))
        #expect(try paramsKeys(of: wire) == ["source", "profile"])
        #expect(JSONValue.parseLenient(wire)?["params"]?["profile"]?.stringValue == "default", "profile value rides the wire verbatim")
        // what the Mac sends (M1-start.md §2): source only; the server sets the profile whatever a client sends (K68)
        let bare = GatewayWire.request(id: 15, method: GatewayMethods.sessionCreate, params: SessionCreateParams())
        #expect(try paramsKeys(of: bare) == ["source"])
    }

    @Test
    func promptSubmitParamsCarryExactlyTheOpenRPCKeys() throws {
        let wire = GatewayWire.request(id: 7, method: GatewayMethods.promptSubmit, params: PromptSubmitParams(sessionId: "s1", text: "hello", queued: true))
        #expect(try paramsKeys(of: wire) == ["session_id", "text", "queued"], "emitted keys must be the snake_case schema names, present-when-set only")
        let quiet = GatewayWire.request(id: 8, method: GatewayMethods.promptSubmit, params: PromptSubmitParams(sessionId: "s1", text: "x"))
        #expect(try paramsKeys(of: quiet) == ["session_id", "text"], "unset optionals stay off the wire")
    }

    @Test
    func clientCapabilitiesParamsAreExactlyServerRequests() throws {
        #expect(try paramsKeys(of: GatewayWire.request(id: 9, method: GatewayMethods.clientCapabilities, params: ClientCapabilitiesParams())) == ["server_requests"])
    }

    @Test
    func sessionEventsSinceParamsCarryLastSeenAndSessionID() throws {
        let wire = GatewayWire.request(id: 10, method: GatewayMethods.sessionEventsSince, params: SessionEventsSinceParams(sessionId: "s1", lastSeen: 42))
        #expect(try paramsKeys(of: wire) == ["session_id", "last_seen"])
    }

    @Test
    func approvalRespondParamsCarryTheSnakeCaseKeys() throws {
        let wire = GatewayWire.request(id: 11, method: GatewayMethods.approvalRespond, params: ApprovalRespondParams(sessionId: "s1", requestId: "r", choice: .once, all: false))
        #expect(try paramsKeys(of: wire) == ["session_id", "request_id", "choice", "all"])
    }

    @Test
    func everyWireKeyIsSnakeCase() throws {
        let samples = try ProbeShapes.encodedSamples() + parameterSamples()
        #expect(samples.count > 50)
        for (type, json) in samples {
            let keys = allKeys(of: json)
            #expect(!keys.isEmpty, "\(type): nothing was encoded")
            for key in keys {
                #expect(isSnakeCase(key), "\(type): key \(key) is not snake_case")
            }
        }
    }

    private func parameterSamples() throws -> [(type: String, json: JSONValue)] {
        try [
            ("SessionCreateParams", .encoding(SessionCreateParams(profile: "default", idempotencyKey: "k", title: "t"))),
            ("PromptSubmitParams", .encoding(PromptSubmitParams(sessionId: "s", text: "t", queued: true))),
            ("ClientCapabilitiesParams", .encoding(ClientCapabilitiesParams())),
            ("SessionResumeParams", .encoding(SessionResumeParams(sessionId: "s"))),
            ("SessionListParams", .encoding(SessionListParams(limit: 50, includeHidden: false, title: "t"))),
            ("SessionEventsSinceParams", .encoding(SessionEventsSinceParams(sessionId: "s", lastSeen: 1, replayEpoch: "e"))),
            ("SessionInterruptParams", .encoding(SessionInterruptParams(sessionId: "s"))),
            ("SessionTitleParams", .encoding(SessionTitleParams(sessionId: "s", title: "t"))),
            ("SessionCloseParams", .encoding(SessionCloseParams(sessionId: "s"))),
            ("SessionDeleteParams", .encoding(SessionDeleteParams(sessionId: "s"))),
            ("ApprovalRespondParams", .encoding(ApprovalRespondParams(sessionId: "s", requestId: "r", choice: .deny, all: true))),
            ("RequestAnswerParams", .encoding(RequestAnswerParams(id: "srq-x", result: ["v": 1], profile: "p"))),
            ("ClarifyLockParams", .encoding(ClarifyLockParams(requestId: "r", questionId: "q", answer: "a", sessionId: "s"))),
            ("ConfigSetParams", .encoding(ConfigSetParams(key: "reasoning", value: "low", sessionId: "s"))),
        ]
    }

    private func isSnakeCase(_ key: String) -> Bool {
        !key.isEmpty && key.allSatisfy { $0.isLowercase || $0.isNumber || $0 == "_" }
    }

    private func allKeys(of json: JSONValue) -> [String] {
        switch json {
        case .object(let fields):
            return fields.keys.sorted() + fields.values.flatMap { allKeys(of: $0) }
        case .array(let items):
            return items.flatMap { allKeys(of: $0) }
        default:
            return []
        }
    }
}
