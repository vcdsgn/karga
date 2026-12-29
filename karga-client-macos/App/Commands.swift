import KargaKit
import SwiftUI

/// What the menu bar and the sidebar's own menu both ask the window for.
@MainActor
@Observable
final class WindowActions {
    var renaming: SessionListRow?
    var deleting: SessionListRow?
    /// Counts the times Find Chats was chosen: the sidebar takes the keyboard to its field.
    var searches = 0
}

/// The menu bar (M41): what is built, each command with its key. ⌘⌫ of the frame is not Delete Chat's: in the composer it
/// clears the line, as everywhere on a Mac, and a menu's key would win over it.
struct KargaCommands: Commands {
    let model: AppModel
    let actions: WindowActions
    @Environment(\.openWindow) private var openWindow
    @Environment(\.openURL) private var openURL

    private var chat: SessionListRow? { model.chats.first { $0.id == model.state.chatId } }
    private var isPaired: Bool { model.serverLabel != nil }
    private var canChange: Bool { chat != nil && model.link == .connected }

    var body: some Commands {
        CommandGroup(replacing: .newItem) {
            Button("New Chat") { Task { await model.newChat() } }
                .keyboardShortcut("n")
                .disabled(!isPaired)
        }
        CommandGroup(after: .textEditing) {
            Button("Find Chats…") { actions.searches += 1 }
                .keyboardShortcut("f", modifiers: [.command, .shift])
                .disabled(!isPaired)
        }
        SidebarCommands()
        CommandMenu("Chat") {
            Button("Send") { Task { await model.send(model.draft) } }
                .keyboardShortcut(.return)
                .disabled(!model.canSend)
            Button("Stop Reply") { Task { await model.stop() } }
                .keyboardShortcut(".")
                .disabled(!model.isStreaming)
            Divider()
            Button("Rename…") { actions.renaming = chat }.disabled(!canChange)
            if model.pinsAndBranches {
                Button(chat?.pinned == true ? "Unpin" : "Pin") { change(.pin(chat?.pinned != true)) }.disabled(!canChange)
                Button("Branch from Here") { change(.branch) }.disabled(!canChange)
            }
            Button("Delete Chat…") { actions.deleting = chat }.disabled(!canChange)
        }
        CommandGroup(replacing: .help) {
            Button("Keyboard Shortcuts") { openWindow(id: ShortcutsView.window) }
                .keyboardShortcut("/")
            Divider()
            link("Privacy Policy", "https://karga.dev/privacy/")
            link("Report a Problem…", "https://github.com/vcdsgn/karga/issues")
        }
    }

    private func change(_ write: ChatWrite) {
        guard let chat else { return }
        Task { await model.write(write, to: chat) }
    }

    @ViewBuilder
    private func link(_ title: String, _ address: String) -> some View {
        if let url = URL(string: address) { Button(title) { openURL(url) } }
    }
}

/// Every key, in one small window (M41.08).
struct ShortcutsView: View {
    static let window = "karga.shortcuts"
    private static let keys = [
        ("New chat", "⌘N"), ("Send", "↩ or ⌘↩"), ("New line", "⇧↩"), ("Stop reply", "⌘."), ("Find chats", "⇧⌘F"),
        ("Hide sidebar", "⌃⌘S"), ("Settings", "⌘,"), ("Keyboard shortcuts", "⌘/"),
    ]

    var body: some View {
        VStack(spacing: 0) {
            ForEach(Self.keys, id: \.0) { name, keys in
                HStack {
                    Text(name).foregroundStyle(Color.Text.primary)
                    Spacer()
                    Text(keys).foregroundStyle(Color.Text.secondary)
                }
                .kargaType(.control)
                .frame(height: 30)
                .accessibilityElement(children: .combine)
            }
        }
        .padding(20)
        .frame(width: 340)
        .accessibilityIdentifier("karga.shortcuts")
    }
}
