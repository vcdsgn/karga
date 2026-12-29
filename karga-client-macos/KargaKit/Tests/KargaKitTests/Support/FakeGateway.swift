import CryptoKit
import Foundation
import Network

@testable import KargaKit

enum FakeGatewayError: Error, Sendable, Hashable {
    case didNotListen
    case badURL
}

/// An in-process stand-in for karga-core's front door, on 127.0.0.1 and nothing else: `GET /challenge` and
/// `GET /ws`, the latter refused with a status or upgraded to a WebSocket that speaks the chat v1 framing.
/// Scripted by the test: it answers `ping` and `client.capabilities` on its own, replays the frames a test
/// queues (gateway.ready first, as the gateway sends it), and records every request and every frame the client
/// sent. No cargo on this Mac means no real karga-core in front of `scripts/fake_hermes.py`; this
/// stands in for it.
final class FakeGateway: @unchecked Sendable {
    enum Step: Sendable, Hashable {
        case text(String)
        /// Sent as a gzipped binary frame, the gateway's form for large frames on a negotiated leg (X1-C).
        case gzip(String)
        /// Any binary frame, as is (a damaged gzip member, for instance).
        case binary(Data)
        case close(code: UInt16, reason: String)
        /// Drops the TCP connection without a close frame.
        case drop
    }

    struct Script: Sendable {
        var challengeStatus = 200
        var challengeBody = #"{"nonce":"c3ludGhldGljLWNoYWxsZW5nZS1ub25jZTAwMDAwMDA="}"#
        /// `nil` upgrades; anything else refuses the `/ws` request with that status.
        var upgradeStatus: Int?
        /// Frames sent as soon as the upgrade is done.
        var hello: [Step] = []
        /// Seconds to wait before answering `/challenge` (a test of stale attempts).
        var challengeDelay: TimeInterval = 0
        /// Whether the server answers a WebSocket ping; `false` simulates a dead path.
        var answersPings = true
        /// Whether the TCP connection stays open after the close handshake, so that a frame sent too many is counted.
        var closeLingers = false
        /// Answers the upgrade with a wrong accept key.
        var corruptAccept = false
        /// Whether the gateway answers the JSON-RPC `ping`; `false` simulates a gateway that went silent.
        var answersRpcPings = true
        /// Answers the other calls: the result for `(method, params)`, or `nil` to stay silent.
        var rpcHandler: (@Sendable (String, JSONValue) -> JSONValue?)?
        /// Answers a method with this error instead of a result (Hermes' 4007 "session not found" while it writes).
        var rpcError: (@Sendable (String, JSONValue) -> (code: Int, message: String)?)?
        /// The `data` of such an error (a refusal's reason, and the fences it carries).
        var rpcErrorData: (@Sendable (String, JSONValue) -> JSONValue?)?
        /// The answer to `GET /health`; `nil` for 404.
        var health: String?
        /// The answer to `POST /v1/pair`: status and body, or `nil` for 404.
        var pairResponse: (status: Int, body: String)?
        /// The `result` of the `client.capabilities` reply.
        var capabilitiesResult = #"{"server_requests":["approval","clarify"],"canonical_clarify_batch":true}"#

        init() {}
    }

    struct HTTPRequest: Sendable, Hashable {
        let method: String
        let path: String
        /// Header names lowercased.
        let headers: [String: String]
    }

    private struct Frame {
        let fin: Bool
        let opcode: UInt8
        let payload: Data
    }

    private let queue = DispatchQueue(label: "karga.tests.fake-gateway")
    /// Set before `start()`; read on the queue afterwards.
    var script: Script
    private var listener: NWListener?
    private var listening = false
    private var portValue: UInt16 = 0
    private var connections: [ObjectIdentifier: NWConnection] = [:]
    private var buffers: [ObjectIdentifier: Data] = [:]
    private var upgraded: Set<ObjectIdentifier> = []
    private var partial: [ObjectIdentifier: Data] = [:]
    private var pending: [Step] = []
    private var helloSent: Set<ObjectIdentifier> = []
    private var pingsReceivedValue = 0
    private var closeFramesValue = 0
    private var requestsValue: [HTTPRequest] = []
    private var clientFramesValue: [String] = []
    private var sentFramesValue: [String] = []

    init(script: Script = Script()) {
        self.script = script
    }

    var address: ServerAddress {
        ServerAddress(host: "127.0.0.1", port: Int(portValue))
    }

    var challengeURL: URL {
        get throws {
            guard let url = URL(string: "http://127.0.0.1:\(portValue)/challenge") else { throw FakeGatewayError.badURL }
            return url
        }
    }

