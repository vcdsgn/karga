import KargaKit
import SwiftUI

/// Welcome, the link, its server to check, and how the join ended (M01 to M04).
struct PairingView: View {
    @Environment(AppModel.self) private var model
    @State private var link = ""

    var body: some View {
        Group {
            switch model.pairingStep {
            case .welcome: WelcomeView()
            case .link(let expired): LinkStep(link: $link, expired: expired)
            case .confirm(let offer): ServerStep(offer: offer, state: .confirm)
            case .joining(let offer): ServerStep(offer: offer, state: .joining)
            case .failed(let offer, let trouble): ServerStep(offer: offer, state: .failed(trouble))
            case .joined(let offer): ServerStep(offer: offer, state: .joined)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color.Surface.canvas)
        .toolbarBackground(.hidden, for: .windowToolbar)
        .navigationTitle("")
        .onChange(of: model.pairingStep) { _, step in
            // a link that did not work is not offered again
            if case .link = step { link = "" }
        }
    }
}

private struct WelcomeView: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        VStack(spacing: 20) {
            Image(.crow).resizable().frame(width: 80, height: 80).accessibilityHidden(true)
            VStack(spacing: 8) {
                Text("Welcome to Karga").kargaType(.largeTitle).foregroundStyle(Color.Text.primary)
                    .accessibilityIdentifier("karga.pairing")
                Text("Talk to Hermes on your own server. Chats, files and voice stay on machines you control.")
                    .kargaType(.body).foregroundStyle(Color.Text.secondary)
            }
            Button { model.askForLink() } label: { Label("Pair with a link", systemImage: "link") }
                .buttonStyle(PillButtonStyle(kind: .primary, height: 34))
                .keyboardShortcut(.defaultAction)
                .padding(.top, 6)
                .accessibilityIdentifier("karga.pairing.start")
            Text("On your server, run karga pair and paste the link here.").kargaType(.caption).foregroundStyle(Color.Text.tertiary)
        }
        .multilineTextAlignment(.center)
        .frame(width: 420)
    }
}

private struct Heading: View {
    let title: String
    let detail: String

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(title).kargaType(.title1).foregroundStyle(Color.Text.primary).accessibilityIdentifier("karga.pairing.title")
            Text(detail).kargaType(.body).foregroundStyle(Color.Text.secondary).fixedSize(horizontal: false, vertical: true)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

private struct LinkStep: View {
    @Binding var link: String
    let expired: Bool
    @Environment(AppModel.self) private var model
    @State private var tellsWhere = false
    @FocusState private var isFocused: Bool

    private var offer: PairingOffer? { try? PairingURI.parse(link) }
    private var isEmpty: Bool { link.allSatisfy(\.isWhitespace) }

    var body: some View {
        VStack(alignment: .leading, spacing: 20) {
            Heading(title: "Pair with your server", detail: "On your server, run karga pair in Terminal, then copy the link it prints and paste it here.")
            VStack(alignment: .leading, spacing: 8) {
                Text("Pairing link").kargaType(.calloutEmphasized).foregroundStyle(Color.Text.secondary)
                HStack(spacing: 8) {
                    HStack(spacing: 7) {
                        Image(systemName: "link").font(.system(size: 12)).foregroundStyle(Color.Icon.secondary)
                        TextField("karga-pair://…", text: $link)
                            .textFieldStyle(.plain)
                            .kargaType(.control)
                            .focused($isFocused)
                            .onSubmit(next)
                            .accessibilityLabel("Pairing link")
                            .accessibilityIdentifier("karga.pairing.code")
                    }
                    .padding(.horizontal, 10)
                    .frame(height: 30)
                    .background(Color.Surface.control, in: .rect(cornerRadius: 8))
                    .overlay { RoundedRectangle(cornerRadius: 8).strokeBorder(!isEmpty && offer == nil ? Color.Accent.danger : .Border.default) }
                    // the system's own button: the click is the permission, and macOS does not ask
                    PasteButton(payloadType: String.self) { texts in
                        Task { @MainActor in link = texts.first?.trimmingCharacters(in: .whitespacesAndNewlines) ?? link }
                    }
                    .buttonBorderShape(.capsule)
                }
                help
            }
            if expired, isEmpty {
                ActionNotice(icon: "exclamationmark.triangle", title: "This link expired", detail: "Pairing links last 5 minutes. Run karga pair on your server for a new one.") { EmptyView() }
                    .accessibilityElement(children: .combine)
                    .accessibilityIdentifier("karga.pairing.failure")
            }
            HStack(spacing: 8) {
                Button("Where do I run this?") { tellsWhere = true }
                    .buttonStyle(PillButtonStyle(kind: .link))
                    .popover(isPresented: $tellsWhere, arrowEdge: .bottom) { WhereToRun() }
                Spacer()
                Button("Cancel") { model.leavePairing() }.buttonStyle(PillButtonStyle()).keyboardShortcut(.cancelAction)
                Button("Continue", action: next).buttonStyle(PillButtonStyle(kind: .primary)).disabled(offer == nil)
                    .accessibilityIdentifier("karga.pairing.submit")
            }
        }
        .frame(width: 460)
        .onAppear { isFocused = true }
    }

