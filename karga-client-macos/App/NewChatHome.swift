import KargaKit
import SwiftUI

/// An empty chat: the crow and four ways to begin (M06.01, M45.04).
struct NewChatHome: View {
    private struct Suggestion: Identifiable {
        let icon: String
        let title: String
        let detail: String
        var id: String { title }
    }

    private static let suggestions = [
        Suggestion(icon: "server.rack", title: "Check last night’s backup", detail: "Status, size and anything that failed"),
        Suggestion(icon: "gauge.with.dots.needle.33percent", title: "Free up disk space", detail: "Find what’s safe to remove"),
        Suggestion(icon: "doc.text", title: "Summarize today’s logs", detail: "Errors and warnings only"),
        Suggestion(icon: "sparkles", title: "Plan the release", detail: "Turn notes into a checklist"),
    ]

    @Environment(AppModel.self) private var model

    var body: some View {
        VStack(spacing: 22) {
            Image(.crow)
                .resizable()
                .frame(width: 64, height: 64)
                .accessibilityHidden(true)
            VStack(spacing: 6) {
                Text(model.chats.isEmpty ? "No chats yet" : "What should \(model.speaker) do?")
                    .kargaType(.title1)
                    .foregroundStyle(Color.Text.primary)
                    .accessibilityIdentifier("karga.home")
                Text(model.chats.isEmpty ? "Start one below. Chats from your other devices appear here too." : "Hermes runs on \(model.serverName ?? "your server").")
                    .kargaType(.callout)
                    .foregroundStyle(Color.Text.secondary)
            }
            LazyVGrid(columns: [GridItem(spacing: 10), GridItem(spacing: 10)], spacing: 10) {
                ForEach(Self.suggestions) { suggestion in
                    Button {
                        model.draft = "\(suggestion.title): \(suggestion.detail.prefix(1).lowercased())\(suggestion.detail.dropFirst())."
                    } label: {
                        label(suggestion)
                    }
                    .buttonStyle(.plain)
                }
            }
            .frame(maxWidth: 620)
        }
        .multilineTextAlignment(.center)
        .padding(.vertical, 20)
    }

    private func label(_ suggestion: Suggestion) -> some View {
        HStack(alignment: .top, spacing: 10) {
            Image(systemName: suggestion.icon)
                .font(.system(size: 13))
                .foregroundStyle(Color.Icon.secondary)
                .frame(width: 15, height: 15)
            VStack(alignment: .leading, spacing: 2) {
                Text(suggestion.title)
                    .kargaType(.controlEmphasized)
                    .foregroundStyle(Color.Text.primary)
                Text(suggestion.detail)
                    .kargaType(.caption)
                    .foregroundStyle(Color.Text.secondary)
            }
            .multilineTextAlignment(.leading)
            Spacer(minLength: 0)
        }
        .padding(.init(top: 11, leading: 12, bottom: 11, trailing: 12))
        .background(Color.Surface.card, in: .rect(cornerRadius: 12))
        .overlay { RoundedRectangle(cornerRadius: 12).strokeBorder(Color.Border.subtle) }
        .contentShape(.rect)
    }
}
