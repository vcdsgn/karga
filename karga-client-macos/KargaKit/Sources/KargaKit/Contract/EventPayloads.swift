import Foundation

// Event payloads (Android `contract/generated/*Payload.kt`), the subset a bare chat needs. Every field is
// optional unless noted: a payload with a field missing or `null` still decodes, and the session layer decides
// what a missing value means. Unknown fields are ignored.

/// `gateway.ready`, the first frame on every connection. `replayEpoch` is the per-process epoch every replay
/// decision compares against (DESIGN.md §6), so it is the one field a ready frame must carry.
public struct GatewayReadyPayload: Sendable, Hashable, Codable {
    public var changeEvents: Bool?
    public var heartbeat: Bool?
    public var replayEpoch: String
    /// Hermes 1.0's wire: the chats are its store's, asked for by scope.
    public var sessionAuthority: Bool?
    /// The gateway's colours and branding; raw until a milestone draws them.
    public var skin: JSONValue?

    private enum CodingKeys: String, CodingKey {
        case changeEvents = "change_events"
        case heartbeat
        case replayEpoch = "replay_epoch"
        case sessionAuthority = "session_authority"
        case skin
    }
}

/// `message.start`: a turn began; `turn_id` names it on every delta that follows.
public struct MessageStartPayload: Sendable, Hashable, Codable {
    public var turnId: String?

    private enum CodingKeys: String, CodingKey { case turnId = "turn_id" }
}

/// `message.delta`: `text` continues the reply at `offset` of the `segment` of `turn_id`. `offset` counts UTF-16 units
/// and starts again at each `message.interim`; a device that joined mid-turn continues where the rows end, a piece
/// the screen holds is nothing, and one that leaves a hole waits for the rows (M2.0, `StreamPlacer`; M0 trace §4).
public struct StreamDeltaPayload: Sendable, Hashable, Codable {
    public var text: String
    public var turnId: String?
    public var segment: Int64?
    public var offset: Int64?
    public var rendered: String?
    public var verbose: Bool?

    private enum CodingKeys: String, CodingKey {
        case text
        case turnId = "turn_id"
        case segment
        case offset
        case rendered
        case verbose
    }
}

/// `message.complete.persisted_turn`: which rows the turn was written to. It may be `null` (M0 saw both); then
/// `message.complete.text` and a history refetch are the truth.
public struct PersistedTurn: Sendable, Hashable, Codable {
    public var complete: Bool?
    public var rowIds: [Int64]
    public var userRowId: Int64?
    public var finalAssistantRowId: Int64?

    public init(complete: Bool? = nil, rowIds: [Int64] = [], userRowId: Int64? = nil, finalAssistantRowId: Int64? = nil) {
        self.complete = complete
        self.rowIds = rowIds
        self.userRowId = userRowId
        self.finalAssistantRowId = finalAssistantRowId
    }

    private enum CodingKeys: String, CodingKey {
        case complete
        case rowIds = "row_ids"
        case userRowId = "user_row_id"
        case finalAssistantRowId = "final_assistant_row_id"
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        complete = try container.decodeIfPresent(Bool.self, forKey: .complete)
        rowIds = try container.decodeIfPresent([Int64].self, forKey: .rowIds) ?? []
        userRowId = try container.decodeIfPresent(Int64.self, forKey: .userRowId)
        finalAssistantRowId = try container.decodeIfPresent(Int64.self, forKey: .finalAssistantRowId)
    }
}

/// Token usage as the gateway reports it (`session.usage`, `message.complete`).
public struct Usage: Sendable, Hashable, Codable {
    public var model: String?
    public var input: Int64?
    public var output: Int64?
    public var reasoning: Int64?
    public var prompt: Int64?
    public var completion: Int64?
    public var total: Int64?
    public var calls: Int64?
    public var contextUsed: Int64?
    public var contextMax: Int64?
    public var contextPercent: Int64?
    public var contextSource: String?
    public var contextEstimated: Bool?
    public var compressions: Int64?
    public var avgLatencyS: Double?
    public var avgTps: Double?
    public var activeSubagents: Int64?

    private enum CodingKeys: String, CodingKey {
        case model, input, output, reasoning, prompt, completion, total, calls
        case contextUsed = "context_used"
        case contextMax = "context_max"
        case contextPercent = "context_percent"
        case contextSource = "context_source"
        case contextEstimated = "context_estimated"
        case compressions
        case avgLatencyS = "avg_latency_s"
        case avgTps = "avg_tps"
        case activeSubagents = "active_subagents"
    }
}