    @ViewBuilder
    private var help: some View {
        if let offer {
            line("Looks right · \(offer.host)", "checkmark.circle", .Accent.success)
        } else if !isEmpty {
            line("That isn’t a Karga pairing link.", "exclamationmark.triangle", .Accent.danger).accessibilityIdentifier("karga.pairing.failure")
        } else {
            line("Run karga pair on your server, then copy the link it prints.", "info.circle", .Text.secondary)
        }
    }

    private func line(_ words: String, _ icon: String, _ ink: Color) -> some View {
        HStack(spacing: 6) {
            Image(systemName: icon).font(.system(size: 11))
            Text(words).kargaType(.caption)
        }
        .foregroundStyle(ink)
        .accessibilityElement(children: .combine)
    }

    private func next() {
        model.review(link: link)
    }
}

private struct WhereToRun: View {
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("Run this on your server").kargaType(.headline).foregroundStyle(Color.Text.primary)
            HStack {
                Text("karga pair").kargaType(.code).textSelection(.enabled)
                Spacer()
                Button("Copy") {
                    NSPasteboard.general.clearContents()
                    NSPasteboard.general.setString("karga pair", forType: .string)
                }
                .controlSize(.small)
            }
            .padding(10)
            .background(Color.Surface.code, in: .rect(cornerRadius: 8))
            Text("It prints a link that’s valid for 5 minutes. Copy it, then come back here.").kargaType(.callout).foregroundStyle(Color.Text.secondary)
        }
        .padding(14)
        .frame(width: 300)
    }
}

/// The server the link names, before the join, during it and after it.
private struct ServerStep: View {
    enum Phase: Equatable {
        case confirm, joining, joined
        case failed(PairingTrouble)
    }

    let offer: PairingOffer
    let state: Phase
    @Environment(AppModel.self) private var model

    private var name: String { offer.server.name }

    var body: some View {
        VStack(alignment: .leading, spacing: 20) {
            Heading(title: words.title, detail: words.detail)
            card
            if let status { statusCard(status) }
            HStack(spacing: 8) {
                Spacer()
                actions
            }
        }
        .frame(width: 460)
    }

