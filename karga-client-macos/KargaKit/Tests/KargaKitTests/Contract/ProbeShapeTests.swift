import Foundation
import Testing

@testable import KargaKit

/// The shapes M0 saw live, synthesised (`Support/ProbeShapes.swift`): the mid-turn resume and its splice offset,
/// the restart's empty ring, a contiguous replay, `message.complete` with and without persisted rows, the
/// approval request as the gateway wrote it, and every call's result (M1-start.md §4, "Add cases from the probe
/// logs").
struct ProbeShapeTests {
    @Test
    func resumeMidTurnCarriesTheInflightTurn() throws {
        let resume = try ProbeShapes.resumeMidTurn.decoding(as: SessionResumeResult.self)
        #expect(resume.sessionId == ProbeShapes.runtimeID, "the runtime id is what live methods take")
        #expect(resume.resumed == ProbeShapes.storedID, "the stored id is what was resumed")
        #expect(resume.running == true)
        #expect(resume.status == .working)
        #expect(resume.messages.count == 1, "the user row is persisted, the assistant row is not yet")
        #expect(resume.messages.first?.rowId == 39)
        #expect(resume.inflight?.streaming == true)
        #expect(resume.inflight?.assistantText.count == 130)
        #expect(resume.openRequests.isEmpty)
        #expect(resume.info?.model == ProbeShapes.model)
        #expect(resume.info?.approvalMode == "smart")
    }

    @Test
    func theFirstLiveDeltaSplicesAtTheInflightLength() throws {
        let resume = try ProbeShapes.resumeMidTurn.decoding(as: SessionResumeResult.self)
        let delta = try ProbeShapes.eventPayload(ProbeShapes.spliceDelta, as: StreamDeltaPayload.self)
        #expect(delta.offset == Int64(resume.inflight?.assistantText.count ?? -1), "offset == len(inflight.assistant)")
        #expect(delta.turnId == ProbeShapes.turnID)
        #expect(delta.segment == 0)
    }

    @Test
    func resumeAtRestKeepsTheServerOrderAndTheToolRowWithoutARowID() throws {
        let resume = try ProbeShapes.resumeAtRest.decoding(as: SessionResumeResult.self)
        #expect(resume.messages.map(\.role) == ["user", "assistant", "tool", "user", "assistant"], "the server's order, never re-sorted")
        let tool = resume.messages[2]
        #expect(tool.isTool)
        #expect(tool.rowId == nil, "tool rows have row_id: null")
        #expect(tool.name == "terminal")
        #expect(tool.args?["command"]?.stringValue == "ls")
        #expect(tool.toolCallId == ProbeShapes.toolID)
        #expect(resume.running == false)
        #expect(resume.inflight == nil)
        #expect(resume.status == .idle)
    }

    @Test
    func eventsSinceAfterARestartIsAnEmptyRingWithANewEpoch() throws {
        let since = try ProbeShapes.sinceAfterRestart.decoding(as: SessionEventsSinceResult.self)
        #expect(since.count == 0)
        #expect(since.latestSeq == 0)
        #expect(since.events.isEmpty)
        #expect(!since.truncated)
        #expect(since.epoch == ProbeShapes.newEpoch, "the only sign of the restart is the epoch")
        #expect(since.openRequests.isEmpty)
    }

    @Test
    func eventsSinceReplayIsContiguousAndReWrapsAsEvents() throws {
        let since = try ProbeShapes.sinceReplay.decoding(as: SessionEventsSinceResult.self)
        #expect(since.count == 16)
        #expect(since.events.count == 16)
        #expect(since.events.compactMap(\.seq) == (172...187).map { Int64($0) }, "contiguous seqs")
        #expect(since.latestSeq == 187)
        #expect(!since.truncated)
        #expect(since.epoch == ProbeShapes.epoch)
        #expect(since.rawEvents.count == 16)

        let frames = since.replayedEvents
        #expect(frames.count == 16)
        #expect(frames.first?.params.seq == 172)
        #expect(try GatewayWire.decode(GatewayWire.encode(.event(frames[0]))) == .event(frames[0]))

        let text = try since.events.map { try $0.payload(as: StreamDeltaPayload.self).text }.joined()
        #expect(text == "5" + String(repeating: "\n5", count: 15))
    }

    @Test
    func truncationAndTheOpenRequestsAreRead() throws {
        let since = try ProbeShapes.sinceTruncated.decoding(as: SessionEventsSinceResult.self)
        #expect(since.truncated)
        #expect(since.latestSeq == 9_000)
        #expect(since.openRequests.map(\.id) == [ProbeShapes.srqID])
        #expect(since.openRequests.first?.method == ServerRequestMethods.approval)
        #expect(since.openRequests.first?.requestID == ProbeShapes.requestID)
    }

