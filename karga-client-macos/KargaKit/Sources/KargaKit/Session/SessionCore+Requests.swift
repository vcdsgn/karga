import Foundation
import OSLog

extension SessionCore {
    private static let requestLog = Logger(subsystem: Bundle.main.bundleIdentifier ?? "com.karga.macos", category: "karga.session")

    /// Answers an approval through `approval.respond`, so every attached device hears `request.cancel`. Nothing comes
    /// back to this device as an event (H1): the card closes when the call returns. `false`: the answer did not arrive,
    /// and the card still asks.
    @discardableResult
    public func answerApproval(id: String, choice: ApprovalChoice) async -> Bool {
        guard let entry = state.openRequests.first(where: { $0.id == id }), let requestID = entry.requestID,
              let sessionId = state.sessionId, answering.insert(id).inserted else { return false }
        defer { answering.remove(id) }
        let params = ApprovalRespondParams(sessionId: sessionId, requestId: requestID, choice: choice)
        do {
            let result = try await call(GatewayMethods.approvalRespond, params: JSONValue.encoding(params), timeout: config.rpcTimeout)
            let resolved = result["resolved"]?.intValue ?? 1
            Self.requestLog.notice("approval answer · \(String(describing: choice), privacy: .public) · resolved \(resolved, privacy: .public)")
            // never a success that was none: another answer, or the timeout, came first
            settle([id], note: resolved == 0 ? Self.answeredElsewhere : nil)
            return true
        } catch {
            fail("approval answer failed: \(String(describing: error))")
            return false
        }
    }

    /// Answers one question with one text (`answerClarify(id:answers:)`).
    @discardableResult
    public func answerClarify(id: String, text: String) async -> Bool {
        let questions = state.openRequests.first { $0.id == id }?.clarify?.questions ?? []
        return await answerClarify(id: id, answers: [questions.first?.qid ?? "q": text])
    }

    /// Answers a set of questions the way Android does: the response frame carrying `{answers: {qid: text}}`, all at
    /// once. `nil` skips the set. The other device hears nothing (H2) and closes its own card when the turn moves on.
    @discardableResult
    public func answerClarify(id: String, answers: [String: String]?) async -> Bool {
        await respond(id: id, result: ["answers": answers.map { .object($0.mapValues(JSONValue.string)) } ?? .null], kind: "clarify")
    }

    /// Answers a masked request (`secret`, `sudo`, `vault.*`); an empty value declines. The value goes to the server and
    /// nowhere else: not to the log, the cache or the transcript (R7).
    @discardableResult
    public func answerValue(id: String, value: String) async -> Bool {
        await respond(id: id, result: ["value": .string(value)], kind: "value")
    }

    /// Lets go of a request this build cannot show, so that the agent does not wait for it until it times out.
    @discardableResult
    public func declineUnsupported(id: String) async -> Bool {
        guard state.openRequests.contains(where: { $0.id == id }) else { return false }
        do {
            try await owner.refuse(srqID: id, message: "Karga for Mac cannot show this request")
            settle([id])
            return true
        } catch {
            return false
        }
    }

    private func respond(id: String, result: JSONValue, kind: String) async -> Bool {
        guard state.openRequests.contains(where: { $0.id == id }), answering.insert(id).inserted else { return false }
        defer { answering.remove(id) }
        do {
            try await owner.respond(srqID: id, result: result)
            Self.requestLog.notice("\(kind, privacy: .public) answer · sent")
            settle([id])
            return true
        } catch {
            fail("\(kind) answer failed: \(String(describing: error))")
            return false
        }
    }

    static let answeredElsewhere = "Answered on another device."

    /// The cards are gone; `note` says why where it was not this device's answer.
    func settle(_ ids: Set<String>, note: String? = nil) {
        state.openRequests.removeAll { ids.contains($0.id) }
        for id in ids { openRequestFloors[id] = nil }
        state.settledNote = note
        publish(persist: false)
    }

    /// Hermes withdrew a request: answered, timed out, or its turn was stopped.
    func cancelled(_ payload: JSONValue?) -> Bool {
        guard let id = payload?["id"]?.stringValue, state.openRequests.contains(where: { $0.id == id }) else { return false }
        // the answer this device is giving is its own, not another's
        guard !answering.contains(id) else { return false }
        switch payload?["reason"]?.stringValue {
        case RequestCancelPayload.reasonResolved: settle([id], note: Self.answeredElsewhere)
        case RequestCancelPayload.reasonTimeout: settle([id], note: "The request timed out.")
        default: settle([id])
        }
        return true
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
        let settled = state.openRequests.filter { (openRequestFloors[$0.id] ?? .max) < Int64(handledFrameCount) && !answering.contains($0.id) }
        guard !settled.isEmpty else { return }
        settle(Set(settled.map(\.id)), note: Self.answeredElsewhere)
        Self.requestLog.notice("requests closed \(settled.count, privacy: .public) · settled elsewhere")
    }
}
