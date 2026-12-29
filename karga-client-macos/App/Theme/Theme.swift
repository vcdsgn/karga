import AppKit
import SwiftUI

/// The colours of the Mac's Figma file (`Karga · Mac semantic`), under their names there: `surface/canvas` is
/// `Color.Surface.canvas`. No view states a colour of its own (DESIGN.md §7).
extension Color {
    enum Surface {
        static let canvas = Color(light: 0xFFFFFFFF, dark: 0x1E1E1EFF)
        static let card = Color(light: 0x00000009, dark: 0xFFFFFF0B)
        static let raised = Color(light: 0xFCFCFDFF, dark: 0x2B2B2DFF)
        static let bubble = Color(light: 0x0000000F, dark: 0xFFFFFF17)
        static let code = Color(light: 0x0000000A, dark: 0x00000047)
        static let control = Color(light: 0x0000000D, dark: 0xFFFFFF14)
        static let selected = Color(light: 0x0A82FFFF, dark: 0x0A84FFFF)
    }

    enum Border {
        static let subtle = Color(light: 0x00000014, dark: 0xFFFFFF14)
        static let `default` = Color(light: 0x00000024, dark: 0xFFFFFF24)
    }

    enum Text {
        static let primary = Color(light: 0x000000DB, dark: 0xFFFFFFE0)
        static let secondary = Color(light: 0x0000008C, dark: 0xFFFFFF8F)
        static let tertiary = Color(light: 0x00000052, dark: 0xFFFFFF4D)
        static let onAccent = Color(light: 0xFFFFFFFF, dark: 0xFFFFFFFF)
        static let link = Color(light: 0x0068DAFF, dark: 0x4DA3FFFF)
    }

    enum Accent {
        static let `default` = Color(light: 0x0A82FFFF, dark: 0x0A84FFFF)
        static let success = Color(light: 0x28A745FF, dark: 0x32D74BFF)
        static let warning = Color(light: 0xC77700FF, dark: 0xFFB340FF)
        static let danger = Color(light: 0xE0352BFF, dark: 0xFF6961FF)
    }

    enum Icon {
        static let primary = Color(light: 0x000000C7, dark: 0xFFFFFFD6)
        static let secondary = Color(light: 0x00000080, dark: 0xFFFFFF85)
        static let onAccent = Color(light: 0xFFFFFFFF, dark: 0xFFFFFFFF)
        static let accent = Color(light: 0x0A82FFFF, dark: 0x0A84FFFF)
        static let dictation = Color(light: 0x5240A0FF, dark: 0xB4A7FFFF)
        static let danger = Color(light: 0xE0352BFF, dark: 0xFF6961FF)
        static let success = Color(light: 0x28A745FF, dark: 0x32D74BFF)
        static let inverse = Color(light: 0xFFFFFFFF, dark: 0x1E1E1EFF)
    }

    /// Lavender: dictation, recording and focus, nothing else.
    enum Dictation {
        static let accent = Color(light: 0x5240A0FF, dark: 0xB4A7FFFF)
        static let tint = Color(light: 0xEDE8FFFF, dark: 0xB4A7FF1F)
        static let border = Color(light: 0x7A64CE99, dark: 0xB4A7FF80)
        static let action = Color(light: 0x5844A8FF, dark: 0xB4A7FFFF)
        static let onAction = Color(light: 0xFFFFFFFF, dark: 0x211743FF)
    }

    enum Fill {
        static let inverse = Color(light: 0x000000DB, dark: 0xFFFFFFEB)
    }

    enum Sheet {
        static let scrim = Color(light: 0x00000030, dark: 0x0000007D)
    }

    /// `0xRRGGBBAA` for each appearance, as Figma writes them.
    private init(light: UInt32, dark: UInt32) {
        self.init(nsColor: NSColor(name: nil) { appearance in
            let hex = appearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua ? dark : light
            let part = { (shift: UInt32) in CGFloat((hex >> shift) & 0xFF) / 255 }
            return NSColor(srgbRed: part(24), green: part(16), blue: part(8), alpha: part(0))
        })
    }
}

/// The file's text styles (`Karga Mac/*`), in the system's faces: Figma's Inter stands for SF Pro, its Roboto Mono for
/// the monospaced one.
enum KargaType {
    case largeTitle, title1, title2, title3, headline, body, bodyEmphasized
    case control, controlEmphasized, callout, calloutEmphasized, caption, sectionHeader, code

    fileprivate struct Measures {
        let size: CGFloat
        let line: CGFloat
        let weight: Font.Weight
        let tracking: CGFloat

        init(_ size: CGFloat, _ line: CGFloat, _ weight: Font.Weight, _ tracking: CGFloat) {
            self.size = size
            self.line = line
            self.weight = weight
            self.tracking = tracking
        }
    }

    fileprivate var measures: Measures {
        switch self {
        case .largeTitle: Measures(26, 32, .bold, -0.4)
        case .title1: Measures(22, 28, .semibold, -0.3)
        case .title2: Measures(17, 22, .semibold, -0.2)
        case .title3: Measures(15, 20, .semibold, -0.1)
        case .headline: Measures(13, 17, .semibold, 0)
        case .body: Measures(14, 21, .regular, -0.05)
        case .bodyEmphasized: Measures(14, 21, .semibold, -0.05)
        case .control: Measures(13, 16, .regular, 0)
        case .controlEmphasized: Measures(13, 16, .medium, 0)
        case .callout: Measures(12, 16, .regular, 0)
        case .calloutEmphasized: Measures(12, 16, .medium, 0)
        case .caption: Measures(11, 14, .regular, 0.05)
        case .sectionHeader: Measures(11, 14, .semibold, 0.1)
        case .code: Measures(12, 19, .regular, 0)
        }
    }

    var font: Font {
        .system(size: measures.size, weight: measures.weight, design: self == .code ? .monospaced : .default)
    }

    /// What SwiftUI adds between lines to reach the style's line height.
    fileprivate var lineSpacing: CGFloat {
        let face = self == .code ? NSFont.monospacedSystemFont(ofSize: measures.size, weight: .regular) : NSFont.systemFont(ofSize: measures.size)
        return max(0, measures.line - NSLayoutManager().defaultLineHeight(for: face))
    }
}

extension View {
    func kargaType(_ style: KargaType) -> some View {
        font(style.font).tracking(style.measures.tracking).lineSpacing(style.lineSpacing)
    }
}

/// The measures more than one view uses.
enum KargaLayout {
    static let column: CGFloat = 680
    static let sidePadding: CGFloat = 24
    static let bubble: CGFloat = 448
}
