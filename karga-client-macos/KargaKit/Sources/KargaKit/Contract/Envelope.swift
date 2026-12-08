import Foundation

/// The `id` of a frame: a number the client gave its call, or the `srq-…` string of a server request.
public enum RPCID: Sendable, Hashable, Codable {
    case int(Int64)
    case string(String)

    public init(from decoder: Decoder) throws {
        let container = try decoder.singleValueContainer()
        if let value = try? container.decode(Int64.self) { self = .int(value); return }
        self = .string(try container.decode(String.self))
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        switch self {
        case .int(let value): try container.encode(value)
        case .string(let value): try container.encode(value)
        }
    }

    public var intValue: Int64? { if case .int(let value) = self { return value }; return nil }
    public var stringValue: String? { if case .string(let value) = self { return value }; return nil }
}

/// A call the client makes (framing kind 1).
public struct RpcRequest: Sendable, Hashable, Codable {
    public var jsonrpc: String
    public var id: Int64
    public var method: String
    public var params: JSONValue?

    public init(id: Int64, method: String, params: JSONValue? = nil, jsonrpc: String = GatewayWire.jsonrpc) {
        self.jsonrpc = jsonrpc
        self.id = id
        self.method = method
        self.params = params
    }

    private enum CodingKeys: String, CodingKey { case jsonrpc, id, method, params }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        jsonrpc = try container.decodeIfPresent(String.self, forKey: .jsonrpc) ?? GatewayWire.jsonrpc
        id = try container.decode(Int64.self, forKey: .id)
        method = try container.decode(String.self, forKey: .method)
        params = try container.decodeIfPresent(JSONValue.self, forKey: .params)
    }
}

/// A reply to a call (framing kind 2): `result` or `error`; the `id` is the call's.
public struct RpcResponse: Sendable, Hashable, Codable {
    public var jsonrpc: String
    public var id: RPCID
    public var result: JSONValue?
    public var error: RpcError?

    public init(id: RPCID, result: JSONValue? = nil, error: RpcError? = nil, jsonrpc: String = GatewayWire.jsonrpc) {
        self.jsonrpc = jsonrpc
        self.id = id
        self.result = result
        self.error = error
    }

    private enum CodingKeys: String, CodingKey { case jsonrpc, id, result, error }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        jsonrpc = try container.decodeIfPresent(String.self, forKey: .jsonrpc) ?? GatewayWire.jsonrpc
        id = try container.decode(RPCID.self, forKey: .id)
        result = try container.decodeIfPresent(JSONValue.self, forKey: .result)
        error = try container.decodeIfPresent(RpcError.self, forKey: .error)
    }
}

/// A JSON-RPC error frame answering one of the client's calls (`GatewayWire.kt`'s `RpcException`).
public struct RpcError: Sendable, Hashable, Codable, Error {
    public var code: Int
    public var message: String
    public var data: JSONValue?

    public init(code: Int, message: String, data: JSONValue? = nil) {
        self.code = code
        self.message = message
        self.data = data
    }

    /// The client's own code for a reply that is neither a known result nor an error (Android `decodePromptSubmit`).
    public static let malformedResult = 4000
}

/// `params` of an `event` frame, and of each entry `session.events.since` replays.
public struct GatewayEventParams: Sendable, Hashable, Codable {
    public var type: String
    public var sessionId: String?
    /// Per-chat sequence number; absent on global events such as `sessions.changed`.
    public var seq: Int64?
    public var payload: JSONValue?

    public init(type: String, sessionId: String? = nil, seq: Int64? = nil, payload: JSONValue? = nil) {
        self.type = type
        self.sessionId = sessionId
        self.seq = seq
        self.payload = payload
    }

    private enum CodingKeys: String, CodingKey {
        case type
        case sessionId = "session_id"
        case seq
        case payload
    }

    public func payload<T: Decodable>(as type: T.Type) throws -> T {
        try (payload ?? [:]).decoding(as: type)
    }

    /// This entry as the event frame that would have carried it live, so replayed and live events take one path.
    public var event: RpcEvent { RpcEvent(params: self) }
}

/// An `event` notification from the gateway.
public struct RpcEvent: Sendable, Hashable, Codable {
    public static let method = "event"
    public var jsonrpc: String
    public var method: String
    public var params: GatewayEventParams

    public init(jsonrpc: String = GatewayWire.jsonrpc, method: String = RpcEvent.method, params: GatewayEventParams) {
        self.jsonrpc = jsonrpc
        self.method = method
        self.params = params
    }

    private enum CodingKeys: String, CodingKey { case jsonrpc, method, params }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        jsonrpc = try container.decodeIfPresent(String.self, forKey: .jsonrpc) ?? GatewayWire.jsonrpc
        method = try container.decode(String.self, forKey: .method)
        params = try container.decode(GatewayEventParams.self, forKey: .params)
    }
}

