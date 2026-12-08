import CryptoKit
import Foundation
import Testing

@testable import KargaKit

/// The device key: what it exposes, that the fixture's keys come from their documented seeds, and that no
/// description of it carries the private half.
struct DeviceKeyTests {
    @Test
    func aFreshKeyIsA32ByteSeedWithA44CharacterPublicKey() throws {
        let key = SoftwareDeviceKey()
        let publicKey = try #require(Data(base64Encoded: key.publicKeyBase64))
        #expect(publicKey.count == 32)
        #expect(key.publicKeyBase64.count == 44)
        #expect(key.rawRepresentation.count == 32)
    }

    @Test
    func signsAndVerifies() throws {
        let key = SoftwareDeviceKey()
        let signed = Data("karga-hs1abc".utf8)
        let signature = try key.sign(signed)
        #expect(signature.count == 64)
        #expect(key.isValidSignature(signature, for: signed))
        #expect(!key.isValidSignature(signature, for: Data("vexline-hs1abc".utf8)), "another domain is another message")
        #expect(!SoftwareDeviceKey().isValidSignature(signature, for: signed), "another key does not verify it")
        #expect(!key.isValidSignature(Data(repeating: 0, count: 64), for: signed))
    }

    @Test
    func signaturesAreNotReproducibleButAlwaysVerify() throws {
        // CryptoKit's Ed25519 uses a random nonce: two signatures over one message differ and both verify. This
        // is why the Mac never compares signature bytes with a vector.
        let key = SoftwareDeviceKey()
        let signed = Data("karga-pair-v1nonce".utf8)
        let first = try key.sign(signed)
        let second = try key.sign(signed)
        #expect(first != second)
        #expect(key.isValidSignature(first, for: signed))
        #expect(key.isValidSignature(second, for: signed))
    }

    @Test
    func theSameSeedGivesTheSameKeyAndABadSeedIsRefused() throws {
        let seed = Fixtures.sha256("some-seed")
        let first = try SoftwareDeviceKey(rawRepresentation: seed)
        let second = try SoftwareDeviceKey(rawRepresentation: seed)
        #expect(first.publicKeyBase64 == second.publicKeyBase64)
        #expect(first.rawRepresentation == seed, "the seed round-trips: the store keeps exactly it")
        #expect(throws: (any Error).self) { _ = try SoftwareDeviceKey(rawRepresentation: Data([1, 2, 3])) }
    }

    @Test
    func theFixtureKeysComeFromTheirDocumentedSeeds() throws {
        for (label, entry) in [("karga-fixture-device-a", "device_a"), ("karga-fixture-device-b", "device_b")] {
            let key = try SoftwareDeviceKey(rawRepresentation: Fixtures.sha256(label))
            #expect(key.publicKeyBase64 == Fixtures.pairing["synthetic_keys"]?[entry]?["pubkey_b64"]?.stringValue, "\(entry)")
        }
    }

    @Test
    func theDeviceIDIsTheFirst16HexOfThePublicKey() throws {
        let key = try SoftwareDeviceKey(rawRepresentation: Fixtures.sha256("karga-fixture-device-a"))
        let publicKey = try #require(Data(base64Encoded: key.publicKeyBase64))
        let hex = publicKey.prefix(8).map { String(format: "%02x", $0) }.joined()
        #expect(key.deviceID == hex)
        #expect(hex.count == 16)
        #expect(hex.allSatisfy { $0.isHexDigit && !$0.isUppercase })
    }

    @Test
    func noDescriptionCarriesThePrivateKey() throws {
        let key = SoftwareDeviceKey()
        let seed = key.rawRepresentation
        let seedBase64 = seed.base64EncodedString()
        let seedHex = seed.map { String(format: "%02x", $0) }.joined()
        let everything = [key.description, key.debugDescription, "\(key)", "\(key.privateKey)", String(reflecting: key), String(reflecting: key.privateKey)].joined(separator: " ")
        #expect(!everything.contains(seedBase64))
        #expect(!everything.contains(seedHex))
        #expect(everything.contains(key.deviceID), "the public half identifies the key")
    }
}
