import Foundation

/// How sure the device is of a transcript row. Server rows are `confirmed` (Hermes wrote them); a row the user
/// just sent is local until Hermes answers, and the outbox's absence check (spec §4.3) moves it on.
public enum RowState: String, Sendable, Hashable, Codable {
    case confirmed
    case pending
    case checking
    case notSent
    case unknown
}

public struct TranscriptRow: Sendable, Hashable, Codable, Identifiable {
    /// `row-<rowId>` for a Hermes row, `local-<entry id>` for a pending send.
    public var id: String
    public var rowId: Int64?
    public var role: String
    public var text: String
    public var timestamp: Double?
    public var state: RowState
    /// The outbox entry a local row stands for.
    public var entryID: String?
    public var turnID: String?
    public var displayKind: String?

    public init(id: String? = nil, rowId: Int64? = nil, role: String, text: String, timestamp: Double? = nil, state: RowState = .confirmed,
                entryID: String? = nil, turnID: String? = nil, displayKind: String? = nil) {
        self.id = id ?? rowId.map { "row-\($0)" } ?? entryID.map { "local-\($0)" } ?? "local-\(UUID().uuidString)"
        self.rowId = rowId
        self.role = role
        self.text = text
        self.timestamp = timestamp
        self.state = state
        self.entryID = entryID
        self.turnID = turnID
        self.displayKind = displayKind
    }

    public static func from(_ message: TranscriptMessage) -> TranscriptRow {
        TranscriptRow(rowId: message.rowId, role: message.role, text: message.flattenedText, timestamp: message.timestamp, displayKind: message.displayKind)
    }

    public var isUser: Bool {
        role == "user"
    }

    public var isLocal: Bool {
        rowId == nil
    }
}

/// What the device applies an event to: confirmed rows, the turn in flight, and what it knows about gaps.
public struct Transcript: Sendable, Hashable, Codable {
    public var rows: [TranscriptRow] = []
    public var inflight: InflightTurn?
    public var streamingTurnID: String?
    public var completedTurnIDs: Set<String> = []
    /// Whether the rows came from a whole transcript (`session.resume` without omitted messages and no
    /// truncated replay). An absence can only be proven against a whole transcript (spec §4.3).
    public var whole: Bool = false
    public var notices: [String] = []

    public init() {}

    public var maxConfirmedRowID: Int64? {
        rows.compactMap(\.rowId).max()
    }

    public var confirmedRows: [TranscriptRow] {
        rows.filter { $0.rowId != nil }
    }

    public func row(rowId: Int64) -> TranscriptRow? {
        rows.first { $0.rowId == rowId }
    }

    /// The local rows standing for outbox entries, in entry order.
    public var localRows: [TranscriptRow] {
        rows.filter(\.isLocal)
    }

    /// Replaces the confirmed rows with Hermes' transcript, by `row_id` (spec §4.4: never by text or
    /// timestamp alone), keeping the local pending rows and the turn in flight.
    public mutating func replaceConfirmed(with messages: [TranscriptMessage], whole: Bool) {
        let kept = rows.filter(\.isLocal)
        rows = messages.map(TranscriptRow.from) + kept
        self.whole = whole
    }

    public enum Outcome: Sendable, Hashable {
        case unchanged
        case changed
        /// The event implies a user row the device never saw (spec F-B): the transcript is owed.
        case needsTranscript
    }

    /// Applies one live or replayed event. A replay never duplicates a row: a `message.complete` for a turn
    /// already complete updates that row in place, a delta after the complete changes nothing.
    @discardableResult
    public mutating func apply(_ event: GatewayEventParams) -> Outcome {
        let payload = event.payload ?? [:]
        switch event.type {
        case GatewayEvents.messageStart:
            return applyStart(payload)
        case GatewayEvents.messageDelta:
            return applyDelta(payload)
        case GatewayEvents.messageInterim:
            return applyInterim(payload)
        case GatewayEvents.messageComplete:
            return applyComplete(payload)
        case GatewayEvents.error, GatewayEvents.notice:
            notices.append(payload["message"]?.stringValue ?? payload["text"]?.stringValue ?? event.type)
            return .changed
        default:
            return .unchanged
        }
    }

    private mutating func applyStart(_ payload: JSONValue) -> Outcome {
        let turnID = (payload.decodingLenient(as: MessageStartPayload.self))?.turnId
        if completedTurnIDs.contains(turnID ?? "") {
            return .unchanged
        }
        inflight = InflightTurn(user: nil, assistant: "", streaming: true, status: "running")
        streamingTurnID = turnID
        return .changed
    }

