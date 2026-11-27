package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Block parser: every block type + the edge cases that matter on the wire. */
class MessageParserTest {

    private fun parse(text: String): List<MessagePart> = MessageParser.parse(text)

    // ── paragraphs ──────────────────────────────────────────────────────

    @Test
    fun `plain prose becomes one paragraph with interior breaks preserved`() {
        val parts = parse("first line\nsecond line\n\nsecond paragraph")
        assertEquals(
            listOf(MessagePart.Paragraph("first line\nsecond line"), MessagePart.Paragraph("second paragraph")),
            parts,
        )
    }

    @Test
    fun `uninterpreted characters survive verbatim`() {
        val weird = "tabs\there ‖ pipes | without | separator ✦ trailing spaces   "
        assertEquals(listOf(MessagePart.Paragraph(weird.trimEnd())), parse(weird))
        // a lone pipe row with no separator line stays prose
        assertEquals(listOf(MessagePart.Paragraph("a | b")), parse("a | b"))
    }

    @Test
    fun `a standalone dash line is the thematic break now (HQ2-05)`() {
        assertEquals(listOf(MessagePart.HorizontalRule), parse("---"))
        assertEquals(listOf(MessagePart.HorizontalRule), parse("***"))
        assertEquals(listOf(MessagePart.HorizontalRule), parse("___"))
    }

    @Test
    fun `nested lists parse two spaces per level (HQ2-05)`() {
        val md = """
- one
  - nested under one
    - deeper
- two
""".trimIndent()
        assertEquals(
            listOf(
                MessagePart.BulletList(
                    listOf(
                        MessagePart.ListNode("one", listOf(MessagePart.ListNode("nested under one", listOf(MessagePart.ListNode("deeper"))))),
                        MessagePart.ListNode("two"),
                    ),
                ),
            ),
            parse(md),
        )
    }

    @Test
    fun `a numbered list can nest bullets and back`() {
        val md = """
1. first
   - a bullet child
2. second
""".trimIndent()
        assertEquals(
            listOf(
                MessagePart.NumberedList(
                    listOf(
                        MessagePart.ListNode("first", listOf(MessagePart.ListNode("a bullet child"))),
                        MessagePart.ListNode("second"),
                    ),
                ),
            ),
            parse(md),
        )
    }

    // ── headings ────────────────────────────────────────────────────────

    @Test
    fun `atx headings parse with their level`() {
        assertEquals(
            listOf(
                MessagePart.Heading(1, "Big"),
                MessagePart.Heading(2, "Medium"),
                MessagePart.Heading(3, "Small"),
                MessagePart.Heading(6, "Deep"),
            ),
            parse("# Big\n## Medium\n### Small\n###### Deep"),
        )
    }

    @Test
    fun `hash runs without a space are prose`() {
        assertEquals(listOf(MessagePart.Paragraph("#notacheading")), parse("#notacheading"))
    }

    // ── lists ───────────────────────────────────────────────────────────

    @Test
    fun `bullet lists accept dash star and plus markers`() {
        assertEquals(
            listOf(MessagePart.BulletList(listOf(MessagePart.ListNode("one"), MessagePart.ListNode("two"), MessagePart.ListNode("three")))),
            parse("- one\n* two\n+ three"),
        )
    }

    @Test
    fun `numbered lists keep their order regardless of the numbers written`() {
        assertEquals(
            listOf(MessagePart.NumberedList(listOf(MessagePart.ListNode("first"), MessagePart.ListNode("second")))),
            parse("1. first\n4. second"),
        )
    }

    @Test
    fun `indented continuation joins the previous item`() {
        val parts = parse("- item\n  wrapped tail\n- next")
        assertEquals(listOf(MessagePart.BulletList(listOf(MessagePart.ListNode("item\nwrapped tail"), MessagePart.ListNode("next")))), parts)
    }

    @Test
    fun `a list ends at a blank line and unrelated text`() {
        val parts = parse("- a\n- b\n\nparagraph")
        assertEquals(
            listOf(MessagePart.BulletList(listOf(MessagePart.ListNode("a"), MessagePart.ListNode("b"))), MessagePart.Paragraph("paragraph")),
            parts,
        )
    }

    // ── code fences ─────────────────────────────────────────────────────

    @Test
    fun `fenced code captures language and exact content`() {
        val parts = parse("before\n\n```kotlin\nval x = 1\n  indented line\n```\n\nafter")
        assertEquals(
            listOf(
                MessagePart.Paragraph("before"),
                MessagePart.CodeBlock("kotlin", "val x = 1\n  indented line"),
                MessagePart.Paragraph("after"),
            ),
            parts,
        )
    }

