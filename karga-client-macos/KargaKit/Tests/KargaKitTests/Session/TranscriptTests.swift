import Foundation
import Testing

@testable import KargaKit

/// The transcript's merge rules: Hermes identity (`row_id`) decides, a replay never duplicates, a foreign
/// turn asks for the transcript, and a device that joined mid-turn splices where its text ends.
struct TranscriptTests {
    private func event(_ type: String, seq: Int64? = nil, _ payload: String) -> GatewayEventParams {
        GatewayEventParams(type: type, sessionId: "fixture-session-0001", seq: seq, payload: JSONValue.parseLenient(payload))
    }

    private func delta(_ text: String, offset: Int64, segment: Int64) -> GatewayEventParams {
        GatewayEventParams(type: GatewayEvents.messageDelta, sessionId: "fixture-session-0001", seq: 4, payload: ["text": .string(text), "offset": .int(offset), "segment": .int(segment)])
    }

    private func complete(user: Int64?, assistant: Int64?, text: String) -> GatewayEventParams {
        var persisted: [String: JSONValue] = ["row_ids": .array([user.map(JSONValue.int) ?? .null, assistant.map(JSONValue.int) ?? .null].filter { if case .null = $0 { return false }; return true })]
        if let user { persisted["user_row_id"] = .int(user) }
        if let assistant { persisted["final_assistant_row_id"] = .int(assistant) }
        let payload: JSONValue = ["text": .string(text), "persisted_turn": .object(persisted)]
        return event(GatewayEvents.messageComplete, seq: 5, payload.text)
    }

    private func message(_ rowId: Int64, _ role: String, _ text: String) -> TranscriptMessage {
        TranscriptMessage(role: role, rowId: rowId, text: text, timestamp: 1_700_000_000)
    }

