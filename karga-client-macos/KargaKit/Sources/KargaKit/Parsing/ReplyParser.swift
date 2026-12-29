import Foundation

/// One block of a reply, as Android's `MessagePart` names them.
public indirect enum ReplyBlock: Sendable, Hashable {
    case paragraph(String)
    case heading(level: Int, text: String)
    /// `start` is the number the first item was typed with; `nil` for bullets.
    case list(items: [ListItem], start: Int?)
    case code(language: String?, text: String)
    case table(header: [String], rows: [[String]])
    case quote(String)
    case rule

    public struct ListItem: Sendable, Hashable {
        public var text: String
        public var children: [ReplyBlock]

        public init(text: String, children: [ReplyBlock] = []) {
            self.text = text
            self.children = children
        }
    }
}

/// The markdown Hermes writes, as Android's `MessageParser` reads it: the two must show one reply alike. What is not
/// understood stays as text; no character is dropped.
public enum ReplyParser {
    public static func parse(_ input: String) -> [ReplyBlock] {
        var text = input.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
        if text.hasPrefix("\u{FEFF}") { text.removeFirst() }
        let lines = text.components(separatedBy: "\n")
        var blocks: [ReplyBlock] = []
        var index = 0
        while index < lines.count {
            let line = lines[index]
            if isBlank(line) {
                index += 1
            } else if let fence = fence(line) {
                blocks.append(code(lines, &index, fence))
            } else if isTableStart(lines, index) {
                blocks.append(table(lines, &index))
            } else if let level = headingLevel(line) {
                blocks.append(.heading(level: level, text: trim(String(line.dropFirst(level)))))
                index += 1
            } else if isRule(line) {
                blocks.append(.rule)
                index += 1
            } else if let item = item(line), item.depth == 0 {
                blocks += list(lines, &index)
            } else if line.hasPrefix(">") {
                blocks.append(quote(lines, &index))
            } else {
                blocks.append(paragraph(lines, &index))
            }
        }
        return blocks
    }

    // MARK: lines

    private static func isBlank(_ line: String) -> Bool { line.allSatisfy(\.isWhitespace) }
    private static func trim(_ text: String) -> String { text.trimmingCharacters(in: .whitespacesAndNewlines) }

    private static func fence(_ line: String) -> (marker: String, language: String?)? {
        let body = line.drop { $0 == " " }
        guard line.count - body.count <= 3, let mark = body.first, mark == "`" || mark == "~" else { return nil }
        let marker = body.prefix { $0 == mark }
        guard marker.count >= 3 else { return nil }
        let info = trim(String(body.dropFirst(marker.count)))
        // three backticks around words on one line are code in a sentence, not a block
        guard mark == "~" || !info.contains("`") else { return nil }
        let language = info.prefix { !$0.isWhitespace }
        return (String(marker), language.isEmpty ? nil : String(language))
    }

    private static func headingLevel(_ line: String) -> Int? {
        let level = line.prefix { $0 == "#" }.count
        guard (1...6).contains(level) else { return nil }
        let rest = line.dropFirst(level)
        return rest.isEmpty || rest.first == " " ? level : nil
    }

    private static func isRule(_ line: String) -> Bool {
        let text = trim(line)
        guard let mark = text.first, "-*_".contains(mark) else { return false }
        return text.filter { $0 == mark }.count >= 3 && text.allSatisfy { $0 == mark || $0 == " " || $0 == "\t" }
    }

    private struct Item {
        /// Two spaces are one level.
        var depth: Int
        /// `nil` for a bullet.
        var number: Int?
        var text: String
    }

    private static func item(_ line: String) -> Item? {
        let body = line.drop { $0 == " " }
        let depth = (line.count - body.count) / 2
        if ["- ", "* ", "+ "].contains(where: body.hasPrefix) {
            return isRule(line) ? nil : Item(depth: depth, number: nil, text: trim(String(body.dropFirst(2))))
        }
        let digits = body.prefix { $0.isASCII && $0.isNumber }
        let rest = body.dropFirst(digits.count)
        guard (1...9).contains(digits.count), rest.hasPrefix(". ") || rest.hasPrefix(") ") else { return nil }
        return Item(depth: depth, number: Int(digits), text: trim(String(rest.dropFirst(2))))
    }

