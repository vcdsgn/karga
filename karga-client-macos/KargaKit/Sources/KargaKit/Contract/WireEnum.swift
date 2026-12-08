/// A wire enum that never fails on a word it does not know: the value is kept as `unknown`, so a new status
/// from a newer Hermes costs nothing but the exact comparison.
public protocol WireEnum: Hashable, Sendable, Codable {
    init(wire: String)
    var wireValue: String { get }
}

extension WireEnum {
    public init(from decoder: Decoder) throws {
        let container = try decoder.singleValueContainer()
        self = Self(wire: try container.decode(String.self))
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        try container.encode(wireValue)
    }
}

/// `message.complete.status`.
public enum TurnStatus: WireEnum {
    case complete
    case error
    case interrupted
    case unknown(String)

    public init(wire: String) {
        switch wire {
        case "complete": self = .complete
        case "error": self = .error
        case "interrupted": self = .interrupted
        default: self = .unknown(wire)
        }
    }

    public var wireValue: String {
        switch self {
        case .complete: "complete"
        case .error: "error"
        case .interrupted: "interrupted"
        case .unknown(let value): value
        }
    }
}

/// `prompt.submit.result.status` as sent live; the older fixture's `accepted` decodes as `unknown`.
public enum PromptSubmitStatus: WireEnum {
    case streaming
    case queued
    case steered
    case redirected
    case unknown(String)

    public init(wire: String) {
        switch wire {
        case "streaming": self = .streaming
        case "queued": self = .queued
        case "steered": self = .steered
        case "redirected": self = .redirected
        default: self = .unknown(wire)
        }
    }

    public var wireValue: String {
        switch self {
        case .streaming: "streaming"
        case .queued: "queued"
        case .steered: "steered"
        case .redirected: "redirected"
        case .unknown(let value): value
        }
    }
}

/// `session.interrupt.result.status`.
public enum InterruptStatus: WireEnum {
    case interrupted
    case notInterrupted
    case unknown(String)

    public init(wire: String) {
        switch wire {
        case "interrupted": self = .interrupted
        case "not_interrupted": self = .notInterrupted
        default: self = .unknown(wire)
        }
    }

    public var wireValue: String {
        switch self {
        case .interrupted: "interrupted"
        case .notInterrupted: "not_interrupted"
        case .unknown(let value): value
        }
    }
}

/// `session.resume.result.status`.
public enum LiveSessionStatus: WireEnum {
    case idle
    case starting
    case waiting
    case working
    case streaming
    case resuming
    case unknown(String)

    public init(wire: String) {
        switch wire {
        case "idle": self = .idle
        case "starting": self = .starting
        case "waiting": self = .waiting
        case "working": self = .working
        case "streaming": self = .streaming
        case "resuming": self = .resuming
        default: self = .unknown(wire)
        }
    }

    public var wireValue: String {
        switch self {
        case .idle: "idle"
        case .starting: "starting"
        case .waiting: "waiting"
        case .working: "working"
        case .streaming: "streaming"
        case .resuming: "resuming"
        case .unknown(let value): value
        }
    }
}

/// The answers an `approval` request accepts (`choices`); the Mac sends one back through `approval.respond`.
public enum ApprovalChoice: WireEnum {
    case once
    case session
    case always
    case deny
    case unknown(String)

    public init(wire: String) {
        switch wire {
        case "once": self = .once
        case "session": self = .session
        case "always": self = .always
        case "deny": self = .deny
        default: self = .unknown(wire)
        }
    }

    public var wireValue: String {
        switch self {
        case .once: "once"
        case .session: "session"
        case .always: "always"
        case .deny: "deny"
        case .unknown(let value): value
        }
    }
}

/// `clarify.lock.result.status` and `request.answer.result.status`.
public enum ClarifyLockStatus: WireEnum {
    case ok
    case expired
    case unknown(String)

    public init(wire: String) {
        switch wire {
        case "ok": self = .ok
        case "expired": self = .expired
        default: self = .unknown(wire)
        }
    }

    public var wireValue: String {
        switch self {
        case .ok: "ok"
        case .expired: "expired"
        case .unknown(let value): value
        }
    }
}
