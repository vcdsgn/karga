package com.karga.android.ui.karga.chat

import com.karga.android.ui.karga.kit.kargaRiseIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.chat.ToolDetail
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.karga.kit.KargaSheetFrame
import com.karga.android.ui.karga.kit.KargaSheetHeader

/** Copy from Figma F10.02 to F10.06. */
internal object KargaAgentCopy {
    /** Header of an open reasoning row (F10.02). */
    const val THINKING = "Thinking"
    const val COPIED = "Copied"
    /** Confirmation after branching a reply into a new chat (F10.06). */
    const val BRANCHED = "New chat started from this reply"
    const val MESSAGE_TITLE = "Message"
    const val BRANCH_FROM_HERE = "Branch from here"
    const val SELECT_TEXT = "Select text"
    const val INPUT = "Input"
    const val OUTPUT = "Output"
    const val COPY = "Copy"
}

/**
 * The tool detail body scrolls above this height. The designer's rule (design requests, section 17) is the
 * smaller of 480 dp and the height left below the status bar; the sheet applies both.
 */
internal object KargaAgentLimits {
    val TOOL_BODY_MAX = 480.dp
}

/** Test tag on the scrolling tool body, so layout checks can measure it. */
internal const val KARGA_TOOL_BODY_TAG = "karga-tool-body"

/**
 * What a message action does, under the reply it stands on (BL-21: the caller gets the turn with the action). The
 * sheet only reports the tap; the caller performs the action. Undo to here is not offered (design requests, section
 * 17): message history is only ever branched, never truncated.
 */
enum class KargaMessageAction { Copy, Retry, BranchFromHere, SelectText }

/** One row in a list sheet (Figma `List row`, 27:341): a leading icon and its label, 56 dp minimum. */
/** One row of a list sheet. [danger] marks a destructive row (Figma Delete): its icon and label read in danger. */
data class KargaSheetRow(val icon: Int, val label: String, val detail: String? = null, val danger: Boolean = false, val onClick: () -> Unit)

/**
 * Tool detail sheet (Figma `Tool detail sheet`, 37:880), opened from a tool row that is done or stopped. The input
 * and output are code blocks, each with its own copy; a call a stored chat keeps no output of has a line in its
 * place (BL-22). The sheet hugs short content. Long content scrolls inside its own
 * block: the block is capped at the smaller of [KargaAgentLimits.TOOL_BODY_MAX] and the height left below the
 * status bar, so the header (close) and the navigation space stay on screen.
 *
 * [onCopy] copies the block's displayed text and returns true on success. The sheet stays open, shows no
 * toast, and announces "Copied" to accessibility services instead (design requests, section 17).
 */
@Composable
internal fun KargaToolDetailSheet(detail: ToolDetail, onCopy: (String) -> Boolean, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val density = LocalDensity.current
    val statusBarTop = with(density) { WindowInsets.statusBars.getTop(density).toDp() }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        KargaSheetFrame(Modifier.heightIn(max = maxHeight - statusBarTop), scrolls = false) {
            KargaSheetHeader(title = detail.heading, subtitle = detail.subtitle, onClose = onClose)
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .heightIn(max = KargaAgentLimits.TOOL_BODY_MAX)
                    .testTag(KARGA_TOOL_BODY_TAG)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BasicText(KargaAgentCopy.INPUT, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
                KargaCodeBlock(label = detail.inputLanguage, text = detail.input, onCopy = onCopy)
                when {
                    // BL-22: a stored row that keeps no output (the older wire sends it for four tools alone); the sheet says so
                    detail.output == null && detail.storedWithoutOutput -> BasicText(
                        KargaToolCopy.OUTPUT_NOT_SHOWN,
                        style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary),
                    )
                    detail.output != null -> {
                        BasicText(KargaAgentCopy.OUTPUT, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
                        KargaCodeBlock(label = KargaAgentCopy.OUTPUT.lowercase(), text = detail.output, onCopy = onCopy)
                    }
                }
            }
        }
    }
}

