import SwiftUI

/// The Karga Mac client (M-D8: "Karga Dev" in development, `com.karga.macos.dev`; "Karga" in release).
///
/// M1.1 opens one empty window. The connection owner (M1.5) will outlive this scene: the app keeps a menu-bar
/// presence and its socket while no window is open (04-design-brief.md M40).
@main
struct KargaApp: App {
    var body: some Scene {
        WindowGroup {
            ContentView()
        }
    }
}
