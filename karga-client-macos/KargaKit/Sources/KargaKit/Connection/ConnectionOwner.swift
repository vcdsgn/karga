import Foundation
import OSLog

/// The one owner of the chat connection (Android's `ConnectionOwner` + `GatewayClient`): one client per app,
/// never one per window; a generation that makes a superseded attempt's late events vanish; backoff between
/// retries; the `gateway.ready` → `client.capabilities` sequence every socket starts with; a heartbeat; and
/// the sleep, wake and network-change entry points the app wires to NSWorkspace and NWPathMonitor.
///
/// The owner runs one loop per generation. Anything that ends a socket (the peer's close code, a failure, a
/// dead heartbeat, no ready in time) becomes a verdict, and the verdict says: halt and show the state, retry
/// at once, or retry with backoff.
public actor ConnectionOwner {
    public struct Config: Sendable, Hashable {
        public var heartbeatInterval: TimeInterval = 15
        public var backgroundHeartbeatInterval: TimeInterval = 60
        public var backgroundBackoffCap: TimeInterval = 120
        public var pongTimeout: TimeInterval = 60
        public var rpcTimeout: TimeInterval = 30
        public var readyTimeout: TimeInterval = 20
        public var maxMissedPings = 2

        public init() {}
    }

    public enum State: Sendable, Hashable {
        case idle
        case connecting(attempt: Int)
        case connected(replayEpoch: String?)
        case halted(detail: String)
    }

    public struct Status: Sendable, Hashable {
        public let state: State
        public let generation: Int
        public let at: Date
        /// Why the owner is retrying, or why it halted: the close code, the failure, the dead heartbeat.
        public let detail: String?
        /// The same in one word for the window; `nil` while nothing has gone wrong.
        public let trouble: ConnectionTrouble?
    }

    /// What `serve` did, Android's outcomes.
    public enum Outcome: Sendable, Hashable {
        case kept, started, replaced, parked, nothing
    }

    public enum OwnerError: Error, Sendable, Hashable, LocalizedError {
        case notConnected
        /// The socket went while the call was on the wire: whether the gateway received it is unknown.
        case connectionLost
        case timeout
        case rpc(RpcError)
        case parked

        public var errorDescription: String? {
            switch self {
            case .notConnected: "not connected"
            case .connectionLost: "the connection was lost before the answer"
            case .timeout: "the gateway did not answer in time"
            case .rpc(let error): error.message
            case .parked: "the connection is parked"
            }
        }
    }

    public typealias TransportFactory = @Sendable (ServerAddress) -> any GatewayTransport

    public nonisolated let statuses: AsyncStream<Status>
    public nonisolated let incoming: AsyncStream<GatewayFrame>
    private let statusContinuation: AsyncStream<Status>.Continuation
    private let incomingContinuation: AsyncStream<GatewayFrame>.Continuation

    private let key: any DeviceKeySigner
    private let fetcher: any ChallengeFetcher
    private let factory: TransportFactory
    private let config: Config
    private var backoff: BackoffPolicy
    private(set) var server: ServerAddress?

    private var generation = 0
    private var runTask: Task<Void, Never>?
    /// Whether the gateway of this connection speaks Hermes 1.0's wire (`gateway.ready`'s own word).
    public private(set) var isSessionAuthority = false
    private var transport: (any GatewayTransport)?
    private var heartbeatTask: Task<Void, Never>?
    private var readyTask: Task<Void, Never>?
    private var state: State = .idle
    private var lastDetail: String?
    private var trouble: ConnectionTrouble?
    /// The trouble of the last status given out.
    private var told: ConnectionTrouble?
    /// The wait before the next try, which "Try again" cuts short.
    private var pause: Task<Void, Never>?
    private var parked = false
    private var waitingForNetwork = false
    private var background = false
    private var socketUp = false
    private var attempt = 1
    private var nextID: Int64 = 1
    private static let log = Logger(subsystem: Bundle.main.bundleIdentifier ?? "com.karga.macos", category: "karga.rpc")
    private var pending: [RPCID: PendingCall] = [:]

    private struct PendingCall {
        let continuation: CheckedContinuation<JSONValue, any Error>
        let timeoutTask: Task<Void, Never>
    }

    public init(key: any DeviceKeySigner, fetcher: any ChallengeFetcher, factory: @escaping TransportFactory,
                config: Config = Config(), backoff: BackoffPolicy = BackoffPolicy()) {
        let (statusStream, statusContinuation) = AsyncStream.makeStream(of: Status.self, bufferingPolicy: .bufferingNewest(8))
        let (incomingStream, incomingContinuation) = AsyncStream.makeStream(of: GatewayFrame.self, bufferingPolicy: .unbounded)
        statuses = statusStream
        incoming = incomingStream
        self.statusContinuation = statusContinuation
        self.incomingContinuation = incomingContinuation
        self.key = key
        self.fetcher = fetcher
        self.factory = factory
        self.config = config
        self.backoff = backoff
    }

    public var currentState: State {
        state
    }

    public var currentGeneration: Int {
        generation
    }

    // MARK: serving

    /// Serves this server: the first call starts, the same server again is kept, another server replaces.
    /// Never a second connection beside the first (the bug Android 0.1.3 fixed).
    public func serve(_ server: ServerAddress) async -> Outcome {
        guard !parked else { return .parked }
        if waitingForNetwork {
            // remembered, started by the returning path (`networkChanged`)
            await retire()
            self.server = server
            return .nothing
        }
        if let current = self.server {
            if current == server {
                guard runTask == nil, !waitingForNetwork else { return .kept }
                startLoop()
                return .started
            }
            await retire()
            self.server = server
            startLoop()
            return .replaced
        }
        self.server = server
        startLoop()
        return .started
    }

    /// Closes the connection and stops retrying until `wake`.
    @discardableResult
    public func park() async -> Outcome {
        guard runTask != nil else {
            parked = true
            return .nothing
        }
        await retire()
        parked = true
        return .parked
    }

    /// The Mac woke, or the owner was parked and is wanted again.
    public func wake() async {
        parked = false
        waitingForNetwork = false
        guard server != nil, runTask == nil else { return }
        startLoop()
    }

    /// "Try again": at once, whatever the wait had left; a halted connection starts over.
    public func tryAgain() async {
        guard server != nil, !parked, !waitingForNetwork, !socketUp else { return }
        if runTask == nil {
            attempt = 1
            startLoop()
        } else {
            attempt = 1
            pause?.cancel()
        }
    }

    /// The Mac is going to sleep: close the socket now, so the server sees a clean close, and wait for wake.
    public func sleep() async {
        parked = true
        await retire()
    }

    /// A change of the default path (NWPathMonitor): a lost path parks the loop without marking the owner
    /// parked, a returning path starts it.
    public func networkChanged(satisfied: Bool) async {
        if satisfied {
            guard waitingForNetwork else { return }
            waitingForNetwork = false
            trouble = nil
            if server != nil, runTask == nil, !parked {
                startLoop()
            }
        } else {
            waitingForNetwork = true
            trouble = .offline
            await retire()
        }
    }

    /// Fewer heartbeats and a higher backoff cap while the app shows no window (the menu-bar presence).
    public func setBackground(_ background: Bool) {
        self.background = background
    }

    // MARK: calls

    /// A call on the open socket, answered by the response with the same id, or `nil` after `timeout`.
    public func call(_ method: String, params: JSONValue? = nil, timeout: TimeInterval? = nil) async throws -> JSONValue {
        // method, duration and outcome only, never a payload (M1.8: the round trip's timings come from the log)
        let started = Date()
        do {
            let result = try await send(method: method, params: params, timeout: timeout)
            Self.log.notice("rpc \(method, privacy: .public) · \(Self.millis(since: started), privacy: .public) ms · ok")
            return result
        } catch {
            Self.log.notice("rpc \(method, privacy: .public) · \(Self.millis(since: started), privacy: .public) ms · failed")
            throw error
        }
    }

    private static func millis(since started: Date) -> Int {
        Int(Date().timeIntervalSince(started) * 1000)
    }

    private func send(method: String, params: JSONValue?, timeout: TimeInterval?) async throws -> JSONValue {
        guard let transport, socketUp, !parked else { throw OwnerError.notConnected }
        let id = nextID
        nextID += 1
        let text = GatewayWire.request(id: id, method: method, params: params)
        guard await transport.send(text: text) else { throw OwnerError.notConnected }
        return try await withCheckedThrowingContinuation { continuation in
            let limit = timeout ?? config.rpcTimeout
            let timeoutTask = Task { [weak self] in
                try? await Task.sleep(for: .seconds(limit))
                await self?.timedOut(RPCID.int(id))
            }
            pending[RPCID.int(id)] = PendingCall(continuation: continuation, timeoutTask: timeoutTask)
        }
    }

    /// The answer to a server request: a response frame carrying the `srq-` id.
    public func respond(srqID: String, result: JSONValue) async throws {
        guard let transport, socketUp else { throw OwnerError.notConnected }
        let text = GatewayWire.response(id: .string(srqID), result: result)
        guard await transport.send(text: text) else { throw OwnerError.notConnected }
    }

    /// Refuses a server request this build cannot serve (JSON-RPC "method not found", as Android).
    public func refuse(srqID: String, message: String) async throws {
        guard let transport, socketUp else { throw OwnerError.notConnected }
        let text = GatewayWire.responseError(id: .string(srqID), code: -32601, message: message)
        guard await transport.send(text: text) else { throw OwnerError.notConnected }
    }

    // MARK: the loop

    private static func describe(_ seconds: TimeInterval) -> String {
        seconds >= 1 ? "\(Int(seconds)) s" : "\(Int(seconds * 1000)) ms"
    }

    private func startLoop() {
        let mine = generation
        let task = Task { await self.runLoop(mine) }
        runTask = task
    }

    private func retire() async {
        generation += 1
        runTask?.cancel()
        runTask = nil
        heartbeatTask?.cancel()
        heartbeatTask = nil
        readyTask?.cancel()
        readyTask = nil
        socketUp = false
        attempt = 1
        failAllPending(OwnerError.notConnected)
        if let transport {
            self.transport = nil
            await transport.disconnect()
        }
        lastDetail = nil
        setState(.idle)
    }

    private func runLoop(_ mine: Int) async {
        defer {
            if generation == mine {
                runTask = nil
            }
        }
        while !Task.isCancelled, generation == mine, let server {
            if state != .connecting(attempt: attempt) || told != trouble {
                setState(.connecting(attempt: attempt))
            }
            let transport = factory(server)
            self.transport = transport
            let connecting = Task { await transport.connect() }
            let verdict = await consume(transport, mine)
            heartbeatTask?.cancel()
            heartbeatTask = nil
            readyTask?.cancel()
            readyTask = nil
            socketUp = false
            failAllPending(OwnerError.connectionLost)
            _ = await connecting.value
            guard !Task.isCancelled, generation == mine else { return }
            switch verdict {
            case .none:
                return
            case .halt(let detail):
                setState(.halted(detail: detail), detail: detail)
                return
            case .retryNow(let detail):
                lastDetail = detail
                attempt = 1
            case .retryBackoff(let wasConnected, let detail):
                lastDetail = detail
                let delay = backoff.next(attempt: wasConnected ? 1 : attempt, max: background ? config.backgroundBackoffCap : nil)
                attempt = wasConnected ? 2 : attempt + 1
                await rest(delay)
            }
        }
    }

    private func rest(_ delay: TimeInterval) async {
        let pause = Task { _ = try? await Task.sleep(for: .seconds(delay)) }
        self.pause = pause
        await withTaskCancellationHandler { await pause.value } onCancel: { pause.cancel() }
    }

}

