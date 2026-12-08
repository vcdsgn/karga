import Foundation

@testable import KargaKit

/// Frames shaped like the M0 probe logs (`evidence/m0-probe/*-frames.jsonl`), with every identifier replaced by a
/// synthetic one and every string by fixture text: the logs themselves carry a real session, a real model name and
/// a real path, so they never enter the tree (K78). M1-start.md §4 asks for exactly these cases.
enum ProbeShapes {
    static let storedID = "20261209_101010_a1b2c3"
    static let runtimeID = "f1e2d3c4"
    static let otherRuntimeID = "0b1c2d3e"
    static let turnID = "0f1e2d3c4b5a69788796a5b4c3d2e1f0"
    static let toolID = "call_0a1b2c3d4e5f60718293a4b5"
    static let requestID = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
    static let srqID = "srq-0a1b2c3d4e5f"
    static let epoch = "0f1e2d3c4b5a69788796a5b4c3d2e1f0"
    static let newEpoch = "9e8d7c6b5a4938271605f4e3d2c1b0a9"
    static let model = "fixture-model"

    enum ShapeError: Error {
        case notAnEvent(String)
        case notAResponse(String)
        case noPayload(String)
    }

    // MARK: Building frames

    static func event(_ type: String, seq: Int64? = nil, session: String? = runtimeID, payload: JSONValue) -> String {
        var params: JSONValue = ["type": .string(type), "payload": payload]
        if let seq { params["seq"] = .int(seq) }
        if let session { params["session_id"] = .string(session) }
        return JSONValue.object(["jsonrpc": "2.0", "method": "event", "params": params]).text
    }

    static func response(id: Int64, result: JSONValue) -> String {
        JSONValue.object(["jsonrpc": "2.0", "id": .int(id), "result": result]).text
    }

    static func responseError(id: Int64, code: Int, message: String) -> String {
        JSONValue.object(["jsonrpc": "2.0", "id": .int(id), "error": ["code": .int(Int64(code)), "message": .string(message)]]).text
    }

    static func serverRequest(method: String, params: JSONValue) -> String {
        JSONValue.object(["jsonrpc": "2.0", "id": .string(srqID), "method": .string(method), "params": params]).text
    }

    // MARK: Reading frames back

    static func eventParams(_ frame: String) throws -> GatewayEventParams {
        guard let event = try GatewayWire.decode(frame).event else { throw ShapeError.notAnEvent(frame) }
        return event.params
    }

    static func eventPayload<T: Decodable>(_ frame: String, as type: T.Type) throws -> T {
        let params = try eventParams(frame)
        guard let payload = params.payload else { throw ShapeError.noPayload(frame) }
        return try payload.decoding(as: type)
    }

    static func result<T: Decodable>(_ frame: String, as type: T.Type) throws -> T {
        guard let response = try GatewayWire.decode(frame).response else { throw ShapeError.notAResponse(frame) }
        return try response.result(as: type)
    }

    static func serverRequestParams<T: Decodable>(_ frame: String, as type: T.Type) throws -> T {
        guard let request = try GatewayWire.decode(frame).serverRequest else { throw ShapeError.notAResponse(frame) }
        return try request.params.decoding(as: type)
    }

    // MARK: Shapes

    /// 130 characters of a reply streamed so far, so the splice offset is unambiguous.
    static let inflightAssistant = String(repeating: "0123456789", count: 13)

    /// `session.resume` while the other device's turn streams (M0 question 4): the user row is persisted, the
    /// assistant row is not, and `inflight.assistant` is the text so far.
    static let resumeMidTurn: JSONValue = [
        "session_id": .string(runtimeID),
        "resumed": .string(storedID),
        "running": true,
        "status": "working",
        "message_count": 1,
        "messages": [[
            "role": "user",
            "text": "Count from 1 to 60, one number per line.",
            "timestamp": 1_795_787_303.803362,
            "row_id": 39,
        ]],
        "messages_omitted": false,
        "inflight": [
            "user": "Count from 1 to 60, one number per line.",
            "assistant": .string(inflightAssistant),
            "streaming": true,
        ],
        "open_requests": .array([]),
        "queued": .null,
        "info": [
            "model": .string(model),
            "provider": "custom:fixture",
            "reasoning_effort": "high",
            "reasoning_effort_wire": "high",
            "approval_mode": "smart",
            "cwd": "/home/user/fixture",
            "branch": "main",
            "running": true,
            "profile_name": "karga-test",
        ],
        "started_at": 1_795_787_303.7953522,
        "turn_started_at": 1_795_787_303.9,
        "session_key": .null,
    ]

