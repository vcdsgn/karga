import Foundation

/// The one decoder and encoder of the contract. Keys are spelled snake_case by hand in each type's `CodingKeys`
/// (Android's `@SerialName`), so neither needs a key-conversion strategy and an odd key such as
/// `_lineage_root_id` survives untouched.
public enum KargaJSON {
    public static let decoder: JSONDecoder = JSONDecoder()

    public static let encoder: JSONEncoder = {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        return encoder
    }()

    public static func text<T: Encodable>(_ value: T) throws -> String {
        String(decoding: try encoder.encode(value), as: UTF8.self)
    }

    public static func decode<T: Decodable>(_ type: T.Type, from text: String) throws -> T {
        try decoder.decode(type, from: Data(text.utf8))
    }
}
