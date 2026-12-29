import AppKit
import KargaKit
import SwiftUI

/// A reply's markdown, drawn as the frames draw it (M06, M28, M34).
struct ReplyView: View {
    let text: String

    var body: some View {
        BlocksView(blocks: ReplyCache.blocks(of: text))
            .foregroundStyle(Color.Text.primary)
            .tint(Color.Text.link)
            .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// A reply is parsed once, not once for every time its row is drawn.
@MainActor
private enum ReplyCache {
    private final class Entry { let blocks: [ReplyBlock]; init(_ blocks: [ReplyBlock]) { self.blocks = blocks } }
    private static let cache: NSCache<NSString, Entry> = {
        let cache = NSCache<NSString, Entry>()
        cache.countLimit = 400
        return cache
    }()

    static func blocks(of text: String) -> [ReplyBlock] {
        if let entry = cache.object(forKey: text as NSString) { return entry.blocks }
        let blocks = ReplyParser.parse(text)
        cache.setObject(Entry(blocks), forKey: text as NSString)
        return blocks
    }
}

private struct BlocksView: View {
    let blocks: [ReplyBlock]
    var spacing: CGFloat = 14

    var body: some View {
        VStack(alignment: .leading, spacing: spacing) {
            ForEach(Array(blocks.enumerated()), id: \.offset) { _, block in
                view(block)
            }
        }
    }

    @ViewBuilder
    private func view(_ block: ReplyBlock) -> some View {
        switch block {
        case .paragraph(let text):
            InlineText(text)
        case .heading(let level, let text):
            InlineText(text, style: level == 1 ? .title2 : level == 2 ? .title3 : .bodyEmphasized)
                .accessibilityAddTraits(.isHeader)
        case .list(let items, let start):
            ListBlock(items: items, start: start)
        case .code(let language, let text):
            CodeBlock(language: language, text: text)
        case .table(let header, let rows):
            TableBlock(header: header, rows: rows)
        case .quote(let text):
            HStack(spacing: 10) {
                RoundedRectangle(cornerRadius: 1).fill(Color.Border.default).frame(width: 2)
                InlineText(text).foregroundStyle(Color.Text.secondary)
            }
            .fixedSize(horizontal: false, vertical: true)
        case .rule:
            Rectangle().fill(Color.Border.subtle).frame(height: 1)
        }
    }
}

private struct InlineText: View {
    let text: String
    let style: KargaType

    init(_ text: String, style: KargaType = .body) {
        self.text = text
        self.style = style
    }

    var body: some View {
        Text(attributed)
            .kargaType(style)
            .textSelection(.enabled)
            .fixedSize(horizontal: false, vertical: true)
    }

    private var attributed: AttributedString {
        InlineMarkdown.parse(text).reduce(into: AttributedString()) { whole, run in
            var part = AttributedString(run.text)
            var intent: InlinePresentationIntent = []
            if run.isBold { intent.insert(.stronglyEmphasized) }
            if run.isItalic { intent.insert(.emphasized) }
            if run.isStruck { intent.insert(.strikethrough) }
            if !intent.isEmpty { part.inlinePresentationIntent = intent }
            if run.isCode {
                part.font = KargaType.code.font
                part.backgroundColor = Color.Surface.control
            }
            if let link = run.link.flatMap(URL.init(string:)) { part.link = link }
            whole += part
        }
    }
}

private struct ListBlock: View {
    let items: [ReplyBlock.ListItem]
    let start: Int?

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            ForEach(Array(items.enumerated()), id: \.offset) { index, item in
                HStack(alignment: .firstTextBaseline, spacing: 9) {
                    Group {
                        if let start {
                            Text("\(start + index).").kargaType(.body).monospacedDigit()
                        } else {
                            Text("•").kargaType(.body)
                        }
                    }
                    .foregroundStyle(Color.Text.secondary)
                    .frame(minWidth: 16, alignment: start == nil ? .center : .trailing)
                    VStack(alignment: .leading, spacing: 8) {
                        InlineText(item.text)
                        if !item.children.isEmpty { AnyView(BlocksView(blocks: item.children, spacing: 8)) }
                    }
                }
            }
        }
    }
}

