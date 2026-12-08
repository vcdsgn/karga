import Foundation

/// A pairing code as scanned: the server, the name it expects this device to send, and the nonce to sign.
public struct PairingOffer: Sendable, Hashable, Codable {
    public var host: String
    public var port: Int
    public var deviceName: String
    /// The nonce exactly as the code spells it: 43 characters of unpadded base64url. It is signed as text.
    public var nonce: String

    public init(host: String, port: Int, deviceName: String, nonce: String) {
        self.host = host
        self.port = port
        self.deviceName = deviceName
        self.nonce = nonce
    }
}

public enum PairingURIProblem: String, Sendable, Hashable {
    case notKargaScheme
    case unsupportedVersion
    case malformed
    case badHost
    case badPort
    case badName
    case badNonce
}

/// Thrown by `PairingURI.parse`. Its description is the category's name and nothing else: a refused code's
/// payload is never echoed, not even into a log.
public struct PairingURIFailure: Error, Sendable, Hashable, LocalizedError {
    public let problem: PairingURIProblem

    public init(_ problem: PairingURIProblem) {
        self.problem = problem
    }

    public var errorDescription: String? {
        problem.rawValue
    }
}

/// `karga-pair://host:port/name/nonce?v=1`, read as strictly as Android's `KargaPairingUri.kt`: every rule is the
/// same, every character set is ASCII only, and anything else is refused by name, never guessed at.
public enum PairingURI {
    public static let scheme = "karga-pair://"
    public static let version = "v=1"
    public static let nonceLength = 43
    public static let maxNameLength = 64

    private static let letters = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private static let digits = "0123456789"
    private static let nameChars = Set((letters + digits + "._-").map(\.self))
    private static let nonceAlphabet = Set((letters + digits + "-_").map(\.self))
    private static let hostChars = Set((letters + digits + ".-").map(\.self))

    public static func parse(_ uri: String) throws -> PairingOffer {
        let trimmed = uri.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix(scheme) else { throw PairingURIFailure(.notKargaScheme) }

        let body = trimmed.dropFirst(scheme.count)
        let path = Substring(body.prefix { $0 != "?" })
        let query = body.firstIndex(of: "?").map { body[body.index(after: $0)...] } ?? Substring("")

        if body.filter({ $0 == "?" }).count > 1 { throw PairingURIFailure(.malformed) }
        guard query == version else { throw PairingURIFailure(.unsupportedVersion) }

        guard let slash = path.firstIndex(of: "/"), slash != path.startIndex else { throw PairingURIFailure(.malformed) }
        let authority = path[path.startIndex..<slash]
        let rest = path[path.index(after: slash)...]

        guard let nameEnd = rest.firstIndex(of: "/"), nameEnd != rest.startIndex else { throw PairingURIFailure(.malformed) }
        let name = rest[rest.startIndex..<nameEnd]
        let nonce = rest[rest.index(after: nameEnd)...]

        let (host, port) = try parseAuthority(String(authority))

        if name.isEmpty || name.count > maxNameLength || !name.allSatisfy({ nameChars.contains($0) }) {
            throw PairingURIFailure(.badName)
        }
        if nonce.count != nonceLength || !nonce.allSatisfy({ nonceAlphabet.contains($0) }) {
            throw PairingURIFailure(.badNonce)
        }

        return PairingOffer(host: host, port: port, deviceName: String(name), nonce: String(nonce))
    }

    /// `host:port`. No userinfo and no IPv6 literal in v1; the host is letters, digits, dots and hyphens and
    /// does not start with a dot or a hyphen; the port is one to five digits, 1 to 65535.
    private static func parseAuthority(_ authority: String) throws -> (host: String, port: Int) {
        if authority.contains("@") || authority.contains("[") || authority.contains("]") {
            throw PairingURIFailure(.badHost)
        }
        guard let colon = authority.lastIndex(of: ":"), colon != authority.startIndex else { throw PairingURIFailure(.badHost) }
        let host = authority[authority.startIndex..<colon]
        let portText = authority[authority.index(after: colon)...]

        if host.isEmpty || !host.allSatisfy({ hostChars.contains($0) }) || host.hasPrefix(".") || host.hasPrefix("-") {
            throw PairingURIFailure(.badHost)
        }
        guard !portText.isEmpty, portText.count <= 5, portText.allSatisfy({ $0.isASCII && $0.isNumber }),
              let port = Int(portText), (1...65_535).contains(port) else {
            throw PairingURIFailure(.badPort)
        }
        return (String(host), port)
    }
}
