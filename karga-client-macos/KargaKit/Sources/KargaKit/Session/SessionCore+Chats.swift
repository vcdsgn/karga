import Foundation

/// What one read of the bot's chats gave.
public struct ChatListing: Sendable, Hashable {
    /// Newest first, each chat once.
    public var chats: [SessionListRow] = []
    /// Whether these are all the chats there are to list. If not, a chat that is missing here may still exist.
    public var isWhole = false
    /// Whether a read failed: what is shown may be out of date.
    public var hasFailed = false

    public init(chats: [SessionListRow] = [], isWhole: Bool = false, hasFailed: Bool = false) {
        self.chats = chats
        self.isWhole = isWhole
        self.hasFailed = hasFailed
    }
}

extension SessionCore {
    /// The largest page the gateway answers.
    private static let page: Int64 = 200
    /// 1000 of the store's rows, the most recently active first. A store grows with every platform's conversations, so
    /// the read is bounded, as on Android.
    public static let allPages = 5

    /// A call for this core's bot. The default bot is named by naming none, as every frame was before bots (K79).
    func call(_ method: String, params: JSONValue? = nil, timeout: TimeInterval? = nil) async throws -> JSONValue {
        guard let bot = config.bot else { return try await owner.call(method, params: params, timeout: timeout) }
        var named = params ?? .object([:])
        named["profile"] = .string(bot)
        return try await owner.call(method, params: named, timeout: timeout)
    }

    /// The bot's chats. Up to Hermes 0.23.4 `session.list` answers the store. From 1.0 it answers the open chats, and
    /// the store by `scope: "stored"`, page by page; a chat is in one of the two (karga-dev #26, #30), so both are read.
    /// `pages`: how many of the store's pages at most; one is enough to see what changed.
    public func listChats(pages: Int = SessionCore.allPages) async -> ChatListing {
        guard await owner.isSessionAuthority else {
            guard let list = try? await list(SessionListParams(limit: config.listLimit)) else { return ChatListing(hasFailed: true) }
            return Self.listing([list], isWhole: Int64(list.sessions.count) < config.listLimit, hasFailed: false)
        }
        var read: [SessionListResult] = []
        var hasFailed = false
        if let open = await feed("live") { read.append(open) } else { hasFailed = true }
        var cursor: String?
        var isWhole = false
        for index in 0..<pages {
            guard let stored = await feed("stored", cursor: cursor) else {
                hasFailed = true
                break
            }
            read.append(stored)
            cursor = stored.nextCursor
            if cursor == nil || index == Self.allPages - 1 {
                isWhole = true
                break
            }
        }
        return Self.listing(read, isWhole: isWhole && !hasFailed, hasFailed: hasFailed)
    }

    /// One page of a feed; a gateway that refuses the picker's fields is asked again without them.
    private func feed(_ scope: String, cursor: String? = nil) async -> SessionListResult? {
        for picker in [true, nil] as [Bool?] {
            do {
                return try await list(SessionListParams(limit: Self.page, scope: scope, picker: picker, cursor: cursor))
            } catch ConnectionOwner.OwnerError.rpc {
                continue
            } catch {
                return nil
            }
        }
        return nil
    }

    private func list(_ params: SessionListParams) async throws -> SessionListResult {
        let result = try await call(GatewayMethods.sessionList, params: JSONValue.encoding(params), timeout: config.rpcTimeout)
        return try result.decoding(as: SessionListResult.self)
    }

    private static func listing(_ pages: [SessionListResult], isWhole: Bool, hasFailed: Bool) -> ChatListing {
        var seen = Set<String>()
        let chats = pages.flatMap(\.kargaChats).filter { $0.name != nil && seen.insert($0.id).inserted }
        // two feeds, each newest first: one order by last use, and the server's own where the times agree or are missing
        let sorted = chats.enumerated().sorted { one, other in
            let (first, second) = (one.element.usedAt ?? 0, other.element.usedAt ?? 0)
            return first == second ? one.offset < other.offset : first > second
        }
        return ChatListing(chats: sorted.map(\.element), isWhole: isWhole, hasFailed: hasFailed)
    }
}
