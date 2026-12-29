import Foundation

// Call params and result shapes (Android `contract/generated/*Params.kt`, `*Result.kt`). Params are what the
// Mac sends; results are lenient: a collection that is missing or `null` reads as empty, a field of an unexpected
// type reads as absent, and only an identifier the call exists for (`session_id` and the like) is required.

// MARK: Ping and capabilities

public struct PingResult: Sendable, Hashable, Codable {
    public var pong: Bool?
}

/// `client.capabilities`: sent right after `gateway.ready` and before the first `session.resume`. Without
/// `server_requests` the gateway never writes a prompt to this socket (M0 finding F-A).
public struct ClientCapabilitiesParams: Sendable, Hashable, Codable {
    public var serverRequests: Bool

    public init(serverRequests: Bool = true) {
        self.serverRequests = serverRequests
    }

    private enum CodingKeys: String, CodingKey { case serverRequests = "server_requests" }
}

/// The reply names the server requests the gateway may send. `canonical_clarify_batch` and `declines_not_shown`
/// postdate the Android contract cut and are added by hand (M1-start.md §1).
public struct ClientCapabilitiesResult: Sendable, Hashable, Codable {
    public var serverRequests: [String]
    public var canonicalClarifyBatch: Bool?
    public var declinesNotShown: Bool?
    public var clientActivity: Bool?

    public init(serverRequests: [String] = [], canonicalClarifyBatch: Bool? = nil, declinesNotShown: Bool? = nil, clientActivity: Bool? = nil) {
        self.serverRequests = serverRequests
        self.canonicalClarifyBatch = canonicalClarifyBatch
        self.declinesNotShown = declinesNotShown
        self.clientActivity = clientActivity
    }

    private enum CodingKeys: String, CodingKey {
        case serverRequests = "server_requests"
        case canonicalClarifyBatch = "canonical_clarify_batch"
        case declinesNotShown = "declines_not_shown"
        case clientActivity = "client_activity"
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        serverRequests = try container.decodeIfPresent([String].self, forKey: .serverRequests) ?? []
        canonicalClarifyBatch = try container.decodeIfPresent(Bool.self, forKey: .canonicalClarifyBatch)
        declinesNotShown = try container.decodeIfPresent(Bool.self, forKey: .declinesNotShown)
        clientActivity = try container.decodeIfPresent(Bool.self, forKey: .clientActivity)
    }
}

// MARK: Sessions

/// `session.create`. New Karga chats use source `karga` (K29); an unset field stays off the wire.
public struct SessionCreateParams: Sendable, Hashable, Codable {
    public var source: String
    public var profile: String?
    public var idempotencyKey: String?
    public var title: String?

    public init(source: String = "karga", profile: String? = nil, idempotencyKey: String? = nil, title: String? = nil) {
        self.source = source
        self.profile = profile
        self.idempotencyKey = idempotencyKey
        self.title = title
    }

    private enum CodingKeys: String, CodingKey {
        case source, profile, title
        case idempotencyKey = "idempotency_key"
    }
}

/// One row of the transcript as `session.resume` / `session.create` return it. A tool row carries `name`,
/// `args` and `tool_call_id` and has no `row_id` (M0 trace: "tool rows have row_id: null").
public struct TranscriptMessage: Sendable, Hashable, Codable {
    public var role: String
    public var rowId: Int64?
    public var text: String?
    public var content: JSONValue?
    public var name: String?
    public var args: JSONValue?
    public var reasoning: String?
    public var timestamp: Double?
    public var toolCallId: String?
    public var displayKind: String?
    public var displayMetadata: JSONValue?
    public var context: String?
    public var labels: [JSONValue]?

    public var isTool: Bool { role == "tool" }

    /// Text as Android flattens it (a string, or an array of parts).
    public var flattenedText: String {
        if let text { return text }
        return content?.flattenedText ?? ""
    }

