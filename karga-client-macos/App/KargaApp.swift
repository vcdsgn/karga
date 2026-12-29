import KargaKit
import SwiftUI

/// The Karga Mac client ("Karga Dev" in development, `com.karga.macos.dev`; "Karga" in release).
///
/// The model lives here, above the scene, so the connection and the socket outlive the window (M40). Nothing in the app target but views: the logic is `KargaKit/UI/AppModel`, tested in the package.
@main
struct KargaApp: App {
    @State private var model: AppModel
    @State private var actions = WindowActions()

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
            // the chat the cache opens on when it holds none: a UI test's cold open
            let snapshot = environment["KARGA_DEV_SNAPSHOT"]
                .flatMap { try? SessionStoreJSON.decoder.decode(SessionSnapshot.self, from: Data($0.utf8)) }
            let chats = environment["KARGA_DEV_CHATS"].flatMap { try? JSONDecoder().decode([SessionListRow].self, from: Data($0.utf8)) } ?? []
            model = AppModel(appName: appName, identityFactory: { _ in InMemoryIdentityStore(seed: seed) }, defaults: suite, cacheRoot: root, serverOverride: server,
                             pairOnStart: environment["KARGA_DEV_PAIR"], seedSnapshot: snapshot, seedChats: chats)
        } else {
            model = Self.standard(appName: appName, bundleID: bundleID, serverOverride: server, pairOnStart: environment["KARGA_DEV_PAIR"])
        }
        #else
        model = Self.standard(appName: appName, bundleID: bundleID, serverOverride: nil, pairOnStart: nil)
        #endif
    }

    private static func standard(appName: String, bundleID: String, serverOverride: ServerAddress?, pairOnStart: String?) -> AppModel {
        #if DEBUG
        // never the keychain: it would ask for the password after every build (FileIdentityStore)
        let support = URL.applicationSupportDirectory.appendingPathComponent(appName, isDirectory: true)
        let identity: @Sendable (ServerAddress) -> any IdentityStore = { FileIdentityStore(root: support, server: $0) }
        #else
        let identity: @Sendable (ServerAddress) -> any IdentityStore = { KeychainIdentityStore(bundleID: bundleID, server: $0) }
        #endif
        return AppModel(appName: appName, identityFactory: identity,
                 defaults: .standard, cacheRoot: nil, serverOverride: serverOverride, pairOnStart: pairOnStart)
    }

    /// `KARGA_DEV_SERVER=host:port`: a development gateway instead of the remembered one.
    /// `KARGA_DEV_PAIR=karga-pair://…`: join with this code at launch when this device holds no key yet (a link
    /// from `karga pair-qr` lasts five minutes). With the memory identity the new key is lost at quit: use the
    /// standard identity for a pairing that should survive a relaunch.
    /// `KARGA_DEV_SNAPSHOT=<session.json as text>`: with the memory identity, the cache opens on this snapshot when it
    /// holds none, so a UI test opens the app cold on a transcript of its own making. Never with the standard
    /// identity: that cache is the device's own.
    /// `KARGA_DEV_CHATS=<rows of session.list>`: the sidebar's list until a server gives one, with the memory identity.
    private static func devServer(_ text: String?) -> ServerAddress? {
        guard let text else { return nil }
        let parts = text.split(separator: ":", omittingEmptySubsequences: false)
        guard parts.count == 2, let port = Int(parts[1]), port > 0 else { return nil }
        return ServerAddress(host: String(parts[0]), port: port)
    }

    /// `KARGA_DEV_LOOK=Dark|Light`: one appearance whatever the Mac's own, for pictures of the window.
    private static func takeDevLook() {
        #if DEBUG
        switch ProcessInfo.processInfo.environment["KARGA_DEV_LOOK"] {
        case "Dark": NSApp.appearance = NSAppearance(named: .darkAqua)
        case "Light": NSApp.appearance = NSAppearance(named: .aqua)
        default: break
        }
        #endif
    }

    var body: some Scene {
        // A name of its own: macOS files a saved window under the scene's name, by default the root view's type. After a
        // build that changed that type it found a window it could not restore, and the app opened with none.
        WindowGroup(id: "karga.main") {
            ContentView()
                .environment(model)
                .environment(actions)
                .onAppear { Self.takeDevLook() }
                .frame(minWidth: 720, minHeight: 520)
        }
        .handlesExternalEvents(matching: ["*"])
        .defaultSize(width: 1100, height: 760)
        .commands { KargaCommands(model: model, actions: actions) }
        Window("Keyboard Shortcuts", id: ShortcutsView.window) { ShortcutsView() }
            .windowResizability(.contentSize)
        Settings {
            SettingsView().environment(model)
        }
    }
}
