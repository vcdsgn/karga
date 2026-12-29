import KargaKit
import SwiftUI

/// M1.7: the pairing prompt until this device holds a key for a server, then the one window: the chat list, the
/// transcript, the composer. System defaults only (03-engineering-plan.md M1.7).
struct ContentView: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        Group {
            switch model.pairing {
            case .paired:
                ChatSplitView()
            case .pairing:
                ProgressView("Pairing…")
                    .accessibilityIdentifier("karga.pairing.progress")
            case .unknown:
                ProgressView()
                    .accessibilityIdentifier("karga.loading")
            case .readingKey:
                KeyWaitView()
            case .keyRefused:
                KeyRefusedView()
            case .unpaired, .failed:
                PairingView()
            }
        }
        .task {
            await model.start()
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

/// The sidebar with the chats, the chat in the detail column (04-design-brief.md §5, without its styling).
struct ChatSplitView: View {
    @Environment(AppModel.self) private var model
    @State private var selection: String?

    var body: some View {
        NavigationSplitView {
            List(selection: $selection) {
                ForEach(model.chats, id: \.id) { chat in
                    Text(chat.title ?? "Untitled")
                        .tag(chat.id)
                }
            }
            // before the inset: an identifier on a container is handed down to its children and wins over theirs
            .accessibilityIdentifier("karga.sidebar")
            .navigationSplitViewColumnWidth(min: 220, ideal: 260, max: 360)
            .safeAreaInset(edge: .bottom) {
                if let server = model.serverLabel {
                    Text(server)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(8)
                        .accessibilityIdentifier("karga.server")
                }
            }
        } detail: {
            ChatView()
        }
        .onAppear {
            selection = model.state.sessionId
        }
        .onChange(of: selection) {
            guard let selection, let chat = model.chats.first(where: { $0.id == selection }) else { return }
            Task { await model.select(chat) }
        }
        .onChange(of: model.state.sessionId) {
            if selection != model.state.sessionId {
                selection = model.state.sessionId
            }
        }
    }
}