// MARK: - the connection sequence

extension ConnectionOwner {
    private enum Verdict {
        case none
        case halt(String)
        case retryNow(String)
        case retryBackoff(wasConnected: Bool, detail: String)
    }

    /// Handles the transport's events until the socket ends; then the verdict.
    private func consume(_ transport: any GatewayTransport, _ mine: Int) async -> Verdict {
        var wasConnected = false
        for await event in transport.events {
            guard generation == mine else { return .none }
            switch event {
            case .connected:
                socketUp = true
                armReadyTimeout()
            case .frame(let text):
                if let frame = try? GatewayWire.decode(text) {
                    wasConnected = handle(frame) || wasConnected
                }
            case .disconnected(let reason, let code):
                socketUp = false
                return verdict(CloseCodes.onClosed(code: code ?? 1006, reason: reason ?? ""), wasConnected: wasConnected)
            case .failure(let failure):
                socketUp = false
                return verdict(CloseCodes.onFailure(failure), wasConnected: wasConnected)
            }
        }
        return .none
    }

    private func verdict(_ verdict: CloseCodes.Verdict, wasConnected: Bool) -> Verdict {
        trouble = verdict.trouble
        return switch verdict.action {
        case .halt: .halt(verdict.detail)
        // at once after a connection that worked; a server whose Hermes stays down is not asked without a pause
        case .retryNow: wasConnected ? .retryNow(verdict.detail) : .retryBackoff(wasConnected: false, detail: verdict.detail)
        case .retryBackoff: .retryBackoff(wasConnected: wasConnected, detail: verdict.detail)
        }
    }

