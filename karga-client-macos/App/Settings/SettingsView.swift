import KargaKit
import SwiftUI

/// Settings (M43). Its first page is the server; the others come with BL-85.
struct SettingsView: View {
    var body: some View {
        TabView {
            ServerSettings().tabItem { Label("Servers", systemImage: "server.rack") }
        }
        .frame(width: 520, height: 300)
    }
}

/// The server this Mac is paired with, and Unpair (M27.02, M27.03).
private struct ServerSettings: View {
    @Environment(AppModel.self) private var model
    @State private var asks = false
    @State private var failed = false
    @State private var isBusy = false

    private var name: String { model.serverName ?? "" }

    var body: some View {
        Form {
            if let address = model.serverLabel {
                Section {
                    LabeledContent("Address", value: address)
                    LabeledContent("State", value: state)
                    if let fingerprint = model.fingerprint {
                        LabeledContent("This Mac’s key") { Text(fingerprint).textSelection(.enabled) }
                    }
                } header: {
                    Text(name)
                } footer: {
                    HStack {
                        Spacer()
                        Button("Unpair…") { asks = true }
                            .disabled(isBusy)
                            .accessibilityIdentifier("karga.unpair")
                    }
                }
            } else {
                Text("This Mac isn’t paired with a server.").foregroundStyle(.secondary)
            }
        }
        .formStyle(.grouped)
        .alert("Unpair \(name)?", isPresented: $asks) {
            Button("Cancel", role: .cancel) {}
            Button("Unpair", role: .destructive, action: unpair)
        } message: {
            Text("This Mac stops receiving chats from \(name). Your chats stay on the server.")
        }
        .alert("Couldn’t reach \(name)", isPresented: $failed) {
            Button("Cancel", role: .cancel) {}
            Button("Unpair This Mac Only", role: .destructive) { Task { await model.unpair() } }
        } message: {
            Text("Nothing changed; try again. If \(name) is gone, unpair on this Mac only.")
        }
    }

    private var state: String {
        switch model.link {
        case .connected: "Connected"
        case .connecting: "Connecting…"
        case .offline: "Not connected"
        }
    }

    private func unpair() {
        isBusy = true
        Task {
            failed = await !model.unpairEverywhere()
            isBusy = false
        }
    }
}