    private static func isTableStart(_ lines: [String], _ index: Int) -> Bool {
        guard lines[index].contains("|"), index + 1 < lines.count else { return false }
        let next = trim(lines[index + 1])
        return next.contains("|") && next.contains("-") && next.allSatisfy { "|-: \t".contains($0) }
    }

    // MARK: blocks

    private static func code(_ lines: [String], _ index: inout Int, _ fence: (marker: String, language: String?)) -> ReplyBlock {
        index += 1
        var body: [String] = []
        while index < lines.count, !lines[index].drop(while: \.isWhitespace).hasPrefix(fence.marker) {
            body.append(lines[index])
            index += 1
        }
        index += 1
        return .code(language: fence.language, text: body.joined(separator: "\n"))
    }

    private static func paragraph(_ lines: [String], _ index: inout Int) -> ReplyBlock {
        var body: [String] = []
        while index < lines.count {
            let line = lines[index]
            let ends = isBlank(line) || fence(line) != nil || headingLevel(line) != nil || isRule(line) || item(line)?.depth == 0
                || line.hasPrefix(">") || isTableStart(lines, index)
            // the first line is a paragraph's whatever it is: nothing else took it
            if ends, !body.isEmpty { break }
            body.append(line)
            index += 1
        }
        return .paragraph(trim(body.joined(separator: "\n")))
    }

    private static func quote(_ lines: [String], _ index: inout Int) -> ReplyBlock {
        var body: [String] = []
        while index < lines.count, lines[index].hasPrefix(">") {
            let text = lines[index].dropFirst()
            body.append(String(text.first == " " ? text.dropFirst() : text))
            index += 1
        }
        return .quote(trim(body.joined(separator: "\n")))
    }

    private static func table(_ lines: [String], _ index: inout Int) -> ReplyBlock {
        let header = cells(lines[index])
        index += 2
        var rows: [[String]] = []
        while index < lines.count, lines[index].contains("|"), !isBlank(lines[index]) {
            rows.append(cells(lines[index]))
            index += 1
        }
        // a row with more cells than the header keeps them
        let width = max(header.count, rows.map(\.count).max() ?? 0)
        let padded = { (row: [String]) in row + Array(repeating: "", count: width - row.count) }
        return .table(header: padded(header), rows: rows.map(padded))
    }

    private static func cells(_ line: String) -> [String] {
        var text = trim(line)
        if text.hasPrefix("|") { text.removeFirst() }
        if text.hasSuffix("|") { text.removeLast() }
        return text.components(separatedBy: "|").map(trim)
    }

    /// A list with everything under it. A blank line between two items does not end it; an item of the other kind does.
    private static func list(_ lines: [String], _ index: inout Int) -> [ReplyBlock] {
        guard let first = item(lines[index]) else { return [] }
        var items: [Item] = []
        while index < lines.count {
            var next = index
            while next < lines.count, isBlank(lines[next]) { next += 1 }
            guard next < lines.count else {
                index = next
                break
            }
            if let found = item(lines[next]) {
                guard found.depth > 0 || (found.number == nil) == (first.number == nil) else { break }
                items.append(found)
            } else if lines[next].hasPrefix("  "), !items.isEmpty {
                items[items.count - 1].text += "\n" + trim(lines[next])
            } else {
                break
            }
            index = next + 1
        }
        return tree(items[...])
    }

    private static func tree(_ items: ArraySlice<Item>) -> [ReplyBlock] {
        guard let first = items.first else { return [] }
        var built: [ReplyBlock.ListItem] = []
        var rest = items
        while let head = rest.first {
            // an item of the other kind at this depth begins a list of its own
            if (head.number == nil) != (first.number == nil) {
                return [.list(items: built, start: first.number)] + tree(rest)
            }
            rest = rest.dropFirst()
            let under = rest.prefix { $0.depth > first.depth }
            built.append(.init(text: head.text, children: tree(under)))
            rest = rest.dropFirst(under.count)
        }
        return [.list(items: built, start: first.number)]
    }
}

