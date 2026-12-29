import Foundation

/// What a close or a failure means for the connection (Android's `CloseCodes.kt`): retry at once, retry with
/// backoff, or halt and show the state. Only the dashboard's own refusals halt.
public enum CloseCodes {
    public static let upstreamUnavailable = 1011
    public static let dashboardAuthRejected = 4401
    public static let dashboardChatDisabled = 4403
    public static let normal = 1000
    public static let goingAway = 1001

    public enum Action: String, Sendable, Hashable {
        case retryNow
        case retryBackoff
        case halt
    }

    public struct Verdict: Sendable, Hashable {
        public let action: Action
        /// For the log. Never the server's text beyond the close reason.
        public let detail: String
        public let trouble: ConnectionTrouble

        public init(_ action: Action, _ detail: String, _ trouble: ConnectionTrouble = .unreachable) {
            self.action = action
            self.detail = detail
            self.trouble = trouble
        }
    }

    /// The server closed the socket with this code.
    public static func onClosed(code: Int, reason: String) -> Verdict {
        switch code {
        case upstreamUnavailable: Verdict(.retryNow, "upstream unavailable (\(reason))", .hermesDown)
        case dashboardAuthRejected: Verdict(.halt, "dashboard auth rejected (4401)", .hermesDown)
        case dashboardChatDisabled: Verdict(.halt, "dashboard chat disabled (4403)", .hermesDown)
        default: Verdict(.retryBackoff, "closed \(code) (\(reason))")
        }
    }

    public static func isAuthReject(_ failure: TransportFailure?) -> Bool {
        failure == .handshake(.pairingRejected) || failure?.httpStatus == 401
    }

    /// The socket could not be opened or dropped without a close code.
    public static func onFailure(_ failure: TransportFailure) -> Verdict {
        switch failure {
        case .deviceKeyUnavailable:
            Verdict(.halt, "device key unavailable")
        case .handshake(.pairingRejected):
            Verdict(.halt, "device not paired", .unpaired)
        case .upgradeFailed(401), .handshake(.fetchFailed(401)):
            Verdict(.halt, "auth rejected (401)", .unpaired)
        case .handshake(.rateLimited), .upgradeFailed(429), .handshake(.fetchFailed(429)):
            Verdict(.retryBackoff, "rate limited (429)")
        default:
            Verdict(.retryBackoff, failure.logDescription)
        }
    }
}

/// Why a transport stopped, as an enum so the owner can hold it, compare it and log it without the error's
/// private detail.
public enum TransportFailure: Error, Sendable, Hashable, LocalizedError {
    case handshake(HandshakeError)
    case deviceKeyUnavailable
    /// The `/ws` upgrade was refused with this HTTP status.
    case upgradeFailed(status: Int)
    /// The socket failed or dropped; `detail` is a category, never a message with an address in it.
    case socket(detail: String)
    case cancelled

    public var httpStatus: Int? {
        switch self {
        case .upgradeFailed(let status): status
        case .handshake(.fetchFailed(let status)): status
        default: nil
        }
    }

    public var handshakeError: HandshakeError? {
        if case .handshake(let error) = self { return error }
        return nil
    }

    /// One line for the log: the category, and for a socket failure the error's own short description.
    public var logDescription: String {
        switch self {
        case .handshake(let error): error.errorDescription ?? "handshake failed"
        case .deviceKeyUnavailable: "device key unavailable"
        case .upgradeFailed(let status): "websocket upgrade failed: HTTP \(status)"
        case .socket(let detail): detail
        case .cancelled: "cancelled"
        }
    }

    public var errorDescription: String? {
        logDescription
    }
}
