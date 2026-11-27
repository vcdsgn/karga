package com.karga.android.ui.karga.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Reply markdown: pipe tables (F28.01) and inline bold and code. Plain text stays as it was. */
class KargaMarkdownTest {

    private val storage = """
        | Server | Stored (GB) | Share |
        |:---|---:|---:|
        | Atlas | 480 | 40% |
        | Orion | 360 | 30% |
        | Lyra | 240 | 20% |
    """.trimIndent()

    @Test
    fun `a pipe table parses into its header, alignment and rows`() {
        val table = parseMarkdownTable(storage)
        assertEquals(listOf("Server", "Stored (GB)", "Share"), table?.header)
        assertEquals(listOf(ColumnAlign.Start, ColumnAlign.End, ColumnAlign.End), table?.align)
        assertEquals(listOf(listOf("Atlas", "480", "40%"), listOf("Orion", "360", "30%"), listOf("Lyra", "240", "20%")), table?.rows)
    }

    @Test
    fun `a row with fewer cells is padded to the header width`() {
        val table = parseMarkdownTable("| a | b |\n|---|---|\n| 1 |")
        assertEquals(listOf(listOf("1", "")), table?.rows)
    }

    @Test
    fun `text that is not a table is not parsed as one`() {
        assertNull(parseMarkdownTable("Atlas holds the most backup data."))
        assertNull(parseMarkdownTable("| only one row |"))
        assertNull(parseMarkdownTable("| a | b |\n| not | a separator |"))
    }

    @Test
    fun `bold and code are split out of a line of text`() {
        assertEquals(
            listOf(
                InlineSpan.Plain("Run "),
                InlineSpan.Code("df -h"),
                InlineSpan.Plain(" then "),
                InlineSpan.Bold("check"),
                InlineSpan.Plain(" the disk."),
            ),
            inlineSpans("Run `df -h` then **check** the disk."),
        )
    }

    @Test
    fun `an unclosed marker stays as plain text`() {
        assertEquals(listOf(InlineSpan.Plain("a **b")), inlineSpans("a **b"))
    }

    @Test
    fun `a bare address is a link and the full stop after it is not`() {
        assertEquals(
            listOf(
                InlineSpan.Plain("The draft is at "),
                InlineSpan.Link("http://100.64.0.25:8903/landing/", "http://100.64.0.25:8903/landing/"),
                InlineSpan.Plain("."),
            ),
            inlineSpans("The draft is at http://100.64.0.25:8903/landing/."),
        )
    }

    @Test
    fun `a markdown link shows its text and opens its address`() {
        assertEquals(
            listOf(InlineSpan.Plain("Open "), InlineSpan.Link("the file", "https://www.figma.com/design/abc?node-id=1-2"), InlineSpan.Plain(" now")),
            inlineSpans("Open [the file](https://www.figma.com/design/abc?node-id=1-2) now"),
        )
    }

    @Test
    fun `an address inside code stays code`() {
        assertEquals(listOf(InlineSpan.Code("curl https://x.org")), inlineSpans("`curl https://x.org`"))
    }

    @Test
    fun `addresses carry a link annotation, in replies and in typed messages`() {
        val reply = inlineAnnotated("See https://x.org/a?b=1, then **go**.")
        val links = reply.getLinkAnnotations(0, reply.length)
        assertEquals(1, links.size)
        assertEquals("https://x.org/a?b=1", (links.single().item as androidx.compose.ui.text.LinkAnnotation.Url).url)
        val typed = linkAnnotated("paste: https://www.figma.com/design/Jd2X/Karga?node-id=6-10 and **not bold**")
        assertEquals("https://www.figma.com/design/Jd2X/Karga?node-id=6-10", (typed.getLinkAnnotations(0, typed.length).single().item as androidx.compose.ui.text.LinkAnnotation.Url).url)
        assertEquals("a typed message keeps its asterisks", true, typed.text.contains("**not bold**"))
    }
}