    private var card: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 12) {
                Image(systemName: "server.rack")
                    .font(.system(size: 17))
                    .foregroundStyle(Color.Icon.primary)
                    .frame(width: 40, height: 40)
                    .background(Color.Surface.control, in: .rect(cornerRadius: 10))
                VStack(alignment: .leading, spacing: 2) {
                    Text(name).kargaType(.title3).foregroundStyle(Color.Text.primary)
                    Text(verbatim: "\(offer.host):\(offer.port)").kargaType(.callout).foregroundStyle(Color.Text.secondary).textSelection(.enabled)
                }
                Spacer(minLength: 0)
                if state == .joined {
                    Text("Paired").kargaType(.caption).foregroundStyle(Color.Accent.success)
                        .padding(.horizontal, 7).frame(height: 18).background(Color.Surface.control, in: .capsule)
                }
            }
            VStack(spacing: 0) {
                DetailRow(key: "This Mac", value: offer.deviceName)
                if state == .joined, let fingerprint = model.fingerprint { DetailRow(key: "Key", value: fingerprint) }
            }
        }
        .padding(.init(top: 16, leading: 16, bottom: 8, trailing: 16))
        .background(Color.Surface.card, in: .rect(cornerRadius: 14))
        .overlay { RoundedRectangle(cornerRadius: 14).strokeBorder(Color.Border.subtle) }
    }

    private var words: (title: String, detail: String) {
        switch state {
        case .confirm: ("Pair with \(name)?", "Check that this is your server before you continue.")
        case .joining: ("Pairing with \(name)", "This takes a few seconds.")
        case .joined: ("\(name) is paired", "Your chats on \(name) now appear in Karga. Pair more Macs or phones any time with karga pair.")
        case .failed(.unreachable): ("Can’t reach \(name)", "Make sure \(name) is on and that this Mac is on your tailnet.")
        case .failed(.keyRefused): ("\(name) refused this Mac", "This Mac could not prove its key. Run karga pair again on \(name).")
        case .failed(.inactive): ("This link is no longer active", "It was used or replaced. Run karga pair on \(name) for a new one.")
        case .failed(.refused): ("\(name) didn’t let this Mac join", "Run karga pair again on \(name), then paste the new link.")
        case .failed(.tooManyTries): ("Too many tries", "Wait a moment, then run karga pair again on \(name).")
        }
    }

    private var status: (icon: String, title: String, detail: String, failed: Bool)? {
        switch state {
        case .confirm, .joined: nil
        case .joining: ("", "Pairing with \(name)…", "Exchanging keys over your tailnet", false)
        case .failed(.unreachable): ("wifi.exclamationmark", "\(name) didn’t answer", "Tried \(offer.host)", true)
        case .failed(.keyRefused): ("key.slash", "Key refused", "\(name) did not accept this Mac’s signature", true)
        case .failed(.inactive): ("link", "Link inactive", "\(name) no longer accepts this link", true)
        case .failed(.refused): ("hand.raised", "Join refused", "\(name) said no to this request", true)
        case .failed(.tooManyTries): ("clock", "Paused", "\(name) had too many attempts", true)
        }
    }

    private func statusCard(_ status: (icon: String, title: String, detail: String, failed: Bool)) -> some View {
        HStack(alignment: .top, spacing: 12) {
            if status.failed {
                Image(systemName: status.icon).font(.system(size: 13)).foregroundStyle(Color.Accent.danger).frame(width: 16, height: 16)
            } else {
                ProgressView().controlSize(.small).frame(width: 16, height: 16)
            }
            VStack(alignment: .leading, spacing: 2) {
                Text(status.title).kargaType(.controlEmphasized).foregroundStyle(Color.Text.primary)
                Text(status.detail).kargaType(.callout).foregroundStyle(Color.Text.secondary)
            }
            Spacer(minLength: 0)
        }
        .padding(.init(top: 12, leading: 14, bottom: 12, trailing: 14))
        .background(Color.Surface.card, in: .rect(cornerRadius: 12))
        .overlay { RoundedRectangle(cornerRadius: 12).strokeBorder(status.failed ? Color.Accent.danger : .Border.subtle) }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier(status.failed ? "karga.pairing.failure" : "karga.pairing.progress")
    }

    @ViewBuilder
    private var actions: some View {
        switch state {
        case .confirm, .joining:
            cancel
            Button("Pair", action: join).buttonStyle(PillButtonStyle(kind: .primary)).keyboardShortcut(.defaultAction)
                .accessibilityIdentifier("karga.pairing.join")
                .disabled(state == .joining)
        case .joined:
            Button("Start Chatting") { model.leavePairing() }.buttonStyle(PillButtonStyle(kind: .primary)).keyboardShortcut(.defaultAction)
                .accessibilityIdentifier("karga.pairing.done")
        case .failed(.unreachable):
            cancel
            Button("Try Again", action: join).buttonStyle(PillButtonStyle(kind: .primary)).keyboardShortcut(.defaultAction)
        case .failed(.tooManyTries):
            Button("Close") { model.leavePairing() }.buttonStyle(PillButtonStyle()).keyboardShortcut(.cancelAction)
        case .failed:
            cancel
            Button("Paste New Link") { model.askForLink() }.buttonStyle(PillButtonStyle(kind: .primary)).keyboardShortcut(.defaultAction)
        }
    }

    /// The server may have said yes already: a join on its way is not called back.
    private var cancel: some View {
        Button("Cancel") { model.leavePairing() }.buttonStyle(PillButtonStyle()).keyboardShortcut(.cancelAction).disabled(state == .joining)
    }

    private func join() {
        Task { await model.join(offer) }
    }
}

struct DetailRow: View {
    let key: String
    let value: String

    var body: some View {
        HStack(spacing: 12) {
            Text(key).foregroundStyle(Color.Text.secondary).frame(width: 120, alignment: .leading)
            Text(value).foregroundStyle(Color.Text.primary).textSelection(.enabled)
            Spacer(minLength: 0)
        }
        .kargaType(.control)
        .frame(height: 30)
    }
}
