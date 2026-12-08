import Foundation

/// What the socket hands the connection owner (Android's `GatewayTransport`): it came up, it dropped (with the
/// peer's code when the peer closed), a frame arrived as text, or it failed and why.
public enum TransportEvent: Sendable, Hashable {
    case connected
    case disconnected(reason: String?, code: Int?)
    case frame(text: String)
    case failure(TransportFailure)
}

public protocol GatewayTransport: Sendable {
    var events: AsyncStream<TransportEvent> { get }
    func connect() async
    func disconnect() async
    /// `false` when the socket is not open; a frame that is 1024 bytes or more goes gzipped.
    func send(text: String) async -> Bool
}

/// The chat transport (Android's `OkHttpTransport`): `GET /challenge`, the signed `/ws` upgrade with
/// `X-Karga-*` headers and `X-Karga-Compress: gzip1`, then frames in and out, a WebSocket ping every 20 s,
/// and every way it can end reported as a `TransportEvent` for the owner to classify.
///
/// One connection per attempt. A challenge that answers after `disconnect()` opens nothing: the attempt that
/// asked for it owns the socket it opens (the bug Android 0.1.3 fixed, a second connection beside the first).
public actor WebSocketTransport: GatewayTransport {
    public struct Options: Sendable, Hashable {
        public var handshakeTimeout: TimeInterval = 15
        /// A WebSocket ping every so often; no pong by the next tick is a dead path (FX1-1).
        public var pingInterval: TimeInterval = 20
        public var offerCompression = true

        public init() {}
    }

    public nonisolated let events: AsyncStream<TransportEvent>
    private let continuation: AsyncStream<TransportEvent>.Continuation

    private let server: ServerAddress
    private let key: any DeviceKeySigner
    private let fetcher: any ChallengeFetcher
    private let options: Options

    private var generation = 0
    private var socket: WebSocketConnection?
    private var pingTask: Task<Void, Never>?
    private var closedByUs = false

    public init(server: ServerAddress, key: any DeviceKeySigner, fetcher: any ChallengeFetcher, options: Options = Options()) {
        let (stream, continuation) = AsyncStream.makeStream(of: TransportEvent.self, bufferingPolicy: .unbounded)
        events = stream
        self.continuation = continuation
        self.server = server
        self.key = key
        self.fetcher = fetcher
        self.options = options
    }

    public func connect() async {
        generation += 1
        let attempt = generation
        closedByUs = false

        guard let challengeURL = SidecarHandshake.challengeURL(for: server), let webSocketURL = SidecarHandshake.webSocketURL(for: server) else {
            emit(.failure(.socket(detail: "no server address")))
            return
        }

        let nonce: String
        do {
            nonce = try SidecarHandshake.parseNonce(try await fetcher.fetch(url: challengeURL))
        } catch let error as HandshakeError {
            if attempt == generation { emit(.failure(.handshake(error))) }
            return
        } catch {
            if attempt == generation { emit(.failure(.socket(detail: (error as? TransportFailure)?.logDescription ?? "challenge fetch failed"))) }
            return
        }
        guard attempt == generation else { return }

        let headers: [String: String]
        do {
            headers = try SidecarHandshake.headers(key: key, nonce: nonce)
        } catch {
            emit(.failure(.deviceKeyUnavailable))
            return
        }
        var upgradeHeaders = headers
        if options.offerCompression {
            upgradeHeaders[WsCompression.header] = WsCompression.gzip1
        }

        let connection: WebSocketConnection
        do {
            connection = try WebSocketConnection(url: webSocketURL, headers: upgradeHeaders)
        } catch {
            emit(.failure(.socket(detail: "not a websocket address")))
            return
        }

        let status: Int
        do {
            status = try await connection.open(handshakeTimeout: options.handshakeTimeout)
        } catch let error as WebSocketConnection.SocketError {
            guard attempt == generation else { connection.cancel(); return }
            emit(.failure(.socket(detail: error.errorDescription ?? "socket failure")))
            return
        } catch {
            guard attempt == generation else { connection.cancel(); return }
            emit(.failure(.socket(detail: "socket failure")))
            return
        }
        guard attempt == generation else {
            await connection.close()
            return
        }
        guard status == 101 else {
            await connection.close()
            emit(.failure(.upgradeFailed(status: status)))
            return
        }

        socket = connection
        emit(.connected)
        startPingLoop(connection, attempt: attempt)
        await readLoop(connection, attempt: attempt)
    }

    private func readLoop(_ connection: WebSocketConnection, attempt: Int) async {
        while attempt == generation {
            let message: WebSocketConnection.Message
            do {
                message = try await connection.receive()
            } catch let error as WebSocketConnection.SocketError {
                guard attempt == generation, !closedByUs else { return }
                if let code = error.closeCode {
                    if case .closed(_, let reason) = error {
                        emit(.disconnected(reason: reason.isEmpty ? nil : reason, code: Int(code)))
                    }
                } else {
                    emit(.failure(.socket(detail: error.errorDescription ?? "socket failure")))
                }
                return
            } catch {
                guard attempt == generation, !closedByUs else { return }
                emit(.failure(.socket(detail: "socket failure")))
                return
            }
            switch message {
            case .text(let text):
                emit(.frame(text: text))
            case .binary(let data):
                // on a negotiated leg the gateway sends large frames gzipped, marked by the magic; anything
                // else binary stays what it was, which is to say nothing the chat reads (X1-C)
                guard WsCompression.isGzip(data) else { continue }
                guard let text = WsCompression.gunzip(data) else {
                    closedByUs = true
                    connection.cancel()
                    emit(.failure(.socket(detail: "a compressed frame did not inflate")))
                    return
                }
                emit(.frame(text: text))
            }
        }
    }

    private var lastPingSent: Date?

    private func startPingLoop(_ connection: WebSocketConnection, attempt: Int) {
        pingTask?.cancel()
        lastPingSent = nil
        let interval = options.pingInterval
        pingTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(interval))
                guard let self, !Task.isCancelled else { return }
                await self.pingOnce(connection, attempt: attempt)
            }
        }
    }

    private func pingOnce(_ connection: WebSocketConnection, attempt: Int) async {
        guard attempt == generation, !closedByUs else { return }
        if let sent = lastPingSent, connection.lastPongAt().map({ $0 >= sent }) != true {
            // the path is dead: the previous ping was not answered (FX1-1)
            closedByUs = true
            connection.cancel()
            emit(.failure(.socket(detail: "pong timeout")))
            return
        }
        do {
            try await connection.sendPing()
            lastPingSent = Date()
        } catch {
            // the read loop reports it
        }
    }

    public func disconnect() async {
        generation += 1
        closedByUs = true
        pingTask?.cancel()
        pingTask = nil
        if let socket {
            self.socket = nil
            await socket.close()
        }
    }

    public func send(text: String) async -> Bool {
        guard let socket, !closedByUs else { return false }
        do {
            if WsCompression.worthCompressing(text), let gzipped = WsCompression.gzip(text) {
                try await socket.send(binary: gzipped)
            } else {
                try await socket.send(text: text)
            }
            return true
        } catch {
            return false
        }
    }

    private func emit(_ event: TransportEvent) {
        continuation.yield(event)
    }
}
