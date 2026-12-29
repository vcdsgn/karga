import KargaKit
import SwiftUI

/// The connection above the composer, only while there is none (M26): a pill for a moment's loss, words and an action for
/// one that lasts, and "Back online" when it was worth saying.
struct ConnectionNote: View {
    /// A loss this long is no blink any more.
    private static let patience: Duration = .seconds(10)

    @Environment(AppModel.self) private var model
    @State private var isShown = false
    @State private var lasts = false
    @State private var isBack = false

    private var server: String { model.serverName ?? "the server" }

    var body: some View {
        // a stack, not a group: an empty group never appears, and its task never runs
        VStack(spacing: 0) {
            if model.link == .connected {
                if isBack { pill("Back online", "checkmark", .Accent.success) }
            } else if isShown {
                note
            }
        }
        .frame(maxWidth: KargaLayout.column)
        .padding(.horizontal, KargaLayout.sidePadding)
        .task(id: model.link == .connected) { await follow() }
    }

    private func follow() async {
        if model.link == .connected {
            isBack = lasts
            (isShown, lasts) = (false, false)
            guard isBack else { return }
            try? await Task.sleep(for: .seconds(3))
            isBack = false
        } else {
            isBack = false
            // a connection that comes in a moment needs no word
            try? await Task.sleep(for: .milliseconds(700))
            guard !Task.isCancelled else { return }
            isShown = true
            try? await Task.sleep(for: Self.patience)
            guard !Task.isCancelled else { return }
            lasts = true
        }
    }

    @ViewBuilder
    private var note: some View {
        switch model.state.trouble {
        case .offline:
            notice("wifi.slash", "You’re offline", "\(since)Drafts stay on this Mac until you reconnect.")
        case .unpaired:
            notice("exclamationmark.triangle", "\(server) no longer knows this Mac", "It was unpaired there. Pair it again to go on.") {
                Button("Pair Again") {
                    Task {
                        await model.unpair()
                        model.askForLink()
                    }
                }
            }
        case .hermesDown where lasts:
            notice("exclamationmark.triangle", "Hermes isn’t answering on \(server)", "\(server) is online, but Hermes stopped. Restart it on \(server), then try again.") { again }
        case _ where lasts:
            notice("wifi.exclamationmark", "Can’t reach \(server)", "Make sure \(server) is on and that this Mac is on your tailnet.") { again }
        default:
            pill(model.lastLiveAt == nil ? "Connecting to \(server)…" : "Reconnecting to \(server)…", "arrow.triangle.2.circlepath", .Icon.secondary)
        }
    }

    private var since: String {
        guard let time = model.lastLiveAt ?? model.state.cachedAt else { return "" }
        return "Chats are from \(time.formatted(date: Calendar.current.isDateInToday(time) ? .omitted : .abbreviated, time: .shortened)). "
    }

    private var again: some View {
        Button("Try again") { Task { await model.tryAgain() } }.accessibilityIdentifier("karga.tryagain")
    }

    private func notice(_ icon: String, _ title: String, _ detail: String, @ViewBuilder action: () -> some View = { EmptyView() }) -> some View {
        ActionNotice(icon: icon, title: title, detail: detail) { action().buttonStyle(PillButtonStyle()) }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("karga.status")
    }

    private func pill(_ words: String, _ icon: String, _ ink: Color) -> some View {
        HStack(spacing: 7) {
            Image(systemName: icon).font(.system(size: 11)).foregroundStyle(ink).accessibilityHidden(true)
            Text(words).kargaType(.calloutEmphasized).foregroundStyle(Color.Text.primary)
        }
        .padding(.init(top: 0, leading: 10, bottom: 0, trailing: 12))
        .frame(height: 28)
        .background(Color.Surface.raised, in: .capsule)
        .overlay { Capsule().strokeBorder(Color.Border.subtle) }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("karga.status")
    }
}

/// The open chat went on another device (M42.07).
struct DeletedChatView: View {
    var body: some View {
        VStack(spacing: 14) {
            Image(.crow).resizable().frame(width: 64, height: 64).accessibilityHidden(true)
            VStack(spacing: 6) {
                Text("This chat was deleted").kargaType(.title1).foregroundStyle(Color.Text.primary)
                Text("It was deleted on another device. Nothing else changed.").kargaType(.callout).foregroundStyle(Color.Text.secondary)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("karga.deleted")
    }
}
