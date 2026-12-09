import CryptoKit
import Foundation
import Testing

@testable import KargaKit

/// The connection owner against the in-process fake gateway: one connection per owner, never a second beside
/// the first; a superseded attempt's late events dropped; the verdicts in action (halt, retry at once, retry
/// with backoff); the ready and heartbeat timeouts; sleep, wake and a returning path; calls answered and
/// timed out; server requests forwarded.
struct ConnectionOwnerTests {
    private static let ready = #"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"fixture-epoch-a","heartbeat":true,"change_events":true}}}"#

    private static func tinyConfig() -> ConnectionOwner.Config {
        var config = ConnectionOwner.Config()
        config.heartbeatInterval = 0.2
        config.backgroundHeartbeatInterval = 0.4
        config.pongTimeout = 0.5
        config.rpcTimeout = 1
        config.readyTimeout = 0.6
        config.maxMissedPings = 2
        return config
    }

    private func makeOwner(_ gateway: FakeGateway, config: ConnectionOwner.Config = Self.tinyConfig(), backoff: BackoffPolicy = BackoffPolicy(jitterRatio: 0)) throws
        -> (ConnectionOwner, StreamTap<ConnectionOwner.Status>, StreamTap<GatewayFrame>) {
        let key = try SoftwareDeviceKey(rawRepresentation: Fixtures.sha256("karga-chat-fixture-v1 device"))
        let owner = ConnectionOwner(key: key, fetcher: URLSessionChallengeFetcher(), factory: { server in
            WebSocketTransport(server: server, key: key, fetcher: URLSessionChallengeFetcher())
        }, config: config, backoff: backoff)
        return (owner, StreamTap(owner.statuses), StreamTap(owner.incoming))
    }

    private func gateway(hello: [FakeGateway.Step] = [.text(ConnectionOwnerTests.ready)]) -> FakeGateway {
        let gateway = FakeGateway()
        gateway.script.hello = hello
        return gateway
    }

    private func isConnected(_ status: ConnectionOwner.Status) -> Bool {
        if case .connected = status.state { return true }
        return false
    }

    private func upgradeCount(_ gateway: FakeGateway) -> Int {
        gateway.requests.map(\.path).filter { $0.hasPrefix("/ws") }.count
    }

    @Test
    func servingTheSameServerTwiceKeepsOneConnection() async throws {
        let gateway = gateway()
        try gateway.start()
        defer { gateway.stop() }
        let (owner, statuses, _) = try makeOwner(gateway)
        #expect(await owner.serve(gateway.address) == .started)
        let seen = await statuses.collect(until: isConnected)
        #expect(seen.last?.state == .connected(replayEpoch: "fixture-epoch-a"))
        if case .connecting(attempt: 1) = seen.first?.state {} else {
            Issue.record("the first state is connecting(attempt: 1): \(seen.first.map { "\($0.state)" } ?? "nothing")")
        }
        #expect(await owner.serve(gateway.address) == .kept)
        #expect(await owner.serve(gateway.address) == .kept)
        try await Task.sleep(for: .milliseconds(500))
        #expect(upgradeCount(gateway) == 1, "replace, never add")

        // F-A: client.capabilities with server_requests goes first, before anything else
        let frames = gateway.clientFrames
        let first = try #require(frames.first)
        #expect(JSONValue.parseLenient(first)?["method"]?.stringValue == GatewayMethods.clientCapabilities)
        #expect(JSONValue.parseLenient(first)?["params"]?["server_requests"] == .bool(true))
        await owner.park()
    }

    @Test
    func servingAnotherServerReplacesTheFirst() async throws {
        let first = gateway(hello: [.text(Self.ready), .text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"notice","payload":{"from":"first"}}}"#)])
        let second = gateway(hello: [.text(Self.ready), .text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"notice","payload":{"from":"second"}}}"#)])
        try first.start()
        try second.start()
        defer { first.stop(); second.stop() }
        let (owner, statuses, incoming) = try makeOwner(first)
        #expect(await owner.serve(first.address) == .started)
        _ = await statuses.collect(until: isConnected)
        #expect(await owner.serve(second.address) == .replaced)
        let seen = await statuses.collect(until: isConnected)
        #expect(seen.count == 3, "idle, then connecting and connected again: \(seen.map { "\($0.state)" })")
        #expect(seen.first?.state == .idle)
        let notices = await incoming.collect(count: 2)
        #expect(notices.count == 2, "one from each server, the first's never repeated: \(notices)")
        try await Task.sleep(for: .milliseconds(300))
        #expect(upgradeCount(first) == 1)
        #expect(upgradeCount(second) == 1)
        #expect(first.closeFramesReceived == 1, "the first socket was closed cleanly")
        await owner.park()
    }

