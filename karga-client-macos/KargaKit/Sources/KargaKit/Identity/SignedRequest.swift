import Foundation

/// One signed HTTP request to karga-core: a fresh challenge, then the handshake's headers (Android's `DevicesHttp`).
struct SignedRequest: Sendable {
    let server: ServerAddress
    let key: SoftwareDeviceKey
    let fetcher: any ChallengeFetcher

    static let selfPath = "/v1/devices/self"

    /// The status of the answer; throws when none came. `HandshakeError.pairingRejected`: the server knows no such key.
    func status(_ method: String, _ path: String) async throws -> Int {
        guard let challenge = SidecarHandshake.challengeURL(for: server), let url = URL(string: "http://\(server.host):\(server.port)\(path)") else {
            throw URLError(.badURL)
        }
        let nonce = try SidecarHandshake.parseNonce(try await fetcher.fetch(url: challenge))
        var request = URLRequest(url: url, timeoutInterval: 15)
        request.httpMethod = method
        for (name, value) in try SidecarHandshake.headers(key: key, nonce: nonce) { request.setValue(value, forHTTPHeaderField: name) }
        let session = URLSession(configuration: .ephemeral)
        defer { session.finishTasksAndInvalidate() }
        let (_, response) = try await session.data(for: request)
        return (response as? HTTPURLResponse)?.statusCode ?? 0
    }

    /// Takes this device off the server's list. True when it is no longer on it, also when it was not before.
    func unpairSelf() async -> Bool {
        do {
            return [204, 401, 404].contains(try await status("DELETE", Self.selfPath))
        } catch HandshakeError.pairingRejected {
            return true
        } catch {
            return false
        }
    }
}