    @Test
    func messageCompleteWithAndWithoutPersistedRows() throws {
        let without = try ProbeShapes.eventPayload(ProbeShapes.completeWithoutRows, as: MessageCompletePayload.self)
        #expect(without.persistedTurn == nil)
        #expect(without.flattenedText == "1\n2\n3\nDONE")
        #expect(without.status == .complete)
        #expect(without.usage?.model == ProbeShapes.model)
        #expect(without.usage?.contextMax == 262_144)
        #expect(without.usage?.avgLatencyS == 11)

        let with = try ProbeShapes.eventPayload(ProbeShapes.completeWithRows, as: MessageCompletePayload.self)
        #expect(with.persistedTurn?.rowIds == [7, 8])
        #expect(with.persistedTurn?.userRowId == 7)
        #expect(with.persistedTurn?.finalAssistantRowId == 8)
        #expect(with.persistedTurn?.complete == true)

        let parts = try ProbeShapes.eventPayload(ProbeShapes.completeWithParts, as: MessageCompletePayload.self)
        #expect(parts.flattenedText == "part onexy")

        let interrupted = try ProbeShapes.eventPayload(ProbeShapes.completeInterrupted, as: MessageCompletePayload.self)
        #expect(interrupted.status == .interrupted)
        #expect(interrupted.persistedTurn == nil)
    }

    @Test
    func theApprovalRequestCarriesItsIdentityAndChoices() throws {
        let request = try #require(GatewayWire.decode(ProbeShapes.approvalRequest).serverRequest)
        #expect(request.id == ProbeShapes.srqID)
        #expect(request.method == ServerRequestMethods.approval)

        let approval = try request.params.decoding(as: ApprovalRequestParams.self)
        #expect(approval.sessionId == ProbeShapes.runtimeID)
        #expect(approval.requestId == ProbeShapes.requestID)
        #expect(approval.command == "rm -rf /tmp/fixture-dir")
        #expect(approval.patternKeys == ["delete in root path"])
        #expect(approval.timeoutS == 300)
        #expect(approval.allowPermanent == true)
        #expect(approval.allowSession == true)
        #expect(approval.offeredChoices == [.once, .session, .always, .deny])
    }

    @Test
    func anApprovalWithoutChoicesStillHasOnceAndDeny() throws {
        let request = ProbeShapes.serverRequest(method: ServerRequestMethods.approval, params: [
            "session_id": .string(ProbeShapes.runtimeID), "request_id": .string(ProbeShapes.requestID), "command": "ls",
        ])
        let approval = try ProbeShapes.serverRequestParams(request, as: ApprovalRequestParams.self)
        #expect(approval.choices == nil)
        #expect(approval.offeredChoices == [.once, .deny])
    }

    @Test
    func requestCancelReadsItsReason() throws {
        let resolved = try ProbeShapes.eventPayload(ProbeShapes.requestCancelResolved, as: RequestCancelPayload.self)
        #expect(resolved.id == ProbeShapes.srqID)
        #expect(resolved.method == "approval")
        #expect(resolved.reason == RequestCancelPayload.reasonResolved)

        let interrupted = try ProbeShapes.eventPayload(ProbeShapes.requestCancelInterrupted, as: RequestCancelPayload.self)
        #expect(interrupted.reason == RequestCancelPayload.reasonInterrupted)
    }

    @Test
    func sessionsChangedIsSessionlessAndUnnumbered() throws {
        let params = try ProbeShapes.eventParams(ProbeShapes.sessionsChanged)
        #expect(params.type == GatewayEvents.sessionsChanged)
        #expect(params.seq == nil, "a global signal: no seq to watermark")
        #expect(params.sessionId == "")
    }

    @Test
    func sessionInfoCarriesTheChatSettings() throws {
        let info = try ProbeShapes.eventPayload(ProbeShapes.sessionInfo, as: SessionInfoPayload.self)
        #expect(info.model == ProbeShapes.model)
        #expect(info.provider == "custom:fixture")
        #expect(info.reasoningEffort == "low")
        #expect(info.reasoningEffortWire == "low")
        #expect(info.approvalMode == "smart")
        #expect(info.running == true)
        #expect(info.fast == false)
    }

    @Test
    func theUnknownEventStillDecodesWithItsPayloadIntact() throws {
        let event = try #require(GatewayWire.decode(ProbeShapes.unknownEvent).event)
        #expect(event.params.type == "something.new")
        #expect(event.params.seq == 9)
        #expect(event.params.sessionId == ProbeShapes.runtimeID)
        #expect(event.params.payload == ["foo": .int(1), "bar": ["baz": .bool(false)]])
    }

