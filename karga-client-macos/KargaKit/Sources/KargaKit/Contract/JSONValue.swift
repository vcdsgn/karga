import Foundation

/**
 Any JSON value: the Mac twin of the `JsonElement` Android's contract keeps for fields it passes through whole
 (params, payloads, results, tool args). Integers and booleans keep their identity, so a re-encoded value reads
 the same as the one that arrived.
 */
public enum JSONValue: Sendable, Hashable {
    case null
    case bool(Bool)
    case int(Int64)
    case double(Double)
    case string(String)
    case array([JSONValue])
    case object([String: JSONValue])

    // MARK: Parsing and serialising

    /** Parses JSON text with exact number typing (a `1` is an int, a `1.0` a double, a `true` a bool). */
    public static func parse(_ text: String) throws -> JSONValue {
        try parse(Data(text.utf8))
    }

    public static func parse(_ data: Data) throws -> JSONValue {
        let any = try JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed])
        return JSONValue(foundation: any)
    }

    /** `nil` when the text is not JSON (the transport drops such a frame rather than tearing down the socket). */
    public static func parseLenient(_ text: String) -> JSONValue? {
        (try? parse(text)) ?? nil
    }

    init(foundation any: Any) {
        switch any {
        case is NSNull:
            self = .null
        case let number as NSNumber:
            if CFGetTypeID(number) == CFBooleanGetTypeID() {
                self = .bool(number.boolValue)
            } else if CFNumberIsFloatType(number) {
                self = .double(number.doubleValue)
            } else {
                self = .int(number.int64Value)
            }
        case let string as String:
            self = .string(string)
        case let array as [Any]:
            self = .array(array.map { JSONValue(foundation: $0) })
        case let object as [String: Any]:
            var out: [String: JSONValue] = [:]
            for (key, value) in object { out[key] = JSONValue(foundation: value) }
            self = .object(out)
        default:
            self = .null
        }
    }

    var foundation: Any {
        switch self {
        case .null: return NSNull()
        case .bool(let value): return value
        case .int(let value): return value
        case .double(let value): return value
        case .string(let value): return value
        case .array(let items): return items.map(\.foundation)
        case .object(let fields):
            var out: [String: Any] = [:]
            for (key, value) in fields { out[key] = value.foundation }
            return out
        }
    }

    /** Compact JSON text with sorted keys. */
    public var text: String {
        let data = (try? JSONSerialization.data(withJSONObject: foundation, options: [.sortedKeys, .withoutEscapingSlashes, .fragmentsAllowed])) ?? Data("null".utf8)
        return String(decoding: data, as: UTF8.self)
    }

    public var data: Data { Data(text.utf8) }

    /** The JSON of any `Encodable` value (a typed params or result struct on its way to the wire). */
    public static func encoding<T: Encodable>(_ value: T) throws -> JSONValue {
        let data = try KargaJSON.encoder.encode(value)
        return try parse(data)
    }

    /** This value as a typed struct; throws when a required field is missing or of another type. */
    public func decoding<T: Decodable>(as type: T.Type) throws -> T {
        try KargaJSON.decoder.decode(type, from: data)
    }

    /** Like `decoding(as:)`, but `nil` on any mismatch: one odd row never costs the whole reply. */
    public func decodingLenient<T: Decodable>(as type: T.Type) -> T? {
        try? decoding(as: type)
    }

    // MARK: Reading

    /// The field at `key`, or `nil` when this is not an object or has no such field. Assigning through the
    /// subscript adds or replaces the field of an object and changes nothing else.
    public subscript(key: String) -> JSONValue? {
        get {
            if case .object(let fields) = self { return fields[key] }
            return nil
        }
        set {
            if case .object(var fields) = self {
                fields[key] = newValue
                self = .object(fields)
            }
        }
    }

    /// The text of a primitive, the way Android's `jsonPrimitive.content` reads it: a string is itself, a
    /// number and a boolean are their text. `nil` for `null`, an object and an array.
    public var primitiveContent: String? {
        switch self {
        case .string(let text): text
        case .int(let value): "\(value)"
        case .double(let value): "\(value)"
        case .bool(let value): value ? "true" : "false"
        case .null, .object, .array: nil
        }
    }

    public var isNull: Bool { if case .null = self { return true }; return false }
    public var boolValue: Bool? { if case .bool(let value) = self { return value }; return nil }
    public var intValue: Int64? {
        switch self {
        case .int(let value): return value
        case .double(let value) where value == value.rounded() && value.magnitude < 9_007_199_254_740_992: return Int64(value)
        default: return nil
        }
    }
    public var doubleValue: Double? {
        switch self {
        case .int(let value): return Double(value)
        case .double(let value): return value
        default: return nil
        }
    }
    public var stringValue: String? { if case .string(let value) = self { return value }; return nil }
    public var arrayValue: [JSONValue]? { if case .array(let items) = self { return items }; return nil }
    public var objectValue: [String: JSONValue]? { if case .object(let fields) = self { return fields }; return nil }

    /// Android's `flattenText` (contract/MessageCompleteText.kt): `message.complete.text` is a string or an
    /// array of parts whose text fields join; anything else is the empty string.
    public var flattenedText: String {
        switch self {
        case .string(let value):
            return value
        case .array(let parts):
            return parts.map { $0.stringValue ?? $0["text"]?.stringValue ?? "" }.joined()
        case .int(let value):
            return String(value)
        case .double(let value):
            return String(value)
        case .bool(let value):
            return String(value)
        case .null, .object:
            return ""
        }
    }
}

