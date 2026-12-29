import CryptoKit
import Foundation
import Network

/// A WebSocket client over one `NWConnection` (RFC 6455), for one reason: the HTTP status of a refused upgrade
/// is the gateway's verdict (401 is not paired, 429 is rate limited), and URLSession's socket task reports
/// every refusal as the same -1011. Everything else is the minimal client the chat needs: text and binary
/// frames with fragmentation, ping and pong, a clean close that carries the peer's code.
///
/// One object, one socket, one open. Every method is safe to call from any task; the socket's own queue owns
/// the state.
public final class WebSocketConnection: @unchecked Sendable {
    public enum Message: Sendable, Hashable {
        case text(String)
        case binary(Data)
    }

    public enum SocketError: Error, Sendable, Hashable, LocalizedError {
        case badURL
        /// TCP or TLS: the server could not be reached or refused the connection.
        case connectionFailed(detail: String)
        /// The connection dropped without a close frame.
        case connectionLost
        /// The peer closed with this code; its reason is kept for the log, short as the gateway writes it.
        case closed(code: UInt16, reason: String)
        case badHandshake(detail: String)
        case badFrame(detail: String)
        case timeout
        case cancelled

        public var errorDescription: String? {
            switch self {
            case .badURL: "not a ws:// or wss:// address"
            case .connectionFailed(let detail): "connection failed (\(detail))"
            case .connectionLost: "connection lost"
            case .closed(let code, let reason): reason.isEmpty ? "closed \(code)" : "closed \(code) (\(reason))"
            case .badHandshake(let detail): "websocket handshake failed: \(detail)"
            case .badFrame(let detail): "a frame did not parse (\(detail))"
            case .timeout: "timeout"
            case .cancelled: "cancelled"
            }
        }

        /// The close code when the peer closed, else `nil`.
        public var closeCode: UInt16? {
            if case .closed(let code, _) = self { return code }
            return nil
        }
    }

    private static let guid = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    private static let maxFrameBytes = 64 << 20

    private struct Frame {
        let fin: Bool
        let opcode: UInt8
        let payload: Data
    }

    private let queue = DispatchQueue(label: "karga.transport.websocket")
    private let connection: NWConnection
    private let reader: SocketReader
    private let requestHead: String
    private let expectedAccept: String

    // owned by `queue`
    private var fragments: (opcode: UInt8, data: Data)?
    private var lastPong: Date?
    private var receiveArmed = false

    public init(url: URL, headers: [String: String]) throws {
        guard let scheme = url.scheme?.lowercased(), scheme == "ws" || scheme == "wss", let host = url.host, !host.isEmpty else {
            throw SocketError.badURL
        }
        let useTLS = scheme == "wss"
        let port = url.port ?? (useTLS ? 443 : 80)
        guard let nwPort = NWEndpoint.Port(rawValue: UInt16(clamping: port)), port >= 1, port <= 65_535 else { throw SocketError.badURL }
        var path = url.path.isEmpty ? "/" : url.path
        if let query = url.query { path += "?" + query }

        let key = Data((0..<16).map { _ in UInt8.random(in: 0...255) }).base64EncodedString()
        var head = "GET \(path) HTTP/1.1\r\nHost: \(host):\(port)\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
            + "Sec-WebSocket-Key: \(key)\r\nSec-WebSocket-Version: 13\r\n"
        for (name, value) in headers.sorted(by: { $0.key < $1.key }) {
            head += "\(name): \(value)\r\n"
        }
        head += "\r\n"
        requestHead = head
        expectedAccept = Data(Insecure.SHA1.hash(data: Data((key + Self.guid).utf8))).base64EncodedString()
        reader = SocketReader(queue: queue)
        let parameters: NWParameters = useTLS ? .tls : .tcp
        connection = NWConnection(host: NWEndpoint.Host(host), port: nwPort, using: parameters)
    }

    // MARK: open

