package com.karga.android.domain

import com.karga.android.domain.InlineStyle.BOLD
import com.karga.android.domain.InlineStyle.CODE
import com.karga.android.domain.InlineStyle.ITALIC
import com.karga.android.domain.InlineStyle.LINK
import com.karga.android.domain.InlineStyle.STRIKE
import org.junit.Assert.assertEquals
import org.junit.Test

class InlineMarkdownTest {

    private fun spans(s: String) = InlineMarkdown.parse(s)

    @Test
    fun `plain text is one span`() {
        assertEquals(listOf(InlineSpan("just words, 100% plain.")), spans("just words, 100% plain."))
    }

    @Test
    fun `bold italic strike and code each style their run`() {
        assertEquals(
            listOf(InlineSpan("a "), InlineSpan("bold", setOf(BOLD)), InlineSpan(" b")),
            spans("a **bold** b"),
        )
        assertEquals(listOf(InlineSpan("x "), InlineSpan("it", setOf(ITALIC))), spans("x *it*"))
        assertEquals(listOf(InlineSpan("it", setOf(ITALIC))), spans("_it_"))
        assertEquals(listOf(InlineSpan("gone", setOf(STRIKE))), spans("~~gone~~"))
        assertEquals(listOf(InlineSpan("run "), InlineSpan("ls -la", setOf(CODE))), spans("run `ls -la`"))
    }

    @Test
    fun `double underscore is bold`() {
        assertEquals(listOf(InlineSpan("bold", setOf(BOLD))), spans("__bold__"))
    }

    @Test
    fun `styles nest - bold around italic around code`() {
        assertEquals(
            listOf(
                InlineSpan("a ", setOf(BOLD)),
                InlineSpan("b ", setOf(BOLD, ITALIC)),
                InlineSpan("c", setOf(BOLD, ITALIC, CODE)),
            ),
            spans("**a *b `c`***"),
        )
    }

    @Test
    fun `inline code keeps markers literally and is not parsed further`() {
        assertEquals(listOf(InlineSpan("**not bold**", setOf(CODE))), spans("`**not bold**`"))
        assertEquals(listOf(InlineSpan("a`b", setOf(CODE))), spans("``a`b``"))
    }

    @Test
    fun `links carry their href and the label keeps its inner styles`() {
        assertEquals(
            listOf(InlineSpan("see "), InlineSpan("the docs", setOf(LINK), "https://x.dev/a")),
            spans("see [the docs](https://x.dev/a)"),
        )
        assertEquals(
            listOf(InlineSpan("android-ondevice-verification.md", setOf(LINK, CODE), "https://android-ondevice-verification.md/")),
            spans("[`android-ondevice-verification.md`](https://android-ondevice-verification.md/)"),
        )
    }

    @Test
    fun `bare urls become links without swallowing trailing punctuation`() {
        assertEquals(
            listOf(InlineSpan("go to "), InlineSpan("https://example.com/x", setOf(LINK), "https://example.com/x"), InlineSpan(", now.")),
            spans("go to https://example.com/x, now."),
        )
    }

    @Test
    fun `intraword underscores and lone stars stay literal`() {
        assertEquals(listOf(InlineSpan("snake_case_name")), spans("snake_case_name"))
        assertEquals(listOf(InlineSpan("2 * 3 = 6")), spans("2 * 3 = 6"))
        assertEquals(listOf(InlineSpan("unclosed **bold")), spans("unclosed **bold"))
        assertEquals(listOf(InlineSpan("a [b](c")), spans("a [b](c"))
    }

    @Test
    fun `backslash escapes make markers literal`() {
        assertEquals(listOf(InlineSpan("*not italic*")), spans("\\*not italic\\*"))
        assertEquals(listOf(InlineSpan("a_b")), spans("a\\_b"))
    }

    @Test
    fun `plain strips markers but never drops characters`() {
        assertEquals("bold and code and link", InlineMarkdown.plain("**bold** and `code` and [link](https://x.y)"))
        assertEquals("💾 Self-improvement review: (references/x.md)", InlineMarkdown.plain("💾 Self-improvement review: (references/`x.md`)"))
    }

    @Test
    fun `adjacent same-style runs merge`() {
        assertEquals(1, spans("**a****b**").size.coerceAtMost(1))
        assertEquals(listOf(InlineSpan("ab", setOf(BOLD))), spans("**a****b**"))
    }

    // ── N9: link detection (bare URLs keep their rules; URLs in code, autolinks,
    //    wiki parens and www hosts join them) ──

    @Test
    fun `a tailnet address with port path query and fragment links whole`() {
        val url = "http://100.64.0.25:8903/decisions/r3-battery.html?ref=n9#frag"
        assertEquals(
            listOf(InlineSpan("see "), InlineSpan(url, setOf(LINK), url), InlineSpan(" now")),
            spans("see $url now"),
        )
    }

    @Test
    fun `bare urls shed trailing punctuation`() {
        assertEquals(
            listOf(InlineSpan("https://x.dev/a", setOf(LINK), "https://x.dev/a"), InlineSpan(".,;:!? end")),
            spans("https://x.dev/a.,;:!? end"),
        )
    }

