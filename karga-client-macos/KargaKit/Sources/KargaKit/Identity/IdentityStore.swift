import Foundation
import Security

/// Where the device key's seed lives between runs.
public protocol IdentityStore: Sendable {
    /// The stored seed, or `nil` when this is a new device for this server.
    func loadSeed() throws -> Data?
    func saveSeed(_ seed: Data) throws
    func deleteSeed() throws
}

/// A store that forgets everything: previews, tests, and the state before a server is paired.
public final class InMemoryIdentityStore: IdentityStore, @unchecked Sendable {
    private let lock = NSLock()
    private var seed: Data?

    public init(seed: Data? = nil) {
        self.seed = seed
    }

    public func loadSeed() throws -> Data? {
        lock.withLock { seed }
    }

    public func saveSeed(_ seed: Data) throws {
        lock.withLock { self.seed = seed }
    }

    public func deleteSeed() throws {
        lock.withLock { self.seed = nil }
    }
}

/// A Karga server as paired: a tailnet address. The keychain account and the storage folder are named after it,
/// so two servers never share a device key (03-engineering-plan.md §1).
public struct ServerAddress: Sendable, Hashable, Codable {
    public var host: String
    public var port: Int

    public init(host: String, port: Int) {
        self.host = host
        self.port = port
    }

    /// The account name of this server's device key.
    public var key: String {
        "\(host):\(port)"
    }

    /// The pairing join URL for this server: plain HTTP on the tailnet, as the QR code offers it.
    public var pairingURL: URL? {
        URL(string: "http://\(host):\(port)/v1/pair")
    }
}

public enum IdentityStoreError: Error, Sendable, Hashable {
    /// The keychain refused or could not be reached (`OSStatus`). `errSecInteractionNotAllowed` means the
    /// session cannot show the access prompt, a locked screen for instance.
    case keychain(OSStatus)
}

/// The device key's seed in a file only this user reads (0600, in a folder of 0700): the development build's store.
///
/// The login keychain ties "Always Allow" to one exact build of an app that no Apple team signs, so each rebuild asked
/// for the password again. The development build is a device of its own beside the real one, and its key opens nothing
/// but the server it was paired with; the release build keeps its key in the keychain.
public struct FileIdentityStore: IdentityStore, Sendable {
    public let file: URL

    /// `root`: the app's folder in Application Support, so Karga Dev and Karga never share a key.
    public init(root: URL, server: ServerAddress) {
        file = root.appendingPathComponent("keys", isDirectory: true).appendingPathComponent(CacheLocation.identity(server))
    }

    public func loadSeed() throws -> Data? {
        guard FileManager.default.fileExists(atPath: file.path) else { return nil }
        return try Data(contentsOf: file)
    }

    public func saveSeed(_ seed: Data) throws {
        let files = FileManager.default
        try files.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        try deleteSeed()
        guard files.createFile(atPath: file.path, contents: seed, attributes: [.posixPermissions: 0o600]) else {
            throw CocoaError(.fileWriteUnknown)
        }
    }

    public func deleteSeed() throws {
        guard FileManager.default.fileExists(atPath: file.path) else { return }
        try FileManager.default.removeItem(at: file)
    }
}

/// The device key's seed in the login keychain, one generic-password item per (bundle ID, server): the release build's
/// store. The item keeps the keychain's default access control: only this application reads it. That holds without a
/// question after an update once a team signs the app (BL-92).
public struct KeychainIdentityStore: IdentityStore, Sendable {
    public let service: String
    public let account: String

    public init(bundleID: String, server: ServerAddress) {
        self.init(service: "\(bundleID).device-key", account: server.key)
    }

    public init(service: String, account: String) {
        self.service = service
        self.account = account
    }

    public func loadSeed() throws -> Data? {
        let query = baseQuery_Matching {
            $0[kSecReturnData as String] = true
            $0[kSecMatchLimit as String] = kSecMatchLimitOne
        }
        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess else { throw IdentityStoreError.keychain(status) }
        guard let data = item as? Data else { throw IdentityStoreError.keychain(errSecDecode) }
        return data
    }

    public func saveSeed(_ seed: Data) throws {
        let attributes = baseAttributes { $0[kSecValueData as String] = seed as CFData }
        let status = SecItemAdd(attributes as CFDictionary, nil)
        if status == errSecDuplicateItem {
            let update: [String: Any] = [kSecValueData as String: seed as CFData]
            let updated = SecItemUpdate(baseQuery_Matching { _ in } as CFDictionary, update as CFDictionary)
            guard updated == errSecSuccess else { throw IdentityStoreError.keychain(updated) }
            return
        }
        guard status == errSecSuccess else { throw IdentityStoreError.keychain(status) }
    }

    public func deleteSeed() throws {
        let status = SecItemDelete(baseQuery_Matching { _ in } as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw IdentityStoreError.keychain(status) }
    }

    private func baseQuery_Matching(_ fill: (inout [String: Any]) -> Void) -> [String: Any] {
        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        fill(&query)
        return query
    }

    private func baseAttributes(_ fill: (inout [String: Any]) -> Void) -> [String: Any] {
        var attributes: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        fill(&attributes)
        return attributes
    }
}