    /// `session.resume` of a chat at rest: every row in the server's own order, and a tool row without `row_id`.
    static let resumeAtRest: JSONValue = [
        "session_id": .string(runtimeID),
        "resumed": .string(storedID),
        "running": false,
        "status": "idle",
        "message_count": 5,
        "messages": [
            ["role": "user", "text": "List the files in this folder.", "timestamp": 1_795_787_303.8, "row_id": 33],
            [
                "role": "assistant",
                "text": "There are two files.",
                "timestamp": 1_795_787_304.5,
                "row_id": 34,
                "reasoning": "Run ls first.",
                "display_metadata": ["reasoning_tokens": 12],
            ],
            [
                "role": "tool",
                "name": "terminal",
                "tool_call_id": .string(toolID),
                "args": ["command": "ls"],
                "timestamp": 1_795_787_304.2,
                "row_id": .null,
            ],
            ["role": "user", "text": "Thanks.", "timestamp": 1_795_787_310.0, "row_id": 35],
            ["role": "assistant", "text": "You are welcome.", "timestamp": 1_795_787_310.5, "row_id": 36],
        ],
        "open_requests": .array([]),
        "info": ["model": .string(model), "running": false],
    ]

    /// `session.events.since` right after a gateway restart: an empty ring, a reset seq and a new epoch, and no
    /// error (M0 gap G4).
    static let sinceAfterRestart: JSONValue = [
        "events": .array([]),
        "latest_seq": 0,
        "truncated": false,
        "count": 0,
        "epoch": .string(newEpoch),
        "open_requests": .array([]),
    ]

    /// `session.events.since` of a dropped socket: sixteen contiguous deltas, seq 172 to 187 (M0 trace: 55 ms live).
    static let sinceReplay: JSONValue = [
        "events": .array((172...187).map { seq in
            [
                "type": "message.delta",
                "session_id": .string(runtimeID),
                "seq": .int(Int64(seq)),
                "payload": [
                    "text": .string(seq == 172 ? "5" : "\n5"),
                    "turn_id": .string(turnID),
                    "segment": 0,
                    "offset": .int(Int64(seq - 18)),
                ],
            ]
        }),
        "latest_seq": 187,
        "truncated": false,
        "count": 16,
        "epoch": .string(epoch),
        "open_requests": .array([]),
    ]

    static let sinceTruncated: JSONValue = [
        "events": .array([]),
        "latest_seq": 9_000,
        "truncated": true,
        "count": 0,
        "epoch": .string(epoch),
        "open_requests": [["id": .string(srqID), "method": "approval", "params": ["request_id": .string(requestID), "session_id": .string(runtimeID)]]],
    ]

    /// The approval exactly as the gateway wrote it during the probes: a pattern key, a 300 s timeout and the
    /// four choices.
    static let approvalParams: JSONValue = [
        "session_id": .string(runtimeID),
        "command": "rm -rf /tmp/fixture-dir",
        "pattern_key": "delete in root path",
        "pattern_keys": ["delete in root path"],
        "description": "delete in root path",
        "allow_permanent": true,
        "allow_session": true,
        "request_id": .string(requestID),
        "timeout_s": 300,
        "choices": ["once", "session", "always", "deny"],
    ]

    static let approvalRequest = serverRequest(method: ServerRequestMethods.approval, params: approvalParams)

    static let requestCancelResolved = event("request.cancel", seq: 73, payload: ["id": .string(srqID), "method": "approval", "reason": "resolved"])
    static let requestCancelInterrupted = event("request.cancel", seq: 74, payload: ["id": .string(srqID), "method": "approval", "reason": "interrupted"])

    static let sessionsChanged = event("sessions.changed", seq: nil, session: "", payload: [:])