    private enum CodingKeys: String, CodingKey {
        case role, text, content, name, args, reasoning, timestamp, context, labels
        case rowId = "row_id"
        case toolCallId = "tool_call_id"
        case displayKind = "display_kind"
        case displayMetadata = "display_metadata"
    }
}

/// The turn that is running while another device resumes the chat: `assistant` is the text so far and the next
/// live delta carries `offset == len(assistant)` (M0 question 4, proven).
public struct InflightTurn: Sendable, Hashable, Codable {
    public var user: String?
    public var assistant: String?
    public var streaming: Bool?
    public var status: String?
    public var error: String?
    public var recoverable: Bool?
    public var displayKind: String?

    public var assistantText: String { assistant ?? "" }

    private enum CodingKeys: String, CodingKey {
        case user, assistant, streaming, status, error, recoverable
        case displayKind = "display_kind"
    }
}

public struct QueuedPrompt: Sendable, Hashable, Codable {
    public var user: String?
}

/// A prompt still waiting for a person, as `session.resume` and `session.events.since` list it. The same shape
/// as a server request (`id` is the `srq-…` frame id); it is the authoritative list of open prompts.
public struct OpenRequestEntry: Sendable, Hashable, Codable {
    public var id: String
    public var method: String
    public var params: JSONValue

    public init(id: String, method: String, params: JSONValue) {
        self.id = id
        self.method = method
        self.params = params
    }

    /// The prompt's own identity (`request_id` in its params): what `approval.respond` and `clarify.lock` take.
    public var requestID: String? { params["request_id"]?.stringValue }

    /// The approval's fields, when this is an `approval` request of a shape this build knows.
    public var approval: ApprovalRequestParams? {
        method == "approval" ? params.decodingLenient(as: ApprovalRequestParams.self) : nil
    }

    /// The clarify's fields (one question or a batch), when this is a `clarify` request this build knows.
    public var clarify: ClarifyRequestParams? {
        method == "clarify" ? params.decodingLenient(as: ClarifyRequestParams.self) : nil
    }
}

public struct SessionResumeParams: Sendable, Hashable, Codable {
    public var sessionId: String
    public var source: String?

    public init(sessionId: String, source: String = "karga") {
        self.sessionId = sessionId
        self.source = source
    }

    private enum CodingKeys: String, CodingKey { case sessionId = "session_id", source }
}

/// `session.resume` of the stored id. The reply attaches this socket to the chat alongside every other attached
/// device, and carries the runtime `session_id` the live methods take.
public struct SessionResumeResult: Sendable, Hashable, Codable {
    /// The runtime id: `session.events.since`, `prompt.submit`, `approval.respond`, `session.interrupt` take it
    /// while attached. It changes per gateway process.
    public var sessionId: String
    public var resumed: String?
    public var running: Bool?
    public var status: LiveSessionStatus?
    public var messageCount: Int64?
    public var messages: [TranscriptMessage]
    public var messagesOmitted: Bool?
    public var inflight: InflightTurn?
    public var queued: QueuedPrompt?
    public var openRequests: [OpenRequestEntry]
    public var pendingApproval: JSONValue?
    public var info: SessionInfoPayload?
    public var startedAt: Double?
    public var turnStartedAt: Double?
    public var sessionKey: String?
    public var storedSessionId: String?

    public init(
        sessionId: String,
        resumed: String? = nil,
        running: Bool? = nil,
        status: LiveSessionStatus? = nil,
        messageCount: Int64? = nil,
        messages: [TranscriptMessage] = [],
        messagesOmitted: Bool? = nil,
        inflight: InflightTurn? = nil,
        queued: QueuedPrompt? = nil,
        openRequests: [OpenRequestEntry] = [],
        pendingApproval: JSONValue? = nil,
        info: SessionInfoPayload? = nil,
        startedAt: Double? = nil,
        turnStartedAt: Double? = nil,
        sessionKey: String? = nil,
        storedSessionId: String? = nil
    ) {
        self.sessionId = sessionId
        self.resumed = resumed
        self.running = running
        self.status = status
        self.messageCount = messageCount
        self.messages = messages
        self.messagesOmitted = messagesOmitted
        self.inflight = inflight
        self.queued = queued
        self.openRequests = openRequests
        self.pendingApproval = pendingApproval
        self.info = info
        self.startedAt = startedAt
        self.turnStartedAt = turnStartedAt
        self.sessionKey = sessionKey
        self.storedSessionId = storedSessionId
    }

