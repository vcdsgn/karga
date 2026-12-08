import Foundation

/// Per-session `seq` watermark and the `replay_epoch` (Android's `Watermarks.kt`, PROTOCOL.md §reconnect).
/// Drives `session.events.since {last_seen}` on reconnect and a full re-sync when the epoch changes.
/// What the store holds: the epoch (`nil` until the first `gateway.ready`) and each session's highest seq.
public struct WatermarkSnapshot: Sendable, Hashable, Codable {
    public var epoch: String?
    public var seqs: [String: Int64]

    public init(epoch: String? = nil, seqs: [String: Int64] = [:]) {
        self.epoch = epoch
        self.seqs = seqs
    }

    public func seq(for sessionId: String) -> Int64? {
        seqs[sessionId]
    }
}

public protocol WatermarkStore: Sendable {
    func snapshot() async -> WatermarkSnapshot
    func setEpoch(_ epoch: String) async
    /// Only moves forward: a stale replayed seq never rewinds the watermark.
    func setSeq(sessionId: String, seq: Int64) async
    /// The epoch changed (gateway restart): every watermark goes, the new epoch stays.
    func clear(newEpoch: String) async
}

public actor InMemoryWatermarks: WatermarkStore {
    private var value = WatermarkSnapshot()

    public init() {}

    public func snapshot() async -> WatermarkSnapshot {
        value
    }

    public func setEpoch(_ epoch: String) async {
        value.epoch = epoch
    }

    public func setSeq(sessionId: String, seq: Int64) async {
        if (value.seqs[sessionId] ?? Int64.min) < seq {
            value.seqs[sessionId] = seq
        }
    }

    public func clear(newEpoch: String) async {
        value = WatermarkSnapshot(epoch: newEpoch)
    }
}

/// What to do on `gateway.ready` (Android's `ResyncPolicy`).
public enum ResyncDecision: Sendable, Hashable {
    /// Never connected before: nothing to replay; keep the epoch.
    case fresh
    /// Same epoch: `session.events.since` from each watermark.
    case replay
    /// The gateway restarted: the ring is empty under a new epoch; re-sync from scratch.
    case full

    public static func decide(storedEpoch: String?, readyEpoch: String) -> ResyncDecision {
        guard let storedEpoch else { return .fresh }
        return storedEpoch == readyEpoch ? .replay : .full
    }
}