/// A run of text with one look.
public struct InlineRun: Sendable, Hashable {
    public var text: String
    public var isBold = false
    public var isItalic = false
    public var isCode = false
    public var isStruck = false
    public var link: String?
}

/// Inline markdown as Android's `InlineMarkdown` reads it. Only http, https and an authored mailto ever become links:
/// a reply's text is not trusted to open anything else.
public enum InlineMarkdown {
    public static func parse(_ text: String) -> [InlineRun] {
        var runs: [InlineRun] = []
        for run in parse(Array(text), InlineRun(text: "")) where !run.text.isEmpty {
            if var last = runs.last {
                var same = run
                same.text = last.text
                if same == last {
                    last.text += run.text
                    runs[runs.count - 1] = last
                    continue
                }
            }
            runs.append(run)
        }
        return runs
    }

    /// The words without their marks: what is read aloud.
    public static func plain(_ text: String) -> String {
        parse(text).map(\.text).joined()
    }

    private static func parse(_ s: [Character], _ style: InlineRun) -> [InlineRun] {
        var out: [InlineRun] = []
        var plain = ""
        var i = 0
        func flush() {
            guard !plain.isEmpty else { return }
            var run = style
            run.text = plain
            out.append(run)
            plain = ""
        }
        func styled(_ range: Range<Int>, _ change: (inout InlineRun) -> Void) {
            flush()
            var inner = style
            change(&inner)
            out += parse(Array(s[range]), inner)
        }
        while i < s.count {
            let c = s[i]
            if c == "\\", i + 1 < s.count, "\\`*_{}[]()#+-.!|~>".contains(s[i + 1]) {
                plain.append(s[i + 1])
                i += 2
            } else if c == "`" {
                let n = run(s, i)
                if let close = findRun(s, "`", n, i + n) {
                    flush()
                    var code = String(s[(i + n)..<close])
                    if code.count > 1, code.hasPrefix(" "), code.hasSuffix(" "), !code.allSatisfy(\.isWhitespace) { code = String(code.dropFirst().dropLast()) }
                    var span = style
                    span.text = code
                    span.isCode = true
                    span.link = style.link ?? wholeAddress(code)
                    out.append(span)
                    i = close + n
                } else {
                    plain += String(repeating: "`", count: n)
                    i += n
                }
            } else if c == "[", let link = link(s, i) {
                styled(link.label) { $0.link = link.url }
                i = link.end
            } else if c == "*" || c == "_", i + 1 < s.count, s[i + 1] == c, opens(s, i, 2), let close = close(s, c, 2, i + 2) {
                styled((i + 2)..<close) { $0.isBold = true }
                i = close + 2
            } else if c == "*" || c == "_", !(i + 1 < s.count && s[i + 1] == c), opens(s, i, 1), let close = close(s, c, 1, i + 1) {
                styled((i + 1)..<close) { $0.isItalic = true }
                i = close + 1
            } else if c == "*" || c == "_" {
                let n = run(s, i)
                plain += String(repeating: c, count: n)
                i += n
            } else if c == "~", i + 1 < s.count, s[i + 1] == "~", let close = close(s, "~", 2, i + 2) {
                styled((i + 2)..<close) { $0.isStruck = true }
                i = close + 2
            } else if c == "<", let end = s[i...].firstIndex(of: ">"), let href = wholeAddress(String(s[(i + 1)..<end]), trimmed: false) {
                flush()
                var span = style
                span.text = String(s[(i + 1)..<end])
                span.link = href
                out.append(span)
                i = end + 1
            } else if let end = addressEnd(s, i) {
                flush()
                var span = style
                span.text = String(s[i..<end])
                span.link = style.link ?? href(span.text)
                out.append(span)
                i = end
            } else {
                plain.append(c)
                i += 1
            }
        }
        flush()
        return out
    }

    private static func run(_ s: [Character], _ from: Int) -> Int {
        var end = from
        while end < s.count, s[end] == s[from] { end += 1 }
        return end - from
    }

    /// Where a run of exactly `n` of `mark` starts.
    private static func findRun(_ s: [Character], _ mark: Character, _ n: Int, _ from: Int) -> Int? {
        var i = from
        while i < s.count {
            guard s[i] == mark else {
                i += 1
                continue
            }
            let found = run(s, i)
            if found == n { return i }
            i += found
        }
        return nil
    }

