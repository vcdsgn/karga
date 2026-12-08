import Foundation
import Testing

@testable import KargaKit

/// `JSONValue` keeps the wire's numbers and booleans apart, re-encodes to the same compact text, and behaves
/// the same nested inside a typed struct (Android's `JsonElement`, on the Mac).
struct JSONValueTests {
    @Test
    func numbersAndBooleansKeepTheirType() throws {
        let json = try JSONValue.parse(#"{"a":0,"b":1.0,"c":true,"d":false,"e":-3,"f":1.5,"g":9007199254740993,"h":null}"#)
        #expect(json["a"] == .int(0))
        #expect(json["b"] == .double(1), "parsing keeps the wire's `1.0` a double")
        #expect(json["c"] == .bool(true))
        #expect(json["d"] == .bool(false))
        #expect(json["e"] == .int(-3))
        #expect(json["f"] == .double(1.5))
        #expect(json["g"] == .int(9_007_199_254_740_993), "an integer beyond the double range survives")
        #expect(json["h"] == .null)
    }

    @Test
    func textRoundTripsAndAnIntegralDoubleSerialisesAsTheNumberItIs() throws {
        let json = try JSONValue.parse(#"{"a":0,"c":true,"e":-3,"f":1.5,"g":9007199254740993,"h":null,"list":[1,2.25]}"#)
        #expect(try JSONValue.parse(json.text) == json, "text round trip")
        #expect(JSONValue.double(1).text == "1", "JSON has one kind of number: 1.0 is written 1")
        #expect(JSONValue.double(1.5).text == "1.5")
        #expect(JSONValue.double(1).doubleValue == JSONValue.int(1).doubleValue)
    }

    @Test
    func textIsCompactSortedAndDoesNotEscapeSlashes() {
        #expect(JSONValue.object(["b": 1, "a": ["x", true]]).text == #"{"a":["x",true],"b":1}"#)
        #expect(JSONValue.string("a/b").text == "\"a/b\"")
        #expect(JSONValue.null.text == "null")
    }

    @Test
    func nestedValuesKeepBooleansAndIntegersApartInsideTypedStructs() throws {
        struct Box: Decodable { let args: JSONValue? }
        let box = try JSONValue.parse(#"{"args":{"exit_code":0,"flag":true,"off":false,"ratio":1.5}}"#).decoding(as: Box.self)
        #expect(box.args == ["exit_code": .int(0), "flag": .bool(true), "off": .bool(false), "ratio": .double(1.5)])
    }

    @Test
    func accessors() throws {
        let json = try JSONValue.parse(#"{"n":7,"x":2.0,"s":"text","flag":true,"list":[1],"none":null}"#)
        #expect(json["n"]?.intValue == 7)
        #expect(json["n"]?.doubleValue == 7)
        #expect(json["x"]?.intValue == 2, "an integral double reads as an int")
        #expect(json["x"]?.doubleValue == 2)
        #expect(json["s"]?.intValue == nil)
        #expect(json["s"]?.stringValue == "text")
        #expect(json["flag"]?.boolValue == true)
        #expect(json["n"]?.boolValue == nil, "a number is not a bool")
        #expect(json["list"]?.arrayValue == [.int(1)])
        #expect(json["none"]?.isNull == true)
        #expect(json["missing"] == nil)
        #expect(JSONValue.int(1)["key"] == nil, "only an object has fields")
    }

    @Test
    func subscriptAssignmentAddsAFieldToAnObjectAndChangesNothingElse() {
        var object: JSONValue = ["a": 1]
        object["b"] = "two"
        object["a"] = nil
        #expect(object == ["b": "two"])
        var scalar: JSONValue = 1
        scalar["b"] = "two"
        #expect(scalar == .int(1))
    }

    @Test
    func encodingAnEncodableAndDecodingItBack() throws {
        let json = try JSONValue.encoding(PingResult(pong: true))
        #expect(json == ["pong": true])
        #expect(try json.decoding(as: PingResult.self) == PingResult(pong: true))
        #expect(json.decodingLenient(as: SessionListResult.self) != nil, "an empty object is a list with no rows")
        #expect(json.decodingLenient(as: SessionResumeResult.self) == nil, "a value without its required id reads as nil, not a crash")
    }

    @Test
    func parsingRefusesWhatIsNotJSON() {
        #expect(JSONValue.parseLenient("not json") == nil)
        #expect(JSONValue.parseLenient("") == nil)
        #expect(JSONValue.parseLenient("\"a string\"") == .string("a string"), "a bare scalar is a JSON value")
        #expect(JSONValue.parseLenient("42") == .int(42))
    }
}