    static let sessionInfo = event("session.info", payload: [
        "model": .string(model),
        "provider": "custom:fixture",
        "reasoning_effort": "low",
        "reasoning_effort_wire": "low",
        "service_tier": "",
        "fast": false,
        "yolo": false,
        "approval_mode": "smart",
        "tools": ["terminal": ["terminal"], "file": ["read_file"]],
        "skills": [:],
        "cwd": "/home/user/fixture",
        "branch": "main",
        "project": .null,
        "running": true,
    ])

    static let usage: JSONValue = [
        "model": .string(model),
        "input": 13_210, "output": 244, "reasoning": 70, "prompt": 13_210, "completion": 244, "total": 13_454,
        "calls": 1, "context_used": 13_210, "context_max": 262_144, "context_percent": 5,
        "context_source": "provider_usage", "context_estimated": false, "compressions": 0,
        "avg_latency_s": 11.0, "avg_tps": 22.2, "active_subagents": 0,
    ]

    /// `message.complete` with `persisted_turn: null`, as one probe turn ended.
    static let completeWithoutRows = event("message.complete", seq: 185, payload: [
        "text": "1\n2\n3\nDONE",
        "usage": usage,
        "status": "complete",
        "persisted_turn": .null,
    ])

    /// `message.complete` with the rows, including a `user_row_ids` list the Android cut does not name.
    static let completeWithRows = event("message.complete", seq: 29, payload: [
        "text": "pong",
        "usage": usage,
        "status": "complete",
        "persisted_turn": [
            "row_ids": [7, 8],
            "complete": true,
            "user_row_id": 7,
            "user_row_ids": [7],
            "final_assistant_row_id": 8,
        ],
    ])

    /// `message.complete` whose text is an array of parts (Android `MessageCompleteText.kt`).
    static let completeWithParts = event("message.complete", seq: 30, payload: [
        "text": [["type": "text", "text": "part one"], "x", ["type": "text", "text": "y"]],
        "status": "complete",
    ])

    static let completeInterrupted = event("message.complete", seq: 31, payload: ["text": "half a", "status": "interrupted", "persisted_turn": .null])

    static let messageStart = event("message.start", seq: 2, payload: ["turn_id": .string(turnID)])
    static let firstDelta = event("message.delta", seq: 72, payload: ["text": "1", "turn_id": .string(turnID), "segment": 0, "offset": 0])
    /// The first live delta after a mid-turn resume: `offset == len(inflight.assistant)` (M0 question 4).
    static let spliceDelta = event("message.delta", seq: 156, payload: ["text": "1", "turn_id": .string(turnID), "segment": 0, "offset": .int(Int64(inflightAssistant.count))])

    static let toolStart = event("tool.start", seq: 26, payload: ["tool_id": .string(toolID), "name": "terminal", "context": "ls", "args": ["command": "ls"]])
    static let toolGenerating = event("tool.generating", seq: 24, payload: ["name": "terminal"])
    static let toolComplete = event("tool.complete", seq: 27, payload: [
        "tool_id": .string(toolID),
        "name": "terminal",
        "args": ["command": "echo fixture"],
        "duration_s": 0.12778806686401367,
        "result": ["output": "fixture", "exit_code": 0, "error": .null],
    ])
    static let errorEvent = event("error", payload: ["message": "boom"])
    static let noticeEvent = event("notice", payload: ["message": "note"])
    static let titleEvent = event("session.title", seq: 3, payload: ["session_id": .string(storedID), "title": "A title"])
    static let usageEvent = event("session.usage", seq: 29, payload: ["usage": usage])

    /// An event type this build does not know, with a payload it cannot read: the frame must still decode.
    static let unknownEvent = event("something.new", seq: 9, payload: ["foo": 1, "bar": ["baz": false]])

    static let listResult: JSONValue = ["sessions": [
        [
            "id": .string(storedID),
            "title": "Reply with one word",
            "preview": "Reply with exactly one word: pong",
            "started_at": 1_795_787_303.7953522,
            "message_count": 2,
            "source": "karga",
            "_lineage_root_id": .null,
        ],
        [
            "id": "20261127_165720_9a1ee5",
            "title": "A chat from elsewhere",
            "preview": "Not Karga's",
            "started_at": 1_795_784_241.059518,
            "message_count": 2,
            "source": "telegram",
            "_lineage_root_id": .null,
        ],
    ]]

