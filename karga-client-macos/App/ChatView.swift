import AppKit
import KargaKit
import SwiftUI

/// The chat: a status line in words (M42: never colour alone), the transcript, the composer.
struct ChatView: View {
    @Environment(AppModel.self) private var model
    /// What a scroll bar that is always there takes from the transcript: the composer keeps the column's middle.
    @State private var gutter: CGFloat = 0

    var body: some View {
        VStack(spacing: 0) {
            StatusBar().padding(.trailing, gutter)
            TranscriptView(gutter: $gutter)
            ComposerView().padding(.trailing, gutter)
        }
        .background(Color.Surface.canvas)
        .navigationTitle(model.state.isNewChat ? "New chat" : model.state.title ?? "Karga")
        .navigationSubtitle(model.serverName.map { "\(model.speaker) · \($0)" } ?? "")
        .toolbarBackground(.hidden, for: .windowToolbar)
        .toolbar {
            Button("New chat", systemImage: "square.and.pencil") { Task { await model.newChat() } }
                .accessibilityIdentifier("karga.newchat")
        }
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
                .foregroundStyle(Color.Text.secondary)
                .frame(maxWidth: KargaLayout.column, alignment: .leading)
                .padding(.horizontal, KargaLayout.sidePadding)
                .padding(.vertical, 6)
                .accessibilityIdentifier("karga.status")
        }
        if let title = model.state.continueTitle {
            HStack {
                Text("Continue: \(title)")
                    .font(.callout)
                    .foregroundStyle(Color.Text.secondary)
                if let chat = model.chats.first(where: { $0.title == title || $0.id == model.state.chatId }) ?? model.chats.first(where: { $0.title == title }) {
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
    }
}

/// The transcript: what `ChatItem` says, then the cards that wait for an answer.
/// The window keeps one place in it (`TranscriptFollow`): at the end it moves with the transcript — the live rows
/// replacing the cached ones, the next piece of a reply, a new row — and above the end it stays where the reader
/// left it (F4).
struct TranscriptView: View {
    @Environment(AppModel.self) private var model
    @Binding var gutter: CGFloat
    @State private var follow = TranscriptFollow()
    @State private var viewportWidth: CGFloat = 0
    @State private var viewportHeight: CGFloat = 0
    /// The content's frame the last time the window looked, and the one a scroll was asked against.
    @State private var contentFrame: CGRect?
    @State private var askedFrame: CGRect?

    private static let space = "karga.transcript"
    private static let end = "karga.end"
    /// Rows are laid out for real, so a long chat opens on its newest ones; the rest is a click away.
    private static let page = 80
    @State private var limit = TranscriptView.page

    private var hidden: Int { max(0, model.items.count - limit) }

    /// How far short of the end still counts as the end: a row's padding and rounding.
    private static let slack: CGFloat = 24

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                // rows are laid out for real: a lazy stack only estimates a long row, and a scroll to the end lands short
                VStack(alignment: .leading, spacing: 14) {
                    if model.state.isNewChat, model.state.transcript.rows.isEmpty {
                        NewChatHome()
                            .frame(maxWidth: .infinity, minHeight: max(0, viewportHeight - 40))
                    }
                    if hidden > 0 {
                        CardButton("Show earlier messages", kind: .link) {
                            let first = model.items.dropFirst(hidden).first?.id
                            limit += Self.page
                            // what was on top stays where the reader looks
                            Task { @MainActor in proxy.scrollTo(first, anchor: .top) }
                        }
                        .frame(maxWidth: .infinity)
                        .accessibilityIdentifier("karga.earlier")
                    }
                    ForEach(model.items.dropFirst(hidden)) { item in
                        ChatItemView(item: item).id(item.id)
                    }
                    ForEach(model.state.openRequests, id: \.id) { entry in
                        PromptCard(entry: entry).id(entry.id)
                    }
                    if let note = model.state.settledNote {
                        Text(note).kargaType(.caption).foregroundStyle(Color.Text.secondary).accessibilityIdentifier("karga.settled")
                    }
                    Color.clear.frame(height: 1).id(Self.end)
                }
                .frame(maxWidth: KargaLayout.column, alignment: .leading)
                .padding(.vertical, 20)
                .padding(.horizontal, KargaLayout.sidePadding)
                // a short chat stands on the composer, as in the frames
                .frame(maxWidth: .infinity, minHeight: viewportHeight, alignment: .bottom)
                .background {
                    // The content's place in the scroll view's own space. It is observed here, on the reader itself:
                    // measured on macOS 27, a preference raised inside a scroll view is seen by nobody, not even by
                    // the content's own handler.
                    GeometryReader { geometry in
                        Color.clear.onChange(of: geometry.frame(in: .named(Self.space)), initial: true) { _, frame in
                            place(in: proxy, frame: frame, viewport: viewportHeight)
                        }
                    }
                }
            }
            .coordinateSpace(name: Self.space)
            .background {
                GeometryReader { geometry in
                    Color.clear.onChange(of: geometry.size.width, initial: true) { _, width in
                        viewportWidth = width
                        if let frame = contentFrame { gutter = max(0, width - frame.width) }
                    }
                    .onChange(of: geometry.size.height, initial: true) { _, height in
                        viewportHeight = height
                        // A shorter window — a draft grown to more lines, a resized window — takes the end out of
                        // view without touching the content: look again.
                        if let frame = contentFrame { place(in: proxy, frame: frame, viewport: height) }
                    }
                }
            }
            .accessibilityIdentifier("karga.transcript")
            .onChange(of: model.state.chatId) {
                limit = Self.page
                follow = TranscriptFollow()
            }
        }
    }

    /// The content is in its place (this runs after layout, never before the new rows are there). The window moved
    /// over the content when its origin shifted: the reader scrolled, or a smaller content pulled it back. A turn in
    /// flight or a new row below the fold moves nothing, so a window on the end asks to be taken to it again.
    private func place(in proxy: ScrollViewProxy, frame: CGRect, viewport: CGFloat) {
        let moved = contentFrame.map { $0.origin.y != frame.origin.y } ?? false
        contentFrame = frame
        if viewportWidth > 0 { gutter = max(0, viewportWidth - frame.width) }
        follow.changed(moved: moved, atEnd: frame.maxY <= viewport + Self.slack)
        guard follow.follows, !model.readingHistory else { return }
        guard frame.maxY > viewport + Self.slack, !model.items.isEmpty || !model.state.openRequests.isEmpty else { return }
        withAnimation(.none) { proxy.scrollTo(Self.end, anchor: .bottom) }
        guard askedFrame == nil else { return }
        askedFrame = frame
        // A scroll asked for before the rows were in their place lands nowhere: look once more a moment on.
        Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(150))
            lookAgain(in: proxy)
        }
    }

    private func lookAgain(in proxy: ScrollViewProxy) {
        defer { askedFrame = nil }
        guard follow.follows, !model.readingHistory, let frame = contentFrame, frame == askedFrame else { return }
        guard frame.maxY > viewportHeight + Self.slack, !model.items.isEmpty || !model.state.openRequests.isEmpty else { return }
        withAnimation(.none) { proxy.scrollTo(Self.end, anchor: .bottom) }
    }
}

