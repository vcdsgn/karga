import KargaKit
import SwiftUI

/// One line of the chat (`ChatItem`), as the library's components draw it.
struct ChatItemView: View {
    let item: ChatItem

    var body: some View {
        switch item {
        case .user(let row): UserMessage(row: row)
        case .reply(_, let text, let isLast, let prompt):
            VStack(alignment: .leading, spacing: 8) {
                ReplyView(text: text)
                if isLast { ReplyActions(text: text, prompt: prompt) }
            }
            .accessibilityElement(children: .contain)
            .accessibilityLabel("Hermes")
        case .reasoning(_, let text): ReasoningRow(title: "Thought", isThinking: false, text: text)
        case .tool(_, let tool): ToolRow(tool: tool)
        case .notice(_, let headline, let detail): QuietNotice(headline: headline, detail: detail)
        case .failed(_, let reason, let prompt):
            NoticeCard(icon: "exclamationmark.triangle", tone: .Icon.danger, title: "Reply failed", detail: reason, prompt: prompt)
                .accessibilityIdentifier("karga.failed")
        case .interrupted(_, let prompt):
            NoticeCard(icon: "stop.circle", tone: .Icon.secondary, title: "Reply interrupted", detail: "Your message is still here.", prompt: prompt)
                .accessibilityIdentifier("karga.interrupted")
        case .working(_, let line, let reasoning):
            VStack(alignment: .leading, spacing: 4) {
                ReasoningRow(title: "Thinking…", isThinking: true, text: reasoning)
                if let line {
                    Text(line)
                        .kargaType(.caption)
                        .foregroundStyle(Color.Text.secondary)
                        .lineLimit(2)
                        .accessibilityIdentifier("karga.wait")
                }
            }
        }
    }
}

/// `Message / User`: the bubble, and under it what is not sure of it yet.
private struct UserMessage: View {
    let row: TranscriptRow
    @Environment(AppModel.self) private var model

    var body: some View {
        VStack(alignment: .trailing, spacing: 5) {
            Text(row.text)
                .kargaType(.body)
                .foregroundStyle(Color.Text.primary)
                .textSelection(.enabled)
                // whole, however narrow the bubble: offered less height, a text ends in "…"
                .fixedSize(horizontal: false, vertical: true)
                .padding(.vertical, 9)
                .padding(.horizontal, 14)
                .background(row.state == .waiting ? .clear : Color.Surface.bubble, in: .rect(cornerRadius: 17))
                .overlay { if row.state == .waiting { RoundedRectangle(cornerRadius: 17).strokeBorder(Color.Border.default, style: StrokeStyle(lineWidth: 1, dash: [3, 3])) } }
                .frame(maxWidth: KargaLayout.bubble, alignment: .trailing)
            if row.state != .confirmed { delivery.padding(.trailing, 6) }
        }
        .frame(maxWidth: .infinity, alignment: .trailing)
        .accessibilityElement(children: .contain)
        .accessibilityLabel("You")
    }

    @ViewBuilder
    private var delivery: some View {
        switch row.state {
        case .confirmed: EmptyView()
        case .waiting:
            HStack(spacing: 10) {
                words(model.state.isLive ? "Queued · sends after this reply" : "Not sent yet · goes when you’re connected",
                      model.state.isLive ? "text.line.last.and.arrowtriangle.forward" : "clock")
                    .accessibilityIdentifier("karga.waiting")
                if let entryID = row.entryID {
                    link("Edit") { await model.edit(waiting: entryID) }
                }
            }
        case .pending: words("Sending…", "clock")
        case .checking: words("Delivery unknown · checking the server", "questionmark.circle")
        case .notSent:
            HStack(spacing: 10) {
                words("Not sent", "exclamationmark.circle", .Accent.danger)
                if let entryID = row.entryID {
                    link("Retry") { await model.resend(entryID) }
                    link("Remove") { await model.dismiss(entryID) }
                }
            }
        case .unknown:
            HStack(spacing: 10) {
                words("Delivery unknown", "questionmark.circle")
                if let entryID = row.entryID {
                    link("Check again") { await model.checkAgain() }
                    link("Send again") { await model.resend(entryID) }
                }
            }
        }
    }

