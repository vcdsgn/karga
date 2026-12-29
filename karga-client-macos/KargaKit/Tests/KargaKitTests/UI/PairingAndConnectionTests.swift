import Foundation
import Testing

@testable import KargaKit

/// The pairing screens' steps, Unpair, and the connection's trouble in one word (BL-83).
@MainActor
struct PairingAndConnectionTests {
    private func model(on gateway: FakeGateway, paired: Bool) throws -> AppModel {
        let defaults = try #require(UserDefaults(suiteName: "karga.pairing.\(UUID().uuidString)"))
        if paired {
            defaults.set(gateway.address.host, forKey: "karga.server.default.host")
            defaults.set(gateway.address.port, forKey: "karga.server.default.port")
        }
        let seed = paired ? Fixtures.sha256("karga-chat-fixture-v1 device") : nil
        let store = InMemoryIdentityStore(seed: seed)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("karga-pairing-\(UUID().uuidString)", isDirectory: true)
        return AppModel(appName: "Karga Test", identityFactory: { _ in store }, defaults: defaults, cacheRoot: root)
    }

    private func gateway(_ hello: [FakeGateway.Step]? = nil) throws -> FakeGateway {
        let gateway = FakeGateway()
        let script = SessionScript()
        gateway.script.hello = hello ?? [.text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"fixture-epoch-a"}}}"#)]
        gateway.script.rpcHandler = { script.handler($0, $1) }
        try gateway.start()
        return gateway
    }

    private func link(_ gateway: FakeGateway) -> String {
        "karga-pair://\(gateway.address.host):\(gateway.address.port)/mac-fixture/wbLGVyXu07FAP5KzaSdbLEM0VSR9pLgpSYqcEPFodr4?v=1"
    }

    private func wait(_ model: AppModel, until reached: @escaping (AppModel) -> Bool) async {
        for _ in 0..<300 where !reached(model) { try? await Task.sleep(for: .milliseconds(20)) }
    }

    @Test
    func aLinkIsCheckedByThePersonBeforeAnythingIsSent() async throws {
        let gateway = try gateway()
        defer { gateway.stop() }
        gateway.script.pairResponse = (200, #"{"ok":true,"fingerprint":"0123456789abcdef"}"#)
        let model = try model(on: gateway, paired: false)
        await model.start()
        #expect(model.pairingStep == .welcome)
        #expect(!model.review(link: "https://example.ts.net/pair"))
        #expect(model.pairingStep == .welcome)
        #expect(model.review(link: link(gateway)))
        guard case .confirm(let offer) = model.pairingStep else {
            Issue.record("not at the question: \(model.pairingStep)")
            return
        }
        #expect(!gateway.requests.contains { $0.path.hasPrefix("/v1/pair") })
        await model.join(offer)
        #expect(model.pairingStep == .joined(offer))
        #expect(model.pairing == .paired(gateway.address))
        model.leavePairing()
        #expect(!model.isJoined)
        // a second link does not take the first server's place unasked
        #expect(model.review(link: link(gateway)))
        #expect(model.pairing == .paired(gateway.address))
        #expect(model.chatWriteFailure != nil)
    }

    @Test(arguments: [(404, PairingTrouble.inactive), (401, .keyRefused), (429, .tooManyTries), (400, .refused), (500, .unreachable)])
    func everyRefusalHasItsScreen(status: Int, trouble: PairingTrouble) async throws {
        let gateway = try gateway()
        defer { gateway.stop() }
        gateway.script.pairResponse = (status, "")
        let model = try model(on: gateway, paired: false)
        await model.start()
        let offer = try PairingURI.parse(link(gateway))
        await model.join(offer)
        #expect(model.pairingStep == .failed(offer, trouble))
    }

    @Test
    func anExpiredLinkAsksForAnother() async throws {
        let gateway = try gateway()
        defer { gateway.stop() }
        gateway.script.pairResponse = (410, "")
        let model = try model(on: gateway, paired: false)
        await model.start()
        await model.join(try PairingURI.parse(link(gateway)))
        #expect(model.pairingStep == .link(expired: true))
    }

    @Test
    func unpairAsksTheServerAndChangesNothingWithoutIt() async throws {
        let gateway = try gateway()
        let model = try model(on: gateway, paired: true)
        await model.start()
        await wait(model) { $0.link == .connected }
        gateway.script.challengeStatus = 503
        #expect(await !model.unpairEverywhere())
        #expect(model.pairing == .paired(gateway.address))
        gateway.script.challengeStatus = 200
        #expect(await model.unpairEverywhere())
        #expect(gateway.requests.contains { $0.method == "DELETE" && $0.path == "/v1/devices/self" && $0.headers["x-karga-sig"] != nil })
        #expect(model.pairing == .unpaired)
        gateway.stop()
    }

    @Test
    func aServerThatForgotThisMacSaysSo() async throws {
        let gateway = try gateway()
        defer { gateway.stop() }
        gateway.script.challengeStatus = 401
        let model = try model(on: gateway, paired: true)
        await model.start()
        await wait(model) { $0.state.trouble != nil }
        #expect(model.state.trouble == .unpaired)
        #expect(model.link == .offline)
    }

    @Test
    func aServerWithoutItsHermesIsNotAServerThatIsAway() async throws {
        let gateway = try gateway([.close(code: 1011, reason: "upstream")])
        defer { gateway.stop() }
        let model = try model(on: gateway, paired: true)
        await model.start()
        await wait(model) { $0.state.trouble != nil }
        #expect(model.state.trouble == .hermesDown)
        try await Task.sleep(for: .seconds(1))
        #expect(gateway.requests.count { $0.path.hasPrefix("/ws") } < 6, "it is not asked again and again without a pause")
    }

    @Test
    func tryAgainDoesNotWaitOutThePause() async throws {
        let gateway = try gateway()
        defer { gateway.stop() }
        gateway.script.upgradeStatus = 503
        let key = try SoftwareDeviceKey(rawRepresentation: Fixtures.sha256("karga-chat-fixture-v1 device"))
        let fetcher = URLSessionChallengeFetcher()
        let owner = ConnectionOwner(key: key, fetcher: fetcher, factory: { WebSocketTransport(server: $0, key: key, fetcher: fetcher) },
                                    backoff: BackoffPolicy(base: 60, max: 60))
        let statuses = StreamTap(owner.statuses)
        _ = await owner.serve(gateway.address)
        for _ in 0..<200 where !gateway.requests.contains(where: { $0.path.hasPrefix("/ws") }) { try await Task.sleep(for: .milliseconds(10)) }
        try await Task.sleep(for: .milliseconds(200))
        gateway.script.upgradeStatus = nil
        await owner.tryAgain()
        let seen = await statuses.collect(until: { $0.state.isConnected }, timeout: 5)
        #expect(seen.last?.state.isConnected == true)
        #expect(seen.last?.trouble == nil)
        await owner.networkChanged(satisfied: false)
        let lost = await statuses.collect(until: { $0.trouble == .offline })
        #expect(lost.last?.trouble == .offline)
        await owner.park()
    }

    @Test
    func aChatDeletedElsewhereIsSaidAndLeft() async throws {
        let gateway = try gateway()
        defer { gateway.stop() }
        let model = try model(on: gateway, paired: true)
        await model.start()
        await wait(model) { $0.link == .connected }
        model.draft = "still here"
        gateway.push(#"{"jsonrpc":"2.0","method":"event","params":{"type":"session.updated","session_id":"fixture-session-0001","seq":3,"payload":{"operation":"delete","deleted_ids":["fixture-session-0001"]}}}"#)
        await wait(model) { $0.state.isDeleted }
        #expect(model.state.isDeleted)
        #expect(!model.canSend, "nothing goes to a chat that is gone")
        await model.newChat()
        await wait(model) { !$0.state.isDeleted }
        #expect(!model.state.isDeleted)
        #expect(model.draft == "still here")
    }
}
