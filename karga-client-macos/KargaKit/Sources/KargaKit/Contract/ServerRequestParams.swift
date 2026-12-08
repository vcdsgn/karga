import Foundation

// Params of the server-to-client requests the Mac can answer (Android `AgentPrompt.kt` and the generated
// `*RequestParams.kt`). Every field is optional: the card decides what to show from what is present, and a
// request of a kind or shape this build does not know still reaches the app as a generic prompt.

/// `approval`: a dangerous command. Params are redacted server-side; render what is sent, never more.
public struct ApprovalRequestParams: Sendable, Hashable, Codable {
    public var sessionId: String?
    /// The prompt's identity: what `approval.respond` takes.
    public var requestId: String?
    public var command: String?
    public var description: String?
    public var choices: [ApprovalChoice]?
    public var toolName: String?
    public var allowSession: Bool?
    public var allowPermanent: Bool?
    public var smartDenied: Bool?
    public var patternKey: String?
    public var patternKeys: [String]?
    public var gatewaySessionId: String?
    public var timeoutS: Double?

    /// The choices the card may offer; a request without the list still has `once` and `deny` to answer with.
    public var offeredChoices: [ApprovalChoice] { choices ?? [.once, .deny] }

    private enum CodingKeys: String, CodingKey {
        case command, description, choices
        case sessionId = "session_id"
        case requestId = "request_id"
        case toolName = "tool_name"
        case allowSession = "allow_session"
        case allowPermanent = "allow_permanent"
        case smartDenied = "smart_denied"
        case patternKey = "pattern_key"
        case patternKeys = "pattern_keys"
        case gatewaySessionId = "gateway_session_id"
        case timeoutS = "timeout_s"
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        sessionId = try? container.decodeIfPresent(String.self, forKey: .sessionId)
        requestId = try? container.decodeIfPresent(String.self, forKey: .requestId)
        command = try? container.decodeIfPresent(String.self, forKey: .command)
        description = try? container.decodeIfPresent(String.self, forKey: .description)
        choices = try? container.decodeIfPresent([ApprovalChoice].self, forKey: .choices)
        toolName = try? container.decodeIfPresent(String.self, forKey: .toolName)
        allowSession = try? container.decodeIfPresent(Bool.self, forKey: .allowSession)
        allowPermanent = try? container.decodeIfPresent(Bool.self, forKey: .allowPermanent)
        smartDenied = try? container.decodeIfPresent(Bool.self, forKey: .smartDenied)
        patternKey = try? container.decodeIfPresent(String.self, forKey: .patternKey)
        patternKeys = try? container.decodeIfPresent([String].self, forKey: .patternKeys)
        gatewaySessionId = try? container.decodeIfPresent(String.self, forKey: .gatewaySessionId)
        timeoutS = try? container.decodeIfPresent(Double.self, forKey: .timeoutS)
    }
}

public struct ClarifyQuestion: Sendable, Hashable, Codable {
    public var qid: String?
    public var question: String?
    public var choices: [String]?
    public var multiSelect: Bool?

    private enum CodingKeys: String, CodingKey {
        case qid, question, choices
        case multiSelect = "multi_select"
    }
}

/**
 * The response-frame answer to an approval (`{choice, all}`), the shape Android sends and the one Hermes'
 * desktop bridge expects. The Mac answers approvals through `approval.respond` instead, so every attached device
 * hears `request.cancel` (K81); this type stays for the response-frame path and for the contract tests.
 */
public struct ApprovalResult: Sendable, Hashable, Codable {
    public var choice: ApprovalChoice
    public var all: Bool?

    public init(choice: ApprovalChoice, all: Bool? = nil) {
        self.choice = choice
        self.all = all
    }
}

/// `clarify`: one question or a batch (`questions`). Batch answers are locked one at a time with `clarify.lock`.
public struct ClarifyRequestParams: Sendable, Hashable, Codable {
    public var sessionId: String?
    public var questions: [ClarifyQuestion]
    public var answers: [String: String]?
    /// The prompt's identity, when the batch carries it (it is what `clarify.lock` takes).
    public var requestID: String?

    public var isBatch: Bool { questions.count > 1 }

    private enum CodingKeys: String, CodingKey {
        case questions, answers
        case sessionId = "session_id"
        case requestID = "request_id"
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        sessionId = try? container.decodeIfPresent(String.self, forKey: .sessionId)
        questions = (try? container.decodeIfPresent([ClarifyQuestion].self, forKey: .questions)) ?? []
        answers = try? container.decodeIfPresent([String: String].self, forKey: .answers)
        requestID = try? container.decodeIfPresent(String.self, forKey: .requestID)
    }
}

/// `secret`: a masked value the agent needs. The answer is never displayed again, on any device (spec R7).
public struct SecretRequestParams: Sendable, Hashable, Codable {
    public var sessionId: String?
    public var envVar: String?
    public var prompt: String?
    public var metadata: JSONValue?

    private enum CodingKeys: String, CodingKey {
        case prompt, metadata
        case sessionId = "session_id"
        case envVar = "env_var"
    }
}

/// `sudo`: the password for a command; the original command is included, redacted.
public struct SudoRequestParams: Sendable, Hashable, Codable {
    public var sessionId: String?
    public var command: String?

    private enum CodingKeys: String, CodingKey {
        case command
        case sessionId = "session_id"
    }
}

/// `vault.code`: a one-time code for a site.
public struct VaultCodeRequestParams: Sendable, Hashable, Codable {
    public var sessionId: String?
    public var site: String?
    public var hint: String?

    private enum CodingKeys: String, CodingKey {
        case site, hint
        case sessionId = "session_id"
    }
}
