import Foundation
import Network

/// Whether a server can only be reached over the tailnet (Android's `requiresTailnetVpn`): a MagicDNS name
/// (`*.ts.net`) or an address in the shared address range 100.64.0.0/10.
public func requiresTailnetVPN(host: String) -> Bool {
    let lowered = host.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: "\\.+$", with: "", options: .regularExpression).lowercased()
    if lowered.isEmpty { return false }
    if lowered.hasSuffix(".ts.net") { return true }
    let octets = lowered.split(separator: ".", omittingEmptySubsequences: false)
    guard octets.count == 4 else { return false }
    let numbers = octets.compactMap { Int($0) }
    guard numbers.count == 4, numbers.allSatisfy({ (0...255).contains($0) }) else { return false }
    return numbers[0] == 100 && (64...127).contains(numbers[1])
}

public struct NetworkState: Sendable, Hashable {
    public var hasNetwork: Bool
    /// Best effort on macOS: a path with an interface that is neither Wi-Fi, Ethernet, cellular nor loopback,
    /// which is what a tailnet's utun looks like.
    public var hasVPN: Bool

    public init(hasNetwork: Bool, hasVPN: Bool) {
        self.hasNetwork = hasNetwork
        self.hasVPN = hasVPN
    }
}

/// Watches the path the default route takes and reports changes (Android's `NetworkMonitor`, through
/// `NWPathMonitor`). The owner reconnects when a path returns and waits while none exists.
public final class NetworkPathMonitor: @unchecked Sendable {
    private let monitor = NWPathMonitor()
    private let queue = DispatchQueue(label: "karga.connection.network")
    private let continuation: AsyncStream<NetworkState>.Continuation
    public let states: AsyncStream<NetworkState>

    public init() {
        let (stream, continuation) = AsyncStream.makeStream(of: NetworkState.self, bufferingPolicy: .bufferingNewest(1))
        states = stream
        self.continuation = continuation
        monitor.pathUpdateHandler = { [continuation] path in
            continuation.yield(Self.state(of: path))
        }
    }

    public func start() {
        monitor.start(queue: queue)
    }

    public func stop() {
        monitor.cancel()
        continuation.finish()
    }

    /// The current state, from the monitor's last path.
    public var current: NetworkState {
        Self.state(of: monitor.currentPath)
    }

    public static func state(of path: NWPath) -> NetworkState {
        let vpn = path.availableInterfaces.contains { interface in
            switch interface.type {
            case .wifi, .wiredEthernet, .cellular, .loopback, .other: interface.type == .other
            @unknown default: false
            }
        }
        return NetworkState(hasNetwork: path.status == .satisfied, hasVPN: vpn)
    }
}