    private enum CodingKeys: String, CodingKey {
        case resumed, running, status, messages, inflight, queued, info
        case sessionId = "session_id"
        case messageCount = "message_count"
        case messagesOmitted = "messages_omitted"
        case openRequests = "open_requests"
        case pendingApproval = "pending_approval"
        case startedAt = "started_at"
        case turnStartedAt = "turn_started_at"
        case sessionKey = "session_key"
        case storedSessionId = "stored_session_id"
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        sessionId = try container.decode(String.self, forKey: .sessionId)
        resumed = try container.decodeIfPresent(String.self, forKey: .resumed)
        running = try container.decodeIfPresent(Bool.self, forKey: .running)
        status = try container.decodeIfPresent(LiveSessionStatus.self, forKey: .status)
        messageCount = try container.decodeIfPresent(Int64.self, forKey: .messageCount)
        // one undecodable row never costs the reply (Android drops the row, never the reply)
        messages = (try? container.decodeIfPresent([TranscriptMessage].self, forKey: .messages)) ?? []
        messagesOmitted = try container.decodeIfPresent(Bool.self, forKey: .messagesOmitted)
        inflight = try? container.decodeIfPresent(InflightTurn.self, forKey: .inflight)
        queued = try? container.decodeIfPresent(QueuedPrompt.self, forKey: .queued)
        openRequests = (try? container.decodeIfPresent([OpenRequestEntry].self, forKey: .openRequests)) ?? []
        pendingApproval = try container.decodeIfPresent(JSONValue.self, forKey: .pendingApproval)
        info = try? container.decodeIfPresent(SessionInfoPayload.self, forKey: .info)
        startedAt = try container.decodeIfPresent(Double.self, forKey: .startedAt)
        turnStartedAt = try container.decodeIfPresent(Double.self, forKey: .turnStartedAt)
        sessionKey = try container.decodeIfPresent(String.self, forKey: .sessionKey)
        storedSessionId = try container.decodeIfPresent(String.self, forKey: .storedSessionId)
    }
}

public struct SessionCreateResult: Sendable, Hashable, Codable {
    public var sessionId: String
    public var storedSessionId: String
    public var messageCount: Int64?
    public var messages: [TranscriptMessage]
    public var info: SessionInfoPayload?

    private enum CodingKeys: String, CodingKey {
        case messages, info
        case sessionId = "session_id"
        case storedSessionId = "stored_session_id"
        case messageCount = "message_count"
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        sessionId = try container.decode(String.self, forKey: .sessionId)
        storedSessionId = try container.decode(String.self, forKey: .storedSessionId)
        messageCount = try container.decodeIfPresent(Int64.self, forKey: .messageCount)
        messages = (try? container.decodeIfPresent([TranscriptMessage].self, forKey: .messages)) ?? []
        info = try? container.decodeIfPresent(SessionInfoPayload.self, forKey: .info)
    }
}

public struct SessionListParams: Sendable, Hashable, Codable {
    public var limit: Int64?
    public var includeHidden: Bool?
    public var title: String?
    /// From Hermes 1.0: `live`, the chats that are open, or `stored`, the store's rows behind `cursor`.
    public var scope: String?
    /// Adds when a chat was last active and its first prompt.
    public var picker: Bool?
    public var cursor: String?

    public init(limit: Int64? = nil, includeHidden: Bool? = nil, title: String? = nil, scope: String? = nil, picker: Bool? = nil, cursor: String? = nil) {
        self.limit = limit
        self.includeHidden = includeHidden
        self.title = title
        self.scope = scope
        self.picker = picker
        self.cursor = cursor
    }