    @Test
    func framesTheContractDoesNotDescribeAreRefusedByName() {
        #expect(throws: GatewayWireError.notJSON) { try GatewayWire.decode("not json") }
        #expect(throws: GatewayWireError.unrecognizedShape(keys: ["foo"])) { try GatewayWire.decode(#"{"foo":1}"#) }
        #expect(throws: GatewayWireError.eventWithoutType) { try GatewayWire.decode(#"{"jsonrpc":"2.0","method":"event","params":{}}"#) }
        #expect(throws: GatewayWireError.serverRequestWithoutStringID) { try GatewayWire.decode(#"{"jsonrpc":"2.0","id":5,"method":"x"}"#) }
    }

    @Test
    func gatewayReadyCarriesTheEpoch() throws {
        let ready = try ProbeShapes.eventPayload(ProbeShapes.gatewayReady, as: GatewayReadyPayload.self)
        #expect(ready.replayEpoch == ProbeShapes.epoch)
        #expect(ready.heartbeat == true)
        #expect(ready.changeEvents == true)
    }

    @Test
    func theChatListIsFilteredToKargaChats() throws {
        let list = try ProbeShapes.listResult.decoding(as: SessionListResult.self)
        #expect(list.sessions.count == 2)
        #expect(list.kargaChats.map(\.id) == [ProbeShapes.storedID], "a Telegram chat is not Karga's")
        #expect(list.sessions[0].startedAt == 1_795_787_303.7953522)
        #expect(list.sessions[0].messageCount == 2)
        #expect(list.sessions[0].lineageRootId == nil)
        #expect(list.sessions[0].title == "Reply with one word")
    }

    @Test
    func mostRecentNamesItsSource() throws {
        #expect(try ProbeShapes.mostRecentKarga.decoding(as: SessionMostRecentResult.self).isKargaChat)
        #expect(try !ProbeShapes.mostRecentOther.decoding(as: SessionMostRecentResult.self).isKargaChat)
        let none = try ProbeShapes.mostRecentNone.decoding(as: SessionMostRecentResult.self)
        #expect(none.sessionId == nil)
        #expect(!none.isKargaChat)
    }

    @Test
    func createReturnsBothIDs() throws {
        let created = try ProbeShapes.createResult.decoding(as: SessionCreateResult.self)
        #expect(created.sessionId == ProbeShapes.runtimeID)
        #expect(created.storedSessionId == ProbeShapes.storedID)
        #expect(created.messageCount == 0)
        #expect(created.messages.isEmpty)
    }

    @Test
    func capabilitiesReplyCarriesTheNewerKeys() throws {
        let capabilities = try ProbeShapes.capabilitiesResult.decoding(as: ClientCapabilitiesResult.self)
        #expect(capabilities.serverRequests.contains("approval"))
        #expect(capabilities.serverRequests.count == 16)
        #expect(capabilities.canonicalClarifyBatch == true)
        #expect(capabilities.declinesNotShown == true)
        #expect(capabilities.clientActivity == true)
    }

    @Test
    func submitAcksAndRefusals() throws {
        let ack = try ProbeShapes.result(ProbeShapes.submitAck, as: PromptSubmitResult.self)
        #expect(ack.status == .streaming)
        #expect(ack.userRowId == 7)

        #expect(try ProbeShapes.result(ProbeShapes.queuedAck, as: PromptSubmitResult.self).status == .queued)
        #expect(try ProbeShapes.result(ProbeShapes.steeredAck, as: PromptSubmitResult.self).status == .steered)

        #expect(throws: RpcError(code: 4009, message: "Hermes refused the prompt")) {
            try ProbeShapes.result(ProbeShapes.submitRefused, as: PromptSubmitResult.self)
        }

