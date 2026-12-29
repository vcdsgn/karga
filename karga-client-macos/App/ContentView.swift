import KargaKit
import SwiftUI

/// M1.7: the pairing prompt until this device holds a key for a server, then the one window: the chat list, the
/// transcript, the composer. System defaults only.
struct ContentView: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        Group {
            switch model.pairing {
            case .paired where !model.isJoined:
                ChatSplitView()
            case .unknown:
                ProgressView()
                    .accessibilityIdentifier("karga.loading")
            case .readingKey:
                KeyWaitView()
            case .keyRefused:
                KeyRefusedView()
            case .paired, .pairing, .unpaired, .failed:
                PairingView()
            }
        }
        .task {
            await model.start()
        }
        // a click on the link `karga pair` prints: the window that is open takes it
        .handlesExternalEvents(preferring: ["*"], allowing: ["*"])
        .onOpenURL { model.review(link: $0.absoluteString) }
        .alert(model.chatWriteFailure ?? "", isPresented: Binding { model.chatWriteFailure != nil } set: { if !$0 { model.chatWriteFailure = nil } }) {
            Button("OK", role: .cancel) {}
        }
    }
}

/// While the keychain is read. It answers at once unless macOS asks first, so the words come after a moment.
struct KeyWaitView: View {
    @State private var saysWhy = false

    var body: some View {
        VStack(spacing: 12) {
            ProgressView()
            if saysWhy {
                Text("macOS is asking whether Karga may use its key.")
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("karga.key.waiting")
            }
        }
        .task {
            try? await Task.sleep(for: .seconds(1))
            saysWhy = !Task.isCancelled
        }
    }
}

struct KeyRefusedView: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        VStack(spacing: 12) {
            Text("Karga couldn’t read its key")
                .font(.title2)
            Text("This Mac is still paired. Allow access to the key when macOS asks.")
                .foregroundStyle(.secondary)
            Button("Try again") {
                Task { await model.start() }
            }
            .accessibilityIdentifier("karga.key.retry")
        }
        .padding()
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("karga.key.refused")
    }
}

/// The sidebar with the chats, the chat beside it (M40).
struct ChatSplitView: View {
    var body: some View {
        NavigationSplitView {
            SidebarView()
                .navigationSplitViewColumnWidth(min: 220, ideal: 240, max: 360)
        } detail: {
            ChatView()
        }
    }
}
