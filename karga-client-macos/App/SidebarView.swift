import KargaKit
import SwiftUI

/// The sidebar (M40.01): search, the chats by day, the server and its state.
struct SidebarView: View {
    /// The row of a chat Hermes does not know yet.
    private static let newChat = "karga.new"

    @Environment(AppModel.self) private var model
    @State private var selection: String?
    @State private var query = ""
    @State private var newTitle = ""
    @Environment(WindowActions.self) private var actions

    private var shown: String? {
        model.state.isNewChat ? Self.newChat : model.state.chatId
    }

    var body: some View {
        @Bindable var actions = actions
        let sections = ChatSection.sections(of: model.chats, matching: query)
        VStack(spacing: 0) {
            SearchField(query: $query)
                .padding(.init(top: 2, leading: 14, bottom: 8, trailing: 14))
            if model.chatsAreStale {
                StaleListLine(isEmpty: model.chats.isEmpty)
            }
            List(selection: $selection) {
                if let roster = model.roster, roster.bots.count > 1, query.isEmpty {
                    Section {
                        ForEach(roster.bots) { BotRow(bot: $0, isShown: $0.name == model.botName) }
                    } header: {
                        Text("Bots").kargaType(.sectionHeader).foregroundStyle(Color.Text.tertiary)
                    }
                }
                if model.state.isNewChat, query.isEmpty, !sections.contains(where: { $0.day == .today }) {
                    Section { newChatRow } header: { header(.today) }
                }
                ForEach(sections) { section in
                    Section {
                        if model.state.isNewChat, query.isEmpty, section.day == .today { newChatRow }
                        ForEach(section.chats, id: \.id) { chat in
                            SidebarRow(title: chat.name ?? "Untitled", icon: section.day == .pinned ? "pin" : "bubble", isShown: chat.id == shown)
                                .tag(chat.id)
                                .contextMenu { menu(for: chat) }
                        }
                    } header: {
                        header(section.day)
                    }
                }
            }
            .listStyle(.sidebar)
            // before the overlay: an identifier on a container is handed down to its children and wins over theirs
            .accessibilityIdentifier("karga.sidebar")
            .overlay {
                if sections.isEmpty, !query.isEmpty {
                    Text("No chats match “\(query)”.")
                        .kargaType(.callout)
                        .foregroundStyle(Color.Text.secondary)
                        .padding(20)
                        .accessibilityIdentifier("karga.search.empty")
                }
            }
            ServerFoot()
        }
        .onAppear { selection = shown }
        .onChange(of: selection) {
            guard let selection, selection != shown, let chat = model.chats.first(where: { $0.id == selection }) else { return }
            Task { await model.select(chat) }
        }
        .onChange(of: shown) { selection = shown }
        .onChange(of: actions.renaming) { newTitle = actions.renaming?.name ?? newTitle }
        .onDeleteCommand {
            // ⌫ with the keyboard in the list; the question comes first, as from the menu
            if model.link == .connected { actions.deleting = model.chats.first { $0.id == selection } }
        }
        .alert("Rename chat", isPresented: isPresent($actions.renaming), presenting: actions.renaming) { chat in
            TextField("Title", text: $newTitle)
            Button("Cancel", role: .cancel) {}
            Button("Save") { change(chat, .rename(newTitle.trimmingCharacters(in: .whitespacesAndNewlines))) }
                .disabled(!canSave(newTitle, over: chat))
        }
        .alert("Delete “\(actions.deleting?.name ?? "")”?", isPresented: isPresent($actions.deleting), presenting: actions.deleting) { chat in
            Button("Cancel", role: .cancel) {}
            Button("Delete", role: .destructive) { change(chat, .delete) }
        } message: { _ in
            Text("It’s removed from \(model.serverName ?? "the server") and from every paired device. This can’t be undone.")
        }
    }

    @ViewBuilder
    private func menu(for chat: SessionListRow) -> some View {
        Group {
            Button("Rename…", systemImage: "pencil") { actions.renaming = chat }
            if model.pinsAndBranches {
                Button(chat.pinned == true ? "Unpin" : "Pin", systemImage: chat.pinned == true ? "pin.slash" : "pin") { change(chat, .pin(chat.pinned != true)) }
                Button("Branch", systemImage: "arrow.triangle.branch") { change(chat, .branch) }
            }
            Divider()
            Button("Delete…", systemImage: "trash", role: .destructive) { actions.deleting = chat }
        }
        .labelStyle(.titleAndIcon)
        .disabled(model.link != .connected)
    }

    private func change(_ chat: SessionListRow, _ write: ChatWrite) {
        Task { await model.write(write, to: chat) }
    }

    private func canSave(_ title: String, over chat: SessionListRow) -> Bool {
        let title = title.trimmingCharacters(in: .whitespacesAndNewlines)
        return !title.isEmpty && title != chat.title
    }

    private func isPresent<T>(_ value: Binding<T?>) -> Binding<Bool> {
        Binding { value.wrappedValue != nil } set: { if !$0 { value.wrappedValue = nil } }
    }

    private var newChatRow: some View {
        SidebarRow(title: "New chat", isShown: true).tag(Self.newChat)
    }

    private func header(_ day: ChatSection.Day) -> some View {
        Text(day.title)
            .kargaType(.sectionHeader)
            .foregroundStyle(Color.Text.tertiary)
    }
}

private struct SidebarRow: View {
    let title: String
    var icon = "bubble"
    let isShown: Bool

