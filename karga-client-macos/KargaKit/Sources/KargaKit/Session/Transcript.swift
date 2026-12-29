import Foundation

/// How sure the device is of a transcript row. Server rows are `confirmed` (Hermes wrote them); a row the user
/// just sent is local until Hermes answers, and the outbox's absence check moves it on.
public enum RowState: String, Sendable, Hashable, Codable {
    case confirmed
    /// Not sent yet: it stands under the running reply and goes when that has ended, or when there is a connection.
    case waiting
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
    /// A tool's row: the call it stands for.
    public var tool: ToolRun?
    public var reasoning: String?
    /// Why the turn this row closes failed, in Hermes' words.
    public var failure: String?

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

    /// `place`: the row's place in the transcript, the name of a row the server gave none (a tool's).
    public static func from(_ message: TranscriptMessage, place: Int = 0) -> TranscriptRow {
        let id = message.rowId == nil ? "at-\(place)" : nil
        guard !message.isTool else {
            let callID = message.toolCallId.flatMap { $0.isEmpty ? nil : $0 } ?? "at-\(place)"
            var row = TranscriptRow(id: id, rowId: message.rowId, role: message.role, text: "", timestamp: message.timestamp)
            row.tool = ToolRun(message: message, callID: callID)
            return row
        }
        var row = TranscriptRow(id: id, rowId: message.rowId, role: message.role, text: message.flattenedText, timestamp: message.timestamp, displayKind: message.displayKind)
        row.reasoning = message.reasoning
        row.failure = message.displayMetadata?["error"]?.stringValue
        return row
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
    /// truncated replay). An absence can only be proven against a whole transcript.
    public var whole: Bool = false
    public var notices: [String] = []
    /// Where the running turn's reply is, in the server's coordinates: recomputed from the rows whenever they are
    /// shown, so it is not persisted.
    public var stream = StreamPlacer()
    /// Where the running reply is cut: a tool call, or a commentary that ended. Kept while the turn runs, not stored.
    private var marks: [LiveMark] = []
    /// Hermes' own line while it waits on its provider (`thinking.delta`, a fallback's `status.update`): never kept.
    public private(set) var waitLine: String?
    public private(set) var liveReasoning = ""

    private struct LiveMark: Sendable, Hashable {
        /// In UTF-16 units of the reply so far, as the stream counts.
        var at: Int
        var tool: ToolRun?
    }

    enum LivePiece {
        case text(String)
        case tool(ToolRun)
    }

    /// The running reply cut at its marks: its words and its calls in the order they came.
    var livePieces: [LivePiece] {
        let whole = Array((inflight?.assistantText ?? "").utf16)
        var pieces: [LivePiece] = []
        var from = 0
        func words(to end: Int) {
            let text = String(decoding: whole[from..<max(from, min(end, whole.count))], as: UTF16.self)
            if !text.allSatisfy(\.isWhitespace) { pieces.append(.text(text)) }
            from = max(from, min(end, whole.count))
        }
        for mark in marks {
            words(to: mark.at)
            if let tool = mark.tool { pieces.append(.tool(tool)) }
        }
        words(to: whole.count)
        return pieces
    }

    private mutating func clearLive() {
        marks = []
        waitLine = nil
        liveReasoning = ""
    }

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

    /// Replaces the confirmed rows with Hermes' transcript, by `row_id` (never by text or
    /// timestamp alone), keeping the local pending rows and the turn in flight.
    public mutating func replaceConfirmed(with messages: [TranscriptMessage], whole: Bool) {
        // this device's own unsent messages stay; every other row is the server's to say, those without a row id too
        let kept = rows.filter { $0.isLocal && $0.entryID != nil }
        rows = messages.enumerated().map { TranscriptRow.from($1, place: $0) } + kept
        self.whole = whole
    }

    public enum Outcome: Sendable, Hashable {
        case unchanged
        case changed
        /// The event implies a user row the device never saw : the transcript is owed.
        case needsTranscript
    }

    /// Shows the turn the server has running, from its rows: the reply so far is what the screen holds, and the
    /// pieces that stream next continue from its end (a join, or rows read again while the turn runs).
    public mutating func adoptInflight(_ turn: InflightTurn) {
        // what was heard of this turn while its rows were read stays: its wait, its thoughts, and the calls that still
        // run, which are in no row yet
        let heard = inflight == nil ? nil : (waitLine, liveReasoning, marks.compactMap(\.tool).filter { $0.state == .running })
        inflight = turn
        clearLive()
        if let heard {
            (waitLine, liveReasoning) = (heard.0, heard.1)
            marks = heard.2.map { LiveMark(at: turn.assistantText.utf16.count, tool: $0) }
        }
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
        case GatewayEvents.toolStart, GatewayEvents.toolComplete:
            return applyTool(event.type, payload)
        case GatewayEvents.thinkingDelta:
            return setWaitLine(payload["text"]?.stringValue)
        case GatewayEvents.statusUpdate where payload["kind"]?.stringValue == "fallback":
            return setWaitLine(payload["text"]?.stringValue ?? payload["message"]?.stringValue)
        case GatewayEvents.reasoningDelta:
            guard inflight != nil, let text = payload["text"]?.stringValue, !text.isEmpty else { return .unchanged }
            liveReasoning += text
            return .changed
        case GatewayEvents.error, GatewayEvents.notice:
            notices.append(payload["message"]?.stringValue ?? payload["text"]?.stringValue ?? event.type)
            return .changed
        default:
            return .unchanged
        }
    }

