import Foundation
import Testing

@testable import KargaKit

/// The Mac twin of Android's `MessageCompleteTextTest.kt`: `message.complete.text` is a string or an array of
/// parts; the text reads the same from both.
struct MessageCompleteTextTests {
    private func flatten(_ json: String) throws -> String {
        try JSONValue.parse(json).flattenedText
    }

    @Test
    func stringPassesThrough() throws {
        #expect(try flatten("\"plain\"") == "plain")
        #expect(try flatten("\"with spaces\"") == "with spaces")
    }

    @Test
    func partsJoinedPrimitiveArray() throws {
        #expect(try flatten("[\"part one\",\"part two\"]") == "part onepart two")
    }

    @Test
    func partsJoinedObjectPartsWithTextFields() throws {
        #expect(try flatten("[{\"type\":\"text\",\"text\":\"a\"},{\"type\":\"text\",\"text\":\"b\"}]") == "ab")
    }

    @Test
    func mixedStringAndObjectParts() throws {
        #expect(try flatten("[\"x\",{\"text\":\"y\"}]") == "xy")
    }

    @Test
    func emptyPartsArrayFlattensToEmpty() throws {
        #expect(try flatten("[]") == "")
        #expect(try flatten("[{\"type\":\"image\"}]") == "", "a part without a text field")
    }

    @Test
    func nullFlattensToEmptyAndPrimitivesPassTheirContent() throws {
        #expect(JSONValue.null.flattenedText == "")
        #expect(try flatten("123") == "123", "primitives pass content (existing contract)")
        #expect(try flatten("{\"a\":1}") == "", "non-parts objects flatten to empty")
    }
}