    static let mostRecentKarga: JSONValue = [
        "session_id": .string(storedID), "title": "Reply with one word",
        "started_at": 1_795_787_303.7953522, "source": "karga",
    ]
    static let mostRecentOther: JSONValue = ["session_id": "20261127_165720_9a1ee5", "title": "A chat from elsewhere", "started_at": 1.5, "source": "telegram"]
    static let mostRecentNone: JSONValue = ["session_id": .null]

    static let createResult: JSONValue = [
        "session_id": .string(runtimeID),
        "stored_session_id": .string(storedID),
        "message_count": 0,
        "messages": .array([]),
        "info": ["model": .string(model), "cwd": "/home/user/fixture", "lazy": true, "desktop_contract": 8],
    ]

    static let capabilitiesResult: JSONValue = [
        "server_requests": [
            "approval", "clarify", "display.install.sudo", "preview.act", "preview.read", "secret", "setup_beat",
            "sudo", "terminal.read", "theme.apply", "theme.pick", "tour", "vault.code", "vault.save_login",
            "vault.unlock_prompt", "window.read",
        ],
        "declines_not_shown": true,
        "canonical_clarify_batch": true,
        "client_activity": true,
    ]

    /// `gateway.ready` as the probe saw it (the default skin): only the epoch matters to the client.
    static let readyPayload: JSONValue = [
        "skin": ["name": "default", "colors": ["ui_accent": "#FFBF00"], "light_colors": [:], "dark_colors": [:], "branding": ["agent_name": "Fixture Agent"]],
        "change_events": true,
        "heartbeat": true,
        "replay_epoch": .string(epoch),
    ]
    static let gatewayReady = event("gateway.ready", seq: nil, session: nil, payload: readyPayload)

    static let clarifyBatch = serverRequest(method: ServerRequestMethods.clarify, params: [
        "session_id": .string(runtimeID),
        "questions": [["qid": "q1", "question": "Which?", "choices": ["a", "b"], "multi_select": false]],
    ])
    static let secretRequest = serverRequest(method: ServerRequestMethods.secret, params: ["session_id": .string(runtimeID), "env_var": "FIXTURE_TOKEN", "prompt": "Token?"])
    static let sudoRequest = serverRequest(method: ServerRequestMethods.sudo, params: ["session_id": .string(runtimeID), "command": "apt install fixture"])
    static let vaultCodeRequest = serverRequest(method: ServerRequestMethods.vaultCode, params: ["session_id": .string(runtimeID), "site": "example.ts.net", "hint": "email"])

    static let submitAck = response(id: 2, result: ["status": "streaming", "user_row_id": 7])
    static let queuedAck = response(id: 2, result: ["status": "queued"])
    static let steeredAck = response(id: 2, result: ["status": "steered"])
    static let submitRefused = responseError(id: 2, code: 4009, message: "Hermes refused the prompt")
    static let interruptResult = response(id: 8, result: ["status": "interrupted"])
    static let titleResult = response(id: 4, result: ["pending": false, "title": "fixture"])
    static let respondResolved = response(id: 6, result: ["resolved": 1])
    static let respondTooLate = response(id: 6, result: ["resolved": 0])
    static let answerExpired = response(id: 7, result: ["status": "expired"])
    static let lockOK = response(id: 9, result: ["status": "ok", "remaining": ["q2"]])
    static let configSetResult = response(id: 3, result: ["key": "approvals.mode", "value": "smart"])
    static let pingResult = response(id: 1, result: ["pong": true])

    // MARK: Encoded samples for the snake-case audit

