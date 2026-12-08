import Foundation
import Testing

@testable import KargaKit

/// The five frames Android's own `ContractFixturesTest.kt` runs (its `src/test/resources/contract/`), read in
/// place from the checkout: the same cases, the same assertions, so the two clients agree on every envelope.
struct AndroidContractFrameTests {
    @Test
    func gatewayReadyRealCaptureRoundTrips() throws {
        let frame = try roundTrip(try Fixtures.androidContractResource("gateway_ready"))
        let event = try #require(frame.event)
        #expect(event.method == "event")
        #expect(event.params.type == GatewayEvents.gatewayReady)

        let ready = try event.params.payload(as: GatewayReadyPayload.self)
        #expect(ready.changeEvents == true, "change_events capability is on")
        #expect(ready.heartbeat == true, "heartbeat is on")
        #expect(!ready.replayEpoch.isEmpty, "replay epoch present")
        #expect(ready.skin?["colors"]?.objectValue?.isEmpty == false, "skin resolved (non-empty colors)")

        // payload model round-trip: parse, encode, parse, equal
        let reparsed = try JSONValue.encoding(ready).decoding(as: GatewayReadyPayload.self)
        #expect(ready == reparsed)
    }

    @Test
    func pingResponseRealCaptureDecodesAndCorrelates() throws {
        let frame = try roundTrip(try Fixtures.androidContractResource("ping_response"))
        let response = try #require(frame.response)
        #expect(response.error == nil)
        #expect(GatewayWire.respondsTo(response, id: 1), "id 1 correlation")
        #expect(try response.result(as: PingResult.self) == PingResult(pong: true))
    }

    @Test
    func capabilitiesResponseRealCaptureListsTheServerRequests() throws {
        let frame = try roundTrip(try Fixtures.androidContractResource("capabilities_response"))
        let capabilities = try #require(frame.response).result(as: ClientCapabilitiesResult.self)
        #expect(capabilities.serverRequests.contains("approval"), "approval in server request list")
        #expect(capabilities.serverRequests.contains("clarify"), "clarify in server request list")
    }

    @Test
    func messageDeltaRoundTrips() throws {
        let frame = try roundTrip(try Fixtures.androidContractResource("message_delta"))
        let event = try #require(frame.event)
        #expect(event.params.type == GatewayEvents.messageDelta)
        #expect(event.params.sessionId == "s-7f3a2bc41d")
        #expect(event.params.seq == 42)

        let delta = try event.params.payload(as: StreamDeltaPayload.self)
        #expect(delta.text == "Here is the status you asked for:")
        #expect(delta.rendered == nil)
        let reparsed = try JSONValue.encoding(delta).decoding(as: StreamDeltaPayload.self)
        #expect(delta == reparsed)
    }

    @Test
    func approvalRequestDecodesAndItsTypedAnswerCarriesTheSrqID() throws {
        let frame = try roundTrip(try Fixtures.androidContractResource("approval_request"))
        let request = try #require(frame.serverRequest)
        #expect(request.method == ServerRequestMethods.approval)
        #expect(request.id.hasPrefix("srq-"), "srq id shape")

        let approval = try request.params.decoding(as: ApprovalRequestParams.self)
        #expect(approval.sessionId == "s-7f3a2bc41d")
        #expect(approval.requestId == "apr-4e719c")
        #expect(approval.command == "rm -rf /tmp/karga-build-cache")
        #expect(approval.choices == [.once, .session, .always, .deny])

        // answer it: a plain response frame carrying the srq id (framing kind 3)
        let answerText = GatewayWire.response(id: .string(request.id), result: try JSONValue.encoding(ApprovalResult(choice: .once)))
        let answer = try #require(GatewayWire.decode(answerText).response)
        #expect(GatewayWire.srqID(answer) == request.id)
        let again = try #require(GatewayWire.decode(try GatewayWire.encode(.response(answer))).response)
        #expect(answer == again)
    }

    @Test
    func builtRequestsMatchTheFramingContract() throws {
        let ping = GatewayWire.request(id: 7, method: GatewayMethods.ping)
        #expect(ping.contains("\"method\":\"ping\""))
        #expect(ping.contains("\"id\":7"))
        #expect(ping.contains("\"jsonrpc\":\"2.0\""))
        #expect(GatewayMethods.ping == "ping", "the wire method is ping, not gateway.ping")

        let submit = GatewayWire.request(id: 8, method: GatewayMethods.promptSubmit, params: PromptSubmitParams(sessionId: "s-7f3a2bc41d", text: "hello"))
        #expect(submit.contains("\"method\":\"prompt.submit\""))
        #expect(submit.contains("\"session_id\":\"s-7f3a2bc41d\""))
        #expect(submit.contains("\"text\":\"hello\""))
        #expect(!submit.contains("queued"), "queued omitted when nil")

        let respond = GatewayWire.request(id: 9, method: GatewayMethods.approvalRespond, params: ApprovalRespondParams(sessionId: "s-7f3a2bc41d", requestId: "apr-4e719c", choice: .always))
        #expect(respond.contains("\"method\":\"approval.respond\""))
        #expect(respond.contains("\"choice\":\"always\""))

        let capabilities = GatewayWire.request(id: 10, method: GatewayMethods.clientCapabilities, params: ClientCapabilitiesParams())
        #expect(capabilities.contains("\"server_requests\":true"))
    }
}