    @Test
    fun `unclosed fence runs to end of input`() {
        val parts = parse("intro\n\n```python\nprint('hi')\nmore")
        assertEquals(
            listOf(
                MessagePart.Paragraph("intro"),
                MessagePart.CodeBlock("python", "print('hi')\nmore"),
            ),
            parts,
        )
    }

    @Test
    fun `tilde fences work and blank info line means no language`() {
        assertEquals(
            listOf(MessagePart.CodeBlock(null, "x")),
            parse("~~~\nx\n~~~"),
        )
    }

    @Test
    fun `code content keeps tabs and trailing spaces`() {
        assertEquals(
            listOf(MessagePart.CodeBlock(null, "a\tb   ")),
            parse("```\na\tb   \n```"),
        )
    }

    // ── tables ──────────────────────────────────────────────────────────

    @Test
    fun `pipe table parses header and rows`() {
        val parts = parse(
            """
            | Name | Value | Note |
            |------|-------|------|
            | a    | 1     | first |
            | b    | 2     | second |
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                MessagePart.Table(
                    header = listOf("Name", "Value", "Note"),
                    rows = listOf(listOf("a", "1", "first"), listOf("b", "2", "second")),
                ),
            ),
            parts,
        )
    }

    @Test
    fun `alignment colons in the separator are accepted`() {
        val parts = parse("| a | b |\n|:--|--:|\n| 1 | 2 |")
        assertEquals(
            listOf(MessagePart.Table(listOf("a", "b"), listOf(listOf("1", "2")))),
            parts,
        )
    }

    @Test
    fun `ragged rows pad and truncate to the header width`() {
        val parts = parse("| a | b | c |\n|---|---|---|\n| only-one ||| extra | x |")
        val table = parts.single() as MessagePart.Table
        assertEquals(3, table.rows[0].size)
        assertEquals(listOf("only-one", "", ""), table.rows[0])
    }

    @Test
    fun `empty cells survive as empty strings`() {
        val parts = parse("| a | b |\n|---|---|\n|  |  |")
        val table = parts.single() as MessagePart.Table
        assertEquals(listOf("", ""), table.rows[0])
    }

    @Test
    fun `table ends at a non-pipe line and prose follows`() {
        val parts = parse("| a | b |\n|---|---|\n| 1 | 2 |\ntail paragraph")
        assertEquals(2, parts.size)
        assertTrue(parts[0] is MessagePart.Table)
        assertEquals(MessagePart.Paragraph("tail paragraph"), parts[1])
    }

    // ── blockquotes ─────────────────────────────────────────────────────

    @Test
    fun `consecutive quote lines form one block`() {
        assertEquals(
            listOf(MessagePart.BlockQuote("line one\nline two")),
            parse("> line one\n> line two"),
        )
    }

    @Test
    fun `quote interior blank line stays inside the block`() {
        assertEquals(
            listOf(MessagePart.BlockQuote("top\n\nbottom")),
            parse("> top\n>\n> bottom"),
        )
    }

    // ── input normalization ─────────────────────────────────────────────

    @Test
    fun `crlf and lone cr are normalized`() {
        assertEquals(
            listOf(MessagePart.Paragraph("one"), MessagePart.Paragraph("two")),
            parse("one\r\n\r\ntwo\r"),
        )
        assertEquals(
            listOf(MessagePart.BulletList(listOf(MessagePart.ListNode("a"), MessagePart.ListNode("b")))),
            parse("- a\r\n- b"),
        )
    }

    @Test
    fun `bom is dropped`() {
        assertEquals(listOf(MessagePart.Paragraph("hi")), parse("﻿hi"))
    }

    // ── mixed documents ─────────────────────────────────────────────────

    @Test
    fun `a full reply parses into ordered parts`() {
        val text = """
            ## Deployment

            Rollout steps below.

            1. build
            2. ship

            - one
            - two

            > quoted note

            ```bash
            make deploy
            ```

            | env | ok |
            |-----|----|
            | prod | yes |
        """.trimIndent()
        val parts = parse(text)
        assertEquals(
            listOf(
                MessagePart.Heading(2, "Deployment"),
                MessagePart.Paragraph("Rollout steps below."),
                MessagePart.NumberedList(listOf(MessagePart.ListNode("build"), MessagePart.ListNode("ship"))),
                MessagePart.BulletList(listOf(MessagePart.ListNode("one"), MessagePart.ListNode("two"))),
                MessagePart.BlockQuote("quoted note"),
                MessagePart.CodeBlock("bash", "make deploy"),
                MessagePart.Table(listOf("env", "ok"), listOf(listOf("prod", "yes"))),
            ),
            parts,
        )
    }

    @Test
    fun `empty and blank inputs parse to nothing`() {
        assertEquals(emptyList<MessagePart>(), parse(""))
        assertEquals(emptyList<MessagePart>(), parse("\n\n  \n"))
    }
}
