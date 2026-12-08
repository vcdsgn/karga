import CryptoKit
import Foundation
import Testing

@testable import KargaKit

/// The pairing fixture's join cases, the same assertions as Android's `KargaPairingFixtureTest.kt`. One
/// difference is forced by the platform: Android compares its join body to the fixture exactly, signature
/// included, because its Ed25519 is deterministic; CryptoKit's is not, so the Mac compares the four plain fields
/// exactly and proves the signature by verification under the fixture's public key.
struct PairingClientTests {
    private struct NoNetwork: PairingTransport {
        func post(url: URL, jsonBody: String) async throws -> PairingHTTPResponse {
            throw URLError(.notConnectedToInternet)
        }
    }

    private final class RecordingTransport: PairingTransport, @unchecked Sendable {
        private let lock = NSLock()
        private var recordedURL: URL?
        private var recordedBody: String?
        let reply: PairingHTTPResponse

        init(_ reply: PairingHTTPResponse) {
            self.reply = reply
        }

        func post(url: URL, jsonBody: String) async throws -> PairingHTTPResponse {
            lock.withLock {
                recordedURL = url
                recordedBody = jsonBody
            }
            return reply
        }

        var seen: (url: URL?, body: String?) {
            lock.withLock { (recordedURL, recordedBody) }
        }
    }

    private let client = PairingClient(transport: NoNetwork())

    /// The fixture's first valid code, as the scanner would hand it over.
    private var firstOffer: PairingOffer {
        get throws {
            try PairingURI.parse(Fixtures.pairing["qr"]?["valid"]?.arrayValue?.first?["uri"]?.stringValue ?? "")
        }
    }

    /// The fixture's device_a: Ed25519 over `sha256("karga-fixture-device-a")`.
    private func deviceA() throws -> SoftwareDeviceKey {
        let key = try SoftwareDeviceKey(rawRepresentation: Fixtures.sha256("karga-fixture-device-a"))
        #expect(key.publicKeyBase64 == Fixtures.pairing["synthetic_keys"]?["device_a"]?["pubkey_b64"]?.stringValue)
        return key
    }

