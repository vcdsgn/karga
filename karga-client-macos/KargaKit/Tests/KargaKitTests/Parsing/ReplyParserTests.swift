import Testing

@testable import KargaKit

/// The cases of Android's `MessageParserTest` and `InlineMarkdownTest` that say what a reply looks like.
struct ReplyParserTests {
    @Test
    func aReplyIsItsBlocks() {
        let reply = """
        # Title
        First line
        second line
        - one
          - under one
          wrapped

        - two
        1. first
        3) third

        > quoted
        > more

        ---
        ```swift
        let a = 1

        # not a heading
        ```
        | A | B |
        |---|:-:|
        | 1 | 2 | 3 |
        | 4 |
        """
        #expect(ReplyParser.parse(reply) == [
            .heading(level: 1, text: "Title"),
            .paragraph("First line\nsecond line"),
            .list(items: [.init(text: "one", children: [.list(items: [.init(text: "under one\nwrapped")], start: nil)]), .init(text: "two")], start: nil),
            .list(items: [.init(text: "first"), .init(text: "third")], start: 1),
            .quote("quoted\nmore"),
            .rule,
            .code(language: "swift", text: "let a = 1\n\n# not a heading"),
            .table(header: ["A", "B", ""], rows: [["1", "2", "3"], ["4", "", ""]]),
        ])
    }

    @Test(arguments: ["#hashtag", "a | b", "1.5 things", "-5 degrees", "   indented words", "``` words ``` in a line", "    - deep first item"])
    func whatIsNotMarkdownStaysAsItWasTyped(_ text: String) {
        #expect(ReplyParser.parse(text) == [.paragraph(text.trimmingCharacters(in: .whitespaces))])
    }

    @Test
    func aFenceThatNeverClosesRunsToTheEndAndAListKeepsItsNumber() {
        #expect(ReplyParser.parse("~~~\na\nb") == [.code(language: nil, text: "a\nb")])
        #expect(ReplyParser.parse("7. seven") == [.list(items: [.init(text: "seven")], start: 7)])
        #expect(ReplyParser.parse("") == [])
    }

    private func looks(_ text: String) -> [String] {
        InlineMarkdown.parse(text).map { run in
            let marks = [(run.isBold, "b"), (run.isItalic, "i"), (run.isCode, "c"), (run.isStruck, "s")].filter(\.0).map(\.1).joined()
            return "\(marks)\(run.link.map { "<\($0)>" } ?? ""):\(run.text)"
        }
    }

    @Test
    func inlineMarks() {
        #expect(looks("a **b *c* d** ~~e~~ `f*g*`") == [":a ", "b:b ", "bi:c", "b: d", ": ", "s:e", ": ", "c:f*g*"])
        #expect(looks("***x***") == ["bi:x"])
        #expect(looks("snake_case_name and 2 * 3 * 4") == [":snake_case_name and 2 * 3 * 4"])
        #expect(looks(#"\*not\* **open"#) == [":*not* **open"])
        #expect(looks("``a`b``") == ["c:a`b"])
    }

    @Test
    func onlyWebAddressesAndAuthoredMailBecomeLinks() {
        #expect(looks("[docs](https://example.com/a_(b)) x") == ["<https://example.com/a_(b)>:docs", ": x"])
        #expect(looks("see https://example.com/x.") == [":see ", "<https://example.com/x>:https://example.com/x", ":."])
        #expect(looks("`https://example.com`") == ["c<https://example.com>:https://example.com"])
        #expect(looks("www.example.com") == ["<https://www.example.com>:www.example.com"])
        #expect(looks("<https://example.com>") == ["<https://example.com>:https://example.com"])
        #expect(looks("[m](mailto:a@example.com)") == ["<mailto:a@example.com>:m"])
        for bad in ["javascript:alert(1)", "file:///etc/passwd", "karga-pair://x"] {
            #expect(InlineMarkdown.parse("[tap](\(bad))").allSatisfy { $0.link == nil })
        }
    }
}
