import AppKit
import Foundation

/// The glue between the system and the owner: NSWorkspace's sleep and wake notifications, and the default
/// path's changes through NWPathMonitor, each mapped to the owner's entry point. Thin on purpose; the
/// behavior lives in `ConnectionOwner`, where it is tested.
public final class SystemWatchers: @unchecked Sendable {
    private let owner: ConnectionOwner
    private let monitor = NetworkPathMonitor()
    private var observers: [NSObjectProtocol] = []
    private var pathTask: Task<Void, Never>?
    private var started = false

    public init(owner: ConnectionOwner) {
        self.owner = owner
    }

    public func start() {
        guard !started else { return }
        started = true
        let center = NSWorkspace.shared.notificationCenter
        observers.append(center.addObserver(forName: NSWorkspace.willSleepNotification, object: nil, queue: nil) { [owner] _ in
            Task { await owner.sleep() }
        })
        observers.append(center.addObserver(forName: NSWorkspace.didWakeNotification, object: nil, queue: nil) { [owner] _ in
            Task { await owner.wake() }
        })
        monitor.start()
        pathTask = Task { [monitor] in
            for await state in monitor.states {
                await owner.networkChanged(satisfied: state.hasNetwork)
            }
        }
    }

    public func stop() {
        guard started else { return }
        started = false
        for observer in observers {
            NSWorkspace.shared.notificationCenter.removeObserver(observer)
        }
        observers.removeAll()
        monitor.stop()
        pathTask?.cancel()
        pathTask = nil
    }

    /// The path as last seen: whether a network exists and whether it is a tailnet.
    public var network: NetworkState {
        monitor.current
    }
}