    /// The signature bytes and the nonce text of a join body.
    private func signatureAndNonce(_ body: JSONValue) throws -> (signature: Data, nonce: String) {
        let signatureText = try #require(body["sig_b64"]?.stringValue)
        let nonce = try #require(body["nonce_b64"]?.stringValue)
        return (try #require(Data(base64Encoded: signatureText)), nonce)
    }

    private func signedBytes(_ nonce: String) -> Data {
        Data(PairingClient.domain.utf8) + Data(nonce.utf8)
    }

    @Test
    func theJoinBodyMatchesTheValidJoinFixtureAndTheSignatureVerifies() throws {
        let expected = try #require(Fixtures.pairing["join"]?["valid"]?.arrayValue?.first?["body"])
        let offer = try firstOffer
        let key = try deviceA()
        let actual = try #require(JSONValue.parseLenient(client.joinBody(offer: offer, signer: key)))

        var plain = actual
        plain["sig_b64"] = nil
        var expectedPlain = expected
        expectedPlain["sig_b64"] = nil
        #expect(plain == expectedPlain, "v, name, pubkey_b64 and nonce_b64 match the fixture exactly")
        #expect(Set(actual.objectValue?.keys ?? [:].keys) == ["v", "name", "pubkey_b64", "nonce_b64", "sig_b64"])

        let mine = try signatureAndNonce(actual)
        #expect(key.isValidSignature(mine.signature, for: signedBytes(mine.nonce)), "the signature verifies over \"karga-pair-v1\" + nonce_b64")
        let theirs = try signatureAndNonce(expected)
        #expect(key.isValidSignature(theirs.signature, for: signedBytes(theirs.nonce)), "CryptoKit derives the fixture's key from its documented seed")
    }

    @Test
    func theClientPostsToTheV1JoinPathOnTheOfferedHostAndPort() async throws {
        let transport = RecordingTransport(PairingHTTPResponse(status: 200, body: #"{"ok": true, "fingerprint": "0123456789abcdef"}"#))
        let result = await PairingClient(transport: transport).join(offer: try firstOffer, signer: try deviceA())
        #expect(transport.seen.url == URL(string: "http://192.0.2.10:8904/v1/pair"))
        #expect(transport.seen.body?.contains("\"v\":1") == true)
        #expect(result == .paired(fingerprint: "0123456789abcdef"))
    }

    @Test
    func eachDocumentedRefusalStatusMapsToItsCategory() {
        let cases: [Int: PairingRefusal] = [
            400: .badRequest, 401: .signatureRejected, 404: .noSession, 409: .alreadyPaired, 410: .expired, 429: .rateLimited,
        ]
        for (status, refusal) in cases {
            #expect(PairingClient.interpret(PairingHTTPResponse(status: status, body: #"{"error":"server text"}"#)) == .refused(refusal), "\(status)")
        }
    }

    @Test
    func undocumentedStatusesAndMalformedSuccessBodiesFailClosed() {
        #expect(PairingClient.interpret(PairingHTTPResponse(status: 500, body: "")) == .failed)
        #expect(PairingClient.interpret(PairingHTTPResponse(status: 200, body: "not json")) == .failed)
        #expect(PairingClient.interpret(PairingHTTPResponse(status: 200, body: #"{"ok": true, "fingerprint": "XYZ"}"#)) == .failed)
        #expect(PairingClient.interpret(PairingHTTPResponse(status: 200, body: #"{"ok": true, "fingerprint": "0123456789ABCDEF"}"#)) == .failed, "uppercase is not the server's form")
        #expect(PairingClient.interpret(PairingHTTPResponse(status: 200, body: #"{"ok": false, "fingerprint": "0123456789abcdef"}"#)) == .failed)
        #expect(PairingClient.interpret(PairingHTTPResponse(status: 200, body: #"{"ok": {"x": 1}, "fingerprint": "0123456789abcdef"}"#)) == .failed)
        #expect(PairingClient.interpret(PairingHTTPResponse(status: 0, body: "")) == .failed, "not an HTTP reply")
        // Android reads the primitive's content, so a string "true" is accepted like the boolean
        #expect(PairingClient.interpret(PairingHTTPResponse(status: 200, body: #"{"ok": "true", "fingerprint": "0123456789abcdef"}"#)) == .paired(fingerprint: "0123456789abcdef"))
    }

    @Test
    func aTransportThatThrowsIsAFailureNotACrash() async throws {
        let result = await client.join(offer: try firstOffer, signer: try deviceA())
        #expect(result == .failed)
    }

    @Test
    func theFixtureJoinCasesClassifyUnderTheSignatureRule() throws {
        let key = try deviceA()
        let join = Fixtures.pairing["join"] ?? [:]
        let valid = join["valid"]?.arrayValue ?? []
        let invalid = join["invalid"]?.arrayValue ?? []
        #expect(valid.count == 1)
        #expect(invalid.count == 9)

        func verifies(_ body: JSONValue) throws -> Bool {
            let pair = try signatureAndNonce(body)
            return key.isValidSignature(pair.signature, for: signedBytes(pair.nonce))
        }

        // the valid body: the signature verifies under device_a over "karga-pair-v1" + nonce_b64
        let ok = try #require(valid.first?["body"])
        #expect(try verifies(ok))
        #expect(ok["pubkey_b64"] == .string(key.publicKeyBase64))

        // each 401: device_a's key and a signature that does not verify for the nonce it sends
        let refusedSignature = invalid.filter { $0["expect_status"]?.intValue == 401 }
        #expect(refusedSignature.compactMap { $0["id"]?.stringValue } == ["wrong-key", "legacy-domain-signature", "signed-decoded-nonce", "nonce-changed-after-signing"])
        for item in refusedSignature {
            #expect(try !verifies(item["body"] ?? [:]), "\(item["id"]?.stringValue ?? "?")")
        }
        // "nonce-changed-after-signing" is the valid signature over the original nonce
        let changed = try signatureAndNonce(try #require(refusedSignature.last?["body"]))
        let original = try #require(ok["nonce_b64"]?.stringValue)
        #expect(key.isValidSignature(changed.signature, for: signedBytes(original)))

        // the 404: a signature that verifies, for a nonce the server has no session for
        let notFound = try #require(invalid.first { $0["id"]?.stringValue == "unknown-session" }?["body"])
        #expect(try verifies(notFound))

        // the 400s are bodies the client never builds: v is 1, the name is the offer's, the key is the signer's
        let badRequests = invalid.filter { $0["expect_status"]?.intValue == 400 }
        #expect(badRequests.compactMap { $0["id"]?.stringValue } == ["version-two", "name-mismatch", "short-pubkey", "missing-version-field"])
        let offer = try firstOffer
        let built = try #require(JSONValue.parseLenient(client.joinBody(offer: offer, signer: key)))
        #expect(built["v"] == .int(1))
        #expect(built["name"] == .string(offer.deviceName))
        #expect(built["pubkey_b64"] == .string(key.publicKeyBase64))
        #expect(built["pubkey_b64"]?.stringValue?.count == 44)
        #expect(built["nonce_b64"] == .string(offer.nonce))

        // and the status each fixture documents maps to the client's category
        let categories: [Int: PairingResult] = [400: .refused(.badRequest), 401: .refused(.signatureRejected), 404: .refused(.noSession)]
        for item in invalid {
            let status = Int(try #require(item["expect_status"]?.intValue))
            guard let expected = categories[status] else {
                Issue.record("\(item["id"]?.stringValue ?? "?"): fixture status \(status) is not one of the join's")
                continue
            }
            let reply = PairingHTTPResponse(status: status, body: item["expect_body"]?.text ?? "")
            #expect(PairingClient.interpret(reply) == expected, "\(item["id"]?.stringValue ?? "?")")
        }
    }

    @Test
    func theUserMessagesFollowAndroidsWording() {
        #expect(PairingResult.paired(fingerprint: "0123456789abcdef").userMessage == "Paired")
        #expect(PairingResult.refused(.badRequest).userMessage == "This pairing request was refused. Create a new code and try again.")
        #expect(PairingResult.refused(.signatureRejected).userMessage == "This device could not prove its key. Try again.")
        #expect(PairingResult.refused(.noSession).userMessage == "This code was already used or is not active. Create a new code.")
        #expect(PairingResult.refused(.expired).userMessage == "This code expired. Create a new code.")
        #expect(PairingResult.refused(.rateLimited).userMessage == "Too many attempts. Wait a moment and try again.")
        #expect(PairingResult.refused(.alreadyPaired).userMessage == "This device is already paired with this server.")
        #expect(PairingResult.failed.userMessage == "Could not reach the server. Check the tailnet connection and try again.")
    }
}