/** A code block: a label, a copy control, and the text in mono on the sunken surface (Figma `Code block`, 26:184). */
@Composable
internal fun KargaCodeBlock(label: String, text: String, onCopy: (String) -> Boolean) {
    val view = LocalView.current
    Column(
        Modifier
            .fillMaxWidth()
            .clip(KargaShapes.md)
            .background(KargaTokenColors.bgSunken, KargaShapes.md)
            .border(1.dp, KargaTokenColors.borderSubtle, KargaShapes.md),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(label, Modifier.weight(1f), style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
            Row(
                Modifier
                    .clickable(role = Role.Button) {
                        // the copy is the displayed text only; announced, never a toast over the sheet
                        if (onCopy(text)) view.announceForAccessibility(KargaAgentCopy.COPIED)
                    }
                    .semantics { contentDescription = "${KargaAgentCopy.COPY} $label" }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Image(painterResource(R.drawable.karga_chat_copy), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
                BasicText(KargaAgentCopy.COPY, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
            }
        }
        Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 12.dp)) {
            BasicText(text, style = KargaTokenType.code.copy(color = KargaTokenColors.textPrimary))
        }
    }
}

/**
 * A list sheet (Figma `List sheet`, 34:537): a header and rows, each at least 56 dp tall with a leading
 * icon. The caller draws the scrim.
 */
@Composable
fun KargaListSheet(title: String?, rows: List<KargaSheetRow>, onClose: () -> Unit, modifier: Modifier = Modifier, subtitle: String? = null) {
    KargaSheetFrame(modifier) {
        KargaSheetHeader(title = title, subtitle = subtitle, onClose = onClose)
        Column(Modifier.fillMaxWidth()) {
            rows.forEach { row ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clickable(role = Role.Button, onClick = row.onClick)
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Image(painterResource(row.icon), null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(if (row.danger) KargaTokenColors.iconDanger else KargaTokenColors.iconPrimary))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        BasicText(row.label, style = KargaTokenType.body.copy(color = if (row.danger) KargaTokenColors.textDanger else KargaTokenColors.textPrimary))
                        row.detail?.let { BasicText(it, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary)) }
                    }
                }
            }
        }
    }
}

/**
 * The message actions sheet (F10.04), opened from a reply's More action. Titled "Message".
 *
 * BL-21: every row acts on [turn], the reply the sheet was opened under, and only what that reply can be given is a
 * row: Copy and Select text when it has words; Retry while the turn is not still being sent; Branch from here when the
 * reply has a row the server keeps and the wire can branch at rows ([canBranch]). No dead row.
 */
@Composable
internal fun KargaMessageSheet(
    turn: TypedChatTurn,
    canBranch: Boolean,
    onAction: (KargaMessageAction, TypedChatTurn) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val words = turn.reply.isNotBlank()
    KargaListSheet(
        title = KargaAgentCopy.MESSAGE_TITLE,
        rows = buildList {
            if (words) add(KargaSheetRow(R.drawable.karga_list_copy, KargaAgentCopy.COPY) { onAction(KargaMessageAction.Copy, turn) })
            if (turn.status != TypedChatTurn.Status.Sending && turn.prompt.isNotBlank()) add(KargaSheetRow(R.drawable.karga_list_retry, KargaChatCopy.RETRY) { onAction(KargaMessageAction.Retry, turn) })
            if (canBranch && turn.replyRow != null) add(KargaSheetRow(R.drawable.karga_list_branch, KargaAgentCopy.BRANCH_FROM_HERE) { onAction(KargaMessageAction.BranchFromHere, turn) })
            if (words) add(KargaSheetRow(R.drawable.karga_list_select, KargaAgentCopy.SELECT_TEXT) { onAction(KargaMessageAction.SelectText, turn) })
        },
        onClose = onClose,
        modifier = modifier,
    )
}

/**
 * Transient confirmation above the composer (Figma `Toast`, 27:249): inverse, one line. It clears itself after
 * 4 s and is never the only record of an error.
 */
@Composable
fun KargaToast(message: String, modifier: Modifier = Modifier, action: String? = null, onAction: () -> Unit = {}) {
    // rises and fades in (DESIGN.md Motion: toasts); a new message is a new toast
    androidx.compose.runtime.key(message) {
    Row(
        modifier
            .kargaRiseIn()
            .fillMaxWidth()
            .clip(KargaShapes.md)
            .background(KargaTokenColors.bgInverse, KargaShapes.md)
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(message, Modifier.weight(1f), style = KargaTokenType.caption.copy(color = KargaTokenColors.textInverse))
        // F18.03: an optional action, such as Make default (Figma `Action`, 13 Medium, inverse text)
        if (action != null) {
            Box(
                Modifier.clip(KargaShapes.xs).clickable(role = Role.Button, onClick = onAction).padding(horizontal = 10.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(action, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textInverse))
            }
        }
    }
    }
}
