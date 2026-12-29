import Foundation
import Testing

@testable import KargaKit

/// The whole history on Hermes 1.0's wire, and the server's bots.
@MainActor
struct BotsAndHistoryTests {
    /// Hermes 1.0 as far as the list goes: two bots, each with its open chats and its store behind a cursor.
    private final class Server: @unchecked Sendable {
        private let lock = NSLock()
        private var seen: [(method: String, params: JSONValue)] = []
        private var refusing = false

        var calls: [(method: String, params: JSONValue)] { lock.withLock { seen } }
        func refuse(_ refuse: Bool) { lock.withLock { refusing = refuse } }

        static func row(_ id: String, _ source: String, _ used: Int, title: String? = nil, preview: String? = nil) -> JSONValue {
            var row: JSONValue = ["id": .string(id), "session_id": .string(id), "source": .string(source), "started_at": 1, "last_active_at": .int(Int64(used))]
            if let title { row["title"] = .string(title) }
            if let preview { row["preview"] = .string(preview) }
            return row
        }

        func answer(_ method: String, _ params: JSONValue) -> JSONValue? {
            lock.withLock { seen.append((method, params)) }
            let bot = params["profile"]?.stringValue
            switch method {
            case GatewayMethods.sessionList where bot == "ops":
                return ["scope": "live", "sessions": params["scope"] == "stored" ? [Self.row("ops-1", "local", 9, title: "Ops chat")] : []]
            case GatewayMethods.sessionList:
                switch (params["scope"]?.stringValue, params["cursor"]?.stringValue) {
                case ("live", _):
                    return ["scope": "live", "sessions": [Self.row("open", "karga", 50, title: "Open now"), Self.row("both", "karga", 40, title: "In both")]]
                case ("stored", nil):
                    return ["scope": "stored", "next_cursor": "page-2", "sessions": [
                        Self.row("both", "local", 40, title: "In both"), Self.row("tg", "telegram", 45, title: "Another platform's"),
                        Self.row("unnamed", "local", 30, preview: "the first prompt"), Self.row("blank", "local", 29), ["title": "no id"]]]
                case ("stored", "page-2"):
                    return ["scope": "stored", "sessions": [Self.row("old", "local", 60, title: "Used last, stored late")]]
                default:
                    return nil
                }
            case GatewayMethods.sessionResume:
                let id = params["session_id"] ?? "?"
                return ["session_id": id, "running": false, "messages": [["role": "user", "row_id": 1, "text": .string("in \(bot ?? "default")")]], "open_requests": []]
            case GatewayMethods.sessionEventsSince:
                return ["count": 0, "epoch": "e", "latest_seq": 0, "truncated": false, "events": []]
            default:
                return nil
            }
        }

        func refusal(_ method: String) -> (code: Int, message: String)? {
            lock.withLock { refusing && method == GatewayMethods.sessionList ? (4001, "storage_unavailable") : nil }
        }
    }