    private mutating func setWaitLine(_ text: String?) -> Outcome {
        guard inflight != nil else { return .unchanged }
        let line = text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let next = line.isEmpty ? nil : line
        guard next != waitLine else { return .unchanged }
        waitLine = next
        return .changed
    }

    private mutating func applyTool(_ type: String, _ payload: JSONValue) -> Outcome {
        guard inflight != nil else { return .unchanged }
        let end = inflight?.assistantText.utf16.count ?? 0
        waitLine = nil
        if type == GatewayEvents.toolStart {
            guard let start = payload.decodingLenient(as: ToolStartPayload.self), let id = start.toolId,
                  !marks.contains(where: { $0.tool?.callID == id }) else { return .unchanged }
            marks.append(LiveMark(at: end, tool: ToolRun(callID: id, name: start.name ?? "", preview: start.preview ?? start.context, args: start.args)))
            return .changed
        }
        guard let complete = payload.decodingLenient(as: ToolCompletePayload.self), let id = complete.toolId else { return .unchanged }
        // a call that began before this device joined is known by its end alone
        let index = marks.firstIndex { $0.tool?.callID == id } ?? {
            marks.append(LiveMark(at: end, tool: ToolRun(callID: id, name: complete.name ?? "")))
            return marks.count - 1
        }()
        marks[index].tool?.complete(complete)
        return .changed
    }

    private mutating func applyStart(_ payload: JSONValue) -> Outcome {
        let turnID = (payload.decodingLenient(as: MessageStartPayload.self))?.turnId
        if completedTurnIDs.contains(turnID ?? "") {
            return .unchanged
        }
        inflight = InflightTurn(user: nil, assistant: "", streaming: true, status: "running")
        streamingTurnID = turnID
        clearLive()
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
        waitLine = nil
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
        marks.append(LiveMark(at: turn.assistantText.utf16.count, tool: nil))
        inflight = turn
        return .changed
    }

    private mutating func applyComplete(_ payload: JSONValue) -> Outcome {
        guard let complete = payload.decodingLenient(as: MessageCompletePayload.self) else { return .unchanged }
        let persisted = complete.persistedTurn
        let turnID = streamingTurnID
        let userRowID = persisted?.userRowId.flatMap { $0 > 0 ? $0 : nil }
        var outcome: Outcome = .changed
        if let userRowID, row(rowId: userRowID) == nil, !hasLocalUserRow() {
            // Hermes wrote the user's row, and this device never saw it (F-B): the transcript is owed
            outcome = .needsTranscript
        }
        let text = settleLiveRows(finalText: complete.flattenedText, turnID: turnID)
        let failed = complete.status == .error
        if !(failed && text.isEmpty) {
            placeAssistantRow(text: text, rowId: persisted?.finalAssistantRowId.flatMap { $0 > 0 ? $0 : nil }, turnID: turnID)
        }
        if failed || complete.status == .interrupted {
            var end = TranscriptRow(id: "end-\(turnID ?? UUID().uuidString)", role: "assistant", text: "", turnID: nil,
                                    displayKind: failed ? MachineNotes.failedTurn : MachineNotes.interruptedTurn)
            end.failure = [complete.error, complete.failureReason].lazy.compactMap(\.self).first { !$0.isEmpty }
            rows.append(end)
        }
        if let userRowID {
            confirmLocalUserRow(rowId: userRowID)
        }
        if let turnID {
            completedTurnIDs.insert(turnID)
        }
        inflight = nil
        streamingTurnID = nil
        clearLive()
        stream = StreamPlacer()
        if let warning = complete.warning, !warning.isEmpty {
            notices.append(warning)
        }
        return outcome
    }

    /// The turn is over: its commentary and calls become rows, and what is left is the reply's last part. The frame's own
    /// text is that last part alone, or the whole of a reply that had none.
    private mutating func settleLiveRows(finalText: String, turnID: String?) -> String {
        let streamed = inflight?.assistantText ?? ""
        guard !marks.isEmpty else { return finalText.isEmpty ? streamed : finalText }
        var pieces = livePieces
        var last = ""
        if case .text(let text)? = pieces.last {
            last = text
            pieces.removeLast()
        }
        let place = rows.count
        for (index, piece) in pieces.enumerated() {
            switch piece {
            case .text(let text):
                rows.append(TranscriptRow(id: "live-\(place)-\(index)", role: "assistant", text: text))
            case .tool(var tool):
                if tool.state == .running { tool.state = .stopped }
                var row = TranscriptRow(id: "tool-\(tool.callID)", role: "tool", text: "")
                row.tool = tool
                rows.append(row)
            }
        }
        return finalText.isEmpty || finalText == streamed ? last : finalText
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
        guard let index = rows.firstIndex(where: { $0.entryID != nil && $0.rowId == nil && $0.role == "user" && $0.state != .waiting }) else { return }
        rows[index].rowId = rowId
        rows[index].id = "row-\(rowId)"
        rows[index].state = .confirmed
    }

    private func hasLocalUserRow() -> Bool {
        rows.contains { $0.role == "user" && $0.isLocal && $0.state != .waiting }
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
    /// A message that waited goes now: it stands after everything that came before it.
    mutating func sendNow(entryID: String) {
        guard let index = rows.firstIndex(where: { $0.entryID == entryID }) else { return }
        var row = rows.remove(at: index)
        row.state = .pending
        rows.append(row)
    }

    mutating func wait(entryID: String) {
        guard let index = rows.firstIndex(where: { $0.entryID == entryID && $0.rowId == nil }) else { return }
        rows[index].state = .waiting
    }

    public mutating func removeLocal(entryID: String) {
        rows.removeAll { $0.entryID == entryID }
    }
}