/// One line at rest, growing; Return sends; ⌘. stops.
struct ComposerView: View {
    @Environment(AppModel.self) private var model

    private var hint: String {
        model.isStreaming ? "Queue a message" : "Message \(model.speaker)"
    }

    var body: some View {
        @Bindable var model = model
        HStack(alignment: .bottom, spacing: 6) {
            TextField("", text: $model.draft, prompt: Text(hint).foregroundStyle(Color.Text.tertiary), axis: .vertical)
                .accessibilityLabel(hint)
                // Return is the field's own (`onSubmit`), never a shortcut of the button: a shortcut takes the key before an
                // input method that is composing a word with it
                .onKeyPress(keys: [.return], phases: .down) { press in
                    guard press.modifiers.contains(.shift) else { return .ignored }
                    NSApp.sendAction(#selector(NSResponder.insertNewlineIgnoringFieldEditor(_:)), to: nil, from: nil)
                    return .handled
                }
                .lineLimit(1...10)
                .textFieldStyle(.plain)
                .kargaType(.body)
                .foregroundStyle(Color.Text.primary)
                .padding(.vertical, 4)
                .padding(.leading, 10)
                .onSubmit { send() }
                .accessibilityIdentifier("karga.composer")
            if model.isStreaming {
                RoundButton(label: "Stop", icon: "stop.fill", fill: .Fill.inverse, ink: .Icon.inverse) {
                    Task { await model.stop() }
                }
                .keyboardShortcut(".", modifiers: .command)
                .accessibilityIdentifier("karga.stop")
            }
            if !model.isStreaming || model.canSend {
                RoundButton(label: "Send", icon: "arrow.up", fill: .Accent.default, ink: .Icon.onAccent, action: send)
                    .disabled(!model.canSend)
                    .accessibilityIdentifier("karga.send")
            }
        }
        .padding(6)
        .background(Color.Surface.raised, in: .rect(cornerRadius: 22))
        .overlay { RoundedRectangle(cornerRadius: 22).strokeBorder(Color.Border.default) }
        .frame(maxWidth: KargaLayout.column)
        .padding(.horizontal, KargaLayout.sidePadding)
        .padding(.top, 10)
        .padding(.bottom, 18)
    }

    private func send() {
        guard model.canSend else { return }
        let text = model.draft
        Task { await model.send(text) }
    }
}

private struct RoundButton: View {
    let label: String
    let icon: String
    let fill: Color
    let ink: Color
    let action: () -> Void
    @Environment(\.isEnabled) private var isEnabled

    var body: some View {
        Button(action: action) {
            Image(systemName: icon)
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(ink)
                .frame(width: 28, height: 28)
                .background(fill, in: .circle)
                .opacity(isEnabled ? 1 : 0.4)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
        .help(label)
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
                .foregroundStyle(Color.Text.secondary)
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
                        .foregroundStyle(Color.Text.secondary)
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