    private enum CodingKeys: String, CodingKey {
        case limit, title, scope, picker, cursor
        case includeHidden = "include_hidden"
    }
}

/// One chat in `session.list`. The gateway cannot filter by source (M0 question 1): the client keeps the rows
/// whose `source` is `karga`.
public struct SessionListRow: Sendable, Hashable, Codable {
    public var id: String
    public var title: String?
    public var preview: String?
    public var startedAt: Double?
    public var messageCount: Int64?
    public var liveMessageCount: Int64?
    public var source: String?
    public var lineageRootId: String?
    public var resolvedId: String?
    /// Hermes 1.0, asked with `picker`.
    public var lastActiveAt: Double?
    /// Hermes 1.0, asked with `picker`; `nil`: the server does not say.
    public var pinned: Bool?

    /// A chat of the bot's own platform (K29, K38), what the open policy and the list keep: `karga` as Hermes up to
    /// 0.23.4 and karga-core's ledger say it, `local` as Hermes 1.0 stores it. Not another platform's conversation.
    public var isKargaChat: Bool { source == "karga" || source == "local" }

    /// The chat's name; one Hermes left untitled is named by its first prompt. `nil`: nothing to show.
    public var name: String? {
        [title, preview].lazy.compactMap { $0?.trimmingCharacters(in: .whitespacesAndNewlines) }.first { !$0.isEmpty }
    }

    /// When the chat was last used, as far as the server says.
    public var usedAt: Double? { lastActiveAt ?? startedAt }

    private enum CodingKeys: String, CodingKey {
        case id, title, preview, source, pinned
        case startedAt = "started_at"
        case messageCount = "message_count"
        case liveMessageCount = "live_message_count"
        case lineageRootId = "_lineage_root_id"
        case resolvedId = "resolved_id"
        case lastActiveAt = "last_active_at"
        case sessionId = "session_id"
    }

    /// The chat's handle is `session_id`, the tip of its lineage, where the row has one; else `id`.
    public init(from decoder: Decoder) throws {
        let row = try decoder.container(keyedBy: CodingKeys.self)
        let tip = try? row.decodeIfPresent(String.self, forKey: .sessionId)
        id = if let tip, !tip.isEmpty { tip } else { try row.decode(String.self, forKey: .id) }
        title = try? row.decodeIfPresent(String.self, forKey: .title)
        preview = try? row.decodeIfPresent(String.self, forKey: .preview)
        startedAt = try? row.decodeIfPresent(Double.self, forKey: .startedAt)
        messageCount = try? row.decodeIfPresent(Int64.self, forKey: .messageCount)
        liveMessageCount = try? row.decodeIfPresent(Int64.self, forKey: .liveMessageCount)
        source = try? row.decodeIfPresent(String.self, forKey: .source)
        lineageRootId = try? row.decodeIfPresent(String.self, forKey: .lineageRootId)
        resolvedId = try? row.decodeIfPresent(String.self, forKey: .resolvedId)
        lastActiveAt = try? row.decodeIfPresent(Double.self, forKey: .lastActiveAt)
        pinned = try? row.decodeIfPresent(Bool.self, forKey: .pinned)
    }

    public func encode(to encoder: Encoder) throws {
        var row = encoder.container(keyedBy: CodingKeys.self)
        try row.encode(id, forKey: .id)
        try row.encodeIfPresent(title, forKey: .title)
        try row.encodeIfPresent(preview, forKey: .preview)
        try row.encodeIfPresent(startedAt, forKey: .startedAt)
        try row.encodeIfPresent(messageCount, forKey: .messageCount)
        try row.encodeIfPresent(liveMessageCount, forKey: .liveMessageCount)
        try row.encodeIfPresent(source, forKey: .source)
        try row.encodeIfPresent(lineageRootId, forKey: .lineageRootId)
        try row.encodeIfPresent(resolvedId, forKey: .resolvedId)
        try row.encodeIfPresent(lastActiveAt, forKey: .lastActiveAt)
        try row.encodeIfPresent(pinned, forKey: .pinned)
    }
}

