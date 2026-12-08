import CryptoKit
import Foundation
import Testing

@testable import KargaKit

/// The shared chat v1 fixture (`testdata/contracts/karga-chat/chat-v1.json`), read from the checkout: the
/// envelopes' requests are reproduced field for field by the builders, their responses decode, and the handshake
/// cases pass under the Karga rule the fixture generator self-checks with (`make_fixtures.py`).
struct ChatContractFixtureTests {
    private static let kargaDomain = Data("karga-hs1".utf8)
    private static let legacyDomain = Data("vexline-hs1".utf8)

    private var envelopes: [JSONValue] { Fixtures.chat["envelopes"]?.arrayValue ?? [] }
    private var handshake: JSONValue { Fixtures.chat["handshake"] ?? [:] }
    private var handshakeCases: [JSONValue] { handshake["cases"]?.arrayValue ?? [] }

    @Test
    func theBuildersReproduceTheEnvelopeRequests() throws {
        #expect(envelopes.count == 4)
        for envelope in envelopes {
            let name = envelope["name"]?.stringValue ?? "?"
            let request = try #require(envelope["request"], "\(name): no request")
            let id = try #require(request["id"]?.intValue)
            let method = try #require(request["method"]?.stringValue)
            let built: String
            switch method {
            case GatewayMethods.sessionCreate:
                built = GatewayWire.request(id: id, method: method, params: SessionCreateParams(source: "karga", idempotencyKey: "fixture-create-0001", title: "Fixture chat"))
            case GatewayMethods.promptSubmit:
                built = GatewayWire.request(id: id, method: method, params: PromptSubmitParams(sessionId: "fixture-session-0001", text: "Why did the nightly backup fail?"))
            case GatewayMethods.sessionEventsSince:
                let lastSeen = try #require(request["params"]?["last_seen"]?.intValue)
                built = GatewayWire.request(id: id, method: method, params: SessionEventsSinceParams(sessionId: "fixture-session-0001", lastSeen: lastSeen, replayEpoch: "fixture-epoch-a"))
            default:
                Issue.record("\(name): unexpected method \(method)")
                continue
            }
            #expect(JSONValue.parseLenient(built) == request, "\(name): the built request differs from the fixture")
        }
    }

    @Test
    func theEnvelopeResponsesDecode() throws {
        var responses = 0
        for envelope in envelopes {
            guard let response = envelope["response"] else { continue }
            responses += 1
            let reply = try #require(GatewayWire.decode(response.text).response)
            let id = try #require(reply.id.intValue)
            if id == 2 {
                // The older fixture's ack carries `admission_id`, `forwarded` and `status: "accepted"`: a word the
                // live gateway no longer sends, and a row id that is a string. Both read as absent, never as a crash.
                let ack = try reply.result(as: PromptSubmitResult.self)
                #expect(ack.status == .unknown("accepted"))
                #expect(ack.userRowId == nil)
            } else {
                let since = try reply.result(as: SessionEventsSinceResult.self)
                #expect(since.count == 0)
                #expect(since.latestSeq == 44)
                #expect(since.epoch == "fixture-epoch-a")
                #expect(since.events.isEmpty)
                #expect(since.openRequests.isEmpty)
                #expect(since.truncated == (id == 4), "envelope \(id): truncated")
            }
        }
        #expect(responses == 3)
    }

    @Test
    func handshakeHeaderNamesAndDomainAreTheKargaOnes() throws {
        #expect(handshake["domain"]?.stringValue == "karga-hs1")
        let headers = try #require(handshake["headers"])
        #expect(headers["device"]?.stringValue == "X-Karga-Device")
        #expect(headers["nonce"]?.stringValue == "X-Karga-Nonce")
        #expect(headers["sig"]?.stringValue == "X-Karga-Sig")
        #expect(headers["compress"]?.stringValue == "X-Karga-Compress")
    }

    /// The rule the generator self-checks against: a header set is accepted when all three `X-Karga-*` headers
    /// are present and the signature verifies under `karga-hs1` with the offered device key.
    @Test
    func everyHandshakeCasePassesUnderTheKargaRule() throws {
        #expect(handshakeCases.count == 6)
        var accepted = 0
        for item in handshakeCases {
            let name = item["name"]?.stringValue ?? "?"
            let expectsAccept = item["expect"]?.stringValue == "accept"
            let accepts = try kargaAccepts(item["headers"] ?? [:])
            #expect(accepts == expectsAccept, "\(name)")
            if accepts { accepted += 1 }
        }
        #expect(accepted == 1)
    }

    private func kargaAccepts(_ headers: JSONValue) throws -> Bool {
        guard let device = headers["X-Karga-Device"]?.stringValue, let keyData = Data(base64Encoded: device),
              let nonce = headers["X-Karga-Nonce"]?.stringValue,
              let signature = headers["X-Karga-Sig"]?.stringValue, let signatureData = Data(base64Encoded: signature) else {
            return false
        }
        let key = try Curve25519.Signing.PublicKey(rawRepresentation: keyData)
        return key.isValidSignature(signatureData, for: Self.kargaDomain + Data(nonce.utf8))
    }

    @Test
    func theLegacyCaseIsASignatureUnderTheOldDomain() throws {
        let legacy = try #require(handshakeCases.first { $0["name"]?.stringValue == "legacy domain signature is rejected" })
        let headers = legacy["headers"] ?? [:]
        let device = try #require(headers["X-Karga-Device"]?.stringValue)
        let key = try Curve25519.Signing.PublicKey(rawRepresentation: try #require(Data(base64Encoded: device)))
        let nonce = try #require(headers["X-Karga-Nonce"]?.stringValue)
        let signature = try #require(headers["X-Karga-Sig"]?.stringValue)
        let signatureData = try #require(Data(base64Encoded: signature))
        #expect(!key.isValidSignature(signatureData, for: Self.kargaDomain + Data(nonce.utf8)))
        #expect(key.isValidSignature(signatureData, for: Self.legacyDomain + Data(nonce.utf8)))
    }

    /// A cross-implementation vector for M1.3: the fixture's device key is Ed25519 over the generator's seed
    /// (`sha256("karga-chat-fixture-v1 device")`), and CryptoKit derives the same public key from it. CryptoKit's
    /// Ed25519 signs with a random nonce (Android's JCA and Python's `cryptography` are deterministic), so a
    /// signature is compared by verification, never by bytes.
    @Test
    func cryptokitReproducesTheFixtureDeviceKey() throws {
        let valid = try #require(handshakeCases.first { $0["expect"]?.stringValue == "accept" })
        let headers = valid["headers"] ?? [:]
        let key = try Curve25519.Signing.PrivateKey(rawRepresentation: Fixtures.sha256("karga-chat-fixture-v1 device"))
        #expect(key.publicKey.rawRepresentation.base64EncodedString() == headers["X-Karga-Device"]?.stringValue)
        let nonce = try #require(headers["X-Karga-Nonce"]?.stringValue)
        let signed = Self.kargaDomain + Data(nonce.utf8)
        let signatureText = try #require(headers["X-Karga-Sig"]?.stringValue)
        let fixtureSignature = try #require(Data(base64Encoded: signatureText))
        #expect(key.publicKey.isValidSignature(fixtureSignature, for: signed), "the fixture's signature verifies under the CryptoKit key")
        let own = try key.signature(for: signed)
        #expect(key.publicKey.isValidSignature(own, for: signed), "and CryptoKit's own signature verifies as well")
    }
}