    private func words(_ text: String, _ icon: String, _ colour: Color = .Text.secondary) -> some View {
        HStack(spacing: 5) {
            Image(systemName: icon).font(.system(size: 10))
            Text(text)
        }
        .kargaType(.caption)
        .foregroundStyle(colour)
    }

    private func link(_ title: String, _ action: @escaping @MainActor () async -> Void) -> some View {
        Button(title) { Task { await action() } }
            .buttonStyle(.plain)
            .kargaType(.controlEmphasized)
            .foregroundStyle(Color.Text.link)
    }
}

/// `Message actions`. Branch and More come with BL-82.
private struct ReplyActions: View {
    let text: String
    let prompt: String?
    @Environment(AppModel.self) private var model
    @State private var isCopied = false

    var body: some View {
        HStack(spacing: 2) {
            action("Copy", isCopied ? "checkmark" : "square.on.square") {
                Pasteboard.copy(text)
                isCopied = true
                Task {
                    try? await Task.sleep(for: .seconds(2))
                    isCopied = false
                }
            }
            if let prompt {
                action("Retry", "arrow.clockwise") { Task { await model.retry(prompt) } }
                    .disabled(!model.state.isLive || model.isStreaming)
            }
        }
    }

    private func action(_ label: String, _ icon: String, _ run: @escaping () -> Void) -> some View {
        Button(action: run) {
            Image(systemName: icon)
                .font(.system(size: 12))
                .foregroundStyle(Color.Icon.secondary)
                .frame(width: 22, height: 22)
                .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
        .help(label)
    }
}

/// `Reasoning row`.
private struct ReasoningRow: View {
    let title: String
    let isThinking: Bool
    let text: String
    @State private var isOpen = false

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Button { isOpen.toggle() } label: {
                HStack(spacing: 6) {
                    Image(systemName: "sparkles").font(.system(size: 12)).frame(width: 14, height: 14)
                    Text(title).kargaType(.calloutEmphasized)
                    if !text.isEmpty {
                        Image(systemName: "chevron.right").font(.system(size: 9, weight: .semibold)).rotationEffect(.degrees(isOpen ? 90 : 0))
                    }
                }
                .foregroundStyle(isThinking ? Color.Text.primary : .Text.secondary)
                .frame(height: 22)
                .contentShape(.rect)
            }
            .buttonStyle(.plain)
            .disabled(text.isEmpty)
            if isOpen, !text.isEmpty {
                HStack(spacing: 10) {
                    RoundedRectangle(cornerRadius: 1).fill(Color.Border.default).frame(width: 2)
                    Text(text)
                        .kargaType(.callout)
                        .foregroundStyle(Color.Text.secondary)
                        .textSelection(.enabled)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .fixedSize(horizontal: false, vertical: true)
                .padding(.leading, 6)
            }
        }
    }
}

/// `Tool row`, and under it, open, what the call was given and what came back (M10.03).
private struct ToolRow: View {
    let tool: ToolRun
    @State private var isOpen = false

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Button { isOpen.toggle() } label: {
                HStack(spacing: 9) {
                    state.frame(width: 14, height: 14)
                    Image(systemName: tool.isCommand ? "terminal" : "doc.text").font(.system(size: 11)).foregroundStyle(Color.Icon.secondary).frame(width: 14)
                    Text(tool.title).kargaType(.control).foregroundStyle(Color.Text.primary).lineLimit(1).truncationMode(.middle)
                    Spacer(minLength: 0)
                    Text(tool.meta).kargaType(.caption).foregroundStyle(tool.state == .failed ? Color.Accent.danger : .Text.tertiary)
                    Image(systemName: "chevron.right").font(.system(size: 9, weight: .semibold)).foregroundStyle(Color.Icon.secondary)
                        .rotationEffect(.degrees(isOpen ? 90 : 0))
                }
                .padding(.horizontal, 10)
                .frame(height: 34)
                .background(Color.Surface.card, in: .rect(cornerRadius: 9))
                .overlay { RoundedRectangle(cornerRadius: 9).strokeBorder(Color.Border.subtle) }
                .contentShape(.rect)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("\(tool.title), \(words)")
            .accessibilityIdentifier("karga.tool")
            if isOpen {
                Text("Input").kargaType(.caption).foregroundStyle(Color.Text.secondary)
                CodeBlock(language: tool.isCommand ? "shell" : tool.name, text: tool.input.isEmpty ? "No input" : tool.input, maxHeight: 200)
                if tool.state != .running {
                    Text("Output").kargaType(.caption).foregroundStyle(Color.Text.secondary)
                    CodeBlock(language: "text", text: output, maxHeight: 280)
                }
            }
        }
    }

    private var output: String {
        guard let output = tool.output else { return tool.state == .stopped ? "Stopped before it answered." : "The output is not kept in this chat." }
        return output.isEmpty ? "No output" : output
    }

    private var words: String {
        switch tool.state {
        case .running: "running"
        case .done: "done"
        case .failed: "failed"
        case .stopped: "stopped"
        }
    }

    @ViewBuilder
    private var state: some View {
        switch tool.state {
        case .running: ProgressView().controlSize(.mini)
        case .done: Image(systemName: "checkmark").font(.system(size: 10, weight: .semibold)).foregroundStyle(Color.Icon.success)
        case .failed: Image(systemName: "xmark").font(.system(size: 10, weight: .semibold)).foregroundStyle(Color.Icon.danger)
        case .stopped: Image(systemName: "stop.fill").font(.system(size: 9)).foregroundStyle(Color.Icon.secondary)
        }
    }
}

