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

/// Where the running turn's reply is, in the server's coordinates (M2.0). `message.delta` carries each piece's
/// `segment` and its `offset` in that segment, counted in UTF-16 units (`tui_gateway/stream_segments.py`), and the
/// offset starts again at each `message.interim`: a commentary beside tool calls closes the segment and the answer
/// streams as the next one. So a piece's place in the whole reply is where its segment began plus its offset, and a
/// piece is appended only when it comes exactly at the end of what the screen holds: one the screen holds already is
/// dropped, and so is one that leaves a hole (nothing after a hole would be placed right; the rows decide at the end).
/// A Swift `String` counts grapheme clusters, so every length here is `utf16.count`.
public struct StreamPlacer: Sendable, Hashable {
    public enum Verdict: Sendable, Hashable {
        /// The piece comes at the end of the screen's text: append it.
        case append
        /// The screen holds the piece already.
        case held
        /// The piece leaves a hole: something before it is missing.
        case hole
    }

    /// The segment the stream is in; nil after rows were shown, until a piece or a seal says it.
    private(set) var segment: Int64?
    /// Where the current segment began in the whole reply.
    private var base = 0
    /// What the screen holds of the reply.
    private(set) var shown = 0
    /// The end of the reply as the server has streamed it so far, placed or dropped.
    private var end = 0
    /// An interim closed a segment after the latest rows, before any piece said which segment is current.
    private var sealed = false
    /// The rows were shown for this turn: its pieces may end in any segment, and the first one after them says which.
    public private(set) var joined = false

    init() {}

    /// A turn seen from its start: the reply began at 0, in the first segment.
    mutating func started() {
        segment = 0
        base = 0
        shown = 0
        end = 0
        sealed = false
        joined = false
    }

    /// The rows of a running turn: the screen holds `text` of the reply so far, and its stream continues from their end.
    mutating func showRows(_ text: String) {
        segment = nil
        base = 0
        shown = text.utf16.count
        end = shown
        sealed = false
        joined = true
    }

    /// An interim closed the reply's segment: what streams next begins at the reply's end, from offset 0.
    mutating func seal() {
        if let segment {
            self.segment = segment + 1
            base = end
        } else {
            sealed = true
        }
    }

    /// Where a piece belongs, and whether the screen takes it. A piece without an offset (a server that stamps none)
    /// continues the screen's text, as before.
    mutating func place(segment pieceSegment: Int64?, offset: Int64?, text: String) -> Verdict {
        guard let offset else { return .append }
        let length = text.utf16.count
        let pieceSegment = pieceSegment ?? 0
        if segment == nil {
            // the rows end inside this piece's segment, at its offset; or, after a seal, where the segment began
            segment = pieceSegment
            base = sealed ? shown : shown - Int(offset)
        } else if pieceSegment > segment! {
            segment = pieceSegment
            base = end
        }
        let at = base + Int(offset)
        end = max(end, at + length)
        guard at == shown else { return at < shown ? .held : .hole }
        shown = end
        return .append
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
    /// Where the running turn's reply is, in the server's coordinates: recomputed from the rows whenever they are
    /// shown, so it is not persisted.
    public var stream = StreamPlacer()

    private enum CodingKeys: String, CodingKey {
        case rows, inflight, streamingTurnID, completedTurnIDs, whole, notices
    }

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

    /// The row the window gives the turn in flight, after the last confirmed row.
    public static let inflightRowID = "karga.inflight"

    /// The rows the window shows: every question, and an answer only once it has text (an interrupted turn that wrote
    /// nothing leaves an empty assistant row until Hermes' wording arrives, C08).
    public var shownRows: [TranscriptRow] {
        rows.filter { $0.isUser || !$0.text.isEmpty }
    }

    /// Where the transcript ends for the window: the turn in flight, else the last row it shows.
    public var endRowID: String? {
        inflight == nil ? shownRows.last?.id : Transcript.inflightRowID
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

    /// Shows the turn the server has running, from its rows: the reply so far is what the screen holds, and the
    /// pieces that stream next continue from its end (a join, or rows read again while the turn runs).
    public mutating func adoptInflight(_ turn: InflightTurn) {
        inflight = turn
        stream.showRows(turn.assistantText)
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
        stream.started()
        return .changed
    }

    private mutating func applyDelta(_ payload: JSONValue) -> Outcome {
        guard var turn = inflight, streamingTurnID.map({ !completedTurnIDs.contains($0) }) ?? true else { return .unchanged }
        guard let delta = payload.decodingLenient(as: StreamDeltaPayload.self) else { return .unchanged }
        // the server's stamp says where this piece belongs (M2.0): a device that joined mid-turn continues exactly
        // where the rows end, a piece the screen holds is nothing, and one that leaves a hole waits for the rows
        guard stream.place(segment: delta.segment, offset: delta.offset, text: delta.text) == .append else { return .unchanged }
        turn.assistant = turn.assistantText + delta.text
        inflight = turn
        return .changed
    }

    private mutating func applyInterim(_ payload: JSONValue) -> Outcome {
        guard var turn = inflight else { return .unchanged }
        // only a screen that holds nothing of this turn (it joined as the commentary closed) takes the commentary
        // from here: the rows' rule, from their end
        if turn.assistantText.isEmpty {
            let text = payload["text"]?.flattenedText ?? ""
            if !text.isEmpty {
                turn.assistant = text
                stream.showRows(text)
            }
        }
        // a commentary beside tool calls closes the reply's segment: the answer streams as the next one, from offset 0
        stream.seal()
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
        stream = StreamPlacer()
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
