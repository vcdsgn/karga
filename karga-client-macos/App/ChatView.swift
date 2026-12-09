import KargaKit
import SwiftUI

/// The chat: a status line in words (M42: never colour alone), the transcript, the composer.
struct ChatView: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        VStack(spacing: 0) {
            StatusBar()
            TranscriptView()
            ComposerView()
        }
        .navigationTitle(model.state.title ?? "Karga")
    }
}

/// What the device knows about the connection and the chat, as plain words.
struct StatusBar: View {
    @Environment(AppModel.self) private var model

    private var words: String? {
        switch model.state.phase {
        case .idle:
            "Opening…"
        case .opening:
            model.state.lastError.map { "Connecting · \($0)" } ?? "Opening…"
        case .cached:
            "From cache · connecting…"
        case .resuming:
            model.state.lastError.map { "Reconnecting · \($0)" } ?? "Reconnecting…"
        case .live:
            nil
        case .unavailable(let detail):
            "Not connected · \(detail)"
        }
    }

    var body: some View {
        if let words {
            Text(words)
                .font(.callout)
                .foregroundStyle(.secondary)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .accessibilityIdentifier("karga.status")
        }
        if let title = model.state.continueTitle {
            HStack {
                Text("Continue: \(title)")
                    .font(.callout)
                    .foregroundStyle(.secondary)
                if let chat = model.chats.first(where: { $0.title == title || $0.id == model.state.sessionId }) ?? model.chats.first(where: { $0.title == title }) {
                    Button("Switch") {
                        Task { await model.select(chat) }
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 12)
            .padding(.bottom, 6)
            .accessibilityIdentifier("karga.continue")
        }
        if !model.state.openRequests.isEmpty {
            Text("Karga is waiting for an answer to a prompt.")
                .font(.callout)
                .padding(.horizontal, 12)
                .padding(.bottom, 6)
                .accessibilityIdentifier("karga.openRequests")
        }
    }
}

/// The transcript: text rows only (M1.7), each with its state in words where the device is unsure of it.
struct TranscriptView: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 10) {
                    ForEach(model.state.transcript.rows) { row in
                        RowView(row: row)
                            .id(row.id)
                    }
                    if let inflight = model.state.transcript.inflight {
                        RowView(row: TranscriptRow(role: "assistant", text: inflight.assistantText, state: .pending))
                            .id("karga.inflight")
                    }
                }
                .padding(12)
            }
            .accessibilityIdentifier("karga.transcript")
            .onChange(of: model.state.transcript.rows.last?.id) {
                if let last = model.state.transcript.rows.last?.id, !model.readingHistory {
                    withAnimation(.none) { proxy.scrollTo(last, anchor: .bottom) }
                }
            }
        }
    }
}

struct RowView: View {
    let row: TranscriptRow
    @Environment(AppModel.self) private var model

    var body: some View {
        HStack(alignment: .top, spacing: 8) {
            Text(row.isUser ? "You" : "Karga")
                .bold()
                .frame(width: 56, alignment: .leading)
            VStack(alignment: .leading, spacing: 4) {
                Text(row.text)
                    .textSelection(.enabled)
                if row.isLocal || row.state != .confirmed {
                    localState
                }
            }
            Spacer(minLength: 0)
        }
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder
    private var localState: some View {
        switch row.state {
        case .confirmed:
            EmptyView()
        case .pending:
            Label(row.role == "assistant" ? "Writing…" : "Sending…", systemImage: "clock")
                .font(.caption)
                .foregroundStyle(.secondary)
        case .checking:
            Label("Checking delivery…", systemImage: "questionmark.circle")
                .font(.caption)
                .foregroundStyle(.secondary)
        case .notSent:
            HStack(spacing: 8) {
                Label("Not sent", systemImage: "exclamationmark.triangle")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                if let entryID = row.entryID {
                    Button("Send again") { Task { await model.resend(entryID) } }
                    Button("Dismiss") { Task { await model.dismiss(entryID) } }
                }
            }
        case .unknown:
            HStack(spacing: 8) {
                Label("Delivery unknown", systemImage: "questionmark.circle")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                if let entryID = row.entryID {
                    Button("Check again") { Task { await model.checkAgain() } }
                    Button("Send again") { Task { await model.resend(entryID) } }
                }
            }
        }
    }
}

/// One line at rest, growing; Return sends; ⌘. stops (04-design-brief.md §7, the shortcut list to confirm).
struct ComposerView: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        @Bindable var model = model
        HStack(alignment: .bottom, spacing: 8) {
            TextField("Message Karga", text: $model.draft, axis: .vertical)
                .lineLimit(1...10)
                .textFieldStyle(.roundedBorder)
                .onSubmit { send() }
                .accessibilityIdentifier("karga.composer")
            if model.isStreaming {
                Button("Stop") {
                    Task { await model.stop() }
                }
                .keyboardShortcut(".", modifiers: .command)
                .accessibilityIdentifier("karga.stop")
            }
            Button("Send", action: send)
                .keyboardShortcut(.return, modifiers: [])
                .disabled(!model.canSend)
                .accessibilityIdentifier("karga.send")
        }
        .padding(8)
    }

    private func send() {
        let text = model.draft
        Task { await model.send(text) }
    }
}

/// The pairing prompt: a `karga-pair://` code from `karga pair`, in the server's own words on a refusal.
struct PairingView: View {
    @Environment(AppModel.self) private var model
    @State private var code = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Pair this Mac with Karga")
                .font(.title2)
                .accessibilityIdentifier("karga.pairing")
            Text("Run `karga pair` on your server and paste the code it prints.")
                .foregroundStyle(.secondary)
            TextField("karga-pair://…", text: $code)
                .textFieldStyle(.roundedBorder)
                .onSubmit { pair() }
                .accessibilityIdentifier("karga.pairing.code")
            HStack {
                Button("Pair", action: pair)
                    .disabled(code.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    .accessibilityIdentifier("karga.pairing.submit")
                if case .failed(let message) = model.pairing {
                    Text(message)
                        .foregroundStyle(.secondary)
                        .accessibilityIdentifier("karga.pairing.failure")
                }
            }
        }
        .frame(maxWidth: 480)
        .padding()
    }

    private func pair() {
        let code = code.trimmingCharacters(in: .whitespacesAndNewlines)
        Task { await model.pair(code: code) }
    }
}
