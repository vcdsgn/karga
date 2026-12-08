import Foundation
import Testing

@testable import KargaKit

/// The pairing fixture's QR cases (`testdata/contracts/karga-pairing/pairing-v1.json`), the same assertions as
/// Android's `KargaPairingFixtureTest.kt`, plus the category each refusal falls into and the rule's boundaries.
struct PairingURITests {
    private var valid: [JSONValue] { Fixtures.pairing["qr"]?["valid"]?.arrayValue ?? [] }
    private var invalid: [JSONValue] { Fixtures.pairing["qr"]?["invalid"]?.arrayValue ?? [] }

    private var basicURI: String {
        (valid.first?["uri"]?.stringValue) ?? "karga-pair://192.0.2.10:8904/phone-fixture/wbLGVyXu07FAP5KzaSdbLEM0VSR9pLgpSYqcEPFodr4?v=1"
    }

    private func problem(_ uri: String) -> PairingURIProblem? {
        do {
            _ = try PairingURI.parse(uri)
            return nil
        } catch let failure as PairingURIFailure {
            return failure.problem
        } catch {
            Issue.record("a refusal must be a PairingURIFailure, got \(error)")
            return nil
        }
    }

    @Test
    func everyValidQRFixtureParsesToTheDocumentedOffer() throws {
        #expect(valid.count == 2)
        for item in valid {
            let id = item["id"]?.stringValue ?? "?"
            let offer = try PairingURI.parse(try #require(item["uri"]?.stringValue))
            #expect(offer.host == item["host"]?.stringValue, "\(id)")
            #expect(item["port"]?.intValue == Int64(offer.port), "\(id)")
            #expect(offer.deviceName == item["name"]?.stringValue, "\(id)")
            #expect(offer.nonce == item["nonce_b64"]?.stringValue, "\(id)")
        }
    }

    @Test
    func everyInvalidQRFixtureIsRefusedAndNothingIsEchoed() throws {
        #expect(invalid.count == 10)
        for item in invalid {
            let id = try #require(item["id"]?.stringValue)
            let uri = try #require(item["uri"]?.stringValue)
            do {
                _ = try PairingURI.parse(uri)
                Issue.record("\(id): must be refused")
            } catch {
                let everythingTheFailureCanSay = "\(error) \(error.localizedDescription) \(String(reflecting: error))"
                #expect(!everythingTheFailureCanSay.contains("pw") && !everythingTheFailureCanSay.contains("karga-pair"), "\(id): the refusal echoed the payload")
                #expect(error is PairingURIFailure, "\(id): the refusal is a PairingURIFailure")
            }
        }
    }

    @Test
    func eachInvalidFixtureIsRefusedForItsStatedReason() {
        let expected: [String: PairingURIProblem] = [
            "legacy-scheme": .notKargaScheme,
            "missing-version": .unsupportedVersion,
            "unknown-version": .unsupportedVersion,
            "padded-nonce": .badNonce,
            "standard-alphabet-nonce": .badNonce,
            "ipv6-host": .badHost,
            "userinfo": .badHost,
            "port-zero": .badPort,
            "long-name": .badName,
            "name-with-slash": .badNonce,
        ]
        #expect(Set(invalid.compactMap { $0["id"]?.stringValue }) == Set(expected.keys))
        for item in invalid {
            let id = item["id"]?.stringValue ?? "?"
            let uri = item["uri"]?.stringValue ?? ""
            #expect(problem(uri) == expected[id], "\(id): \(item["reason"]?.stringValue ?? "")")
        }
    }

    @Test
    func boundaries() {
        let base = basicURI
        // whitespace around a code is trimmed, like Android's trim()
        #expect(problem("  \(base)\n") == nil)
        // port: 1 to 65535, one to five digits
        #expect(problem(base.replacingOccurrences(of: ":8904/", with: ":1/")) == nil)
        #expect(problem(base.replacingOccurrences(of: ":8904/", with: ":65535/")) == nil)
        #expect(problem(base.replacingOccurrences(of: ":8904/", with: ":65536/")) == .badPort)
        #expect(problem(base.replacingOccurrences(of: ":8904/", with: ":123456/")) == .badPort)
        #expect(problem(base.replacingOccurrences(of: ":8904/", with: ":/")) == .badPort)
        #expect(problem(base.replacingOccurrences(of: ":8904/", with: "/")) == .badHost, "no port at all")
        #expect(problem(base.replacingOccurrences(of: "192.0.2.10", with: "-host")) == .badHost)
        #expect(problem(base.replacingOccurrences(of: "192.0.2.10", with: "host_")) == .badHost, "underscore is not a host character")
        // name: up to 64 of [A-Za-z0-9._-]
        #expect(problem(base.replacingOccurrences(of: "phone-fixture", with: String(repeating: "a", count: 64))) == nil)
        #expect(problem(base.replacingOccurrences(of: "phone-fixture", with: String(repeating: "a", count: 65))) == .badName)
        #expect(problem(base.replacingOccurrences(of: "phone-fixture", with: "pho ne")) == .badName)
        // nonce: exactly 43 of unpadded base64url
        #expect(problem(base.replacingOccurrences(of: "wbLGVyXu07FAP5KzaSdbLEM0VSR9pLgpSYqcEPFodr4", with: String(repeating: "a", count: 42))) == .badNonce)
        #expect(problem(base.replacingOccurrences(of: "wbLGVyXu07FAP5KzaSdbLEM0VSR9pLgpSYqcEPFodr4", with: String(repeating: "a", count: 44))) == .badNonce)
        // version and shape
        #expect(problem(base + "?x") == .malformed, "a second question mark")
        #expect(problem("karga-pair://192.0.2.10:8904?v=1") == .malformed, "no path")
        #expect(problem("karga-pair://192.0.2.10:8904/?v=1") == .malformed, "an empty name")
        #expect(problem("karga-pair:///name/wbLGVyXu07FAP5KzaSdbLEM0VSR9pLgpSYqcEPFodr4?v=1") == .malformed, "an empty authority")
        #expect(problem("karga-pair://192.0.2.10:8904/phone-fixture/wbLGVyXu07FAP5KzaSdbLEM0VSR9pLgpSYqcEPFodr4?v=1&x=1") == .unsupportedVersion)
        #expect(problem("") == .notKargaScheme)
        #expect(problem("karga-pair:/192.0.2.10:8904/phone-fixture/wbLGVyXu07FAP5KzaSdbLEM0VSR9pLgpSYqcEPFodr4?v=1") == .notKargaScheme)
    }

    @Test
    func aRefusalSaysItsCategoryAndNothingElse() {
        #expect(PairingURIFailure(.badHost).errorDescription == "badHost")
        #expect("\(PairingURIFailure(.badNonce))".contains("badNonce"))
    }
}