    var webSocketURL: URL {
        get throws {
            guard let url = URL(string: "ws://127.0.0.1:\(portValue)/ws") else { throw FakeGatewayError.badURL }
            return url
        }
    }

    /// Every HTTP request seen so far, in order.
    var requests: [HTTPRequest] {
        queue.sync { requestsValue }
    }

    /// Every complete frame the client sent, in order, as text (a gzipped frame is inflated).
    var clientFrames: [String] {
        queue.sync { clientFramesValue }
    }

    /// How many WebSocket pings the client sent.
    var pingsReceived: Int {
        queue.sync { pingsReceivedValue }
    }

    /// How many close frames the client sent.
    var closeFramesReceived: Int {
        queue.sync { closeFramesValue }
    }

    func start() throws {
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = NWEndpoint.hostPort(host: "127.0.0.1", port: .any)
        let listener = try NWListener(using: parameters)
        let ready = DispatchSemaphore(value: 0)
        self.listener = listener
        listener.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                self.listening = true
                self.portValue = listener.port?.rawValue ?? 0
                ready.signal()
            case .failed, .cancelled:
                ready.signal()
            default:
                break
            }
        }
        listener.newConnectionHandler = { [weak self] connection in
            self?.accept(connection)
        }
        listener.start(queue: queue)
        _ = ready.wait(timeout: .now() + 5)
        let up = queue.sync { listening }
        guard up else {
            listener.cancel()
            throw FakeGatewayError.didNotListen
        }
    }

    func stop() {
        queue.sync {
            listener?.cancel()
            listener = nil
            for connection in connections.values {
                connection.cancel()
            }
        }
    }

    /// Queues frames to send to the upgraded client (now or as soon as it upgrades).
    func enqueue(_ steps: [Step]) {
        queue.async {
            self.pending.append(contentsOf: steps)
            for connection in self.connections.values where self.upgraded.contains(ObjectIdentifier(connection)) {
                self.flushPending(connection)
            }
        }
    }

    /// Waits until the client has sent `count` frames; returns what it has sent by then.
    func frames(whenCountReached count: Int, timeout: TimeInterval = 5) async -> [String] {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            let frames = clientFrames
            if frames.count >= count { return frames }
            try? await Task.sleep(for: .milliseconds(20))
        }
        return clientFrames
    }

    // MARK: connections

    private func accept(_ connection: NWConnection) {
        let id = ObjectIdentifier(connection)
        connections[id] = connection
        buffers[id] = Data()
        connection.stateUpdateHandler = { [weak self] state in
            switch state {
            case .ready:
                self?.receive(connection)
            case .failed, .cancelled:
                self?.forget(connection)
            default:
                break
            }
        }
        connection.start(queue: queue)
    }

    private func forget(_ connection: NWConnection) {
        let id = ObjectIdentifier(connection)
        connections[id] = nil
        buffers[id] = nil
        upgraded.remove(id)
        partial[id] = nil
        // an ObjectIdentifier is an address: a reconnect may land on the same one, and must get its hello
        helloSent.remove(id)
    }

    private func receive(_ connection: NWConnection) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 1 << 16) { [weak self] data, _, isComplete, error in
            guard let self else { return }
            let id = ObjectIdentifier(connection)
            guard self.connections[id] != nil else { return }
            if let data, !data.isEmpty {
                self.buffers[id, default: Data()].append(data)
            }
            if isComplete || error != nil {
                connection.cancel()
                return
            }
            self.process(connection)
            if self.connections[id] != nil {
                self.receive(connection)
            }
        }
    }

    private func process(_ connection: NWConnection) {
        if upgraded.contains(ObjectIdentifier(connection)) {
            processFrames(connection)
        } else {
            processHTTP(connection)
        }
    }

}

// MARK: - the protocol, on the queue

extension FakeGateway {
    private func processHTTP(_ connection: NWConnection) {
        let id = ObjectIdentifier(connection)
        guard var buffer = buffers[id], let range = buffer.range(of: Data("\r\n\r\n".utf8)) else { return }
        let head = String(decoding: buffer.subdata(in: buffer.startIndex..<range.lowerBound), as: UTF8.self)
        buffer.removeSubrange(buffer.startIndex..<range.upperBound)
        buffers[id] = buffer

        let lines = head.components(separatedBy: "\r\n")
        let requestLine = (lines.first ?? "").components(separatedBy: " ")
        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            guard let colon = line.firstIndex(of: ":") else { continue }
            headers[line[..<colon].lowercased()] = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
        }
        let request = HTTPRequest(method: requestLine.first ?? "", path: requestLine.count > 1 ? requestLine[1] : "", headers: headers)
        requestsValue.append(request)

