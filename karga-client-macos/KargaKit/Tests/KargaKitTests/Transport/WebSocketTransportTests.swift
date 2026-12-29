import CryptoKit
import Foundation
import Testing

@testable import KargaKit

/// The transport against the in-process fake gateway (Support/FakeGateway.swift): the handshake the gateway
/// sees, frames both ways including gzip1, every way a connection can end and the category it lands in, a
/// stale challenge that opens nothing, and the keepalive on a live and a dead path.
struct WebSocketTransportTests {
    /// One reader of a transport's events; the helpers below call it one at a time.
    private final class EventTap: @unchecked Sendable {
        private var iterator: AsyncStream<TransportEvent>.Iterator

        init(_ stream: AsyncStream<TransportEvent>) {
            iterator = stream.makeAsyncIterator()
        }

        func next() async -> TransportEvent? {
            await iterator.next()
        }
    }

    private static let ready = #"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"fixture-epoch-a","heartbeat":true,"change_events":true}}}"#

    private var bigList: String {
        let rows: [JSONValue] = (1...80).map { ["id": "fixture-row-\($0)", "title": "a title long enough to be worth compressing"] }
        return JSONValue.object(["jsonrpc": "2.0", "method": "event", "params": ["type": "session.list", "rows": .array(rows)]]).text
    }

    private func key() throws -> SoftwareDeviceKey {
        try SoftwareDeviceKey(rawRepresentation: Fixtures.sha256("karga-chat-fixture-v1 device"))
    }

    private func makeTransport(_ gateway: FakeGateway, options: WebSocketTransport.Options = .init(), signer: SoftwareDeviceKey? = nil) throws -> (WebSocketTransport, EventTap) {
        let transport = WebSocketTransport(server: gateway.address, key: try signer ?? key(), fetcher: URLSessionChallengeFetcher(), options: options)
        return (transport, EventTap(transport.events))
    }

    /// The next event, or `nil` after `timeout`.
    private func next(_ tap: EventTap, timeout: TimeInterval = 5) async -> TransportEvent? {
        await withTaskGroup(of: TransportEvent?.self) { group in
            group.addTask { await tap.next() }
            group.addTask { try? await Task.sleep(for: .seconds(timeout)); return TransportEvent?.none }
            let first = await group.next() ?? nil
            group.cancelAll()
            return first
        }
    }