    /// A frame from the gateway. Returns whether the connection reached `connected`.
    @discardableResult
    private func handle(_ frame: GatewayFrame) -> Bool {
        switch frame {
        case .response(let response):
            resolve(response)
        case .event(let event) where event.params.type == GatewayEvents.gatewayReady:
            ready(event)
            return true
        case .event, .serverRequest:
            incomingContinuation.yield(frame)
        }
        return false
    }

    private func ready(_ event: RpcEvent) {
        readyTask?.cancel()
        readyTask = nil
        let payload = try? event.params.payload(as: GatewayReadyPayload.self)
        let epoch = payload?.replayEpoch
        isSessionAuthority = payload?.sessionAuthority ?? false
        Task { await self.finishConnect(replayEpoch: epoch) }
    }

    /// After `gateway.ready`, `client.capabilities` with `server_requests: true` goes first: without it the
    /// gateway never writes a prompt (M0, F-A). Only then is the connection `connected`.
    private func finishConnect(replayEpoch: String?) async {
        guard socketUp else { return }
        do {
            _ = try await call(GatewayMethods.clientCapabilities, params: JSONValue.encoding(ClientCapabilitiesParams()), timeout: config.readyTimeout)
        } catch {
            await connectionIsDead("client.capabilities failed: \(error)")
            return
        }
        attempt = 1
        lastDetail = nil
        trouble = nil
        setState(.connected(replayEpoch: replayEpoch))
        startHeartbeat()
    }