    var body: some View {
        HStack(spacing: 8) {
            Image(systemName: icon)
                .font(.system(size: 12))
                .foregroundStyle(isShown ? Color.Icon.onAccent : .Icon.secondary)
                .frame(width: 14, height: 14)
            Text(title)
                .kargaType(.control)
                .foregroundStyle(isShown ? Color.Text.onAccent : .Text.primary)
                .lineLimit(1)
        }
        .frame(height: 22)
        // the chat on screen keeps its blue while the composer has the keyboard, where the system's own mark goes grey
        .listRowBackground(RoundedRectangle(cornerRadius: 8).fill(isShown ? Color.Surface.selected : .clear).padding(.horizontal, 10))
        .accessibilityElement(children: .combine)
    }
}

/// One of the server's bots. Its look waits for frames of its own (BL-51): the picture is Android's `Bot avatar`, the
/// row the sidebar's own.
private struct BotRow: View {
    let bot: Bot
    let isShown: Bool
    @Environment(AppModel.self) private var model

    var body: some View {
        Button {
            Task { await model.switchBot(to: bot.name) }
        } label: {
            HStack(spacing: 8) {
                Text(bot.name.prefix(1).uppercased())
                    .kargaType(.caption)
                    .foregroundStyle(Color.Text.primary)
                    .frame(width: 20, height: 20)
                    .background(Color.Surface.control, in: .circle)
                    .overlay { Circle().strokeBorder(Color.Border.default) }
                Text(bot.name)
                    .kargaType(isShown ? .controlEmphasized : .control)
                    .foregroundStyle(Color.Text.primary)
                    .lineLimit(1)
                Spacer(minLength: 0)
                if !bot.isRunning {
                    Text("Not running").kargaType(.caption).foregroundStyle(Color.Text.secondary)
                } else if isShown {
                    Image(systemName: "checkmark").font(.system(size: 11, weight: .medium)).foregroundStyle(Color.Icon.primary)
                }
            }
            .frame(height: 22)
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .disabled(!bot.isRunning)
        .opacity(bot.isRunning ? 1 : 0.4)
        .selectionDisabled()
        .accessibilityLabel(bot.name)
        .accessibilityValue(bot.isRunning ? (isShown ? "On screen" : "") : "Not running")
        .accessibilityIdentifier("karga.bot.\(bot.name)")
    }
}

/// A list that could not be read never looks like an empty one (BL-25).
private struct StaleListLine: View {
    let isEmpty: Bool
    @Environment(AppModel.self) private var model

    var body: some View {
        HStack {
            Text(isEmpty ? "Couldn’t read your chats." : "These chats may be out of date.")
                .kargaType(.callout)
                .foregroundStyle(Color.Text.secondary)
            Spacer(minLength: 4)
            Button("Retry") { Task { await model.refreshChats() } }
                .controlSize(.small)
        }
        .padding(.init(top: 0, leading: 16, bottom: 8, trailing: 14))
        .accessibilityIdentifier("karga.chats.stale")
    }
}

private struct SearchField: View {
    @Binding var query: String
    @Environment(WindowActions.self) private var actions
    @FocusState private var isFocused: Bool

    var body: some View {
        HStack(spacing: 6) {
            Image(systemName: "magnifyingglass")
                .font(.system(size: 12))
                .foregroundStyle(Color.Icon.secondary)
                .accessibilityHidden(true)
            TextField("Search", text: $query)
                .textFieldStyle(.plain)
                .kargaType(.control)
                .focused($isFocused)
                .onChange(of: actions.searches) { isFocused = true }
                .onExitCommand { query = "" }
                .accessibilityIdentifier("karga.search")
            if !query.isEmpty {
                Button("Clear search", systemImage: "xmark.circle.fill") { query = "" }
                    .labelStyle(.iconOnly)
                    .buttonStyle(.plain)
                    .foregroundStyle(Color.Icon.secondary)
            }
        }
        .padding(.horizontal, 9)
        .frame(height: 28)
        .background(Color.Surface.control, in: .capsule)
    }
}

/// The server and its state, in words beside the dot.
private struct ServerFoot: View {
    @Environment(AppModel.self) private var model

    private var state: (words: String, colour: Color) {
        switch model.link {
        case .connected: ("\(model.speaker) · Connected", .Accent.success)
        case .connecting: ("Connecting…", .Accent.warning)
        case .offline: ("Not connected", .Icon.secondary)
        }
    }

    var body: some View {
        HStack(spacing: 9) {
            Circle()
                .fill(state.colour)
                .frame(width: 8, height: 8)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 0) {
                Text(model.serverName ?? "")
                    .kargaType(.calloutEmphasized)
                    .foregroundStyle(Color.Text.primary)
                    .accessibilityIdentifier("karga.server")
                Text(state.words)
                    .kargaType(.caption)
                    .foregroundStyle(Color.Text.secondary)
                    .accessibilityIdentifier("karga.server.state")
            }
            Spacer(minLength: 0)
            SettingsLink {
                Image(systemName: "gearshape")
                    .font(.system(size: 13))
                    .foregroundStyle(Color.Icon.secondary)
                    .frame(width: 28, height: 28)
                    .contentShape(.rect)
            }
            .buttonStyle(.plain)
            .help("Settings")
            .accessibilityLabel("Settings")
            .accessibilityIdentifier("karga.settings")
        }
        .lineLimit(1)
        .help(model.serverLabel ?? "")
        .padding(.init(top: 0, leading: 20, bottom: 0, trailing: 12))
        .frame(height: 48)
    }
}
