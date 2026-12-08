import Foundation
import Testing

@testable import KargaKit

/// Android's watermark rules and resync decision; the outbox's absence check (spec §4.3); the cache store.
struct WatermarkAndOutboxTests {
    private func entry(_ text: String, state: DeliveryState, after: Int64? = 10, rowId: Int64? = nil, created: Date = Date(timeIntervalSince1970: 1_700_000_000)) -> OutboxEntry {
        OutboxEntry(sessionId: "fixture-session-0001", text: text, state: state, userRowId: rowId, afterRowId: after, createdAt: created)
    }

    private func userRow(_ rowId: Int64, _ text: String, at timestamp: Double? = nil) -> TranscriptRow {
        TranscriptRow(rowId: rowId, role: "user", text: text, timestamp: timestamp)
    }

    @Test
    func theWatermarkOnlyMovesForwardAndTheEpochDecides() async {
        let marks = InMemoryWatermarks()
        #expect(ResyncDecision.decide(storedEpoch: nil, readyEpoch: "a") == .fresh)
        #expect(ResyncDecision.decide(storedEpoch: "a", readyEpoch: "a") == .replay)
        #expect(ResyncDecision.decide(storedEpoch: "a", readyEpoch: "b") == .full)
        await marks.setEpoch("a")
        await marks.setSeq(sessionId: "s", seq: 7)
        await marks.setSeq(sessionId: "s", seq: 5)
        var snapshot = await marks.snapshot()
        #expect(snapshot.seq(for: "s") == 7, "a stale replayed seq never rewinds")
        await marks.clear(newEpoch: "b")
        snapshot = await marks.snapshot()
        #expect(snapshot.epoch == "b")
        #expect(snapshot.seqs.isEmpty, "a restart drops every watermark")
    }

    @Test
    func theOutboxIsFIFOWithACap() {
        var outbox = Outbox(capacity: 2)
        let one = entry("one", state: .parked)
        let two = entry("two", state: .parked)
        let first = outbox.add(one)
        let second = outbox.add(two)
        let third = outbox.add(entry("three", state: .parked))
        #expect(first && second)
        #expect(!third, "refused at the cap")
        #expect(outbox.entries.map(\.text) == ["one", "two"])
        #expect(Outbox.defaultCapacity == 256)
        outbox.mark(one.id, .sent, userRowId: 1)
        outbox.prune()
        #expect(outbox.entries.map(\.text) == ["two"])
    }

    @Test
    func anUnackedSendIsConfirmedByTheRowAfterIt() {
        let verdicts = OutboxAttribution.attribute(entries: [entry("hi", state: .checking)], rows: [userRow(11, "hi")], whole: true)
        #expect(verdicts.values.first == .sent(11))
    }

    @Test
    func anOlderRowWithTheSameTextIsNotTheSend() {
        let verdicts = OutboxAttribution.attribute(entries: [entry("hi", state: .checking, after: 10)], rows: [userRow(5, "hi"), userRow(9, "other")], whole: true)
        #expect(verdicts.values.first == .notSent, "a row before the send's anchor is not the send")
    }

    @Test
    func absenceNeedsAWholeTranscript() {
        #expect(OutboxAttribution.attribute(entries: [entry("hi", state: .checking)], rows: [], whole: false).values.first == .unknown)
        #expect(OutboxAttribution.attribute(entries: [entry("hi", state: .checking)], rows: [], whole: true).values.first == .notSent)
    }

    @Test
    func oneHermesRowSatisfiesOneSend() {
        let entries = [entry("hi", state: .checking, created: Date(timeIntervalSince1970: 1_700_000_000)), entry("hi", state: .checking, created: Date(timeIntervalSince1970: 1_700_000_100))]
        let verdicts = OutboxAttribution.attribute(entries: entries, rows: [userRow(11, "hi")], whole: true)
        #expect(verdicts[entries[0].id] == .sent(11), "the first send takes the row")
        #expect(verdicts[entries[1].id] == .notSent, "the second is proven absent: never two copies")
    }

    @Test
    func aRowFarInTimeFromTheSendIsNotTheSend() {
        let created = Date(timeIntervalSince1970: 1_700_000_000)
        let verdicts = OutboxAttribution.attribute(entries: [entry("hi", state: .checking, created: created)], rows: [userRow(11, "hi", at: 1_700_000_000 - 3600)], whole: true)
        #expect(verdicts.values.first == .notSent)
    }

    @Test
    func anAckedRowIDDecidesDirectly() {
        let present = OutboxAttribution.attribute(entries: [entry("hi", state: .checking, rowId: 11)], rows: [userRow(11, "hi")], whole: true)
        #expect(present.values.first == .sent(11))
        let parked = OutboxAttribution.attribute(entries: [entry("hi", state: .parked)], rows: [], whole: true)
        #expect(parked.values.first == .pending)
    }

    @Test
    func theStoreKeepsIdentitiesApart() async throws {
        let snapshot = SessionSnapshot(sessionId: "fixture-session-0001", title: "Cached", transcript: {
            var transcript = Transcript()
            transcript.rows = [TranscriptRow(rowId: 1, role: "user", text: "question")]
            transcript.whole = true
            return transcript
        }(), epoch: "epoch-a", latestSeq: 9)
        var outbox = Outbox()
        outbox.add(OutboxEntry(sessionId: "fixture-session-0001", text: "parked", state: .parked))

        let memory = InMemorySessionStore()
        try await memory.save(snapshot: snapshot)
        try await memory.save(outbox: outbox)
        #expect(try await memory.loadSnapshot() == snapshot)
        #expect(try await memory.loadOutbox().entries.map(\.text) == ["parked"])

        let root = FileManager.default.temporaryDirectory.appendingPathComponent("karga-store-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let dev = FileSessionStore(root: root.appendingPathComponent("dev", isDirectory: true))
        try await dev.save(snapshot: snapshot)
        try await dev.save(outbox: outbox)
        let loaded = try await dev.loadSnapshot()
        #expect(loaded?.sessionId == "fixture-session-0001")
        #expect(loaded?.transcript.rows.first?.text == "question")
        #expect(loaded?.epoch == "epoch-a")
        #expect(try await dev.loadOutbox().entries.first?.state == .parked)
        let other = FileSessionStore(root: root.appendingPathComponent("release", isDirectory: true))
        #expect(try await other.loadSnapshot() == nil, "never shared across identities")

        #expect(CacheLocation.identity(ServerAddress(host: "100.64.0.1", port: 8914)) == "100.64.0.1-8914")
        #expect(CacheLocation.identity(ServerAddress(host: "example.ts.net", port: 8904)) == "example.ts.net-8904")
        #expect(CacheLocation.identity(ServerAddress(host: "a b/c", port: 1)) == "a_b_c-1")
    }
}
