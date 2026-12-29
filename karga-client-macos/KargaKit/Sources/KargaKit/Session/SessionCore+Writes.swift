import Foundation

/// A change to one chat, from the sidebar's menu (M17.04).
public enum ChatWrite: Sendable, Hashable {
    case rename(String)
    case pin(Bool)
    /// A new chat with the whole of this one in it.
    case branch
    case delete

    /// The session authority's name of the write.
    var operation: String {
        switch self {
        case .rename: "rename"
        case .pin: "sidebar"
        case .branch: "branch"
        case .delete: "delete"
        }
    }

    fileprivate var payload: JSONValue {
        switch self {
        case .rename(let title): ["title": .string(title)]
        case .pin(let pinned): ["pinned": .bool(pinned)]
        case .branch, .delete: [:]
        }
    }

    fileprivate var fencesGeneration: Bool { self == .branch || self == .delete }
}

public enum ChatWriteResult: Sendable, Hashable {
    /// Made. `title`: the name the server kept. `branch`: the new chat's id.
    case done(title: String? = nil, branch: String? = nil)
    /// A reply runs in the chat, and the server waits for its end.
    case busy
    case refused
    /// This server does not have the write.
    case unsupported
    /// No answer: it may have been made. The same write again is answered by the server, never made twice.
    case unconfirmed
}

/// A write whose answer is missing, word for word.
struct UnansweredWrite: Sendable, Hashable {
    let write: ChatWrite
    let params: JSONValue
}

extension SessionCore {
    /// Whether this server pins and branches: Hermes 1.0 and later. An older one renames and deletes.
    public var pinsAndBranches: Bool {
        get async { await owner.isSessionAuthority }
    }

    /// One write to a stored chat (Android's `StoredChatWriteRpc`). Hermes 1.0 takes it behind the chat's revision (and
    /// its generation, for a delete and a branch), which a resume without its rows gives; a refusal that carries newer
    /// ones is tried once more behind them. An older gateway has a verb for a rename and a delete.
    public func write(_ write: ChatWrite, to chat: String) async -> ChatWriteResult {
        let kind = "\(chat) \(write.operation)"
        let result: ChatWriteResult
        do {
            if await owner.isSessionAuthority {
                result = try await fencedWrite(write, to: chat, kind: kind)
            } else {
                result = try await verb(write, to: chat)
            }
        } catch ConnectionOwner.OwnerError.rpc(let error) {
            result = Self.outcome(of: error, for: write)
        } catch {
            return .unconfirmed
        }
        if result != .unconfirmed { unanswered[kind] = nil }
        if write == .delete, case .done = result { await forget(chat) }
        return result
    }

    private func fencedWrite(_ write: ChatWrite, to chat: String, kind: String) async throws -> ChatWriteResult {
        var params: JSONValue
        if let kept = unanswered[kind], kept.write == write {
            params = kept.params
        } else {
            let resumed = try await fences(of: chat)
            guard resumed["stored_session_id"]?.stringValue == chat, resumed["session_id"]?.stringValue == chat, let revision = resumed["revision"]?.intValue else { return .refused }
            let generation = resumed["execution_generation"]?.intValue
            if write.fencesGeneration, generation == nil { return .refused }
            params = Self.params(write, chat: chat, revision: revision, generation: generation)
        }
        for isLast in [false, true] {
            unanswered[kind] = UnansweredWrite(write: write, params: params)
            do {
                let result = try await call(GatewayMethods.sessionMutate, params: params, timeout: config.rpcTimeout)
                return Self.read(result, of: write, chat: chat)
            } catch ConnectionOwner.OwnerError.rpc(let error) {
                guard !isLast, ["revision_conflict", "stale_generation"].contains(Self.reason(error)), let revision = error.data?["revision"]?.intValue,
                      let generation = error.data?["execution_generation"]?.intValue else { throw ConnectionOwner.OwnerError.rpc(error) }
                params = Self.params(write, chat: chat, revision: revision, generation: generation)
            }
        }
        return .refused
    }

    private func fences(of chat: String) async throws -> JSONValue {
        try await call(GatewayMethods.sessionResume, params: ["session_id": .string(chat), "defer_history": true, "omit_messages": true], timeout: config.rpcTimeout)
    }

    /// Every try has a request id of its own: the same one behind other fences is a conflict.
    private static func params(_ write: ChatWrite, chat: String, revision: Int64, generation: Int64?) -> JSONValue {
        var params: JSONValue = ["session_id": .string(chat), "request_id": .string(UUID().uuidString), "expected_revision": .int(revision),
                                 "operation": .string(write.operation), "payload": write.payload]
        if write.fencesGeneration, let generation { params["expected_generation"] = .int(generation) }
        return params
    }

    /// An answer that does not name this very write says nothing about it.
    private static func read(_ result: JSONValue, of write: ChatWrite, chat: String) -> ChatWriteResult {
        guard result["session_id"]?.stringValue == chat, result["operation"]?.stringValue == write.operation else { return .unconfirmed }
        switch write {
        case .rename(let title):
            return .done(title: result["title"]?.stringValue ?? title)
        case .pin:
            return .done()
        case .branch:
            guard let child = result["branched_session_id"]?.stringValue, !child.isEmpty, child != chat else { return .unconfirmed }
            return .done(branch: child)
        case .delete:
            return result["deleted_ids"]?.arrayValue?.contains(.string(chat)) == true ? .done() : .unconfirmed
        }
    }

    private func verb(_ write: ChatWrite, to chat: String) async throws -> ChatWriteResult {
        switch write {
        case .rename(let title):
            // this verb takes the runtime id
            guard let runtime = try await fences(of: chat)["session_id"]?.stringValue else { return .refused }
            let result = try await call(GatewayMethods.sessionTitle, params: ["session_id": .string(runtime), "title": .string(title)], timeout: config.rpcTimeout)
            guard result["pending"]?.boolValue != true, let kept = result["title"]?.stringValue, !kept.isEmpty else { return .unconfirmed }
            return .done(title: kept)
        case .delete:
            let result = try await call(GatewayMethods.sessionDelete, params: ["session_id": .string(chat)], timeout: config.rpcTimeout)
            return result["deleted"]?.stringValue == chat ? .done() : .unconfirmed
        case .pin, .branch:
            return .unsupported
        }
    }

    private static func reason(_ error: RpcError) -> String {
        (error.data?["reason"]?.stringValue ?? "").lowercased()
    }

    private static func outcome(of error: RpcError, for write: ChatWrite) -> ChatWriteResult {
        let reason = reason(error)
        // a chat that is gone is deleted: also the end of a delete whose answer was lost
        if write == .delete, error.code == 4007 || reason == "not_found" { return .done() }
        if reason == "session_busy" || reason == "unknown_execution" || (write == .delete && error.code == 4023) { return .busy }
        return error.code == -32601 ? .unsupported : .refused
    }

    /// What this Mac keeps for a chat that is gone: its unsent messages, and the window if it shows it.
    private func forget(_ chat: String) async {
        for entry in outbox.entries where entry.chat == chat { outbox.remove(entry.id) }
        state.outbox = outbox.entries
        publish()
        if openChat == chat || state.chatId == chat { await newChat() }
    }
}
