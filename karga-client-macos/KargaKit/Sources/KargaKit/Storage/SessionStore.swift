import Foundation

/// The last chat this device showed, as cached: shown immediately on open (spec §4.1 step 1).
public struct SessionSnapshot: Sendable, Hashable, Codable {
    public var sessionId: String
    /// The id `session.resume` takes (the listing's); the gateway does not know the runtime id above.
    public var resumeHandle: String? = nil
    public var title: String?
    public var source: String?
    public var transcript: Transcript
    public var info: SessionInfoPayload?
    public var openRequests: [OpenRequestEntry]
    public var epoch: String?
    public var latestSeq: Int64?
    public var savedAt: Date

    public init(sessionId: String, title: String? = nil, source: String? = nil, transcript: Transcript = Transcript(), info: SessionInfoPayload? = nil,
                openRequests: [OpenRequestEntry] = [], epoch: String? = nil, latestSeq: Int64? = nil, savedAt: Date = Date(), resumeHandle: String? = nil) {
        self.sessionId = sessionId
        self.resumeHandle = resumeHandle
        self.title = title
        self.source = source
        self.transcript = transcript
        self.info = info
        self.openRequests = openRequests
        self.epoch = epoch
        self.latestSeq = latestSeq
        self.savedAt = savedAt
    }
}

/// A per-server, per-profile cache: never shared across identities (Karga Dev and Karga read different roots).
public protocol SessionStore: Sendable {
    func loadSnapshot() async throws -> SessionSnapshot?
    func save(snapshot: SessionSnapshot) async throws
    func loadOutbox() async throws -> Outbox
    func save(outbox: Outbox) async throws
}

/// The root every store writes under: `Application Support/<app name>/<server identity>/<profile>`.
public enum CacheLocation {
    public static func defaultRoot(appName: String, server: ServerAddress, profile: String) throws -> URL {
        let base = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        return base.appendingPathComponent(appName, isDirectory: true).appendingPathComponent(identity(server), isDirectory: true).appendingPathComponent(profile, isDirectory: true)
    }

    /// The folder of a bot's chats beside the default bot's: never another bot's, whatever the names hold.
    public static func folder(bot: String?) -> String {
        guard let bot else { return "default" }
        return "bot-" + Data(bot.utf8).map { String(format: "%02x", $0) }.joined()
    }

    /// `host-port`, made safe for a folder name.
    public static func identity(_ server: ServerAddress) -> String {
        let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: ".-"))
        let raw = "\(server.host)-\(server.port)"
        return String(raw.unicodeScalars.map { allowed.contains($0) ? Character($0) : "_" })
    }
}

public actor InMemorySessionStore: SessionStore {
    private var snapshotValue: SessionSnapshot?
    private var outboxValue = Outbox()

    public init() {}

    public func loadSnapshot() async throws -> SessionSnapshot? {
        snapshotValue
    }

    public func save(snapshot: SessionSnapshot) async throws {
        snapshotValue = snapshot
    }

    public func loadOutbox() async throws -> Outbox {
        outboxValue
    }

    public func save(outbox: Outbox) async throws {
        outboxValue = outbox
    }
}

/// The one decoder and encoder of the cache's files (`session.json`, `outbox.json`): dates as milliseconds since 1970.
/// A snapshot handed to the app from outside (`KARGA_DEV_SNAPSHOT`, a UI test's) is read in this shape.
public enum SessionStoreJSON {
    public static let decoder: JSONDecoder = {
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .millisecondsSince1970
        return decoder
    }()

    public static let encoder: JSONEncoder = {
        let encoder = JSONEncoder()
        encoder.dateEncodingStrategy = .millisecondsSince1970
        return encoder
    }()
}

/// Codable files, written atomically: `session.json` and `outbox.json`.
public struct FileSessionStore: SessionStore {
    public let root: URL

    public init(root: URL) {
        self.root = root
    }

    public init(appName: String, server: ServerAddress, profile: String) throws {
        try self.init(root: CacheLocation.defaultRoot(appName: appName, server: server, profile: profile))
    }

    private var sessionURL: URL {
        root.appendingPathComponent("session.json")
    }

    private var outboxURL: URL {
        root.appendingPathComponent("outbox.json")
    }

    public func loadSnapshot() async throws -> SessionSnapshot? {
        try read(SessionSnapshot.self, from: sessionURL)
    }

    public func save(snapshot: SessionSnapshot) async throws {
        try write(snapshot, to: sessionURL)
    }

    public func loadOutbox() async throws -> Outbox {
        try read(Outbox.self, from: outboxURL) ?? Outbox()
    }

    public func save(outbox: Outbox) async throws {
        try write(outbox, to: outboxURL)
    }

    public func erase() throws {
        try? FileManager.default.removeItem(at: root)
    }

    private func read<T: Decodable>(_ type: T.Type, from url: URL) throws -> T? {
        guard FileManager.default.fileExists(atPath: url.path) else { return nil }
        return try SessionStoreJSON.decoder.decode(T.self, from: Data(contentsOf: url))
    }

    private func write<T: Encodable>(_ value: T, to url: URL) throws {
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        try SessionStoreJSON.encoder.encode(value).write(to: url, options: .atomic)
    }
}
