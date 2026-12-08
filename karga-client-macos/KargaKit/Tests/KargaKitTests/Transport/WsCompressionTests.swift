import Foundation
import Testing

@testable import KargaKit

/// Android's `WsCompressionTest.kt` cases, plus the cross-implementation ones: members Python's gzip wrote
/// (with and without the optional header fields), a damaged trailer, and a 16 MiB bomb.
struct WsCompressionTests {
    /// Python: `gzip.compress(text.encode(), mtime=0)`.
    private static let pythonVectors: [(member: String, text: String)] = [
        ("H4sIAAAAAAAC/8tOLEpPVEjOSCxRSMusKCktSlXIycxLtVbIHpUYlRiVGJUYlRiqEgAKCUi13AUAAA==", String(repeating: "karga chat fixture line; ", count: 60)),
        ("H4sIAAAAAAAC/6uoGAWjYBSMglEwCkbBUAcAemUIKdAHAAA=", String(repeating: "x", count: 2000)),
        ("H4sIAAAAAAAC/0sEAEO+t+gBAAAA", "a"),
        ("H4sIAAAAAAAC/w2KSQqAMAxF75K1FHHZ2wT7nbADTZRK6d3N8g2dLsmplpU8LW6miSL0yMEQL5KaKFw5CvlO+hVYiBDhHS7gVrZB0dT0djZ9Ko3xA04Sm0RUAAAA",
         #"{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","text":"fixtur"}}"#),
    ]
    /// The first member again, with FEXTRA, FNAME and FCOMMENT inserted by hand around its DEFLATE body.
    private static let pythonVectorWithHeaderFields =
        "H4sIHAAAAAAC/wQAYWIBAmZpeHR1cmUudHh0AGEgY29tbWVudADLTixKT1RIzkgsUUjLrCgpLUpVyMnMS7VWyB6VGJUYlRiVGJUYqhIACglItdwFAAA="

    private func transcript() -> String {
        JSONValue.object([
            "jsonrpc": "2.0",
            "method": "event",
            "params": [
                "type": "message.delta",
                "session_id": "fixture-session-0001",
                "seq": 42,
                "payload": JSONValue.object(["text": .string(String(repeating: "fixture delta text; ", count: 90))]),
            ],
        ]).text
    }

    @Test
    func aTranscriptFrameRoundTripsExactly() throws {
        let raw = transcript()
        #expect(raw.utf8.count >= WsCompression.minBytes)
        let packed = try #require(WsCompression.gzip(raw))
        #expect(WsCompression.isGzip(packed), "the marker must be the gzip magic")
        #expect(Array(packed.prefix(3)) == [0x1F, 0x8B, 0x08])
        #expect(packed.count < raw.utf8.count / 2, "a transcript compresses")
        #expect(WsCompression.gunzip(packed) == raw)
    }

    @Test
    func plainFramesAreNeverMistakenForCompressedOnes() {
        #expect(!WsCompression.isGzip(Data(#"{"jsonrpc":"2.0"}"#.utf8)))
        #expect(!WsCompression.isGzip(Data()))
        #expect(!WsCompression.isGzip(Data([0x1F])))
        #expect(!WsCompression.isGzip(Data([0x1F, 0x8B])))
        #expect(WsCompression.isGzip(WsCompression.gzip("hi") ?? Data()))
    }

    @Test
    func aFrameThatWillNotInflateIsAnsweredWithNilNeverAThrow() {
        #expect(WsCompression.gunzip(Data([0x1F, 0x8B, 0x08, 0xFF, 0xFE, 0x00])) == nil)
        #expect(WsCompression.gunzip(Data("not gzip at all".utf8)) == nil)
        #expect(WsCompression.gunzip(Data()) == nil)
        #expect(WsCompression.gzip("") == nil, "an empty text is never a frame")
    }

    @Test
    func theFloorKeepsSmallFramesUncompressed() {
        #expect(!WsCompression.worthCompressing(#"{"method":"gateway.ping"}"#))
        #expect(WsCompression.worthCompressing(String(repeating: "x", count: WsCompression.minBytes)))
        #expect(!WsCompression.worthCompressing(String(repeating: "x", count: WsCompression.minBytes - 1)))
        // counted in UTF-8 bytes, not characters: 512 two-byte characters are 1024 bytes
        #expect(WsCompression.worthCompressing(String(repeating: "é", count: 512)))
        #expect(!WsCompression.worthCompressing(String(repeating: "é", count: 511)))
    }

    @Test
    func pythonMembersInflate() throws {
        for vector in Self.pythonVectors {
            let member = try #require(Data(base64Encoded: vector.member))
            #expect(WsCompression.isGzip(member))
            #expect(WsCompression.gunzip(member) == vector.text, "\(vector.member.prefix(16))")
        }
    }

    @Test
    func theOptionalHeaderFieldsAreSkipped() throws {
        let member = try #require(Data(base64Encoded: Self.pythonVectorWithHeaderFields))
        #expect(member[3] == 0x1C, "FEXTRA, FNAME and FCOMMENT set")
        #expect(WsCompression.gunzip(member) == Self.pythonVectors[0].text)
    }

    @Test
    func aDamagedTrailerIsRefused() throws {
        let member = try #require(WsCompression.gzip("fixture text for the trailer check, long enough to be a frame"))
        var damagedCRC = member
        damagedCRC[damagedCRC.count - 8] ^= 0x01
        #expect(WsCompression.gunzip(damagedCRC) == nil, "a wrong CRC")
        var wrongSize = member
        wrongSize[wrongSize.count - 1] ^= 0x01
        #expect(WsCompression.gunzip(wrongSize) == nil, "a wrong ISIZE")
        var cut = member
        cut.removeLast(3)
        #expect(WsCompression.gunzip(cut) == nil, "no trailer at all")
    }

    @Test
    func aBombIsRefused() throws {
        let bomb = try #require(WsCompression.gzip(String(repeating: "0", count: WsCompression.maxInflated + 1)))
        #expect(bomb.count < 64 << 10, "the bomb is small on the wire")
        #expect(WsCompression.gunzip(bomb) == nil, "one byte past the cap")
        let atCap = try #require(WsCompression.gzip(String(repeating: "0", count: WsCompression.maxInflated - 1)))
        #expect(WsCompression.gunzip(atCap)?.count == WsCompression.maxInflated - 1, "one byte under it inflates")
    }

    @Test
    func theCRCIsTheStandardOne() {
        #expect(WsCompression.crc32(Data("123456789".utf8)) == 0xCBF4_3926, "RFC 1952's check value")
        #expect(WsCompression.crc32(Data()) == 0)
    }
}