    @Test
    func aHaltStopsRetrying() async throws {
        let gateway = gateway()
        gateway.script.upgradeStatus = 401
        try gateway.start()
        defer { gateway.stop() }
        let (owner, statuses, _) = try makeOwner(gateway)
        #expect(await owner.serve(gateway.address) == .started)
        let seen = await statuses.collect(until: { if case .halted = $0.state { return true }; return false })
        #expect(seen.last?.state == .halted(detail: "auth rejected (401)"))
        try await Task.sleep(for: .milliseconds(1500))
        #expect(upgradeCount(gateway) == 1, "no retry after a halt")
        #expect(await owner.currentState == .halted(detail: "auth rejected (401)"))
    }

    @Test
    func aLostConnectionIsRetriedWithBackoff() async throws {
        let gateway = gateway()
        try gateway.start()
        defer { gateway.stop() }
        let (owner, statuses, _) = try makeOwner(gateway)
        #expect(await owner.serve(gateway.address) == .started)
        _ = await statuses.collect(until: isConnected)
        let dropped = Date()
        gateway.enqueue([.drop])
        let seen = await statuses.collect(until: isConnected, timeout: 6)
        #expect(seen.count == 2, "connecting(attempt: 2) then connected: \(seen.map { "\($0.state)" })")
        if case .connecting(attempt: 2) = seen.first?.state {} else {
            Issue.record("the retry is attempt 2: \(seen.first.map { "\($0.state)" } ?? "nothing")")
        }
        let waited = Date().timeIntervalSince(dropped)
        #expect(waited >= 0.4 && waited <= 3, "half a second of backoff, unjittered: \(waited) s")
        #expect(upgradeCount(gateway) == 2)
        await owner.park()
    }

    @Test
    func noReadyInTimeReconnects() async throws {
        let gateway = gateway(hello: [])
        try gateway.start()
        defer { gateway.stop() }
        let (owner, _, _) = try makeOwner(gateway)
        #expect(await owner.serve(gateway.address) == .started)
        try await Task.sleep(for: .milliseconds(1800))
        #expect(upgradeCount(gateway) >= 2, "a socket without gateway.ready is dropped and retried")
        #expect(upgradeCount(gateway) <= 3)
        await owner.park()
    }

    /// The ping frames the gateway has received so far.
    private func pingFrames(_ gateway: FakeGateway) -> [String] {
        gateway.clientFrames.filter { JSONValue.parseLenient($0)?["method"]?.stringValue == GatewayMethods.ping }
    }

    /// Waited for until `atLeast` pings are there or `timeout` passes. A fixed sleep made this a timing flake: on a
    /// loaded machine the first ping of a 0.2 s heartbeat lands late, and three did not fit into 1.1 s.
    private func collectPings(_ gateway: FakeGateway, atLeast: Int, timeout: TimeInterval) async -> [String] {
        let deadline = Date().addingTimeInterval(timeout)
        var pings = pingFrames(gateway)
        while pings.count < atLeast, Date() < deadline {
            try? await Task.sleep(for: .milliseconds(20))
            pings = pingFrames(gateway)
        }
        return pings
    }

