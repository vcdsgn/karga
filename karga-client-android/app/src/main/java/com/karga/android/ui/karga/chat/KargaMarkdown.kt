package com.karga.android.ui.karga.chat

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import com.karga.android.domain.InlineMarkdown
import com.karga.android.domain.InlineStyle
import com.karga.android.theme.KargaMono
import com.karga.android.theme.KargaTokenColors

/**
 * A pipe table from a reply, as `domain/MessageParser` reads it: its header and its rows, every row as wide as the
 * widest. A separator cell's colons (`:---`, `---:`) are accepted and not kept: every column is drawn at its left
 * edge (K73).
 */
internal data class MarkdownTable(val header: List<String>, val rows: List<List<String>>)

/** Characters that end a sentence rather than an address: "see https://x.org." links to https://x.org. */
private const val ADDRESS_TAIL = ".,;:!?)]}'\""

private val BARE_ADDRESS = Regex("""https?://[^\s<>"'`]+""")

/**
 * A link in a reply or a message (Figma `text/link`, F34.01): coloured and underlined, so it stands out in a long reply
 * (V, 2026-11-27: "our links are so dull it is difficult to pick inside a long text"). A tap opens it in the browser.
 */
internal val KargaLinkStyles: TextLinkStyles
    get() = TextLinkStyles(style = SpanStyle(color = KargaTokenColors.textLink, textDecoration = TextDecoration.Underline))

/**
 * The text of a reply paragraph with its inline marks drawn: **bold**, *italic*, ~~strike~~, `code` and links, as
 * `domain/InlineMarkdown` reads them. Styles nest, so an address written inside bold is bold and still a link, and
 * `code` keeps its look inside a link. Anything unmatched stays as typed.
 */
internal fun inlineAnnotated(text: String): AnnotatedString = buildAnnotatedString {
    for (span in InlineMarkdown.parse(text)) {
        val marks = span.styles
        val style = SpanStyle(
            fontWeight = if (InlineStyle.BOLD in marks) FontWeight.SemiBold else null,
            fontFamily = if (InlineStyle.CODE in marks) KargaMono else null,
            fontStyle = if (InlineStyle.ITALIC in marks) FontStyle.Italic else null,
            textDecoration = if (InlineStyle.STRIKE in marks) TextDecoration.LineThrough else null,
        )
        val link = span.href?.let { LinkAnnotation.Url(it, KargaLinkStyles) }
        when {
            link != null -> withLink(link) { withStyle(style) { append(span.text) } }
            marks.isEmpty() -> append(span.text)
            else -> withStyle(style) { append(span.text) }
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

/** A paragraph of a reply or of a list item: its inline marks styled and its links tappable, in the given text style. */
@Composable
internal fun KargaInlineText(text: String, style: TextStyle, modifier: Modifier = Modifier) {
    BasicText(inlineAnnotated(text), style = style, modifier = modifier)
}
