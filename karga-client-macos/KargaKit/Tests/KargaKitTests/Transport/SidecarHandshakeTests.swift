import CryptoKit
import Foundation
import Testing

@testable import KargaKit

/// Android's `SidecarHandshakeTest.kt` cases, its pinned cryptography vector included. Android reproduces
/// that vector's bytes because its Ed25519 is deterministic; CryptoKit's is not, so the Mac proves the vector
/// by verification under its public key, which is what the gateway does with every signature anyway.
struct SidecarHandshakeTests {
    private static let publicKeyB64 = "A6EHv/POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg="
    private static let nonce = "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8="
    private static let expectedSig = "WL8y5zmwgd3b2s6U10eXp9nmgbxZ71sc7AQnztzf6S3ndCB9b9DGi1Oq9PXqJt3zoWXUTcoW3KDRvE39LjgiBQ=="

    private func key() throws -> SoftwareDeviceKey {
        try SoftwareDeviceKey(rawRepresentation: Fixtures.sha256("karga-chat-fixture-v1 device"))
    }

    @Test
    func signedBytesArePrefixPlusNonceStringBytes() {
        let signed = SidecarHandshake.signedBytes(Self.nonce)
        #expect(signed.count == 9 + 44, "karga-hs1 is 9 bytes, the nonce 44")
        #expect(signed == Data("karga-hs1".utf8) + Data(Self.nonce.utf8))
    }

    @Test
    func theAndroidVectorVerifiesUnderItsPublicKey() throws {
        let publicKey = try Curve25519.Signing.PublicKey(rawRepresentation: try #require(Data(base64Encoded: Self.publicKeyB64)))
        let signature = try #require(Data(base64Encoded: Self.expectedSig))
        #expect(publicKey.isValidSignature(signature, for: SidecarHandshake.signedBytes(Self.nonce)), "the cryptography vector, verified")
        let decoded = try #require(Data(base64Encoded: Self.nonce))
        #expect(!publicKey.isValidSignature(signature, for: Data("karga-hs1".utf8) + decoded), "signed over the nonce text, not its decoded bytes")
    }

    @Test
    func headersHaveTheWireShapeAndVerify() throws {
        let key = try key()
        let headers = try SidecarHandshake.headers(key: key, nonce: Self.nonce)
        #expect(headers.count == 3)
        #expect(headers[SidecarHandshake.headerDevice] == key.publicKeyBase64)
        #expect(headers[SidecarHandshake.headerNonce] == Self.nonce)
        #expect(headers[SidecarHandshake.headerDevice]?.count == 44)
        #expect(headers[SidecarHandshake.headerNonce]?.count == 44)
        #expect(headers[SidecarHandshake.headerSig]?.count == 88, "64 bytes, base64")
        let signatureText = try #require(headers[SidecarHandshake.headerSig])
        let signature = try #require(Data(base64Encoded: signatureText))
        #expect(key.isValidSignature(signature, for: SidecarHandshake.signedBytes(Self.nonce)))
    }

    @Test
    func aSignatureForOneNonceDoesNotVerifyForAnother() throws {
        let key = try key()
        let headers = try SidecarHandshake.headers(key: key, nonce: Self.nonce)
        let signatureText = try #require(headers[SidecarHandshake.headerSig])
        let signature = try #require(Data(base64Encoded: signatureText))
        let other = "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR="
        #expect(!key.isValidSignature(signature, for: SidecarHandshake.signedBytes(other)))
    }

    @Test
    func challengeBodyParsesToTheNonce() throws {
        #expect(try SidecarHandshake.parseNonce(#"{"nonce":"abc"}"#) == "abc")
        #expect(try SidecarHandshake.parseNonce(#"{"nonce": "abc", "other": 1}"#) == "abc")
        // Android reads the primitive's content: a number or a boolean reads as its text
        #expect(try SidecarHandshake.parseNonce(#"{"nonce":123}"#) == "123")
        #expect(try SidecarHandshake.parseNonce(#"{"nonce":true}"#) == "true")
    }

    @Test
    func aBodyWithoutAPrimitiveNonceIsRefusedByItsKeyNames() {
        #expect(throws: HandshakeError.malformedChallengeBody(keys: [])) { try SidecarHandshake.parseNonce("{}") }
        #expect(throws: HandshakeError.malformedChallengeBody(keys: ["a", "nonce"])) { try SidecarHandshake.parseNonce(#"{"a":1,"nonce":{"x":1}}"#) }
        #expect(throws: HandshakeError.malformedChallengeBody(keys: [])) { try SidecarHandshake.parseNonce("not json") }
        #expect(throws: HandshakeError.malformedChallengeBody(keys: [])) { try SidecarHandshake.parseNonce("") }
        #expect(throws: HandshakeError.malformedChallengeBody(keys: ["nonce"])) { try SidecarHandshake.parseNonce(#"{"nonce":null}"#) }
        #expect(throws: HandshakeError.malformedChallengeBody(keys: ["nonce"])) { try SidecarHandshake.parseNonce(#"{"nonce":[1]}"#) }
    }

    @Test
    func theURLsAreTheGatewayS() {
        let server = ServerAddress(host: "100.64.0.1", port: 8914)
        #expect(SidecarHandshake.challengeURL(for: server) == URL(string: "http://100.64.0.1:8914/challenge"))
        #expect(SidecarHandshake.webSocketURL(for: server) == URL(string: "ws://100.64.0.1:8914/ws"))
    }
}