/// A machine's note: a quiet line, the rest on a click.
private struct QuietNotice: View {
    let headline: String
    let detail: String?
    @State private var isOpen = false

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Button { isOpen.toggle() } label: {
                HStack(spacing: 6) {
                    Text(headline).lineLimit(isOpen ? nil : 1)
                    if detail != nil { Image(systemName: "chevron.right").font(.system(size: 8, weight: .semibold)).rotationEffect(.degrees(isOpen ? 90 : 0)) }
                }
                .contentShape(.rect)
            }
            .buttonStyle(.plain)
            .disabled(detail == nil)
            if isOpen, let detail {
                Text(detail).textSelection(.enabled).fixedSize(horizontal: false, vertical: true)
            }
        }
        .kargaType(.caption)
        .foregroundStyle(Color.Text.secondary)
    }
}

/// `Notice`, with Retry where there is a message to send again.
private struct NoticeCard: View {
    let icon: String
    let tone: Color
    let title: String
    let detail: String
    let prompt: String?
    @Environment(AppModel.self) private var model

    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: icon).font(.system(size: 13)).foregroundStyle(tone).frame(width: 15)
            VStack(alignment: .leading, spacing: 1) {
                Text(title).kargaType(.controlEmphasized).foregroundStyle(Color.Text.primary)
                Text(detail).kargaType(.callout).foregroundStyle(Color.Text.secondary).textSelection(.enabled).fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 0)
            if let prompt {
                CardButton("Retry") { Task { await model.retry(prompt) } }
                    .disabled(!model.state.isLive || model.isStreaming)
            }
        }
        .padding(.init(top: 9, leading: 12, bottom: 9, trailing: 10))
        .background(Color.Surface.card, in: .rect(cornerRadius: 10))
        .overlay { RoundedRectangle(cornerRadius: 10).strokeBorder(Color.Border.subtle) }
        .accessibilityElement(children: .contain)
    }
}

/// `Button`: primary, secondary or a plain link.
struct CardButton: View {
    enum Kind { case primary, secondary, link }

    let title: String
    var kind: Kind
    let action: () -> Void
    @Environment(\.isEnabled) private var isEnabled

    init(_ title: String, kind: Kind = .secondary, action: @escaping () -> Void) {
        self.title = title
        self.kind = kind
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            Text(title)
                .kargaType(.controlEmphasized)
                .foregroundStyle(kind == .primary ? Color.Text.onAccent : kind == .link ? .Text.link : .Text.primary)
                .padding(.horizontal, kind == .link ? 4 : 14)
                .frame(height: 28)
                .background(kind == .primary ? Color.Accent.default : kind == .link ? .clear : .Surface.control, in: .capsule)
                .overlay { if kind == .secondary { Capsule().strokeBorder(Color.Border.subtle) } }
                .contentShape(.capsule)
                .opacity(isEnabled ? 1 : 0.4)
        }
        .buttonStyle(.plain)
    }
}