    @Test
    func theHeartbeatPingsAndASilentGatewayIsDropped() async throws {
        let live = gateway()
        try live.start()
        let silent = gateway()
        silent.script.answersRpcPings = false
        try silent.start()
        defer { live.stop(); silent.stop() }

        let (liveOwner, _, _) = try makeOwner(live)
        #expect(await liveOwner.serve(live.address) == .started)
        let pings = await collectPings(live, atLeast: 3, timeout: 3)
        #expect(pings.count >= 3, "a ping every interval: \(pings.count) within 3 s")
        #expect(upgradeCount(live) == 1, "and no reconnect on a live path")
        await liveOwner.park()

        let (silentOwner, statuses, _) = try makeOwner(silent)
        #expect(await silentOwner.serve(silent.address) == .started)
        _ = await statuses.collect(until: isConnected)
        let reconnectStarted = Date()
        let seen = await statuses.collect(until: isConnected, timeout: 6)
        let states = seen.map { "\($0.state) \($0.detail ?? "")" }
        #expect(seen.count == 2, "two missed pings, then a reconnect: \(states) after \(Date().timeIntervalSince(reconnectStarted)) s")
        let upgrades = upgradeCount(silent)
        let framesSent = silent.clientFrames.count
        #expect(upgrades == 2, "upgrades: \(upgrades); client frames: \(framesSent); states: \(seen.map { "\($0.state)" })")
        await silentOwner.park()
    }

    @Test
    func sleepClosesTheSocketAndWakeReconnects() async throws {
        let gateway = gateway()
        try gateway.start()
        defer { gateway.stop() }
        let (owner, statuses, _) = try makeOwner(gateway)
        #expect(await owner.serve(gateway.address) == .started)
        _ = await statuses.collect(until: isConnected)
        await owner.sleep()
        try await Task.sleep(for: .milliseconds(800))
        #expect(gateway.closeFramesReceived == 1, "the server saw a clean close")
        #expect(upgradeCount(gateway) == 1, "nothing retries while asleep")
        #expect(await owner.currentState == .idle)
        await owner.wake()
        _ = await statuses.collect(until: isConnected)
        #expect(upgradeCount(gateway) == 2)
        await owner.park()
    }

    @Test
    func aLostPathWaitsAndAReturningPathReconnects() async throws {
        let gateway = gateway()
        try gateway.start()
        defer { gateway.stop() }
        let (owner, statuses, _) = try makeOwner(gateway)
        #expect(await owner.serve(gateway.address) == .started)
        _ = await statuses.collect(until: isConnected)
        await owner.networkChanged(satisfied: false)
        try await Task.sleep(for: .milliseconds(800))
        #expect(upgradeCount(gateway) == 1, "no retries without a path")
        #expect(await owner.currentState == .idle)
        await owner.networkChanged(satisfied: true)
        _ = await statuses.collect(until: isConnected)
        #expect(upgradeCount(gateway) == 2)
        await owner.park()
    }

    @Test
    func aSupersededAttemptSuggestLateEventsAreDropped() async throws {
        // the first server's challenge is slow; the owner moves to the second server before it answers
        let slow = gateway(hello: [.text(Self.ready), .text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"notice","payload":{"from":"slow"}}}"#)])
        slow.script.challengeDelay = 0.5
        let quick = gateway(hello: [.text(Self.ready), .text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"notice","payload":{"from":"quick"}}}"#)])
        try slow.start()
        try quick.start()
        defer { slow.stop(); quick.stop() }
        let (owner, statuses, incoming) = try makeOwner(slow)
        #expect(await owner.serve(slow.address) == .started)
        #expect(await owner.serve(quick.address) == .replaced)
        _ = await statuses.collect(until: isConnected)
        try await Task.sleep(for: .milliseconds(1200))
        #expect(upgradeCount(slow) == 0, "the slow attempt's late challenge opened nothing")
        #expect(upgradeCount(quick) == 1)
        let notices = await incoming.collect(until: { _ in false }, timeout: 0.3)
        #expect(notices.count == 1, "only the quick server's frame: \(notices)")
        let reconnects = await statuses.collect(until: isConnected, timeout: 0.3)
        #expect(reconnects.isEmpty, "and no stale status arrived")
        await owner.park()
    }

