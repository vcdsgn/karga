import KargaKit
import SwiftUI

/// A request the bot waits on, in the transcript (M11, M12, M13).
struct PromptCard: View {
    let entry: OpenRequestEntry
    @Environment(AppModel.self) private var model

    var body: some View {
        switch entry.method {
        case ServerRequestMethods.approval:
            ApprovalCard(entry: entry, approval: entry.approval)
        case ServerRequestMethods.clarify where !(entry.clarify?.questions.isEmpty ?? true):
            ClarifyCard(entry: entry, questions: entry.clarify?.questions ?? [])
        case ServerRequestMethods.secret:
            let name = entry.params["env_var"]?.stringValue
            ValueCard(entry: entry, title: "\(model.speaker) needs \(name ?? "a secret")", request: entry.params["prompt"]?.stringValue,
                      detail: "It’s sent straight to your server and stored in Hermes’ secret store. It never appears in the chat.", send: "Save to server")
        case ServerRequestMethods.sudo, "display.install.sudo":
            ValueCard(entry: entry, title: "Password for sudo on \(model.serverName ?? "your server")", command: entry.params["command"]?.stringValue,
                      detail: "Used once and not stored.", send: "Send once")
        case ServerRequestMethods.vaultCode:
            ValueCard(entry: entry, title: "Code for \(entry.params["site"]?.stringValue ?? "a site")", request: entry.params["hint"]?.stringValue,
                      detail: "Used once and not stored.", send: "Send once")
        case ServerRequestMethods.vaultUnlockPrompt:
            ValueCard(entry: entry, title: "Unlock \(entry.params["display_name"]?.stringValue ?? "the vault")", detail: "The password goes to your server and is not stored on this Mac.", send: "Unlock")
        default:
            Card(icon: "questionmark.circle", title: "\(model.speaker) asks for something Karga can’t show yet") {
                HStack {
                    Spacer()
                    CardButton("Skip") { Task { _ = await model.declineUnsupported(entry) } }
                }
            }
        }
    }
}

private struct Card<Content: View>: View {
    let icon: String
    let title: String
    @ViewBuilder let content: Content

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 9) {
                Image(systemName: icon).font(.system(size: 14)).foregroundStyle(Color.Icon.accent).frame(width: 16, height: 16)
                Text(title).kargaType(.headline).foregroundStyle(Color.Text.primary).fixedSize(horizontal: false, vertical: true)
            }
            content
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color.Surface.card, in: .rect(cornerRadius: 14))
        .overlay { RoundedRectangle(cornerRadius: 14).strokeBorder(Color.Accent.default) }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("karga.prompt")
    }
}

/// An answer on its way, and one that did not arrive.
private struct Sending {
    var isBusy = false
    var hasFailed = false

    @MainActor
    static func run(_ state: Binding<Sending>, _ answer: @escaping @MainActor () async -> Bool) {
        state.wrappedValue = Sending(isBusy: true)
        Task { state.wrappedValue = Sending(isBusy: false, hasFailed: await !answer()) }
    }
}

private struct SendFailure: View {
    let sending: Sending

    var body: some View {
        if sending.hasFailed {
            Text("The answer didn’t reach your server. Try again.").kargaType(.callout).foregroundStyle(Color.Accent.danger)
        }
    }
}

private struct ChoiceRow: View {
    let title: String
    var detail: String?
    let isChosen: Bool
    let choose: () -> Void

    var body: some View {
        Button(action: choose) {
            HStack(spacing: 10) {
                Image(systemName: isChosen ? "largecircle.fill.circle" : "circle").font(.system(size: 14)).foregroundStyle(isChosen ? Color.Accent.default : .Icon.secondary)
                VStack(alignment: .leading, spacing: 1) {
                    Text(title).kargaType(.control).foregroundStyle(Color.Text.primary)
                    if let detail { Text(detail).kargaType(.callout).foregroundStyle(Color.Text.secondary) }
                }
                .multilineTextAlignment(.leading)
                .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
            }
            .padding(.vertical, 8)
            .padding(.horizontal, 12)
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(isChosen ? .isSelected : [])
    }
}

/// `Approval card`.
private struct ApprovalCard: View {
    let entry: OpenRequestEntry
    let approval: ApprovalRequestParams?
    @Environment(AppModel.self) private var model
    @State private var showsMore = false
    @State private var choice = ApprovalChoice.once
    @State private var confirmsAlways = false
    @State private var sending = Sending()