    /// Connects and performs the upgrade. Returns the HTTP status: 101 when the socket is up, the refusal's
    /// status otherwise (the connection is then closed). Throws when the server could not be reached, did not
    /// answer in time, or answered 101 with a wrong accept key.
    public func open(handshakeTimeout: TimeInterval = 15) async throws -> Int {
        let head: Data = try await withTimeout(seconds: handshakeTimeout) {
            try await self.connectTCP()
            try await self.write(Data(self.requestHead.utf8))
            return try await self.readHead()
        }
        let (status, headers) = try Self.parseResponse(head)
        guard status == 101 else {
            cancel()
            return status
        }
        guard let accept = headers["sec-websocket-accept"] else { throw SocketError.badHandshake(detail: "no accept key") }
        guard accept == expectedAccept else { throw SocketError.badHandshake(detail: "accept mismatch") }
        return 101
    }

    private func connectTCP() async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
            queue.async { [weak self] in
                guard let self else {
                    continuation.resume(throwing: SocketError.cancelled)
                    return
                }
                let settled = SetOnce()
                self.connection.stateUpdateHandler = { [weak self] state in
                    guard let self else { return }
                    switch state {
                    case .ready:
                        self.startReceiving()
                        if settled.claim() { continuation.resume() }
                    case .waiting(let error), .failed(let error):
                        let failure = SocketError.connectionFailed(detail: Self.describe(error))
                        if settled.claim() { continuation.resume(throwing: failure) }
                        self.reader.fail(failure)
                    case .cancelled:
                        if settled.claim() { continuation.resume(throwing: SocketError.cancelled) }
                        self.reader.fail(.cancelled)
                    default:
                        break
                    }
                }
                self.connection.start(queue: self.queue)
            }
        }
    }

    /// Reads response head bytes until the blank line; the bytes that arrived after it stay in the buffer.
    private func readHead() async throws -> Data {
        var head = Data()
        let terminator = Data("\r\n\r\n".utf8)
        while head.range(of: terminator) == nil {
            guard head.count < 64 << 10 else { throw SocketError.badHandshake(detail: "response head too long") }
            head.append(try await reader.takeAll())
        }
        guard let range = head.range(of: terminator) else { throw SocketError.badHandshake(detail: "no head") }
        try await reader.pushBack(head.subdata(in: range.upperBound..<head.endIndex))
        return head.subdata(in: head.startIndex..<range.lowerBound)
    }

    private static func parseResponse(_ head: Data) throws -> (status: Int, headers: [String: String]) {
        let lines = String(decoding: head, as: UTF8.self).components(separatedBy: "\r\n")
        let statusLine = (lines.first ?? "").components(separatedBy: " ")
        guard statusLine.count >= 2, statusLine[0].hasPrefix("HTTP/"), let status = Int(statusLine[1]) else {
            throw SocketError.badHandshake(detail: "no status line")
        }
        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            guard let colon = line.firstIndex(of: ":") else { continue }
            headers[line[..<colon].lowercased()] = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
        }
        return (status, headers)
    }

    private static func describe(_ error: NWError) -> String {
        switch error {
        case .posix(let code): "\(code)"
        case .dns(let code): "dns \(code)"
        case .tls(let status): "tls \(status)"
        default: "network error"
        }
    }

    // MARK: receive

    public func receive() async throws -> Message {
        while true {
            let frame = try await readFrame()
            switch frame.opcode {
            case 0x9:
                try await writeFrame(opcode: 0xA, payload: frame.payload)
            case 0xA:
                markPong()
            case 0x8:
                let (code, reason) = Self.parseClose(frame.payload)
                if closeSent.claim() {
                    try? await writeFrame(opcode: 0x8, payload: frame.payload)
                }
                reader.fail(.closed(code: code, reason: reason))
                throw SocketError.closed(code: code, reason: reason)
            case 0x0:
                guard var fragments else { throw SocketError.badFrame(detail: "continuation without a start") }
                fragments.data.append(frame.payload)
                if frame.fin {
                    self.fragments = nil
                    return message(for: fragments.opcode, fragments.data)
                }
                self.fragments = fragments
            case 0x1, 0x2:
                if frame.fin {
                    return message(for: frame.opcode, frame.payload)
                }
                fragments = (frame.opcode, frame.payload)
            default:
                throw SocketError.badFrame(detail: "opcode \(frame.opcode)")
            }
        }
    }

    private func message(for opcode: UInt8, _ data: Data) -> Message {
        switch opcode {
        case 0x1: .text(String(decoding: data, as: UTF8.self))
        default: .binary(data)
        }
    }

    private static func parseClose(_ payload: Data) -> (code: UInt16, reason: String) {
        let bytes = [UInt8](payload)
        guard bytes.count >= 2 else { return (1005, "") }
        return (UInt16(bytes[0]) << 8 | UInt16(bytes[1]), String(decoding: bytes.dropFirst(2), as: UTF8.self))
    }

    private func readFrame() async throws -> Frame {
        let head = [UInt8](try await reader.read(exact: 2))
        let fin = head[0] & 0x80 != 0
        let opcode = head[0] & 0x0F
        let masked = head[1] & 0x80 != 0
        var length = Int(head[1] & 0x7F)
        if length == 126 {
            length = try await extendedLength(bytes: 2)
        } else if length == 127 {
            length = try await extendedLength(bytes: 8)
        }
        guard length <= Self.maxFrameBytes else { throw SocketError.badFrame(detail: "frame too large") }
        var mask: [UInt8] = []
        if masked {
            mask = [UInt8](try await reader.read(exact: 4))
        }
        var payload = length == 0 ? Data() : try await reader.read(exact: length)
        if masked {
            for (position, index) in payload.indices.enumerated() {
                payload[index] ^= mask[position % 4]
            }
        }
        return Frame(fin: fin, opcode: opcode, payload: payload)
    }

    private func extendedLength(bytes: Int) async throws -> Int {
        var length = 0
        for byte in try await reader.read(exact: bytes) {
            length = length << 8 | Int(byte)
        }
        return length
    }

    // MARK: send

    public func send(text: String) async throws {
        try await writeFrame(opcode: 0x1, payload: Data(text.utf8))
    }

    public func send(binary data: Data) async throws {
        try await writeFrame(opcode: 0x2, payload: data)
    }

    public func sendPing() async throws {
        try await writeFrame(opcode: 0x9, payload: Data([0x6B, 0x61, 0x72, 0x67]))
    }

    /// Whether this side's close frame is written or on its way. RFC 6455 §5.5.1: each side sends one, so the peer's
    /// answer to ours is not answered again, and a second close adds nothing.
    private let closeSent = SetOnce()

    /// Sends a close frame, unless one went already, and cancels the socket a moment later, giving the frame time to leave.
    public func close(code: UInt16 = 1000, reason: String = "") async {
        guard closeSent.claim() else { return }
        try? await writeFrame(opcode: 0x8, payload: Data([UInt8(code >> 8), UInt8(code & 0xFF)]) + Data(reason.utf8))
        let connection = connection
        queue.asyncAfter(deadline: .now() + 0.5) {
            connection.cancel()
        }
    }

    public func cancel() {
        queue.async { [self] in
            reader.fail(.cancelled)
            connection.cancel()
        }
    }

    private func writeFrame(opcode: UInt8, payload: Data) async throws {
        var frame = Data([0x80 | opcode])
        let length = payload.count
        let mask = (0..<4).map { _ in UInt8.random(in: 0...255) }
        if length < 126 {
            frame.append(0x80 | UInt8(length))
        } else if length <= 0xFFFF {
            // typed by hand: GitHub's newer Swift reads the bare `0x80 | 126` in this literal as an Int
            frame.append(contentsOf: [UInt8(0x80 | 126), UInt8(length >> 8), UInt8(length & 0xFF)])
        } else {
            frame.append(0x80 | 127)
            for shift in stride(from: 56, through: 0, by: -8) {
                frame.append(UInt8(truncatingIfNeeded: length >> shift))
            }
        }
        frame.append(contentsOf: mask)
        var masked = Data(count: length)
        for (position, byte) in payload.enumerated() {
            masked[position] = byte ^ mask[position % 4]
        }
        frame.append(masked)
        try await write(frame)
    }

    private func write(_ data: Data) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
            queue.async { [self] in
                if let terminal = reader.terminal {
                    continuation.resume(throwing: terminal)
                    return
                }
                connection.send(content: data, completion: .contentProcessed { error in
                    if let error {
                        let failure = SocketError.connectionFailed(detail: Self.describe(error))
                        self.reader.fail(failure)
                        continuation.resume(throwing: failure)
                    } else {
                        continuation.resume()
                    }
                })
            }
        }
    }

    // MARK: keepalive bookkeeping

    /// When the last pong arrived, or `nil` when none has.
    public func lastPongAt() -> Date? {
        queue.sync { lastPong }
    }

    private func markPong() {
        queue.async { [self] in lastPong = Date() }
    }

    // MARK: the socket

    private func startReceiving() {
        guard !receiveArmed else { return }
        receiveArmed = true
        armReceive()
    }

    private func armReceive() {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 1 << 16) { [weak self] data, _, isComplete, error in
            guard let self else { return }
            if let data, !data.isEmpty {
                self.reader.feed(data)
            }
            if let error {
                self.reader.fail(.connectionFailed(detail: Self.describe(error)))
                return
            }
            if isComplete {
                self.reader.fail(.connectionLost)
                return
            }
            self.armReceive()
        }
    }
}