    @Test
    func callsAreAnsweredTimedOutOrRefused() async throws {
        let gateway = gateway()
        try gateway.start()
        defer { gateway.stop() }
        let (owner, statuses, _) = try makeOwner(gateway)
        #expect(await owner.serve(gateway.address) == .started)
        _ = await statuses.collect(until: isConnected)
        let pong = try await owner.call(GatewayMethods.ping)
        #expect(pong == ["pong": true])
        await #expect(throws: ConnectionOwner.OwnerError.timeout) {
            try await owner.call(GatewayMethods.sessionList, params: JSONValue.encoding(SessionListParams()), timeout: 0.3)
        }
        await owner.park()
        await #expect(throws: ConnectionOwner.OwnerError.notConnected) {
            try await owner.call(GatewayMethods.ping)
        }
    }

    @Test
    func serverRequestsArriveAndAreAnsweredWithTheSrqID() async throws {
        let request = #"{"jsonrpc":"2.0","id":"srq-fixture-1","method":"approval","params":{"session_id":"fixture-session-0001","request_id":"apr-1","command":"ls","choices":["once","deny"]}}"#
        let gateway = gateway(hello: [.text(Self.ready), .text(request)])
        try gateway.start()
        defer { gateway.stop() }
        let (owner, statuses, incoming) = try makeOwner(gateway)
        #expect(await owner.serve(gateway.address) == .started)
        _ = await statuses.collect(until: isConnected)
        let frames = await incoming.collect(until: { if case .serverRequest = $0 { return true }; return false })
        #expect(frames.count == 1)
        if case .serverRequest(let srq) = frames.first {
            #expect(srq.id == "srq-fixture-1")
            try await owner.respond(srqID: srq.id, result: try JSONValue.encoding(ApprovalResult(choice: .once)))
        } else {
            Issue.record("no server request arrived")
        }
        let answered = await gateway.frames(whenCountReached: 2)
        let reply = try #require(answered.first { JSONValue.parseLenient($0)?["id"]?.stringValue == "srq-fixture-1" }, "a response carrying the srq id")
        let json = try #require(JSONValue.parseLenient(reply))
        #expect(json["id"]?.stringValue == "srq-fixture-1")
        #expect(json["result"]?["choice"]?.stringValue == "once")
        await owner.park()
    }
}

/// The thin glue and the "no path at launch" rule.
extension ConnectionOwnerTests {
    @Test
    func servingWithoutAPathWaitsForIt() async throws {
        let gateway = gateway()
        try gateway.start()
        defer { gateway.stop() }
        let (owner, statuses, _) = try makeOwner(gateway)
        await owner.networkChanged(satisfied: false)
        #expect(await owner.serve(gateway.address) == .nothing, "remembered, not started")
        try await Task.sleep(for: .milliseconds(300))
        #expect(upgradeCount(gateway) == 0, "nothing is tried without a path")
        await owner.networkChanged(satisfied: true)
        _ = await statuses.collect(until: isConnected)
        #expect(upgradeCount(gateway) == 1)
        await owner.park()
    }

    @Test
    func theSystemWatchersStartAndStopCleanly() async throws {
        let gateway = gateway()
        try gateway.start()
        defer { gateway.stop() }
        let (owner, _, _) = try makeOwner(gateway)
        let watchers = SystemWatchers(owner: owner)
        watchers.start()
        watchers.start()
        // the monitor's first path report reaches the owner; a satisfied path changes nothing while nothing is served
        try await Task.sleep(for: .milliseconds(300))
        watchers.stop()
        watchers.stop()
        #expect(await owner.currentState == .idle)
        _ = watchers.network
    }
}

/// The background cadence: fewer pings while the app shows no window.
extension ConnectionOwnerTests {
    @Test
    func theBackgroundCadenceSlowsTheHeartbeat() async throws {
        let gateway = gateway()
        try gateway.start()
        defer { gateway.stop() }
        let (owner, statuses, _) = try makeOwner(gateway)
        #expect(await owner.serve(gateway.address) == .started)
        _ = await statuses.collect(until: isConnected)
        await owner.setBackground(true)
        try await Task.sleep(for: .milliseconds(1300))
        await owner.park()
        let pings = gateway.clientFrames.filter { JSONValue.parseLenient($0)?["method"]?.stringValue == GatewayMethods.ping }
        // 0.4 s between pings in the background: three or four in 1.3 s, where the foreground's 0.2 s gives six or seven
        #expect(pings.count >= 2 && pings.count <= 5, "background pings: \(pings.count)")
        #expect(upgradeCount(gateway) == 1)
    }
}