    private var command: String { approval?.command ?? "" }
    private var isOffered: (ApprovalChoice) -> Bool { { (approval?.offeredChoices ?? [.once, .deny]).contains($0) } }
    private var hasMore: Bool { isOffered(.session) || isOffered(.always) }

    private var allow: String {
        switch choice {
        case .session: "Allow for this chat"
        case .always: "Always allow…"
        default: "Allow once"
        }
    }

    var body: some View {
        Card(icon: "terminal", title: command.isEmpty ? "Allow this?" : "Run this command?") {
            if !command.isEmpty { CodeBlock(language: "bash", text: command, maxHeight: 240) }
            if let reason = approval?.description, !reason.isEmpty, reason != command {
                Text(reason).kargaType(.callout).foregroundStyle(Color.Text.secondary).textSelection(.enabled).fixedSize(horizontal: false, vertical: true)
            }
            if showsMore {
                VStack(spacing: 0) {
                    ChoiceRow(title: "Allow once", detail: "Ask again next time", isChosen: choice == .once) { choice = .once }
                    if isOffered(.session) {
                        ChoiceRow(title: "Allow for this chat", detail: "Don’t ask again for this command until the chat ends", isChosen: choice == .session) { choice = .session }
                    }
                    if isOffered(.always) {
                        ChoiceRow(title: "Always allow…", detail: "Adds a permanent pattern on \(model.serverName ?? "your server")", isChosen: choice == .always) { choice = .always }
                    }
                }
                .padding(.vertical, 4)
                .background(Color.Surface.control, in: .rect(cornerRadius: 10))
            }
            SendFailure(sending: sending)
            HStack(spacing: 8) {
                if hasMore {
                    CardButton(showsMore ? "Fewer options" : "More options", kind: .link) {
                        showsMore.toggle()
                        choice = .once
                    }
                }
                Spacer()
                CardButton("Deny") { answer(.deny) }.accessibilityIdentifier("karga.approve.deny")
                CardButton(allow, kind: .primary) { if choice == .always { confirmsAlways = true } else { answer(choice) } }
                    .accessibilityIdentifier("karga.approve.once")
            }
            .disabled(sending.isBusy)
        }
        .alert("Always allow this command?", isPresented: $confirmsAlways) {
            Button("Cancel", role: .cancel) {}
            Button("Always allow") { answer(.always) }
        } message: {
            Text("This adds the “\(approval?.patternKey ?? command)” pattern to your permanent allowlist on \(model.serverName ?? "your server"). "
                + "Hermes won’t ask again for commands like this — in this chat or any future one.")
        }
    }

    private func answer(_ choice: ApprovalChoice) {
        Sending.run($sending) { await model.answerApproval(entry, choice: choice) }
    }
}

/// `Clarify card`: one question at a time, all answers in one go.
private struct ClarifyCard: View {
    let entry: OpenRequestEntry
    let questions: [ClarifyQuestion]
    @Environment(AppModel.self) private var model
    @State private var index = 0
    @State private var answers: [String: String] = [:]
    @State private var chosen: String?
    @State private var writes = false
    @State private var text = ""
    @State private var sending = Sending()

    private var question: ClarifyQuestion { questions[min(index, questions.count - 1)] }
    private var choices: [String] { question.choices ?? [] }
    private var isLast: Bool { index >= questions.count - 1 }
    private var usesField: Bool { writes || choices.isEmpty }
    private var answer: String { usesField ? text.trimmingCharacters(in: .whitespacesAndNewlines) : chosen ?? "" }

