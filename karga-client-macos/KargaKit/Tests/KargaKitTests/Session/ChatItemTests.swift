import Foundation
import Testing

@testable import KargaKit

/// What the window draws for a stored chat and for a turn as it runs (BL-50, BL-78, BL-80).
struct ChatItemTests {
    private func event(_ type: String, _ payload: JSONValue) -> GatewayEventParams {
        GatewayEventParams(type: type, sessionId: nil, seq: nil, payload: payload)
    }

    private func running() -> Transcript {
        var transcript = Transcript()
        transcript.rows = [TranscriptRow(rowId: 1, role: "user", text: "do it")]
        transcript.apply(event("message.start", ["turn_id": "t"]))
        return transcript
    }

    /// The items in short: their kind and their words.
    private func short(_ transcript: Transcript) -> [String] {
        transcript.items.map { item in
            switch item {
            case .user(let row): "user \(row.text)"
            case .reply(_, let text, let isLast, _): "\(isLast ? "last" : "reply") \(text)"
            case .reasoning(_, let text): "reasoning \(text)"
            case .tool(_, let tool): "tool \(tool.title) · \(tool.meta)"
            case .notice(_, let headline, let detail): "notice \(headline)\(detail.map { " + \($0)" } ?? "")"
            case .failed(_, let reason, let prompt): "failed \(reason) ? \(prompt ?? "")"
            case .interrupted: "interrupted"
            case .working(_, let line, let reasoning): "working \(line ?? "") \(reasoning)"
            }
        }
    }