public struct SessionListResult: Sendable, Hashable, Codable {
    public var sessions: [SessionListRow]
    /// Where the store's next page starts; `nil` once the listing is exhausted.
    public var nextCursor: String?

    public init(sessions: [SessionListRow] = []) {
        self.sessions = sessions
    }

    private enum CodingKeys: String, CodingKey {
        case sessions
        case nextCursor = "next_cursor"
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        // a row that cannot be read is left out, never the whole list with it
        let rows = (try? container.decodeIfPresent([JSONValue].self, forKey: .sessions)) ?? []
        sessions = rows.compactMap { $0.decodingLenient(as: SessionListRow.self) }
        nextCursor = (try? container.decodeIfPresent(String.self, forKey: .nextCursor)).flatMap { $0.isEmpty ? nil : $0 }
    }

    /// The Karga chats only, most recent first as the gateway lists them.
    public var kargaChats: [SessionListRow] { sessions.filter(\.isKargaChat) }
}

/// `session.most_recent` takes no params and spans every source; `sessionID` is `nil` when there is none.
public struct SessionMostRecentResult: Sendable, Hashable, Codable {
    public var sessionId: String?
    public var source: String?
    public var startedAt: Double?
    public var title: String?

    public var isKargaChat: Bool { source == "karga" || source == "local" }

    private enum CodingKeys: String, CodingKey {
        case source, title
        case sessionId = "session_id"
        case startedAt = "started_at"
    }
}

public struct SessionEventsSinceParams: Sendable, Hashable, Codable {
    public var sessionId: String
    public var lastSeen: Int64
    public var replayEpoch: String?

    public init(sessionId: String, lastSeen: Int64, replayEpoch: String? = nil) {
        self.sessionId = sessionId
        self.lastSeen = lastSeen
        self.replayEpoch = replayEpoch
    }

    private enum CodingKeys: String, CodingKey {
        case sessionId = "session_id"
        case lastSeen = "last_seen"
        case replayEpoch = "replay_epoch"
    }
}

/// `session.events.since`: the events after `last_seen`, the ring's `latest_seq` and `epoch`, whether the ring
/// had already dropped some (`truncated`), and the prompts still open. A new epoch or `truncated` means "drop
/// the local view and refetch" (DESIGN.md §6). After a gateway restart the ring answers `count 0`,
/// `latest_seq 0` and the new epoch, with no error (M0 gap G4).
public struct SessionEventsSinceResult: Sendable, Hashable, Codable {
    public var count: Int64
    public var epoch: String
    public var latestSeq: Int64
    public var truncated: Bool
    public var openRequests: [OpenRequestEntry]
    /// Every replayed entry as it came; `events` is the decodable subset.
    public var rawEvents: [JSONValue]
    public var events: [GatewayEventParams]

    public init(count: Int64 = 0, epoch: String, latestSeq: Int64 = 0, truncated: Bool = false, openRequests: [OpenRequestEntry] = [], events: [GatewayEventParams] = []) {
        self.count = count
        self.epoch = epoch
        self.latestSeq = latestSeq
        self.truncated = truncated
        self.openRequests = openRequests
        self.rawEvents = events.map { (try? JSONValue.encoding($0)) ?? [:] }
        self.events = events
    }

    private enum CodingKeys: String, CodingKey {
        case count, epoch, events, truncated
        case latestSeq = "latest_seq"
        case openRequests = "open_requests"
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        count = try container.decodeIfPresent(Int64.self, forKey: .count) ?? 0
        epoch = try container.decode(String.self, forKey: .epoch)
        latestSeq = try container.decodeIfPresent(Int64.self, forKey: .latestSeq) ?? 0
        truncated = try container.decodeIfPresent(Bool.self, forKey: .truncated) ?? false
        openRequests = (try? container.decodeIfPresent([OpenRequestEntry].self, forKey: .openRequests)) ?? []
        rawEvents = (try? container.decodeIfPresent([JSONValue].self, forKey: .events)) ?? []
        events = rawEvents.compactMap { $0.decodingLenient(as: GatewayEventParams.self) }
    }

