import SwiftUI

/// The frames' pill button: 28 high, or 34 for a screen's first action.
struct PillButtonStyle: ButtonStyle {
    enum Kind { case primary, secondary, link, danger }
    var kind = Kind.secondary
    var height: CGFloat = 28
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .kargaType(.controlEmphasized)
            .foregroundStyle(ink)
            .padding(.horizontal, height == 28 ? 14 : 18)
            .frame(height: height)
            .background(fill, in: .capsule)
            .overlay { if kind == .secondary { Capsule().strokeBorder(Color.Border.subtle) } }
            .contentShape(.capsule)
            .opacity(isEnabled ? (configuration.isPressed ? 0.7 : 1) : 0.4)
    }

    private var ink: Color {
        switch kind {
        case .primary, .danger: .Text.onAccent
        case .secondary: .Text.primary
        case .link: .Text.link
        }
    }

    private var fill: Color {
        switch kind {
        case .primary: .Accent.default
        case .danger: .Accent.danger
        case .secondary: .Surface.control
        case .link: .clear
        }
    }
}

/// Two lines beside a glyph, and perhaps one action (the frames' `Notice`).
struct ActionNotice<Action: View>: View {
    let icon: String
    var ink = Color.Accent.warning
    let title: String
    let detail: String
    @ViewBuilder var action: Action

    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: icon).font(.system(size: 13)).foregroundStyle(ink).frame(width: 15, height: 15).accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 1) {
                Text(title).kargaType(.controlEmphasized).foregroundStyle(Color.Text.primary)
                Text(detail).kargaType(.callout).foregroundStyle(Color.Text.secondary).fixedSize(horizontal: false, vertical: true)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            action
        }
        .padding(.init(top: 9, leading: 12, bottom: 9, trailing: 10))
        .background(Color.Surface.card, in: .rect(cornerRadius: 10))
        .overlay { RoundedRectangle(cornerRadius: 10).strokeBorder(Color.Border.subtle) }
    }
}
