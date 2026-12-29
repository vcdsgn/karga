import Foundation

/// What the window draws, one under the other: the transcript's rows, and the turn that runs.
public enum ChatItem: Sendable, Hashable, Identifiable {
    case user(TranscriptRow)
    /// `isLast`: the turn's last words, under which its actions stand. `prompt` is what the turn answered.
    case reply(id: String, text: String, isLast: Bool, prompt: String?)
    case reasoning(id: String, text: String)
    case tool(id: String, ToolRun)
    /// A note Hermes wrote to the model under the user's name: one quiet line, the rest on a click.
    case notice(id: String, headline: String, detail: String?)
    case failed(id: String, reason: String, prompt: String?)
    case interrupted(id: String, prompt: String?)
    /// The turn runs and no words stream: "Thinking…", or Hermes' own line while it waits on its provider.
    case working(id: String, line: String?, reasoning: String)

    public var id: String {
        switch self {
        case .user(let row): row.id
        case .reply(let id, _, _, _), .reasoning(let id, _), .tool(let id, _), .notice(let id, _, _), .failed(let id, _, _), .interrupted(let id, _),
             .working(let id, _, _): id
        }
    }
}

/// The rows of Hermes that are not a person's words, as Android's `TranscriptNotices` tells them.
enum MachineNotes {
    static let failedTurn = "failed_turn"
    /// This Mac's own mark on a turn that was stopped; Hermes stores none.
    static let interruptedTurn = "karga.interrupted"
    private static let kinds: Set = ["internal_notification", "process_complete", "async_delegation_complete", "model_switch", "skill_invocation", "auto_continue"]
    private static let openers = ["[IMPORTANT:", "[System:", "[System note:", "[CONTEXT COMPACTION", "[Continuing toward your", "[STILL IN PROGRESS",
                                  "[Your active task list was", "[Background process", "[Cronjob \"", "[ASYNC DELEGATION BATCH COMPLETE"]

    /// A compaction's summary is a note under the bot's name too: Hermes writes it as whichever side keeps the two in turn.
    static func isNote(_ row: TranscriptRow) -> Bool {
        if row.role == "assistant" { return row.text.hasPrefix("[CONTEXT COMPACTION") }
        return kinds.contains(row.displayKind ?? "") || openers.contains(where: row.text.hasPrefix)
    }

    /// A row the model reads and nobody is shown, as Hermes leaves it out of its own history.
    static func isHidden(_ row: TranscriptRow) -> Bool {
        row.displayKind == "hidden" && !isNote(row)
    }

    static func quiet(_ text: String) -> (headline: String, detail: String?) {
        let body = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let first = body.split(whereSeparator: \.isNewline).first.map(String.init) ?? ""
        if first.hasPrefix("[CONTEXT COMPACTION") { return ("Context compaction", body) }
        var headline = first
        for bracket in ["[IMPORTANT: ", "[System: ", "[System note: "] where headline.hasPrefix(bracket) { headline.removeFirst(bracket.count) }
        while headline.hasSuffix("]") { headline.removeLast() }
        let rest = body.dropFirst(first.count).trimmingCharacters(in: .whitespacesAndNewlines)
        return (headline.trimmingCharacters(in: .whitespaces), rest.isEmpty ? nil : rest)
    }

    /// Hermes' account of a failed turn, without the next step it writes for a terminal: the banner has Retry.
    static func failure(_ reason: String?) -> String {
        let lines = (reason ?? "").split(whereSeparator: \.isNewline).map { $0.trimmingCharacters(in: .whitespaces) }
        let kept = lines.filter { line in !line.isEmpty && !["/retry", "/model", "/compress", "/new"].contains(where: line.contains) }
        return kept.isEmpty ? "Reply failed. Your message is still here." : kept.joined(separator: "\n")
    }
}

extension Transcript {
    public var items: [ChatItem] {
        var items: [ChatItem] = []
        var prompt: String?
        // what waits stands under the reply it waits for, the oldest highest
        let waiting = rows.filter { $0.state == .waiting }.map(ChatItem.user)
        for row in rows where !MachineNotes.isHidden(row) && row.state != .waiting {
            switch row.role {
            case "user" where MachineNotes.isNote(row), "assistant" where MachineNotes.isNote(row):
                let note = MachineNotes.quiet(row.text)
                items.append(.notice(id: row.id, headline: note.headline, detail: note.detail))
            case "user":
                Self.close(&items)
                prompt = row.text
                items.append(.user(row))
            case "tool":
                if let tool = row.tool { items.append(.tool(id: row.id, tool)) }
            case "assistant" where row.displayKind == MachineNotes.failedTurn:
                items.append(.failed(id: row.id, reason: MachineNotes.failure(row.failure), prompt: prompt))
            case "assistant" where row.displayKind == MachineNotes.interruptedTurn:
                items.append(.interrupted(id: row.id, prompt: prompt))
            case "assistant":
                if let reasoning = row.reasoning, !reasoning.isEmpty { items.append(.reasoning(id: row.id + ".reasoning", text: reasoning)) }
                if !row.text.allSatisfy(\.isWhitespace) { items.append(.reply(id: row.id, text: row.text, isLast: false, prompt: prompt)) }
            default:
                break
            }
        }
        guard inflight != nil else {
            Self.close(&items)
            return items + waiting
        }
        var streams = false
        for (index, piece) in livePieces.enumerated() {
            switch piece {
            case .text(let text):
                items.append(.reply(id: "\(Self.inflightRowID).\(index)", text: text, isLast: false, prompt: nil))
                streams = true
            case .tool(let tool):
                items.append(.tool(id: "tool-\(tool.callID)", tool))
                streams = tool.state == .running
            }
        }
        if !streams || waitLine != nil {
            items.append(.working(id: Self.inflightRowID, line: waitLine, reasoning: liveReasoning))
        }
        return items + waiting
    }

    /// The last words of the turn that ended here take its actions.
    private static func close(_ items: inout [ChatItem]) {
        // a note that came after them is not of the reply
        let last = items.lastIndex { if case .notice = $0 { return false }; return true }
        guard let last, case .reply(let id, let text, _, let prompt) = items[last] else { return }
        items[last] = .reply(id: id, text: text, isLast: true, prompt: prompt)
    }
}