/// A server-to-client request (framing kind 3): the agent asking a person something; `id` is `srq-…`.
public struct SrqRequest: Sendable, Hashable, Codable {
    public var jsonrpc: String
    public var id: String
    public var method: String
    public var params: JSONValue

    public init(id: String, method: String, params: JSONValue, jsonrpc: String = GatewayWire.jsonrpc) {
        self.jsonrpc = jsonrpc
        self.id = id
        self.method = method
        self.params = params
    }

    private enum CodingKeys: String, CodingKey { case jsonrpc, id, method, params }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        jsonrpc = try container.decodeIfPresent(String.self, forKey: .jsonrpc) ?? GatewayWire.jsonrpc
        id = try container.decode(String.self, forKey: .id)
        method = try container.decode(String.self, forKey: .method)
        params = try container.decode(JSONValue.self, forKey: .params)
    }
}

/// Everything the socket hands us: the three frame kinds of the gateway's framing (Android `GatewayWire.kt`).
public enum GatewayFrame: Sendable, Hashable {
    case response(RpcResponse)
    case event(RpcEvent)
    case serverRequest(SrqRequest)

    public var response: RpcResponse? { if case .response(let value) = self { return value }; return nil }
    public var event: RpcEvent? { if case .event(let value) = self { return value }; return nil }
    public var serverRequest: SrqRequest? { if case .serverRequest(let value) = self { return value }; return nil }
}

public enum GatewayWireError: Error, Equatable {
    case notJSON
    case notAnObject
    /// A frame with neither `method` nor `id`: nothing the contract describes.
    case unrecognizedShape(keys: [String])
    case serverRequestWithoutStringID
    case eventWithoutType
}

/// Frame-level codec: shape-sniffs one text frame into a `GatewayFrame` and encodes calls and answers back.
/// Typed payload work rides on `payload(as:)` and `result(as:)`.
public enum GatewayWire {
    public static let jsonrpc = "2.0"

    public static func decode(_ text: String) throws -> GatewayFrame {
        guard let json = JSONValue.parseLenient(text) else { throw GatewayWireError.notJSON }
        return try decode(json)
    }

    public static func decode(_ json: JSONValue) throws -> GatewayFrame {
        guard let object = json.objectValue else { throw GatewayWireError.notAnObject }
        if let method = object["method"]?.stringValue {
            if method == RpcEvent.method {
                do {
                    return .event(try json.decoding(as: RpcEvent.self))
                } catch {
                    throw GatewayWireError.eventWithoutType
                }
            }
            guard let id = object["id"]?.stringValue else { throw GatewayWireError.serverRequestWithoutStringID }
            let params = object["params"] ?? [:]
            return .serverRequest(SrqRequest(id: id, method: method, params: params))
        }
        if object["id"] != nil {
            return .response(try json.decoding(as: RpcResponse.self))
        }
        throw GatewayWireError.unrecognizedShape(keys: object.keys.sorted())
    }

    public static func encode(_ frame: GatewayFrame) throws -> String {
        switch frame {
        case .response(let value): return try KargaJSON.text(value)
        case .event(let value): return try KargaJSON.text(value)
        case .serverRequest(let value): return try KargaJSON.text(value)
        }
    }

    /// The wire text of a client call whose params are already JSON.
    public static func request(id: Int64, method: String, params: JSONValue? = nil) -> String {
        (try? KargaJSON.text(RpcRequest(id: id, method: method, params: params))) ?? ""
    }

    /// The wire text of a client call with typed params.
    public static func request<P: Encodable>(id: Int64, method: String, params: P?) -> String {
        let json = params.map { try? JSONValue.encoding($0) } ?? nil
        return request(id: id, method: method, params: json)
    }

    /// The wire text of the answer to a server request (framing kind 3 response), carrying its `srq-…` id.
    public static func response(id: RPCID, result: JSONValue) -> String {
        (try? KargaJSON.text(RpcResponse(id: id, result: result))) ?? ""
    }

    /// The wire text of an error answer to a server request the Mac cannot serve.
    public static func responseError(id: RPCID, code: Int, message: String) -> String {
        (try? KargaJSON.text(RpcResponse(id: id, error: RpcError(code: code, message: message)))) ?? ""
    }

    /// True when this response answers the call numbered `candidateID`.
    public static func respondsTo(_ response: RpcResponse, id candidateID: Int64) -> Bool {
        response.id.intValue == candidateID
    }

    /// The `srq-…` id if this response answers a server request.
    public static func srqID(_ response: RpcResponse) -> String? { response.id.stringValue }
}

extension RpcResponse {
    /// The result as a typed value; throws the frame's `RPCError` when it carries one.
    public func result<T: Decodable>(as type: T.Type) throws -> T {
        if let error { throw error }
        guard let result else { throw RpcError(code: RpcError.malformedResult, message: "response without result or error") }
        return try result.decoding(as: type)
    }
}
