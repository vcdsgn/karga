import Foundation

/// A Hermes profile the server offers (K79, K80). One the gateway lists but does not serve is not running.
public struct Bot: Sendable, Hashable, Identifiable {
    public let name: String
    public let isRunning: Bool
    public var id: String { name }

    public init(name: String, isRunning: Bool = true) {
        self.name = name
        self.isRunning = isRunning
    }
}

/// The server's bots as its `GET /health` names them, the default bot first.
public struct BotRoster: Sendable, Hashable {
    public let defaultName: String
    public let bots: [Bot]

    public init(defaultName: String, bots: [Bot]) {
        self.defaultName = defaultName
        self.bots = bots
    }

    /// `nil` when the answer names no bot, as a server from before K68 does.
    public init?(health: JSONValue) {
        let clean = { (value: JSONValue?) -> String? in
            let name = value?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            return name.isEmpty ? nil : name
        }
        var listed: [Bot] = []
        if case .array(let rows)? = health["profiles"] {
            for row in rows {
                guard let name = clean(row["name"]), !listed.contains(where: { $0.name == name }) else { continue }
                listed.append(Bot(name: name, isRunning: row["served"]?.boolValue ?? true))
            }
        }
        guard let main = clean(health["profile"]) ?? listed.first?.name else { return nil }
        defaultName = main
        bots = [listed.first { $0.name == main } ?? Bot(name: main)] + listed.filter { $0.name != main }
    }

    public func bot(_ name: String?) -> Bot? {
        bots.first { $0.name == name }
    }

    /// The server's answer, or `nil` when it could not be read.
    public static func fetch(from server: ServerAddress) async -> BotRoster? {
        guard let url = URL(string: "http://\(server.host):\(server.port)/health") else { return nil }
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = 10
        let session = URLSession(configuration: configuration)
        defer { session.finishTasksAndInvalidate() }
        guard let (data, response) = try? await session.data(from: url), (response as? HTTPURLResponse)?.statusCode == 200,
              let health = try? JSONValue.parse(data) else { return nil }
        return BotRoster(health: health)
    }
}