/// The read side of the socket, owned by the socket's queue: the bytes received, the read waiting for them,
/// and the way the socket ended.
private final class SocketReader: @unchecked Sendable {
    private struct PendingRead {
        let continuation: CheckedContinuation<Data, any Error>
        let minimum: Int
        /// Whether the read takes everything buffered once anything is, not just `minimum`.
        let takeAll: Bool
    }

    private let queue: DispatchQueue
    private var buffer = Data()
    private var pending: PendingRead?
    private(set) var terminal: WebSocketConnection.SocketError?

    init(queue: DispatchQueue) {
        self.queue = queue
    }

    func feed(_ data: Data) {
        buffer.append(data)
        satisfy()
    }

    func fail(_ error: WebSocketConnection.SocketError) {
        if terminal == nil { terminal = error }
        if let pending {
            self.pending = nil
            pending.continuation.resume(throwing: error)
        }
    }

    /// Exactly `count` bytes, once they are there.
    func read(exact count: Int) async throws -> Data {
        try await withCheckedThrowingContinuation { continuation in
            queue.async { [self] in
                if let terminal {
                    continuation.resume(throwing: terminal)
                } else if buffer.count >= count {
                    continuation.resume(returning: take(count))
                } else {
                    pending = PendingRead(continuation: continuation, minimum: count, takeAll: false)
                }
            }
        }
    }

