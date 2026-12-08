import CryptoKit
import Foundation

/// The chat handshake with karga-core (kargachat.md §2, Android's `SidecarHandshake.kt`): `GET /challenge` gives
/// a nonce, the device signs `"karga-hs1"` followed by the nonce text, and the `/ws` upgrade carries the key,
/// the nonce and the signature as `X-Karga-*` headers.
public enum SidecarHandshake {
    public static let signingPrefix = "karga-hs1"
    public static let headerDevice = "X-Karga-Device"
    public static let headerNonce = "X-Karga-Nonce"
    public static let headerSig = "X-Karga-Sig"
    public static let challengePath = "/challenge"
    public static let webSocketPath = "/ws"

    /// Exactly what is signed: the prefix's UTF-8 bytes, then the nonce string's UTF-8 bytes. The nonce is
    /// signed as text, never as its decoded bytes.
    public static func signedBytes(_ nonce: String) -> Data {
        Data(signingPrefix.utf8) + Data(nonce.utf8)
    }

    /// The three headers of the upgrade.
    public static func headers(key: some DeviceKeySigner, nonce: String) throws -> [String: String] {
        [
            headerDevice: key.publicKeyBase64,
            headerNonce: nonce,
            headerSig: try key.sign(signedBytes(nonce)).base64EncodedString(),
        ]
    }

    /// The nonce of a challenge body `{"nonce": "..."}`. Android reads the primitive's content, so a string,
    /// a number or a boolean all read as their text; an object or an array does not.
    public static func parseNonce(_ body: String) throws -> String {
        guard let json = JSONValue.parseLenient(body), case .object(let fields) = json else {
            throw HandshakeError.malformedChallengeBody(keys: [])
        }
        guard let nonce = fields["nonce"], let content = nonce.primitiveContent else {
            throw HandshakeError.malformedChallengeBody(keys: fields.keys.sorted())
        }
        return content
    }

    public static func challengeURL(for server: ServerAddress) -> URL? {
        URL(string: "http://\(server.host):\(server.port)\(challengePath)")
    }

    public static func webSocketURL(for server: ServerAddress) -> URL? {
        URL(string: "ws://\(server.host):\(server.port)\(webSocketPath)")
    }
}

public enum HandshakeError: Error, Sendable, Hashable, LocalizedError {
    /// `401` on `/challenge`: this device key is not paired with the server. Nothing to retry.
    case pairingRejected
    /// `429` on `/challenge`: the server is rate limiting this address.
    case rateLimited
    /// Any other status on `/challenge`.
    case fetchFailed(status: Int)
    /// The body did not read as `{"nonce": ...}`; only the key names are kept, never the body.
    case malformedChallengeBody(keys: [String])
    case emptyChallengeBody
    /// The key could not sign: the seed is missing or the store is unreadable.
    case deviceKeyUnavailable

    public var errorDescription: String? {
        switch self {
        case .pairingRejected: "device key not paired (401)"
        case .rateLimited: "challenge rate limited (429)"
        case .fetchFailed(let status): "challenge fetch failed: HTTP \(status)"
        case .malformedChallengeBody(let keys): "malformed challenge body (keys: \(keys.joined(separator: ",")))"
        case .emptyChallengeBody: "empty challenge body"
        case .deviceKeyUnavailable: "device key unavailable"
        }
    }
}

public protocol ChallengeFetcher: Sendable {
    /// `GET`s the challenge and returns the body, or throws the matching `HandshakeError`.
    func fetch(url: URL) async throws -> String
}

/// One GET with a 10 second limit, like Android's `OkHttpChallengeFetcher`. The body is cut at 4096 bytes: a
/// challenge is a few dozen.
public struct URLSessionChallengeFetcher: ChallengeFetcher, Sendable {
    public static let timeout: TimeInterval = 10
    public static let maxBodyBytes = 4096

    private let session: URLSession

    public init(session: URLSession? = nil) {
        if let session {
            self.session = session
        } else {
            let configuration = URLSessionConfiguration.ephemeral
            configuration.timeoutIntervalForRequest = Self.timeout
            configuration.timeoutIntervalForResource = Self.timeout * 2
            self.session = URLSession(configuration: configuration)
        }
    }

    public func fetch(url: URL) async throws -> String {
        let (data, response) = try await session.data(from: url)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        switch status {
        case 401: throw HandshakeError.pairingRejected
        case 429: throw HandshakeError.rateLimited
        case 200..<300: break
        default: throw HandshakeError.fetchFailed(status: status)
        }
        guard !data.isEmpty else { throw HandshakeError.emptyChallengeBody }
        return String(decoding: data.prefix(Self.maxBodyBytes), as: UTF8.self)
    }
}
