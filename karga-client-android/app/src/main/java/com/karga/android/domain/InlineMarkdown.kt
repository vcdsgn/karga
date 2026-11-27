package com.karga.android.domain

/** One run of inline text with its markdown styles (links carry [href]). */
data class InlineSpan(val text: String, val styles: Set<InlineStyle> = emptySet(), val href: String? = null)

enum class InlineStyle { BOLD, ITALIC, CODE, STRIKE, LINK }

/**
 * Inline markdown for chat text (pure, JVM-tested): `**bold**` / `__bold__`,
 * `*italic*` / `_italic_`, `~~strike~~`, `` `code` ``, `[text](url)`, bare
 * http(s) and `www.` URLs and `<https://…>` autolinks, with backslash
 * escapes. Styles nest (bold around italic around code...). A code span
 * whose ENTIRE text is an address carries the link too (it keeps its code
 * look) — the agent habitually writes `` `https://…` ``. Anything unmatched
 * stays literal — characters are never dropped. Only http(s) — and mailto
 * for an explicit `[text](url)` — ever become links; untrusted schemes
 * (intent:, javascript:, file:, content:) stay plain text.
 */
object InlineMarkdown {

    fun parse(text: String): List<InlineSpan> = merge(parseInto(text, emptySet(), null))

    /** The visible text with every marker removed (what a screen reader reads). */
    fun plain(text: String): String = parse(text).joinToString("") { it.text }