    /// Everything buffered, as soon as at least one byte is.
    func takeAll() async throws -> Data {
        try await withCheckedThrowingContinuation { continuation in
            queue.async { [self] in
                if let terminal {
                    continuation.resume(throwing: terminal)
                } else if !buffer.isEmpty {
                    continuation.resume(returning: take(buffer.count))
                } else {
                    pending = PendingRead(continuation: continuation, minimum: 1, takeAll: true)
                }
            }
        }
    }

    func pushBack(_ data: Data) async throws {
        guard !data.isEmpty else { return }
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
            queue.async { [self] in
                buffer.insert(contentsOf: data, at: buffer.startIndex)
                continuation.resume()
            }
        }
    }

    private func satisfy() {
        guard let pending, buffer.count >= pending.minimum else { return }
        self.pending = nil
        pending.continuation.resume(returning: take(pending.takeAll ? buffer.count : pending.minimum))
    }

    private func take(_ count: Int) -> Data {
        let end = buffer.index(buffer.startIndex, offsetBy: count)
        let chunk = buffer.subdata(in: buffer.startIndex..<end)
        buffer.removeSubrange(buffer.startIndex..<end)
        return chunk
    }
}

/// A one-way flag for the socket's state handler, which runs on another queue.
private final class SetOnce: @unchecked Sendable {
    private let lock = NSLock()
    private var claimed = false

    func claim() -> Bool {
        lock.withLock {
            if claimed { return false }
            claimed = true
            return true
        }
    }
}

/// Runs `body` under a deadline; the losing task is cancelled.
func withTimeout<T: Sendable>(seconds: TimeInterval, _ body: @escaping @Sendable () async throws -> T) async throws -> T {
    try await withThrowingTaskGroup(of: T.self) { group in
        group.addTask {
            try await body()
        }
        group.addTask {
            try await Task.sleep(for: .seconds(seconds))
            throw WebSocketConnection.SocketError.timeout
        }
        guard let first = try await group.next() else {
            group.cancelAll()
            throw WebSocketConnection.SocketError.timeout
        }
        group.cancelAll()
        return first
    }
}