extension JSONValue: Codable {
    public init(from decoder: Decoder) throws {
        let container = try decoder.singleValueContainer()
        if container.decodeNil() { self = .null; return }
        if let value = try? container.decode(Bool.self) { self = .bool(value); return }
        if let value = try? container.decode(Int64.self) { self = .int(value); return }
        if let value = try? container.decode(Double.self) { self = .double(value); return }
        if let value = try? container.decode(String.self) { self = .string(value); return }
        if let items = try? container.decode([JSONValue].self) { self = .array(items); return }
        if let fields = try? container.decode([String: JSONValue].self) { self = .object(fields); return }
        throw DecodingError.dataCorruptedError(in: container, debugDescription: "not a JSON value")
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        switch self {
        case .null: try container.encodeNil()
        case .bool(let value): try container.encode(value)
        case .int(let value): try container.encode(value)
        case .double(let value): try container.encode(value)
        case .string(let value): try container.encode(value)
        case .array(let items): try container.encode(items)
        case .object(let fields): try container.encode(fields)
        }
    }
}

extension JSONValue: ExpressibleByNilLiteral, ExpressibleByBooleanLiteral, ExpressibleByIntegerLiteral,
    ExpressibleByFloatLiteral, ExpressibleByStringLiteral, ExpressibleByStringInterpolation, ExpressibleByArrayLiteral,
    ExpressibleByDictionaryLiteral {
    public init(nilLiteral: ()) { self = .null }
    public init(booleanLiteral value: Bool) { self = .bool(value) }
    public init(integerLiteral value: Int64) { self = .int(value) }
    public init(floatLiteral value: Double) { self = .double(value) }
    public init(stringLiteral value: String) { self = .string(value) }
    public init(arrayLiteral elements: JSONValue...) { self = .array(elements) }
    /// From a value (a literal converts by itself; a variable needs this).
    public init(_ value: String) { self = .string(value) }
    public init(_ value: Bool) { self = .bool(value) }
    public init(_ value: Int) { self = .int(Int64(value)) }
    public init(_ value: Int64) { self = .int(value) }
    public init(_ value: Double) { self = .double(value) }
    public init(dictionaryLiteral elements: (String, JSONValue)...) {
        self = .object(Dictionary(elements, uniquingKeysWith: { first, _ in first }))
    }
}