    private fun parseInto(s: String, styles: Set<InlineStyle>, href: String?): List<InlineSpan> {
        val out = ArrayList<InlineSpan>()
        val buf = StringBuilder()
        fun flush() {
            if (buf.isNotEmpty()) {
                out += InlineSpan(buf.toString(), styles, href)
                buf.clear()
            }
        }
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length && s[i + 1] in ESCAPABLE -> {
                    buf.append(s[i + 1]); i += 2
                }
                c == '`' -> {
                    var n = 0
                    while (i + n < s.length && s[i + n] == '`') n++
                    val close = findRun(s, '`', n, i + n)
                    if (close < 0) {
                        buf.append("`".repeat(n)); i += n
                    } else {
                        flush()
                        var code = s.substring(i + n, close)
                        if (code.length > 1 && code.startsWith(" ") && code.endsWith(" ") && code.isNotBlank()) code = code.substring(1, code.length - 1)
                        out += InlineSpan(code, styles + InlineStyle.CODE, href ?: asExactUrl(code))
                        i = close + n
                    }
                }
                c == '[' -> {
                    val link = matchLink(s, i)
                    if (link == null) {
                        buf.append(c); i++
                    } else {
                        flush()
                        out += parseInto(link.label, styles + InlineStyle.LINK, link.url)
                        i = link.end
                    }
                }
                (c == '*' || c == '_') && s.startsWith("$c$c", i) && opensEmphasis(s, i, 2) -> {
                    val close = findClose(s, "$c$c", i + 2)
                    if (close < 0) {
                        buf.append("$c$c"); i += 2
                    } else {
                        flush()
                        out += parseInto(s.substring(i + 2, close), styles + InlineStyle.BOLD, href)
                        i = close + 2
                    }
                }
                (c == '*' || c == '_') && opensEmphasis(s, i, 1) -> {
                    val close = findClose(s, c.toString(), i + 1)
                    if (close < 0) {
                        buf.append(c); i++
                    } else {
                        flush()
                        out += parseInto(s.substring(i + 1, close), styles + InlineStyle.ITALIC, href)
                        i = close + 1
                    }
                }
                c == '~' && s.startsWith("~~", i) -> {
                    val close = findClose(s, "~~", i + 2)
                    if (close < 0) {
                        buf.append("~~"); i += 2
                    } else {
                        flush()
                        out += parseInto(s.substring(i + 2, close), styles + InlineStyle.STRIKE, href)
                        i = close + 2
                    }
                }
                c == '<' -> {
                    val auto = matchAutolink(s, i)
                    if (auto == null) {
                        buf.append(c); i++
                    } else {
                        flush()
                        out += InlineSpan(auto.url, styles + InlineStyle.LINK, auto.url)
                        i = auto.end
                    }
                }
                isUrlStart(s, i) -> {
                    var end = i
                    while (end < s.length && !s[end].isWhitespace() && s[end] !in "<>\"") end++
                    while (end > i && trimsTrailingPunct(s, i, end)) end--
                    flush()
                    val url = s.substring(i, end)
                    out += InlineSpan(url, styles + InlineStyle.LINK, urlHref(url))
                    i = end
                }
                else -> {
                    buf.append(c); i++
                }
            }
        }
        flush()
        return out
    }

    private class Link(val label: String, val url: String, val end: Int)

    private fun matchLink(s: String, start: Int): Link? {
        var depth = 0
        var close = -1
        var j = start
        while (j < s.length) {
            when (s[j]) {
                '\\' -> j++
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) { close = j; break }
                }
            }
            j++
        }
        if (close < 0 || close + 1 >= s.length || s[close + 1] != '(') return null
        // the destination ends at the ')' balancing the opening '(' — wiki-style
        // addresses may carry their own parentheses
        var urlEnd = -1
        var parenDepth = 0
        var k = close + 2
        while (k < s.length) {
            when (s[k]) {
                '\\' -> { k += 2; continue }
                '(' -> parenDepth++
                ')' -> {
                    if (parenDepth == 0) { urlEnd = k; break }
                    parenDepth--
                }
            }
            k++
        }
        if (urlEnd < 0) return null
        val url = s.substring(close + 2, urlEnd).trim().substringBefore(' ')
        if (url.isEmpty()) return null
        if (!isAllowedLinkTarget(url)) return null
        return Link(s.substring(start + 1, close), url, urlEnd + 1)
    }

    /** `<https://…>` — an angle-bracketed address is one link, brackets consumed. */
    private fun matchAutolink(s: String, start: Int): Link? {
        var j = start + 1
        while (j < s.length) {
            val c = s[j]
            if (c == '>') break
            if (c.isWhitespace() || c == '<') return null
            j++
        }
        if (j >= s.length) return null
        val url = s.substring(start + 1, j)
        val prefix = urlPrefixAt(url, 0) ?: return null
        if (url.length == prefix.length || !url[prefix.length].isLetterOrDigit()) return null
        return Link(url, url, j + 1)
    }

    /** Markdown link destinations we are willing to link: http(s), and mailto for authored links. */
    private fun isAllowedLinkTarget(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:")
    }

    /** True when the delimiter run at [i] (length [n]) may OPEN emphasis. */
    private fun opensEmphasis(s: String, i: Int, n: Int): Boolean {
        val after = s.getOrNull(i + n) ?: return false
        if (after.isWhitespace()) return false
        val c = s[i]
        if (c == '_') { // intraword underscores (snake_case) are literal
            val before = s.getOrNull(i - 1)
            if (before != null && before.isLetterOrDigit()) return false
        }
        return true
    }

    /** Index of the closing [delim] (not preceded by whitespace; `_` not intraword), or -1. */
    private fun findClose(s: String, delim: String, from: Int): Int {
        var j = from
        while (j < s.length) {
            if (s[j] == '\\') { j += 2; continue }
            if (s[j] == '`') { // skip code spans so a backtick'd marker doesn't close
                var n = 0
                while (j + n < s.length && s[j + n] == '`') n++
                val end = findRun(s, '`', n, j + n)
                j = if (end < 0) j + n else end + n
                continue
            }
            if (s.startsWith(delim, j) && j > from && !s[j - 1].isWhitespace()) {
                if (delim[0] != '_' || s.getOrNull(j + delim.length)?.isLetterOrDigit() != true) {
                    var run = 0
                    while (j + run < s.length && s[j + run] == delim[0]) run++
                    if (delim.length == 1 && run > 1) { j += run; continue } // part of a longer run
                    // `***x***`: a closing ** takes the LAST two of the run so the inner * can close first
                    if (delim.length == 2 && run == 3) return j + 1
                    return j
                }
            }
            j++
        }
        return -1
    }

    private fun findRun(s: String, ch: Char, n: Int, from: Int): Int {
        var j = from
        while (j < s.length) {
            if (s[j] == ch) {
                var k = 0
                while (j + k < s.length && s[j + k] == ch) k++
                if (k == n) return j
                j += k
            } else j++
        }
        return -1
    }

    private fun isUrlStart(s: String, i: Int): Boolean {
        val prefix = urlPrefixAt(s, i) ?: return false
        val before = s.getOrNull(i - 1)
        if (before != null && before.isLetterOrDigit()) return false
        return hasHost(s, i + prefix.length, prefix)
    }

    /** The address prefix at [i]: a scheme, or `www.`; null when there is none. */
    private fun urlPrefixAt(s: String, i: Int): String? = when {
        s.startsWith("http://", i) -> "http://"
        s.startsWith("https://", i) -> "https://"
        s.startsWith("www.", i) -> "www."
        else -> null
    }

    /** A host (domain, IPv4, localhost) must follow — `www.` needs a host dot after it. */
    private fun hasHost(s: String, prefixEnd: Int, prefix: String): Boolean {
        if (s.getOrNull(prefixEnd)?.isLetterOrDigit() != true) return false
        if (prefix == "www.") {
            val dot = s.indexOf('.', prefixEnd)
            return dot > prefixEnd && s.getOrNull(dot + 1)?.isLetterOrDigit() == true
        }
        return true
    }

    /** The href a detected address opens at: `www.` hosts as `https://` (Desktop parity). */
    private fun urlHref(url: String): String = if (url.startsWith("www.")) "https://$url" else url

    /**
     * The href when a code span's ENTIRE text is an address — it keeps its
     * code look but carries the link. Trailing punctuation or anything else
     * around the address keeps it plain code.
     */
    private fun asExactUrl(code: String): String? {
        if (code.isEmpty()) return null
        if (code.any { it.isWhitespace() || it in "<>\"" }) return null
        if (trimsTrailingPunct(code, 0, code.length)) return null
        val prefix = urlPrefixAt(code, 0) ?: return null
        if (!hasHost(code, prefix.length, prefix)) return null
        return urlHref(code)
    }

    /**
     * Trailing punctuation is not part of a bare address — except a `)` that
     * has its opening `(` inside the url (wiki-style addresses keep balanced
     * parentheses).
     */
    private fun trimsTrailingPunct(s: String, start: Int, end: Int): Boolean {
        val c = s[end - 1]
        if (c !in TRAILING_PUNCT) return false
        if (c == ')') {
            var opens = 0
            var closes = 0
            for (j in start until end) {
                if (s[j] == '(') opens++
                else if (s[j] == ')') closes++
            }
            if (closes <= opens) return false
        }
        return true
    }

    private fun merge(spans: List<InlineSpan>): List<InlineSpan> {
        val out = ArrayList<InlineSpan>()
        for (sp in spans) {
            if (sp.text.isEmpty()) continue
            val last = out.lastOrNull()
            if (last != null && last.styles == sp.styles && last.href == sp.href) {
                out[out.size - 1] = last.copy(text = last.text + sp.text)
            } else out += sp
        }
        return out
    }

    private const val ESCAPABLE = "\\`*_{}[]()#+-.!|~>"
    private const val TRAILING_PUNCT = ".,;:!?)]}'\""
}