    private func start(_ server: Server, bots: String = #"{"ok":true,"profile":"main","profiles":[{"name":"main","served":true},{"name":"ops","served":true},{"name":"lab","served":false}]}"#,
                       defaults: UserDefaults? = nil) async throws -> (AppModel, FakeGateway, UserDefaults) {
        let gateway = FakeGateway()
        gateway.script.hello = [.text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"e","session_authority":true}}}"#)]
        gateway.script.rpcHandler = { server.answer($0, $1) }
        gateway.script.rpcError = { method, _ in server.refusal(method) }
        gateway.script.health = bots
        try gateway.start()
        let store = try defaults ?? #require(UserDefaults(suiteName: "karga.bots.\(UUID().uuidString)"))
        store.set(gateway.address.host, forKey: "karga.server.default.host")
        store.set(gateway.address.port, forKey: "karga.server.default.port")
        let seed = Fixtures.sha256("karga-chat-fixture-v1 device")
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("karga-bots-\(UUID().uuidString)", isDirectory: true)
        let model = AppModel(appName: "Karga Dev Tests", identityFactory: { _ in InMemoryIdentityStore(seed: seed) }, defaults: store, cacheRoot: root)
        await model.start()
        return (model, gateway, store)
    }

    private func wait(_ what: String, until done: () -> Bool) async throws {
        for _ in 0..<100 where !done() {
            try await Task.sleep(for: .milliseconds(50))
        }
        #expect(done(), "\(what)")
    }

    @Test
    func theHistoryIsTheOpenChatsAndTheStoresPagesByLastUse() async throws {
        let (model, gateway, _) = try await start(Server())
        defer { gateway.stop() }
        try await wait("every page") { model.chats.count == 4 }
        #expect(model.chats.map(\.id) == ["old", "open", "both", "unnamed"], "each once, no other platform's, none without a name")
        #expect(model.chats.last?.name == "the first prompt")
        #expect(!model.chatsAreStale)
    }

    @Test
    func aListThatCannotBeReadKeepsTheOneBefore() async throws {
        let server = Server()
        let (model, gateway, _) = try await start(server)
        defer { gateway.stop() }
        try await wait("every page") { model.chats.count == 4 }
        server.refuse(true)
        await model.refreshChats()
        #expect(model.chats.count == 4)
        #expect(model.chatsAreStale)
        server.refuse(false)
        await model.refreshChats()
        #expect(!model.chatsAreStale)
    }

    @Test
    func aBotHasItsOwnChatsAndDraftAndEveryCallNamesIt() async throws {
        let server = Server()
        let (model, gateway, defaults) = try await start(server)
        defer { gateway.stop() }
        try await wait("the bots") { model.roster != nil && model.chats.count == 4 }
        #expect(model.roster?.bots.map(\.name) == ["main", "ops", "lab"])
        #expect(model.botName == "main")
        #expect(server.calls.allSatisfy { $0.params["profile"] == nil }, "the default bot is named by naming none")
        model.draft = "for main"

        await model.switchBot(to: "lab")
        #expect(model.botName == "main", "a bot that is not running cannot be opened")

        let before = server.calls.count
        await model.switchBot(to: "ops")
        #expect(model.draft == "")
        try await wait("the other bot's chats") { model.chats.map(\.id) == ["ops-1"] && model.state.phase == .live }
        #expect(model.speaker == "ops")
        #expect(model.state.transcript.rows.map(\.text) == ["in ops"])
        let named = server.calls.dropFirst(before).filter { $0.method.hasPrefix("session.") }
        #expect(!named.isEmpty && named.allSatisfy { $0.params["profile"] == "ops" })
        #expect(defaults.string(forKey: "karga.bot.\(gateway.address.key)") == "ops", "this Mac opens on it next time")

        await model.switchBot(to: "main")
        #expect(model.draft == "for main")
        try await wait("the first bot's chats") { model.chats.count == 4 }
    }

    @Test
    func aBotThatLeftTheServerGivesWayToTheDefault() async throws {
        let defaults = try #require(UserDefaults(suiteName: "karga.bots.\(UUID().uuidString)"))
        let server = Server()
        let (model, gateway, _) = try await start(server, bots: #"{"profile":"main","profiles":[{"name":"main"},{"name":"ops"}]}"#, defaults: defaults)
        defer { gateway.stop() }
        try await wait("the bots") { model.roster != nil }
        await model.switchBot(to: "ops")
        gateway.script.health = #"{"profile":"main","profiles":[{"name":"main"}]}"#
        await model.refreshBots()
        #expect(model.botName == "main")
        #expect(model.speaker == "Hermes", "one bot is not named")
    }

    @Test
    func aServerSaysItsBotsInHealthsOldShapesToo() throws {
        #expect(BotRoster(health: ["ok": true]) == nil)
        #expect(BotRoster(health: ["profile": " main "]) == BotRoster(defaultName: "main", bots: [Bot(name: "main")]))
        let unlisted = BotRoster(health: ["profile": "main", "profiles": [["name": "ops"], ["name": "ops"], ["served": true]]])
        #expect(unlisted?.bots.map(\.name) == ["main", "ops"])
    }
}
