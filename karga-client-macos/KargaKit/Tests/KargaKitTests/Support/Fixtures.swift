import CryptoKit
import Foundation
import Testing

@testable import KargaKit

/// The shared contract fixtures, read from the checkout itself (never copied), plus the two helpers the fixture
/// generators use to build their synthetic keys: a seed is `sha256(label)` and everything on the wire is base64.
enum Fixtures {
    static let chat: JSONValue = load("karga-chat/chat-v1.json")
    static let pairing: JSONValue = load("karga-pairing/pairing-v1.json")

    static func load(_ relative: String) -> JSONValue {
        let url = RepoRoot.contract(relative)
        guard let value = try? JSONValue.parse(String(contentsOf: url, encoding: .utf8)) else {
            fatalError("cannot read contract fixture \(relative)")
        }
        return value
    }

    /// A frame from Android's own contract tests (`ContractFixturesTest.kt` resources), read in place.
    static func androidContractResource(_ name: String) throws -> String {
        let url = RepoRoot.root.appendingPathComponent("karga-client-android/app/src/test/resources/contract/\(name).json")
        return try String(contentsOf: url, encoding: .utf8)
    }

    static func sha256(_ label: String) -> Data {
        Data(SHA256.hash(data: Data(label.utf8)))
    }

    static func base64(_ data: Data) -> String { data.base64EncodedString() }

    static func data(base64 text: String) -> Data? { Data(base64Encoded: text) }
}

/// Decodes a frame, encodes it back and decodes that again: the two decodings must agree (Android's
/// `roundTripFrame`).
func roundTrip(_ text: String) throws -> GatewayFrame {
    let decoded = try GatewayWire.decode(text)
    let redecoded = try GatewayWire.decode(try GatewayWire.encode(decoded))
    #expect(decoded == redecoded, "frame survived a decode-encode-decode cycle")
    return decoded
}