    /// The replayed entries as the event frames that would have carried them live.
    public var replayedEvents: [RpcEvent] { events.map(\.event) }
}

// MARK: Turns and prompts

public struct PromptSubmitParams: Sendable, Hashable, Codable {
    public var sessionId: String
    public var text: String
    public var queued: Bool?
    /// The message's own id (Hermes 1.0): sent again under it, a message the server has is not a second one.
    public var submissionId: String?

    public init(sessionId: String, text: String, queued: Bool? = nil, submissionId: String? = nil) {
        self.sessionId = sessionId
        self.text = text
        self.queued = queued
        self.submissionId = submissionId
    }

    private enum CodingKeys: String, CodingKey {
        case text, queued
        case sessionId = "session_id"
        case submissionId = "submission_id"
    }
}

/// `prompt.submit` has no idempotency key; the ack is `streaming` with the user's `row_id`, or `queued` /
/// `steered` when the chat is busy. A reply carrying none of the known fields is the client's own 4000.
public struct PromptSubmitResult: Sendable, Hashable, Codable {
    public var status: PromptSubmitStatus?
    public var userRowId: Int64?
    public var survivorRowIdMap: [String: Int64]?
    public var survivorUserRowIds: [Int64]?
    public var turnIsolation: Bool?
    public var voiceStopped: Bool?

    public init(status: PromptSubmitStatus? = nil, userRowId: Int64? = nil) {
        self.status = status
        self.userRowId = userRowId
    }

    private enum CodingKeys: String, CodingKey, CaseIterable {
        case status
        case userRowId = "user_row_id"
        case survivorRowIdMap = "survivor_row_id_map"
        case survivorUserRowIds = "survivor_user_row_ids"
        case turnIsolation = "turn_isolation"
        case voiceStopped = "voice_stopped"
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let known = Set(CodingKeys.allCases.map(\.stringValue))
        let present = Set(container.allKeys.map(\.stringValue)).intersection(known)
        if present.isEmpty {
            throw RpcError(code: RpcError.malformedResult, message: "prompt.submit ack carries no known field (keys=\(container.allKeys.map(\.stringValue).sorted()))")
        }
        status = try? container.decodeIfPresent(PromptSubmitStatus.self, forKey: .status)
        userRowId = try? container.decodeIfPresent(Int64.self, forKey: .userRowId)
        survivorRowIdMap = try? container.decodeIfPresent([String: Int64].self, forKey: .survivorRowIdMap)
        survivorUserRowIds = try? container.decodeIfPresent([Int64].self, forKey: .survivorUserRowIds)
        turnIsolation = try? container.decodeIfPresent(Bool.self, forKey: .turnIsolation)
        voiceStopped = try? container.decodeIfPresent(Bool.self, forKey: .voiceStopped)
    }
}

public struct SessionInterruptParams: Sendable, Hashable, Codable {
    public var sessionId: String

    public init(sessionId: String) {
        self.sessionId = sessionId
    }

    private enum CodingKeys: String, CodingKey { case sessionId = "session_id" }
}

public struct SessionInterruptResult: Sendable, Hashable, Codable {
    public var status: InterruptStatus?
    public var interrupted: Bool?
    public var turnIsolation: Bool?

    private enum CodingKeys: String, CodingKey {
        case status, interrupted
        case turnIsolation = "turn_isolation"
    }
}

public struct SessionTitleParams: Sendable, Hashable, Codable {
    public var sessionId: String
    public var title: String

    public init(sessionId: String, title: String) {
        self.sessionId = sessionId
        self.title = title
    }

    private enum CodingKeys: String, CodingKey {
        case sessionId = "session_id"
        case title
    }
}

public struct SessionTitleResult: Sendable, Hashable, Codable {
    public var pending: Bool?
    public var sessionKey: String?
    public var title: String?