    @Test
    func aReplayedCompleteDoesNotDuplicateTheStreamedRow() {
        var transcript = Transcript()
        // the device's own send, confirmed by the ack: the user row is there before the turn runs
        transcript.rows = [TranscriptRow(rowId: 3, role: "user", text: "question")]
        transcript.apply(event(GatewayEvents.messageStart, seq: 3, #"{"turn_id":"t1"}"#))
        transcript.apply(event(GatewayEvents.messageDelta, seq: 4, #"{"text":"Hello","offset":0,"segment":0}"#))
        transcript.apply(event(GatewayEvents.messageDelta, seq: 4, #"{"text":" world","offset":5,"segment":0}"#))
        #expect(transcript.inflight?.assistantText == "Hello world")
        transcript.apply(complete(user: 3, assistant: 4, text: "Hello world"))
        #expect(transcript.rows.map(\.rowId) == [3, 4])
        #expect(transcript.inflight == nil)
        // the same complete again, from a replay after a reconnect
        transcript.apply(complete(user: 3, assistant: 4, text: "Hello world"))
        transcript.apply(event(GatewayEvents.messageDelta, seq: 4, #"{"text":"late","offset":11,"segment":0}"#))
        #expect(transcript.rows.map(\.rowId) == [3, 4], "still one assistant row: \(transcript.rows)")
        #expect(transcript.inflight == nil, "a delta after the complete is nothing")
    }

    @Test
    func aJoinedTurnContinuesWhereTheRowsEnd() {
        var transcript = Transcript()
        transcript.adoptInflight(InflightTurn(user: nil, assistant: "Hel", streaming: true))
        transcript.streamingTurnID = "t1"
        transcript.apply(delta("lo", offset: 3, segment: 0))
        #expect(transcript.inflight?.assistantText == "Hello")
        // a piece the rows hold already, and one that leaves a hole, are nothing: the rows decide at the end
        #expect(transcript.apply(delta("H", offset: 0, segment: 0)) == .unchanged)
        #expect(transcript.apply(delta("far", offset: 9, segment: 0)) == .unchanged)
        #expect(transcript.inflight?.assistantText == "Hello")
    }

    @Test
    func offsetsCountUTF16Units() {
        var transcript = Transcript()
        // four graphemes, five UTF-16 units
        transcript.adoptInflight(InflightTurn(user: nil, assistant: "Hi \u{1F44B}", streaming: true))
        transcript.streamingTurnID = "t1"
        transcript.apply(delta(" there", offset: 5, segment: 0))
        #expect(transcript.inflight?.assistantText == "Hi \u{1F44B} there")
        // a piece the rows hold already, at an offset that by grapheme count sat inside the emoji
        transcript.apply(delta("…", offset: 3, segment: 0))
        #expect(transcript.inflight?.assistantText == "Hi \u{1F44B} there", "a piece the rows hold is nothing, wherever its offset falls")
    }

    @Test
    func aCommentaryBesideToolCallsStaysAndTheAnswerGoesOnAfterIt() {
        var transcript = Transcript()
        transcript.apply(event(GatewayEvents.messageStart, seq: 3, #"{"turn_id":"t1"}"#))
        transcript.apply(delta("Let me check", offset: 0, segment: 0))
        // the commentary closes the first segment; the answer streams as the next one, from offset 0
        transcript.apply(event(GatewayEvents.messageInterim, seq: 4, #"{"text":"Let me check"}"#))
        transcript.apply(delta("It is ", offset: 0, segment: 1))
        transcript.apply(delta("42.", offset: 6, segment: 1))
        #expect(transcript.inflight?.assistantText == "Let me checkIt is 42.", "the commentary is not replaced by the answer")
    }

    @Test
    func aSecondCommentaryDoesNotEraseTheFirst() {
        var transcript = Transcript()
        transcript.apply(event(GatewayEvents.messageStart, seq: 3, #"{"turn_id":"t1"}"#))
        transcript.apply(delta("One ", offset: 0, segment: 0))
        transcript.apply(event(GatewayEvents.messageInterim, seq: 4, #"{"text":"One "}"#))
        transcript.apply(delta("two ", offset: 0, segment: 1))
        transcript.apply(event(GatewayEvents.messageInterim, seq: 5, #"{"text":"two "}"#))
        transcript.apply(delta("done.", offset: 0, segment: 2))
        #expect(transcript.inflight?.assistantText == "One two done.")
    }

    @Test
    func aTurnJoinedAfterASealTakesTheNextSegmentFromItsStart() {
        var transcript = Transcript()
        transcript.adoptInflight(InflightTurn(user: nil, assistant: "Let me check", streaming: true))
        transcript.streamingTurnID = "t1"
        transcript.apply(event(GatewayEvents.messageInterim, seq: 4, #"{"text":"Let me check"}"#))
        transcript.apply(delta("It is ", offset: 0, segment: 1))
        transcript.apply(delta("42.", offset: 6, segment: 1))
        #expect(transcript.inflight?.assistantText == "Let me checkIt is 42.")
        #expect(transcript.apply(delta("late", offset: 20, segment: 1)) == .unchanged, "a hole waits for the rows")
        #expect(transcript.inflight?.assistantText == "Let me checkIt is 42.")
    }

    @Test
    func aTurnJoinedMidSegmentIsPlacedByTheFirstPiece() {
        var transcript = Transcript()
        // the commentary (13 units), then the answer's first three: the rows end inside the answer's segment
        transcript.adoptInflight(InflightTurn(user: nil, assistant: "Let me checkIt ", streaming: true))
        transcript.streamingTurnID = "t1"
        transcript.apply(delta("is ", offset: 3, segment: 1))
        transcript.apply(delta("42.", offset: 6, segment: 1))
        #expect(transcript.inflight?.assistantText == "Let me checkIt is 42.")
        // a piece of the sealed segment, re-streamed: inside what the screen holds
        #expect(transcript.apply(delta("check", offset: 8, segment: 0)) == .unchanged)
        #expect(transcript.inflight?.assistantText == "Let me checkIt is 42.")
    }

    @Test
    func aStoredTranscriptWithoutTheStreamDecodes() {
        let stored = #"{"rows":[],"inflight":{"assistant":"so far","streaming":true},"streamingTurnID":"t1","completedTurnIDs":[],"whole":false,"notices":[]}"#
        let transcript = try? JSONDecoder().decode(Transcript.self, from: Data(stored.utf8))
        #expect(transcript?.inflight?.assistantText == "so far", "a snapshot from before the stream was kept loads")
    }

    @Test
    func replaceConfirmedKeepsPendingRowsAndKeysByID() {
        var transcript = Transcript()
        transcript.rows = [
            TranscriptRow(rowId: 1, role: "user", text: "question"),
            TranscriptRow(role: "user", text: "pending send", state: .pending, entryID: "e1"),
        ]
        transcript.replaceConfirmed(with: [message(1, "user", "question"), message(2, "assistant", "answer")], whole: true)
        #expect(transcript.rows.map(\.rowId) == [1, 2, nil])
        #expect(transcript.rows.last?.entryID == "e1", "the pending send survives the refetch")
        #expect(transcript.whole)
        #expect(transcript.maxConfirmedRowID == 2)
    }

    @Test
    func aForeignTurnAsksForTheTranscript() {
        var transcript = Transcript()
        transcript.rows = [TranscriptRow(rowId: 2, role: "assistant", text: "earlier")]
        transcript.apply(event(GatewayEvents.messageStart, #"{"turn_id":"t9"}"#))
        #expect(transcript.apply(complete(user: 3, assistant: 4, text: "sure")) == .needsTranscript, "F-B: the user's row never rode an event")
        #expect(transcript.rows.map(\.rowId) == [2, 4], "the assistant row is placed; the user's is owed")
    }

    @Test
    func aCompleteConfirmsTheDevicesOwnPendingSendByRowID() {
        var transcript = Transcript()
        transcript.rows = [TranscriptRow(role: "user", text: "mine", state: .pending, entryID: "e1")]
        transcript.apply(event(GatewayEvents.messageStart, #"{"turn_id":"t2"}"#))
        #expect(transcript.apply(complete(user: 7, assistant: 8, text: "ok")) == .changed)
        let row = transcript.rows.first { $0.rowId == 7 }
        #expect(row?.text == "mine", "the local row took Hermes' row id")
        #expect(row?.state == .confirmed)
        #expect(row?.id == "row-7")
        #expect(transcript.rows.map(\.rowId) == [7, 8])
    }

    @Test
    func aCompleteWithoutPersistedTurnsStillConfirmsTheStreamedRow() {
        var transcript = Transcript()
        transcript.apply(event(GatewayEvents.messageStart, #"{"turn_id":"t3"}"#))
        transcript.apply(event(GatewayEvents.messageDelta, #"{"text":"short","offset":0}"#))
        transcript.apply(event(GatewayEvents.messageComplete, seq: 2, #"{"text":"short","status":"completed"}"#))
        #expect(transcript.rows.count == 1)
        #expect(transcript.rows.first?.text == "short")
        #expect(transcript.rows.first?.state == .confirmed)
        #expect(transcript.rows.first?.turnID == "t3")
    }

    @Test
    func resolvingALocalRowNeverLeavesTwoCopies() {
        var transcript = Transcript()
        transcript.rows = [
            TranscriptRow(rowId: 5, role: "user", text: "hi"),
            TranscriptRow(role: "user", text: "hi", state: .checking, entryID: "e1"),
        ]
        transcript.resolveLocal(entryID: "e1", verdict: .sent(5))
        #expect(transcript.rows.map(\.rowId) == [5], "the Hermes row already there stands for the send")
        transcript.rows.append(TranscriptRow(role: "user", text: "again", state: .checking, entryID: "e2"))
        transcript.resolveLocal(entryID: "e2", verdict: .sent(6))
        #expect(transcript.rows.map(\.rowId) == [5, 6])
        transcript.resolveLocal(entryID: "e2", verdict: .notSent)
        #expect(transcript.rows.last?.state == .confirmed, "a confirmed row is not undone")
    }

    @Test
    func theEndIsTheTurnInFlightElseTheLastShownRow() {
        var transcript = Transcript()
        #expect(transcript.endRowID == nil, "an empty transcript has no end")
        transcript.rows = [
            TranscriptRow(rowId: 1, role: "user", text: "question"),
            TranscriptRow(rowId: 2, role: "assistant", text: "answer"),
        ]
        #expect(transcript.shownRows.map(\.rowId) == [1, 2])
        #expect(transcript.endRowID == "row-2")
        // an interrupted turn that wrote nothing leaves an empty assistant row: the window neither shows it
        // nor ends on it
        transcript.rows += [
            TranscriptRow(rowId: 3, role: "user", text: "next question"),
            TranscriptRow(rowId: 4, role: "assistant", text: ""),
        ]
        #expect(transcript.shownRows.map(\.rowId) == [1, 2, 3])
        #expect(transcript.endRowID == "row-3", "a question nothing has answered yet is the end")
        // a send the device is still placing ends the transcript until it is confirmed
        transcript.rows += [TranscriptRow(role: "user", text: "pending send", state: .pending, entryID: "e1")]
        #expect(transcript.endRowID == "local-e1")
        // a turn in flight ends it
        transcript.adoptInflight(InflightTurn(user: nil, assistant: "Hel", streaming: true))
        #expect(transcript.endRowID == Transcript.inflightRowID)
    }
}