    /// Every payload, result and envelope type's encoded form: decoded from the shapes above and re-encoded, so a
    /// `CodingKey` spelled in camel case would appear in the output.
    static func encodedSamples() throws -> [(type: String, json: JSONValue)] {
        let encode: (any Encodable) throws -> JSONValue = { try JSONValue.encoding($0) }
        return try [
            ("GatewayReadyPayload", encode(eventPayload(gatewayReady, as: GatewayReadyPayload.self))),
            ("MessageStartPayload", encode(eventPayload(messageStart, as: MessageStartPayload.self))),
            ("StreamDeltaPayload", encode(eventPayload(firstDelta, as: StreamDeltaPayload.self))),
            ("MessageCompletePayload", encode(eventPayload(completeWithRows, as: MessageCompletePayload.self))),
            ("RequestCancelPayload", encode(eventPayload(requestCancelResolved, as: RequestCancelPayload.self))),
            ("SessionTitlePayload", encode(eventPayload(titleEvent, as: SessionTitlePayload.self))),
            ("SessionInfoPayload", encode(eventPayload(sessionInfo, as: SessionInfoPayload.self))),
            ("SessionUsagePayload", encode(eventPayload(usageEvent, as: SessionUsagePayload.self))),
            ("ToolStartPayload", encode(eventPayload(toolStart, as: ToolStartPayload.self))),
            ("ToolGeneratingPayload", encode(eventPayload(toolGenerating, as: ToolGeneratingPayload.self))),
            ("ToolCompletePayload", encode(eventPayload(toolComplete, as: ToolCompletePayload.self))),
            ("ErrorPayload", encode(eventPayload(errorEvent, as: ErrorPayload.self))),
            ("NoticePayload", encode(eventPayload(noticeEvent, as: NoticePayload.self))),
            ("SessionResumeResult", encode(resumeMidTurn.decoding(as: SessionResumeResult.self))),
            ("SessionCreateResult", encode(createResult.decoding(as: SessionCreateResult.self))),
            ("SessionListResult", encode(listResult.decoding(as: SessionListResult.self))),
            ("SessionMostRecentResult", encode(mostRecentKarga.decoding(as: SessionMostRecentResult.self))),
            ("SessionEventsSinceResult", encode(sinceReplay.decoding(as: SessionEventsSinceResult.self))),
            ("PromptSubmitResult", encode(result(submitAck, as: PromptSubmitResult.self))),
            ("SessionInterruptResult", encode(result(interruptResult, as: SessionInterruptResult.self))),
            ("SessionTitleResult", encode(result(titleResult, as: SessionTitleResult.self))),
            ("ApprovalRespondResult", encode(result(respondResolved, as: ApprovalRespondResult.self))),
            ("RequestAnswerResult", encode(result(answerExpired, as: RequestAnswerResult.self))),
            ("ClarifyLockResult", encode(result(lockOK, as: ClarifyLockResult.self))),
            ("ConfigSetResult", encode(result(configSetResult, as: ConfigSetResult.self))),
            ("ClientCapabilitiesResult", encode(capabilitiesResult.decoding(as: ClientCapabilitiesResult.self))),
            ("PingResult", encode(result(pingResult, as: PingResult.self))),
            ("ApprovalRequestParams", encode(approvalParams.decoding(as: ApprovalRequestParams.self))),
            ("ClarifyRequestParams", encode(serverRequestParams(clarifyBatch, as: ClarifyRequestParams.self))),
            ("SecretRequestParams", encode(serverRequestParams(secretRequest, as: SecretRequestParams.self))),
            ("SudoRequestParams", encode(serverRequestParams(sudoRequest, as: SudoRequestParams.self))),
            ("VaultCodeRequestParams", encode(serverRequestParams(vaultCodeRequest, as: VaultCodeRequestParams.self))),
            ("ApprovalResult", encode(ApprovalResult(choice: .once, all: false))),
            ("OpenRequestEntry", encode(OpenRequestEntry(id: srqID, method: "approval", params: approvalParams))),
            ("RpcRequest", encode(RpcRequest(id: 7, method: "ping", params: nil))),
            ("RpcResponse", encode(RpcResponse(id: .int(7), result: ["pong": true]))),
            ("GatewayEventParams", encode(GatewayEventParams(type: "notice", sessionId: "s", seq: 1, payload: ["message": "x"]))),
            ("ClarifyQuestion", encode(ClarifyQuestion(qid: "q", question: "Which?", choices: ["a"], multiSelect: false))),
            ("RpcEvent", encode(RpcEvent(params: GatewayEventParams(type: "notice", sessionId: "s", seq: 1, payload: ["message": "x"])))),
            ("SrqRequest", encode(SrqRequest(id: srqID, method: "approval", params: approvalParams))),
            ("RpcError", encode(RpcError(code: 4009, message: "refused", data: ["a": 1]))),
        ]
    }
}