    /// Events until `stop` matches, or until nothing comes within the remaining time.
    private func collect(_ tap: EventTap, until stop: @escaping @Sendable (TransportEvent) -> Bool, timeout: TimeInterval = 5) async -> [TransportEvent] {
        var events: [TransportEvent] = []
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            guard let event = await next(tap, timeout: max(0.05, deadline.timeIntervalSinceNow)) else { break }
            events.append(event)
            if stop(event) { break }
        }
        return events
    }

    private func describe(_ events: [TransportEvent]) -> String {
        events.map { "\($0)" }.joined(separator: " | ")
    }

    private func isFrame(_ event: TransportEvent) -> Bool {
        if case .frame = event { return true }
        return false
    }

    @Test
    func aFullHandshakeConnectsAndFramesFlowBothWays() async throws {
        let list = bigList
        let gateway = FakeGateway()
        gateway.script.hello = [.text(Self.ready), .gzip(list), .text(#"{"jsonrpc":"2.0","id":1,"result":{"pong":true}}"#)]
        try gateway.start()
        defer { gateway.stop() }
        let signer = try key()
        let (transport, tap) = try makeTransport(gateway, signer: signer)

        let connecting = Task { await transport.connect() }
        let events = await collect(tap, until: { if case .frame(let text) = $0 { return text.contains("\"pong\":true") }; return false })
        #expect(events.first == .connected, "\(describe(events))")
        #expect(events.count == 4, "connected, ready, the inflated list, the reply: \(describe(events))")
        if events.count > 2 {
            #expect(events[1] == .frame(text: Self.ready), "\(describe(events))")
            if case .frame(let inflated) = events[2] {
                #expect(inflated == list, "a gzip1 binary frame arrives as its text")
            } else {
                Issue.record("the list frame did not arrive: \(events[2])")
            }
        }

        let requests = gateway.requests
        #expect(requests.map(\.path) == ["/challenge", "/ws"])
        #expect(requests[0].method == "GET")
        let upgrade = requests[1]
        #expect(upgrade.method == "GET")
        #expect(upgrade.headers["upgrade"]?.lowercased() == "websocket")
        #expect(upgrade.headers["x-karga-device"] == signer.publicKeyBase64)
        let nonce = try SidecarHandshake.parseNonce(gateway.script.challengeBody)
        #expect(upgrade.headers["x-karga-nonce"] == nonce)
        #expect(upgrade.headers["x-karga-compress"] == "gzip1", "gzip1 is offered once decode is tested")
        let signatureText = try #require(upgrade.headers["x-karga-sig"])
        let signature = try #require(Data(base64Encoded: signatureText))
        #expect(signer.isValidSignature(signature, for: SidecarHandshake.signedBytes(nonce)), "the signature verifies over karga-hs1 + nonce")

        let ping = #"{"jsonrpc":"2.0","id":2,"method":"ping"}"#
        #expect(await transport.send(text: ping), "small frames go as text")
        #expect(await transport.send(text: list), "large frames go gzipped")
        let sent = await gateway.frames(whenCountReached: 2)
        #expect(sent == [ping, list], "the gateway inflates the gzip frame")

        await transport.disconnect()
        _ = await connecting.value
    }

    @Test(arguments: [401, 429, 500])
    func aRefusedUpgradeIsReportedWithItsStatus(_ status: Int) async throws {
        let gateway = FakeGateway()
        gateway.script.upgradeStatus = status
        try gateway.start()
        defer { gateway.stop() }
        let (transport, tap) = try makeTransport(gateway)
        await transport.connect()
        let events = await collect(tap, until: { _ in true })
        #expect(events == [.failure(.upgradeFailed(status: status))], "\(describe(events))")
        #expect(CloseCodes.onFailure(.upgradeFailed(status: status)).action == (status == 401 ? .halt : .retryBackoff))
    }

    @Test
    func theChallengeRefusalsAreReportedAsHandshakeErrors() async throws {
        let cases: [(status: Int, body: String, error: HandshakeError)] = [
            (401, "", .pairingRejected),
            (429, "", .rateLimited),
            (500, #"{"error":"server text"}"#, .fetchFailed(status: 500)),
            (200, #"{"unexpected": 1}"#, .malformedChallengeBody(keys: ["unexpected"])),
            (200, "", .emptyChallengeBody),
            (204, "", .emptyChallengeBody),
        ]
        for item in cases {
            let gateway = FakeGateway()
            gateway.script.challengeStatus = item.status
            gateway.script.challengeBody = item.body
            try gateway.start()
            defer { gateway.stop() }
            let (transport, tap) = try makeTransport(gateway)
            await transport.connect()
            #expect(await collect(tap, until: { _ in true }) == [.failure(.handshake(item.error))], "HTTP \(item.status)")
        }
    }

    @Test
    func anUnreachableServerIsASocketFailure() async throws {
        let gateway = FakeGateway()
        try gateway.start()
        let address = gateway.address
        gateway.stop()
        let transport = WebSocketTransport(server: address, key: try key(), fetcher: URLSessionChallengeFetcher())
        await transport.connect()
        let events = await collect(EventTap(transport.events), until: { _ in true })
        #expect(events.count == 1)
        if case .failure(.socket(let detail)) = events.first {
            #expect(detail == "challenge fetch failed")
        } else {
            Issue.record("expected a socket failure, got \(events.first.map { "\($0)" } ?? "nothing")")
        }
    }

    @Test(arguments: [UInt16(4401), 4403, 1011, 1000])
    func aPeerCloseCarriesItsCodeAndReason(_ code: UInt16) async throws {
        let gateway = FakeGateway()
        gateway.script.hello = [.text(Self.ready)]
        try gateway.start()
        defer { gateway.stop() }
        let (transport, tap) = try makeTransport(gateway)
        let connecting = Task { await transport.connect() }
        _ = await collect(tap, until: isFrame)
        gateway.enqueue([.close(code: code, reason: "fixture reason")])
        let rest = await collect(tap, until: { _ in true })
        #expect(rest == [.disconnected(reason: "fixture reason", code: Int(code))], "\(describe(rest))")
        let expected: CloseCodes.Action = code == 4401 || code == 4403 ? .halt : code == 1011 ? .retryNow : .retryBackoff
        #expect(CloseCodes.onClosed(code: Int(code), reason: "fixture reason").action == expected)
        _ = await connecting.value
    }

    @Test
    func aConnectionLostWithoutACloseFrameIsAFailure() async throws {
        let gateway = FakeGateway()
        gateway.script.hello = [.text(Self.ready)]
        try gateway.start()
        defer { gateway.stop() }
        let (transport, tap) = try makeTransport(gateway)
        let connecting = Task { await transport.connect() }
        _ = await collect(tap, until: isFrame)
        gateway.enqueue([.drop])
        let events = await collect(tap, until: { _ in true })
        #expect(events.count == 1, "\(describe(events))")
        if case .failure(.socket) = events.first {
            // lost, or reset by the peer: either way a retry with backoff
        } else {
            Issue.record("expected a socket failure, got \(events.first.map { "\($0)" } ?? "nothing")")
        }
        _ = await connecting.value
    }

    @Test
    func aWrongAcceptKeyIsRefusedBeforeTheSocketIsUsed() async throws {
        let gateway = FakeGateway()
        gateway.script.corruptAccept = true
        try gateway.start()
        defer { gateway.stop() }
        let (transport, tap) = try makeTransport(gateway)
        await transport.connect()
        let events = await collect(tap, until: { _ in true })
        #expect(events == [.failure(.socket(detail: "websocket handshake failed: accept mismatch"))], "\(describe(events))")
    }

    @Test
    func aCompressedFrameThatDoesNotInflateFailsClosed() async throws {
        let gateway = FakeGateway()
        gateway.script.hello = [.text(Self.ready)]
        try gateway.start()
        defer { gateway.stop() }
        let (transport, tap) = try makeTransport(gateway)
        let connecting = Task { await transport.connect() }
        _ = await collect(tap, until: isFrame)
        gateway.enqueue([.binary(Data([0x1F, 0x8B, 0x08, 0xFF, 0xFE, 0x00]))])
        let rest = await collect(tap, until: { _ in true })
        #expect(rest == [.failure(.socket(detail: "a compressed frame did not inflate"))], "\(describe(rest))")
        _ = await connecting.value
    }

    @Test
    func disconnectClosesTheSocketAndReportsNothing() async throws {
        let gateway = FakeGateway()
        gateway.script.hello = [.text(Self.ready)]
        try gateway.start()
        defer { gateway.stop() }
        let (transport, tap) = try makeTransport(gateway)
        let connecting = Task { await transport.connect() }
        _ = await collect(tap, until: isFrame)
        await transport.disconnect()
        #expect(await collect(tap, until: { _ in true }, timeout: 1).isEmpty, "a deliberate disconnect is silent")
        try await Task.sleep(for: .milliseconds(300))
        #expect(gateway.closeFramesReceived == 1, "the gateway saw a close frame")
        #expect(await transport.send(text: "{}") == false)
        _ = await connecting.value
    }

    /// The peer answers a close with its own; that answer is not answered again (BL-74). The reader is started after
    /// the close went, so the order that failed by chance on a slow machine is the one that runs.
    @Test
    func thePeersAnswerToOurCloseIsNotAnswered() async throws {
        let gateway = FakeGateway()
        gateway.script.closeLingers = true
        try gateway.start()
        defer { gateway.stop() }
        let key = try SoftwareDeviceKey(rawRepresentation: Fixtures.sha256("karga-chat-fixture-v1 device"))
        let nonce = try SidecarHandshake.parseNonce(try await URLSessionChallengeFetcher().fetch(url: gateway.challengeURL))
        let connection = try WebSocketConnection(url: gateway.webSocketURL, headers: try SidecarHandshake.headers(key: key, nonce: nonce))
        #expect(try await connection.open() == 101)
        await connection.close()
        await connection.close()
        await #expect(throws: WebSocketConnection.SocketError.closed(code: 1000, reason: "")) {
            _ = try await connection.receive()
        }
        try await Task.sleep(for: .milliseconds(200))
        #expect(gateway.closeFramesReceived == 1)
    }

    @Test
    func aChallengeThatAnswersAfterDisconnectOpensNothing() async throws {
        let gateway = FakeGateway()
        gateway.script.challengeDelay = 0.4
        gateway.script.hello = [.text(Self.ready)]
        try gateway.start()
        defer { gateway.stop() }
        let (transport, tap) = try makeTransport(gateway)

        let first = Task { await transport.connect() }
        try await Task.sleep(for: .milliseconds(100))
        await transport.disconnect()
        _ = await first.value
        let second = Task { await transport.connect() }
        let events = await collect(tap, until: isFrame, timeout: 10)
        #expect(events == [.connected, .frame(text: Self.ready)])

        let paths = gateway.requests.map(\.path)
        #expect(paths.filter { $0.hasPrefix("/challenge") }.count == 2)
        #expect(paths.filter { $0.hasPrefix("/ws") }.count == 1, "the stale attempt opened no second socket")
        await transport.disconnect()
        _ = await second.value
    }

    @Test
    func theKeepalivePingsALivePathAndFailsADeadOne() async throws {
        let live = FakeGateway()
        live.script.hello = [.text(Self.ready)]
        try live.start()
        defer { live.stop() }
        var options = WebSocketTransport.Options()
        options.pingInterval = 0.2
        let (liveTransport, liveTap) = try makeTransport(live, options: options)
        let liveConnecting = Task { await liveTransport.connect() }
        _ = await collect(liveTap, until: isFrame)
        try await Task.sleep(for: .seconds(1.3))
        #expect(live.pingsReceived >= 3, "a ping every interval")
        #expect(await collect(liveTap, until: { _ in true }, timeout: 0.3).isEmpty, "no failure on a live path")
        await liveTransport.disconnect()
        _ = await liveConnecting.value

        let dead = FakeGateway()
        dead.script.hello = [.text(Self.ready)]
        dead.script.answersPings = false
        try dead.start()
        defer { dead.stop() }
        let (deadTransport, deadTap) = try makeTransport(dead, options: options)
        let deadConnecting = Task { await deadTransport.connect() }
        let events = await collect(deadTap, until: { if case .failure = $0 { return true }; return false }, timeout: 6)
        #expect(events.last == .failure(.socket(detail: "pong timeout")), "the previous ping unanswered: the path is dead: \(describe(events))")
        _ = await deadConnecting.value
    }
}