    private func armReadyTimeout() {
        readyTask?.cancel()
        let limit = config.readyTimeout
        readyTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(limit))
            guard !Task.isCancelled else { return }
            await self?.connectionIsDead("no gateway.ready within \(Self.describe(limit))")
        }
    }

    private func startHeartbeat() {
        heartbeatTask?.cancel()
        heartbeatTask = Task { await self.heartbeatLoop() }
    }

    /// A `ping` every interval; a ping not answered within the pong timeout is missed; two misses in a row
    /// and the path is dead (Android's defaults).
    private func heartbeatLoop() async {
        var missed = 0
        while !Task.isCancelled {
            let interval = background ? config.backgroundHeartbeatInterval : config.heartbeatInterval
            try? await Task.sleep(for: .seconds(interval))
            guard !Task.isCancelled, socketUp else { return }
            do {
                _ = try await call(GatewayMethods.ping, timeout: config.pongTimeout)
                missed = 0
            } catch {
                missed += 1
                if missed >= config.maxMissedPings {
                    await connectionIsDead("\(missed) pings unanswered")
                    return
                }
            }
        }
    }

    /// The socket is not usable although it did not end by itself: drop it and retry with backoff.
    private func connectionIsDead(_ detail: String) async {
        guard socketUp else { return }
        let mine = generation
        generation += 1
        runTask?.cancel()
        runTask = nil
        heartbeatTask?.cancel()
        heartbeatTask = nil
        readyTask?.cancel()
        readyTask = nil
        socketUp = false
        failAllPending(OwnerError.connectionLost)
        if let transport {
            self.transport = nil
            await transport.disconnect()
        }
        let delay = backoff.next(attempt: attempt)
        attempt += 1
        lastDetail = detail
        trouble = .unreachable
        setState(.connecting(attempt: attempt), detail: detail)
        try? await Task.sleep(for: .seconds(delay))
        guard generation == mine + 1, runTask == nil, !parked else { return }
        startLoop()
    }

    private func setState(_ newState: State, detail: String? = nil) {
        state = newState
        told = trouble
        statusContinuation.yield(Status(state: newState, generation: generation, at: Date(), detail: detail ?? lastDetail, trouble: trouble))
    }
}

// MARK: - pending calls

extension ConnectionOwner {
    private func resolve(_ response: RpcResponse) {
        guard let call = pending.removeValue(forKey: response.id) else {
            incomingContinuation.yield(.response(response))
            return
        }
        call.timeoutTask.cancel()
        if let error = response.error {
            call.continuation.resume(throwing: OwnerError.rpc(error))
        } else if let result = response.result {
            call.continuation.resume(returning: result)
        } else {
            call.continuation.resume(throwing: OwnerError.rpc(RpcError(code: RpcError.malformedResult, message: "response without result or error")))
        }
    }

    private func timedOut(_ id: RPCID) {
        guard let call = pending.removeValue(forKey: id) else { return }
        call.timeoutTask.cancel()
        call.continuation.resume(throwing: OwnerError.timeout)
    }

    private func failAllPending(_ error: OwnerError) {
        let calls = pending
        pending.removeAll()
        for call in calls.values {
            call.timeoutTask.cancel()
            call.continuation.resume(throwing: error)
        }
    }
}
