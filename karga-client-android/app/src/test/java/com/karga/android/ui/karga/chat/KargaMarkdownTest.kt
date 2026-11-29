package com.karga.android.ui.karga.chat

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import com.karga.android.theme.KargaMono
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Inline marks as the chat draws them. Reading the marks is `domain/InlineMarkdown`'s job (its own suite pins the
 * grammar); these pin that the styles land on the text and that a link opens its address.
 */
class KargaMarkdownTest {

    private fun links(text: String) = inlineAnnotated(text).getLinkAnnotations(0, inlineAnnotated(text).length)

    private fun address(text: String) = (links(text).single().item as LinkAnnotation.Url).url

    private fun styled(text: String, mark: (SpanStyle) -> Boolean): List<String> {
        val drawn = inlineAnnotated(text)
        return drawn.spanStyles.filter { mark(it.item) }.map { drawn.text.substring(it.start, it.end) }
    }

    @Test
    fun `bold and code are styled in a line of text`() {
        val text = "Run `df -h` then **check** the disk."
        assertEquals("Run df -h then check the disk.", inlineAnnotated(text).text)
        assertEquals(listOf("df -h"), styled(text) { it.fontFamily == KargaMono })
        assertEquals(listOf("check"), styled(text) { it.fontWeight == FontWeight.SemiBold })
        assertEquals(0, links(text).size)
    }

    @Test
    fun `italics are drawn italic and lose their marks`() {
        val text = "a *quiet* word"
        assertEquals("a quiet word", inlineAnnotated(text).text)
        assertEquals(listOf("quiet"), styled(text) { it.fontStyle == FontStyle.Italic })
    }

    @Test
    fun `an unclosed marker stays as plain text`() {
        val text = "a **b"
        assertEquals(text, inlineAnnotated(text).text)
        assertEquals(0, inlineAnnotated(text).spanStyles.size)
    }

    @Test
    fun `a link inside bold is bold and still a link`() {
        val text = "Details: **http://192.0.2.10:8903/report.html**"
        assertEquals("Details: http://192.0.2.10:8903/report.html", inlineAnnotated(text).text)
        assertEquals("http://192.0.2.10:8903/report.html", address(text))
        assertEquals(listOf("http://192.0.2.10:8903/report.html"), styled(text) { it.fontWeight == FontWeight.SemiBold })
    }

    @Test
    fun `a bare address is a link and the full stop after it is not`() {
        assertEquals("http://100.64.0.25:8903/landing/", address("The draft is at http://100.64.0.25:8903/landing/."))
    }

    @Test
    fun `a markdown link shows its text and opens its address`() {
        val text = "Open [the file](https://www.figma.com/design/abc?node-id=1-2) now"
        assertEquals("Open the file now", inlineAnnotated(text).text)
        assertEquals("https://www.figma.com/design/abc?node-id=1-2", address(text))
    }

    @Test
    fun `an address inside code stays code`() {
        val text = "`curl https://x.org`"
        assertEquals("curl https://x.org", inlineAnnotated(text).text)
        assertEquals(listOf("curl https://x.org"), styled(text) { it.fontFamily == KargaMono })
        assertEquals(0, links(text).size)
    }

    @Test
    fun `addresses carry a link annotation, in replies and in typed messages`() {
        assertEquals("https://x.org/a?b=1", address("See https://x.org/a?b=1, then **go**."))
        val typed = linkAnnotated("paste: https://www.figma.com/design/Jd2X/Karga?node-id=6-10 and **not bold**")
        assertEquals("https://www.figma.com/design/Jd2X/Karga?node-id=6-10", (typed.getLinkAnnotations(0, typed.length).single().item as LinkAnnotation.Url).url)
        assertTrue("a typed message keeps its asterisks", typed.text.contains("**not bold**"))
    }
}