/// `message.complete`: the turn's final text (a string or an array of parts, see `JSONValue.flattenedText`),
/// its usage, the rows it was persisted to, and how it ended.
public struct MessageCompletePayload: Sendable, Hashable, Codable {
    public var text: JSONValue?
    public var usage: Usage?
    public var persistedTurn: PersistedTurn?
    public var status: TurnStatus?
    public var reasoning: String?
    public var error: String?
    public var failureReason: String?
    public var partial: Bool?
    public var recoverable: Bool?
    public var rendered: String?
    public var warning: String?
    public var errorSurface: JSONValue?
    public var billing: JSONValue?

    /// The reply as plain text whatever shape `text` took (Android `MessageCompleteText.kt`).
    public var flattenedText: String { text?.flattenedText ?? "" }

    private enum CodingKeys: String, CodingKey {
        case text, usage, status, reasoning, error, partial, recoverable, rendered, warning, billing
        case persistedTurn = "persisted_turn"
        case failureReason = "failure_reason"
        case errorSurface = "error_surface"
    }
}

/// `request.cancel`: a prompt was withdrawn (`interrupted`, `timeout`) or settled, by this device or another
/// (`resolved`). Either way the card becomes read-only (spec §4.5).
public struct RequestCancelPayload: Sendable, Hashable, Codable {
    public var id: String
    public var method: String?
    public var reason: String?

    public static let reasonResolved = "resolved"
    public static let reasonInterrupted = "interrupted"
    public static let reasonTimeout = "timeout"

    private enum CodingKeys: String, CodingKey { case id, method, reason }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        id = try container.decode(String.self, forKey: .id)
        method = try container.decodeIfPresent(String.self, forKey: .method)
        reason = try container.decodeIfPresent(String.self, forKey: .reason)
    }
}

/// `session.title`: the chat's title changed (the same event reaches every attached device).
public struct SessionTitlePayload: Sendable, Hashable, Codable {
    public var sessionId: String?
    public var title: String?

    private enum CodingKeys: String, CodingKey {
        case sessionId = "session_id"
        case title
    }
}

/// `session.info`: the chat's live settings. M0 proved model, reasoning and approval mode reach every attached
/// device through this event (gap G6 closed).
public struct SessionInfoPayload: Sendable, Hashable, Codable {
    public var model: String?
    public var provider: String?
    public var reasoningEffort: String?
    public var reasoningEffortWire: String?
    public var approvalMode: String?
    public var serviceTier: String?
    public var fast: Bool?
    public var yolo: Bool?
    public var running: Bool?
    public var title: String?

    private enum CodingKeys: String, CodingKey {
        case model, provider, running, title, fast, yolo
        case reasoningEffort = "reasoning_effort"
        case reasoningEffortWire = "reasoning_effort_wire"
        case approvalMode = "approval_mode"
        case serviceTier = "service_tier"
    }
}

public struct SessionUsagePayload: Sendable, Hashable, Codable {
    public var usage: Usage
}

public struct ToolStartPayload: Sendable, Hashable, Codable {
    public var toolId: String?
    public var name: String?
    public var args: JSONValue?
    public var argsText: String?
    public var context: String?
    public var preview: String?
    public var labels: [JSONValue]?

    private enum CodingKeys: String, CodingKey {
        case name, args, context, preview, labels
        case toolId = "tool_id"
        case argsText = "args_text"
    }
}

public struct ToolGeneratingPayload: Sendable, Hashable, Codable {
    public var name: String?
}

public struct ToolCompletePayload: Sendable, Hashable, Codable {
    public var toolId: String?
    public var name: String?
    public var args: JSONValue?
    public var result: JSONValue?
    public var resultText: String?
    public var summary: String?
    public var durationS: Double?
    public var revision: Int64?
    public var inlineDiff: String?
    public var todos: [JSONValue]?
    public var labels: [JSONValue]?

    private enum CodingKeys: String, CodingKey {
        case name, args, result, summary, revision, todos, labels
        case toolId = "tool_id"
        case resultText = "result_text"
        case durationS = "duration_s"
        case inlineDiff = "inline_diff"
    }
}

public struct ErrorPayload: Sendable, Hashable, Codable {
    public var message: String?
}

public struct NoticePayload: Sendable, Hashable, Codable {
    public var message: String?
}
