import Foundation
import Security
import Testing

@testable import KargaKit

/// The seed store: the in-memory one round-trips; the keychain one is named after the bundle and the server, and
/// round-trips a throwaway item when the session can reach the keychain.
struct IdentityStoreTests {
    @Test
    func inMemoryRoundTrip() throws {
        let store = InMemoryIdentityStore()
        #expect(try store.loadSeed() == nil)
        try store.saveSeed(Data([1, 2, 3]))
        #expect(try store.loadSeed() == Data([1, 2, 3]))
        try store.saveSeed(Data([9]))
        #expect(try store.loadSeed() == Data([9]), "a second save replaces the seed")
        try store.deleteSeed()
        #expect(try store.loadSeed() == nil)
        try store.deleteSeed()
        #expect(try InMemoryIdentityStore(seed: Data([4])).loadSeed() == Data([4]))
    }

    @Test
    func theKeychainIsNamedAfterTheBundleAndTheServer() {
        let server = ServerAddress(host: "100.64.0.1", port: 8914)
        let dev = KeychainIdentityStore(bundleID: "com.karga.macos.dev", server: server)
        let release = KeychainIdentityStore(bundleID: "com.karga.macos", server: server)
        #expect(dev.service == "com.karga.macos.dev.device-key")
        #expect(release.service == "com.karga.macos.device-key")
        #expect(dev.account == "100.64.0.1:8914")
        #expect(dev.account != KeychainIdentityStore(bundleID: "com.karga.macos.dev", server: ServerAddress(host: "100.64.0.1", port: 8904)).account,
                                                     "another server is another key")
        #expect(server.pairingURL == URL(string: "http://100.64.0.1:8914/v1/pair"))
    }

    @Test
    func theKeychainRoundTripsAThrowawayItem() throws {
        // A throwaway service name, so nothing here touches the real device key. A session that cannot reach the
        // keychain (a locked screen, for instance) has nothing to prove and returns.
        let service = "com.karga.macos.dev.tests.\(UUID().uuidString)"
        let store = KeychainIdentityStore(service: service, account: "round-trip")
        var item: CFTypeRef?
        let probe = SecItemCopyMatching([
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: "round-trip",
        ] as CFDictionary, &item)
        guard probe == errSecItemNotFound else { return }

        #expect(try store.loadSeed() == nil)
        try store.saveSeed(Data(repeating: 7, count: 32))
        #expect(try store.loadSeed() == Data(repeating: 7, count: 32))
        try store.saveSeed(Data(repeating: 9, count: 32))
        #expect(try store.loadSeed() == Data(repeating: 9, count: 32), "a second save replaces the seed")
        try store.deleteSeed()
        #expect(try store.loadSeed() == nil)
        try store.deleteSeed()
    }

    @Test
    func theDevelopmentStoreKeepsOneKeyPerServerForThisUserAlone() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("karga-keys-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let store = FileIdentityStore(root: root, server: ServerAddress(host: "192.0.2.1", port: 8904))
        let other = FileIdentityStore(root: root, server: ServerAddress(host: "192.0.2.1", port: 8914))
        #expect(try store.loadSeed() == nil)
        try store.saveSeed(Data([1]))
        try store.saveSeed(Data([2]))
        #expect(try store.loadSeed() == Data([2]))
        #expect(try other.loadSeed() == nil)
        let mode = { (url: URL) in try FileManager.default.attributesOfItem(atPath: url.path)[.posixPermissions] as? Int }
        #expect(try mode(store.file) == 0o600)
        #expect(try mode(store.file.deletingLastPathComponent()) == 0o700)
        try store.deleteSeed()
        #expect(try store.loadSeed() == nil)
    }
}
