import Compression
import Foundation

/// gzip1, the gateway's frame compression (kargachat.md, Android's `WsCompression.kt`): a frame of 1024 bytes
/// or more is sent gzipped as a binary frame and recognised by the gzip magic; anything smaller stays text.
/// Inflating is capped at 16 MiB, a bomb is not worth V's session, and anything that will not inflate reads
/// as `nil`, never as a throw.
///
/// The DEFLATE body comes from the Compression framework (`COMPRESSION_ZLIB` is raw DEFLATE, RFC 1951); the
/// gzip container around it (RFC 1952: the 10-byte header, the DEFLATE body, then CRC-32 and ISIZE least
/// significant byte first) is written and checked here.
public enum WsCompression {
    public static let header = "X-Karga-Compress"
    public static let gzip1 = "gzip1"
    public static let minBytes = 1024
    public static let maxInflated = 16 << 20

    private static let magic: [UInt8] = [0x1F, 0x8B, 0x08]

    public static func isGzip(_ data: Data) -> Bool {
        data.count >= 3 && data[data.startIndex] == magic[0] && data[data.startIndex + 1] == magic[1] && data[data.startIndex + 2] == magic[2]
    }

    /// The UTF-8 text as a gzip member.
    public static func gzip(_ text: String) -> Data? {
        let source = Data(text.utf8)
        guard let deflated = deflate(source) else { return nil }
        var member = Data(magic)
        member.append(contentsOf: [0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x03])  // no flags, no mtime, no OS
        member.append(deflated)
        member.append(contentsOf: littleEndianBytes(crc32(source)))
        member.append(contentsOf: littleEndianBytes(UInt32(source.count)))
        return member
    }

    /// The text of a gzip member, or `nil` if it is not one, is damaged, or inflates past `maxInflated`.
    public static func gunzip(_ data: Data) -> String? {
        guard isGzip(data), data.count >= 18 else { return nil }
        let bytes = [UInt8](data)
        let flags = bytes[3]
        var offset = 10
        if flags & 0x04 != 0 {  // FEXTRA
            guard bytes.count >= offset + 2 else { return nil }
            let extraLength = Int(bytes[offset]) | Int(bytes[offset + 1]) << 8
            offset += 2 + extraLength
        }
        if flags & 0x08 != 0 {  // FNAME
            while offset < bytes.count, bytes[offset] != 0 { offset += 1 }
            offset += 1
        }
        if flags & 0x10 != 0 {  // FCOMMENT
            while offset < bytes.count, bytes[offset] != 0 { offset += 1 }
            offset += 1
        }
        if flags & 0x02 != 0 { offset += 2 }  // FHCRC
        guard offset + 8 <= bytes.count else { return nil }
        let deflated = Data(bytes[offset..<(bytes.count - 8)])
        let expectedCRC = UInt32(bytes[bytes.count - 8]) | UInt32(bytes[bytes.count - 7]) << 8 | UInt32(bytes[bytes.count - 6]) << 16 | UInt32(bytes[bytes.count - 5]) << 24
        let expectedSize = UInt32(bytes[bytes.count - 4]) | UInt32(bytes[bytes.count - 3]) << 8 | UInt32(bytes[bytes.count - 2]) << 16 | UInt32(bytes[bytes.count - 1]) << 24
        guard let inflated = inflate(deflated), UInt32(inflated.count) == expectedSize, crc32(inflated) == expectedCRC else {
            return nil
        }
        return String(decoding: inflated, as: UTF8.self)
    }

    public static func worthCompressing(_ text: String) -> Bool {
        text.utf8.count >= minBytes
    }

    // MARK: DEFLATE, through the streaming codec

    /// The one-shot `compression_encode_buffer` and `compression_decode_buffer` return nothing for inputs
    /// from about a megabyte up, which a transcript frame easily reaches; the streaming codec has no such
    /// limit, holds one chunk at a time, and lets a decode stop the moment it passes `limit`.
    private static func deflate(_ source: Data) -> Data? {
        run(COMPRESSION_STREAM_ENCODE, source, limit: nil)
    }

    private static func inflate(_ source: Data) -> Data? {
        run(COMPRESSION_STREAM_DECODE, source, limit: maxInflated)
    }

    private static func run(_ operation: compression_stream_operation, _ source: Data, limit: Int?) -> Data? {
        guard !source.isEmpty else { return nil }
        let chunk = 256 << 10
        var output = Data()
        var destination = [UInt8](repeating: 0, count: chunk)
        let count = source.count
        let result: Data? = source.withUnsafeBytes { sourceRaw in
            destination.withUnsafeMutableBytes { (destinationRaw) -> Data? in
                guard let sourceBase = sourceRaw.bindMemory(to: UInt8.self).baseAddress,
                      let destinationBase = destinationRaw.bindMemory(to: UInt8.self).baseAddress else { return nil }
                var stream = compression_stream(dst_ptr: destinationBase, dst_size: 0, src_ptr: sourceBase, src_size: 0, state: nil)
                guard compression_stream_init(&stream, operation, COMPRESSION_ZLIB) == COMPRESSION_STATUS_OK else { return nil }
                defer { compression_stream_destroy(&stream) }

                var consumed = 0
                while true {
                    stream.src_ptr = sourceBase + consumed
                    stream.src_size = count - consumed
                    stream.dst_ptr = destinationBase
                    stream.dst_size = chunk
                    let final = operation == COMPRESSION_STREAM_ENCODE && consumed + Int(stream.src_size) >= count
                    let status = compression_stream_process(&stream, final ? Int32(COMPRESSION_STREAM_FINALIZE.rawValue) : 0)
                    let produced = chunk - Int(stream.dst_size)
                    output.append(contentsOf: destinationRaw.bindMemory(to: UInt8.self)[0..<produced])
                    if let limit, output.count > limit { return nil }
                    consumed = count - Int(stream.src_size)
                    if status == COMPRESSION_STATUS_OK && produced == 0 && Int(stream.src_size) == 0 {
                        // every byte is consumed and nothing comes out any more: a truncated stream, whose END
                        // would never arrive
                        return nil
                    }
                    switch status {
                    case COMPRESSION_STATUS_OK:
                        continue
                    case COMPRESSION_STATUS_END:
                        return output
                    default:
                        return nil
                    }
                }
            }
        }
        return result
    }

    // MARK: CRC-32 (IEEE 802.3, the gzip polynomial); the trailer stores it and ISIZE least-significant byte first

    private static let crcTable: [UInt32] = (0..<256).map { index -> UInt32 in
        var value = UInt32(index)
        for _ in 0..<8 {
            value = value & 1 == 1 ? 0xEDB8_8320 ^ (value >> 1) : value >> 1
        }
        return value
    }

    private static func littleEndianBytes(_ value: UInt32) -> [UInt8] {
        [UInt8(truncatingIfNeeded: value), UInt8(truncatingIfNeeded: value >> 8), UInt8(truncatingIfNeeded: value >> 16), UInt8(truncatingIfNeeded: value >> 24)]
    }

    static func crc32(_ data: Data) -> UInt32 {
        var crc: UInt32 = 0xFFFF_FFFF
        for byte in data {
            crc = crcTable[Int((crc ^ UInt32(byte)) & 0xFF)] ^ (crc >> 8)
        }
        return crc ^ 0xFFFF_FFFF
    }
}