        // an ack with no known field is the client's own 4000, never an empty result
        let odd = ProbeShapes.response(id: 2, result: ["admission_id": "x", "forwarded": true])
        do {
            _ = try ProbeShapes.result(odd, as: PromptSubmitResult.self)
            Issue.record("an ack without a known field must be refused")
        } catch let error as RpcError {
            #expect(error.code == RpcError.malformedResult)
        }
    }

    @Test
    func promptAnswersAreHonestAboutBeingLate() throws {
        #expect(try ProbeShapes.result(ProbeShapes.respondResolved, as: ApprovalRespondResult.self).didResolve)
        #expect(try !ProbeShapes.result(ProbeShapes.respondTooLate, as: ApprovalRespondResult.self).didResolve)
        #expect(try ProbeShapes.result(ProbeShapes.answerExpired, as: RequestAnswerResult.self).status == .expired)
        let lock = try ProbeShapes.result(ProbeShapes.lockOK, as: ClarifyLockResult.self)
        #expect(lock.status == .ok)
        #expect(lock.remaining == ["q2"])
    }

    @Test
    func interruptTitleConfigAndPing() throws {
        #expect(try ProbeShapes.result(ProbeShapes.interruptResult, as: SessionInterruptResult.self).status == .interrupted)
        let title = try ProbeShapes.result(ProbeShapes.titleResult, as: SessionTitleResult.self)
        #expect(title.pending == false)
        #expect(title.title == "fixture")
        let config = try ProbeShapes.result(ProbeShapes.configSetResult, as: ConfigSetResult.self)
        #expect(config.key == "approvals.mode")
        #expect(config.value == "smart")
        #expect(try ProbeShapes.result(ProbeShapes.pingResult, as: PingResult.self).pong == true)
    }

    @Test
    func theOtherPromptKindsDecodeTheirParams() throws {
        let batch = try ProbeShapes.serverRequestParams(ProbeShapes.clarifyBatch, as: ClarifyRequestParams.self)
        #expect(batch.sessionId == ProbeShapes.runtimeID)
        #expect(batch.isBatch == false)
        #expect(batch.questions.first?.qid == "q1")
        #expect(batch.questions.first?.question == "Which?")
        #expect(batch.questions.first?.choices == ["a", "b"])
        #expect(batch.questions.first?.multiSelect == false)

        let secret = try ProbeShapes.serverRequestParams(ProbeShapes.secretRequest, as: SecretRequestParams.self)
        #expect(secret.envVar == "FIXTURE_TOKEN")
        #expect(secret.prompt == "Token?")

        #expect(try ProbeShapes.serverRequestParams(ProbeShapes.sudoRequest, as: SudoRequestParams.self).command == "apt install fixture")
        #expect(try ProbeShapes.serverRequestParams(ProbeShapes.vaultCodeRequest, as: VaultCodeRequestParams.self).site == "example.ts.net")
    }

    @Test
    func toolEventsDecode() throws {
        let start = try ProbeShapes.eventPayload(ProbeShapes.toolStart, as: ToolStartPayload.self)
        #expect(start.name == "terminal")
        #expect(start.toolId == ProbeShapes.toolID)
        #expect(start.args?["command"]?.stringValue == "ls")
        #expect(start.context == "ls")

        let generating = try ProbeShapes.eventPayload(ProbeShapes.toolGenerating, as: ToolGeneratingPayload.self)
        #expect(generating.name == "terminal")

        let complete = try ProbeShapes.eventPayload(ProbeShapes.toolComplete, as: ToolCompletePayload.self)
        #expect(complete.toolId == ProbeShapes.toolID)
        #expect(complete.result?["exit_code"] == .int(0), "a tool result keeps 0 an integer")
        #expect(complete.result?["error"]?.isNull == true)
        #expect(complete.durationS.map { $0 > 0 } == true)
    }

    @Test
    func errorAndNoticeEventsDecode() throws {
        #expect(try ProbeShapes.eventPayload(ProbeShapes.errorEvent, as: ErrorPayload.self).message == "boom")
        #expect(try ProbeShapes.eventPayload(ProbeShapes.noticeEvent, as: NoticePayload.self).message == "note")
        #expect(try ProbeShapes.eventPayload(ProbeShapes.titleEvent, as: SessionTitlePayload.self).title == "A title")
        #expect(try ProbeShapes.eventPayload(ProbeShapes.usageEvent, as: SessionUsagePayload.self).usage.total == 13_454)
        #expect(try ProbeShapes.eventPayload(ProbeShapes.messageStart, as: MessageStartPayload.self).turnId == ProbeShapes.turnID)
    }

    @Test
    func anUnknownWordNeverCostsThePayload() throws {
        let future = ProbeShapes.event("message.complete", seq: 1, payload: ["text": "x", "status": "paused_by_someone"])
        let payload = try ProbeShapes.eventPayload(future, as: MessageCompletePayload.self)
        #expect(payload.status == .unknown("paused_by_someone"))
        #expect(payload.flattenedText == "x")
    }

    @Test
    func aReplyWithoutAResultIsTheClientsOwnError() throws {
        let empty = JSONValue.object(["jsonrpc": "2.0", "id": .int(3)]).text
        let response = try #require(GatewayWire.decode(empty).response)
        #expect(throws: RpcError(code: RpcError.malformedResult, message: "response without result or error")) {
            try response.result(as: PingResult.self)
        }
    }
}
