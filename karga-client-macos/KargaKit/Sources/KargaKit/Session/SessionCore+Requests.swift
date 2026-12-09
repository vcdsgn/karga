import Foundation
import OSLog

extension SessionCore {
    private static let requestLog = Logger(subsystem: Bundle.main.bundleIdentifier ?? "com.karga.macos", category: "karga.session")

    /// Answers an approval through `approval.respond` (K81), so every attached device hears `request.cancel`.
    /// Nothing comes back to this device as an event (H1): the card closes when the call returns.
    public func answerApproval(id: String, choice: ApprovalChoice) async {
        guard let entry = state.openRequests.first(where: { $0.id == id }), let requestID = entry.requestID,
              let sessionId = state.sessionId else { return }
        let params = ApprovalRespondParams(sessionId: sessionId, requestId: requestID, choice: choice)
        do {
            let result = try await owner.call(GatewayMethods.approvalRespond, params: JSONValue.encoding(params), timeout: config.rpcTimeout)
            let resolved = result["resolved"]?.intValue ?? 1
            Self.requestLog.notice("approval answer · \(String(describing: choice), privacy: .public) · resolved \(resolved, privacy: .public)")
            state.openRequests.removeAll { $0.id == id }
            openRequestFloors[id] = nil
            publish(persist: false)
        } catch {
            fail("approval answer failed: \(String(describing: error))")
        }
    }

    /// Answers a clarify the way Android does (`GatewayClient.respondClarify`): the response frame carrying
    /// `{answers: {qid: text}}`, one question at a time. The other device hears nothing (H2) and closes its own
    /// card when the turn moves on.
    public func answerClarify(id: String, text: String) async {
        guard let entry = state.openRequests.first(where: { $0.id == id }) else { return }
        let questions = entry.params.decodingLenient(as: ClarifyRequestParams.self)?.questions ?? []
        let answers: JSONValue = ["answers": [questions.first?.qid ?? "q": .string(text)]]
        do {
            try await owner.respond(srqID: entry.id, result: answers)
            Self.requestLog.notice("clarify answer · sent")
            state.openRequests.removeAll { $0.id == id }
            openRequestFloors[id] = nil
            publish(persist: false)
        } catch {
            fail("clarify answer failed: \(String(describing: error))")
        }
    }

    /// Requests the server still waits on, from a resume result: adopted at the frame count of that moment.
    func adoptRequests(_ entries: [OpenRequestEntry]) {
        state.openRequests = entries
        openRequestFloors = entries.reduce(into: [:]) { $0[$1.id] = Int64(handledFrameCount) }
    }

    /// H1/H2 (the operator's note, section 4): an answer given on another device is not announced here. A request
    /// still open when the turn's next event arrives was settled there, or timed out without a cancel: close it.
    /// Replay does not come through here, so events from before the request cannot close it after a reconnect.
    func closeRequestsSettledElsewhere(after event: GatewayEventParams) {
        guard event.type != GatewayEvents.requestCancel, !event.type.hasPrefix("session.") else { return }
        guard event.sessionId == nil || event.sessionId == state.sessionId else { return }
        let settled = state.openRequests.filter { (openRequestFloors[$0.id] ?? .max) < Int64(handledFrameCount) }
        guard !settled.isEmpty else { return }
        state.openRequests.removeAll { settled.contains($0) }
        publish(persist: false)
        Self.requestLog.notice("requests closed \(settled.count, privacy: .public) · settled elsewhere")
    }
}
