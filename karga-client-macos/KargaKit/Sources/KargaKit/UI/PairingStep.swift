import Foundation

/// Where the pairing screens stand (M01 to M04).
public enum PairingStep: Sendable, Hashable {
    case welcome
    /// The link is asked for. `expired`: the one before had.
    case link(expired: Bool)
    /// The person checks the server before anything is sent to it.
    case confirm(PairingOffer)
    case joining(PairingOffer)
    case failed(PairingOffer, PairingTrouble)
    /// Paired; the window waits for Start Chatting.
    case joined(PairingOffer)
}

public enum PairingTrouble: Sendable, Hashable {
    case unreachable
    case keyRefused
    case inactive
    case refused
    case tooManyTries

    init(_ refusal: PairingRefusal) {
        self = switch refusal {
        case .signatureRejected: .keyRefused
        case .noSession, .expired: .inactive
        case .badRequest, .alreadyPaired: .refused
        case .rateLimited: .tooManyTries
        }
    }
}

extension PairingOffer {
    public var server: ServerAddress { ServerAddress(host: host, port: port) }
}

extension ServerAddress {
    /// The server's name as the window says it: the first part of a machine's name, an address whole.
    public var name: String {
        let isAddress = host.contains(":") || host.allSatisfy { $0.isNumber || $0 == "." }
        return isAddress ? host : host.split(separator: ".").first.map(String.init) ?? host
    }
}

/// Why there is no connection, as far as the window needs to know.
public enum ConnectionTrouble: Sendable, Hashable {
    /// This Mac has no network.
    case offline
    /// The server answers and its Hermes does not.
    case hermesDown
    /// The server no longer knows this Mac's key.
    case unpaired
    case unreachable
}
