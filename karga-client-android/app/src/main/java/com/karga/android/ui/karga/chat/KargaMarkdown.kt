package com.karga.android.ui.karga.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.karga.android.theme.KargaMono
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType

/** One inline piece of a reply: plain text, **bold**, `code`, or a link (`[text](url)` or a bare http(s) address). */
internal sealed interface InlineSpan {
    data class Plain(val text: String) : InlineSpan
    data class Bold(val text: String) : InlineSpan
    data class Code(val text: String) : InlineSpan
    data class Link(val text: String, val url: String) : InlineSpan
}

/** How a table column lines up: text at the start, or numbers at the end (set by `---:` in the separator row). */
internal enum class ColumnAlign { Start, End }

/** A pipe table from a reply: its header, each column's alignment, and its rows (padded to the header's width). */
internal data class MarkdownTable(val header: List<String>, val align: List<ColumnAlign>, val rows: List<List<String>>)

private val SEPARATOR_CELL = Regex(":?-{3,}:?")
// groups: 1-2 a markdown link's text and address, 3 bold, 4 code, 5 a bare address
private val INLINE_MARK = Regex("""\[([^\]\n]+)\]\((https?://[^\s)]+)\)|\*\*(.+?)\*\*|`([^`]+)`|(https?://[^\s<>"'`]+)""")

/** Characters that end a sentence rather than an address: "see https://x.org." links to https://x.org. */
private const val ADDRESS_TAIL = ".,;:!?)]}'\""

/**
 * Parses a paragraph as a GitHub-style pipe table: a header row, a separator row, then rows. Null when the paragraph is
 * not one, so it is drawn as text.
 */
internal fun parseMarkdownTable(paragraph: String): MarkdownTable? {
    val lines = paragraph.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.size < 2 || !lines.all { it.startsWith("|") && it.endsWith("|") }) return null
    val separator = cells(lines[1])
    if (separator.isEmpty() || !separator.all { SEPARATOR_CELL.matches(it) }) return null
    val header = cells(lines[0])
    if (header.size != separator.size) return null
    val align = separator.map { if (it.endsWith(":") && !it.startsWith(":")) ColumnAlign.End else ColumnAlign.Start }
    val rows = lines.drop(2).map { row -> padded(cells(row), header.size) }
    return MarkdownTable(header, align, rows)
}

private fun cells(line: String): List<String> =
    line.trim().removePrefix("|").removeSuffix("|").split("|").map { it.trim() }

/** A row cut or padded to the header's width, so every row lines up under its column. */
private fun padded(row: List<String>, width: Int): List<String> = List(width) { row.getOrElse(it) { "" } }

/** Splits inline markdown into plain, bold and code pieces. A marker without its closing mark stays as plain text. */
internal fun inlineSpans(text: String): List<InlineSpan> {
    val spans = mutableListOf<InlineSpan>()
    var last = 0
    for (match in INLINE_MARK.findAll(text)) {
        if (match.range.first < last) continue
        if (match.range.first > last) spans.add(InlineSpan.Plain(text.substring(last, match.range.first)))
        var end = match.range.last + 1
        val g = match.groups
        when {
            g[1] != null -> spans.add(InlineSpan.Link(g[1]!!.value, g[2]!!.value))
            g[3] != null -> spans.add(InlineSpan.Bold(g[3]!!.value))
            g[4] != null -> spans.add(InlineSpan.Code(g[4]!!.value))
            else -> {
                val address = g[5]!!.value.trimEnd { it in ADDRESS_TAIL }
                end = match.range.first + address.length
                spans.add(InlineSpan.Link(address, address))
            }
        }
        last = end
    }
    if (last < text.length) spans.add(InlineSpan.Plain(text.substring(last)))
    return spans
}

/**
 * A link in a reply or a message (Figma `text/link`, F34.01): coloured and underlined, so it stands out in a long reply
 * (V, 2026-11-27: "our links are so dull it is difficult to pick inside a long text"). A tap opens it in the browser.
 */
internal val KargaLinkStyles: TextLinkStyles
    get() = TextLinkStyles(style = SpanStyle(color = KargaTokenColors.textLink, textDecoration = TextDecoration.Underline))

/** The text with its bold and code spans styled and its links tappable. */
internal fun inlineAnnotated(text: String): AnnotatedString = buildAnnotatedString {
    inlineSpans(text).forEach { span ->
        when (span) {
            is InlineSpan.Plain -> append(span.text)
            is InlineSpan.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(span.text) }
            is InlineSpan.Code -> withStyle(SpanStyle(fontFamily = KargaMono)) { append(span.text) }
            is InlineSpan.Link -> withLink(LinkAnnotation.Url(span.url, KargaLinkStyles)) { append(span.text) }
        }
    }
}

/** Plain text (a message as the user typed it) with only its addresses made links: no markdown is read into it. */
internal fun linkAnnotated(text: String): AnnotatedString = buildAnnotatedString {
    var last = 0
    for (match in BARE_ADDRESS.findAll(text)) {
        if (match.range.first < last) continue
        append(text.substring(last, match.range.first))
        val address = match.value.trimEnd { it in ADDRESS_TAIL }
        withLink(LinkAnnotation.Url(address, KargaLinkStyles)) { append(address) }
        last = match.range.first + address.length
    }
    append(text.substring(last))
}

private val BARE_ADDRESS = Regex("""https?://[^\s<>"'`]+""")

/** A reply paragraph: its inline marks styled and its links tappable, in the given text style. */
@Composable
internal fun KargaInlineText(text: String, style: TextStyle, modifier: Modifier = Modifier) {
    BasicText(inlineAnnotated(text), style = style, modifier = modifier)
}