    private enum CodingKeys: String, CodingKey {
        case pending, title
        case sessionKey = "session_key"
    }
}

public struct SessionCloseParams: Sendable, Hashable, Codable {
    public var sessionId: String

    public init(sessionId: String) {
        self.sessionId = sessionId
    }

    private enum CodingKeys: String, CodingKey { case sessionId = "session_id" }
}

public struct SessionDeleteParams: Sendable, Hashable, Codable {
    public var sessionId: String

    public init(sessionId: String) {
        self.sessionId = sessionId
    }

    private enum CodingKeys: String, CodingKey { case sessionId = "session_id" }
}

/// `approval.respond`: the RPC path every Karga client uses to answer an approval, so every attached device
/// hears `request.cancel {reason: "resolved"}`.
public struct ApprovalRespondParams: Sendable, Hashable, Codable {
    public var sessionId: String
    public var requestId: String
    public var choice: ApprovalChoice
    public var all: Bool?

    public init(sessionId: String, requestId: String, choice: ApprovalChoice, all: Bool? = nil) {
        self.sessionId = sessionId
        self.requestId = requestId
        self.choice = choice
        self.all = all
    }

    private enum CodingKeys: String, CodingKey {
        case choice, all
        case sessionId = "session_id"
        case requestId = "request_id"
    }
}

/// `resolved` is 1 when this answer settled the prompt and 0 when it had already been answered elsewhere.
public struct ApprovalRespondResult: Sendable, Hashable, Codable {
    public var resolved: Int64

    public var didResolve: Bool { resolved > 0 }

    public init(resolved: Int64) {
        self.resolved = resolved
    }

    private enum CodingKeys: String, CodingKey { case resolved }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        resolved = (try? container.decodeIfPresent(Int64.self, forKey: .resolved)) ?? 0
    }
}

/// `request.answer`: the RPC form of the response frame, for secrets, sudo and vault prompts. A late answer
/// answers `expired`.
public struct RequestAnswerParams: Sendable, Hashable, Codable {
    public var id: String
    public var result: JSONValue
    public var profile: String?

    public init(id: String, result: JSONValue, profile: String? = nil) {
        self.id = id
        self.result = result
        self.profile = profile
    }

    private enum CodingKeys: String, CodingKey { case id, result, profile }
}

public struct RequestAnswerResult: Sendable, Hashable, Codable {
    public var status: ClarifyLockStatus?
}

/// `clarify.lock`: answer one question of a batch; the last lock resolves the batch. A batch that already
/// ended answers `expired`.
public struct ClarifyLockParams: Sendable, Hashable, Codable {
    public var requestId: String
    public var questionId: String
    public var answer: String
    public var sessionId: String?

    public init(requestId: String, questionId: String, answer: String, sessionId: String? = nil) {
        self.requestId = requestId
        self.questionId = questionId
        self.answer = answer
        self.sessionId = sessionId
    }

    private enum CodingKeys: String, CodingKey {
        case answer
        case requestId = "request_id"
        case questionId = "question_id"
        case sessionId = "session_id"
    }
}

public struct ClarifyLockResult: Sendable, Hashable, Codable {
    public var status: ClarifyLockStatus?
    public var remaining: [String]?

    private enum CodingKeys: String, CodingKey { case status, remaining }
}

/// `config.set` of a session-scoped key (`reasoning`, `model.default`); with `sessionId` the write stays
/// scoped to the chat (DESIGN.md §6).
public struct ConfigSetParams: Sendable, Hashable, Codable {
    public var key: String
    public var value: String
    public var sessionId: String?

    public init(key: String, value: String, sessionId: String? = nil) {
        self.key = key
        self.value = value
        self.sessionId = sessionId
    }

    private enum CodingKeys: String, CodingKey {
        case key, value
        case sessionId = "session_id"
    }
}

public struct ConfigSetResult: Sendable, Hashable, Codable {
    public var key: String?
    public var value: String?
}
