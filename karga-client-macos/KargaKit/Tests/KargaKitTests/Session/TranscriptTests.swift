import Foundation
import Testing

@testable import KargaKit

/// The transcript's merge rules: Hermes identity (`row_id`) decides, a replay never duplicates, a foreign
/// turn asks for the transcript, and a device that joined mid-turn splices where its text ends.
struct TranscriptTests {
    private func event(_ type: String, seq: Int64? = nil, _ payload: String) -> GatewayEventParams {
        GatewayEventParams(type: type, sessionId: "fixture-session-0001", seq: seq, payload: JSONValue.parseLenient(payload))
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
    func aSpliceContinuesWhereTheInflightTextEnds() {
        var transcript = Transcript()
        transcript.inflight = InflightTurn(user: nil, assistant: "Hel", streaming: true)
        transcript.streamingTurnID = "t1"
        transcript.apply(event(GatewayEvents.messageDelta, #"{"text":"lo","offset":3}"#))
        #expect(transcript.inflight?.assistantText == "Hello")
        transcript.apply(event(GatewayEvents.messageDelta, #"{"text":"x","offset":1}"#))
        #expect(transcript.inflight?.assistantText == "Hx", "a delta at an offset inside the text replaces from there")
        transcript.apply(event(GatewayEvents.messageDelta, #"{"text":"!","offset":99}"#))
        #expect(transcript.inflight?.assistantText == "Hx!", "an offset past a gap appends; the complete carries the truth")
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
}