    @Test
    func aStoredChatShowsItsCallsNotesAndFailures() throws {
        let rows: [JSONValue] = [
            ["role": "user", "row_id": 1, "text": "check"],
            ["role": "assistant", "row_id": 2, "text": "Looking.", "reasoning": "hm"],
            ["role": "tool", "name": "terminal", "tool_call_id": "c1", "context": "df -h", "content": #"{"output":"full","exit_code":0,"error":null}"#],
            ["role": "tool", "name": "read_file", "tool_call_id": "c2", "args": ["path": "/etc/hosts"], "content": "hosts"],
            ["role": "assistant", "row_id": 5, "text": "Done."],
            ["role": "user", "row_id": 6, "text": "[System note: Background process ended]\nexit 0"],
            ["role": "user", "row_id": 7, "text": "again"],
            ["role": "assistant", "row_id": 8, "text": "Your request was not processed.", "display_kind": "failed_turn",
             "display_metadata": ["error": "Rate limited\nDetails: 429\nWait a moment, then /retry."]],
        ]
        var transcript = Transcript()
        let messages = try rows.map { try $0.decoding(as: TranscriptMessage.self) }
        transcript.replaceConfirmed(with: messages, whole: true)
        #expect(short(transcript) == ["user check", "reasoning hm", "reply Looking.", "tool Ran df -h · ", "tool Read /etc/hosts · ", "last Done.",
                                      "notice Background process ended + exit 0", "user again", "failed Rate limited\nDetails: 429 ? again"])
        transcript.replaceConfirmed(with: messages, whole: true)
        #expect(transcript.rows.count == rows.count, "a call without a row id is not kept beside itself")
        #expect(Set(transcript.items.map(\.id)).count == transcript.items.count)
        guard case .tool(_, let command) = transcript.items[3] else { return }
        #expect(command.output == "full")
        #expect(command.input == "df -h")
    }

    @Test
    func aCompactionsSummaryIsANoteUnderEitherNameAndAHiddenRowIsNotShown() {
        for role in ["user", "assistant"] {
            var transcript = Transcript()
            transcript.rows = [TranscriptRow(rowId: 1, role: role, text: "[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns."),
                               TranscriptRow(rowId: 2, role: "assistant", text: "Done."),
                               TranscriptRow(rowId: 3, role: "user", text: "scaffolding", displayKind: "hidden")]
            #expect(short(transcript) == ["notice Context compaction + [CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns.", "last Done."])
        }
    }

    @Test
    func aRunningTurnShowsItsCallsBetweenItsWordsAndKeepsThemWhenItEnds() {
        var turn = running()
        #expect(short(turn) == ["user do it", "working  "])
        turn.apply(event("reasoning.delta", ["text": "let me see"]))
        #expect(short(turn).last == "working  let me see")
        turn.apply(event("message.delta", ["text": "I look first.", "turn_id": "t", "segment": 0, "offset": 0]))
        turn.apply(event("message.interim", ["text": "I look first."]))
        turn.apply(event("tool.start", ["tool_id": "c1", "name": "terminal", "args": ["command": "ls /srv"]]))
        #expect(short(turn) == ["user do it", "reply I look first.", "tool Running ls /srv · Running…"])
        turn.apply(event("tool.complete", ["tool_id": "c1", "name": "terminal", "duration_s": 1.24, "result": ["output": "", "exit_code": 2, "error": "no such directory"]]))
        #expect(short(turn) == ["user do it", "reply I look first.", "tool Ran ls /srv · Exit 2", "working  let me see"])
        turn.apply(event("message.delta", ["text": "Nothing ", "turn_id": "t", "segment": 1, "offset": 0]))
        turn.apply(event("message.delta", ["text": "there.", "turn_id": "t", "segment": 1, "offset": 8]))
        let ended = ["user do it", "reply I look first.", "tool Ran ls /srv · Exit 2", "last Nothing there."]
        turn.apply(event("message.complete", ["text": "Nothing there.", "status": "complete"]))
        #expect(short(turn) == ended)
        #expect(turn.inflight == nil)
    }

    @Test
    func aWaitOnTheProviderIsSaidAndAFailureHasItsReasonAndNoEmptyReply() {
        var turn = running()
        turn.apply(event("thinking.delta", ["text": "⏳ Rate limited — retrying in 30s (attempt 2/5)"]))
        #expect(short(turn).last == "working ⏳ Rate limited — retrying in 30s (attempt 2/5) ")
        turn.apply(event("thinking.delta", ["text": ""]))
        #expect(short(turn).last == "working  ")
        turn.apply(event("status.update", ["kind": "fallback", "text": "⚠ Fallback active"]))
        #expect(turn.waitLine == "⚠ Fallback active")
        turn.apply(event("status.update", ["kind": "goal", "text": "not a wait"]))
        #expect(turn.waitLine == "⚠ Fallback active")
        turn.apply(event("message.complete", ["text": "", "status": "error", "error": "Rate limited\nSend /retry, or switch with /model."]))
        #expect(short(turn) == ["user do it", "failed Rate limited ? do it"])
        #expect(turn.waitLine == nil)
    }

    /// Another device's turn has its rows read as it starts; what was heard meanwhile is in none of them.
    @Test
    func rowsReadAsATurnRunsKeepWhatWasHeardOfIt() {
        var turn = running()
        turn.apply(event("tool.start", ["tool_id": "c1", "name": "terminal", "args": ["command": "ls"]]))
        turn.apply(event("thinking.delta", ["text": "waiting"]))
        turn.adoptInflight(InflightTurn(user: "do it", assistant: "So far.", streaming: true))
        #expect(short(turn) == ["user do it", "reply So far.", "tool Running ls · Running…", "working waiting "])
        var fresh = Transcript()
        fresh.adoptInflight(InflightTurn(user: "do it", assistant: "", streaming: true))
        #expect(short(fresh) == ["working  "])
    }

    @Test
    func aFailureHermesSaysNothingOfAndAStopAreToldApart() {
        var failed = running()
        failed.apply(event("message.delta", ["text": "half", "turn_id": "t", "segment": 0, "offset": 0]))
        failed.apply(event("message.complete", ["status": "error"]))
        #expect(short(failed) == ["user do it", "reply half", "failed Reply failed. Your message is still here. ? do it"])

        var stopped = running()
        stopped.apply(event("tool.start", ["tool_id": "c1", "name": "web_search", "args": ["query": "x"]]))
        stopped.apply(event("message.complete", ["text": "", "status": "interrupted"]))
        #expect(short(stopped) == ["user do it", "tool Searched x · Stopped", "interrupted"])
    }

    @Test
    func aLongOutputKeepsItsTwoEnds() {
        let bounded = ToolRun.bounded(String(repeating: "a", count: 9_000) + String(repeating: "b", count: 9_000))
        #expect(bounded.hasPrefix("aaa") && bounded.hasSuffix("bbb"))
        #expect(bounded.contains("\n… 2,000 characters left out …\n"))
        #expect(ToolRun.bounded("\u{1B}[31mred\u{1B}[0m") == "red")
        #expect([0.31, 9.96, 45.2, 120, 123].map(ToolRun.time) == ["0.3 s", "10.0 s", "45 s", "2 m", "2 m 3 s"])
    }
}