    private static func isWord(_ s: [Character], _ i: Int) -> Bool {
        s.indices.contains(i) && (s[i].isLetter || s[i].isNumber)
    }

    /// `snake_case` is a name, not emphasis.
    private static func opens(_ s: [Character], _ i: Int, _ n: Int) -> Bool {
        guard i + n < s.count, !s[i + n].isWhitespace else { return false }
        return s[i] != "_" || !isWord(s, i - 1)
    }

    private static func close(_ s: [Character], _ mark: Character, _ n: Int, _ from: Int) -> Int? {
        var i = from
        while i < s.count {
            if s[i] == "\\" {
                i += 2
            } else if s[i] == "`" {
                let ticks = run(s, i)
                i = findRun(s, "`", ticks, i + ticks).map { $0 + ticks } ?? i + ticks
            } else if s[i] == mark {
                let found = run(s, i)
                // `***x***`: the outer pair takes the last two, so that the inner one closes first
                let at = n == 2 && found == 3 ? i + 1 : i
                let fits = n == 1 ? found == 1 || found == 3 : found >= 2
                if fits, i > from, !s[i - 1].isWhitespace, mark != "_" || !isWord(s, at + n) { return at }
                i += found
            } else {
                i += 1
            }
        }
        return nil
    }

    private static func link(_ s: [Character], _ start: Int) -> (label: Range<Int>, url: String, end: Int)? {
        guard let close = balanced(s, start, "[", "]"), close + 1 < s.count, s[close + 1] == "(", let end = balanced(s, close + 1, "(", ")") else { return nil }
        let target = String(s[(close + 2)..<end]).trimmingCharacters(in: .whitespaces)
        let url = String(target.prefix { $0 != " " })
        let lower = url.lowercased()
        guard ["http://", "https://", "mailto:"].contains(where: lower.hasPrefix) else { return nil }
        return ((start + 1)..<close, url, end + 1)
    }

    private static func balanced(_ s: [Character], _ start: Int, _ open: Character, _ close: Character) -> Int? {
        var depth = 0
        var i = start
        while i < s.count {
            if s[i] == "\\" { i += 1 } else if s[i] == open { depth += 1 } else if s[i] == close {
                depth -= 1
                if depth == 0 { return i }
            }
            i += 1
        }
        return nil
    }

    // MARK: bare addresses

    private static func href(_ url: String) -> String {
        url.hasPrefix("www.") ? "https://" + url : url
    }

    private static func prefixLength(_ s: [Character], _ i: Int) -> Int? {
        for prefix in ["https://", "http://", "www."] where s.count - i > prefix.count && String(s[i..<(i + prefix.count)]) == prefix {
            guard isWord(s, i + prefix.count) else { return nil }
            if prefix == "www." {
                guard let dot = s[(i + 4)...].firstIndex(of: "."), isWord(s, dot + 1), !s[i..<dot].contains(where: \.isWhitespace) else { return nil }
            }
            return prefix.count
        }
        return nil
    }

    private static func addressEnd(_ s: [Character], _ i: Int) -> Int? {
        guard s[i] == "h" || s[i] == "w", !isWord(s, i - 1), prefixLength(s, i) != nil else { return nil }
        var end = i
        while end < s.count, !s[end].isWhitespace, !"<>\"".contains(s[end]) { end += 1 }
        while end > i, trails(s[i..<end]) { end -= 1 }
        return end
    }

    /// Punctuation after an address is the sentence's; a `)` whose `(` is inside belongs to the address.
    private static func trails(_ url: ArraySlice<Character>) -> Bool {
        guard let last = url.last, ".,;:!?)]}'\"".contains(last) else { return false }
        return last != ")" || url.filter { $0 == ")" }.count > url.filter { $0 == "(" }.count
    }

    private static func wholeAddress(_ text: String, trimmed: Bool = true) -> String? {
        let s = Array(text)
        guard !s.isEmpty, !s.contains(where: { $0.isWhitespace || "<>\"".contains($0) }), prefixLength(s, 0) != nil else { return nil }
        return trimmed && trails(s[...]) ? nil : href(text)
    }
}