    @Test
    fun `a wiki-style url keeps its balanced parentheses`() {
        val url = "https://en.wikipedia.org/wiki/Python_(programming_language)"
        assertEquals(
            listOf(InlineSpan("see "), InlineSpan(url, setOf(LINK), url), InlineSpan(" and more")),
            spans("see $url and more"),
        )
    }

    @Test
    fun `a parenthesised url sheds the closing paren`() {
        assertEquals(
            listOf(
                InlineSpan("see ("),
                InlineSpan("https://x.dev/a", setOf(LINK), "https://x.dev/a"),
                InlineSpan(") here"),
            ),
            spans("see (https://x.dev/a) here"),
        )
    }

    @Test
    fun `a url inside bold keeps both styles and its href`() {
        assertEquals(
            listOf(
                InlineSpan("see ", setOf(BOLD)),
                InlineSpan("https://x.dev/a", setOf(BOLD, LINK), "https://x.dev/a"),
                InlineSpan(" now", setOf(BOLD)),
            ),
            spans("**see https://x.dev/a now**"),
        )
    }

    @Test
    fun `a code span that is exactly a url links and keeps its code style`() {
        assertEquals(
            listOf(
                InlineSpan("run "),
                InlineSpan("https://x.dev/a/b?c=1#d", setOf(CODE), "https://x.dev/a/b?c=1#d"),
                InlineSpan(" now"),
            ),
            spans("run `https://x.dev/a/b?c=1#d` now"),
        )
    }

    @Test
    fun `a code span that is exactly a www url links as https`() {
        assertEquals(
            listOf(InlineSpan("www.example.com/x", setOf(CODE), "https://www.example.com/x")),
            spans("`www.example.com/x`"),
        )
    }

    @Test
    fun `a code span with anything around the url stays unlinked code`() {
        assertEquals(
            listOf(InlineSpan("see https://x.dev/a here", setOf(CODE))),
            spans("`see https://x.dev/a here`"),
        )
        assertEquals(
            listOf(InlineSpan("https://x.dev/a.", setOf(CODE))),
            spans("`https://x.dev/a.`"),
        )
    }

    @Test
    fun `angle bracket autolinks`() {
        assertEquals(
            listOf(
                InlineSpan("go "),
                InlineSpan("https://x.dev/a?b=1", setOf(LINK), "https://x.dev/a?b=1"),
                InlineSpan(" now"),
            ),
            spans("go <https://x.dev/a?b=1> now"),
        )
        // no closing bracket: the '<' is literal and the url still links bare
        assertEquals(
            listOf(
                InlineSpan("go <"),
                InlineSpan("https://x.dev/a", setOf(LINK), "https://x.dev/a"),
                InlineSpan(" now"),
            ),
            spans("go <https://x.dev/a now"),
        )
    }

    @Test
    fun `two urls in one line link separately`() {
        assertEquals(
            listOf(
                InlineSpan("a "),
                InlineSpan("https://x.dev/1", setOf(LINK), "https://x.dev/1"),
                InlineSpan(" and "),
                InlineSpan("https://x.dev/2", setOf(LINK), "https://x.dev/2"),
                InlineSpan(" b"),
            ),
            spans("a https://x.dev/1 and https://x.dev/2 b"),
        )
    }

    @Test
    fun `untrusted schemes never become links`() {
        assertEquals(
            listOf(InlineSpan("see intent://x/y here")),
            spans("see intent://x/y here"),
        )
        assertEquals(
            listOf(InlineSpan("run javascript:alert(1) ok")),
            spans("run javascript:alert(1) ok"),
        )
        assertEquals(
            listOf(InlineSpan("read file:///etc/passwd now")),
            spans("read file:///etc/passwd now"),
        )
        assertEquals(
            listOf(InlineSpan("open content://provider/x end")),
            spans("open content://provider/x end"),
        )
        // and never through a markdown link either: the whole construct stays literal
        assertEquals(
            listOf(InlineSpan("[click](javascript:alert(1))")),
            spans("[click](javascript:alert(1))"),
        )
        assertEquals(
            listOf(InlineSpan("[docs](intent://x/y)")),
            spans("[docs](intent://x/y)"),
        )
    }

    @Test
    fun `a very long url links whole`() {
        val url = "https://x.dev/" + "a".repeat(2000) + "?q=" + "z".repeat(500) + "#frag"
        val parsed = spans("see $url end")
        assertEquals(listOf(InlineSpan("see "), InlineSpan(url, setOf(LINK), url), InlineSpan(" end")), parsed)
    }

    @Test
    fun `www hosts link as https`() {
        assertEquals(
            listOf(
                InlineSpan("see "),
                InlineSpan("www.github.com/you/project", setOf(LINK), "https://www.github.com/you/project"),
            ),
            spans("see www.github.com/you/project"),
        )
        // intraword www stays literal, and www without a host dot is not an address
        assertEquals(listOf(InlineSpan("awww.x.dev")), spans("awww.x.dev"))
        assertEquals(listOf(InlineSpan("see www.x now")), spans("see www.x now"))
    }

    @Test
    fun `an empty host after the scheme is not a url`() {
        assertEquals(listOf(InlineSpan("see http:// end")), spans("see http:// end"))
    }
}