    private mutating func applyDelta(_ payload: JSONValue) -> Outcome {
        guard var turn = inflight, streamingTurnID.map({ !completedTurnIDs.contains($0) }) ?? true else { return .unchanged }
        guard let delta = payload.decodingLenient(as: StreamDeltaPayload.self) else { return .unchanged }
        if let offset = delta.offset, offset <= turn.assistantText.count {
            // splice: a device that joined mid-turn continues exactly where its inflight text ends (M0)
            let split = turn.assistantText.index(turn.assistantText.startIndex, offsetBy: Int(offset))
            turn.assistant = String(turn.assistantText[..<split]) + delta.text
        } else {
            turn.assistant = turn.assistantText + delta.text
        }
        inflight = turn
        return .changed
    }

    private mutating func applyInterim(_ payload: JSONValue) -> Outcome {
        guard var turn = inflight else { return .unchanged }
        turn.assistant = payload["text"]?.flattenedText ?? turn.assistant
        inflight = turn
        return .changed
    }

    private mutating func applyComplete(_ payload: JSONValue) -> Outcome {
        guard let complete = payload.decodingLenient(as: MessageCompletePayload.self) else { return .unchanged }
        let text = complete.flattenedText.isEmpty ? (inflight?.assistantText ?? "") : complete.flattenedText
        let persisted = complete.persistedTurn
        let turnID = streamingTurnID
        let userRowID = persisted?.userRowId.flatMap { $0 > 0 ? $0 : nil }
        var outcome: Outcome = .changed
        if let userRowID, row(rowId: userRowID) == nil, !hasLocalUserRow() {
            // Hermes wrote the user's row, and this device never saw it (F-B): the transcript is owed
            outcome = .needsTranscript
        }
        placeAssistantRow(text: text, rowId: persisted?.finalAssistantRowId.flatMap { $0 > 0 ? $0 : nil }, turnID: turnID)
        if let userRowID {
            confirmLocalUserRow(rowId: userRowID)
        }
        if let turnID {
            completedTurnIDs.insert(turnID)
        }
        inflight = nil
        streamingTurnID = nil
        if let warning = complete.warning, !warning.isEmpty {
            notices.append(warning)
        }
        return outcome
    }

    /// The final assistant row: by Hermes' row id when there is one, else the streamed row, else a new one.
    private mutating func placeAssistantRow(text: String, rowId: Int64?, turnID: String?) {
        if let rowId {
            if let index = rows.firstIndex(where: { $0.rowId == rowId }) {
                rows[index].text = text
                rows[index].state = .confirmed
            } else {
                rows.append(TranscriptRow(rowId: rowId, role: "assistant", text: text, turnID: turnID))
            }
        } else if let turnID, let index = rows.firstIndex(where: { $0.turnID == turnID && $0.role == "assistant" && $0.isLocal }) {
            rows[index].text = text
        } else {
            rows.append(TranscriptRow(role: "assistant", text: text, state: .confirmed, turnID: turnID))
        }
    }

    /// The pending row of a send this device made takes Hermes' row id as its identity from now on.
    private mutating func confirmLocalUserRow(rowId: Int64) {
        guard let index = rows.firstIndex(where: { $0.entryID != nil && $0.rowId == nil && $0.role == "user" }) else { return }
        rows[index].rowId = rowId
        rows[index].id = "row-\(rowId)"
        rows[index].state = .confirmed
    }

    private func hasLocalUserRow() -> Bool {
        rows.contains { $0.role == "user" && $0.isLocal }
    }

    /// Resolves a local row: Hermes confirmed it (by row id) or it was not sent.
    public mutating func resolveLocal(entryID: String, verdict: OutboxAttribution.Verdict) {
        guard let index = rows.firstIndex(where: { $0.entryID == entryID }) else { return }
        guard rows[index].rowId == nil else { return }
        switch verdict {
        case .sent(let rowId):
            if rows.contains(where: { $0.rowId == rowId && $0.entryID == nil }) {
                rows.remove(at: index)
            } else {
                rows[index].rowId = rowId
                rows[index].id = "row-\(rowId)"
                rows[index].state = .confirmed
            }
        case .notSent:
            rows[index].state = .notSent
        case .unknown:
            rows[index].state = .unknown
        case .pending:
            rows[index].state = .pending
        case .checking:
            rows[index].state = .checking
        }
    }

    /// Drops a local row the user dismissed, and its outbox entry.
    public mutating func removeLocal(entryID: String) {
        rows.removeAll { $0.entryID == entryID }
    }
}