        if request.path.hasPrefix("/challenge") {
            let delay = script.challengeDelay
            queue.asyncAfter(deadline: .now() + delay) { [weak self] in
                guard let self, self.connections[id] != nil else { return }
                self.respond(connection, status: self.script.challengeStatus, contentType: "application/json", body: self.script.challengeBody)
            }
        } else if request.path == "/health", let health = script.health {
            respond(connection, status: 200, contentType: "application/json", body: health)
        } else if request.path.hasPrefix("/v1/pair") {
            if let answer = script.pairResponse {
                respond(connection, status: answer.status, contentType: "application/json", body: answer.body)
            } else {
                respond(connection, status: 404, contentType: "text/plain", body: "not found")
            }
        } else if request.path.hasPrefix("/ws") {
            if let status = script.upgradeStatus {
                respond(connection, status: status, contentType: "text/plain", body: "refused")
            } else if let key = headers["sec-websocket-key"] {
                upgrade(connection, key: key)
            } else {
                respond(connection, status: 400, contentType: "text/plain", body: "not a websocket request")
            }
        } else {
            respond(connection, status: 404, contentType: "text/plain", body: "not found")
        }
    }

    private func respond(_ connection: NWConnection, status: Int, contentType: String, body: String) {
        let reason = HTTPURLResponse.localizedString(forStatusCode: status)
        let head = "HTTP/1.1 \(status) \(reason)\r\nContent-Type: \(contentType)\r\nContent-Length: \(body.utf8.count)\r\nConnection: close\r\n\r\n"
        connection.send(content: Data((head + body).utf8), completion: .contentProcessed { _ in
            connection.cancel()
        })
    }

    private func upgrade(_ connection: NWConnection, key: String) {
        let id = ObjectIdentifier(connection)
        let digest = Insecure.SHA1.hash(data: Data((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").utf8))
        let accept = script.corruptAccept ? Data(repeating: 0xAA, count: 20).base64EncodedString() : Data(digest).base64EncodedString()
        let head = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: \(accept)\r\n\r\n"
        upgraded.insert(id)
        connection.send(content: Data(head.utf8), completion: .contentProcessed { [weak self] _ in
            self?.flushPending(connection)
        })
    }

    private func flushPending(_ connection: NWConnection) {
        let id = ObjectIdentifier(connection)
        var steps = pending
        pending.removeAll()
        if !helloSent.contains(id) {
            helloSent.insert(id)
            steps = script.hello + steps
        }
        for step in steps where connections[id] != nil {
            perform(step, on: connection)
        }
    }

    private func perform(_ step: Step, on connection: NWConnection) {
        switch step {
        case .text(let text):
            sendFrame(connection, opcode: 0x1, payload: Data(text.utf8))
        case .gzip(let text):
            sendFrame(connection, opcode: 0x2, payload: WsCompression.gzip(text) ?? Data())
        case .binary(let data):
            sendFrame(connection, opcode: 0x2, payload: data)
        case .drop:
            connection.cancel()
        case .close(let code, let reason):
            var payload = Data([UInt8(code >> 8), UInt8(code & 0xFF)])
            payload.append(Data(reason.utf8))
            // A close frame opens a handshake: the client answers with its own close frame (handle(_:on:), 0x8), and
            // that ends the connection. Cancelling right after the send, as this step did, could reset the socket
            // before a slow client had read the frame, and the client then reported the connection lost instead of
            // the close (GitHub's runner: all four codes at once).
            sendFrame(connection, opcode: 0x8, payload: payload)
        }
    }

    /// What the gateway wrote to its clients, in order (text frames as their text).
    var sentFrames: [String] {
        queue.sync { sentFramesValue }
    }

    /// A server event in mid-session, to every live connection: a turn another device started (F-B).
    func push(_ text: String) {
        queue.async {
            for connection in self.connections.values {
                self.sendFrame(connection, opcode: 0x1, payload: Data(text.utf8))
            }
        }
    }

    private func sendFrame(_ connection: NWConnection, opcode: UInt8, payload: Data, then: (@Sendable () -> Void)? = nil) {
        if opcode == 0x1, let text = String(data: payload, encoding: .utf8) {
            sentFramesValue.append("\(ObjectIdentifier(connection))-\(text.prefix(60))")
        }
        var frame = Data([0x80 | opcode])
        let length = payload.count
        if length < 126 {
            frame.append(UInt8(length))
        } else if length <= 0xFFFF {
            frame.append(contentsOf: [126, UInt8(length >> 8), UInt8(length & 0xFF)])
        } else {
            frame.append(127)
            for shift in stride(from: 56, through: 0, by: -8) {
                frame.append(UInt8((length >> shift) & 0xFF))
            }
        }
        frame.append(payload)
        connection.send(content: frame, completion: .contentProcessed { _ in then?() })
    }

    // MARK: websocket frames from the client (masked)

    private func processFrames(_ connection: NWConnection) {
        let id = ObjectIdentifier(connection)
        while let buffer = buffers[id], let (frame, rest) = Self.takeFrame(from: buffer) {
            buffers[id] = rest
            handle(frame, on: connection)
        }
    }

    private static func takeFrame(from buffer: Data) -> (Frame, Data)? {
        guard buffer.count >= 2 else { return nil }
        let head = [UInt8](buffer.prefix(14))
        let fin = head[0] & 0x80 != 0
        let opcode = head[0] & 0x0F
        let masked = head[1] & 0x80 != 0
        var length = Int(head[1] & 0x7F)
        var offset = 2
        if length == 126 {
            guard head.count >= 4 else { return nil }
            length = Int(head[2]) << 8 | Int(head[3])
            offset = 4
        } else if length == 127 {
            guard head.count >= 10 else { return nil }
            length = 0
            for byte in head[2..<10] {
                length = length << 8 | Int(byte)
            }
            offset = 10
        }
        let maskLength = masked ? 4 : 0
        guard buffer.count >= offset + maskLength + length else { return nil }
        let maskStart = buffer.index(buffer.startIndex, offsetBy: offset)
        let start = buffer.index(maskStart, offsetBy: maskLength)
        let end = buffer.index(start, offsetBy: length)
        var payload = buffer.subdata(in: start..<end)
        if masked {
            let mask = [UInt8](buffer.subdata(in: maskStart..<start))
            for (position, index) in payload.indices.enumerated() {
                payload[index] ^= mask[position % 4]
            }
        }
        return (Frame(fin: fin, opcode: opcode, payload: payload), buffer.subdata(in: end..<buffer.endIndex))
    }

    private func handle(_ frame: Frame, on connection: NWConnection) {
        let id = ObjectIdentifier(connection)
        switch frame.opcode {
        case 0x0:
            partial[id, default: Data()].append(frame.payload)
            if frame.fin, let whole = partial[id] {
                partial[id] = nil
                deliver(whole, on: connection)
            }
        case 0x1, 0x2:
            if frame.fin {
                deliver(frame.payload, on: connection)
            } else {
                partial[id] = frame.payload
            }
        case 0x8:
            closeFramesValue += 1
            guard closeFramesValue == 1 || !script.closeLingers else { return }
            let lingers = script.closeLingers
            sendFrame(connection, opcode: 0x8, payload: frame.payload) {
                if !lingers { connection.cancel() }
            }
        case 0x9:
            pingsReceivedValue += 1
            if script.answersPings {
                sendFrame(connection, opcode: 0xA, payload: frame.payload)
            }
        default:
            break
        }
    }

    private func deliver(_ payload: Data, on connection: NWConnection) {
        let text: String
        if WsCompression.isGzip(payload) {
            guard let inflated = WsCompression.gunzip(payload) else { return }
            text = inflated
        } else {
            text = String(decoding: payload, as: UTF8.self)
        }
        clientFramesValue.append(text)

        // the two calls the gateway answers by itself
        guard let json = JSONValue.parseLenient(text), let method = json["method"]?.stringValue else { return }
        let reply: JSONValue
        switch method {
        case "ping" where script.answersRpcPings:
            reply = ["jsonrpc": "2.0", "id": json["id"] ?? .null, "result": ["pong": true]]
        case "client.capabilities":
            reply = ["jsonrpc": "2.0", "id": json["id"] ?? .null, "result": JSONValue.parseLenient(script.capabilitiesResult) ?? [:]]
        default:
            if let failure = script.rpcError?(method, json["params"] ?? [:]) {
                var error: JSONValue = ["code": .int(Int64(failure.code)), "message": .string(failure.message)]
                if let data = script.rpcErrorData?(method, json["params"] ?? [:]) { error["data"] = data }
                reply = ["jsonrpc": "2.0", "id": json["id"] ?? .null, "error": error]
            } else {
                guard let handler = script.rpcHandler, let result = handler(method, json["params"] ?? [:]) else { return }
                reply = ["jsonrpc": "2.0", "id": json["id"] ?? .null, "result": result]
            }
        }
        sendFrame(connection, opcode: 0x1, payload: Data(reply.text.utf8))
    }
}
