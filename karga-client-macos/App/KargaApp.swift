import KargaKit
import SwiftUI

/// The Karga Mac client (M-D8: "Karga Dev" in development, `com.karga.macos.dev`; "Karga" in release).
///
/// The model lives here, above the scene, so the connection and the socket outlive the window (04-design-brief.md
/// M40). Nothing in the app target but views: the logic is `KargaKit/UI/AppModel`, tested in the package.
@main
struct KargaApp: App {
    @State private var model: AppModel

    init() {
        let bundleID = Bundle.main.bundleIdentifier ?? "com.karga.macos.dev"
        let appName = Bundle.main.infoDictionary?["CFBundleName"] as? String ?? "Karga Dev"
        #if DEBUG
        let environment = ProcessInfo.processInfo.environment
        let server = Self.devServer(environment["KARGA_DEV_SERVER"])
        if environment["KARGA_DEV_IDENTITY"] == "memory" {
            // an identity and a cache that live only for this launch: UI tests, and a dress rehearsal
            let suite = UserDefaults(suiteName: "karga.dev.\(UUID().uuidString)") ?? .standard
            let root = FileManager.default.temporaryDirectory.appendingPathComponent("karga-dev-\(UUID().uuidString)", isDirectory: true)
            let seed = environment["KARGA_DEV_SEED"].flatMap { Data(base64Encoded: $0) }
            model = AppModel(appName: appName, identityFactory: { _ in InMemoryIdentityStore(seed: seed) }, defaults: suite, cacheRoot: root, serverOverride: server,
                             pairOnStart: environment["KARGA_DEV_PAIR"])
        } else {
            model = Self.standard(appName: appName, bundleID: bundleID, serverOverride: server, pairOnStart: environment["KARGA_DEV_PAIR"])
        }
        #else
        model = Self.standard(appName: appName, bundleID: bundleID, serverOverride: nil, pairOnStart: nil)
        #endif
    }

    private static func standard(appName: String, bundleID: String, serverOverride: ServerAddress?, pairOnStart: String?) -> AppModel {
        AppModel(appName: appName, identityFactory: { server in KeychainIdentityStore(bundleID: bundleID, server: server) },
                 defaults: .standard, cacheRoot: nil, serverOverride: serverOverride, pairOnStart: pairOnStart)
    }

    /// `KARGA_DEV_SERVER=host:port`: a development gateway instead of the remembered one.
    /// `KARGA_DEV_PAIR=karga-pair://…`: join with this code at launch when this device holds no key yet (a link
    /// from `karga pair-qr` lasts five minutes). With the memory identity the new key is lost at quit: use the
    /// standard identity for a pairing that should survive a relaunch.
    private static func devServer(_ text: String?) -> ServerAddress? {
        guard let text else { return nil }
        let parts = text.split(separator: ":", omittingEmptySubsequences: false)
        guard parts.count == 2, let port = Int(parts[1]), port > 0 else { return nil }
        return ServerAddress(host: String(parts[0]), port: port)
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environment(model)
                .frame(minWidth: 720, minHeight: 520)
        }
        .defaultSize(width: 1100, height: 760)
    }
}