/// The library's `Code block`: the language, Copy, the code as it came.
struct CodeBlock: View {
    let language: String?
    let text: String
    var maxHeight: CGFloat?
    @State private var isCopied = false

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 6) {
                Text(language ?? "text").foregroundStyle(Color.Text.secondary)
                Spacer(minLength: 0)
                Button(action: copy) {
                    HStack(spacing: 4) {
                        Image(systemName: isCopied ? "checkmark" : "square.on.square").font(.system(size: 11))
                        Text(isCopied ? "Copied" : "Copy")
                    }
                    .foregroundStyle(isCopied ? Color.Accent.success : .Text.secondary)
                    .padding(.init(top: 0, leading: 6, bottom: 0, trailing: 8))
                    .frame(height: 24)
                    .contentShape(.rect)
                }
                .buttonStyle(.plain)
            }
            .kargaType(.caption)
            .padding(.init(top: 0, leading: 12, bottom: 0, trailing: 6))
            .frame(height: 32)
            Rectangle().fill(Color.Border.subtle).frame(height: 1)
            if let maxHeight {
                ScrollView([.vertical, .horizontal]) { code }.frame(maxHeight: maxHeight).fixedSize(horizontal: false, vertical: true)
            } else {
                ScrollView(.horizontal) { code }
            }
        }
        .background(Color.Surface.code, in: .rect(cornerRadius: 10))
        .overlay { RoundedRectangle(cornerRadius: 10).strokeBorder(Color.Border.subtle) }
    }

    private var code: some View {
        Text(text)
            .kargaType(.code)
            .foregroundStyle(Color.Text.primary)
            .textSelection(.enabled)
            .fixedSize()
            .padding(.init(top: 10, leading: 14, bottom: 12, trailing: 14))
    }

    private func copy() {
        Pasteboard.copy(text)
        isCopied = true
        Task {
            try? await Task.sleep(for: .seconds(2))
            isCopied = false
        }
    }
}

enum Pasteboard {
    static func copy(_ text: String) {
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(text, forType: .string)
    }
}

/// A table as wide as its columns (K73); one that is wider than the chat scrolls inside itself.
private struct TableBlock: View {
    let header: [String]
    let rows: [[String]]

    var body: some View {
        ScrollView(.horizontal) {
            Grid(alignment: .topLeading, horizontalSpacing: 16, verticalSpacing: 0) {
                GridRow { ForEach(Array(header.enumerated()), id: \.offset) { _, cell in self.cell(cell, isHeader: true) } }
                ForEach(Array(rows.enumerated()), id: \.offset) { index, row in
                    line(index == 0 ? .Border.default : .Border.subtle)
                    GridRow { ForEach(Array(row.enumerated()), id: \.offset) { _, cell in self.cell(cell, isHeader: false) } }
                }
            }
        }
        .scrollBounceBehavior(.basedOnSize, axes: .horizontal)
    }

    private func line(_ colour: Color) -> some View {
        Rectangle().fill(colour).frame(height: 1).gridCellUnsizedAxes(.horizontal)
    }

    private func cell(_ text: String, isHeader: Bool) -> some View {
        CellLayout(maxWidth: 280) { InlineText(text).fontWeight(isHeader ? .medium : .regular).monospacedDigit() }
            .padding(.vertical, 8)
    }
}

/// As wide as its words up to a limit, then as high as they need.
private struct CellLayout: Layout {
    let maxWidth: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout Void) -> CGSize {
        guard let view = subviews.first else { return .zero }
        let ideal = view.sizeThatFits(.unspecified)
        return ideal.width <= maxWidth ? ideal : view.sizeThatFits(ProposedViewSize(width: maxWidth, height: nil))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout Void) {
        subviews.first?.place(at: bounds.origin, proposal: ProposedViewSize(bounds.size))
    }
}
