import Foundation

/// How far a parked send has got.
public enum DeliveryState: String, Sendable, Hashable, Codable {
    /// Not sent yet: it waits on this Mac for the connection, or for the reply that runs.
    case parked
    /// On the wire, waiting for the ack.
    case sending
    /// The socket went before the ack: "Checking delivery…", replay and transcript decide.
    case checking
    /// Hermes wrote the row.
    case sent
    /// Proven absent from a whole transcript: "Not sent · Send again".
    case notSent
    /// Neither proven: "Delivery unknown" with "Check again".
    case unknown

    public var isResolved: Bool {
        self == .sent || self == .notSent || self == .unknown
    }
}

public struct OutboxEntry: Sendable, Hashable, Codable, Identifiable {
    public var id: String
    /// The runtime id the send went to; empty while the chat it starts does not exist yet (BL-76).
    public var sessionId: String
    /// The chat's stored id, which outlives the runtime id. `nil` in a file of an earlier build.
    public var chat: String?
    public var text: String
    public var state: DeliveryState
    /// The row Hermes acked, when the ack arrived.
    public var userRowId: Int64?
    /// The last confirmed row before the send: Hermes' row for this send must have a higher id. This is what
    /// keeps an unacked send from being matched to an older row with the same text.
    public var afterRowId: Int64?
    public var createdAt: Date
    public var attempts: Int

    public init(id: String = UUID().uuidString, sessionId: String, chat: String? = nil, text: String, state: DeliveryState, userRowId: Int64? = nil, afterRowId: Int64? = nil,
                createdAt: Date = Date(), attempts: Int = 1) {
        self.id = id
        self.sessionId = sessionId
        self.chat = chat
        self.text = text
        self.state = state
        self.userRowId = userRowId
        self.afterRowId = afterRowId
        self.createdAt = createdAt
        self.attempts = attempts
    }

    /// Whether this send waits for a chat that does not exist yet.
    public var awaitsChat: Bool {
        sessionId.isEmpty
    }

    public var isUnresolved: Bool {
        state == .checking || state == .unknown
    }
}

/// The sends not yet confirmed, FIFO, with a cap (Android's `Outbox`, 256).
public struct Outbox: Sendable, Hashable, Codable {
    public static let defaultCapacity = 256

    public private(set) var entries: [OutboxEntry] = []
    public let capacity: Int

    public init(capacity: Int = Outbox.defaultCapacity) {
        self.capacity = capacity
    }

    /// Adds FIFO; `false` (and refused) when the cap is hit.
    @discardableResult
    public mutating func add(_ entry: OutboxEntry) -> Bool {
        guard entries.count < capacity else { return false }
        entries.append(entry)
        return true
    }

    public var count: Int {
        entries.count
    }

    public var isEmpty: Bool {
        entries.isEmpty
    }

    public subscript(id: String) -> OutboxEntry? {
        entries.first { $0.id == id }
    }

    public var unresolved: [OutboxEntry] {
        entries.filter(\.isUnresolved)
    }

    public var parked: [OutboxEntry] {
        entries.filter { $0.state == .parked }
    }

    public mutating func mark(_ id: String, _ state: DeliveryState, userRowId: Int64? = nil) {
        guard let index = entries.firstIndex(where: { $0.id == id }) else { return }
        entries[index].state = state
        if let userRowId {
            entries[index].userRowId = userRowId
        }
    }

    /// The chat these sends started exists now.
    public mutating func place(sessionId: String, chat: String) {
        for index in entries.indices where entries[index].awaitsChat {
            entries[index].sessionId = sessionId
            entries[index].chat = chat
        }
    }

    public mutating func remove(_ id: String) {
        entries.removeAll { $0.id == id }
    }

    /// Drops the confirmed sends: the outbox holds what still needs a socket, a decision or the user's
    /// "Send again".
    public mutating func prune() {
        entries.removeAll { $0.state == .sent }
    }
}

/// Decides an unacked send against Hermes' transcript: present → confirmed; absent → not sent;
/// still unknown → unknown. Never two copies: a Hermes row satisfies at most one send.
public enum OutboxAttribution {
    public enum Verdict: Sendable, Hashable {
        case pending
        case checking
        case sent(Int64)
        case notSent
        case unknown
    }

    /// `entries` in arrival order, with their states; `rows` the device's transcript; `whole` whether that
    /// transcript is complete enough to prove an absence.
    public static func attribute(entries: [OutboxEntry], rows: [TranscriptRow], whole: Bool, now: Date = Date(), skew: TimeInterval = 300) -> [String: Verdict] {
        var verdicts: [String: Verdict] = [:]
        var taken = Set<Int64>(entries.compactMap(\.userRowId))
        let userRows = rows.filter { $0.isUser && $0.rowId != nil }.sorted { ($0.rowId ?? 0) < ($1.rowId ?? 0) }
        for entry in entries {
            switch entry.state {
            case .sent:
                verdicts[entry.id] = .sent(entry.userRowId ?? 0)
            case .notSent:
                verdicts[entry.id] = .notSent
            case .parked:
                verdicts[entry.id] = .pending
            case .sending, .checking, .unknown:
                if let rowId = entry.userRowId {
                    verdicts[entry.id] = rows.contains { $0.rowId == rowId } || !whole ? .sent(rowId) : (now.timeIntervalSince(entry.createdAt) > skew ? .sent(rowId) : .unknown)
                    continue
                }
                let floor = entry.afterRowId ?? Int64.min
                if let match = userRows.first(where: { row in
                    let rowId = row.rowId ?? 0
                    return rowId > floor && !taken.contains(rowId) && row.text == entry.text && matches(row.timestamp, entry.createdAt, skew)
                }) {
                    taken.insert(match.rowId ?? 0)
                    verdicts[entry.id] = .sent(match.rowId ?? 0)
                } else {
                    verdicts[entry.id] = whole ? .notSent : .unknown
                }
            }
        }
        return verdicts
    }

    /// A Hermes row counts for a send made within `skew` of it, when both times are known.
    static func matches(_ timestamp: Double?, _ createdAt: Date, _ skew: TimeInterval) -> Bool {
        guard let timestamp else { return true }
        return abs(TimeInterval(timestamp) - createdAt.timeIntervalSince1970) <= skew
    }
}