    var body: some View {
        Card(icon: "questionmark.bubble", title: question.question ?? "\(model.speaker) has a question") {
            if questions.count > 1 {
                Text("\(index + 1) of \(questions.count)").kargaType(.caption).foregroundStyle(Color.Text.secondary)
            }
            if !choices.isEmpty {
                VStack(spacing: 0) {
                    ForEach(choices, id: \.self) { choice in
                        ChoiceRow(title: choice, isChosen: !writes && chosen == choice) {
                            chosen = choice
                            writes = false
                        }
                    }
                }
                .padding(.vertical, 4)
                .background(Color.Surface.control, in: .rect(cornerRadius: 10))
            }
            if usesField {
                TextField("Your answer", text: $text, axis: .vertical)
                    .lineLimit(1...6)
                    .modifier(CardField())
                    .onSubmit(next)
                    .accessibilityIdentifier("karga.clarify.field")
            }
            SendFailure(sending: sending)
            HStack(spacing: 8) {
                if !choices.isEmpty {
                    CardButton(writes ? "Choose an option" : "Answer in my own words", kind: .link) { writes.toggle() }
                }
                Spacer()
                CardButton("Skip") { advance(with: "") }
                CardButton(isLast ? "Send answer" : "Next", kind: .primary, action: next)
                    .disabled(answer.isEmpty)
                    .accessibilityIdentifier("karga.clarify.send")
            }
            .disabled(sending.isBusy)
        }
    }

    private func next() {
        guard !answer.isEmpty, !sending.isBusy else { return }
        advance(with: answer)
    }

    private func advance(with answer: String) {
        answers[question.qid ?? "q\(index)"] = answer
        guard isLast else {
            index += 1
            chosen = nil
            writes = false
            text = ""
            return
        }
        let given = answers.values.contains { !$0.isEmpty } ? answers : nil
        Sending.run($sending) { await model.answerClarify(entry, answers: given) }
    }
}

/// `Secret card`: a masked value, held by the field alone and let go the moment it is sent.
private struct ValueCard: View {
    let entry: OpenRequestEntry
    let title: String
    var request: String?
    var command: String?
    let detail: String
    let send: String
    @Environment(AppModel.self) private var model
    @State private var value = ""
    @State private var sending = Sending()

    var body: some View {
        Card(icon: "key", title: title) {
            if let request, !request.isEmpty {
                Text(request).kargaType(.callout).foregroundStyle(Color.Text.primary).fixedSize(horizontal: false, vertical: true)
            }
            if let command, !command.isEmpty { CodeBlock(language: "bash", text: command, maxHeight: 160) }
            Text(detail).kargaType(.callout).foregroundStyle(Color.Text.secondary).fixedSize(horizontal: false, vertical: true)
            SecureField("", text: $value)
                .accessibilityLabel(title)
                .modifier(CardField())
                .onSubmit { if !value.isEmpty { answer(value) } }
                .accessibilityIdentifier("karga.value.field")
            SendFailure(sending: sending)
            HStack(spacing: 8) {
                Spacer()
                CardButton("Skip") { answer("") }
                CardButton(send, kind: .primary) { answer(value) }
                    .disabled(value.isEmpty)
                    .accessibilityIdentifier("karga.value.send")
            }
            .disabled(sending.isBusy)
        }
    }

    private func answer(_ answer: String) {
        value = ""
        Sending.run($sending) { await model.answerValue(entry, value: answer) }
    }
}

private struct CardField: ViewModifier {
    @FocusState private var isFocused: Bool

    func body(content: Content) -> some View {
        content
            .textFieldStyle(.plain)
            .kargaType(.control)
            .focused($isFocused)
            .padding(.horizontal, 10)
            .padding(.vertical, 7)
            .background(Color.Surface.control, in: .rect(cornerRadius: 8))
            .overlay { RoundedRectangle(cornerRadius: 8).strokeBorder(isFocused ? Color.Accent.default : .Border.default) }
    }
}
