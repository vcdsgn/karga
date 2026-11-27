package com.karga.android.ui.karga.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.domain.CodeHighlight
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import kotlinx.coroutines.delay

/** One block of a reply as the chat draws it: prose (with its inline marks and tables), or fenced code. */
internal sealed interface ReplyBlock {
    data class Prose(val text: String) : ReplyBlock
    data class Code(val language: String?, val code: String) : ReplyBlock
}

private val FENCE = Regex("""^\s{0,3}(```+|~~~+)\s*([^\s`]*)?.*$""")

/**
 * A reply split the way it reads: paragraphs at blank lines, except inside a fenced block, which stays whole however
 * many blank lines it holds (a fence cut at a blank line used to show its halves as prose with the backticks typed).
 * An unclosed fence (a reply still streaming) runs to the end.
 */
internal fun replyBlocks(text: String): List<ReplyBlock> {
    val blocks = mutableListOf<ReplyBlock>()
    val prose = StringBuilder()
    fun flush() {
        if (prose.isNotBlank()) blocks += ReplyBlock.Prose(prose.toString().trim('\n'))
        prose.clear()
    }
    val lines = text.split('\n')
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val fence = FENCE.matchEntire(line)
        if (fence != null) {
            flush()
            val marker = fence.groupValues[1]
            val language = fence.groupValues[2].takeIf { it.isNotBlank() }
            val body = mutableListOf<String>()
            i++
            while (i < lines.size && !lines[i].trimStart().startsWith(marker)) {
                body += lines[i]
                i++
            }
            blocks += ReplyBlock.Code(language, body.joinToString("\n"))
            i++ // the closing fence, when there is one
            continue
        }
        if (line.isBlank()) flush() else prose.append(line).append('\n')
        i++
    }
    flush()
    return blocks
}

/** The paragraphs of a prose block, split at blank lines (the reply's own paragraphs). */
internal fun ReplyBlock.Prose.paragraphs(): List<String> = text.split("\n\n").filter { it.isNotBlank() }

/** The code with its syntax colours (the Figma code colour tokens), in the code style. */
internal fun highlighted(code: String, language: String?): AnnotatedString = buildAnnotatedString {
    append(code)
    for (span in CodeHighlight.highlight(code, language)) {
        addStyle(SpanStyle(color = codeColor(span.kind)), span.start, span.end.coerceAtMost(code.length))
    }
}

private fun codeColor(kind: CodeHighlight.Kind): Color = when (kind) {
    CodeHighlight.Kind.Function -> KargaTokenColors.codeFunction
    CodeHighlight.Kind.Property -> KargaTokenColors.codeProperty
    CodeHighlight.Kind.String -> KargaTokenColors.codeString
    CodeHighlight.Kind.Keyword -> KargaTokenColors.codeKeyword
    CodeHighlight.Kind.Variable -> KargaTokenColors.codeVariable
    CodeHighlight.Kind.Operator -> KargaTokenColors.codeOperator
    CodeHighlight.Kind.Comment -> KargaTokenColors.codeComment
}

internal object KargaCodeCopy {
    const val COPY = "Copy code"
    const val COPIED = "Code copied"
}

/**
 * Fenced code in a reply (Figma `Code block`, F34.01): `bg/surface`, a 1 dp `border/subtle`, `radius/md`; the code in
 * `Karga/Code` with its syntax colours, lines kept as sent (a long line scrolls sideways rather than wrapping) and
 * selectable. The copy button in the corner turns into a check for 2 s once the code is on the clipboard (F34.02).
 */
@Composable
internal fun KargaReplyCode(code: String, language: String?, modifier: Modifier = Modifier) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(code) { mutableStateOf(false) }
    if (copied) LaunchedEffect(Unit) {
        delay(2_000)
        copied = false
    }
    // the colours are read from the theme, so the text is rebuilt with it
    val text = highlighted(code, language)
    Box(
        modifier
            .fillMaxWidth()
            .clip(KargaShapes.md)
            .background(KargaTokenColors.bgSurface, KargaShapes.md)
            .border(1.dp, KargaTokenColors.borderSubtle, KargaShapes.md),
    ) {
        SelectionContainer {
            BasicText(
                text,
                style = KargaTokenType.code.copy(color = KargaTokenColors.textPrimary),
                softWrap = false,
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 44.dp, top = 10.dp, bottom = 10.dp),
            )
        }
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .padding(top = 6.dp, end = 6.dp)
                .size(28.dp)
                .clip(CircleShape)
                // filled, so a long line scrolling under it never shows through the icon (S9, 2026-11-27)
                .background(KargaTokenColors.bgSurface, CircleShape)
                .clickable(role = Role.Button) {
                    clipboard.setText(AnnotatedString(code))
                    copied = true
                }
                .semantics { contentDescription = if (copied) KargaCodeCopy.COPIED else KargaCodeCopy.COPY },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painterResource(if (copied) R.drawable.karga_chat_check else R.drawable.karga_chat_copy),
                null,
                Modifier.size(16.dp),
                colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary),
            )
        }
    }
}
