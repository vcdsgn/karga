package com.karga.android.ui.karga.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.karga.android.domain.MessagePart
import com.karga.android.domain.MessageParser
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType

/**
 * A reply drawn block by block from `domain/MessageParser` (F34): paragraphs as text with their inline marks, headings
 * in the heading styles, lists with their markers and nesting, fenced code, pipe tables, quotes and rules.
 *
 * Blocks sit 24 dp apart, on the reply's rhythm: two lists in a row are two lists (the parser only puts them next to
 * each other when the kind changes), so they keep the full gap. Inside a list the items sit tight, 4 dp apart, as in
 * the frame; a nested list follows its item at 6 dp. A bullet is `•` at body size, flush with the paragraph edge
 * (Figma `Flow 15 / Background work`); a numbered item keeps a right-aligned marker so the text of `9.` and `10.`
 * lines up. The parser keeps the kind of a top-level list only, so a list nested under bullets is drawn with bullets
 * and one under numbers alternates.
 *
 * Headings, quotes and rules have no frame of their own yet; they use the library's styles and tokens: `headline` for
 * a level-1 heading, `body` SemiBold for level 2, `bodyStrong` below; a quote in `text/secondary` behind a 2 dp
 * `border/default` bar; a rule 1 dp `border/subtle`.
 */
@Composable
internal fun KargaReplyParts(text: String, modifier: Modifier = Modifier) {
    val parts = remember(text) { replyTrace("KargaReplyParse") { MessageParser.parse(text) } }
    val prose = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(24.dp)) {
        parts.forEach { part ->
            when (part) {
                is MessagePart.Paragraph -> KargaInlineText(part.text, prose)
                is MessagePart.Heading -> KargaInlineText(part.text, headingStyle(part.level))
                is MessagePart.BulletList -> KargaReplyList(part.items, numbered = false, underNumbers = false, level = 0)
                is MessagePart.NumberedList -> KargaReplyList(part.items, numbered = true, underNumbers = true, level = 0, start = part.start)
                is MessagePart.CodeBlock -> KargaReplyCode(part.code, part.language)
                is MessagePart.Table -> KargaMarkdownTable(MarkdownTable(part.header, part.rows))
                is MessagePart.BlockQuote -> KargaReplyQuote(part.text, prose)
                MessagePart.HorizontalRule -> Box(Modifier.fillMaxWidth().height(1.dp).background(KargaTokenColors.borderSubtle))
            }
        }
    }
}

/** A heading in the library's sizes only: level 1 `headline`, level 2 `body` SemiBold, the rest `bodyStrong`. */
private fun headingStyle(level: Int): TextStyle {
    val style = when {
        level <= 1 -> KargaTokenType.headline
        level == 2 -> KargaTokenType.body.copy(fontWeight = FontWeight.SemiBold)
        else -> KargaTokenType.bodyStrong
    }
    return style.copy(color = KargaTokenColors.textPrimary)
}

/**
 * The items of one level of a list. The marker sits in its own column so an item that wraps keeps its second line
 * under its first; a nested list follows its item, indented 16 dp.
 */
@Composable
private fun KargaReplyList(nodes: List<MessagePart.ListNode>, numbered: Boolean, underNumbers: Boolean, level: Int, start: Int = 1) {
    val markerStyle = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary)
    val prose = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary)
    // "9." and "10." get the same column, as wide as the widest marker in this list (a digit is about 9 dp, the dot 4)
    val markerWidth = if (numbered) 9.dp * (start + nodes.size - 1).toString().length + 5.dp else 14.dp
    Column(Modifier.padding(start = 16.dp * level), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        nodes.forEachIndexed { index, node ->
            Row {
                BasicText(
                    if (numbered) "${start + index}." else "•",
                    style = if (numbered) markerStyle.copy(textAlign = TextAlign.End) else markerStyle,
                    softWrap = false,
                    modifier = Modifier.width(markerWidth),
                )
                Spacer(Modifier.width(6.dp))
                Column(Modifier.weight(1f)) {
                    KargaInlineText(node.text, prose)
                    if (node.children.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        // under a numbered list the levels alternate; under bullets every level is bullets
                        KargaReplyList(node.children, numbered = underNumbers && (level + 1) % 2 == 0, underNumbers, level + 1)
                    }
                }
            }
        }
    }
}

/** A quote: its paragraphs in `text/secondary`, behind a 2 dp `border/default` bar on the text's left edge. */
@Composable
private fun KargaReplyQuote(text: String, prose: TextStyle) {
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        Box(Modifier.width(2.dp).fillMaxHeight().background(KargaTokenColors.borderDefault))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            text.split("\n\n").filter { it.isNotBlank() }.forEach { paragraph ->
                KargaInlineText(paragraph, prose.copy(color = KargaTokenColors.textSecondary))
            }
        }
    }
}

/**
 * A section in the app's performance trace (an atrace or Perfetto capture with the app named in `-a`) around a
 * reply's own work: the parse in [KargaReplyParts], the table's measuring in [KargaTableGrid]. It costs nothing
 * when nothing traces; in a capture it is how the parser's time is told from the layout's and the draw's.
 */
internal inline fun <T> replyTrace(section: String, work: () -> T): T {
    android.os.Trace.beginSection(section)
    return try {
        work()
    } finally {
        android.os.Trace.endSection()
    }
}
